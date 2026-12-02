# Vancetope — Fenchurch Image-Generation Service

> Vancetope's only path for **newly generated images**. Persona: Fenchurch (Arthur Dent's great love, *So Long, and Thanks for All the Fish*) — intuition, creative images. Implemented as a **service + tool set**, not as a worker engine: synchronous, a single provider call per image, no `ThinkProcess` lifecycle of its own.
>
> Five tools are in the default tool inventory of every engine: `image_generate` (the main call), `image_edit` (image-to-image: prompt plus reference image(s), see §3.5) and `image_style_set` / `image_style_get` / `image_style_prompt` (persistent style layers). Images are written via the normal `DocumentService` path and are thereby available to all document editors / markdown renderers / RAG indices without special handling.
>
> See also: [light-llm-service](light-llm-service.md) | [llm-resource-management](llm-resource-management.md) | [recipes](recipes.md) | [user-progress-channel](user-progress-channel.md) | [document-versioning](document-versioning.md)

---

## 1. Purpose & scope

**Problem.** Vancetope needs a cleanly delimited place that answers "create a new image":

- Chat user: "Paint me a book cover", "Logo for …", "Sketch of a medieval marketplace".
- Magrathea workflows / Marvin plans: one image per chapter, per slide, per asset.
- Spec/doc pipelines (Hactar): a diagram image for an architecture description.

Image generation is a **single-shot operation** without multi-turn reasoning, without a tool-use loop, without streaming. A worker engine of its own with a `ThinkProcessDocument` lifecycle, `pendingMessages` inbox, lane lock and `drainPending` loop would be overkill. The pattern is the same as for [Discovery](how-do-i.md), Follow-Up, Fook: a Spring `@Service` that calls an external API with setting-cascade context.

**Solution.** Fenchurch is a **system of five cooperating building blocks:**

- `FenchurchService` — the single entry point; orchestrates style merge, title generation, path resolution, provider dispatch, heartbeats, quota recording.
- `FenchurchStyleService` — concatenative style cascade over four scopes (`tenant → user → project → session`).
- `ImageCallTracker` — persistent audit log + quota gate on the MongoDB collection `image_call_records`.
- `AiImageService` + `AiImageModelProvider` — provider dispatch layer, parallel to the chat stack. Concrete providers in v1: OpenAI (`gpt-image-1`), Gemini (`gemini-2.5-flash-image` / `imagen-3.0-generate-002`).
- Recipe `image-title` — internal [LightLlm](light-llm-service.md) config profile for title and slug generation from the prompt.

**What it is not:**

- **No worker engine.** There is no `FenchurchEngine`, no spawn path, no entry in the session browser as a node of its own. Tool calls appear in the normal tool call history of the caller process.
- **No async workflow.** Every `image_generate` call blocks the lane of the caller process until bytes are written. Bulk generation runs via Marvin plans (one WORKER child per image — parallelized over lanes), not via async jobs in the service.
- **No image variation / inpainting in v1.** Later tools (`image_variation`) are planned as an extension of their own; the provider interface is cut so that they can be added without a break. (Image-to-image via `image_edit` exists, see §3.5.)
- **No LLM prompt refinement pass.** A second LLM call between user prompt and image provider is deliberately not built in — the setting `ai.fenchurch.refine_prompts` is reserved as a placeholder for v2.

---

## 2. Architecture

```
┌─ Engine (Arthur / Eddie / Marvin worker / …) ─────────────────────┐
│                                                                   │
│  Tool call image_generate({prompt, path?, title?, aspectRatio?})  │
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
                       Web / Foot / mobile UI renders the image
                       via markdown (`![alt](path)`) through the
                       normal doc-update push.
```

`ImageCallRecord` is append-only; `ImageCallTracker` counts for quota math via `countByTenantIdAndAtGreaterThanEqual(...)`. Successes and failures are logged alike — quota reflects provider-billable attempts, not only successfully delivered bytes.

---

## 3. Tool API

All five tools are in the default tool inventory and need not be whitelisted in the recipe.

### 3.1 `image_generate`

Generates an image and writes it into the document store.

