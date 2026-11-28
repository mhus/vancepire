# Wowbagger (Bulk-Record-Engine) — Implementierung

> Gebaut 2026-09-16 (L1a-Mechanik), Pivot auf Agent+Pool-Architektur
> 2026-09-16 nach dem ersten Live-Run. Design-Plan und -Historie:
> `planning/archive/wowbagger-engine.md` (dort stehen alle Entscheidungen mit
> Begründungen — diese Datei beschreibt, *wie* es gebaut ist).
> Produkt-Spec: `specification/public/wowbagger-engine.md`.

Wowbagger verarbeitet große uniforme Record-Mengen (LINES/JSONL im
Projekt-Workspace) parallel durch tool-lose LightLm-Worker. Keine
Record-Pipeline durch eine Chat-Engine: ein Ford-adaptierter Chat-Agent
steuert eine mechanische Worker-Flut.

## Bauteile (alle in `vance-brain/…/brain/wowbagger/`)

| Klasse | Rolle |
|---|---|
| `WowbaggerEngine` | Ford-Adapt: Streaming-Tool-Loop, Compaction, Guards; Skills raus, **Status-Block in den Prompt** (Struktur, Run-Zustand, Threads, Fehler, Worker-Modell); `roles() = {wowbagger}` |
| `WowbaggerPoolService` | Mechanischer Kern: per-Prozess `Handle` mit EINER Live-State-Kopie, Runner-Tick (500 ms) synchronisiert `threadsDesired`, Worker claimen atomar Fenster, LightLm-Call, Validierung, Chunk-Doc-Publish, Retries, Wakeups, Merge, Modell-Gate |
| `WowbaggerState` | Persistierte Struktur in `engineParams.wowbaggerState`; tolerantes Load (fehlende Keys = Feld-Defaults, Zaphod-Lektion) |
| `WowbaggerBaseTool` + 6 Tools | `configure`/`start`/`stop`/`set_threads`/`check`/`status`, Engine-role-gated auf `wowbagger` |
| `WowbaggerCommandHandler` | `//wowbagger state` (Einzeiler) / `//wowbagger info` (Vollbild) — menschliche Diagnose ohne Agenten (read-only, `runsOnLane=false`, live aus dem Pool) |

## Worker (`wowbagger/worker/`)

Der Pool ruft einen vorbereiteten Worker statt fest LightLlm
(`planning/archive/wowbagger-workers.md`, Spec §6a):

| Klasse | Rolle |
|---|---|
| `WowbaggerWorker` / `PreparedWorker` | SPI: Typ (wählt per Recipe, bereitet vor) / vorbereiteter Worker (pro Chunk, thread-safe, `onCommit`, `usesTask`) |
| `WowbaggerWorkerRegistry` | Auswahl, Ablehnung nicht-leichter Recipes mit Liste der Typen |
| `LightLlmWorker` | der frühere `callWorker`-Pfad (Prompt, Call, Usage) |
| `ZemWorker` | Zem-Profil, ein `decide` pro Record, `mergeIntoRecord`, Accumulator-Flush beim Commit |
| `ScriptWorker` | Script pro Chunk über `GraaljsScriptExecutor`, Quelle = `params.script` (Dokument) oder `workerScript` (Run-RootDir) |
| `WorkerCallPolicy` | `ScriptCallPolicy` des Script-Workers: Modell-Gate + `maxCallsPerRecord` pro Call |

Struktur-Felder dazu: `workerKind` (Anzeige), `workerScript`,
`maxCallsPerRecord` (Default 3), `mergeIntoRecord`. Umschalten ohne Agent:
`//wowbagger worker …` → `WowbaggerPoolService.switchWorker` (Pool-Lock,
nur bei gestopptem Pool). Agent-Doku: Abschnitt „Choosing the worker" im
Prompt + Manual `wowbagger-workers`.

## Mechanik-Details, die man wissen muss

- **Eine Live-State-Kopie pro Handle**: alle Mutationen unter `handle.lock`,
  `persist()` schreibt nach jeder Chunk-Transition nach `engineParams`. Der
  Runner respawnt Worker nur, **solange Arbeit existiert** (`workRemaining`) —
  ein entleerter Pool darf keine Zombies respawnen, sonst greift das
  Drained-Kriterium (`activeWorkers == 0`) nie.
