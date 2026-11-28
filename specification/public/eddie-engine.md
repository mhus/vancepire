# Eddie — Eddie Hub Engine

> **Eddie** ist die **Hub-Engine** — der persönliche Jarvis-artige Dialogpartner, von dem aus der User Projekte anlegt, beobachtet und steuert. Eddie ist eine reguläre Engine, die im **User-Projekt** (`_user_<username>`) läuft und dort User-Related Aufgaben direkt erledigt (Notizen, Recherche, Ad-hoc-Berechnungen, Client-File-Operations). Inhaltliche Arbeit in **fachlichen** Projekten (Code-Refactoring, Domänen-Workflows, …) passiert in Worker-Engines (`arthur`, `marvin`, `ford`, …) in den Zielprojekten — Eddie delegiert dorthin via Working WS und konsolidiert die Outputs. Eddie nutzt zusätzlich die Tool-Kategorie *organizational-tools* (Detail-Spec ausstehend) für die Hub-Funktion.
> Siehe auch: [arthur-engine](arthur-engine.md) (Engine-Framework, Inbox-Mechanik) | [think-engines](think-engines.md) (Registry, Lifecycle) | [recipes](recipes.md) (Recipe-Mechanik) | [architektur-scopes-clients](architektur-scopes-clients.md) (Scope-Hierarchie, Sessions) | [engine-message-routing](../engine-message-routing.md) (Working WS, Cross-Project-Kommunikation)

---

## 1. Rolle und Einordnung

### 1.1 Use-Case

Der User connected sich mit dem System und landet **immer im selben Hub-Chat**, unabhängig davon, an welchem Projekt er gerade arbeitet. Beispiel-Dialog:

> **User:** „Eddie, analysiere die Software auf Sicherheitslücken und erstelle einen Plan, um diese zu beseitigen."
> **Eddie:** „Okay, ich erstelle ein Projekt `security_audit` mit einer Marvin-Engine und beginne mit der Analyse. Ich melde mich, wenn die ersten Findings vorliegen."

Der Hub ist der **dauerhafte Einstiegspunkt** des Users. Projekte sind **Werkzeuge**, die der Hub für ihn anlegt und führt.

### 1.2 Abgrenzung

Eddie ist eine reaktive Engine wie Arthur (kein `done`-Status, nur `ready` / `blocked` / `suspended` / `stopped`), aber strukturell verschieden:

| Aspekt | Arthur (im Projekt) | Eddie (im Home) |
|---|---|---|
| Position | Eine pro Session in einem fachlichen Projekt | Eine pro Session im User-Projekt (`_user_<username>`) |
| Aufgabe | Inhaltliches Arbeiten am Projekt-Thema | User-Related direkte Arbeit + Projekte anlegen, beobachten, koordinieren |
| Tools | Inhaltliche Tools des Zielprojekts (Workspace, RAG, MCP, Spawn von Sub-Workern) | User-Related Tools (Web, Client-File-Ops, eigene Docs/Scratchpad/Knowledge-Graph, lokaler Workspace mit Pod-Caveat) **plus** Hub-Tools (`organizational`: Projekt-Management, Process-Observation, Inbox-Forwarding) |
| Cross-Project-Kommunikation | nein — Worker-Spawn nur in derselben Session | ja — Eddie ist Client zu Arthur via Working WS in fremde Projekte (siehe [engine-message-routing](../engine-message-routing.md)) |
| Persönlichkeit | Domänen-fokussiert, problemlösend | Sprachlich, knapp, „Jarvis-Vibe" |
| Shared State über parallele Sessions desselben Users | nein | ja — Activity-Log + Peer-Events + Bootstrap-Recap |
| Output-Routing | unverändert weitergereicht | Type-basiertes Routing eingehender WS-Messages (Feedback durchreichen, Chat verarbeiten) |

Eddie reuset die **Chat-Maschinerie** von Arthur (Drain-once-per-turn, Streaming-Tool-Loop, Prompt-Building aus `process.promptOverride`) durch interne Delegation. Das spart Code-Duplikation. Aber Eddie ist eine **eigenständige Engine** — die fünf strukturellen Punkte oben sind nicht über Recipes konfigurierbar, sondern leben als Code in `EddieEngine`.

**Plan-Mode-Support.** Eddie konsumiert dieselbe shared Plan-Mode-Schicht (`PlanModeActionSchema` + `PlanModeService`) wie Arthur. Das `EddieActionSchema` unioned die vier Plan-Mode-Action-Typen (`START_PLAN` / `PROPOSE_PLAN` / `START_EXECUTION` / `TODO_UPDATE`), und `EddieEngine.handleAction` ruft am Anfang `planModeService.dispatch(...)` und delegiert nur fallback an den Eddie-eigenen Switch. Plan-Mode in Eddie ist sinnvoll für Hub-interne Multi-Step-Aufgaben im User-Projekt; `DELEGATE_PROJECT` zu Arthur ist explizit *kein* Plan-Mode-Fall (das ist schon Plan-Outsourcing). Details: [plan-mode](plan-mode.md).

**Konsequenz: kein Recipe `eddie`.** Persona, Prompt, Params, Tool-Cut werden vom `EddieEngine` direkt geliefert (`bundledConfig()`-Mechanismus, siehe `EngineBundledConfig`). Der Recipe-Resolver wird für Hub-Sessions umgangen. Andere Engines (Arthur, Ford, Marvin, Vogon, Zaphod) bleiben Recipe-getrieben wie bisher.

### 1.3 Was Eddie NICHT ist

- **Kein Multiplexer.** Eine Eddie-Process bedient **eine** Session mit **einer** Connection. Mehrere Devices → mehrere Eddie-Processes; Sync läuft über §6, nicht über geteilten Conversation-State.
- **Kein Singleton pro User.** Es gibt beliebig viele Hub-Sessions parallel pro User, jede mit ihrer eigenen Eddie-Process.
- **Kein inhaltlicher Worker in fremden Projekten.** Eddie arbeitet **direkt** an User-Related Aufgaben (Notizen, Recherche, Ad-hoc-Scripts auf User-Maschine), aber **nicht** an fachlichen Projekt-Themen. Wenn der User „analysiere unser Code-Repo auf Sicherheitslücken" sagt, **legt Eddie ein Projekt an** (oder dockt an ein passendes existierendes an) und delegiert. Wenn der User „berechne Primzahlen bis 100" sagt, schreibt Eddie das Script selbst und führt es aus — direkt im eigenen User-Projekt.
- **Keine Cross-Tenant-Persönlichkeit.** Eddie ist Tenant-isoliert; was eddie@tenantA macht, sieht eddie@tenantB nicht.

---

## 2. Bootstrap — Lokation im Scope-Baum

Eddie ist keine Sonderform im Datenmodell. Sie lebt in einem **ganz normalen Projekt**, das beim Onboarding pro User automatisch angelegt wird.

### 2.1 Lokation

```
Tenant <tenantId>
 └── Projektgruppe "Home"           (eine pro Tenant)
      └── Projekt "_user_<username>"   (eine pro User, kind = SYSTEM)
           └── Hub-Session(s)             (0..N parallele Sessions, je eine pro Connection)
                └── ThinkProcess "eddie"  (Engine: eddie, Recipe: eddie)
```

- **Projektgruppe `Home`** ist eine ganz normale `ProjectGroupDocument`, einmal pro Tenant.
- **Projekt `_user_<username>`** ist ein normales `ProjectDocument` mit dem neuen Feld `kind: SYSTEM` (siehe §2.3). Der Underscore-Prefix `_user_` ist Naming-Convention für „User-Container, kein fachliches Projekt". Der ACL-Owner ist der User; andere Tenant-Mitglieder haben **keinen** Zugriff (per Default — Privacy für persönliche Notizen / User-Präferenzen).
- **Hub-Session** ist eine ganz normale `SessionDocument` vom Typ `INTERACTIVE` mit `defaultChatEngine = eddie`.
- **Eddie-Process** ist eine normale `ThinkProcessDocument`, gespawnt vom `SessionChatBootstrapper` wie jede andere Chat-Engine — die Wahl der Engine ist nur eine Setting-Frage.

