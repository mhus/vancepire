# Regeln — Bauen und Testen

## Bauen

```bash
mvn install                      # Java: Unit-Tests, PMD, Spotless-Prüfung
mvn spotless:apply               # formatieren (seit origin/main geänderte Dateien)
pnpm install && pnpm -r build    # Web-Pakete
pnpm lint && pnpm -r test        # Web: Lint und Tests
scripts/dev.sh build|start|status  # lokale Server
```

- `mvn install` ist die Fertigstellungsprüfung einer Java-Änderung. Zusätzlich `qa/` kompilieren:
  `mvn -f qa/pom.xml test-compile`.
- Die Ausgabe langer Läufe in eine Datei schreiben und darin suchen, nicht direkt durch `grep` leiten.
- Keine parallelen Maven-Läufe: Sie stören sich in `~/.m2`.
- Der Brain läuft aus einer Kopie des Jars; nach einem Build neu starten.

## Tests

Neuer Java-Code bekommt Unit-Tests. QA liegt unter `qa/`:

| Aufruf | Inhalt | Kosten |
|---|---|---|
| `scripts/qa.sh it` | Integrationstests ohne LLM (`@Tag("it")`), Zugangsdaten werden entfernt | keine |
| `scripts/qa.sh llm` / `all` | LLM-Tests (`@Tag("llm")`) | Tokens |
| `scripts/qa-llm-usage.sh` | LLM-Tests über Modell-Stufen mit Kostenrechnung (`qa/LLM-LANE.md`) | Tokens |
| `scripts/qa.sh benchmark` | Modell-Benchmarks | Tokens |

Läufe, die Geld kosten, startet nur ein ausdrücklicher Auftrag. Vor `scripts/qa.sh` einmal `mvn install`.
Die Tests brauchen Docker; die Runner-Tests zusätzlich das Image `vancepire-runner`
(`docker build -f server/vancepire-runner/Dockerfile -t vancepire-runner .`).

## CI

`.github/workflows/`: Server- und Web-Build. Auf `main` nur mit `[ci]` in der Commit-Message.
