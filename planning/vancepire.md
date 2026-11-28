# Vancepire — Plan

Entstanden in der Vancetope-Workbench; Pfade und Verweise auf Dateien, die nicht in diesem
Repository liegen, beschreiben den Ausgangsstand. Stand der Umsetzung: §5.0.

## 1. Ziel

Eine verschlankte, eigenständige Open-Source-Variante (AGPL) für die Forschung an
agentischen Loops: Wie baut man Agenten am besten? Konfiguriert wird wie bisher
über Dokumente.

**Abnahmekriterium** (alles andere darf weg):

1. Brain, Foot und MongoDB starten lokal.
2. Alle Engines inklusive Nutrimat laufen.
3. `qa/benchmark` und `qa/model-lab` laufen.
4. Ein Dritter kann eine eigene Engine als Maven-Abhängigkeit einbinden.
5. Chat, Insights, Dokument-Editor und Settings funktionieren im Web.

## 2. Entscheidungen

| Thema | Entscheidung |
|---|---|
| Verhältnis zu Vance | harter Fork, kein Abgleich; Übernahmen nur gezielt von Hand |
| Web-UI | schlankes Face |
| Addons | nur Backend, normale Maven-Abhängigkeit mit Spring AutoConfiguration |
| Addon-Laden beim Start, Paketierung | entfällt |
| App-Mechanik | entfällt komplett (Backend und Face) |
| Cluster | entfällt |
| Ausführung | Foot (Client, Daemon) **und** Runner |
| SMTP, IMAP | Agenten-Tools bleiben |
| Ursa (Scheduler, Events, Hooks) | bleibt |
| MCP | Client und Server bleiben; Anmeldung per Token, ohne OAuth |
| Doc-Kinds | alle bleiben, nur die der Addons entfallen |
| Git-Tools | bleiben |
| Sprache der Doku | nur Deutsch; Englisch später per Skript |
| Umbau | Branch `vancepire` im Vance-Repo (mit Historie) |
| Namen | Maven-Module werden `vancepire-*`; Java-Pakete (`de.mhus.vance`) und npm-Pakete (`@vance/*`) bleiben |
| Redis | nur die lokale Implementierung, umbenannt |
| `vancetope.*`-Settings-Schutz | bleibt; ggf. später umbenennen |
| Berechtigungen | fest eingebauter Provider; Rollen und Rollen-Anfragen bleiben, Team-Rollen entfallen (§4.3.1) |
| Iris | bleibt (einfacher, und Iris lässt sich damit testen) |
| Bild und Audio | bleiben, zum Testen und Ausprobieren |
| Decision-Modelle | bleiben vollständig: `zem`, `ai/decision` mit allen Providern, `zem_decide`, Tests |
| SSO | entfällt |
| Ziel-Repo | `../vancepire` (`mhus/vancepire`, leer); Maven-Root = Repo-Root, harte Kopie, frische Historie |

## 3. Ziel-Layout

```
vancepire/
  pom.xml                    Parent
  plugins/                   generate-java-to-ts-maven-plugin
  vancepire-api|shared|brain|foot|exec|toolpack|age/
  vancepire-runner|runner-protocol/
  vancepire-addon-nutrimat/  Referenz-Addon
  vancepire-distribution/    Bundle: Brain + Addons (heute vance-brain-community)
  client/                    pnpm-Workspace
  qa/                        ai-test, benchmark, model-lab
  specification/ planning/ readme/ agent/
  docker-compose.yaml        MongoDB, optional Brain
```

## 4. Backend

### 4.1 Module

| Modul | Aktion | Anmerkung |
|---|---|---|
| `plugins`, `vance-api`, `vance-shared`, `vance-brain`, `vance-foot` | behalten | verschlanken |
| `vance-toolpack`, `vance-exec` | behalten | `exec`: ffmpeg und Whisper bleiben, yt-dlp raus, Isolation bleibt |
| `vance-age` | behalten | `vance-runner-protocol` verschlüsselt damit; verschlüsselte Dokumente bleiben deshalb mit |
| `vance-runner`, `vance-runner-protocol` | behalten | Alternative zu Foot (§4.9) |
| `vance-addon-brain-nutrimat` | behalten | Referenz-Addon |
| übrige 24 Addons | raus | `zarniwoop`-Addon ist nur die Such-App, die Provider liegen im Brain |
| `vance-brain-community` | behalten | wird `distribution`, nur noch Nutrimat |
| `vance-anus`, `vance-anus-all`, `vance-backup` | raus | Ersatz: Bootstrap im Brain (§4.7) |

### 4.2 `vance-brain`

**Behalten — Forschungskern:** `ai`, `thinkengine`, alle Engine-Pakete
(`arthur`, `eddie`, `ford`, `frankie`, `marvin`, `vogon`, `zaphod`, `benjy`,
`hactar`, `slartibartfast`, `wonko`, `wowbagger`, `trillian`, `zem`, `jeltz`,
`agrajag`, `prak`), `magrathea` (Vogon hängt daran), `script`, `guard`,
`command`, `skill`, `recipe`, `prompt`, `memory`, `history`, `context`,
`events` (Verbindungen und Benachrichtigungen, nicht die Ursa-Events), `scheduling`, `enginemessage`, `delegate`, `execution`, `progress`,
`discovery`, `rag`, `insights`, `usage`, `llmtrace`-Anteile.

**Behalten — Plattform:** `tools` (siehe §4.4), `documents`, `ws`, `session`,
`chat`, `project`, `projects`, `thinkprocess`, `inbox` (Rückfragen der Agenten),
`access`, `permission`, `roles`, `users`, `me`, `tenant`, `bootstrap`,
`settings`, `settingform`, `servertool`, `sourceconfig`, `zarniwoop` (nur
wenige Provider, Vorschlag: SearXNG, Serper, Wikipedia, arXiv), `daemon`, `runner`,
`resources`, `inherit`, `wakeup`, `lease` (der MCP-Client nutzt Resource Leases),
`ursa`, `ursascheduler`, `ursaeventtrigger`, `ursahooks`, `mcpserver`, `sheet`,
`geocode` (Karten-Kind), `fenchurch`, `image`, `hotblack`, `audio` samt
Quota pro Aufruf.

**Raus:** `cluster`, `damogran`, `applications`, `addon`, `sso`,
`oauth`, `oauthserver`, `webdav`, `office`, `mailbox`,
`milliways`, `fook`, `centauri`, `jaglan`, `webgrab`, `followup`, `suggestion`, `starred`,
`uitheme`, `backup`, `home` (nur die Startseiten-Daten für `me`).

`lease` bleibt vollständig, mit Quota-Stufen und Admin-Oberfläche
(`LeaseAdminController`, `LeaseAdminService`, im Face `LeasesTab`). Es entfällt
nur, was zum Cluster gehört (Phase 7): `*InternalController`,
`HttpLeaseRevokedClient`, `LeasePodLiveness` und die Pod-Bezüge in
`LeaseAdminService` und `LeaseRevocationDispatcher` (Widerruf wirkt dann direkt
im Prozess). Im Face geht `ClusterTab`.

**Prüfen:**

| Paket | Frage | Empfehlung |
|---|---|---|
| `kit` (13k) | rund 30 QA-Tests setzen ihre Ausgangslage über Kits auf | behalten (§5.2); Lizenz-Gate und Store-Anteile prüfen |
| `vault` | Secrets für MCP/REST-Packs | nur `settings`-Provider |
| `python` | läuft auf dem Runner | behalten |
| `wizard`, `template`, `chattheme` | Komfort | raus |
| `uistate`, `teams`, `action`, `runs`, `help`, `cleanup`, `servicecatalog` | siehe unten | Empfehlung: behalten |

