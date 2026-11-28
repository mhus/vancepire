package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.megadodo.MegadodoPhase;
import de.mhus.vance.api.megadodo.MegadodoRefType;
import de.mhus.vance.api.settings.SettingType;
import de.mhus.vance.api.ursahooks.UrsaHookEventName;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import de.mhus.vance.brain.ursa.UrsaQuotaService.Kind;
import de.mhus.vance.brain.ursahooks.UrsaHookFireableEvent;
import de.mhus.vance.brain.ursahooks.UrsaHookService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.megadodo.MegadodoService;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.ursascheduler.UrsaSchedulerLoader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Deterministic (no-LLM) check that the count quota for schedulers, events and hooks
 * ({@code ursa.quota.<kind>.maxActive}) holds in the running system — through the real chain the unit tests
 * mock away: the limit read from the {@code _tenant} settings, the configs' creation time from real documents,
 * the decision where each source actually uses a config (scheduler tick, event endpoint, hook dispatcher), the
 * 409 of the interactive save, and the {@code overQuota} flag in the REST lists.
 *
 * <p>Every scenario has the same shape. An interactive save (REST, as a project admin) is refused once the
 * project is at its limit. A document that arrives another way — written here as the server itself, the way a
 * kit apply or a restore would — is <b>not</b> refused, but the quota keeps it from running: the oldest config
 * stays active, the newer one is skipped, and the document itself is left alone. Raising the limit lets it run.
 *
 * <p>No LLM is involved. The actions point at a recipe or workflow that does not exist, so a config that
 * <em>does</em> run ends in a recorded failure — which is all the test needs to tell "ran" from "skipped".
 *
 * <p>The quota's cache is cut to one second ({@code vance.ursa.quota.cache-ttl}) so a changed limit shows
 * quickly; the scheduler ticks every two seconds ({@code vance.scheduler.granularity=seconds}). Every limit it
 * sets is removed again — other test classes share the tenant.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class UrsaTriggerQuotaE2ETest {

    private static final String TENANT = "acme";
    private static final String ADMIN_USER = "marvin.acme";
    private static final String ADMIN_PASS = "toon-boss";
    /** Longer than the cache span set below, so a changed limit has taken effect after waiting this long. */
    private static final Duration CACHE_SETTLE = Duration.ofMillis(1300);
    /** Recipe / workflow names that cannot exist: a config that runs fails at once, without a model. */
    private static final String UNKNOWN = "__nonexistent-zxqv__";

    private static final String HOOK_PROJECT = "ursa-quota-hooks";
    private static final String EVENT_PROJECT = "ursa-quota-events";
    private static final String SCHEDULER_PROJECT = "ursa-quota-schedulers";

    @Value("${server.port}")
    int serverPort;

    @Autowired
    private SettingService settingService;

    @Autowired
    private ProjectService projectService;

    @Autowired
    private ProjectLifecycleService projectLifecycle;

    @Autowired
    private DocumentService documentService;

    @Autowired
    private UrsaHookService ursaHookService;

    @Autowired
    private MegadodoService megadodoService;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private String baseUrl;
    private String jwt;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        registry.add("vance.ursa.quota.cache-ttl", () -> "PT1S");
        registry.add("vance.scheduler.granularity", () -> "seconds");
    }

    @BeforeAll
    void setUp() throws Exception {
        baseUrl = "http://localhost:" + serverPort;
        jwt = new BrainAuthClient(baseUrl, TENANT, ADMIN_USER, ADMIN_PASS).mint();
        for (String project : List.of(HOOK_PROJECT, EVENT_PROJECT, SCHEDULER_PROJECT)) {
            if (projectService.findByTenantAndName(TENANT, project).isEmpty()) {
                projectService.create(TENANT, project, "Ursa quota E2E", null, null);
            }
            // Production brings a project up right after claiming it; the document listeners that register
            // schedulers and hooks only act on a project that is active on this server.
            projectLifecycle.bring(TENANT, project);
        }
    }

    @AfterEach
    void clearLimits() {
        for (Kind kind : Kind.values()) {
            settingService.delete(
                    TENANT, SettingService.SCOPE_PROJECT, ProjectService.TENANT_PROJECT_NAME, kind.settingKey());
        }
    }

    @AfterAll
    void stopTheSchedulers() throws Exception {
        // They tick every two seconds — do not leave them running for the next test class.
        for (String name : List.of("sched-a", "sched-b")) {
            send("DELETE", "/project/" + SCHEDULER_PROJECT + "/scheduler/" + name, null);
        }
    }

    // ─── Hooks ──────────────────────────────────────────────────────────────

    @Test
    void hooks_atTheLimit_aSaveIsRefused_aSurplusDocumentDoesNotRun_andRaisingTheLimitLetsItRun() throws Exception {
        limit(Kind.HOOK, 1);
        String yaml = "description: quota probe\nrecipe: " + UNKNOWN + "\n";

        // Interactive save: the first fits, the second is refused with a 409 that says why.
        assertThat(put("/project/" + HOOK_PROJECT + "/hooks/process.completed/hook-a", yaml)
                        .statusCode())
                .as("one place is free")
                .isEqualTo(201);
        Thread.sleep(50);
        HttpResponse<String> refused = put("/project/" + HOOK_PROJECT + "/hooks/process.completed/hook-b", yaml);
        assertThat(refused.statusCode())
                .as("the project is at its limit: %s", refused.body())
                .isEqualTo(409);
        assertThat(parse(refused.body()))
                .containsEntry("error", "ursa_quota_exceeded")
                .containsEntry("kind", "hook")
                .containsEntry("active", 1)
                .containsEntry("limit", 1);
        assertThat(ursaHookService.findOne(TENANT, HOOK_PROJECT, UrsaHookEventName.PROCESS_COMPLETED, "hook-b"))
                .as("a refused save leaves no document")
                .isEmpty();

        // A document that arrives another way (kit apply, restore) is written as it is — and the quota keeps it
        // from running instead.
        ursaHookService.save(
                TENANT,
                HOOK_PROJECT,
                UrsaHookEventName.PROCESS_COMPLETED,
                "hook-b",
                yaml,
                ADMIN_USER,
                WriteActor.SYSTEM);
        fire(HOOK_PROJECT);

        eventually(
                "the oldest hook runs",
                Duration.ofSeconds(15),
                () -> hasRow(HOOK_PROJECT, "hook-a", MegadodoPhase.END));
        eventually(
                "the newer hook is reported as skipped by the quota",
                Duration.ofSeconds(15),
                () -> skippedByQuota(HOOK_PROJECT, "hook-b", MegadodoRefType.HOOK));
        assertThat(hasRow(HOOK_PROJECT, "hook-b", MegadodoPhase.START))
                .as("a hook over the quota never starts a run")
                .isFalse();

        // The list shows the state: enabled as written, but over the quota.
        List<Map<String, Object>> list = parseList(
                send("GET", "/project/" + HOOK_PROJECT + "/hooks", null).body());
        assertThat(byName(list, "hook-b")).containsEntry("enabled", true).containsEntry("overQuota", true);
        assertThat(byName(list, "hook-a")).containsEntry("overQuota", false);

        // Raise the limit: the same document now runs, untouched.
        limit(Kind.HOOK, 2);
        fire(HOOK_PROJECT);
        eventually(
                "hook-b runs once the limit is raised",
                Duration.ofSeconds(15),
                () -> hasRow(HOOK_PROJECT, "hook-b", MegadodoPhase.START));
    }

    // ─── Events ─────────────────────────────────────────────────────────────

    @Test
    void events_aSurplusEventAnswers404LikeADisabledOne_andRaisingTheLimitBringsItBack() throws Exception {
        limit(Kind.EVENT, 1);
        String yaml = "description: quota probe\nworkflow: " + UNKNOWN + "\nauth:\n  public: true\n";

        // Events have no interactive REST save — they come as documents; write them as the server would.
        writeDocument(EVENT_PROJECT, "_vance/events/ev-old.yaml", yaml);
        Thread.sleep(50);
        writeDocument(EVENT_PROJECT, "_vance/events/ev-new.yaml", yaml);

        assertThat(trigger(EVENT_PROJECT, "ev-old").statusCode())
                .as("the oldest event is within the quota — it is not hidden (it may fail further down, not 404)")
                .isNotEqualTo(404);
        assertThat(trigger(EVENT_PROJECT, "ev-new").statusCode())
                .as("the newer event is over the quota — answered like a disabled one")
                .isEqualTo(404);

        List<Map<String, Object>> list = parseList(
                send("GET", "/project/" + EVENT_PROJECT + "/events", null).body());
        assertThat(byName(list, "ev-new")).containsEntry("enabled", true).containsEntry("overQuota", true);
        assertThat(byName(list, "ev-old")).containsEntry("overQuota", false);

        limit(Kind.EVENT, 2);
        assertThat(trigger(EVENT_PROJECT, "ev-new").statusCode())
                .as("with room for both, the newer event is reachable again")
                .isNotEqualTo(404);
    }

    // ─── Schedulers ─────────────────────────────────────────────────────────

    @Test
    void schedulers_aSurplusSchedulerDoesNotTick_andASaveOverTheLimitIsRefused() throws Exception {
        limit(Kind.SCHEDULER, 1);
        String yaml = "description: quota probe\ncron: \"*/2 * * * * *\"\nrecipe: " + UNKNOWN + "\n";

        assertThat(put("/project/" + SCHEDULER_PROJECT + "/scheduler/sched-a", yaml)
                        .statusCode())
                .as("one place is free")
                .isEqualTo(201);
        Thread.sleep(50);
        HttpResponse<String> refused = put("/project/" + SCHEDULER_PROJECT + "/scheduler/sched-b", yaml);
        assertThat(refused.statusCode())
                .as("the project is at its limit: %s", refused.body())
                .isEqualTo(409);
        assertThat(parse(refused.body()))
                .containsEntry("error", "ursa_quota_exceeded")
                .containsEntry("kind", "scheduler")
                .containsEntry("limit", 1);
        assertThat(send("GET", "/project/" + SCHEDULER_PROJECT + "/scheduler/sched-b", null)
                        .statusCode())
                .as("a refused save leaves no scheduler")
                .isEqualTo(404);

        // Written as the server itself (kit apply, restore): accepted, but it must not tick.
        writeDocument(SCHEDULER_PROJECT, "_vance/scheduler/sched-b.yaml", UrsaSchedulerLoader.ensureKindMeta(yaml));

        eventually(
                "the oldest scheduler ticks",
                Duration.ofSeconds(30),
                () -> hasRow(SCHEDULER_PROJECT, "sched-a", MegadodoPhase.START, MegadodoRefType.SCHEDULER));
        eventually(
                "the newer scheduler's tick is reported as skipped by the quota",
                Duration.ofSeconds(30),
                () -> skippedByQuota(SCHEDULER_PROJECT, "sched-b", MegadodoRefType.SCHEDULER));
        assertThat(hasRow(SCHEDULER_PROJECT, "sched-b", MegadodoPhase.START, MegadodoRefType.SCHEDULER))
                .as("a scheduler over the quota never starts a run")
                .isFalse();

        List<Map<String, Object>> list = parseList(send("GET", "/project/" + SCHEDULER_PROJECT + "/scheduler", null)
                .body());
        assertThat(byName(list, "sched-b")).containsEntry("enabled", true).containsEntry("overQuota", true);
        assertThat(byName(list, "sched-a")).containsEntry("overQuota", false);

        limit(Kind.SCHEDULER, 2);
        eventually(
                "sched-b ticks once the limit is raised",
                Duration.ofSeconds(30),
                () -> hasRow(SCHEDULER_PROJECT, "sched-b", MegadodoPhase.START, MegadodoRefType.SCHEDULER));
    }

    // ─── Helpers ────────────────────────────────────────────────────────────

    /** Sets the limit and waits until the quota's cache has certainly let go of the old value. */
    private void limit(Kind kind, int value) throws InterruptedException {
        settingService.set(
                TENANT,
                SettingService.SCOPE_PROJECT,
                ProjectService.TENANT_PROJECT_NAME,
                kind.settingKey(),
                Integer.toString(value),
                SettingType.INT,
                "UrsaTriggerQuotaE2ETest");
        Thread.sleep(CACHE_SETTLE.toMillis());
    }

    private void fire(String project) {
        eventPublisher.publishEvent(UrsaHookFireableEvent.of(
                TENANT, project, UrsaHookEventName.PROCESS_COMPLETED, Map.of("process", Map.of("id", "p-1"))));
    }

    private void writeDocument(String project, String path, String yaml) {
        documentService.createText(TENANT, project, path, path, null, yaml, ADMIN_USER, WriteActor.SYSTEM);
    }

    private boolean hasRow(String project, String name, MegadodoPhase phase) {
        return hasRow(project, name, phase, MegadodoRefType.HOOK);
    }

    private boolean hasRow(String project, String name, MegadodoPhase phase, MegadodoRefType refType) {
        return megadodoService.listForRef(TENANT, project, refType, name, 50).stream()
                .anyMatch(r -> r.getPhase() == phase);
    }

    /** A feed row that says the run was skipped, and names the quota as the reason. */
    private boolean skippedByQuota(String project, String name, MegadodoRefType refType) {
        return megadodoService.listForRef(TENANT, project, refType, name, 50).stream()
                .anyMatch(r -> "skipped".equals(r.getOutcome())
                        && r.getMessage() != null
                        && r.getMessage().contains("quota of 1"));
    }

    private HttpResponse<String> trigger(String project, String event) throws Exception {
        // The public event endpoint carries no JWT.
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(baseUrl + "/brain/" + TENANT + "/event/" + project + "/" + event))
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> put(String path, String yaml) throws Exception {
        return send("PUT", path, Map.of("yaml", yaml));
    }

    private HttpResponse<String> send(String method, String path, @Nullable Map<String, ?> body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + "/brain/" + TENANT + path))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + jwt)
                .header("Content-Type", "application/json");
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body));
        return http.send(b.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String body) {
        return json.readValue(body, Map.class);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseList(String body) {
        return json.readValue(body, List.class);
    }

    private static Map<String, Object> byName(List<Map<String, Object>> list, String name) {
        return list.stream()
                .filter(m -> name.equals(m.get("name")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("'" + name + "' is not in the list: " + list));
    }

    private static void eventually(String what, Duration timeout, BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(200);
        }
        assertThat(condition.getAsBoolean()).as("%s (within %s)", what, timeout).isTrue();
    }
}
