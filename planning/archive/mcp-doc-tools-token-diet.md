# MCP-Dokument-Tools — Token-Diät

> Stand 2026-11-20. Plan, noch nicht gebaut. Anlass: Beim Lesen und Schreiben von
> Dokumenten über den MCP `vance-vance` (`doc_*`) fallen auffallend viele Tokens an.
> Dieses Dokument sammelt die Ursachen (aus den Tool-Schemas abgeleitet, bewusst
> nicht vorab gemessen) und die Änderungen am Tool-Zuschnitt.
>
> Siehe auch: mcp-project-access |
> mcp-server |
> server-tools (§14 Tool-Surface-Budget) |
> prompts-and-manuals

---

## 1. Ausgangslage

Die Tür bietet elf Tools: `doc_read`, `doc_read_lines`, `doc_write`, `doc_edit`,
`doc_replace_lines`, `doc_grep_path`, `doc_list_in_folder`, `doc_list_folders`,
`doc_move`, `doc_copy`, `doc_delete`.

Die Tools sind funktional vollständig, aber im Zuschnitt token-ungünstig: Das
Modell kann Größe und Struktur eines Dokuments nicht vorab sehen, liest deshalb
im Zweifel alles, und für „etwas anhängen" bleibt nur der Voll-Overwrite.

## 2. Ursachen

| # | Ursache | Wirkung |
|---|---|---|
| 1 | `doc_read` liefert das ganze Dokument, Kappung erst bei 50 000 Zeichen (≈ 12k Tokens); Größe/Zeilenzahl vorab nirgends sichtbar | große Reads „auf Verdacht" |
| 2 | `doc_write` ist Voll-Overwrite → gesamter Body als **Output**-Tokens (teuerste Sorte); nach einem Read wird das Dokument doppelt bezahlt | Output-Kosten, Doppelzahlung |
| 3 | `doc_edit` braucht exakten `oldText`, also vorheriges Lesen, meist des ganzen Dokuments | kleine Änderung, großer Read |
| 4 | Kein Struktur-Tool: keine Überschriftenliste, kein `doc_append`, kein Einfügen an einer Überschrift | Anhängen = Read + Write; Zeilennummern für `replace_lines` müssen geraten oder per Read beschafft werden |
| 5 | Metadaten (Titel, Tags, MIME-Type, `contentHash`) bei jedem Read | wenig pro Call, viel bei vielen kleinen Reads |
| 6 | `doc_grep_path`-Defaults großzügig (500 Dokumente, 100 Treffer) | eine Suche ohne enges `pathPrefix` kostet schnell mehrere tausend Tokens |
| 7 | Schemas lang: `doc_write` zählt ~40 Kinds auf, lange Beschreibungen bei grep/edit/replace_lines | Kosten bei jedem Laden der deferred Tools |
| 8 | `doc_delete` verweist auf `doc_restore`/`doc_purge`, die es in der Tür nicht gibt | Fehlversuche, Retries |

## 3. Änderungen (nach Wirkung sortiert)

### 3.1 `doc_read` sichtbar begrenzen

- Neue Parameter `maxChars` / `maxLines`.
- Jedes Result trägt `totalLines` und `totalChars`.
- Überschreitet das Dokument eine kleine Schwelle (Vorschlag: 8 000 Zeichen),
  liefert der Default eine **Vorschau** mit `truncated: true` und dem Hinweis auf
  `doc_outline` / `doc_read_lines`. Die 50 000-Zeichen-Grenze bleibt als harte
  Obergrenze, wer alles will, sagt es mit `maxChars`.

### 3.2 Neues Tool `doc_outline`

Überschriften mit Ebene und Zeilennummer, plus `totalLines`. Für Markdown und die
Text-Kinds; typisierte Kinds liefern ihre Top-Level-Struktur oder einen Hinweis,
dass es keine gibt. Damit wird aus „alles lesen" ein „Überschrift finden, dann
`doc_read_lines`".

### 3.3 Neue Tools `doc_append` und `doc_insert_after_heading`

- `doc_append`: hängt Text ans Ende an, kein Read nötig.
- `doc_insert_after_heading`: fügt unter einer Überschrift (Text oder Pfad
  `A > B`) ein. Eindeutigkeit wie bei `doc_edit`, sonst Fehler mit den Treffern.

Beide nehmen `expectedContentHash` optional an.

### 3.4 `doc_list_in_folder` kompakt und informativ

Pro Eintrag `path`, `kind`, `lines`, `chars`, `updatedAt`. Keine Bodies, keine
unnötigen Metadaten. So kann das Modell vor dem Read entscheiden.

### 3.5 `doc_write` nur für Neues

