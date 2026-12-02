# Vancetope — Shooty (Guard System)

> **Shooty** is the engine-spanning guard system (it evolved from the
> completion guard; codename after H2G2 — Shooty & Bang Bang, the
> space police). A guard is a **JS script** that runs at a
> **point** (hook point) and decides imperatively — judge via
> LightLlm, doc reads, real checks — and acts imperatively. The **mechanism**
> is generic: script run via the shared `ScriptExecutor`, scratch stores,
> round cap, opt-in no-op; only the point and the fail strategy differ:
>
> | Point | fires when | typical action | Fail strategy |
> |---|---|---|---|
> | `STOP` / `TERMINATE` | yield point of an engine | `continueWith(prompt)` — follow-up into the own queue, the engine keeps working | **fail-open** |
> | `START` | once per real user turn | `activateSkill(...)` — e.g. activate skills automatically | **fail-open** |
> | `COMMAND` | before every engine command dispatch | `deny(reason)` — e.g. judge via LightLlm whether a command is safe | **fail-closed, hard** |
> | `TOOL` | before every exec-run execution (`exec_run` + `work_`/`client_` backends) | `deny(reason)` — e.g. check deterministically whether the command is dangerous | **fail-closed, hard** |
>
> The codename names the **subsystem** (`ShootyGuardService`, this spec);
> the **surfaces stay `guard`**: `vance.guard.*` in the script API, the
> `//guard` verb, the `guard:` recipe block (public contract, like "inbox" stays
> the view name next to Maximegalon).
>
> See also: [recipes](recipes.md) (`guard:` block) | [engine-commands](engine-commands.md) (runtime verb `guard`, COMMAND gate in the dispatcher) | [script-document-api](script-document-api.md) §7a (`vance.guard.*`) | [light-llm-service](light-llm-service.md) (judge backend for guard scripts) | [frankie-engine](frankie-engine.md) / [arthur-engine](arthur-engine.md) (yield and turn-start points)

Example (deterministic stop guard script):

```js
// _vance/guards/dev-done.js — no LLM, purely imperative
if (!vance.guard.loopValues.get('askedBuild')) {          // ask only once per loop
  vance.guard.loopValues.set('askedBuild', true);
  if (!/BUILD OK/.test(vance.guard.output)) {
    vance.guard.continueWith("Please run the build and report the result.");
  }
}
```

Examples for the new points:

```js
// trigger: start — activate a skill matching the request; the script
// runs per real user turn, the script decides (here: only the first time).
if (/release|deploy/i.test(vance.guard.task) && !vance.guard.sessionValues.get('releaseSkl')) {
  vance.guard.sessionValues.set('releaseSkl', true);
  vance.guard.activateSkill('release-checklist');
}

// trigger: command — check a command for safety with LightLlm (fail-closed!)
const v = vance.llm.callForJson("command-guard", "Is this command safe?", {
  command: vance.guard.command.name, args: vance.guard.command.args });
if (!v || !v.safe) vance.guard.deny(v.reason || "judged unsafe by the command guard");
```

---

## 1. Terms and delineation

- **Guard = script or Java handler.** Judge and action are **not a
  config field** — they are control flow. A guard **script** is a
  JS document (document cascade) or inline; a guard **handler** is
  a Java bean (`GuardHandler` SPI), referenced by name in the recipe.
  Both forms run through the same `ShootyGuardService` — same
  points, fail strategies, scratch stores, round caps, re-entrancy.
- **Generic, not engine-specific.** One shared
  `ShootyGuardService` (script and handler run + cap + scratch) and a generic
  verb family `guard` — no `//frankie.guard`. Every process can
  carry guards, at every point.
- **Point instead of "yield only".** The STOP/TERMINATE guard fires only where
  an engine signals "done" and would deliver — not per turn.
  The START guard fires per real user turn, the COMMAND guard per
  command dispatch.
- **Recipe-only, opt-in.** Without a `guard:` block (or runtime override)
  every point is a pure no-op, zero cost. The v2 completion guard semantics
  stay unchanged.
- **The guard does not guard itself.** Everything that arises out of a guard run
  (LightLlm calls of the script, commands of a
  skill activation, future hooks) lies outside Shooty's judgment —
  implemented as a re-entrancy marker (see §6).

