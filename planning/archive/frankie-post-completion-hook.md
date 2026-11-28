# Frankie — Post-Completion Hook

> Status: **DRAFT 2026-06-25.** Backlog. Erweiterung der Frankie-Engine
> um einen optionalen Folge-Process-Spawn zwischen Natural-Stop und
> IDLE-Return. Vorbild: Pi's Subagent-Pattern
> (`packages/coding-agent/examples/extensions/subagent/`,
> Workflow-Preset `/implement-and-review`) — dort sind die Folge-Agenten
> rein Markdown-Agenten + Prompt-Templates, keine Kernel-Komponente.
> Hier dieselbe Idee in Vance umgesetzt über das Recipe-System, ein
> **einziger** neuer Hook-Point in der Engine.
>
> **Vision.** Wenn der Worker glaubt fertig zu sein, bekommt er optional
> einen **Hook-Process** vorgesetzt, bevor der Turn nach außen als
> IDLE/DONE sichtbar wird. Was dieser Hook-Process tut, entscheidet das
> referenzierte Recipe — Code-Review ist nur **eine** Anwendung. Weitere
> realistische Szenarien: Summarize-to-Memory, Verify-by-Test,
> Security-Audit, Log-to-Ticket-System, Style-Check. Der Hook ist
> bewusst neutral: er spawnt einen Child-Process und wartet auf dessen
> Outcome — was *fachlich* passiert, ist nicht Engine-Kern.
>
> Hook-Recipe ist selbst ein Frankie-Recipe — der User kann sein
> eigenes schreiben, Modell und Manuals frei wählen, ohne Brain-Code
> anzufassen. Kein neues Engine-Konzept, kein Hook-Framework à la
> Claude Code (siehe `planning/archive/brain-hooks.md` für den großen Wurf —
> der ist hier bewusst zu viel).
>
> Auslöser: Diskussion 2026-06-25, "wie macht Pi das, und wie kommen
> wir an etwas Vergleichbares ohne hartcodierte Folge-Logik".

## 1. Motivation

Frankie hat heute vier Stop-Pfade (Natural / `_terminate` / External /
Safety-Net) — alle **hartcodiert** in `FrankieEngine.runTurn`
(`vance-brain/.../frankie/FrankieEngine.java` Z. 384–545). Es gibt
**keine** Möglichkeit, "wenn fertig: noch einen zweiten Blick / einen
Summary / einen Test" ohne Engine-Patch zu konfigurieren.

In Pi ist das anders gelöst:

| Mechanismus | Wo | User-erweiterbar? |
|---|---|---|
| Folge-Agent (Reviewer, Tester, Summarizer …) mit eigenem Prompt/Tool-Set | `.pi/agents/<name>.md` | **ja**, reines Markdown |
| Worker → Folge-Agent → Worker als Workflow | Prompt-Preset (z.B. `/implement-and-review`) | **ja**, Prompt-Template |
| Folge-Agent wird via Subagent-Tool gespawned | Kernel-Tool, nicht Folge-spezifisch | n/a |

Pi hat **kein** Engine-Konzept für "was nach Done passiert" — der
Mechanismus fällt aus Subagent-Spawning + Workflow-Templating heraus.
Vance hat dieselben Bausteine (Recipe-System, `process_create`-Tool,
Inbox/ProcessEvent), nur fehlt der **Trigger**: heute muss der LLM
selbst daran denken, vor seinem letzten Wort einen Folge-Process zu
spawnen. Macht er nicht zuverlässig.

**Ziel:** Engine spawnt den Hook-Process deterministisch, sobald der
LLM Natural-Stop signalisiert. Welches Recipe, mit welchem Modell, mit
welcher Frage — entscheidet das Worker-Recipe per Config.

## 2. Was das ist (und was nicht)

**Ist:**

- Ein **einziger** neuer Hook-Point in `FrankieEngine` zwischen
  Natural-Stop und IDLE-Return.
- Recipe-konfiguriert pro `frankie`-Recipe (`coding`, später
  `frankie-fook-upstream`, …).
- Round-Cap zur Schleifen-Verhinderung (`maxRounds` in Recipe).
- **Anwendungs-neutral.** Engine kümmert sich nur um *spawnen* und
  *auf Outcome warten*. Was der Hook-Process fachlich tut (Review,
  Summary, Test, Audit, Log), bestimmt das referenzierte Recipe. Eine
  konkrete Outcome-Konvention (`approve`/`reopen` mit `followUp`) wird
  in §6 für die **Code-Review-Anwendung** gezeigt — andere Anwendungen
  bringen ihre eigene Outcome-Sprache mit oder kommen ohne aus.

