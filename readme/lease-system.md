# Lease-System (Resource Leases) — Implementierung

> Implementiert 2026-10-14. Verbindliche Referenz:
> [`specification/public/lease-system.md`](../specification/public/lease-system.md),
> Planung + Design-Historie (inkl. verworfener Wege):
> [`../planning/archive/lease-system.md`](../planning/archive/lease-system.md).

## Was gebaut wurde

Ein generisches Lease-System für geteilte Ressourcen: begrenzte
gleichzeitige Nutzung über einen Quota-Trichter aus vier Ebenen
(global → tenant → project → user, geprüft eng → weit), komplett über
MongoDB, mit Check-at-Use-TTL, Idle-Reap,
Handler-Dispatch bei Widerruf und Reconcile gegen Counter-Drift.

Erste Konsumenten:

- **tex2pdf** (rbehzadan-Executor im tex-Addon): begrenzt gleichzeitige
  Compiles; Überlast erscheint als `LEASE_BUSY` statt remote 429.
- **MCP-Browser-Session** (`mcp_server`-Tools mit `lease`-Parameter): das
  Lease hängt am Session-Lebenszyklus, die Decke begrenzt parallele
  Sessions (z.B. Playwright-MCP-Chromium-Instanzen).

Mitgeliefert: `McpHttpTransport.close()` sendet jetzt den
Session-Terminations-DELETE (`Mcp-Session-Id`) — unabhängig vom Lease ein
echter Leak-Fix (die serverseitige Session blieb bei jedem
Connection-Abbau liegen).

## Bausteine und Orte

| Baustein | Ort |
|---|---|
| Kern (Acquire-Funnel, Check, Release, Idle-/Pod-Reap, Reconcile) | `vance-shared` `de.mhus.vance.shared.lease.ResourceLeaseService` |
| Definitions-Auflösung (4 Schichten, feldweiser Merge, Cache) | `de.mhus.vance.shared.lease.LeaseDefinitionLoader` |
| Mongo-Docs | `resource_lease_counters`, `resource_lease_holders` (Indices per Mapping-Kontext, keine Migration nötig) |
| Handler-Interface | `de.mhus.vance.shared.lease.LeaseHandler` (+ `LeaseHolderInfo`, `LeaseRequest`, `Lease`, Exceptions) |
| Revoke-SPI für Reaps im Service (lazy Reap) | `de.mhus.vance.shared.lease.LeaseRevocationListener` |
| Registry, Dispatcher (Matrix), Sweeper, interner Revoke-Controller/Client, Cache-Listener | `vance-brain` `de.mhus.vance.brain.lease` (`LeaseRevocationDispatcher` implementiert das SPI) |
| SessionGuard-Schnittstelle | `vance-toolpack` `de.mhus.vance.toolpack.mcp.SessionGuard` + `McpSessionRevokedException` (Brain implementiert) |
| MCP-Wiring | `de.mhus.vance.brain.tools.mcp` (`McpLeaseSupport`, `McpLeaseHandler`, Pool/Factory) |
| tex-Konsument | `vance-addon-brain-tex` (`Tex2PdfRbehzadanExecutor`, `TexLeaseHandler`, `TexCompileTracker`, gebündeltes `vance-defaults/_vance/config/lease/tex.yaml`) |

## Kernmechaniken (Kurzfassung)

- **Busy-Signal:** Acquisition ist
  `findOneAndUpdate({_id, count: {$lt: cap}}, {$inc: 1})` **ohne** Upsert —
  `null` heißt voll. Fehlt das Doc (Erstnutzung, oder vom Reconcile
  gelöscht), legt ein reiner `_id`-Upsert es mit `count: 0` an, dann ein
  zweiter Versuch. Ein Upsert im Conditional-Update hätte bei
  gleichzeitiger Erstnutzung falsches Busy erzeugt.