## 2. Points and their anchors

### 2.1 STOP / TERMINATE — yield point (unchanged from v2)

Every engine calls at its yield point
`ShootyGuardService.evaluate(process, finalOutput, naturalStop)`.

| Engine | Yield point |
|---|---|
| **Frankie** | the two stop paths (natural stop / tool terminate) |
| **Arthur** | a turn with chat output that does **not** wait for the user (DELEGATE/WAIT delivery, before the process goes to IDLE) |
| **Eddie** | analogous to Arthur |

Arthur and Eddie share the base class `StructuredActionEngine`; the
call lives there **once** (`runCompletionGuard`). **Gate (deliberate v2
decision):** the guard fires only with `appendedChat &&
!awaitingUserInput` — a conversational reply parks the process as
await-user (BLOCKED) — challenging every "hi!" with "really done?"
would be exactly what the gate prevents. The
DELEGATE/WAIT yields on the other hand would otherwise go empty to IDLE — precisely there
`continueWith` gives the process more work. Frankie has no gate: its natural
stop always delivers.

### 2.2 START — per real user turn

`ShootyGuardService.guardsOnTurnStart(process, inbox)` — the common anchor
of all engines: **first** `resetIfUserTurn` (budget reset + loop scratch wipe),
**then** `runStartGuards` (order binding — the script starts on a
clean slate; the order lies in this one method so that it cannot
drift per engine):

| Engine | Anchor |
|---|---|
| **Arthur / Eddie** | `StructuredActionEngine.guardsOnTurnStart` (delegates to the service anchor) |
| **Ford** | `runTurnFor`, turn head — the `steer()` entry runs via the same method |
| **Frankie** | `runTurn`, directly after `drainPending` and before the prompt build — a start guard that activates a skill brings it into the **same** turn |
| **Trillian** | inherits `FrankieEngine.runTurn` — START runs along via Frankie's anchor |

Semantics (deliberately so): no config field "spawn or turn" — the START point
fires **once per real user turn** (detection like `resetIfUserTurn`:
`fromUser ≠ _guard`), and the **script decides** what it does
("every turn" vs. "only the first time" via scratch). Consequence:

- "Once per process" flags belong in `sessionValues` (survives the reset).
- Guard-injected turns fire **nothing** — otherwise every
  completion guard round would multiply the start guards.

### 2.3 COMMAND — gate before the dispatch

`ShootyGuardService.gateCommand(process, command)` — called in the
`EngineCommandDispatcher` **after** handler lookup, **before** `handler.handle`
(unknown verbs are not checked — they execute nothing). Thus it runs on
the lane with a fresh process.

**Exceptions from the gate:**
- Verb **`guard`** — self-management: otherwise a broken COMMAND guard
  locks the user out of `//guard clear`, the only way to switch off.
- **Re-entrancy marker active** (guard origin, §6) — a start guard that activates
  skills must not run through its own COMMAND gate (and
  generated LightLlm calls not either: they are no commands).

### 2.4 TOOL — gate before exec-run execution

**v3.2 — the `tool` point (formerly "v1 limit"):** The COMMAND gate
continues to judge only **engine commands** (control plane: `//verb`, skill sequences,
scheduled LLM/scheduler sources). LLM tool calls have had a point of their own since v3.2:
**`TOOL`** fires in the `ToolDispatcher` **before the execution** of
exec-run calls — scope is name-derived `exec_run` including `work_`/
`client_` backends (every surface that the model can reach); other
tool families (`file_*`, `python_run`, …) may be added later. Fail-
closed like COMMAND (denial or guard error ⇒ the tool call fails hard with a
caller-visible error message, the model can react), no round cap
(fires exactly once per call), the re-entrancy marker applies (guard-own exec
calls are not guarded themselves). Headless calls without a process are never
the subject of the point.

**No round cap at the COMMAND/TOOL point:** both fire exactly once per call,
a continueWith spiral cannot arise there; the backstop is
the script timeout.

## 3. Configuration

Two sources, **additive** (both apply simultaneously; guards are checked
one after the other — at the yield point the first hit wins, at the
COMMAND point the first denial denies):

