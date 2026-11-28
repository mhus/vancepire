# Skill-Ausführung im frisch gespawnten Worker (`run.target: spawn`)

> **Status:** Implementiert (2026-08-10), `./wb build` grün. Phasen A–D umgesetzt.
> **Betrifft:** ausschließlich `vance-brain/.../skill/` (`SkillRun`, `SkillSpawnRunner`, `SkillSpawnException`, `ResolvedSkill`, `SkillLoader`, `SkillSteerProcessor`) — die Prozess-Schicht blieb unberührt.
> **Doku:** `specification/public/skills.md` §2c (+ Feld-Tabelle §2, Achsen-Hinweis §2a), Manual `_vance/manuals/skill-authoring.md`.
> **Vorgänger:** `planning/archive/skill-arguments-and-shot-prompt.md` (`lifecycle: shot` + `arguments:`), `planning/archive/frankie-post-completion-hook.md` (derselbe Spawn-Pfad, andere Auslösung).

---

## 0. Problem

Ein Skill wirkt heute ausschließlich **im aufrufenden Prozess**: der sticky Body geht in dessen System-Prompt, `action:` und der `shot`-Body werden als User-Message in dessen Pending-Queue gehängt (`SkillSteerProcessor.fireAction`). Der Skill erbt damit zwangsläufig den kompletten laufenden Gesprächskontext.

Für einen Teil der Skills ist das falsch. Ein **Code-Review** soll den Code beurteilen, nicht die Diskussion, die zu ihm geführt hat — die Chat-History des Parents ist dort aktiv schädlich (Anchoring auf die Begründungen des Autors, Kontext-Kosten, Vermischung von Rollen). Dasselbe gilt für jede Zweitmeinung, jeden Verifikationsschritt, jede lange Recherche, die den Haupt-Thread nicht zumüllen soll.

Gewünscht: ein Skill kann deklarieren, dass seine Arbeit in einem **neu gespawnten Worker ohne Kontext-Erbe** stattfindet.

---

## 1. Ist-Stand — was der Spawn-Pfad schon kann

Der Weg `TriggerAction.Recipe` → `ActionExecutorRegistry.execute` → `SpawnActionExecutor` deckt fast alles ab:

| Baustein | Stand | Fundstelle |
|---|---|---|
| Skills am Child vorbelegen | `defaultActiveSkills` + `allowedSkills` gehen aus dem Recipe in `thinkProcessService.create(...)` | `SpawnActionExecutor.java:175` |
| Kontext-Erbe steuerbar | `action.inheritContextLevel()` → Recipe-Param `inheritContext` → Default `chat`; `none` unterdrückt den History-Block | `SpawnActionExecutor.wrapInitialMessage`, `ParentContextSpawnHelper.wrap`, `InheritLevel.None` |
| Erste Message | `initialMessage` wird nach `engine.start` als `USER_CHAT_INPUT` gepusht | `SpawnActionExecutor` |
| Rückweg zum Parent | terminaler Status + letzte Antwort gehen als `ProcessEvent` in die Parent-Inbox | `ParentNotificationListener` (`enrichWithLastReply`) |
| Lane-Disziplin | `SkillSteerProcessor.activate` läuft bereits auf der Prozess-Lane | Klassen-Javadoc `SkillCommandRunner` |
| Präzedenzfall | Frankie spawnt nach Completion das `code-review`-Recipe über exakt diesen Pfad | `FrankiePostCompletionHookHandler.java:150-170` |

**Was fehlt**, ist nur die Verbindung: `SkillSteerProcessor` kennt den Spawn-Pfad nicht, und ein Skill kann sich nicht an einen Child heften, ohne dass ein Recipe ihn namentlich in `defaultActiveSkills` führt.

### 1.1. Der Weg, der heute schon ginge

