# Vancetope — Lease System (Resource Leases)

> **State in Vancepire:** There is exactly one server process and no admin shell. Pod-bound holders, forwarding between pods and `lease` commands describe Vancetope; the lease surface in Insights does exist.

> The binding product reference for the limited, fair sharing of scarce
> resources across all tenants. Planning + design history:
> [`../planning/archive/lease-system.md`](../planning/archive/lease-system.md).
> Implementation docs (AI view): `readme/lease-system.md`.
> See also: [settings-system](settings-system.md) (scope cascade),
> [server-tools](server-tools.md) (`mcp_server` tools, `lease` parameter),
> [mcp-tool-routing](mcp-tool-routing.md), damogran-system

---

## 1. What the system is — and what not

A **lease** is a slot on a logical resource
(`tex2pdf` compilation, browser session of an MCP server,
workspace compose run). Simultaneous use is limited via **four
quota levels** that stack as a funnel:

| Level | Scope |
|---|---|
| `global` | across all tenants — the ceiling of the resource |
| `tenant` | per tenant — fairness **on** the resource |
| `project` | per project — fairness **within** the tenant |
| `user` | per user — e.g. exactly one active browser session |

An acquisition must get a free slot on **every configured level** (check order narrow → wide: user → project → tenant → global); levels without a cap are pass-through. `cap: 1` yields an exclusive lease.

**What it is not:**

- **No deployment topology.** The levels are quota scopes on
  logical resources. How often a resource is physically deployed
  is irrelevant — k8s regulates the node, the lease system regulates
  admission.
- **No access control.** The lease is a voluntary agreement
  among cooperative consumers. Whoever may write the consumer config
  can switch the lease off or bypass it — accepted. Protection against
  abuse is provided by the resource itself (rate limit, 429) and k8s.

**Multi-pod:** the brain is multi-pod-capable; all lease state lies in
MongoDB (`resource_lease_counters`, `resource_lease_holders`).
In-memory locks cover one pod and do not suffice here.

## 2. Lease definitions — config documents

**Nothing about the lease is hard-coded in the consumer.** A
lease definition is a YAML document at the path
`_vance/config/lease/<name>.yaml`:

```yaml
name: tex                 # must match the file name
resource: tex2pdf         # counter key (default: name)
levels:
  global: 6
  tenant: 3
  project: 1
  user: 1                 # all four optional; none = NOOP lease
ttlSeconds: 120
waitMs: 10000
```

**Four layers**, resolved field by field (not first-document-wins):

1. **classpath** — `vance-defaults/_vance/config/lease/<name>.yaml`
   (add-on defaults, e.g. tex add-on)
2. **system** — tenant `_vance`, project `_tenant` (operator overrule)
3. **tenant** — tenant of the holder, project `_tenant`
4. **project** — tenant + project of the holder

**Field ownership** (the most specific permitted layer wins):

| Field | permitted layers |
|---|---|
| `levels.global` | classpath → system — a tenant cannot raise the ceiling of all; entries of deeper layers are ignored |
| `resource` | classpath → system → tenant — a project does not accidentally land on a counter of its own |
| `levels.tenant` | classpath → system → tenant |
| `levels.project`, `levels.user`, `ttlSeconds`, `waitMs` | all four |

The merged definition is cached per `(tenant, project, name)` and
invalidated via the document change event chain (local and cross-pod;
system layer writes drop the name everywhere).

**Fail-closed on broken config:** a layer that is not readable
(store error) or does not parse (broken YAML, non-numeric value,
cap < 1) makes the load fail with `LEASE_UNAVAILABLE` — and nothing is
cached. A silently skipped layer might carry exactly
the cap that protects the resource. Caps are ≥ 1 (`cap: 0` would
not lock, but create the counter on the first acquire); whoever wants to switch a
resource off says so at the consumer (`tex.lease: none`).
Lease names are path segments and follow `[A-Za-z0-9][A-Za-z0-9_-]{0,63}`.

**Consumer referencing** — two forms:

1. **Name reference** — the consumer config names only the name:
   tex: setting `tex.lease` (`none`/empty = no lease, default `tex`);
   `mcp_server` tool config: parameter `lease: browser`. Same name =
   shared funnel.
