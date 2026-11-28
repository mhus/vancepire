# Vancetope — Wowbagger Think Engine

> **Wowbagger** ist die **Bulk-Verarbeitungs-Engine für große, uniforme
> Record-Mengen**: eine Quelle (LINES/JSONL, einmal als Dokument importiert) wird in
> parallelen Chunks durch schnelle, tool-lose Worker-Modelle gedreht und
> pro Chunk sofort als Dokument publiziert. Davor sitzt **kein** Batch-Robot,
> sondern ein **Chat-Agent (Ford-Adapt)**, der mit dem User das Setup klärt,
> die Quelle analysiert und die mechanische Worker-Flut über `wowbagger_*`-Tools
> steert.
>
> Codename nach dem Adams-Guide to the Galaxy: Wowbagger the Infinitely
> Prolonged — „You're a jerk". Design-Historie und verworfene Alternativen:
> `planning/archive/wowbagger-engine.md`, Implementierung: `readme/wowbagger-engine.md`.

## 1. Rolle und Einordnung

| | |
|---|---|
| Engine-Name | `wowbagger` |
| Rolle | Bulk-Record-Verarbeiter (parallel, crash-safe, konversationell gesteuert) |
| Vorbild | Ford (Chat-Loop, Streaming, Compaction) — adaptiert; Skills wie bei Ford (aktive Skills, Wort-Trigger, „Available skills“, [skills](skills.md) §4g, §5), seit 2026-10-13 |
| Recipe | `wowbagger` (listed, workers) |
| Worker | leichte Worker hinter einer SPI (§6a): LightLlm (Default `wowbagger-worker`), Zem (`engine: zem`), Script (`engine: hactar`, `internal: true` bzw. `workerScript`) — nie ein gespawnter Prozess |
| Grenze | Keine Record-Pipelines durch eine Chat-Engine; Vance ist kein ETL-Framework |

## 2. Kernprinzip

**Agent über Mechanik.** Der Agent (LLM) entscheidet *was* und *wie schnell*;
die Engine-Mechanik (Runner-Tick, Worker-Threads, Pointer) entscheidet *in
welcher Reihenfolge Records sterben*. Der Agent verarbeitet **nie** selbst
Records — nicht einmal zum Testen; ein Canary ist ein Pool-Start mit einem
Chunk und ein Blick auf das publizierte Chunk-Dokument.

Drei Bauteile:

1. **Agent** (`WowbaggerEngine`, Ford-Adapt): voller Tool-Bestand plus
   `wowbagger_*` (via `requiresEngineRoles("wowbagger")` für andere Engines
   unsichtbar). **Status ist Teil des Prompts**: Struktur, Run-Zustand,
   Pointer, Threads, Fehler, Worker-Modell — pro Turn frisch gerendert, der
   Agent weiß ohne Tool-Call, wo der Run steht.
2. **Pool** (`WowbaggerPoolService`): Runner-Thread (500ms-Tick) hält
   `threadsDesired` synchron — **immer vorhanden, ggf. mit 0 Threads**. Jeder
   Worker rotiert: Fenster am Pointer atomar claimen (Retry-Queue zuerst) →
   Worker-Aufruf (§6a) → Reply-Validierung → Chunk-Doc publizieren → weiter.
3. **Struktur** (`engineParams.wowbaggerState`, tolerantes Load): Task,
   Quelle, Formate, Chunk-Größe, Thread-Zahl, Pointer, Zähler, Ledgers —
   persistiert nach jeder Chunk-Transition.

## 3. Dokumente als Medium

Quelle und Ergebnis leben als **Dokumente**; die Quelldatei wird **einmal
importiert**. Das gilt für jedes Target (CLIENT, DAEMON, RUNNER) und
funktioniert deshalb in jeder Installation, auch ohne Dateizugriff am Brain.
Chunk = Fenster über dem stabilen Quell-Dokument (kein Payload-Spool).
Layout: `_wowbagger/<processId>/source.jsonl|.txt` (Quelle),
`_wowbagger/<processId>/results/chunk-NNNNNN.jsonl|.txt`, Merge-Ergebnis
`_wowbagger/<processId>/result.jsonl|.txt` (oder `outputDoc` in der Struktur).

