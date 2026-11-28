# Slartibartfast Engine — Plan-Architect

> **Status: implementiert (M0–M6).** Diese Spec beschreibt den
> realen Implementierungsstand. Die ursprüngliche pre-implementation
> Skizze (Template-Selection + Slot-Filling) wurde verworfen — die
> reale Implementierung ist ein evidenzbasierter Phasen-Workflow mit
> harten Validierungs-Gates. Siehe §2.

> **Naming-Hinweis:** Slartibartfast ist im Adams-Universum der
> Planet-Designer, der den Award für die norwegischen Fjorde gewann
> — Architekt mit Liebe zum strukturierten Detail. Genau die Rolle
> dieser Engine.

## 1. Rolle und Einordnung

Slartibartfast generiert ausführbare **Pläne** (Recipes) aus einer
freien User-Beschreibung. Eingabe: Beschreibung + Output-Schema-Typ
(siehe §4). Ausgabe: ein parser-validiertes Recipe-YAML, persistiert
als Document, plus eine vollständige Audit-Chain (welche Annahmen,
welche Evidence, welche Subgoals, welche LLM-Calls).

**Default: Slartibartfast plant UND führt aus.** Nach PERSISTING
spawnt die Engine das generierte Recipe selbst als Child-Process,
wartet auf dessen `ProcessEvent`, prüft die produzierten Artefakte
gegen die Acceptance-Criteria (EXECUTION_VALIDATING +
ContentValidatingPhase) und schließt erst dann mit DONE. Bei
fehlenden/zu kleinen Artefakten wird ein Recovery-Loop zurück zu
PROPOSING ausgelöst. Mit `planOnly=true` (Engine-Parameter, siehe
§6) stoppt Slartibartfast nach PERSISTING und überlässt die
Execution dem Caller.

**Identitätsmerkmal — einzige LLM-getriebene Schreibspur in die
Projekt-Konfiguration.** Andere Engines schreiben Outputs *innerhalb*
eines Projekts (Documents, Tasks, Chat-Replies); sie ändern weder
Recipes noch Skill-Frontmatter noch Settings. **Kits** schreiben
ebenfalls in die Projekt-Konfiguration, aber deterministisch aus
einem Git-Bundle und vom User explizit angestoßen. Slartibartfast
ist die einzige Stelle, an der die Projekt-Architektur (Recipes,
Strategien) **durch einen LLM-Dialog** entsteht oder wächst.
Hactar v2 ist die korrespondierende **Script-Execution-Engine**
(Phase 3 des Split-Refactors, siehe
`planning/archive/script-architect-executor-split.md`): kein Authoring,
nur Loaden + Validieren + Ausführen sandboxed-JS. Damit ist
Slart die **einzige LLM-getriebene Authoring-Engine** in Vancetope —
JavaScript-Scripts (`outputSchemaType=SCRIPT_JS`) gehören
neuerdings zu Slarts Output-Familie, nicht zu Hactars.

| Engine | Mentales Modell | Use-Case-Klasse |
|---|---|---|
| Vogon | Strikter Workflow — Plan vorab, deterministisch fahren | "Mach Feature X nach diesem Vorgehen mit Gates" |
| Marvin | Task-Decomposition — Baum wächst durch NEEDS_SUBTASKS | "Zerlege das in handhabbare Stücke" |
| Trillian | Goal-Anchored Refinement — iteratives Annähern | "Ziel = X, finde den Weg dorthin und passe ihn an" |
| Hactar (v2) | Pure Script-Executor — kein LLM, nur Laden + Validieren + Ausführen | "Run this script with these args" |
| **Slartibartfast** | **Evidence-Based Authoring: Goal + Manuals + Reasoning → Recipe-YAML ODER Script (+ optional Self-Execute)** | **"Generiere mir den Workflow / das Skript für diese Aufgabe — und führ es idealerweise gleich aus"** |

**Wann Slartibartfast statt Trillian?** Wenn der Auftrag in eine
abschließbare Plan-Form passt, die ein nachgelagerter Engine
(Vogon/Marvin/Zaphod) ausführen kann. Trillian ist die offene Variante für
langlaufende Refinement-Aufgaben ohne festen Endpunkt.

## 2. Phased Workflow

Slartibartfast ist eine state-machine-basierte Engine mit 12
Lifecycle-Phasen (10 Plan-Phasen + 2 Execute-Phasen bei
`planOnly=false`). Jede Phase ist ein Spring `@Component` unter
`vance-brain/src/main/java/de/mhus/vance/brain/slartibartfast/phases/`,
operiert auf der gemeinsamen `ArchitectState`-Struktur, und legt
ihre Audit-Spur (PhaseIteration, Rationale, LlmCallRecord) explizit
ab. **Jede LLM-Phase hat einen harten Re-Prompt-Loop** mit konkreten
Validation-Hints.

