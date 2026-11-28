# Vancetope — Lease-System (Resource Leases)

> **Stand Vancepire:** Es gibt genau einen Server-Prozess und keine Admin-Shell. Pod-gebundene Holder, Weiterleitung zwischen Pods und `lease`-Kommandos beschreiben Vancetope; die Lease-Oberfläche in Insights gibt es.

> Verbindliche Produktreferenz für das begrenzte, faire Teilen knapper
> Ressourcen über alle Tenants hinweg. Planung + Design-Historie:
> [`../../planning/archive/lease-system.md`](../../planning/archive/lease-system.md).
> Implementierungsdoku (AI-Sicht): `readme/lease-system.md`.
> Siehe auch: [settings-system](settings-system.md) (Scope-Cascade),
> [server-tools](server-tools.md) (`mcp_server`-Tools, `lease`-Parameter),
> [mcp-tool-routing](mcp-tool-routing.md), damogran-system

---

## 1. Was das System ist — und was nicht

Ein **Lease** ist ein Slot auf einer logischen Ressource
(`tex2pdf`-Kompilierung, Browser-Session eines MCP-Servers,
Workspace-Compose-Run). Die gleichzeitige Nutzung wird über **vier
Quota-Ebenen** begrenzt, die als Trichter stapeln:

| Ebene | Scope |
|---|---|
| `global` | über alle Tenants — die Decke der Ressource |
| `tenant` | pro Tenant — Fairness **auf** der Ressource |
| `project` | pro Projekt — Fairness **im** Tenant |
| `user` | pro User — z.B. genau eine aktive Browser-Session |

Eine Acquisition muss auf **jeder konfigurierten Ebene** einen freien Slot
bekommen (Prüfreihenfolge eng → weit: user → project → tenant → global);
Ebenen ohne Cap sind Durchlauf. `cap: 1` ergibt ein exklusives Lease.

**Was es nicht ist:**

- **Keine Deployment-Topologie.** Die Ebenen sind Quota-Scopes auf
  logischen Ressourcen. Wie oft eine Ressource physikalisch deployt ist,
  ist irrelevant — k8s regelt die Node, das Lease-System regelt die
  Zulassung.
- **Keine Zugangskontrolle.** Das Lease ist eine freiwillige Absprache
  unter kooperativen Konsumenten. Wer die Konsumenten-Config schreiben
  darf, kann das Lease abschalten oder umgehen — akzeptiert. Schutz gegen
  Missbrauch liefern die Ressource selbst (Rate-Limit, 429) und k8s.

**Multi-Pod:** Der Brain ist multi-pod-fähig; aller Lease-State liegt in
MongoDB (`resource_lease_counters`, `resource_lease_holders`).
In-memory-Sperren decken einen Pod ab und reichen hier nicht.

## 2. Lease-Definitionen — Config-Dokumente

**Nichts am Lease ist im Konsumenten hart codiert.** Eine
Lease-Definition ist ein YAML-Dokument am Pfad
`_vance/config/lease/<name>.yaml`:

```yaml
name: tex                 # muss zum Dateinamen passen
resource: tex2pdf         # Counter-Key (Default: name)
levels:
  global: 6
  tenant: 3
  project: 1
  user: 1                 # alle vier optional; keines = NOOP-Lease
ttlSeconds: 120
waitMs: 10000
```

**Vier Schichten**, feldweise aufgelöst (nicht erstes-Dokument-gewinnt):

1. **classpath** — `vance-defaults/_vance/config/lease/<name>.yaml`
   (Add-on-Defaults, z.B. tex-Add-on)
2. **System** — Tenant `_vance`, Projekt `_tenant` (Operator-Overrule)
3. **Tenant** — Tenant des Holders, Projekt `_tenant`
4. **Project** — Tenant + Projekt des Holders

**Feld-Eigentum** (spezifischste erlaubte Schicht gewinnt):

