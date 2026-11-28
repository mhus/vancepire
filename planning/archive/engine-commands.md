# Engine Commands, Status-Propagation & Skill-Actions

Status: **Phase 1 (Command-Channel) gebaut** (2026-08-04) — Transport + Dispatch + `//`-Surface stehen und sind grün. Status-Feld (Phase 2) und Skill-Modell (Phase 3) folgen; Engine-Vokabular wächst ab Phase 4.

Eine generische Steuer- und Konfigurations-Schicht über laufenden Think-Processes. Drei
Komponenten, die aufeinander aufbauen: ein **generischer Command-Channel** an die Engine, ein
**sticky Status-Feld** Engine→Client, und ein **vereinheitlichtes Skill-Modell** (Prompt +
activate/deactivate/action). Ziel: Features an Engines im laufenden Betrieb aktivieren,
konfigurieren und wieder aufräumen zu können — im Unterschied zu Recipes, die spawn-statisch sind.

**Leitprinzip:** Wir bauen zuerst die generische Mechanik (Transport, Envelope, Dispatch,
Lifecycle). *Welche* Verben es gibt und *was* eine Engine damit tut, ist ausdrücklich der nächste
Schritt (Phase 4). Der Channel darf kein festes Command-Vokabular hart verdrahten.

## 1. Motivation & Abgrenzung

Vieles davon existiert heute schon — aber als verstreute Einzelfelder, jedes mit eigenem Handler:

- `ThinkProcessDocument.mode` (`ProcessMode` = NORMAL/EXPLORING/PLANNING/EXECUTING) + Push über
  `PROCESS_MODE_CHANGED` → **sticky Mode-Badge existiert schon**, aber als festes Enum.
- `promptOverride` / `promptOverrideAppend` / `promptMode` → **Hook-Prompt-Override im Betrieb**
  existiert im Prinzip, ohne sauberen Steuerkanal.
- `activeSkills` + `SkillSteerProcessor.activate/clear` + `PROCESS_SKILL` → **Skills sind bereits
  runtime-toggelbar** (idempotent, kein LLM-Turn, `Ford` liest `activeSkills` frisch pro Turn).
- `SteerMessage.ExternalCommand` + `PROCESS_STEER` → **Command-an-laufende-Engine-Kanal** existiert
  (heute Freitext).
- `PROCESS_PROGRESS/STATUS` (`ProgressKind.STATUS`) → **flüchtiger** Aktivitäts-Status.

Diese Schicht **vereinheitlicht** das: ein Envelope, ein Funnel, ein Dispatch, ein Skill-Modell.
Recipe bleibt der spawn-statische Seed; diese Schicht ist der **runtime-mutable Overlay** darüber.

Grenze zu bestehenden Konzepten:
- **Recipe:** immutable für die Prozess-Lebensdauer. Seedet den Initial-State (welche Skills/Config
  beim Spawn aktiv sind), mutiert danach nicht.
- **Skill (heute):** Prompt-Manual, on-demand aktivierbar. Wird hier um Command-Emission erweitert.

## 2. Komponente A — Engine Command Channel

### 2.1 Envelope

Der Kern ist ein **generischer Funktionsaufruf an die Engine**, bewusst ohne festes Vokabular:

```
EngineCommand { name: "namespace.verb", args: Map<String,Object> }
```

- **Namespaced Verben** (`mode.set`, `status.set`, `checklist.enable`) — verhindert Kollisionen
  zwischen Subsystemen, analog zur Tool-Benennung.
- **Result optional:** ein Command *darf* ein Ergebnis liefern (`ack` / `error` / `value`) auf
  demselben Kanal. Wird für Komponente C gebraucht (eine Skill-Sequenz muss wissen, ob ein Schritt
  fehlschlug).

### 2.2 Client-Surface: `//` vs `/`

- **`//verb args`** = Pass-through an die Engine (roher Function-Call).
- **`/verb`** bleibt Client/REPL (Foot-Dispatcher, lokal — `/share`, `/aa`, …). Saubere Trennung:
  einfacher Slash = kuratierte Client-Commands, doppelter = generisch an die Engine.

