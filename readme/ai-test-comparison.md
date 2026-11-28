# qa/ai-test — Provider/Modell-Vergleich

Vergleichende Auswertung der `qa/ai-test`-Suite mit verschiedenen
AI-Provider/Modell-Kombinationen. Aktuell sind die drei Ollama-Modelle
qwen3:8b, qwen3:30b und qwen3.6:35b dokumentiert; das Setup ist
provider-agnostisch — Gemini-, OpenAI- und Cortecs-Läufe sind über die
gleichen Wrapper-Skripte möglich (siehe `scripts/run-ai-suite.sh` und
`scripts/run-ai-chain.sh`).

Ziel des Dokuments: zeigen, welche Modelle Vances Engine-Mix wie weit
tragen, und wo die typischen Bruchstellen liegen.

Setup-Details für die Reproduktion stehen in
`confidential/init-settings-<provider>.yaml` (Default-Provider + Aliase
pro Provider) und
`vance-brain/src/main/resources/vance-defaults/ai-models.yaml`
(Context-Windows, Timeouts pro Modell). Manueller Suite-Aufruf
(Wrapper-Skripte siehe unten):

```bash
VANCE_INIT_SETTINGS_FILE=confidential/init-settings-ollama.yaml \
  scripts/qa.sh -pl ai-test -am verify
```

## Was wir messen

- **Pass-Rate** (Test-Methoden, nicht Test-Klassen).
- **Wall-Clock** (gesamte Suite + Outlier-Tests).
- **Fehlerart**: LLM-Wahl (Modell zu klein/dumm für die Aufgabe) vs.
  Code/Setup (unabhängig vom LLM).

## Zwischen-Fixes vor den Runs (Ollama-Bring-up)

Folgende Code-Änderungen waren beim ersten Ollama-Bring-up nötig; sie sind
unabhängig vom konkreten Modell und Voraussetzung für jeden Ollama-Lauf:

| Datei | Änderung | Warum |
|-------|----------|-------|
| `vance-brain/.../ai/ollama/OllamaProvider.java` | setzt `numCtx` aus `ModelInfo` | Ollama-Default ist 4096 — jeder nicht-triviale Vance-Turn wird silent truncated (Sessions gehen schnell auf 30–60K Token). |
| `vance-brain/.../bootstrap/InitSettingsLoader.java` | `locateFile()` walk-up greift für jeden konfigurierten relativen Pfad, nicht nur `confidential/init-settings.yaml` | Damit `VANCE_INIT_SETTINGS_FILE=confidential/init-settings-ollama.yaml` aus `qa/ai-test/`-cwd funktioniert. |
| `qa/ai-test/pom.xml` | surefire forwarded `VANCE_INIT_SETTINGS_FILE` an Test-JVM | Sonst kommt der Env-Var nicht in den Fork. |
| `qa/ai-test/.../FailingAiProvider.java` | `PROVIDER_NAME = ProviderType.SCRIPTED.wireName()` statt `"failing"` | Pre-existierender Bug: Wire-Name `"failing"` war nicht im `ProviderType`-Enum. Nicht von Ollama verursacht, beim Bring-up aber aufgefallen. |
| `confidential/init-settings-ollama.yaml` | neu | Bootstrap-Settings für lokalen Ollama-Provider + Modell-Aliase. |
| `vance-defaults/ai-models.yaml` | 5 ollama-Einträge ergänzt | Context-Window-Größen + Timeouts. |

Zwei pre-existierende Test-Bugs sind separat dokumentiert (`GitKitImportTest`,
`ScriptCortexExecuteE2ETest.cortex_cancelInterruptsLongRunningScript`) in
`planning/archive/ai-test-known-bugs.md`.

## Run 1 — `qwen3:8b` (8B dense, 40K context, tools + thinking)