**Ist nicht:**

- Kein generisches Hook-Framework. Dafür gibt es `planning/archive/brain-hooks.md`.
- Keine Multi-Stage-Chains (Hook-A → Hook-B → Worker). Wer das will,
  baut es im Hook-Recipe via `process_create` selbst.
- Keine Engine-übergreifende Lösung. Marvin / Vogon haben eigene
  Phasen-Konzepte — der Hook hier ist Frankie-lokal, weil Frankie
  endless-by-design ist und kein eingebautes Gate hat.
- Kein Pi-Style Hook-System mit `before_provider_request` etc. Das ist
  Option C aus der Diskussion, deutlich größerer Surface.
- **Keine fest verdrahtete Bedeutung.** Der Engine entscheidet **nicht**,
  was der Hook-Process zurückliefert — er rendert nur das Outcome als
  ProcessEvent in die Inbox, der Worker-LLM interpretiert es.

## 3. Recipe-Schema

Neues optionales Top-Level-Feld in `frankie`-Recipes:

```yaml
# coding.yaml (Beispiel, additiv) — Anwendung "Code-Review"
postCompletionHook:
  recipe: code-review          # Recipe-Name des Hook-Process (muss engine=frankie sein)
  trigger: naturalStop         # naturalStop | terminate | both
  maxRounds: 2                 # Round-Cap; default 1; 0 = aus
  goalTemplate: |              # Pebble — Variablen siehe §5
    Review the work just finished by a sibling worker.

    Original task:
    {{ originalGoal }}

    Worker's final answer:
    {{ finalText }}

    Decide: approve(summary="...") or reopen(reason="...", followUp="...").
```

Das exakt selbe Schema deckt andere Anwendungen ab — nur Recipe und
Template ändern sich:

```yaml
# Anwendung "Summarize-to-Memory" — Hook-Process schreibt einen
# Insight ins Long-Term-Memory und terminiert ohne Reopen-Loop.
postCompletionHook:
  recipe: memory-summarize
  trigger: naturalStop
  maxRounds: 1
  goalTemplate: |
    Extract durable insights from this finished task and persist
    them via the memory_* tools.
    Worker's final answer: {{ finalText }}
```

```yaml
# Anwendung "Verify-by-Test" — Hook-Process generiert/läuft einen
# Test der die Behauptung des Workers prüft.
postCompletionHook:
  recipe: verify-by-test
  trigger: naturalStop
  maxRounds: 2
  goalTemplate: |
    The worker claims this task is done. Write/run a test that
    verifies the claim. Report PASS or FAIL with details.
    Worker's final answer: {{ finalText }}
```

**Felder:**

| Feld | Pflicht | Default | Semantik |
|---|---|---|---|
| `recipe` | ja | — | Hook-Process-Recipe-Name. Muss existieren, muss Frankie-Engine nutzen, darf `postCompletionHook` **nicht** selbst gesetzt haben (sonst Endlosrekursion — RecipeLoader-Fail-Fast). |
| `trigger` | nein | `naturalStop` | Wann der Hook feuert. `terminate` ist selten gewollt — Tool-Terminate bedeutet *bewusster* Done-Signal des LLM. |
| `maxRounds` | nein | `1` | Maximale Anzahl Hook-Runden pro Worker-Process-Lifetime. Tracked als `frankie.postCompletionHookRounds` im `ThinkProcessDocument.metadata`. |
| `goalTemplate` | nein | Engine-Default | Pebble-Template für das Hook-Process-Goal. Falls weggelassen, generischer Fallback (siehe §5). |

**Validierung (fail-fast beim Recipe-Load):**

- `recipe` referenziert ein existierendes Recipe → `RecipeRegistry.requireRecipe`
- Referenziertes Recipe hat `engine: frankie` → keine Cross-Engine-Hooks
  v1 (Marvin als Hook-Process denkbar, aber Lifecycle-Owner klärt sich
  dann anders — verschoben)
- Referenziertes Recipe hat selbst kein `postCompletionHook` → kein
  transitiver Loop
- `goalTemplate` rendert (Pebble-Compile-Check, analog
  `promptPrefix`-Validation)

## 4. Hook-Point im Code

Eine Änderung in `FrankieEngine.runTurn`. Der relevante Block heute
(L463–480, Natural-Stop):

