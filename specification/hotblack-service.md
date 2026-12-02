# Vancetope — Hotblack Audio Service (TTS, STT, Music)

> Vancetope's only path for **generated and consumed audio documents**: speech synthesis (TTS), transcription (STT) and music/sound generation. Persona: Hotblack Desiato, rock star of *Disaster Area*, the loudest band in the galaxy (*The Restaurant at the End of the Universe*) — music, stage, sound. Implemented as a **service + tool set**, not as a worker engine — just like [Fenchurch](fenchurch-service.md) for images: synchronous, a single provider call per operation, no `ThinkProcess` lifecycle of its own.
>
> Five tools are in the default tool inventory of every engine: `audio_speak` (text → speech document), `audio_transcribe` (audio document → text), `audio_analyze` (audio document + question → description), `audio_music` (prompt → music/sound clip) and `audio_voices` (voice list, read-only). Generated files are written via the normal `DocumentService` path and are thus available to all document editors / markdown renderers / players without special treatment.
>
> See also: [fenchurch-service](fenchurch-service.md) | [light-llm-service](light-llm-service.md) | [llm-resource-management](llm-resource-management.md) | [voice-mode](voice-mode.md) | [user-progress-channel](user-progress-channel.md) | design history: `planning/archive/hotblack-audio.md`

---

## 1. Purpose & delineation

**Problem.** Vancetope needs a cleanly delimited place that answers four questions: "speak this", "what is said in this recording", "what kind of piece is this" and "make me music for it".

- Chat user: "Read the summary to me", "Transcribe this meeting", "A jingle for the intro clip".
- Workflows (Marvin plans): voice-over per slide, transcript per interview, music bed per video.
- `video_transcript` uses the same ASR engine for its fallback.

All three operations are **single shot** without multi-turn reasoning, without a tool-use loop. A worker engine with a `ThinkProcessDocument` lifecycle would be overkill — the pattern is the same as [Fenchurch](fenchurch-service.md), [Discovery](how-do-i.md), Fook: a Spring `@Service` that calls an external API with setting-cascade context.

**What it is not:**

- **Not a worker engine.** No `HotblackEngine`, no spawn path, no session browser node. Tool calls appear in the normal tool call history of the caller process.
- **Not a real-time voice assistant.** No audio streaming loop, no WebRTC, no speech-to-speech.
- **No live TTS in chat.** The chat speaker stays browser TTS (`MarkdownToSpeech` / `speechWeb.ts`, see [voice-mode](voice-mode.md)). Hotblack produces **audio documents**. (Server TTS for the foot client is a v2 chapter of voice-mode.)
- **No editing in the Hotblack service.** No cutting, mixing, mastering, no stem splitting — `audio_music` delivers a finished clip. Editing exists as a **local** counterpart layer outside Hotblack: `AudioManipulationService` + `audio_trim`/`audio_mix`/`audio_concat`/`audio_convert`/`audio_info` (ffmpeg, deterministic, without provider/quota/ledger — analogous to `ImageManipulationService` and the `image_*` tools; report `planning/archive/audio-edit-tools.md`). Hotblack and the edit family share only the `audio_*` tool name family and the document IO. The edit tools require the capability `audio-tools`: `FfmpegAudioEditor` offers it if `ffmpeg -version` and `ffprobe -version` run on the pod; otherwise the tools are missing from the inventory and the manual `audio-editing` (a manual of its own, `requires-capabilities: audio-tools`) is not readable. Local transcription (provider `local`, ASR path of `video_transcript`) checks for whisper or yt-dlp once on first use and reports "not available on this server" without them — the cloud image carries neither.
- **No replacement for `video_transcript`.** The tool stays; its ASR fallback calls the same Whisper engine (§4.3).
- **No inline audio understanding in the chat dispatch** — the agent-driven `audio_analyze` exists (own analysis model alias); audio attachments directly to a multimodal chat model (`ModelCapability.AUDIO_INPUT`) stay the open P8 remainder (§11).

---

## 2. Architecture

