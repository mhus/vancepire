# Plan — Arthur Tool-Manifest verschlanken (Deferral)

> **Status:** offen / nicht begonnen. Bewusst als **separater** Track geführt
> (nicht Teil der Zaphod/Slart/Timeout-Arbeit vom 2026-07-29). Berührt das
> Tool-Surface aller Chat-Turns — braucht eigene Messung + Regressions-Absicherung.

## Motivation

Ein Arthur-Chat-Turn schickt aktuell das **volle Tool-Inventar als Primär-Manifest**
an das Modell — bei **jedem** Turn neu. Im Log vom 2026-07-29 (`vance-brain1.log`,
Request `20:11:11`) waren das **171 Tools**, jedes als vollständiges JSON-Schema
(Name + Beschreibung + Parameter).

Beobachtete Verteilung:

| Gruppe | Anzahl | Primär-Konsument |
|---|---|---|
| `doc_*` | 30 | Arthur (lesen) + Worker (schreiben) |
| Connector-REST (`slack_*` 12, `gmail_*` 5, `jira_*` 4, `drive_*` 4, `zoho_*` 4, `calendar_*` 3) | ~32 | **Worker** |
| App-Query (`gtd/journal/kanban/issue/finance/records/sheet/tree/list/canvas/graph/rag/workbook/workpage/pdf/image/video`) | ~40 | **Worker** |
| `work_*` / `file_*` / `exec_*` | ~16 | **Worker** (WorkTarget) |
| Kern (`process_spawn`, `arthur_action`, `respond`, `memory_search`, `find_tools`, `describe_tool`, `how_do_i`, `manual_*`, `recipe_*`, `whoami`, `project_*`, …) | ~20 | **Arthur** |

Kosten, **pro Turn**:

1. **Tokens/Geld** — 171 Schemas = mehrere tausend Input-Tokens vor jeglicher
   Konversation, jeden Turn neu bezahlt.
2. **Latenz** — großer Prompt → langsamere Time-to-first-token. Beim langsamen
   Provider-Modell (`deepseek-v4-pro`) hat genau das den ersten Arthur-Turn über
   den 60-s-Request-Timeout gedrückt (siehe Timeout-Analyse; dort ist es das
   *Übel*, das Timeout-Hochsetzen kuriert nur das Symptom).
3. **Qualität** — schwächere Modelle „verlieren den Fokus" bei riesigen
   Tool-Listen. Steht bereits als Design-Kommentar in `Ford.java`
   (`ENGINE_DEFAULT_TOOLS`), weshalb Ford schon ein kuratiertes Default-Set
   statt „alle Tools" fährt.

Arthurs Rolle laut eigenem System-Prompt: *„listen, decide, and synthesise …
You are not the worker."* Arthur **delegiert** operative Arbeit. Er braucht
`gmail_rest__…`, `slack_rest__…`, `jira_rest__getIssue`, `sheet_get_range`,
`canvas_query` etc. praktisch **nie direkt** — das macht der Worker.

## Ziel

Arthurs **Primär-Manifest** auf einen kleinen Kern reduzieren (~20–30 Tools),
den langen Rest **deferred** halten (on-demand). Alle Tools bleiben erreichbar
— nur nicht mehr in jedem Turn im Prompt.

## Mechanismus (existiert bereits)

Vance hat Tool-Deferral, siehe `specification/…tool-schema-deferral…` /
`planning/rejected/tool-schema-deferral.md` und `RecipeResolver.ToolFilter`
(`remove` / `add` / `defer`):

- Ein Tool im **defer**-Bucket ist **nicht** im Primär-Manifest, bleibt aber
  invokierbar: das Modell zieht es über `find_tools` / `describe_tool` /
  `how_do_i` nach und aktiviert es per `invoke_tool`.
- `foreign_*` macht das heute schon (`deferred()=true`).

Zwei Hebel:

1. **Recipe-Ebene** (`allowedToolsDefer` / `allowedToolsRemove` im Arthur-Recipe)
   — Arthur-spezifisch, ohne andere Engines zu berühren. Bevorzugt.
2. **Tool-Ebene** (`deferred()=true` an der Tool-Klasse) — für global selten
   gebrauchte Tools; wirkt für **alle** Engines. Nur wo global sinnvoll.

## Vorgehen (Phasen)