```
READY
  ↓
FRAMING            LLM: User-Text → FramedGoal mit
                   statedCriteria (USER_STATED) + assumedCriteria
                   (INFERRED_CONVENTION/DOMAIN/CONTEXT, mit
                   confidence + rationale).
  ↓
CONFIRMING         Pure logic: stated + high-conf assumed →
                   acceptanceCriteria. Low-conf assumed gemäß
                   confirmationMode (DROP_LOW_CONF | KEEP_ALL |
                   ASK_LOW_CONF). Bei ASK_LOW_CONF: Inbox-Dialog,
                   Engine parkt.
  ↓
GATHERING          Tool-Aufrufe via DocumentService:
                   alle manuals/-Documents werden als
                   EvidenceSources eingelesen, mit
                   gatheringRationaleId pro Source.
  ↓
CLASSIFYING        Pro EvidenceSource ein LLM-Call: extrahiert
                   atomare Claims, klassifiziert jede als
                   FACT / EXAMPLE / OPINION / OUTDATED. Non-FACT
                   Claims tragen classificationRationaleId.
  ↓
DECOMPOSING        ◄─────────┐  Recovery-Loop bei BINDING-Fail
                   LLM: Aus  │  (max maxRecoveries, default 5)
                   acceptanceCriteria + Claims werden Subgoals,
                   jedes Subgoal evidence-tied (evidenceRefs auf
                   Claim-IDs) ODER speculative=true mit Rationale.
                   decompositionRationaleId für die Plan-Form.
  ↓                          │
BINDING            Hard validator-gate (6 Regeln):              │
                   - jeder Subgoal hat evidence ODER speculative
                   - claim-refs resolven                         │
                   - criterion-refs resolven                     │
                   - non-speculative cite mind. 1 FACT/EXAMPLE
                   - jedes acceptanceCriterion ist von ≥1
                     Subgoal adressiert (Coverage)               │
                   - speculation-ratio ≤ maxSpeculativeRatio
                   Bei Fail: pendingRecovery → DECOMPOSING ─────┘
  ↓ (pass)
PROPOSING          ◄─────────┐  Recovery-Loop bei VALIDATING-Fail
                   LLM-Call mit System-Prompt switched auf
                   outputSchemaType:
                   - VOGON_PLAN: erzeugt Plan-YAML (State-Machine,
                     `start:` + `states:` — die eine mit Magrathea
                     geteilte Plan-Grammatik, gerichtet auf Urteile
                     statt Befehle; VogonArchitect erbt
                     MagratheaArchitect)
                   - MARVIN_RECIPE: erzeugt Recipe-YAML mit
                     engine: marvin + params + promptPrefix
                   Liefert RecipeDraft mit yaml + justifications-
                   Map (constraint-key → sg-id) + shapeRationale.
  ↓                          │
VALIDATING         Hard validator-gate (6 Regeln):              │
                   - YAML parses + ist Mapping                  │
                   - recipe.name + recipe.engine vorhanden      │
                   - VOGON_PLAN: Plan-YAML parses via
                     MagratheaWorkflowLoader (State-Machine-Parse)
                     + agent_task.recipe-Existenz (VogonArchitect
                     erbt MagratheaArchitect — eine Grammatik, ein
                     Parser)
                   - MARVIN_RECIPE: promptPrefix non-blank +
                     params block vorhanden
                   - justification refs resolven auf subgoal-IDs│
                   Bei Fail: pendingRecovery → PROPOSING ───────┘
  ↓ (pass)
PERSISTING         DocumentService writes
                   recipes/_slart/<runId>/<recipe-name>.yaml
                   (siehe §8) + sibling audit.json mit komplettem
                   ArchitectState. Baut TerminationRationale.
  ↓
                   (planOnly=true: → DONE; sonst → EXECUTING)
  ↓
EXECUTING          ◄─────────┐  Recovery-Loop bei
                   RecipeResolver lädt das in PERSISTING
                   geschriebene Recipe, ThinkEngineService
                   spawnt ein Child mit der Ziel-Engine (Vogon /
                   Marvin / …). Slart's Process parkt BLOCKED
                   bis das ProcessEvent des Childs ankommt.
                   Auf Child-DONE → EXECUTION_VALIDATING. Auf
                   Child-FAILED/STOPPED → FAILED.
  ↓                          │   EXECUTION_VALIDATING-Fail
EXECUTION_VALIDATING          │
                   Pure logic (regex auf Subgoal-Texte): zieht
                   erwartete File-Pfade aus non-speculative
                   Subgoals, prüft via DocumentService.findByPath
                   ob jeder Pfad existiert + ≥200 Zeichen hat.
                   Anschließend optional ContentValidatingPhase
                   (LLM-Judge gegen User-Criteria), wenn welche
                   gesetzt sind.
                   Bei Fail: pendingRecovery → PROPOSING ───────┘
                   mit detailliertem Hint (was fehlt, was
                   bleibt, Phase-Add/Phase-Extend-Vorschläge).
  ↓ (pass)
DONE
```

Recovery-Branches an BINDING, VALIDATING und EXECUTION_VALIDATING
zählen kollektiv gegen `maxRecoveries`. Bei Erschöpfung: gemäß
`escalationMode` entweder direkt `ESCALATED` oder über `ESCALATING`
→ Inbox-Dialog → User entscheidet.

**LLM-Härtung pro Phase (Pattern):** SystemPrompt mit "GENAU ein
JSON-Objekt", "kein Markdown-Wrapper". Output-Schema strikt
geprüft. Bei Schema-Violation: Re-Prompt mit konkretem
Validator-Output als Hint. Max 2 Korrekturen pro LLM-Call.

## 3. ArchitectState

Persistiert auf
`ThinkProcessDocument.engineParams.architectState`. Single source
of truth für die Audit-Chain. Wichtigste Felder:

```
runId                      "3a4f7c91"  — 8-hex UUIDv4-prefix, einmal
                                        beim Spawn vergeben, Storage-
                                        Bucket-Schlüssel
userDescription            verbatim user text
outputSchemaType           VOGON_PLAN | MARVIN_RECIPE | ZAPHOD_RECIPE | SCRIPT_JS | MAGRATHEA_WORKFLOW | BENJY_RECIPE
mode                       CREATE | EDIT | UPDATE — drives the
                                        invent vs. patch branch, the
                                        LOADING_EXISTING phase, and the
                                        PERSISTING write-path
existingScriptRef          String — SCRIPT_JS UPDATE only; document
                                        path of the existing script
existingScriptCode         String — loaded body for UPDATE mode
                                        (filled by LOADING_EXISTING)
priorFailureReason         String — UPDATE-mode optional context from
                                        a prior Hactar-FAILED run
status                     ArchitectStatus enum
goal                       FramedGoal { framed, sourceUserText,
                                        statedCriteria[], assumedCriteria[] }
acceptanceCriteria         Criterion[] — Output von CONFIRMING
evidenceSources            EvidenceSource[] — Output von GATHERING
evidenceClaims             Claim[] — Output von CLASSIFYING
subgoals                   Subgoal[] — Output von DECOMPOSING
decompositionRationaleId   Rationale-Ref für die Plan-Form
proposedRecipe             RecipeDraft — Output von PROPOSING
rationales                 Rationale[] — append-only Pool, jede
                                        Phase fügt ihre Begründungen an
iterations                 PhaseIteration[] — pro Phase-Lauf ein
                                        Eintrag, Audit-History
llmCallRecords             LlmCallRecord[] — pro LLM-Aufruf ein
                                        Eintrag (auditLlmCalls=true)
validationReport           ValidationCheck[] — letzte Gate-Resultate
pendingRecovery            RecoveryRequest — gesetzt durch
                                        BINDING/VALIDATING bei Fail
recoveryCount              int — gesamt-recoveries (BINDING +
                                        VALIDATING zusammen)
maxRecoveries              int (default 5)
confirmationThreshold      double (default 0.85)
maxSpeculativeRatio        double (default 0.30)
auditLlmCalls              boolean (default true)
confirmationMode           ConfirmationMode (siehe §6)
escalationMode             EscalationMode (siehe §6)
pendingInboxItemId         String — InboxItem-ID auf den die Engine
                                        gerade wartet (siehe §7)
pendingInboxKind           CONFIRMATION | ESCALATION | NONE
terminationRationale       TerminationRationale — gesetzt von
                                        PERSISTING
persistedRecipePath        recipes/_slart/<runId>/<name>.yaml
failureReason              String bei FAILED
```

Strukturen alle in `vance-api/.../slartibartfast/`, Lombok-Builder,
Jackson-roundtrip-stable.

> **`VOGON_PLAN` hieß `VOGON_STRATEGY`, und der `@JsonAlias` dafür bleibt.**
> Er ist kein Aufräum-Rest, sondern das, was die Umbenennung überlebbar
> gemacht hat: ein Slart-Process, der zur Deploy-Zeit lief, trägt den alten
> Namen persistiert in seinen `engineParams`, und `loadState` deserialisiert
> diesen State bei **jedem** weiteren Turn. Ohne den Alias lehnt Jackson ihn
> ab und der Process ist endgültig festgefahren — der lenient Fallback für
> Spawn-Parameter sieht den persistierten State nie.