```java
if (!reply.hasToolExecutionRequests()) {
    String finalText = reply.text() == null ? "" : reply.text();
    if (finalText.isBlank()) {
        // ... model-collapse handling, BLOCKED, return
    }
    persistAssistantReply(process, chatLog, ctx, finalText, drained, tools, toolsThisTurn);
    log.info("Frankie id='{}' natural stop ...", process.getId(), ...);
    exitStatus = ThinkProcessStatus.IDLE;
    return;
}
```

**Neuer Block** (zwischen `persistAssistantReply` und `exitStatus = IDLE`):

```java
if (postCompletionHookConfig != null
        && postCompletionHookConfig.triggersOn(NATURAL_STOP)
        && postCompletionHookRounds(process) < postCompletionHookConfig.maxRounds()
        && !hasPendingHookEvent(drained)) {
    spawnHookProcess(process, postCompletionHookConfig, finalText, ctx);
    incrementPostCompletionHookRounds(process);
    exitStatus = ThinkProcessStatus.IDLE;   // wait for hook ProcessEvent
    return;
}
```

**Wichtige Punkte:**

- `hasPendingHookEvent(drained)` verhindert Doppel-Spawn: wenn der
  aktuelle Turn schon durch einen Hook-`ProcessEvent` ausgelöst wurde
  (dieser Turn ist die *Reaktion* auf den Hook), kein neuer Spawn.
- `postCompletionHookRounds` ist ein `int` im
  `ThinkProcessDocument.metadata`. Kein neues Feld, keine Migration.
  Atomares Inkrement via
  `ThinkProcessService.incrementMetadataCounter(...)` (Pattern existiert
  bereits für Token-Counter).
- `spawnHookProcess` nutzt den **identischen** Code-Pfad wie das
  `process_create`-Tool — kein neuer Service, keine neue WS-Message.
  Hook-Process ist normaler Child-Process mit
  `parentProcessId = worker.getId()`.
- Beim Spawn wird `goalTemplate` mit Pebble gerendert und als
  initiales `UserChatInput` in die Hook-Process-Inbox gelegt.
- `ParentNotificationListener` (existiert) emittiert beim Hook-Process-
  DONE automatisch einen `ProcessEvent` an unsere Inbox. Beim nächsten
  `runTurn` sieht der Worker diesen Event in `drainPending` — kein
  spezielles Wakeup nötig, der Lane-Mechanismus tut es schon.

**Optional (Phase 2):** Symmetrischer Hook bei `_terminate`
(L518–541), falls `trigger: terminate` oder `both`. Defensiv default
`off`, weil Tool-Terminate konventionell *bewusstes* Done ist.

## 5. Pebble-Variablen für `goalTemplate`

Analog zur Recipe-`promptPrefix`-Rendering (siehe
`specification/public/recipes.md` §5). Verfügbar:

| Variable | Quelle |
|---|---|
| `finalText` | Letzter Natural-Stop-Text des Workers |
| `originalGoal` | Erstes User-Input des Workers (aus `chatLog.activeHistory`) |
| `chatHistoryText` | Vollständige Chat-History des Workers, plain text |
| `engine`, `recipe`, `model`, `tier`, `lang` | Standard-Pebble-Vars wie in `PromptContextBuilder` |
| `roundIndex` | `postCompletionHookRounds` vor dem Inkrement (0-basiert) |
| `tenantId`, `projectId`, `sessionId` | aus dem Process |

Default-`goalTemplate` (Engine-Fallback, falls Recipe keinen liefert):

```
The sibling worker just signaled natural stop on its task.

Original task:
{{ originalGoal }}

Worker's final answer:
{{ finalText }}

Perform your configured follow-up action and terminate with a
clear outcome. Use your recipe's task-complete tool to signal done.
```

