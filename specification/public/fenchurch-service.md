# Vancetope — Fenchurch Image-Generation Service

> Vancetope's einziger Pfad für **neu generierte Bilder**. Persona: Fenchurch (Arthur Dents große Liebe, *So Long, and Thanks for All the Fish*) — intuition, kreative Bilder. Implementiert als **Service + Tool-Set**, nicht als Worker-Engine: synchron, einzelner Provider-Call pro Bild, kein eigener `ThinkProcess`-Lifecycle.
>
> Fünf Tools sind im Default-Tool-Inventar jeder Engine: `image_generate` (der Hauptaufruf), `image_edit` (Image-to-Image: Prompt plus Referenzbild(er), siehe §3.5) und `image_style_set` / `image_style_get` / `image_style_prompt` (persistente Style-Layer). Bilder werden über den normalen `DocumentService`-Pfad geschrieben und stehen damit allen Document-Editoren / Markdown-Renderern / RAG-Indices ohne Sonderbehandlung zur Verfügung.
>
> Siehe auch: [light-llm-service](light-llm-service.md) | [llm-resource-management](llm-resource-management.md) | [recipes](recipes.md) | [user-progress-channel](user-progress-channel.md) | [document-versioning](document-versioning.md)

---

## 1. Zweck & Abgrenzung

**Problem.** Vancetope braucht eine sauber abgegrenzte Stelle, die "ein neues Bild erzeugen" beantwortet:

- Chat-User: "Mal mir ein Buch-Cover", "Logo für …", "Skizze eines mittelalterlichen Marktplatzes".
- Magrathea-Workflows / Marvin-Plans: ein Bild pro Kapitel, pro Slide, pro Asset.
- Spec-/Doku-Pipelines (Hactar): ein Diagramm-Bild zu einer Architektur-Beschreibung.

Bildgenerierung ist ein **Single-Shot-Vorgang** ohne Multi-Turn-Reasoning, ohne Tool-Use-Loop, ohne Streaming. Eine eigene Worker-Engine mit `ThinkProcessDocument`-Lifecycle, `pendingMessages`-Inbox, Lane-Lock und `drainPending`-Schleife wäre Overkill. Das Pattern ist dasselbe wie bei [Discovery](how-do-i.md), Follow-Up, Fook: ein Spring-`@Service`, der eine externe API mit Setting-Cascade-Kontext aufruft.

**Lösung.** Fenchurch ist ein **System aus fünf zusammenarbeitenden Bausteinen:**

- `FenchurchService` — der eine Einstiegspunkt; orchestriert Style-Merge, Title-Generation, Path-Resolution, Provider-Dispatch, Heartbeats, Quota-Recording.
- `FenchurchStyleService` — konkatenative Style-Cascade über vier Scopes (`tenant → user → project → session`).
- `ImageCallTracker` — persistenter Audit-Log + Quota-Gate auf MongoDB-Collection `image_call_records`.
- `AiImageService` + `AiImageModelProvider` — Provider-Dispatch-Layer, parallel zum Chat-Stack. Konkrete Provider in v1: OpenAI (`gpt-image-1`), Gemini (`gemini-2.5-flash-image` / `imagen-3.0-generate-002`).
- Recipe `image-title` — internes [LightLlm](light-llm-service.md)-Konfig-Profil für die Title- und Slug-Generierung aus dem Prompt.

**Was es nicht ist:**

- **Kein Worker-Engine.** Es gibt keinen `FenchurchEngine`, keinen Spawn-Pfad, keinen Eintrag im Session-Browser als eigener Knoten. Tool-Calls erscheinen im normalen Tool-Call-Verlauf des Caller-Process.
- **Kein async Workflow.** Jeder `image_generate`-Aufruf blockiert die Lane des Caller-Process bis Bytes geschrieben sind. Bulk-Generierung läuft über Marvin-Plans (ein WORKER-Child pro Bild — parallelisiert über Lanes), nicht über Async-Jobs im Service.
- **Kein Image-Edit / Variation / Inpainting v1.** Spätere Tools (`image_edit`, `image_variation`) sind als Eigene Erweiterung geplant; das Provider-Interface ist so geschnitten, dass sie ohne Bruch nachgezogen werden können.
- **Kein LLM-Prompt-Refinement-Pass.** Ein zweiter LLM-Call zwischen User-Prompt und Image-Provider ist bewusst nicht eingebaut — Setting `ai.fenchurch.refine_prompts` ist als Placeholder reserviert für v2.

---

## 2. Architektur

