# Hotblack — Audio-Analyse (`audio_analyze`) — Planung

> Status: **UMGESETZT** (2026-10-12, Phasen P-A0–P-A3, Commits im
> `repos/vance` + `qa`). Produkt-Wahrheit ist
> `specification/public/hotblack-service.md` (§3.5, §11, §12 P8a);
> dieses Dokument ist Design-Plan und Design-Historie.
>
> Scope: der **Tool-Pfad** aus P8 — Musik/Audio *rein*, Beschreibung *raus*
> („wie ist das Stück?"), als Adapter in der bestehenden `audio_*`-Familie.
> Der zweite P8-Baustein (Audio-Attachments direkt im Chat-Dispatch,
> `ModelCapability.AUDIO_INPUT` + `input_audio` in
> `StandardAiChat.toContentBlock`) ist **bewusst out of scope** und bleibt
> ein eigener Folgeschritt — beide Pfade ergänzen sich, sie ersetzen sich
> nicht (siehe §4.1).

---

## 0. Auslöser

- User-Auftrag (Session): „Schau, ob es bei OpenRouter Modelle gibt, mit denen
  man Musik/Audio *beschreiben* lassen kann — kein STT, sondern Musik rein,
  ‚wie ist das Musikstück' raus. Wir haben ja schon `audio_*`-Tooling. Wenn es
  so einen Modell-Adapter gibt, wäre ein Adapter für Musik genau richtig.
  Erstmal Plan machen."
- Vorarbeit: `specification/public/hotblack-service.md` §11 hat den Pfad
  explizit vorbereitet (AttachmentResolver materialisiert Audio-MIMEs,
  `AudioSource.formatForMime` mappt Wire-Formate, P8 nennt `audio_analyze`).

## 1. Kurzbewertung

**Die Prämisse stimmt.** OpenRouter trägt Audio-Input als eigene
Input-Modalität (`input_modalities` enthält `audio`), getragen über
`POST /api/v1/chat/completions` mit einem
`{type:"input_audio", input_audio:{data:<base64>, format:"mp3"}}`-Content-Block.
Das ist **kein STT-Endpunkt** (`/audio/transcriptions` bleibt „was wird
gesagt"), sondern ein normaler Chat-Call, in dem das Modell über das Audio
freispricht: Genre, Instrumente, Tempo, Stimmung, Struktur, Qualität. Genau
das Muster, das `OpenRouterAudioProvider` für Musik-Generation
(`modalities:["text","audio"]`, stream) schon fährt — nur in die andere
Richtung, und **einfacher**: Text rein+raus, non-streaming, kein
Chunk-Assembly.

**Der Adapter gehört nach Hotblack**, nicht in einen neuen Service: Single-Shot
ohne Tool-Loop (wie Fenchurch/Hotblack-Philosophie), Quota + Ledger +
Setting-Gates gibt es dort pro Modalität, und die `audio_*`-Namensfamilie mit
verb-geführten Schlüsselwörtern ist genau für robuste LLM-Tool-Auswahl gebaut.
`audio_transcribe` („was steht drin") und `audio_analyze` („was ist das")
sind zwei klar getrennte Verben auf derselben Quellen-Pipeline.

**Synergie im Haus:** `audio_music` erzeugt Clips — `audio_analyze` kann sie
im selben Agent-Turn prüfen („klingt das wie angefragt?"). Dasselbe
Generator-und-Kritiker-Muster, das Fenchurch-Images gegen die Vision-Tools
schon haben.

## 2. Modell-Landschaft (Live-Abfrage `GET /api/v1/models`, 2026)

Modelle mit `audio` in `input_modalities`, die *verstehen* statt nur zu
transkribieren (Auswahl, nach Nutzen für Vance sortiert):

| Modell | Familie | Eignung für Musik-Beschreibung |
|---|---|---|
| `google/gemini-3.1-pro-preview`, `gemini-3.8-flash`, `gemini-2.5-pro/flash` | Gemini | **Beste Qualität** — echtes Audio-Verständnis: Genre, Instrumentierung, Tempo, Mood, Song-Struktur. Aber: normale Chat-Modelle → Katalog-Konflikt (§4.2) |
| `mistralai/voxtral-small-24b-2507` | Voxtral | „Speech **and audio** understanding" — auch Nicht-Sprach-Audio; audio-nativ, kein Chat-Zwilling im Vance-Katalog |
| `openai/gpt-audio` | GPT-Audio | Audio rein, freie Analyse möglich; audio-nativ, kein Chat-Zwilling im Vance-Katalog. **Braucht text-first/audio-last** (§3) — `gpt-audio-mini` verweigert die Analyse generell (Spike) |
| `qwen/qwen3.8-omni-flash`, `xiaomi/mimo-v2.6-*`, `nvidia/nemotron-3-nano-omni` | Omni | audio-fähig, zweitreihig — später als Tenant-Docs möglich |

**Kostenmodell:** Audio-Input wird token-mäßig nach Dauer abgerechnet —
Vendor-`usage.cost` kommt in der Response zurück (wie STT). Damit gilt die
bestehende Regel unverändert: Vendor-Cost gewinnt, Katalog nur Fallback.

**Kandidaten für Bundled Model-Docs:** `voxtral-small-24b-2507` und
`gpt-audio` — beide audio-nativ und ohne Chat-Doc-Kollision (§4.2). Gemini
als Analyse-Modell bleibt über den Chat-Pfad (§4.1) erreichbar, sobald der
umgesetzt ist.

## 3. Wire-Format (OpenRouter, live zu verifizieren — Spike P-A0)

```json
POST /api/v1/chat/completions
{
  "model": "mistralai/voxtral-small-24b-2507",
  "messages": [
    { "role": "user", "content": [
      { "type": "text", "text": "<analysis prompt>" },
      { "type": "input_audio", "input_audio": { "data": "<base64>", "format": "mp3" } }
    ]}
  ],
  "stream": false
}
→ { "choices": [{"message": {"content": "<analysis text>"}}],
    "usage": { "cost": 0.00081, "prompt_tokens_details": { "audio_tokens": 8 } } }
```

**Live verifiziert 2026-10-12 (P-A0-Spike, 8-s- und 90-s-Testclip):**

- **Wire-Form bestätigt** — Voxtral (`mp3` + `wav`) und GPT-Audio analysieren
  freisprechend (Genre/Instrumente/Tempo/Mood, auf Deutsch geantwortet, weil
  der Prompt es verlangte). `usage.cost` kommt non-streaming zurück.
- **Block-Reihenfolge ist Vertrag:** GPT-Audio verweigert mit audio-first
  („kann den Inhalt nicht beschreiben"), akzeptiert aber **text-first,
  audio-last**. Voxtral kann beides. Kanonische Reihenfolge im Adapter:
  Text-Block zuerst, Audio-Block danach — Abweichung von der Chat-Attachment-
  Konvention (Attachments vor Frage) und im Provider-Javadoc begründen.
- **GPT-Audio-Mini verweigert die Analyse** grundsätzlich („can't analyze the
  audio clip") trotz empfangener Audio-Tokens — kein Bundled-Doc, Modell
  bleibt außen vor (Erkenntnis aus dem Spike, kein Raten).
- **Der Provider enforced kein Eingangsformat:** Voxtral nahm `format:"xyz"`
  still an und analysierte normal. Der `supportedFormats`-Katalog-Gate auf
  unserer Seite ist damit nicht nur Sauberkeit, sondern die *einzige* echte
  Format-Prüfung.
- **Kein Dauer-Limit am Draht:** Voxtral rechnet ~1 Audio-Token/s (~$0.006/Min),
  GPT-Audio ~10/s (~$0.02/Min); Kontext-Fenster limitieren erst im Stundenbereich.
  90-s-Clip: Voxtral 1,6 s Antwortzeit, GPT-Audio 4,5 s. Das
  `maxDurationSeconds` im Katalog ist unsere eigene Cost-/Payload-Grenze,
  kein Provider-Vertrag. Katalog-Werte: Voxtral `costPerSecond: 0.0001`,
  GPT-Audio `costPerSecond: 0.00032` (Schätzungen; Vendor-Cost gewinnt).
- **Fehler-Shape:** `{error:{message, code}}` mit HTTP-Status — kompatibel
  zum bestehenden Classifier (STT-Pfad).

Spielformate (`wav|mp3|aiff|aac|ogg|flac|m4a|pcm16|pcm24`) werden von
`AudioSource.formatForMime` schon produziert — keine neue Mapping-Tabelle.


## 4. Design-Entscheidungen

### 4.1 Tool-Pfad statt Chat-Dispatch (für diesen Plan)

Zwei Pfade waren in P8 zusammengefasst; wir bauen erst den Tool-Pfad:

- **Tool-Pfad (dieser Plan):** `audio_analyze` in Hotblack. Der Agent steuert —
  funktioniert mit *jedem* Chat-Modell als Engine, hat Quota, Ledger,
  Heartbeat, Gates. Der Analyse-Call geht an ein dediziertes Audio-Modell.
- **Chat-Pfad (später, separater Schritt):** Audio-Attachment im User-Turn →
  `StandardAiChat.toContentBlock` audio-Zweig + `ModelCapability.AUDIO_INPUT`
  (langchain4j `AudioContent`). Damit kann der User im Chat direkt ein
  Gemini-Modell „hören" lassen. Braucht Capability-Flag + Provider-Mapping
  pro ProviderType — mehr Fläche, eigener Nutzen (Inline-Verständnis ohne
  Agent-Loop), kein Quota-/Ledger-Kontext.

Empfehlung: Tool-Pfad zuerst — er ist der geordnete Einstieg ins
Provider-Verständnis (Wire-Form, Gates) und liefert sofort Agent-Value
(auch als Kritiker nach `audio_music`). Der Chat-Pfad kann die hier
gewonnenen Wire-Erkenntnisse direkt weiterverwenden.

### 4.2 Katalog: neuer `kind: au`, nur audio-native Bundled-Docs

Der ModelCatalog keyed Docs als `(providerInstance, modelName)` — **ein Doc
pro Modell-ID pro Scope**. Ein `kind: au`-Doc für `google/gemini-3.8-flash`
kollidiert daher mit einem Chat-Doc derselben ID: sobald Auto-Discovery oder
ein Operator ein Chat-Doc anlegt, überschreibt es das Bundled-au-Doc und der
Alias verliert still sein Modell.

Konsequenz:

- **Bundled au-Docs nur für audio-native Modelle ohne Chat-Zwilling:**
  `openrouter/mistralai/voxtral-small-24b-2507`, `openrouter/openai/gpt-audio`.
  Konfliktfrei, pessimistisch, fail-closed — das ist die
  Vance-Katalog-Philosophie.
- **Kein Capability-Fallback** (`lookupAu` auf Chat-Docs mit AUDIO_INPUT)
  in v1: hieße „ein Doc, zwei Wahrheiten" und weicht die disjunkten
  Lookups auf. Wenn die Analyse-Qualität von Voxtral/gpt-audio nicht reicht,
  ist das ein bewusster, dokumentierter Grund nachzuliefern — oder der
  User nutzt den Chat-Pfad (§4.1) mit Gemini.
- Discriminator wird `chat | image | tts | stt | music | au` — disjunkte
  Lookups `lookupAu`/`listAllAu`, Chat-Picker bleibt sauber
  (`isChatKind` sortiert au-Docs aus).

### 4.3 Ein Interface, vier Operationen, Default-fail

`AiAudioModelProvider` bekommt `analyze(AiAudioConfig, AudioSource, String
prompt) → AnalysisResult` als vierte Default-Methode; Provider, die es nicht
können, behalten den Default → `AiAudioException.unsupportedOperation` →
`invalid_choice`. Exakt das bestehende Muster (§4.1 der Spec), kein neues
Interface.

### 4.4 Sprache: `chat.language`, nicht Prompt-Sprache

Die Analyse ist **user-facing Text** — wie TTS/Lyrics gilt: Antwort-Sprache
defaultet auf `chat.language` (Cascade), überschreibbar per Parameter, nie im
Prompt hartkodiert. Der Analyse-`prompt` selbst ist engine-seitig englisch
(Agent schreibt ihn), die **Ausgabe**-Sprache steuert der Parameter.

### 4.5 Tool-Vertrag in der `audio_*`-Familie

```
audio_analyze:
  documentId  (string, ✓)  — Audio-Dokument im Projekt des Callers;
                            Auflösung wie audio_transcribe (Attachment-Pipeline:
                            Scope-Check, MIME-Allowlist, Size-Caps)
  prompt      (string, ✓)  — Was soll herausgefunden werden ("Describe genre,
                            tempo, instrumentation, mood, structure")
  language    (string, ✗)   — Ausgabe-Sprache; Default chat.language
  path        (string, ✗)   — Analyse zusätzlich als text/markdown-Dokument ablegen
→ { analysis, modelUsed, costUsd, durationMs, analysisPath? }
```

Kein `detail`-Flag, keine Struktur-Schemata in v1 — freier Text ist das
Produkt; Struktur kann später ein Recipe/LightLlm darüberlegen.

### 4.6 Quota/Audit: vierte Modalität `au`

`audio_call_records.modality` → `tts|stt|music|au`. Settings
`ai.hotblack.au.enabled` (Default `true`), `ai.hotblack.daily-au-calls` /
`monthly-au-calls` (Default 0 = unlimited), Cascade wie die Geschwister.
Reserve/Finalize-Muster unverändert; `UsageMeasurement.audio` mit
`CALLER_HOTBLACK`, Kosten: Vendor-`usage.cost` > `costPerSecond`-Schätzung >
unpriced.

## 5. Umfang im Detail

**Provider-Layer (`vance-brain/ai/audio/`):**
- `AnalysisResult` (record: `text`, `costUsd @Nullable`) — Pendant zu `SttResult`.
- `AuModelInfo`: `supportedFormats`, `maxDurationSeconds`,
  `costPerSecond` (Fallback-Schätzung), `timeoutSeconds` — Schwesten-Record
  von `SttModelInfo`.
- `AiAudioModelProvider.analyze(...)` Default-Methode; `AiAudioService`
  um den Dispatch-Zweig ergänzt.
- `OpenRouterAudioProvider.analyze(...)`: chat/completions, `input_audio` +
  Text-Block, non-streaming, `usage.cost` durchreichen; Klassifikation des
  Fehler-Bodies wie STT (Timeouts → `timeout`, 5xx → `provider_error`).

**Katalog:**
- `ModelCatalog`: `isKind(spec, "au")`, `lookupAu`/`listAllAu`,
  `buildAuInfo`.
- Bundled Docs `_vance/model/openrouter/{mistralai/voxtral-small-24b-2507,
  openai/gpt-audio}.yaml` mit `kind: au`, `maxDurationSeconds`,
  `supportedFormats` (nach Spike-Ergebnis), unpriced oder `costPerSecond`
  als Schätzung — live verifiziert wie die anderen Bundled-Docs.
- Alias-Feld `ai.alias.default.au` in `_vance/setting_forms/llm-setup.yaml`,
  `choicesFrom: ai-au-models` (+ `choicesFrom`-Quelle registrieren).

**Service & Tools:**
- `HotblackService.analyze(config, source, prompt, language, …)` — dieselbe
  10-Schritt-Pipeline wie transcribe: Enabled-Gates, Alias-Auflösung,
  Katalog-Gate, Dauer-Gate (`maxDurationSeconds`), Quota-Reserve,
  Heartbeat (Analyse langer Clips dauert), CallRecord, Result.
- Tool `audio_analyze` im Default-Inventar (kein Recipe-Whitelist nötig),
  Response wie §4.5; Fehlermap §3.5 der Spec unverändert übernommen
  (neuer Ast: `audio_too_long` bei Dauer-Limit, `unsupported_format` bei
  Mime außerhalb `supportedFormats`).
- Audio-Quelle über `AudioSource` aus `documentId` — genau der
  `audio_transcribe`-Pfad (AttachmentResolver), kein neuer IO-Zweig.

**Doku:**
- `specification/public/hotblack-service.md`: §3 um 3.6 `audio_analyze`,
  §4 um die Wire-Form, §6 Katalog-Tabelle + `au`, §7/§8 Quota/Settings,
  §12 P8-Teilstatus.
- `agent/subsystems.md` Hotblack-Eintrag ergänzen (Kind `au`,
  Key-Konflikt-Begründung §4.2 — das ist ein Fallstrick, der gehört dahin).
- Manual: neuer Abschnitt in `_vance/manuals/audio-generation.md`
  („Analyzing audio") oder eigenes `audio-analysis.md` — Entscheidung in
  P-A2; Triggers DE+EN für Discovery.
- Prompt-Hooks: die bestehenden „Working with audio"-Blöcke in
  `arthur-prompt.md`/`eddie-prompt.md` und Fords Manual-Liste um eine Zeile
  erweitern.

## 6. Phasen

| Phase | Inhalt | Kriterium |
|-------|--------|-----------|
| **P-A0** | Spike: `input_audio`-Chat-Call per Hand gegen Voxtral + gpt-audio — Formate, `usage.cost`, Dauer-Limit, Fehler-Body | **erledigt** — Wire-Form bestätigt, Bundled-Doc-Felder faktengesetzt (§3) |
| **P-A1** | Provider-Layer + Katalog: `analyze`-Op, `AuModelInfo`, `kind: au`, `lookupAu`, Bundled-Docs, Alias-Feld | **erledigt** — Unit-Tests grün (Body-Shape, Katalog-Pins, Default-fail) |
| **P-A2** | `HotblackService.analyze` + Tool `audio_analyze` + Quota/Settings + Setting-Form + Manual/Hooks | **erledigt** — Unit-Tests grün, `BundledSettingFormsTest` pinnt das Alias-Feld |
| **P-A3** | Live-Test (Erweiterung `OpenRouterAudioLiveTest`: Musik-Generator-Kritiker-Roundtrip `audio_music` → `audio_analyze` mit Kosten-Booking), Spec/`subsystems.md`/readme | **erledigt** — Live 4/4 grün (`VANCE_OPENROUTER_LIVE=1 ./wb qa OpenRouterAudioLiveTest`) |

Jede Phase einzeln baut und committet; `./wb build` als Abschluss-Check.

## 7. Offene Punkte — entschieden im Lauf der Umsetzung

1. **Dauer-Limit:** kein Tool-Contract-Expose und kein pre-call Gate — die
   Dauer des Eingabe-Clips ist vor dem Call nicht bekannt (kein ffprobe im
   Pfad), ein Provider-Limit existiert nicht (§3). `maxDurationSeconds` im
   Katalog bleibt dokumentierte eigene Cost-Grenze; Attachment-Size-Caps
   fangen Payload ab. Ein echtes Dauer-Gate käme mit `audio_info`-Vorlauf
   — bewusst nicht eingebaut.
2. **Base64-Größe:** geklärt im Spike — kein Provider-Limit unterhalb der
   Attachment-Caps (90-s-Clip lief problemlos); Payload-Grenze bleiben die
   Attachment-Size-Caps.
3. **Prompt-Deko:** umgesetzt als `composeAnalysisPrompt` — fester
   Rollen-Block („describe, do not transcribe") + effective-language-Anweisung
   in **einem** User-Content, kein separates System-Field (der Wire hat keine
   System-Rolle nötig; HotblackService komponiert, der Provider bleibt
   Prompt-dumm).
4. **Manual-Pflanzung:** Abschnitt „Analyzing audio" im bestehenden
   `audio-generation.md` — eine Familie, ein Manual, eine Trigger-Fläche;
   kein eigenes Manual.
5. **Chat-Pfad (`AUDIO_INPUT`-Dispatch):** bleibt offen — eigener Plan,
   eigene Phasen (P8b in der Spec). Dieser Plan schließt ihn nicht ab.