### Audit-Chain-Invariante

Jedes nicht-triviale Artefakt referenziert per ID ein anderes:

```
EvidenceSource.gatheringRationaleId        → Rationale.id
Claim.sourceId                             → EvidenceSource.id
Claim.classificationRationaleId            → Rationale.id (non-FACT only)
Criterion(assumed).rationaleId             → Rationale.id (INFERRED_*)
Subgoal.evidenceRefs[]                     → Claim.id
Subgoal.criterionRefs[]                    → Criterion.id
RecipeDraft.shapeRationaleId               → Rationale.id
RecipeDraft.justifications[constraint-key] → Subgoal.id
PhaseIteration.llmCallRecordId             → LlmCallRecord.id
TerminationRationale.criterionCoverage[c]  → Subgoal.id[]
```

Validators (BINDING, VALIDATING) prüfen referenzielle Integrität
und fordern Re-Generierung bei dangling refs.

## 4. Output-Schema-Typen

Welche Schema-Typen Slartibartfast generieren kann. Das Set ist
**additiv erweiterbar** — jeder Schema-Typ trägt einen
schema-spezifischen System-Prompt (für PROPOSING) und einen
schema-spezifischen Parser (für VALIDATING); der Rest des Lifecycles
(FRAMING, GATHERING, CLASSIFYING, DECOMPOSING, BINDING, PERSISTING,
EXECUTING, EXECUTION_VALIDATING) ist schema-agnostisch.

| Schema-Typ | Status | Validator (in VALIDATING) | Spawn-Engine |
|---|---|---|---|
| `vogon-plan` (Alias `vogon-strategy`) | **production** | `VogonArchitect` — erbt `MagratheaArchitect`: `MagratheaWorkflowLoader.validateYaml(...)` (State-Machine-Parse) + `agent_task.recipe`-Existenz-Check | keine (author-only — persistiert flach nach `_vance/workflows/`; Start via Vogon-Recipe/`workflow_start`) |
| `marvin-recipe` | **production** | `MarvinArchitect` — promptPrefix non-blank + Pebble-Template-Compile + `params`-Map + `allowedSubTaskRecipes`/`recipesOnlyViaExpand` resolve via `RecipeLoader` | Marvin |
| `zaphod-recipe` | **production** | `ZaphodArchitect` — `ZaphodHeadsParser.parseRecipe` (mirrors `ZaphodEngine.buildInitialState`-Validierung) | Zaphod |
| `script-js` | **production** | `JsScriptArchitect` — delegiert an `HactarService.validate(...)` (parse + JSDoc-Header + Tool-Allowlist) | Hactar (via `DirectExecutionSpawn`) |
| `magrathea-workflow` | **production** | `MagratheaArchitect` — delegiert an `MagratheaWorkflowLoader.validateYaml(...)` (State-Machine-Parse) + `agent_task.recipe`-Existenz-Check | keine (author-only, `planOnly`) |
| `benjy-recipe` | **production** | `BenjyArchitect` — delegiert die Params-Shape an das Fail-Fast der Engine selbst (`BenjyFeatureConfig.fromParams`, kein paralleles Validator-Schema) + RecipeLoader-Resolve jeder Referenz (Doer, Controller-Profile, Eskalation) + Kind-Check (Controller = `internal: true`-LightLm-Profile, Doer/Eskalation = spawnbare Worker) | Beny (author-only — das gebündelte `benjy-architect`-Recipe setzt `planOnly: true`) |

Schema-spezifisches Wissen lebt in `SchemaArchitect`-Beans unter
`de.mhus.vance.brain.slartibartfast.architect.*`. Die Lifecycle-
Phasen (`ProposingPhase`, `ValidatingPhase`, `PersistingPhase`) sind
schema-agnostisch und resolved den Architekt über
`Map<OutputSchemaType, SchemaArchitect>`. Neuer Schema-Typ ⇒
neue Bean, keine Edits in den Phasen-Klassen.

**Recipe-Schemas vs. Script-Schemas:** `vogon-strategy`,
`marvin-recipe`, `zaphod-recipe`, `benjy-recipe` produzieren
Recipe-YAML
(persistiert unter `_vance/recipes/_slart/<runId>/<name>.yaml`,
EXECUTING geht durch den `RecipeResolver`).
`script-js` produziert JavaScript (persistiert unter
`_vance/scripts/_slart/<runId>/<name>.js`, EXECUTING spawnt
Hactar direkt via `architect.directExecutionSpawn(...)` — siehe
`SchemaArchitect.DirectExecutionSpawn`). VALIDATING überspringt
für `script-js` die recipe-spezifischen YAML-Parse + `engine:`-
Field-Checks (gesteuert durch `architect.isRecipeOutput()`).

`magrathea-workflow` produziert ein Workflow-Dokument (State-
Machine, KEIN Recipe — kein `engine:`-Feld). Magrathea ist ein
Workflow-Orchestrierungs-Subsystem, keine `ThinkEngine`, die
Slart als Child spawnen und auf ein terminales `ProcessEvent`
warten könnte. Der `MagratheaArchitect` ist deshalb **author-only**:
`isRecipeOutput()=false` (VALIDATING überspringt die recipe-
spezifischen Checks), `persistsAtFlatPath()=true` (PERSISTING
schreibt **direkt** nach `_vance/workflows/<name>.yaml` — den Pfad,
den der `MagratheaWorkflowLoader` auflöst, also sofort per
`workflow_start` startbar, statt in den `_slart`-Sandbox-Bucket).
Das gebündelte `magrathea-architect`-Recipe setzt
`params.planOnly: true` — der Lauf endet nach PERSISTING mit DONE,
ohne EXECUTING/EXECUTION_VALIDATING. Das Ausführen des Workflows
ist ein separater Schritt (`workflow_start`-Tool, Scheduler oder
REST). Der Architect ist nur eine Bean bei
`vance.services.magrathea=true` (wie der Loader).

**MARVIN_RECIPE Output-Form:**
```yaml
name:        <recipe-name>
description: |
  <description>
engine: marvin
params:
  rootTaskKind: PLAN
  maxPlanCorrections: 2
  # optional Marvin-Constraints (aus Phase M-Q)
  allowedSubTaskRecipes: [...]
  recipesOnlyViaExpand: [...]
  allowedExpandDocumentRefPaths: [...]
  requiredChildTemplateRecipeParams: { ... }
  disallowedTaskKinds: [AGGREGATE]
  defaultExecutionMode: SEQUENTIAL | PARALLEL
promptPrefix: |
  Du bist der <name>-PLAN-Knoten.
  Erzeuge GENAU N Children: ...
```

Slartibartfast trifft Shape **plus** Sub-Recipe-Existenz: jeder
Name in `allowedSubTaskRecipes` / `recipesOnlyViaExpand` muss
über den Projekt-`RecipeLoader` auflösen, sonst rejected
`MarvinArchitect`-VALIDATING das Recipe und treibt Re-PROPOSE.

