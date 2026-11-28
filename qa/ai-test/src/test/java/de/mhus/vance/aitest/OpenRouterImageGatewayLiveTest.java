package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.fenchurch.FenchurchException;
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
 * Live acceptance test: image generation through the dedicated
 * {@code OpenRouterImageProvider} — OpenRouter's documented Image API
 * ({@code POST /api/v1/images}, native {@code aspect_ratio},
 * instance-routed dispatch), exercised against the running brain.
 *
 * <p>What this pins:
 * <ol>
 *   <li>The instance dispatch: the {@code openrouter} named instance
 *       (chat wire {@code openai} via the bundled sidecar) must pick
 *       the dedicated image adapter, not the stock
 *       {@code OpenAiImageProvider} — a dispatch regression shows up
 *       here as a 404 on the undocumented /images/generations alias
 *       or a wrong mime type.</li>
 *   <li>The native response round-trip: {@code data[0].b64_json} +
 *       {@code media_type} (image/jpeg for seedream) land as a
 *       binary document with the correct mime type.</li>
 *   <li>Real cost booking: {@code usage.cost} from the response
 *       flows into the committed document as the {@code costUsd}
 *       header, and the image-call record books the vendor number
 *       instead of a flat estimate.</li>
 * </ol>
 *
 * <h2>Lane</h2>
 * {@code @Tag("manual")} — spends real credits against OpenRouter
 * (~$0.02 per image, seedream-5-0-flash) and depends on a configured
 * OpenRouter key. It runs in NO automatic lane ({@code scripts/qa.sh} filters
 * {@code groups=it}, {@code scripts/qa.sh all} excludes {@code manual}), so a
 * normal QA LLM sweep without the OpenRouter credentials or gateway
 * cannot fail here. Start it explicitly:
 *
 * <pre>
 * VANCE_OPENROUTER_LIVE=1 scripts/qa.sh OpenRouterImageGatewayLiveTest
 * scripts/qa.sh openrouter        # all @Tag("openrouter") live tests
 * </pre>
 *
 * <p>Without the environment variable the test is skipped. The key
 * comes from {@code confidential/init-settings.yaml} via the normal
 * bootstrap ({@code ai.provider.openrouter.apiKey} +
 * {@code ai.provider.openrouter.baseUrl}); no test-local credentials.
 *
 * <h2>Model choice</h2>
 * The request pins the alias to {@code openrouter:bytedance-seed/seedream-5-0-flash}
 * explicitly (flat $0.018/image, curated bundled model doc) so the
 * test does not silently follow whatever {@code default:image} points
 * at — repointing that alias is an operator decision, not a test
 * concern. Seedream answers with JPEG bytes, which the mime-sniff
 * assertion needs.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(
        named = "VANCE_OPENROUTER_LIVE",
        matches = "1",
        disabledReason = "Set VANCE_OPENROUTER_LIVE=1 to run live image-gen against OpenRouter (spends real credits)")
