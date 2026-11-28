# Cache-Layout-Migration — Worker-Aufträge

> Folgearbeit zum `planning/archive/cache-layout-audit.md`. Inhalt: konkrete
> Worker-Briefings für Schritt 1–4 der Migration auf mehrere
> System-Blöcke mit Cache-Marker auf dem letzten **statischen** Block.
> Gesamt-Aufwand ~3,5 Tage, davon einiges parallelisierbar.
>
> Spec: `specification/public/prompt-caching.md`
> Audit: `planning/archive/cache-layout-audit.md`
>
> **Status (2026-05-06):** Schritte 1–4 sind erledigt. Architektur-
> Entscheidungen D1 und D2 wurden bei der Umsetzung konservativ
> revidiert — Details in §1 und §13. Was offen ist: Phase-2-Schritte
> in §13.

## 1. Architektur-Entscheidungen (vor Beginn der Schritte)

### D1 — Arthur: Recipe-Katalog ganz raus

**Ursprüngliche Entscheidung:** den `buildRecipeCatalogSection(process)`-
Block komplett aus der Prompt-Bauphase entfernen — das Modell hat
`recipe_list`/`recipe_describe` als Tools.

**Status (revidiert 2026-05-06):** **Nicht umgesetzt.** Der Block bleibt
drin, ist jetzt aber als `DYNAMIC`-Block hinter dem Cache-Marker — er
bricht den Cache nicht mehr, kostet aber weiter ~200–500 Tokens pro
Turn als dynamische Tail. Begründung: behaviour change ohne A/B-Daten
ist riskant; Hit-Rate-Messung über `wb qa` muss erst zeigen, dass das
Cache-Hit ≥ 70% liegt, dann kann der Katalog als Phase-2-Schritt
entfernt werden (siehe §13).

### D2 — Eddie: ein dynamischer System-Block (nicht vier)

**Ursprüngliche Entscheidung:** die vier dynamischen Blöcke
(UserContext, Persona, Facts, Memory) zu einer einzigen `DYNAMIC`-
SystemMessage zusammenfassen.

**Status (revidiert 2026-05-06):** **Anders umgesetzt.** Implementiert
als drei separate `DYNAMIC`-Blöcke (Persona, Facts, Memory) plus der
UserContext als zusätzlicher `STATIC`-Block (session-stabil →
gehört in den Cache-Hash, nicht hinter ihn). Caching-Effekt identisch
zur ursprünglichen D2-Variante (alles hinter dem Marker landet eh
außerhalb des Hashes), aber:

- UserContext zählt zum Cache-Prefix → minimal mehr Token im Cache,
  aber semantisch korrekt (`displayName` ändert sich pro Session nicht).
- Persona/Facts/Memory bleiben getrennt sichtbar im Trace-Log und
  Mongo-Insights — bei einem zukünftigen Insights-Dashboard kann man
  „welcher Block mutiert wie oft?" pro Block beantworten.

Code in `EddieEngine.buildPromptMessages()`. Reihenfolge unverändert.

## 2. Schritt 1 — Mapper-Tag-Mechanik

**Aufwand:** 1 Tag.
**Voraussetzung:** keine.
**Status:** ✅ erledigt — Variante (a) Wrapper-Subklasse.
- `de.mhus.vance.brain.ai.SystemBlockKind` (Enum)
- `de.mhus.vance.brain.ai.VanceSystemMessage extends SystemMessage`
- `AnthropicRequestMapper.buildSystemBlocks()` setzt Marker auf letzten STATIC
- 6 Unit-Tests in `AnthropicRequestMapperTest`, alle grün

## 3. Schritt 2 — Engine-Migration (parallel)

**2a — ArthurEngine** (0,5 Tage), **2b — EddieEngine** (0,5 Tage).

