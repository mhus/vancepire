# Permission-System — Rollen im Kern, Provider als Rollenquelle

> Vancetope autorisiert jeden Zugriff über ein schmales, abstraktes Interface
> (`PermissionService.enforce(SecurityContext, Resource, Action)`). Das
> **Rollenmodell gehört dem Kern**: die Rollen (`TenantRole`, `ProjectRole`),
> was jede Rolle darf (Rollentabelle) und die strukturellen Regeln
> (Kern-Vorbedingungen). Ein **Permission-Provider** sagt nur, *wer welche Rolle
> hat*, und darf zusätzlich verbieten — nie erweitern. Mitgeliefert ist der
> **lokale Provider** (Rollen in MongoDB, `role_assignments`); ein kommerzieller
> **Governor** bindet stattdessen ein Firmensystem an. Genau **ein** Provider pro
> Instanz.
>
> **Leitsatz:** wenige Rollen, feste Bedeutung. Vier Tenant-Rollen, drei
> Projekt-Rollen; alles Tiefere (Session/Process/Document/Inbox) **erbt** vom
> Projekt. Keine per-Objekt-ACLs.
>
> Status: umgesetzt (2026-10-24). Rollen, Rollentabelle, Kern-Vorbedingungen,
> lokaler Provider, Rollen-Verwaltung (REST, `/me`, LLM-Tools,
> Web-UI) und die Regel gegen Rechte-Ausweitung über fremde
> Identitäten sind gebaut und getestet. Die früheren Simple-Auth-Module
> (`vance-addon-*-simpleauth`) sind aufgelöst. Plan und Entscheidungen:
> `../../planning/archive/permission-roles.md`;
> Vorgeschichte: `planning/archive/permission-system-concept.md`.

## 1. Architektur

| Ebene | Kennt | Aufgabe |
|-------|-------|---------|
| **Enforcement-Punkt** (Controller, WS-Handler, Tools, Loader) | `Resource` + `Action` | fragt `enforce(ctx, Resource, Action)` — „darf das Subjekt das?" |
| **Kern** (`PermissionService`, `vance-shared`) | Rollen, Rollentabelle, Vorbedingungen | entscheidet |
| **Provider** (lokal oder Governor-Addon) | wer welche Rolle hat; eigene Verbote | liefert Rollen, darf verbieten |

**Harte Regel:** Call-Sites sprechen `(Resource, Action)` — kein
`if (user.isAdmin())`, keine Rollennamen. Rollen direkt abgefragt werden nur an
den wenigen Stellen, die *von Rollen handeln* (§5).

**Kern-Typen:**
- `TenantRole`, `ProjectRole`, `RoleScopeType`, `RoleSubjectType` (`vance-api`, `de.mhus.vance.api.roles`) — reine Wire-Enums; die Rangfolge ist die Deklarations-Reihenfolge und wird in `Roles` (`vance-shared`) ausgewertet.
- `PermissionService` — `check(...)`/`enforce(...)` (wirft `PermissionDeniedException` → REST 403, WS-Error-Frame) und die rollenförmigen Helfer `tenantRoleOf`, `projectRoleOf`, `mayActAs`/`enforceMayActAs`, `storesTenantRoles`.
- `RoleTable` — was jede Rolle darf (Stufe 4), reine Funktion.
- `CorePreconditions` — die strukturellen Regeln (Stufe 3), können nur verbieten.
- `PermissionProvider` — SPI: `tenantRole(tenant, user)`, `projectRole(subject, tenant, project)`, `vetoes(subject, resource, action)`, `storesTenantRoles()`.
- `Resource` (sealed) — `Tenant`, `Project`, `Document`, `Setting`, `Session`, `ThinkProcess`, `Team`, `User`, `InboxItem`. Records tragen die `name`-Foreign-Keys ihrer Eltern, nie Mongo-`id`.
- `Action` — `READ, WRITE, CREATE, DELETE, START, EXECUTE, ADMIN, IMPERSONATE`.
- `SecurityContext` — `record(subjectType, subjectId, tenantId, teams[], restrictedToProject)`. `SYSTEM`-Singleton für interne Aufrufer.

## 2. Rollen

### 2.1 Tenant-Rollen (total geordnet)