```
┌─ Engine (Arthur / Eddie / Marvin-Worker / …) ─────────────────────┐
│                                                                   │
│  Tool-Call image_generate({prompt, path?, title?, aspectRatio?})  │
│       │                                                           │
│       ▼                                                           │
│  ImageGenerateTool ─── delegate ───┐                              │
│                                     │                             │
└─────────────────────────────────────┼─────────────────────────────┘
                                      ▼
┌─ FenchurchService ──────────────────────────────────────────────────┐
│                                                                     │
│  1. validate request, ensure ai.fenchurch.enabled                   │
│  2. ImageCallTracker.checkQuota(...) → reject early on quota_exceeded│
│  3. FenchurchStyleService.mergedPrompt(...) → style prefix          │
│  4. LightLlmService.callForJson(recipe="image-title", {prompt})     │
│       → {title, slug}    (skip if auto_title=false or caller        │
│                           supplied path+title explicitly)           │
│  5. resolve path: caller-supplied OR "images/<uuid8>-<slug>.png"   │
│  6. compose effective prompt: "<styles>\n\n<worker prompt>"         │
│  7. AiModelResolver.resolveOrDefault(alias)                         │
│       → (provider, modelName)                                       │
│  8. ChatBehaviorBuilder.resolveApiKey + resolveBaseUrl              │
│       → AiImageConfig (with timeoutSeconds from ImageModelInfo)     │
│  9. ProgressEmitter.emitStatus(WAITING, "Generating image …")       │
│ 10. start heartbeat scheduler (every N seconds)                     │
│ 11. AiImageService.generate(config, prompt, destinationStream)      │
│       ── DocumentImageDestinationStream commits via                 │
│          DocumentService.createOrReplaceBinary                      │
│ 12. cancel heartbeat, persist ImageCallRecord(success|outcome)      │
│ 13. reload DocumentDocument, return ToolResult                      │
│                                                                     │
└─────────────────────────────────────────────────────────────────────┘
                                      │
                                      ▼
            DocumentDocument(path, mime, title, headers, tags)
                                      │
                                      ▼
                       Web-/Foot-/Mobile-UI rendert das Bild
                       via Markdown (`![alt](path)`) durch den
                       normalen Doc-Update-Push.
```

`ImageCallRecord` ist append-only; `ImageCallTracker` zählt für Quota-Math über `countByTenantIdAndAtGreaterThanEqual(...)`. Successes und Failures werden gleichermaßen geloggt — Quota reflektiert Provider-billbare Versuche, nicht nur erfolgreich gelieferte Bytes.

---

## 3. Tool-API

Alle fünf Tools sind im Default-Tool-Inventar und müssen nicht im Recipe whitelisted werden.

### 3.1 `image_generate`

Generiert ein Bild und schreibt es in den Document-Store.

**Parameter:**

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `prompt` | string | ✓ | Beschreibung des Bildinhalts. Style-Tokens nur dann hier hineinschreiben, wenn kein persistenter Style-Layer aktiv ist (siehe `image_style_prompt`). |
| `path` | string | ✗ | Document-Pfad. Wenn gesetzt: überschreibt eine bestehende Datei (mit Document-Versioning-Archivierung gemäß [document-versioning](document-versioning.md)). Wenn leer: `images/<uuid8>-<slug>.png`. |
| `title` | string | ✗ | Override des automatisch erzeugten Titels. Wenn weder gesetzt noch `ai.fenchurch.auto_title_from_prompt = false`: der `image-title`-Recipe-Call generiert ihn. |
| `aspectRatio` | enum | ✗ | `1:1` (Default) / `16:9` / `9:16` / `4:3` / `3:4`. Provider validiert gegen die `supportedAspectRatios`-Liste in `ai-models.yaml`. |

**Erfolgs-Response:**

```json
{
  "path": "images/a3f9b2c8-watercolor-cat-on-moon.png",
  "mimeType": "image/png",
  "sizeBytes": 524288,
  "modelUsed": "openai:gpt-image-1",
  "durationMs": 18432,
  "title": "Watercolor Cat on Moon"
}
```

**Fehler-Response (typisierte Map, kein Throw):**

```json
{
  "error": "timeout|content_policy|quota_exceeded|provider_error|cancelled|prompt_too_long|unsupported_aspect_ratio|disabled",
  "message": "User-readable Erklärung",
  "retryable": true | false
}
```

Die `retryable`-Flag ist fest pro `error`-Wert (siehe §13 — Failure-Modes).

### 3.2 `image_style_set`

Schreibt einen persistenten Style-Vorspann in einen Scope.

**Parameter:**

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `prefix` | string | ✓ | Style-Tokens (z.B. `medieval manuscript`, `watercolor, soft tones`). Max 500 Zeichen. Sentinel `__none__` unterdrückt alle äußeren Layer ab diesem Scope. |
| `scope` | enum | ✗ | `session` (Default) / `project` / `user` / `tenant`. Permission-Check über `SettingService` — engere Scopes (`session`) sind ohne Sonderrechte schreibbar, weitere brauchen die jeweilige Project-/Tenant-Permission. |

**Antwort (Success):**

```json
{ "scope": "session", "prefix": "watercolor, soft tones" }
```

**Antwort (Permission-Denied / Validation-Fehler):**

```json
{ "error": "permission_denied|invalid_argument", "message": "...", "retryable": false }
```

**LLM-Vertrag:** Default-Scope `session` ist bewusst der lokalste — der LLM darf den ohne Rückfrage setzen, wenn der User "merk dir Style X" sagt. Für `project`/`user`/`tenant` ist der Persona-Anspruch höher; das Engine-Manual `image-generation.md` empfiehlt explizit, dem User eine kurze Bestätigung abzuringen, bevor das LLM in einen breiteren Scope schreibt.

### 3.3 `image_style_get`

Liest den eigenen (Session-)Layer.

**Antwort:**

```json
{ "scope": "session", "prefix": "watercolor, soft tones" }
```

oder

```json
{ "scope": "session", "prefix": null }
```

Wenn der LLM nur sehen will *was er gesetzt hat*, ist das das Tool. Für die merged Cascade gibt es ein zweites:

### 3.4 `image_style_prompt`

Liest die effektive Cascade nach `__none__`-Cutoff:

```json
{
  "merged": "clean, professional, watercolor, medieval manuscript",
  "layers": [
    { "scope": "tenant",  "prefix": "clean, professional" },
    { "scope": "user",    "prefix": "watercolor" },
    { "scope": "project", "prefix": "medieval manuscript" }
  ]
}
```

