# Vancetope — Run-Sicht

> **Stand Vancepire:** Damogran-Compose-Läufe gibt es in Vancepire nicht; die Run-Sicht zeigt Workflows und plan-förmige Prozesse.

> Eine **Run-Sicht** (`runs.html`) zeigt die *Instanzen* aller Laufzeiten, die welche produzieren: Magrathea-Workflow-Runs, plan-förmige ThinkProcesses (Vogon, Marvin) und Damogran-Compose-Runs. Sie bearbeitet nie Definitionen — die haben ihre eigenen Editoren —, zeigt aber den **Plan eines Laufs**: das Diagramm der Definition, die der Lauf beim Start eingefroren hat, mit dem Laufzustand darüber. Hier werden Läufe auch **gestartet** (§2b).
>
> Jede Laufzeit steckt hinter derselben SPI (`RunSource`), sodass Liste, Detail und Steuerung genau einen Fall kennen.
>
> Siehe auch: [workflows](workflows.md) | [vogon-engine](vogon-engine.md) | [marvin-engine](marvin-engine.md) | damogran-system

---

## 1. Definition vs. Instanz

| | |
|---|---|
| **Definition** | Das geschriebene Artefakt — Workflow-YAML, Vogon-Strategie, Compose-Manifest. Lebt im Document-Layer. |
| **Run** | Eine laufende oder gelaufene Instanz davon. Hat Anfang, Zustand, Ende. |

Die Sicht heißt `runs.html` und nicht `workflows.html`: „Workflow" ist die Definition, und sobald Vogon-Läufe mit drin sind, wäre der Name eine Gleichsetzung zweier verschiedener Dinge.

---

## 2. `RunSource` — eine SPI pro Laufzeit

```java
public interface RunSource {
    String sourceId();                                  // "workflow" | "process" | "compose"
    List<RunSummaryDto> list(tenantId, projectId, limit);
    Optional<RunDetailDto> get(tenantId, projectId, nativeId);
    default Set<RunAction> allowedActions(…) { return Set.of(); }
    default void perform(…) { throw new UnsupportedOperationException(); }
}
```

Reines Interface ohne Spring-Abhängigkeit — ein Addon mit eigenen Läufen kann es implementieren. `RunSourceRegistry` sammelt die Beans wie `KindRegistry` die `KindHandler`.

**Jede Implementierung enforced ihre eigene Autorisierung.** Die Fassade zieht das nicht zusammen: Magrathea prüft das Projekt, die Prozess-Sicht die Process-Resource, und ein Verschmelzen würde eine Rechtegrenze unbemerkt verschieben. Der Controller prüft zusätzlich `Project READ`.

Eine Quelle, die wirft, wird geloggt und übersprungen — eine kaputte Laufzeit darf die Liste nicht leeren.

**Die beiden Steuer-Methoden haben Defaults**, damit eine neue Quelle nur die Lese-Seite implementieren muss: `allowedActions` meldet dann die leere Menge, `perform` wirft `UnsupportedOperationException` (der Controller übersetzt das in **501**). Die drei mitgelieferten Quellen überschreiben beide — siehe §6.

### 2.1 Nicht jede Engine ist ein Lauf

Die Prozess-Quelle filtert **nicht** nach Engine-Namen, sondern fragt die Engine: `ThinkEngine.planShaped()` (Default `false`). Vogon hat Phasen, Marvin einen Task-Tree — beide haben einen Plan, dem man folgen kann. Ford ist ein endloser Worker ohne Fortschrittsbegriff, Arthur und Eddie sind Konversationen.

Das Kriterium ist damit eine Eigenschaft der Engine, keine Liste in der Sicht, die veraltet.

---

## 2b. Läufe starten

Die Run-Sicht ist der **einzige** Ort, an dem Läufe von Hand gestartet werden (Web-UI). Der Cortex zeigt
Definitionen und verweist hierher, der Insights-Workflows-Tab ebenso.

- **Einstiege:** der Knopf **Neuer Lauf** in der Kopfzeile (Workflow aus der Cascade wählen) oder ein
  Deep-Link: `runs.html?project=<p>&start=<dokumentpfad>` (Cortex-Knopf „Ausführen“, startet *dieses*
  Dokument über `start-document`, [workflows §8.7](workflows.md)) bzw. `&workflow=<name>` (Insights-Tab).
