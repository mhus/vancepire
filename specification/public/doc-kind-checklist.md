# Vancetope — Document Kind `checklist`

> Specifies the **`checklist` payload** for documents that carry a flat list of actionable items with per-item status — todos, action-items aus Meetings, Review-Checklists, Recipes, Pre-Flight-Checks. Erweiterung der `kind: list` Familie um ein `status`-Feld. Markdown-Round-trip nutzt erweiterte GFM-Checkbox-Syntax (`- [<char>] text`).
> Siehe auch: [doc-kind-items](doc-kind-items.md) | [doc-kind-records](doc-kind-records.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Use-Cases: persönliche Todo-Liste, Action-Items aus Meeting-Notes (`extract_actions` schreibt direkt einen Checklist-Body), Review-Checklists vor Releases, Pre-Flight für Workflows, Onboarding-Step-Tracking, Bug-Triage. Primärer Use-Case ist **LLM-Output** — der Worker extrahiert Aufgaben aus Quellen, legt sie als Checklist-Document ab, der User pflegt den Status. Sekundär: User legt manuell eine Liste an und nutzt den Editor.

**Abgrenzung zu `kind: list`:** Ein `list` ist eine geordnete Bullet-Liste ohne Status (z.B. Einkaufsliste, Aufzählung, Stichpunkte). Ein `checklist` ist eine geordnete Liste **actionable Items mit Status** — open/done und weitere Zustände wie blocked, in_progress, waiting. Trennung als eigener Kind statt optionales Feld auf `list`:

- Editor-Komplexität sinkt: Checklist-Editor hat **immer** eine Status-Spalte, List-Editor hat **nie** eine. Kein runtime-Toggle „zeige ich Status-UI?"
- Mental Model: Wer eine Datei „Einkaufsliste" als `list` anlegt, will kein Status-Feature; wer eine „Sprint-TODOs" als `checklist` anlegt, will es. Der Kind macht die Absicht explizit.
- Markdown-Round-trip: `list` schreibt `- text`, `checklist` schreibt `- [<char>] text`. Beide Formen sind sauber und mischen sich nicht.

**Abgrenzung zu Projektmanagement:** Vancetope ist Think Tool, kein Asana (`vision.md` §7, CLAUDE.md „Was Vancetope NICHT ist"). Checklists haben **keine** Due-Dates, **keine** Assignees, **keine** Cross-Document-Aggregation („alle blocked-Items über alle Projekte"), **keine** Notifications. Wer das will, exportiert nach Linear/Jira/Todoist. Das `priority`-Feld (high/low) ist die einzige Strukturdimension neben `status`, weil Prio-Filter in einer 50-Item-Liste tatsächlich nützlich ist und keinen Slippery-Slope zum PM-Tool öffnet.

**Designprinzip — Status als Single-Char in Markdown.** Erweitert die GFM-Checkbox-Syntax (`- [ ]`/`- [x]`) um weitere Single-Char-Marker (`[~]`, `[/]`, `[!]`, …). Konvention angelehnt an [Obsidian Tasks](https://publish.obsidian.md/tasks/Getting+Started/Statuses), divergiert bewusst an einzelnen Stellen (siehe Char-Mapping in §2.2). Vorteile:

- Markdown-Round-trip-stabil: der Status lebt im Text, nicht in Sidecar-Metadata.
- LLM-freundlich: Char-für-Status ist im Trainingsmaterial gängig.
- Single-Token-Edit: User kann `[x]` zu `[!]` ändern, ohne YAML-Frontmatter zu öffnen.

**Designprinzip — Prio orthogonal zum Status.** Ein Item kann gleichzeitig „blocked **und** wichtig" sein. Deshalb kein gemeinsamer Char-Slot. Prio ist ein optionales separates Feld:

- JSON/YAML: `priority: "high"` (oder `"low"`).
- Markdown: Trailing-Tag `#prio:high` am Zeilenende — vom Parser herausgelöst, beim Schreiben am Ende der Zeile reproduziert.

**Designprinzip — Editor mit Status-Column, Drag-Reorder, Inline-Cycle.** Der Web-UI-Editor ist das primäre Affordance. Status-Dropdown pro Row, Click auf Checkbox cyclet `open → in_progress → done → open`, Drag-Handle für Reorder, Aggregat-Header oben (`12 items · 5 done · 2 blocked · 3 in_progress`). Raw-Tab für YAML/JSON/MD-Direct-Edit bleibt zugänglich (analog zu `list`).

**Was diese Spec festlegt:**

- Top-Level: `items` (Array von Item-Objekten), übernommen aus `doc-kind-items.md`.
- Item-Schema: `text` (pflicht), `status` (pflicht mit Default `open`), `priority` (optional), `extra` (Pass-Through).
- Status-Char-Mapping für Markdown-Round-trip.
- Format-Mapping: JSON, YAML, Markdown (alle drei voll round-trip).
- Web-UI-Aktivierung: zwei Tabs (`Checklist` / `Raw`), Status-Dropdown, Drag-Reorder, Aggregat-Header.
- Tooling: Standard-`doc_*` Tools; `extract_actions` als Bonus (Bonus, v2).

**Was sie nicht festlegt:**

- Due-Dates, Reminders, Recurrence — explizit out-of-scope (PM-Slippery-Slope).
- Assignees / Delegate-To-User. Free-form-Tags am Item-Text wie `@alice` reichen; keine User-Resolution.
- Cross-Document-Aggregation („alle open-Items über alle Checklists"). Wenn jemand das braucht, ist das ein separater Spec-Punkt (Knowledge-Graph-Query?).
- Nested Subtasks. Flat in v1. Wenn Nesting kommt, wird das `kind: tree-checklist` als vierter Items-Variant (siehe `doc-kind-items.md` §6 und Open Points unten).
- Eigene `checklist_*` Tools für granulares Item-Editing. v1 nutzt Standard-Document-Edit, der LLM schreibt den ganzen Body. Wenn LLMs damit struggeln, kommt `checklist_set_status(id, status)` etc. in v2.

---

## 2. Daten-Modell

### 2.1 Top-Level

Identisch zu `doc-kind-items.md` §2:

| Feld    | Typ                       | Pflicht | Bedeutung                                                       |
|---------|---------------------------|---------|-----------------------------------------------------------------|
| `kind`  | `string` = `"checklist"`  | ja      | Für die Dispatcher-Erkennung. Header-Form: `$meta.kind` siehe §3.|
| `items` | `array<Item>`             | ja      | Flache Item-Folge. Leerer Array ist gültig (leere Checkliste).  |
| `extra` | `object`                  | nein    | Pass-Through für unbekannte Top-Level-Keys, round-trip-stabil.  |

### 2.2 Item

| Feld       | Typ                | Pflicht | Bedeutung                                                                                       |
|------------|--------------------|---------|-------------------------------------------------------------------------------------------------|
| `text`     | `string`           | **ja**  | Anzeigetext, ein- oder mehrzeilig.                                                              |
| `status`   | `string` (enum)    | nein    | Default `"open"`. Erlaubte Werte siehe Char-Mapping unten.                                      |
| `priority` | `string` (enum)    | nein    | `"high"` oder `"low"`. Fehlend = normal.                                                        |
| `extra`    | `object`           | nein    | Pass-Through für unbekannte Item-Keys, round-trip-stabil.                                       |

**Status-Char-Mapping (Markdown ↔ Modell):**

| MD-Char | `status`-Wert    | Bedeutung                       | Obsidian-Tasks-Kompat |
|---------|------------------|---------------------------------|------------------------|
| ` ` (Leerzeichen) | `open`           | offen, noch nicht angefasst     | ✓ (identisch)          |
| `x`     | `done`           | erledigt                        | ✓ (identisch)          |
| `~`     | `in_progress`    | in Bearbeitung                  | ✗ (Obsidian: `/`)      |
| `/`     | `review`         | in Review / wartet auf Feedback | ✗ (Obsidian: `/` für in_progress) |
| `!`     | `blocked`        | blockiert                       | ✗ (Obsidian: `!` für important) |
| `?`     | `needs_info`     | benötigt Klärung                | ✓ (≈ Obsidian-question)|
| `-`     | `deferred`       | verschoben                      | ≈ (Obsidian: `-` für cancelled) |
| `>`     | `delegated`      | weitergegeben                   | ≈ (Obsidian: `>` für forwarded) |
| `<`     | `waiting`        | wartet auf externe Antwort      | ≈ (Obsidian: `<` für scheduled) |

Bewusste Divergenz zu Obsidian-Tasks: `[~]` für in_progress (statt `/`), `[/]` für review, `[!]` für blocked. Grund: User-Konvention ist klarer auf Status-Semantik fokussiert, Obsidian mischt Status und Priorität in derselben Char-Familie. Wer ein Obsidian-Vault importiert, kann später mit einem `obsidian_to_vance_checklist`-Tool re-mappen — out-of-scope v1.

Großbuchstaben (`X`, `~` vs. `~`, etc.) werden case-insensitive akzeptiert beim Lesen; beim Schreiben kanonisch klein.

**Unbekannte Chars** (`[Z]`, `[#]`, `[*]`, …): Parser liest sie als **status `open`** und legt den Original-Char in `extra._statusChar`. Beim Schreiben wird `extra._statusChar` bevorzugt, damit Custom-Chars erhalten bleiben. Keine harte Fehlerklasse — Toleranz vor Strenge.

### 2.3 Priority

Drei Stufen: `high`, normal (fehlend), `low`. Mehr braucht es nicht; eine 5-stufige Eisenhower-Matrix gehört in ein PM-Tool. Markdown-Repräsentation als Trailing-Tag:

- `- [ ] Bug fixen #prio:high` → `{ text: "Bug fixen", status: "open", priority: "high" }`
- `- [x] Doc lesen #prio:low` → `{ text: "Doc lesen", status: "done", priority: "low" }`

Parser akzeptiert `#prio:high` / `#prio:low` an beliebiger Stelle in der Zeile, entfernt sie aus `text`. Beim Schreiben wird der Tag konsistent am Zeilenende reproduziert.

### 2.4 Validierung

Permissiv (analog zu `kind: calendar`):

- Items ohne `text` werden silent gedropt (eine leere Bullet `- ` ist kein Item).
- Items mit `status` außerhalb des Char-Mappings werden zu `open` plus `extra._statusChar` (siehe oben).
- Unbekannte Top-Level- und Item-Keys landen in `extra`.
- Mehrzeilige `text` (siehe `doc-kind-items.md` §3.1 Continuation-Indent) bleiben erlaubt.

---

## 3. Format-Mapping

### 3.1 Markdown (kanonisch)

```markdown
---
kind: checklist
---
- [ ] erste Aufgabe
- [x] erledigte Aufgabe
- [~] gerade in Arbeit #prio:high
- [!] blockiert — warte auf Decision von Alice
- [>] an Bob delegiert
- [/] PR ist offen, wartet auf Review
- [?] unklar ob das wirklich gebraucht wird
- [-] verschoben auf Q3
- [<] warte auf Support-Ticket
- [ ] Niedrige Prio #prio:low
```

**Reading-Regeln:**

- Front-Matter-Parser liest `kind: checklist` aus den `---`-Fences (siehe `MarkdownHeaderStrategy`).
- Pro Body-Zeile, die mit `- ` oder `* ` beginnt, wird ein Item erkannt.
- Direkt nach dem Bullet-Marker wird ein optionaler `[<char>]`-Block geparsed (mit Pflicht-Space dahinter): erkennt den Status-Char (Char-Mapping §2.2).
- Trailing-Tags `#prio:high` / `#prio:low` werden aus dem Text-Anteil herausgelöst.
- Plain Bullet ohne Checkbox (`- text`): Lenient — wird als `{ text, status: "open" }` interpretiert. Beim nächsten Save als `- [ ] text` zurückgeschrieben (kanonische Form).
- Mehrzeilige Items: Continuation-Indent (mind. 2 Leerzeichen) hängt an `text` an, gleich wie `kind: list` (`doc-kind-items.md` §3.1).
- Nesting durch tiefere Einrückung ist **nicht erlaubt** in `kind: checklist` (analog zu `list`). Wenn Nesting kommt, ist das `kind: tree-checklist`, siehe Open Points.

**Writing-Regeln:**

- Front-Matter bleibt unverändert.
- Pro Item: `- [<char>] {text}{ #prio:<level>}?`.
- `<char>` aus dem Status-Char-Mapping; bei Custom-Char aus `extra._statusChar`.
- Prio-Tag am Zeilenende, durch Space getrennt.
- Mehrzeiliger `text` mit Continuation-Indent von 2 Leerzeichen pro Folge-Zeile.
- Status `open` wird als `[ ]` geschrieben (Leerzeichen), nicht als leerer `[]`.

### 3.2 JSON

```json
{
  "$meta": { "kind": "checklist" },
  "items": [
    { "text": "erste Aufgabe" },
    { "text": "erledigte Aufgabe", "status": "done" },
    { "text": "gerade in Arbeit", "status": "in_progress", "priority": "high" },
    { "text": "blockiert — warte auf Decision von Alice", "status": "blocked" },
    { "text": "an Bob delegiert", "status": "delegated" }
  ]
}
```

**Reading-Regeln:**

- `kind` aus `$meta.kind`, legacy Top-Level-`kind` als Fallback (Backward-Compat).
- `items` Array von Objects mit `text` (Pflicht), `status` (optional, Default `open`), `priority` (optional), beliebige weitere Keys → `extra`.
- Items ohne `text` werden silent gedropt.
- `items: string[]` (kompakter Shorthand, von `doc-kind-items.md` übernommen): jeder String wird zu `{ text, status: "open" }`.

**Writing-Regeln:**

- Pretty-Printed, 2-Space-Indent.
- Key-Order pro Item: `text`, `status` (nur wenn != `open`), `priority` (nur wenn gesetzt), `extra` in Insertion-Order.
- Trailing newline am EOF.

### 3.3 YAML

```yaml
$meta:
  kind: checklist
items:
  - text: erste Aufgabe
  - text: erledigte Aufgabe
    status: done
  - text: gerade in Arbeit
    status: in_progress
    priority: high
  - text: blockiert — warte auf Decision von Alice
    status: blocked
  - text: an Bob delegiert
    status: delegated
```

**Reading-Regeln:** Symmetrisch zu JSON, plus `items: string[]` Shorthand.

**Writing-Regeln:** Block-Style-Sequenzen, 2-Space-Indent, `$meta` zuerst, `items` Key-Order pro Item wie JSON.

---

## 4. Web-UI

Bei `kind == "checklist"` und mime ∈ {md, json, yaml} zeigt der Document-Editor zwei Tabs:

- **Checklist** — `ChecklistView.vue` (read-write Editor, Default-Tab).
- **Raw** — Standard `CodeEditor` für MD/YAML/JSON-Direct-Edit.

Beide Editoren teilen sich die Document-Save-Pipeline (siehe `doc-kind-items.md` §4: kein Server-Parser, Client-Round-trip, Save über `PUT /documents/{id}`).

### 4.1 Aggregat-Header

Oben über der Item-Liste, eine Zeile, klein und unaufdringlich:

```
12 items · 5 done · 2 blocked · 3 in_progress · 2 open
```

Nur Status mit Count > 0 werden angezeigt, in der Reihenfolge `done`, `blocked`, `in_progress`, `review`, `waiting`, `needs_info`, `delegated`, `deferred`, `open`. Klick auf einen Counter filtert die Liste auf diesen Status (Toggle).

### 4.2 Item-Row

Pro Item eine Zeile:

- **Status-Indikator** (Click-Target): Checkbox/Icon mit Status-Farbe. Click cyclet `open → in_progress → done → open` (häufigste Transition). Long-Press / Right-Click öffnet Status-Dropdown mit allen 9 Werten.
- **Text** (Inline-Edit auf Click): mehrzeiliger Text mit `Enter` für neue Row, `Shift+Enter` für Zeilenumbruch im Item.
- **Priority-Badge** (optional, rechts neben Text): `↑` für high, `↓` für low. Click toggelt high → low → none → high.
- **Drag-Handle** (links, on hover): für Reorder via `vue-draggable-plus`.

### 4.3 Status-Farben und Icons

| Status        | Icon (heroicons / custom) | Farbe (DaisyUI-Token)  |
|---------------|---------------------------|------------------------|
| `open`        | leere Box                 | `base-content/40`      |
| `done`        | gefüllte Box mit Check    | `success`              |
| `in_progress` | Halbmond / Spinner-Icon   | `info`                 |
| `review`      | Auge                      | `accent`               |
| `blocked`     | Verbotsschild / `X`-Kreis | `error`                |
| `needs_info`  | Fragezeichen-Kreis        | `warning`              |
| `deferred`    | Pause-Icon                | `base-content/60`      |
| `delegated`   | User-mit-Pfeil-rechts     | `secondary`            |
| `waiting`     | Sanduhr                   | `base-content/60`      |

Konkrete Heroicon-Namen werden bei der Implementation festgelegt; die Tabelle ist Semantik-Vorgabe, kein Klassen-Cheatsheet.

### 4.4 Tastenkürzel

- `Enter` auf einer Item-Row → neue Row darunter mit Status `open`, Cursor in Edit-Modus.
- `Backspace` auf leerer Row → Row löschen, Fokus ins vorige Item.
- `Esc` im Edit-Modus → Cancel.
- `Space` (während Row-Fokus, nicht Edit) → Status-Cycle wie Click auf Checkbox.
- `Cmd/Ctrl+1..9` → Status setzen (1=open, 2=done, 3=in_progress, …). Mapping in der Status-Dropdown sichtbar.
- `Cmd/Ctrl+↑`/`Cmd/Ctrl+↓` → Item nach oben/unten verschieben.
- `Cmd/Ctrl-Click` → Multi-Select toggle.
- `Shift-Click` → Range-Select.

### 4.5 Inline-Rendering im Chat

Fence-Block ` ```checklist` (oder `kind: checklist` Frontmatter in einem `markdown`-Fence) rendert `ChecklistView.vue` im `inline` Mode — read-only, kompakter (kein Drag-Handle, kein Inline-Edit, nur Aggregat-Header + Item-Liste mit Status-Icons). Click auf eine Row öffnet das Source-Document.

### 4.6 Konvertierung zwischen `list` und `checklist`

Wenn ein User ein `list`-Document zu `checklist` macht (Kind-Wechsel im Properties-Panel):

- Jedes Item bekommt `status: "open"` als Default.
- MD-Form wird beim nächsten Save kanonisch umgeschrieben: `- text` → `- [ ] text`.

Umgekehrt (`checklist` → `list`):

- `status`-Feld wird verworfen. **Warnhinweis** im UI vor der Konvertierung („Status-Information geht verloren, fortfahren?").
- MD-Form: `- [<char>] text` → `- text`.
- `priority`-Feld + `#prio:*`-Tags werden ebenfalls verworfen, gleicher Warnhinweis-Bullet.

---

## 5. Tooling

### 5.1 Standard-Document-Tools

`checklist`-Documents werden mit den Standard-Tools verwaltet:

- `doc_write(kind="checklist", path="checklists/<name>.md", content=…)` — neue Checkliste anlegen.
- `doc_read(path|id)` / `doc_edit(path|id, …)` — Body bearbeiten (LLM schreibt MD/YAML/JSON).
- `doc_list_in_folder("checklists/")` — Übersicht.

Der LLM ist trainiert, Markdown-Checkbox-Syntax zu schreiben — `doc_write` mit `content` als MD-String funktioniert ohne Schema-Erklärung im Prompt für Standard-`open`/`done`-Cases. Für die erweiterten Status-Chars wird ein Manual `manuals/checklist-status-chars.md` angelegt, das vom `eddie`/`arthur`-Prompt via Hook geladen wird, wenn der User „status", „blocked", „in progress" etc. erwähnt.

### 5.2 `extract_actions` (v2, geplant)

Aus einer Quelle (Document-Path, Chat-Range, Email-Import) eine Checkliste erzeugen. Parameter:

- `sourceRef` — Path, Id oder Chat-Message-Range.
- `outputPath` — Default `checklists/extracted-<timestamp>.md`.
- `projectId` — Default: aktives Projekt.

Returns: `{ path, itemCount, size, vanceUri, markdownLink }`.

v2 wenn der Use-Case oft genug aufkommt, dass ein dedizierter Tool das Prompt-Token-Budget spart. v1 wird das einfach mit `doc_write` + LLM-Inferenz gemacht.

### 5.3 v2 — geplant, nicht in v1

- `checklist_set_status(path|id, itemIndex|itemText, status)` — granular ohne Full-Body-Rewrite.
- `checklist_add_item` / `checklist_remove_item` — analog.
- `checklist_stats(path|id)` → `{ total, open, done, blocked, … }` — wenn ein anderer Worker den Fortschritt einer Checkliste lesen will.

---

## 6. Renderer-Verhalten — Edge-Cases

- **Leere Checkliste:** Empty-State im View (`VEmptyState` mit „Noch keine Items. Drücke `Enter` um zu starten.").
- **Item mit `extra._statusChar`:** Renderer zeigt den Custom-Char als kleines Badge neben der Status-Box; Click öffnet Standard-Status-Dropdown plus Eintrag „Custom: `[<char>]`".
- **Mehrzeiliger `text`:** View rendert mit `whitespace-pre-line`, Edit-Modus zeigt `<textarea>`. Continuation-Indent in MD-Source wird beim Anzeigen verworfen.
- **Ungültiger `priority`-Wert** (z.B. `priority: "urgent"`): wird wie fehlend behandelt (normal); Wert bleibt in `extra` und wird beim Schreiben round-trip-erhaltend zurückgegeben.
- **Mixed Plain-Bullets und Checkboxes** in MD beim Lesen: Plain-Bullets werden als `open` interpretiert, Save schreibt kanonisch mit `[ ]`. **Erwartetes Verhalten**, keine Warning.

---

## 7. Mapping zu anderen Vancetope-Konzepten

- **Memory:** Checklist-Documents werden in den Project-RAG indexiert (Default `ragEnabled: 'auto'` für md/yaml/json mime, siehe `doc-kind-items.md` Annahme). Status- und Prio-Felder sind kompakt genug, dass RAG-Treffer auf „was ist blocked?" funktionieren.
- **Knowledge Graph:** Items sind keine Knoten v1. Wenn jemand „alle blocked-Tasks als Subjekte eines Insight" will, ist das ein separater Spec-Punkt.
- **Settings:** Keine speziellen Settings v1.
- **Wizards:** v2 könnte einen `wizard:checklist-new` anbieten, der den User durch „Titel? Initiale Items? Default-Prio?" führt — aktuell nicht.
- **Recipes / Manuals:** Manual `manuals/checklist-status-chars.md` (siehe §5.1) erklärt dem LLM die erweiterten Chars. Engine-Prompts bleiben kompakt; das Manual wird via `manual_read('checklist-status-chars')` on-demand geladen.

---

## 8. Offene Punkte

- **Nested Subtasks** — Geplant als `kind: tree-checklist` (vierter Items-Variant, nach `list` / `tree` / `checklist`). Vier Kinds für jede Kombination aus {flat, tree} × {ohne Status, mit Status} sind übersichtlicher als zwei Kinds mit Optional-Felder. Entscheidung pendet bis zum ersten echten Nesting-Wunsch.
- **Status-Char-Mapping konfigurierbar?** Ein Tenant könnte argumentieren, dass `[!]` für „important" (Obsidian) verbreiteter ist als für „blocked". Falls Feedback in die Richtung kommt: Mapping in `_vance/settings/checklist.yaml` überschreibbar, Default bleibt diese Spec. Out-of-scope v1.
- **Aggregat über mehrere Checklists** — Use-Case: „zeig mir alle blocked-Items in allen Project-Checklists". Erfordert entweder Mongo-Side-Indexing der Items (heute liegen sie nur im `inlineText`-Body) oder einen Brain-Side-Aggregator-Tool, der alle Checklists scannt. Beides v2.
- **Item-IDs für stabile Referenzen** — Wenn `checklist_set_status` kommt, braucht es eine stabile ID pro Item (heute identifiziert die Position im Array). Vorschlag: `id`-Feld optional, Codec füllt fehlende ids beim ersten Save (wie `calendar.events.id`). Wird mit dem Tool spezifiziert.
- **Mehrzeilige Item-Texte in MD-Round-trip** — Gleicher Open-Point wie in `doc-kind-items.md` §7; Continuation-Indent funktioniert, Stil-Entscheidung pendet.