### 3.1 Recipe block `guard:` (spawn default)

```yaml
guard:
  - script: _vance/guards/dev-done.js   # document cascade path OR inline scriptBody
    params:                             # optional inputs → vance.params.*
      threshold: 3
    trigger: stop                       # start | command | stop | terminate | both (default: stop)
    maxRounds: 2                        # cap against the guardRounds of the process (stop/terminate only)
    allowTools: false                   # false (default): supervisor surface; true: full process tools
```

```yaml
guard:
  - handler: fence-check            # Java handler by name — shared evaluation machinery
    trigger: stop                   # optional; without trigger the handler runs at ALL points
    maxRounds: 2
  - script: _vance/guards/dev-done.js   # scripts and handlers mix freely in ONE list (order = evaluation)
```

| Field | Type | Required | Meaning |
|---|---|---|---|
| `script` | `String` | one of three | Guard script path (document cascade). |
| `scriptBody` | `String` | one of three | Inline guard script. Exactly **one** of `script`/`scriptBody`/`handler`. |
| `handler` | `String` | one of three | Name of a Java `GuardHandler` (§3.3). |
| `params` | `Map` | no | Inputs that the script sees as `vance.params.*`. |
| `trigger` | `String` | no (`stop`; handler: `all`) | The point: `start \| command \| tool \| stop \| terminate \| both` (`both` = stop+terminate, legacy shorthand). Scripts: one guard per point — several points = several entries. Handlers additionally `all` (default): runs at all points, unneeded hooks are no-ops. |
| `maxRounds` | `int` | no | Hard cap against the `guardRounds` counter of the process. **Evaluated only at the STOP/TERMINATE point** — START runs once per turn, COMMAND once per command; there the backstop is the script timeout (30s). |
| `allowTools` | `bool` | no (`false`) | Tool surface of the script (see §4.4). |

**Guard script library and validation.** Reusable guard scripts live under `_vance/guards/<name>.js` (document cascade, quoted by the recipe block); the settings area "Guards" (kind `vance-guard`) inventories, creates and edits them in raw text. **No top-level `return` in guard scripts** — GraalJS rejects it as a statement (SyntaxError), and at the fail-open points the error would be swallowed silently: the guard then never runs. Early exits as if/else. The `GuardDocKindHandler` validates stored scripts with the parse-only GraalJS check (`JsValidationService`, with the executor options `js.top-level-await` + experimental gate) — a finding is exactly what the engine would not evaluate. (The bundled `llm-judge.js` shipped with a top-level `return` and thereby never ran — fixed.)

### 3.2 Runtime guard (at runtime via command)

An **additional** guard next to the recipe guards, installable via the generic
[`guard` verb family](engine-commands.md) — engine-agnostic,
persisted per process. The runtime guard is a **STOP guard** (runs with
`trigger=stop` and the default `maxRounds`):

| Command | Effect |
|---|---|
| `//guard script <path>` | Set runtime guard = script path |
| `//guard inline <script>` | Set runtime guard = inline body (mutually exclusive with `script`) |
| `//guard get` | Show runtime guard + recipe guards |
| `//guard clear` | Discard the runtime guard |
| `//guard status [session] [set/del/clear …]` | Inspect/edit guard scratch |

The typical way to activate is a skill that fires `//guard script …` in its
`activate:` sequence and `//guard clear` in `deactivate:` — see
[skills](skills.md) §2a.

### 3.3 Guard handlers (Java defaults)

An entry with `handler: <name>` references a `GuardHandler` bean instead of
a script — the same evaluation machinery, only the "body" is a
typed, testable Java method instead of GraalJS. The handler implements the
hooks it needs — `onStart` / `onCommand` / `onStop` / `onTerminate`,
default no-ops — and receives a `GuardContext`: the Java counterpart to
`vance.guard.*` with the same actions (cap-aware `continueWith`, `deny`,
`activateSkill`, `setTurnPrompt`) and the same scratch stores (script and
handler flags share the board).

- **All points, one handler.** Without `trigger` the handler runs at every
  point; hooks not overridden are free no-ops. `trigger:` restricts,
  `trigger: all` is the explicit form of the default.