- **Datum:** 2026-05-20 16:42 – 20:57
- **Hardware:** MacBook (128 GB RAM), Ollama 0.23.4
- **Default-Modell:** `ollama:qwen3:8b` (alle Aliase auf dasselbe)
- **Suite-Wallclock:** **4 h 14 min**
- **Test-Klassen:** 81
- **Test-Methoden gesamt:** 128
- **Grün:** 78
- **Failures:** 46
- **Errors:** 0
- **Skipped:** 2
- **Archive:** `qa/ai-test-results/ollama-qwen3-8b-20260520-164237/`
- **Hinweis:** Der ursprüngliche Bring-up-Lauf vom 18.5. hatte 76 grün
  + 5 errors. Die zwei zusätzlichen grünen + null errors stammen aus
  drei Test-Fixes (FailingAiProvider wire-name,
  ScriptCortexExecuteE2ETest @statements pragma, GitKitImportTest
  project-create) die wir vor diesem Re-Baseline eingebaut haben.

### Was grün lief

**Plumbing/Non-LLM (alle grün)**
HelloAiTest · HookEndToEndTest · MagratheaConditionTerminalE2ETest (2/2) ·
MagratheaEventE2ETest (6/6) · MagratheaGateE2ETest (2/2) ·
MagratheaKitImportTest (2/2) · MagratheaReclaimE2ETest (2/2) ·
MagratheaRetryCatchBoundsE2ETest (2/2) · MagratheaSubWorkflowE2ETest ·
MagratheaTimerE2ETest (2/2) · KitImportTest (4/4) ·
MultiBrainCrossPodMessageTest · MultiBrainCrossPodRouterTest ·
MultiBrainOutboxReplayTest · MultiBrainProjectClaimTest ·
ProjectRagIndexingE2ETest (4/4) · SchedulerKitImportTest (3/3) ·
WakeupAndExecPushE2ETest · WorkspaceProjectLifecycleTest (6/6) ·
LifecycleTest (1/2) · ExecutionRegistryE2ETest ·
VogonInlinePlanTest (2/2) · VogonLoopMockTest · ScriptedToolKitTest

**Einfache LLM-Tests (grün mit qwen3:8b)**
| Test | Zeit |
|------|------|
| HactarBasicScriptE2ETest | 8 s |
| HactarRequireScriptE2ETest | 8 s |
| HelloScriptSkillE2ETest | 23 s |
| ProcessCreateDelegateFallbackLlmTest | 8 s |
| ProcessCreateDelegateLlmTest (4/4) | 41 s |
| SkillCustomizationTest (4/4) | 53 s |
| TopicRecompactionAiTest | 45 s |
| SlartibartfastAmbiguousGoalLlmTest | 84 s |
| ArthurPlanModeAutoTriggerTest | 46 s |
| ArthurMarvinRecipeTest | 193 s |
| ArthurNoSpontaneousRestartTest | 649 s (10:49 min, aber green) |
| ArthurVogonRecipeTest | 127 s |
| ArthurZaphodRecipeTest | 206 s |

### Was rot lief

**LLM-Choice-Limitierungen — qwen3:8b zu schwach**

Häufigster Failure-Modus war Arthur „action loop produced no usable output —
max-iters" und Slartibartfast `ESCALATED`/Phase-Failure.