**Vorbereitung als Datei, Import beim Start.** Der Agent bereitet die Quelle
mit den normalen `file_*`-Tools am eingestellten Target vor (Konvertierung,
Download, Export) und setzt `source` auf den Pfad, so wie die `file_*`-Tools
ihn adressieren. `wowbagger_start` liest die Datei **einmal** über `file_read`
(seitenweise, `startLine`/`maxLines`, gestreamt — nie komplett im Speicher)
und legt sie als Quell-Dokument an; ab dann liest der Lauf nur noch dieses
Dokument. Datei, Target, ein verbundener Client und der Pod spielen danach
keine Rolle mehr: ein Pod-Wechsel oder ein getrennter Client stört den Lauf
nicht, und das frühere Opt-in `sourceBackupMb` entfällt.

- Der Import ist ein **Snapshot**. Änderungen an der Datei nach dem ersten
  Start erreichen den Lauf nicht; `force` importiert neu und startet bei
  Record 0. Ein Resume nutzt das vorhandene Dokument und braucht keinen
  Zugriff aufs Target.
- Ohne Target (`NONE`) und ohne bereits importiertes Dokument scheitert der
  Start mit der klaren Meldung des Dispatchers.
- `wowbagger_check` vor dem ersten Start streamt die Datei direkt vom Target
  und prüft sie, ohne das Dokument anzulegen.
- **Praktische Grenze:** `file_read` berechnet je Seite einen Hash über die
  ganze Datei; deshalb wenige große Seiten (50 000 Zeilen / 16 MB). Quellen
  bis grob 100–200 MB importieren komfortabel, größere vorher aufteilen.
- Das `workerScript` eines Script-Workers wird beim Konfigurieren, Prüfen und
  Starten auf demselben Weg nach `_wowbagger/<processId>/worker-script`
  importiert; der Worker liest nur das Dokument.

**Lesen als langlebiger Stream.** Fenster werden strikt der Reihe nach am
Pointer vergeben, deshalb hält der Pool pro Lauf **einen** offenen Reader
über das Quell-Dokument: kein erneutes Öffnen und kein Zeilen-Skip pro Chunk.
Ausnahmen: erster Zugriff/Resume (Skip bis zum Pointer, einmalig), ein
Retry-Fenster hinter dem Pointer (kurzlebiger Zweitreader), ein abgebrochener
Stream (einmal neu öffnen und bis zum Pointer überspringen). Der Reader wird
bei Stop, Ende und Fehler geschlossen.

## 4. Chunk als Unit of Work (Crash-Consistency)

- **Publizieren = Commit**: `DocumentService.createText` des Chunk-Docs ist
  der atomare Schritt. Doc-Präsenz ist die Wahrheit; `wowbaggerState` ist
  nur der Index.
- **Adopt-bei-Resume**: `reconcileWave` — Chunk-Doc vorhanden → übernehmen
  (recordsDone +=); fehlt → Retry-Queue. Einzige Verlust-Grenze: der Spalt
  zwischen Publikation und Ledger-Update (max. 1 Chunk, identifizierbar
  über das fehlende Doc).
- **Retries im Pool**: frischer Worker-Call pro Versuch (Budget
  `chunkRetries`), erschöpft → Failure-Ledger + Agent-Wakeup. Der Agent
  entscheidet (Fix + `reRunFailed`), nie die Mechanik.
- **Merge idempotent**: Full-Write über alle Chunk-Docs in Index-Ordnung;
  Lücken (fehlende Docs) werden gezählt und geloggt.

## 5. Wakeups (Agent-Anbindung)

Wakeups sind Chat-History-Notiz (`[pool] …`) **plus** Pending-Message auf der
Agenten-Lane (Auto-Wakeup). Der Agent schuldet nicht jedem Wakeup eine
Antwort — gehandelt wird, wenn eine Entscheidung ansteht.

| Typ | Trigger | Drossel |
|---|---|---|
| Start/Finish | Pool-Start, Run-Ende (Merge, inkl. Token-Kosten) | — |
| Progress | alle `wakeEveryRecords` committeten Records | `wakeEveryRecords` (0 = aus) |
| Failure | Chunk im Failure-Ledger | `failureCooldownSeconds` (Default 300) |
| Heartbeat | `wakeEverySeconds` ohne andere Wakeups | Base = letzter Wakeup beliebiger Art |
| Failure-Reset | — | `failureCount` zählt jeden Failed Chunk; Ack = Re-Run oder `resetFailureCount` |

## 6a. Worker

