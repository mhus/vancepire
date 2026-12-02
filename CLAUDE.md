# Vancepire — CLAUDE.md

Schlanke Open-Source-Variante (AGPL) von Vancetope für die Forschung an agentischen Loops. Ziel und Aufbau:
`specification/vision.md`. Plan der Abtrennung: `planning/vancepire.md`.

## Verzeichnisse

| Pfad | Inhalt |
|---|---|
| `vancepire-*/`, `plugins/` | Java-Module (Maven-Root = Repo-Root) |
| `client/` | Web-UI (pnpm-Workspace) |
| `qa/` | Integrationstests, LLM-Tests, Benchmarks, Modell-Labor |
| `specification/` | Specs; bei Widerspruch gilt der Code |
| `planning/` | Pläne, verworfene Wege, Messungen |
| `readme/` | Beschreibungen umgesetzter Teile |
| `agent/` | Regeln je Fläche, geteilt mit `AGENT.md` |
| `confidential/` | lokale Schlüssel, nie committen |

## Regeln nach Fläche

Wenn die Arbeit eine Fläche berührt, zuerst die Datei lesen:

| Wenn es um … geht | lies |
|---|---|
| Server: Services, Datenhoheit, Mongo, Think-Processes, Recipes, WebSocket | `agent/brain.md` |
| Web-UI | `agent/face.md` |
| Java-Konventionen | `agent/java.md` |
| Prompts, Manuals, Discovery | `agent/prompts.md` |
| Bauen und Testen | `agent/build-test.md` |

## Grundregeln

- Quellcode, Kommentare, Prompts, Manuals, das `README.md` und die Specs unter `specification/` in Englisch; sonstige Doku in Deutsch.
- Keine TODOs, keine toten Stubs, keine Hacks: typisierte Klassen, DTOs, Services mit klaren Zuständigkeiten.
- Java 25, JSpecify (`@NullMarked` je Package, nur `@Nullable`), Lombok. Property-Namen in kebab-case.
- Datenzugriff nur über den zuständigen Service.
- `*Dto` in `vancepire-api`, `*Document` in `vancepire-shared`, Mapper dazwischen.
- Wenige Engines, viele Recipes: Eine neue Fähigkeit ist meist ein Recipe.
- Java-Pakete bleiben `de.mhus.vance`, npm-Pakete `@vance/*`.

## Modul-Abhängigkeiten

- `vancepire-api` hängt nur an Jackson und Jakarta Validation.
- `vancepire-exec`, `-toolpack`, `-age`, `-runner-protocol`, `-runner`: kein Spring, kein MongoDB.
- `vancepire-foot` nie an `-shared` oder `-brain`.
- `vancepire-shared` ohne langchain4j und langgraph4j.
- Addons hängen am Kern, der Kern nie an Addons.