Ein Recipe `foo` mit `defaultActiveSkills: [foo]` + `params.inheritContext: none`, dazu ein `shot`-Skill, dessen `action:` das Modell zu `process_spawn(recipe="foo", …)` auffordert. Das funktioniert, hat aber zwei Mängel: der Spawn ist **LLM-vermittelt** (das Modell muss den Tool-Call machen und die Parameter richtig treffen), und der Turn, der ihn auslöst, läuft weiterhin im vollen Parent-Kontext. Genau das soll weg.

### 1.2. Der manuelle Zweischritt in foot

`/process-create <recipe> [name]` setzt den neuen Prozess sofort aktiv (`ProcessCreateCommand.java:62`), und `/skill` wirkt auf den aktiven Prozess (`SkillCommandHelper.requireActiveProcess`). Ein Bediener kann das Zielbild also heute von Hand nachstellen:

```
/process-create code-review review-1
/skill code-review src/main/java
```

Zwei Unterschiede, die bleiben:

- **Kein Parent.** `ProcessCreateHandler` übergibt `parentProcessId = null` (`ProcessCreateHandler.java:119`) — der Prozess ist ein Geschwister in der Session, kein Child. Kontext-Erbe entsteht dadurch gar nicht erst, aber es gibt auch **keinen Rückweg**: der `ParentNotificationListener` hat niemanden zu benachrichtigen, das Ergebnis landet in keiner Inbox.
- **Skills nur aus dem Recipe.** `ProcessCreateRequest` hat kein `skills`-Feld; der Handler liest ausschließlich `applied.defaultActiveSkills()` / `applied.allowedSkills()` (`ProcessCreateHandler.java:127-129`). Der Zweischritt ist deshalb notwendig — im ersten Schritt lässt sich der Skill nicht mitgeben.

Für diesen Track zählt daraus nur eins: der parentlose Client-Pfad taugt **nicht** als Vorbild für den Skill-Spawn, weil das Ergebnis nirgends ankommt. Der Skill-Spawn muss über den parented Pfad laufen (`SpawnActionExecutor`, wie `process_spawn` ihn fährt). Ob `/process-create` zusätzlich Skills und eine optionale Parent-Bindung bekommt, ist eine **Client-Komfort-Frage** und gehört nicht hierher — siehe §7.

---

## 2. Entscheidungen

### 2.1. Eigene Achse `run.target`, kein `lifecycle: spawn`

`lifecycle` beschreibt die **Lebensdauer** einer Aktivierung (`sticky` = bis `clear`, `shot` = gar nicht). Wo der Skill ausgeführt wird, ist eine **zweite, orthogonale Frage** — genauso wie `oneShot`/`--once` schon eine dritte Achse ist. Ein `lifecycle: spawn` würde diese drei Begriffe endgültig vermischen (`shot` vs. `oneShot` ist bereits eine dokumentierte Verwechslungsquelle, siehe skills.md §2a).

Neuer Frontmatter-Block:

```yaml
run:
  target: spawn          # inline (default) | spawn
  recipe: code-review    # Engine-Bahn des Childs (Pflicht bei target: spawn)
  inherit: none          # Default bei spawn; sonst wie Recipe-Param inheritContext
```

`target: inline` ist das heutige Verhalten und bleibt Default — kein bestehender Skill ändert sich.

### 2.2. Im Parent nichts, im Child sticky

Bei `target: spawn` gilt:

| | Parent | Child |
|---|---|---|
| `activeSkills`-Eintrag | **nein** (wie `shot`) | **ja, sticky** |
| Body (`promptExtension`) | nicht injiziert | System-Prompt jedes Turns |
| `tools:` / `manualPaths:` | nicht gemerged | gemerged (weil dort sticky) |
| Turn-Prompt (`action:`) | nicht in die eigene Queue | → `goal` des Childs + erste Message in dessen Pending-Queue (§2.3) |
| `deactivate:` | nie | beim Close des Childs (normaler Skill-Lifecycle) |