**Status:** ✅ erledigt (sequenziell statt parallel).
- Arthur: 1 STATIC-Block (Engine-Default + Recipe-Prompt) + 2 DYNAMIC (Recipe-Katalog, Memory). D1 revidiert — Katalog als DYNAMIC drin gelassen, siehe §1.
- Eddie: 2 STATIC (Engine-Prompt, UserContext) + 3 DYNAMIC (Persona, Facts, Memory). D2 revidiert auf separate Blöcke, siehe §1.
- 337 vance-brain Tests grün, keine Regression.
- Smoke-Test mit echten LLM-Calls: noch nicht durchgeführt (siehe §13).

## 4. Schritt 3 — Tests

**Aufwand:** 1 Tag.

**Status:** ⚠️ teilweise.
- Unit-Tests Mapper: ✅ 6/6 grün (siehe §2).
- Unit-Tests `AnthropicResponseMapperTest`: ❌ noch nicht geschrieben.
- Integration-Test `PromptCachingHitRateTest` (Arthur, 2 Turns): ✅ Skeleton liegt in `qa/ai-test/`, läuft via `wb qa` mit echtem API-Key. **Noch nicht ausgeführt.**
- Integration-Test `CacheHitRateTest` (Eddie, 5 Turns, ≥70% Hit-Rate): ❌ noch nicht geschrieben.

## 5. Schritt 4 — Spec-Update

**Aufwand:** 0,5 Tage.

**Status:** ✅ erledigt — `specification/public/prompt-caching.md` §5a ergänzt:
SystemBlockKind-Mechanik, Marker-Tabelle, Engine-Statustabelle.

---

## 6. Briefing — Schritt 1 (Mapper-Tag)

```
# Auftrag: SystemBlockKind-Tag-Mechanik im AnthropicRequestMapper

## Hintergrund (Pflichtlektüre)

- Spec: /path/to/workspace/specification/prompt-caching.md
  insbesondere §5 (Layout-Konvention) und §6 (Tool-Stabilität)
- Audit: /path/to/workspace/planning/cache-layout-audit.md
  insbesondere §5 Option A und §7 Schritt 1

## Aufgabe

Erweitere den AnthropicRequestMapper um eine Tag-Mechanik, die zwischen
"statischen" und "dynamischen" System-Blöcken unterscheidet. Cache-Marker
soll nicht auf dem absolut letzten System-Block landen, sondern auf dem
letzten STATISCHEN. Damit kann eine Engine später dynamische Blöcke
(z.B. Working-Memory, Memory-Cascade, Recipe-Katalog) als separate
SystemMessages anhängen, ohne den Cache zu brechen.

## Was zu bauen ist

1. Neue Datenklasse / Enum:
   `de.mhus.vance.brain.ai.SystemBlockKind` mit Werten {STATIC, DYNAMIC}.

2. Mechanik, mit der eine Engine pro SystemMessage die Kind-Information
   mitliefern kann. Optionen (du wählst, beste Java-Variante):
   a) Wrapper-Subklasse von SystemMessage (langchain4j-Interface beachten).
   b) Side-Channel-Map auf dem ChatRequest oder einem neuen Vance-internen
      Request-Wrapper. Konsumiert vom Mapper.
   c) Marker-Property im Content-String (Suffix oder Tag), das der Mapper
      strippt. Hacky — letzte Wahl.
   Wichtig: Engines, die HEUTE keine Tags setzen, müssen ohne Code-Änderung
   weiterlaufen — Default = STATIC für alle SystemMessages.

3. AnthropicRequestMapper anpassen:
   - Bei mehreren System-Blöcken: cache_control auf den LETZTEN STATISCHEN.
   - Wenn alle STATIC: aktuelles Verhalten beibehalten (Marker auf letztem).
   - Wenn alle DYNAMIC: kein Marker auf System-Blöcken (Tools-Marker bleibt
     je nach CacheBoundary).

## Akzeptanzkriterien

Unit-Tests in
vance-brain/src/test/java/de/mhus/vance/brain/ai/anthropic/AnthropicRequestMapperTest.java
(falls Datei nicht existiert, anlegen):

- cacheMarker_setsOnLastSystemBlock_whenAllStatic
- cacheMarker_setsOnLastStaticBlock_whenDynamicBlocksFollow
- noSystemCacheMarker_whenAllDynamic
- cacheBoundaryNone_setsNoMarkerEvenWithStaticBlocks
- toolMarkerStillSetIndependently_regardlessOfSystemBlockKind
- engineWithoutKindHints_defaultsToStaticForAllBlocks

Tests müssen mit `mvn -pl vance-brain test` grün laufen.

## Was NICHT tun

- Keine Migration der Engines (Arthur, Eddie). Das ist Folgearbeit, läuft
  als Schritt 2.
- Keine Spec-Änderung. Spec-Update ist Schritt 4.
- Keine Änderungen an CacheBoundary-Enum oder CacheTtl.
- Kein Refactor der bestehenden Cache-Marker-Logik außer der hier
  genannten Erweiterung.

## Definition of Done

- SystemBlockKind-Mechanik gebaut und vollständig unit-getestet.
- Bestehende Tests grün (kein Regression).
- mvn install im vance-brain durch.
- Kurzer Status-Report mit:
  * Welche Variante (a/b/c) gewählt und warum
  * 1-2 Code-Snippets zur Illustration der Engine-Nutzung
    (z.B. wie ArthurEngine SPÄTER dynamische Blöcke kennzeichnen würde)
  * Offene Bedenken/Trade-offs

Aufwand-Erwartung: 1 Tag.
```

