# Tool-Surface-Audit — Plan

> Status: **geplant, noch nicht umgesetzt.** Entstanden 2026-07-25 aus der Frage: wie findet man
> die „trivialen" Vance-Fehler, bei denen das Modell das falsche Tool wählt — nicht weil das Modell
> schlecht ist, sondern weil die **Agent-Oberfläche** schlecht designt ist (überlappende Bedeutung,
> irreführende Description). Kanonisches Beispiel: `process_create` vs. `process_run` lagen semantisch
> zu nah + `process_create`s Description sagte „and start its engine", obwohl es nichts ausführte →
> das Modell wählte das falsche Tool.

## Ziel & Abgrenzung

- **Ziel:** Design-Defekte im **Agent-Facing-Surface** finden — Tool-Namen, Descriptions, Param-Schemas,
  und *welche Tools nebeneinander existieren*. Also Fehler in **Vance**, nicht im Modell.
- **NICHT dies:** `qa/benchmark` misst „wie gut kommt Modell X mit Vance zurecht" (Modell-Scoring).
  Das ist explizit **nicht** das Ziel hier.
- **NICHT dies:** eine User-Journey-Pass/Fail-Suite. Journeys fangen „der Flow ist kaputt", aber die
  Oberflächen-Defekte hier sind **probabilistisch** (starkes Modell entwirrt sie, schwaches nicht) →
  ein Pass/Fail-Test darauf flakt und sagt nie *warum*. Falsche Brille.

## Prinzip: linten, nicht testen

Die Oberfläche wird wie Code **gelintet** und als **Smell-Report zur menschlichen Triage** ausgegeben.
**Kein hartes Build-Gate** — die Befunde sind teils subjektiv/probabilistisch und haben False Positives.
Periodischer Report (z.B. vor Release oder nach Tool-Änderungen), Mensch entscheidet. Optional später
eine *Ratchet* auf die deterministischen Teilmetriken (darf nicht schlechter werden).

## Wo die Oberfläche lebt (Input-Quellen)

Der „Surface" ist das, was der LLM sieht — dynamisch pro Scope:
- **Server-Tools:** `ServerToolService.listAll` (server-verwaltete Tools; dieselbe Quelle wie MCP
  `tools/list`). Jedes `de.mhus.vance.toolpack.Tool` liefert `name()`, `description()`, `paramsSchema()`,
  `primary()`, `labels()`.
- **Kind-Tools / Skill-Tools / Client-(Foot-)Tools:** zusätzliche dynamische Tool-Familien.
- **Manuals + Engine-Prompts + Skills:** der weitere „Discovery-Catalog".
- **Wiederverwendung:** `DiscoveryService` (`how_do_i`) baut bereits einen vollständigen Source-Catalog
  (Engine-Manuals + Skills + Tool-Descriptions) und injiziert ihn per Pebble `{{ sources }}`. Diese
  Katalog-Assemblierung ist die natürliche Eingabe für Technik B (unten) — nicht neu bauen.
- Die Description-/Hook-Disziplin ist schon spezifiziert: `specification/public/prompts-and-manuals.md`. Die
  Lint-Regeln (A) sind im Kern die **automatisierte Durchsetzung dieser bestehenden Konvention**.

## Techniken (nach Hebel für die Ziel-Bug-Klasse)

### A. Statischer Overlap-/Dubletten-Detektor + Description-Lint (deterministisch, tokenfrei)
- **Overlap:** alle Tools aus der Registry ziehen, paarweise Ähnlichkeit von Name+Description rechnen
  (Embeddings über den vorhandenen Embedding-Provider **oder** rein lexikalisch als tokenfreier
  Erstwurf), die *nächstliegenden N Paare* melden. `process_create`/`process_run` wäre sofort geflaggt.
