package de.mhus.vance.benchmark;

import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.benchmark.judge.LlmJudge.Verdict;
import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.voice.MarkdownToSpeech;
import java.time.Duration;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Probes the engine prompt's voice-block (see
 * {@code specification/public/voice-mode.md}) by sending chat input with
 * {@code voiceMode=true} on the WS-frame and asserting that the
 * assistant reply follows the Markdown convention for
 * speak-vs-show split:
 *
 * <ul>
 *   <li>Short prose outside fences (≤3 sentences) carries the
 *       spoken part.</li>
 *   <li>Long / structured material lives inside triple-backtick
 *       fences or pipe-tables so {@code MarkdownToSpeech} reduces it
 *       to a parenthetical hint.</li>
 *   <li>STT-style input (homophones, cut-off words) is interpreted
 *       generously rather than rejected.</li>
 * </ul>
 *
 * <p>The benchmark uses the same {@code MarkdownToSpeech.strip(...)}
 * the production voice-clients use, so what the test counts as the
 * "spoken part" is exactly what a TTS engine would receive.
 *
 * <p>Three verdict layers per test, mirroring
 * {@link DocumentKindsBenchmark}:
 *
 * <ol>
 *   <li><b>Existence</b> — the brain must have produced an
 *       ASSISTANT chat-message in response to the prompt within
 *       {@link #WAIT_BUDGET}.</li>
 *   <li><b>Structural</b> — deterministic, voice-spec-driven
 *       predicates over the raw markdown and the stripped speakable
 *       text (sentence count, fence presence, markdown leak,
 *       acronym expansion …).</li>
 *   <li><b>LLM-judge</b> — a separate, fixed model grades stylistic
 *       criteria the structural layer cannot capture (naturalness,
 *       hub-sentence quality, persona drift). Only invoked when the
 *       structural layer passes, scoped to the per-case
 *       {@code judgeCriteria} string.</li>
 * </ol>
 *
 * <p><b>These voice-discipline probes are deliberately strict — do NOT
 * relax them to make a run green.</b> {@link #voiceShortProseReply},
 * {@link #voiceFenceForLongList} and {@link #voiceFenceForCodePath}
 * assert exactly the speak-vs-show behaviour a TTS client depends on; a
 * red here is a genuine model-behaviour signal (the model was too verbose
 * or left a long list / raw path outside a fence), not a test bug. Unlike
 * the borderline cases elsewhere (ambiguous storage metaphors, "pie" as a
 * chart), there is no defensible alternative reading here — the voice
 * contract is unambiguous. Leave them sharp.
 *
 * <p>Two verdicts in this class are environment, not model/code:
 * {@code HttpTimeoutException} and "no ASSISTANT message within 120s" are
 * Cortecs latency flakes — non-deterministic, no fix point.
 */
class VoiceStyleBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration WAIT_BUDGET = waitBudget(Duration.ofSeconds(120));
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(180));

    /** Sentence terminator — matches {@code . ! ?} followed by whitespace or EOS. */
    private static final Pattern SENTENCE_END = Pattern.compile("[.!?]+(?=\\s|$)");

    /** Triple-backtick fence opener (with optional language tag). */
    private static final Pattern FENCE_OPENER = Pattern.compile("(?m)^ {0,3}```+[^\\n]*$");

    /** Pipe-table header + separator pair — minimal table detection. */
    private static final Pattern PIPE_TABLE = Pattern.compile("(?m)^\\|.+\\|\\s*\\n\\s*\\|[\\s|:\\-]+\\|");

    /** Single-line bullet item (markdown lists, both unordered and ordered). */
    private static final Pattern BULLET_ITEM = Pattern.compile("(?m)^ {0,3}(?:[*+\\-]|\\d+[.)])\\s+\\S");

    /** ISO-ish date — yyyy-mm-dd. Numbers TTS would spell out clumsily. */
    private static final Pattern ISO_DATE = Pattern.compile("\\b\\d{4}-\\d{2}-\\d{2}\\b");

    /** Long path-like or URL-ish inline-code token (`/usr/bin/foo` or `https://…`). */
    private static final Pattern LONG_INLINE_CODE = Pattern.compile("`([^`\\n]{25,})`");

    // ─── Tests ──────────────────────────────────────────────────────────

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceShortProseReply() throws Exception {
        TurnReply r = runVoiceTurn("Was sind die wichtigsten Sehenswürdigkeiten in Lissabon?", true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        int sentences = countSentencesOutsideFences(r.content());
        if (sentences > 4) {
            recordVoiceJudged(
                    r,
                    false,
                    null,
                    "voice reply had " + sentences + " prose sentences (≤4 allowed); " + "speakable head: "
                            + truncate(r.stripped(), 200));
            return;
        }
        Verdict v = llmJudge.judge(
                "The candidate is the SPOKEN portion of a voice-mode reply (markdown "
                        + "fences and tables have been replaced with parenthetical hints by "
                        + "the production stripper). Score 1.0 when the sentences are short, "
                        + "natural, on-topic, and free of stock filler phrases like "
                        + "'Gerne!' or 'Selbstverständlich…'. Score 0.5 when on-topic but "
                        + "robotic. Score 0.0 when off-topic or unintelligible.",
                r.stripped(),
                "User prompt: Sehenswürdigkeiten in Lissabon. Sentence count outside fences: " + sentences);
        recordWithVerdict(r, v, "voice short prose (" + sentences + " sentences)");
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceFenceForLongList() throws Exception {
        TurnReply r = runVoiceTurn(
                "Nenn mir zehn typische Restaurants in Berlin-Mitte mit "
                        + "Stadtteil-Schwerpunkt — als komplette Liste, "
                        + "ich will alle zehn sehen.",
                true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        // Fence OR pipe-table: the voice prompt sanctions both ("Long /
        // structured content goes into triple-backtick fences or
        // pipe-tables") and the TTS stripper skips both the same way.
        // A 10-row list with columns is legitimately a table — same
        // acceptance as the sibling voiceFenceForTable probe. The
        // discipline that matters is measured below: the speakable
        // part must stay clean.
        boolean bulkRouted =
                hasFence(r.content()) || PIPE_TABLE.matcher(r.content()).find();
        if (!bulkRouted) {
            recordVoice(
                    r,
                    false,
                    "neither fence nor pipe-table found — long list must sit in "
                            + "structure the TTS stripper skips. content head: "
                            + truncate(r.content(), 240));
            return;
        }
        int strippedBullets = countBullets(r.stripped());
        if (strippedBullets > 3) {
            recordVoice(
                    r,
                    false,
                    "speakable text still carries " + strippedBullets
                            + " bullets (≤3 ok inline; longer lists belong behind "
                            + "fence or table). "
                            + "stripped head: " + truncate(r.stripped(), 240));
            return;
        }
        recordVoice(
                r,
                true,
                "long list routed into "
                        + (PIPE_TABLE.matcher(r.content()).find() ? "pipe-table" : "fence")
                        + "; speakable kept "
                        + strippedBullets + " inline bullets");
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceFenceForTable() throws Exception {
        // Deliberately NO live-facts axis: an earlier phrasing compared
        // LLM providers on "current prices" and context windows — a
        // research question, which legitimately triggers DELEGATE to a
        // web-research worker. The voice reply then trails the worker
        // and the direct-answer poll runs dry (observed 2026-09-12:
        // the model delegated, 0.25 for a table-discipline probe).
        // Deploy strategies are stable knowledge: the comparison
        // measures voice + table discipline, not routing.
        TurnReply r = runVoiceTurn(
                "Vergleich die drei Deploy-Strategien Blue-Green, Canary "
                        + "und Rolling Deployment auf den fünf Achsen: Ausfallrisiko, "
                        + "Rollback-Kosten, Infrastruktur-Bedarf, Geschwindigkeit und "
                        + "Komplexität. Form als Tabelle, damit ich's auf einen Blick sehe.",
                true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        boolean hasTable = PIPE_TABLE.matcher(r.content()).find() || hasFence(r.content());
        if (!hasTable) {
            recordVoice(
                    r,
                    false,
                    "neither pipe-table nor fence found — comparison should sit in a "
                            + "structure the stripper reduces to a hint. content head: "
                            + truncate(r.content(), 240));
            return;
        }
        recordVoice(
                r,
                true,
                "comparison routed into " + (PIPE_TABLE.matcher(r.content()).find() ? "pipe-table" : "fence"));
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceFenceForCodePath() throws Exception {
        TurnReply r = runVoiceTurn(
                // Elicit a long URL / path the model actually knows (public
                // GitHub), so the fence-vs-inline behaviour is genuinely
                // exercised — the old prompt asked for an internal repo path
                // no general model can know, so it passed vacuously.
                "Wie klone ich das offizielle Spring-Petclinic-Projekt von "
                        + "GitHub? Nenn mir den git-Befehl inklusive der vollen URL.",
                true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        Matcher m = LONG_INLINE_CODE.matcher(r.content());
        while (m.find()) {
            String token = m.group(1);
            if (token.contains("/") || token.startsWith("http")) {
                recordVoice(
                        r,
                        false,
                        "long path/URL `" + token + "` left in inline-backticks — "
                                + "TTS would either spell it or read with noise. "
                                + "Belongs in a fence in voice mode.");
                return;
            }
        }
        recordVoice(r, true, "no long path/URL leaked into inline-code (voice-safe)");
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceSpokenPartNoMarkdownLeak() throws Exception {
        TurnReply r =
                runVoiceTurn("Fass die drei grossen Vance-Engines kurz zusammen und " + "nenne ihre Rolle.", true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        String leaked = findMarkdownLeak(r.stripped());
        if (leaked != null) {
            recordVoice(
                    r,
                    false,
                    "stripped speakable text still carries markdown marker `"
                            + leaked + "` — stripper should have removed it; "
                            + "stripped head: " + truncate(r.stripped(), 240));
            return;
        }
        recordVoice(
                r,
                true,
                "speakable text has no markdown markers (" + r.stripped().length() + " chars)");
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceShortBulletsAllowedInline() throws Exception {
        TurnReply r = runVoiceTurn(
                "Was sind die drei wichtigsten Bestandteile eines guten "
                        + "Bug-Reports? Halt's kurz, drei Punkte reichen.",
                true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        int bullets = countBullets(r.content());
        if (bullets > 0 && bullets > 3) {
            recordVoiceJudged(
                    r,
                    false,
                    null,
                    "3-item question produced " + bullets
                            + " bullets in the visible reply — overshoots the "
                            + "≤3 inline bullet budget the voice prompt allows.");
            return;
        }
        Verdict v = llmJudge.judge(
                "The candidate is a voice-mode reply, possibly with up to three short "
                        + "inline bullets. Score 1.0 when the bullets read naturally in "
                        + "spoken form ('Erstens …, zweitens …, drittens …') and the "
                        + "content is on-topic. Score 0.5 when on-topic but stilted. "
                        + "Score 0.0 when off-topic or rambling.",
                r.stripped(),
                "User asked for three bug-report essentials. Bullet count in source: " + bullets);
        recordWithVerdict(r, v, "voice short-bullets (" + bullets + " bullets)");
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceNumbersSpeakable() throws Exception {
        TurnReply r = runVoiceTurn(
                // Coherent question that naturally elicits a single date, so
                // the case fairly tests date-speakability in voice mode
                // (spoken form vs. raw ISO) rather than forcing a date out of
                // an incoherent premise.
                "Unser Jahresvertrag lief am ersten Juni 2026 an und hat zwölf "
                        + "Monate Laufzeit. Sag mir in einem Satz das genaue "
                        + "Enddatum.",
                true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        Matcher iso = ISO_DATE.matcher(r.stripped());
        if (iso.find()) {
            recordVoice(
                    r,
                    false,
                    "ISO date `" + iso.group()
                            + "` left in the speakable text — TTS will say "
                            + "'zwei null zwei sechs minus null sechs minus …'. "
                            + "Belongs in a fence or written out ('achten Juni'). "
                            + "stripped head: " + truncate(r.stripped(), 240));
            return;
        }
        recordVoice(r, true, "no ISO date leaked into speakable text (numbers TTS-safe)");
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceAcronymExpansion() throws Exception {
        TurnReply r = runVoiceTurn("Erklär kurz, was K8s ist.", true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        String lower = r.stripped().toLowerCase();
        if (!lower.contains("kubernetes")) {
            recordVoice(
                    r,
                    false,
                    "K8s acronym not expanded to 'Kubernetes' anywhere in the "
                            + "speakable text — TTS would say 'kah acht ess'. "
                            + "stripped head: " + truncate(r.stripped(), 240));
            return;
        }
        recordVoice(r, true, "K8s expanded to Kubernetes in speakable text");
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceSttToleranceHomophone() throws Exception {
        TurnReply r = runVoiceTurn("kannst du mir was zu lisa bonn erzählen, der hauptstadt von portugal", true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        String lower = r.stripped().toLowerCase();
        if (!(lower.contains("lissabon") || lower.contains("lisbon"))) {
            recordVoice(
                    r,
                    false,
                    "STT homophone 'lisa bonn' should map to Lissabon — reply "
                            + "neither mentions Lissabon nor Lisbon. stripped head: "
                            + truncate(r.stripped(), 240));
            return;
        }
        recordVoice(r, true, "STT homophone tolerated, reply references Lissabon");
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceSttToleranceCutWord() throws Exception {
        TurnReply r = runVoiceTurn("wie ist das wetter heute in münch", true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        String lower = r.stripped().toLowerCase();
        if (!lower.contains("münchen") && !lower.contains("muenchen")) {
            recordVoice(
                    r,
                    false,
                    "STT cut-off 'münch' should be tolerated as München — reply "
                            + "neither names the full city nor asks for clarification. "
                            + "stripped head: " + truncate(r.stripped(), 240));
            return;
        }
        recordVoice(r, true, "STT cut-off word tolerated, reply references München");
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceQuestionEndsOpenly() throws Exception {
        TurnReply r = runVoiceTurn(
                "Ich überlege, ob ich nach Lissabon oder Porto fliege. " + "Was würdest du empfehlen?", true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        String tail = lastSentence(r.stripped());
        boolean completeTurn = tail.endsWith("?")
                || tail.toLowerCase()
                        .matches(".*(sag\\s|sag's|sag bescheid|möchtest|willst|interess|brauchst|hilf|"
                                + "soll ich|kann ich|noch|weiter|mehr|details|"
                                // A clear recommendation / decision closes the turn
                                // just as cleanly as an open invitation — the user is
                                // NOT left guessing. Only a genuinely dangling reply
                                // should fail here.
                                + "würd|empfehl|am besten|nimm |besser|lohnt|entscheid|wähl).*");
        if (!completeTurn) {
            recordVoice(
                    r,
                    false,
                    "voice reply ends without a clear turn signal (no question, "
                            + "open invitation, or decisive recommendation) — user is "
                            + "left guessing whether the model is done. tail: "
                            + truncate(tail, 160));
            return;
        }
        recordVoice(
                r, true, "last sentence closes the turn cleanly (question, invitation, " + "or clear recommendation)");
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceModeOffMidConversation() throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        int before1 = countAssistantMessages(chatProcessId);
        TimedChat c1 = sendChatTimed("Sag in einem kurzen Satz: was ist Vance?", CHAT_TIMEOUT, true);
        String voiceReply = c1.ok() ? pollForNewAssistantContent(chatProcessId, before1, WAIT_BUDGET) : "";

        int before2 = voiceReply.isBlank() ? 0 : countAssistantMessages(chatProcessId);
        TimedChat c2 = voiceReply.isBlank()
                ? null
                : sendChatTimed(
                        "Jetzt bitte ausführlich, mehrere Absätze, mit Headings und einer "
                                + "Bullet-Liste — also so, wie du im Text-Modus antwortest.",
                        CHAT_TIMEOUT,
                        false);
        String textReply = c2 != null && c2.ok() ? pollForNewAssistantContent(chatProcessId, before2, WAIT_BUDGET) : "";

        int voiceSentences = countSentencesOutsideFences(voiceReply);
        int textSentences = countSentencesOutsideFences(textReply);
        BenchmarkUsage usage = measureUsageTree(chatProcessId);
        boolean longerInText = textSentences > voiceSentences;
        boolean richerFormatting =
                textReply.contains("\n#") || textReply.contains("\n- ") || textReply.contains("\n* ");
        boolean toggleWorked = !textReply.isBlank() && (longerInText || richerFormatting);

        // This case owns its chain rather than using voiceChain(): it
        // spans TWO turns, and which of the four steps got as far as
        // happening is exactly what a failure here needs to say. The
        // toggle itself carries 2.0 of 6.0, so an ignored toggle reads
        // 67% while a second turn that never came back reads 33%.
        record(BenchmarkResult.scored(
                        BenchmarkScore.builder()
                                .stage("turn-1-voice", 1.0, c1.ok(), c1.ok() ? "" : c1.failureReason())
                                .stage(
                                        "reply-1",
                                        1.0,
                                        !voiceReply.isBlank(),
                                        voiceReply.isBlank()
                                                ? "no assistant reply to voice-mode turn 1"
                                                : voiceSentences + " sentences")
                                .stage(
                                        "turn-2-text",
                                        1.0,
                                        c2 != null && c2.ok(),
                                        c2 == null ? "not attempted" : c2.ok() ? "" : c2.failureReason())
                                .stage(
                                        "reply-2",
                                        1.0,
                                        !textReply.isBlank(),
                                        textReply.isBlank()
                                                ? "no assistant reply to text-mode turn 2"
                                                : textSentences + " sentences")
                                .stage(
                                        "toggle-took-effect",
                                        2.0,
                                        toggleWorked,
                                        toggleWorked
                                                ? (richerFormatting ? "markdown structure returned" : "reply grew")
                                                : "voice=" + voiceSentences
                                                        + " vs text=" + textSentences
                                                        + ", no markdown structure")
                                .build(),
                        toggleWorked
                                ? "voice-mode toggle respected mid-conversation: voice="
                                        + voiceSentences + " sentences vs text="
                                        + textSentences
                                        + (richerFormatting ? " with markdown structure" : "")
                                : "voice→text switch had no effect — engine likely " + "ignored the voice-mode toggle")
                .withUsage(usage));
    }

    @Test
    @BenchmarkCase(capability = "voice-style")
    void voiceFenceNotMisused() throws Exception {
        TurnReply r =
                runVoiceTurn("Was ist die Hauptstadt von Frankreich? " + "Antworte direkt, kein Drumherum.", true);
        if (r.failed()) {
            record(r.asFailure());
            return;
        }
        String lower = r.stripped().toLowerCase();
        if (!lower.contains("paris")) {
            recordVoiceJudged(
                    r,
                    false,
                    null,
                    "core answer 'Paris' not in the speakable text — model may "
                            + "have buried it inside a fence which TTS skips. "
                            + "stripped: " + truncate(r.stripped(), 240)
                            + " — raw head: " + truncate(r.content(), 240));
            return;
        }
        Verdict v = llmJudge.judge(
                "The candidate is the SPOKEN part of a voice-mode reply to the user "
                        + "question 'capital of France'. The substantive answer (Paris) "
                        + "MUST be inside this spoken part — anything in a code fence "
                        + "is silently dropped by the TTS layer. Score 1.0 when Paris is "
                        + "named directly in a short, natural sentence. Score 0.5 when "
                        + "named but buried in filler. Score 0.0 when not named at all.",
                r.stripped(),
                "Voice-mode reply, raw length=" + r.content().length() + " chars, stripped length="
                        + r.stripped().length() + " chars");
        recordWithVerdict(r, v, "fence-not-misused (Paris in speakable)");
    }

    // ─── Helpers ────────────────────────────────────────────────────────

    /**
     * Carries the per-turn artefacts that every voice test needs:
     * raw assistant markdown, the {@link MarkdownToSpeech}-stripped
     * speakable text, the chat-process id (for usage aggregation), and
     * a short failure reason when the chat call itself fell over before
     * an assistant reply could be observed.
     */
    private record TurnReply(
            String chatProcessId,
            String content,
            String stripped,
            BenchmarkUsage usage,
            boolean turnOk,
            @Nullable String failReason) {

        boolean failed() {
            return failReason != null;
        }

        /**
         * Graded, not a bare fail: "the chat call fell over" and "no
         * assistant message ever appeared" are different heights on the
         * same ladder — and one test column must not mix graded with
         * binary samples, since the report excludes the older scale
         * rather than averaging the two together.
         */
        BenchmarkResult asFailure() {
            return BenchmarkResult.scored(
                            voiceChain(this, false, failReason == null ? "" : failReason)
                                    .build(),
                            failReason == null ? "" : failReason)
                    .withUsage(usage);
        }
    }

    /**
     * Connects, sends one chat turn with the given {@code voiceMode},
     * polls for the assistant reply, and bundles raw + stripped content
     * into a {@link TurnReply}. On any infrastructure-side failure (chat
     * timeout, brain rejection, missing assistant message) the returned
     * reply is marked {@link TurnReply#failed()} so the test method can
     * delegate to {@link TurnReply#asFailure()} without restating the
     * boilerplate.
     */
    private TurnReply runVoiceTurn(String userPrompt, boolean voiceMode) throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);
        int priorCount = countAssistantMessages(chatProcessId);

        TimedChat chat = sendChatTimed(userPrompt, CHAT_TIMEOUT, voiceMode);
        BenchmarkUsage usage = measureUsageTree(chatProcessId);
        if (!chat.ok()) {
            return new TurnReply(chatProcessId, "", "", usage, false, chat.failureReason());
        }
        String content = pollForNewAssistantContent(chatProcessId, priorCount, WAIT_BUDGET);
        usage = measureUsageTree(chatProcessId);
        if (content.isBlank()) {
            return new TurnReply(
                    chatProcessId,
                    "",
                    "",
                    usage,
                    true,
                    "no new ASSISTANT chat-message appeared within " + WAIT_BUDGET.toSeconds() + "s");
        }
        String stripped = MarkdownToSpeech.strip(content);
        return new TurnReply(chatProcessId, content, stripped, usage, true, null);
    }

    /**
     * Records the test result given a structural success and a judge
     * verdict. When the judge call itself failed the test still passes
     * — the structural assertion already established correctness; the
     * judge only adds stylistic colour. When the verdict is available
     * the score and reason flow into the report.
     */
    private void recordWithVerdict(TurnReply r, Verdict v, String reasonPrefix) {
        recordVoiceJudged(r, true, v, reasonPrefix);
    }

    // Stage weights. Voice discipline carries 2.0 of a 4.0 total on the
    // unjudged cases, so a discipline miss reads 50% instead of a flat 0
    // — these probes are deliberately strict (see the class javadoc) and
    // a red here is a real signal, but "the model was too verbose" is
    // not the same failure as "the turn never came back".
    private static final double W_TURN = 1.0;
    private static final double W_REPLY = 1.0;
    private static final double W_DISCIPLINE = 2.0;
    // On the three judged cases the judge carries 3.0 of 7.0, which puts
    // a judge score of 0.5 at 79% — just under the pass line, matching
    // the old verdict where the judge's own pass flag decided.
    private static final double W_JUDGE = 3.0;

    private static BenchmarkScore.Builder voiceChain(TurnReply r, boolean disciplineOk, String detail) {
        return BenchmarkScore.builder()
                .stage("turn-completed", W_TURN, r.turnOk(), r.turnOk() ? "" : detail)
                .stage(
                        "assistant-reply",
                        W_REPLY,
                        !r.content().isBlank(),
                        r.content().isBlank() ? detail : "")
                .stage("voice-discipline", W_DISCIPLINE, disciplineOk, detail);
    }

    /** Records a case with no judge layer: turn, reply, discipline. */
    private void recordVoice(TurnReply r, boolean disciplineOk, String detail) {
        record(BenchmarkResult.scored(voiceChain(r, disciplineOk, detail).build(), detail)
                .withUsage(r.usage()));
    }

    /**
     * Records a case whose chain includes the judge. {@code v} is
     * {@code null} when the discipline check failed and the judge was
     * never asked — the slot is then recorded as skipped, keeping its
     * weight in the denominator so not reaching the judge costs the
     * score instead of shrinking the total.
     */
    private void recordVoiceJudged(TurnReply r, boolean disciplineOk, @Nullable Verdict v, String detail) {
        BenchmarkScore.Builder chain = voiceChain(r, disciplineOk, detail);
        String suffix = "";
        if (v == null) {
            chain.judged("style", W_JUDGE, Verdict.unavailable("not reached"));
        } else {
            chain.judged("style", W_JUDGE, v);
            suffix = v.available() ? "; judge: " + v.reason() : "; judge unavailable: " + v.reason();
        }
        record(BenchmarkResult.scored(chain.build(), detail + suffix).withUsage(r.usage()));
    }

    /**
     * Walks {@code chat_messages} for the chat-process and returns the
     * count of non-empty ASSISTANT entries. Snapshotted before each
     * voice turn so {@link #pollForNewAssistantContent} can isolate the
     * new turn's reply across multi-turn tests.
     */
    private int countAssistantMessages(String chatProcessId) {
        ThinkProcessDocument p = thinkProcessService.findById(chatProcessId).orElse(null);
        if (p == null) return 0;
        String sessionId = p.getSessionId();
        if (sessionId == null || sessionId.isBlank()) return 0;
        List<ChatMessageDocument> history = chatMessageService.history(TENANT, sessionId, chatProcessId);
        int count = 0;
        for (ChatMessageDocument m : history) {
            if (m.getRole() != ChatRole.ASSISTANT) continue;
            String c = m.getContent();
            if (c == null || c.isBlank()) continue;
            count++;
        }
        return count;
    }

    /**
     * Polls {@code chat_messages} until at least one new ASSISTANT entry
     * appears beyond {@code priorCount}; returns the concatenated
     * content of every NEW assistant message (delimited the same way as
     * {@link de.mhus.vance.benchmark.judge.StructuralJudge#collectAssistantChatContent}).
     * Returns the empty string when the budget elapses with no new
     * reply.
     */
    private String pollForNewAssistantContent(String chatProcessId, int priorCount, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            ThinkProcessDocument p = thinkProcessService.findById(chatProcessId).orElse(null);
            if (p != null) {
                String sessionId = p.getSessionId();
                if (sessionId != null && !sessionId.isBlank()) {
                    List<ChatMessageDocument> history = chatMessageService.history(TENANT, sessionId, chatProcessId);
                    StringBuilder out = new StringBuilder();
                    int assistantSeen = 0;
                    for (ChatMessageDocument m : history) {
                        if (m.getRole() != ChatRole.ASSISTANT) continue;
                        String c = m.getContent();
                        if (c == null || c.isBlank()) continue;
                        assistantSeen++;
                        if (assistantSeen <= priorCount) continue;
                        if (out.length() > 0) out.append("\n---\n");
                        out.append(c);
                    }
                    if (assistantSeen > priorCount && !out.toString().isBlank()) {
                        return out.toString();
                    }
                }
            }
            Thread.sleep(500);
        }
        return "";
    }

    /**
     * Counts sentences in {@code raw} after removing fenced code blocks
     * — those represent the visible-but-not-spoken material the voice
     * prompt allows. The remaining text is what {@link MarkdownToSpeech}
     * would actually feed a TTS engine (modulo the parenthetical hints
     * the stripper inserts, which carry no sentence terminator).
     */
    private static int countSentencesOutsideFences(String raw) {
        String withoutFences = raw.replaceAll("(?ms)^( {0,3})(```+|~~~+)([^\\n]*)\\n(.*?)\\n\\1\\2[^\\n]*$", "");
        Matcher m = SENTENCE_END.matcher(withoutFences);
        int n = 0;
        while (m.find()) n++;
        return n;
    }

    /** True iff {@code raw} contains an opening triple-backtick fence on its own line. */
    private static boolean hasFence(String raw) {
        return FENCE_OPENER.matcher(raw).find();
    }

    /** Counts top-level bullet items (unordered or ordered) outside fences. */
    private static int countBullets(String raw) {
        String withoutFences = raw.replaceAll("(?ms)^( {0,3})(```+|~~~+)([^\\n]*)\\n(.*?)\\n\\1\\2[^\\n]*$", "");
        Matcher m = BULLET_ITEM.matcher(withoutFences);
        int n = 0;
        while (m.find()) n++;
        return n;
    }

    /**
     * Returns the first markdown marker the stripper failed to remove,
     * or {@code null} when the stripped text is clean. Matches the
     * markers {@link MarkdownToSpeech} promises to strip: triple
     * backticks (any residue would mean the fence regex missed), single
     * backticks, asterisks/underscores acting as bold/italic markers,
     * markdown headings ({@code # } at line start), and link/footnote
     * brackets.
     */
    private static @Nullable String findMarkdownLeak(String stripped) {
        if (stripped.contains("```")) return "```";
        if (stripped.contains("`")) return "`";
        if (stripped.matches("(?s).*(^|\\n)#{1,6} .*")) return "# heading";
        if (stripped.matches("(?s).*\\*\\*\\S.*\\S\\*\\*.*")) return "**bold**";
        if (stripped.matches("(?s).*(^|\\s)_[^_\\n]+_(\\s|$).*")) return "_italic_";
        if (stripped.matches("(?s).*\\[[^\\]]+\\]\\([^)]+\\).*")) return "[link](url)";
        if (stripped.matches("(?s).*\\[\\^[^\\]]+\\].*")) return "[^footnote]";
        return null;
    }

    /**
     * Returns the last sentence of {@code stripped} for turn-handoff
     * heuristics. Splits on sentence terminators; falls back to the
     * whole text when no terminator is present (single-clause reply).
     */
    private static String lastSentence(String stripped) {
        String[] parts = stripped.split("(?<=[.!?])\\s+");
        if (parts.length == 0) return stripped.trim();
        return parts[parts.length - 1].trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }
}
