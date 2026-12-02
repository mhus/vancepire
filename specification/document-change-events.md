# Vancetope — Document Change Events

> Cache coherence layer for all subsystem-internal caches fed from
> YAML documents (server tools, scheduler, hooks, …).
> `DocumentService` publishes a Spring `ApplicationEvent` at exactly
> one place after every Mongo write; a brain router decides whether
> the local pod, a remote pod or all live pods in the cluster must see
> the refresh, and passes it into a separate
> `RoutedDocumentChangedEvent`, on which the actual
> consumer listeners sit. Multi-pod calls run via the
> existing internal-token-protected `/internal/*` path.
>
> See also: cluster-project-management |
> [engine-message-routing](engine-message-routing.md) |
> [server-tools](server-tools.md) | [scheduler](scheduler.md) |
> [ursahooks](ursahooks.md)

---

## 1. Purpose

Cache invalidation tied to the writer is fragile: every write path (tools editor, documents editor, direct
`DocumentService.upsertText`, REST admin controller, MCP bridge) had to
call the matching subsystem `refreshOne` itself. Whoever forgot it
produced a stale-cache bug class that vanished only by brain restart.

This spec ties the invalidation to the **data**, not to the
writer: every successful `DocumentService` write fires a
`DocumentChangedEvent`. Consumer listeners decide by
path prefix whether they react. Multi-pod is covered by the same
HTTP internal-token pattern that `/internal/cluster/*` already
uses — no new auth mechanism, no Mongo change stream.

---

## 2. Two-stage event

Consumer listeners know nothing about routing or cluster topology.

```
DocumentService write
    │
    ▼ publishEvent (sync, local)
DocumentChangedEvent (sealed; vance-shared)
    │
    ▼ @EventListener
DocumentChangeRouter   (vance-brain.documents.events)
    │  classify(tenantId, projectId, path) → targets
    │
    ├─ self target   → publishEvent(RoutedDocumentChangedEvent), sync inline
    │
    └─ remote target(s) → DocumentChangeDispatcher.enqueue(...)
                            │
                            ▼ async worker, batched
                          POST /internal/document/changed
                          X-Vancetope-Internal-Token
                            │
                            ▼ remote pod: DocumentChangedInternalController
                          publishEvent(RoutedDocumentChangedEvent)
                            │
                            ▼ @EventListener (same listener code)
                          ServerToolDocumentListener
                          UrsaSchedulerDocumentListener
                          UrsaHookDocumentListener
                          …
```

**Type separation:**

- `DocumentChangedEvent` (vance-shared) — raw event from the `DocumentService`.
  Consumed exclusively by the router. Layer correctness:
  vance-shared must not know cluster concepts.
- `RoutedDocumentChangedEvent` (vance-brain) — post-routing event that
  the concrete listeners serve. Brain layer, because cluster/pod
  knowledge comes in here.

Structurally identical (`tenantId` / `projectId` / `path` / `@Nullable
documentId`); separate types only so that the router listener does not
loop on re-entry.

---

## 3. Publish filter

`DocumentService` fires only if the path is cache-relevant:

| Rule | Path |
|---|---|
| **INCLUDE** | starts with `_vance/` |
| **EXCLUDE** | starts with `_vance/logs/` (ephemeral run logs from scheduler / UrsaEvent — `upsertEphemeralText`) |

User documents (`documents/…`), chat attachments (`_chatbox/…`), trash
(`_vance/trash/…`) fire **no** event — nobody caches those, and the
bus traffic would drown under load.

Logic in `DocumentService.isEventPublishable(path)`. Listeners apply
**additionally** their own path prefix filter (defense in depth):
a non-matching event is an O(strlen) no-op.

### 3.1 Write paths that fire

All leaf write methods in `DocumentService` call
`publishUpserted(saved)` or `publishDeleted(doc)` after a successful
Mongo write:

- `create(...)` → `Upserted`
- `update(...)` (inline text, path change, mime change etc.) → `Upserted`
- `replaceContent(...)` (streaming replace) → `Upserted`
- `replaceBinaryContent(...)` → `Upserted`
- `delete(id)` → `Deleted`
- `trash(id)` → `Deleted` on the **original** path (the `_vance/trash/…`
  target is blocked by the filter anyway)
- `restore(id, newPath)` → `Upserted` on the restored path

Wrapper methods (`createText`, `upsertText`, `upsertEphemeralText`)
go through the leaves; they do not publish themselves, otherwise
duplicates would arise. The second `repository.save` of `upsertEphemeralText` (flag tweak
after the upsert) deliberately fires no second event — the content has not
changed.

---

## 4. Routing rules

`DocumentChangeRouter.classify` maps `(tenantId, projectId, path)` to
a `Classification` record (`kind` + `fireSelf` + `remoteEndpoints`).

**The writing pod always refreshes itself.** Ownership only decides *who else* learns:

| `projectId` | Lease | Target |
|---|---|---|
| `_tenant` (tenant project, homeless) | — | **Broadcast** to all `ClusterService.liveClusterPods()`, including self |
| Regular project | held by self | **Only self** |
| Regular project | expired / never claimed | **Only self** |
| Regular project | holder has no endpoint row | **Only self + warn log** — the holder loads fresh on the next claim |
| Project unknown | — | **Only self** — scopes are keyed by project *name* |

**Why self unconditionally.** Previously the event was discarded if nobody held the lease — with the reasoning "no owner ⇒ nobody caches". That is provably wrong: `ServerToolService.lookup/listAll` bootstraps a project scope on **every read on every pod**, ownership-independent. The pod that has just written is thus exactly the one that can hold a stale scope. Discarding was also the reason why the kit provisioning had to evade onto the **raw** event — a cache coherence router that silently loses events in the normal case (`EPHEMERAL` project after a restart) invites every subsystem to build its own channel.

**What this safeguards.** A local event must **produce no runtime** on a pod that has not activated the project. For a cache this is harmless — `ServerToolRegistry.refreshOne` no-ops without a loaded scope. A scheduler or hook registration is no cache: it arms a `ScheduledFuture` or a dispatcher registry. The two listeners therefore filter on `ProjectActivationRegistry` (see §7, rule 6). This distinction belongs in the listeners, not in the router: only the listener knows whether its state is a cache or a running thing.

System project writes cascade into every project under the
tenant. It is not enough to inform only the home pod of `_tenant` —
every pod that hosts a project in the tenant has a stale
cascade view. Broadcast is the simplest correct solution; with a
two-digit number of pods per cluster the dispatcher carries this with
batching + coalescing without problems.

`ProjectService.findByTenantAndName(...)`, `ProjectOwnership.liveOwnerPodId(...)`
and `ClusterService.resolveEndpointByPodId(...)` do the lookup —
liveness comes from the lease on the document, not from a join against
`brain_pods` (see cluster-project-management.md §2a).
The classification is sync on the same thread as the `DocumentService`
write, so that a local refresh is done **before** the `findConfig` answer
of the same call.

---

## 5. Dispatcher: queue + batch

Remote targets go through the `DocumentChangeDispatcher` (single bean,
brain-wide). Protected from bursts by a bounded queue:

- `ArrayBlockingQueue<RemoteChange>(capacity=10_000)` (configurable
  via `vance.document.routing.queue.capacity`).
- Single worker thread (`document-change-dispatcher`): `queue.take()` →
  `queue.drainTo(batch, max=100, timeout=50ms)` → POST per target.
- **Coalescing** per batch via `LinkedHashMap<(tenantId, projectId, path),
  RemoteChange>` — the last op wins. 100 events for the same path within
  50 ms compress into one POST.
- **Drop on full:** `queue.offer(change)` returns false → warn log +
  `vance.document.routing.dispatched outcome=dropped`. No throw.
- **Single worker** preserves FIFO per target: an upsert → delete for
  the same path stays in this order.
- **POST errors** (connection refused, 5xx, timeout) → warn log +
  `outcome=failed`. No retry; the next bootstrap of the remote pod loads
  fresh from Mongo.
