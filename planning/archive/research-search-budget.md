# Research Search-Budget — weicher Gap-Limit via Context-Handler

Status: **gebaut** (2026-08-05), grün.

## 0. Problem

`research_investigate` liefert im Result ein explizites **`gaps`**-Feld („diese Lücken fehlen noch").
Ein gründliches Modell (deepseek-v4-pro beobachtet) arbeitet diese Gaps **brav Suche-für-Suche** ab —
korrektes Verhalten, aber mit dem angehobenen Natural-Stop-Cap (Ford, `maxIters` 8→100) lief das in
*einem* Turn bis ~26 verschiedene `research_search`-Calls / ~96 s. (Das Gap-Chasing ist echt und
gewollt; der frühere `maxIters=8` hat es nur *abgeschnitten* → wirkte wie „ging in einem durch".)

**Wichtig:** Es war **kein** Loop-Bug. Erste Analyse zeigte eine „`[A,B]→[A,B]→…`"-Verdopplung — das war
ein grep-Artefakt (der LLM-Trace dumpt bei jedem Request die ganze wachsende Conversation). Nach call-id
dedupliziert: 26 **verschiedene** Suchen, monoton, kein Re-Dispatch. Die Loop-Mechanik ist korrekt.

## 1. Lösung — weiches Budget, kein harter Cut

Ein harter Cap ist das falsche Werkzeug (schneidet ohne sinnvolles Ergebnis ab; der Turn stoppte hier eh
bei ~15 Iterationen < 100). Stattdessen ein **Gradient**: je mehr Recherchen, desto stärker der Druck,
zu synthetisieren — das Modell entscheidet selbst und behält immer ein sinnvolles Ergebnis.

**Architektur (bewusst nicht in den Engines):** research-spezifische Logik gehört nicht in die
generische Ford-Loop. Zwei Teile:

1. **Generischer `TurnContextHandler` + `TurnContextHandlerRegistry`** (`thinkengine`): Engines rufen
   die Registry **einmal pro Request** (vor dem LLM-Call) mit der **laufenden** Message-Liste. Ein
   Handler darf eine augmentierte **Kopie** zurückgeben, um within-turn-Kontext zu injizieren. Anders
   als `SystemPromptComposer`/Addon-Fragmente (die einmal am Turn-Start rendern) sieht das die *live*
   Conversation. Verdrahtet in Ford, `StructuredActionEngine` (Arthur/Eddie), Frankie — je **eine**
   generische Zeile, kein feature-spezifischer Code.
2. **`ResearchSearchPressureHandler`** (`zarniwoop`): zählt `research_*`-Tool-Results **direkt in der
   Conversation** (kein separater Zähler, Fenster = natürlich der Turn) und hängt bei ≥6 einen sanften,
   bei ≥12 einen starken „jetzt synthetisieren"-Hinweis als `SystemMessage` an. **Ephemer** — nur für
   diesen einen Request, persistiert nie, akkumuliert nicht (augmentierte Kopie, canonical `messages`
   bleibt unangetastet).

`maxIters` bleibt nur **harter Runaway-Backstop** (Ford + Ford-Recipes 100→40). Der Steuermechanismus
ist das weiche Budget, nicht der Cap.

## 2. Warum diese Stelle

- **Engine-agnostisch**: Ford/Arthur/Eddie/Frankie erben es, ohne research-Code zu tragen.
- **Zähler aus der Conversation**: kein Zeitfenster-Hack (wie es der `ZarniwoopService`-Tool-Result-
  Ansatz gebraucht hätte, weil die Tool-Schicht keine Turn-Grenzen kennt).
- **Wiederverwendbar**: künftige dynamische Per-Turn-Kontext-Injektion (Voice, Guard, …) kann denselben
  Hook nutzen.

## 3. Code

- `thinkengine/TurnContextHandler.java`, `thinkengine/TurnContextHandlerRegistry.java` (neu, generisch).
- `zarniwoop/ResearchSearchPressureHandler.java` (+ Test) — Schwellen 6/12.
- Hook-Aufruf in `Ford`, `StructuredActionEngine`, `FrankieEngine` (je eine Zeile am Request-Build).
- `Ford.MAX_TOOL_ITERATIONS` + Recipes `ford/analyze/code-read/web-research/python/creator/default`
  → `maxIterations: 40`.
