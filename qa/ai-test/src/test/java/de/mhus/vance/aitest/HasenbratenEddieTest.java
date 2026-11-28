package de.mhus.vance.aitest;

import de.mhus.vance.shared.inbox.MaximegalonDocument;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * End-to-end Eddie counterpart to {@link HasenbratenAiTest}. Same
 * user request — "suche bitte ein rezept fuer hasenbraten" — but
 * routed through Eddie's hub session instead of a regular Arthur
 * project. The flow exercises the full Eddie-pipeline:
 *
 * <ol>
 *   <li>Connect + open a session in {@code _user_wile.coyote} (the
 *       per-user hub project, kind=SYSTEM, runs the Eddie engine).</li>
 *   <li>Eddie greets — same {@code EddieEngine.start} we test in
 *       {@link EddieHubTest} but here we move past the greeting.</li>
 *   <li>User asks for a recipe. Eddie's LLM emits a structured
 *       {@code DELEGATE_PROJECT} action: a fresh worker project gets
 *       provisioned via {@code project_create} with a regular Arthur
 *       chat-engine, registered as Eddie's child for ProcessEvent
 *       routing.</li>
 *   <li>The worker Arthur (in turn) {@code DELEGATE}s to a Ford
 *       worker via the {@code web-research} recipe, which fetches
 *       the recipe and {@code RELAY}s it back as Arthur's voice in
 *       the worker project.</li>
 *   <li>Arthur transitions to BLOCKED → ProcessEvent fires up to
 *       Eddie with the enriched child-reply.</li>
 *   <li>Eddie's LLM picks the right output mode:
 *       <ul>
 *         <li><b>RELAY</b>: short / spoken-friendly reply → Eddie
 *             persists the worker's content under her own
 *             process-id (engine copies verbatim, zero LLM tokens).</li>
 *         <li><b>RELAY_INBOX</b>: long / structured reply (the
 *             typical recipe case) → engine creates an inbox item
 *             with the worker's content and Eddie speaks a short
 *             announcement.</li>
 *       </ul>
 *       Both paths satisfy the test — the architectural promise is
 *       that the recipe content reaches the user, either by voice
 *       or via the inbox, surfaced by Eddie.</li>
 * </ol>
 *
 * <p>The test is deliberately tolerant of which output path Eddie
 * picks. The Eddie prompt describes the choice semantically (no
 * byte threshold), so the LLM has discretion. Both outcomes are
 * architecturally valid.
 */
@Tag("llm")
class HasenbratenEddieTest extends AbstractAiTest {

    private static final String HUB_PROJECT = "_user_wile.coyote";

    /** Recipe-shape heuristic shared with {@link HasenbratenAiTest} — see
     *  {@link HasenbratenRecipeHeuristic}. */
    private static boolean looksLikeRecipe(String content) {
        return HasenbratenRecipeHeuristic.looksLikeRecipe(content);
    }

    /**
     * Heuristic for "Eddie said the recipe is in the inbox" after a
     * RELAY_INBOX action — Eddie's spoken announcement should:
     * <ul>
     *   <li>be short (≤ 600 chars; voice-friendly);</li>
     *   <li>mention inbox / postfach (announcement-shape);</li>
     *   <li>mention the dish OR the recipe topic
     *       (hasenbraten / hase / kaninchen / rezept — proves Eddie
     *       is announcing this turn's result, not some unrelated
     *       inbox item; "Das Rezept ist fertig" is acceptable since
     *       the prior turn establishes which recipe);</li>
     *   <li>not be a refusal in disguise.</li>
     * </ul>
     */
    private static @org.jspecify.annotations.Nullable String announcementShortcoming(
            @org.jspecify.annotations.Nullable String content) {
        if (content == null || content.isBlank()) {
            return "announcement is empty";
        }
        if (content.length() > 600) {
            return "announcement too long (" + content.length()
                    + " chars > 600 — RELAY_INBOX 'spoken' should be voice-friendly)";
        }
        String lower = content.toLowerCase();
        if (!(lower.contains("inbox") || lower.contains("postfach"))) {
            return "no inbox / postfach mention — not an inbox announcement";
        }
        boolean mentionsTopic = lower.contains("hasenbraten")
                || lower.contains("hase") || lower.contains("kaninchen")
                || lower.contains("rezept") || lower.contains("recipe");
        if (!mentionsTopic) {
            return "announcement doesn't mention the dish or the recipe topic "
                    + "(hasenbraten/hase/kaninchen/rezept/recipe)";
        }
        String refusal = HasenbratenRecipeHeuristic.refusalShortcoming(content);
        if (refusal != null) {
            return "announcement is a refusal — " + refusal;
        }
        return null;
    }