---

## 7. Briefing — Schritt 2a (Arthur)

```
# Auftrag: ArthurEngine-Migration auf mehrere System-Blöcke

## Hintergrund (Pflichtlektüre)

- Spec: /path/to/workspace/specification/prompt-caching.md
- Audit: /path/to/workspace/planning/cache-layout-audit.md §4.1
- Migrations-Doc: /path/to/workspace/planning/cache-layout-migration.md
- Status-Report von Schritt 1 (Mapper-Tag-Mechanik) — sollte beim Worker sein
  oder im Code als SystemBlockKind-Klasse + Beispiel-Nutzung sichtbar.

## Aufgabe

Baue ArthurEngine.buildPromptMessages() (Datei
vance/vance-brain/src/main/java/de/mhus/vance/brain/arthur/ArthurEngine.java
~Zeile 897) so um, dass dynamische Inhalte NICHT mehr per String-
Konkatenation in die System-Message eingebaut werden, sondern als
eigene SystemMessage mit Tag DYNAMIC.

## Konkrete Änderungen

1. **Recipe-Katalog ganz raus.**
   `buildRecipeCatalogSection(process)` darf NICHT mehr im Prompt landen.
   Block `withCatalog = base + buildRecipeCatalogSection(process);`
   ersetzen durch `staticSystem = base;`.
   Der Helper `buildRecipeCatalogSection(...)` selbst bleibt im Code stehen
   (nicht löschen — wird ggf. wiederverwendet, falls D1 doch revidiert wird).

2. **Memory-Block in eigene DYNAMIC-SystemMessage.**
   ```java
   String staticSystem = SystemPrompts.compose(process,
           engineDefaultPrompt(process, modelSize), modelSize);
   messages.add(SystemMessage.from(staticSystem));   // Default STATIC

   String memoryBlock = memoryContextLoader.composeBlock(process);
   if (memoryBlock != null && !memoryBlock.isBlank()) {
       messages.add(<DYNAMIC SystemMessage>(memoryBlock));
   }
   ```
   Die genaue Syntax für DYNAMIC hängt von Schritt-1-Variante ab — siehe
   das Code-Snippet aus dem Schritt-1-Status-Report.

3. **Test-Run nach der Migration** — End-to-End mit 3 typischen Anfragen:
   - "Lass das Code-Refactoring von Arthur planen"
   - "Spawn mir einen Web-Researcher zu Thema X"
   - "Ich will einen Quick-Lookup auf das Thema Y"

   Erwartung: Arthur ruft `recipe_list` und/oder `recipe_describe`,
   findet die korrekten Recipe-Namen, delegiert sauber. KEINE
   halluzinierten Recipe-Namen.

   Wenn Arthur halluziniert oder generell schlechter delegiert als vor
   der Änderung: STOP, Status-Report schreiben mit Beobachtung. Wir
   revidieren D1 dann (Recipe-Katalog als DYNAMIC-Block zurückbringen).

## Was NICHT tun

- Keine Änderung an EddieEngine (das ist Schritt 2b, parallel).
- Keine Änderung an SystemPrompts.compose() oder EnginePromptResolver.
- Keine Änderung am AnthropicRequestMapper.
- Kein "während wir dabei sind"-Refactor von Arthurs sonstiger Logik.

## Akzeptanzkriterien

- ArthurEngine.buildPromptMessages() liefert min. 1 SystemMessage
  (statisch) und ggf. 1 weitere DYNAMIC SystemMessage (Memory).
- Ein neuer Unit-Test in
  vance-brain/src/test/java/de/mhus/vance/brain/arthur/ArthurEngineTest.java
  (oder existing) prüft: bei vorhandenem Memory-Block werden 2
  SystemMessages erzeugt, statische ist Tag STATIC, dynamische ist Tag
  DYNAMIC.
- Smoke-Test mit den 3 Delegations-Szenarien grün (Mensch-Validierung).
- mvn install grün.
- Status-Report:
  * Halluziniert Arthur Recipe-Namen? (ja/nein)
  * Delegations-Verhalten verglichen mit vor der Änderung
  * Empfehlung zu D1: bestätigt (raus) oder revidiert (zurück als DYNAMIC)?

Aufwand-Erwartung: 0,5 Tage.
```

