# Vancetope — Document Kinds with Items

> Specifies the **`items` payload** for documents that carry an ordered list of small records — currently the privileged `kind: list`. Defines a single canonical model that maps to three on-disk formats (markdown, JSON, YAML) and round-trips losslessly.
> Siehe auch: [web-ui](web-ui.md) | [recipes](recipes.md) | DocumentDocument / DocumentHeader

---

## 1. Zweck

Documents in Vancetope haben einen `kind`-Header (siehe `DocumentHeader.kind`). Bei einigen Kinds — `list` ist der erste — besteht der eigentliche Inhalt aus einer **geordneten Folge kleiner, gleichförmiger Items**. Das Web-UI soll für solche Documents:

- **spezialisierte Editoren/Views** anbieten (CRUD, Drag-and-Drop, Multi-Select), zusätzlich zum vorhandenen Raw-Editor.
- **format-agnostisch** arbeiten — derselbe Editor bedient Markdown-, JSON- und YAML-Dokumente.

Damit das funktioniert, brauchen Server und Client ein gemeinsames Item-Schema und eine deterministische Round-trip-Konvention zwischen den drei Formaten und einem typisierten Item-Modell.

**Was diese Spec festlegt:**
- Das kanonische Item-Schema (Felder, Pflicht/Optional, Forward-Kompatibilität).
- Die On-Disk-Form pro Format (md, json, yaml).
- Round-trip-Garantien beim Lesen/Schreiben.
- Einen Stub für `kind: tree` als logische Erweiterung — **nicht in v1**.

**Was sie nicht festlegt:**
- UI-Layout, Tastenkürzel, Drag-and-Drop-Library — siehe `web-ui.md`.
- Speicherung im DB-Document selbst — die Items leben weiterhin im `inlineText`-Body, dieselbe Persistenz wie alle Documents.

---

## 2. Items-Modell

Ein Document mit `kind: list` ist **flach** — eine einzelne Item-Folge ohne Nesting. Jedes Item ist ein Objekt mit:

| Feld    | Typ      | Pflicht | Bedeutung |
|---------|----------|---------|-----------|
| `text`  | `string` | ja      | Anzeigetext des Items, ein- bis mehrzeilig erlaubt. |

**Forward-Kompatibilität:** Spätere Felder (`done`, `tags`, `id`, `dueAt`, …) sind möglich, ohne das Schema zu brechen — Parser akzeptieren unbekannte Felder und tragen sie unverändert wieder zurück (lossless round-trip). Die initiale v1-Implementierung **schreibt** nur `text`; vorhandene Zusatzfelder beim Lesen bleiben erhalten und werden beim Schreiben mit ausgegeben.

**Kanonische Form** (JSON):

```json
{
  "$meta": { "kind": "list" },
  "items": [
    { "text": "erstes item" },
    { "text": "zweites item" }
  ]
}
```

`items` ist eine `List<Item>`; ein leeres Document (`items: []`) ist gültig.

**Header-Konvention pro Format** (wird vom Server-`HeaderStrategy`-Pfad gelesen, der `kind` auf `DocumentDocument.kind` mirrort):

| Format   | Header | Body |
|----------|--------|------|
| Markdown | `---`-Frontmatter mit `kind: list` (siehe §3.1) | Bullet-Liste nach dem schließenden Fence |
| JSON     | Top-Level-Object `"$meta": { "kind": "list" }` | übrige Top-Level-Keys (`items`, etc.) neben `$meta` |
| YAML     | Top-Level-Mapping mit `$meta: { kind: list }` als erstem Key | `items` etc. auf derselben Ebene neben `$meta` |

Hintergrund: server-seitige `JsonHeaderStrategy` und `YamlHeaderStrategy` erkennen `kind` ausschließlich in der kanonischen `$meta`-Form — sonst wird `kind` nicht gemirrort und Kind-Filter brechen. JSON und YAML sind in der Header-Konvention exakt symmetrisch.

---

## 3. On-Disk-Formate

### 3.1 Markdown — `kind: list`

Die On-Disk-Form ist eine **reine Bullet-Liste** im Body, nach dem üblichen Front-Matter-Block:

```markdown
---
kind: list
---
- erstes item
- zweites item
```

**Reading-Regeln:**
- Der Front-Matter-Parser liest `kind: list` aus den `---`-Fences (siehe `MarkdownHeaderStrategy`); für die Items zählt nur der Body **nach** dem schließenden Fence.
- Eine Zeile, die mit `- ` (Dash + Space) oder `* ` beginnt, ist ein Item; alles nach dem Marker ist `text` (getrimmt).
- Mehrzeilige Items: jede Folge-Zeile, die mit mindestens **2 Leerzeichen** eingerückt ist und nicht selbst ein Bullet beginnt, wird Teil des `text` des vorigen Items (mit `\n` als Trennzeichen).
- Nesting durch tiefere Einrückung (`  - sub-item`) ist **nicht erlaubt** in `kind: list`. Wenn ein Parser solche Zeilen sieht, behandelt er sie wie einen Folge-`text`-Anteil oder ignoriert sie — niemals erzeugt er sub-items. (Das wird `kind: tree`, siehe §5.)
- Leerzeilen zwischen Items werden ignoriert, aber beim Schreiben nicht reproduziert.

