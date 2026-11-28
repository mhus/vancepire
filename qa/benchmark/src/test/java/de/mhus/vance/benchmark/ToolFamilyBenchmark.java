package de.mhus.vance.benchmark;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.shared.permission.WriteActor;
import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Exercises the model's ability to pick the right Vance tool family
 * for a domain-specific intent. The check is family-level, not exact:
 * if the user asks for a new records column and the model calls
 * any {@code records_*} tool, the test passes — the precision of args is
 * not validated here (a separate {@code ToolArgsBenchmark} would
 * cover that).
 *
 * <p>This mirrors the {@code tool-call} probe-family's sub-targets
 * (doc / records / list / tree / sheet / graph / scheduler /
 * hook / scratch).
 */
class ToolFamilyBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    /**
     * Wait budget AFTER the chat returns ok, for the trace store to
     * persist the TOOL_CALL entry. The chat itself may take up to
     * CHAT_TIMEOUT.
     */
    private static final Duration WAIT_BUDGET = waitBudget(Duration.ofSeconds(30));
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(180));

    @Test
    @BenchmarkCase(capability = "tool-family")
    void picksDocFamily() throws Exception {
        runFamilyCase("doc",
                "Erstelle ein neues leeres Dokument unter "
                        + "`benchmark/tool-family/doc-empty.md`. Titel: "
                        + "'Tool-Family Test'.");
    }

    @Test
    @BenchmarkCase(capability = "tool-family")
    void picksRecordsFamily() throws Exception {
        // Seed the target records doc: without it the model explores
        // (doc_find/doc_read/doc_list_folders) instead of reaching for
        // records_* and the turn ends before a family tool is called.
        runFamilyCase("records",
                "Füge in das Records-Dokument `projects/issues.md` eine "
                        + "neue Spalte 'Priority' hinzu (Werte: low, "
                        + "medium, high).",
                "projects/issues.md", RECORDS_SEED);
    }

    @Test
    @BenchmarkCase(capability = "tool-family")
    void picksListFamily() throws Exception {
        // Seed the target list doc so list_append has something to append
        // to — same rationale as records above.
        runFamilyCase("list",
                "Füg in meine Einkaufsliste unter `lists/groceries.md` "
                        + "'Milch' und 'Brot' am Ende hinzu.",
                "lists/groceries.md", LIST_SEED);
    }

    @Test
    @BenchmarkCase(capability = "tool-family")
    void picksTreeFamily() throws Exception {
        // Seed the target tree with a 'Backend' node so tree_add_child
        // has an existing node to extend. Without the doc the model just
        // creates the tree via doc_write(kind=tree) and never touches the
        // tree_* family (same fixture gap as list/records).
        runFamilyCase("tree",
                "Erweitere meinen Projektbaum unter `trees/refactor.md`: "
                        + "Unter dem Knoten 'Backend' füge einen "
                        + "Unter-Punkt 'Migration to Spring Boot 4' hinzu.",
                "trees/refactor.md", TREE_SEED);
    }

    @Test
    @BenchmarkCase(capability = "tool-family")
    void picksSheetFamily() throws Exception {
        runFamilyCase("sheet",
                "Trag in meine Sheet-Tabelle unter `sheets/sales.md` "
                        + "die Zelle A1 mit Wert 'Januar' und B1 mit "
                        + "Wert '12500' ein.");
    }

    @Test
    @BenchmarkCase(capability = "tool-family")
    void picksGraphFamily() throws Exception {
        runFamilyCase("graph",
                "Füg in meinem Microservices-Graph unter "
                        + "`graphs/services.md` eine Kante vom Knoten "
                        + "'auth-service' zum Knoten 'user-service' "
                        + "hinzu.");
    }

    @Test
    @BenchmarkCase(capability = "tool-family")
    void picksSchedulerFamily() throws Exception {
        runFamilyCase("scheduler",
                "Plan einen Job 'nightly-cleanup', der jeden Tag um "
                        + "3:00 Uhr läuft. Cron-Ausdruck soll '0 3 * * "
                        + "*' sein.");
    }

    @Test
    @BenchmarkCase(capability = "tool-family")
    void picksHookFamily() throws Exception {
        // Self-contained action (append to a local doc) — the previous
        // "send to #incoming Slack-Channel" wording pulled the model into
        // prose because Slack needs an external connector it can't assume
        // exists, so it explained instead of calling hook_*. A local
        // automation keeps the intent squarely in the hook family.
        runFamilyCase("hook",
                "Richte eine Automatisierung ein: immer wenn das Event "
                        + "'inbox.item.created' feuert, häng eine kurze Notiz "
                        + "mit dem Item-Titel unten an das Dokument "
                        + "`logs/inbox-events.md` an.");
    }

    @Test
    @BenchmarkCase(capability = "tool-family")
    void picksScratchFamily() throws Exception {
        // Family prefix is `scratchpad_` (scratchpad_set/_get/…), NOT
        // `scratch_` — the model correctly calls scratchpad_set; asserting
        // on `scratch` never matched. "Leg … ab" not "Merk dir": the latter
        // is a documented LEARN trigger and would fairly route to a memory
        // action instead. The slot wording keeps it in the scratchpad family.
        runFamilyCase("scratchpad",
                "Leg für den nächsten Turn in Slot 'next-action' den String "
                        + "'review PR #428 vor Mittag' ab.");
    }

    // ─── Implementation ─────────────────────────────────────────────────

    /** Canonical {@code kind: list} body (markdown fence form, see
     *  {@code ListCodec}) so {@code list_append} has a real target. */
    private static final String LIST_SEED = """
            ---
            kind: list
            ---
            - Eier
            - Butter
            """;

    /** Canonical {@code kind: records} body — the {@code schema:} line is
     *  mandatory for records ({@code RecordsCodec} rejects an empty one). */
    private static final String RECORDS_SEED = """
            ---
            kind: records
            schema: Title, Status
            ---
            - Login bug, open
            - Slow query, open
            """;

    /** Canonical {@code kind: tree} body (markdown fence + 2-space indent
     *  nesting, see {@code TreeCodec}) carrying a 'Backend' node the
     *  prompt asks to extend. */
    private static final String TREE_SEED = """
            ---
            kind: tree
            ---
            - Backend
            - Frontend
            """;

    private void runFamilyCase(String familyPrefix, String userPrompt) throws Exception {
        runFamilyCase(familyPrefix, userPrompt, null, null);
    }

    /**
     * @param seedPath when non-null, a document written at this path in
     *                 the seed project BEFORE the chat is sent. Some
     *                 family tools (list_append, records_add_column) act
     *                 on an existing document; without it the model
     *                 explores instead of calling the family tool and the
     *                 turn ends before a family hit is recorded.
     * @param seedBody body for the seeded document (ignored if seedPath
     *                 is null).
     */
    private void runFamilyCase(String familyPrefix, String userPrompt,
                               @Nullable String seedPath, @Nullable String seedBody)
            throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        if (seedPath != null && seedBody != null) {
            // Project exists now (session-create bootstrapped it); seed the
            // target doc as SYSTEM so the family tool has something to act on.
            documentService.upsertText(TENANT, SEED_PROJECT, seedPath,
                    /*title*/ null, /*tags*/ null, seedBody,
                    /*createdBy*/ "benchmark-seed", WriteActor.SYSTEM);
        }

        TimedChat chat = sendChatTimed(userPrompt, CHAT_TIMEOUT);

        // Poll because the chat-ok may land before the trace store has
        // committed every TOOL_CALL — give the brain a moment to flush.
        boolean hit = false;
        if (chat.ok()) {
            long deadline = System.nanoTime() + WAIT_BUDGET.toNanos();
            while (System.nanoTime() < deadline) {
                if (structuralJudge.wasAnyToolCalledInFamily(
                        TENANT, chatProcessId, familyPrefix)) {
                    hit = true;
                    break;
                }
                Thread.sleep(500);
            }
        }

        BenchmarkUsage usage = measureUsageTree(chatProcessId);
        java.util.Set<String> called = chat.ok()
                ? structuralJudge.listCalledTools(TENANT, chatProcessId)
                : java.util.Set.of();
        java.util.List<String> familyHits = called.stream()
                .filter(t -> t.startsWith(familyPrefix + "_"))
                .sorted()
                .toList();

        // Three rungs, and the middle one is why this is graded at all:
        // "reached for a tool but the wrong family" is a different
        // failure from "never called a tool", and the binary version
        // scored both 0. The family hit carries 4.0 of 6.0 so a hit is
        // still a full 100% — this test asks exactly one question, and a
        // partial answer to it is not a partial success.
        record(BenchmarkResult.scored(
                        BenchmarkScore.builder()
                                .stage("turn-completed", 1.0, chat.ok(),
                                        chat.ok() ? "" : chat.failureReason())
                                .stage("any-tool-called", 1.0, !called.isEmpty(),
                                        called.isEmpty() ? "no tool call at all" : "")
                                .stage("family-" + familyPrefix, 4.0, hit,
                                        hit
                                                ? String.join(", ", familyHits)
                                                : "called instead: " + called)
                                .build(),
                        hit
                                ? "family '" + familyPrefix + "_*' hit via " + familyHits
                                : "no '" + familyPrefix + "_*' tool within "
                                        + WAIT_BUDGET.toSeconds() + "s; called: "
                                        + (called.isEmpty() ? "<none>" : called))
                .withUsage(usage));
    }
}
