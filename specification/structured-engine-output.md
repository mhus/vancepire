# Vancetope — Structured Engine Output

> How a conversational think engine **ends** a turn and derives its post-turn status (`BLOCKED` vs. `IDLE`) from it. Two mechanisms are in production today: **structured action** (Arthur, Eddie) and **natural stop** (Ford). Both are language-agnostic — the turn end and the "am I waiting for the user?" signal are determined **structurally**, not guessed from free text.
>
> See also: [arthur-engine](arthur-engine.md) | [ford-engine](ford-engine.md) | [think-engines](think-engines.md) | [recipes](recipes.md)

---

## 1. The problem being solved

An LLM has two output channels per turn: free text and tool calls. An engine that builds a chat turn from this needs two decisions **reliably**:

1. **Is the turn over** or should the model keep working (next tool)?
2. **Does the engine wait for user input afterwards** (`BLOCKED`) or does it keep running autonomously (`IDLE`, auto-wakeup on the next pending message)?

Historically (1) was guessed via an **intent-without-action regex heuristic** (free text against patterns such as "I'll do X" / "Ich werde X tun") and (2) via similar text patterns. This was language-biased (only EN/DE recognized), produced false positives on user follow-up questions and drove some providers (Gemini) into empty answers. Both mechanisms below replace this with a **structural** signal.

## 2. Mechanism A — structured action (Arthur, Eddie)

Arthur and Eddie inherit from `StructuredActionEngine`. Every turn ends with **exactly one** call of the engine's own action tool — `arthur_action` or `eddie_action` — which carries a typed object:

- `type` — the chosen action (`ANSWER`, `DELEGATE`, `ASK_USER`, `RELAY`, …).
- `reason` — short justification (for logs/trace).
- `message` — the user-facing text (for answering actions).
- The chosen `type` determines the post-turn status (e.g. `ANSWER`/`ASK_USER` → `BLOCKED`, actions that keep working → continue in the loop).

The action loop, the judge (extends if needed without a fixed upper limit), the mid-loop ESC and the wallclock net are described in [arthur-engine.md §3.4](arthur-engine.md); the shared core lives in `StructuredActionEngine`.

**Why a tool call instead of free text?** The `type`/`awaiting` discriminator comes explicitly from the model and is typed — no guessing from prose, language-independent. A turn without an action call is a breach of contract and is demanded again with a language-agnostic correction (max. `actionLoopCorrections` rounds).

## 3. Mechanism B — natural stop (Ford)

Ford implements `ThinkEngine` directly (no `*_action` tool). Ford ends a turn by **natural stop**, like Frankie / the Claude Code agent loop:

- As long as the model emits tool calls, the loop executes them and iterates on.
- The **first** assistant message **without** a tool call is the turn end — this text **is** the reply. There is no mandatory terminal tool.
- After an answer Ford goes to `IDLE` in both roles (worker: the parent can steer again; primary: ready for the next user message). `BLOCKED` is reserved for the obstacle (chat safety stop) — orchestrators read it as a question.

There is no routine round limit. A mid-loop ESC/`/pause` aborts without an answer; the safety nets measure getting stuck rather than volume (idle-stuck, empty answer, LLM error, wallclock per turn, opt-in `maxIterations`) and always end with a stop text — as a worker terminal `incomplete`, as a primary resumable `blocked`. Details in [ford-engine.md §4/§4a](ford-engine.md) and `planning/archive/ford-natural-stop.md`.

## 4. Why two mechanisms

- Arthur/Eddie are **conversational orchestrators** with a fixed vocabulary of actions (answer, delegate, ask, relay). The typed `*_action` discriminator maps this vocabulary directly and controls delegation/lifecycle in a structured way.
- Ford is a **reflex worker**: it works with tools and is done when it has nothing left to do. A mandatory terminal tool would be unnatural overhead; natural stop is the simpler, more robust contract. The per-role derived `awaiting` covers its dual role (worker vs. primary) without an extra signal.

## 5. History — the `respond` approach (retired)

An earlier iteration introduced a mandatory tool `respond(message, awaiting_user_input)` that **every** chat-oriented turn (Arthur, Ford, Eddie) had to call at the end. This approach is **completely superseded**:

- Arthur/Eddie migrated to the typed `*_action` tool (mechanism A).
- Ford migrated to natural stop (mechanism B).

The `RespondTool` still exists as a class, but is no longer used by any engine. The contract "a turn must end with `respond`" **no longer applies**.

## 6. Relation to other specs

- [arthur-engine §3.4](arthur-engine.md) — action loop, judge, ESC, wallclock (mechanism A, shared with Eddie).
- [ford-engine](ford-engine.md) — natural-stop loop (mechanism B).
- [think-engines §2.1](think-engines.md) — `pause` contract (the turn halts at the next safe boundary; fulfilled by all loops via mid-loop interrupt).
- [recipes.md](recipes.md) — `maxIterations` as a per-recipe budget/safety net.
