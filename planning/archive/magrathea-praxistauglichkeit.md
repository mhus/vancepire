# Magrathea — Praxistauglichkeit gegen n8n / Langdock

Stand 2026-11-04. Prüfung der Spec (`specification/public/workflows.md`) **gegen den
Quellcode** (`repos/vance/server/vance-brain/.../magrathea/`, `vance-shared/.../magrathea/`,
`ursaeventtrigger/`, `runs/`, Web-UI `insights/WorkflowsTab.vue`,
`kindViews/WorkflowFlowView.vue`). Ausgangsfrage: Taugt Magrathea als Workflow-Backbone
in der Praxis, und was fehlt gegenüber n8n und Langdock, bevor ein visueller Editor
sinnvoll ist?

Nur gelesen, nichts gebaut, kein Test gelaufen. Aussagen über Verhalten unter Last
(Lane-Durchsatz) sind Ableitungen aus dem Code, keine Messung.

## 1. Kurzfazit

Als Backbone für **agentische, langlaufende Abläufe mit Freigaben** trägt Magrathea:
Journal, Frozen Snapshot, Retry, Watchdog, Reclaim, Gates, Pause/Resume/Stop und
E2E-Tests sind vorhanden. Als **n8n-Ersatz** fehlen in dieser Reihenfolge der Wirkung:
Ausgabe und Dauer pro Schritt in der Run-Sicht (die Ansicht selbst existiert), Iteration über Listen (Wiederholungs-Schleifen gibt es, siehe 3.1),
Tool-Verzeichnis mit Schemas samt Fehlerarten für Integrationen, gehärtete Webhooks, und
Kosten pro Run. Gleichzeitigkeit ist optional. Ein visueller Editor löst davon nichts.

## 2. Spec-Drift (zuerst korrigieren)

Die Spec ist an mehreren Stellen älter als der Code. Das verfälscht jede Bewertung.

| Spec-Aussage | Code-Befund |
|---|---|
| §13: „Cancel, Event-Stream und Live-Updates sind v2" | **Pause / Resume / Stop existieren** (`MagratheaWorkflowService.pauseRun/resumeRun/stopRun`, `MagratheaRunControlTest`), erreichbar über `POST /runs/{runId}/actions/{action}` im `RunController` und `MagratheaRunSource`. Spec-Aussage zu Cancel ist falsch. Event-Stream/Live-Updates bleiben offen. |
| §15: „Webhooks von außen: nein" | `UrsaEventController` (`/brain/{tenant}/event/{project}/{event}`) existiert, JWT-frei, Bearer-Auth, Cross-Pod-Forwarding, Event-Log, `async: true` für Script-Events. §8.6 beschreibt es richtig, §15 widerspricht sich selbst. |
| §15: „Visueller Editor: nein" | Stimmt. Read-only-Flow-View existiert (`WorkflowFlowView.vue`). |
| §16: „Cross-Pod-ThinkProcess-Termination offen" | Nicht geprüft. Commit „Community edition is single-node: cluster operation moves behind SPIs" hat die Magrathea-Pod-Logik zuletzt angefasst. |

Aktion: `workflows.md` §13, §15 (Webhooks, Cancel) nachziehen. Das ist eine
deutsche Quelle; EN-Spiegel nicht anfassen.

## 3. Befunde pro Lücke

### 3.1 Iteration über Listen — **Lücke (enger als zunächst notiert)**

Korrektur 2026-11-04: Schleifen gibt es. Die Lücke ist For-Each über eine Liste, nicht
„Schleifen" und nicht Parallelität.

**Vorhanden:** Rückkante mit `enterCounter`/`resetCounters` (Spec §2.2a,
`MagratheaStateSpec`). Der Zähler ist eine gewöhnliche Variable (`#state['rounds']`,
`${state.rounds}`). Das trägt „wiederhole bis gut, höchstens N Runden" (arbeiten →
prüfen → zurück oder eskalieren).

**Fehlt:** For-Each als Konstrukt. Es gibt keinen benannten Platz für „das aktuelle
Element", kein Sammeln der Ergebnisse pro Element und keine Anzeige „Element 3 von 10" in
Run- und Flow-Ansicht. Task-Typen (`MagratheaTaskType`): condition, tool, shell, script,
terminal, agent, gate, timer, workflow; im Magrathea-Paket kein Treffer auf
`foreach`/`parallel`/`fan`.

