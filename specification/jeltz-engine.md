# Vancetope — Jeltz Think Engine

> **Jeltz** is the structured single-shot engine of the Vancetope engine set — the Vogon Constructor captain who does nothing without a form. It takes a question and a JSON schema, calls an LLM, checks the answer against the schema and delivers the checked JSON as the result. On schema violations it retries up to a configurable upper limit and otherwise returns a structured error.
>
> See also: [ford-engine](ford-engine.md) (single-LLM model), [marvin-engine](marvin-engine.md) (today uses a prompt-based variant of the pattern), [think-engines](think-engines.md) (registry, lifecycle), [recipes](recipes.md)

---

## 1. Purpose

Jeltz answers a **single** question with a **schema-validated** JSON object. One spawn = one question = one result, then terminal `done`. It thereby covers a use case that neither Ford nor Marvin serves cleanly today:

- **The caller needs machine-readable structure**: a tool or an orchestrator engine wants to extract a list, a record, a decision object from an LLM answer — without free-text parsing.
- **The caller supplies the schema at runtime**: the target format is not recipe-fixed, but determined by the concrete calling context (e.g. "create 5 chapters" → schema with `chapters[]`, "extract user action" → schema with `userId/action/timestamp`).

Marvin's `marvin-worker` solves a related case (structured worker answer within a task tree), but with a **fixed** schema in the system prompt and without native provider response-format use. Jeltz is the generalization: dynamic schema + native structured-output path + hard validator loop.

---

## 2. What Jeltz deliberately cannot do

- **No chat conversation.** No multi-turn dialog with the user. The result comes back, the process is `done`. For dialog there are Ford/Arthur.
- **No orchestration.** Jeltz starts no sub-processes, builds no task tree.
- **No free tool loop.** The default is "no tool", because the goal is structured synthesis, not research. Recipes can enable tools (e.g. `web_search` for "summarize top-N search results as JSON"), but that is the exception, not the default.
- **No user interaction.** No inbox item, no `awaiting_user_input`. Jeltz is auto-terminal — either a schema-conformant result or a schema error.

---

## 3. Caller contract

### 3.1. Spawn params

The caller spawns Jeltz via `process_spawn` / `process_create_delegate` with recipe `jeltz`. The operative inputs come as **process params**:

| Param | Type | Required | Description |
|-------|-----|---------|-------------|
| `prompt` | String | yes | The user-facing question / instruction. Is attached as the only `UserChatInput` to the LLM call. |
| `schema` | Object | yes | JSON schema (draft 2020-12 subset, see §6) of the expected answer structure. The top level must be an object schema. |
| `maxAttempts` | Integer | no (default 3) | Maximum number of LLM calls including correction retries. |
| `model` | String | no | Model alias override (e.g. `default:fast`). Otherwise recipe default. |

The initial steer is **empty** — Jeltz takes everything from `context.params()`. An initial `UserChatInput` is synthesized by the engine code (from `prompt`), so that the LLM conversation looks natural (system + user + assistant).

### 3.2. Result format

Jeltz writes the final result as a **single `ChatMessage.assistant`** with a structured body. The body is always a JSON object with the following wrapper:

```json
{
  "success": true,
  "attempts": 2,
  "data": { /* schema-conformant payload, determined by the caller schema */ }
}
```

In the error case:

```json
{
  "success": false,
  "attempts": 3,
  "error": "schema_violation" | "llm_error" | "max_attempts_exceeded",
  "message": "Required field 'timestamp' missing in details object",
  "lastInvalid": { /* last LLM answer violating the schema */ }
}
```

`success` and `attempts` are mandatory fields in the wrapper. `data` only on success, `error`/`message`/`lastInvalid` only on failure. The wrapper stands **outside** the caller schema — the caller schema describes only the content of `data`.

### 3.3. How the caller collects the result

Since Jeltz is `asyncSteer = false`, the caller (another engine via `process_create_delegate`) can read the result wrapper directly from the steer reply — the tool result contains the `newMessages` of the sub-process. For purely client-side calls (e.g. later a `jeltz_query` tool that spawns a sub-process) the tool handler reads the last chat message of the process after the status transition `done`.

---

## 4. What Jeltz can do

A lane turn does exactly this:

1. `context.drainPending()` — discards everything except the first synthetic `UserChatInput` (all further inputs after spawn are programming errors → warning + discarded).
2. Read `prompt` + `schema` from `context.params()`. Fail fast if missing.
3. Compile the schema: `JsonSchemaLight.compile(schema)` (validator) and `Lc4jSchema.toObjectSchema(schema)` (langchain4j tree).
4. Render the system prompt from the recipe (Pebble template, with `{{ schema_json }}` available as a variable for inline examples if desired).
5. Validator loop, at most `maxAttempts` passes:
   1. LLM call with `ResponseFormat = JsonSchema(<langchain4j-tree>)` if the provider supports it; otherwise fallback to prompt forcing (schema in the system prompt + plain-text mode).
   2. Parse the answer as JSON.
   3. Validate against `JsonSchemaLight`.
   4. On success → result wrapper with `success: true, attempts: N, data: <parsed>` → chat append → `closeProcess(DONE)` → return.
   5. On error → attach a correction message as `system` to the conversation (with concrete validator errors), continue.
6. If the loop runs through without success → result wrapper with `success: false, error: "max_attempts_exceeded"` → chat append → `closeProcess(DONE)`.

Streaming: during the LLM calls, token chunks are sent out via `context.events().publish(CHAT_MESSAGE_STREAM_CHUNK, ...)` — primarily for debugging visibility, since the caller is interested only in the final result anyway.

---

## 5. Lifecycle behavior

| Method | Behavior |
|---------|-----------|
| `start(process, ctx)` | Validates `params.prompt` and `params.schema` (mandatory, form). On errors: write a result wrapper with `error: "invalid_params"`, `closeProcess(DONE)`. If OK: runs the validator loop directly and closes at the end with `closeProcess(DONE)`. |
| `resume(process, ctx)` | On an already closed process: no-op. Otherwise: treated like `start` — the loop is idempotent against re-entry, because it needs only the original params. |
| `suspend(process, ctx)` | No cleanup work. Chat history persistent. Status → `SUSPENDED`. |
| `steer(process, ctx, msg)` | An external `SteerMessage` after spawn is a programming error → warning, discarded. Jeltz is not steerable. |
| `stop(process, ctx)` | `closeProcess(STOPPED)`. Write a result wrapper with `error: "stopped"` if no final result exists yet. |

Actual status course: `INIT` → `RUNNING` → `CLOSED` (with `CloseReason.DONE` in the normal case, `STOPPED` on `stop()`). Jeltz **always** reaches the terminal `CLOSED` status — either with a success or error wrapper in the final assistant message. Unlike Ford/Arthur, which never close.

`asyncSteer = false` — the caller waits synchronously, gets the result back as `newMessages`.

---

## 6. Schema format

**Wire format:** JSON schema (draft 2020-12 subset). Industry standard, schemas supplied by the caller are directly compatible with external tools (OpenAPI schemas, langchain4j, OpenAI structured outputs, Anthropic tool schemas).

**Supported constructs (coincides with `Lc4jSchema`/`JsonSchemaLight`):**

- Primitives: `string`, `integer`, `number`, `boolean`
- Containers: `object` (with `properties` + `required`), `array` (with `items`)
- Constraints: `description`, `enum` (for string enums), `pattern` (regex), `format` (e.g. `date-time` — validator hint, no hard gate)
- Nesting to any depth

**Deliberately not in v1 scope:**

- `oneOf` / `anyOf` / `allOf` — can come later, needs its own validator logic in `JsonSchemaLight`.
- `$ref` / `$defs` — avoids recursive schemas. The caller has to send flat.
- Numeric constraints (`minimum`, `maximum`, `multipleOf`). If needed: via `description` + prompt.

Schema validation happens at spawn (fail fast) and on every LLM reply. Compile errors in the schema are reported in the result wrapper as `error: "invalid_schema"` with concrete validator output.

### 6.1. Prompt forcing in v1, native ResponseFormat as v2

**v1 (initial):** Jeltz runs in prompt-forcing mode — the schema lands as formatted JSON in the system prompt, together with the instruction "answer exclusively with JSON without markdown fences". The validator loop catches deviations. Advantage: works identically on all providers, no capability branch, the same mechanics as `marvin-worker` today. Disadvantage: a schema violation costs another LLM round trip.

