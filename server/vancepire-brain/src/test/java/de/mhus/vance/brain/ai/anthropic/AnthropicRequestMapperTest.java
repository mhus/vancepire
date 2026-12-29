package de.mhus.vance.brain.ai.anthropic;

import static org.assertj.core.api.Assertions.assertThat;

import com.anthropic.client.AnthropicClient;
import com.anthropic.models.messages.MessageCreateParams;
import de.mhus.vance.brain.ai.AiChatOptions;
import de.mhus.vance.brain.ai.CacheBoundary;
import de.mhus.vance.brain.ai.ModelCapability;
import de.mhus.vance.brain.ai.ModelInfo;
import de.mhus.vance.brain.ai.ModelSize;
import de.mhus.vance.brain.ai.OutputTokenParam;
import de.mhus.vance.brain.ai.SystemBlockKind;
import de.mhus.vance.brain.ai.ThinkingLevel;
import de.mhus.vance.brain.ai.ThinkingMode;
import de.mhus.vance.brain.ai.ToolChoicePolicy;
import de.mhus.vance.brain.ai.VanceSystemMessage;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Cache-marker placement rules in {@link AnthropicRequestMapper}.
 *
 * <p>Tests target {@link AnthropicRequestMapper#buildBody} directly so
 * they don't need an {@code AnthropicClient} or live SDK builder — the
 * generated body Map is exactly what eventually flows out via
 * {@code MessageCreateParams.Builder.putAdditionalBodyProperty(...)}.
 */
class AnthropicRequestMapperTest {

    @Test
    void cacheMarker_setsOnLastSystemBlock_whenAllStatic() {
        ChatRequest request = buildRequest(
                List.of(SystemMessage.from("rule one"), SystemMessage.from("rule two"), UserMessage.from("hi")));
        AiChatOptions options = optionsWithBoundary(CacheBoundary.SYSTEM_AND_TOOLS);

        Map<String, Object> body = buildBody(request, options);
        List<Map<String, Object>> system = systemBlocks(body);

        assertThat(system).hasSize(2);
        assertThat(system.get(0)).doesNotContainKey("cache_control");
        assertThat(system.get(1)).containsKey("cache_control");
        assertThat(system.get(1).get("cache_control")).isEqualTo(Map.of("type", "ephemeral"));
    }

    @Test
    void cacheMarker_setsOnLastStaticBlock_whenDynamicBlocksFollow() {
        ChatRequest request = buildRequest(List.of(
                SystemMessage.from("static base"),
                new VanceSystemMessage("static skills", SystemBlockKind.STATIC),
                VanceSystemMessage.dynamic("working memory turn 1"),
                VanceSystemMessage.dynamic("plan todos turn 1"),
                UserMessage.from("hi")));
        AiChatOptions options = optionsWithBoundary(CacheBoundary.SYSTEM_AND_TOOLS);

        Map<String, Object> body = buildBody(request, options);
        List<Map<String, Object>> system = systemBlocks(body);

        assertThat(system).hasSize(4);
        assertThat(system.get(0)).doesNotContainKey("cache_control");
        // Last STATIC at index 1 — that's where the marker goes.
        assertThat(system.get(1)).containsKey("cache_control");
        // Dynamic tail must NOT carry the marker — they ride outside
        // the cache hash.
        assertThat(system.get(2)).doesNotContainKey("cache_control");
        assertThat(system.get(3)).doesNotContainKey("cache_control");
    }

    @Test
    void noSystemCacheMarker_whenAllDynamic() {
        ChatRequest request = buildRequest(List.of(
                VanceSystemMessage.dynamic("turn-stamp 1"),
                VanceSystemMessage.dynamic("turn-stamp 2"),
                UserMessage.from("hi")));
        AiChatOptions options = optionsWithBoundary(CacheBoundary.SYSTEM_AND_TOOLS);

        Map<String, Object> body = buildBody(request, options);
        List<Map<String, Object>> system = systemBlocks(body);

        assertThat(system).hasSize(2);
        assertThat(system.get(0)).doesNotContainKey("cache_control");
        assertThat(system.get(1)).doesNotContainKey("cache_control");
    }

    @Test
    void cacheBoundaryNone_setsNoMarkerEvenWithStaticBlocks() {
        ChatRequest request = buildRequest(
                List.of(SystemMessage.from("rule one"), SystemMessage.from("rule two"), UserMessage.from("hi")));
        AiChatOptions options = optionsWithBoundary(CacheBoundary.NONE);

        Map<String, Object> body = buildBody(request, options);
        List<Map<String, Object>> system = systemBlocks(body);

        assertThat(system).hasSize(2);
        assertThat(system.get(0)).doesNotContainKey("cache_control");
        assertThat(system.get(1)).doesNotContainKey("cache_control");
    }

    @Test
    void toolMarkerStillSetIndependently_regardlessOfSystemBlockKind() {
        // All-dynamic system → no system-side marker. Tools-side
        // marker must still fire when CacheBoundary.cachesTools()
        // holds.
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(VanceSystemMessage.dynamic("dynamic-only"), UserMessage.from("call a tool")))
                .toolSpecifications(toolSpec("alpha"), toolSpec("bravo"))
                .build();
        AiChatOptions options = optionsWithBoundary(CacheBoundary.SYSTEM_AND_TOOLS);

        Map<String, Object> body = buildBody(request, options);
        List<Map<String, Object>> system = systemBlocks(body);
        List<Map<String, Object>> tools = toolBlocks(body);

        assertThat(system).hasSize(1);
        assertThat(system.get(0)).doesNotContainKey("cache_control");
        // Tools sorted alphabetically; marker on the last (= "bravo").
        assertThat(tools).hasSize(2);
        assertThat(tools.get(0).get("name")).isEqualTo("alpha");
        assertThat(tools.get(0)).doesNotContainKey("cache_control");
        assertThat(tools.get(1).get("name")).isEqualTo("bravo");
        assertThat(tools.get(1)).containsKey("cache_control");
    }

    @Test
    void engineWithoutKindHints_defaultsToStaticForAllBlocks() {
        // Plain SystemMessage.from(...) — no Vance kind. Behaviour
        // must be identical to the legacy single-block flow.
        ChatRequest request = buildRequest(List.of(
                SystemMessage.from("first"),
                SystemMessage.from("second"),
                SystemMessage.from("third"),
                UserMessage.from("hi")));
        AiChatOptions options = optionsWithBoundary(CacheBoundary.SYSTEM_AND_TOOLS);

        Map<String, Object> body = buildBody(request, options);
        List<Map<String, Object>> system = systemBlocks(body);

        assertThat(system).hasSize(3);
        assertThat(system.get(0)).doesNotContainKey("cache_control");
        assertThat(system.get(1)).doesNotContainKey("cache_control");
        // Marker on the last block — the "all STATIC" specialcase.
        assertThat(system.get(2)).containsKey("cache_control");
    }

    @Test
    void thinking_off_omitsBlock() {
        ChatRequest request = buildRequest(List.of(SystemMessage.from("rule"), UserMessage.from("hi")));
        AiChatOptions options =
                AiChatOptions.builder().thinkingLevel(ThinkingLevel.OFF).build();

        Map<String, Object> body = buildBody(request, options);

        assertThat(body).doesNotContainKeys("thinking", "output_config");
    }

    @Test
    void thinking_adaptive_carriesTheLevelAsEffort() {
        Map<String, Object> body = thinkingBody(ThinkingLevel.HIGH, ThinkingMode.ADAPTIVE);

        assertThat(body.get("thinking")).isEqualTo(Map.of("type", "adaptive", "display", "summarized"));
        assertThat(body.get("output_config")).isEqualTo(Map.of("effort", "high"));
    }

    @Test
    void thinking_adaptive_mapsMinimalToTheLowestEffort() {
        assertThat(thinkingBody(ThinkingLevel.MINIMAL, ThinkingMode.ADAPTIVE).get("output_config"))
                .isEqualTo(Map.of("effort", "low"));
        assertThat(thinkingBody(ThinkingLevel.LOW, ThinkingMode.ADAPTIVE).get("output_config"))
                .isEqualTo(Map.of("effort", "low"));
        assertThat(thinkingBody(ThinkingLevel.MEDIUM, ThinkingMode.ADAPTIVE).get("output_config"))
                .isEqualTo(Map.of("effort", "medium"));
    }

    @Test
    void thinking_budget_emitsEnabledBlockWith16kBudget_andNoEffort() {
        Map<String, Object> body = thinkingBody(ThinkingLevel.HIGH, ThinkingMode.BUDGET);

        assertThat(body.get("thinking")).isEqualTo(Map.of("type", "enabled", "budget_tokens", 16000));
        assertThat(body).doesNotContainKey("output_config");
    }

    @Test
    void thinking_budgetsRiseMonotonically_fromTheDocumentedMinimum() {
        List<Integer> budgets = new ArrayList<>();
        for (ThinkingLevel level :
                List.of(ThinkingLevel.MINIMAL, ThinkingLevel.LOW, ThinkingLevel.MEDIUM, ThinkingLevel.HIGH)) {
            Map<?, ?> thinking =
                    (Map<?, ?>) thinkingBody(level, ThinkingMode.BUDGET).get("thinking");
            budgets.add((Integer) thinking.get("budget_tokens"));
        }

        assertThat(budgets).isSorted().doesNotHaveDuplicates();
        assertThat(budgets.get(0)).isGreaterThanOrEqualTo(1024);
    }

    @Test
    void interleavedThinkingHeader_onlyForTheBudgetForm() {
        assertThat(betaHeaders(ThinkingMode.BUDGET)).containsExactly("interleaved-thinking-2025-05-14");
        assertThat(betaHeaders(ThinkingMode.ADAPTIVE)).isEmpty();
    }

    private static List<String> betaHeaders(ThinkingMode mode) {
        AiChatOptions options =
                AiChatOptions.builder().thinkingLevel(ThinkingLevel.HIGH).build();
        return new AnthropicDirectChatModel(
                        Mockito.mock(AnthropicClient.class), "claude-test", 32000, options, modelWith(mode))
                .buildParams(buildRequest(List.of(UserMessage.from("hi"))))
                ._additionalHeaders()
                .values("anthropic-beta");
    }

    private static Map<String, Object> thinkingBody(ThinkingLevel level, ThinkingMode mode) {
        ChatRequest request = buildRequest(List.of(SystemMessage.from("rule"), UserMessage.from("hi")));
        AiChatOptions options = AiChatOptions.builder().thinkingLevel(level).build();
        return buildBody(request, options, modelWith(mode));
    }

    private static ModelInfo modelWith(ThinkingMode mode) {
        return new ModelInfo(
                "anthropic",
                "claude-test",
                200_000,
                8192,
                ModelSize.LARGE,
                Set.of(ModelCapability.THINKING),
                60,
                0,
                false,
                /*messageParser*/ null,
                /*pricing*/ null,
                OutputTokenParam.MAX_TOKENS,
                Set.of(),
                /*reasoningEffortWhenOff*/ null,
                /*maxTools*/ null,
                /*mergeSystemMessages*/ false,
                /*fimTemplate*/ null,
                /*minCacheableInputTokens*/ null,
                /*maxOutputTokens*/ 0,
                ToolChoicePolicy.AUTO,
                mode);
    }

    @Test
    void userMessage_textOnly_emitsPlainStringContent() {
        ChatRequest request = buildRequest(List.of(SystemMessage.from("rule"), UserMessage.from("plain question")));

        Map<String, Object> body = buildBody(request, AiChatOptions.defaults());
        List<Map<String, Object>> messages = userMessages(body);

        assertThat(messages).hasSize(1);
        assertThat(messages.get(0).get("content")).isEqualTo("plain question");
    }

    @Test
    void userMessage_singleTextContentBlock_unwrapsToString() {
        // UserMessage built with one TextContent should render as a
        // bare string for cache-key stability with the legacy path.
        ChatRequest request = buildRequest(List.of(UserMessage.from(List.of(TextContent.from("just text")))));

        Map<String, Object> body = buildBody(request, AiChatOptions.defaults());
        List<Map<String, Object>> messages = userMessages(body);

        assertThat(messages.get(0).get("content")).isEqualTo("just text");
    }

    @Test
    void userMessage_imageAndText_emitsImageBlockBeforeText() {
        byte[] png = new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47};
        String base64 = Base64.getEncoder().encodeToString(png);
        UserMessage user =
                UserMessage.from(List.of(ImageContent.from(base64, "image/png"), TextContent.from("describe this")));
        ChatRequest request = buildRequest(List.of(user));

        Map<String, Object> body = buildBody(request, AiChatOptions.defaults());
        List<Map<String, Object>> blocks = userContentBlocks(body, 0);

        assertThat(blocks).hasSize(2);
        assertThat(blocks.get(0).get("type")).isEqualTo("image");
        assertThat(blocks.get(1).get("type")).isEqualTo("text");
        assertThat(blocks.get(1).get("text")).isEqualTo("describe this");
        Map<?, ?> source = (Map<?, ?>) blocks.get(0).get("source");
        assertThat(source.get("type")).isEqualTo("base64");
        assertThat(source.get("media_type")).isEqualTo("image/png");
        assertThat(source.get("data")).isEqualTo(base64);
    }

    @Test
    void userMessage_pdfBlock_emitsDocumentType() {
        byte[] pdf = new byte[] {0x25, 0x50, 0x44, 0x46};
        String base64 = Base64.getEncoder().encodeToString(pdf);
        UserMessage user = UserMessage.from(
                List.of(PdfFileContent.from(base64, "application/pdf"), TextContent.from("summarise")));
        ChatRequest request = buildRequest(List.of(user));

        Map<String, Object> body = buildBody(request, AiChatOptions.defaults());
        List<Map<String, Object>> blocks = userContentBlocks(body, 0);

        assertThat(blocks.get(0).get("type")).isEqualTo("document");
        Map<?, ?> source = (Map<?, ?>) blocks.get(0).get("source");
        assertThat(source.get("media_type")).isEqualTo("application/pdf");
    }

    @Test
    void userMessage_attachmentCacheMarkerOnLastAttachment_whenCacheBoundaryActive() {
        byte[] dummy = new byte[] {1, 2, 3};
        String base64 = Base64.getEncoder().encodeToString(dummy);
        UserMessage user = UserMessage.from(List.of(
                ImageContent.from(base64, "image/png"),
                PdfFileContent.from(base64, "application/pdf"),
                TextContent.from("describe both")));
        ChatRequest request = buildRequest(List.of(user));
        AiChatOptions options = AiChatOptions.builder()
                .cacheBoundary(CacheBoundary.SYSTEM_AND_TOOLS)
                .build();

        Map<String, Object> body = buildBody(request, options);
        List<Map<String, Object>> blocks = userContentBlocks(body, 0);

        // Image (idx 0) — no marker
        assertThat(blocks.get(0)).doesNotContainKey("cache_control");
        // PDF (idx 1, last attachment) — marker
        assertThat(blocks.get(1)).containsKey("cache_control");
        // Text (idx 2) — no marker
        assertThat(blocks.get(2)).doesNotContainKey("cache_control");
    }

    @Test
    void userMessage_noAttachmentCacheMarker_whenBoundaryNone() {
        byte[] dummy = new byte[] {1};
        String base64 = Base64.getEncoder().encodeToString(dummy);
        UserMessage user = UserMessage.from(
                List.of(PdfFileContent.from(base64, "application/pdf"), TextContent.from("summarise")));
        ChatRequest request = buildRequest(List.of(user));
        AiChatOptions options =
                AiChatOptions.builder().cacheBoundary(CacheBoundary.NONE).build();

        Map<String, Object> body = buildBody(request, options);
        List<Map<String, Object>> blocks = userContentBlocks(body, 0);

        assertThat(blocks.get(0)).doesNotContainKey("cache_control");
    }

    @Test
    void stopSequences_emitWhenSet() {
        ChatRequest request = buildRequest(List.of(UserMessage.from("hi")));
        AiChatOptions options = AiChatOptions.builder()
                .stopSequences(List.of("STOP", "</answer>"))
                .build();

        Map<String, Object> body = buildBody(request, options);

        assertThat(body).containsEntry("stop_sequences", List.of("STOP", "</answer>"));
    }

    @Test
    void samplingParams_neverReachTheWire_evenWhenSet() {
        // API version 2026-10-21 answers each of these with a 400. Goes through
        // the full SDK params, not just buildBody: temperature used to be
        // written past the body map.
        ChatRequest request = ChatRequest.builder()
                .messages(List.of(UserMessage.from("hi")))
                .temperature(0.3)
                .topP(0.8)
                .topK(20)
                .build();
        AiChatOptions options = AiChatOptions.builder()
                .temperature(0.2)
                .topP(0.9)
                .topK(40)
                .stopSequences(List.of("STOP"))
                .build();
        MessageCreateParams.Builder builder =
                MessageCreateParams.builder().model("claude-test").maxTokens(100);

        AnthropicRequestMapper.apply(builder, request, options, modelWith());

        assertThat(builder.build()._additionalBodyProperties())
                .containsKey("stop_sequences")
                .doesNotContainKeys("temperature", "top_p", "top_k");
    }

    @Test
    void stopSequences_absentWhenNull() {
        ChatRequest request = buildRequest(List.of(UserMessage.from("hi")));
        AiChatOptions options = AiChatOptions.builder().build();

        Map<String, Object> body = buildBody(request, options);

        assertThat(body).doesNotContainKey("stop_sequences");
    }

    @Test
    void stopSequences_omittedWhenEmpty() {
        ChatRequest request = buildRequest(List.of(UserMessage.from("hi")));
        AiChatOptions options = AiChatOptions.builder().stopSequences(List.of()).build();

        Map<String, Object> body = buildBody(request, options);

        assertThat(body).doesNotContainKey("stop_sequences");
    }

    @Test
    void tailMarker_sitsOnTheLastConversationBlock_whenTheModelCarriesMidConversationSystem() {
        ChatRequest request = buildRequest(List.of(
                SystemMessage.from("static base"),
                VanceSystemMessage.dynamic("working memory"),
                UserMessage.from("hi"),
                AiMessage.from("hello"),
                UserMessage.from("and now?")));
        AiChatOptions options = optionsWithBoundary(CacheBoundary.SYSTEM_AND_TOOLS_AND_TAIL);

        Map<String, Object> body = buildBody(request, options, modelWith(ModelCapability.MID_CONVERSATION_SYSTEM));
        List<Map<String, Object>> messages = userMessages(body);

        // The dynamic block left the system array entirely — an edit there
        // invalidates the message cache along with the system cache and would
        // undo the history breakpoint on every turn.
        assertThat(systemBlocks(body)).hasSize(1);
        assertThat(systemBlocks(body).get(0)).containsKey("cache_control");
        // … and rides along after the marker as a mid-conversation message.
        assertThat(messages).hasSize(4);
        assertThat(messages.get(3).get("role")).isEqualTo("system");
        assertThat(messages.get(3).get("content")).isEqualTo("working memory");
        assertThat(messages.get(3)).doesNotContainKey("cache_control");
        List<Map<String, Object>> lastConversation = userContentBlocks(body, 2);
        assertThat(lastConversation.get(lastConversation.size() - 1)).containsKey("cache_control");
    }

    @Test
    void tailMarker_isDemoted_whenTheModelRejectsMidConversationSystemMessages() {
        // Same request, a model without the capability: today's layout. A
        // {role:"system"} message would be a hard 400 there, and a history
        // marker over a mutating system tail would write a fresh full-prefix
        // entry every turn (~1.25x instead of 1x).
        ChatRequest request = buildRequest(List.of(
                SystemMessage.from("static base"),
                VanceSystemMessage.dynamic("working memory"),
                UserMessage.from("hi")));
        AiChatOptions options = optionsWithBoundary(CacheBoundary.SYSTEM_AND_TOOLS_AND_TAIL);

        Map<String, Object> body = buildBody(request, options);

        assertThat(systemBlocks(body)).hasSize(2);
        assertThat(userMessages(body)).hasSize(1);
        // Single-text user messages keep the plain-string form without a tail
        // marker — nothing is marked in the history.
        assertThat(userMessages(body).get(0).get("content")).isEqualTo("hi");
    }

    @Test
    void tailMode_rendersTextOnlyUserMessagesInBlockForm() {
        // The marked last message is a block array; a message that changed
        // shape between "last" and "not last" would move the prefix hash.
        ChatRequest request = buildRequest(List.of(SystemMessage.from("rule"), UserMessage.from("plain question")));
        AiChatOptions options = optionsWithBoundary(CacheBoundary.SYSTEM_AND_TOOLS_AND_TAIL);

        Map<String, Object> body = buildBody(request, options, modelWith(ModelCapability.MID_CONVERSATION_SYSTEM));
        List<Map<String, Object>> blocks = userContentBlocks(body, 0);

        assertThat(blocks).hasSize(1);
        assertThat(blocks.get(0).get("type")).isEqualTo("text");
        assertThat(blocks.get(0).get("text")).isEqualTo("plain question");
        assertThat(blocks.get(0)).containsKey("cache_control");
    }

    @Test
    void tailMarker_landsOnTheToolResult_inAToolLoop() {
        // The tool-loop case is where the money is: the growing history is
        // written once and read afterwards instead of being re-billed at
        // full input price every iteration.
        ChatRequest request = buildRequest(List.of(
                SystemMessage.from("rule"),
                UserMessage.from("do it"),
                AiMessage.from(ToolExecutionRequest.builder()
                        .id("call_1")
                        .name("tool_a")
                        .arguments("{}")
                        .build()),
                ToolExecutionResultMessage.from("call_1", "tool_a", "42")));
        AiChatOptions options = optionsWithBoundary(CacheBoundary.SYSTEM_AND_TOOLS_AND_TAIL);

        Map<String, Object> body = buildBody(request, options, modelWith(ModelCapability.MID_CONVERSATION_SYSTEM));
        List<Map<String, Object>> blocks = userContentBlocks(body, 2);

        assertThat(blocks.get(0).get("type")).isEqualTo("tool_result");
        assertThat(blocks.get(0)).containsKey("cache_control");
    }

    // ──────────────────── helpers ────────────────────

    /** Test shorthand: the same mapping against a model with no capabilities. */
    private static Map<String, Object> buildBody(ChatRequest request, AiChatOptions options) {
        return AnthropicRequestMapper.buildBody(request, options, modelWith());
    }

    private static Map<String, Object> buildBody(ChatRequest request, AiChatOptions options, ModelInfo model) {
        return AnthropicRequestMapper.buildBody(request, options, model);
    }

    /** Minimal chat model carrying exactly the named capabilities. */
    private static ModelInfo modelWith(ModelCapability... caps) {
        return new ModelInfo(
                "anthropic",
                "claude-test",
                200_000,
                8192,
                ModelSize.LARGE,
                Set.copyOf(Arrays.asList(caps)),
                60,
                0,
                false,
                /*messageParser*/ null,
                /*pricing*/ null,
                OutputTokenParam.MAX_TOKENS,
                Set.of(),
                /*reasoningEffortWhenOff*/ null,
                /*maxTools*/ null,
                /*mergeSystemMessages*/ false);
    }

    private static ChatRequest buildRequest(List<ChatMessage> messages) {
        return ChatRequest.builder().messages(new ArrayList<>(messages)).build();
    }

    private static AiChatOptions optionsWithBoundary(CacheBoundary boundary) {
        return AiChatOptions.builder().cacheBoundary(boundary).build();
    }

    private static ToolSpecification toolSpec(String name) {
        return ToolSpecification.builder()
                .name(name)
                .description(name + " description")
                .parameters(
                        JsonObjectSchema.builder().addStringProperty("input").build())
                .build();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> systemBlocks(Map<String, Object> body) {
        Object raw = body.get("system");
        if (raw == null) {
            return List.of();
        }
        return (List<Map<String, Object>>) raw;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toolBlocks(Map<String, Object> body) {
        Object raw = body.get("tools");
        if (raw == null) {
            return List.of();
        }
        return (List<Map<String, Object>>) raw;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> userMessages(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("messages");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> userContentBlocks(Map<String, Object> body, int messageIndex) {
        Map<String, Object> message = userMessages(body).get(messageIndex);
        Object content = message.get("content");
        if (content instanceof List<?> list) {
            return (List<Map<String, Object>>) list;
        }
        throw new IllegalStateException("user message content is not a block list: " + content);
    }
}
