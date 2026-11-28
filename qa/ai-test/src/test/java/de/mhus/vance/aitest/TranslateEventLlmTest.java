package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * The scenario the synchronous-event work exists for, end to end and with
 * nothing stubbed: an outside HTTP caller posts an article's title and
 * teaser and gets a real LLM translation of both back in the same
 * response.
 *
 * <p>Every layer is the production one:
 *
 * <ol>
 *   <li>a plain {@code POST} with a bearer token, no JWT — the webhook
 *       surface a foreign system would use;</li>
 *   <li>an event document resolved through the project cascade, whose
 *       script action runs synchronously because that is the default;</li>
 *   <li>{@code vance.llm.call} inside that script, which is
 *       {@code ScriptLightLlmApi} → {@code LightLlmService} — the same
 *       service Discovery and Follow-Up use;</li>
 *   <li>a recipe document as the config profile, {@code internal: true},
 *       with a Pebble prompt fed from the POST payload;</li>
 *   <li>the model's answer travelling back out as {@code output.value}.</li>
 * </ol>
 *
 * <p>Tagged {@code llm}: this costs real tokens and needs
 * {@code confidential/init-settings.yaml}. The deterministic half of the
 * same mechanism is covered by
 * {@link MagratheaEventE2ETest#script_event_returns_its_result_synchronously}
 * in the free lane.
 *
 * <p>The two translation directions are not redundant. A single
 * German-output test would also pass if the recipe ignored
 * {@code targetLang} and always answered in German; asserting both
 * directions is what proves the payload actually reaches the prompt.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Tag("llm")
class TranslateEventLlmTest {

    private static final String TENANT = "acme";
    private static final String USERNAME = "wile.coyote";
    private static final String PASSWORD = "acme-rocket";
    /** Seeded by {@code BootstrapBrainService.ensureProject} at boot. */
    private static final String PROJECT_ID = "giant-slingshot";

    private static final String BASE_URL = AitestPorts.HTTP + "";
    private static final String EVENT_NAME = "translate-article";
    private static final String TOKEN = "translate-kit-secret";

    @Autowired
    private MongoTemplate mongo;

    @Autowired
    private ProjectLifecycleService projectLifecycleService;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private Path kitScratch;
    private BrainAuthClient auth;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        Path fixture =
                Path.of("..", "kits", "translate-event-kit").toAbsolutePath().normalize();
        assertThat(Files.isDirectory(fixture))
                .as("translate-event-kit fixture must exist at %s", fixture)
                .isTrue();

        Path scratchRoot = Path.of("target", "ai-test").toAbsolutePath().normalize();
        kitScratch = scratchRoot.resolve("translate-event-kit-source");
        copyTree(fixture, kitScratch);

        // The event endpoint is JWT-free; the kit install is not.
        auth = new BrainAuthClient(BASE_URL, TENANT, USERNAME, PASSWORD);
        auth.mint();

        projectLifecycleService.bring(TENANT, PROJECT_ID);

        Map<String, Object> installBody = new LinkedHashMap<>();
        installBody.put("projectId", PROJECT_ID);
        installBody.put("source", Map.of("url", kitScratch.toUri().toString()));
        installBody.put("mode", "INSTALL");
        installBody.put("prune", false);
        installBody.put("keepPasswords", false);
        Map<String, Object> installResult =
                postJsonAuthed(BASE_URL + "/brain/" + TENANT + "/admin/kits/" + PROJECT_ID + "/install", installBody);

        assertThat(installResult.get("kitName")).isEqualTo("translate-event-kit");
        List<Object> docsAdded = asList(installResult.get("documentsAdded"));
        assertThat(docsAdded)
                .as("all three layers of the chain must be installed")
                .anyMatch(p -> String.valueOf(p).endsWith("events/translate-article.yaml"))
                .anyMatch(p -> String.valueOf(p).endsWith("scripts/translate-article.js"))
                .anyMatch(p -> String.valueOf(p).endsWith("recipes/article-translate.yaml"));
    }

    // ──────────────────────────────────────────────────────────────────────

    @Test
    @Order(1)
    void outside_caller_gets_a_german_translation_in_the_same_response() throws Exception {
        Map<String, Object> out = translate(
                "Council approves transit plan", "The city council approved the plan on Tuesday evening.", "de");

        String summary = ((String) out.get("summary")).toLowerCase(Locale.ROOT);
        // "Tuesday" → "Dienstag" is about as forced as translation gets, so
        // this asserts a real translation happened rather than an echo or a
        // refusal — without pinning the model to one phrasing.
        assertThat(summary)
                .as("German teaser should render Tuesday — got: %s", out)
                .contains("dienstag");
        assertThat(summary)
                .as("the English source must not survive verbatim — got: %s", out)
                .doesNotContain("tuesday");
        // Both fields come back from a single call — that is the point of
        // the structured contract.
        assertThat((String) out.get("title")).isNotBlank();
        // And the answer names its own origin: a consumer archiving this
        // must be able to say later which model produced it, which the
        // recipe alone cannot answer once a fallback exists.
        assertThat((String) out.get("model"))
                .as("the answering model must travel with the answer — got: %s", out)
                .isNotBlank()
                .contains(":");
    }

    @Test
    @Order(2)
    void the_requested_target_language_actually_drives_the_prompt() throws Exception {
        Map<String, Object> out = translate(
                "Stadtrat beschliesst Verkehrsplan", "Der Stadtrat hat den Plan am Dienstagabend beschlossen.", "en");

        String summary = ((String) out.get("summary")).toLowerCase(Locale.ROOT);
        // The mirror image of the first case: if targetLang never reached
        // the Pebble template, a recipe hard-wired to German would still
        // pass test 1 and fail here.
        assertThat(summary)
                .as("English teaser should render Dienstag — got: %s", out)
                .contains("tuesday");
        assertThat(summary)
                .as("the German source must not survive verbatim — got: %s", out)
                .doesNotContain("dienstag");
    }

    @Test
    @Order(3)
    void a_wrong_bearer_token_is_rejected_before_any_model_call() throws Exception {
        HttpResponse<String> response = postEvent(Map.of("title", "anything", "targetLang", "de"), "not-the-token");

        assertThat(response.statusCode())
                .as("auth must fail closed — and cost nothing")
                .isEqualTo(401);
    }

    // ──────────────────── helpers ────────────────────

    /**
     * Fires the event over plain HTTP and returns the translated text.
     * Asserts the response shape on the way through, so the individual
     * tests can stay about the translation itself.
     */
    private Map<String, Object> translate(String title, String summary, String targetLang) throws Exception {
        HttpResponse<String> response =
                postEvent(Map.of("title", title, "summary", summary, "targetLang", targetLang), TOKEN);

        assertThat(response.statusCode())
                .as("event should answer 200 — body: %s", response.body())
                .isEqualTo(200);

        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = json.readValue(response.body(), Map.class);
        assertThat(parsed.get("workflowName")).isEqualTo("script:_vance/scripts/translate-article.js");
        assertThat(parsed.get("workflowRunId"))
                .as("a synchronous script run has no spawned id")
                .isNull();

        @SuppressWarnings("unchecked")
        Map<String, Object> output = (Map<String, Object>) parsed.get("output");
        assertThat(output)
                .as("the LLM answer must reach the caller — body: %s", response.body())
                .isNotNull()
                // An object return arrives as itself, not wrapped under
                // `value` the way a scalar would be.
                .containsKeys("title", "summary", "model");
        assertThat((String) output.get("title")).isNotBlank();
        return output;
    }

    private HttpResponse<String> postEvent(Map<String, Object> body, String bearer) throws Exception {
        String url = BASE_URL + "/brain/" + TENANT + "/event/" + PROJECT_ID + "/" + EVENT_NAME;
        return http.send(
                HttpRequest.newBuilder(URI.create(url))
                        // Generous: a model call behind an HTTP request is
                        // exactly what this test is about.
                        .timeout(Duration.ofSeconds(180))
                        .header("Authorization", "Bearer " + bearer)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> postJsonAuthed(String url, Map<String, Object> body) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(60))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + auth.token())
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .as("POST %s should return 200 — body: %s", url, response.body())
                .isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = json.readValue(response.body(), Map.class);
        return parsed;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object raw) {
        return raw instanceof List<?> list ? (List<Object>) list : List.of();
    }

    /** Copies the kit fixture into a scratch dir so the install has a file:// source. */
    private static void copyTree(Path source, Path target) throws IOException {
        if (Files.exists(target)) {
            try (Stream<Path> walk = Files.walk(target)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException e) {
                        throw new RuntimeException("failed to clear " + p, e);
                    }
                });
            }
        }
        Files.createDirectories(target);
        try (Stream<Path> walk = Files.walk(source)) {
            walk.forEach(src -> {
                Path rel = source.relativize(src);
                Path dst = target.resolve(rel);
                try {
                    if (Files.isDirectory(src)) {
                        Files.createDirectories(dst);
                    } else {
                        Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                    }
                } catch (IOException e) {
                    throw new RuntimeException("failed to copy translate-event-kit fixture entry " + src, e);
                }
            });
        }
    }
}