**VOGON_PLAN Output-Form** (seit dem Vogon/Magrathea-Merge: eine Plan-
Grammatik — dieselbe wie ein Workflow, siehe
`specification/public/workflows.md` §2; der Unterschied zum
`MAGRATHEA_WORKFLOW`-Output ist der Rat des `VogonArchitect` —
Urteile und Iteration statt Befehle —, nicht das Format):
```yaml
start: <state-name>
states:
  <name>:
    type: agent_task | gate_task | condition_task | ...
    recipe: <worker-recipe>
    storeAs: <var>
    on: { <outcome>: <next-state> }
  ...
  <terminal-state>:
    type: terminal
```
Persistiert flach nach `_vance/workflows/<name>.yaml` (direkt per
Cascade startbar); Slart startet den Plan nie selbst — der Lauf endet
nach PERSISTING (planOnly bzw. der author-only-Skip in
EXECUTION_PLANNING), der Start ist ein separater Schritt (Vogon-
Recipe, `workflow_start`, Scheduler).

**ZAPHOD_RECIPE Output-Form:**
```yaml
name:        <recipe-name>
description: ...
engine: zaphod
params:
  pattern: COUNCIL
  heads:
    - name: <unique kebab-case head-name>
      recipe: <recipe-name from project, typically ford>
      persona: |
        <distinct perspective / bias / role>
    - ...
  synthesisPrompt: |
    <instruction for the synthesizer turn>
```

Council-Shape-Regeln (validated von `ZaphodHeadsParser`):
2-5 Heads sweet-spot, harter Cap bei
`ZaphodEngine.MAX_HEADS`, eindeutige Head-Namen, jeder Head
referenziert ein Projekt-Recipe. Die `appendProposingContext`
des Architekten liefert dem Slart-LLM die Projekt-Recipe-Liste,
damit Head-Recipes nicht halluziniert werden.

**SCRIPT_JS Output-Form** (JavaScript-Orchestrator-Skript, KEIN
Recipe-YAML):
```js
/**
 * @description <one-liner>
 * @timeout 30m
 * @statements 10M
 * @requiresTools imap_fetch, light_llm_call, inbox_create
 * @allowTools imap_fetch, light_llm_call, inbox_create, mail_move
 */
(function () {
    // …Orchestrator-Logik, vance.tools.call(...), vance.process.spawn(...)…
})();
```

`JsScriptArchitect` ist eine Schema-Architect-Bean wie die
anderen, aber mit drei wesentlichen Unterschieden:

1. `isRecipeOutput()` returns `false` — VALIDATING überspringt
   YAML-Parse, `engine:`-Field-Check und path-persistence-Check.
2. `outputPathSegment()` / `outputExtension()` returnen `"scripts"`
   / `".js"` — PERSISTING schreibt unter
   `_vance/scripts/_slart/<runId>/<name>.js`.
3. `directExecutionSpawn(state)` returned einen
   `DirectExecutionSpawn(engineName="hactar", engineParams={scriptRef,
   language})` — EXECUTING umgeht den `RecipeResolver` und spawnt
   Hactar direkt mit dem persistierten Script.

Validation: `JsScriptArchitect.validateDraftShape` delegiert an
`HactarService.validate(...)` — parse + JSDoc-Header + Tool-
Allowlist-Intersect (single owner aus
`planning/archive/script-architect-executor-split.md` §5.6).

**Mode CREATE/UPDATE für SCRIPT_JS** (Engine-Param
`mode`, default `CREATE`):
- `CREATE` — Script von Grund auf aus Goal + Manuals erzeugen.
- `UPDATE` — Caller liefert `existingScriptRef` (+ optional
  `failureReason`). `LoadingExistingPhase` lädt das Body in
  `state.existingScriptCode`; `JsScriptArchitect.appendProposingContext`
  injects es als „EXISTING SCRIPT"-Block in den User-Prompt.
  PERSISTING schreibt eine neue Version im `_slart/<newRunId>/`-
  Bucket — kein In-Place-Edit der Originaldatei (analog zur
  EDIT-Garantie in §8 für Recipes).

**MAGRATHEA_WORKFLOW Output-Form** (Workflow-State-Machine, KEIN
Recipe-YAML — kein `engine:`-Feld):
```yaml
description: |
  <description>
version: "1"                  # optional
parameters:                   # optional — validated beim workflow_start
  <key>: { type: string, required: true, default: <value> }
bounds:                       # optional — HARTER Stop
  maxTotalCostUsd: <number>
  maxWallclockSeconds: <number>
  maxTaskSpawns: <number>
start: <state-name>           # MANDATORY — muss in states existieren
states:                       # MANDATORY — mind. ein State
  <state-name>:
    type: agent_task          # agent_task | tool_task | shell_task |
                              # script_task | gate_task | timer_task |
                              # condition_task | workflow_task | terminal
    recipe: <recipe-name>     # agent_task: muss ein bekanntes Recipe sein
    params: { prompt: "...", schema: { ... } }
    on: { success: <state> }  # Outcome → Folge-State (Exact-Match)
    catch: { technical_error: <state> }
    retry: { maxAttempts: 3, on: [technical_error, timeout], backoffSeconds: 30 }
```

`MagratheaArchitect` unterscheidet sich von den Recipe-Architekten:

1. `isRecipeOutput()` returns `false` — VALIDATING überspringt
   YAML-`engine:`-Field-Check, justifications-resolve und
   path-persistence-Check; `validateDraftShape` ist der einzige
   Shape-Validierungs-Einstieg.
2. `persistsAtFlatPath()` returns `true` — PERSISTING schreibt nach
   `_vance/workflows/<draft-name>.yaml` (flach, direkt startbar),
   nicht in den `_slart`-Sandbox. Ein existierendes Dokument dort
   wird überschrieben (die Document-Version-Schicht hält Historie).
3. `wantsExecutionValidation()` returns `false` und das Recipe
   setzt `planOnly: true` — kein EXECUTING/EXECUTION_VALIDATING.

Validation: `MagratheaArchitect.validateDraftShape` delegiert an
`MagratheaWorkflowLoader.validateYaml(...)` (derselbe Parser, den
die Runtime beim Start in `StartRecord` einfriert — prüft
`start`/`states`, Transition-Targets, Task-Typen) und prüft
danach, dass jede `agent_task.recipe` über den Projekt-
`RecipeLoader` auflöst (Analog zu Vogons Worker-Check). Die
`appendProposingContext` liefert dem Slart-LLM die Projekt-
Recipe-Liste, damit `agent_task`-Recipes nicht halluziniert
werden.

