# Vancetope — Recipe Routing

> Wie ein Spawn-Aufruf zu einem konkreten **Recipe** kommt. Das Standard-Trio **eddie / arthur / ford** trägt den Default-Pfad ohne LLM-Dispatch; alle anderen Engines werden über ihre Recipes nur auf **explizite Anfrage** geladen. Ohne explizites `recipe=` entscheidet der `RecipeSelectorService`: ein **kuratierter Trigger-Keyword-Treffer** routet deterministisch (kein LLM), sonst ein **semantischer LLM-Call über das volle Inventar**. Einen blinden Recipe-**Namen**-Match auf freien Goal-Text gibt es bewusst **nicht** (er kann Absicht nicht von Inhalt trennen — „eine Mindmap *über* Python" ist keine Python-Aufgabe).
>
> Siehe auch: [recipes](recipes.md) | [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [eddie-engine](eddie-engine.md) | [process-delegate](process-delegate.md)

---

## 1. Motivation

In der ersten Iteration konnte `process_spawn` ohne `recipe` und ohne `engine` aufgerufen werden — der LLM-getriebene `RecipeSelectorService` hat dann ein Recipe geraten, und falls keines passte, hat `SlartibartfastFallback` synchron ein neues Recipe generiert. Das hat zwei Probleme erzeugt:

- **Falsch-Routing**: der Selector hat Spezial-Engines (marvin/vogon) gewählt, wo eddie/arthur/ford richtig gewesen wären — oder umgekehrt nicht gewählt, wo sie gebraucht wurden.
- **Latenz und Kosten**: jeder „leere" Spawn kostete einen LLM-Call (Selector), bei NONE sogar einen kompletten Slart-Lauf (60–180s).

Die neue Regel: **Default ist deterministisch.** Alle nicht-Standard-Engines werden nur dann gewählt, wenn der User (oder ein Skill) sie *explizit anfordert* — über einen Trigger im Text (Engine-/Recipe-Name oder konfigurierte Kategorie-Phrase). Der Selector wird damit zur Eskalations-Schleuse statt zum Default-Dispatcher.

---

## 2. Drei Standard-Recipes — der Default-Pfad

| Recipe | Engine | Rolle |
|---|---|---|
| `eddie` | eddie | User-Frontend (Hub-Project-Chat). Talkt mit Projekt-Arthurs via `DELEGATE_PROJECT` / `STEER_PROJECT` |
| `arthur` | arthur | Projekt-Frontend (Session-Chat im User-Projekt). Orchestriert Worker via `process_spawn` |
| `ford` | ford | Worker. Tool-Loop, Validation, RAG, kein Sub-Spawn |

**Default-Verkehrsfluss (ohne Trigger):**

```
user ─► eddie (Hub-Chat)
          ├─► arthur  (über DELEGATE_PROJECT in ein User-Projekt)
          └─► ford     (direkt-spawned, projekt-übergreifend)

arthur ─► ford       (per process_spawn, Default-Recipe `default` oder `ford`)
```

Andere Engines (marvin, vogon, slartibartfast, hactar, zaphod, jeltz, …) sind **nicht** Teil dieses Default-Pfads. Sie existieren als Recipes und Engines und werden nur über Trigger oder explizite Recipe-Anwahl aktiviert.

---

## 3. Entry-Points und Default-Auflösung

Drei Stellen lösen Recipes auf — alle gehen durch `RecipeResolver.applyDefaulting(...)`:

| Entry-Point | Default-Verhalten |
|---|---|
| `SessionChatBootstrapper` (Session-Chat beim Login) | Hub-Project → Recipe `eddie`; sonst → Recipe `arthur`. Override via Setting `session.defaultChatEngine` möglich (Notausgang, kein Magic-Pfad) |
| `ProcessCreateHandler` (WS-Message `PROCESS_CREATE`) | Wie ProcessCreateTool — explicit recipe / explicit engine / Defaulting auf Recipe `default` |
| `ProcessCreateTool` (LLM-Tool, primärer Spawn-Pfad) | Explicit `recipe=` / explicit `engine=` / selector-routed (siehe §4) |

**`RecipeResolver.applyDefaulting`** (siehe `recipes.md` §9):

```
applyDefaulting(recipeName, engineName, ...) →
  recipeName != null         → apply(recipeName)
  recipeName == null,
  engineName == X            → if recipe X exists → apply(X)
                                else                → empty (engine-direct Fallback)
  beide null                 → apply("default")     // → bundled Recipe `default` → engine ford
```

Der Default-Recipe-Name (`default`) ist bewusst engine-agnostisch — heute zeigt er auf `ford`, kann aber Tenant-seitig überschrieben werden, ohne dass der Code es weiß.

---

## 4. `RecipeSelectorService` — Trigger-Fast-Path + semantisches LLM-Routing

Der Selector wird über die `goal`-Variable in `process_spawn` aufgerufen — und nur dann, wenn weder `recipe=` noch `engine=` gesetzt sind (der explizite Recipe-/`preset`-Pfad umgeht ihn ganz). Zwei Stufen.

### 4.1 Stufe 1 — Trigger-Keyword-Fast-Path (deterministisch, kein LLM)

Recipes deklarieren kuratierte Absichts-Phrasen in ihrem YAML (`triggers.keywords`, §5). Substring-Match, case-insensitive, auf den lowercased `goal`. **Genau ein** Treffer → direkt `MATCH(recipe=<name>)`, kein LLM. Kuratierte Phrasen sind kollisionssicher: `run python` / `python skript` matchen eine echte Python-Ausführung, aber nicht „eine Mindmap über Python".

### 4.2 Stufe 2 — Semantisches LLM-Routing (voller Katalog)

Null oder mehrere Trigger-Treffer → **ein** LightLlm-Call (Recipe `recipe-selector`, `internal: true`) über das **gesamte** routebare Inventar (Namen + Descriptions). Der LLM liest den Goal gegen den ganzen Katalog und antwortet strukturiert mit `MATCH(recipe)` oder `NONE`; der zurückgegebene Name wird gegen die Kandidatenliste gecrosscheckt (Halluzination → NONE).

Der Call ist bewusst in Kauf genommen: er läuft, wann immer weder ein explizites `preset` (upstream in der Engine) noch ein eindeutiger Trigger die Recipe schon aufgelöst hat. Gegenüber dem in frühen Feldtests unzuverlässigen „magischen Routing" (§1) ist er in drei Punkten gehärtet: (a) **strukturierte Ausgabe** (`MATCH`/`NONE` + Name-Crosscheck) statt Freitext-Rateraten, (b) `preset` und der Trigger-Fast-Path fangen die eindeutigen Fälle vor dem Call ab, (c) ein `NONE` löst **keinen** synchronen Slart-Lauf mehr aus, sondern fällt still auf `default` (§4.3). Für eine Kern-Funktion wie Routing ist ein LightLlm-Call der richtige Preis für Korrektheit.

### 4.3 NONE-Fallback

Der `triggerObserved`-Flag im `Result` trennt die beiden NONE-Klassen:

- **kein Trigger gefeuert** → `default`-Recipe (= ford via bundled `default.yaml`) — der reguläre Worker inkl. `doc_write`.
- **Trigger gefeuert, aber LLM NONE** → `routing.fallback.recipe` (Default `slart-and-run`, §6).

### 4.4 Kein blinder Recipe-Namen-Match

Eine frühere Version hatte als erste Stufe einen Word-Boundary-Match jedes Recipe-**Namens** im Goal-Text (längster gewinnt). Der ist **entfernt**: ein String-Matcher kann eine Routing-Absicht („mach Python-Arbeit") nicht vom Inhalt („eine Mindmap *über* Python, Java, Scala") trennen — das Inhaltswort `python` routete auf die `python`-Recipe, deren ford-Worker dann kein `doc_write` hatte und in eine Spawn-Kaskade lief, ohne je das Dokument zu schreiben. Intent-vs-Inhalt ist eine semantische Unterscheidung; sie gehört ans Modell (`preset`), an kuratierte Trigger-Phrasen (§4.1) oder an die semantische LLM-Stufe (§4.2) — nie an einen Namens-Substring.

### 4.5 Wann der Selector überhaupt läuft

Der Selector wird im aktuellen Code-Pfad nur in `ProcessCreateTool` aufgerufen, und auch dort nur, wenn weder `recipe=` noch `engine=` gesetzt sind. **Diese Bedingung bleibt.** D.h. der Selector hängt explizit am „you decide"-Mode des Spawn-Tools — er greift nicht von sich aus in den Chat-Loop von Eddie oder Arthur ein.

Wenn Eddie/Arthur den User-Text routen wollen, geht das über zwei Wege:
- direkter `process_spawn(recipe="...", goal="...")` aus dem Engine-Prompt heraus (vorzuziehen für klare User-Wünsche)
- `process_spawn(goal="...")` ohne Recipe — der Selector läuft dann mit Trigger-Pre-Check

---

## 5. Recipe-Schema: `triggers.keywords`

Recipes können einen optionalen Trigger-Block tragen, der vom Pre-Check des Selectors gelesen wird:

```yaml
description: Deep-thinking task-tree decomposition for ambiguous goals.
engine: marvin
triggers:
  keywords:
    - marvin                    # Engine-Name (redundant, aber explizit OK)
    - "deep think"              # EN-Kategorie
    - "tiefgehend nachdenken"   # DE-Kategorie
    - "ausführliche analyse"
```

**Semantik:**

- `triggers.keywords` ist eine `List<String>`, jeder Eintrag ein Match-Pattern (Substring-Match, case-insensitive — keine Regex in v1).
- Mehrere Recipes können denselben Trigger tragen → Pre-Check liefert mehrere Kandidaten an die LLM-Stufe (§4.1 Schritt 3).
- Engine-Default-Recipes (`marvin.yaml`, `vogon.yaml`, …) tragen ihre Engine-Namen plus 1–2 Kategorie-Phrasen (DE/EN).
- Standard-Recipes `eddie`, `arthur`, `ford`, `default` haben **keine** `triggers`-Liste — sie werden strukturell aufgerufen, nicht über User-Text.
- Tenant-/Project-Recipes können eigene Triggers tragen, um eigene Kategorien einzuführen.

**Validation beim Recipe-Load:**
- Leere Liste ist erlaubt (effektiv kein Trigger).
- Whitespace-only-Einträge werden still gefiltert.
- Duplikate werden de-duped (case-insensitive).

---

## 6. Fallback-Recipe — konfigurierbar via Setting

`SlartibartfastFallback` als hartcodierte Klasse entfällt. An seine Stelle tritt ein **Setting-driven Fallback-Recipe**:

| Setting | Default | Bedeutung |
|---|---|---|
| `routing.fallback.recipe` | `slart-and-run` | Recipe-Name, der gespawnt wird, wenn der Selector einen Trigger erkannt hat aber kein konkretes Recipe matchen konnte. Leerer Wert = kein Fallback |

**Wann der Fallback feuert:** ausschließlich, wenn der Pre-Check einen Trigger erkannt hat (§4.1 Schritt 3) und die LLM-Stufe (§4.1 Schritt 4) `NONE` zurückgegeben hat. Im triggerlosen Default-Pfad feuert er nie — dort gilt `default` → ford.

**Warum `slart-and-run` als Default:** Das Recipe bündelt Slart (SCRIPT_JS-Authoring mit Evidence-Binding + Audit-Chain) und Hactar (sandboxed Executor) in einem Spawn — Slart schreibt ein JavaScript zur Erledigung der Aufgabe, Hactar führt es aus. Das ist generischer als jede Standard-Engine und deckt arbiträre User-Goals ab. Slart-only ist über `routing.fallback.recipe = slartibartfast` weiterhin nutzbar; Hactar-only (für bestehende Scripts) über `hactar-run`. Siehe `planning/archive/script-architect-executor-split.md` §6.4.

**Cascade:** Tenant-Override schlägt Bundled-Default (`vance-shared`/`SettingService` wie üblich). Per-Project-Override theoretisch möglich, aber in v1 nicht vorgesehen — der Fallback ist eine Tenant-Policy.

**Empty-String-Semantik:** `routing.fallback.recipe = ""` deaktiviert den Fallback nur für den trigger-observed-Pfad. `ProcessCreateTool` gibt dann bei Trigger-NONE ein bare `NONE` an den Caller zurück. Der no-trigger-Pfad ist davon unberührt — der landet immer im Recipe `default`.

**Beide NONE-Pfade nebeneinander:**

| Fall | Bedingung | Verhalten |
|---|---|---|
| Default-Pfad | kein Trigger im Goal | spawnt Recipe `default` (= ford via bundled `default.yaml`) |
| Setting-Fallback | Trigger erkannt, LLM gibt NONE | spawnt `routing.fallback.recipe` (default `slart-and-run`) |
| Setting-Fallback aus | Trigger erkannt, LLM gibt NONE, Setting = `""` | bare NONE an Caller; kein Spawn |
| `fallbackOnNone=false` | Tool-Param überschreibt beide | bare NONE; kein Spawn, egal ob Trigger oder nicht |

**Konfigurations-Slot für die Zukunft:** Sobald ein flexibleres Authoring-Recipe als `slart-and-run` verfügbar ist (z.B. eine spätere `deep-think`-Variante), wechselt der Setting-Wert. Kein Code-Change nötig.

---

## 7. Aktualisierte `ProcessCreateTool`-Mode-Matrix

| Aufruf | Routing |
|---|---|
| `process_spawn(recipe="X", goal="…")` | RecipeResolver → apply X |
| `process_spawn(engine="ford", goal="…")` | RecipeResolver → engine-direct (mit Recipe `ford` falls vorhanden) |
| `process_spawn(goal="schreib mir was Schönes")` | Selector → kein Trigger → semantische LLM-Stufe über volles Inventar → `MATCH` oder `NONE(triggerObserved=false)` → Tool spawnt Recipe `default` → ford |
| `process_spawn(goal="nutze Marvin um …")` | Selector → kein Trigger-Fast-Path → semantische LLM-Stufe (sieht marvins Description) → i.d.R. `MATCH marvin`. Ein bloßes Inhaltswort „marvin" routet **nicht** mehr blind |
| `process_spawn(goal="mach eine Mindmap über Python, Java, Scala")` | kein Trigger (`python` ist Inhalt, keine Ausführungs-Phrase) → semantische LLM-Stufe → Authoring-Recipe/`NONE`→`default`; **nie** `python` |
| `process_spawn(goal="ich brauche tiefgehende Analyse")` | Selector → Trigger-Keyword `tiefgehend nachdenken`: genau 1 Treffer → deterministisch `MATCH`; mehrere → semantische LLM-Stufe → `MATCH` (oder NONE-after-trigger → Setting-Fallback) |
| `process_spawn(goal="…")`, Selector liefert NONE NACH Trigger-Match | Tool konsultiert `routing.fallback.recipe` (Default `slart-and-run`); bei leerem Setting → NONE zurück an Caller |
| `process_spawn(recipe="X", engine="Y", …)` | Konflikt → `recipe` gewinnt, `engine` wird mit Warning geloggt |

`fallbackOnNone` (Tool-Param) ist der harte Notausgang: bei `false` unterdrückt er **beide** Fallback-Pfade (Default-Recipe wie Setting-Fallback) — der Caller sieht nur das bare NONE-Result und entscheidet selbst. Default `true`. Der frühere `asyncFallback`-Param ist entfallen, weil der Setting-Fallback synchron und schnell ist (keine Slart-Generation mehr).

---

## 8. Was sich am bestehenden Code ändert

| Komponente | Änderung |
|---|---|
| `recipes.md`, Recipe-Schema | `triggers.keywords` als optionales Top-Level-Feld dokumentiert |
| `vance-api` Recipe-DTO + `vance-brain` `RecipeLoader`/`ResolvedRecipe` | Trigger-Feld aufnehmen (List<String>, case-insensitive de-duped) |
| `RecipeSelectorService.select(...)` | Pre-Check vor dem LLM-Call; Cap-Logik wie heute, aber nur über gematchte Kandidaten |
| `SlartibartfastFallback.java` | gelöscht. Ersetzt durch eine generische Methode in `ProcessCreateTool` / einen `RecipeFallbackInvoker`, der das Setting liest und das konfigurierte Recipe spawnt |
| `SettingsRegistry` / `application.yaml` | Neuer Key `routing.fallback.recipe` mit Default `slart-and-run` registriert |
| `vance-defaults/recipes/marvin.yaml`, `vogon.yaml`, `hactar.yaml`, `slartibartfast.yaml`, `zaphod.yaml` | jeweils `triggers.keywords: […]` mit Engine-Name + 1–2 Kategorie-Phrasen (DE/EN) |
| `vance-defaults/recipes/arthur.yaml`, `eddie.yaml`, `ford.yaml`, `default.yaml` | unverändert (keine Triggers — strukturell aufgerufen) |
| `ProcessCreateTool` Schema-Doku (`description`/`paramsSchema`) | Klartext zum neuen Routing: Trigger-basiert, kein Magic-Fallback ohne Trigger |
| Kits `vance-author`, `school-essay` | Recipes durchsehen, ob Trigger-Keywords ergänzt werden müssen (Use-Case-spezifisch) |
| `qa/kits/school-essay-script-kit`, `school-essay-script-loop-kit`, `qa/essay`, `qa/essay-slart`, `qa/school-essay-slart` | Fixtures auf neue Trigger-Mechanik anpassen, falls sie auf Slart-Fallback bauen |
| `qa/ai-test`-Klassen, die `SlartibartfastFallback` direkt benutzen | Migrieren auf expliziten Recipe-Spawn oder auf das `routing.fallback.recipe`-Pfad |

---

## 9. Migration: was bricht, was nicht

**Bestehende Tests / QA-Fixtures, die auf den Selector + Slart-Fallback gebaut haben:**

- Ein `process_spawn(goal="…")` ohne Trigger landete früher im LLM-Selector und (bei NONE) bei Slart. Mit der neuen Logik landet derselbe Aufruf direkt im `default`-Recipe (= ford). Tests, die einen Slart-Spawn erwarten, müssen entweder einen Trigger setzen oder explizit `recipe="slartibartfast"` schicken.
- Tests, die explizit gegen `SlartibartfastFallback` mocken, müssen auf den neuen Setting-driven Fallback umgestellt werden.
- `essay-slart`, `school-essay-slart` QA-Fixtures: explizit auf `recipe="slartibartfast"` umstellen (Slart-spezifisches Verhalten gezielt testen), nicht über Fallback.

**Was nicht bricht:**

- `process_spawn(recipe="X", …)` und `process_spawn(engine="X", …)` — beide Pfade sind unverändert.
- `SessionChatBootstrapper` — Verhalten ist unverändert (Hub→eddie / sonst→arthur).
- `RecipeResolver`, `RecipeLoader`, `AppliedRecipe`, `applyDefaulting` — Schnittstellen bleiben gleich.

---

## 10. Offene Punkte

- **Trigger-Sprachen-Cascade**: aktuell sind DE/EN Default-Phrasen in den Bundled-Recipes. Wenn weitere Sprachen kommen, ist ein eigener Trigger-Catalog (analog zu `engines.yaml`) sinnvoller als pro-Recipe-Duplikation. V1: Phrasen direkt im Recipe-YAML.
- **Trigger auf Tool-Result / Sibling-Event**: heute scannt nur der Selector den `goal`-String aus dem `process_spawn`-Call. Kein Scan auf Tool-Results oder Sibling-Events. Engine-zu-Engine-Routing bleibt explizit (`process_spawn(recipe=…)`).
- **Skill-Schicht über Triggern**: Skills (siehe `skills.md`) können später als Convenience-Layer eigene Trigger-Phrasen registrieren — der Mechanismus dafür ist nicht v1, weil der Trigger-Pre-Check des Selectors heute schon dasselbe leistet.
- **Recipe-Sichtbarkeit für Selector vs. Trigger**: Recipes mit Tag `engine-default` werden heute aus der Selector-Inventar-Liste gefiltert (siehe `RecipeSelectorService.INTERNAL_TAG`). Bei der neuen Trigger-Logik müssen diese Recipes weiter über Trigger anwählbar sein — ihre eigenen `triggers.keywords` werden dabei berücksichtigt, der Filter wirkt nur auf die LLM-Inventar-Liste.
