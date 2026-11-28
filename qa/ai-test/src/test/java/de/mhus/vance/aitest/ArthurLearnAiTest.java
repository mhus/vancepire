package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Arthur counterpart to {@link EddieLearnAiTest}. Arthur sits in a
 * normal work project ({@code instant-hole}, not a user-hub), so the
 * critical guarantee is that LEARN still routes to the per-user hub
 * project ({@code _user_<login>}) — never to {@code projectId =
 * "instant-hole"}.
 *
 * <p>If user-memory leaked into the work project, every Arthur in
 * every project would maintain its own divergent persona/facts and
 * the cross-engine sharing with Eddie would silently break. This
 * test is the regression guard for the
 * {@code HomeBootstrapService.hubProjectName(ctx.userId())}
 * resolution inside {@code ArthurEngine.handleLearn} +
 * {@code buildPromptMessages} + {@code runLearnConsolidation}.
 *
 * <p>Provider-agnostic; runs with whichever default provider the
 * tenant configures.
 */
@Tag("llm")
class ArthurLearnAiTest extends AbstractAiTest {

    /** Bootstrapped work project for Arthur sessions (NORMAL kind). */
    private static final String WORK_PROJECT = "instant-hole";

    /** Where the user-memory must actually land (per-user hub project). */
    private static final String USER_PROJECT = "_user_wile.coyote";

    /**
     * Distinctive enough that a stray match isn't a false positive.
     * Arthur sometimes paraphrases the fact into English before
     * persisting (observed: "Favorite color is turquoise.") even when
     * the user spoke German — its work-project prompt is English-
     * leaning. We accept both spellings to keep the test robust to
     * that wholly cosmetic LLM choice.
     */
    private static final List<String> COLOR_KEYWORDS = List.of("türkis", "turkis", "turquoise");