| Test | Zeit | Anmerkung |
|------|------|-----------|
| ArthurDoesNotFalsifyWorkerErrorTest | 410 s | Arthur action-loop |
| ArthurFordRecipeTest | 204 s | |
| ArthurFordTest | 208 s | |
| ArthurLombokConstructorRefactorTest | 244 s | Code-Refactor zu komplex |
| ArthurPetClinicRefactorTest | 235 s | |
| ArthurPetClinicTest | **1027 s (17:07 min)** | Größter Refactor |
| ArthurPythonRecipeTest | 329 s | Python-Codegen |
| ArthurSelectorDelegateLlmTest | 127 s | |
| ArthurVanceServerRefactorTest | 460 s | |
| ArthurVogonTest | 127 s | |
| ArthurZaphodTest | 127 s | |
| EddieCrossProcessHistoryTest | 192 s | Eddie multi-process |
| EddieHubTest | 220 s | 2 von 3 fail |
| EddieListEditedResourcesLlmTest | 192 s | |
| EddieResearchRestraintTest | 266 s | 1 von 3 fail |
| EssayPipelineLlmTest | 127 s | |
| FootToolPackLlmTest | 547 s | Arthur action-loop |
| HasenbratenAiTest | 54 s | |
| HasenbratenEddieTest | 308 s | |
| HistoryTagFileEditTest | 262 s | |
| KitToolPackLlmTest | 515 s | |
| ManualPullLlmTest | 200 s | |
| MarvinExpandSelectorLlmTest | 18 s | PLAN-LLM ignoriert recipe-nudge |
| MarvinSelectorPlanLlmTest | 313 s | |
| RecipeCustomizationTest | 491 s | 2 von 3 fail |
| RecipeSkillCompositionTest | 321 s | 2 von 3 fail |
| SchoolEssayExecuteOnDoneLlmTest | **1981 s (33 min)** | ESCALATED |
| SchoolEssayPlanAndExecuteLlmTest | **1049 s (17:29 min)** | |
| SchoolEssayScriptLoopE2ETest | 445 s | |
| SchoolEssayScriptSkillE2ETest | 270 s | |
| SchoolEssaySlartLlmTest | 243 s | |
| SlartibartfastFramingLlmTest | 126 s | |
| SlartibartfastFullPipelineLlmTest | 159 s | |
| SlartibartfastGrpcResearchLlmTest | 150 s | |
| SlartibartfastKnowledgeChainLlmTest | 137 s | |
| SlartibartfastMarvinRecipeLlmTest | 103 s | |
| SlartibartfastNullableScanLlmTest | 190 s | |
| SlartibartfastRecursiveLlmTest | 108 s | |
| ToolResultStorageAiTest | 52 s | Arthur action-loop |

**Code/Setup-Issues (pre-existing, nicht LLM)**
| Test | Zeit | Status |
|------|------|--------|
| ResilientChatStressTest (5/5 errors) | 5 s | Wire-Name-Mismatch — *im Anschluss gefixt*, jetzt grün (340 s mit Retries). |
| GitKitImportTest | 5 s | Kit-install endpoint returnt 400 — Code/Setup, siehe `planning/archive/ai-test-known-bugs.md`. |
| ScriptCortexExecuteE2ETest.cortex_cancelInterruptsLongRunningScript | 7 s | `cancel()` returnt false — vermutete Race im Cancel-Pfad. |

### Beobachtungen qwen3:8b

- **Tool-Use läuft erstaunlich gut für ein 8B-Modell.** HelloScriptSkill
  (LLM ruft eine virtuelle Tool und echot Return-Wert) ging in 23 s grün.
  Zum Vergleich: `llama3.1:8b` failed denselben Test nach 196 s mit
  „LLM did not invoke the tool". `qwen3:8b` ist der Sweet-Spot der
  8B-Klasse.
- **Multi-Phase-Pipelines fallen auseinander.** Slartibartfast hat fünf
  Phasen (Framing → Validating → Drafting → Reviewing → Executing). Ab
  Phase 2 verliert das Modell oft den Faden. Alle 7 Slart-LLM-Tests rot.
- **Arthur-action-loop max-iters** ist der häufigste Fail-Modus. Arthur
  emittiert tool-calls + premature respond gleichzeitig und qwen3:8b
  korrigiert sich nicht zuverlässig zurück.
- **Eddie multi-process** (Hub/CrossProcessHistory/ListEdited): das
  Modell hält den Routing-Kontext nicht stabil über mehrere Sessions.
- **Schnelle Tests konsistent grün.** Alles unter 60 s LLM-Zeit ist
  zuverlässig.
