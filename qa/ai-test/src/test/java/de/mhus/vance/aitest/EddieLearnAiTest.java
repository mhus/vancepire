package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import java.time.Duration;
import java.util.Locale;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * End-to-end check that Eddie's {@code LEARN} action persists into
 * the cross-engine user-memory store. The user states a clear
 * fact-style preference; Eddie's LLM should emit {@code LEARN
 * scope=fact} (or {@code scope=persona}); the engine writes the
 * resulting document via {@link de.mhus.vance.brain.usermemory.UserMemoryService}
 * to {@code user/facts.md} or {@code user/persona.md} inside the
 * user's hub project.
 *
 * <p>Three things this guards:
 *
 * <ol>
 *   <li>End-to-end LEARN path still works after the
 *       {@code UserMemoryService} extraction — the LLM emits LEARN,
 *       the handler persists, the document lands in Mongo.</li>
 *   <li>The doc path is the new shared path
 *       ({@code user/persona.md} / {@code user/facts.md}), not the
 *       legacy Eddie-only path ({@code eddie/persona.md} /
 *       {@code eddie/facts.md}). Hard-cut migration was the chosen
 *       path on 2026-05-28 — the old namespace must stay empty.</li>
 *   <li>The doc lives inside the per-user hub project
 *       ({@code _user_<login>}), which is also where Arthur will
 *       read it from when it runs in a work project.</li>
 * </ol>
 *
 * <p>Provider-agnostic — runs with whatever default provider the
 * tenant's {@code ai.default.provider} setting names. Tolerant of
 * whether the LLM picks {@code scope=persona} or {@code scope=fact}:
 * either landing is architecturally valid.
 */
@Tag("llm")
class EddieLearnAiTest extends AbstractAiTest {

    private static final String HUB_PROJECT = "_user_wile.coyote";

    /**
     * Distinctive keyword the LLM has to copy verbatim into the
     * persisted document. "Türkis" / "turquoise" is unusual enough
     * that a hit is unlikely to come from a confused training-data
     * regurgitation of the prompt template.
     */
    private static final String COLOR_KEYWORD = "türkis";

    @Test
    void eddie_learnFactPath_persistsToUserNamespace_notLegacyEddiePath() throws Exception {
        String eddieProcessId = connectAndCreateSession(HUB_PROJECT);

        // Explicit "remember this" framing nudges the LLM toward LEARN.
        // Don't be coy — both Gemini and Anthropic emit LEARN reliably
        // when the user says "merk dir" / "remember this".
        foot.chat("Bitte merk dir das gut: Meine absolute Lieblingsfarbe ist Türkis.");

        // The LEARN handler runs synchronously inside the same turn,
        // but consolidation can run a beat later — so give a generous
        // window. Look for either the persona or the facts doc.
        boolean docArrived = pollUntil(Duration.ofSeconds(60), () -> {
            String persona = readDocContent(HUB_PROJECT, "user/persona.md");
            String facts = readDocContent(HUB_PROJECT, "user/facts.md");
            return (persona != null
                            && persona.toLowerCase(Locale.ROOT).contains(COLOR_KEYWORD))
                    || (facts != null
                            && facts.toLowerCase(Locale.ROOT).contains(COLOR_KEYWORD));
        });

        // Build a useful failure context — show which docs exist in
        // the hub project so the human sees if Eddie wrote elsewhere.
        if (!docArrived) {
            StringBuilder ctx = new StringBuilder("Documents in hub project after turn:\n");
            for (Document d : findAll("documents",
                    Filters.eq("projectId", HUB_PROJECT))) {
                String c = readDocContent(HUB_PROJECT, d.getString("path"));
                ctx.append(" - path='").append(d.getString("path"))
                        .append("' tags=").append(d.get("tags"))
                        .append(" contentLen=")
                        .append(c == null ? "null" : String.valueOf(c.length()))
                        .append('\n');
            }
            assertThat(docArrived)
                    .as("Eddie should have LEARNed and persisted '%s' into "
                            + "user/persona.md or user/facts.md within 60s. "
                            + "Eddie process: %s\n%s",
                            COLOR_KEYWORD, eddieProcessId, ctx)
                    .isTrue();
        }

        // Legacy path guard — the refactor on 2026-05-28 was a hard
        // cut. Nothing should write to eddie/* anymore. If this fails
        // someone added a code path that still uses the old constant.
        Document oldPersona = findOne("documents", Filters.and(
                Filters.eq("projectId", HUB_PROJECT),
                Filters.eq("path", "eddie/persona.md")));
        assertThat(oldPersona)
                .as("legacy eddie/persona.md should not be created by the "
                        + "refactored UserMemoryService — hard-cut migration "
                        + "was the chosen path on 2026-05-28")
                .isNull();

        Document oldFacts = findOne("documents", Filters.and(
                Filters.eq("projectId", HUB_PROJECT),
                Filters.eq("path", "eddie/facts.md")));
        assertThat(oldFacts)
                .as("legacy eddie/facts.md should not be created by the "
                        + "refactored UserMemoryService — hard-cut migration "
                        + "was the chosen path on 2026-05-28")
                .isNull();

        // Sanity: the doc that landed is one of the two canonical
        // paths under the user/ namespace.
        Document landed = userMemoryDoc(HUB_PROJECT);
        assertThat(landed).isNotNull();
        assertThat(landed.getString("path"))
                .as("LEARN must write to user/persona.md or user/facts.md")
                .isIn("user/persona.md", "user/facts.md");
    }

    /**
     * Find the user-memory document that carries the keyword, picking
     * whichever scope (persona / fact) the LLM chose. Returns the
     * first matching record or {@code null} if neither path exists
     * yet. The LLM may legitimately split the answer across both
     * docs (REPLACE-persona + APPEND-fact), so we check both.
     */
    private Document userMemoryDoc(String projectId) {
        // Content lives in a blob (inlineText is null) — check the keyword via
        // DocumentService.readContent, not the raw Mongo field.
        Document persona = findOne("documents", Filters.and(
                Filters.eq("projectId", projectId),
                Filters.eq("path", "user/persona.md")));
        if (persona != null) {
            String content = readDocContent(projectId, "user/persona.md");
            if (content != null
                    && content.toLowerCase(Locale.ROOT).contains(COLOR_KEYWORD)) {
                return persona;
            }
        }
        Document facts = findOne("documents", Filters.and(
                Filters.eq("projectId", projectId),
                Filters.eq("path", "user/facts.md")));
        if (facts != null) {
            String content = readDocContent(projectId, "user/facts.md");
            if (content != null
                    && content.toLowerCase(Locale.ROOT).contains(COLOR_KEYWORD)) {
                return facts;
            }
        }
        // No keyword hit yet — but return whichever doc exists so the
        // caller can format a useful diagnostic instead of "null".
        return persona != null ? persona : facts;
    }
}
