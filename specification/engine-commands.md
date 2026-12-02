# Vancetope — Engine Commands

> An **engine command** is a generic, named function call to a **running** think process — the runtime-mutable control layer above the spawn-static recipe. Where a recipe seeds the initial state at spawn and stays unchanged afterwards, the command channel allows setting, reconfiguring and cleaning up a behavior *in operation* — without respawn. The channel transports `name` + `args`; *which* verbs exist and *what* an engine does with them grows as needed — it does not hard-wire a fixed vocabulary.
>
> **Distinction:** a command is **control plane** — deterministic, no LLM turn, no token. That sets it sharply apart from an `action:`/user prompt (which triggers a model turn) and from tools (which the model itself calls).
>
> See also: [skills](skills.md) (skills fire command sequences on activate/deactivate) | [shooty](shooty.md) (first generic verb family `guard`) | [think-engines](think-engines.md) | [websocket-protocol](websocket-protocol.md)

---

## 1. Terms and distinctions

Much of this previously existed as scattered individual fields, each with its own handler (`mode` + `PROCESS_MODE_CHANGED`, `promptOverride`, `activeSkills` + `SkillSteerProcessor`, `ExternalCommand` + `PROCESS_STEER`). This layer **unifies** that: one envelope, one funnel, one dispatch.

| Term | What it is |
|---|---|
| **Engine command** | A named function call `name + args` to a running process. |
| **Verb** | The `name` of a command, namespaced (`guard`, `trillian`, in future `mode.set`). |
| **Handler** | Engine/subsystem-side receiver of a verb (SPI bean). |
| **Dispatcher** | Registry `verb → handler`, executes a command on the lane. |

Boundary to neighboring concepts:

- **Recipe** — immutable for the process lifetime. Seeds the initial state, does not mutate afterwards. A command is the runtime-mutable overlay above it.
- **Tool** — called by the model, in the LLM turn. A command is control plane, from the user/skill/system, **outside** the turn.
- **`action:` / user prompt** — triggers a model turn. A command never.
- **`PROCESS_PROGRESS/STATUS`** — ephemeral activity status ("searching web…"), fades. A command is an *input*, not a status output.

---

## 2. Envelope

The core is a generic function call, deliberately without a fixed vocabulary:

```
EngineCommand { name: "namespace.verb", args: Map<String,Object> }
```

- **Namespaced verbs** prevent collisions between subsystems, analogous to tool naming. Generic verbs are flat (`guard`, `echo`, `ping`), engine-scoped verbs carry the engine name — either as the whole verb (`trillian`) or as a prefix (`<engine>.<verb>`) if an engine needs several independent verbs.
- **Result optional:** a command *may* deliver a result on the same channel (`EngineCommandResult` → `ProcessCommandResponse` with `outcome` + `message` + optional `value`). Needed e.g. for query verbs (`guard get`) and so that a skill sequence knows whether a step failed.

**Arg grammar (v1).** The `//` surface sends the raw rest of the line as **one** `text` argument — `EngineCommand.parse("guard status set phase review")` yields verb `guard`, `args={text: "status set phase review"}`. Handlers with subcommands (`guard`, `scratchpad`) parse the subcommand themselves from `text`. Structured `k=v` arguments are a later extension — until then multi-valued configuration is built via **several setter commands** (see `llm` below in §9: `//llm temperature 0.2` + `//llm topP 0.9` instead of one command with two arguments).

---

## 3. Client surface: `//` vs `/`

Two slash levels, cleanly separated:

- **`//verb args`** = pass-through to the engine (raw function call via the command channel).
- **`/verb`** = client/REPL command, handled locally by the client dispatcher (Foot: `/share`, `/aa`, `/skill`, …), never reaches the engine as a command.

Mnemonic: single slash = curated client commands, double slash = generic to the engine. In vance-foot the `ChatInputService` branches off the `//` input, builds the `ProcessCommandRequest` and renders the `ProcessCommandResponse`. The web UI follows suit with the same surface.

