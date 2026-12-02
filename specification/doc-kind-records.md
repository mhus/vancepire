# Vancetope — Document Kind `records`

> Specifies the **`records` payload** for documents that carry a flat, ordered table — a fixed schema in the metadata plus one record per item, with each record holding values for the schema's fields. Direct extension of [`kind: list`](doc-kind-items.md): same flat structure, same Bullet-pro-Item-Form in Markdown, aber pro Item ein Map-aus-Schema-Feldern statt eines einzelnen `text`-Strings.
> Siehe auch: [doc-kind-items](doc-kind-items.md) | [web-ui](web-ui.md)

---

## 1. Zweck

`kind: list` ist eine flache Item-Liste mit nur einem `text`-Feld. `kind: records` ist die natürliche Erweiterung dafür: **viele gleichförmige Datensätze**, jeder Datensatz hat **mehrere benannte Felder**, das Feldset wird einmal im Document-Header deklariert und gilt für alle Records.

Use-Cases:
- CRUD-artige Listen mit mehreren Spalten (Personen, Orte, Inventar, Lookup-Tables).
- Eingabe-Formulare für Recipes/Tools, bei denen die Felder fix sind.
- Strukturierte Note-Pads im Stil „eine Zeile pro Eintrag, Spalten beschreiben den Eintrag".

Abgrenzungen:
- **list**: ein `text` pro Item, kein Schema, keine Spalten. Records ist die direkte Erweiterung — derselbe Codec-Stil, gleiche on-disk-Form, nur reicheres Item-Modell.
- **records**: flach, fixes Feldset, ein Wert pro Feld pro Record. Tabellenartig. Bewusst **keine** Hierarchie — Schema-Invariante gilt für alle Records gleich; Sub-Records würden den globalen Schema-Begriff brechen und sind mit aktueller LLM-Output-Qualität unzuverlässig.
- **sheet**: eigenes, später zu spezifizierendes Kind für freie 2D-Sheets ohne Schema-Zwang.
- **dataset/tree-of-records** (hypothetisch): Hierarchie über Records-Gruppen ist additiv möglich, aber **nicht** Teil dieser Spec — würde ein eigenes Kind bekommen.

**Was diese Spec festlegt:**
- Schema-Deklaration im Header (Komma-separiert in md, Array in json/yaml).
- Pro-Record-Feldwerte (positional in md, named in json/yaml).
- Resilienz-Regeln: fehlende Felder → leer, unbekannte Felder → Pass-through.
- On-Disk-Format für md/json/yaml.
- Web-UI-Aktivierung (Tab `Records` zusätzlich zum Raw-Editor).

**Was sie nicht festlegt:**
- Feld-Typen (string/number/date/…). v1 ist alles `string`. Type-System ist eigener Spec-Schritt.
- Server-seitige Indexierung pro Feld. Records leben im `inlineText`-Body, nicht in eigenen Mongo-Spalten.
- Validierungs-Regeln (required, length, regex). Spätere Erweiterung.
- Schema-Editing über die UI (Spalten hinzufügen/umbenennen/löschen) — siehe §6.

**Naming:** Der Kind-Name ist `records` (Plural), passend zu den bestehenden `KIND_CREATE_OPTIONS` in `DocumentApp.vue` und der Liste in `instructions/web-ui.md`. Singular `record` würde der gleichen Konvention folgen wie `list`/`tree`/`sheet`/`graph` — falls gewünscht, ist das ein einfacher Rename, der hier explizit offen gelassen wird (siehe §7).

---

## 2. Schema und Records-Modell

### 2.1 Schema

Das `schema` deklariert die Reihenfolge **und** die Namen der Felder, die jeder Record hat. Es lebt als **Top-Level-Feld** im Document, nicht innerhalb der Records.

Zulässige Formen:

| Wo                | Form                                       | Beispiel                                     |
|-------------------|--------------------------------------------|----------------------------------------------|
| Markdown-Front-Matter | Komma-separierter String (eine Zeile)   | `schema: name, email, role`                 |
| JSON              | Array of strings                           | `"schema": ["name", "email", "role"]`       |
| YAML              | Block- oder Flow-Sequence of strings       | `schema: [name, email, role]`               |

