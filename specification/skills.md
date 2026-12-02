# Vancetope — Skills

> Ein **Skill** ist ein wiederverwendbares Capability-Bundle, das einen Single-LLM-Turn fokussiert: Beschreibung + Auto-Trigger + Prompt-Extension + Tool-Whitelist + Reference-Docs. Skills aktivieren sich **implizit** (Arthur erkennt einen passenden Skill anhand der User-Intent), **explizit durch den User** (`/skill <name>`) oder **explizit durch den Agenten** (`skill_activate`-Tool — derselbe Funnel wie `/skill`, siehe Agenten-Werkzeuge §4e). Deaktivieren verläuft spiegelbildlich: `/skill clear [name]` auf der User-Seite, `skill_clear` als Agenten-Tool (§4e). Alle Pfade landen im selben Ford-Loading-Code. Skills sind orthogonal zu Recipes: Recipes konfigurieren *wie* eine Engine läuft (Engine-Wahl, Defaults, Lock), Skills sind eingehängte Capabilities, die *was* sie tut.
>
> **Persistenz:** Skills liegen als Document-Subtrees unter `_vance/skills/<name>/SKILL.md` (Frontmatter + Markdown-Body) plus Sibling-Reference-Dateien. Cascade `_user_<login> → project → _tenant → classpath:vance-defaults/_vance/skills/` läuft über `DocumentService`. Es gibt keine eigene Mongo-Collection für Skills mehr — Edit über den Document-Editor.
>
> **Skill-Actions:** Über den reinen Prompt-Extension-Body hinaus kann ein Skill bei Aktivierung/Deaktivierung **Engine-Command-Sequenzen** feuern (`activate:` / `deactivate:`) und über eine `lifecycle:`-Variante steuern, wie lange er lebt: für **eine Aufgabe** (`turn`, der Default — aktiv für einen Turn, danach räumt er sich selbst auf), als dauerhafte Fähigkeit (`sticky`) oder als einmal feuerndes Makro (`shot`). Ein `shot`-Skill mit Body ist ein **Prompt-Macro** (der Body *ist* der gefeuerte Turn), ein `shot`-Skill mit leerem Body und gefülltem `activate:` ein reines Konfigurations-Macro — siehe §2a.
>
> **Ausführungsort:** Ein `run:`-Block entscheidet, **wo** die Aktivierung wirkt — im aufrufenden Prozess (Default) oder mit `target: spawn` in einem frisch gespawnten Worker, der die Chat-History nicht erbt. Für Review-artige Arbeit ist das Erben schädlich, nicht hilfreich: der Reviewer soll den Code beurteilen, nicht die Diskussion, die zu ihm geführt hat — siehe §2c.
>
> **Aktivierungs-Stufe:** Zwei Seiten entscheiden gemeinsam, wie eine Skill angeboten wird: das **Recipe** sagt per `relevantSkills`, welche Skills bei ihm Sinn ergeben (Labels/Namen, Ausschlüsse mit `!`), die **Skill** sagt per `activation:`, auf welcher Stufe der Leiter `hidden < manual < trigger < agent` sie dann erscheint. Nicht ausgewählt = `hidden`. Kein Rechte-Konzept: jede enabled Skill bleibt bewusst aktivierbar. Details §4g, §7e.
>
> **Invocation-Arguments:** `/skill <name> <rest>` kann den Rest der Zeile in den Skill hineinrendern (`{{ args.text }}` / `{{ args.<name> }}`), wenn der Skill `arguments:` deklariert — siehe §2b. Autoren-Anleitung als Manual: `_vance/manuals/skill-authoring.md`.
>
> Siehe auch: [recipes](recipes.md) | [engine-commands](engine-commands.md) (Command-Channel hinter `activate:`/`deactivate:`) | [shooty](shooty.md) (`guard`-Verb, Beispiel-Skill `code-guard`) | [ford-engine](ford-engine.md) | [arthur-engine](arthur-engine.md) | [settings-system](settings-system.md)

---

## 1. Begriffe und Abgrenzung

| Begriff | Was es ist | Cardinality | Ort |
|---|---|---|---|
| **Engine** | Algorithmus mit Lifecycle. Java-Code. | wenige (3-5) | `vance-brain/.../<name>/` |
| **Recipe** | Engine-Konfigurations-Bundle: welche Engine, welche Defaults, Prompt-Prefix, Tool-Anpassungen, Lock-Flag. | viele (10-100) | YAML + Mongo |
| **Skill** | Capability-Bundle: Beschreibung, Auto-Trigger, Prompt-Extension, Tool-Whitelist, Reference-Docs. Komponierbar. | viele (Open-End, inkl. User-Skills) | Document-Subtree `_vance/skills/<name>/SKILL.md` (Cascade) |
| **Process** | Laufende Instanz. Hat ein Recipe und null-bis-N aktive Skills. | n pro Session | Mongo |

**Recipe vs. Skill — die Abgrenzung:**

- Recipe entscheidet die **Engine-Bahn** (Ford? Arthur? mit welchen Defaults? gelockt?). Eine Spawn-Operation benötigt **genau ein** Recipe.
- Skill entscheidet die **Aufgaben-Färbung** (welche Domain, welche Tools, welche Reference-Docs). Eine Spawn-Operation kann **0..N** Skills tragen.

**Beispiel:** Recipe `analyze` (engine=ford, model=default:analyze, locked=false) wird gespawnt mit Skills `[code-review, typescript-style]`. Ford lädt Recipe-Defaults und mergt Prompt-Extensions/Tool-Whitelists/Reference-Docs der beiden Skills hinzu.

**Was Skills NICHT sind:**

- Keine Engines. Skills definieren keinen Lane-Lifecycle, keine Inbox-Verarbeitung, keine Status-Übergänge.
- Keine Recipes. Skills wählen keine Engine, setzen keine Lock-Semantik, haben keine `default-Recipe`-Rolle.
- Keine Tools. Tools sind atomare Capabilities (`web_search`, `process_spawn`); ein Skill **nutzt** Tools, ist aber keines.

---

## 2. Skill-Schema (YAML-Frontmatter + Markdown-Body)

Ein Skill ist ein Document-Subtree:

```
_vance/skills/
  <name>/
    SKILL.md                  # frontmatter + body (= promptExtension)
    references/
      <something>.md          # zugehörige Reference-Dokumente
```

`<name>` kommt aus dem Verzeichnisnamen, nicht aus einem `name:`-Feld. Die SKILL.md enthält YAML-Frontmatter (zwischen `---`-Fences) gefolgt vom Markdown-Body. Der Body ist der `promptExtension` — er **darf leer sein** (ein config-only-Skill trägt nur `activate:`/`deactivate:`, siehe §2a).

| Frontmatter-Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `title` | `String` | ja | Display-Name (UI, Skill-Picker) |
| `description` | `String` | ja | Eine Zeile — was leistet der Skill? Wird (a) für Auto-Trigger-Matching verwendet (b) im UI-Tooltip angezeigt (c) als Karte in der „Available skills"-Advertising-Sektion des Turn-Kontexts gezeigt, wenn der Modus `agent` ist (§4g) — schreib ihn als „use when …" |
| `version` | `String` (semver) | ja | `1.0.0`, `2.3.1`. Manuell vergeben |
| `triggers` | `List<SkillTrigger>` | nein | Auto-Aktivierungsbedingungen (Pattern-Match, Intent-Keywords). Leer = nur explizit aktivierbar |
| `tools` | `List<String>` | nein | Tool-Namen, die der Skill **erfordert**. Bei aktivem Skill werden diese der Engine-/Recipe-Whitelist hinzugefügt — nie entfernt |
| `manualPaths` | `List<String>` | nein | Folder-Pfade (relativ zum Document-Root), die der Skill solange er aktiv ist an `manual_read`/`manual_list` beisteuert. Pattern „kurzer Skill-Body + Detail-Manuals on demand". Recipe-Pfade aus `params.manualPaths` behalten Vorrang — Skill-Pfade werden hinten angehängt. Sanitisation wie `manual_read`: kein `..`, kein leading `/`, Backslashes werden zu `/` |
| `referenceDocs` | `List<SkillReferenceDoc>` | nein | Sibling-Files innerhalb des Skill-Subtrees. Werden dem Prompt nach `promptExtension` angehängt oder bei Bedarf per Tool nachgeladen (siehe §5b) |
| `tags` | `List<String>` | nein | Discovery-Hints **plus Gruppenzugehörigkeit**: jedes Tag ist ein wählbares `@label` für Recipe-`relevantSkills` (§7e) — „ich kann zu `coding` beitragen“. Bereichs-Labels: `coding`, `design`, `decision`, `writing`, `research`. Logik liest das Feld nur für die Relevanz — Trigger-, Aktivierungs- und Tool-Logik lesen es nie |
| `category` | `String` | nein | Picker-Gruppierungsschlüssel (kebab-case, beim Parse normalisiert auf trim + lowercase). Reine Anzeige-Metadaten — Aktivierungs-, Trigger- und Tool-Logik lesen das Feld nie. Gruppenreihenfolge und lokalisierte Labels kommen aus `_vance/config/skill_categories.yaml` (§4f). Fehlt das Feld, landet der Skill in der letzten „Weitere“-Gruppe des Panels |
| `activation` | `manual \| trigger \| agent` | nein | Aktivierungs-Modus — **wo** die Skill angeboten wird (monoton: `manual` ⊂ `trigger` ⊂ `agent`, siehe §4g). Fehlt das Feld → Ableitung aus `triggers:` (vorhanden → `trigger`, sonst → `manual`). Ein unbekannter Wert ist ein Load-Fehler, kein stiller Fallback auf `manual` |
| `enabled` | `boolean` | default `true` | Disabled Skills sind weder explizit noch implizit aktivierbar; ein disabled-Override hides outer-layer-Skills mit gleichem Namen |
| `delegation` | `carry \| stay` | default `carry` | Ob die Skill mitgeht, wenn ihr Prozess Arbeit an einen Worker delegiert (§7f). `stay` für Skills, die das Gespräch betreffen statt der Arbeit |
| `lifecycle` | `turn \| sticky \| shot` | default `turn` | Aktivierungs-Lebensdauer (siehe §2a). `turn` = gilt für **eine Aufgabe**: aktiv für genau einen Turn, danach Auto-Clear (`--sticky` hält ihn). `sticky` = bleibt aktiv bis `clear`, Body geht pro Turn in den System-Prompt. `shot` = registriert sich **nie**; feuert `activate:` einmal und den **Body als Turn-Prompt** (Prompt-Macro), kein `deactivate:` |
| `run` | Map (`target`/`recipe`/`inherit`) | nein | **Wo** die Aktivierung wirkt — im aufrufenden Prozess (Default) oder in einem frisch gespawnten Worker ohne Chat-History. Siehe §2c |
| `arguments` | `true \| List<SkillArgument>` | nein | Konsumiert der Skill den Rest der Aufruf-Zeile? Siehe §2b. Fehlt ⇒ nein (der Rest wird als normale User-Message injiziert) |
| `activate` | `List<String>` | nein | [Engine-Command](engine-commands.md)-Sequenz, die **einmal** bei Aktivierung feuert (Control-Plane, kein LLM-Turn). Command-Notation wie die `//`-Surface (`verb rest…`, z.B. `guard script _vance/guards/my-guard.js`) |
| `deactivate` | `List<String>` | nein | Command-Sequenz, die **einmal** bei `clear` feuert (Cleanup). Wird für `lifecycle: shot` **nie** gefeuert |

`SkillTrigger`:

| Feld | Typ | Bedeutung |
|---|---|---|
| `type` | `PATTERN \| KEYWORDS` | Matching-Strategie |
| `pattern` | `String` (Regex) | bei `type=PATTERN` |
| `keywords` | `List<String>` | bei `type=KEYWORDS` |

`SkillArgument` (Schema identisch zu `scripts[].params`, §13.7 — ein Schema, kein zweiter Dialekt):

| Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `name` | `String` | ja | Variablenname im Template (`{{ args.<name> }}`) |
| `type` | `String` | nein (Default `string`) | `string`, `number`, `integer`, `boolean`, `object`, `array` |
| `description` | `String` | nein | Für Autoren/UI; v1 nicht LLM-facing |
| `required` | `boolean` | nein (Default `false`) | Fehlt das Token, schlägt die **Aktivierung** fehl (`SkillArgumentException`) |

