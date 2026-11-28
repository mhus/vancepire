# Benjy Architect — Slart-Authoring für Benjy-Recipes

> Status: **UMGESETZT** — `BenjyArchitect` (production),
> `OutputSchemaType.BENJY_RECIPE`, gebündelte Recipes `benjy-architect`,
> `benjy-research`, `benjy-do-research`, `benjy-batch`. Produkt-Wahrheit
> ist `specification/public/slartibartfast-engine.md` §4 (BENJY_RECIPE)
> und `specification/public/benjy-engine.md` §4 (Varianten-Bullet).
> Diese Datei ist Design-Plan und -Historie (warum, verworfene Wege).

## 0. Auslöser

Benjy-Recipes sind hoher Hebel (Feature-Komposition statt Engine-Code),
aber die Outer-Recipe-Params sind die ganze Semantik — ein kaputtes
Recipe fliegt erst beim ersten Loop-Eintritt auseinander (fail-fast mit
klarer Meldung, aber toter Spawn). Gleichzeitig ist Slart die einzige
LLM-getriebene Authoring-Spur in die Projekt-Konfiguration und hat mit
dem `SchemaArchitect`-Refactor ein additives Erweiterungsmuster. Frage:
bekommt Slart einen `BenjyArchitect`, der Benjy-Recipes anlegen und
anpassen kann?

## 1. Entscheidungen (mit Begründung)

1. **Ja — aber nur das Outer-Recipe, referenz-only.** Slart emittiert
   ein Artefakt pro Lauf; eine Benjy-Konfiguration ist eine Suite
   (Outer + Doer + 4 Jeltz-Profile). Sub-Recipes zu generieren wäre der
   Marvin-§11-offene-Punkt (rekursiver Spawn), kein Benjy-Neuland. Die
   gebündelten `benjy-*`-Profile decken den Common Case; der Architect
   validiert Referenzen und treibt Re-PROPOSE mit Inventar-Hint.

2. **Shape-Validierung delegiert an `BenjyFeatureConfig.fromParams`** —
   das identische Fail-Fast, das die Engine beim ersten Loop-Eintritt
   fährt. Kein paralleles Validator-Schema = keine Drift, wenn die
   Engine neue Features/taskTypes bekommt (JsScript→HactarService- und
   Magrathea→MagratheaWorkflowLoader-Präzedenzfall: der Architect
   dupliziert nie Parser-Logik).

3. **Kind-Check über `internal`**: Controller-Features laufen über den
   `LightLlmService` (fordert `internal: true`), Doer/Eskalation werden
   als Processes gespawnt (müssen spawnbar sein). Ein Worker-Recipe im
   Controller-Slot stürbe erst mid-run — der Architect macht daraus
   einen VALIDATING-Fail mit konkretem Hint.

4. **Author-only (`planOnly: true`)** wie Magrathea: Ein Benjy-Lauf ist
   langlaufend und teuer (viele Controller-Calls + Doer-Spawns), und
   EXECUTION_VALIDATINGs Datei-Pfad-Heuristik (≥200 Zeichen pro Pfad)
   passt nicht auf ein params-only-Recipe. `wantsExecutionValidation()`
   und `wantsPathPersistenceCheck()` sind defensiv `false`
   (Zaphod-/Magrathea-Präzedenzfall), damit ein Caller ohne `planOnly`
   nicht in einen sinnlosen Recovery-Loop läuft.

5. **EDIT-fähig gratis**: Slarts `mode: EDIT` (in-place `_user/`-Patch)
   plus der Architect decken genau den praktischen Anwendungsfall
   „check-Command pinnen, `maxInitialItems` hochdrehen, Eskalations-Ziel
   wechseln". Keine neue Engine-Mechanik nötig.

### Verworfene Wege

- **Generischer „recipe-architect"**: VALIDATING müsste benjy-Semantik
  kennen (Feature-Keys, taskTypes, Referenz-Kinds) — ohne sie passierte
  strukturell ungültiges YAML, das die Engine erst zur Laufzeit
  ablehnt. Genau das Muster, das die Schema-Architects abschaffen.
- **Suite-Generierung (Outer + Profile + Doer in einem Lauf)**:
  bricht die Ein-Artefakt-Invariante von PERSISTING und würde die
  `_slart/`-Bucket-Garantie gegen `kit update` komplex machen.
- **promptPrefix im Benjy-Output**: Benjys Outer-Recipe hat keinen —
  die Semantik wohnt in den Jeltz-Profilen. Der Architect fordert
  deshalb bewusst keinen (Marvin tut es, weil dort der PLAN-Knoten
  daraus liest).

## 2. Gebündelte Recipes (gleicher Schritt, handgeschrieben)

| Recipe | Rolle |
|---|---|
| `benjy-architect` | Slart-Wrapper (`engine: slartibartfast`, `outputSchemaType: benjy-recipe`, `planOnly: true`), enge Trigger-Keywords (`benjy-recipe`, …) — „benjy" allein ist der Worker, nicht der Authoring-Auftrag |
| `benjy-do-research` | Zweiter Doer neben `benjy-do-coding`: `research_search`/`research_rich`/`research_document` statt file/exec; gleiche Defer-Liste (Budget für kleine Modelle) |
| `benjy-research` | Outer: taskTypes info/planning/analysis, evaluate+reflect an, kein check (nicht mechanisch), keine Eskalation (kein größerer Research-Worker gebündelt — Route-Escalate endet BLOCKED, das ehrliche Ergebnis) |
| `benjy-batch` | Billig-Modus (`route: false`): rein mechanische Fallback-Politik, DONE bei leerer Queue, `maxInitialItems: 10` (Struktur aus dem Aufgabetext, Entscheidung #23); Safety-Nets bleiben scharf |

## 3. Offene Punkte (v2)

- **ai-test** — **umgesetzt**: `BenjyArchitectRecipeShapeLlmTest` (qa/ai-test),
  bewusst **kit-los**: das Evidence-Manual ist engine-gebündelt
  (`manuals/slartibartfast/benjy-architect/SHAPE.md`), der Test beweist
  damit nebenbei, dass die bundled-self-knowledge-Spur für einen
  wohlgeformten Recipe reicht. Erster Lauf grün (149 s):
  VALIDATING-Recovery → Re-PROPOSE → PASS; Referenzen lösen live im
  Projekt auf, Kind-Vertrag geprüft (Eskalation ging auf `frankie` —
  spawnbar, valid).
- **Rekursive Sub-Recipe-Generierung** — geteilter §11-Punkt mit
  Marvin; falls gebaut, gilt er für beide Architects.
- **Caps-Validierung** (`maxInitialItems >= 1`, `maxToolCalls > 0`):
  heute Engine-Laufzeit; könnte in `BenjyFeatureConfig` einziehen,
  dann erbt der Architect sie gratis.