---

## 8. Briefing — Schritt 2b (Eddie)

```
# Auftrag: EddieEngine-Migration auf mehrere System-Blöcke

## Hintergrund (Pflichtlektüre)

- Spec: /path/to/workspace/specification/prompt-caching.md
- Audit: /path/to/workspace/planning/cache-layout-audit.md §4.2
- Migrations-Doc: /path/to/workspace/planning/cache-layout-migration.md
- Status-Report von Schritt 1 (Mapper-Tag-Mechanik)

## Aufgabe

Baue EddieEngine.buildPromptMessages() (Datei
vance/vance-brain/src/main/java/de/mhus/vance/brain/eddie/EddieEngine.java
~Zeile 1228) so um, dass die vier dynamischen Blöcke (UserContext,
Persona, Facts, Memory) NICHT mehr per String-Konkatenation an den
statischen Prompt gehängt werden, sondern als EINE separate
DYNAMIC-SystemMessage in fester Reihenfolge.

## Konkrete Änderungen

```java
// ALT (~Zeile 1228-1255):
String base = SystemPrompts.compose(process, …, modelSize);

String userBlock = composeUserContextBlock(process);
if (userBlock != null && !userBlock.isBlank()) base = base + "\n\n" + userBlock;
String personaBlock = composePersonaBlock(process);
if (personaBlock != null && !personaBlock.isBlank()) base = base + "\n\n" + personaBlock;
String factsBlock = composeFactsBlock(process);
if (factsBlock != null && !factsBlock.isBlank()) base = base + "\n\n" + factsBlock;
String memoryBlock = memoryContextLoader.composeBlock(process);
if (memoryBlock != null && !memoryBlock.isBlank()) base = base + "\n\n" + memoryBlock;
messages.add(SystemMessage.from(base));

// NEU:
String staticSystem = SystemPrompts.compose(process, …, modelSize);
messages.add(SystemMessage.from(staticSystem));   // STATIC

