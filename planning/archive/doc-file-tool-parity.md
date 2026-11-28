# Doc-Tools: Lücken zur file_*-Familie und Kostenabschätzung

> Planungsdokument (2026-10-05). Noch keine Spec: Das hier beschreibt die
> identifizierten Lücken, die Runtime-Abschätzung und die geplante
> Reihenfolge. Wenn die Punkte umgesetzt sind, wandern die verbindlichen
> Anteile in `specification/` (work-target.md / server-tools.md) und die
> Feature-Beschreibung nach `readme/`.
>
> Ausgangspunkt: `instructions/_todo.md` — „neue doc_* tools, auch wenn sie
> teuer sind (wie file_*) - einschränken (kein grep auf /, z.b. durch max
> depth or max searched files: result + warnung)".

## 1. Kontext

Die `file_*`-Familie (9 Wrapper-Tools, Backends `work_file_*` / `client_file_*`)
ist das Referenz-Modell für LLM-seitige Dateiarbeit. Die `doc_*`-Familie im Brain
arbeitet auf Dokumenten (Mongo-storage-backed Bodies über
`MongoStorageService`, 512-KB-Chunks, kein Cache auf Storage-Ebene).

Zentrale Erkenntnis der Analyse: Die „Teuerkeit" der file-Familie überträgt
sich **nicht** gleichmäßig auf die doc-Familie. Es gibt genau drei
Kostenklassen, und nur eine davon braucht einen Guard.

## 2. Kostenklassen

### Klasse 1 — Metadata-only (unproblematisch)

Tools, die nur `DocumentService.listByProject` berühren: `doc_list*`,
`doc_find`.

- Eine Mongo-Query, alle DocumentDocument-Rows des Projekts.
- 500 Docs ≈ 10 ms; 20.000 Docs ≈ 100–300 ms (eine Operation, kein N-Fan-out).
- Kein Body-I/O, keine Deckelung nötig. Paging wäre ein späterer Luxus.

### Klasse 2 — Single-Doc-Body (fixe Kosten pro Call)

`doc_read`, `doc_edit`, `doc_grep`, künftig `doc_head_tail`, `doc_count`
(auf ein Doc):

- Lesen: 1 Storage-Fetch (Chunk-Read aus Mongo, warm ~0,5–1 ms) + UTF-8-Decode.
- Schreiben (`doc_edit`, `doc_write`): Buffer-Put + Force-Flush = 1 Mongo-Write
  + DOCUMENT_INVALIDATE-Frame.
- Warm ~1–5 ms pro Call, **unabhängig von der Projektgröße**.

**Das Inline-Editieren ist also nicht die teure Klasse.** `doc_edit` =
`readBody` (1 Fetch) → in-memory `indexOf`/`replace` → `writeBody` in den
Prozess-Buffer. Zwei Storage-Ops, fix. Die Claude-Code-Semantik (unique match,
`replaceAll`) steht bereits.

### Klasse 3 — Multi-Doc-Scan (unbounded → Guard erforderlich)

`doc_grep_path` (vorhanden), künftig `doc_count` über einen Pfad-Präfix:

- N Storage-Fetches; die Kosten sind **O(Anzahl Docs), latency-dominated**,
  nicht primär O(Bytes) — anders als bei `file_grep`, wo Page-Cache und
  lokales FS die Latenz wegkochen.
- Das Match-Limit begrenzt den Scan **nicht** bei einem „Miss": Ein Pattern
  mit wenigen Treffern scannt jedes Doc vollständig.
- `'*'` (= ganzer Projekt-Scan) schließt heute `_ext/<mount>/` ein: Ein Read
  pro mounted Doc kann ein externer Fetch (Git o.ä.) sein — das eigentliche
  „grep auf /"-Potenzial.

Abschätzung eines vollen `doc_grep_path '*'`-Scans (Miss, alle Docs gescannt):

| Projektgröße | grobe Dauer | Einordnung |
|---|---|---|
| 500 Docs à ~10 KB (5 MB) | ~0,5–1 s | harmlos |
| 5.000 Docs à ~50 KB (250 MB) | ~5–10 s, synchron auf dem Lane-Thread | grenzwertig |
| 20.000 Docs à ~100 KB (2 GB) | 2–3 min + Heap-Churn | unakzeptabel |

Zum Vergleich: `file_grep` über einen Workspace liegt typischerweise bei
10–100 ms (Page-Cache, 2-MB-Per-File-Cap, Depth-12-Default, generated-excludes).
Die RegexGuard-Budgets (2 s) decken in beiden Familien **nur die Regex**,
nicht die I/O — sie schützen also nicht vor Klasse 3.

## 3. Lücken und was wir füllen wollen

### 3.1 Tool-Lücken gegenüber file_*

