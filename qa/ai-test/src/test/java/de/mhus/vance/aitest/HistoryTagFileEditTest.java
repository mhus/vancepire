package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import java.time.Duration;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test for the process-history marker pipeline (see
 * {@code planning/archive/process-history-search.md}). Arthur is asked to
 * create a file via the {@code work_file_write} tool; the test then
 * polls Mongo for an ASSISTANT chat message that carries the
 * {@code FILE_EDIT} marker tag emitted by the tool-dispatcher hook in
 * {@code ContextToolsApi.doInvoke}, and verifies the corresponding
 * {@code RESOURCE:WORKSPACE:&lt;process&gt;/&lt;path&gt;} tag is present.
 *
 * <p>Driven by an LLM — costs API tokens. Aborts cleanly when no
 * default AI provider key is configured.
 *
 * <p>The prompt asks Arthur for the generic {@code file_write}, which
 * dispatches to the session's work target. Run via
 * {@code scripts/qa.sh HistoryTagFileEditTest}.
 */
@Tag("llm")
class HistoryTagFileEditTest extends AbstractAiTest {

    /**
     * Host access here is agent-driven: the model decides which files it
     * reads and which commands it runs, so an allow-list cannot be
     * enumerated up front without a full LLM suite run. Opting out keeps
     * the previous behaviour and makes the exception greppable — convert
     * to {@link #footPolicyResource()} the next time this test is run
     * against a real model and its actual tool calls can be read off.
     */
    @Override
    protected boolean footSandboxEnabled() {
        return false;
    }

    /** Window for Arthur to plan, pick the right tool, and write the file. */
    private static final Duration WRITE_TIMEOUT = Duration.ofSeconds(180);

    /** File path the LLM is told to write — short, unambiguous. */
    private static final String TARGET_FILE = "history-tag-probe.md";

    @Test
    void workspaceWrite_landsFileEditAndResourceTagOnAssistantMessage() throws Exception {
        assumeAiProviderConfigured();

        String arthurId = connectAndCreateSession("instant-hole");

        foot.chat(
                "Bitte lege in deinem Arbeitsverzeichnis eine Datei '" + TARGET_FILE
                + "' mit dem Inhalt 'hello from history-tag test' an. "
                + "Nutze dafür das Tool 'file_write'. Du musst nichts "
                + "weiter erklären, eine kurze Bestätigung reicht.");

        // Tags land on the assistant message ONLY after the tool ran and
        // the engine flushed its BufferingHistoryTagSink onto the
        // persisted ChatMessageDocument. So poll for a chat-message row
        // whose tags include FILE_EDIT — that's the canonical proof the
        // dispatcher hook fired and the engine flushed.
        Document tagged = pollForOne(
                "chat_messages",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("role", "ASSISTANT"),
                        Filters.in("tags", "FILE_EDIT")),
                WRITE_TIMEOUT);

        assertThat(tagged)
                .as("Expected an ASSISTANT message tagged FILE_EDIT within %ds. "
                        + "Check %s for tool-dispatch logs.",
                        WRITE_TIMEOUT.toSeconds(),
                        foot.workdir().resolve("foot.log"))
                .isNotNull();

        @SuppressWarnings("unchecked")
        List<String> tags = (List<String>) tagged.get("tags");
        assertThat(tags)
                .as("FILE_EDIT must co-occur with the typed RESOURCE: tag")
                .contains("FILE_EDIT");

        // The typed resource tag names the surface the write landed on: the
        // foot client (this session has one) or the project's runner.
        String taggedProcessId = tagged.getString("thinkProcessId");
        assertThat(tags)
                .anyMatch(t -> (t.startsWith("RESOURCE:CLIENT_FILE:")
                                || t.startsWith("RESOURCE:WORKSPACE:" + taggedProcessId + "/"))
                        && t.endsWith(TARGET_FILE));

        // The TOOL_CALL tag should also be present — it's the primary
        // marker the dispatcher hook always emits on success.
        assertThat(tags).containsAnyOf(
                "TOOL_CALL:file_write", "TOOL_CALL:client_file_write", "TOOL_CALL:runner_file_write");

        // history_search should now find this turn via the FILE_EDIT
        // tag — that's the user-visible behaviour we shipped this for.
        // The pipeline below is identical to what the LLM tool would
        // run internally: AND-match on tags, scoped to tenant + process.
        List<Document> hits = findAll(
                "chat_messages",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkProcessId", taggedProcessId),
                        Filters.all("tags", "FILE_EDIT")));
        assertThat(hits)
                .as("history_search-style query (tags=[FILE_EDIT]) must return "
                        + "the freshly tagged turn")
                .isNotEmpty();

        // Sanity log so a human inspecting the test output knows which
        // turn was found. No filesystem persist — the assertion above is
        // the contract; the log is debugging fodder.
        Document arthurReply = mongo.getCollection("chat_messages")
                .find(Filters.eq("_id", tagged.getObjectId("_id")))
                .sort(Sorts.descending("createdAt"))
                .first();
        System.out.println("[HistoryTagFileEditTest] tagged turn id="
                + tagged.getObjectId("_id").toHexString()
                + " process=" + taggedProcessId
                + " tags=" + tags
                + " content=" + (arthurReply == null ? null
                        : truncate(arthurReply.getString("content"))));
    }

    private static String truncate(String s) {
        if (s == null) return null;
        return s.length() <= 120 ? s : s.substring(0, 120) + "…";
    }

    /**
     * Aborts the test cleanly if no default AI provider key is set up.
     * Same pattern as the other LLM-driven AI tests — keeps the suite
     * runnable on CI hosts without secrets while still wiring up real
     * LLM calls when a key exists.
     */
    private void assumeAiProviderConfigured() {
        Document providerSetting = findOne("settings", Filters.and(
                Filters.eq("tenantId", TENANT),
                Filters.eq("key", "ai.default.provider")));
        String provider = providerSetting == null ? null
                : providerSetting.getString("value");
        assumeTrue(provider != null && !provider.isBlank(),
                "Test requires ai.default.provider to be set — configure "
                        + "an LLM provider in confidential/init-settings.yaml.");

        Document apiKey = findOne("settings", Filters.and(
                Filters.eq("tenantId", TENANT),
                Filters.eq("key", "ai.provider." + provider + ".apiKey")));
        String enc = apiKey == null ? null : apiKey.getString("value");
        assumeTrue(enc != null && !enc.isBlank(),
                "Test requires ai.provider." + provider + ".apiKey — see "
                        + "confidential/init-settings.yaml.");
    }
}
