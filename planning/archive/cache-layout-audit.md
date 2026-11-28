# Cache-Layout-Audit: Recipes, Prompts, Engine-Code

> Audit zur Stufe 5 von `planning/archive/prompt-caching.md` /
> `specification/public/prompt-caching.md` §5. Zweck: prüfen, ob die in
> `vance-defaults/` gebundenen Recipes und Prompts plus die
> Engine-Code-Pfade die Layout-Konvention einhalten — alles vor dem
> Cache-Marker bit-stabil, dynamische Inhalte dahinter.

## 1. Executive Summary

| Bereich | Geprüft | Status |
|---|---|---|
| Recipes (`vance-defaults/recipes/*.yaml`) | 13 | ✅ alle sauber |
| Prompt-Files (`vance-defaults/prompts/*.md`) | 8 + marvin-plan.md | ✅ alle sauber |
| Engine-Code Prompt-Aufbau | 4 (Arthur, Eddie, Ford, Marvin) | ⚠️ **2 kritisch** (Arthur, Eddie) |

**Kernbefund:** Recipes und Prompts sind statisch — keine Migration
nötig. Aber **`ArthurEngine.buildPromptMessages()` und
`EddieEngine.buildPromptMessages()` hängen dynamische Inhalte an die
System-Message *vor* der Übergabe an den Provider**. Das schwächt den
Cache-Effekt erheblich. Ohne Engine-Anpassung greift der gerade gebaute
Anthropic-Cache nur in trivialen Fällen.

**Empfehlung:** Beide Engines so umbauen, dass dynamische Blöcke in
**eigene** System-Blöcke nach dem Cache-Marker kommen. Mapper muss
mehrere System-Blöcke unterstützen (Cache-Marker auf dem letzten
statischen, nicht dem absolut letzten Block). Aufwand: ~3–4 Tage.

## 2. Recipes (✅ alle sauber)

13 YAML-Files unter `vance-brain/src/main/resources/vance-defaults/recipes/`:

`arthur.yaml`, `ford.yaml`, `marvin.yaml`, `marvin-worker.yaml`,
`default.yaml`, `analyze.yaml`, `web-research.yaml`, `quick-lookup.yaml`,
`code-read.yaml`, `waterfall-feature.yaml`, `zaphod.yaml`,
`council-three-perspectives.yaml`, `council-bmad-build.yaml`.

**Befund:** Keine Timestamps, keine User-/Project-/Session-IDs als
Klartext, keine `{{...}}`/`${...}`-Substitutionen, die mit dynamischen
Werten gefüllt würden. `dataRelayCorrection`-Strings mit `%d` werden
zur Laufzeit *nach* dem Cache-Marker eingefüllt (in der Tool-Result-
Message), nicht im System-Block.

`promptPrefix` / `promptOverride` / `promptDocument` aller Recipes sind
bit-stabil. Profile-Blöcke (`foot`, `web`, `default`) sind statische
Client-Kontext-Texte — wechseln pro Verbindungstyp, aber sind innerhalb
einer Session konstant.

**Migration:** keine.

## 3. Prompt-Files (✅ alle sauber)

8 Markdown-Files unter `vance-defaults/prompts/`:

`arthur-prompt.md`, `arthur-prompt-small.md`, `eddie-prompt.md`,
`eddie-prompt-small.md`, `ford-prompt.md`, `ford-prompt-small.md`,
`zaphod-synthesis.md`, `marvin-aggregate.md` (+ `marvin-plan.md`,
falls vorhanden).

**Befund:** Reine Anleitungs-Prosa und strukturierte Output-Formate.
Keine Variablen, keine Datums-Stempel, keine Hardcoded-IDs. 100%
cache-stabil.

**Migration:** keine.

## 4. Engine-Code (⚠️ 2 kritisch)

Dies ist der eigentliche Migrationsbedarf.

### 4.1 ArthurEngine (kritisch)

**Datei:** `vance-brain/.../arthur/ArthurEngine.java` Zeilen ~897–946
in `buildPromptMessages()`.