- **Description-Lint-Regeln** (Checkliste, aus `prompts-and-manuals.md` + der `process_*`-Lehre):
  - Description sagt *was* das Tool tut **und** *wann NICHT / vs. Geschwister* (Disambiguator vorhanden?).
  - Keine zwei Tools mit (fast) gleichem ersten Satz.
  - Jeder `required`-Param aus dem Schema wird in der Description erwähnt.
  - Kein irreführendes Verb ohne Abgrenzung (z.B. „start/run/execute" bei einem Tool das nichts
    ausführt → muss ein explizites „will not run …" tragen).
  - Name-Verb passt zur Description (`*_create` erzeugt, `*_run` führt aus, …).
  - Verweise „use tool X" / „see manual Y" lösen auf.
- **Output:** Report „diese Paare sind sich zu ähnlich → prüft ihre Abgrenzung" + Liste der Lint-Verstöße.
- Determinismus: hoch (Embeddings sind stabil genug für „Top-N nächste Paare"). Kosten: ~0.

### B. LLM-als-Surface-Kritiker (Prüfling = Vance's Beschreibung, Modell = Lupe)
- Den **ganzen** Tool-Katalog (Namen + Descriptions + Schemas) einem starken Modell geben und fragen:
  *„Welche Tool-Paare würde ein kompetenter Agent verwechseln? Welche Description ist mehrdeutig oder
  irreführend? Wo fehlt ein ‚nimm X statt Y'-Disambiguator? Für diese Aufgaben T₁…Tₙ — welches Tool
  würdest du (fälschlich?) wählen und welches wäre der knappe Zweitplatzierte?"*
- Wichtig fürs Framing: das Modell **bewertet nicht sich selbst** und wird nicht gescored — es ist das
  Mikroskop auf Vance's Formulierungen. Ein Call pro Katalog (Anthropic-Prompt-Caching macht es billig,
  wie bei `how_do_i`). Über `LightLlmService` + ein `internal:true`-Recipe.
- **Output:** rangierte Liste verdächtiger Verwechslungen + konkrete Description-Schwächen mit Fix-Richtung.
- Trifft die *Irreführung* direkter als reine Ähnlichkeit (A). False Positives möglich → Triage.

### C. Modell-Divergenz als Ambiguitäts-Signal (optional, verdreht den Benchmark)
- Dieselbe Absicht durch mehrere Modelle jagen; **wenn sie sich bei der Tool-Wahl uneinig sind**, ist
  die Oberfläche mehrdeutig — unabhängig davon, wer „richtig" liegt. Uneinigkeit = Vance-Defekt, nicht
  Modell-Qualität. Braucht mehrere Modelle → Kosten + Rauschen. Nachrangig.

### D. Trace-Mining realer Läufe (höchstes Signal, wenn Daten da sind)
- `llm_traces` / Fook-Tickets / Chat-Logs nach empirischen Confusion-Mustern durchsuchen:
  Tool-A-dann-sofort-Korrektur, Tool-Fehler, „I cannot X"-Refusals, Wrong-then-right-Sequenzen.
- Ein wiederkehrendes „Modell rief A, musste dann B nachschieben" = A's Description hat fehlgeleitet.
- Empirischer Beweis statt synthetischem Szenario. Braucht Nutzungsdaten → sobald genug vorhanden.

## Report-Format (einheitlich für A/B/D)
Eine Zeile pro Smell: `{kind, severity, subjects (Tool-Namen/Pfade), evidence, suggested-direction}`.
- kind: `overlap` | `misleading-description` | `missing-disambiguator` | `param-undocumented` |
  `name-verb-mismatch` | `wild-confusion` (B) | `divergence` (C) | `in-the-wild` (D).
- Ausgabe als Markdown (Mensch) + JSON (maschinell, für Ratchet/Diff über Läufe).

## Einordnung in die Test-Lanes (it-Test vs. Report-Harness)

Der Audit hat zwei Naturen und wird bewusst **getrennt**:

- **Harter, objektiver Teil → `@Tag("it")`-Test (Gate).** Die deterministischen Description-Lint-Regeln
  aus A (required-Param dokumentiert, keine identischen ersten Sätze, Name-Verb-Match, Verb-ohne-
  Abgrenzung, auflösbare Verweise) sind saubere Pass/Fail-Assertions → eine `it`-Klasse
  (`ToolSurfaceLintITTest`, enumeriert `ServerToolService.listAll`), die den Build bricht. Kostenlos,
  läuft in `wb qa`.
- **Urteilender/probabilistischer Teil → KEIN Test, sondern Report-Harness (always-green).** Das
  Overlap-*Ranking* (braucht eine Ähnlichkeits-Schwelle → als Test ein flakiger Nag), der LLM-Kritiker
  (B), Divergenz (C), Trace-Mining (D) haben Schwellen/False-Positives → gehören triagiert, nicht
  ge-gatet. Läuft wie `qa/benchmark` (schreibt Markdown+JSON), auf Abruf über `wb audit tools`, nicht
  in der it-Lane. B ist llm-nah (braucht ein Modell), aber als *Report*, nicht als bewerteter Test.

Merke: der `process_create`/`process_run`-Fall wäre im **Report** aufgetaucht (Overlap + irreführendes
„and start its engine"), nicht im harten Gate — der Report ist der eigentliche Wert, das it-Gate nur
der billige Boden.

## Stufenplan
- **S1 — Pilot A (deterministisch):** Harness die die *echte* Tool-Registry enumeriert (nutzt den
  gebooteten Brain wie ein aitest, `ServerToolService.listAll`), lexikalische+/embedding-Ähnlichkeit
  + die Description-Lint-Regeln, → Markdown+JSON-Report. Akzeptanz: findet real vorhandene
  Overlap-Paare (Sanity: würde `process_create`/`process_run` finden, wenn sie noch existierten).
- **S2 — B (LLM-Kritiker):** Katalog-Assemblierung aus `DiscoveryService` wiederverwenden, ein
  `internal:true`-Recipe + `LightLlmService`, strukturiertes Confusion-JSON zurück. Akzeptanz: liefert
  eine triagierbare Liste, die mindestens einen echten Description-Schwachpunkt benennt.
- **S3 — D (Trace-Mining):** sobald `llm_traces`/Fook genug Daten haben — Muster-Query + Report.
- **S4 — C (Divergenz):** optional, wenn mehrere Modelle günstig verfügbar.

## Wo es lebt (bei Umsetzung zu entscheiden)
- Als **Dev-/QA-Harness** (nicht Produktions-Feature): am ehesten ein kleines Modul unter `qa/`
  (analog `qa/benchmark`, reuse des aitest-Brain-Boots zum Enumerieren des echten Surface) — A tokenfrei,
  B über `LightLlmService`.
- Alternativ ein Brain-Admin-Report-Endpoint, falls man den Audit gegen ein laufendes System fahren will.
- `./wb`-Unterbefehl (z.B. `wb audit tools`) zum Auslösen + Report-Ausgabe.

## Ehrliche Grenzen
- Kein Gate: probabilistisch + subjektiv, False Positives (B/C/D). Wert = **Aufmerksamkeit lenken**, wo
  die Oberfläche einen kompetenten Agenten fehlleiten würde — die Klasse, die durch Tests rutscht.
- A ist der verlässlichste Teil (deterministisch); B ist der treffsicherste für *Irreführung* aber
  braucht Triage; D hat das höchste Signal, aber erst mit Nutzungsdaten.

## Umsetzung S1 (2026-07-25) — erledigt

Technik A steht, gegen die **echte** Registry (280 Server-Tools, `ServerToolService.listAll` @ `_tenant`):

- **`ToolSurfaceDumpE2ETest`** (`@Tag("manual")`) — dumpt die Oberfläche nach
  `target/tool-surface/tool-surface.{md,json}`. Start: `./wb qa ToolSurfaceDumpE2ETest`.
- **`ToolSurfaceAuditE2ETest`** (`@Tag("manual")`, Report, always-green) — lexikalischer
  Overlap-Ranking + Description-Lint-Findings → `target/tool-surface/tool-surface-audit.{md,json}`.
- **`ToolSurfaceLintITTest`** (`@Tag("it")`, **harter Gate**, heute 0 Verstöße) — die objektiven
  Regeln: non-blank Description / keine identischen Descriptions / `required` ⊆ `properties`.
  Läuft in `wb qa`, bricht bei Regression.

**Erste reale Befunde (Report, zur Triage):**
- Cross-Family-Overlap (die eigentlichen Smells): `hook_set`↔`scheduler_set` (0.85) + `event_set`↔beide
  — drei parallele „set"-Tools mit fast identischer Description (die `process_create/run`-Klasse);
  `research_rich`↔`rich_search` (0.69); `list_find`↔`sheet_find`/`tree_find`; `file_edit`↔`work_file_edit`.
- **25 Parameter ohne Description**, geballt in `tool_health_*` (set_cooldown/set_available/
  set_unavailable/clear_cooldown) + `hook_delete`, `kind_validate`, `tool_probe_*`.

**Offen (Folge-Arbeit, nicht Teil des Harness):** die Smells fixen — Disambiguatoren in die
`hook/scheduler/event_set`-Descriptions, `research_rich`/`rich_search` schärfen, die 25 `tool_health_*`-
Params beschreiben. Danach kann `param-without-description` vom Report zum harten Gate hochgezogen werden.
Nächste Harness-Stufen: B (LLM-Kritiker), dynamische Kind-/Skill-/Client-Tools, S2-Trace-Mining.

## Umsetzung S2/B (2026-07-25) — LLM-Surface-Kritiker, erledigt

**`ToolSurfaceCriticE2ETest`** (`@Tag("manual")`, braucht Creds → `./wb qa ToolSurfaceCriticE2ETest`):
gibt den **ganzen** 280-Tool-Katalog via seeded `internal:true`-Recipe `tool-surface-critic`
(Jeltz + `LightLlmService.callForJson`) an das Modell und lässt es offen kritisieren. Output als
String-Listen (schema-loop-robust) → `target/tool-surface/tool-surface-critic.{md,json}`.

- **Truncation-Lehre:** offener „liste alles"-Prompt über 280 Tools sprengt das Output-Token-Limit
  → JSON abgeschnitten → `SchemaValidationException`. Fix: **Top-N kappen** („max 15 confusable_pairs
  …, eine Zeile je Eintrag, priorisiere"). Bounded Output ist robust + für Triage sogar besser.

**Reale Modell-Befunde (zur Triage, nicht als Ground-Truth — B hat False Positives):**
- Bestätigt A: `research_rich` ↔ `rich_search` (fast identische Description).
- Neu & plausibel (die `process_*`-Klasse): `doc_write` ↔ `doc_create` (must-exist vs. upsert/overwrite
  unscharf; `doc_create` widerspricht sich sogar selbst: „create" aber „overwrites in place"),
  `doc_grep` ↔ `doc_grep_path`, `compose_block_run` ↔ `compose_run`, `doc_import_url` ↔ `web_fetch`.
- WorkTarget-Dispatch-vs-explizit-Paare (`file_*`↔`work_file_*`, `exec_run`↔`work_exec_run`) brauchen
  je einen „use X unless you need the brain workspace"-Satz.
- Kernrat des Modells: viele Tools fehlt ein „see also / use X not Y"-Disambiguator zum Geschwister.

**Wert bestätigt:** B trifft die *Irreführung* (semantische Selbstwidersprüche, fehlende Abgrenzung)
direkter als das lexikalische A — und korroboriert A dort, wo sie sich überschneiden.

## Umsetzung C (2026-07-25) — Modell-Divergenz-Harness gebaut (wartet auf Modell-Panel)

**`ToolSurfaceDivergenceE2ETest`** (`@Tag("manual")`) — fragt N Modelle über Brains **echten**
Provider-Pfad (`ChatBehaviorBuilder.resolveOne` + `AiModelService.createChat`, wie LightLlmService;
kein eigener Client, kein Modell-Umschalten) pro Intent nach der Tool-Erstwahl und misst Divergenz.
- **Katalog = primary-only** (was der Agent real sieht, 113 Tools) — implementiert damit auch den
  primary-only-Refinement (Task 1a) für C.
- **Modell-Panel aus Env** `VANCE_AUDIT_MODELS` (comma-sep `provider:model`, an die Fork-JVM vererbt
  wie DOCKER_HOST) → kein Recompile zum Wechseln. Skippt (Assumption), wenn leer.
- 15 Intents (10 gezielt auf A/B-Paare + 5 Alltag/neutral), tiny Output je Call (`TOOL=<name>`),
  kein Execute. Report `target/tool-surface/tool-surface-divergence.{md,json}`: pro Intent Tool-je-Modell
  + Divergenz-Score + Halluzinations-Flag, sortiert nach Divergenz.

**Zum Laufen fehlt (User):** (1) Cortecs als Provider in `confidential/init-settings.yaml`
(`ai.provider.<instanz>.{type: openai, baseUrl, apiKey}`), (2) Modell-IDs. Dann:
`VANCE_AUDIT_MODELS='cortecs:a,cortecs:b' ./wb qa ToolSurfaceDivergenceE2ETest`.