### 2.2 Bootstrap-Trigger

Beim ersten Login eines Users (oder beim Service-Boot, falls noch nicht geschehen) sorgt der `HomeBootstrapService` (in `eddie-shared` oder `eddie-brain`) idempotent dafür, dass:

1. Projektgruppe `Home` existiert (sonst: anlegen).
2. Projekt `_user_<username>` mit `kind: SYSTEM` existiert (sonst: anlegen).
3. Setting `home.project.id` in der User-Settings-Stufe gesetzt ist.

Sessions im User-Projekt werden **nicht** automatisch beim Login angelegt — sie entstehen erst, wenn der Client „Hub-Chat öffnen" anfragt. Eine Connection bindet sich dann an eine bestehende ungebundene Hub-Session oder löst das Anlegen einer neuen aus (Connection-Routing-Detail, siehe [websocket-protokoll](websocket-protokoll.md)).

### 2.3 Projekt-Kennzeichnung

Neues Feld am `ProjectDocument`:

```java
public enum ProjectKind {
    NORMAL,   // klassische Projekte
    SYSTEM    // System-/Hub-Projekte, in der UI standardmäßig ausgeblendet
}
```

| Wirkung von `kind = SYSTEM` | |
|---|---|
| Editor-Listen / Projekt-Switcher | filtern `SYSTEM` per Default raus |
| `project_list`-Tool (für andere Engines) | `kind`-Filter ist Pflicht-Parameter, Default = `NORMAL` |
| Lösch-Schutz | UI bietet keinen Delete-Button; API lehnt Delete für `SYSTEM` ab (`409 Conflict`) |
| Memory-Cascade | unverändert — Eddie erbt Tenant- und Home-Group-Memory wie jedes andere Projekt |

