# Lease-System — begrenzte gleichzeitige Nutzung geteilter Ressourcen

> Planungsdokument (2026-10-14). Konzept, entschiedene Vorgaben, Design-
> Historie. **Umgesetzt am 2026-10-14** — verbindliche Referenz:
> [`../../specification/public/lease-system.md`](../../specification/public/lease-system.md),
> Implementierungsdoku: `../../readme/lease-system.md`. Abweichungen vom Plan
> unten in der Historie (Eintrag 4).
>
> Anknüpfung:
> [`server-tools.md`](../../specification/public/server-tools.md)
> (MCP-Server-Tools, Tool-Release-Labels, Cascade §4),
> [`mcp-tool-routing.md`](../../specification/public/mcp-tool-routing.md)
> (Server-Runtime als Heimat brain-erreichbarer MCP-Server),
> [`document-change-events.md`](../../specification/document-change-events.md)
> (Cache-Invalidierung + Muster für den Cross-Pod-POST),
> `damogran-system.md`
> (Workspace-Runs als späterer Konsument),
> tex-Addon `vance-addon-brain-tex` (erster Konsument `tex2pdf`).

## 1. Problem

Mehrere Prozesse, User und Tenants nutzen Ressourcen, deren Kapazität endlich
ist und deren übermäßige gleichzeitige Nutzung das System oder andere Nutzer
degradiert:

| Ressource | Warum begrenzen | Art |
|---|---|---|
| `tex2pdf`-Kompilierung (rbehzadan-Executor) | Container-Kapazität, Submit-Rate-Limit des Services; unbegrenzte Submits enden in 429 | kurz (Submit → Ergebnis) |
| Browser-Session (Playwright-MCP, Server-Tool) | Jede Session hält eine Chromium-Instanz im RAM des Containers | langlebig (Session-Lebenszeit) |
| Workspace-Compose-Run (Kandidat v2) | Parallele Läufe auf demselben Workspace-Verzeichnis kollidieren | mittel (Run-Dauer) |

Der Brain ist multi-pod-fähig. Alles, was Kapazität fair verteilt, muss deshalb
**zentral über die MongoDB** laufen — in-memory-Sperren (Muster
`WorkspaceService.withLabelLock`) decken nur einen Pod ab.

**Nicht** Ziele des Systems:

- **Deployment-Topologie abbilden.** Die Ebenen sind reine **Quota-Scopes auf
  logischen Ressourcen**, nicht „ein Lease pro deploytem Container". Ob eine
  Ressource physikalisch einmal oder zehnmal deployt ist, interessiert das
  Lease-System nicht — k8s regelt die Node, das Lease-System regelt die
  Zulassung.
- **Zugangskontrolle.** Das Lease ist eine **freiwillige Absprache** unter
  kooperativen Konsumenten, keine Sicherheitsgrenze. Wer die Konsumenten-Config
  schreiben darf (Setting, Server-Tool-Dokument), kann das Lease abschalten
  oder umgehen — das ist akzeptiert. Schutz gegen Missbrauch liefern die
  Ressource selbst (Rate-Limit, 429) und k8s, nicht dieses System. Daraus
  folgt: Feld-Eigentum (§4) und Inline-Definitionen sind Ordnungs-, keine
  Sicherheitsregeln.

## 2. Vokabular

- **Ressource**: logischer Name, z.B. `tex2pdf`, `browser-session`,
  `workspace-run`. Optional mit Instanz-Qualifier, wenn ein Konsument
  unterscheiden will (z.B. `browser-session:playwright`).
- **Holder**: der Inhaber eines Leases — identifiziert über
  `(tenantId, projectId, userId, holderRef)`, wobei `holderRef` die
  konsumentenspezifische Instanz ist (Process-Id, Connection-Key, …).
- **Holder-Pod**: der Pod, auf dem der Holder läuft und der den lokalen
  Zustand zur Ressource hält (Pool-Eintrag, Poll-Loop). Bewusst **nicht**
  „Home-Pod" — der ist mit dem `homeCluster` des Projekts belegt; MCP-Pool
  und projektlose Prozesse müssen nicht dort laufen.
- **Lease**: ein Slot an einer Ressource, den ein Holder hält. Cap 1 = exklusiv.
- **Lease-Typ**: die Art des Konsumenten (`mcp`, `tex`, …), bestimmt den
  zuständigen `LeaseHandler` (§8). Gesetzt vom Konsumenten-Code, nicht von
  der Config.