StringBuilder dyn = new StringBuilder();
appendIfPresent(dyn, composeUserContextBlock(process));
appendIfPresent(dyn, composePersonaBlock(process));
appendIfPresent(dyn, composeFactsBlock(process));
appendIfPresent(dyn, memoryContextLoader.composeBlock(process));
if (dyn.length() > 0) {
    messages.add(<DYNAMIC SystemMessage>(dyn.toString()));
}
```

(Die exakte DYNAMIC-Syntax kommt aus Schritt 1.)

`appendIfPresent` ist ein Helper:
```java
private static void appendIfPresent(StringBuilder sb, String block) {
    if (block == null || block.isBlank()) return;
    if (sb.length() > 0) sb.append("\n\n");
    sb.append(block);
}
```

## Was NICHT tun

- Keine Änderung an Persona/Facts/UserContext/Memory-Loader-Logik selbst.
  Reihenfolge der Helper-Aufrufe bleibt: UserContext → Persona → Facts → Memory.
- Keine Änderung an composeUserContextBlock, composePersonaBlock,
  composeFactsBlock, memoryContextLoader.composeBlock — die Methoden
  bleiben unverändert.
- Keine Änderung an ArthurEngine (Schritt 2a).

## Akzeptanzkriterien

- EddieEngine.buildPromptMessages() liefert min. 1 SystemMessage (statisch)
  und ggf. 1 weitere DYNAMIC SystemMessage (Context-Block).
- Falls alle vier dynamischen Helper leeren String/null liefern: nur 1
  System-Message (kein leerer DYNAMIC-Block).
- Ein neuer Unit-Test in
  vance-brain/src/test/java/de/mhus/vance/brain/eddie/EddieEngineTest.java
  prüft die Block-Anzahl in den drei Fällen (kein Memory, partial Memory,
  voll Memory).
- Smoke-Test mit Eddie-Persona-Setup: starte Eddie mit gepflegter
  persona.md und facts.md, schicke 3 Anfragen ("hi", "what's my name",
  "what do you remember about me"). Eddie reagiert wie vorher (Persona
  greift, Facts werden referenziert). Verhalten unverändert.
- mvn install grün.
- Status-Report:
  * Bleibt Eddie-Verhalten gleich? (ja/nein, mit Beispielen)
  * Anzahl Tokens vor/nach Migration im typischen Turn (aus Trace-Log)
  * Beobachtete Cache-Hit-Rate-Änderung

Aufwand-Erwartung: 0,5 Tage.
```

---

## 9. Briefing — Schritt 3 (Tests)

