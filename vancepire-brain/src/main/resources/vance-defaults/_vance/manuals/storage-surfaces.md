---
triggers: storage, where to save, persist, Datei speichern, Document vs scratch vs exec, save file, durable storage, ephemeral, scratchpad, RootDir
summary: Where to put a file — Document (long-lived, indexed) vs scratch (RootDir on the runner) vs client file. Choose by audience + lifetime.
---
# Storage Surfaces — where to put a file

Vancepire has three distinct stores. Picking the wrong one is hard to
undo: the file ends up where the user can't find it, or where it
can't be processed. Choose by *who reads it next* and *how long it
should live*.

> The scratch store is a RootDir on the project's runner. If the project has
> no runner, there is none — choose between Document and client file.

## When to consult

You are about to write something to disk / persist a file / save a
result — and it isn't obviously a Document yet. The right answer
depends on lifetime and audience, not on what the user typed.

## The three stores

### Document — long-lived knowledge

Tools: `doc_write`, `doc_edit`, `doc_*`.

The project's indexed, searchable, auto-summarised, tagged
knowledge base. Default for **anything the user will want to find
again**: research results, summaries, comparisons, decisions,
specs, notes, lists, tables.

When the user says *"save X as Markdown"* / *"save this for
later"* → Document.

### Scratch — short-lived work files

Tools: `file_write`, `file_read`, `file_grep`, `exec_run` (with the work
target on the runner).

The project's on-disk sandbox on the runner. Use for:

- intermediate artefacts you'll process next (CSV/JSON fixtures,
  parsed dumps),
- scripts you're about to run,
- pipeline outputs that aren't worth keeping after the step.

**Not searchable, not part of the user's knowledge base, may be
discarded on suspend.** When a scratch file turns out worth
keeping, promote it: `file_read` it, then `doc_write`.

### Client file — the user's own filesystem

Tools: `client_file_write`, `client_file_read`, `client_file_*`.

The host machine where the user's foot CLI runs — their actual
disk. Only when the user **explicitly** asks for a local file:

- a code project they edit outside Vancepire,
- a lab notebook on their machine,
- a download to their downloads folder.

Vancepire does not index or search these. Don't volunteer this surface
unless the user names a local path.

## Decision shortcuts

| User intent | Surface |
|---|---|
| "Save/note/write down X for me" | Document |
| "Make a Markdown / a table / a report" | Document |
| "Analyze the CSV for me" (intermediate) | Scratch → result to Document |
| "Write the file to `~/Downloads/foo`" | Client file |
| "Throwaway script — anywhere is fine" | Scratch |
| Pipeline intermediates, parsed dumps | Scratch |

## Anti-patterns

- Saving a finished report to **scratch** because "it's just one
  file" — user opens the documents list, doesn't find it, asks
  again. Wrong store.
- Writing to **client_file** when the user didn't mention a local
  path — the file lives where Vancepire can't see it.
- Treating **Document** as a temp store for intermediates — the
  auto-indexer and summarisation cost are wasted on throwaway data.
