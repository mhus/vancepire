# Vancetope — MCP Project Access

> Die **zweite MCP-Tür**: projektscharfe, config-reglementierte Fläche für
> externe Agenten unter `POST /brain/{tenant}/mcp/{project}` — das bewusst
> enge Gegenstück zum [globalen MCP-Server](mcp-server.md), der das volle
> Tool-Inventar exponiert. Zwei Türen, zwei Trust-Modelle, getrennte
> Endpoints; keine ersetzt die andere.
>
> **Status:** Phase 1 implementiert (2026-10-08). Implementations-Doku:
> [`readme/mcp-project-access.md`](../../readme/mcp-project-access.md),
> Setup-How-to: [`readme/mcp-project-access-setup.md`](../../readme/mcp-project-access-setup.md).
> Planung und verworfene Alternativen (Sessions über MCP, Phase-2-Flags):
> `planning/archive/mcp-project-access.md`.
>
> Siehe auch: [`integration-tokens.md`](integration-tokens.md) (Scope-Profile,
> Projekt-Pin) · [`permission-system.md`](permission-system.md) (R4, Grants) ·
> [`mcp-server.md`](mcp-server.md) (Protokoll-Schale, globale Tür)

---

## 1. Zweck und Trust-Modell

Ein Projekt-Admin will einem externen Agenten (z. B. einem Coding-Agenten wie
Claude Code) gezielt Zugriff auf **bestimmte Fähigkeiten** seines Projekts
geben — Dokumente lesen und schreiben, Workflow-Läufe untersuchen und debuggen —
ohne ihm die volle Tool-Fläche oder gar Tenant-Weite zu öffnen.

| | Global `POST /mcp` | Project `POST /mcp/{project}` |
|---|---|---|
| Trust-Modell | Grants des Service-Accounts | Config im Projekt (Admin) **und** Grants — Schnitt, nie Vereinigung |
| Tool-Inventar | volles `ServerToolService`-Cascade | feste Allow-Listen je Capability (`doc`, `workflow`, `file`, `exec`, §4) |
| Zielgruppe | interner/eigener Agent, volle Fläche | externer Agent, gezielte Zugriffe |
| Pfad-Scoping | keins (Katalog-Projekt nur wählbar) | Präfix-Filter, `_vance/` nie schreibbar |
| Config | `application.yaml`-Allowlist (v2, ungebaut) | `_vance/config/mcp-access.yaml` |

**Die Config ist eine Deckelung, nie ein Grant:** Jeder Call läuft
zusätzlich durch die normale Enforcement-Kette. Eine falsche (zu weite)
Config kann nur *weniger* verhindern, nie mehr erlauben. `mode: rw` +
READER-Account = Schreibversuch failt am Document-Schreibpfad.

## 2. Endpoint & Transport

```
POST /brain/{tenant}/mcp/{project}   — JSON-RPC 2.0 / Streamable HTTP
GET  /brain/{tenant}/mcp/{project}   — 405 (kein SSE-Push, spec-konform)
```

- `{project}` ist der **Business-Name** (kein Mongo-Id) — konsistent mit der
  `projectId`-Semantik überall. Unbekanntes Projekt failt am Endpoint-Gate.
- Transport wie global: ein JSON-RPC-Frame pro POST, synchrone JSON-Antwort,
  stateless, keine `Mcp-Session-Id`. Die Protokoll-Logik teilt sich die Schale
  mit der globalen Tür (`McpProtocol`); Methoden: `initialize`, `ping`,
  `tools/list`, `tools/call` (§3 [mcp-server.md](mcp-server.md)).
- **Endpoint-Gate:** `READ` auf `Resource.Project(tenant, project)` — prüft
  bei Integration-Tokens zugleich den Projekt-Pin.

## 3. Config: `_vance/config/mcp-access.yaml`