`merged` ist exakt der Text, der vor den nächsten `image_generate`-Prompt geprängt wird. `layers` listet die effektiven Layer (nach `__none__`-Cutoff). Tools sind **read-only** — sie ändern keine Settings.


### 3.5 `image_edit`

Image-to-Image: ein Prompt plus Referenzbild(er) → ein neues Bild. Dieselbe Parameter-Oberfläche wie `image_generate` plus:

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `referenceDocumentIds` | string[] | ✓ | Document-Ids der Referenzbilder, in Prioritätsordnung — das erste ist das Hauptmotiv. Dieselben Ids, die Chat-Attachments tragen (`AttachmentRef.documentId`); der Composer hängt sie bei Bild-Attachments als Hint an den Turn-Text, damit der Agent sie direkt weiterreichen kann. |

Response und Fehler wie `image_generate` (inkl. `costUsd`-Buchung — Edit-Responses tragen `usage.cost` mit den `input_image`-Tokens). Neue Fehlerursache: **`invalid_choice`** — das aufgelöste Modell kann kein Edit (`maxInputReferences: 0` im Model-Doc) oder die Referenzanzahl übersteigt das Maximum. Referenz-Resolution läuft durch dieselbe Attachment-Pipeline wie Chat: Scope-Check gegen das Caller-Projekt, Bild-MIME-Allowlist, Size-Caps — ein fremdes oder zu großes Dokument failt sauber statt beim Provider.

**Provider-Spread:** OpenRouter `input_references` (bis 16, modellabhängig), OpenAI/Gemini via langchain4j `edit()` (exakt **ein** Bild; `maxInputReferences: 1` in ihren Model-Docs spiegelt das). Mask/Inpainting ist nicht v1 — der Wire-Typ existiert im Interface nicht.
---

## 4. Provider-Abstraktion

### 4.1 `AiImageModelProvider`

Parallel zum bestehenden `AiModelProvider` (Chat), in einem eigenen Sub-Tree `vance-brain/.../ai/image/`:

```java
public interface AiImageModelProvider {
    ProviderType getType();
    default String getName() { return getType().wireName(); }
    void generate(AiImageConfig config, String prompt,
                  ImageDestinationStream destination);
}
```

`AiImageService` dispatched über `ProviderType` (gleiches Pattern wie `AiModelService`):

```java
public void generate(AiImageConfig config, String prompt,
                     ImageDestinationStream destination) {
    ProviderType type = ProviderType.requireWireName(config.provider());
    providers.get(type).generate(config, prompt, destination);
}
```

`AiImageConfig` (Record) trägt die typische Resolved-Config: `provider`, `providerInstance`, `modelName`, `apiKey` (plaintext, schon decrypted), `baseUrl?`, `aspectRatio`, `timeoutSeconds`. Aufgebaut im `FenchurchService` über `AiModelResolver` + `ChatBehaviorBuilder.resolveApiKey` / `.resolveBaseUrl` — exakt die Helper, die der Chat-Stack nutzt.

### 4.2 `ImageDestinationStream`

Das Schreibziel ist die einzige Abstraktion, die der Provider sieht — er kennt **kein** Document-Modell. Liegt in `vance-shared/document/`:

```java
public abstract class ImageDestinationStream extends OutputStream {
    public abstract void setMimeType(String mime);
    public abstract void setTitle(@Nullable String title);
    public abstract void setMetadata(String key, String value);
    public abstract void setAltText(@Nullable String altText);
    @Override public abstract void close();
    @Override public abstract void write(byte[] b, int off, int len);
}
```

Konkrete Implementierung `DocumentImageDestinationStream` (im Brain) buffert Bytes in einem `ByteArrayOutputStream`, akkumuliert Metadaten in einer `LinkedHashMap`, und commit beim `close()` via `DocumentService.createOrReplaceBinary(...)`. Erbt damit kostenlos: Document-Versioning (siehe [document-versioning](document-versioning.md)), Lineage-IDs, RAG-Eligibility, Storage-Backend (inline/blob automatisch über `StorageService`).

### 4.3 Konkrete Provider in v1

| Provider | Modell-Beispiele | Response-Form | Aspect-Mapping |
|----------|------------------|---------------|----------------|
| `OpenAiImageProvider` | `gpt-image-1` | base64 (`responseFormat: b64_json` erzwungen) | aspectRatio → size (`1:1` → `1024x1024`, `16:9`/`4:3` → `1536x1024`, `9:16`/`3:4` → `1024x1536`, sonst `auto`). Quality fix auf `"high"`. |
| `GeminiImageProvider` | `gemini-2.5-flash-image` (nano-banana), `imagen-3.0-generate-002` | base64 (langchain4j `GoogleAiGeminiImageModel`) | aspectRatio nativ — `.aspectRatio("16:9")` |

**OpenAI-Wire-Gateways (Cortecs, vLLM) durch den `OpenAiImageProvider`.** Eine benannte Provider-Instance mit `wireType: openai` und eigenem `ai.provider.<instance>.baseUrl` fährt über denselben Adapter. Preismodelle hinter einem Gateway sind per Bild, per Token oder per Megapixel; das Model-Doc trägt `costPerImage` nur bei Flat-Preis, sonst läuft der Call als unpriced durch den Ledger (Tokens zählen, Kosten-Spalten 0, siehe llm-resource-management §3a.2).