- **Names validated lazily.** Recipes travel (kits), the handler set varies
  per distribution (addons deliver handlers as beans) — an unknown name
  does not brick a recipe on load, but counts at guard run like a
  missing script: fail-open at START/STOP, fail-closed at COMMAND.
- **Duplicate names boot-fail** (`GuardHandlerRegistry`).
- **Shipped defaults:** `fence-check` (deterministic, LLM-free
  validation of the output: fences never closed, empty fence bodies →
  repair via `continueWith`; unknown `vance-*` kinds are allowed —
  placeholder contract of the block editor), `exec-check` (output mentions
  build/exec commands without a reported result → run them and report the
  result; `commands`/`results` regexes overridable via `params`) and
  `exec-danger` (TOOL point: deterministic danger scan of the `exec_run`
  command — defaults only clearly catastrophic things like `rm -rf /`, fork bombs,
  raw device writes, `curl … | sh`, `shutdown`; everything debatable (`rm -rf`
  on scratch, `--force` pushes) stays a project matter, `patterns` regexes via
  `params` replace the defaults completely).

Handlers are the place for **shipped defaults**; user-typed,
project-specific guards stay JS scripts.

## 4. Mechanics

### 4.1 Guard run (all points)
A script entry runs synchronously via the shared [`ScriptExecutor`](script-document-api.md)
(GraalJS, **no** process spawn, **no** lane lock):

- **Form:** a `handler:` entry dispatches to the `GuardHandler` method of the
  point (`GuardContext` instead of `vance.guard.*` bindings, same host, same
  scratch stores); script entries run via the `ScriptExecutor` as follows.

- Load the body: `script` → document cascade (`DocumentService.lookupCascade`),
  otherwise inline `scriptBody`.
- Bindings: `params` as `vance.params.*`; the guard surface as
  `vance.guard.*` (see §5).
- Wall-clock timeout (30s) + statement limit; a long guard blocks
  the lane — for real long verification `vance.process.spawn(...)` (async).
- **Shared runtime environment:** the scratch stores are keyed per **process**
  or per **session**, not per point. A START guard sets
  `skillsActivated=true`, a STOP guard reads it.

### 4.2 Actions — per point

- **`vance.guard.continueWith(prompt)`** (STOP/TERMINATE): cap-aware — becomes
  a no-op after `maxRounds` (returns `false`). `guardRounds` is atomically
  incremented, the prompt appended as a pending message (prefix
  `[completion-guard]`, sender `_guard`), a turn scheduled. "Fired" is
  derived from that. Outside the yield point the action throws (script bug).
- **`vance.guard.activateSkill(name, args?)`** (any point): sticky,
  auto-trigger-like (`SkillSteerProcessor.activate`, `oneShot=false`,
  `runAction=false`) — no action turn of its own; at the START point before the
  prompt build the skill takes effect in the same turn. Runs with the
  re-entrancy marker set (§6), the activate sequence bypasses the COMMAND gate.
- **`vance.guard.setTurnPrompt(text)`** (START): **replaces** the system prompt
  of this turn completely — not additively: recipe prompt, skill blocks and
  date context are gone for the turn; what the guard wants (also skills that
  it activated itself) it has to fold into the text. **One text per turn**
  (the last call wins), cleared at the next real user turn — if no
  START guard sets it, the prompt is **not manipulated** (default). A
  `_guard` follow-up turn (continueWith round) inherits the replacement: the same
  unit of work. Implemented via a `TurnContextHandler`
  (`GuardTurnContextHandler`): ephemeral request augmentation before **every**
  LLM request — the replacement never lands in history, replay or
  compaction. Engine coverage for free, because every START engine sends its
  requests through the `TurnContextHandlerRegistry` anyway. The
  handler runs **last** (`@Order(LOWEST_PRECEDENCE)`): "replaces
  completely" is the last word — system messages of request-augmenting
  handlers that ran before (research pressure nudge) are replaced along with it.
  A handler that had to survive a replacement would need a higher
  precedence and a documented reason; there is none.
- **`vance.guard.deny(reason)`** (COMMAND): hard-denies the command;
  the result is `EngineCommandResult{outcome=ERROR, deniedByGuard=true}` with
  the reason in the message. Outside the COMMAND point the action throws.
