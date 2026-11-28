# Vancetope — Hotblack Audio-Service (TTS, STT, Musik)

> Vancetope's einziger Pfad für **erzeugte und konsumierte Audio-Dokumente**: Sprachsynthese (TTS), Transkription (STT) und Musik-/Sound-Generierung. Persona: Hotblack Desiato, Rockstar von *Disaster Area*, der lautesten Band der Galaxie (*The Restaurant at the End of the Universe*) — Musik, Bühne, Sound. Implementiert als **Service + Tool-Set**, nicht als Worker-Engine — genau wie [Fenchurch](fenchurch-service.md) für Bilder: synchron, einzelner Provider-Call pro Vorgang, kein eigener `ThinkProcess`-Lifecycle.
>
> Fünf Tools sind im Default-Tool-Inventar jeder Engine: `audio_speak` (Text → Sprachdokument), `audio_transcribe` (Audio-Dokument → Text), `audio_analyze` (Audio-Dokument + Frage → Beschreibung), `audio_music` (Prompt → Musik-/Sound-Clip) und `audio_voices` (Stimmenliste, read-only). Erzeugte Dateien werden über den normalen `DocumentService`-Pfad geschrieben und stehen damit allen Document-Editoren / Markdown-Renderern / Playern ohne Sonderbehandlung zur Verfügung.
>
> Siehe auch: [fenchurch-service](fenchurch-service.md) | [light-llm-service](light-llm-service.md) | [llm-resource-management](llm-resource-management.md) | [voice-mode](voice-mode.md) | [user-progress-channel](user-progress-channel.md) | Design-Historie: `planning/archive/hotblack-audio.md`

---

## 1. Zweck & Abgrenzung

**Problem.** Vancetope braucht eine sauber abgegrenzte Stelle, die vier Fragen beantwortet: „sprich das hier", „was steht in dieser Aufnahme", „was ist das für ein Stück" und „mach mir Musik dafür".

- Chat-User: „Lies mir die Zusammenfassung vor", „Transkribiere dieses Meeting", „Ein Jingle für den Intro-Clip".
- Workflows (Marvin-Plans): Voice-Over pro Slide, Transkript pro Interview, Musikbett pro Video.
- `video_transcript` nutzt dieselbe ASR-Engine für seinen Fallback.

Alle drei Vorgänge sind **Single-Shot** ohne Multi-Turn-Reasoning, ohne Tool-Use-Loop. Eine Worker-Engine mit `ThinkProcessDocument`-Lifecycle wäre Overkill — das Pattern ist dasselbe wie [Fenchurch](fenchurch-service.md), [Discovery](how-do-i.md), Fook: ein Spring-`@Service`, der eine externe API mit Setting-Cascade-Kontext aufruft.

**Was es nicht ist:**

- **Kein Worker-Engine.** Kein `HotblackEngine`, kein Spawn-Pfad, kein Session-Browser-Knoten. Tool-Calls erscheinen im normalen Tool-Call-Verlauf des Caller-Prozesses.
- **Kein Realtime-Voice-Assistent.** Kein Audio-Streaming-Loop, kein WebRTC, kein Speech-to-Speech.
- **Kein Live-TTS im Chat.** Der Chat-Speaker bleibt Browser-TTS (`MarkdownToSpeech` / `speechWeb.ts`, siehe [voice-mode](voice-mode.md)). Hotblack erzeugt **Audio-Dokumente**. (Server-TTS für den Foot-Client ist ein v2-Kapitel von voice-mode.)
- **Kein Editing im Hotblack-Service.** Kein Schneiden, Mischen, Mastering, kein Stem-Splitting — `audio_music` liefert einen fertigen Clip. Die Bearbeitung existiert als **lokale** Gegenstück-Schicht außerhalb von Hotblack: `AudioManipulationService` + `audio_trim`/`audio_mix`/`audio_concat`/`audio_convert`/`audio_info` (ffmpeg, deterministisch, ohne Provider/Quota/Ledger — analog zu `ImageManipulationService` und den `image_*`-Tools; Bericht `planning/archive/audio-edit-tools.md`). Hotblack und die Edit-Familie teilen nur die `audio_*`-Tool-Namensfamilie und das Dokument-IO. Die Edit-Tools verlangen die Capability `audio-tools`: `FfmpegAudioEditor` bietet sie an, wenn `ffmpeg -version` und `ffprobe -version` auf dem Pod laufen; sonst fehlen die Tools im Inventar und das Manual `audio-editing` (eigenes Manual, `requires-capabilities: audio-tools`) ist nicht lesbar. Lokale Transkription (Provider `local`, ASR-Weg von `video_transcript`) prüft whisper bzw. yt-dlp einmal beim ersten Gebrauch und meldet ohne sie „not available on this server“ — das Cloud-Image trägt beide nicht.
- **Kein Ersatz für `video_transcript`.** Das Tool bleibt; sein ASR-Fallback ruft dieselbe Whisper-Engine auf (§4.3).
- **Kein Inline-Audio-Verständnis im Chat-Dispatch** — das agentengetriebene `audio_analyze` existiert (eigener Analyse-Modell-Alias); Audio-Attachments direkt an ein multimodales Chat-Modell (`ModelCapability.AUDIO_INPUT`) bleibt der offene P8-Rest (§11).

