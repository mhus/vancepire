# Vancetope — Document Kind `qrcode`

> Specifies the **`qrcode`** payload for documents whose body is a QR code payload (typically a URL), rendered as a scannable symbol. On the server a name-only kind (like `formula`): there is no structural codec and nothing to validate — the entire interpretation of the body lies in the client renderer.
> See also: [doc-kind-chart](doc-kind-chart.md) | [doc-kind-diagram](doc-kind-diagram.md) | [inline-and-embedded-content](inline-and-embedded-content.md) | [web-ui](web-ui.md)

---

## 1. Purpose

Use cases: a shared URL as a scan code (invite, guest Wi-Fi, login link), a vCard or Wi-Fi string, a short text as a physically scannable artifact. Stored as a project document, inline in the chat (fence) or embedded via document reference.

Distinctions:
- **`text` / `markdown`**: whoever is only meant to read the text does not need a symbol. `qrcode` exists for the transition screen → camera.
- **`image`**: a QR code stored as PNG is a binary artifact — not editable, not meaningfully versionable. `qrcode` stores the *data* and re-renders the symbol on every open.
- **Link shortener / tracking**: explicitly out. Vance generates the code on the client side; no request goes outward (the same principle as `web-grab` reversed: no outgoing requests through rendering).

**Design principle — the body is the payload.** No nested schema: the document content is the text to encode, render options are flat front-matter keys. This keeps the raw document readable, an LLM can produce it in a single `doc_write`, and editing in the raw editor is self-explanatory — typing the URL is the editing. YAML/JSON forms exist only for consistency with the other kinds (the `content` key carries the payload), markdown is the recommended form.

**Design principle — client-only rendering, lenient.** The server generates no image bytes and validates nothing (name-only KindHandler); an overlong payload fails only at render time with a clear error message. Unknown option keys and malformed values silently fall back to their defaults — a QR document always renders if the payload fits into a symbol (~3 kB upper limit of the QR format), instead of dying over a typo in `ecc:`.

**What this spec determines:**
- The three storage forms (markdown front matter, YAML, JSON) and the bare-payload form.
- The closed options list (`label`, `size`, `margin`, `ecc`, `dark`, `light`) including normalization (clamping, fallbacks).
- The inline fence form in the chat including fence parameters.
- The web UI activation: `QrCodeView` + `qrcode` npm package, registration in kind registry and renderer registry.

**What it does not determine:**
- Server-side QR image generation (export/REST). The PNG download happens in the browser from the canvas.
- Barcodes of other symbologies (EAN, Code128, DataMatrix) — a kind of its own, if ever asked for.
- Dynamic payloads (templates, server short links), QR with logo overlay, analytics.
- Foot CLI rendering (the TUI shows the raw text; an ASCII QR is conceivable, but secondary).

## 2. Data model

There is no typed server document. The client (`qrcodeCodec.ts`) lifts the body into the following model:

| Field    | Type     | Required | Meaning                                                         |
|----------|----------|---------|------------------------------------------------------------------|
| `payload`| `string` | yes     | The encoded text. Empty → empty state instead of a symbol.     |
| `label`  | `string` | no      | Caption below the symbol. Default `""`.                          |
| `size`   | `number` | no      | Canvas size in px, clamped 64–2048. Default `320`.              |
| `margin` | `number` | no      | Quiet zone in modules, clamped 0–16. Default `4`.               |
| `ecc`    | `enum`   | no      | `low` \| `medium` \| `quartile` \| `high`. Default `medium`.    |
| `dark`   | `string` | no      | Module color (HTML hex `#rgb`/`#rrggbb`). Default `#000000`.    |
| `light`  | `string` | no      | Background (HTML hex). Default `#ffffff`.                       |

Normalization: `size`/`margin` are rounded to integers and clamped into the range; unknown `ecc` values and non-hex colors fall back to the default. All silent — no codec error, no banner.

## 3. Form mapping

### 3.1 Markdown (recommended)

Front matter (`---` fence) carries `kind: qrcode` + flat option keys; the body **after** the closing fence is the payload:

```markdown
---
kind: qrcode
label: Team invite
size: 512
ecc: high
---
https://example.com/invite
```

Values are read as flat `key: value` lines (quoting as in `list`); a body without front matter is the complete payload. The markdown form has **no** `content` key — the payload is the body.

### 3.2 YAML / JSON

Canonical `$meta` form as for all kinds; the payload is in the `content` key:

```yaml
$meta:
  kind: qrcode
content: https://example.com/invite
label: Team invite
```

```json
{ "$meta": { "kind": "qrcode" }, "content": "https://example.com/invite" }
```

### 3.3 Detection

The client sniffs the form: body starts with `---` → markdown; with `{` → JSON; contains a line-initial `$meta:` or `content:` → YAML; otherwise the entire (trimmed) body is the payload. Free-text payloads with `key: value`-like lines are thereby **not** misinterpreted — YAML parsing applies only to the unambiguous top-level markers, and a YAML parse error falls back to bare payload. `content:` at the start of a line in free text is the one deliberate borderline case: it is read as YAML form, which in the result yields the same.

### 3.4 Inline fence (chat)

A ```` ```qrcode ```` fence; the fence body is the payload, options as fence parameters (` ```qrcode size=512,ecc=high `) — the same key list as in §2, syntactically the `parseFenceLang` standard (`key=value`, comma-separated).

## 4. Web UI activation

- **Rendering**: `QrCodeView.vue` (`kindViews/`), canvas rendering via the npm package `qrcode` (MIT). Modes `editor` / `inline` / `embedded` — the same three-mode contract as MapView/FormulaView. Read-only in all modes; the PNG download reads the canvas (`toDataURL`), no server round trip.
- **Cortex**: registration in `builtInKinds.ts` with an identity codec (`parse`/`serialize` = string) — the view/edit toggle shows rendered symbol vs. raw CodeEditor. Match on `kind === "qrcode"` and text mime (markdown/plain/yaml/json); binary mimes deliberately fall through.
- **Chat/embeds**: entry in `kindRenderers/registry.ts` for both channels; icon `🔳`, label "QR Code".
- **i18n**: `kindViews.qrcode.*` (empty/error/canvasLabel/download) in `en` + `de`.
- **Server**: name-only `KindHandler` in `BuiltInKindHandlers` (like `formula`) — registers the name for the `doc_write`/`doc_create_kind` schemas, no validation. Manual `kind-qrcode.md`, help `doc-kind-qrcode.md`.

## 5. Outlook (not v1)

- Export as SVG instead of/alongside PNG.
- Foot CLI: ASCII QR rendering in the TUI.
- `qrcode` as a block fence in the WorkPage editor (the inline channel covers chat; WorkPage fences follow the general fence rollout).