**Field-Name-Regeln:**
- Whitespace um die Field-Names wird beim Lesen getrimmt.
- Case-sensitive (`Name` ≠ `name`).
- Empty-String als Field-Name ist nicht erlaubt; der Parser ignoriert leere Einträge (z.B. trailing comma `name, email, ` → 2 Felder).
- Doppelte Field-Names sind nicht erlaubt; bei Konflikt nimmt der Parser die erste Vorkommnis und ignoriert den Rest mit einem Codec-Warning (kein Throw — Resilienz).
- Empfohlene Form: `kebab-case` oder `camelCase`. Sonderzeichen außer `-`, `_`, `.` werden akzeptiert, sind aber stilistisch unerwünscht.

**Pflicht:** Das `schema`-Feld **muss** vorhanden und nicht-leer sein. Fehlt es:
- Markdown: `kind: records` ohne `schema:` → der Codec wirft `RecordsCodecError("Missing schema in front-matter")`.
- JSON/YAML: kein Top-Level `schema` (oder leeres Array) → `RecordsCodecError("Missing or empty schema")`.

Die UI fängt das ab und zeigt einen klaren Fehler-Hinweis im Records-Tab; der Raw-Editor bleibt nutzbar.

### 2.2 Record

Ein Record ist ein **Map<FieldName, Value>**. v1: alle Werte sind Strings; `null`/`undefined` werden beim Lesen als leerer String normalisiert.

| Feld         | Typ                            | Pflicht | Bedeutung                                                                 |
|--------------|--------------------------------|---------|---------------------------------------------------------------------------|
| `<schemaField>` | `string`                    | nein    | Wert für das Feld; fehlt es, gilt es als leer.                            |

**Resilienz-Regeln (Lesen):**
- Fehlt ein Schema-Feld in einem Record (md: weniger Werte als Schema-Felder; json/yaml: Key fehlt im Objekt), wird der Wert als `""` (leerer String) behandelt — **nicht** als Error.
- Hat ein Record **mehr** Werte als Schema-Felder:
  - Markdown: überzählige Werte werden in einen impliziten `extra._overflow: string[]` geschoben und beim Schreiben am Ende der Record-Zeile re-emittiert (Round-trip-stabil).
  - JSON/YAML: zusätzliche Object-Keys, die nicht im Schema stehen, landen in einem Pro-Record-`extra: Record<string, unknown>` (Pass-through wie bei list/tree).
- Werte, die kein String sind (Numbers, Booleans, Null in json/yaml): beim Lesen via `String(value)` normalisiert; `null` → `""`.

**Forward-Kompatibilität:** Wie bei list/tree haben Records ein `extra`-Feld, das unbekannte Schlüssel/überzählige Werte verlustfrei mit-rotiert.

**Kanonische Form** (JSON):

```json
{
  "$meta": { "kind": "records" },
  "schema": ["name", "email", "role"],
  "items": [
    { "name": "Alice", "email": "alice@ex.com", "role": "admin" },
    { "name": "Bob",   "email": "bob@ex.com",   "role": "user" },
    { "name": "Eve",   "email": "eve@ex.com",   "role": "viewer" }
  ]
}
```

Ein leeres Records-Document (`items: []`) ist gültig — es ist eine leere Tabelle mit definiertem Schema.

**Header-Konvention pro Format:** identisch zu [doc-kind-items](doc-kind-items.md) — sowohl JSON als auch YAML tragen `kind` in einem `$meta`-Mapping am Top-Level. `schema` bleibt bewusst **außerhalb** von `$meta` — als Array ist es kein Scalar und würde von `JsonHeaderStrategy`/`YamlHeaderStrategy` ohnehin gefiltert. Die typisierte Array-Form ist im Editor besser zu handhaben als ein flacher Komma-String.

---

## 3. On-Disk-Formate

### 3.1 Markdown