Entschieden: `profile`, `webui`, `notification(s)` und `megadodo` bleiben.

Befund zu den noch offenen Paketen (Empfehlung jeweils: behalten):

- `action` führt die Trigger-Aktionen von Scheduler, Events, Hooks, Magrathea
  und Spawn aus; ohne es läuft das Behaltene nicht.
- `runs` ist die Laufzeit-Sicht über Prozesse und Workflows, nützlich beim
  Testen; `ComposeRunSource` entfällt mit Damogran.
- `teams` hängt an Inbox-Zustellung und den Eddie-Tools (Team-Rollen
  entfallen, §4.3.1).
- `uistate` (Web-Zustand je User) und `help` (Hilfetexte) sind klein; die
  Texte werden in Phase 8 ausgedünnt.
- `cleanup` leert auf Knopfdruck den Papierkorb und dünnt Dokument-Archive aus.
- `servicecatalog` beschreibt angebundene Dienste und liefert Auslöser, die
  einen Dienst regelmäßig abfragen. Die Einträge zu Diensten mit OAuth
  (Google, Microsoft, Slack) werden gelöscht.
- `admin` (Modell-Katalog aktualisieren, Modelle und Recherche prüfen) bleibt.

### 4.3 `vance-shared` und `vance-api`

Folgen dem Brain. Eindeutig raus: `cluster`, `sso`, `oauthserver`,
`oauth`, `addon` (außer Interface `VanceAddon`),
`resourceoverride`, `starred`.
In `vance-api` die DTO-Pakete gleichen Namens.

Sonderfälle:

- **`home` und `homes`:** bleiben. `home` legt die System- und User-Projekte
  an, `homes` liefert das `HOME` für ausgeführte Kommandos.
- **`lease`:** bleibt (§4.2).
- **`redis`:** `VanceRedisMessagingService` + `LocalMessagingService` bleiben,
  umbenannt in `messaging`. Die echte Implementierung liegt in EE.
- **`permission` / `role`:** siehe §4.3.1.
- **Tenant / Projekt:** bleiben, daran hängt die Konfigurations-Kaskade.
- **Quotas:** User-, Team-, Projekt- und Geld-Quotas raus. `llmusage` bleibt
  als Messung. Die Quota-Stufen der Resource Leases und die
  Ursa-Trigger-Limits bleiben.
- **`settings`:** `VancetopePolicy` und die Prefix-Filter im `SettingService`
  bleiben. Keys gestrichener Subsysteme (`vancetope.jaglan.*`, `vancetope.sso.*`)
  entfallen. Ob der Präfix später umbenannt wird, ist offen (§7).
- **`storage`, `schema`:** alte `SchemaMigration`-Klassen und die
  Backfill-Migrationen entfallen, die neue Datenbank startet als Baseline.
- **Iris:** bleibt (`shared/irismodel`, `brain/ai/iris`, `ModelDiscoveryService`,
  `IrisDecisionProvider` für Zem, `IrisAudioProvider`, `IrisImageProvider`).

#### 4.3.1 Berechtigungen

- **Bleibt:** `PermissionService` mit den Prüfaufrufen, `RoleTable`,
  Tenant- und Projekt-Rollen je User, Rollenverwaltung in Brain und Web, die
  Rollen-Tools und die **Rollen-Anfragen** (Trillian braucht sie).
- **Austauschbarkeit raus:** Interface `PermissionProvider` und
  `LocalPermissionProviderConfiguration` entfallen, `LocalPermissionProvider`
  wird direkt verwendet; Test-Attrappen anpassen.
- **Team-Rollen raus:** `RoleSubjectType.TEAM`, `RoleTeam`, `TeamMembership`,
  `grantProjectTeamMember`, `RoleTeamLifecycleListener`, die Teams im
  `SecurityContext`, soweit nur Rechte sie nutzen, und die Team-Zeilen in
  `ProjectMembersSection`. Teams bleiben als Gruppierung (Inbox, Eddie-Tools).
- Der Acme-Seed vergibt dann Rollen je User (heute über zwei Teams).
  `PermissionDenialE2ETest` und weitere Tests bauen auf dieser Verteilung auf.

### 4.4 Tools und mitgelieferte Ressourcen

`brain/tools` folgt den Paketen: Familien eines gestrichenen Subsystems gehen
mit (`video`, `report`,
`pdf`, `starred`, `uitheme`, `jaglan`, `applications`).
`kinds` (10k) bleibt (§6).

Unter `vance-defaults/` müssen Recipes, Manuals, Prompts, Server-Tools,
Templates, Wizards, Workflows und Skills mitgezogen werden. Der Compiler findet
tote Verweise nicht, das Modell sieht sie aber im Prompt.

### 4.5 Addons

- Bleibt: `AutoConfiguration.imports`, `vance-defaults/` im Jar, Interface
  `VanceAddon` (Anzeige in Insights).
- Raus: `src/assembly/vab.xml`, `addon-stage.sh`, `loader.path` und ZIP-Layout,
  `AddonService`, `AddonDocument`, `AddonRepository`, `vance-addon.yaml`,
  `AddonManifestRegistry`, `AddonController`, Addon-DTOs.
- Neu: Anleitung „eigene Engine", Minimal-Addon, stabile SPIs benennen
  (`ThinkEngine`, Tools, Recipes, Guards); für alles andere keine
  Kompatibilitätszusage.

### 4.6 App-Mechanik

Raus: `brain/applications`, `tools/applications` (`app_rebuild`), `app:`-Zweig
in `TemplateService`/`TemplateLoader`, `ActiveAppContext` samt Feldern in
`ProcessSteerRequest` und `PendingMessageDocument`, Anteile in
`PromptContextBuilder` und `ClientTurnContextResolver`, Aufrufe in `Arthur`-,
`Eddie`-, `Frankie`- und `TrillianControlEngine`, Manuals `app-rebuild`,
`doc-kind-application`.

### 4.7 Bootstrap statt Anus

Keine Admin-Shell, auch nicht im Brain. Vorhanden sind schon
`InitSettingsLoader` (Settings pro Tenant aus YAML) und `BootstrapBrainService`
(`TenantService.ensure` legt auch die JWT-Schlüssel an).

- Eine Bootstrap-YAML: Tenant, Admin-User mit Rolle, Settings. Idempotent.
- Das Passwort kommt aus der Datei oder Umgebung und wird nur beim Anlegen
  gesetzt; ein ausdrücklicher Schalter setzt es zurück (Ausgesperrt-Fall).
- Der Acme-Demo-Seed mit fest eingebauten Passwörtern entfällt oder wird zur
  Beispiel-YAML.
- Laufende Verwaltung (User, Settings) über das vorhandene Web.
- Wartung (`project|user delete|rename`) entfällt, soweit das Web sie nicht
  abdeckt. Für Experimente reicht eine frische Datenbank.

### 4.8 Mail und Integrationen

Grundsatz: Es bleiben die **generischen** Mechanismen, keine eingebaute
Anbindung an einen bestimmten Dienst.