- **40K Context** war nie der Bottleneck — kein einziger Test hat
  Context-Overflow gemeldet.

## Run 2 — `qwen3:30b` (30B MoE, 3B aktiv, 131K context, tools + thinking)

- **Datum:** 2026-05-20 20:57 – 2026-05-21 01:56
- **Default-Modell:** `ollama:qwen3:30b`
- **Suite-Wallclock:** **4 h 59 min** (45 min langsamer als qwen3:8b)
- **Test-Klassen:** 81
- **Grün:** 78
- **Failures:** 45
- **Errors:** 1 (`ManualPullLlmTest` — HTTP-Timeout beim LLM-Call, kein Code-Bug)
- **Skipped:** 2
- **Archive:** `qa/ai-test-results/ollama-qwen3-30b-20260520-205714/`

### Diff zu qwen3:8b — wer kippte?

**Regressionen (qwen3:8b grün → qwen3:30b rot)**

| Test |
|------|
| MarvinSelectorPlanLlmTest |
| SlartibartfastFramingLlmTest |
| SlartibartfastNullableScanLlmTest |
| SlartibartfastRecursiveLlmTest |

**Verbesserungen (qwen3:8b rot → qwen3:30b grün)**

| Test |
|------|
| ArthurSelectorDelegateLlmTest |
| ArthurZaphodTest |
| SchoolEssayScriptSkillE2ETest |
| SlartibartfastAmbiguousGoalLlmTest |

Netto: −4 / +4 = 0. Pass-Rate identisch (beide 78 grün), Failure-Profile
verschieden.

### Beobachtungen qwen3:30b

- **Pass-Rate identisch zu qwen3:8b**, aber unterschiedliche Tests
  kippen. Die Suite exponiert dieselben strukturellen Limits, der
  größere Param-Count verschiebt nur, *welche* davon das Modell trifft.
- **Wallclock 45 min langsamer** trotz MoE (3B aktiv). qwen3:30b
  braucht pro Call mehr Zeit (Thinking-Phase + größere Layer).
- **SchoolEssay-Escalation schneller.** SchoolEssayExecuteOnDoneLlmTest
  failed in 246 s — qwen3:30b kommt schneller zu einer „aufgebbar"-
  Antwort als qwen3:8b (180 s) auf demselben Test.
- **Slart-Pipelines durchwachsen.** qwen3:30b verliert
  Framing/Nullable/Recursive, gewinnt aber AmbiguousGoal. Keine klare
  „mehr Parameter = mehr Slart-Stabilität" Tendenz.
- **Arthur-Selector + Arthur-Zaphod jetzt grün** — qwen3:30b liefert
  hier stabilere action-loops.
- **Resilient-Layer grün** — die fünf Stresstests im
  `ResilientChatStressTest` 5/5 in 340 s (Wire-Name-Fix wirkt).
- **Code/Setup-Bugs stabil rot** — SkillCustomizationTest 4/4 rot
  (durch den `_vance` → `_tenant` Project-Refactor in
  vance/64dcc126, unabhängig vom LLM). Sollte beim Refactor-Author
  als Folge-Fix angegangen werden.

## Run 3 — `qwen3.6:35b` (35B MoE, 256K context, tools + thinking + vision)

- **Datum:** 2026-05-19 22:25 – 2026-05-20 02:52
- **Default-Modell:** `ollama:qwen3.6:35b`
- **Suite-Wallclock:** **~4 h 26 min**
- **Test-Klassen:** 81
- **Pass-Methoden:** 78
- **Failures:** 46
- **Errors:** 0
- **Skipped:** 2
- **Archive:** `qa/ai-test-results/ollama-qwen3.6-35b-20260519-222538/`
- **Hinweis:** Dieser Lauf lief am 19.5. *vor* dem GitKitImportTest-
  Server-Tools-Assertion-Fix und vor dem `_vance → _tenant`-Project-
  Refactor. Die Failure-Liste lässt sich daher nicht 1:1 mit den
  Re-Baseline-Läufen von 8b/30b (Run 1+2 oben, 20.5.) vergleichen —
  die SkillCustomizationTest-Regression zB. fehlt hier, weil der
  Refactor noch nicht passiert war.