Das ist bewusst **nicht** „`shot`-Body als Turn-Prompt, nur woanders": ein Review-Worker braucht seine Methodik über mehrere Turns, also gehört der Body dort in den System-Prompt. Konsequenz: bei `target: spawn` ist `action:` das Kick-off, der Body die Methodik — dieselbe Rollenteilung wie bei einem großen sticky Skill.

`lifecycle:` bleibt für einen Spawn-Skill dennoch lesbar: `sticky` (Default) heißt „im Child sticky", `shot` wäre widersprüchlich → **Parse-Fehler**, nicht WARN (anders als der Trigger-Fall unten, weil hier keine sinnvolle Interpretation existiert).

### 2.3. Der Skill heftet sich selbst an den Child — kein Eingriff in die Prozess-Schicht

Naheliegend wäre ein neues Feld `skills` an `TriggerAction.Recipe`, das `SpawnActionExecutor` mit `defaultActiveSkills` unioniert. Das ist ein Eingriff in die Prozess-Schicht (Record in `vance-api`, Executor, ~8 Call-Sites) — für ein Skill-Feature zu viel fremde Fläche. **Verworfen.**

Es geht ohne, weil die Skill-Schicht bereits alles hat: `SkillSteerProcessor.activate(...)` und `fireAction(...)` nehmen **ein beliebiges** `ThinkProcessDocument` entgegen — sie sind nirgends an „den eigenen Prozess" gebunden. Ablauf bei `target: spawn`, vollständig innerhalb `brain/skill/`:

1. `TriggerAction.Recipe` bauen — **ohne** `initialMessage`. Unverändertes API; der Executor legt den Child an und startet die Engine (ein Start ohne Message fährt keinen Turn).
2. Child-Id aus `ActionResult.output().get("processId")` (`SpawnActionExecutor.java:319`).
3. Auf der **Child-Lane** (`laneScheduler.submit(childId, …)` — etabliertes Muster, vgl. `ZaphodEngine.java:796`, `AgentTaskExecutor.java:148`) das reguläre `activate(child, skillName, oneShot=false, runAction=true, rawArgs, senderUserId)` aufrufen.

Schritt 3 erledigt den Rest von selbst: sticky-Registrierung inklusive `tools:`/`manualPaths:`, `activate:`-Commands auf der Child-Lane, und `fireAction` hängt den gerenderten Turn-Prompt als `USER_CHAT_INPUT` in die Child-Queue plus `scheduleTurn`.

Was dabei gratis abfällt:

- **`allowedSkills`-Whitelist** des Host-Recipes prüft `activate` bereits (`SkillNotAllowedByRecipeException`) — keine zweite Enforcement-Stelle.
- **Kein Recipe-Zwang**: das Host-Recipe muss den Skill nicht kennen, die Kopplung zeigt in die richtige Richtung.
- **Argumente im Child-Body**: weil regulär aktiviert wird, landen die `args` auf dem `ActiveSkillRefEmbedded` des Childs und der sticky Body rendert sie **jeden Turn** — die unter §2.8 beschriebene Grenze entfällt ersatzlos.

Preis: der Child wird in zwei Schritten fertig (Spawn, dann Skill+Turn auf seiner Lane) statt in einem. Da der Executor ohne `initialMessage` keinen Turn auslöst, gibt es dazwischen nichts, was rennen könnte.

### 2.4. `inherit: none` als Default — und was „none" wirklich heißt

`InheritLevel.None` unterdrückt den `## Parent context`-Block. `ParentContextSpawnHelper` hängt stattdessen einen Footer an, der den Parent benennt und `process_history_text(name=…)` zeigt. Das bleibt so: der Worker startet ohne Kontext, kann aber gezielt nachziehen, wenn er ihn wirklich braucht. Ein harter „isolated"-Level ohne Footer ist v2 (§7).

