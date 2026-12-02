# Vancetope — Java CLI Client & Module Structure

> The CLI client is developed in Java. One language stack, one build system, a faster path to the first end-to-end flow.
> Status: module skeleton implemented, tech stack pinned down

---

## 1. Motivation

The original architecture envisaged a TypeScript client SDK on which all clients (CLI, desktop, mobile) build. That means two language stacks (Java + TypeScript) from day 1.

For the **start phase** that is needlessly complex:

- The brain is Java/Spring Boot 4 — the tooling, the experience, the build system are already there
- A Java CLI can access the Java API contract immediately (`vance-api` as a shared module)
- No second build system (npm/pnpm), no second toolchain
- Spring Shell or Picocli are mature CLI frameworks
- The WebSocket client side in Java is trivial (`Java-WebSocket` or JDK `HttpClient.newWebSocketBuilder`)
- The first end-to-end flow is reachable faster

The TypeScript stack (desktop, mobile, web UI) comes **later**, once the brain is stable and the client protocol has been proven. The TypeScript types are then **generated from the Java classes**, not written by hand.

---

## 1.5 Tech stack (binding)

This section is the binding tech-stack source for `specification/` — Spring Boot version, LLM framework and build layout are fixed here. The **version numbers** below are a snapshot of `repos/vance/server/pom.xml` (as of 2026-09-03); if one drifts, the POM applies and the line here is updated.

| Component | Choice | Rationale |
|-----------|------|-----------|
| Java | 25 | LTS, virtual threads |
| Build | Maven multi-module | One build system for the whole stack |
| Framework | Spring Boot 4.1.1 | current GA, Java-25-compatible |
| LLM | langchain4j 1.19.0 | GA, maintained, fits the blocking stack |
| Orchestration | langgraph4j 1.8.24 | State-machine graphs for the think-process lifecycle |
| Persistence | Spring Data MongoDB (**sync**, not reactive) + `MongoTemplate` for atomic ops — runtime target **MongoDB 7.0** | Simpler DX, virtual threads deliver the scaling |
| Web | Spring MVC (`spring-boot-starter-web`) + `spring-boot-starter-websocket` | **not** WebFlux — the reactive stack is deliberately not introduced |
| Concurrency | Virtual threads (`spring.threads.virtual.enabled=true`) | replaces reactive as the scaling mechanism |
| Boilerplate | Lombok 1.18.46 | |
| Null safety | JSpecify 1.0.1 | `@NullMarked` per package (default: non-null), `@Nullable` where needed |
| Tests | JUnit 5, Mockito, AssertJ | |
| CLI framework | Picocli 4.7.7 | lightweight, no Spring Boot start in the CLI |
| Utility | Apache Commons Lang3 | `StringUtils.isBlank(...)` etc. |

**Not used** (explicit decisions):

- Spring AI — replaced by langchain4j/langgraph4j
- `spring-boot-starter-data-mongodb-reactive` — the sync variant is chosen
- `spring-boot-starter-webflux` — the MVC variant is chosen
- Reactor (`Mono`, `Flux`) — no reactive streams in the codebase

For the rationale for dropping the reactive stack see the discussion in `CLAUDE.md` in the workbench root.

**MongoDB runtime target: 7.0** (`docker-compose.yaml` and the tests use `mongo:7.0`).

## 2. Four Java modules

The project is built as a Maven multi-module:

```
vance/
  ├── pom.xml                      (parent POM)
  ├── vance-api/                   (API contract: DTOs, protocol, enums)
  │     └── pom.xml
  ├── vance-shared/                (server shared: DB models, LLM, services)
  │     └── pom.xml
  ├── vance-brain/                  (brain server)
  │     └── pom.xml
  └── vance-cli/                   (CLI client)
        └── pom.xml
```

### Naming convention

In the Java stack effectively everything is "server side" — the brain, the libs, even the CLI runs as a Java process. Nevertheless all modules keep the `vance-` prefix. The distinction between server-internal and client results from the dependencies: `vance-cli` depends only on `vance-api` and has no access to `vance-shared` or `vance-brain`. A separate client prefix (e.g. `jd-`) would fragment the naming without real information gain — the dependency boundary is the actual architecture statement, not the module name.

---

### 2.1 vance-api — The contract

**The contract between client and server.** Everything that goes over the wire — and ONLY that. No Spring dependency, no framework, pure Java + Jackson.