2. **Inline definition** — MCP configs may carry a lease config inline
   (`lease: { name: …, levels: { … } }`); inline means: no layers, no
   merge. `name` is mandatory. Because the tool config is usually
   project-writable, the same field ownership applies to inline as to
   the project layer: only `levels.project`, `levels.user`, `ttlSeconds`,
   `waitMs`. `resource`, `levels.global` and `levels.tenant` are
   rejected, and the counter lies on a project-private resource
   (`mcp-inline:<tenant>/<project>/<name>`) — otherwise a project could with
   `resource: tex2pdf` and a high `global` ceiling occupy the shared funnel
   of all tenants. Shared ceilings belong in a name reference.

## 3. Consumer contract

```java
Lease lease = resourceLeaseService.acquire(LeaseRequest.builder()
        .type("tex")                  // handler type, set by the consumer code
        .lease("tex")                 // name reference (or .inline(def))
        .tenantId(t).projectId(p).userId(u)
        .holderRef(processId)         // consumer-specific
        .pod(clusterService.selfPodId())
        .podBound(true)              // does the resource die with the pod?
        .build());                    // LeaseBusyException / LeaseUnavailableException

lease.updatePayload(Map.of("jobId", jobId));  // often known only after acquire
lease.check();                                 // EVERY usage step
lease.release();                               // try-with / idempotent
```

- **`acquire`** waits up to `waitMs` (poll with jitter — waiting pods
  must not run on the counter in lockstep), then a typed
  error `LEASE_BUSY` with a diagnosis (resource, level, occupancy). Never
  block without limit — the call runs on a lane. Fail-closed: if
  Mongo is not reachable → `LEASE_UNAVAILABLE`, the resource is not
  used unprotected. A type without a registered handler is rejected
  (the reaper must be able to dispatch later).
- **`check()` — check-at-use:** call at **every usage step**.
  Throws `LEASE_LOST` if the lease was lost (idle reap/pod reap),
  and at the same time acts as a touch: `lastSeenAt = now` — the TTL clock
  runs from the last use, not from the acquisition. No
  background heartbeat timers.
- **TTL invariant per consumer:** TTL > longest section between
  two `check()` calls. A poll loop keeps its lease alive through its
  own polling.
- **NOOP path:** no lease referenced or no caps configured →
  `acquire` delivers `Lease.NOOP` without any Mongo traffic.

## 4. Storage model (MongoDB)

**`resource_lease_counters`** — one doc per `(resource, level, scope)`,
`_id = <resource>|<level>|<scope>`; the user scope is `tenant/user`
(cross-project — "one browser session per user" does not
multiply with the number of projects). Acquisition is an atomic
conditional update **without** upsert: if the filter `count < cap` hits, it is
incremented; if it does not hit, the level is full — unless the doc
does not exist yet. Then a pure `_id` upsert creates it with `count: 0`
and the conditional update runs a second time. An upsert *inside* the
conditional update would be wrong: on simultaneous first use
the insert of the loser collides with the `_id`, and Mongo retries such
upserts only with a pure `_id` equality filter — the loser would
wrongly report busy.

**`resource_lease_holders`** — one doc per held lease (holder
first: PENDING → per level counter inc **then** `$push` of the key into
`levels` → HELD). An incremented counter never exists without a holder doc that
knows about it. `lastSeenAt`/TTL run on **Mongo server time**
(write `$currentDate` — also on creation, the holder is created via
upsert —, `$$NOW` in the reap filter) — reaper and holder lie on
different pods. No Mongo TTL index: deleting must book the counters
along. A touch counts as "still held" if it **hits** the doc (matched),
not if it changes it: two touches in the same
millisecond write the same value, Mongo reports `nModified = 0`.

**Rollback:** if an attempt fails — level full *or* store error
in the middle of the funnel —, it deletes its holder doc and books back the levels already
taken; a half-booked holder would otherwise block a
cap-1 slot for a whole TTL. Only whoever deletes the holder doc books off:
if a reaper has already taken it, it has debited the
entered levels, the rest is left to the reconcile.

**Release** = `findOneAndDelete` on the holder doc, afterwards decrement of the
entered levels — only whoever deletes the doc books off; release and
reaper are thereby idempotent.

**Reconcile:** between counter inc and level push (and between delete
and decrement) a crash window remains. The periodic sweep recomputes
the counters from the holder `levels` and corrects deviations —
only counters whose `updatedAt` is older than a safety margin
(`vance.lease.reconcile-safety-ms`, default 60 s), and only if
`count`/`updatedAt` have been unchanged since reading. Counters that no
holder books any more are deleted by the reconcile instead of zeroed — otherwise
a dormant doc would stay forever per user/project; the next
acquisition creates it anew.

