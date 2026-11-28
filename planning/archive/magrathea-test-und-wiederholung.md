# Magrathea — Test und Wiederholung (Flow-Control, v2)

Entscheidung 2026-11-04: Wiederholen und Testen gehört in die Run-Sicht als Teil der
Ablaufsteuerung, nicht als Nebenwerkzeug. **Kommt erst in einer v2 und wird separat geplant**;
hier der bisherige Stand als Ausgangspunkt. Herkunft: Abschnitt in
`planning/archive/magrathea-praxistauglichkeit.md` (Prüfung von Magrathea gegen n8n/Langdock). Gelesen: `MagratheaWorkflowService`
(Control-Abschnitt), `RunAction`, `runs-view.md`, `planning/archive/runs-view.md`. Nichts
gebaut, die Knöpfe in der UI nicht ausprobiert.

## 1. Bestand

Run-Ebene ist solide gebaut, nicht „vermutlich schlecht":
- `pauseRun` / `resumeRun` / `stopRun` / `failStalledRun`, serialisiert über die
  Projekt-Lane, mit bewusster Schreibreihenfolge (Status zuerst bzw. Tasks zuerst, damit
  ein Absturz dazwischen einen heilbaren Zustand hinterlässt), idempotent, `stop` kaskadiert
  in Sub-Runs und räumt Gates, Timer und Agent-Prozesse ab; Shell/Script laufen aus
  (`STOPPING`). `MagratheaRunControlTest` deckt die Reihenfolge ab.
- `RunAction` ist ein geschlossenes Vokabular aus drei Verben (`PAUSE`, `RESUME`, `STOP`);
  `allowedActions` leitet die Quelle aus dem Zustand ab, die UI rendert nur die Menge.
- Der REST-Weg `POST /runs/{runId}/actions/{action}` kennt nur das Verb, keine Parameter.

**Entworfen, nicht gebaut:** `abort task` (Task-Ebene: laufenden Task mit erzwungenem
Outcome beenden, der Lauf geht seinen eigenen `catch:`-Weg), im Archiv-Plan
`runs-view.md` §5.6. Im Code habe ich dafür keinen Aufruf gefunden. Die Maschinerie
(`publishFailure` → `TaskCompletedEvent`) existiert; es fehlt der Aufruf von außen und
`allowedActions` pro Task. Ob der dort geforderte Timeout auf den async-Pfaden
(`agent_task`, `workflow_task`) inzwischen durchgesetzt wird (§5.7 des Plans), habe ich
nicht geprüft; `abandonTimedOutSubProcess` und `MagratheaTimeoutScheduler` deuten darauf.

## 2. Was fehlt

| Verb | Bedeutung | Bemerkung |
|---|---|---|
| `rerun` | Lauf mit denselben Parametern neu starten | Parameter stehen im `StartRecord`. Entscheidung: gegen den **Snapshot** oder die **aktuelle Definition**? Beides anbieten, Default Snapshot (reproduzierbar), „mit aktueller Version" ausdrücklich |
| `retry from <state>` | ab einem Zustand fortsetzen (typisch: ab dem gescheiterten) | Variablen bis dort aus dem Journal wiederherstellen |
| `abort task` | siehe 1 | Task-Ebene |
| `skip task` | Schritt überspringen mit gewähltem Outcome und optionalem Wert | wie `abort task`, aber nicht als Fehler |
| `pause before <state>` | Haltepunkt: Lauf pausiert beim Eintritt in einen State | baut auf `pause`/`resume` auf |
| Testlauf | Lauf mit Stubs statt Seiteneffekten | siehe §4 |

## 3. Wiederholen: neuer Lauf statt Wiederöffnen

`runs-view.md` §5.1 definiert `stop` als „nicht fortsetzbar, Aufzeichnung bleibt", und das
Journal ist append-only mit Frozen Snapshot. Ein beendeter Lauf wird deshalb **nicht
wiederöffnet**. Wiederholen erzeugt einen **neuen Lauf**, der auf den alten zeigt
(Zeiger wie bei Sub-Runs, `parentMagratheaProcessId`/`parentState`, oder ein eigenes
`restartOf`), mit den wiederhergestellten Variablen und dem Startzustand `<state>`. Damit
bleibt das Audit-Prinzip erhalten, die Run-Liste zeigt die Kette, und `allowedActions` des
alten Laufs bleibt leer.