The **TypeScript SDK will later be generated** from this module (e.g. via jsonschema2ts, openapi-generator, or a custom Maven plugin that translates Jackson annotations → TypeScript interfaces). That is why the cleanliness of this module is critical.

Contents:

- **API DTOs:** `ProjectDto`, `ThinkProcessDto`, `TaskNodeDto`, `SessionDto`, `EntityDto`, `RelationDto` — the objects exchanged over REST and WebSocket
- **Enums & constants:** think-process status (`ready`, `running`, `paused`, `blocked`, `done`, `stopped`, `stale`), task types (`plan`, `extract`, `analyze`, `verify`, `synthesize`, `relate`, `question`), relation types, entity types
- **WebSocket protocol:** message classes for all types (`HandshakeMessage`, `ThinkProcessStartCommand`, `TaskListResponse`, `ToolRequestMessage`, `ToolResultMessage`, etc.)
- **REST protocol:** request/response DTOs for all REST endpoints
- **Serialization:** Jackson annotations on all classes
- **Validation:** javax.validation / Jakarta annotations on DTOs
- **Shared value types:** `ThinkProcessId`, `ProjectId`, `SessionId` etc. (typed IDs instead of raw strings)

```xml
<!-- vance-api/pom.xml (actually implemented) -->
<dependencies>
    <dependency>
        <groupId>com.fasterxml.jackson.core</groupId>
        <artifactId>jackson-databind</artifactId>
    </dependency>
    <dependency>
        <groupId>com.fasterxml.jackson.datatype</groupId>
        <artifactId>jackson-datatype-jsr310</artifactId>
    </dependency>
    <dependency>
        <groupId>jakarta.validation</groupId>
        <artifactId>jakarta.validation-api</artifactId>
    </dependency>
</dependencies>
```

**Rules for vance-api:**

- ❌ No Spring dependency
- ❌ No MongoDB dependency
- ❌ No LLM dependency
- ❌ No business logic
- ❌ No internal server classes
- ✅ Only DTOs, enums, message types, validation
- ✅ Must be compilable on its own
- ✅ Must be usable as input for TypeScript generation

### 2.2 vance-shared — Server shared

**Common server infrastructure** used by `vance-brain` (and later server modules such as brain linker, scheduler, worker). Contains everything that several server components need but that does **not go outward over the API**.

The name "shared" is deliberately chosen: in the Java stack everything is server-side — brain, shared libs, scheduler, worker, linker. The CLI client is the special case that hooks in via the API contract (`vance-api`). `vance-shared` is what the server components share with each other.

Contents:

- **MongoDB document models:** `ProjectDocument`, `ThinkProcessDocument`, `TaskNodeDocument`, `EntityDocument` — the persisted objects (with MongoDB annotations, not identical to the API DTOs)
- **Mappers:** DTO ↔ document mapping (vance-api DTOs ↔ MongoDB documents)
- **Repository interfaces:** `MongoRepository` definitions (sync), complemented by `MongoTemplate` for atomic ops (`findAndModify`, optimistic locking via `@Version`)
- **Common services:** scope resolution, credential cascade, quota checking, token tracking
- **LLM abstraction:** `LlmFactory`, `ChatModelProvider` based on langchain4j, provider resolution logic
- **Event system:** internal Spring application events (`EngineStatusChanged`, `TaskCompleted`, `QuotaExceeded`)
- **Security:** account resolution, permission checking, credential encryption/decryption
- **Configuration:** common Spring configuration, property classes (`@ConfigurationProperties`)

```xml
<!-- vance-shared/pom.xml (actually implemented) -->
<dependencies>
    <dependency>
        <groupId>de.mhus.vance</groupId>
        <artifactId>vance-api</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-data-mongodb</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-validation</artifactId>
    </dependency>
    <dependency>
        <groupId>dev.langchain4j</groupId>
        <artifactId>langchain4j</artifactId>
    </dependency>
    <dependency>
        <groupId>org.bsc.langgraph4j</groupId>
        <artifactId>langgraph4j-core</artifactId>
    </dependency>
    <dependency>
        <groupId>org.apache.commons</groupId>
        <artifactId>commons-lang3</artifactId>
    </dependency>
</dependencies>
```

**Why a separate module?**

