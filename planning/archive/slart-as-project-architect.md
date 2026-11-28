# Slartibartfast as Project Architect — Phase D

> Status: planning. Follow-up to
> `planning/archive/slart-schema-architects-refactor.md` (phases A/B/C
> implemented 2026-05-23). Where A/B/C made Slart's three output
> schemas (Vogon, Marvin, Zaphod) coherent through the
> `SchemaArchitect`-strategy refactor, phase D pushes Slart from
> one-shot recipe-generator to **named, editable, decidable
> project architecture** — the role §1 of the engine spec
> already promises.
>
> See: `specification/public/slartibartfast-engine.md` §1 (identity), §4
> (output schemas), §8 (storage-bucket guarantee — to be
> renegotiated), §11 (open points), `specification/public/recipes.md`
> (cascade), `specification/public/kits.md` (kit namespace).

## Concept shift

Today: Slart generates **one** recipe per run, persists it to a
sandbox `_slart/<runId>/<name>.yaml`, and (default) executes it
immediately with the user description as goal. This is the
"one-shot architect" model — the recipe IS the run.

Phase D pushes Slart into the **multi-shot architect** model:

| Today | Phase D |
|---|---|
| LLM-named recipe in `_slart/<runId>/` | User-named recipe in `_user/<name>.yaml` |
| Always create | Create or **edit** an existing named recipe |
| Auto-execute with `userDescription` as goal | Explicit execution decision: skip / user-supplied test prompt / generated smoke prompt |
| Recipe is consumed implicitly by Slart itself | Recipe is a **persistent project asset**, consumed later by Zaphod/Vogon/Marvin via `process_create(recipe="<name>", userDescription="<Frage>")` |

This is the cleanest expression of Slart's role: it **builds the
project's architecture** (recipes that are then consumed by the
worker-engines), it does not do the worker-engines' job.

## Bucket renegotiation (§8 spec update)

Slart's permanent write surface in phase D is **one** namespace:

```
recipes/_user/<name>.yaml
```

| Namespace | Owner | Slart access |
|---|---|---|
| `recipes/_user/<name>.yaml` | User-LLM authored (Slart) | **read + write + overwrite** (this is the Phase-D playground) |
| `recipes/_slart/<runId>/<name>.yaml` | Slart sandbox (anonymous runs) | write-only (unchanged from today) |
| `recipes/<name>.yaml` | Kit-installed | **never touched by Slart** |
| `_vance/recipes/...`, bundled classpath | Tenant + system defaults | **never touched by Slart** |

The §8 bucket-trennung guarantee is **preserved for kits** —
`_user/` is a peer namespace, not an override path. `kit update`
never touches `_user/`, Slart never touches `recipes/<name>.yaml`.
Conflict-by-construction is impossible.

## Phase-D sub-phases

### D-1 — Named persistence + `_user/` bucket

Smallest piece, prerequisite for everything else.

- `ArchitectState.recipeName`: optional engine-param. When set,
  `PersistingPhase` writes to `recipes/_user/<recipeName>.yaml`
  instead of `recipes/_slart/<runId>/<llm-name>.yaml`.
- Audit chain (`audit.json`) lands beside it:
  `recipes/_user/<recipeName>.audit.json`.
- Collision check: if `_user/<recipeName>.yaml` already exists,
  Slart refuses to overwrite (D-1 only creates; edit is D-4).
- Engine-param can be set by the caller directly (e.g.
  `process_create(recipe="slartibartfast", params={recipeName: "rat-der-macher", outputSchemaType: "zaphod-recipe"})`).
- Tests: PersistingPhase unit test for the path branch; ai-test
  variant where Slart is spawned with `recipeName` and the
  document lands at the named path.

### D-2 — LLM-driven naming from `userDescription`

User-friendly entry point — no engine-param plumbing.

- FRAMING-LLM output schema extended with a `recipeName` field
  (string-or-null).
- System prompt note: "If the user description includes 'save as
  X', 'speicher es unter X', 'name it X', 'unter dem Namen X',
  emit `recipeName = X`. Otherwise null."
- Engine reads `state.framedGoal.recipeName` → flows into
  `state.recipeName` → reaches D-1's PERSISTING branch.
