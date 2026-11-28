# Vancetope — Document-Change-Events

> Cache-Coherence-Layer für alle subsystem-internen Caches, die aus
> YAML-Documents gespeist werden (Server-Tools, Scheduler, Hooks, …).
> `DocumentService` publisht ein Spring-`ApplicationEvent` an exakt
> einer Stelle nach jedem Mongo-Write; ein Brain-Router entscheidet, ob
> der lokale Pod, ein Remote-Pod oder alle Live-Pods im Cluster den
> Refresh sehen müssen, und reicht das in einen separaten
> `RoutedDocumentChangedEvent` weiter, auf dem die eigentlichen
> Konsumenten-Listener sitzen. Multi-Pod-Calls laufen über den
> bestehenden Internal-Token-geschützten `/internal/*`-Pfad.
>
> Siehe auch: cluster-project-management |
> [engine-message-routing](engine-message-routing.md) |
> [server-tools](public/server-tools.md) | [scheduler](public/scheduler.md) |
> [ursahooks](public/ursahooks.md)

---

## 1. Zweck

Cache-Invalidation tied to the writer ist fragil: jeder Schreibpfad
(Tools-Editor, Documents-Editor, direkter
`DocumentService.upsertText`, REST-Admin-Controller, MCP-Bridge) musste
den passenden Subsystem-`refreshOne` selbst aufrufen. Wer es vergaß,
produzierte eine Stale-Cache-Bug-Klasse, die nur durch Brain-Restart
verschwand.

Diese Spec bindet die Invalidation an die **Daten**, nicht an den
Schreiber: jeder erfolgreiche `DocumentService`-Write feuert ein
`DocumentChangedEvent`. Konsumenten-Listener entscheiden per
Pfad-Präfix, ob sie reagieren. Multi-Pod ist über das selbe
HTTP-Internal-Token-Pattern abgedeckt, das `/internal/cluster/*` schon
nutzt — kein neuer Auth-Mechanismus, kein Mongo-Change-Stream.

---

## 2. Zwei-Stufen-Event

Konsumenten-Listener wissen nichts über Routing oder Cluster-Topologie.

```
DocumentService write
    │
    ▼ publishEvent (sync, lokal)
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
                            ▼ @EventListener (gleicher Listener-Code)
                          ServerToolDocumentListener
                          UrsaSchedulerDocumentListener
                          UrsaHookDocumentListener
                          …
```

**Typ-Trennung:**

- `DocumentChangedEvent` (vance-shared) — Roh-Event vom `DocumentService`.
  Wird ausschließlich vom Router konsumiert. Layer-Korrektheit:
  vance-shared darf keine Cluster-Concepts kennen.
- `RoutedDocumentChangedEvent` (vance-brain) — Post-Routing-Event, das
  die konkreten Listener bedienen. Brain-Layer, weil hier Cluster/Pod-
  Wissen reinkommt.

Strukturell identisch (`tenantId` / `projectId` / `path` / `@Nullable
documentId`); getrennte Typen nur, damit der Router-Listener nicht
re-entry-schleift.

---

## 3. Publish-Filter

`DocumentService` feuert nur, wenn der Pfad cache-relevant ist:

| Regel | Pfad |
|---|---|
| **INCLUDE** | beginnt mit `_vance/` |
| **EXCLUDE** | beginnt mit `_vance/logs/` (ephemere Run-Logs aus Scheduler / UrsaEvent — `upsertEphemeralText`) |

User-Documents (`documents/…`), Chat-Attachments (`_chatbox/…`), Trash
(`_vance/trash/…`) feuern **kein** Event — niemand cached die, und der
Bus-Traffic würde unter Last drowns.

Logik in `DocumentService.isEventPublishable(path)`. Listener wenden
**zusätzlich** ihren eigenen Pfad-Präfix-Filter an (Defense-in-Depth):
ein nicht-passendes Event ist O(strlen) ein No-Op.

### 3.1 Schreibpfade die feuern