**Wichtige Grenze, die dokumentiert werden muss:** „erbt keinen Kontext" betrifft die **Chat-History**. Der Child sitzt in derselben Session, die **Memory-/RAG-Kaskade** filtert also weiterhin entlang Session → Projekt. Für ein Code-Review ist genau das gewollt (Projektwissen ja, Gesprächsverlauf nein). Wer echte Clean-Room-Isolation braucht, braucht eine eigene Session — siehe §7.

### 2.5. Asynchron, kein `wait`

Der Child läuft async; sein Ergebnis kommt über den normalen `ParentNotificationListener` als `ProcessEvent` in die Parent-Inbox, die letzte Assistant-Antwort inklusive. Der Nutzer sieht den Worker als Sub-Prozess der Session.

`wait: true` (wie `process_spawn` es kennt) ist **nicht** v1: die Skill-Aktivierung läuft auf der Parent-Lane, ein synchrones Warten würde sie für die Dauer des Reviews blockieren.

### 2.6. Nur der explizite Pfad spawnt

`SkillTriggerMatcher` aktiviert Skills **mitten in einem laufenden Turn** (`runAction=false`, weil der Turn die Arbeit ohnehin abdeckt). Ein Auto-Trigger, der ungefragt einen Worker startet, wäre teuer und überraschend.

**Entscheidung:** `target: spawn` greift nur auf dem expliziten Pfad (`/skill <name>`, `ProcessSkillRequest`). Auf dem Trigger-Pfad ist der Skill ein No-op → WARN beim Parse, wenn `triggers:` und `target: spawn` zusammen auftreten (analog zum bestehenden `shot`-WARN in `SkillLoader.java:327`).

### 2.7. Loop-Schutz

Im Child kommt der Skill über `defaultActiveSkills`/`skills` in `thinkProcessService.create(...)` — nicht über `SkillSteerProcessor.activate()`. Der Spawn-Zweig wird dort also nicht erneut durchlaufen, ein direkter Selbst-Spawn ist strukturell ausgeschlossen. Zu verifizieren (und ggf. nachzuziehen) sind zwei indirekte Wege:

1. Ein Spawn-Skill, dessen Recipe einen `postCompletionHook` trägt, der wieder auf dem Spawn-Skill landet. Frankie verweigert bereits transitive Hooks (`hookRecipe.postCompletionHook() != null` → refuse); analog prüfen.
2. Ein Child, der `/skill`-äquivalent über ein Tool denselben Skill explizit aktiviert. Abwehr: `SpawnActionExecutor` markiert den Child (wie `TriggerKind.HOOK` heute `setTriggerSource`), und der Spawn-Zweig verweigert, wenn der Skill im aktuellen Prozess bereits aktiv ist.

### 2.7a. Child-Name: Index pro Skill, und die Soft-Success-Falle

Prozessnamen sind eindeutig **pro Session**. Ein Child-Name direkt aus dem Skill-Namen (`code-review`) kollidiert deshalb beim zweiten Aufruf in derselben Session — und Kollision ist hier kein Fehler: `SpawnActionExecutor.buildAlreadyExistsSoftSuccess` liefert `ActionResult.success` mit `status: "already_exists"` (bewusst idempotent, für die LLM-Aufrufer). Der Output trägt dann `existingProcessId`, aber **kein** `processId` — genau das Feld, aus dem §2.3 Schritt 2 die Child-Id zieht. Ein naiver Zweig bekäme `null`, übersprünge die Aktivierung still und sähe von außen wie Erfolg aus.

Entscheidung, zweiteilig:

1. **Name = `<skill>-<n>`**, `n` = kleinster freier Index, ermittelt über `thinkProcessService.findBySession(...)` und Präfix-Vergleich. Geschlossene Prozesse zählen mit, die Indizes wachsen also monoton — `code-review-1`, `code-review-2` bleiben als lesbare Historie in der Session stehen.
2. **`status == "already_exists"` wird explizit behandelt**, nicht als Erfolg durchgewinkt: Index erhöhen und erneut versuchen (begrenzt, z.B. 5 Versuche), danach Fehler an den Aufrufer. Das deckt auch den Race zweier Prozesse, die in derselben Session gleichzeitig denselben Skill spawnen — die Aktivierung ist nur auf der jeweiligen Parent-Lane serialisiert, nicht session-weit.

