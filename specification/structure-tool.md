# Structure Tool

> The **`structure` tool** converts unstructured content into a schema-conformant JSON object. Input is a free text prompt plus a target structure; output is validated JSON. The schema can be passed in directly, loaded from a schema registry by name, or inferred from a textual description. The tool is a **built-in server tool** (no engine, no process) — atomic, synchronous from the caller's point of view, no lifecycle. On a schema violation a validation loop with reason feedback to the LLM runs internally; if there is too little input information the tool returns a `need-more-input` result that the caller (typically a chat engine) passes on to the user in natural language.
>
> See also: [server-tools](server-tools.md) | [structured-engine-output](structured-engine-output.md) | [recipes](recipes.md) | [llm-resource-management §3a](llm-resource-management.md) | [knowledge-graph](knowledge-graph.md)

---

## 1. Role and use cases

Other engines, tools or recipes often need structured data from free LLM conversation:

- **Records from user statements** — "Wile broke the build today" → `{ "actor": "Wile", "action": "broke_build", "ts": "2026-05-06T..." }`
- **Form filling from documents** — PDF extract → typed fields
- **Tool argument preparation** — a worker engine calls a tool whose arguments first have to be distilled from free text
- **Knowledge graph insertion** — free-text insight → typed triples
- **Recipe/settings builder** — verbal description "I need an engine that does X" → recipe YAML

The provider strict-output modes of the LLM APIs alone are not enough: they have subset restrictions (see §4), and in many cases the schema itself first has to be built.

### 1.1 Why a tool and not an engine

Earlier spec iterations modeled `structure` as a one-shot engine ("Jeltz"). Three points speak against that:

1. **Atomic.** Input → output. No user interaction apart from the `_need` edge case — and that is handled more cleanly by the caller: Arthur sees the tool result, asks the user himself (in his language, with his domain context), retries the tool. An engine lifecycle of its own for that would be duplication.
2. **Sub-second to ~10 s runtime.** Clearly tool territory. Restart resilience, activity-log visibility, a process of its own — no real added value.
3. **No persona of its own.** `structure` has no "I" of its own towards the user. It is a pure transformation. Engines have a goal, a plan, a lifecycle; the tool does not.

Consequence: no entry in the think-engine registry, no recipe `structure`, no `ThinkProcessDocument`. Instead an internal service `StructureService` and a built-in tool that calls it.

### 1.2 What the tool is NOT

- **Not a schema validator.** Whoever wants to check JSON against a known schema calls the validator (`networknt/json-schema-validator`) directly — the tool burns LLM tokens and would be overkill for that.
- **Not a data extractor with fuzzy matching.** If mandatory fields are missing in the prompt, the tool signals `need-more-input`. No hallucinating of the plausible.
- **No streaming output.** The JSON is delivered atomically.
- **No multi-record pipeline.** One call → one JSON object. If a caller wants to pull 100 records out of a text, they chunk themselves.

---

## 2. Public interface

### 2.1 Tool definition

`structure` is a **built-in server tool** (Spring bean, code-only, no Mongo persistence — see [server-tools §1](server-tools.md)):

```yaml
name: structure
description: |
  Convert free-form content into a validated JSON object. Provide a
  prompt describing what should be extracted, plus a schema (JSON
  Schema, registry name, or natural-language description). Returns
  the validated JSON, or an error indicating missing information.
params:
  prompt:
    type: string
    required: true
    description: "Free-form input text to be structured."
  schema:
    oneOf:
      - { type: object, description: "JSON Schema 2020-12, inline." }
      - { type: string, description: "Schema name in registry (when schemaMode=named) OR natural-language description (when schemaMode=text)." }
  schemaMode:
    type: string
    enum: ["json", "named", "text"]
    default: "json"
    description: "Disambiguate when 'schema' is a string. Ignored when 'schema' is an object (always 'json')."
  maxLoops:
    type: integer
    default: 3
    minimum: 1
    maximum: 10
returns:
  status:        { type: string, enum: ["ok", "need-more-input", "stale"] }
  data:          { type: object, description: "Validated JSON, present iff status=ok." }
  need:          { type: string, description: "Human-readable description of missing input, present iff status=need-more-input." }
  errors:        { type: array, items: { type: string }, description: "Validator messages from the last failed iteration, present iff status=stale." }
  schemaOrigin:  { type: string, description: "'inline' | 'registry:bundled' | 'registry:tenant:<id>' | 'registry:project:<id>' | 'inferred'. Useful for debugging." }
  iterations:    { type: integer, description: "Number of content-stage iterations consumed." }
```

