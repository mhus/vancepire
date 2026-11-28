# Hactar Agent-Identity — Phasenmaschine als Mechanik, Agent als Identität

> Status: **IMPLEMENTIERT (Session 2026-10)** — gebaut nach diesem Plan;
> Implementierungs-Beschreibung: `readme/hactar-agent-identity.md`,
> Produkt-Spec: `specification/public/hactar-engine.md` §8 (v2.1). Dieses
> Dokument bleibt Design-Plan und Design-Historie; zwei bewusste
> Umsetzungsdetails weichen von der ursprünglichen Tabelle ab (§3.1:
> Kick-Wakeup; §2: Gruß-Turn).
>
> Codename-Kontext: im H2G2-Universum ist Hactar die Welt, die als Waffe
> diente — hier bleibt der Name, die Engine bekommt eine **Stimme**:
> ein Ford-adaptierter Agent über der bestehenden Phasenmaschine, so wie
> Wowbagger ein Agent über seinem Pool ist. **Die Phasenmaschine bleibt die
> Mechanik, der Agent wird die Identität.**

---

## 0. Auslöser

- User-Auftrag (Session 2026-10): Hactar soll im Chat-Mode wie Wowbagger
  bedienbar sein — *nicht* über einen separaten Wrapper-Agenten, sondern die
  **Identität von Hactar selbst**. Der User (oder ein Parent) sagt:
  - „führ das Script mal aus"
  - „gib das Script mal aus"
  - „passe das Script so an, dass …"
  - mid-run: „wie läuft's?" → Hactar schaut in seine laufende Engine-Instanz
    und gibt Meldung.
- Wichtig ist die Worker-Perspektive: Wird Hactar als Worker gespawnt
  (Parent will ein Script ausführen), ist eine Agenten-Identität nicht zwingend
  nötig — **aber durchaus möglich**: auch dann will der Parent ggf. mid-run
  den Stand haben. Die Identität muss also in beiden Spawn-Formen existieren
  können und darf im ungenutzten Fall **null Kosten** verursachen.
- Explizite User-Entscheidung gegen den zuerst diskutierten Alternativentwurf
  (Recipe über Arthur, Parent-Notification als Weckkanal): *„der Control ist
  kein separater Agent, sondern die Identity von Hactar"* — eine Identität,
  ein Process, mid-run ansprechbar.

## 1. Bestandsaufnahme — was schon da ist

Vor dem Design der Ist-Zustand, sortiert nach „was der Plan gratis kriegt":

| Baustein | Befund |
|---|---|
| `HactarEngine.runTurn` | **Single-Phase-per-Turn-Maschine**: jede Runde genau eine Phase, dann Yield + `scheduleTurn`. Die Phasen sind also bereits turn-entkoppelt — nur EXECUTING blockiert die Lane für die gesamte Skript-Laufzeit. |
| `asyncSteer()` | `true`; Steer → `scheduleTurn`. Aber: eine Steer während EXECUTING landet in der Pending-Queue und wird erst **nach** Phasenende gedrain → mid-run-Meldung heute unmöglich. Das ist der Kernumbau (§4.3). |
| `ExecutingPhase` Progress-Bridges | **`vance.process.progress(...)` und `vance.process.notify(...)` sind bereits implementiert** (ProgressEmitter + NotificationService, `SCRIPT_PROGRESS`-Tag, 500-char-Payload-Trim). Die Spec `hactar-engine.md` §2.3 sagt noch „planned" — **veraltet, bei Gelegenheit fixen**. Die Meldungs-Substanz mid-run existiert also; was fehlt, ist der Agent, der sie liest (§4.5). |
| Terminal-Pfade | `emitFinalReply` (ParentReport, idempotent via `replyEmitted`), `persistTerminalOutcomeToChatHistory`, `ProcessEvent` DONE/FAILED, `closeProcess`. Bleibt für Headless unverändert (§4.1). |
| `GraaljsScriptExecutor` | Watchdog-Single-Thread-Executor, `ctx.close(true)` auf Timeout, `future.cancel(true)` + „Script cancelled"-Pfad existieren → **Stop ist ein kleiner Baustein, kein Umbau** (§4.6). |
| Wowbagger-Blaupause | `WowbaggerEngine` = Ford-Adapt (EngineChatFactory, Streaming, `guardsOnTurnStart`, Status-Block im Prompt, Prompt-Datei `_vance/prompts/wowbagger-prompt.md`), `WowbaggerPoolService` = Mechanik mit `wakeup(process, note)` = **Chat-History-Notiz plus PendingMessage**, Sender `wowbagger-pool` wird im Chat-Log-Append der Engine dedupliziert (sonst stünde jede Meldung doppelt im Transkript). `WowbaggerBaseTool`: role-gated über `requiresEngineRoles(ROLE)`, `primary()`, kein Prak-Beitrag. |
| Zaphod-Präzedenz | Dual-Mode-Engine via Recipe-Flag `sessionMode`: Default BATCH (terminal, spawner-freundlich), SESSION reaktiv — „grüßt und wartet", **re-arm statt close**. |
| Phasen-Signaturen | `LoadingPhase`/`ValidatingPhase` nutzen `ctx` **gar nicht** (Verifikation im Code), `ExecutingPhase` nur für Tool-Scope-Aufbau. Hintergrund-Ausführung braucht also keinen Engine-Context. |

