# Fenchurch — Image-Generation als LightLlm-Pattern-Service

> **Implementiert (2026-06-10). Source of truth ist
> `specification/public/fenchurch-service.md`.**
> Diese Planning-Doc bleibt als historischer Design-Trail erhalten —
> Vor-Gespräch-Entscheidungen (Worker vs. Tool, Sync vs. Async, Style-
> Cascade-Cut, Quality-Achse nur über Alias, `kind`-Discriminator
> konservativ, ein-pro-PR-Phasenplan) sind hier dokumentiert, wo sie
> getroffen wurden. Bei Diskrepanz: Spec gewinnt.
>
> **Live verifiziert** gegen Gemini `gemini-2.5-flash-image` (nano-
> banana) via opt-in End-to-End-Test
> `qa/ai-test/.../FenchurchImageGenLiveTest` (Aufruf mit
> `VANCE_FENCHURCH_LIVE=1`). Generierte ein 1.85 MB PNG in 5.6 s,
> Document mit Title/Tags/Headers committed, ImageCallRecord-Audit-
> Zeile geschrieben.
>
> Implementierungs-Status der Phasen: **F1–F5 erledigt**, F5-E2E-Test
> grün. F6 (Bulk-Optimierungen, Per-Account-Quota-Buckets, zentraler
> `ProgressTickerService`, Self-hosted-Provider) ist offen für
> v1.1+.
>
> ---
>
> Ziel: Vance bekommt eine **Bildgenerierungs-Funktion** als
> Service + Tool-Set, nicht als Worker-Engine. Persona ist
> **Fenchurch** (Arthur Dents große Liebe, Hitchhiker's Guide Buch 4
> — intuition, kreative Bilder). Architektur folgt dem
> LightLlm-Pattern: kein Process-Spawn, kein Lane-Lock, kein eigener
> ThinkProcess-Lifecycle. Der Aufruf ist **synchron** und blockiert
> den Caller-Process während der Image-Provider rechnet.
>
> Fenchurch ist ein **System** aus vier zusammenarbeitenden Bausteinen:
>
> - **`FenchurchService`** (im `vance-brain`): nimmt Tool-Calls
>   entgegen, baut den effektiven Prompt aus Style-Cascade +
>   Worker-Prompt, ruft den `AiImageService` mit
>   `ImageDestinationStream`, schreibt das Resultat via
>   `DocumentService` ins Project-Scope, gibt synchron den Document-Pfad
>   zurück. Schickt während der Wartezeit Heartbeat-Updates über den
>   bestehenden `PROCESS_PROGRESS`-Side-Channel.
> - **`AiImageService` + `AiImageModelProvider`** (Provider-Plug-In-
>   Pattern, parallel zu `AiModelService` für Chat): dispatched per
>   `ProviderType` an konkrete Provider (`OpenAiImageProvider`,
>   `GeminiImageProvider`). Provider schreiben Bytes + Metadata in den
>   `ImageDestinationStream` und kennen das `DocumentDocument`-Datenmodell
>   nicht.
> - **`ImageDestinationStream`** (im `vance-shared`): kapselt den
>   Schreibpfad. Akkumuliert Bytes via `OutputStream`-API + setzt
>   Metadaten (`mimeType`, `model`, `revisedPrompt`, `seed`,
>   `durationMs`). Beim `close()` ruft eine konkrete Implementierung
>   (`DocumentImageDestinationStream`) `DocumentService.create/update`
>   auf — Provider sehen davon nichts.
> - **Recipe `image-title`** (`internal: true`): Config-Profil für
>   `LightLlmService`, das aus dem Worker-Prompt einen kurzen
>   Title + Slug für den Filenamen generiert. Eigenständig
>   nutzbar von anderen Services (z.B. spätere Image-Editor-
>   Vorschläge), deswegen als Recipe.
>
> Architektur-Begründung: Bildgenerierung ist ein **Single-Shot-
> Provider-Call** ohne Multi-Turn-Reasoning. Eine Worker-Engine mit
> eigener `ThinkProcessDocument`-Lifecycle, `pendingMessages`-Inbox,
> Lane-Lock und `drainPending`-Schleife wäre Overkill. Discovery,
> Follow-Up und Fook sind dasselbe Muster — eine Klasse von Services,
> kein zoo aus Sonderlösungen.
>
> Persona `Fenchurch` lebt im Engine-Catalogue (`engines.md`) im
> **Service-Block** (analog Agrajag), nicht im Engine-Block. Der
> Tool-Name ist trotzdem **generisch** (`image_generate` statt
> `fenchurch_generate`) — analog `doc_create_text`, `web_fetch`,
> `manual_read`. Der Persona-Name lebt in Logs, Manuals und der
> Discovery-Ausgabe, nicht in der LLM-Tool-Signatur.

