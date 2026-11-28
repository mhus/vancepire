# Slartibartfast — Schema-Architects Refactor + Zaphod Bring-Up

> Status: **Phase A + B + C implemented (2026-05-23).** Spec
> updates landed in `specification/public/slartibartfast-engine.md`
> (§1, §2, §4, §5, §6, §8, §9, §11, §12). All Slart unit tests
> + new `ZaphodHeadsParserTest` green; `ZaphodArchitectRecipeShapeLlmTest`
> and `SlartibartfastMarvinRecipeLlmTest` both pass under real
> LLM execution. Origin: 2026-05-23 conversation about Slart's
> shifting role now that Hactar covers the "complex one-off script"
> use case. Slart's remaining value proposition: the **single
> LLM-driven write path into the project configuration** (recipes,
> later potentially personae / skill frontmatter). One Architect-
> identity, three schema variants underneath.
>
> See: `specification/public/slartibartfast-engine.md`,
> `specification/public/zaphod-engine.md`, `specification/public/recipes.md`,
> `instructions/general/engines.md`.

## Implementation log

- **Phase A — Zaphod-Architect inline.** New
  `OutputSchemaType.ZAPHOD_RECIPE`, new `ZaphodHeadsParser` (pure-static
  validator mirroring `ZaphodEngine.buildInitialState`), new
  `SYSTEM_PROMPT_ZAPHOD` branch in `ProposingPhase`, new
  `RULE_ZAPHOD_RECIPE_PARSES` branch in `ValidatingPhase`, bundled
  `recipes/zaphod-architect.yaml`, kit fixture
  `repos/vance-kits/qa/zaphod-council-slart/`, ai-test
  `ZaphodArchitectRecipeShapeLlmTest`. Live LLM run produced a
  4-head council recipe in 141 s with one BINDING-recovery.
- **Phase B — Strategy refactor.** Three beans extracted under
  `slartibartfast/architect/`: `VogonArchitect`, `MarvinArchitect`,
  `ZaphodArchitect`, sharing the `SchemaArchitect` interface.
  `ProposingPhase` shrunk from 1047 to 551 LOC, `ValidatingPhase`
  from 877 to 477 LOC. Both phases now schema-agnostic; new schemas
  add a bean instead of editing switch arms. Path-persistence check
  became architect-driven (`wantsPathPersistenceCheck()` default
  `true`, Zaphod overrides to `false` — council heads write outputs
  through spawned sub-processes, not direct tool calls in the
  Slart-emitted yaml). Re-run of the ai-test confirmed green
  (141 s, 1 BINDING-recovery) after the path-check fix.
- **Phase C — Marvin promotion.** Implicit through the refactor:
  the `MarvinArchitect` bean ships the full Marvin system prompt
  plus four real validators (promptPrefix non-blank, Pebble compile,
  params map, `allowedSubTaskRecipes`/`recipesOnlyViaExpand`
  RecipeLoader resolve). The earlier "placeholder, production-
  blocked" status documented in spec §4 is obsolete. Live
  `SlartibartfastMarvinRecipeLlmTest` produced a parser-valid
  Marvin recipe in 166 s with one VALIDATING-recovery
  (`marvin-recipe-allowed-recipes-exist`). Spec §4 + §11 + §12
  updated to reflect production status.

## Still open (post-implementation, future work)

- **`MarvinArchitectExecuteLlmTest` (full loop)** — current Marvin
  ai-test is shape-only (`planOnly=true`). A future test should run
  `planOnly=false`, have Slart auto-spawn the Marvin child, watch
  EXECUTION_VALIDATING confirm the kit's declared OUTPUT.md paths
  exist. This is the "close the recursion loop" item that spec §11
  open-points still mention (sub-recipe-generation).
- **Council-aware path-persistence check** — Zaphod currently opts
  out of path-persistence entirely. A schema-specific replacement
  could verify the `synthesisPrompt` (or the head workerInputs at
  spawn time) actually targets the kit's declared OUTPUT paths.
- **Edit-mode for existing recipes** — still architecturally
  excluded; remains the "swap Steve Jobs for Steven Palmer" use
  case to be picked up separately.

## Goal

1. Bring up a **Zaphod-Architect** path so `outputSchemaType=ZAPHOD_RECIPE`
   produces a parser-valid council recipe (heads + persona +
   synthesisPrompt).
2. Refactor the schema-specific bits of `ProposingPhase` and
   `ValidatingPhase` into a **`SchemaArchitect` strategy bean**
   (`VogonArchitect`, `MarvinArchitect`, `ZaphodArchitect`). The
   engine stays one class — the persona stays one persona — but
   the per-schema knowledge is encapsulated per bean.