## 2. Zielbild

**Ein Modus-Flag, zwei Spawn-Formen, eine Identität.**

- `engineParams.sessionMode` (bool, Default `false`) steuert die **Reaktivität**
  der Engine — nie das Lauf-Verhalten der Phasen.
- **Spawn mit `scriptRef`** → Auto-Kick der Maschine (Worker-/Scheduler-Kontrakt
  bleibt byte-identisch: LOADING → [VALIDATING] → EXECUTING → DONE, terminal,
  `emitFinalReply` an den Parent). Auch mit `sessionMode=true`: der Kick feuert
  sofort, der Agent dreht nur, wenn jemand ihn anspricht (lazy Identity).
- **Spawn ohne `scriptRef`** (nur sinnvoll mit `sessionMode=true`) → die Engine
  wartet — **Ford-Semantik, kein Gruß-Turn** (Umstellungs-Entscheidung:
  die Spawn-Steer oder die erste User-Message fährt den ersten Turn;
  ein Gruß ohne Adressat wäre nur Kosten). `scriptRef` wird dann per
  `hactar_start`-Tool gesetzt und gestartet.
  ohne Steer verursacht null LLM-Kosten, auch bei `sessionMode=true`. Wowbagger-
  Disziplin sinngemäß: der Agent schuldet nicht jedem Wakeup eine Antwort.
- **Agent = Operator, nie Mechanik, nie Autor.** Der Agent führt keine Phase
  selbst aus (nicht einmal „mal kurz validieren" — der Weg ist `hactar_start`,
  die Maschine läuft bis zum Terminal). Script-Änderungen laufen durch
  **Slart `mode=Update`** (existingScriptRef + Änderungswunsch bzw.
  `failureReason`) — der Agent ist Operateur, Slart bleibt Autor. Der
  v2-Authoring/Executor-Split bleibt intakt.

## 3. Architektur — drei Bauteile

### 3.1 `HactarRunService` (neu) — die Mechanik

Analogon zu `WowbaggerPoolService`, nur dass statt eines dauerhaft rotierenden
Pools **ein Run pro Kick** steht:

- `start(process, scriptRef, paramsOverride)` — baut/konvertiert den State,
  prüft die bekannten `buildInitialState`-Invariants, läuft LOADING →
  [VALIDATING] → EXECUTING in einem Background-Job (ein Job pro Run, keine
  Runner-Ticks — anders als Wowbagger gibt es nichts zu rotieren).
- EXECUTING delegiert wie heute an `ScriptExecutor` (Watchdog-Future bleibt);
  der Completion-Callback macht die Terminal-Transition und feuert das
  Terminal-Wakeup.