- **Lease-Definition**: die konfigurierte Beschreibung einer Ressource (Caps
  je Ebene, TTL, Wait-Budget) als YAML-Dokument `config/lease/<name>.yaml` —
  siehe §4.

**Abgrenzung:** Es gibt bereits das **Projekt-Lease** (`ProjectLeaseService`,
`ClusterProperties.Lease`) — die Bindung eines Projekts an seinen Home-Pod.
Damit hat dieses System nichts zu tun. Um Verwechslungen in Code, Logs und
Specs zu vermeiden, heißen Klassen und Collections hier `ResourceLease*`
(`ResourceLeaseService`, `resource_lease_counters`, `resource_lease_holders`).

## 3. Ebenen und Quota-Trichter

Vier Ebenen, alle als Scope eines Caps:

| Ebene | Scope des Caps |
|---|---|
| **global** | über alle Tenants |
| **tenant** | pro Tenant |
| **project** | pro Projekt |
| **user** | pro User (Ebene im Modell v1; enforcement erst, wo ein Konsument sie braucht) |

Wo welches Cap steht, ist keine Frage von Settings oder Code, sondern der
Lease-Config-Dokumente — siehe §4.

**Trichter-Semantik:** Eine Acquisition muss auf **jeder konfigurierten Ebene**
einen freien Slot bekommen. Ebenen ohne konfigurierten Cap sind Pass-Through.
Effekt:

- Global-Cap = Gesamtkapazität der Ressource (z.B. `tex2pdf` global 6).
- Tenant-Cap = Fairness **auf** der geteilten Ressource: ein Tenant kann die
  globalen Slots nicht allein belegen (z.B. tenant 3 bei global 6).
- Project-Cap = Fairness **im** Tenant: ein parallelisierungshungriger
  Prozess-Sturm (Marvin-Forks, Compose-Batch) nimmt dem Tenant nicht alles weg.
- User-Cap = Decke pro Nutzer (z.B. genau eine aktive Browser-Session) —
  passt zum `McpConnectionPool`, der ohnehin pro User cached.

**Prüfreihenfolge eng → weit:** user → project → tenant → global. Abgelehnte
Requests scheitern im typischen Fall an einer Fairness-Ebene und erzeugen
dann keine Inc/Rollback-Last auf dem heißesten Doc (global). Für Deadlocks ist
die Reihenfolge irrelevant (eine Ressource pro Acquisition, §5), sie muss nur
fest sein.

Cap 1 an jeder Ebene ergibt ein exklusives Lease (Mutex als Spezialfall, kein
eigener Mechanismus).

Keine Fairness-Queue in v1: Slots first-come, Warteschlangen/Fair-Share sind
ein späterer Zusatz, wenn es einen belegbaren Fall gibt.

## 4. Lease-Definitionen — Config-Dokumente, nicht Settings, nicht Code

**Keine Caps im Konsumenten hart codiert.** Eine Lease-Definition ist ein
YAML-Dokument im Document-Store, Pfad `config/lease/<name>.yaml`:

```yaml
name: tex                 # muss zum Dateinamen passen
resource: tex2pdf         # Counter-Key der Ressource (Default: name)
levels:
  global: 6               # Cap über alle Tenants
  tenant: 3               # Cap pro Tenant
  project: 1              # Cap pro Projekt
  user: 1                 # optional, Cap pro User
ttlSeconds: 120
waitMs: 10000
```

**Schichten.** Die Standard-Cascade `DocumentService.lookupCascade` kennt nur
**Project → `_tenant`-Projekt desselben Tenants → classpath
(`vance-defaults/`)**. Für das globale Cap braucht es zusätzlich eine
tenant-übergreifende Schicht: das `_tenant`-Projekt des **System-Tenants**
`_vance` (`TenantService.SYSTEM_TENANT`). Damit gibt es vier Schichten:

| Schicht | Lookup |
|---|---|
| classpath | `vance-defaults/config/lease/<name>.yaml` (Addon-Defaults) |
| System | Tenant `_vance`, Projekt `_tenant` |
| Tenant | Tenant des Holders, Projekt `_tenant` |
| Project | Tenant + Projekt des Holders |

Feldweise Auflösung braucht **jede Schicht einzeln** (nicht erstes-Treffer-
gewinnt wie `lookupCascade`) — der Service liest die vier Dokumente per
`findByPath` bzw. Resource-Load und merged selbst.

**Feld-Eigentum** (spezifischste erlaubte Schicht gewinnt):

