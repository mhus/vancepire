# Regeln — Prompts, Manuals, Discovery

> Gilt beim Schreiben oder Ändern von Prompts, Recipes-`promptPrefix`,
> Manuals, Strategy-Templates und user-/LLM-facing Runtime-Strings.
> Die Recipe-Mechanik selbst steht in `agent/brain.md`.
>
> Geteilte Regeldatei: von `CLAUDE.md` und `AGENT.md` referenziert.

## Prompts und Manuals

**Prinzip — Prompts in Englisch.** Alle Prompts (Engine-Prompts, Recipe-`promptPrefix`/-Templates, Manuals, Strategy-Templates) und alle user-/LLM-facing Runtime-Strings im Java-Code werden **in Englisch** geschrieben — Vance ist nicht auf Deutsch beschränkt. Die **Interaktionssprache** ist ein Laufzeit-Setting (`chat.language`/`content.language`), das `LanguageResolver` als `## Languages`-Block in den System-Prompt injiziert; die Ausgabesprache wird **niemals** im Prompt hartkodiert (kein „antworte auf Deutsch" o.ä. — solche Zeilen sind redundant und werden gelöscht, nicht übersetzt). **Ausnahme: Trigger/Keyword-Matching** (Manual-`triggers:`, `HotPathMarkerDetector`-Marker, Detektions-Signale gegen User-Input) ist sprach-abhängig und gehört in eine mehrsprachige Keyword-Datenbasis — **nicht** ins Englische übersetzen. Bestehende deutsche Prompts iterativ nachziehen (ein Bereich pro PR). Migrationsstand & -konzept: `planning/archive/prompt-language-english-migration.md`.

**Prinzip — Lazy Loading via Manuals.** Engine- und Recipe-Prompts bleiben kompakt. Capabilities, How-Tos und Domänen-Wissen liegen in **Manuals** (`server/vancepire-brain/src/main/resources/vance-defaults/_vance/manuals/<topic>/<name>.md` oder Skill-bundled). Der Prompt enthält nur stabile Identität, Anti-Patterns, Tool-Inventory und **Hooks** auf Manuals. Der LLM lädt on-demand via `manual_read('name')`.

**Faustregel:** Eine Prompt-Sektion >5 Zeilen Capability-Detail, die in der Mehrheit der Turns irrelevant ist, gehört in ein Manual + Hook. Nicht in den Prompt.

**Hook-Konvention (drei harte Regeln):**

1. **Tool-Call-Syntax exakt** im Prompt: `manual_read('name')` — niemals nur Prosa-Verweise wie "siehe Manual X".
2. **Trigger pro Manual** (eine Zeile *wann zu laden*, nicht *was drin steht*).
3. **Negation explizit abfangen**, wenn das Modell ein bekanntes Failure-Pattern hat: *"Never say 'I cannot X' without first checking `manual_read('Y')`"*.

**Manual-Größe:** Ziel <100 Zeilen, hartes Limit ~200, dann splitten. Routing-Overview-Manual <50 Zeilen.

**Engine-Manual vs. Skill-Manual:**

- Intrinsische Capabilities (UI rendert X, Tool-Familie macht Y) → Engine-Manual unter `vance-defaults/_vance/manuals/`.
- Domain-Methoden (Synthese, Threat-Modeling) → Skill-Manual im Kit.

**Anti-Patterns** (nicht mehr machen): 30 Zeilen Capability-Erklärung im Prompt, Manual-Listing ohne Trigger, monolithische Manuals >200 Zeilen, Capability-Listen pro Engine duplizieren. **Manual-Header** (`--- key: value ---`-Block am Dateianfang, kein YAML) ist erlaubt und für neue Manuals erwartet — siehe `specification/public/prompts-and-manuals.md` §3.

**Migration:** Bestehende Engine-Prompts iterativ. Ein Prompt pro PR, keine Sammel-Refactorings. Pro Migration einen E2E-Test in `qa/ai-test/`.

Vollständige Konvention inklusive Tool-Kontrakt, Verzeichnis-Layout, Anti-Pattern-Liste und Migrationsplan: `specification/public/prompts-and-manuals.md`.

**Discovery (`how_do_i`, v1 produktiv seit 2026-05-26):** ergänzt das `manual_read`-Pattern um semantische Suche. Backend ist ein interner `DiscoveryService`, der den zentralen [`LightLlmService`](specification/public/light-llm-service.md) nutzt (Single-Shot LLM-Call mit Recipe als Config-Profil + Jeltz-style Schema-Loop, **kein** Process-Spawn). Source-Catalog (Engine-Manuals + Skills + Tool-Descriptions) wird per Pebble-Variable `{{ sources }}` in den System-Prompt injiziert; Anthropic-Prompt-Caching macht das kosteneffektiv. LLM antwortet mit `{ loaded }` / `{ alternatives }` / `{ hint }`. Spec: `specification/public/how-do-i.md`. Coexistenz mit bestehenden Manual-Hooks (parallel, keine Migration v1). v1-Cache ist in-memory.

**Light LLM Service:** Generischer Helper für Single-Shot-LLM-Calls mit Recipe als Config (Modell-Alias + Pebble-Template + Schema-Retry-Budget) — keine eigene `ThinkEngine`, kein Spawn, kein Lane-Lock. Erster Konsument: Discovery. Weitere absehbare Use-Cases: Title-Generation, Intent-Classification, Anti-Halluzinations-Check, Inbox-Summary. Recipes für LightLlm-Calls sind mit `internal: true` markiert und werden vom Standard-Selector ignoriert. Spec: `specification/public/light-llm-service.md`.

## Modell-Aliase und -Katalog

- `params.model` in einem Recipe nutzt **Aliase** (`default:fast`,
  `default:analyze`), aufgelöst von `AiModelResolver` über Settings. Ein Tenant
  konfiguriert Bindings per Setting — **nicht** durch Editieren des Recipes.
- Modell-Metadaten sind **ein Document pro Modell** in zwei parallelen Pfaden:
  `_vance/model/…` (manual, Operator) und `_vance/model-auto/…`
  (`ModelDiscoveryService`). Innerer Scope gewinnt; am **gleichen** Scope
  gewinnt manual über auto.
- **Discovery schreibt nur Beobachtungen** (Wire-Name, Context-Window) —
  **niemals** Pricing und niemals Klassifikationen wie `kind`. Der Auto-Layer
  liegt über dem Bundled-Layer, ein behauptetes `kind: chat` würde ein
  korrektes gebundeltes `kind: image` überschreiben.
- `ModelCatalog` tauscht seinen Snapshot **atomar** (vollständig aufbauen, dann
  Pointer-Write). Kein Teil-Update im laufenden Cache.
- Endpunkt-Fakten (`displayName`/`wireType`/`authType`/`maxTools`) stehen im
  `_provider.yaml`-Sidecar; **Credentials und Base-URL bleiben Settings**
  (`ai.provider.<instance>.*`), nie im Sidecar.

Details: `specification/public/llm-resource-management.md`,
`specification/public/recipes.md`.
