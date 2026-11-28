package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.api.session.SessionMetadataPatchRequest;
import de.mhus.vance.api.session.SessionStatus;
import de.mhus.vance.api.thinkprocess.PromptMode;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.session.exchange.SessionExchangeService;
import de.mhus.vance.shared.session.exchange.SessionImportModel.ImportFormat;
import de.mhus.vance.shared.session.exchange.SessionImportModel.ImportRequest;
import de.mhus.vance.shared.session.exchange.SessionImportModel.ImportResult;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * End-to-end coverage for {@link SessionExchangeService} against the real
 * shared persistence layer (Mongo testcontainer, no LLM):
 *
 * <ul>
 *   <li>Vance export → import round-trip preserves messages, order,
 *       chat-process reconstruction and title.</li>
 *   <li>A Claude-Code transcript imports into a fresh, continuable session
 *       (chat process bootstrapped, status IDLE, tool blocks folded).</li>
 * </ul>
 */
@Tag("it")
class SessionExchangeE2ETest extends AbstractAiTest {

    @Autowired private SessionExchangeService exchangeService;
    @Autowired private SessionService sessionService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ChatMessageService chatMessageService;

    @Test
    void vanceRoundTrip_preservesMessagesOrderAndChatProcess() throws Exception {
        String srcProject = "exch-src-" + System.currentTimeMillis();
        SessionDocument src = sessionService.create(
                TENANT, "wile.coyote", srcProject, "Wile", "web", "", "test", false);
        String srcId = src.getSessionId();
        ThinkProcessDocument proc = thinkProcessService.create(
                TENANT, srcProject, srcId, CHAT_PROCESS_NAME, "arthur", null, null, null,
                null, null, "arthur", null, PromptMode.APPEND, null);
        sessionService.setChatProcessId(srcId, proc.getId());
        sessionService.markBootstrapped(srcId);
        sessionService.patchMetadata(srcId,
                SessionMetadataPatchRequest.builder().title("Src Title").build());
        append(srcId, proc.getId(), ChatRole.USER, "first question");
        append(srcId, proc.getId(), ChatRole.ASSISTANT, "first answer");

        byte[] exported = export(srcId);

        String dstProject = "exch-dst-" + System.currentTimeMillis();
        ImportResult r = exchangeService.importSession(
                new ByteArrayInputStream(exported),
                new ImportRequest(TENANT, dstProject, "wile.coyote", null,
                        null, null, null, ImportFormat.AUTO, false));

        assertThat(r.detectedFormat()).isEqualTo("VANCE");
        assertThat(r.messageCount()).isEqualTo(2);
        assertThat(r.title()).isEqualTo("Src Title");

        SessionDocument imported = sessionService.findBySessionId(r.sessionId()).orElseThrow();
        assertThat(imported.getProjectId()).isEqualTo(dstProject);
        assertThat(imported.getStatus()).isEqualTo(SessionStatus.IDLE);
        assertThat(imported.getChatProcessId()).isNotBlank();
        assertThat(imported.getTitle()).isEqualTo("Src Title");

        List<ChatMessageDocument> history = chatMessageService.history(
                TENANT, r.sessionId(), imported.getChatProcessId());
        assertThat(history).extracting(ChatMessageDocument::getContent)
                .containsExactly("first question", "first answer");
    }

    @Test
    void claudeImport_createsContinuableSessionWithFoldedTools() throws Exception {
        String claude = String.join("\n",
                "{\"type\":\"ai-title\",\"aiTitle\":\"Imported Chat\"}",
                "{\"type\":\"user\",\"timestamp\":\"2026-07-01T10:00:05Z\","
                        + "\"message\":{\"role\":\"user\",\"content\":\"do the thing\"}}",
                "{\"type\":\"assistant\",\"timestamp\":\"2026-07-01T10:00:10Z\","
                        + "\"message\":{\"role\":\"assistant\",\"content\":["
                        + "{\"type\":\"text\",\"text\":\"working\"},"
                        + "{\"type\":\"tool_use\",\"name\":\"Bash\",\"input\":{\"command\":\"ls\"}}"
                        + "]}}");

        String project = "exch-claude-" + System.currentTimeMillis();
        ImportResult r = exchangeService.importSession(
                new ByteArrayInputStream(claude.getBytes(StandardCharsets.UTF_8)),
                new ImportRequest(TENANT, project, "wile.coyote", null,
                        "arthur", null, null, ImportFormat.AUTO, true));

        assertThat(r.detectedFormat()).isEqualTo("CLAUDE");
        assertThat(r.messageCount()).isEqualTo(2);
        assertThat(r.memoryCount()).isEqualTo(1);  // --as-memory seed
        assertThat(r.title()).isEqualTo("Imported Chat");

        SessionDocument imported = sessionService.findBySessionId(r.sessionId()).orElseThrow();
        assertThat(imported.getStatus()).isEqualTo(SessionStatus.IDLE);
        assertThat(imported.getChatProcessId()).isNotBlank();

        List<ChatMessageDocument> history = chatMessageService.history(
                TENANT, r.sessionId(), imported.getChatProcessId());
        assertThat(history).hasSize(2);
        assertThat(history.get(1).getContent()).contains("⚙ Bash(command=ls)");
        assertThat(history.get(1).getTags()).contains("TOOL_CALL:Bash");
    }

    private void append(String sessionId, String procId, ChatRole role, String content) {
        chatMessageService.append(ChatMessageDocument.builder()
                .tenantId(TENANT)
                .sessionId(sessionId)
                .thinkProcessId(procId)
                .role(role)
                .content(content)
                .build());
    }

    private byte[] export(String sessionId) {
        SessionDocument s = sessionService.findBySessionId(sessionId).orElseThrow();
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        try {
            exchangeService.writeExport(os, s);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return os.toByteArray();
    }
}