| Bleibt | Raus |
|---|---|
| LLM-Provider | `brain/oauth` komplett (Google, Atlassian, Slack, OIDC, MCP-OAuth) |
| MCP-Client (stdio, HTTP mit statischem Token) | Gmail-Tool-Factory (braucht OAuth) |
| MCP-Server mit Integration-Tokens | `brain/oauthserver` |
| REST/OpenAPI-Packs | `shared/mail` (Outbox für Systemmails), `EmailLoginService` |
| Skripting | Gmail-Client in `milliways` |
| Websuche und `web_fetch` | Bild-, Video-, PDF-**Suche**, Video-Transkript, Link-Preview |
| SMTP- und IMAP-Tools (`tools/mail`, `toolpack/mail`) samt Manuals | Manual `doc_oauth_tools` |

Der Mailversand selbst liegt in EE (`vance-ee-anus-cloud`) und fehlt im Fork
ohnehin. `tools/git` bleibt.

**MCP-Server.** `mcpserver` bleibt samt Integration-Tokens (`shared/access`,
`shared/integration`, Anteile in `brain/access`). Er hängt nicht am
OAuth-Server; umgekehrt sind die OAuth-Bezüge in `brain/access` zu lösen. MCP-
Clients, die zwingend OAuth verlangen, können sich nicht anmelden. Die Schalter
`vancetope.mcp.*.enabled` bleiben geschützt.

In `toolpack/mail/read` nur behalten, was die IMAP-Tools nutzen; der Rest
gehörte der Mailbox-App.

### 4.9 Runner

- Bleibt: `vance-runner`, `vance-runner-protocol`, `brain/runner`,
  `shared/runner`, `tools/runner`, WorkTarget `RUNNER`. Der Client-Pfad hängt
  nicht an `cluster` oder `lease`.
- Mit dem Runner bleiben `vance-age` (Protokoll) und `homes` (§4.1, §4.3).
- Die Registrierung gibt es heute nur in Anus (`runner set|keys|check`). Ersatz:
  Einträge in der Bootstrap-YAML (§4.7), pro Tenant oder Projekt; daneben bleibt
  die Konfiguration `vance.runner.fallback.*` als globaler Standard. Weiterhin darf kein Tenant, Agent oder Dokument den
  Brain auf einen anderen Host zeigen lassen.
- Der Runner braucht die öffentlichen Tenant-Schlüssel, der Brain den
  age-Schlüssel des Runners. Der Bootstrap muss beides ohne Handarbeit
  austauschen (gemeinsames Volume in `docker-compose`).
- Damogran bleibt gestrichen. Native-Image wird nicht verfolgt.

**Runner als zweiter Erweiterungspunkt.** Neben Addons (Loops) soll man mit
verschiedenen Runner-Implementierungen experimentieren können, zum Beispiel
Container oder MicroVM pro Job, entfernte Sandbox, Aufzeichnen und Abspielen
für wiederholbare Benchmarks, gezielt eingestreute Fehler.

- Zwei Wege: einzelne Operationen im Java-Runner ersetzen (`RunnerOperation`)
  oder das Protokoll aus `vance-runner-protocol` selbst implementieren, auch in
  einer anderen Sprache.
- Das Protokoll dokumentieren (Umschlag, Token, Operationen `file.*`,
  `exec.*`, `root.*`, `project.*`, `ping`, `info`; Fehlercodes).
- Festlegen, welche Operationen Pflicht sind; `info` meldet die unterstützten.
  `audio.*` bleibt, `video.*` entfällt mit yt-dlp.
- Konformitätstest, der gegen eine beliebige Runner-URL läuft, aus den
  vorhandenen Runner-Tests abgeleitet.
- Die Registrierung pro Projekt bleibt (nicht nur der globale Fallback), damit
  zwei Implementierungen nebeneinander vergleichbar sind. Die Bootstrap-YAML
  muss mehrere Runner abbilden.
- Benchmark-Ergebnisse halten Runner-ID und -Version fest.

## 5. Reihenfolge

Arbeit auf dem Branch `vancepire` in `repos/vance`, die Historie bleibt dort
erhalten. Nach jedem Schritt: Build und Unit-Tests grün, ein Commit.

- **Eigener Worktree** `repos/vancepire` in der Workbench (angelegt), damit der
  `main`-Checkout für parallele Arbeit unberührt bleibt. `wb build` arbeitet auf
  `main`; im Worktree wird direkt mit Maven und pnpm gebaut.
- **Module zuerst umbenennen** (Verzeichnisse und `artifactId`, auch Parent und
  Verweise in POMs, Skripten und Dockerfiles), zusammen mit dem neuen Layout.
  Solange die Namen gleich sind, überschreiben sich die Artefakte beider Stände
  in `~/.m2`. Das TS-Generator-Plugin braucht dafür ebenfalls eine eigene
  Kennung. Java-Pakete bleiben.
- **Branch nicht pushen.** `repos/vance` ist öffentlich, `qa/` kommt aus dem
  Workbench-Repo und ist vorher nicht bereinigt.
- `qa/` wird in den Branch kopiert (ohne Ergebnisordner und Secrets). Specs,
  Planung und Doku kommen erst in Phase 9 direkt ins Ziel-Repo.

### 5.0 Stand

**Phase 1 umgesetzt** (5 Commits ab `9c966d1c2`, nicht gepusht): Layout und
Modulnamen, `qa/` im Repo mit `scripts/qa.sh`, Bootstrap-Datei
(`VANCE_BOOTSTRAP_FILE`, `bootstrap.example.yaml`). Java-Build mit Unit-Tests,
Web-Build, Lint und Web-Tests grün, `qa/` kompiliert, Brain startet auf leerer
Datenbank und der angelegte Admin kann sich anmelden.

Offen aus Phase 1 oder dabei gefunden:

- `it`-Lane am 2026-11-26 auf `99e4f73d2` (`-Dserver.port=18090`): 335 Tests,
  5 Fehler, 3 übersprungen (`SchedulerKitImportTest`, im Quelltext
  deaktiviert). Die LLM-Lane ist nicht gelaufen.
  - 4 Fehler in `MultiBrainDocumentChangedEvent`, `MultiBrainOutboxReplay` und
    `MultiBrainProjectClaim`: ohne `vance-ee-brain-cloud` läuft der Brain als
    Einzelknoten (`SingleNodePeerPolicy`). Erwartet; die `MultiBrain*`-Tests
    werden in Phase 2 gelöscht.
  - `TrillianExposureE2ETest`, „neuer Head nach geschlossenem Head“: unstet,
    2 von 4 Läufen rot (Zeitlimit 25 s). Ursache offen, Vergleich mit `main`
    fehlt.
- Der Schlüsseltausch mit einem echten Runner ist nur per Unit-Test geprüft;
  `docker-compose.yaml` fehlt noch.
- Die Beispielprojekte aus `vance-qa` liegen in `qa/samples`, im neuen Repo
  unter AGPL wie alles andere, auch `qa/` (entschieden 2026-11-26).
- `qa/kits` enthält Fixtures aus `vance-kits` (Apache 2.0, Lizenz liegt bei).
- `sync-benchmarks.sh` (schreibt nach `vance-docs`) und die `qa-llm-*`-Skripte
  (rufen `wb` auf) sind nicht übernommen.
- Im Worktree schlägt Spotless mit `ratchetFrom=origin/main` auf alle
  verschobenen Dateien an; bauen mit `-Dspotless.check.skip=true
  -Dspotless.apply.skip=true`. Im neuen Repo neu bewerten.