As the brain grows, parts are moved out into their own services (brain linker as its own process, worker nodes, scheduler). These all need the same MongoDB models, the same credential logic, the same LLM factory. Without `vance-shared` every service would have to duplicate that or depend directly on `vance-brain` — which creates monolithic coupling.

### 2.3 vance-brain — The brain server

**The brain server.** A Spring Boot application with the core orchestration logic. Uses `vance-shared` for persistence and infrastructure.

Contents:

- **Think-process registry & lifecycle:** create, pause, resume, stop think processes
- **Task tree:** planning (LLM-generated), traversal, execution, invalidation
- **Memory manager:** entity system, RAG pipeline, scope-aware search
- **Session manager:** session lifecycle, account binding
- **WebSocket server:** Spring WebSocket (JSR-356 / `WebSocketHandler`), protocol handling, streaming per virtual thread
- **REST API:** Spring MVC endpoints (uses vance-api DTOs as response types)
- **Lane serializer:** execution queues per think process
- **Autonomous operation:** scheduler (`@Scheduled`), background execution on a virtual-thread executor
- **Spring Boot main class** (`@SpringBootApplication`) including the `spring-boot-maven-plugin` for the executable fat jar

```xml
<!-- vance-brain/pom.xml (actually implemented) -->
<dependencies>
    <dependency>
        <groupId>de.mhus.vance</groupId>
        <artifactId>vance-api</artifactId>
    </dependency>
    <dependency>
        <groupId>de.mhus.vance</groupId>
        <artifactId>vance-shared</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-web</artifactId>
    </dependency>
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-websocket</artifactId>
    </dependency>
    <dependency>
        <groupId>org.bsc.langgraph4j</groupId>
        <artifactId>langgraph4j-core</artifactId>
    </dependency>
    <!-- MongoDB, langchain4j etc. come transitively via vance-shared -->
</dependencies>
```

As soon as a `@SpringBootApplication` main class exists, the `spring-boot-maven-plugin` goes into the build block:

```xml
<build>
    <plugins>
        <plugin>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-maven-plugin</artifactId>
        </plugin>
    </plugins>
</build>
```

Currently it is removed because `repackage` fails without a main class.

### 2.4 vance-cli — The CLI client

**The CLI client.** A standalone Java application. Knows only `vance-api` — has **no access** to server internals.

Contents:

- **WebSocket client:** connects to the brain, speaks the protocol from `vance-api`
- **Session handling:** connect, resume, disconnect
- **Commands:** think-process control, task list, memory operations, chat
- **Local tool execution:** shell commands, filesystem access, git operations
- **Tool registry:** registers local tools with the brain via handshake
- **Output rendering:** task trees as text, status displays, streaming output
- **Configuration:** brain URL, auth token, preferences (`~/.vancetope/config.yaml`)

Two options for the CLI framework:

| Option | Advantage | Disadvantage |
|--------|---------|----------|
| **Picocli** | Lightweight, no Spring dependency, fast start | No REPL out of the box |
| **Spring Shell** | REPL built in, Spring ecosystem, auto-completion | Spring Boot startup, heavier |

**Recommendation:** Picocli for v1. Fast start, minimal dependencies, clear separation from the brain. An interactive mode (REPL) can be added with JLine.

```xml
<!-- vance-cli/pom.xml -->
<dependencies>
    <dependency>
        <groupId>de.mhus.vance</groupId>
        <artifactId>vance-api</artifactId>
    </dependency>
    <!-- NO vance-shared! The CLI is a pure client. -->
    <dependency>
        <groupId>info.picocli</groupId>
        <artifactId>picocli</artifactId>
    </dependency>
    <dependency>
        <groupId>org.java-websocket</groupId>
        <artifactId>Java-WebSocket</artifactId>
    </dependency>
</dependencies>
```

---

## 3. Dependency graph

```
vance-api                    (API contract: DTOs, enums, protocol)
    ↑           ↑
    │           │
    │       vance-shared     (DB models, repos, LLM, services)
    │           ↑
    │           │
    │       vance-brain       (brain server: orchestration, API endpoints)
    │
vance-cli                   (CLI client: API contract only, no server knowledge)
```

The dependencies at a glance:

| Module | Depends on |
|-------|-------------|
| **vance-api** | nothing (only Jackson, validation) |
| **vance-shared** | vance-api |
| **vance-brain** | vance-api + vance-shared |
| **vance-cli** | vance-api (only!) |

