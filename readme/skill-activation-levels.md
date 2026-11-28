# Skill-Aktivierungs-Level — Stufe, Recipe-Relevanz, Override-Doc, Stage-Skills

> Implementierungsdoku zu `planning/archive/skill-activation-levels.md`
> (Design + Historie) und `specification/public/skills.md` §4g
> (Produkt-Wahrheit). Abgerundet 2026-10-16 nach Code-Review: Per-Eintrag-
> Merge der Override-Tiers, Tier-Cache mit Event-Invalidierung, strikter
> Schreibpfad, Benjy-Start-Preflight. **v2 (2026-10-13, Plan §7):** Recipe
> sagt per `relevantSkills`, welche Skills Sinn ergeben; Skill sagt die
> Stufe; neue Stufe `hidden`; `agent` ohne Trigger; `advertisedSkills` ersetzt.

## Die Achsen

- **Lebensdauer** (`lifecycle: turn | sticky | shot`, Default `turn`, Plan §8) —
  eine `turn`-Skill gilt für eine Aufgabe (einen Turn) und räumt sich selbst
  auf; `sticky` bleibt; `shot` ist ein Makro. Vor dem Turn aktiviert →
  Body im System-Prompt dieses Turns; vom Agenten mitten im Turn
  aktiviert → Anleitung als `skill_activate`-Ergebnis (progressive
  disclosure). `--sticky`/`--once` erweitern/kürzen pro Aktivierung;
  Recipe-`defaultActiveSkills` sind immer sticky.

- **Stufe der Skill** (`hidden < manual < trigger < agent`) — Konfiguration
  pro Skill + Scope: wie wird die Skill angeboten, *wenn* sie relevant ist
  (`trigger` = Wort-Trigger, `agent` = Liste „Available skills“, **ohne**
  Trigger). Frontmatter `activation:`, fehlend → Ableitung aus `triggers:`
  (vorhanden → `trigger`, sonst → `manual`; unbekannter Wert = Load-Fehler),
  überstimmbar per Override-Doc. Kein Recht — bewusst aktivieren geht auf
  jeder Stufe.
- **Relevanz durch das Recipe** — `relevantSkills` (Namen, `@label` auf
  `tags:`, `!`-Ausschlüsse; fehlt → alles relevant, nur Ausschlüsse → Basis
  alles, `[]` → nichts). Nicht ausgewählt = effektiv `hidden`. Hebt nie an,
  aktiviert nie; `defaultActiveSkills` und Benjy-Stage-Skills nehmen nur
  exakte Namen.
- **Effektive Stufe** — `SkillLevelResolver`: `hidden`, wenn nicht relevant
  oder Modus `hidden`, sonst der Modus. Einzige Quelle für Trigger-Matcher,
  Liste, Skill-Panel und `how_do_i`-Ranking.
- **Aktiv-Zustand** — `ActiveSkillRef` am Prozess, unangetastet von jedem
  Stufen-Wechsel. `enabled: false` bleibt der Kill-Switch.

## Dateien