**v2 (planned):** native `ResponseFormat = JsonSchema(...)` support for providers that can do it (OpenAI: `response_format` field; Anthropic: via tool schema). The provider then **guarantees** schema-conformant JSON — the validator loop stays as a safety net. Detection via the `ai-models.yaml` capability list (field `capabilities.structured_output`).

The v1 → v2 transition is additive: providers with `structured_output: true` take the native path, all others stay in prompt-forcing mode. The validator loop remains unchanged in both variants.

---

## 7. Recipe convention

Recipe `jeltz` lives under `vance-brain/src/main/resources/vance-defaults/recipes/jeltz.yaml`:

```yaml
description: |
  Single-shot structured-query engine. Caller provides a prompt
  and a JSON schema; Jeltz returns one schema-validated JSON
  object as result.
engine: jeltz
params:
  model: default:fast
  maxAttempts: 3
  validation: false   # Jeltz brings its own validator, no generic one
promptPrefix: |
  You are Jeltz. You answer one question with one JSON object
  that conforms to the schema below.

  ## Schema

  {{ schema_json | raw }}

  ## Rules

  - Output a single JSON object that matches the schema exactly.
  - No commentary, no markdown fences, no prose around the JSON.
  - All required fields must be present and well-typed.
  - String fields with a `pattern` must match the regex.
  - String fields with `enum` must use one of the listed values.
  - If you cannot answer with valid data, return a JSON object
    that is still schema-conformant (e.g. empty arrays, the most
    appropriate enum value) rather than commentary.
tags:
  - structured
  - engine-default
```

Pebble variables available in the render context: `schema_json` (formatted JSON schema), `prompt`, as well as the standard variables from `recipes.md` §5 (`tier`, `model`, `provider`, `mode`, …).

The override cascade runs as usual (project → `_tenant` tenant → bundled). Tenants can raise `maxAttempts` or store their own `promptPrefix` variants without touching the engine code.

---

## 8. Forms of use

**As a sub-worker from an engine:** Arthur, Marvin, Vogon, Zaphod can spawn Jeltz when a workflow step needs a structured intermediate answer. Example: the Vogon phase "extract requirements" spawns Jeltz with a `requirements[]` schema; the result is mapped into the next phase input.

**As a tool backend:** a later built-in tool `structured_query(prompt, schema)` can internally spawn a Jeltz sub-process and return the result wrapper `data` field. This gives free LLM loops (Ford, Arthur) a clean bridge to structured outputs too, without the engine choice leaking through to the user.

**As a top-level session:** technically possible (Session.create with recipe `jeltz`), practically without added value — the user UX of a single-shot JSON engine is unusable in chat. Not actively supported, but not hard-blocked either.

---

## 9. What this spec does **not** solve

- **Cost bound for long validator loops.** The default `maxAttempts: 3` is a heuristic. Quota consumption per Jeltz call should be included in LLM resource management (see `llm-resource-management.md`).
- **Streaming API for callers.** The caller gets the result as a whole — no partial schema result during the loop. Can be added later if the UI demands it.
- **Several schemas in one call (union style).** If needed: the caller spawns several Jeltz sub-processes in parallel, or formulates a wrapper schema with an `outcome` discriminator.
- **Schema output caching.** An identical schema + identical prompt could be cached (hash-based). Not in v1 scope.

---

## 10. Relation to other specs

- [ford-engine](ford-engine.md) — structurally related (single-LLM engine, no orchestration), but Ford is chat-oriented and free text. Jeltz does not replace Ford.
- [marvin-engine](marvin-engine.md) — the `marvin-worker` recipe is today a prompt-only variant of the Jeltz pattern. In the medium term Marvin's WORKER node could run Jeltz-based (with Marvin's outcome schema as the caller schema).
- [structured-engine-output](structured-engine-output.md) — the `respond` tool is orthogonal: it regulates the *end* of a chat turn. Jeltz has no `respond` (no chat).
- [recipes](recipes.md) — recipe mechanics, Pebble templating, cascade.
- [think-engines](think-engines.md) — engine registry, lifecycle, status model. Jeltz's terminal `done` transition is regular (unlike Ford/Arthur, which never reach `done`).