| Feld | erlaubte Schichten |
|---|---|
| `levels.global` | classpath → System — ein Tenant kann die Decke aller nicht anheben; Einträge tieferer Schichten werden ignoriert |
| `resource` | classpath → System → Tenant — ein Projekt landet nicht unbeabsichtigt auf einem eigenen Counter |
| `levels.tenant` | classpath → System → Tenant |
| `levels.project`, `levels.user`, `ttlSeconds`, `waitMs` | alle vier |

Die gemergte Definition wird pro `(tenant, project, name)` gecacht und
über die Document-Change-Event-Kette invalidiert (lokal und cross-pod;
System-Schicht-Writes droppen den Namen überall).

**Fail-closed bei kaputter Config:** Eine Schicht, die nicht lesbar ist
(Store-Fehler) oder nicht parst (kaputtes YAML, nicht-numerischer Wert,
Cap < 1), lässt den Load mit `LEASE_UNAVAILABLE` scheitern — und es wird
nichts gecacht. Eine stillschweigend übersprungene Schicht könnte genau
den Cap tragen, der die Ressource schützt. Caps sind ≥ 1 (`cap: 0` würde
nicht sperren, sondern den Counter beim ersten Acquire anlegen); wer eine
Ressource abschalten will, sagt das am Konsumenten (`tex.lease: none`).
Lease-Namen sind Pfadsegmente und folgen `[A-Za-z0-9][A-Za-z0-9_-]{0,63}`.

**Konsumenten-Referenzierung** — zwei Formen:

1. **Name-Referenz** — die Konsumenten-Config nennt nur den Namen:
   tex: Setting `tex.lease` (`none`/leer = kein Lease, Default `tex`);
   `mcp_server`-Tool-Config: Parameter `lease: browser`. Gleicher Name =
   geteilter Trichter.
2. **Inline-Definition** — MCP-Configs dürfen eine Lease-Config inline
   tragen (`lease: { name: …, levels: { … } }`); inline heißt: keine
   Schichten, kein Merge. `name` ist Pflicht. Weil die Tool-Config meist
   projekt-schreibbar ist, gilt für inline dasselbe Feld-Eigentum wie für
   die Project-Schicht: nur `levels.project`, `levels.user`, `ttlSeconds`,
   `waitMs`. `resource`, `levels.global` und `levels.tenant` werden
   abgelehnt, und der Counter liegt auf einer projekt-privaten Ressource
   (`mcp-inline:<tenant>/<project>/<name>`) — sonst könnte ein Projekt mit
   `resource: tex2pdf` und hoher `global`-Decke den geteilten Trichter
   aller Tenants belegen. Geteilte Decken gehören in eine Name-Referenz.

## 3. Konsumenten-Vertrag

```java
Lease lease = resourceLeaseService.acquire(LeaseRequest.builder()
        .type("tex")                  // Handler-Typ, vom Konsumenten-Code gesetzt
        .lease("tex")                 // Name-Referenz (oder .inline(def))
        .tenantId(t).projectId(p).userId(u)
        .holderRef(processId)         // konsumentenspezifisch
        .pod(clusterService.selfPodId())
        .podBound(true)              // Ressource stirbt mit dem Pod?
        .build());                    // LeaseBusyException / LeaseUnavailableException

lease.updatePayload(Map.of("jobId", jobId));  // oft erst nach acquire bekannt
lease.check();                                 // JEDER Nutzungsschritt
lease.release();                               // try-with / idempotent
```

- **`acquire`** wartet bis `waitMs` (Poll mit Jitter — wartende Pods
  dürfen nicht im Gleichtakt auf den Counter rennen), dann typisierter
  Fehler `LEASE_BUSY` mit Diagnose (Ressource, Ebene, Belegung). Nie
  unbegrenzt blocken — der Aufruf läuft auf einer Lane. Fail-closed: Ist
  Mongo nicht erreichbar → `LEASE_UNAVAILABLE`, die Ressource wird nicht
  ungeschützt benutzt. Ein Typ ohne registrierten Handler wird abgelehnt
  (der Reaper muss später dispatchen können).