| Datei | Rolle |
|---|---|
| `vance-api/.../skills/SkillActivation.java` | Stufen-Enum `HIDDEN/MANUAL/TRIGGER/AGENT` + `parse` (tolerant für Frontmatter, strikt am Loader) |
| `vance-api/.../skills/SkillSummaryDto.relevant` | Recipe-Relevanz pro Zeile im prozessbezogenen LIST (Default `true`); effektive Stufe = `relevant ? activation : HIDDEN` |
| `brain/.../skill/SkillLevelResolver.java` | Modus (Override-Doc) + Recipe-Relevanz → effektive Stufe; `forProcess(...)` liest einmal pro Konsument, `Levels.of(skill)` in Memory; `hiddenSkillNames(processId)` fürs Discovery-Ranking; kaputtes Recipe → alles relevant |
| `vance-api/.../skills/SkillActivationSource.java` | Provenance: `FRONTMATTER` / `DERIVED` / `OVERRIDE` |
| `vance-api/.../skills/SkillModeScope/Request/Response.java` | REST-Schreibpfad-DTOs (`@GenerateTypeScript`, Barrel `packages/generated/src/index.ts` ist **hand-ergänzt** — neue Zeile pro neuem DTO) |
| `brain/.../skill/SkillActivationService.java` | Tier-Lesen + **Per-Eintrag-Merge** (outer → inner: `_tenant` → project → `_user_<login>`), Auflösung, `setMode` |
| `brain/.../skill/SkillActivationDocumentListener.java` | `RoutedDocumentChangedEvent` auf `_vance/config/skill_activation.yaml` → `evictTier`; 60 s Caffeine-TTL als Netz für unbenachrichtigte Pods |
| `brain/.../skill/SkillModeController.java` | `POST /brain/{tenant}/skills/{name}/activation` — F1 am Document-Source, 400 auf unbekannten Skill-Name |
| `brain/.../skill/SkillTurnSupport.advertiseSection` | „## Available skills — activate with the skill_activate tool"-Liste: effektive Stufe `agent` (pro Turn aus dem Recipe), ohne aktive Skills, Whitelist, Cap 12, Sortierung |
| `brain/.../skill/SkillTriggerMatcher` | armiert nur effektive Stufe `trigger`; Hook in Arthur, Eddie, Ford, Frankie (+Trillian-Worker), Nutrimat, Wowbagger (nur echte User-Eingabe, keine Pool-Wakeups) |
| `brain/.../tools/skill/SkillActivateTool` | `instructions` (gerenderte Anleitung via `SkillPromptComposer`) im Ergebnis, `sticky`-Param; Ford/Frankie bauen danach die Tool-Liste neu |
| `brain/.../skill/SkillSteerProcessor.activate(…, oneShot, sticky, …)` | Dauer = Lifecycle, verengt durch `--once`, erweitert durch `--sticky`; Spawn-Child immer sticky |
| `brain/.../action/SpawnActionExecutor` | Skills für den Worker (skills.md §7f): `TriggerAction.Recipe.skills` streng vor Engine-Start, Eltern-Skills mit `delegation: carry` nachsichtig; im Worker sticky, Route `IMPLICIT`. `process_spawn.skills`, Arthur `DELEGATE.skills` |
| `brain/.../skill/SkillTurnSupport.turnTools` | Skill-`tools:` + `skill_activate`, sobald die Liste etwas zeigt — das Tool muss im Manifest stehen (Ford/Frankie rendern keinen Deferred-Discovery-Block); Ford, Frankie, Arthur, Eddie, Nutrimat und Wowbagger nutzen es |
| `brain/.../discovery/DiscoveryService` + `CatalogFilter.demoteEntries` | `how_do_i`: `hidden`-Skills des Aufrufer-Prozesses pro Call in eine Schluss-Sektion „Hidden skills“ — gerankt, nicht gefiltert; Cache bleibt prozess-unabhängig |
| `brain/.../skill/SingleShotSkillComposer.java` | geteilte Single-Shot-Validierung: nicht auflösend / disabled / ON_DEMAND-Docs / nichts Komponierbares → Diagnose |
| `brain/.../ai/light/LightLlmRequest` / `Impl` | `userId` + `skills` — Komposition hinter den gerenderten `promptPrefix`, fail-fast pro Call |
| `brain/.../benjy/BenjyFeatureConfig` | `features.<stage>.skills` (nur interpret/route/evaluate/reflect; `check`/`escalation` = Config-Fehler) |
| `brain/.../benjy/BenjyEngine.stageSkillPreflight` | Start-Validierung → BLOCKED mit Diagnose vor dem ersten Controller-Call; Whitelist-Verweigerte einmal journaliert, pro Call gefiltert |
| `brain/.../benjy/BenjyWorkerSpawner` | voller `create`-Overload (Spawner-Fix, auch `AgentTaskExecutor`) + Hub-Skill-Vererbung (`fromRecipe=false`, Args übernommen, Doer-Whitelist, `DoerSpawn.droppedSkills` → Journal) |
| `foot/.../command/SkillSlashCommand` + `SkillCommandHelper` | `/skill mode <name> <mode> [scope]` via `BrainRestClientService.setSkillMode` |
| `client/.../chat/skillCommand.ts` + `SkillPanel.vue` | Web: `/skill mode`-Parsing (vier Werte, REST via `brainFetch`, beide Composer-Hosts mit `projectId`), Stufen-Dropdown im Panel-Detail (schreibt den USER-Tier), Badge = effektive Stufe, Toggle „Ausgeblendete zeigen (N)“ (localStorage, try/catch), Hinweis „für dieses Recipe nicht relevant“ |
| `brain/.../skill/SkillLabelSelector.java` | `relevant(selectors, skill)`: Namen, `@label`, `!`-Ausschlüsse (skills.md §7e); `isMalformed` für den Loader — statisch |
| `brain/.../recipe/RecipeLoader` + `ResolvedRecipe.relevantSkills` | `@Nullable` (fehlt ≠ leer), Form-Validierung, `advertisedSkills` = Load-Fehler mit Hinweis |
| Bundled | Coding-Skills `activation: agent` (außer `commit-message`); `relevantSkills: ["!@coding"]` in arthur/eddie/discuss/analyze/web-research/quick-lookup/benjy-do-research, `["@coding", "@design"]` in coding/benjy-do-coding/code-read/python |