Gelesen über die **Document-Cascade** (project → `_tenant`): ein Operator
kann alle Projekte eines Tenants aus dem System-Projekt vorregulieren, ein
einzelnes Projekt überschreibt lokal. Liegt unter `_vance/` → Schreibzugriff
braucht ADMIN (Regel R4) — ein ordinary WRITER kann die Regeln, die ihn
einschränken, nicht selbst anfassen.

```yaml
default: deny                        # Pflicht-Wert; dokumentiert die Intent
access:
  - name: claude-code
    token: "<integration-token-id>"  # optional; nur dieser Integration-Token
    mode: rw                         # ro | rw
    capabilities: [doc]              # Pflicht für jedes Recht — siehe unten
    paths: ["spec/", "readme/"]      # Präfixe für `doc` (ohne führenden '/'); leer = ganzes Projekt
  - name: claude-code-user
    users: [wile]                    # optional; nur diese Accounts (leer = jeder)
    mode: rw
    capabilities: [doc, workflow]    # kein paths: workflow kennt keine Dokumentpfade
```

- **`capabilities` ist Pflicht für jedes Recht.** Es gibt **keine** Voreinstellung und keine
  Legacy-Lesart: ein Eintrag ohne `capabilities` (fehlend, `[]`) **trifft** seine Aufrufer
  weiterhin — er überspringt sie also nicht zugunsten eines späteren, weiteren Eintrags
  (first-match-wins) —, **gibt aber kein Werkzeug frei**. `tools/list` ist dann leer, ein Call
  liefert `isError:true` mit dem Hinweis auf die fehlende Liste, und beim OAuth-Consent
  entsteht kein Grant (oauth-server.md §6). Konfigurationen aus der Zeit
  vor `capabilities` müssen einmal ergänzt werden.
- **Bekannte Capabilities:** `doc` (Dokumente, §4.1), `workflow` (Workflow-Läufe, §4.2),
  `file` (Dateien in Workspace-Verzeichnissen, §4.3) und `exec` (Befehle dort, §4.4).
  Ein unbekannter Name (Tippfehler) ist ein **Ladefehler** — die Datei gilt als defekt
  (deny); ein Eintrag soll nie so aussehen, als gäbe er etwas frei, was er nicht freigibt.
  Ebenso ein Wert, der keine Liste nicht leerer Strings ist.
- **`mode` gilt für jede Capability:** `ro` sieht deren lesende Tools, `rw` zusätzlich die
  schreibenden/steuernden.
- **`dirs` gilt nur für `file` und `exec`** und ist für sie **Pflicht**: die Namen der
  Workspace-RootDirs des Projekts, die der Eintrag benutzen darf (ein Segment: Buchstaben,
  Ziffern, `.`, `_`, `-`). Es gibt kein „alle Verzeichnisse". `file`/`exec` ohne `dirs` ist ein
  Ladefehler, `dirs` ohne `file`/`exec` auch — eine Liste, die nichts liest, sähe nach einer
  Eingrenzung aus, die sie nicht ist.
- **`exec` ist die engste Freigabe:** nur mit `mode: rw` (ein Befehl hat keine lesende Form) und
  nur für einen **benannten** Aufrufer — der Eintrag braucht `token:` oder eine nicht leere
  `users:`-Liste. Ein Eintrag, der `exec` für „jeden" freigäbe (auch `oauth: true` allein ist
  „jeder OAuth-Nutzer"), ist ein Ladefehler.
- **`paths` gilt nur für `doc`.** `workflow` zusammen mit `paths` im selben Eintrag ist ein
  Ladefehler: ein Workflow-Lauf hat keinen Dokumentpfad, ein Präfix würde einen Eintrag enger
  aussehen lassen, als er ist (die Läufe des ganzen Projekts samt Variablen wären sichtbar).
  Wer beides braucht, schreibt zwei Einträge — den pfadgebundenen `doc`-Eintrag und einen
  projektweiten `workflow`-Eintrag, jeweils mit eigenem Filter.