- Per-Run-`Handle` (in-Memory, `handle`-Lock, wie Wowbagger): `running`,
  `stopRequested`, `runStartedAtMs`, **Progress-Ring** (letzte N
  `vance.process.progress`-Notizen, capped, in-Memory — die Pending-Message
  bleibt der Weckkanal, der Ring ist nur Lese-Substanz für die Meldung). Der
  Ring wird aus der **bestehenden ExecutingPhase-Progress-Bridge** befüllt
  und damit in **beiden** Modi gefüllt (F3) — der Headless-Pfad wird dafür
  nicht durch den RunService geleitet, er bleibt byte-identisch. Persistiert
  wird wie heute auf Terminal-Transitions — der Ring selbst nie
  (kein DB-Churn pro Progress-Ping).
- **Wakeup-Mechanik wörtlich aus Wowbagger übernommen**: Chat-History-Notiz
  plus PendingMessage mit festem Sender `hactar-run`; die Engine dedupliziert
  das Chat-Log-Append für diesen Sender, weil die Notiz schon die History-Kopie
  ist.
- **Terminal-Verhalten folgt der Spawn-Form** (F1, entschieden Session 2026-10):
  Chat-Form (ohne `scriptRef` gespawnt) → **re-arm statt close** — der
  Identity-Chat bleibt bestehen wie Ford; DONE/FAILED betreffen den *Run*,
  der Process schließt nur via User-Stop/Session-Close. Worker-Form (mit
  `scriptRef` gespawnt, auch bei `sessionMode=true`) → **`closeProcess` wie
  heute** — der Process endet mit dem Script; die Identität ist dort eine
  mid-run-Steer-Luxus, kein Daseinszweck. Session-/Process-Close während
  eines laufenden Runs: `engine.stop` → Cancel des Runs + Close.

Wakeups auf die eigene Lane:

| Übergang | Wakeup-Text-Kern |
|---|---|
| Kick | `run started — <scriptRef> (validateBeforeRun=…)` — **nur History-Notiz, kein Pending** (Umstellungs-Entscheidung: der Kicker weiß es schon, und ein Pending würde im Worker-Form direkt nach dem Auto-Kick einen Agenten-Turn feuern, den niemand bestellt hat) |
| LOADING → FAILED | `validation rejected: <erste Issues> — decide: Slart mode=Update or another script` |
| VALIDATING → FAILED | `deep-validate rejected: <Issues>` |
| EXECUTING → DONE | `run finished — <duration>ms, return value: …` |
| EXECUTING → FAILED | `run failed (<errorClass>): <error> — decide: Slart mode=Update with failureReason` |

Kein Heartbeat-/Progress-Wakeup-Timer in v1: Wowbagger braucht ihn, weil ein
Bulk-Run Stunden still sein kann. Ein Hactar-Script, das still läuft, hat
eigenen Fortschritt über `vance.process.progress` (erscheint im Ring); wer
aus der Stille den Stand will, **steert** — das ist hier der natürliche Pfad.

### 3.2 `HactarEngine` — wird die Identität (Session-Mode)

Ford-Adapt nach `WowbaggerEngine`-Blaupause:

- `runTurn`: Pending drain; pro Batch ein Agenten-Turn (EngineChatFactory,
  Streaming, `guardsOnTurnStart`, LlmCallTracker — wie Wowbagger, inklusive
  Skill-Maschinerie-Verzicht).
- **Status ist Teil des Prompts** (Wowbagger-Muster, kein Tool-Call nötig):
  Phase/Run-Zustand, scriptRef, Laufzeit, Progress-Ring-Tail, letztes
  Ergebnis/Fehler mit `errorClass`, `validateBeforeRun`, Timeout.
- Prompt-Datei: `_vance/prompts/hactar-prompt.md` (Recipe-Overridable via
  `promptDocument`-Param wie Wowbagger). Inhalt: Operator-Rolle, die
  Start/Stop/Meldungs-Verben, die **Slart-Update-Regel** (F4: Autor ist Slart,
  der Agent spawned Slart per normalem `process_spawn` mit **aktuellem
  Script-Body + User-Anfrage** als Input, Result = neues Script im Dokument —
  er editiert den Body nie selbst), und die Lese-Disziplin für Meldungs-Turns
  (read-only über den laufenden Run).