## Warum Per-Eintrag-Merge (und nicht ganzes Dokument)

Skill-Cascade und Kategorien-Doc sind **ganzes Dokument, erster Treffer**
— jedes Dokument ist eine Einheit. Das Override-Doc ist eine **Liste
unabhängiger Einzelentscheidungen**; sein Zweck ist, genau ein Feld zu
überstimmen, ohne die SKILL.md zu forken. Würde der innerste Treffer das
ganze Dokument gewinnen, müsste eine User-Zeile alle Project-Einträge
replizieren. `overrides()` merged deshalb outer→inner im Speicher
(billig), gecacht wird **pro Tier-Dokument** — eine `_tenant`-Änderung
invalidiert nur ihren eigenen Tier-Eintrag, nicht jede gemergte Sicht.

## Schreibpfad-Details

- `setMode` liest die gemergte Sicht **vor** dem Write: überstimmt ein
  innerer Tier den geschriebenen Eintrag (User-Override schattiert z.B.
  einen Tenant-Write), nennt die Antwort die **effektive** Mode + Tier —
  der Caller sieht, dass sein Write noch nicht wirkt.
- Ein malformedes bestehendes Dokument wird **verweigert**, nicht
  überschrieben (der Rewrite würde seine Einträge verwerfen); ein
  Override für eine im Scope nicht auflösende Skill ebenso (Tippfehler
  sähe sonst wie Erfolg aus).
- Serialization alphabetisch — der Doc-Diff zeigt genau den einen
  geänderten Eintrag; handgeschriebene Kommentare überleben den Rewrite
  nicht (dokumentierter Trade-off).

## Tests

- `SkillLoaderActivationParseTest` (Frontmatter-Vertrag inkl. `hidden` und Tippo-Fail),
  `SkillActivationServiceTest` (Tier-Merge, Cache-Eviction, strikter Write,
  Shadow-Tier-Antwort), `SkillActivationDocumentListenerTest`,
  `SkillLevelResolverTest` (Modus × Relevanz, `hidden` wird nie angehoben,
  fehlendes/kaputtes Recipe, `hiddenSkillNames`),
  `SkillTriggerMatcherTest` (nur `trigger` armiert: `manual`, `agent`, `hidden`
  und Recipe-Ausschluss nicht), `SkillSteerProcessorCommandTest`
  (`manual`-Skill per Agent aktivierbar), `SkillTurnSupportTest` (Liste:
  nur relevante `agent`-Skills, Ausschluss-Liste, `[]`, Whitelist/disabled,
  kaputtes Recipe → alles relevant, Sortierung), `LightLlmServiceImplTest`,
  `BenjyFeatureConfigTest` (Selektoren in Stage-Skills = Config-Fehler),
  `BenjyWorkerSpawnerTest`, `ProcessSkillHandlerTest`, `AgentTaskExecutorTest`.
- Relevanz: `SkillLabelSelectorTest` (Name vs. Label, Ausschluss schlägt
  Einschluss, nur Ausschlüsse = alles, `[]` = nichts, Malformed),
  `RecipeLoaderTest` (`relevantSkills` parsen, fehlt = `null`, `advertisedSkills`
  und Selektoren in `defaultActiveSkills` = Fehler), `RecipeDescribeToolTest`,
  `BundledSkillsTest` (Coding-Skills `agent`, jedes Recipe-Label trifft ein
  gebündeltes Tag, Chat-Recipes blenden Coding aus), `CatalogFilterTest`
  (`demoteEntries`), `RecipeLabelSelectorTest` (vance-brain-all1; Tool-Labels
  nur aus `allowedTools*`-Keys), foot `SkillCommandHelperParserTest`
  (`→ hidden(recipe)`).
- Web: `skillCommand.test.ts`, vue-tsc clean.
- E2E (`@Tag("llm")`, `scripts/qa.sh SkillAdvertisingE2ETest`): relevante `agent`-Skill
  steht in der Liste und ist nicht aktiv; ein `!@label`-Recipe blendet dieselbe
  Skill aus; das Modell aktiviert die gelistete Skill selbst per `skill_activate`.