Critical rule: `vance-cli` must **never** depend on `vance-shared` or `vance-brain`. The CLI is an external client — it knows only the API contract.

---

## 4. TypeScript generation from vance-api

The `vance-api` module is designed so that TypeScript types can be **generated**. The Java classes are the single source of truth.

### Generation strategy

| Approach | How | Advantage | Disadvantage |
|--------|-----|---------|----------|
| **OpenAPI generator** | vance-brain exposes an OpenAPI spec → generator produces the TS client | Standard tooling, REST + models | WebSocket messages not covered |
| **jsonschema2ts** | Jackson classes → JSON schema → TypeScript interfaces | All classes, also WS messages | Two steps, less widespread |
| **Custom Maven plugin** | Reflection over vance-api → TypeScript output | Full control, one step | Own code, maintenance |
| **TypeScript-JsonSchema** | Generate JSON schema from Java, ts-json-schema-generator | Usable bidirectionally | Additional toolchain |

**Recommendation for v1:** OpenAPI generator for REST DTOs. For WebSocket messages: a simple Maven plugin or script that maps Jackson-annotated classes → TypeScript interfaces. It does not have to be perfect immediately — the TypeScript stack only comes in phase 6+.

### What is generated

```
vance-api (Java)                    →  @vance/api (TypeScript, generated)
  ProjectDto.java                   →  ProjectDto.ts (interface)
  ThinkProcessDto.java                    →  ThinkProcessDto.ts (interface)
  EngineStatus.java (enum)          →  EngineStatus.ts (enum / union type)
  HandshakeMessage.java             →  HandshakeMessage.ts (interface)
  ThinkProcessStartCommand.java           →  ThinkProcessStartCommand.ts (interface)
  ...                               →  ...
```

The generated `@vance/api` npm package is then imported by all TypeScript clients:

```typescript
import { ThinkProcessDto, EngineStatus, HandshakeMessage } from '@vance/api';
```

### Advantages of generation

- **Single source of truth:** protocol changes are made in Java, TypeScript follows automatically
- **No drift:** no manual syncing of Java and TypeScript types
- **Contract-first:** the API contract is explicitly isolated in one module, not scattered across the code

---

## 5. Delineation: what belongs where?

| Class/concept | vance-api | vance-shared | vance-brain | vance-cli |
|---------------|-----------|-------------|------------|-----------|
| `ThinkProcessDto` (API response) | ✅ | | | |
| `EngineStatus` (enum) | ✅ | | | |
| `HandshakeMessage` | ✅ | | | |
| `ThinkProcessDocument` (MongoDB) | | ✅ | | |
| `ThinkProcessRepository` | | ✅ | | |
| DTO ↔ document mapper | | ✅ | | |
| `LlmFactory` | | ✅ | | |
| Credential cascade | | ✅ | | |
| Quota service | | ✅ | | |
| Token tracking | | ✅ | | |
| `ThinkEngineRegistry` + think-process lifecycle | | | ✅ | |
| Tree planner / executor | | | ✅ | |
| WebSocket server | | | ✅ | |
| REST controller | | | ✅ | |
| Lane serializer | | | ✅ | |
| WebSocket client | | | | ✅ |
| CLI commands | | | | ✅ |
| Local tool execution | | | | ✅ |

---

## 6. Changes compared to the original planning

| Aspect | Originally | Now (start) | Later |
|--------|-------------|----------------|--------|
| CLI language | TypeScript / Node.js | **Java** | stays Java |
| CLI framework | Ink / Readline | **Picocli** (or Spring Shell) | Picocli + JLine |
| Client SDK | TypeScript `@vance/sdk` | **vance-api (Java)** | `@vance/api` (generated from Java) |
| Build system clients | npm / pnpm monorepo | **Maven** (part of the brain build) | npm for TypeScript clients |
| Local tools | Node.js APIs | **Java ProcessBuilder, NIO** | same |
| WebSocket client | TypeScript ws lib | **Java-WebSocket or Spring WebSocketClient** | TypeScript for other clients |
| Number of language stacks | 2 (Java + TypeScript) | **1 (Java)** | 2 when desktop/mobile come |
| TS types | written manually | — | **generated from vance-api** |
| Server shared | not planned | **vance-shared** | grows with the server architecture |

