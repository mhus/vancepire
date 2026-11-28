---
triggers: tools, tool_list, tool_description, server tools, client tools, client_*, RAG tools, rag_*, memory_search, search memory, project memory, scratchpad, exec, sandbox, tool discovery, what tools are there
summary: Tool catalogue overview — server vs. client tools, tool_list / tool_description discovery, scratch + exec sandboxes, RAG + memory_search, tagging.
---
# Tools catalogue and composition

Two universes of tools share the same dispatcher:

> Files and commands on the server side run on the project's **runner**
> (`manual_read('runner')`). Without a runner the `runner_*` tools are missing
> from your tool list — use documents and client tools instead.

- **Server tools** — run in the brain. Always available.
- **Client tools** (prefix `client_*`) — run on the user's foot
  client when one is connected. Act on the user's machine.

Use `tool_list()` for the full name inventory (names only — optional
`prefix` filter) and `tool_description(names=["a", "b"])` for the
schemas of the candidates you picked. Batch the names: one call for
every tool you are weighing, not one call per tool.

## Files and commands on the runner

A project with a runner has a sandbox the LLM controls, outside the brain:

- `file_write / read / list / delete` — UTF-8 files in a RootDir on the runner.
  Survives restarts; visible to every session in the same project.
- `execute_javascript code=…` — sandboxed GraalJS in the brain. Scripts can
  call other tools through the `vance.*` host binding. See `manual_read scripts`.
- `exec_run command=… [waitMs=…]` — shell command in the RootDir (CWD = its
  root). Returns a job id if it doesn't finish in time. `exec_status id=…`,
  `exec_tail id=…` and `exec_kill id=…` follow up; `exec_list` shows the jobs.

Typical flow: `file_write` a file → `exec_run` to act on it (`git clone`,
build, grep) → `file_read` to inspect outputs. The generic `file_*` / `exec_*`
tools go to the runner, a connected foot or a daemon, whichever the work target
(`work_target_get`) names.

## Client-side filesystem + exec

When a foot client is connected, these are available:

- `client_file_list / read / write / edit` — operate on the user's
  actual filesystem. Absolute paths; `~` expands to home.
- `client_exec_run / status / kill` — shell on the user's machine.
- `client_javascript code=…` — sandboxed GraalJS on the foot. Has its
  own `client.*` host binding (see `manual_read scripts`).

Use these when the user asks about *their* files, not project files.
When a client is connected, a `## Environment` system block states its OS,
shell and working directory — write `client_exec_run` commands in that
platform's dialect (Windows `cmd.exe` vs. POSIX `sh`), don't assume bash.

## Memory + RAG

- `scratchpad_set / get / list / delete title=…` — named-slot persistent
  notes per think-process. Use to remember intermediate findings, plans,
  anything you need next turn that isn't natural chat.
- `memory_search query=<text> [topK=5] [minScore=0] [pathPrefix=…]`
  — search the project's auto-indexed default memory (everything under
  `documents/`). First reflex when the user asks "do we have anything
  on X" or you suspect a relevant doc exists. Returns hits with score,
  path and content excerpt. Use `pathPrefix` to scope to a folder
  (`documents/meeting-notes/`, `_vance/recipes/`, …); use `minScore=0.6+`
  for strict matches only.
- `rag_create / list / query / add_text / add_scratch_file / delete`
  — *named* RAG collections separate from the default memory.
  `rag_query name=<rag> query=<text>` for those. Reach for these only
  when working with a deliberately-curated index; the default project
  memory is `memory_search`'s territory.

## Web

- `research_search query=… modality=web` — multi-provider web search
  routed through the project's search-source documents
  (default backed by Serper.dev). Use for fresh facts or anything
  you don't already know. Pass `modality=image|video|pdf|news|
  academic|encyclopedia` for those formats. Use `research_rich` when
  the user wants a mixed view across formats.

## Compute

- `execute_javascript code=…` — runs JS in the brain. Prefer this
  over guessing arithmetic or algorithmic answers.
- `current_time [zone=…]` — wall-clock time.

## Process orchestration

- `process_list` — siblings in the current session.
- `process_status name=…` — one process detail.
- `process_spawn name=… recipe=ford [task=…] [skills=[…]]` — spawn a sub-process (optionally handing it skills).
- `process_steer name=… content=…` — drive another process. See
  `processes` doc.
