# Vancetope — Shooty (Guard-System)

> **Shooty** ist das engine-übergreifende Guard-System (Hervorgegangen aus dem
> Completion Guard; Codename nach H2G2 — Shooty & Bang Bang, die
> Weltraum-Polizisten). Ein Guard ist ein **JS-Skript**, das an einem
> **Point** (Hook-Punkt) läuft und imperativ entscheidet — Judge per
> LightLlm, Doc-Reads, echte Checks — und imperativ handelt. Der **Mechanismus**
> ist generisch: Skript-Lauf über den geteilten `ScriptExecutor`, Scratch-Stores,
> Round-Cap, opt-in No-op; nur der Point und die Fail-Strategie unterscheiden sich:
>
> | Point | feuert wann | typische Aktion | Fail-Strategie |
> |---|---|---|---|
> | `STOP` / `TERMINATE` | Yield-Punkt einer Engine | `continueWith(prompt)` — Follow-up in die eigene Queue, Engine arbeitet weiter | **fail-open** |
> | `START` | einmal pro echtem User-Turn | `activateSkill(...)` — z.B. Skills automatisch aktivieren | **fail-open** |
> | `COMMAND` | vor jedem Engine-Command-Dispatch | `deny(reason)` — z.B. per LightLlm urteilen, ob ein Command safe ist | **fail-closed, hart** |
> | `TOOL` | vor jeder exec-run-Ausführung (`exec_run` + `work_`/`client_`-Backends) | `deny(reason)` — z.B. deterministisch prüfen, ob das Command gefährlich ist | **fail-closed, hart** |
>
> Der Codename benennt das **Subsystem** (`ShootyGuardService`, diese Spec);
> die **Oberflächen bleiben `guard`**: `vance.guard.*` im Skript-API, das
> `//guard`-Verb, der `guard:`-Recipe-Block (public contract, wie „Inbox" der
> Sicht-Name neben Maximegalon bleibt).
>
> Siehe auch: [recipes](recipes.md) (`guard:`-Block) | [engine-commands](engine-commands.md) (Runtime-Verb `guard`, COMMAND-Gate im Dispatcher) | [script-document-api](script-document-api.md) §7a (`vance.guard.*`) | [light-llm-service](light-llm-service.md) (Judge-Backend für Guard-Skripte) | [frankie-engine](frankie-engine.md) / [arthur-engine](arthur-engine.md) (Yield- und Turn-Start-Punkte)

Beispiel (deterministisches Stop-Guard-Skript):

```js
// _vance/guards/dev-done.js — kein LLM, rein imperativ
if (!vance.guard.loopValues.get('askedBuild')) {          // nur einmal pro Loop fragen
  vance.guard.loopValues.set('askedBuild', true);
  if (!/BUILD OK/.test(vance.guard.output)) {
    vance.guard.continueWith("Bitte build laufen lassen und das Ergebnis melden.");
  }
}
```

Beispiele für die neuen Points:

```js
// trigger: start — Skill passend zur Anfrage aktivieren; das Skript
// läuft pro echtem User-Turn, das Skript entscheidet (hier: nur beim ersten Mal).
if (/release|deploy/i.test(vance.guard.task) && !vance.guard.sessionValues.get('releaseSkl')) {
  vance.guard.sessionValues.set('releaseSkl', true);
  vance.guard.activateSkill('release-checklist');
}

// trigger: command — Command mit LightLlm auf Safety prüfen (Fail-closed!)
const v = vance.llm.callForJson("command-guard", "Is this command safe?", {
  command: vance.guard.command.name, args: vance.guard.command.args });
if (!v || !v.safe) vance.guard.deny(v.reason || "judged unsafe by the command guard");
```

---

## 1. Begriffe und Abgrenzung

- **Guard = Skript oder Java-Handler.** Judge und Aktion sind **kein
  Config-Feld** — sie sind Kontrollfluss. Ein Guard-**Skript** ist ein
  JS-Dokument (Document-Cascade) oder inline; ein Guard-**Handler** ist
  eine Java-Bean (`GuardHandler`-SPI), im Recipe per Namen referenziert.
  Beide Formen laufen durch denselben `ShootyGuardService` — gleiche
  Points, Fail-Strategien, Scratch-Stores, Round-Caps, Re-Entranz.
