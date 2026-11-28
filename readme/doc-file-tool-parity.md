# Doc-Tool-Parität — If-Match, Scan-Budget, `doc_head_tail`, `doc_count`, `doc_find`-Filter

> Gebaut 2026-09-16. Spec: [`specification/public/work-target.md` §5.7](../specification/public/work-target.md).
> Planung + Kostenabschätzung: `planning/archive/doc-file-tool-parity.md`.

Schließt die Lücken der `doc_*`-Familie gegenüber der `file_*`-Familie. Die
Analyse ergab drei Kostenklassen — Metadata-only (`doc_list*`, `doc_find`),
Single-Doc-Body (read/edit/grep: 1–2 Storage-Ops, fix) und **Multi-Doc-Scan**
(N Fetches, unbounded). Nur die letzte Klasse braucht einen Guard; das
Inline-Editieren (`doc_edit`) ist ausdrücklich *nicht* die teure Klasse.

## If-Match auf der Doc-Seite

Das `contentHash`/`expectedContentHash`-Protokoll von
[`file-if-match.md`](file-if-match.md), übertragen auf Dokumente — mit
höherem Realitätsgehalt, weil Dokumente genau der Ort paralleler Edits sind
(Cortex-Tab des Users + Agent im selben Doc, Live-Collab). Der Agent-Tool-Pfad
hatte kein If-Match und konnte User-Edits still überschreiben; der
`EditBuffer` serialisiert nur innerhalb *eines* Prozesses.

- `doc_read` / `doc_read_lines` liefern `contentHash` (SHA-256 über den
  **vollen** Body, nie über das getruncatete Fenster).
- `doc_edit` / `doc_append` / `doc_replace_lines` / `doc_write` nehmen
  optionales `expectedContentHash`: fehlt der Param → altes Verhalten;
  Mismatch → Verweigerung mit „read again“-Rat; Leerstring → Fehler;
  `doc_write` mit Hash auf verschwundenem Pfad → Verweigerung, kein stilles
  Resurrect.
- Hash-Check **vor** jedem Content-Match (Snippet-Suche, Zeilenanker): ein
  stale Read produziert den „read again“-Rat, nicht einen
  Content-Mismatch-Hinweis.
- Erfolgreiche Writes liefern den neuen `contentHash` zurück — aufeinander-
  folgende Änderungen ketten ohne Re-Read.

## Scan-Budget (`DocScanBudget`)

Ein `doc_grep_path '*'`-Scan kostet O(Anzahl Docs) Storage-Fetches (je Doc
1+ Mongo-Chunk-Reads, kein Cache) — bei einem Miss (wenig Treffer) wird jedes
Doc vollständig gescannt, das Match-Limit begrenzt das nicht. Grobe Dauer:
500 Docs ~0,5–1 s, 5.000 Docs ~5–10 s (synchron auf dem Lane-Thread),
20.000 Docs Minuten. Der RegexGuard (2 s) deckt nur die Regex, nicht die I/O.

Budgetiert durch `DocScanBudget`, Konsumenten `doc_grep_path` und `doc_count`
(Präfix-Modus):

| Mechanismus | Wert | Wirkung |
|---|---|---|
| `maxScannedDocs` | default 500, Param bis 2000 | Stop → `truncated: true` + `warning` mit „narrow the pathPrefix“-Rat |
| Per-Doc-Cap | 2 MB (wie `file_grep`/`MAX_FILE_BYTES`) | am `size`-Metadatum geprüft — Oversize-Docs werden **nie gelesen**, nur als `skippedOversized` gezählt |
| Total-Bytes | 50 MB | zweite Ablaufbedingung |

Bewusst **kein `maxDepth`**: Dokumentenpfade sind ein flacher virtueller
Baum — ein Top-Folder kann 10.000 Docs halten; Depth schützt bei
`node_modules`-Profilen, nicht bei virtuellen Foldern. Statt hartem Reject
ist `'*'` capped+warned erlaubt (ein lautlos ablehnendes Tool verbrennt
Agent-Iterationen — work-target.md §194). Weitere Fixes am Scan:

Review-Nachtrag (gleicher Tag): der RegexGuard (jetzt public in
`tools/RegexGuard.java`) deckt nicht nur die Greps, sondern auch
`doc_count` — und auf der File-Seite die Zwillinge `runner_file_grep`/
`runner_file_count`, die vorher dieselbe ReDoS-Lücke trugen. Die Pfad-
Sortierung läuft nullsFirst (defensiv), und `DocScanBudget` expose-t
`totalBytes()` als `bytes`-Aggregat für den `doc_count`-Präfix-Scan.
deterministische Pfad-Sortierung (faire Early-Stops), Mounts aus `'*'`
raus (ein Mounted-Read kann ein externer Fetch sein; explizites `_ext/…`
scannt bewusst), und der Doppel-Read im `files_with_matches`-Modus (jeder
Body wurde zweimal gelesen) ist weg.