Der Default ist bewusst **anwendungs-neutral** formuliert ("perform
your configured follow-up action") — Code-Review-spezifischer Text
gehört in den Recipe-`goalTemplate`, nicht in den Engine-Default.

## 6. Outcome-Konvention (anwendungs-spezifisch, nicht Engine-Vertrag)

Der Hook-Process ist ein normaler Frankie-Process. Er **muss**
`_terminate`-Mechanik nutzen, sonst läuft er endlos. Was er an
strukturierten Daten im Tool-Result mitliefert, ist **Anwendungssache**
— Engine reicht alles unverändert in den `ProcessEvent.metadata` durch.

**Beispiel: Code-Review-Anwendung.** Konvention auf dem Termination-
Tool des `code-review`-Recipes:

```json
{
  "_terminate": true,
  "outcome": "approve",     // oder "reopen"
  "summary": "...",         // bei approve
  "reason": "...",          // bei reopen
  "followUp": "..."         // bei reopen — wird zum Worker-Steer
}
```

Andere Anwendungen sehen anders aus, z.B.:

| Anwendung | Outcome-Felder |
|---|---|
| `code-review` | `outcome=approve\|reopen`, `summary`, `reason`, `followUp` |
| `memory-summarize` | `outcome=stored`, `memoryId`, `chars` |
| `verify-by-test` | `outcome=pass\|fail`, `testFile`, `failures[]` |
| `security-audit` | `outcome=clean\|flagged`, `findings[]` |

`ParentNotificationListener.enrichWithLastReply` zieht heute schon den
letzten Assistant-Text in den `ProcessEvent.humanSummary`. Ergänzung:
das **gesamte** Tool-Result-Map des terminierenden Tool-Calls wird ins
`ProcessEvent.metadata` durchgereicht — kein Whitelist, kein
Engine-spezifisches Mapping. Der Worker-LLM sieht den Event in
`renderForLlm` (L882–894, `<process-event>`-XML) und entscheidet selbst
wie er reagiert. Pattern ist analog zu Skills: Engine stellt nur die
Pipe bereit, Semantik kommt aus dem Recipe.

**Wer triggert den nächsten Worker-Turn nach Hook-Outcome?** Niemand
explizit — der `ProcessEvent` landet via die existierende Inbox in
`pendingMessages`, der Lane-Drain weckt den Worker, `drainPending` im
nächsten `runTurn` liefert ihn. Out-of-the-box-Mechanismus, kein
neuer Code.

**Wer schließt den Worker, wenn der Hook-Process "alles ok" sagt?**
Auch niemand — der Worker sieht den Event, der LLM produziert eine
kurze Bestätigung, **Natural-Stop wieder**. Diesmal greift der Hook
nicht mehr (`postCompletionHookRounds >= maxRounds`), und der Process geht
regulär nach IDLE. Saubere Symmetrie, keine Status-Sonderbehandlung.

## 7. Beispiel-Recipe `code-review` (bundled mit Vance)

Eine konkrete Anwendung, die mit Vance ausgeliefert wird, um das
Pattern produktiv zu demonstrieren. Liegt unter
`vance-brain/src/main/resources/vance-defaults/_vance/recipes/code-review.yaml`.
Skizze:

```yaml
title: "Code Review"
listed: true
description: |
  Reviewer-Worker — looks at a sibling Frankie's final answer and
  either approves it or asks for a fix. Lightweight: no file edits,
  read-only access to the project files via file_read / file_grep.
engine: frankie

allowedToolsAdd:
  - file_read
  - file_grep
  - file_list
  # plus the recipe's task-complete tool (Phase 2 — see §8)

params:
  model: default:fast
  manualPaths:
    - _vance/frankie/manuals/
    - _vance/manuals/
  promptPrefix: |
    You are a code reviewer. You did not write the work — your job
    is to read the worker's final answer and decide:

    - **approve** if the answer addresses the original task and has
      no obvious correctness, security, or style issues.
    - **reopen** if there is a concrete problem worth fixing.

    Be terse. Don't restate the work. Don't propose deep rewrites —
    that's the worker's job after `reopen`. One reopen-cycle should
    suffice for typical tasks; if you can't decide in two passes,
    approve with a caveat in the summary.

    Signal your decision via the task-complete tool with
    outcome=approve or outcome=reopen.

tags:
  - hook-process
```

User-Override: Tenant kann eigenes `code-review` unter `recipes/`
(Mongo-Collection) ablegen — Cascade Project → Tenant → Bundled
übernimmt. Keine Engine-Änderung nötig, um Modell, Manuals, Prompt zu
tauschen. Selbe Logik gilt für weitere Bundled-Recipes (`memory-summarize`,
`verify-by-test`, …), wenn die später aufgenommen werden.

## 8. Termination-Tool für Hook-Processes

Heute hat Frankie kein generisches Termination-Tool im Engine-Default
(`ENGINE_DEFAULT_TOOLS` in `FrankieEngine.java` Z. 125–162) —
`_terminate` wird über Recipe-spezifische Tools (`frankie_task_complete`
für coding, eigene für fook-upstream) gesetzt. Hook-Process-Recipes
brauchen dasselbe Pattern.

**Optionen:**

- **A. Pro-Anwendung dediziertes Tool.** Beispiel für Code-Review:
  `code_review_decide(outcome, summary, reason, followUp)` — sauber
  typisiert, klare Validierung. Andere Anwendungen bringen ihre eigene
  Variante (`memory_summarize_done`, `verify_test_done`, …).
- **B. Convention auf existierendem `frankie_task_complete`** —
  zusätzliches optionales `outcome`-Feld + freie Map. Kein neuer
  Tool-Code, aber Schema wird unschärfer.

**Empfehlung A** für die Bundled-Anwendungen (Code-Review,
Memory-Summarize, Verify-by-Test). Lohnt sich, weil das Tool-Schema dem
LLM beim Wählen hilft (`outcome` als Enum, Pflichtfelder pro Outcome).
Tool-Description erklärt das Outcome-Modell einmalig — keine
Wiederholung in jedem Hook-Prompt nötig.

**Naming-Konvention:** Hook-Process-Tools tragen den Anwendungs-Präfix
(`code_review_*`, `memory_summarize_*`), **nicht** den Engine-Namen
(`frankie_*`) und **nicht** "hook" (`hook_*`) — letztere wären
generisch über mehrere Anwendungen und das wäre das Engine-Konzept,
das wir explizit nicht haben wollen.

## 9. Loop-Prevention

Mehrere Schichten gegen Endlosrekursion:

1. **Recipe-Load-Time:** Hook-Recipe darf selbst kein `postCompletionHook`
   haben (siehe §3).
2. **Round-Cap:** `maxRounds` (default 1) limitiert pro Worker-Process.
3. **Reentry-Guard:** `hasPendingHookEvent(drained)` — wenn der aktuelle
   Turn durch einen Hook-Event ausgelöst wurde, kein neuer Spawn.
4. **Spawn-Tree-Depth:** Hook-Process wird mit `parentProcessId = worker`
   gespawnt; wenn der Hook-Process selbst `process_create` ruft, baut er
   einen Sub-Worker auf, der **nicht** wieder gehookt wird (Hook-Recipe
   hat kein `postCompletionHook`).
5. **Wallclock-Sicherheitsnetz** bleibt aktiv für jeden Process
   unabhängig (existiert schon).

## 10. Edge Cases

| Fall | Verhalten |
|---|---|
| Hook-Process crasht / Wallclock | Worker bekommt `ProcessEvent` mit `type=ERROR` / `STOPPED`. LLM sieht den Event, kann reagieren oder seinerseits natural-stoppen (kein neuer Hook-Spawn, Round-Cap greift). |
| Worker ist `hiddenFromUi` (Trillian-User) | Hook-Spawn funktioniert genauso. Kein Special-Casing. |
| Worker ist selbst Child eines anderen Workers | Hook greift unabhängig — jedes Frankie-Process mit `postCompletionHook` im Recipe spawnt seinen eigenen Hook. Saubere Komposition. |
| Worker hatte Tool-Terminate mit `trigger: naturalStop` | Hook greift **nicht** — Tool-Terminate ist ein anderer Pfad. Recipe muss `trigger: both` setzen, wenn auch Tool-Terminate gehookt werden soll. |
| Empty LLM response (Model Collapse, L466–474) | BLOCKED-Pfad — Hook greift **nicht**. Kaputtes Modell soll nicht noch ein zweites Modell beschäftigen. |
| Process via External-Interrupt suspended während Hook-Process läuft | Hook-Process läuft weiter (eigene Lane, eigener Status). Wenn er fertig wird, landet der Event in der suspendeten Worker-Inbox, wird beim Resume gedraint. Standard-Verhalten. |

## 11. Was NICHT zum v1 gehört

- **Cross-Engine-Hooks** (Marvin als Hook-Process, Vogon als
  Hook-Process). Sinnvoll, aber Engine-übergreifender Lifecycle-Vertrag
  muss vorher geklärt sein.
- **Mehrere Hook-Processes parallel.** Recipe-Feld ist `recipe: …`
  (Singular). Wenn jemand Hook-Diversity will: ein Meta-Hook-Recipe
  schreibt, das selbst weitere Hooks per `process_create` spawnt.
- **Hook-Process mit Schreibrechten auf Worker-State.** Hook-Processes
  liefern nur Outcome zurück, sie schreiben nicht direkt im
  Worker-Document.
- **UI für Hook-Outcomes.** Hook-Events laufen durch die existierende
  Chat-UI (als Process-Event-Block sichtbar). Eigenes Panel später,
  wenn das Pattern produktiv ist.
- **Metriken.** Trivialer Counter `vance.frankie.postcompletionhook` mit
  Tag `recipe=<hook-recipe>`, `outcome=<from-metadata>` über den
  existierenden `MetricService` — kommt mit, kein eigenes Subsystem.

## 12. Implementierungs-Schnitt (geschätzt)

| Teil | Aufwand | Datei(en) |
|---|---|---|
| Recipe-DTO-Erweiterung + YAML-Parsing | klein | `vance-brain/.../recipe/RecipeDocument.java`, `RecipeLoader` |
| Recipe-Load-Validierung (Loop-Prevention) | klein | `RecipeRegistry` / `RecipeLoader` |
| `postCompletionHookConfig` aus Process auflösen | klein | neuer Record `FrankiePostCompletionHookConfig` |
| Hook-Block in `FrankieEngine.runTurn` | klein | `FrankieEngine.java` (~30 LOC um L478) |
| `spawnHookProcess`-Helper + `goalTemplate`-Rendering | klein-mittel | neue Methode, Pebble-Renderer-Reuse |
| `ParentNotificationListener` Metadata-Durchreichung | klein | bestehender Listener, Map-Erweiterung |
| `code_review_decide`-Tool (§8 Option A, erste Bundled-Anwendung) | klein | neue Datei + Test |
| Default-Recipe `code-review.yaml` + Prompt | mittel | hauptsächlich Prompt-Design |
| Manual für Code-Review-Hook (`frankie/manuals/code-review.md`) | klein | unter `_vance/frankie/manuals/` |
| E2E-Test in `qa/ai-test/` | mittel | braucht LLM-Credentials, **opt-in** |
| Spec-Doc `specification/public/frankie-engine.md` Update | klein | §X "Post-Completion Hook" |

**Gesamtsumme grob:** 1–2 Tage fokussierte Arbeit für Engine + erste
Anwendung (Code-Review); E2E-Test separat. Weitere Anwendungen
(Memory-Summarize, Verify-by-Test) sind reine Recipe-Arbeit.

## 13. Offene Fragen

1. **`maxRounds` Default = 1 oder 2?** 1 ist konservativ (Worker →
   Hook → done), 2 erlaubt Worker → Hook(reopen) → Worker(fix) →
   Hook(approve) im Code-Review-Fall. Tendenz: 1, weil der
   Recipe-Autor explizit höher stellen muss, wenn er Wiederholung will.
2. **Soll der Worker beim Outcome automatisch RUNNING gehen oder
   IDLE bleiben und auf User-Steer warten?** Auto-RUNNING ist
   Pi-Verhalten und entspricht dem Sinn der Übung — der Worker hat
   neue Inbox-Items, soll sie verarbeiten. Halte Auto-RUNNING.
3. **Soll Recipe-Validation einen `engine: frankie`-Check machen
   oder generisch jeden Engine erlauben?** v1 hart auf Frankie, weil
   andere Engines kein `_terminate`/Outcome-Pattern haben.
4. **Hook-Process mit eigenem `workTarget`?** Default-Recipe in §7
   erbt den Worker-Target nicht. Sollte er — denn Code-Review braucht
   ggf. `file_read` auf denselben Files. Lösung: Spawn vererbt
   `workTarget` explizit über `engineParams`.
5. **Naming.** `postCompletionHook` ist explizit (deckt die Hook-Natur,
   nicht nur den Zeitpunkt). Alternativen: `onCompletionHook` (eventy),
   `completionHook` (verliert den Zeit-Anker), `afterCompletionHook`
   (zu lang). Tendenz: `postCompletionHook` behalten.

## Referenz

- `specification/public/frankie-engine.md` — bestehende Stop-Pfade, Engine-Vertrag
- `specification/public/recipes.md` §5 — Pebble-Templating für Recipe-Felder
- `specification/public/prompts-and-manuals.md` — Manual-Konvention für Hook-Recipes
- `planning/archive/frankie-engine.md` — Engine-Design-Doku
- `planning/archive/brain-hooks.md` — generisches Hook-System (das hier ist Lite-Variante)
- `planning/archive/coding-recipe.md` — `coding`-Recipe als erster Konsument
- `vance-brain/.../frankie/FrankieEngine.java` Z. 384–558 — Stop-Pfade
- `vance-brain/.../frankie/FrankieTermination.java` — `_terminate`-Convention
- Pi-Referenz: `packages/coding-agent/examples/extensions/subagent/`,
  `packages/agent/docs/hooks.md`