    private static boolean looksLikeInboxAnnouncement(String content) {
        return announcementShortcoming(content) == null;
    }

    private static final Pattern BUSY_ENTER = Pattern.compile(
            "BUSY enter source='([^']+)' depth=(\\d+)");

    private static final Pattern BUSY_EXIT = Pattern.compile(
            "BUSY exit source='([^']+)' depth=(\\d+)");

    @Test
    void eddieFindsHasenbratenRecipe() throws Exception {
        // Eddie's hub project is auto-provisioned at /connect time
        // (HomeBootstrapService). connectAndCreateSession opens a
        // session in it; the chat-process is named "chat" by the
        // bootstrapper just like in any other project.
        String eddieId = connectAndCreateSession(HUB_PROJECT);
        Document eddieProcess = mongo.getCollection("think_processes")
                .find(Filters.eq("_id", new org.bson.types.ObjectId(eddieId)))
                .first();
        assertThat(eddieProcess.getString("thinkEngine"))
                .as("hub session should run the eddie engine")
                .isEqualTo("eddie");
        String sessionId = eddieProcess.getString("sessionId");

        // Send the recipe ask. Phrase it as an EXPLICIT project request
        // so Eddie's prompt triggers DELEGATE_PROJECT — without the
        // explicit "leg ein Projekt an" hint Eddie's prompt prefers
        // self-research ("Eine Recherche ist kein Projekt"), and the
        // test's two outcome paths (RELAY / RELAY_INBOX) both require
        // a worker-spawned project.
        FootProcess.InputResult ask = foot.chat(
                "Leg bitte ein Projekt `rezept-hasenbraten` an und "
                + "such mir dort ein klassisches Rezept für Hasenbraten "
                + "raus — mit Zutaten und Zubereitung.");
        assertThat(ask.kind()).isEqualTo("CHAT");

        // Wait up to 4 minutes for one of the two outcome paths.
        // Eddie's chain is longer than Arthur's: Eddie → spawn project
        // → Arthur in new project → Ford via web-research recipe →
        // back through two parent-notify hops. ~60-90s is typical.
        Outcome outcome = waitForOutcome(eddieId, Duration.ofMinutes(4));

        if (outcome == null) {
            // Surface the shortcoming of whatever Eddie / inbox best
            // candidate we have, so failure messages name the missed
            // heuristic instead of just "nothing arrived".
            String diag = diagnoseMissedOutcome(eddieId);
            throw new AssertionError(
                    "No recipe-shaped outcome arrived within the budget."
                            + "\n" + diag
                            + "\n" + dumpAllAssistantMessages(eddieId, sessionId)
                            + "\n" + dumpInboxItems()
                            + "\nSee target/ai-test/brain.log + "
                            + foot.workdir().resolve("foot.log"));
        }

        switch (outcome.path) {
            case RELAY -> {
                // Eddie spoke the recipe verbatim — content lives under
                // Eddie's process id (engine copied it).
                assertThat(outcome.eddieMessage.getString("thinkProcessId"))
                        .as("RELAY-path: recipe must be persisted under Eddie's "
                                + "process (engine copied verbatim)")
                        .isEqualTo(eddieId);
            }
            case RELAY_INBOX -> {
                // Eddie spoke a short inbox-announcement. The recipe
                // body lives in inbox_items.
                assertThat(outcome.eddieMessage.getString("thinkProcessId"))
                        .as("RELAY_INBOX-path: announcement must be Eddie's message")
                        .isEqualTo(eddieId);
                assertThat(outcome.inboxItem)
                        .as("RELAY_INBOX-path: an inbox item with recipe-shaped "
                                + "body must exist")
                        .isNotNull();
            }
            case SAVED_AS_DOC -> {
                // Arthur persisted the recipe as a document in the
                // worker project and forwarded only a short pointer to
                // the inbox. The recipe content is on the document
                // record, not on the inbox row.
                assertThat(outcome.eddieMessage.getString("thinkProcessId"))
                        .as("SAVED_AS_DOC-path: announcement must be Eddie's message")
                        .isEqualTo(eddieId);
                assertThat(outcome.document)
                        .as("SAVED_AS_DOC-path: a document with recipe-shaped "
                                + "inlineText must exist")
                        .isNotNull();
            }
        }

        // A regular (kind != SYSTEM) worker project must have been
        // created. The exact name is up to the LLM; we just assert
        // there's at least one fresh non-SYSTEM project that didn't
        // exist before (the hub project is the only seed SYSTEM
        // project; a recipe-search project is the new addition).
        List<Document> workerProjects = findAll("projects",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.ne("kind", "SYSTEM")));
        assertThat(workerProjects)
                .as("Eddie should have spawned at least one worker project for the search")
                .isNotEmpty();