**Code-Pfad:**

```java
String base = SystemPrompts.compose(process,
        engineDefaultPrompt(process, modelSize), modelSize);
String withCatalog = base + buildRecipeCatalogSection(process);

String memoryBlock = memoryContextLoader.composeBlock(process);
if (memoryBlock != null && !memoryBlock.isBlank()) {
    withCatalog = withCatalog + "\n\n" + memoryBlock;
}

messages.add(SystemMessage.from(withCatalog));   // ← alles in EINEN System-Block
```

**Dynamische Inhalte, die in den Cache-Block landen:**

1. `buildRecipeCatalogSection(process)` — lädt aktive Rezepte zur
   Laufzeit, baut Bullet-Liste. Inhalt hängt von Tenant + Project ab.
   Cache bricht, sobald ein Recipe hinzugefügt/entfernt wird oder der
   Process das Project wechselt.
2. `memoryContextLoader.composeBlock(process)` — Cascade-Memory aus
   Settings (User-Memory, Project-Memory). Innerhalb einer normalen
   Chat-Session typisch stabil; bei Memory-Updates bricht der Cache.

**Praktischer Cache-Effekt heute:**

- Single-User-Session ohne Memory-Updates: Cache greift ab Turn 2.
- Multi-Project-Switch in der gleichen Session: Cache bricht beim Wechsel.
- LEARN-Operationen (Memory-Update): Cache bricht.

**Cache-Hit-Rate-Schätzung (heute):** 50–70%, je nach Session-Pattern.

### 4.2 EddieEngine (kritisch)

**Datei:** `vance-brain/.../eddie/EddieEngine.java` Zeilen ~1228–1270
in `buildPromptMessages()`.

**Code-Pfad:**

```java
String base = SystemPrompts.compose(process, …, modelSize);

String userBlock = composeUserContextBlock(process);    // userId, displayName
if (userBlock != null && !userBlock.isBlank()) base = base + "\n\n" + userBlock;

String personaBlock = composePersonaBlock(process);     // eddie/persona.md
if (personaBlock != null && !personaBlock.isBlank()) base = base + "\n\n" + personaBlock;

String factsBlock = composeFactsBlock(process);         // eddie/facts.md
if (factsBlock != null && !factsBlock.isBlank()) base = base + "\n\n" + factsBlock;

String memoryBlock = memoryContextLoader.composeBlock(process);
if (memoryBlock != null && !memoryBlock.isBlank()) base = base + "\n\n" + memoryBlock;

messages.add(SystemMessage.from(base));   // ← alles in EINEN System-Block
```

**Dynamische Inhalte, die in den Cache-Block landen:**

1. `composeUserContextBlock()` — z.B.
   `"You're talking to **Wile** (login: `wile`)."` — User-spezifisch.
   Stabil pro Session/User.
2. `composePersonaBlock()` — `eddie/persona.md` aus User-Hub-Project.
   User-spezifisch. Wird durch `LEARN`-Action mutiert.
3. `composeFactsBlock()` — `eddie/facts.md`, **append-only Journal mit
   Datums-Stempeln** wie `[2026-05-03] Birthday: 15. April`. User-
   spezifisch. Wird durch `LEARN`-Action erweitert.
4. `memoryContextLoader.composeBlock(process)` — wie Arthur.

**Praktischer Cache-Effekt heute:**

- Single-User-Session ohne LEARN: Cache greift ab Turn 2.
- LEARN-Operation (Persona/Facts-Update): Cache bricht. Eddie ist
  Lernende — LEARN passiert regelmäßig, nicht selten.
- Multi-User-Setup (mehrere Eddies parallel im selben Brain-Instance):
  jeder User hat seinen eigenen Cache — das ist normales Verhalten,
  keine Regression. Aber Cache-Build-Aufwand pro User.

**Cache-Hit-Rate-Schätzung (heute):** 40–60% bei Lern-aktivem Eddie.

### 4.3 Ford (✅ kein Befund)

**Datei:** `vance-brain/.../ford/Ford.java` (~600+ Zeilen).

