# Magrathea — for-each als Schleife im selben Workflow

Stand 2026-11-06. Entwurf, nichts gebaut. Auslöser: Der Workflow-Editor
(`planning/archive/workflow-editor.md`) und der Poll-Trigger des Service-Katalogs
(`planning/integrations-catalog-trigger.md` §8) stoßen auf dieselbe Einschränkung: Ein for-each ist heute
ein `workflow_task` mit `items:` (`workflows.md` §3.7a) — der Körper der Schleife muss ein **eigenes Workflow-Dokument**
sein, ein Sub-Run pro Element. Wer eine Liste verarbeiten will, baut zwei Dokumente. Das ist für Nutzer ein Fragment, das
sie nicht wollen; für den Poll-Trigger ist es der Grund, dass ein generierter Hilfs-Workflow nötig ist (drei Dokumente,
die zusammenpassen müssen).

## 1. Ziel

```
for each message in ${state.polled.items}
    do  <States des Workflows>
done
```

Die Schleife ist ein State **im selben Workflow**; ihr Körper sind gewöhnliche States desselben Dokuments, im Editor als
Pfad sichtbar. Ein `condition_task` verzweigt auch nicht in einen anderen Workflow, sondern in einen Pfad.

## 2. Beobachtung: die Engine kann Schleifen schon

Magrathea ist journal-getrieben (`MagratheaStateProjector`): der aktuelle State ist der letzte `StateEnteredRecord`,
die Variablen sind die Wiedergabe der `VarRecord`s. Eine Rückkante (`on: success: <früherer State>`) ist heute schon
erlaubt; §2.2a (`enterCounter`/`resetCounters`) beschreibt, wie man sie begrenzt. Die Run-Sicht zählt Eintritte je State
(`×3`). Ein Inline-for-each ist damit **keine neue Ausführungsart**, sondern eine Schleife mit eingebautem Zähler und
Elementzugriff: dieselben Rückkanten, dieselben Records, nur ohne dass der Autor Liste, Index und Abbruch von Hand baut.

## 3. Entwurf

### 3.1 Der State

```yaml
handle_all:
  type: for_each_task
  items: "${state.polled.items}"     # Liste; ein reiner Platzhalter behält seinen Typ (wie bei workflow_task)
  as: message                        # Name des Elements, Default item
  maxItems: 100                      # Default 100, harte Grenze 1000
  collect: "${state.reply}"          # optional: was aus einem Durchlauf in die Ergebnisliste kommt
  storeAs: handled                   # Liste der gesammelten Werte (nur mit collect)
  on:
    each: handle                     # State des Körpers — für jedes Element
    done: report                     # nach dem letzten Element (auch bei leerer Liste)

handle:
  type: agent_task
  …
  on:
    success: handle_all              # Rückkante = nächstes Element
```

- **`each` und `done` sind gewöhnliche Outcomes** in `on:`. Der Resolver bleibt unverändert, der Loader prüft die Ziele
  wie bei jedem State, `catch:` und `retry:` gelten wie überall. Eine Rückkante ist eine normale Kante auf den
  for-each-State.
- **Ein Element = ein Durchlauf des Körpers.** Der Körper sind alle States, die von `each` aus erreichbar sind, ohne den
  for-each-State zu durchlaufen (statisch berechnet; wird auch der Editor zum Zeichnen des Rahmens nutzen).
- **Elementzugriff:** vor jedem Durchlauf schreibt der State `${state.<as>}`, `${state.index}` (ab 0) und `${state.count}`
  als gewöhnliche Variablen (`VarRecord`). Sie bleiben nach der Schleife stehen; ein eigener Gültigkeitsbereich ist nicht
  Teil von v1.
- **Fehler:** keine eigene `onItemError`-Option. Ein Fehler im Körper wird dort mit `catch:` gefangen — und eine
  `catch:`-Kante zurück auf den for-each-State heißt „nächstes Element“, ein `catch:` auf einen anderen State „Schleife
  verlassen“. Wie im Rest der Engine gilt: was nicht geroutet ist, beendet den Lauf mit `failure`.
- **Ergebnisse:** `collect:` wird beim Wiedereintritt (Rückkante) ausgewertet und an die Liste angehängt; am Ende bekommt
  `storeAs:` die Liste. Ohne `collect:` entsteht keine Liste.
- **Leere Liste:** sofort `done`. **Keine Liste oder mehr als `maxItems`:** der State endet mit `failure`, ohne dass ein
  Körper läuft (wie §3.7a).
- **Reihenfolge:** nacheinander. Parallelität ist, wie bei `workflow_task`, nicht Teil von v1.

### 3.2 Der Schleifenzustand

Eine Variable `__loop.<state>` (`VarRecord`) hält `{items, index, results}` — im Journal, nichts hängt an einem Pod.
Beim Eintritt in den for-each-State entscheidet der Executor:

| Eintritt von | Bedeutung | Wirkung |
|---|---|---|
| einem State **des Körpers** (Rückkante) | nächstes Element | `collect:` auswerten, Index +1 |
| von **außerhalb** | frischer Start | Liste auswerten, Zustand neu anlegen, Index 0 |

