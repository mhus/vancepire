# Vancetope — Events

> An **event** is an externally triggerable, REST-reachable trigger that starts a workflow run. Events lie as YAML documents under `_vance/events/<name>.yaml` in the document layer, are resolved via the usual cascade (`project → _tenant`) and are addressable via a JWT-free endpoint: `GET|POST /brain/{tenant}/event/{project}/{event}`.
>
> Events are the third trigger path next to **scheduler** (time-based) and **Ursahooks** (in-process). They are the bridgehead to the outside world — webhooks, IoT push, CI hooks, manual `curl` triggers.
>
> Authentication is **mandatory** and runs via a YAML-configured bearer token; the token can stand inline or be resolved as a setting reference via the setting cascade, so that secrets do not land in documents that operators edit. A deliberately open event declares that with `auth.public: true` — the insecure case is the pronounced one, not the silent one.
>
> An event answers differently depending on the action variant — namely the way the variant can. A **script** runs to completion and returns its return value under `output`; a **recipe or workflow spawn** is open-ended and reports only that it has started (`workflowRunId`). `async: true` switches a script to fire-and-return, `async: false` is not permitted for spawns: waiting for a lane-serialized think process is unbounded and can block on user input — that would be neither result nor error. No polling token, no rate limiting. *Note:* the response field name is `workflowRunId` for historical reasons, but carries workflow run id and process id — a rename is backlog.
>
> See also: [workflows](workflows.md) | [scheduler](scheduler.md) | [ursahooks](ursahooks.md) | [settings-system](settings-system.md) | [recipes](recipes.md)

---

## 1. Terms

| Term | What it is |
|---|---|
| **Event doc** | YAML document under `_vance/events/<name>.yaml` in the project or in the `_tenant` tenant scope. The file name (without `.yaml`) is the event name. |
| **Event trigger** | A single REST call against `/brain/{tenant}/event/{project}/{event}`. If all checks pass, it dispatches the `TriggerAction` declared in the event doc (recipe/script/workflow) through the `ActionExecutorRegistry` and returns what the variant can deliver: the spawned id for recipe/workflow, the return value under `output` for a synchronous script. |
| **Bearer token** | Optional shared secret, configured in the event YAML (inline or via setting reference). Expected in the `Authorization: Bearer <token>` header. |
| **Payload** | JSON body of a POST call. Passed on under `params.payload` to the spawned workflow — no unpacking, no schema matching. |
| **runAs** | Identity under which the spawned workflow run runs. Falls back to the `createdBy` of the event doc if the YAML sets nothing. |

**Event ↔ scheduler ↔ Ursahook:** three trigger paths in Vancetope. The scheduler triggers by time, the Ursahook by a Vancetope-internal lifecycle event, the event by an external HTTP call. All three fire the same `TriggerAction` hierarchy (recipe / script / workflow — see [trigger-actions](trigger-actions.md)) through the same `ActionExecutorRegistry`. None carries spawn logic of its own — all pass on parameters.

---

## 2. Event YAML schema

```yaml
# _vance/events/github-pr.yaml

description: "GitHub PR webhook → pr-review workflow"

# Action variant: exactly one of recipe: / script: / workflow:
workflow: pr-review                # workflow name (cascade: project → _tenant)

enabled: true                      # default true; false → 404 (existence not leaked)

methods: [POST]                    # allowed HTTP methods, default: GET + POST. Only GET and POST are allowed in v1
auth:                              # MANDATORY — exactly one of the three
  tokenSetting: events.github.token  # setting cascade key — or:
  # token: hunter2                 # ...inline literal (test-friendly) — or:
  # public: true                   # ...explicitly open (IoT push, CI hook without header control)

params:                            # static params, merged into the action run; POST body additionally lands under params.payload
  source: "github"

runAs: ci-bot                      # optional; default: createdBy of the event doc
async: false                       # only for script:; default script=false, spawn=true
outputToAgents: true               # default: false if runAs is set, otherwise true — see §8b
tags: [ci, github]
from: github/push                  # optional, information only: from which catalog trigger the event was made (§2a)
```

### 2a. Event from a catalog trigger