**Parameters:**

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `prompt` | string | ✓ | Description of the image content. Write style tokens here only if no persistent style layer is active (see `image_style_prompt`). |
| `path` | string | ✗ | Document path. If set: overwrites an existing file (with document versioning archival according to [document-versioning](document-versioning.md)). If empty: `images/<uuid8>-<slug>.png`. |
| `title` | string | ✗ | Override of the automatically generated title. If neither set nor `ai.fenchurch.auto_title_from_prompt = false`: the `image-title` recipe call generates it. |
| `aspectRatio` | enum | ✗ | `1:1` (default) / `16:9` / `9:16` / `4:3` / `3:4`. The provider validates against the `supportedAspectRatios` list in `ai-models.yaml`. |

**Success response:**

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

**Error response (typed map, no throw):**

```json
{
  "error": "timeout|content_policy|quota_exceeded|provider_error|cancelled|prompt_too_long|unsupported_aspect_ratio|disabled",
  "message": "User-readable explanation",
  "retryable": true | false
}
```

The `retryable` flag is fixed per `error` value (see §12 — failure modes).

### 3.2 `image_style_set`

Writes a persistent style prefix into a scope.

**Parameters:**

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `prefix` | string | ✓ | Style tokens (e.g. `medieval manuscript`, `watercolor, soft tones`). Max 500 characters. The sentinel `__none__` suppresses all outer layers from this scope on. |
| `scope` | enum | ✗ | `session` (default) / `project` / `user` / `tenant`. Permission check via `SettingService` — narrower scopes (`session`) are writable without special rights, wider ones need the respective project/tenant permission. |

**Response (success):**

```json
{ "scope": "session", "prefix": "watercolor, soft tones" }
```

**Response (permission denied / validation error):**

```json
{ "error": "permission_denied|invalid_argument", "message": "...", "retryable": false }
```

**LLM contract:** the default scope `session` is deliberately the most local — the LLM may set it without asking back when the user says "remember style X". For `project`/`user`/`tenant` the persona bar is higher; the engine manual `image-generation.md` explicitly recommends getting a short confirmation from the user before the LLM writes into a broader scope.

### 3.3 `image_style_get`

Reads the own (session) layer.

**Response:**

```json
{ "scope": "session", "prefix": "watercolor, soft tones" }
```

or

```json
{ "scope": "session", "prefix": null }
```

If the LLM only wants to see *what it has set*, this is the tool. For the merged cascade there is a second one:

### 3.4 `image_style_prompt`

Reads the effective cascade after the `__none__` cutoff:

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

`merged` is exactly the text that is prepended to the next `image_generate` prompt. `layers` lists the effective layers (after the `__none__` cutoff). Tools are **read-only** — they change no settings.


### 3.5 `image_edit`

Image-to-image: a prompt plus reference image(s) → a new image. The same parameter surface as `image_generate` plus:

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `referenceDocumentIds` | string[] | ✓ | Document ids of the reference images, in priority order — the first is the main subject. The same ids that chat attachments carry (`AttachmentRef.documentId`); for image attachments the composer appends them as a hint to the turn text so that the agent can pass them on directly. |

Response and errors as for `image_generate` (incl. `costUsd` booking — edit responses carry `usage.cost` with the `input_image` tokens). New error cause: **`invalid_choice`** — the resolved model cannot edit (`maxInputReferences: 0` in the model doc) or the reference count exceeds the maximum. Reference resolution runs through the same attachment pipeline as chat: scope check against the caller project, image MIME allowlist, size caps — a foreign or too large document fails cleanly instead of at the provider.

**Provider spread:** OpenRouter `input_references` (up to 16, model-dependent), OpenAI/Gemini via langchain4j `edit()` (exactly **one** image; `maxInputReferences: 1` in their model docs mirrors that). Mask/inpainting is not v1 — the wire type does not exist in the interface.

---

## 4. Provider abstraction

### 4.1 `AiImageModelProvider`

Parallel to the existing `AiModelProvider` (chat), in a sub-tree of its own `vance-brain/.../ai/image/`:

```java
public interface AiImageModelProvider {
    ProviderType getType();
    default String getName() { return getType().wireName(); }
    void generate(AiImageConfig config, String prompt,
                  ImageDestinationStream destination);
}
```