- **Graceful shutdown** (`@PreDestroy`): `worker.shutdownNow()` (the
  worker hangs on `queue.take()`, a plain shutdown does not suffice), then
  `awaitTermination(3s)`. Remaining queue items are dropped — Mongo is
  the truth.

### 5.1 Wire format

```http
POST /internal/document/changed
Headers:
  X-Vancetope-Internal-Token: <shared secret from vance.internal.token>
  Content-Type: application/json

{
  "events": [
    {
      "op": "UPSERT",            // or DELETE
      "tenantId": "acme",
      "projectId": "_tenant",
      "path": "_vance/server-tools/zoho_imap.yaml",
      "documentId": "6a0c…"      // optional on DELETE
    }
  ]
}
```

Response: `200 OK`, empty body — a pure ACK. Listener errors stay
local, no 207 partial.

`DocumentChangedInternalController` (vance-brain): `@RestController` on
`/internal/document`, protected by `InternalAccessFilter`. Fire one
`RoutedDocumentChangedEvent` locally per event. A listener exception in
one event does not kill the others — try/catch around every publish.

`HttpDocumentChangedClient` (vance-brain): RestClient with
`connectTimeout=3s`, `readTimeout=15s`, default header
`X-Vancetope-Internal-Token`. Endpoint resolution per POST via
`ClusterService.resolveEndpoint(nodeName)`.

---

## 6. Security

- **Trust model:** internal token = cluster-internal, no user subject.
  Whoever knows the token is a pod in the same Vancetope cluster. Identical to the
  pattern of `/internal/cluster/*` and `/internal/insights/*`.
- **No privilege escalation:** the endpoint fires exclusively
  `RoutedDocumentChangedEvent`. The listener contract (§7) forbids any
  user-scope mutation. The body carries no subject identity.
- **Code review discipline:** a new `@EventListener` on
  `RoutedDocumentChangedEvent` that does anything other than
  a cache refresh is a review block.

---

## 7. Listener contract

For every `@EventListener(RoutedDocumentChangedEvent.class)`:

1. **Idempotent.** Multiple receipt must not have a different effect
   — coalescing minimizes this, but does not guarantee it (cross-pod
   fan-out).
2. **Write-free.** No call back into `DocumentService.upsertText`
   or the like — re-entry loop. Secondary effects (RAG index, derived docs)
   run via a **different** track.
3. **Catches own RuntimeExceptions.** `try { … } catch (RuntimeException
   ex) { log.warn(…) }`. Otherwise a broken YAML can unwind a
   document write (local) or wreck the dispatcher
   (remote-received).
4. **Path prefix filter first.** `event.path().startsWith(MY_PREFIX)`
   in line 1; otherwise return. Cheap on every fire.
5. **No user-scope mutations.** Refresh = read on Mongo. If a
   listener wants to do something user-specific, that does not go via
   this event path.
6. **Activation filter if the listener produces runtime.** Whoever creates a
   registration that fires on its own (scheduler, hooks) checks
   `ProjectActivationRegistry.isActive(tenant, project)` and otherwise
   returns. Pure cache listeners do not need this. Since self fires
   unconditionally (§4), every listener can arrive on a pod
   that has nothing to do with the project — without this filter
   a project would get two running crons on two pods.

Constants live in the loader of the respective subsystem:
`ServerToolLoader.SERVER_TOOL_PATH_PREFIX`,
`UrsaSchedulerLoader.SCHEDULER_PATH_PREFIX`,
`UrsaHookLoader.HOOK_PATH_ROOT`.

Inverse encoders (`nameFromPath` etc.) are `public static` on the
loader. Listeners use those — no duplicates.

---

## 8. Existing consumers

| Listener | Subsystem | Path prefix | Refresh API |
|---|---|---|---|
| `ServerToolDocumentListener` | `ServerToolRegistry` | `_vance/server-tools/` | `registry.refreshOne(t, p, name)` |
| `UrsaSchedulerDocumentListener` | `UrsaSchedulerService` | `_vance/scheduler/` | `service.refreshOne(t, p, name)` |
| `UrsaHookDocumentListener` | `UrsaHookService` | `_vance/hooks/` | `service.refreshOne(t, p, event, name)` — two-segment path `_vance/hooks/<event>/<name>.yaml`, resolved via `UrsaHookLoader.parsePath` |