### 2.2 Service API (internal)

The tool is a thin wrapper around `StructureService`:

```java
public interface StructureService {
    StructureResult runStructured(StructureRequest request, ScopeContext scope);
}

public record StructureRequest(
    String prompt,
    SchemaInput schema,
    int maxLoops
) {}

public sealed interface SchemaInput {
    record InlineJsonSchema(JsonNode schema) implements SchemaInput {}
    record NamedSchema(String name) implements SchemaInput {}
    record TextDescription(String description) implements SchemaInput {}
}

public record StructureResult(
    Status status,
    @Nullable JsonNode data,
    @Nullable String need,
    List<String> errors,
    String schemaOrigin,
    int iterations
) {
    public enum Status { OK, NEED_MORE_INPUT, STALE }
}
```

The service can also be called directly from brain code when no LLM caller is in between (e.g. a REST endpoint that processes a user request in a structured way). Tool and service are the same functionality, just different accesses.

### 2.3 Caller pattern (example: Arthur)

```
[Arthur LLM turn N]
  → tool call: structure(prompt="...", schema="user-action-record", schemaMode="named")

[StructureService]
  → result: { status: "need-more-input", need: "the timestamp of the action is not in the input" }

[Arthur LLM turn N+1]
  → tool result attached, the LLM sees the `need` text
  → respond(message: "I can build the entry — when did that happen?")

[User]
  → "today at 14:30"

[Arthur LLM turn N+2]
  → tool call: structure(prompt="<original> + today at 14:30", schema="user-action-record", schemaMode="named")
  → result: { status: "ok", data: { ... } }
```

**Important:** the `need` path is a pure tool-result form, not a `BLOCKED` status of its own. Arthur (or whatever engine) decides whether to ask the user, retry automatically or give up the call. The tool itself is finished after every call.

---

## 3. Schema modes

Three ways to specify the schema — all end up, before the content stage, in a canonical JSON schema representation (draft 2020-12).

### 3.1 `json` — inline

