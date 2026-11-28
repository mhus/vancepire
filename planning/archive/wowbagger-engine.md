# Wowbagger Engine — Bulk-Verarbeitung über LightLlm-Worker

> Status: **DRAFT / Planung** — noch nichts gebaut. Produkt-Wahrheit wird
> später `specification/public/wowbagger-engine.md` (alle Fragen in §12
entschieden); dieses Dokument ist Design-Plan und
> Design-Historie (warum, verworfene Wege, Phasen).
>
> Codename nach Repo-Konvention: **Wowbagger** — im H2G2-Universum ist
> Wowbagger der unendlich langlebige Außerirdische, der sich vorgenommen hat,
> alphabetischer Reihenfolge** zu beleidigen. Passend: eine Engine, die
> große Mengen gleichförmiger Datensätze stückweise, geordnet und
> unerbittlich abarbeitet — mit Commit-Protokoll statt Zorn.

---

## 0. Auslöser

- User-Auftrag (Session 2026-10): Engine für **Bulk-/Chunk-Verarbeitung**
  großer Datenmengen. Die einzelnen Datensätze laufen **nicht** durch eine
  Pipeline-LLM-Engine, sondern direkt an Light-Worker. Mehrere Worker
  gleichzeitig, ein Controller-Agent mit Sleep-Timer, Chunks werden
  vergeben, Antworten abgeholt und gespeichert; jeder fertige Chunk wird
  in der Chat-History vermerkt, damit `continue` dort anknüpfen kann.
- Quellen und Ziele: **workspace, client, documents** — dafür brauchen wir
  eine Abstraktion der Datenquellen/-ziele („Ggf. durch das file target
  system, erweitert um den target type 'project'" — dazu §5, dort
  bewusst anders entschieden).
- Eingabeformate: **CSV, Lines, JSON, JSONL** — ein Record-Format, gelesen
  als Stream.
- Bonus-Auftrag: Prüfen, ob `doc_*`-Tooling/DocumentService Streaming
  bietet (Append als Stream, Read parts als Stream) — Befund in §8.

- **Grounding aus der Praxis:** das Projekt `multi-agent-humanization/
  analysis` (Judge-Notebooks, ~168k JSONL-Verdicts in `judge_cache/`,
  Laufzeiten bis 3 Tage) implementiert dieses Muster bereits ad hoc —
  content-hash-keyed Verdict-Cache, `ThreadPoolExecutor` + `as_completed`,
  `retry_failed`/`force`-Modi. Wowbagger ist die Produktisierung dieses
  Patterns; die Record-Hash-Keys (§6.2) sind direkt daraus gelernt.
- **Entscheidung (Session 2026-10):** Input/Output laufen **immer über den
  Workspace** — Dokumente und Client-Dateien werden per Import-Adapter
  einmalig hineinkopiert; fertige Chunks werden **pro Chunk als Dokument
  publiziert** (Lade-/Publikations-Mechanismus §5). Das ersetzt die
  ursprünglich geplanten drei Target-Kinds und den Payload-Spool.
- **Pivot (Session 2026-10, nach dem ersten Live-Test):** Wowbagger wird ein
  **Ford-Stil Chat-Agent** — LLM-Loop mit vollem Toolset plus eigenem kleinen
  `wowbagger_*`-Toolset zur Selbststeuerung — über einer **mechanischen
  Thread-Liste** und einer **Struktur**. Der erste mechanische L1a-Bau
  (Engine mit Boundary-Controller und fail-closed Init aus Recipe-Params)
  scheiterte genau an dem Punkt, den nur ein Agent löst: Der User sagt
  „Datei document unter /train.parquet" — ein Parameter-Validator kann
  nichts damit anfangen, ein Agent hätte das Parquet angesprochen,
  konvertiert oder abgelehnt. Design siehe §4a.
## 1. Use-Cases

Die Use-Cases sind Entscheidungs-Instanz für die offenen Design-Fragen —
jeder muss mindestens eine Frage aus §12 scharf machen, sonst fliegt er raus.

| # | Use-Case | Entscheidet |
|---|----------|-------------|
| U1 | **CSV-Enrichment**: 10k-Zeilen-CSV im Workspace, pro Zeile eine LLM-Klassifizierung, Ziel dieselbe CSV + neue Spalte | Ordnungs-Pass (O1): CSV-Spaltenordnung muss erhalten bleiben, auch bei Out-of-Order-Completion. `recordsPerChunk`-Tuning. |
| U2 | **JSONL-Tagging**: Log-/Transkript-JSONL → JSONL out, pro Record Tags/Summary | Der Default-Fall: Out-of-Order ist gratis, kein Ordnungs-Pass nötig. Legt fest, was „einfach" heißt. |
| U3 | **Dokument → Dokument**: Alert-/Transkript-Dokument im Projekt als Quelle, Ergebnis als Report-Dokument | Import-/Publish-Adapter statt Streaming (§5); O2 entschieden: Publish pro Chunk, Merge am Ende. |
| U4 | **Client-Datei als Quelle**: lokale Datei auf der Foot → Ergebnis im Workspace | Copy-in beim Start vs. echtes Client-Streaming (O3). |
| U5 | **Schema-Output**: Dedup/Extraktion mit validiertem JSON pro Record | Nutzt den LightLm-Schema-Loop als Worker-Quarantäne; Output-Schema kommt aus dem Setup-Controller-Call. |
| U6 | **Dataset-Judge/-Transform** (grounding: `multi-agent-humanization/analysis`): Transkripte in großem Stil bewerten/umstellen, Laufzeiten bis 3 Tage | Stop/Resume über Tage, Worker-Resize zur Laufzeit, Re-Run-Modi (`retryFailed`/`force`), Record-Hash-Keys — Langlauf-Regeln §4, Idempotenz §6.2 |
| U7 | **NL-Task → Run**: „Dokument /x durcharbeiten, pro Zeile Ich-Bezug bewerten, Output ‚entscheidung,originale zeile‘, 5 Threads, Chunks von 100, speichere nach /y“ — und: „JSONL von https://…, pro Datensatz Kunde/Verkäufer neu sortieren“ | Setup-Controller parst NL → RunSpec; Validator fragt Fehlendes **vor** dem Start nach (harte Phase §4); URL als vierte Import-Art (§5); Output-Format per-Run aus der Anforderung (O1) |