**Geprüft: der Nachbau über Zähler + Index geht mit `${…}` nicht.**
`MagratheaSubstitutor` löst nur Punkt-Pfade über **Maps** auf (`${state.a.b.c}`). Ist ein
Zwischenwert eine Liste, liefert er einen leeren String; `${state.items[0]}` und
`${state.items.0}` funktionieren nicht, ein dynamischer Index erst recht nicht. Außerdem
ist das Ergebnis immer ein **String** (`String.valueOf`), ein Objekt als Tool-Parameter
kommt also nicht strukturiert an. SpEL in `condition_task` darf Listen vermutlich per
Index lesen (Method-Calls sind gesperrt), das gilt aber nur für Bedingungen, nicht für
`params:` (nicht ausprobiert).
- Möglicher Nachbau heute: pro Runde ein `script_task`, der `items[counter]` wählt und per
  `storeAs` als Map (`current`) ablegt; danach geht `${state.current.feld}`. Sammeln der
  Ergebnisse muss dasselbe Script erledigen. Machbar, aber umständlich und im Diagramm
  nicht als Schleife über Daten erkennbar.
- Sub-Runs per Script (`vance.workflow`, Spec §8.8): `workflow_task` wartet nur auf **einen**
  Sub-Run; Warten auf N Läufe müsste das Script selbst bauen.

**Gleichzeitigkeit ist optional.** Sie spart nur Zeit. Die Projekt-Lane ist ohnehin
Single-Thread (siehe 3.5); asynchron sind Agent-, Gate-, Timer- und Sub-Workflow-Schritte.
Falls später gewünscht: `maxParallel: n`, zunächst nur für Agent-Schritte. Meines Wissens
führt auch n8n Zweige in einer Ausführung nacheinander aus (nicht nachgeschlagen).

**Vorschlag:** ein State mit `items:` (Liste), der das Element als Variable bereitstellt
(`${item.x}`), Ergebnisse pro Element sammelt, Fortschritt anzeigt und `maxParallel`
(Default 1) kennt. Dazu der Substitutor: Listen-Index und typisierte Übergabe ganzer
Werte, damit Objekte und Listen nicht zu Strings werden.

### 3.2 Run-Sicht pro Schritt — **Lücke ist die Tiefe, nicht die Ansicht**

Korrektur 2026-11-04: Eine Run-Ansicht gibt es (`runs.html`, `runs-view.md`, `RunSource`-SPI,
`MagratheaRunSource`, Web: `RunsApp.vue`, `RunDetailPanel.vue`). Sie zeigt pro Lauf
Schritte (`steps[]`), Variablen, Sub-Runs, Fehlergrund, Links (Definition, Session) und
bietet Pause/Resume/Stop. Meine frühere Aussage „kein Task-Verlauf, kein Endpoint,
Platzhalter" stammte aus dem Insights-Workflows-Tab und dem `MagratheaWorkflowController`
und war für die Run-Sicht falsch.

