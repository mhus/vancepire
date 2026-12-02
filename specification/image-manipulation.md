# Vancetope — Image Manipulation Tools

> Pure-Java image editing on already existing document assets. Complements [Fenchurch](fenchurch-service.md): where Fenchurch produces a **new** image, these tools manipulate an **existing** one. Implemented as `ImageManipulationService` + a tool set in `vance-brain`, built in parallel to Fenchurch, but without an LLM/provider layer — all processing runs locally in the pod via the [Scrimage](https://sksamuel.github.io/scrimage/) library.
>
> Seven tools are in the default tool inventory of every engine: `image_crop`, `image_resize`, `image_rotate`, `image_flip`, `image_adjust`, `image_filter`, `image_auto_enhance`. The write target is always a document path — on overwrite document versioning applies automatically, so every manipulation leaves a restorable previous version behind.
>
> See also: [fenchurch-service](fenchurch-service.md) | [document-versioning](document-versioning.md) | [settings-system](settings-system.md) | [user-progress-channel](user-progress-channel.md)

---

## 1. Purpose & delineation

**Problem.** Fenchurch delivers fresh images. As soon as they lie in the document store, Vancetope needs just as clean a path to **edit** them — deterministically, fast, without an external API call and without the LLM having to write Python code or use an external tool for it. Typical cases:

- Chat user: "Crop the image to the upper left quadrant", "Make it black and white", "Enlarge that to 1920×1080".
- Magrathea workflows: normalize an image asset (generate thumbnails, uniform aspect ratio) before it goes into the final document.
- Document pipelines: auto-enhance ingested photo scans, rotation by EXIF hint, filter pass for style consistency.

Image manipulation, just like image generation, is **a single-shot operation** without multi-turn reasoning. A worker engine would be overkill. The pattern follows Fenchurch's architecture exactly: a Spring `@Service` called by a tool class, sync, blocking, with heartbeats via [PROCESS_PROGRESS](user-progress-channel.md) for longer operations.

**Solution.** Three building blocks:

- `ImageManipulationService` — the one entry point. One method per tool. Does load → op → write incl. quota-light (counter), limit check, format inference, heartbeats.
- `ImageManipulationTools` — seven tool classes, each a thin wrapper around a service method (same style as `ImageGenerateTool`).
- Manuals (follow after implementation) — explain to the LLM *when* which tool applies and *which* parameters are worthwhile.

**What it is not:**

- **Not a new image generator.** If nothing is there, the LLM calls `image_generate` (Fenchurch). These tools need a document path as input.
- **No WebP/HEIC support.** Pure Java via `javax.imageio` — PNG, JPEG, GIF, BMP. WebP would mean `scrimage-webp` with libwebp JNI; that is **explicitly excluded** on day 1, because it binds the pod image to glibc and the build complexity is not worth it. WebP input is rejected with a clear `format_unsupported` error.
- **No AI enhancement / upscaling / restoration.** Auto-enhance is classical (histogram stretch + gamma + saturation), no ML. If real AI upscaling is wanted later, it comes as a separate tool (`image_enhance_ai`) with a provider call — separate cost class, separate quota.
- **No inpainting / outpainting / variation.** That conceptually belongs to Fenchurch (see §1 there — reserved as an extension path).
- **No batch tool.** Several manipulations in one call → several tool calls. Marvin / Magrathea parallelize via lanes, not via collective APIs.
- **No format conversion as a tool of its own.** Output format follows input. Whoever wants JPEG → PNG regenerates it (Fenchurch) or copies via `document_copy`.
- **No watermark / annotation in v1.** Easily retrofitted with Scrimage; nevertheless not in the v1 inventory.

---

## 2. Architecture

```
┌─ Engine (Arthur / Eddie / Marvin worker / …) ─────────────────────┐
│                                                                   │
│  Tool call image_crop({path, x, y, width, height})                │
│       │                                                           │
│       ▼                                                           │
│  ImageCropTool ─── delegate ───┐                                  │
│                                 │                                 │
└─────────────────────────────────┼─────────────────────────────────┘
                                  ▼
┌─ ImageManipulationService (per pod) ──────────────────────────────┐
│                                                                   │
│  1. validate request (path exists, params well-formed)            │
│  2. resolve source DocumentDocument via DocumentService           │
│  3. ensure mimeType ∈ {png, jpeg, gif, bmp}                       │
│  4. read bytes (StorageService.read), enforce maxInputBytes       │
│  5. ImmutableImage.loader().fromBytes(bytes)                      │
│  6. ProgressEmitter.emitStatus(WAITING, "Cropping image …")       │
│  7. start heartbeat scheduler (every 2 s)                         │
│  8. apply operation (Scrimage call)                               │
│  9. enforce maxOutputDimension                                    │
│ 10. encode to outputFormat (= inputFormat)                        │
│ 11. write via DocumentService.createOrReplaceBinary               │
│       → triggers document-versioning archive-on-write             │
│ 12. cancel heartbeat                                              │
│ 13. record metric vance.image.tools.calls{tool, outcome}          │
│ 14. return ToolResult { path, mimeType, width, height, sizeBytes }│
│                                                                   │
└───────────────────────────────────────────────────────────────────┘
                                  │
                                  ▼
                  DocumentDocument(path, mime, dimensions)
                                  │
                                  ▼
          Web/foot/mobile UI sees the new version immediately,
          the previous version lies in document_archives.
```

Pure Java, no provider layer. There is no `ImageManipulationProvider`, because there is no choice of vendor — Scrimage is the only implementation. If the feature ever needs more filters, they come as methods in the service, not as a new provider.

---

## 3. Library & dependencies

Exactly two artifacts in `vance-brain/pom.xml`:

```xml
<dependency>
    <groupId>com.sksamuel.scrimage</groupId>
    <artifactId>scrimage-core</artifactId>
    <version>4.x.x</version>
</dependency>
<dependency>
    <groupId>com.sksamuel.scrimage</groupId>
    <artifactId>scrimage-filters</artifactId>
    <version>4.x.x</version>
</dependency>
```

**Explicitly excluded:**

- `scrimage-webp` — brings libwebp as a JNI binary. No need in v1, would bind the pod build image to glibc.
- `scrimage-formats-extra` — brings additional readers that we do not need.
- `scrimage-scala_*` — Scala module; we are pure Java.

Rationale in one sentence: **pod images stay glibc-free and native-lib-free**. If WebP ever becomes a need, that is a deliberate step with a discussion about the base image, not a drive-by.

Scrimage `core` since major version 4 is pure Java, no Scala runtime on the classpath. The `ImmutableImage` API fits the Vancetope pattern *load → transform → write* — every operation returns a new `ImmutableImage`, no hidden mutation on a shared `BufferedImage` instance.

---

## 4. Tool API

All seven tools are in the default tool inventory, without a recipe whitelist.

Common fields that every tool has:

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `path` | string | ✓ | Source document path. Must exist, MIME must be ∈ {png, jpeg, gif, bmp}. |
| `targetPath` | string | ✗ | If set and `≠ path`: the result is written as a **new** document under `targetPath` (no archive of the source). If `null` or `== path`: the source is overwritten, document versioning archives the old version. |

Success response for **every** tool (uniform):

```json
{
  "path": "images/cat.png",
  "mimeType": "image/png",
  "width": 800,
  "height": 600,
  "sizeBytes": 412104,
  "durationMs": 184
}
```

Error response (typed map, no throw — same style as Fenchurch):

```json
{
  "error": "format_unsupported|parameter_invalid|not_an_image|source_not_found|limit_exceeded|target_blocked|processing_error",
  "message": "User-readable explanation",
  "retryable": false
}
```

`retryable` is fixed per `error` value. `processing_error` is the only one with `retryable: true` (transient IO/decoder glitches).

### 4.1 `image_crop`

Cuts out a rectangular area. Coordinates in pixels, origin top left.

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `x` | int | ✓ | Left edge, `0 ≤ x < imageWidth`. |
| `y` | int | ✓ | Top edge, `0 ≤ y < imageHeight`. |
| `width` | int | ✓ | `> 0`, `x + width ≤ imageWidth`. |
| `height` | int | ✓ | `> 0`, `y + height ≤ imageHeight`. |

Implementation: `image.subimage(x, y, width, height)`.

### 4.2 `image_resize`

Changes the dimensions. Five modes.

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `mode` | enum | ✗ | `exact` (default) / `width` / `height` / `cover` / `contain`. |
| `width` | int | conditional | Mandatory for `exact`, `width`, `cover`, `contain`. |
| `height` | int | conditional | Mandatory for `exact`, `height`, `cover`, `contain`. |
| `background` | string | ✗ | Only for `contain`: hex color for padding, e.g. `#ffffff`. Default `#00000000` (transparent for PNG, black for JPEG). |

Mode behavior:

- `exact` — `image.scaleTo(w, h)`. Distorts if the aspect ratio does not fit.
- `width` — scales to `width`, height proportional. `image.scaleToWidth(w)`.
- `height` — scales to `height`, width proportional. `image.scaleToHeight(h)`.
- `cover` — fills the box, cuts off the overhang. `image.cover(w, h)`.
- `contain` — fits into the box, padded with `background`. `image.fit(w, h, Color)`.

Both output dimensions are checked against `image.tools.max_dimension` (default 8192).

### 4.3 `image_rotate`

Rotation by an arbitrary angle.

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `degrees` | number | ✓ | Rotation angle clockwise. Allowed: any value; for `90`/`180`/`270` the service uses `image.rotateLeft()`/`.rotateRight()`/`.flip()` combinations (lossless), for other angles `image.rotate(Radians.fromDegrees(d), background)`. |
| `background` | string | ✗ | Background color for the area that arises from rotation. Default `#00000000` (transparent for PNG, white for JPEG). |

### 4.4 `image_flip`

Mirroring.

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `axis` | enum | ✓ | `horizontal` (left↔right) / `vertical` (top↔bottom). |

Implementation: `image.flipX()` / `image.flipY()`.

### 4.5 `image_adjust`

Combined tone/color adjust. Only the explicitly set fields are applied; fields not set leave the channel unchanged.

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `brightness` | number | ✗ | `-1.0 … +1.0`. `0` = neutral. `+0.2` ≈ clearly brighter. |
| `contrast` | number | ✗ | `-1.0 … +1.0`. `0` = neutral. |
| `saturation` | number | ✗ | `-1.0 … +1.0`. `-1.0` = grayscale, `0` = neutral, `+1.0` = very strongly saturated. |
| `gamma` | number | ✗ | `0.1 … 5.0`. `1.0` = neutral. Values `< 1.0` brighter (higher lights), `> 1.0` darker. |

At least **one** field must be set, otherwise `parameter_invalid`.

The order of application is fixed: `gamma → brightness → contrast → saturation`. Documented so that the LLM knows what happens when it sets several values at once.

### 4.6 `image_filter`

Dispatcher for effect filters with its own parameter set per filter.

| Field | Type | Required | Meaning |
|------|-----|---------|-----------|
| `filter` | enum | ✓ | Name from the table listed below. |
| `params` | object | ✗ | Filter-specific parameters. Without it: sensible defaults. |

Available filters v1:

| `filter` | Params | Default params | Scrimage class |
|----------|--------|----------------|-----------------|
| `blur_gaussian` | `radius` (1–50) | `radius=5` | `GaussianBlurFilter` |
| `sharpen` | — | — | `SharpenFilter` |
| `grayscale` | — | — | `GrayscaleFilter` |
| `sepia` | — | — | `SepiaFilter` |
| `invert` | — | — | `InvertFilter` |
| `edge` | — | — | `EdgeFilter` |
| `emboss` | — | — | `EmbossFilter` |
| `posterize` | `levels` (2–8) | `levels=4` | `PosterizeFilter` |
| `solarize` | — | — | `SolarizeFilter` |
| `threshold` | `threshold` (0–255) | `threshold=128` | `ThresholdFilter` |

Deliberately a dispatcher instead of ten tools: scaling via the manual that brings the table, instead of via the tool list — otherwise we destroy LLM context efficiency. New filters are added here without new tool classes arising.

**Day-1 delineations of the filter set:** no `blur_box` (Scrimage 4.3.0 has `BoxBlurFilter` only in the `thirdparty/jhlabs/` namespace, not in the maintained `com.sksamuel.scrimage.filter` surface — we do not bring it in through the JHLabs door); no `intensity` parameter for `sepia` (Scrimage's `SepiaFilter()` is parameterless). Both gaps are v2 material, if a user asks for them.

### 4.7 `image_auto_enhance`

The magic wand. No parameter apart from source/target.

Implementation — see §5.

---

## 5. Auto-enhance algorithm

A classical auto-levels chain, deterministic, without an external call. Sequence of steps:

1. **Build a histogram** over all three RGB channels separately, 256 bins.
2. **Percentile clip** — for every channel find the lower and upper `0.5 %` of pixel volume. These values are `low`/`high`.
3. **Stretch linearly** per channel: `out = clamp((in - low) * 255 / (high - low), 0, 255)`. If `high - low < 8` (extremely flat channel, e.g. a monochrome background): skip for this channel, otherwise posterization artifacts arise.
4. **Gamma correction** `0.95` — slightly brighter in the midtones, compensates the perception after the stretch.
5. **Saturation +10 %** via HSB conversion. Limited to `1.0`.

Implementation: not a Scrimage composite (Scrimage has **no** auto-levels), but histogram code on `BufferedImage` (via `ImmutableImage.awt()`) + `image.filter(new BrightnessFilter(...))` etc. for the sub-steps.

This chain is deliberately conservative — it improves flat images, leaves good images largely alone. More aggressive pipelines (auto-WB, auto-exposure) are v2 material.

**Settings** (cascade `tenant → project`, read per call):

| Setting | Default | Meaning |
|---------|---------|-----------|
| `image.tools.auto_enhance.percentile_clip` | `0.005` | Percentile value for lows/highs. `0.0` = exact min/max (risky for spikes), `0.02` = aggressive. |
| `image.tools.auto_enhance.gamma` | `0.95` | Gamma factor after the stretch. `1.0` effectively deactivates. |
| `image.tools.auto_enhance.saturation_boost` | `0.10` | Saturation plus. `0.0` deactivates. |

A tenant setting `… = 0.0` is just as valid as an override pipeline with more aggressive values.

---

## 6. Format & output

**Output format follows input format.** A `cat.png` stays PNG, a `photo.jpeg` stays JPEG. Rationale: no tool should change the MIME as a side effect (document renderers, RAG index, RSS sniffers etc. depend on the MIME).

JPEG quality: fixed `0.92` (Scrimage `JpegWriter().withCompression(92)`). Configurable in v2.

PNG encoding: PNG with alpha preservation. Scrimage `PngWriter` default.

GIF/BMP: read+write round trip, no optimization; rarely relevant in practice.

**If the input has an unsupported MIME** (e.g. `image/webp`, `image/heic`, `application/pdf`): `format_unsupported` error, no conversion attempt. If the document path is not an image at all (plain text, JSON, …): `not_an_image`.

---

## 7. Limits & protection

All limits are hard reject boundaries, no auto-downscales.

| Limit | Default | Setting key |
|-------|---------|-------------|
| Max input bytes | 20 MB | `image.tools.max_input_bytes` |
| Max input dimension (width or height) | 8192 px | `image.tools.max_input_dimension` |
| Max output dimension (width or height) | 8192 px | `image.tools.max_output_dimension` |
| Max output bytes | 30 MB | `image.tools.max_output_bytes` |

Cascade: `tenant → project`. A project setting may be stricter than the tenant, but not looser (`SettingService` validation on write).

Exceeding → `limit_exceeded` error with the concrete limit in `message`.

Background: a single 30000×30000 PNG can eat several GB as an unpacked pixel buffer and kill the pod heap. The limits are not there to harass users, but for pod stability.

---

## 8. Error handling

Error classes are fixed and typed in the tool response (see §4):

| `error` | retryable | Trigger |
|---------|-----------|----------|
| `source_not_found` | false | `path` does not exist in the current project. |
| `not_an_image` | false | The document exists, but is not typed as an image (`mimeType` does not start with `image/`). |
| `format_unsupported` | false | MIME is an image, but not in {png, jpeg, gif, bmp}. Incl. WebP, HEIC, SVG, TIFF. |
| `parameter_invalid` | false | Parameter validation: crop box outside, resize without dimensions, `image_adjust` without a set field, filter `filter` enum unknown, etc. |
| `limit_exceeded` | false | Input too large, output would be too large. `message` names the limit. |
| `target_blocked` | false | `targetPath` points to an existing document of another type, or to a protected path. |
| `processing_error` | true | Decoder error, IO glitches, unexpected `IOException` during the Scrimage op. Log with stack trace, tool result anonymized. |

`retryable: true` means: the LLM may start a second attempt without asking back. `false` means: change the plan, do not blindly repeat.

---

## 9. Service architecture

`ImageManipulationService` lives in `vance-brain/src/main/java/de/mhus/vance/brain/image/`. One method per tool, common steps in an `executeOp(...)` helper:

```java
@Service
public class ImageManipulationService {

    public ToolResult crop(CropRequest req, ToolContext ctx) {
        return executeOp(req.path(), req.targetPath(), ctx, "crop",
            img -> img.subimage(req.x(), req.y(), req.width(), req.height()));
    }

    public ToolResult resize(ResizeRequest req, ToolContext ctx) { … }
    public ToolResult rotate(RotateRequest req, ToolContext ctx) { … }
    public ToolResult flip(FlipRequest req, ToolContext ctx) { … }
    public ToolResult adjust(AdjustRequest req, ToolContext ctx) { … }
    public ToolResult filter(FilterRequest req, ToolContext ctx) { … }
    public ToolResult autoEnhance(AutoEnhanceRequest req, ToolContext ctx) { … }

    private ToolResult executeOp(
        String sourcePath,
        @Nullable String targetPath,
        ToolContext ctx,
        String opName,
        Function<ImmutableImage, ImmutableImage> op
    ) {
        // 1. resolve source DocumentDocument
        // 2. validate mime, size, dimensions
        // 3. load ImmutableImage
        // 4. emit PROCESS_PROGRESS, start heartbeat
        // 5. apply op
        // 6. validate output dimensions/bytes
        // 7. encode to inputFormat
        // 8. write via DocumentService.createOrReplaceBinary
        // 9. cancel heartbeat, record metric
        // 10. return ToolResult
    }
}
```

The tool classes are thin wrappers:

```java
@Component
public class ImageCropTool implements VanceTool {
    @Override public String name() { return "image_crop"; }
    @Override public ToolResult run(Map<String, Object> args, ToolContext ctx) {
        return service.crop(CropRequest.from(args), ctx);
    }
}
```

DTOs (`CropRequest`, `ResizeRequest`, …) are records in the same package; they are **not** in `vance-api`, because they are only a tool-internal argument shape and do not run over the WS protocol.

`ImageManipulationService` calls `DocumentService` (data sovereignty over documents) and `StorageService` (indirectly via `DocumentService`). No direct Mongo access. Document versioning comes automatically via the `createOrReplaceBinary` path — the service here need not know anything about it.

---

## 10. Heartbeats

Operations under ~500 ms are the rule (crop, flip, adjust, small resize). Resize to 8000×8000, Gaussian blur with `radius=30`, rotation by non-rectangular angles: up to ~5 s.

Threshold for heartbeat emission: operation starts → `ProgressEmitter.emitStatus(WAITING, "<opName> image …")` directly. If not finished after 2 s: another status heartbeat every 2 s. Exactly like [Fenchurch](fenchurch-service.md) §10 — the web UI renders the spinner without the tool result having to be finished.

---

## 11. Metrics

Exactly two meters (see the `MetricService` convention in CLAUDE.md):

- **`vance.image.tools.calls`** — counter. Tags: `tool` (e.g. `image_crop`, `image_filter:blur_gaussian` — for `image_filter` the filter name is appended as a suffix with `:`, low cardinality because enum), `outcome` (`success`, `format_unsupported`, `parameter_invalid`, `not_an_image`, `source_not_found`, `limit_exceeded`, `target_blocked`, `processing_error`).
- **`vance.image.tools.duration`** — timer. Tag: `tool` (same scheme as above). Ends at every outcome, not only success.

No paths, no document IDs, no user IDs as a tag — cardinality explosion. If someone wants to see the volume per project, the aggregation layer (Grafana, own pipeline) writes that on afterwards.

---

## 12. Settings (cascade `tenant → project`)

| Setting key | Type | Default | Meaning |
|-------------|-----|---------|-----------|
| `image.tools.enabled` | bool | `true` | Master switch. `false` → all seven tools answer with a `disabled` outcome (not in §8 as an error class, but as a counter outcome with a user hint). |
| `image.tools.max_input_bytes` | long | `20_000_000` | See §7. |
| `image.tools.max_input_dimension` | int | `8192` | See §7. |
| `image.tools.max_output_dimension` | int | `8192` | See §7. |
| `image.tools.max_output_bytes` | long | `30_000_000` | See §7. |
| `image.tools.auto_enhance.percentile_clip` | double | `0.005` | See §5. |
| `image.tools.auto_enhance.gamma` | double | `0.95` | See §5. |
| `image.tools.auto_enhance.saturation_boost` | double | `0.10` | See §5. |

Setting form under `_vance/setting_forms/image-tools.yaml` (form engine like the Fenchurch settings — same style as [setting-forms](setting-forms.md)).

---

## 13. Manuals (follow after implementation)

The tools need manuals — concise, loaded explanations of *when* which call is right and which parameter magnitudes make sense. Convention from CLAUDE.md → section "Prompts and manuals":

- **Routing manual** `vance-brain/src/main/resources/vance-defaults/manuals/image-tools/image-manipulation.md` — lists the seven tools with one-liner triggers, refers to the detail manuals.
- **Detail manuals** per logical group:
  - `image-geometry.md` — `image_crop`, `image_resize`, `image_rotate`, `image_flip`. With concrete examples for aspect-ratio concerns, `cover` vs. `contain`, EXIF rotation caveats.
  - `image-color.md` — `image_adjust`, `image_auto_enhance`. With hints on when `image_auto_enhance` suffices and when a manual adjust is better.
  - `image-filter.md` — `image_filter`. With a filter table (effect + sensible parameter ranges) and anti-examples ("do not use `sepia` for a pure black-and-white conversion — take `grayscale`").

Prompt hooks in the engine prompts (Arthur, Eddie, Ford) are then one per detail manual; the routing manual itself need not be referenced in the prompt, because `manual_read('image-geometry')` can be addressed directly. Discovery (`how_do_i`) finds the manuals automatically.

Manuals are written **after** the tools are implemented — otherwise we document behavior that can still flip during the build.

---

## 14. Day-1 scope delineation

What is **not** in v1 (with a one-sentence rationale, so that it is clear whether it is parked or rejected):

- **WebP / HEIC / SVG / TIFF read+write** — parked, comes only with real need and an accepted native-lib footprint.
- **Watermark / text overlay** — parked, easily retrofitted with Scrimage, but no urgent use case.
- **Composite (joining several images)** — parked; Vancetope workflows so far produce no collective need.
- **AI enhancement / upscaling / restoration** — deliberately separate; a tool family of its own with a provider call, its own quota.
- **Batch operations in one call** — rejected; several tool calls in a row are the right granularity from the LLM's view.
- **Auto-EXIF rotation on read** — parked; when foot/web users deliver photo uploads, that can flip. Currently we rely on the document path without rotation magic.
- **Format convert as a tool of its own** — rejected; output follows input, conversion runs via regenerate (Fenchurch) or `document_copy`.

---

## 15. Open points

- **EXIF preservation.** Scrimage does not guarantee preserving EXIF on the round trip. Irrelevant for pure generated images, relevant for user uploads. A concrete decision comes when the first user photo runs through the system.
- **Animated GIFs.** Scrimage handles only the first frame. Output is static. If that hurts: later `scrimage-formats-extra` or loop logic of our own. Day 1: first frame, documented in the manual.
- **Color space.** We assume sRGB. Adobe RGB or ProPhoto images are rendered without conversion (Scrimage default). No practical problem so far.