- **Client direction:** `vance.process.notify(...)` / `progress(...)` — as before.

### 4.3 COMMAND: fail-closed, hard — and sequence abort

If a COMMAND guard is defined and **fails** (script error, timeout,
script not found) **or denies** (`deny`): the command call
fails hard. For the caller veto/failed is the same hard error
(`deniedByGuard`), and the **sequence loop stops**: `SkillCommandRunner`
aborts the remaining commands of a skill `activate:`/`deactivate:` sequence
(the existing best-effort rule for regular handler errors stays —
especially for `deactivate:` cleanup sequences; a guard denial is a
deliberate veto, not a transient error).

Thus "the guard never blocks" holds **only for STOP/START** (there
fail-open: script error ⇒ skip, allow the yield/turn normally, WARN +
metric; an injection that has already happened stays valid). At the COMMAND/TOOL
point blocking *is* the job — the fail strategy is a **per-point
rule**. (The original round cap statement of the COMMAND point stands with the
TOOL extension in §2.3.)

### 4.4 Tool surface (all points, unchanged)

A guard is a **supervisor, not a worker**:

- `allowTools: false` (default) — **supervisor surface**: `vance.llm`,
  `vance.documents`, `vance.process` (notify/progress/spawn) are there;
  `vance.tools` is restricted to `{process_spawn}`.
- `allowTools: true` — the **full tool surface of the process**
  (`ThinkEngineService.newContext(process).tools()`), incl. exec/file.

## 5. `vance.guard.*` — the script surface

Present only in guard runs (otherwise `null`). Complete reference in
[script-document-api.md](script-document-api.md) §7a.

**Context (read-only):** `guard.task` (first user message; at the START point: the
user input of **this** turn), `guard.output` (final output; `''` at the
START/COMMAND point), `guard.round` / `guard.maxRounds` (only at the yield point),
`guard.naturalStop`, **`guard.point`**
(`'start' | 'command' | 'tool' | 'stop' | 'terminate'`), **`guard.command`** (at the
COMMAND point `{name, args}`, otherwise `null`), **`guard.tool`** (at the TOOL point
`{name, args}` — for `exec_run` the command lies in `args.command`;
otherwise `null`).

**Actions:** `guard.continueWith(prompt)` → `boolean` (STOP/TERMINATE);
`guard.deny(reason)` (COMMAND/TOOL); `guard.activateSkill(name, args?)` → `boolean`
(any point); `guard.setTurnPrompt(text)` (START — replaces the system prompt
of the turn completely, one text per turn, default: no manipulation).
Unavailable actions throw `ScriptHostException`.

**Scratch — "already asked":** `guard.loopValues` (per process/loop; reset at the
real user turn) and `guard.sessionValues` (per session;
survives the reset), one store each with `get()` / `get(key)` / `set(key,value)` /
`has(key)` / `remove(key)`. **Transient, in-memory, not persistent** —
shared across all points of the process.

## 6. Re-entrancy: the guard does not guard itself

For the duration of every guard script run the service sets a
**re-entrancy marker** (InheritableThreadLocal — inheritable because GraalJS evaluates on
a watchdog child thread; host actions run there). The
COMMAND gate skips everything with an active marker:

- **LightLlm calls of the script** — never the subject of the gate (no commands),
  and thus never self-guarding either.
- **Commands that the script fires** — currently: the activate sequence of a
  skill activation from `vance.guard.activateSkill`. Otherwise guard scripts
  fire no engine commands (the script API has no command dispatch); should
  that arise, the marker applies automatically.
- **Spawned child processes** are *not* covered — a child is a new
  process with its own recipe; its guards run normally (intended).

## 7. Loop safety and `guardRounds` reset (STOP/TERMINATE, unchanged)

- **`guardRounds` cap** (int on `ThinkProcessDocument`, atomically `$inc`
  **before** the injection, persistent) against `maxRounds`.
- **Trigger match:** a `stop` guard does not fire on an explicit
  terminate and vice versa; START/COMMAND guards are not even consulted
  at yield points.
- **`resetIfUserTurn`** runs at the **turn start** and resets `guardRounds` to 0
  **and** clears the loop scratch as soon as the drained inbox carries real
  user input (`fromUser ≠ _guard`). After that the START guards run.
  Thus every new user request starts with a full budget and a clean slate;
  the guard's own injection deliberately does not refill the budget.