- **Holder zuerst:** PENDING-Holder per Upsert anlegen (Serverzeit für
  `acquiredAt`/`lastSeenAt`) → pro Ebene Inc + `$push` in `levels` → HELD.
  Ein erhöhter Counter existiert nie ohne Holder-Doc; Rollback bei Busy
  **und** Store-Fehler. Reconcile rechnet Counter aus den `levels` neu
  (Sicherheitsfenster `vance.lease.reconcile-safety-ms`, Default 60 s) und
  löscht Counter, die kein Holder bucht.
- **Check-at-Use:** `check()` ist ein Roundtrip
  (`$currentDate(lastSeenAt)`; **matchedCount** 0 → `LEASE_LOST` — nicht
  modifiedCount: zwei Touches in derselben ms ändern nichts) —
  Verlustprüfung und TTL-Touch in einem, ohne Timer.
- **Reap:** Idle über `$expr`/`$$NOW` mit pro-Holder-TTL (denormalisiert),
  über `findOneAndDelete`-Idempotenz. Auch der lazy Reap bei `acquire`
  dispatcht — über `LeaseRevocationListener`, asynchron.
- **Dispatch-Matrix:** Widerrufe werden lokal im Serverprozess an den
  Handler dispatcht.
- **Definitionen:** `_vance/config/lease/<name>.yaml`, feldweiser Merge
  der Schichten classpath → System (`_vance`/`_tenant`) → Tenant →
  Project; `levels.global` nur aus classpath/System, `resource` bis
  Tenant-Schicht. Cache-Invalidierung über die Document-Change-Event-Kette
  (`LeaseDefinitionCacheListener` auf `RoutedDocumentChangedEvent`).
  Fail-closed: unlesbare/kaputte Schicht oder Cap < 1 → `LEASE_UNAVAILABLE`,
  nichts gecacht. Namen: `[A-Za-z0-9][A-Za-z0-9_-]{0,63}`.
- **User-Ebene:** pro `tenant/user`, projektübergreifend.

## Konfigurieren

```yaml
# _vance/config/lease/tex.yaml (System) oder Tenant-/Project-Overrule:
name: tex
resource: tex2pdf
levels: { global: 6, tenant: 3, project: 1 }
ttlSeconds: 120   # > längster Schritt zwischen zwei check()-Aufrufen
waitMs: 10000
```

```yaml
# documents/server-tools/browser.yaml (mcp_server-Tool):
name: browser
type: mcp_server
description: "…"
parameters:
  transport: http
  url: http://playwright-mcp:8931/mcp
  lease: browser            # Name-Referenz …
  # lease: { name: browser-x, levels: { user: 1 } }   # … oder inline
  # (inline nur levels.project/user, ttlSeconds, waitMs — projekt-privater
  #  Counter; geteilte Decken nur per Name-Referenz)
```

tex: Setting `tex.lease` (Default `tex`, `none`/leer = aus), Form-Feld im
`tex-setup`-Setting-Form.

## Betrieb (Spec §9)

- **Insights → Leases** (`LeasesTab.vue`, `useLeases.ts`): Belegung pro
  Ebene des Tenants + Holder mit Pod-Lebendigkeit, Revoke pro Holder.
  REST `GET /brain/{tenant}/admin/leases`,
  `POST /brain/{tenant}/admin/leases/{token}/revoke` (`LeaseAdminController`,
  `Tenant`/`ADMIN`). DTOs `LeaseInsightsDto`, `LeaseHolderInsightsDto`,
  `LeaseCounterInsightsDto`.
- **Brain-Logik** `LeaseAdminService`: Snapshot (Counter mit `booked`),
  `revoke` / `revokePod` = Reap + synchroner Dispatch, `sweep` = eine
  `ResourceLeaseSweeper`-Runde. Für anus: `LeaseAdminInternalController`
  unter `/internal/lease/admin` (`holders/{token}/revoke`,
  `pods/{podId}/revoke`, `sweep`).