| Rolle | Darf (zusätzlich zur Rolle darunter) |
|---|---|
| `USER` | in Projekten arbeiten, in denen er Mitglied ist |
| `CREATOR` | Projekte anlegen — wird dabei deren Projekt-ADMIN |
| `ADMIN` | User und Teams verwalten; volle Rechte in **allen** Projekten des Tenants (auch ohne Mitgliedschaft, auch in fremden `_user_*`-Hubs) — **außer** Schreiben in `_tenant` |
| `TENANT_ADMIN` | die Tenant-Konfiguration (alles unter `_tenant`: AI-Provider + Secrets, Not-Aus, Kit-Katalog, Tool-Templates, MCP-Server, Lease-Definitionen …); TENANT_ADMIN ernennen |

Jeder authentifizierte User eines Tenants hält mindestens `USER` — gespeichert
werden nur die höheren Rollen. Tenant-Rollen gehen **nur an User**, nie an
Teams; Service-Accounts (`_`-Präfix) halten nur `USER`.

### 2.2 Projekt-Rollen (total geordnet) — die Mitgliedschaft

| Rolle | Darf |
|---|---|
| `READER` | lesen (Dokumente, Sessions) |
| `MEMBER` | arbeiten: schreiben, Sessions/Prozesse starten und steuern |
| `ADMIN` | Projekt konfigurieren (`_vance/`, Mitglieder), archivieren, löschen, umbenennen; `runAs`/`privileged` |

Projekt-Rollen gehen an User **und Teams**; die Rolle eines Users ist die
stärkste aus eigener und Team-Mitgliedschaft. Wer ein Projekt anlegt, wird
dessen Projekt-ADMIN. System-Projekte (`_tenant`, `_user_*`) haben keine
Mitglieder — dort gilt die Struktur (§3.1).

### 2.3 Vertrauensmodell ADMIN

ADMIN steht auf derselben **Vertrauensebene** wie ein Systemadministrator:
rechtlich und organisatorisch muss man ihm vertrauen — oder ihn entlassen.
Technisch darf er überall im Tenant lesen und schreiben, ausgenommen das
Schreiben von `_tenant`. Es gibt bewusst keine eigene Action für die Einsicht in
fremde Sessions — READ auf `Session` reicht. Wer Daten vor dem ADMIN schützen
muss (z.B. HR), bekommt einen **eigenen Tenant**.

### 2.4 Offene Projekte über Teams