**Writing-Regeln (Round-trip):**
- Front-Matter wird unverändert beibehalten (Server-Schreibpfad lässt das Header-Pre-Block in Ruhe).
- Items werden als `- {text}` ausgegeben, eine Zeile pro Item, in Reihenfolge.
- Mehrzeiliger `text` wird mit zwei Leerzeichen Continuation-Indent ausgegeben.
- Items, die Zusatzfelder ungleich `text` tragen, werden in Markdown **nicht** persistierbar serialisiert — sie würden bei Round-trip verloren gehen. Praktische Konsequenz: Wer die typisierten Editoren mit Markdown-Items nutzt, lebt mit `text`-only. Wer mehr braucht (`done`, `tags`, …), wechselt auf json/yaml.

### 3.2 JSON

```json
{
  "$meta": { "kind": "list" },
  "items": [
    { "text": "erstes item" },
    { "text": "zweites item" }
  ]
}
```

**Reading-Regeln:**
- Parser akzeptiert den Object-Form. `kind` wird aus `$meta.kind` gelesen; legacy Top-Level-`kind` wird als Fallback akzeptiert (Backward-Compat).
- Optional: `items` als `string[]` (kompakter shorthand) — dann wird jeder String zu `{ "text": "..." }` befördert.
- Unbekannte Top-Level-Keys (anderes als `$meta`, `items`) bleiben erhalten und werden als Top-Level zurückgeschrieben (passthrough). Unbekannte Item-Keys ebenso.
- Reihenfolge der Top-Level-Keys: kanonisch `$meta` zuerst, dann `items`, dann passthrough.

**Writing-Regeln:**
- 2-Space-Indent, ein Item pro Zeile (oder pretty-printed über mehrere Zeilen, wenn das Item Zusatzfelder hat).
- Trailing newline am EOF.

### 3.3 YAML

```yaml
$meta:
  kind: list
items:
  - text: erstes item
  - text: zweites item
```

**Reading-Regeln:**
- Top-Level-Mapping mit `$meta` als reserviertem Key, der `kind` (und ggf. weitere scalar-Keys) trägt; übrige Top-Level-Keys (`items`, passthrough) bilden den Body.
- Optional: `items` als reine String-Sequenz (`- erstes item`) — dann gleiches `text`-Promote wie bei JSON.
- Unbekannte Keys bleiben erhalten (passthrough).

**Writing-Regeln:**
- Single-Document, 2-Space-Indent, `$meta` als erster Top-Level-Key, Block-Style-Sequenzen (`- text: …`).
- Trailing newline am EOF.

---

## 4. Server-Pfad

**Kein neuer Endpoint, kein Server-side Parser für Items.** Der List-Editor lädt das Document über den vorhandenen `GET /documents/{id}` (mit `inlineText` im Body), parsed im Browser, editiert lokal, schreibt mit `PUT /documents/{id}` (oder dem bestehenden Update-Path) den neu serialisierten Body zurück. Begründung:

- Doppelter Parser-Pfad (Server + Client) wäre Redundanz, wenn der Editor sowieso ein typisiertes Item-Modell im Browser braucht.
- Forward-kompatible Felder schleift der Client-Parser über eine `extra`-Map durch — beim Save wird der gesamte Body neu serialisiert; nicht-angefasste Felder bleiben erhalten.
- Beide Editoren (Raw + List) schreiben über denselben Document-Update-Pfad — keine getrennte Conflict-/ETag-Behandlung.

Server-seitig bleibt nur die existierende **`HeaderStrategy`-Pipeline** (Front-Matter-Parser für `kind`-Mirror, siehe `MarkdownHeaderStrategy` / `JsonHeaderStrategy` / `YamlHeaderStrategy`) — die ist unabhängig vom Item-Body und schon da.

Falls später CLI/Mobile dieselbe Item-Logik brauchen, kommt der Parser dort separat dazu — YAGNI für v1.

---

## 5. Web-UI

### 5.1 Editor-Aktivierung

Der Document-Editor kennt schon den `kind`-Wert pro Item in der Liste (siehe `DocumentSummary.kind`). Wenn der User ein Document öffnet:

- **`kind === 'list'`** + Format ∈ {md, json, yaml} → der List-Editor wird **zusätzlich** zum Raw-Editor angeboten. Tab-Wechsel oben (`List` / `Raw`), Default `List`.
- Sonst: nur Raw-Editor wie bisher.

Beim Wechsel `Raw → List` parst der Client den aktuellen Body **in-memory** (kein Server-Round-trip); beim Wechsel `List → Raw` wird das Item-Modell zurück serialisiert und in den Raw-Editor geschrieben. Der Save-Button schreibt den serialisierten Body über den **bestehenden** Document-Update-Pfad (`PUT /documents/{id}`) — kein neuer Endpoint.