```
┌─ Engine (Arthur / Eddie / Ford / Marvin worker / …) ────────────────┐
│  Tool call audio_speak / audio_transcribe / audio_analyze /          │
│             audio_music / audio_voices                              │
└──────────────────────────────┬──────────────────────────────────────┘
                               ▼
┌─ HotblackService (per pod) ─────────────────────────────────────────┐
│  1. validate + ensure ai.hotblack[.modality].enabled                │
│  2. resolve alias → (provider, instance, model) → catalog gate      │
│     (kind: tts | stt | music | au)                                  │
│  3. language: request > chat.language (TTS/Music/Au), auto (STT)    │
│  4. voice/format gates, text length gate                            │
│  5. title + slug via LightLlm recipe `audio-title` (optional)       │
│  6. AudioCallTracker.reserve(...) — quota slot before the call      │
│  7. ProgressEmitter.emitStatus(WAITING) + heartbeat ticker          │
│  8. AiAudioService.<op>(config, …)                                  │
│     └─ DocumentAudioDestinationStream.commit via                    │
│        DocumentService.createOrReplaceBinary                        │
│  9. AudioCallRecord(success|failure) + UsageMeasurement.audio       │
│ 10. reload document, return typed result                            │
└─────────────────────────────────────────────────────────────────────┘
                               │
              ┌────────────────┼───────────────────────┐
              ▼                ▼                       ▼
   OpenRouterAudioProvider   LocalWhisperProvider   (further providers
   /audio/speech             faster-whisper via      later, e.g.
   /audio/transcriptions     Python wrapper          ElevenLabsMusic)
   chat-shaped music
```

Building blocks (naming analogy to Fenchurch):

- `HotblackService` (`de.mhus.vance.brain.hotblack`) — one entry point per modality: `speak`, `transcribe`, `analyze`, `compose`.
- `AiAudioService` + `AiAudioModelProvider` (`de.mhus.vance.brain.ai.audio`) — provider dispatch layer parallel to `ai/image/`.
- `AudioDestinationStream` (`vance-shared/document/`) + `DocumentAudioDestinationStream` — write target; commit on `close()` via `DocumentService.createOrReplaceBinary` (inherits document versioning, tags `["audio","ai-generated","hotblack"]`).
- `AudioSource` — read source for STT: bytes + wire format from a document (attachment pipeline) or directly (internal callers).
- `AudioCallTracker` + `audio_call_records` (`vance-shared/hotblack/`) — quota + audit, with `AudioCallProjectDataHandler`/`AudioCallUserDataHandler` for project/user maintenance.
- Recipe `audio-title` (`internal: true`, LightLlm) — title + slug for the generated documents.

---

## 3. Tool API

All five tools are in the default tool inventory and need not be whitelisted in the recipe.

### 3.1 `audio_speak` (TTS)

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `text` | string | ✓ | Text to be spoken. Markdown is stripped before the call via `MarkdownToSpeech` (otherwise TTS reads "# Headline" aloud). |
| `language` | string | ✗ | ISO 639-1. Default: the `chat.language` setting (the language in which the assistant answers). |
| `voice` | string | ✗ | Voice ID from `audio_voices`; default from `ai.hotblack.default-voice`, otherwise the model default. |
| `path` | string | ✗ | Document path; default `audio/<uuid8>-<slug>.<ext>` (`ext` = `mp3`/`wav` depending on format). An existing file is overwritten (versioning archives). |
| `title` | string | ✗ | Override of the auto title (recipe `audio-title`). |
| `format` | enum | ✗ | `mp3` / `wav`. An explicit specification is checked against the `supportedFormats` of the model (`pcm` ≙ `wav` — the provider wraps pcm in a WAV container); without it `ai.hotblack.default-format` counts as a **preference** and falls back to `wav` if the model does not serve `mp3`. |
| `speed` | number | ✗ | Only for models with speed support (catalog flag `supportsSpeed`). |

**Response:** `{path, mimeType, sizeBytes, modelUsed, language, voice, durationMs, costUsd, title}`.

### 3.2 `audio_transcribe` (STT)

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `documentId` | string | ✓ | Audio document in the project of the caller. Resolution via the attachment pipeline (scope check, MIME allowlist, size caps). |
| `language` | string | ✗ | ISO 639-1. Default: **auto-detect** (the user speaks what they speak). |
| `path` | string | ✗ | Optional document path — the transcript is additionally stored as a text document (`text/markdown`). Without `path` only the tool result. |

**Response:** `{text, language, durationSeconds?, modelUsed, costUsd, transcriptPath?, durationMs}`.