- **Generisch, nicht engine-spezifisch.** Ein gemeinsamer
  `ShootyGuardService` (Skript- und Handler-Lauf + Cap + Scratch) und eine generische
  Verb-Familie `guard` — kein `//frankie.guard`. Jeder Process kann Guards
  tragen, an jedem Point.
- **Point statt „nur Yield".** Der STOP/TERMINATE-Guard feuert nur dort, wo
  eine Engine „fertig" signalisiert und ausliefern würde — nicht pro Turn.
  Der START-Guard feuert pro echtem User-Turn, der COMMAND-Guard pro
  Command-Dispatch.
- **Recipe-only, opt-in.** Ohne `guard:`-Block (bzw. Runtime-Override) ist
  jeder Point ein reines No-op, null Kosten. Die v2-Completion-Guard-Semantik
  bleibt unverändert.
- **Der Guard bewacht sich nicht selbst.** Alles, was aus einem Guard-Lauf
  heraus entsteht (LightLm-Calls des Skripts, Commands einer
  Skill-Aktivierung, künftige Hooks), liegt außerhalb von Shootys Urteil —
  umgesetzt als Re-Entranz-Marker (s. §6).

## 2. Points und ihre Anker

### 2.1 STOP / TERMINATE — Yield-Punkt (unverändert aus v2)

Jede Engine ruft an ihrem Yield-Punkt
`ShootyGuardService.evaluate(process, finalOutput, naturalStop)`.

| Engine | Yield-Punkt |
|---|---|
| **Frankie** | die zwei Stop-Pfade (Natural-Stop / Tool-Terminate) |
| **Arthur** | ein Turn mit Chat-Ausgabe, der **nicht** auf den User wartet (DELEGATE/WAIT-Auslieferung, bevor der Process nach IDLE geht) |
| **Eddie** | analog Arthur |

Arthur und Eddie teilen sich die Basisklasse `StructuredActionEngine`; der
Aufruf lebt dort **einmal** (`runCompletionGuard`). **Gate (bewusste v2-
Entscheidung):** der Guard feuert nur bei `appendedChat &&
!awaitingUserInput` — ein konversationeller Reply parked den Process als
await-user (BLOCKED) — jeden „hi!“ mit „wirklich fertig?“
herauszufordern wäre genau das, was das Gate verhindert. Die
DELEGATE/WAIT-Yields dagegen gingen sonst leer nach IDLE — genau dort gibt
`continueWith` dem Process mehr Arbeit. Frankie hat kein Gate: sein Natural
Stop liefert immer aus.

### 2.2 START — pro echter User-Turn

`ShootyGuardService.guardsOnTurnStart(process, inbox)` — der gemeinsame Anker
aller Engines: **erst** `resetIfUserTurn` (Budget-Reset + Loop-Scratch-Wipe),
**dann** `runStartGuards` (Reihenfolge verbindlich — das Skript startet auf
sauberer Tafel; die Reihenfolge liegt in dieser einen Methode, damit sie nicht
pro Engine driften kann):

| Engine | Anker |
|---|---|
| **Arthur / Eddie** | `StructuredActionEngine.guardsOnTurnStart` (delegiert an den Service-Anker) |
| **Ford** | `runTurnFor`, Turn-Kopf — der `steer()`-Eingang läuft über dieselbe Methode |
| **Frankie** | `runTurn`, direkt nach `drainPending` und vor dem Prompt-Bau — ein Start-Guard, der einen Skill aktiviert, bringt ihn in **denselben** Turn |
| **Trillian** | erbt `FrankieEngine.runTurn` — START läuft über Frankies Anker mit |

