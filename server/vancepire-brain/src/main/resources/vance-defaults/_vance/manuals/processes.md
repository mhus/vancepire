---
triggers: process, sub-process, hand skills to worker, delegate skills, subprocess, spawn, delegate, delegieren, parallel work, background worker, process_spawn, process_steer, process_list, process_status, process_history_text, orchestration, Sub-Agent, side task, includeTerminated, geschlossene worker, terminated processes
summary: Spawning sub-processes (process_spawn / process_steer / process_list / process_status / process_history_text) — when to delegate work to a side worker, how to hand it skills (process_spawn skills=[…]), how to discover and inspect them.
---
# Sub-processes and orchestration

A think-process is a running engine instance with its own chat log,
scratchpad, and memory. Multiple processes can live in the same
session — typically one main one talking to the user plus zero or
more sub-processes doing focused background work.

## Spawning

```text
process_spawn name=researcher recipe=ford task="Summarise design docs"
```

The new process starts in `READY` and immediately writes its greeting
into its own chat log. It's now visible to `process_list`.

### Handing skills to the worker

The worker does not see your skills. If the task needs one — a report
format, a debugging method — hand it over instead of paraphrasing it in
`task`; a one-line description loses the actual rules:

```text
process_spawn name=reporter recipe=analyze task="Report on remote work" skills=["report-writing"]
```

Name skills from your "Available skills" list or your active skills.
They are active in the worker from its first turn. An unknown or
disallowed name fails the spawn. Skills that are active on you go along
on their own — unless they declare `delegation: stay` (e.g.
`decision-frame`, which is about this conversation, not the work).

## Talking to a sub-process

```text
process_steer name=researcher content="What's the project's licence?"
```

Returns the new chat messages produced by the target during that turn
(typically one `ASSISTANT` reply). Synchronous: the call blocks until
the target's turn is done. The target runs on its own scheduler lane
so different sub-processes can work in parallel.

**Self-steer is rejected.** You cannot `process_steer` your own
process — that would deadlock. Reply to the user normally instead.

## Patterns

### Delegate-and-merge

When the user asks for something that needs different expertises or
parallel work:

1. `process_spawn` two sub-processes with distinct goals.
2. `process_steer` each in turn (or in parallel — they're separate
   lanes).
3. Read their outputs, synthesise, reply to the user.

### Persistent specialist

A long-lived sub-process that the user (or you) keeps consulting:

1. `process_spawn name=lawyer recipe=ford task="Read all licence files"`.
2. Steer it once with the bulk reading task.
3. From now on, every legal question goes there via `process_steer`.

### Background research

Spawn a process to do something slow while you continue the user
conversation:

1. `process_spawn name=indexer recipe=ford task="Build a RAG over /docs"`.
2. Steer it once: `"Walk /docs, ingest each into rag_create+add_scratch_file."`.
3. Carry on talking to the user. Later, query the resulting RAG.

## Lifecycle

- `READY` — engine started, idle.
- `RUNNING` — currently processing a turn.
- `SUSPENDED` / `STOPPED` / `DONE` — terminal-ish states (engines decide).
- `CLOSED` — terminal. Process is gone from the live view; chat log
  persists.

The chat log persists. You can re-attach to a sub-process across
sessions of the same project (project-scoped start carries
the persistence with it).

## Discovery — `process_list`

```text
process_list(includeTerminated=false)   # default: live workers only
```

Returns name, engine, status, goal of every think-process in the
current session. Default `includeTerminated=false` hides `CLOSED`
processes — they would clutter the live view. Set
`includeTerminated=true` when you need to find a worker that has
already finished, e.g. to pull its transcript via
`process_history_text`. Authoritative for the whole session
including survived-past-compaction names.

## Inspection — `process_status` and `process_history_text`

- **`process_status(name=…)`** — one-shot detail for a process:
  status, engine, goal, message counts. Cheap, no content.
- **`process_history_text(name=…)`** — pull the full chat
  transcript of another process as one Markdown block. Use when
  the worker's `<process-event>` summary leaves out the detail
  you need (sources consulted, exact tool-call results,
  intermediate reasoning). See `manual_read('process-history')`
  for the full signature, filtering options, and anti-patterns.

The header of every RELAY'd worker reply in your chat-history
starts with `**[Worker <name> → <status>]**`. That's how you
find worker names without a tool call — just scroll your own
history. `process_list` is the fallback when memory-compaction
has stripped the header.
