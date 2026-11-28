# Workflow-Editor — WYSIWYG im Cortex

Stand 2026-11-06. Phasen 1–9 umgesetzt (Beschreibung: `specification/public/workflows.md` §13.1);
abweichend vom Entwurf und noch offen siehe §4. Ausgangspunkt: `specification/public/workflows.md` §13
(Flow-Ansicht ist read-only, "später ein Graph-Editor") und
`planning/integrations-catalog-trigger.md` (Katalog liefert Aktionen und Quellen; die API ist fertig).

## 1. Ziel

Ein Workflow wird im Bild gebaut, nicht nur gelesen:

- **Anzeige-Modus und Bearbeiten-Modus** (nicht gemeint: der rohe YAML-Editor, der bleibt als eigener Tab).
- Knoten anlegen, ändern, umbenennen, löschen.
- Palette: die System-Tasks (`agent_task`, `shell_task`, …) und die Operationen des Service-Katalogs.
- Parameter pro Task anzeigen und ändern.
- Verbindung zum nächsten Task ziehen.
- Quellen-Button: Hook (Event) und Scheduler für diesen Workflow anlegen.

## 2. Entscheidungen

### 2.1 Zwei Komponenten, gemeinsame Bausteine

`WorkflowGraph` (read-only) bleibt unverändert im Verhalten. Er wird in der Run-Sicht und im
Cortex-View-Tab benutzt; die ESLint-Regel `vance/read-only-workflow-views` verbietet, dass diese
Bearbeitungscode importieren. Vue kennt keine Vererbung; eine Erweiterung von `WorkflowGraph` um
Handles, Auswahl und Verbindungs-Drag würde Editor-Mechanik in das Bundle der Run-Sicht ziehen.

Darum:

| Teil | Ort | Inhalt |
|---|---|---|
| Geteilte Bausteine | `workflowGraph/` | Layout (Dagre, Maße), Knotenkarte (Typ, Detail, Marker, Farben), Codec `parseWorkflowGraph`. Rein darstellend, ohne Editor-Wissen. |
| Anzeige | `workflowGraph/WorkflowGraph.vue` | nutzt die Bausteine, unverändertes Verhalten |
| Bearbeiten | Cortex, `WorkflowEditGraph` | nutzt dieselben Bausteine, ergänzt Handles, Auswahl, Verbindungen, Palette, Inspektor |

Der Umschalter sitzt im Kind-View von `vance-workflow`: Anzeige = `WorkflowGraph`,
Bearbeiten = `WorkflowEditGraph`, beide über denselben YAML-String (der Codec des Kinds ist eine
Identität). Im Anzeige-Modus zeigt ein Klick auf einen Knoten dessen Parameter lesend.

Die Richtung der Abhängigkeit bleibt: Editor → geteilte Bausteine, nie umgekehrt.

### 2.2 YAML bleibt erhalten

`js-yaml` (Lesen) verliert beim Zurückschreiben Kommentare, Reihenfolge und Formatierung. Der Editor
arbeitet deshalb auf einem `yaml`-`Document` (Paket `yaml`): jede Aktion ist ein gezielter
`setIn`/`deleteIn`. Kommentare, Reihenfolge und unbekannte Felder bleiben. `js-yaml` bleibt für das
Lesen. Die Mutationsschicht ist reine TS-Logik ohne Vue und wird mit vitest abgesichert
(Round-Trip: Kommentare überleben).

### 2.3 Layout bleibt abgeleitet

Keine gespeicherten Positionen. Das Bild fließt nach jeder Änderung neu, dafür braucht das YAML
keine Positionsfelder. Frei verschiebbare Knoten sind kein Teil dieses Plans.

### 2.4 Server bleibt Autorität

Live-Validierung ruft den vorhandenen Endpoint `GET /brain/{tenant}/documents/validate` auf. Der
Editor zeigt damit exakt, was ein Start ablehnen würde; eine eigene Regelkopie im Client gibt es
nicht. Speichern läuft mit ETag.

## 3. Phasen

Nach jeder Phase `./wb build` (bzw. `wb build face`), dann Commit.

1. **Geteilte Bausteine herauslösen.** Layout und Knotenkarte aus `WorkflowGraph.vue` in eigene
   Module. Verhalten unverändert, vorhandene Tests (`workflowGraphCodec.test.ts`,
   `nodeClasses.test.ts`) bleiben grün.
