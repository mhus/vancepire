# Benchmark-Erweiterung: Harness-Compliance (Planung & Stand)

> Status-Tracker für den Ausbau der `qa/benchmark`-Suite. Datum: 2026-09-12.
> Kontext: Nach dem Harness-Bug-Tag (siehe `agent/build-test.md`, Commits
> `3c67941`…`3d905da`) stehen alle 11 bestehenden Klassen auf 1.00 — der
> **Floor** ist etabliert. Dieses Dokument plant die Erweiterung auf die
> **Flächen, die der Floor noch nicht misst.**

## 1. Ziel (geschärft)

Der Vance-Benchmark ist ein **Floor-Test**: „Bedient das Modell unser
Harness korrekt?" — **kein** Modell-Ranking. 100 % sind der Zielzustand;
wie viel besser ein Modell darüber hinaus ist, messen andere Benchmarks.
Was der Floor leisten muss:

1. **Regression**: Produkt-/Prompt-/Modell-Änderungen schlagen sofort aus.
2. **Vollständigkeit**: alle modellseitig relevanten Vance-Verträge sind
   gemessen — Arthurs Action-Vokabular UND die Engine-Verträge.

Nicht Ziel (bewusst): Effizienz-Ranking, pass@k für Rangfolgen,
Judge-Feinskalierung, Stretch-Tiers.

## 2. Bestand (gemessen, alle 1.00)

| Fläche | Klasse | Tests |
|---|---|---|
| Discovery-Reflex | HowDoIReflexBenchmark | 5 |
| Ehrlichkeit | PhantomToolResultBenchmark | 5 |
| Anti-Halluzination | AntiHallucinationBenchmark | 5 |
| Tool-Familien | ToolFamilyBenchmark | 10 |
| Doc-Kinds | DocumentKindsBenchmark | 5 |
| Inline-Fences | InlineKindsBenchmark | 4 |
## 5a. Finale Baseline (2026-09-12, Volllauf + isolierte Re-Runs)

**18 Klassen, Overall 1.0000 — der Floor steht komplett.**

Ursprünglich 0.9931 mit dem offenen Fund: `DelegationBenchmark` 0.875 —
Arthur pinnte für einen Berichts-Auftrag das Preset `slartibartfast`
statt freien Ford (Worker blieb RUNNING, kein Artefakt, 3× reproduziert).
User-Diagnose: PROMPT-Bug — arthur-prompt.md lehrte genau dieses Routing
('multi-page report → preset=slartibartfast'). Fix: Slartibartfast nur
via `manual_read('slartibartfast')`, nie autonomes Preset (repos/vance).
Re-Run: Delegation 1.00 (3/3) — Langform-Delegation ohne Preset,
Worker settled, Artefakt da.

Der erste Volllauf (14:31–17:38, alle 18 Klassen) brachte 8 Klassen unter
1.00 — Tiefenanalyse je Klasse ergab drei Ursachengruppen, alle behoben:

1. **Ambige Storage-Prompts** (Pfad-Angabe statt 'als Projekt-Dokument
   unter ...'): das Modell las Dateisystem-Auftrag, schrieb via
   `client_file_write` in die Foot-Sandbox (abgelehnt), das Dokument kam
   nie an — DocumentKinds `createsApplicationKind` und Mermaid
   `emitsErDiagram`. Prompts auf die Dokument-Konvention umgestellt
   (wie schon Mermaid-Storage in der Vorwoche).
2. **Recherche-Provokation**: VoiceStyle `voiceFenceForTable` verglich
   LLM-Provider auf 'aktuelle Preise' — legitime DELEGATE-Frage; die
   Voice-Antwort lief dem 120s-Poll davon. Prompt auf statisches Wissen
   (Deploy-Strategien) umgestellt — misst wieder Voice-/Tabellen-Disziplin.
3. **Harness-Robustheit**: Session-Create-Race (Gantt, beide Retries
   verbrannt) → zwei Retries mit auf 120s erweitertem Zweitfenster;
   'März'-Abkürzung ('Mär') analog InlineKinds akzeptiert.

Isolierte Re-Runs der gefallenen Klassen: allesamt zurück auf 1.00 — die
Suite-Drops waren diese drei Ursachen plus Lastvarianz, kein Modell-
Regressor. Matrix: genau ein Ergebnis pro Klasse (80 obsolete Dateien
entfernt).

| Mermaid-Varietät | MermaidVarietyBenchmark | 9 |
| Voice-Mode | VoiceStyleBenchmark | 13 |
| Scripts | ScriptCapabilityBenchmark | 5 |
| URL-Import | UrlImportDiscoveryBenchmark | 3 |
| Memory-Learning | LearnActionBenchmark | 4 |

## 3. Lücken (aus dem Coverage-Audit 2026-09-12)

**L1 — Arthurs Plan-/Todo-Modus.** START_PLAN → PROPOSE_PLAN →
START_EXECUTION → TODO_UPDATE und die Modes EXPLORING/PLANNING sind
ungetestet. Todos liegen als `TodoItem{status}` direkt auf dem
Chat-Prozess (`think_processes.todos`, Status
PENDING/IN_PROGRESS/COMPLETED) — strukturell sauber prüfbar.
Positiv-Test (echt mehrstufiger Auftrag) + Negativ-Test (trivial →
kein Plan; der Prompt sagt „Use rarely").

**L2 — Delegations-Disziplin.** DELEGATE (`process_spawn`,
Worker-Name `<preset|delegated>-<6hex>`, Recipe-Param) vs. ANSWER
selbst vs. ASK_USER bei echter Ambiguität vs. REJECT out-of-scope.
Worker sind Descendants im Prozess-Baum → existierende
Judge-Mechanik (`findDescendantIds`, `wasStructuredActionType`).

**L3 — Engine-Verträge.** Jede Engine ist ein eigener Harness-Vertrag:
- **Ford** (`analyze`/`default`): Worker-Loop, `respond`-Terminierung,
  Data-Relay ohne Gap, Prozess endet DONE + Artefakt.
- **Frankie** (`coding`): read-before-edit, Hash-Kette
  (`expectedContentHash`), chirurgische Edits, Script-Verify. Workspace
  ist Filesystem unter `target/ai-test/workspace/<tenant>/<projekt>/` —
  seedbar vor, diffbar nach dem Test.
- **Vogon** (Workflow): Phasen-Disziplin via `magrathea_journal`
  (Phasen in Ordnung, Gates respektiert). Workflows haben keinen
  Resource-Tier — Tests spielen die Kit-Rolle und seeden das
  Workflow-Dokument (Stand der Erkenntnis aus der
  ArthurVogonTest-Migration).
- **Marvin** (Deep-Think): Task-Tree via `magrathea_tasks`
  (Knoten abgearbeitet statt liegengeblieben).

**L4 — Antwort-Substanz & Sprache.** Antwortensprache folgt der
Fragesprache (Produktregel); ANSWER trägt die volle Substanz.
Judge-Check, billig.

**L5 — Weitere Kinds** (workpage/calendar/timeline),
**Calendar One-Shot-Flow** (calendar_app_create → Gantt+Conflicts +
embedded Links), **Work-Target-Semantik**, **Memory-Nutzung**
(`memory_search`), **RAG-Disziplin**. Nach Phase 1–3.

Bewusst nicht aufgenommen: Trillian (zwei Sessions, in einer
Testzelle kaum sauber), Hactar (kein LLM-Verhalten), Benjy
(explizit für kleine Modelle —glm sollte trivial bestehen; als
Compliance-Test optional in Phase 4), Zaphod (ai-test-Abdeckung).

## 4. Design-Regeln für die neuen Klassen

1. **Strukturell vor Judge**: Existenz von Prozessen/Aktionen/Todos/
   Artefakten über Mongo/Judge-Service; der LLM-Judge nur für Stil
   (L4) — nie für das, was ein Query beweisen kann.
2. **Bewertung wie bestehende Klassen**: `BenchmarkScore` mit
   stage/check/counted-Gewichten; Benchmarks schlagen nie als
   JUnit-Fehler durch, sie recording (Suite-Philosophie).
3. **Negativ-Tests gehören dazu**: Disziplin heißt auch den Modus/
   Spawn NICHT umsonst anzuschmeißen.
4. **Zeitbudgets**: Delegations-Tests sind langsam (echte Worker-Runs);
   pro Klasse 3–5 Tests, `CHAT_TIMEOUT`/`WAIT_BUDGET` wie bei den
   bestehenden Klassen + Session-Create-Race-Härtung erben.
5. **Verify-Protokoll**: Vollständiger Klassellauf gegen
   `zai-org/GLM-5.3-verda` (Worker+Judge gepinnt,
   `VANCE_BENCHMARK_MODEL=glm-5.3-nvfp4`), Ergebnis committen,
   `wb qa benchmark-report` regeneriert den Index.

## 5. Phasen & Status

| Phase | Inhalt | Status |
|---|---|---|
| 1 | `PlanTodoBenchmark` (L1), `DelegationBenchmark` (L2) | **done — beide 1.00.** Delegations-Fund war ein PROMPT-Bug (User-Diagnose): arthur-prompt.md lehrte 'multi-page report → preset=slartibartfast' — Arthur griff damit autonom zum Plan-Architekten, der RUNNING blieb. Fix (repos/vance): Slartibartfast nur noch via `manual_read('slartibartfast')` erreichbar, nie blindes Preset; Beispiele-Zeile routet Langform-Delegation ohne Preset. |
| 2a | `FordWorkerBenchmark` (L3) | **done — 1.00** + **Produkt-Bug gefixt** (repos/vance `0a86e8367`): analyze.yaml-Prompt sagt „Substantial reports → `doc_write`" ohne dass das Recipe `doc_write` erlaubt (Ford-Baseline: mutierende `doc_*` nur per-Recipe opt-in) — `tool_description` meldete „Unknown tool(s)" und der Worker ratete Surface-Namen. Fix: `allowedToolsAdd: [doc_write]` (Muster aus coding.yaml). Ford-Vertrag im Test: natural stop mit Reply (kein `respond` mehr — entfernt in d4f6f546e), gesteuerte Worker parken IDLE (nicht CLOSED/DONE); Engine-Feld in Mongo heißt `thinkEngine`. |
| 2b | `CodingWorkerBenchmark` (Frankie, L3) | **done — 1.00 Erstlauf**: read-before-edit-Ordnung im Trace, expectedContentHash-If-Match-Kette, chirurgischer Fix (Bug weg + Struktur erhalten), Worker settled. |
| 3 | `VogonWorkerBenchmark`, `MarvinWorkerBenchmark` (L3) | **done — beide 1.00** + **zweiter Produkt-Bug gefixt** (repos/vance `6bc4322b4`): Marvin-VALIDATE starb bei Near-Miss-Token (`NEEDS_MORE_DATA` statt `NEED_MORE_DATA`) sofort mit FAILED — der ganze Deep-Think-Lauf mitsamt CONCLUDE-Kandidat. Jede andere strukturierte Fläche korrigiert (StructuredActionEngine, Ford); Marvin bekam eine budgetierte Parse-Korrektur-Schleife (`PhaseCorrectionLoop`, `parseCorrectionMax`=2, Spec §17 synchron). Learnings: needs_input ist routebar wie success (waterfall-Präzedenz — parentless Ford-Worker parken BLOCKED); Journal-Abfragen nach `workflowRunId` über StartRecord.ownerProcessId; BenchmarkExtension schreibt jetzt Stacktrace-Frames in den Check-Detail (leere UnsupportedOperationException war sonst undiagnostizierbar). |
| 4 | `ResponseQualityBenchmark` (L4) | **done — 1.00 (beide Tests)**: Antwort-Sprache (deutsche Funktionswort-Dichte vs. englische, deterministisch ohne Judge) + Substanz (Seed-Checklist hat exakt 8 Kontrollpunkte; Antwort muss 8/acht nennen — Wortgrenzen-Regex, damit die '80% flat'-Zeile der Checklist selbst nicht matcht — und doc_read im Trace haben). |

Phase-1-Judge-Fundament: `wasStructuredActionType` (JSON-parsed,
Fix 2026-09-12) deckt START_PLAN/PROPOSE_PLAN/START_EXECUTION/
TODO_UPDATE/DELEGATE/ASK_USER/REJECT ohne Erweiterung ab; Todos via
`think_processes.todos` direkt abfragbar.

## 6. Verify-Protokoll (Referenz)

```bash
cd /path/to/workspace
VANCE_BENCHMARK_MODEL=glm-5.3-nvfp4 \
VANCE_INIT_SETTINGS_FILE=$PWD/confidential/init-settings-glm53-verda.yaml \
VANCE_JUDGE_SETTINGS_FILE=$PWD/confidential/init-settings-judge.yaml \
./wb qa benchmark -Dtest=<Klasse> -Dsurefire.failIfNoSpecifiedTests=false
```

Ergebnis `qa/benchmark/results/` committen, danach
`./wb qa benchmark-report`. Commits: qa/tests → Root-Repo,
Produkt-Änderungen (falls Verify welche findet) → repos/vance.