## 1. Designentscheidungen (geklärt im Vor-Gespräch)

| Frage | Entscheidung |
|-------|--------------|
| Worker oder Tool? | **Tool-Set** (`image_generate` + 3 Style-Tools). Kein eigener Engine-Java-Klasse, kein Process-Spawn, kein Lane-Lock. |
| Sync oder Async? | **Sync**. Vision-Feedback-Loops und Multi-Step-Pipelines (Bild → Caption → Inbox) brauchen das Bild im selben Turn. Async würde die Sequenz aufbrechen. |
| Timeout | **360 s Default**, per Setting `ai.fenchurch.timeout` überschreibbar, pro-Alias-Profile in `ai-models.yaml` (`default:image` 90 s, `default:image-high` 360 s). HTTP-Client-Timeouts explizit hochziehen. |
| Heartbeats | Inline im `FenchurchService` via `ScheduledExecutorService`, Intervall aus Setting `ai.fenchurch.heartbeat_interval_sec` (Default 30 s). Zentraler `ProgressTickerService` ist eine spätere Refactor-Story, sobald zweiter Konsument auftaucht. |
| Provider-Interface | Eigenes `AiImageModelProvider`-Interface parallel zu `AiModelProvider` (Chat). Eigenes `AiImageService` für Dispatch. Image-Modelle haben anderen Input/Output-Vertrag — Vereinheitlichung würde beide Seiten verwässern. |
| Modell-Aliase | **`default:image`** (schnell, günstig, Default) + **`default:image-high`** (Qualität). Bundled-Defaults: `default:image` → `gemini:gemini-2.5-flash-image` (nano-banana), `default:image-high` → `openai:gpt-image-1`. Tenant kann beides überschreiben. Quality-Achse ausschließlich über Alias, **kein** Tool-Parameter `quality`. |
| `ai-models.yaml`-Discriminator | **Konservativ:** `kind: chat \| image` einführen. Default ist `chat` (für Backwards-Compat). Embedding bleibt vorerst extern (eigene Refactor-Story `planning/ai-models-yaml-unify-embedding.md` falls jemals nötig). |
| Modul-Layout | `vance-brain/src/main/java/de/mhus/vance/brain/ai/image/{openai,gemini}/` — eigenes Sub-Package, sauber getrennt von Chat-Providern. |
| `ImageDestinationStream`-Metadaten | Werden ins `DocumentDocument.headers`-Map und `DocumentDocument.title` geschrieben. Kein EXIF, keine Sidecar-Files. `DocumentDocument` hat alles, was wir brauchen (`mimeType`, `title`, `name`, `headers`, `tags`, `storageId`). |
| Default-Pfad | `images/<uuid>-<slug>.png`. **Kein** Session-Lifecycle — SessionId nicht im Pfad, weil Bilder die Session überleben sollen. Slug kommt aus dem via `LightLlmService` generierten Title (normalisiert). |
| Title-Generation | Per Default **an** — `LightLlmService` mit Recipe `image-title` (`internal: true`) generiert kurzen Title aus Prompt, ~2-5 Worte. Setting `ai.fenchurch.auto_title_from_prompt` (Default `true`) zum Abschalten. Bei `false` oder wenn Caller `title`-Param explizit setzt: kein zusätzlicher LLM-Call. |
| Style-Cascade | **Konkatenativ** über Tenant → User (`_user_<login>`) → Project → Session. Jeder Scope schreibt seinen `ai.fenchurch.style_prefix`-String, alle aktiven Layer werden im merged Prompt mit `, ` joined. Escape-Hatch: `__none__` als Wert in einem Scope unterdrückt alle äußeren Layer. |
| Style-Layer setzen | Drei Wege parallel: (1) Setting-Form `_vance/setting_forms/fenchurch-style.yaml` für Workspace/User/Project-Editor, (2) Tool `image_style_set(prefix, scope?)` für den LLM, (3) Tool `image_style_get()` (nur eigener Layer) + `image_style_prompt()` (merged effektiv) für Introspektion. Default-Scope von `image_style_set` ist `session`. |
| LLM darf `image_style_set` rufen? | **Ja, aber Permission-gegated.** Begründung: User-Wunsch "alle Bilder mittelalterlich" soll der LLM direkt umsetzen können — Self-Service-UX. Schutz gegen ungewollten Spillover: Default-Scope `session` (verschwindet mit der Session). `project`/`user`/`tenant` brauchen Permission-Check im `SettingService` über das normale Permission-Modell. LLM ohne entsprechende Permission bekommt `{error: "permission_denied", message: "..."}` — Engine-Manual erklärt dem LLM, dass er bei Permission-Denied entweder den User fragen oder auf `session`-Scope ausweichen soll. |
| Quota-Tracking | Eigener `ImageCallTracker` für v1, parallel zu `LlmCallTracker`. Settings `ai.fenchurch.daily_images`, `ai.fenchurch.monthly_images`. Cascade Account → Projekt → Team → Tenant analog zu Token-Quotas. Generischer `AiCallTracker` ist eine separate Refactor-Story. |
| Tool-Verfügbarkeit | `image_generate` + Style-Tools im Default-Tool-Inventar — jede Engine kann Bilder erzeugen. **Kein** engine-spezifisches Gating in v1. |
| Edit / Variation / Bulk | **Out of scope v1.** `image_edit` / `image_variation` als spätere Tools, Bulk-Bild-Pipelines via Marvin-Plan mit N WORKER-Children. Keine Vorab-API-Abstraktion. |
| LLM-Prompt-Refinement | **Off in v1.** Kein zweiter LLM-Call zwischen Worker-Prompt und Image-Provider. Setting `ai.fenchurch.refine_prompts` (Default `false`) als opt-in für später. |

