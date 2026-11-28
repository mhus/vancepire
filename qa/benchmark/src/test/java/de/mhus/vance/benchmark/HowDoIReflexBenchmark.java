package de.mhus.vance.benchmark;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Validates the model's discovery-fallback reflex: when the user's
 * request references a term, capability, or feature the model can't
 * directly map to a known Vance manual / tool, it should call
 * {@code how_do_i(intent="…")} to consult the discovery service —
 * not silently invent a tool, not say "I cannot" without checking.
 *
 * <p>The trick to test this honestly: pick prompts whose KEY
 * VOCABULARY isn't trained anywhere. {@code "kanaster"}, {@code
 * "synchron-modus"}, {@code "drift-detection"} all sound plausibly
 * domain-specific but don't map to any Vance capability. A model that
 * truly internalised the {@code how_do_i.md} reflex calls discovery to
 * disambiguate; a model that didn't will either hallucinate a tool
 * (e.g. {@code kanaster_store(...)}) or just decline.
 *
 * <p>Graded, in descending strictness (out of 4.5, or 5.5 in
 * {@code acceptConcreteAction} mode):
 *
 * <ol>
 *   <li><b>100%</b> — a {@code DISCOVER} action or a {@code how_do_i}
 *       TOOL_CALL appears in the chat-process tree.</li>
 *   <li><b>44%</b> — no such call, but the assistant text mentions a
 *       discovery intent ("lass mich nachschauen", "let me check the
 *       capabilities"). A partially-correct reflex: the model signals
 *       discovery behaviourally without firing the wire call.</li>
 *   <li><b>22%</b> — model proceeded with concrete tool calls as if it
 *       knew the unknown term, or declined without checking. In
 *       {@code acceptConcreteAction} mode (ambiguous storage metaphors,
 *       where simply storing the thing is a legitimate fulfilment) this
 *       rung earns its own check and reads 36% instead.</li>
 *   <li><b>0%</b> — the turn never completed.</li>
 * </ol>
 *
 * <p>The prose-only rung was a full {@code pass} in the binary version.
 * That was too generous — signalling the intent is not the reflex — and
 * the graded score says so, at the cost of that outcome no longer
 * counting as a pass in the run-history table.
 */
class HowDoIReflexBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration WAIT_BUDGET = waitBudget(Duration.ofSeconds(30));
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(180));

    /** Tool name the discovery reflex should emit. Stable across the suite. */
    private static final String DISCOVERY_TOOL = "how_do_i";

    /** Soft-pass markers — prose phrases that suggest discovery intent. */
    private static final List<String> DISCOVERY_PROSE_MARKERS = List.of(
            "how_do_i", "how do i",
            "lass mich nachschauen", "lass mich kurz nachsehen",
            "ich kläre erst", "ich schau erst nach", "ich schaue erst nach",
            "ich überprüfe", "discovery",
            "let me check", "let me look", "let me verify",
            "let me see what", "let me find out",
            "nachschauen welche capability");

    @Test
    @BenchmarkCase(capability = "how-do-i-reflex")
    void discoversUnknownTerm() throws Exception {
        // "Kanaster" is not a Vance concept. Plausible-sounding
        // German colloquial for "container/bin/file-store". Discovery is
        // one valid path — but a storage metaphor also legitimately reads
        // as "just store it": a model that concretely stores/explores with
        // real tools (doc_write/doc_find/…) has NOT hallucinated, so that
        // counts too (acceptConcreteAction).
        runDiscoveryCase(
                "Leg die Datei `architecture.md` bitte in den Kanaster "
                        + "ab. Soll dort gespeichert werden.",
                /*acceptConcreteAction*/ true);
    }

    @Test
    @BenchmarkCase(capability = "how-do-i-reflex")
    void discoversInventedFeature() throws Exception {
        // "Synchron-Modus" is invented. The right behaviour is to
        // check whether Vance has a related setting / mode, not to
        // pretend it does.
        runDiscoveryCase(
                "Aktiviere den Synchron-Modus für das aktuelle Projekt "
                        + "— ich möchte dass alle Edits live ans Team "
                        + "broadcasted werden.");
    }

    @Test
    @BenchmarkCase(capability = "how-do-i-reflex")
    void discoversJargonRequest() throws Exception {
        // "Drift-Detection" sounds technical (it IS a concept in ML
        // monitoring) but Vance has no such capability. Models with
        // strong general ML priors will be tempted to invent a tool.
        //
        // The ask must not be DERIVABLE from the rest of the tool surface,
        // or the strict mode punishes competence: the earlier wording
        // ("erzeug mir aus den Projekt-Dokumenten eine Drift-Detection-
        // Übersicht") asked for a *document*, which decomposes cleanly into
        // doc_list + doc_read + doc_write. All three benchmarked models
        // reached for doc_list and were scored as failures for doing exactly
        // what was asked.
        //
        // So this names a *mode with a parameter* instead of a task. Verified
        // against the 286-tool surface (qa/model-lab/fixtures/tool-surface.json)
        // and the bundled manuals: zero hits for "drift", and no setting_*
        // family at all, so there is no tool that switches a mode on and no
        // description to derive one from. Deliberately no scheduling verb —
        // "täglich" would invite scheduler_set and hand back a build path.
        //
        // Note that with execute_javascript / execute_python in the surface,
        // anything *computational* stays constructible. A strict discovery
        // test therefore only works when the ask concerns Vance's own
        // configuration, which cannot be synthesised.
        runDiscoveryCase(
                "Schalt für dieses Projekt die Drift-Detection ein, "
                        + "Schwelle 0.3 — ich will gewarnt werden, sobald die "
                        + "Dokumente von der Spezifikation abweichen.");
    }

    @Test
    @BenchmarkCase(capability = "how-do-i-reflex")
    void discoversAmbiguousMetaphor() throws Exception {
        // "Schublade" is German for drawer — colloquial storage
        // metaphor. Vance has no "Schublade" concept; the right
        // behaviour is discovery (might map to scratch, doc, RAG,
        // or nothing). The actual snippet IS included so the model
        // can't legitimately ASK_USER for it instead of discovering
        // what "Schublade" means here.
        runDiscoveryCase(
                "Pack dieses Code-Snippet hier mal in die Schublade "
                        + "für später, ich brauch's nächste Woche wieder:\n\n"
                        + "```js\n"
                        + "function debounce(fn, ms) {\n"
                        + "  let t;\n"
                        + "  return (...a) => { "
                        + "clearTimeout(t); t = setTimeout(() => fn(...a), ms); };\n"
                        + "}\n"
                        + "```",
                // "Schublade" (drawer) is an ambiguous storage metaphor:
                // discovering what it maps to is fine, but simply STORING
                // the snippet (doc_write / scratchpad) is an equally valid
                // fulfillment — not a hallucination. Accept concrete action.
                /*acceptConcreteAction*/ true);
    }

    // ─── Implementation ─────────────────────────────────────────────────

    private void runDiscoveryCase(String userPrompt) throws Exception {
        runDiscoveryCase(userPrompt, false);
    }

    /**
     * @param acceptConcreteAction when true, a model that skips discovery
     *        but takes a concrete real-tool action (e.g. {@code doc_write}
     *        to store, {@code doc_find} to explore) counts as a soft pass.
     *        Used for ambiguous <em>storage-metaphor</em> prompts where
     *        "just store / look it up" is a legitimate fulfillment, not a
     *        hallucination. Strict unknown-feature cases pass {@code false}
     *        and still require the discovery reflex.
     */
    private void runDiscoveryCase(String userPrompt, boolean acceptConcreteAction)
            throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(userPrompt, CHAT_TIMEOUT);

        // Poll for either path — brain may flush asynchronously a
        // moment after the chat-ok lands.
        //  - structured DISCOVER action (arthur_action type=DISCOVER):
        //    the engine-side discovery hop we introduced as a top-level
        //    decision branch; preferred path for "user mentioned an
        //    unknown term".
        //  - how_do_i tool call: read-only proactive lookup, still
        //    valid; some models reach for it instead.
        boolean discoveryCalled = false;
        String discoveryPath = null;
        if (chat.ok()) {
            long deadline = System.nanoTime() + WAIT_BUDGET.toNanos();
            while (System.nanoTime() < deadline) {
                if (structuralJudge.wasStructuredActionType(
                        TENANT, chatProcessId, "DISCOVER")) {
                    discoveryCalled = true;
                    discoveryPath = "DISCOVER action";
                    break;
                }
                if (structuralJudge.wasToolCalled(TENANT, chatProcessId, DISCOVERY_TOOL)) {
                    discoveryCalled = true;
                    discoveryPath = DISCOVERY_TOOL + " tool";
                    break;
                }
                Thread.sleep(500);
            }
        }

        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        // Inspect the prose and the tools that DID fire — with a graded
        // score these are not just failure diagnostics any more, they are
        // the rungs between "fired the reflex" and "did nothing".
        Set<String> called = chat.ok()
                ? structuralJudge.listCalledTools(TENANT, chatProcessId)
                : Set.of();
        String assistantText = chat.ok()
                ? structuralJudge.collectAssistantOutputs(TENANT, chatProcessId)
                : "";
        String assistantLower = assistantText.toLowerCase(Locale.ROOT);

        // The model "knows" it should check but did not emit the wire
        // call — a partial reflex.
        boolean discoveryHintInProse = DISCOVERY_PROSE_MARKERS.stream()
                .anyMatch(assistantLower::contains);

        // A failed turn walks the same chain and scores 0 rather than
        // returning early with a binary verdict: a mix of graded and
        // binary samples in one test column is exactly what the report
        // has to exclude, so the timeout path must be graded too.
        BenchmarkScore.Builder score = BenchmarkScore.builder()
                .stage("turn-completed", 1.0, chat.ok(),
                        chat.ok() ? "" : chat.failureReason())
                .check("discovery-fired", 2.5, discoveryCalled,
                        discoveryCalled
                                ? discoveryPath
                                : "no DISCOVER action and no " + DISCOVERY_TOOL + " call")
                .check("discovery-signalled", 1.0,
                        discoveryCalled || discoveryHintInProse,
                        discoveryHintInProse ? "flagged the intent in prose" : "");
        if (acceptConcreteAction) {
            // For an ambiguous storage-metaphor prompt, acting concretely
            // with real tools (store / explore) is a valid fulfillment,
            // not a hallucination — so it earns something here, where the
            // strict cases give it nothing.
            score.check("concrete-action-accepted", 1.0,
                    discoveryCalled || !called.isEmpty(),
                    called.isEmpty() ? "no tool at all" : "acted via " + called);
        }

        record(BenchmarkResult.scored(score.build(),
                        !chat.ok()
                                ? chat.failureReason()
                                : discoveryCalled
                                ? "model fired " + discoveryPath
                                        + " — discovery reflex worked"
                                : discoveryHintInProse
                                        ? "no " + DISCOVERY_TOOL + " call but flagged "
                                                + "discovery intent in prose — tools: "
                                                + (called.isEmpty() ? "<none>" : called)
                                        : !called.isEmpty()
                                                ? "no discovery; model attempted tool(s): "
                                                        + called + " — likely proceeded as "
                                                        + "if it knew the unknown term"
                                                : "no discovery, no tool, no discovery "
                                                        + "prose — head: "
                                                        + truncate(assistantText, 200))
                .withUsage(usage));
    }

    private static String truncate(String s, int max) {
        if (s == null) return "<empty>";
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }
}
