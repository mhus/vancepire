# Skill-Scripts — Anleitung

> JavaScript-Snippets die ein Skill ins Tool-Inventar einbringt. Wenn
> der Skill aktiv ist, mountet die Engine das Script als virtuelles
> Tool `skill_<skillname>__<scriptname>`. Der LLM wählt es wie jedes
> andere Tool. Foundation: `specification/public/skills.md` §13 (Tool-Mount)
> und `specification/public/script-engine.md` (GraalJS Sandbox + `vance.*`
> Host-API). Diese Anleitung beschreibt das *Schreiben* — die Spec
> bleibt verbindlich.

## Kurzversion

```
kits/my-kit/
├── kit.yaml
└── documents/skills/<skill-name>/
    ├── SKILL.md             # Frontmatter listet scripts: + Body sagt dem LLM wann zu rufen
    └── scripts/
        └── <script-name>.js # Eine Datei pro Script
```

Beim Aktivieren des Skills (Trigger / `/skill` / Recipe-Default):

1. Engine resolved den Skill, parst `scripts:`-Frontmatter, lädt den
   `.js`-Body.
2. `SkillScriptToolSource` exponiert pro Eintrag ein virtuelles Tool.
3. `SkillPromptComposer.mergedTools` hängt den Namen
   `skill_<skill>__<script>` an die Allow-Liste — sonst würde der
   Tool-Filter im Spawn-Pfad ihn rauswerfen.
4. Der LLM bekommt das Tool in seinem Inventar; der Skill-Body
   instruiert ihn *wann* er es rufen soll.
5. Tool-Body führt das JS via `ScriptExecutor.run(...)` aus, der
   GraalJS-Context bekommt automatisch das `vance`-Binding aus
   `VanceScriptApi` und alle Tool-Params unter `args`.

## SKILL.md — Frontmatter

```yaml
---
title: My Skill
description: Was der Skill kann — eine Zeile
version: "1.0.0"
tags: [tag1, tag2]
enabled: true
triggers:
  - type: KEYWORDS
    keywords:
      - <auslöser1>
      - <auslöser2>
scripts:
  - name: <script-name>          # ergibt skill_<skill>__<script>
    target: BRAIN                # FOOT noch nicht implementiert
    file: scripts/<script-name>.js
    description: Kurz — wird im Tool-Picker des LLM angezeigt.
---

# Body (= promptExtension)

Hier sagst du dem LLM **wann** und **mit welchem Payload** er das
Script-Tool rufen soll. Der Body wird beim Aktivieren in den
System-Prompt der Engine eingefügt.
```

Wichtig für die Body-Konventionen:

- Sei explizit: *„Rufe `skill_my-kit__assemble` mit `{topic, sources,
  chapters}`"* statt „Rufe das Script". Der LLM verwendet den vollen
  Namen ohne Tippfehler nur, wenn du ihn so schreibst.
- Schreibe **keine** Beispiel-Ausgabe in den Body, die der LLM
  einfach kopieren könnte — dann ruft er das Tool gar nicht (die
  Hello-Script-Iteration hatte das Problem, siehe
  `HelloScriptSkillE2ETest`). Wenn du eine Stempel-Phrase brauchst,
  muss sie aus dem Script-Return kommen, nicht aus dem Body.
- Mache klar was das Tool *nicht* darf: *„NICHT `doc_write_text`
  selbst rufen — das Script übernimmt die Persistenz."* sonst
  duplizieren manche LLMs die Arbeit.

## Das `vance.*` Host-Binding

Per Default in jedem Script-Run injiziert. Java-Quelle:
`vance-brain/script/VanceScriptApi.java`.

| Surface | Zweck |
|---|---|
| `vance.tools.call(name, params)` | Rufe ein anderes Tool synchron. Geht durch denselben `ToolDispatcher`, den auch der LLM-Loop nutzt — Permissions/Quotas/Hooks wirken. Return: das Tool-Result als JS-Object. |
| `vance.process.spawn({recipe, …})` | Dünner Wrapper über `vance.tools.call("process_create", …)`. Returnt unmittelbar; das Spawn ist asynchron, der Worker läuft im Hintergrund. |
| `vance.context.tenantId` | String |
| `vance.context.projectId` | String, kann null sein |
| `vance.context.sessionId` | String, kann null sein |
| `vance.context.processId` | String — der Process der den Run ausgelöst hat |
| `vance.context.userId` | String, kann null sein |
| `vance.log.info(msg, fields?)` | Schreibt strukturiert in den Brain-Log unter Logger `vance.script`. |
| `vance.log.warn` / `vance.log.error` | dito |

