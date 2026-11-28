# Document-Change-Events — Cache-Coherence via Spring Event-Bus + Pod-Routing

> **Status: Implementiert (2026-06-17).** Spec ist nach
> specification/document-change-events.md
> umgezogen — dieses Planning-Dokument bleibt als historischer Snapshot der
> Designentscheidungen liegen. Für aktuelle Wahrheit auf die Spec gehen.
>
> Layer: `vance-shared` (Event-Typen), `vance-brain` (Router, Dispatcher,
> Internal-Controller, Listener). Kein `vance-api`-Surface.

## 1. Motivation

Konkreter Trigger: Bug am 2026-06-17, in dem ein Tools-Editor-Save den
`ServerToolRegistry`-Refresh korrekt ausgelöst hat, aber ein Documents-Editor-Save
desselben YAMLs (`_vance/server-tools/zoho_imap.yaml`) den Refresh-Hook bypasste —
weil `DocumentService.upsertText` keinen Refresh kennt. Symptom war stale
`readonly=true` trotz Save mit `readonly: false`. Workaround: Brain-Restart.

Symmetrisch wäre der Bug für alle Cache-Schichten passiert, die sich aus
Documents speisen: Scheduler-Configs unter `_vance/scheduler/*`, Hooks,
Recipes, `ai-models.yaml`, RAG-Index. Die Coherence-Logik gehört nicht in
jeden Admin-Service einzeln, sondern an die einzige Stelle, an der zentral
geschrieben wird: `DocumentService`.

**Sekundärer Treiber: Multi-Pod.** Ein REST-Write kann auf Pod A landen, das
betroffene Projekt sitzt aber auf Pod B (Home). In-Process-Events auf A
informieren B nicht. Wir brauchen einen Routing-Layer, der die Events an die
Pods schickt, wo Caches gehalten werden.

## 2. Was wir NICHT bauen

- **Keine Mongo Change-Streams.** Spring `ApplicationEventPublisher` reicht
  innerhalb eines Pods; Cross-Pod via interner REST. Change-Streams würden eine
  zusätzliche Mongo-Connection und Resume-Token-Persistenz kosten.
- **Kein per-Call JWT** für die Cross-Pod-Calls. Wir nutzen den bestehenden
  `X-Vance-Internal-Token` (siehe `HttpClusterBringClient`, `InternalAccessFilter`).
  Der Endpoint trägt keine User-Identity und triggert ausschließlich Cache-Refreshes
  — Privilege-Escalation-Vektor null. Disziplin: Listener müssen idempotent und
  write-frei sein (siehe §7).
- **Kein Retry / Persistent-Queue.** Mongo bleibt Wahrheit. Geht ein Refresh
  verloren, ist der Cache stale bis zum nächsten Bootstrap des betroffenen
  Pods — bzw. bis `ensureBootstrapped` ihn beim nächsten Lookup lazy lädt.
- **Kein Pull-on-Read mit Generation-Counter.** Eventual Consistency reicht für
  Cache-Coherence. Schöne Idee fürs v2, falls Drift-Bugs auftauchen.
- **Keine TTL auf Caches.** Erst wenn konkretes Bug-Material zeigt, dass
  `ensureBootstrapped` und Event-Pfad zusammen nicht ausreichen.
- **Keine API-Änderung an `ServerToolService.create/update/delete`.** Die bleiben
  für Validierung + Admin-Response-Mapping zuständig; nur der explizite
  `registry.refreshOne`-Call darin entfällt (wandert in den Listener).
- **Keine Inhalte/Body im Event.** Listener lesen, was sie brauchen, frisch via
  `DocumentService.findByPath` o.ä. Spart Payload-Größe und vermeidet Inkonsistenz
  zwischen Event-Snapshot und aktuellem Mongo-State.

## 3. Architektur — Zwei-Stufen-Event

Zweck der Trennung: Konsumenten-Listener wissen nichts über Routing.