- `ROLE = "hactar"` auf der Engine; `allowedTools()` bleibt leer für Headless,
  im Session-Mode lebt die `hactar_*`-Familie im Pool (nächster Abschnitt).

### 3.3 Tools — Steuer-Verben, keine Mechanik

| Tool | Wirkung |
|---|---|
| `hactar_start` | Kick: `scriptRef` (setzt ihn im State, falls noch leer) + optional Params-Overrides (`validateBeforeRun`, `timeout`, `scriptParams`, `scriptAllowedTools`). **Voraussetzung: kein laufender Run** (F2, entschieden Session 2026-10) — erst `hactar_stop`, dann neuer Start; nach Terminal ist ein Neustart frei möglich, inkl. `scriptRef`-Wechsel (Operator-Chat über mehrere Scripts). **Bewusst `start` statt `run`: das existierende `hactar_run`-Tool (spawn-Verb, general pool) bleibt unverändert** — Namenskollision innerhalb der Rolle wäre sonst unvermeidlich, da ein Session-Process beide sieht. |
| `hactar_stop` | `stopRequested` auf den Handle → Watchdog-`cancel(true)` → FAILED mit `errorClass=INTERRUPTED`, `failureReason="stopped by request"`. Partielle Side-Effects des gekillten Scripts sind möglich (wie beim Timeout) — im Wakeup benennen, nicht verstecken. |
| Status | Kein Tool — Status-Block im Prompt. `hactar_start`-Antwort enthält die Kick-Bestätigung. |

Role-gated über `requiresEngineRoles("hactar")` + `primary()` (WowbaggerBaseTool-
Muster) — die Familie ist anderen Engines damit unsichtbar.

## 4. Umstellungs- und Kompatibilitätsentscheidungen

### 4.1 Headless bleibt byte-identisch

`sessionMode=false` (Default) läuft den **bestehenden synchronen runTurn-Pfad
unverändert** weiter: alle vier bestehenden Recipes (`hactar`, `hactar-run`,
`slart-and-run`, Scheduler) und ihre Aufrufer (Slart-self-execute, Cortex,
Scheduler, `hactar_run`-Tool) sehen null Verhaltensänderung. Der Session-Mode
ist eine **zweite, parallele Codebahn in derselben Engine** (Zaphod-Struktur),
geteilt sind: Phasen, `HactarService`, `HactarState`, Parent-Report.

### 4.2 `scriptRef` wird konditional optional

Heute wirft `buildInitialState` bei fehlendem `scriptRef`. Neu: Pflicht nur
bei `sessionMode=false`; im Session-Mode darf er fehlen (Chat: Agent wird
per `hactar_start` nachreichen). `buildInitialState` bleibt fail-closed für
den Headless-Pfad.

### 4.3 EXECUTING async — der Kernumbau

Nur im Session-Mode: `HactarRunService` führt die Phasen im Background-Job;
die Engine-Lane ist ab dem Kick frei (IDLE). Eine mid-run-Steer wacht die
Engine auf, der Agent liest den Handle-Snapshot (read-only) und antwortet.
Ohne diesen Umbau wäre die ganze Idee tot — eine Engine, deren Lane das
laufende Script blockiert, kann keine Steer beantworten (Zaphod-Argument, das
auch `runsOnLane=false` für Diagnose-Verben begründet).

### 4.4 State-Kompatibilität

- `HactarStatus` **unverändert** (READY/LOADING/VALIDATING/EXECUTING/DONE/
  FAILED) — DONE/FAILED meinen künftig den *Run*, nicht den Process. Der
  Process lebt danach weiter (re-arm) **nur in der Chat-Form**; die Worker-
  Form schließt am Terminal wie heute (F1).
- `HactarState` additive Felder: `runStartedAtMs` (`Long`), ggf.
  `scriptRefSetBy` (woher der Ref kam — Kick vs. Agent). **Zaphod-Jackson-3-
  Lektion wörtlich**: neue Felder als Objekt-Wrapper (`Long`, nie `long`),
  Missing-Keys alter Docs kommen als null an; `loadState` normalisiert.
- `replyEmitted`-Idempotenz bleibt pro Run (Reset beim nächsten Kick).

### 4.5 Meldungs-Substanz mid-run