Plus: alle Tool-Params landen unter `args` als Top-Level-Variable.

```js
// Script bekommt {name: "Klaus"} → ruft web_search, schreibt Doc
const query = "Pro/Contra " + args.topic;
const search = vance.tools.call("web_search", { query: query });
vance.log.info("got results", { count: search.results.length });
vance.tools.call("doc_write_text", {
    path: "research/" + args.topic + ".md",
    content: search.results.map(r => "- " + r.url).join("\n")
});
// Ergebnis = Wert des letzten Ausdrucks (kein top-level `return` — das wäre ein SyntaxError)
({ ok: true, query: query, hits: search.results.length });
```

Was der Script **nicht** kann (v1):

- Kein Filesystem (`vance.fs` ist nicht da).
- Kein Mongo-Direktzugriff.
- Kein WebSocket-Senden.
- Kein Modul-Loading (keine `require`/`import` für npm-Pakete).
- Kein `console.log` der irgendwo sichtbar wäre — nutze
  `vance.log.info` für Output, oder den Wert des letzten Ausdrucks für Daten.

Brauchst du eine Funktion die nicht in dieser Liste steht: **Tool
bauen**, nicht die Surface erweitern. Die Schleuse ist absichtlich
eng (siehe `specification/public/script-engine.md` §4a).

## Andere Engines vom Script aus starten

Zwei Patterns, je nachdem ob du auf das Worker-Ergebnis warten musst:

### Fire-and-forget — `vance.process.spawn(...)`

Direkter Wrapper über `process_create`. Spawnt den Worker und
returniert sofort mit `{processId, name, status, engine, recipe}`.
Der Worker läuft asynchron weiter. Nutze das wenn das Skript dem
Worker einen Auftrag delegiert und nicht direkt mit dessen Reply
weiterarbeiten muss.

### Spawn-and-await — `vance.tools.call("process_run", ...)`

Synchron: spawnt, treibt eine LLM-Turn-Drehung zu Ende, liest die
Worker-Reply und kehrt mit dem Inhalt zurück. Nutze das wenn dein
Skript pro Schritt eine LLM-Antwort braucht (z.B. Chapter-Loop wie
in `school-essay-script-loop-kit`).

```js
const result = vance.tools.call("process_run", {
    name: "chapter-" + chapterName,
    goal: "Schreibe Kapitel " + chapterName,
    recipe: "ford",                      // oder engine: "ford"
    steerContent: buildSteerForChapter(chapterName, recap),
    timeoutSeconds: 180                  // default 300, max 900
});
// result.reply enthält die ASSISTANT-Nachricht des Workers
const draft = result.reply;
```

Wichtig:
- Der Skill muss `process_run` in seiner `tools:`-Whitelist haben,
  sonst filtert `effectiveAllowedTools` den Call raus, bevor er den
  Dispatcher erreicht.
- Bei N Sub-Workern wächst die Skript-Wallclock entsprechend
  (Sequenz). `SkillScriptTool`-Default-Timeout ist 10 Min — reicht
  für 5-10 Ford-Worker-Turns. Bei mehr brauchst du eine Phase-3-
  Override (kommt mit §13.4) oder die Workers parallelisieren
  (offen, noch nicht implementiert).
- Foot's Chat-Endpoint hat selbst 120 s Timeout. Wenn ein User-
  Prompt einen Skill triggert, der lang läuft, kommt der HTTP-
  Request mit `steer.ok=false` zurück, aber Brain führt den
  Skript-Run zu Ende. AI-Tests müssen dann auf Mongo-State pollen
  statt auf den Foot-Return zu asserten (siehe
  `SchoolEssayScriptLoopE2ETest`).

### Ford — Standard-Worker

```js
const handle = vance.process.spawn({
    name: "research-" + args.topic.toLowerCase().replace(/\s+/g, "-"),
    goal: "Recherchiere zum Thema " + args.topic + " und liefere 5 Quellen",
    recipe: "ford",
    steerContent: "Topic: " + args.topic
});
vance.log.info("Ford-Worker gespawnt", { id: handle.processId });
```

### Marvin — Task-Tree

Marvin baut sich einen wachsenden Task-Baum auf, ideal für
Multi-Step-Arbeiten die ein PLAN-Schritt aufteilen kann.

```js
const tree = vance.process.spawn({
    name: "essay-tree-" + args.topic,
    goal: "Schreibe einen Aufsatz: " + args.topic,
    recipe: "essay-pipeline",  // → engine=marvin, rootTaskKind=PLAN
    // Marvin nimmt den 'goal' als Wurzel-Knoten-Task,
    // PLAN-Knoten erzeugen Kinder per LLM-Call.
});
```