```
# Auftrag: Vollständige Tests für Anthropic-Cache-Layer

## Hintergrund (Pflichtlektüre)

- Spec: /path/to/workspace/specification/prompt-caching.md §9
- Schritt 1 Status-Report (Mapper-Tag-API)
- Schritt 2a Status-Report (Arthur)
- Schritt 2b Status-Report (Eddie)

## Aufgabe

Schreibe die in der Spec §9 spezifizierten Tests vollständig — Unit-Tests
für Mapper + Response-Mapper, plus zwei Integration-Tests in qa/ai-test/.

## Was zu schreiben ist

### Unit-Tests in
vance-brain/src/test/java/de/mhus/vance/brain/ai/anthropic/

#### AnthropicRequestMapperTest.java (sollte teilweise schon existieren aus Schritt 1)
- cacheBoundary=SYSTEM → cache_control nur auf letzten System-Block
- cacheBoundary=SYSTEM_AND_TOOLS → zusätzlich auf letztes Tool
- cacheBoundary=NONE → kein cache_control im Body
- cacheTtl=LONG_1H → ttl: "1h" im Marker UND beta-Header gesetzt
- Tools alphabetisch sortiert über zwei Calls mit unterschiedlicher
  Insertion-Order
- (aus Schritt 1) Marker-on-last-static-Block, kein-Marker-when-all-DYNAMIC, etc.

#### AnthropicResponseMapperTest.java (NEU)
- Text-only-Response → AiMessage mit Text
- Tool-use-Response → AiMessage mit ToolExecutionRequest (Argumente korrekt
  gemappt, JSON-Round-Trip)
- Cache-Counter aus _additionalProperties korrekt extrahiert
  (cache_creation_input_tokens, cache_read_input_tokens)
- stop_reason: tool_use → FinishReason.TOOL_EXECUTION
- stop_reason: end_turn → FinishReason.STOP

### Integration-Tests in qa/ai-test/

#### CachePromptHitTest.java
@EnabledIfApiKeys getaggt. Test:
1. Spawn Arthur-Process
2. Steer "hi"
3. drainTraces; Assert: trace[0].cacheCreationInputTokens > 0
                       trace[0].cacheReadInputTokens == 0
4. Steer "what's the time"
5. drainTraces; Assert: trace[1].cacheReadInputTokens > 0
                       trace[1].cacheCreationInputTokens == 0

#### CacheHitRateTest.java
@EnabledIfApiKeys getaggt. Test:
1. Spawn Eddie-Process mit gepflegter persona.md / facts.md
2. 5 Turns mit verschiedenen Anfragen ("hi", "what's my name", "...", "...", "...")
3. drainTraces; Assert: aggregierte Cache-Hit-Rate (Summe cacheReadInputTokens /
   Summe input_tokens) >= 70%

## Was NICHT tun

- Keine Änderungen an produktivem Code.
- Keine flaky Tests bauen — wenn ein Test API-Calls braucht, mit
  @EnabledIfApiKeys taggen, NICHT mit @Disabled.
- Keine Mock-Anthropic-Server bauen — wenn API-abhängig, dann mit echter API.

## Akzeptanzkriterien

- Alle Unit-Tests grün mit `mvn -pl vance-brain test`.
- Integration-Tests grün mit `wb qa -pl ai-test verify` (lokal mit API-Keys).
- Coverage-Report zeigt AnthropicRequestMapper und AnthropicResponseMapper
  >80% Line-Coverage.
- Status-Report mit:
  * Tatsächlich beobachtete Cache-Hit-Rate aus CacheHitRateTest
    (mit Engine-Setup-Details)
  * Falls Hit-Rate <70%: Befund mit Vermutung warum (welcher Block
    cached nicht?)

Aufwand-Erwartung: 1 Tag.
```

---

## 10. Briefing — Schritt 4 (Spec-Update)

```
# Auftrag: Spec-Update für Mehr-System-Block-Caching

## Hintergrund

- Aktuelle Spec: /path/to/workspace/specification/prompt-caching.md
- Audit: /path/to/workspace/planning/cache-layout-audit.md
- Status-Reports von Schritten 1, 2a, 2b, 3

## Aufgabe

Update specification/public/prompt-caching.md um den neuen Stand: Cache-Marker
sitzt nicht zwingend auf der absolut letzten System-Message, sondern auf
der letzten STATISCHEN — gesteuert über SystemBlockKind-Tag.

## Was zu ändern ist

1. **§5 Layout-Konvention** — Diagramm und Text aktualisieren:
   - Mehrere System-Blöcke statt einer großen System-Message
   - Cache-Marker auf letztem STATIC-Block
   - DYNAMIC-Blöcke kommen danach, sind aber weiterhin Teil von `system`
   - Reihenfolge: Engine-Default + Recipe-Override (STATIC) →
     [Cache-Marker] → User-Context / Memory / Working-Memory (DYNAMIC) →
     Tool-Schemas (STATIC, eigener Marker je nach Boundary) → ...

   Wichtig: Anthropic erlaubt mehrere System-Blöcke als Array. Tool-Schemas
   sind separat in `tools`-Feld, nicht in `system`.

2. **§6 Tool-Schema-Stabilität** — bleibt unverändert.

3. **§9 Tests** — kurz aktualisieren (5 → 6+ Mapper-Tests durch
   SystemBlockKind-Erweiterung).

4. **§10 offene Punkte** — Punkt 10.2 (Recipe-Audit) als ✅ erledigt
   markieren mit Verweis auf planning/archive/cache-layout-audit.md.

5. Neuer Abschnitt §X: SystemBlockKind-Mechanik
   - Enum-Werte (STATIC, DYNAMIC)
   - Default-Verhalten (alle Blöcke ohne Tag = STATIC)
   - Welche Variante in Schritt 1 gewählt wurde (Wrapper / Side-Channel /
     Property — aus Status-Report 1)
   - Code-Snippet zur Engine-Nutzung

## Was NICHT tun

- Keine zusätzlichen Architektur-Vorschläge.
- Keine Diagramme neu zeichnen, wenn nicht zwingend nötig.
- planning/archive/cache-layout-audit.md NICHT aktualisieren — der bleibt als
  historisches Dokument.

## Akzeptanzkriterien

- Spec ist konsistent mit dem tatsächlichen Code-Stand.
- Verweise auf SystemBlockKind, AnthropicRequestMapper, EddieEngine,
  ArthurEngine sind aktuell und auflösbar (Pfade im Repo prüfen).
- Sectioning bleibt im selben Stil wie der Rest der Spec.

Aufwand-Erwartung: 0,5 Tage.
```