Alle Leaf-Write-Methoden in `DocumentService` rufen
`publishUpserted(saved)` bzw. `publishDeleted(doc)` nach erfolgreichem
Mongo-Write:

- `create(...)` → `Upserted`
- `update(...)` (Inline-Text, Path-Change, Mime-Change usw.) → `Upserted`
- `replaceContent(...)` (Streaming-Replace) → `Upserted`
- `replaceBinaryContent(...)` → `Upserted`
- `delete(id)` → `Deleted`
- `trash(id)` → `Deleted` auf den **ursprünglichen** Pfad (das `_vance/trash/…`-
  Target ist per Filter ohnehin geblockt)
- `restore(id, newPath)` → `Upserted` auf den restored Pfad

Wrapper-Methoden (`createText`, `upsertText`, `upsertEphemeralText`)
gehen durch die Leaves; sie publishen nicht selbst, sonst entstünden
Duplikate. `upsertEphemeralText`s zweites `repository.save` (Flag-Tweak
nach dem Upsert) feuert bewusst kein Zweit-Event — der Inhalt hat sich
nicht geändert.

---

## 4. Routing-Regeln

`DocumentChangeRouter.classify` mappt `(tenantId, projectId, path)` auf
einen `Classification`-Record (`kind` + `fireSelf` + `remoteEndpoints`).

**Der schreibende Pod refresht sich immer selbst.** Der Besitz entscheidet nur, *wer sonst noch* erfährt:

| `projectId` | Lease | Target |
|---|---|---|
| `_tenant` (Tenant-Projekt, homeless) | — | **Broadcast** an alle `ClusterService.liveClusterPods()`, inkl. self |
| Reguläres Projekt | von self gehalten | **Nur self** |
| Reguläres Projekt | abgelaufen / nie geclaimt | **Nur self** |
| Reguläres Projekt | Halter hat keine Endpoint-Zeile | **Nur self + warn-log** — der Halter lädt beim nächsten Claim frisch |
| Projekt unbekannt | — | **Nur self** — Scopes sind nach Projekt*name* gekeyt |

**Warum self bedingungslos.** Vorher wurde das Event verworfen, wenn niemand die Lease hielt — mit der Begründung „kein Owner ⇒ niemand cached". Das ist beweisbar falsch: `ServerToolService.lookup/listAll` bootstrappt einen Projekt-Scope bei **jedem Lesen auf jedem Pod**, ownership-unabhängig. Der Pod, der gerade geschrieben hat, ist also genau der, der einen stale Scope halten kann. Das Verwerfen war außerdem der Grund, warum die Kit-Provisionierung auf das **rohe** Event ausweichen musste — ein Cache-Kohärenz-Router, der im Normalfall (`EPHEMERAL`-Projekt nach einem Neustart) still Events verliert, lädt jedes Subsystem dazu ein, sich einen eigenen Kanal zu bauen.

**Was das absichert.** Ein lokales Event darf auf einem Pod, der das Projekt nicht aktiviert hat, **keine Laufzeit erzeugen**. Für einen Cache ist das harmlos — `ServerToolRegistry.refreshOne` no-op't ohne geladenen Scope. Eine Scheduler- oder Hook-Registrierung ist kein Cache: sie bewaffnet einen `ScheduledFuture` bzw. eine Dispatcher-Registry. Die beiden Listener filtern deshalb auf `ProjectActivationRegistry` (siehe §7, Regel 6). Diese Unterscheidung gehört in die Listener, nicht in den Router: nur der Listener weiß, ob sein Zustand ein Cache oder ein laufendes Ding ist.

System-Projekt-Schreibvorgänge cascaden in jedes Projekt unter dem
Tenant. Es reicht nicht, nur den Home-Pod von `_tenant` zu informieren —
jeder Pod, der ein Projekt im Tenant hostet, hat eine stale
Cascade-View. Broadcast ist die einfachste korrekte Lösung; bei
zweistelliger Pod-Zahl pro Cluster trägt der Dispatcher das mit
Batching + Coalescing problemlos.