### 3.3 `audio_analyze` (audio understanding)

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `documentId` | string | ✓ | Audio document in the project of the caller. Resolution via the attachment pipeline as with `audio_transcribe`. |
| `prompt` | string | ✓ | What is to be found out ("Describe genre, instruments, tempo, mood and structure", "Does the clip fit as a calm intro?"). The service wraps the question in the analysis role: *describe, do not transcribe*. |
| `language` | string | ✗ | ISO 639-1 for the **answer**; default `chat.language` (the analysis is user-facing text). |
| `path` | string | ✗ | Optional document path — the analysis is additionally stored as `text/markdown`. |

**Response:** `{analysis, language, modelUsed, costUsd?, analysisPath?, durationMs}`.

Delineation from `audio_transcribe`: transcribe maps spoken words to text, analyze describes the audio itself (genre, instruments, tempo, mood, structure, quality) — an analysis of a piece of music contains no lyrics. Typical pairing: `audio_music` produces, `audio_analyze` checks ("is that really calm piano?").

### 3.4 `audio_music` (music/SFX)

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `prompt` | string | ✓ | Style/content ("gentle piano melody, 8 seconds, calm, instrumental"). |
| `language` | string | ✗ | Lyrics language for vocal music; default `chat.language`, `none` = instrumental. |
| `durationSeconds` | int | ✗ | Target length (hint to the model); catalog gate `maxDurationSeconds`. |
| `path` / `title` / `format` | | ✗ | as `audio_speak`. |

**Response** as `audio_speak` (without `language`/`voice`).

### 3.5 `audio_voices` (voice list, read-only)

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `alias` | string | ✗ | Default `default:tts`. |
| `language` | string | ✗ | Filter on `locale` prefix (`de` → `de-DE-*`). |

**Response:** `{model, voices: [{id, locale?, gender?, description?}]}` — the source is `TtsModelInfo.supportedVoices` from the catalog. Models without a catalog list answer `{voices: [], hint: …}` instead of guessing.

### 3.6 Error response (typed map, no throw)

```json
{ "error": "disabled|quota_exceeded|invalid_choice|audio_too_long|unsupported_format|unsupported_language|text_too_long|timeout|content_policy|provider_error|cancelled",
  "message": "User-readable explanation",
  "retryable": true }
```

`retryable` is fixed per `error` value (§9).

---

## 4. Provider abstraction

### 4.1 `AiAudioModelProvider`

```java
public interface AiAudioModelProvider {
    ProviderType getType();
    default Optional<String> getInstanceName() { return Optional.empty(); }

    default void synthesize(AiAudioConfig config, TtsRequest request,
                            AudioDestinationStream destination);   // TTS
    default SttResult transcribe(AiAudioConfig config, AudioSource source,
                                 @Nullable String language);       // STT
    default void generateMusic(AiAudioConfig config, String prompt,
                               int durationSeconds,
                               AudioDestinationStream destination); // music

    default AnalysisResult analyze(AiAudioConfig config, AudioSource source,
                                   String prompt);                   // analysis
}
```

One interface, four operations — a provider implements only those its backend can do; the others keep their default and throw `AiAudioException.unsupportedOperation(...)` (→ `invalid_choice`). Dispatch in `AiAudioService` **instance-first, protocol-second** (like `AiImageService`): a provider with a `getInstanceName()` claim wins against the protocol dispatch.

### 4.2 `OpenRouterAudioProvider` (bundled instance `openrouter`)

Four wire forms, all verified live (TTS/STT/music 2026-10-05, analysis 2026-10-12):

- **TTS:** `POST /api/v1/audio/speech` — `{model, input, voice, response_format, speed?}` → raw audio byte stream. **Some models serve only `pcm`** (Gemini TTS rejects everything else with 400, the message names `response_format`) — the provider retries exactly this case once as `pcm` and wraps the bytes in a WAV container (`PcmWav`, rate/channels from `Content-Type: audio/pcm;rate=24000;channels=1`).
- **STT:** `POST /api/v1/audio/transcriptions` — `{model, input_audio:{data: base64, format}, language?}` → `{text, usage:{seconds, cost}}`. The vendor costs (`usage.cost`) are returned and booked.
- **Music:** `POST /api/v1/chat/completions` with `modalities:["text","audio"]` and **`stream:true`** (non-streaming answers 400 "Audio output requires stream: true"). The audio bytes arrive as base64 chunks in `choices[].delta.audio.data`, `usage.cost` in the final chunk. **The requested format value is no contract:** Lyria answers `format:"wav"` with MP3 bytes — the committed MIME type is therefore **always sniffed** (`AudioMimeTypeSniffer`: ID3/frame sync → `audio/mpeg`, RIFF → `audio/wav`, fLaC/OggS/ftyp), never assumed.