Semantik (bewusst so): kein Config-Feld „Spawn oder Turn" — der START-Point
feuert **einmal pro echtem User-Turn** (Erkennung wie `resetIfUserTurn`:
`fromUser ≠ _guard`), und das **Skript entscheidet**, was es tut
(„jeder Turn" vs. „nur beim ersten Mal" via Scratch). Konsequenz:

- „Einmal pro Process"-Flags gehören in `sessionValues` (überlebt den Reset).
- Guard-injizierte Turns feuern **nichts** — sonst würde jede
  Completion-Guard-Runde die Start-Guards multiplizieren.

### 2.3 COMMAND — Gate vor dem Dispatch

`ShootyGuardService.gateCommand(process, command)` — aufgerufen im
`EngineCommandDispatcher` **nach** Handler-Lookup, **vor** `handler.handle`
(unknown Verbs werden nicht geprüft — sie führen nichts aus). Läuft damit auf
der Lane mit frischem Process.

**Ausnahmen vom Gate:**
- Verb **`guard`** — Self-Management: sonst sperrt ein defekter COMMAND-Guard
  den User von `//guard clear` aus, dem einzigen Abschaltweg.
- **Re-Entranz-Marker aktiv** (Guard-Ursprung, §6) — ein Start-Guard, der
  Skills aktiviert, darf nicht über den eigenen COMMAND-Gate laufen (und
  erzeugte LightLm-Calls ohnehin nicht: die sind keine Commands).

### 2.4 TOOL — Gate vor der exec-run-Ausführung