Ein Worker macht aus einem Chunk genau eine Ausgabezeile pro Record. Pool
(Claim, Commit, Retry, Ledger, Wakeups, Merge) und Worker sind getrennt: die
SPI (`de.mhus.vance.brain.wowbagger.worker`) besteht aus `WowbaggerWorker`
(Typ, wählt per Recipe), `PreparedWorker` (einmal pro Start vorbereitet,
dann pro Chunk aus mehreren Threads aufgerufen) und
`WowbaggerWorkerRegistry`. Der Pool prüft die Zeilen für alle Typen gleich.

| Typ | Worker-Recipe | Einheit | `task` | Modell-Gate |
|---|---|---|---|---|
| `llm` | `internal: true` (Default `wowbagger-worker`) | ein LightLlm-Call pro Chunk | ja | Profil-Modell vor dem Lauf |
| `zem` | `engine: zem` (Zem-Profil) | eine Entscheidung pro Record | nein — die Fragen sind der Task | Entscheidungsmodell vor dem Lauf |
| `script` | `engine: hactar` + `internal: true` (`params.script` = Dokument) oder `workerScript` (Datei am Work-Target, beim Start importiert, Profil `wowbagger-script-worker`) | ein Script-Lauf pro Chunk | als `vance.params.task` | **jeder** `vance.llm`/`vance.zem`-Call zur Laufzeit |

Andere Recipes (Chat-, Strategie-Engines) werden bei `configure`/`check`
abgelehnt — **keine gespawnten Prozess-Worker**: pro Chunk ein Think-Process
wäre schwer und teuer und brächte eigene Probleme mit (Eltern-Benachrichtigung
flutet den Agenten, Rückfragen ohne Mensch, Prozess-Massen); was „Hactar oder
Vogon als Worker" im Bulk bedeutet, deckt der Script-Worker ab.

**Zem-Worker:** `ZemService.prepare` einmal pro Start, dann pro Record ein
`decide` (JSONL-Record = State, `stateSelect` des Profils projiziert),
sequentiell im Chunk — die Parallelität ist die Thread-Zahl, gedeckelt durch
die Zem-Drossel. Ausgabe: Antworten nach Fragenamen (`ZemDecisionJson`, ohne
Verteilung); `mergeIntoRecord` hängt sie als `_zem` ins Record. Nutzung über
`ZemUsageAccumulator`, gebucht bei jedem Chunk-Commit.

**Script-Worker:** Ein Lauf pro Chunk über `GraaljsScriptExecutor` —
`vance.params.records` (Objekte bei JSONL, Strings bei LINES),
`vance.params.task`, `vance.params.chunk`; Ergebnis ist — wie bei jedem
Script hier — der Wert des **letzten Ausdrucks** (ein `return` auf oberster
Ebene ist ein Syntaxfehler): eine Liste gleicher Länge (Strings = Zeile,
Objekte = eine JSON-Zeile, keine Zeilenumbrüche). Das
Script sieht die Tool-Oberfläche seines Prozesses wie jedes prozessgebundene
Script — was es damit tut, entscheidet der Aufrufer. Timeout pro Chunk aus
`params.timeoutSeconds` (Default 120 s).

**Laufzeit-Gate (`ScriptCallPolicy`):** Der Script-Worker hängt an jede
Script-Ausführung eine Policy (`ScriptRequest.withCallPolicy`), die
`vance.llm` und `vance.zem` **vor jedem Provider-Call** fragen: das aufgelöste
Modell muss auf `wowbagger.allowed-models` stehen, und ein Chunk darf höchstens
`maxCallsPerRecord × Records` Calls machen (Default 3). Verletzung = Script-
Fehler mit benanntem Modell = Chunk-Fehler; der Call findet nicht statt. Damit
darf der Agent Worker-Scripts selbst schreiben, ohne das Kosten-Gate zu
umgehen. `vance.zem.decide` bereitet dafür erst vor (`prepare`) und entscheidet
dann.

## 6. Modell-Gate (Kostensicherheit)

Worker-Calls sind der Kostentreiber (Mio. Records × Modell). Der Recipe-Name
allein beweist nichts — Alias-Remaps und Projekt-Overrides stehen dahinter.
Deshalb:

- Der Pool resolviert das Worker-Modell **exakt wie der LightLm-Call**
  (Recipe → `params.model` → Alias-Cascade) und persistiert es als
  `resolvedWorkerModel` (Transparenz: Status-Block, `wowbagger_status`).