**Tools.** Dasselbe gilt für `tool_task.tool`: der Architect listet dem
LLM die **Integrations-Tools** des Projekts (die mit `service`, also REST-
und MCP-Packs) mit Parametern (`*` = Pflicht) und den Schlüsseln des
`json` im Ergebnis, damit ein späterer State `${state.x.json.key}` lesen
kann — gelesen aus demselben Dispatcher wie der Endpoint `workflow-tools`
(`workflows.md` §3.3). Die ~450 eingebauten Tools stehen **nicht** im
Prompt. Die Prüfregel `magrathea-tool-task-tools-exist` lehnt ein
`tool_task` ab, dessen Tool-Name es im Projekt nicht gibt, und nennt in der
Korrektur die nächstliegenden Namen (gleiches Wort); Namen mit `${…}` werden
nicht geprüft, und kann der Bestand nicht gelesen werden, scheitert der
Entwurf nicht daran. `VogonArchitect` erbt beides. Details zum
Workflow-Datenmodell: `specification/public/workflows.md`.

**BENJY_RECIPE Output-Form** (Outer-Recipe des Benjy-Orchestrierungs-
Workers — Engine + Params, kein `promptPrefix`):
```yaml
description: ...
engine: benjy
params:
  doRecipe: <recipe-name>                       # Pflicht — Ford-Doer, ein Spawn pro Item
  taskTypes: [info, coding, planning, analysis]   # Teilmenge; Default: alle vier
  features:
    interpret:  { recipe: <light-llm-profile> }  # Pflicht
    route:      { recipe: <light-llm-profile> }  # optional — false = mechanische Fallback-Politik
    check:      { command: "<build/test-cmd>" }  # optional — mechanische Verifikation (Coding-Items)
    evaluate:   { recipe: <light-llm-profile> }  # optional
    reflect:    { recipe: <light-llm-profile> }  # optional
    escalation: { recipe: <spawnbares Recipe> }  # optional — stärkerer Worker für hängende Items
  maxInitialItems: 5                              # Safety-net-Caps, s. benjy-engine.md §4/§6
  workTarget: { kind: RUNNER }
```

Der Architect erzeugt bewusst **nur das Outer-Recipe**: eine
Benjy-Konfiguration ist eine Suite (Outer + Doer + 4 Controller-
Profile), Slart emittiert aber ein Artefakt pro Lauf. Referenzen
werden validiert (Resolve über den Projekt-`RecipeLoader` + Kind-
Check); fehlende Sub-Recipes treiben Re-PROPOSE mit Inventar-Hint —
derselbe offene Punkt wie bei MARVIN_RECIPE (§11, rekursiver Spawn).
Die gebündelten `benjy-*`-Profile und `benjy-do-*`-Doer decken den
Common Case; Shape-Validierung delegiert an `BenjyFeatureConfig.
fromParams` (das Fail-Fast, das die Engine beim ersten Loop-Eintritt
selbst fährt — kein paralleles Validator-Schema, keine Drift).

**Author-only** wie `magrathea-workflow`: das gebündelte
`benjy-architect`-Recipe setzt `params.planOnly: true` — der Lauf
endet nach PERSISTING mit DONE, das generierte Recipe wird danach als
eigener Schritt gespawnt (DONE-Payload trägt den Pfad). Ein Benjy-Lauf
ist ein langlaufender iterativer Worker mit eigenen Doer-Spawns und
Controller-Calls; sein Kostenprofil hat in einem Authoring-Lauf
nichts verloren, und EXECUTION_VALIDATINGs Datei-Pfad-Heuristik
passt auf ein params-only-Recipe nicht. `wantsExecutionValidation()`
und `wantsPathPersistenceCheck()` sind defensiv `false`
(Zaphod-/Magrathea-Präzedenzfall).

**Output-Form additiv erweiterbar.** Eine neue
`SchemaArchitect`-Bean ⇒ neuer Enum-Wert in `OutputSchemaType` ⇒
neue Output-Form-Sektion hier. `ProposingPhase`,
`ValidatingPhase` und `PersistingPhase` werden NICHT geändert
(letztere liest `outputPathSegment`, `outputExtension`,
`persistsAtFlatPath` + `artefactNoun` vom Architekten).

## 5. Lifecycle und Recovery

### Engine.runTurn

Lane-getriggert wie alle Engines. Pseudocode:

```
runTurnInner:
  state = loadState(process)

  // Terminal check FIRST (avoid spurious flickers).
  if state.status in {DONE, FAILED, ESCALATED}:
    closeProcess; return

  // Drain — InboxAnswer flips state in place.
  for msg in ctx.drainPending():
    if msg is InboxAnswer:
      handleInboxAnswer(state, msg)
        // Matcht state.pendingInboxItemId; je nach
        // pendingInboxKind ruft applyConfirmationAnswer oder
        // applyEscalationAnswer.

  advanceOnePhase(state)
  persistState(state)

  // Park check: Inbox-Dialog laufend?
  if state.pendingInboxItemId != null:
    process.status := BLOCKED
    return

  if state.status in {DONE, FAILED, ESCALATED}:
    closeProcess
    return

  process.status := IDLE
  scheduleTurn
```

### Recovery-Mechanik

```
advanceOnePhase:
  // 1. Recovery-Konsum FIRST.
  if state.pendingRecovery != null:
    recoveryCount++
    if recoveryCount > maxRecoveries:
      switch escalationMode:
        case FAIL:     state.status := ESCALATED
        case ASK_USER: postEscalationInbox(); state.status := ESCALATING
      pendingRecovery := null
      return
    state.status := pendingRecovery.toPhase
    // pendingRecovery bleibt erst mal gesetzt — die Ziel-Phase
    // liest den hint ab, setzt es zurück nach Acting.

  // 2. Phase dispatch.
  switch state.status:
    case READY:        → FRAMING
    case FRAMING:      framingPhase.execute() → CONFIRMING
    case CONFIRMING:   confirmingPhase.execute() → GATHERING (außer parked)
    case GATHERING:    gatheringPhase.execute() → CLASSIFYING
    case CLASSIFYING:  classifyingPhase.execute() → DECOMPOSING
    case DECOMPOSING:  decomposingPhase.execute() → BINDING
    case BINDING:      bindingPhase.execute()
                       if pendingRecovery: stay (rolled-back next turn)
                       else: → PROPOSING
    case PROPOSING:    proposingPhase.execute() → VALIDATING
    case VALIDATING:   validatingPhase.execute()
                       if pendingRecovery: stay
                       else: → PERSISTING
    case PERSISTING:   persistingPhase.execute()
                       if planOnly: → DONE
                       else:        → EXECUTING
    case EXECUTING:    executeChildIfNeeded() (idempotent spawn);
                       Process parkt BLOCKED bis ProcessEvent
                       des Childs via drainPending eintrifft.
                       Child-DONE     → EXECUTION_VALIDATING
                       Child-FAILED   → FAILED
    case EXECUTION_VALIDATING:
                       executionValidatingPhase.execute()
                       + ContentValidatingPhase (wenn User-Criteria)
                       if pendingRecovery: → PROPOSING (Recovery-Loop)
                       else: → DONE
    case ESCALATING:   no-op (parked, drainPending wakes us)

  // 3. Safety-net: clear stale recovery if phase didn't.
  if pendingRecovery == consumedRecovery:
    pendingRecovery := null
```

