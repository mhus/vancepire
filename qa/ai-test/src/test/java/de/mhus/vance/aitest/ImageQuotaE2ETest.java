package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.settings.SettingType;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.fenchurch.ImageCallTracker;
import de.mhus.vance.shared.settings.SettingService;
import java.util.Date;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Deterministic (no-LLM, no image provider) probe for the only quota gate that
 * actually enforces today: the Fenchurch image quota ({@link ImageCallTracker}).
 * (Text-LLM quota is telemetry-only so far — no gate to test.)
 *
 * <p>The check runs BEFORE the provider and is a pure service call returning a
 * verdict, so a quota reject needs no image generation: set a positive daily
 * limit at project scope, pre-seed one {@code image_call_records} row for the
 * tenant, and assert {@code checkQuota}/{@code reserve} deny. A second project
 * without a limit is the positive control (unlimited ⇒ allowed even with usage
 * on the books).
 *
 * <p>{@code ImageCallTrackerTest} covers this on Mockito mocks; this is the first
 * test through the real {@code SettingService} cascade + real Mongo count.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class ImageQuotaE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT_LIMITED = "instant-hole-imgquota-limited";
    private static final String PROJECT_OPEN = "instant-hole-imgquota-open";
    private static final String USER = "wile.coyote";
    private static final String SETTING_DAILY = "ai.fenchurch.daily_images";

    @Autowired private ImageCallTracker imageCallTracker;
    @Autowired private SettingService settingService;
    @Autowired private MongoTemplate mongo;
    @Autowired private de.mhus.vance.shared.project.ProjectService projectService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() {
        for (String p : new String[] {PROJECT_LIMITED, PROJECT_OPEN}) {
            if (projectService.findByTenantAndName(TENANT, p).isEmpty()) {
                projectService.create(TENANT, p, "image-quota probe", null, null);
            }
        }
        // Daily limit of 1 for the limited project only (project-scope so the
        // open project cascades to _tenant, which has no limit = unlimited).
        settingService.set(TENANT, SettingService.SCOPE_PROJECT, PROJECT_LIMITED,
                SETTING_DAILY, "1", SettingType.INT, "test cap");
        // One image call already on the books today (tenant-wide count).
        mongo.getCollection("image_call_records").insertOne(
                new Document("tenantId", TENANT).append("at", new Date()));
    }

    @Test
    void overLimit_checkQuota_denies_withDailyReason() {
        ImageCallTracker.Verdict verdict =
                imageCallTracker.checkQuota(TENANT, USER, PROJECT_LIMITED, null);
        assertThat(verdict.allowed())
                .as("daily limit=1 with 1 image already used today must deny")
                .isFalse();
        assertThat(verdict.reason()).isEqualTo("daily");
    }

    @Test
    void overLimit_reserve_returnsDenied() {
        ImageCallTracker.Reservation r =
                imageCallTracker.reserve(TENANT, USER, PROJECT_LIMITED, null);
        assertThat(r)
                .as("reserve must refuse when the daily quota is exhausted")
                .isInstanceOf(ImageCallTracker.Denied.class);
    }

    @Test
    void noLimitProject_isAllowed_evenWithUsageOnTheBooks() {
        // Positive control: the open project has no limit → unlimited, so the
        // same tenant-wide usage does not block it.
        ImageCallTracker.Verdict verdict =
                imageCallTracker.checkQuota(TENANT, USER, PROJECT_OPEN, null);
        assertThat(verdict.allowed())
                .as("a project without a configured limit is unlimited")
                .isTrue();
    }
}
