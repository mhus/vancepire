package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.lease.LeaseHandlerRegistry;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.instance.ProcessInstance;
import de.mhus.vance.shared.lease.Lease;
import de.mhus.vance.shared.lease.LeaseBusyException;
import de.mhus.vance.shared.lease.LeaseDefinition;
import de.mhus.vance.shared.lease.LeaseDefinitionLoader;
import de.mhus.vance.shared.lease.LeaseHolderInfo;
import de.mhus.vance.shared.lease.LeaseLostException;
import de.mhus.vance.shared.lease.LeaseRequest;
import de.mhus.vance.shared.lease.ResourceLeaseCounterDocument;
import de.mhus.vance.shared.lease.ResourceLeaseService;
import de.mhus.vance.shared.permission.WriteActor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * End-to-end test for the resource-lease system against real MongoDB —
 * the atomicity level the unit tests only model: the conditional increment
 * under concurrent first use of a counter, touches within one millisecond,
 * idle reap on server time, counter bookkeeping on release and reconcile,
 * and the four-layer definition cascade with cache invalidation through
 * the live document-change-event chain.
 *
 * <p>Uses the {@code mcp} handler type (always registered — the
 * {@code McpLeaseHandler} dispatches to a pool key that is not in the
 * pool, which is the documented idempotent no-op), so the test does not
 * depend on which add-ons sit on the ai-test classpath.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("it")
class ResourceLeaseE2ETest {

    private static final String TENANT = "acme";
    private static final String CONFIG_PROJECT = "_tenant";

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private ResourceLeaseService leaseService;

    @Autowired
    private LeaseDefinitionLoader definitionLoader;

    @Autowired
    private LeaseHandlerRegistry handlerRegistry;

    @Autowired
    private DocumentService documentService;

    @Autowired
    private ProcessInstance instance;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void wipeLeaseCollections() {
        mongo.remove(new Query(), de.mhus.vance.shared.lease.ResourceLeaseHolderDocument.class);
        mongo.remove(new Query(), ResourceLeaseCounterDocument.class);
        definitionLoader.invalidateAll();
    }

    private LeaseRequest.Builder leaseRequest(String leaseName, LeaseDefinition inline) {
        LeaseRequest.Builder builder = LeaseRequest.builder()
                .type("mcp")
                .tenantId(TENANT)
                .projectId(CONFIG_PROJECT)
                .holderRef("e2e-holder")
                .instanceId(instance.id())
                .instanceBound(false);
        if (inline != null) {
            builder.inline(inline);
        } else {
            builder.lease(leaseName);
        }
        return builder;
    }

    // ──────────────── funnel, TTL reap, recovery ────────────────

    @Test
    @Order(1)
    void cap1_secondAcquireIsBusy_untilIdleReapFreesTheSlot() throws Exception {
        LeaseDefinition cap1 = new LeaseDefinition("e2e", "e2e-resource", 1L, null, null, null, 2L, 0L);
        Lease first = leaseService.acquire(leaseRequest(null, cap1).build());

        assertThat(first.isNoop()).isFalse();
        assertThatThrownBy(() -> leaseService.acquire(leaseRequest(null, cap1).build()))
                .isInstanceOf(LeaseBusyException.class)
                .hasMessageContaining("e2e-resource")
                .hasMessageContaining("global");

        // The holder holds and touches fine while it is using the resource.
        assertThatCode(first::check).doesNotThrowAnyException();

        // Idle past the TTL (2 s) — the reap frees the counter, dispatches
        // the handler (idempotent no-op for the unknown pool key) and the
        // next check surfaces the loss to the holder.
        Thread.sleep(2_800);
        var reaped = leaseService.reapIdle("e2e-resource");
        assertThat(reaped).hasSize(1);
        handlerRegistry.dispatch(LeaseHolderInfo.of(reaped.get(0)));

        assertThatThrownBy(first::check).isInstanceOf(LeaseLostException.class);
        assertThatCode(first::release).doesNotThrowAnyException(); // idempotent

        // The slot is free again — the counter was booked back by the reap.
        Lease second = leaseService.acquire(leaseRequest(null, cap1).build());
        assertThat(second.isNoop()).isFalse();
        second.release();

        ResourceLeaseCounterDocument counter =
                mongo.findById("e2e-resource|global|", ResourceLeaseCounterDocument.class);
        assertThat(counter).isNotNull();
        assertThat(counter.getCount()).isZero();
    }

    // ──────────────── definition cascade + event invalidation ────────────────