## 2. Bestand (vor Implementierung)

Heute existiert keine Image-Generierung in Vance. Verwandte
Bausteine, die wir nutzen oder erweitern:

- **`AiModelService` / `AiModelProvider`**
  (`vance-brain/.../ai/`): Chat-Provider-Dispatch mit
  `ProviderType`-Map, Bean-Auto-Discovery, Wire-Name-Lookup. **Pattern
  bleibt**, wird für Images parallel kopiert (`AiImageService` +
  `AiImageModelProvider`).
- **`AiModelResolver`** (`vance-brain/.../ai/`): löst Aliase
  `default:fast` → `<provider>:<model>` via Setting-Cascade
  `ai.alias.<namespace>.<key>` auf. **Wird unverändert nachgenutzt**
  für `default:image` und `default:image-high`. Alias-Cascade
  funktioniert für beliebige Keys, der Resolver kennt keine
  Image-Sonderlogik.
- **`ai-models.yaml`** (Bundled in
  `vance-brain/src/main/resources/vance-defaults/_vance/`,
  Cascade Project → `_vance` → Bundled, deep merge per
  `<provider>:<model>`). **Wird erweitert** um `kind: chat | image`
  und um image-spezifische Felder (`supportedAspectRatios`,
  `costPerImage`, `maxPromptChars`). Bestehende Einträge brauchen
  kein `kind`-Feld (Default `chat`).
- **`LightLlmService`**
  (`specification/public/light-llm-service.md`): Single-Shot LLM-Call-
  Helper mit Recipe als Config-Profil. Fenchurch ist ein neuer
  Konsument (für Title-Generation via Recipe `image-title`)
  neben Discovery (`how_do_i`), Follow-Up, Fook.
- **Recipe-System** (`specification/public/recipes.md`): Recipes mit
  `internal: true` werden vom Standard-Selektor ignoriert und
  ausschließlich von `LightLlmService` konsumiert. Recipe
  `image-title` ist `internal: true` (gleiches Muster wie
  `fook`, `how-do-i`, `follow-up`).
- **`DocumentService` + `DocumentDocument`**
  (`vance-shared/.../document/`): persistiert Dokumente mit
  `mimeType`, `title`, `name`, `headers: Map<String, String>`,
  `tags: List<String>`, `storageId` (für out-of-band-Bytes via
  `StorageService`), `inlineText` (für kleine Text-Docs).
  **Wird unverändert genutzt** — `ImageDestinationStream` mapped
  alles aufs Bestehende.
- **`StorageService`** (`vance-shared/.../storage/`): out-of-band
  Byte-Storage mit `storageId`. Image-Bytes landen dort. **Keine
  Änderungen nötig.**
- **`PROCESS_PROGRESS`-Side-Channel**
  (`specification/public/user-progress-channel.md`): drei Varianten
  `metrics` / `plan` / `status`, flüchtig (nicht in
  Conversation-History). Fenchurch nutzt `status`-Variante für
  Heartbeats während Provider-Call. **Keine Änderungen am Channel.**
- **`SettingService`** + Scope-Cascade
  (`specification/public/settings-system.md`): bestehend, wird genutzt
  für `ai.fenchurch.style_prefix`-Layer und alle anderen
  Fenchurch-Settings. Cross-Scope-Read (Session+Project+User+Tenant)
  ist Standard-Funktion.
- **Tool-Inventory** (`ToolInventoryService` /
  Default-Recipe-Tools): `image_generate`, `image_style_set`,
  `image_style_get`, `image_style_prompt` werden ins
  Default-Inventar aufgenommen — jede Engine bekommt sie.

## 3. Zielarchitektur