`AiImageService` dispatches via `ProviderType` (the same pattern as `AiModelService`):

```java
public void generate(AiImageConfig config, String prompt,
                     ImageDestinationStream destination) {
    ProviderType type = ProviderType.requireWireName(config.provider());
    providers.get(type).generate(config, prompt, destination);
}
```

`AiImageConfig` (record) carries the typical resolved config: `provider`, `providerInstance`, `modelName`, `apiKey` (plaintext, already decrypted), `baseUrl?`, `aspectRatio`, `timeoutSeconds`. Built in `FenchurchService` via `AiModelResolver` + `ChatBehaviorBuilder.resolveApiKey` / `.resolveBaseUrl` — exactly the helpers the chat stack uses.

### 4.2 `ImageDestinationStream`

The write target is the only abstraction the provider sees — it knows **no** document model. Lives in `vance-shared/document/`:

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

The concrete implementation `DocumentImageDestinationStream` (in the brain) buffers bytes in a `ByteArrayOutputStream`, accumulates metadata in a `LinkedHashMap`, and commits on `close()` via `DocumentService.createOrReplaceBinary(...)`. It thereby inherits for free: document versioning (see [document-versioning](document-versioning.md)), lineage ids, RAG eligibility, storage backend (inline/blob automatically via `StorageService`).

### 4.3 Concrete providers in v1

| Provider | Model examples | Response shape | Aspect mapping |
|----------|------------------|---------------|----------------|
| `OpenAiImageProvider` | `gpt-image-1` | base64 (`responseFormat: b64_json` enforced) | aspectRatio → size (`1:1` → `1024x1024`, `16:9`/`4:3` → `1536x1024`, `9:16`/`3:4` → `1024x1536`, otherwise `auto`). Quality fixed to `"high"`. |
| `GeminiImageProvider` | `gemini-2.5-flash-image` (nano-banana), `imagen-3.0-generate-002` | base64 (langchain4j `GoogleAiGeminiImageModel`) | aspectRatio native — `.aspectRatio("16:9")` |

**OpenAI-wire gateways (Cortecs, vLLM) through the `OpenAiImageProvider`.** A named provider instance with `wireType: openai` and its own `ai.provider.<instance>.baseUrl` runs over the same adapter. Pricing models behind a gateway are per image, per token or per megapixel; the model doc carries `costPerImage` only for flat pricing, otherwise the call runs through the ledger as unpriced (tokens count, cost columns 0, see llm-resource-management §3a.2).

**OpenRouter: dedicated `OpenRouterImageProvider`, instance dispatch.** OpenRouter is the special case where chat and image wire diverge: chat runs (measured 2026-10-05) cleanly over the OpenAI wire, but the image API is a format of its own (`POST /api/v1/images`, native `aspect_ratio`/`resolution`, `media_type` and `usage.cost` in the response; the OpenAI-shaped `/images/generations` alias exists, but is undocumented). The `AiImageModelProvider` therefore carries an optional `getInstanceName()` dispatch key: a provider with an instance claim wins against protocol dispatch, instances without a claim fall back to the protocol (cortecs stays on the OpenAI adapter). The `OpenRouterImageProvider` claims the bundled instance `openrouter`, posts the documented path, passes the Fenchurch aspect ratio through natively and writes `usage.cost` as a `costUsd` header into the target document — `FenchurchService.effectiveCostUsd` prefers this vendor number over the `costPerImage` estimate, i.e. token- and megapixel-priced models book their real expense instead of 0. Mime: `media_type` if delivered, otherwise magic-byte sniff (`ImageMimeTypeSniffer`), never a blind PNG assumption. Deliberately not v1: `n > 1` — Fenchurch is single-image-per-call. (`input_references` / image-to-image came with F8, see §3.5.)

Both set `maxRetries = 0` on the langchain4j builder; retry logic belongs to the higher engine layer, not to the provider.

**Self-hosted providers** (Stable Diffusion via vLLM/ComfyUI/Automatic1111): not in v1, but the `AiImageModelProvider` interface is cut so that they can be added later.

