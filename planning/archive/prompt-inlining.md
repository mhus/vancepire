# Prompt-Inlining — von Concat zu Template-Variablen

> Folgearbeit zu `planning/archive/prompt-template-migration.md`. Ziel: in der
> Prompt-Komposition gezielt String-Concats durch Template-Variablen
> ersetzen, sodass Recipe- und Engine-Default-Autoren die **Position**
> der Sub-Blöcke selbst bestimmen können — statt sie immer am Ende
> angehängt zu bekommen.
>
> **Status (2026-05-10):** Phase A (profileAppend-Variable) wird in
> diesem Planning-Doc spezifiziert und implementiert. Phasen B+C
> bleiben offen und werden bei Bedarf nachgezogen.

## 1. Bestand

Nach Phase 4 der Template-Migration ist `promptPrefix` ein Pebble-
Template mit Variablen `tier`, `model`, `provider`, `mode`, `profile`,
`recipe`, `engine`, `lang`, `params`. **Strukturelle Sub-Blöcke**
werden aber weiterhin Code-seitig konkateniert:

| Block | Wo | Wie |
|---|---|---|
| Recipe-`promptPrefix` × ProfileBlock-`promptPrefixAppend` | `RecipeResolver.apply()` | `appendIfPresent(...)` mit `\n\n`-Separator → eine String-Variante auf `process.promptOverride` |
| Engine-Default × Recipe-Override | `SystemPrompts.compose()` | nach `PromptMode` (APPEND mit `\n\n--- recipe extension ---\n\n` / OVERWRITE) |
| Arthur `discoveryBlock` (deferred-tools-Manifest) | `ArthurEngine.buildPromptMessages()` | `base + discoveryBlock` Stringkonkat NACH `compose()` |
| Recipe-Catalog (Arthur) | dynamisch berechnet | als **separate** `VanceSystemMessage.dynamic(...)` |
| Memory-Block | `MemoryContextLoader.composeBlock()` | bei Ford als String concatted in dieselbe Message; bei Arthur als separate DYNAMIC-Message |
| Eddie Persona / Facts / UserContext | `EddieEngine.buildPromptMessages()` | als separate STATIC- bzw. DYNAMIC-Messages |
| Skill-Section | `SkillPromptComposer.compose()` | bei Ford & Arthur als separate `SystemMessage` |
| Archived-Chat-Summaries | pro `MemoryDocument` | je separate `SystemMessage` |

## 2. Cache-Grenze ist die harte Regel

Anthropic prompt-caching markiert den **letzten** STATIC-System-Block
mit `cache_control: ephemeral`. Alles davor ist Cache-Prefix; alles
danach ist DYNAMIC und ändert den Hash nicht. Implementiert in
`AnthropicRequestMapper.buildSystemBlocks` — siehe
`planning/archive/cache-layout-migration.md`.

**Konsequenz für Inlining:** ein DYNAMIC-Block, der per Variable
**innerhalb** des STATIC-Blocks landet, **invalidiert den Cache pro
Turn**. Memory-Inhalt (mutiert oft), Recipe-Catalog (mutiert auf
Recipe-Edits), Eddie-Persona/Facts (mutiert via `LEARN`-Action) sind
out — sie müssen separate DYNAMIC-Messages bleiben.

**Inlining-Kandidaten** sind nur Blöcke, die **stabil pro Recipe ×
Profile** sind oder die ohnehin im STATIC-Prefix wandern:

| Block | Stabilität | Inlining? |
|---|---|---|
| `profileAppend` | stabil pro Recipe × Profile | **ja** (Phase A) |
| Arthur `discoveryBlock` | stabil pro Recipe (Tools des Engine-Default-Sets) | ja (Phase B) |
| Skill-Section (Ford/Arthur) | stabil pro Turn-Skill-Set; Skills wechseln durch Trigger / `/skill` zur Laufzeit | bedingt (Phase C, kontrovers) |
| Memory / Catalog / Persona / Facts | DYNAMIC | **nein** |
| Conversation-History | nicht Prompt-Bestandteil | nein |
| Archived-Chat-Summaries | je doc-eigene Message | nein |

## 3. Phase A — `{{ profileAppend }}`-Variable

### 3.1 Heutiges Verhalten

`RecipeResolver.apply()` (vance-brain/recipe/RecipeResolver.java:166)
ruft `appendIfPresent(r.promptPrefix(), profileBlock.promptPrefixAppend())`
und speichert das Resultat als `effectivePromptOverride`. Der
Profile-Append landet **immer am Ende**. Wenn ein Recipe-Author den
Profile-Note z.B. **vor** seinen Hard-Rules sehen will, geht das nicht.

### 3.2 Neues Verhalten

`profileAppend` wird im Render-Kontext bereitgestellt. Recipe-Template
kann es per `{{ profileAppend }}` an gewünschter Stelle platzieren.
Wenn das Template die Variable **nicht** referenziert UND
`profileAppend` non-blank ist, fällt der Renderer auf das heutige
Auto-Append-Verhalten zurück (Backward-Kompatibilität).

### 3.3 Datenflow

| Heute | Phase A |
|---|---|
| `AppliedRecipe.promptOverride` = `recipe + "\n\n" + profileAppend` | `AppliedRecipe.promptOverride` = `recipe` (raw); `AppliedRecipe.promptOverrideAppend` = `profileAppend` (raw) |
| `ThinkProcessDocument.promptOverride` einzelnes Feld | `promptOverride` + neues `promptOverrideAppend`-Feld |
| `SystemPrompts.compose` rendert ein Template | Rendert beide; setzt `profileAppend` als Render-Variable; entscheidet Auto-Append per `template.contains("profileAppend")` |