## 5. Reap — two reasons

| Reason | Trigger | Effect |
|---|---|---|
| **Idle** | `lastSeenAt + ttlSeconds < $$NOW` | Delete holder doc, debit counters, handler dispatch (§6) |
| **Pod dead** | Holder pod dead according to the `ClusterService` criterion (the same as project ownership: not stopped, not stale) | release **all** leases of the pod immediately; the TTL is then responsible only for idle |

The reap runs as a lazy sweep on `acquire` (idle only, only the affected
resource) plus an `@Scheduled` sweep (`vance.lease.reap-interval`, default
30 s; idle + pod dead + reconcile). Thanks to delete idempotency it does not
matter how many pods reap at the same time. **Both paths dispatch the
handlers** (§6): the lazy sweep passes its holders via the
`LeaseRevocationListener` SPI (shared) to the `LeaseRevocationDispatcher`
(brain), which sends them asynchronously through the same matrix — the
acquiring thread waits neither for handlers nor for a pod POST.
The lazy reap in particular is the frequent case (another pod wants the
slot); without dispatch the resource would keep running.

## 6. Lease types and handlers

A released lease does not notify the consumer on its own
— a reap that merely books the slot back lets the resource keep running
(Chromium in the container, compile poll) and the counter would count claims
instead of instances. Therefore **every lease type has a `LeaseHandler`**
(Spring bean; interface in `vance-shared`, registry in `vance-brain`):

- **Type and `podBound` are set by the consumer code** (LeaseRequest), not
  the config — only the code knows what it has to clean up. `podBound=true`
  means: the resource lives in the holder pod and dies with it.
- **`payload`** in the holder doc carries what the handler needs to clean up
  (mcp: endpoint + `Mcp-Session-Id`; tex: job ID) — subsequently
  updatable, because values are often known only after the acquire.
- **A regular `release()` does not call the handler** — the holder cleans up
  its resource itself. `onRevoked` runs only on revocation.

**Dispatch matrix** (`podBound` is written into the holder doc at acquire
so that the reaper can decide without the handler):

| Case | Behavior |
|---|---|
| Holder pod alive (this pod) | Handler locally |
| Holder pod alive (foreign) | internal POST `/internal/lease/revoked` (pattern of document change events); POST failure counts as "not reachable" → path below |
| Holder pod dead + `podBound` | only release — the resource died with the pod |
| Holder pod dead + not `podBound` | The handler runs on the reaper pod with the payload (e.g. DELETE of the remote session) |

**"Pod alive" has exactly one definition** (`LeasePodLiveness`) that
the sweeper (pod-dead reap), dispatcher and the operations view (§9) share: the
criterion of project ownership (`ClusterService.resolveEndpointByPodId` —
not stopped, not stale, endpoint known), and **the own pod is always alive** —
it obviously carries out the check. A (still) missing
or delayed own heartbeat entry neither makes it the reap target
of its own leases nor lets the local handler of a
`podBound` resource that still runs here fail.

A lost notification is additionally secured by `check()`:
the holder gets `LEASE_LOST` at the next step.

**Module cut:** storage, counters, idle reap and reconcile in
`vance-shared` (`ResourceLeaseService` — needs only Mongo);
pod-dead detection, handler registry, dispatcher, forwarding and
internal controller in `vance-brain` (`ClusterService` and the
cross-pod controller live there; shared has no web endpoints). The
seam is `LeaseRevocationListener`: shared knows only the interface, brain
delivers the implementation; without it (anus) a reap is only logged.

## 7. Consumers

**tex2pdf (`vance-addon-brain-tex`)** — type `tex`, setting `tex.lease`,
bundled default definition
(`vance-defaults/_vance/config/lease/tex.yaml`: global 6, tenant 3,
project 1). `acquire` before the submit, `updatePayload(jobId)` afterwards,
`check()` in every poll iteration, `release` on the result. Overload
appears as `LEASE_BUSY` instead of remote 429. The `tex` handler is
`podBound` (the poll state lives in the pod): `onRevoked` marks the
**running** poll loop as aborted (`TexCompileTracker`: the loop
registers and deregisters, a revocation after loop end leaves nothing);
the remote job itself cannot be aborted (no
cancel endpoint) and runs out server-side. The compile carries the user
of the Damogran run, so that `levels.user` applies; a store error on
`check()` ends as an error result like any other compile error.

