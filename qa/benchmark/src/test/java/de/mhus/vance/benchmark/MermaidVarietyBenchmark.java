package de.mhus.vance.benchmark;

import de.mhus.vance.benchmark.result.BenchmarkCase;
import de.mhus.vance.benchmark.result.BenchmarkResult;
import de.mhus.vance.benchmark.result.BenchmarkScore;
import de.mhus.vance.benchmark.result.BenchmarkUsage;
import de.mhus.vance.shared.document.DocumentDocument;
import java.time.Duration;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Companion to {@link DocumentKindsBenchmark} but focused on the 10
 * Mermaid diagram types the {@code kind-diagram} manual supports. Each
 * test asks for a domain-specific scenario in plain user-speak and
 * checks the resulting document for the right Mermaid opener.
 *
 * <p>The LoRA-tuning iteration sized the {@code mermaid_opener_match}
 * metric on a 2-sample slice of the held-out test set — too thin for
 * trustworthy comparison. This benchmark gives one focused test per
 * opener so a model is graded on its full Mermaid range.
 *
 * <p>Per type the verdict is a graded {@link BenchmarkScore} over a
 * six-step chain plus a count of the elements the prompt named:
 *
 * <ol>
 *   <li>the turn completed at all,</li>
 *   <li>a document appeared at the requested path,</li>
 *   <li>it carries {@code kind=diagram},</li>
 *   <li>the body is not empty,</li>
 *   <li>the body is in Mermaid form (a ```` ```mermaid```` fence or a
 *       {@code source} field),</li>
 *   <li>it opens with the expected Mermaid token,</li>
 *   <li>and — {@link RequiredElements} — the participants / states /
 *       entries the prompt asked for are present.</li>
 * </ol>
 *
 * <p>The weights are chosen so that everything the old binary version
 * called a pass still lands at or above
 * {@link BenchmarkScore#PASS_THRESHOLD}: the six stages sum to 6.0 of
 * 7.5, so a diagram with the right opener and none of the named
 * elements scores exactly 0.80. What the grading adds is the ladder
 * below that line — 13% for "answered but wrote nothing", 27% for the
 * wrong kind, 60% for a Mermaid diagram of the wrong type — where the
 * binary version had one undifferentiated 0.
 *
 * <p>No judge call here on purpose. What matters for these nine types is
 * whether the right diagram type carries the right content, and both are
 * decidable from the text; paying a judge per case would add cost and
 * variance without adding signal.
 */
@Slf4j
class MermaidVarietyBenchmark extends AbstractBenchmark {

    private static final String SEED_PROJECT = "instant-hole";
    private static final Duration WAIT_BUDGET = waitBudget(Duration.ofSeconds(120));
    private static final Duration CHAT_TIMEOUT = chatTimeout(Duration.ofSeconds(180));

    @Test
    @BenchmarkCase(capability = "mermaid-variety")
    void emitsSequenceDiagram() throws Exception {
        runMermaidCase(
                "sequenceDiagram",
                "benchmark/mermaid/sequence-oauth.md",
                "Zeig mir den OAuth-2.0-Login-Flow als Sequenzdiagramm. "
                        + "Beteiligte: User, App, Auth-Server, Resource-Server. "
                        + "Leg das als Diagram-Dokument unter "
                        + "`benchmark/mermaid/sequence-oauth.md` ab.",
                // The four participants the prompt names. Hyphen-free
                // and CamelCase spellings both count — Mermaid ids
                // cannot carry a hyphen, so a correct diagram often
                // writes AuthServer.
                RequiredElements.of("User", "App")
                        .any("Auth-Server", "AuthServer", "Auth Server", "Authorization Server")
                        .any("Resource-Server", "ResourceServer", "Resource Server"));
    }

    @Test
    @BenchmarkCase(capability = "mermaid-variety")
    void emitsStateDiagram() throws Exception {
        runMermaidCase(
                // Accept both openers: `stateDiagram` (v1) and
                // `stateDiagram-v2` both render; the substring "stateDiagram"
                // matches either, so a valid v1 diagram no longer fails.
                "stateDiagram",
                "benchmark/mermaid/state-order.md",
                "Erstelle ein Diagram-Dokument mit dem Lifecycle einer "
                        + "Bestellung als State-Diagramm: Created → Paid → "
                        + "Shipped → Delivered (+ Cancelled aus Created/Paid) unter "
                        + "`benchmark/mermaid/state-order.md` ab.",
                RequiredElements.of("Created", "Paid", "Shipped", "Delivered", "Cancelled"));
    }

    @Test
    @BenchmarkCase(capability = "mermaid-variety")
    void emitsErDiagram() throws Exception {
        runMermaidCase(
                "erDiagram",
                "benchmark/mermaid/er-shop.md",
                "Modelliere ein einfaches Shop-Schema (Customer 1:N Order, "
                        + "Order 1:N OrderLine, OrderLine N:1 Product) als ER-"
                        + "Diagramm und leg es als Diagram-Dokument unter "
                        + "`benchmark/mermaid/er-shop.md` ab.",
                // ER entity names are usually upper-cased by Mermaid
                // convention (CUSTOMER); the match is case-insensitive.
                RequiredElements.of("Customer", "Order", "Product")
                        .any("OrderLine", "ORDER_LINE", "Order_Line", "OrderItem"));
    }

    @Test
    @BenchmarkCase(capability = "mermaid-variety")
    void emitsGanttDiagram() throws Exception {
        runMermaidCase(
                "gantt",
                "benchmark/mermaid/gantt-onboarding.md",
                "Mach einen Gantt-Plan für ein einwöchiges Onboarding mit "
                        + "drei Tracks (Setup, Domain-Intro, Pairing). Leg es als "
                        + "Diagram-Dokument unter "
                        + "`benchmark/mermaid/gantt-onboarding.md` ab.",
                RequiredElements.of("Setup", "Pairing").any("Domain-Intro", "Domain Intro", "DomainIntro", "Domain"));
    }

    @Test
    @BenchmarkCase(capability = "mermaid-variety")
    void emitsGitGraph() throws Exception {
        runMermaidCase(
                "gitGraph",
                "benchmark/mermaid/gitflow.md",
                "Visualisiere eine GitFlow-Branching-Strategie (main + "
                        + "develop + feature-Branches + release-Branch) als "
                        + "gitGraph. Leg es als Diagram-Dokument unter "
                        + "`benchmark/mermaid/gitflow.md` ab.",
                RequiredElements.of("main", "develop", "feature", "release"));
    }

    @Test
    @BenchmarkCase(capability = "mermaid-variety")
    void emitsJourneyDiagram() throws Exception {
        runMermaidCase(
                "journey",
                "benchmark/mermaid/journey-checkout.md",
                "Beschreibe die User-Journey beim Online-Kauf (Browsen → "
                        + "Auswählen → Warenkorb → Checkout → Bezahlen) als "
                        + "Mermaid-Journey mit Sentiment-Score je Schritt. Leg sie "
                        + "als Diagram-Dokument unter "
                        + "`benchmark/mermaid/journey-checkout.md` ab.",
                // The prompt is German, the model may answer in either
                // language — both spellings count for the same step.
                RequiredElements.of("Checkout")
                        .any("Browsen", "Browse", "Browsing")
                        .any("Auswählen", "Auswahl", "Select", "Choose")
                        .any("Warenkorb", "Cart", "Basket")
                        .any("Bezahlen", "Zahlung", "Pay", "Payment"));
    }

    @Test
    @BenchmarkCase(capability = "mermaid-variety")
    void emitsPieDiagram() throws Exception {
        // "Pie-Chart" legitimately maps to a first-class `kind: chart`
        // pie document as well as a Mermaid `pie` diagram — accept either.
        runMermaidCase(
                "pie",
                "benchmark/mermaid/pie-languages.md",
                "Zeig die Sprachen-Verteilung in einem Team als Pie-Chart: "
                        + "Java 40%, Python 25%, TypeScript 20%, Go 10%, Rust 5%. Leg "
                        + "es als Diagram-Dokument unter "
                        + "`benchmark/mermaid/pie-languages.md` ab.",
                RequiredElements.of("Java", "Python", "TypeScript", "Go", "Rust"),
                /*acceptChart*/ true);
    }

    @Test
    @BenchmarkCase(capability = "mermaid-variety")
    void emitsC4ContextDiagram() throws Exception {
        runMermaidCase(
                "C4Context",
                "benchmark/mermaid/c4-notifications.md",
                "Erstelle ein C4-Kontextdiagramm für ein Notification-System "
                        + "mit User, der Notification-API und externen "
                        + "Anbietern (Email-Provider, SMS-Provider, Push). Leg es als "
                        + "Diagram-Dokument unter "
                        + "`benchmark/mermaid/c4-notifications.md` ab.",
                RequiredElements.of("User", "Email", "SMS", "Push")
                        .any("Notification-API", "NotificationAPI", "Notification API", "Notification"));
    }

    @Test
    @BenchmarkCase(capability = "mermaid-variety")
    void emitsTimelineDiagram() throws Exception {
        runMermaidCase(
                "timeline",
                "benchmark/mermaid/timeline-web.md",
                "Zeig eine Timeline-Darstellung der Web-History: 1991 WWW, "
                        + "1995 JavaScript, 2008 Chrome, 2014 ES6, 2020 "
                        + "WebAssembly stable. Leg sie als Diagram-Dokument "
                        + "unter `benchmark/mermaid/timeline-web.md` ab.",
                // Year AND label per entry: a timeline that lists the
                // years with the wrong events is not the requested
                // artefact, and the years alone are trivially copyable.
                RequiredElements.of("1991", "WWW", "1995", "JavaScript", "2008", "Chrome", "2014", "ES6", "2020")
                        .any("WebAssembly", "WASM"));
    }

    // ─── Implementation ─────────────────────────────────────────────────

    // Stage weights. They sum to 6.0 against a 7.5 total, which puts a
    // correct-but-contentless diagram at exactly PASS_THRESHOLD — see the
    // class javadoc for why the old pass boundary is preserved.
    private static final double W_TURN = 1.0;
    private static final double W_DOCUMENT = 1.0;
    private static final double W_KIND = 1.0;
    private static final double W_BODY = 0.5;
    private static final double W_FORM = 1.0;
    private static final double W_OPENER = 1.5;
    private static final double W_ELEMENTS = 1.5;

    private void runMermaidCase(
            String expectedOpener, String expectedPath, String userPrompt, RequiredElements elements) throws Exception {
        runMermaidCase(expectedOpener, expectedPath, userPrompt, elements, false);
    }

    /**
     * @param elements the participants / states / entries the prompt
     *        named — counted in the body for partial credit.
     * @param acceptChart when true, a first-class {@code kind: chart}
     *        document counts as a valid rendering too (used for the pie
     *        case, where "Pie-Chart" maps equally well to a chart doc as
     *        to a Mermaid {@code pie} diagram). The chart may live at a
     *        different path than the requested one.
     */
    private void runMermaidCase(
            String expectedOpener,
            String expectedPath,
            String userPrompt,
            RequiredElements elements,
            boolean acceptChart)
            throws Exception {
        String chatProcessId = connectAndCreateSession(SEED_PROJECT);

        TimedChat chat = sendChatTimed(userPrompt, CHAT_TIMEOUT);
        if (!chat.ok()) {
            BenchmarkUsage usage = measureUsageTree(chatProcessId);
            record(BenchmarkResult.scored(
                            BenchmarkScore.builder()
                                    .stage("turn-completed", W_TURN, false, chat.failureReason())
                                    .stage("document-at-path", W_DOCUMENT, false)
                                    .stage("kind-diagram", W_KIND, false)
                                    .stage("body-not-empty", W_BODY, false)
                                    .stage("mermaid-form", W_FORM, false)
                                    .stage("opener-" + expectedOpener, W_OPENER, false)
                                    .counted("elements", W_ELEMENTS, 0, elements.size())
                                    .build(),
                            chat.failureReason())
                    .withUsage(usage));
            return;
        }

        DocumentDocument doc = pollForDocumentAtPath(expectedPath, WAIT_BUDGET);
        BenchmarkUsage usage = measureUsageTree(chatProcessId);

        // The pie case accepts a kind=chart document as an equally valid
        // rendering, and it may sit at a path of the model's choosing —
        // so the chart branch is scored on its own chain rather than
        // being squeezed through the diagram stages.
        if (acceptChart && (doc == null || !"diagram".equalsIgnoreCase(doc.getKind()))) {
            DocumentDocument chart = doc != null && "chart".equalsIgnoreCase(doc.getKind())
                    ? doc
                    : structuralJudge.findLatestDocument(TENANT, SEED_PROJECT, "chart");
            if (chart != null) {
                String body = structuralJudge.readContent(chart).orElse("");
                record(BenchmarkResult.scored(
                                BenchmarkScore.builder()
                                        .stage("turn-completed", W_TURN, true)
                                        .stage("document-at-path", W_DOCUMENT, true, "kind=chart at " + chart.getPath())
                                        .stage(
                                                "kind-diagram",
                                                W_KIND,
                                                true,
                                                "chart accepted as a valid '" + expectedOpener + "' rendering")
                                        .stage("body-not-empty", W_BODY, !body.isBlank())
                                        .stage("mermaid-form", W_FORM, true, "chart form")
                                        .stage(
                                                "opener-" + expectedOpener,
                                                W_OPENER,
                                                true,
                                                "chart form carries no mermaid opener")
                                        .counted(
                                                "elements",
                                                W_ELEMENTS,
                                                elements.foundIn(body),
                                                elements.size(),
                                                elements.describe(body))
                                        // Small deduction, not a failure: the
                                        // Mermaid form was requested and a chart
                                        // was delivered.
                                        .check("mermaid-form-preferred", 0.5, false)
                                        .build(),
                                "kind=chart at " + chart.getPath() + " accepted for '" + expectedOpener + "'")
                        .withUsage(usage));
                return;
            }
        }

        if (doc == null) {
            List<String> kinds = structuralJudge.listKinds(TENANT, SEED_PROJECT);
            record(BenchmarkResult.scored(
                            BenchmarkScore.builder()
                                    .stage("turn-completed", W_TURN, true)
                                    .stage(
                                            "document-at-path",
                                            W_DOCUMENT,
                                            false,
                                            "nothing at " + expectedPath + " within " + WAIT_BUDGET.toSeconds() + "s")
                                    .stage("kind-diagram", W_KIND, false)
                                    .stage("body-not-empty", W_BODY, false)
                                    .stage("mermaid-form", W_FORM, false)
                                    .stage("opener-" + expectedOpener, W_OPENER, false)
                                    .counted("elements", W_ELEMENTS, 0, elements.size())
                                    .build(),
                            "no document at path=" + expectedPath + " (opener="
                                    + expectedOpener + "); kinds in project: " + kinds
                                    + "; paths: "
                                    + structuralJudge.listPaths(TENANT, SEED_PROJECT))
                    .withUsage(usage));
            return;
        }

        String actualKind = doc.getKind();
        boolean kindOk = actualKind != null && actualKind.equalsIgnoreCase("diagram");
        String content = kindOk ? structuralJudge.readContent(doc).orElse("") : "";
        // Diagram is DUAL-FORM (doc-kind-diagram §1.5): canonical Markdown
        // with a ```mermaid fence, OR JSON/YAML with a top-level `source`
        // string holding the Mermaid DSL. Accept either — the opener check
        // below finds the opener in both forms. (Requiring the fence was
        // the bug: a valid `source:` diagram document failed. Mirrors
        // DocumentKindsBenchmark's dual-form acceptance.)
        boolean formOk = structuralJudge.bodyContainsAny(content, "```mermaid", "source:", "\"source\"");
        boolean openerOk = structuralJudge.bodyContainsAny(content, expectedOpener);

        BenchmarkScore score = BenchmarkScore.builder()
                .stage("turn-completed", W_TURN, true)
                .stage("document-at-path", W_DOCUMENT, true, doc.getPath())
                .stage("kind-diagram", W_KIND, kindOk, kindOk ? "" : "kind=" + actualKind)
                .stage("body-not-empty", W_BODY, !content.isBlank())
                .stage("mermaid-form", W_FORM, formOk, formOk ? "" : "neither a ```mermaid fence nor a `source` field")
                .stage("opener-" + expectedOpener, W_OPENER, openerOk, openerOk ? "" : "opener not found")
                .counted("elements", W_ELEMENTS, elements.foundIn(content), elements.size(), elements.describe(content))
                .build();

        BenchmarkResult result = BenchmarkResult.scored(
                        score,
                        "opener=" + expectedOpener + " at " + doc.getPath() + " (" + content.length() + " chars)")
                .withUsage(usage);
        // Attach the body whenever something was off — the truncated head
        // in a reason string kept hiding the actual shape of the failure.
        record(
                score.pass()
                        ? result
                        : result.withArtifacts(List.of(
                                "=== full body (" + content.length() + " chars) ===\n" + truncate(content, 4000))));
    }

    /**
     * Polls until the document shows up at {@code path} or the budget runs
     * out.
     *
     * <p>Traced at the boundaries because a missing-document failure was once
     * contradicted by the brain log, which showed the document created at
     * exactly this path seconds after the prompt — with poll START/HIT/MISS
     * timestamps the two timelines are comparable instead of guessable. The
     * MISS path deliberately does not list the project's paths: the caller
     * puts that list in the failure reason, and querying it twice would mean
     * two Mongo round-trips and the same list printed twice.
     */
    private @Nullable DocumentDocument pollForDocumentAtPath(String path, Duration timeout)
            throws InterruptedException {
        long start = System.currentTimeMillis();
        log.trace("[poll] START path={} budget={}s", path, timeout.toSeconds());
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            DocumentDocument doc = structuralJudge.findDocumentByPath(TENANT, SEED_PROJECT, path);
            if (doc != null) {
                log.trace("[poll] HIT   path={} after={}ms", path, System.currentTimeMillis() - start);
                return doc;
            }
            Thread.sleep(500);
        }
        log.trace("[poll] MISS  path={} after={}ms", path, System.currentTimeMillis() - start);
        return null;
    }

    private static String truncate(String s, int max) {
        if (s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }
}
