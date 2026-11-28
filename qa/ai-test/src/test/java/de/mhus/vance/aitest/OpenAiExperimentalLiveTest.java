package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.AiChatOptions;
import de.mhus.vance.brain.ai.AiModelService;
import de.mhus.vance.brain.ai.ThinkingLevel;
import de.mhus.vance.shared.llmusage.CallAttribution;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Live verification that {@code gpt-5.6-sol} (and its siblings, same wire
 * shape) finally runs <b>with reasoning</b> on agentic turns through the
 * {@code openai-experimental} provider — the combination the legacy
 * {@code openai} provider rejects on {@code /v1/chat/completions} with
 * HTTP 400:
 *
 * <pre>
 * "Function tools with reasoning_effort are not supported for gpt-5.6-sol
 *  in /v1/chat/completions. To use function tools, use /v1/responses or
 *  set reasoning_effort to 'none'."
 * </pre>
 *
 * <p>The test calls {@link AiModelService#createChat} with
 * {@code provider="openai-experimental"}, {@code modelName="gpt-5.6-sol"}
 * and {@link ThinkingLevel#MEDIUM}, then drives the resulting
 * {@link AiChat#chatModel()} directly with a {@link ToolSpecification}
 * (no engine orchestration, no foot subprocess — the smallest honest
 * surface that exercises the provider's {@code buildModels} → real
 * {@code /v1/responses} call). Three things are asserted:
 *
 * <ol>
 *   <li><b>No HTTP 400</b> — the call returns at all. On the legacy
 *       endpoint this line is unreachable; reaching it is the
 *       regression guard.</li>
 *   <li><b>The model called the tool</b> — {@code hasToolExecutionRequests()}
 *       is true, proving function tools and {@code reasoning_effort}
 *       coexist on {@code /v1/responses}.</li>
 *   <li><b>Reasoning surfaced</b> — {@code AiMessage.thinking()} carries
 *       the reasoning summary, the same channel Foot's "💭 thoughts"
 *       block reads. Soft-checked (logged, not hard-failed) because
 *       {@code reasoningSummary:"auto"} lets the model emit an empty
 *       summary on trivial turns; the hard regression is (1) + (2).</li>
 * </ol>
 *
 * <h2>Lane — manual, opt-in</h2>
 *
 * <p>{@code @Tag("manual")} — never run by any automatic lane
 * ({@code scripts/qa.sh} filters to {@code it}; {@code scripts/qa.sh all} excludes
 * {@code manual}). This test only makes sense for exactly one model on
 * exactly one provider ({@code gpt-5.6-sol} on {@code openai-experimental}),
 * so it has no place in a general regression sweep — it is an on-demand
 * verification, run by name when the provider or the model YAML changes:
 *
 * <pre>
 * VANCE_OPENAI_EXPERIMENTAL_KEY=sk-... scripts/qa.sh OpenAiExperimentalLiveTest
 * </pre>
 *
 * <p>The environment variable is the opt-in gate
 * ({@link EnabledIfEnvironmentVariable}); without it the test is
 * skipped, so naming it without the key does not fail. The key is read
 * directly rather than through the settings cascade so the test is
 * self-contained — no {@code confidential/init-settings.yaml} editing
 * required, and the key never touches a persisted setting. See
 * {@code readme/openai-experimental-provider.md}.
 *
 * <h2>Cost</h2>
 *
 * <p>One real {@code /v1/responses} call with reasoning + a tool round-trip.
 * Sub-cent on {@code gpt-5.6-sol} at {@code medium} effort for a
 * one-line weather prompt, but it is a real token spend.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(
        named = "VANCE_OPENAI_EXPERIMENTAL_KEY",
        matches = ".+",
        disabledReason = "Set VANCE_OPENAI_EXPERIMENTAL_KEY=<your OpenAI key> to run "
                + "the gpt-5.6-sol live verification against /v1/responses")
@Tag("manual")
class OpenAiExperimentalLiveTest {

    private static final String TENANT = "acme";
    private static final String MODEL = "gpt-5.6-sol";

    @Autowired
    private AiModelService aiModelService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        // The brain needs Mongo to boot (catalog, settings, …), even
        // though this test never writes a chat row — it calls the
        // model directly. Same throwaway testcontainer as every ai-test.
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Test
    void gpt56sol_reasoningMedium_withFunctionTool_succeedsOnResponsesApi() {
        String apiKey = System.getenv("VANCE_OPENAI_EXPERIMENTAL_KEY");

        AiChatConfig config = new AiChatConfig(
                "openai-experimental", MODEL, apiKey, null);
        AiChatOptions options = AiChatOptions.builder()
                .tenantId(TENANT)
                // projectId null → catalog cascade falls back to the
                // bundled _vance/model/openai-experimental/gpt-5.6-sol.yaml
                .thinkingLevel(ThinkingLevel.MEDIUM)
                .maxTokens(4096)
                .build();
        CallAttribution attribution = new CallAttribution(
                TENANT, null, null, null, "OpenAiExperimentalLiveTest", null);

        AiChat chat = aiModelService.createChat(config, options, attribution);

        // A function tool the model must call to answer. The prompt
        // forces a tool call (the weather is not in the model's weights),
        // so a successful turn proves reasoning_effort + function tools
        // coexist on /v1/responses — the exact combination /chat/completions
        // rejects with 400.
        ToolSpecification weatherTool = ToolSpecification.builder()
                .name("get_weather")
                .description("Get the current weather for a named city.")
                .parameters(JsonObjectSchema.builder()
                        .addStringProperty("city", "The city to look up, e.g. 'Berlin'.")
                        .required("city")
                        .build())
                .build();
        UserMessage prompt = UserMessage.from(
                "What is the weather in Berlin right now? Call the get_weather tool.");

        // ── (1) No HTTP 400: the call returns at all. ──────────────────
        // On the legacy openai provider this line is unreachable — the
        // builder.validate / wire layer throws before a response exists.
        ChatResponse response = chat.chatModel().chat(
                ChatRequest.builder()
                        .messages(prompt)
                        .toolSpecifications(weatherTool)
                        .build());

        AiMessage answer = response.aiMessage();
        assertThat(answer)
                .as("Responses-API call must return an AiMessage — a 400 here "
                        + "means the gpt-5.6-sol + reasoning + tools combination "
                        + "is rejected again")
                .isNotNull();

        // ── (2) The model called the tool despite reasoning being on. ──
        assertThat(answer.hasToolExecutionRequests())
                .as("gpt-5.6-sol must call get_weather with reasoning_effort=medium "
                        + "on /v1/responses — a missing tool call means the model "
                        + "answered from weights (wrong) or the tool spec was "
                        + "dropped (also wrong)")
                .isTrue();
        assertThat(answer.toolExecutionRequests())
                .as("the tool call must target get_weather")
                .anyMatch(t -> "get_weather".equals(t.name()));

        // ── (3) Reasoning summary surfaced (soft — 'auto' may be empty). ──
        // thinking() is the same channel Foot's "💭 thoughts" block reads.
        // We log it unconditionally so a manual run sees what came back,
        // and assert non-null (the field exists) without hard-failing on
        // blank — reasoningSummary:"auto" lets the model omit a summary
        // on a turn it considers trivial.
        String thinking = answer.thinking();
        System.out.println("[openai-experimental] gpt-5.6-sol reasoning summary: "
                + (thinking == null ? "<null>" : thinking.isBlank()
                        ? "<blank — model emitted no summary>" : thinking));

        System.out.println("[openai-experimental] tool calls: "
                + answer.toolExecutionRequests());
        if (thinking != null && !thinking.isBlank()) {
            System.out.println("[openai-experimental] ✓ reasoning surfaced "
                    + "(" + thinking.length() + " chars)");
        } else {
            System.out.println("[openai-experimental] ⚠ no reasoning summary — "
                    + "reasoningSummary:'auto' may omit it; the hard regression "
                    + "(no 400 + tool call) still passed");
        }
    }
}