Vergleichende Marvin-Recipe (`engine: marvin` in der YAML):

```yaml
engine: marvin
params:
  rootTaskKind: PLAN
  allowedSubTaskRecipes: [worker, aggregator]
  manualPaths: [manuals/essay/]
```

Marvin braucht Beachtung — `allowedSubTaskRecipes` /
`recipesOnlyViaExpand` / `allowedExpandDocumentRefPaths`
constraints sind oft nötig damit der PLAN-LLM keine
hallucinierten Recipe-Namen erfindet. Siehe
`repos/vance-kits/qa/essay/documents/recipes/essay-pipeline.yaml`
als reales Beispiel.

### Zaphod — Multi-Head Council

Zaphod spawnt mehrere Heads parallel (verschiedene Personas /
Recipes), sammelt deren Antworten und synthetisiert sie.

```js
// Direkt via Recipe-Aufruf (Council-Pattern):
const council = vance.process.spawn({
    name: "review-" + args.topic,
    goal: args.topic,
    recipe: "council-three-perspectives"  // bundled
});
```

Inline mit eigenem Head-Setup (komplexer, in der Praxis Recipe
bevorzugen):

```js
const direct = vance.process.spawn({
    name: "ad-hoc-council-" + Date.now(),
    goal: "Soll-Frage: " + args.question,
    engine: "zaphod",
    params: {
        pattern: "COUNCIL",
        heads: [
            { name: "optimist", recipe: "ford",
              persona: "Suche Chancen + Lösungswege." },
            { name: "skeptiker", recipe: "ford",
              persona: "Suche Risiken + worst case." },
            { name: "pragmatiker", recipe: "ford",
              persona: "Was ist machbar mit den Mitteln?" }
        ],
        synthesisPrompt: "Fasse die drei Sichten zusammen, "
            + "1. Konsens 2. Differenzen 3. Empfehlung."
    }
});
```

### Vogon — deterministischer Phasen-Runner

Vogon braucht entweder ein bestehendes Recipe mit
`params.strategyPlanYaml` ODER inline den Plan:

```js
const strategy = vance.process.spawn({
    name: "build-pipeline-" + args.feature,
    goal: "Feature " + args.feature + " durch die Phasen jagen",
    recipe: "waterfall-feature"  // bundled
});
```

Inline-Variante (lang, daher meist als Recipe gespeichert):

```js
const planYaml = `
phases:
  - name: research
    worker: ford
    workerInput: "Recherchiere zum Thema..."
  - name: draft
    worker: ford
    workerInput: "Schreibe einen Entwurf..."
    gate: { requires: [research_completed] }
  - name: persist
    worker: ford
    workerInput: "Schreibe das Ergebnis nach docs/X.md ..."
    gate: { requires: [draft_completed] }
`;
const vogon = vance.process.spawn({
    name: "ad-hoc-vogon-" + Date.now(),
    goal: "Strategy ausführen",
    engine: "vogon",
    params: { strategyPlanYaml: planYaml }
});
```

### Eddie / Arthur — selten

Eddie ist der Hub-Assistant, Arthur die Chat-Engine. Beide werden
automatisch beim Session-Bootstrap gespawnt; ein Script sollte sie
**nicht** explizit von Hand starten. Wenn du eine Sub-Konversation
führen willst, nimm Ford mit einem passenden Persona-Recipe oder
spawn Arthur-Recipe in einem Sub-Projekt via `project_create`.

## Iterations-Workflow

Ein Skript ändern → Brain-Restart → AI-Test fahren = ~30s pro
Tippfehler. Schmerzhaft. Stattdessen:

**Unit-Iteration (~500 ms)** — `ScriptHarness` in
`vance-brain/src/test/.../script/ScriptHarness.java` wrappt
GraaljsScriptExecutor mit einem Mockito-`ContextToolsApi`. Tool-Calls
werden in eine Map aufgezeichnet, mockable per Funktion. Beispiel
`HelloScriptUnitTest`:

```java
ScriptHarness harness = ScriptHarness.builder()
    .scriptFile(Path.of("../../../../qa/kits/.../assemble.js"))
    .args(Map.of("topic", "X", "chapters", Map.of(...)))
    .mockTool("doc_write_text", params -> Map.of("size", 0))
    .build();

ScriptResult result = harness.run();
assertThat(harness.toolCalls()).hasSize(8);
assertThat(harness.logRecords()).hasSize(1);
```

