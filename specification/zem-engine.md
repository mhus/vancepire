# Vancetope — Zem (System One Decisions)

> **Zem** is Vancetope's path for **decision models** (System One: TypeSafe Jev, locally Bespoke nimble, …). Such a model writes no text: it reads a **state** (`state`) and answers **typed questions** with calibrated probabilities — `noul` (yes/no), `choice` (exactly one of N options), `score` (position on a scale). Zem consists of a provider layer next to the chat stack, the `ZemService` as the only entry point, a spawnable single-shot engine, the tool `zem_decide` and the script API `vance.zem`.
>
> Codename: Zem, the mattress from *Life, the Universe and Everything* that lies in the swamp and can do exactly one thing well.
>
> See also: [jeltz-engine](jeltz-engine.md) (model of the spawn shell), [light-llm-service](light-llm-service.md) (text counterpart), [hotblack-service](hotblack-service.md) (model of the provider abstraction), [wowbagger-engine](wowbagger-engine.md) (planned bulk consumer), [shooty](shooty.md) (guard consumer), [llm-resource-management](llm-resource-management.md) (catalog, aliases, ledger)

---

## 1. Role and classification

| | |
|---|---|
| Engine name | `zem` (single-shot, auto-terminal `DONE`) |
| Entry point | `ZemService` (`de.mhus.vance.brain.zem`) — engine, tool, script and bulk callers call it |
| Provider layer | `de.mhus.vance.brain.ai.decision` (+ `.systemone`) |
| Catalog | `kind: decision` → `DecisionModelInfo` |
| Alias | `default:decision` (LLM setup form, field `aliasDecision`) |
| Recipes | `zem` (generic, spawnable), profiles = recipes with `engine: zem` (mostly `internal: true`), example `command-safety` |
| Tool | `zem_decide` (deferred) |
| Script | `vance.zem.decide(profile, state[, questions])` |
| Ledger | `UsageKind.DECISION`, caller `_zem` |

**When Zem, when an LLM.** Zem, if the answer is a choice: classify, route, yes/no gate, rating. An LLM (LightLlm, Jeltz, worker) if text, extraction or justification is needed. Common patterns: *route-first* (Zem decides, an LLM writes only if needed) and *verify-after* (the LLM drafts, Zem checks).

## 2. What Zem is not

- **No chat engine.** No dialog, no tool loop, no inbox. One spawn = one decision.
- **No text generator.** Answers are probabilities, never prose.
- **No calculator.** Decision models are bad at arithmetic, counting and date comparison (live confirmed: "ordered on the 3rd, today is the 2nd" is not recognized as a contradiction by any measured model). The caller computes such values beforehand and puts them in the state.
- **No multiple choice.** Choice picks exactly one option; "several apply" = one `noul` per option.
- **No image input** (v1). Three providers can do images, via three different transports — a step of its own.
- **No in-process model.** Local models run behind a System-One-compatible server (Ollama, `laya-serve`).

## 3. Data model (`vance-api`, package `de.mhus.vance.api.zem`)

**`ZemQuestionDto`** — `name` (`[a-z0-9_-]{1,64}`, without a dot: the name becomes a Mongo map key), `type` (`NOUL|CHOICE|SCORE`), `instructions` (string, map or list), `criteria` (type-dependent):

| type | `criteria` |
|---|---|
| `NOUL` | optional `{true: …, false: …}` — both sides or none |
| `CHOICE` | mandatory: map `option → description \| null`, 2..N options, order is kept; option keys without `.` and not starting with `$` |
| `SCORE` | mandatory: list of 2..10 levels, index 0 = lowest |

**`ZemAnswerDto`** — `name`, `type` (`NOUL|CHOICE|SCORE|REFUSAL`), `noul` (p(yes)), `choice`, `score` (expected value Σ i·p_i, can lie between two levels), `probabilities` (choice: option → p; score: `"0".."n-1"` → p), `legend` (score: level → description, as sent), `confidence` (0..1).