- **Shared**: `ResourceLeaseService.revoke(token, tenantId?)` (Tenant im
  Lösch-Filter), `listHolders(tenantId)`, `findHolder`, `listCounters(…)`;
  `LeaseCounter` zerlegt den Counter-Key von rechts und entscheidet die
  Tenant-Zugehörigkeit (`global` gehört keinem).
- **anus** `LeaseCommands` + `AnusLeaseService`: `lease list|show|counters|
  definition|revoke|revoke-pod|sweep|reconcile`; Revokes über den Brain,
  `--force` direkt in Mongo ohne Handler.

## Tests

- Unit (`vance-shared`): `LeaseDefinitionTest` (Caps ≥ 1, Namen),
  `LeaseDefinitionLoaderTest` (Feld-Eigentum des 4-Schichten-Merges,
  fail-closed), `ResourceLeaseServiceTest` gegen `FakeLeaseStore` (ein
  zustandsbehaftetes In-Memory-Modell der beiden Collections inkl.
  matched-vs-modified): Funnel, Erstnutzung, Rollback bei Busy und
  Store-Fehler, lazy-Reap-Dispatch, Check/Payload in derselben ms,
  Release, Reconcile.
- Unit (`vance-brain`): `LeaseRevocationDispatcherTest` (die komplette
  `podBound`-Matrix, sync + async), `ResourceLeaseSweeperTest`,
  `LeaseDefinitionCacheListenerTest`, `McpLeaseSupportTest`,
  `McpLeaseHandlerTest`, `McpLeaseRevocationTest` (Token-Abgleich im Pool,
  Remote-DELETE mit Auth).
- Betrieb: `LeaseCounterTest`, Revoke/Listen in `ResourceLeaseServiceTest`
  (shared), `LeaseAdminServiceTest` (brain), `AnusLeaseServiceTest`,
  `LeaseCommandsRenderingTest` (anus).
- Unit (`vance-toolpack`): `McpConnectionSessionGuardTest`,
  `McpHttpTransportTest` (DELETE mit Auth).
- Unit (tex-Addon): `Tex2PdfRbehzadanExecutorLeaseTest`, `TexCompileTrackerTest`.
- E2E (`qa/ai-test`, `@Tag("it")`): `ResourceLeaseE2ETest` — gegen echte
  Mongo: Cap-1-Busy, Idle-Reap + `LEASE_LOST` + Slot-Recovery,
  Definitions-Cascade mit Event-Invalidierung, Reconcile inkl. Löschen
  leerer Counter, gleichzeitige Erstnutzung eines Counters, Touches in
  derselben Millisekunde.
- Anus-Coverage-Tests: `ResourceLeaseHolderDocument` ist bewusst **kein**
  Project-/User-Datenbestand (ephemer, self-expiring) — eingetragen in
  `NOT_PROJECT_DATA` / `NOT_A_USER_REFERENCE` mit Begründung.

## Bekannte Grenzen (v1)

- Keine Fairness-Queue — Slots first-come (`waitMs` + Jitter).
- Kein Auto-Refetch bei `LEASE_LOST` im Service — Konsumenten-Entscheidung
  an der Call-Site (MCP: der nächste `tools/call` öffnet eine neue Session
  und acquired neu; tex: der Compile endet mit Fehler).
- tex: Der Remote-Job kann nicht abgebrochen werden (kein
  Cancel-Endpoint am rbehzadan-Service) — `onRevoked` bricht nur den
  Poll-Loop ab.
- Workspace-Compose-Run-Lease (Cap 1 pro Workspace) ist v2-Kandidat.
- Offen (ungeprüft): Startet Playwright-MCP Chromium schon bei
  `initialize` oder erst beim ersten Browser-Tool (betrifft, ob die
  Bootstrap-Tool-Listing-Session in `McpToolPackFactory.create` schon
  einen Slot braucht).