`SkillReferenceDoc`:

| Feld | Typ | Bedeutung |
|---|---|---|
| `title` | `String` | Bei `INLINE`: Doc-Header für Prompt-Embed. Bei `ON_DEMAND`: das `manual_read`-Argument, mit dem der Body später nachgezogen wird |
| `file` | `String` | Pfad relativ zum Skill-Subtree, z.B. `references/checklist.md` |
| `summary` | `String` | Optional. Ein-Zeilen-Teaser, der im On-Demand-Listing hinter dem Titel erscheint (`- <title> — <summary>`). Wird bei `INLINE` ignoriert |
| `loadMode` | `INLINE \| ON_DEMAND` | `INLINE` = beim Skill-Activate sofort in den Prompt. `ON_DEMAND` = Body wird *nicht* embedded. Im System-Prompt erscheint stattdessen ein Listing-Block "On-demand references — load via `manual_read`:" — passt zum Pattern „kurzer Skill-Body + Detail-Manuals on demand" (siehe `manualPaths`) |

**Reference-File-Layer-Pinning:** Eine `referenceDocs[i].file` wird **gegen die Cascade-Stufe gelesen, die das `SKILL.md` selbst geliefert hat** — niemals re-cascaded. So kann ein User-Skill nicht versehentlich eine `references/checklist.md` aus dem `_tenant`-Layer ziehen, nur weil der eigene Layer keine hat.

---

## 2a. Skill-Actions: `activate:` / `deactivate:` + Lifecycle

Ein Skill hat neben dem Prompt-Body drei optionale Steuer-Zutaten (alle dürfen leer sein). Kein `kind:`-Diskriminator — der frühere „Prompt vs. Config"-Split entfällt: ein „config-Skill" ist einfach ein Skill mit leerem Body und gefülltem `activate:`.

| Zutat | Was | Timing | Ebene |
|---|---|---|---|
| **body** (`promptExtension`) | Kontext-Prompt (darf leer sein) | `sticky`: **jeder Turn**, solange aktiv · `shot`: **einmal** als Turn-Prompt | LLM-Kontext / User-Turn |
| **`activate:`** | [Command](engine-commands.md)-Sequenz | **einmal** bei Aktivierung | Control-Plane (kein LLM) |
| **`deactivate:`** | Command-Sequenz (Cleanup) | **einmal** bei `clear` | Control-Plane |

### Warum Commands, nicht Prompt

`activate:`/`deactivate:` sind **Engine-Commands** (`guard script …`, künftig `status.set …`, `mode.set …`) — deterministisch, kein Modell, kein Token. Sie laufen über den [Engine-Command-Channel](engine-commands.md): der `SkillCommandRunner` feuert die Sequenz über den `EngineCommandDispatcher`, **auf der Lane** (lane-atomar, vor dem nächsten Turn), nicht über Turns verstreut. Das trennt die billige, vorhersehbare Control-Plane sauber von einem Modell-Turn.

**Konvention: idempotente Setter, keine Imperative** (`guard script …` / `guard clear` statt `enableGuard()`). Nur so sind Doppel-Aktivierung und Cleanup wohldefiniert. `deactivate:` läuft **best-effort** und robust auch nach *partieller* Aktivierung (feuert alle Schritte, auch wenn einer failt) — deshalb muss jeder Cleanup-Schritt für sich stehen.

### Lifecycle-Varianten

| Variante | In `activeSkills`? | Body | `tools:` | `deactivate:` | Zweck |
|---|---|---|---|---|---|
| **turn** (default) | ja, für **1 Turn** | 1 Turn im System-Prompt (User/Trigger) bzw. als Tool-Ergebnis (Agent) | ja, diesen Turn | beim Auto-Clear | Anleitung für **eine Aufgabe** (Report schreiben, Debugging-Vorgehen, Review-Checkliste) |
| **sticky** | ja, bis `clear` | jeder Turn im System-Prompt | ja | bei `clear` | dauerhafter Modus (Hausstil, Design-Blueprint über viele Turns) |
| **shot** | **nein** | **einmal als Turn-Prompt** | **nein** | **nein** | Prompt-Macro und/oder Konfigurations-Macro |

- **turn** ist der Normalfall (seit 2026-10-13, planning/archive/skill-activation-levels.md §8): die meisten Skills sind Anleitungen für eine Aufgabe, nicht Dauerzustand. Nach dem Turn ist die Skill weg — nichts schleppt sich durch den Kontext. Wie der Text ankommt, hängt vom Zeitpunkt ab:
  - **vor dem Turn** (Wort-Trigger, `/skill`, Panel ▶): Body im System-Prompt genau dieses Turns, inkl. aller Tool-Runden;
  - **mitten im Turn** (`skill_activate` durch den Agenten): der System-Prompt ist schon gebaut — die Anleitung kommt deshalb **als Tool-Ergebnis** zurück (*progressive disclosure*, wie bei Claude Code) und wirkt sofort; sie steht einmal im Verlauf, nicht in jedem Prompt.
- **sticky** muss deklariert werden (`lifecycle: sticky`) oder wird pro Aktivierung erzwungen (`/skill <name> --sticky`, `skill_activate(sticky=true)`). Recipe-`defaultActiveSkills` sind **immer** sticky — dort entscheidet das Recipe die Dauer, nicht die Skill.
- **`--once`** (`oneShot`) bleibt das Per-Aktivierungs-Flag: es kürzt jede Skill auf einen Turn. `--once` und `--sticky` zugleich → `--once` gewinnt.
- **shot** (`lifecycle: shot`) registriert sich **nie** in `activeSkills` und kann daher per Konstruktion nichts zum System-Prompt beitragen. Sein Body **ist** deshalb der Turn-Prompt: `/skill <name>` feuert ihn einmal, danach ist nichts aktiv und nichts aufzuräumen. Ein `shot`-Skill mit **leerem** Body und gefülltem `activate:` bleibt das reine Konfigurations-Macro, das er immer war (`code-guard`) — die durch idempotente Setter gesetzte Konfiguration überlebt den Skill, genau das ist der Punkt.
- **Spawn-Skills** (`run.target: spawn`) registrieren sich im Child immer sticky, egal welcher `lifecycle` — der Child existiert für genau diese Arbeit.

**Migration (bewusster Bruch):** Skills ohne `lifecycle` waren bis 2026-10-13 `sticky`. Wer einen Dauer-Modus will, deklariert jetzt `lifecycle: sticky`. Bereits gespeicherte Aktivierungen laufender Prozesse bleiben unverändert.

**Dritte Achse: der Ort.** `lifecycle` und `--once` regeln, wie lange eine Aktivierung lebt. **Wo** sie wirkt, entscheidet der davon unabhängige `run:`-Block — `target: spawn` verlagert die Arbeit in einen frisch gespawnten Worker ohne Chat-History (§2c).

**`shot` vs. `turn`/`oneShot` — verschiedene Achsen, verwechselbare Namen.** `shot` ist **Control-Plane/Turn**: nie im System-Prompt, keine Tools, kein Cleanup. `turn` (und das Flag `oneShot`) ist **Prompt-Plane**: eine Aktivierung mit Lebensdauer 1 Turn (Body im System-Prompt bzw. als Tool-Ergebnis, Tools gewhitelistet, Auto-Clear danach). Wer eine Anleitung für eine Aufgabe will, nimmt `turn`; wer einen Befehl will, nimmt `shot`.

### Turn-Prompt — Präzedenz

Ein Skill kann bei **frischer expliziter** Aktivierung genau **einen** LLM-Turn anstoßen. Zwei Quellen, in dieser Reihenfolge:

1. `action:` (siehe unten) — gilt für jedes Lifecycle.
2. Nur bei `lifecycle: shot`: der **Body**.

Ein sticky Body ist **kein** Turn-Prompt — er geht in den System-Prompt. Beides kombiniert ist erlaubt und der Normalfall für große Skills: langer Methodik-Body (sticky, System-Prompt) + kurzes `action:` als Kick-off.

Der Turn-Prompt wird durch den `PromptTemplateRenderer` gerendert (Pebble, inkl. `args`). Render-Kontext ist der prozess-abgeleitete (`recipe`/`mode`/`profile`/`params`) **ohne** `tier`/`model`/`provider` — zur Aktivierungszeit ist kein Modell aufgelöst. Das ist Absicht: ein Turn-Prompt ist eine User-Message; Tier-Verzweigung gehört in einen sticky Body, den die Engine mit vollem Kontext pro Turn rendert.

### Beispiel — `code-guard` (sticky, Body leer)

```yaml
---
title: Code Guard
description: If code is finished, ask for build and spec
version: 1.0.0
activate:
  - |
    guard inline
    const res = vance.llm.callForJson("completion-guard", "Evaluate the guard condition.", {
      judge: "Has a development task of the user been completed?",
      task: vance.guard.task,
      output: vance.guard.output,
    });
    if (res && res.fire) {
      vance.guard.continueWith("Was the build run and the specification updated?");
    }
deactivate:
  - guard clear
---
```

Aktivieren installiert einen [Shooty-Guard](shooty.md) über **einen** Setter; deaktivieren räumt ihn wieder ab. Der Body ist leer — der Skill trägt reine Control-Plane-Konfiguration.

Warum `inline` und nicht das gebundelte `guard script _vance/guards/llm-judge.js`: der Runtime-Guard wird als `GuardConfig.scriptPath(path, …)` **ohne `params`** gebaut (nur Recipe-`guard:`-Einträge tragen Params). Das param-getriebene `llm-judge.js` fände also weder `judge` noch `prompt` und fiele fail-open durch. Frage und Follow-up reiten deshalb im inline Body mit. Ein **param-freies** eigenes Skript ist über `guard script <path>` dagegen problemlos aktivierbar.

### Sofort-Turn mit `action:`

Ein optionales `action:`-Feld trägt einen **initialen Prompt, der bei frischer Aktivierung sofort einen Turn auslöst** — im Gegensatz zu `activate:`, das nie ein Modell anfasst. Damit kann ein Skill die Arbeit selbst anstoßen: `/skill code-review` aktiviert den Skill *und* startet das Review, ohne dass der User noch etwas tippt.

```yaml
---
title: Code Review
description: Review the current changes
version: 1.0.0
action: |
  Review the current code changes now. Gather the diff first, then report.
---
# Skill-Body (Review-Methode) …
```

Regeln:

- **Reihenfolge:** `activate:`-Commands laufen **zuerst** (setzen Modus/Status/Config), **dann** der `action:`-Turn — so sieht der Turn den neuen State.
- **Nur bei frischer Aktivierung.** Ein bereits aktiver Skill (idempotenter Re-Activate) feuert `action:` **nicht** erneut.
- **Wer feuert, entscheidet der Pfad** (`ActivationRoute`): die User-Surface (`/skill`, `process-skill`-WS) feuert bei frischer Aktivierung — dort ist „aktivieren + anstoßen“ eine Geste. Die Worker-Aktivierung eines Spawn-Skills feuert ebenfalls (§2c: `action:` ist dort die erste Message des Childs). Der **Agent** feuert bei `skill_activate` bewusst **nicht** — der Call passiert mitten im Turn, ein geplanter Kick-off würde die laufende Arbeit duplizieren; der Agent stößt explizit mit `skill_fire` an (§4e). Die impliziten Pfade (Auto-Trigger §4a, Guard-Skripte) feuern nie — ihr umgebender Turn deckt die Arbeit ab.
- **`lifecycle: shot`** feuert `action:` ebenfalls (einmal), obwohl der Skill sich nie in `activeSkills` registriert.
- **Kein Reentrancy-Risiko:** der Turn wird **nicht inline** ausgeführt, sondern als Message in die Pending-Queue des Prozesses gehängt + ein Lane-Turn geplant (`appendPending` + `scheduleTurn`, Sender `_skill`) — derselbe Pfad wie beim [Completion Guard](shooty.md). Die Skill-Aktivierung läuft bereits auf der Prozess-Lane, ein synchroner Turn würde sie re-entrant aufrufen.
- **Optional & leer erlaubt.** Fehlt `action:` (oder ist blank), passiert nichts — reines `activate:`/Body-Verhalten.