- **First-match-wins** in Dokumentreihenfolge; kein Treffer = deny.
- **Wer** eine Entry trifft, sagen drei Filter, die **alle** passen müssen:
  `token`, `oauth`, `users`. Eine Entry ohne Filter gilt für jeden
  authentifizierten Caller — Menschen, Integration-Tokens und OAuth-Grants.
  Admins setzen spezifische Entries an den Anfang.
- `token` referenziert die Integration-Token-**Id** (`jti`-Registry-Zeile,
  nie den geheimen Wert). `users` wirkt auch auf Integration-Tokens.
- Ein **geschriebener, aber ungültiger** Filter ist ebenfalls ein Ladefehler:
  eine nicht leere `users`-Liste ohne gültigen Eintrag (`[~]`, `[42]`,
  `[""]`), ein leerer `users`-String, ein `token`, der kein nicht-leerer
  String ist. Sonst öffnete sich die Entry still für jeden. Nur ein
  fehlender Schlüssel oder ausdrücklich `users: []` heißt „jeder“.
- **Fail-closed überall:** fehlende Datei, defekte Datei, ein Caller, den keine Entry trifft → deny. Der MCP-Client sieht eine normale Protokoll-Antwort (leerer
  Katalog bzw. `isError:true`-Text), nie ein 5xx.
- **Cache & Widerruf:** Memoisierung pro `(tenant, project)`, invalidiert
  per `RoutedDocumentChangedEvent`; eine `_tenant`-Änderung räumt den ganzen
  Tenant ab. Da der Router Projekt-Änderungen nur an Schreiber und
  Lease-Holder schickt, die Fläche aber stateless auf jedem Pod liegt,
  begrenzt eine **TTL von 30 s** zusätzlich die Widerrufs-Latenz.

## 4. Tool-Oberfläche: Capabilities

**Feste Allow-Listen je Capability**, nicht über die Config erweiterbar — die Fläche
ist eine kleine Zahl benannter Familien, kein Tool-Katalog-Schlupfloch. Welche ein
Eintrag sieht, sagt sein `capabilities:` (§3); die Listen stehen **explizit** im Code
(`McpProjectToolCatalog`), nicht als Label-Abfrage: die Tools tragen zwar Familien-Labels
(`document`, `workflow`), aber ein Label ist für Recipes eine Bequemlichkeit — an einer
Tür zu externen Agenten würde ein neues, gelabeltes Tool sonst von selbst nach außen
wandern, ohne dass jemand das entschieden hat. Ein Test (`McpProjectSurfaceLabelsTest`,
Dev-Bundle) hält beides im Gleichschritt: jedes gelistete Tool existiert und trägt das
Label seiner Familie; für `workflow`, das **ganz** angeboten wird, muss außerdem jedes
Tool mit dem Familien-Label entweder auf der Tür stehen oder mit Grund ausgenommen sein —
ein neues `workflow_*`-Tool erzwingt so eine Entscheidung. Für `document` gilt die
Rückrichtung bewusst nicht (`doc_purge`, `doc_lock_*` u. a. bleiben absichtlich draußen; `doc_restore` ist die eine Ausnahme im Papierkorb-Bereich, §4.1).

### 4.1 `doc` — Dokumente

| Modus | Tools |
|---|---|
| `ro` | `doc_read`, `doc_read_lines`, `doc_outline`, `doc_info`, `doc_list_in_folder`, `doc_list_folders`, `doc_grep_path` |
| `rw` | ro + `doc_write`, `doc_append`, `doc_insert_after_heading`, `doc_edit`, `doc_replace_lines`, `doc_move`, `doc_copy`, `doc_delete`, `doc_restore` |

**Token-sparsam lesen und schreiben.** Die Tools sind so zugeschnitten, dass ein
Agent nie ein ganzes Dokument holen oder neu schreiben muss, um eine Stelle zu
treffen — dieselben Tools gelten für Agenten im Brain (Zuschnitt:
`planning/archive/mcp-doc-tools-token-diet.md`):