---

## 5. Style cascade

`FenchurchStyleService` implements a **concatenative cascade** over four scopes — unlike the "innermost wins" default cascade mode of `SettingService`. Rationale: style builds up additively, a tenant default like "clean, professional" should also apply when the user additionally sets "watercolor" as a persona default.

**Scope mapping onto `SettingService`:**

| Scope | `SettingService` address |
|-------|--------------------------|
| `tenant` | `SCOPE_PROJECT`, project name `_tenant` |
| `user` | `SCOPE_PROJECT`, project name `_user_<userId>` |
| `project` | `SCOPE_PROJECT`, project name = current project name |
| `session` | `SCOPE_THINK_PROCESS`, process id = current process id |

**Setting key:** `ai.fenchurch.style_prefix` (uniform for all scopes).

**Composition rule:**

1. Read every layer (skip `null`/blank).
2. Find the **innermost** layer with the value `__none__`. All layers **before** this sentinel are discarded; the `__none__` token itself is discarded too.
3. Join the remaining layers with `, `.

Example:

```
tenant:  "clean, professional"
user:    "watercolor"
project: "__none__"
session: "for-prod"
─────────────────────────────────
merged: "for-prod"
```

The `project` layer has cut off the cascade from above; `session` is inside and stays.

**Write validation in `image_style_set`:**

- `prefix == null || blank` → `invalid_argument` (a dedicated path would have to be created for clearing; not in v1).
- `prefix.length > 500` → `invalid_argument`.
- `scope == USER` without `userId` / `PROJECT` without `projectId` / `SESSION` without `processId` → `invalid_argument`.
- `__none__` as a value is valid — it is a control symbol, not pseudo-clearing.

---

## 6. Title generation

If the caller supplies neither `title` nor `path` and `ai.fenchurch.auto_title_from_prompt = true` (default), the service calls the internal recipe `image-title` via [LightLlmService](light-llm-service.md) before the actual image provider call. The call is negligible compared to the image call (seconds to minutes) (~1-2 s).

**Recipe `_vance/recipes/image-title.yaml`:**

- `engine: jeltz` (for structured JSON output)
- `internal: true` (ignored by the standard recipe selector)
- `params.model: default:fast`
- `params.maxAttempts: 2`
- `params.temperature: 0.2` (deterministic)
- `promptPrefix`: Pebble template with the variable `{{ prompt }}`. Demands JSON `{title, slug}` with constraints:
  - `title`: 2-6 words, Title Case, max 80 characters
  - `slug`: lowercase kebab-case ASCII, 1-30 characters, without leading/trailing hyphen

On `LightLlmException` (schema failure, provider down) the service falls back to the slug `"image"` and logs `INFO`. The image is generated anyway — title-gen failure is never fatal.

**Slug sanitization** additionally in the service: `Normalizer.NFD` + strip combining marks (for `ä → a`), lowercase, kebab, max 30 characters, empty slug → `"image"`.

---

## 7. Path resolution & document storage

**Default path:** `images/<uuid8>-<slug>.png` — `uuid8` is the first 8-char prefix of a freshly generated UUID. Sufficient for practical uniqueness (≈4 billion combinations per slug variant) without unwieldy long paths.

**Caller-supplied path:** used verbatim; an already existing file is **overwritten**. The normal document versioning mechanics archives the previous version (see [document-versioning](document-versioning.md)) — image documents are not excluded from archiving, because rollback is explicitly desired for AI generation.

**Path validation** happens in `DocumentService` — no path traversal outside the project scope, no particular extension is enforced (the provider delivers PNG by default, that is a convention, not a service check).

**Document metadata on the `DocumentDocument`** (set by `DocumentImageDestinationStream`):

| Field | Value |
|------|------|
| `mimeType` | `image/png` (or as reported by the provider) |
| `title` | LLM-generated or caller override |
| `name` | Filename portion of the path, e.g. `a3f9b2c8-watercolor-cat-on-moon.png` |
| `tags` | `["image", "ai-generated", "fenchurch"]` (default; overridable via constructor) |
| `headers.model` | `<provider>:<modelName>` |
| `headers.durationMs` | Provider call duration |
| `headers.aspectRatio` | requested aspect ratio |
| `headers.revisedPrompt` | only if the provider returns a revised prompt (OpenAI does) |
| `headers.altText` | only if explicitly set |
| `storageId` | from `StorageService.store(...)` |

