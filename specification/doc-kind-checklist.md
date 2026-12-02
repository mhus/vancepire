# Vancetope — Document Kind `checklist`

> Specifies the **`checklist` payload** for documents that carry a flat list of actionable items with per-item status — todos, action items from meetings, review checklists, recipes, pre-flight checks. An extension of the `kind: list` family by a `status` field. The Markdown round trip uses extended GFM checkbox syntax (`- [<char>] text`).
> See also: [doc-kind-items](doc-kind-items.md) | [doc-kind-records](doc-kind-records.md) | [web-ui](web-ui.md)

---

## 1. Purpose

Use cases: personal todo list, action items from meeting notes (`extract_actions` writes a checklist body directly), review checklists before releases, pre-flight for workflows, onboarding step tracking, bug triage. The primary use case is **LLM output** — the worker extracts tasks from sources, stores them as a checklist document, the user maintains the status. Secondary: the user creates a list manually and uses the editor.

**Distinction from `kind: list`:** A `list` is an ordered bullet list without status (e.g. shopping list, enumeration, bullet points). A `checklist` is an ordered list of **actionable items with status** — open/done and further states such as blocked, in_progress, waiting. Separation as a kind of its own instead of an optional field on `list`:

- Editor complexity drops: the checklist editor **always** has a status column, the list editor **never** does. No runtime toggle "do I show the status UI?"
- Mental model: whoever creates a file "shopping list" as a `list` does not want a status feature; whoever creates "sprint todos" as a `checklist` does. The kind makes the intent explicit.
- Markdown round trip: `list` writes `- text`, `checklist` writes `- [<char>] text`. Both forms are clean and do not mix.

**Distinction from project management:** Vancetope is a think tool, not Asana (`vision.md` §7, CLAUDE.md "What Vancetope is NOT"). Checklists have **no** due dates, **no** assignees, **no** cross-document aggregation ("all blocked items across all projects"), **no** notifications. Whoever wants that exports to Linear/Jira/Todoist. The `priority` field (high/low) is the only structural dimension besides `status`, because a priority filter in a 50-item list is actually useful and does not open a slippery slope to a PM tool.

