# Vancetope Cortex — Specification

> Status: v1. Binding product spec for the unified chat + document + execute work environment of the web UI. The implementation lives in `client_web/packages/vance-face/src/cortex/` plus the backend under `vance-brain/src/main/java/de/mhus/vance/brain/{python,script}/cortex/`.
>
> See also: [web-ui.md](web-ui.md) | [script-engine.md](script-engine.md) | [user-interaction.md](user-interaction.md)

## 1. Term and delineation

**Cortex** is the project-bound work environment of the web UI: chat, documents and script execution in one browser session, with the chat agent as an active companion of an edited doc tab. Cortex replaces the older ScriptCortex (`scripts.html`), which no longer exists.

**What Cortex is:**

- A route (`/cortex`) in the work area — see [web-ui](web-ui.md) §3.
- File tree of the project, several documents as tabs, a persistent chat panel on the right with a help sub-tab.
- Client tools dynamically registered with the brain (WS), with which the agent can edit the chat-bound doc directly.
- A run surface for executable doc types (`.py` as well as `.js` with an `@server` header — §5.1), with validate + Slart generate/update as additional actions for JavaScript.

**What Cortex is not:**

- No real-time status mirror beyond the chat — other editor data come via REST snapshot on page load (see [web-ui.md](web-ui.md) §1).
- No second auth context: the same JWT session as `/chat`.
- No persistence layer of its own: all edits go via the normal `documents` REST endpoints.
- No scripting language of its own. Cortex hangs on the brain-side `ScriptCortexController` (JavaScript via GraalJS) and `PythonCortexController` (Python on the runner, `_python` root dir; without the `vance` helper).

## 2. Entry and data model

Cortex is opened from a chat (`/chat?sessionId=X` has a button *"Open in Cortex"* → `/cortex?sessionId=X`) as well as directly from the file explorer (`/documents`, click on a row → `/cortex?project=…&doc=…`). The chat has a project (mandatory in the chat model), so the Cortex project is known. No in-place project switch — another project = a new Cortex session (new browser tab or close+open).

`ChatSessionDocument` carries two Cortex fields:

- `openDocumentIds: List<String>` — order of the open tabs at the last Cortex visit.
- `chatBoundDocumentId: String?` — the doc on which the agent works (tools operate on it). Must be contained in `openDocumentIds` or `null`.

Persisted via `PUT /brain/{tenant}/sessions/{id}/cortex-state` with body `{ openDocumentIds, chatBoundDocumentId }`. Restore on mount of the Cortex app.

## 3. Layout

```
+---------------------------------------------------------+
| Cortex · <project> · <chat title>                  [x] |
+-----------+----------------------------------+----------+
|           | [Tab A *] [Tab B] [Tab C]  [+]  | [Chat][Help]
| File tree +----------------------------------+----------+
|           |                                  |          |
|           |   Document tab shell             | Chat     |
|           |   (toolbar + body)               | history  |
|           |                                  |          |
|           |                                  | [input]  |
+-----------+----------------------------------+----------+
```

Three zones:

- **Sidebar (left):** `FileTreeSidebar` over all doc paths of the project (same `documents` API as `/documents`).
- **Main (middle):** `EditorTabs` over the open docs plus a `DocumentTabShell` for the active tab.
- **Right panel (right):** `CortexRightPanel` with two sub-tabs — `Chat` and `Help`. Help changes per active doc (see §6).

## 4. DocumentTabShell — body dispatch

A single tab shell that renders every doc kind. Resolver: `resolveBinding(doc): DocTypeBinding`. Lookup order:

1. **`@vance/kind-registry`** first — `resolveKindFor(doc.kind, doc.mimeType)`. Captures addon-contributed kinds (e.g. calendar) plus all built-ins that have been migrated into the registry. Mounts `kindEntry.editor ?? kindEntry.view`. Uses `kindEntry.parse` / `kindEntry.serialize` if present, otherwise the view is fed with `:document="DocumentDto"` instead of `:doc="model"`.
2. **Hand-rolled bindings** for the kinds that `DocumentApp.vue` (in `src/document/`) still dispatches hard-coded: `tree`, `list`, `checklist`, `records`, `chart`, `sheet`, `graph`, `mindmap`, `slides`, `diagram`, plus `image`. Bindings reference the views from `src/document/` directly — no Cortex-own renderer classes.
3. **Catch-all `code` binding** — `CodeEditor` from `@vance/components` on the raw `inlineText`.