Kein neues persistiertes Feld nötig (Frankie zählt für seinen Hook eine Runde auf dem Prozess mit, `postCompletionHookRounds`; hier reicht der Blick auf die bestehenden Namen).

### 2.8. Argumente — durch §2.3 erledigt

`arguments:` bindet in den Render-Kontext des Turn-Prompts (`SkillSteerProcessor.renderContext`). Weil der Skill im Child über den **regulären** `activate`-Pfad landet, gilt dort alles unverändert: `args` liegen als Roh-String auf `ActiveSkillRefEmbedded`, der Turn-Prompt wird einmal damit gerendert, und der sticky Body pro Turn neu. Kein Sonderfall, keine Grenze.

(Wäre der Weg über eine Namensliste am Spawn gegangen, hätten die `args` dort keinen Träger gehabt — ein weiterer Grund für §2.3.)

---

## 3. Frontmatter-Schema

| Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `run.target` | `inline \| spawn` | nein (Default `inline`) | Wo der Skill wirkt |
| `run.recipe` | `String` | ja bei `target: spawn` | Recipe des Childs. Unbekannter Name → Parse-Fehler beim Load (nicht erst beim Aufruf) |
| `run.inherit` | `String` | nein (Default `none` bei spawn) | Wie `inheritContext`, wird als `TriggerAction.Recipe.inheritContextLevel` durchgereicht |

Validierung im `SkillLoader`:

- `target: spawn` ohne `run.recipe` → Fehler.
- `target: spawn` ohne `action:` → Fehler. Ohne Turn-Prompt bekäme der Worker keinen Auftrag und würde nach dem Start idlen; der Body ist bei Spawn-Skills System-Prompt, kein Auftrag (§2.2).
- `target: spawn` + `lifecycle: shot` → Fehler (§2.2).
- `target: spawn` + `triggers:` → WARN (§2.6).
- `run:`-Block bei `target: inline` mit gesetztem `recipe`/`inherit` → WARN (wirkungslos).

---

## 4. Phasen

| Phase | Inhalt | Module |
|---|---|---|
| **A** | `run:`-Block im Schema: `ResolvedSkill.Run`, `SkillLoader.parseRun` + Validierungen aus §3 | brain |
| **B** | Spawn-Zweig in `SkillSteerProcessor.activate` nach §2.3: `TriggerAction.Recipe` bauen (recipe / processName aus Skill+Zähler / goal / inheritContextLevel, **kein** `initialMessage`) → `actionRegistry.execute` → Child-Id aus dem Output → `laneScheduler.submit(childId, …)` mit dem regulären `activate`; Loop-Guard §2.7 | brain |
| **C** | Tests: Loader-Parse + Validierungen, Steer-Processor (spawnt statt zu injizieren; Parent bleibt skill-frei; Child trägt Skill **und** `args`), `allowedSkills`-Verweigerung am Child; E2E `SkillSpawnTargetE2ETest` (`@Tag("it")`, `ScriptedAiProvider`) über die ganze Kette Skill-Document → Cascade → Spawn → Child-Lane → Turn | brain, qa |
| **D** | Doku: `specification/public/skills.md` §2c + Lifecycle-Tabelle §2a, Manual `_vance/manuals/skill-authoring.md` | docs |

Kein Modul außer `brain/skill/` (plus Tests und Doku) wird angefasst — `vance-api`, `SpawnActionExecutor` und die übrigen Spawn-Call-Sites bleiben unberührt.

---

## 5. Zielbild