Spot-Check zeigt keinen vergleichbaren Aufbau dynamischer Blöcke im
System-Prompt. Ford ist Worker — bekommt einen Auftrag, führt aus.
Sein System-Prompt ist primär statisch + Recipe-Override. Cache greift
voll.

**Migration:** keine.

### 4.4 Marvin (✅ kein Befund)

Marvin ist Tree-Engine, Prompts werden pro Knoten-Typ (PLAN/AGGREGATE/
WORKER-Spawn) frisch zusammengebaut. Caching profitiert hier weniger —
jeder Knoten ist anders. Aber kein Verstoß gegen die Layout-Konvention.

## 5. Migrations-Optionen

Drei Varianten zur Behebung der Arthur/Eddie-Blocker:

### Option A — Mehrere System-Blöcke, Marker auf dem statischen (EMPFOHLEN)

Anthropic-API erlaubt mehrere System-Blöcke (Array). Marker auf den
*letzten statischen* setzen, dynamische Blöcke kommen *danach* — gehören
weiterhin zum `system`-Content (semantisch korrekt), sind aber außerhalb
des Cache-Hashes.

**Engine-Änderung (Arthur, analog Eddie):**

```java
// statischer Teil — wird gecached
String staticSystem = SystemPrompts.compose(process,
        engineDefaultPrompt(process, modelSize), modelSize);
messages.add(SystemMessage.from(staticSystem));

// dynamische Blöcke — eigene System-Messages, hinter Cache-Marker
String catalog = buildRecipeCatalogSection(process);
if (!catalog.isBlank()) messages.add(SystemMessage.from(catalog));

String memoryBlock = memoryContextLoader.composeBlock(process);
if (memoryBlock != null && !memoryBlock.isBlank()) {
    messages.add(SystemMessage.from(memoryBlock));
}
```

**Mapper-Änderung (`AnthropicRequestMapper`):**

Statt „Marker auf letztem System-Block" → „Marker auf dem letzten
**statischen** System-Block". Dafür braucht's einen Marker auf der
SystemMessage — Java-seitig ein Wrapper-Type, oder ein Property-Hint
am SystemMessage-Content.

Pragmatischer Vorschlag: ein eigenes Vance-internes Marker-Konzept,
z.B.

```java
// Marker-Tag auf der SystemMessage; Standard ist STATIC
SystemMessage.from(staticSystem, MessageMeta.STATIC)  // → bekommt cache_control
SystemMessage.from(catalog, MessageMeta.DYNAMIC)      // → kein cache_control
```

Mapper bekommt diese Tags und entscheidet pro Block. Wenn keine Tags
gesetzt sind, fällt der Mapper auf das aktuelle Verhalten zurück
(Marker auf dem letzten — kein Regression-Risiko).

**Bewertung:**
- ✅ Saubere Semantik (alles bleibt System-Content)
- ✅ Cache greift voll auf den statischen Teil
- ✅ Bei LEARN-Operationen ist nur der dynamische Teil betroffen, statischer
  Cache bleibt warm
- ⚠️ Mapper-Erweiterung nötig (Tag-Mechanik)
- ⚠️ SystemMessage in langchain4j erlaubt direkt keine Custom-Metadaten —
  Workaround per ID-Suffix oder eigene Wrapper-Klasse

**Aufwand:** ~3 Tage (Mapper-Tag-Mechanik 1 Tag, Arthur-Migration 0,5
Tage, Eddie-Migration 0,5 Tage, Tests 1 Tag).

### Option B — Dynamische Blöcke als User-Message-Header

Statt mehrerer System-Blöcke wird der dynamische Inhalt als erste
User-Message in der `messages`-Liste gerendert:

```
system: [statischer Teil] ← Cache-Marker
user:   [Context: Recipe-Liste / User-Context / Persona / Facts]
user:   [eigentliche User-Anfrage]
```

**Bewertung:**
- ✅ Cache greift voll
- ⚠️ Semantisch unsauber — Memory-Block ist konzeptuell nicht User-Input
- ⚠️ Bei jedem Turn werden zwei User-Messages davor gelegt, das Modell
  könnte das Kontext-Block als Teil des User-Inputs missinterpretieren