- Für `confidential/` (LLM-Schlüssel, Judge-Konfiguration) hat der Worktree
  keinen eigenen Ordner; `init-settings.yaml` findet der Brain in der Workbench.

**Phase 2 umgesetzt** (2 Commits, bis `a2d66dd76`): 24 Addons, Anus, Backup
und die Pakete `facelift-*`, `vance-capture`, `block-editor` entfernt (2324
Dateien, rund 255.000 Zeilen). Der Acme-Seed ist standardmäßig aus, das
Profil `aitest` schaltet ihn ein. `MultiBrain*` gelöscht. Kalender- und
Kanban-Fälle aus vier Benchmarks gestrichen. Java-Build mit Unit-Tests,
Web-Build, Lint, Web-Tests und `qa/`-Kompilierung grün; das Bundle startet auf
leerer Datenbank, der Bootstrap-Admin kann sich anmelden, der Demo-User nicht.

Offen aus Phase 2:

- Benchmarks sind nicht gelaufen. Sie werden später wiederholt; ein Vergleich
  mit dem Stand vor dem Umbau ist nicht nötig (entschieden 2026-11-26).
- `it`-Lane auf `a2d66dd76`: grün, 329 Tests, 0 Fehler, 3 übersprungen. Der
  unstete Trillian-Test lief dabei durch; seine Ursache ist weiter offen.
- Im Face steckt die Addon- und App-Mechanik noch (Phase 3), ebenso Hinweise
  auf `vance-anus` in Oberflächentexten.

**Phase 3 umgesetzt** (3 Commits, bis `6fe9f3803`):

- Addons sind reine Maven-Abhängigkeiten; Insights listet die `VanceAddon`-Beans.
  Nutrimat hatte keine und hat jetzt eine.
- App-Mechanik in Backend und Web entfernt. Mit ihr entfiel die
  **Selection-Reference** („worauf eine Nachricht gezeigt hat“): Nur Apps
  haben sie erzeugt.
- Web nur noch Englisch, ohne `preview`-Seite und `OfficeEditor`.
- Geprüft: Java-Build mit Unit-Tests, Web-Build, Lint, Web-Tests,
  `qa/`-Kompilierung (vor dem letzten Web-Commit) und eine Sichtprüfung im
  Browser: Login, Start, Chat mit neuer Session, Cortex mit Checklist, Insights
  mit Addons-Tab, Settings, Profil, Runs, Inbox, Dokumente, Users.

Offen aus Phase 3:

- `it`-Lane auf dem Java-Stand von Phase 3 (`6fe9f3803`): grün, 329 Tests,
  0 Fehler, 3 übersprungen.
- Behoben (`141d7e7dd`): fünf Web-Einträge mit Editor-Hülle liefen ohne
  Pinia, `users.html` warf einen Fehler. Im Browser geprüft.
- Tote Verweise für Phase 8: Rezepte nennen Tools entfernter Addons,
  `ApplicationCodec` samt `*AppConfig` und das Manifest-Verständnis in
  `StarredService`.

**Phase 4 umgesetzt** (4 Commits):

- Entfernt: WebDAV, OnlyOffice, Web-Grab, Backup-Endpunkte, Teilen
  (`milliways`), Mailbox samt Gmail-Tools, Fook, Starred, Tenant-Theming,
  Video-Transkript, Bild-/Video-/PDF-Suche, Link-Preview, Feeds.
- OAuth-Client entfernt: externe Anmeldung samt MCP-OAuth, Web-Seiten,
  `auth.type: oauth` in Tool-Packs, die Anmelde-Prüfung beim Workflow-Start,
  der OAuth-Folgeschritt der Tool-Templates, Katalogeinträge (Google,
  Microsoft, Slack), Slack-Vorlage, Manual `oauth-tools`. Der Connection-Test
  für MCP-Server bleibt. Offene Pfade ohne Anmeldung, die von früher
  entfernten Türen übrig waren (Office, WebDAV, Designer), sind geschlossen.
- Jaglan entfernt (entschieden 2026-11-27): `_ext/`, die Protokolle `demo`,
  `local` und `ode`, Mount-Tools, Source-Kind, Vorlagen, Manual und die
  Mount-Zweige im `DocumentService`. Mit ihnen fielen die parametrisierten
  Lesezugriffe (Skript-API, Content-Endpunkt, Cortex-Tabs, `vance:`-Links)
  und die ungenutzte Backup-Abfrage.
- Geprüft: Java-Build mit Unit-Tests, Web-Build, Lint, Web-Tests,
  `qa/`-Kompilierung, Start auf leerer Datenbank mit Admin-Login und
  Ordnerliste. Eine Sichtprüfung im Browser fehlt.
- `it`-Lane auf `df80eb9d2` (nach Ode): grün, 318 Tests, 0 Fehler,
  3 übersprungen.

Offen aus Phase 4:

- Ode ist vollständig raus (entschieden 2026-11-27): Recherche-Protokoll,
  Kit-Quelltyp `ODE` und die Kit-Bereitstellung (`provisioning.yaml`), deren
  einziger Handler Ode war. Mit ihnen `encoding: plain`, `render:`, die
  Abrufparameter am Kit-Record und der Betreiber-Schalter `vancetope.ode.enabled`.
- Abweichung von §4.2/§4.4, **behalten** (entschieden 2026-11-27):
  `followup` (Eingabe-Vorschläge in CLI und Web), `suggestion`
  (Empfängerauswahl der Inbox), `tools/report` und die PDF-Tools
  (Dokumentexport, PDF lesen). `POST …/share/inbox` bleibt für das native
  Teilen der Desktop-/Mobil-App.
- `oauthserver` samt Consent-Seite und „Connected Apps“ geht mit SSO in
  Phase 5; `home` und `shared/mail`/`EmailLoginService` ebenfalls dort.
- Einmal schlug `SettingsGitAuthProviderTest` im Build fehl (JGit-Textbundle
  nicht gefunden); Wiederholung grün, Ursache offen.
- Einmal schlug `McpProjectSurfaceLabelsTest` beim Fortsetzen eines Builds mit
  `NoClassDefFoundError` (spring-expression) fehl; Wiederholung und voller
  Build grün, Ursache offen.

**Phase 5 umgesetzt** (3 Commits, 2026-11-27):

- SSO, E-Mail-Code-Login mit Mail-Outbox und OAuth-Server entfernt
  (`46c536d51`). Anmeldung nur noch mit Passwort; Integration-Tokens und
  Script-Run-Tokens bleiben. Ein MCP-Zugang, der per `oauth:` einschränkt,
  wird abgelehnt.
- Quotas entfernt (`27ccb9bc9`): Geld-Budgets, Turn- und Session-Limit,
  Projekt-, Seat-, Service-Account- und Team-Quota samt Formularen,
  Endpunkten und den Startseiten-Daten von `me`. `llmusage` misst weiter.
  Der Insights-Reiter „Quotas“ heißt „Storage“.
- Ein fester Rollen-Provider, Rollen nur für User (`3e570294e`):
  Interface, Veto und externe Tenant-Rollen entfallen. `RoleSubjectType` ist
  ganz entfernt (ein Enum mit einem Wert wäre tot). `TeamMembership` und die
  Teams im `SecurityContext` bleiben, weil die Inbox-Regel für Teamkollegen
  sie braucht. Der Acme-Seed vergibt Rollen je User.