`ProjectService.findByTenantAndName(...)`, `ProjectOwnership.liveOwnerPodId(...)`
und `ClusterService.resolveEndpointByPodId(...)` machen den Lookup —
Liveness kommt aus der Lease am Dokument, nicht aus einem Join gegen
`brain_pods` (siehe cluster-project-management.md §2a).
Klassifikation ist sync auf demselben Thread wie der `DocumentService`-
Write, damit ein lokaler Refresh **vor** der `findConfig`-Antwort
desselben Calls fertig ist.

---

## 5. Dispatcher: Queue + Batch

Remote-Targets gehen durch `DocumentChangeDispatcher` (Single Bean,
brain-weit). Vor Bursts geschützt durch Bounded-Queue:

- `ArrayBlockingQueue<RemoteChange>(capacity=10_000)` (konfigurierbar
  via `vance.document.routing.queue.capacity`).
- Single Worker-Thread (`document-change-dispatcher`): `queue.take()` →
  `queue.drainTo(batch, max=100, timeout=50ms)` → POST pro Target.
- **Coalescing** pro Batch via `LinkedHashMap<(tenantId, projectId, path),
  RemoteChange>` — letztes Op gewinnt. 100 Events für denselben Pfad in
  50 ms komprimieren zu einem POST.
- **Drop-on-Full:** `queue.offer(change)` returnt false → warn-log +
  `vance.document.routing.dispatched outcome=dropped`. Kein Throw.
- **Single Worker** preserved FIFO pro Target: ein Upsert → Delete für
  denselben Pfad bleibt in dieser Reihenfolge.
- **POST-Fehler** (Connection refused, 5xx, Timeout) → warn-log +
  `outcome=failed`. Kein Retry; nächste Bootstrap des Remote-Pods lädt
  frisch aus Mongo.
- **Graceful Shutdown** (`@PreDestroy`): `worker.shutdownNow()` (der
  Worker hängt auf `queue.take()`, Plain-Shutdown reicht nicht), dann
  `awaitTermination(3s)`. Verbleibende Queue-Items droppen — Mongo ist
  Wahrheit.

### 5.1 Wire-Format

```http
POST /internal/document/changed
Headers:
  X-Vancetope-Internal-Token: <shared secret aus vance.internal.token>
  Content-Type: application/json

{
  "events": [
    {
      "op": "UPSERT",            // oder DELETE
      "tenantId": "acme",
      "projectId": "_tenant",
      "path": "_vance/server-tools/zoho_imap.yaml",
      "documentId": "6a0c…"      // optional bei DELETE
    }
  ]
}
```

Response: `200 OK`, leerer Body — reines ACK. Listener-Fehler bleiben
lokal, kein 207-Partial.

`DocumentChangedInternalController` (vance-brain): `@RestController` auf
`/internal/document`, durch `InternalAccessFilter` geschützt. Pro Event
einen `RoutedDocumentChangedEvent` lokal feuern. Listener-Exception in
einem Event killt nicht die anderen — try/catch um jeden Publish.

`HttpDocumentChangedClient` (vance-brain): RestClient mit
`connectTimeout=3s`, `readTimeout=15s`, Default-Header
`X-Vancetope-Internal-Token`. Endpoint-Auflösung pro POST via
`ClusterService.resolveEndpoint(nodeName)`.

---

## 6. Sicherheit

- **Trust-Model:** Internal-Token = Cluster-intern, kein User-Subject.
  Wer den Token kennt, ist Pod im selben Vancetope-Cluster. Identisch zum
  Pattern von `/internal/cluster/*` und `/internal/insights/*`.
- **Kein Privilege-Escalation:** Der Endpoint feuert ausschließlich
  `RoutedDocumentChangedEvent`. Listener-Kontrakt (§7) untersagt jede
  User-scope-Mutation. Body trägt keine Subject-Identity.