| Feld | erlaubte Schichten |
|---|---|
| `levels.global` | classpath → System. Einträge in Tenant-/Project-Schicht werden ignoriert — das globale Cap ist die Decke aller und muss für alle Tenants dieselbe Zahl sein |
| `resource` | classpath → System → Tenant (Counter-Identität; ein Projekt soll nicht unbeabsichtigt auf einem eigenen Counter landen) |
| `levels.tenant` | classpath → System → Tenant |
| `levels.project`, `levels.user` | classpath → System → Tenant → Project |
| `ttlSeconds`, `waitMs` | classpath → System → Tenant → Project |

Ordnungsregel, keine Sicherheitsregel (§1): sie sorgt für eine konsistente
Sicht, nicht gegen böswillige Configs.

Die classpath-Schicht ist der Ort, an dem Addons Defaults mitliefern — z.B.
das tex-Addon `vance-defaults/config/lease/tex.yaml` für den rbehzadan-Weg;
ohne Operator-Eingriff ist das Lease damit sofort scharf, der Overrule liegt
im System-Tenant.

**Cache:** Die gemergte Definition wird pro `(tenant, project, name)` gecacht
und über die Document-Change-Events invalidiert (`document-change-events.md`,
Cross-Pod-Router) — kein eigener Zeit-Cache.

**Referenzierung durch Konsumenten** — zwei Formen:

1. **Name-Referenz:** Die Konsumenten-Config nennt nur den Lease-Namen, die
   Definition kommt aus den Schichten oben:
   - tex: Setting `tex.lease` (z.B. `tex.lease: tex`; leer → kein Lease).
   - `mcp_server`-Tool-Config: Parameter `lease: browser`.
   Zwei Konsumenten mit demselben Namen teilen sich denselben Trichter —
   mehrere Browser-MCP-Tools können eine gemeinsame Decke haben oder jedes
   seine eigene.
2. **Inline-Definition:** MCP-Configs dürfen die **komplette Lease-Config**
   inline tragen (`lease: { name: browser-x, resource: browser-session,
   levels: { … } }`). Inline heißt komplett: keine Schichten, kein Merge.
   `name` ist Pflicht (Counter-Key + Identität der Holder-Docs). Kollidiert
   der Name mit einer Lease-Config, teilen sie sich die Counter.

## 5. Datenmodell (MongoDB)

Zwei Collections, beide im `vance-shared` (Datenhoheit beim Service):

**`resource_lease_counters`** — ein Doc pro `(ressource, ebene, scope-key)`:

```
{ _id: "tex2pdf|tenant|acme", count: 2, updatedAt: … }
```

Acquisition auf einer Ebene = atomares Conditional-Update mit Upsert:

```js
findOneAndUpdate(
  { _id: key, count: { $lt: cap } },     // cap aus der Lease-Definition (§4)
  { $inc: { count: 1 }, $currentDate: { updatedAt: true } },
  { upsert: true })
```

- Doc existiert nicht → Upsert legt es mit `count: 1` an.
- Doc existiert und ist voll → der Filter trifft nicht, der Upsert versucht
  ein Insert mit derselben `_id` → `DuplicateKeyException` → **Ebene voll**
  → `LEASE_BUSY`. Der DuplicateKey ist hier kein Fehler, sondern das
  Busy-Signal.

Atomar und multi-pod-sicher; keine Mongo-Transaktionen nötig. Ein gesenktes
Cap (count > cap) ist unschädlich — neue Acquisitions scheitern, bis
genügend Leases freigegeben sind.

**`resource_lease_holders`** — ein Doc pro Lease:

```
{ _id: <holderToken>, state: "PENDING" | "HELD",
  type: "mcp", resource, holderRef,
  tenantId, projectId, userId,
  pod: "<cluster-node-name>",                       // Holder-Pod (§8)
  podBound: false,                                  // vom Handler (§8)
  payload: { … },                                   // typ-eigen (§8)
  levels: ["tex2pdf|user|u1", "tex2pdf|project|acme/p1", …],  // volle Counter-Keys
  acquiredAt, lastSeenAt }
```

Index auf `lastSeenAt` (Reaper) und auf `pod` (Pod-Reap, §6). **Kein**
Mongo-TTL-Index: das Löschen muss die Counter mitbuchen, was ein TTL-Index
nicht kann.

**Reihenfolge — Holder zuerst.** Die Counter dürfen nie erhöht sein, ohne
dass ein Holder-Doc davon weiß, sonst geht bei einem Pod-Crash ein Slot
dauerhaft verloren:

1. Holder-Doc mit `state: PENDING`, `levels: []` anlegen.
2. Pro Ebene: Counter inkrementieren, **dann** den Key per `$push` in
   `levels` eintragen.