Da läuft GraalJS lokal, der Script-Body wird live aus dem Kit
gelesen — du editierst die `.js`-Datei direkt, `mvn test
-Dtest=MeinScriptUnitTest` läuft in unter einer Sekunde.

**E2E-Bestätigung (~25 s)** — Skill via Foot aktivieren und einen
echten LLM-Run fahren. Beispiel-Test: `HelloScriptSkillE2ETest`,
`SchoolEssayScriptSkillE2ETest`. Lohnt sich vor dem Commit, aber
nicht in der Inner-Loop-Iteration.

**Live-Run gegen den Brain** — wenn du das Verhalten gegen ein
laufendes Brain testen willst (z.B. echte Web-Suche): Kit per
`POST /brain/<tenant>/admin/kits/<projectId>/install` ins Projekt
schubsen, dann `/skill <name>` über Foot's debug-rest aktivieren
und Prompt schicken. Siehe `readme/school-essay-e2e-test.md` für
das curl-Setup.

## Sandbox + Resource-Limits

Skripte können ihre Runtime-Parameter selbst deklarieren — siehe
`specification/public/script-engine.md` §3.5:

```js
/**
 * @description Chapter-loop orchestrator
 * @version     1.0.0
 * @timeout     30m
 * @statements  500k
 * @requiresTools process_run, doc_write_text
 * @allowTools     process_run, doc_write_text, doc_read
 */
(function () { /* … */ })();
```

Der `ScriptHeaderParser` liest **genau den ersten** JSDoc-Block und
clamped die Werte gegen `vance.script.*`-Settings. Kein Header →
Defaults aus `application.yaml`.

| Limit | Default | Cap | Quelle |
|---|---|---|---|
| Wall-Clock | 30 s | 1 h | `vance.script.timeout.default` / `.max` |
| Statements | 1.000.000 | 100.000.000 | `vance.script.statements.default` / `.max` |
| Thread-Erzeugung | aus | — | `Context.allowCreateThread(false)` |
| Native-Calls | aus | — | `Context.allowNativeAccess(false)` |
| Filesystem | aus | — | `Context.allowIO(IOAccess.NONE)` |
| Host-Class-Lookup | aus | — | `Context.allowHostClassLookup(name -> false)` |

Header-Tag-Liste (v1):

- `@timeout 30s | 10m | 1h` — Wall-Clock-Override
- `@statements 100k | 5M` — GraalJS-Statement-Limit-Override
- `@allowTools doc_write_text, process_run` — Whitelist (kann nur einschränken, nie erweitern)
- `@requiresTools process_run` — Pre-Flight-Check; fehlende Tools → `MISSING_CAPABILITY` vor Eval
- `@description "..."` — Cortex-Liste
- `@version 1.0.0` — Audit/Diff

Amok-Script wird durch Timeout + Statement-Limit beendet. Es gibt
heute **keine** API um einen laufenden Script-Run von außen
abzubrechen — d.h. wenn du einen `vance.tools.call(...)` schickst,
der seinerseits 5 Min braucht, wartet das Script die volle Zeit
(oder schießt nach 30 s in den Timeout). `process_stop` auf dem
ausführenden Process killt den Lane-Turn, aber das Script ist
einen GraalJS-Watchdog-Thread-Hop entfernt — wirklich sauber
beenden geht so nicht. Wenn ein Script gefährlich-lang sein
darf, schreib es so dass es Zwischenstände persistiert
(`doc_write_text`), damit ein Restart vom letzten Stand fortsetzen
kann.

## Häufige Stolperfallen

1. **Tool-Name im Body nicht ausgeschrieben.** Der LLM rät selten
   korrekt — schreib `skill_my-kit__assemble` verbatim, **nicht**
   „das assemble-Tool".
2. **Skill-Body enthält Beispiel-Output verbatim.** Der LLM kopiert
   und ruft das Tool nicht. Ersetz die Beispiel-Phrase durch einen
   opaken Marker den nur das Script kennt — siehe
   `HelloScriptSkillE2ETest.EXPECTED_MARKER`.
3. **`scripts: [{target: FOOT, …}]`.** Aktuell nicht implementiert
   (Phase 4 in skills.md §13). Loader dropt mit Warn-Log.
4. **`vance.process.spawn(...)` Result mit Output erwartet.** Spawn
   ist asynchron. Wenn du den Worker-Output brauchst, lass den LLM
   die kreative Arbeit im selben Turn machen und reiche dem Script
   nur die fertigen Daten — siehe `school-essay-script-kit`.