**OpenRouter: dedizierter `OpenRouterImageProvider`, Instance-Dispatch.** OpenRouter ist der Sonderfall, bei dem Chat- und Image-Wire auseinanderfallen: Chat läuft (gemessen 2026-10-05) sauber über die OpenAI-Wire, die Image-API ist aber ein eigenes Format (`POST /api/v1/images`, nativer `aspect_ratio`/`resolution`, `media_type` und `usage.cost` in der Response; der OpenAI-geformte `/images/generations`-Alias existiert, ist aber undokumentiert). Der `AiImageModelProvider` trägt deshalb eine optionale `getInstanceName()`-Dispatch-Key: ein Provider mit Instance-Claim gewinnt gegen den Protokoll-Dispatch, Instances ohne Claim fallen auf den Protokoll zurück (cortecs bleibt auf dem OpenAI-Adapter). Der `OpenRouterImageProvider` claimed die Bundled-Instance `openrouter`, posted den dokumentierten Pfad, reicht die Fenchurch-Aspect-Ratio nativ durch und schreibt `usage.cost` als `costUsd`-Header ins Ziel-Dokument — `FenchurchService.effectiveCostUsd` bevorzugt diese Vendor-Zahl vor der `costPerImage`-Schätzung, d.h. token- und megapixel-preisbehaftete Modelle buchen ihren echten Aufwand statt 0. Mime: `media_type` wenn geliefert, sonst Magic-Byte-Sniff (`ImageMimeTypeSniffer`), nie blinde PNG-Annahme. Bewusst nicht v1: `input_references` (Image-to-Image) und `n > 1` — Fenchurch ist Single-Image-per-Call.

Beide setzen `maxRetries = 0` auf dem langchain4j-Builder; Retries-Logik gehört zur höheren Engine-Schicht, nicht zum Provider.

**Self-hosted Provider** (Stable Diffusion via vLLM/ComfyUI/Automatic1111): nicht in v1, aber das `AiImageModelProvider`-Interface ist so geschnitten, dass sie nachträglich einsetzbar sind.

---

## 5. Style-Cascade

`FenchurchStyleService` implementiert eine **konkatenative Cascade** über vier Scopes — anders als der "innerster gewinnt"-Default-Cascade-Modus von `SettingService`. Begründung: Style baut sich additiv auf, ein Tenant-Default wie "clean, professional" soll auch dann gelten, wenn der User zusätzlich "watercolor" als Persona-Default setzt.

**Scope-Mapping auf `SettingService`:**

| Scope | `SettingService`-Adresse |
|-------|--------------------------|
| `tenant` | `SCOPE_PROJECT`, Projekt-Name `_tenant` |
| `user` | `SCOPE_PROJECT`, Projekt-Name `_user_<userId>` |
| `project` | `SCOPE_PROJECT`, Projekt-Name = aktueller Projekt-Name |
| `session` | `SCOPE_THINK_PROCESS`, Process-ID = aktuelle Process-ID |

**Setting-Key:** `ai.fenchurch.style_prefix` (einheitlich für alle Scopes).

**Composition-Regel:**

1. Read every layer (skip `null`/blank).
2. Find the **innermost** layer mit Wert `__none__`. Alle Layer **vor** diesem Sentinel werden verworfen; das `__none__`-Token selbst wird ebenfalls verworfen.
3. Übrige Layer mit `, ` verbinden.

Beispiel:

```
tenant:  "clean, professional"
user:    "watercolor"
project: "__none__"
session: "for-prod"
─────────────────────────────────
merged: "for-prod"
```

Das `project`-Layer hat den Cascade von oben abgeschnitten; `session` ist innerhalb und bleibt.

**Schreibvalidierung in `image_style_set`:**

- `prefix == null || blank` → `invalid_argument` (zum Clearing müsste ein dedizierter Pfad geschaffen werden; v1 nicht).
- `prefix.length > 500` → `invalid_argument`.
- `scope == USER` ohne `userId` / `PROJECT` ohne `projectId` / `SESSION` ohne `processId` → `invalid_argument`.
- `__none__` als Wert ist gültig — er ist Steuersymbol, nicht Pseudo-Clearing.

---

## 6. Title-Generation

Wenn der Caller weder `title` noch `path` mitgibt und `ai.fenchurch.auto_title_from_prompt = true` (Default), ruft der Service vor dem eigentlichen Image-Provider-Call das interne Recipe `image-title` über [LightLlmService](light-llm-service.md). Der Aufruf ist im Vergleich zum Image-Call (Sekunden bis Minuten) vernachlässigbar (~1-2 s).

**Recipe `_vance/recipes/image-title.yaml`:**

- `engine: jeltz` (für strukturiertes JSON-Output)
- `internal: true` (vom Standard-Recipe-Selector ignoriert)
- `params.model: default:fast`
- `params.maxAttempts: 2`
- `params.temperature: 0.2` (deterministisch)
- `promptPrefix`: Pebble-Template mit Variable `{{ prompt }}`. Verlangt JSON `{title, slug}` mit Constraints:
  - `title`: 2-6 Wörter, Title Case, max 80 Zeichen
  - `slug`: lowercase kebab-case ASCII, 1-30 Zeichen, ohne führendes/trailing Hyphen

Bei `LightLlmException` (Schema-Failure, Provider-down) fällt der Service auf Slug `"image"` zurück und logged `INFO`. Das Bild wird trotzdem generiert — Title-Gen-Failure ist niemals fatal.

**Slug-Sanitization** im Service zusätzlich: `Normalizer.NFD` + Strip combining marks (für `ä → a`), lowercase, kebab, max 30 Zeichen, leerer Slug → `"image"`.

---

## 7. Pfad-Resolution & Document-Storage

