# Prompt-Sprache: Englisch als Quellsprache + mehrsprachige Trigger

> Status: **KONZEPT + INVENTAR (Schritt 1).** Dieses Dokument definiert das Leitprinzip
> für Prompt-Sprache im `vance-brain` und sammelt die konkreten Stellen, die auf
> Englisch umzustellen sind. Die Migration passiert danach schrittweise (ein
> Prompt/Bereich pro PR — siehe Prompt-Disziplin in
> `specification/public/prompts-and-manuals.md`), **nicht** in einem Sammel-Sweep.

## 0. Leitprinzip

**Prompts und Instruktions-Text werden in Englisch geschrieben. Die Interaktionssprache
ist ein Laufzeit-Setting, nicht die Sprache des Prompt-Autors.**

Vance ist nicht auf Deutsch beschränkt — Nutzer in Frankreich etc. sollen es genauso
verwenden können. In Englisch geschriebene Prompts funktionieren erfahrungsgemäß gut mit
beliebiger Ausgabesprache, **solange dem Modell gesagt wird, in welcher Sprache es
antworten soll**.

**Dieser Mechanismus existiert bereits und ist auf Englisch:**
`LanguageResolver.formatLanguageBlock()` (`vance-shared/.../settings/LanguageResolver.java`)
injiziert zur Laufzeit in den System-Prompt:

```
## Languages
- Chat: respond and listen in {chat.language}
- Content: write documents, insights, and memory entries in {content.language}
```

gespeist aus den Settings `chat.language` / `content.language` über die Scope-Cascade.
Verdrahtet für Arthur/Eddie/Ford (via `MemoryContextLoader`) und Slartibartfast/Zaphod
(via `LanguageContextResolver`). Zusätzlich existiert die Pebble-Variable `{{ lang }}` im
Render-Kontext (`PromptContextBuilder.lang`).