- **Analysis:** `POST /api/v1/chat/completions` with a text block **first** and an `input_audio` block (base64 + format) after it, non-streaming. The block order is contract: GPT-Audio refuses the description if the audio comes before the question, Voxtral accepts both. `usage.cost` travels in the non-stream response. The provider enforces no input format (Voxtral silently accepted `format:"xyz"`) — the `supportedFormats` catalog gate is the only real format check.

Failures travel as `{error:{message, code}}`; the message is passed through verbatim so that the service classifier maps timeouts/policy rejections. Vendor-own costs (`usage.cost`) always win over catalog estimates (`effectiveCostUsd` pattern like Fenchurch).

### 4.3 `LocalWhisperProvider` (bundled instance `local`, offline)

`WhisperTranscriber` (faster-whisper via `python3`, setup: `readme/video-transcript-setup.md`) — relocated from `tools/video` to `ai/audio/local`. Model docs `local:faster-whisper-small|medium`, unpriced in the ledger. **One ASR engine, two consumers:** the Hotblack adapter and the ASR fallback of `video_transcript`. The tool continues to call the engine directly, because it formats segment timestamps and progress pings that the slim `SttResult` deliberately does not carry — as soon as `detail:"segments"` (v1.1) exists, it can switch to the provider dispatch.

---

## 5. Language & voices

**Language is first class**, with three defaults:

| Modality | Default | Rationale |
|---|---|---|
| `audio_speak` | `chat.language` cascade (`LanguageResolver`) | TTS speaks the language in which the assistant answers — without the LLM having to set the parameter |
| `audio_transcribe` | **auto-detect** | the user speaks what they speak |
| `audio_music` | `chat.language` for lyrics, `none` = instrumental | |
| `audio_analyze` | `chat.language` cascade | The analysis is user-facing text. **No** `supportedLanguages` gate: the input is arbitrary audio, the output language is a prompt instruction (the service composes it from the effective language). |

All defaults are overridable per call. The catalog field `supportedLanguages` gates before the call (`unsupported_language`, empty = any language); prefix matching makes `de` valid for `de-DE-*`.

**Voices** live in the catalog (`supportedVoices`: id, locale, gender, description) and are made visible to the LLM via `audio_voices`. An explicit `voice` parameter is checked against the list (`invalid_choice`, with a pointer to `audio_voices`); a voice without a `locale` matching the chosen language is rejected with `unsupported_language`. `ai.hotblack.default-voice` is the scope default. Persistent voice presets (`audio_voice_set/get`, Fenchurch-style counterpart) are v1.1.

---

## 6. Model catalog & aliases

Discriminator `kind`: `chat | image | tts | stt | music | au` — disjoint lookups (`lookupTts`/`lookupStt`/`lookupMusic`/`lookupAu`, `listAll*`); the chat picker stays clean, an audio model without a matching `kind` entry is rejected **before** the provider call with `invalid_choice` ("No TTS model entry … add it with kind: tts").

Info records:

- `TtsModelInfo`: `supportedVoices`, `supportedLanguages`, `supportedFormats`, `maxInputChars`, `supportsSpeed`, `costPerChar`/`costPerSecond`, `timeoutSeconds`.
- `SttModelInfo`: `supportedFormats`, `maxDurationSeconds`, `supportedLanguages`, `costPerSecond`/`costPerMinute`, `timeoutSeconds`.
- `MusicModelInfo`: `maxDurationSeconds`, `supportedLanguages`, `costPerSecond`/`costPerTrack`, `supportedFormats`.
- `AuModelInfo`: `supportedFormats` (the only real format check), `maxDurationSeconds` (own cost/payload limit, no provider contract), `costPerSecond`, `timeoutSeconds`. Deliberately **without** `supportedLanguages` — analysis input is arbitrary audio.

**Bundled model docs** (all verified live — TTS/STT/music 2026-10-05, analysis 2026-10-12):

