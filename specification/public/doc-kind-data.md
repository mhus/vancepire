# Vancetope — Document Kind `data`

> Specifies the **`data` payload** for documents that carry an arbitrary, free-form data tree — objects, arrays, and primitive types. Designed as a **container that other tools or processes consume**, not as a thing humans hand-edit through a structured editor. The Web-UI offers a Preview-only viewer; raw editing is the only write path.
> Siehe auch: [doc-kind-items](doc-kind-items.md) | [doc-kind-records](doc-kind-records.md) | [web-ui](web-ui.md)

---

## 1. Zweck

`kind: data` ist die *strukturlose* Schwester der typisierten Kinds. Wo `list` / `tree` / `records` / `sheet` ein klares Item-Modell vorgeben und einen passenden Editor mitbringen, ist `data` ausdrücklich **frei**: das Document hält irgendein JSON- / YAML-Objekt, das von Tools oder Prozessen geschrieben und gelesen wird.

**Use-Cases:**
- Konfiguration für ein Tool, die im Projekt-Doc-Pool liegt (`config.yaml` mit `kind: data`).
- Output eines Workers, der strukturierte Daten produziert (z.B. eine Suchergebnis-Liste mit URLs + Scores), die ein Recipe später wieder einliest.
- Eingabe-Bündel für einen Worker (Parameter-Set, Fixture-Daten).
- Generelles „strukturiertes Notebook" — Key-Value-Sammlung, Tag-Liste, Lookup-Tabelle ohne Schema-Zwang.

**Abgrenzung zu den anderen Kinds:**

| Kind        | Struktur                              | Editor                | Wer schreibt typisch? |
|-------------|---------------------------------------|-----------------------|-----------------------|
| `list`      | Flache Item-Liste, ein Text pro Item  | List-Editor (CRUD)    | Mensch im Editor      |
| `tree`      | Hierarchische Items                   | Tree-Editor           | Mensch im Editor      |
| `records`   | Tabelle mit fixem Schema              | Records-Editor        | Mensch im Editor      |
| `sheet`     | 2D-Sheet mit Formeln                  | Sheet-Editor          | Mensch im Editor      |
| `mindmap`   | Graph mit Layout                      | Mindmap-Editor        | Mensch im Editor      |
| `graph`     | Knoten + Kanten                       | Graph-Editor          | Mensch im Editor      |
| **`data`**  | **Beliebig (Objekt / Array / Skalar)** | **Preview, kein Editor** | **Tools / Prozesse**, gelegentlich Mensch im Raw-Editor |
| `text`      | Freitext                              | Raw                   | Mensch im Raw-Editor  |
| `schema`    | Schema-Definition                     | Raw                   | Mensch im Raw-Editor  |

`data` und `text` sind die zwei „kein eigener Editor"-Kinds — `text` für Markdown-Prosa, `data` für strukturierte Maschinen-Daten.

**Was diese Spec festlegt:**
- On-Disk-Formate JSON und YAML.
- Header-Konvention (gleicher `kind`-Mirror-Pfad wie list/records).
- Pass-through-Garantie: was an Top-Level-Keys / Werten reinkommt, kommt unverändert wieder raus (verlustfrei).
- Web-UI-Aktivierung: Preview-Tab als Default (read-only Tree-View), Raw-Tab für tatsächliches Editieren.

**Was sie nicht festlegt:**
- Validierung gegen ein Schema. `data` ist per Definition unstrukturiert. Wer Schema will, nutzt `records` (mit fixem Header) oder zukünftig `kind: schema` als Validator-Sidecar.
- Markdown-Form. Es gibt **kein** `kind: data` für Markdown — Markdown trägt strukturierte Daten schlecht und der Editor-Pfad braucht keinen md-Codec. Wer „Markdown mit YAML-Front-Matter" haben will: `kind: text` reicht.
- Index-Pfade oder server-seitige Strukturzugriffe. Der Server liest und schreibt nur den ganzen Body; Datenpfad-Zugriffe (z.B. `data.users[0].id`) sind Sache der konsumierenden Tools.
- Größe-Limits jenseits der bestehenden Document-Limits (Inline-Threshold, Storage-Backed bei größeren Bodies — gleiche Regeln wie für jedes andere Doc).