- Nicht im Plan genannt und **behalten** (bestätigt 2026-11-27): der LLM-Notausschalter
  (einziges verbliebenes Gate vor Modellaufrufen) und das Speicher-Quota
  pro Tenant (`storage.quota.*`).
- Die Abweichungen bei `RoleSubjectType` und `TeamMembership` sind ebenfalls
  bestätigt.
- Behoben: Der Cortex zeigte seit Phase 3 keinen Ordnerbaum mehr
  (`show-sidebar` fehlte in `EditorApp.vue`).
- Geprüft: Java-Build mit Unit-Tests, Web-Build, Lint, Web-Tests,
  `qa/`-Kompilierung, Start auf leerer Datenbank mit Admin-Login, Dev-Server
  mit Acme-Rollen. `it`-Lane auf `f57473795`: 276 Tests, 1 Fehler, 3
  übersprungen. Rot war
  `MagratheaReclaimE2ETest.exhausted_attempts_…` (`DONE` statt `FAILED`);
  die Klasse lief danach dreimal grün. Der Test beschreibt selbst ein Rennen
  gegen den Executor, die Ursache ist nicht abschließend geklärt.
- Eine Datenbank von vor Phase 5 passt wegen des Rollen-Index nicht mehr:
  `role_assignments` und `role_requests` löschen (in der Dev-Datenbank
  geschehen).

**Phase 6 umgesetzt** (`158c20579`, 2026-11-27):

- Damogran entfernt: Compose-Runner mit Tools und REST-Endpunkten, die
  Lauf-Quelle, das Dokument-Kind `compose` samt Cortex-Ansicht und der
  Endpunkt `GET …/process/{id}/messages`, der nur Compose-Ausgaben bediente.
- Video entfernt: yt-dlp, die Runner-Operation `video.transcript` und die
  Whisper-Anbindung des Runners (sie diente nur dem Transkript). `audio.*`
  bleibt auf dem Runner, Whisper bleibt im Brain für `audio_transcribe`.
- Geprüft: Java-Build mit Unit-Tests, Web-Build, Lint, Web-Tests,
  `qa/`-Kompilierung, Start auf leerer Datenbank mit Admin-Login.
- `it`-Lane auf `158c20579`: 270 Tests, 6 Fehler, 3 übersprungen. Fünf davon
  in `SettingsVaultE2ETest` (nutzte den Compose-Endpunkt), einer in
  `MagratheaReclaimE2ETest` (Rennen gegen den Executor, jetzt über einen
  Haltepunkt behoben). Beide Klassen nach dem Fix grün; die volle Lane lief
  danach nicht erneut.
- Offen, nach Phase 8 verschoben (entschieden 2026-11-27): Das Kriterium
  „Coding-Benchmark läuft über Daemon und Runner“ ist nicht geprüft. Der
  Benchmark kostet Tokens und läuft nur auf Wunsch; `CodingWorkerBenchmark`
  nutzt heute nur das Work-Target `RUNNER`, für den Daemon-Weg fehlt ein Fall.

**Phase 7 umgesetzt** (`82faf08ff`, `7c45d9c00`, 2026-11-27):

- Redis-Naht umbenannt (`82faf08ff`): `shared.messaging.MessagingService` im
  Prozess, nur noch Publish/Subscribe und Hash-Operationen.
- Cluster entfernt (`7c45d9c00`): `cluster` in Brain, Shared und API,
  Weiterleitung zwischen Pods, Projekt-Leases und Placement, die
  `/internal`-Endpunkte samt Shared Secret, der Insights-Reiter „Cluster“.
- Projekte: Soll (`status`) und Ist (`actualState`) bleiben. Beim Start wird das
  Ist zurückgesetzt, ein Autostart-Tick (`vance.project.autostart.*`) startet,
  was laufen soll (`PERMANENT` oder `AUTO` mit Bedarf); beim Stoppen werden die
  laufenden Projekte entladen. Maschinen-Auslöser (Event, Hook, Scheduler)
  wecken weder `IDLE` noch `SUSPENDED`.
- `ProcessInstance` (zufällig je Start) ersetzt die Pod-ID bei Resource Leases
  und Magrathea-Claims.
- Einstellungen: `vance.cluster.wakeup.*` und `idle-unload.*` heißen jetzt
  `vance.project.*`.
- Mit entfernt, weil ohne Aufrufer: `ProjectIdleDetector` (die Bewertung
  „verwaist“ löste nur die Admin-Shell über den internen Endpunkt aus) und der
  reservierte Scheduler für Heartbeat und Lease-Verlängerung.
- Geprüft: Java-Build mit Unit-Tests und PMD, Web-Build, Lint, Web-Tests,
  `qa/`-Kompilierung, zwei Starts mit derselben Datenbank (Admin-Login,
  Autostart eines `PERMANENT`-Projekts, `STOPPED` nach dem Stoppen).
- `it`-Lane auf `7c45d9c00`: 263 Tests, 1 Fehler, 3 übersprungen. Rot war
  `ExecutionRegistryE2ETest` (Timeout bei `client_exec_kill` an die CLI); die
  Klasse lief danach dreimal grün. Ursache nicht geklärt.
- Eine Datenbank von vor Phase 7 passt wegen der `projects`-Indizes nicht mehr:
  `home_pod_idx` und `owner_required_idx` löschen.
- Offen für Phase 8: Das Wort „Pod“ steht noch in Kommentaren, Logtexten und
  einigen Namen (rund 900 Zeilen in 325 Java-Dateien), darunter
  `PodCapabilities`, die Felder `pod`/`podId`/`podBound` der Resource Leases
  und `LocationService.getPodAddress`. Das Kriterium „kein Pod-Begriff mehr“ ist
  damit nur im Verhalten erfüllt, nicht in der Benennung.

**Phase 8 umgesetzt** (`066e3a70e`, `fe508e324`, `bc4873c31`, `95684c8c6`,
2026-11-27/28), Abnahme §1 bis auf die Benchmarks:

- Entfernt: zentrale Resource-Overrides (Modellkatalog liest nur noch den
  Classpath), DTOs, Services, SPIs und Methoden ohne Aufrufer, tote Verweise in
  Rezepten, Manuals und Vorlagen, deutsche Hilfetexte.
- Schema-Migrationen: die alte Kette ist weg, es bleibt `BaselineAnchorMigration`
  (`2026-11-27_001`). Eine Entwicklungsdatenbank von vor Phase 8 braucht die
  Lease-Collections neu (`resource_lease_holders`, Zähler).
- Betreiber-Schalter `vancetope.*` lassen sich über die Bootstrap-Datei setzen
  (seit Anus fehlt, gab es dafür keinen Weg).
- „Pod“ ist auch in der Benennung weg (`instanceId`, `HostCapabilities`,
  `workerAddress`, `VANCE_HOST_IP`).
- Marke nach §6.2: Zeichen 𝕧 als SVG-Pfad, Name „Vancepire“, CLI-Befehl
  `vancepire`, Konfigordner `.vancepire`. Neues `README.md` mit Schnellstart und
  der Anleitung für eine eigene Engine, `docker-compose.yaml` für MongoDB.
  Protokoll-Namen (`X-Vance-*`, `vancetope1.`, `vancetope.*`) und die URLs der
  Kit-Bibliothek bleiben.
- `vancepire-runner/Dockerfile` (fehlte: die Runner-Tests liefen bis dahin gegen
  das Image von Vancetope).