Re-Entry nach Recovery: die Ziel-Phase (DECOMPOSING bzw. PROPOSING)
liest `state.pendingRecovery.hint` als ersten Schritt und packt ihn
in den nächsten LLM-Prompt — dann clears sie pendingRecovery.
Engine's safety-net clear ist nur für stub/no-op-Phasen relevant.

## 6. Engine-Parameter (Steuerung)

Recipe-Author oder Spawn-Caller setzt diese auf `engineParams`:

| Param | Werte | Default | Wirkung |
|---|---|---|---|
| `userDescription` | string | (fallback auf `process.goal`) | Free-text User-Auftrag |
| `outputSchemaType` | siehe §4 | `vogon-strategy` | Welche Recipe-Form generiert wird |
| `planOnly` | boolean | `false` | `true` ⇒ Engine stoppt nach PERSISTING mit DONE; `false` ⇒ Engine spawnt das generierte Recipe als Child und validiert dessen Outputs (EXECUTING + EXECUTION_VALIDATING, siehe §2) |
| `proposingHints` | string | (leer) | Free-text-Append an den PROPOSING-System-Prompt — von Kits/Wrapper-Recipes genutzt, um Recipe-Shape-Konventionen einzuschleusen, ohne die Engine-Prompts zu ändern |
| `confirmationMode` | `DROP_LOW_CONF` \| `KEEP_ALL` \| `ASK_LOW_CONF` | `DROP_LOW_CONF` | Wie low-conf assumed criteria behandelt werden — siehe §7 |
| `escalationMode` | `FAIL` \| `ASK_USER` | `FAIL` | Was passiert bei Recovery-Budget-Erschöpfung — siehe §7 |
| `confirmationThreshold` | double 0..1 | 0.85 | Confidence-Grenze für „high-conf assumed" |
| `maxSpeculativeRatio` | double 0..1 | 0.30 | Max-Anteil speculativer Subgoals |
| `maxRecoveries` | int | 5 | Gesamt-Budget für BINDING+VALIDATING-Recoveries |
| `auditLlmCalls` | boolean | true | LlmCallRecord pro LLM-Call appendieren |
| `mode` | `CREATE` \| `EDIT` \| `UPDATE` | inferred | Explizite Mode-Wahl. Default-Ableitung: `existingScriptRef` gesetzt → UPDATE; `targetRecipeName` gesetzt → EDIT; sonst CREATE. EDIT ist recipe-only (in-place overwrite in `_user/`); UPDATE schreibt in einen neuen `_slart/<runId>/`-Bucket |
| `existingScriptRef` | string | (leer) | UPDATE-mode für SCRIPT_JS: Document-Pfad zum existierenden Script. Pflicht bei UPDATE; LOADING_EXISTING liest das Body und stashed es auf `state.existingScriptCode` |
| `failureReason` | string | (leer) | UPDATE-mode optional: Hactar-`TerminationRationale.failureReason` aus einem prior FAILED-Lauf. Surface im PROPOSING-Prompt als „what went wrong last time"-Kontext. Wird intern auf `state.priorFailureReason` gemapped |
| `targetRecipeName` | string | (leer) | EDIT-mode: existing recipe to patch in `_vance/recipes/_user/<name>.yaml`. FRAMING-LLM kann auch aus User-Beschreibung extrahieren |

Werte sind case-insensitive und tolerant ggü. Dash↔Underscore.
Unbekannte Werte → Default mit WARN-Log.

## 7. Inbox-Dialog (M6.2)

Zwei Stellen können den Engine auf User-Antwort warten lassen:

### CONFIRMATION (mode=ASK_LOW_CONF)

**Trigger:** Mind. ein assumed Criterion hat
`confidence < confirmationThreshold`.

**Mechanik:**
1. ConfirmingPhase postet einen `MaximegalonType.APPROVAL` mit:
   - `title`: "Slartibartfast: N Annahme(n) bestätigen?"
   - `body`: Liste der low-conf Criteria mit text + confidence
   - `payload.kind = "slartibartfast.confirmation"`,
     `payload.criteria = [{id, text, origin, confidence, rationaleId}]`
2. Phase setzt `pendingInboxItemId` + `pendingInboxKind=CONFIRMATION`,
   gibt zurück ohne `acceptanceCriteria` zu setzen.
3. Engine sieht pendingInboxItemId, setzt process status `BLOCKED`.
4. User antwortet via Inbox: `{approved: true|false}`.
5. Engine.drainPending matcht inboxItemId, ruft
   `applyConfirmationAnswer`:
   - `approved=true`: jeder low-conf assumed Criterion bekommt
     `origin → USER_CONFIRMED` (passt anschließend durch).
   - `approved=false`: kein Update (passive Abbruch — die
     Originale bleiben low-conf INFERRED_* und werden in der
     nächsten ConfirmingPhase-Runde gedroppt).
6. ConfirmingPhase läuft erneut, sieht pendingInboxItemId=null,
   keine low-conf-mehr (entweder USER_CONFIRMED oder gleich)
   → normale Partition → status → GATHERING.

### ESCALATION (mode=ASK_USER)

**Trigger:** `recoveryCount > maxRecoveries`.

**Mechanik:**
1. Engine recovery-handler postet `MaximegalonType.APPROVAL` mit:
   - `title`: "Slartibartfast: Recovery-Budget erschöpft — retry?"
   - `body`: Letzter Recovery-Reason + Hint
   - `payload.kind = "slartibartfast.escalation"`,
     `payload.validationReport`, `payload.recipeDraft`.
2. Engine setzt `pendingInboxItemId` +
   `pendingInboxKind=ESCALATION`, status `ESCALATING`.
3. Process status → BLOCKED.
4. User antwortet `{approved: true|false}`.
5. drainPending → `applyEscalationAnswer`:
   - `approved=true`: `recoveryCount=0`, status → PROPOSING
     (frischer Versuch).
   - `approved=false`: status → ESCALATED (terminal close).

### Antwort-Granularität (v1)

Beide Dialoge sind binär (yes/no für die ganze Batch). Per-
Criterion-Decisions wären über `MaximegalonType.STRUCTURE_EDIT`
machbar — wenn Praxis zeigt dass die binäre Antwort zu grob ist.

## 8. Storage-Konvention für generierte Artefakte

Slartibartfast persistiert Recipes als Documents unter dem
Standard-Pfad `recipes/<name>.yaml`. Damit generierte Recipes nicht
mit hand-authored oder kit-installierten Recipes kollidieren, läuft
jeder Slartibartfast-Spawn in einem eigenen **Run-Bucket**:

```
recipes/_slart/<runId>/<recipe-name>.yaml
recipes/_slart/<runId>/audit.json
```

| Komponente | Bedeutung |
|---|---|
| `_slart/` | Namespace-Prefix; matched die Konvention von `_tenant` für System-Projekte |
| `<runId>` | 8-Hex-Char-Prefix einer UUIDv4, einmal beim Spawn vergeben (`architectState.runId`) |
| `<recipe-name>` | Name aus `RecipeDraft.name` (LLM-generiert, kebab-case) |
| `audit.json` | Pretty-printed Jackson-Dump des kompletten ArchitectState — Audit + Reproduzierbarkeit |