| Doc | kind | Remark |
|---|---|---|
| `openrouter/google/gemini-3.8-flash-lite-tts` | tts | 30 voices (API list), only `pcm`, `costPerChar` |
| `openrouter/openai/gpt-transcribe` | stt | unpriced — vendor `usage.cost` is booked |
| `openrouter/google/lyria-3-clip-preview` | music | `maxDurationSeconds: 300`, `costPerTrack: 0.04` (estimate; vendor cost wins) |
| `openrouter/mistralai/voxtral-small-24b-2507` | au | ~1 audio token/s; `costPerSecond: 0.0001` |
| `openrouter/openai/gpt-audio` | au | ~10 audio tokens/s; `costPerSecond: 0.00032`; needs text-first/audio-last; `gpt-audio-mini` refuses analysis in general and is deliberately not bundled |
| `local/faster-whisper-small` / `-medium` | stt | offline, unpriced |

**Aliases** `ai.alias.default.tts` / `.stt` / `.music` / `.au` — fields in the `llm-setup.yaml` with the `choicesFrom` sources `ai-tts-models` / `ai-stt-models` / `ai-music-models` / `ai-au-models`.

**`kind: au` only for audio-native models.** The catalog keys docs as `(providerInstance, modelName)` — an au doc for a chat model (e.g. Gemini) would be silently overwritten by its chat doc and the alias would lose its model. Bundled docs are therefore only for models without a chat twin; Gemini as an analysis model stays reserved for the chat path (§11). **Without a set alias the `ai.default.*` chat fallback applies and the kind gate rejects cleanly** — a fresh tenant configures the three aliases once via the LLM setup form (the same known Fenchurch mechanism).

---

## 7. Quota & tracking

**`audio_call_records`** (append-only, `vance-shared/hotblack/`): `tenantId`, `accountId`, `projectId`, `processId`, `modality` (`tts|stt|music|au`), `modelUsed`, `alias`, `costUsd`, `inputUnits` (characters or seconds), `outcome`, `at`, `durationMs`. The indexes and the maintenance handlers (`audio-calls`) follow `image_call_records`.

**Quota gate per modality and per call:** `ai.hotblack.daily-tts-calls` / `monthly-tts-calls`, `daily-stt-calls` / `monthly-stt-calls`, `daily-music-calls` / `monthly-music-calls`, `daily-au-calls` / `monthly-au-calls` (tenant-wide counting, cascade overrides possible). The limits count **calls, not units** — the reserve pattern (pending row before the call, finalize in place, TOCTOU-safe as with Fenchurch) cannot know the amount of characters/seconds before the call. The units stand in `inputUnits` in the audit log and are the basis for a later unit-based limit. Orphaned `pending` rows (abort/crash between reserve and finalize) are finalized by an hourly sweep (`AudioCallTracker.sweepAbandonedReserves`, from 24 h) as `cancelled` — the attempt continues to count against the limit, but does not disappear as an open `pending` row; a later finalize of the same row overwrites the outcome.

**Usage ledger:** every call books a `UsageMeasurement.audio(...)` with `CALLER_HOTBLACK` (next to the quota row — one is a permit, the other a fact). Costs: vendor `usage.cost` (STT/music) > catalog estimate (`costPerChar` × characters, `costPerTrack`) > `null` (unpriced, counted not charged).

**Metrics:** `vance.hotblack.calls` (tags: `outcome`, `modality`, `model` = alias).

---

## 8. Settings (`ai.hotblack.*`, kebab-case)

| Key | Type | Default | Cascade |
|-----|-----|---------|---------|
| `ai.hotblack.enabled` | boolean | `true` | tenant → system |
| `ai.hotblack.tts.enabled` / `.stt.enabled` / `.music.enabled` / `.au.enabled` | boolean | `true` | tenant → system |
| `ai.hotblack.default-voice` | string | empty | process → project → user → tenant |
| `ai.hotblack.default-format` | string | `mp3` (preference, no gate — falls back to `wav` if the model does not serve `mp3`; see §3 `format`) | process → project → user → tenant |
| `ai.hotblack.timeout` | int (sec) | from model info | process → project → user → tenant |
| `ai.hotblack.heartbeat-interval-sec` | int | `30` | tenant |
| `ai.hotblack.daily-tts-calls` / `monthly-tts-calls` / `daily-stt-calls` / `monthly-stt-calls` / `daily-music-calls` / `monthly-music-calls` / `daily-au-calls` / `monthly-au-calls` | long | 0 (= unlimited) | process → user → project → tenant |
| `ai.hotblack.auto-title-from-prompt` | boolean | `true` | process → project → user → tenant |