- **Formular:** die deklarierten Parameter (Text, Zahl, Boolean, JSON für Objekt/Array), dazu der
  Schalter **Debug** (Schrittmodus) und die **Haltepunkte**: der Plan wird gezeichnet, ein Klick auf einen
  State setzt oder löscht den Haltepunkt ([workflows §8.10](workflows.md)). Ein leeres optionales Feld wird weggelassen, damit
  der Default des Servers gilt. Bei einem Dokument liest das Formular die Parameter aus derselben
  Projektion, die auch das Diagramm benutzt; Strukturprobleme sperren den Start.
- **Danach** wird der neue Lauf in der Liste ausgewählt und im Detail gezeigt.

---

## 3. Adressierung

Zusammengesetzter Schlüssel in URL und Interface: `<source>:<native id>`, z.B. `workflow:2f1c…` oder `process:6a7d…`.

Das Präfix ist nicht Dekoration: eine 32-Hex-Run-Id und eine Mongo-ObjectId sind sonst nicht unterscheidbar, und die Sicht müsste raten, welche Quelle sie fragen soll. Nur der **erste** Doppelpunkt trennt — eine Quelle darf Doppelpunkte in ihren eigenen Ids führen.

---

## 4. Gemeinsames Modell

### 4.1 Status-Vokabular

Sechs Werte, auf die alle Laufzeiten abbilden:

| Wert | Magrathea | ThinkProcess | Compose |
|---|---|---|---|
| `RUNNING` | `RUNNING` | `INIT`, `RUNNING` | läuft |
| `WAITING` | — | `IDLE`, `BLOCKED` | — |
| `PAUSED` | `PAUSED` | `PAUSED`, `SUSPENDED` | — |
| `STOPPING` | — | — | Abbruch angefordert |
| `DONE` | `DONE` | `CLOSED`+`DONE`/`AUTO_CLOSE` | ohne Fehler beendet |
| `FAILED` | `FAILED` | `CLOSED`+`INCOMPLETE`/`STALE` | mit Fehler beendet |
| `STOPPED` | `TERMINATED` | `CLOSED`+`STOPPED`/`ARCHIVED`/`USER_DELETE`/`ABANDONED` | abgebrochen |

Die Abbildung ist bewusst verlustbehaftet. `IDLE` und `BLOCKED` sind für den Betrachter dieselbe Lage — „wartet auf etwas außerhalb" —, und `SUSPENDED` ist ein Halt wie eine Pause, auch wenn ihn die Session besitzt und nicht der Nutzer.

### 4.2 `RunDetailDto`

Vier Blöcke, die alle Quellen füllen können:

| Block | Magrathea | Vogon | Compose |
|---|---|---|---|
| `steps[]` | betretene States + Task-Ergebnis (Typ, Zeit, Dauer, Ausgabe — ab 20 000 Zeichen gekürzt, das Journal hält den Rest) | `phaseHistory` + aktuelle Phase | erledigte Tasks |
| `variables` | `storeAs`-Variablen | `flags` | — |
| `children[]` | Sub-Runs über den Parent-Zeiger | `workerProcessIds` | — |
| `waitingOnInboxItemId` | Gate-Item | `pendingCheckpoint.inboxItemId` | — |

Dazu `errorMessage` — bei Magrathea der Grund aus dem terminalen `StatusRecord`. Die drei Arten, wie ein Lauf endet, ohne fertig zu werden, sehen sonst identisch aus: jemand hat gestoppt, eine Frist ist abgelaufen, der Watchdog fand ihn regungslos ([workflows §12a](workflows.md)). Genau die muss ein Leser auseinanderhalten können.

Dazu `definition` (nur Magrathea: das beim Start eingefrorene YAML, aus dem die Sicht den **Plan des Laufs** zeichnet — nicht das Dokument, wie es inzwischen aussieht) und `debug` (der Lauf ist debuggbar: Schrittmodus oder Haltepunkte) und `breakpoints` (die aktuellen Haltepunkte), dazu `simulation` (vorhanden, solange dem angehaltenen Lauf ein Ergebnis statt der Ausführung gegeben werden kann: State, Art des Tasks, die Outcomes, für die der Plan einen Weg kennt; [workflows §8.10](workflows.md)), sowie `links[]` (Definition öffnen, Session öffnen) und `extra` — ein quellen-spezifischer Block, den eine eigene Komponente rendert. Ohne den entstünde der Kleinste-Nenner-Effekt: Magratheas Start-Parameter, Vogons Engine und Ziel, Compose' Flüchtigkeit würden verschwinden, obwohl man genau deswegen die Seite geöffnet hat.