---

## 2b. Invocation-Arguments (`arguments:`)

`/skill <name> <rest der Zeile>` trägt den Rest als **rohe Argumente** an den Skill. Ob der Skill sie konsumiert, entscheidet allein das `arguments:`-Feld — und **genau eine** Seite bekommt den Text:

| `arguments:` | Wirkung auf den Rest der Zeile |
|---|---|
| fehlt (oder `false`) | **Nicht** gebunden. Wird als normale **User-Message** in die Pending-Queue injiziert (mit der Identität des aufrufenden Users) — landet also im selben Lane-Turn beim Modell, nur unplatziert |
| `true` | Roh-Konsum: `{{ args.text }}` (ganzer Rest) + `{{ args.words }}` (Token-Liste). **Keine** zusätzliche User-Message |
| Liste von `SkillArgument` | Roh-Sicht **plus** benannte Bindung: `{{ args.<name> }}` |

**Bindung ist positional** (Shell-Konvention, identisch zur Arg-Grammatik der `//`-Command-Surface in [engine-commands](engine-commands.md) §42): Tokenisierung an Whitespace, jedes deklarierte Argument nimmt ein Token, das **letzte** Argument vom Typ `string` bindet den Rest greedy. Überzählige Tokens sind kein Fehler (bleiben über `args.text`/`args.words` erreichbar). Ein fehlendes Token für `required: true` lässt die **Aktivierung** fehlschlagen (`SkillArgumentException`) — statt eine leere Stelle in einen Prompt zu rendern. Optionale Argumente ohne Token bleiben unbesetzt und rendern im lenient-Modus leer. `k=v`-Parsing ist **nicht** v1.