Recipe-Schemas (`marvin`/`zaphod`) sind mit `process_spawn(
recipe="_slart/<runId>/<recipe-name>")` direkt spawnbar —
`RecipeLoader` liest Subdirs unter `recipes/` transparent.
VOGON_PLAN und MAGRATHEA_WORKFLOW schreiben stattdessen flach nach
`_vance/workflows/<name>.yaml` (kein Spawn-Target, sondern ein
Dokument, das über die Workflow-Cascade bzw. `workflowPath` startet);
SCRIPT_JS bleibt im `_slart/<runId>/`-Bucket.

PERSISTING ist idempotent (find-or-update). Audit-Write-Failure ist
non-fatal — wenn das Recipe geschrieben ist, gilt der Lauf als
erfolgreich.

**Garantie der Bucket-Trennung.** Solange Slartibartfast
ausschließlich in `recipes/_slart/<runId>/` schreibt, können sich
seine Outputs und Kit-installierte Recipes (`recipes/<name>.yaml`
auf gleicher Ebene) **physikalisch nicht überschreiben**. Diese
Garantie ist die Basis dafür, dass die zwei Schreibpfade in die
Projekt-Konfiguration (deterministischer Kit-Import, LLM-getriebener
Slart-Lauf) heute konfliktfrei nebeneinander existieren. Jede
spätere Erweiterung, die Slartibartfast erlauben würde, bestehende
Recipes außerhalb des `_slart/`-Buckets zu patchen (Edit-Modus),
muss diese Garantie explizit neu verhandeln — sonst überschreibt
ein `kit update` stillschweigend ein Slart-Patch oder umgekehrt.

## 9. DONE-Payload (Vertrag)

Wenn der Lauf DONE erreicht, emittiert die Engine ein ProcessEvent
mit dem ArchitectState als Payload. Schlüssel-Felder für den
Caller:

| Feld | Inhalt |
|---|---|
| `runId` | 8-hex bucket id |
| `outputSchemaType` | siehe §4 |
| `persistedRecipePath` | `recipes/_slart/<runId>/<name>.yaml` |
| `proposedRecipe.name` | Recipe-Name (Resolver-Form: `_slart/<runId>/<name>`) |
| `proposedRecipe.confidence` | 0..1 |
| `childExecutionProcessId` | (nur bei `planOnly=false`) ID des Child-Execution-Process, der das generierte Recipe ausgeführt hat |
| `childExecutionOutcome` | (nur bei `planOnly=false`) `DONE` \| `FAILED` \| `STOPPED` des Child-Lauf |
| `terminationRationale.statedCriteriaSatisfied` | IDs adressierter stated Criteria |
| `terminationRationale.assumedCriteriaTakenForGranted` | high-conf inferred Annahmen |
| `terminationRationale.assumedCriteriaUserConfirmed` | per Inbox bestätigt (M6.2) |
| `terminationRationale.evidenceCoverage` | 1.0 - speculative-ratio |
| `terminationRationale.iterationCount` | wie viele PhaseIterations |
| `terminationRationale.recoveryEvents` | wie viele Recoveries durchlaufen |
| `terminationRationale.finalConfidence` | RecipeDraft.confidence |

Bei `planOnly=true` liest der Caller (typischerweise Arthur) den
Payload und macht entweder:
- direkter Spawn: `process_spawn(recipe="_slart/<runId>/<name>")`
- User-Approval: zeigt Recipe + TerminationRationale im Chat,
  bittet um Bestätigung, dann Spawn.

Bei `planOnly=false` ist das Recipe bereits ausgeführt — der Caller
zeigt das Ergebnis (`childExecutionOutcome` plus die in
EXECUTION_VALIDATING geprüften Output-Dokumente) und hat in der
Regel nichts mehr zu spawnen.

## 10. Verhältnis zu Trillian

Trillian (noch nicht implementiert) wäre **die offene Variante** —
Goal ohne festen Endpunkt, iterative Skelett-Bildung mit
Reflection. Wann was?

| Aspekt | Slartibartfast | Trillian |
|---|---|---|
| Eingabe | Beschreibung + Schema-Typ | Goal (free text) |
| Vorlauf | Phased-Workflow (10 Stages) | Goal-Internalisierung |
| Output | Persistiertes Recipe-YAML | Live-Run mit Skelett+Detail |
| Adaptiv | Nein (fertig nach DONE) | Ja (Skelett kann mid-run mutieren) |
| Latenz | Klein (~30-90s typisch, 6-8 LLM-Calls) | Hoch (Reflection pro Step) |
| Determinismus | Hoch | Mittel |
| Wann | Aufgabe in Recipe-Form passt | Echt offene, langlaufende Aufgabe |

Sie schließen sich nicht aus: Trillian könnte für die
Skelett-Generierung intern Slartibartfast aufrufen, und sonst
frei generieren.

## 11. Open Points

- **Self-Execute greift nur für spawnbare Schemas.** EXECUTING +
  EXECUTION_VALIDATING (+ ContentValidatingPhase + Recovery-Loop
  zurück zu PROPOSING, siehe §2 + §5) laufen für Recipe-Schemas
  (Marvin, Zaphod) und SCRIPT_JS (direkter Hactar-Spawn). VOGON_PLAN
  und MAGRATHEA_WORKFLOW sind **author-only**: `SchemaArchitect.
  supportsChildExecution()` ist false, EXECUTION_PLANNING entscheidet
  ohne LLM-Call SKIP, und der Start des Artefakts ist ein separater
  Schritt (Vogon-Recipe, `workflow_start`, Scheduler). Vor dem Skip-Fix
  routete die Decision-LLM eine konkrete Mission in ein EXECUTING, das
  am Pfad-Shape scheiterte — der Plan war geschrieben, der Lauf FAILED.
- **Sub-recipe-Generation für MARVIN_RECIPE-Output**: heute
  prüft `MarvinArchitect.validateDraftShape` per `RecipeLoader`,
  dass jeder Name in `allowedSubTaskRecipes` /
  `recipesOnlyViaExpand` ein existierendes Projekt-Recipe ist;
  fehlende Namen schlagen VALIDATING fehl und treiben Re-PROPOSE
  mit konkretem Recipe-Inventar-Hint. Was offen bleibt: wenn der
  LLM eine wirklich neue Sub-Recipe braucht, muss heute der User
  ein erweitertes Kit einspielen — ein rekursiver
  Slartibartfast-Spawn pro fehlendem Sub-Recipe könnte das
  automatisieren.
  Gilt genauso für **BENJY_RECIPE**: der `BenjyArchitect` erzeugt
  nur das Outer-Recipe und referenziert Doer + Controller-Profile —
  fehlende Sub-Recipes sind derselbe offene Punkt, nicht ein neuer.
- **Per-Criterion-Decisions im Inbox-Dialog** (Erweiterung von M6.2):
  Statt binär für die Batch — `MaximegalonType.STRUCTURE_EDIT` mit
  einem Bool pro Criterion. Wartet auf konkretes UX-Feedback.
