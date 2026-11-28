# File-If-Match — `contentHash` / `expectedContentHash`

> Gebaut 2026-09. Spec: [`specification/public/work-target.md` §5.6](../specification/public/work-target.md).

Schließt die „silent stale edit“-Lücke der File-Tools: `file_edit` matchte
blind auf dem aktuellen Dateiinhalt — änderte jemand (User im Editor, zweiter
Process, Skill) zwischen `file_read` und `file_edit`, wurde das Snippet still
in veraltetem Kontext ersetzt. Kein Fehler, kein Hinweis. Dasselbe galt für
`file_write` als stiller Lost-Update-Overwrite.

Das Muster ist das ETag/`If-Match` des documents-channels, nur auf File-Ebene
und komplett stateless: kein Session-Registry, kein Server-Merkzustand — der
Hash reist ausschließlich im Tool-Result und im nächsten Tool-Call.

## Protokoll

- `file_read` liefert in jedem Result `contentHash`: SHA-256 (64 Hex) über
  die **komplette Datei**, unabhängig von Fenster (`startLine`/`maxLines`)
  und `maxChars`-Cap. Der Hash identifiziert den Datei-Zustand, nicht die
  servierte Sicht.
- `file_edit` / `file_write` nehmen optional `expectedContentHash`:
  - fehlt der Param → altes Verhalten unverändert (Backward-kompatibel),
  - Mismatch → Verweigerung („File changed since it was read … — read the
    file again“), Datei bleibt unangetastet,
  - Write auf verschwundener Datei → Verweigerung („no longer exists“),
    kein stilles Resurrect,
  - Leerstring → Fehler statt stiller Ignoranz.
- Erfolgreiche Edits/Writes liefern den **neuen** `contentHash` zurück —
  aufeinanderfolgende Änderungen derselben Datei ketten ohne Re-Read.

## Dateien

| Datei | Rolle |
|---|---|
| `vance-toolpack/.../core/ContentHashes.java` | SHA-256-Hex (String + streaming Path, 8-KB-Buffer), `abbreviate()` für Fehlermeldungen; von foot UND brain geteilt |
| `vance-foot/.../file/ClientFileReadTool.java` | Result um `contentHash`; unwindowed aus dem gelesenen Content, windowed per Streaming |
| `vance-foot/.../file/ClientFileEditTool.java` | If-Match **vor** Snippet-Match; Result um neuen `contentHash` |
| `vance-foot/.../file/ClientFileWriteTool.java` | If-Match vor Write (inkl. Missing-File-Fall); Result um `contentHash` |
| `vance-brain/.../workspace/WorkspaceReadTool.java` | `contentHash` via `workspace.resolve()` + Streaming |
| `vance-brain/.../workspace/WorkspaceEditTool.java` | symmetrisch zum Foot-Edit |
| `vance-brain/.../workspace/WorkspaceWriteTool.java` | symmetrisch zum Foot-Write |
| `vance-brain/.../worktarget/FileEditTool.java` / `FileWriteTool.java` / `FileReadTool.java` | Wrapper-Schemas + Beschreibungen führen `expectedContentHash` bzw. den Result-Hash |
| `vance-defaults/_vance/recipes/coding.yaml` | Operating Principle 1 „Read before edit — and chain the hash“ |

## Design-Entscheidungen

- **Stateless statt Anchor-Registry.** Die Alternative (Hashline-artige,
  per Session allozierte Zeilenanker à la pi-hashline-edit-pro) hätte
  Session-Status auf der Seite gebraucht, die serviert — bei Vances
  Client/WORK-Splitting (Foot-Reconnects, Compaction) ein
  Lifecycle-Problem ohne Gegenwert. Der reine If-Match-Hash liefert den
  Korrektheitsgewinn (stale Edits werden verweigert) ohne jeden Zustand.
- **Ganz-Datei- statt Fenster-Hash.** Der Edit kann ohnehin nur den
  Ganz-Zustand prüfen; ein Fenster-Hash wäre billiger, aber die Semantik
  („Datei unverändert seit deinem Read“) wäre lückenhaft und die
  Fehlermeldung müsste Fenster-Parameter mitschleppen.
- **Hash vor Snippet-Match.** Ein stale File macht `oldText` meist auch
  unfundbar — dann ist „read again“ der richtige Rat, nicht „expand your
  snippet context“. Fußseitig getestet als
  `edit_staleContentHash_beatsTheSnippetFailure`.
- **`ContentHashes` liegt in toolpack, nicht in vance-shared.** Die
  Dependency-Regeln erlauben shared kein toolpack; brain-seitige Tools
  hasht der Runner selbst (der
  Confinement-Pfad, den auch grep/find nutzen).
- **Wrapper + beide Backends deklarieren `expectedContentHash`** — der
  `WorkTargetToolSymmetryTest` (qa) erzwingt die Symmetrie, der
  `WorkTargetDispatcher` lehnt undeclared Params ab; der Guard kann nie
  auf einer Seite lautlos inert sein.

## Tests

- `vance-toolpack`: `ContentHashesTest` — String/Datei-Äquivalenz, Form,
  Missing-File-Fehler.
- `vance-foot`: `ClientFileEditToolTest` (If-Match ok / stale verweigert /
  stale schlägt Snippet-Fehler / blank abgelehnt), `ClientFileWriteToolTest`
  (neu: If-Match-Fälle inkl. vanished-file), `ClientFileReadToolPagingTest`
  (windowed und unwindowed liefern denselben Ganz-Datei-Hash).
- `vance-brain`: `WorkspaceFileToolsIfMatchTest` (neu: Edit/Write-If-Match
  mit gechainten Hashes), `WorkspaceReadToolPagingTest` (Hash trotz
  gemocktem Fenster über echte Datei), `ToolVocabularyTest` pinnt
  `expectedContentHash` als kanonischen Namen.