2. **Mutationsschicht** (`yaml`-Document, ohne UI): `addState`, `removeState`, `renameState`
   (schreibt `start:` und alle Übergänge um), `setField`, `connect`/`disconnect` für die
   Kantenarten `on`, `catch`, `condition`, `else`, `setStart`. Tests inklusive Round-Trip.
3. **Modus-Umschalter und Inspektor.** Anzeige/Bearbeiten im Kind-View, Inspektor rechts
   (Anzeige: lesend), Speichern mit ETag, Validierungs-Banner.
4. **Knoten-CRUD im Bild.** Anlegen, Löschen, Umbenennen. Beim Löschen eines Knotens mit
   eingehenden Kanten wird nachgefragt (`useConfirm`), es bleiben keine hängenden Übergänge.
5. **Verbindungen.** Ziehen vom Ausgang zum Zielknoten, Kantenart und Label (Outcome, Fehlerart,
   Bedingung) im Inspektor, Kante löschen. Ziehen ins Leere legt einen neuen Knoten an.
6. **Palette.**
   - System-Tasks: die neun Typen mit sinnvollen Startwerten.
   - Katalog-Operationen aus `GET workflow-tools`: pro Service gruppiert, durchsuchbar. Ergibt
     ein `tool_task` mit vorbelegtem Tool und den Beispiel-Parametern der `highlights`.
7. **Parameter-Formulare.** Systemtypen: Feldbeschreibung in TS pro Typ, gerendert mit
   `FormFields`. `tool_task`: Felder aus dem Eingabeschema des Tools, falls `workflow-tools`
   eines liefert (zu prüfen), sonst ein JSON-Feld. Platzhalter wie `${state.x}` bleiben
   unbeanstandet. Rest: YAML-Fragment.
8. **Quellen-Button.** "Trigger hinzufügen": Katalog-Trigger (Eingaben, `POST workflow-triggers`),
   allgemeines Webhook-Event oder Scheduler. Bestehende Quellen des Workflows erscheinen als Chips
   am Startknoten. Voraussetzung: ein `GET`, das Events und Scheduler auflistet, die auf einen
   Workflow zeigen (Java + Tests, vorher zu klären, ob es das gibt).
9. **Spec und Doku.** `workflows.md` §13 nachziehen, Texte nur in `en.ts`, ESLint-Regel um den
   Editor-Pfad prüfen.

## 4. Abweichungen und Offenes

Beantwortet beim Bauen:
- `workflow-tools` liefert `paramsSchema` und `outputSchema` pro Tool; das `tool_task`-Formular nutzt das
  `paramsSchema` (Phase 7).
- Eine Abfrage „Quellen eines Workflows“ gab es nicht neu zu bauen: `GET events` und `GET scheduler`
  genügen, ergänzt um `EventSummary.from` und `SchedulerSummary.workflow` (Phase 8).
- `ServiceCatalogDto.name` fehlte; der Eintragsname ist, was `POST workflow-triggers` als `service` braucht.

Abweichungen vom Entwurf:
- Die Live-Validierung über den Server prüft nur die **gespeicherte** Fassung (`GET documents/validate` liest per
  Pfad); live gilt nur die lokale Strukturprüfung des Graphen.
- Speichern, Dirty-Anzeige und ETag macht die Shell; der Editor schreibt nur `update:doc`.
- Der Umschalter heißt „Show | Build“, um sich nicht mit dem „View | Edit“ der Shell zu verwechseln.

Offen: nichts.

Nachgetragen: der schlichte Webhook (`POST`/`DELETE …/events`, Token als `PASSWORD`-Setting, einmal angezeigt) ist gebaut;
der Browsertest fand, dass der Event-Dienst ein Passwort-Token nicht entschlüsselte — behoben (`events.md` §5.2).

Nachgetragen: überlagerte Kantenbeschriftungen sind behoben — Kanten zwischen denselben zwei States werden als eine Kante
mit allen Namen gezeichnet (`toFlowEdges`), der Schleifenname sitzt über dem Rahmen statt darin (`workflows.md` §13). Im
Browser mit zwei verschachtelten Schleifen geprüft.

Nachgetragen: ein Ziehen ins Leere öffnet erst die Palette, dann den Verbinden-Dialog (ohne eigene Typ-Liste). Im Browser geprüft.
