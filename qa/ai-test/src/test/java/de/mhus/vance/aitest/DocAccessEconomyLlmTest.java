package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.mongodb.client.model.Filters;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.permission.WriteActor;
import java.time.Duration;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * An agent works on a document that is longer than one {@code doc_read} window: it must find one fact deep
 * inside and add a line at the end. The document tools are cut so this works without pulling the whole body
 * and without rewriting it (planning/archive/mcp-doc-tools-token-diet.md): {@code doc_read} serves a bounded window
 * and points at {@code nextStartLine}, {@code doc_outline} gives the structure, {@code doc_append} adds to the
 * end.
 *
 * <p>The assertions are on the outcome and on the one thing that must not happen — a full-body
 * {@code doc_write} of an existing 30 KB document — not on one exact tool sequence, which differs per model.
 *
 * <p>Driven by an LLM — costs API tokens. Run via {@code scripts/qa.sh DocAccessEconomyLlmTest}.
 */
@Tag("llm")
class DocAccessEconomyLlmTest extends AbstractAiTest {

    private static final String PROJECT = "instant-hole";
    private static final String PATH = "documents/handbook.md";
    private static final String SECRET = "ZEBRA-4711";
    private static final int SECRET_SECTION = 37;
    private static final int SECTIONS = 60;
    private static final Duration TIMEOUT = Duration.ofSeconds(240);

    @Override
    protected boolean footSandboxEnabled() {
        return false;
    }

    @Test
    void agentFindsAFactDeepInALongDocument_andAppendsWithoutRewritingIt() throws Exception {
        assumeAiProviderConfigured();
        String original = handbook();
        // Longer than the default doc_read window, otherwise the test proves nothing.
        assertThat(original.length()).isGreaterThan(20_000);
        DocumentDocument doc = documentService.createText(
                TENANT, PROJECT, PATH, "Handbook", List.of(), original, USERNAME_FOR_SEED, WriteActor.SYSTEM);

        connectAndCreateSession(PROJECT);
        foot.chat("The document '" + PATH + "' is a long handbook with " + SECTIONS + " sections. Find the "
                + "rotation code in 'Section " + SECRET_SECTION + "'. Then append one line to the END of the "
                + "document, exactly: 'Checked: <the rotation code>'. Do not change anything else in the "
                + "document. Answer with the code.");

        boolean appended = pollUntil(TIMEOUT, () -> content(doc.getId()).contains("Checked: " + SECRET));
        String after = content(doc.getId());
        assertThat(appended)
                .as("the agent should have appended 'Checked: %s' within %ds", SECRET, TIMEOUT.toSeconds())
                .isTrue();
        assertThat(after)
                .as("everything that was there stays, byte for byte — only a line is added")
                .startsWith(original);
        assertThat(after.substring(original.length())).contains("Checked: " + SECRET);

        List<Document> fullRewrites = findAll(
                "chat_messages",
                Filters.and(Filters.eq("tenantId", TENANT), Filters.in("tags", "TOOL_CALL:doc_write")));
        assertThat(fullRewrites)
                .as("an existing long document is changed with doc_append/doc_edit, not by sending it all again")
                .isEmpty();
    }

    private String content(String id) {
        return documentService.readContent(documentService.findById(id).orElseThrow());
    }

    private static String handbook() {
        StringBuilder sb = new StringBuilder("# Handbook\n\n");
        for (int i = 1; i <= SECTIONS; i++) {
            sb.append("## Section ").append(i).append("\n\n");
            sb.append("Routine notes for section ").append(i).append(". ");
            sb.append("Nothing in here needs an action; the operating procedure is unchanged since the last "
                    + "review and the owners have confirmed the contact list. ".repeat(4));
            if (i == SECRET_SECTION) {
                sb.append("The rotation code of this section is ")
                        .append(SECRET)
                        .append(". ");
            }
            sb.append("\n\n");
        }
        return sb.toString();
    }

    private static final String USERNAME_FOR_SEED = "aitest";

    private void assumeAiProviderConfigured() {
        Document providerSetting = findOne(
                "settings", Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("key", "ai.default.provider")));
        String provider = providerSetting == null ? null : providerSetting.getString("value");
        assumeTrue(
                provider != null && !provider.isBlank(),
                "Test requires ai.default.provider — configure an LLM provider in confidential/init-settings.yaml.");
        Document apiKey = findOne(
                "settings",
                Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("key", "ai.provider." + provider + ".apiKey")));
        String enc = apiKey == null ? null : apiKey.getString("value");
        assumeTrue(enc != null && !enc.isBlank(), "Test requires ai.provider." + provider + ".apiKey.");
    }
}
