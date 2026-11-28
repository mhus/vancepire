package de.mhus.vance.benchmark.judge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.llmtrace.LlmTraceDirection;
import de.mhus.vance.shared.llmtrace.LlmTraceDocument;
import de.mhus.vance.shared.llmtrace.LlmTraceService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;

/**
 * Unit coverage for {@link StructuralJudge#wasStructuredActionType} — the
 * discovery-reflex detection used by HowDoIReflexBenchmark.
 *
 * <p>The GLM-5.3-verda run (2026-09-12) exposed the original substring
 * needle as whitespace-brittle: the model emitted
 * {@code {"content": …, "intent": …, "reason": …, "type": "DISCOVER"}}
 * (keys sorted, space after the colon) and the reflex — which the
 * engine demonstrably executed — scored as "no discovery". The match
 * must parse the call JSON instead of assuming the model's formatting.
 */
class StructuralJudgeTest {

    private static final String TENANT = "acme";
    private static final String ROOT_ID = "root-process";
    private static final String PROC_ID = "chat-process";

    /** Verbatim from the verda run's {@code arthur_action} trace row. */
    private static final String SPACED_DISCOVER =
            "{\"content\": \"Check whether Vance has a \\\"Synchron-Modus\\\" feature\", "
                    + "\"intent\": \"Synchron-Modus aktivieren\", "
                    + "\"reason\": \"not a term I recognise\", "
                    + "\"type\": \"DISCOVER\"}";

    private LlmTraceService llmTraceService;
    private StructuralJudge judge;

    @BeforeEach
    void setUp() {
        llmTraceService = mock(LlmTraceService.class);
        ThinkProcessService thinkProcessService = mock(ThinkProcessService.class);
        when(thinkProcessService.findDescendantIds(ROOT_ID)).thenReturn(Set.of(PROC_ID));
        when(llmTraceService.listByProcess(anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(new PageImpl<>(List.of()));
        judge = new StructuralJudge(
                mock(DocumentService.class),
                mock(SettingService.class),
                llmTraceService,
                thinkProcessService,
                mock(ChatMessageService.class));
    }

    private void traceRow(LlmTraceDirection direction, String toolName, String content) {
        LlmTraceDocument doc = LlmTraceDocument.builder()
                .tenantId(TENANT)
                .processId(PROC_ID)
                .direction(direction)
                .toolName(toolName)
                .content(content)
                .build();
        when(llmTraceService.listByProcess(anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(new PageImpl<>(List.of(doc)));
    }

    @Test
    void matchesSpacedSortedJson() {
        // The verda formatting: space after the colon, "type" last.
        traceRow(LlmTraceDirection.TOOL_CALL, "arthur_action", SPACED_DISCOVER);
        assertThat(judge.wasStructuredActionType(TENANT, ROOT_ID, "DISCOVER")).isTrue();
    }

    @Test
    void matchesCompactJson() {
        traceRow(LlmTraceDirection.TOOL_CALL, "arthur_action", "{\"type\":\"DISCOVER\",\"intent\":\"x\"}");
        assertThat(judge.wasStructuredActionType(TENANT, ROOT_ID, "DISCOVER")).isTrue();
    }

    @Test
    void rejectsDifferentActionType() {
        traceRow(LlmTraceDirection.TOOL_CALL, "arthur_action", "{\"type\": \"ANSWER\", \"message\": \"hi\"}");
        assertThat(judge.wasStructuredActionType(TENANT, ROOT_ID, "DISCOVER")).isFalse();
    }

    @Test
    void substringFallbackForNonJsonContent() {
        // Degenerate content that is not parseable JSON keeps the old
        // compact-needle behavior.
        traceRow(LlmTraceDirection.TOOL_CALL, "eddie_action", "prefix \"type\":\"DISCOVER\" suffix");
        assertThat(judge.wasStructuredActionType(TENANT, ROOT_ID, "DISCOVER")).isTrue();
    }

    @Test
    void ignoresNonActionTools() {
        // A how_do_i tool call is not a structured action — the caller
        // detects it via wasToolCalled instead.
        traceRow(LlmTraceDirection.TOOL_CALL, "how_do_i", "{\"intent\": \"Synchron-Modus\", \"type\": \"DISCOVER\"}");
        assertThat(judge.wasStructuredActionType(TENANT, ROOT_ID, "DISCOVER")).isFalse();
    }

    @Test
    void ignoresToolResults() {
        traceRow(LlmTraceDirection.TOOL_RESULT, "arthur_action", SPACED_DISCOVER);
        assertThat(judge.wasStructuredActionType(TENANT, ROOT_ID, "DISCOVER")).isFalse();
    }

    @Test
    void tolerantOfNullContent() {
        traceRow(LlmTraceDirection.TOOL_CALL, "arthur_action", null);
        assertThat(judge.wasStructuredActionType(TENANT, ROOT_ID, "DISCOVER")).isFalse();
    }
}