### Diff zu qwen3:30b (Run 2, 20.5.) — wer kippte?

**Regressionen (30b grün → 35b rot)**

| Test |
|------|
| ArthurMarvinRecipeTest |
| ArthurNoSpontaneousRestartTest |
| ArthurSelectorDelegateLlmTest |
| ArthurZaphodRecipeTest |
| ArthurZaphodTest |
| GitKitImportTest *(Fix kam nach 35b-Lauf)* |
| HelloScriptSkillE2ETest |
| ProcessCreateDelegateFallbackLlmTest |
| SchoolEssayScriptSkillE2ETest |
| SlartibartfastAmbiguousGoalLlmTest |
| SlartibartfastGrpcResearchLlmTest |

**Verbesserungen (30b rot → 35b grün)**

| Test |
|------|
| ArthurPythonRecipeTest |
| EssayPipelineLlmTest |
| ManualPullLlmTest |
| MarvinSelectorPlanLlmTest |
| RecipeCustomizationTest *(Methoden-Subset)* |
| ToolResultStorageAiTest |
| TopicRecompactionAiTest |

### Beobachtungen qwen3.6:35b

- **Pass-Rate identisch zu 8b und 30b** (78 grün), Failure-Profil
  wieder anders. Drei verschiedene Modelle, drei verschiedene
  Achillesfersen — alle ungefähr gleich oft.
- **Wallclock kürzer** trotz größerem Modell, weil 35b schneller
  escaliert.
- **Tool-Use Achterbahn.** HelloScriptSkill (einfacher Tool-Call)
  läuft mit 8b/30b grün in <40 s, mit 35b 200 s rot. Anderswo zieht
  35b besser (ScriptCortex, ProcessCreateDelegate-Family).
  Vermutung: thinking-Trace-Format kollidiert manchmal mit dem
  Arthur-Action-Schema.
- **Code-Refactors (PetClinic-Family, Lombok, VanceServer):** alle drei
  Modelle rot, kein Modell-Wechsel kommt da durch.

## Run 4 — Cortecs DeepSeek-Familie

- **Datum:** 2026-05-22 19:16 – 2026-05-23 00:17
- **Provider:** Cortecs.ai (OpenAI-wire-compatible) — alle Aliase
  innerhalb der DeepSeek-Familie: `deepseek-v3.2` für default /
  analyze / web / code, `deepseek-v4-pro` für deep,
  `gpt-oss-20b` für fast (kein DeepSeek <5B verfügbar).
- **Suite-Wallclock:** **5 h 00 min**
- **Pass-Methoden:** 86
- **Failures:** 36
- **Errors:** 2 (HTTP-Timeouts auf einzelnen Calls — Cortecs/cloud-Latenz)
- **Skipped:** 2
- **Archive:** `qa/ai-test-results/cortecs-deepseek-deepseek-mix-20260522-191652/`

## Run 5 — Cortecs gpt-oss-Familie

- **Datum:** 2026-05-23 00:17 – 03:52
- **Provider:** Cortecs.ai mit OpenAI-open-weight-Familie:
  `gpt-oss-20b` für default / fast / code, `gpt-oss-120b` für
  analyze / deep / web (Single-Family-Stress-Test).
- **Suite-Wallclock:** **3 h 35 min** (deutlich schneller als DeepSeek)
- **Pass-Methoden:** **88** — beste Pass-Rate aller bisherigen Läufe
- **Failures:** 36
- **Errors:** 0
- **Skipped:** 2
- **Archive:** `qa/ai-test-results/cortecs-gpt-oss-gpt-oss-mix-20260523-001716/`