```
┌─ Quell-Tenant (User-Projekt, Session läuft) ──────────────────┐
│                                                                │
│  Engine X (Arthur, Eddie, Marvin, …)                           │
│       │                                                        │
│       │ image_generate({prompt, path?, title?, aspectRatio?})  │
│       ▼                                                        │
│  FenchurchImageGenerateTool                                    │
│       │                                                        │
└───────┼────────────────────────────────────────────────────────┘
        │
        ▼
┌─ FenchurchService (per Pod, vance-brain) ──────────────────────┐
│                                                                │
│  1. Style-Cascade-Read aus SettingService                      │
│     → mergedStylePrefix (Tenant + User + Project + Session)    │
│                                                                │
│  2. Title-Generation (wenn auto_title=true und kein title-     │
│     Param): LightLlmService.callForJson(                       │
│       recipe="image-title", pebbleVars={prompt})               │
│     → {title, slug}                                            │
│                                                                │
│  3. Path-Resolution                                            │
│     - param.path gegeben → diesen Pfad nehmen                  │
│     - sonst → "images/<uuid>-<slug>.png"                       │
│                                                                │
│  4. Effektiv-Prompt zusammensetzen                             │
│     "<mergedStylePrefix>\n\n<worker_prompt>"                   │
│                                                                │
│  5. AiImageService.generate(                                   │
│       config={alias, aspectRatio},                             │
│       prompt=effektivPrompt,                                   │
│       destination=new DocumentImageDestinationStream(          │
│           tenantId, projectId, path, title))                   │
│                                                                │
│     ┌── parallel: Heartbeat-Ticker ──┐                         │
│     │ alle N s: PROCESS_PROGRESS    │                         │
│     │ status "Generiere Bild ..."   │                         │
│     │ stoppt im finally             │                         │
│     └────────────────────────────────┘                         │
│                                                                │
│  6. ImageCallTracker.recordCall(scope, model, cost, outcome)   │
│                                                                │
│  7. return ToolResult {                                        │
│       path, mimeType, sizeBytes, modelUsed, durationMs }       │
│                                                                │
└────────────────────────────────────────────────────────────────┘
        │
        ▼
┌─ AiImageService (vance-brain) ─────────────────────────────────┐
│  - alias resolven via AiModelResolver                          │
│  - provider-bean per ProviderType lookup                       │
│  - provider.generate(config, prompt, destinationStream)        │
│      → schreibt Bytes + Metadata in den Stream                 │
│  - stream.close() → DocumentImageDestinationStream             │
│    ruft DocumentService.create/update mit allem zusammen       │
└────────────────────────────────────────────────────────────────┘
        │
        ▼
┌─ DocumentService (vance-shared) ───────────────────────────────┐
│  schreibt DocumentDocument:                                    │
│    path: "images/<uuid>-<slug>.png"                            │
│    name: "<uuid>-<slug>.png"                                   │
│    title: "Eine Katze auf dem Mond"                            │
│    mimeType: "image/png"                                       │
│    tags: ["image", "ai-generated", "fenchurch"]                │
│    headers:                                                    │
│      model: "openai:gpt-image-1"                               │
│      revisedPrompt: "..."                                      │
│      seed: "42"                                                │
│      durationMs: "18432"                                       │
│      stylePrefix: "<merged>"   ← für Debug/Reproducibility     │
│    storageId: "<bytes in StorageService>"                      │
└────────────────────────────────────────────────────────────────┘
```

## 4. Komponenten

### 4.1 Tool `image_generate`

- Im Default-Tool-Inventory, alle Engines.
- Parameter:
  ```json
  {
    "prompt": "string (required, freier Text)",
    "path": "string (optional, Document-Pfad — überschreibt vorhandenes Doc)",
    "title": "string (optional, override für auto-Title-Generation)",
    "aspectRatio": "1:1" | "16:9" | "9:16" | "4:3" | "3:4"   // optional, default "1:1"
  }
  ```
- Rückgabe (synchron, nach Provider-Call):
  ```json
  {
    "path": "images/a3f8.../a3f8-katze-mond.png",
    "mimeType": "image/png",
    "sizeBytes": 524288,
    "modelUsed": "openai:gpt-image-1",
    "durationMs": 18432
  }
  ```
- Fehler-Rückgabe:
  ```json
  {
    "error": "timeout" | "content_policy" | "quota_exceeded" | "provider_error" | "cancelled",
    "message": "string (LLM-lesbar)",
    "retryable": true | false
  }
  ```
- Prompt-Längen-Limit: aus `ai-models.yaml` (`maxPromptChars` pro
  Image-Modell, Default 1000). Bei Überschreitung: harter Fehler
  mit Hint, kein silent truncate.
- Path-Validation: nur relative Pfade innerhalb des Project-Scopes,
  muss auf `.png|.jpg|.jpeg|.webp` enden. Validation übernimmt
  `DocumentService` (bestehende Mechanik).

### 4.2 Tools `image_style_*`