No `language` setting — the language comes from `chat.language` (§5). Setting form: `_vance/setting_forms/hotblack.yaml` (availability, defaults, quotas, performance).

---

## 9. Failure modes

All errors are thrown as `HotblackException(Reason, message)` and mapped by the tools to the JSON error form (§3.6):

| `Reason` | `error` wire | `retryable` | Trigger |
|----------|--------------|-------------|----------|
| `DISABLED` | `disabled` | false | `ai.hotblack.enabled` or modality flag off |
| `QUOTA_EXCEEDED` | `quota_exceeded` | false | daily/monthly limit of the modality |
| `INVALID_CHOICE` | `invalid_choice` | false | model without a `kind` entry / without the operation, unknown voice, duration > `maxDurationSeconds`, contradictory audio source |
| `TEXT_TOO_LONG` | `text_too_long` | false | text > `maxInputChars` |
| `AUDIO_TOO_LONG` | `audio_too_long` | false | audio > upload/duration cap |
| `UNSUPPORTED_FORMAT` | `unsupported_format` | false | `format` neither `mp3` nor `wav`, or not served (output) / not accepted (STT input) by the model |
| `UNSUPPORTED_LANGUAGE` | `unsupported_language` | false | `language` not in `supportedLanguages` or voice without a matching `locale` |
| `TIMEOUT` | `timeout` | true | provider timeout (upstream caps ~60 s per request) |
| `CONTENT_POLICY` | `content_policy` | false | provider rejects the prompt (music, analysis) |
| `PROVIDER_ERROR` | `provider_error` | true | generic 5xx / SDK error |
| `CANCELLED` | `cancelled` | false | user/process abort |

Provider error classification as with Fenchurch: message heuristic on `timeout`/`safety`/`content`/`policy`/`cancel`; `retryable` fixed per wire value. A non-Hotblack `RuntimeException` is wrapped to `PROVIDER_ERROR`; `IllegalArgumentException` (caller validation) goes as `ToolException` to the tool layer.

---

## 10. Manual & prompt hooks

- Manual `_vance/manuals/audio-generation.md`: tool contracts (incl. the transcribe-vs-analyze delineation), language defaults, voice cheat sheet, costs (music per clip!), error mapping, anti-patterns (reading documents aloud instead of linking, music as an argument, one `audio_speak` per paragraph). Frontmatter `triggers:` DE+EN — the discovery catalog finds the manual via `how_do_i('Musik komponieren')` or `how_do_i('Audio beschreiben lassen')` without special wiring.
- **Prompt hooks** (English, hook convention: exact `manual_read('audio-generation')` syntax + trigger + negation):
  - `arthur-prompt.md` — block "Working with audio" next to "Generating images".
  - `eddie-prompt.md` — block "Working with audio" next to "Generating images".
  - `ford-prompt.md` — entry in the manual list next to `image-generation`.
- Worker prompts get, as with Fenchurch, no mandatory hook — the recipes decide themselves.

---

## 11. Audio understanding (tool path implemented, chat path prepared)

**Tool path (implemented):** `audio_analyze` — the agent sends an audio document to a `kind: au` model and asks the question via `prompt` (§3.3). Works with any chat model as the engine, has quota, ledger and heartbeat.

**Chat path (prepared, not implemented):** audio attachments directly to a multimodal chat model. The attachment path is prepared: `AttachmentResolver` materializes audio MIMEs (`audio/wav`, `audio/mpeg`, `audio/mp4`, `audio/ogg`, `audio/webm`, `audio/flac`, `audio/pcm` …), `AudioSource.formatForMime` maps them to wire formats. The chat content block dispatcher (`StandardAiChat.toContentBlock`) cleanly rejects audio attachments with "Unsupported attachment MIME" — the dispatch (`input_audio` to models with `ModelCapability.AUDIO_INPUT`) is the open P8 remainder and brings the capability flag along then. Until then there is deliberately **no** unread flag (dead code).

---

## 12. Status & design decisions

