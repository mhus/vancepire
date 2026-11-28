# Completion Guard — engine-übergreifender Judge + Inject

Status: **Phase 1+2+3 gebaut** (2026-08-04) — generischer Kern + Frankie-Wiring + Runtime-Commands
+ Arthur/Eddie-Wiring, grün. Entscheidungen fix: nur B.1, nur Stop-/Yield-Pfad,
Recipe-Block **+** Runtime-Command, **generisch**, Runtime-Override **additiv**.

Ein **Completion Guard** stellt sicher, dass bei einfachen Modellen „am Ende alles erledigt" ist.
*Was* „erledigt" heißt, definiert der User frei — der **Mechanismus** ist generisch: an dem Punkt,
an dem eine Engine eine Arbeitseinheit abschließt und *ausliefern/yielden* würde, läuft ein **Judge**
(LLM-Bewertung); bei Treffer wird ein **fester Prompt** in die eigene Pending-Queue injiziert, sodass
die Engine weiterarbeitet statt zu yielden. Konkretisierung der in
[engine-commands.md](engine-commands.md) §4 zurückgestellten „generischen Post-Turn-Checkliste".

Beispiel (User-konfiguriert):
- **Judge:** „Ist damit eine Entwicklungsaufgabe des Users fertiggestellt worden?"
- **Prompt:** „Wurde auch build gemacht und die Spezifikation aktualisiert?"

## 0. Generisch, nicht Frankie

Das ist **keine** Frankie-Funktion. Derselbe Guard gehört genauso an **Arthur** und **Eddie** (und
künftige Engines). Deshalb:
- **Ein gemeinsamer `CompletionGuardService`** (Judge + Inject + Round-Cap), engine-agnostisch.
- **Generische Verben `guard.*`** (kein `//frankie.*`, **nicht** engine-scoped — jeder Process kann
  einen Guard tragen).
- **Generische Config** (Recipe-Block + Per-Process-Felder auf `ThinkProcessDocument`).
- Pro Engine nur **ein Aufruf** am jeweiligen Yield-Punkt.

Abgegrenzt von B.2 (dynamischer Prompt) und A (Pre-Turn-Input-Reshaping) — beide **weggelassen**
(A dauerhaft als separates Feature, B.2 additiv später).

## 1. Yield-Punkt pro Engine

Der Guard feuert dort, wo eine Engine „fertig" signalisiert und ausliefern würde — **nicht** nach
jedem Turn (zu teuer/laut):

| Engine | Yield-Punkt |
|---|---|
| **Frankie** | die zwei Stop-Pfade (Natural-Stop / Tool-Terminate), direkt neben `maybeSpawn` |
| **Arthur** | nach dem Emittieren der Antwort, bevor der Process nach IDLE geht (await user) |
| **Eddie** | analog Arthur (Reply fertig → yield) |

Jede Engine ruft am Yield-Punkt `guardService.evaluate(process, finalOutput, drainedInbox)`. Ist kein
Guard konfiguriert, ist das ein **No-op** (opt-in, null Kosten).

## 2. Mechanik

### 2.1 Judge
Ein **`LightLlmService.callForJson`**-Call (Single-Shot, kein Spawn, kein Lane-Lock):
- internal Recipe `completion-guard`, Pebble-Template rendert User-Judge-Text + Kontext
  (Original-Task = erste User-Message, finaler Output, ggf. jüngste Tool-Aktivität).
- Schema `{ "fire": boolean, "reason": string }`. `fire=true` ⇒ Guard greift.
- Kosten: **ein** kleiner LLM-Call pro Completion pro Guard (Small-Tier-Alias).

### 2.2 Aktion: fester Prompt in die eigene Pending-Queue
Bei `fire=true`:
1. `ThinkProcessService.appendPending` hängt den festen Prompt als Pending-Message an (markiert
   `meta.kind=guard`, damit UI/History ihn vom echten User-Turn unterscheiden).
2. **Auto-Wakeup** drained die Queue → die Engine bearbeitet den Prompt und läuft erneut auf ihren
   Yield-Punkt. Keine Engine muss ihre IDLE-Logik ändern — IDLE + Pending ⇒ der bestehende
   Auto-Wakeup re-scheduled einen Turn (`runTurnNow` skippt nur PAUSED/SUSPENDED/CLOSED).