Four modes of the `BindingMode` enum:

- `'code'` — CodeEditor with text selection mirroring into the Cortex store (for `doc_get_selection`).
- `'image'` — `ImageView`, read-only.
- `'typed-model'` — codec-parsed `inlineText` → typed model → view with `:doc`. On `@update:doc` it is serialized back.
- `'kind-registry'` — structurally identical to `typed-model`, the source of the pair is the `KindEntry`.

**Toolbar of the shell (always):** reload, path, view/edit toggle (only typed-model + kind-registry), properties deep link (`↗`) to `/documents`, dirty indicator (`●`), debug pill `[binding-id] mime-type` with tooltip `binding=… mode=… kind=… mime=…`.

**Toolbar per mode additionally** (see §5).

**Parse error fallback:** typed-model + kind-registry parse `inlineText` on render. On error the shell shows an error banner and a `CodeEditor` on the raw text, so that the user can repair the malformed file.

## 5. Run / validate / Slart — language adapters

Run capability is orthogonal to the doc type binding. `resolveRunAdapter(doc): RunAdapter | null` finds the matching language adapter per doc.

### 5.1 RunAdapter

Interface:

```ts
interface RunAdapter {
  id: string;                          // 'js' | 'py' | …
  label: string;                       // 'Run JS' | 'Run Python'
  matches(doc): boolean;               // mime / extension
  execute(input): Promise<RunHandle>;  // start + return live handle
}

interface RunHandle {
  id: string;
  state: Ref<RunState>;                // 'idle'|'starting'|'running'|'finished'|'failed'|'cancelled'
  logLines: Ref<string[]>;
  result: Ref<unknown>;
  error: Ref<string | null>;
  durationMs: Ref<number | null>;
  cancel(): Promise<void>;
  detach(): void;
}
```

Active adapters:

| Adapter | Match | Backend endpoint | Transport | Log streaming |
|---|---|---|---|---|
| `jsRunner` | (`.js` / `.mjs` / `.mjsh` / `.cjs` or `*/javascript`) **and** `@server` in the header | `POST /brain/{tenant}/scripts/execute` + `script-execution-*` WS events | WebSocket push + polling fallback | Live |
| `pythonRunner` | `.py` or `text/x-python` | `POST /brain/{tenant}/python/execute` + `GET /brain/{tenant}/python/executions/{id}` | REST + polling (1.5 s beat) | ~1.5 s latency |

An adapter is registered in `cortex/runners/runnerRegistry.ts`. A new language (shell, R, …) = a new adapter entry, shell + backend REST analogous.

**`@server` — language ≠ executability (§5.1b).** `matches` answers not "which language", but "can the adapter execute *this* document". For JS those are two questions: since **frontend JS** also lies in the same editor, the extension is no longer evidence that the brain should execute the script. It is therefore declared by the author — a valueless flag line `@server` in the first JSDoc block (`hasServerTag` in `cortex/runners/jsDocument.ts`, block recognition congruent with the `ScriptHeaderParser` of the brain, so that a later mention in normal documentation does not arm the button). For that, `RunnerDocument` carries an optional `inlineText` — a matcher that reads a declaration *in* the document needs the body; a tab not yet loaded reads as "not declared" and re-evaluates as soon as the content is there.

The boundary runs along **capability vs. language**, not along "JS yes/no": validate is a language feature and applies to both kinds (§5.3), run is a capability and needs the declaration. Consequence for the consumers: `isJsLanguage` and the help resolution (§6) hang on `isJsDocument`, **no longer** on a found adapter.

Deliberately **UI only**: `POST /scripts/execute` does not check the tag. A backend enforcement would break every existing script (guards, kit scripts, `hactar_run`, schedulers do not carry the tag), and the tag answers an editor question — "do I offer this button" —, not a security question. The `ScriptHeaderParser` therefore does not know `@server`; because its `TAG_PATTERN` demands a value, the valueless line silently falls through (no unknown-tag warn).

**Save before run:** if the tab is dirty, the shell flushes synchronously before the adapter call (`store.saveTab`). The backend path loads the doc body via `scriptId` from MongoDB — without a pre-save the previous state would run.