- **`recordsTotal` ist -1 bis zur ersten Messung** (Default), `start()`
  misst in einem Counting-Pass. `pointerAtEnd` bei `-1` ist KEIN Drained.
- **Doc-Präsenz ist die Wahrheit** (`reconcileWave` adoptiert publizierte
  Chunks bei Resume, fehlende gehen in die Retry-Queue); Mongo-Ledger ist
  nur Index. Verlust-Grenze: der Spalt zwischen Publish und Persist.
- **Worker-Reply-Contract**: exakt eine Output-Zeile pro Input-Record;
  JSONL = ein JSON-Objekt pro Zeile (`validateWorkerReply`, statisch
  getestet). Verstoß = Failed Attempt, nie Daten.
- **Run-RootDir (`workTargetName`)**: persistent, auto
  `wowbagger-<ProzessId-Präfix>`; `ensureWorkRoot` adoptiert bei Resume
  und übernimmt explizite RUNNER-Pins; `persist()` pinnt den Run-Root als
  prozessweites Target nur wenn dessen Name leer ist — CLIENT (Foot)
  bleibt unberührt (Quelle dann über den `dirName`-Tool-Param).
- **Quellen-Backup (opt-in, `sourceBackupMb`)**: start() sichert die Quelle
  als Doc `_wowbagger/<run>/source.*` (Schwellwert, überschrieben je Start);
  fehlt die Datei beim Resume → Restore aus dem Backup-Doc (immer). Default
  0 = aus (Single-Pod); der Agent schlägt einmal vor.
- **Wakeups**: Chat-Notiz (`[pool] …`) + Pending-Message. Progress nach
  `wakeEveryRecords`, Failure gedrosselt auf `failureCooldownSeconds` mit
  `failureCount` als Ack-Counter (Re-Run oder `resetFailureCount` setzt
  zurück), Heartbeat `wakeEverySeconds` nur wenn sonst nichts kommt.
- **Modell-Gate**: Pool resolviert das Worker-Modell wie der LightLm-Call
  (Recipe → `params.model` → `AiModelResolver.parseModelSpec` → Cascade) und
  verweigert `configure`/`start`/`reRunFailed` fail-closed gegen das Setting
  `wowbagger.allowed-models` (komma-separiert, `*`-Wildcards, gegen
  `providerInstance:modelName` oder nackten Namen). **Ohne
  Think-Process-Scope gelesen** — sonst hätte der Agent via `setting_set`
  einen Self-Approve-Bypass. Bei Verweigerung bleibt `running=false` und die
  Auflösung ist persistiert (`resolvedWorkerModel`).

## Recipes / Prompt

- `_vance/recipes/wowbagger.yaml` — Agent-Recipe (listed, workers): model,
  `promptDocument: _vance/prompts/wowbagger-prompt.md`. Kein Runden-Cap —
  der Agent-Loop nutzt die gemeinsamen Safety-Nets (`thinkengine/loop`,
  `wowbagger_status`-Polls ausgenommen; ford-engine.md §4a).
  Keine task/source-Spawn-Params — Setup ist konversationell.
- `_vance/recipes/wowbagger-worker.yaml` — LightLm-Profil (`internal: true`,
  jeltz, fast-Tier) mit der Output-Disziplin im promptPrefix.
- `_vance/prompts/wowbagger-prompt.md` — Agent-Disziplin: Quelle inspizieren,
  Worker-Task-Formulierung (per-Record, Output-Format explizit), Failure-Ack,
  Heartbeat-Check-in, Model-Gate („never work around the gate").

## Tests

- `WowbaggerReplyValidationTest` — Reply-Contract, State-Roundtrip +
  Legacy-Load, `modelApproved`-Matcher.
- `WowbaggerPoolServiceTest` — Rotation/Merge, Failure-Ledger mit Cooldown,
  Re-Run mit Counter-Reset, Heartbeat (langsamer Worker), Parken,
  Gate-Verweigerung.