3. Beim nächsten Yield urteilt der Judge erneut — bis `fire=false` **oder** Round-Cap.

### 2.3 Loop-Safety
- **`guardRounds` pro Task** (int auf `ThinkProcessDocument`, atomarer `$inc` **vor** der Injektion,
  Muster wie `postCompletionHookRounds`) mit hartem `maxRounds`-Cap.
- **Reentry-Guard:** eine bereits guard-injizierte Message in der Drain-Queue unterdrückt erneutes
  Feuern im direkten Folge-Turn.
- Judge-Fehler (LightLlm exhausted / Parse) ⇒ **fail-open**: Guard überspringen, Yield normal
  zulassen + WARN. Der Guard darf die Engine nie blockieren.

### 2.4 Koexistenz mit `frankie.hook` (nur Frankie)
Beide am Stop. Reihenfolge **Guard zuerst**: feuert der Guard (Self-Continuation), bleibt der Process
aktiv und der Hook-Spawn kommt (noch) nicht. Erst wenn der Guard passt (`fire=false`), läuft der Stop
normal weiter → `maybeSpawn` kann den Post-Completion-Hook auslösen.

## 3. Konfiguration

Zwei Quellen (Muster wie `frankie.hook`, aber **generisch**):

**Recipe-Block `guard:`** — Default beim Spawn, **Liste** von Guards (⇒ „mehrere Judges"):
```yaml
guard:
  - judge: "Ist damit eine Entwicklungsaufgabe fertiggestellt worden?"
    prompt: "Wurde auch build gemacht und die Spezifikation aktualisiert?"
    trigger: stop          # stop | terminate | both (Default stop)
    maxRounds: 2
```

**Runtime-Command `guard.*`** — engine-agnostisch, im laufenden Betrieb installierbar. Da ein Guard
zwei Felder (judge + prompt) hat und die `//`-Grammatik nur *ein* `text`-Argument kennt, wird der
**Runtime-Guard über zwei Setter aufgebaut** (je ein sauberes Textfeld):
- `//guard.judge <text>` — Judge-Query des Runtime-Guards setzen.
- `//guard.prompt <text>` — festen Prompt setzen.
- `//guard.get` — aktuellen Runtime-Guard + Recipe-Guards + Round-Config zeigen.
- `//guard.clear` — Runtime-Guard verwerfen.

Der Runtime-Guard ist **additiv** (ein zusätzlicher Guard neben den Recipe-Guards) und wird erst
scharf, wenn **beide** Felder gesetzt sind. Per-Process persistiert (überlebt Suspend/Resume, gleiche
Durability-Klasse wie der `frankie.hook`-Override). Damit ist das strukturierte-Arg-Problem
(engine-commands §5.4) elegant umgangen — kein Grammatik-Umbau nötig.

## 4. Sichtbarkeit
Der User soll sehen, dass der Guard griff: eine ephemere Notiz (Progress/Activity-Line
„guard fired: <reason>"), nicht als stiller USER-Turn getarnt.

## 5. Datenmodell (generisch auf `ThinkProcessDocument`)
- `guardRounds` (int) — Cap-Counter, atomar `$inc`.
- Runtime-Override-Guard: `guardJudgeOverride` + `guardPromptOverride` (nullable) — oder ein
  eingebettetes `GuardOverride`-Objekt. Entscheidung beim Bau (zwei Felder sind am einfachsten).

## 6. Phasen
1. **Generischer Kern** — ✅ **gebaut**: `CompletionGuardService` (Judge via LightLlm + Inject via
   `appendPending`+`scheduleTurn` + `guardRounds`-Cap + fail-open), Recipe-Block-Parsing
   (`guard:`-Liste in `ResolvedRecipe.guards`), `completion-guard`-Recipe (`engine: jeltz`,
   `internal`), Felder `guardRounds`/`guardJudgeOverride`/`guardPromptOverride`. **Frankie-Wiring**
   an beiden Stop-Pfaden (Guard-first vor `maybeSpawn`).
2. **Runtime-Commands** — ✅ **gebaut**: generisches Verb `guard` (Subcommands
   `judge`/`prompt`/`get`/`clear`, **nicht** engine-scoped) → `//guard judge …` / `//guard prompt …`
   in Foot + Web. Runtime-Guard additiv, scharf erst wenn beide Felder gesetzt.
3. **Arthur + Eddie Wiring** — ✅ **gebaut**: der Guard sitzt jetzt in der gemeinsamen Basis
   `StructuredActionEngine` (nicht doppelt pro Engine). Zwei protected Helper: `runCompletionGuard`
   (Yield-Punkt: Reply erzeugt **und** nicht auf User wartend → `evaluate(..., naturalStop=true)`,
   fail-open, no-op ohne Guard) + `resetGuardBudgetForUserTurn` (Turn-Start). Arthur und Eddie rufen
   beide an ihrem Reply-Emit-/IDLE-Punkt bzw. nach dem Inbox-Drain auf; der Guard-Service bekommt den
   `CompletionGuardService` per Ctor durch beide Engines an `super(...)`.
   **guardRounds-Reset pro User-Task** (Kernproblem langlebiger Chat-Engines, in Phase 1 nur für
   Frankie-Worker = ein Lifetime-Task korrekt): `CompletionGuardService.resetIfUserTurn(process, inbox)`
   setzt den Lifetime-Cap auf 0 zurück, sobald der Drain **echten** User-Input trägt (`fromUser` ≠
   `_guard`-Injektions-Sender) → jede neue User-Anfrage startet die „bist du wirklich fertig?"-
   Verhandlung mit vollem Budget; die guard-eigene Follow-up-Injektion füllt ihr Budget **nicht** nach.
   `ThinkProcessService.resetGuardRounds(id)` (`$set guardRounds=0`).
4. *(später)* **B.2** dynamischer Prompt; **A** Pre-Turn-Reshaper (separates Feature); Sichtbarkeits-
   Notiz „guard fired" ins UI (v1 nur geloggt).

## 7. Anker (Ist-Code)
- Frankie Yield: `vance-brain/.../frankie/FrankieEngine.java` (Natural-Stop ~L514, Terminate ~L565,
  neben `maybeSpawn`).
- Arthur/Eddie Yield: `vance-brain/.../thinkengine/action/StructuredActionEngine.java`
  (`runCompletionGuard` + `resetGuardBudgetForUserTurn`); Aufrufe in `ArthurEngine.runTurnFor`
  (nach `updateDelegationPointer`, vor `return TurnSignal`) und `EddieEngine.runTurnFor` (analog).
- Judge: `vance-brain/.../ai/light/LightLlmService.callForJson` (Recipe + Schema).
- Inject: `ThinkProcessService.appendPending` + Auto-Wakeup (`ProcessEventEmitter.runTurnNow`).
- Durability-Vorbild: `postCompletionHookRounds` / `postCompletionHookGoalOverride`.
- Command-Muster: `de.mhus.vance.brain.command` (Dispatcher/Handler), Runtime-Override wie
  `FrankieHookCommandHandler` — aber generisch, **nicht** engine-scoped.

---

# Redesign v2 — Guard als Skript-Dokument (Umbauplan)

Status: **geplant** (2026-08-05). v1 (oben, Judge + statischer Prompt) bleibt bis zur Migration
lauffähig und wird von v2 abgelöst, **nicht** parallel weitergeführt.

## v2.0 Motivation — warum v1 zu eng ist

v1 ist `LLM-Judge → statischer Prompt`, **beide Enden starr**:
- **Condition:** immer ein subjektiver LLM-Judge (`{fire, reason}`). „Wurde gebaut?" wird *geraten*,
  nicht *geprüft* — ein deterministischer Check (Build grün? Exit-Code 0? Datei da?) ist unmöglich.
- **Action:** einzige Reaktion ist „fester Text in die eigene Queue + weiterlaufen". Der `reason`
  des Judges (das *konkrete* Fehlende) wird weggeworfen; nur der generische Standardsatz geht zurück.
- **Kontext:** Judge sieht nur erste User-Message + finalen Output — Urteilsqualität gedeckelt.
- **Nur binär, first-fire-wins:** keine Sequenz, keine Fächerung, keine „nur einmal fragen"-Logik.

## v2.1 Kernidee — der Guard IST ein Skript

Ein Guard ist ein **JS-Skript-Dokument**, das die Engine an ihrem Yield-Punkt ausführt. Das Skript
*entscheidet imperativ* (LLM-Judge, Doc-Reads, echte Checks via Tools) und *handelt imperativ*
(Prompt injizieren + weiterlaufen, Sub-Task spawnen, benachrichtigen). Judge und Prompt sind dann nur
noch **Code** — keine Config-Felder mehr.

Damit fällt die gesamte v1-„Condition→Action"-Taxonomie weg: sie wird zu Kontrollfluss im Skript.
Deterministische Checks fallen gratis mit rein (`vance.tools.call("work_exec_run", …)`), und Guards
werden **Dokumente** (cascade-resolved, in Cortex editierbar, per Kit teilbar, Tenant/Project-Override)
— „voll in Vance integriert".

**Substrat existiert vollständig** — nichts Neues zu bauen an der Ausführungsschicht:
- `ScriptExecutor.run(ScriptRequest)` (GraalJS) — **synchron**, Wall-Clock-Timeout + Statement-Limit
  + fail-classified Exceptions. Gleiches Latenz-/Fail-Profil wie der v1-Judge (ein blockierender Call
  am Yield-Punkt). **Fresh Context pro Lauf** (wichtig, siehe v2.4).
- `VanceScriptApi` exportiert schon `vance.tools`, `vance.documents`, `vance.llm` (LightLlm),
  `vance.settings`, `vance.secret`, `vance.params`, `vance.process.spawn/notify/progress`.
- `ScriptActionExecutor` ist die Blaupause: Body aus dem Document-Cascade laden (`lookupCascade`),
  Tool-Surface bauen, laufen, Rückgabewert mappen.

## v2.2 Was außerhalb des Skripts bleibt (nicht verhandelbar)

Genau **eine** Sache: die **Loop-Sicherheit**. Ein Skript-Bug darf nicht endlos nachhaken.
- **`guardRounds`-Cap** — **persistent** auf `ThinkProcessDocument` (existiert), atomarer `$inc`,
  harter `maxRounds`-Cap. Muss persistent bleiben: ein Pod-wechselnder Process darf den Zähler nicht
  verlieren und wieder von vorn loopen.
- Der Cap wird über den **cap-aware** `vance.guard.continue(prompt)` erzwungen: der Call zählt
  `guardRounds` hoch und wird nach `maxRounds` zum **No-op** (returnt `false`, das Skript sieht es).

Alles andere (Judgen, Injizieren-Entscheidung, Spawnen, Notify) lebt im Skript.

## v2.3 Warum kein Rückgabe-„Urteil"

Der Yield-Punkt braucht nur *ein Bit*: „läuft noch was, oder darf ich wirklich fertig sein?". Und das
ist bei uns **schon automatisch** — `appendPending` + Auto-Wakeup: hängt das Skript einen Prompt an,
re-scheduled die Engine von selbst einen Turn (`IDLE + Pending ⇒ runTurnNow`). Der einzige Konsument
des Bits ist Frankie (Post-Completion-Hook-Spawn unterdrücken, solange der Guard nachhakt) — ableitbar
aus „hat `guard.continue` gefeuert / ist Pending nach dem Guard nicht leer". Deshalb: **imperativ, kein
Verdict-Objekt.** `CompletionGuardService.evaluate` gibt weiterhin `GuardEvaluation{fired,…}` zurück,
aber `fired` wird aus dem cap-aware `continue`-Call abgeleitet, nicht aus einem Skript-Returnwert.

## v2.4 Die zwei Schleifen (Design-Invariante)

1. **Innerhalb *eines* Skript-Laufs:** beliebig viele Judges + fire-and-forget-Aktionen (inject/spawn/
   notify). Aber **nicht** „injizieren → Engine arbeiten lassen → im selben Lauf bewerten": „Engine
   arbeitet" = ein neuer Engine-Turn, der erst nach Skript-Rückkehr + freier Lane passiert. Der
   Engine-Turn ist die asynchrone Einheit.
2. **„Nachhaken → arbeiten → neu bewerten":** die *re-entrante* Schleife — Skript injiziert → Engine
   macht einen Turn → am nächsten Yield läuft **dasselbe Guard-Skript nochmal** (`guard.round += 1`).
   Genau diese Schleife bremst der Cap.

Beide kombinieren frei. **Konsequenz für den Scratch (v2.6):** weil pro Lauf ein *frischer* Context
gebaut wird, ist jeder Skript-Lauf zustandslos — „schon gefragt" braucht **host-seitigen** Speicher,
der über die re-entranten Läufe hinweg überlebt.

## v2.5 API-Oberfläche `vance.guard.*` (neu in `VanceScriptApi`)

Neuer nested `ScriptGuardApi`, exportiert als `vance.guard`. Nur present, wenn der Lauf ein
Guard-Lauf ist (sonst `null` — trigger-/cortex-Skripte sehen kein `vance.guard`).

**Gebundener Kontext** (read-only Felder, aus dem Process/Yield befüllt):
- `guard.task` — erste User-Message (wie v1 `firstUserInput`).
- `guard.output` — finaler Output der Arbeitseinheit.
- `guard.round` — aktueller `guardRounds`-Stand (0 beim ersten Yield).
- `guard.maxRounds` — der Cap (damit das Skript selbst gaten kann).
- `guard.naturalStop` — `true` Natural-Stop, `false` expliziter Terminate.

**Aktionen:**
- `guard.continueWith(prompt)` → `boolean` — **cap-aware** Inject (`appendPending` Sender `_guard`,
  Präfix `[completion-guard]`) + `scheduleTurn` + `incrementGuardRounds`. Returnt `false`, wenn der
  Cap erreicht ist (dann kein Inject). Setzt intern das „fired"-Bit für `GuardEvaluation`.
  **Name `continueWith`, nicht `continue`** — `continue` ist ein JS-Reserved-Word und lässt sich nicht
  als Java-Methodenname (`@HostAccess.Export`, JS-Membername = Java-Methodenname) exportieren.
- (Sub-Task / Notify / Progress laufen über die **bestehenden** `vance.process.spawn(...)` /
  `vance.process.notify(...)` / `vance.process.progress(...)` — kein neues Rohr.)

**Scratch** (transient, host-backed, siehe v2.6) — je ein `ScriptGuardScratchApi`:
- `guard.loopValues` — pro Process/Loop.
- `guard.sessionValues` — pro Session.

`ScriptGuardScratchApi` (Wrapper-Objekt, **nicht** die rohe Map — Marshalling + Lifetime bleiben in
unserer Hand):
```java
public final class ScriptGuardScratchApi {
    private final Map<String, Object> backing;          // host-seitig, per Process bzw. Session
    @HostAccess.Export public Object get()                   { return snapshot(backing); } // read-only Kopie
    @HostAccess.Export public @Nullable Object get(String k) { return backing.get(k); }
    @HostAccess.Export public void set(String k, Object v)   { backing.put(k, marshal(v)); }
    @HostAccess.Export public boolean has(String k)          { return backing.containsKey(k); }
    @HostAccess.Export public void remove(String k)          { backing.remove(k); }
}
```
- `get()` gibt eine **read-only Kopie**, kein Live-Handle → einziger Schreibpfad ist `set()` → das
  Value-Marshalling (JS→plain-Java, kein dangling `Value` nach `ctx.close()`) sitzt an einer Stelle.
- `set()` marshallt defensiv auf plain Java (die `mapValue`-Logik in `GraaljsScriptExecutor` existiert
  — als statische Helper herausziehen und wiederverwenden).
- `get()`/`get(String)` per GraalJS-Arity-Overload; beide Formen des Users laufen:
  `lv.get('askForTestsDone')` und `lv.get().askForTestsDone`.

## v2.6 Scratch-Store — transient, host-seitig

Im `CompletionGuardService`:
- `Map<String, Map<String,Object>> loopScratch` — key = `processId`.
- `Map<String, Map<String,Object>> sessionScratch` — key = `sessionId`.
- In-memory, **nicht persistent** (deckt sich mit der Signals-Channel-Entscheidung „kein DB-Write für
  transienten Zustand"). Vor jedem Guard-Lauf werden die beiden Maps als `guard.loopValues` /
  `guard.sessionValues` reingebunden; weil es **dasselbe Java-Map-Objekt** über die Läufe ist,
  überleben Mutationen die re-entrante Schleife.

**Reset:**
| Scope | Reset-Punkt |
|---|---|
| `loopScratch[processId]` | Process-Close **und** echter User-Turn (zusammen mit `resetGuardRounds`, in `resetIfUserTurn`) |
| `sessionScratch[sessionId]` | Session-Close |

**Preis (bewusst):** Pod-Wechsel eines Process verliert den Scratch → eine Sorge wird im Extremfall
**einmal** doppelt gefragt. Kein Korrektheitsfehler — der **persistente Cap** deckelt hart. Für einen
gepinnten Frankie-Worker (ein Loop, ein Pod) tritt es ohnehin nicht auf. Klare Trennung:
`guardRounds` = persistenter harter Endlos-Schutz; Scratch = transiente weiche Dedup.

## v2.7 Client-Richtung

Kein generisches `vance.session.send(frame)` (untypisiertes Hack-Loch quer durch die
Envelope-Disziplin). Der Guard nutzt die **bestehenden typisierten Side-Channels**:
- `vance.process.notify(text, severity)` — `NOTIFY`-Kanal (Bell/Beep/Mobile), session-bound, flüchtig.
- `vance.process.progress(text, payload)` — `PROCESS_PROGRESS`, lautlose Status-Zeile.

Richtungs-Unterschied festhalten: Engine-Commands (`//verb`) sind **Client → Engine** (Control-Plane,
nie im Prompt). Der Guard sendet **Engine → Client** über notify/progress — nicht dasselbe Rohr
rückwärts. *(Optional, eigener Punkt:)* ein **typisierter** „guard-note"-Frame auf dem session-Kanal
für eine sichtbare, im Chat verankerte Notiz (die §8-Sichtbarkeit) — ephemeral, klar als Guard
markiert, **kein** getarnter USER-Turn.

## v2.8 Tool-Surface-Default

Ein Guard ist **Aufseher, kein Worker**. Default-Surface: **read + `vance.llm` + `vance.process`
(notify/progress/spawn)** — **kein** write/exec. Volle Power (write/exec) **opt-in** per Skript-Header
(`@allowTools`) bzw. Recipe-Flag. Das Narrowing kann `GraaljsScriptExecutor.narrowAllowedTools` /
`ContextToolsApi.narrowTo` bereits. Rationale: das Skript läuft bei *jeder* Completion — Schreibrechte
by-default sind ein Footgun.

## v2.9 Konfiguration + Migration

**Recipe-Block `guard:` — neue Shape:**
```yaml
guard:
  - script: _vance/guards/dev-done.js   # Document-Cascade-Pfad ODER inline (script: | …)
    trigger: stop                       # stop | terminate | both (Default stop)
    maxRounds: 3
    allowTools: false                   # opt-in volle Surface (Default false = read+llm+process)
```
`GuardConfig` wird umgebaut: `judge`/`prompt` → `scriptPath` (oder inline `scriptBody`), `trigger`,
`maxRounds`, `allowTools`. `GuardTrigger` bleibt.

**Migration ohne Bruch** — der 90%-Fall bleibt config-only, niemand muss JS schreiben:
- Gebündeltes Default-Skript **`_vance/guards/llm-judge.js`**, das die v1-Semantik reproduziert:
  ```js
  if (guard.round >= (vance.params.maxRounds ?? 99)) return;
  const done = await vance.llm.judge(vance.params.judge, guard.output);
  if (!done) vance.guard.continue(vance.params.prompt);
  ```
- Ein Recipe-`guard:`-Eintrag mit den **alten** `judge:`/`prompt:`-Feldern wird beim Parsen auf
  `script: _vance/guards/llm-judge.js` + `params: {judge, prompt}` umgeschrieben. Alte Recipes laufen
  unverändert weiter; drunter liegt überall derselbe Skript-Mechanismus.
- `completion-guard.yaml` (v1-Judge-Recipe) bleibt als LightLlm-Config für `vance.llm.judge(...)`
  bestehen — nur der Aufruf wandert vom Service ins Skript.

**Runtime-Command** — statt der v1-Zwei-Setter (`//guard judge` + `//guard prompt`) ein Feld:
- `//guard script <path>` — Runtime-Guard = ein Skript-Pfad (per-Process persistiert, additiv).
- `//guard get` / `//guard clear` — unverändert.
Die Datenfelder `guardJudgeOverride`/`guardPromptOverride` → `guardScriptOverride` (ein nullable Feld).
Das Struktur-Arg-Problem (zwei Textfelder, ein `text`-Arg) verschwindet.

## v2.10 Service-Umbau `CompletionGuardService`

`evaluate(process, finalOutput, naturalStop)` wird von „Judge-Loop" auf „Skript-Loop":
1. `resolveGuards(process)` → Liste (Recipe-`guard:` + Runtime-Override) — Shape jetzt skriptbasiert.
2. Pro Guard: Trigger-Match + `guardRounds < maxRounds` (harter Vorabschnitt bleibt).
3. Skript-Body laden (`documentService.lookupCascade` für `scriptPath`, sonst inline).
4. `ScriptRequest` bauen: `guard`-Binding (Kontext + `ScriptGuardApi` mit cap-aware `continue`,
   loop/session-Scratch), Tool-Surface (default read+llm+process, opt-in via `allowTools`),
   session-gebundene progress/notification-Emitter, Timeout (Default ~30s, header-übersteuerbar).
5. `scriptExecutor.run(...)` **bounded + fail-open**: Timeout/Parse/Guest-Fehler → Guard überspringen,
   Yield normal zulassen, WARN + Metrik `judge_error` (Name behalten oder `script_error`).
6. Hat der Lauf `guard.continue` erfolgreich gefeuert → `GuardEvaluation.fired(...)` (Frankie
   unterdrückt `maybeSpawn`); sonst `passed()`.
- `resetIfUserTurn` löscht bei echtem User-Input jetzt **beides**: `resetGuardRounds` **und**
  `loopScratch.remove(processId)`.
- Metrik `vance.guard.evaluations{outcome=fired|passed|script_error}`.

## v2.11 Phasen

1. **API + Datenmodell** — ✅ **gebaut** (2026-08-05, `wb build vance` grün, 20 neue Unit-Tests):
   `ScriptGuardApi` + `ScriptGuardScratchApi` (nested in `VanceScriptApi`, `@Nullable guard`-Feld über
   13-arg-Canonical-Constructor); `ScriptValueMarshaller` aus `GraaljsScriptExecutor.mapValue`
   herausgezogen (`toPlainJava` für Return-Werte, `toStorable` für Scratch-Writes mit Deep-Copy);
   `GuardScriptHost`-Callback-Interface (cap-aware `continueWith`); `ThinkProcessDocument.guardScriptOverride`
   (additiv, alte Override-Felder bleiben bis Phase 3); `GuardConfig` als transitionales Superset
   (`scriptPath`/`scriptBody`/`allowTools` + Factories `scriptPath`/`scriptBody`/`legacy`, Validierung
   = genau eine Shape); `RecipeLoader.parseGuards` akzeptiert `script:`/`scriptBody`/`allowTools` neben
   Legacy `judge:`/`prompt:`; Bundled `_vance/guards/llm-judge.js`. **Noch offen für Phase 2:** die
   `judge/prompt`→`llm-judge.js`-Rewrite passiert erst im Service-Umbau; der v1-Service liest weiterhin
   `guard.judge()`/`guard.prompt()`. Kein Guard-Skript wird in Phase 1 ausgeführt (kein Recipe nutzt die
   neue Shape).
2. **Service-Umbau** — ✅ **gebaut** (2026-08-05): `CompletionGuardService.evaluate` läuft jetzt pro
   Guard ein **Skript** über den geteilten `ScriptExecutor` (statt LightLlm-Judge). Pro Guard:
   Body laden (`documentService.lookupCascade` für `scriptPath`, sonst inline `scriptBody`),
   `ScriptGuardApi` bauen (Kontext + `GuardScriptHost` cap-aware `continueWith` + loop/session-Scratch
   via `ScriptGuardScratchApi`), Tool-Surface (`allowTools`), Emitter-Bridges (progress/notify), dann
   `scriptExecutor.run(...)` **bounded (30s) + fail-open**. `GuardEvaluation.fired` wird abgeleitet aus
   „hat `continueWith` injiziert" (kein Skript-Return-Wert). Transiente Scratch-Stores als **bounded
   LRU** (`Collections.synchronizedMap(LinkedHashMap access-order)`, Cap 10 000 processes/sessions,
   in-memory), `resetIfUserTurn` löscht bei echtem User-Turn Rounds **und** loop-Scratch.
   **params-Feld** auf `GuardConfig` ergänzt, damit das bundled `llm-judge.js` per `params:` konfiguriert
   wird (reusable Judge ohne JS-Schreiben). Frankie/Arthur/Eddie-Yield-Aufrufe unverändert (gleiche
   `evaluate`-Signatur). **Tool-Surface-Entscheidung:** default (`allowTools:false`) = Supervisor-Set
   `{process_spawn}` für `vance.tools` + `vance.llm`/`vance.documents`/`vance.process` (nicht tool-gated);
   `allowTools:true` = volle Process-Surface via `ThinkEngineService.newContext(process).tools()`.
   **Bekannte v1-Grenze:** `vance.documents.write` ist auch im Supervisor-Modus erreichbar (nicht
   tool-gated); nur exec/file/beliebige Tools hängen an `allowTools`.
3. **Runtime-Command** — ✅ **gebaut** (2026-08-05): `//guard script <path>` / `get` / `clear`;
   `ThinkProcessService.setGuardScriptOverride`; die alten `guardJudgeOverride`/`guardPromptOverride`
   + Zwei-Setter entfernt (kein Migrations-Ballast — `judge`/`prompt` sind ganz raus).
   **Scratch-Inspektion** (nachgezogen): `//guard status [session] [set <key> <value> | del <key> |
   clear]` liest/schreibt die transienten `loopValues`/`sessionValues` über neue
   `CompletionGuardService`-Accessoren (`loopScratchView`/`sessionScratchView`/`putScratch`/
   `removeScratch`/`clearScratch`); command-gesetzte Werte sind Strings (Skripte nutzen Truthy).
   **Inline-Runtime-Guard** (nachgezogen): `//guard inline <script>` setzt einen inline Skript-Body
   (`guardScriptBodyOverride`, mutually exclusive zu `guardScriptOverride`, atomar über
   `ThinkProcessService.setGuardOverride(path, body)`); `resolveGuards` bevorzugt Body vor Path.
   `clear` löscht beide.
   Generischer cross-script `vance.state`-Store (Scope × Persistenz, subsumiert Guard- + Damogran-
   State) bewusst als **separater Track** offen gelassen.
4. **Migration + Spec** — ✅ **gebaut** (2026-08-05): kein bundled Recipe nutzte `guard:` (nichts zu
   migrieren). Spec `specification/public/completion-guard.md` komplett auf v2 (skript-basiert)
   umgeschrieben; `recipes.md` §6d + Tabellenzeile auf `script`/`scriptBody`/`params`/`allowTools`;
   `script-document-api.md` §7a `vance.guard.*` neu; CLAUDE.md-Referenz-Bullet nachgezogen.
5. **E2E** — ✅ **gebaut** (2026-08-05): `GuardScriptExecutionTest` (vance-brain, 6 Tests) fährt ein
   **echtes Guard-Skript durch den GraalJS-`ScriptExecutor`** mit attached `vance.guard`-Surface —
   beweist ask-once-Dedup über zwei re-entrante Läufe (shared loop-Scratch), cap-aware `continueWith`
   (true unter Cap / false am Cap), `get()`-Whole-Map + dotted-Access, loop/session-Trennung,
   Skript-Fehler → `ScriptExecutionException` (Fail-open-Kontrakt des Service). Bewusst **nicht** die
   volle Brain+Foot-Choreografie: der reale Wert ist das JS-`vance.guard`-Binding (das die Java-Unit-
   Tests nicht abdecken), nicht der Engine-Yield-Turn — Letzterer ist über die
   `CompletionGuardServiceTest`-Mocks + Frankie/Arthur/Eddie-Wiring abgedeckt.

**Gesamtstand: v2 vollständig gebaut** (`wb build vance` grün). Offen nur die geplanten Nice-to-haves
aus v2.12 (inline `scriptBody` breiter genutzt, `guard-note`-Frame für sichtbare Chat-Notiz).

## v2.12 Offene Punkte

- Inline-`scriptBody` vs. nur `scriptPath`: erst nur Pfad (cascade, editierbar), inline additiv.
- `guard-note`-Frame (sichtbare Chat-Notiz) — eigener kleiner Track, nicht Phase-1-blockierend.
- Timeout-Politik: 30s-Default; langer Guard blockiert die Lane → Doku-Hinweis „lange Verifikation via
  `vance.process.spawn`, nicht via langem Guard-Timeout".