**v3.2 — der `tool`-Point (früher „v1-Grenze"):** Das COMMAND-Gate urteilt
weiter nur über **Engine-Commands** (Control-Plane: `//verb`, Skill-Sequenzen,
geplante LLM-/Scheduler-Quellen). LLM-Tool-Calls haben seit v3.2 einen eigenen
Point: **`TOOL`** feuert im `ToolDispatcher` **vor der Ausführung** von
exec-run-Aufrufen — Scope ist namensabgeleitet `exec_run` samt `work_`/
`client_`-Backends (jede Fläche, die das Modell erreichen kann); andere
Tool-Familien (`file_*`, `python_run`, …) können später dazukommen. Fail-
closed wie COMMAND (Denial oder Guard-Fehler ⇒ Tool-Call failed hart mit
caller-sichtbarer Fehlermeldung, das Modell kann reagieren), kein Round-Cap
(feuert pro Call genau einmal), Re-Entranz-Marker greift (Guard-eigene Exec-
Calls werden nicht selbst bewacht). Headless-Calls ohne Process sind nie
Gegenstand des Points.

**Kein Round-Cap am COMMAND/TOOL-Point:** beide feuern pro Call genau
einmal, eine continueWith-Spirale kann dort nicht entstehen; der Backstop ist
das Skript-Timeout.

## 3. Konfiguration

Zwei Quellen, **additiv** (beide gelten gleichzeitig; Guards werden
nacheinander geprüft — am Yield-Punkt gewinnt der erste Treffer, am
COMMAND-Punkt verweigert der erste Denial):

### 3.1 Recipe-Block `guard:` (Spawn-Default)

```yaml
guard:
  - script: _vance/guards/dev-done.js   # Document-Cascade-Pfad ODER inline scriptBody
    params:                             # optionale Inputs → vance.params.*
      threshold: 3
    trigger: stop                       # start | command | stop | terminate | both (Default: stop)
    maxRounds: 2                        # Cap gegen die guardRounds des Process (nur stop/terminate)
    allowTools: false                   # false (Default): Supervisor-Surface; true: volle Process-Tools
```

```yaml
guard:
  - handler: fence-check            # Java-Handler per Namen — geteilte Evaluations-Maschinerie
    trigger: stop                   # optional; ohne trigger läuft der Handler an ALLEN Points
    maxRounds: 2
  - script: _vance/guards/dev-done.js   # Scripts und Handler mischen frei in EINER Liste (Reihenfolge = Auswertung)
```

| Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `script` | `String` | eins von dreien | Guard-Skript-Pfad (Document-Cascade). |
| `scriptBody` | `String` | eins von dreien | Inline-Guard-Skript. Genau **eines** von `script`/`scriptBody`/`handler`. |
| `handler` | `String` | eins von dreien | Name eines Java-`GuardHandler` (§3.3). |
| `params` | `Map` | nein | Inputs, die das Skript als `vance.params.*` sieht. |
| `trigger` | `String` | nein (`stop`; Handler: `all`) | Der Point: `start \| command \| tool \| stop \| terminate \| both` (`both` = Stop+Terminate, Legacy-Kürzel). Scripts: ein Guard pro Point — mehrere Points = mehrere Einträge. Handler zusätzlich `all` (Default): läuft an allen Points, nicht benötigte Hooks sind No-ops. |
| `maxRounds` | `int` | nein | Harter Cap gegen den `guardRounds`-Zähler des Process. **Nur am STOP/TERMINATE-Point ausgewertet** — START läuft einmal pro Turn, COMMAND einmal pro Command; dort ist der Backstop das Skript-Timeout (30s). |
| `allowTools` | `bool` | nein (`false`) | Tool-Surface des Skripts (siehe §5.4). |

**Guard-Skript-Bibliothek und Validierung.** Wiederverwendbare Guard-Skripte leben unter `_vance/guards/<name>.js` (Document-Cascade, zitiert vom Recipe-Block); der Settings-Bereich „Guards“ (Kind `vance-guard`) inventarisiert, erstellt und editiert sie im Rohtext. **Kein Top-Level-`return` in Guard-Skripten** — GraalJS lehnt es als Statement ab (SyntaxError), und an den fail-open Points würde der Fehler still geschluckt: der Guard läuft dann nie. Early-Exits als if/else. Der `GuardDocKindHandler` validiert gespeicherte Skripte mit dem parse-only GraalJS-Check (`JsValidationService`, mit den Executor-Optionen `js.top-level-await` + experimental gate) — ein Finding ist exakt das, was die Engine nicht evaluieren würde. (Das gebündelte `llm-judge.js` versandte mit Top-Level-`return` und lief dadurch nie — repariert.)

### 3.2 Runtime-Guard (im Betrieb per Command)

Ein **zusätzlicher** Guard neben den Recipe-Guards, über die generische
[`guard`-Verb-Familie](engine-commands.md) installierbar — engine-agnostisch,
per-Process persistiert. Der Runtime-Guard ist ein **STOP-Guard** (läuft mit
`trigger=stop` und dem Default-`maxRounds`):

| Command | Wirkung |
|---|---|
| `//guard script <path>` | Runtime-Guard = Skript-Pfad setzen |
| `//guard inline <script>` | Runtime-Guard = inline Body setzen (mutually exclusive zu `script`) |
| `//guard get` | Runtime-Guard + Recipe-Guards anzeigen |
| `//guard clear` | Runtime-Guard verwerfen |
| `//guard status [session] [set/del/clear …]` | Guard-Scratch inspizieren/bearbeiten |

Typischer Weg zur Aktivierung ist ein Skill, der `//guard script …` in seiner
`activate:`-Sequenz feuert und in `deactivate:` `//guard clear` — siehe
[skills](skills.md) §2a.

### 3.3 Guard-Handler (Java-Defaults)

Ein Eintrag mit `handler: <name>` referenziert eine `GuardHandler`-Bean statt
eines Skripts — dieselbe Evaluations-Maschinerie, nur der „Körper“ ist eine
typisierte, testbare Java-Methode statt GraalJS. Der Handler implementiert die
Hooks, die er braucht — `onStart` / `onCommand` / `onStop` / `onTerminate`,
Default-No-ops — und erhält einen `GuardContext`: das Java-Pendant zu
`vance.guard.*` mit denselben Aktionen (cap-aware `continueWith`, `deny`,
`activateSkill`, `setTurnPrompt`) und denselben Scratch-Stores (Skript- und
Handler-Flags teilen sich die Tafel).

- **Alle Points, ein Handler.** Ohne `trigger` läuft der Handler an jedem
  Point; nicht überschriebene Hooks sind Gratis-No-ops. `trigger:` schränkt
  ein, `trigger: all` ist die explizite Form des Defaults.
- **Namen lazy validiert.** Rezepte reisen (Kits), die Handler-Menge variiert
  pro Distribution (Addons liefern Handler als Beans) — ein unbekannter Name
  brickt kein Recipe beim Laden, sondern zählt beim Guard-Lauf wie ein
  fehlendes Skript: fail-open an START/STOP, fail-closed am COMMAND.
- **Doppelte Namen boot-failen** (`GuardHandlerRegistry`).
- **Mitgelieferte Defaults:** `fence-check` (deterministische, LLM-freie
  Validierung des Outputs: nie geschlossene Fences, leere Fence-Bodies →
  Reparatur via `continueWith`; unbekannte `vance-*`-Kinds sind erlaubt —
  Placeholder-Vertrag des Block-Editors), `exec-check` (Output erwähnt
  Build/Exec-Commands ohne berichtetes Ergebnis → laufen lassen und Ergebnis
  melden; `commands`/`results`-Regexen per `params` übersteuerbar) und
  `exec-danger` (TOOL-Point: deterministischer Gefahr-Scan des `exec_run`-
  Commands — Defaults nur klar Katastrophales wie `rm -rf /`, Fork-Bomben,
  Raw-Device-Writes, `curl … | sh`, `shutdown`; alles Debatierbare (`rm -rf`
  auf Scratch, `--force`-Pushes) bleibt Projektsache, `patterns`-Regexen per
  `params` ersetzen die Defaults komplett).

Handler sind der Ort für **mitgelieferte Defaults**; user-getippte,
projektspezifische Guards bleiben JS-Skripte.

## 4. Mechanik

### 4.1 Guard-Lauf (alle Points)
Ein Skript-Eintrag läuft synchron über den geteilten [`ScriptExecutor`](script-document-api.md)
(GraalJS, **kein** Process-Spawn, **kein** Lane-Lock):

- **Form:** ein `handler:`-Eintrag dispatcht an die `GuardHandler`-Methode des
  Points (`GuardContext` statt `vance.guard.*`-Bindings, gleicher Host, gleiche
  Scratch-Stores); Skript-Einträge laufen wie folgt über den `ScriptExecutor`.

- Body laden: `script` → Document-Cascade (`DocumentService.lookupCascade`),
  sonst inline `scriptBody`.
- Bindings: `params` als `vance.params.*`; die Guard-Oberfläche als
  `vance.guard.*` (siehe §5).
- Wall-Clock-Timeout (30s) + Statement-Limit; ein langer Guard blockiert
  die Lane — für echte lange Verifikation `vance.process.spawn(...)` (async).
- **Geteilte Laufzeitumgebung:** die Scratch-Stores sind per **Process**
  bzw. per **Session** keyed, nicht per Point. Ein START-Guard setzt
  `skillsActivated=true`, ein STOP-Guard liest es.

### 4.2 Aktionen — pro Point

- **`vance.guard.continueWith(prompt)`** (STOP/TERMINATE): cap-aware — wird
  nach `maxRounds` zum No-op (returnt `false`). `guardRounds` wird atomar
  inkrementiert, der Prompt als Pending-Message angehängt (Präfix
  `[completion-guard]`, Sender `_guard`), ein Turn geschedult. „Fired" wird
  daraus abgeleitet. Außerhalb des Yield-Punkts wirft die Aktion (Skript-Bug).
- **`vance.guard.activateSkill(name, args?)`** (jeder Point): sticky,
  auto-trigger-artig (`SkillSteerProcessor.activate`, `oneShot=false`,
  `runAction=false`) — kein eigener Action-Turn; am START-Point vor dem
  Prompt-Bau greift der Skill im selben Turn. Läuft mit gesetztem
  Re-Entranz-Marker (§6), die Activate-Sequenz bypasset das COMMAND-Gate.
- **`vance.guard.setTurnPrompt(text)`** (START): **ersetzt** den System-Prompt
  dieses Turns komplett — nicht additiv: Recipe-Prompt, Skill-Blöcke und
  Datums-Kontext sind für den Turn weg; was der Guard will (auch Skills, die
  er selbst aktiviert hat), muss er in den Text falten. **Ein Text pro Turn**
  (letzter Aufruf gewinnt), geräumt am nächsten echten User-Turn — setzt kein
  START-Guard, ist der Prompt **nicht manipuliert** (Default). Ein
  `_guard`-Folge-Turn (continueWith-Runde) erbt die Ersetzung: dieselbe
  Arbeitseinheit. Umgesetzt über einen `TurnContextHandler`
  (`GuardTurnContextHandler`): ephemere Request-Augmentierung vor **jedem**
  LLM-Request — die Ersetzung landet nie in History, Replay oder
  Kompaktierung. Engine-Abdeckung gratis, weil jeder START-Engine ihre
  Requests ohnehin durch die `TurnContextHandlerRegistry` schickt. Der
  Handler läuft **als letzter** (`@Order(LOWEST_PRECEDENCE)`): „ersetzt
  komplett" ist das letzte Wort — System-Nachrichten request-augmentierender
  Handler, die vorher liefen (Research-Pressure-Nudge), sind mit ersetzt.
  Ein Handler, der eine Ersetzung überleben müsste, bräuchte eine höhere
  Precedence und einen dokumentierten Grund; einen gibt es nicht.
- **`vance.guard.deny(reason)`** (COMMAND): verweigert den Command hart;
  Ergebnis ist `EngineCommandResult{outcome=ERROR, deniedByGuard=true}` mit
  dem Grund in der Message. Außerhalb des COMMAND-Points wirft die Aktion.
- **Client-Richtung:** `vance.process.notify(...)` / `progress(...)` — wie bisher.

### 4.3 COMMAND: Fail-closed, hart — und Sequence-Abort

Wenn ein COMMAND-Guard definiert ist und **failed** (Skript-Fehler, Timeout,
Skript nicht gefunden) **oder verweigert** (`deny`): der Command-Aufruf
failed hart. Für den Aufrufer ist veto/failed derselbe harte Fehler
(`deniedByGuard`), und die **Sequence-Loop stoppt**: `SkillCommandRunner`
bricht die restlichen Commands einer Skill-`activate:`/`deactivate:`-Sequenz
ab (die bestehende Best-Effort-Regel für reguläre Handler-Fehler bleibt —
gerade für `deactivate:`-Aufräum-Sequenzen; eine Guard-Verweigerung ist ein
bewusstes Veto, kein transienter Fehler).

Damit gilt „der Guard blockiert nie" **nur noch für STOP/START** (dort
Fail-open: Skript-Fehler ⇒ überspringen, Yield/Turn normal zulassen, WARN +
Metrik; eine bereits erfolgte Injektion bleibt gültig). Am COMMAND/TOOL-
Point *ist* Blockieren die Aufgabe — die Fail-Strategie ist eine **per-Point-
Regel**. (Das Original-Round-Cap-Statement des COMMAND-Points steht mit der
TOOL-Erweiterung in §2.3.)

