# Wowbagger — beliebige Worker (Worker-SPI) — Planung

> Status: **umgesetzt (W0–W3)** bis auf den Live-Lauf von `WowbaggerWorkersLiveTest`. Entscheidungen F1–F4 getroffen (2026-10-12, User folgt den Empfehlungen: F1 `engine: hactar` + `internal: true`, F2 `maxCallsPerRecord` = 3, F3 Reihenfolge W0 → W1 → W2 → W2b → W3, F4 Pool-Lock). Produkt-Wahrheit bleibt
> `specification/public/wowbagger-engine.md`, bis die Umsetzung steht.
> Ersetzt den Zem-spezifischen Teil von `planning/archive/zem-engine.md` §9: Zem wird
> **ein** Worker-Typ unter mehreren, keine Sonderfunktion.

---

## 0. Auslöser

User-Auftrag (2026-10-12): „Wowbagger sollte so funktionieren, dass man
beliebige Worker laufen lassen kann, z. B. auch einen Hactar oder Vogon als
Worker-Recipe — nicht nur eine Spezialfunktion für Zem."

Präzisierung im Gespräch: **kein volles Spawnen pro Chunk.** Ein Worker ist
ein leichter, synchroner Aufruf — LightLlm-artig —, kein Think-Process.

## 1. Ist-Zustand

- Der Pool kennt **genau einen** Worker: `callWorker()` ruft
  `LightLlmService.callWithUsage` mit dem Recipe aus `workerRecipe`
  (Default `wowbagger-worker`, `engine: jeltz`, `internal: true`). Ein
  Prompt pro Chunk, Antwort = eine Zeile pro Record, geprüft von
  `validateWorkerReply`.
- Das Kosten-Gate (`wowbagger.allowed-models`) prüft das **eine**
  aufgelöste Modell des Worker-Recipes.
- Worker-unabhängig und unverändert bleiben: Claim/Retry-Queue,
  Chunk-Doc-Publish als Commit, Adopt-bei-Resume, Failure-Ledger, Wakeups,
  Merge, Run-RootDir.

## 2. Was „Hactar/Vogon als Worker" im Bulk wirklich heißt

Eine Engine (Vogon, Ford, Marvin) braucht einen Prozess: Zustand, Phasen,
Tool-Schleife, Chat-Verlauf, Lane. Ein leichter Call kann keine Engine
ausführen. Im Bulk will man aber nicht die Engine, sondern das, was sie **pro
Datensatz** tut:

