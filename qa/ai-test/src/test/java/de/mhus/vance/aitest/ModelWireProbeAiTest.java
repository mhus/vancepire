package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.ai.AiChat;
import de.mhus.vance.brain.ai.AiChatConfig;
import de.mhus.vance.brain.ai.AiChatOptions;
import de.mhus.vance.brain.ai.AiModelResolver;
import de.mhus.vance.brain.ai.AiModelService;
import de.mhus.vance.brain.ai.ChatBehaviorBuilder;
import de.mhus.vance.shared.settings.SettingService;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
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
 * Opt-in wire-compatibility probe for a newly configured model. Boots a
 * brain context, resolves whatever the tenant's setting cascade says is
 * the default model, and fires a handful of one-sentence calls at it —
 * each with a different request-parameter set. No engine, no session, no
 * tool manifest: this is about what the provider accepts on the wire,
 * not about how well the model reasons.
 *
 * <p>Why this exists: a model that rejects one request field kills every
 * turn with an opaque HTTP 400 deep inside a streaming callback (the
 * 2026-08-10 {@code gpt-5.6-sol} incident — {@code max_tokens} not
 * supported, chain exhausted, process BLOCKED). One cheap probe run per
 * newly onboarded model surfaces that before it burns a real session.
 *
 * <h2>How to run</h2>
 *
 * <pre>
 * VANCE_MODEL_PROBE=1 \
 * VANCE_INIT_SETTINGS_FILE=$PWD/confidential/init-settings-openai-gpt56sol.yaml \
 *     scripts/qa.sh ModelWireProbeAiTest
 * </pre>
 *
 * <p>Point {@code VANCE_INIT_SETTINGS_FILE} at whichever
 * {@code confidential/init-settings-*.yaml} configures the model under
 * test as {@code ai.default.provider} / {@code ai.default.model}. Without
 * {@code VANCE_MODEL_PROBE=1} the class is skipped, so the standard LLM
 * sweep doesn't spend tokens on it.
 *
 * <h2>Reading a failure</h2>
 *
 * <p>Each parameter group is its own test method, so the surefire report
 * <i>is</i> the compatibility matrix: if
 * {@code samplingParameters_areAccepted} fails while
 * {@code maxOutputTokenCap_isAccepted} passes, the model rejects
 * temperature/top-p but takes the output cap. The provider's message is
 * in the assertion output — that is the fact to encode in the model's
 * catalog YAML, not something to work around at the call site.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(
        named = "VANCE_MODEL_PROBE",
        matches = "1",
        disabledReason = "Set VANCE_MODEL_PROBE=1 to probe the configured default model")
@Tag("llm")
class ModelWireProbeAiTest {

    private static final String TENANT = "acme";

    /** Short, cheap, and unambiguous — the answer is irrelevant, the acceptance isn't. */
    private static final String QUESTION = "Reply with the single word: pong";

    @Autowired
    private AiModelService aiModelService;

    @Autowired
    private AiModelResolver aiModelResolver;

    @Autowired
    private SettingService settingService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Test
    void plainCall_isAccepted() {
        assertAccepted("bare call", baseOptions());
    }

    @Test
    void maxOutputTokenCap_isAccepted() {
        // The cap is always present in production: AbstractChatProvider
        // fills it from the catalog when neither caller nor recipe set it.
        // 2048, not 64: reasoning models whose reasoning counts against
        // max_tokens (GLM-5.3-verda, 2026-09-12) burn a 64-token cap
        // entirely on thinking — finish=LENGTH, empty content, and the
        // probe would misreport a wire-incompatible cap when the wire
        // accepted it fine. The production cap comes from the catalog
        // and is sized generously; this probe only checks the field is
        // ACCEPTED, not how much visible answer survives a choke cap.
        assertAccepted("output-token cap", baseOptions().maxTokens(2048));
    }

    @Test
    void temperature_isAccepted() {
        // AiChatOptions defaults temperature to 0.7, so a model that
        // rejects it is broken for every engine turn — not just for the
        // recipes that set it explicitly.
        assertAccepted("temperature", baseOptions().temperature(0.2));
    }

    @Test
    void topP_isAccepted() {
        assertAccepted("top-p", baseOptions().topP(0.9));
    }

    @Test
    void penalties_areAccepted() {
        assertAccepted(
                "frequency + presence penalty",
                baseOptions().frequencyPenalty(0.1).presencePenalty(0.1));
    }

    @Test
    void seed_isAccepted() {
        assertAccepted("seed", baseOptions().seed(42L));
    }

    @Test
    void stopSequences_areAccepted() {
        assertAccepted("stop sequences", baseOptions().stopSequences(List.of("STOP-MARKER")));
    }

    @Test
    void streamingCall_isAccepted() {
        // The gpt-5.6-sol incident surfaced through the streaming path —
        // engines stream, so a sync-only probe would have missed it.
        // 2048 for the same reason as maxOutputTokenCap_isAccepted — a
        // 64-token choke cap is consumed by reasoning alone on models
        // whose thinking counts against max_tokens (GLM-5.3-verda).
        AiChat chat = chat(baseOptions().maxTokens(2048).build());
        AtomicInteger chunks = new AtomicInteger();
        assertThatCode(() -> {
                    String full = chat.askStream(QUESTION, token -> chunks.incrementAndGet());
                    assertThat(full).isNotBlank();
                })
                .as("streaming call against %s", chat.getName())
                .doesNotThrowAnyException();
        assertThat(chunks.get())
                .as("streaming should deliver at least one token chunk")
                .isPositive();
    }

    /**
     * Options every probe starts from. Sampling fields are explicitly
     * cleared — {@code temperature} carries a builder default, and a
     * probe that leaves it in place would blame every other parameter
     * for temperature's rejection. Each test adds back exactly the one
     * field it is about. Request logging is on so the provider's own
     * wording lands in {@code target/ai-test/brain.log}.
     */
    private AiChatOptions.AiChatOptionsBuilder baseOptions() {
        return AiChatOptions.builder().tenantId(TENANT).temperature(null).logRequests(true);
    }

    private void assertAccepted(String what, AiChatOptions.AiChatOptionsBuilder options) {
        AiChat chat = chat(options.build());
        assertThatCode(() -> assertThat(chat.ask(QUESTION)).isNotBlank())
                .as("%s against %s", what, chat.getName())
                .doesNotThrowAnyException();
    }

    /** Resolve the tenant default exactly the way an engine would. */
    private AiChat chat(AiChatOptions options) {
        AiChatConfig config = ChatBehaviorBuilder.resolveOne(
                /*spec — null means "tenant default"*/ null,
                TENANT, /*projectId*/
                null, /*processId*/
                null,
                settingService,
                aiModelResolver);
        return aiModelService.createChat(
                config, options, de.mhus.vance.shared.llmusage.CallAttribution.ofService(TENANT, null, "_qa"));
    }
}