### 4.4 Tool-Surface (alle Points, unverändert)

Ein Guard ist **Aufseher, kein Worker**:

- `allowTools: false` (Default) — **Supervisor-Surface**: `vance.llm`,
  `vance.documents`, `vance.process` (notify/progress/spawn) sind da;
  `vance.tools` ist auf `{process_spawn}` beschränkt.
- `allowTools: true` — die **volle Tool-Surface des Process**
  (`ThinkEngineService.newContext(process).tools()`), inkl. exec/file.

## 5. `vance.guard.*` — die Skript-Oberfläche

Nur in Guard-Runs vorhanden (sonst `null`). Vollständige Referenz in
[script-document-api.md](script-document-api.md) §7a.

**Kontext (read-only):** `guard.task` (erste User-Message; am START-Point: der
User-Input **dieses** Turns), `guard.output` (finaler Output; `''` am
START/COMMAND-Point), `guard.round` / `guard.maxRounds` (nur am Yield-Punkt
`guard.naturalStop`, **`guard.point`**
(`'start' | 'command' | 'tool' | 'stop' | 'terminate'`), **`guard.command`** (am
COMMAND-Point `{name, args}`, sonst `null`), **`guard.tool`** (am TOOL-Point
`{name, args}` — für `exec_run` liegt das Command in `args.command`;
sonst `null`).

**Aktionen:** `guard.continueWith(prompt)` → `boolean` (STOP/TERMINATE);
`guard.deny(reason)` (COMMAND/TOOL); `guard.activateSkill(name, args?)` → `boolean`
(jeder Point); `guard.setTurnPrompt(text)` (START — ersetzt den System-Prompt
des Turns komplett, ein Text pro Turn, Default: keine Manipulation).
Nicht verfügbare Aktionen werfen `ScriptHostException`.

**Scratch — „schon gefragt":** `guard.loopValues` (pro Process/Loop; wird am
echten User-Turn zurückgesetzt) und `guard.sessionValues` (pro Session;
überlebt den Reset), je ein Store mit `get()` / `get(key)` / `set(key,value)` /
`has(key)` / `remove(key)`. **Transient, in-memory, nicht persistent** —
geteilt über alle Points des Processes.

