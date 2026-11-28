# 𝕧 Vancepire

Eine schlanke Variante von [Vancetope](https://github.com/mhus/vance) für die Forschung an agentischen Loops: Wie
baut man Agenten am besten? Konfiguriert wird über Dokumente.

Vancepire ist ein harter Fork. Es gibt keinen Abgleich mit Vancetope, keine Zusage an Stabilität und keinen
Produktionsbetrieb: ein Server-Prozess, eine MongoDB, lokal.

## Was drin ist

- **Brain** — der Server: Engines (`arthur`, `eddie`, `ford`, `frankie`, `marvin`, `vogon`, `zaphod`, `benjy`,
  `hactar`, `slartibartfast`, `wonko`, `wowbagger`, `trillian`, `zem` und weitere), Recipes, Tools, Memory,
  Workflows, Scheduler und Hooks, MCP als Client und Server.
- **Nutrimat** — das Loop-Labor, zugleich das Referenz-Addon.
- **Foot** — der Terminal-Client, auch als Daemon.
- **Runner** — ein zweiter Ausführungsort für Kommandos und Dateien, austauschbar.
- **Web-UI** — Chat, Cortex (Dokumente und Ausführung), Insights, Settings.
- **QA** — Integrationstests, LLM-Tests, Benchmarks und das Modell-Labor unter `qa/`.

## Starten

Voraussetzungen: Java 25, Maven, Node mit pnpm, MongoDB 7 auf `localhost:27017` (Login `root`/`example`).

```bash
docker compose up -d        # MongoDB, falls keine läuft
scripts/dev.sh build        # Maven install und Web-Pakete
scripts/dev.sh start        # Brain auf 9971, Web-UI auf 9961
```

Die lokalen Einstellungen legt das Skript beim ersten Start in `confidential/dev.env` an. Mit
`VANCE_BOOTSTRAP_ACME=true` (Voreinstellung) entsteht der Demo-Mandant `acme`; die LLM-Schlüssel liest der Brain dann
aus `confidential/init-settings.yaml` (Vorlage: `qa/init-settings.yaml.dist`).

Für einen eigenen Mandanten beschreibt eine Bootstrap-Datei Mandant, Admin, Settings und Runner, siehe
[`bootstrap.example.yaml`](bootstrap.example.yaml). Der Brain liest sie über `VANCE_BOOTSTRAP_FILE`.

Der Terminal-Client:

```bash
VANCE_BRAIN_HTTPBASE=http://localhost:9971 VANCE_BRAIN_WSBASE=ws://localhost:9971 \
  java -jar vancepire-foot/target/vancepire-foot.jar
```

## Eine eigene Engine

Engines und Tools kommen als normale Maven-Abhängigkeit dazu. `vancepire-addon-nutrimat` zeigt den ganzen Weg:

1. Ein Maven-Modul mit `vancepire-api`, `vancepire-toolpack`, `vancepire-shared` und `vancepire-brain` im Scope
   `provided`.
2. Eine `@AutoConfiguration`-Klasse, die das eigene Paket scannt, eingetragen in
   `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
3. Eine Spring-Bean, die `ThinkEngine` implementiert. Sie meldet sich selbst bei der Engine-Registry an.
4. Mindestens ein Recipe unter `src/main/resources/vance-defaults/_vance/recipes/`, das die Engine benennt.
5. Optional eine Bean `VanceAddon`, damit das Addon in Insights erscheint.
6. Das Modul in `vancepire-distribution/pom.xml` als Abhängigkeit eintragen und neu bauen.

Als Erweiterungspunkte gedacht sind `ThinkEngine`, `Tool`, Recipes, Guards und das Runner-Protokoll
(`vancepire-runner-protocol`). Für alles andere gibt es keine Kompatibilitätszusage. Die Java-Pakete heißen weiter
`de.mhus.vance`.

## Tests

```bash
mvn install                 # Unit-Tests
scripts/qa.sh it            # Integrationstests ohne LLM
scripts/qa.sh all           # mit LLM-Tests (kostet Geld)
scripts/qa.sh benchmark     # Modell-Benchmarks (kostet Geld)
```

## Dokumente

- [`specification/`](specification/README.md) — Specs der Subsysteme; bei Widerspruch gilt der Code.
- `planning/` — Pläne, verworfene Wege und Messungen, auch der Plan der Abtrennung (`planning/vancepire.md`).
- `readme/` — Beschreibungen umgesetzter Teile.
- [`CLAUDE.md`](CLAUDE.md) und `agent/` — Regeln für Menschen und Coding-Agenten.

Specs, Pläne und Beschreibungen stammen aus Vancetope. Einzelne Verweise zeigen auf Dateien, die hier fehlen.

## Lizenz

GNU AGPLv3 (`AGPL-3.0-only`), siehe [`LICENSE.txt`](LICENSE.txt). Vancepire ist aus Vancetope hervorgegangen;
Copyright (c) 2024-present Mike Hummel. Der Name und das Zeichen von Vancetope gehören nicht zu diesem Projekt.