- `doc_read` liefert höchstens `maxChars` Zeichen (Standard 12 000, Obergrenze
  50 000), geschnitten an einer Zeilengrenze; bei `truncated: true` nennt
  `nextStartLine` die Zeile, ab der `doc_read_lines` weiterliest. Jedes Ergebnis
  trägt `totalLines`, damit die Größe vor dem Weiterlesen bekannt ist.
- `doc_outline` liefert die Überschriften mit Ebene und Zeilennummer (Fences und
  Front-Matter ausgenommen) — erst Gliederung, dann `doc_read_lines` auf den
  Abschnitt.
- `doc_info` liefert Metadaten (Größe, Kind, Tags, Zusammenfassung) ohne Body.
- `doc_list_in_folder` liefert pro Dokument eine kompakte Zeile (Pfad, Titel,
  MIME-Type, Kind, Größe in Bytes, Tags), höchstens `limit` Zeilen (Standard 200,
  Obergrenze 1 000) mit `total`/`truncated`; die Zusammenfassung nur mit
  `includeSummary`. Keine `id` — die Tür adressiert ausschließlich per Pfad.
- `doc_grep_path` liefert standardmäßig höchstens 30 Treffer (`limit`, bis 1 000).
- `doc_write` ist für neue Dokumente; Änderungen an bestehenden gehen über
  `doc_edit`, `doc_replace_lines`, `doc_append` (hängt an, ohne zu lesen) und
  `doc_insert_after_heading` (fügt unter einer Überschrift ein, gefunden über
  den Titel statt über eine Zeilennummer; ein nicht eindeutiger Titel wird mit
  den Zeilen der Treffer abgelehnt, `level` unterscheidet; `position=end` —
  Standard — hängt an das Ende des Abschnitts, `start` direkt unter die
  Überschrift).

`doc_move`, `doc_copy`, `doc_delete` und `doc_restore` sind dabei, weil keins
davon etwas unwiderruflich zerstört: `doc_delete` ist ein Soft-Delete in den Papierkorb
`_vance/trash/`. Bei Move und Copy sind **beide** Pfade (`path` und
`newPath`) Pfad-Parameter — keins der Enden darf die Präfixe verlassen.

**Der Papierkorb bleibt gesperrt — bis auf eine Rückholung:** er liegt unter
`_vance/`, und dort darf kein Schreib-Tool hin (Regel 4) — kein zweites
Löschen, kein Herausverschieben, kein Hineinkopieren. Die Reserved-Prüfung
gilt bei Schreib-Tools für jeden Pfad-Parameter, also auch für die Quelle
eines `doc_copy` aus `_vance/`.

**`doc_restore`** ist der eine Weg zurück: er macht rückgängig, was die Tür
selbst getan hat (`path` = der `trashPath`, den `doc_delete` zurückgibt). Weil
die Quelle im Papierkorb außerhalb jedes Präfixes liegt, prüft die Tür nicht
sie, sondern **beide Enden der Reise**: das Dokument muss laut Papierkorb-Eintrag
(`_trash-original-path`, nicht vom Aufrufer behauptet) innerhalb der Präfixe
des Zugangs gelebt haben — sonst könnte `newPath` fremde Inhalte in Reichweite
holen —, und das Ziel (Original oder `newPath`) muss innerhalb der Präfixe und
außerhalb von `_vance/` liegen. Ohne Original-Eintrag und ohne `newPath` wird
abgelehnt; ein belegtes Ziel lehnt das Tool selbst ab. Eine Whole-Project-Zeile
prüft nur den Reserved-Bereich.

Bewusst **nicht** dabei: `doc_purge` (unwiderruflich — der einzige Schutz vor
einem versehentlichen Löschen) und `doc_list_trash` — den Papierkorb leeren
oder durchsehen bleibt den eigenen Flächen des Besitzers vorbehalten; ebenso
`doc_create`.

### 4.2 `workflow` — Workflow-Läufe untersuchen und debuggen

Die Tool-Familie `workflow_*` aus [workflows.md](workflows.md) §8.12, so wie ein Mensch
einen Lauf in der Run-Sicht ansieht und steuert.