---

## 4. One funnel, many sources

All sources produce the same `EngineCommand` → **one** dispatch:

1. **User** via `//command` (built).
2. **Skill** activate/deactivate sequences (built — see [skills](skills.md) §2a).
3. *(planned)* **The LLM itself** (self-modification, "I am going into planning mode").
4. *(planned)* **Scheduler / hook**.

---

## 5. Dispatch contract

- **Registry `verb → handler`.** Every handler is a bean (`EngineCommandHandler` SPI) with `verb()` + `handle(process, command)`.
- **Unknown verb = defined no-op + WARN**, never a crash. A command to an engine/system that does not know the verb is without consequence and logged.
- **Lane semantics.** A command mutates a running process → runs **on the lane** (serialized via the `laneScheduler`), never parallel to a turn. The dispatcher gets a **freshly loaded** process, so that it works on current state.
- **Lane opt-out for foreign-addressed verbs.** What is meant is the lane of the **mutated** process. A verb that does not touch the addressed process at all — a pure query, or the target is *another* process (which then serializes on **its** lane) — reports `EngineCommandHandler.runsOnLane() = false` and runs directly in the WS handler. Without this, a diagnostic verb would be blocked exactly when the addressed turn hangs, and a stop would wait behind the turn it is supposed to abort. The dispatcher query is deliberately phrased negatively (`bypassesLane(verb)`): only an **explicit** opt-out of a known handler skips the serialization — an unknown verb, a missing handler or a test double with a zero value land on the lane.
- **Batch atomicity.** A skill activate sequence is **one lane unit**, applied before the next turn — not scattered over turns.

**Transport (actual state).** No `SteerMessage` variant and no reuse of `ExternalCommand` (engines render that into the prompt — wrong control-plane semantics). Instead a **direct lane dispatch in the WS handler**:

```
Client  --PROCESS_COMMAND(ProcessCommandRequest{processId, command, text})-->  ProcessCommandHandler
        --laneScheduler.submit-->  EngineCommandDispatcher.dispatch(freshProcess, EngineCommand)
        --EngineCommandResult-->  ProcessCommandResponse{outcome, message, value}  --> Client
```

Interactive `//` commands need no crash survival; the lane serialization (the actual requirement) is met, a durable pending-queue path is deferred until a durable command source (scheduler) needs it.

**Convention: idempotent setters, no imperatives** (`mode.set(x)` instead of `enterMode()`). Only this makes double execution and cleanup well-defined — a prerequisite for a skill `deactivate:` to run robustly even after *partial* activation.

---

## 6. Permanent engine-agnostic verbs

Two diagnostic verbs are always there (no engine opt-in), as a reference implementation of the contract:

| Verb | Effect | Handler |
|---|---|---|
| `echo <text>` | answers with the same `text` as `message` | `SystemEchoCommandHandler` |
| `ping` | answers `pong` | `PingCommandHandler` |

`//ping` → `pong`, `//echo hello` → `hello` — useful to check the command round trip from a client.

---

## 7. Metrics

`vance.engine.commands{verb, outcome}` — a counter per dispatch. The `verb` tag is set **only for known verbs** (cardinality: unknown verbs from typos must not blow up the metric), `outcome` carries a fixed vocabulary (`ack`/`error`/`no_handler`).

---

## 8. Status field (planned)

A generalization of `ProcessMode` + `PROCESS_MODE_CHANGED` into a free, **sticky** status field (engine → client), deliberately separate from the ephemeral `PROCESS_PROGRESS/STATUS`:

| | `PROCESS_PROGRESS/STATUS` | Status badge (planned) |
|--|--|--|
| Meaning | "current activity" | "which mode am I in" |
| Lifecycle | event, fades | sticky, until the engine changes it |
| Persistence | none | on the process doc |

