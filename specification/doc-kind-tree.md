# Vancetope — Document Kind `tree`

> Specifies the **`tree` payload** for documents that carry a hierarchical, ordered set of items. Builds directly on the `list` schema — same per-item shape, same three on-disk formats — and adds `children`-based nesting.
> See also: [doc-kind-items](doc-kind-items.md) | [web-ui](web-ui.md)

---

## 1. Purpose

`kind: list` (see [doc-kind-items](doc-kind-items.md)) is explicitly **flat**. As soon as items carry real hierarchy — outliners, structure plans, enumerations with sub-points — `kind: tree` comes into play. Both kinds use the same codec style, a different item model (recursive `children`).

Separation instead of a shared editor with a mode switch:

- **list** is 1D — reorder is one-dimensional, the editor minimal.
- **tree** is 2D — reorder + indent/outdent. Different affordances, different key bindings, different D&D rules.
- A shared editor would have to impose the complexity part of tree on list documents too. Better two components.

**What this spec determines:**
- Extended item schema (`children` recursive).
- Format mapping md/json/yaml with nesting.
- Editor behavior v1 — keyboard indent instead of full 2D drag.

**What it does not determine:**
- Multi-select bulk operations across hierarchy boundaries (see §6).
- Drag between levels (§4 v1 limit, §6 future).
- `kind: mindmap` — a kind of its own, a spec of its own, different UI (graph layout).

---

## 2. Item model

Per item:

| Field      | Type             | Required | Meaning                                                                   |
|------------|------------------|---------|---------------------------------------------------------------------------|
| `text`     | `string`         | yes     | Display text, one or several lines.                                       |
| `children` | `Item[]`         | no      | Subordinate items, recursive. Missing / empty array = leaf node.          |

**Forward compatibility:** as with `list`, unknown fields are passed through via the `extra` map (json/yaml). Markdown can only represent `text` + nesting — other fields are lost in the md round trip, documented behavior.

**Canonical form** (JSON):

```json
{
  "$meta": { "kind": "tree" },
  "items": [
    { "text": "parent", "children": [
      { "text": "child", "children": [
        { "text": "grandchild", "children": [] }
      ]}
    ]},
    { "text": "second top-level", "children": [] }
  ]
}
```

`children` may be omitted for leaves or written as an empty array — on writing canonically `[]` for "explicitly a leaf", omitted is also accepted on reading.