- **Code-Review-Disziplin:** ein neuer `@EventListener` auf
  `RoutedDocumentChangedEvent`, der etwas anderes tut als
  Cache-Refresh, ist ein Review-Block.

---

## 7. Listener-Kontrakt

Für jeden `@EventListener(RoutedDocumentChangedEvent.class)`:

1. **Idempotent.** Mehrfach-Empfang darf keinen abweichenden Effekt
   haben — Coalescing minimiert das, garantiert es nicht (Cross-Pod
   Fan-Out).
2. **Write-frei.** Kein Aufruf zurück in `DocumentService.upsertText`
   o.ä. — Re-Entry-Schleife. Sekundär-Effekte (RAG-Index, Derived-Docs)
   laufen über eine **andere** Schiene.
3. **Catches own RuntimeExceptions.** `try { … } catch (RuntimeException
   ex) { log.warn(…) }`. Sonst kann ein kaputter YAML einen
   Document-Write unwind (lokal) oder den Dispatcher zerschießen
   (remote-empfangen).
4. **Path-Präfix-Filter zuerst.** `event.path().startsWith(MEIN_PREFIX)`
   in Zeile 1; sonst return. Cheap auf jedem Fire.
5. **Keine User-scope-Mutationen.** Refresh = Read-on-Mongo. Wenn ein
   Listener etwas user-spezifisches tun will, geht das nicht über
   diesen Event-Pfad.
6. **Aktivierungs-Filter, wenn der Listener Laufzeit erzeugt.** Wer eine
   Registrierung anlegt, die von selbst feuert (Scheduler, Hooks), prüft
   `ProjectActivationRegistry.isActive(tenant, project)` und kehrt sonst
   zurück. Reine Cache-Listener brauchen das nicht. Seit self
   bedingungslos feuert (§4), kann jeder Listener auf einem Pod
   ankommen, der mit dem Projekt nichts zu tun hat — ohne diesen Filter
   bekäme ein Projekt zwei laufende Crons auf zwei Pods.

Konstanten leben jeweils im Loader des Subsystems:
`ServerToolLoader.SERVER_TOOL_PATH_PREFIX`,
`UrsaSchedulerLoader.SCHEDULER_PATH_PREFIX`,
`UrsaHookLoader.HOOK_PATH_ROOT`.

Inverse Encoder (`nameFromPath` etc.) sind `public static` auf dem
Loader. Listener nutzen die — keine Duplikate.

---

## 8. Bestehende Konsumenten

| Listener | Subsystem | Pfad-Präfix | Refresh-API |
|---|---|---|---|
| `ServerToolDocumentListener` | `ServerToolRegistry` | `_vance/server-tools/` | `registry.refreshOne(t, p, name)` |
| `UrsaSchedulerDocumentListener` | `UrsaSchedulerService` | `_vance/scheduler/` | `service.refreshOne(t, p, name)` |
| `UrsaHookDocumentListener` | `UrsaHookService` | `_vance/hooks/` | `service.refreshOne(t, p, event, name)` — Zwei-Segment-Pfad `_vance/hooks/<event>/<name>.yaml`, gelöst via `UrsaHookLoader.parsePath` |

**Was NICHT migriert wurde, weil cache-frei:**

- **Recipes** (`_vance/recipes/`) — `RecipeLoader` liest auf jeden
  Lookup direkt aus dem Document-Layer, kein In-Memory-Cache.
- **AiModelCatalog** (`_vance/ai-models.yaml`) — nur die bundled
  Classpath-Resource ist eager-gecached (immutable). Tenant- und
  Project-Overrides werden pro `lookup`-Call frisch gelesen.
- **UrsaEventTrigger** — kein document-backed Config; reines
  Runtime-Trigger-Surface.
- **Setting-Forms / Wizards / Manuals** — read-on-demand, kein
  In-Memory-Cache.

