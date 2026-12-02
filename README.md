# 𝕧 Vancepire

A slim variant of [Vancetope](https://github.com/mhus/vance) for research on agentic loops: what is the best way to
build agents? Everything is configured through documents.

Vancepire is a hard fork. It is not kept in sync with Vancetope, it makes no promise of stability and it is not meant
for production: one server process, one MongoDB, running locally.

The specifications are written in English; plans and other documentation in this repository are written in German.

## What is in it

- **Brain** — the server: engines (`arthur`, `eddie`, `ford`, `frankie`, `marvin`, `vogon`, `zaphod`, `benjy`,
  `hactar`, `slartibartfast`, `wonko`, `wowbagger`, `trillian`, `zem` and more), recipes, tools, memory, workflows,
  scheduler and hooks, MCP as client and server.
- **Nutrimat** — the loop laboratory, which also serves as the reference addon.
- **Foot** — the terminal client, which can run as a daemon too.
- **Runner** — a second, replaceable place to execute commands and work with files.
- **Web UI** — chat, Cortex (documents and execution), insights, settings.
- **QA** — integration tests, LLM tests, benchmarks and the model lab under `qa/`.

## Getting started

Requirements: Java 25, Maven, Node with pnpm, MongoDB 7 on `localhost:27017` (login `root`/`example`).

```bash
docker compose up -d        # MongoDB, unless one is already running
scripts/dev.sh build        # web dependencies, Maven install and web packages
scripts/dev.sh start        # brain on port 9971, web UI on port 9961
```

On the first start the script writes the local settings to `confidential/dev.env`. With `VANCE_BOOTSTRAP_ACME=true`
(the default) the demo tenant `acme` is created, and the brain reads the LLM keys from
`confidential/init-settings.yaml` (template: `qa/init-settings.yaml.dist`). The seed users and their passwords are
listed in [`qa/configurations/README.md`](qa/configurations/README.md).

For a tenant of your own, a bootstrap file describes the tenant, its admin, settings and runner, see
[`bootstrap.example.yaml`](bootstrap.example.yaml). The brain reads it from `VANCE_BOOTSTRAP_FILE`.

The terminal client:

```bash
VANCE_BRAIN_HTTPBASE=http://localhost:9971 VANCE_BRAIN_WSBASE=ws://localhost:9971 \
  java -jar server/vancepire-foot/target/vancepire-foot.jar
```

## Your own engine

Engines and tools are added as ordinary Maven dependencies. `vancepire-addon-nutrimat` shows the whole path:

1. A Maven module with `vancepire-api`, `vancepire-toolpack`, `vancepire-shared` and `vancepire-brain` in scope
   `provided`.
2. An `@AutoConfiguration` class that scans your package, listed in
   `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
3. A Spring bean implementing `ThinkEngine`. It registers itself with the engine registry.
4. At least one recipe under `src/main/resources/vance-defaults/_vance/recipes/` that names the engine.
5. Optionally a `VanceAddon` bean, so that the addon shows up in the insights view.
6. Add the module as a dependency in `server/vancepire-distribution/pom.xml` and build again.

The intended extension points are `ThinkEngine`, `Tool`, recipes, guards and the runner protocol
(`vancepire-runner-protocol`). Nothing else comes with a compatibility promise. The Java packages are still named
`de.mhus.vance`.

## Tests

```bash
pnpm install                # once: the Maven build compiles the generated TypeScript types
mvn install                 # unit tests
scripts/qa.sh it            # integration tests without an LLM
scripts/qa.sh all           # including LLM tests (costs money)
scripts/qa.sh benchmark     # model benchmarks (costs money)
```

The integration tests need Docker.

## Documentation

- [`specification/`](specification/README.md) — specifications of the subsystems; where they disagree with the code,
  the code wins.
- `planning/` — plans, rejected approaches and measurements, including the plan of the split
  (`planning/vancepire.md`).
- `readme/` — descriptions of implemented parts.
- [`CLAUDE.md`](CLAUDE.md) and `agent/` — rules for humans and coding agents.

Specifications, plans and descriptions originate in Vancetope. Some references point to files that are not part of this
repository.

## License

GNU AGPLv3 (`AGPL-3.0-only`), see [`LICENSE.txt`](LICENSE.txt). Contributions require the
[Contributor License Agreement](CLA.md). Vancepire grew out of Vancetope; Copyright (c) 2024-present Mike Hummel. The
name and the logo of Vancetope are not part of this project.