### What does NOT change

- The brain stays Java / Spring Boot
- The WebSocket protocol stays identical (JSON messages)
- The REST API stays identical
- The MongoDB schema stays identical
- All spec documents on brain internals stay valid
- The client protocol in [client-protocol-extensibility](client-protocol-extensibility.md) stays the reference

---

## 7. Effect on the project plan

### Phase 1 preparatory work

- [ ] Maven parent POM with four modules
- [ ] Create the `vance-api` module with the first DTOs and protocol classes
- [ ] Create the `vance-shared` module with MongoDB document models and repos
- [ ] Use API DTOs for REST responses and WebSocket messages from the start
- [ ] Clear separation: DTO (api) ≠ document (shared) from day 1

### New phase 5 (replaces the TypeScript phase)

**Phase 5: Java CLI client (weeks 12–14)**

- [ ] Create the `vance-cli` Maven module
- [ ] Picocli setup with a command structure
- [ ] WebSocket client (Java-WebSocket or Spring WebSocketClient)
- [ ] Handshake + session management (protocol classes from vance-api)
- [ ] Commands: `vance connect`, `vance engines`, `vance continue`, `vance tasks`
- [ ] Think-process control: start, pause, continue, stop
- [ ] Task list as text output (projected task list)
- [ ] Local tool execution: shell via ProcessBuilder, filesystem via NIO
- [ ] Tool registry: register local tools at the handshake
- [ ] Streaming: show LLM output live in the terminal
- [ ] Configuration file: `~/.vancetope/config.yaml` (brain URL, auth)
- [ ] First end-to-end: CLI → brain → LLM → result → local task → back

---

## 8. CLI command overview

```
vance connect [--url URL] [--token TOKEN]
vance disconnect

vance projects list
vance projects create <name>
vance projects switch <id>

vance engines list
vance engines start <goal> [--workflow <id>]
vance engines continue [<id>]
vance engines pause [<id>]
vance engines stop [<id>]
vance engines status [<id>]

vance tasks list [--engine <id>]
vance tasks show <id>
vance tasks approve <id>
vance tasks reject <id>
vance tasks rerun <id>

vance memory add <title> [--tags tag1,tag2] [--file path]
vance memory search <query> [--tags tag1,tag2]
vance memory list [--folder path] [--tags tag1,tag2]

vance chat <message>
vance steer <thinkProcessId> <message>

vance config set <key> <value>
vance config show

vance workflows list
vance workflows run <id> [--input key=value ...]

```

Interactive mode (REPL) via `vance shell` — comes in v1.1.

---

## 9. Migration to TypeScript clients

When desktop, mobile or web UI are built:

1. **Set up TypeScript generation:** a Maven plugin or build step that produces a `@vance/api` npm package from `vance-api`
2. **TypeScript client SDK** (`@vance/sdk`) is built — uses the generated types from `@vance/api`
3. The Java CLI stays — it is not replaced but complemented
4. Protocol changes are made in `vance-api` (Java) → TypeScript is regenerated → no manual sync

```
vance-api (Java, source of truth)
    │
    ├──→ vance-cli (Java, direct import)
    │
    └──→ @vance/api (TypeScript, generated)
              │
              ├──→ @vance/sdk (TypeScript client SDK)
              │       ├──→ Desktop (Electron + React)
              │       ├──→ Mobile (React Native / PWA)
              │       └──→ Web UI (React SPA)
              │
              └──→ @vance/ui (shared React components)
```

---

## 10. Summary

```
Four modules, clear responsibilities:

vance-api          The contract. Goes over the wire. Becomes TypeScript.
vance-shared       Server-internal. DB models, LLM, credentials, repos.
vance-brain         The brain. Orchestration, API endpoints, autonomous operation.
vance-cli          The client. Knows only the contract. Speaks WebSocket.
```

```
Now:
  vance-api ←── vance-shared ←── vance-brain (brain)
  vance-api ←── vance-cli (Java CLI)
  One stack. One build. Faster to the first end-to-end.

Later:
  vance-api ──→ @vance/api (generated) ──→ TypeScript clients
  Java stays the source of truth. TypeScript follows automatically.
```

---

*See also: [vision](vision.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [client-protocol-extensibility](client-protocol-extensibility.md) | [llm-resource-management](llm-resource-management.md)*