---

## 2. Daten-Modell

Ein `data`-Document besteht aus zwei Teilen:

- **Header** (`$meta` in JSON, erstes Doc in YAML). Trägt mindestens `kind: data`, optional weitere Top-Level-Scalar-Keys, die der `HeaderStrategy`-Pfad mirrort.
- **Body** (alles andere). Beliebige JSON-/YAML-konforme Struktur:
  - Objekte (`Map<String, Value>`)
  - Arrays / Listen (`List<Value>`)
  - Strings, Numbers, Booleans, `null`

Es gibt **keinen** `items`-Wrapper, **kein** `schema`, **keinen** vorgegebenen Top-Level-Shape. Der ganze Body ist frei. Top-Level kann ein Objekt, ein Array oder sogar ein Skalar sein — alles was JSON / YAML als Top-Level-Wert akzeptieren.

**Round-Trip-Garantie:** Lesen + Schreiben ist verlustfrei. Reihenfolge von Object-Keys bleibt erhalten (Insertion-Order). Kommentare in YAML gehen verloren — das ist der einzige akzeptierte Round-Trip-Verlust und gilt für alle Vancetope-Codecs gleichermaßen.

**Was bleibt unbeobachtet:**
- Cycles in der Datenstruktur: weder JSON noch YAML können sie nativ. `data` macht keine Cycle-Detection — ein Tool, das Cycles produziert, bekommt einen Codec-Error vom Underlying-Library.
- Spezielle YAML-Tags (`!!set`, `!!omap`, etc.): werden nicht erhalten; das YAML-Library nutzt nur Standard-Types beim Round-Trip. Wer Set-Semantik braucht, modelliert sie als Array und de-dupliziert beim Konsum.

---

## 3. On-Disk-Formate

### 3.1 JSON

```json
{
  "$meta": { "kind": "data" },
  "anything": "user choice",
  "nested": {
    "tags": ["urgent", "review"],
    "count": 42,
    "active": true
  },
  "list_of_things": [
    { "id": 1, "label": "alpha" },
    { "id": 2, "label": "beta" }
  ]
}
```

**Reading-Regeln:**
- `kind` aus `$meta.kind`. Backward-Compat: legacy Top-Level-`kind: "data"` wird als Fallback akzeptiert.
- Alle übrigen Top-Level-Keys neben `$meta` sind der Body — verlustfrei in `doc.data` (ein generisches `Record<string, unknown>`/`unknown` Field) gehalten.
- Top-Level kann auch ein Array oder Skalar sein. In dem Fall existiert kein `$meta`-Wrapper-Slot; der Codec akzeptiert das, mirrort `kind: data` aber **nicht** automatisch — solche Dokumente müssen den `kind` über die Document-Metadata-API gesetzt bekommen oder werden vom `HeaderStrategy`-Pfad nicht als `data` erkannt. Empfehlung: Top-Level-Object mit `$meta` ist die kanonische Form.

**Writing-Regeln:**
- 2-Space-Indent.
- `$meta` immer als erster Top-Level-Key bei Object-Form.
- Body-Keys in Insertion-Order.
- Trailing-Newline am EOF.

### 3.2 YAML

```yaml
$meta:
  kind: data
anything: user choice
nested:
  tags: [urgent, review]
  count: 42
  active: true
list_of_things:
  - id: 1
    label: alpha
  - id: 2
    label: beta
```

Single-Document: Top-Level-Mapping mit `$meta` als erstem Key (trägt `kind`), gefolgt von beliebigen Body-Keys auf derselben Ebene. Top-Level-Array/Scalar wird ebenfalls akzeptiert — dann existiert kein Platz für `$meta`, der `kind` muss über die Document-Metadata-API gesetzt sein.

**Reading-Regeln:**
- Top-Level-Mapping → `$meta.kind` wird ausgelesen und gemirrored, die übrigen Top-Level-Keys sind der Body.
- Mapping ohne `$meta` → kein Header-Mirror; Body sind alle Top-Level-Keys.
- Top-Level-Array/Scalar → Body verbatim, kein Header.
- Kommentare gehen beim Round-Trip verloren — wer Kommentare halten will, dokumentiert in einer Sidecar-`*.md`.