```markdown
---
kind: records
schema: name, email, role
---
- Alice, alice@ex.com, admin
- Bob, bob@ex.com, user
- "Eve, M.D.", eve@ex.com, "viewer, read-only"
```

Pro Record eine Bullet-Zeile. Werte werden positional dem Schema zugeordnet — der erste Wert ist `name`, der zweite `email`, der dritte `role`.

**Reading-Regeln:**
- Front-Matter wie list/tree (`---`-Fences). `schema:` ist Pflicht; alle anderen Front-Matter-Keys gehen in `doc.extra` (Pass-through).
- Body: Bullet-Zeilen (`\s*[-*]\s+`) sind Records. Jede Bullet-Zeile wird **CSV-light** geparst:
  - Werte sind Komma-getrennt.
  - Ein Wert in `"…"` ist ein **quoted value**: Komma im Inneren ist Teil des Werts, `""` innerhalb des Quotes ist ein Literal-`"`. Beispiel: `"Eve, M.D."`.
  - Leerzeichen um Trennkommas werden getrimmt; Leerzeichen innerhalb eines quoted-Werts bleiben erhalten.
  - Leerer Wert (zwei aufeinanderfolgende Kommas, `Alice, , admin`) → `""`.
- Continuation-Lines (Multi-Line-Werte): nicht unterstützt in v1. Wer Werte mit echten Newlines braucht, nutzt JSON/YAML. Markdown-Records bleiben einzeilig pro Bullet (Resilienz: Folge-Zeilen ohne Bullet werden ignoriert, nicht gemerged).
- Skip-Indent: `kind: records` ist flach. Eingerückte Bullets werden auf Top-Level normalisiert (so wie `kind: list`).

**Writing-Regeln:**
- Pre-Order, ein Record pro Bullet-Zeile.
- Wert-Encoding pro Feld:
  - Wenn der Wert keine Sonderzeichen enthält (`,` oder `"` oder führendes/trailing Whitespace): unquoted, getrimmt geschrieben.
  - Sonst: quoted (`"…"`), `"` darin als `""` escaped.
  - Werte mit Newlines können in Markdown nicht geschrieben werden — der Writer wirft `RecordsCodecError("Value contains newline; not representable in markdown form")`. Resilienz greift erst beim **Lesen** vorhandener Daten; beim **Schreiben** muss der Writer ehrlich abbrechen, sonst wäre der Round-trip kaputt.
- Trailing-Newline am EOF.
- `extra._overflow`-Werte hängen am Ende der Bullet-Zeile (kommagetrennt).

### 3.2 JSON

```json
{
  "$meta": { "kind": "records" },
  "schema": ["name", "email", "role"],
  "items": [
    { "name": "Alice", "email": "alice@ex.com", "role": "admin" },
    { "name": "Bob",   "email": "bob@ex.com",   "role": "user" }
  ]
}
```

**Reading-Regeln:**
- `kind` aus `$meta.kind`. Backward-Compat: legacy Top-Level-`kind` wird als Fallback akzeptiert.
- Top-Level-Object mit `schema`, `items`. Andere Top-Level-Keys (außer `$meta`) → `doc.extra`.
- `items` ist ein Array of Object. Jedes Object hat 0..n Schema-Field-Keys; alle übrigen Keys landen im Record-`extra`.
- String-Coercion: nicht-string Werte (number/boolean/null/array/object) werden via `String(v)` zu Strings, mit Ausnahme `null` → `""` und `undefined` → `""`.

**Writing-Regeln:**
- 2-Space-Indent.
- Reihenfolge der Top-Level-Keys: `$meta`, `schema`, `items`, dann `extra`-Pass-through.
- Reihenfolge der Record-Keys: erst Schema-Felder in Schema-Reihenfolge, dann `extra`-Keys in Insertion-Reihenfolge.
- Felder, die im Record leer sind (`""`), werden als `""`-String geschrieben (nicht weggelassen) — der Round-trip soll deutlich machen, dass das Feld bekannt, aber leer ist. Felder, die im Schema sind, aber im Record-`extra` lagen (sollte nicht passieren), werden zum Schema-Wert promotet.

### 3.3 YAML

