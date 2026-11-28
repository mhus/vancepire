# Vancetope — Document Kind `sheet`

> Specifies the **`sheet` payload** for documents that carry a 2D-Tabelle mit A1-Zelladressen — Tabelle mit benannten Spalten und nummerierten Zeilen, Sparse-Zellspeicher, optional Pro-Zell-Formatierung. Excel-kompatible Adressierung. Formel-Strings round-trip-stabil; Auswertung server-seitig (Apache POI) über einen `$computed`-Overlay. Markdown ist intentional **nicht** unterstützt; nur JSON und YAML.
> Siehe auch: [doc-kind-records](doc-kind-records.md) | [doc-kind-graph](doc-kind-graph.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Use-Cases: kleine Datentabellen mit Zell-Referenzen, einfache Berechnungs-Sheets, importierte Spreadsheet-Inhalte aus externen Tools, Recipes oder Tools, die strukturierte numerische Daten produzieren.

Trennungen:
- **records**: tabellarisch mit benanntem Schema, ohne Zell-Adressen, ohne Formeln.
- **graph**: erstklassige Knoten + Kanten, kein 2D-Grid.
- **sheet**: 2D-Grid mit A1-Adressen (`A1`, `B5`, `Z99`), Sparse-Cells, Excel-kompatibel.

**Designprinzip:** Sparse-Speicherung — nur Zellen mit Inhalt oder Formatierung tauchen im Body auf. Pflicht pro Cell sind nur `field` (Adresse) und `data` (Inhalt). Alle Formatierungs-Felder sind optional; resilientes Lesen droppt unbekannte/ungültige Cells mit Warning statt Throw.

**Was diese Spec festlegt:**
- Cell-Modell mit `field: A1`-Adresse + `data` als String.
- Schema-Liste der Spalten (`['A', 'B', 'C', ...]`) und optional Zeilenanzahl.
- Optional Pro-Cell-Formatierung (`color`, `background`, `bold`, `italic`, `align`, `numberFormat`, `borders`).
- Format-Mapping JSON und YAML.
- Web-UI-Aktivierung mit HTML-Grid-Editor.
- Formel-String-Konvention (Excel-Subset) + server-seitige Auswertung in einen `$computed`-Overlay (siehe §4, §6).

**Was sie nicht festlegt:**
- Markdown-Form (CSV-Light wäre für sparse Cells unleserlich; Raw-Editor reicht).
- Client-seitige Formel-Engine (bewusst verworfen — Auswertung ist server-autoritativ, siehe §4).
- Mehrfach-Worksheets pro Document (ein Sheet pro Document; mehrere Sheets = mehrere Documents).

---

## 2. Datenmodell

### 2.1 Cell

| Feld         | Typ                            | Pflicht | Bedeutung                                                            |
|--------------|--------------------------------|---------|----------------------------------------------------------------------|
| `field`        | `string` (A1-Adresse)          | **ja**  | Excel-Standard: Spaltenbuchstaben + Zeilennummer (`A1`, `B5`, `AB99`). |
| `data`         | `string`                       | **ja**  | Inhalt der Zelle. Kann Wert (`"10"`, `"hello"`) oder Formel (`"=A1+B1"`) sein. |
| `color`        | `string` (HTML-Hex)            | nein    | Schriftfarbe, Format wie bei mindmap/graph (`#rrggbb`/`#rgb`).        |
| `background`   | `string` (HTML-Hex)            | nein    | Zellhintergrund.                                                     |
| `bold`         | `boolean`                      | nein    | Fettschrift (nur `true` wird geschrieben).                          |
| `italic`       | `boolean`                      | nein    | Kursivschrift (nur `true` wird geschrieben).                        |
| `align`        | `string`                       | nein    | Horizontale Ausrichtung: `left` \| `center` \| `right`.             |
| `numberFormat` | `string`                       | nein    | Excel-Zahlenformat-Code, z.B. `#,##0.00`, `0%`, `@` (Text).         |
| `borders`      | `string`                       | nein    | Zell-Rahmenkanten als Subset von `trbl` (top/right/bottom/left), z.B. `tb`. |

**A1-Adress-Regeln:**
- Pattern: `^[A-Z]+[1-9][0-9]*$` (mindestens ein Buchstabe, gefolgt von einer Zeilennummer ≥ 1).
- Spaltenbereich: `A` bis `ZZ` (`A`-`Z`, dann `AA`-`AZ`, ..., `ZZ`) — 702 Spalten max v1, ausreichend.
- Zeilen-Range: 1 bis ungebunden (durch UI auf einen Default begrenzt, siehe §5.5).
- Adressen werden case-insensitive gelesen, aber kanonisch in **uppercase** geschrieben (`a1` → `A1`).
- Mehrfach-Vorkommen derselben Adresse: Codec wirft `SheetCodecError("Duplicate cell: <addr>")`.

**Resilienz beim Lesen:**
- Cells mit ungültiger Adresse (falsches Pattern, leerer String) werden gedroppt mit Codec-Warning, **nicht** Throw.
- Cells mit fehlender `data`-Zeile gelten als leer (`""`) — Cell bleibt erhalten, falls sie Formatierung trägt.
- `data` wird als String coerced (Number/Boolean → `String(v)`, `null` → `""`).
- Unbekannte Pro-Cell-Felder: in `cell.extra`, Round-trip-stabil.

### 2.2 Top-Level

| Feld     | Typ                  | Pflicht | Bedeutung                                                        |
|----------|----------------------|---------|------------------------------------------------------------------|
| `kind`   | `string` = `"sheet"` | ja      | Für die Dispatcher-Erkennung (in `$meta`).                       |
| `schema` | `string[]`           | nein    | Geordnete Liste der sichtbaren Spalten (`['A','B','C']`). Fehlt → Editor leitet aus den vorhandenen Cells ab + ein Buffer von einer leeren Spalte. |
| `rows`   | `number`             | nein    | Anzahl der sichtbaren Zeilen. Fehlt → Editor leitet aus der höchsten referenzierten Zeile ab + ein Buffer von einer leeren Zeile. |
| `cells`  | `Cell[]`             | ja      | Sparse-Liste der inhalts- oder formatierungstragenden Zellen. Reihenfolge ohne semantische Bedeutung, Round-trip-stabil. |
| `$computed` | `object`          | nein    | **Abgeleiteter** Overlay der server-ausgewerteten Formel-Ergebnisse (`computedAt` + `values[]`). Wird beim Parsen **gedroppt** (nie Teil des Eingabe-Modells) und ausschließlich von `/sheet/calc` bzw. `sheet_calc` geschrieben — siehe §4.1. |

**Schema-Regeln:**
- Reihenfolge ist signifikant — bestimmt die Spalten-Anzeige links→rechts. Lücken (`['A', 'C']` ohne B) sind erlaubt, der Editor zeigt sie genauso an.
- Beim Schreiben kanonisch sortiert nach Spalten-Index? Nein — kanonisch wie auf der Disk (User-Reihenfolge erhalten). Editor bietet einen Sort-Button, der explizit Spalten alphabetisch ordnet.

**Kanonische Form** (JSON):

```json
{
  "$meta": { "kind": "sheet" },
  "schema": ["A", "B", "C"],
  "rows": 5,
  "cells": [
    { "field": "A1", "data": "Item" },
    { "field": "B1", "data": "Qty" },
    { "field": "C1", "data": "Total" },
    { "field": "A2", "data": "Apples" },
    { "field": "B2", "data": "10" },
    { "field": "C2", "data": "=B2*1.5", "background": "#fef3c7" },
    { "field": "A3", "data": "Bananas" },
    { "field": "B3", "data": "5" },
    { "field": "C3", "data": "=B3*1.5", "background": "#fef3c7" }
  ]
}
```

Ein leeres Sheet (`cells: []`) ist gültig — Editor zeigt ein Default-Grid (z.B. 5×3).

---

## 3. On-Disk-Formate

### 3.1 JSON

Wie das §2.2-Beispiel. **Reading-Regeln:**
- `kind` aus `$meta.kind` (mit Top-Level-Fallback für legacy Documents).
- Top-Level: `schema?`, `rows?`, `cells`. Andere Top-Level-Keys → `doc.extra`.
- `cells` muss ein Array sein. Nicht-Object-Einträge werden gedroppt.
- Pro Cell: `field` und `data` validiert wie in §2.1.

**Writing-Regeln:**
- 2-Space-Indent.
- Top-Level-Reihenfolge: `$meta`, `schema?`, `rows?`, `cells`, dann Pass-through; ein abgeleiteter `$computed`-Overlay (nur via `/sheet/calc`) wird zuletzt angehängt.
- Cell-Key-Reihenfolge: `field`, `data`, `color?`, `background?`, `bold?`, `italic?`, `align?`, `numberFormat?`, `borders?`, dann Pass-through.
- Cells mit nur `field` und leerem `data` und ohne Formatierung **werden nicht geschrieben** — sie sind die UI-Default-Form, nicht persistierungswürdig.
- Cells werden nicht implizit sortiert; Round-trip erhält die Disk-Reihenfolge.

### 3.2 YAML

```yaml
$meta:
  kind: sheet
schema: [A, B, C]
rows: 5
cells:
  - field: A1
    data: Item
  - field: B1
    data: Qty
  - field: C1
    data: Total
  - field: A2
    data: Apples
  - field: B2
    data: "10"
  - field: C2
    data: "=B2*1.5"
    background: "#fef3c7"
```

Single-Document: Top-Level-Mapping mit `$meta: { kind: sheet }` als erstem Key, gefolgt von `schema`, `rows`, `cells` auf derselben Ebene. Block-Style-Mapping pro Cell, Schema kanonisch als Flow-Sequence.

**YAML-Quoting-Hinweis:** Formel-Strings müssen quoted sein, sonst interpretiert YAML sie als Map oder reservierten Token (`=A1` ist okay, aber `=YES` würde sonst als YAML-Boolean fehlinterpretiert). Codec quoted automatisch beim Schreiben.

### 3.3 Markdown

**Bewusst nicht unterstützt** — Sparse-Cells in CSV-Light wären unleserlich, und ein voller Markdown-Pipe-Tabellen-Roundtrip mit Formatierung ist mehr Code als Wert. Markdown-Bodies mit `kind: sheet` fallen auf den Raw-Editor zurück.

---

## 4. Server-Pfad

Für das reine Persistieren gilt wie bei list/tree/records/graph: `HeaderStrategy` mirrort `kind: sheet` automatisch, Sparse-Cells und Schema sind für den Storage transparent (durchgelesen wie alle Top-Level-Keys). **Für die Formel-Auswertung** gibt es aber sehr wohl einen dedizierten Server-Pfad.

### 4.1 Formel-Auswertung (`$computed`-Overlay)

Formeln werden **server-seitig** mit Apache POI ausgewertet, nicht im Client. Das Ergebnis liegt in einem separaten `$computed`-Overlay — die finance-style Trennung von Quelle (`cell.data`) und berechnetem Wert. `cell.data` bleibt die einzige Wahrheit und wird nie überschrieben; `$computed` ist rein abgeleitet.

**`SheetEvalService`** (`vance-brain/.../sheet/`) ist die Kern-Engine: baut aus den Sparse-Cells ein In-Memory-`XSSFWorkbook`, setzt Literale bzw. `setCellFormula` (führendes `=` abgeschnitten), evaluiert und liefert ein `SheetComputed`. Nur Formel-Cells (`data` beginnt mit `=`) tauchen im Overlay auf; Literale liest der Client direkt aus `data`. Jede Formel wird isoliert ausgewertet — eine kaputte Formel degradiert zu einem `error`-Value (`#DIV/0!`, `#ERROR!`, …) statt den ganzen Recalc zu werfen.

`SheetComputed`-Modell: `computedAt` (ISO-Timestamp) + `values[]` mit je `field`, `value` (als String), `type` (`number`/`text`/`boolean`/`error`/`empty`), optional `error` (Fehlermeldung).

### 4.2 REST-Routen (`/brain/{tenant}/sheet/...`)

`SheetController`:

| Route | Effekt |
|-------|--------|
| `POST /brain/{tenant}/sheet/calc` | Recompute **und persistiert** den `$computed`-Overlay ins Dokument (server-autoritativ, `Action.WRITE`). |
| `GET /brain/{tenant}/sheet/snapshot` | Recompute **ohne** zu persistieren (für Embed-Reads, `Action.READ`). |
| `GET /brain/{tenant}/sheet/export` | Export als `xlsx` (Default) oder `csv`. |
| `POST /brain/{tenant}/sheet/import` | Import einer hochgeladenen `xlsx`/`csv`-Datei in das Sheet (`SheetXlsxService`). |

### 4.3 LLM-/Agent-Tools

Acht `kind-sheet`-Tools stehen dem Agenten zur Verfügung (`vance-brain/.../tools/kinds/`):

| Tool | Zweck |
|------|-------|
| `sheet_set_cell` | Zelle setzen (Inhalt + Formatierung); Formel = Daten mit führendem `=`, verbatim gespeichert. |
| `sheet_get_cell` | Einzelzelle lesen; Formel-Cells tragen den server-berechneten `computedValue`. |
| `sheet_get_range` | Alle befüllten Zellen eines A1-Bereichs (`A1:C3`) lesen; Formel-Cells mit `computedValue`. |
| `sheet_clear_cell` | Zelle entfernen (Daten + Format). |
| `sheet_add_row` | Eine Zeile ans sichtbare Row-Count anhängen. |
| `sheet_add_column` | Nächsten freien Spaltenbuchstaben anhängen (A→…→Z→AA). |
| `sheet_find` | Zellen finden, deren Inhalt einen Substring enthält (case-insensitive). |
| `sheet_calc` | **Alle Formeln neu rechnen (POI) und die computed Values persistieren** — das Agenten-Gegenstück zu `POST /sheet/calc`. |

`sheet_get_cell`/`sheet_get_range` rechnen den Overlay transient beim Lesen (kein Persist); nur `sheet_calc` schreibt ihn zurück.

---

## 5. Web-UI

### 5.1 Editor-Aktivierung

- **`kind === 'sheet'`** + Format ∈ {json, yaml} → Tabs `Sheet` (Default) / `Raw`.
- **`kind === 'sheet'`** + Markdown → nur `Raw`-Editor, kein Sheet-Tab.
- Sonst: nur `Raw`-Editor.

### 5.2 Funktionsumfang v1

| Feature                                  | v1 | Notiz |
|------------------------------------------|----|-------|
| Render Grid mit Spalten-Headern + Zeilennummern | ✓ | HTML-Tabelle, kein externes Grid-Lib |
| Cell-Edit (inline, click → input)        | ✓  | Gleiche UX wie Records-Editor |
| Cell-Navigation per Tastatur             | ✓  | Tab/Shift+Tab horizontal, Enter/Shift+Enter vertikal |
| Add row / add column                     | ✓  | Toolbar-Buttons; neue Spalte ist nächster freier Buchstabe |
| Delete row / delete column               | ✓  | Per Right-Click-Header oder Toolbar |
| Cell-Color + -Background                 | ✓  | Side-Panel oder Toolbar bei Selektion |
| Formel-Strings persistieren              | ✓  | `=…`-Werte werden round-trip-stabil gespeichert |
| **Formel-Auswertung**                    | ✓  | Server-seitig (Apache POI) via `/sheet/calc`; Editor recalced debounced und rendert den `$computed`-Overlay — siehe §4 |
| Cell-Bereiche selektieren                | ✓  | Rechteck-Selektion (`selectionRect`) für Bulk-Format |
| Bold/Italic/Align/NumberFormat/Borders   | ✓  | Pro-Cell über Toolbar/Side-Panel + `sheet_set_cell` |
| CSV/XLSX-Import/Export                   | ✓  | `/sheet/export` + `/sheet/import` (`SheetXlsxService`) |
| Mehrfach-Worksheets                      | ✗  | nicht geplant — ein Document = ein Sheet |

### 5.3 Tastenkürzel

| Taste            | Aktion |
|------------------|--------|
| `Enter`          | Commit der Zelle, springe in dieselbe Spalte der nächsten Zeile (oder erzeuge Zeile am Ende) |
| `Tab` / `Shift+Tab` | Nächste / vorherige Zelle (links→rechts→nächste Zeile, mit Wrap am Ende) |
| `Esc`            | Cancel des aktuellen Edits |
| `Backspace` (leer) | Wenn die Zelle leer ist, droppt der Codec sie — kein „delete row"-Effekt |

### 5.4 Komponenten

- `<SheetView>` — Top-Level-Container. Bekommt `:doc: SheetDocument`, emittiert `update:doc`.
  - Hält lokale, mutable Kopien von `cells`, `schema`, `rows`.
  - Berechnet das angezeigte Grid: `schema.length` Spalten × `rows` Zeilen. Cells werden über ein Map-Lookup `cellsByAddress: Map<string, SheetCell>` resolved.
  - Inline-Edit via `<input type="text">` pro selektierter Zelle.
  - Add-Row hängt eine Zeile ans Ende (`rows++`); Add-Column appendet den nächsten freien Buchstaben (`A`, `B`, … `Z`, `AA`, `AB`, …).
  - Delete-Row löscht alle Cells dieser Zeile + dekrementiert `rows`. Delete-Column dito mit Spaltenbuchstabe.
  - Side-Panel (oder Toolbar-Menu) für Cell-Format: Color- und Background-Picker.

### 5.5 Visuelle Konventionen

- **Grid-Layout:** CSS-Grid `grid-template-columns: 2.5rem repeat(<n>, minmax(6rem, 1fr));` — Zeilennummern-Spalte links, dann N Spalten. Header-Zeile mit Spaltenbuchstaben oben.
- **Default-Größe:** 5 Zeilen × 3 Spalten beim leeren Sheet.
- **Sticky-Header:** Spalten-Header (`A`, `B`, `C`) und Zeilennummern-Spalte sticky beim Scrollen.
- **Aktive Zelle:** Border-Highlight in primary, Shadow.
- **Cell mit Formel:** subtiler Indikator (z.B. linker Strich in primary `box-shadow: inset 2px 0 0 hsl(var(--p))`) damit der User Formel-Cells erkennt; beim Edit erscheint der Formel-String.
- **Formel-Render:** Formel-Cells zeigen den ausgewerteten Wert aus dem `$computed`-Overlay; beim Edit erscheint der Formel-String (`=B2*1.5`). Ohne persistierten Overlay (z.B. Embed ohne Doc-Identity → kein `/sheet/calc`) fällt die Zelle auf den letzten bekannten computed Value bzw. den Formel-Text zurück.

---

## 6. Formel-Auswertung — Modell & Stand

Die Auswertung läuft **server-seitig** (Apache POI, `SheetEvalService`), nicht im Client — ein früher erwogener HyperFormula-Client-Ansatz wurde zugunsten der server-autoritativen Variante verworfen (eine Wahrheit, kein Doppel-Engine-Drift). Der Wire-Pfad steht in §4.

Es wird **kein** künstlicher Funktions-Subset erzwungen — POIs Formula-Evaluator deckt den vollen Excel-Funktionspool ab (Arithmetik `+ - * / ^ %`, Cell-/Range-Refs `A1`, `A1:B5`, `A:A`, `1:1`, `SUM`/`AVERAGE`/`MIN`/`MAX`/`COUNT`/`IF`/`AND`/`OR`/`NOT`/`CONCAT`/`LEN`/`UPPER`/`LOWER`/`ROUND`/`INT`/`MOD` und weit darüber hinaus). Nicht unterstützt bleiben Array-Formeln, externe Refs und eigene Funktionen — was POI nicht evaluieren kann, degradiert zu einem `error`-Value.

**Use-Cases:** Recipes oder Tools, die ein Sheet als strukturierte Berechnungs-Vorlage nehmen — der Server setzt User-Inputs in Quell-Cells, ruft `sheet_calc` und liest die Result-Cells aus dem `$computed`-Overlay.

Ebenfalls implementiert (waren früher als Future markiert): **Cell-Range-Selektion** mit Bulk-Format (§5.2), **erweiterte Pro-Cell-Formatierung** (`bold`/`italic`/`align`/`numberFormat`/`borders`, §2.1) und **XLSX/CSV-Import/-Export** (§4.2).

### 6.1 Noch offen: Mehr Spalten

ZZ → 702 Spalten reicht aktuell. Falls realistische Use-Cases das überschreiten, kann der Codec auf `AAA`-Form erweitert werden (`AAA`-`ZZZ` = 18.278 Spalten max). Reine Adressparser-Erweiterung.

---

## 7. Offene Punkte

- **Default-Grid-Größe** beim leeren Sheet: 5×3 vs. 10×5? Hängt vom Aspect-Ratio des Editors ab. v1: 5×3, kann angepasst werden.
- **Cell-Wert-Datentyp:** v1 speichert alles als String. Das macht JSON unhandlich (`"data": "10"` statt `"data": 10`). Trade-off: bei Number-Storage müsste der Codec Number/String-Coercion bei jedem Edit machen, und Formeln (`"=A1*2"`) sind sowieso Strings — Mischtyp wird hässlich. v1 String-only ist pragmatisch; v2 mit echtem Type-System (siehe §6.4) kann Datentypen formal einführen.
- **Formel-Quoting in YAML**: Codec quoted automatisch beim Schreiben (`data: "=A1*2"`). Beim Lesen wird der Wert als String coerced auch wenn er ohne Quotes geschrieben war (`data: =A1*2` würde von YAML als String geparsed, vorausgesetzt das `=` ist kein reserved indicator-Token an der Stelle).
- **Konsistenz von schema/rows mit den Cells:** Was passiert, wenn `schema: ['A', 'B']` gesetzt ist, aber `cells` einen Eintrag mit `field: C5` enthält? v1: Cell wird im Body erhalten (Round-trip-stabil), aber im Editor nicht angezeigt — der User sieht nur Spalten A und B. Sobald er Spalte C über „Add column" hinzufügt, taucht die Cell auf. Die Codec-Warnung ist optional.
- **Performance bei großen Sheets:** custom HTML-Table ist okay bis ~1000 Cells. Über 1000 wird Virtualisierung nötig — dann ist Wechsel zu `revogrid` o.ä. fällig. Bis dahin reicht v1.