---

## 8. `ai-models.yaml` extension

Existing chat models stay unchanged. New optional top-level fields:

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

**Lookups via `ModelCatalog`** are disjoint:

- `lookup(...)` / `lookupOrDefault(...)` / `listAll(...)` → only `kind: chat` (default). Chat lookups do **not** get image entries back — no pollution of the model picker.
- `lookupImage(...)` / `listAllImages(...)` → only `kind: image`.

`ImageModelInfo` (record) carries the image fields; defaults when a field is missing: `supportedAspectRatios` → `["1:1"]`, `maxPromptChars` → 1000, `timeoutSeconds` → 360, `costPerImage` → empty map (the tracker then counts the call but cannot price it).

**Bundled entries** (in the brain JAR):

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

The Cortecs entry is the only hand-written image entry: Cortecs' `/v1/models` does not list image models, so discovery can never observe it. It dispatches via `OpenAiImageProvider` (sidecar `cortecs/_provider.yaml`, `wireType: openai`); a tenant needs `ai.provider.cortecs.apiKey` **and** `ai.provider.cortecs.baseUrl`, otherwise the call goes to OpenAI proper.

**Aliases** (bundled defaults, overridable in the tenant):

```yaml
ai.alias.default.image:       gemini:gemini-2.5-flash-image
ai.alias.default.image-high:  openai:gpt-image-1
```

The cascade resolution runs through the existing [`AiModelResolver`](llm-resource-management.md) — the resolver knows no image special case, the alias mechanism works for arbitrary keys.

---

## 9. Quota & tracking

### 9.1 `ImageCallRecord`

Append-only collection `image_call_records`:

| Field | Meaning |
|------|-----------|
| `tenantId` | scope |
| `accountId` | username; mirrors `UserDocument.name` |
| `projectId` | mirrors `ProjectDocument.name`; `null` for calls without project context |
| `modelUsed` | resolved `<provider>:<modelName>` |
| `alias` | request-side label, e.g. `default:image-high` |
| `costUsd` | from `ai-models.yaml` `costPerImage[tier]`, can be `null` |
| `qualityTier` | `standard` / `hd` |
| `outcome` | `success` / `timeout` / `provider_error` / `quota_exceeded` / `content_policy` / `cancelled` (fixed vocabulary, Prometheus-cardinality-safe) |
| `at` | wall-clock start of the call |
| `durationMs` | Duration incl. provider + network |

Indexes: `(tenantId, at)`, `(tenantId, accountId, at)`, `(tenantId, projectId, at)`. Retention is not implemented in v1 — cleanup is an operational task.

### 9.2 Quota gate

Before every provider call:

```
verdict = ImageCallTracker.checkQuota(
    tenantId, userId, projectId, processId)
if !verdict.allowed: throw FenchurchException(QUOTA_EXCEEDED, verdict.message)
```

`checkQuota` reads the two settings `ai.fenchurch.daily_images` and `ai.fenchurch.monthly_images` through the cascade `processId → _user_<userId> → projectId → _tenant` (innermost wins, same pattern as `getStringValueUserProjectCascade`). If both values are `<= 0` (or unset): `Verdict.OK`.

If a limit is set, counting is **tenant-wide**: `countByTenantIdAndAtGreaterThanEqual(tenantId, startOfDay)` or `startOfMonth`. If the measured count is `>= limit`: `Verdict(false, "daily"|"monthly", message)`.

**More granular per-account buckets** are v1.1 (separate story). I.e.: a user who puts a strict `daily_images = 10` setting into the `_user_<self>` scope thereby caps the whole tenant to 10 calls/day while active. Bug workaround: users with their own limits should choose realistic numbers that are appropriate tenant-wide.

### 9.3 Metrics

Via `MetricService`:

| Metric | Tags | Meaning |
|--------|------|-----------|
| `vance.fenchurch.calls` | `outcome`, `model` (= alias) | Counter; all calls (success + fail) |