**Konsequenz für die Migration:** Deutsche Sprach-Instruktionen im Prompt sind nicht nur
unnötig, sie **konkurrieren** teils mit dem Language-Block (z.B. `zaphod-synthesis.md`
„*schreibe in der Sprache der ursprünglichen Frage*" — das macht der Block schon). Solche
Zeilen werden **gelöscht**, nicht übersetzt.

## 1. Drei Kategorien

| # | Kategorie | Zielsprache | Warum |
|---|---|---|---|
| **A** | LLM-facing Prompts (Ressourcen) — Engine-Prompts, Recipe-`promptPrefix`, Manuals, Strategy-Templates | **Englisch** | Instruktion; Ausgabesprache steuert der Language-Block |
| **B** | Hart codierte Runtime-Strings im Java-Source — Fehler-/Fallback-/Notify-Messages | **Englisch (Baseline)** | **Kein** Modell-Output → Language-Block greift nicht. Echte i18n (Message-Bundles) ist separate Entscheidung |
| **C** | **Trigger / Keyword-Matching** | **mehrsprachige Datenbasis** | Sprach-abhängiges Matching gegen User-Input; siehe §4 |

**Out of Scope (bewusst nicht anfassen):**
- `help/de/*.md` — absichtlich lokalisierte deutsche Hilfe (`help/en/` daneben).
- UI-Form-Labels: `setting_forms/*.yaml`, `wizards/*.yaml`, `templates/*.yaml` — UI-i18n-Frage, kein Prompt-Thema.
- Locale-Branches wie `FollowUpRenderer` `case "de"` und `WikipediaProtocol` de-Beispiele — echte Lokalisierung, behalten.

---

## 2. Kategorie A — Prompts auf Englisch

Pfade ab `vance-brain/src/main/resources/vance-defaults/_vance/`.
Klasse: **VOLL** = ganz/überwiegend deutsch · **TEIL** = gemischt · **INZ** = nur inzidentell.
Hinweis: `triggers:`-Felder in diesen Dateien gehören zu **Kategorie C**, nicht hierher.

### A1 — Engine-Prompts (`prompts/`)
| Datei | Klasse | Was ist deutsch |
|---|---|---|
| `prompts/eddie-prompt.md` | VOLL | Kompletter System-Prompt |
| `prompts/zaphod-synthesis.md` | VOLL | Synthese-Prompt komplett (inkl. redundanter Sprach-Zeile Z.48 → löschen) |
| `prompts/ford-prompt.md` | TEIL | Final-Reply-Block (≈Z.126-135) |
| `prompts/arthur-prompt.md` | TEIL | Few-Shot-Beispiele (User+Assistant, ≈Z.123-255) |
| `prompts/arthur-prompt-planning.md` | TEIL | Beispiel-Zitate/Signale (≈Z.25-104) |
| `prompts/arthur-prompt-exploring.md` | INZ | 1-2 dt. Beispielphrasen |
| `prompts/arthur-prompt-executing.md` | INZ | ein dt. Beispiel-Output |

> **Few-Shot-Beispiele (TEIL/INZ):** deutsche Beispiel-User-Requests im Prompt. Da das
> Modell den Prompt englisch bekommt und der Language-Block die Ausgabe steuert, sollten
> die Beispiele englisch werden (illustrieren die *Struktur*, nicht die Sprache). Kein
> Trigger-Matching → Kategorie A, nicht C.

### A2 — Recipes (nur prompt-tragende Felder)
| Datei | Klasse | Was ist deutsch |
|---|---|---|
| `recipes/council-three-perspectives.yaml` | VOLL | Rollen-Prompts + Synthese |
| `recipes/council-bmad-build.yaml` | VOLL | Rollen-/Synthese-Prompts + `description` |
| `recipes/debate-pro-contra.yaml` | VOLL | Prompt-Felder |
| `recipes/discuss.yaml` | VOLL | `promptPrefix` (Rolle/Denkpartner) |
| `recipes/eddie.yaml` | VOLL | `promptPrefix` (## Stil …) |
| `recipes/zaphod-consensus.yaml` | VOLL | Konsens-/Validator-Prompt |
| `recipes/analyze.yaml` | TEIL | Final-Reply-Block im `promptPrefix` (≈Z.39-54) |
| `recipes/web-research.yaml` | TEIL | Summary-Block (≈Z.85-99) |
| `recipes/engine-output-translator.yaml` | INZ | 1 dt. Fallback-String (≈Z.78) |
| `recipes/action-loop-judge.yaml` | INZ | 1 dt. Beispiel-Zitat |
| `recipes/creator.yaml` | INZ | dt. Beispiel-Phrasen (≈Z.47) |
| ~~`recipes/zaphod.yaml`~~ | — | Deutsch nur in `description` → nicht relevant |
| ~~`recipes/trillian-0.yaml`~~ | — | Deutsch nur in YAML-Kommentaren → nicht relevant |
| `recipes/hactar.yaml`, `recipes/hactar-run.yaml` | → C | dt. Trigger-Keywords → Kategorie C |

### A3 — Manuals
| Datei | Klasse | Was ist deutsch (ohne `triggers:`) |
|---|---|---|
| `manuals/damogran-compose.md` | VOLL | Body überwiegend deutsch |
| `eddie/manuals/projects.md` | VOLL | komplett |
| `eddie/manuals/kit-install.md` | VOLL | komplett |
| `eddie/manuals/pan-galactic-gargle-blaster.md` | VOLL | komplett |
| `creator/manuals/scheduling.md` | VOLL | komplett |
| `creator/manuals/events.md` | VOLL | komplett |
| `creator/manuals/hooks.md` | VOLL | komplett |
| `manuals/app-rebuild.md` | TEIL | dt. Fließtext, Anti-Patterns, Failure-Recovery |
| `manuals/doc-kind-application.md` | TEIL | dt. Tabelle/Beschreibungen |
| `manuals/report-export.md` | TEIL | dt. Beispiele |
| `manuals/xlsx-from-records.md` | TEIL | dt. Beispiel-Zitate |
| `manuals/storage-surfaces.md` | TEIL | dt. Beispiel-Zitate + Tabelle |
| `manuals/search-tools.md` | TEIL | dt. Beispiel-Zitate |
| `manuals/tool-installation.md` | TEIL | dt. Beispiel-Messages |
| `manuals/pdf-tools.md` | TEIL | dt. Beispiel-Zitate |
| `manuals/kind-graph.md` / `kind-map.md` / `kind-chart.md` | TEIL | dt. Beispiel-Zitate |
| `eddie/manuals/ai-model-catalog.md` | TEIL | dt. Beispiel-Zitate |
| `eddie/manuals/learn.md` | TEIL | dt. Beispiele + dt. Persona-Beispiel |
| `manuals/kind-diagram.md` / `kind-mindmap.md` | INZ | ein paar dt. Beispiel-Zitate |
| `manuals/transform-document.md` | INZ | 1 Beispiel-Zitat |
| `manuals/inbox-post.md` | INZ | 1 dt. „See also"-Satz |
| `manuals/process-history.md` | INZ | Beispiel-Zitate + 1 Überschrift |
| `manuals/vance-script-llm.md` | INZ | dt. in Code-Beispielen + 2 See-also |
| `frankie/manuals/frankie-plan.md` | → C | nur dt. Trigger-Keywords → Kategorie C |
| `frankie/manuals/coding-refactor-small.md` | → C | nur dt. Trigger-Keywords → Kategorie C |

### A4 — Slartibartfast Marvin-Architect Templates & Strategies
| Datei | Klasse | Was ist deutsch |
|---|---|---|
| `manuals/slartibartfast/marvin-architect/templates/decide-with-user-input.yaml.tpl` | VOLL | Prompt-Template komplett |
| `manuals/slartibartfast/marvin-architect/templates/doc-driven-chapters.yaml.tpl` | VOLL | Prompt-Template komplett |
| `manuals/slartibartfast/marvin-architect/templates/research-aggregate-write.yaml.tpl` | VOLL | Prompt-Template komplett |
| `manuals/slartibartfast/marvin-architect/SHAPE.md` | TEIL | eingebettete dt. Prompt-Templates (≈Z.33-42) |
| `strategies/waterfall.yaml` | VOLL | Phasen-Prompt-Templates |

### A5 — Skills
| Datei | Klasse | Was ist deutsch |
|---|---|---|
| `skills/decision-frame/SKILL.md` | → C | dt. Trigger-Keywords → Kategorie C |

**A gesamt (ohne C-verschobene):** ~18 VOLL · ~18 TEIL · ~11 INZ.

---

## 3. Kategorie B — Hart codierte Runtime-Strings (Java) → Englisch-Baseline

Pfade ab `vance-brain/src/main/java/de/mhus/vance/…`. Zeilen ca. (Stand 2026-07-25, vor Edit prüfen).
**Vorbehalt:** Diese Strings sind kein Modell-Output; der Language-Block erreicht sie nicht.
Für echte Mehrsprachigkeit später Message-Bundle-i18n — hier nur Baseline Deutsch→Englisch.

| Datei | Zeilen (ca.) | grob | Art |
|---|---|---|---|
| `eddie/EddieEngine.java` | 1040-1041, 1252, 1578, 1621, 1636-1638, 1705, 1733, 1825, 1909-1914, 1964, 1981, 2005, 2043-2061, 2091, 2179-2182, 2222-2223, 2281, 2345 | ~22 | Fehler-/Fallback-/Notify-Messages |
| `arthur/ArthurEngine.java` | 984-985, 1667, 1918, 1988-1989, 2184-2189, 2206, 2239, 2250-2252, 2267, 2275, 2284, 2314 | ~13 | Fehler-/Fallback-/Notify-Messages |
| `zaphod/ZaphodEngine.java` | 100-115, 581, 595-597, 843, 927-931, 989, 1209 | ~10+ | Prompt-Fragmente + Notify |
| `eddie/triage/OutputTriageService.java` | 275, 277 | 2 | Fallback voice-line |
| `frankie/FrankieEngine.java` | 188-191 | 1 | Fehler-Fallback (leere Modell-Antwort) |
| `trillian/TrillianControlEngine.java` | 148-151 | 1 | Fehler-Fallback (leere Modell-Antwort) |
| `thinkengine/action/ActionLoopJudgeService.java` | 117-119 | 1 | Fallback-Antwort an User |
| `thinkengine/plan/PlanModeService.java` | 325-327 | 1 | Notify/Inbox-Frage |
| `slartibartfast/SlartibartfastEngine.java` | 1186-1191 | ~2 | Notify/Inbox Recovery-Frage |
| `slartibartfast/phases/ConfirmingPhase.java` | 242-244 | ~2 | Inbox-Confirmation-Frage |

**B gesamt:** 10 Dateien, grob ~55 Strings.

Borderline (zweisprachige Prompt-Beispiele — mit A behandeln, englisch): `ExecutionPlanningPhase.java`
(≈99-131), `RichSearchTool.java` (≈74-76), `ResearchRichTool.java` (≈73-74).
Reine False Positives (nicht anfassen): `WebUiCookieService`, `Gemma4MessageParser`,
`ResizeRequest`, `HactarService(Impl)`, `RecipeModeBlock`, `MarkerCategory`,
`ContentValidatingPhase`, `ToolTemplateDescribeTool`, `ExecLabels` (nur Kommentare/JavaDoc/Keys).

---

## 4. Kategorie C — Mehrsprachige Trigger-Keyword-Tabellen

Trigger sind **sprach-abhängig** und deshalb keine Übersetzungs-, sondern eine
**Daten-Aufgabe**. Umgesetzt als **keyed i18n-Override-Tabelle**: `key × lang → [phrases]`.
Baseline **`en` ist immer aktiv** (im Zweifel tippt jeder Englisch); die aufgelöste
`chat.language` wird additiv dazugeladen. `chat.language` wird über die **defaultende**
`LanguageResolver.chatLanguage(...)` aufgelöst — greift also der installationsweite
Fallback `vance.language.default` (application.yml). Neue Sprache/Phrase = **eine
YAML-Zeile**, kein Code-Change. Bundled-only (kein Document-Cascade). Sprach-Keys sind die
2-Buchstaben-Chat-Sprach-Codes der Web-UI.

### C1 — Harte Code-Matcher (Regex gegen User-Input, kein LLM) — **IMPLEMENTIERT**
Zwei sprach-abhängige Keyword-Flächen, beide im `prak/`-Paket, beide auf die Tabelle
umgestellt (Detektor lädt YAML, fail-fast bei Defekt; `en` immer + `chat.language` additiv;
`de-DE`→`de` normalisiert). **7 Keys über 2 Flächen, gefüllt für de/en/fr/es/it/pl:**

| Fläche | Ressource | Detector (@Service) | Keys | Match |
|---|---|---|---|---|
| Hot-Path-Marker | `vance-brain/src/main/resources/keywords/markers.yaml` | `HotPathMarkerDetector` | `MEMORIZE`, `FORGET`, `FUTURE_RULE`, `PUNCTUAL`, `REVOKE` | Wortgrenze `\b…\b` (find) |
| Trivial-Turn-Patterns | `.../keywords/trivial-patterns.yaml` | `TrivialPatterns` | `ACK`, `SELF_NARRATION` | `ACK`=Full-Match `^…$`, `SELF_NARRATION`=Prefix |

`lang` läuft durch `CheapPathFilter` / `SpanStrengthDeriver` / `StrengthAwareSelector`;
aufgelöst in `PrakSideChannelRunner` bzw. `MemoryCompactionService`. Neue Sprache: Key in
der Web-UI-Chat-Sprachliste ergänzen (`ProfileApp.vue` `chatLanguageOptions`, `ScopesApp.vue`
`LANGUAGE_OPTIONS_KEYS`) **und** die `<lang>:`-Zeilen in den beiden YAMLs füllen.

### C2 — Weiche LLM-Trigger (Manual-/Skill-`triggers:` → Discovery `{{ sources }}`) — **DB optional, offen**
- Konsumiert von `discovery/SourceCatalogBuilder` → Discovery-LLM macht **semantisches**
  Matching. Englische Trigger + gutes Modell fangen fremdsprachigen Input großteils ab.
- **Entscheidung:** Manual-`triggers:` bleiben (aktuell DE/EN-gemischt); langfristig auf
  Englisch, dann Discovery-Recall bei nicht-englischem Input **messen**. Nur bei nachweisbarem
  Recall-Verlust gezielt mehrsprachige Keywords ergänzen — **nicht** vorsorglich viele Sprachen
  × viele Manuals pflegen (Wartungslast). Noch nicht angefasst.

Betroffene weiche `triggers:`-Vorkommen (bleiben vorerst): `search-tools.md`,
`doc-kind-application.md`, `kind-graph/map/chart.md`, `report-export.md`,
`xlsx-from-records.md`, `tool-installation.md`, `pdf-tools.md`, `ai-model-catalog.md`,
`learn.md`, `transform-document.md`, `frankie-plan.md`, `coding-refactor-small.md`,
`skills/decision-frame/SKILL.md`, `recipes/hactar*.yaml`.

---

## 5. Vorgeschlagene Reihenfolge

**Erst A + B (reine Sprach-Migration), C ist ein eigenes Konzept-Track.** Jeweils ein
Bereich pro PR, VOLL-Prompts mit E2E-Test in `qa/ai-test/`.

1. **Engine-Prompts VOLL** (`eddie-prompt`, `zaphod-synthesis` — inkl. Löschen der redundanten Sprach-Zeile).
2. **Engine-Runtime-Strings B** — `EddieEngine`/`ArthurEngine`/`ZaphodEngine` zuerst, dann die kleineren Fallbacks.
3. **Recipes VOLL** (`discuss`, `eddie`, `debate-pro-contra`, `council-*`, `zaphod-consensus`).
4. **Manuals VOLL** (`damogran-compose`, `eddie/manuals/*`, `creator/manuals/*`) + Marvin-Templates + `strategies/waterfall.yaml`.
5. **TEIL/INZ** — deutsche Fließtext-/Beispiel-Abschnitte englisch; `triggers:` dabei stehen lassen (→ C).
6. **Kategorie C** als eigener Track: zuerst C1 (HotPathMarkerDetector externalisieren), C2 nur nach Recall-Messung.

## 6. Offene Entscheidungen

- **C1-DB-Format & -Ort:** `_vance/keywords/markers.<lang>.yaml` via Document-Cascade? Welche Sprachen zum Start (EN+DE, oder gleich FR/ES)?
- **C2:** Manual-`triggers:` englisch-only wagen und Recall messen — oder von Anfang an zweisprachig? (Empfehlung: englisch + messen.)
- **Kategorie B / echte i18n:** hart englisch als Baseline (einfach) — oder gleich Message-Bundle-i18n aufsetzen? (Empfehlung: englisch als Baseline, i18n später als eigenes Thema.)
- **Default-Sprache — entschieden:** Code-Default `en` ist ok, Nutzer setzen ihre Sprache via `chat.language`. Zusätzlich konfigurierbarer installationsweiter Fallback über die Property **`vance.language.default`** (`application.yml`) für lokale Installationen — wird gerade eingebaut (`LanguageResolver`, siehe `specification/public/settings-system.md` §3).
- **Sequencing — `formatLanguageBlock` emit-default:** Aktuell bleibt der `## Languages`-Block bei fehlendem Scope-Setting leer („no opinion"); der `vance.language.default`-Fallback erreicht damit den **Engine-Sprachblock noch nicht**, nur die Rendering-Defaults. Sobald die Engine-Prompts englisch sind, brauchen sie ein explizites Sprachsignal — dann `formatLanguageBlock` so umstellen, dass es den (konfigurierbaren) Default emittiert statt leer zu bleiben. **Nicht vorher** (würde mit den noch deutschen Prompts kollidieren). Gehört als eigener Schritt in Reihenfolge §5 direkt nach den ersten VOLL-Engine-Prompts.
