# Vancetope — Document Kind `tree`

> Specifies the **`tree` payload** for documents that carry a hierarchical, ordered set of items. Builds directly on the `list` schema — same per-item shape, same three on-disk formats — and adds `children`-based nesting.
> Siehe auch: [doc-kind-items](doc-kind-items.md) | [web-ui](web-ui.md)

---

## 1. Zweck

`kind: list` (siehe [doc-kind-items](doc-kind-items.md)) ist explizit **flach**. Sobald Items echte Hierarchie tragen — Outliner, Strukturpläne, Aufzählungen mit Unterpunkten — kommt `kind: tree` ins Spiel. Beide Kinds nutzen denselben Codec-Stil, ein anderes Item-Modell (rekursive `children`).

Trennung statt gemeinsamer Editor mit Mode-Switch:

- **list** ist 1D — Reorder ist eindimensional, Editor minimal.
- **tree** ist 2D — Reorder + Indent/Outdent. Andere Affordances, andere Tastenbelegung, andere D&D-Regeln.
- Ein gemeinsamer Editor müsste den Komplexitätsteil von tree auch list-Documents zumuten. Lieber zwei Komponenten.

**Was diese Spec festlegt:**
- Erweitertes Item-Schema (`children` rekursiv).
- Format-Mapping md/json/yaml mit Nesting.
- Editor-Verhalten v1 — Keyboard-Indent statt full-2D-Drag.

**Was sie nicht festlegt:**
- Multi-Select-Bulk-Operationen über Hierarchie-Grenzen (siehe §6).
- Drag-zwischen-Levels (§4 v1-Limit, §6 Future).
- `kind: mindmap` — eigenes Kind, eigene Spec, andere UI (graph-Layout).

---

## 2. Items-Modell

Pro Item:

| Feld       | Typ              | Pflicht | Bedeutung                                                                 |
|------------|------------------|---------|---------------------------------------------------------------------------|
| `text`     | `string`         | ja      | Anzeigetext, ein- bis mehrzeilig.                                         |
| `children` | `Item[]`         | nein    | Untergeordnete Items, rekursiv. Fehlend / leeres Array = Blatt-Knoten.    |

**Forward-Kompatibilität:** Wie bei `list` werden unbekannte Felder per `extra`-Map durchgeschleift (json/yaml). Markdown kann nur `text` + Nesting darstellen — andere Felder gehen beim md-Round-trip verloren, dokumentiertes Verhalten.

**Kanonische Form** (JSON):

```json
{
  "$meta": { "kind": "tree" },
  "items": [
    { "text": "parent", "children": [
      { "text": "child", "children": [
        { "text": "grandchild", "children": [] }
      ]}
    ]},
    { "text": "second top-level", "children": [] }
  ]
}
```

`children` darf für Blätter weggelassen oder als leeres Array geschrieben werden — beim Schreiben kanonisch `[]` für „explizit Blatt", weggelassen ist auch akzeptiert beim Lesen.