The service catalog (`_vance/service-catalog/<name>.yaml`, `workflows.md` §3.3) describes under `triggers:` templates for events
(`mode: webhook`) and schedulers (`mode: poll`). `POST /brain/{tenant}/project/{project}/workflow-triggers` with
`{service, trigger, workflow, name?, inputs?}` (project WRITE; `inputs` = what the trigger queries, `workflows.md` §3.2a) turns a webhook template into an **ordinary** `_vance/events/<name>.yaml`:
the template (`event:`, e.g. signature and idempotency header) plus `workflow:` and `from: <service>/<trigger>`. Without `auth` in the
template the event gets `tokenSetting: events.<name>.token`. The event is validated by the loader like any other; an existing
name is not overwritten (409). The answer names the path of the URL and the setting under which the secret has to be
stored. **Registration with the provider.** If the trigger has `subscribe:`, the server calls the tool **before** the document is written: with the
public URL (`vance.web.public-base-url`, if missing → 409) and an **own secret** per event (32 random bytes, hex), which lies as a
PASSWORD setting `events.<name>.secret` in the project — the template then points there, not to a shared key. The ID of the
registration (`idFrom`) stands in the event under `subscription:`. If the registration fails, no event is created; if writing fails afterwards,
the registration is withdrawn (`unsubscribe`), otherwise the provider would keep calling. The answer then carries `subscribed: true` and no
`secretSetting` — there is nothing to enter by hand.

**Deleting:** `DELETE …/workflow-triggers/{event}` first unregisters at the provider (`unsubscribe` with `${subscription}`), then the
document is deleted. If the registration cannot be removed, the event stays (502); `?force=true` deletes anyway. **Whoever deletes the
document directly leaves the registration behind at the provider** — the editor must go this way.

**Poll triggers** (`mode: poll`) make no event, but a workflow with a loop and a scheduler (`workflows.md` §3.2a "Polling"); the answer carries
`mode: poll`, the path of the scheduler and the name of the workflow (`workflow`). `workflow:` in the request is optional for it — if it names an
existing workflow, the new one calls it per entry. Deleting via the same `DELETE` removes scheduler and state; the workflow stays.

**`from:` controls nothing at runtime** — the editor can use it to show that the template has changed.

**Mandatory field (action variant):** exactly one of `recipe:`, `script:`, `workflow:` — disjunction analogous to scheduler. The recipe variant spawns a ThinkProcess (with an `initialMessage?` field); the script variant executes a JS document/workspace script in the `TRIGGER_SCOPED` sandbox; the workflow variant starts a Magrathea workflow run. Schema details: [trigger-actions §3](trigger-actions.md).

Everything else has sensible defaults (`enabled: true`, `methods: [GET, POST]`, no auth, no params).

**Mutually exclusive:** `auth.token:` and `auth.tokenSetting:` must not both be set.

**Method whitelist:** only `GET` and `POST` in v1. `PUT`/`DELETE` are rejected in the loader — they semantically have no role in a one-shot trigger.

---

### 2b. Plain webhook via REST

An event without a catalog that starts a workflow is created by the web UI (workflow editor, [workflows](workflows.md) §13.1) via the admin REST:

- `POST /brain/{tenant}/project/{project}/events` with `{ workflow, name?, description? }` (project **ADMIN**, like writing a scheduler — the event runs under its author). The server writes an ordinary `_vance/events/<name>.yaml` (`workflow:`, `methods: [POST]`, `auth.tokenSetting: events.<name>.token`), generates a bearer token (32 random bytes, hex) and stores it as a **`PASSWORD` setting** `events.<name>.token` in the project. The answer (`201`) carries `urlPath`, `tokenSetting` and the **token in plain text — only this one time**; the document names only the setting key, never the value. Errors: `400` (no workflow, invalid name — lowercase letters, digits, `-`, `_`, `.`, at most 64 characters), `409` (event exists). If writing the document fails, the token is removed again.
- `DELETE /brain/{tenant}/project/{project}/events/{name}` (project ADMIN) deletes an event of the project and the token setting, **provided** it is called `events.<name>.token` (a key shared by several events stays). An event that is registered with the service (`subscription:`) is rejected with `409` — it goes via `DELETE …/workflow-triggers/{event}` (§2a), so that the service is unregistered.

An open event (`auth.public`) or a signature is not offered: that is manual work in the YAML.

## 3. REST endpoint

```
GET  /brain/{tenant}/event/{project}/{event}                      → 200 EventTriggerResponse
POST /brain/{tenant}/event/{project}/{event}                      → 200 EventTriggerResponse
       Headers (optional): Authorization: Bearer <token>
       Body (POST, optional): application/json or application/x-www-form-urlencoded
```

### 3.1 Routing: the trigger goes where the project is

An event spawns work on the lane of the project, so it must run where the project is held. Flow on the pod that accepts the HTTP call:

1. Resolve the event, check `enabled`, check method, **check bearer token**.
2. `ProjectLocator.locate(autoStart=true)` — **blocking** until the project is up (workspace taken over or created empty, engines started, status `RUNNING`).
3. If another pod holds the lease, the trigger goes there (`UrsaEventForwarder`).

