# Nutrimat Engine — Loop-Labor mit Naturen

> Status: **DRAFT / Planung** — noch nichts gebaut. Produkt-Wahrheit wird später
> `specification/public/nutrimat-engine.md`; dieses Dokument ist Design-Plan,
> Erkenntnis-Sammlung und Design-Historie (warum, verworfene Wege, Phasen).
>
> Codename nach Repo-Konvention: **Nutrimat** — im H2G2-Universum die
> Nutri-Matic-Getränkesynthesizerin, die auf jede Bestellung „fast, aber nicht
> ganz, überhaupt nicht wie Tee" ausgibt. Passend für eine Engine, die *einen*
> Grundloop in vielen leicht, aber entscheidend unterschiedlichen Varianten
> ausspielt. Die Naturen sind Getränke: **janx** (Janx Spirit, das
> Alien-Getränk vor dem Pan-Galaktischen Donnerfaust), **redbull**, **mate**,
> **salitos**.

---

## 0. Auslöser / Auftrag

- **User-Auftrag (Session 2026-11):** Nutrimat wird eine experimentelle Think
  Engine zum **Erforschen von Loop-Typen**. Wie Trillian bekommt sie über
  „natures" verschiedene Implementierungen. Basis der ersten Nature ist die
  aktuelle Ford-Engine.
- **Kernauftrag — Unabhängigkeit:** Nutrimat wird **bewusst unabhängig von den
  anderen Engines** gebaut. Zwei Gründe, beide verbindlich:
  1. Die Produktiv-Engines (Ford/Arthur/…) und Nutrimat sollen **unabhängig
     voneinander weiterentwickelt** werden können — ein Loop-Experiment darf
     den Produktiv-Strang nie zwingen.
  2. In Nutrimat sollen **verschiedene Loop-Stände konserviert** werden, **auch
     wenn kaputt** — das Labor sammelt Varianten, es ist kein Release-Pfad.
- **Start:** zuerst der Basis-Loop (Nature `janx`).
- **Außen-Schnittstelle:** nach außen hin braucht Nutrimat einen sauberen
  Vertrag, der das liefert, was heute Ford als Worker liefert — damit
  Orchestratoren (Arthur, Marvin, Vogon, Zaphod) eine Nutrimat-Nature als
  Worker spawnen können. Dazu: **`AbstractNutrimat`**, von der **alle**
  Nutrimat-Natures abgeleitet werden *müssen* (Klassenhierarchie als
  Vertragssicherung, kein loses Interface).

---

## 1. Prinzipien (verbindlich)

1. **Labor, keine Produktiv-Engine.** Nutrimat existiert, um Loop-Typen zu
   implementieren, zu testen und nebeneinander zu halten. Kein Feature-Druck
   aus den Produktiv-Engines, keine „bitte schnell stabil"-Anforderung.
2. **Unabhängigkeit statt Code-Teilung auf Engine-Ebene.** *Engine-Code*
   (Ford-Loop, `StructuredActionEngine`, `ActionLoopJudgeService`) wird **nicht
   geteilt**, sondern in Nutrimat nachgebaut/interpretiert. *Infrastruktur*
   (AiChat/AiModelService, LightLlmService, ChatMessageService,
   MemoryCompactionService, ChunkBatcher/ProcessEventEmitter,
   SystemPromptComposer/EnginePromptResolver, ContextToolsApi,
   Guard-Mechanik) wird selbstverständlich **geteilt** — die Unabhängigkeit
   gilt für den Strang, nicht für MongoDB.
   **Bewusster Trade-off:** damit stehen Loop-Logiken (und künftig Judges)
   doppelt im Baum. Das ist gewollt — Drift zwischen Nutrimat und Ford ist
   hier ein *Messergebnis*, kein Defekt. Was sich im Labor bewährt, wandert
   von Hand in den Produktiv-Strang.
3. **Kaputte Stände konservieren.** Eine Nature darf in einem nicht
   fertigen/defekten Zustand bleiben und im Tree stehen. Sie darf aber
   `./wb build` nicht brechen (Tests ggf. `@Disabled` mit Begründung + Hinweis
   in der Nature-Javadoc). Keine toten Stubs: ein konservierter Stand ist
   dokumentierter Zustand, kein `UnsupportedOperationException`.