**UI in the toolbar:** a `▶ Run X` button, args input (single-line JSON, default `{}`), cancel button while running. The log panel slides up under the editor (collapsible, max 45 % height), shows status badge + duration + color-coded log lines + result. The close button decouples the handle (the backend job keeps running).

### 5.1a Script document API

Every Cortex run has from within access to the project documents of its owner project via `vance.documents.*` — `read`, `write`, `list`, `exists`, `delete`, `meta`. JS sees this as a native host binding, Python via a bundled `import vance` over loopback REST. Contract, ENV variables, SCRIPT_RUN JWT format and label convention are fixed in [script-document-api.md](script-document-api.md) — the `cortex.runId` label described there flows back into the runs listing logic (future Cortex runs panel).

### 5.2 PEP 723 inline dependencies (Python)

`PythonExecutionService` parses a PEP 723 block (`# /// script ... # ///`) in the Python source and installs declared `dependencies` into the project's own venv before the script runs. A hash marker `.vance_inline_deps_hash` in the root dir caches the last successfully installed state — unchanged deps skip the pip step. A failed pip leaves the marker unchanged, the next run tries again.

### 5.3 Validate + Slart (JavaScript only)

Additional toolbar buttons when `isJsDocument(doc)` — **language, not adapter** (§5.1). A frontend JS without `@server` has no run adapter, but gets the same language actions as far as they make sense without server semantics:

- **`✓ Validate`** (quick: parse + JSDoc header + tool allowlist via `POST /scripts/validate`) and **`🔍 Deep Review`** (LLM review via `POST /scripts/validate-deep`, cached server-side by content hash) are **two separate toolbar buttons**. The backend internally delegates both endpoints to `HactarService.validate(...)` or `HactarService.deepValidate(...)`. Results are rendered by `CortexValidatePanel` **inline under the editor** in the build form of the run log panel; both panels may be open at the same time (a deep review after a FAILED run is exactly the case where one wants both). A cached deep review appears with the indicator *"matches current"* / *"content changed since"*. The state lies in `useScriptValidation` and is discarded on tab switch — a result belongs to the document for which it arose.

  The former `CortexValidateDialog` is **removed**: the modal offered both runs behind one button, so it was a click that carried no decision, and covered precisely the code to which its warnings point.