**The order is part of the guarantee:** an unknown event name or a wrong token must **not** start up a project — otherwise the endpoint becomes a way to make foreign clusters work.

**Cold start is intentional.** An event trigger is reactive and therefore **no** reason to hold a project permanently on a pod (see cluster-project-management.md §2.1). The first trigger after a restart pays the start, every further one finds the project up. The alternative would be to bind every project with a webhook to a pod year-round.

**Exactly one hop**, enforced via the header `X-Vance-Event-Forwarded` — otherwise a lease that changes owner mid-flight could let the request commute between two pods.

**The marker alone proves nothing, and therefore it does not suffice.** This route is JWT-free and never runs through the `InternalAccessFilter`, so the internal token is checked nowhere on `/brain/**` — an arbitrary caller could set the header and thereby skip the owner resolution, i.e. put work on a lane that does not exist on this pod. The hop must therefore identify itself with the shared secret (`X-Vance-Internal-Token`, constant-time via `MessageDigest.isEqual` in `UrsaEventForwarder.isTrustedHop`).

An **unproven** marker is **ignored and logged (WARN)**, not rejected: the request then continues through the normal owner resolution. This gradation is safe — a pod that is itself the owner finds itself and works locally —, whereas a 4xx would let a real forwarding fail on a wrongly set secret. Forwarding goes to the **public** endpoint with the original token: the target pod authenticates itself instead of trusting the hop, and a `401` from the owner stays a `401`. If the owner does not answer, that is a `502` — continuing locally would put the work on the wrong lane. If, on the other hand, the *placing* already fails, the trigger continues locally (fail-open), as before the introduction of routing.

**Not routed** are `triggerAdmin` and the `event_fire` tool: they run from a process context that already sits in the project anyway.

Response shape:

```json
{
  "event": "github-pr",
  "workflowName": "pr-review",
  "workflowRunId": "a3f9c1d2"
}
```

### Error codes

| Status | Meaning |
|---|---|
| `200` | Action dispatched. For workflow action `workflowRunId` in the body; for recipe action the process id under the same field (historical name); for a synchronous script action the return value under `output` (scalar/array under `output.value`, object as itself — the same convention as in the workflow layer). With `async: true` neither one. |
| `401` | Event demands bearer auth, no/wrong token sent. |
| `404` | Event does not exist, is `enabled: false`, lies above the tenant's count quota (§5.3a-bis), or is the wrong method (see below). |
| `405` | Event exists, but does not accept the HTTP method. |
| `415` | POST body is neither `application/json` nor `application/x-www-form-urlencoded`. |
| `400` | POST body is not parseable JSON. |
| `429` | Too many asynchronous script events are already running (§3.2). |
| `502` | Workflow spawn failed (e.g. workflow YAML missing, required param empty). |
| `503` | Magrathea is deactivated (`vance.services.magrathea=false`), or `auth.tokenSetting:` references an empty setting (misconfig). |

**Existence leakage:** disabled events explicitly deliver `404`, not `403` — so that an attacker cannot derive from the response code that the event name exists. A bearer mismatch delivers `401`, because that points the caller to the existence; that is acceptable, because bearer auth is opt-in anyway.

### 3.2 Upper bound for asynchronous script events (`429`)

`vance.events.async.max-concurrent` (default **32**, `0` = off) limits how many `async: true` script events may run at the same time. If no slot is free, the endpoint answers **429** and the call is not accepted.

The reason is the combination of three properties of this route: no JWT, no rate limit, and with `async: true` an immediate answer. As long as the script still ran on the request thread, the servlet pool was an implicit ceiling; answering immediately removed it. `timeoutSeconds` limits how *long* a run takes, never **how many** there are — an `auth.public: true` script event with `async: true` would otherwise let a caller start work as fast as they can open connections.

**Rejected instead of queued:** whoever hears "not right now" can try again; whoever is silently put into a queue cannot distinguish an accepted run from a discarded one.

**A throttled trigger writes *no* log document.** A document per rejection would turn the brake into an amplifier — the same consideration as with `404` (§8a). The throttling is visible via the metric (`vance.ursaevents.triggers`, `outcome=throttled`) and a WARN line.

`0` is the documented emergency exit for a deployment that puts its own limiter in front; the boot then logs a WARN line, so that the decision stands in the log.

### Authentication bypass in the `BrainAccessFilter`