Low cardinality: `model` is the **alias** (`default:image-high`), not the fully resolved provider string.

---

## 10. Heartbeat channel

During the blocking provider call a `ScheduledExecutorService` runs with a default 30 s interval (setting `ai.fenchurch.heartbeat_interval_sec`). On every tick the service emits a `WAITING` status message via [`PROCESS_PROGRESS`](user-progress-channel.md):

```
"Generating image (default:image-high) … 1:30 elapsed"
```

Before the first tick an initial `WAITING` without a timestamp is pushed (so that the UI can see immediately that Fenchurch is on it). On completion (success/failure/cancel) the ticker is cancelled in the `finally` block.

The channel is **ephemeral** (`PROCESS_PROGRESS` convention, see [user-progress-channel](user-progress-channel.md)) — no entry in the conversation history, no persistence.

If the caller supplies no `processId` (e.g. REST call without process context), the heartbeat is omitted entirely — no silent failure.

---

## 11. Settings

| Key | Type | Default | Cascade |
|-----|-----|---------|---------|
| `ai.fenchurch.enabled` | boolean | `true` | Tenant → system |
| `ai.fenchurch.timeout` | int (sec) | from `ImageModelInfo.timeoutSeconds`, else 360 | Process → Project → User → Tenant |
| `ai.fenchurch.default_aspect_ratio` | string | `1:1` | Process → Project → User → Tenant |
| `ai.fenchurch.heartbeat_interval_sec` | int | 30 | Tenant |
| `ai.fenchurch.daily_images` | long | 0 (= unlimited) | Process → User → Project → Tenant |
| `ai.fenchurch.monthly_images` | long | 0 (= unlimited) | Process → User → Project → Tenant |
| `ai.fenchurch.auto_title_from_prompt` | boolean | `true` | Process → Project → User → Tenant |
| `ai.fenchurch.refine_prompts` | boolean | `false` | Process → Project → User → Tenant (v1 placeholder, unread) |
| `ai.fenchurch.style_prefix` | string | empty | Concatenative cascade (Tenant + User + Project + Session) — see §5 |

**Setting forms** under `_vance/setting_forms/`:

- `fenchurch.yaml` — admin tab for the configuration settings (enabled, defaults, quotas, timeout, heartbeat).
- `fenchurch-style.yaml` — slim form only for `style_prefix`, reused in every scope editor (workspace, project, user memory).

---

## 12. Failure modes

All Fenchurch-specific errors are thrown as `FenchurchException(Reason, message)` and mapped by the tool to the JSON error form:

| `Reason` | `error` wire | `retryable` | Trigger / caller reaction |
|----------|--------------|-------------|----------------------------|
| `QUOTA_EXCEEDED` | `quota_exceeded` | `false` | Daily/monthly limit reached. The LLM should point the user to the limit, possibly ask the admin. |
| `PROVIDER_ERROR` | `provider_error` | `true` | Generic provider 5xx / SDK exception. The LLM may retry 1-2×, then try another alias. |
| `TIMEOUT` | `timeout` | `true` | Provider exceeded `timeoutSeconds`. The LLM can retry with `default:image` (fast) or simplify the prompt. |
| `CONTENT_POLICY` | `content_policy` | `false` | Provider rejected the prompt (persons, brands, NSFW). The LLM must rephrase, **not** retry verbatim. |
| `CANCELLED` | `cancelled` | `false` | Process suspended / user abort mid-call. The caller lifecycle decides. |
| `PROMPT_TOO_LONG` | `prompt_too_long` | `false` | Effective prompt (style + worker) > `maxPromptChars` of the model. The LLM shortens or sets `__none__`. |
| `UNSUPPORTED_ASPECT_RATIO` | `unsupported_aspect_ratio` | `false` | Aspect not in `supportedAspectRatios`. The LLM chooses another. |
| `DISABLED` | `disabled` | `false` | `ai.fenchurch.enabled = false` in the scope. Hard stop. |
| `INVALID_CHOICE` | `invalid_choice` | `false` | `image_edit` only: model cannot edit or too many references (§3.5). |