- **`check()` — Check-at-Use:** bei **jedem Nutzungsschritt** aufrufen.
  Wirft `LEASE_LOST`, wenn das Lease verloren wurde (Idle-Reap/Pod-Reap),
  und wirkt gleichzeitig als Touch: `lastSeenAt = now` — die TTL-Uhr
  läuft ab der letzten Nutzung, nicht ab der Acquisition. Keine
  Background-Heartbeat-Timer.
- **TTL-Invariante pro Konsument:** TTL > längster Abschnitt zwischen
  zwei `check()`-Aufrufen. Ein Poll-Loop hält sein Lease durch sein
  eigenes Pollen am Leben.
- **NOOP-Pfad:** kein Lease referenziert oder keine Caps konfiguriert →
  `acquire` liefert `Lease.NOOP` ohne jeden Mongo-Traffic.

## 4. Speicher-Modell (MongoDB)

**`resource_lease_counters`** — ein Doc pro `(ressource, ebene, scope)`,
`_id = <resource>|<level>|<scope>`; der User-Scope ist `tenant/user`
(projektübergreifend — „eine Browser-Session pro User" multipliziert sich
nicht mit der Projektzahl). Acquisition ist ein atomares
Conditional-Update **ohne** Upsert: trifft der Filter `count < cap`, wird
inkrementiert; trifft er nicht, ist die Ebene voll — es sei denn, das Doc
existiert noch nicht. Dann legt ein reiner `_id`-Upsert es mit `count: 0`
an und das Conditional-Update läuft ein zweites Mal. Ein Upsert *im*
Conditional-Update wäre falsch: bei gleichzeitiger Erstnutzung kollidiert
der Insert des Verlierers mit der `_id`, und Mongo wiederholt solche
Upserts nur bei reinem `_id`-Gleichheitsfilter — der Verlierer meldete
fälschlich Busy.

**`resource_lease_holders`** — ein Doc pro gehaltenem Lease (Holder
zuerst: PENDING → pro Ebene Counter-Inc **dann** `$push` des Keys in
`levels` → HELD). Ein erhöhter Counter existiert nie ohne Holder-Doc, das
davon weiß. `lastSeenAt`/TTL laufen über **Mongo-Serverzeit**
(`$currentDate` schreiben — auch beim Anlegen, der Holder entsteht per
Upsert —, `$$NOW` im Reap-Filter) — Reaper und Holder liegen auf
verschiedenen Pods. Kein Mongo-TTL-Index: Löschen muss die Counter
mitbuchen. Ein Touch zählt als „noch gehalten", wenn er das Doc
**trifft** (matched), nicht wenn er es ändert: zwei Touches in derselben
Millisekunde schreiben denselben Wert, Mongo meldet `nModified = 0`.

**Rollback:** Scheitert ein Versuch — Ebene voll *oder* Store-Fehler
mitten im Trichter —, löscht er sein Holder-Doc und bucht die schon
genommenen Ebenen zurück; ein halb gebuchter Holder würde einen
Cap-1-Slot sonst ein ganzes TTL blockieren. Nur wer das Holder-Doc
löscht, bucht ab: hat ein Reaper es schon genommen, hat er die
eingetragenen Ebenen abgebucht, der Rest bleibt dem Reconcile.

**Release** = `findOneAndDelete` auf dem Holder-Doc, danach Dekrement der
eingetragenen Ebenen — nur wer das Doc löscht, bucht ab; Release und
Reaper sind dadurch idempotent.

**Reconcile:** zwischen Counter-Inc und Level-Push (und zwischen Delete
und Dekrement) bleibt ein Crash-Fenster. Der periodische Sweep rechnet
die Counter aus den Holder-`levels` neu und korrigiert Abweichungen —
nur Counter, deren `updatedAt` älter als ein Sicherheitsabstand
(`vance.lease.reconcile-safety-ms`, Default 60 s) ist, und nur, wenn
`count`/`updatedAt` seit dem Lesen unverändert sind. Counter, die kein
Holder mehr bucht, löscht der Reconcile statt sie zu nullen — sonst bliebe
pro User/Projekt ein ruhendes Doc für immer liegen; die nächste
Acquisition legt es neu an.