## 2. Kernidee in einem Satz

> **Wowbagger ist ein Ford-Stil Chat-Agent über einer mechanischen
> Thread-Liste (§4a):** Der Agent denkt, spricht und werkzeugt — Setup,
> Analyse der Eingabestruktur, Steuerung von Threads; die Mechanik
> (Thread-Rotation, Chunk-Commit, Retry) läuft ohne LLM und weckt den
> Agent an definierten Punkten.

## 3. Einordnung im Engine-Kosmos

- **Think Engine** `wowbagger` in der Registry, implementiert in
  `vance-brain/.../wowbagger/`. Damit gratis: Lane-Serialisierung,
  Suspend/Resume, `summarizeForParent`, Resume nach Brain-Restart,
  Engine-Commands.
- **Recipe** `wowbagger` (spawnbar) konfiguriert sie; Worker-Profile sind
  **separate `internal: true`-Recipes** (Benjy-Konvention: Controller-Slots
  = `internal:true`-Profile). Der Standard-Recipe-Selector ignoriert sie.
- **State in `engineParams.wowbaggerState`** (analog `benjyState`): Cursor,
  RunSpec, Cursor, Chunk-Ledger, Results-Referenzen, Failures,
  Worker-Config. Der Zustand
  ist der Cursor + das Chunk-Ledger (§6).
- **Hierarchie**: per Recipe sowohl Top-Level (User-Chat, `continue`) als
  auch Sub (Vogon-Phase, Damogran-artige Batches) nutzbar — Engine-Code
  bleibt hierarchie-agnostisch (think-engines §7a).

## 4. Architektur v1 (überholt durch §4a)

Die ursprüngliche Architektur — mechanische Wave-Engine mit Boundary-
Controller, fail-closed RunSpec-Init aus Recipe-Params, Fehler-Politik
(Chunk-Retry, dann fail-fast-pause via BLOCKED), Batch-Journal und
Budget-Checkpoints — ist in §4a zum größten Teil überholt:

- **Bleibt gültig:** Fehler-Ebenen (Resilient-Kette → Chunk-Retry →
  erschöpftes Budget als Fail — nur dass dann nicht geparkt wird,
  sondern der Pool den Agenten weckt, der entscheidet); Workspace-Spool-
  Regeln; Progress-Notizen (jetzt Wakeup-Texte im Chat); Langlauf-Regeln
  (tolerantes loadState, nicht-blockierender Budget-Checkpoint — jetzt
  Agenten-Sache im Wakeup-Turn).