4. **Saubere Außen-Schnittstelle = Ford-Worker-Vertrag** (§4). Alles, was der
   Loop intern treibt, ändert nichts am Verhalten, das ein Spawner sieht.
5. **`AbstractNutrimat` ist Pflicht-Erbe.** Jede Nature implementiert nur
   Loop-Hooks; Lifecycle, Persistenz, Streaming, Guards, Terminal-Mapping
   liegen einmal in der Basisklasse. Eine Nature, die die Schale umgeht, ist
   ein Vertragsbruch.
6. **Gepinnte Namen pro Nature** (Trillian-Lektion, `trillian-engine.md`):
   jede Nature heißt benannt (`nutrimat-janx`, `nutrimat-redbull`, …). **Kein**
   beweglicher `nutrimat`-Alias, der „die aktuelle" meint — sonst startet ein
   Recipe nach dem nächsten Default-Wechsel still einen anderen Loop.
7. **Kategorie `experimental`.** Alle Nutrimat-Recipes stehen in der
   Recipe-Picker-Gruppe „Experimental" — Sichtbarkeit als Experiment ist Teil
   des Vertrags, keine versteckte Nebenstelle.

---

## 2. Was der Baum schon bietet — Fundstellen und Abgrenzung

Recherchiert vor der Planung (Stand 2026-11). Wichtig, weil mehrere
Loop-Mechanismen schon existieren — Nutrimat baut sie **nach**, aber **nicht
mit ihnen gekoppelt**:

| Vorhanden | Fundstelle | Verhältnis zu Nutrimat |
|---|---|---|
| `ThinkEngine`-Vertrag: Registry (`ThinkEngineService` autowired beans), Lifecycle `start/resume/suspend/steer/stop`, Flags `asyncSteer`, `roles`, `allowedTools`, `planShaped`, `producesUserFacingOutput`, `bundledConfig`, `allowsCrossProjectSpawn` | `vance-brain/.../thinkengine/ThinkEngine.java`, `specification/public/think-engines.md` | **wird implementiert** — das ist die Außen-Schnittstelle |
| **Mechanismus B — Natural-Stop** (Ford): Tool-Loop, erste Assistant-Message ohne Tool-Call ist die Reply, `maxIterations` 100 als Runaway-Netz, Worker→`IDLE` / Primary→`BLOCKED`, Best-Free-Text-Recovery bei LLM-Collapse | `vance-brain/.../ford/Ford.java`, `specification/public/ford-engine.md`, `specification/public/structured-engine-output.md` §3 | **Vorbild für Nature `janx`** — Verhalten wird nachgebaut, Code nicht verlinkt |
| **Mechanismus A — Strukturierte Action** (Arthur/Eddie über `StructuredActionEngine`): pro Iteration genau eine typisierte Action (`ANSWER` = fertig vs. weiterarbeitend), Korrektur-Budget, Wallclock-Netz 30 min, Mid-Loop-ESC | `vance-brain/.../thinkengine/action/StructuredActionEngine.java`, `arthur-engine.md` §3.4 | **Vorbild für Nature `salitos`** (fertig/weiter-Entscheidung) |
| **Action-Loop-Judge** („exhausted + judge"): feuert wenn die Action-Loop ihr `maxIters`-Budget erschöpft; LightLlm-Recipe `action-loop-judge`, Urteile `extend` (ohne Ceiling) / `synthesize`, Fallback synthesize; `lockSampling`-Sub-Caller | `vance-brain/.../thinkengine/action/ActionLoopJudgeService.java`, `recipes.md` §9/`engine-commands.md` §9 | **Vorbild für `mate`** — Mechanik als Blaupause, eigene Implementierung in Nutrimat (Prinzip 2) |
| Trillian-Nature-Muster: `TrillianNature`-SPI + `TrillianNatureBase` + Registry mit ID-Validierung (`[a-z0-9]+`, Boot-Abbruch bei Bindestrich/Reserviertwort), unbekannte ID = WARN + Fallback statt Engine-Tod, Recipes pro Nature, **kein gleitender Alias** | `vance-brain/.../trillian/nature/`, `specification/public/trillian-engine.md` | **Muster-Vorbild**, aber bewusste Abweichung bei der Registrierung (§3.2) |
| Recipe-Vertrag: Pflichtfeld `engine:`, `params` → `engineParams`, `promptPrefix` (Pebble), `allowedToolsAdd/Remove`, `locked`, `category` (Picker-Gruppierung) | `specification/public/recipes.md` | **wird genutzt** — Nutrimat-Natures sind über Recipes spawn- und konfigurierbar |
| Status-/Terminal-Vokabular: `ThinkProcessStatus` (INIT/RUNNING/IDLE/BLOCKED/PAUSED/SUSPENDED/CLOSED), `CloseReason` (DONE/**INCOMPLETE**/STOPPED/STALE/…); INCOMPLETE = „hat aufgegeben", mapped auf FAILED-ProcessEvent | `vance-api`, `specification/public/structured-engine-output.md` §3 | **wird eingehalten** — u.a. Mapping für den `exhausted`-Zustand (§5.2) |
| Engine-Commands, Shooty-Guards (`guard:`-Recipe-Block, `llm-judge.js`-Guard), Tool-Surface-Budget, Engine-Role-Gate | `engine-commands.md`, `shooty.md`, `server-tools.md` §14 | **gilt für jede Nature** (§7) |

**Nicht geteilt (Prinzip 2):** `Ford.java` (1252 Zeilen), `StructuredActionEngine`
inkl. seines Judges, Frankie/Benjy-Loops. Nutrimat zitiert deren *Semantik*, nicht
deren Klassen.

---

## 3. Architektur

### 3.1 Modul-Ablage

**Entscheidung: eigenes Addon-Modul `vance-addon-brain-nutrimat`**
(`repos/vance/server/vance-addon-brain-nutrimat/`, Package
`de.mhus.vance.brain.nutrimat`).

- Addons dürfen von `vance-brain` abhängen (Dependency-Regeln in
  `CLAUDE.md`), die Engine-Registry sammelt `ThinkEngine`-Beans per Autowire —
  eine Engine aus einem Addon ist damit registrierbar, ohne Core-Rühren.
- Genau das unterstützt Prinzip 1/3: der Experimentier-Strang ist
  **wegwerfbar und konservierbar**, ohne den Core-Reactor zu belasten.
- Default-Recipes + Prompts reisen als `vance-defaults/`-Ressourcen mit dem
  Modul (Präzedenz: `vance-addon-brain-finance`).
- Dev-Bundles (`vance-brain-all1/all2`) laden das Modul automatisch mit —
  Nutrimat ist damit in jeder Dev-Session verfügbar.
- **Risiko/Abwägung:** alle existierenden Engines leben heute in
  `vance-brain`. Falls Engine-Infrastruktur (`EnginePromptResolver`,
  `EngineChatFactory`, `SystemPromptComposer`) doch package-privat kopplig
  ist, ist der Rückweg ein Umzug des Packages nach `vance-brain` — teuer, aber
  lokal. Vor M1 ist die Zugänglichkeit der genannten Klassen aus einem Addon
  einmalig zu verifizieren (kleiner Check, keine Annahme).
- **Eine kleine Core-Berührung ist erlaubt:** der Kategorie-Eintrag
  `experimental` in der gebündelten
  `vance-brain/src/main/resources/vance-defaults/_vance/config/recipe_categories.yaml`
  (Sortierhilfe, fail-open). Alternative ohne Core-Touch: Kategorie erscheint
  automatisch alphabetisch ohne lokalisiertes Label — für „Experimental"
  nehmen wir den Eintrag lieber mit Label (en/de).

### 3.2 Klassengerüst: `AbstractNutrimat` + eine Bean pro Nature

```
vance-addon-brain-nutrimat/
  de.mhus.vance.brain.nutrimat/
    AbstractNutrimat.java        // implements ThinkEngine — Turn-Schale + Hooks
    NutrimatState.java           // engineParams.nutrimatState (tolerantes DTO)
    janx/NutrimatJanx.java       // extends AbstractNutrimat — Basis-Loop
    (redbull/, mate/, salitos/ — pro Nature ein Subpackage)
    package-info.java            // @NullMarked
```

- **`AbstractNutrimat implements ThinkEngine`** und ist **abstrakt**: sie
  realisiert den kompletten Außenvertrag (§4) als `final`-Methoden und legt
  Loop-Hooks fest, die jede Nature implementieren muss. Die Erzwingung läuft
  über die Hierarchie — eine Nature *kann* die Schale nicht falsch
  implementieren.
- **Eine `ThinkEngine`-Bean pro Nature** (`nutrimat-janx`, `nutrimat-redbull`,
  …), jede eine Subclass von `AbstractNutrimat`. `name()` = `nutrimat-<nature>`.
  **Abweichung von Trillian** (dort: eine Engine + `params.nature`-Auflösung
  über eine Registry), begründet:
  - Trillians Auflösungsschicht existiert, weil dessen Naturen ein *festes
    Loop-Skelett* teilen und Folge-Recipes (`trillian-worker-<n>`) aus der
    Nature abgeleitet werden. Nutrimat-Natures sind **komplette Loop-Engines**
    (Prinzip 2) — der Natur-Parameter wäre eine reine Umleitungsschicht.
  - Gepinnte Identität pro Nature (Prinzip 6) liegt damit direkt im
    persistierten `ThinkProcessDocument.thinkEngine` — ein kaputter/alter
    Prozess ist immer seinem Loop zugeordnet.
  - Ein Defekt in einer Nature betrifft nur deren Bean; die anderen laufen.
  - Jede Nature trägt ihr eigenes `version()` für Resume-Compat.
- **Nature-ID-Regeln** (Trillian-Geist, eigene Prüfung im Konstruktor):
  lowercase `[a-z0-9]+`, kein Bindestrich innerhalb der Nature (der Name wird
  als `nutrimat-<nature>` einmal zerlegt), reserviert: nichts. Verstoß =
  klarer Fehler beim Boot, keine stillen Reparaturen.
- **Naming-Regel (Java):** Klassen `Nutrimat<Name>`, Subpackage `<name>`.

### 3.3 `AbstractNutrimat` — API-Skizze (Design-Stand, nicht Code)

Die Basisklasse kapselt die **Turn-Schale** (einmal, unverändert für alle
Natures):

```
final steer/resume/start/stop/suspend   → Lane-Disziplin, drainPending(),
                                          Prompt-Compose (SystemPrompts +
                                          Recipe promptPrefix), Streaming
                                          (ChunkBatcher → CHAT_MESSAGE_STREAM_CHUNK),
                                          Chat-Persistenz (nur User-Input +
                                          finale Reply), MemoryCompaction
                                          (compactIfNeeded), Guard-/ESC-Hooks
                                          (Mid-Loop-Interrupt an der Loop-Head),
                                          Terminal-Mapping (§4)

abstract hooks, die die Nature implementiert:
  loopStep(ctx, state)        // ein Loop-Schritt (LLM-Call + Tool-Dispatch)
  shouldStop(state)           // Stop-Kriterium der Nature (natural stop,
                              // exhausted, judge-Entscheidung, …)
  onExhausted(ctx, state)     // Umgang mit der exhausted-Exception (§5.2)
  onTurnEnd(ctx, state)       // Reply-Ermittlung, Status-Mapping
  initialLoopState()          // frischer Loop-Zustand pro Turn
```

- **Loop-Zustand** lebt pro Turn im Turn-Frame (Stack/Heap der Schale) und —
  was den Turn überlebt — in `engineParams.nutrimatState`
  (`NutrimatState`-DTO, serialisiert wie `benjyState`/`wowbaggerState`).
- **Tolerantes Load ist Pflicht** (Zaphod-Lektion, `trillian-engine.md`
  „Jackson-3-Legacy"): fehlende Keys kommen als `null` an — neue
  Primitive-Felder als `Integer`/Wrapper + Normalisierung, sonst Resume-Crash
  via `FAIL_ON_NULL_FOR_PRIMITIVES`.
- Prompt-Basis pro Nature: eigener `_vance/prompts/nutrimat-<nature>-prompt.md`
  (Kopie des Ford-Prompts als Startpunkt, danach eigenständig — Prinzip 2),
  Tiered-SMALL-Variante wie bei Ford über `EnginePromptResolver`.

---

## 4. Außenvertrag (die „Ford-Schnittstelle")

Was ein Spawner (Arthur als Parent, oder der User als Primary) von **jeder**
Nutrimat-Nature sieht — unabhängig vom internen Loop:

| Aspekt | Vertrag |
|---|---|
| `steer(process, ctx, msg)` | Blockiert die Lane bis der Turn fertig ist und gibt die Reply zurück (`asyncSteer = false`, wie Ford) — genau das, was Orchestratoren von einem Worker erwarten. **Ausnahme-Regel für spätere endless-Loops:** eine Nature, die das nicht einhalten kann, muss `asyncSteer()` bewusst auf `true` setzen und ProcessEvents liefern — Default bleibt `false`. |
| Turn-Ende | Die Reply des Turns ist die Assistant-Message; persistiert werden nur User-Input und finale Reply (Ford-Persistenzpolitik). |
| Status nach Turn | **Worker** (Parent vorhanden) → `IDLE`; **Primary** (kein Parent) → `BLOCKED` — aus der Rolle abgeleitet, kein Extra-Signal (Mechanismus-B-Konvention). |
| Runaway / LLM-Collapse | Safety-Netz `maxIterations` (Default 100) + Turn-Wallclock; ein Turn, der daran scheitert, schließt terminal: Worker → `INCOMPLETE` (CloseReason, FAILED-ProcessEvent an den Parent), Best-Free-Text-Recovery wo sinnvoll (Ford-Verhalten). |
| `maxIterations` | Wird als Recipe-`params.maxIterations` gelesen (`recipes.md`); jede Nature respektiert es als Obergrenze ihres Loops oder definiert bewusst eine eigene Budget-Semantik (dann dokumentiert). |
| Mid-Loop-ESC / `/pause` | Wird an der **Loop-Head** jeder Iteration honoriert (Status-Flip + Halt-Flag) — Pflicht in jeder Nature, ohne Ausnahme. |
| Flags | `planShaped() = false`, `producesUserFacingOutput() = true`, `roles() = {}`, `allowedTools() = {}` (Ford-Default: volles Universum, role-gefiltert — `server-tools.md` §7b gilt), `bundledConfig() = empty` (Recipe-getrieben), `allowsCrossProjectSpawn() = false`. |
| SteerMessage-Varianten | Nur `UserChatInput` ist erlaubt; alles andere (ProcessEvent/ToolResult/ExternalCommand) = Warning + Verwerfen (Ford-Regel). |
| Resume/Kompat | `version()` pro Nature; Resume-Compat-Checks laufen wie überall. |

Der Terminal-Vertrag bleibt der bestehende
(`structured-engine-output.md` §3 + `think-engines.md` §5) — Nutrimat erfindet
kein neues Status-Vokabular.

---

## 5. Loop-Taxonomie (die Natures)

**Kein Katalog, sondern ein Offenheits-Beispiel** (Klärung 2026-11): die vier
Natures zeigen, wie offen die Architektur sein soll — Loop-Typen lassen sich
frei ergänzen — und zugleich, wie **geschlossen** sie nach außen sein muss:
jede Nature bedient denselben Außenvertrag (§4) und ist damit von Arthur als
Worker und standalone wie Ford nutzbar. Die Liste ist **nicht** vollständig
gedacht und wird nicht vervollständigt; was hier steht, ist gebaut und
getestet, was fehlt, ist ergänzbar.

| Nature | Loop-Typ | Stand |
|---|---|---|
| `janx` | Basis-Loop = Fords Natural-Stop-Loop | **wird zuerst gebaut** |
| `redbull` | exhausted-Loop **ohne Judge**: Budget-Erschöpfung wirft eine `exhausted`-Exception, der Turn scheitert sichtbar als Fehler | nach `janx` |
| `mate` | exhausted-Loop **mit Judge**: die `exhausted`-Exception wird abgefangen, ein Judge entscheidet „weiter" vs. „fertig" | nach `redbull` |
| `salitos` | Loop mit fertig/weiter-Entscheidung (Arthur-artig) | zuletzt (braucht die meiste Schale) |

### 5.1 `janx` — der Basis-Loop

Fords Loop-Semantik, unabhängig nachgebaut (Mechanismus B,
`structured-engine-output.md` §3):

1. `drainPending()` → User-Message.
2. History aus `context.chat().history()`, System-Prompt aus Recipe +
   Prompt-Basis.
3. LLM-Call mit Tool-Loop: solange das Modell Tool-Calls emittiert →
   dispatchen, iterieren.
4. **Natural Stop:** die erste Assistant-Message ohne Tool-Call **ist** die
   Reply.
5. Best-Free-Text-Recovery bei LLM-Collapse, `maxIterations` als Runaway-Netz.

Zweck: Referenz und Baseline für **alle** Vergleiche. Jede spätere Nature
unterscheidet sich von `janx` in genau einer Loop-Achse.

### 5.2 `exhausted` — Exception statt State (gemeinsamer Mechanismus)

Klärung (Session 2026-11): der „`exhausted`-State" der alten Ford-Implementierung
war eine **Exception**, kein persistierter Zustand — und genau so wird er
reaktiviert:

- Erschöpft ein Loop sein Budget (Iterationen / Wallclock), wirft die
  Loop-Implementierung eine `NutrimatExhaustedException`. Das ist das
  **Erschöpfungs-Signal** des exhausted-Loop-Typs — ein definierter
  Turn-Ausgang, kein Crash.
- Die Turn-Schale (`AbstractNutrimat`) fängt die Exception ab und wendet die
  Nature-Politik an:
  - **`redbull` (kein Judge):** die Exception **ist** der Turn-Ausgang — der
    Turn scheitert sichtbar als Fehler (§5.3).
  - **`mate` (mit Judge):** die Exception triggert den Judge, der über
    „weiter" (frisches Budget) vs. „fertig" entscheidet (§5.4).
- **Kein neuer `ThinkProcessStatus`, kein persistierter Phase-State.** Die
  Exception lebt im Turn, nicht in der DB; `engineParams.nutrimatState` trägt
  nur Loop-Zustand, der den Turn überlebt (§3.3).
- Ausgang dem Parent gegenüber: **Vorschlag** (§10.3, im Betrieb justierbar):
  Worker → `INCOMPLETE` + FAILED-ProcessEvent mit dem `exhausted`-Grund (der
  bestehende Vertrag für einen erschöpften Worker), Primary → `BLOCKED` mit
  ehrlicher Fehler-Reply. Bei `mate` entscheidet der Judge stattdessen.
- Sichtbarkeit/Diagnose: `//nutrimat info` (read-only Engine-Command,
  `runsOnLane=false`), Zustandsbild analog `//wowbagger info` / `//trillian`.
### 5.3 `redbull` — exhausted ohne Judge

- Der Loop arbeitet wie `janx`, aber sein Budget ist **hart**: bei Erschöpfung
  wirft die Loop die `exhausted`-Exception (§5.2) und der Turn endet als
  **Fehler** — sichtbar, ohne Rettungsversuch.
- Kein Judge, kein Extend, kein Synthesize. Der Wert des Experiments: was
  liefert Erschöpfung, wenn sie einfach nur ehrlich gemeldet wird?
- Der Fehler-Text trägt den Grund (`exhausted` inkl. Iterations-/Budgetangabe).
  Fords Best-Free-Text-Recovery ist hier **bewusst aus** — sie würde den Fehler
  kaschieren. Das ist die dokumentierte Achse zu `janx`.

### 5.4 `mate` — exhausted mit Judge

- Gleicher Loop, gleiche `exhausted`-Exception — aber die Schale reicht sie an
  einen **Judge** (ein einzelner schema-gebundener LightLlm-Call,
  `lockSampling`), der entscheidet: **weiter** (frisches Budget, der Loop läuft
  weiter) vs. **fertig** (Ergebnis synthetisieren/ausgeben).
- Vorbild ist `ActionLoopJudgeService` (Urteile `extend`/`synthesize`; Fallback
  `synthesize`, weil ein Judge, der das Beenden verweigert, genau den Deadlock
  erzeugt, den er verhindern soll; Wallclock-Netz gegen einen dauer-
  extendenden Judge).
- **Eigenständig implementiert in Nutrimat** (Prinzip 2), genutzt wird nur die
  LightLlm-Infrastruktur. Der Judge-Prompt ist eine eigene Recipe
  (`nutrimat-judge-mate`), nicht das `action-loop-judge`-Recipe.
- Die **Achse zu `redbull` ist damit festgelegt**: einzig der Umgang mit der
  Erschöpfung — Fehler (`redbull`) vs. Judge-Entscheidung (`mate`). Alles
  andere bleibt gleich, damit der Vergleich genau das misst.

### 5.5 `salitos` — fertig/weiter-Entscheidung

Loop, bei dem **nach jedem Arbeitsschritt** die Frage „fertig oder weiter?"
entschieden wird — ähnlich dem, was Arthur über Mechanismus A macht
(`StructuredActionEngine`: pro Iteration eine typisierte Action, `ANSWER` =
fertig vs. weiterarbeitende Action). Für `salitos` gilt:

- Der **Entscheidungs-Punkt** ist die Variable: wer sagt „fertig" — das Modell
  (typisierte Action wie Arthur), ein Judge, ein Budget oder der User? Ein
  `salitos`, das nur Arthurs Action-Loop kopiert, ist ein Arthur-Klon und
  liefert kein Ergebnis.
- Nachbarn, die beim Design zu prüfen sind: Frankie (vier Stop-Pfade),
  Shooty-STOP-Guard als engine-übergreifende Alternative, Arthur-Kontinuations-
  Budget.
- Auch hier: eigenständige Implementierung in Nutrimat, `StructuredActionEngine`
  ist nur Verhaltens-Vorbild.

---

## 6. Recipes, Prompts, Discovery

- **Ein Recipe pro Nature:** `nutrimat-janx`, `nutrimat-redbull`, `nutrimat-mate`,
  `nutrimat-salitos`.
  - `engine: nutrimat-<nature>` (Pflichtfeld; der Spawn liest es — damit kann
    **Arthur jede Nutrimat-Nature als Worker starten, ohne Code-Änderung**:
    der Worker-Recipe trägt die Engine, z.B. `nutrimat-janx` statt `ford`
    als `analyze`-Analog).
  - `listed: true`, `category: experimental`.
  - `params`: `model`, `maxIterations`, nature-spezifische Budgets (kebab-case
    Property-Namen, wo sie in `${…}`/`@ConditionalOnProperty` landen).
  - `promptPrefix` pro Nature (Pebble), Prompt-Basis als
    `_vance/prompts/nutrimat-<nature>-prompt.md` (englisch — Ausgabesprache ist
    Runtime-Setting).
- **Kategorie `experimental`:** Eintrag in der gebündelten
  `recipe_categories.yaml` (en: „Experimental", de: „Experimentell").
- **Kein Worker-Recipe-Alias.** Wenn Arthur Nutrimat spawnt, nennt das
  aufrufende Recipe die Nature explizit (Trillian-Lektion: abgeleitete
  Folge-Recipes sind okay, bewegliche Ziele nicht).
- Recipes liegen als `vance-defaults/_vance/recipes/` im Addon-Modul
  (Finance-Präzedenz) und werden über die dokumentierte Cascade
  (project → `_vance` → classpath) übersteuerbar.

---

## 7. Querschnitt-Regeln — gelten für jede Nature

- **Mid-Loop-ESC / `/pause` an der Loop-Head** (Pflicht, §4) — ein
  Loop-Experiment muss anhaltbar sein.
- **Shooty-Guards:** der `guard:`-Recipe-Block und die Guard-Punkte
  (STOP/TERMINATE/START/COMMAND) gelten unverändert; eine Nature, die Guards
  ignoriert, ist ein Sicherheits-Defekt, kein Experiment.
- **Memory-Compaction** (`compactIfNeeded`) läuft am Turn-Anfang — ohne das
  sprengen endlose Loops das Context-Window (Bill-Shock).
- **Engine-Role-Gate / Tool-Surface:** `allowedTools()`-Filter und
  `requiresEngineRoles` gelten (`server-tools.md` §7b/§14) — der 2026-10
  Classify-Fix (unbeschränkte Engines materialisieren role-gefiltert) darf
  nicht umgangen werden.
- **Datenhoheit:** alles über `ThinkEngineContext`-Services, kein direkter
  `MongoTemplate`-Zugriff.
- **Code-Regeln:** JSpecify (`package-info.java` mit `@NullMarked`),
  keine TODOs, keine toten Stubs, Property-Namen kebab-case, Quellcode/Kommentare
  englisch.
- **State-DTOs:** tolerantes Load (Zaphod-Lektion, §3.3).

---

## 8. Test & Messung

- **Unit-Tests pro Nature** (JUnit 5/Mockito/AssertJ), mitgeliefert bei neuem
  Java-Code — auch im Labor. Ein konservierter kaputter Stand markiert seine
  Tests `@Disabled` **mit Begründung**, statt sie still verschwinden zu lassen.
- **`./wb build` bleibt grün** — Prinzip 3 gilt nie gegen den Build.
- **Worker-Spawn-E2E:** ein Test, der Arthur eine `nutrimat-janx`-Worker-Recipe
  spawnen lässt (nach M1, QA-Lane nur auf explizite Aufforderung —
  `agent/build-test.md`).
- **Vergleichslane (später, M6):** gleiche Tasks über alle Natures,
  Ergebnisdateien eingecheckt (Präzedenz `qa/benchmark/results/`) — der Zweck
  des Labors ist der Loop-Vergleich, und der soll in der Git-Historie stehen.

---

## 9. Phasen

| Phase | Inhalt | Status |
|---|---|---|
| M0 | Dieses Planning-Dokument | ✅ |
| M1 | `vance-addon-brain-nutrimat` anlegen, `AbstractNutrimat` (Turn-Schale + Hooks), Nature `janx` (Basis-Loop), Recipe `nutrimat-janx`, Kategorie `experimental`, Unit-Tests; Verifikation Addon-Zugänglichkeit der Engine-Infra (§3.1) | offen |
| M2 | Nature `redbull` (exhausted-Exception, Fehler ohne Judge) | offen |
| M3 | Nature `mate` (exhausted + Judge) | offen |
| M4 | Nature `salitos` (fertig/weiter-Entscheidung) | offen |
| M6 | Vergleichs-/Mess-Lane über alle Natures | offen |

Am Ende jeder Phase: `./wb build` (Log-Datei, greppen). Produkt-Spec
(`specification/public/nutrimat-engine.md`) entsteht **nach** M1 aus dem
Gebauten + diesem Plan; README-Eintrag in `readme/` nach der Implementierung.

---

## 10. Offene Punkte

1. **`exhausted`-Semantik — geklärt (Session 2026-11):** der alte „State" war
   eine **Exception**; reaktiviert wird die `exhausted`-Exception als
   Erschöpfungs-Signal (§5.2). Ein Fundort der Alt-Implementierung wird nicht
   mehr gebraucht.
2. **Achse `mate` vs. `redbull` — geklärt:** `redbull` = Fehler mit `exhausted`,
   **ohne** Judge; `mate` = Judge, der über weiter/fertig entscheidet
   (§5.3/§5.4).
3. **Ausgang eines erschöpften Turns dem Parent gegenüber — keine Vorgabe
   bekannt (User-Angabe 2026-11).** Vorschlag: Worker → `INCOMPLETE` +
   FAILED-ProcessEvent mit `exhausted`-Grund (der bestehende Vertrag für
   erschöpfte Worker), Primary → `BLOCKED` mit ehrlicher Fehler-Reply. Wird
   nach den ersten Betriebserfahrungen justiert (Labor).
4. **Modul-Entscheidung final bestätigen** (`vance-addon-brain-nutrimat`,
   §3.1) — inklusive des kleinen Checks, dass Engine-Infra aus einem Addon
   erreichbar ist.