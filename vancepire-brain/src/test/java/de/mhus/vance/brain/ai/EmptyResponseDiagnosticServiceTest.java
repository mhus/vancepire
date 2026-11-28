package de.mhus.vance.brain.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.ai.EmptyResponseDiagnosticService.DiagnosticCall;
import de.mhus.vance.brain.tools.BuiltInToolSource;
import de.mhus.vance.shared.megadodo.MegadodoService;
import de.mhus.vance.toolpack.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the empty-response diagnostics: the candidate diff
 * (conversation text vs. offered tools array), the origin
 * classification and the Megadodo event selection.
 */
class EmptyResponseDiagnosticServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-10T00:00:00Z");

    private BuiltInToolSource builtIns;
    private MegadodoService megadodo;
    private EmptyResponseEvidenceStore store;

    @BeforeEach
    void setUp() {
        builtIns = mock(BuiltInToolSource.class);
        megadodo = mock(MegadodoService.class);
        store = new EmptyResponseEvidenceStore(Clock.fixed(NOW, ZoneOffset.UTC));
        // Build the inventory first, then stub list(): each tool() call
        // opens its own when() stub, and a stub opened inside another
        // when() call is Mockito's unfinished-stubbing trap.
        List<Tool> inventory = List.of(tool("doc_read"), tool("doc_write"), tool("doc_write_lines"));
        when(builtIns.list()).thenReturn(inventory);
    }

    // ──────────────────── fixtures ────────────────────

    private static Tool tool(String name) {
        Tool t = mock(Tool.class);
        when(t.name()).thenReturn(name);
        return t;
    }

    private static ChatRequest request(
            @Nullable String systemText,
            @Nullable String userText,
            @Nullable String assistantText,
            String... offeredTools) {
        List<dev.langchain4j.data.message.ChatMessage> messages = new java.util.ArrayList<>();
        if (systemText != null) {
            messages.add(SystemMessage.from(systemText));
        }
        if (userText != null) {
            messages.add(UserMessage.from(userText));
        }
        if (assistantText != null) {
            messages.add(AiMessage.from(assistantText));
        }
        ChatRequest.Builder builder = ChatRequest.builder().messages(messages);
        List<ToolSpecification> specs = new java.util.ArrayList<>();
        for (String name : offeredTools) {
            specs.add(ToolSpecification.builder().name(name).build());
        }
        // toolSpecifications(...) is a setter like messages(...) — one
        // call with the full list, or each loop turn replaces the last.
        return builder.toolSpecifications(specs).build();
    }

    private static DiagnosticCall call() {
        return new DiagnosticCall("tenant-a", "project-b", "session-c", "process-d", "arthur");
    }

    private EmptyResponseDiagnosticService service() {
        return new EmptyResponseDiagnosticService(builtIns, megadodo, store);
    }

    /** A wire capture registered in the store, as the HTTP recorder would file it. */
    private static EmptyResponseEvidence capture(String modelName, String frame) {
        return new EmptyResponseEvidence(
                NOW,
                EmptyResponseEvidence.Kind.STREAM,
                "https://gateway.example/v1",
                modelName,
                200,
                List.of("x-request-id: req-1"),
                List.of(frame),
                false);
    }

    // ──────────────────── candidate diff ────────────────────

    @Test
    void phantomNameInSystemMessage_isCandidate_withOriginPrompt() {
        EmptyResponseDiagnosticService.Diagnosis diagnosis =
                service().diagnose(request("Use doc_write to create the report.", "go", null, "doc_read"));

        assertThat(diagnosis.candidates()).containsExactly("doc_write");
        assertThat(diagnosis.origin()).isEqualTo(EmptyResponseDiagnosticService.ORIGIN_PROMPT);
        assertThat(diagnosis.offeredTools()).isEqualTo(1);
    }

    @Test
    void phantomNameInUserMessage_hasOriginUser_overContext() {
        EmptyResponseDiagnosticService.Diagnosis diagnosis = service()
                .diagnose(request("system", "please run doc_write now", "earlier I mentioned doc_read", "doc_read"));

        assertThat(diagnosis.candidates()).containsExactly("doc_write");
        // A user-originated name is the actionable variant: the user asked
        // for a tool this surface does not offer.
        assertThat(diagnosis.origin()).isEqualTo(EmptyResponseDiagnosticService.ORIGIN_USER);
    }

    @Test
    void phantomNameOnlyInHistory_hasOriginContext() {
        EmptyResponseDiagnosticService.Diagnosis diagnosis =
                service().diagnose(request("system", "user text", "assistant used doc_write earlier", "doc_read"));

        assertThat(diagnosis.candidates()).containsExactly("doc_write");
        assertThat(diagnosis.origin()).isEqualTo(EmptyResponseDiagnosticService.ORIGIN_CONTEXT);
    }

    @Test
    void offeredToolMentionedInConversation_isNoCandidate() {
        EmptyResponseDiagnosticService.Diagnosis diagnosis = service()
                .diagnose(
                        request("system mentions doc_write and doc_read", "user text", null, "doc_read", "doc_write"));

        assertThat(diagnosis.candidates()).isEmpty();
    }

    @Test
    void longerToolNameDoesNotMatchAsSubstring() {
        // "doc_write_lines" is a distinct token — it must not make
        // "doc_write" a candidate by substring, nor the other way round.
        EmptyResponseDiagnosticService.Diagnosis diagnosis =
                service().diagnose(request("use doc_write_lines", "user text", null, "doc_write"));

        assertThat(diagnosis.candidates()).containsExactly("doc_write_lines");
    }

    @Test
    void uppercaseVariantIsNormalized_notProse() {
        // Token collection lowercases: users write tool names in any
        // caps form ("Doc_Write please"), and a name is a name — the
        // uppercase spelling does not hide a phantom candidate.
        EmptyResponseDiagnosticService.Diagnosis diagnosis =
                service().diagnose(request("The DOC_WRITE section of the manual", "user text", null, "doc_read"));

        assertThat(diagnosis.candidates()).containsExactly("doc_write");
    }

    // ──────────────────── event selection ────────────────────

    @Test
    void phantomCase_firesMegadodo() {
        service()
                .onEmptyResponseExhausted(
                        call(), request("use doc_write", "user text", null, "doc_read"), "glm-5.3", 3);

        verify(megadodo)
                .phantomToolCallSuspected(
                        eq("tenant-a"),
                        eq("project-b"),
                        eq("process-d"),
                        eq("glm-5.3"),
                        eq(List.of("doc_write")),
                        eq(EmptyResponseDiagnosticService.ORIGIN_PROMPT),
                        eq(3));
    }

    @Test
    void genuineBlankCase_drainsWireCaptures() {
        store.register(capture("mystery-model", "[DONE]"));

        service().onEmptyResponseExhausted(call(), request("hello", "hi", null, "doc_read"), "openai:mystery-model", 3);

        verify(megadodo).emptyModelResponse("tenant-a", "project-b", "process-d", "openai:mystery-model", 3);
        // The WARN log is the blank case's only transcript channel — the
        // capture must not linger for the next report.
        assertThat(store.drainRecent("openai:mystery-model")).isEmpty();
    }

    @Test
    void blankCase_firesTheEmptyResponseRow() {
        service()
                .onEmptyResponseExhausted(
                        call(), request("clean system text", "clean user text", null, "doc_read"), "glm-5.3", 2);

        verify(megadodo).emptyModelResponse(eq("tenant-a"), eq("project-b"), eq("process-d"), eq("glm-5.3"), eq(2));
    }

    @Test
    void aThrowingMegadodo_doesNotBreakTheReportingCall() {
        doThrow(new RuntimeException("mongo down"))
                .when(megadodo)
                .phantomToolCallSuspected(anyString(), any(), any(), anyString(), anyList(), anyString(), anyInt());

        assertThatCode(() -> service()
                        .onEmptyResponseExhausted(
                                call(), request("use doc_write", "user text", null, "doc_read"), "glm-5.3", 3))
                .doesNotThrowAnyException();
    }

}