@Tag("manual")
@Tag("openrouter")
class OpenRouterImageGatewayLiveTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USER = "marvin.acme";

    /** Flat-priced curated model — see the bundled openrouter model docs. */
    private static final String ALIAS = "openrouter:bytedance-seed/seedream-5-0-flash";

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
    void openrouter_gateway_generates_and_sniffs_jpeg() {
        GenerateImageRequest request = GenerateImageRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .processId(null)
                // Explicit title skips the image-title LightLlm recipe —
                // this test exercises the provider path alone.
                .title("OpenRouter Gateway Smoke Test")
                .prompt("A simple drawing of a teapot on a table, watercolor, soft tones")
                .aspectRatio("1:1")
                .alias(ALIAS)
                .build();

        GenerateImageResult result = fenchurchService.generate(request);

        assertThat(result.getModelUsed())
                .as("model used must be the pinned OpenRouter instance pair")
                .isEqualTo(ALIAS);
        assertThat(result.getPath()).startsWith("images/");
        assertThat(result.getSizeBytes()).isGreaterThan(1000);
        assertThat(result.getDurationMs()).isPositive();

        // The core assertion of this test: the dedicated provider must
        // produce the correct mime type — image/jpeg, either reported
        // via media_type or sniffed from the bytes. The historical PNG
        // assumption would falsify the document metadata.
        assertThat(result.getMimeType())
                .as("gateway JPEG bytes must be typed image/jpeg")
                .isEqualTo("image/jpeg");

        // Storage round-trip: the binary document exists with the
        // sniffed mime type and the provider audit headers.
        Document doc = mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", result.getPath())))
                .first();
        assertThat(doc)
                .as("DocumentDocument should exist at " + result.getPath())
                .isNotNull();
        assertThat(doc.getString("mimeType")).isEqualTo("image/jpeg");
        assertThat(doc.getString("storageId"))
                .as("binary image must be stored out-of-band, not inline")
                .isNotBlank();

        @SuppressWarnings("unchecked")
        java.util.Map<String, String> headers = doc.get("headers", java.util.Map.class);
        assertThat(headers)
                .containsEntry("model", ALIAS)
                .containsEntry("aspectRatio", "1:1")
                .containsKey("durationMs")
                // Real cost booking: usage.cost from the response flows
                // into the committed document via the costUsd header.
                .containsKey("costUsd");

        // One call-record per attempt (success here) — the record's
        // costUsd must equal the vendor-reported costUsd header
        // (effectiveCostUsd prefers the provider fact over the
        // flat catalog estimate).
        long records = mongo.getCollection("image_call_records").countDocuments(Filters.eq("tenantId", TENANT));
        assertThat(records).isGreaterThanOrEqualTo(1);

        // The record's cost must equal the vendor-reported cost from
        // the committed header (parsed from the live response, so this
        // also guards against a silent fallback to the flat estimate
        // or a zero).
        double expectedCost = Double.parseDouble(headers.get("costUsd"));
        Document callRecord = mongo.getCollection("image_call_records")
                .find(Filters.eq("tenantId", TENANT))
                .sort(new org.bson.Document("_id", -1))
                .first();
        assertThat(callRecord).isNotNull();
        assertThat(callRecord.getDouble("costUsd")).isEqualTo(expectedCost);
    }

    @Test
    void openrouter_gateway_surfaces_provider_failure_as_fenchurch_exception() {
        // Negative path on the same instance: a real OpenRouter chat
        // model has no `kind: image` model doc, so the catalog gate
        // rejects it before any provider call — typed
        // FenchurchException (the tool layer maps it to the
        // structured error response), not a raw runtime exception.
        GenerateImageRequest request = GenerateImageRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .processId(null)
                .title("OpenRouter Negative Path")
                .prompt("A simple drawing of a lighthouse, watercolor")
                .aspectRatio("1:1")
                .alias("openrouter:anthropic/claude-sonnet-4.5")
                .build();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> fenchurchService.generate(request))
                .isInstanceOf(FenchurchException.class)
                .hasMessageContaining("No image model entry")
                .hasMessageContaining("claude-sonnet");
    }

    @Test
    void openrouter_edit_restyles_the_generated_image() {
        // Image-to-image through the dedicated provider: generate the
        // reference image first (the document from the generate test),
        // then edit with it as input_references.
        GenerateImageRequest generate = GenerateImageRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .processId(null)
                .title("Edit Reference Source")
                .prompt("A simple drawing of a teapot on a table, watercolor, soft tones")
                .aspectRatio("1:1")
                .alias(ALIAS)
                .build();
        GenerateImageResult source = fenchurchService.generate(generate);

        // The document id of the source image — the same id the
        // attachment pipeline and the image_edit tool would use.
        Document sourceDoc = mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", source.getPath())))
                .first();
        assertThat(sourceDoc).isNotNull();

        GenerateImageRequest edit = GenerateImageRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .processId(null)
                .title("Edited Teapot")
                .prompt("repaint this teapot in a bold graphic novel style with heavy ink outlines")
                .aspectRatio("1:1")
                .referenceDocumentIds(
                        java.util.List.of(sourceDoc.getObjectId("_id").toHexString()))
                .alias(ALIAS)
                .build();

        GenerateImageResult result = fenchurchService.editImage(edit);

        assertThat(result.getModelUsed()).isEqualTo(ALIAS);
        assertThat(result.getMimeType()).isEqualTo("image/jpeg");
        assertThat(result.getSizeBytes()).isGreaterThan(1000);

        // Real cost booking on the edit — usage.cost includes the
        // input_image tokens of the reference.
        Document editedDoc = mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", result.getPath())))
                .first();
        assertThat(editedDoc).isNotNull();
        @SuppressWarnings("unchecked")
        java.util.Map<String, String> headers = editedDoc.get("headers", java.util.Map.class);
        assertThat(headers).containsKey("costUsd");
    }
}