```yaml
$meta:
  kind: records
schema: [name, email, role]
items:
  - name: Alice
    email: alice@ex.com
    role: admin
  - name: Bob
    email: bob@ex.com
    role: user
```

Single-Document: Top-Level-Mapping mit `$meta: { kind: records }` als erstem Key, gefolgt von `schema` und `items` auf derselben Ebene. Block-Style-Sequenzen für `items`, Flow-Style für das `schema`-Array.

**Reading-Regeln:**
- `kind` wird aus `$meta.kind` gelesen; `schema` und `items` liegen als Top-Level-Keys neben `$meta`.
- Schema-Block- und Flow-Form gleich akzeptiert; kanonisch geschrieben als Flow.

**Writing-Regeln:**
- Single-Document, 2-Space-Indent, `$meta` als erster Top-Level-Key.
- Schema kanonisch als Flow-Sequence (`[…]`) — kompakt und passend zum Markdown-CSV-String.
- Records kanonisch als Block-Mapping (Key/Value pro Zeile).

---

## 4. Server-Pfad

Wie list/tree/mindmap: **kein eigener Endpoint**, kein server-seitiger Records-Parser. Der Editor lädt das Document über `GET /documents/{id}`, parsed im Browser, schreibt mit `PUT /documents/{id}` den serialisierten Body zurück. Der `HeaderStrategy`-Pfad mirrort `kind: records` automatisch auf `DocumentDocument.kind`.

`schema` bleibt für den Server transparent — es ist nur ein Front-Matter-Key (md) bzw. ein Top-Level-JSON-/YAML-Key, der den `HeaderStrategy`-Pfad unverändert passiert.

---

## 5. Web-UI

### 5.1 Editor-Aktivierung

- **`kind === 'records'`** + Format ∈ {md, json, yaml} → Tabs `Records` (Default) / `Raw`.
- Sonst: nur Raw-Editor.

Beim Wechsel `Records → Raw` wird das parsed Modell zurück serialisiert, der Raw-Editor zeigt die kanonische Form. Beim Wechsel `Raw → Records` reparst der Codec den aktuellen Body. Round-Trip ist idempotent — kein Oszillieren über die Watch-Loop.

### 5.2 Funktionsumfang v1

| Feature                                | v1 | Notiz |
|----------------------------------------|----|-------|
| Read-only render (Tabelle)             | ✓  | Spalten aus `schema`, eine Zeile pro Record |
| Edit-pro-Zelle (inline)                | ✓  | Click → Editieren, Enter → commit + nächste Zeile, Tab → nächste Zelle |
| Add row                                | ✓  | „+ Eintrag" am Ende, fokussiert die erste Zelle |
| Delete row                             | ✓  | ✕-Icon pro Zeile |
| Reorder (drag-drop) der Zeilen         | ✓  | Drag-Handle wie bei list, vue-draggable-plus |
| Multi-Select über Zeilen + Bulk-Delete | ✓  | Cmd/Ctrl-Click + Shift-Click wie bei list |
| Schema bearbeiten (Spalten)            | ✓v2| Header-Editor: rename, add, delete, move — siehe §5.6 |
| Validation pro Feld                    | ✗  | v2 |
| Sortieren / Filtern                    | ✗  | v2 |

### 5.3 Tastenkürzel

| Taste            | Aktion |
|------------------|--------|
| `Enter`          | Commit der aktuellen Zelle, springe in die gleiche Spalte der nächsten Zeile (oder erzeuge neue Zeile, wenn am Ende) |
| `Tab` / `Shift+Tab` | Nächste / vorherige Zelle (zeilenübergreifend, links→rechts→nächste Zeile) |
| `Esc`            | Cancel der aktuellen Edits |
| `Backspace` (leer) | Wenn alle Zellen der Zeile leer sind und Backspace in einer leeren Zelle kommt: Zeile löschen, Fokus in die vorherige Zeile/Spalte |
| `Cmd/Ctrl-Click` | Multi-Select toggle pro Zeile |
| `Shift-Click`    | Range-Select pro Zeile |

### 5.4 Komponenten