---

## 2. Architektur

```
┌─ Engine (Arthur / Eddie / Ford / Marvin-Worker / …) ────────────────┐
│  Tool-Call audio_speak / audio_transcribe / audio_analyze /          │
│             audio_music / audio_voices                              │
└──────────────────────────────┬──────────────────────────────────────┘
                               ▼
┌─ HotblackService (per Pod) ─────────────────────────────────────────┐
│  1. validate + ensure ai.hotblack[.modality].enabled                │
│  2. resolve alias → (provider, instance, model) → catalog gate      │
│     (kind: tts | stt | music | au)                                  │
│  3. language: request > chat.language (TTS/Music/Au), auto (STT)    │
│  4. voice/format-Gates, Text-Längen-Gate                            │
│  5. Title + Slug via LightLlm-Recipe `audio-title` (optional)       │
│  6. AudioCallTracker.reserve(...) — Quota-Slot vor dem Call         │
│  7. ProgressEmitter.emitStatus(WAITING) + Heartbeat-Ticker          │
│  8. AiAudioService.<op>(config, …)                                  │
│     └─ DocumentAudioDestinationStream.commit via                    │
│        DocumentService.createOrReplaceBinary                        │
│  9. AudioCallRecord(success|failure) + UsageMeasurement.audio       │
│ 10. reload Document, return typed result                           │
└─────────────────────────────────────────────────────────────────────┘
                               │
              ┌────────────────┼───────────────────────┐
              ▼                ▼                       ▼
   OpenRouterAudioProvider   LocalWhisperProvider   (weitere Provider
   /audio/speech             faster-whisper via      später, z.B.
   /audio/transcriptions     Python-Wrapper          ElevenLabsMusic)
   chat-shaped music
```

Bausteine (Namens-Analogie zu Fenchurch):

- `HotblackService` (`de.mhus.vance.brain.hotblack`) — ein Einstiegspunkt pro Modalität: `speak`, `transcribe`, `analyze`, `compose`.
- `AiAudioService` + `AiAudioModelProvider` (`de.mhus.vance.brain.ai.audio`) — Provider-Dispatch-Layer parallel zu `ai/image/`.
- `AudioDestinationStream` (`vance-shared/document/`) + `DocumentAudioDestinationStream` — Schreibziel; Commit beim `close()` über `DocumentService.createOrReplaceBinary` (erbt Document-Versioning, Tags `["audio","ai-generated","hotblack"]`).
- `AudioSource` — Lesequelle für STT: Bytes + Wire-Format aus einem Dokument (Attachment-Pipeline) oder direkt (interne Caller).
- `AudioCallTracker` + `audio_call_records` (`vance-shared/hotblack/`) — Quota + Audit, mit `AudioCallProjectDataHandler`/`AudioCallUserDataHandler` für Project-/User-Maintenance.
- Recipe `audio-title` (`internal: true`, LightLlm) — Titel + Slug für die erzeugten Dokumente.

---

## 3. Tool-API

Alle fünf Tools sind im Default-Tool-Inventar und müssen nicht im Recipe whitelisted werden.