Non-goals (for this plan):
- Edit-mode ("swap Steve Jobs for Steven Palmer in an existing
  Zaphod recipe"). Slart today writes only to
  `recipes/_slart/<runId>/` and cannot patch existing files. That
  is a separate planning entry — see Open Questions §1.
- Promoting Slart's role to write other project-config classes
  (skills, personae, settings). Out of scope.

## Code anchors (current state)

Schema-specific surface is concentrated in two files:

| File:Line | What is schema-specific today |
|---|---|
| `vance-api/.../OutputSchemaType.java` | Enum with two values: `VOGON_STRATEGY`, `MARVIN_RECIPE` |
| `ProposingPhase.java:66-…` | `SYSTEM_PROMPT_VOGON`, `SYSTEM_PROMPT_MARVIN` constants (~800 lines combined) |
| `ProposingPhase.java:417-419` | `switch(outputSchemaType)` for system-prompt pick |
| `ProposingPhase.java:443, 582-608` | Sub-recipe listing only for `MARVIN_RECIPE` |
| `ProposingPhase.java:52-55` | Javadoc admission: MARVIN path is "v2 concern, placeholder, VALIDATING flags as unsupported" |
| `ValidatingPhase.java:166-168` | `switch` → expected engine name `"vogon" \| "marvin"` |
| `ValidatingPhase.java:205-213` | `if VOGON_STRATEGY` branch for embedded-strategyPlanYaml parse |
| `ValidatingPhase.java` (Marvin rules) | `RULE_MARVIN_RECIPE_SHAPE`, `RULE_MARVIN_PROMPT_PREFIX`, `RULE_MARVIN_RECIPES_EXIST` constants |

Schema-**agnostic** (and therefore staying in the engine shell):
FRAMING, CONFIRMING, GATHERING, CLASSIFYING, DECOMPOSING, BINDING,
PERSISTING, EXECUTING (`SlartibartfastEngine.executeChildIfNeeded`
Z.486-556), EXECUTION_VALIDATING (`ExecutionValidatingPhase`),
ContentValidatingPhase, Recovery-Budget, Escalation-Inbox,
Audit-Chain, Inbox-Dialog (CONFIRMATION + ESCALATION).

That is roughly 80% of the engine. A "three full engine classes"
split was considered and rejected — schema-agnostic code would be
triplicated, and the "Slart = the project architect" identity
would fracture into three.

## Proposed refactor — `SchemaArchitect` strategy

New interface in `vance-brain/.../slartibartfast/architect/`:

```java
interface SchemaArchitect {
    OutputSchemaType type();

    /** System prompt fed into the PROPOSING LLM call. */
    String proposingSystemPrompt();

    /** Append schema-specific context (sub-recipe listings,
     *  shape conventions) to the PROPOSING user prompt. */
    void appendProposingContext(StringBuilder sb,
                                ArchitectState state,
                                ProposingContext ctx);

    /** Recipe `engine:` field that VALIDATING must see in the
     *  generated draft. "vogon" / "marvin" / "zaphod". */
    String expectedEngineName();

    /** Schema-specific shape rules added to the validation
     *  report by VALIDATING — e.g. embedded-strategy-yaml parse
     *  for Vogon, heads-list shape for Zaphod, promptPrefix
     *  presence for Marvin. Returns true on pass. */
    void validateDraftShape(RecipeDraft draft,
                            List<ValidationCheck> report);
}
```

Wiring:
- Three Spring beans: `VogonArchitect`, `MarvinArchitect`,
  `ZaphodArchitect`. Each owns its `SYSTEM_PROMPT_…` constant and
  its validator constants (e.g. `RULE_ZAPHOD_HEADS_SHAPE`).
- `ProposingPhase` injects `Map<OutputSchemaType, SchemaArchitect>`;
  the two `switch` statements collapse to
  `architects.get(state.getOutputSchemaType()).…`.
- `ValidatingPhase` same. The `RULE_VOGON_*` / `RULE_MARVIN_*`
  constants move to the bean that owns them.
- `OutputSchemaType` enum gains `ZAPHOD_RECIPE`.
- No change to engine lifecycle, EXECUTING, EXECUTION_VALIDATING,
  Recovery-Loop, Inbox, Audit, Persistence-Path.

Sequencing — **bring up Zaphod-Architect first, then extract the
abstraction**. Building the strategy interface from two cases
(Vogon + MARVIN placeholder) and discovering the third on contact
is a classic premature-generalization trap. Sequence:

1. **Phase A — Zaphod-Architect inline**: add `ZAPHOD_RECIPE` to
   the enum; add a third `case` arm in `ProposingPhase` and
   `ValidatingPhase` next to the existing two; add
   `ZaphodHeadsParser` (or reuse Zaphod-engine's own parse path)
   for the VALIDATING shape check; add a bundled
   `recipes/zaphod-architect.yaml`. Ship + measure end-to-end with
   an ai-test (council generation).
2. **Phase B — Refactor to `SchemaArchitect`**: now there are
   three real cases, extract the interface, move the constants
   into the beans, delete the `switch` statements. This is a
   mechanical refactor at this point.
3. **Phase C (optional)** — Promote MARVIN path to production.
   Today's MARVIN code is "placeholder; VALIDATING flags as
   unsupported" (ProposingPhase.java:52-55). Once the abstraction
   is in place, finishing MARVIN is a contained piece of work
   that doesn't touch Vogon or Zaphod.

## Spec drift — what `specification/public/slartibartfast-engine.md` says today that doesn't match the code

These need to be corrected (or at minimum flagged) when the
refactor lands. The spec is dated "implementiert (M0-M6)" and is
treated as authoritative — but the implementation has moved
further:

| Spec location | Spec text (paraphrased) | Code reality |
|---|---|---|
| §1 Z.23 | "Slartibartfast plant — er führt nicht aus." | False by default. `planOnly` defaults to `false`; Slart auto-spawns a child execution process via `RecipeResolver.apply` + `ThinkEngineService.start` (`SlartibartfastEngine.executeChildIfNeeded` Z.486-556) and waits for its `ProcessEvent` before reporting DONE. The spec's claim is only true with `planOnly=true`. |
| §2 Z.49-116 phase diagram | Ends at `PERSISTING → DONE`. | Code has at minimum two more phases after PERSISTING: `EXECUTING` (parks on child `ProcessEvent`, Engine Z.440-446) and `EXECUTION_VALIDATING` (structural artifact-existence check, with `ContentValidatingPhase` as a content-quality judge layered behind it). EXECUTION_VALIDATING has its own Recovery-Loop back to PROPOSING with a detailed hint (`ExecutionValidatingPhase` Z.176-265). None of this is in the diagram. |
| §4 Output-Schema-Typen | VOGON_STRATEGY and MARVIN_RECIPE presented as two production-ready outputs. | MARVIN is in fact a **placeholder**: "Marvin-recipe output is a v2 concern … currently emits a placeholder draft and lets VALIDATING flag it as unsupported" (`ProposingPhase.java:52-55`). Today Slart produces only Vogon strategies in practice. §12 "Implementation-Stand" listing M5 as "MARVIN_RECIPE Output unit + ai-test" overstates this. |
| §11 Open Points | Lists "Recursive End-to-End" and "Sub-recipe-Generation for MARVIN_RECIPE" as the two big open items, framed as if Slart still ends at PERSISTING and someone else has to execute. | The first half of "Recursive End-to-End" — Slart spawning its own recipe and reacting to the outcome — is **already implemented** via EXECUTING + EXECUTION_VALIDATING + Recovery-to-PROPOSING. What remains open is genuinely the sub-recipe-generation part (Slart asking for sub-recipes it referenced but doesn't have). The way §11 is phrased today is misleading. |
| §12 Z.522 M5 row | "MARVIN_RECIPE Output unit + ai-test" — listed as complete. | The code admits the path is a placeholder. The M5 row should be "skeleton present, production-blocked, see ProposingPhase.java:52-55". |
| §1 / §4 generally | Output set defined as exactly two schemas. | The "Slart as project-architect" framing now in mind (and the user's Zaphod-architect request) calls for at least a third schema (ZAPHOD_RECIPE), and the architecture should make adding more schemas an additive operation rather than another `switch` arm. |
| §1 Rolle und Einordnung | Slart is described as "one of several meta-engines" parallel with Trillian and Marvin. | The distinguishing property — *Slart is the only LLM-driven write path into project configuration; Hactar writes capabilities (scripts), Kits write deterministic external bundles, Slart writes architecture* — is not stated. This is the framing that justifies why Slart owns the architect role at all. Worth a section. Cross-link to `instructions/general/engines.md` which already lists Slart and Hactar side-by-side under "Meta-Engine" without distinguishing them. |
| §8 Storage convention | `recipes/_slart/<runId>/<recipe-name>.yaml` — implies a one-shot write namespace. | Stays correct as long as Slart only writes new recipes. The moment edit-mode is introduced (out of scope for this plan, but on the user's roadmap), this bucket convention is what protects against Slart/Kit overwrite collisions. Spec should note this guarantee explicitly so a future edit-mode proposal cannot silently break it. |

## AI-test cases per architect

Existing Slart ai-tests are in `qa/ai-test/src/test/java/de/mhus/vance/aitest/`
and share the outcome-tolerant assertion helpers in
`SlartibartfastAssertions.java` (`assertSubstantiveRun` = engine ran +
DONE/FAILED/ESCALATED carries the expected evidence). All new tests
follow the same pattern: real LLM calls, kit-driven fixtures from
`repos/vance-kits/qa/<kitname>`, `@ActiveProfiles("aitest")`, opt-in
only via `wb qa`.

### Vogon-Architect (regression — Phase A & B)

Already covered:
- `SlartibartfastFullPipelineLlmTest` — happy-path Vogon strategy
  generation + self-execute + EXECUTION_VALIDATING on the
  `essay-slart` kit. Must stay green through Phase A (Zaphod added
  inline) and Phase B (Strategy refactor).
- `SlartibartfastRecursiveLlmTest`, `SlartibartfastNullableScanLlmTest`,
  `SlartibartfastGrpcResearchLlmTest`, `SlartibartfastKnowledgeChainLlmTest`,
  `SlartibartfastAmbiguousGoalLlmTest`, `SlartibartfastFramingLlmTest` —
  broader Slart behaviour suite. All must remain green post-refactor.

Out of scope — to be removed independently of this refactor:
`SchoolEssaySlartLlmTest`, `SchoolEssayPlanAndExecuteLlmTest`,
`SchoolEssayExecuteOnDoneLlmTest`. The school-essay-via-Slart path
turned out too complex; the same use case is now handled more
cleanly through a Hactar/script-skill recipe
(`SchoolEssayScriptSkillE2ETest`). These Slart-based variants are
not regression assets and should not block the refactor.

New for Vogon-specific shape (small, fast):
- `VogonArchitectRecipeShapeLlmTest` — generate, then assert beyond
  `assertSubstantiveRun`:
  - `engine: vogon` in the yaml,
  - embedded `params.strategyPlanYaml` parses via
    `StrategyResolver.parseStrategy`,
  - ≥1 phase has a `doc_create_text` or `doc_write_text` postAction
    that targets one of the kit's `OUTPUT.md` paths (this is exactly
    the `RULE_PATH_OUTPUTS_PERSISTED` invariant from
    `ValidatingPhase.java:83-93`, but verified after the run, not in
    the validator). Catches the regression where Slart drops the
    persistence phase under refactor.

### Marvin-Architect (production-promote — Phase C)

Already present but operating against placeholder code:
- `SlartibartfastMarvinRecipeLlmTest` — exists, currently asserts
  shape only (`engine: marvin`, non-blank `promptPrefix`). Today the
  underlying ProposingPhase javadoc admits "currently emits a
  placeholder draft" — the test passes because the shape happens to
  be filled, but the recipe is not guaranteed to be Marvin-PLAN-
  parseable. Phase C tightens this:
  - `params.allowedSubTaskRecipes` non-empty,
  - every entry resolves to a real recipe (`RecipeLoader.cascade`),
  - `MarvinEngine.validatePlanChildren` would accept the recipe (run
    the validator in dry mode, no actual Marvin spawn yet),
  - `promptPrefix` mentions the available sub-recipes (the existing
    "completeness requirement" the system prompt enforces).
- `MarvinArchitectExecuteLlmTest` (new) — Phase C only. Full loop:
  Slart generates marvin-recipe → auto-spawn Marvin child via
  `executeChildIfNeeded` → Marvin's PLAN-LLM consumes the recipe →
  EXECUTION_VALIDATING confirms the kit's declared `OUTPUT.md`
  paths exist. This is the "close the recursion loop" item open
  point §11 calls out in the current spec.

### Zaphod-Architect (new — Phase A)

No coverage today. `ArthurZaphodRecipeTest` exists but routes
Arthur → existing council recipe; it does not exercise Slart
generating one.

New kit: `repos/vance-kits/qa/zaphod-council-slart/` modelled on
`essay-slart`, with manuals describing a council-style use case
(e.g. "give me three perspectives on architecture decision X, then
synthesize"). OUTPUT.md declares the expected synthesis document
path.

- `ZaphodArchitectRecipeShapeLlmTest` — minimum-viable shape check:
  - status DONE, recipe persisted,
  - `engine: zaphod` in the yaml,
  - `params.heads` is a list with ≥2 entries,
  - each head has `name`, `recipe`, `persona` non-blank,
  - `params.synthesisPrompt` non-blank,
  - the recipe parses through whatever Zaphod-side parser the new
    `ZaphodArchitect.validateDraftShape` calls (decide during Phase
    A whether to add `ZaphodHeadsParser` or to inline it in the
    validator).
- `ZaphodArchitectExecuteLlmTest` — full loop. Slart generates,
  auto-spawns Zaphod child, each head runs (Ford-style), Zaphod
  synthesises, EXECUTION_VALIDATING confirms the synthesis document
  exists. Latency budget: 2-4× FullPipeline because each head fires
  its own LLM round-trip.
- `ZaphodArchitectHeadPersonaCustomLlmTest` — variant feeding
  custom personae in the user goal ("council with a security
  reviewer, a performance reviewer, and a UX reviewer"). Asserts
  the generated heads list reflects those three personae verbatim,
  not generic placeholder personae. This is the version of the
  user's "Steve Jobs vs. Steven Palmer" intent that does **not**
  require edit-mode — the customisation lives in the goal text,
  the recipe is generated from scratch.

### Cross-architect regression tests (Phase B)

- `SchemaArchitectWiringSmokeTest` (new, fast — no real LLM,
  Mockito the LLM client) — pure DI test:
  `outputSchemaType=VOGON_STRATEGY/MARVIN_RECIPE/ZAPHOD_RECIPE` each
  resolves to the right `SchemaArchitect` bean in the
  `Map<OutputSchemaType, SchemaArchitect>`-inject pattern, and the
  ProposingPhase/ValidatingPhase code path delegates to it. Catches
  bean-naming regressions on the refactor.
- The existing nine Slart tests collectively double as the
  refactor regression suite. Phase B is "done" when they are all
  green on the rewritten ProposingPhase + ValidatingPhase, with no
  test having been weakened.

### Test budget

Per-test costs from existing pattern (`SlartibartfastMarvinRecipeLlmTest`
header: "1 FRAMING + 3 CLASSIFYING + 1 DECOMPOSING + 1 PROPOSING ≈
$0.01, latency 30-90s"). New tests above:

| Test | LLM calls (typical) | Latency target |
|---|---|---|
| VogonArchitectRecipeShapeLlmTest | ~6 | 30-90s |
| MarvinArchitectExecuteLlmTest | ~6 Slart + ~3-5 Marvin PLAN/WORKER | 2-4 min |
| ZaphodArchitectRecipeShapeLlmTest | ~6 | 30-90s |
| ZaphodArchitectExecuteLlmTest | ~6 Slart + 3-5 head turns + 1 synth | 2-4 min |
| ZaphodArchitectHeadPersonaCustomLlmTest | ~6 | 30-90s |
| SchemaArchitectWiringSmokeTest | 0 (mocked) | <5s |

Total addition: ~5 new LLM-bound tests. Suite stays in the "opt-in
via `wb qa`" tier — none of these should run on the default `wb
build` path.

## Open questions

1. **Edit-mode (Steve-Jobs → Steven-Palmer)**: separate plan
   needed. Today's code architecturally excludes it (PERSISTING
   pins output to `_slart/<runId>/`). When picked up, decide
   whether Slart writes to an override namespace (e.g.
   `recipes/_user/<name>.yaml`) or actually patches the source —
   the latter breaks the Kit/Slart bucket separation that
   currently makes the two write paths non-conflicting.
2. **Architect-tool delegation**: should other engines (Arthur,
   Eddie, Vogon-workers) gain a `slart_create_recipe` /
   `slart_create_council` tool that spawns a Slart sub-process
   inline, or do they always go through `arthur_action DELEGATE
   preset="slartibartfast"`? The latter is what the current
   bundled recipe already supports (`slartibartfast.yaml` Z.8-13).
   Tool-form is more discoverable but adds another LLM entry
   point that has to be permission-gated.
3. **Audit-Chain in Zaphod-Architect**: Vogon-Architect's audit
   chain ties subgoals → strategy-phases via the `justifications`
   map. For Zaphod the natural analog is subgoals → council
   heads, but heads are typically 2-5 entries — the
   justifications structure may be more bookkeeping than insight.
   Decide during Phase A whether to keep the same shape or
   simplify.