    @Test
    @Order(2)
    void namedDefinition_loadsFromTheLayerCascade_andInvalidatesOnWrite() {
        String path = "_vance/config/lease/e2e-cascade.yaml";
        writeDefinition(path, "levels: { tenant: 2 }");

        LeaseDefinition def =
                definitionLoader.load(TENANT, CONFIG_PROJECT, "e2e-cascade").orElseThrow();
        assertThat(def.maxTenant()).isEqualTo(2L);

        // A system-layer write adds the global ceiling — the next load
        // merges both layers.
        writeDefinition("_vance", path, "levels: { global: 9 }");
        LeaseDefinition merged =
                definitionLoader.load(TENANT, CONFIG_PROJECT, "e2e-cascade").orElseThrow();
        assertThat(merged.maxGlobal()).isEqualTo(9L);
        assertThat(merged.maxTenant()).isEqualTo(2L);

        // A tenant-layer rewrite flows through the real document-change
        // event chain into the cache: no manual invalidate.
        writeDefinition(path, "levels: { tenant: 5 }");
        LeaseDefinition updated =
                definitionLoader.load(TENANT, CONFIG_PROJECT, "e2e-cascade").orElseThrow();
        assertThat(updated.maxTenant())
                .as("write → DocumentChangedEvent → router → cache listener → re-read")
                .isEqualTo(5L);
    }

    // ──────────────── reconcile ────────────────

    @Test
    @Order(3)
    void reconcile_correctsDriftedCounters_fromTheHolders() {
        LeaseDefinition cap1 = new LeaseDefinition("e2e", "e2e-reconcile", 1L, null, null, null, 60L, 0L);
        Lease lease = leaseService.acquire(leaseRequest(null, cap1).build());

        // Simulate drift: a crashed acquire raised the counter without a
        // holder level, aged beyond the safety window.
        ResourceLeaseCounterDocument drifted = new ResourceLeaseCounterDocument("e2e-reconcile|global|", 5);
        drifted.setUpdatedAt(Instant.now().minusSeconds(120));
        mongo.save(drifted);

        long corrections = leaseService.reconcile(Instant.now().minusSeconds(60));

        assertThat(corrections).isEqualTo(1L);
        ResourceLeaseCounterDocument counter =
                mongo.findById("e2e-reconcile|global|", ResourceLeaseCounterDocument.class);
        assertThat(counter.getCount())
                .as("reconcile recomputes from the holder levels (one holder → 1)")
                .isEqualTo(1L);

        lease.release();
        counter = mongo.findById("e2e-reconcile|global|", ResourceLeaseCounterDocument.class);
        assertThat(counter.getCount()).isZero();

        // No holder books the level any more: a quiet zero counter is removed
        // instead of lingering forever (one per user/project otherwise).
        leaseService.reconcile(Instant.now().plusSeconds(5));
        assertThat(mongo.findById("e2e-reconcile|global|", ResourceLeaseCounterDocument.class))
                .isNull();
    }

    // ──────────────── real-Mongo edge cases ────────────────

    @Test
    @Order(4)
    void concurrentFirstUseOfACounter_isNeverAFalseBusy() throws Exception {
        // Fresh resource, no counter document yet; as many acquirers as the
        // cap, all at once, without wait budget. An upsert inside the
        // conditional increment would let losers of the insert race report
        // busy although slots are free.
        int cap = 8;
        LeaseDefinition def = new LeaseDefinition("e2e", "e2e-first-use", (long) cap, null, null, null, 60L, 0L);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(cap);
        List<Future<Lease>> results = new ArrayList<>();
        try {
            for (int i = 0; i < cap; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return leaseService.acquire(leaseRequest(null, def).build());
                }));
            }
            start.countDown();
            List<Lease> leases = new ArrayList<>();
            for (Future<Lease> f : results) {
                leases.add(f.get());
            }
            assertThat(leases).hasSize(cap).noneMatch(Lease::isNoop);
            assertThat(mongo.findById("e2e-first-use|global|", ResourceLeaseCounterDocument.class)
                            .getCount())
                    .isEqualTo(cap);
            assertThatThrownBy(
                            () -> leaseService.acquire(leaseRequest(null, def).build()))
                    .isInstanceOf(LeaseBusyException.class);
            leases.forEach(Lease::release);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(5)
    void touchesWithinOneMillisecond_neverReportTheLeaseLost() {
        // $currentDate has millisecond resolution: back-to-back touches
        // write an identical lastSeenAt, which Mongo reports as matched but
        // not modified. That must not read as "revoked".
        LeaseDefinition def = new LeaseDefinition("e2e", "e2e-touch", 1L, null, null, null, 60L, 0L);
        Lease lease = leaseService.acquire(leaseRequest(null, def).build());
        try {
            assertThatCode(() -> {
                        for (int i = 0; i < 200; i++) {
                            lease.check();
                            lease.updatePayload(java.util.Map.of("step", "same"));
                        }
                    })
                    .doesNotThrowAnyException();
        } finally {
            lease.release();
        }
    }

    private void writeDefinition(String path, String yaml) {
        writeDefinition(TENANT, path, yaml);
    }

    private void writeDefinition(String tenantId, String path, String yaml) {
        documentService.upsertText(
                tenantId,
                CONFIG_PROJECT,
                path,
                /* title */ "e2e lease definition",
                /* tags */ List.of("e2e"),
                yaml,
                /* createdBy */ "ai-test",
                WriteActor.SYSTEM);
    }
}