**Default-Pfad:** `images/<uuid8>-<slug>.png` — `uuid8` ist das erste 8-Char-Prefix einer frisch erzeugten UUID. Reicht für Praxis-Eindeutigkeit (≈4 Mrd. Kombinationen pro Slug-Variante) ohne unhandlich lange Pfade.

**Caller-supplied path:** wird verbatim genutzt; eine schon existierende Datei wird **überschrieben**. Die normale Document-Versioning-Mechanik archiviert die vorherige Version (siehe [document-versioning](document-versioning.md)) — Image-Documents sind nicht vom Archiving ausgeschlossen, weil Rollback bei AI-Generierung explizit erwünscht ist.

**Pfad-Validation** geschieht in `DocumentService` — kein Path-Traversal außerhalb des Project-Scopes, keine bestimmte Extension wird erzwungen (Provider liefert PNG by default, das ist Convention, kein Service-Check).

**Document-Metadaten am `DocumentDocument`** (gesetzt durch `DocumentImageDestinationStream`):

| Feld | Wert |
|------|------|
| `mimeType` | `image/png` (oder vom Provider gemeldet) |
| `title` | LLM-generiert oder Caller-Override |
| `name` | Filename-Portion des Pfads, z.B. `a3f9b2c8-watercolor-cat-on-moon.png` |
| `tags` | `["image", "ai-generated", "fenchurch"]` (Default; per Konstruktor überschreibbar) |
| `headers.model` | `<provider>:<modelName>` |
| `headers.durationMs` | Provider-Call-Dauer |
| `headers.aspectRatio` | requested aspect ratio |
| `headers.revisedPrompt` | nur wenn der Provider einen revised prompt zurückgibt (OpenAI tut das) |
| `headers.altText` | nur wenn explizit gesetzt |
| `storageId` | aus `StorageService.store(...)` |

---

## 8. `ai-models.yaml` Erweiterung

Bestehende Chat-Modelle bleiben unverändert. Neue optionale Top-Level-Felder:

```yaml
<provider>:
  <modelName>:
    kind: chat | image          # optional; default `chat`
    # ...

    # Image-only fields (apply when kind: image):
    supportedAspectRatios: [...]   # ["1:1", "16:9", ...]
    maxPromptChars: <int>          # provider-side prompt cap
    costPerImage:                  # USD/image, by quality tier
      standard: <float>
      hd: <float>                  # optional, multi-tier vendors
    timeoutSeconds: <int>          # per-call HTTP timeout (default 360)
```

**Lookups via `ModelCatalog`** sind disjunkt:

- `lookup(...)` / `lookupOrDefault(...)` / `listAll(...)` → nur `kind: chat` (Default). Chat-Lookups bekommen Image-Einträge **nicht** zurück — keine Pollution des Model-Pickers.
- `lookupImage(...)` / `listAllImages(...)` → nur `kind: image`.

`ImageModelInfo` (Record) trägt die Image-Felder; Defaults wenn ein Feld fehlt: `supportedAspectRatios` → `["1:1"]`, `maxPromptChars` → 1000, `timeoutSeconds` → 360, `costPerImage` → leere Map (Tracker zählt dann den Call, kann ihn aber nicht bepreisen).

**Bundled-Einträge** (im Brain-JAR):

```yaml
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

openai:
  gpt-image-1:
    kind: image
    timeoutSeconds: 360
    supportedAspectRatios: ["1:1", "16:9", "9:16", "4:3", "3:4"]
    costPerImage: { standard: 0.04, hd: 0.08 }
    maxPromptChars: 4000

cortecs:
  flux-2-klein-4b:
    kind: image
    timeoutSeconds: 90
    supportedAspectRatios: ["1:1", "16:9", "9:16", "4:3", "3:4"]
    costPerImage: { standard: 0.014 }
    maxPromptChars: 2000
```

Der Cortecs-Eintrag ist der einzige hand-geschriebene Image-Eintrag: Cortecs' `/v1/models` listet Image-Modelle nicht, Discovery kann ihn also nie beobachten. Er dispatched über `OpenAiImageProvider` (Sidecar `cortecs/_provider.yaml`, `wireType: openai`); ein Tenant braucht `ai.provider.cortecs.apiKey` **und** `ai.provider.cortecs.baseUrl`, sonst geht der Call an OpenAI proper.

**Aliase** (Bundled-Defaults, im Tenant überschreibbar):

```yaml
ai.alias.default.image:       gemini:gemini-2.5-flash-image
ai.alias.default.image-high:  openai:gpt-image-1
```

Die Cascade-Auflösung läuft durch den existierenden [`AiModelResolver`](llm-resource-management.md) — der Resolver kennt keinen Image-Sonderfall, der Alias-Mechanismus funktioniert für beliebige Keys.

---

## 9. Quota & Tracking

### 9.1 `ImageCallRecord`

Append-only Collection `image_call_records`:

| Feld | Bedeutung |
|------|-----------|
| `tenantId` | scope |
| `accountId` | username; mirrors `UserDocument.name` |
| `projectId` | mirrors `ProjectDocument.name`; `null` für Calls ohne Project-Kontext |
| `modelUsed` | resolved `<provider>:<modelName>` |
| `alias` | request-side label, z.B. `default:image-high` |
| `costUsd` | aus `ai-models.yaml` `costPerImage[tier]`, kann `null` sein |
| `qualityTier` | `standard` / `hd` |
| `outcome` | `success` / `timeout` / `provider_error` / `quota_exceeded` / `content_policy` / `cancelled` (fixed vocabulary, Prometheus-cardinality-safe) |
| `at` | wall-clock Start des Calls |
| `durationMs` | Dauer inkl. Provider + Network |