**Writing-Regeln:**
- Single-Document, 2-Space-Indent, `$meta` als erster Key bei Object-Form.
- Block-Style für tiefe Strukturen, Flow-Style für kompakte Arrays von Skalaren (analog zu records).
- Trailing-Newline am EOF.

### 3.3 Markdown

Nicht unterstützt. `kind: data` in Markdown-Front-Matter wird vom UI als „use JSON or YAML for data" abgewiesen; der Raw-Editor bleibt nutzbar (es bleibt ja eine `.md`-Datei), aber der Preview-Tab ist deaktiviert. In der Praxis: Documents werden mit dem passenden Format (`.json` / `.yaml`) angelegt, der `kind: data`-Mode setzt das voraus.

---

## 4. Server-Pfad

Wie alle anderen Kinds: **kein eigener Endpoint**, kein server-seitiger Data-Parser. `GET /documents/{id}` liefert den ganzen Body, `PUT /documents/{id}` schreibt ihn zurück. Der `HeaderStrategy`-Pfad (`JsonHeaderStrategy` / `YamlHeaderStrategy`) erkennt `kind: data` im `$meta` bzw. ersten Doc und mirrort auf `DocumentDocument.kind` — derselbe Code wie für list/records/etc.

Tools / Prozesse, die das Document konsumieren oder produzieren, gehen über die normale Document-Tool-Suite (`doc_read`, `doc_write`, `doc_import_url`) — sie sehen den Body als String und parsen ihn selbst. Es gibt **keinen** Pfad-Zugriff auf einzelne Felder über REST; das wäre Sache eines `data_get(path)`-Tools auf einer höheren Ebene und nicht Teil dieser Spec.

---

## 5. Web-UI

### 5.1 Editor-Aktivierung

- **`kind === 'data'`** + Format ∈ {json, yaml} → Tabs `Preview` (Default) / `Raw`.
- **`kind === 'data'`** + Format = md → nur Raw-Editor; ein dezenter Hinweis in der Toolbar empfiehlt JSON oder YAML.
- Sonstige Format/Kind-Kombinationen: nur Raw-Editor.

Wechsel `Preview → Raw`: kein Re-Serialize nötig (Preview ist read-only — der Raw-Body ist die Wahrheit). Wechsel `Raw → Preview`: der Codec parst den aktuellen Body und rendert das Tree-View; bei Parse-Fehler zeigt der Preview-Tab eine kompakte Fehler-Karte (Zeile, Spalte, Erwartung) anstelle des Trees.

### 5.2 Funktionsumfang v1 — Preview-Tab

| Feature                                | v1 | Notiz |
|----------------------------------------|----|-------|
| Read-only Tree-View                    | ✓  | JSON-/YAML-Struktur als kollabierbarer Tree |
| Expand / Collapse pro Node             | ✓  | Click-Toggle, Cmd/Ctrl-Click expandiert rekursiv |
| Type-Badges (Object / Array / Primitive) | ✓ | Kleines Label rechts neben dem Key |
| Search / Filter im Tree                | ✗  | v2 |
| Copy-Path zur Node                     | ✗  | v2 |
| Editieren im Preview                   | **bewusst nein** | „freie Ablage, Editor nur Preview, editiert wird in der Datei selbst" — Spec-Forderung |

**Edit-Pfad:** Tab-Wechsel auf `Raw`. Dort ist der unveränderte Datei-Body editierbar wie bei jedem anderen text-basierten Dokument. Save geht über den Raw-Editor; Preview spiegelt nach Save automatisch.

### 5.3 Visuelle Konventionen