### 2.3 Ein Funnel, viele Quellen

Alle Quellen erzeugen dasselbe `EngineCommand` → **ein** Dispatch:
1. User via `//command`.
2. Skill activate/deactivate-Sequenzen (Komponente C).
3. *(später)* LLM selbst (Selbstmodifikation, z.B. „ich gehe in Planning Mode").
4. *(später)* Scheduler / Hook.

Transport als **neue `SteerMessage`-Variante** `EngineCommand{name,args}` — strukturiert, statt
Freitext über das bestehende `ExternalCommand`. Damit läuft es durch denselben
Inbound-Pending-Queue-Mechanismus wie andere Steer-Signale.

### 2.4 Dispatch-Kontrakt (jetzt festlegen, Verben nicht)

- Engine hat eine Registry `name → handler`.
- **Unbekanntes Verb = definiertes No-op + WARN**, nie Crash.
- Engines **advertisen**, welche Verben sie honorieren (analog `allowedTools`). Ein Command an eine
  Engine, die es nicht kennt, ist folgenlos + geloggt.
- **Lane-Semantik:** ein Command mutiert einen laufenden Prozess → landet **auf der Lane**
  (serialisiert), nie parallel zum Turn. Wird wie eine Pending-Message eingereiht, an einem
  sicheren Punkt gedraint.
- **Batch-Atomizität:** eine activate-Sequenz (Komponente C) = **eine Lane-Unit**, angewandt vor dem
  nächsten Turn — nicht über Turns verstreut.

## 3. Komponente B — Sticky Status-Feld (Engine → Client)

Verallgemeinerung von `ProcessMode` + `PROCESS_MODE_CHANGED` auf **Free-Text**. Bewusst getrennt
vom flüchtigen `PROCESS_PROGRESS/STATUS`:

| | `PROCESS_PROGRESS/STATUS` (existiert) | Status-Badge (neu) |
|--|--|--|
| Bedeutung | „gerade Aktivität" (searching web…) | „in welchem Modus bin ich" (planning) |
| Lifecycle | Event, fadet | **sticky**, bis Engine ihn ändert |
| Persistenz | keine | **auf dem Prozess-Doc** |

Design:
- **Kurzes Feld auf `ThinkProcessDocument`** (`statusLabel`), plain text, single line, **harter Cap
  ~48 Zeichen** (server-seitig truncaten). Free text, kein Enum.
- **Persistiert**, damit ein spät verbindender / reconnectender Client den Badge sofort sieht (statt
  erst beim nächsten Wechsel).
- **Push bei Änderung** über das Live-Envelope (dediziertes Feld, nicht in den Text gemischt).
- **Gesetzt über den Command-Channel:** `status.set("planning")` / `status.clear()` sind die ersten
  echten Verben. Damit fügt sich der Status nahtlos ein — `//status planning` manuell, oder ein
  Skill feuert `status.set(planning)` in `activate:` und `status.clear()` in `deactivate:`.
  Inbound-Command → outbound-Feld, sauber getrennt.

## 4. Komponente C — Vereinheitlichtes Skill-Modell

**Kein `kind:`-Diskriminator.** Ein Skill hat vier optionale Zutaten (alle dürfen leer sein). Der
frühere „prompt vs config"-Split entfällt — ein „config-Skill" ist einfach ein Skill mit leerem
Body und gefülltem `activate:`.

| Zutat | Was | Timing | Ebene |
|------|-----|--------|-------|
| **body** (`promptExtension`) | Kontext-Prompt (darf leer sein) | **jeder Turn**, solange aktiv | LLM-Kontext |
| **`activate:`** | Command-Sequenz | **einmal** bei Aktivierung | Control-Plane (kein LLM) |
| **`deactivate:`** | Command-Sequenz (cleanup) | **einmal** bei Deaktivierung | Control-Plane |
| **`action:`** | initialer Prompt | **einmal**, sofort → **Turn** | LLM (`activateRunsTurn`) |

### 4.1 Scharfe Grenze: `activate:` ≠ `action:`

- `activate:` = **Commands** (`mode.set`, `status.set`, …) — deterministisch, kein Modell, kein
  Token.
- `action:` = **Prompt an das Modell**, der sofort einen Turn auslöst.

Die zwei nicht verwischen — sonst verliert die Command-Ebene ihre „billig + vorhersehbar"-Eigenschaft.

### 4.2 Reihenfolge bei Aktivierung

`activate:`-Commands **zuerst** (Modus/Status/Config setzen) → **dann** `action:`-Turn, damit der
Turn den neuen State sieht. `deactivate:` bei `clear`. body gilt orthogonal auf jedem Turn.

**Konvention:** Commands als **idempotente Setter**, nicht Imperative (`mode.set(x)` statt
`enterMode()`). Nur so sind Doppel-Aktivierung und Cleanup wohldefiniert. `deactivate:` muss auch
nach *partieller* Aktivierung robust laufen (Schritt 2 von 3 failte).

### 4.3 Drei Lifecycle-Varianten

| Variante | In `activeSkills`? | body pro Turn | deactivate | Zweck |
|---------|--------------------|---------------|-----------|-------|
| **sticky** (default) | ja, bis `clear` | ja | bei `clear` | dauerhafte Fähigkeit/Modus |
| **oneShot** (existiert) | ja, für 1 Turn | 1 Turn | beim Auto-Clear | einmalige Prompt-Injektion |
| **shot** (neu) | **nein** | nein | **nein** | **reine Konfiguration** (Macro) |

**shot** = ein Konfigurations-Macro: feuert `activate:` (und optional `action:`) **einmal**, wird
**nie** aktiv, injiziert **keinen** body, hat **kein** `deactivate:`. Die gesetzte Konfiguration
(via Setter-Commands wie `status.set`/`mode.set`) überlebt den Skill — genau das ist der Punkt. Der
Skill ist nur das Vehikel; es gibt nichts aufzuräumen.

Abgrenzung zum bestehenden `oneShot`: oneShot bleibt für *einen Turn* aktiv (body wird einmal
injiziert) und läuft dann durch den Auto-Clear inkl. `deactivate:`. shot registriert sich gar nicht.

### 4.4 Header-Schema

Skills haben bereits **echtes YAML-Frontmatter** (kein simpler Manual-`key:value`-Block) — die neuen
Felder fügen sich trivial ein:

```yaml
name: coding-mode
title: Coding Mode
description: Aktiviert Build/Spec/Commit-Checkliste nach Coding-Turns
lifecycle: sticky        # sticky | oneShot | shot   (default: sticky)
activate:
  - mode.set(planning)
  - status.set("coding")
  - checklist.set(items=[build, spec])
deactivate:
  - checklist.clear()
  - status.clear()
action: |                # optional: sofortiger Turn nach activate
  Beginne mit einer kurzen Analyse der Aufgabe.
# body (Markdown unter dem Frontmatter) darf leer sein
```

### 4.5 Betroffene Typen

- `ResolvedSkill` (record) bekommt: `activate: List<EngineCommand>`, `deactivate:
  List<EngineCommand>`, `action: @Nullable String`, `lifecycle`-Enum. `promptExtension` wird
  optional/leer erlaubt.
- `SkillLoader` parst die neuen Frontmatter-Felder (inkl. Command-Notation-Parser
  `namespace.verb(args)` → `EngineCommand`).
- `SkillSteerProcessor.activate` / `clear`: feuert die Sequenzen über den Command-Channel; für
  `lifecycle: shot` **kein** Eintrag in `activeSkills`, nur die activate-Sequenz + optional action.

## 5. Offene Entscheidungen

1. **Mehrere `action:`-Skills gleichzeitig aktiviert** → in *einen* folgenden Turn coalescen
   (action-Prompts konkateniert), nicht n Turns feuern. *(Empfehlung: coalesce.)*
2. **`action:`-Turn in der Chat-History?** Ja (echter Turn), aber als system-injiziert markiert — im
   Gegensatz zu Commands/Status (Control-Plane, nie in History). *(Empfehlung: ja, markiert.)*
3. **Status-Cap exakt:** 48 Zeichen als Startwert, ggf. nachjustieren.
4. **Command-Notation:** `namespace.verb(k=v, ...)` als Frontmatter-String vs. strukturierte
   YAML-Map. String-Notation ist kompakter und spiegelt `//`-Eingabe 1:1 — bevorzugt.
5. **Verb-Owner:** wer registriert Verben (Base-Dispatch vs. per-Engine). *(Phase 4.)*

## 6. Phasen

1. **Command-Channel** — ✅ **gebaut** (2026-08-04). Umsetzungs-Entscheidungen weichen bewusst
   vom ersten Entwurf ab:
   - **Kein** `SteerMessage.EngineCommand` und **kein** Reuse von `ExternalCommand` (das rendern
     Engines in den Prompt — falsche Semantik für Control-Plane). Stattdessen **direkter
     Lane-Dispatch im WS-Handler**: `ProcessCommandHandler` (`process-command`) → `laneScheduler`
     → `EngineCommandDispatcher.dispatch(freshProcess, cmd)` → synchrones Reply. **Null** Eingriff
     in Engines/Codec/SteerMessage.
   - **Queue/Durability aufgeschoben:** interaktive `//`-Commands brauchen keine Crash-Survival;
     die Lane-Serialisierung (das eigentliche Requirement) ist erfüllt. Wenn Phase 3 durable
     Command-Sequenzen braucht, kommt der Pending-Queue-Pfad dann.
   - **Arg-Grammatik v1:** die `//`-Surface schickt den rohen Rest als einzelnen `text`-Param
     (offene Entscheidung §5.4 — strukturiertes `k=v` später).
   - Artefakte: `vance-api/.../command/{ProcessCommandRequest,ProcessCommandResponse,
     EngineCommandOutcome}`, `MessageType.PROCESS_COMMAND`; `vance-brain/.../command/{EngineCommand,
     EngineCommandResult,EngineCommandHandler,EngineCommandDispatcher,SystemEchoCommandHandler}`,
     `ws/handlers/ProcessCommandHandler`; Foot `ChatInputService` (`//verb`-Branch + Render).
     Metriken: `vance.engine.commands{verb,outcome}` (verb-Tag nur bei bekannten Verben —
     Kardinalität). Zwei permanente, engine-agnostische Diagnostik-Verben: `echo`
     (`SystemEchoCommandHandler`) und `ping`→`pong` (`PingCommandHandler`).
2. **Status-Feld** — `statusLabel` auf dem Doc, Push-Frame bei Änderung, `status.set`/`status.clear`
   als erste echte Verben. Web-Badge + Foot-Anzeige.
3. **Skill-Modell** — **C1 gebaut** (2026-08-04): `activate:`/`deactivate:` Command-Sequenzen +
   `lifecycle` (`sticky`/`shot`). **C2 `action:` gebaut** (2026-08-05): initialer Prompt, der bei
   *frischer* Aktivierung einen Turn auslöst. Lane-Reentrancy gelöst wie beim Completion Guard —
   **nicht inline**, sondern `ThinkProcessService.appendPending` (Sender `_skill`) +
   `ProcessEventEmitter.scheduleTurn` aus `SkillSteerProcessor.fireAction`, nach der `activate:`-
   Sequenz (Reihenfolge §4.2). Re-Activate eines schon aktiven Skills feuert `action:` nicht erneut
   (Idempotenz-Guard); `lifecycle: shot` feuert einmal ohne Persistenz. `ResolvedSkill += action`,
   `SkillLoader.parseAction`, bundled `code-review`-Skill als erste Anwendung. Die oneShot↔lifecycle-
   Vereinheitlichung bleibt offen (der `--once`-Flag existiert orthogonal weiter).
   - `ResolvedSkill` += `activate`/`deactivate` (`List<EngineCommand>`) + `SkillLifecycle`
     (`STICKY` default / `SHOT`); Backward-Compat-Ctor hält die alten Aufrufsites.
   - `SkillLoader` parst `activate:`/`deactivate:` (Listen von Command-Strings, **selbe Grammatik**
     via `EngineCommand.parse` — Verb + Rest als `text`) und `lifecycle:`.
   - `SkillCommandRunner` feuert die Sequenz über den `EngineCommandDispatcher` (best-effort,
     feuert alle Schritte auch nach Fehler → robustes deactivate).
   - `SkillSteerProcessor`: `activate` feuert `activate:` nur bei frischer Aktivierung; `SHOT`
     feuert + **persistiert nie** (kein `activeSkills`-Eintrag, kein deactivate); `clear`/`clearAll`
     feuern `deactivate:`. `SkillTriggerMatcher` (Auto-Trigger) profitiert automatisch (on-lane).
   - `ProcessSkillHandler`: `ACTIVATE`/`CLEAR`/`CLEAR_ALL` laufen jetzt **auf der Lane** (Command-
     Sequenz lane-atomar); `LIST` bleibt synchron.
   - Grenze C1: Skill-Command-**Output** wird nur geloggt (nicht ins UI gepusht) — für die aktuellen
     Verben (echo/ping) ohne sichtbaren Effekt; sichtbare Verben kommen mit Phase 4.
4. **Engine-Handler & Verb-Vokabular** *(laufend)* — pro Engine konkrete Verben. **Erstes gebaut**
   (2026-08-04): `frankie.hook` (`get`/`set <template>`/`clear`) — Runtime-Override des
   Post-Completion-Hook-Goal-Templates. Per-Process-Feld `postCompletionHookGoalOverride` +
   atomarer Service-Setter; `FrankiePostCompletionHookHandler.renderGoal` bevorzugt
   Override → Recipe → Default. Engine-scoped (nur Frankie). Als nächstes: Planning-Mode,
   generische Post-Turn-Checkliste (Frankie „Coding Mode", via `LightLlmService`). Web + REST
   `//`-Surface analog Foot nachziehen.

## 7. Spec-Split — ✅ gebaut (2026-08-05)

- `specification/public/engine-commands.md` — Channel (Envelope, `//` vs `/`, Funnel, Dispatch,
  Lane, permanente Verben, Metriken); Status-Feld als geplant markiert (Phase 2 noch offen).
- `specification/public/completion-guard.md` — die erste generische Verb-Familie als eigene Spec.
- `specification/public/skills.md` §2a — Skill-Zutaten (`activate:`/`deactivate:`/body/`action:`) +
  Lifecycle (sticky/oneShot/shot); `action:`-Sofort-Turn dokumentiert (C2 gebaut 2026-08-05).
- `specification/public/recipes.md` §6d + Schema-Tabelle — `guard:`-Block.

## Referenzen (Ist-Zustand)

- `vance/vance-shared/.../thinkprocess/ThinkProcessDocument.java` — `mode`, `promptOverride*`,
  `activeSkills`, `status`-Felder.
- `vance/vance-brain/.../skill/SkillSteerProcessor.java` — Aktivierungs-Lifecycle (idempotent, kein
  Turn).
- `vance/vance-brain/.../skill/ResolvedSkill.java` — Skill-Modell.
- `vance/vance-brain/.../thinkengine/SteerMessage.java` — sealed Inbound-Funnel.
- `vance/vance-api/.../ws/MessageType.java` — `PROCESS_STEER`, `PROCESS_SKILL`,
  `PROCESS_MODE_CHANGED`, `PROCESS_PROGRESS`.
- `vance/vance-api/.../progress/ProgressKind.java` — flüchtiger STATUS (Abgrenzung).