| Gewünscht | Abgedeckt durch |
|---|---|
| ein LLM verarbeitet den Datensatz | LightLlm-Worker (eigenes Profil: Modell, Prompt, Schema) |
| entscheiden, klassifizieren, filtern | Zem-Worker |
| mehrere Schritte pro Datensatz („Vogon pro Zeile") | Script-Worker, der `vance.llm`, `vance.zem` und freigegebene Tools orchestriert |
| ein Script pro Zeile („Hactar als Worker") | Script-Worker — Hactar *ist* Script-Ausführung; im Bulk braucht man nur die Ausführung |

Was nur ein echter Prozess könnte — ein Agent, der pro Datensatz frei mit
Tools arbeitet und nachfragt — ist im Bulk ohnehin fragwürdig
(Seiteneffekte N-mal, niemand beantwortet Rückfragen, Kosten unbeschränkt)
und **nicht Teil dieses Plans** (§9).

## 3. Kernidee: Worker-SPI im Pool

`workerRecipe` darf jedes passende Recipe nennen; welche Strategie läuft,
entscheidet das Recipe:

```java
interface WowbaggerWorker {
    /** Ob diese Strategie das Recipe bedienen kann. */
    boolean supports(ResolvedRecipe recipe);
    /** Einmal pro configure/check/start: auflösen, Gates prüfen. Wirft mit klarer Meldung. */
    PreparedWorker prepare(ThinkProcessDocument run, WowbaggerState state, ResolvedRecipe recipe);
    /** Pro Chunk: genau eine Ausgabezeile pro Eingabe-Record. Thread-safe. */
    List<String> process(PreparedWorker worker, List<String> records, ChunkContext chunk);
    /** Beim Chunk-Commit: gesammelte Nutzung buchen (Default: nichts). */
    default void onCommit(PreparedWorker worker) {}
}
```

Der Pool behält Claim, Commit, Retry, Ledger, Wakeups und Merge; er ruft
`process(...)` statt `callWorker(...)`. Die Zeilen-Prüfung
(`validateWorkerReply`) bleibt im Pool und gilt für jeden Worker gleich.

**Auswahl:**

| Recipe | Worker |
|---|---|
| `engine: zem` | Zem-Worker |
| `engine: hactar` (Script-Profil, §6) | Script-Worker |
| `internal: true`, sonst (heute: `engine: jeltz`) | LightLlm-Worker |
| alles andere (spawnbare Chat-/Strategie-Engines) | **abgelehnt** bei configure/check: „Wowbagger runs light workers only — use a LightLlm profile, a Zem profile or a worker script" |

`wowbagger_status` und der Status-Block zeigen `workerKind`.

## 4. LightLlm-Worker

Der heutige Pfad hinter dem Interface, ohne Verhaltensänderung: ein Call pro
Chunk, Prompt = Task + Records, Modell-Gate wie gehabt.

## 5. Zem-Worker

- `workerRecipe` = Zem-Profil (`engine: zem`).
- `prepare`: `ZemService.prepare(...)` mit dem Profil — Modell, Limits,
  Fragen-Validierung, Drossel. Modell-Gate gegen das aufgelöste
  Entscheidungsmodell. `wowbagger_check` nutzt genau das als Preflight.
- `process`: pro Record ein `decide` mit dem Record als State (JSONL-Objekt;
  `stateSelect` des Profils projiziert), parallel innerhalb des Chunks unter
  der Zem-Drossel (keine Batch-API bei System One).
- Ausgabezeile: `ZemDecisionJson.answers(decision, false)` — optional
  `mergeInto: record` (Struktur-Feld), dann `{...record, "_zem": {…}}`.
- Nutzung: `ZemUsageAccumulator`, `flush()` in `onCommit`.
- `task` (Freitext) ist im Zem-Modus wirkungslos — die Fragen sind der Task;
  `configure` sagt das dem Agenten.
- Durchsatz: gehostet über Threads × Zem-Parallelität, lokal durch die
  Hardware begrenzt (nimble ≈ 4 Entscheidungen/s seriell).

## 6. Script-Worker

### 6.1 Form

- `workerRecipe` = Script-Profil, z. B.:

  ```yaml
  engine: hactar
  internal: true
  params:
    script: _vance/scripts/ticket-triage.js   # Dokument-Pfad, oder:
    # scriptWorkspacePath: triage.js          # Datei im Run-RootDir
    timeoutSeconds: 120                       # pro Chunk
  ```

  Ein Script ohne eigenes Profil-Dokument (vom Agenten im Run-RootDir
  geschrieben) wird über ein Struktur-Feld `workerScript` angegeben; dann
  gilt das Default-Profil `wowbagger-script-worker`.
- Ausführung über den vorhandenen `ScriptActionExecutor`/`GraaljsScriptExecutor`
  — kein Prozess, kein Chat-Verlauf.
- Eingabe: `vance.params.records` (Liste, JSONL-Records als Objekte,
  LINES als Strings), `vance.params.task`, `vance.params.chunk` (Index,
  Startrecord). Ausgabe: Wert des letzten Ausdrucks = Liste gleicher Länge (Objekte → eine
  JSONL-Zeile, Strings → eine Zeile).
- Im Script verfügbar: `vance.llm.*`, `vance.zem.*`, `vance.tools.call`
  (Tool-Oberfläche des Prozesses), `vance.log`, `vance.params`.

### 6.2 Was der Script-Worker anders braucht als heute

1. **Tools: keine Sonderregel** (User-Entscheidung 2026-10-12). Das
   Worker-Script läuft wie jedes prozessgebundene Script mit der
   Tool-Oberfläche seines Prozesses — was es damit tut, entscheidet der
   Aufrufer. Rekursion ist kein Risiko: `wowbagger_start` liefert bei
   laufendem Pool nur den Status, `wowbagger_configure` lehnt bei laufendem
   Pool ab.
2. **Gates *in* den Calls, nicht vor dem Lauf.** Ein Script kann pro Record
   beliebig viele LLM- und Zem-Calls auslösen; ein Modell vorab gibt es nicht.
   Vorschlag: eine `WorkerCallPolicy`, die der Pool in die Script-API
   hineinreicht (nullable, außerhalb von Wowbagger `null`):
   - **vor jedem `vance.llm`-Call:** Modell des Recipes auflösen und gegen
     `wowbagger.allowed-models` prüfen — dasselbe Gate wie beim
     LightLlm-Worker, nur zur Laufzeit;
   - **vor jedem `vance.zem`-Call:** dasselbe gegen das aufgelöste
     Entscheidungsmodell;
   - **nach jedem Call:** Nutzung zählen (Calls, Tokens, Kosten).
   Verletzung = Script-Fehler → Chunk-Fehler mit benanntem Modell. Damit darf
   der Agent Worker-Scripts selbst schreiben, ohne dass das Kosten-Gate
   umgehbar wird.
3. **Budget.** Struktur-Felder `maxCallsPerRecord` (Default z. B. 3) und
   optional `maxRunCostUsd`. Die Policy zählt pro Chunk; wird ein Limit
   gerissen, scheitert der Chunk bzw. der Pool stoppt und weckt den Agenten
   (wie bei Failure-Wakeups).
4. **Zuordnung der Kosten.** `vance.llm`- und `vance.zem`-Calls tragen bereits
   die `processId` des Script-Scopes — mit dem Wowbagger-Prozess als Scope
   landen sie beim Run. Die Policy liefert zusätzlich die Laufsumme für Status
   und Finish-Wakeup.
5. **Timeout pro Chunk** über das Profil (`timeoutSeconds`), danach Retry
   wie bei jedem Chunk-Fehler.

### 6.3 Muster

```js
// route-first: Zem entscheidet billig, ein LLM nur für die unsicheren Fälle
// (Ergebnis = letzter Ausdruck; ein top-level `return` ist ein Syntaxfehler)
vance.params.records.map(rec => {
  const d = vance.zem.decide("ticket-triage", rec);
  if (d.intent.confidence >= 0.8) return {...rec, intent: d.intent.choice};
  return {...rec, ...vance.llm.callForJson("ticket-deep", JSON.stringify(rec))};
});
```

Faustregel fürs Manual: **nur Entscheidungen → Zem-Worker, nur ein LLM pro
Chunk → LightLlm-Worker, mehrere Schritte oder Mischung → Script-Worker.**

## 7. Gates zusammengefasst

| Worker | Gate vor dem Lauf (configure/check/start) | Gate zur Laufzeit |
|---|---|---|
| LightLlm | Modell des Profils gegen `wowbagger.allowed-models` | – |
| Zem | Entscheidungsmodell gegen `wowbagger.allowed-models`, Profil-Validierung | – |
| Script | Script auffindbar und nicht leer | jedes Modell pro Call gegen `wowbagger.allowed-models`; `maxCallsPerRecord`, `maxRunCostUsd` |

Alle fail-closed, Allowlist **ohne** Think-Process-Scope gelesen (unverändert —
der Agent kann sich nicht selbst freigeben).

## 7a. Engine-Command: Worker umstellen

User-Wunsch (2026-10-12): das Ziel-Recipe per Engine-Command umstellen, ohne
den Agenten zu bemühen.

```
//wowbagger worker                 → zeigt Worker-Recipe, Worker-Typ, aufgelöstes Modell, Freigabe
//wowbagger worker <recipe>        → setzt workerRecipe (nur bei gestopptem Pool)
//wowbagger worker <recipe> --check→ nur prüfen, nichts setzen
//wowbagger worker --script <path> → Script-Worker mit Default-Profil (setzt workerScript)
```

- **Dieselbe Prüfung wie `wowbagger_configure`:** Recipe auflösen, Worker-Typ
  wählen (nicht-leichte Recipes ablehnen), `prepare` des Workers samt Gates.
  Eine Ablehnung nennt den Grund (Modell nicht freigegeben, Profil ungültig,
  verbotenes Tool) und ändert nichts.
- **Nur bei gestopptem Pool.** Läuft der Pool, lehnt der Command ab und nennt
  `//wowbagger stop` bzw. `wowbagger_stop`. Ein Wechsel mitten im Lauf würde
  Chunks mit zwei verschiedenen Workern mischen; wer den ganzen Lauf mit dem
  neuen Worker will, startet mit `force: true` neu.
- **Wirkung:** setzt `workerRecipe` (bzw. `workerScript`), aktualisiert
  `resolvedWorkerModel`/`workerKind`, persistiert die Struktur und schreibt
  eine `[pool]`-Notiz in den Chat-Verlauf, damit der Agent beim nächsten
  Turn sieht, dass der Mensch den Worker gewechselt hat. **Kein Wakeup** —
  der Agent muss nicht reagieren.
- **Serialisierung:** die Lese-Verben (`state`, `info`) laufen bewusst ohne
  Lane (`runsOnLane=false`). Der neue Unter-Befehl **schreibt** die Struktur,
  die auch die Agenten-Tools schreiben. Er geht deshalb über eine
  Pool-Service-Methode (`setWorker(process, …)`), die unter dem Pool-Lock
  prüft, setzt und persistiert — derselbe Weg wie `configure`. Damit braucht
  der Handler keine Lane und bleibt auch hinter einem hängenden Agenten-Turn
  bedienbar. **Entscheidung offen (F4):** reicht der Pool-Lock, oder soll der
  schreibende Unter-Befehl doch auf der Lane laufen (dann eigenes Verb,
  z. B. `//wowbagger-set`, weil `runsOnLane` pro Handler gilt)?
- Shooty-COMMAND-Guards greifen wie bei jedem Engine-Command.
- Konsequenterweise kommen mit derselben Mechanik auch `//wowbagger stop`
  und `//wowbagger start` in Frage (Pool bedienen ohne Agent) — **nicht** Teil
  dieses Plans, nur als naheliegende Erweiterung notiert.

## 8. Phasen

| Phase | Inhalt |
|---|---|
| **W0** | Worker-SPI einziehen, LightLlm-Worker als erste Implementierung — **keine Verhaltensänderung**, bestehende Wowbagger-Tests grün; Auswahl + Ablehnung nicht-leichter Recipes in configure/check |
| **W1** | Zem-Worker: pro Record, Accumulator, `prepare` als Preflight, Zeilenform, `mergeInto` |
| **W2** | Script-Worker: Profil/`workerScript`, eingeschränkte Tool-Oberfläche, `WorkerCallPolicy` (Laufzeit-Gate + Zählung) in `vance.llm`/`vance.zem`, Budget-Felder, Timeout |
| **W2b** | Engine-Command `//wowbagger worker …` (§7a) — kann direkt nach W0 kommen, weil er nur die Auswahl-/Prüflogik nutzt |
| **W3** | Spec-Update `wowbagger-engine.md`, Agent-Prompt/Manual (welcher Worker wann), QA: ein Livetest pro Worker-Typ (LightLlm besteht, Zem gegen nimble/Jev, Script mit route-first) |

## 8a. Umsetzung — Abweichungen vom Plan

- **W0** (`62f7b8c18`): SPI in `wowbagger/worker`; der Worker sieht nie die
  ganze `WowbaggerState`, nur einen schmalen `WorkerSpec` (kein Paket-Zyklus).
  Gate: `prepareWorker` (vor dem Lauf, für Worker mit festem Modell).
- **W1** (`85a9e6448`): Zem-Worker **sequentiell im Chunk** statt parallel —
  die Parallelität ist die Thread-Zahl, gedeckelt durch die Zem-Drossel; keine
  verschachtelten Thread-Pools. `PreparedWorker.usesTask()`: `task` ist für
  Zem kein Pflichtfeld (Preflight, Start-Tool, Status-Block).
- **W2** (`7f47853fd`): **keine Tool-Einschränkung** für Worker-Scripts
  (User-Entscheidung, §6.2). Neu nur die `ScriptCallPolicy` (Script-Schicht,
  `ScriptRequest.withCallPolicy` → `VanceScriptApi` 16-Arg-Konstruktor), die
  `vance.llm`/`vance.zem` vor jedem Call fragen. `maxRunCostUsd` **nicht**
  gebaut — das Call-Budget (`maxCallsPerRecord`) deckt den Kostenschutz pro
  Chunk; ein Kosten-Deckel pro Run braucht die Ledger-Summe und ist ein
  eigener Schritt. `vance.zem`-Calls aus Scripts buchen pro Call (kein
  Accumulator).
- **W2b** (`70b20184f`): `//wowbagger worker` mit `--check`, `--script`,
  `default`; Wechsel hinterlässt `[pool]`-Notiz ohne Wakeup.
- **W3**: Prompt-Abschnitt „Choosing the worker" + Manual
  `wowbagger-workers`, Spec §6a/§7/§9, Readme, `agent/subsystems.md`;
  Livetest `WowbaggerWorkersLiveTest` (manual, Ollama/nimble) geschrieben,
  Lauf ausstehend.

## 9. Verworfen

- **Prozess-Worker (gespawnte Engine pro Chunk).** Erwogen als dritte Klasse,
  verworfen (Gespräch 2026-10-12): pro Chunk ein Think-Process mit
  Chat-Verlauf, Lane und Engine-Lauf ist schwer und teuer, bringt eine Reihe
  eigener Probleme mit (Eltern-Benachrichtigung flutet den Agenten,
  `BLOCKED`-Rückfragen ohne Mensch, Rekursion, Prozess-Massen,
  Crash-Konsistenz laufender Child-Prozesse, Kosten-Zuordnung) und wird im
  Bulk kaum gebraucht — die Bedürfnisse dahinter decken LightLlm, Zem und
  Script ab (§2). Falls ein Fall auftaucht, der wirklich einen Agenten pro
  Datensatz braucht, ist das eher ein Magrathea-Workflow mit Fan-out als ein
  Wowbagger-Run.
- **Script-Freigabe per Pfad-Allowlist.** Der Agent schreibt Worker-Scripts
  oft selbst; eine Pfad-Freigabe wäre Selbstfreigabe. Das Kosten-Gate sitzt
  deshalb in den Calls (§6.2).

## 10. Offene Entscheidungen

- **F1 — Script-Profil-Engine:** `engine: hactar` für Script-Profile (Hactar
  ist die Script-Engine; das Recipe wird dann nie als Prozess gespawnt, weil
  `internal: true`) oder ein eigener Marker (`kind: script-worker`)?
  Empfehlung: `engine: hactar` + `internal: true`, analog zu `engine: jeltz`
  bei LightLlm-Profilen.
- **F2 — Default `maxCallsPerRecord`:** Vorschlag 3 (route-first braucht 2).
- **F3 — Reihenfolge:** W0 → W1 → W2 wie oben, oder W2 vor W1, weil der
  Script-Worker Zem schon mit abdeckt (über `vance.zem`)? Empfehlung: W1
  zuerst — der direkte Zem-Worker ist der einfache, schnelle Massenpfad und
  braucht keine Laufzeit-Gates.
- **F4 — Serialisierung des schreibenden Commands** (§7a): Pool-Lock
  (Empfehlung) oder Lane.