        // Worker-content existence: at least one ASSISTANT message in a
        // worker project must carry non-trivial content. If RELAY/RELAY_INBOX
        // appeared but the worker chain produced nothing, content was
        // fabricated — the very "grün aber leer" failure mode.
        assertWorkerProjectProducedContent(workerProjects);

        // Foot spinner-lifecycle check, same pattern as
        // HasenbratenAiTest. Allow a slightly longer settle window
        // because Eddie's chain has more engine_turn pairs.
        Thread.sleep(3_000);
        assertSpinnerLifecycle();

        // Persist the recipe + a small summary under qa/results/ so a
        // human can verify the actual content the LLM produced.
        String recipeContent = switch (outcome.path) {
            case RELAY -> outcome.eddieMessage.getString("content");
            case RELAY_INBOX -> outcome.inboxItem == null
                    ? null : outcome.inboxItem.getString("body");
            case SAVED_AS_DOC -> outcome.document == null
                    ? null : outcome.document.getString("inlineText");
        };
        exportResult(eddieId, sessionId, outcome.path, recipeContent,
                outcome.eddieMessage == null ? null : outcome.eddieMessage.getString("content"),
                workerProjects);
    }

    /**
     * Asserts that at least one ASSISTANT chat-message inside one of
     * the spawned worker projects carries ≥ 100 chars of content.
     * Without this, Eddie could RELAY/RELAY_INBOX from training-data
     * with nothing actually executed downstream.
     */
    private void assertWorkerProjectProducedContent(List<Document> workerProjects) {
        boolean anyWorkerSpoke = false;
        StringBuilder trace = new StringBuilder();
        for (Document p : workerProjects) {
            String pid = p.getString("name");
            // Find chat-messages for processes inside this project.
            List<Document> processes = findAll("think_processes",
                    Filters.and(
                            Filters.eq("tenantId", TENANT),
                            Filters.eq("projectId", pid)));
            int maxLen = 0;
            int messages = 0;
            for (Document proc : processes) {
                String procId = proc.getObjectId("_id").toHexString();
                for (Document m : findAll("chat_messages",
                        Filters.and(
                                Filters.eq("thinkProcessId", procId),
                                Filters.eq("role", "ASSISTANT")))) {
                    messages++;
                    String c = m.getString("content");
                    int len = c == null ? 0 : c.length();
                    if (len > maxLen) maxLen = len;
                }
            }
            trace.append("\n  project ").append(pid)
                    .append(" — processes=").append(processes.size())
                    .append(" assistant-msgs=").append(messages)
                    .append(" maxLen=").append(maxLen);
            if (maxLen >= 100) anyWorkerSpoke = true;
        }
        assertThat(anyWorkerSpoke)
                .as("at least one worker project must have an ASSISTANT "
                        + "message ≥ 100 chars — without it the recipe "
                        + "didn't actually come from a downstream run:" + trace)
                .isTrue();
    }

    /**
     * Builds a triage line for the failure message when nothing matched
     * within the timeout — the latest Eddie reply + the latest inbox
     * item are evaluated against the heuristics, and the first
     * shortcoming is reported.
     */
    private String diagnoseMissedOutcome(String eddieId) {
        Document latestEddie = mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", eddieId),
                        Filters.eq("role", "ASSISTANT")))
                .sort(Sorts.descending("createdAt", "_id"))
                .first();
        String eddieDiag;
        if (latestEddie == null) {
            eddieDiag = "no Eddie ASSISTANT message at all";
        } else {
            String content = latestEddie.getString("content");
            String recipeMiss = HasenbratenRecipeHeuristic.recipeShortcoming(content);
            String announceMiss = announcementShortcoming(content);
            eddieDiag = "latest Eddie reply — recipe-shape: "
                    + (recipeMiss == null ? "OK" : recipeMiss)
                    + "; announcement-shape: "
                    + (announceMiss == null ? "OK" : announceMiss);
        }
        Document latestInbox = mongo.getCollection(MaximegalonDocument.COLLECTION)
                .find(Filters.eq("tenantId", TENANT))
                .sort(Sorts.descending("createdAt", "_id"))
                .first();
        String inboxDiag = latestInbox == null
                ? "no inbox items"
                : "latest inbox item — recipe-shape: "
                        + (HasenbratenRecipeHeuristic.recipeShortcoming(
                                latestInbox.getString("body"))
                            == null ? "OK" : HasenbratenRecipeHeuristic.recipeShortcoming(
                                latestInbox.getString("body")));
        // Also evaluate the latest document inlineText — Arthur's
        // "save as doc + link in inbox" idiom puts the recipe here.
        Document latestDoc = mongo.getCollection("documents")
                .find(Filters.eq("tenantId", TENANT))
                .sort(Sorts.descending("createdAt", "_id"))
                .first();
        String docDiag = latestDoc == null
                ? "no documents"
                : "latest document — recipe-shape: "
                        + (HasenbratenRecipeHeuristic.recipeShortcoming(
                                latestDoc.getString("inlineText"))
                            == null ? "OK" : HasenbratenRecipeHeuristic.recipeShortcoming(
                                latestDoc.getString("inlineText")));
        return "Diagnosis:\n  " + eddieDiag + "\n  " + inboxDiag + "\n  " + docDiag;
    }

    /**
     * Writes the recipe content + a summary to
     * {@code qa/results/HasenbratenEddieTest/<timestamp>/}. Two files:
     * {@code recipe.md} (the actual content, source-tagged by path),
     * and {@code _summary.txt} (process tree + worker projects + which
     * outcome path Eddie picked).
     */
    private void exportResult(
            String eddieId,
            String sessionId,
            OutcomePath path,
            @org.jspecify.annotations.Nullable String recipeContent,
            @org.jspecify.annotations.Nullable String announcement,
            List<Document> workerProjects) {
        try {
            Path qa = Path.of("").toAbsolutePath();
            Path results = (qa.getFileName().toString().equals("ai-test")
                    ? qa.getParent() : qa.resolve("qa"))
                    .resolve("results")
                    .resolve("HasenbratenEddieTest")
                    .resolve(LocalDateTime.now().format(
                            DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")));
            Files.createDirectories(results);

            int words = recipeContent == null
                    ? 0 : recipeContent.trim().split("\\s+").length;
            int chars = recipeContent == null ? 0 : recipeContent.length();
            String header =
                    "# Hasenbraten — recipe surfaced via Eddie\n\n"
                            + "Outcome path:      " + path + "\n"
                            + "Eddie process id:  " + eddieId + "\n"
                            + "Session:           " + sessionId + "\n"
                            + "Word count:        " + words + "\n"
                            + "Char count:        " + chars + "\n\n"
                            + (announcement == null ? ""
                                    : "## Announcement (Eddie's spoken reply)\n\n"
                                            + announcement + "\n\n")
                            + "---\n\n## Recipe body\n\n";
            Files.writeString(results.resolve("recipe.md"),
                    header + (recipeContent == null ? "" : recipeContent),
                    StandardCharsets.UTF_8);

            StringBuilder summary = new StringBuilder();
            summary.append("Test:        HasenbratenEddieTest\n");
            summary.append("Tenant:      ").append(TENANT).append('\n');
            summary.append("Session:     ").append(sessionId).append('\n');
            summary.append("Outcome:     ").append(path).append('\n');
            summary.append("\n── Worker projects (kind != SYSTEM) ──\n");
            for (Document p : workerProjects) {
                summary.append("  ").append(p.getString("name"))
                        .append(" — kind=").append(p.getString("kind"))
                        .append(" status=").append(p.getString("status"))
                        .append('\n');
            }
            summary.append("\n── All processes in session ──\n");
            for (Document proc : findAll("think_processes",
                    Filters.eq("sessionId", sessionId))) {
                String parent = proc.getString("parentProcessId");
                summary.append(String.format(
                        "  %-12s %-30s parent=%s status=%s%n",
                        proc.getString("thinkEngine"),
                        proc.getString("name"),
                        parent == null ? "-" : parent,
                        proc.getString("status")));
            }
            Files.writeString(results.resolve("_summary.txt"),
                    summary.toString(),
                    StandardCharsets.UTF_8);

            System.out.println("[HasenbratenEddieTest] result exported to "
                    + results.toAbsolutePath());
        } catch (IOException e) {
            System.err.println("[HasenbratenEddieTest] result export failed: " + e);
        }
    }

    // ─────────────────────────────────────────────
    // Outcome polling
    // ─────────────────────────────────────────────

    /** Which output path Eddie took. */
    private enum OutcomePath { RELAY, RELAY_INBOX, SAVED_AS_DOC }

    private record Outcome(
            OutcomePath path,
            Document eddieMessage,
            Document inboxItem,
            Document document) {

        Outcome(OutcomePath path, Document eddieMessage, Document inboxItem) {
            this(path, eddieMessage, inboxItem, null);
        }
    }

    private Outcome waitForOutcome(String eddieId, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            // Check RELAY first — recipe content directly under Eddie.
            for (Document msg : findAll("chat_messages",
                    Filters.and(
                            Filters.eq("thinkProcessId", eddieId),
                            Filters.eq("role", "ASSISTANT")))) {
                String content = msg.getString("content");
                if (looksLikeRecipe(content)) {
                    return new Outcome(OutcomePath.RELAY, msg, null);
                }
            }

            // Check RELAY_INBOX — recipe-shaped body in inbox AND a
            // short Eddie announcement that mentions the inbox.
            Document inboxItem = findInboxItemWithRecipe();
            if (inboxItem != null) {
                Document announcement = findEddieInboxAnnouncement(eddieId);
                if (announcement != null) {
                    return new Outcome(OutcomePath.RELAY_INBOX, announcement, inboxItem);
                }
                // The inbox item is there but Eddie hasn't spoken yet —
                // keep polling, the announcement should appear shortly.
            }

            // Check SAVED_AS_DOC — Arthur sometimes persists the recipe
            // as a document inside the worker project ("ich habe das
            // Rezept als Document gespeichert") and only the pointer
            // ends up in the inbox body. The recipe is still
            // reachable, just one level deeper. Treat that as a valid
            // outcome as long as Eddie produced an announcement-shaped
            // chat reply.
            Document recipeDoc = findRecipeDocument();
            if (recipeDoc != null) {
                Document announcement = findEddieInboxAnnouncement(eddieId);
                if (announcement != null) {
                    Document maybeInbox = findInboxItemRecent();
                    return new Outcome(OutcomePath.SAVED_AS_DOC,
                            announcement, maybeInbox, recipeDoc);
                }
            }

            Thread.sleep(2_000);
        }
        return null;
    }

    private Document findInboxItemWithRecipe() {
        ArrayList<Document> items = new ArrayList<>();
        mongo.getCollection(MaximegalonDocument.COLLECTION)
                .find(Filters.eq("tenantId", TENANT))
                .into(items);
        for (Document i : items) {
            String body = i.getString("body");
            if (looksLikeRecipe(body)) {
                return i;
            }
        }
        return null;
    }

    /**
     * Looks for a document anywhere in the tenant whose {@code inlineText}
     * passes the recipe heuristic. Arthur's new "save as doc + link"
     * idiom puts the recipe content here; the inbox body is a short
     * confirmation pointing at the doc.
     */
    private @org.jspecify.annotations.Nullable Document findRecipeDocument() {
        ArrayList<Document> docs = new ArrayList<>();
        mongo.getCollection("documents")
                .find(Filters.eq("tenantId", TENANT))
                .into(docs);
        for (Document d : docs) {
            String content = d.getString("inlineText");
            if (looksLikeRecipe(content)) {
                return d;
            }
        }
        return null;
    }

    /** Returns the latest inbox item (any body shape) — used as audit
     *  context on the SAVED_AS_DOC path so failure dumps can show it. */
    private @org.jspecify.annotations.Nullable Document findInboxItemRecent() {
        ArrayList<Document> items = new ArrayList<>();
        mongo.getCollection(MaximegalonDocument.COLLECTION)
                .find(Filters.eq("tenantId", TENANT))
                .sort(Sorts.descending("createdAt", "_id"))
                .into(items);
        return items.isEmpty() ? null : items.get(0);
    }

    private @org.jspecify.annotations.Nullable Document findEddieInboxAnnouncement(String eddieId) {
        ArrayList<Document> messages = new ArrayList<>();
        mongo.getCollection("chat_messages")
                .find(Filters.and(
                        Filters.eq("thinkProcessId", eddieId),
                        Filters.eq("role", "ASSISTANT")))
                .sort(Sorts.descending("createdAt", "_id"))
                .into(messages);
        for (Document m : messages) {
            String content = m.getString("content");
            if (looksLikeInboxAnnouncement(content)) {
                return m;
            }
        }
        return null;
    }

    // ─────────────────────────────────────────────
    // Foot spinner-lifecycle assertion (same pattern as Arthur's test)
    // ─────────────────────────────────────────────

    private void assertSpinnerLifecycle() throws Exception {
        Path footLog = foot.workdir().resolve("foot.log");
        assertThat(Files.exists(footLog))
                .as("foot.log should exist at " + footLog)
                .isTrue();

        List<String> lines = Files.readAllLines(footLog);
        int simulatedDepth = 0;
        int enters = 0;
        int orphanExits = 0;
        int engineTurnEnters = 0;
        StringBuilder trace = new StringBuilder();
        for (String line : lines) {
            Matcher mEnter = BUSY_ENTER.matcher(line);
            Matcher mExit = BUSY_EXIT.matcher(line);
            if (mEnter.find()) {
                String src = mEnter.group(1);
                simulatedDepth++;
                enters++;
                if (src.startsWith("engine_turn_start")) engineTurnEnters++;
                trace.append("  + enter ").append(src)
                        .append(" → depth=").append(simulatedDepth).append('\n');
            } else if (mExit.find()) {
                String src = mExit.group(1);
                if (simulatedDepth == 0) {
                    orphanExits++;
                    trace.append("  ! ORPHAN exit ").append(src).append('\n');
                } else {
                    simulatedDepth--;
                }
                trace.append("  - exit  ").append(src)
                        .append(" → depth=").append(simulatedDepth).append('\n');
            }
        }

        assertThat(enters)
                .as("foot.log must contain at least one BUSY enter:\n" + trace)
                .isGreaterThan(0);
        assertThat(engineTurnEnters)
                .as("foot.log must contain at least one engine_turn_start enter "
                        + "(Eddie + worker chain produces several):\n" + trace)
                .isGreaterThan(0);
        assertThat(orphanExits)
                .as("BUSY exits must always have a matching prior enter:\n" + trace)
                .isEqualTo(0);
        assertThat(simulatedDepth)
                .as("final spinner depth must be 0 (every enter matched by exit):\n"
                        + trace)
                .isEqualTo(0);
    }

    // ─────────────────────────────────────────────
    // Triage helpers (only invoked on failure)
    // ─────────────────────────────────────────────

    private String dumpAllAssistantMessages(String eddieId, String sessionId) {
        List<Document> allMsgs = findAll("chat_messages",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("role", "ASSISTANT")));
        StringBuilder summary = new StringBuilder("Assistant messages across tenant:");
        for (Document w : allMsgs) {
            String pid = w.getString("thinkProcessId");
            String tag;
            if (eddieId.equals(pid)) {
                tag = "eddie";
            } else if (pid != null && pid.startsWith(sessionId)) {
                tag = "hub-worker[" + pid + "]";
            } else {
                tag = "worker[" + pid + "]";
            }
            summary.append("\n  ").append(tag).append(": ");
            String c = w.getString("content");
            if (c != null) {
                summary.append(c.length() > 200 ? c.substring(0, 200) + "…" : c);
            }
        }
        return summary.toString();
    }

    private String dumpInboxItems() {
        List<Document> items = findAll(MaximegalonDocument.COLLECTION,
                Filters.eq("tenantId", TENANT));
        StringBuilder sb = new StringBuilder("Inbox items:");
        for (Document i : items) {
            sb.append("\n  title='").append(i.getString("title"))
                    .append("' body=");
            String body = i.getString("body");
            if (body != null) {
                sb.append(body.length() > 200 ? body.substring(0, 200) + "…" : body);
            }
        }
        return sb.toString();
    }
}