## 5. Reap — zwei Gründe

| Grund | Auslöser | Wirkung |
|---|---|---|
| **Idle** | `lastSeenAt + ttlSeconds < $$NOW` | Holder-Doc löschen, Counter abbuchen, Handler-Dispatch (§6) |
| **Pod tot** | Holder-Pod laut `ClusterService`-Kriterium tot (dasselbe wie Projekt-Ownership: nicht stopped, nicht stale) | **alle** Leases des Pods sofort freigeben; die TTL ist nur noch für Idle zuständig |

Der Reap läuft als lazy Sweep bei `acquire` (nur Idle, nur die betroffene
Ressource) plus `@Scheduled`-Sweep (`vance.lease.reap-interval`, Default
30 s; Idle + Pod tot + Reconcile). Durch die Delete-Idempotenz ist es
egal, wie viele Pods gleichzeitig reapen. **Beide Wege dispatchen die
Handler** (§6): der lazy Sweep reicht seine Holder über das
`LeaseRevocationListener`-SPI (shared) an den `LeaseRevocationDispatcher`
(brain), der sie asynchron durch dieselbe Matrix schickt — der
acquirende Thread wartet weder auf Handler noch auf einen Pod-POST.
Gerade der lazy Reap ist der häufige Fall (ein anderer Pod will den
Slot); ohne Dispatch liefe die Ressource weiter.

## 6. Lease-Typen und Handler

Ein freigegebenes Lease benachrichtigt den Konsumenten nicht von selbst
— ein Reap, der nur den Slot zurückbucht, lässt die Ressource weiterlaufen
(Chromium im Container, Compile-Poll) und der Counter zählte Ansprüche
statt Instanzen. Deshalb hat **jeder Lease-Typ einen `LeaseHandler`**
(Spring-Bean; Interface in `vance-shared`, Registry in `vance-brain`):

- **Typ und `podBound` setzt der Konsumenten-Code** (LeaseRequest), nicht
  die Config — nur der Code weiß, was er aufräumen muss. `podBound=true`
  heißt: die Ressource lebt im Holder-Pod und stirbt mit ihm.
- **`payload`** im Holder-Doc trägt, was der Handler zum Aufräumen braucht
  (mcp: Endpoint + `Mcp-Session-Id`; tex: Job-Id) — nachträglich
  aktualisierbar, weil Werte oft erst nach dem Acquire bekannt sind.
- **Ein reguläres `release()` ruft den Handler nicht** — der Holder räumt
  seine Ressource selbst ab. `onRevoked` läuft nur bei Widerruf.

**Dispatch-Matrix** (`podBound` wird beim Acquire ins Holder-Doc
geschrieben, damit der Reaper ohne den Handler entscheiden kann):

| Fall | Verhalten |
|---|---|
| Holder-Pod lebt (dieser Pod) | Handler lokal |
| Holder-Pod lebt (fremder) | interner POST `/internal/lease/revoked` (Muster Document-Change-Events); POST-Fehlschlag gilt als „nicht erreichbar" → Pfad darunter |
| Holder-Pod tot + `podBound` | nur freigeben — die Ressource ist mit dem Pod gestorben |
| Holder-Pod tot + nicht `podBound` | Handler läuft auf dem Reaper-Pod mit dem Payload (z.B. DELETE der Remote-Session) |

**„Pod lebt" hat genau eine Definition** (`LeasePodLiveness`), die
Sweeper (Pod-tot-Reap), Dispatcher und die Betriebssicht (§9) teilen: das
Kriterium der Projekt-Ownership (`ClusterService.resolveEndpointByPodId` —
nicht stopped, nicht stale, Endpoint bekannt), und **der eigene Pod lebt
immer** — er führt die Prüfung offensichtlich aus. Ein (noch) fehlender
oder verspäteter eigener Heartbeat-Eintrag macht ihn weder zum Reap-Ziel
seiner eigenen Leases noch lässt er den lokalen Handler einer
`podBound`-Ressource ausfallen, die hier noch läuft.