- `<RecordsView>` — Top-Level-Container. Bekommt `:doc: RecordsDocument`, emittiert `update:doc`. Verwaltet:
  - lokales Schema-Array (Mutable Copy + Re-Emit nach Mutation).
  - lokales Items-Array (Mutable Copy + Re-Emit nach Mutation).
  - Inline-Edit-State (welche Zelle gerade editiert).
  - Multi-Selection-Set (Set<number> der Zeilen-Indizes).
  - Schema-Mode-Flag (siehe §5.6).
  - Drag-Handler über `vue-draggable-plus`.
- Schema-Header zeigt die Feldnamen als Spalten-Titel — read-only im Display-Modus, voll editierbar im Schema-Modus.
- Verwendet `VButton` für Aktionen, reine Tailwind-Layout-Klassen für das Grid. Keine DaisyUI-Klassen außerhalb der Bibliothek.

### 5.5 Visuelle Konventionen

- **Grid-Layout:** CSS-Grid mit `grid-template-columns: 1.25rem repeat(<n>, minmax(8rem, 1fr)) auto;` — Drag-Handle, n Spalten, Action-Slot (Delete-Row im Display-Modus, „+ column"-Button im Schema-Modus).
- **Schema-Header-Reihe:** sticky Top, font-mono für Feldnamen, im Schema-Modus mit kontrastierendem Hintergrund-Tint (`hsl(var(--p) / 0.06)`).
- **Empty-Zelle:** italic-graue Placeholder (`—`), klickbar wie eine gefüllte Zelle.
- **Aktive Zelle:** Border-Highlight, Shadow analog zum List-Editor.
- **Body im Schema-Modus:** `opacity: 0.55 + pointer-events: none` — Zeilen bleiben sichtbar, sind aber gegen Cell-Edit, Drag und Row-Delete inert.
- **Bulk-Action-Bar:** sticky am unteren Rand, identisch zum List-Editor (`{count} selected · Clear · Delete selected`). Wird im Schema-Modus ausgeblendet.

### 5.6 Schema-Editor (v2)

Toggle-basierter Modus, in dem die Schema-Header-Zeile zur editierbaren Spaltenleiste wird. Erreichbar über den `Edit schema`-Button in der Toolbar oben. Implementiert in `RecordsView.vue` v2.

**Operations** (alle direct-apply, kein separater Commit-Schritt; jede Mutation emittiert sofort einen frischen `RecordsDocument`):

| Operation       | UI                                          | Effekt auf Records |
|-----------------|---------------------------------------------|--------------------|
| Spalte umbenennen | Inline-Input pro Header-Zelle, commit auf `blur`/`Enter` | Wert wandert in jedem Record vom alten Key auf den neuen Key. |
| Spalte hinzufügen | `+`-Button in der Action-Slot-Spalte rechts | Neue Spalte mit Default-Name `column_<N>` (kleinster freier Index); jeder Record bekommt für das neue Feld `""`. |
| Spalte löschen   | `✕`-Button pro Spalte                       | Schema-Eintrag entfernt; entsprechender Key in jedem Record gelöscht. Disabled wenn nur eine Spalte übrig (Schema muss non-empty bleiben). |
| Spalte verschieben | `←`/`→`-Buttons pro Spalte                | Schema-Index swap; Record-Werte unverändert. |

**Validation:**
- Rename auf leeren String → reverted, Toolbar zeigt Fehler („Column name cannot be empty").
- Rename auf einen Namen, der schon einer anderen Spalte gehört → reverted, Toolbar zeigt Fehler („Another column is already named '<name>'").
- Lösch-Versuch auf die letzte Spalte → no-op, Toolbar zeigt Fehler („A records document needs at least one column.").
- Default-Namens-Generator wählt automatisch einen freien `column_<N>`, sodass `addColumn` nie kollidiert.

**Constraints im Schema-Modus:**
- Cell-Edit (Body-Zellen) ist deaktiviert — `startEdit` ist no-op.
- Row-Drag ist deaktiviert (`VueDraggable :disabled="schemaMode"`).
- Row-Delete-Button verschwindet aus den Body-Zeilen.
- Multi-Select / Bulk-Bar sind ausgeblendet.

**Reorder-Strategie**: Spalten-Reorder via `←/→` statt Drag, weil das Header-Grid und die Body-Grid-Spalten exakt gleiche Positionen brauchen — Drag-and-Drop für Spalten würde Layout-Re-Sync zwischen Header und Body erzwingen, was die UX-Komplexität versus dem Nutzen nicht rechtfertigt.

**Renames sind explizit** und nicht durch Position-Diff abgeleitet: jeder Header hat einen Input gebunden an seinen aktuellen Schema-Eintrag (`:value="field"`, `@change="renameColumn"`), sodass „rename auf X" und „delete + add X" semantisch unterschiedlich bleiben — der erste ist verlustfrei, der zweite verliert die alten Werte. Add/Delete sind separate Buttons, kein Schreibvorgang im Input löst irgendeine Add/Delete-Logik aus.

---

## 6. Future (nicht v1, nicht v2)

### 6.1 Field-Typen

Schema wird zu `[{ name: string, type: 'string'|'number'|'date'|'boolean' }]` erweitert. Typ-spezifische Inputs (Date-Picker, Number-Stepper, Checkbox). Validation und Format-Round-Trip pro Typ. Eigener Spec-Punkt — der String-Default in v1 ist absichtlich, damit existierende Records keinen Migrationspfad brauchen.

### 6.2 Sortieren, Filtern, Suchen

Spalten-Header werden klickbar (sort), zusätzlich ein Filter-Input pro Spalte oder ein global Search-Box. Beides ist UI-Layer, der das `items`-Array virtuell projektiert — die On-Disk-Reihenfolge ändert sich nicht.

### 6.3 Validation-Regeln

Pro Feld: required, regex, min/max, enum-Liste. Schema wird zu `[{ name, type, validation? }]`. Editor zeigt Inline-Errors. Kommt nach Field-Typen.

### 6.4 Export (CSV / TSV)

Records sind nahe an CSV. Ein „Export CSV"-Button im Editor produziert RFC-4180-konformes CSV. Optionaler Import via File-Picker — der Spaltenname wird gegen das Schema gematcht. Eigener Spec-Punkt.

### 6.5 Soft-Delete für Spalten

Beim Löschen einer Spalte werden die Werte aus jedem Record verworfen. Eine sicherere Variante würde sie unter `extra._removed.<oldName>` parken, sodass ein Undo möglich bleibt. v2 wählt bewusst hart-delete für Einfachheit; v3-Variante ist additiv.

---

## 7. Offene Punkte

- **Kind-Name `records` vs. `record`:** Plural matched bestehende `KIND_CREATE_OPTIONS`, Singular wäre konsistenter mit `list`/`tree`/`mindmap`/`graph`/`sheet`. Default ist hier Plural; Wechsel auf Singular ist ein Rename-PR über `KIND_CREATE_OPTIONS` + Spec-Datei + `buildKindStub`.
- **CSV-Light vs. echtes RFC-4180:** v1 implementiert Quoting für Komma und Doublequote, aber **keine** Newlines in Werten. Echtes RFC-4180 erlaubt eingebettete Newlines in quoted values. Für Vancetope-Records mit Multi-Line-Texten ist JSON/YAML der dokumentierte Weg.
- **`extra._overflow`** vs. silent-drop: überzählige Werte in Markdown werden konserviert. Alternative wäre stiller Verlust beim Speichern. Konservierung gewinnt — sonst geht beim Hin-und-her durch UI-Tabs Daten verloren.
- **Reihenfolge der Schema-Felder bei mehrfacher Mention** (`schema: name, email, name`): Parser nimmt die erste Vorkommnis und droppt Duplikate. Alternative wäre Throw — wir bleiben bei resilient.
- **Whitespace in Field-Namen:** trimmen am Komma-Splitting, aber `"name with spaces"` als quoted Schema-Feld? In v1 nicht vorgesehen — Field-Names sind tokenartig. Bei realem Bedarf nachschärfen.
