---
triggers: vance.documents, script reads document, script writes document, Cortex script API, documents.read, documents.write, script-side document access, JS script vance API
summary: Inside a running JavaScript script, the project's documents are reachable via `vance.documents.*` (read/write/list/exists/delete/meta). A native binding of the brain's script engine; Python scripts on the runner do not have it.
---
# Script Document API (`vance.documents.*`)

A running JavaScript script can read, write, list and delete documents
of its own project. Python runs on the runner, outside the brain, and has no
access to documents — see `python.md` for moving data in and out.

## When to use

- A JavaScript script needs project data (input files,
  configuration documents, prior outputs).
- Script wants to persist its result as a document instead of just
  printing to stdout.
- Script needs to discover what documents exist (e.g. iterate every
  Markdown file under a folder).

If the goal is to *invoke* a script from an LLM turn, see `scripts.md`
for the tools (`execute_javascript`, `script_run_doc`). This manual is
about what the script can *do* from its own runtime.

## Scope and identity

The script never names its tenant or project explicitly — both come
from the spawn context and the API binds to them automatically. A
script cannot reach documents in another project, even by guessing a
path. Permissions are the spawning user's; nothing is escalated.

Paths follow the standard project layout (`notes/foo.md`,
`data/seed.json`, `scripts/utils.js`). A **relative path resolves against
the run's current path** (`documentBasePath` — where it is the script's
own folder, `data/out.md` lands next to the script); a **leading `/` is project-root absolute**. Most runs
(Cortex, Hactar) set no base, so relative paths are
project-root-relative there. The `_bin/` trash folder is read-only to
scripts — writes there are rejected with a clear error.

## JavaScript surface

In a JS script the binding is already there as `vance.documents`:

```js
const txt = vance.documents.read("notes/seed.md");

vance.documents.write("output/report.md", "# Summary\n\n…");

if (vance.documents.exists("config.yaml")) {
  const cfg = vance.documents.read("config.yaml");
  // …
}

for (const entry of vance.documents.list("data/")) {
  console.log(entry.path, entry.kind, entry.size);
}

const meta = vance.documents.meta("notes/foo.md");
// meta = { id, path, name, title, kind, mimeType, size, tags, createdAt, version }

vance.documents.delete("scratch/temp.json");  // soft-delete → _bin/
```

Missing documents make `read` / `meta` throw an Error; `exists` and
`delete` return booleans.

## Methods

| Method | JS | Behaviour |
|---|---|---|
| read | `vance.documents.read(path)` | UTF-8 text. Throws on missing. |
| write | `vance.documents.write(path, content)` | Idempotent upsert. Refuses `_bin/`. |
| exists | `vance.documents.exists(path)` | Returns bool. |
| delete | `vance.documents.delete(path)` | Soft-delete (move to `_bin/`). Returns bool — `false` if not found. |
| list | `vance.documents.list(prefix?)` | Summary objects, `_bin/` excluded. |
| meta | `vance.documents.meta(path)` | Summary object. Throws on missing. |

`write` is idempotent — creating-or-updating happens transparently.
For existing documents `title` and `tags` are preserved untouched;
only the content changes.

## What's intentionally not in v1

- **No `readBytes` / `writeBytes`.** Binary documents (PDFs, images,
  uploads) require multipart handling on the REST side and have an
  awkward `Int8Array` mapping at the GraalJS boundary. Plain-text
  read/write covers the bulk of use cases today.
- **No cross-project access.** Each script sees only its own
  project. Cross-project workflows go through spawn tools at the LLM
  level, not through script-side imports.
- **No `vance.documents.*` in Python.** Python scripts run on the runner and
  receive no credentials for the brain. Move data with `doc_read` /
  `file_write` before, and `file_read` / `doc_write` after the run.
- **No live listing or globbing**, only path-prefix matching via
  `list(prefix)`. Patterns like `data/**/*.json` aren't supported —
  filter client-side after the prefix query.

## Anti-patterns

- **Don't catch and ignore errors silently.** Let them propagate so the
  run log shows the cause.
- **Don't loop `list()` for polling.** Document changes are not
  pushed to the script; you'd hammer the brain. If you need
  reactive behaviour, write a separate Cortex run triggered manually
  or via a workflow.
- **Don't write to `_vance/` or `_bin/`.** Both are system-managed
  prefixes; writes there are refused server-side.

## Failure modes

- **`Document not found: …`** — the path doesn't resolve in the
  project. Check spelling; `exists()` first if you want a non-throw
  check.
- **HTTP 403** — the spawning user lacks permission on the target
  document. The script runs with the user's grants; no override.

## See also

- `python.md` — Python on the runner.
- `scripts.md` — the JS-script ecosystem (Hactar engine, script
  documents, validation).
- `getting-started.md` — Cortex tabs and the difference between
  documents and runs.
