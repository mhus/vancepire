package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.fenchurch.FenchurchService;
import de.mhus.vance.brain.fenchurch.GenerateImageRequest;
import de.mhus.vance.brain.fenchurch.GenerateImageResult;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Opt-in live test against the Gemini image-generation API (or whatever
 * provider {@code default:image} resolves to in the tenant's setting
 * cascade). Boots a fresh brain context + Mongo testcontainer, then
 * calls {@link FenchurchService#generate} directly and verifies that a
 * binary {@code DocumentDocument} lands in Mongo at the expected
 * {@code images/...} path.
 *
 * <h2>How to run</h2>
 *
 * <pre>
 * VANCE_FENCHURCH_LIVE=1 scripts/qa.sh -pl ai-test -am verify \
 *     -Dtest=FenchurchImageGenLiveTest
 * </pre>
 *
 * <p>Without the environment variable the test is skipped (JUnit's
 * {@link EnabledIfEnvironmentVariable}), so the standard QA sweep does
 * not burn provider tokens. Set the variable only when you actually
 * want to spend one image-generation call against the configured
 * vendor.
 *
 * <p>The {@code prompt} is intentionally small + uncontroversial
 * ("A simple drawing of a teapot on a table, watercolor"). The
 * {@code title} is supplied explicitly so the {@code image-title}
 * LightLlm recipe is not invoked — the test exercises the
 * image-generation path alone, not the title-generation path.
 *
 * <h2>Failure semantics</h2>
 *
 * <ul>
 *   <li>Provider rejects (403, model not accessible) → test fails with
 *       the provider's message captured in the
 *       {@link de.mhus.vance.brain.fenchurch.FenchurchException}. That
 *       is a signal to switch the alias to OpenAI.</li>
 *   <li>Provider returns bytes but the document never lands in Mongo →
 *       service / storage wiring bug; fail with a clear message
 *       pointing at the missing collection row.</li>
 *   <li>Provider returns empty / no-bytes → {@code PROVIDER_ERROR}
 *       surfaced via the exception.</li>
 * </ul>
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(
        named = "VANCE_FENCHURCH_LIVE",
        matches = "1",
        disabledReason = "Set VANCE_FENCHURCH_LIVE=1 to run live image-gen against the configured provider")
@Tag("llm")
class FenchurchImageGenLiveTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USER = "marvin.acme";

    @Autowired
    private FenchurchService fenchurchService;

    @Autowired
    private MongoTemplate mongo;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Test
    void generate_writes_png_document_with_metadata() {
        GenerateImageRequest request = GenerateImageRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                // Process-less call — no heartbeat, no quota cascade through
                // the process scope; simpler, exercises the same provider
                // path the tool call uses with processId.
                .processId(null)
                // Explicit title so the image-title LightLlm recipe is
                // skipped — focus on the image-generation provider path.
                .title("Smoke Test Teapot")
                .prompt("A simple drawing of a teapot on a table, watercolor, soft tones")
                .aspectRatio("1:1")
                // Leaving alias=null resolves to default:image which the
                // confidential/init-settings.yaml maps to the configured
                // Gemini nano-banana model.
                .build();

        GenerateImageResult result = fenchurchService.generate(request);

        assertThat(result.getPath())
                .as("path should start with images/ and end with .png")
                .startsWith("images/")
                .endsWith(".png");
        assertThat(result.getMimeType()).startsWith("image/");
        assertThat(result.getSizeBytes())
                .as("provider should return non-empty image bytes")
                .isGreaterThan(1000);
        assertThat(result.getModelUsed())
                .as("model used should be a <provider>:<modelName> pair")
                .contains(":");
        assertThat(result.getDurationMs()).isPositive();

        // Document is persisted in the project's collection — fetch it
        // back to confirm the storage round-trip worked end-to-end.
        Document doc = mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", result.getPath())))
                .first();
        assertThat(doc)
                .as("DocumentDocument should exist at " + result.getPath())
                .isNotNull();
        assertThat(doc.getString("mimeType")).startsWith("image/");
        assertThat(doc.getString("storageId"))
                .as("binary image must be stored out-of-band, not inline")
                .isNotBlank();
        assertThat(doc.getString("title")).isEqualTo("Smoke Test Teapot");

        // Headers carry the provider audit-trail metadata that the
        // service / provider writes through DocumentImageDestinationStream.
        @SuppressWarnings("unchecked")
        java.util.Map<String, String> headers = doc.get("headers", java.util.Map.class);
        assertThat(headers)
                .as("headers map should contain at least model + durationMs + aspectRatio")
                .containsKey("model")
                .containsKey("durationMs")
                .containsEntry("aspectRatio", "1:1");

        // Tags are set by DocumentImageDestinationStream's default list.
        @SuppressWarnings("unchecked")
        java.util.List<String> tags = doc.get("tags", java.util.List.class);
        assertThat(tags).contains("image", "ai-generated", "fenchurch");

        // Audit record: one row per call (success here).
        long records = mongo.getCollection("image_call_records")
                .countDocuments(Filters.eq("tenantId", TENANT));
        assertThat(records)
                .as("ImageCallTracker should have persisted one record")
                .isGreaterThanOrEqualTo(1);
    }
}