| Modus | Tools |
|---|---|
| `ro` | `workflow_list`, `workflow_get`, `workflow_runs`, `workflow_run_get` |
| `rw` | ro + `workflow_start`, `workflow_control`, `workflow_breakpoints`, `workflow_simulate`, `workflow_restart` |

- **Projektweit, ohne Pfad-Präfix** (§3: `workflow` + `paths` ist ein Ladefehler). Ein Lauf
  ist an das Projekt der Route gebunden; ein Lauf eines anderen Projekts ist „unbekannt".
- **Rechte prüft das Tool selbst.** Wie bei den Dokument-Tools läuft der Aufruf an der
  Dispatcher-Schranke vorbei; die `workflow_*`-Tools erzwingen deshalb `Project READ`
  (lesen) bzw. `Project WRITE` (steuern, starten) mit dem Account des Aufrufers selbst. Ein
  READER-Account kommt mit `mode: rw` nicht über das Lesen hinaus.
- **`workflow_start` nur über `name`.** Ein `path`-Argument wird abgelehnt: auf dieser Tür
  startet man einen Plan aus `_vance/workflows/` (Schreiben dort braucht ADMIN), nicht ein
  beliebiges Projektdokument — das bleibt eine Entscheidung eines Menschen in der Run-Sicht.
  Die Sperre des Start-Tools für selbstgeschriebene Pläne (`requireAuthoredPlan`) greift
  zusätzlich: ein externer Agent mit `doc`-rw kann sich keinen ausführbaren Plan schreiben und
  starten.
- **Debuggen führt echt aus.** Schrittmodus, Haltepunkte und Neustart sind kein Trockenlauf
  (workflows.md §8.10/§8.11): Tools, Skripte, Shell-Befehle und Agenten der Pläne laufen mit.
  `workflow_simulate` überspringt einen riskanten Schritt. Wer einem externen Agenten
  `workflow` mit `rw` gibt, erlaubt ihm damit, Pläne auszuführen, die der Admin dieses
  Projekts freigegeben hat — nicht mehr, aber auch nicht nur Lesen.
- **Nur wo Magrathea läuft.** Die Familie existiert nur mit `vance.services.magrathea`. Auf einem
  Brain ohne sie wird die Capability schlicht nicht angeboten (kein Boot-Fehler); fehlt nur
  *ein* Tool der Familie, bricht der Boot ab — eine Umbenennung darf den Vertrag nach außen
  nicht still verkleinern.

### 4.3 `file` — Dateien in Workspace-Verzeichnissen

Die Brain-seitigen Arbeitsbäume des Projekts (benannte **RootDirs**, `runner_file_*`) — keine Dokumente.

| Modus | Tools |
|---|---|
| `ro` | `runner_file_read`, `runner_file_list`, `runner_file_find`, `runner_file_grep`, `runner_file_head_tail`, `runner_file_count` |
| `rw` | ro + `runner_file_write`, `runner_file_edit` |

- **Die `work_*`-Backends, nicht die `file_*`-Wrapper.** Die Wrapper lösen ein WorkTarget pro
  Prozess auf ([work-target.md](work-target.md)); diese Tür hat keinen Prozess. Die Backends
  nehmen ein explizites `dirName` — und nur das macht eine Verzeichnis-Eingrenzung möglich.
- **`dirName` ist Pflicht und muss in `dirs` des Eintrags stehen.** Der Normalweg fällt ohne
  Angabe auf ein Temp-RootDir des Prozesses zurück; hier gibt es keinen Standard. Ein anderes
  Verzeichnis oder keins ist `isError:true`. Das Konfinement *innerhalb* des Verzeichnisses
  (`../`, Symlinks) leistet der Workspace-Dienst, wie auf jeder Fläche
  (`WorkspaceConfinementE2ETest`).
- **Bewusst nicht dabei:** `runner_file_delete` — ein hartes Löschen; das Löschen der
  Dokument-Tür geht in einen Papierkorb, dieses hat keinen.