The event endpoint is the only `/brain/...` route outside the JWT mint that may be reached without a JWT. The bypass is narrowly delimited in the `BrainAccessFilter` by the regex `^/brain/[^/]+/event/[^/]+/[^/]+/?$`; all other `/brain/{tenant}/event/...` paths continue to run through the normal JWT check. The actual auth logic lies in the `UrsaEventService` and decides per event whether a bearer token is expected.

---

## 4. Payload handling

If a POST carries a JSON body, it is merged **as a whole** under the key `payload` into the workflow params:

```yaml
# Event doc:
params:
  source: "github"
```

```json
// POST body:
{ "pr_url": "https://github.com/x/y/pull/42", "branch": "main" }
```

Results in the `start()` call:

```java
workflowService.start(tenantId, projectId, "pr-review",
    Map.of(
      "source", "github",
      "payload", Map.of("pr_url", "...", "branch", "main")
    ),
    runAs);
```

The workflow pulls its expected fields out of `params.payload.<key>`. This form is chosen deliberately:

1. No unpacking schema, no mapping in the event YAML — events stay thin.
2. Static `params:` from the YAML do not collide with the caller payload, because the latter sits under a key of its own.
3. Workflows can treat the `payload` block as an opaque blob (e.g. pass it on to an `agent_task`) or pull out fields selectively.

GET calls have no body — `params.payload` is then missing; static params still arrive.

---

## 5. Auth mode

### 5.1 Inline literal

```yaml
auth:
  token: hunter2
```

Test-friendly, but plain text in the YAML — only for dev/demos. If the event doc is distributed or exported via kit, the token travels with it.

### 5.2 Setting cascade

```yaml
auth:
  tokenSetting: events.github.token
```

The `UrsaEventService` resolves the token via the setting cascade (project setting > `_tenant` setting > empty): first as a **password setting** decrypted (`getDecryptedPasswordCascade`), then as plain text (`getStringValueCascade`) — the same order as with the signature secret (§5.3a). A token stored as `PASSWORD` is thereby usable; the server creates it that way (§2b). If the setting is missing or empty, the endpoint answers with `503` (misconfig). Recommended for productive events: maintain the setting in the setting editor, the event YAML contains only the reference key.

### 5.3 Constant-time comparison

The token comparison uses `MessageDigest.isEqual(...)` — no string comparison via `.equals()`. Thereby the answer latency does not depend on the token prefix (no timing side channel on the token content).

### 5.3a Provider signature (`auth.signature`)

Providers like GitHub or Stripe send no bearer token, but sign the body. This is the **fourth** kind of
authentication (next to `token`, `tokenSetting`, `public: true`; exactly one, otherwise load error):

```yaml
auth:
  signature:
    header: X-Hub-Signature-256            # mandatory — the header with the signature
    secretSetting: webhook.github.secret   # mandatory — setting key of the shared secret (cascade project → _tenant)
    prefix: "sha256="                      # optional — text before the signature in the header value
    encoding: hex                          # hex (default) | base64
    timestampHeader: X-Webhook-Timestamp   # optional — replay protection, see below
    toleranceSeconds: 300                  # default 300
    signedText: "{timestamp}.{body}"       # optional — what the HMAC runs over, see below
```

- **HMAC-SHA256 over the received body bytes** is checked (not over the parsed and rewritten JSON),
  in constant-time comparison. The secret is read as a password setting, alternatively as a normal one.
- **What is signed (`signedText`):** a template with two placeholders, `{body}` (the received bytes) and `{timestamp}` (the value of the
  `timestampHeader`). Without it `{body}` applies (GitHub), with `timestampHeader` `{timestamp}.{body}` (Stripe). Slack signs
  `v0:{timestamp}:{body}` and sends `v0=<hex>` in `X-Slack-Signature` — that is no special treatment, but this template:
  ```yaml
  auth:
    signature:
      header: X-Slack-Signature
      secretSetting: webhook.slack.secret
      prefix: "v0="
      timestampHeader: X-Slack-Request-Timestamp
      signedText: "v0:{timestamp}:{body}"
  ```
  `{body}` is mandatory, `{timestamp}` needs the `timestampHeader`, any other `{…}` is a load error. The body goes in as **bytes**,
  never via a string — even a body without valid UTF-8 is checked; the timestamp as the provider wrote it.
- **Replay protection:** with `timestampHeader` a request is rejected whose timestamp is further than `toleranceSeconds` from now —
  an intercepted request cannot be sent again later. Without `timestampHeader` a replay is not prevented (many providers sign that way;
  for that there is `idempotencyHeader`, §5.3c).
- **Form bodies** (`application/x-www-form-urlencoded`, e.g. Slack slash commands and interactions, Twilio) are decoded into a map
  and lie under `params.payload`; a repeated name becomes a list. The signature is checked over the raw bytes (`signedText`), the
  decoding changes nothing about that. The acknowledgment within three seconds is given by `reply:` (§5.3e).