Ein In-Flight-Switch zwischen Tabs wirft eine Bestätigung „ungespeicherte Änderungen", wenn der jeweils sichtbare Editor unsaved changes hat.

### 5.2 Funktionsumfang v1

| Feature        | v1 | Notiz |
|----------------|----|-------|
| Read-only render | ✓ | erste Inkarnation |
| Add / edit / delete | ✓ | inline Edit pro Item |
| Reorder (drag-drop) | ✓ | Library: `vue-draggable-plus` |
| Multi-select | ✓ | Shift-/Ctrl-Click, dann Bulk-Delete |
| Indent / outdent | ✗ | gehört zu `kind: tree` |
| Done-Toggle | ✗ | wenn `done`-Feld kommt |
| Tags pro Item | ✗ | wenn `tags`-Feld kommt |

### 5.3 Komponenten

- `<ListView>` — read-only-Render, ein `<ul>` mit per-Item-Row.
- `<ListEditor>` — wraps `<ListView>` + drag-handle, edit-Modus, multi-select.
- Verwendet **DaisyUI-Primitives** für Buttons (`btn-ghost btn-sm`), Inputs (`input input-bordered`) — keine eigenen Klassen außerhalb `src/components/`.

### 5.4 Tastenkürzel (target)

- `Enter` auf einer Item-Row → neue Row danach, Cursor in Edit.
- `Backspace` auf leerer Row → Row löschen, Fokus ins vorige Item.
- `Esc` im Edit-Modus → Cancel.
- `Cmd/Ctrl-Click` → Multi-Select toggle.
- `Shift-Click` → Range-Select.

---

## 6. `kind: tree` (zukünftig, **nicht** in v1)

Sobald Nesting gebraucht wird, kommt `kind: tree` als zweiter Items-Variant. Schema-Skizze:

```yaml
$meta:
  kind: tree
items:
  - text: parent
    children:
      - text: child
        children: []
```

- Same `ItemsService`-Pipeline, separater `TreeItem`-Recordtyp mit `children: List<TreeItem>`.
- Markdown-Form nutzt Indent-Nesting (`  - sub-item`), die für `kind: list` ausdrücklich verboten ist.
- Editor bekommt `Tab` / `Shift+Tab` für Indent/Outdent.
- Ein Tree kann **nicht** als List geladen werden und umgekehrt — Editor-Wahl folgt strikt dem `kind`-Wert.

Ziel der Trennung: Liste und Baum haben unterschiedliche UI-Affordances (Drag-and-Drop ist bei Liste 1D, bei Baum 2D); ein gemeinsamer Editor mit Mode-Switch wäre unnötig komplex.

---

## 7. `kind: checklist` (separate Spec)

Dritter Items-Variant: flache Item-Folge **mit Status pro Item** (open, done, in_progress, blocked, review, needs_info, deferred, delegated, waiting) plus optionalem `priority`-Feld. Markdown-Form nutzt die GFM-Checkbox-Syntax erweitert auf Single-Char-Status (`- [<char>] text`). Eigener Kind statt optionales Feld auf `list`, damit der Editor immer eine Status-Spalte hat und der MD-Round-trip pro Kind eindeutig ist.

Vollständige Spezifikation: **[doc-kind-checklist.md](doc-kind-checklist.md)**.

Verhältnis zu dieser Spec:
- Item-Modell, Top-Level-Schema (`$meta` / `items` / `extra`), Format-Mapping-Konventionen (JSON/YAML/MD), Server-Pfad (kein Server-Parser, Client-Round-trip via `PUT /documents/{id}`) und UI-Komponenten-Familie (`<ListView>`/`<ListEditor>` analog `<ChecklistView>`/`<ChecklistEditor>`) sind gemeinsam.
- Delta: `status`-Feld pro Item (Pflicht mit Default), `priority`-Feld (optional), Char-Mapping in der MD-Bullet-Box, Status-Dropdown + Aggregat-Header im Editor.

Eine eventuelle Kombination mit Nesting (`kind: tree-checklist`) ist im Open-Points-Abschnitt der Checklist-Spec angerissen, **nicht in v1**.

---

## 8. Offene Punkte

- **Mehrzeilige Item-Texte in Markdown-Round-trip** — Continuation-Indent funktioniert, ist aber stilistisch nicht jedermanns Sache. Alternative: Einzeilig erzwingen, zusätzliche Zeilen verwerfen. Entscheidung pendet bis zum ersten echten Use-Case.
- **Sort-Order beim Schreiben** — Keys innerhalb eines Items: `text` zuerst, dann `extra` in Insertion-Order. Reicht für jetzt; falls die LLM-Output-Round-trip-Quality leidet, wird das in `recipes.md` § Tooling separat geregelt.
- **DB-Index auf `kind`** — gibt es bereits über `DocumentDocument.kind`. Items selbst landen nicht in eigenen Mongo-Spalten; die Item-Folge bleibt ausschließlich im `inlineText`-Body. Falls Bulk-Queries („alle Items mit `done: false` über alle list-Documents") gebraucht werden, ist das ein separater Spec-Punkt.