Review-Nachtrag If-Match (gleicher Tag): `doc_read` fetched den Body jetzt
**einmal** (der alte Code las Storage zweimal — dasselbe Muster, das der
Doppel-Read-Fix im grep beseitigt hat) und läuft wie `doc_edit` durch den
`DocumentBufferService`: der `contentHash` beschreibt exakt den Zustand,
gegen den der nächste Write vergleicht, auch wenn der Prozess noch einen
gepufferten Write hält. Der Guard ist Check-then-Act, kein CAS (javadoc an
`checkContentHash`); ein hartes Compare-and-Swap bräuchte ein Version-Feld
auf der Document-Zeile — eigene Entscheidung.

## Neue Tools + `doc_find`-Filter

- **`doc_head_tail`** — head/tail-Zeilen eines Docs, 1-basierte
  `lineNumber`-Rows (anschlussfähig an `doc_replace_lines`).
- **`doc_count`** — ein Doc (Selector) oder Präfix-Scan unter dem Budget;
  optionales Regex-Matching à la `file_count` (`lines`/`totalLines`/`chars`/
  `bytes`). Zeilen zählen wie `doc_read_lines` (trailing newline = leere
  Schlusszeile), nicht wc-style wie `file_count` — dafür sind Zeilennummern
  über die doc-Familie austauschbar. Single-Mode: `bytes` aus dem gezählten
  Body (UTF-8), nicht aus dem `size`-Metadatum; Präfix-Scan: `bytes` =
  vom Budget beanspruchte Metadaten-Sizes.
- **`doc_find`** — `pathGlob` (relativ zum `pathPrefix`, `GlobMatchers`
  jetzt public), `minSizeBytes`/`maxSizeBytes`, `createdAfter`/
  `createdBefore`, `sortBy` (`path`/`size`/`created`); `query` jetzt
  optional (mind. `query` oder `pathGlob` nötig). Doc-Reihen tragen kein
  `updatedAt` — `createdAt`-Filter sind das ehrliche Äquivalent.

## Dateien

| Datei | Rolle |
|---|---|
| `vance-brain/.../kinds/KindToolSupport.java` | If-Match-Guard zentral: `enforceContentHashMatch`/`checkContentHash`, `expectedContentHashOrNull`, Schema-Fragment |
| `vance-brain/.../kinds/DocScanBudget.java` | Klasse-3-Guard: maxScannedDocs + Per-Doc-Cap + Bytes-Budget, `warning()`-Text |
| `vance-brain/.../kinds/DocGrepPathTool.java` | Scan unter Budget, Pfad-Sortierung, Mount-Ausschluss bei `'*'`, Doppel-Read-Fix |
| `vance-brain/.../kinds/DocEditTool` / `DocAppendTool` / `DocReplaceLinesTool` / `DocWriteTool` | `expectedContentHash` vor Content-Match; neuer Hash im Result |
| `vance-brain/.../kinds/DocReadLinesTool` / `document/DocReadTool` | `contentHash` über den vollen Body |
| `vance-brain/.../kinds/DocHeadTailTool.java` / `DocCountTool.java` | neue Tools |
| `vance-brain/.../document/DocFindTool.java` | file_find-Parität (glob/size/created/sort) |
| `vance-brain/.../workspace/GlobMatchers.java` | public für die doc-Seite (foot behält seine Kopie) |
| `vance-brain/.../tools/RegexGuard.java` | ReDoS-Guard, aus `kinds` hochgezogen (kinds + workspace teilen ihn); neu: auch `doc_count`, `runner_file_grep`, `runner_file_count` |
| Tests | `DocContentHashGuardTest`, `DocGrepPathScanBudgetTest`, `DocScanBudgetTest`, `DocCountToolTest`, `DocHeadTailToolTest`, `DocFindToolTest`, `RegexGuardTest`; `ToolVocabularyTest` erweitert |

## Tests

- `DocContentHashGuardTest` — 11 Fälle: stale-Hash schlägt Snippet-Rat,
  Blank = Fehler, no-Resurrect, Chainable-Hash, Full-Body-Hash bei
  Truncation/Fenster.
- `DocGrepPathScanBudgetTest` — 6 Fälle: Cap-Stop mit Warning, Oversize wird
  nie gelesen, Mount-Ausschluss bei `'*'`, Pfad-Reihenfolge, Single-Read,
  Age-Docs ungefetcht.
- `DocScanBudgetTest` (Review-Nachtrag) — direkter Unit-Test des Budgets:
  Doc-Cap-Stop, **Byte-Budget-Stop** (25×2 MB = 50 MB, 26. Claim stoppt),
  Oversize-Skip ohne Stop, `totalBytes()`-Aggregat, Clamp-Grenzen
  (1…2000), kein Warning ohne Stop.
- `DocContentHashGuardTest` (Review-Nachtrag) — zusätzlich: `doc_read`
  fetched den Body exakt einmal (Storage-Double-Read war der alte Zustand)
  und sieht gepufferte In-Flight-Writes — Hash deckt, was `doc_edit`
  vergleicht.
- Vokabular-Guard: `expectedContentHash` auf allen 4 doc-Write-Tools,
  `maxScannedDocs`, `head`/`tail`, doc_find-Filter-Namen.