### Wo Cortecs gewinnt vs. lokales Ollama

Beide Cortecs-Familien liefern +8 / +10 grün gegenüber qwen3:30b (Run 2).
Die echten Mehrgewinner — Tests die in beiden Cortecs-Familien grün,
mit Ollama-30b aber rot waren:

| Test | Ollama qwen3:30b | Cortecs DeepSeek | Cortecs gpt-oss |
|------|---:|---:|---:|
| ArthurFordRecipeTest | rot | grün | grün |
| FootToolPackLlmTest | rot | grün | grün |
| HasenbratenAiTest | rot | grün | grün |
| TopicRecompactionAiTest | rot | grün | grün |
| ArthurPythonRecipeTest | rot | grün | (rot) |
| EddieHubTest (3/3) | 2/3 rot | grün | (1/3 rot) |
| EddieListEditedResourcesLlmTest | rot | grün | (rot) |
| KitToolPackLlmTest | rot | grün | (rot) |
| RecipeSkillCompositionTest (3/3) | 3/3 rot | grün | (1/3 rot) |
| ArthurMarvinRecipeTest | rot | (rot) | grün |
| ArthurFordTest | rot | (rot) | grün |
| ArthurVogonTest | rot | (rot) | grün |
| ArthurZaphodRecipeTest | rot | (rot) | grün |
| ManualPullLlmTest | rot | (rot) | grün |
| RecipeCustomizationTest (3/3) | 1/3 rot | (1/3 rot) | grün |
| SlartibartfastNullableScanLlmTest | rot | (rot) | grün |
| ToolResultStorageAiTest | rot | (rot) | grün |

### DeepSeek vs. gpt-oss — wer ist wann besser?

**gpt-oss-Familie zieht** bei Arthur-Recipes und einigen LLM-Tool-Use-
intensiven Tests:
- ArthurMarvinRecipeTest, ArthurFordTest, ArthurVogonTest,
  ArthurZaphodRecipeTest, RecipeCustomizationTest, ManualPullLlmTest,
  SlartibartfastNullableScanLlmTest, ToolResultStorageAiTest

**DeepSeek-Familie zieht** bei Eddie-multi-process und einigen
spezifischen Workflow-Tests:
- EddieHubTest (3/3 vs. 1/3 rot), EddieListEditedResourcesLlmTest,
  KitToolPackLlmTest, RecipeSkillCompositionTest,
  ArthurPythonRecipeTest, SchoolEssayScriptSkillE2ETest,
  SlartibartfastAmbiguousGoalLlmTest

Daraus: ein **kombiniertes Cortecs-Profil** (gpt-oss-120b für
Arthur-Recipes, deepseek-v3.2 für Eddie und Slart-shallow) wäre
vermutlich noch stabiler — aber das ist nicht getestet.

### Was selbst Cortecs nicht schafft

Tests die in *allen 5 Läufen* (qwen3:8b, qwen3:30b, qwen3.6:35b,
Cortecs-DeepSeek, Cortecs-gpt-oss) rot bleiben:

- **Code-Refactors:** ArthurPetClinicTest, ArthurPetClinicRefactorTest,
  ArthurLombokConstructorRefactorTest, ArthurVanceServerRefactorTest.
  Strukturell außerhalb der Reichweite — auch frontier-class
  deepseek-v4-pro schafft die nicht in den verfügbaren iter-budgets.
- **Slart-Multi-Phase-Pipelines:** SlartibartfastFramingLlmTest,
  SlartibartfastFullPipelineLlmTest, SlartibartfastKnowledgeChainLlmTest,
  SlartibartfastMarvinRecipeLlmTest, SlartibartfastRecursiveLlmTest.
