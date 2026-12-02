# Vancetope — Light LLM Service

> A central helper service for **single-shot LLM calls** with a recipe as a config profile. No process spawn, no lane lock, no chat audit trail of its own. Whoever needs a quick LLM call (classification, title generation, discovery, anti-hallucination check, summary) uses this service instead of writing a `ThinkEngine` of their own or wiring `ChatModel` directly.
>
> The recipe system serves as the **configuration layer** (model alias, Pebble template, schema retry budget, fallback models) — exactly the same mechanism that engines already use today. Tenants can reconfigure individual light-LLM use cases via recipe override without code intervention.
>
> See also: [recipes](recipes.md) | [llm-resource-management](llm-resource-management.md) | [jeltz-engine](jeltz-engine.md) | [how-do-i](how-do-i.md)

---

## 1. Purpose & distinction

**Problem.** Several use cases need a single-shot LLM call with tenant-configurable model choice, a Pebble-templated prompt and optional JSON schema validation:

- Discovery (`how_do_i` — source catalog matching, see [how-do-i](how-do-i.md))
- Title generation for sessions
- Intent classification for routing
- Inbox summary generation
- Anti-hallucination cross-check
- In future: pseudonymization, keyword extraction, sentiment check

Building each of these calls as a mini `ThinkEngine` of its own is expensive overkill: spawn lifecycle, chat history writing, lane lock, process event routing. Most use cases need none of it — only the LLM call itself.

`JeltzEngine` internally does exactly what we want here — but as a spawned engine, because it was intended as a user-facing worker. We need the same pattern as a **non-spawn** service API.

**Solution.** A `@Service` bean that centrally encapsulates the pattern *"recipe as config profile → ChatModel.chat → schema loop"*. First consumer: `DiscoveryService`. Further use cases can add later without duplicating the pattern.

**What it is not:**

- No replacement for `ThinkEngine` — where user-facing workers with lifecycle/audit/chat history are needed, engines remain.
- No streaming — `LightLlmService` is synchronous, returns the final result. Streaming use cases (chat replies) go via engines.
- No tool-use loop — the LLM may not call tools in this call. A one-input-one-output model.

---

## 2. API

```java
public interface LightLlmService {

    /** Raw single-shot call. Returns the LLM's reply text verbatim. */
    String call(LightLlmRequest req);

    /**
     * Schema-validated single-shot call. Runs a Jeltz-style retry loop
     * until the LLM returns a JSON object that satisfies the schema.
     * Throws SchemaValidationException on persistent failure.
     */
    Map<String, Object> callForJson(LightLlmRequest req);

    // Raw call with cost telemetry: reply text, the model that actually
    // answered (fallbacks name themselves) and its token usage. Bulk
    // engines meter per-call cost from it.
    LightLlmTextAnswer callWithUsage(LightLlmRequest req);

    /**
     * Like callForJson, additionally with the identity of the model that
     * answered — as `<providerInstance>:<modelName>`, i.e. in
     * the same form as `modelAlias` in the usage ledger.
     */
    LightLlmJsonAnswer callForJsonWithModel(LightLlmRequest req);
}

public record LightLlmJsonAnswer(Map<String,Object> json, @Nullable String model) {}

@Builder
public class LightLlmRequest {
    String recipeName;             // required — recipe used as config profile
    String userPrompt;             // required — user-message content
    Map<String,Object> pebbleVars; // optional — for promptPrefix rendering
    Map<String,Object> schema;     // optional — passed to callForJson()
    Integer maxAttempts;           // optional — overrides recipe.params.maxAttempts
    Integer maxTokens;             // optional — overrides recipe.params.maxTokens (output cap)
    String tenantId;               // required — tenant scope for settings + API keys
    String projectId;              // optional — project scope for settings cascade
    @Nullable String userId;       // optional — USER tier of the skill cascade (§2a)
    String processId;              // optional — innermost scope (caller's process)
    List<String> skills;          // optional — single-shot skill composition (§2a)
}

public class SchemaValidationException extends LightLlmException {
    int attempts;
    Object lastInvalidValue;
    String lastError;
}

public class LightLlmException extends RuntimeException { … }
```

**Convention:** `recipeName` MUST be a recipe that is marked as an *internal config profile* (front matter `internal: true` or tag). The standard recipe selector (for the `DELEGATE` path) ignores these recipes; they are accessible only via the service API.

