# Magrathea — Ausführen in der Run-Sicht, Cortex als Editor

Stand 2026-11-05. Entscheidung: **Bearbeiten und Ausführen sind getrennt.** Der Cortex bleibt
Editor; Starten, Debuggen und Steuern eines Laufs passieren in `runs.html`. Umgesetzt ist Phase 0
(siehe unten); die drei Stränge danach sind einzeln zu planen.

## 1. Zuschnitt

| Fläche | Aufgabe | Enthält nicht |
|---|---|---|
| **Cortex** | Definition ansehen und bearbeiten. Ansichten: *Ansicht* (Graph, nur lesen), *Bearbeiten* (YAML), später *Graph bearbeiten* | Starten, Parameter, Debug |
| **Run-Sicht** (`runs.html`) | Läufe starten (Parameter, Debug), beobachten, steuern (Pause/Resume/Stop/Step), den **Plan des Laufs** als Graph mit Laufzustand sehen | Bearbeitungscode |
| **`WorkflowGraph`** | geteilte, rein lesende Zeichnung, optional mit Overlay | alles Schreibende |

**Abhängigkeitsrichtung:** Editor → Graph-Kern ← Run-Sicht. Der Graph-Kern hat bewusst keinen
`mode`-Schalter für „bearbeiten“: ein ungenutzter Zweig würde trotzdem in das Bundle der Run-Sicht
gebündelt. Der Editor wird später eine **eigene** Komponente unter Cortex, die auf dem Kern aufbaut.
Die ESLint-Regel `vance/read-only-workflow-views` verbietet Importe aus `@/cortex/*` und
`@/kindViews/*` in `runs/` und `workflowGraph/`.

## 2. Phase 0 — umgesetzt

1. **Spec:** `runs-view.md` (§1, neu §2b „Läufe starten“, `definition`/`debug`, `STEP`) und
   `workflows.md` (§8.7, neu §8.10 Debug-Lauf, §13) auf das Konzept gezogen.
2. **Graph-Kern:** `src/workflowGraph/` (`WorkflowGraph.vue`, `workflowGraphCodec.ts`,
   `overlay.ts`); der Cortex-Tab `WorkflowFlowView` ist nur noch Hülle mit dem Knopf „Ausführen“.
3. **Starten in der Run-Sicht:** „Neuer Lauf“ (`NewRunPanel.vue`) mit typisierten Parametern
   (`startParams.ts`) und Debug; Deep-Links `?start=<pfad>` und `?workflow=<name>`. Das Start-Panel
   im Cortex ist weg; der Insights-Workflows-Tab verweist nur noch auf die Run-Sicht.
4. **Plan des Laufs:** `RunDetailDto.definition` (eingefrorenes YAML des `StartRecord`) und der
   Graph im Run-Detail mit Overlay (`stepOverlay.ts`: erledigt, Fehler, läuft, angehalten, Anzahl
   der Eintritte bei Schleifen). Die Zeichnung lädt per `defineAsyncComponent` nach.

**Stand 2026-11-05: Phase 0 ist fertig und im Browser durchgeklickt** (Chrome, Smoke-Workflows ohne LLM
unter `_vance/workflows/debug-smoke*.yaml` im Projekt `test1`): Start mit und ohne Debug, Step bis zum Ende,
Resume, Stop, Pause mitten im Lauf, fehlschlagender Workflow, Formular-Fehlermeldungen (Pflichtfeld, Zahl,
JSON), Cortex-Knopf „Run“, Insights-Verweis.

Beim Durchklicken gefunden und behoben:

- Das Overlay las `data.run.tone` auch ohne Run — der Cortex-Tab stürzte ab (jetzt `nodeClasses`, mit Test).
- `runs.status.*` und `runs.sidebar.*` fehlten schon vorher in `en.ts`; mein Aufräumen hatte außerdem das
  Label „Start“ entfernt. Ein Test (`runViewKeys.test.ts`) prüft jetzt jeden Schlüssel der Run-Dateien.
- Die Ansicht war nach einem Step veraltet: ein laufender Lauf wird alle 2 s (das erste Mal nach 0,5 s), ein
  pausierter alle 5 s neu gelesen (`pollPlan`).
- Agent-, Timer-, Gate- und Unterlauf-Schritte zeigten „0 ms“; die Dauer kommt jetzt aus dem Claim der Task
  (`MagratheaTiming`).
- Die Klassen `.steps`/`.step` im Run-Panel kollidierten mit DaisyUI (graue Nummernkreise).
- Parameter und States verloren ihre Reihenfolge (`Map.copyOf` im Loader), das Pflichtfeld stand im Formular
  zuletzt.
- Zwei Primär-Knöpfe in einer Ansicht; kaum lesbares Typ-Label bei `condition_task`.

Nebenbeobachtungen ohne Handlungsbedarf: Der 404 auf `/brain/<tenant>/ui/logo` in der Cortex-Konsole ist das
nicht hochgeladene Mandanten-Logo (erwartet). Ein Timer feuert nur im Takt des Timer-Scanners; ein Timer von
2 s lief im Test etwa 4 s.

## 3. Die drei Stränge danach

Reihenfolge und Begründung (Absprache 2026-11-04):

1. **Run-Sicht: Ausführung und Debug vertiefen** — Haltepunkte pro State, `abort`/`skip task`,
   `rerun`/`retry from`, Debug-Flag auch für WebSocket und Agent-Tool, Debug für Unterläufe.
   Details in `magrathea-test-und-wiederholung.md`.
2. **Magrathea-Fähigkeiten** — For-Each (mit Listen-Index und typisierten Werten im Substitutor),
   `ToolSpec` um `outputSchema` und `service`, Fehlerarten für Integrationen, Webhook-Härtung,
   Kosten pro Run, weitere Vorlagen. Details in `magrathea-praxistauglichkeit.md`.
3. **Cortex-Editor** zuletzt: er braucht die Tool-Schemas (Parameter-Formulare) und die endgültigen
   Knotentypen (For-Each) für die Palette. Das größte Risiko ist das Zurückschreiben ins YAML
   (Kommentare und Reihenfolge erhalten; heute sind Knotenpositionen reine Dagre-Berechnung ohne
   gespeicherte Koordinaten). Vorab ein kleiner Versuch mit einer kommentar-erhaltenden YAML-Bibliothek.

## 4. Offen

- Overlay bei Schleifen zeigt den letzten Zustand mit Zähler; die Historie bleibt in der Schrittliste.
- Ein pausierter Lauf zeigt den stehenden State als „angehalten“, auch bei einer manuellen Pause
  mitten in einem Task (die Schritte allein unterscheiden das nicht). Ein Timer, der während der Pause
  feuert, wird jetzt innerhalb von 5 s sichtbar.
- Der Cortex-Knopf öffnet die Run-Sicht in einem neuen Tab; ob das der gewünschte Editier-Zyklus ist,
  zeigt die Nutzung.
