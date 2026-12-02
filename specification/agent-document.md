# Agent Document — `agent.md` per project

> A markdown document in the **project root** that is handed to every think process of this
> project when the prompt is built: the standing instructions for
> all agents working here — conventions, vocabulary, house rules.
> No tool call, no hook, no registration: the file exists, so
> it is in the system prompt.
>
> Status: v1 in production. Implementation in
> `vance-brain/.../memory/MemoryContextLoader.java` as one layer of the
> memory block.
>
> See also [`prompts-and-manuals.md`](prompts-and-manuals.md) (prompt discipline,
> manuals as the on-demand counterpart), [`settings-system.md`](settings-system.md)
> (`memory.*` settings) and [`memory-compaction.md`](memory-compaction.md)
> (the block in which it is transported).

## 1. Purpose and distinction

`agent.md` answers **one** question: *what must every agent in this project
know before it reads the first word?* The analogue is the `CLAUDE.md` in the
repo root — project knowledge that is not worked out, but presupposed.

Four channels border on it and are deliberately kept apart:

| Channel | Question | Load time |
|---|---|---|
| **`agent.md`** | How is work done in this project? | always, unasked |
| **Manual / skill** | How does *this one* capability work? | on demand (`manual_read`) |
| **`memory.*` settings** | Tenant/project policy as key-value | always, cascading |
| **Persona / facts** | Who is this person, what have they said? | always, but from `_user_<login>` |

The separation is a question of cost: `agent.md` is paid for without anyone
having asked for it. Everything that is irrelevant in the majority of processes
belongs in a manual — the same rule of thumb as for engine prompts
(`prompts-and-manuals.md` §2).

## 2. Location and cascade

Path: **`agent.md` in the project root**, default constant
`MemoryContextLoader.DEFAULT_AGENT_DOC_PATH`.

Resolved via `DocumentService.lookupCascade` — **first hit wins, no
merge**:

1. `agent.md` in the project
2. `agent.md` in the tenant's `_vance` project
3. Classpath default (currently **none** bundled — the level exists, but
   is empty)

A project that writes its own `agent.md` thereby **replaces** the
tenant-wide one. That is the intention: the project author should not have to
write against an invisible second source. Whoever needs tenant-wide rules
that a project cannot switch off uses `memory.*` settings — those
cascade additively.

**Why not `_vance/agent.md`:** `_vance/` is a reserved prefix
([`permission-system.md`](permission-system.md) R4) and requires ADMIN to write.
Exactly the WRITER who maintains the conventions of their project could then no longer touch the
file. It is user content, not a configuration artifact
— and therefore lies visibly in the root, where it also shows up in the document tree and in
searches.

## 3. Who reads it

Every think process whose engine assembles the memory block: **Arthur**,
**Eddie**, **Ford**, **Frankie**, **Trillian** (control + user loop). This
includes **workers**, and that is intended — the worker is the one who
writes; a coding worker without the project conventions is exactly the case for
which the file is created. A single worker type that does not need it
switches it off in its recipe (§5), instead of the code drawing a class boundary.

It is **not** read by [`LightLlmService`](light-llm-service.md) calls
(discovery, follow-up, title generation, classification). This is structural
and needs no filter: these calls have no think process and never call the
loader.

## 4. Form in the prompt

The content travels in the **memory block**, a *dynamic* system message — i.e.
behind the prompt-cache marker, so that an edit to `agent.md` does not invalidate the
cached engine prefix. Heading depending on the cascade level:

```
## Agent Notes (agent.md)                       ← project
## Agent Notes (from _vance: agent.md)          ← tenant
## Agent Notes (system default: agent.md)       ← classpath
```

**Dedup via the read state:** the full body goes out **once per process**;
from the next turn with an unchanged content hash only a stub sentence ("Agent notes unchanged from an earlier turn …") stands there, because the text is already
in the history of this process. Costs are thus per process, not per
turn. An edit changes the hash and re-injects the full text.

An existing but empty document renders only the heading — visibly
intentionally empty instead of silently absent.

## 5. Switching off and redirecting per recipe

Recipe param `agentDocument` (constant `AGENT_DOC_PARAM`), under `params:`:

| Value | Effect |
|---|---|
| *not set* | **Default: on**, path `agent.md` |
| `""` (or `null`) | off — this recipe type gets no agent document |
| `"notes/team.md"` | different path, same cascade |

Example: all Trillian recipes set `agentDocument: _vance/trillian/agent.md`.
Their conversation heads are WRITERs on the hub; in the hub root a foreign
counterpart could rewrite the standing instructions of loop and workers via a head
— under `_vance/` R4 prevents that ([trillian-engine](trillian-engine.md) §6f).

## 6. Client-side variant

A CLI client can additionally upload a **local** file from its
working directory — `VANCETOPE.md` → `AGENT.md` → `CLAUDE.md`,
overridable via `--agent-file`. It lands as a block of its own
`## Agent Notes (from client: <file>)` with the same dedup behavior and is
**opt-in per profile** via the param `useClientAgentDoc` (set in the
`foot:` profiles of the recipes).

The two are deliberately separate blocks: the project `agent.md` describes the
**project**, the client file the **machine** on which the human is currently sitting.
From the brain the latter is not writable.

## 7. What belongs in it — and what does not

**In:** conventions (naming, folder layout, report format), vocabulary
(what an internal term means *here*), hard rules ("`export/` goes to
customers — no drafts there"), audience and tone of the results.

**Not in:**

- **Secrets.** The body goes to the model. Reference instead of value —
  [`vault-access.md`](vault-access.md).
- **One-off facts** ("the deadline is now Friday") — that is memory, not a
  document that every process pays for.
- **How-to knowledge** about a capability — that is a manual or a skill.
- **Length.** Target: one screen. A page that nobody keeps in their head,
  the model skims over too.

## 8. Deliberately not

- **No merge across the cascade.** Two assembled instruction sets
  contradict each other sooner or later, and nobody sees where the second half
  comes from.
- **No tool of its own.** `agent.md` is an ordinary document; `doc_read` /
  `doc_write` / `doc_edit` suffice. An `agent_doc_set` would be a second
  write path past lock, versioning and writer identity.
- **No reload.** The effect sets in on the next turn, because the loader looks anew on
  every prompt build.