**P0 — Baseline messen.** Manifest-Größe (Tool-Count + geschätzte Input-Tokens)
für einen Standard-Arthur-Turn festhalten. Ein `@Tag("manual")`- oder
`@Tag("llm")`-Dump-Test, der die `tools=`-Liste zählt, als Vorher/Nachher-Anker.

**P1 — Connector-REST deferren.** Alle `*_rest__*` / `*_imap__*` in Arthurs
`allowedToolsDefer`. Größter Einzelhebel (~32 Tools, wächst mit jedem
verbundenen Account). Diese sind auto-generiert aus OpenAPI-Specs — pro Konto
mehr; für ein Front-of-House-Agent nie im Primär-Set sinnvoll.

**P2 — App-Query-Tools deferren.** `gtd/journal/kanban/issue/finance/records/
sheet/tree/list/canvas/graph/rag/workbook/workpage/pdf/image/video`-Familien in
`allowedToolsDefer`. Arthur delegiert App-Arbeit; Query-Tools zieht der Worker.

**P3 — Reine Worker-Tools entfernen.** `work_*` / `exec_*` (Ausführung) via
`allowedToolsRemove` aus Arthur ganz raus — Arthur führt nie selbst aus.
`file_*` prüfen (Arthur liest evtl. Client-Dateien im CLIENT-Target? — pro Tool
entscheiden).

**P4 — Kern festzurren.** Explizite Positiv-Liste dessen, was Arthur *immer*
sofort braucht: Delegation/Spawn (`process_spawn`, `arthur_action`), Antwort
(`respond`), Kontext (`doc_read`/`doc_find`/`doc_list`, `memory_search`,
`recipe_*`, `project_*`, `process_status/list`), Discovery
(`find_tools`/`describe_tool`/`how_do_i`/`manual_*`), `whoami`, `current_time`,
`vance_notify`. Alles nicht Gelistete → defer.

**P5 — Nachmessen + absichern.** Manifest-Count gegen P0. LLM-Regressionstest:
Arthur bekommt Aufgaben, die eine *deferred* Fähigkeit brauchen (z.B. „lies die
letzte Slack-Nachricht"), und muss sie via `find_tools`/`describe_tool` selbst
nachziehen — beweist, dass Deferral die Fähigkeit nicht *verliert*, nur
verschiebt.

## Risiken / offene Fragen

- **Discovery-Reflex.** Deferral funktioniert nur, wenn Arthur bei Bedarf
  zuverlässig `find_tools`/`how_do_i` aufruft, statt „ich kann das nicht" zu
  sagen. Der Arthur-Prompt muss das (via Hook-Konvention) sauber verankern —
  ggf. „Never say 'I cannot X' without first checking `find_tools`". Prüfen, ob
  der bestehende Prompt das schon trägt.
- **Ein Nach-Zieh-Roundtrip kostet Latenz** für den seltenen Fall, in dem
  Arthur ein deferred Tool doch direkt braucht. Trade-off gegen die Ersparnis
  bei jedem Turn — praktisch fast immer ein Netto-Gewinn.
- **`doc_*` differenziert.** 30 Tools; Lese-Teil bleibt Kern, Schreib-/Mutate-
  Teil (`doc_write`/`doc_edit`/`doc_replace_lines`/`doc_note_*`/`doc_version_*`)
  kann defer — Arthur schreibt selten selbst, delegiert Doc-Arbeit.
- **Andere Engines nicht mitziehen.** Änderungen strikt am Arthur-Recipe
  (nicht `deferred()=true` global), außer ein Tool ist wirklich überall selten.

## Abgrenzung

- **Nicht** Teil des Timeout-Tunings (`deepseek-v4-pro`-Timeout, Streaming-Idle-
  Timeout, LightLlm-Retry). Die maskieren das Symptom; dieser Plan senkt die
  Ursache (Request-Größe). Beide können unabhängig laufen.
- **Nicht** die Prompt-Sprach-Migration (`planning/prompt-language-english-
  migration.md`).

## Testing

- Manifest-Count-Dump (P0/P5) als Vorher/Nachher-Metrik.
- LLM-Regressionstest „deferred capability wird nachgezogen" (P5).
- Optional: `qa/benchmark` Latenz/Token-Vergleich Arthur-Turn vorher/nachher.