Es gibt keine tenant-weite Mitgliedschaft. Wer ein Projekt für alle öffnen
will, trägt ein Team (etwa „alle") als `MEMBER` ein — ein Eintrag statt einer
zweiten Art Mitgliedschaft, die jede Prüfung mitdenken müsste.

## 3. Prüfablauf in `PermissionService.check`

```
1. Credential-Verengung   verbietet   ein projekt-gepinnter Token bleibt in seinem Projekt
2. SYSTEM-Trust (R1)      erlaubt     SYSTEM-Subjekt / WriteReason.SYSTEM
3. Kern-Vorbedingungen    verbietet   strukturelle Regeln (§3.1)
4. Rollentabelle          erlaubt     Rollen vom Provider × Tabelle (§3.2)
5. Provider-Veto          verbietet   PermissionProvider.vetoes
```

Erlaubt ist nur, was Stufe 4 erlaubt und weder 1, 3 noch 5 verbietet (oder was
Stufe 2 durchlässt). Wirft der Provider, wird verweigert (fail-closed);
`tenantRoleOf` fällt bei einem Fehler auf `USER` zurück — ein Ausfall des
Governors macht normale Arbeit nicht von hohen Rechten abhängig, erhöht aber
auch keine.

Stufe 1 liest `SecurityContext.restrictedToProject`. Auf dem Tool-Weg entsteht dieser Kontext nicht aus dem
Request, sondern aus dem `ToolInvocationContext`: `forToolSubject(ctx)` und `writeActor(ctx, path)` falten
`confinedToProject` hinein, der `ToolDispatcher` tut dasselbe. Wer einen Tool-Kontext aus `ctx.userId()` allein baut,
verliert die Verengung — das verbietet `CredentialConfinementGuardTest`. Die Form `forToolSubject(tenantId, user)` bleibt
für Handeln im Namen einer anderen Person. Workflow-Läufe tragen den Pin im `StartRecord`
([workflows](workflows.md) §10a, [integration-tokens](integration-tokens.md) §3.2).

### 3.1 Kern-Vorbedingungen (Stufe 3)

| Ziel | Regel |
|---|---|
| jede Resource | Tenant-Grenze: ein User wirkt nie cross-tenant |
| Projekt `_tenant` | lesen: **keine** Vorbedingung; alles andere nur `TENANT_ADMIN` |
| Pfad `_vance/…` in einem anderen Projekt, schreibend | Projekt-ADMIN oder Tenant-ADMIN |
| eigener Hub `_user_<login>` | Owner hält ihn als Projekt-ADMIN; ein Service-Account nur als MEMBER (kann seine `_vance/`-Konfiguration nicht umschreiben) |
| fremder Hub `_user_<other>`, jedes andere `_`-Projekt | Tenant-ADMIN |
| `User`-Resource bzw. user-scoped `Setting` eines anderen, nicht lesend | dessen Tenant-Rolle ≤ eigene (§5.2) |

`_vance` ist hier ein **Pfad-Präfix**, kein Projektname; der System-**Tenant**
`_vance` ist davon unberührt. Die Reservierung greift an den Enforce-Punkten
(LLM-Tools/REST/WebDAV/Skript-API); interne Dienste schreiben als SYSTEM.

### 3.2 Rollentabelle (Stufe 4)

„P-…" = Projekt-Rolle, „T-…" = Tenant-Rolle; eine Zeile ist erfüllt, wenn
**eine** Angabe zutrifft.

| Resource | READ | WRITE / CREATE / DELETE / START / EXECUTE | ADMIN / IMPERSONATE |
|---|---|---|---|
| `Tenant` | T-USER | CREATE: T-CREATOR · WRITE/DELETE: T-ADMIN · START/EXECUTE: T-USER | T-TENANT_ADMIN |
| `Project`/`Session`/`ThinkProcess`/`Document` | P-READER, T-ADMIN (`_tenant`: jeder) | P-MEMBER, T-ADMIN | P-ADMIN, T-ADMIN |
| `Setting` project-scope | wie das Projekt | wie das Projekt | wie das Projekt |
| `Setting` user-scope | eigener User, T-ADMIN | eigener User, T-ADMIN | eigener User, T-ADMIN |
| `Setting` tenant-scope | T-USER | T-TENANT_ADMIN | T-TENANT_ADMIN |
| `User` / `Team` | T-USER | T-ADMIN | T-ADMIN |
| `InboxItem` | Assignee oder Team-Kollege des Assignees (R5), jede Action | | |

**Bedeutung der Tenant-Actions an Call-Sites:** `Tenant READ` = Mitglied;
`Tenant START` = Arbeit anstoßen (Session-Bootstrap, Fook-Meldung);
`Tenant CREATE` = Projekt anlegen (Projekt-Dialog, `project_create`, Projekt
kopieren — dazu ADMIN auf der Quelle); `Tenant WRITE` = Mitglieder und Projekte
des Tenants verwalten (User-/Team-Verwaltung, alle Projekte listen,
Projekt-Gruppen ändern); `Tenant ADMIN` = Tenant-Konfiguration (Modelle,
Power, Budgets, Insights, OAuth, Leases, Kit-Katalog, Tool-Templates, Tenant-Daten).

**R5 existiert zweimal** — in `RoleTable` (WS-Gate über `Resource.InboxItem`)
und in `InboxAuthz#mayDecide` (`vance-brain`, REST). Die Modulgrenze erzwingt
das; beide oder keine ändern.

## 4. Provider

`PermissionService` injiziert **genau einen** `PermissionProvider`; 0 oder >1 →
**Boot-Fail** mit klarer Meldung. Der Guard greift in jedem Context, der
`vance-shared` scannt — Brain **und** anus.

- **Lokaler Provider** (`LocalPermissionProvider`, Kern) — liest
  `role_assignments` über `RoleAssignmentService`. Registriert über die
  Auto-Konfiguration `LocalPermissionProviderConfiguration`
  (`@ConditionalOnMissingBean(PermissionProvider)`), steht also beiseite, sobald
  ein Addon einen anderen Provider bringt. `storesTenantRoles() = true`, kein
  Veto.
- **Governor** (EE-Addon) — bildet die Rollen eines Firmensystems auf die
  Vance-Rollen ab und darf zusätzlich verbieten (z.B. Dokumente oder Settings
  für bestimmte Rollen sperren). Er liefert **nur Tenant-Rollen**;
  Projekt-Mitgliedschaften bleiben in Vance. `storesTenantRoles() = false` —
  Vance lehnt dann das Ändern von Tenant-Rollen ab.
- **Ein Provider pro Instanz.** SaaS-Instanz = lokale Rollen; Enterprise mit
  Governor = eigene Instanz.
- **Caching.** Rollen werden mit kurzer TTL gecacht (lokal: 45 s pro Scope über
  `TtlTenantCache`, lokale Änderungen invalidieren sofort, keine
  Cross-Pod-Invalidierung). Eine entzogene Rolle wirkt daher erst nach Ablauf
  der TTL — bei einem Governor nach dessen Cache-Dauer.
- **Kein eigener Notfallzugang.** Ein falsch eingestellter Governor kann
  niemanden über anus aussperren: anus handelt als SYSTEM (Stufe 2). Fällt der
  Governor aus, sind alle `USER`.

**Test-Ausnahmen:** `RecordingPermissionProvider` (`vance-shared`) macht jeden
zum TENANT_ADMIN und überlässt das Urteil dem Test über das Veto. In
`qa/ai-test` registriert `AitestAllowAllPermissionConfig` (nur Test-Classpath,
vor der lokalen Auto-Konfiguration) einen Provider mit maximalen Rollen;
`PermissionDenialE2ETest` schließt ihn aus und prüft gegen den echten lokalen
Provider.

## 5. Wo Rollen direkt abgefragt werden

Abschließend — alles andere geht über `check(Resource, Action)`:

- **Rollenvergabe** (`RoleAdministrationService`, §5.1).
- **Eigene Rollen für die Web-UI:** Teil von `GET /brain/{tenant}/me[?project=]` (`MeDto.tenantRole`/`projectRole`, [web-ui](web-ui.md)). Admin-Kacheln erscheinen nur bei passender Rolle **und** passendem `WebUiLevel`. `WebUiLevel` ist eine Anzeige-Präferenz, keine Rolle.
- **Bootstrap** (`RoleBootstrap`, §8).
- **Keine Rechte-Ausweitung über fremde Identitäten** (§5.2).
- Die Stufen 3 und 4 im `PermissionService` selbst.

### 5.1 Vergaberegeln

`RoleAdministrationService` ist die eine Stelle mit den Regeln — REST, das
Genehmigen von Rollen-Anfragen und anus gehen alle durch sie:

- **Befugnis:** Tenant-Rollen brauchen `Tenant WRITE` (ADMIN), Mitgliedschaften ADMIN auf dem Projekt.
- **Niemand über sich selbst:** keine Tenant-Rolle über der eigenen vergeben, keine Rolle von jemandem ändern, der über einem steht.
- **Der letzte TENANT_ADMIN bleibt:** ihn herabzustufen wird abgelehnt — auch für den Betreiber.
- **Tenant-Rollen nur für Personen:** nicht an Teams, Service-Accounts nur `USER`.
- **Nur was existiert:** eine Rolle nennt einen existierenden User, ein existierendes Team bzw. Projekt — sonst erbt sie, wer den Namen später bekommt. System-Projekte haben keine Mitglieder. Deshalb räumen Löschen **und** Anlegen eines Users bzw. Teams dessen Rollen und offene Rollen-Anträge ab (`UserLifecycleListener`/`TeamLifecycleListener` → `RoleBootstrap`).
- **Externe Tenant-Rollen bleiben extern** (`storesTenantRoles() = false`).

Verstöße werfen `RoleAssignmentException` (REST: 404 für Unbekanntes, 409 für
Regelbruch); fehlende Befugnis `PermissionDeniedException` (403).

### 5.2 Keine Rechte-Ausweitung über fremde Identitäten

Die Vergaberegel prüft nur, welche Rolle jemand **trägt**. `_tenant` ist aber
nur so dicht wie die Wege, auf denen jemand **als ein anderer User handelt**,
der schon TENANT_ADMIN ist. Regel: **niemand handelt als jemand oder auf
jemanden, dessen Tenant-Rolle über der eigenen liegt**
(`PermissionService.mayActAs`).

| Weg | Prüfung |
|---|---|
| `runAs` in einem privilegierten Scheduler/Hook/Event | beim Schreiben (`DocumentService.enforceExecutionIdentity`): Rolle des alten **und** des neuen `runAs` ≤ eigene |
| Ausführungs-Identität ohne `runAs` — der Ersteller (`createdBy`) | beim Schreiben eines ausführbaren Dokuments: Rolle des Erstellers ≤ eigene |
| User-Verwaltung (Passwort, Status, Löschen, user-scoped Settings) | Kern-Vorbedingung auf `User`/`Setting(user)` (§3.1) |
| fremde Hubs | kein eigener Weg — ein Hook dort läuft als sein Ersteller oder mit `runAs` |

Welche Dokumente ausführbar sind und welches `runAs` sie erklären, wissen
die Loader selbst (`RunAsReader`: `UrsaSchedulerLoader`, `UrsaEventLoader`,
`UrsaHookLoader`); die Dokumentschicht parst nichts. Geprüft wird unter dem
echten Subjekt, nie unter `WriteReason.SYSTEM`. Wird ein Autor später
herabgestuft, läuft sein Dokument weiter — wer herabstuft, kann es löschen.

„Beim Schreiben" heißt jeder Weg, auf dem Inhalt oder Ort eines Dokuments
entsteht: Anlegen, Inhalt ersetzen (Text und Binär), Version wiederherstellen
(geprüft wird das `runAs` der alten Version), aus dem Papierkorb holen und
Verschieben. Bei Verschieben und Wiederherstellen zählt der **Zielpfad** —
`_vance/`-Regel (`CREATE` am Ziel), `privileged`-Gate und Identitätsregel —
sonst wäre ein harmloser Ort der Umweg in einen ausgeführten.

## 5a. Write-Actor-Kontrakt: *Eingabe* vs. *Policy*

Jeder `DocumentService`-Write nimmt einen `WriteActor` = (`subject`, `reason`).
Die Autorisierung gehört dem `PermissionService` (§3); der Call-Site hat aber eine
nicht-delegierbare Pflicht: **eine ehrliche Autorisierungs-*Eingabe* zu
liefern** — wer handelt (`subject`) und welchen Charakter der Write hat
(`reason`).

**`reason`-Triage (hart):**

- **`WriteReason.SYSTEM`** nur für **echt-internes Plumbing mit code-determiniertem Pfad** — Migration, Bootstrap, Lifecycle-Logs (`_vance/logs/…`), Slart-Recipe-Persist, Kit-Install, Scheduler-/OAuth-Controller. Stufe 2 lässt das durch, bevor Rollen angesehen werden. **Nur Server-Code kann einen SYSTEM-Reason-Actor bauen.**
- **`WriteReason.USER`** für **jeden Write, dessen Zielpfad vom Aufrufer stammt** — LLM-Tools, REST, WebDAV, Skript-API (`vance.documents.*`), Template-Apply mit user-gewähltem Ziel, Addon-Editoren. Der Actor trägt das **echte Subject** (User + Teams, via `SecurityContextFactory.forToolSubject` → `null userId` ⇒ `SecurityContext.SYSTEM` für headless/Scheduler-Runs).

**Dediziertes Authoring einer `_vance/`-Namespace (Muster):** die `scheduler_set`/`hook_set`/`event_set`-Tools und die scheduler-/hook-REST-Controller `enforce`n explizit **Project-ADMIN** und schreiben dann `WriteActor.system(subject)` (echtes Subject fürs Audit erhalten). Der `privileged`-Gate und die Identitätsregel (§5.2) prüfen trotzdem unter dem echten Subjekt.

**Anti-Pattern:** ein user-getriebener Write, der `WriteActor.SYSTEM` **ohne eigene Prüfung** durchreicht, weil es „bequem" ist — das umgeht `_vance/`-Schutz, Lock und `privileged`. Kriterium: *Ist der Zielpfad code-fix oder aufrufer-kontrolliert?* Aufrufer-kontrolliert ⇒ `USER`, außer bei einem dedizierten `_vance/`-Authoring-Tool mit eigener ADMIN-Prüfung.

## 6. Privilegierte Dokumente & `runAs`

Scheduler-, Hook- und Event-Dokumente können ein `runAs: <user>` tragen, sodass
der gespawnte Prozess unter fremder Identität läuft — eine Privilege-Escalation
**über Konfiguration**. Absicherung:

- `$meta.privileged: true` wird beim Anlegen auf `DocumentDocument.privileged` geseedet (analog `$meta.lockedForInitial`).
- **`runAs` wird nur honoriert, wenn das persistierte Quell-Dokument `privileged` ist.** Die Ursa-Loader droppen ein `runAs` aus einem nicht-privilegierten Dokument still; ohne `runAs` läuft das Dokument als sein Ersteller.
- **Ein privilegiertes Dokument anlegen oder ändern** braucht `Document ADMIN` (Projekt-ADMIN) — geprüft unter `WriteReason.USER`, auch auf dem SYSTEM-Kanal der Authoring-Tools.
- **Wer als wen laufen darf**, regelt §5.2.

Code-internes `runAs` in Java ist der `SecurityContext.SYSTEM`-Mechanismus —
keine Prüfung, kein Flag. Die Action `IMPERSONATE` ist das abstrakte Verb dafür
(Tabelle: wie ADMIN); sie steht getrennt, damit ein Governor sie eigenständig
verbieten kann.

## 7. Enforcement-Punkte

Inbound-Layer rufen `enforce`, Services vertrauen ihren Aufrufern. Verdrahtet
sind u.a.: Document-REST (per-Doc READ/WRITE/CREATE), Projekt-/Tenant-Admin
(§3.2), Damogran-Compose (`Project WRITE/READ`), Office (`Document WRITE` vor
Token-Ausgabe), Execution (Cross-Project-Scope-Guard im `ExecutionRouter` +
tail/kill), Cross-Project-Spawn (`Project START`), Trillian-Session-Send
(`Session EXECUTE`), Kit-Tools (`Project WRITE/READ` auf dem Ziel-Projekt),
Tool-Template-Apply (`Project ADMIN` auf dem Ziel-Projekt, symmetrisch zum
REST-Zwilling `ToolTemplatesAdminController`), Inbox
REST+WS (`InboxItem` READ/WRITE, R5), Rollen-Verwaltung (§8) und der zentrale
`ToolDispatcher` (`EXECUTE` auf der tiefsten Scope-Resource, mit
team-aufgelöstem Subjekt). Die Doc-Tools prüfen am Auflösungspunkt:
Pfad-Zugriffe `Project READ` in `EddieContext.resolveProject`, Zugriffe **per
Dokument-Id** `Document READ` in `EddieContext.requireReadableById`.

Der Tool-Pfad löst Team-Mitgliedschaften über einen kurz-TTL-Cache auf
(`ToolDispatcher`), Cross-Scope-Tool-Aktionen über
`SecurityContextFactory.forToolSubject(...)`.

## 8. Speicherung, Bootstrap & Verwaltung

**Speicherung.** `role_assignments` (`RoleAssignmentDocument`, Kern), Key
`(tenantId, scopeType, scopeId, subjectType, subjectId)` → genau eine Rolle pro
Subjekt und Scope; `tenantRole` bei Scope TENANT, `projectRole` bei PROJECT.
Nur additiv, keine Deny-Einträge. `createdBy` ist, wer die Rolle zuletzt gesetzt
hat (`bootstrap` für Seeds).

**Bootstrap** (`RoleBootstrap`, schreibt ohne Vergaberegeln, idempotent):

- **Tenant-Bootstrap-Admin** → TENANT_ADMIN (`BootstrapBrainService` für Acme, anus-Setup-Wizard für den ersten User eines Tenants — das „Root-Konto").
- **Projekt-Ersteller** → Projekt-ADMIN (`ProjectLifecycleService.create`).
- **Trillian-Konto** → MEMBER im Projekt der Control-Session; ein bewusst gesetzter Eintrag wird nicht überschrieben.

- **`_user_<login>`-Hub** → Owner-Regel (§3.1), kein Eintrag nötig.

**Verwaltung:**

- **REST** — `/brain/{tenant}/admin/roles/tenant` (GET Liste, PUT `/{user}` mit `TenantRoleSetRequest`; `USER` entfernt den Eintrag) und `/brain/{tenant}/admin/roles/projects/{project}` (GET, PUT `ProjectRoleSetRequest`, DELETE `?subjectType&subjectId`).
- **Web-UI** — Tenant-Rolle in der Benutzerverwaltung (`users.html`, Karte „Tenant role", bietet nur Rollen bis zur eigenen an); Mitglieder im Projekt-Tab der Einstellungen (`ProjectMembersSection`, für Nicht-Admins verborgen).
- **LLM-Tools** — `role_list` (ADMIN des Scopes); `role_grant`/`role_revoke` ändern direkt im Rahmen der eigenen Befugnis und werden darüber hinaus zur **Anfrage** (§8b); `role_request_grant`/`role_request_revoke` fragen immer nur an.
- **anus** — `role list|show|set|remove` (Betreiber, SYSTEM; die strukturellen Regeln gelten), läuft headless über `--sudo`.

## 8a. Account-Lebenszyklus: Rollen folgen dem Namen, nicht dem Dokument

Eine Rolle ist auf `(tenant, username)` gekeyt, nicht auf die Mongo-Id — sie
verschwindet also **nicht** mit dem User-Dokument. Und Namen kommen zurück:
Service-Accounts folgen einem Schema (`_trillian-void-a7f3`), menschliche Logins
werden wiederverwendet. Eine liegengebliebene TENANT_ADMIN-Rolle würde **still**
vom nächsten Account gleichen Namens geerbt.

Die Naht ist **`UserLifecycleListener`** (`vance-shared`) —
`onUserCreated`/`onUserDeleted`. `RoleUserLifecycleListener` ruft in beiden
Fällen `RoleBootstrap.revokeAll`: Rollen weg, Rollen-Anfragen auf den Namen
expired.

- **Beide Enden, nicht nur `delete`.** Wer beim Create aufräumt, macht das Erben unmöglich, *ohne* beweisen zu müssen, dass der Delete-Pfad jemals lief.
- **Die Hälften scheitern verschieden.** `onUserDeleted` läuft **vor** dem Entfernen, eine Exception **bricht das Löschen ab**; `onUserCreated` läuft nach dem Insert, ein Fehler wird geloggt.
- **Erst anlegen, dann seeden.** Der Create-Listener würde einen Seed vor dem Account wegwischen — alle Seeding-Pfade seeden nach dem Create.

`RoleBootstrap.revokeAll` bleibt für Aufräumer **ohne** User-Dokument
(`TrillianSessionLifecycleHook`, `TrillianProjectDataHandler`); idempotent ist
Pflicht. Für `user/project inspect|delete|rename` liefern
`RoleSubjectUserDataHandler` (OWNED — Rollen gehen bzw. wandern mit),
`RoleAuthorUserDataHandler` (RECORD — wer vergeben hat) und
`RoleScopeProjectDataHandler` (Mitgliedschaften folgen dem Projekt) die Daten.

## 8b. Rollen-Anfragen

Ein Agent ändert Rollen mit der Befugnis des aufrufenden Users — und damit nie
über sie hinaus: Niemand vergibt eine Tenant-Rolle über der eigenen, niemand
ändert jemanden mit einer stärkeren, und eine Projekt-Mitgliedschaft braucht
ADMIN auf dem Projekt (`RoleAdministrationService`). Was dort scheitert, weil
es die eigene Befugnis übersteigt (`PermissionDeniedException` oder
`RoleAssignmentException.Kind.BEYOND_AUTHORITY`), wird von `role_grant`,
`role_revoke` und `account_create` automatisch zur **Anfrage**
(`RoleChangeSupport`). Alle anderen Ablehnungen (letzter TENANT_ADMIN,
Service-Account, unbekannter Name, externe Tenant-Rollen) bleiben Fehler — eine
Anfrage würde dort auch beim Entscheider scheitern.

Damit bleibt der Injection-Schutz, der früher „nie direkt“ hieß, auf das
Nötige beschränkt: Ein Agent, der fremden Text liest, kann mit einem direkten
Tool nichts erreichen, was der User nicht selbst in den Einstellungen könnte.
Was darüber hinausgeht, entscheidet ein Mensch.

`role_request_*` und
`user_project_request` (Trillian) fragen immer nur an. Sie schreiben ein `RoleRequestDocument`
(`role_requests`) und legen ein Inbox-Item (`APPROVAL`, nie `LOW`) bei jemandem
an, der entscheiden darf (Projekt-ADMIN, sonst Tenant-ADMIN; für TENANT_ADMIN
nur ein TENANT_ADMIN). Erst die Zustimmung führt `RoleRequestEffect` aus — als
der Antwortende, durch `RoleAdministrationService`, also mit seiner Befugnis
und allen Regeln zum Zeitpunkt der Entscheidung. Gleiche offene Anfragen werden
wiederverwendet; unentschiedene verfallen nach sieben Tagen
(`RoleRequestExpirySweeper`). Der angegebene Grund wird als unbestätigte
Behauptung angezeigt, nie als Systemtext.

## 8c. Agent-Tools für Konten, Teams und Rollen

Für Tenant-Admins verwaltet Eddie Konten, Teams und Rollen über Tools. Sie
prüfen wie die REST-Controller und handeln immer als der aufrufende User.
Ohne User (headless) wird abgelehnt statt als SYSTEM zu laufen, ebenso aus
einem auf sein Projekt gepinnten Prozess (`AdminToolSupport`). Alle Tools sind
`deferred`, Labels OPERATOR/EXECUTIVE. Manual: `_vance/eddie/manuals/accounts-teams.md`.

| Tool | Recht | Quota / Schutz |
|---|---|---|
| `account_list`, `account_describe` | `Tenant WRITE` (`account_describe` fürs eigene Konto ohne) | ohne `_vance-*` und Tombstones; zeigt Tenant-Rolle, eigene Projektrollen, Teams + deren Projektrollen |
| `account_create` | `Tenant WRITE` | Seats; nur Personen; **kein Passwort** (Chat-Verlauf, Export, Provider) — Login per Einstellungen oder SSO; optionale `tenantRole`/`projectRoles` über `RoleChangeSupport`, jede Rolle meldet ihr Ergebnis, eine abgelehnte macht das Konto nicht rückgängig |
| `account_update` | `User ADMIN` | nur Titel/E-Mail |
| `account_disable` / `account_enable` | `User ADMIN` | nie das eigene Konto; Enable prüft die Quota der Kontoart. Löschen bleibt anus (`user delete`) |
| `team_create` | `Tenant WRITE` | Team-Quota; Mitglieder müssen existieren |
| `team_update` | `Team ADMIN` | Titel/`enabled`, Einschalten prüft die Quota; ändert nie die Mitgliederliste |
| `team_delete` | `Team ADMIN` | Name doppelt (`confirmName`); meldet die Projekte, deren Mitgliedschaft wegfällt |
| `team_member_add` / `team_member_remove` | `Team ADMIN` | atomar (`$addToSet`/`$pull` in `TeamService`), sonst verliert ein Lesen-Ändern-Schreiben parallele Änderungen |
| `role_grant` / `role_revoke` | wie §8 | direkt oder Anfrage (§8b); Revoke einer Tenant-Rolle setzt `USER` |

`team_member_add` wirkt direkt, obwohl ein Mitglied die Projektrollen des
Teams erbt: `Team ADMIN` ist Tenant-ADMIN, und der hat ohnehin volle Rechte in
jedem Projekt.

## 9. Übergang vom früheren Simple-Auth

Keine automatische Migration. Die alte Collection `permission_grants` wird
nicht mehr gelesen; nach dem Umstieg vergibt der Betreiber die Rollen über anus
(`role set`), zuerst mindestens einen TENANT_ADMIN pro Tenant. Bis dahin ist
jeder User `USER` ohne Mitgliedschaft. Orientierung: Tenant-Grant `ADMIN` →
TENANT_ADMIN; Projekt-Grants `ADMIN`/`WRITER`/`READER` → `ADMIN`/`MEMBER`/`READER`;
tenant-weite WRITER/READER → Mitgliedschaften pro Projekt oder ein Team, das
alle enthält.

## 10. Non-Goals

Bewusst ausgeschlossen: benutzerdefinierte Rollen, per-Dokument-ACLs,
Feld-/Attribut-Level-Rechte, Deny-Einträge in der lokalen Speicherung (Verbote
kommen nur vom Provider-Veto), Rollen-Ablauf, Cross-Tenant-Rechte, ein Provider
pro Tenant, eine Betreiber-Rolle im Modell, Session-/Process-granulare Rechte.
Der `document-lock` (`lockedFor`) bleibt orthogonal — weicher Edit-Schutz,
nicht Autorisierung.