Eine verlorene Benachrichtigung ist zusätzlich durch `check()`
abgesichert: der Holder bekommt beim nächsten Schritt `LEASE_LOST`.

**Modul-Schnitt:** Speicherung, Counter, Idle-Reap und Reconcile in
`vance-shared` (`ResourceLeaseService` — braucht nur Mongo);
Pod-tot-Erkennung, Handler-Registry, Dispatcher, Weiterleitung und
interner Controller in `vance-brain` (`ClusterService` und der
Cross-Pod-Controller leben dort; shared hat keine Web-Endpoints). Die
Naht ist `LeaseRevocationListener`: shared kennt nur das Interface, brain
liefert die Implementierung; ohne sie (anus) wird ein Reap nur geloggt.

## 7. Konsumenten

**tex2pdf (`vance-addon-brain-tex`)** — Typ `tex`, Setting `tex.lease`,
gebündelte Default-Definition
(`vance-defaults/_vance/config/lease/tex.yaml`: global 6, tenant 3,
project 1). `acquire` vor dem Submit, `updatePayload(jobId)` danach,
`check()` in jeder Poll-Iteration, `release` am Ergebnis. Überlast
erscheint als `LEASE_BUSY` statt remote 429. Handler `tex` ist
`podBound` (der Poll-Zustand lebt im Pod): `onRevoked` markiert den
**laufenden** Poll-Loop abgebrochen (`TexCompileTracker`: der Loop
meldet sich an und ab, ein Widerruf nach Loop-Ende hinterlässt nichts);
der Remote-Job selbst kann nicht abgebrochen werden (kein
Cancel-Endpoint) und läuft serverseitig aus. Der Compile trägt den User
des Damogran-Runs, damit `levels.user` greift; ein Store-Fehler bei
`check()` endet als Fehler-Result wie jeder andere Compile-Fehler.

**Browser-Session (Brain-MCP-Client)** — Typ `mcp`, Parameter `lease` an
der `mcp_server`-Tool-Config. Das Lease hängt am **Session-Lebenszyklus
in `McpConnection`** (nicht am Pool — `ensureInitialized` re-opened nach
`close()` stillschweigend): acquire beim Session-Open, Payload
(Endpoint + Session-Id) nach `initialize`, check bei jedem
`tools/call`, release beim Close. Die Brücke ist das schmale
`SessionGuard`-Interface in `vance-toolpack` (kein Spring, kein Mongo) —
der Brain implementiert es lease-backend, foot bekommt keins.
`podBound` folgt dem Transport (stdio: Subprozess stirbt mit dem Pod;
HTTP: Session lebt im fremden Server). Ein Fehlschlag nach dem Acquire
(Transport-Open, Handshake, Payload-Update) gibt das Lease sofort zurück.

`LEASE_LOST` beim `tools/call` schließt die Session
(`McpSessionRevokedException` über das `SessionGuard`-Interface); der
nächste Call öffnet eine neue und acquired neu — sonst scheiterte die
Connection bis zur Pool-Invalidierung bei jedem Call.

Handler `mcp`, zwei Fälle:

- Die Session liegt im Pool dieses Pods **und hält noch das widerrufene
  Lease** (Token-Abgleich) → Pool-Connection schließen. Ein verspäteter
  Widerruf für eine inzwischen neu geöffnete Session schließt nichts.
- Holder-Pod tot, nicht `podBound` (HTTP) → der Reaper-Pod lädt die
  Tool-Config über die Cascade (Payload: Tool-Name, Endpoint, Session-Id)
  und schickt den Session-DELETE **mit der konfigurierten Auth**. Zeigt
  das Tool inzwischen auf einen anderen Endpoint, unterbleibt der DELETE.

**Workspace-Compose-Run** — v2-Kandidat: exklusives Lease (Cap 1) pro
`(tenant, project, workspace-name)` um den ganzen Run; `withLabelLock`
sichert heute nur das Provisioning, der Run danach läuft ungeschützt im
geteilten Verzeichnis.