The caller knows the schema. Fastest path — no LLM interaction in the schema stage.

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "type": "object",
  "title": "user-action-record",
  "description": "A single audit entry of a user-performed action.",
  "properties": {
    "userId":    { "type": "string", "pattern": "^[a-zA-Z0-9_-]{3,16}$" },
    "action":    { "type": "string", "description": "verb-phrase, snake-case, past tense" },
    "timestamp": { "type": "string", "format": "date-time" },
    "status":    { "type": "string", "enum": ["success", "failure"] },
    "tags":      { "type": "array", "items": { "type": "string" }, "uniqueItems": true }
  },
  "required": ["userId", "action", "timestamp", "status"],
  "additionalProperties": false
}
```

**Why JSON Schema and no format of our own:** JSON Schema draft 2020-12 is the only schema language that all three big LLM providers accept as native structured-output input (Anthropic `tools[].input_schema`, OpenAI `response_format.json_schema`, Gemini `responseSchema`). A format of our own would always force a translation layer — and that costs correctness. Callers who prefer to formulate readably use `text` mode (§3.3).

### 3.2 `named` — from the schema registry

The caller knows only a name. The tool loads the schema from the **schema registry** (see §5). Here comes the **manual** — a textual description that is given to the LLM in the content stage as an additional system prompt block (domain knowledge that cannot be expressed in schema constraints).

Lookup cascade along the scope hierarchy: project → tenant → bundled. First hit wins, analogous to recipes.

### 3.3 `text` — infer from free text

The caller delivers a verbal description of the desired output:

> "I need `name` (string), `description` (string) and `priority` (integer 1-5) — all in English."

The tool runs a **schema builder stage**:

1. An LLM call of its own with system prompt "Convert the following description to JSON Schema 2020-12. Output only the schema, no prose."
2. Provider structured output with a **meta-schema** (a schema that describes valid JSON Schema — simplified subset, see §8.1) enforces the form.
3. The result is checked via `JsonSchemaValidator` against the meta-schema.
4. On success: the schema is ready for the content stage. On failure: loop reason to the LLM, max 2 attempts; after that `stale`.

**Caching:** builder output is stored under `Hash(normalized text)` in a short-lived Mongo collection (`structure_schema_cache`, TTL 7 days). Whoever says "name (string), description (string), priority (integer)" twice does not burn LLM tokens twice.

**Schema confidence:** builder output carries a `confidence` field plus optional `clarifyingQuestions`. With `confidence < 0.8` or existing follow-up questions the tool returns `need-more-input` with the question as the `need` text — without going into the content stage.

---

## 4. Pipeline

```
┌────────────────────────────────────────────────────────────────────────┐
│ Schema stage                                                            │
│   - json:    passthrough                                                │
│   - named:   registry lookup → schema + manual                          │
│   - text:    schema builder LLM call → schema                           │
│ On lack of confidence or builder fail → status=need-more-input/stale    │
├────────────────────────────────────────────────────────────────────────┤
│ Content stage (loop, max maxLoops iterations)                           │
│   1. LLM call with provider strict output, input_schema = schema'       │
│      (schema' = oneOf[schema, NeedSchema], see §4.2).                   │
│      System prompt: manual (if present) + `_need` convention.           │
│   2. Parse the response.                                                │
│      - Has _need field?     → return need-more-input                    │
│      - Otherwise:                                                       │
│   3. Local schema validation (networknt/json-schema-validator)          │
│      against schema (all constraints, also those not covered by         │
│      provider strict — pattern, minimum, maximum, format, …).           │
│      - Valid?                → return ok with data                      │
│      - Invalid?              → compile reason, continue the loop        │
│   4. Increment the loop counter. If maxLoops exceeded:                  │
│      → return stale with aggregated errors                              │
└────────────────────────────────────────────────────────────────────────┘
```

### 4.1 Reason preparation

On validator fail the validator output (a list of `ValidationMessage` with JSON pointer and constraint type) is turned into an LLM-suitable reason:

```
The previous output did not conform to the schema:
- /priority: value must be ≤ 5 (was 7)
- /tags/2: value must match pattern "^[a-z][a-z0-9-]+$" (was "Camel-Case")
- /timestamp: value must match format "date-time"

Please correct these and try again. Do not change fields that were valid.
```

The reason is attached as a user message to the (tool-internal, short-lived) conversation context; the earlier LLM output stays as an assistant message so that the LLM sees the error location before its correction attempt. This conversation context lives only for the duration of the tool call — no persistence.

### 4.2 `_need` convention

If the LLM recognizes that the prompt does not provide the information for mandatory fields, it answers with:

```json
{ "_need": "the timestamp of the action is not in the input" }
```

`_need` is an **out-of-band field** — the actual schema does not contain it. So that provider strict output nevertheless stays active, the schema sent to the provider becomes:

```json
{
  "oneOf": [
    <TargetSchema>,
    { "type": "object", "properties": { "_need": { "type": "string" } }, "required": ["_need"], "additionalProperties": false }
  ]
}
```

So `_need` is a valid output path without watering down the target schema. The service checks the output for `_need` existence **before** schema validation; if present, `need-more-input` is returned.

The system prompt enforces the convention explicitly:

> If — and only if — the input does not contain enough information for a required field, output `{"_need": "<short description of what's missing>"}` and nothing else. Do not invent values to satisfy the schema.

---

## 5. Validation — two stages

### 5.1 Provider strict output (stage 1)

The LLM provider enforces schema conformity on the top-level structure:

| Provider | Mechanism | Restrictions |
|---|---|---|
| Anthropic | `tools[].input_schema` | Fully JSON-Schema-capable, but strictness classification softer than OpenAI; `pattern`/`minimum` are mostly followed by the model but not hard-enforced |
| OpenAI | `response_format: { type: "json_schema", strict: true }` | Subset: no `pattern`, no `minimum`/`maximum`, no `minLength`. Only structural + `enum` + `required` |
| Gemini | `responseSchema` with `responseMimeType: application/json` | OpenAPI subset, own gaps with `format` and `pattern` |

Effect: 80-90 % of all schema violations are already caught at the provider API — `type` mismatch, missing mandatory fields, invalid `enum` values. Configuration runs via the langchain4j adapter layer.

### 5.2 Local full validation (stage 2)

After the provider output the result passes through a local JSON schema validator (`networknt/json-schema-validator`, JSON Schema draft 2020-12). Here the constraints are also checked that the provider strict mode does not cover:

- `pattern` (regex)
- `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum`, `multipleOf`
- `minLength`, `maxLength`
- `minItems`, `maxItems`, `uniqueItems`
- `format` (`date-time`, `email`, `uri`, …)

Validator fail → loop reason (§4.1). Validator pass → `ok` with `data`.

**Both stages are needed** and not redundant: stage 1 guarantees well-formed JSON in the right top structure (stage 2 would otherwise have to handle free-text output, which complicates the reason-loop logic). Stage 2 closes the provider-specific gaps in semantic constraints.

---

## 6. Schema registry & manuals

Schemas with reuse value live in a **schema registry** with cascade project → tenant → bundled, analogous to recipes:

```
vance-brain/src/main/resources/schemas/      # bundled
  user-action-record.json
  user-action-record.manual.md
  insight-record.json
  insight-record.manual.md
  ...

mongo: structure_schemas (collection)         # tenant + project overrides
  - tenantId, projectId, name, schema, manual, version
```

### 6.1 Manual file

Per schema there is optionally a `<name>.manual.md` file. Its content flows as an additional system prompt block into the content stage:

```markdown
# user-action-record

A single audit entry of a user-performed action.

- `userId` is the login name (not the Mongo ID).
- `action` is a verb-phrase in past tense, lower-case, snake-case
  (e.g. `created_project`, `updated_settings`).
- `tags` is an open vocabulary; common tags are `auth`, `api`,
  `data-mutation`. Add more if useful.
- `timestamp` is the time the action happened, not the time of recording.
```

The manual does not replace the schema descriptions (`description` fields in the schema), but delivers **domain knowledge** that is hard to express in constraints. The schema stays the formal truth, the manual the verbal clarification.

### 6.2 Registry API

```java
public interface StructureSchemaRegistry {
    Optional<RegisteredSchema> findByName(String name, ScopeContext scope);
    List<RegisteredSchema> listAvailable(ScopeContext scope);
}

public record RegisteredSchema(
    String name,
    JsonNode schema,
    @Nullable String manual,
    String version,
    String origin   // "bundled" | "tenant:<id>" | "project:<id>"
) {}
```

`origin` is passed along in the tool result (`schemaOrigin`) — on conflicts ("we thought we would get the bundled schema, but a tenant override won") the caller sees which level applies.

### 6.3 Versioning

Schema updates are major/minor:
- **Minor**: backward-compatible (new optional fields, relaxed constraints) — `version` goes from `1.2` to `1.3`. Existing callers keep getting `1.3` output, which is subset-compatible.
- **Major**: breaking — a new schema name (`user-action-record-v2`). Old schemas stay in the registry. Auto-migration of old outputs is v2 (see §8).

---

## 7. Recipe and tool integration

`structure` is **not a recipe of its own** — tools are building blocks in recipes, not standalone configurations.

### 7.1 Tool pool inclusion

Every recipe that needs `structure` lists it in `allowedToolsAdd`:

```yaml
- name: arthur
  engine: arthur
  allowedToolsAdd: [structure, ...]
  promptPrefix: |
    ... You can use the `structure` tool to convert user input into
    structured records. Available named schemas: user-action-record,
    insight-record, ...
```

Whether the tool is the default for an engine is decided by the engine allowed-tool whitelist (see [think-engines §2](think-engines.md)).

### 7.2 Own model configuration

The service has two model touchpoints, both controllable via settings/aliases (see [llm-resource-management §3a](llm-resource-management.md)):

| Setting | Default | Purpose |
|---|---|---|
| `structure.model` | `default:fast` | Content stage |
| `structure.schemaBuilderModel` | `default:fast` | Schema builder stage (`text` mode) |
| `structure.confidenceThreshold` | `0.8` | Cutoff for `need-more-input` from the builder |
| `structure.requireProviderStrictOutput` | `true` | Disable only for models that cannot do that |

Settings follow the standard cascade tenant → project → session.

---

## 8. What is NOT in v1

- **Enforcing cross-field constraints from manual text.** If the manual says "if `status=failure`, `errorMessage` must be set", the tool does **not** automatically translate that into schema `if/then` clauses. Such constraints belong in the schema itself.
- **Schema inference from examples.** Mode `text` is description-based. "Here are three JSON examples, give me the schema" is v2.
- **Streaming output.** JSON is delivered atomically.
- **Multi-record aggregation.** One call → one JSON object. Lists → the caller chunks.
- **Auto-retry with another model.** If `default:fast` fails, there is **no** automatic escalation to `default:analyze` — the caller decides (e.g. a second tool call with a different `model` override).
- **Schema version migration.** If a schema in the registry gets a major bump, callers must reference the new name explicitly. Auto-migration of old outputs is v2.
- **Long-running variant as an engine.** If a use case comes that needs background processing with an activity log (e.g. "structure 10,000 inbox items for me in batches"), then that is an engine wrapper of its own — not this tool.

---

## 9. Open points

1. **Meta-schema for the `text` builder stage.** We need a JSON schema that describes valid JSON Schema draft 2020-12 in order to enforce the builder output strictly. A simplified subset suffices (object/array/string/number/integer/boolean + enum/pattern/range/required/additionalProperties). A full meta-schema would be too rich for reliable LLM generation. First iteration in `vance-brain/src/main/resources/schemas/_meta-schema.json`.
2. **Manual size limit & prompt caching.** If the manual gets long (domain definition across several pages), it bloats every content-stage call. Anthropic prompt caching for the system prompt block is necessary — cache key over schema name+version.
3. **Confidence threshold of the builder stage.** The default `0.8` is chosen, not measured. Should be adjusted after first use.
4. **Schema registry editor in the web UI.** Currently only file/Mongo direct edit. An editor under `vance-face` is possible, but not v1.
5. **Observability.** Loop counter, average iteration count, most frequent reason categories per schema name — belongs in the insights editor (see [knowledge-graph](knowledge-graph.md)).
6. **Provider capability detection.** Instead of hard-coding the assumption "OpenAI strict cannot do `pattern`", the langchain4j adapter layer should expose a capability bitset per provider/model so that the tool can automatically remove the unsupported constraints from the provider schema when forwarding the schema (for stage 2 they stay active).
7. **Idempotency.** Two calls with identical `prompt` + `schema` should deliver the same `data` (modulo LLM stochastics). Caching of the content stage analogous to the builder stage has been considered, but is semantically trickier — the prompt often contains dynamic data that should be structured differently even with a small wording difference. For now no cache on the content stage.

---

## 10. Relation to other specs

- [server-tools.md](server-tools.md) — `structure` is a built-in server tool (Spring bean, code-only).
- [structured-engine-output.md](structured-engine-output.md) — `respond` convention; `structure` must not be called in the same turn as `respond`.
- [recipes.md](recipes.md) — tool pool inclusion via `allowedToolsAdd`.
- [llm-resource-management §3a](llm-resource-management.md) — model aliases, prompt caching, per-call client instantiation.
- [knowledge-graph.md](knowledge-graph.md) — insight records are a typical consumer; the caller writes the `data` into the KG itself.
- [user-interaction.md](user-interaction.md) — if the caller wants to put the `data` into the user inbox, that is their decision; the tool itself delivers only the JSON.
- [mcp-tool-routing.md](mcp-tool-routing.md) — delineation from client tools; `structure` is server-side, no client routing.