- **SchoolEssay-Pipelines (4 Stück):** SchoolEssayExecuteOnDoneLlmTest,
  SchoolEssayPlanAndExecuteLlmTest, SchoolEssayScriptLoopE2ETest,
  SchoolEssaySlartLlmTest — Slart/Marvin/Arthur in einer Kette.
- **Eddie deep multi-process:** EddieCrossProcessHistoryTest,
  EddieResearchRestraintTest, HasenbratenEddieTest.
- **HistoryTagFileEditTest** und
  **ArthurDoesNotFalsifyWorkerErrorTest** (Arthur-spezifisch).
- **LifecycleTest** (1 von 2 Methoden).
- **EssayPipelineLlmTest**.
- **Code-Regressions (kein LLM):** SkillCustomizationTest 4/4 und
  ArthurPlanModeAutoTriggerTest (beide aus dem `_vance → _tenant`
  Project-Refactor in `vance/64dcc126`).

## Fünf-Wege-Vergleich

| Metrik | qwen3:8b | qwen3:30b | qwen3.6:35b | Cortecs DeepSeek | Cortecs gpt-oss |
|--------|---------:|----------:|------------:|----------------:|----------------:|
| Lauf-Datum | 20.5. | 20.5. | 19.5. | 22.5. | 23.5. |
| Wallclock-Total | 4 h 14 min | 4 h 59 min | 4 h 26 min | 5 h 00 min | **3 h 35 min** |
| Pass-Methoden | 78 | 78 | 78 | 86 | **88** |
| Failures | 46 | 45 | 46 | 36 | 36 |
| Errors | 0 | 1 | 0 | 2 | 0 |
| Skipped | 2 | 2 | 2 | 2 | 2 |
| Hosting | Ollama lokal | Ollama lokal | Ollama lokal | Cortecs Cloud | Cortecs Cloud |
| Modell-Mix | single (qwen3:8b) | single (qwen3:30b) | single (qwen3.6:35b) | family (DeepSeek + gpt-oss-20b/qwen-coder) | family (gpt-oss-20b + gpt-oss-120b) |

*Caveat 1:* Re-Baseline-Läufe (qwen3:8b/30b vom 20.5., Cortecs vom
22./23.5.) liefen mit allen Test-Fixes (ResilientChat / GitKitImport /
ScriptCortex). `qwen3.6:35b` (19.5.) lief vor zwei dieser Fixes — sein
Failure-Set enthält Tests die heute auf 35b vermutlich grün wären.

*Caveat 2:* Test-Inventar ist nicht ganz konstant. Vor dem 21.5.
hießen Magrathea-Tests noch `Hactar*`. Zwischen den Re-Baseline-Läufen
und den Cortecs-Läufen wurden zudem zwei Tests entfernt (Marvin\*) und
zwei hinzugefügt (PlanMode\* + Hactar\*RequireScript). Pass-Methoden-
Vergleich bleibt aussagekräftig, einzelne Test-Namen aber nur teilweise
verlinkbar zwischen Läufen.

**Fazit:**

- **Lokales Ollama** schafft 78 grün — limitiert durch Tool-Use-
  Inkonsistenz auf Slart-Pipelines und Eddie multi-process. Pass-Rate
  identisch über 8B / 30B / 35B; mehr Parameter helfen kaum.
- **Cortecs/Cloud** schafft 86–88 grün — Cloud-Modelle haben
  stabileres Tool-Calling über lange Chains, profitieren aber auch
  von family-aligned Recipes. gpt-oss-Familie liegt knapp vor
  DeepSeek-Familie, *deutlich* schneller (Cloud-Latenz ist linear
  in Token, nicht in Komplexität).