### 3.1 `audio_speak` (TTS)

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `text` | string | ✓ | Zu sprechender Text. Markdown wird vor dem Call über `MarkdownToSpeech` gestrippt (sonst liest TTS „# Headline" vor). |
| `language` | string | ✗ | ISO-639-1. Default: das `chat.language`-Setting (die Sprache, in der der Assistent antwortet). |
| `voice` | string | ✗ | Voice-ID aus `audio_voices`; Default aus `ai.hotblack.default-voice`, sonst Modell-Default. |
| `path` | string | ✗ | Document-Pfad; Default `audio/<uuid8>-<slug>.<ext>` (`ext` = `mp3`/`wav` je Format). Existierende Datei wird überschrieben (Versioning archiviert). |
| `title` | string | ✗ | Override des auto-Titels (Recipe `audio-title`). |
| `format` | enum | ✗ | `mp3` / `wav`. Explizite Angabe wird gegen die `supportedFormats` des Modells geprüft (`pcm` ≙ `wav` — der Provider wrapped pcm in einen WAV-Container); ohne Angabe gilt `ai.hotblack.default-format` als **Präferenz** und weicht auf `wav` aus, wenn das Modell kein `mp3` serviert. |
| `speed` | number | ✗ | Nur bei Modellen mit Speed-Support (Katalog-Flag `supportsSpeed`). |

**Response:** `{path, mimeType, sizeBytes, modelUsed, language, voice, durationMs, costUsd, title}`.

### 3.2 `audio_transcribe` (STT)

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `documentId` | string | ✓ | Audio-Dokument im Projekt des Callers. Resolution über die Attachment-Pipeline (Scope-Check, MIME-Allowlist, Size-Caps). |
| `language` | string | ✗ | ISO-639-1. Default: **auto-detect** (der User spricht, was er spricht). |
| `path` | string | ✗ | Optionaler Document-Pfad — das Transkript wird zusätzlich als Text-Dokument (`text/markdown`) abgelegt. Ohne `path` nur Tool-Result. |

**Response:** `{text, language, durationSeconds?, modelUsed, costUsd, transcriptPath?, durationMs}`.

### 3.3 `audio_analyze` (Audio-Verständnis)

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `documentId` | string | ✓ | Audio-Dokument im Projekt des Callers. Resolution über die Attachment-Pipeline wie bei `audio_transcribe`. |
| `prompt` | string | ✓ | Was herausgefunden wird („Describe genre, instruments, tempo, mood and structure", „Passt der Clip als ruhiges Intro?"). Der Service wrappt die Frage in die Analyse-Rolle: *beschreiben, nicht transkribieren*. |
| `language` | string | ✗ | ISO-639-1 für die **Antwort**; Default `chat.language` (die Analyse ist user-facing Text). |
| `path` | string | ✗ | Optionaler Document-Pfad — die Analyse wird zusätzlich als `text/markdown` abgelegt. |

**Response:** `{analysis, language, modelUsed, costUsd?, analysisPath?, durationMs}`.

Abgrenzung zu `audio_transcribe`: transcribe mappt Gesprochenes auf Text, analyze beschreibt das Audio selbst (Genre, Instrumente, Tempo, Stimmung, Struktur, Qualität) — eine Musikstück-Analyse enthält keine Lyrics. Typische Paarung: `audio_music` erzeugt, `audio_analyze` prüft („ist das wirklich ruhiges Klavier?").

### 3.4 `audio_music` (Musik/SFX)

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `prompt` | string | ✓ | Stil/Inhalt („gentle piano melody, 8 seconds, calm, instrumental"). |
| `language` | string | ✗ | Lyrics-Sprache bei vokaler Musik; Default `chat.language`, `none` = instrumental. |
| `durationSeconds` | int | ✗ | Ziel-Länge (Hint an das Modell); Katalog-Gate `maxDurationSeconds`. |
| `path` / `title` / `format` | | ✗ | wie `audio_speak`. |

**Response** wie `audio_speak` (ohne `language`/`voice`).

### 3.5 `audio_voices` (Stimmenliste, read-only)

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `alias` | string | ✗ | Default `default:tts`. |
| `language` | string | ✗ | Filter auf `locale`-Prefix (`de` → `de-DE-*`). |

**Response:** `{model, voices: [{id, locale?, gender?, description?}]}` — Quelle ist `TtsModelInfo.supportedVoices` aus dem Katalog. Modelle ohne Katalog-Liste antworten `{voices: [], hint: …}` statt Ratespiel.

### 3.6 Fehler-Response (typisierte Map, kein Throw)

```json
{ "error": "disabled|quota_exceeded|invalid_choice|audio_too_long|unsupported_format|unsupported_language|text_too_long|timeout|content_policy|provider_error|cancelled",
  "message": "User-readable Erklärung",
  "retryable": true }
```

`retryable` ist fest pro `error`-Wert (§9).

---

## 4. Provider-Abstraktion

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
                               AudioDestinationStream destination); // Musik

    default AnalysisResult analyze(AiAudioConfig config, AudioSource source,
                                   String prompt);                   // Analyse
}
```

Ein Interface, vier Operationen — ein Provider implementiert nur die, die sein Backend kann; die übrigen behalten ihren Default und werfen `AiAudioException.unsupportedOperation(...)` (→ `invalid_choice`). Dispatch in `AiAudioService` **instance-first, protocol-second** (wie `AiImageService`): ein Provider mit `getInstanceName()`-Claim gewinnt gegen den Protokoll-Dispatch.

### 4.2 `OpenRouterAudioProvider` (Bundled-Instance `openrouter`)

Vier Wire-Formen, alle live verifiziert (TTS/STT/Musik 2026-10-05, Analyse 2026-10-12):

- **TTS:** `POST /api/v1/audio/speech` — `{model, input, voice, response_format, speed?}` → roher Audio-Byte-Stream. **Manche Modelle servieren nur `pcm`** (Gemini-TTS lehnt alles andere mit 400 ab, die Meldung nennt `response_format`) — der Provider retryt genau diesen Fall einmalig als `pcm` und wrapped die Bytes in einen WAV-Container (`PcmWav`, Rate/Kanäle aus dem `Content-Type: audio/pcm;rate=24000;channels=1`).
- **STT:** `POST /api/v1/audio/transcriptions` — `{model, input_audio:{data: base64, format}, language?}` → `{text, usage:{seconds, cost}}`. Die Vendor-Kosten (`usage.cost`) werden zurückgegeben und gebucht.
- **Musik:** `POST /api/v1/chat/completions` mit `modalities:["text","audio"]` und **`stream:true`** (non-streaming antwortet 400 „Audio output requires stream: true"). Die Audio-Bytes kommen als base64-Chunks in `choices[].delta.audio.data`, `usage.cost` im Schluss-Chunk. **Der angeforderte Format-Wert ist kein Vertrag:** Lyria antwortet auf `format:"wav"` mit MP3-Bytes — der committed Mime-Typ wird deshalb **immer gesniffed** (`AudioMimeTypeSniffer`: ID3/Frame-Sync → `audio/mpeg`, RIFF → `audio/wav`, fLaC/OggS/ftyp), nie angenommen.

- **Analyse:** `POST /api/v1/chat/completions` mit einem Text-Block **zuerst** und einem `input_audio`-Block (base64 + Format) danach, non-streaming. Die Block-Reihenfolge ist Vertrag: GPT-Audio verweigert die Beschreibung, wenn das Audio vor der Frage kommt, Voxtral akzeptiert beides. `usage.cost` reist in der Non-Stream-Response. Der Provider enforced kein Eingangsformat (Voxtral nahm `format:"xyz"` still an) — der `supportedFormats`-Katalog-Gate ist die einzige echte Format-Prüfung.

Failures reisen als `{error:{message, code}}`; die Meldung wird verbatim durchgereicht, damit der Service-Classifier Timeouts/Policy-Rejections mappt. Herstellereigene Kosten (`usage.cost`) gewinnen immer über Katalog-Schätzungen (`effectiveCostUsd`-Pattern wie Fenchurch).

### 4.3 `LocalWhisperProvider` (Bundled-Instance `local`, offline)

`WhisperTranscriber` (faster-whisper via `python3`, Setup: `readme/video-transcript-setup.md`) — umgelagert von `tools/video` nach `ai/audio/local`. Modell-Docs `local:faster-whisper-small|medium`, unpriced im Ledger. **Eine ASR-Engine, zwei Konsumenten:** der Hotblack-Adapter und der ASR-Fallback von `video_transcript`. Das Tool ruft die Engine weiter direkt auf, weil es Segment-Timestamps und Progress-Pings formattet, die das schlanke `SttResult` bewusst nicht trägt — sobald `detail:"segments"` (v1.1) existiert, kann es auf den Provider-Dispatch umsteigen.

---

## 5. Sprache & Stimmen

**Sprache ist First-Class**, mit drei Defaults:

| Modalität | Default | Begründung |
|---|---|---|
| `audio_speak` | `chat.language`-Cascade (`LanguageResolver`) | TTS spricht die Sprache, in der der Assistent antwortet — ohne dass das LLM den Parameter setzen muss |
| `audio_transcribe` | **auto-detect** | der User spricht, was er spricht |
| `audio_music` | `chat.language` für Lyrics, `none` = instrumental | |
| `audio_analyze` | `chat.language`-Cascade | Die Analyse ist user-facing Text. **Kein** `supportedLanguages`-Gate: Eingabe ist beliebiges Audio, die Ausgabesprache ist eine Prompt-Anweisung (der Service komponiert sie aus der effective language). |

Alle Defaults sind überschreibbar pro Call. Das Katalog-Feld `supportedLanguages` gated vor dem Call (`unsupported_language`, leer = jede Sprache); Prefix-Matching macht `de` zu `de-DE-*` gültig.

**Stimmen** leben im Katalog (`supportedVoices`: id, locale, gender, description) und werden dem LLM über `audio_voices` sichtbar gemacht. Ein expliziter `voice`-Parameter wird gegen die Liste geprüft (`invalid_choice`, mit Verweis auf `audio_voices`); eine Voice ohne passendes `locale` zur gewählten Sprache wird mit `unsupported_language` abgewiesen. `ai.hotblack.default-voice` ist der Scope-Default. Persistente Voice-Presets (`audio_voice_set/get`, Fenchurch-Style-Pendant) sind v1.1.

---

## 6. Modell-Katalog & Aliase

Discriminator `kind`: `chat | image | tts | stt | music | au` — disjunkte Lookups (`lookupTts`/`lookupStt`/`lookupMusic`/`lookupAu`, `listAll*`); der Chat-Picker bleibt sauber, ein Audio-Modell ohne passenden `kind`-Eintrag wird **vor** dem Provider-Call mit `invalid_choice` abgewiesen („No TTS model entry … add it with kind: tts").

Info-Records:

- `TtsModelInfo`: `supportedVoices`, `supportedLanguages`, `supportedFormats`, `maxInputChars`, `supportsSpeed`, `costPerChar`/`costPerSecond`, `timeoutSeconds`.
- `SttModelInfo`: `supportedFormats`, `maxDurationSeconds`, `supportedLanguages`, `costPerSecond`/`costPerMinute`, `timeoutSeconds`.
- `MusicModelInfo`: `maxDurationSeconds`, `supportedLanguages`, `costPerSecond`/`costPerTrack`, `supportedFormats`.
- `AuModelInfo`: `supportedFormats` (die einzige echte Format-Prüfung), `maxDurationSeconds` (eigene Cost-/Payload-Grenze, kein Provider-Vertrag), `costPerSecond`, `timeoutSeconds`. Bewusst **ohne** `supportedLanguages` — Analyse-Eingabe ist beliebiges Audio.

**Bundled Model-Docs** (alle live verifiziert — TTS/STT/Musik 2026-10-05, Analyse 2026-10-12):

| Doc | kind | Anmerkung |
|---|---|---|
| `openrouter/google/gemini-3.8-flash-lite-tts` | tts | 30 Voices (API-Liste), nur `pcm`, `costPerChar` |
| `openrouter/openai/gpt-transcribe` | stt | unpriced — Vendor-`usage.cost` wird gebucht |
| `openrouter/google/lyria-3-clip-preview` | music | `maxDurationSeconds: 300`, `costPerTrack: 0.04` (Schätzung; Vendor-Cost gewinnt) |
| `openrouter/mistralai/voxtral-small-24b-2507` | au | ~1 Audio-Token/s; `costPerSecond: 0.0001` |
| `openrouter/openai/gpt-audio` | au | ~10 Audio-Token/s; `costPerSecond: 0.00032`; braucht text-first/audio-last; `gpt-audio-mini` verweigert die Analyse generell und ist bewusst nicht gebundelt |
| `local/faster-whisper-small` / `-medium` | stt | offline, unpriced |

**Aliase** `ai.alias.default.tts` / `.stt` / `.music` / `.au` — Felder in der `llm-setup.yaml` mit den `choicesFrom`-Quellen `ai-tts-models` / `ai-stt-models` / `ai-music-models` / `ai-au-models`.

**`kind: au` nur für audio-native Modelle.** Der Katalog keyed Docs als `(providerInstance, modelName)` — ein au-Doc für ein Chat-Modell (z.B. Gemini) würde von dessen Chat-Doc still überschrieben und der Alias verlöre sein Modell. Bundled-Docs deshalb nur für Modelle ohne Chat-Zwilling; Gemini als Analyse-Modell bleibt dem Chat-Pfad (§11) vorbehalten. **Ohne gesetzten Alias greift der `ai.default.*`-Chat-Fallback und der Kind-Gate lehnt sauber ab** — ein frischer Tenant konfiguriert die drei Aliase einmalig über die LLM-Setup-Form (gleicher bekannter Fenchurch-Mechanismus).

---

## 7. Quota & Tracking

**`audio_call_records`** (append-only, `vance-shared/hotblack/`): `tenantId`, `accountId`, `projectId`, `processId`, `modality` (`tts|stt|music|au`), `modelUsed`, `alias`, `costUsd`, `inputUnits` (Zeichen bzw. Sekunden), `outcome`, `at`, `durationMs`. Die Indizes und die Maintenance-Handler (`audio-calls`) folgen `image_call_records`.

**Quota-Gate pro Modalität und pro Call:** `ai.hotblack.daily-tts-calls` / `monthly-tts-calls`, `daily-stt-calls` / `monthly-stt-calls`, `daily-music-calls` / `monthly-music-calls`, `daily-au-calls` / `monthly-au-calls` (tenant-weite Zählung, Cascade-Overrides möglich). Die Limits zählen **Aufrufe, nicht Einheiten** — das Reserve-Muster (pending-Row vor dem Call, Finalize in-place, TOCTOU-sicher wie bei Fenchurch) kann die Zeichen-/Sekundenmenge vor dem Call nicht wissen. Die Einheiten stehen in `inputUnits` im Audit-Log und sind die Grundlage für eine spätere units-basierte Grenze. Verwaiste `pending`-Rows (Abbruch/Crash zwischen Reserve und Finalize) finalisiert ein stündlicher Sweep (`AudioCallTracker.sweepAbandonedReserves`, ab 24 h) als `cancelled` — der Versuch zählt weiter gegen das Limit, verschwindet aber nicht als offene `pending`-Row; ein späteres Finalize derselben Zeile überschreibt das Outcome.

**Usage-Ledger:** jeder Call bucht eine `UsageMeasurement.audio(...)` mit `CALLER_HOTBLACK` (neben der Quota-Row — die eine ist ein Permit, die andere eine Tatsache). Kosten: Vendor-`usage.cost` (STT/Music) > Katalog-Schätzung (`costPerChar` × Zeichen, `costPerTrack`) > `null` (unpriced, gezählt nicht berechnet).

**Metrics:** `vance.hotblack.calls` (Tags: `outcome`, `modality`, `model` = Alias).

---

## 8. Settings (`ai.hotblack.*`, kebab-case)

| Key | Typ | Default | Cascade |
|-----|-----|---------|---------|
| `ai.hotblack.enabled` | boolean | `true` | Tenant → System |
| `ai.hotblack.tts.enabled` / `.stt.enabled` / `.music.enabled` / `.au.enabled` | boolean | `true` | Tenant → System |
| `ai.hotblack.default-voice` | string | leer | Process → Project → User → Tenant |
| `ai.hotblack.default-format` | string | `mp3` (Präferenz, kein Gate — weicht auf `wav` aus, wenn das Modell kein `mp3` serviert; siehe §3 `format`) | Process → Project → User → Tenant |
| `ai.hotblack.timeout` | int (sec) | aus Model-Info | Process → Project → User → Tenant |
| `ai.hotblack.heartbeat-interval-sec` | int | `30` | Tenant |
| `ai.hotblack.daily-tts-calls` / `monthly-tts-calls` / `daily-stt-calls` / `monthly-stt-calls` / `daily-music-calls` / `monthly-music-calls` / `daily-au-calls` / `monthly-au-calls` | long | 0 (= unlimited) | Process → User → Project → Tenant |
| `ai.hotblack.auto-title-from-prompt` | boolean | `true` | Process → Project → User → Tenant |

Kein `language`-Setting — die Sprache kommt aus `chat.language` (§5). Setting-Form: `_vance/setting_forms/hotblack.yaml` (Availability, Defaults, Quotas, Performance).

---

## 9. Failure-Modes

Alle Fehler werden als `HotblackException(Reason, message)` geworfen und von den Tools zur JSON-Error-Form (§3.6) gemappt:

| `Reason` | `error`-Wire | `retryable` | Auslöser |
|----------|--------------|-------------|----------|
| `DISABLED` | `disabled` | false | `ai.hotblack.enabled` oder Modality-Flag aus |
| `QUOTA_EXCEEDED` | `quota_exceeded` | false | Tages-/Monatslimit der Modalität |
| `INVALID_CHOICE` | `invalid_choice` | false | Modell ohne `kind`-Eintrag / ohne die Operation, unbekannte Voice, Dauer > `maxDurationSeconds`, widersprüchliche Audio-Quelle |
| `TEXT_TOO_LONG` | `text_too_long` | false | Text > `maxInputChars` |
| `AUDIO_TOO_LONG` | `audio_too_long` | false | Audio > Upload-/Dauer-Cap |
| `UNSUPPORTED_FORMAT` | `unsupported_format` | false | `format` weder `mp3` noch `wav`, oder vom Modell nicht serviert (Output) bzw. nicht akzeptiert (STT-Eingang) |
| `UNSUPPORTED_LANGUAGE` | `unsupported_language` | false | `language` nicht in `supportedLanguages` bzw. Voice ohne passendes `locale` |
| `TIMEOUT` | `timeout` | true | Provider-Timeout (Upstream capped ~60 s pro Request) |
| `CONTENT_POLICY` | `content_policy` | false | Provider lehnt Prompt ab (Musik, Analyse) |
| `PROVIDER_ERROR` | `provider_error` | true | generischer 5xx / SDK-Fehler |
| `CANCELLED` | `cancelled` | false | User-/Prozess-Abbruch |

Provider-Error-Klassifikation wie bei Fenchurch: Message-Heuristik auf `timeout`/`safety`/`content`/`policy`/`cancel`; `retryable` fest pro Wire-Wert. Non-Hotblack-`RuntimeException` wird zu `PROVIDER_ERROR` gewrappt; `IllegalArgumentException` (Caller-Validation) geht als `ToolException` an die Tool-Schicht.

---

## 10. Manual & Prompt-Hooks

- Manual `_vance/manuals/audio-generation.md`: Tool-Verträge (inkl. Transcribe-vs-Analyze-Abgrenzung), Sprach-Defaults, Voice-Cheatsheet, Kosten (Musik pro Clip!), Error-Mapping, Anti-Patterns (Dokumente vorlesen statt verlinken, Musik als Argument, pro Absatz ein `audio_speak`). Frontmatter `triggers:` DE+EN — der Discovery-Catalog findet das Manual via `how_do_i('Musik komponieren')` oder `how_do_i('Audio beschreiben lassen')` ohne Sonderverdrahtung.
- **Prompt-Hooks** (englisch, Hook-Konvention: exakter `manual_read('audio-generation')`-Syntax + Trigger + Negation):
  - `arthur-prompt.md` — Block „Working with audio" neben „Generating images".
  - `eddie-prompt.md` — Block „Working with audio" neben „Generating images".
  - `ford-prompt.md` — Eintrag in der Manual-Liste neben `image-generation`.
- Worker-Prompts bekommen wie bei Fenchurch keinen Pflicht-Hook — die Recipes entscheiden selbst.

---

## 11. Audio-Verständnis (Tool-Pfad umgesetzt, Chat-Pfad vorbereitet)

**Tool-Pfad (umgesetzt):** `audio_analyze` — der Agent schickt ein Audio-Dokument an ein `kind: au`-Modell und stellt die Frage per `prompt` (§3.3). Funktioniert mit jedem Chat-Modell als Engine, hat Quota, Ledger und Heartbeat.

**Chat-Pfad (vorbereitet, nicht umgesetzt):** Audio-Attachments direkt an ein multimodales Chat-Modell. Der Attachment-Pfad ist vorbereitet: `AttachmentResolver` materialisiert Audio-MIMEs (`audio/wav`, `audio/mpeg`, `audio/mp4`, `audio/ogg`, `audio/webm`, `audio/flac`, `audio/pcm` …), `AudioSource.formatForMime` mappt sie auf Wire-Formate. Der Chat-Content-Block-Dispatcher (`StandardAiChat.toContentBlock`) weist Audio-Attachments sauber mit „Unsupported attachment MIME" ab — der Dispatch (`input_audio` an Modelle mit `ModelCapability.AUDIO_INPUT`) ist der offene P8-Rest und bringt das Capability-Flag dann mit. Bis dahin existiert bewusst **kein** unread-Flag (toter Code).

---

## 12. Status & Designentscheidungen

| Phase | Ergebnis | Status |
|-------|----------|--------|
| **P0** | Musik-Spike: OpenRouter `google/lyria-3-*` über chat-shaped Audio-Output reicht; kein Direkt-Provider nötig | erledigt |
| **P1** | Provider-Abstraktion: `AiAudioModelProvider`/`AiAudioService`/`AudioSource`/`AudioDestinationStream`, `ModelCatalog` `kind: tts/stt/music` | erledigt |
| **P2** | `OpenRouterAudioProvider` (TTS/STT/Music), Bundled Model-Docs, Alias-Picker `ai-tts/stt/music-models` | erledigt |
| **P3** | `HotblackService`, `AudioCallTracker` + `audio_call_records`, Recipe `audio-title`, Tools `audio_speak`/`audio_transcribe`/`audio_voices` | erledigt |
| **P4** | `LocalWhisperProvider` (WhisperTranscriber umgelagert nach `ai/audio/local`) | erledigt |
| **P5** | `audio_music` + Lyria-Pfad | erledigt |
| **P6** | Setting-Form `hotblack.yaml`, Manual `audio-generation.md`, Prompt-Hooks Arthur/Eddie/Ford | erledigt |
| **P7** | Diese Spec, `agent/subsystems.md`-Eintrag, readme | erledigt |
| **P7b** | Audio-Edit-Familie lokal: `AudioManipulationService` + `FfmpegAudioEditor`, Tools `audio_info`/`audio_trim`/`audio_mix`/`audio_concat`/`audio_convert` (Bericht `planning/archive/audio-edit-tools.md`) | erledigt |
| **P8a** | Audio-Verständnis als Tool: `audio_analyze` + `kind: au` + `default:au` + Provider-Op `analyze` (OpenRouter `input_audio`-Chat-Wire) | erledigt (2026-10-12, Plan `planning/archive/audio-analyze.md`) |
| **P8b** *(v1.1)* | Audio-Verständnis im Chat-Dispatch (`ModelCapability.AUDIO_INPUT` + `input_audio`-Content-Block), `detail:"segments"` (STT-Timestamps/Diarization), Voice-Presets, units-basierte Quota, Discovery-Erweiterung (`output_modalities`, `supported_voices`) | offen |

**Tests:** Unit-Tests (Sniffer, WAV-Wrap, `AudioSource`, `AudioCallTracker`, Service-Helfer, Katalog-Pins der bundled Audio-Model-Docs) grün; `BundledSettingFormsTest` pinnt die Alias-Felder der `llm-setup.yaml`. Live-Test `qa/ai-test/OpenRouterAudioLiveTest` (`@Tag("manual")`, `VANCE_OPENROUTER_LIVE=1 scripts/qa.sh OpenRouterAudioLiveTest`) verifiziert TTS→STT-Roundtrip mit Kosten-Booking, Lyria-Clip mit gesniffedem Mime + `usage.cost`, den Musik-Generator-Kritiker-Roundtrip (`audio_music` erzeugt den Clip, `audio_analyze` beschreibt ihn via Voxtral, `usage.cost` als Modality `au` gebucht) und die zwei Katalog-Gate-Negativpfade — 4/4 grün (2026-10-12). Edit-Familie: `AudioManipulationServiceTest` (Pipeline mit gemocktem Editor: Validierung, Limits, Target-Guards, Mime-Sniffing) und `FfmpegAudioEditorTest` (Golden-Tests gegen echtes ffmpeg mit generierten Sine-Tönen — Trim/Mix/Concat/Convert samt Dauer-Assertions; übersprungen ohne ffmpeg auf der `PATH`).

**Designentscheidungen (geklärt):**

- **Tool, nicht Engine** — Single-Shot-Charakter rechtfertigt keinen ThinkProcess-Lifecycle (wie Fenchurch).
- **Eine Familie `audio_*`** — kurze, verb-geführt Namen mit Schlüsselwörtern (`speak`/`transcribe`/`music`/`voices`) für robuste LLM-Tool-Auswahl.
- **Sprach-Defaults aus `chat.language`** für erzeugendes Audio, auto-detect für STT — die Sprache des Users steuert, nicht die des Prompt-Autors.
- **Quota pro Call, nicht pro Einheit** — das TOCTOU-sichere Reserve-Muster zählt Rows; Einheiten liegen im Audit-Log (§7).
- **Mime immer sniffen, Format downshiften können** — Provider-Antworten sind kein Format-Vertrag (Lyria liefert MP3 für `wav`; Gemini-TTS liefert nur `pcm`). Der Adapter retryt Format-400 einmalig als `pcm` und wrapped nach WAV.
- **Ein Interface, vier Operationen, Default-fail** — Provider können Teilfähigkeiten; der Katalog-Gate (§6) fängt Fehlbelegungen vor dem Call ab.
- **Vendor-`usage.cost` gewinnt** über Katalog-Schätzung — unpriced bleibt unpriced statt geraten.
- **Geteilte ASR-Engine statt geteiltem Dispatch** für `video_transcript` (§4.3) — Feature-Erhalt (Timestamps/Progress) vor Pseudo-Einheitlichkeit; Aufradierung mit `detail:"segments"`.
- **Audio-Allowlist jetzt, Capability-Flag später** (§11) — das lebende „vorsehen" ist die Materialisierung, nicht ein unread-Flag.