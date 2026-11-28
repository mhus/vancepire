package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.api.zem.ZemDecisionDto;
import de.mhus.vance.api.zem.ZemQuestionDto;
import de.mhus.vance.api.zem.ZemQuestionType;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.zem.ZemDecideRequest;
import de.mhus.vance.brain.zem.ZemException;
import de.mhus.vance.brain.zem.ZemService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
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
 * Live acceptance test for Zem against a local decision model: Bespoke's
 * {@code nimble} through Ollama ({@code /v1/systemone}, no key, no vendor
 * bill). The minimal profile — 26 options, string criteria only — is what
 * the catalog entry declares, and the service must enforce it before the
 * call.
 *
 * <h2>Lane</h2>
 * {@code @Tag("manual")} — needs a local Ollama (≥ 0.35) with the model
 * pulled ({@code ollama pull nimble}); no credentials, no cost. Start it
 * explicitly:
 *
 * <pre>
 * VANCE_OLLAMA_LIVE=1 scripts/qa.sh ZemOllamaLiveTest
 * </pre>
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(
        named = "VANCE_OLLAMA_LIVE",
        matches = "1",
        disabledReason = "Set VANCE_OLLAMA_LIVE=1 to run decision tests against a local Ollama with 'nimble'")
@Tag("manual")
class ZemOllamaLiveTest {

    private static final String NIMBLE = "ollama:nimble";

    @Autowired
    private ZemService zemService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    private static ZemDecideRequest.ZemDecideRequestBuilder request() {
        return ZemDecideRequest.builder()
                .tenantId("acme")
                .projectId("instant-hole")
                .userId("marvin.acme")
                .model(NIMBLE);
    }

    @Test
    void local_model_decides_without_key_or_cost() {
        Map<String, Object> intents = new LinkedHashMap<>();
        intents.put("refund", "The customer asks for money back.");
        intents.put("damaged_item", "The delivered item is broken.");
        intents.put("other", "Anything else.");

        ZemDecisionDto decision = zemService.decide(
                request()
                        .question(ZemQuestionDto.builder()
                                .name("intent")
                                .type(ZemQuestionType.CHOICE)
                                .instructions("Which intent does `message` express?")
                                .criteria(intents)
                                .build())
                        .question(ZemQuestionDto.builder()
                                .name("angry")
                                .type(ZemQuestionType.NOUL)
                                .instructions("Is the customer in `message` angry?")
                                .criteria(Map.of("true", "Upset, annoyed or furious.", "false", "Calm."))
                                .build())
                        .build(),
                Map.of("message", "Im Karton lagen nur Scherben. Unverschämt!"));

        assertThat(decision.getModel()).isEqualTo("nimble");
        assertThat(decision.getAnswers().get(0).getChoice()).isEqualTo("damaged_item");
        assertThat(decision.getAnswers().get(1).getNoul()).isGreaterThan(0.5);
        assertThat(decision.getAnswers().get(1).getConfidence()).isNotNull();
        assertThat(decision.getCostUsd()).as("a local model reports no cost").isNull();
    }

    @Test
    void minimal_profile_limits_are_enforced_before_the_call() {
        Map<String, Object> options = new LinkedHashMap<>();
        IntStream.range(0, 27).forEach(i -> options.put("o" + i, "option " + i));

        assertThatThrownBy(() -> zemService.decide(
                        request()
                                .question(ZemQuestionDto.builder()
                                        .name("code")
                                        .type(ZemQuestionType.CHOICE)
                                        .instructions("Pick a code.")
                                        .criteria(options)
                                        .build())
                                .build(),
                        "x"))
                .isInstanceOfSatisfying(
                        ZemException.class, e -> assertThat(e.reason()).isEqualTo(ZemException.Reason.INVALID_QUESTION))
                .hasMessageContaining("takes 2–26");

        assertThatThrownBy(() -> zemService.decide(
                        request()
                                .question(ZemQuestionDto.builder()
                                        .name("level")
                                        .type(ZemQuestionType.SCORE)
                                        .instructions("Rate it.")
                                        .criteria(List.of(Map.of("label", "low"), Map.of("label", "high")))
                                        .build())
                                .build(),
                        "x"))
                .hasMessageContaining("structuredCriteria: false");
    }
}
