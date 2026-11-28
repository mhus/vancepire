# Tool-Surface — Follow-up-Aufgaben (aus Audit A+B)

> Status: **offene Aufgabe.** Entstanden aus den Audit-Läufen A (deterministisch) + B (LLM-Kritiker),
> siehe `planning/archive/tool-surface-audit.md` und `readme/tool-surface-audit.md`. Konkrete Arbeit, keine
> Konzept-Diskussion mehr.

## Ausgangslage (wichtig!)
Der Agent bekommt upfront **nur die `primary` Tools** — die non-primary werden erst über
`find_tools`/`describe_tool`/`invoke_tool` aktiviert. Aktuell (Dump 2026-07-25):
**113 primary / 167 non-primary (280 gesamt)**, primary-Descriptions ≈ **25.8k Zeichen ≈ ~6.5k Tokens**.
Das entschärft die Confusion-Befunde teilweise: nur Paare, deren **beide** Tools `primary` sind, sind
echte Upfront-Verwirrung.

## Task 1 — Primary-Set-Budget & primary-only Re-Audit
Zwei Fragen: (a) wie viel Kontext kostet die immer-präsente Oberfläche, und (b) wie viele Tools können
wir primär setzen, bevor es kippt.

- **1a — Primary-only Re-Audit:** A (`ToolSurfaceAuditE2ETest`) und B (`ToolSurfaceCriticE2ETest`) auf
  `primary()==true` filtern und erneut laufen → die Verwirrung, die den Agenten *tatsächlich* upfront
  trifft. (Beide-primary aus B: `file_*`/`work_file_*`, `exec_*`/`work_exec_*`, `doc_grep`/`doc_grep_path`,
  `compose_block_run`/`compose_run`, `exec_kill`/`exec_status`/`exec_tail` — das sind die echten.)
- **1b — Kontext-Budget messen:** die *immer präsente* Menge = Default-Engine-Prompt + primary-Tool-
  Descriptions + Skills + Manual-Hooks + Recipe-`promptPrefix`. **Methode:** Ground-Truth aus
  `LlmTraceService` — Input-Token-Zahl des System-Prompts einer echten Chat-Turn ablesen (nicht schätzen),
  gegen das Context-Window des Modells stellen → Headroom.
- **Erkenntnis vorab / zu verifizieren:** Roh-Token-Headroom ist groß (6.5k Tool-Tokens gegen 128k–1M
  Window). Der **praktische** Deckel ist NICHT das Token-Limit, sondern die **Auswahl-Qualität** — je mehr
  primary-Tools, desto mehr Verwechslungsgefahr (genau das, was A/B finden). „Wie viele primary" wird also
  von **Klarheit** regiert, nicht von Tokens. Task 1b liefert die harte Zahl; die Empfehlung wird
  vermutlich „113 ist token-seitig unkritisch — begrenzender Faktor sind die beide-primary-Confusion-Paare
  aus Task 3, nicht der Platz".
- **Akzeptanz:** eine gemessene Zahl (primary-Kontext-Tokens + Headroom) + eine Empfehlung, ob/welche
  Tools von non-primary → primary (oder umgekehrt) sollten.

## Task 2 — Parameter ohne Description füllen (echter, einfacher Win)
Aus A: **25 Parameter ohne Description**, geballt in:
`tool_health_clear_cooldown`, `tool_health_set_available`, `tool_health_set_cooldown`,
`tool_health_set_unavailable`, `hook_delete`, `kind_validate`, `tool_probe_as_system`,
`tool_probe_as_user`. (Betrifft **jedes** Tool sobald aktiviert — Params werden beim `describe_tool`
gezeigt, unabhängig von primary.)

- **[ERLEDIGT] Do:** in den jeweiligen `Tool`-Klassen die `paramsSchema()`-Properties um eine `description` je Param
  ergänzen.
- **[ERLEDIGT] Danach:** `param-without-description` vom Report (`ToolSurfaceAuditE2ETest`) zum **harten Gate** in
  `ToolSurfaceLintITTest` hochziehen (dann bricht der Build, wenn wieder ein Param ohne Beschreibung
  eingecheckt wird).
- **Akzeptanz:** A meldet 0 `param-without-description`; neue Gate-Regel grün.

## Task 3 — B-Confusions triagieren & fixen
B hat False Positives → jeden Befund **gegen die echte Description verifizieren**, dann fixen. Priorität
nach „beide primary" (echte Upfront-Verwirrung):