- **`✨ Generate`** (visible when the editor is empty / a new script doc) opens `CortexHactarDialog` with `mode=CREATE`. Description input + submit via `POST /scripts/generate { mode: "CREATE", prompt }` with polling on `GET /scripts/generations/{id}/result`. The backend spawns Slart with `outputSchemaType=SCRIPT_JS`. Deliberately stays **without** the `@server` gate: with an empty file there is no header yet, a gate here would make the bootstrap path unreachable. Instead the `JsScriptArchitect` writes the flag as a mandatory tag into the generated header — otherwise every generated script would land without a run button.
- **`✨ Update`** (visible when the editor has content **and** the document declares `@server` — Slart's `JsScriptArchitect` writes against the server-side `vance.*` API, for a frontend script the result would be wrong) opens the same dialog with `mode=UPDATE`, additionally sends `existingScriptId` + optionally `failureReason` (from a last FAILED run from the run panel). Slart's `JsScriptArchitect` injects the existing script as an "EXISTING SCRIPT" block + the failure reason as a "what to fix" hint into the user prompt. *"Apply to editor"* writes the new code via the `update` emit through the normal pipeline (dirty → auto-save).

Python has no validate/generate endpoints — the buttons are then hidden.

## 6. Chat binding and help tab

**Bind pointer:** At most one doc is chat-bound at a time. The topbar shows the bind status as `🔗 <status>`; tools of the agent target the bound doc. The bound doc is sent along per turn as `ProcessSteerRequest.boundDocumentId` (per-turn LLM context, not persisted).

**Bind mode** (switchable via the `Chat` menu of the topbar):

- **`auto`** (default): the bound doc follows the active tab — the agent always sees the doc that the user currently has open. In addition the current text selection of the active tab travels as `boundDocSelection` (`{from,to}` range, only if non-empty and in the bound doc) with the steer; the model reads the selected text on demand via `doc_get_selection`.
- **`pinned`**: the bound doc is fixed to a specific doc (menu "Pin to current tab"), independent of the active tab. If the pinned tab is closed, the mode automatically falls back to `auto`.
- **`off`** (menu "Unbind chat"): nothing is bound, no selection is sent.

### The URL *is* the state

Cortex holds its whole view in the URL — no hidden storage. An earlier
`sessionStorage` approach was abandoned because it lost state on mode switch and produced
restore/echo races. Thereby the view survives hard navigations (chat ↔ chatless),
browser history, F5 and bookmarks, and every browser tab stays independent.

| Param | Meaning |
|---|---|
| `open` | open tabs as document IDs, in tab order |
| `doc` | the visible tab; always a member of `open` |
| `bind` / `pin` | chat binding (`pinned`/`off`) and possibly the pinned doc |
| `at` / `sg` | mirror of two `localStorage` preferences (auto target, follow-ups) — the truth lies there, the URL only carries them for shared links |
| `entry` | **sub-position per app tab** (see below) |
| `q` | **read parameters per tab** (see below) |

Active tab switches are navigable (`pushState`), pure open/close or preference changes
rewrite the current entry (`replaceState`).

In addition there are two **one-time handoff parameters** that `writeCortexView` on the first rewrite
*always* removes (otherwise F5 would trigger the create dialog again): `create` and `path`. `path`
addresses by **path** instead of by ID — a star entry or a run link stores `(project,
path)`, because that is the stable domain key; Cortex resolves it at boot into an ID and
writes the canonical URL. The ID form stays the state, the path is the entry.

**`q` — with which parameters a tab was read.** The same `<docId>:<value>` form as `entry`
and for the same reason: two parameterized tabs must not fight over **one** parameter. The
value is the query of a parameterized view (`from=…&to=…`) without a leading
`?`, percent-encoded, because `&` and `=` have a grammar of their own.

It belongs to the **view**, not to the document — the same Mongo row answers
differently per parameter set. Exactly for that reason it must be in the URL: a diagram over a time window is only shareable and
bookmarkable if the window travels along. Three consequences that belong together: the content fetch of the tab
carries the query, a tab with a query is **read-only** (a save would concern the *document*, not
the computed answer), and opening the same file with another window is a **reload
of the same tab**, not a second one.

It is produced in three ways: a `vance:` link with a query (the click passes the foreign part of the
query through — ref-own words like `kind`/`entry`/`mode`/`caption` stay here, exactly the list
from `MountQuery.RESERVED`), the handoff `?path=<path>?<query>` for a hand-typed link,
and back/forward.

**`entry` — which place in an app is open.** Comma-separated `<docId>:<handle>` pairs, handle
percent-encoded, restricted to members of `open`. The handle is app-own and opaque — see
inter-links.

The host owns this state, not the app. Workbook and wiki used to each write a bare
`?page=` directly onto the location; with two such tabs they fought over **one** parameter and the
second one won. The binding to the tab document ID is exactly what makes them independent — and the
tab IDs are known only to the host.

Apps talk to it via two injections: `vance:app-entry` (reactive map for reading) and
`vance:report-app-entry` (report what is now open), encapsulated in `useAppEntry`. Without a host
both degrade to null/no-op — the app keeps running, just without URL memory. Back/forward is
thereby the host's business; the apps have lost their own `popstate` handlers.

**Right panel — chat + help:** `CortexRightPanel` has two sub-tabs.

- *Chat* — `CortexChatPanel`, own WS connection, tool service attachment, message stream. Stays mounted (`v-show`) when help is active, so that the WS and the message buffer survive.
- *Help* — `CortexHelpPanel`. Loads markdown via the `useHelp` composable (`help/{lang}/{path}`). Path resolution in `cortex/help.ts`:
  1. `isJsDocument(doc)` → `script-cortex.md` — by **language**, not by adapter (§5.1): a frontend JS without `@server` has no adapter, and the header/validate documentation applies nevertheless. There is no second frontend help file — `script-cortex.md` covers both kinds and leads with the `@server` section, instead of leaving the frontend side without help.
  2. `runAdapter.id === 'py'` → `python-cortex.md`
  3. `kind-registry` binding → `doc-kind-<kindId>.md` (convention)
  4. hand-rolled binding → fixed mapping in `BINDING_HELP`
  5. default → `cortex.md`

A missing help file (404) → hint *"No help available"*, no crash.

## 7. Client tools via WebSocket

Cortex registers per session a **small UI-state tool set** with the brain (`CortexClientToolService.attach(ws)`):

- `doc_get_selection` — returns the current text selection in the active tab (code + markdown — typed views have no selection adapter in v1).
- `cortex_get_active_tab` — which doc is currently in the foreground (can deviate from the chat-bound doc).
- `cortex_open_file` — open / bring to the foreground a user tab in Cortex.

**What is NOT here any more:** the body mutation family (`cortex_read` / `cortex_edit` / `cortex_append` / `cortex_write`). Document edits by the agent have run since the refactor (`planning/archive/cortex-document-invalidation.md`) via the regular server-side `doc_*` tools. Cortex is informed via `DOCUMENT_INVALIDATE` frames on the session WS and fetches fresh contents via REST — buffer coherence via 3-way merge on dirty state.

**WS frames:**

- Client → brain: `client-tool-register { tools: ToolSpec[] }`
- Brain → client: `client-tool-invoke { name, params, correlationId }`
- Client → brain: `client-tool-result { correlationId, result, error? }`
- Brain → client: `document-invalidate { documentId, path, kind }` — a side-channel frame, tells the tab that the server has just mutated a doc of this session.

The tool set is static per session — tab switch does not change the registered set, but only shifts the bind pointer resolution inside.

**"AI editing…" banner:** is currently derived from the frequency of the `DOCUMENT_INVALIDATE` frames (client-side — no server involvement, no additional LLM contract). Visible as long as frames arrived within the last ~1.5 s.

## 8. Save strategy

- **Auto-save with debounce ≈ 2 s** per doc. A watcher on the `(id, inlineText.length, dirty)` key tuple.
- **Dirty indicator** (`●`) in the tab header + in the DocumentTabShell toolbar.
- **Flush on**: tab close, tab switch (away from the old tab), Cortex close, `beforeunload` handler.
- **Pre-run flush** synchronous in `onRun()` (see §5.1).

`store.saveTab(id)` writes via `PUT /brain/{tenant}/documents/{id}/content` with the body as raw text. The content type is the current MIME of the doc; the server reclassifies if necessary.

## 9. Path-extension MIME bias

For `.js`/`.py`/`.ts`/... the server typically delivers `text/javascript`/`text/x-python`/`text/typescript` — but not every file has that (upload, migration, third-party systems). The shell derives the **language for syntax highlighting from the file extension**. The server MIME is a fallback for unknown extensions. Map see `effectiveMimeType` in `DocumentTabShell.vue`.

Mirror image: the brain-side `DocumentService.mimeFromPath()` knows the same extension map and sets the right MIME on creation via `POST /documents` if the client does not supply a MIME.

## 10. Menu attachment point (View / Actions / Extras)

The menu bar is no longer fully hard-wired. **View**, **Actions**
and the new **Extras** each carry a contribution slot at the bottom, fed from a
registry (`platform/cortexMenu.ts`). Two sources, one registry:

- **the host itself** — translate (§11) registers its two entries via the
  same interface that an addon gets;
- **installed addons** — declaratively in the manifest (`menu:` block, see
  [addon-system.md](addon-system.md) §7e). The host renders the entry from the
  manifest and fetches the addon bundle only on **click**.

**What stays hard-wired.** File / View / Actions / Chat keep their
existing entries in the template. They carry checkmarks, keyboard shortcuts and
disabled states, for which an item model would need a field each — and the purpose
of the attachment point is to allow *new* entries, not to
reshape existing ones. Contributions therefore always stand **below** the host entries,
behind a separator: an addon may add, not reorder.

**Extras** has no entries of its own and is not rendered as long as nobody
contributes anything — an empty menu is a promise that the bar cannot
keep.

An entry consists of `id` / `slot` / `label` / optional `sortIndex` /
optional `visible(ctx)` / optional `enabled(ctx)` / `run(ctx)`. Registration is
**idempotent via the id** — the workspace router mounts Cortex several times,
and a registry that grows per mount shows translate three times. `label` may be
a function so that the translation of a host entry follows the locale;
an addon label comes from the manifest and is a fixed string.

`ctx` carries `projectId`, the active document (with the **editor** text, so possibly
unsaved), the selection and `openDocument`/`revealPath`. A `visible` that
throws hides its entry; a `run` that throws is reported as a named line
under the menu bar — the reader has clicked, and "nothing happens" is
the only outcome that cannot be explained.

## 10a. Quick open (File → Open…)

**Open…** in the File menu (⌘O; ⌘P stays with the browser and prints —
the print view shows the document) opens a single-field modal via `GET documents/search`:
the same route that the link picker uses — project-wide recursive match on path
and title, `_vance` included, only `.trash` excluded. No new
backend surface.

The dialog follows the quick-open contract of every editor (`OpenDocumentModal.vue`):

- The **focus never leaves the search field** — the highlighted row is a
  visual selection, not a focused element.
- ↑/↓ move the selection (with wrap-around), **Enter** opens, **Esc** closes —
  the last one for free: VModal is a native `<dialog>` whose `cancel` event keeps the
  open state in sync.
- After every search the **first result is selected** — a unique hit
  like an exactly pasted path is opened with a bare Enter.
- Search queries are debounced (200 ms, like the link picker); the list is capped at 100
  hits (the server clamps to 200). Stale answers are discarded by a
  **sequence number**, not by a guard flag: a slow earlier answer
  may land even after a faster later one — and `loading` must switch
  exactly when the newest query is finished.

## 11. Translate

Two entries in **Extras**, both registered via the attachment point from §10
(`cortex/translateMenu.ts`):

- **Translate…** — the whole document. Asks for target language and file name
  (preset `<name>.<lang>.<ext>`, derived from the *source* name so that two
  language switches do not stack `manual.de.en.md`), creates the result in the **same
  folder** and opens it. A taken name comes as a conflict from the server
  and is reported, not renamed — choosing `manual.de.2.md` would hide
  that the translation already exists.
- **Translate selection…** — the marked passage. Shows the result **in the
  dialog** with "Copy to clipboard": a fragment has no obvious
  place in the project, and creating one file per marked paragraph is no
  favor.

**Two visibility rules, because the two modes risk different things.**

- **Translate…** writes a *file* → prose only: `text/markdown` /
  `text/plain` (or `.md`/`.txt` if the server delivers no MIME) **and**
  an empty or prose kind. Excluded are YAML, JSON, source code and
  the structured kinds (`list`, `records`, `sheet`, `workpage`): a
  translated YAML is a YAML that its own parser no longer reads.
- **Translate selection…** writes *nothing* — the result lands in the dialog —
  so the narrow rule does not apply: visible for **every non-binary
  document**, configurations and source code included (a comment in
  a `.py`, a `description:` in a YAML). That is the same barrier
  that decides whether the code editor shows the document at all. A
  document without a text surface (table, canvas) never delivers a selection and
  therefore stays disabled by itself — it need not be
  excluded by name.

Consequence for the menu: with a YAML **Extras** stands there with exactly one entry.

**The backend is a recipe, not a process.** A call of
`POST /brain/{tenant}/light-llm/{project}` with the bundled recipe
`translate` (`internal: true` **and** `web: true` — the first bundled
recipe that is released for web callers). No spawn, no lane, no
process document. All rules about what a translation must survive
(structure, code, links, front-matter **keys**) stand in the recipe.

**The boundary one has to know.** One call translates as much as the
model is willing to output — and a model that stops early stops *silently*:
the answer simply ends, and the document written from it looks
complete. Two countermeasures, of which none is a solution: a
hard character upper limit (20,000) rejects too long input **before** the call,
and a result that is clearly shorter than its source is reported as possibly
incomplete. Splitting a document into sections and reassembling it
would be the real answer and is **not** implemented.

## 12. Cross-spec references

| Topic | Documented where |
|---|---|
| Editor inventory (general) | [web-ui.md](web-ui.md) §3 |
| Mandatory components + style guide | [web-ui.md](web-ui.md) §7 |
| JavaScript sandbox (GraalJS) | [script-engine.md](script-engine.md) |
| Knowledge graph + document kinds | [knowledge-graph.md](knowledge-graph.md) |
| Inbox + notification dispatcher | [user-interaction.md](user-interaction.md) |