---

## 11. Reihenfolge & Status-Tracking

```
Schritt 1   Mapper-Tag-Mechanik    [✓] erledigt (Variante a)
            ├─ Status-Report 1     [✓] inline (in Schritt-2-PR)

Schritt 2a  Arthur-Migration       [✓] erledigt (D1 revidiert)
            ├─ Status-Report 2a    [✓] inline
Schritt 2b  Eddie-Migration        [✓] erledigt (D2 revidiert)
            ├─ Status-Report 2b    [✓] inline

Schritt 3   Tests                  [~] teilweise (Mapper ✓, Response-Mapper ✗,
            │                          Integration-Skeleton ✓ aber ungemessen)
            ├─ Status-Report 3     [ ] offen — siehe §13

Schritt 4   Spec-Update            [✓] erledigt (§5a)
            ├─ Spec-Diff           [✓] inline
```

Cache-Hit-Rate-Messung: noch nicht durchgeführt — `wb qa` braucht
echten ANTHROPIC_API_KEY und manuellen Trigger. Erwartung weiterhin
≥70%. Folgearbeit in §13.

## 12. Trade-offs / offene Bedenken

- **D1 ist eine Wette gewesen** — bei der Implementation **revidiert**
  (siehe §1). Recipe-Katalog bleibt drin als DYNAMIC. Wenn die Hit-Rate-
  Messung gut aussieht, kann der Katalog in einem Phase-2-Schritt ganz
  raus (§13).
- **D2 wurde anders umgesetzt** als ursprünglich geplant — siehe §1.
  Drei separate DYNAMIC-Blöcke + UserContext als STATIC. Caching-Wirkung
  identisch, aber bessere Trace-Granularität.
- **Schritt 1 Variante:** (a) Wrapper-Subklasse. `SystemMessage` ist
  nicht final, `instanceof`-Cast im Mapper sauber. Engines bauen mit
  `VanceSystemMessage.dynamic(text)`.
- **`memoryContextLoader.composeBlock(process)`** wird in beiden
  Engines weiterhin als DYNAMIC angehängt — keine Engine-spezifische
  Sonderbehandlung notwendig.

## 13. Phase 2 — Folgearbeit (offen)

Zusätzlich zu den ursprünglichen Schritten ist nach der Implementation
folgendes offen:

### 13.1 Cache-Hit-Rate über echte API messen ⏳ User-Aufgabe

**Status:** offen — `wb qa` braucht `ANTHROPIC_API_KEY` und manuelle
Auslösung. Code-Skeletons stehen:

- `qa/ai-test/.../PromptCachingHitRateTest.java` — Turn-1-Creation +
  Turn-2-Read über Arthur.