| file_* | doc_* | Status | Klasse |
|---|---|---|---|
| `file_read` | `doc_read`, `doc_read_lines` | ✓ vorhanden | 2 |
| `file_write` | `doc_write`, `doc_append`, `doc_write_lines`, `doc_replace_lines` | ✓ vorhanden | 2 |
| `file_edit` | `doc_edit` | ✓ vorhanden — aber ohne `expectedContentHash` (3.2) | 2 |
| `file_list` | `doc_list`, `doc_list_in_folder`, `doc_list_folders` | ✓ vorhanden | 1 |
| `file_find` | `doc_find` | △ Substring über path/name/title/tags; kein glob, keine size/mtime-Filter, kein sortBy (3.4) | 1 |
| `file_grep` | `doc_grep` (ein Doc), `doc_grep_path` (Präfix) | ✓ vorhanden; `doc_grep_path` braucht den Scan-Guard (3.3) | 2 / 3 |
| `file_head_tail` | — | **fehlt** → neues `doc_head_tail` (3.5) | 2 |
| `file_count` | — | **fehlt** → neues `doc_count` (3.6) | 2 / 3 |
| `file_delete` | `doc_delete` (+ `doc_purge`, Trash) | ✓ vorhanden | 2 |

### 3.2 contentHash-Protokoll für die doc-Schreibseite (Korrektheitslücke)

Nach dem Lost-Update-Incident vom 2026-08-11 (work-target.md §359ff) haben
`file_read`/`file_edit`/`file_write` `contentHash`/`expectedContentHash`.
Die doc-Seite hat nichts davon: `doc_read` liefert keinen Hash,
`doc_edit`/`doc_write` nehmen keinen an.

Warum die Lücke hier schwerer wiegt als bei file: Die doc-Welt ist genau die,
wo parallele Edits real sind (Cortex-Tab des Users + Agent im selben Dokument,
Live-Collab). Der `EditBuffer` serialisiert nur innerhalb *eines* Prozesses;
User-Edits aus der Web-UI laufen über den documents-channel mit ETag/If-Match —
der Agent-Tool-Pfad hat kein If-Match und kann dem User still überschreiben.

- Änderung: `doc_read` (und `doc_read_lines`) liefern `contentHash` (SHA-256
  über den vollen Body, nicht über das getruncatete Fenster);
  `doc_edit`, `doc_write`, `doc_replace_lines`, `doc_append` nehmen optionales
  `expectedContentHash` und verweigern bei Mismatch mit klarer Fehlermeldung
  (gleiche Semantik wie file_edit).
- Kosten: SHA-256 über einen Body, der eh im Heap liegt (~1 ms bei 100 KB) —
  praktisch gratis. Keine neue Kostenklasse.

### 3.3 Scan-Guard für Klasse 3

Guard-Entwurf (Konsument: `doc_grep_path`, später `doc_count` über Präfix):

- **`maxScannedDocs`** statt `maxDepth`: Dokumentenpfade sind ein flacher
  virtueller Baum — ein Top-Folder kann 10.000 Docs halten. Depth schützt
  bei node_modules-Profilen, nicht bei virtuellen Foldern. Default ~500,
  konfigurierbar; early stop → `truncated: true` + `warning`-Feld:
  *„stopped after 500 of 2317 documents under 'documents/' — results may be
  incomplete, narrow pathPrefix"*.
- **Per-Doc-Size-Cap** analog `file_grep` (`MAX_FILE_BYTES` = 2 MB): Docs
  darüber skippen und als `skippedOversized` zählen. Schützt Heap und Zeit
  (sonst wird ein 50-MB-Doc komplett gelesen, dekodiert und per `split("\\R")`
  zerlegt ≈ 3–4× Body-Größe Heap-Churn).
- **Total-Bytes-Budget** (~50 MB) als zweite Ablaufbedingung, falls viele
  mittelgroße Docs gescannt werden.
- **`'*'` nicht hart verweigern, sondern capped+warned erlauben** — die
  Lektion aus work-target.md §194: Ein Tool, das lautlos/mißverständlich
  ablehnt, verbrennt Agent-Iterationen. Cap + Warnung ist ehrlich und lässt
  den Agent entscheiden, ob er nachschießen muss.
- **Deterministische Reihenfolge** (nach Pfad sortieren), sonst ist „die
  ersten 500" zufällig und die Early-Stops sind nicht fair.
- **Mounts aus `'*'` ausschließen** (`_ext/`): externe Fetches pro Read sind
  ein anderes Kostenprofil; wer mounted Docs durchsuchen will, nutzt die
  Jaglan-Tools.

Begleitende Fixes an `DocGrepPathTool`:

- `files_with_matches`-Mode liest jeden Body heute **doppelt** (`readBody` im
  Null-Check und nochmal in `containsMatch`) → 2× I/O, fixen.
- Ausgabe hat bereits `scannedDocuments` — das Guard-Warning fügt sich
  nahtlos ein.

Architektur: Guard als gemeinsame Scan-Engine (z. B. `DocScanBudget` in
`KindToolSupport`-Nähe), damit jedes künftige Klasse-3-Tool sie teilt statt
den Guard neu zu erfinden.

### 3.4 doc_find auf file_find-Parität (Ergonomie)

`pathGlob`, `minSizeBytes`/`maxSizeBytes`, `modifiedAfter`/`modifiedBefore`,
`sortBy` (path/mtime/size), `limit` — alles reine Metadaten-Filter auf den
`listByProject`-Rows, null Body-I/O. Billigster Punkt der Liste, größter
Ergonomie-Gewinn (beendet auch das Substring-vs-Glob-Semantik-Gemisch).
Klasse 1 — kein Guard.

