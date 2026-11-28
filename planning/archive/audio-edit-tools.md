# Audio-Werkzeuge zum Bearbeiten — Analyse & Bericht

> Status: **umgesetzt** — Prio 1 + Prio 2 (2026-10-05): `AudioManipulationService`
> + `FfmpegAudioEditor` + 5 Tools + Tests. Auslöser: User-Frage 2026-10-05
> — „es gibt aktuell keine Tools mit denen man Audio bearbeiten kann,
> z.B. zuschneiden. Welche Tools brauchten wir, die Sinn machen?"
>
> Verwandt: hotblack-service.md
> §1 („Kein Audio-Editing" — v1-Bewusst), `planning/archive/hotblack-audio.md`,
> image-manipulation.md,
> server-tools.md §14.

---

## 1. Ausgangslage (verifiziert)

- **Hotblack deckt nur Erzeugung und Konsum:** `audio_speak`,
  `audio_transcribe`, `audio_music`, `audio_voices`. Kein Edit-Tool,
  keine Edit-Operation im Provider-Layer — bewusst, die Spec sagt es in
  §1 explizit („Kein Audio-Editing: kein Schneiden, Mischen,
  Mastering, kein Stem-Splitting").
- **Das Gegenstück Bilder hat genau diese Schicht:** `image_crop`,
  `image_resize`, `image_filter`, `image_adjust`, `image_rotate`,
  `image_flip`, `image_auto_enhance` — sieben dünne Tool-Wrapper über
  einen `ImageManipulationService` (`specification/public/image-manipulation.md`).
  Lokale Verarbeitung, **kein Provider, kein Quota, kein Ledger**.
  Parameter: `path` + `targetPath`; Überschreiben archiviert die
  Vorversion (Document-Versioning). Geteilte Helper-Klasse
  (`ImageToolArgs`) hält die Wrapper ters.
- **ffmpeg ist bereits vorhanden:** der Brain-Container installiert
  `yt-dlp` + `ffmpeg` (readme/video-transcript-setup.md), lokal per
  brew. Genutzt wird es heute nur von der Video-Pipeline
  (`YtDlpAudioDownloader`) — es ist also bereits die vorhandene
  Medien-Engine auf der Maschine.
- **Tool-Surface-Budget existiert** (`server-tools.md` §14):
  `maxTools`-Grenzen der Endpoints (OpenAI-Wire 128), `ToolBudgetService`
  mit Demotion-Pfad. Jede neue Tool-Familie wächst die Surface — im
  Blick behalten, aber 4–5 Tools sind unkritisch.

**Fazit der Lage:** Die Lücke ist real und die Infrastruktur steht
schon (ffmpeg, Dokument-IO, Versioning, Sniffer, Tool-Pattern). Es
fehlt eine `AudioManipulationService`-Schicht samt passender Tools.

---

## 2. Use Cases — was „Audio bearbeiten" konkret heißt

| # | Use Case | Beispiel |
|---|---|---|
| 1 | **Zuschneiden** (trim/cut) | „Mach aus der Aufnahme die Minuten 3–7", „Intro/Outro weg", „die Pause nach der Begrüßung raus" |
| 2 | **Mischen** (mix) | Sprachaufnahme (`audio_speak`) über Musikbett (`audio_music`) — **die** Lücke in der Hotblack-Story: beide Spuren gibt es, zusammenbringen kann sie niemand |
| 3 | **Verketten** (concat) | Intro-Musik + Voice-Over + Outro zu einer Spur |
| 4 | **Konvertieren** (convert) | Browser-Uploads kommen als webm/ogg; Player und Weitergabe wollen mp3/wav; Samplerate/Kanäle/Bitrate |
| 5 | **Info/Probe** (info) | Dauer/Format kennen, bevor man schneidet — Grundlage jeder Trim-Planung |
| 6 | **Aus Video extrahieren** | Sprachspur aus einem Meeting-Video als eigenes Audio-Dokument |
| 7 | *v2:* transcript-basiertes Schneiden | Wort im Transkript löschen = Passage im Audio löschen (braucht Alignment/Segments) |

Priorität aus der Praxis: 2 (mix) vervollständigt den bestehenden
Workflow am stärksten, 1 (trim) ist die explizite User-Frage, 5 (info)
ist die stille Grundlage für alles andere.

---

## 3. Vorschlag Tool-Set

### Prio 1 — Loop-Completion

| Tool | Parameter (Skizze) | Output |
|---|---|---|
| `audio_info` | `documentId` \| `path` | `{durationSeconds, mimeType, format, channels, sampleRate, sizeBytes}` |
| `audio_trim` | `documentId` \| `path`, `startSeconds`, `endSeconds?`, `fadeInSeconds?`, `fadeOutSeconds?`, `targetPath?` | Audio-Dokument |
| `audio_mix` | `baseDocumentId` \| `basePath`, `overlayDocumentId` \| `overlayPath`, `baseGain?`, `overlayGain?`, `overlayAtSeconds?` (=0), `duckOverlay?`, `fadeOutSeconds?`, `targetPath?` | Audio-Dokument |

### Prio 2

| Tool | Parameter (Skizze) | Output |
|---|---|---|
| `audio_concat` | `documentIds[]` \| `paths[]`, `crossfadeSeconds?`, `targetPath?` | Audio-Dokument |
| `audio_convert` | `documentId` \| `path`, `format` (mp3/wav), `sampleRate?`, `channels?`, `bitrateKbps?`, `normalize?`, `targetPath?` | Audio-Dokument |

### Als Parameter, nicht als eigene Tools

`gain` (laut/leiser), `fadeInSeconds`/`fadeOutSeconds`, `normalize`
(Loudness-Normalisierung) gehören als Optionen in trim/mix/convert —
eigenständige Tools würden die Surface aufblasen, ohne eine eigene
Entscheidung des LLM abzufragen.

### Bewusst erst v2

- `audio_edit_transcript` (Schneiden über das Transkript, „Text
  löschen → Audio löschen") — braucht `detail:"segments"` +
  Wort-Alignment (hängt an der v1.1-Story aus hotblack §12).
- Filler-Word-Removal, Silence-Split, Stems/Separation, Auto-Ducking
  (braucht Pegel-Analyse — `duckOverlay` in `audio_mix` ist der
  pragmatische ffmpeg-nahe Ersatz: automatische Absenkung unter
  Sprachpausen per Sidechain-Compressor, ein Parameter).

---

## 4. Architektur

```
audio_*-Edit-Tools (dünne Wrapper, tools/hotblack/, Schema A Familie)
        │
        ▼
AudioManipulationService (brain)  ← analog ImageManipulationService
        │   trim / mix / concat / convert / info
        ▼
FfmpegAudioEditor (ProcessBuilder: ffmpeg/ffprobe, Argument-Liste,
                   Tempfiles, Exit-Code + stderr → typisierte Fehler)
        │
        ▼
DocumentService (read + createOrReplaceBinary, Versioning bei targetPath=path)
```

- **Kein `AiAudioModelProvider`.** Das ist keine Modell-Infrastruktur:
  lokal, deterministisch, kostenlos. Wie `image_*` (ImageIO) ist das
  reine Medienverarbeitung — Hotblack-Service, Quota-Gate und
  Call-Tracker bleiben außen vor (keine Provider-Kosten). Nur eine
  Duration-Cap gegen Ressourcen-Missbrauch (z.B. 3 h Quellmaterial).
- **ffmpeg ist die eine Engine** (Präzenz-Whisper-Prinzip: eine
  Engine-Wrapper-Klasse, viele Konsumenten). `ffprobe` liefert die
  `audio_info`-Daten und die Validierung.
- **Dokument-IO** wie bei den `image_*`-Tools: `path` primär,
  `documentId` als Alternative (genau eines Pflicht — Familien-
  Konsistenz zu `audio_transcribe`). `targetPath` optional; fehlt es
  oder ist es gleich `path`, überschreibt der Call und das Versioning
  archiviert. Ergebnis-Mime wird wie gehabt gesniffed
  (`AudioMimeTypeSniffer`).
- **Sprache:** kein Parameter nötig — Edit-Tools sind sprachfrei
  (außer `audio_edit_transcript` v2).
- **Response-Shape** analog `ImageOpResult`: `{path, mimeType,
  sizeBytes, durationSeconds, …}` plus typisierte Fehler-Map
  (`invalid_choice` (ungültiger Zeitbereich), `unsupported_format`,
  `audio_too_long`, `provider_error` → hier `ffmpeg_error`,
  `disabled`).

---

## 5. Tool-Surface-Abwägung

| Option | Pro | Contra |
|---|---|---|
| **A: eigene Tools** (`audio_trim`, `audio_mix`, …) | robuste LLM-Auswahl, klare Descriptions, image-Präzedenz | +4–5 Tools auf der Surface |
| **B: ein `audio_edit` mit `operation`-Enum** | spart Surface | parametrisch überladen, eine Description für fünf Jobs, schlechtere Trefferquote |

**Empfehlung: Option A.** Die Familie bleibt mit 4+5 = 9 Tools unter
jedem relevanten Budget; falls die Surface je eng wird, sind
`audio_info` und `audio_convert` die natürlichen Kandidaten für
`primary: false` (der Demotions-Mechanismus existiert). Ein
`audio_mix`-Parameter `duckOverlay` ersetzt das eigene
`audio_duck`-Tool.

---

## 6. Bewusste Grenzen

- **Keine DAW:** Mehrspur-Timeline, EQ/Reverb/Mastering, Recording,
  MIDI. Vance ist kein Audio-Editor; die Tools machen grobe
  Werkstattarbeit für Inhalte, nicht Produktionstechnik.
- **Kein Streaming-/Realtime-Edit.**
- **Keine Stems/Separation** (Sprache/Musik trennen) — das ist ein
  Modell-Job (v2, ggf. als Provider-Operation, nicht als ffmpeg-Op).
- **Transcript-Editing v2** (siehe §3).

---

## 7. Aufwand & Reihenfolge

| Schritt | Inhalt | Aufwand |
|---|---|---|
| 1 | `AudioManipulationService` + `FfmpegAudioEditor` (info, trim) | Kern; Teststrategie ist der größte Posten (Golden-Tests mit generierten Tönen statt Fixtures) |
| 2 | `audio_mix` (Gain, Position, Ducking, Fade) | mittel |
| 3 | `audio_concat`, `audio_convert` | klein (Variationen desselben Wrappers) |
| 4 | Manual-Ergänzung `audio-generation.md` (neuer Abschnitt „Editing"), Spec-Update: hotblack §1 „Kein Audio-Editing" wird auf „kein Editing im Hotblack-Service — Edit-Tools sind lokal" präzisiert | klein |
| 5 | Live-Test optional (kein Provider → kein `manual`-Test nötig; E2E reicht `it`) | klein |

Empfohlene Reihenfolge: **Prio 1 (info, trim, mix)** als ein
Arbeitsschritt, dann Prio 2 bei Bedarf.