## 8. Data model (generic on `ThinkProcessDocument`)

- `guardRounds` (int) — cap counter, atomic `$inc`, reset via
  `resetGuardRounds`. Persistent.
- `guardScriptOverride` / `guardScriptBodyOverride` (nullable String) — the
  runtime guard (STOP point).
- Loop/session scratch — **not** on the document: in memory in the
  `ShootyGuardService` (bounded LRU, non-persistent).

## 9. Visibility & metrics

Firings and denials are logged and counted via `vance.guard.evaluations{outcome}`
(`fired` / `denied` / `passed` / `script_error` / `handler_error` — a command gate that
denies fail-closed on a script or handler error counts `script_error`/`handler_error`). `passed`
means: **at least one guard ran and none failed** — a
script error counts `script_error`, never additionally `passed` (fail-open means
"the engine continues", not "the guard agreed"). A
COMMAND denial is seen by the caller as a regular command error response with the
denial message (`outcome=ERROR`), including the `//` client. Guard scripts can
additionally send `vance.process.notify(...)` / `progress(...)`.

## 10. Anchors (actual code)

- Service: `vance-brain/.../guard/ShootyGuardService.java` (`evaluate` /
  `runStartGuards` / `gateCommand` / `guardsOnTurnStart` = reset + start /
  `resetIfUserTurn` / re-entrancy marker `inGuardRun`).
- Script surface: `vance-brain/.../script/VanceScriptApi.java`
  (`ScriptGuardApi` with `point`/`command` + `ScriptGuardScratchApi`), callback
  `GuardScriptHost` (`continueWith` / `deny` / `activateSkill` / `setTurnPrompt`).
- Turn prompt replacement: `vance-brain/.../guard/GuardTurnContextHandler.java`
  (`TurnContextHandler`, hooked into the `TurnContextHandlerRegistry` —
  engine coverage without further wiring).
- Yield points: `vance-brain/.../frankie/FrankieEngine.java` (both stop paths);
  `vance-brain/.../thinkengine/action/StructuredActionEngine.java`
  (`runCompletionGuard` + `guardsOnTurnStart`).
- Turn start (START): `ShootyGuardService.guardsOnTurnStart` (reset + start,
  in one place) — called from `StructuredActionEngine.guardsOnTurnStart`
  (Arthur/Eddie), `Ford.runTurnFor` (turn head) and
  `FrankieEngine.runTurn` (after `drainPending`).
- COMMAND gate: `vance-brain/.../command/EngineCommandDispatcher.java`
  (`gate`, exempt: verb `guard` + re-entrancy);
  `EngineCommandResult.deniedByGuard`; sequence abort in
  `vance-brain/.../skill/SkillCommandRunner.java`.
- Recipe block: `guard:` list → `ResolvedRecipe.guards` (sealed:
  `ScriptGuard` | `HandlerGuard` + `GuardPoint`).
- Handler SPI: `vance-brain/.../guard/handler/` — `GuardHandler` (hooks +
  `name()`), `GuardContext` (Java counterpart to `vance.guard.*`),
  `GuardHandlerRegistry` (boot fail on duplicate names), `GuardToolCall`;
  defaults `FenceCheckHandler` (`fence-check`), `ExecCheckHandler`
  (`exec-check`) and `ExecDangerHandler` (`exec-danger`, TOOL point).
- TOOL gate: `vance-brain/.../tools/ToolGuardGate.java` (scope rule + process
  lookup, fail-closed also in the glue path) called from
  `vance-brain/.../tools/ToolDispatcher.java` (`invoke`, before permission enforce);
  guard logic `ShootyGuardService.gateTool`.
- Runtime command: `vance-brain/.../command/GuardCommandHandler.java`.
- Bundled reusable guard: `vance-defaults/_vance/guards/llm-judge.js`.
- Author manual: `vance-defaults/_vance/manuals/completion-guards.md`
  (`manual_read('completion-guards')`).
- Design history: planning/archive/shooty.md +
  [planning/archive/completion-guard.md](../planning/archive/completion-guard.md).