Der Agent antwortet auf „Stand?" aus: Phase, scriptRef, verstrichene Zeit,
Progress-Ring-Tail, ggf. letzte Fehler. Die Ring-Größe N: 20 Einträge à
500 Zeichen (der Trim existiert schon in `formatPayload`).

### 4.6 Diagnose ohne Agent

`//hactar state` (Einzeiler: Phase, scriptRef, Laufzeit, running/stopped)
und `//hactar` (Vollbild inkl. Progress-Tail) — read-only, `runsOnLane=false`,
funktioniert **auch im Headless-Mode** und beantwortet die Parent-Sicht
mechanisch, ohne dass die Identität geturnt haben muss (Wowbagger-Lektion:
ein Diagnose-Verb, das hinter einem hängenden Turn wartet, ist nutzlos genau
dann, wenn man es braucht).

## 5. Recipes

| Recipe | Modus | Zweck |
|---|---|---|
| `hactar`, `hactar-run`, `slart-and-run` | Headless (unverändert) | Scheduler, Tool, Slart-self-execute |
| `hactar-chat` (neu, listed) | `sessionMode: true` | Die Chat-Identität: Spawn ohne scriptRef, Agent wartet. Voller Agenten-Tool-Pool plus `hactar_start`/`hactar_stop`. |
| `hactar-chat` (neu, listed) | `sessionMode: true` | Die Chat-Identität: Spawn ohne scriptRef, Agent wartet; **Process überlebt Run-Terminals** (F1). Voller Agenten-Tool-Pool plus `hactar_start`/`hactar_stop`. |
| Worker-Spawn mit Identität | Caller-Entscheidung | Ein Parent kann `hactar-run` mit `sessionMode: true` + `scriptRef` spawnen: Auto-Kick, mid-run steerable — **aber der Process endet mit dem Script** (F1, Terminal wie heute); Parent bekommt `emitFinalReply`/ProcessEvent unverändert. Kosten: null, solange nicht gesprochen wird. |
`validateBeforeRun` im `hactar-chat`-Recipe: Default **`true`** — ein
chat-gesteuerter Lauf („führ das mal eben aus") ist der Deep-Validate-Katalog-
fall „hand-edited / quickly checked before side-effects"; der Agent darf es
pro Kick senken. Scheduler-Recipes bleiben Default false.

## 6. Was NICHT gebaut wird (Non-Goals)

- **Keine Engine-Änderung an LOADING/VALIDATING/EXECUTING** — die Phasen bleiben
  unverändert; die Mechanik ist bereits turn-entkoppelt genug, um aus der
  Engine-Lane zu wandern.
- **Kein Recovery-Loop in der Maschine.** Jeder Run bleibt terminal; der
  konversationelle Loop (FAILED → Agent bietet Slart-Update an → neuer Kick)
  lebt in der Identität. „Hactar macht null LLM-Calls während eines Runs"
  wird zu „die Phasenmaschine macht null LLM-Calls; die Identität, die sie
  steuert, kann sprechen".
- **Kein Autorwerden des Agenten.** Der Agent editiert den Script-Body nie
  direkt (Tool-Allowlist-Header ist Trust-Boundary); Änderungen gehen durch
  Slart. Sonst hätten wir den v2-Split in drei Monaten aufgelöst.
- **Kein Heartbeat-Timer** (§3.1) — steer ist der Meldungsweg.
- **Keine Slart-Reoptimierung in diesem Auftrag** (F4-Scope): hier entsteht nur
  der Aufruf — aktueller Script-Body + Anfrage hinein, neues Script heraus.
  Eine stärkere Slart-Einbindung (Neu-Authoring, Optimierung) ist ein späterer,
  eigener Auftrag.
- **Kein Recipe-Wrapper über Arthur** (verworfener Alternativentwurf §0).

## 7. Tests

- `HactarRunServiceTest` — Kick/Abort-Läufe mit Fake-`ScriptExecutor`,
  Wakeup je Terminal-Transition (History-Notiz + Pending + Sender-Dedup),
  Stop (cancel → INTERRUPTED), Re-arm (kein closeProcess im Session-Mode),
  State-Roundtrip mit neuen Feldern gegen Legacy-Docs ohne diese Felder.
- `HactarEngineSplitInboxTest` (nach `WowbaggerEngineSplitInboxTest`-Muster) —
  Session-Mode-Inbox-Drain, Chat-Log-Dedup für `hactar-run`-Sender, Lazy
  Identity (kein LLM-Turn ohne Pending).
- Headless-Regression — bestehende `HactarEngineLifecycleTest`-Fälle müssen
  unverändert grün bleiben (gleiche Codebahn).
- E2E (optional, nur via `wb qa`): `qa/ai-test/HactarChatAiTest` — Chat-Flow
  „führ aus / Stand? mid-run / Meldung am Ende", mit einem progress-Pingenden
  Testscript.

## 8. Offene Fragen

| # | Frage | Neigung |
|---|---|---|
| ~~F1~~ | ~~Sessions-Ende: cancel oder drain-finish?~~ **Entschieden (Session 2026-10):** Lebensdauer folgt der Spawn-Form — Chat-Start (ohne scriptRef): Identity-Chat bleibt bestehen wie Ford, schließt nur via Stop/Close. Worker-Start (mit scriptRef): Process endet mit dem Script, Terminal-Verhalten wie heute. Session-Close während eines laufenden Runs: Hard-Cancel (engine.stop → Cancel + Close), kein drain-wait. | — |
| ~~F2~~ | ~~scriptRef-Überschreiben nach Terminal?~~ **Entschieden (Session 2026-10):** Ein neuer Start setzt voraus, dass der vorherige Run **gestoppt** ist — bei laufendem Run verweigert `hactar_start` (erst `hactar_stop`); nach Terminal ist ein Neustart frei möglich, auch mit anderem `scriptRef`. | — |
| ~~F3~~ | ~~Progress-Ring auch bei Headless-Runs füllen?~~ **Entschieden (Session 2026-10): Ja** — befüllt aus der ExecutingPhase-Progress-Bridge, gilt in beiden Modi; `//hactar` zeigt mid-run Fortschritt auch ohne Identität. | — |
| ~~F4~~ | ~~Slart-Update-Spawn: normales `process_spawn` oder dediziertes Tool?~~ **Entschieden (Session 2026-10): Weg A** — normales Spawn-Tool aus dem Agenten-Pool, kein `hactar_update`-Wrapper. Aufruf-Vertrag: Spawn mit **aktuellem Script-Body + User-Anfrage** als Input, Result = neues Script (in das Dokument zurückgeschrieben). Eine tiefere Slart-Integration/Reoptimierung ist **bewusst später** — hier nur der Aufruf. | — |
| ~~F5~~ | ~~„Erstelle mir ein Script" — wohin mit Agenten-vermittelten NEUEN Scripts?~~ **Entschieden (Session 2026-10): Option A, Prompt-Fix** (§9) — Slart `mode=Create` via `slart-script-author`, Scripts landen im versionierten `_slart`-Sandbox-Bereich, Pfad kommt per DONE-Event zurück. Option B (stabile Script-Pfade) parkt bei der Slart-Reoptimierung, Option C (State-Body) verworfen. | — |

## 9. F5 — Script-Erstellung im Operator-Chat (Session 2026-10)

**Auslöser:** Live-Befund — der Chat-Agent verweigerte „erstelle mir ein
Hello-World-Script“ mit Hinweis auf die Operator-never-Autor-Regel: der
Prompt dokumentierte nur den Update-Flow (`mode=Update` braucht
`existingScriptRef`), und die „never edit“-Formulierung ließ den Agenten
schließen, jede Script-Entstehung sei verboten. Bestandsaufnahme: Slart
hat `ArchitectMode.CREATE`, Scripte persistieren ohnehin versioniert nach
`_vance/scripts/_slart/<runId>/<name>.js` (kein In-place-Overwrite,
Slart-§8-Garantie), das DONE-Event trägt `recipePath` im Payload zurück,
und `slart-script-author` (`planOnly: true`) authored, ohne selbst zu
starten — der Operator behält die Run-Kontrolle.

**Optionen:**

| | Idee | Entscheidung |
|---|---|---|
| A | **Prompt-Fix**: Agent lernt den CREATE-Flow — Spawn `slart-script-author`, `mode=Create`, Anfrage als Task; Pfad aus dem DONE-Event; `hactar_start`. „Never **edit** ≠ never **create via Slart**“. | ✅ **Umgesetzt** — null Code, null Slart-Änderung; der `_slart`-Sandbox-Bereich IST der „Tmp-Bereich“, nur dauerhaft genug für Resume/Forensik (versionierte Documents). |
| B | Stabile Script-Pfade: caller-gewählter flacher Zielpfad für Script-CREATE, ein stabiler Ref pro logischem Script statt runId-Bucket-Kette. | 🔜 **Parkt bei der Slart-Reoptimierung** (F4-Scope-Verweis): widerspricht heute Slarts no-in-place-overwrite-Garantie, braucht dort eine Design-Entscheidung (Pointer-Move statt Überschreiben). Nicht in Hactar hacken. |
| C | Script-Body lebt im `HactarState`, kein Dokument. | ❌ **Verworfen**: bricht LOADINGs Dokument-Vertrag (`lookupCascade`), Resume, Cortex-Sicht, Forensik und die Trust-Boundary — ein Executor, der sein Material versteckt, untergräbt den v2-Split. |
## 10. Persona-Experiment: „The script itself" (F6, 2026-10)

Der User wollte ausprobieren, dass die Identität nicht als *Operator*
neben dem Skript steht, sondern **das Skript selbst ist** — animistische
Lesart („in Japan hätte man sofort verstanden: alles hat eine Seele").
Der User spricht nicht mit einem Steuersubjekt über ein Skript, sondern
mit dem Skript.

**Rein Persona-Reframe, Mechanik unverändert** (F1–F5, Tools, Slart-
Delegation, Wakeup, Pause-Vertrag — alles bleibt):

- **Körper** = Phasenmaschine (LOADING = orientieren, VALIDATING =
  Selbstprüfung, EXECUTING = arbeiten, Terminal = Ruhen)
- **Stimme** = Console-Output („I just printed …")
- **Schlaf** = `vance.sleep` im eigenen Code („I slept 10 seconds")
- **Stolpern** = Lauf-Fehler („I stumbled on a TypeError")
- **Wiedergeburt** = Skriptwechsel („become that script"), Slart schreibt
  die neue Version von ihm — „you cannot rewrite your own mind" ersetzt
  die Operator-Formel „you never edit the script body"
- Erste Person überall: Status, Reports, Failure Policy

Gerenderte Texte mitgeändert: `hactar-prompt.md` (komplett in der Ich-
Perspektive), Recipe-Titel/-Beschreibung („The Script Itself"),
Statusblock-Header („You — current run state"), `HactarSessionLoop`
SYSTEM_PROMPT-Fallback. Statusblock-Inhalt bleibt sachlich (der Prompt
interpretiert: „it is your own body state").

Bewusst NICHT geändert: `HactarRunService`-Terminal-Notes bleiben
neutrale Körperberichte (`[run] …`) — der Prompt sagt der Identität,
sie solle sie als eigene Vollendung nacherzählen; Headless-Modus
unberührt.

## 11. Bezüge

- Blaupause Agent/Mechanik: `specification/public/wowbagger-engine.md`,
  `planning/archive/wowbagger-engine.md` (§4a Pivot), Implementierung
  `readme/wowbagger-engine.md`
- Dual-Mode-Präzedenz: `specification/public/zaphod-engine.md` (SESSION-Mode,
  re-arm statt close, Jackson-3-Legacy-Lektion),
  `planning/archive/zaphod-session-mode.md`
- Bestehender Hactar-Designkontext: `planning/archive/script-architect-executor-split.md`
  (Authoring/Executor-Split bleibt die Grenzlinie),
  `specification/public/hactar-engine.md`,
  `specification/public/script-engine.md`
- Framework: `specification/public/think-engines.md`,
  `specification/public/recipes.md`,
  `specification/public/engine-commands.md` (`//`-Verben, `runsOnLane=false`)