- **Tree-Layout:** Indented List, ein Knoten pro Zeile. Indent in 1.25 rem-Schritten, Twisty (`▸`/`▾`) am Anfang jeder Knoten-Zeile, Key in `font-mono`, Wert in der Default-Schrift mit Type-Färbung (Strings normal, Numbers blau-tönig, Booleans grün/rot, `null` grau-italic).
- **Arrays:** Index als Key (`[0]`, `[1]`, …) in `font-mono` plus Type-Badge `Array(<n>)`.
- **Objects:** Key in Quotes wenn Whitespace / Sonderzeichen, sonst nackt. Type-Badge `Object(<n keys>)`.
- **Tiefe Strukturen:** kein Hard-Cut der Verschachtelungstiefe; UI ist der vertikale Scroll-Container. Default-Zustand bei Render: alle Top-Level-Knoten expandiert, alles tiefer collapsed — sonst werden große Configs unhandlich.
- **Lange Werte:** Strings > 200 Zeichen werden mit `…` abgeschnitten und expandieren auf Click in einen kleinen Modal/Popover.
- **Keine DaisyUI-Klassen** außerhalb der Komponenten-Bibliothek (`VCard` für die Outer-Box, reine Tailwind-Layout-Klassen für Grid und Spacing).

### 5.4 Komponenten

- `<DataView>` — Top-Level-Container. Bekommt `:doc: DataDocument` (parsed Body + meta), zeigt Preview oder Raw entsprechend dem aktiven Tab. Emittiert `update:doc` nur aus dem Raw-Tab — der Preview-Tab ist stumm.
- `<DataNode>` — rekursive Komponente für einen Tree-Knoten. Rendert sich selbst plus alle Children. Eigener `expanded`-State, kein globales Store-Bedürfnis.

### 5.5 Parse-Fehler im Preview-Tab

Wenn der Raw-Body kein gültiges JSON / YAML ist, zeigt der Preview-Tab eine fokussierte Fehler-Karte statt dem Tree:

```
─ Parse error ──────────────────────────
This document is not valid <json|yaml>.

  Line 7, column 12:
    expected ',' or '}' before string

  Edit the file in the Raw tab to fix.
─────────────────────────────────────────
```

Kein automatisches Reparieren. Kein Render-Versuch eines Teilbaums — alles oder nichts. Der Raw-Tab bleibt voll funktional und ist der Fix-Pfad.

---

## 6. Future (nicht v1)

### 6.1 Pfad-Zugriff über Tools

Ein `data_get(documentId, path)` / `data_set(documentId, path, value)`-Tool, das punktuelle Reads und Writes auf eine `data`-Dokument-Struktur erlaubt — ähnlich `jq`/`yq`-Pfade. Würde dem ganzen Document-Pool eine Strukturoperator-Ebene geben. Eigener Spec-Schritt.

### 6.2 Schema-Validierung als Sidecar

Ein optionales `schema:`-Feld im Header (oder `schemaRef:` auf ein anderes Document mit `kind: schema`), gegen das der Codec validieren kann. v1 ist bewusst schemalos, weil der Großteil der Use-Cases keine harte Struktur braucht.

### 6.3 Diff-View beim Save

Wenn ein Tool das Document überschreibt, wäre ein „diff seit letztem Save"-View nützlich, damit der User sieht, was die Maschine geändert hat. UI-Layer, kein Codec-Belang.

### 6.4 Search im Preview

Volltext-Suche über Keys und Werte mit Highlight im Tree. Schöne UX, aber nicht v1.

---

## 7. Offene Punkte

- **Kanonische Form bei Top-Level-Array:** soll der Codec ein Top-Level-Array akzeptieren oder es vor dem Speichern in ein Object mit Key `items` einwickeln? v1 akzeptiert beides; Empfehlung in der UI: Top-Level-Object, weil `$meta` dort sauber unterzubringen ist.
- **YAML-Anker / Aliase:** der Library-Default expandiert sie beim Lesen. Round-Trip ist deshalb nicht wirklich verlustfrei wenn der User Anker nutzt — die Anker werden zu Inline-Werten. Akzeptierter Trade-off, weil Vancetope-Tools Anker selten produzieren.
- **Sehr große Bodies (> Inline-Threshold):** das Document wird Storage-Backed (gleicher Mechanismus wie für andere Kinds). Der Preview-Tab muss die Inhalte streamen können, oder man zeigt einen „Body too large for preview, use a tool to access"-Fallback. v1: Inline-Threshold reicht; storage-backed `kind: data` ist ein Spec-Punkt für später.
- **Default-Format beim Anlegen:** wenn der User „neues `kind: data`-Document" wählt, soll der Stub `.json` oder `.yaml` sein? Vorschlag: YAML — kompakter, Mensch-lesbarer, von Tools genauso gut konsumierbar.