Indizes: `(tenantId, at)`, `(tenantId, accountId, at)`, `(tenantId, projectId, at)`. Retention ist v1 nicht implementiert — Cleanup ist operationale Aufgabe.

### 9.2 Quota-Gate

Vor jedem Provider-Call:

```
verdict = ImageCallTracker.checkQuota(
    tenantId, userId, projectId, processId)
if !verdict.allowed: throw FenchurchException(QUOTA_EXCEEDED, verdict.message)
```

`checkQuota` liest die zwei Settings `ai.fenchurch.daily_images` und `ai.fenchurch.monthly_images` durch die Cascade `processId → _user_<userId> → projectId → _tenant` (innerster gewinnt, gleiches Pattern wie `getStringValueUserProjectCascade`). Wenn beide Werte `<= 0` (oder ungesetzt): `Verdict.OK`.

Wenn ein Limit gesetzt ist, wird **tenant-wide** gezählt: `countByTenantIdAndAtGreaterThanEqual(tenantId, startOfDay)` bzw. `startOfMonth`. Wenn der gemeasured count `>= limit`: `Verdict(false, "daily"|"monthly", message)`.

**Granularere Per-Account-Buckets** sind v1.1 (separate Story). Heißt: ein User, der ein striktes `daily_images = 10`-Setting im `_user_<self>`-Scope ablegt, capped damit den ganzen Tenant auf 10 Calls/Tag während er aktiv ist. Bug-Workaround: User mit eigenen Limits sollten realistische Tenant-weit angemessene Zahlen wählen.

### 9.3 Metrics

Per `MetricService`:

| Metric | Tags | Bedeutung |
|--------|------|-----------|
| `vance.fenchurch.calls` | `outcome`, `model` (= alias) | Counter; alle Calls (success + fail) |

Low-Cardinality: `model` ist der **Alias** (`default:image-high`), nicht der voll aufgelöste Provider-String.

---

## 10. Heartbeat-Channel

Während des blockierenden Provider-Calls läuft ein `ScheduledExecutorService` mit Default 30 s Interval (Setting `ai.fenchurch.heartbeat_interval_sec`). Bei jedem Tick emittiert der Service eine `WAITING`-Status-Message über [`PROCESS_PROGRESS`](user-progress-channel.md):

```
"Generating image (default:image-high) … 1:30 elapsed"
```

Vor dem ersten Tick wird ein initiales `WAITING` ohne Zeitstempel gepusht (damit die UI sofort sehen kann, dass Fenchurch dran ist). Beim Abschluss (Success/Failure/Cancel) wird der Ticker im `finally`-Block gecancelt.

Der Channel ist **flüchtig** (`PROCESS_PROGRESS`-Konvention, siehe [user-progress-channel](user-progress-channel.md)) — kein Eintrag in Conversation-History, keine Persistierung.

Wenn der Caller keinen `processId` mitgibt (z.B. REST-Call ohne Process-Kontext), entfällt die Heartbeat-Komplett — kein silent failure.

---

## 11. Settings

| Key | Typ | Default | Cascade |
|-----|-----|---------|---------|
| `ai.fenchurch.enabled` | boolean | `true` | Tenant → System |
| `ai.fenchurch.timeout` | int (sec) | aus `ImageModelInfo.timeoutSeconds`, sonst 360 | Process → Project → User → Tenant |
| `ai.fenchurch.default_aspect_ratio` | string | `1:1` | Process → Project → User → Tenant |
| `ai.fenchurch.heartbeat_interval_sec` | int | 30 | Tenant |
| `ai.fenchurch.daily_images` | long | 0 (= unlimited) | Process → User → Project → Tenant |
| `ai.fenchurch.monthly_images` | long | 0 (= unlimited) | Process → User → Project → Tenant |
| `ai.fenchurch.auto_title_from_prompt` | boolean | `true` | Process → Project → User → Tenant |
| `ai.fenchurch.refine_prompts` | boolean | `false` | Process → Project → User → Tenant (v1 placeholder, ungelesen) |
| `ai.fenchurch.style_prefix` | string | leer | Konkatenative Cascade (Tenant + User + Project + Session) — siehe §5 |

**Setting-Forms** unter `_vance/setting_forms/`:

- `fenchurch.yaml` — Admin-Tab für die Konfigurations-Settings (enabled, defaults, quotas, timeout, heartbeat).
- `fenchurch-style.yaml` — schlanke Form nur für `style_prefix`, in jedem Scope-Editor wiederverwendet (Workspace, Project, User-Memory).

---

## 12. Failure-Modes

Alle Fenchurch-spezifischen Fehler werden als `FenchurchException(Reason, message)` geworfen und vom Tool zu der JSON-Error-Form gemappt:

| `Reason` | `error`-Wire | `retryable` | Auslöser / Caller-Reaktion |
|----------|--------------|-------------|----------------------------|
| `QUOTA_EXCEEDED` | `quota_exceeded` | `false` | Daily/monthly limit reached. LLM soll User auf Limit hinweisen, ggf. Admin bitten. |
| `PROVIDER_ERROR` | `provider_error` | `true` | Generischer Provider-5xx / SDK-Exception. LLM kann 1-2× retry, dann anderen Alias probieren. |
| `TIMEOUT` | `timeout` | `true` | Provider hat `timeoutSeconds` überschritten. LLM kann mit `default:image` (fast) re-try oder Prompt vereinfachen. |
| `CONTENT_POLICY` | `content_policy` | `false` | Provider hat Prompt abgelehnt (Personen, Marken, NSFW). LLM muss umformulieren, **nicht** verbatim retry. |
| `CANCELLED` | `cancelled` | `false` | Process suspended / User-Abbruch mid-call. Caller-Lifecycle entscheidet. |
| `PROMPT_TOO_LONG` | `prompt_too_long` | `false` | Effektive Prompt (Style + Worker) > `maxPromptChars` des Modells. LLM kürzt oder setzt `__none__`. |
| `UNSUPPORTED_ASPECT_RATIO` | `unsupported_aspect_ratio` | `false` | Aspect nicht in `supportedAspectRatios`. LLM wählt anderen. |
| `DISABLED` | `disabled` | `false` | `ai.fenchurch.enabled = false` im Scope. Hard stop. |