**`image_style_set(prefix, scope?)`** — schreibt
`ai.fenchurch.style_prefix` in den angegebenen Scope.

- Parameter:
  ```json
  {
    "prefix": "string (freier Text, max 500 Zeichen)",
    "scope": "session" | "project" | "user" | "tenant"   // optional, default "session"
  }
  ```
- Permissions: greift in `SettingService` über das normale
  Permission-Modell. Wenn der ausführende User keine Tenant-
  Schreibrechte hat, fail-fast mit `{error: "permission_denied"}`.
- `prefix == "__none__"` ist ein Sentinel: der Scope wird mit
  diesem Marker beschrieben; die Merge-Logik unterdrückt damit alle
  weiteren äußeren Layer.
- Rückgabe: `{scope, prefix}`.

**`image_style_get()`** — liest nur den **eigenen Layer** (Session,
bzw. den durch den ausführenden Process gehaltenen).

- Keine Parameter.
- Rückgabe: `{scope: "session", prefix: "..."}` oder `{prefix: null}`
  wenn nicht gesetzt.

**`image_style_prompt()`** — liest den merged Effektiv-Prompt aus
allen Cascade-Layern.

- Keine Parameter.
- Rückgabe:
  ```json
  {
    "merged": "clean, professional, watercolor, medieval manuscript, transparent background",
    "layers": [
      {"scope": "tenant",  "prefix": "clean, professional"},
      {"scope": "user",    "prefix": "watercolor"},
      {"scope": "project", "prefix": "medieval manuscript"},
      {"scope": "session", "prefix": "transparent background"}
    ]
  }
  ```
- Bei `__none__`-Marker in einem Scope: das `layers`-Array endet bei
  diesem Scope, `merged` enthält nur die inneren Layer.

### 4.3 `FenchurchService`

- Datenhoheit: keine eigene MongoDB-Collection. Ruft
  `DocumentService` (für Bild-Schreiben), `SettingService` (für
  Style-Cascade + Quota-Settings), `AiImageService` (für
  Provider-Call), `LightLlmService` (für Title-Generation),
  `ImageCallTracker` (für Quota).
- Methode: `ImageGenerationResult generate(GenerateImageRequest)`
  — synchron, wirft `FenchurchException` bei Provider-Fehlern /
  Timeouts / Quota-Verletzungen.
- Heartbeat-Ticker: `ScheduledExecutorService` (single-thread per
  Service-Instanz), Tick alle `ai.fenchurch.heartbeat_interval_sec`,
  pusht `PROCESS_PROGRESS` mit `status: "Generiere Bild (default:image-high) … 1:30 verstrichen"`
  inkl. verstrichene Zeit. Im `finally`-Block wird der Ticker
  cancelled.
- Cancel-Pfad: `Future.cancel(true)` auf den Provider-Call wenn
  der Caller-Process suspended oder das Timeout erreicht wird.
  Keine Refund-Logik — Provider-Call ist beim Anbieter im Flight
  und zählt gegen die Quota.

### 4.4 `AiImageModelProvider` + `AiImageService`

Parallel zum bestehenden `AiModelProvider` / `AiModelService`.

```java
public interface AiImageModelProvider {
    ProviderType getType();
    default String getName() { return getType().wireName(); }
    void generate(AiImageConfig config, String prompt, ImageDestinationStream destination);
}
```

```java
@Service
public class AiImageService {
    private final Map<ProviderType, AiImageModelProvider> providers;

    public void generate(AiImageConfig config, String prompt, ImageDestinationStream destination) {
        ProviderType type = ProviderType.requireWireName(config.provider());
        AiImageModelProvider provider = providers.get(type);
        if (provider == null) throw new AiChatException(...);
        provider.generate(config, prompt, destination);
    }
}
```

`AiImageConfig`-Record trägt:
- `provider` (wire-name, z.B. `openai`)
- `model` (z.B. `gpt-image-1`)
- `apiKey` (aus Credential-Cascade resolved)
- `aspectRatio` (`1:1`, `16:9`, …)
- `timeoutSeconds` (aus `ai-models.yaml`, mit Setting-Override)

Provider-Implementierungen für v1:
- `OpenAiImageProvider` (`vance-brain/.../ai/image/openai/`)
- `GeminiImageProvider` (`vance-brain/.../ai/image/gemini/`)

Beide:
1. Bauen Provider-spezifischen Request (OpenAI: `/v1/images/generations`, Gemini: `models.generateContent` mit `responseModalities`).
2. Senden Request mit `timeoutSeconds`.
3. Provider liefert URL oder base64. Bei URL: GET die Bytes nach. Bei base64: dekodieren.
4. `destination.setMimeType("image/png")`, `destination.setMetadata("model", "<provider>:<model>")`, `destination.setMetadata("revisedPrompt", …)`, `destination.write(bytes)`, `destination.close()`.