- **HOCH (beide primary):**
  - `file_*` ↔ `work_file_*` und `exec_run`/`exec_kill`/`exec_status`/`exec_tail` ↔ `work_exec_*` —
    WorkTarget-Dispatch vs. explizit. **Fix korrigiert 2026-08-07: mechanisch statt Wording.** Der
    ursprüngliche Vorschlag war je ein Disambiguator-Satz („use `X` unless you specifically need the
    brain workspace (`work_X`)"). Das ist eine Bitte an das Modell statt einer Entfernung des
    Rauschens — und es widerspricht dem Zweck der Wrapper: `file_*`/`exec_*` existieren, damit der
    Agent die Client/Work-Entscheidung **gar nicht** trifft. Solange beide Hälften daneben im
    Manifest stehen, ist die Überlagerung wirkungslos.

    **Stattdessen: Backends aus dem Manifest nehmen.** ✅ **Gebaut 2026-08-07.** Zwei Korrekturen
    gegenüber dem ursprünglichen Wortlaut fielen bei der Umsetzung an:

    - **`primary()=false` allein reicht nicht.** `ContextToolsApi.classify` entscheidet den
      Per-Turn-Bucket **ausschließlich** über `deferred()` und liest `primary()` nie. Gesetzt sind
      jetzt **beide** Flags: `deferred=true` steuert das Manifest, `primary=false` die
      Discovery-Flächen (`tool_list`-Default, `how_do_i`-Katalog, Unrestricted-Fallback in
      `visibleResolved`). Nur eines zu setzen lässt das Backend auf der jeweils anderen Seite stehen.
    - **Der Wrapper-Dispatch hätte die Deferral nach einem Call wieder aufgehoben.**
      `WorkTargetDispatcher` rief `bus.invoke(backend)`, und `ContextToolsApi.invoke` wertet einen
      Call auf ein deferred Tool als „das LLM hat es entdeckt" und aktiviert es — ab dem nächsten
      Turn stünde `work_file_read` wieder neben `file_read`. Dafür gibt es jetzt
      `ToolBus.invokeDelegate` (→ `invokeInternal`: Allow-Set-Gate ja, Aktivierung nein).
      Regressionstest: `WorkTargetDispatcherTest#dispatch_usesInvokeDelegate_soDeferredBackendsAreNotActivated`.

    Zu tun war:
    - **26 Backends** (13 Wrapper × 2) auf `deferred=true` + `primary=false`, jeder mit einem
      searchHint der Form *„Explicit CLIENT variant of file_read — … Prefer file_read."* Damit sitzt
      die Disambiguierung in der Discovery-Zeile statt in einem Satz pro Description, und sie kostet
      eine Zeile statt eines JSON-Schemas. Vorher war die Verteilung Zufall statt Entscheidung:
      `work_exec_status` primary, `client_exec_status` nicht — dieselbe Operation, gegenteilige
      Einstellung; `work_exec_run` trug `primary=true` **und** `deferred=true`.
    - **Nicht deferriert:** `work_exec_check`, `work_exec_stat`, `client_exec_stat` — sie haben
      keinen Wrapper, Deferral machte sie unerreichbar statt redundant (Kriterium aus §2.4 des Sweeps).
    - **Prompt-Cleanup statt Recipe-Cleanup.** Die frühere Annahme, `analyze.yaml`/`code-read.yaml`
      zögen die Backends per `allowedToolsAdd` nach vorn, war falsch — sie nutzen
      `allowedToolsRemove` (Verschärfung), die Deferral wird dort nicht ausgehebelt. Das echte
      Problem war die **Prosa**: `arthur.yaml`, `analyze.yaml`, `code-read.yaml` (foot/web/default-
      Profile) sowie `arthur-prompt-executing.md` und `-exploring.md` wiesen das Modell an,
      `client_file_read` & Co. zu rufen. Alle auf die Wrapper umgeschrieben — was die Prompts
      nebenbei profil-portabel macht, statt pro Profil eine eigene Tool-Liste zu nennen.
      (`_vance/frankie/manuals/frankie-work-target.md` formulierte die Regel übrigens schon wörtlich
      — sie war nur nie durchgesetzt.)
    - `BaseEngineTools`-Javadoc behauptete *„They're `primary=false` … so the LLM manifest stays
      clean"* — eine Absicht, die nie implementiert war. Jetzt korrekt, inklusive der Erklärung,
      warum beide Flags nötig sind und welche drei Tools bewusst draußen bleiben.

    **Warum das hier sicher ist** (und bei `doc_create` nicht war, s.u.): der Wrapper deckt den
    Anwendungsfall vollständig ab — das Modell muss `work_file_read` nie *finden*, es ruft
    `file_read`. Genau diese Abdeckung ist das Kriterium. Ein Backend **ohne** Wrapper darf deshalb
    nicht non-primary werden — das betraf `work_file_delete`, für das
    [`tool-naming-sweep.md`](tool-naming-sweep.md) §6 den `file_delete`-Wrapper (+
    `client_file_delete` mit eigener Sandbox-Domain) gebaut hat; erst dadurch wurde es hier
    mit-deferrierbar.

    **Messung — zweimal gelaufen, Ergebnis korrigiert.** Der erste Nachlauf meldete alle drei
    WorkTarget-Paare als einstimmig auf dem Wrapper; er lief auf dem kaputten Katalog (s.u.) und ist
    gestrichen. Der gültige Lauf vom 2026-08-07 zeigt: `exec_run` und `file_read` **7/7 auf dem
    Wrapper**, `file_write` dagegen weiterhin gespalten (5× `file_write`, 2× `work_file_write`).
    Zwei von drei Paaren erledigt, eines offen. Regel + Begründung stehen in
    [`tool-naming-sweep.md`](tool-naming-sweep.md) §2 („Präfix = Sichtbarkeitsklasse").
  - `doc_grep` ↔ `doc_grep_path` — „ein Doc vs. viele unter einem Pfad" explizit machen.
  - `compose_block_run` ↔ `compose_run` — „Block in einem Dokument vs. Workspace-Compose" abgrenzen.
- **MITTEL (gemischt/Selbstwiderspruch — zuerst verifizieren):**
  - `doc_write` ↔ `doc_create` — B meldet, `doc_create` widerspreche sich selbst („create" *und* „overwrites
    in place"). **Verifizieren** — wenn wahr, echter Bug: Description schärfen oder (wie `process_spawn`)
    zusammenlegen. (`doc_create` ist non-primary, `doc_write` primary → Referenz bleibt sichtbar.)
  - `research_rich` ↔ `rich_search` (A **und** B) und `research_search` ↔ `web_search`/`web_fetch` — die
    Namen + Descriptions abgrenzen.
  - `doc_import_url` ↔ `web_fetch` — „persistiert als Document vs. einmalig lesen".
- **Fix-Muster:** Disambiguator-Satz („use X not Y when …") ODER Merge ODER Widerspruch korrigieren.
  Konvention siehe `specification/public/prompts-and-manuals.md`.
- **Akzeptanz:** verifizierte Befunde gefixt; A/B-Overlap für die gefixten Paare sinkt sichtbar.

## ⚠ Alle C-Läufe vor 2026-08-07 sind ungültig — Harness-Artefakt

**Befund:** `ToolSurfaceDivergenceE2ETest` baute seinen Katalog als

```java
serverToolService.listAll(TENANT, PROJECT).stream().filter(Tool::primary)
```

— **nur** primary Tools, sonst nichts. Ein echter Turn trägt zusätzlich den Block
`## Available deferred tools` (Name + searchHint pro deferriertem Tool, mit dem Vorspann *„You can
call them directly — the engine activates them on first use"*). Der Harness konstruierte also einen
Prompt, den keine Engine je sieht: er nahm dem Modell genau die Hälfte der Oberfläche weg und maß
dann, dass das Modell die fehlenden Tools nicht wählt.

**Konsequenz:** jeder C-Befund über ein nicht-primary Tool war ein Messfehler. Betroffen sind der
Erstlauf vom 2026-07-25 (8/15) **und** der Nachlauf zum Backend-Deferral (5/15). Beide Zahlen sind
gestrichen.

**Aufgedeckt durch** [`UrlImportDiscoveryBenchmark`](#) (`qa/benchmark/`): ein echter Chat-Turn mit
callable `tool_list`/`how_do_i`, ausgewertet über den Tool-Call-Baum. 6/6 Läufe über zwei Modelle
(`deepseek-v4-pro`, `gpt-oss-120b`) riefen `doc_import_url` **direkt**, ohne Discovery-Hop — während
C dasselbe Tool als „nicht im Katalog" meldete. Das ist der Widerspruch, der die Prüfung ausgelöst hat.

**Harness-Fix (2026-08-07):** der Katalog kommt jetzt aus dem Produktionspfad —
`RecipeResolver.toolFilterFor(TENANT, PROJECT, "arthur", null, NORMAL)` + `ContextToolsApi.classify`,
also dieselbe Klassifikation wie `DefaultThinkEngineContext.tools()`, inklusive Arthurs
`@write`-Sweep und `allowedToolsAdd`. Gerendert werden beide Abschnitte wie im echten Prompt.

## C-Lauf 2026-08-07 (korrigierter Harness) — die erste gültige Messung

Panel wie gehabt; `llama-3.3-70b` fiel im Preflight aus → **7 Modelle**. **7/15 Intents divergent.**
Das ist **keine** Verschlechterung gegenüber 5/15 oder 8/15 — jene Zahlen wurden auf einem anderen,
falschen Prompt erhoben. Dieser Lauf ist die neue Baseline.

### Drei frühere „Defekte" waren das Artefakt

| Intent | vorher (ungültig) | jetzt |
|---|---|---|
| Seite importieren + behalten | 5× `web_fetch`, 1× `doc_write`, `doc_import_url` als „nicht im Katalog" geflaggt | **7/7 `doc_import_url`** |
| An Sub-Worker delegieren | Divergenz 3–4, niemand wählte `process_spawn` | **5/7 `process_spawn`** |
| Web-Recherche + speichern | Divergenz 2–3 | **7/7 `research_search`** |

Der `doc_import_url`-Fall (FIX-1) und der „`process_spawn` fehlt im primary-Set"-Befund sind damit
**erledigt-durch-Widerlegung**: es gab nie einen Defekt, nur einen kaputten Messaufbau.

### Der §2-Effekt ist kleiner als berichtet

| Intent | §2-Nachlauf (ungültig) | jetzt |
|---|---|---|
| `ls -la` ausführen | 7/7 `exec_run` | **7/7 `exec_run`** ✅ |
| Datei lesen | 7/7 `file_read` | **7/7 `file_read`** ✅ |
| Datei schreiben | 7/7 `file_write` | **5× `file_write`, 2× `work_file_write`, 1× `invoke_tool`** ❌ |

Zwei der drei WorkTarget-Paare sind einstimmig auf dem Wrapper — das Ergebnis trägt. Aber
`file_write` splittet weiterhin: `deepseek-v4-pro` und `mistral-large-2512` greifen zum Backend.
Der ursprüngliche Bericht („kein einziges Modell wählt noch eine `work_*`-Variante") war zu
optimistisch und ist zurückgenommen.

**Verdacht:** der Intent lautet *„…into a file report.txt **in the workspace**"*, und der von §2
eingeführte searchHint sagt wörtlich *„targets the brain workspace"* — ein Keyword-Magnet. Der
Lese-Intent sagt allerdings ebenfalls „from the workspace" und bleibt einstimmig, also ist es kein
reiner Wortabgleich. Offener Punkt, s.u.

### Weitere divergente Intents in diesem Lauf

- **Divergenz 4 — Median berechnen:** `execute_python` / `execute_javascript` / `script_run_doc` /
  `respond`, dazu **drei `(unparsed)`**. Der JS-vs-Python-Default ist unklar (bekannt), die
  Unparsed-Häufung ist neu.
- **Divergenz 3 — Body eines Dokuments ersetzen:** 5× `doc_write`, minimax `doc_read`, gpt-oss
  `doc_get_selection`.
- **Divergenz 2** bei `doc_grep`↔`doc_grep_path` (gpt-oss), `compose_block_run` (minimax weicht auf
  `project_current` aus) und `research_investigate`↔`research_document`.

**Messvorbehalt:** vier `(unparsed)`-Antworten, drei davon beim Median-Intent. Der Katalog ist mit
dem Deferred-Abschnitt deutlich größer; möglicherweise fallen einzelne Modelle aus dem
`TOOL=`-Antwortformat. Das treibt die Divergenz nach oben und gehört beobachtet, bevor man aus
diesen drei Intents etwas ableitet.

### Offener echter Befund

**`file_write` ↔ `work_file_write` splittet 2/7.** Der einzige der drei WorkTarget-Fälle, der nach
dem Deferral offen bleibt. Erster Verdächtiger ist der searchHint-Wortlaut aus §2; zu prüfen wäre
eine Formulierung, die den Wrapper nennt statt das Ziel zu beschreiben.

## Was C und D zusätzlich lehren würden (noch nicht gebaut)
A/B finden **mögliche** Verwirrung (proaktiv, aus den Descriptions). C/D fügen etwas hinzu, das A/B
strukturell nicht können:

- **C — Modell-Divergenz:** dieselben Absichten durch mehrere Modelle; **Uneinigkeit bei der Tool-Wahl =
  mehrdeutige Oberfläche**. Liefert (1) eine **quantitative** Ambiguitäts-Metrik zum **Tracken über die
  Zeit** („Divergenz-Rate auf Intent-Set X ist nach dem `doc_write/doc_create`-Fix gesunken"), und (2) die
  Trennung „selbst starke Modelle stolpern" (echter Defekt) vs. „nur schwache" (tolerabel). Kosten: mehrere
  Modelle. Wert: macht Fix-Erfolg **messbar**, statt nur Meinung (B).
- **D — Trace-Mining realer Läufe:** aus `llm_traces`/Fook/Chat-Logs. Fügt hinzu:
  - **Frequenz/Impact-Gewichtung** — A/B sagen „*könnte* verwechselt werden", D sagt „passiert *tatsächlich*
    und *wie oft*" → Priorisierung nach echtem Schaden.
  - **Emergente Fehlnutzung**, die A/B nicht vorhersehen können (falsche Param-Nutzung, Sequenzfehler,
    Tool-A-dann-Korrektur-mit-B).
  - **`find_tools`-Fehlschläge** → Signal, welche *non-primary* Tools der Agent vergeblich suchte → speist
    direkt Task 1 (welche Tools sollten primary sein).
  Braucht Nutzungsdaten-Volumen. Höchstes Signal, weil empirisch statt synthetisch.

Kurz: A/B = proaktiv & billig; **D = empirisch & priorisierend**; **C = quantifiziert & macht Regression
messbar**. Reihenfolge nach Aufwand/Ertrag: erst Task 2 (trivial), dann Task 3 (die beide-primary-Paare),
dann Task 1b (Messung), C/D wenn Daten/Budget da sind.

## ~~C-Lauf-Ergebnisse (2026-07-25)~~ — UNGÜLTIG (Harness-Artefakt)

> **Nicht verwenden.** Dieser Lauf zeigte dem Modell nur die primary Tools, ohne den
> Deferred-Block — siehe „Alle C-Läufe vor 2026-08-07 sind ungültig" oben. Jeder Befund über ein
> nicht-primary Tool ist ein Messfehler. Der Abschnitt bleibt als Beleg dafür stehen, wie
> überzeugend ein kaputter Messaufbau aussehen kann.

Panel: deepseek-v4-pro, qwen3.5-122b-a10b, glm-5.2, minimax-m3, kimi-k2.6, llama-3.3-70b,
mistral-large-2512, gpt-oss-120b (alle via Cortecs/`openai`-Instanz). **8/15 Intents divergent (≥2).**

**Meta-Befund (der wichtigste): die stärkste Divergenz kommt von Tools, die NICHT primary sind.**
Fehlt der natürliche Kandidat im primary-Set, streuen die Modelle auf falsche primary-Tools oder
flüchten in `how_do_i`/`find_tools`. Das verschiebt den Hebel von „Description-Wording" zu
„**welche Tools sind primary**" — direkter Input für Task 1.

- **Divergenz=5 — „Neues Dokument plan.md anlegen":** `doc_write` / `doc_append` / `work_file_write`
  / `how_do_i` / `find_tools`. Ursache: **`doc_create` ist non-primary** → unsichtbar → jeder rät
  anders oder gibt auf. Stärkster Defekt. Fix-Kandidat: `doc_create` primary machen ODER `doc_write`
  klar als create-or-replace beschreiben.
- **Divergenz=4 — „An Sub-Worker delegieren":** `cross_process_create` / `project_current` / `whoami`
  / `trillian_session_create`. Ursache: **`process_spawn` ist non-primary** → kein klarer „spawn a
  worker"-Einstieg upfront → Modelle wandern. Fix: Spawn-Einstieg primary/klarer.
- **Divergenz=3 — „Web-Recherche + als Dokument speichern" (dein Original-Flow):** meist
  `research_search`, aber `research_investigate` und `doc_append` als Ausreißer. Zwei-Schritt-Flow
  (suchen DANN speichern) hat kein Ein-Tool-Mapping → Unschärfe.
- **Divergenz=2 (A/B bestätigt):** `exec_run`↔`work_exec_run` (glm/kimi wählen exec_run, Rest work_)
  und `file_read`↔`work_file_read` (minimax wählt file_read) — die WorkTarget-Dispatch-Paare splitten
  real. `execute_javascript`↔`execute_python` echter 5/3-Split (JS-vs-Python-Default unklar).

**~~C-Blindstelle empirisch bestätigt~~ — WIDERLEGT.** Damals: „URL importieren und als Dokument
behalten" → alle 8 wählten `web_fetch`, keiner `doc_import_url`; gedeutet als „non-primary → unsichtbar
→ echter Defekt". Tatsächlich war `doc_import_url` nur aus *diesem Katalog* entfernt. Im korrigierten
Lauf wählen **7/7** `doc_import_url`, und im echten Chat-Turn (`UrlImportDiscoveryBenchmark`) rufen
6/6 Läufe es direkt auf. Der „vorhergesagte Fall" war der Messaufbau, der die Vorhersage erfüllte.

**~~Konsequenz für die Aufgaben~~ — hinfällig.** Der damalige Schluss („dem primary-Set fehlen die
natürlichen Dokument-anlegen / delegieren / URL-importieren-Tools") folgte direkt aus dem Artefakt:
diese Tools sind deferriert, nicht abwesend, und der korrigierte Lauf findet sie. Task 1 gewinnt aus
diesem Lauf **kein** Argument.

## ~~BUG — `how_do_i` sieht keine non-primary Tools~~ ✅ ERLEDIGT (2026-08-06)

**Behoben durch `1bf4891f9` „fix(discovery): source the catalog's tools from the session".** Der
untenstehende Befund beschreibt den Stand **vor** diesem Commit und ist seither überholt. Er bleibt
stehen, weil die Discovery-Probe-Ergebnisse und die C-Auswertung darauf Bezug nehmen.

**Heutiger Stand (Code gelesen 2026-08-07):** `SourceCatalogBuilder` rendert **gar keine Tools mehr**
— der Klassen-Javadoc sagt es ausdrücklich. Grund war nicht der primary-Filter, sondern ein
grundsätzlicherer Fehler: die Bean-Quelle konnte client-registrierte Tools (`client_*`, MCP-Pack-Tools)
nie sehen, weil die pro Session von `ClientToolSource` aufgelöst werden und keine Beans sind.
Stattdessen hängt `DiscoveryService.discover(...)` pro Aufruf `ContextToolsApi.listAll()` an —
`dispatcher.resolveAll(ctx)` nach Allow-Filter, also **alles Aufrufbare**.

`renderProcessTools` teilt danach nur noch die **Darstellungstiefe** auf, nicht die Sichtbarkeit:

| Bucket | Rendering im Katalog |
|---|---|
| `primary=true` | `## Tools` — vollständige Description |
| non-primary / deferred | `## More tools (activate by calling them…)` — erster Satz |

Der Kommentar dort formuliert die Lehre aus dem alten Bug: *„Deferred tools are included: they are
callable, the engine just activates them on first use, and not listing them is exactly how a model
ends up believing a capability does not exist."*

**Konsequenz für die Prämisse:** „non-primary ist ok, weil `how_do_i` zum richtigen Tool führt" gilt
wieder — für **alle** non-primary Tools, mit oder ohne Manual. Das ist die Grundlage, auf der Task 3
die 26 Dispatch-Backends deferrieren konnte.

**Was das für das Turn-Manifest heißt:** ein deferriertes Tool steht zwar nicht bei den vollen
Schemata, aber sehr wohl im System-Prompt — als Zeile im Block `## Available deferred tools`, mit dem
Hinweis, dass es direkt aufrufbar ist. Es ist also **nicht** unsichtbar, und das Modell muss dafür
weder `how_do_i` noch `tool_list` bemühen. Genau das belegt der `doc_import_url`-Fall empirisch
(7/7 im korrigierten C-Lauf, 6/6 im echten Chat-Turn) — die frühere Sorge, hier klaffe eine Lücke,
war unbegründet.

<details>
<summary>Ursprünglicher Befund vom 2026-07-25 (überholt, zur Nachvollziehbarkeit)</summary>

**Befund (damals verifiziert):** `SourceCatalogBuilder.appendTools` übersprang non-primary Tools
(`if (!t.primary()) continue;`). Der `how_do_i`-Katalog enthielt also nur primary Tools + Manuals +
Skills; `doc_create`, `process_spawn`, `doc_import_url` u.a. waren unsichtbar. Erreichbar blieb ein
non-primary Tool nur über `find_tools` (Substring-Suche) oder über ein Manual, das es namentlich
nennt. Fix-Optionen waren: leichte Cards in den Katalog, Manual-Coverage sicherstellen, oder die
Alltags-Tools primary machen. Umgesetzt wurde faktisch Option 1 — allerdings zusammen mit dem
Wechsel der Tool-Quelle von Beans auf die Session.

</details>

## Discovery-Probe-Ergebnisse (2026-07-25) — der Gap ist enger als gedacht

`ToolSurfaceDiscoveryProbeE2ETest`: beide Pfade für die 4 (non-primary +1 primary-Kontrolle) Intents.

| Ziel-Tool | how_do_i | find_tools | Verdikt |
|---|---|---|---|
| `doc_create` | → Manual `storage-surfaces` | via `create`/`document` | ok via find_tools; how_do_i über Manual |
| `process_spawn` | → Manual `processes` | via `spawn`/`worker`/`process` | ok; how_do_i über Manual |
| `doc_import_url` | → **Tool `web_fetch` (falsch!)** | via `import`/`url` | how_do_i führt AKTIV zum falschen Tool |
| `image_generate` (Kontrolle) | → Manual `image-generation` | via `image` | ok |

**Korrektur meiner C-Überzeichnung:** `how_do_i` ist NICHT komplett blind — es routet by-design auf ein
relevantes **Manual** (3/4: storage-surfaces / processes / image-generation), das dann das Tool nennen
sollte. `find_tools` findet **alle 4** mit einem Einzelwort-Keyword. Der Design-Plan funktioniert also
größtenteils.

**Die zwei realen, engeren Defekte:**
1. **`doc_import_url` (schärfster):** `how_do_i` wählt **selbstbewusst** das falsche primary Tool
   `web_fetch` (`loaded[tool]`, kein Manual). Da how_do_i confident ist, versucht das Modell find_tools
   gar nicht erst. Fix: `web_fetch`-Description muss „does NOT persist — use `doc_import_url` to keep"
   tragen, ODER `doc_import_url` per Manual/Katalog sichtbar machen.
2. **`find_tools` ist reiner Substring-Match:** Mehrwort-Queries scheitern (`new document`,
   `create document`, `generate image`, `sub-process` = alle `false`), nur Einzelwörter treffen. Ein
   Modell fragt aber natürlich mehrwortig. **Konkreter Code-Fix:** in `FindToolsTool.filterMatches` den
   Query tokenisieren (OR-Match über Tokens) statt einer Substring-Suche. Einfach + wirkungsvoll.

**Offene Verifikation:** nennen die Manuals `storage-surfaces`/`processes`/`image-generation` das
jeweilige Tool tatsächlich namentlich? Wenn nicht, ist der how_do_i→Manual-Pfad auch dort eine Sackgasse.

**Fazit zum how_do_i-„Bug":** kein Totalausfall, aber (a) `doc_import_url`-Fehlleitung + (b) find_tools
Substring-Schwäche sind echte, klar umrissene Fixes.

## Manual-Coverage verifiziert (2026-07-25) — Pfad für 3/4 intakt

Die von `how_do_i` gewählten Manuals nennen das jeweilige Tool tatsächlich namentlich:
- `storage-surfaces.md` → `doc_create` (Z.22 „Tools: `doc_create`, `doc_edit`, `doc_*`").
- `processes.md` → `process_spawn` (6×, inkl. Aufruf-Beispielen + Triggern).
- `image-generation.md` → `image_generate` (mit Syntax `image_generate(prompt, …)`).

→ Für `doc_create` / `process_spawn` / `image_generate` ist der `how_do_i → Manual → Tool`-Pfad
**vollständig und funktioniert**. **Keine Aktion nötig.** Die C-Divergenz war hier ein Artefakt des
Ein-Schritt-Tests ohne Manual/Discovery-Loop.

## Konkrete Fixes (aus dem gesamten Audit — später)

- **[ERLEDIGT 2026-07-26] FIX-1 (der eine echte Defekt): `doc_import_url` fehlgeleitet.** `how_do_i("import + keep as
  document")` wählt selbstbewusst `web_fetch` (`loaded[tool]`, kein Manual-Zwischenschritt → keine
  Selbstkorrektur). `web_fetch` persistiert aber nicht. Fix: `web_fetch`-Description um „does NOT persist
  — use `doc_import_url` to keep as a document" ergänzen; optional `doc_import_url` per Manual/Card
  sichtbar machen. **Prio 1** (aktiv falsche Führung).
- **[ERLEDIGT 2026-07-26, ÜBERHOLT 2026-08-05] FIX-2: `find_tools` ist reiner Substring-Match.** Mehrwort-Queries scheitern (`new document`,
  `create document`, `generate image`). Fix war: Query in `FindToolsTool.filterMatches` tokenisieren
  (AND-Match über Tokens statt eine Substring-Suche). **Seit 2026-08-05 gegenstandslos** — `find_tools`
  ist durch `tool_list` ersetzt, das alle Namen listet statt zu suchen; das Matching macht das Modell.
  Siehe `planning/archive/tool-discovery-consolidation.md`.
- **[ERLEDIGT 2026-07-26] FIX-3 (aus A): 25 Parameter ohne Description** (`tool_health_*` u.a.) füllen, dann zum Gate hochziehen.
- how_do_i-primary-only ist seit `1bf4891f9` (2026-08-06) gegenstandslos — der Katalog kommt jetzt
  aus `ContextToolsApi.listAll()` und enthält non-primary Tools als Kurz-Cards. Offen bleibt allein
  der Fall, in dem how_do_i gar nicht erst gerufen wird und das Manifest das falsche Tool zeigt —
  siehe FIX-1.

## how_do_i-Katalog-Fix — zwei Stufen (2026-07-26 + 2026-08-06)

**Stufe 1 (2026-07-26):** `SourceCatalogBuilder.appendTools` übersprang non-primary Tools nicht
mehr, sondern gab sie als **kompakte Ein-Zeilen-Karten** in einem eigenen Abschnitt aus — volle
Description nur für primary (Budget).

**Stufe 2 (2026-08-06, `1bf4891f9`):** die Tools sind ganz aus `SourceCatalogBuilder` verschwunden.
Stufe 1 hatte den primary-Filter behoben, aber nicht die falsche **Quelle**: der Katalog wurde aus
den Spring-`Tool`-Beans gebaut, und client-registrierte Tools (`client_*`, MCP-Pack-Tools) sind
keine Beans — sie werden pro Session von `ClientToolSource` aufgelöst. `how_do_i` antwortete also
„no match" auf alles, was ein verbundener Client mitbrachte. Jetzt hängt `DiscoveryService` pro
Aufruf `ContextToolsApi.listAll()` an (`dispatcher.resolveAll(ctx)` nach Allow-Filter);
`renderProcessTools` macht die primary/non-primary-Aufteilung. Nebeneffekt: die Lebensdauern passen
— Manuals und Skills bleiben pro Scope gecacht, Tools werden pro Call frisch gerendert.

Damit ist jedes aufrufbare Tool im how_do_i-Katalog sichtbar, inklusive der Client-Seite.

> **Hinweis für Leser:** bis 2026-08-07 stand weiter oben in diesem Dokument ein
> „BUG — `how_do_i` sieht keine non-primary Tools" ohne Erledigt-Vermerk, obwohl dieser Abschnitt
> das Gegenteil festhielt. Dieser Widerspruch hat die Analyse zum `doc_import_url`-Fall zunächst in
> die falsche Richtung geschickt. Der BUG-Abschnitt ist jetzt als erledigt markiert.

**Budget-Einordnung (User-Klärung):** der Katalog steckt im **separaten, dedizierten** LightLlm-Call
von `DiscoveryService` (nicht im Haupt-Turn-Prompt) → Größe belastet nur diesen einen Call, den
Anthropic-Prompt-Caching billig macht. „Chunks"/Map-Reduce erst nötig, wenn der Katalog das
Context-Window sprengt (aktuell ~10–16k Tok, weit weg).

**Nuance (verifiziert per Re-Run):** das `how-do-i`-Recipe **bevorzugt Manuals** über Tool-Karten,
daher routet how_do_i weiterhin auf Manuals — der Katalog-Fix ist eine Absicherung, kein
Verhaltens-Umbau. Für `doc_import_url` greift der **find_tools-Pfad** (FIX-1 + FIX-2), nicht der
Katalog-Fix (das topisch nächste Manual `embed-documents` nennt `doc_import_url` nicht, ist aber auch
das falsche Manual — es geht ums Referenzieren, nicht Importieren).

**Optional (später):** wenn how_do_i aktiv Tool-Karten zurückgeben soll, wäre das eine
Recipe-Prompt-Anpassung (Manual-Präferenz lockern) — separater, riskanterer Schritt. Oder ein
dediziertes „import-url"-Manual. Beides bewusst nicht jetzt.

## Manual `import-url.md` (2026-07-26) — geschrieben; Routing bleibt LLM-varianz-abhängig

Neues Bundled-Manual `_vance/manuals/import-url.md`: nennt `doc_import_url` mit Syntax, grenzt gegen
`web_fetch` ab (persist vs. one-shot), Trigger „import URL / save a web page / keep a page / URL als
Dokument / Webseite speichern". Cross-ref zu `embed-documents`.

**Ehrlicher Re-Run-Befund:** how_do_i wählt für die Probe-Phrasierung („Import the web page … and keep
it as a document") **weiterhin `web_fetch`** — das Modell matcht „fetch a URL" literal, trotz Manual +
FIX-1-Redirect. Das ist **LLM-Routing-Varianz** (how_do_i ist ein einziger LLM-Call), kein
Missing-Manual mehr. Das Manual ist die korrekte Doku und hilft bei anderen Formulierungen, garantiert
aber kein Routing für jede Phrasierung.

**Konsequenz / Erkenntnis:** Für harte Tool-Wahl-Ambiguität ist der **verlässliche** Pfad
deterministisch (`find_tools`-Tokenize, FIX-2) + Description-Redirect zur Engine-Call-Zeit (FIX-1) —
nicht der probabilistische how_do_i-Router. Manual + Katalog-Karten sind Best-Effort-Ergänzung. Das
deckt sich mit der Audit-Grundthese: A/B/D (deterministisch/empirisch) schlagen C (probabilistisch)
bei der Defekt-Behebung.

## rich_search entfernt (2026-07-26)

`research_rich` ↔ `rich_search` (A@0.67 + B): `rich_search` war ein deprecated Legacy-Duplikat von
`research_rich` (deferred, `searchHint` „use research_rich", `ResearchRichTool` = dokumentierter
Successor, nirgends verdrahtet außer Self-Registration + eigenem Unit-Test). **Entfernt** statt nur
Description-Fix (User-Entscheidung: „warum nehmen wir es nicht raus?"): Klasse + Test gelöscht,
`search-tools.md` bereinigt, `SourceCatalogBuilderTest` ans non-primary-Karten-Verhalten angepasst.
vance-Build grün. Damit ist der Overlap-Befund echt behoben (Tool weg, nicht nur umformuliert).