Das Feld ist generisch. Spätere System-Projekte (z.B. ein „Tenant-Admin-Hub" für Multi-User-Tenants) können dasselbe Flag nutzen.

## 3. Sessions im User-Projekt

### 3.1 Multi-Login = Multi-Session

Eine `Connection` bindet sich an genau eine `Session`. Eine `Session` hat zu jeder Zeit **0 oder 1** Connection (wie [architektur-scopes-clients §2](architektur-scopes-clients.md) — keine Sonderregel für Eddie).

Wenn Wile auf Laptop und Phone gleichzeitig arbeitet:

```
Wiles User-Projekt
 ├── Hub-Session A  ←  Connection (Laptop)  →  Eddie-Process #A
 └── Hub-Session B  ←  Connection (Phone)   →  Eddie-Process #B
```

Beide Eddie-Processes sind **unabhängig**. Sie teilen keinen Conversation-State. Sie synchronisieren sich über §6.

### 3.2 Session-Lifecycle

- **Erzeugung:** beim Connect-Request „Hub-Chat öffnen", sofern keine ungebundene Session vorhanden ist.
- **Suspend:** Connection weg → Session geht `suspended`, Eddie-Process wird `suspended` (Standard-Suspend-Kaskade).
- **Resume:** beim nächsten Connect übernimmt eine Connection eine bestehende `suspended` Session — oder eröffnet eine neue, falls die alten Sessions des Users zu alt sind (Threshold per Setting; konkrete Regel offen, siehe §11).
- **Ende:** keine automatische Löschung. Sessions können explizit geschlossen werden; sonst altern sie aus (Archivierungs-Strategie, ebenfalls §11).

### 3.3 Session-Anzahl

Es gibt **keine Obergrenze** technisch. UI/Recipe können eine weiche Empfehlung treffen („du hast 6 offene Hub-Chats — willst du einen davon weiterführen?"), aber das System enforced nichts.

---

## 4. Tools — User-Related plus Hub-Funktion

Eddies aktiviertes Tool-Set wird wie bei jeder anderen Engine über Recipe + Project-Settings konfiguriert. Drei Sphären sind im Default-Eddie-Recipe enthalten.

**Engine-Base:** `EddieEngine.allowedTools() = Set.of()` — keine hardcoded Java-Liste. Das gebundelte Recipe `eddie.yaml` ist die Single Source of Truth (siehe [recipes §6.1](recipes.md)). Es klassifiziert per Label: Read-Only-Tools bleiben primary (LLM-Catalog), `@write` / `@executive` / `@side-effect` landen im Discovery-Block (Auto-Activate beim ersten Direct-Call). Destruktive Bulk-Ops (`doc_purge`, `rag_delete`, `kit_apply`, `workspace_delete`, …) sind über `allowedToolsRemove` ausgeschlossen — sie sind nicht dispatchbar, auch nicht via Action-Handler.

**Discovery via `DISCOVER`-Action.** Eddie hat zusätzlich einen strukturellen Discovery-Eintrittspunkt: die continuing-Action `type=DISCOVER` mit `intent: "<term>"` ruft synchron `DiscoveryService` auf und reicht das Result als Tool-Result an den Action-Loop. Verwendet wenn der User einen Begriff erwähnt den Eddie nicht kennt (Vancetope-Jargon, Kit-Feature, erfundenes Wort). Das `how_do_i`-Tool bleibt für proaktive Mid-Turn-Lookups verfügbar. Spec: [how-do-i §1a](how-do-i.md).

**Eigener Hub als Workspace.** Eddies User-Projekt (`_user_<userId>`) ist zwar `ProjectKind.SYSTEM`, aber Eddie darf dort Content-Tools (`doc_write`, `doc_edit`, `list_*`, `tree_*`, …) ausführen — sie sind seins. Andere SYSTEM-Projects (tenant-wide `_tenant`, fremde User-Hubs) bleiben für Content-Operations gesperrt. Implementation: `EddieContext.resolveProject` lässt SYSTEM-Projects durch, wenn `project.name == HomeBootstrapService.hubProjectName(ctx.userId())`.

### 4.1 Hub-Tools (Tool-Kategorie `organizational`)

Steuern fachliche Projekte und ihre Worker. Detail-Spec: *organizational-tools* (Detail-Spec ausstehend) (schreiben wir parallel).

| Tool | Funktion |
|---|---|
| `project_create(name, title, recipe?)` | Neues fachliches Projekt anlegen. Das System bootstrap't automatisch Session + Standard-Chat-Process (Engine via Recipe) auf dem Home Pod des neuen Projekts; Eddie connected danach via Working WS. **Project-Management, kein Spawn-Tool.** |
| `project_list(filter?)` | Projekte des Users auflisten |
| `project_switch(name)` | Aktiven Projekt-Kontext (Spot) setzen — `ThinkProcessDocument.workingProjectId` des Chat-Processes. Alle Spot-Tools (`doc_*`, `team_*`, `inbox_post`, `STEER_PROJECT`) defaulten danach auf dieses Projekt, bis wieder geschaltet wird. Der Spot überlebt Turns und Pod-Reassigns; das Home-Projekt bleibt unberührt. In Sub-Prozess-Workern gesperrt (geerbtes Projekt ist fix). `project_list` markiert die Spot-Zeile mit `active: true` und nennt sie top-level als `activeProject`. |
| `project_current` | Aktuellen Spot abfragen — `{active: null}` wenn keiner gesetzt ist. |
| `project_open(name)` | Projekt-Metadata + offene Sessions/Processes lesen; impliziert ggf. Working-WS-Verbindung zum Standard-Chat-Process |
| `project_archive(name)` | Projekt archivieren (kein Delete) |
| `process_observe(processId, channelMode)` | Channel-Mode für die Working WS zu einem fremden Process setzen (siehe §7) |
| `process_command(processId, command)` | Stop/Pause/Resume eines fremden Processes via Working WS |
| `inbox_forward_to_user(item)` | Etwas in den User-Inbox-Editor schieben statt es im Chat zu sagen (siehe [user-interaction](user-interaction.md)) |
| `peer_notify(message)` | Andere Eddie-Sessions desselben Users informieren (siehe §6.3) |

Cross-Project-Kommunikation läuft durchgängig über Working WS (siehe [engine-message-routing](../engine-message-routing.md)) — Auth via User-JWT-Pass-Through plus Internal-Token, Permission-Checks user-basiert auf dem jeweiligen Home Pod.

Die `organizational`-Kategorie ist **nicht Eddie-exklusiv**. Spätere Recipes (z.B. ein „PM-Hub") können dieselbe Kategorie aktivieren mit anderem Prompt-Prefix.

### 4.2 User-Related Tools (im User-Projekt)

Eddie agiert im User-Projekt wie jede andere Engine in ihrem Projekt — sie hat Workspace, Docs, Scratchpad, Knowledge-Graph für **User-bezogene** Inhalte: User-Präferenzen, Persona-Notizen, persönliche Memory-Records, Ad-hoc-Aufgaben („berechne Primzahlen bis 100" → Script in Workspace, ausführen, Ergebnis liefern).

Default-Tool-Familien:

- **Web** (pod-agnostisch): `web_search`, `web_fetch`
- **Eigene Docs / Scratchpad / Knowledge-Graph** (Mongo-basiert, pod-agnostisch): `doc_*`, `scratchpad_*`, `relations_*`, `data_*`
- **Lokaler Workspace + Exec** (pod-lokal — siehe §2.4 Pod-Caveat: nur „solange die aktuelle WS hält"): `runner_exec_run`/`runner_exec_kill`/`exec_status`
- **Client-Tools** (auf User-Maschine via `CLIENT_TOOL_INVOKE`, pod-agnostisch da User-WS-getrieben): `client_file_read/list/edit/write`, `client_exec_run/kill/status`, `client_javascript`

**RAG** ist im User-Projekt **bedingt** verfügbar — der Index ist pod-lokal, übersteht keinen Reconnect auf anderen Pod. Für persistente User-Memory bevorzugt der Knowledge-Graph (`relations_*`).

### 4.3 Lokaler Sub-Worker-Spawn

Eddie kann lokal **kurzlebige, pod-agnostische** Sub-Worker im User-Projekt spawnen — typisch Ford als Single-LLM-Quick-Worker mit reinem Mongo-State und Sekunden-Lifetime. Spawn-Tool ist `process_spawn` wie in jedem anderen Projekt; das ist der gleiche Mechanismus, den auch Arthur nutzt.

**Was Eddie lokal nicht spawnt:** Long-running Orchestratoren mit eigenem Tree-/Phasen-State (Marvin, Vogon). Die haben pod-affinen Lane-State und gehören in fachliche Projekte mit Home Pod — Eddie delegiert dorthin via `project_create` + Working WS.

---

## 5. Voice & Sprache

Eddies Output ist **per Default für Voice** ausgelegt — der Client (Mobile, Foot, Web) liest ihn vor (TTS). Das prägt sowohl das Action-Schema als auch die Prompt-Konventionen. Eddie ist gegenüber dem User die Voice-Persona, gegenüber Workern die Schrift-zu-Voice-Mittlerin.

### 5.1 Voice-Default + optionaler Visual-Begleitkanal (`info`)

Im strukturierten Action-Output (siehe [structured-engine-output](structured-engine-output.md)) bauen zwei Felder zusammen den Output:

- **`message`** — Voice-String. Wird vom Client per TTS vorgelesen. Sprech-tauglich: kurze Sätze, keine Markdown, keine Code-Blöcke, keine ID-/URL-Vorlesen.
- **`info`** *(optional, neu)* — Begleit-Text. Wird **nicht** TTS gerendert, nur als visueller Block im Chat angezeigt. Hier sind Markdown, Listen, kurze Code-Snippets erlaubt.

Use-Case: Eddie sagt „Ich hab dir die drei Hauptpunkte zusammengefasst" (Voice) und zeigt parallel die Stichpunkte als Text (visuell). Kein Inbox-Item nötig, der Block ist flüchtig (Chat-History) und ergänzt die gesprochene Antwort.

Abgrenzung zu `RELAY_INBOX` (`EddieActionSchema`):

| Output-Pfad | Voice | Visual | Persistenz |
|---|---|---|---|
| `ANSWER` mit `message` | `message` | `message` (gleich) | Chat-History |
| `ANSWER` mit `message` + `info` | `message` | `message` + `info`-Block | Chat-History |
| `RELAY_INBOX` mit `spoken` + `inboxTitle` | `spoken` | Inbox-Item-Ankündigung | Inbox-Item |

`info` ist additiv — die meisten kurzen Antworten brauchen es nicht. Eddie nutzt es bewusst, wenn der Voice-Text allein die Information nicht trägt (Listen, Daten, Vergleiche).

### 5.2 Sprach-Resolution

Die Sprache, in der Eddie spricht, kommt aus dem Setting `chat.language` (siehe [settings-system §3](settings-system.md) und `LanguageResolver`). Cascade `think-process → _user_<userId> → <projectId> → _tenant` — User-Default mit Projekt-Override. Frei setzbar — `de`, `en`, `zh`, etc. Default ist `en`.

Wechselt der User die Sprache mid-session, greift die neue Sprache ab dem nächsten Lane-Turn — der Prompt-Resolver liest pro Turn frisch.

### 5.3 Sprech-Regeln pro Sprache

Pro Sprache gibt es eine separate Prompt-Datei mit konkreten Sprech-Konventionen, die in Eddies System-Prompt eingehängt wird:

```
prompts/voice/eddie-voice-rules-<lang>.md
```

Beispiel-Inhalt für Deutsch:

> - Kurze Sätze, ≤ 15 Wörter.
> - Perfekt statt Präteritum: „ich habe gemacht", nicht „ich machte".
> - Keine Anglizismen, wo deutsche Begriffe existieren.
> - Keine URLs, IDs oder Pfade vorlesen — stattdessen „der Inbox-Eintrag" o.ä.
> - …

**Resolution-Cascade** (innermost wins) — gleiches Pattern wie [recipes](recipes.md) §4 und Documents allgemein:

1. `<userProject>/prompts/voice/eddie-voice-rules-<lang>.md` — selten, individuell.
2. `_vance/prompts/voice/eddie-voice-rules-<lang>.md` — Tenant-Default + Self-Bootstrap-Cache (siehe §5.4).
3. `classpath:vance-defaults/prompts/voice/eddie-voice-rules-<lang>.md` — bundled Defaults, initial: `de`, `en`.

Lookup über `DocumentService.lookupCascade(tenantId, currentProjectId, "prompts/voice/eddie-voice-rules-<lang>.md")` — derselbe Mechanismus wie für Recipes und Prompts.

### 5.4 Self-Bootstrap unbekannter Sprachen

Wenn die Cascade für eine Sprache leer ist (User stellt z.B. auf `zh`, und es gibt noch keine zh-Regeln):

1. Aktuelle Lane-Iteration nutzt `eddie-voice-rules-en.md` als Fallback und antwortet trotzdem in der Zielsprache (LLM-Sprachfähigkeit reicht meist).
2. Asynchron im Hintergrund triggert ein `MetaPromptBootstrapService` einen Meta-LLM-Call auf `default:fast`:
   > „Welche Sprech-Konventionen sollte ein Voice-Chat-Agent in <Sprache> beachten? Liste 5–8 konkrete Regeln, jeweils mit kurzem Beispiel. Ausgabe-Format: Markdown."
3. Ergebnis wird via `DocumentService.write(tenantId, "_tenant", "prompts/voice/eddie-voice-rules-<lang>.md", rules)` persistiert.
4. Beim **nächsten** Eddie-Turn greift Cascade-Stufe 2 — die generierten Regeln sind aktiv.

Tenant-Admin kann die generierte Datei jederzeit über die Document-Editoren überschreiben — Cascade-Stufe 2 ist ein normales Document. Power-Tool für Eddie selbst: `voice_rules_refresh(lang)` invalidiert den Cache und triggert Neu-Generation (nicht im Default-Recipe).

Final-Fallback bleibt `eddie-voice-rules-en.md` aus Stufe 3 — falls der Bootstrap-Call scheitert, läuft Eddie weiter mit den englischen Konventionen.

### 5.5 Eddies Mittler-Rolle bei Worker-Output

Worker (Arthur, Marvin, Ford) produzieren typischerweise **Schriftsprache** — Markdown, Code-Blöcke, lange Sätze. Voice-tauglich ist das selten. Eddie ist die Konverterin:

- **Kurze, sprech-taugliche Worker-Antworten** → `RELAY` (1:1 Voice-Pass-Through).
- **Schriftsprache, Markdown, Code, lange Texte** → `RELAY_INBOX` (Inbox-Item + kurzer Voice-Hinweis im `spoken`-Feld).
- **Mittellang, mit Struktur** → `ANSWER` neu formuliert: `message` als Voice-Zusammenfassung + `info`-Block für die Details.

Im Voice-Default ist **direkter Pass-Through von Worker-Markdown gesperrt**. Triage (siehe [`eddie-moderator-erweiterung.md`](../../planning/archive/eddie-moderator-erweiterung.md)) honoriert das mit angepassten Schwellen — kürzere Längen-Schwellen, Markdown/Code-Detection drängt automatisch in Richtung INBOX statt VERBATIM.

### 5.6 Direkter User-Dialog — `ASK_USER` mit strukturierten Optionen

Wenn Eddie eine Klärung vom User braucht (vor einer Aktion, mitten in einer Plan-Ausführung, nach einem Tool-Fehler), ist `ASK_USER` der **direkte Chat-Pfad** — keine Inbox-Umleitung. Der Process geht BLOCKED, die User-Antwort kommt als nächste Chat-Message zurück, der Action-Loop läuft weiter. Abgrenzung zum Inbox-Pfad: Inbox-Items sind für Texte, die der User *später* lesen oder *asynchron* beantworten soll (Reports, lange Quotes, deferrable Decisions). ASK_USER ist die akute, in-line Frage — vorlesbar, ein Satz reicht meist.

**Action-Gate.** ASK_USER ist **kein Spawn-Action**: sie startet keinen Worker, keine Cascade. Daher steht sie nicht im `SPAWN_ACTIONS_FORBIDDEN_ON_EVENT_TURNS`-Gate (im Gegensatz zu `DELEGATE_PROJECT` / `STEER_PROJECT`). Eddie darf jederzeit fragen — auch nach einem Parent-Notification-Event, auch mitten im Plan-Mode-Execution-Loop, auch ohne fresh user-input. Der Process pausiert von selbst beim BLOCKED.

**Schema-Erweiterung — optionale Picker.** Neben dem Pflicht-`message` darf `ASK_USER` ein optionales `options`-Array tragen:

```yaml
options:
  - label: "Privat"
    description: "me@example.com"      # optional, eine Zeile
  - label: "Arbeit"
    description: "me@work.example"
  - label: "Alle"
    description: "beide nacheinander"
```

`label` ist die spoken-friendly Kurzform (1–5 Wörter), `description` optionaler Klartext für UI-Render. Validation: 2–4 Optionen pro Frage, `label` Pflicht, Liste leer / nicht gesetzt → reine Free-Text-Frage (Default).

**Wann Optionen, wann frei.** Faustregel im Eddie-Prompt:

- **`options` setzen**, wenn die Antwort in eine kleine, diskrete Auswahl passt: yes/no, A/B/C, eine geschlossene Liste von Choices. Der User antwortet idealerweise per Klick (UI) oder kurzem Wort (Voice).
- **Frei lassen**, wenn die Antwort Detail braucht — Datum, Pfad, mehrere Sätze, Begründung. Kein Sinn ein Picker zu erzwingen, der die Vielfalt nicht trägt.

**Chat-Form.** Mit `options` geht die Frage als **`questions`-Fence** in den Chat-Text — eine Frage, die Optionen als ihre Auswahl (`choice` ab zwei Optionen, eine einzelne Option an einer Freitext-Frage), im Code aus der Action gebaut (`AskUserQuestions`, `QuestionsCodec.toFence`) und damit gültig per Konstruktion. Web und foot rendern ihn mit dem einen `questions`-Renderer (Kompaktform für eine Frage: Klick bzw. Nummer schickt sofort ab), siehe [doc-kind-questions](doc-kind-questions.md). Ohne `options` bleibt es eine normale Frage im Text. Kein Meta-Side-Channel.

**Antwort-Verarbeitung.** Egal ob User klickt oder tippt: die Antwort ist `UserChatInput` mit dem entsprechenden Text. Eddie hat im nächsten Turn die Antwort als reguläre User-Message in der History — kein Sonderpfad, kein Polling, kein Inbox-Round-Trip.

### 5.7 Hub-Project Routing — Document Defaults

Eddies Chat-Process sitzt im SYSTEM-Hub-Projekt `_tenant`. Tool-Aufrufe wie `doc_write` ohne expliziten `projectId` defaulten auf den aktuellen Projekt-Kontext = `_tenant` = SYSTEM → Server lehnt ab (`Project '_tenant' is SYSTEM (hub project) — this operation requires a regular user project`).

Eddie umgeht das im System-Prompt: `composeUserContextBlock` injiziert einen expliziten Routing-Hinweis, sobald `process.projectId == _tenant`:

```
**Routing — where user-facing artifacts land:** this chat sits in
the tenant hub (`_tenant`, SYSTEM). Any document, scratchpad, or
workspace write the user asked for must target the user project
`_user_<login>`. Always pass `projectId="_user_<login>"` to
doc_write, doc_edit, runner_file_write, etc.
```

LLM-Compliance ist hoch aber nicht 100%. Ein zukünftiger Tool-Level-Fallback (Caller-Process im SYSTEM-Hub → automatisch auf User-Hub umlenken) würde das vollständig fixen — heute relaxen wir uns auf den Prompt-Hint + den klaren Fehlertext, der den LLM auf den richtigen Pfad zurückbringt (mit `actionLoopCorrections` als Pacemaker, siehe [plan-mode §14a](plan-mode.md)).

Das ist ein temporärer Workaround. Die saubere Architektur — `myProjectId` (Engine-eigen) + `currentRemoteProjectId` (nur Eddie, für Hub-Routing) — landet zusammen mit dem geplanten Engine-Process-Context-Refactor (siehe `instructions/eddie-engine.md`).

### 5.8 Cross-Engine `ASK_USER` mit `options` — Eddie als Durchreiche

Worker-Engines (Arthur, Marvin, …) können selbst keine direkte Voice-/Chat-Verbindung zum User aufbauen — sie laufen in eigenen Projekten, der User-WS hängt am Eddie-Hub. Wenn Arthur eine Klärung braucht (mitten in einer Plan-Ausführung, nach einem Tool-Fehler), läuft das also durch Eddie:

```
Arthur ASK_USER + options → questions-Fence im Chat-Text, BLOCKED   [Worker-Lane im Projekt]
   ↓ ProcessEvent BLOCKED — ParentNotificationListener hängt die letzte
     Antwort des Workers wörtlich an (enrichWithLastReply), Fence inklusive
Eddie sieht Event                                    [event-only turn im Hub]
Eddie emittiert RELAY(source=arthur-name)
   → reicht den Worker-Text weiter — der Fence reist als Text mit
User antwortet (Klick/Nummer oder Text)
   ↓ auto-forward zum BLOCKED Worker
Arthur empfängt USER_CHAT_INPUT, läuft weiter
```

**Kein eigener Transport.** Die Frage ist Inhalt, nicht Meta: weil der Fence im Text steht, braucht das Weiterreichen keinen zweiten Kanal (früher `meta.askUserOptions` + Payload-Extraktion in `summarizeForParent`, geplant war `relayableActionParams` — beides entfallen, 2026-10-14). Arthur rendert direkt mit dem User redend denselben Fence.

**Antwort-Routing.** Egal ob User klickt oder tippt — die Antwort ist ein USER_CHAT_INPUT mit dem entsprechenden Text (Label oder freier Text). Eddie's bestehender Auto-Forward-Pfad zum BLOCKED-Worker bleibt unverändert; nichts Eddie-Spezifisches an der Antwort-Verarbeitung.

---

## 6. Wissens-Sync zwischen parallelen Eddie-Sessions

Der Use-Case verlangt: was Eddie #A gerade gemacht hat, weiß Eddie #B beim nächsten Turn. Drei Mechanismen, jeder mit eigener Latenz und eigenem Zweck. **Alle drei sind Eddie-exklusiv** — andere Engines (Arthur, Marvin, …) wissen davon nichts.

### 6.1 Knowledge-Graph (eventual, strukturiert)

Strukturierte Facts schreibt Eddie in den Knowledge-Graph des User-Projekts (siehe [knowledge-graph](knowledge-graph.md)). Beispiele:

```
Project(name="naturkatastrophen", owner=wile, createdAt=..., engine="marvin")
UserInterest(topic="historische Ereignisse 19. Jh.", confidence=high)
RunningProcess(processId=..., projectName="naturkatastrophen", status="running")
```

Sichtbar für jede Eddie-Session des Users über die normale Memory-Cascade (Projekt-Scope = User-Projekt). Keine neue Mechanik nötig.

### 6.2 Activity-Log (eventual, aber recap-fähig)

Eine Mongo-Collection `eddie_activity` (User-scoped, append-only):

```java
@Document("eddie_activity")
public record EddieActivityEntry(
    @Id ObjectId id,
    String tenantId,
    String userId,
    String sessionId,                 // Hub-Session, in der das passierte
    String eddieProcessId,
    Instant ts,
    ActivityKind kind,                // PROJECT_CREATED, PROCESS_SPAWNED, USER_STATEMENT, TOOL_CALL, …
    String summary,                   // eine Zeile, sprachlich
    @Nullable List<EntityRef> refs    // Verweise auf Projekte / Processes / Inbox-Items
) {}
```

**Schreiben:** nach jedem **Lane-Turn-Abschluss** (also genau einmal pro Turn, nicht pro Tool-Call), zusätzlich sofort nach jedem `organizational`-Tool-Call (User-relevante State-Änderung soll nicht warten).

**Lesen:** beim Lane-Turn (oder einmalig beim Resume) liest Eddie die letzten N Einträge der letzten 3 Tage **ihrer Peers** (`userId == self.userId AND eddieProcessId != self.processId`). Default: letzte 50 Einträge oder 3 Tage, je nachdem was kleiner ist.

**Direkt-Read, nicht via RAG.** Das Activity-Log dient der **Recap-Awareness**, nicht der semantischen Suche. Die Latenz ist Mongo-Read-Latenz, also sub-Sekunde.

### 6.3 Peer-Notifications (push, sofort)

Bei wirklich relevanten Events (Projekt erstellt, Process blockiert, kritischer Status) schickt die schreibende Eddie ein `PeerEvent` direkt in die Inbox der **anderen aktiven Eddie-Processes desselben Users**.

```java
public record PeerEvent(
    Instant at,
    @Nullable MessageId idempotencyKey,
    ThinkProcessId sourceEddieProcessId,
    String userId,
    PeerEventType type,           // PROJECT_CREATED, PROJECT_ARCHIVED, USER_STATEMENT, …
    String humanSummary,
    @Nullable Map<String, Object> payload
) implements SteerMessage {}
```

`PeerEvent` ist eine neue Variante des `SteerMessage`-Sum-Types (Erweiterung von [arthur-engine §2.3](arthur-engine.md)) — wird nur von Eddie verarbeitet, andere Engines ignorieren sie (oder lehnen sie ab, je nach Konvention).

**Zustellung:** als Insert in die `EngineMessageDocument`-Collection (siehe [engine-message-routing §3](../engine-message-routing.md)) mit `senderProcessId = <sendende Eddie>`, `targetProcessId = <empfangende Eddie>`, `type = PEER_EVENT`. Atomar, persistent, pod-agnostisch. Auto-Wakeup zieht den empfangenden Process aus `suspended` heraus, der drained seine Inbox, schreibt es in seinen Conversation-Kontext, suspended sich wieder. Beim nächsten User-Input ist es da.

**Tool dafür:** `peer_notify(type, summary, payload?)` — Eddie ruft es entweder explizit (Engine entscheidet) oder die Engine emittiert es automatisch nach bestimmten Tool-Calls (Konvention im Engine-Code, nicht im Recipe).

**Scope:** nur Hub→Hub. Hub→Projekt und Projekt→Hub gehen über die Working WS (siehe §8).

### 6.4 Konflikt-Schutz

Damit nicht beide Eddies parallel dasselbe Projekt anlegen:

- Mongo-Compound-Index `(tenantId, userId, projectName)` mit `unique = true`.
- Die zweite `project_create` bekommt `DuplicateKeyException` als Tool-Result.
- Eddie interpretiert das sprachlich („das hat dein anderer Hub gerade angelegt — ich klinke mich ein").

### 6.5 Bootstrap-Recap

Beim `start` oder `resume` einer Eddie-Process (also beim Anlegen einer neuen Hub-Session oder beim Wiederaufwachen einer alten):

1. Activity-Log der letzten 3 Tage lesen.
2. Knowledge-Graph-Snapshot der „aktiven Projekte" lesen.
3. Falls relevant: kurzer Status-Output an den User („Hi Wile. Vor 2 Minuten hat dein anderer Hub-Chat ein Projekt `naturkatastrophen` angelegt — willst du da andocken?").

---

## 7. Output-Routing — Arthur/Marvin → Eddie → User

Eddie spawnt Worker-Processes in fremden Projekten. Deren Output ist typischerweise lang und detailliert (LLM-Reasoning, Tool-Call-Trails, Findings). Eddie soll das **nicht 1:1 vorlesen**. Vier Modi, gewählt beim `process_observe`-Aufruf bzw. beim Spawn:

| Modus | Was Eddie bekommt | Wann sinnvoll |
|---|---|---|
| `verbatim` | Alle ProcessEvents 1:1 in der Inbox | Debug, expliziter Wunsch des Users |
| `milestones` | Nur Status-Übergänge: `started`, `blocked`, `done`, `failed`, Gate-pass | Default für Sprache / Hub-Chat |
| `summary` | Wie `milestones`, plus LLM-Summarizer-Pass auf große Outputs („Marvin hat 47 Dateien analysiert, 3 kritische Findings") | Lange Reports, wenn der User „bring's auf den Punkt" haben will |
| `inbox` | Eddie bekommt nur Empfangsquittung; Original geht als Inbox-Item in den User-Inbox-Editor (siehe [user-interaction](user-interaction.md)) | Reports, die der User in Ruhe lesen will |

### 7.1 Wo die Transformation passiert

Der Channel-Adapter sitzt **auf Eddie-Seite**, nach dem Type-Routing der Working WS (siehe [engine-message-routing §6](../engine-message-routing.md)). Konkret:

- Worker-Engine (Arthur, Marvin, …) emittiert ihre normalen Frames an die Working WS — kein Eingriff in den Worker.
- Eddie empfängt die Frames, klassifiziert per Type (`PROCESS_EVENT` / `PROGRESS` / `CHAT_RESPONSE` / …) und konsultiert für die User-Pass-Through-Entscheidung den `channelMode`, den sie pro Worker-Verbindung gespeichert hat:
  - `verbatim`: alle Frames 1:1 an die User-WS weiterreichen.
  - `milestones`: nur Status-Übergänge (`PROCESS_EVENT` mit terminal-Type, Gate-Pass-Hints) durchreichen, alle Live-Token-Streams unterdrücken.
  - `summary`: wie `milestones`, plus bei Status `done`/`blocked` ein Summarizer-LLM-Call in Eddies eigener Lane vor dem User-Pass-Through.
  - `inbox`: Frame nicht an User-WS, sondern an Inbox-Editor schieben — Eddie selbst bekommt nur eine Mini-Quittung im Chat-Kontext.

Dass die Transformation auf Eddie-Seite sitzt (statt am Worker-Pod) ist konsequent: der `channelMode` ist Eddie-Configuration, nicht Worker-State; ein anderer Beobachter (z.B. ein zweiter Eddie) könnte denselben Worker mit anderem Modus konsumieren.

### 7.2 Default für Eddie-Verbindungen

Beim ersten Connect zu einem Worker (z.B. nach `project_create`) ist der Default-Modus `milestones`. Bei `process_observe(processId, mode)` kann Eddie das pro Worker-Verbindung überschreiben.

### 7.3 Strukturierte Side-Channel-Frames — Pass-Through mit `forwardedBy`-Tag

Die `channelMode`-Filter (§7.1) gelten für **Voice-relevanten Output** — Chat-Stream, ProcessEvents mit Inhalt, Worker-Antworten. Strukturierte Side-Channel-Frames laufen **separat** und werden **immer** durchgereicht (unabhängig vom `channelMode`):

| Frame-Type | Quelle | Zielfeld am User-Client |
|---|---|---|
| `process-progress` (kind=METRICS\|STATUS\|PLAN) | Worker | HUD / Plan-Panel / Toast-Stream |
| `todos-updated` | Worker | TodoList-Render |
| `plan-proposed` | Worker | Plan-Banner |
| `process-mode-changed` | Worker | Mode-Indicator |

Eddie reicht diese Frames mit zusätzlichem **strukturierten Source-Tag** durch — kein Text-Prefix, sondern ein Envelope-Feld:

```json
{
  "type": "todos-updated",
  "data": { ... TodosUpdatedNotification ... },
  "forwardedBy": {
    "engine": "eddie",
    "processId": "<eddie-process-id>",
    "viaSession": "<eddie-session>"
  }
}
```

`forwardedBy` ist optionales Envelope-Feld auf allen Side-Channel-Notifications (`vance-api/ws/`). Der Client filtert/gruppiert anhand dieses Tags (z.B. „nur Eddies eigene Frames" vs. „alle inkl. Worker-via-Eddie"). Ohne das Tag = direkt vom Worker oder von Eddie selbst — keine Forward-Hop-Markierung.

**Warum strukturiert statt Text-Prefix:** Voice-Layer und Plan-Renderer parsen die Notifications maschinell — ein Text-Prefix `[via eddie]` würde im Voice-Output landen oder müsste im Plan-Render rausgeschnitten werden. Strukturiert ist robust.

**Triage-Abgrenzung:** Triage (siehe [`eddie-moderator-erweiterung.md`](../../planning/archive/eddie-moderator-erweiterung.md)) gilt **nicht** für diese Frames. Sie sind hochfrequent, schon strukturiert, und ein LLM-Triage-Call pro Plan-Update wäre Overkill. Der Plan-Mirror + Fusion-Service aus [`eddie-plan-mode.md`](../../planning/archive/eddie-plan-mode.md) konsumiert die Worker-Plan-Frames seitlich, ohne den Forward-Pfad zu blockieren.

---

## 8. Eddie als Client — Working WS zum Worker-Projekt

Eddie redet mit Arthur in einem fremden Projekt — das ist die einzige Inter-Projekt-Kommunikation, die Eddie braucht. Wichtig zu trennen sind Eddies **zwei Identitäten**:

| Gegenüber | Identität | Transport |
|---|---|---|
| **Mensch** (Browser, eddie-foot, Mobile) | User-facing Chat-Process | Working WS vom Client (Token-Streaming, Live-Output) |
| **Arthur** (im fremden Projekt) | **Client** wie ein Mensch | Working WS, server-initiiert vom Eddie-Pod aus, mit User-JWT-Pass-Through |

Eddie ist gegenüber dem Menschen ein normaler Chat-Process. **Gegenüber Arthur ist Eddie ebenfalls ein Client** — sie verhält sich wie ein autonomer Nutzer, der mit Arthur über eine Working WS chattet. Eddie ist **nicht Parent** des Arthur-Process; sie hat keine Cross-Project-Parent-Child-Relation. Permissions laufen rein user-basiert: Eddie reicht das User-JWT durch, Arthur prüft die User-Permission auf das Worker-Projekt.

### 8.1 Mechanik

Eddie hält pro aktivem Worker-**Process** eine **stateful Working WS** zum Home Pod des Worker-Projekts. Mehrere Workers im selben Projekt (parallele Arthurs/Fords) → mehrere Connections; eine pro Process, nicht eine pro Projekt. Vollständige Mechanik (Connect-Auth, Persistenz via `EngineMessageDocument`, At-Least-Once-Replay, Connection-Lifecycle): [engine-message-routing](../engine-message-routing.md) §5.

**Connect-Profile**: Eddie sendet im `engine-bind`-Frame `profile: "eddie"` (siehe [engine-message-routing §4.1.1](../engine-message-routing.md)). Das markiert die Verbindung als Hub-Client und steuert die Tool-Verfügbarkeit auf Worker-Seite (siehe §8.4).

Was Eddie an Arthur sendet:
- `UserChatInput` (Eddie spricht im Namen ihres Users mit Arthur)
- `ExternalCommand` für strukturierte Steuerung (Stop, Pause, Resume)

Was Eddie von Arthur empfängt: alle Frame-Types, die Arthur auch an einen menschlichen Client sendet — gefiltert/transformiert per Channel-Mode (siehe §7) für den User-Pass-Through, plus strukturiertes Side-Channel-Forwarding mit `forwardedBy`-Tag (siehe §7.3).

### 8.2 Auswirkung auf Suspend-Kaskade

Heute: Session suspended ⇒ alle ihre Processes suspended. Das gilt **pro Session**.

Mit Eddie als Client zu Arthur: wenn Eddies Hub-Session suspended (Connection weg), gehen die von ihr beobachteten Arthur-Processes in fremden Projekten **nicht automatisch mit**. Begründung:

- Arthur in fremdem Projekt hat eine eigene Session mit eigenem Lifecycle.
- Wenn der User „pack das in den Hintergrund" sagt, soll Arthur weiterarbeiten.
- Eddies Hub-Session ist Beobachter (Client), nicht Owner des Arthur-Lifecycles.

Konsequenz für asynchrone Events: wenn Arthur etwas meldet, während Eddies Hub-Session `suspended` ist, schreibt der Sender ein `EngineMessageDocument` an Eddies Inbox (über die zugehörige Working WS, falls noch offen, oder direkt via Mongo-Insert wenn die WS geschlossen ist). Eddie wacht beim nächsten Resume auf, drained ihre Inbox, schreibt ggf. ins Activity-Log und in den Knowledge-Graph, suspended sich wieder. Beim nächsten Connect des Users sieht der den Status im Recap (§6.5).

### 8.3 Memory-Cascade über Projektgrenzen

Worker im Zielprojekt erben Memory aus: Tenant → Projektgruppe (des Zielprojekts) → Zielprojekt → Worker-Session → Worker-Process. **Nicht** aus Eddies Hub-Projekt — das wäre seitlich (zwischen Projekten) und ist explizit verboten ([architektur-scopes-clients §1](architektur-scopes-clients.md)).

Wenn Eddie dem Worker Kontext mitgeben muss („User hat erwähnt, er interessiert sich für 19. Jh."), passiert das über den initialen `UserChatInput` an Arthur (so behandelt Arthur das Wissen wie eine User-Aussage und merkt es sich entsprechend), nicht über Memory-Cascade.

### 8.4 Tool-Verfügbarkeit für Worker im Eddie-Kontext

Worker, die über Eddie angesprochen werden (`profile=eddie` im Connect, siehe §8.1), bekommen ein **eingeschränktes Tool-Set**:

- **Client-Tools** (`client_file_read/list/edit/write`, `client_exec_run/kill/status`, `client_javascript`) sind **gesperrt**.
- Server-seitige Tools (Workspace, Docs, Web, Knowledge-Graph, etc.) bleiben verfügbar.

**Begründung — zwei orthogonale Probleme:**

1. **Routing-Mehrdeutigkeit.** Client-Tools werden vom Brain als `CLIENT_TOOL_INVOKE`-Message an die User-WS geschickt. In der Eddie-Topologie ist die User-WS aber an Eddies Hub-Session gebunden, nicht an die Worker-Session. Wenn Arthur ein Client-Tool aufruft, weiß das System nicht, an welche der ggf. mehreren parallelen User-Sessions des Users die Anfrage geht — und schon gar nicht, an welche das Result zurückläuft. Eine Forwarding-Choreographie mit Korrelations-IDs zwischen zwei WS-Welten wäre fragil und konzeptionell unsauber.
2. **Suspend-Kaskade.** Ein Worker-Tool-Call mit Wartezeit (z.B. `client_exec_run` mit langer Laufzeit) würde am Worker-Pod warten. Wenn Eddies User-WS in der Zeit weggeht (Reconnect, Pod-Wechsel), hängt der Worker — und kann beim Reconnect nicht ohne weiteres an die neue Session reattachen.

**Mechanismus:** Tool-Filterung läuft über `Tool.allowedForProfile()` (siehe [engine-message-routing §4.1.1](../engine-message-routing.md)). Client-Tools setzen `allowedForProfile = Set.of(Profiles.FOOT, Profiles.MOBILE)`. Andere Tools haben den Default (leere Menge = unrestricted, jedes Profile darf invoken). Der `ContextToolsApi`-Resolver schneidet das Tool-Set vor dem LLM-Call zu — physisch, nicht über Permission-Layer-Denial. Das LLM sieht die gesperrten Tools gar nicht im Tool-Manifest und kann sie nicht aufrufen.

**UX-Konsequenz:** Wenn der User Client-Operationen braucht (Files auf seiner Maschine editieren, Scripts dort ausführen), muss er **direkt mit Arthur** sprechen. Dafür gibt es zwei Wege: explizites Wechseln in das Projekt (eigene Session-Bindung), oder die **Mediation** durch Eddie (§8.5) — Eddie vermittelt eine Direkt-Verbindung User ↔ Arthur, statt einen Forwarding-Pfad zu bauen.

### 8.5 Session-Switch (Mediation als Use-Case)

Mediation löst den §8.4-Engpass elegant: statt Client-Tools über Eddie zu forwarden, **schaltet der Client seine WS auf eine Worker-Session um**. Eddie liefert das Schalt-Kommando; den eigentlichen Switch macht der Client mit close+reopen. Während der „Mediation" läuft die User-WS direkt zum Worker — Arthur sieht den Client mit dem ursprünglichen Profile (typisch `foot` oder `web`), volles Tool-Set inklusive Client-Tools.

Das Frame-Primitiv (`switch-to`) ist generisch und nicht mediation-spezifisch — zukünftige Flows (Projekt-Tabs, Peer-Hub-Hops, Multi-Project-Context-Switch) können es ohne neue Wire-Typen wiederverwenden.

#### 8.5.1 Mechanik (Client-driven)

```
Vor Switch:
   User-WS ──bind──▶ Eddie-Session (profile=foot|web — vom Client)

MEDIATE-Action ausgelöst:
   1. Eddie sendet `switch-to`-Notification mit targetSessionId + Project-Label
   2. Client merkt sich die aktuelle Eddie-Session-Id als `previousSessionId`
   3. Client schließt die WS
   4. Client öffnet neue WS, session-resume auf targetSessionId
   5. UI zeigt Banner „direkt mit Arthur in <Projekt>"

Während Switch:
   User-WS ──bind──▶ Worker-Session (profile unverändert vom Client)
   Eddie-Process läuft normal weiter — bekommt nur keinen User-Input.
   Eventuelle Eddie-Outputs (RELAY auf Process-Events o.ä.) gehen verloren
   auf Live-Notifications, persistieren aber als Chat-History und tauchen
   beim Wiedersehen auf.

Switch-back (drei Wege):
   - User-Slash-Command `/hub` (Web/Foot) — Client-lokal: close + reopen + resume previousSessionId.
   - Server-Push `switch-back` (v2) — z.B. Auto-Return bei Worker-Terminierung. Client behandelt es symmetrisch zu /hub.
   - "Back to Sessions"-Button — geht über den regulären Picker-Pfad, nicht den Switch-Stack.
```

Keine Server-State-Persistenz, kein Eddie-Mediation-Flag, keine Lane-Pause. Der Back-Stack lebt allein im Client. Brain-Restart ist dadurch ein No-Op für Switch-State.

#### 8.5.2 `MEDIATE`-Action

Action-Type in `EddieActionSchema`:

| Feld | Typ | Bedeutung |
|---|---|---|
| `type` | `"MEDIATE"` | Branch-Selektor |
| `target` | String | Worker-Process-Name oder -ID, oder Projekt-Name (fallback: most-recent Session mit chatProcessId in dem Projekt). |
| `reason` | String | Audit + Voice-Erklärung |
| `voiceAnnouncement` | String (optional) | Was Eddie vor dem Switch sagt („ich verbinde dich jetzt direkt mit Arthur — sag `/hub`, wenn du wieder zu mir willst") |

Der `voiceAnnouncement` reist im `switch-to`-Frame mit. Wo der Client ihn rendert, ist Client-Politik (Web zeigt's im Banner, Foot als finale Terminal-Line vor dem Disconnect).

#### 8.5.3 Eddie's Lane während des Switch — läuft normal weiter

Eddie geht **nicht** in `suspended`, kein `mediation`-Flag, kein Lane-Skip. Der ProcessStatus bleibt `ready`, die Lane reagiert auf alle Triggers (Scheduler, Worker-Process-Events, Peer-Events) wie immer. **Was sich ändert ist nur, dass kein User-Input ankommt** — der ist gerade an Arthur adressiert.

Konsequenz für nebenläufige Lane-Turns während des Switches:
- Eddie kann RELAY/RELAY_INBOX/ANSWER emittieren, basierend auf z.B. einem ankommenden `<process-event>` vom Worker.
- Live-Notifications (z.B. `process-progress`, `todos-updated` an Eddie's Session-WS) verpuffen, weil niemand verbunden ist.
- `chat-message-appended` persistiert in der DB. Wenn der User später per `/hub` zurückkommt, lädt der Chat-History-Fetch die Zwischen-Messages — ergibt eine natürliche „Während du weg warst..."-Spur.
- Schedule-Trigger (Auto-Dream, Heartbeats) laufen ihren normalen Ablauf — keine Mediation-Awareness nötig.

Das ist konsequent: Eddie als Engine ist nicht „pausiert", sie ist einfach **gerade ungestört**. Beim User-Rückkehr drained sie ggf. die Inbox normal.

#### 8.5.4 Switch-Back

Drei Wege:

- **Client-Slash-Command `/hub`** (Web/Foot) — rein client-lokal. Client führt close + reopen + session-resume auf die gemerkte `previousSessionId` aus, dropt den Banner. Server kriegt nichts davon mit; aus Server-Sicht ist es eine normale WS-Re-Bindung.
- **Server-Push `switch-back`** (v2, optional) — z.B. wenn der Worker-Process terminiert und Eddie den User aktiv zurückrufen möchte. Frame-Payload optional; Client führt denselben close+reopen-Flow.
- **„Back to Sessions"-Button** (Web) — verlässt die aktuelle Session über die Picker-View. Das ist eine normale Session-Abmeldung, nicht der Switch-Back-Pfad; der lokale Back-Stack wird verworfen.

#### 8.5.5 Capability-Gating

Vor jedem `MEDIATE`-Aufruf prüft Eddie die Profile-Capabilities der aktuellen User-WS-Bindung (siehe [engine-message-routing §4.1.1](../engine-message-routing.md) Capability-Mapping):

- `canMediate=true` (Profile `foot` oder `web`) → MEDIATE zulässig.
- `canMediate=false` (Profile `mobile`) → MEDIATE **abgelehnt**, Eddie antwortet stattdessen mit `ANSWER` + Voice-Erklärung. Mobile hat keinen Slash-Command und keinen UI-Button für `/hub` — der User wäre auf dem Worker stranded ohne Rückweg.

#### 8.5.6 Brain-Restart

Da kein Server-State persistiert, ist Brain-Restart bezüglich Switch ein No-Op. Beide WS-Verbindungen sterben mit dem alten JVM. Der Client reconnected nach Choice: er hat als activeSessionId vermutlich die Worker-Session in URL/localStorage, geht via session-resume direkt dorthin. Banner ist weg (lokaler State verloren), aber User redet ganz normal mit Arthur — und kann jederzeit über „Back to Sessions" zur Eddie-Session zurück.

`/hub` funktioniert nach Restart **nicht** als Recovery-Pfad — der Client hat keine `previousSessionId` mehr. Das ist konsequent: Switch ist eine Live-UX, keine persistente Session-Topologie.

---

## 10. Was NICHT in v1

- **Voice-Output.** `summary`-Modus formatiert kurze Sätze, aber Voice-Synthese ist v2.
- **Cross-Tenant-Hubs.** Eddie kann nicht für mehrere Tenants gleichzeitig denken.
- **Geteilter Conversation-State zwischen parallelen Eddie-Sessions.** Nur Wissens-Sync (§6).
- **Multi-User-Tenants im User-Projekt.** Falls ein Tenant mehrere User hat, hat jeder User sein eigenes `_user_<username>`-Projekt; gemeinsame Hub-Channels gibt es nicht.
- **Auto-Routing zu existierenden Projekten ohne explizites Anlegen.** Eddie kann „andocken an `naturkatastrophen`" wenn der User es nahelegt, aber die Heuristik dafür ist v2 — v1 fragt im Zweifel zurück.
- **Löschen.** Weder Activity-Log noch Knowledge-Graph noch Sessions werden automatisch gelöscht. Default-Read filtert auf 3 Tage; ältere Daten bleiben in der Collection (siehe §6.2). „Was gelöscht ist, ist verloren" — das ist ein systemweites Prinzip, kein Eddie-Spezialfall, und sollte in [memory-knowledge-management](memory-knowledge-management.md) dokumentiert werden.

---

## 11. Offene Punkte

1. **Recap-Detail-Tiefe.** Wie viel Activity-Log-Inhalt wird im Bootstrap-Recap (§6.5) sprachlich an den User wiedergegeben? Vorschlag: nur wenn etwas seit der letzten Connection passiert ist; sonst still bleiben.
2. **Session-Alterungs-Threshold.** Wann ist eine alte Hub-Session „zu alt" zum Wiederaufnehmen? 24h? 7 Tage? Konfigurierbar per Setting `home.session.maxIdleAge` — Default zu klären.
3. **Peer-Notification-Throttling.** Wenn Eddie #A in 30 Sekunden 5 Tools aufruft, soll Eddie #B 5 Wakeups bekommen oder ein gebatchtes Event? Vorschlag: pro `kind` debounced auf 5s, aber im Zweifel lieber zu viele als zu wenige.
4. **Activity-Log-Indizes.** `(userId, ts)` desc als Default-Index. Bei Bedarf später `(userId, kind, ts)`.
5. **Heartbeat-Timestamp am SessionDocument.** Damit Session-Suspend nicht an WebSocket-Close-Events allein hängt (fragil bei Network-Glitches), sondern an einem `lastSeenAt`-Feld, das von Connection-Pings/REST-Polls gefrischt wird. Wert auch unabhängig vom REST-Fallback-Thema. Spec-Hook in `client-protokoll-erweiterbarkeit.md` v2.
6. **Feedback Arthur → Eddie nach Switch (§8.5).** Wenn Eddie nach einem Switch wieder beim User ist, hat sie keinen direkten Mitschnitt dessen, was zwischen User und Worker passiert ist. Eine kurze „Was-ist-passiert"-Zusammenfassung (z.B. ein zusätzlicher `switch-summary`-Frame beim Server-emittierten `switch-back`) wäre hilfreich für Eddies Working-Memory. Verschoben.
7. **Optionaler Memory-Eintrag bei MEDIATE.** Eddie schreibt einen einzeiligen System-Eintrag in die eigene Chat-History („User wechselt zu `klimaschutz-verkehr` um 10:42") — beim Wiedersehen sieht der User den Eintrag und Eddie's Prompt-Kontext enthält ihn, so kann sie mit „willkommen zurück" reagieren. Kostet ~5 Zeilen Code, Polish-Punkt.
8. **Server-emittierter `switch-back`-Frame** für Auto-Return bei Worker-Terminierung. v2.
9. **Multi-Level Session-Stack** im Client — `previousSessionId` als Stack statt einzeln, dann kann der User durch mehrere Projekte hoppen und zurück (Context-Switching). v2.

---

## 12. Spec-Updates an anderen Dokumenten (durchzuziehen, wenn diese Spec akzeptiert ist)

- **`architektur-scopes-clients.md`** — Erwähnung der Konvention „Home-Projektgruppe + `_user_<username>`-Projekt + `kind: SYSTEM`". Kein neuer Scope, keine Modell-Änderung.
- **`execution-und-persistenz.md` §3.1** — User-Projekte (`_user_<username>`, `kind: SYSTEM`) haben wie Fachprojekte einen Home Pod (siehe §2.4); nur `_tenant` ist homeless.
- **`arthur-engine.md` §2.3** — `SteerMessage` um `PeerEvent`-Variante erweitern.
- **`think-engines.md`** — `ThinkEngine.bundledConfig()` als Engine-Direct-Konfigurationsweg (komplementär zum Recipe-System) erwähnen.
- **`recipes.md`** — Klarstellen, dass Hub-Engines (Eddie) **kein** Recipe haben — sie liefern Persona/Params via `EngineBundledConfig` direkt aus dem Engine-Code.
- **`user-interaction.md`** — Inbox-Forward als Routing-Ziel des Channel-Adapters (§7).
- **`memory-knowledge-management.md`** — Prinzip „nichts wird automatisch gelöscht, nur archiviert / per Default-Filter ausgeblendet".
- **Neue Spec `organizational-tools.md`** — Detail-Definition der Tool-Kategorie aus §4.
- **`structured-engine-output.md`** — `info`-Feld als optionaler Visual-Begleitkanal zum Voice-`message` (§5.1) ins Action-Schema dokumentieren. Aktuell betrifft das `EddieActionSchema`; das Pattern könnte später auch andere voice-fähige Engines aktivieren.
- **`settings-system.md`** — `chat.language` (project → user → tenant) und `content.language` (project → tenant) verankert, plus `LanguageResolver` als Resolution-API; Eddies Sprach-Resolution §5.2 nutzt `chat.language`.
- **Neuer Pfad `vance-defaults/prompts/voice/`** — bundled `eddie-voice-rules-de.md` und `eddie-voice-rules-en.md` als Initial-Inhalt; Self-Bootstrap (§5.4) für weitere Sprachen.
- **`engine-message-routing.md` §4.1** — `profile`-Feld im Connect-Handshake (Wire-Default `web`, kanonische Werte `foot`/`web`/`mobile`/`eddie`/`daemon`); §4.1.1 dokumentiert Werte, Capability-Mapping (Tool-Filter + Feature-Gating), §4.1.2 dokumentiert den `mediation-end`-Frame.
- **`think-engines.md`** (oder Tool-API-Doku) — `Tool.allowedForProfile()` als Filter-Hook neben `Tool.labels()`. Default: leeres Set = unrestricted. Client-Tools (`vance-foot/tools/`) überschreiben auf `Set.of(Profiles.FOOT, Profiles.MOBILE)`.
- **`vance-api/ws/`-Notifications** — optionales Envelope-Feld `forwardedBy: { engine, processId, viaSession }` an `ProcessProgressNotification`, `TodosUpdatedNotification`, `PlanProposedNotification`, `ProcessModeChangedNotification` ergänzen (§7.3).
- **`ProfileRegistry`** in `vance-shared` (oder Teil der WS-Infrastruktur) — zentrale `ProfileCapabilities profile.capabilities()`-Auflösung mit den Feldern `clientToolsEnabled`, `canMediate`, `forwardingTagsExpected`. Initial-Profile: `foot`, `web`, `mobile`, `eddie`, `daemon` (siehe `engine-message-routing.md` §4.1.1).
- **Foot-Client-Slash-Command `/hub`** — Client-lokales close + reopen + session-resume auf die zuvor gemerkte `previousSessionId` (§8.5.4). Kein Server-Roundtrip.
- **Web-Client-UI** — analoger UI-Trigger („Zurück zum Hub"-Button im Worker-Chat-View, sichtbar nur während aktiver Switch), führt denselben Client-lokalen close+reopen aus.
- **`EddieActionSchema`** — Action-Type `MEDIATE` mit Feldern `target`, `reason`, optional `voiceAnnouncement` (§8.5.2). Capability-Gate (`canMediate`) im `EddieEngine.handleAction`-Dispatcher. Frame ist `switch-to` mit `SwitchToNotification`-Payload.