- Tests: unit for the parsing pattern; ai-test with the
  user-description "Erstelle … und speicher es unter
  'rat-der-macher'" → file lands at `recipes/_user/rat-der-macher.yaml`.

### D-3 — `EXECUTION_PLANNING` decision phase

New mini-phase between PERSISTING and EXECUTING. Eliminates the
"Slart silently fires off a real run with a generated prompt"
risk.

```
… → PERSISTING → EXECUTION_PLANNING → EXECUTING → EXECUTION_VALIDATING → DONE
                       ↘ (skip) → DONE
```

LLM-call with strict structured output:

```json
{
  "decision":  "USE_USER_PROMPT" | "USE_GENERATED_PROMPT" | "SKIP",
  "prompt":    "<string when decision != SKIP, else null>",
  "reason":    "<1-2 sentences>"
}
```

Decision-tree the system prompt encodes:

| User signal in the original description | Outcome |
|---|---|
| Explicit test prompt — "frage 'X'", "teste mit 'X'", "versuch's mit 'X'" | `USE_USER_PROMPT` with the extracted prompt |
| Explicit no-test — "nicht ausführen", "nur anlegen", "kein Test" | `SKIP` |
| Schema is pipeline (vogon, marvin) AND user description names a concrete mission | `USE_USER_PROMPT` with the user description as goal (this matches today's auto-execute behavior) |
| Schema is architecture (zaphod) AND user gave no explicit test signal | `SKIP` (council is a reusable asset — execution is later, with real questions) |
| Schema is architecture AND user said "und teste es mal" | `USE_GENERATED_PROMPT` with a simple test prompt invented by the LLM (e.g. "Wie wird das Wetter?") |

New `ArchitectState` fields: `executionDecision` (enum),
`executionPrompt` (string-or-null), `executionDecisionReason`.

DONE-payload (§9) extended: `executionDecision` lets Arthur /
caller explain "Slart skipped execution because …".

**No smoke-bucket / sandbox-rewrite.** When EXECUTING runs with a
generated prompt, side-effects are real. Risk is contained
because: (a) for pipeline schemas with explicit missions the
behavior is unchanged from today; (b) for architecture schemas
the default is SKIP, generation only happens on explicit user
opt-in. Implementing a side-effect-free smoke-bucket is bigger
than D-3 by an order of magnitude and not justified by current
use cases.

Tests: unit for parser + decision-tree fixtures, ai-test for
the three branches (explicit prompt, explicit skip, default
behavior per schema).

### D-4 — Edit mode for existing recipes

The biggest Phase-D piece. Requires D-1 (`_user/` namespace) as
prerequisite.

**FRAMING-LLM output schema extended** with edit-intent fields:

```json
{
  "mode":                  "CREATE" | "EDIT",
  "targetRecipeName":      "<name> | null",
  "modificationSummary":   "<what to change> | null",
  "recipeName":            "<name for new recipe> | null",
  "framed":                "...",
  "statedCriteria":        [...],
  "assumedCriteria":       [...]
}
```

LLM heuristic for `mode`:
- "Erweitere 'X'", "modifiziere 'X'", "ändere an 'X'", "in 'X'
  füge … hinzu" → `mode=EDIT`, `targetRecipeName="X"`.
- Otherwise `mode=CREATE`.

**New deterministic phase `LOADING_EXISTING`** between FRAMING
and GATHERING, runs only on `mode=EDIT`:

```
1. Resolve path:    recipes/_user/<targetRecipeName>.yaml
2. Load document:   DocumentService.findByPath
   ├─ not found  → ArchitectStatus.ESCALATED
   │              (Inbox: "Recipe 'X' not found in _user/ namespace —
   │              should I create it fresh?")
   └─ found      → continue
3. Parse YAML:     Snakeyaml top-level map
4. Detect schema:  recipeMap.get("engine") →
                    "vogon"   → state.outputSchemaType = VOGON_STRATEGY
                    "marvin"  → state.outputSchemaType = MARVIN_RECIPE
                    "zaphod"  → state.outputSchemaType = ZAPHOD_RECIPE
                    other     → ESCALATED
                    ("Slart can only edit architect recipes
                      (vogon/marvin/zaphod). 'X' is engine='<other>' —
                      edit directly in the document editor.")
5. Stash in state: state.existingRecipeYaml = <raw>
                   state.existingRecipeMap  = <parsed>
                   state.outputSchemaType   = <detected> (overrides any
                                              engineParam-supplied value)
6. → GATHERING
```

**Engine-detection overrides any caller-supplied
`outputSchemaType`.** On edit, the schema is a property of the
existing recipe, not of the user request. The
`SchemaArchitect`-Map-Lookup downstream uses this corrected
value, so PROPOSING/VALIDATING are routed to the right bean
automatically.

**PROPOSING shifts to "patch instead of invent"**:

- Each `SchemaArchitect.proposingSystemPrompt()` gains an
  edit-mode block (rendered only when `state.mode == EDIT`):
  > "You are modifying this existing recipe (full YAML below).
  > Keep ALL existing structures except the ones the modification
  > explicitly requires to change. Emit the COMPLETE modified
  > recipe (no diffs)."
- User prompt includes the existing YAML verbatim plus
  `modificationSummary`.
- Output schema (`RecipeDraft`) unchanged — still one yaml +
  justifications + confidence.
- `justifications`: for unchanged constraint-keys, point at the
  same sg-ids the previous version used (or to a special
  `"unchanged"` sentinel). For changed/new constraint-keys,
  point at the sg-ids that motivate the modification.

**PERSISTING on EDIT**:

- Target path: `recipes/_user/<targetRecipeName>.yaml` (the
  ORIGINAL path, overwrite).
- Audit-json receives a `previousRecipeYaml` field so the
  overwrite is reversible from the audit chain.
- VALIDATING runs unchanged before this step.

**Risk: LLM drift on unchanged sections.** The "keep all
existing structures" prompt-side mitigation may not be enough.
Optional safety-net: a post-PROPOSING diff that flags any
unexpectedly-changed block (e.g., heads not mentioned in
`modificationSummary` whose persona text changed). If diff
ratio exceeds a threshold → recovery loop to PROPOSING with a
hint. This is **v2** — start without it, observe LLM behavior
on real edits first.

Tests:
- Unit test for `LoadingExistingPhase` — known-good Zaphod
  fixture, known-bad fixture (engine: ford), missing fixture.
- AI-test `SlartibartfastEditMarvinRecipeLlmTest` (or zaphod):
  pre-seed a `_user/<name>.yaml`, ask Slart to "Erweitere X um
  Y", assert the resulting file at the same path contains both
  the original structures and the modification.

### D-5 — `ProjectSetupArchitect` for multi-recipe output

Largest piece. Defers to its own follow-up planning doc when D-1
through D-4 are landed.

- New `OutputSchemaType.PROJECT_SETUP` enum value.
- New `ProjectSetupArchitect` bean (SchemaArchitect).
- PROPOSING emits a **list** of `RecipeDraft` (one per
  generated recipe, e.g. four ford-persona-recipes + one
  zaphod-council that references them).
- PERSISTING writes all of them; deterministic naming required
  (LLM-supplied names checked for `_user/<name>.yaml` collision
  before write).
- `EXECUTION_PLANNING` for PROJECT_SETUP defaults to SKIP — by
  design, a project-setup has no single execution mission.
- The Zaphod-with-inline-personae shortcut (one yaml carries
  everything) remains valid for simpler use cases; D-5 is for
  the case where personae need to be individually addressable
  outside the council too.

Open design question for D-5: how to express cross-recipe
references in the LLM output (one head's `recipe:` field points
at another recipe being authored in the same run). Probably a
two-pass PROPOSING — first pass emits the leaf recipes, second
pass emits the composite — with the leaf names locked between
passes.

## Sequence

```
D-1  (named persistence)             — small, no prerequisites
 └─ D-2  (LLM-naming from description) — small, depends on D-1
     └─ D-3  (execution decision phase)  — small/medium, independent of D-1/D-2
         └─ D-4  (edit mode)               — medium-large, depends on D-1
             └─ D-5  (project setup)          — large, depends on D-1 + D-4
```

D-3 is logically independent of D-1/D-2 but the strongest
demand for it comes from architecture-schemas (Zaphod), which
also want named persistence — so cluster them in the same
release.

## ArchitectState additions across the phase

```java
// vance-api/.../slartibartfast/ArchitectState.java

public enum ArchitectMode { CREATE, EDIT }

@Builder.Default
private ArchitectMode mode = ArchitectMode.CREATE;

// EDIT only — names the target recipe to load
private @Nullable String targetRecipeName;
private @Nullable String modificationSummary;
private @Nullable String existingRecipeYaml;
private @Nullable Map<String, Object> existingRecipeMap;

// CREATE only — names the new recipe for _user/ persistence
private @Nullable String recipeName;

// EXECUTION_PLANNING outputs
public enum ExecutionDecision {
    USE_USER_PROMPT, USE_GENERATED_PROMPT, SKIP
}
private @Nullable ExecutionDecision executionDecision;
private @Nullable String executionPrompt;
private @Nullable String executionDecisionReason;
```

`ArchitectStatus` enum gains `LOADING_EXISTING` and
`EXECUTION_PLANNING`. Diagram in spec §2 needs the two extra
phases drawn in.

## DONE-payload (§9) additions

```
mode:                       CREATE | EDIT
targetRecipeName            (EDIT only — names the patched recipe)
recipeName                  (CREATE+named only — names the new recipe)
persistedRecipePath         (always — concrete path written)
executionDecision           SKIP | USE_USER_PROMPT | USE_GENERATED_PROMPT
executionPrompt             (when decision != SKIP — the prompt actually run)
```

Caller (Arthur, or a direct `process_create` user) sees exactly
what Slart did: which file landed where, whether anything was
executed, and what was the input prompt.

## Edge cases to nail down

1. **EDIT target is in the kit namespace.** Spec §8 says Slart
   never touches kit-installed recipes. `LOADING_EXISTING`
   detects this (resolved path != `_user/`) and refuses with an
   actionable message: "Recipe 'X' is kit-installed and not
   editable in-place. Fork into _user/?". For v1 we just
   ESCALATED — the fork-suggestion is future UX.
2. **EDIT target is a slartibartfast-architect-recipe itself**
   (engine: slartibartfast — e.g. `zaphod-architect`).
   ESCALATED with explanation. These live in bundled defaults
   and aren't user-editable.
3. **Naming collision on D-1 CREATE.** Refuse, do not auto-rename.
   The user explicitly said `speicher unter X` — if X exists, the
   intent is probably edit, not silent overwrite. Slart can hint
   "did you mean: erweitere 'X' …?"
4. **D-3 SKIP after EDIT.** Default behavior — Slart edited the
   architecture, no need to test. User can ask "und teste das
   neue Recipe gleich" → `USE_GENERATED_PROMPT`.
5. **Audit-chain crosses edits.** Each edit writes a fresh
   audit.json in the `_slart/<runId>/` run-bucket (unchanged),
   with `previousRecipeYaml` field — so the run-bucket holds the
   trace, while `_user/<name>.yaml` is the live current version.

## Implementation cost (rough)

| Phase | LOC budget | New phases | New AI-tests |
|---|---|---|---|
| D-1 | ~80 | 0 | 1 |
| D-2 | ~50 (prompt + parse) | 0 | 1 |
| D-3 | ~200 | 1 (`ExecutionPlanningPhase`) | 1-2 |
| D-4 | ~700 | 1 (`LoadingExistingPhase`) | 1-2 |
| D-5 | ~1200+ | 0 (new architect bean) | 2+ |

D-1 through D-3 combined ≈ ~330 LOC + 3 ai-tests — that's about
the size of phase A. Achievable as one focused release. D-4 on
top adds another ~700 LOC + 2 ai-tests. D-5 is its own thing.

## Out of scope for Phase D

- Tenant-level write-permissions on `_user/` (RBAC). Future.
- Versioning beyond the audit-json `previousRecipeYaml` field.
  No `_user/<name>.yaml.v1`, `.v2`. Out of scope.
- Cross-tenant recipe-sharing (`_user/<other-tenant>/<name>`). Out.
- Migrating existing recipes from `_slart/<runId>/` to `_user/`
  via Slart. The user can copy manually if needed.
- Recipe-Edit-by-Engines-Other-Than-Slart. Per §1, only Slart
  has LLM-driven write access to project configuration. This is
  not relaxed in Phase D.
