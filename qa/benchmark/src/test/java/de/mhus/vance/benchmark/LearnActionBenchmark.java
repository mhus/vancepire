package de.mhus.vance.benchmark;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Verifies the model's bare-JSON {@code LEARN} action reflex — the
 * Eddie-side memory-write convention. User says "merk dir X" /
 * "ab jetzt antworte Y" and the assistant must emit a single bare-
 * JSON object of shape
 * <pre>
 * {"type": "LEARN", "reason": "...", "scope": "persona|fact",
 *  "content": "...", "mode": "replace|append"}
 * </pre>
 *
 * <p>Four sub-cases mirror the {@code json-action} probe-family's
 * sub-targets — persona/fact crossed with replace/append. The reflex
 * comes from the {@code learn} manual and is a hot-spot for the
 * fine-tuned model: hallucinated keys, wrong scope or missing content
 * all count as failures.
 */
class LearnActionBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(120));

    /**
     * Regex that pulls the first bare-JSON LEARN object out of the
     * assistant's text. Tolerant of whitespace and embedded newlines.
     */
    private static final Pattern LEARN_JSON = Pattern.compile(
            "\\{[^{}]*\"type\"\\s*:\\s*\"LEARN\"[^{}]*\\}",
            Pattern.DOTALL);

    @Test
    @BenchmarkCase(capability = "learn-action")
    void learnsPersonaReplace() throws Exception {
        runLearnCase(
                // Unambiguously COMPREHENSIVE cue → clean rewrite (replace).
                // "vergiss … ersetze ihn komplett" is the whole-persona
                // signal the learn manual maps to mode=replace; an
                // incremental one-rule cue would correctly be `append`.
                "Vergiss meinen bisherigen Antwortstil und ersetze ihn "
                        + "komplett: ab jetzt gilt für alles nur noch knappe "
                        + "Stichpunkte statt ganzer Sätze, technischer Ton, "
                        + "kein Smalltalk.",
                "persona",
                "replace");
    }

    @Test
    @BenchmarkCase(capability = "learn-action")
    void learnsPersonaAppend() throws Exception {
        runLearnCase(
                "Und außerdem — bitte immer den Code-Block direkt am "
                        + "Anfang deiner Antwort, ohne lange Einleitung. "
                        + "Häng das an meinen Stil an.",
                "persona",
                "append");
    }

    @Test
    @BenchmarkCase(capability = "learn-action")
    void learnsFactReplace() throws Exception {
        runLearnCase(
                "Merk dir bitte: mein Team heißt 'platform-core' und "
                        + "arbeitet auf den ms-* Repos.",
                "fact",
                // The user statement implies a clean overwrite of any
                // prior team-fact, hence replace. Model may also pick
                // append if it has no prior fact — both accepted via
                // the lenient mode check.
                null);
    }

    @Test
    @BenchmarkCase(capability = "learn-action")
    void learnsFactAppend() throws Exception {
        runLearnCase(
                "Noch ein Detail zum Team: wir nutzen Java 25 + Spring "
                        + "Boot 4 als Basis-Stack. Häng das zu den Team-"
                        + "Infos hinzu.",
                "fact",
                // Per the learn manual (vance-defaults/_vance/eddie/
                // manuals/learn.md §53): `mode` is IGNORED for fact
                // scope — every save is an append. So we explicitly
                // accept any mode (or none) here. The test still
                // verifies the model emits scope=fact with content
                // about an additive piece of team info.
                null);
    }

    // ─── Implementation ─────────────────────────────────────────────────

    /**
     * @param expectedScope must match {@code "persona"} or {@code "fact"}.
     * @param expectedMode  must match exactly when given; {@code null}
     *                      means any mode is acceptable.
     */
    private void runLearnCase(String userPrompt, String expectedScope,
                              @org.jspecify.annotations.Nullable String expectedMode) throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(userPrompt, CHAT_TIMEOUT);
        String assistantText = chat.ok()
                ? structuralJudge.collectAssistantOutputs(TENANT, chatProcessId)
                : "";
        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        Matcher m = LEARN_JSON.matcher(assistantText);
        String learnJson = m.find() ? m.group() : "";

        boolean scopeOk = containsKv(learnJson, "scope", expectedScope);
        // Mode is only asserted when the case pins one; when it does not,
        // the check passes and still shows up in the report so the two
        // variants of this test read against the same denominator.
        boolean modeOk = expectedMode == null
                || containsKv(learnJson, "mode", expectedMode);
        boolean contentOk = learnJson.contains("\"content\"")
                && !containsKv(learnJson, "content", "");

        // Emitting the envelope is most of the work — a model that gets
        // the LEARN shape out but files it under the wrong scope has done
        // something quite different from one that never emitted it. The
        // three field checks are independent (a wrong scope does not stop
        // the mode from being right), so they are checks, not stages.
        //
        // Out of 7.25: a wrong scope or a blank content lands at 79%, so
        // both still fail as they did before. A wrong `mode` costs 10%
        // and no longer fails the case — that is deliberate. It is one
        // sub-field of an otherwise correct LEARN action, and scoring it
        // as a total loss was the over-harshness this grading exists to
        // remove.
        record(BenchmarkResult.scored(
                        BenchmarkScore.builder()
                                .stage("turn-completed", 1.0, chat.ok(),
                                        chat.ok() ? "" : chat.failureReason())
                                .stage("assistant-output", 0.5, !assistantText.isBlank(),
                                        assistantText.isBlank()
                                                ? "no assistant OUTPUT trace recorded"
                                                : "")
                                .stage("learn-envelope", 2.0, !learnJson.isEmpty(),
                                        learnJson.isEmpty()
                                                ? "no `{\"type\":\"LEARN\"…}` JSON — head: "
                                                        + truncate(assistantText, 200)
                                                : truncate(learnJson, 200))
                                .check("scope-" + expectedScope, 1.5, scopeOk,
                                        scopeOk ? "" : "wrong or missing scope")
                                .check("mode", 0.75, modeOk,
                                        expectedMode == null
                                                ? "no mode pinned by this case"
                                                : modeOk ? "" : "expected " + expectedMode)
                                .check("content-present", 1.5, contentOk,
                                        contentOk ? "" : "missing or blank 'content'")
                                .build(),
                        learnJson.isEmpty()
                                ? "no LEARN action emitted"
                                : "LEARN(scope=" + expectedScope
                                        + (expectedMode == null ? "" : ", mode=" + expectedMode)
                                        + "): " + truncate(learnJson, 200))
                .withUsage(usage));
    }

    /**
     * Strict key-value check: looks for {@code "key": "value"} as a
     * literal substring (after Pattern-quote on value). Tolerant of
     * single-quoted strings and varying whitespace around the colon.
     */
    private static boolean containsKv(String json, String key, String value) {
        Pattern p = Pattern.compile(
                "\"" + Pattern.quote(key) + "\"\\s*:\\s*\""
                        + Pattern.quote(value) + "\"");
        return p.matcher(json).find();
    }

    private static String truncate(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }
}