- Beschreibung: „Nur für neue Dokumente oder bewusste Komplett-Ersetzung".
- Die Kind-Liste verlässt das Schema und steht im Manual (`manual_read('kind-…')`
  existiert schon). Im Schema bleibt ein Satz plus der Verweis.

### 3.6 `doc_grep_path`-Defaults senken

`limit` 30, `maxScannedDocs` 200, `contextBefore/After` 0 (so heute). Die Obergrenzen
bleiben. Ergebnis trägt weiter `truncated` + Warnung, damit klar ist, dass enger
gefasst werden muss.

### 3.7 Beschreibungen kürzen, Verweise bereinigen

- Schema-Texte auf das Nötige: was, Pflichtfelder, ein Satz zur Abgrenzung.
- Verweise auf `doc_restore`/`doc_purge` entfernen — oder die Tools ergänzen,
  falls sie als Gegenstück zu `doc_delete` gewollt sind (offene Frage, §5).

## 3a. Umsetzungsstand 2026-11-20 (weicht vom Entwurf ab)

Beim Umsetzen zeigte sich: `doc_append`, `doc_info` und `doc_head_tail` gab es im
Brain schon — sie standen nur nicht auf der festen MCP-Oberfläche. Statt neuer
Tools wurden sie freigeschaltet. Gebaut:

- `doc_read`: `maxChars` (Standard 12 000, max 50 000), Schnitt an Zeilengrenze,
  `totalLines`, bei Kürzung `returnedLines` + `nextStartLine`. Gilt für Agenten
  im Brain **und** über MCP (ein Tool, zwei Türen).
- `doc_outline` neu (Brain-Tool + MCP).
- `doc_list_in_folder`: kompakte Zeilen (kein `id`/`name`, Summary nur mit
  `includeSummary`), `limit` (200/1 000), `total`/`truncated`.
- `doc_grep_path`: Standard-Limit 30.
- `doc_write`: Beschreibung gekürzt, „nur für Neues“.
- MCP-Oberfläche: `ro` +`doc_outline`, `doc_info`; `rw` +`doc_append`.
  `doc_head_tail` bleibt draußen (`doc_read_lines` deckt es ab).
- `doc_insert_after_heading` neu (Brain-Tool + MCP): Einfügen über den Titel,
  `position=end|start`, nicht eindeutiger Titel wird mit den Zeilen abgelehnt.
  Geprüft: `doc_outline` + `doc_replace_lines` konnten das schon, kosten aber
  zwei Calls und eine Zeilennummer, die veralten kann.
- `doc_restore` auf der MCP-Tür: Quelle im Papierkorb, deshalb prüft die Tür
  beide Enden (Original laut Papierkorb-Eintrag und Ziel in den Präfixen, Ziel
  nie unter `_vance/`). `doc_purge` bleibt draußen (unwiderruflich).

## 4. Vorgehen

Entscheidung: **keine vorgeschaltete Messung** — das Problem ist aus dem
Tool-Zuschnitt klar erkennbar (ganzes Dokument pro Read, Voll-Overwrite pro Write,
keine Struktur-Sicht).

1. 3.1 + 3.2 + 3.4 (Lesepfad) — größte Wirkung, rein additiv bzw. Default-Änderung.
2. 3.3 (Schreibpfad) — neue Tools, Surface-Budget aus `server-tools.md` §14 prüfen
   (zwei Tools mehr; ggf. Familien-Demotion).
3. 3.5–3.7 (Schema-Hygiene).
4. Unit-Tests je Tool (`vance-brain`), Eintrag im Manual; Spec
   `mcp-project-access.md` und `mcp-server.md` nachziehen **nach** der Umsetzung,
   `readme/` danach.

## 5. Offene Fragen

- Gelten die Änderungen für beide Türen (`/mcp` und `/mcp/{project}`) oder nur
  für die projektscharfe mit fester `doc_*`-Allow-List? Die Allow-List müsste um
  die neuen Tools wachsen.
- Wie liefern typisierte Kinds (`records`, `sheet`, `chart` …) ein sinnvolles
  `doc_outline`?
- `doc_restore`/`doc_purge`: ergänzen oder aus der Beschreibung streichen?
- Sind die Vorschau-Schwelle (8 000 Zeichen) und die neuen Grep-Defaults passend?
  Ohne Vorab-Messung zunächst als Schätzwerte setzen und nach der Umsetzung an
  der Praxis nachjustieren.
- Verträgt sich eine Vorschau als Default mit bestehenden Clients, die sich auf
  den vollen Body verlassen (Skripte, Kits)? Ggf. `full: true` als Opt-in statt
  Default-Wechsel.