**Was pro Schritt fehlt (verglichen mit n8n „Execution"):**
- `RunStepDto` trägt nur `name`, `outcome`, `at`, `kind`, `detail`. `MagratheaRunSource.readSteps`
  füllt `kind` immer mit `"state"` (nicht mit dem Task-Typ), `at` gar nicht und `detail`
  nur mit der Fehlermeldung.
- Das Journal hat mehr: `TaskResultRecord` trägt `output` (JSON), `durationMs`, und jeder
  Eintrag `createdAt`. Das erreicht die Oberfläche nicht. Es gibt weder Ausgabe pro
  Schritt noch Dauer noch Zeitpunkt. Die Variablen zeigen nur den Endstand
  (`storeAs`), nicht was jeder Schritt geliefert hat.
- Der **Input** pro Schritt (aufgelöste `params:`/Prompt nach Substitution): ob das Journal
  ihn führt (`TaskStartedRecord`), habe ich nicht geprüft.
- Kein Live-Push (bekannt, `runs-view.md` §6a), Snapshot plus Refresh.
- Die Flow-Ansicht (Cortex, `WorkflowFlowView`) zeigt die Definition ohne Run-Overlay; die
  Run-Sicht zeigt Schritte als Liste. Beides ist nicht verbunden (welcher State lief,
  Fehlerpfad, Dauer im Diagramm).
- Liste ist begrenzt (`limit`), keine Pagination; Sub-Runs werden nur im Fenster der
  letzten Läufe gefunden (`CHILD_SCAN_LIMIT`, kein Index auf dem Parent-Zeiger).

**Aufwand:** klein. `RunStepDto` um `output`, `durationMs` und `at` erweitern, `kind` mit
dem Task-Typ füllen, Panel zeigt es aufklappbar. Große Ausgaben brauchen ein Größenlimit.

### 3.3 Integrationen — **Lücke im Katalog, nicht in der Technik**

- `tool_task` ruft jedes Vance-Tool (Server-Tools, MCP, REST-Packs via `vance-toolpack`).
  OAuth-Verbindungen existieren (`brain/oauth`, `connected-accounts`-UI).
- Es gibt keinen kuratierten Katalog „Slack/Gmail/Notion/Jira anklicken" mit
  Credentials-Dialog pro Node. Das ist Produktarbeit, keine Engine-Arbeit.
- Das passt zur Grenze in CLAUDE.md („Export/Connector statt Ersatz-UI"). Entscheidung
  nötig, wie viel Katalog Vance selbst bieten soll (siehe §5).

### 3.4 Webhooks / Eingang — **teilweise da, nicht gehärtet**

Vorhanden: Bearer-Token (konstantzeit-Vergleich), Methodenprüfung, Cross-Pod-Forward,
Event-Log mit Outcome-Zählern, `async: true` für Script-Events mit
`vance.events.async.max-concurrent`-Ceiling, Schutz gegen `auth.public` + `runAs`
ohne sichtbare Ausgabe.

**Gebaut am 2026-11-06** (`specification/public/events.md` §5.3a–c): Provider-Signatur `auth.signature` (HMAC-SHA256 über die
rohen Body-Bytes, hex/base64, Prefix, optional Zeitstempel mit Toleranz = Replay-Schutz), Rate-Limit je Event (Token-Bucket,
`rateLimit.perMinute` oder `vance.events.rate-limit-per-minute`, 429 + `Retry-After`) und Idempotenz über eine Lieferungs-ID
(`idempotencyHeader`). Gezählt wird am annehmenden und am Besitzer-Pod: pro Event exakt, wo es einen Besitzer gibt; nur beim heimatlosen
`_tenant` pro Pod.

Weiter offen:
- Formular-Bodys (`application/x-www-form-urlencoded`) im Event-Endpoint — Slash-Befehle und Interaktionen von Slack. Die Slack-Signaturform selbst
  ist über `auth.signature.signedText` abgedeckt (`v0:{timestamp}:{body}`).
- **Antwort bei Workflow-Ende** (Request/Response-Webhook): Antwort ist `200` mit
  `workflowRunId`, der Workflow läuft asynchron. Spec §8.9 führt das als „Geplant".
- Ein Limit auch für Events ohne Besitzer-Pod (heimatloses `_tenant`) über Pods hinweg.

### 3.5 Lane-Blockade — **Durchsatzgrenze, ungemessen**

- `MagratheaProjectLane`: `ThreadPoolExecutor(core 1, max 1)` pro Projekt. Jeder
  Magrathea-Schritt eines Projekts läuft auf einem Thread.
- Synchrone Typen (`shell_task`, `script_task`, `tool_task`, `condition_task`,
  `terminal`) laufen auf dieser Lane; `shell_task`/`script_task` blockieren sie bis
  `timeoutSeconds`. Ein langes Shell-Kommando hält alle anderen Runs des Projekts an.
- Agent-, Gate-, Timer- und Sub-Workflow-Tasks sind asynchron und blockieren nicht.
- Konsequenz: pro Projekt faktisch ein sequenzieller Ausführungsstrang für alles
  Synchrone. Für wenige langlaufende Agent-Workflows unkritisch, für viele kurze
  Integrations-Runs (n8n-Muster) ein Limit. **Gemessen am 2026-11-06, siehe unten.**

**Messung (2026-11-06)** — `qa/ai-test/MagratheaLaneMeasurementE2ETest` (`manual`, kein LLM; `./wb qa
MagratheaLaneMeasurementE2ETest`). In-process Brain, Mongo-Testcontainer, 8 Kerne, Java 25. Zahlen sind eine
Messung auf einem Laptop mit Container-Mongo, kein Benchmark der Produktion; die Verhältnisse zählen.

| Messung | gleiches Projekt | andere Projekte |
|---|---|---|
| Ein triviales Zwei-Schritt-Run, während ein 3000-ms-Tool-Call die Lane hält | **2793 ms** (wartet den Rest des Calls ab) | **70 ms** (Kontrolle) |
| 300 Runs aus zwei trivialen Schritten (nichts nach außen) | 13,5 s = **22 Runs/s**, Latenz p50 8,9 s | 2,8 s = **106 Runs/s** auf 6 Projekten, p50 1,9 s |
| 20 Runs, die je einen 500-ms-Dienst aufrufen | **11,0 s** = 1,8 Runs/s (serielle Untergrenze 10 s) | **2,2 s** = 9,1 Runs/s auf 6 Projekten |

Was daraus folgt:
- **Die Blockade ist real und genau so lang wie der Aufruf.** Ein synchroner Tool-Call der Dauer *d* hält jeden
  anderen synchronen Schritt desselben Projekts *d* lang an; ein anderes Projekt merkt nichts (70 ms).
- **Ein Projekt schafft bei Integrations-Runs ≈ 1/*d* Runs pro Sekunde.** Bei typischen API-Zeiten von 0,2 bis 2 s sind das 0,5 bis 5
  Runs/s — und die Latenz wächst linear mit der Warteschlange (der zwanzigste Run wartet elf Sekunden). Das ist das
  n8n-Muster (viele kleine Runs, jeder wartet auf eine API), und genau dort ist es ein Limit.
- **Die Lane selbst ist nicht langsam.** Zwei triviale Schritte kosten ≈ 45 ms auf der Lane (≈ 22 ms je Schritt, im
  Wesentlichen die Journal-Schreibvorgänge in Mongo); sechs Projekte schaffen das Fünffache (106 gegen 22 Runs/s), das Limit
  liegt also bei der einzelnen Lane, nicht bei Mongo oder CPU. Für Runs ohne Außenaufruf reicht ein Projekt bis rund
  20 Runs/s.
- **Nicht gemessen:** `shell_task`/`script_task` (blockieren bis `timeoutSeconds`, also noch länger als ein API-Call —
  dieselbe Mechanik, größere Zahlen), Lane unter gleichzeitiger Last aus Agent-Completion-Events, mehrere Pods.

### 3.6 Kosten pro Run — **gebaut am 2026-11-06** (`workflows.md` §9a)

`agent_task` schreibt beim Spawn einen `ProcessSpawnedRecord` ins Journal; die Kosten eines Laufs sind die Modellaufrufe dieser
Prozesse im Usage-Ledger plus die der Unterläufe. `bounds.maxTotalCostUsd` wird nach jedem abgeschlossenen Schritt geprüft;
`RunDetailDto.cost` zeigt die Summe je Währung. Nicht enthalten: Aufrufe ohne Prozess, Aufrufe älter als die Detailzeilen des
Ledgers. Der Ausgangsbefund:

- `bounds.maxTotalCostUsd` wird geparst (`MagratheaWorkflowLoader`), aber nicht
  erzwungen: `MagratheaWorkflowService` Zeile ~979 „reserved for the LLM-cost-tracking
  integration". Das Feld hat heute keine Wirkung, steht aber in Beispielen und im
  `MagratheaArchitect`-Prompt (Slartibartfast erzeugt es).
- Kostenbudgets auf Tenant/Projekt existieren separat
  (`llm-resource-management.md` §5a); die Verbindung Run → Kosten fehlt.

### 3.7 Kleineres

- Versionierung: laufende Runs bleiben auf dem Frozen Snapshot, keine Migration. Für
  Wochenläufe ein Wartungsthema, kein Blocker.
- Cross-Project und globale Locks: nicht vorhanden.
- Mitgeliefert wird genau ein Beispiel-Workflow
  (`vance-defaults/_vance/workflows/waterfall.yaml`). Es gibt keine Vorlagen-Bibliothek.

## 4. Was belastbar ist (Evidenz)

- Unit-Tests: ~30 Klassen in `vance-brain/src/test/.../magrathea/` (Executor je Typ,
  Reclaim, Watchdog, Timer, Retry/Bounds, Run-Control, Lane, Capability-Gate).
- E2E in `qa/ai-test`: `MagratheaConditionTerminalE2ETest`, `MagratheaGateE2ETest`,
  `MagratheaRetryCatchBoundsE2ETest`, `MagratheaReclaimE2ETest`,
  `MagratheaSubWorkflowE2ETest`, `MagratheaKitImportTest`, `HookTriggerPipelineE2ETest`.
  Nicht ausgeführt für diese Prüfung.
- Capability-Modell (`RunCapability`): Pläne, die nie fertig werden könnten (Gate ohne
  Mensch), werden beim Start abgelehnt statt in State sieben zu sterben.

## 5. Vorschlag: Reihenfolge

1. **Spec nachziehen** (§2). Klein, schafft die ehrliche Ausgangslage.
2. **Run-Sicht vertiefen** (3.2): `RunStepDto` um Ausgabe, Dauer und Zeitpunkt erweitern,
   `kind` mit dem Task-Typ füllen, später Overlay auf der Flow-View. Daten sind im Journal.
2b. *(v2, separat: `magrathea-test-und-wiederholung.md`)* Wiederholen und Testen.
3. **Praxistest mit 2–3 echten Workflows**, bevor weitergebaut wird. Vorschlag:
   (a) Webhook → Agent → Gate → Tool, (b) Cron → Liste verarbeiten (zeigt 3.1 sofort; vorher mit dem Script-Nachbau probieren),
   (c) Mail-/Event-Trigger mit Antwort. Daraus ergibt sich, ob For-Each wirklich der
   Engpass ist und wie hoch er priorisiert wird.
4. **For-Each** (3.1): State mit `items:`, Element als Variable, Ergebnisse sammeln,
   Fortschritt anzeigen, `maxParallel` Default 1; dazu Listen-Index und typisierte
   Werte im Substitutor. Gleichzeitigkeit (`maxParallel > 1`) erst danach und nur nach
   der Lane-Entscheidung (3.5).
5. **Event-Härtung** (3.4): Rate-Limit, ein generischer HMAC-Verifier (konfigurierbarer
   Header + Algorithmus statt je Provider), Replay-Fenster. Danach optional
   Antwort-bei-Ende.
6. **Kosten pro Run** (3.6): entweder anbinden oder `maxTotalCostUsd` aus Beispielen
   und Architect-Prompt entfernen, solange es wirkungslos ist.
7. ~~**Lane-Durchsatz messen**~~ — gemessen 2026-11-06 (3.5). Ergebnis: ein langsamer synchroner Schritt
   blockiert sein Projekt genau so lange wie er dauert; ein Projekt schafft bei Integrations-Runs ≈ 1/Aufrufdauer Runs
   pro Sekunde. **Empfehlung:** `tool_task` (und `shell_task`/`script_task`) **von der Lane nehmen** — der Aufruf läuft
   auf einem Worker-Pool, die Lane schreibt nur noch Journal und Übergänge (der Weg, den `agent_task`/`gate_task` schon
   gehen: der Executor liefert kein Ergebnis, das Ergebnis kommt später als `TaskCompletedEvent` und läuft dort wieder durch die
   Lane). Offen dabei: Reclaim eines Calls, dessen Pod stirbt (heute: `CLAIMED` älter als 5 min → `PENDING`, ein
   Seiteneffekt kann doppelt laufen — das gilt für Agenten schon), und eine Obergrenze gleichzeitiger Calls pro
   Projekt/Tenant gegen Überlastung eines Dienstes. **Entscheidung steht beim User** (siehe §6, Ziel-Last).
8. **Visueller Editor** erst danach. Er braucht For-Each (sonst kein Knoten dafür) und
   die Run-Sicht (sonst kein Debug).

## 6. Offene Entscheidungen für den User

- Integrationskatalog: selbst pflegen, über MCP/Packs auslagern, oder bewusst
  weglassen? Berührt die Produktgrenze („kein Ersatz für externe Systeme").
- Soll Magrathea Request/Response-Webhooks beantworten (Antwort bei Ende), oder bleibt
  es beim fire-and-forget mit `workflowRunId`?
- Ziel-Last: wenige lange Agent-Workflows (heutiges Modell passt) oder viele kurze
  Automationen (Lane muss sich ändern)? **Mit der Messung (3.5) beantwortbar:** bei wenigen Agent-Workflows ändert sich nichts;
  bei vielen kurzen Integrations-Runs im selben Projekt ist die Lane der Engpass (≈ 2 Runs/s bei 500 ms je Aufruf).

## 7. Nicht geprüft

- Cross-Pod-Verhalten (Reclaim, Lane-Affinität) im Cluster-Betrieb nach dem
  Community-Single-Node-Umbau.
- Ob die E2E-Tests aktuell grün sind.
- Der Pfad Cortex-„Start" (§8.7) und die Script-API `vance.workflow` im Detail.
- Vogon als zweite Bindung desselben Runners (außer wo Magrathea-Klassen geteilt sind).

## 8. Tools und Integrationen in Workflows (Entscheidung: Katalog kommt, Vance-weit)

Entscheidung 2026-11-04: Integrationen (Jira, Slack, künftig weitere) sind **Vance-weit**,
nicht Magrathea-spezifisch. Ziel: Workflows benutzen Tools, und **neue Tools funktionieren
ohne Zusatzarbeit** im Workflow. Gelesen: `ToolTaskExecutor`, `mcp-client-oauth.md`,
`tool-availability.md`. Nichts gebaut, nichts getestet.

### 8.1 Anbindung: bereits vorhanden

`tool_task` ruft den normalen `ToolDispatcher` (`tool: <name>`, `params:`). Jedes im
Dispatcher registrierte Tool, auch ein neues, ist ohne Änderung am Schema ein Baustein.
Kein Adapter pro Integration, keine Whitelist, kein Tool-spezifisches Anmelden im Workflow.
Auth und Token-Refresh laufen über den vorhandenen OAuth-Stack.

### 8.2 Was Workflows brauchen, um Tools gut zu nutzen

**A + B. Tools finden, verstehen und Ausgabe weiterverwenden — generisch am Service.**
Zweck: Der Editor soll Autoren beschleunigen (Parameter-Formulare, Vorschläge für
`${state.x.…}`), ohne dass jedes Tool einen Katalogeintrag braucht.

Bestand (geprüft): `ToolSpec` (`vance-api`, mit TypeScript-Generierung) trägt `name`,
`description`, `primary`, `source` (nur `server`/`client`/Plugin), `paramsSchema`
(JSON-Schema der Parameter) und `labels` (`read-only`/`write`). Parameter-Formulare gehen
damit schon. Vorhandene Endpoints sind Verwaltungs-/Insights-Sichten
(`…/insights/tools`, `…/server-tools`); ob sie für Autoren taugen (Berechtigung), nicht
geprüft.

Lücken:
- **Kein Ausgabe-Schema.** `ToolSpec` kennt keins. Im `vance-toolpack` (MCP/REST) habe ich
  **keinen** Code gefunden, der ein MCP-`outputSchema` oder OpenAPI-Response-Schemas liest
  (Suche nach `outputSchema`/`responses` ohne Treffer, nur Transport-Kommentare). Das
  Lesen müsste neu gebaut werden.
- **Keine Service-Gruppierung.** `source` reicht nicht für „Slack → seine Tools".

Vorschlag: optionale Felder an `ToolSpec`: `outputSchema`, `service` (MCP-Server,
REST-Pack, Integration), ggf. `title`/`examples`. Jede `ToolSource` füllt, was sie weiß:
MCP (Input-Schema vorhanden; Output-Schema nach meinem Wissen optional im Protokoll,
nicht gegen die Spec nachgeschlagen), REST-Packs (aus OpenAPI Parameter und Response),
eingebaute Tools deklarieren nach und nach selbst. Unbekanntes bleibt `null`, der Editor
fällt dann auf ein freies Feld zurück. Ein neues Tool braucht damit **keinen**
Katalogeintrag und profitiert automatisch, sobald seine Quelle ein Schema liefert. Der
„Katalog" ist eine Ansicht darüber (Gruppierung, Icon, Anmeldestatus aus D), keine zweite
Pflegestelle. Dazu ein Endpoint für Autoren (Projekt-READ), der `ToolSpec`-Liste mit
Service-Gruppen liefert.

**C. Fehler externer Dienste behandeln.**
Der Executor kennt nur `success`, `permission_error`, `technical_error`. Integrationen
brauchen zusätzlich: Rate-Limit (warten, wiederholen), Token abgelaufen (neu anmelden,
Gate an den Menschen), Dienst down. `tool-availability.md` kennt Outage und Cooldown pro
Scope; eine Verbindung zu `catch:`/`retry:` habe ich nicht gefunden. Gesucht: Vokabular
`MagratheaErrorKind` erweitern, Executor wertet Tool-Verfügbarkeit aus, Retry-Backoff
aus `Retry-After` statt nur fester Sekunden.

**D. Läuft ohne Mensch.**
`tool_task` ruft mit `sessionId=null`, `processId=null`, `userId=startedBy`. Tools mit
`loginScope: project|tenant` laufen unbeaufsichtigt. Bei `loginScope: user` (Default; die
bestehenden Provider Slack/Google kennen nur `USER`) braucht das `runAs` des Triggers
selbst eine Anmeldung. Gesucht: Der Start eines Workflows meldet verständlich, wenn eine
referenzierte Integration für diesen Trigger kein Konto hat, statt erst im Lauf zu
scheitern (Muster wie `RunCapability` für Gates).

**E. Synchroner Aufruf auf der Projekt-Lane.**
`tool_task` läuft synchron auf der Single-Thread-Lane (siehe 3.5). Ein langsamer
Integrations-Call hält andere Magrathea-Schritte des Projekts an. **Gemessen (§3.5): ja, genau
um die Dauer des Aufrufs.** Empfehlung dort und unten, Entscheidung beim User.

### 8.3 Was bewusst nicht gebaut wird

- **Kein Workflow-weites `allowedTools`.** Geprüft: das Feld wird geparst und angezeigt,
  aber nirgends erzwungen (weder im `ToolTaskExecutor` noch im `ToolDispatcher`). Es wird
  auch nicht gebraucht: Beim `tool_task` benennt der Autor das Tool selbst im YAML, beim
  `agent_task` steuert das Recipe die Tools. Das Feld und der „Default-Pool"/
  Drei-Schichten-Text in `workflows.md` §10 versprechen etwas, das nicht existiert und nicht
  nötig ist. Aktion: Spec §10 und das Beispiel-YAML bereinigen (Feld streichen oder als
  nicht umgesetzt kennzeichnen); optional später eine Liste pro `agent_task`-State, falls
  Recipes dafür zu grob sind.
- Keine Metadaten-Pflicht pro Tool („Nebenwirkung", „Login-Scope" als Gate). Neue Tools
  sollen ohne Katalogeintrag nutzbar sein; Metadaten (A, B) sind Komfort, keine Hürde.

### 8.4 Reihenfolge

1. **A + B:** `ToolSpec` um `outputSchema` und `service` erweitern, Quellen füllen (zuerst
   MCP und REST-Packs: Lesen der Ausgabe-Schemas ist neu), Autoren-Endpoint. Grundlage für
   Editor und Slartibartfast.
2. **C:** Fehlerarten erweitern, `retry:` mit `Retry-After`.
3. **D:** Start-Hinweis „Integration hat für diesen Trigger kein Konto".
4. ~~Erste Katalog-Einträge aus dem Bestand (Jira, Slack) beschreiben, nicht neu schreiben.~~ — gebaut am 2026-11-06:
   `_vance/service-catalog/jira.yaml` und `slack.yaml`, ausgeliefert über `workflow-tools` (`workflows.md` §3.3).
5. **E** nach Messung.

### 8.5 Offen

- Wo lebt der Katalog (Dokumente im `_tenant`, Addon, Kit)? Berührt Kits-/Addon-Verteilung
  und das Settings-Panel „Server-Tools".
- Wer pflegt Einträge? Verhältnis zur Produktgrenze aus CLAUDE.md: Der Katalog verbindet
  nach außen, ersetzt keine Fremdsysteme.

### 8.6 Workflow-Vorlagen über Document Templates

Idee: Vorlagen-Bibliothek (n8n/Langdock haben viele Startvorlagen; mitgeliefert ist hier
nur `waterfall.yaml`) über das bestehende System **Document Templates**
(`document-templates.md`) lösen. Gelesen: Spec, nicht den Code.

**Passt gut:**
- Ein Template erzeugt genau ein Dokument; ein Workflow ist ein Dokument
  (`_vance/workflows/<name>.yaml`, Kind `vance-workflow` per `$meta.kind`,
  `workflows.md` §2.5). Body `<name>.tmpl.yaml` mit `$meta: { kind: vance-workflow }`.
- `folder:` in der Definition erzwingt den Zielordner („wenn nur ein Ort richtig ist",
  sonst entstünde eine Datei, die niemand liest) — genau für `_vance/workflows/`.
- Formularfelder (`fields:`) füllen Parameter der Vorlage (Recipe, Kanal, Tool, Prompt),
  dieselbe Form-Engine wie Wizards und Setting-Forms; Pebble rendert den Body.
- Cascade `project → _tenant → classpath:vance-defaults/_vance/templates/`: gebündelte
  Vorlagen aus dem Brain, mandantenweite eigene, projektlokale; Tags (`workflow`) für
  die Auswahl; `availableIn` per Projekt.
- Die Validierung läuft beim Schreiben ohnehin über den `WorkflowKindHandler`.

**Zu prüfen / Grenzen:**
- **Platzhalter-Kollision:** Magrathea nutzt `${params.x}`/`${state.x}` und SpEL
  `#state[...]`; Pebble nutzt `{{ }}`/`{% %}`/`{# #}`. Nach Syntax kein Konflikt, nicht
  ausprobiert. Wo `{{`/`{%`/`{#` im Plan vorkommen müsste, wäre Escaping nötig.
- **Ein Dokument pro Template.** Viele Automationen brauchen mehr: Trigger-Dokument
  (Scheduler/Event/Hook), ggf. Script-Dokumente, Recipes. Das geht über ein Template nicht.
  Optionen: (a) Vorlage nur für den Workflow, Trigger legt der Autor selbst an,
  (b) ein `app:`-ähnlicher Dispatch für „Workflow-Paket" (die Spec kennt `app:` als
  einzige Ausnahme von „ein Dokument"), (c) Kits (`kits.md`) für Mehr-Dokument-Pakete.
  Empfehlung: mit (a) starten, mehr nur bei echtem Bedarf.
- **Auswahl im UI:** der Create-Dialog ist generisch (Tab „Vorlagen"). Für Workflows ein
  gezielter Einstieg („Neuer Workflow aus Vorlage") in Run-Sicht, Flow-Ansicht oder
  Editor; Tags filtern.
- **Wartung:** Vorlagen sind Text, der mit dem Schema (Task-Typen, Recipe-Namen) driftet.
  Ein Unit-Test wie `BundledWorkflowsTest` sollte jede gebündelte Vorlage mit Beispielwerten
  rendern und durch `MagratheaWorkflowLoader.parseYaml` schicken.
- **Inhalt statt Mechanik:** die eigentliche Arbeit ist, gute Vorlagen zu schreiben (zum
  Beispiel: Webhook → Agent → Freigabe → Tool; Cron → Liste verarbeiten; Mail → Triage).
  Mechanik gibt es schon.

## 9. Test und Wiederholung — v2, separat geplant

Entscheidung 2026-11-04: `rerun`, `retry from <state>`, `abort`/`skip task`, Testlauf
(Pinning, Trockenlauf) und Haltepunkte kommen **erst in einer v2** und werden separat
geplant: `planning/archive/magrathea-test-und-wiederholung.md` (dort Bestand der Run-Steuerung,
Entwurf „Wiederholen = neuer verknüpfter Lauf" und Reihenfolge). Voraussetzung aus der
v1-Arbeit: Ausgabe, Dauer und Zeitpunkt pro Schritt in der Run-Sicht (§3.2).

## 10. Nebenbefund: Permission-Thema (separat verfolgen)

Beim Lesen aufgefallen, **nicht** Teil der Workflow-Verbesserung, nur vermerkt:

- `MagratheaWorkflowController.start` übernimmt `startedBy` aus dem Request-Body (Spec:
  „audit hint"); `ToolTaskExecutor` nutzt es als Identität. Nach `permission-system.md`
  §5.2 (`mayActAs`) ist Handeln als höhere Rolle ausgeschlossen, auf diesem Pfad aber nicht
  durchgesetzt. Nicht ausprobiert; WS-Handler nicht geprüft.
- `ToolDispatcher` macht bei leerem `userId` ein `SecurityContext.SYSTEM`. `startedBy` ist
  nullable; der Event-Pfad lehnt ein fehlendes `runAs` bei `workflow:` nicht ab (nur bei
  Recipe). Scheduler ist abgesichert. Hooks und Agent-Tool nicht abschließend geprüft.
- Saubere Richtung (aus dem Gespräch): „wer hat gestartet" (Audit, aus dem JWT) von „als wer
  laufen die Tools" trennen; Letzteres über `runAs` + `privileged` am Workflow-Dokument
  (Muster aus `permission-system.md` §6).