Planned as a short, persisted `statusLabel` field (plain text, single line, hard cap ~48 characters), set via the first "real" verbs `status.set(...)` / `status.clear()`, pushed via the live envelope. **Not yet** implemented. Design history: [planning/archive/engine-commands.md](../planning/archive/engine-commands.md) §3.

---

## 9. Verb vocabulary (ongoing)

The channel hard-wires **no** fixed vocabulary; concrete verbs grow as needed:

| Verb family | Scope | State | Reference |
|---|---|---|---|
| `echo`, `ping` | generic | ✅ built | §6 |
| `guard` (`script`/`inline`/`get`/`clear`/`status`) | generic | ✅ built | [shooty](shooty.md) §3 |
| `llm` (`<param> <value>`/`<param> clear`/`get`) | generic | ✅ built | below |
| `thinking` (`<level>`/`get`/`clear`) | generic (`runsOnLane=false`) | ✅ built | below |
| `model` (`<spec>`/`get`/`clear`) | generic (`runsOnLane=false`) | ✅ built | below |
| `scratchpad` (`list`/`get <key>`/`delete <key>`/`block`) | generic | ✅ built | below |
| `trillian` (`info`/`queue`/`task`/`stop`/`continue`/`clear`) | engine-scoped (Trillian control) | ✅ built | [trillian-engine](trillian-engine.md) §6a |
| `zaphod` (`info`/`info <head>`) | engine-scoped (Zaphod diagnosis, read-only, `runsOnLane=false`) | ✅ built | [zaphod-engine](zaphod-engine.md) §15.5 |
| `wowbagger` (`info`/`state`) | engine-scoped (Wowbagger run diagnosis, read-only, `runsOnLane=false`) | ✅ built | [wowbagger-engine](wowbagger-engine.md) §7 |
| `status.set`/`status.clear` | generic | planned | §8 |
| `mode.set`, planning mode | generic | planned | — |

**`llm` / `thinking` / `model` — runtime overlay over the recipe `engineParams`.** All three verbs write the same overlay: the field `engineParamOverrides` (map) on the `ThinkProcessDocument`. `EngineChatFactory.effectiveParams(process)` merges this overlay **in front of** the spawn-static `engineParams` and is read fresh per turn by `applySamplingParams` / `readThinkingLevel` — precedence: **override > recipe default > option default**. No respawn needed; the change takes effect from the next model call. Sub-callers with `lockSampling` (judges, validators) are unaffected — they skip `applySamplingParams`.

- **`llm`** overrides the sampling knobs. Whitelist (case-insensitive, canonical camelCase stored): `temperature`, `topP`, `topK`, `maxTokens`, `seed`, `frequencyPenalty`, `presencePenalty`. `//llm temperature 0.2` sets (typed: double/int/long, non-number → error), `//llm topK clear` discards a key, `//llm get` (or empty) lists the active overrides. The whitelist is deliberate: **no** `model` (the path there is `//model` with validation) and **no** `disableCache`. `stopSequences` (list) is missing in v1, because the v1 arg grammar takes the rest as one text.
- **`thinking`** is the ergonomic alias for the key `thinking` with `ThinkingLevel` validation: `//thinking <level>` (`off`/`minimal`/`low`/`medium`/`high`), `//thinking get`, `//thinking clear`. Provider-side capability gating remains the safety net: a model without thinking capability silently downgrades to `off`.
- **`model`** switches the model of the addressed process (model picker, [llm-resource-management](llm-resource-management.md) "Model picker"): `//model <spec>` takes `providerInstance:modelName` or an alias, `ChatModelService.validate` checks the **resolved** model (chat model in the catalog, provider instance configured in the project, `chat.allowed-models`) and the resolved spec is stored — a later alias change does not silently shift the choice. `//model get` (or empty) and `//model clear` as with `thinking`. Every answer carries as `value` a `ChatModelStateDto` (effective model, recipe model, effective level, recipe level `recipeThinking`, override flags, whether the model can reason). If a stored override points to a model that can no longer be resolved (provider instance removed), `//model get` does not fail: `model` then carries the raw spec and `modelError` the reason, so that the picker can still lift the override. Picker rule for the level: for a model without reasoning **no** `//thinking` goes out (the level stays put), and whoever resets the level to the recipe level sends `//thinking clear` instead of a fixed value. `ChatBehaviorBuilder.readModelSpec` reads via `effectiveParams`, i.e. override before recipe; **as long as the override is set, the `fallbackModels` of the recipe lapse** — whoever explicitly chooses a model should see its failure, not silently switch to another. Reach: only this process, spawned workers keep their recipe model; an engine that runs a second model via an explicit spec (`forSpec`) is unaffected.