- `wowbagger_configure`, `wowbagger_start` und `reRunFailed` **verweigern
  fail-closed**, wenn das resolvierte Modell nicht auf der Operator-Allowlist
  steht: Setting `wowbagger.allowed-models` (komma-separiert, `*`-Wildcards,
  gematcht gegen `providerInstance:modelName` oder den nackten Modellnamen,
  case-insensitiv). **Kein Setting = nichts freigegeben.**
- Die Allowlist wird **ohne Think-Process-Scope** gelesen (nur Project →
  `_tenant`) — der Agent kann sich die Freigabe nicht selbst schreiben
  (`setting_set` auf Process-Scope wäre sonst ein Bypass).
- Die Freigabe ist konversationell: die Verweigerung nennt Modell und
  Allowlist, der User entscheidet, der Operator setzt das Setting — per Hand
  oder über das Setting-Form `agent-model-allowlists` (gemeinsam mit
  `trillian.allowed-models`). Ein leerer Projekt-Wert fällt auf `_tenant` zurück.
- `workerRecipe` in der Struktur wählt pro Run den Worker (§6a) — geprüft
  wird immer das *aufgelöste* Modell; Worker mit festem Modell (LightLlm, Zem)
  vor dem Lauf, Script-Worker pro Call zur Laufzeit.
- `maxTokens` in der Struktur (agent-setzbar, Default: Recipe-Wert): der
  Output-Cap pro Worker-Call hängt an der Chunk-Größe — per-Run-Konfiguration,
  nicht Recipe-Fix. **Achtung:** max_tokens ist ein Output-Cap, kein
  Kontext-Erstz — Gateways klemmen ihn auf die Context-Länge und weisen
  Input+Output > Context mit 400 ab (Live-Lektion: 2000000 tötete jeden Call).

## 7. Tools (`wowbagger_*`, Engine-role-gated)

| Tool | Wirkung |
|---|---|
| `wowbagger_configure` | Struktur setzen (task, source, Formate, chunkSize, Wakeup-Intervalle, Retries, maxTokens, workerRecipe, workerScript, maxCallsPerRecord, mergeIntoRecord, `resetFailureCount`) — nur bei gestopptem Pool; bereitet den Worker vor und prüft das Modell-Gate |
| `wowbagger_start` | Live-Validierung + Start; `reRunFailed: true` feuert das Failure-Ledger neu (implizites Failure-Ack); `force: true` verarbeitet die GESAMTE Quelle ab Record 0 neu (Pointer/Zähler/Ledger reset, publizierte Chunk-Docs werden überschrieben — für geänderten Task/Worker; exklusiv zu `reRunFailed`) |
| `wowbagger_stop` | Rotation stoppen; Struktur, Pointer und publizierte Chunks überleben |
| `wowbagger_set_threads` | 0–64, live: 0 parkt (Struktur bleibt), N>0 skaliert sofort |
| `wowbagger_check` | Preflight ohne Worker-Calls: Quelle lesbar + jede Record gegen den Input-Contract (JSONL), Record-/Chunk-Zählung, Struktur-Vollständigkeit, Modell-Freigabe — nach configure, vor start |
| `wowbagger_status` | Volle Struktur als JSON inkl. resolvedWorkerModel + approved |

Diagnose für den Menschen: `//wowbagger state` — der Einzeiler
(`100/20000 processed (1%), 4 threads, running`; Failed-Chunks nur wenn
vorhanden) für den schnellen Blick; `//wowbagger` (bzw. `//wowbagger info`)
das Vollbild — read-only, ohne Lane (`runsOnLane=false`, Zaphod-Argument: ein Diagnose-Verb, das hinter
einem hängenden Agenten-Turn wartet, ist nutzlos genau dann, wenn man es
braucht). Zeigt Run-Zustand, Task/Quelle, Fortschritt, Worker-Modell +
Freigabe, Wakeup-Intervalle, Failure-Ledger mit Chunk-Gründen und
Result-Doc — live aus dem Pool (Handle während des Laufs, sonst persistiert).