3. Alle Ebenen geholt → `state: HELD`.

**Rollback:** Schlägt der Trichter auf einer Ebene fehl, werden die bereits
eingetragenen Ebenen dekrementiert und das Holder-Doc gelöscht. Da pro Call
nur **eine** Ressource geleast wird (v1: niemals mehrere Ressourcen in einer
Acquisition), gibt es keine Deadlock-Ordering-Frage.

**Release:** `findOneAndDelete` auf dem Holder-Doc, dann die Counter der
eingetragenen `levels` dekrementieren. Nur wer das Doc löscht (Holder selbst
oder genau ein Reaper) darf dekrementieren — Release und Reaper sind dadurch
gegen Doppel-Abbuchung idempotent, egal wie viele Pods gleichzeitig aufräumen.

**Reconcile.** Zwischen Schritt 2a und 2b (Inc ohne Eintrag) sowie zwischen
Delete und Dekrement bleibt ein Crash-Fenster. Der periodische Sweep (§6)
berechnet deshalb die Counter aus den Holder-Docs neu (`count` = Anzahl der
Holder mit diesem Key in `levels`) und korrigiert Abweichungen. Das ist die
Drift-Garantie; die Reihenfolge oben hält die Fenster nur klein. Der
Reconcile korrigiert ausschließlich Counter, deren `updatedAt` älter als ein
Sicherheitsabstand ist, um laufende Acquisitions nicht zu überholen.

**Noop-Pfad:** Der Konsument referenziert kein Lease (Setting/Parameter
leer) oder die aufgelöste Definition trägt kein einziges Cap → `acquire`
liefert ein **NOOP-Lease** ohne jeglichen Mongo-Traffic. Das System kostet
nichts, bis ein Operator per Lease-Config scharf schaltet.

**Zeit:** `lastSeenAt` und alle Vergleiche laufen über die **Server-Zeit von
Mongo** (`$currentDate` beim Schreiben, `$expr` mit `$$NOW` im Reaper-Filter),
nie über die Pod-Uhr — Reaper und Holder liegen auf verschiedenen Pods.

## 6. TTL mit Check-at-Use, Reap-Gründe