- **Cost-Caps** (`maxLlmCallsPerSpawn`): Aktuell unbegrenzt. Mit
  6-15 Calls pro Lauf (FRAMING + N×CLASSIFYING + DECOMPOSING +
  PROPOSING + Recoveries) ~$0.005-0.02 pro Run — vertretbar, aber
  ein Hard-Cap für entgleiste Recovery-Loops wäre sinnvoll.
- **Constraint-Recursion** (informational): Wenn Slartibartfast
  selbst per `marvin-recipe`-Output ein Marvin-Recipe spawnt, ist
  sein eigenes steuerndes Recipe ebenfalls ein Marvin-Recipe. Das
  ist die Stufe-3-Rekursion aus `instructions/engines.md` §"Level
  drei". Mechanik unverändert — jede Schicht ist ein normaler Lauf.
- **Edit-Modus für bestehende Recipes (Zukunft):** „Tausche in
  Recipe X den Persona-Head Y durch Z" — heute architektonisch
  ausgeschlossen, weil PERSISTING ausschließlich in
  `recipes/_slart/<runId>/` schreibt (siehe §8 Garantie). Wenn
  eingebaut, muss die Bucket-Trennung gegen `kit update` neu
  verhandelt werden.
- **UPDATE-Mode für Pläne (VOGON_PLAN / MAGRATHEA_WORKFLOW):**
  `ArchitectMode.UPDATE` ist v1 bewusst SCRIPT_JS-only (neue Version im
  `_slart/<runId>/`-Bucket, kein In-place-Overwrite). Für Pläne läuft er
  mechanisch, aber das Persisting-Ziel wäre flach
  `_vance/workflows/<llm-name>.yaml` — ein Rename fork still, der
  gleiche Name **überschreibt** den kanonischen Plan, und ein Plan unter
  beliebigem Pfad (`workflowPath`) landet am Ende woanders. Bis das
  geklärt ist (Varianten-Bucket wie bei Scripts oder bewusster
  Caller-gewählter Zielpfad), gilt für Agenten die Prompt-Regel: eine
  Plan-Änderung ist ein Slart-CREATE einer neuen Version (Original
  unangetastet), gestartet über den `recipePath` aus dem DONE-Event.
  Gehört mit dem Recipe-Edit-Modus oben in eine Design-Runde.

## 12. Implementation-Stand

**Stand: implementiert (M0–M6).** Alle Phasen real, alle Engine-
Parameter steuerbar, Inbox-Dialog funktional.

| Milestone | Was | Tests |
|---|---|---|
| M0 | Daten-Modell (DTOs, Enums) | Roundtrip-Test grün |
| M1 | Engine-Skelett mit Stub-Phasen | Lifecycle-Test grün |
| M2 | FRAMING (real LLM) | + ai-test |
| M3.1 | CONFIRMING (pure logic) | unit |
| M3.2 | GATHERING (DocumentService) | unit |
| M3.3 | CLASSIFYING (real LLM) | unit |
| M4.1 | DECOMPOSING + BINDING + Recovery | unit |
| M4.2 | PROPOSING + VALIDATING | unit |
| M4.3 | PERSISTING + TerminationRationale | unit + ai-test (full pipeline) |
| M5 | MARVIN_RECIPE Output — production über `MarvinArchitect` (System-Prompt + 4 Shape-Validatoren inkl. `allowedSubTaskRecipes`-Resolve). | unit + ai-test (`SlartibartfastMarvinRecipeLlmTest`) |
| EX | EXECUTING + EXECUTION_VALIDATING + ContentValidatingPhase | unit + ai-test (FullPipeline) |
| AR | Schema-Architects-Refactor — `SchemaArchitect`-Interface + `VogonArchitect` / `MarvinArchitect` / `ZaphodArchitect`-Beans; `ProposingPhase` + `ValidatingPhase` schema-agnostisch. Plus ZAPHOD_RECIPE als drittes Output-Schema produktionsreif. | unit (`ZaphodHeadsParserTest`) + ai-test (`ZaphodArchitectRecipeShapeLlmTest`) |
| M6.1 | confirmationMode + escalationMode (DROP/KEEP/FAIL) | unit |
| M6.2 | ASK_LOW_CONF + ASK_USER (Inbox-Dialog) | (Tests-Lücke; siehe §11) |
| MW | MAGRATHEA_WORKFLOW Output — author-only `MagratheaArchitect` (`MagratheaWorkflowLoader.validateYaml` + `agent_task.recipe`-Check, `persistsAtFlatPath` nach `_vance/workflows/<name>.yaml`, `planOnly`). SPI um `persistsAtFlatPath()` + `artefactNoun()` erweitert. | unit (`MagratheaArchitectTest`) |
| BA | BENJY_RECIPE Output — author-only `BenyArchitect` (Shape-Delegation an `BenjyFeatureConfig.fromParams` + Referenz-Resolve/Kind-Check, gebündeltes `benjy-architect`-Wrapper-Recipe mit `planOnly`). Dazu die gebündelten Benjy-Varianten `benjy-research` (Research-Doer), `benjy-batch` (route-aus-Billig-Modus) und `benjy-do-research`. | unit (`BenjyArchitectTest` + erweitertes `BenjyRecipeConsistencyTest`) + ai-test (`BenjyArchitectRecipeShapeLlmTest` — kit-los, Evidence aus dem gebündelten SHAPE-Manual; Recovery-Loop empirisch: VALIDATING-Recovery → Re-PROPOSE → PASS) |

Voraussetzungen — alle erfüllt:
- Phase F (Vogon-Inline-strategyPlanYaml; **Historie** — seit dem
  Vogon/Magrathea-Merge erzeugt VOGON_PLAN eine Plan-YAML, siehe §5)
- §2.5/§2.6 Vogon-Branch-Actions — interne Decider/JSON-Output-
  Patterns als Vorlage für die Phase-System-Prompts.
- Phase M/L/O/Q (Marvin-Constraint-Params) — die Konfigurations-
  Knöpfe, die Slartibartfast bei MARVIN_RECIPE setzt.
- Phase N (Marvin-Sequencing) + Phase P (idempotente postActions) —
  damit ein generiertes Marvin-Recipe end-to-end durchläuft.

**Empirisch verifiziert (M5+M4.3 ai-tests):**
- VOGON_PLAN-Output mit komplett parser-validem Plan (Historie: zum
  Zeitpunkt der M5-Verifikation noch als Recipe inkl. inline
  strategyPlanYaml, 4-6 Phasen; heute Plan-YAML, siehe §5)
- MARVIN_RECIPE-Output mit engine: marvin, params (autom.
  defaultExecutionMode + disallowedTaskKinds + allowedExpandDocumentRefPaths
  passend zu Manuals), strukturiertem promptPrefix
- Recovery-Loop greift live (VALIDATING #1 → PROPOSING #2 → VALIDATING #2)
- 0 Halluzinationen bei den getesteten Runs gegen das essay-slart Kit