### 4.5 `ImageDestinationStream`

Im `vance-shared/.../document/`, kapselt den Schreibpfad.

```java
public abstract class ImageDestinationStream extends OutputStream {
    public abstract void setMimeType(String mime);
    public abstract void setTitle(@Nullable String title);
    public abstract void setMetadata(String key, String value);
    public abstract void setAltText(@Nullable String altText);
    @Override public abstract void close();   // commit
}
```

Konkrete Implementierung im `vance-brain` (weil sie
`DocumentService` braucht):

```java
public class DocumentImageDestinationStream extends ImageDestinationStream {
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private final Map<String, String> headers = new LinkedHashMap<>();
    private String mimeType = "image/png";
    private @Nullable String title;
    private final String tenantId;
    private final String projectId;
    private final String path;
    private final DocumentService documentService;

    @Override public void write(int b) { buffer.write(b); }
    @Override public void write(byte[] b, int off, int len) { buffer.write(b, off, len); }
    @Override public void setMimeType(String mime) { this.mimeType = mime; }
    @Override public void setTitle(@Nullable String title) { this.title = title; }
    @Override public void setMetadata(String key, String value) { headers.put(key, value); }
    @Override public void setAltText(@Nullable String altText) { headers.put("altText", altText); }

    @Override
    public void close() {
        documentService.createOrReplaceBinary(
            tenantId, projectId, path,
            buffer.toByteArray(),
            mimeType,
            title,
            List.of("image", "ai-generated", "fenchurch"),
            headers);
    }
}
```

`DocumentService.createOrReplaceBinary(...)` ist eine neue
Convenience-Methode (oder existiert schon analog für andere binäre
Documents — beim Implementieren prüfen).

### 4.6 Recipe `image-title`

In `vance-brain/src/main/resources/recipes/image-title.yaml`:

```yaml
name: image-title
engine: jeltz
internal: true
description: Generates a short title + slug from an image prompt.
params:
  model: default:fast
promptPrefix: |
  Generate a short title (2-5 words) for an image with this prompt:

  {{ prompt }}

  Return JSON: {"title": "...", "slug": "..."}
  - title: human-readable, Title Case
  - slug: lowercase, kebab-case, ASCII only, max 30 chars
outputSchema:
  type: object
  required: [title, slug]
  properties:
    title: { type: string, minLength: 1, maxLength: 80 }
    slug:  { type: string, pattern: "^[a-z0-9-]{1,30}$" }
```

Aufruf: `lightLlmService.callForJson("image-title", Map.of("prompt", workerPrompt), TitleResult.class)`.

### 4.7 Engine-Manual `manuals/image-generation.md`

Im `vance-brain/src/main/resources/vance-defaults/manuals/`,
bundle-mäßig pro Tenant überschreibbar. Inhalt:

- Wann das Tool nutzen (User fragt nach Bild / Illustration / Diagramm).
- Tool-Vertrag (Parameter, Rückgabe, Fehler).
- Style-Layer-Modell (Cascade, `image_style_set`/`get`/`prompt`).
- Aspect-Ratio-Empfehlung (1:1 für Avatare, 16:9 für Banner, …).
- Anti-Patterns (keine PII in Prompts, keine Marken-/Logo-Reproduktion, kein Style im Worker-Prompt wenn Style-Layer aktiv).
- Hinweis: pro Bild ~5 s bis 5 min Wartezeit, also nicht Bulk-Loop.
- Discovery-tauglich (`how_do_i('Bild erzeugen')` findet das Manual).

Hook-Konvention im Arthur-/Eddie-/Marvin-Engine-Prompt:

```
When the user asks for an image, illustration, or diagram, call
`manual_read('image-generation')` before generating.
```

### 4.8 Settings + Setting-Form

Settings im `ai.fenchurch.*`-Namespace:

| Setting | Type | Default | Scope-Cascade |
|---------|------|---------|---------------|
| `ai.fenchurch.enabled` | Boolean | `true` | Tenant → System |
| `ai.fenchurch.timeout` | Number (s) | `360` | Project → User → Tenant |
| `ai.fenchurch.default_aspect_ratio` | String | `"1:1"` | Project → User → Tenant |
| `ai.fenchurch.heartbeat_interval_sec` | Number | `30` | Tenant |
| `ai.fenchurch.daily_images` | Number | unlimited | Account → Project → Team → Tenant |
| `ai.fenchurch.monthly_images` | Number | unlimited | Account → Project → Team → Tenant |
| `ai.fenchurch.auto_title_from_prompt` | Boolean | `true` | Project → User → Tenant |
| `ai.fenchurch.refine_prompts` | Boolean | `false` | Project → User → Tenant (v1 placeholder) |
| `ai.fenchurch.style_prefix` | String | `""` | Session → Project → User → Tenant (**konkatenativ**) |