**What was NOT migrated because it is cache-free:**

- **Recipes** (`_vance/recipes/`) — `RecipeLoader` reads on every
  lookup directly from the document layer, no in-memory cache.
- **AiModelCatalog** (`_vance/ai-models.yaml`) — only the bundled
  classpath resource is eagerly cached (immutable). Tenant and
  project overrides are read fresh per `lookup` call.
- **UrsaEventTrigger** — no document-backed config; a pure
  runtime trigger surface.
- **Setting forms / wizards / manuals** — read on demand, no
  in-memory cache.

If any of these areas ever gets a cache, the extension is
trivial: a listener class following the same pattern, check the path prefix,
call the refresh method.

---

## 9. Metrics (Micrometer)

| Name | Type | Tags | Description |
|---|---|---|---|
| `vance.document.routing.classified` | Counter | `target={self,remote,none,broadcast}` | Router decisions |
| `vance.document.routing.dispatched` | Counter | `outcome={success,failed,dropped}` | Per remote POST |
| `vance.document.routing.queue.size` | Gauge | — | Dispatcher queue fill level |
| `vance.document.routing.batch.size` | DistributionSummary | — | Items per remote POST |
| `vance.document.routing.coalesced` | Counter | — | Duplicates dropped per batch |

Cardinality deliberately low — no tenant IDs / project IDs / paths as a
tag.

---

## 10. Failure model

- **The Mongo write takes precedence.** `DocumentService.upsertText` returns
  successfully as soon as Mongo is through. A RuntimeException in the
  event publish is swallowed + logged by the `publishUpserted`/`publishDeleted` helper.
- **Listener errors** are local — `try { refreshOne(...) } catch
  (RuntimeException ex) { warn log }`. Other listeners and the Mongo
  write stay unaffected.
- **Cross-pod POST errors** are dropped by the dispatcher (warn log + metric).
  No retry — on the next bootstrap of the remote pod the cache
  is loaded fresh from Mongo. **Eventual consistency, deliberately.**
- **Queue overflow** drops on `enqueue` (warn log + metric). No
  throw to the publisher.
- **Home pod stale/unknown** → no event. The next claim on the
  new owner pod loads fresh.
- **`bootstrapped` flag drift** is dead: the service no longer holds a
  separate bootstrap marker; `Registry.ensureBootstrapped` reads
  the truth from the scope map (see bug fix in the original
  implementation).

---

## 11. What this spec does NOT prescribe

- **Mongo change streams.** Spring events + internal REST suffice for
  our pod numbers.
- **Persistent retry queue.** Mongo remains the truth; eventual
  consistency suffices for cache coherence.
- **Pull-on-read generation counter.** A nice idea for v2, if
  drift bugs appear despite the event path.
- **TTL on the caches.** Only once concrete bug material shows that
  `ensureBootstrapped` and the event path together are not enough.
- **API change to the admin services.** `ServerToolService.create`,
  `update`, `delete`, `UrsaHookService.save` etc. keep their
  validation and response responsibility; only the direct
  `refreshOne` call has been dropped.

---

## 12. References

- Implementation: `repos/vance/server/vance-shared/.../document/DocumentChangedEvent.java`,
  `repos/vance/server/vance-brain/.../documents/events/` (router, dispatcher,
  HTTP client, internal controller), per subsystem package the
  respective `*DocumentListener`.
- Multi-pod E2E test: `qa/ai-test/src/test/java/de/mhus/vance/aitest/MultiBrainDocumentChangedEventTest.java`.
- Internal token mechanics: `repos/vance/server/vance-brain/.../workspace/access/InternalAccessFilter.java`
  and `HttpClusterBringClient.java` as a template.
- cluster-project-management.md — home pod,
  ClusterService, master distributor.