Keine Heartbeat-Timer im Hintergrund. Stattdessen fragt das nutzende System
**bei jeder Nutzung** (jedem „Step") nach, ob es das Lease noch hält:

```java
lease.check();   // wirft LeaseLostException, wenn weg
```

`check()` ist **ein** Roundtrip:

```js
updateOne({ _id: holderToken }, { $currentDate: { lastSeenAt: true } })
// matchedCount == 0 → LEASE_LOST
```

und hat zwei Wirkungen:

- **A — Verlust prüfen:** Ist das Holder-Doc verschwunden, bekommt der
  Aufrufer einen typisierten Fehler `LEASE_LOST`. Das Lease ist
  **kooperativ**: der Holder hat seinen Anspruch verloren und muss die
  Nutzung beenden — oder explizit neu erwerben (v1: Fehler werfen, kein
  Auto-Refetch; der Konsument entscheidet an der Call-Site).
- **B — Touch:** `lastSeenAt = now`. Die TTL-Uhr läuft ab der letzten
  Nutzung, nicht ab der Acquisition.

**TTL** = maximale Inaktivität, bevor ein Lease als aufgegeben gilt
(`ttlSeconds` aus der Lease-Config). Ein Polling-Loop (tex: Submit →
Status-Poll alle paar Sekunden) hält sein Lease durch seine eigene Nutzung
am Leben.

**Invariante pro Konsument:** TTL > längster Abschnitt zwischen zwei
`check()`-Aufrufen. Ein einzelner Schritt, der länger dauert als die TTL
(ein langer Browser-Tool-Call, ein `latexmk` ohne Poll), wird sonst mitten
in der Nutzung gereapt. Jeder Konsument dokumentiert seinen längsten
Schritt und die passende TTL in seiner Default-Definition.

**Zwei Reap-Gründe:**

| Grund | Auslöser | Was passiert |
|---|---|---|
| **Idle** | `lastSeenAt + ttl < now` | Holder-Doc löschen, Counter abbuchen, Handler am Holder-Pod aufrufen (§8) |
| **Pod tot** | Holder-Pod gilt laut `ClusterService` als tot | **alle** Leases des Pods sofort freigeben; Handler je nach `podBound` (§8) |

Der Pod-tot-Pfad nimmt der TTL den Crash-Fall ab: die TTL ist nur noch für
Idle zuständig und kann an der Ressource ausgerichtet werden, nicht an der
Crash-Erkennung. „Pod tot" nutzt **dasselbe Kriterium** wie
`ProjectLeaseService` — es darf nicht zwei Meinungen darüber geben, ob ein
Pod lebt.

**Reaper:** lazy Sweep (bei `acquire` mitgeschaltet, nur Idle für die
betroffene Ressource) plus ein `@Scheduled`-Sweep (Idle, Pod tot, Reconcile
aus §5). Durch die Delete-Idempotenz ist es egal, wie viele Pods gleichzeitig
reapern.

**Fehlalarm bei Netztrennung:** Gilt ein Pod fälschlich als tot, verliert er
seine Leases, während er die Ressource noch nutzt; bei nicht pod-gebundenen
Ressourcen hat ein anderer Pod die Ressource womöglich schon beendet. Der
Holder bekommt beim nächsten `check()` `LEASE_LOST`. Unter „freiwillige
Absprache" (§1) akzeptiert.

## 7. Acquire-Semantik

- **Begrenztes Warten, dann typisierter Fehler:** `waitMs` aus der
  Lease-Config (§4), konsumentenbedingt (z.B. tex 10 s) — Poll-Loop mit
  Backoff **und Jitter** (sonst rennen wartende Pods im Gleichtakt auf
  denselben Counter), danach `LEASE_BUSY` mit Diagnose (Ressource, welche
  Ebene voll, wie viele gehalten, Hinweis „retry later"). **Nie unbegrenzt
  blocken** — ein Tool-Call läuft auf der Lane, und eine wartende Lane
  blockiert den ganzen Prozess. Der Agent entscheidet anhand des
  Fehlerbildes: retry, Task umformulieren, aufgeben.
- **Fail-closed:** Ist Mongo nicht erreichbar, schlägt `acquire` fehl
  (`LEASE_UNAVAILABLE`) — die Ressource wird nicht ungeschützt benutzt. Ist
  Mongo down, ist der Brain ohnehin größtenteils arbeitsunfähig.
- Caps werden zur Acquire-Zeit aus der (gecachten) Lease-Definition gelesen
  — Quota-Änderungen greifen bei der nächsten Acquisition, laufende Leases
  bleiben bis TTL/Freigabe bestehen.

## 8. Lease-Typen und Handler

Ein freigegebenes Lease heißt nicht, dass der Konsument davon erfährt. Ein
Reap, der nur den Slot zurückbucht, lässt die Ressource weiterlaufen (z.B.
Chromium im Playwright-Container), und der nächste Holder startet eine
weitere — der Counter zählt dann Ansprüche, nicht Instanzen. Deshalb hat
**jeder Lease-Typ einen Handler**, der auf die Freigabe reagiert.

```java
public interface LeaseHandler {
    /** Lease-Typ, z.B. "mcp", "tex". */
    String type();

    /** true = die Ressource lebt im Holder-Pod und stirbt mit ihm. */
    boolean podBound();

    /**
     * Das Lease wurde gegen den Willen des Holders freigegeben (Idle-Reap,
     * Pod-Reap). Idempotent; muss fehlenden lokalen Zustand vertragen
     * (läuft bei totem Holder-Pod auf einem fremden Pod).
     */
    void onRevoked(LeaseHolderInfo holder);
}
```

- Handler sind Spring-Beans, Addons registrieren eigene (tex-Addon: `tex`,
  Brain: `mcp`). Ein `acquire` mit unbekanntem Typ ist ein Fehler.
- **Den Typ setzt der Konsumenten-Code** (`LeaseRequest.type("mcp")`), nicht
  die Lease-Config — die Config beschreibt Caps, der Code weiß, was er
  aufräumen muss.
- **Kein Leer-Typ.** Jede Ressource, die ein Lease wert ist, hat etwas
  aufzuräumen; ein Typ ohne Reaktion wäre ein Lease, das nichts schützt.
- `payload` im Holder-Doc trägt, was der Handler zum Aufräumen braucht
  (mcp: Endpoint + `Mcp-Session-Id`; tex: Job-Id, für Diagnose).
- Ein reguläres `release()` durch den Holder ruft den Handler **nicht** — der
  Holder räumt seine Ressource selbst ab.

**Weiterleitung an den Holder-Pod ist Teil des Frameworks.** Der Handler
läuft immer auf dem Holder-Pod, wenn der lebt — egal, auf welchem Pod der
Reaper das Lease freigegeben hat:

| Fall | `podBound = true` (Ressource lebt im Pod: stdio-MCP-Subprozess, lokaler `latexmk`) | `podBound = false` (Ressource lebt außerhalb: Session im Playwright-Container) |
|---|---|---|
| Holder-Pod lebt | `onRevoked` auf dem Holder-Pod (lokal oder per internem POST) | `onRevoked` auf dem Holder-Pod |
| Holder-Pod tot | nur freigeben — die Ressource ist mit dem Pod gestorben | freigeben **und** `onRevoked` auf dem Reaper-Pod — die Ressource lebt noch, `payload` reicht zum Aufräumen |

`podBound` wird beim Acquire ins Holder-Doc geschrieben, damit der Reaper
auch ohne den Handler des Holder-Pods entscheiden kann.

**Transport:** interner POST an den Holder-Pod nach dem Muster der
Document-Change-Events (`DocumentChangeDispatcher` →
`DocumentChangedInternalController`, Adressauflösung über `ClusterService`).
Schlägt der POST fehl, gilt der Pod als nicht erreichbar → Pfad „Holder-Pod
tot" für diese Lease. Eine verlorene Benachrichtigung ist zusätzlich durch
`check()` abgesichert: der Holder bekommt beim nächsten Schritt `LEASE_LOST`.

**Modul-Schnitt:** Speicherung, Counter und Reaper-Logik in `vance-shared`
**Modul-Schnitt:** Speicherung, Counter, **Idle-Reap und Reconcile** in
`vance-shared` (`ResourceLeaseService` — braucht nur Mongo). **Pod-tot-
Erkennung, Handler-Registry, Weiterleitung und interner Controller** in
`vance-brain` (`ClusterService` und der Cross-Pod-Controller leben dort; shared
darf keine Web-Endpoints haben). Der `@Scheduled`-Sweep läuft im Brain und
ruft beide Hälften; der lazy Idle-Sweep bei `acquire` bleibt in shared.

## 9. API-Skizze

```java
public class ResourceLeaseService {
    /** Trichter user→project→tenant→global; NOOP ohne konfigurierte Caps. */
    Lease acquire(LeaseRequest req);          // LeaseBusyException / LeaseUnavailableException
}

public interface Lease extends AutoCloseable {
    void check();      // jeder Nutzungsschritt: Verlustprüfung + Touch (TTL)
    void release();    // idempotent; close() delegiert hierher
}

LeaseRequest.builder()
    .type("tex")                 // Handler (§8)
    .lease("tex")                // Name-Referenz → Lease-Definition (§4)
    // oder .inline(LeaseDefinition) für komplette Inline-Definitionen
    .tenantId(t).projectId(p).userId(u)
    .holderRef(processId)        // konsumentenspezifisch
    .payload(Map.of("jobId", …)) // für den Handler; nachträglich per Lease#updatePayload
    .build();
```

Lease-Definitionen kommen **nicht** aus Settings — sie sind Config-Dokumente
(§4). Der Request nennt nur den Namen; Auflösung und Merge macht der Service.
`payload` ist oft erst nach dem Acquire bekannt (Job-Id nach dem Submit,
Session-Id nach `initialize`) — daher `Lease#updatePayload`.

## 10. Konsumenten

**tex2pdf (`vance-addon-brain-tex`)** — erster Konsument, Typ `tex`. Der
Executor referenziert das Lease per **Name** über das Setting `tex.lease`
(Cascade Project → `_tenant`; leer → kein Lease). Das Addon liefert für den
rbehzadan-Executor eine Default-Definition als classpath-Ressource
(`vance-defaults/config/lease/tex.yaml`) — Overrule im System-Tenant oder
feiner per Tenant-/Project-Dokument.

Ablauf: `acquire` **vor** dem Submit, `updatePayload(jobId)` nach dem Submit,
`check()` in **jeder** Poll-Iteration (Nutzungsschritt + Touch hält das Lease
über lange Kompilierungen am Leben), `release` (try-with) am Ergebnis.
Schützt vor Submit-Bursts ins Rate-Limit und macht Überlast als
`LEASE_BUSY` statt 429 sichtbar.

Handler `tex`: `podBound = true` für den Poll-Zustand — `onRevoked` bricht
den Poll-Loop auf dem Holder-Pod ab. Der rbehzadan-Service hat keinen
Cancel-Endpoint (nur `POST /tex2pdf`, `GET …/status`, `GET …/download`);
ein bereits laufender Job läuft dort zu Ende. Bei kurzen Jobs akzeptiert.
Der local-Executor ist zunächst nicht geleast (§12).

**Browser-Session (Brain-MCP-Client)** — Typ `mcp`. Die
`mcp_server`-Tool-Config bekommt einen Parameter `lease` (§4):
Name-Referenz oder komplette Inline-Definition.

Das Lease hängt am **Session-Lebenszyklus in `McpConnection`**, nicht am
Pool: `McpEndpointTool` hält die Connection direkt, und nach `close()`
öffnet `ensureInitialized` beim nächsten `callTool` stillschweigend eine neue
Session — ein Lease, das beim Connection-Bau im Pool erworben würde, liefe an
dieser Wiederbelebung vorbei. Daher:

| Ereignis in `McpConnection` | Lease |
|---|---|
| `ensureInitialized` (neue Session) | `acquire`, danach `updatePayload(endpoint, sessionId)` |
| `callTool` | `check()` |
| `close` | `DELETE` an den Server + `release` |
| `onRevoked` (Handler auf dem Holder-Pod) | Pool-Eintrag verwerfen + `close` |

`McpConnection` liegt in `vance-toolpack` (kein Spring, kein Mongo). Die
Anbindung läuft über ein schmales Interface in toolpack (`SessionGuard` mit
`onOpen` / `onUse` / `onClose`), das der Brain beim Bau im
`McpConnectionPool` mit dem `ResourceLeaseService` implementiert und
hineinreicht; foot bekommt einen Noop.

Handler `mcp`: `podBound = false` bei HTTP-Transport (Session lebt im
externen Container — bei totem Holder-Pod schickt der Reaper-Pod den
`DELETE` mit der Session-Id aus `payload`), `podBound = true` bei
stdio-Transport (Subprozess stirbt mit dem Pod).

**Voraussetzung, unabhängig vom Lease:** `McpHttpTransport.close()` setzt
heute nur lokal `sessionId = null` und schickt **keinen** `DELETE` mit
`Mcp-Session-Id` — die serverseitige Session bleibt also schon heute nach
jedem `invalidate` liegen. Eigener Fix, vor dem Lease-Konsumenten.

**Workspace-Compose-Run** — Kandidat v2, benannt weil die Lücke real ist
(Analyse 2026-10-14): `withLabelLock` sichert nur das Provisioning, der Run
danach läuft ungeschützt im geteilten Verzeichnis; über Pods hinweg deckt es
gar nichts. Konsument wäre `WorkspaceComposeRunner`: exklusives Lease (Cap 1)
pro `(tenant, project, workspace-name)` um den ganzen Run, mit klarer
`LEASE_BUSY`-Meldung statt still kollidierender Dateien.

## 11. Tests

- Unit-Tests im Service: Trichter, Rollback, DuplicateKey-als-Busy,
  Holder-zuerst-Reihenfolge, Reconcile, Idle- und Pod-Reap, `podBound`-Matrix.
- Eine E2E (zwei parallele Prozesse, Cap 1, `LEASE_BUSY` + Idle-Verlust +
  Handler-Aufruf + Recovery) gehört zum Lieferumfang — welche Lane (ai-test
  vs. eigenes Modul) entscheidet sich bei der Umsetzung.

## 12. Offene Punkte / Entscheidungen vor Implementierung

1. **User-Ebene enforcen?** Im Modell v1 ja (Feld `levels.user` in der
   Lease-Config); konfiguriert wird sie erst mit dem Browser-Konsumenten,
   wo sie einen Fall hat.
2. **Reaper-Takt** für den `@Scheduled`-Sweep (Vorschlag: alle 30 s) und
   Sicherheitsabstand des Reconcile (Vorschlag: 2 × `waitMs` der Ressource).
3. **Local-Executor leasen?** Globaler Cap auf `latexmk`-Prozesse am Node
   (CPU-Decke) — sinnvoll, aber erst wenn Überlast beobachtet wurde; Schema
   erlaubt Nachrüsten ohne Code-Änderung (neue Ressource konfigurieren).
4. **`LEASE_LOST` mit Auto-Refetch?** v1 nein — konservativ Fehler, Refetch
   ist Konsumenten-Entscheidung an der Call-Site (z.B. Browser-Wrapper könnte
   re-acquiren, ein mitten im Kompilier-Poll nicht).
5. **Playwright-MCP-Verhalten** (ungeprüft): Startet Chromium schon bei
   `initialize` oder erst beim ersten Browser-Tool? Davon hängt ab, ob die
   Tool-Listing-Session in `McpToolPackFactory.create` (Bootstrap-Kontext)
   bereits einen Slot braucht. Und: beendet der Server inaktive Sessions
   selbst? Wenn ja, ist das die zweite Absicherung für den Fall, dass
   Holder- **und** Reaper-Pod den `DELETE` nicht mehr schaffen.
6. **anus-Inspect** (`lease inspect/list`): Holder-Docs sind lesbar, ein
   Admin-Kommando zum Betrachten aktueller Leases wäre billig und beim
   Debugging von `LEASE_BUSY`-Meldungen nützlich — nice-to-have, kein
   Blocker.

## 13. Historie

- 2026-10-14: Analyse tex-Addon / geteilter tex2pdf-Container und
  Playwright-MCP-Container; Entscheidung für ein generisches Lease-System
  mit Quota-Trichter und Check-at-Use-TTL. Planungsdoku erstellt.
- 2026-10-14 (2): Konsumenten-Referenzierung als Konfiguration statt Code:
  Lease-Definitionen als Config-Dokumente `config/lease/<name>.yaml` mit
  feldweiser Auflösung; tex referenziert per Setting `tex.lease`, MCP-Configs
  per Parameter `lease` (Name oder komplett inline).
- 2026-10-14 (3): Review gegen den Code. Lease als freiwillige Absprache,
  keine Zugangskontrolle (§1). Schichten korrigiert — `lookupCascade` kennt
  nur Project → `_tenant` → classpath, das globale Cap kommt aus dem
  System-Tenant `_vance` (§4). Holder-zuerst + Reconcile gegen Counter-Drift,
  Upsert/DuplicateKey als Busy-Signal, Mongo-Serverzeit (§5). `check()` als
  ein Roundtrip, TTL-Invariante, zwei Reap-Gründe Idle/Pod tot (§6).
  Lease-Typen mit `LeaseHandler`, Weiterleitung an den Holder-Pod als
  Framework-Bestandteil, `podBound` entscheidet das Verhalten bei totem Pod
  (§8). MCP-Lease am Session-Lebenszyklus in `McpConnection` über ein
  toolpack-Interface; fehlender `DELETE` in `McpHttpTransport.close()` als
  Vorbedingung (§10). Namen `ResourceLease*` zur Abgrenzung vom
  Projekt-Lease (§2).
- 2026-10-14 (4): **Implementiert.** Abweichungen vom Plan: Dokument-Pfad
  ist `_vance/config/lease/<name>.yaml` (mit `_vance/`-Präfix, Muster
  mcp-access.yaml), gebündelte Defaults unter
  `vance-defaults/_vance/config/lease/…`. `pod` im Holder-Doc ist die
  **podId** (Routing-Key für Liveness + internen POST), nicht der
  Cluster-Node-Name. `LeaseHandler` trägt kein `podBound()` — der Wert
  reist über `LeaseRequest` ins Holder-Doc (eine Quelle, nicht zwei).
  Busy-Signal ist die **Spring**-`DuplicateKeyException` (MongoTemplate
  übersetzt com.mongodb-Exceptions). tex: Setting `tex.lease`, `none`/
  leer deaktiviert; User-Ebene bleibt für tex unkonfiguriert (Compose-
  Kontext trägt keine userId). `waitMs: 0` ist ein gültiger Fail-Fast-Wert
  (nur null/negative fallen auf den Default zurück).
- 2026-10-14 (5): **Code-Review abgetragen.** Busy-Signal ist nicht mehr
  der DuplicateKey: Conditional-Inc ohne Upsert, fehlender Counter wird per
  reinem `_id`-Upsert bei 0 angelegt (gleichzeitige Erstnutzung meldete
  sonst falsches Busy). Check/Payload werten `matchedCount` statt
  `modifiedCount` (Touch in derselben ms ≠ verloren). Lazy Reap bei
  `acquire` dispatcht die Handler über `LeaseRevocationListener` →
  `LeaseRevocationDispatcher` (async). Rollback auch bei Store-Fehler mitten
  im Trichter; Holder-Anlage per Upsert mit Serverzeit. User-Ebene pro
  `tenant/user` statt pro Projekt. Caps ≥ 1, kaputte/unlesbare
  Definitions-Schicht fail-closed ohne Cache, Namens-Pattern. Inline-Leases
  (MCP) nur mit Project-Schicht-Feldern auf projekt-privater Ressource.
  MCP: `LEASE_LOST` schließt die Session (nächster Call öffnet neu),
  Revoke mit Token-Abgleich, Session-DELETE mit Auth, Remote-DELETE durch
  den Reaper-Pod bei totem HTTP-Holder. tex: Compile trägt den User des
  Damogran-Runs (Abweichung oben überholt), Tracker nur für laufende Jobs,
  Store-Fehler im Poll als Fehler-Result. Reconcile löscht Counter, die
  kein Holder bucht.