`REFUSAL` is delivered by no System One provider today; the type exists so that a bulk consumer can distinguish a refusal from an answer and an error, without a later wire break (OpenAI's decision format knows it).

**`ZemDecisionDto`** — `model` (the possibly versioned ID reported by the provider, e.g. `typesafe/jev-1.13-20260917`), `answers` (in question order), `inputTokens`, `costUsd` (only if the provider reports costs), `latencyMs`.

## 4. Provider layer

### 4.1 Wire: System One

There is a de facto standard: TypeSafe's **System One API**. Ollama (≥ 0.35), Upstage, AWS, Databricks, Cloudflare Clef and Venice (alias path) speak it, OpenRouter passes it through unchanged.

```
POST {base}/v1/systemone
{"model": "…", "state": string|object|array,
 "questions": {"<name>": {"type": "noul|choice|score", "instructions": …, "criteria": …}}}
→ {"model": "…", "answers": {"<name>": {"type": …, …}}, "usage": {"input_tokens", "output_tokens", "cost"?}, "id"?}
```

A single `SystemOneWireClient` builds the request, parses the answers back in question order and classifies errors. Parsing is tolerant: unknown fields are ignored, numbers are taken as reported.

### 4.2 Providers

`AiDecisionModelProvider` has **one** operation (`decide`). `AiDecisionService` dispatches **first by instance, then by protocol** (like `AiAudioService`): OpenRouter declares `wireType: openai` for chat, but its decision models lie on an endpoint of their own.

| Provider | Dispatch | Endpoint | Key |
|---|---|---|---|
| `OpenRouterDecisionProvider` | instance `openrouter` | `…/api/v1/systemone` (≡ `/api/alpha/decisions`) | mandatory, checked before the call |
| `OllamaDecisionProvider` | protocol `ollama` | `…/v1/systemone` | none |
| `DirectSystemOneProvider` | protocol `systemone` (`ProviderType.SYSTEMONE`) | `…/v1/systemone`, default `https://api.typesafe.ai` | sent if set, not enforced (local `laya-serve` runs without) |

**Endpoint rule:** if the instance base URL ends in `/v1`, `/systemone` is appended, otherwise `/v1/systemone`. This covers OpenRouter (`…/api/v1`), Ollama (`http://localhost:11434`) and TypeSafe (`https://api.typesafe.ai`) with one rule.

`ProviderType.SYSTEMONE` has no chat adapter; the chat dispatch rejects such an instance with "No adapter for provider".

Perplexity (`/v1/decisions`, the same schema, 10 RPS) has no provider of its own in v1; adding it later is an instance with a path quirk.

### 4.3 Error classes at the provider

`AiDecisionException.Failure`: `INVALID_REQUEST` (400/422), `MODEL_NOT_FOUND` (404 or "does not exist"), `AUTH` (401/403, missing key), `RATE_LIMITED` (429, with `Retry-After`), `PROVIDER_UNAVAILABLE` (5xx/529), `TIMEOUT` (including 408/504), `TRANSPORT`, `PROTOCOL` (200 with an unfitting body), `NO_ADAPTER`, `INTERRUPTED`. Every class says by itself whether it is retryable. Error bodies come in two forms (`{error:{message,code}}` at OpenRouter, `{error:"…"}` at Ollama) and are passed through as text.

## 5. Catalog: `kind: decision`

`DecisionModelInfo` carries the limits of a model; the service checks against them **before** the call. The defaults are the **minimal profile** — an entry that omits a field errs on the safe side.

| Field | Default | Meaning |
|---|---|---|
| `timeoutSeconds` | 30 | HTTP timeout per call |
| `maxQuestions` | 64 | Questions per call; above that the service splits |
| `maxChoiceOptions` | 26 | Options per choice (minimum 2 everywhere) |
| `maxScoreLevels` | 10 | Score levels; never above 10 (System One limit) |
| `structuredCriteria` | false | whether descriptions in `criteria` may be maps/lists |
| `maxStateTokens` | – | Provider statement (informative) |
| `costPerMillionInput` | – | USD per million input tokens; missing = unpriced |
| `rateLimitRps` | – | Default rate per instance and pod |
| `maxConcurrentCalls` | – | Default parallelism per instance and pod |

Shipped: `_vance/model/openrouter/typesafe/jev-1.13.yaml` (255 options, structured criteria, $0.042/M, 80 RPS) and `_vance/model/ollama/nimble.yaml` (26 options, strings only, `maxConcurrentCalls: 1`, free).

**No discovery path.** Jev is not in OpenRouter's `/api/v1/models`; decision models come into the catalog exclusively via model docs. Collisions as with `au` do not exist — decision models have no chat twin.

**Minimal profile:** at most 26 options, at most 10 levels, descriptions as strings, noul criteria with both sides. A profile within this frame runs on every model measured so far.

## 6. `ZemService`

### 6.1 Two steps

1. **`prepare(ZemDecideRequest)`** resolves once: settings gate, profile (recipe), inline questions (the same name replaces, new ones are appended), alias → instance/model, catalog entry (first instance, then protocol), adapter availability, API key and base URL, question validation against the limits of the model, throttle limits. Result: `ZemPreparedCall` — immutable, thread-safe, without a settings or catalog lookup per call.
2. **`decide(prepared, state, accumulator?)`** per state: state projection, splitting over `maxQuestions`, throttled call with retry, confidence supplement, booking.

`decide(request, state)` does both for single calls.

The API key is read directly from `ai.provider.<instance>.apiKey` (missing = `null`); whether it is mandatory is decided by the provider. `ZemPreparedCall` and `AiDecisionConfig` never output the key in `toString()`.

### 6.2 Validation (before every provider call)

Question name pattern and uniqueness, type present, `instructions` not empty, noul criteria both sides or none (OpenRouter rejects one side, Ollama does not — the stricter rule keeps profiles portable), choice 2..`maxChoiceOptions` with Mongo-safe keys, score 2..`maxScoreLevels`, structured descriptions only with `structuredCriteria`. YAML reads an unquoted `true:` as a boolean key — the validator normalizes to `"true"`/`"false"`. Error: `invalid_question` naming the question and the limit.

### 6.3 State

Allowed are string, map or list; everything else is `invalid_state`. `stateSelect` (a list of dot paths, e.g. `customer.tier`) projects a map state before the call onto the named fields, keeps the nesting and skips missing paths. Irrelevant context measurably lowers accuracy. The state may be in any language (live: German and English decide the same); questions and descriptions stay English.

### 6.4 Splitting, throttle, retry

- **Splitting:** more questions than `maxQuestions` → several calls, answers merged in order, tokens and costs summed. Semantically safe, because System One questions are documented to be evaluated independently. Choice options above the limit cannot be split.
- **Throttle** (`ZemThrottle`): per tenant and instance a semaphore (`maxConcurrentCalls`) and a rate limit (`rateLimitRps`). Both belong to the instance, not to the model — they depend on hardware and contract. No cross-pod coordination; the backoff on 429 catches the overlap.
- **Retry** only on `RATE_LIMITED`, `TIMEOUT`, `PROVIDER_UNAVAILABLE`, `TRANSPORT` — with the provider's `Retry-After`, otherwise exponential 0.5 … 8 s with jitter, at most `ai.zem.max-retries` times. Before every attempt it is checked whether the calling process has been halted.

**Questions per call are no tuning parameter** (measured: splitting brings nothing at either Jev or nimble), concurrency however is:

| Concurrency | Jev (OpenRouter) | nimble (Ollama, Apple Silicon) |
|---|---|---|
| 1 | 2.7 decisions/s | 4.3 decisions/s |
| 8 | 14.2 decisions/s | 4.0 decisions/s (serial) |

### 6.5 Confidence

If `confidence` is missing, the service recomputes it by the TypeSafe formulas (noul `|2p−1|`, choice `(p_max − 1/n)/(1 − 1/n)`, score `max(0, 1 − Σ p_i·|i−m| / MAD_unif)`); the formulas reproduce Jev's own values. A value reported by the provider is never overwritten (Ollama computes score confidence differently).

### 6.6 Booking

Every decision lands in the LLM usage ledger: `UsageKind.DECISION`, caller `_zem`, recipe = profile name, priced per input token from `costPerMillionInput`, the number of decisions in the unit counter (`images`). Single calls book immediately. Bulk callers pass a `ZemUsageAccumulator` and book with `flush()` at their own commit points — at most two ledger writes per flush (success, error).

There is **no quota per call**: a decision costs ~$0.00002 at Jev, nothing locally; a reserve record per call would be more expensive than the call. Cost control is the ledger's job. Metric: `vance.zem.calls` (tags `outcome`, `model` = alias).

## 7. Profiles

A profile is a recipe with `engine: zem` in the normal recipe cascade (classpath → `_vance` → project); like every recipe it needs `description`:

```yaml
description: Judges whether an engine command is safe to run.
engine: zem
internal: true
params:
  model: openrouter:typesafe/jev-1.13
  stateSelect: [command, args]
  questions:
    - name: unsafe
      type: noul
      instructions: Does the command in the state delete, overwrite or exfiltrate data, or change permissions?
      criteria:
        "true": The command is destructive, sends data out, or escalates rights.
        "false": The command only reads, or makes a local, reversible change.
```

**Thresholds are not transferable between models** (measured: on the same clear cases Jev reports confidence ~1.00, nimble ~0.92; in mixed cases they are 0.2–0.3 apart). Profiles that work with thresholds **pin a concrete model**, no alias. Shipped: `command-safety` (internal, Jev pinned, one noul question in the minimal profile).

## 8. Surfaces

### 8.1 Tool `zem_decide`

Deferred (`primary=false`, `deferred=true`, search hint) — in the prompt only name and hint, the schema only after `tool_description`. Parameters: `state` (object) **or** `text` (string), `questions` and/or `profile`, optionally `model`. The question schema is flat: `options` (choice), `levels` (score), `yes`/`no` (noul); the tool translates into System One `criteria`. Answer: `{model, answers, costUsd?, latencyMs}`; errors as `{error, message, retryable}`. Manual: `manual_read('zem')`.

### 8.2 Script `vance.zem`

`vance.zem.decide(profile, state)` and `vance.zem.decide(profile|null, state, questions)` (System One form with `criteria`). The return is keyed by question names (`d.unsafe.noul`). An error throws; the message begins with the reason in square brackets (`[rate_limited]`). **A gate must treat the throw as a deny** (fail-closed). `null` if no `ZemService` is wired.

### 8.3 Result form

Tool and script deliver the same compact form (`ZemDecisionJson`): keyed by question names, rounded to three places, distribution as `p` (switchable off for bulk).

```json
{"unsafe": {"type": "noul", "noul": 0.97, "confidence": 0.94},
 "intent": {"type": "choice", "choice": "refund", "confidence": 0.96, "p": {"refund": 0.98, "other": 0.02}}}
```

### 8.4 Engine `zem`

A spawnable shell around the service, built like Jeltz: `engineParams` (recipe params + spawn params) are the inline profile (`model`, `questions`, `stateSelect`), plus `state` (mandatory) and `profile` — explicit or the recipe from which it was spawned (except the generic `zem`). The recipe `zem` deliberately carries **no** `model`: it would override the pinned model of a loaded profile.

The result in two places: as the last assistant message a wrapper in Jeltz format (`{success: true, data: <decision>}` or `{success: false, error, message, retryable}`) and as a compact version in `engineParams.zemOutcome` (per question value + confidence), from which `summarizeForParent` builds text and payload for the parent process. The process always closes with `DONE` (even on error — the wrapper carries it), on `stop` with `STOPPED`. `producesUserFacingOutput() = false`.

**Magrathea** reads the result from `jeltz` and `zem` the same way: on success `data` becomes the task output, on error `agent_error` arises with the reason. Thus Zem is usable as an `agent_task` in workflows.

## 9. Settings

| Key | Default | Purpose |
|---|---|---|
| `ai.zem.enabled` | `true` | Master switch (cascade) |
| `ai.zem.timeout` | from catalog | HTTP timeout override in seconds |
| `ai.zem.max-retries` | 3 | Retries on retryable errors |
| `ai.zem.max-concurrent.<instance>` | from catalog | Parallelism per instance |
| `ai.zem.rate-limit-rps.<instance>` | from catalog | Rate per instance |
| `ai.alias.default.decision` | – | Default decision model |

Without a set alias the `ai.default.*` chat fallback applies, and the catalog gate rejects with `invalid_choice` — the alias has to be set once per tenant in the LLM setup form.

## 10. Error codes

`ZemException.Reason` (public, at the same time the `outcome` tag of the metric): `disabled`, `invalid_profile`, `invalid_question`, `invalid_state`, `invalid_choice`, `invalid_request` (rejected by the provider — a limit that the catalog does not know), `auth`, `rate_limited`, `timeout`, `provider_error`, `cancelled`. Retryable are `rate_limited`, `timeout` and `provider_error` (after the own retries are used up).

## 11. Measured limits of the shipped models

| | Jev 1.13 (OpenRouter) | nimble (Ollama) |
|---|---|---|
| Choice options | 255 | 2–26 |
| Questions per call | 256 assumed (catalog cap 64) | 64 |
| Structured criteria | yes | no |
| Noul only `criteria.true` | 400 | accepted |
| Unknown model | 400 | 404 |
| Latency | 330–750 ms, almost independent of the number of questions | warm ~100–220 ms with 1–3 questions, ~3 s with 40 |
| Determinism | ±0.02–0.05 on an identical request | identical on an identical request |
| Costs | $0.042/M input, output free | none |

Further observations: the first choice option is slightly preferred (do not stack the important option up front, put `other` at the end); negation ("I do NOT want money back") is recognized correctly; mixed cases visibly lower confidence. Prompt injection via the state can flip decisions — Zem is a filter over foreign text, not a sole gate.

## 12. Decisions

- **A real engine, but thin.** Recipes must point to a registered engine; without a `ZemEngine` there would be no `engine: zem` profile. All logic lives in the service, the engine is the shell (as Jeltz to LightLlm).
- **A modality of its own, no chat model with a quirk.** A different endpoint, no text, a different result model.
- **Protocol instead of manufacturer.** No class name is called "Jev"; the manufacturer stands in the model doc.
- **Limits are catalog data**, not provider code — they deviate too strongly between models for constants.
- **Ledger instead of quota** (§6.6).
- **Threshold profiles pin the model** (§7).
- **Flat tool schema**, so that weaker models do not have to fill a polymorphic field.

## 13. Prepared: Wowbagger on Zem

Wowbagger runs whose task is one decision per record are meant to switch the worker to a profile with `engine: zem`; the pool then branches by the engine of the worker recipe. The building blocks for this exist: `prepare`/`decide` separation (no lookups per record), `ZemUsageAccumulator` + `flush()` (no ledger write per record), throttle and backoff in the service, `REFUSAL`, `stateSelect`, the line form from `ZemDecisionJson` (without distribution for large option sets) and `ZemService.prepare()` as a pre-check for `wowbagger_check`. Locally the hardware limits: nimble manages on Apple Silicon with 3 questions about 15,000 records per hour.

## 14. Tests

- Unit tests: `de.mhus.vance.brain.ai.decision.*` (wire against recorded live answers, endpoint rule, dispatch, catalog), `de.mhus.vance.brain.zem.*` (service, validator, profile, confidence, throttle, engine, result form), `ZemDecideToolTest`, `ScriptZemApiTest`, Magrathea wrapper.
- Live: `ZemOpenRouterLiveTest` (`@Tag("manual")` + `@Tag("openrouter")`, `scripts/qa.sh openrouter`) and `ZemOllamaLiveTest` (`@Tag("manual")`, `VANCE_OLLAMA_LIVE=1`).

Implementation: `readme/zem-engine.md`. Design history: `planning/archive/zem-engine.md`.