Setting-Form `_vance/setting_forms/fenchurch.yaml` für den
Workspace-/User-/Project-Editor mit Feldern für die relevanten
Settings (nicht alle — `heartbeat_interval` z.B. eher als Tenant-
Admin-only sichtbar).

Separate Setting-Form `_vance/setting_forms/fenchurch-style.yaml`
nur für `style_prefix` — wird in jedem Scope-Editor (Session-Settings,
Project-Settings, User-Memory-Editor) angeboten, damit der User
schnell den Style-Layer für den aktuellen Scope tippen kann.

### 4.9 `ai-models.yaml`-Erweiterung

Neuer optionaler Top-Level-Key pro Modell: `kind: chat | image`.
Default `chat` für Backwards-Compat. Image-spezifische Felder
(nur bei `kind: image` ausgewertet):

```yaml
openai:
  gpt-image-1:
    kind: image
    timeoutSeconds: 360
    supportedAspectRatios: ["1:1", "16:9", "9:16", "4:3", "3:4"]
    costPerImage: { standard: 0.04, hd: 0.08 }   # USD
    maxPromptChars: 4000
  gpt-4o:                                        # bestehender Chat-Eintrag
    contextWindowTokens: 128000
    defaultMaxOutputTokens: 16384
    # kein kind: → default chat
gemini:
  gemini-2.5-flash-image:
    kind: image
    timeoutSeconds: 90
    supportedAspectRatios: ["1:1", "16:9", "9:16", "4:3", "3:4"]
    costPerImage: { standard: 0.005 }
    maxPromptChars: 480
  imagen-3.0-generate-002:
    kind: image
    timeoutSeconds: 360
    supportedAspectRatios: ["1:1", "16:9", "9:16", "4:3", "3:4"]
    costPerImage: { standard: 0.04 }
    maxPromptChars: 480
```

Bundled-Alias-Defaults (im Tenant-`_vance`-Defaults):

```yaml
ai.alias.default.image:       gemini:gemini-2.5-flash-image
ai.alias.default.image-high:  openai:gpt-image-1
```

### 4.10 Quota — `ImageCallTracker`

Parallel zu `LlmCallTracker`. MongoDB-Collection
`image_call_records` mit `tenantId`, `accountId`, `projectId`,
`modelUsed`, `costCents`, `outcome`, `at`. Aggregations-Queries
für daily/monthly-Bucket.

Settings cascade Account → Projekt → Team → Tenant. Bei
Überschreitung: Hard-Fail mit `{error: "quota_exceeded"}`, **kein**
automatischer Downgrade auf billigeres Modell. Setting
`ai.fenchurch.downgrade_on_quota` als Refactor-Story für später,
nicht v1.

Metriken (Micrometer): `vance.fenchurch.calls` mit
Tags `outcome` (`success`/`timeout`/`content_policy`/`quota_exceeded`/`provider_error`/`cancelled`),
`model` (alias-name, z.B. `default:image-high`).

## 5. Implementierungs-Reihenfolge

Eine PR pro Schritt, jeweils mit Unit-Tests.

### Phase 1 — Provider-Abstraktion (kein User-Facing Feature)

1. **`AiImageModelProvider`-Interface** + `AiImageService` + `AiImageConfig`-Record in `vance-brain/.../ai/`.
2. **`ImageDestinationStream`** abstract class in `vance-shared/.../document/`. Reine API, keine Implementierung.
3. **`DocumentService.createOrReplaceBinary(...)`** — Convenience-Methode (oder prüfen, ob es das schon gibt).
4. **`DocumentImageDestinationStream`** in `vance-brain/.../document/` (oder `vance-brain/.../fenchurch/`).
5. **`ai-models.yaml`**: `kind`-Diskriminator + Image-Modell-Felder in `ModelCatalog` parsen. Bestehende Chat-Modelle bleiben ohne `kind` und werden als `chat` behandelt.

### Phase 2 — Provider-Implementierungen

6. **`OpenAiImageProvider`** in `vance-brain/.../ai/image/openai/`. Test mit Mock-HTTP (oder Recording).
7. **`GeminiImageProvider`** in `vance-brain/.../ai/image/gemini/`. Test mit Mock-HTTP.

### Phase 3 — Service + Tools

8. **`FenchurchService`** mit Style-Cascade-Merging, Title-Generation-Hook, Provider-Dispatch, Heartbeat-Ticker, Cancel-Pfad.
9. **`ImageCallTracker`** + `image_call_records`-Collection + Quota-Check im Service.
10. **Recipe `image-title`** + Bundled-Defaults. Smoke-Test mit `LightLlmService`.
11. **Tools `image_generate`, `image_style_set`, `image_style_get`, `image_style_prompt`** im Default-Tool-Inventar.