- Produktfehler behoben: Schreibende `file_*`-Werkzeuge auf dem Runner tragen
  wieder das Label `workspace`, damit die History-Tags `FILE_EDIT` und den Pfad
  festhalten.
- Geprüft: `mvn clean install` mit Unit-Tests und PMD, Web-Build, Lint,
  Web-Tests, `qa/`-Kompilierung, Start mit Bootstrap, im Browser Login, Start,
  Chat, Dokumente, Cortex, Insights und Settings ohne Konsolenfehler.
- `it`-Lane auf `066e3a70e`: 261 Tests, 0 Fehler, 41 übersprungen (38 ×
  `RunnerE2ETest` ohne Image, 3 × im Quelltext abgeschaltet). Mit dem neuen
  Image 38/38 grün. Nach dem Label-Fix fünf Runner- und MCP-Klassen
  wiederholt (52 Tests grün), nicht die volle Lane.
- LLM-Lane (`scripts/qa-llm-usage.sh`, drei Modell-Stufen): erster Lauf 94
  Klassen, 87 grün, 7 auf allen Stufen rot, 1,13 USD, rund 6,4 Stunden. Fünf
  Fehler lagen an veralteten Tests oder am Kit, einer an einem durch den Umbau
  doppelten Bean im Test, einer teils am Produkt (Label). Nach den Korrekturen
  sind alle sieben grün, insgesamt rund 1,41 USD.
  `SlartibartfastFramingLlmTest` besteht nur mit dem Sonnet-Modell: das
  GLM-Modell läuft in sein Ausgabelimit. `CreatorSourceAnalysisLlmTest` steht
  auf der Skip-Liste, bis das Repo veröffentlicht ist.

Offen aus Phase 8:

- Benchmarks nicht gelaufen (kosten Tokens, nur auf Wunsch); `qa/benchmark` und
  `qa/model-lab` kompilieren. Der Daemon-Fall im `CodingWorkerBenchmark` fehlt.
  Damit ist §1, Punkt 3 nicht geprüft.
- §1, Punkt 4 (eigene Engine als Maven-Abhängigkeit) ist beschrieben, aber nicht
  mit einem Beispielprojekt erprobt.
- §4.9: Protokollbeschreibung, Konformitätstest und Runner-Kennung in den
  Benchmark-Ergebnissen.
- Wizards, Dokumentvorlagen und Chat-Themes: noch nicht entschieden.
- Skill-Skripte ohne deklarierte `params` bekommen leere Argumente (wie in
  Vancetope).
- `qa/model-lab/fixtures/tool-surface.json` ist ein alter Mitschnitt und nennt
  noch entfernte Werkzeuge; einzelne Kommentare erwähnen entfernte Features.

**Phase 9 umgesetzt** (2026-11-28, nach `github.com/mhus/vancepire` gepusht):

- Neues Repo `vancepire` mit einem Initial-Commit: harte Kopie der versionierten
  Dateien von `95684c8c6`.
- Bereinigt: persönliche und Arbeitgeber-Angaben, interne Hosts und Adressen,
  lokale Pfade, CLI-Verläufe, `CHANGELOG.md`, Release-Workflow, ein
  Live-Test mit privatem Postfach und ein manueller Test auf Session-Exporten.
- Doku nach §8: 118 Specs aus `public/` und die genannten der obersten Ebene,
  ausgewählte Pläne und Beschreibungen. Zusätzlich weggelassen: Review-Berichte
  (mögliche Sicherheitsbefunde zu Vancetope), `specification/reference/`,
  Betriebs-, Deployment- und Lasttest-Dokumente.
- Neu geschrieben: `vision`, `addon-system`, `project-lifecycle`, Spec-Index,
  `CLAUDE.md`, `AGENT.md`, `agent/build-test.md`; die übrigen Regeldateien
  zugeschnitten, `subsystems.md` und `business.md` nicht übernommen.
- `CLA.md` und der CLA-Workflow sind dabei (entschieden 2026-11-28).
- Doku mit zwei günstigen Modellen über `pi` auf private und veraltete Angaben
  geprüft. Daraufhin vier Pläne entfernt, die auf nicht öffentlichen Quellcode
  eines fremden Werkzeugs aufbauen, private Namen und Pfade ersetzt, eine
  Anleitung für die Admin-Shell entfernt und veraltete Stellen korrigiert oder
  mit einem Hinweis „Stand Vancepire“ versehen.
- Geprüft im neuen Repo: `mvn clean install` mit Unit-Tests, PMD und Spotless,
  Web-Build, Lint, Web-Tests, `qa/`-Kompilierung, Start auf leerer Datenbank mit
  Login, Suche nach Schlüsseln, `it`-Lane (261 Tests, 0 Fehler, 3
  abgeschaltet).

Offen:

- Releases mit eigenem Release-Workflow, später.
- In nicht überarbeiteten Specs erwähnen einzelne Abschnitte noch Gestrichenes;
  einige Verweise in Doku und Kommentaren zeigen auf nicht übernommene Dateien.
- Spotless prüft gegen `origin/main`: vor dem ersten Push lokal mit
  `-Dspotless.ratchetFrom=HEAD` bauen. Der Build braucht ein Git-Repo mit Commit.

| Phase | Inhalt | Fertig, wenn |
|---|---|---|
| 1 | Branch und Worktree, neues Layout und Modulnamen (`git mv`), `qa/` hineinkopieren, EE-Abhängigkeiten aus `ai-test` lösen, Bootstrap nach §4.7 inklusive Runner-Registrierung (§4.9) bauen | Build grün, Start auf leerer DB |
| 2 | Addons (außer Nutrimat), Anus, Backup, Desktop/Mobile/Capture; Benchmarks anpassen (§5.4) | Build grün |
| 3 | Addon-Mechanik und App-Mechanik, Face verschlanken (OAuth- und SSO-Seiten erst mit dem Backend) | Web-Abnahme (§1, Punkt 5) |
| 4 | Integrationen (§4.2, §4.8) | Build grün |
| 5 | SSO, OAuth, Quotas, Provider-Austausch und Team-Rollen (§4.3.1) | Login und Bootstrap laufen |
| 6 | Damogran; Video-Anteile (yt-dlp) in `exec` und Runner | Coding-Benchmark läuft über Daemon und Runner |
| 7 | Cluster, Redis umbenennen | Ein-Prozess-Betrieb, kein Pod-Begriff mehr |
| 8 | Tote Settings, Recipes, Manuals, Tools; Pod-Benennungen; Logo und Schriftzüge (§6.2); LLM-Lane (einmal) und Benchmark-Lauf (auch Daemon-Weg) | Abnahme §1 |
| 9 | Harte Kopie nach `../vancepire`, Specs und Planung (§8), Veröffentlichung (§9) | neues Repo steht |

Phase 7 ist der riskanteste Schnitt: Home-Pod und Projekt-Lease greifen in
Projekte, WebSocket und Tools. Der Lane-Scheduler bleibt.

QA-Tests gestrichener Features werden in derselben Phase mitgelöscht (§5.1 ff.).

### 5.1 QA: Rahmen

QA und Benchmark sind zusammen das Experimentier-Framework und bleiben.