A non-Fenchurch `RuntimeException` (NPE in the provider, config mismatch) is wrapped to `PROVIDER_ERROR` with the original message. `IllegalArgumentException` (caller-side validation: empty prompt etc.) is returned to the tool layer as a `ToolException` — the error path is separate from provider-side errors.

Provider error classification: the service inspects the exception message in lowercase for tokens like `timeout`/`timed out` (→ TIMEOUT), `safety`/`content`/`policy` (→ CONTENT_POLICY), `cancel` (→ CANCELLED). Weaker than a typed provider SDK mapping — but langchain4j delivers no consistent error taxonomy for image models, so this heuristic is the pragmatic cut.

---

## 13. Engine manual & discovery

`_vance/manuals/image-generation.md` is the authoritative engine manual:

- Tool contract with examples for all tools.
- Style layer explanation: when `image_style_set` with the default scope `session`, when broader.
- Aspect ratio cheat sheet (use case → ratio).
- Latency expectations (fast 3-10 s, quality 15 s - 5 min).
- Anti-patterns: style tokens in prompt AND layer, aspect ratio in the prompt text, loop generation for a "better" image, PII/brands in prompts.
- Error mapping with user-facing reactions.

The YAML front matter `triggers:` contains German and English keywords (Bild erzeugen, generate image, illustration, draw, Logo, …) — the [discovery catalog](how-do-i.md) finds the manual via `how_do_i('Bild erzeugen')` without special wiring.

**Hooks in engine prompts** that point to `manual_read('image-generation')`:

- `arthur-prompt.md` — a block of its own, "Generating images", between "Saving files" and "Inbox vs. chat".
- `eddie-prompt.md` — a block "Generating images" at the same point.
- `ford-prompt.md` — entry in the existing `embed-*` list, with the explicit hint "different problem from `embed-images`".

Marvin worker prompts do **not** get the hook — Marvin spawns workers via recipes; the recipes (e.g. `creative_writer.yaml` or similar) decide themselves whether the worker LLM should access the manual. The generic worker system stays slim.

---

## 14. What Fenchurch does NOT do (v1)

Explicitly excluded from the scope, so that expectations are clear:

- **Inpainting / masking** (`image_edit` with a mask). Image-to-image without a mask exists (§3.5); a mask is a later extension of the `AiImageModelProvider` interface. No look-ahead in the code.
- **`image_variation(path, prompt)`** — variation of an existing image without a prompt-driven edit. The same extension pattern.
- **`n_images > 1`** per tool call. Bulk generation runs via Marvin plans (one WORKER child per image, parallelized over lanes).
- **Self-hosted image providers** (Stable Diffusion via vLLM/ComfyUI/Automatic1111). The provider interface is open for extension, no provider in v1.
- **LLM prompt refinement pass** between worker prompt and image provider. The setting `ai.fenchurch.refine_prompts` is a reserved placeholder.
- **History mining for style.** The style layer is explicit — user or LLM (via tool) set it. No automatic extraction from recent turns.
- **Style presets** (`logo`, `book-cover`, `diagram` as named bundles). v1 only free text.
- **Embedding models in `ai-models.yaml`** with `kind: embedding`. Embedding stays external for now, a possible refactor is a story of its own.
- **Central `ProgressTickerService`** for long-running operations. Fenchurch uses inline heartbeats; refactor as soon as a second consumer (codegen long run, workflow external wait) wants to share the pattern.
- **Per-account quota buckets.** v1 counts tenant-wide; per-account math comes with the general quota refactor.
- **Hard cap on concurrent Fenchurch calls per pod.** The lane lock per process serializes sufficiently for v1; a pod-wide semaphore with the setting `ai.fenchurch.max_concurrent_per_pod` is possible as a later extension.

---

## 15. Status & phased rollout

