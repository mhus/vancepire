# Hotblack — Audio (TTS, STT, Musik, Analyse)

> Implementiert nach [specification/public/hotblack-service.md](../specification/public/hotblack-service.md)
> (Spec) und planning/archive/hotblack-audio.md
> (Plan + Design-Historie). Operator/Author-How-to: gebündeltes Manual
> `_vance/manuals/audio-generation.md` (im Brain, über die Manual-Suche
> auffindbar).

## Was es tut

Hotblack ist Vancetope's Pfad für Audio-Dokumente — genau wie
Fenchurch für Bilder: Service + Tool-Set, synchron, ein
Provider-Call pro Vorgang. Fünf Tools im Default-Inventar:

| Tool | Funktion | Typische Latenz |
|---|---|---|
| `audio_speak` | Text → Sprachdokument (mp3/wav) | 2–10 s |
| `audio_transcribe` | Audio-Dokument → Transkript (optional als Dokument) | ~Echtzeit-Faktor |
| `audio_analyze` | Audio-Dokument + Frage → Beschreibung (Genre, Instrumente, Stimmung) | 2–15 s |
| `audio_music` | Prompt → Musik-/Sound-Clip | 30 s – wenige Minuten |
| `audio_voices` | Stimmenliste des TTS-Modells (id, locale, gender) | instant |

Erzeugte Dateien landen über den normalen `DocumentService`-Pfad als
Dokumente (`audio/<uuid>-<slug>.mp3`) und sind damit überall dort
spielbar, wo Dokumente rendern.

## Kernpunkte der Implementierung

- **Sprache ist First-Class.** `audio_speak`, `audio_music` und
  `audio_analyze` defaulten auf das `chat.language`-Setting (die
  Sprache, in der der Assistent antwortet — Analyse ist user-facing
  Text), `audio_transcribe` auf Auto-Detect. Jeder
  Call kann `language` (ISO-639-1) explizit setzen; das
  Katalog-Feld `supportedLanguages` gated mit
  `unsupported_language` (nicht bei Analyse — Eingabe ist beliebiges
  Audio, die Ausgabesprache ist eine Prompt-Anweisung).
- **Stimmen im Katalog.** `supportedVoices` (id, locale, gender,
  description) stammen aus den Model-Docs bzw. der OpenRouter-Models-API
  und werden über `audio_voices` sichtbar (mit `language`-Filter auf
  `locale`-Prefix). Explizite Voices werden gegen die Liste geprüft.
- **Provider-Layer** (`de.mhus.vance.brain.ai.audio`) parallel zu
  `ai/image/`: `AiAudioModelProvider` mit vier Operationen
  (synthesize/transcribe/analyze/generateMusic, Default-fail pro nicht
  implementierter Operation), Dispatch instance-first. Zwei
  Bundled-Adapter: `OpenRouterAudioProvider` (vier Wire-Formen:
  `/audio/speech`, `/audio/transcriptions`, Analyse via chat-shaped
  `input_audio` (non-streaming, Text-Block **zuerst**, Audio-Block
  danach — für GPT-Audio ist die Reihenfolge Vertrag, live geprüft
  2026-10-12) und Musik via chat-shaped Audio-Output mit
  `stream:true`) und `LocalWhisperProvider` (faster-whisper, offline —
  dieselbe Engine wie der ASR-Fallback von `video_transcript`).
- **Audio-Analyse (`audio_analyze`, Modality `au`).** Ein
  Audio-Verständnis-Modell (`kind: au`) beschreibt den Clip statt ihn
  zu transkribieren: Genre, Instrumente, Tempo, Stimmung, Struktur —
  die Frage kommt per `prompt`, die Antwort in `chat.language`.
  Bundled Docs: `mistralai/voxtral-small-24b-2507` und
  `openai/gpt-audio` (gpt-audio-mini verweigert die Analyse
  grundsätzlich, Spike 2026-10-12 — bewusst nicht gebundelt). **Der
  Provider enforced kein Eingangsformat** (Voxtral nahm `format:xyz`
  still an) — `supportedFormats` im Katalog ist die einzige echte
  Format-Prüfung. Der Katalog-Key ist (instance, modelName): ein
  `kind: au`-Doc für ein Chat-Modell würde von dessen Chat-Doc still
  überschrieben — deshalb nur audio-native Modelle als Bundled-Docs
  (Begründung: `planning/archive/audio-analyze.md` §4.2).
- **Antworten sind kein Format-Vertrag.** Gemini-TTS serviert nur
  `pcm` (→ Retry + WAV-Wrap via `PcmWav`; der Retry prüft seinen
  Status), Lyria liefert MP3 für `format:"wav"` — der Mime-Typ wird
  immer gesniffed (`AudioMimeTypeSniffer`). Das angeforderte
  `format` wird vorher gegen die `supportedFormats` des Modells
  geprüft (`pcm` ≙ `wav`); ohne Angabe gilt `ai.hotblack.default-format`
  als Präferenz und weicht auf `wav` aus, wenn das Modell kein `mp3`
  serviert.