„Von einem State des Körpers“ ergibt sich aus dem **vorherigen** `StateEnteredRecord` und der statischen Körpermenge.
Damit ist ein Ausstieg aus dem Körper über eine `catch:`/`on:`-Kante auf einen fremden State ein ordentliches `break`: kommt
der Lauf später von außen wieder, beginnt er frisch, statt eine halbe Schleife fortzusetzen. Verschachtelte Schleifen
haben je einen eigenen Zustand.

### 3.3 Neu im Code

- `MagratheaTaskType.FOR_EACH_TASK` (vance-api, TS-Typ wird mit generiert).
- Loader (`MagratheaWorkflowLoader`): `items`, `as`, `maxItems`, `collect` einlesen; prüfen, dass `on:` die Outcomes `each`
  und `done` enthält und sonst nichts Unbekanntes verlangt; Körpermenge berechnen und ablehnen, wenn der Körper den
  for-each-State nie wieder erreicht (eine Schleife ohne Rückkante läuft nur einmal — Warnung statt Fehler, ein
  Einmal-Durchlauf ist legitim).
- `ForEachTaskExecutor` (synchron, wie `ConditionTaskExecutor`; liefert `each` oder `done`), eine Hilfsklasse für den
  Schleifenzustand, typisierte Substitution von `items` (vorhanden: `MagratheaSubstitutor`).
- `WorkflowKindHandler` und `kind_validate` ziehen automatisch mit, weil sie denselben Parser nutzen.
- Simulation (`SIMULABLE`) und Debug-Haltepunkte: der State verhält sich wie `condition_task` (sofort, entscheidet den
  Outcome); Haltepunkte am Körper greifen pro Element.
- Kosten und Grenzen: jeder Durchlauf zählt gegen `bounds.maxTaskSpawns`; `maxItems` ist die zusätzliche Obergrenze.
- `workflow_task` mit `items:` **bleibt** — für „führe einen anderen, wiederverwendbaren Workflow je Element aus“.

### 3.4 Editor und Run-Sicht

- Palette und `stateFieldSpecs` kennen `for_each_task` (Felder `items`, `as`, `maxItems`, `collect`, `storeAs`).
- `connectionVocabulary`: für `for_each_task` die Outcomes `each` und `done`; `each` wird beim Zeichnen von `on` abgehoben
  (eigene Kantenfarbe/-art), die Rückkante bleibt eine normale Kante.
- Der Körper bekommt im Graph einen Rahmen (berechnet aus der Körpermenge, nicht gespeichert).
- Run-Sicht: nichts Neues nötig — Eintritte je State zählen die Durchläufe, der Overlay zeigt `×N`.

### 3.5 Folge für den Poll-Trigger

Mit echtem for-each ist der Poll-Trigger **ein sichtbarer Workflow** aus `catalog_poll` → `for_each_task` →
`catalog_poll_commit`, gestartet von einem Scheduler. Der Körper ist der Teil, den der Nutzer schreibt. Ob der Katalog den
Rumpf als Vorlage anlegt oder der Scheduler es serverseitig erledigt, wird danach entschieden — beides baut auf diesem
Schritt auf und wird kleiner. Bis dahin bleibt der heutige Hilfs-Workflow unverändert.

## 4. Reihenfolge

1. **Engine:** Typ, Loader, Executor, Schleifenzustand, Unit-Tests (Zustand: frisch, Rückkante, Ende, leere Liste, Ausstieg
   und Wiedereintritt, verschachtelt, Typ der Elemente, Grenzen). Dazu ein End-to-End-Test in `qa/` (nur auf Anforderung).
2. **Spec** `workflows.md`: neuer Abschnitt neben §3.7a, §2.2a-Verweis, Fehlerkatalog; Manuals für Slart/Architect
   (`SHAPE.md`) und die Hilfe `doc-kind-vance-workflow.md`.
3. **Editor:** Palette, Felder, Vokabular, Kantenstil, Körperrahmen.
4. **Poll-Trigger** auf dieser Grundlage vereinfachen.

## 4a. Nachtrag: das Ende des Körpers ist ein Element `end` (2026-11-07)

Statt der Rückkante `on: success: <loop>` schließt ein State `type: end` den Körper — wie `terminal` den Lauf. Er hat
keinen `on:`/`catch:`, mehrere sind erlaubt, und welche Schleife er beendet, ergibt sich als die innerste, in deren Körper er
liegt (`MagratheaLoopBody.enclosingLoop`). Technisch ist er ein `condition_task`-artiger State, der sofort zur Schleife
zurückschickt; die Rückkante bleibt als gleichwertige Schreibweise erlaubt. Kein `continue`, kein `break` als eigene Typen:
`continue` wäre `end`, und ein `break` ist ein Pfeil aus dem Körper heraus. Siehe `workflows.md` §3.9.

## 5. Zu entscheiden

- **Outcomes `each`/`done` in `on:`** (Vorschlag) oder eigene Schlüssel `body:`/`then:`. `on:` hält den Resolver und alle
  Werkzeuge unverändert; eigene Schlüssel lesen sich als Syntax klarer, kosten aber Loader, Resolver und Editor je einen
  Sonderfall.
- **Variablen nach der Schleife** bleiben stehen (Vorschlag) oder werden zurückgesetzt.
- **Fehlerverhalten ohne `onItemError`:** explizit über `catch:` (Vorschlag). Wer das alte „weiter mit dem nächsten“
  will, zieht eine `catch:`-Kante auf den for-each-State.
