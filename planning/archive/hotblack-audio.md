# Hotblack — Audio-Service (TTS, STT, Musik) — Planung

> Status: **DRAFT / Planung** — noch nichts gebaut. Produkt-Wahrheit wird
> später `specification/public/hotblack-service.md`; dieses Dokument ist
> Design-Plan und Design-Historie (warum, verworfene Wege, Phasen).
>
> Codename nach Repo-Konvention: **Hotblack** — Hotblack Desiato ist der
> Rockstar von *Disaster Area*, der lautesten Band der Galaxie. Passend:
> ein Service für Sprachsynthese, Transkription und Musikerzeugung. Wie
> Fenchurch (Bilder) ist Hotblack **Service + Tool-Set, kein Worker-Engine**
> — der „Engine"-Name in `instructions/general/engines.md` ist wie bei
> Fenchurch eine Bezeichnung der Funktionsfamilie, kein ThinkProcess-Typ.

---

## 0. Auslöser

- User-Auftrag (Session 2026-10-05): „Audio Musik und audio TTS und STT support
  in LLMs — Hotblack Engine — soll umgesetzt werden, so wie Fenchurch für
  Images. Im OpenRouter-Support sollten wir hier auch Zugriff auf die Modelle
  haben."
- Steht in `instructions/_todo.md` (offener Punkt) und
  `instructions/general/engines.md` („Audio STT und TTS und Audio (z.B.
  Music): Hotblack Engine").

---

## 1. Kurzbewertung

**Der Ansatz „wie Fenchurch" ist richtig — fast 1:1 übertragbar.** Genau wie
Bildgenerierung sind TTS, STT und Musikerzeugung Single-Shot-Provider-Calls:
kein Multi-Turn-Reasoning, kein Tool-Use-Loop, kein Streaming in den Turn.
Ein `ThinkProcessDocument`-Lifecycle, Lane-Lock und `drainPending` wären
Overkill; das bewährte Pattern ist ein Spring-`@Service` + Tools, der eine
externe API mit Setting-Cascade-Kontext aufruft (Discovery / Follow-Up /
Fook / Fenchurch).

**Die OpenRouter-Prämisse stimmt — und ist sogar günstiger als beim
Image-Fall.** OpenRouter hat (Stand 2026-10-05, Live-Doku) dedizierte
Audio-Endpunkte:

- **TTS:** `POST /api/v1/audio/speech`, OpenAI-Audio-kompatibel, Text in →
  roher Audio-Byte-Stream (mp3/pcm) raus, `voice`, `speed`,
  Voice-Cloning via `input_references`, `usage`-Bepreisung pro Zeichen oder
  pro Sekunde.
- **STT:** `POST /api/v1/audio/transcriptions`, base64-JSON **oder**
  OpenAI-Multipart, Antwort-JSON mit `text` + `usage {seconds, cost}`,
  `verbose_json` mit Segments/Words/Speaker-Diarization.
- **Audio-Generierung (Musik/SFX):** eigene „Audio Generation"-Modell-Collection
  (Musik-Modelle), plus Nicht-Sprach-Prompts bei Modellen wie Seed Audio 1.0
  (Sound-Effects, Ambience); Audio-Output via Chat-Completions
  (`modalities: ["text","audio"]`, Streaming `delta.audio`).
- **Discovery:** `GET /api/v1/models?output_modalities=speech|transcription`
  listet die Modelle — die bestehende Model-Discovery kann das mitschreiben.

Das heißt: der `OpenRouterAudioProvider` deckt alle drei Modalitäten über
**eine** Bundled-Instance ab, inkl. Vendor-Kosten (`usage.cost`) — analog zur
Fenchurch-F7-Entscheidung (`effectiveCostUsd` bevorzugt die Vendor-Zahl).

**Wo Hotblack schwerer ist als Fenchurch — die drei ehrlichen Risiken:**

1. **Musik ist der unsichere Teil.** Der OpenRouter-Musik-Weg ist nicht so
   sauber dokumentiert wie TTS/STT (teils chat-shaped, teils eigene
   Collection). Es gibt starke Direkt-Provider (ElevenLabs Music API, Google
   Lyria; Suno hat keine offizielle API). **Entscheidung erst nach einem
   Live-Spike** (Phase 0) — nicht blind ein Interface bauen.
2. **Drei Modalitäten, drei Wire-Formen.** TTS liefert rohe Bytes, STT
   JSON-Metadata, Musik teils chat-shaped. Das Provider-Interface muss das
   aushalten, ohne zu einem „kann alles"-Blob zu werden (§4).
3. **Preismodelle sind pro Zeichen/Sekunde/Token-Mix**, nicht pro Bild — der
   normale Token-Ledger taugt nicht; wir brauchen einen eigenen
   `AudioCallTracker` (wie `ImageCallTracker`), aber mit drei
   Bepreisungs-Achsen.

**Scope v1 (User-Entscheidung 2026-10-05): alle drei Modalitäten — TTS, STT
und Musik.** Audio-*Verständnis* (Audio-Attachment an ein Chat-Modell,
`input_audio` in Chat-Completions) ist **von vornherein vorgesehen**: die
tragenden Bausteine (`AudioSource`, Mime-Allowlist,
`ModelCapability.AUDIO_INPUT`) entstehen in P1 mit, die Umsetzung ist P8 —
kein nachträglicher Umbau. **Sprache (`language`) und Stimmen
(`audio_voices`) sind v1-Bestandteile**, keine Erweiterung. Die
Tool-Familie ist durchgehend `audio_*` (§6).

---

## 2. Abgrenzung — was Hotblack NICHT ist

- **Kein Worker-Engine.** Kein `HotblackEngine`, kein Spawn-Pfad, kein
  Session-Browser-Knoten. Tool-Calls erscheinen im normalen Tool-Call-Verlauf
  des Caller-Prozesses. (Explizite Designentscheidung, siehe §1.)
- **Kein Realtime-Voice-Assistent.** Kein Audio-Streaming-Loop, kein WebRTC,
  kein Speech-to-Speech. OpenRouter hat Audio-Output-Streaming, aber das ist
  ein v2-Kapitel für Voice-Mode, nicht v1.
- **Kein Live-TTS im Chat.** Der Chat-Speaker bleibt Browser-TTS
  (`speechWeb.ts` / `MarkdownToSpeech`, siehe `specification/public/voice-mode.md`).
  Hotblack erzeugt **Audio-Dokumente**, keine Sprachausgabe live in die UI.
  (Späterer Zusatznutzen: Server-TTS könnte v2 den Foot-Client besprechen —
  der hat keinen Browser-Synth.)
- **Kein Audio-Editing.** Kein Schneiden, Mischen, Mastering, kein
  Stem-Splitting. `music_generate` erzeugt ein fertiges Stück.
- **Keine Voice-Clone-Bibliothek v1.** OpenRouter kann stateless Cloning über
  `input_references` pro Request; eine persistente Voice-Sammlung
  (`tts_voice_*`) ist v1.1.
- **Kein Ersatz für `video_transcript`.** Das Tool bleibt; sein ASR-Fallback
  (faster-whisper) wird aber zum Hotblack-STT-Provider gemacht (§5) und
  `video_transcript` dispatcht irgendwann darüber.

---

## 3. Bestehende Bausteine (Prior Art)

| Baustein | Wo | Rolle in Hotblack |
|---|---|---|
| Fenchurch (Spec + Code) | `specification/public/fenchurch-service.md`, `brain/fenchurch/`, `brain/ai/image/` | Blaupause 1:1: Service, CallTracker, DestinationStream, `kind`-Discriminator, Aliase, Manual, Setting-Forms |
| `WhisperTranscriber` | `brain/tools/video/` | lokaler STT-Provider (faster-whisper via `python3`), wird aus dem video-Paket herausgelöst |
| `VideoTranscriptTool` | `brain/tools/video/` | Konsument des ASR-Fallbacks; später Dispatch über Hotblack |
| `MarkdownToSpeech` + `speechWeb.ts` | `vance-shared/voice/`, `@vance/shared/speech/` | Client-TTS für Chat-Speaker — bleibt unberührt |
| Voice-Mode (Draft) | `specification/public/voice-mode.md` | Konsumiert TTS *nicht* von Hotblack (v1); v2-Punkt: Server-TTS für Foot |
| `ModelCatalog` / Discovery | `brain/ai/`, llm-resource-management §3a | `kind`-Discriminator um `tts/stt/music` erweitern; Discovery über `output_modalities` |
| `ImageCallTracker` | `brain/fenchurch/` | Pattern für `AudioCallTracker` + `audio_call_records` |
| `DocumentService.createOrReplaceBinary` | `vance-shared/` | Commit-Pfad der Audio-Dokumente (inkl. Versioning) |
| Attachment-Pipeline (Referenz-Resolution) | wie bei `image_edit` | STT-Input aus Chat-Attachments + Dokument-Ids |

---

## 4. Architektur

```
┌─ Engine (Arthur / Eddie / Ford / Marvin-Worker / …) ────────────────┐
│  Tool-Call audio_speak / audio_transcribe / audio_music / audio_voices │
└──────────────────────────────┬──────────────────────────────────────┘
                               ▼
┌─ HotblackService (per Pod) ─────────────────────────────────────────┐
│  1. validate request, ensure ai.hotblack.<modality>.enabled         │
│  2. AudioCallTracker.checkQuota(...)                                │
│  3. (TTS/Music) Title-Gen via LightLlm-Recipe `audio-title`         │
│  4. resolve path: caller-supplied OR audio/<uuid8>-<slug>.<ext>     │
│  5. AiModelResolver.resolveOrDefault(alias)  → (provider, model)    │
│  6. ChatBehaviorBuilder.resolveApiKey / resolveBaseUrl              │
│  7. ProgressEmitter.emitStatus(WAITING, …) + Heartbeat-Scheduler    │
│  8. AiAudioService.<op>(config, …, destination/source)              │
│       └─ DocumentAudioDestinationStream.commit via                  │
│          DocumentService.createOrReplaceBinary                      │
│  9. AudioCallRecord(success|outcome) inkl. costUsd                  │
│ 10. reload Document, return ToolResult                              │
└─────────────────────────────────────────────────────────────────────┘
```

Bausteine (Namens-Analogie zu Fenchurch):

- `HotblackService` — ein Einstiegspunkt pro Modalität; orchestriert
  Title-Gen, Path-Resolution, Provider-Dispatch, Heartbeats, Quota-Recording.
- `AiAudioService` + `AiAudioModelProvider` — Provider-Dispatch-Layer in
  `vance-brain/.../ai/audio/` (parallel zu `ai/image/`).
- `AudioDestinationStream` (in `vance-shared/document/`) — Schreibziel für
  TTS/Musik-Bytes, analog `ImageDestinationStream` (setMimeType, setTitle,
  setMetadata, Commit beim `close()`). Konkret:
  `DocumentAudioDestinationStream`.
- `AudioSource` — Lesequelle für STT: Bytes + Mime aus einem
  `DocumentDocument` oder einem Chat-Attachment (Resolution über dieselbe
  Attachment-Pipeline wie `image_edit`).
- `AudioCallTracker` + `audio_call_records` (append-only) — Quota + Audit,
  analog `ImageCallTracker`.
- Recipe `audio-title` (`internal: true`, LightLlm) für Titel/Slug der
  erzeugten Audio-Dokumente.

**Ein Interface, drei Operationen — mit Default-fail.** Analog zu
`AiImageModelProvider.edit()` (fail-closed Default) trägt
`AiAudioModelProvider` drei Methoden, von denen ein Provider nur die
implementiert, die er kann:

```java
public interface AiAudioModelProvider {
    ProviderType getType();
    default String getName() { return getType().wireName(); }
    default @Nullable String getInstanceName() { return null; } // Instance-Dispatch wie Image

    void synthesize(AiAudioConfig config, TtsRequest request,
                    AudioDestinationStream destination);          // TTS
    SttResult transcribe(AiAudioConfig config, AudioSource source); // STT
    void generateMusic(AiAudioConfig config, String prompt,
                       AudioDestinationStream destination);        // Musik/SFX
}
```

Nicht unterstützte Operationen werfen `AiAudioException(UNSUPPORTED_OP)` —
der Service fängt das ab und mapped es auf `invalid_choice` („das aufgelöste
Modell kann keine Synthese"), genau wie Fenchurchs `maxInputReferences: 0`.

---

## 5. Provider

### 5.1 `OpenRouterAudioProvider` (v1 Hauptprovider)

Eine Spring-Bean, drei Operationen, Claim auf die Bundled-Instance
`openrouter` (Instance-Dispatch wie beim `OpenRouterImageProvider` — der
Protokoll-Dispatch reicht nicht, weil OpenRouter-Audio eigene Endpunkte hat):

- **TTS:** `POST /api/v1/audio/speech` — `{model, input, voice,
  response_format, speed}`; Antwort = roher Byte-Stream,
  `Content-Type: audio/mpeg|audio/pcm`, `X-Generation-Id` als
  Metadata-Header → `headers.generationId`. `usage.cost`/Char-Preise aus dem
  Model-Doc → `costUsd`.
- **STT:** `POST /api/v1/audio/transcriptions` — JSON
  `{model, input_audio: {data: base64, format}, language?, response_format}`;
  Antwort `{text, usage: {seconds, cost}}`; `verbose_json` optional (v1:
  `json` — Segments/Diarization ist v1.1-Tool-Parameter).
  **Achtung 25-MB-Multipart-Cap / 60-s-Provider-Timeout:** lange Aufnahmen
  chunken (Service-seitig, nicht Provider-seitig) — siehe Failure-Modes.
- **Musik:** v1-Scope, Wire-Weg offen (Phase 0, §7). Kandidaten:
  Audio-Generation-Modelle über den Chat-shaped Audio-Output-Pfad oder ein
  dokumentierter Generations-Endpunkt; der Provider kapselt das Wire in
  `generateMusic`, das Tool merkt nichts davon.

### 5.2 `LocalWhisperProvider` (STT-Fallback, offline)

`WhisperTranscriber` (faster-whisper via `python3`, siehe
`readme/video-transcript-setup.md`) wird aus `brain/tools/video/` nach
`brain/ai/audio/local/` als `AiAudioModelProvider` (nur `transcribe`)
umgelagert. Modell-Doc `local:faster-whisper-small` etc., unpriced im Ledger
(Kosten 0, Tokens 0 — wie unpriced Image-Modelle). Das macht STT auch ohne
jeden API-Key nutzbar und ist der ASR-Fallback für `video_transcript`
(Refactor in Phase 4 — `video_transcript` dispatcht dann statt selbst zu
shellen).

### 5.3 Später (nicht v1)

Gemini-TTS (`google/gemini-*-tts`) und OpenAI-TTS direkt — kommen als
Provider-Beans wie `OpenAiImageProvider`/`GeminiImageProvider` nach dem
gleichen Schnitt, sobald Bedarf da ist. OpenRouter deckt sie meanwhile als
Modelle ab.

---

## 6. Tool-API — Familie `audio_*`

Alle Tools im Default-Tool-Inventar (wie Fenchurch — kein Recipe-Whitelist
nötig). **Namen: eine durchgehende Familie `audio_*`** (User-Entscheidung
2026-10-05). Drei Schemata standen zur Wahl; **Schema A** ist empfohlen und im
Plan durchgehend verwendet (kurz, verb-geführt wie `image_generate`,
Schlüsselwörter im Namen → gute LLM-Trefferquote):

| Schema | TTS | STT | Musik/SFX | Stimmenliste | (später) Verständnis |
|---|---|---|---|---|---|
| **A (empfohlen)** | `audio_speak` | `audio_transcribe` | `audio_music` | `audio_voices` | `audio_analyze` |
| B (explizit) | `audio_speech_generate` | `audio_speech_transcribe` | `audio_music_generate` | `audio_voices_list` | `audio_analyze` |
| C (technisch) | `audio_tts` | `audio_stt` | `audio_music` | `audio_voices` | `audio_understand` |

Umbenennung ist bis P3 trivial; danach Manual/Prompts/Tests mitziehen.

**Sprache ist überall First-Class.** Jeder generierende/lesende Call trägt
`language` (ISO-639-1). Default ist das Laufzeit-Sprachsetting
`chat.language` („Sprache, in der der Assistent antwortet/**zuhört**", Cascade
`think-process → _user_<userId> → <projectId> → _tenant`, Fallback
`vance.language.default` via `LanguageResolver`) — TTS spricht also dieselbe
Sprache wie die Antwort des Assistenten, ohne dass das LLM den Parameter
setzen muss. Ausnahme: `audio_transcribe` defaulted auf **auto-detect** (der
User spricht, was er spricht).

### 6.1 `audio_speak` (TTS)

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `text` | string | ✓ | Zu sprechender Text. Markdown wird vor dem Call über `MarkdownToSpeech` gestrippt (sonst liest TTS „# Headline" vor). |
| `language` | string | ✗ | ISO-639-1. Default `chat.language`. Gate gegen `supportedLanguages` des Modells (leer = jede Sprache). |
| `voice` | string | ✗ | Voice-ID aus `audio_voices`; Default aus Setting `ai.hotblack.default-voice`, sonst Modell-Default. |
| `path` | string | ✗ | Document-Pfad; Default `audio/<uuid8>-<slug>.mp3`. |
| `title` | string | ✗ | Override des auto-Titels (Recipe `audio-title`). |
| `format` | enum | ✗ | `mp3` (Default) / `wav` / `pcm`. |
| `speed` | number | ✗ | nur bei Modellen mit Speed-Support (Katalog-Flag), sonst `invalid_choice`. |

Response: `{path, mimeType, sizeBytes, modelUsed, language, voice, durationMs, costUsd, title}`.

### 6.2 `audio_transcribe` (STT)

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `documentId` | string | ✓* | Audio-Dokument (*oder Attachment-Ref; dieselbe Resolution wie `image_edit`). |
| `language` | string | ✗ | ISO-639-1; Default **auto-detect** (Ausnahme s.o.). |
| `path` | string | ✗ | Optionaler Document-Pfad für das Transkript als Text-Dokument. Ohne `path` nur Tool-Result-Text (User-Entscheidung 2026-10-05). |

Response: `{text, language, durationSeconds?, modelUsed, costUsd, transcriptPath?}`.

### 6.3 `audio_music` (Musik/SFX)

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `prompt` | string | ✓ | Stil/Inhalt („instrumental jazz trio, 90 seconds, warm"). |
| `language` | string | ✗ | Sprache der Lyrics bei vokaler Musik; Default `chat.language`, `none` = instrumental. |
| `durationSeconds` | int | ✗ | Ziel-Länge; Katalog-Gate `maxDurationSeconds`. |
| `path` / `title` / `format` | | ✗ | wie `audio_speak`. |

Response wie `audio_speak`. **In v1-Scope (User-Entscheidung 2026-10-05)** —
der Provider-Weg steht erst nach Phase 0 fest (§7); fällt OpenRouter aus,
kommt ein Direkt-Provider (ElevenLabs Music) als eigener
`AiAudioModelProvider` dazu.

### 6.4 `audio_voices` (Stimmenliste, read-only)

Antwortet auf „welche Stimmen gibt es — und passt eine zu meiner Sprache?".

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `alias` | string | ✗ | Model-Alias (Default `default:tts`). |
| `language` | string | ✗ | Filter auf `locale`-Prefix (`de` → `de-DE-*`). |

Response: `{model, voices: [{id, locale?, gender?, description?}]}`. Quelle ist
`TtsModelInfo.supportedVoices` aus dem Katalog (bundled Model-Docs + Discovery
`supported_voices` der OpenRouter-Models-API). Modelle ohne Katalogwissen →
`{voices: [], hint: "model does not publish voices"}` statt Ratespiel.
Persistente Voice-Presets (`audio_voice_set/get`, Fenchurch-Style-Pendant)
sind v1.1 — §13.

### 6.5 Vorgesehen, aber nicht v1

- `audio_analyze` — Audio-Verständnis im Chat (Attachment → `input_audio`).
  **Von vornherein vorgesehen:** `AudioSource`, Mime-Allowlist und
  `ModelCapability.AUDIO_INPUT` entstehen in P1 mit, Umsetzung als P8 (§12).
- `audio_clone` — Voice-Cloning mit Referenz-Clip (OpenRouter
  `input_references`); die Parameterfläche von `audio_speak` nimmt
  `referenceDocuments` später ohne Vertragsbruch auf.
- `audio_edit` — Schneiden/Mischen. `audio_transcribe` mit
  `detail: "segments"` (Diarization via `verbose_json`).

---

## 7. Phase 0 — Musik-Provider-Spike

Musik ist **in v1** (User-Entscheidung 2026-10-05); offen ist nur *welcher
Provider-Weg*. Vor dem Schnitt von `AiAudioModelProvider.generateMusic` ein
`@Tag("manual")`-Live-Test (wie `OpenRouterImageGatewayLiveTest`):

1. OpenRouter: Audio-Generation-Collection abrufen
   (`/api/v1/models?output_modalities=audio`), 2–3 Musik-Modelle live
   antesten — Wire-Form (Chat-shaped Audio-Output vs. eigener Endpunkt),
   Preise, Generierungsdauer, Lyrics-/Sprach-Unterstützung.
2. Gegenprobe Direkt-Provider (ElevenLabs Music API) — nur falls OpenRouter
   nicht liefert; dann als separater `ElevenLabsMusicProvider`.
3. Ergebnis hier nachtragen; danach Interface-Festlegung.

Erwartung: OpenRouter reicht (der User-Wunsch „Zugriff über OpenRouter" ist
der Default-Fall); Direkt-Provider ist der Ausweg, nicht der Plan.
---

## 8. `ai-models.yaml` / Model-Docs

Discriminator `kind`: `chat | image` → erweitert um **`tts`, `stt`,
`music`** (disjunkte Lookups wie bei Image; Chat-Picker bleibt sauber).
Pro-Modalitäts-Info-Records:

- `TtsModelInfo`: `supportedVoices` (id, locale, gender, description),
  `supportedLanguages`, `supportedFormats`, `maxInputChars`, `supportsSpeed`,
  `costPerChar` **oder** `costPerSecond`, `timeoutSeconds`.
- `SttModelInfo`: `supportedFormats`, `maxDurationSeconds`,
  `supportedLanguages` (leer = sprachoffen/auto-detect-fähig),
  `costPerSecond` (oder token-basiert → unpriced + `usage.cost`).
- `MusicModelInfo`: `maxDurationSeconds`, `supportedLanguages` (Lyrics),
  `costPerSecond`/`costPerTrack`, `supportedFormats`.

Lookups: `lookupTts/lookupStt/lookupMusic` + `listAllTts/...` analog
`lookupImage`. Bundled-Model-Docs unter
`vance-defaults/_vance/model/openrouter/…` (TTS: z.B.
`openai/gpt-4o-mini-tts-2025-12-15`, `microsoft/mai-voice-2.1-flash`;
STT: `openai/whisper-large-v3`, `microsoft/mai-transcribe-2`; Music: aus
Phase 0) plus `local/faster-whisper-*`. Discovery erweitert: die
OpenRouter-Models-API liefert `output_modalities` und `supported_voices` —
Auto-Docs schreiben `kind`-nahe Felder mit, Klassifikation bleibt Manual-Layer
(wie bisher: Preise nur im Manual-Layer mit `auto: true`).

**Aliase** (Bundled, tenant-überschreibbar):

```yaml
ai.alias.default.tts:   openrouter:openai/gpt-4o-mini-tts-2025-12-15
ai.alias.default.stt:   openrouter:openai/whisper-large-v3
ai.alias.default.music: <aus Phase 0>
```

---

## 9. Quota, Tracking, Kosten

- `audio_call_records` (append-only): `tenantId`, `accountId`, `projectId`,
  `modality` (`tts|stt|music`), `modelUsed`, `alias`, `costUsd`,
  `outcome`, `at`, `durationMs`, `inputUnits` (Zeichen bzw. Sekunden).
  Indizes analog `image_call_records`.
- **Bepreisung dreiachsig:** `costPerChar` (TTS), `costPerSecond` (STT/Music),
  token-basiert → unpriced. **Vendor-`usage.cost` (OpenRouter) gewinnt immer**
  über die Modell-Tabellen-Schätzung — `effectiveCostUsd`-Pattern wie
  Fenchurch-F7.
- Quota-Gate pro Modalität: `ai.hotblack.daily_tts_chars`,
  `daily_stt_seconds`, `daily_music_minutes` (+ monthly) — Tenant-weite
  Zählung wie Fenchurch v1 (Per-Account-Buckets bleiben die bekannte
  offene Story).
- Metrics: `vance.hotblack.calls` (Tags: `modality`, `outcome`, `model` =
  Alias).

---

## 10. Settings (`ai.hotblack.*`, kebab-case)

| Key | Typ | Default | Cascade |
|-----|-----|---------|---------|
| `ai.hotblack.enabled` | boolean | `true` | Tenant → System |
| `ai.hotblack.tts.enabled` / `.stt.enabled` / `.music.enabled` | boolean | `true` | Tenant → System |
| `ai.hotblack.default-voice` | string | leer | Process → Project → User → Tenant |
| `ai.hotblack.default-format` | string | `mp3` | Process → Project → User → Tenant |
| `ai.hotblack.timeout` | int (sec) | aus Model-Info | Process → Project → User → Tenant |
| `ai.hotblack.heartbeat-interval-sec` | int | `30` | Tenant |
| `ai.hotblack.daily-tts-chars` / `daily-stt-seconds` / `daily-music-minutes` | long | 0 (= unlimited) | Process → User → Project → Tenant |
| `ai.hotblack.auto-title-from-prompt` | boolean | `true` | Process → Project → User → Tenant |

Setting-Forms: `_vance/setting_forms/hotblack.yaml` (Admin-Tab, alle drei
Modalitäten). Kein eigenes `language`-Setting — die Sprache kommt aus
`chat.language` (§6). Keine Style-Cascade in v1; das Pendant zum
Fenchurch-Style wären persistente Voice-Presets (`audio_voice_set/get`),
v1.1 — für v1 reicht `ai.hotblack.default-voice`.

---

## 11. Failure-Modes (typisiert, wie Fenchurch)

| `error`-Wire | `retryable` | Auslöser |
|---|---|---|
| `disabled` | false | `ai.hotblack.enabled` / Modality-Flag aus |
| `quota_exceeded` | false | Tages-/Monatslimit |
| `invalid_choice` | false | Modell kann die Operation nicht (`UNSUPPORTED_OP`), Voice nicht im Modell, `durationSeconds` > `maxDurationSeconds` |
| `unsupported_language` | false | `language` nicht in `supportedLanguages` des Modells bzw. Voice ohne passendes `locale` |
| `audio_too_long` | false | STT-Input > `maxDurationSeconds`/Upload-Cap (Chunking schlägt fehl) |
| `unsupported_format` | false | Audio-Mime nicht in `supportedFormats` |
| `timeout` | true | Provider-Timeout (STT: >60 s Upstream — Chunking-Hinweis in der Message) |
| `content_policy` | false | Provider lehnt Prompt ab (Musik-Prompts) |
| `provider_error` | true | generischer 5xx/SDK-Fehler |
| `cancelled` | false | User-/Process-Abbruch |

Fehlerklassifikation der Exception-Messages wie Fenchurch §12 (Heuristik auf
`timeout`/`safety`/`cancel`-Token), `retryable` fest pro Wire-Wert.

---

## 12. Manual, Discovery, Prompt-Hooks

- Manual `_vance/manuals/audio-generation.md`: Tool-Vertrag aller drei Tools,
  Voice-Cheatsheet, Latenzen (TTS ~2–10 s, STT ~Echtzeit-Faktor, Musik
  Minuten), Anti-Patterns (Markdown in TTS, lange Aufnahmen ohne Chunking,
  Musik-Prompts mit Marken), Error-Mapping. Frontmatter `triggers:` DE+EN
  („Audio erzeugen", „vorlesen", „transkribieren", „Musik komponieren", …).
- Prompt-Hooks in `arthur-prompt.md`, `eddie-prompt.md`, `ford-prompt.md`
  (Eintrag in der bestehenden `embed-*`-Liste) → `manual_read('audio-generation')`.
  Worker-Prompts bekommen wie bei Fenchurch keinen Pflicht-Hook.
- **Audio-Verständnis im Chat** (`audio_analyze`, Attachment → `input_audio`
  in Chat-Completions): **von vornherein vorgesehen** (User-Entscheidung
  2026-10-05). Die tragenden Bausteine (`AudioSource`, Mime-Allowlist,
  `ModelCapability.AUDIO_INPUT`) werden in P1 mitgebaut; die Umsetzung selbst
  ist P8 und lebt in der Attachment-Pipeline, nicht im HotblackService.

---

## 13. Restliche offene Entscheidungen

Entschieden (User 2026-10-05): Musik in v1 · Tool-Familie `audio_*` (Schema A,
§6) · STT-Ergebnis: Text im Tool-Result, optional `path` zum Dokument ·
Audio-Verständnis von vornherein vorgesehen (§6.5/§12). Offen:

1. **`video_transcript`-Refactor** auf den Provider-Dispatch: separat oder
   direkt in P4? (Empfehlung: P4, damit der Fallback nur einmal existiert.)
2. **Voice-Presets (`audio_voice_set/get`)** — Fenchurch-Style-Pendant?
   Empfehlung: v1.1, sofern „merk dir Stimme X" praktisch gefordert wird.
3. **Schema-A-Namen final abnicken** (§6) — bis P3 trivial änderbar.

---

## 14. Phasen

| Phase | Ergebnis |
|---|---|
| **P0** | Musik-Provider-Spike (`@Tag("manual")` Live-Tests OpenRouter Audio-Collection, Gegenprobe ElevenLabs) → Wire-Festlegung §7 |
| **P1** | Provider-Abstraktion: `AiAudioModelProvider`, `AiAudioService`, `AiAudioConfig`, `AudioSource` (+ Mime-Allowlist), `AudioDestinationStream` + `DocumentAudioDestinationStream`, `ModelCatalog`-Erweiterung (`kind: tts/stt/music`, Info-Records inkl. `supportedVoices`/`supportedLanguages`, `ModelCapability.AUDIO_INPUT` als vorbereitetes Flag) |
| **P2** | `OpenRouterAudioProvider` (TTS + STT), Bundled Model-Docs + Aliase, Discovery-Erweiterung (`output_modalities`, `supported_voices`), Live-Test `@Tag("manual")` |
| **P3** | Service-Schicht: `HotblackService`, `AudioCallTracker` + `audio_call_records`, Recipe `audio-title`, Tools `audio_speak` + `audio_transcribe` + `audio_voices`, Unit-Tests |
| **P4** | `LocalWhisperProvider` (WhisperTranscriber-Umlagerung), `video_transcript` dispatcht darüber |
| **P5** | `audio_music` + Musik-Provider (OpenRouter-Pfad aus P0, sonst `ElevenLabsMusicProvider`) — v1-Scope |
| **P6** | UX & Discovery: Setting-Form `hotblack.yaml`, Manual `audio-generation.md`, Prompt-Hooks Arthur/Eddie/Ford, `BundledSettingFormsTest` |
| **P7** | Spec `specification/public/hotblack-service.md` (nach den Tatsachen), `agent/subsystems.md`-Eintrag, opt-in E2E in `qa/ai-test/` |
| **P8** | Audio-Verständnis: Attachment-Dispatch `input_audio` + `ModelCapability.AUDIO_INPUT` + `audio_analyze` (ab P1 vorbereitet) |

---

## 15. Umsetzungsstand (2026-10-05)

**P0–P6 umgesetzt und verifiziert.** `./wb build` grün (Unit-Tests,
PMD, Spotless); der Live-Test `OpenRouterAudioLiveTest`
(`@Tag("manual")`, `VANCE_OPENROUTER_LIVE=1 ./wb qa OpenRouterAudioLiveTest`)
läuft **3/3 grün gegen echtes OpenRouter**: TTS (Gemini-TTS, pcm → WAV
Wrap), STT (gpt-transcribe, Transkript + `usage.cost`-Booking) und Musik
(Lyria, MP3 gesniffed trotz `format:"wav"`, `usage.cost` 0.04 gebucht)
plus Negativpfad (Chat-Modell ohne `kind:`-Eintrag → `invalid_choice`).

**Ergebnis Musik-Spike (§7):** OpenRouter reicht — `google/lyria-3-*`
liefert über den Chat-shaped Audio-Output-Pfad (`modalities:["text","audio"]`,
`stream:true` zwingend, `delta.audio.data`-Chunks, `usage.cost` im
Schluss-Chunk). Kein `ElevenLabsMusicProvider` nötig. Nicht gespielt:
Voice-Cloning (`input_references`), Seed-Audio-SFX.

**Entscheidungen / Abweichungen zum Plan:**

1. **Quota pro Call, nicht pro Einheit (§9 geändert).** Das
   Reserve-Muster sieht die Zeichen-/Sekundenmenge vor dem Call nicht —
   die Limits heißen deshalb `ai.hotblack.daily-tts-calls` usw.; die
   Einheiten (`inputUnits`) stehen im Audit-Log für eine spätere
   units-basierte Grenze.
2. **video_transcript (P4): geteilte Engine statt geteilter Dispatch.**
   `WhisperTranscriber` ist von `tools.video` nach `ai/audio/local`
   umgelagert und bleibt die *eine* ASR-Engine — `video_transcript` ruft
   sie weiter direkt auf, weil das Tool Segment-Timestamps und
   Progress-Pings formattet, die das schlanke `SttResult` bewusst nicht
   trägt. Sobald `detail: "segments"` (v1.1) existiert, kann das Tool auf
   den Provider-Dispatch umsteigen.
3. **`ModelCapability.AUDIO_INPUT` bewusst NICHT deklariert** (P1-Notiz
   war zuvorgriffig): ein Flag, das nichts liest, ist toter Code. Das
   lebende „vorsehen" ist die Audio-Allowlist in `AttachmentResolver` +
   `AudioSource` — die Chat-Dispatch-Erweiterung kommt mit P8 und bringt
   das Flag dann mit.
4. **TTS-Format-Downshift im Provider:** Gemini-TTS akzeptiert nur
   `pcm` (live verifiziert); der `OpenRouterAudioProvider` retryt einen
   Format-400 einmalig als `pcm` und wrapped nach WAV (`PcmWav`). Der
   gemeldete Mime-Typ wird immer gesniffed (`AudioMimeTypeSniffer`), nie
   angenommen.
5. **Aliases & Picker:** `ai.alias.default.tts/stt/music` in der
   `llm-setup.yaml` mit drei neuen `choicesFrom`-Quellen
   (`ai-tts-models`/`ai-stt-models`/`ai-music-models`); `BundledSettingFormsTest`
   pinnt die Felder.

**P7 abgeschlossen (2026-10-05):** Produkt-Spec
`specification/public/hotblack-service.md`, `agent/subsystems.md`-Eintrag,
`readme/hotblack-audio.md`, Prompt-Hooks in arthur/eddie/ford,
Referenz-Eintrag in `CLAUDE.md`. Offen bleibt v1.1: `audio_analyze` (P8),
`detail:"segments"`, Voice-Presets, units-basierte Quota,
Discovery-Erweiterung (`output_modalities`, `supported_voices`).