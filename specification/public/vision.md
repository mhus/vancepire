# Vancepire — Ziel und Aufbau

## Wozu

Vancepire ist eine schlanke, eigenständige Open-Source-Variante (AGPL) von
[Vancetope](https://github.com/mhus/vance) für die **Forschung an agentischen Loops**: Wie baut man Agenten am besten?

Es ist ein Forschungsprojekt, kein Produkt: keine Zusage an Stabilität, kein Produktionsbetrieb, kein Abgleich mit
Vancetope.

## Abnahmekriterium

1. Brain, Foot und MongoDB starten lokal.
2. Alle Engines inklusive Nutrimat laufen.
3. `qa/benchmark` und `qa/model-lab` laufen.
4. Ein Dritter kann eine eigene Engine als Maven-Abhängigkeit einbinden.
5. Chat, Insights, Dokument-Editor und Settings funktionieren im Web.

Was dafür nicht gebraucht wird, darf fehlen.

## Grundprinzipien

- **Alles ist ein Dokument.** Recipes, Prompts, Scheduler, Hooks, Settings und Manuals liegen als Dokumente in der
  Datenbank. Ein neues Verhalten ist meist ein neues oder geändertes Dokument, kein Code.
- **Agenten steuern fast alles.** Fähigkeiten sind als Tools verfügbar.
- **Projekte grenzen ab.** Eigene Dokumente, eigene Konfiguration, eigene Agenten; Settings und Memory erben über die
  Kaskade Tenant → Projekt → Session → Think-Process.
- **Der Code steuert den Ablauf.** Engines sind wenige, strukturell verschiedene Java-Algorithmen; Recipes sind viele
  benannte Konfigurationen darüber ([think-engines](think-engines.md), [recipes](recipes.md)).
- **Erweiterbar.** Eigene Engines und Tools kommen als Maven-Abhängigkeit dazu ([addon-system](addon-system.md)).

## Aufbau

| Teil | Aufgabe |
|---|---|
| Brain (`vancepire-brain`) | ein Server-Prozess mit dem gesamten Zustand in MongoDB |
| Foot (`vancepire-foot`) | Terminal-Client und Daemon |
| Runner (`vancepire-runner`) | zweiter Ausführungsort für Kommandos und Dateien |
| Web-UI (`client/`) | Chat, Cortex, Insights, Settings |
| QA (`qa/`) | Integrationstests, LLM-Tests, Benchmarks, Modell-Labor |

Technik: Java 25, Spring Boot 4, MongoDB 7, langchain4j, langgraph4j; TypeScript, Vue 3, Vite, Tailwind. Verbindlich
ist [java-cli-modulstruktur](../java-cli-modulstruktur.md) §1.5.

## Zeichen, Name, Farbe

- Zeichen: 𝕧 (U+1D567) aus STIX Two Math, immer als SVG-Pfad, nie als Font-Glyph.
- Name: „Vancepire“ in allem Sichtbaren; CLI-Befehl `vancepire`. Java-Pakete (`de.mhus.vance`), npm-Pakete
  (`@vance/*`) und einige Protokollnamen behalten den alten Namen.
- Farbe: Navy `#1e3a8a`.
- Name und Zeichen von Vancetope gehören nicht zu diesem Projekt.