Zu beachten:
- **Seiteneffekte:** Ein wiederholtes `tool_task` sendet die Slack-Nachricht erneut. Die
  `labels` am `ToolSpec` (`read-only`/`write`) erlauben eine Warnung vor dem Start („ab
  hier laufen N Schreib-Schritte erneut").
- **Gates:** Neue Inbox-Items entstehen; alte bleiben beim alten Lauf.
- **Timer:** Zeitpunkte sind relativ zum Eintritt, werden neu berechnet.
- **Identität:** Der neue Lauf gehört dem, der wiederholt (JWT-Benutzer), nicht
  automatisch dem alten `startedBy`. Hängt an dem Permission-Nebenbefund (`magrathea-praxistauglichkeit.md` §10).
- **Berechtigung:** wie `pause`/`stop` Projekt-WRITE.

## 4. Testen — später (Entscheidung 2026-11-04: erst Debug mit echten Aufrufen)

Fokus von v2 ist der **Debug-Modus mit echten Aufrufen** (§5a). Alles Folgende ist
zurückgestellt und nur als Ideenspeicher festgehalten. Vergleich mit n8n (Doku, nachgeschlagen):
n8n hat **keinen** Trockenlauf mit Seiteneffekt-Schutz. Es testet mit gepinnten Daten
(Ausgabe eines Knotens einfrieren, wird bei Produktionsläufen ignoriert), Teilausführung
(„Execute step"), „Debug in editor" / „Copy to editor" (Daten einer früheren Ausführung in
den Editor laden; beim Kopieren einer erfolgreichen Ausführung laufen alle Folgeknoten
**echt**) und Wiederholen („mit Original-Workflow" oder „mit gespeicherter Version", setzt am
gescheiterten Knoten fort, neue Ausführung, Warnung vor doppelter Wirkung).

- **Record/Replay („Pinning"):** Die Aufnahme existiert schon (Journal, `TaskResultRecord`
  mit Ausgabe und Dauer). Abspielen hieße: ein neuer Lauf bekommt gepinnte States mit
  Ausgaben (aus einem früheren Lauf oder von Hand), die Engine schreibt vor dem Ausführen
  ein `TaskResultRecord` mit `replayed: true` und der Ausgabe, `storeAs` greift wie
  gewohnt, nicht gepinnte States laufen live. Offen: Zuordnung bei Schleifen (State-Name
  plus Nummer des Eintritts; `readSteps` hält heute nur das letzte Ergebnis pro State),
  Warnung bei geänderter Definition, Gates/Timer (gespeicherte Entscheidung statt
  Inbox-Eintrag, Timer wartet nicht), Kennzeichnung `replayedFrom` in Journal und Run-Sicht.
- **Trockenlauf / Wirkungs-Wächter:** in seiner kleinsten verlässlichen Form als „Simulate“ umgesetzt, siehe §5c.
  Der Rest der Idee (nur Idee, nicht geplant): Schreib- oder unbekannte
  Tools würden im Dispatcher abgefangen und als „hätte aufgerufen: …" notiert. Risiko:
  falsche Sicherheit, weil das `read-only`-Label nicht vollständig ist (grob 135 Treffer bei
  etwa 358 Tool-Klassen, ungeprüft) und Shell/Script nicht prüfbar sind. Im Zweifel gilt
  „Schreiben". Wenn überhaupt, erst nach Record/Replay.
- Eine Test-/Debug-Markierung im `StartRecord`, damit Liste und Metriken solche Läufe
  getrennt zeigen (gehört zum Debug-Modus, §5a).

## 5. Umsetzungsrahmen

- `RunAction` um die neuen Verben erweitern. Die Zustandsableitung bleibt bei der Quelle,
  die UI rendert aus `allowedActions` (heute pro Lauf; `abort task`/`skip task`/
  `retry from` brauchen die Menge **pro Schritt**, also ein Feld an `RunStepDto`).
- Der Action-Endpoint braucht Parameter (`state`, Definitionsquelle, gepinnte Werte): ein
  Request-Body statt nur Verb im Pfad. Antwort bleibt der frisch gelesene Zustand; bei
  `rerun`/`retry from` zusätzlich die Id des neuen Laufs.
- Tests nach dem Muster von `MagratheaRunControlTest` (Reihenfolge der Journal-/Task-
  Operationen, Idempotenz).

## 5a. Debug-Modus — erster Schnitt (Entscheidung 2026-11-04)

Ein Lauf kann im **Debug-Modus** laufen: Er hält beim Eintritt in einen State an, und man
geht in der Run-Sicht Schritt für Schritt weiter. Das ist der kleinste in sich geschlossene
Anfang von v2 und baut auf der vorhandenen Pause-/Resume-Mechanik auf.

**Wo das Flag lebt**
- **Zuerst beim Start (pro Lauf):** Feld im `StartRecord` und im Start-Request
  (`MagratheaStartRequest`, Cortex-Start, Agent-Tool). Normale Läufe und Trigger bleiben
  unberührt; ein Debug-Lauf ist eine Eigenschaft dieses einen Laufs.
- **Später zusätzlich im Workflow-Dokument:** Für Fälle, die sich nicht von Hand starten
  lassen (Webhook, Event, Cron), kann das Dokument ein `debug`-Flag tragen. Es wirkt dann
  bei **jedem** Start, auch bei Triggern. Dafür vorher klären: Ein unbeaufsichtigter Lauf
  hält am ersten State an und wartet; es braucht eine Benachrichtigung an den Eigentümer
  (`MagratheaOwnerNotifier` existiert) und die Grenze `maxWallclockSeconds` als Notnagel.
  Das Flag steht im eingefrorenen Snapshot, ist also am Lauf erkennbar; und es ist eine
  Änderung am Dokument, die man vor dem Produktiveinsatz zurücknehmen muss.
  Alternative für Trigger-Läufe ohne Dokumentänderung: `rerun` mit Debug (§2).

**Mechanik**
- Beim Eintritt in einen State schreibt die Engine vor dem Ausführen den Zustand `PAUSED`
  (Grund: „debug: vor `<state>`"). Die Reihenfolge der Aufzeichnung folgt dem Muster von
  `pauseRun`/`resumeRun` (Status zuerst, damit ein Absturz einen heilbaren Zustand lässt).
- Neues Verb `STEP` im geschlossenen `RunAction`-Vokabular: genau einen State ausführen,
  danach wieder anhalten. `RESUME` läuft bis zum Ende (oder bis zum nächsten Haltepunkt,
  siehe Haltepunkte in §2). `STOP` gilt wie bisher.
- Die Run-Sicht zeigt „angehalten vor `<state>`" mit den Variablen bis dahin und den Knöpfen
  Schritt und Weiter; sie rendert sie aus `allowedActions`.
- Aus der Cortex-Flow-Ansicht führt der Link nach `runs.html` direkt zum Lauf.
- Haltepunkte pro State (`pause before <state>`) sind dieselbe Mechanik mit einer Liste statt
  „alle States".

**Zu beachten**
- Debug ist **kein Trockenlauf**: Tool-, Shell- und Script-Schritte laufen echt. Der
  Start-Dialog sagt das.
- Voraussetzung aus v1: Ausgabe und Dauer pro Schritt in der Run-Sicht
  (`magrathea-praxistauglichkeit.md` §3.2); sonst hält man an und sieht nicht, was der letzte
  Schritt geliefert hat.
- Berechtigung wie Start (Projekt-WRITE); das Flag erweitert keine Rechte.
- Nicht geprüft: der Cortex-Start-Code (Pfad-basierter Start, `workflows.md` §8.7) und ob
  der Start-Request das Feld ohne Weiteres aufnimmt.

## 5b. Haltepunkte — konkretisiert und umgesetzt (2026-11-05)

Haltepunkte sind Debug mit einer **Liste** statt „alle States“. Entscheidungen:

| Frage | Entscheidung | Grund |
|---|---|---|
| Verhältnis zu `debug` | zwei **unabhängige** Wege, kombinierbar: `debug` = Schrittmodus, `breakpoints` = nur diese States | Ein Lauf soll frei bis zu einer Stelle laufen können; Schrittmodus und Haltepunkt sind verschiedene Fragen |
| Was macht `RESUME` | beendet den Schrittmodus, Haltepunkte bleiben: der Lauf geht bis zum nächsten Haltepunkt oder zum Ende | sonst wäre „weiter bis dort“ nicht ausdrückbar |
| Was macht `STEP` | führt den State aus und hält vor dem **nächsten** an, auch wenn der kein Haltepunkt ist | Schritt heißt Schritt; schaltet den Schrittmodus wieder ein |
| Wo gesetzt | im Formular „Neuer Lauf“ (Plan zeichnen, State anklicken) **und** im laufenden Lauf (Plan im Detail, State anklicken) | Man weiß vor dem Start oft nicht, wo es hakt, und will es im Lauf nachziehen |
| Datenmodell | `StartRecord.breakpoints` (Start-Menge) + `BreakpointsRecord` (ganze Menge, der letzte gewinnt); `DebugRecord` bleibt der Schrittmodus | Journal ist die Wahrheit; ein Record je Frage, nichts mitschleppen |
| Welche Läufe | nur **debuggbar** gestartete (Schrittmodus oder mindestens ein Haltepunkt) | Ein gewöhnlicher Lauf liest an seinen Übergängen nichts Zusätzliches (per Test abgesichert) |
| Ungültiger Name | `400`; beim Start startet nichts, beim Ändern wird nichts geschrieben | Ein Haltepunkt auf einen nicht vorhandenen State würde still nie greifen |
| Ändern im Halt | gilt für States, die der Lauf **ab jetzt** betritt; steht er schon vor einem State, bleibt er dort | Der Halt ist eine Tatsache, kein Haltepunkt |
| Beendet | Haltepunkte nicht mehr änderbar (kein Zustand mehr vor dem Lauf) | – |
| Aktion oder eigener Endpunkt | `PUT /runs/{id}/breakpoints` mit der **ganzen** Menge | `RunAction` ist ein geschlossenes Verb-Vokabular ohne Parameter; „Menge, wie sie jetzt sein soll“ macht die Oberfläche idempotent |

Offen (bewusst nicht in diesem Schnitt): Haltepunkte aus WebSocket und Agent-Tool; für Unterläufe; „bedingte“
Haltepunkte (Ausdruck über `#state`); ein Haltepunkt auf einem State, der in einer Schleife mehrfach
betreten wird, hält jedes Mal.

## 5c. Simulieren — ein Ergebnis hineinschicken statt auszuführen (2026-11-05)

Aus dem Vergleich mit n8n (siehe §4): Dort friert man die Ausgabe eines Knotens ein, damit er nicht läuft. Hier
ist es der gleiche Gedanke an der Stelle, an der ein Debug-Lauf ohnehin steht: **vor dem State** kann man statt
**Step** (ausführen) **Simulate** wählen — der Task läuft nicht, der Lauf bekommt ein vom Leser angegebenes
Ergebnis und geht weiter, als hätte der Task es geliefert. Das ist der Wirkungs-Wächter aus §4 in seiner kleinsten
verlässlichen Form: kein Raten, welches Tool Schreibzugriffe hat, sondern der Leser entscheidet pro Schritt.

| Frage | Entscheidung | Grund |
|---|---|---|
| Wo | nur im **Halt** eines debuggbaren Laufs, vor einem simulierbaren State | dort steht der Task `HELD`, nichts hat begonnen |
| Welche Typen | `tool_task`, `shell_task`, `script_task`, `agent_task`, `gate_task`, `timer_task`, `workflow_task`. **Nicht** `condition_task` (rein, es hat keine Wirkung, die man ersetzen müsste) und nicht `terminal` | Simulieren heißt: eine Wirkung durch ein angenommenes Ergebnis ersetzen |
| Was wird angegeben | **Outcome** (Auswahl aus dem, was der State im Plan kennt: die Schlüssel von `on:` und die Fehlerarten von `catch:`) und eine optionale **Ausgabe** (JSON oder Text) und bei einem Fehler eine Meldung | Ein Outcome ohne Weg im Plan würde den Lauf mit „no transition“ scheitern lassen; deshalb wird es abgelehnt (400), nicht still angenommen |
| Danach | wie **Step**: der Schrittmodus ist an, der Lauf hält vor dem nächsten State | „Simulate“ ist ein Step, der nicht ausführt; dieselbe mentale Regel |
| Journal | `TaskStartedRecord` + `TaskResultRecord(simulated: true)`; `storeAs`, Zähler und Übergänge laufen wie gewohnt | Das Ergebnis ist ein Ergebnis wie jedes andere, nur gekennzeichnet; so steht in Schrittliste und Plan „simuliert“ |
| Retry | ein simuliertes Fehler-Outcome löst den `retry:`-Block **nicht** aus | Der Retry würde den Task wirklich ausführen — das Gegenteil von Simulieren |
| Gate | kein Inbox-Eintrag; die Antwort ist die simulierte | – |
| Timer | `fired` sofort, ohne zu warten | – |
| Agent | kein Prozess, keine LLM-Kosten; bei `decide:`/`score:` wählt man das Outcome aus den Optionen | – |
| API | `POST /runs/{id}/simulate?projectId=` mit `{ outcome, output?, errorMessage? }`; Project WRITE. Kein `RunAction`, weil Verben keine Parameter kennen. `RunDetailDto.simulation` (`state`, `kind`, `outcomes`) ist vorhanden, wenn simuliert werden kann | Die Oberfläche baut ihr Formular aus dem, was der Server anbietet |

Umgesetzt am 2026-11-05 und im Browser getestet. Beim Bauen zeigte sich: `Map.copyOf` im Loader hatte auch die
Reihenfolge von `on:` und `catch:` verworfen (die Auswahl der Outcomes wäre zufällig sortiert gewesen); beide
behalten jetzt ihre deklarierte Reihenfolge.

Bewusst **nicht** in diesem Schnitt: ein Lauf-weiter Modus „alle Tool-Schritte simulieren“ (braucht Vorgaben pro
Tool; baut auf diesem Schritt auf); automatisch vorgeschlagene Ausgaben (kommen mit `ToolSpec.outputSchema`, Strang
„Magrathea-Fähigkeiten“); Simulieren eines Schritts ohne Halt (dafür Haltepunkt davorsetzen).

## 5d. `abort task` und `skip task` — konkretisiert und umgesetzt (2026-11-05)

**Umgesetzt, mit Abweichungen vom Entwurf unten:** `abort` ist das Verb `RunAction.ABORT` (kein eigener Endpunkt — es braucht keinen Parameter, es trifft den Task, auf den der Lauf wartet), `allowedActions` bietet es nur an, solange ein lösbarer Griff existiert. Ein `aborted`-Feld am Journal gibt es nicht: das Outcome `cancelled` kennzeichnet den Abbruch. `skip` ist **Simulate ohne Debug-Voraussetzung** (kein eigener Endpunkt, kein `RunStepDto.actions`). Beschrieben in `workflows.md` §8.11. Tests: `MagratheaDebugModeTest`, `MagratheaRunSourceTest`, E2E `MagratheaDebugE2ETest`.

Beide wirken auf **einen Task**, nicht auf den Lauf, und beide gehen am Ende durch denselben Weg wie ein echtes
Ergebnis (`TaskCompletedEvent` → `handleCompletion`), damit `storeAs`, Zähler, `catch:` und Übergänge nicht
doppelt gebaut werden.

| Frage | Vorschlag | Grund |
|---|---|---|
| Abgrenzung | **`abort task`**: der Task läuft gerade (`CLAIMED`) und wird mit Fehlerart `CANCELLED` beendet; der Lauf geht seinen `catch:`-Weg (oder scheitert, wenn es keinen gibt). **`skip task`**: der Task wird **nicht ausgeführt** (er steht `HELD` oder `PENDING`) und bekommt ein gewähltes Outcome plus optionale Ausgabe — im Debug-Halt ist das genau **Simulate** (§5c) | Zwei verschiedene Lagen: etwas läuft und hängt, oder etwas soll gar nicht erst laufen |
| `skip` ohne Debug-Halt | nur für `PENDING`/`HELD`-Tasks eines **pausierten** Laufs (`PAUSED` ohne Debug), nicht für einen laufenden; gleiche Maschinerie wie `simulateRun`, ohne die Debug-Voraussetzung | Ein Lauf, der gerade zieht, würde dem Skip davonlaufen; pausieren ist der ehrliche Weg |
| Was lässt sich abbrechen | alles, was `unwind` (Stop, §1) mit **einem Aufruf** beenden kann: Gate (Item verwerfen), Agent (Prozess schließen), Sub-Run (stoppen, auch For-Each-Element), Timer (Zeile löschen). **Nicht** `shell_task`/`script_task` mitten im Lauf: dort gibt es keinen Griff, `abort` wird für sie nicht angeboten | Ehrlich bleiben: ein Knopf, der nur den Status ändert und den Prozess weiterlaufen lässt, ist schlimmer als keiner. Shell/Script auszulaufen ist der heutige Stand von `STOP` |
| Outcome | immer Fehlerart `CANCELLED` (existiert im Enum). `retry:` greift **nicht** für `CANCELLED` (wie bei simulierten Fehlern): abgebrochen heißt „nicht nochmal" | Sonst startet der Retry den Task sofort neu — das Gegenteil von Abbrechen |
| Wirkung auf For-Each | Abbruch eines **Elements** = das Element scheitert mit `CANCELLED`; `onItemError` entscheidet (`continue` macht beim nächsten weiter, `fail` beendet den State). Abbruch des For-Each-**States** stoppt das laufende Element und startet keine weiteren | Folgt aus dem bestehenden Element-Mechanismus, keine Sonderregel |
| Per Schritt angeboten | neues Feld `RunStepDto.actions` (Menge `ABORT`/`SKIP`), abgeleitet vom Task-Zustand durch die Quelle; die UI rendert nur die Menge (wie `allowedActions`). Nur der **aktuelle** Schritt hat welche | Die Entscheidung bleibt bei der Quelle |
| API | `POST /runs/{id}/steps/{state}/abort` und `/skip` (Body bei `skip`: `{ outcome, output?, errorMessage? }` wie Simulate); Project WRITE; Aktion, die der Schritt nicht anbietet = geloggtes No-op (Snapshot-Regel) | Verben ohne Parameter bleiben `RunAction`; alles mit Parametern bekommt einen eigenen Endpunkt, wie `breakpoints` und `simulate` |
| Journal | `TaskResultRecord` mit `aborted: true` bzw. dem vorhandenen `simulated: true`; Schrittliste zeigt „abgebrochen" | Kennzeichnen statt verstecken |

Offen: ob ein abgebrochener Agent-Task seine **Teilergebnisse** (Notizen im Process) behält — der Prozess wird
wie bei Stop geschlossen, sein Verlauf bleibt am Prozess.

## 5e. `rerun` und `retry from <state>` — konkretisiert und umgesetzt (2026-11-05)

**Umgesetzt, mit Abweichungen vom Entwurf unten:** ein Endpunkt `POST /runs/{id}/restart` (`fromState` leer = rerun); **nur Snapshot** (die Wahl „aktuelle Version“ entfällt, Entscheidung 2026-11-05: das Einfachste); die Seiteneffekt-Warnung ist ein fester Hinweis an der Karte „Run again“, nicht pro Schritt berechnet; `RunDetailDto.restartableStates` statt eines Felds pro Schritt. Beschrieben in `workflows.md` §8.11. Tests: `MagratheaRestartTest`, E2E `MagratheaDebugE2ETest`.

Beide erzeugen einen **neuen verknüpften Lauf** (§3); der alte bleibt unverändert, auch sein `allowedActions`.

| Frage | Vorschlag | Grund |
|---|---|---|
| Verknüpfung | neues Feld `StartRecord.restartOf` (Run-Id des alten) und `restartFrom` (State, bei `rerun` leer) — **nicht** `parentMagratheaProcessId` | Der Parent-Zeiger heißt „wartet auf mich" (Stop kaskadiert, Completion-Listener, Kinder-Karte); ein Neustart wartet auf niemanden. Eigene Felder, eigene Anzeige „Wiederholung von …" |
| `rerun` | neuer Lauf mit den **Parametern aus dem `StartRecord`** des alten, ab Start-State. Definition: **Snapshot** (Default, reproduzierbar) oder **aktuelle Version** (ausdrücklich gewählt) | Wie n8n „mit Original-Workflow" / „mit gespeicherter Version" |
| `retry from <state>` | neuer Lauf, der in `<state>` beginnt, mit den **Variablen, wie sie beim letzten Eintritt in `<state>` waren**: das Journal wird bis zu diesem `StateEnteredRecord` abgespielt (`VarRecord`s, auch Zähler), nicht der Endstand | Der Endstand enthält Werte aus Schritten, die nach `<state>` liefen; wiederholt würden sie überschrieben, bis dahin aber falsche Eingaben sein |
| Welche States | jeder State, der im alten Lauf **betreten wurde** (nicht ein nie erreichter) und kein `terminal`; der gescheiterte ist der Vorschlag der UI | Ohne Eintritt gibt es keinen Variablenstand, den man wiederherstellen könnte |
| Definition bei `retry from` | **nur Snapshot**, wenn der State im Snapshot besteht; „aktuelle Version" nur, wenn die Variablen noch zu ihr passen — das prüft niemand, deshalb **kein** Angebot in v1 | Eine geänderte Definition mit alten Variablen ist ein Fehler, der erst spät auffällt |
| Debug | beide Verben nehmen `debug`/`breakpoints` wie der Start: **„Wiederholen im Debugger"** ist der Weg, einen Trigger-Lauf (Webhook/Cron) ohne Dokumentänderung anzusehen (löst §5a-Frage) | – |
| Seiteneffekte | Warnung vor dem Start, abgeleitet aus den Schritten ab `<state>` im **Snapshot**: Tool-Labels `write`, Shell, Script, Agent (unbekannt = Schreiben); die UI zeigt „ab hier laufen N Schritte mit möglicher Wirkung erneut" und verlangt Bestätigung | Aus §3: ein wiederholtes `tool_task` sendet die Slack-Nachricht erneut |
| Gates, Timer, Agenten | neu: neue Inbox-Items, Timer ab Eintritt, neue Prozesse. Alte bleiben beim alten Lauf | §3 |
| Identität | der neue Lauf gehört dem **Wiederholenden** (JWT), `startedBy` wird er, nicht der alte; läuft im Rahmen seiner Rechte | §3; hängt am Permission-Nebenbefund (`magrathea-praxistauglichkeit.md` §10) |
| Welche Läufe | beendete (`DONE`, `FAILED`, `TERMINATED`) für beides; ein **laufender** Lauf wird nicht wiederholt (erst Stop) | Zwei gleichzeitige Läufe mit denselben Seiteneffekten sind selten gewollt |
| Parent/Kind | wiederholt man einen **Sub-Lauf** (Element), entsteht ein eigenständiger Lauf ohne Parent; der alte Parent erfährt nichts | Ein Parent wartet auf genau einen Sub-Lauf je State; einen zweiten einzuhängen wäre ein Umbau am Completion-Listener |
| API | `POST /runs/{id}/rerun` und `/retry-from` mit Body `{ state?, definition: snapshot|current, debug?, breakpoints? }`; Antwort `{ runId }` (Id des neuen Laufs) — die UI springt dorthin; Project WRITE | Eigene Endpunkte, weil Parameter und eine neue Run-Id als Antwort |
| Journal | `StartRecord.restartOf/restartFrom`; die wiederhergestellten Variablen als `VarRecord`s **vor** dem ersten `StateEnteredRecord`, damit Projektion und Run-Sicht sie wie gewohnt lesen | Kein Sonderpfad im Projector |
| Baustein | `startResolved` bekommt Start-State und Anfangs-Variablen (heute fest `workflow.startState()` und leer); sonst nichts am Start-Pfad ändern | kleinster Eingriff |

Offen: die Variablen-Wiederherstellung bei **Schleifen** (State wurde mehrfach betreten): Vorschlag „letzter Eintritt",
Auswahl eines früheren Eintritts erst später. Und: wie lange ein Journal für das Abspielen verfügbar ist (Aufbewahrung
der Läufe ist heute nicht begrenzt; sollte das kommen, muss `retry from` den Fehler benennen statt zu scheitern).

## 6. Reihenfolge

1. **Pro-Schritt-Daten in der Run-Sicht** (`magrathea-praxistauglichkeit.md` §3.2):
   Ausgabe, Dauer, Zeitpunkt, Task-Typ. Voraussetzung, damit man beim Anhalten sieht, was
   passiert ist.
2. **Debug-Modus beim Start** (§5a): Flag im `StartRecord` und Start-Request, Anhalten
   beim Eintritt in jeden State, Verb `STEP`, Run-Sicht mit „angehalten vor `<state>`".
   Aufrufe sind echt.
3. ~~**Haltepunkte pro State**~~ — umgesetzt, siehe §5b.
4. ~~`abort task` / `skip task`~~ — umgesetzt, siehe §5d.
5. ~~`rerun` und `retry from <state>`~~ — umgesetzt, siehe §5e (auch Debug-Rerun für Trigger-Läufe).
6. Debug-Flag im Workflow-Dokument (§5a, Benachrichtigung vorher klären).
7. Record/Replay (§4), Trockenlauf nur als Idee.