| Phase | Result | Status |
|-------|----------|--------|
| **F1** | Provider abstraction: `AiImageModelProvider`, `AiImageService`, `AiImageConfig`, `ImageDestinationStream` + `DocumentImageDestinationStream`, `DocumentService.createOrReplaceBinary`, `ModelCatalog` extension (`kind: image`, `ImageModelInfo`, `lookupImage` / `listAllImages`) | done |
| **F2** | Concrete providers: `OpenAiImageProvider` + `GeminiImageProvider` (langchain4j `OpenAiImageModel` / `GoogleAiGeminiImageModel`) | done |
| **F3** | Service layer: `FenchurchStyleService`, `ImageCallRecord` + repository + `ImageCallTracker`, `FenchurchService`, recipe `image-title.yaml`, tools `image_generate` / `image_style_set` / `image_style_get` / `image_style_prompt` | done |
| **F4** | UX & discovery: setting forms `fenchurch.yaml` + `fenchurch-style.yaml`, engine manual `image-generation.md`, hooks in Arthur/Eddie/Ford prompts, engine catalog `engines.md` refined | done |
| **F5** | Spec (this doc), opt-in E2E test in `qa/ai-test/` against a real provider API | spec done; E2E open (needs API key setup) |
| **F6** *(v1.1+)* | Bulk optimizations, per-account quota buckets, central `ProgressTickerService`, optional self-hosted provider | open |
| **F7** | OpenRouter gateway: dedicated `OpenRouterImageProvider` (documented image API, native `aspect_ratio`, `usage.cost` booking via `effectiveCostUsd`), instance dispatch in `AiImageService` (`getInstanceName()`), `ImageMimeTypeSniffer` against gateway JPEG/WebP, 23 curated `kind: image` docs + sidecar + credential form for the bundled instance `openrouter`, live test `OpenRouterImageGatewayLiveTest` (`@Tag("manual")`) | done |
| **F8** | Image-to-image: `AiImageModelProvider.edit()` (default fail-closed; OpenRouter `input_references`, OpenAI/Gemini langchain4j `edit()`), `ImageReference` as provider-agnostic form, `ImageModelInfo.maxInputReferences` catalog gate (+ `maxInputReferences` in all image model docs, from the live descriptors), `FenchurchService.editImage` with reference resolution through the attachment pipeline, `image_edit` tool, composer id hint as a bridge from chat attachments to the tool, `INVALID_CHOICE` reason | done (verified live against OpenRouter 2026-10-05) |

**Tests:** 112 unit tests green; `BundledSettingFormsTest` validates the two forms; `ModelCatalogTest` pins the bundled image models (`gpt-image-1`, `gemini-2.5-flash-image`, `imagen-3.0-generate-002`).

---

## 16. Design decisions (settled)

Recorded for future spec readers:

- **Tool, not engine** — the single-shot character does not justify a ThinkProcess lifecycle. Pattern like Discovery / Follow-Up / Fook.
- **Sync, not async** — vision feedback loops and multi-step pipelines (image → caption) need the image in the same turn. Async would break the sequence; quality latency is made visible via heartbeats.
- **Aliases `default:image` + `default:image-high`** — consistent with `default:fast` / `default:analyze` / `default:deep`. Quality axis exclusively via alias, no additional tool parameter (avoids orthogonal configuration axes that the LLM can combine wrongly).
- **Concatenative style cascade** — style builds up additively, hence different from the standard setting cascade. The `__none__` sentinel is the escape hatch.
- **Default scope `session` for `image_style_set`** — safest default, no spillover. Broader scopes via the permission check of the `SettingService` layer.
- **Title generation via LightLlm, not an engine worker** — recipe `image-title` is `internal: true`, costs a small extra call (~1-2 s, negligible relative to the image call). Toggle via `ai.fenchurch.auto_title_from_prompt`.
- **Quota: own `ImageCallTracker`, not a generic `AiCallTracker`** — image calls are per image, not per token. A generic tracker is a refactor story of its own.
- **`kind: chat | image` discriminator in `ai-models.yaml`** — disjoint lookups, no pollution of the chat model picker by image entries.
- **`ImageDestinationStream` as write-target abstraction** — providers know no document model. On `close()` everything commits in one `DocumentService.createOrReplaceBinary` call.
- **Engine hook only in user-facing engines (Arthur, Eddie, Ford)** — worker recipes link manuals themselves via `manualPaths`, no mandatory hook in the generic Marvin worker system.