- If the secret is missing in the setting, the event answers `503` (misconfigured) — **never** open. Every rejection answers `401`
  without a reason; the reason (`signature does not match`, `timestamp is more than … s from now`, …) stands in the trigger log.
- A forwarded intermediate station (§3.1) does not check the signature again: the pod that received the request checked it against the
  original bytes, and the hop proves itself via the internal token.

### 5.3a-bis Number of active events (`ursa.quota.event.maxActive`)

How many events a project may have active at the same time is limited by the tenant via `ursa.quota.event.maxActive` in `_tenant` (setting form `ursa-quota`; empty or `0` = unlimited). The rate limit (§5.3b) limits how often **one** event fires; the count limits how many there are — together the maximum load.

An event above the limit keeps `enabled: true`, but answers like a disabled one with `404` (outcome `over_quota`): the oldest stay active, the document is never changed. Events inherited from the tenant do not count. Details: [trigger-actions §10](trigger-actions.md).

### 5.3b Rate limit

The event endpoint has no JWT; without a limit the caller determines how fast runs arise. Every event therefore has a
**token bucket**: up to `perMinute` calls at once, afterwards it refills at this rate. It is set per event
(`rateLimit: { perMinute: 60 }`) or for all without a setting of their own via `vance.events.rate-limit-per-minute` (default `120`);
`0` switches it off. A call above it gets `429` with `Retry-After`; it creates **no** trigger log document (otherwise the
defense would be an amplifier). Counting happens **after** authentication and under the normalized event name (upper/lower case of the URL does not change the bucket):
so foreign traffic cannot use up the budget of the real deliveries. Rejected calls (wrong token, wrong signature) draw from
a **separate** bucket of the same size; if that is empty, they answer `429` instead of `401` and create no trigger log document.
**Two places, one exact limit.** Counting happens on the pod that accepts the request — that protects this pod and saves the
forwarding (§3.1) —, and **once more on the owner pod** of the project to which the request is passed on. A project has
exactly one owner, so the limit there is **exact per event**, no matter over how many pods the requests came in; without Redis or any
other infrastructure. A `429` from the owner passes through to the caller with **its** `Retry-After`. Per pod it stays only where there
is no owner: an event that goes by URL to the homeless `_tenant` project (or an event whose project could not be placed)
runs on the accepting pod, and there its bucket counts. A limit that must hold across pods there too belongs in the gateway.

**Rejection is immediate, nothing is held.** A call above the limit is not delayed or queued: it gets
`429 Too Many Requests` with `Retry-After` (seconds, RFC 6585 / RFC 9110) and the connection is free. The same applies to a
delivery that is currently running (`409`), and to a request that is too large (`413`). The buckets themselves stay small: a bucket that has not been used
for five minutes is full again anyway and is forgotten, and the number is bounded above.

### 5.3e Fixed answer (`reply:`)

A provider sometimes expects a specific acknowledgment, not the standard answer (`{event, workflowName, workflowRunId}`):
Slack wants for a slash command within three seconds a 200 with text or JSON. `reply:` replaces the answer, **the action
starts unchanged**.

```yaml
reply:
  status: 200            # 200 to 299, default 200
  contentType: text/plain  # default: application/json for map/list, otherwise text/plain
  body: "Working on it"   # text, or map/list (as JSON); without body: empty answer
```

Only for recipe and workflow events; a script answers with its own `output` (the loader rejects `reply:` there). The status
is restricted to 2xx, because an error response asks the provider to repeat the delivery. The answer is formed on the
accepting pod (static configuration that every pod sees), also for forwarded and for repeated deliveries.
It is fixed: a result of the workflow cannot be inserted (that would need a reply step, see
`planning/integrations-catalog-trigger.md` §5).

### 5.3d Size of the request

What a caller sends is read only up to `vance.events.max-body-bytes` (default 1 MiB). A **declared** length above it is answered with
`413`, **without** reading a byte; a body that is longer than declared (or names no length at all) is aborted at the limit.
Without that an anonymous caller determines how much memory a request occupies. `0` lifts the limit.

### 5.3c Idempotency (`idempotencyHeader`)