| Teil | Aktion |
|---|---|
| `qa/ai-test` (196 Testklassen: 83 `it`, 96 `llm`, 17 `manual`) | behalten |
| `qa/benchmark` (25 Klassen) und `results/` | behalten; Ergebnisse vor dem Import auf private Inhalte prüfen |
| `qa/model-lab` | behalten |
| `qa/kits`, `qa/configurations`, `init-settings.yaml.dist` | behalten; Passwörter und Hosts prüfen |
| Lanes `it` (Default), `llm` (`all`), `manual` | behalten, Tag-Konvention unverändert |
| `scripts/qa-llm-*`, `sync-benchmarks.sh`, `LLM-LANE.md` | mitnehmen |
| `wb qa` | durch ein kleines Skript im neuen Repo ersetzen (Lanes, Entfernen der LLM-Credentials in `it`, Docker-Shims) |
| `anus-test`, `system-tests`, `tui-lab` | raus |
| `qa/ai-test-results` (68 MB, eingecheckt), `qa/results` | nicht importieren |

**LLM-Lane:** läuft in der Migration nur einmal, in Phase 8, wenn alle
Streichungen erledigt sind (kostet LLM-Geld, Start nur auf Auftrag). Dazwischen
genügt die `it`-Lane. Vorher braucht der Worktree Zugang zu den
LLM-Einstellungen.

### 5.2 QA: Kits als Fixtures

Tests laden ihre Ausgangslage über `KitService`, teils aus `qa/kits`, teils aus
dem **externen Repo** `repos/vance-kits/qa/…`. Die benötigten Fixtures nach
`qa/kits` holen, damit das neue Repo für sich allein läuft.

### 5.3 QA: Tests, die mit Features wegfallen

| Grund | Tests |
|---|---|
| Cluster | `MultiBrain*` (6), `ProjectIdleE2ETest` |
| SSO, OAuth | `SsoLogin`, `EmailLogin`, `OAuthServer`, `McpClientOAuth` |
| Quotas, Overrides | `AccountQuota`, `UserLlmQuota`, `CentralResourceOverride`, `LlmBudgetAi` |
| Damogran, Fook, Microsoft | `ComposeRun`, `ComposeBlockRun`, `FookSessionAnalysis` (E2E und LLM), `MicrosoftGraphLive` |

In der jeweiligen Phase zu entscheiden: `FootRemoteControlE2ETest`,
`ProjectArchiveE2ETest`, `MagratheaReclaimE2ETest`, `LlmPowerAiTest`.

Es bleiben, teils mit Anpassungen: die Hook-, Event- und Trigger-Tests
(einschließlich `UrsaTriggerQuota`), die MCP-Server- und Trillian-Exposure-Tests
(Anmeldung ohne OAuth) sowie `ResourceLeaseE2ETest` (Cluster-Anteile anpassen).

EE-Abhängigkeiten (`vance-ee-brain-cloud`, `vance-ee-anus-cloud`) aus dem POM
entfernen.

### 5.4 QA: Benchmarks anpassen

`benchmark` hing am Calendar-Addon; die Kalender- und Kanban-Fälle aus
`AntiHallucination`, `DocumentKinds`, `HowDoIReflex` und `ToolFamily` sind in
Phase 2 gestrichen. Der Benchmark wird später neu gemessen. Vergleichbarkeit
mit Ergebnissen von vor dem Umbau ist kein Ziel.

## 6. Face

| Bereich | Aktion |
|---|---|
| Seiten Chat, Cortex, Insights, Settings, Login, Profil | behalten |
| Inbox, Runs, Users | behalten, schlank |
| `addon.html`, `preview` | raus (Phase 3) |
| `oauth-consent`, `oauth-providers` | raus mit dem Backend (Phasen 4 und 5) |
| `connected-accounts` | der Teil für externe Konten geht mit OAuth; die Verwaltung der Integration-Tokens (MCP) bleibt |
| `platform/`: `addon*`, `loadCortexMenu`, `loadProfileTabs` | raus (Phase 3); `cortexMenu` bleibt, das Face nutzt es selbst |
| `platform/sso*` und die SSO-Teile von Login und Profil | raus mit dem Backend (Phase 5) |
| `platform/`: `facelift*`, `desktopAgentTools`, `shared/src/facelift` | behalten (§6.1) |
| Module Federation (`@module-federation/vite`) | raus |
| Pakete `facelift-*`, `vance-capture`, `block-editor` | raus |
| Pakete `generated`, `shared`, `components`, `kind-registry`, `runner-registry` (Ausführen im Cortex) | behalten samt `age` |
| `kindViews/` Konfiguration (Forms und `*SettingsProvider`) | behalten, ohne gestrichene Subsysteme |
| `kindViews/` Dokument-Ansichten | alle behalten, samt Bibliotheken |
| `OfficeEditor` (OnlyOffice-Anbindung, `brain/office`) | raus: externer Dienst, kein Doc-Kind; DOCX-Ansicht bleibt |
| Doc-Kinds der Addons (`calendar`, `timeline`, `canvas`, `contact`, `contact-board`, `finance-tree`, `scribble`, `workpage`, `vance-feed-source`, `application:*`) | entfallen mit den Addons |
| Kind `compose` | entfällt mit Damogran |
| `workflowGraph/` | behalten (Magrathea/Vogon) |
| Übersetzungen | nur `en` |

### 6.1 Clients

- **Foot** bleibt (CLI, Daemon).
- **Desktop-, Mobile- und Capture-App** kommen nicht ins Repo. Genutzt werden
  die Apps von Vancetope gegen einen Vancepire-Server.
- Dafür bleiben im Face die Brücken zum Wrapper, und diese Verträge bleiben
  unverändert, auch beim Umbenennen: `window.vanceFacelift`, die Desktop-Bridge,
  die Produktkennung in der Runtime-Config, Passwort-Login mit Refresh, die
  WebSocket- und `client-tool-register`-Nachrichten.
- Kompatibilität ist kein zugesagtes Ziel: Beim harten Fork können neuere
  Vancetope-Apps abweichen. Nach Phase 3, 5 und 7 einmal mit der Desktop-App
  prüfen.
- Bekannte Lücke: Die iOS-Share-Extension schickt an `…/share/inbox`
  (`milliways`, entfällt). Browser-SSO der Apps entfällt mit SSO.

### 6.2 Marke

Am Ende bekommt Vancepire ein eigenes Zeichen und eigene Schriftzüge, damit es
nicht die geschützte Marke von Vancetope benutzt und unterscheidbar ist.

- **Zeichen:** 𝕧 (U+1D567, Double-Struck) statt des kursiven 𝑣. Wie bisher als
  SVG-Pfad aus STIX Two Math, nicht als Font-Glyph: `VanceLogo.vue`,
  `favicon.svg`, Icons unter `_vance/webui/icons/` (`vancetope.svg` ersetzen).
- **Name:** „Vancetope" wird in allem Sichtbaren zu „Vancepire": Face und
  Übersetzungen (`en.ts`), Brain- und Foot-Banner, CLI-Kommando und
  Distribution, Prompts und Manuals, README, Doku. Heute rund 60 Dateien in
  Face, Components, Brain, Foot und README.
- **Quell-Verweise:** Der Link in Bannern und Web-UI (AGPL-Angebot des
  Quelltexts) zeigt auf `github.com/mhus/vancepire`.
- **Nicht ändern:** die Verträge zu den Vancetope-Apps aus §6.1, besonders die
  Produktkennung `vance` in der Runtime-Config. Die Apps selbst zeigen weiter
  das Vancetope-Icon.
- `specification/public/corporate-design.md` gehört nicht zu den behaltenen
  Specs; für Vancepire reicht ein kurzer Abschnitt zu Zeichen, Name und Farbe.

