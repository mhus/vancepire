package de.mhus.vance.benchmark;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.aitest.AbstractAiTest;
import de.mhus.vance.aitest.FootProcess;
import de.mhus.vance.benchmark.judge.JudgeConfig;
import de.mhus.vance.benchmark.judge.JudgeConfigLoader;
import de.mhus.vance.benchmark.judge.LlmJudge;
import de.mhus.vance.benchmark.judge.StructuralJudge;
import de.mhus.vance.benchmark.judge.UsageAggregator;
import de.mhus.vance.benchmark.result.BenchmarkExtension;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.llmtrace.LlmTraceService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.time.Duration;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Base class for benchmark suites. Inherits the brain + foot + Mongo
 * bootstrap from ai-test (via the ai-test test-jar) and layers on:
 *
 * <ul>
 *   <li>The {@link BenchmarkExtension} — turns the class into "always-green"
 *       and writes the per-run markdown + json report.</li>
 *   <li>{@link StructuralJudge}, {@link LlmJudge} and {@link UsageAggregator}
 *       so concrete benchmarks call out to them without re-resolving brain
 *       beans themselves.</li>
 *   <li>A best-effort model-slug detection at {@code @BeforeAll} time —
 *       reads {@code ai.default.provider} / {@code ai.default.model} from
 *       the tenant scope and stamps it on a system property the collector
 *       picks up for the report filename.</li>
 * </ul>
 *
 * <p>Concrete benchmarks declare each test method with
 * {@code @org.junit.jupiter.api.Test} +
 * {@code @de.mhus.vance.benchmark.result.BenchmarkCase(capability=...)} and
 * return a {@link de.mhus.vance.benchmark.result.BenchmarkResult}.
 *
 * <p>Usage attachment: tests call
 * {@code result.withUsage(measureUsageTree(chatProcessId))} just before
 * returning — the aggregator walks the chat-process tree and sums per-call
 * LLM-trace stats. Tests that skip the call get
 * {@link BenchmarkUsage#unavailable()} rendered as dashes.
 */
@ExtendWith(BenchmarkExtension.class)
public abstract class AbstractBenchmark extends AbstractAiTest {

    @Autowired
    protected DocumentService documentService;

    @Autowired
    protected SettingService settingService;

    @Autowired
    protected LlmTraceService llmTraceService;

    @Autowired
    protected ThinkProcessService thinkProcessService;

    @Autowired
    protected ChatMessageService chatMessageService;

    protected StructuralJudge structuralJudge;
    protected LlmJudge llmJudge;
    protected UsageAggregator usageAggregator;

    @BeforeAll
    void prepareJudgesAndModelSlug() {
        this.structuralJudge = new StructuralJudge(
                documentService, settingService, llmTraceService, thinkProcessService, chatMessageService);
        this.usageAggregator = new UsageAggregator(thinkProcessService, llmTraceService);

        // Fail-fast: the benchmark suite refuses to run without a
        // separately-configured judge. Using the tested model as its
        // own judge would invalidate every cross-model comparison, so
        // we make the config a hard precondition. The loader's error
        // message names the resolved path so the user can fix it
        // without grepping for the env var.
        JudgeConfig judgeCfg = JudgeConfigLoader.loadDefault();
        this.llmJudge = new LlmJudge(judgeCfg);
        // Stamp the judge slug onto a system property so the report
        // collector can render it next to the worker model slug.
        System.setProperty("vance.benchmark.judge.slug", judgeCfg.slug());

        // Stamp the resolved worker-model slug on a system property
        // so the collector picks it up at writeReport() time. Settings
        // cascade is the source of truth at runtime; surefire-injected
        // env properties are the fallback for tests that boot without
        // populated settings (e.g. in-process mocks).
        String provider = settingValueOr("ai.default.provider", System.getProperty("ai.default.provider", ""));
        String model = settingValueOr("ai.default.model", System.getProperty("ai.default.model", ""));
        if (!provider.isBlank()) {
            System.setProperty("ai.default.provider", provider);
        }
        if (!model.isBlank()) {
            System.setProperty("ai.default.model", model);
        }

        // Explicit model-identity override for the report slug
        // (VANCE_BENCHMARK_MODEL, e.g. 'glm-5.3-nvfp4'). Gateway-routed
        // models answer under an infrastructure alias
        // ('coding-pro'), but the benchmark matrix compares
        // MODEL capability — the slug must name the model that actually
        // answered, not the route it came through. Same env→property
        // fallback pattern as the chat-timeout knob.
        String modelOverride = System.getenv("VANCE_BENCHMARK_MODEL");
        if (modelOverride != null && !modelOverride.isBlank() && System.getProperty("vance.benchmark.model") == null) {
            System.setProperty("vance.benchmark.model", modelOverride.trim());
        }
    }

    /**
     * Convenience wrapper around
     * {@link BenchmarkExtension#record(BenchmarkResult)} so concrete
     * benchmarks call {@code record(result)} from their test body
     * without importing the extension type. The interceptor picks the
     * stored result up after the test method returns.
     */
    protected void record(BenchmarkResult result) {
        BenchmarkExtension.record(result);
    }

    /**
     * Resolves the per-test chat timeout. The class-level
     * {@code CHAT_TIMEOUT} constants are fast-cloud defaults (180s for
     * doc/tool tests, 300s for script tests). Slow local models —
     * Ollama qwen3-30b under 30B params, on-device CPU inference —
     * routinely need 5-15× that. The runtime override is
     *
     * <ul>
     *   <li>Env var {@code VANCE_BENCHMARK_CHAT_TIMEOUT_S} — seconds</li>
     *   <li>System property {@code vance.benchmark.chat-timeout-s}
     *       (surefire-friendly fallback)</li>
     * </ul>
     *
     * <p>When neither is set, the class default is returned. When set,
     * the override applies to ALL benchmark classes in this JVM — there
     * is no per-test override on purpose: a single number per run
     * keeps cross-test comparisons honest.
     */
    protected static Duration chatTimeout(Duration classDefault) {
        Duration override = overrideSeconds("VANCE_BENCHMARK_CHAT_TIMEOUT_S", "vance.benchmark.chat-timeout-s");
        return override == null ? classDefault : override;
    }

    /**
     * Reads a seconds-valued override from env var or system property.
     * Returns {@code null} when nothing usable is set — and says so loudly
     * when something IS set but unusable: a typo in an overnight run would
     * otherwise silently produce a full result set at the class defaults,
     * and nothing in the report would show it.
     */
    private static @org.jspecify.annotations.Nullable Duration overrideSeconds(String envName, String propName) {
        Long seconds = acceptedOverrideSeconds(envName, propName);
        return seconds == null ? null : Duration.ofSeconds(seconds);
    }

    /**
     * The override as actually accepted, or {@code null} when nothing
     * usable is set.
     *
     * <p>Public because the run report has to write down the knobs that
     * were <em>in force</em>, and it must not re-implement this check:
     * a second parser would eventually disagree with this one, and the
     * archive would then claim a setting the run never used — the exact
     * failure this instrumentation exists to prevent.
     */
    public static @org.jspecify.annotations.Nullable Long acceptedOverrideSeconds(String envName, String propName) {
        String env = System.getenv(envName);
        String sys = System.getProperty(propName);
        String pick = env != null && !env.isBlank() ? env : sys;
        if (pick == null || pick.isBlank()) {
            return null;
        }
        try {
            long seconds = Long.parseLong(pick.trim());
            if (seconds <= 0) {
                System.err.printf(
                        "[benchmark] %s='%s' is not a positive number of " + "seconds — using the class default%n",
                        envName, pick);
                return null;
            }
            return seconds;
        } catch (NumberFormatException e) {
            System.err.printf("[benchmark] %s='%s' is not a number — using the " + "class default%n", envName, pick);
            return null;
        }
    }

    /**
     * Resolves the post-turn wait budget — how long a test polls for the
     * artefact (document, tool call) the turn was supposed to produce.
     *
     * <p>The class constants assume the artefact exists by the time the
     * chat call returns. Measured against local models, that assumption
     * does not hold: qwen3.6 hits every document poll within 0-2ms, while
     * muse-glimmer needs 32, 38, 61, 72, 74 and 85 seconds — the reply
     * comes back before the write has landed. Three of its polls then ran
     * the full 120s dry and were recorded as "model produced nothing",
     * although the brain log shows the document appearing at exactly the
     * requested path shortly after.
     *
     * <p>Same override surface as {@link #chatTimeout}:
     *
     * <ul>
     *   <li>Env var {@code VANCE_BENCHMARK_WAIT_BUDGET_S} — seconds</li>
     *   <li>System property {@code vance.benchmark.wait-budget-s}</li>
     * </ul>
     *
     * <p><b>The override can only raise the budget.</b> Unlike the chat
     * timeout, whose class defaults are uniform (180s / 300s), these differ
     * by a factor of four: 30s where the artefact is a tool call in the
     * trace, 120s where a document has to be written. One number for the
     * whole run would drag the 120s classes down to 30 and manufacture
     * exactly the "model produced nothing" verdict this method exists to
     * prevent. Raising is safe — a budget is a ceiling, and every poll
     * returns as soon as the artefact appears.
     */
    protected static Duration waitBudget(Duration classDefault) {
        Duration override = overrideSeconds("VANCE_BENCHMARK_WAIT_BUDGET_S", "vance.benchmark.wait-budget-s");
        return override == null || override.compareTo(classDefault) < 0 ? classDefault : override;
    }

    /**
     * Sends {@code text} to the chat with a custom timeout. {@code
     * FootProcess.chat(line)} is hard-coded to 150s; benchmarks that
     * involve multi-step tool flows (Python setup, exec_run jobs)
     * routinely exceed that. We route through {@code /debug/input}
     * instead because it has a timeout overload — benchmark prompts
     * never start with {@code /} so input's slash-routing always
     * falls through to chat semantics.
     *
     * <p>The legacy form returns just the foot result; prefer
     * {@link #sendChatTimed(String, Duration)} so the actual wall-clock
     * is captured for the report (brain may raise a TimeoutException
     * internally well before the budget elapses — pretending the test
     * waited {@code timeout} seconds is misleading).
     */
    protected FootProcess.InputResult sendChat(String text, Duration timeout) throws Exception {
        // /debug/chat (not /debug/input) is the only endpoint that
        // honours a per-request timeoutMs. foot's submit() — backing
        // /debug/input — hardcodes its internal sendChat to the bundled
        // DEFAULT_CHAT_TIMEOUT (120s), so a slow local model would
        // always cap at 120s regardless of what we pass at the HTTP
        // layer. Routing through chat(line, timeout) makes the budget
        // actually reach the brain.
        return foot.chat(text, timeout);
    }

    /**
     * Wall-clock-aware wrapper around {@link #sendChat}. Returns the
     * foot result together with the actual milliseconds spent waiting
     * for it — both on success and on a fast-failing
     * {@code TimeoutException} from brain. Tests use this to build
     * accurate failure reasons (e.g. "model gave up after 91s within
     * a 180s budget").
     */
    protected TimedChat sendChatTimed(String text, Duration timeout) throws Exception {
        return sendChatTimed(text, timeout, false);
    }

    /**
     * Voice-aware variant of {@link #sendChatTimed(String, Duration)} —
     * sets the {@code voiceMode} flag on the outbound chat. The brain
     * threads it into the engine prompt via the Pebble variable
     * {@code voiceMode}; engines emit shorter, TTS-friendly output
     * (Markdown convention for speak-vs-show split, STT-input
     * tolerance). Used by {@code VoiceStyleBenchmark} so the benchmark
     * exercises the same path a TTS-enabled client would take.
     */
    protected TimedChat sendChatTimed(String text, Duration timeout, boolean voiceMode) throws Exception {
        long t0 = System.nanoTime();
        FootProcess.InputResult result = foot.chat(text, timeout, voiceMode);
        long wallMs = (System.nanoTime() - t0) / 1_000_000L;
        return new TimedChat(result, wallMs, timeout);
    }

    /**
     * Carries the foot result + the actually-measured wall time.
     * {@link #failureReason} formats a precise message for the report;
     * the test method just calls it instead of hand-rolling another
     * timeout-vs-rejection branch.
     */
    public record TimedChat(FootProcess.InputResult result, long wallMs, Duration budget) {

        public boolean ok() {
            return result.ok();
        }

        public @org.jspecify.annotations.Nullable String error() {
            return result.error();
        }

        /**
         * Builds the report reason string for a failed chat — distinguishes
         * a model-side timeout (measured wall + configured budget) from a
         * generic rejection. Test methods only render this when
         * {@code result.ok() == false}.
         */
        public String failureReason() {
            if (isTimeout(result.error())) {
                return String.format(
                        "model timed out after %.1fs (budget %ds, foot.error=%s)",
                        wallMs / 1000.0, budget.toSeconds(), result.error());
            }
            return "/debug/chat rejected the prompt — error=" + result.error();
        }
    }

    /**
     * True if the {@code error} field from a foot {@code InputResult}
     * indicates a model-side timeout (the brain's {@code Steer} stage
     * gave up before the LLM produced a final reply). Used by tests to
     * classify a timeout as a distinct failure category in the report,
     * not lumped together with malformed-output or wrong-answer fails.
     */
    protected static boolean isTimeout(@org.jspecify.annotations.Nullable String error) {
        if (error == null) return false;
        String lower = error.toLowerCase();
        return lower.contains("timeout") || lower.contains("steer failed");
    }

    /**
     * Aggregates LLM-trace stats over the chat-process tree (chat-process
     * + all descendants reachable via {@code parentProcessId}). Returns
     * {@link BenchmarkUsage#unavailable()} if no traces are present yet —
     * tests then attach the empty usage record without special-casing.
     */
    protected BenchmarkUsage measureUsageTree(String chatProcessId) {
        try {
            return usageAggregator.aggregateTree(TENANT, chatProcessId);
        } catch (RuntimeException e) {
            return BenchmarkUsage.unavailable();
        }
    }

    /**
     * Replaces {@link AbstractAiTest#connectAndCreateSession} for benchmark
     * suites with multiple tests per class. Two problems with the parent:
     *
     * <ol>
     *   <li>Brain rejects a second {@code /session-create} on a connection
     *       that already has a bound session, so the parent's flow only
     *       works for the FIRST test in a class. We force a clean slate
     *       with {@code /disconnect} before {@code /connect}.</li>
     *   <li>The parent looks up the chat-process by name only — that
     *       returns the OLDEST match on Mongo's insertion-order scan,
     *       which is the wrong one once a class has issued more than
     *       one {@code /session-create}. We snapshot the latest {@code _id}
     *       before connecting and poll for a strictly-newer one
     *       (ObjectId encodes a timestamp + counter, monotonically).</li>
     * </ol>
     *
     * <p>Returns the newest chat-process id so {@link #measureUsageTree}
     * sees the right tree per test.
     */
    @Override
    protected String connectAndCreateSession(String projectId) throws Exception {
        // 1. Drop any prior session-binding. /disconnect is idempotent —
        //    safe even on the first test where nothing is open.
        foot.command("/disconnect");

        // 2. Snapshot the highest chat-process _id BEFORE creating a new
        //    one — anything we observe later with _id strictly greater
        //    must be the new one (ObjectId is monotonic).
        Document priorMax = mongo.getCollection("think_processes")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", CHAT_PROCESS_NAME)))
                .sort(Sorts.descending("_id"))
                .first();
        Object priorId = priorMax == null ? null : priorMax.getObjectId("_id");

        // 3. Run the parent's connect + /session-create flow. It will
        //    find SOME chat-process (possibly the OLD one) and assert
        //    happily; we re-resolve below for the actually-new one.
        super.connectAndCreateSession(projectId);

        Document chatProcess = pollForOne(
                "think_processes",
                priorId == null
                        ? Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", CHAT_PROCESS_NAME))
                        : Filters.and(
                                Filters.eq("tenantId", TENANT),
                                Filters.eq("name", CHAT_PROCESS_NAME),
                                Filters.gt("_id", priorId)),
                Duration.ofSeconds(60));
        // Two clean retries: under full-suite load the async chat-
        // process spawn can lose the race against the poll window —
        // observed repeatedly (emitsErDiagram 2026-09-12,
        // discoversComposedUnknown 2026-09-12, and emitsGanttDiagram
        // 2026-09-12 burned BOTH the first attempt and the single
        // retry). A dropped /session-create is infrastructure, not a
        // model verdict; scoring it as 0% poisons the class average.
        // The second retry widens the window to 120 s — the observed
        // double-failure sat out a slow turn cleanup on the brain
        // side, which a longer window absorbs.
        for (int attempt = 1; attempt <= 2 && chatProcess == null; attempt++) {
            Duration window = attempt == 1 ? Duration.ofSeconds(60) : Duration.ofSeconds(120);
            foot.command("/disconnect");
            super.connectAndCreateSession(projectId);
            chatProcess = pollForOne(
                    "think_processes",
                    priorId == null
                            ? Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("name", CHAT_PROCESS_NAME))
                            : Filters.and(
                                    Filters.eq("tenantId", TENANT),
                                    Filters.eq("name", CHAT_PROCESS_NAME),
                                    Filters.gt("_id", priorId)),
                    window);
        }
        if (chatProcess == null) {
            throw new IllegalStateException("No new chat-process appeared after /session-create (incl. two retries) — "
                    + "previous max _id=" + priorId);
        }
        return chatProcess.getObjectId("_id").toHexString();
    }

    private String settingValueOr(String key, String fallback) {
        try {
            String v = settingService.getStringValueCascade(TENANT, null, null, key);
            return v == null || v.isBlank() ? fallback : v;
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
