# foot Todo/Plan Rendering

> How the foot CLI surfaces a process's TodoList ("plan"). Notes on the
> August 2026 fix that reconnected plan rendering after it had gone
> silently invisible.

## Symptom

An engine (Frankie via the `coding` recipe, or Arthur in plan mode)
creates a plan — `todo_create` / `PROPOSE_PLAN` on the brain persists
the todos and emits a `todos-updated` WebSocket notification. In foot
the user saw the `╔═══ Plan ═══╗` banner but **no plan items**.

## Root cause

`todos-updated` was handled by `TodosUpdatedHandler`, which routed the
list into `PlanModeState.setTodos(...)`. But **nothing read it back**:

- `PlanModeState.todos(...)` had no callers.
- `StatusBar` — documented as the consumer that "pins the TodoList as a
  persistent panel above the prompt" — no longer references
  `PlanModeState` at all. The panel was dropped in the render-free
  StatusBar refactor (see `foot-status-bar-rendering.md`) and the todo
  consumer was never reconnected.

So the items lived in dead state and were structurally invisible,
independent of the engine. Two secondary facts made a mode-gated
revival a bad fit:

- The old panel was gated on a non-`NORMAL` `ProcessMode`, and
  **Frankie never emits `process-mode-changed`** — that whole plan-mode
  UI path is Arthur-only.
- The `plan-proposed` banner (`PlanProposedHandler`) carries no items by
  design — `PlanProposedNotification` has only `summary` (which
  `todo_create` passes as `null`) and `planVersion`. The items only ever
  travel on `todos-updated`.

## Fix

`TodosUpdatedHandler` now renders the list to the **scrollback** on
change, via `ChatTerminal.printBoxed(...)` (the same primitive the
sandbox-warning box uses), in addition to keeping the `PlanModeState`
routing for the prompt-tag consumer:

```
┌───────────────────────┐
│ Plan — chat           │
│ ✓ Read the file       │
│ ◐ Edit the config     │
│ ○ Run the build       │
└───────────────────────┘
```

Status glyphs: `✓` completed, `◐` in-progress, `○` pending. Item text
is `content`, falling back to `activeForm` when `content` is blank.

Engines re-emit the **full** list on every status change, so the
handler keeps a per-process signature (`status:content` per item) and
suppresses reprints when the list is unchanged — a burst of status-only
updates does not spam the scrollback. An empty list clears the
signature so the next non-empty plan prints again.

This is engine-agnostic (Arthur and Frankie both surface their plans)
and does not depend on the bottom-pinned live region, which stays
render-free.