- **Kosten werden echt gebucht.** Vendor-`usage.cost` (STT/Music)
  gewinnt über Katalog-Schätzung (`costPerChar`/`costPerTrack`);
  unpriced bleibt unpriced. Zwei Collections: `audio_call_records`
  (Quota-Permits + Audit, mit Project-/User-Maintenance-Handlern) und
  der Usage-Ledger (`CALLER_HOTBLACK`, `UsageKind.AUDIO`).
- **Quota pro Call und Modalität** (`ai.hotblack.daily-*-calls` und
  `monthly-*-calls`) mit TOCTOU-sicherem Reserve-Muster (pending-Row
  vor dem Call) — bewusst nicht pro Einheit; die Zeichen-/Sekundenmenge
  steht in `inputUnits` im Audit-Log. Verwaiste `pending`-Rows
  (Abbruch/Crash) finalisiert ein stündlicher Sweep als `cancelled`.
- **Konfiguration:** Setting-Form `_vance/setting_forms/hotblack.yaml`
  (Availability pro Modalität, Default-Voice/-Format, Quotas,
  Timeout, Heartbeat); die Modell-Aliase `default:tts|stt|music`
  setzt die LLM-Setup-Form (Picker-Quellen `ai-tts-models` /
  `ai-stt-models` / `ai-music-models` / `ai-au-models`). **Ohne Alias greift der
  Chat-Fallback und der Kind-Gate lehnt ab** — einmal pro Tenant
  einrichten.
- **Discovery:** Manual `audio-generation.md` mit DE+EN-Triggers;
  Prompt-Hooks in Arthur/Eddie/Ford weisen mit
  `manual_read('audio-generation')` darauf (inkl. Negation-Catch
  „never say I cannot produce or analyze audio").

## Vorbereitet, noch nicht drin

Audio-Verständnis **direkt im Chat-Dispatch** (Audio-Attachment an ein
multimodales Chat-Modell, `ModelCapability.AUDIO_INPUT` +
`input_audio`-Content-Block in `StandardAiChat.toContentBlock`): die
Attachment-Allowlist akzeptiert Audio-MIMEs und `AudioSource` mappt
sie auf Wire-Formate. Das agentengetriebene Gegenstück `audio_analyze`
(Tool-Pfad, eigener Analyse-Modell-Alias) ist gebaut; der
Inline-Dispatch bleibt der offene P8-Rest.

## Verifikation

- `mvn install` grün (Unit-Tests: Sniffer, WAV-Wrap, AudioSource,
  Tracker, Service-Helfer, Katalog-Pins der bundled Audio-Model-Docs).
- `VANCE_OPENROUTER_LIVE=1 scripts/qa.sh OpenRouterAudioLiveTest`
  (`@Tag("manual")`, ~$0.06): TTS→STT-Roundtrip mit Kosten-Booking,
  Musik-Generator-Kritiker-Roundtrip (Lyria-Clip mit gesniffedem Mime,
  dann per Voxtral beschrieben, `usage.cost` als Modality `au`
  gebucht) und die zwei Katalog-Gate-Negativpfade — 4/4 grün
  gegen echtes OpenRouter (2026-10-12).

## Audio-Edit (lokal, ffmpeg)

Ergänzend zur Generation-Familie bearbeitet `AudioManipulationService` +
`FfmpegAudioEditor` (`de.mhus.vance.brain.audio`) vorhandene Audio-Dokumente —
analog zu `ImageManipulationService`/`image_*`: lokal, deterministisch, ohne
Provider/Quota/Ledger.

- `audio_info` — Dauer/Format/Codec/Rate probelesen (read-only).
- `audio_trim` — Fenster `[startSeconds, endSeconds)` schneiden, Fade-in/out.
- `audio_mix` — zwei Dokumente mischen (Basis + Overlay), Gain,
  `overlayAtSeconds`, `duckOverlay` (Musik weicht dem Sprecher), Fade-out.
  Schließt den `audio_speak`+`audio_music`-Workflow.
- `audio_concat` — Clips in Reihenfolge verbinden, optional Crossfade;
  erzwingt `targetPath`, überschreibt nie seine Clips.
- `audio_convert` — nach mp3/wav re-encoden, resamplen, downmixen, Bitrate
  setzen, Loudness normalisieren (EBU R128).

Details: `path` **oder** `documentId` (genau eines); `targetPath` optional
(sonst overwrite, Document-Versioning archiviert die Vorversion); Output-Format
= Quellformat wenn mp3/wav, sonst mp3; Mime immer gesniffed. Limits pro Scope:
`audio.tools.{enabled,max_input_bytes,max_duration_seconds,max_output_bytes}`
(Default 50 MB / 4 h / 50 MB). Kein Quota — nur CPU. Golden-Tests gegen echtes
ffmpeg (`FfmpegAudioEditorTest`, Sine-Töne generiert, ohne ffmpeg skipped).