Providers repeat a delivery on timeout or non-2xx. If the event names the header with the delivery id
(`idempotencyHeader: X-GitHub-Delivery`), an already answered delivery is answered **with the first answer** instead of
starting a second run; one that is still running gets `409`. If the first attempt failed, the id is forgotten,
and the repetition is a fresh attempt. **On the accepting and on the owner pod, remembered only for a limited time** (`vance.events.idempotency-ttl`, default ten
minutes). The accepting pod passes the delivery id on in the internal header `X-Vance-Event-Delivery` (the provider's headers do not
travel along; the internal one is read only on a trusted hop), and the owner — the one pod on which the project runs — recognizes
the repetition even if it came in via a different accepting pod; its answer goes back, and the first pod remembers it. This
covers the usual repetition seconds later, but promises no exactly-once: a repetition after the time has expired or after a restart
of the owner runs again.

**The store cannot fill up, not even through ever new ids.** The cache has three limits, none of which a caller determines:
the lifetime, at most 10,000 entries and **soft references** (under memory pressure the JVM may discard entries beforehand). A
flood of new ids can displace old ones — an old delivery that then comes once more runs again —, but it does not fill the heap. The
id itself is limited to 256 characters (longer → `400`), otherwise it would be memory that the caller lets us hold. An id is noted only
**after** authentication (bearer, signature or deliberately open event) and the rate limit, so an unauthorized party cannot create any.

### 5.4 No auth block = public

Events without `auth:` are reachable without a token. That is legitimate for trivial health pings or purely internal endpoints — the operator decides deliberately.

---

## 6. Cascade resolution

Identical to scheduler and Ursahooks: an event doc can be overridden per project, otherwise the tenant default version from `_vance/events/<name>.yaml` is used. The resource layer (classpath under `vance-defaults/`) is **not** supported for events — event configs carry tenant/project-specific secrets, a classpath layer would be a security footgun.

```
GET  /brain/acme/event/p1/github-pr
  UrsaEventLoader.load("acme", "p1", "github-pr")
    1. _vance/events/github-pr.yaml in project p1 ?
    2. _vance/events/github-pr.yaml in the _tenant project of acme ?
    3. otherwise → Optional.empty() → 404
```

---

## 7. Relation to workflows

An event spawns a workflow run — not a ThinkSession and not directly a recipe. Thereby:

- The audit trail lies in the workflow journal (`magrathea_journal`), not in a separate event log.
- Bounds, tools, allowedTools, cancel — everything from the workflow spec.
- One-shot vs. long-running is decided by the workflow, not the event. A single event call can start a 7-day workflow — the HTTP answer says only "the run was registered", not "the run is finished".

If a caller needs a "sync workflow" (an immediate answer), that belongs in the workflow itself (terminal task with result mapping into another system), not in the event. Events stay fire-and-forget.

---

## 8. What events are not (v1)

- **No rate limit, no throttling.** Whoever knows the token can escalate. Operator responsibility — and typically OK for webhook sources, because the triggering system controls frequency itself.
- **No signature validation à la GitHub `X-Hub-Signature-256`.** A bearer token suffices in v1. For provider-specific signatures a dedicated webhook receiver is the better place than the generic event endpoint.
- **No replay protection.** Tokens are static, no nonce tracking.
- **No output collection for spawns.** For recipe and workflow actions the caller gets the spawned id (workflow run id / process id) and has to poll himself if he needs the result — for workflows via `GET /brain/{tenant}/project/{project}/workflows/runs/{runId}`, for processes via `GET .../processes/{id}`. Synchronous script actions are excepted: they deliver their return value directly under `output`.
- **No async/SSE variant.** The connection closes after `200`.
- **No STARTED/COMPLETED lifecycle log like with the scheduler.** Events are sync — auth + spawn submission in milliseconds. What arises as a sync outcome (success / unauthorized / disabled / spawn_failed / …) is materialized per trigger as a markdown document under `_vance/logs/events/<name>/…` (see §8a); the *run* telemetry (workflow journal, process lifecycle) stays in the respectively responsible subsystem.

If one of these points comes up: stop, extend the spec, then implement. Do not add ad hoc.

---

## 8a. Trigger log documents

Every trigger — webhook or admin test — leaves a **markdown document per call** under

```
_vance/logs/events/<eventName>/<isoStamp>-<correlationId>.md
```