## 6. Re-Entranz: Der Guard bewacht sich nicht selbst

Für die Dauer jedes Guard-Skript-Laufs setzt der Service einen
**Re-Entranz-Marker** (InheritableThreadLocal — inheritable, weil GraalJS auf
einem Watchdog-Kind-Thread evaluiert; Host-Aktionen laufen dort). Das
COMMAND-Gate überspringt alles mit aktivem Marker:

- **LightLm-Calls des Skripts** — nie Gegenstand des Gates (keine Commands),
  und damit auch nie Selbstbewachung.
- **Commands, die das Skript feuert** — aktuell: die Activate-Sequenz einer
  Skill-Aktivierung aus `vance.guard.activateSkill`. Sonst feuern Guard-Skripte
  keine Engine-Commands (die Script-API hat keinen Command-Versand); sollte
  das entstehen, greift der Marker automatisch.
- **Gespawnte Child-Prozesse** sind *nicht* erfasst — ein Child ist ein neuer
  Process mit eigenem Recipe; dessen Guards laufen normal (gewollt).

## 7. Loop-Safety und `guardRounds`-Reset (STOP/TERMINATE, unverändert)

- **`guardRounds`-Cap** (int auf `ThinkProcessDocument`, atomar `$inc`
  **vor** der Injektion, persistent) gegen `maxRounds`.