```
DocumentService write
    │
    ▼ publishEvent
DocumentChangedEvent (sealed; in vance-shared)
    │
    ▼ (lokal, sync) @EventListener
DocumentChangeRouter
    │  classify(tenantId, projectId, path) → targets
    │
    ├─ self target   → publishEvent(RoutedDocumentChangedEvent) lokal, sync
    │
    └─ remote target(s) → DocumentChangeDispatcher.enqueue(...)
                            │
                            ▼ async, batched
                          POST /internal/document/changed
                          X-Vance-Internal-Token
                            │
                            ▼ remote pod: DocumentChangedInternalController
                          publishEvent(RoutedDocumentChangedEvent)
                            │
                            ▼ @EventListener (selbe Klasse wie lokal)
                          ServerToolDocumentListener
                          UrsaSchedulerDocumentListener
                          UrsaHookDocumentListener
                          …
```

**Typ-Trennung:**

- `DocumentChangedEvent` (vance-shared) — das Roh-Event von `DocumentService`. Wird
  ausschließlich vom Router konsumiert. Layer-Korrektheit: vance-shared darf
  keine Cluster-Concepts kennen.
- `RoutedDocumentChangedEvent` (vance-brain) — das post-Routing-Event, das die
  konkreten Listener bedienen. Brain-Layer, weil hier Cluster/Pod-Wissen
  reinkommt. Trägt dieselben Felder wie `DocumentChangedEvent` (Listener brauchen
  Pfad/Tenant/Project, sonst nichts).

### 3.1 Event-Typen

```java
// vance-shared, Package de.mhus.vance.shared.document
public sealed interface DocumentChangedEvent {
    String tenantId();
    String projectId();
    String path();
    @Nullable String documentId();

    record Upserted(String tenantId, String projectId,
                    String path, String documentId) implements DocumentChangedEvent {}

    record Deleted(String tenantId, String projectId,
                   String path, @Nullable String documentId) implements DocumentChangedEvent {}
}
```

`RoutedDocumentChangedEvent` in `vance-brain` ist strukturell identisch, getrennter
Typ nur damit der Router-Listener nicht zur Re-Entry-Schleife wird.

### 3.2 DocumentService-Publish

`DocumentService` (in `vance-shared`) bekommt `ApplicationEventPublisher` injiziert.
An exakt **einer** Stelle pro Schreib-Op gefeuert, nach erfolgreichem Mongo-Write,
synchron:

```java
publisher.publishEvent(new DocumentChangedEvent.Upserted(
        tenantId, projectId, path, doc.getId()));
```

Mongo-Write hat Vorrang; eine RuntimeException im Event-Publish darf den Write
nicht rückwärts wirken lassen. Spring's Default-Listener-Verhalten propagiert
Exceptions — wir wrappen den Publish daher in `try { … } catch (RuntimeException
ex) { log.warn(…) }` direkt in `DocumentService`. Listener müssen ihre eigenen
Fehler auch fangen (siehe §7), das ist zusätzliche Verteidigung.

**Publish-Filter** (`DocumentService.isEventPublishable`):

- **INCLUDE** nur Pfade unter `_vance/` (die System-Config-Pfade — server-tools,
  scheduler, hooks, recipes, ai-models, setting_forms, wizards, …).
- **EXCLUDE** Pfade unter `_vance/logs/` (Scheduler-Run-Logs und
  UrsaEvent-Trigger-Logs, geschrieben via `upsertEphemeralText` bei jedem Tick).

User-Documents (`documents/…`), Chat-Attachments, Trash (`_bin/…`),
Slartibartfast-Scratch (`_slart/…`) feuern **kein** Event — niemand cached die,
und der Bus-Traffic würde drowns. Listener müssen ihren Pfad-Filter trotzdem
selbst applizieren (Defense-in-Depth), aber die Mehrheit der Writes erreicht
gar nicht erst das Listener-Subsystem.

## 4. Routing-Regeln (`DocumentChangeRouter.classify`)

Klassifikation pro Event:

| `projectId` | `homeNode` | Targets |
|---|---|---|
| `_tenant`, `_vance` (System-Projekt) | — | **Broadcast** an alle `ClusterService.liveClusterPods()`, inkl. self |
| `_user_<name>` (User-Project, podless) | per Convention nie geclaimt | **Kein Event** — kein Cache hängt dauerhaft daran (Eddie sitzt auf zufälligem WS-Pod, bei Reconnect neuer Pod, kein bleibender In-Memory-State) |
| Reguläres Projekt | `== selfNodeName()` | **Nur self** |
| Reguläres Projekt | `!= selfNodeName()`, live | **Nur Remote-Pod** (Self hostet das Projekt nicht, cached also nichts Bleibendes) |
| Reguläres Projekt | `!= selfNodeName()`, stale | **Self + warn-log** („target pod stale; refresh dropped"). Beim nächsten Claim lädt der neue Owner frisch. |
| Reguläres Projekt | `null` (unclaimed) | **Kein Event** — niemand hat es geclaimt, niemand cached |

Resolver: `ProjectService.findByTenantAndName(tenantId, projectId).getHomeNode()`.
`ClusterService.resolveEndpoint(homeNode)` für Address-Lookup.

## 5. DocumentChangeDispatcher — Queue + Batch

Schutz gegen Bursts (Kit-Install mit Dutzenden Documents, Bulk-Edit, RAG-Reindex
o.ä.). Single-Pod-Routing geht sync; nur Remote-Targets durch die Queue.

```java
@Component
class DocumentChangeDispatcher {
    private final BlockingQueue<RemoteChange> queue =
            new ArrayBlockingQueue<>(QUEUE_CAPACITY);   // z.B. 10_000
    private final ExecutorService worker =
            Executors.newSingleThreadExecutor(threadFactory("document-change-dispatcher"));
    // Worker-Loop:
    //   1. queue.take() blockt auf erstes Item
    //   2. queue.drainTo(batch, MAX_BATCH, DRAIN_TIMEOUT_MS)
    //   3. group by endpoint, coalesce by (tenantId, projectId, path) — letztes op gewinnt
    //   4. POST /internal/document/changed pro Target
    //   5. Outcome-Metric
}
```

**Verhalten:**
- **Enqueue full** → `queue.offer(change)` returnt false → drop, warn-log,
  Metric `vance.document.routing` `outcome=dropped`.
- **Coalescing** pro Batch via `LinkedHashMap<Key, RemoteChange>` — wenn 50
  Events für denselben Pfad in 50 ms reinkommen, fließt ein Event raus.
  Cache-Refresh ist idempotent, „letzter Stand gewinnt" ist korrekt.
- **Single Worker** preserved FIFO pro Target. Wichtig falls Upsert+Delete
  schnell hintereinander für denselben Pfad: Reihenfolge bleibt.
- **POST-Fehler** (Connection refused, 5xx, Timeout) → warn-log + Metric
  `outcome=failed`. Kein Retry — Pod taucht ggf. weg, kommt wieder, lädt
  beim Bootstrap frisch.
- **Graceful Shutdown** (`@PreDestroy`): `worker.shutdown()` +
  `awaitTermination(3 s)`. Restliche Queue darf droppen.

### 5.1 Wire-Format

```http
POST /internal/document/changed
Headers:
  X-Vance-Internal-Token: <shared secret>
  Content-Type: application/json

{
  "events": [
    {
      "op": "UPSERT",
      "tenantId": "acme",
      "projectId": "_tenant",
      "path": "_vance/server-tools/zoho_imap.yaml",
      "documentId": "6a0c..."
    }
  ]
}
```

Response: `200 OK`, leerer Body. Reines ACK — Listener-Fehler bleiben lokal,
kein 207-Partial-Status.

`DocumentChangedInternalController` (neu, in `vance-brain`):
- `@RestController`, `@RequestMapping("/internal/document")`.
- Wird vom bestehenden `InternalAccessFilter` geschützt (gleiches Path-Präfix
  `/internal/*` wie `cluster/bring` etc.).
- Body validiert Felder, dann pro Event `publishEvent(new
  RoutedDocumentChangedEvent.Upserted(...))` lokal.

### 5.2 HTTP-Client

`HttpDocumentChangedClient` Bean parallel zu `HttpClusterBringClient`:
- `RestClient` mit `connectTimeout=3s`, `readTimeout=15s` (Refresh-Operationen
  sollten schnell sein, langer Timeout würde nur die Queue blockieren).
- Default-Header `X-Vance-Internal-Token: <vance.internal.token>`.
- `endpoint`-Auflösung pro POST via `ClusterService.resolveEndpoint(nodeName)`.

## 6. Sicherheit

- **Trust-Model:** Internal-Token = Cluster-intern, kein User-Subject. Wer den
  Token kennt, ist Pod im selben Vance-Cluster.
- **Kein Privilege-Escalation:** Der Endpoint kann ausschließlich
  `RoutedDocumentChangedEvent` firen. Keine Document-Writes, keine
  User-Permission-Mutations. Listener-Kontrakt (§7) wird in PR-Review-Checkliste
  aufgenommen.
- **Bereits geprüfte Komponenten:** `InternalAccessFilter` und Token-Pfad
  existieren produktiv unter `/internal/cluster/*` und `/internal/insights/*`.

## 7. Listener-Kontrakt

Für jeden `@EventListener` auf `RoutedDocumentChangedEvent`:

1. **Idempotent.** Mehrfach-Empfang desselben Events darf keinen abweichenden
   Effekt haben — Worst Case: Refresh läuft doppelt. Coalescing minimiert das,
   garantiert es aber nicht (cross-Pod fan-out).
2. **Write-frei.** Listener dürfen `DocumentService.upsertText` o.ä. **nicht**
   aufrufen. Sonst entsteht Re-Entry-Schleife (Listener triggert Write triggert
   Event triggert Listener). Wer einen Sekundär-Effekt schreiben muss (z.B.
   RAG-Index aktualisieren), läuft über eine separate Schiene, nicht über
   `RoutedDocumentChangedEvent`.
3. **Fängt eigene RuntimeExceptions.** `try { … } catch (RuntimeException ex) {
   log.warn("…", ex); }` — sonst kann ein kaputter YAML einen Document-Write
   beenden (lokaler Pfad) bzw. den Dispatcher zerschießen (remote-empfangen).
4. **Path-Präfix-Filter zuerst.** Frühe Aussortierung: jeder Listener prüft
   `event.path().startsWith(SEIN_PREFIX)` und returnt, bevor er irgendwas tut.
   Path-Konstanten leben in der Loader-Klasse des jeweiligen Subsystems
   (`ServerToolLoader.SERVER_TOOL_PATH_PREFIX` ist schon da; analog für die
   anderen).
5. **Keine User-scope-Mutationen.** Refresh = read-only-Operation auf Caches,
   die aus Mongo neu laden. Wenn ein Listener jemals etwas User-spezifisches
   tun will, geht das nicht über diesen Event (siehe §6).

## 8. Metriken

`MetricService` (existiert, `vance-shared.metric`), Naming per CLAUDE.md-Konvention
`vance.<bereich>.<thing>`, lowercase, dotted:

| Name | Typ | Tags | Was |
|---|---|---|---|
| `vance.document.events.published` | Counter | `op={upsert,delete}` | DocumentService-Publish-Rate |
| `vance.document.routing.classified` | Counter | `target={self,remote,none,broadcast}` | Router-Entscheidungen |
| `vance.document.routing.dispatched` | Counter | `outcome={success,failed,dropped}` | Pro Remote-POST-Versuch |
| `vance.document.routing.queue.size` | Gauge | — | Dispatcher-Queue-Füllstand |
| `vance.document.routing.batch.size` | DistributionSummary | — | Items pro Remote-POST |
| `vance.document.routing.coalesced` | Counter | — | Wegfallende Duplikate pro Batch |

Keine Cardinality-Explosion: keine TenantIds / ProjectIds / Pfade als Tag.

## 9. Inkremente / PR-Schnitt

**PR 1 — Infrastruktur + ServerTool-Listener (Beweis-of-Concept).**
- Event-Typ in `vance-shared`.
- Publish in `DocumentService`.
- Router, Dispatcher, HTTP-Client, Internal-Controller in `vance-brain`.
- `ServerToolDocumentListener` migriert; expliziter `refreshOne`-Call in
  `ServerToolService.writeAndRefresh`/`delete` entfernt.
- Tests: Router-Klassifikation (Tabelle aus §4), Dispatcher-Coalescing,
  Dispatcher-Overflow-Drop, End-to-End-Test: Documents-Editor-API-Write auf
  `_vance/server-tools/zoho_imap.yaml` → `service.listAll(mail-assistant)` sieht
  frischen Stand ohne expliziten `ServerToolService.update`-Call.

**PR 2 — UrsaScheduler-Listener.**
- Analog. Eigener Listener, Path-Präfix aus dem Scheduler-Modul.
- Test analog.

**PR 3 — UrsaHook-Listener.**
- Analog.

**PR 4 — Recipe-Cache-Listener.**
- Analog.

**PR 5 — AiModelsRegistry-Listener (für `ai-models.yaml`-Overrides).**
- Analog.

Reihenfolge nicht hart — sobald PR 1 steht, sind 2-5 parallelisierbar.

## 10. Test-Plan

### Unit-Tests (PR 1)
- `DocumentChangeRouterTest`:
  - `_tenant`-Path → broadcast.
  - `_vance`-Path → broadcast.
  - `_user_foo`-Path → none.
  - Project mit `homeNode == self` → self only.
  - Project mit `homeNode == remote-live` → remote only.
  - Project mit `homeNode == remote-stale` → self + warn.
  - Project mit `homeNode == null` → none.
- `DocumentChangeDispatcherTest`:
  - Single Event → ein POST.
  - 100 Events für selben Pfad → 1 POST (Coalescing).
  - Queue voll → `offer()` returnt false → drop-Counter +1, kein Throw.
  - Worker-Shutdown drainiert ohne Throw.
- `ServerToolDocumentListenerTest`:
  - Pfad mit Präfix → `refreshOne` aufgerufen.
  - Pfad ohne Präfix → kein Call.
  - `refreshOne` wirft → Listener loggt, throw nicht hoch.

### Integration-Test (PR 1, Spring-Context)
- Documents-Editor schreibt YAML auf `_vance/server-tools/zoho_imap.yaml` mit
  `readonly: false` → ohne expliziten `ServerToolService`-Call →
  `service.listAll("acme", "mail-assistant")` enthält 7 IMAP-Tools.
- Bisheriger Tools-Editor-Pfad (`ServerToolService.update`) funktioniert
  weiter (ohne Doppel-Refresh): Test-Assertion auf einmaliger `refreshOne`-Call.

### Manuell (vor PR 1 merge)
- Brain lokal starten, Documents-Editor öffnen, IMAP-YAML editieren mit
  `readonly: false` + save, im Cortex `vance.tools.call('zoho_imap__set_seen', …)`
  ausführen, muss klappen ohne Brain-Restart.

## 11. Offene Punkte

Keine — alle Fragen aus dem Planungs-Dialog (2026-06-17) geklärt:
- Internal-Token statt JWT: bestätigt, sicher solange Listener-Kontrakt
  eingehalten wird (§7).
- Cascade-Broadcast bei System-Project-Writes: bestätigt, an alle Live-Pods.
- `homeNode == null`: kein Event (weder lokal noch remote).
- PR-Schnitt: Infrastruktur + erster Konsument zusammen in PR 1, danach
  inkrementell pro Konsument.

## 12. Referenzen

- `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/cluster/ClusterService.java`
  — `selfNodeName`, `resolveEndpoint`, `liveClusterPods`.
- `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/cluster/HttpClusterBringClient.java`
  — Vorlage für Internal-Token-HTTP-Client.
- `repos/vance/server/vance-shared/src/main/java/de/mhus/vance/shared/project/ProjectDocument.java`
  — `homeNode`-Feld.
- `repos/vance/server/vance-shared/src/main/java/de/mhus/vance/shared/document/DocumentService.java`
  — Publish-Stelle.
- `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/servertool/ServerToolRegistry.java`
  — Erster Konsument; `refreshOne`-Hook bereits vorhanden, wird per Listener
  getriggert.
- CLAUDE.md → Metrik-Naming-Konvention.
- `planning/project-home-cluster-refactor.md` — `homeNode`-Mechanik.