in the firing project. A mirror of the [scheduler log documents](scheduler.md#9a-scheduler-log-documents) — the LLM finds both via `document_list`/`document_read`, no additional tool needed.

### Content

YAML front matter + markdown body with a fixed field list. Example:

```markdown
---
kind: ursa-event-log
event: github-pr
correlationId: evt_550e8400-…
source: public        # public (webhook) | admin (UI test)
httpMethod: POST
runAs: user_alice
firedAt: 2026-06-09T08:15:00Z
durationMs: 42
outcome: success      # success | disabled | method_not_allowed | unauthorized
                      # | auth_misconfigured | magrathea_unavailable
                      # | spawn_failed | bad_payload | permission_denied
targetName: review-pr   # recipe / workflow / script:<path>
spawnedId: run_xyz
---

# Event 'github-pr' — evt_550e…

- **Fired:** 2026-06-09T08:15:00Z (public POST)
- **Outcome:** success (42 ms)
- **RunAs:** user_alice
- **Target:** review-pr
- **Spawned:** run_xyz
```

### Write pattern

Unlike with the scheduler: **a single** document per trigger (no `outcome: pending` mid-flight). Events are sync — resolve + auth + spawn submit take milliseconds, the outcome is fixed at return and is written once via `UrsaEventLogService.record(...)` in a `finally` block from `UrsaEventService.trigger`/`triggerAdmin`. Async telemetry of the spawned workflow or recipe run lands on its own surface (workflow journal or process lifecycle).

### What is NOT logged

- **`not_found` triggers** (event name does not exist): no document. Otherwise arbitrary webhook spam with `/brain/{tenant}/{project}/events/<random>` could litter the document layer.
- **Payload body**: only size (`payloadSizeBytes`, as soon as it lands at the method) and content type. Bodies are deliberately not persisted — webhook payloads often contain secrets/PII; the document is a diagnostic feed, not a forensic archive.

### TTL

`DocumentDocument.expiresAt` with MongoDB TTL. Per-tenant/project override via setting `events.log.retentionDays`, resolution per write (project → `_tenant` → `application.yml` default under `vance.events.log.retention-days`, default **7**). The same tri-state mechanics as with the scheduler ([scheduler.md §9a](scheduler.md#9a-scheduler-log-documents)):

| Value | Meaning |
|---|---|
| `> 0` | Retention in days, clamped to `<= 365`. |
| `0` | **Infinite** — the document is written, `expiresAt` stays `null`, Mongo does not clean up. |
| `< 0` | **Disabled** — no document write; metrics continue to count. |

---

## 8b. Agent tools for events

Five tools in the `events` toolset, mirror the `scheduler` set:

| Tool | Label | Effect |
|---|---|---|
| `event_list` | `read-only, events` | All events in project scope (project-local + cascade-resolved from `_tenant`), sorted by name. |
| `event_get(name)` | `read-only, events` | Complete YAML + shaped metadata. Resolves via the `project → _tenant` cascade. |
| `event_set(name, yaml)` | `write, events` | Upsert: validates YAML with the same loader that the webhook trigger uses, creates the document or replaces it (the previous state is auto-archived by the document layer). Cascade tenant entries are shadowed, not modified — the write creates a project-local override. The answer carries `created: true|false`. **No** lockMode gate like with the scheduler — the `auth.tokenSetting:` cascade is the actual protection layer, and settings are not writable via this tool. |
| `event_delete(name)` | `write, events` | Hard delete of the **project-local** copy; a cascade-resolved tenant entry of the same name stays untouched (analogous to `scheduler_delete`). The answer carries `deleted: true|false`. |
| `event_fire(name, payload?)` | `admin, events` | Calls the event from the current project scope — **without a bearer token check**, because the engine is already trustworthy through the tenant/project gate. Exactly like the UI test trigger the path goes via `UrsaEventService.triggerAdmin`, the log document carries `source: admin` accordingly. For a synchronous script the return value comes back under `output`, provided `outputToAgents` allows it — thereby an event is for an agent an ordinary function call and not only a testing tool. |

| Parameter | Required | Description |
|---|---|---|
| `name` | ✓ | Event name (without `.yaml` suffix). |
| `payload` | – | Optional JSON object; lands in the workflow/recipe under `params.payload`. |

**`event_fire` response:** `correlationId`, `logPath` (pointing at the written log document), `targetName` (recipe/workflow/`script:<path>`), `spawnedId` (process or workflowRunId) and — for a synchronous script with allowed visibility — `output`. The output is capped at 4000 characters; if cut, it carries `truncated: true` and `totalChars`, so that the model does not mistake a capped answer for a complete one. On failure the tool throws a `ToolException` with the server reason (`not_found`, `disabled`, `magrathea_unavailable`, `spawn_failed`, …); the log document was written anyway (exception `not_found` — skip log as in §8a).

It thereby mirrors `scheduler_fire` from [scheduler.md §9](scheduler.md#9-agent-tools): the agent can trigger an event on its own, immediately inspect the result via `document_read(path = logPath)` and report in the chat whether the configuration holds.

**`outputToAgents` — who may see the result.** `event_fire` skips the bearer check; the caller has therefore not identified themselves. As long as the event runs under its own identity, that is without consequence — it delivers data that an agent in the same project would get anyway. As soon as `runAs:` assumes a **foreign** identity, it is a boundary crossing, and the output is withheld by default; `outputToAgents: true` explicitly releases it.

**The same rule applies on the *unauthenticated* webhook path** (`auth.public: true`, i.e. `!requiresAuth`): there too the HTTP answer carries the output only if `outputToAgents` releases it — otherwise `output: null` comes back. The criterion is both times the same and it is not the channel, but the missing identification: `auth.public: true` **plus** `runAs:` is exactly the `event_fire` constellation on the webhook surface. Withholding the output from the agent in the project and at the same time giving it as the return value of a privileged script to an **anonymous** caller would have turned the control exactly upside down.

The **authenticated** webhook is unaffected by this and always gets the output — it has identified itself, and that is the whole difference.

Withheld also means **withheld in the log document** (`output: [withheld — outputToAgents: false]`): the log lies in the document layer of the project, its audience is therefore the same agent. If the value stood there, the block would be pure decoration.

The older gate `$meta.privileged` answers a different question — *who may write such documents*, not *who may call them*. `outputToAgents` is the second half and does not replace it.

---

## 9. Modules / code

| Layer | Class | Responsibility |
|---|---|---|
| `vance-api/ursaevents` | `EventDto`, `EventTriggerResponse`, `EventSource` | Wire contract. `authConfigured`/`authType` for the UI without secret leak. |
| `vance-shared/ursaevents` | `UrsaEventLoader`, `ResolvedUrsaEvent`, `UrsaEventParseException` | YAML parsing, cascade lookup, validation. No auth logic, no HTTP. |
| `vance-brain/ursaeventtrigger` | `UrsaEventService`, `UrsaEventController`, `UrsaEventLogService` | REST endpoint, bearer check, workflow spawn delegation. `UrsaEventLogService` writes one markdown document per trigger under `_vance/logs/events/…` (§8a). |
| `vance-brain/tools/ursaevent` | `UrsaEventListTool`/`GetTool`/`SetTool`/`DeleteTool` (`event_list`/`get`/`set`/`delete`), `UrsaEventFireTool` (`event_fire`) | Agent tools: the CRUD set mirrors scheduler/hook (upsert via `event_set`, cascade-resolved read), plus `event_fire` for end-to-end verification. Mutations write/delete the YAML documents under `_vance/events/`; `event_fire` routes via `triggerAdmin` (no bearer), see §8b. |
| `vance-brain/access` | `BrainAccessFilter` (`EVENT_TRIGGER_PATH` bypass) | JWT-free path. |

The `UrsaEventService` has `ObjectProvider<MagratheaWorkflowService>` — if Magrathea is switched off by feature flag, the service delivers `503` and spawning does not happen.

Package naming: `vance-brain/events/` has long been reserved for the S2C notification pipeline (WebSocket push); the external trigger classes therefore lie under `vance-brain/ursaeventtrigger/`, to separate the two subsystems clearly.

---

## 10. Example setup

### 10.1 GitHub PR webhook

```yaml
# _vance/events/github-pr.yaml
description: "GitHub PR hook → pr-review"
workflow: pr-review
methods: [POST]
auth:
  tokenSetting: events.github.token
runAs: ci-bot
```

```bash
# Setting in the project:
vance settings:set events.github.token=<your-token>

# GitHub repository → Settings → Webhooks → Add webhook:
URL:           https://brain.example.com/brain/acme/event/p1/github-pr
Content type:  application/json
Secret:        <your-token>          # GitHub sends it in the X-Hub-Signature header,
                                     # we accept the Authorization header instead —
                                     # GitHub-specific signature is not implemented in this variant;
                                     # see §5.3a for `auth.signature`.
```

### 10.2 IoT sensor push

```yaml
# _vance/events/sensor-alert.yaml
description: "IoT sensor threshold exceeded"
workflow: sensor-triage
methods: [POST]
auth:
  tokenSetting: events.sensor.token
```

```bash
curl -X POST \
  -H "Authorization: Bearer $SENSOR_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"sensor": "kitchen-temp", "value": 47.3, "unit": "C"}' \
  https://brain.example.com/brain/acme/event/home/sensor-alert
```

The `sensor-triage` workflow reads `params.payload.sensor`, `params.payload.value`, … and decides.

### 10.3 Manual trigger

```bash
# Health ping, no auth:
curl https://brain.example.com/brain/acme/event/p1/healthcheck
```

```yaml
# _vance/events/healthcheck.yaml
description: "Lightweight health workflow"
workflow: health-ping
```
