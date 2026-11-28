package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.hotblack.AnalyzeAudioRequest;
import de.mhus.vance.brain.hotblack.AnalyzeAudioResult;
import de.mhus.vance.brain.hotblack.GenerateMusicRequest;
import de.mhus.vance.brain.hotblack.GenerateMusicResult;
import de.mhus.vance.brain.hotblack.GenerateSpeechRequest;
import de.mhus.vance.brain.hotblack.GenerateSpeechResult;
import de.mhus.vance.brain.hotblack.HotblackException;
import de.mhus.vance.brain.hotblack.HotblackService;
import de.mhus.vance.brain.hotblack.TranscribeAudioRequest;
import de.mhus.vance.brain.hotblack.TranscribeAudioResult;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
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
 * Live acceptance test: the three Hotblack modalities through the
 * dedicated {@code OpenRouterAudioProvider} — OpenRouter's audio
 * endpoints ({@code /audio/speech}, {@code /audio/transcriptions},
 * chat-shaped audio output for music), exercised against the running
 * brain.
 *
 * <p>What this pins:
 * <ol>
 *   <li><b>TTS:</b> Gemini TTS serves pcm only — the adapter must
 *       fall back to {@code pcm} and wrap a playable WAV document with
 *       the {@code audio/wav} mime (a regression here shows up as a 400
 *       or an unplayable file).</li>
 *   <li><b>STT:</b> the transcript of that very document lands in the
 *       tool result with the vendor-reported {@code usage.cost} booked
 *       into the call record.</li>
 *   <li><b>Music:</b> Lyria answers the streaming chat-shaped wire
 *       with MP3 bytes despite {@code format:"wav"} — the committed
 *       mime must be sniffed ({@code audio/mpeg}) and the
 *       {@code usage.cost} must land in the {@code costUsd} header.</li>
 *   <li><b>Analysis:</b> the generated music clip is described by an
 *       audio-understanding model through the chat-shaped
 *       {@code input_audio} wire (generator-and-critic round trip) —
 *       free-text answer in the requested language, {@code usage.cost}
 *       booked as modality {@code au}.</li>
 *   <li><b>Catalog gate:</b> a chat model without a {@code kind: tts}
 *       entry is rejected as {@code invalid_choice} before any provider
 *       call.</li>
 * </ol>
 *
 * <h2>Lane</h2>
 * {@code @Tag("manual")} — spends real credits (~$0.06 total: one TTS
 * sentence, one short transcription, one 8-second music clip plus its
 * analysis) and
 * depends on a configured OpenRouter key. Runs in NO automatic lane;
 * start it explicitly:
 *
 * <pre>
 * VANCE_OPENROUTER_LIVE=1 scripts/qa.sh OpenRouterAudioLiveTest
 * scripts/qa.sh openrouter        # all @Tag("openrouter") live tests
 * </pre>
 *
 * <p>The key comes from {@code confidential/init-settings.yaml} via the
 * normal bootstrap ({@code ai.provider.openrouter.apiKey}); no
 * test-local credentials. The aliases are pinned to explicit
 * {@code openrouter:<model>} specs so the test does not follow whatever
 * {@code default:tts} points at.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(
        named = "VANCE_OPENROUTER_LIVE",
        matches = "1",
        disabledReason = "Set VANCE_OPENROUTER_LIVE=1 to run live audio tests against OpenRouter (spends real credits)")