Non-Fenchurch-`RuntimeException` (NPE im Provider, Config-Mismatch) wird zu `PROVIDER_ERROR` mit Originalmessage gewrappt. `IllegalArgumentException` (Caller-Side Validation: leerer Prompt etc.) wird als `ToolException` an die Tool-Schicht zurückgegeben — der Fehlerpfad ist getrennt von Provider-Side-Fehlern.

Provider-Error-Klassifikation: der Service inspiziert die Exception-Message lowercase auf Token wie `timeout`/`timed out` (→ TIMEOUT), `safety`/`content`/`policy` (→ CONTENT_POLICY), `cancel` (→ CANCELLED). Schwächer als ein typisiertes Provider-SDK-Mapping — aber langchain4j liefert keine durchgängige Fehler-Taxonomie für Image-Modelle, also ist diese Heuristik der pragmatische Cut.

---

## 13. Engine-Manual & Discovery

`_vance/manuals/image-generation.md` ist das maßgebliche Engine-Manual:

- Tool-Vertrag mit Beispielen für alle vier Tools.
- Style-Layer-Erklärung: wann `image_style_set` mit Default-Scope `session`, wann breiter.
- Aspect-Ratio-Cheatsheet (Use-Case → Ratio).
- Latenz-Erwartungen (fast 3-10 s, quality 15 s - 5 min).
- Anti-Patterns: Style-Tokens in Prompt UND Layer, Aspect-Ratio im Prompt-Text, Loop-Generation für "besseres" Bild, PII/Marken in Prompts.
- Error-Mapping mit User-facing Reaktionen.

YAML-Frontmatter `triggers:` enthält deutsche und englische Schlüsselwörter (Bild erzeugen, generate image, illustration, draw, Logo, …) — der [Discovery-Catalog](how-do-i.md) findet das Manual über `how_do_i('Bild erzeugen')` ohne Sonderverdrahtung.

**Hooks in Engine-Prompts**, die zu `manual_read('image-generation')` weisen:

- `arthur-prompt.md` — eigener Block "Generating images" zwischen "Saving files" und "Inbox vs. chat".
- `eddie-prompt.md` — deutscher Block "Bilder generieren" am gleichen Punkt.
- `ford-prompt.md` — Eintrag in der bestehenden `embed-*`-Liste, mit explizitem Hinweis "different problem from `embed-images`".

Marvin-Worker-Prompts bekommen den Hook **nicht** — Marvin spawnt Workers über Recipes; die Recipes (z.B. `creative_writer.yaml` o.ä.) entscheiden selbst, ob das Worker-LLM auf das Manual zugreifen sollte. Generic Worker-System bleibt schlank.

---

## 14. Was Fenchurch NICHT macht (v1)

Explizit aus dem Scope ausgeschlossen, damit Erwartungen klar sind:

- **`image_edit(path, prompt, mask?)`** — Inpainting / Masking. Eigenes Tool später; `ModelCapability.IMAGE_EDIT` wird dann ergänzt, das `AiImageModelProvider`-Interface bekommt eine zweite Methode. Kein Vorgriff im Code v1.
- **`image_variation(path, prompt)`** — Reference-Image-Conditioning. Gleiches Erweiterungs-Pattern.
- **`n_images > 1`** pro Tool-Call. Bulk-Generierung läuft über Marvin-Plans (ein WORKER-Child pro Bild, parallelisiert über Lanes).
- **Self-hosted Image-Provider** (Stable Diffusion via vLLM/ComfyUI/Automatic1111). Provider-Interface ist offen für Erweiterung, kein Provider in v1.
- **LLM-Prompt-Refinement-Pass** zwischen Worker-Prompt und Image-Provider. Setting `ai.fenchurch.refine_prompts` ist reservierter Placeholder.
- **History-Mining für Style.** Style-Layer ist explizit — User oder LLM (via Tool) setzen ihn. Kein automatisches Extrahieren aus letzten Turns.
- **Style-Presets** (`logo`, `book-cover`, `diagram` als benannte Bundles). v1 nur freier Text.
- **Embedding-Modelle in `ai-models.yaml`** mit `kind: embedding`. Embedding bleibt vorerst extern, ein eventuelles Refactor ist eine eigenständige Story.
- **Zentraler `ProgressTickerService`** für Long-Running-Operations. Fenchurch nutzt inline-Heartbeats; Refactor sobald zweiter Konsument (Codegen-Long-Run, Workflow-External-Wait) das Pattern teilen will.
- **Per-Account-Quota-Buckets.** v1 zählt tenant-weit; Per-Account-Math kommt mit dem allgemeinen Quota-Refactor.
- **Hard-Cap auf gleichzeitige Fenchurch-Calls pro Pod.** Lane-Lock pro Process serialisiert ausreichend für v1; ein Pod-weiter Semaphor mit Setting `ai.fenchurch.max_concurrent_per_pod` ist als spätere Erweiterung möglich.

