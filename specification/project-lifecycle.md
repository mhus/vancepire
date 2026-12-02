# Vancepire — Project Lifecycle

> Desired state (wanted) and actual state (what the server is doing right now) of a project, the transitions `bring` /
> `suspend` / `idle` / `close` and the relation to sessions and runner. What runs *inside* a session is described in
> [session-lifecycle.md](session-lifecycle.md).

Vancepire runs as **one server process**. There is no distribution of projects, no ownership and no leases
on projects.

## 1. What a project is

- Documents, RAG, settings and skills are project-scoped.
- A project has 0..N sessions with 0..N think processes each.
- Files and commands of a project live on a **runner** (RootDirs there). Nothing project-local stays behind in the server.
- A project is *loaded* when its engines, schedulers and hooks have been started up in the running process
  (`ProjectActivationRegistry`).

## 2. Desired and actual state

**Desired** (`ProjectDocument.status`, `ProjectStatus`): what someone wants. It survives restarts.

| Desired | Meaning | Woken by |
|---|---|---|
| `INIT` | new, never started, wants to run | any start |
| `RUNNING` | should run | – |
| `IDLE` | stopped because the users stayed away | only by a human, not by events or scheduler |
| `SUSPENDED` | deliberately stopped | only by an explicit start |
| `CLOSED` | archived | `reopen` |

**Actual** (`ProjectDocument.actualState`, `ProjectActualState`): `STOPPED`, `STARTING`, `RUNNING`, `STOPPING`. It
describes only the running process. When the server starts it is set to `STOPPED` for all projects
(`ProjectStartupReclaimer.forgetPreviousRun`), so nothing has to be repaired after a crash.

## 3. Transitions (`ProjectLifecycleService`)

This is the only place that orchestrates transitions. `ProjectService` knows only the atomic Mongo operations.

### bring

`INIT | IDLE | SUSPENDED | RUNNING → RUNNING`, serialized per project.

1. If the project is already `RUNNING` **and** loaded, nothing happens.
2. Release old client bindings of its sessions.
3. Desired → `RUNNING` as a strict compare-and-set: a concurrent `suspend` or `close` wins.
4. Actual → `STARTING`, ensure RAG, publish `ProjectEnginesStartRequested`.
5. Register as loaded. If a listener throws, the project does not stay loaded and the next `bring` repeats
   everything.
6. Check that the desired state is still `RUNNING`, then actual → `RUNNING`.

`bringIfWanted` is the path for machine triggers (event, hook, scheduler): it wakes neither `IDLE` nor `SUSPENDED`.

### release

Unloads a loaded project **without** changing the desired state: actual → `STOPPING`, `ProjectEnginesStopRequested`, actual →
`STOPPED`. The next trigger starts it again.

### suspend and idle

Write the desired state first (`SUSPENDED` or `IDLE`) and then unload. `idle` additionally interrupts and suspends
the open sessions. Both are idempotent; on `CLOSED` they are a conflict.

### close and reopen

`close` sets `CLOSED` first (from then on nothing starts any more), unloads, discards the project RAG and moves it to the
archive group. System projects are rejected. `reopen` leads back via `INIT` into the group of origin and starts
the project.

The tenant project `_tenant` is *homeless*: it never runs, its documents are the cascade layer for all others.

## 4. Starting on its own

`ProjectStartupReclaimer` starts, at server start and periodically afterwards, all projects that want to run
(`INIT`/`RUNNING`) and are either `PERMANENT` or `AUTO` with waiting background work (`ownerRequired`, derived from
schedulers and hooks).

| Property | Default |
|---|---|
| `vance.project.autostart.enabled` | `true` |
| `vance.project.autostart.interval` | `PT5M` |

`ProjectIdleUnloadSweeper` unloads `AUTO` projects that had nothing to do for a longer time (no connected client,
no running or waiting process, no exec job, no scheduler nearby). It is active only together with the wakeup
(`vance.project.wakeup.enabled`, default off), see [scheduler.md](scheduler.md).

## 5. Sessions and runner

- `suspend`/`idle`: stop engines, the RootDirs on the runner stay in place.
- `close`: additionally discard RAG; the RootDirs stay until the project is deleted.
- `bring`: only RAG and engines; nothing project-local has to be created in the server.

## References

[session-lifecycle.md](session-lifecycle.md) · [architecture-scopes-clients.md](architecture-scopes-clients.md) ·
[work-target.md](work-target.md) · [scheduler.md](scheduler.md)