**Design principle — status as a single char in Markdown.** Extends the GFM checkbox syntax (`- [ ]`/`- [x]`) by further single-char markers (`[~]`, `[/]`, `[!]`, …). The convention is modeled on [Obsidian Tasks](https://publish.obsidian.md/tasks/Getting+Started/Statuses), deliberately diverging in places (see the char mapping in §2.2). Advantages:

- Markdown round-trip stable: the status lives in the text, not in sidecar metadata.
- LLM-friendly: char-for-status is common in training material.
- Single-token edit: the user can change `[x]` to `[!]` without opening YAML front matter.

**Design principle — priority orthogonal to status.** An item can be "blocked **and** important" at the same time. Therefore no shared char slot. Priority is an optional separate field:

- JSON/YAML: `priority: "high"` (or `"low"`).
- Markdown: trailing tag `#prio:high` at the end of the line — extracted by the parser, reproduced at the end of the line on writing.

**Design principle — editor with status column, drag reorder, inline cycle.** The web UI editor is the primary affordance. Status dropdown per row, click on the checkbox cycles `open → in_progress → done → open`, drag handle for reorder, aggregate header on top (`12 items · 5 done · 2 blocked · 3 in_progress`). The raw tab for YAML/JSON/MD direct edit stays accessible (analogous to `list`).

**What this spec determines:**

- Top level: `items` (array of item objects), taken over from `doc-kind-items.md`.
- Item schema: `text` (required), `status` (required with default `open`), `priority` (optional), `extra` (pass-through).
- Status char mapping for the Markdown round trip.
- Format mapping: JSON, YAML, Markdown (all three full round trip).
- Web UI activation: two tabs (`Checklist` / `Raw`), status dropdown, drag reorder, aggregate header.
- Tooling: standard `doc_*` tools; `extract_actions` as a bonus (bonus, v2).

**What it does not determine:**

- Due dates, reminders, recurrence — explicitly out of scope (PM slippery slope).
- Assignees / delegate-to-user. Free-form tags in the item text like `@alice` suffice; no user resolution.
- Cross-document aggregation ("all open items across all checklists"). If someone needs that, it is a separate spec point (knowledge-graph query?).
- Nested subtasks. Flat in v1. If nesting comes, it becomes `kind: tree-checklist` as a fourth items variant (see `doc-kind-items.md` §6 and open points below).
- Own `checklist_*` tools for granular item editing. v1 uses standard document edit, the LLM writes the whole body. If LLMs struggle with that, `checklist_set_status(id, status)` etc. comes in v2.

---

## 2. Data model

### 2.1 Top level

Identical to `doc-kind-items.md` §2:

| Field    | Type                       | Required | Meaning                                                       |
|---------|---------------------------|---------|-----------------------------------------------------------------|
| `kind`  | `string` = `"checklist"`  | yes      | For dispatcher detection. Header form: `$meta.kind`, see §3.|
| `items` | `array<Item>`             | yes      | Flat item sequence. An empty array is valid (empty checklist).  |
| `extra` | `object`                  | no      | Pass-through for unknown top-level keys, round-trip stable.  |

### 2.2 Item

| Field       | Type                | Required | Meaning                                                                                       |
|------------|--------------------|---------|-------------------------------------------------------------------------------------------------|
| `text`     | `string`           | **yes**  | Display text, one or several lines.                                                              |
| `status`   | `string` (enum)    | no      | Default `"open"`. Permitted values see the char mapping below.                                      |
| `priority` | `string` (enum)    | no      | `"high"` or `"low"`. Missing = normal.                                                        |
| `extra`    | `object`           | no      | Pass-through for unknown item keys, round-trip stable.                                       |

**Status char mapping (Markdown ↔ model):**

| MD char | `status` value    | Meaning                       | Obsidian Tasks compat |
|---------|------------------|---------------------------------|------------------------|
| ` ` (space) | `open`           | open, not touched yet     | ✓ (identical)          |
| `x`     | `done`           | done                         | ✓ (identical)          |
| `~`     | `in_progress`    | in progress                    | ✗ (Obsidian: `/`)      |
| `/`     | `review`         | in review / waiting for feedback | ✗ (Obsidian: `/` for in_progress) |
| `!`     | `blocked`        | blocked                         | ✗ (Obsidian: `!` for important) |
| `?`     | `needs_info`     | needs clarification                | ✓ (≈ Obsidian question)|
| `-`     | `deferred`       | deferred                      | ≈ (Obsidian: `-` for cancelled) |
| `>`     | `delegated`      | passed on                      | ≈ (Obsidian: `>` for forwarded) |
| `<`     | `waiting`        | waiting for an external answer      | ≈ (Obsidian: `<` for scheduled) |

Deliberate divergence from Obsidian Tasks: `[~]` for in_progress (instead of `/`), `[/]` for review, `[!]` for blocked. Reason: the user convention is more clearly focused on status semantics, Obsidian mixes status and priority in the same char family. Whoever imports an Obsidian vault can later re-map with an `obsidian_to_vance_checklist` tool — out of scope v1.

Uppercase letters (`X`, etc.) are accepted case-insensitively on reading; on writing canonically lowercase.

**Unknown chars** (`[Z]`, `[#]`, `[*]`, …): the parser reads them as **status `open`** and stores the original char in `extra._statusChar`. On writing, `extra._statusChar` is preferred so that custom chars are preserved. No hard error class — tolerance over strictness.

### 2.3 Priority

Three levels: `high`, normal (missing), `low`. Nothing more is needed; a 5-level Eisenhower matrix belongs in a PM tool. Markdown representation as a trailing tag:

- `- [ ] Fix bug #prio:high` → `{ text: "Fix bug", status: "open", priority: "high" }`
- `- [x] Read doc #prio:low` → `{ text: "Read doc", status: "done", priority: "low" }`

The parser accepts `#prio:high` / `#prio:low` at any place in the line and removes them from `text`. On writing the tag is reproduced consistently at the end of the line.

### 2.4 Validation

Permissive (analogous to `kind: calendar`):

- Items without `text` are silently dropped (an empty bullet `- ` is not an item).
- Items with a `status` outside the char mapping become `open` plus `extra._statusChar` (see above).
- Unknown top-level and item keys land in `extra`.
- Multi-line `text` (see `doc-kind-items.md` §3.1 continuation indent) stays allowed.

---

## 3. Format mapping

### 3.1 Markdown (canonical)

```markdown
---
kind: checklist
---
- [ ] first task
- [x] finished task
- [~] currently being worked on #prio:high
- [!] blocked — waiting for decision from Alice
- [>] delegated to Bob
- [/] PR is open, waiting for review
- [?] unclear whether this is really needed
- [-] deferred to Q3
- [<] waiting for support ticket
- [ ] Low priority #prio:low
```

**Reading rules:**

- The front-matter parser reads `kind: checklist` from the `---` fences (see `MarkdownHeaderStrategy`).
- Per body line that begins with `- ` or `* ` an item is recognized.
- Directly after the bullet marker an optional `[<char>]` block is parsed (with a mandatory space behind it): recognizes the status char (char mapping §2.2).
- Trailing tags `#prio:high` / `#prio:low` are extracted from the text part.
- Plain bullet without a checkbox (`- text`): lenient — interpreted as `{ text, status: "open" }`. Written back on the next save as `- [ ] text` (canonical form).
- Multi-line items: continuation indent (at least 2 spaces) attaches to `text`, same as `kind: list` (`doc-kind-items.md` §3.1).
- Nesting through deeper indentation is **not allowed** in `kind: checklist` (analogous to `list`). If nesting comes, it is `kind: tree-checklist`, see open points.

**Writing rules:**

- Front matter stays unchanged.
- Per item: `- [<char>] {text}{ #prio:<level>}?`.
- `<char>` from the status char mapping; for a custom char from `extra._statusChar`.
- Priority tag at the end of the line, separated by a space.
- Multi-line `text` with a continuation indent of 2 spaces per follow-up line.
- Status `open` is written as `[ ]` (space), not as an empty `[]`.

### 3.2 JSON

```json
{
  "$meta": { "kind": "checklist" },
  "items": [
    { "text": "first task" },
    { "text": "finished task", "status": "done" },
    { "text": "currently being worked on", "status": "in_progress", "priority": "high" },
    { "text": "blocked — waiting for decision from Alice", "status": "blocked" },
    { "text": "delegated to Bob", "status": "delegated" }
  ]
}
```

**Reading rules:**

- `kind` from `$meta.kind`, legacy top-level `kind` as a fallback (backward compat).
- `items` array of objects with `text` (required), `status` (optional, default `open`), `priority` (optional), any further keys → `extra`.
- Items without `text` are silently dropped.
- `items: string[]` (compact shorthand, taken over from `doc-kind-items.md`): each string becomes `{ text, status: "open" }`.

**Writing rules:**

- Pretty-printed, 2-space indent.
- Key order per item: `text`, `status` (only if != `open`), `priority` (only if set), `extra` in insertion order.
- Trailing newline at EOF.

### 3.3 YAML

```yaml
$meta:
  kind: checklist
items:
  - text: first task
  - text: finished task
    status: done
  - text: currently being worked on
    status: in_progress
    priority: high
  - text: blocked — waiting for decision from Alice
    status: blocked
  - text: delegated to Bob
    status: delegated
```

**Reading rules:** Symmetric to JSON, plus the `items: string[]` shorthand.

**Writing rules:** Block-style sequences, 2-space indent, `$meta` first, `items` key order per item as JSON.

---

## 4. Web UI

For `kind == "checklist"` and mime ∈ {md, json, yaml} the document editor shows two tabs:

- **Checklist** — `ChecklistView.vue` (read-write editor, default tab).
- **Raw** — standard `CodeEditor` for MD/YAML/JSON direct edit.

Both editors share the document save pipeline (see `doc-kind-items.md` §4: no server parser, client round trip, save via `PUT /documents/{id}`).

### 4.1 Aggregate header

On top of the item list, one line, small and unobtrusive:

```
12 items · 5 done · 2 blocked · 3 in_progress · 2 open
```

Only statuses with count > 0 are shown, in the order `done`, `blocked`, `in_progress`, `review`, `waiting`, `needs_info`, `delegated`, `deferred`, `open`. A click on a counter filters the list to that status (toggle).

### 4.2 Item row

One line per item:

- **Status indicator** (click target): checkbox/icon with status color. A click cycles `open → in_progress → done → open` (most frequent transition). Long press / right click opens a status dropdown with all 9 values.
- **Text** (inline edit on click): multi-line text with `Enter` for a new row, `Shift+Enter` for a line break within the item.
- **Priority badge** (optional, right of the text): `↑` for high, `↓` for low. A click toggles high → low → none → high.
- **Drag handle** (left, on hover): for reorder via `vue-draggable-plus`.

### 4.3 Status colors and icons

| Status        | Icon (heroicons / custom) | Color (DaisyUI token)  |
|---------------|---------------------------|------------------------|
| `open`        | empty box                 | `base-content/40`      |
| `done`        | filled box with check    | `success`              |
| `in_progress` | half-moon / spinner icon   | `info`                 |
| `review`      | eye                      | `accent`               |
| `blocked`     | prohibition sign / `X` circle | `error`                |
| `needs_info`  | question-mark circle      | `warning`              |
| `deferred`    | pause icon                | `base-content/60`      |
| `delegated`   | user with arrow right     | `secondary`            |
| `waiting`     | hourglass                  | `base-content/60`      |

Concrete heroicon names are fixed at implementation; the table is a semantic guideline, not a class cheat sheet.

### 4.4 Keyboard shortcuts

- `Enter` on an item row → new row below with status `open`, cursor in edit mode.
- `Backspace` on an empty row → delete the row, focus the previous item.
- `Esc` in edit mode → cancel.
- `Space` (while row focus, not edit) → status cycle like a click on the checkbox.
- `Cmd/Ctrl+1..9` → set status (1=open, 2=done, 3=in_progress, …). Mapping visible in the status dropdown.
- `Cmd/Ctrl+↑`/`Cmd/Ctrl+↓` → move the item up/down.
- `Cmd/Ctrl-Click` → multi-select toggle.
- `Shift-Click` → range select.

### 4.5 Inline rendering in chat

A fence block ` ```checklist` (or `kind: checklist` front matter in a `markdown` fence) renders `ChecklistView.vue` in `inline` mode — read-only, more compact (no drag handle, no inline edit, only aggregate header + item list with status icons). A click on a row opens the source document.

### 4.6 Conversion between `list` and `checklist`

When a user turns a `list` document into a `checklist` (kind change in the properties panel):

- Each item gets `status: "open"` as the default.
- The MD form is rewritten canonically on the next save: `- text` → `- [ ] text`.

Conversely (`checklist` → `list`):

- The `status` field is discarded. **Warning** in the UI before the conversion ("Status information is lost, continue?").
- MD form: `- [<char>] text` → `- text`.
- The `priority` field + `#prio:*` tags are discarded as well, same warning bullet.

---

## 5. Tooling

### 5.1 Standard document tools

`checklist` documents are managed with the standard tools:

- `doc_write(kind="checklist", path="checklists/<name>.md", content=…)` — create a new checklist.
- `doc_read(path|id)` / `doc_edit(path|id, …)` — edit the body (the LLM writes MD/YAML/JSON).
- `doc_list_in_folder("checklists/")` — overview.

The LLM is trained to write Markdown checkbox syntax — `doc_write` with `content` as an MD string works without schema explanation in the prompt for standard `open`/`done` cases. For the extended status chars a manual `manuals/checklist-status-chars.md` is created, which the `eddie`/`arthur` prompt loads via hook when the user mentions "status", "blocked", "in progress" etc.

### 5.2 `extract_actions` (v2, planned)

Generate a checklist from a source (document path, chat range, email import). Parameters:

- `sourceRef` — path, id or chat message range.
- `outputPath` — default `checklists/extracted-<timestamp>.md`.
- `projectId` — default: active project.

Returns: `{ path, itemCount, size, vanceUri, markdownLink }`.

v2 if the use case comes up often enough that a dedicated tool saves the prompt token budget. v1 simply does this with `doc_write` + LLM inference.

### 5.3 v2 — planned, not in v1

- `checklist_set_status(path|id, itemIndex|itemText, status)` — granular without a full-body rewrite.
- `checklist_add_item` / `checklist_remove_item` — analogous.
- `checklist_stats(path|id)` → `{ total, open, done, blocked, … }` — when another worker wants to read the progress of a checklist.

---

## 6. Renderer behavior — edge cases

- **Empty checklist:** empty state in the view (`VEmptyState` with "No items yet. Press `Enter` to start.").
- **Item with `extra._statusChar`:** the renderer shows the custom char as a small badge next to the status box; a click opens the standard status dropdown plus an entry "Custom: `[<char>]`".
- **Multi-line `text`:** the view renders with `whitespace-pre-line`, edit mode shows a `<textarea>`. Continuation indent in the MD source is discarded on display.
- **Invalid `priority` value** (e.g. `priority: "urgent"`): treated like missing (normal); the value stays in `extra` and is returned round-trip-preserving on writing.
- **Mixed plain bullets and checkboxes** in MD on reading: plain bullets are interpreted as `open`, save writes canonically with `[ ]`. **Expected behavior**, no warning.

---

## 7. Mapping to other Vancetope concepts

- **Memory:** Checklist documents are indexed in the project RAG (default `ragEnabled: 'auto'` for md/yaml/json mime, see the assumption in `doc-kind-items.md`). Status and priority fields are compact enough that RAG hits on "what is blocked?" work.
- **Knowledge graph:** Items are not nodes in v1. If someone wants "all blocked tasks as subjects of an insight", that is a separate spec point.
- **Settings:** No special settings in v1.
- **Wizards:** v2 could offer a `wizard:checklist-new` that guides the user through "Title? Initial items? Default priority?" — not currently.
- **Recipes / manuals:** The manual `manuals/checklist-status-chars.md` (see §5.1) explains the extended chars to the LLM. Engine prompts stay compact; the manual is loaded on demand via `manual_read('checklist-status-chars')`.

---

## 8. Open points

- **Nested subtasks** — planned as `kind: tree-checklist` (fourth items variant, after `list` / `tree` / `checklist`). Four kinds for each combination of {flat, tree} × {without status, with status} are clearer than two kinds with optional fields. The decision is pending until the first real nesting request.
- **Make the status char mapping configurable?** A tenant could argue that `[!]` for "important" (Obsidian) is more widespread than for "blocked". If feedback comes in that direction: mapping overridable in `_vance/settings/checklist.yaml`, default stays this spec. Out of scope v1.
- **Aggregate over several checklists** — use case: "show me all blocked items in all project checklists". Requires either Mongo-side indexing of the items (today they lie only in the `inlineText` body) or a brain-side aggregator tool that scans all checklists. Both v2.
- **Item IDs for stable references** — when `checklist_set_status` comes, a stable ID per item is needed (today the position in the array identifies). Proposal: optional `id` field, the codec fills missing ids on the first save (like `calendar.events.id`). Will be specified with the tool.
- **Multi-line item texts in the MD round trip** — same open point as in `doc-kind-items.md` §7; continuation indent works, the style decision is pending.