**Worker umstellen ohne Agent:** `//wowbagger worker` zeigt den Worker (Typ,
Recipe, Script, Modell, Freigabe); `//wowbagger worker <recipe> | --script
<path> | default [--check]` stellt um. Gleiche Vorbereitung und Gates wie
`wowbagger_configure`, nur bei gestopptem Pool (ein Wechsel mitten im Lauf
würde zwei Worker in einem Ergebnis mischen — für einen kompletten Neulauf
`wowbagger_start force: true`). Die Schreib-Operation läuft unter dem
Pool-Lock statt auf der Lane — der Command bleibt auch hinter einem hängenden
Agenten-Turn bedienbar. Ein Wechsel hinterlässt eine `[pool]`-Notiz im Verlauf,
ohne Wakeup.

## 8. Was Wowbagger NICHT ist / v1-Grenzen

- Kein ETL: keine Joins, keine Transformationen zwischen Records, kein
  Schema-Mapping — ein Record rein, ein Record raus.
- **Kanon-JSONL statt CSV-Support:** jede Quelle, die nicht LINES/JSONL
  ist (CSV, Parquet-Export, Doc), konvertiert der Agent vor dem Start mit
  einem Script (`python3` per `exec_run`) in eine JSONL-Datei am Work-Target —
  mechanisch, kein LLM-Kost pro Record — und deklariert
  `inputFormat: jsonl`. Der Pool erzwingt den Contract: jeder geclaimte
  Record muss ein JSON-Objekt sein (Validierung vor dem Worker-Call,
  Chunk-Fail mit benannter Record-Nummer, keine Provider-Calls für
  deterministisch kaputten Input).
- Keine Record-Hash-Idempotenz in v1 (§6.2 des Plans bleibt Variantenpunkt);
  Idempotenzsgrenze ist der Chunk (Doc-Adopt).
- Der Agent verarbeitet keine Records selbst — auch nicht „nur ein paar
  zum Testen".

## 9. Tests

- `WowbaggerReplyValidationTest` — Reply-Contract (Zeile pro Record,
  JSONL-Objekt pro Zeile), State-Roundtrip + tolerantes Legacy-Load
  (Zaphod-Lektion), `modelApproved`-Wildcard/Comma/Fail-closed.
- `WowbaggerPoolServiceTest` — Rotation + Merge, Failure-Ledger mit
  Cooldown-Wakeups, Re-Run mit Counter-Reset, Heartbeat, Parken,
  Modell-Gate-Verweigerung (Pool bleibt idle, Auflösung persistiert).
- `qa/ai-test/WowbaggerBulkAiTest` — E2E mit echten Modellen: Agent-Flow
  (configure → check → start), Pool-Rotation, Chunk-Publish, Merge;
  **mechanische Verifikation jeder Output-Record** (deterministische
  Transform, 12 Records / 2 Chunks), Struktur-/Kosten-/Gate-Asserts
  gegen die persistierte `wowbaggerState`. Nur via `scripts/qa.sh` (echte Calls).
- Worker-SPI: `WowbaggerWorkerRegistryTest` (Auswahl, Ablehnung
  nicht-leichter Recipes), `LightLlmWorkerTest`, `ZemWorkerTest`,
  `ScriptWorkerTest` (Vertrag, Script-Quellen, Gate über die Policy),
  `WorkerCallPolicyTest`, `GraaljsScriptExecutorCallPolicyTest` (Policy kommt
  durch den echten Executor bis in `vance.llm`), Pool-Test mit Stub-Worker
  (Commit-Hook pro Chunk, kein `task`/keine Allowlist ohne festes Modell),
  `switchWorker` + `//wowbagger worker` in `WowbaggerPoolServiceTest` /
  `WowbaggerCommandHandlerTest`.
- `qa/ai-test/WowbaggerWorkersLiveTest` (`@Tag("manual")`,
  `VANCE_OLLAMA_LIVE=1`) — Pool ohne Agent gegen lokales `nimble`: Zem-Worker
  mit `mergeIntoRecord`, Script-Worker mit `vance.zem`, Laufzeit-Gate lehnt
  ein nicht freigegebenes Modell ab.

## 10. Bezug

- Design-Historie, verworfene Alternativen, Live-Test-Befunde:
  `planning/archive/wowbagger-engine.md` (§4a Pivot, §4a.1 Erweiterungen)
- Worker-SPI (LightLlm/Zem/Script, verworfene Prozess-Worker):
  `planning/archive/wowbagger-workers.md`; Zem: `specification/public/zem-engine.md`
- Implementierung: `readme/wowbagger-engine.md`
- Framework: `specification/public/think-engines.md`,
  `specification/public/light-llm-service.md`,
  `specification/public/recipes.md`