---

## 15. Status & Phased Rollout

| Phase | Ergebnis | Status |
|-------|----------|--------|
| **F1** | Provider-Abstraktion: `AiImageModelProvider`, `AiImageService`, `AiImageConfig`, `ImageDestinationStream` + `DocumentImageDestinationStream`, `DocumentService.createOrReplaceBinary`, `ModelCatalog`-Erweiterung (`kind: image`, `ImageModelInfo`, `lookupImage` / `listAllImages`) | erledigt |
| **F2** | Konkrete Provider: `OpenAiImageProvider` + `GeminiImageProvider` (langchain4j `OpenAiImageModel` / `GoogleAiGeminiImageModel`) | erledigt |
| **F3** | Service-Schicht: `FenchurchStyleService`, `ImageCallRecord` + Repository + `ImageCallTracker`, `FenchurchService`, Recipe `image-title.yaml`, Tools `image_generate` / `image_style_set` / `image_style_get` / `image_style_prompt` | erledigt |
| **F4** | UX & Discovery: Setting-Forms `fenchurch.yaml` + `fenchurch-style.yaml`, Engine-Manual `image-generation.md`, Hooks in Arthur/Eddie/Ford-Prompts, Engine-Katalog `engines.md` präzisiert | erledigt |
| **F5** | Spec (dieser Doc), opt-in E2E-Test in `qa/ai-test/` gegen echte Provider-API | Spec erledigt; E2E offen (braucht API-Key-Setup) |
| **F6** *(v1.1+)* | Bulk-Optimierungen, Per-Account-Quota-Buckets, zentraler `ProgressTickerService`, optional Self-hosted-Provider | offen |
| **F7** | OpenRouter-Gateway: dedizierter `OpenRouterImageProvider` (dokumentierte Image-API, native `aspect_ratio`, `usage.cost`-Buchung via `effectiveCostUsd`), Instance-Dispatch im `AiImageService` (`getInstanceName()`), `ImageMimeTypeSniffer` gegen Gateway-JPEG/WebP, 23 kuratierte `kind: image`-Docs + Sidecar + Credential-Form für die Bundled-Instance `openrouter`, Live-Test `OpenRouterImageGatewayLiveTest` (`@Tag("manual")`) | erledigt |
| **F8** | Image-to-Image: `AiImageModelProvider.edit()` (Default fail-closed; OpenRouter `input_references`, OpenAI/Gemini langchain4j `edit()`), `ImageReference` als provider-agnostische Form, `ImageModelInfo.maxInputReferences`-Katalog-Gate (+ `maxInputReferences` in allen Image-Model-Docs, aus den Live-Deskriptoren), `FenchurchService.editImage` mit Referenz-Resolution durch die Attachment-Pipeline, `image_edit`-Tool, Composer-Id-Hint als Brücke von Chat-Attachments zum Tool, `INVALID_CHOICE`-Reason | erledigt (verifiziert live gegen OpenRouter 2026-10-05) |

**Tests:** 112 Unit-Tests grün; `BundledSettingFormsTest` validiert die zwei Forms; `ModelCatalogTest` pinnt die Bundled-Image-Modelle (`gpt-image-1`, `gemini-2.5-flash-image`, `imagen-3.0-generate-002`).

---

## 16. Designentscheidungen (geklärt)

Festgehalten für künftige Spec-Leser:

- **Tool, nicht Engine** — Single-Shot-Charakter rechtfertigt keinen ThinkProcess-Lifecycle. Pattern wie Discovery / Follow-Up / Fook.
- **Sync, nicht async** — Vision-Feedback-Loops und Multi-Step-Pipelines (Bild → Caption) brauchen das Bild im selben Turn. Async würde die Sequenz aufbrechen; Quality-Latenz wird über Heartbeats sichtbar gemacht.
- **Aliase `default:image` + `default:image-high`** — konsistent mit `default:fast` / `default:analyze` / `default:deep`. Quality-Achse ausschließlich über Alias, kein zusätzlicher Tool-Parameter (vermeidet orthogonale Konfigurations-Achsen, die der LLM falsch kombinieren kann).
- **Konkatenative Style-Cascade** — Style baut sich additiv auf, daher anders als die Standard-Setting-Cascade. Der `__none__`-Sentinel ist die Escape-Hatch.
- **Default-Scope `session` für `image_style_set`** — sicherster Default, kein Spillover. Breitere Scopes über Permission-Check der `SettingService`-Schicht.
- **Title-Generation via LightLlm, nicht Engine-Worker** — Recipe `image-title` ist `internal: true`, kostet einen kleinen Extra-Call (~1-2 s, vernachlässigbar relative zum Image-Call). Toggle über `ai.fenchurch.auto_title_from_prompt`.
- **Quota: eigener `ImageCallTracker`, nicht generischer `AiCallTracker`** — Image-Calls sind pro-Bild, nicht pro-Token. Generischer Tracker ist eine eigene Refactor-Story.
- **`kind: chat | image` Discriminator in `ai-models.yaml`** — disjunkte Lookups, keine Pollution des Chat-Model-Pickers durch Image-Einträge.
- **`ImageDestinationStream` als Schreibziel-Abstraktion** — Provider kennen kein Document-Modell. Beim `close()` commit alles in einem `DocumentService.createOrReplaceBinary`-Call.
- **Engine-Hook nur in User-facing Engines (Arthur, Eddie, Ford)** — Worker-Recipes verlinken Manuals selbst über `manualPaths`, kein Pflicht-Hook im generischen Marvin-Worker-System.