### 3.5 doc_head_tail (neu)

Ein Doc, `head`- und/oder `tail`-Zeilen, gleiche Parameternamen wie
`file_head_tail`. Klasse 2. Detail: `tail` braucht den vollen Body; `head`
könnte nach dem ersten 512-KB-Chunk stoppen — für die Tool-Kadenz irrelevant,
nur eine optionale Stream-Optimierung. Kein Guard nötig.

### 3.6 doc_count (neu)

Ein Doc: lines/words/chars + optionales Regex-Match à la `file_count`.
Über einen Pfad-Präfix: **Klasse 3 → nur gemeinsam mit dem Scan-Guard
bauen**, sonst bauen wir die nächste unbounded Falle.

### 3.7 Randnotiz: replaceAll-Asymmetrie

`doc_edit` hat `replaceAll`, `file_edit` nicht. Nach der Union-Regel aus
work-target.md §4.1 ist `file_edit` der Nachzügler. Kein Bestandteil dieses
Pakets, aber bei der nächsten file_*-Berührung mitdenken.

## 4. Geplante Reihenfolge

1. **contentHash auf der doc-Schreibseite** (3.2) — Korrektheitslücke
   (stilles Überschreiben von User-Edits), billig zu schließen.
   → **umgesetzt 2026-09-16**: `doc_read`/`doc_read_lines` liefern `contentHash`
   (über den vollen Body, nie das Fenster); `doc_edit`/`doc_append`/
   `doc_replace_lines`/`doc_write` nehmen `expectedContentHash` (Check vor
   jedem Content-Match, Blank = Fehler, `doc_write`+Hash auf verschwundenem
   Pfad = keine Resurrektion); alle Writes liefern den neuen Hash zurück.
   Guard zentral in `KindToolSupport` (`enforceContentHashMatch`),
   Tests in `DocContentHashGuardTest`, Vokabular-Guard erweitert.
2. **Scan-Guard** (3.3) + `doc_grep_path` umbauen — inkl. Doppel-Read-Fix
   und `'*'`-Mount-Ausschluss.
   → **umgesetzt 2026-09-16**: `DocScanBudget` (Klasse-3-Guard: `maxScannedDocs`
   default 500 / Cap 2000, Per-Doc-Cap 2 MB via size-Metadatum, 50-MB-
   Bytes-Budget, `truncated` + `warning`), `doc_grep_path` scannt damit
   pfad-sortiert, mount-frei bei `'*'`, liest jeden Body nur noch einmal
   (`files_with_matches` las jeden Body doppelt). Tests:
   `DocGrepPathScanBudgetTest`.
3. **`doc_count` + `doc_head_tail`** (3.6, 3.5) — `doc_count` direkt auf dem
   Guard aufsetzend.
   → **umgesetzt 2026-09-16**: `doc_head_tail` (head/tail-Zeilen, 1-basiert,
   Zeilennummern für `doc_replace_lines`-Follow-up), `doc_count` (ein Doc
   oder Präfix-Scan unter `DocScanBudget`, optionales Regex-Matching à la
   `file_count`). Tests: `DocHeadTailToolTest`, `DocCountToolTest`.
4. **`doc_find`-Parität** (3.4).
   → **umgesetzt 2026-09-16**: `pathGlob` (relativ zum Präfix, via
   `GlobMatchers`), `minSizeBytes`/`maxSizeBytes`, `createdAfter`/
   `createdBefore` (Doc-Reihen haben kein updatedAt — createdAt ist das
   ehrliche Äquivalent), `sortBy` (path/size/created), `query` jetzt
   optional (mindestens `query` oder `pathGlob` nötig). Tests:
   `DocFindToolTest`. Vokabular-Guard erweitert.

Jeder Schritt einzeln bauen und mit `./wb build` abschließen; Unit-Tests
mitliefern (vance-brain). QA (`wb qa`) nur auf Aufforderung.

## 5. Verortung im Code (Stand der Analyse)

- `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/tools/kinds/`
  — `DocGrepTool`, `DocGrepPathTool`, `DocEditTool`, `DocReadLinesTool`,
  `KindToolSupport` (readBody/writeBody, Buffer), `RegexGuard`
- `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/tools/document/`
  — `DocFindTool`, `DocReadTool`
- `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/tools/worktarget/`
  — die file_*-Wrapper (`FileEditTool` mit `expectedContentHash`,
  `FileCountTool`, `FileHeadTailTool`, `FileFindTool`)
- `repos/vance/server/vance-shared/.../storage/MongoStorageService.java` —
  Chunked Storage, 512-KB-Default (`vance.storage.chunk-size`)
- `repos/vance/server/vance-api/.../tools/FileWalkDefaults.java` — Depth- und
  Exclude-Defaults der file-Familie
- Specs: `specification/public/work-target.md` (§194 Wrapper-Lehre, §220
  Kanonische Parameternamen, §359ff contentHash-Protokoll),
  `specification/public/documents-channel.md` (ETag/If-Match der Web-UI)
