# Vancepire — Goals and Structure

## Purpose

Vancepire is a slim, independent open-source variant (AGPL) of
[Vancetope](https://github.com/mhus/vance) for **research on agentic loops**: what is the best way to build agents?

It is a research project, not a product: no promise of stability, no production operation, no syncing with
Vancetope.

## Acceptance criteria

1. Brain, Foot and MongoDB start locally.
2. All engines, including Nutrimat, run.
3. `qa/benchmark` and `qa/model-lab` run.
4. A third party can pull in their own engine as a Maven dependency.
5. Chat, Insights, the document editor and Settings work in the web UI.

Whatever is not needed for this may be missing.

## Core principles

- **Everything is a document.** Recipes, prompts, scheduler, hooks, settings and manuals are stored as documents in the
  database. New behavior is usually a new or changed document, not code.
- **Agents control almost everything.** Capabilities are available as tools.
- **Projects delimit.** Own documents, own configuration, own agents; settings and memory inherit through the cascade
  tenant → project → session → think process.
- **The code drives the flow.** Engines are few, structurally different Java algorithms; recipes are many named
  configurations on top of them ([think-engines](think-engines.md), [recipes](recipes.md)).
- **Extensible.** Custom engines and tools are added as a Maven dependency ([addon-system](addon-system.md)).

## Structure

| Part | Responsibility |
|---|---|
| Brain (`vancepire-brain`) | one server process holding all state in MongoDB |
| Foot (`vancepire-foot`) | terminal client and daemon |
| Runner (`vancepire-runner`) | second place to execute commands and work with files |
| Web UI (`client/`) | chat, Cortex, Insights, Settings |
| QA (`qa/`) | integration tests, LLM tests, benchmarks, model lab |

Technology: Java 25, Spring Boot 4, MongoDB 7, langchain4j, langgraph4j; TypeScript, Vue 3, Vite, Tailwind. The binding
reference is [java-cli-module-structure](java-cli-module-structure.md) §1.5.

## Mark, name, color

- Mark: 𝕧 (U+1D567) from STIX Two Math, always as an SVG path, never as a font glyph.
- Name: "Vancepire" in everything visible; CLI command `vancepire`. Java packages (`de.mhus.vance`), npm packages
  (`@vance/*`) and some protocol names keep the old name.
- Color: navy `#1e3a8a`.
- The name and mark of Vancetope do not belong to this project.