```yaml
---
title: Code Review
description: Review the current changes in a fresh worker, without the chat history
version: 2.0.0
tags: [code, review, quality]
arguments: true
run:
  target: spawn
  recipe: code-review
  inherit: none
action: |
  Review the current code changes now. Gather the diff first
  (git status / git diff), then report.
  {% if args.text %}Scope: {{ args.text }}.{% endif %}
---
# Review-Methodik … (landet im System-Prompt des Workers, nicht im Chat)
```

`/skill code-review src/main/java` →

1. Child-Prozess mit Recipe `code-review`, `inheritContext: none`, ohne erste Message — er startet und idlet.
2. Auf der Child-Lane: regulärer `activate` des Skills `code-review` mit `args="src/main/java"` → sticky registriert, `activate:`-Commands laufen, Body ist ab jetzt sein System-Prompt.
3. Derselbe Aufruf rendert das `action:` (mit `args.text`) und hängt es als erste User-Message in die Child-Queue → Turn läuft an.
4. Parent bleibt unverändert — kein aktiver Skill, keine injizierte Message.
5. Worker meldet sein Ergebnis als `ProcessEvent` in der Parent-Inbox zurück; der Chat-Prozess arbeitet die letzte Antwort auf.

**Anmerkung zum gebundelten `code-review`-Recipe:** es ist heute auf den Frankie-Post-Completion-Hook zugeschnitten (`listed: false`, terminiert über `code_review_decide`, erwartet einen Sibling-Worker als Kontext). Als Host für den Skill-Spawn braucht es entweder eine Anpassung (Terminierung auch ohne `code_review_decide`) oder ein eigenes, chat-facing Review-Recipe. Das ist beim Umsetzen von Phase C zu entscheiden, nicht vorher.

---

## 6. Offene Fragen

- **Recipe-Wahl durch den Skill vs. durch den Aufrufer.** v1 fixiert das Recipe im Frontmatter. Ein `/skill code-review --recipe X` wäre denkbar, aber ohne konkreten Bedarf nicht bauen.

**Bewusst so akzeptiert (nicht weiter zu klären):**

- **Sichtbarkeit im Chat** — der Worker ist als Prozess der Session sichtbar, sein Ergebnis kommt über die Parent-Inbox. Keine zusätzliche Assistant-Message im Chat.
- **Ergebnis-Umfang** — die letzte Antwort des Workers reicht (das trägt der `ProcessEvent`). Der Skill-Body soll den Worker anhalten, sein Ergebnis vollständig dort zu formulieren; `process_history_text` bleibt Notausgang für den Parent.
- **Host-Recipe für `code-review`** (§5) — wird später separat angegangen.

---

## 7. Bewusst nicht in v1

- **Eigene Session für den Child** (echte Clean-Room-Isolation inkl. Memory-Kaskade). Der Pfad existiert (`cross_process_create`/Trillian), aber dann verliert der Nutzer die Sichtbarkeit im laufenden Chat und der Rückweg über die Parent-Inbox wird cross-session. Eigene Runde.
- **`InheritLevel.Isolated`** — `none` plus Unterdrückung des `process_history_text`-Footers. Erst bauen, wenn ein Fall zeigt, dass der Footer schadet.
- **`wait: true`** (§2.5).
- **Spawn auf dem Auto-Trigger-Pfad** (§2.6).
- **Argument-Durchreichung in den Child-Body** (§2.8).
- **`run.target` für Recipes** (ein Recipe, das sich selbst in einen Sub-Prozess auslagert) — andere Achse, kein Bedarf.
- **Client-Komfort am Erzeugungspfad** — `/process-create … --skill <name>` (macht den Zweischritt aus §1.2 zum Einschritt) und eine optionale Parent-Bindung (`--sub`), damit auch ein vom Terminal erzeugter Prozess zurückmeldet. Nützlich, aber unabhängig von diesem Track; hängt zudem an einer offenen Naming-Frage (`create` an der Oberfläche vs. `spawn` im LLM-Tool und in der Java-Schicht). Eigener Eintrag, wenn es soweit ist.