- **Ersetzt:** Boundary-Controller-Slot, Wave-Batching, Sleep-Timer als
  Pending-Drain-Punkt (Wakeups sind die neuen Boundary-Punkte), die
  RunSpec-PARSE/-VALIDATE-Gate-Phase (der Agent macht das konversationell
  mit file_read + wowbagger_configure; die frühere U7-Anforderung „fragen
  bevor er beginnt" ist jetzt eine Frage im Chat).

Die Zeilen darunter sind die Design-Historie der v1-Engine; das baute
liegt in git und Teile davon wandern in den Pool.

## 4a. Architektur-Revision (Pivot): Agent + Thread-Liste + Struktur

Die Architektur dreht sich um: nicht Engine-Mechanik mit LLM an den Rändern,
sondern **ein LLM-Chat-Loop (Ford-Stil) über einer mechanischen
Arbeitsschicht**. Drei Bauteile:

1. **Der Agent (Engine, Ford-Adapt):** nimmt User-Input an, denkt nach,
   antwortet — mit dem **vollen Toolset** (file_*, doc_*, exec_* …) plus
   einem kleinen eigenen `wowbagger_*`-Toolset zur Selbststeuerung
   (`wowbagger_configure`, `wowbagger_start`, `wowbagger_stop`,
   `wowbagger_set_threads`, `wowbagger_status`; gated über
   `requiresEngineRoles("wowbagger")`, für andere Engines unsichtbar).
   **Status ist Teil des Prompts**: welche Daten vorliegen, ob ready oder
   laufend, Pointer, Threads, Fehler — pro Turn frisch aus der Struktur
   gerendert. Kein Skills-Mechanismus *(überholt 2026-10-13: Wowbagger trägt Skills wie Ford — aktive Skills, Wort-Trigger auf echter User-Eingabe, nie auf Pool-Wakeups, „Available skills“; skills.md §4g)*; Recipe-Params (z.B. Sprache) laufen
   wie bei Ford über den Standard-Render-Kontext. Als Worker spawnbar
   (Ford-Semantik: natural stop, Reply-Channel, maxIter-Backstop).

2. **Die mechanische Thread-Liste (`WowbaggerPool`):** hält Worker-Threads,
   **immer vorhanden, ggf. mit 0 Threads**. Jeder Thread rotiert Chunks:
   Fenster am Pointer atomar claimen → LightLm-Worker-Call → Chunk-Doc
   publizieren (atomarer Commit, unverändert aus L1a) → nächster. Die
   Steuerung (gewünschte Thread-Zahl, Chunk-Größe) liegt beim Agenten.
   **Wakeups an den Agenten:** alle N Datensätze (N in der Struktur
   gesetzt), bei Fertigstellung, beim Pool-Start — als Pending-Message
   auf der Lane des Agenten (Auto-Wakeup), im Prompt als Status-Event
   gerendert.

3. **Die Struktur (`wowbaggerState`, persistiert):** alles, was zum Rotieren
   gebraucht wird — Chunk-Größe, Anzahl Threads (aktiv), **gewünschte**
   Anzahl Threads, abgearbeitete Datensätze, vergebene Datensätze
   (Pointer), Ausgabe-Struktur, **Eingabe-Struktur** (wie ein Datensatz
   gelesen wird — Format; **der Agent analysiert die Quelle mit file_read
   und setzt das**), Output-Doc, Wakeup-Intervall, Fehler-Ledger.

Was aus L1a unverändert übernommen wird: Chunk-als-Fenster über der
Workspace-Datei, Doc-Create als Commit, Adopt-bei-Resume, Retry im Pool,
Merge am Ende, Worker-Reply-Validierung, Record-Formate LINES/JSONL.
Was fällt: der Boundary-Controller-Call (ersetzt durch Wakeups), das
fail-closed Init aus Recipe-Params (ersetzt durch konversationelles Setup:
der Agent importiert/konvertiert die Quelle selbst — doc→Workspace ist
Agenten-Arbeit mit den normalen Tools), die Wave-Batching-Loop auf der
Lane. Die Lane des Agenten bleibt zwischen Wakeups frei — Steuer-Latenz
ist damit eine User-Nachricht, kein Batch-Boundary (Risiko 1 entfällt).

### 4a.1 Erweiterungen aus dem Live-Betrieb (2026-09-16, alle gebaut)

Drei Erweiterungen, die aus dem ersten echten Run und Kostensicherheit folgen:

- **Worker-Modell wählbar:** `workerRecipe` in der Struktur (Default: gebündeltes
  `wowbagger-worker`-Profil, fast-Tier). Der Agent zeigt einen Run auf ein
  projekt-lokales `internal: true`-Profil, um die Worker-Cost-Klasse zu wählen —
  Recipe-Cascade (project → _tenant → bundled) gilt.
- **Modell-Gate (fail-closed):** der Pool resolviert das Worker-Modell so, wie der
  LightLm-Call es tun würde (Recipe → `params.model` → Alias-Cascade), persistiert
  es als `resolvedWorkerModel` und verweigert `configure`/`start`/`reRunFailed`,
  wenn es nicht auf der Operator-Allowlist steht (Setting
  `wowbagger.allowed-models`: komma-separiert, `*`-Wildcards, gegen
  `providerInstance:modelName` oder nackten Modellnamen). **Bewusst ohne
  Think-Process-Scope gelesen** — der Agent könnte sich sonst via `setting_set`
  ein Prozess-Setting schreiben und das Gate selbst aufmachen. Kein Setting =
  nichts freigegeben (fail-closed). Die Freigabe selbst ist konversationell:
  Verweigerung nennt Modell + Allowlist, der User entscheidet.
- **Fehler-Wakeup mit Cooldown + Failure-Counter:** `failureCooldownSeconds`
  (Default 300) drosselt Failure-Wakeups pro Run; `failureCount` zählt jeden
  fehlgeschlagenen Chunk (auch unterdrückte), resetbar durch den Agenten
  (`resetFailureCount` oder implizit via Re-Run) — die Ack-Semantik.
- **Heartbeat:** `wakeEverySeconds` (Default 0 = aus) — solange der Run grinds
  und keine anderen Wakeups kommen (Progress/Failure aktualisieren die Basis),
  schickt der Runner-Tick einen Check-in-Wakeup. Für lange schweigende Strecken
  (Provider-Stalls, langsame Chunks).
- **Niemals Worker-Threads interrupten** (E2E-Lektion 2026-09-17): Der erste
  Surplus-Kill per `Thread.interrupt()` (Thread-Reduktion / Stop) vergiftet jede
  folgende MongoDB-Operation des Threads ("Interrupted waiting for lock") — der
  Worker stirbt mitten im Chunk, der Claim bleibt als Waise in der Wave und der
  Run finishete mit 16/20 Records + 2 Gaps. Korrektur: Reduktion setzt nur ein
  kooperatives `retire`-Flag (Worker beendet seinen aktuellen Chunk, committet
  und exitet am Loop-Top), die Drain-Bedingung verlangt zusätzlich eine leere
  Wave, und der Runner-Tick requeued verwaiste Wave-Chunks (Crash-Selbstheilung,
  attempts++ pro Requeue; erschöpftes Budget → Failure-Ledger statt Endlos-Loop).
  Nebeneffekt der E2E-Sitzung: das Result-Doc trägt jetzt denselben Format-Suffix
  wie die Chunks (`result.jsonl` / `result.txt`).
- **Root-Cause in Fehlermeldungen** (Live-Lektion 3): Der Chain-Wrapper
  („All 1 chat-model chain entries exhausted") versteckte die echte Ursache —
  ein Provider-400, weil `maxTokens: 2000000` vom Coding-Proxy auf die
  Context-Länge (512k) geklemmt wurde und Input+Output > Context jeden Call
  tötete. Der Agent las „Provider down" statt „mein Output-Cap ist kaputt".
  Zwei Fixes: `describeError()` hängt die tiefste Cause an Ledger/Wakeup
  (diagnose-fähig ohne TRACE-Log), und der Worker-Recipe pinnt `maxTokens:
  32768` — groß genug, dass kein Chunk-Reply truncatiert, weit unter jedem
  Context-Fenster. **maxTokens ist ein Output-Cap, kein Kontext-Ersatz.**
- **Quellen-Backup opt-in** (2026-09-17, Pod-Wechsel-Risiko): Workspace ist
  bewusst Pod-lokal (EphemeralHandler), Dokumente überleben. Chunk-Docs und
  Result sind Dokumente — verloren geht nur die Quelldatei. Statt
  Default-Auto-Backup (Single-Pod unnötig): `sourceBackupMb` in der Struktur
  (0 = aus, Default); der Agent schlägt einmal vor (Status-Block zeigt
  `source backup: off`), der User entscheidet. Backup = Doc
  `_wowbagger/<run>/source.*` bei start() (Schwellwert, überschrieben);
  fehlt die Datei beim Resume → automatisches Restore aus dem Backup-Doc
  (immer, flag-unabhängig — ein existierendes Backup zurückzuspielen ist
  immer richtig). Zu groß: Warnung statt Backup.
- **Input-Contract (Kanon-JSONL):** bei `inputFormat: jsonl` validiert der
  Pool jeden geclaimten Record als JSON-Objekt — **vor** dem Worker-Call,
  damit deterministcher Müll kein Provider-Budget verbrennt. Der Fehler
  nennt Chunk und Record-Nummer.
- **Run-RootDir in der Struktur** (Live-Lektion 2, nach `tmp-4`-Quellverlust):
  `workTargetName` — der persistente RootDir des Runs
  (`wowbagger-<ProzessId-Präfix>`, `deleteOnCreatorClose=false`). Auflösung in
  `ensureWorkRoot`: strukturgesetzt+vorhanden → nutzen (Restart/Resume hält
  denselben Dir); prozessweiter WORK-Target bereits benannt → übernehmen
  (expliziter Pin gewinnt); sonst auto-erzeugen. Der Pool liest die Quelle
  IMMER über `workTargetName` (entkoppelt vom prozessweiten Target), und
  `persist()` pinnt den Run-Root als prozessweites WORK-Target, solange dessen
  `targetName` noch leer ist — die file_*-Tools des Agenten zeigen damit in
  denselben Root. **Ausnahme CLIENT (Foot-Session):** das prozessweite Target
  bleibt CLIENT (direkter Client-Dateizugriff des Agenten), der Agent
  adressiert den Run-Root über den `dirName`-Param der file-Tools.

## 5. Quellen/Ziele: Workspace als einziges Medium, kein WorkTarget-`project`

Vorschlag aus dem User-Auftrag war, das File-Target-System um einen Typ
`project` zu erweitern. **Bewusst anders entschieden:** Das WorkTarget-Layer
lebt von der Wrapper/Backend-Symmetrie (`WorkTargetToolSymmetryTest`,
work-target §4.1: „ein Wrapper, der über die Hälfte seiner Oberfläche lügt,
ist ein Bug"). Ein `PROJECT`-Kind würde `file_*`-Wrapper auf Dokumente
zeigen — aber **foot hat keine Dokumente**, könnte das Backend also nie
implementieren; jeder `file_read`-Wrapper wäre ein Broken-Promise auf einem
der Targets. `DAEMON` war okay, weil es denselben Foot-Backend-Contract nur
über einen anderen Kanal adressiert; Dokumente sind ein anderes
Storage-Substrat.

Stattdessen: **Workspace als einziges Medium** (Session-Entscheid). Die
Engine arbeitet ausschließlich mit Workspace-Dateien; Dokumente und
Client-Dateien sind keine Streaming-Targets, sondern **Import-Adapter**
(einmaliger Pre-Step): doc→Workspace (Export über DocumentService),
client→Workspace (einmaliges Copy-in über die Session — snapshottet den
Client-Zustand und macht Resume deterministisch), url→Workspace (einmaliger
Download; derselbe Snapshot-Gedanke — re-readable ist die lokal gespeicherte
Datei; Damogran-Transport als Vorlage). Was das kauft:

- Die Record-Reader-SPI schrumpft auf Workspace-Datei + Format — kein
  3-Kind-Dispatch, keine Backend-Symmetrie-Fragen.
- „Source muss re-readable sein“ (Resume-Protokoll §6) ist trivial erfüllt.
- Der Payload-Spool stirbt: Ein Chunk ist nur ein **Fenster** über der
  stabilen Input-Datei (`startLine..endLine` + Record-Hashes), jederzeit
  rekomputierbar — kein `chunks/NNN`-File nötig.

```java
interface WowbaggerImport { Path importIntoWorkspace(ImportSpec spec); }
interface RecordReader     { RecordStream open(Path file, RecordFormat format); }
enum RecordFormat          { CSV, LINES, JSON, JSONL }
// Publish: DocumentService.create pro Chunk — kein eigenes Sink-SPI nötig
```

### Lade-/Publikations-Mechanismus

- **Input lazy (pull statt vorab):** Chunk N+1 wird gelesen, sobald ein
  Worker-Slot frei wird (bounded prefetch). Cursor zieht beim Lesen nach;
  Speicherbedarf bleibt konstant (in-flight-Fenster), Langläufe laden nie
  die ganze Datei auf einmal. Batch-Boundaries bleiben als Controller-/
  Pending-Drain-Punkte — aber das Lesen ist slot-getrieben.
- **Output pro Chunk als Dokument:** Ist ein Chunk fertig, wird er als
  Dokument im Run-Folder (`_wowbagger/<run>/results/000123`) **publiziert**
  — Doc-Create ist atomar (eine Mongo-Op), die Publikation ist damit
  zugleich der Commit. Live-Sichtbarkeit gratis (Web-UI/Suche sehen
  fertige Chunks sofort). Ein optionaler Finalize-Merge fügt die Chunk-
  Docs geordnet zu einem Ergebnis-Doc oder Export zusammen. Tausende
  Docs über Langläufe sind für DocumentService Normalmaß; Cleanup läuft
  über die bestehende Projekt-Wartung.
- **Ein-Chunk-Runs:** Nicht alle Daten sind komplex — `recordsPerChunk` =
  alles, `maxWorkers: 1` macht den Run zu einem Batch mit einem Chunk.
  Für diesen Fall darf kein Orchestrierungs-Overhead anfallen: kein
  Boundary-Controller-Call, kein Sleep — direkt Worker → publizieren →
  finalize.

**Benannte RootDir, nicht die per-Process-Temp-RootDir** für die
Workspace-Dateien — Temp-RootDirs sterben mit Creator-Close (Benjy-
Fallstrick), ein Bulk-Job über Stunden darf seine Input-Datei nicht dort
liegen haben. Recipe/Spawn setzt `workTarget` mit `targetName`.
## 6. State & Crash-Consistency — Chunk als Unit of Work

Das Commit-Protokoll wird durch die Workspace-only-Entscheidung (§5)
einfacher: Input ist eine stabile Workspace-Datei, Results leben als
Dokumente in der DB. Diese Regeln:

### 6.1 Atomarität pro Chunk

**Chunk = Fenster, Publikation = atomares Doc-Create.** Der Payload-Spool
entfällt: Ein Chunk ist ein Fenster `startLine..endLine` über der Input-
Datei plus Record-Hashes — jederzeit rekomputierbar. Das Result eines
Chunks wird als **ein Dokument** im Run-Folder angelegt (`create` =
atomar). Es gibt keinen Zustand „halber Chunk“: Doc vorhanden = Chunk
committed, Doc fehlt = Chunk neu feuern. Out-of-Order-Completion bleibt
gratis, und die Ergebnisse überleben sogar einen Workspace-Verlust.

### 6.2 Record-Hash als Idempotizitäts-Key (U6)

Aus dem Praxis-Grounding übernommen: Der **Record-Key ist der SHA-256 über
die Record-Payload plus den Hash des Worker-Prompt-Templates** (Run-Scope —
Template-Wechsel = neue Keys = alle Misses). Publikations-Einheit ist das
atomare Chunk-Doc (6.1); das Chunk-Ledger führt pro Record einen Status
(`done` / `failed` / `skipped-duplicate`). Was das kauft:

- **Dedupe:** derselbe Record kostet nie zweimal LLM-Aufwand — innerhalb
  eines Runs und über Batches hinweg (dort: `conversation_key`).
- **Source-Änderung zur Laufzeit wird natürlich:** geänderte Records haben
  neue Keys = Miss = redo; unveränderte bleiben Hits. Der Merge läuft über
  die aktuelle Source-Ordnung und reported fehlende Keys, statt an einem
  harten Source-Hash-Gate zu scheitern.
- **Re-Run ist ein Modus, kein Sonderweg:** `retryFailed` (fehlgeschlagene
  Records neu, wie `retry_failed`), `force` (Ergebnisse ignorieren),
  neuer Prompt = neuer Run über dieselbe Source mit anderem Template-Hash.
- **Crash-Recovery feingranularer:** Der Wiederholungsaufwand bleibt das
  in-flight-Fenster (6.4), aber bereits vorhandene Records im selben Chunk
  kosten nie erneut.

Cross-run-Cache (dieselbe Source + Template in einem **neuen** Process
wiederverwenden, wie die `judge_cache` über Notebook-Iterationen) ist bewusst
**nicht v1** — per-Run-Ordner; Variante bei O5.

### 6.3 Zweiphasig: Doc zuerst, Mongo-Ledger danach

Mongo-Ledger ist der Index, das Chunk-Doc ist der Commit-Point:

```
1. Fenster lesen (lazy, slot-getrieben)        → Chunk-Kandidat
2. Worker-Call (LightLm, off-lane)
3. Chunk-Doc anlegen (DocumentService.create)  → Chunk committed (atomar)
4. wowbaggerState in Mongo updaten             → Ledger aktuell
```

Crash zwischen 3 und 4 ist die **einzige** Crash-Lücke und reparabel:
Resume macht einen Reconcile, **Doc-Präsenz ist die Wahrheit über den
Inhalt, Mongo der Index.** Doc da, Ledger pending → adoptieren. Ledger
done, Doc fehlt → demontieren, neu dispatchen (kostet einen redundanten
LLM-Call, keinen Datenverlust).

Der Cursor rückt nur über die **zusammenhängende committed-Präfixe**
vor; Out-of-Order-Ergebnisse hinter der Lücke bleiben publiziert, bis die
Lücke schließt — der Merge wartet auf die geschlossene Präfixe.

### 6.4 Verlust-Grenzen
- **Pod-Wechsel**: Workspace überlebt über die Drain-Snapshot-Maschinerie
  (derselbe Mechanismus, der Project-Rename über Pods trägt); Resume landet
  auf dem Pod, der das Projekt hält.
- **Workspace trotzdem weg** (Pod-Disk ungesnapshottet verloren): Cursor
  Ergebnisse liegen in der DB und sind sicher; verloren ist nur die
  Input-Datei, die über den Import-Adapter aus ihrer Herkunft (Dokument /
  Client-Datei) neu importiert wird. Der Cursor bleibt gültig, weil er nur
  über committedes gezogen ist (6.3).
- **Maximaler Wiederholungsaufwand bei jedem Crash-Typ**: das in-flight-
  Fenster, also **maximal `maxWorkers` Chunks** plus evtl. ein Batch. Nie
  der ganze Job, nie „unklar" — nach dem Reconcile ist der Zustand total
  definiert. Preis: idempotente Redo-Kosten in Quota.

### 6.5 Merge/Finalize ist idempotent
Der finale Merge (Chunk-Docs → Ergebnis-Doc oder Export) ist ein Full-Write
und damit selbst idempotent — bleibt er hängen, läuft er neu, ohne
doppelte Zeilen produzieren zu können. Nebenbei der Grund, warum kein
Live-Append am DocumentService (§8): Full-Replace am Ende macht die
ganze Fehler-Ecke flach — die Chunk-Docs selbst sind ja längst publiziert
und einzeln sichtbar.

### 6.6 Variantenpunkt für später (nicht v1)
Ergebnisse liegen als Docs in der DB; der Workspace hält nur die Input-
Datei. Der verbleibende Durability-Punkt ist der Chunk-Ledger in
`engineParams` — für sehr große Jobs wäre der saubere zweite Schritt, ihn
in eine eigene Mongo-Collection zu heben (Reconcile dann collection-only).
Erst wenn ein realer Job diese Größe erreicht; bis dahin ist der
Cross-run-Cache (O5) der wertvollere Ausbau.

## 7. Suspend/Resume/Continue

- **Suspend** (Pod-Shutdown, Lease-Verlust, Session-Cascade): Halt am
  nächsten Batch-Boundary; in-flight Worker-Calls werden noch eingesammelt
  oder verworfen (Results ohne Doc → Redo beim Resume).
- **Resume**: Reconcile nach 6.3 (Doc-Präsenz vs. Ledger), Source reopen,
  bis Cursor spulen, weiter.
- **`continue` aus der Chat-History**: die Interim-Notizen pro Batch (§4)
  sind die Anknüpfungspunkte — ein neuer Turn liest den Stand, der Cursor
  persistiert. Da Sources re-readable sein müssen (§5), ist ein Continue
  nach beliebig langer Zeit korrekt.
- **Pause**: nutzt den Sleep-Pfad — das Halt-Flag wird am Batch-Boundary
  gelesen.
- **Fail-BLOCKED:** siehe Fehler-Politik (§4) — der Resume-Turn läuft über
  den Controller, mit `retryFailed`-Semantik.


## 8. Bonus-Befund: `doc_*`-Streaming

Geprüft an `DocumentService` (vance-shared) und dem Doc-Tool-Package
(vance-brain/tools/document). Ergebnis gemischt:

- **Read: intern ja, API halb.** Intern ist der Service komplett
  stream-orientiert (`openMountedContent` → `InputStream`,
  `learnKindWhileStreaming`, gzip-Pipe über `PipedInput/OutputStream`), aber
  die Service-API liefert `String readContent(doc)`. Fenster-Paging gibt es
  auf Tool-Ebene: `doc_read_lines(startLine, maxLines)` und `doc_read`
  (startLine/maxLines). **Für Wowbagger-DOCUMENT-Quellen reicht das**:
  zeilenweises Durchpageren ist Record-Streaming für LINES/CSV/JSONL. Ein
  echter `InputStream`-Accessor am Service wäre eine kleine, saubere
  Ergänzung — Kandidat für L3, kein Blocker.
- **Append als Stream: existiert nicht.** Alle Schreibpfade sind
  Full-Replace (`create`/`update`/`createOrReplaceBinary` →
  `ContentWriteResult`) — auch intern schreibt der InputStream-Pfad ganz neu
  ins Storage. Append nachzubauen ist teuer: Versionierung (`lineageId`),
  ETag/`If-Match`, `documents.changed`, WebDAV-Mirror und Kind-Validierung
  stehen alle auf Whole-Body-Semantik; ein workpage-YAML per Text-Append
  füttern hieße, Broken-Documents zu bauen. JSONL wäre das einzige
  append-tolerante Kind. **Konsequenz:** Workspace-Datei als Arbeitsmedium,
  Chunk-Ergebnisse als Docs publizieren (§5), Merge per Full-Write. Ein etwaiges
  `doc_append` wäre ein eigenständiges Feature (Append-API +
  Kind-Kompatibilitäts-Gate), nicht Wowbagger-Infrastructure.

## 9. Verworfene Alternativen

| Alternative | Warum verworfen |
|---|---|
| **Frei loopender LLM-Controller** (ungebundene Tool-Loop, pro Chunk) | Unvorhersehbar, zweite Fehlerquelle, Token-Grab. Beschlossen stattdessen: schema-gebundener Controller-Slot pro Batch-Boundary mit mechanischem Fail-safe und read-only Diagnosen (§4) — der Controller bleibt ein LLM, aber gebunden. |
| **WorkTarget um Kind `PROJECT` erweitern** | Bricht die Wrapper/Backend-Symmetrie — foot hat keine Dokumente, jeder `file_*`-Wrapper wäre auf einem Target ein Broken-Promise. Dokumente sind ein anderes Storage-Substrat; eigenes SPI (§5). |
| **Ein einziges Append-Log (WAL) statt per-Chunk-Files** | Braucht Truncate-on-Resume am letzten validen Frame + Reconcile-Pass über die ganze Datei; per-Chunk-Files geben Out-of-Order-Completion gratis und sind POSIX-atomar ohne Framing-Protokoll. |
| **Failure-Akkumulation als Default** (weiterlaufen, Fehler sammeln) | Systematische Fehler (kaputter Prompt, Schema-Mismatch) fielen erst nach Tausenden nutzloser Calls auf. Fail-fast-pause ist der Default; `onError: continue` ist opt-in (§4). |
| **Streaming-Targets direkt** (Doc-/Client-Streaming statt Workspace) | Drei Target-Kinds mit je eigener Streaming-Semantik wären der Komplexitäts-Treiber gewesen. Workspace-only + einmalige Import-Adapter sind einfacher und machen den Payload-Spool überflüssig (§5). |
| **Live-Append ins Zieldokument** | Keine Append-API am DocumentService, und Whole-Body-Semantik überall (§8). Der Merge am Ende ist idempotent (6.5); Live-Sichtbarkeit kommt stattdessen aus dem Publish-pro-Chunk (§5), nicht aus Doc-Append. |
| **Spawns pro Chunk/Record statt LightLlm-Calls** | Spawn-Lifecycle, Lane-Lock, Chat-History-Schreiben pro Datensatz ist der Overhead, den LightLlmService existiert, um zu vermeiden (light-llm §1). Ein Worker ist hier bewusst keine Engine-Instanz. |
| **Chunk-Ledger in eigener Mongo-Collection** | v1-Overkill; `engineParams.wowbaggerState` reicht bei Doc-Präsenz als Inhalts-Wahrheit. Als Variantenpunkt notiert (6.6). |

## 10. Risiken & Bau-Hinweise

Aus der Design-Einschätzung (2026-10): Die Risiken sind **operativ, nicht
architektonisch** — alle bekannt, keines blockiert den Bau, alle gehören in
den Bau-Plan, bevor die Spec sie glättet:

1. **Steuer-Latenz im langen Turn (Halt-Granularität):** Der Loop hält die
   Lane; Steers — inklusive „STOPP JETZT“ — werden erst am Batch-Boundary
   konsumiert, bei großen Batches sind das Minuten. **Bau-Hinweis:**
   Halt-Check nach **jeder Chunk-Completion** (im Worker-Sammel-Thread),
   nicht nur am Batch-Ende. Ein Check zwischen zwei Chunks kostet nichts,
   Antwortzeit kostet der fehlende.
2. **Doc-Event-Sturm:** Jeder Chunk-Publish feuert `documents.changed` an
   alle Subscriber — bei Tausenden Chunks über Tage und offenem Cortex-Tab
   ist das eine Live-Push-Flut. **Bau-Hinweis:** Run-Folder
   (`_wowbagger/<run>/`) vom documents-Push ausnehmen oder drosseln;
   ebenso die Versionierung pro Chunk-Write klären. Sonst frisst die
   Live-Sichtbarkeit (O2) ihren eigenen Vorteil.
3. **Provider-Realität statt angenommener Parallelität:** `maxWorkers`
   gegen ein Provider-Rate-Limit produziert 429-Hagel, den die
   Resilient-Kette mit Backoff frisst — effektive Parallelität ist
   provider-limitiert. **Bau-Hinweis:** Der QA-Dauerlauf (L4) misst
   Durchsatz/Fehlerrate je Worker-Zahl statt der Annahme zu vertrauen.
4. **Quota-Boost-Stelle:** Parallele LightLlm-Calls über Tage sind die
   größte operative Risikofläche. Token-Budget muss hart greifen, und der
   VALIDATE-Budget-Check (§4) muss Fehlkonfigurationen (`chunkSize: 1`
   bei 100k Records) **vor** dem Start fangen.
5. **Wowbagger für 50 Zeilen ist Overhead** — Setup+Validator+Boundary für
   eine Arthur-Ein-Turn-Aufgabe. **Bau-Hinweis:** Nach L1 ein
   Delegations-Manual `_vance/manuals/wowbagger-delegation.md` (analog
   `benjy-delegation.md`) mit der Schwelle ab wann Wowbagger.
6. **Boundary-Controller ist eine dünne Token-Schleife:** Pro Batch ein Call,
   auch wenn „weiter“ die einzige richtige Antwort ist und der mechanische
   Default genau das getan hätte. Fail-safe und `controllerEvery` (O4)
   mildern; im Betrieb beobachten, ob der mechanische Default häufig
   greift — falls ja, ist der stille Modus die ehrlichere Default-Option.

## 11. Phasen

> **Plan abgeschlossen 2026-09-17.** L1–L3 komplett gebaut (L1b durch den
> Pivot obsolet), L4 zu ~⅔ durch die Live-Betriebs-Erweiterungen (§4a.)
> vorweggenommen. Der E2E-AI-Test steht: `qa/ai-test/WowbaggerBulkAiTest`
> (mechanische Vollverifikation pro Record: 12 Records → 2 Chunks → Merge,
> deterministische Transform, Gate-Allowlist im Test gesetzt) — läuft via
> `wb qa WowbaggerBulkAiTest`. Bewusst nicht gebaut: der lange
> QA-Dauerlauf (Stresstest über Stunden — auf Aufforderung) und die
> Record-Hash-Keys (§6.2 — Variantenpunkt, Idempotenzsgrenze ist der Chunk).
> Doku-Stand: Spec `specification/public/wowbagger-engine.md`, Delegations-
> Manual `_vance/manuals/wowbagger-delegation.md` (how_do_i-Discovery),
> Implementierung `readme/wowbagger-engine.md`.

| Phase | Ergebnis |
|---|---|
| **L1a** | Engine-Skelett + `engineParams.wowbaggerState` + Batch-Loop mit Pending-Drain + Halt-Check pro Chunk-Completion (Risiko 1) + lazy Chunk-Load (slot-getrieben) + Publish-pro-Chunk (Doc-Create als Commit, Push-Drossel Risiko 2) + Boundary-Controller-Slot (schema-gebunden) + Chunk-Retry + Fail-fast-Pause (erst nach Retry-Erschöpfung) + Workspace-Reader LINES/JSONL + Worker-Recipe `wowbagger-worker` (`internal: true`) — RunSpec kommt aus **Recipe-Params**, kein NL-Parsing |
| **L1b** | RunSpec-PARSE (NL → schema-gebundener RunSpec) + VALIDATE-Gate mit Rückfrage vor Start + Plan-Transparenz-Notiz. Bewusst nach dem Kern: NL-Parsing ist die am wenigsten vorhersagbare Komponente und darf den Kern nie blockieren. |
| **L2** | **Entschieden 2026-09-17 (Kanon-JSONL):** KEINE CSV-Unterstützung in der Pool-Mechanik. Kanonisches Format ist **JSONL in und out** — der Agent konvertiert jede Quelle (CSV, Exports, Doc) mit einem Script (`execute_python` etc.) in eine JSONL-Datei im Run-RootDir (mechanisch, kein LLM-Kost pro Record) und setzt `inputFormat: jsonl`. Genau ein JSON-Objekt pro Zeile, **mechanisch erzwungen**: der Pool validiert jeden geclaimten Record vor dem Worker-Call (kaputtes Konvertier-Script = Chunk-Fail mit benannter Zeile, **ohne** Provider-Calls zu verbrennen). `lines` bleibt für Freitext. Record-Hash-Keys (§6.2) bleiben bewusst Variantenpunkt. CSV-Parsing (Quotes, Escape, BOM, Dialekte) wäre Java-Wartungsballast ohne Ende — Agenten-Arbeit ersetzt es |
| **L3** | Import-Adapter (doc→Workspace, client→Workspace) + Recovery-/Diagnose-Sichten für den Controller + Progress-Metrics (`vance.wowbagger.*`: chunks, records, workers, failures, redo) + Re-Run-Modi (`retryFailed`/`force`) + evtl. `InputStream`-Accessor am DocumentService |
| **L4** | Langlauf-Feinschliff (tolerantes `loadState`, nicht-blockierender Budget-Checkpoint, Suspend über Versionsgrenzen), Engine-Commands (`//wowbagger status|workers|redo`), QA-Dauerlauf als Zuverlässigkeits-Beweis (Durchsatz/Fehlerrate je Worker-Zahl, Halt-Latenz, Event-Last — Risiken 1–3) vor den Komfort-Features |

Unit-Tests ungefragt mitliefern (vance-brain); Reihenfolge nach dem
Schritt-für-Schritt-Prinzip: L1 zuerst komplett, keine parallelen
Modul-Umbauten.

## 12. Fragen & Entscheidungen (alle entschieden)

- **O1 Output-Ordnung — entschieden:** Output-Format und Ordnung sind Teil
  der **RunSpec pro Run** (aus der User-Anforderung geparst, U7): Zeilen-
  oder CSV-Output ⇒ Ordnungs-Pass im Merge ist Pflicht, JSONL ⇒ nicht.
  Kein globales Format-Dogma — der Merge folgt der RunSpec.
- **O2 Live-Ergebnisse — entschieden:** Publish pro Chunk als Dokument (§5)
  — fertige Chunks sind sofort sichtbar; die Merge-Form folgt der RunSpec (O1).
- **O3 DOCUMENT/CLIENT — entschieden:** Import-Adapter (§5), kein Doc-/
  Client-Streaming. Ein Client-Export (Ergebnis-File auf die Foot) ist ein
  möglicher späterer Adapter, nicht v1.
- **O4 Controller-Tuning — entschieden:** Granularität Batch; `controllerEvery:
  batch | chunk` als RunSpec-Param, damit kleine Runs pro Chunk feuern dürfen.
  Modell/Tier: `default:fast` für Boundary-Entscheidungen, `default:analyze`
  für Recovery-/Diagnose-Turns — beides Recipe-overridable.
- **O5 Cross-Run-Cache — entschieden:** v1 per-Run-Ordner. Ein per-Source-
  Cache über Process-Grenzen (eigener Lifecycle, Cleanup, Project-
  Maintenance) ist der bewusste spätere Ausbau, falls das Iterations-
  muster aus U6 ihn wirklich fordert.

## 13. Referenzen

- Muster: `specification/public/benjy-engine.md` (Loop-Kontrolle in der
  Engine, LightLm-Ränder, Safety-Nets messen Fortschritt nicht Volumen),
  `planning/archive/benjy-engine.md` (Design-Historie)
- Worker-Infrastruktur: `specification/public/light-llm-service.md`
  (Recipe als Config-Profil, `internal: true`, Schema-Loop, 90s-Deadline)
- Lifecycle: `specification/public/think-engines.md` (Engine-Kontrakt, §7a
  Hierarchie-Rolle beim Recipe)
- Targets/Workspace: `specification/public/work-target.md` (Symmetrie-Regel
  als Grund gegen `PROJECT`-Kind), `WorkspaceService` (benannte RootDirs)
- DocumentService-Befund: §8, `vance-shared/.../document/DocumentService.java`,
  `vance-brain/.../tools/document/DocReadTool.java`
- Progress: `specification/public/user-progress-channel.md`;
  Chat-Interims: Zaphod `KIND_INTERIM`-Muster