    @Test
    void arthur_inWorkProject_persistsLearnIntoUserProject_notWorkProject() throws Exception {
        String arthurProcessId = connectAndCreateSession(WORK_PROJECT);

        // Sanity: Arthur — not Eddie — is the chat-engine in a NORMAL
        // work project. Without this, a misconfigured bootstrap could
        // silently route the session through Eddie and the test would
        // pass for the wrong reason.
        Document arthurProcess =
                findOne("think_processes", Filters.eq("_id", new org.bson.types.ObjectId(arthurProcessId)));
        assertThat(arthurProcess).isNotNull();
        assertThat(arthurProcess.getString("thinkEngine"))
                .as(
                        "session-create in '%s' must spawn an Arthur process — "
                                + "if this fails the project's kind drifted to SYSTEM "
                                + "and the test isn't exercising Arthur",
                        WORK_PROJECT)
                .isEqualTo("arthur");
        assertThat(arthurProcess.getString("projectId"))
                .as("Arthur process must live in the work project")
                .isEqualTo(WORK_PROJECT);

        // Frame the request explicitly so the LLM picks LEARN. Gemini
        // and Anthropic both pick scope=fact reliably with this wording.
        foot.chat("Bitte merk dir das gut: Meine absolute Lieblingsfarbe ist Türkis.");

        // Wait for the keyword to surface in the user-hub doc. 60s
        // covers LLM latency + LEARN persistence + the post-LEARN
        // consolidation pass that runs in Arthur's own lane.
        boolean docArrivedInUserProject = pollUntil(
                Duration.ofSeconds(60),
                () ->
                        // Keyword match over decoded content — user-memory
                        // docs are blob-backed, the raw row's inlineText is
                        // always null (see userMemoryDoc).
                        containsAnyKeyword(readDocContent(USER_PROJECT, "user/persona.md"))
                                || containsAnyKeyword(readDocContent(USER_PROJECT, "user/facts.md")));

        if (!docArrivedInUserProject) {
            StringBuilder ctx = new StringBuilder("Documents in user hub project (")
                    .append(USER_PROJECT)
                    .append("):\n");
            for (Document d : findAll("documents", Filters.eq("projectId", USER_PROJECT))) {
                describe(ctx, d);
            }
            ctx.append("Documents in work project (").append(WORK_PROJECT).append("):\n");
            for (Document d : findAll("documents", Filters.eq("projectId", WORK_PROJECT))) {
                describe(ctx, d);
            }
            ctx.append("Recent Arthur chat (").append(arthurProcessId).append("):\n");
            for (Document m : mongo.getCollection("chat_messages")
                    .find(Filters.eq("thinkProcessId", arthurProcessId))
                    .sort(Sorts.descending("createdAt"))
                    .limit(4)) {
                ctx.append(" - ")
                        .append(m.getString("role"))
                        .append(": ")
                        .append(truncate(m.getString("content"), 200))
                        .append('\n');
            }
            assertThat(docArrivedInUserProject)
                    .as(
                            "Arthur should have LEARNed and persisted one of %s into "
                                    + "user/persona.md or user/facts.md in %s within 60s — "
                                    + "this is the test that proves Arthur's LEARN uses "
                                    + "HomeBootstrapService.hubProjectName(userId) and "
                                    + "NOT process.projectId.\n%s",
                            COLOR_KEYWORDS, USER_PROJECT, ctx)
                    .isTrue();
        }

        // ── Critical guard: user-memory MUST NOT land in the work project.
        // If this fails, ArthurEngine fell back to process.projectId for
        // user-memory writes — the exact regression this whole test is
        // here to prevent.
        Document strayPersona = findOne(
                "documents", Filters.and(Filters.eq("projectId", WORK_PROJECT), Filters.eq("path", "user/persona.md")));
        assertThat(strayPersona)
                .as("user/persona.md must not be created in the work project — "
                        + "Arthur must resolve the user-hub project explicitly")
                .isNull();
        Document strayFacts = findOne(
                "documents", Filters.and(Filters.eq("projectId", WORK_PROJECT), Filters.eq("path", "user/facts.md")));
        assertThat(strayFacts)
                .as("user/facts.md must not be created in the work project — "
                        + "Arthur must resolve the user-hub project explicitly")
                .isNull();

        // ── Legacy-path guard: same hard-cut migration as Eddie.
        for (String legacyPath : List.of("eddie/persona.md", "eddie/facts.md")) {
            for (String project : List.of(USER_PROJECT, WORK_PROJECT)) {
                Document legacy = findOne(
                        "documents", Filters.and(Filters.eq("projectId", project), Filters.eq("path", legacyPath)));
                assertThat(legacy)
                        .as(
                                "legacy path '%s' in project '%s' must not be created "
                                        + "by the refactored UserMemoryService",
                                legacyPath, project)
                        .isNull();
            }
        }

        // ── Sanity: the doc that landed sits at a canonical path.
        Document landed = userMemoryDoc(USER_PROJECT);
        assertThat(landed).isNotNull();
        assertThat(landed.getString("path"))
                .as("Arthur's LEARN must write to user/persona.md or user/facts.md")
                .isIn("user/persona.md", "user/facts.md");
    }

    /**
     * Returns the persona or facts doc from the given project,
     * preferring the one that already contains the keyword. Falls
     * back to whichever exists so the diagnostic can describe what
     * landed when the keyword match misses.
     *
     * <p>Content is read through {@code DocumentService} — the raw
     * Mongo row's {@code inlineText} is null for blob-backed
     * documents (see {@code AbstractAiTest#readDocContent}), and
     * user-memory docs are blob-backed. Reading the field made this
     * test fail even though LEARN had persisted the fact correctly.
     */
    private Document userMemoryDoc(String projectId) {
        Document persona = findOne(
                "documents", Filters.and(Filters.eq("projectId", projectId), Filters.eq("path", "user/persona.md")));
        if (containsAnyKeyword(readDocContent(projectId, "user/persona.md"))) {
            return persona;
        }
        Document facts = findOne(
                "documents", Filters.and(Filters.eq("projectId", projectId), Filters.eq("path", "user/facts.md")));
        if (containsAnyKeyword(readDocContent(projectId, "user/facts.md"))) {
            return facts;
        }
        return persona != null ? persona : facts;
    }

    private static boolean containsAnyKeyword(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String kw : COLOR_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    private void describe(StringBuilder out, Document d) {
        // Blob-backed docs carry no inlineText — decode via the
        // DocumentService so the diagnostic shows real content.
        String content = readDocContent(d.getString("projectId"), d.getString("path"));
        out.append(" - path='")
                .append(d.getString("path"))
                .append("' len=")
                .append(content == null ? "null" : String.valueOf(content.length()));
        if (content != null && !content.isBlank()) {
            out.append(" head=\"").append(truncate(content, 80)).append('"');
        }
        out.append('\n');
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String oneLine = s.replace('\n', ' ');
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "…";
    }
}
