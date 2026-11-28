# Skill-Arguments + `lifecycle: shot` als Prompt-Macro

> **Status:** Implementiert (2026-08-06). Spec nachgezogen in `specification/public/skills.md` §2a/§2b/§5/§6, Autoren-Manual unter `_vance/manuals/skill-authoring.md`.
> **Betrifft:** `vance-brain/.../skill/`, `vance-api/.../skills/`, `vance-shared/.../skill/`, `vance-foot/.../command/`, `client/packages/vance-face/src/chat/`.
> **Doku:** `specification/public/skills.md` (§2a, §2b, §5, §6) + Manual `_vance/manuals/skill-authoring.md`.

Ziel: ein Skill soll als **Prompt-Macro mit Argumenten** aufrufbar sein —

```
/skill code-review src/main/java   →  Body wird gerendert, einmal gefeuert, Skill bleibt nicht aktiv
```

---

## 1. Ausgangslage (Ist-Stand im Code)

| Baustein | Stand |
|---|---|
| `lifecycle: sticky` (Default) | Body wird pro Turn in den System-Prompt injiziert, bis `/skill clear` |
| `lifecycle: shot` | feuert `activate:`-Commands **einmal**, registriert sich nie, **Body wird komplett ignoriert** |
| `oneShot` (`--once`) | Per-Aufruf-Flag: Body für genau einen Turn, danach Auto-Clear |
| `action:` | optionaler Initial-Prompt → Pending-Queue + `scheduleTurn` (`SkillSteerProcessor.fireAction`), **ungerendert** (kein Pebble) |
| Argumente | `/skill <name> args…` — Foot schickt den Rest als **separate** `PROCESS_STEER`-Message; die Web-UI **verwirft** ihn stillschweigend (`ChatApp.onSkillCommandFromComposer` liest nur `--once`). `ProcessSkillRequest` hat kein `args`-Feld |
| Prompt-Komposition | `SkillPromptComposer` wird **nur** von `Ford` und `FrankieEngine` gerufen |

### 1.1. Vorgefundener Defekt (Voraussetzung, nicht Nice-to-have)

`StructuredActionEngine` (Basis von **Arthur** und **Eddie**) ruft `SkillTriggerMatcher` und drained One-Shots — komponiert aber **weder Skill-Body noch Skill-Tools noch Skill-`manualPaths`**. In der Default-Chat-Engine ist ein aktiver Skill damit wirkungslos: `/skill code-review` feuert `action:`, aber der Body (die Review-Methodik) erreicht das Modell nie. Der gebundelte `code-review`-Skill verweist in seiner `action:` wörtlich auf „*as described in your instructions*" — auf einen Text, der nie ankommt.

Ohne diesen Fix wäre alles Folgende in Arthur nicht beobachtbar. Deshalb Phase A.

---

## 2. Naming: `shot` vs. `oneShot`

Die beiden Begriffe liegen auf **verschiedenen Achsen** und unterscheiden sich um einen Buchstaben — das ist die eigentliche Verwirrungsquelle:

| | in `activeSkills`? | Body | `activate:` | `deactivate:` | Achse |
|---|---|---|---|---|---|
| `shot` (`lifecycle:`) | nie | **heute: nie** | einmal | nie | Control-Plane |
| `oneShot` (`--once`) | ja, 1 Turn | 1 Turn im System-Prompt | einmal | beim Auto-Clear | Prompt-Plane |

**Entscheidung:** Namen bleiben (`shot` / `--once`), aber `shot` wird **erweitert**: ein `shot`-Skill mit Body ist ein **Prompt-Macro**. Kein Rename (`macro`), weil `shot` bereits in Docs, Tests und im gebundelten Umfeld verankert ist und die Erweiterung die bestehende Semantik nicht bricht — ein `shot`-Skill mit leerem Body (`code-guard`) verhält sich unverändert.

---

## 3. Entscheidungen

### 3.1. `lifecycle: shot` — Body ist der Turn

Ein `shot`-Skill registriert sich nie in `activeSkills`, kann also per Definition keinen System-Prompt-Beitrag leisten. Sein Body ist daher **das, was gefeuert wird**:

```
turnPrompt = action:  (wenn gesetzt)  sonst  body
```