@Tag("manual")
@Tag("openrouter")
class OpenRouterAudioLiveTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String USER = "marvin.acme";

    private static final String TTS_ALIAS = "openrouter:google/gemini-3.8-flash-lite-tts";
    private static final String STT_ALIAS = "openrouter:openai/gpt-transcribe";
    private static final String MUSIC_ALIAS = "openrouter:google/lyria-3-clip-preview";
    private static final String AU_ALIAS = "openrouter:mistralai/voxtral-small-24b-2507";

    @Autowired
    private HotblackService hotblackService;

    @Autowired
    private DocumentService documentService;

    @Autowired
    private MongoTemplate mongo;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Test
    void tts_stt_round_trip_books_real_costs() {
        // ── TTS: pcm-only model → wrapped WAV document ──
        GenerateSpeechResult speech = hotblackService.speak(GenerateSpeechRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .processId(null)
                .title("Audio Live Smoke Test")
                .text("Hallo Welt, dies ist ein Test der Sprachausgabe.")
                .language("de")
                .voice("Kore")
                .alias(TTS_ALIAS)
                .build());

        assertThat(speech.getPath()).startsWith("audio/");
        assertThat(speech.getMimeType())
                .as("pcm answer must be wrapped into a playable WAV")
                .isEqualTo("audio/wav");
        assertThat(speech.getSizeBytes()).isGreaterThan(1000);
        assertThat(speech.getModelUsed()).isEqualTo(TTS_ALIAS);
        assertThat(speech.getLanguage()).isEqualTo("de");
        assertThat(speech.getVoice()).isEqualTo("Kore");

        Document speechDoc = mongo.getCollection("documents")
                .find(Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("projectId", PROJECT),
                        Filters.eq("path", speech.getPath())))
                .first();
        assertThat(speechDoc)
                .as("speech document should exist at " + speech.getPath())
                .isNotNull();
        assertThat(speechDoc.getString("mimeType")).isEqualTo("audio/wav");

        // ── STT: transcribe the document we just produced ──
        DocumentDocument doc =
                documentService.findByPath(TENANT, PROJECT, speech.getPath()).orElseThrow();

        TranscribeAudioResult transcript = hotblackService.transcribe(TranscribeAudioRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .processId(null)
                .documentId(doc.getId())
                .language("de")
                .alias(STT_ALIAS)
                .build());

        assertThat(transcript.getText())
                .as("the TTS sentence must come back recognisable")
                .containsIgnoringCase("hallo welt");
        assertThat(transcript.getModelUsed()).isEqualTo(STT_ALIAS);
        assertThat(transcript.getCostUsd())
                .as("STT reports usage.cost — it must be booked, not guessed")
                .isNotNull();

        Document callRecord = mongo.getCollection("audio_call_records")
                .find(Filters.eq("tenantId", TENANT))
                .sort(new org.bson.Document("_id", -1))
                .first();
        assertThat(callRecord).isNotNull();
        assertThat(callRecord.getString("modality")).isEqualTo("stt");
        assertThat(callRecord.getString("outcome")).isEqualTo("success");
    }

    @Test
    void music_round_trip_sniffs_the_mime_and_analysis_describes_the_clip() {
        GenerateMusicResult music = hotblackService.compose(GenerateMusicRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .processId(null)
                .title("Audio Live Music Smoke Test")
                .prompt("A gentle piano melody, 8 seconds, calm, instrumental")
                .language("none")
                .durationSeconds(8)
                .alias(MUSIC_ALIAS)
                .build());

        assertThat(music.getPath()).startsWith("audio/");
        assertThat(music.getMimeType())
                .as("Lyria answers mp3 bytes even for format wav — sniff, never assume")
                .isEqualTo("audio/mpeg");
        assertThat(music.getSizeBytes()).isGreaterThan(10_000);
        assertThat(music.getCostUsd())
                .as("usage.cost rides the closing SSE chunk and must be booked")
                .isNotNull()
                .isGreaterThan(0);

        @SuppressWarnings("unchecked")
        java.util.Map<String, String> headers = mongo.getCollection("documents")
                .find(Filters.eq("path", music.getPath()))
                .first()
                .get("headers", java.util.Map.class);
        assertThat(headers).containsKey("costUsd");

        // ── Analysis: have the clip we just generated described ──
        // The generator-and-critic round trip — audio_music makes the clip,
        // audio_analyze answers a question about it. Same document, no
        // order dependency on other tests.
        DocumentDocument musicDoc =
                documentService.findByPath(TENANT, PROJECT, music.getPath()).orElseThrow();

        AnalyzeAudioResult analysis = hotblackService.analyze(AnalyzeAudioRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .processId(null)
                .documentId(musicDoc.getId())
                .prompt("What kind of audio is this? Describe genre, instruments, tempo and mood.")
                .language("en")
                .alias(AU_ALIAS)
                .build());

        assertThat(analysis.getAnalysis())
                .as("the model must describe the generated clip, not refuse it")
                .isNotBlank();
        assertThat(analysis.getModelUsed()).isEqualTo(AU_ALIAS);
        assertThat(analysis.getCostUsd())
                .as("analysis reports usage.cost — it must be booked, not guessed")
                .isNotNull()
                .isGreaterThan(0);

        Document auRecord = mongo.getCollection("audio_call_records")
                .find(Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("modality", "au")))
                .sort(new org.bson.Document("_id", -1))
                .first();
        assertThat(auRecord)
                .as("the analysis must be audited as its own modality")
                .isNotNull();
        assertThat(auRecord.getString("outcome")).isEqualTo("success");
    }

    @Test
    void chat_model_without_au_entry_is_rejected_before_the_provider_call() {
        AnalyzeAudioRequest request = AnalyzeAudioRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .processId(null)
                .audioData(new byte[] {1, 2, 3, 4})
                .audioFormat("mp3")
                .prompt("Describe this audio.")
                .alias("openrouter:anthropic/claude-sonnet-4.5")
                .build();

        assertThatThrownBy(() -> hotblackService.analyze(request))
                .isInstanceOf(HotblackException.class)
                .hasMessageContaining("No au model entry")
                .hasMessageContaining("claude-sonnet");
    }

    @Test
    void chat_model_without_tts_entry_is_rejected_before_the_provider_call() {
        // Negative path: a real OpenRouter chat model has no `kind: tts`
        // document, so the catalog gate rejects it with a typed
        // HotblackException (mapped to the structured tool error), not a
        // raw provider failure.
        GenerateSpeechRequest request = GenerateSpeechRequest.builder()
                .tenantId(TENANT)
                .projectId(PROJECT)
                .userId(USER)
                .processId(null)
                .title("Audio Negative Path")
                .text("Hallo")
                .alias("openrouter:anthropic/claude-sonnet-4.5")
                .build();

        assertThatThrownBy(() -> hotblackService.speak(request))
                .isInstanceOf(HotblackException.class)
                .hasMessageContaining("No TTS model entry")
                .hasMessageContaining("claude-sonnet");
    }
}