- ✅ Keine Mapper-Änderung nötig

**Aufwand:** ~1 Tag. Aber Engine-Tests müssen prüfen, ob das Modell-
Verhalten gleich bleibt.

### Option C — Dynamische Inhalte minimieren

Reduzieren statt verschieben:

- Recipe-Katalog (Arthur): nur **wenn** der User explizit nach Recipes
  fragt → on-demand via `recipe_list`-Tool. Block ganz raus aus
  System-Prompt.
- User-Context (Eddie): unter 100 Zeichen, Cache-Verlust bei
  User-Wechsel ist OK (=jeder User hat eigenen Cache, ist normal). Lassen
  wo es ist.
- Persona/Facts (Eddie): das ist eigentlich der Kern von Eddies Identität,
  nicht beliebig kürzbar.
- Memory-Block: optional dynamisch verlagern, oder nur seine Existenz
  auf-Demand laden.

**Bewertung:**
- ✅ Wenig Code-Änderung
- ❌ Verändert Engine-Verhalten (Eddie verliert Persona-Awareness im
  System-Prompt — wahrscheinlich Verhaltens-Regression)
- ❌ Recipe-Katalog out of System-Prompt schwächt Arthurs Delegierungs-
  Heuristik

**Aufwand:** ~2 Tage, aber **hohes Verhaltens-Risiko**. Nicht
empfohlen.

## 6. Empfehlung

**Option A** (mehrere System-Blöcke + Mapper-Tags). Begründung:

1. **Semantisch korrekt**: dynamische Inhalte bleiben System-Content.
2. **Cache-effektiv**: statischer Teil greift voll, LEARN bricht nur
   den dynamischen Block-Hash, nicht den statischen Cache.
3. **Kein Engine-Verhaltens-Risiko**: das Modell sieht denselben
   Inhalt, nur in zwei System-Blöcken statt einem.
4. **Zukunftssicher**: andere Engines, die später dynamische Blöcke
   einbauen wollen (z.B. Working-Memory aus
   `eddie-moderator-erweiterung.md`), können dieselbe Mechanik nutzen.

## 7. Konkrete Migrations-Schritte (Option A)

### Schritt 1 — Mapper-Tag-Mechanik (1 Tag)

`vance-brain/ai/MessageMeta.java` — neues Enum oder Marker-Interface:

```java
public enum SystemBlockKind {
    STATIC,   // → cache_control, default für SystemMessage.from()
    DYNAMIC   // → kein cache_control
}
```

Wrapper-Klasse oder `dev.langchain4j.data.message.SystemMessage`-
Subklasse. Alternativ: Map-basierte Side-Channel
(`Map<SystemMessage, SystemBlockKind>`), die der Mapper aus dem
ChatRequest extrahiert.

**Zentrale Logik in `AnthropicRequestMapper.buildSystemBlocks()`:**

Marker auf den letzten Block setzen, der `STATIC` ist. Wenn alle Blöcke
`STATIC` sind: aktuelle Logik (Marker auf letztem). Wenn alle `DYNAMIC`:
kein Marker setzen (defensiv, sollte praktisch nicht vorkommen).

### Schritt 2 — Arthur-Migration (0,5 Tage)

`ArthurEngine.buildPromptMessages()` umbauen wie in §5 Option A
gezeigt. Tests in `vance-brain/src/test/java/.../arthur/` ggf.
anpassen.

### Schritt 3 — Eddie-Migration (0,5 Tage)

`EddieEngine.buildPromptMessages()` umbauen — vier dynamische Blöcke
als drei separate System-Messages (User-Context und Persona könnten
zusammen, weil sie semantisch eng zusammengehören; Facts und Memory
separat).

### Schritt 4 — Tests (1 Tag)

Neue Unit-Tests in
`vance-brain/src/test/java/.../ai/anthropic/AnthropicRequestMapperTest`:

```java
@Test
void cacheMarker_setsOnLastStaticBlock_whenDynamicBlocksFollow();

@Test
void cacheMarker_setsOnLastBlock_whenAllStatic();

@Test
void noCacheMarker_whenAllBlocksDynamic();
```

Plus Integration-Test in `qa/ai-test/`:

```java
@Test
@EnabledIfApiKeys
void cacheHit_persistsAcrossTurnsWithChangingMemory() {
    // 1. Spawn Eddie-Process
    // 2. Steer "hi" → trace[0].cacheCreationInputTokens > 0
    // 3. Memory-Update via LEARN-Action
    // 4. Steer "what's my birthday?" → cacheReadInputTokens > 0
    //    (statischer Block hat noch Cache-Hit, dynamischer ist verändert)
}
```

### Schritt 5 — Spec-Update (0,5 Tage)

`specification/public/prompt-caching.md` §5 erweitern: Cache-Marker sitzt nicht
zwingend auf der letzten System-Message, sondern auf der letzten
**statischen** — gesteuert über `SystemBlockKind`-Tag. Layout-
Konvention bleibt: statisch oben, dynamisch unten — aber jetzt sauber
in mehreren System-Blöcken statt String-Konkatenation.

## 8. Aufwand & Reihenfolge

**Gesamt:** ~3 Tage.

**Empfohlene Reihenfolge:**

1. Schritt 1 (Mapper-Tag) zuerst — alleine testbar, kein Engine-Risiko.
2. Schritt 2 + 3 parallel (Arthur, Eddie) — sind unabhängig.
3. Schritt 4 + 5 zum Schluss — bestätigen Funktion + dokumentieren.

**Nicht-Blocker:** Caching-Code ist heute funktional — nur die
Cache-Hit-Rate ist sub-optimal. Production-Deploy ist möglich vor der
Migration; sie kann nachgezogen werden, wenn Telemetrie zeigt, dass
Hit-Rate < 70% bleibt.

## 9. Bonus-Befund: Recipe-Katalog-Section in Arthur

Der `buildRecipeCatalogSection(process)`-Block in Arthur ist eine
**Working-Aid** für das Modell („hier sind die Recipes, die du
spawnen kannst"). Bei Migration zu Option A landet er hinter dem
Cache-Marker.

**Frage:** ist der Block überhaupt noch nötig? `recipe_list` und
`recipe_describe` sind als Tools verfügbar — das Modell kann den Katalog
on-demand abrufen. Wenn der Block raus könnte, wäre das ein
zusätzlicher Token-Spar-Effekt.

→ Empfehlung: **bei Migration prüfen**, ob das Modell ohne den Katalog-
Block noch zuverlässig delegiert. Wenn ja: ganz raus. Wenn nein: in
einen dynamischen Block.

## 10. Bonus-Befund: Eddie-Persona-Größe

`composePersonaBlock` + `composeFactsBlock` können bei Lang-User-
Eddies (mehrere Monate Lernhistorie) auf 1.000–3.000 Tokens wachsen.
Auch wenn sie korrekt hinter den Cache-Marker wandern, sind sie pro
Turn neu zu rechnen.

**Spätere Optimierung (nicht Teil dieses Audits):**
- Facts-Block periodisch komprimieren (Reactive Compaction für
  Memory).
- Persona/Facts-Embedding statt Volltext (wenn RAG vorhanden).

## 11. Referenz

- Spec: `/path/to/workspace/specification/prompt-caching.md` §5
- Plan: `/path/to/workspace/planning/prompt-caching.md`
- ArthurEngine: `/path/to/workspace/vance/vance-brain/src/main/java/de/mhus/vance/brain/arthur/ArthurEngine.java` (Zeile ~897)
- EddieEngine: `/path/to/workspace/vance/vance-brain/src/main/java/de/mhus/vance/brain/eddie/EddieEngine.java` (Zeile ~1228)
- AnthropicRequestMapper: `/path/to/workspace/vance/vance-brain/src/main/java/de/mhus/vance/brain/ai/anthropic/AnthropicRequestMapper.java` (Zeile ~149)