| Phase | Result | Status |
|-------|----------|--------|
| **P0** | Music spike: OpenRouter `google/lyria-3-*` via chat-shaped audio output suffices; no direct provider needed | done |
| **P1** | Provider abstraction: `AiAudioModelProvider`/`AiAudioService`/`AudioSource`/`AudioDestinationStream`, `ModelCatalog` `kind: tts/stt/music` | done |
| **P2** | `OpenRouterAudioProvider` (TTS/STT/Music), bundled model docs, alias picker `ai-tts/stt/music-models` | done |
| **P3** | `HotblackService`, `AudioCallTracker` + `audio_call_records`, recipe `audio-title`, tools `audio_speak`/`audio_transcribe`/`audio_voices` | done |
| **P4** | `LocalWhisperProvider` (WhisperTranscriber relocated to `ai/audio/local`) | done |
| **P5** | `audio_music` + Lyria path | done |
| **P6** | Setting form `hotblack.yaml`, manual `audio-generation.md`, prompt hooks Arthur/Eddie/Ford | done |
| **P7** | This spec, `agent/subsystems.md` entry, readme | done |
| **P7b** | Local audio edit family: `AudioManipulationService` + `FfmpegAudioEditor`, tools `audio_info`/`audio_trim`/`audio_mix`/`audio_concat`/`audio_convert` (report `planning/archive/audio-edit-tools.md`) | done |
| **P8a** | Audio understanding as a tool: `audio_analyze` + `kind: au` + `default:au` + provider op `analyze` (OpenRouter `input_audio` chat wire) | done (2026-10-12, plan `planning/archive/audio-analyze.md`) |
| **P8b** *(v1.1)* | Audio understanding in the chat dispatch (`ModelCapability.AUDIO_INPUT` + `input_audio` content block), `detail:"segments"` (STT timestamps/diarization), voice presets, unit-based quota, discovery extension (`output_modalities`, `supported_voices`) | open |

**Tests:** unit tests (sniffer, WAV wrap, `AudioSource`, `AudioCallTracker`, service helpers, catalog pins of the bundled audio model docs) green; `BundledSettingFormsTest` pins the alias fields of the `llm-setup.yaml`. The live test `qa/ai-test/OpenRouterAudioLiveTest` (`@Tag("manual")`, `VANCE_OPENROUTER_LIVE=1 scripts/qa.sh OpenRouterAudioLiveTest`) verifies the TTS→STT round trip with cost booking, the Lyria clip with sniffed MIME + `usage.cost`, the music generator critic round trip (`audio_music` produces the clip, `audio_analyze` describes it via Voxtral, `usage.cost` booked as modality `au`) and the two catalog gate negative paths — 4/4 green (2026-10-12). Edit family: `AudioManipulationServiceTest` (pipeline with a mocked editor: validation, limits, target guards, MIME sniffing) and `FfmpegAudioEditorTest` (golden tests against real ffmpeg with generated sine tones — trim/mix/concat/convert including duration assertions; skipped without ffmpeg on the `PATH`).

**Design decisions (settled):**

- **Tool, not engine** — the single-shot character does not justify a ThinkProcess lifecycle (like Fenchurch).
- **One family `audio_*`** — short, verb-led names with keywords (`speak`/`transcribe`/`music`/`voices`) for robust LLM tool selection.
- **Language defaults from `chat.language`** for generating audio, auto-detect for STT — the language of the user steers, not that of the prompt author.
- **Quota per call, not per unit** — the TOCTOU-safe reserve pattern counts rows; units lie in the audit log (§7).
- **Always sniff the MIME, be able to downshift the format** — provider answers are no format contract (Lyria delivers MP3 for `wav`; Gemini TTS delivers only `pcm`). The adapter retries a format 400 once as `pcm` and wraps to WAV.
- **One interface, four operations, default-fail** — providers can have partial capabilities; the catalog gate (§6) catches mis-assignments before the call.
- **Vendor `usage.cost` wins** over the catalog estimate — unpriced stays unpriced instead of guessed.
- **Shared ASR engine instead of shared dispatch** for `video_transcript` (§4.3) — feature preservation (timestamps/progress) before pseudo-uniformity; to be erased with `detail:"segments"`.
- **Audio allowlist now, capability flag later** (§11) — the living "provision" is the materialization, not an unread flag.