- `activate:`-Commands laufen wie bisher **zuerst** (Control-Plane), dann der Turn.
- Injektion über denselben Pfad wie bisher: `appendPending` + `scheduleTurn`, Sender `_skill` (nie inline — die Aktivierung läuft schon auf der Lane).
- `code-guard` (leerer Body, kein `action:`) bleibt unverändert: nur Commands, kein Turn.
- **Neu gerendert:** der Turn-Prompt läuft durch `PromptTemplateRenderer` (Pebble). Bisher wurde `action:` verbatim injiziert — ohne Rendering gäbe es keine Argumente.

**Render-Kontext eines `shot`-Turn-Prompts:** `PromptContextBuilder.forProcess(process, null)` + `args`. `tier`/`model`/`provider` bleiben **unbesetzt** — zur Aktivierungszeit ist kein Modell aufgelöst. Das ist keine Lücke, sondern passend: ein `shot`-Body ist eine User-Message, kein System-Prompt; Tier-Verzweigung gehört in sticky-Bodies.

**Grenzen, die dokumentiert werden müssen:**
- Ein `shot`-Skill whitelistet **keine** `tools:` (er registriert sich nicht) und trägt **keine** `manualPaths` bei. Wer im Macro zusätzliche Tools braucht: `sticky` + `--once`.
- Der Auto-Trigger-Pfad (`SkillTriggerMatcher`) feuert bewusst **keinen** Turn-Prompt (`runAction=false`, es läuft schon ein Turn). Ein `shot`-Skill mit `triggers:` und ohne `activate:` ist damit auf dem Trigger-Pfad ein No-op → **WARN beim Parse** (`SkillLoader`), fail-open.

### 3.2. Argumente: Pebble, kein `$ARGUMENTS`

Standardlandschaft: Claude Code / Cursor nutzen positionale Textersetzung (`$ARGUMENTS`, `$1`), MCP `prompts/get` und VS-Code-Prompt-Files nutzen ein deklariertes benanntes Schema. Vance hat mit **Pebble** bereits einen Hausstandard (Recipes, Engine-Prompts, Skill-Bodies, Wizards, Setting-Forms, Guards, Damogran) — ein zweiter Dialekt käme nicht in Frage.

**Frontmatter-Feld `arguments:`**, polymorph:

| Form | Bedeutung |
|---|---|
| fehlt | Skill konsumiert keine Argumente → Rest der Zeile wird als normale User-Message injiziert (heutiges Foot-Verhalten, serverseitig) |
| `arguments: true` | Roh-Konsum: `{{ args.text }}` + `{{ args.words }}`, keine benannte Bindung |
| `arguments: [ {name, type, description, required} ]` | typisierte positionale Bindung → `{{ args.<name> }}`, plus `text`/`words` |

Schema pro Eintrag identisch zu den Script-Params (§13.7 der Spec): `name` (Pflicht), `type` (`string`/`number`/`integer`/`boolean`, Default `string`), `description`, `required` (Default `false`).

**Bindungsregel (v1, positional — Shell-Konvention):**
- Tokenisierung des Roh-Strings an Whitespace.
- Deklarierte Argumente binden in Reihenfolge je ein Token; das **letzte** deklarierte Argument vom Typ `string` bindet **greedy** den Rest.
- Fehlt ein Token für `required: true` → `SkillArgumentException` **vor** der Aktivierung (kein stilles Leer-Rendern).
- Optionale Argumente ohne Token bleiben unbesetzt → Pebble-lenient rendert leer.
- Überzählige Tokens sind kein Fehler; sie bleiben über `args.text` / `args.words` erreichbar.
- `k=v`-Parsing ist **nicht** v1 (dieselbe Entscheidung wie `engine-commands.md` §42 für die `//`-Surface).

**Konsum-Regel (die entscheidende Invariante):** genau **eine** Stelle verbraucht den Rest der Zeile.
- `arguments:` deklariert (`true` oder Liste) → Argumente gehen in den Render-Kontext, **keine** zusätzliche User-Message.
- `arguments:` fehlt → Roh-Text wird als User-Message in die Pending-Queue injiziert; `args` ist im Template **nicht** verfügbar.

Damit ist Doppelung ausgeschlossen und nichts geht verloren.

**Injection-Sicherheit:** Argumente gehen als **Daten in den Render-Kontext**, niemals in die Template-*Quelle*. Sonst wäre der `DenyMethodAccessValidator` (recipes §5.2) über eine `/skill`-Zeile umgehbar.

