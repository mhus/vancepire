package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * End-to-end: every Nutrimat loop nature honours the closed Ford-style worker
 * contract <b>standalone</b> — a bootstrapped session process (recipe
 * {@code nutrimat-*}) answers a chat turn with a real LLM call and persists
 * an assistant reply.
 *
 * <p>The loop <em>policies</em> (exhausted error, judge decisions) are pinned
 * by unit tests in the addon module; this test proves the framework's outside:
 * spawn by recipe name, one synchronous turn, a reply in the chat log —
 * exactly what Arthur and the Web-UI rely on.
 *
 * <p>LLM-driven — requires {@code confidential/init-settings.yaml} with a
 * working provider. Tag {@code llm}: runs in {@code scripts/qa.sh all} / per-name.
 */
@Tag("llm")
class NutrimatLoopsLlmTest extends AbstractAiTest {

    @Test
    void janx_answersAStandaloneTurn() throws Exception {
        assertStandaloneTurn("nutrimat-janx");
    }

    @Test
    void redbull_answersAStandaloneTurn() throws Exception {
        assertStandaloneTurn("nutrimat-redbull");
    }

    @Test
    void clubmate_answersAStandaloneTurn() throws Exception {
        assertStandaloneTurn("nutrimat-clubmate");
    }

    @Test
    void absint_answersAStandaloneTurn() throws Exception {
        String processId = assertStandaloneTurn("nutrimat-absint");
        // The model spoke the protocol: the report came from its JSON, not
        // from the raw-text fallback.
        assertNoFormatFallback("nutrimat-absint", processId);
    }

    @Test
    void salitos_answersAStandaloneTurn() throws Exception {
        String processId = assertStandaloneTurn("nutrimat-salitos");
        assertNoFormatFallback("nutrimat-salitos", processId);
        // The decision is the loop's own, published through the report
        // channel — only a parsed JSON decision records one.
        Document process = pollForOne(
                "think_processes",
                com.mongodb.client.model.Filters.eq("_id", new org.bson.types.ObjectId(processId)),
                Duration.ofSeconds(5));
        assertThat(process).isNotNull();
        Object state = process.get("engineParams", Document.class).get("nutrimatState");
        assertThat(state)
                .as("salitos should persist its loop state — process: %s", process.toJson())
                .isInstanceOf(Document.class);
        assertThat(((Document) state).getList("roundReports", String.class))
                .as("salitos should record its own JSON decision")
                .anyMatch(r -> r.startsWith("decision: done"));
    }

    private void assertNoFormatFallback(String recipe, String processId) {
        Document fallback = findOne(
                "chat_messages",
                com.mongodb.client.model.Filters.and(
                        com.mongodb.client.model.Filters.eq("thinkProcessId", processId),
                        com.mongodb.client.model.Filters.regex("content", "format fallback")));
        assertThat(fallback)
                .as("%s: the model should answer with the protocol JSON, not fall back to raw text", recipe)
                .isNull();
    }

    /**
     * Bootstraps a session whose process runs {@code recipe}, sends one simple
     * question and waits for the assistant reply. Asserts nothing about the
     * reply's wording beyond substance — the contract is "a turn produces an
     * answer", not what the model says.
     */
    private String assertStandaloneTurn(String recipe) throws Exception {
        // Fresh connection state per nature: session-bootstrap is only
        // allowed while unbound — drop the previous method's binding first.
        foot.command("/disconnect");
        FootProcess.CommandResult connect = foot.command("/connect");
        assertThat(connect.matched()).as("/connect should match").isTrue();
        boolean opened = pollUntil(
                Duration.ofSeconds(30), () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")));
        assertThat(opened).as("WebSocket should reach connectionOpen=true").isTrue();

        // Bootstrap with a retry: right after a /disconnect+/connect the send
        // path can still be settling ("Send pending"), and a bootstrap lost
        // there leaves no process behind.
        Document process = null;
        for (int attempt = 1; attempt <= 3 && process == null; attempt++) {
            FootProcess.CommandResult boot = foot.command("/session-bootstrap instant-hole " + recipe
                    + " -- What is 21 times 2? Reply with just the number and one short sentence.");
            assertThat(boot.matched())
                    .as(
                            "/session-bootstrap %s should match — see %s",
                            recipe, foot.workdir().resolve("foot.log"))
                    .isTrue();
            process = pollForOne(
                    "think_processes",
                    com.mongodb.client.model.Filters.and(
                            com.mongodb.client.model.Filters.eq("tenantId", TENANT),
                            com.mongodb.client.model.Filters.eq("thinkEngine", recipe)),
                    Duration.ofSeconds(20));
        }
        assertThat(process)
                .as(
                        "a %s process should appear within 3 bootstrap attempts — see %s",
                        recipe, foot.workdir().resolve("foot.log"))
                .isNotNull();
        String processId = process.getObjectId("_id").toHexString();

        // A cold model round-trip can take a while — poll generously. The
        // loop's narration notes are ASSISTANT messages too (kind=interim):
        // the reply is the non-interim one, or the test would read a round
        // note and race the still-running turn.
        Document reply = pollForOne(
                "chat_messages",
                com.mongodb.client.model.Filters.and(
                        com.mongodb.client.model.Filters.eq("thinkProcessId", processId),
                        com.mongodb.client.model.Filters.eq("role", "ASSISTANT"),
                        com.mongodb.client.model.Filters.ne("meta.kind", "interim")),
                Duration.ofSeconds(150));
        assertThat(reply)
                .as("%s should produce an assistant reply within 150s — see target/ai-test/brain.log", recipe)
                .isNotNull();
        assertThat(LlmReplyAssertions.substantiveShortcoming(reply.getString("content"), 1))
                .as("%s reply should carry substance", recipe)
                .isNull();

        // Loop narration: the shell must have emitted at least one dimmed interim
        // note per turn (round counter and/or loop decision) so the user can
        // follow the loop live. KIND_INTERIM notes live in the same collection,
        // flagged by kind.
        Document interim = pollForOne(
                "chat_messages",
                com.mongodb.client.model.Filters.and(
                        com.mongodb.client.model.Filters.eq("thinkProcessId", processId),
                        com.mongodb.client.model.Filters.eq("role", "ASSISTANT"),
                        com.mongodb.client.model.Filters.eq("meta.kind", "interim")),
                Duration.ofSeconds(10));
        assertThat(interim)
                .as(
                        "%s should narrate its loop (interim notes, params.loopNarration) - see target/ai-test/brain.log",
                        recipe)
                .isNotNull();
        return processId;
    }
}