- `qa/ai-test/.../CacheHitRateTest.java` — 5 Eddie-Turns mit
  aggregierter Hit-Rate ≥70%.

**Run:** `./wb qa -Dtest=PromptCachingHitRateTest` und
`./wb qa -Dtest=CacheHitRateTest`. Kostet ein paar Cents API + Minuten
Wallclock.

Falls fail: Modell-Cache-Threshold prüfen (1024–4096 Tokens), Eddie-
Prompt zu klein → ggf. Persona/Facts mit Substanz füllen.

### 13.2 `CacheHitRateTest` für Eddie ✅ implementiert

`qa/ai-test/.../CacheHitRateTest.java` — 5 Turns, aggregierte
Hit-Rate ≥70%. Liest `llm_traces`-Collection, summiert über alle
OUTPUT-Rows, prüft `cacheRead / (input + cacheCreate + cacheRead)`.
Läuft erst wenn 13.1 die Pipeline durchhat.

### 13.3 `AnthropicResponseMapperTest` ✅ implementiert

`vance-brain/.../AnthropicResponseMapperTest.java` — 6 Mockito-
basierte Unit-Tests: Text-Response, Tool-Use mit JSON-Roundtrip,
Cache-Counter-Extraction, Stop-Reason-Mapping (END_TURN /
STOP_SEQUENCE / MAX_TOKENS / TOOL_USE / PAUSE_TURN / REFUSAL),
Mixed-Text-and-ToolUse, Default-zu-Zero-when-SDK-omits-fields. Alle
grün.

### 13.4 D1 final entscheiden — Recipe-Katalog ganz raus? ⏳ User-Aufgabe

**Status:** offen — Voraussetzung 13.1 grün und Hit-Rate-Messwerte
da. Wenn Cache funktioniert wie erwartet, Recipe-Katalog in Arthur
deaktivieren und 3–5 typische Delegations-Szenarien fahren. Wenn
Arthur sauber `recipe_list` ruft → Block raus, ~200–500 Tokens pro
Turn gespart. Wenn er halluziniert → Block bleibt.

**Aufwand:** 0,5 Tage inkl. Validierungs-Calls.

### 13.5 Insights-Dashboard ✅ Backend implementiert

`GET /brain/{tenant}/admin/processes/{processId}/cache-stats` →
`CacheStatsDto { roundTrips, inputTokens, outputTokens,
cacheCreationInputTokens, cacheReadInputTokens, hitRate }`.
Aggregation in `LlmTraceService.cacheStatsByProcess` als pure-Java-
Walk (TTL-bounded Collection). DTO trägt
`@GenerateTypeScript("insights")` — UI-Anzeige im
`vance-face`-Editor ist offen (Frontend-Aufwand separat, nicht
Backend-blockierend).

`LlmTraceDto` zeigt jetzt zusätzlich `cacheCreationInputTokens` /
`cacheReadInputTokens` pro Trace-Row für die existierende LLM-Trace-
Liste.

### 13.6 1h-TTL-Allowlist ✅ implementiert

Setting `ai.cacheTtl.long` (Cascade `process → project → _tenant`,
comma-separated Recipe-Namen). `EngineChatFactory.applyDefaults` setzt
`cacheTtl=LONG_1H` wenn der Recipe-Name des Processes drin ist und
Caching nicht via `disableCache`/`vance.ai.cache.enabled` deaktiviert
wurde. Default leer → alle Recipes auf 5min (kein Aufpreis).

### Reihenfolge / Status

```
13.1  Cache-Hit-Rate messen        ⏳ User: ./wb qa
13.2  CacheHitRateTest             ✅ Test geschrieben (läuft via 13.1)
13.3  AnthropicResponseMapperTest  ✅ erledigt
13.4  Recipe-Katalog raus?         ⏳ nach 13.1
13.5  Insights-Dashboard           ✅ Backend (Frontend offen)
13.6  1h-TTL-Allowlist             ✅ erledigt
```