### 3.4 Auto-Append-Detection

Sehr einfach: `recipe.promptPrefix.contains("profileAppend")`. Wenn ja
→ Template referenziert die Variable, kein Auto-Append. Wenn nein →
Auto-Append wie heute. False-Positives (z.B. das Wort steht im
Klartext-Prosa-Block) sind extrem selten und das Worst-Case ist „der
Append fehlt" — der Autor sieht das beim ersten Test und korrigiert.

Alternativ überlegt und verworfen:
- **AST-Walk** — overkill, Pebble's Parser-API ist nicht direkt
  exponiert.
- **Explizites `profileAppendMode: auto|inline`-Recipe-Feld** — eine
  zusätzliche Schraube, die niemand setzen würde; der `contains`-
  Heuristik-Pfad reicht.

### 3.5 Affected files

- `AppliedRecipe.java` — neues Feld `promptOverrideAppend`
- `ThinkProcessDocument.java` — neues Feld `promptOverrideAppend`
- `ThinkProcessService.java` — neues `create(...)`-Param
- `RecipeResolver.apply()` — `appendIfPresent` raus; beide Strings separat
- `SystemPrompts.compose` — render-and-blend-Logik
- `PromptContextBuilder` — neuer Setter `profileAppend(String)`
- Alle Spawn-Pfade (5: ProcessCreateTool, ProcessCreateHandler, SessionBootstrapHandler, SessionChatBootstrapper, ZaphodEngine, VogonEngine, MarvinEngine, SlartibartfastFallback) — `applied.promptOverrideAppend()` weiterreichen
- Tests: `RecipeResolverTest`, `SystemPromptsTest` — Cases für referenzierte vs. nicht-referenzierte Variable
- Spec: `specification/public/recipes.md` §5 — Variable-Tabelle ergänzen, Auto-Append-Fallback dokumentieren

### 3.6 Aufwand

~2 Stunden inkl. Tests.

## 4. Phase B — Arthur `discoveryBlock` als Template-Variable

Heute (`ArthurEngine.buildPromptMessages` Zeile 1483):
```java
String base = SystemPrompts.compose(...);
String discoveryBlock = ctx.tools().discoveryBlockMarkdown();
if (discoveryBlock != null && !discoveryBlock.isBlank()) {
    base = base + discoveryBlock;
}
messages.add(SystemMessage.from(base));
```

Der `discoveryBlock` listet die deferred-Tools (Arthur sieht sie nicht
als primary, kann sie aber via `describe_tool` aktivieren). Inhalt
ist stabil pro Recipe — gehört in den STATIC-Cache-Prefix. Per
Variable würde der Recipe-Autor entscheiden, ob/wo er das Manifest
einsortiert (z.B. unter einer Überschrift `## Available helpers`).

Vorgehen:
1. `PromptContextBuilder.deferredTools(String)`-Setter
2. ArthurEngine ruft im `buildPromptMessages` `ctx.tools().discoveryBlockMarkdown()` und setzt es in den Render-Context.
3. Auto-Append-Fallback per `contains("deferredTools")`-Check (analog Phase A).
4. `arthur-prompt.md` wird mit `{{ deferredTools }}`-Marker an passender Stelle aktualisiert.

Aufwand: ~3 Stunden.

## 5. Phase C — Skills-Section inlinen (kontrovers)

`SkillPromptComposer.compose(activeSkills)` liefert einen Markdown-
Block mit den aktiven Skills. Heute eigene `SystemMessage`. Das
Skill-Set ändert sich pro Turn (Trigger-Match, `/skill` Aktivierung)
→ Inlining würde den Cache pro Turn invalidieren, **es sei denn** das
Skill-Set ist tatsächlich stabil über die Session.

Empirisch: in normalen Sessions ändern sich die aktiven Skills selten
(meist Init + sticky), aber die Cache-Wirkung wäre messbar. **Erst
nach Hit-Rate-Analyse entscheiden** (`planning/archive/cache-layout-migration.md`
§13 sieht das ohnehin als nächste Phase).

## 6. Was bewusst nicht inlinable bleibt

| Block | Begründung |
|---|---|
| Memory-Block | DYNAMIC; mutiert pro Settings-Cascade-Edit |
| Recipe-Catalog (Arthur) | DYNAMIC; mutiert auf Recipe-Add/Remove |
| Eddie Persona / Facts | DYNAMIC; mutiert via `LEARN`-Action |
| Eddie UserContext | STATIC, aber separate Message-by-Design für saubere Cache-Hash-Boundary (siehe `planning/archive/cache-layout-migration.md` §1 D2) |
| Archived Chat Summaries | je `MemoryDocument` eigene Message — Inlining ergibt eine Schleife, die der Recipe-Autor nicht steuert (Loops sind aus dem Pebble-Subset bewusst raus) |
| Conversation-History (User/Assistant) | sind keine System-Prompts |

## 7. Roll-back

Phase A ist als ein Feature-Branch implementierbar. Roll-back =
Branch verwerfen. Recipe-YAMLs bleiben kompatibel: ein Template ohne
`{{ profileAppend }}`-Referenz verhält sich identisch zu heute (Auto-
Append am Ende).