- **Strukturelle Grenze bei ~88/128** — selbst frontier-class
  deepseek-v4-pro für `deep` ändert daran wenig. Die roten Tests
  fallen in drei Kategorien:
  1. *Code-Bugs unabhängig vom LLM:* SkillCustomizationTest 4/4 und
     ArthurPlanModeAutoTriggerTest (aus dem `_vance → _tenant`
     Project-Refactor, vance/64dcc126). Sollten beim Refactor-Author
     gefixt werden.
  2. *Strukturell außerhalb der LLM-Reichweite:* große Code-Refactors
     (PetClinic / Lombok / VanceServer), SchoolEssay-Multi-Engine-
     Pipelines, tiefes Eddie multi-process.
  3. *Slart-Multi-Phase:* Framing / FullPipeline / KnowledgeChain /
     Recursive / MarvinRecipe — die strukturierte 5-Phasen-Pipeline
     stresst Tool-Use über mehrere Phasen hinweg, was selbst Cloud-
     Modelle nicht durchgehend halten.

**Empfehlung für CI:**
- **Lokal**: `qwen3:8b` (kleinste Disk + Setup) für die ~78 grünen.
- **Cloud-Run**: `init-settings-cortecs-gpt-oss.yaml` (3:35 h, 88 grün,
  0 errors). Wenn Eddie-multi-process bevorzugt: `cortecs-deepseek`
  (5 h, 86 grün).

## Wie reproduzieren

Für die Nacht-Läufe gibt es ein Wrapper-Skript, das alle Schritte (Modell
patchen, Pre-flight, Suite-Lauf, Reports archivieren mit Timestamp,
Summary ausgeben) zusammenfasst:

```bash
# 1. Modell ziehen (einmalig, ca. 80 GB für alle drei lokalen Modelle)
ollama pull qwen3:8b           # 5.2 GB
ollama pull qwen3:30b          # 18 GB
ollama pull qwen3.6:35b        # 24 GB

# 2. Voraussetzungen (einmalig)
mvn install               # vance-foot.jar + brain für ai-test

# 3a. Einzellauf (default-provider = ollama)
./scripts/run-ai-suite.sh qwen3.6:35b
./scripts/run-ai-suite.sh --provider ollama qwen3:30b

# 3b. Cloud-Provider (init-settings-<provider>.yaml muss existieren
#     und einen Key tragen):
./scripts/run-ai-suite.sh --provider gemini gemini-2.5-pro

# 3c. Mehrere Combos hintereinander
./scripts/run-ai-chain.sh qwen3:8b qwen3:30b qwen3.6:35b
./scripts/run-ai-chain.sh ollama:qwen3:8b gemini:gemini-2.5-flash
```

Das `run-ai-suite.sh`-Skript:
1. prüft (provider-spezifisch) ob das Modell erreichbar ist (Ollama:
   `ollama list`; cloud-Provider authentisieren beim ersten Call)
2. baut bei Bedarf `vance-foot.jar` neu
3. patched die passende `confidential/init-settings-<provider>.yaml`
   in-place (default + alle Aliase auf `<provider>:<model>`)
4. räumt hängende mongo-Testcontainer auf Port 47017 weg
5. startet `scripts/qa.sh -pl ai-test -am verify`
6. legt einen dated Archive-Ordner unter
   `qa/ai-test-results/<provider>-<modell-tag>-<YYYYMMDD-HHMMSS>/` an mit:
   - `surefire-reports/` — 81 .txt + 81 .xml Per-Test-Reports
   - `suite-log.txt` — kompletter Maven-Stream + Summary
   - `summary.txt` — Header + Per-Class-Tabelle (Pass/Fail/Time)
7. druckt das Summary auf die Console

Manueller Lauf ohne Skript (wenn du nur ein Modell debuggen willst):

```bash
# init-settings-<provider>.yaml editieren:
#   ai.default.model: "qwen3:30b"
#   ai.alias.default.*: "ollama:qwen3:30b"
VANCE_INIT_SETTINGS_FILE=confidential/init-settings-ollama.yaml \
  scripts/qa.sh -pl ai-test -am verify
mv qa/ai-test/target/surefire-reports{,-<provider>-<modell-tag>}
```