- **Recht:** `Project EXECUTE`, wie der Tool-Dispatcher es auf dem Normalweg von jedem Aufruf
  verlangt. Die Workspace-Tools haben kein feineres Recht, das sie selbst prüften — die Tür holt es
  deshalb nach. Ein READER-Account kommt nicht an Workspace-Dateien, auch nicht mit `mode: ro`.

### 4.4 `exec` — Befehle in diesen Verzeichnissen

Beliebiger Shell-Code im Sandbox des Projekts: die höchste Vertrauensstufe dieser Tür.

| Modus | Tools |
|---|---|
| `rw` | `runner_exec_run`, `exec_status`, `runner_exec_tail`, `exec_stat`, `exec_status`, `runner_exec_kill` |

- **Verzeichnis wie bei `file`:** `runner_exec_run` verlangt `dirName` aus `dirs`; der Befehl läuft
  dort als Arbeitsverzeichnis.
- **Jobs sind an ihr Verzeichnis gebunden.** Die Folge-Tools (`status`, `tail`, `stat`, `check`,
  `kill`) nehmen eine Job-`id`; sie wird gegen das Ausführungs-Register geprüft: der Job muss zu
  diesem Projekt gehören **und** in einem Verzeichnis des Eintrags laufen. Ein unbekannter, ein
  fremder und ein Job ohne erfasstes Verzeichnis antworten gleich („Unknown exec job") — die
  Job-IDs anderer werden nicht bestätigt.
- **Recht:** `Project EXECUTE` wie bei `file`.
- **Was auf dieser Tür fehlt, und warum es trotzdem vertretbar ist.** Der Shooty-Guard der
  exec-run-Familie (Command-Safety aus dem Recipe) greift nur mit Prozess-Kontext; diese Tür hat
  keinen, der Guard ist hier also **nicht** im Spiel. Die Schranken sind stattdessen: das
  versiegelte Kind-Env und die Isolation des Runners (soweit der Betreiber sie konfiguriert hat — wie auf jeder Exec-Fläche), ein **benannter
  Aufrufer** (§3), `rw`, eine **feste Verzeichnisliste** und `Project EXECUTE`. Wer `exec` freigibt,
  gibt dem Aufrufer damit die Rechte eines Workers in diesen Verzeichnissen — nicht mehr, aber auch
  nicht weniger. Gleiches gilt für ein `file` mit `rw` im selben Verzeichnis: was geschrieben wird,
  kann der `exec`-Eintrag ausführen.
- **Bewusst nicht dabei:** `script_run_doc` — Code ausführen gehört zu `exec` und seinen
  Regeln, nicht in eine Fläche, die sich `file` nennt.

### 4.5 Harte Regeln der Fläche

Harte Regeln der Fläche (`McpProjectService.violationOf`):

0. **Capability-Gate:** ein Call auf ein Tool einer Capability, die der Eintrag nicht
   freigibt, ist `isError:true` — auch wenn das Tool existiert. Vor allen anderen Regeln.
0a. **Verzeichnis-Gate (`file`/`exec`):** `dirName` Pflicht und in `dirs`; Job-IDs nur für Jobs
   dieser Verzeichnisse (§4.3/§4.4). Und `Project EXECUTE` vor jedem Aufruf der beiden Familien.
1. **Path-only-Adressierung (nur `doc`):** `id`/`documentId` werden abgelehnt —
   `doc_read` by id prüft nur den Tenant, Pfad-Konfinement würde unterlaufen.
2. **Projekt-Pin:** ein `projectId`-Argument, das vom Routen-Projekt
   abweicht, wird abgelehnt.
3. **Pfad-Präfixe:** eine pfad-gefilterte Entry verlangt pro Call einen
   expliziten Pfad-`pathPrefix`-Scope **innerhalb** ihrer Präfixe; geprüft
   wird jeder übergebene Pfad-Parameter (Aliase inklusive). Ganzes-Projekt-
   Wildcard `*` ist für pfad-gefilterte Entries abgelehnt (fail-closed gegen
   Default-Scopes der Listing-Tools).
4. **`_vance/` ist nie schreibbar** (und damit auch der Papierkorb) — hart im Code, nicht konfigurierbar,
   sonst könnte eine `rw`-Entry mit leerem Präfix die eigene Zugangs-Config
   umschreiben. Führende Slashes werden wie in `DocumentService` entfernt
   (`//_vance/…` landet sonst ungeprüft). Doppelt gesichert: der
   Document-Schreibpfad verlangt für `_vance/` ohnehin ADMIN (R4).
5. **If-Match ist die Norm** (`doc_write.expectedContentHash`) — Live-Collab
   mit der Web-UI läuft über denselben Merge-/Lock-Weg wie beim internen
   Agenten; `lockedFor: [AI]` blockt den externen Agenten automatisch
   (`document_locked` als Tool-Fehler).

## 5. Autorisierung — drei Schichten, eine Richtung

1. **Filter-Kette + Endpoint-Gate:** JWT/Integration-Token →
   `SecurityContext` → `READ` auf dem Zielprojekt.
2. **Config-Filter:** Entry-Match, `ro`/`rw`, Pfad-Präfixe — nur Engung.
3. **Tool-seitiges Enforcement:** die Schreib-Tools erzwingen per-document
   `WRITE` selbst (`KindToolSupport.enforceDocWrite`, R3/R4). Bewusst
   **nicht** durch den `ToolDispatcher` (dessen EXECUTE-Gate würde schon
   Lesezugriff für READER verweigern); der Shooty-TOOL-Point deckt nur die
   exec-run-Familie und nur Calls mit Process-Kontext — beides trifft auf
   diese process-lose Dokument-Fläche nicht zu.
   Für `file` und `exec` gibt es kein feineres Tool-Recht: dort verlangt die Tür selbst
   `Project EXECUTE` (§4.3), weil sie die Dispatcher-Schranke umgeht, die es sonst verlangte.

## 6. Auth & Token: Scope-Profil `mcp-project`

Ein Ausweis statisch konfiguriert: ein Integration-Token.

Kein neues Token-System — Wiederverwendung der
[Integration-Tokens](integration-tokens.md) mit dem Profil `mcp-project`
(langlebig, widerrufbar, projekt-gepinnt):

```
surfaces: POST /mcp/*, GET /mcp/*    (Projekt-Route, relativ zum Tenant-Root)
```

**Route-Trennung ist die Surface-Deklaration, nicht der Projekt-Pin:** der
 globale `POST /mcp` matcht kein Profil-Pattern und ist in keinem Profil
 deklariert — für einen `mcp-project`-Token im Filter unerreichbar
 (fail-closed per `IntegrationTokenAuthService`). Wer *nur* auf die projektscharfe Fläche darf, bekommt
 zwingend einen Integration-Token mit diesem Profil; wer zusätzlich die
 globale Tür soll, ein bewusst zweites Credential. Zwei Trust-Modelle, zwei
 Ausweise.

## 7. Grenzen

- **Nur `doc`, `workflow`, `file` und `exec`** (§4); weitere destruktive Ops und Sessions/Chat über MCP
  sind Folgephasen (Sessions explizit zurückgestellt — Think-Spawns, Quotas
  und die WS-Thematik zuerst, siehe Planning §8).
- **Kein Tool-Result-Cap** wie beim globalen Pfad; `doc_read` kürzt standardmäßig bei
  12.000 Zeichen (`maxChars` bis 50.000), `workflow_run_get` kürzt Schritt-Ausgaben auf 1 500 Zeichen
  (`outputCut`), Variablen und Ergebnis eines Laufs aber nicht — ein Lauf mit
  sehr großen Variablen liefert entsprechend große Antworten.
- **Widerrufs-Latenz:** Revocation trägt über Cache-Event **oder** TTL —
  im Worst Case 30 s.
