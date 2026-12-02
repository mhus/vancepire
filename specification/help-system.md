# Vancetope — Help System

> A **generic help subsystem** delivers markdown/text help content from the brain to the web UI (and, prospectively, other clients). Content lives as static resources in the brain, delivered through a single REST endpoint with **language fallback to English**. The web UI (e.g. the recipes editor) loads individual help files on demand and renders them in the right panel.
> See also: [web-ui](web-ui.md) | [recipes](recipes.md)

---

## 1. Purpose

Editors of the web UI need context-sensitive help — a field reference for YAML editors, how-tos for workflows, a glossary for terms. This content should:

- Be **maintainable in the backend** (no frontend rebuild when documentation of a single resource is updated).
- Be able to grow **multilingually** without having to create every file per language.
- Be **format-flexible**: primarily markdown, but HTML, plain text or JSON are possible too.
- Be **generically reusable** for every future client (web UI, mobile, Electron) — no editor-specific API.

The help system is deliberately **read-only** and **static at runtime**: content is shipped with the brain and changes only on deploy / restart. Tenant- or project-specific help is explicitly not a goal — that is what settings, recipes and documents are for.

---

## 2. Resource layout

```
vance-brain/src/main/resources/help/
  en/
    recipe-field-docs.md
    <topic>.md
    <topic>/<sub>.md          ← nesting allowed
  de/
    recipe-field-docs.md      ← optional, overrides en
    ...
```

**Rules:**
- **`en` is mandatory** for every resource. Other languages are optional translations.
- Paths may contain only `[A-Za-z0-9._-]` and `/`. No `..`, no absolute paths — the loader rejects them with 400.
- The file extension controls the `Content-Type` of the response: `.md` → `text/markdown`, `.txt` → `text/plain`, `.html` → `text/html`, `.json` → `application/json`. Unknown extensions: `application/octet-stream`.

---

## 3. REST endpoint

```
GET /brain/{tenant}/help/{lang}/{*path}
```

**Auth:** like all brain routes via JWT (`BrainAccessFilter`). The tenant in the path must match the `tid` claim — help content is generic, but the auth wall stays uniform.

**Parameters:**

| Parameter | Value | Validation |
|---|---|---|
| `lang` | ISO 639-1 two-letter (`en`, `de`, …) | regex `^[a-z]{2}$` — otherwise 400 |
| `*path` | resource path of any depth | regex `^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$` — otherwise 400 |

**Resolution:**

1. Try to load `help/{lang}/{path}` from the classpath.
2. If not present **and** `lang != "en"` → try `help/en/{path}`.
3. If also not present → **404**.

**Response headers:**
- `Content-Type` by extension (see above).
- `Cache-Control: max-age=300` — help content changes only on deploy, short browser caching suffices.

**Errors:**

| Status | When |
|---|---|
| 200 | Resource found (lang or en fallback) |
| 400 | Lang or path invalid (see regexes) |
| 401 | JWT missing or invalid |
| 403 | Tenant in path does not match the JWT `tid` |
| 404 | Neither `{lang}` nor `en` has the resource |

---

## 4. Frontend integration

In `@vance/shared/rest`:

```ts
// GET-only variant of brainFetch, returns the body as a string or null on 404.
brainFetchText(path: string): Promise<string | null>
```

In `@vance/vance-face/src/composables/useHelp.ts`:

```ts
const help = useHelp();
await help.load('recipe-field-docs.md');
help.content.value;   // string | null
help.loading.value;   // boolean
help.error.value;     // string | null
```

**Language choice:** `useHelp` reads `navigator.language`, shortens it to two letters (`en-US` → `en`, `de-DE` → `de`) and sends that as the `lang` path segment. Browsers without a recognizable language fall back to `en`.

**Render:** editors pass `help.content` on to `<MarkdownView>` (or another suitable render component).

---

## 5. Conventions for new help resources

1. **English file first** — `resources/help/en/<topic>.md`. Other languages follow optionally.
2. **Naming:** kebab-case, descriptive for the respective UI context (`recipe-field-docs.md`, not `help1.md`).
3. **Tone:** factual, compact, "like a field manual" — no marketing text. Field references with type + default + a 1-line explanation per field; deeper context only if it cannot be inferred without reading the source code.
4. **No external images/assets.** If still needed, they belong in the same `help/` subtree and are referenced via relative paths.
5. **If a content is very editor-specific**, keep it maintainable next to the editor — document the link structure in the MD clearly, so that the relation stays traceable on spec drift.

---

## 6. What the help system is NOT

- **No CMS function** — no UI to edit help content at runtime. Whoever wants to change help changes the resource and deploys.
- **No tenant/project variant** — help is global. Behavior adjustments per tenant belong in settings/recipes.
- **No templating engine** — content is delivered 1:1. Variable substitution (e.g. `{{tenant}}`) is done by the client, if needed.
- **No search, no index** — comes only when the need is real. For now: known path, known topic.

---

## 7. Status

| Component | State |
|---|---|
| `HelpController` (`/brain/{tenant}/help/{lang}/{*path}`) | implemented |
| Path/lang validation + en fallback | implemented |
| `brainFetchText` in `@vance/shared` | implemented |
| `useHelp` composable in `@vance/vance-face` | implemented |
| `recipes-editor` right panel with `recipe-field-docs.md` | implemented |
| Bundled `help/en/recipe-field-docs.md` | implemented |
| Translations (`de/`) | open |
| Further topics (inbox, scopes, document editor, …) | open, on demand |