`allowedActions` trägt, was der Lauf **in diesem Moment** anbietet (§6) — die Oberfläche rendert ihre Knöpfe daraus und braucht keine eigene Regel.

---

## 5. REST

```
GET /brain/{tenant}/runs?projectId=<p>&limit=<n>     → List<RunSummaryDto>, neueste zuerst
GET /brain/{tenant}/runs/{runId}?projectId=<p>       → RunDetailDto
GET  /brain/{tenant}/runs/sources?projectId=<p>      → aktive Quellen-Ids
POST /brain/{tenant}/runs/{runId}/actions/{action}?projectId=<p>&reason=<r>
                                                     → RunDetailDto (frischer Zustand)
PUT  /brain/{tenant}/runs/{runId}/breakpoints?projectId=<p>   Body { breakpoints: [..] }
                                                     → RunDetailDto (ganze Menge ersetzen; Project WRITE)
POST /brain/{tenant}/runs/{runId}/simulate?projectId=<p>      Body { outcome, output?, errorMessage? }
                                                     → RunDetailDto (Ergebnis statt Ausführen, Project WRITE)
POST /brain/{tenant}/runs/{runId}/restart?projectId=<p>       Body { fromState?, debug?, breakpoints? }
                                                     → { runId } (neuer verknüpfter Lauf aus einem beendeten, Project WRITE)
```

Projekt-gescoped, weil das die Achse ist, die alle Quellen teilen: ein Magrathea-Run gehört direkt zum Projekt, ein ThinkProcess über seine Session. Ein Run aus einem fremden Projekt antwortet **404, nicht 403** — dieselbe Form wie beim Workflow-Controller, damit der Endpunkt nicht zum Existenz-Test wird.

Die Aktions-Route verlangt **`Project WRITE`**, nicht `READ` — sie ändert etwas. Unbekanntes Verb → **400**, unbekannter Lauf → **404**, eine Quelle ohne Steuerung → **501**. Zurück kommt immer der frisch gelesene Detail-Zustand, nicht das, was der Aufrufer sich von der Aktion versprochen hat.

**Zwei Arten, nichts zu tun — und sie sehen bewusst verschieden aus.**

- *Nicht anwendbar* ⇒ **No-op, kein 409.** Der Knopf wurde aus einem Snapshot gerendert, und bis der Klick ankommt, darf der Lauf legitim weitergezogen sein. Einen bereits gestoppten Lauf zu stoppen ist kein Fehler.
- *Nicht sichtbar* ⇒ **Ablehnung, 404.** `RunSourceRegistry.perform` filtert wie jeder Read über `visibleTo`; ein Lauf, den die Quelle vor diesem Subjekt verbirgt, wird für es auch nicht angefasst. Der umgekehrte Fall wäre der schlechteste von beiden: die Wirkung tritt ein und die Antwort ist trotzdem 404. Ununterscheidbar von „kennen wir nicht" ist Absicht — der Endpunkt darf kein Existenz-Test werden.

Der Unterschied ist nicht kosmetisch: das eine sagt „war schon so", das andere „nicht deins". Ein No-op an dieser Stelle würde einer Oberfläche vormachen, sie habe etwas bewirkt.

---

## 6. Steuerung

`RunAction` ist ein geschlossenes Vokabular: `PAUSE` (nichts Neues anfangen, Laufendes zu Ende bringen), `RESUME` (genau das rückgängig), `STOP` (pausieren, abwickeln was abwickelbar ist, als beendet markieren) `STEP` (nur Debug-Läufe: den nächsten State ausführen, dann wieder anhalten, [workflows §8.10](workflows.md)) und `ABORT` (den Task, auf den ein Workflow-Lauf wartet, als `cancelled` beenden, nur solange er einen lösbaren Griff hat, [workflows §8.11](workflows.md)). Alle betreffen die **Ausführung** — der *Nachweis* eines Laufs überlebt immer.

Welche davon angeboten werden, leitet jede Quelle aus dem **aktuellen Zustand** ab, nicht aus einer Deklaration pro Quelle. Ein beendeter Lauf bietet nichts an, unabhängig davon, wer ihn produziert hat:

| Quelle | Zustand | Angeboten |
|---|---|---|
| **process** | `INIT`/`RUNNING` | `PAUSE`, `STOP` |
| | `IDLE`/`BLOCKED` | nur `STOP` — siehe unten |
| | `PAUSED` | `RESUME`, `STOP` |
| | `SUSPENDED` | nur `STOP` — das Halten gehört der **Session**; ein zweiter Besitzer desselben Zustands ist, wie ein Zustand anfängt zu flattern |
| | `CLOSED` | — |
| **workflow** | `RUNNING` | `PAUSE`, `STOP` — mit lösbarem Task zusätzlich `ABORT` |
| | `PAUSED` | `RESUME`, `STOP` — bei einem Debug-Lauf zusätzlich `STEP` |
| | `DONE`/`FAILED`/`TERMINATED` | — |
| **compose** | laufend | nur `STOP` |
| | terminal / Abbruch bereits angefordert | — |

**`IDLE` und `BLOCKED` bieten kein Pause**, und zwar aus dem schlichtesten Grund: `SessionLifecycleService.pauseProcess` pausiert nur, was `isInterruptible` bejaht — und das sind ausschließlich `RUNNING` und `INIT`. Ein Knopf, der gerendert, gedrückt und dann folgenlos bleibt, ist schlechter als ein fehlender. Er ist auch nicht dasselbe wie eine Ablehnung: die bekommt, wer einen Lauf anfasst, den er nicht sehen darf (§5).

**Compose kennt kein Pause**: der Runner läuft eine feste Task-Liste ab und hat keinen sicheren Haltepunkt — ein Knopf, der still nichts tut, wäre schlechter als keiner. Der Abbruch ist **kooperativ**: der Lauf bleibt `STOPPING`, bis der laufende Task fertig ist.

`perform` ist bei jeder Quelle **idempotent**: eine nicht angebotene Aktion ist ein protokollierter No-op, kein Fehler.

## 6a. Was v1 nicht tut

- **Kein Löschen.** Weder pro Lauf noch als Retention. Bei Magrathea entfernte das genau den Audit-Trail, den der Append-only-Entwurf schützt.
- **Kein Push.** Snapshot plus Refresh-Knopf, wie der Insights-Workflows-Tab. Eine Ausnahme ist das Lesen, nicht das Schieben: Ein offener Lauf, der sich selbst bewegt (`RUNNING`, `STOPPING`), wird alle zwei Sekunden still neu gelesen, solange der Tab sichtbar ist — sonst zeigt ein Debug-Schritt nur den Augenblick des Klicks, nicht das Anhalten kurz danach. Ein Lauf, der auf etwas wartet (angehalten, Mensch, Ende), wird nicht gelesen; seine Knöpfe liefern jeweils den frischen Zustand.
- **Kein Löschen der Sicht aus dem Deep-Link-Pfad.** Der übliche Weg bleibt der Deep-Link: aus der Cortex-Flow-Ansicht (Knopf „Ausführen“, §2b) und aus dem Insights-Workflows-Tab. Auf der Landing-Seite steht die Sicht in der **Expert-Stufe** neben Bereiche/Server-Tools/Insights — eine Liste von Instanzen ist nichts, was man im Alltag durchblättert, aber der Weg dorthin darf nicht ausschließlich an einem anderen Editor hängen. Ohne `?project=` öffnet sie mit ihrer eigenen Projekt-Seitenleiste.

### 6a.1 Compose-Runs sind ein Zeitfenster

`ComposeRunRegistry` ist eine In-Memory-Map: pod-lokal, gedeckelt, terminale Läufe nach zehn Minuten weggekehrt. Eine Historie gibt es nicht.

Das deckt den Fall ab, für den die Sicht existiert — „ich habe gerade etwas gestartet, wo ist es" — und nichts darüber hinaus. Die Detailseite **benennt** die Flüchtigkeit, damit ein verschwundener Lauf nicht wie ein Fehler aussieht.

---

## 7. Verhältnis zum Insights-Workflows-Tab

Der Tab zeigt **Definitionen** aus `_vance/workflows/` und deren Läufe; er bleibt. Die Run-Sicht zeigt **Läufe** aller Quellen, auch die aus Dokumenten außerhalb des Cascade-Pfads gestarteten, die dort nie auftauchen. Aus dem Tab führt pro Lauf ein Link herüber.

Design-Historie und die Aktions-Stufen: `planning/archive/runs-view.md`.