**Browser session (brain MCP client)** — type `mcp`, parameter `lease` on
the `mcp_server` tool config. The lease hangs on the **session lifecycle
in `McpConnection`** (not on the pool — `ensureInitialized` silently re-opens after
`close()`): acquire on session open, payload
(endpoint + session ID) after `initialize`, check on every
`tools/call`, release on close. The bridge is the narrow
`SessionGuard` interface in `vance-toolpack` (no Spring, no Mongo) —
the brain implements it lease-backed, foot gets none.
`podBound` follows the transport (stdio: the subprocess dies with the pod;
HTTP: the session lives in the foreign server). A failure after the acquire
(transport open, handshake, payload update) returns the lease immediately.

`LEASE_LOST` on `tools/call` closes the session
(`McpSessionRevokedException` via the `SessionGuard` interface); the
next call opens a new one and acquires anew — otherwise the
connection would fail on every call until the pool invalidation.

Handler `mcp`, two cases:

- The session lies in the pool of this pod **and still holds the revoked
  lease** (token comparison) → close the pool connection. A late
  revocation for a session that has meanwhile been reopened closes nothing.
- Holder pod dead, not `podBound` (HTTP) → the reaper pod loads the
  tool config via the cascade (payload: tool name, endpoint, session ID)
  and sends the session DELETE **with the configured auth**. If
  the tool now points to another endpoint, the DELETE is omitted.

**Workspace compose run** — a v2 candidate: an exclusive lease (cap 1) per
`(tenant, project, workspace name)` around the whole run; `withLabelLock`
today secures only the provisioning, the run afterwards runs unprotected in the
shared directory.

**Prerequisite (shipped along, independent of the lease):**
`McpHttpTransport.close()` sends the session termination DELETE with the
`Mcp-Session-Id` header and the same auth as the requests of the session —
previously the server-side session stayed unused on every
connection teardown (pool invalidate, OAuth disconnect, shutdown), and an
anonymous DELETE fails on every authenticated server.

## 8. Metrics

`vance.lease.acquire{resource,outcome=success|busy|noop|unavailable}`,
`vance.lease.check{resource,outcome=ok|lost}`,
`vance.lease.release{resource,outcome=ok|already-released|error}`,
`vance.lease.reap{reason=idle|pod|revoke}`, `vance.lease.reconcile{outcome=corrected}`.
Tags low-cardinality; no tenant/user IDs as a tag.

## 9. Operations — view and revocation

Two surfaces, separated by **reach**:

| Surface | Reach | Read | Act |
|---|---|---|---|
| Insights → **Leases** (web UI) | the own tenant, `Tenant`/`ADMIN` | Holders of the tenant; counters of the levels `tenant`/`project`/`user` | Revocation of a holder of the tenant |
| anus `lease …` | all tenants | Holders, counters including `global`, merged definition | Revocation of a holder or of all holders of a pod, reaper round, reconcile |

**The `global` level belongs to no tenant.** Its occupancy sums all
tenants and therefore appears only in anus. A revocation via Insights
hits only a holder of the path tenant — tokens are global, the
tenant binding sits in the delete filter, not in the client.

**Revocation is a reap at the operator's decision**, not a
`release`: holder document gone, booked levels back, then the
handler of the type runs via the same `LeaseRevocationDispatcher` as in
the sweep (§5, `podBound` matrix). Only releasing the slot would let the
resource run. The holder itself notices at the next `check()`
(`LEASE_LOST`). Metric: `vance.lease.reap{reason=revoke}`.

**anus reads directly from Mongo, revokes via the brain**
(`/internal/lease/admin/…`, shared secret): only the brain has the
handler registry and pod routing. `--force` revokes without a brain directly
in Mongo — for the case that none is reachable. Then **no** handler
runs: the slot is free, the holder fails at the next `check()`,
a resource in a foreign system (remote MCP session of a dead pod)
is left to its own expiry. The output says so.

Commands: `lease list` (filter tenant/resource/pod/type), `lease show`,
`lease counters` (with `BOOKED` = number of holders that book the counter,
and drift marking), `lease definition` (merged definition as an
acquisition in the scope would see it — cache discarded beforehand, anus does not hang
on the change event chain), `lease revoke`, `lease revoke-pod`,
`lease sweep` (one reaper round now, with handlers), `lease reconcile`
(counter drift, needs no brain and no handler).

**Make drift visible instead of hiding it:** both surfaces show next to
the counter state the number of holders that book it — the quantity
that reconcile corrects to. A difference is drift from a
crash window, no display error.