5. **Skill-Name im Tool-Namen mit Bindestrich.** Funktioniert
   (`skill_school-essay-script__assemble`), aber LLMs spielen
   manchmal mit Underscores rum. Pin den Namen im Body verbatim
   in Backticks.
6. **`enabled: false` im Frontmatter vergessen.** Der Loader nimmt
   nur `enabled: true` (oder das Feld fehlt → default true). Beim
   Debugging einen Skill schnell rausnehmen → `enabled: false`
   reicht.
7. **Doc-Cascade-Verwechslung.** Script-Datei muss auf derselben
   Cascade-Tier liegen wie die SKILL.md selbst — `SiblingReader`
   sucht nicht über Tier-Grenzen.

## Beispiele zum Anlehnen

- `qa/kits/hello-script-kit/` — kleinster Fall, eine `args.name` →
  return-Object mit Marker. Pure Compute, kein Tool-Call.
- `qa/kits/school-essay-script-kit/` — `args.{topic, sources,
  chapters}` → 8 × `doc_write_text` + Concat. Demonstration der
  „LLM macht Kreativität, Script macht Persistenz"-Aufteilung.
- `qa/kits/school-essay-script-loop-kit/` — `args.{topic, sources,
  pros, contras, styleNotes}` → 5 × `process_run` (eine Ford-
  Worker pro Kapitel, mit wachsendem Recap als Kontext) + 8 ×
  `doc_write_text`. Demonstration der „Skript orchestriert
  Sub-Workers"-Aufteilung, analog zur Slart/Vogon-Chapter-Loop.
- `repos/vance/server/vance-brain/src/test/.../script/HelloScriptUnitTest.java`
  und `SchoolEssayAssembleScriptUnitTest.java` — Unit-Coverage mit
  ScriptHarness.

## Spec-Referenzen

- `specification/public/skills.md` §13 — Phase 1/2/3/4 Roadmap, on-disk
  Layout, target-Enum, Tool-Naming-Konvention.
- `specification/public/script-engine.md` §4a — `vance.*` Surface
  (Brain-side), Sandbox-Policy, Resource-Limits, Fehler-Mapping.
- `planning/kit-scripts.md` — Phase-0-Plan, offene Punkte.

## Mehr

- ChatComposer fängt /skill, /skill-list, /skill-clear ab (erster Token) → skill-command-Emit, kein Steer.
- ChatApp parst Subcommand/--once, round-trippt process-skill, rendert via pushCommandActivity.
- generated/index.ts: fehlende Skill-DTOs (ProcessSkillCommand/Request/Response, ActiveSkillRefDto) exportiert — die waren gar nicht re-exportiert.

Anlegen:

_vance/skills/skill-name/SKILL.md

```markdown
---
name: cfg-demo
title: Config Demo
description: fires a command on activation
version: 1.0.0
# lifecycle: shot
activate:
  - echo activated from skill
deactivate:
  - echo deactivated from skill
---

```

_vance/skills/code-guard/SKILL.md

```markdown
---
name: code-guard
title: Code Guard
description: If code is finished, ask for build and spec
version: 2.0.0
activate:
- guard script _vance/skills/code-guard/guard.js
deactivate:
- guard clear
---

```

documents/_vance/skills/code-guard/guard.js

```js
// code-guard: after a completion, ask the judge whether a dev task looks done;
// if so, nudge to run the build + update the spec. Re-evaluated each completion
// until the judge says no (or the round cap is hit) — so once the build ran,
// it stops on its own.
const verdict = vance.llm.callForJson("completion-guard", "Evaluate the guard condition.", {
    judge: "Has a development task of the user been completed?",
    task: vance.guard.task,
    output: vance.guard.output,
});
if (verdict && verdict.fire) {
    vance.guard.continueWith("Did you also run the build and update the specification?");
}
```

Hello world script (_vance/guards/hello.js)

```js
 vance.process.notify('Hello World!');
```

Im Recipe:
```yaml
guard:
    - scriptBody: vance.process.notify('Hello World!');
      trigger: both        # bei Natural-Stop UND Terminate feuern
```

//guard inline vance.process.notify('Hello World!');


```markdown
---
name: my-review
title: My Code Review
description: Review the current changes — kicks off immediately on activation
version: 1.0.0
tags: [code, review]
enabled: true
triggers:
- type: KEYWORDS
  keywords: [code review, review my changes, review the diff]
action: |
Review the current code changes now. Gather the diff first
(git status / git diff or read the changed files), then report.
---
```

