package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ursascheduler.UrsaFireClaimService;
import java.time.Instant;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Deterministic (no-LLM) probe for the scheduler's cross-process tick-dedup —
 * the guard that stops two servers (during a project handover / split-brain)
 * from both firing the same cron tick and double-spawning the work.
 *
 * <p>{@link UrsaFireClaimService#claim} inserts a {@code FireClaimDocument}
 * whose {@code _id} is {@code tenant/project/scheduler/epochSecond}; the Mongo
 * unique-{@code _id} insert is the atomic arbiter — first caller wins (true),
 * the duplicate loses (false). {@code UrsaFireClaimServiceTest} covers this
 * against a mocked {@code MongoTemplate}; this test exercises the <b>real</b>
 * Mongo uniqueness so a regression in the id-composition or the collection
 * mapping is caught end-to-end.
 *
 * <p>The in-process overlap policy (SKIP/QUEUE/CANCEL for a prior run still
 * in flight) is deliberately NOT covered here: it only engages after a real
 * recipe spawn sets {@code Registration.currentProcessId}, which needs an LLM
 * turn — a white-box unit test is the right tool for that. This test is the
 * deterministic half: identical tick-slot ⇒ exactly one winner.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class SchedulerFireClaimDedupE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole-fireclaim";

    @Autowired private UrsaFireClaimService fireClaimService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    // A fixed slot so the test never straddles a second boundary.
    private static final Instant SLOT = Instant.ofEpochSecond(1_700_000_000L);

    @Test
    void sameSlot_secondClaimLoses() {
        assertThat(fireClaimService.claim(TENANT, PROJECT, "sched-dedup", SLOT))
                .as("first server wins the tick-slot")
                .isTrue();
        assertThat(fireClaimService.claim(TENANT, PROJECT, "sched-dedup", SLOT))
                .as("a duplicate fire of the same slot must lose (no double-spawn)")
                .isFalse();
    }

    @Test
    void nextSlot_isANewClaim() {
        assertThat(fireClaimService.claim(TENANT, PROJECT, "sched-next", SLOT)).isTrue();
        assertThat(fireClaimService.claim(TENANT, PROJECT, "sched-next", SLOT.plusSeconds(1)))
                .as("the next second is a distinct tick-slot — must fire")
                .isTrue();
    }

    @Test
    void differentScheduler_sameSlot_isIndependent() {
        assertThat(fireClaimService.claim(TENANT, PROJECT, "sched-a", SLOT)).isTrue();
        assertThat(fireClaimService.claim(TENANT, PROJECT, "sched-b", SLOT))
                .as("a different scheduler firing in the same second is independent")
                .isTrue();
    }

    @Test
    void differentProject_sameSlot_isIndependent() {
        assertThat(fireClaimService.claim(TENANT, "proj-x", "sched-shared", SLOT)).isTrue();
        assertThat(fireClaimService.claim(TENANT, "proj-y", "sched-shared", SLOT))
                .as("the claim is scoped per project — different projects don't collide")
                .isTrue();
    }
}