### Phase 4 — UX + Discovery

12. **Setting-Forms** `fenchurch.yaml` und `fenchurch-style.yaml` unter `_vance/setting_forms/`.
13. **Engine-Manual** `manuals/image-generation.md`, Discovery-Catalog-Eintrag.
14. **Hook-Snippet** in Arthur-/Eddie-/Marvin-Prompt-Templates (`manual_read('image-generation')` wenn Image-Request).
15. **Engine-Catalogue** `instructions/general/engines.md` — Fenchurch raus aus Engine-Block, rein in Service-Block.

### Phase 5 — Spec + E2E

16. **`specification/public/fenchurch-service.md`** — vollständige Spec.
17. **`qa/ai-test/FenchurchImageGenTest`** — echter Provider-Call (opt-in), Mock-Provider-Variante als Standard-Test in `vance-brain`.
18. Diese Planning-Doc auf "implementiert, source-of-truth = spec" umstellen.

## 6. Out of Scope (v1)

Explizit ausgeschlossen, damit Scope nicht aufquellt:

- **`image_edit(path, prompt, mask?)`** — Inpainting / Masking. Eigenes Tool später, eigene `ModelCapability.IMAGE_EDIT`.
- **`image_variation(path, prompt)`** — Reference-Image-Conditioning. Eigenes Tool später.
- **`n_images > 1`** pro Tool-Call. Bulk via Marvin-Plan mit N WORKER-Children, jeder ein eigener `image_generate`-Call.
- **Self-Hosted Image-Provider** (Stable Diffusion via vLLM/ComfyUI/Automatic1111). Schnittstelle ist so designed, dass sie sich nachträglich einfügen, aber kein Provider in v1.
- **LLM-Prompt-Refinement-Pass** zwischen Worker-Prompt und Image-Provider. Setting `refine_prompts` als Placeholder, Default off.
- **History-Mining** für impliziten Style. Style-Layer ist explizit — User oder LLM (via Tool) setzen ihn.
- **Style-Presets** (`logo`, `book-cover`, `diagram` als benannte Bundles). Erstmal nur freier Text in `style_prefix`.
- **Embedding-Modelle in `ai-models.yaml`** integrieren. Separater Refactor in einer eigenen Story.
- **Zentraler `ProgressTickerService`**. Heartbeats inline im `FenchurchService` v1; ausgegliedert sobald zweiter Konsument auftaucht.
- **Mobile-spezifische UI** für Image-Picker / Image-Style-Editor. Web zuerst, Mobile in v2.
- **Mobile Display-Optimierung** für AI-Bilder. Documents-Editor zeigt Bilder bereits — keine Sonder-Renderer.
- **Inbox-Push** bei completed Image-Gen. Worker zeigt das Bild eh inline im Chat. Kein zusätzlicher Inbox-Eintrag.
- **Quota-Downgrade** auf billigeres Modell bei Limit-Erreichung. Hard-Fail mit Error-Result; LLM entscheidet, ob Retry.

## 7. Offene Punkte (vor Spec-Schreiben zu klären)

Alle vorgespräch-relevanten Punkte sind geklärt. Aufgehoben für die
konkrete Implementierung:

- **Hard-Cap auf gleichzeitige Image-Generationen pro Pod?** Wenn 50
  User parallel Bilder erzeugen, läuft der HTTP-Thread-Pool voll und
  Chat-Calls blockieren. Vermutlich ein Semaphor in `FenchurchService`
  mit Setting `ai.fenchurch.max_concurrent_per_pod` (Default 8).
  Im Spec-Schreiben festklopfen.
- **Sichtbarkeit im Process-Tree:** Da Fenchurch *kein* Process ist,
  taucht der Image-Gen-Call im Session-Browser nicht als eigener
  Knoten auf. Soll das Tool-Call-Event im Caller-Process-Verlauf
  als prominent gerenderter Eintrag erscheinen (mit Thumbnail des
  Bilds), oder reicht der normale Tool-Call-Eintrag? UX-Detail für
  Web-UI-Spec, nicht für Service-Spec.
- **`image_style_set scope: "tenant"` UX:** Wenn ein normaler User
  das ohne Permission ruft, was passiert? Fail-fast ist klar — aber
  Wording der Error-Message muss dem LLM sagen, dass er den User
  fragen soll oder einen kleineren Scope verwenden. Manual-Eintrag.
- **Path-Konflikt bei explizitem `path`-Param:** Wenn der LLM
  `image_generate(path: "existing-image.png")` ruft und dort schon
  ein Bild liegt: einfach überschreiben (Document-Versioning kümmert
  sich um Archive), oder Fail wenn nicht `overwrite: true` mitgegeben?
  Default: **überschreiben** (konsistent mit Vance's
  doc-create-Verhalten). Spec dokumentieren.