### 3.3. Server besitzt die Args, nicht der Client

Heute entscheidet der Client, was mit dem Rest der Zeile passiert — Foot schickt eine Folge-Message, die Web-UI verwirft ihn. Beides falsch: der Client kann nicht wissen, ob der Skill Argumente deklariert.

**Neu:** Client schickt den Roh-Rest in `ProcessSkillRequest.args` und **keine** Folge-Message. Der Server entscheidet (Konsum-Regel oben) und injiziert im Fallback selbst — mit der Identität des anfragenden Users (`ConnectionContext.getUserId()`), nicht als `_skill`. Nebeneffekt: der stille Arg-Verlust in der Web-UI ist gefixt.

### 3.4. Sticky + Argumente

Für sticky Skills wird der Body **jeden Turn** gerendert — die Argumente müssen also überleben. Sie liegen als Roh-String auf `ActiveSkillRefEmbedded.args` (und `ActiveSkillRefDto.args`); gebunden wird pro Turn frisch gegen die aktuelle Deklaration. Kein Cachen des geparsten Maps: billig, und ein Skill-Edit wirkt sofort.

**Re-Aktivierung** eines schon aktiven Skills mit neuen Argumenten aktualisiert `args` (Parameter-Update) — bisher war Re-Activate reines No-op bis auf das `oneShot`-Flag. `action:` feuert dabei weiterhin **nicht** erneut (unveränderte Regel „nur bei frischer Aktivierung").

---

## 4. Phasen

| Phase | Inhalt | Module |
|---|---|---|
| **A** | Skill-Komposition in `StructuredActionEngine` (Arthur/Eddie): Body + `mergedTools` + `manualPaths`, analog `Ford` | brain |
| **B** | `arguments:`-Schema: `ResolvedSkill.Argument`, `SkillLoader.parseArguments` (polymorph), `SkillArgumentBinder`, `SkillArgumentException` | brain |
| **C** | Args-Transport: `ProcessSkillRequest.args`, `ActiveSkillRefEmbedded.args`, `ActiveSkillRefDto.args`, `SkillSteerProcessor.activate(..., rawArgs, senderUserId)`, Fallback-Injektion, `SkillPromptComposer.compose(..., argsBySkill)` | api, shared, brain |
| **D** | `lifecycle: shot` Body-als-Turn + Pebble-Rendering des Turn-Prompts + Parse-WARN | brain |
| **E** | Clients: Foot (`SkillCommandHelper` — Args statt Folge-Steer), Web (`ChatApp.onSkillCommandFromComposer`) | foot, client |
| **F** | Tests: Loader-Parse, Binder, Composer-Args, Steer-Processor (shot-body / Fallback-Injektion), Foot-Parser | brain, foot |
| **G** | Doku: `specification/public/skills.md` + Manual `_vance/manuals/skill-authoring.md` | docs |

Alle Phasen A–G umgesetzt. Zusätzlich beim Nachziehen der Spec gefixt: Pfad-Drift (`skills/…` → `_vance/skills/…`, das Code-Prefix `SkillLoader.SKILL_PATH_PREFIX`) und der falsche Handler-Name in §6b (`ProcessSteerHandler` → `ProcessSkillHandler`).

---

## 5. Zielbild (so soll ein Macro-Skill aussehen)

```yaml
---
title: Code Review
description: Review the current changes
version: 1.0.0
tags: [code, review]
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

`/skill code-review src/main/java` → `activate:`-Commands (hier keine) → Body gerendert mit `args.scope="src/main/java"` → ein Turn → Skill ist nicht aktiv, nichts aufzuräumen.

---

## 6. Bewusst nicht in v1

- **`k=v`- / Flag-Parsing** für Argumente (positional reicht; konsistent mit der `//`-Command-Surface).
- **`lifecycle`-Rename** (`shot` → `macro`).
- **Deklarierbares `oneShot`** (`lifecycle: once`) — mit Body-als-Turn für `shot` ist der Bedarf gedeckt; ein sticky-Skill für genau einen Turn bleibt das `--once`-Flag.
- **Argument-Formular in der Web-UI** aus der Deklaration (die Daten liegen ab Phase B vor; die UI-Anbindung ist eine eigene Runde).
- **Turn-Prompt auf dem Auto-Trigger-Pfad** — dort läuft schon ein Turn.