Falls einer dieser Bereiche je einen Cache bekommt, ist die Erweiterung
trivial: Listener-Klasse nach demselben Pattern, Pfad-Präfix prüfen,
Refresh-Methode rufen.

---

## 9. Metriken (Micrometer)

| Name | Typ | Tags | Beschreibung |
|---|---|---|---|
| `vance.document.routing.classified` | Counter | `target={self,remote,none,broadcast}` | Router-Entscheidungen |
| `vance.document.routing.dispatched` | Counter | `outcome={success,failed,dropped}` | Pro Remote-POST |
| `vance.document.routing.queue.size` | Gauge | — | Dispatcher-Queue-Füllstand |
| `vance.document.routing.batch.size` | DistributionSummary | — | Items pro Remote-POST |
| `vance.document.routing.coalesced` | Counter | — | Wegfallende Duplikate pro Batch |

Cardinality bewusst niedrig — keine TenantIds / ProjectIds / Pfade als
Tag.

---

## 10. Failure-Modell

- **Mongo-Write hat Vorrang.** `DocumentService.upsertText` returnt
  erfolgreich, sobald Mongo durch ist. Eine RuntimeException im
  Event-Publish wird vom `publishUpserted`/`publishDeleted`-Helper
  geschluckt + geloggt.
- **Listener-Fehler** sind lokal — `try { refreshOne(...) } catch
  (RuntimeException ex) { warn-log }`. Andere Listener und der Mongo-
  Write bleiben unberührt.
- **Cross-Pod-POST-Fehler** dropped der Dispatcher (warn-log + Metric).
  Kein Retry — beim nächsten Bootstrap des Remote-Pods wird der Cache
  aus Mongo frisch geladen. **Eventual Consistency, bewusst.**
- **Queue-Overflow** dropped beim `enqueue` (warn-log + Metric). Kein
  Throw an den Publisher.
- **Home-Pod stale/unbekannt** → kein Event. Nächster Claim auf dem
  neuen Owner-Pod lädt frisch.
- **`bootstrapped`-Flag-Drift** ist tot: der Service hält keinen
  separaten Bootstrap-Marker mehr; `Registry.ensureBootstrapped` liest
  die Wahrheit aus der Scope-Map (siehe Bug-Fix in der ursprünglichen
  Implementation).

---

## 11. Was diese Spec NICHT vorgibt

- **Mongo Change-Streams.** Spring-Events + Internal-REST reichen für
  unsere Pod-Zahlen.
- **Persistent-Retry-Queue.** Mongo bleibt Wahrheit; eventual
  consistency reicht für Cache-Coherence.
- **Pull-on-Read-Generation-Counter.** Schöne Idee fürs v2, wenn
  Drift-Bugs trotz Event-Pfad auftauchen.
- **TTL auf den Caches.** Erst wenn konkretes Bug-Material zeigt, dass
  `ensureBootstrapped` und Event-Pfad zusammen nicht ausreichen.
- **API-Änderung an den Admin-Services.** `ServerToolService.create`,
  `update`, `delete`, `UrsaHookService.save` etc. behalten ihre
  Validierungs- und Response-Verantwortung; nur der direkte
  `refreshOne`-Call ist entfallen.

---

## 12. Referenzen

- Implementation: `repos/vance/server/vance-shared/.../document/DocumentChangedEvent.java`,
  `repos/vance/server/vance-brain/.../documents/events/` (Router, Dispatcher,
  HTTP-Client, Internal-Controller), pro Subsystem-Package der
  jeweilige `*DocumentListener`.
- Multi-Pod-E2E-Test: `qa/ai-test/src/test/java/de/mhus/vance/aitest/MultiBrainDocumentChangedEventTest.java`.
- Internal-Token-Mechanik: `repos/vance/server/vance-brain/.../workspace/access/InternalAccessFilter.java`
  und `HttpClusterBringClient.java` als Vorlage.
- cluster-project-management.md — Home-Pod,
  ClusterService, Master-Distributor.