**Header convention per format:** identical to [doc-kind-items §2](doc-kind-items.md#2-item-model) — both JSON and YAML carry `kind` in a `$meta` mapping at the top level. MD front matter unchanged.

---

## 3. On-disk formats

### 3.1 Markdown

```markdown
---
kind: tree
---
- parent
  - child
    - grandchild
- second top-level
```

**Reading rules:**
- Front matter as with `list` (`---` fences, flat key/value, `kind:` privileged).
- Body: every line that begins with `\s*[-*]\s+` is an item. The number of spaces **before** the bullet marker determines the depth.
- Depth calculation: indent in spaces, divided by **2** (two spaces per level — markdown convention). Tabs are interpreted as 4 spaces. Items whose indent is not a multiple of 2 are mapped to the next flatter level.
- An item that is indented deeper than its direct predecessor + 1 is capped to predecessor + 1. There are no "skip-level" nodes.
- Continuation lines (multi-line text) as with `list`: following lines with indent ≥ item indent + 2 *and* without a bullet marker of their own attach to `text` with a `\n` separator.

**Writing rules:**
- Pre-order DFS. Per item: indent (depth × 2 spaces) + `- ` + first `text` line.
- Continuation: following lines with indent + 2 additional spaces.
- `extra` fields per item are lost (md limitation).
- Trailing newline at EOF.

### 3.2 JSON

`$meta` wrapper for `kind`, `items` as a top-level array with `children: []` recursively. On writing:
- 2-space indent, pretty-printed over several lines.
- Order of the top-level keys: `$meta`, `items`, then passthrough.
- Order of the item keys: `text`, then `children`, then `extra` fields in insertion order.

### 3.3 YAML

```yaml
$meta:
  kind: tree
items:
  - text: parent
    children:
      - text: child
        children:
          - text: grandchild
            children: []
  - text: second top-level
    children: []
```

Single document with `$meta` as the first top-level key. Block-style sequences, 2-space indent, one item per line (with continuation block for multi-line `text`). String shorthand as with `list` is **not** accepted for tree: an item without `children` must be written as an object, because otherwise the separation between "item text" and "sub-item" becomes ambiguous.

---

## 4. Server path

Like `list`: **no endpoint of its own**, no server-side parser. The editor loads the document via `GET /documents/{id}`, parses in the browser, writes the serialized body back with `PUT /documents/{id}`. The existing `HeaderStrategy` path automatically mirrors `kind: tree` onto `DocumentDocument.kind` — no server change needed.

---

## 5. Web UI

### 5.1 Editor activation

- **`kind === 'tree'`** + format ∈ {md, json, yaml} → the tree editor is offered in addition to the raw editor. Tab switch `Tree` / `Raw`, default `Tree`.
- Otherwise: raw editor only.

The tab switch is in-memory (codec round trip), no REST calls. The save path is the existing document update path.

### 5.2 Scope of functions v1

| Feature                              | v1 | Note |
|--------------------------------------|----|-------|
| Read-only render (recursive)         | ✓  | first incarnation |
| Add / edit / delete per node         | ✓  | inline edit, same shortcuts as list |
| Reorder (drag & drop) within the same level | ✓ | vue-draggable-plus, nested per group `tree-{depth}` (or the same group name; re-parent test via parent path) |
| Indent / outdent                     | ✓  | **Keyboard shortcuts only**: Tab / Shift+Tab in edit mode |
| Add-child button on the item         | ✓  | appears on hover, inserts an empty item as the first child |
| Expand / collapse                    | ✓  | via click on the disclosure triangle per node, does not persist |
| Drag between levels (re-parent via drag) | ✗ | see §6 |
| Multi-select across hierarchy        | ✗ | see §6 |

### 5.3 Keyboard shortcuts

In the edit mode of a node:

| Key              | Action |
|------------------|--------|
| `Enter`          | Commit, new sibling item after it (same depth), edit on the new item |
| `Shift+Enter`    | Newline in `text` (multi-line item) |
| `Tab`            | **Indent** — the current item becomes a child of the direct preceding sibling. Edit stays active, cursor unchanged |
| `Shift+Tab`      | **Outdent** — the item moves up one level (becomes a sibling of its parent). If already at top level: no-op |
| `Esc`            | Cancel |
| `Backspace` (empty) | Delete item, focus on the previous node (DFS-prev) |

**Indent rules:**
- Indent works only if a direct preceding sibling exists. First sibling in the level → no-op.
- Children of the indented item move along (the whole subtree piece stays together).
- Outdent moves the item *after* the current parent (to the end of the sibling row of the parent's parent). Children move along.

### 5.4 Drag-reorder rules

- Within the same level: grab the drag handle, move vertically between siblings. Reorder under the common parent.
- **Not allowed v1:** moving an item between levels by drag. Use Tab/Shift+Tab for that.
- Implementation: all `VueDraggable` instances deliberately do *not* share the same `group` name — every level has its own group, so that `vue-draggable-plus` forbids cross-level drops from the start. Visually clear: items from the current level show a drop position, other levels do not.

### 5.5 Components

- `<TreeView>` — top-level container, renders the `<VueDraggable>` of the top-level items.
- `<TreeNode>` — per node: disclosure triangle, drag handle, text/edit, trash icon, add-child button. Contains itself recursively for its `children` (again enclosed by its own `<VueDraggable>` with the level's own group ID).

### 5.6 Visual conventions

- **Indent per level:** 1.5rem left.
- **Disclosure triangle:** `▾` (open) / `▸` (closed). Default open. State lives in the tree component, is lost on reload — no persistence in v1.
- **Drag handle:** `⠿` as with list, but separate per level instance.

---

## 6. Future (not v1)

### 6.1 Drag between levels (re-parent via drag)

Full 2D drag with drop zones between items, at item end edges and when hovering over a node (= "make me a child"). Implementation focus:

- **Drop zone detection:** on `dragover` detect the position within the row — upper half = drop-above, lower half = drop-below, X offset right of the indent = "become child".
- **Self-drop protection:** an item must not be dragged into its own subtree. At drag start we mark all nodes in the subtree and block drops there.
- **Live preview:** an indent indicator during the drag shows which depth would result on drop.

This is 3-4× more code than the keyboard variant and needs its own UX iteration. We will do it as soon as real usage shows that Tab/Shift+Tab is not enough.

### 6.2 Multi-select across hierarchy

`list` has shift/ctrl-click selection and bulk delete. In `tree` this is open:

- **What happens on bulk delete of a parent** — delete children along or promote them? Both behaviors are valid; the default is not clear.
- **Range select across levels** — the range goes in DFS order, which is intuitive, but visually it can be confusing because the selected nodes are not contiguous.

Better to wait for a use case first, then build.

### 6.3 Persistent expand/collapse

Keep the state per node on reload — either as a per-user setting (`webui.tree.<docId>.collapsed`) or directly in the document as an `extra` field per item. Both ways have drawbacks: the user setting grows without bound, item `extra` makes document diffs less readable. Not now.

---

## 7. Open points

- **Markdown indent size:** 2 spaces is the common default, but 4 is also widespread. The codec reads **both** (every indent level is normalized on reading), writes canonically **2**.
- **Empty items in the hierarchy:** an empty `text` with `children` is allowed — the node acts as a pure grouping element. In md format it is written as `- ` without text. Stable on round trip.
- **Order of the item keys** on writing: `text` first, then `children`, then passthrough `extra`. Enough for now; recipe tooling and LLM output quality can sharpen the convention later if needed.