**Header-Konvention pro Format:** identisch zu [doc-kind-items §2](doc-kind-items.md#2-items-modell) — sowohl JSON als auch YAML tragen `kind` in einem `$meta`-Mapping am Top-Level. MD-Frontmatter unverändert.

---

## 3. On-Disk-Formate

### 3.1 Markdown

```markdown
---
kind: tree
---
- parent
  - child
    - grandchild
- second top-level
```

**Reading-Regeln:**
- Front-Matter wie bei `list` (`---`-Fences, flat key/value, `kind:` privilegiert).
- Body: jede Zeile, die mit `\s*[-*]\s+` beginnt, ist ein Item. Die Anzahl Leerzeichen **vor** dem Bullet-Marker bestimmt die Tiefe.
- Tiefen-Berechnung: Indent in Leerzeichen, geteilt durch **2** (zwei Leerzeichen pro Level — Markdown-Konvention). Tabs werden als 4 Leerzeichen interpretiert. Items, deren Indent kein Vielfaches von 2 ist, werden auf das nächst-flache Level gemappt.
- Ein Item, das tiefer eingerückt ist als sein direkter Vorgänger + 1, wird auf Vorgänger + 1 gekappt. Es gibt keine „Skip-Level"-Knoten.
- Continuation-Lines (Multi-Line-Text) wie bei `list`: Folge-Zeilen mit Indent ≥ Item-Indent + 2 *und* ohne eigenen Bullet-Marker hängen an `text` mit `\n`-Separator.

**Writing-Regeln:**
- Pre-order DFS. Pro Item: Indent (Tiefe × 2 Spaces) + `- ` + erste `text`-Zeile.
- Continuation: Folge-Zeilen mit Indent + 2 zusätzlichen Spaces.
- `extra`-Felder pro Item gehen verloren (md-Limitation).
- Trailing-Newline am EOF.

### 3.2 JSON

`$meta`-Wrapper für `kind`, `items` als Top-Level-Array mit `children: []` rekursiv. Beim Schreiben:
- 2-Space-Indent, pretty-printed über mehrere Zeilen.
- Reihenfolge der Top-Level-Keys: `$meta`, `items`, dann passthrough.
- Reihenfolge der Item-Keys: `text`, dann `children`, dann `extra`-Felder in Insertion-Reihenfolge.

### 3.3 YAML

```yaml
$meta:
  kind: tree
items:
  - text: parent
    children:
      - text: child
        children:
          - text: grandchild
            children: []
  - text: second top-level
    children: []
```

Single-Document mit `$meta` als erstem Top-Level-Key. Block-Style-Sequenzen, 2-Space-Indent, ein Item pro Zeile (mit Continuation-Block für Multi-Line `text`). String-Shorthand wie bei `list` wird bei Tree **nicht** akzeptiert: ein Item ohne `children` muss als Object geschrieben werden, weil sonst die Trennung zwischen „Item-Text" und „Sub-Item" mehrdeutig wird.

---

## 4. Server-Pfad

Wie `list`: **kein eigener Endpoint**, kein server-seitiger Parser. Der Editor lädt das Document via `GET /documents/{id}`, parsed im Browser, schreibt mit `PUT /documents/{id}` den serialisierten Body zurück. Der bestehende `HeaderStrategy`-Pfad mirrort `kind: tree` automatisch auf `DocumentDocument.kind` — keine Server-Änderung nötig.

---

## 5. Web-UI

### 5.1 Editor-Aktivierung

- **`kind === 'tree'`** + Format ∈ {md, json, yaml} → der Tree-Editor wird zusätzlich zum Raw-Editor angeboten. Tab-Wechsel `Tree` / `Raw`, Default `Tree`.
- Sonst: nur Raw-Editor.

Tab-Wechsel ist in-memory (Codec-Round-trip), keine REST-Calls. Save-Pfad ist der bestehende Document-Update-Pfad.

### 5.2 Funktionsumfang v1

| Feature                              | v1 | Notiz |
|--------------------------------------|----|-------|
| Read-only render (rekursiv)          | ✓  | erste Inkarnation |
| Add / edit / delete pro Knoten       | ✓  | inline edit, gleiche Tastenkürzel wie list |
| Reorder (drag & drop) im selben Level | ✓ | vue-draggable-plus, nested per Group `tree-{depth}` (oder gleicher Group-Name; Re-Parent-Test über parent-Path) |
| Indent / Outdent                     | ✓  | **Tastenkürzel only**: Tab / Shift+Tab im Edit-Modus |
| Add-child-Button am Item             | ✓  | erscheint im Hover, fügt leeres Item als erstes Child ein |
| Expand / Collapse                    | ✓  | per Knoten-Klick auf Disclosure-Triangle, persistiert nicht |
| Drag zwischen Levels (Re-Parent via Drag) | ✗ | siehe §6 |
| Multi-Select über Hierarchie         | ✗ | siehe §6 |

### 5.3 Tastenkürzel

Im Edit-Modus eines Knotens:

| Taste            | Aktion |
|------------------|--------|
| `Enter`          | Commit, neues Sibling-Item danach (gleiche Tiefe), Edit auf neuem Item |
| `Shift+Enter`    | Newline im `text` (mehrzeiliges Item) |
| `Tab`            | **Indent** — das aktuelle Item wird Child des direkten Vorgänger-Siblings. Edit bleibt aktiv, Cursor unverändert |
| `Shift+Tab`      | **Outdent** — das Item wandert eine Ebene nach oben (wird Sibling seines Parents). Wenn schon auf Top-Level: no-op |
| `Esc`            | Cancel |
| `Backspace` (leer) | Item löschen, Fokus auf vorigen Knoten (DFS-prev) |

**Indent-Regeln:**
- Indent funktioniert nur, wenn ein direktes Vorgänger-Sibling existiert. Erstes Sibling im Level → no-op.
- Children des indenteten Items wandern mit (das ganze Subbaum-Stück bleibt zusammen).
- Outdent verschiebt das Item *nach* dem aktuellen Parent (ans Ende der Sibling-Reihe des Parent-Parents). Children wandern mit.

### 5.4 Drag-Reorder-Regeln

- Innerhalb desselben Levels: Drag-Handle greifen, vertikal zwischen Siblings verschieben. Reorder unter dem gemeinsamen Parent.
- **Nicht erlaubt v1:** Item zwischen Levels per Drag verschieben. Dafür Tab/Shift+Tab.
- Implementierung: alle `VueDraggable`-Instanzen teilen sich denselben `group`-Name *nicht* — jede Ebene hat ihre eigene Group, sodass `vue-draggable-plus` Cross-Level-Drops von vornherein verbietet. Optisch klar: Items aus dem aktuellen Level zeigen Drop-Position an, andere Levels nicht.

### 5.5 Komponenten

- `<TreeView>` — Top-Level-Container, rendert die `<VueDraggable>` der Top-Level-Items.
- `<TreeNode>` — pro Knoten: Disclosure-Triangle, Drag-Handle, Text/Edit, Trash-Icon, Add-Child-Button. Enthält sich selbst rekursiv für seine `children` (umschlossen wieder von einer eigenen `<VueDraggable>` mit der Level-eigenen Group-ID).

### 5.6 Visuelle Konventionen

- **Indent pro Level:** 1.5rem links.
- **Disclosure-Triangle:** `▾` (offen) / `▸` (zu). Default offen. State liegt im Tree-Component, geht beim Reload verloren — keine Persistenz in v1.
- **Drag-Handle:** `⠿` wie bei list, aber pro Level-Instance separat.

---

## 6. Future (nicht v1)

### 6.1 Drag zwischen Levels (Re-Parent via Drag)

Vollständiges 2D-Drag mit Drop-Zonen zwischen Items, an Item-Endkanten und beim Hover über einen Knoten (= „mach mich zum Child"). Implementierungs-Schwerpunkte:

- **Drop-Zone-Detection:** beim `dragover` Position innerhalb der Row erkennen — obere Hälfte = Drop-Above, untere Hälfte = Drop-Below, X-Offset rechts vom Indent = „werde Child".
- **Self-Drop-Schutz:** ein Item darf nicht in seinen eigenen Subbaum gezogen werden. Beim Drag-Start markieren wir alle Knoten im Subbaum und blockieren Drops dort.
- **Live-Preview:** Indent-Indikator während des Drags zeigt, welche Tiefe bei Drop entstünde.

Das ist 3-4× mehr Code als die Keyboard-Variante und braucht eigene UX-Iteration. Wir machen das, sobald reale Nutzung zeigt, dass Tab/Shift+Tab nicht reicht.

### 6.2 Multi-Select über Hierarchie

`list` hat Shift-/Ctrl-Click-Selection und Bulk-Delete. In `tree` ist das offen:

- **Was passiert beim Bulk-Delete eines Parents** — Children mitlöschen oder hochpromoten? Beide Verhaltensweisen sind valid; das Default ist nicht eindeutig.
- **Range-Select über Levels** — der Range geht in der DFS-Reihenfolge, das ist intuitiv, aber visuell kann es verwirrend sein, weil die selektierten Knoten nicht zusammenhängen.

Lieber erst Use-Case warten, dann bauen.

### 6.3 Persistente Expand/Collapse

State pro Knoten beim Reload erhalten — entweder als per-User-Setting (`webui.tree.<docId>.collapsed`) oder direkt im Document als `extra`-Feld pro Item. Beide Wege haben Nachteile: User-Setting wächst unbegrenzt, Item-`extra` macht Document-Diffs weniger lesbar. Nicht jetzt.

---

## 7. Offene Punkte

- **Markdown-Indent-Größe:** 2 Spaces ist der gängige Default, aber 4 ist auch verbreitet. Codec liest **beide** (jeder Indent-Level wird beim Lesen normalisiert), schreibt kanonisch **2**.
- **Empty-Items in der Hierarchie:** ein leerer `text` mit `children` ist erlaubt — der Knoten wirkt als reines Gruppierungs-Element. Im md-Format wird er als `- ` ohne Text geschrieben. Beim Round-trip stabil.
- **Reihenfolge der Item-Keys** beim Schreiben: `text` zuerst, dann `children`, dann passthrough-`extra`. Reicht für jetzt; Recipe-Tooling und LLM-Output-Quality können die Konvention später bei Bedarf nachschärfen.