## 7. Offene Punkte

1. **Lizenz für Addons:** Unter AGPL gelten sie sehr wahrscheinlich als
   abgeleitete Werke. Gewollt? Dann ins README, sonst Ausnahme rechtlich prüfen
   lassen.
2. Dateien aus `instructions/` mitnehmen? Vorerst nicht; der Verweis am Anfang
   dieses Plans läuft dann ins Leere.
3. Pakete in §4.2 „Prüfen“.
4. Settings-Präfix `vancetope.` (samt `VancetopePolicy`) später umbenennen?
5. Markenfarbe: Navy behalten oder zur besseren Unterscheidung wechseln?

## 8. Specs, Planung, Doku

Die Dokumente kommen mit, damit zum Code auch Begründungen und Messungen
vorliegen. Regel: **Ein Dokument bleibt, wenn sein Gegenstand bleibt** oder wenn
es eine Erkenntnis zu Loops, Prompts, Tools oder Memory festhält.

| Quelle | Aktion |
|---|---|
| `specification/public/` (178) | 118 behalten (§8.1), 60 raus |
| `specification/` oberste Ebene | behalten: `README`, `java-cli-modulstruktur`, `addon-system`, `document-change-events`, `engine-message-routing`, `execution-und-persistenz`, `multi-user-sessions`, `schema-migration`, `model-catalog-sync`, `session-groups`; Rest raus |
| `specification/reference/` | prüfen: Analysen fremder Tools und Chat-Transkripte; nur Eigenes und Zitierfähiges |
| `specification/deprecated/` | raus |
| `planning/archive/` (305 Einträge) | nach der Regel auswählen; Engine-, Prompt-, Tool-, Memory-, Benchmark- und Messdokumente im Zweifel behalten |
| `planning/rejected/` | behalten, soweit Thema bleibt: verworfene Wege sind Forschungswert |
| `planning/use-cases/` | behalten |
| `planning/vancepire.md` | mitnehmen |
| übrige offene Pläne (`microsoft-connector`, `oiax-product-split`) | raus |
| `readme/` (160 Dateien) | nach der Regel; Deployment, Store, App-Releases und Betrieb raus |
| `agent/`, `CLAUDE.md`, `AGENT.md` | übernehmen und auf den Fork zuschneiden |
| `instructions/`, `confidential/`, Session-Exporte | nicht importieren |

Vorgehen: nach den Code-Phasen (der Code entscheidet, was bleibt). Danach

1. tote Verweise suchen (auf gestrichene Dateien, Klassen, Module),
2. in behaltenen Specs die Abschnitte zu gestrichenen Features entfernen,
3. interne Angaben bereinigen. Eine erste Suche nach Hostnamen, internen
   Adressen, `confidential/` und EE-Verweisen trifft rund 60 Dateien in
   `planning/`, rund 40 in `readme/`, rund 20 in `specification/` sowie
   `agent/`.

Die Ausnahme für Erkenntnisse gilt für `planning/` und `readme/`. Specs
beschreiben den Stand des Codes: Fällt das Subsystem weg, geht die Spec nicht
mit. `vision`, `addon-system`, `project-lifecycle` und `trillian-exposure`
beschreiben teils Gestrichenes und müssen überarbeitet werden. `runs-view`,
`megadodo-system` und `help-system` bleiben mit ihrem Code (§4.2). Die Dokumente bleiben deutsch; englische Fassungen entstehen später
per Skript und werden nicht aus `vance-docs` übernommen.

### 8.1 Behaltene Specs aus `specification/public/`

**Grundlagen:** `vision`, `architektur-scopes-clients`, `project-lifecycle`,
`settings-system`, `vault-access`, `permission-system`, `password-security`,
`help-system`

**Engines und Loops:** `think-engines`, `arthur-engine`, `eddie-engine`,
`ford-engine`, `frankie-engine`, `marvin-engine`, `vogon-engine`,
`zaphod-engine`, `benjy-engine`, `hactar-engine`, `slartibartfast-engine`,
`wonko-engine`, `wowbagger-engine`, `zem-engine`, `jeltz-engine`,
`agrajag-engine`, `nutrimat-engine`, `trillian-engine`, `trillian-nature-adam`,
`trillian-exposure`, `structured-engine-output`, `process-delegate`,
`engine-commands`, `plan-mode`, `structure-tool`

**Steuerung, Prompts, Memory:** `recipes`, `recipe-routing`,
`prompts-and-manuals`, `prompt-caching`, `skills`, `shooty`, `agent-document`,
`how-do-i`, `light-llm-service`, `llm-resource-management`, `memory-compaction`,
`memory-knowledge-management`, `knowledge-graph`, `rag`, `session-compact`,
`session-crop`, `session-duplicate`, `session-lifecycle`

**Tools und Ausführung:** `server-tools`, `tool-availability`,
`mcp-tool-routing`, `work-target`, `foot-sandbox`, `foot-tool-packs`,
`foot-remote-control`, `desktop-agent-tools`, `script-engine`,
`script-document-api`, `agent-toolbox`, `zarniwoop-service`,
`integrationen-externe-systeme`, `homes`, `lease-system`, `mcp-server`,
`mcp-project-access`, `integration-tokens`, `fenchurch-service`,
`hotblack-service`, `image-manipulation`, `voice-mode`

**Workflows und Auslöser:** `workflows`, `scheduler`, `execution-modes-trigger`,
`trigger-actions`, `events`, `ursahooks`

**Kanäle und Nutzerinteraktion:** `websocket-protokoll`, `live-ws`,
`documents-channel`, `signals-channel`, `user-progress-channel`,
`user-notification-channel`, `client-protokoll-erweiterbarkeit`,
`user-interaction`, `maximegalon-system`, `runs-view`, `megadodo-system`

**Dokumente und Web:** `document-refs`, `document-versioning`, `document-lock`,
`document-review`, `inline-and-embedded-content`, `doc-kind-chart`,
`doc-kind-checklist`, `doc-kind-data`, `doc-kind-diagram`, `doc-kind-graph`,
`doc-kind-items`, `doc-kind-mindmap`, `doc-kind-questions`, `doc-kind-records`,
`doc-kind-tree`, `doc-kind-map`, `doc-kind-qrcode`, `doc-kind-sheet`,
`doc-kind-slides`, `foreign-document-access`, `web-ui`, `cortex`, `settings-panel`, `setting-forms`,
`vance-facelift`, `document-encryption`

**Erweiterung:** `addon-system`, `kits`

## 9. Veröffentlichung

- Harte Kopie des Branch-Stands nach `../vancepire`, ohne
  `.git` und Build-Ordner; ein Initial-Commit. Push erst nach den Prüfungen.
- Prüfen: Secrets, `confidential/`, interne Hostnamen, Session-Exporte,
  eingecheckte Logs und `data/`-Ordner, kommerzielle Inhalte, Verweise auf EE.
- Dokumentation: README (Forschungsziel, Quickstart, Herkunft aus Vancetope),
  Addon-Anleitung; Specs und Planung nach §8.
- `LICENSE.txt` (AGPL-3.0-only) übernehmen, `CLA.md` bewusst entscheiden.

## 10. Umfang (Schätzung)

Heute grob 600k Zeilen Java ohne Tests, davon 346k im Brain. Es dürfte ein Viertel
bis ein Drittel wegfallen; nach Phase 4 neu messen.
