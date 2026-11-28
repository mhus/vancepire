# process_spawn Consolidation (process_create + process_run → one tool)

> Konsolidierungsphase, 2026-07-25. User-Entscheidung: EIN Spawn-Tool, gleich richtig.
> Grund: `process_create` hatte eine Design-Falle (`goal` required, aber der Worker lief
> nur mit dem *optionalen* `steerContent` — sonst IDLE-forever; Description „and start its
> engine" irreführend). `process_run` unterschied sich real nur durch **sync-wait**.

## Zielbild

Ein Tool **`process_spawn`**:

| Param | Bedeutung |
|---|---|
| `name` (required) | stabiler Prozessname, unique pro Session |
| `task` (required) | was der Worker tun soll — **ersetzt goal+steerContent**; wird als Prozess-`goal` gespeichert **und** als erste USER_CHAT_INPUT in die Pending-Queue geseedet (läuft also immer). Aliase toleriert: `goal`, `prompt`, `steerContent`. |
| `recipe` (optional) | explizites Recipe; leer/`auto` → trigger-gated Selector aus `task` |
| `wait` (optional, default `false`) | `false` = async fire-and-forget (alt: process_create), Rückgabe Spawn-Metadaten; `true` = synchron: Lane bis Turn-Ende treiben, Rückgabe `{processId, status, reply}` (alt: process_run) |
| `params` (optional) | Engine-Runtime-Params |
| `fallbackOnNone` (optional) | Selector-NONE → Fallback-Recipe (default true) |

`process_create` + `process_run` entfallen. Falle strukturell tot (task läuft immer).

## Stages — abgeschlossen 2026-07-25 (vance + qa + kits build grün, 3553 vance-Unit-Tests)

- [x] **S1 Core-Tool** — `ProcessSpawnTool` (aus ProcessCreateTool): rename, `task`+`wait`,
  task→goal+initialMessage, `wait=true` foldet ProcessRunTools sync-lane-wait rein.
  `ProcessRunTool` löschen. Deps: + laneScheduler + thinkEngineServiceProvider.
- [x] **S2 Java-Caller** — ArthurEngine.handleDelegate (`process_create`→`process_spawn`,
  goal+steerContent→task, wait=false) + Prompt-Text; VanceScriptApi/SkillScriptTool
  (`process_run`→`process_spawn` wait=true); alle `allowedTools()`-Sets (Arthur/Frankie/
  Ford/Trillian/Vogon/Marvin/Slart) `process_create`/`process_run`→`process_spawn`;
  SpawnActionExecutor sourceTag; package-info/javadoc-Mentions.
- [x] **S3 Prompts/Manuals/Recipes** — vance-defaults: manuals (processes/scripts/tools/
  getting-started/scripting/frankie-*), prompts (arthur/frankie/trillian-user), recipes
  (arthur/coding/discuss/trillian-*).
- [x] **S4 Kits** — vance-kits (vance-author-manuals, school-essay-script-loop kit.yaml+
  SKILL.md+write.js, essay-pipeline) + qa/kits Spiegel.
- [x] **S5 Specs** — specification/public/*.md (Referenzen aktualisieren).
- [x] **S6 Tests** — ProcessCreateDelegate*Test, ProcessRunTool-Refs, SpawnActionExecutorTest,
  AllSpawnToolsAnnotatedTest, RecipeSkillComposition, School-Essay-Loop-Script-Unit +
  qa-Fixtures; neuer/angepasster Unit-Test für wait=true/false + task-seeds-run.
- [x] **S7 Build grün** — `./wb build` + gezielte E2E (RecipeSkillComposition step1, HelloAiTest).

## Java-Datei-Inventar (grep 2026-07-25)

Main-funktional: ProcessCreateTool, ProcessRunTool, SpawnActionExecutor, ArthurEngine,
SkillScriptTool, VanceScriptApi, ContextToolsApi, RecipeSelectorService, SpawnToolRegistry.
Main-Mentions (javadoc/comment, prüfen): Ford, Frankie, Vogon, Marvin, Slartibartfast,
Trillian{Control,User}Engine, CrossProcessCreateTool, TrillianDoneTool, RecipeResolver,
ParentContextSpawnHelper, UrsaSchedulerService, HactarRunTool, ProcessSteer{Tool,Handler},
ProcessStopTool, ScriptRunDocTool, RecipeListTool, InvokeToolTool, RespondTool,
ToolTaskExecutor, HistoryScopeResolver, ThinkEngineService, ProcessOrchestrator,
EngineAction, SessionChatBootstrapper, package-info (process, recipe).
Tests: InvokeToolToolTest, HactarRunToolTest, FrankieEngineSkeletonTest, ToolTaskExecutorTest,
ScriptHeaderParserTest, SchoolEssayLoopScriptUnitTest, VanceScriptApiToolsFilesTest,
GraaljsScriptExecutorHeaderTest, SpawnActionExecutorTest, AllSpawnToolsAnnotatedTest,
TriggerScopedSandboxTest, UrsaSchedulerServiceAutoDisableTest, HistoryScopeResolverTest.