### 2a. Skill composition (`skills`)

A single-shot call has **no tool loop** — `skill_activate` advertising and auto-trigger
are pointless there, the model can activate nothing. What a caller (e.g. Benjy's controller stages,
[benjy-engine](benjy-engine.md) §4) needs instead is **composition**: the bodies and INLINE reference docs
of configured skills move directly into the system prompt, behind the rendered `promptPrefix`.

- `skills`: skill names, resolved via the `SkillResolver` cascade (`userId` opens the USER level;
  null as everywhere for system calls). The **activation mode** ([skills](skills.md) §4g) plays no role — the
  selection is a deliberate caller decision like `defaultActiveSkills`, no activation path.
- **Fail fast, never silent:** a skill that does not resolve in the scope, is disabled, declares `ON_DEMAND` reference docs
  (there is no `manual_read` in single-shot) or carries only `tools:`/`manualPaths:`/`activate:` (they have no effect there),
  fails the call with a clear message (`LightLlmException`). The validation lives in
  `SingleShotSkillComposer` — Benjy runs the same check at process start, so that a broken
  recipe parks the run BLOCKED before the first controller call burns money.
- `tools:`/`manualPaths:`/`activate:`/`deactivate:`/`run:` are documented no-ops — the single-shot has neither
  tool loop nor lane.
- `args` binding is dropped: no activation path with arguments; compose time is the call.

---

## 3. Recipe as config profile

The `LightLlmService` reads the following fields from the recipe:

| Recipe field | Meaning in the light-LLM path |
|---|---|
| `params.model` | Model alias (e.g. `default:fast`, `default:analyze`) |
| `params.fallbackModels` | Resilient layer fallback list |
| `params.maxAttempts` | Schema retry budget (default 3) |
| `params.temperature`, `topP`, `topK` | Standard LLM parameters (passed through to `ChatModel`) |
| `promptPrefix` | Pebble template → rendered with `pebbleVars` and the standard render context; forms the **system message** |
| `engine` | **documentary** — not used for a spawn (should be `jeltz` or `light-llm` by convention) |
| `internal` *(new)* | Front matter marker `true` — the recipe selector skips these recipes |
| `allowedTools`, `manualPaths` | **ignored** — light-LLM calls have no tool use, no manual loads |

**What is not read:** all engine lifecycle fields (validators, action schemas, plan mode hints) — light LLM is single-shot without engine behavior.

---

## 4. Pebble rendering

The `promptPrefix` of the recipe is a Pebble template. On render it gets:

- All standard variables (`tier`, `model`, `provider`, `mode`, `lang`, `params` — see [recipes §5](recipes.md#5-prompt-composition)).
- Plus the `pebbleVars` from the `LightLlmRequest`.

Example (discovery):

```yaml
promptPrefix: |
  You are the Discovery component. Catalog:
  
  {{ sources }}
  
  Caller's intent:
  
  > {{ intent }}
  
  Respond with one of these JSON shapes: …
```

If the caller passes `pebbleVars=Map.of("sources", catalogMarkdown, "intent", intentString)`, both variables are available.

**Conflict behavior:** caller vars override standard vars on the same key. Defensive convention: custom vars in a namespace (e.g. `vars.sources` instead of `sources`) if there is a collision risk.

---

## 5. Schema validation loop

For `callForJson(...)`:

```
attempt = 1
loop:
  reply = ChatModel.chat(systemMessage, userMessage + corrections)
  parsed = parseJson(reply.text)          // strip code fences if present
  if parsed not a JSON object:
    correction = "reply must be a JSON object"
    attempt++; continue
  result = JsonSchemaLight.validate(parsed, schema)
  if result.valid:
    return parsed
  correction = "Schema validation failed: " + result.errorsJoined()
  attempt++; continue
if attempt > maxAttempts:
  throw SchemaValidationException(attempts, lastInvalid, lastError)
```

**Default `maxAttempts`:** 3. Overridable from `recipe.params.maxAttempts` or `LightLlmRequest.maxAttempts`.

**JSON extraction:** the LLM sometimes writes markdown code fences or prose around it. We extract the first valid JSON object block — the same `extractJson` heuristic as in `JeltzEngine.extractJson`.

**Correction message append:** is appended as an additional `AiMessage` + `UserMessage("Schema validation failed: ...")` to the `messages` list, so that the LLM sees what it got wrong the first time. Identical pattern to Jeltz.

**Schema format:** `Map<String,Object>` in the JSON-schema-light dialect (see `JsonSchemaLight.java`). Supports: `object`, `array`, `string`, `boolean`, `integer`, `number`, `enum`, `required`, `properties`, `items`. No full JSON schema support (no `oneOf`, `allOf`, …) — deliberately minimal.

---

## 6. Resilient layer & fallback models

A light call runs synchronously (`AiChat.chatModel()`), and the sync path
had for a long time **neither retry nor chain** — `ResilientStreamingChatModel`
hangs only on the streaming branch. A single 429 thus arrived unfiltered
at discovery, follow-up and every other light consumer, and the
`fallbackModels` configured by the tenant were never reached.

Since `ResilientChatModel` the same applies to synchronous calls as to
engines: the same `RetryPolicy`, the same empty-response rule, the same
`finish=LENGTH` exception, the same chain semantics (inside the attempts
per model, outside the advance step between models). A sync call
is **atomic** here — there is no half-delivered output —, so a
retry is unrestrictedly safe here, unlike with streaming.

**Deadline.** `AiChatOptions.syncCallDeadline` limits how long the layer
**keeps trying** (a running request belongs to the HTTP timeout).
For engine turns it stays empty; `LightLlmService` sets 90 seconds,
because light consumers typically sit behind a synchronous HTTP request
whose caller has long given up before the default ladder
(5 attempts, 5/10/20/40s) is through.

**Which model answered** is known afterwards only by this layer —
after a fallback it is not the requested one. It reports it via
`AiChatOptions.syncAnsweredBy`; `callForJsonWithModel` passes it through as
`LightLlmJsonAnswer.model`.

Unaffected by this: per-call client (no shared session state), the same
Anthropic prompt cache layer.

---

## 7. Metrics & audit

**Metrics** (Micrometer, tags low-cardinality):

| Metric | Tags | What |
|---|---|---|
| `vance.lightllm.calls` | `recipe`, `outcome` (`success`, `schema_failed`, `llm_error`) | Counter of all light-LLM calls |
| `vance.lightllm.attempts` | `recipe` | DistributionSummary over the number of attempts per call |
| `vance.lightllm.duration` | `recipe`, `outcome` | Timer |

**Audit:** by default no chat history entry of its own (that is the point — no process spawn, no lane of its own). If needed, individual use cases (discovery e.g.) can write the result into an audit document of their own — that is the caller's responsibility, not the service's.

---

## 8. Settings

All under `lightllm.*`, cascade project → tenant → default:

| Key | Type | Default | Status | Meaning |
|---|---|---|---|---|
| `lightllm.enabled` | bool | true | v1 | Master switch |
| `lightllm.maxAttempts.default` | int | 3 | v1 | Schema retry default if neither recipe nor request overrides |
| `lightllm.timeoutSeconds` | int | 30 | v2 | Per-call timeout (before provider-layer timeouts). Currently not implemented — langchain4j has no direct timeout hook; provider timeouts apply. |

Per-use-case settings (e.g. `discovery.recipe`) live in the respective consumer specs.

---

## 9. Failure modes

| Situation | Behavior |
|---|---|
| `recipeName` unknown | `LightLlmException("recipe not found: …")` |
| `recipeName` not marked as `internal: true` | `LightLlmException("recipe is not an internal config profile")` — prevents an accidental call of a spawn recipe |
| `userPrompt` empty | `LightLlmException("userPrompt required")` |
| `ctx.tenantId` missing | `LightLlmException("tenant scope required")` |
| Pebble render error (syntax error in the template) | `LightLlmException` with template position |
| `skills` entry does not resolve / disabled / ON_DEMAND docs / nothing composable | `LightLlmException` with skill name and reason (§2a — fail fast, never silent) |
| Primary model error → fallbacks succeed | success, logged `vance.llm.calls{outcome=fallback}` |
| Primary + all fallbacks failed | `LightLlmException("LLM call failed: …")` |
| Schema loop fails after `maxAttempts` | `SchemaValidationException(attempts, lastInvalidValue, lastError)` |

---

## 10. Relation to ThinkEngines

`LightLlmService` and `ThinkEngine` are **orthogonal**:

| Property | LightLlmService | ThinkEngine |
|---|---|---|
| Lifecycle | none — service call | spawn → lane → status transitions → termination |
| Chat history | none | own Mongo doc trail |
| Tool use | no | yes |
| Multi-turn | no | yes |
| Audit trail | optional via caller | mandatory via process |
| Use case | classification, discovery, title gen, … | user-facing chat, worker, plan execution |

**In the long run (not v1):** Jeltz, Hactar framing/drafting, Zaphod synthesis could consolidate their internal schema loops onto `LightLlmService` — the spawn wrapper stays for audit-trail use cases. Migration **only** once `LightLlmService` is stable in production.

---

## 11. Phased rollout

| Phase | Result | Status |
|---|---|---|
| **L1** | `LightLlmService` interface + impl + `LightLlmRequest` + exceptions. Pebble render via the existing `PromptTemplateRenderer`. Schema loop adapted from `JeltzEngine.extractJson` + `JsonSchemaLight.validate`. Recipe `internal: true` marker. | done 2026-05-26 |
| **L2** | Unit tests: mock ChatModel, schema validation cases (valid/invalid/markdown-wrapped), provider error path | done — 18 tests green |
| **L3** | Metrics (`vance.lightllm.calls`/`attempts`/`duration`) + master switch setting + Spring configuration | done |
| **L4** | First consumer: `DiscoveryService` (see [how-do-i](how-do-i.md)) | done — discovery runs on LightLlm |
| **L5** *(v2)* | Implement `lightllm.timeoutSeconds` via an HttpClient wrapper | open, low priority |

After L1–L4 the service is productive and discovery runs on it. Further consumers (title generation, intent classification, …) follow on demand.

---

## Generic REST route (`web: true`)

`POST /brain/{tenant}/light-llm/{project}` with `{ recipe, prompt, vars? }` →
`{ recipe, text }`. The counterpole to purpose-bound routes such as `/follow-up`:
here **the caller** names the recipe.

**Two gates that answer different questions.** `internal: true` is enforced by
the service (config profile, no spawnable worker) — without it a
caller could run a full worker recipe as a one-shot prompt. `web: true` is
enforced by the route: is this recipe meant at all to be
triggered from a browser? Only whoever wrote the recipe knows that, and the
default is no.

**Why the flag hangs on the recipe and not on the caller.** The obvious
design was a per-app permission — but a custom app *is* a web client,
and every web client reaches the same route with the same session. A
per-app flag would be a fiction that reads like a boundary. What is decidable
is only which recipes should be exposed, and this decision belongs in the
document in which model, template and retry budget already stand.

Authorization is `Project READ`, as with `/follow-up`. What that buys and what
not: it keeps strangers out, it measures nobody. The cost control **is**
the recipe — it fixes model, prompt template and attempt budget. A
per-caller rate limit deliberately does not exist here yet; that would belong next to the
rest of the quota machinery, not in this controller.

Error pictures, deliberately different: unknown name `404`, broken
recipe document `422` (the fix lies in the document, not in the call), missing
web approval `403` with the missing line in the message, service refusal
(including `internal`) `422`.

First consumer: a Bistromath app via `vance.rest`, with `light-llm` in
its `custom.rest`. See `_vance/manuals/bistromath/rest.md`.

**Sister route, same flag.** `POST /brain/{tenant}/processes/{project}`
starts a **worker** from the web and honors the same `web: true`. A
second flag would have been necessary if the cases could collide — they
cannot: a config profile is `internal: true` and rejected here (with
a pointer to `/light-llm`), a spawnable recipe is `internal: false` and
rejected there. One flag, one meaning ("a web client may trigger this recipe"), the
*how* follows from `internal`. Authorization there `Project WRITE`
instead of `READ` — it starts work. The spawn core itself
(`ProcessSpawnService`: resolve recipe → create process → start engine **on the
process lane**) has been pulled out of the WS handler and is shared by both
callers; a second copy of the lane invariant would be a second
opportunity to violate it.

## Status

The spec is in draft as of 2026-05-26. Design decisions:

- **Single-shot, no tool use, no streaming** — deliberately minimal scope.
- **Recipe as config profile, not as a spawn vehicle** — a new front matter marker `internal: true` prevents an accidental spawn.
- **Schema loop identical to `JeltzEngine`** — no second validation implementation.
- **Use the resilient layer + prompt caching for free** — no special path.
- **Engines stay separate** — migration only once LightLlmService is stable.