- **Trigger-Match:** ein `stop`-Guard feuert nicht auf einem expliziten
  Terminate und umgekehrt; START/COMMAND-Guards werden an Yield-Punkten
  gar nicht erst konsultiert.
- **`resetIfUserTurn`** läuft am **Turn-Start** und setzt `guardRounds` auf 0
  zurück **und** löscht den Loop-Scratch, sobald der gedrainte Inbox echten
  User-Input trägt (`fromUser ≠ _guard`). Danach laufen die START-Guards.
  Damit startet jede neue User-Anfrage mit vollem Budget und sauberer Tafel;
  die guard-eigene Injektion füllt das Budget bewusst nicht nach.

## 8. Datenmodell (generisch auf `ThinkProcessDocument`)

- `guardRounds` (int) — Cap-Counter, atomar `$inc`, Reset via
  `resetGuardRounds`. Persistent.
- `guardScriptOverride` / `guardScriptBodyOverride` (nullable String) — der
  Runtime-Guard (STOP-Point).
- Loop-/Session-Scratch — **nicht** auf dem Document: in-memory im
  `ShootyGuardService` (bounded LRU, non-persistent).

## 9. Sichtbarkeit & Metriken

Firings und Denials werden geloggt und über `vance.guard.evaluations{outcome}`
gezählt (`fired` / `denied` / `passed` / `script_error` / `handler_error` — ein Command-Gate, das
am Skript- oder Handler-Fehler fail-closed verweigert, zählt `script_error`/`handler_error`). `passed`
besagt: **mindestens ein Guard lief und keiner schlug fehl** — ein
Skript-Fehler zählt `script_error`, nie zusätzlich `passed` (fail-open heißt
„die Engine läuft weiter", nicht „der Guard war einverstanden"). Ein
COMMAND-Denial sieht der Aufrufer als reguläre Command-Fehler-Response mit der
Denial-Message (`outcome=ERROR`), inklusive `//`-Client. Guard-Skripte können
zusätzlich `vance.process.notify(...)` / `progress(...)` senden.