**Lebensdauer.** Der rohe Argument-String liegt auf `ActiveSkillRefEmbedded.args` (§5d) — ein sticky Body wird jeden Turn neu gerendert und braucht die Argumente daher über die Aktivierung hinaus. Gebunden wird pro Turn frisch gegen die **aktuelle** Deklaration (kein Cachen des geparsten Maps: billig, und ein Skill-Edit wirkt sofort). Re-Aktivierung eines schon aktiven Skills mit neuen Argumenten ist ein **Parameter-Update**; der Turn-Prompt feuert dabei nicht erneut (Regel „nur bei frischer Aktivierung").

**Sicherheitsgrenze.** Argumente gehen als **Daten in den Render-Kontext**, niemals in die Template-*Quelle*. Andernfalls könnte eine `/skill`-Zeile Template-Syntax in ein untrusted Author-Template schmuggeln und damit am `DenyMethodAccessValidator` ([recipes](recipes.md) §5.2) vorbei.

**Beispiel — Prompt-Macro mit Argument:**

```yaml
---
title: Code Review
description: Review the current changes
version: 1.0.0
lifecycle: shot
arguments:
  - name: scope
    type: string
    description: What to review — a path, a git range, or empty for the working tree.
---
Review the current code changes now.
{% if args.scope %}Scope: {{ args.scope }}.{% else %}Gather the diff first (git status / git diff).{% endif %}
Report bugs with a concrete failure scenario; skip style nits.
```

`/skill code-review src/main/java` → `activate:`-Commands (hier keine) → Body gerendert mit `args.scope` → ein Turn → Skill nicht aktiv.

---

## 2c. Ausführungsort (`run:`) — inline oder im frisch gespawnten Worker

Ein Skill wirkt per Default **im aufrufenden Prozess**: der sticky Body geht in dessen System-Prompt, `action:` in dessen Pending-Queue. Für einen Teil der Skills ist das falsch. Ein Code-Review soll den Code beurteilen, nicht die Diskussion, die zu ihm geführt hat — die Chat-History des Aufrufers ist dort aktiv schädlich (Anchoring auf die Begründungen des Autors, Kontext-Kosten, Rollenvermischung). Dasselbe gilt für Zweitmeinungen, Verifikationsschritte und lange Recherchen, die den Haupt-Thread nicht zumüllen sollen.

Der `run:`-Block ist eine **eigene Achse**, orthogonal zu `lifecycle:` (Lebensdauer) und zum `--once`-Flag: er entscheidet den *Ort*, nicht die Dauer.

```yaml
run:
  target: spawn          # inline (default) | spawn
  recipe: code-read      # Pflicht bei spawn — die Engine-Bahn des Workers
  inherit: none          # Default bei spawn
```

| Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `run.target` | `inline \| spawn` | nein (Default `inline`) | Wo der Skill wirkt |
| `run.recipe` | `String` | ja bei `spawn` | Recipe des Child-Prozesses |
| `run.inherit` | `String` | nein (Default `none` bei spawn) | Wie der Recipe-Param `inheritContext` — `none` startet den Worker ohne Chat-History des Aufrufers |

### Was bei `target: spawn` passiert

| | Aufrufer | Child |
|---|---|---|
| `activeSkills`-Eintrag | **nein** | **ja, sticky** |
| Body (`promptExtension`) | nicht injiziert | System-Prompt jedes Turns |
| `tools:` / `manualPaths:` | nicht gemerged | gemerged |
| `activate:` / `deactivate:` | nicht gefeuert | auf der Child-Lane / beim Close |
| Turn-Prompt (`action:`) | nicht in die eigene Queue | erste User-Message des Childs |

Der Aufrufer behält also **nichts**: kein aktiver Skill, keine injizierte Message, nichts aufzuräumen. Der Worker meldet seinen terminalen Status samt letzter Antwort über den regulären `ProcessEvent`-Weg in die Inbox des Aufrufers zurück; dessen Lane wacht dabei auf und arbeitet das Ergebnis auf.

**Implementierung ohne Eingriff in die Prozess-Schicht:** `SkillSpawnRunner` legt den Child über den unveränderten `TriggerAction.Recipe`-Pfad an — **ohne** `initialMessage`, weshalb die Engine startet, aber keinen Turn fährt. Danach läuft auf der **Child-Lane** dieselbe `SkillSteerProcessor.activate`, die auch ein `/skill` auslöst. Dort ist der Skill ein ganz normaler sticky Skill: `allowedSkills` des Host-Recipes wird geprüft, `args` landen auf dem `ActiveSkillRefEmbedded` (der Body rendert sie also jeden Turn), und `fireAction` hängt das gerenderte `action:` als erste Message ein. Das Host-Recipe muss den Skill nicht kennen.

### Regeln und Grenzen

- **`action:` ist Pflicht.** Der Body ist beim Spawn-Skill der System-Prompt des Workers, nicht sein Auftrag — ohne `action:` würde der Worker starten und idlen. Fehlt es, schlägt der Skill-Load fehl.
- **`lifecycle: shot` ist ausgeschlossen** (Load-Fehler). `shot` heißt „registriert sich nirgends", `spawn` heißt „registriert sich sticky im Child" — es gibt keine Lesart, die beides erfüllt.
- **Nur die expliziten Pfade spawnen.** User-Surface (`/skill`) und Agent (`skill_activate`) dürfen den Worker starten — beides sind bewusste Gesten. Die impliziten Pfade (Auto-Trigger, Guard-Skripte) aktivieren Skills *während* eines laufenden Turns; einen Worker als Nebenwirkung eines Keyword-Treffers zu starten wäre teuer und überraschend — dort ist die Aktivierung eines Spawn-Skills ein leises No-op (nichts registriert, nichts gespawnt). `triggers:` an einem Spawn-Skill sind der No-op-Fall → WARN beim Load.
- **Kein Grandchild.** Die Aktivierung im Child durchläuft den Spawn-Zweig nicht erneut; auch ein direktes `/skill <name>` auf dem Worker spawnt nichts, weil der Skill dort bereits aktiv ist.
- **Child-Namen sind indiziert** (`code-review-1`, `code-review-2`, …). Prozessnamen sind pro Session eindeutig, und eine Kollision ist am Executor **kein Fehler**, sondern eine idempotente Soft-Success ohne `processId` — sie wird erkannt und mit dem nächsten Index erneut versucht, statt als stiller Erfolg durchzugehen.
- **„Kein Kontext" betrifft die Chat-History.** Der Worker sitzt in derselben Session, die Memory-/RAG-Kaskade filtert also weiterhin entlang Session → Projekt. Für ein Review ist genau das gewollt: Projektwissen ja, Gesprächsverlauf nein.

### Beispiel

```yaml
---
title: Code Review
description: Review the current changes in a fresh worker, without the chat history
version: 2.0.0
arguments: true
run:
  target: spawn
  recipe: code-read
  inherit: none
action: |
  Review the current code changes now. Gather the diff first, then report.
  {% if args.text %}Scope: {{ args.text }}.{% endif %}
---
# Review-Methodik … (System-Prompt des Workers, nicht des Chats)
```

---

## 3. Cascade — wie ein Skill aufgelöst wird

Bei `lookupByName("code-review", scopeContext)` läuft der `SkillLoader`:

```
load(tenantId, userId, projectId, name) → Optional<ResolvedSkill> :=
  1. _user_<userId>/_vance/skills/<name>/SKILL.md   → source = USER
  2. DocumentService.lookupCascade(tenantId, projectId,
                                   "_vance/skills/" + name + "/SKILL.md")
       a. <project>/_vance/skills/<name>/SKILL.md   → source = PROJECT
       b. _tenant/_vance/skills/<name>/SKILL.md     → source = VANCE
       c. classpath:vance-defaults/_vance/skills/<name>/SKILL.md → source = RESOURCE
  3. → empty
```

**Erstes-Treffer-gewinnt.** User-Override schlägt Project, Project schlägt `_tenant`, das schlägt Resource. Schritt 1 wird übersprungen, wenn `userId` null ist (System-Spawn ohne User-Bindung). Schritt 2 läuft mit `_tenant` als Project-Default, wenn `projectId` null ist.

**Listing (Skill-Picker, Auto-Trigger-Suche):** `listAvailable(scopeContext)` liefert die **Vereinigung** aller Stufen mit Cascade-Dedup nach `name` (innere Schicht schlägt äußere). Für Auto-Trigger-Matching iteriert Arthur über diese Liste. `enabled: false` in einem Layer entfernt einen Skill aus dem Result — selbst wenn äußere Layer ihn liefern.

**Bundled-Skills sind die Quelle der Wahrheit für Standard-Capabilities.** Sie liegen als Verzeichnisse unter `vance-brain/src/main/resources/vance-defaults/_vance/skills/<name>/SKILL.md` (+ optionale Reference-Doc-Dateien). Format siehe §9.

**Hot-Reload:**
- Resource-Skills (classpath) brauchen einen Brain-Restart.
- USER-/PROJECT-/`_tenant`-Skills werden bei jedem Lookup frisch aus Mongo gelesen.

---

## 4. Aktivierungspfade

### 4a. Implizit (Auto-Trigger per Conversation-Engine)

Jede Conversation-Engine (`Ford`, `Arthur`, zukünftig weitere) ruft den `SkillTriggerMatcher` als Pre-Turn-Hook, sobald die User-Message in den Chat-Log geschrieben ist und bevor der System-Prompt zusammengebaut wird:

1. `SkillScopeContext` aus dem Process bauen (Tenant + Project + User aus der Session)
2. `SkillResolver.listAvailable(scope)` — alle für diesen Scope sichtbaren Skills (Cascade)
3. Filter:
   - `enabled == true`
   - `triggers` nicht leer
   - Skill ist nicht schon aktiv auf dem Process
   - Effektiver Aktivierungs-Modus ≠ `manual` (§4g — ein Override auf `manual` entwaffnet die Trigger)
   - Wenn `process.allowedSkillsOverride != null`: Skill muss in der Whitelist sein
4. Trigger-Match gegen den User-Input (lowercase, PATTERN-Compile-Cache):
   - `PATTERN`: Java-Regex `find()` auf dem lowercased Input (CASE_INSENSITIVE)
   - `KEYWORDS`: Tokenisierung des Input (`[^a-z0-9]+ → split`, Tokens ≥ 2 Zeichen). Trigger feuert wenn ≥ 50% der Keywords als ganze Tokens vorkommen
5. Pro Match: `SkillSteerProcessor.activate(process, name, oneShot=true)` — die Skill ist nur für diesen Turn aktiv. Bei Whitelist-Verstoß (race) Warn-Log, Turn läuft weiter
6. Mehrere Matches sind erlaubt — der LLM bekommt die kombinierten Prompt-Extensions und Tool-Whitelists

**Pro Turn ein `listAvailable`-Call** (Mongo + Classpath) plus O(skills × triggers) Matching. Compiled Regex-Patterns werden im Matcher gecached. Kein Listing-Cache in v1 — Mongo-Kosten dominieren ohnehin.

**Sub-Process-Spawn ist orthogonal.** Wenn Arthur einen Worker spawnen will, ruft er `process_spawn(recipe=…)` — das Worker-Recipe trägt seine eigene Skill-Konfiguration (`defaultActiveSkills` / `allowedSkills` aus §7). Auto-Trigger und Spawn entscheiden unabhängig voneinander.

### 4b. Explizit (User-Befehl)

User tippt im Chat:

```
/skill code-review
```

Optional mit User-Message in derselben Zeile:

```
/skill code-review schau dir PR #42 an
```

**Verhalten:**

- **Sticky-Aktivierung (Default):** Skill bleibt für die folgenden Turns dieser Session aktiv, bis `/skill clear` oder Session-Ende.
- **Dauer:** eine `turn`-Skill (Default) gilt für den nächsten Turn; `--sticky` hält sie, `--once` kürzt jede Skill auf einen Turn. `/skill <name> <Text>` startet mit dem Text sofort den Turn; `/skill <name>` allein wartet auf die nächste Nachricht (Ausnahme: Skills mit `action:` feuern sofort).
- **Mehrere gleichzeitig:** `/skill review` gefolgt von `/skill typescript-style` ergibt aktive Liste `[review, typescript-style]`.

**Liste / Status / Clear:**

| Befehl | Wirkung |
|---|---|
| `/skill list` | Listet verfügbare Skills im aktuellen Scope, Markierung welche aktiv sind |
| `/skill clear` | Deaktiviert alle aktiven Skills für diese Session |
| `/skill clear <name>` | Deaktiviert nur `<name>` |
| `/skill mode <name> manual\|trigger\|agent [user\|project\|tenant]` | Setzt den Aktivierungs-Modus (§4g) als Override im User-Tier — `mode` ist das dritte reservierte Subcommand-Wort neben `list`/`clear`; REST-Schreibpfad, kein `process-skill`-Roundtrip |

### 4c. Konfliktauflösung implizit ↔ explizit

**Explizit gewinnt immer.** Wenn der User `/skill foo` gesagt hat, wird Arthur's Auto-Match nicht über `foo` drüberbügeln. Arthur kann zusätzliche Skills implizit aktivieren, aber nicht explizite deaktivieren.

### 4d. UI-Sichtbarkeit

Aktive Skills werden in der Chat-UI als Badge angezeigt (`Skill: code-review aktiv`), unabhängig vom Aktivierungspfad. Der Web-UI-`<EditorShell>` reserviert dafür einen Slot über der Eingabezeile (siehe `web-ui.md` §7).

Das Skill-Panel der Web-UI (Chat, rechte Seitenleiste) und `/ui-skill` im Foot listen darüber hinaus die vollständige Skill-Liste mit Zustand — aktiv (`✓`), einmalig, recipe-gebunden, Makro (`lifecycle: shot`) — und bieten dieselben Steuerungen wie die Slash-Commands: Aktivieren (im Web über den Composer, damit Argumente angebbar bleiben; im Foot per Dialog mit Argument-Prompt), Deaktivieren je Skill (recipe-gebundene bleiben, §7a — der Control ist disabled bzw. meldet das) und eine Detail-Sicht mit allen Metadaten (Auto-Trigger, Argumente, Tools, Manual-Pfade, Reference-Docs, Scripts, Activate/Deactivate-Sequenzen).

### 4e. Agenten-Werkzeuge (`skill_activate` / `skill_fire` / `skill_clear`)

Der Agent (das LLM im Turn) steuert Skills mit **drei** Werkzeugen. Alle sind Tools im `BuiltInToolSource` (nicht-`primary`, Labels `eddie`/`skill`/`process`) und rufen **denselben Funnel** (`SkillSteerProcessor`) wie die `/skill`-Surface — Recipe-Whitelist-Locks, Argument-Binding, Disabled-Verweigerung und `deactivate:`-Cleanup verhalten sich auf allen Pfaden identisch:

| Tool | Funnel | Entspricht |
|---|---|---|
| `skill_activate` | `SkillSteerProcessor.activate(...)` mit Route `AGENT` | `/skill <name> [--once\|--sticky] [args…]` — **ohne** `action:`-Auto-Feuer: der Agent aktiviert mitten im Turn, ein geplanter Kick-off würde die laufende Arbeit duplizieren. Das Ergebnis trägt die **gerenderte Anleitung** (`instructions`: Body, INLINE-Reference-Docs, ON_DEMAND-Pointer — wie der System-Prompt sie tragen würde), damit sie im selben Turn wirkt; Ford und Frankie bauen danach die Tool-Liste neu, sodass `tools:` der Skill ab der nächsten Tool-Runde verfügbar sind (in Arthur/Eddie/Nutrimat/Wowbagger erst ab dem nächsten Turn — bei einer `turn`-Skill also nicht). Ein `shot`-Skill läuft dabei nur seine `activate:`-Commands |
| `skill_fire` | `SkillSteerProcessor.fire(...)` | der `action:`-Teil eines frischen `/skill` als expliziter Aufruf: plant den Turn-Prompt als neuen Turn. Sticky-Skills müssen dafür aktiv sein (erst `skill_activate`), `shot`-Skills feuern direkt (Prompt-Macro-Ausführung), Spawn-Skills melden ehrlich den Worker-Pfad. Läuft nie `activate:`-Sequenzen und registriert nie etwas |
| `skill_clear` | `SkillSteerProcessor.clear` / `clearAll` | `/skill clear [name]` — recipe-bound Skills bleiben (§7a), `deactivate:` feuert best-effort |

**Alle prozess-gebunden.** Ohne `processId` im Invocation-Context gibt es nichts zu steuern — CLI-One-Shots und MCP-Calls erhalten eine klare ToolException statt eines stillen No-Ops.

**Kein Modus-Gate (§4g):** der Aktivierungs-Modus regelt nur, wo eine Skill angeboten wird, nicht wer sie aktivieren darf. `skill_activate` und `skill_fire` aktivieren jede enabled Skill — auch eine `manual`-Skill, die der Agent über `how_do_i` gefunden hat. Verweigert werden nur `disabled`-Skills und Skills außerhalb der Recipe-Whitelist (`allowedSkills`). Angebotene Skills stehen unter „Available skills“ im Kontext (§4g), der Rest bleibt `how_do_i`-Discovery.

**Warum die Aktivierungs-/Feuer-Trennung.** Auf der User-Surface ist „aktivieren + anstoßen“ eine Geste — dort feuert der Funnel bei frischer Aktivierung (§2a). Der Agent ruft `skill_activate` dagegen mitten in einem Turn auf, um die Anweisungen des Skills für *diese* Arbeit zu bekommen; ein automatisch geplanter Turn würde dieselbe Arbeit doppelt anstoßen. Deshalb: `skill_activate` schaltet nur an, `skill_fire` ist der explizite Kick-off — dieselbe Ebenen-Trennung, die `activate:` (Control-Plane) und `action:` (LLM-Turn) im Skill-Schema haben.

**`skill_clear` meldet ehrlich statt still.** Das Tool rät nicht, ob eine Skill noch gewollt ist; es antwortet mit einem der drei Note-Sätze: *cleared* (Instructions enden ab dem nächsten Turn, Cleanup-Commands liefen), *was not active*, oder *recipe-bound — stays for the process lifetime*. Ohne `name` cleart es alle nicht-recipe Skills; die Tool-Description steuert das Modell zu benannten Clears — eine beendete Phase aufräumen, nicht pauschal den Zustand des Users löschen.

**Abgrenzung zu §4c.** §4c regelt den *impliziten* Auto-Trigger-Pfad: Arthur's Trigger-Match darf user-explicite Skills nicht deaktivieren. Ein bewusster `skill_clear`-Call ist ein *expliziter* Steuerpfad und folgt derselben Regel wie die User-Surface — alles außer recipe-bound ist clearbar. Eine schärfere Grenze per Aktivierungsquelle (`activatedBy: user|agent`) ist ein bewusst offener Punkt (§15).

**Warum ein Clear-Tool für den Agenten.** `turn`-Skills räumen sich selbst auf. Eine sticky Skill, die der Agent selbst aktiviert hat, hält ihren Body in jedem folgenden Turn im System-Prompt und ihre Tools in der Whitelist. Ist die Phase vorbei, die sie rechtfertigte, soll der Agent sie beenden statt den Kontext mitzuschleppen — dieselbe Hygiene, die der User mit `/skill clear` anwendet.

### 4f. Kategorien (`category:` + `_vance/config/skill_categories.yaml`)

Das Skill-Panel der Web-UI und spätere Picker gruppieren die LIST-Ergebnisse nach dem `category:`-Frontmatter-Feld — dasselbe Konzept wie der Recipe-Picker ([recipes.md](recipes.md) §6e). Beteiligte Teile:

- **`SkillCategoriesService`** (Brain) liest `_vance/config/skill_categories.yaml` über `DocumentService.lookupCascade` — `<project>/…` → `_vance`-Tenant-Dokument → gebündelte Resource — dieselbe Cascade-Stufe, über die jeder Skill aufgelöst wird. Ohne Projekt im Scope (Hub-Chat) greift wie überall `SkillLoader.effectiveProjectId` auf `_tenant` zu.
- **Sortierung serverseitig, im `process-skill`-LIST:** **(1)** Kategorie-Gruppe — dokumentierte Kategorien in Doc-Reihenfolge, dann undokumentierte Kategorien alphabetisch, Skills ohne `category` zuletzt — **(2)** innerhalb `title || name`, case-insensitive. Die Antwort (`ProcessSkillResponse`) trägt die Liste flach plus die `categories`-Metadaten; der Client gruppiert per Key nach Erstauftreten und vertraut der Server-Sortierung — kein zweiter Roundtrip.
- **Offene Locale-Definition:** jeder Eintrag ist `{ id, title: { <lang>: <text> } }`. Der Server löst nie eine Locale auf; der Client wählt nach UI-Sprache mit Fallback-Kette `title[locale] || title[<base-lang>] || title.en || humanisierte Id` (`code-read` → „Code Read“).
- **Weder vollständig noch verpflichtend.** Kategorien, die das Dokument nicht nennt, erscheinen trotzdem (alphabetisch hinter den dokumentierten); ein fehlendes Dokument bedeutet alphabetische Gruppenordnung ohne Labels; Skills ohne `category` bilden die letzte „Weitere“-Gruppe. Ein malformedes Dokument wird geloggt und ignoriert (fail-open) — eine kaputte Config-Datei darf niemanden am Skill-Listing hindern.
- **Reine Anzeige-Metadaten.** `category` steuert nur die Discovery-Darstellung: Aktivierung, Auto-Trigger, Spawns und Tool-Whitelists lesen das Feld nie; `/skill <name>` akzeptiert weiterhin alle Skills unabhängig von jeder Kategorie.
### 4g. Aktivierungs-Stufe: `activation:`, Recipe-Relevanz, Override-Doc und „Available skills“

Die Stufe ist **Konfiguration** und antwortet auf die Frage *wie wird diese Skill hier angeboten?*
Sie entsteht aus zwei Seiten, die sich nicht kennen müssen
(planning/archive/skill-activation-levels.md §7):

- **Recipe → Relevanz.** `relevantSkills` (§7e) sagt, welche Skills für das Recipe Sinn ergeben.
  Was es nicht auswählt, ist auf Prozessen dieses Recipes `hidden`. Fehlt das Feld, ist alles relevant.
- **Skill → Stufe.** `activation:` sagt, wie die Skill erscheint, *wenn* sie relevant ist —
  überstimmbar per Override-Doc (unten).

Effektive Stufe = `hidden`, wenn das Recipe die Skill nicht auswählt oder ihr Modus `hidden` ist;
sonst der Modus. Berechnet an **einer** Stelle (`SkillLevelResolver`), von der alle Konsumenten lesen.
Das Recipe hebt nie eine Stufe an — es filtert nur.

| Stufe | Skill-Panel | Wort-Trigger | Liste „Available skills“ | bewusst aktivierbar |
|---|---|---|---|---|
| `hidden` — nicht sinnvoll | ausgeblendet, per Toggle sichtbar | – | – | ja |
| `manual` | sichtbar | – | – | ja |
| `trigger` — Wort | sichtbar | **ja** (`triggers:` liefert die Muster) | – | ja |
| `agent` — KI | sichtbar | **nein** — das Modell entscheidet | **ja** | ja |

„Bewusst aktivierbar“ heißt: `/skill`, ▶ im Panel, `skill_activate`/`skill_fire`, `defaultActiveSkills`
gehen auf **jeder** Stufe — die Stufe ist kein Recht. Gesperrt sind nur `enabled: false` (harter
Kill-Switch) und Skills außerhalb der Recipe-Whitelist `allowedSkills`. Der Aktiv-Zustand am Prozess
(`ActiveSkillRef`) ist eine **eigene Achse**: eine aktive Skill bleibt aktiv und im Panel sichtbar,
auch wenn sie im Kontext `hidden` ist.

**`agent` schaltet die Trigger ab.** Bei `agent` entscheidet das Modell anhand der Liste, ob die Skill
passt; ein Wort-Treffer würde diese Entscheidung vorwegnehmen. Ein `triggers:`-Block bleibt gültig und
wirkt, sobald die Stufe (z.B. per Override) `trigger` ist.

**Ableitung bei fehlendem Feld:** `triggers:` vorhanden → `trigger`, sonst → `manual`. Die gebündelten
Coding-Skills deklarieren `activation: agent` (Ausnahme: das Makro `commit-message`, `manual`),
`design-blueprint` ebenfalls; `hidden` passt für experimentelle oder interne Skills.

**Override-Doc** `_vance/config/skill_activation.yaml` — Map `name → mode`:

```yaml
skills:
  code-review: agent
  typescript-style: hidden
```

Werte: `hidden | manual | trigger | agent`. Der Override ändert den **Modus**, nicht die Relevanz —
ein User kann eine im Recipe ausgeblendete Skill nicht dauerhaft einblenden, nur per Toggle sehen und
bewusst aktivieren.

- **Merge pro Eintrag** über die Tiers `_tenant` → project → `_user_<login>`: für jede Skill gewinnt
  der innerste Eintrag; Skills, die kein Dokument nennt, behalten ihre Frontmatter-/Ableitungs-Mode.
  Bewusst anders als Skill-Cascade und Kategorien-Doc (ganzes Dokument, erster Treffer): dieses Dokument
  ist eine Liste unabhängiger Einzelentscheidungen — sein ganzer Zweck ist, ein Feld zu überstimmen,
  ohne die SKILL.md zu forken.
- **Lesen fail-open** (malformed Tier wird geloggt und übersprungen), **Schreiben strikt**: ein malformedes
  bestehendes Dokument wird nicht überschrieben — der Rewrite würde seine Einträge verwerfen. Ein
  Override für eine Skill, die im Scope nicht auflöst, wird verweigert (ein Tippfehler sähe sonst wie
  Erfolg aus).
- **Cache:** geparste Tier-Dokumente pro `(tenant, project)` im RAM, Invalidierung über
  `RoutedDocumentChangedEvent` (`SkillActivationDocumentListener`), 60 s TTL als Netz.
- **Laufzeit-Wirkung:** ab dem nächsten Turn (Compose-Zeit) — auf Trigger-Matching und die Kontext-Liste;
  auch in laufenden Prozessen. Dasselbe gilt für Recipe-Edits an `relevantSkills` (Auflösung pro Turn).

**Wirkung am Agenten:** keine Sperre — `skill_activate`/`skill_fire` folgen nur `enabled` und der
Recipe-Whitelist. Der Auto-Trigger-Matcher armiert ausschließlich Skills mit effektiver Stufe
`trigger`. Er läuft vor dem Skill-Resolve jedes Turns in allen skill-fähigen Engines: Arthur, Eddie,
Ford, Frankie (inkl. `TrillianWorkerEngine`), Nutrimat und Wowbagger (dort nur auf echter
User-Eingabe, nie auf Pool-Wakeups).

**Liste „Available skills“** (alle skill-fähigen Engines mit Tool-Loop — Ford, Frankie, Arthur, Eddie, Nutrimat, Wowbagger):

- Eigene System-Prompt-Sektion direkt hinter der Active-Skills-Sektion — beide ändern sich gemeinsam,
  ein Cache-Bruch statt zwei:

  ```
  ## Available skills — activate with the skill_activate tool

  - code-review: Review the current code changes for correctness, security and quality
  ```
- Unter der Überschrift steht eine Handlungszeile: passt eine Skill zur Aufgabe, vor Arbeitsbeginn
  aktivieren. Steht mindestens eine Skill in der Liste, ist `skill_activate` in diesem Turn **im
  Manifest** (`SkillTurnSupport.turnTools`) — als deferred Pool-Tool wäre es in Engines ohne
  Discovery-Block (Ford, Frankie) unsichtbar, und das Modell könnte der Liste nicht folgen.
- Aufgenommen wird eine Skill, wenn ihre **effektive Stufe `agent`** ist — Modus `agent` und vom
  Recipe des Prozesses als relevant ausgewählt (§7e). Die Liste ist reine Discovery — sie aktiviert
  nichts.
- **Aktive Skills fallen heraus** — etwas anzubieten, das schon läuft, ergibt keinen Sinn.
- Zeile = **Name + Description** (Title, wenn die Description fehlt), nie der Body. Stabile
  Namens-Sortierung, damit gleiche Skill-Mengen byte-identisch rendern.
- Gates: `enabled`, Cascade-Dedup, `allowedSkillsOverride`-Whitelist.
- Cap (`MAX_ADVERTISED = 12`): die Sektion endet mit „+M more — use how_do_i“, nie still abgeschnitten.
- **Nicht** in der Tool-Beschreibung von `skill_activate` (statisch, aber scope-abhängige Menge); der
  statische Beschreibungstext zeigt auf die Sektion. Single-Shot-Flächen (LightLlm) bekommen kein
  Advertising — dort greift stattdessen die **Komposition** ([light-llm-service](light-llm-service.md) §2a).

**`how_do_i`** findet `hidden`-Skills weiterhin (bewusste Suche), rankt sie aber pro Aufruf in eine
eigene Schluss-Sektion „Hidden skills“ hinter alles, was im Prozess Sinn ergibt
([how-do-i.md](how-do-i.md)); der gecachte Katalog bleibt prozess-unabhängig.

**Oberflächen für den Mode-Wechsel** (§3.5 des Plans):

| Fläche | Form |
|---|---|
| foot | `/skill mode <name> hidden\|manual\|trigger\|agent [user\|project\|tenant]` — `mode` ist das dritte reservierte Subcommand-Wort neben `list`/`clear` (ein Skill namens `mode` ist nur über Panel/`skill_activate` erreichbar); `/skill list` zeigt die Stufen-Spalte, bei Recipe-Ausblendung mit `→ hidden(recipe)` |
| Web-UI | `/skill mode …` im Composer (beide Hosts) + Stufen-Dropdown (vier Werte) pro Skill im Panel-Detail-Modal (schreibt den **USER-Tier**-Override; Herkunfts-Hinweis Autor vs. eigener Override, Hinweis „für dieses Recipe nicht relevant“). Das Panel listet **prozessbezogen** (`ProcessSkillResponse` → `SkillSummaryDto.relevant`): Badge zeigt die effektive Stufe, `hidden`-Skills sind eingeklappt hinter dem Toggle „Ausgeblendete zeigen (N)“ (Per-Viewer-Präferenz im Browser) |
| REST | `POST /brain/{tenant}/skills/{name}/activation` (`SkillModeRequest { mode, scope }`) — Scope-Konfiguration **ohne Prozessbezug**, deshalb kein `process-skill`-Command; F1-Enforcement am Document-Source. Die Antwort nennt die **effektive** Mode — überstimmt ein innerer Tier den geschriebenen Eintrag, sagt sie das |

---

## 5. Loading in den Engines

Ein aktiver Skill wirkt zur Lane-Turn-Zeit auf drei Stellen ein. Beteiligt sind **alle** skill-fähigen Engines: `Ford`, `FrankieEngine` (inkl. `TrillianWorkerEngine`), `Arthur` und `Eddie` (beide über `StructuredActionEngine`), `WowbaggerEngine` und die Nutrimat-Natures (`AbstractNutrimat`). Engines ohne eigenen Chat-Loop mit Tools (Benjy, Marvin, Zaphod, Vogon, Slart, Jeltz, Agrajag, Hactar, Zem) tragen keine aktiven Skills — Benjy-Stages komponieren Stage-Skills per Recipe (§7, [benjy-engine](benjy-engine.md) §4); **Wonko** (LightLlm, kein Tool-Loop) komponiert in **jeden** Modellaufruf die per Recipe-Param `skills` gewählten Skills (Namen, `@label`, `!`-Ausschluss — Grammatik von `relevantSkills`) plus die am Prozess aktivierten; nicht komponierbare werden einmal pro Lauf mit Grund im Bericht genannt (`WonkoSkills`); die anderen erreichen Skills über ihre Ford-/Frankie-Worker. Gemeinsamer Einstieg ist `SkillTurnSupport` in `vance-brain/.../skill/` — Cascade-Resolve der `activeSkills`, Prompt-Sektion, Tool-Union an einer Stelle, damit die Engines nicht auseinanderdriften.

### 5a. System-Prompt

Vor dem LLM-Call setzt die Engine den System-Prompt zusammen aus:

```
[1] Engine-Default-Prompt (Ford.SYSTEM_PROMPT)
[2] Recipe-promptPrefix (APPEND/OVERWRITE laut promptMode)
[3] Aktive Skills, in Aktivierungs-Reihenfolge:
       --- Skill: <name> ---
       <description>
       <promptExtension>
       --- Reference-Doc: <title> ---
       <content>     (für jede SkillReferenceDoc mit loadMode=INLINE)
[4] „## Available skills“ — Advertising-Karten (§4g), direkt hinter [3]:
       - **<name>** — <title>: <description>   *(active)*
       (nur Skills mit effektiver Mode `agent`, nie der Body;
        keine Message, wenn nichts beworben wird)
```

Das Merging erfolgt in `SkillPromptComposer` (`vance-brain/.../skill/`), gerufen über `SkillTurnSupport.composeSection(process, skills, pebbleContext)`. Die Sektion ist eine **eigene** System-Message, damit eine Skill-Aktivierung den Cache-Marker des statischen Prompt-Prefix nicht bricht. Die Advertising-Sektion [4] (`SkillTurnSupport.advertiseSection`) steht direkt dahinter — beide ändern sich gemeinsam, ein Cache-Bruch statt zwei; Aktive werden in ihr **markiert**, nicht herausgefiltert (Details §4g).

Jeder Body wird pro Skill mit **seinen** Argumenten gerendert (`args` aus `ActiveSkillRefEmbedded.args`, gebunden über `SkillArgumentBinder`) — zwei im selben Turn aktive Skills sehen die Argumente des anderen nicht. Ein Skill mit defektem Pebble oder nicht mehr bindenden Argumenten wird mit `WARN` übersprungen; die übrigen komponieren normal weiter.

### 5b. Tool-Whitelist

Der Tool-Pool ergibt sich aus:

```
allowed = (engine.allowedTools()
            ∪ recipe.allowedToolsAdd)
            \ recipe.allowedToolsRemove
            ∪ ⋃ skill.tools (für jeden aktiven Skill)
```

Die Union wird der `ContextToolsApi` des Turns übergeben (`withAdditional`) — nicht nur der Spec-Liste, weil der Action-Loop Tool-Calls über dieselbe Surface dispatcht; ein beworbenes, aber nicht erlaubtes Tool würde beim Aufruf abgelehnt.

Ein `lifecycle: shot`-Skill trägt **keine** Tools bei — er registriert sich nie. Wer für eine Aufgabe zusätzliche Tools braucht: `turn` (Default).

Skills können Tools **nur hinzufügen**, nicht entfernen. Wenn ein Recipe ein Tool `tool_x` aus der Whitelist entfernt, ein Skill `tool_x` aber explizit fordert, gilt **Skill gewinnt** (Tool ist verfügbar). Begründung: ein Skill, der ohne sein erforderliches Tool läuft, ist defekt — Recipe-Restriktionen sollten nicht stillschweigend Skills brechen.

### 5c. Reference-Docs

`INLINE`-Docs werden in den System-Prompt eingehängt (siehe §5a). `ON_DEMAND`-Docs werden über das Tool `skill_reference_doc(skill, title)` lazy nachgeladen — nicht in v1.

### 5d. Speicherort der aktiven Skills

`ThinkProcessDocument` bekommt ein neues Feld:

```java
private List<ActiveSkillRef> activeSkills;   // serialisiert in Mongo

record ActiveSkillRef(
    String name,
    SkillScope resolvedFromScope,    // wo wurde er gefunden
    boolean oneShot,                  // --once Flag
    boolean fromRecipe,               // aus recipe.defaultActiveSkills
    Instant activatedAt,
    @Nullable String args             // roher Invocation-Rest (§2b)
) {}
```

Beim nächsten Turn liest Ford `process.getActiveSkills()`, resolved jeden über den Scope (cache pro Turn) und mergt sie wie oben. One-Shot-Skills werden nach dem Turn aus der Liste entfernt.

---

## 6. Slash-Command `/skill`

### 6a. Client-Side (vance-foot, später Web-UI)

Beide Clients implementieren `/skill` als Slash-Command. In vance-foot via neuer `SkillSlashCommand` (Bean, `SlashCommand`-Interface) im Verzeichnis `vance-foot/src/main/java/de/mhus/vance/foot/command/`.

**Subcommands:**

| Eingabe | Ausgabe-Action |
|---|---|
| `/skill <name> [args...]` | `ProcessSkillRequest{ command=ACTIVATE, skillName, args, oneShot=false }` |
| `/skill <name> --once [args...]` | `ProcessSkillRequest{ command=ACTIVATE, skillName, args, oneShot=true }` |
| `/skill <name> --sticky [args...]` | `ProcessSkillRequest{ command=ACTIVATE, skillName, args, sticky=true }` — hält eine `turn`-Skill über ihren Turn hinaus |
| `/skill list` | REST-Call `GET /brain/{tenant}/skills/active` + `GET /brain/{tenant}/skills/effective` (kein Roundtrip durch Engine) |
| `/skill clear` | `ExternalCommand("skill.clearAll")` |
| `/skill clear <name>` | `ExternalCommand("skill.clear", { name })` |

Der Rest der Zeile geht **ausschließlich** als `ProcessSkillRequest.args` an den Brain — der Client schickt **keine** eigene Folge-Message. Der Client kann nicht wissen, ob der Skill `arguments:` deklariert; der Server entscheidet (§2b) und injiziert im Nicht-Konsum-Fall selbst eine `UserChatInput` mit der Identität des Users. Vorher entschied das der Client — mit dem Ergebnis, dass Foot eine Folge-Message schickte und die Web-UI den Rest der Zeile stillschweigend verwarf.

### 6b. Server-Side (vance-brain)

Der `ProcessSkillHandler` (WebSocket-Message `process-skill`) enforced die Berechtigung, serialisiert die Mutation auf die Prozess-Lane und ruft `SkillSteerProcessor`, der entweder:

- die `activeSkills`-Liste des Process atomar updated (`MongoTemplate.findAndModify`), oder
- bei Listing-Operationen direkt antwortet, ohne Engine-Turn.

**Wichtig:** Der Slash-Command ist **strukturierte SteerMessage**, kein Text. Das LLM sieht die Aktivierung nicht als User-Input — es sieht beim nächsten Turn nur den erweiterten System-Prompt. So wird `/skill foo bar baz` nicht als Frage an das LLM interpretiert, sondern als Steuersignal.

### 6c. Auto-Complete

vance-foot nutzt JLine-3-Completer, der `/skill <TAB>` mit Namen aus `SkillResolver.listAvailable(scope)` ausfüllt. Web-UI nutzt einen `<VSlashCommandPicker>` analog (siehe `web-ui.md` §7).

---

## 7. Composition mit Recipes

Recipes steuern Skills auf drei Achsen — *welche Skills sind ab Spawn aktiv*, *welche Skills ergeben hier Sinn* und *welche Skills dürfen überhaupt aktiv werden*. Schema-Detail in [recipes.md](recipes.md) §6c; hier die Skill-Sicht.

| Recipe-Feld | Typ | Bedeutung für Skills |
|---|---|---|
| `defaultActiveSkills` | `List<String>` | Exakte Skill-Namen — beim Spawn auf `process.activeSkills` als sticky `fromRecipe=true` geschrieben. Ein `@label` oder `!`-Eintrag ist hier ein Parse-Fehler: Aktivierung ist immer eine benannte Entscheidung |
| `relevantSkills` | `List<String>?` | Namen, `@label`-Selektoren und `!`-Ausschlüsse (§7e): welche Skills für das Recipe Sinn ergeben. Nicht ausgewählte sind `hidden`; ausgewählte erscheinen auf der Stufe, die die Skill selbst deklariert (§4g). Fehlt das Feld, ist alles relevant; `[]` = nichts. Nichts wird aktiviert |
| `allowedSkills` | `List<String>?` | Whitelist. Wenn gesetzt, dürfen nur diese Skills je aktiv werden — Trigger-Match, Default-Active, `/skill`. Snapshot als `process.allowedSkillsOverride` |

### 7a. Spawn-Verhalten

`RecipeResolver.applyDefaulting(...)` reicht beide Felder ans `AppliedRecipe` durch. `ThinkProcessService.create(...)`:

1. Konvertiert `defaultActiveSkills`-Namen in `ActiveSkillRefEmbedded`-Einträge (`fromRecipe=true`, sticky, `resolvedFromScope=RESOURCE` als Default — Engines re-resolven beim Turn)
2. Persistiert `allowedSkills` als `Set<String>?` auf `allowedSkillsOverride` — Snapshot. Spätere Recipe-Edits beeinflussen den laufenden Process nicht

**Validation beim Recipe-Parse:** wenn `allowedSkills` gesetzt ist, muss `defaultActiveSkills ⊆ allowedSkills` — sonst `IllegalStateException` im `RecipeLoader.parse`.

### 7b. Whitelist-Filter im Activation-Pfad

Drei Aktivierungspfade respektieren `process.allowedSkillsOverride`:

| Pfad | Verhalten bei Skill außerhalb Whitelist |
|---|---|
| `/skill <name>` (User explizit) | `SkillSteerProcessor.activate` wirft `SkillNotAllowedByRecipeException` ("Skill 'foo' is not allowed by recipe 'analyze'") |
| Trigger-Match (zukünftig, [§4a](#4a-implizit-auto-detection-durch-arthur)) | `listAvailable` wird vor dem Match auf die Whitelist gefiltert — Trigger-Skills außerhalb sind unsichtbar |
| `defaultActiveSkills` beim Spawn | Schon beim Recipe-Parse validiert — Recipe würde sich gar nicht laden lassen |

`null`-Whitelist heißt "keine Beschränkung" (heutiges Verhalten). Leere Liste `[]` heißt "Lockdown — kein Skill jemals aktiv".

### 7c. Lock-Semantik

| Recipe-Lock | User-`/skill clear` | Trigger-Match | User-`/skill <name>` |
|---|---|---|---|
| `locked=false` | erlaubt (auch fromRecipe-Skills) | erlaubt | erlaubt |
| `locked=true` | nur Skills, die NICHT aus dem Recipe stammen | erlaubt (additiv, in Whitelist) | erlaubt (additiv, in Whitelist) |

Recipe-bound Skills (`fromRecipe=true`) sind ein Default — sie sind aktiv, weil das Recipe sie braucht. User darf zusätzliche aktivieren (sofern in `allowedSkills`), aber das Recipe-Set nicht stilllegen, wenn `locked=true`.

### 7d. Konflikte zwischen Recipe-Skills und User-Skills

Wenn `recipe.defaultActiveSkills = ["typescript-style"]` und der User `/skill typescript-style` ruft: idempotent — der bestehende `fromRecipe=true`-Eintrag wird beibehalten, kein Doppel-Add. Wenn der User dieselbe Skill als one-shot wollte, schlägt das `oneShot`-Flag um (sticky bleibt sticky bei Konflikt — Recipe-Author-Intent gewinnt).

Cascade-Auflösung: aktiviert wird gegen den Cascade-Sichtbereich des Processes (`SkillScopeContext` aus Tenant + Project + User). Recipe-Default-Skill `typescript-style` resolved zur Spawn-Zeit gegen die Cascade — wenn ein Project-Override existiert, gewinnt der. Die Recipe legt nur den Namen fest, nicht die Quelle.

### 7e. Relevanz per Recipe (`relevantSkills`) — welche Skills hier Sinn ergeben

`relevantSkills` sagt, welche Skills für das Recipe **Sinn ergeben**. Ein Recipe-Autor kennt beim
Schreiben nicht alle Skills — er sagt, *welche Art* von Skill passt; die Skill sagt mit ihrem Tag „ich
kann zu `coding` beitragen“ und mit `activation:`, *wie* sie dann angeboten wird (§4g). Keine Seite
muss die andere kennen.

| Eintrag | Bedeutung |
|---|---|
| `@label` | jede Skill, deren `tags:` das Label tragen (trim + case-insensitive) |
| `name` | genau diese Skill |
| `!@label` / `!name` | Ausschluss — schlägt jede Einschließung |

- **Feld fehlt → alles relevant** (abwärtskompatibel für die vielen Recipes ohne Skill-Bezug).
- **Nur Ausschlüsse → Basis „alles“:** `["!@coding"]` = alles außer der Coding-Gruppe. Das ist die
  Form für Chat-Recipes: neue, ungetaggte Tenant-Skills bleiben dort sichtbar.
- **Mit Einschließungen → Basis „nichts“:** `["@coding", "@design"]` = nur Coding- und Design-Gruppe (Coding-Worker).
- **`[]` → nichts relevant**, alle Skills `hidden`.

**Relevanz ≠ Aktivierung.** Eine relevante Skill wird höchstens *angeboten* (Stufe `agent` → Liste
„Available skills“, `trigger` → Wort-Aktivierung); eine nicht relevante ist `hidden`, bleibt aber bewusst
aktivierbar. Deshalb sind Selektoren nur in `relevantSkills` erlaubt — `defaultActiveSkills` und
Benjy-Stage-Skills ([benjy-engine.md](benjy-engine.md) §4) nehmen ausschließlich exakte Namen; ein
`@label`/`!`-Eintrag dort ist ein Parse-Fehler. Das frühere Feld `advertisedSkills` ist ein Load-Fehler
mit Hinweis auf `relevantSkills`.

**Notations-Kollision, Feld-Trennung:** Tool-Labels (`@write` in `allowedTools*`) und Skill-Labels
(`@coding` in `relevantSkills`) teilen sich die `@`-Notation **in derselben Recipe-Datei**. Die
Namensräume sind getrennt, weil sie an verschiedene Felder gebunden sind.

```yaml
# Chat-Recipe (arthur, eddie, discuss) — alles außer Coding:
relevantSkills: ["!@coding"]

# Coding-Worker (coding, benjy-do-coding, code-read, python) — Coding plus
# Design (Designer-Designs sind Web-Dateien, die ein Coding-Worker baut):
relevantSkills: ["@coding", "@design"]

# Skill — taggt sich in die Gruppe und sagt, wie sie dort erscheint:
tags: [coding, review]
activation: agent
```

**Bis in die Worker-Recipes.** Ausgewertet wird **pro Turn** gegen das Recipe des Prozesses (dieselbe
Recipe-Auflösung, die der Tool-Filter pro Turn macht) und gegen `SkillResolver.listAvailable` des
Prozess-Scopes (Tenant + Project + User). Jeder Prozess — Chat, Ford/Frankie-Worker, Benjy-Doer —
bekommt die Relevanz seines eigenen Recipes; beim Spawn wird nichts vererbt. Neu getaggte Skills und
Recipe-Edits wirken ohne Respawn. Der `RecipeLoader` validiert nur die Form (`@`, `!`, `!@` ohne Inhalt
= Parse-Fehler). Ein Recipe, das nicht mehr auflöst, macht alles relevant (geloggt) — Relevanz ist
Darstellung und darf nie einen Turn kosten.

**Regeln:**

- Gates für die Liste „Available skills“ bleiben (§4g): `enabled`, nicht schon aktiv, `allowedSkills`-Whitelist
- Leere Gruppe ist **kein Fehler** — `@no-such-label` wählt nichts; die gebündelten Recipes sind per
  Test an gebündelte Tags gebunden (`BundledSkillsTest`)
- `allowedSkills` selbst bleibt namens-basiert — Labels dort würden die Whitelist dynamisch machen
- Bereichs-Labels für die gebündelten Skills: `coding`, `design`, `decision`, `writing`, `research`
  (Manual `skill-authoring.md`)

**YAML-Detail:** `@` und `!` sind in YAML reservierte Zeichen — Selektoren müssen quotiert werden: `["@coding", "!@design", code-review]`.

### 7f. Skills beim Delegieren mitgeben (`delegation:`, `process_spawn.skills`)

Delegiert ein Prozess Arbeit an einen Worker (`process_spawn`, Arthurs `DELEGATE`), braucht der Worker oft die Anleitung, die der Delegierende für die Aufgabe hatte — ein Report-Format, ein Debugging-Vorgehen. Die einzeilige Beschreibung aus „Available skills“ im Auftragstext nachzuerzählen reicht nicht: Format- und Ablage-Regeln gehen dabei verloren (im Browser-Test 2026-10-13 beobachtet). Zwei Wege, ein Mechanismus:

| Weg | Wer entscheidet | Verhalten |
|---|---|---|
| **automatisch** | die Skill: `delegation: carry` (Default) | Aktive Skills des Delegierenden gehen mit — inkl. `turn`-Skills dieses Turns (Wort-Trigger, `/skill`, `skill_activate`). Recipe-gebundene Skills und `delegation: stay` bleiben. **Nachsichtig:** lässt das Worker-Recipe eine Skill nicht zu (`allowedSkills`), wird sie mit Log-Zeile übersprungen — niemand hat sie ausdrücklich verlangt |
| **ausdrücklich** | das Modell: `process_spawn(skills=[…])`, Arthur `DELEGATE.skills` | Namen aus der eigenen Liste „Available skills“ oder den aktiven Skills. **Streng:** unbekannt, disabled oder nicht erlaubt → der Spawn scheitert mit klarer Meldung, der halb angelegte Prozess wird geschlossen |

**Im Worker** werden mitgegebene Skills vor dem ersten Turn aktiviert, **immer sticky** (der Worker existiert für genau diese Aufgabe, egal welcher `lifecycle`), Route `IMPLICIT` (kein `action:`-Turn — der Auftrag ist die erste Nachricht; kein Spawn von hier). Umgesetzt zentral im `SpawnActionExecutor` (`TriggerAction.Recipe.skills` + Eltern-Prozess aus dem `TriggerContext`) — gilt damit für jeden Spawn-Pfad mit Eltern-Prozess, nicht nur für Arthur.

**`delegation: stay`** für Skills, die das Gespräch selbst betreffen statt der Arbeit — `decision-frame` (hilft dem User beim Entscheiden im Chat) ist das gebündelte Beispiel. Ein Tippfehler im Wert ist ein Load-Fehler (still als `carry` behandelt würde er eine Gesprächs-Skill an jeden Worker geben).

Bewusst nicht: Eddies `DELEGATE_PROJECT` übergibt an einen Projekt-Chat, keinen Aufgaben-Worker — dort wird nichts mitgegeben.

---

## 8. CRUD über den Document-Editor

Skills sind Documents — Editing läuft daher über den Document-Layer:

- **Tenant-weiter Skill (`_tenant`):** Document-Subtree mit Pfad `_vance/skills/<name>/SKILL.md` im `_tenant`-Project.
- **Project-Skill:** gleicher Pfad innerhalb des jeweiligen User-Projekts.
- **User-Skill:** gleicher Pfad innerhalb des per-user `_user_<login>`-System-Projekts.
- **Reference-Dateien:** Sibling-Pfade unter dem gleichen Skill-Verzeichnis (`skills/<name>/references/checklist.md` etc.) im **gleichen Project** — werden nicht über die Cascade aufgelöst.
- **Rollback auf Default:** SKILL.md löschen → nächster Lookup fällt auf die nächst-äußere Cascade-Stufe.

Es gibt keinen dedizierten Skill-REST-Controller mehr. Wer was darf, kommt aus dem Document-ACL-Modell, sobald das definiert ist. Die Document-Pfade selbst tragen die Visibility — eine User-Skill liegt im `_user_<login>`-Project und ist damit per definitionem nur für diesen User sichtbar (ein anderer User hat keinen Zugriff auf das Project).

---

## 9. Bundled-Skills

Bundled-Skills liegen als Verzeichnisse unter `vance-brain/src/main/resources/vance-defaults/_vance/skills/<name>/`:

```
vance-defaults/_vance/skills/
  code-review/
    SKILL.md             # Frontmatter (YAML) + Markdown-Body
    references/
      checklist.md       # ReferenceDoc 1
      patterns.md        # ReferenceDoc 2
  typescript-style/
    SKILL.md
```

`SKILL.md`-Format (gleich auf jeder Cascade-Stufe — auch in Mongo-Documents im `_tenant` / Project / `_user_<login>`):

```markdown
---
title: Code Review
version: 1.0.0
description: Use when user asks to review PRs, diffs, or code changes
tags: [code, coding, review, quality]
triggers:
  - type: KEYWORDS
    keywords: [review, diff, PR, pull request]
  - type: PATTERN
    pattern: "schau.*(diff|PR|änderung)"
tools:
  - file_read
  - shell_exec
referenceDocs:
  - file: references/checklist.md
    title: Review Checklist
    loadMode: INLINE
  - file: references/patterns.md
    title: Common Patterns
    loadMode: INLINE
---

# Skill Body (= promptExtension)

Du bist im Code-Review-Modus. Deine Aufgabe:
- ...
```

Der Markdown-Body **nach** dem Frontmatter ist der `promptExtension`. Reference-Doc-Dateien sind separat, weil sie groß werden können.

**Pebble-Templating:** Der Body wird zur Compose-Zeit durch denselben `PromptTemplateRenderer` geschickt, der recipe-`promptPrefix` und Engine-Default-Prompts rendert. Der Render-Kontext ist identisch (`tier`, `model`, `provider`, `mode`, `profile`, `recipe`, `engine`, `lang`, `params`) — siehe [recipes](recipes.md) §5. Damit kann ein Skill Tier-, Mode- oder Provider-spezifische Varianten innerhalb seines Bodys halten (`{% if tier == "small" %}…{% endif %}`), statt zwei Skills pro Variante zu schreiben. Reference-Doc-Content wird **nicht** gerendert — Docs sind Author-kontrollierte Daten, keine Templates, und literal `{% %}`-Text in einer Doku-Datei muss unverändert durchlaufen. Skills mit Pebble-Syntax-Fehler werden mit `WARN`-Log skipped; andere aktive Skills komponieren normal weiter.

`BundledSkillRegistry` parst beim Boot:
- Iteriert `classpath:vance-defaults/_vance/skills/*/SKILL.md`
- Parst Frontmatter (SnakeYAML) + Body
- Lädt referenzierte Reference-Doc-Dateien aus dem **gleichen Layer** wie die SKILL.md
- Validiert (`<name>` matches Verzeichnis, `triggers`/`tools` wohlgeformt)
- Parse-Fehler an einem einzelnen Skill werden geloggt und übersprungen — der Brain startet weiter, defekte Skills sind in `recipe_list`/`/skill list` unsichtbar.

---

## 10. Service-API

`SkillLoader` in `vance-brain/.../skill/` ist die alleinige Quelle:

```java
public Optional<ResolvedSkill> load(
    String tenantId, @Nullable String userId,
    @Nullable String projectId, String name);

public List<ResolvedSkill> listAvailable(
    String tenantId, @Nullable String userId, @Nullable String projectId);
```

`SkillResolver` ist eine dünne Facade:

```java
public Optional<ResolvedSkill> resolve(SkillScopeContext ctx, String name);
public List<ResolvedSkill> resolveAll(SkillScopeContext ctx, List<String> names);
public List<ResolvedSkill> listAvailable(SkillScopeContext ctx);
```

`SkillScopeContext` ist ein record `(tenantId, userId, projectId)` — analog zu `ToolInvocationContext`, nur für Skill-Lookups gestrippt.

`ResolvedSkill` trägt zusätzlich `source: SkillScope` (USER/PROJECT/VANCE/RESOURCE), damit UI/Logging die Herkunft anzeigen können.

---

## 11. Datenhoheit

`SkillLoader` ist die einzige Stelle, die Skills materialisiert — sie ruft `DocumentService.lookupCascade` und `findByPath`, niemand sonst tut das für Skill-Pfade. Andere Services rufen `SkillResolver.resolve(...)` / `listAvailable(...)`. Konvention ist hart, gemäß CLAUDE.md.

---

## 12. DTOs (vance-api)

Mit `@GenerateTypeScript`-Annotation für Web-UI-Generierung:

| Klasse | Zweck |
|---|---|
| `SkillScope` | Enum (USER/PROJECT/VANCE/RESOURCE) — Cascade-Source einer aufgelösten Skill |
| `SkillTriggerDto` | Trigger-Repräsentation (KEYWORDS/PATTERN) |
| `SkillReferenceDocDto` | Reference-Doc in Listing-Form — Titel, Teaser (`summary`), Load-Mode; der Content selbst geht über keine Listing-Fläche |
| `SkillTriggerType` | Enum (PATTERN/KEYWORDS) |
| `SkillReferenceDocLoadMode` | Enum (INLINE/ON_DEMAND) |
| `SkillSummaryDto` | Vollständige Read-Only-Sicht für Picker (`process-skill` LIST): Identität, Tags, Kategorie (§4f), **effektiver Aktivierungs-Modus + Quelle + Override-Tier** (§4g), Auto-Trigger, Lifecycle (`turn`/`sticky`/`shot`), Tools, Manual-Pfade, Argumente, Reference-Docs, Scripts, Activate/Deactivate-Sequenzen. Der Prompt-Body gehört bewusst nicht dazu — der geht über den Document-Editor |
| `SkillArgumentDto` | Deklariertes Invocation-Argument (§2b) — Feldform identisch zu `ScriptParamDto` (ein Autor-Schema) |
| `SkillScriptDto` / `ScriptParamDto` | Skill-Script-Deskriptor (§13) samt Parametervertrag für das virtuelle Tool |
| `ActiveSkillRefDto` | Active-Skill-Referenz im Process — für UI-Badge-Rendering; `fromRecipe` markiert recipe-gebundene Einträge, die ein User-Clear nicht entfernt (§7a) |
| `SkillActivation` / `SkillActivationSource` | Aktivierungs-Modus (`manual`/`trigger`/`agent`) und Provenance der effektiven Mode (Frontmatter/abgeleitet/Override — §4g) |
| `SkillModeScope` / `SkillModeRequest` / `SkillModeResponse` | REST-Schreibpfad `POST /brain/{tenant}/skills/{name}/activation` (§4g): Ziel-Tier (user/project/tenant), Request `{ mode, scope }`, Antwort mit der **effektiven** Mode |
| `SkillCategoryDto` | Kategorie-Metadaten aus `_vance/config/skill_categories.yaml` (§4f): normalisierte `id` + offene `title`-Locale-Map. Nur im LIST-Response von `ProcessSkillResponse` mitgeschickt — Sortier-Hilfe, keine Registry |

---

## 13. Skill-Scripts (Phasen-Plan)

Ein Skill kann **eigene JavaScript-Snippets mitbringen**. Anders als die in `tools` referenzierten externen Tools sind Scripts Teil des Skill-Subtrees — sie werden mit dem Skill versioniert, aktiviert und auf dieselbe Cascade-Stufe gepinnt wie die SKILL.md.

### 13.1. Schema (Phase 1 — Datenmodell, noch nicht im SkillLoader implementiert)

Im Skill-Subtree:

```
skills/<name>/
  SKILL.md
  scripts/
    fetch-diff.js       — eine Datei pro Script
    post-comment.js
```

Frontmatter listet die Scripts:

```yaml
scripts:
  - name: fetch-diff
    target: BRAIN
    file: scripts/fetch-diff.js
    params:
      - name: range
        type: string
        description: Git-Range für den Diff.
        required: true
  - name: post-comment
    target: FOOT
    file: scripts/post-comment.js
```

Der optionale `params`-Block deklariert die Eingabe-Parameter eines Scripts (siehe §13.7). Mehrere Scripts pro Skill sind explizit erlaubt — eine Skill bündelt thematisch zusammengehörige Operationen ("PR-Review" mit `fetch_diff`, `lint`, `post_comment`). Lookup für die Script-Files läuft über denselben Sibling-Reader wie ReferenceDocs (gleicher Layer, kein Cross-Layer-Lookup).

### 13.2. Trigger-Modell

**Primärer Modus (Phase 2):** Script = Tool. Wenn ein Skill aktiv ist (per Recipe, Auto-Trigger oder `/skill`), registriert der Engine-Lifecycle pro Script ein virtuelles Tool im Tool-Loop des Turns. Konvention: `skill_<skillname>__<scriptname>`. Der LLM entscheidet wie bei jedem anderen Tool, wann er es aufruft. Beim Deaktivieren geht das Tool wieder weg.

Skill-Trigger (PATTERN/KEYWORDS, §4) lösen explizit **keinen** Script aus — Trigger entscheiden über Aktivierung der Skill, der LLM-Tool-Loop entscheidet über Script-Aufrufe. Sauber getrennt.

### 13.3. Ausführungsort

| `target` | Engine | Zweck |
|---|---|---|
| `BRAIN` | `JsEngine` (Brain, GraalJS/Rhino) | Server-seitige Operationen — Workspace-Files, Memory, andere Brain-Tools, REST-Calls. |
| `FOOT` | `ClientJsEngine` (Foot-CLI, GraalJS/Rhino) | Client-seitige Operationen auf der User-Maschine — lokales FS, lokale Subprocess, Editor-Integration. Der Brain schickt Script + Args über die WS-Verbindung; der Foot evaluiert und schickt das Ergebnis zurück. |

`BRAIN` und `FOOT` benutzen denselben sandboxed GraalJS (`allowAllAccess(false)`) — keine Java-Interop, kein automatischer FS-Zugriff. **Was das Script kann, wird über injizierte Host-Bindings entschieden** (siehe §13.4).

### 13.4. Host-Bindings — die Trust-Grenze (Phase 3, deferred)

Heute ist der JS-Sandbox eng: pure Compute, kein Projekt-Kontext. Damit Scripts nützliches tun können, muss der Engine-Lifecycle pro Aufruf ein `vance`-Global in den GraalJS-Context injizieren. Die finale Surface ist Teil der Phase-3-Implementierung; vorgeschlagene Skizze:

```js
// im script
const diff = vance.tool('git_diff', { range: 'HEAD~1' });          // Brain-Tool aufrufen
vance.documents.write('reports/diff.md', diff);                    // Brain only
// Ergebnis = Wert des letzten Ausdrucks (kein top-level `return` — das wäre ein SyntaxError)
({ lines: diff.split('\n').length });
```

Vorgeschlagene Surface (Brain):

| Binding | Zweck |
|---|---|
| `args` | Eingabe-Parameter aus dem LLM-Tool-Call (JSON-Object) |
| `vance.tool(name, params)` | Synchron einen anderen registrierten Brain-Tool aufrufen — Re-Entrancy-Tiefe limitiert |
| `vance.documents.read/write/list/delete(path)` | Projekt-Dokumente — projektgebunden, Autorisierung über den Aufrufer |
| `vance.context()` | Aktive Process-/Skill-/Recipe-Metadaten (read-only) |
| `vance.log(level, msg)` | Trace-Logging in den Skill-Output |

Vorgeschlagene Surface (Foot):

| Binding | Zweck |
|---|---|
| `args` | wie Brain |
| `vance.tool(name, params)` | Client-Tool aus dem Foot-Tool-Set (z.B. lokale Filesystem-Tools) |
| `vance.fs.read/write/list/delete(path)` | Lokales FS, scoped auf das Foot-Working-Dir des Users |
| `vance.exec(cmd, args)` | Lokale Subprocess-Ausführung — wenn überhaupt, dann mit explizitem User-Approval |
| `vance.log(level, msg)` | Identisch zu Brain — Output landet im Brain-Trace |

Sandbox-Grenze: was nicht via `vance` exponiert wird, kann der Script nicht. Offene Punkte (Sub-Spec): Re-Entrancy-Limit, Approval-Flow für `vance.exec`, Timeout-Semantik, Quota.

### 13.5. FOOT-Routing (Phase 3, deferred)

Beim Aufruf eines Scripts mit `target=FOOT`:

1. Brain serialisiert `{ skillName, scriptName, args }` in einen WS-Frame `process-skill-script-execute`.
2. Foot empfängt, evaluiert in `ClientJsEngine` mit lokalen Bindings, sendet Result zurück.
3. Brain reicht das Result als Tool-Result an den LLM-Loop.

Erfordert eine Erweiterung des Client-Protokolls (siehe `client-protokoll-erweiterbarkeit.md`). Bis Phase 3 implementiert ist, lässt sich Brain konfigurieren, FOOT-Scripts mit "ERROR: foot routing not implemented" zu beantworten.

### 13.6. Phasen-Stand

| Phase | Inhalt | Stand |
|---|---|---|
| 1 | Datenmodell (`scripts`-Feld, DTOs, Embedded), Editor-UI mit JS-CodeEditor | implementiert |
| 2 | Skill-as-Tool-Mounting (Engine-Lifecycle registriert Scripts als Tools im Loop) | offen |
| 3 | Host-Bindings (`vance.*`-Surface), Sandbox-Tightening, Quota | offen |
| 4 | FOOT-Routing (WS-Protokoll-Erweiterung) | offen |

In v1 (Phase 1) wird das `scripts`-Feld nur **gespeichert und editiert** — der Engine-Lifecycle ignoriert es. Das ist Absicht: Editor und Datenmodell stehen, der Runtime-Vertrag wird nicht überstürzt.

### 13.7. Script-Param-Schema

Ein Script-Eintrag kann seine Eingabe-Parameter typisiert deklarieren:

```yaml
scripts:
  - name: greet
    target: BRAIN
    file: scripts/greet.js
    params:
      - name: name
        type: string
        description: The person to greet.
        required: true
```

| Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `name` | `String` | ja | Parametername — der Key, den der LLM übergibt und den das Script aus `args` liest |
| `type` | `String` | ja | JSON-Schema-Primitive: `string`, `number`, `integer`, `boolean`, `object`, `array` |
| `description` | `String` | nein | Für den LLM sichtbare Beschreibung |
| `required` | `Boolean` | nein (Default `false`) | Ob der LLM den Parameter liefern muss |

`SkillScriptTool.paramsSchema()` rendert die Deklaration in das JSON-Schema des virtuellen Tools: pro Eintrag eine `properties`-Property mit `type` (+ `description`), `required`-Parameter landen im `required`-Array. `additionalProperties` bleibt `true` — Scripts dürfen weiterhin undeklarierte optionale Args lesen. Ohne `params`-Block bleibt das Tool **free-form** (leeres `properties`, `additionalProperties: true`) — das Script macht dann seine eigenen Shape-Checks. Der Nutzen der Deklaration: auch schwächere Modelle bekommen eine explizite, getypte Parameterliste statt nur die Prosa im Skill-Body — sonst rufen sie das Tool mit leeren Args auf und das Script fällt auf seine Literal-Defaults zurück.

---

## 14. Sichtbarkeit & Administration

| Scope | Wer kann lesen | Wer kann schreiben |
|---|---|---|
| `RESOURCE` | alle | nur Code-Commit (Resource-File unter `vance-defaults/_vance/skills/`) |
| `VANCE` | alle Tenant-User | Tenant-Admin via Document-Editor im `_tenant`-Project |
| `PROJECT` | alle Project-Member | Project-Admin via Document-Editor im jeweiligen Project |
| `USER` | nur der Owner | nur der Owner via Document-Editor im `_user_<login>`-Project |

Authorisierung kommt aus dem Document-ACL-Modell — der Document-Editor entscheidet, wer auf welches Project schreibend zugreift, und damit indirekt, wer Skills auf welcher Cascade-Stufe editieren darf. Ein User-Skill liegt im `_user_<login>`-Project und ist damit definitionsgemäß nur für diesen User schreibbar; ein anderer User hat keinen Zugriff auf das Project.

---

## 15. Offene Punkte

- **Auto-Trigger-Sprache.** Heute Regex + Keyword-Matching. Falls implizite Detection schlecht funktioniert: nachgeschalteter LLM-Call ("welcher Skill passt?") als zweite Stufe — separate Spec.
- **Skill-Marketplace.** Sharing zwischen Tenants ist v1 nicht vorgesehen. Wenn doch: extra Scope `PUBLIC` mit eigenem Sync-Mechanismus.
- **Versionierung.** Heute manuelle `version`-Strings, keine Migration. Bei Breaking-Changes muss der User selbst aufräumen.
- **Reference-Doc `ON_DEMAND`.** v1 ist alles `INLINE`. `ON_DEMAND` braucht ein neues Tool `skill_reference_doc(skill, title)` und ändert die Token-Bilanz dynamisch — separat angehen.
- **Recipe-`skills`-Lock-Granularität.** Heute lockt `recipe.locked=true` *alle* Recipe-Skills atomar. Falls feiner gebraucht (einzelne entfernbar): `recipe.skillLocks: [name]` als spätere Erweiterung.
- **Skill-Telemetrie.** Welche Skills wurden wie oft aktiviert (implizit/explizit), mit welchem Erfolg? Brauchen wir, sobald die Liste wächst — separate Spec.
- **Argument-Grammatik.** v1 ist positional (§2b). `k=v` / Flags erst, wenn ein konkreter Bedarf da ist — dann gemeinsam mit der `//`-Command-Surface ([engine-commands](engine-commands.md) §42), nicht als eigener Dialekt.
- **Argument-Formular in der Web-UI.** Die Deklaration (`arguments:`) trägt bereits alles, was ein Formular braucht (Name, Typ, Beschreibung, Pflicht) — der Skill-Picker rendert es noch nicht. Eigene Runde, gleiche Form-Engine wie Wizards/Setting-Forms.
- **`lifecycle`-Namen.** `shot` (Control-Plane/Turn) und `oneShot`/`turn` (Prompt-Plane, 1 Turn) klingen ähnlich bei völlig verschiedener Bedeutung. Rename (`shot` → `macro`) wäre klarer, ist aber in Docs/Tests/Bundles verankert — nur mit Deprecated-Alias und in einem eigenen Schritt.
- **Modelle nutzen die Liste unterschiedlich.** Mit `skill_activate` im Manifest und der Handlungszeile aktiviert `deepseek-v4-pro` (Frankie, `coding`) auf ausdrückliche Bitte zuverlässig, bei passender Aufgabe ohne Hinweis aber nicht von selbst; `default:fast` (Ford, E2E) tut es. Weiteres Prompt-Tuning im Engine-Prompt, falls nötig.
- **Aktivierungsquelle (`activatedBy`).** `skill_clear` (§4e) folgt heute derselben Regel wie die User-Surface: alles außer recipe-bound ist clearbar. Schärfere Grenze wäre eine `activatedBy: user|agent`-Markierung auf `ActiveSkillRefEmbedded`, die den Agenten nur eigene Aktivierungen clearen lässt. Braucht Schema-Change + Migration — nur falls der Agent in der Praxis user-gewollte Skills wegputzt.