**Voraussetzung (mitgeliefert, unabhängig vom Lease):**
`McpHttpTransport.close()` sendet den Session-Terminations-DELETE mit dem
`Mcp-Session-Id`-Header und derselben Auth wie die Requests der Session —
vorher blieb die serverseitige Session bei jedem Connection-Abbau
(Pool-Invalidate, OAuth-Disconnect, Shutdown) unbenutzt liegen, und ein
anonymer DELETE scheitert an jedem authentifizierten Server.

## 8. Metriken

`vance.lease.acquire{resource,outcome=success|busy|noop|unavailable}`,
`vance.lease.check{resource,outcome=ok|lost}`,
`vance.lease.release{resource,outcome=ok|already-released|error}`,
`vance.lease.reap{reason=idle|pod|revoke}`, `vance.lease.reconcile{outcome=corrected}`.
Tags low-cardinality; keine Tenant-/User-Ids als Tag.

## 9. Betrieb — Sicht und Widerruf

Zwei Flächen, getrennt nach **Reichweite**:

| Fläche | Reichweite | Lesen | Handeln |
|---|---|---|---|
| Insights → **Leases** (Web-UI) | der eigene Tenant, `Tenant`/`ADMIN` | Holder des Tenants; Counter der Ebenen `tenant`/`project`/`user` | Widerruf eines Holders des Tenants |
| anus `lease …` | alle Tenants | Holder, Counter inkl. `global`, gemergte Definition | Widerruf eines Holders oder aller Holder eines Pods, Reaper-Runde, Reconcile |

**Die `global`-Ebene gehört keinem Tenant.** Ihre Belegung summiert alle
Tenants und erscheint deshalb nur in anus. Ein Widerruf über Insights
trifft nur einen Holder des Pfad-Tenants — Tokens sind global, die
Tenant-Bindung sitzt im Lösch-Filter, nicht im Client.

**Widerruf ist ein Reap auf Entscheidung des Operators**, kein
`release`: Holder-Dokument weg, gebuchte Ebenen zurück, dann läuft der
Handler des Typs über denselben `LeaseRevocationDispatcher` wie beim
Sweep (§5, `podBound`-Matrix). Nur den Slot freizugeben ließe die
Ressource laufen. Der Holder selbst merkt es beim nächsten `check()`
(`LEASE_LOST`). Metrik: `vance.lease.reap{reason=revoke}`.

**anus liest direkt aus Mongo, widerruft über den Brain**
(`/internal/lease/admin/…`, Shared-Secret): nur der Brain hat
Handler-Registry und Pod-Routing. `--force` widerruft ohne Brain direkt
in Mongo — für den Fall, dass keiner erreichbar ist. Dann läuft **kein**
Handler: der Slot ist frei, der Holder scheitert beim nächsten `check()`,
eine Ressource in einem Fremdsystem (Remote-MCP-Session eines toten Pods)
bleibt ihrem eigenen Ablauf überlassen. Die Ausgabe sagt das.

Commands: `lease list` (Filter Tenant/Ressource/Pod/Typ), `lease show`,
`lease counters` (mit `BOOKED` = Zahl der Holder, die den Counter buchen,
und Drift-Markierung), `lease definition` (gemergte Definition wie eine
Acquisition im Scope sie sähe — Cache vorher verworfen, anus hängt nicht
an der Change-Event-Kette), `lease revoke`, `lease revoke-pod`,
`lease sweep` (eine Reaper-Runde jetzt, mit Handlern), `lease reconcile`
(Counter-Drift, braucht keinen Brain und keinen Handler).

**Drift sichtbar machen statt verstecken:** Beide Flächen zeigen neben
dem Counter-Stand die Zahl der Holder, die ihn buchen — die Größe, auf
die Reconcile korrigiert. Ein Unterschied ist Drift aus einem
Crash-Fenster, kein Anzeigefehler.
