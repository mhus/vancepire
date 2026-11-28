# Trillian Gesprächsköpfe — Implementierung (Phase 1)

Stand 2026-10-13 (überarbeitet: Kopf als Frankie-Fork statt control-Engine;
danach Review-Runde, siehe „Review-Fixes").
Plan: `../planning/archive/trillian-exposure.md`, Spec:
`specification/public/trillian-engine.md` §6f.

Phase 1 des Exposure-Plans: die MultiHead-Mechanik. Eine MultiHead-Nature
(`colin`) beantwortet jeden Diskussions-Thread an ihrem Account mit einem
eigenen Gesprächskopf-Process; der Loop sieht von Gesprächen nur die
strukturierten Tasks. Exposure (Config, Gate, Türen, Directory) ist Phase 2
und fehlt noch — die Mechanik ist da, aber jeder Beitrag eines
Tenant-Mitglieds an einen colin-Account weckt einen Kopf.

## Wo was liegt

| Thema | Klasse(n) |
|---|---|
| Kopf-Engine (Frankie-Fork) | `TrillianHeadEngine extends FrankieEngine` (Nahtstellen: `allowedTools()`, `toolPoolLabels()`, `roles()`, `defaultPromptPath()`/`engineFallbackPrompt()`, `systemPromptAddendum`, `renderForLlm`, `persistUserInputAndCollectExtras`) |
| Kopf-Prompt | `vance-defaults/_vance/prompts/trillian-head-prompt.md` (Gesprächsdoktrin, Engine-Default) |
| Kopf-Lebenszyklus, Sweep-Enden | `TrillianHeadService` |
| Beitrag-Weckung | `TrillianThreadListener` (auf `MaximegalonMessageEvent` / `MaximegalonCreatedEvent`), Event in `MaximegalonService.postMessage` |
| Sweep-Takt | `TrillianHeadSweepTick` (Home-Pod der Hubs, `vance.trillian.head.sweep-interval-ms`, Default 60 s) |
| Nature-Achse | `TrillianNatureMultiHead` (abstrakt), `TrillianNatureColin` |
| Interface-Hooks | `TrillianNature`: `headRecipe()`, `headSystemAddendum()` (MultiHead `final`: Persona + `headPromptAddendum()`), `headLimit()`, `headConcluded()` + `HeadConclusion` |
| Kopf-Recipe | `vance-defaults/_vance/recipes/trillian-head-colin.yaml` (dazu `trillian-colin`, `-user-`, `-worker-`) |
| Task-Rückfluss | `TrillianInternalApi` (`enqueueTask` mit `replyTo`, `recordReplyTo`/`peekReplyTo`/`consumeReplyTo`/`pruneRepliesTo`, Rolle `ROLE_TASK_REQUESTER`), `TrillianUserEngine.recordReplyAddresses`, `tools/Task{Enqueue,Complete,Failed,NeedsInput}Tool` |
| Atomare Einträge | `ThinkProcessService.setEngineParamEntry` (`$set`/`$unset` auf `engineParams.<key>.<entry>`) — Attribute und `taskReplies` |
| Trillian-Ende | `TrillianSessionLifecycleHook` (archiviert offene Gespräche für MultiHead-Naturen) |

Tests: Unit `TrillianHeadEngineTest` (Rendering, Prompt, Rolle),
`TrillianHeadServiceTest`, `TrillianThreadListenerTest`,
`TrillianTaskReplyRoutingTest`, `TrillianPeerAttributeTest`,
`TrillianNatureMultiHeadTest`, `ThinkProcessServiceTest` (Eintrags-Write); E2E `qa/ai-test` `TrillianExposureE2ETest`
(it-Lane, ScriptedAiProvider — Kopf/Loop/Control je eigenes scripted Modell),
`TrillianNatureAxisE2ETest` (beide Achsen-Seiten).

## Entscheidungen

**Der Kopf ist eine eigene Engine: `extends FrankieEngine`.** Derselbe
Fork-Ansatz wie `TrillianWorkerEngine`, von der anderen Seite: Frankies
Loop-Form (drainPending → LLM → Tools → natural-stop → **IDLE**, kein
Terminations-Tool — der Kopf endet mit seinem Thread, nicht per Werkzeug),
mit der Gesprächsfläche statt der Arbeitsfläche. Der erste Bauversuch lief
auf der `trillian-control`-Engine + Recipe + `ensureUserLoop`-Gate; der Fork
ist die ehrlichere Form — kein Gate gegen Pair-Bootstrap, keine
Recipe-Remove-Liste gegen die control-Toolset-Reste, sondern eine Engine,
deren `allowedTools()` *ist*, was ein Gespräch ist: `thread_get`,
`thread_message_add`, `inbox_archive`, `task_enqueue`, Discovery,
Scratchpad — und seit 2026-10-14 die Hub-Dokumente (lesen und schreiben,
mit den WRITER-Rechten des Accounts) plus Recherche (der Kopf schaut selbst nach; an den Hub gebunden über
`ThinkEngine.confinedToOwnProject()`, kein Worker-Pool — siehe trillian-engine
§6f). Die Doktrin ist das Engine-Prompt (`trillian-head-prompt.md`),
das Recipe (`trillian-head-colin`) pinnt nur Nature und Modell.

**Fünf Nahtstellen des Forks, keine berührt Frankies Protokoll.**
(1) Oberfläche/Rolle: eigene `allowedTools()`, kein Worker-Pool
(`toolPoolLabels()` leer — sonst demotierte Frankies Pool die Thread-Tools),
und die Rolle `trillian-task-requester`, auf die `task_enqueue` gegatet ist
und die Control ebenfalls trägt. (1b) Prompt: eigenes Engine-Prompt statt
Frankies Worker-Prompt, plus `systemPromptAddendum` = Nature-
`headSystemAddendum` (Persona vom Loop + `headPromptAddendum`).
(2) `renderForLlm`: Beiträge sind fremder Text mit Autor (Provenance-Note +
«…», wie der Session-Reply-Pfad), Task-Ergebnisse tragen das volle
`result`/`reason` (der Kopf schreibt es in seinen Thread — die gekürzte
Headline ist ein Label, nicht der Inhalt). (3)
`persistUserInputAndCollectExtras`: ein Gespräch lebt über Turns, also
werden Steer-Messages als Chat-History persistiert (derselbe §10-Kontrakt
wie beide Trillian-Engines); ein Worker-Task ist turn-lokal, Frankie
persistiert seine Extras bewusst nicht — der Fork muss das überschreiben.
(4) `onNaturalStop` (seit 2026-10-14): der Abschlusstext eines Turns wird als
Beitrag in den Thread gepostet — einmal, ohne Reasoning-Markup. Live gingen
Antworten verloren, die das Modell als Klartext schrieb.

**Der Sweep ist die einzige Schließ-Stelle — kein Archiv-Event.** Der Kopf,
der seinen Thread im Turn archiviert, darf nicht synchron aus seinem eigenen
Tool-Call geschlossen werden (Status weg unter dem laufenden Turn). Der
Sweep schließt (bis 60 s später, bis zum nächsten Takt), idempotent per
Status-Check, und feuert `headConcluded` genau einmal — der auch der Ort für
eine künftige „eine Zeile an Control" ist. Derselbe Durchlauf trägt die
mechanischen Enden: Nachrunde + Fallback bei unbeantworteten Beiträgen,
Limit-Nudge ~480 / mechanischer Schluss ~495 (Wand: `MAX_MESSAGES` = 500),
Leerlauf (nichts geschuldet, Kopf läuft nicht, keine offene Aufgabe, Fenster
seit letztem Beitrag oder Kopf-Turn abgelaufen — Default 1 h, Property
`vance.trillian.head.idle-ms`, pro Trillian `idleMinutes`).

**`replyTo` ist der Auftraggeber.** `task_enqueue` hängt die eigene
Process-Id an; ist sie der Peer des Loops (Control), fällt sie weg — dessen
Ergebnisse gehen ohnehin dorthin, ein Eintrag wäre nur Ballast. Die Zuordnung
wird **beim Drain im Loop** aufgezeichnet (`engineParams.taskReplies`), ein
Task, der über einen Loop-Neubau verloren geht, verliert die Adresse mit dem
Inbox, aus der er kam.

## Review-Fixes (2026-10-13)

Nach dem Fork-Umbau, aus dem Code-Review:

- **Kopf-Prompt war Frankies Worker-Prompt.** APPEND legte die Kopf-Doktrin
  hinter „You are Frankie … not a chat partner … don't ask clarifying
  questions" — das Gegenteil eines Gesprächs; der scripted E2E fängt so etwas
  nicht. Jetzt: eigenes Engine-Prompt über die neue Frankie-Nahtstelle
  `defaultPromptPath()`.
- **Persona fehlte im Kopf.** Die Kopf-Verzweigung hing an
  `controlPromptAddendum`, das nur die Control-Engine ruft — nach dem Fork
  totes Holz. Jetzt `headSystemAddendum` (eigener Hook, MultiHead `final`),
  von der Kopf-Engine über `systemPromptAddendum` angehängt.
- **Rolle `trillian-control` am Kopf** gab per Rolle alle `user_*` frei
  (nur die Membership hielt sie fern, ein `allowedToolsAdd` hätte gereicht).
  Jetzt eigene Rolle `trillian-task-requester` für `task_enqueue`.
- **Geschlossener Kopf blockierte seinen Thread für immer** — Prozessnamen
  sind pro Session eindeutig, auch CLOSED. Jetzt `-2`, `-3`, … und Join über
  den Marker; ein Namens-Race übernimmt den Kopf des Gewinners
  (`DuplicateKeyException` mitgefangen, nicht nur die Exists-Prüfung).
- **Gespräche über dem Kopf-Limit blieben ohne Antwort** — der Sweep brach
  bei „kein Kopf" ab. Jetzt: pro Runde neu zustellen, nach dem
  Reminder-Fenster im Thread ablehnen.
- **`taskReplies` per Ganz-Map-Write**, parallel zu Controls Attribut-Writes
  auf derselben Map → verlorene Updates. Beide Seiten schreiben jetzt nur
  Einträge atomar (`setEngineParamEntry`).
- **`headConcluded` kannte praktisch nur `COMPLETED`.** Jetzt legt der Sweep
  die Ursache als Marker an den Kopf, bevor er archiviert; kopflose Gespräche
  und das Trillian-Ende melden direkt.
- **`task_needs_input` verbrauchte die Adresse** — jetzt `peekReplyTo`; was
  liegen bleibt, räumt das Schließen des Kopfes ab (`pruneRepliesTo`).

## Fallstricke aus dem Bau

- **Worker-deferred gebaute Tools braucht ein `allowedToolsAdd` im Recipe,
  um primary zu werden.** Die Thread-Tools deklarieren `deferred() == true`
  (adam §7.2), die Recipe-Engine-Oberfläche macht sie nicht primary — die
  erste E2E-Runde antwortete mit dem Antwort-Tool hinter der
  Discovery-Wand. `trillian-head-colin.yaml` führt deshalb die vier
  Gesprächs-Tools als `allowedToolsAdd` (Klassifikation), obwohl die Engine
  sie längst kennt (Membership).
- **`requiresEngineRoles` ist eine UND-Verknüpfung.** „control ODER head"
  als Zwei-Elemente-Set ist dort nicht ausdrückbar (das Set fordert beide
  Rollen). Nicht die Control-Rolle an den Kopf hängen (die gibt `user_*`
  frei), sondern eine gemeinsame Rolle schneiden, die beide tragen:
  `trillian-task-requester`.
- **`engineParamOverrides` kann an frisch geladenen Prozess-Dokumenten null
  sein.** Der Sweep liest Köpfe, die er nie geschrieben hat — Marker-Zugriff
  null-sicher (`TrillianHeadService.overrideOf`).
- **Ein scripted E2E braucht die Aliase vor dem Bootstrap, auf
  Tenant-Ebene** (`_tenant`-Projekt-Scope): das Modell-Gate des Loops löst
  beim Bootstrap, der Kopf beim Spawn — beide vor dem ersten Turn.
  `TrillianExposureE2ETest` zeigt das Muster (drei Queues: head/loop/control).
- **`ScriptedAiProvider.enqueueAction` + ein Text-Reply pro Turn**: ein Turn
  endet erst bei einer Antwort ohne Tool-Call — jede Kopf-Aktion braucht ein
  Text-Reply dahinter, sonst frisst der Turn die nächste Aktion der Queue.
- **Task-Ids im E2E aus der Loop-Chat-History lesen** (gerendertes
  `<process-event taskId="…">`), nicht aus der Inbox: drained Messages sind
  TTL-begrenzt, Chat-History nicht; die Regex sucht nach `Task request`
  (humanSummary), nicht nach dem Payload-Schlüssel.
- **`listTaskWorkers` filtert Köpfe** — sonst stünden Gespräche in
  „laufende Task-Worker" von `//trillian info` und der Insights-Sicht.
- **Der Kopf wird IDLE gesetzt, nie `start()` aufgerufen** — `start()` wäre
  ein Gruß-Turn mit Tokenkosten; der erste Turn ist der Beitrag, der die
  Zustellung auslöst.