## 10. Anker (Ist-Code)

- Service: `vance-brain/.../guard/ShootyGuardService.java` (`evaluate` /
  `runStartGuards` / `gateCommand` / `guardsOnTurnStart` = Reset + Start /
  `resetIfUserTurn` / Re-Entranz-Marker `inGuardRun`).
- Skript-Oberfläche: `vance-brain/.../script/VanceScriptApi.java`
  (`ScriptGuardApi` mit `point`/`command` + `ScriptGuardScratchApi`), Callback
  `GuardScriptHost` (`continueWith` / `deny` / `activateSkill` / `setTurnPrompt`).
- Turn-Prompt-Ersetzung: `vance-brain/.../guard/GuardTurnContextHandler.java`
  (`TurnContextHandler`, eingehängt in die `TurnContextHandlerRegistry` —
  Engine-Abdeckung ohne weiteres Wiring).
- Yield-Punkte: `vance-brain/.../frankie/FrankieEngine.java` (beide Stop-Pfade);
  `vance-brain/.../thinkengine/action/StructuredActionEngine.java`
  (`runCompletionGuard` + `guardsOnTurnStart`).
- Turn-Start (START): `ShootyGuardService.guardsOnTurnStart` (Reset + Start,
  an einer Stelle) — aufgerufen von `StructuredActionEngine.guardsOnTurnStart`
  (Arthur/Eddie), `Ford.runTurnFor` (Turn-Kopf) und
  `FrankieEngine.runTurn` (nach `drainPending`).
- COMMAND-Gate: `vance-brain/.../command/EngineCommandDispatcher.java`
  (`gate`, exempt: Verb `guard` + Re-Entranz);
  `EngineCommandResult.deniedByGuard`; Sequence-Abort in
  `vance-brain/.../skill/SkillCommandRunner.java`.
- Recipe-Block: `guard:`-Liste → `ResolvedRecipe.guards` (sealed:
  `ScriptGuard` | `HandlerGuard` + `GuardPoint`).
- Handler-SPI: `vance-brain/.../guard/handler/` — `GuardHandler` (Hooks +
  `name()`), `GuardContext` (Java-Pendant zu `vance.guard.*`),
  `GuardHandlerRegistry` (Boot-Fail bei doppelten Namen), `GuardToolCall`;
  Defaults `FenceCheckHandler` (`fence-check`), `ExecCheckHandler`
  (`exec-check`) und `ExecDangerHandler` (`exec-danger`, TOOL-Point).
- TOOL-Gate: `vance-brain/.../tools/ToolGuardGate.java` (Scope-Regel + Process-
  Lookup, fail-closed auch im Glue-Pfad) aufgerufen aus
  `vance-brain/.../tools/ToolDispatcher.java` (`invoke`, vor Permission-Enforce);
  Guard-Logik `ShootyGuardService.gateTool`.
- Runtime-Command: `vance-brain/.../command/GuardCommandHandler.java`.
- Bundled reusable Guard: `vance-defaults/_vance/guards/llm-judge.js`.
- Autoren-Manual: `vance-defaults/_vance/manuals/completion-guards.md`
  (`manual_read('completion-guards')`).
- Design-Historie: planning/archive/shooty.md +
  [planning/archive/completion-guard.md](../../planning/archive/completion-guard.md).