`thinking` and `model` run **without a lane** (`runsOnLane=false`): the picker asks and sets while a turn is running, and must not wait for it. This is safe because the only write access is an atomic single-field update on `engineParamOverrides` (there is no full-document save on `ThinkProcessDocument` that could overwrite it) and the engine reads the model fresh when building the chat of the next turn.

All three engine-agnostic — they take effect with every engine that builds its turn chat via `EngineChatFactory.forProcess` (Arthur, Eddie, Frankie, Ford, Marvin, Zaphod, Trillian, Jeltz, Agrajag, Slartibartfast phases).

**`scratchpad` — insight into the notes of the running process.** The `scratchpad_*` tools write and read only *for the engine*; this verb gives the human the same view:

- `//scratchpad list` (or empty) — all slots with their size, uncapped (unlike the prompt block).
- `//scratchpad get <key>` — full content of a slot. An unknown key is `OK` with `(not set)`, no error.
- `//scratchpad delete <key>` (`del`/`rm`) — drop a slot (tombstone via `ScratchpadService.delete`).
- `//scratchpad block` — the rendered prompt block **verbatim**, i.e. exactly what the model sees per turn, including caps and size hints. The diagnostic path for [prompt-caching](prompt-caching.md) §5c.

**No `set`.** The scratchpad is the engine's private notepad, and the channel to tell it something is the chat. `delete` is the justified exception: since the prompt block puts every slot into *every* turn, a stale note is lasting context pollution that the user can otherwise get rid of only by ending the process.

**Scope boundary:** the verb hits the addressed process. Notes of a closed process or a worker process are not reachable here — the same boundary as the prompt block (see `planning/archive/scratchpad-review.md` §7).

---

## 10. Anchors (actual code)

- Envelope + dispatch: `vance-brain/.../command/{EngineCommand, EngineCommandDispatcher, EngineCommandHandler, EngineCommandResult}`.
- Permanent verbs: `vance-brain/.../command/{SystemEchoCommandHandler, PingCommandHandler}`.
- Generic runtime param overrides: `vance-brain/.../command/{LlmCommandHandler, ThinkingCommandHandler, ModelCommandHandler}` + `vance-brain/.../ai/ChatModelService` (selection, validation, state) + overlay field `ThinkProcessDocument.engineParamOverrides` + atomic setter `ThinkProcessService.setEngineParamOverride` + merge/precedence in `EngineChatFactory.effectiveParams` (consumed by `applySamplingParams` + `readThinkingLevel`).
- Scratchpad insight: `vance-brain/.../command/ScratchpadCommandHandler` (reads `ScratchpadService`, renders for `block` the same `ScratchpadPromptBlock` as the prompt path).
- Transport: `vance-api/.../command/{ProcessCommandRequest, ProcessCommandResponse, EngineCommandOutcome}`, `MessageType.PROCESS_COMMAND`, `vance-brain/.../ws/handlers/ProcessCommandHandler`.
- Client surface: vance-foot `ChatInputService` (`//verb` branch + render).
- Design history & deferred decisions: [planning/archive/engine-commands.md](../planning/archive/engine-commands.md).
