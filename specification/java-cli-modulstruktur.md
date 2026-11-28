# Vancetope — Java CLI Client & Modulstruktur

> Der CLI-Client wird in Java entwickelt. Ein Sprach-Stack, ein Build-System, schnellerer Weg zum ersten End-to-End.
> Status: Modul-Gerüst implementiert, Tech-Stack festgezurrt

---

## 1. Motivation

Die ursprüngliche Architektur sieht einen TypeScript Client SDK vor, auf dem alle Clients (CLI, Desktop, Mobile) aufbauen. Das bedeutet zwei Sprach-Stacks (Java + TypeScript) ab Tag 1.

Für den **Startphase** ist das unnötig komplex:

- Der Brain ist Java/Spring Boot 4 — das Tooling, die Erfahrung, das Build-System ist da
- Ein Java-CLI kann sofort auf den Java-API-Contract zugreifen (`vance-api` als gemeinsames Modul)
- Kein zweites Build-System (npm/pnpm), keine zweite Toolchain
- Spring Shell oder Picocli sind ausgereifte CLI-Frameworks
- Die WebSocket-Client-Seite in Java ist trivial (`Java-WebSocket` oder JDK `HttpClient.newWebSocketBuilder`)
- Erster End-to-End-Flow schneller erreichbar

Der TypeScript-Stack (Desktop, Mobile, Web UI) kommt **später**, wenn der Brain stabil ist und das Client-Protokoll erprobt wurde. Die TypeScript-Typen werden dann **aus den Java-Klassen generiert**, nicht manuell geschrieben.

---

## 1.5 Tech-Stack (verbindlich)

Dieser Abschnitt ist die verbindliche Tech-Stack-Quelle für `specification/` — Spring-Boot-Version, LLM-Framework und Build-Layout werden hier festgelegt. Die **Versionsnummern** unten sind ein Abbild von `repos/vance/server/pom.xml` (Stand 2026-09-03); driftet eine, gilt das POM und die Zeile hier wird nachgezogen.

| Komponente | Wahl | Begründung |
|-----------|------|-----------|
| Java | 25 | LTS, Virtual Threads |
| Build | Maven Multi-Module | Ein Build-System für den ganzen Stack |
| Framework | Spring Boot 4.1.1 | aktuelles GA, Java-25-kompatibel |
| LLM | langchain4j 1.19.0 | GA, gepflegt, passt in den blockenden Stack |
| Orchestrierung | langgraph4j 1.8.24 | State-Machine-Graphen für Think-Process-Lifecycle |
| Persistenz | Spring Data MongoDB (**sync**, nicht reactive) + `MongoTemplate` für atomare Ops — Runtime-Ziel **MongoDB 7.0** | Einfachere DX, Virtual Threads liefern Skalierung |
| Web | Spring MVC (`spring-boot-starter-web`) + `spring-boot-starter-websocket` | **nicht** WebFlux — Reactive-Stack wird bewusst nicht eingeführt |
| Nebenläufigkeit | Virtual Threads (`spring.threads.virtual.enabled=true`) | ersetzt Reactive als Skalierungs-Mechanismus |
| Boilerplate | Lombok 1.18.46 | |
| Null-Safety | JSpecify 1.0.1 | `@NullMarked` pro Package (Default: non-null), `@Nullable` wo nötig |
| Tests | JUnit 5, Mockito, AssertJ | |
| CLI-Framework | Picocli 4.7.7 | leichtgewichtig, kein Spring-Boot-Start im CLI |
| Utility | Apache Commons Lang3 | `StringUtils.isBlank(...)` etc. |

**Nicht verwendet** (explizite Entscheidungen):

- Spring AI — ersetzt durch langchain4j/langgraph4j
- `spring-boot-starter-data-mongodb-reactive` — sync-Variante ist gewählt
- `spring-boot-starter-webflux` — MVC-Variante ist gewählt
- Reactor (`Mono`, `Flux`) — keine reactive Streams im Codebase

Für die Begründung zum Verzicht auf den Reactive-Stack siehe Diskussion in `CLAUDE.md` im Workbench-Root.

**MongoDB-Runtime-Ziel: 7.0** (`docker-compose.yaml` und die Tests nutzen `mongo:7.0`).

## 2. Vier Java-Module

Das Projekt wird als Maven Multi-Module aufgebaut:

```
vance/
  ├── pom.xml                      (Parent POM)
  ├── vance-api/                   (API-Contract: DTOs, Protokoll, Enums)
  │     └── pom.xml
  ├── vance-shared/                (Server-Shared: DB-Modelle, LLM, Services)
  │     └── pom.xml
  ├── vance-brain/                  (Brain Server)
  │     └── pom.xml
  └── vance-cli/                   (CLI Client)
        └── pom.xml
```

### Namenskonvention

Im Java-Stack ist effektiv alles „Server-Seite" — der Brain, die Libs, sogar der CLI läuft als Java-Prozess. Trotzdem bleiben alle Module beim `vance-`Prefix. Die Unterscheidung zwischen Server-intern und Client ergibt sich aus den Dependencies: `vance-cli` hängt nur von `vance-api` ab und hat keinen Zugriff auf `vance-shared` oder `vance-brain`. Ein separater Client-Prefix (z.B. `jd-`) würde die Benennung fragmentieren ohne echten Informationsgewinn — die Dependency-Grenze ist die eigentliche Architektur-Aussage, nicht der Modulname.

---

### 2.1 vance-api — Der Contract

**Der Vertrag zwischen Client und Server.** Alles was über die Leitung geht — und NUR das. Keine Spring-Abhängigkeit, kein Framework, reines Java + Jackson.

Aus diesem Modul wird später das **TypeScript SDK generiert** (z.B. via jsonschema2ts, openapi-generator, oder ein eigenes Maven-Plugin das Jackson-Annotationen → TypeScript-Interfaces übersetzt). Deshalb ist die Sauberkeit dieses Moduls kritisch.

Inhalte:

- **API-DTOs:** `ProjectDto`, `ThinkProcessDto`, `TaskNodeDto`, `SessionDto`, `EntityDto`, `RelationDto` — die Objekte die über REST und WebSocket ausgetauscht werden
- **Enums & Konstanten:** Think-Process-Status (`ready`, `running`, `paused`, `blocked`, `done`, `stopped`, `stale`), Task-Typen (`plan`, `extract`, `analyze`, `verify`, `synthesize`, `relate`, `question`), Relation-Typen, Entity-Typen
- **WebSocket-Protokoll:** Message-Klassen für alle Typen (`HandshakeMessage`, `ThinkProcessStartCommand`, `TaskListResponse`, `ToolRequestMessage`, `ToolResultMessage`, etc.)
- **REST-Protokoll:** Request/Response DTOs für alle REST-Endpunkte
- **Serialisierung:** Jackson-Annotationen an allen Klassen
- **Validation:** javax.validation / Jakarta-Annotationen an DTOs
- **Shared Value-Types:** `ThinkProcessId`, `ProjectId`, `SessionId` etc. (typisierte IDs statt rohe Strings)

```xml
<!-- vance-api/pom.xml (tatsächlich implementiert) -->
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

**Regeln für vance-api:**

- ❌ Keine Spring-Dependency
- ❌ Keine MongoDB-Dependency
- ❌ Keine LLM-Dependency
- ❌ Keine Business-Logik
- ❌ Keine internen Server-Klassen
- ✅ Nur DTOs, Enums, Message-Typen, Validation
- ✅ Muss allein compilierbar sein
- ✅ Muss als Input für TypeScript-Generierung dienen können

### 2.2 vance-shared — Server-Shared

**Gemeinsame Server-Infrastruktur** die von `vance-brain` (und späteren Server-Modulen wie Brain Linker, Scheduler, Worker) genutzt wird. Enthält alles was mehrere Server-Komponenten brauchen, aber **nicht über die API nach außen geht**.

Der Name „shared" ist bewusst gewählt: im Java-Stack ist alles Server-seitig — Brain, Shared-Libs, Scheduler, Worker, Linker. Der CLI-Client ist der Sonderfall, der sich über den API-Contract (`vance-api`) ausklinkt. `vance-shared` ist das, was die Server-Komponenten untereinander teilen.

Inhalte:

- **MongoDB-Dokument-Modelle:** `ProjectDocument`, `ThinkProcessDocument`, `TaskNodeDocument`, `EntityDocument` — die persistierten Objekte (mit MongoDB-Annotationen, nicht identisch mit den API-DTOs)
- **Mapper:** DTO ↔ Document Mapping (vance-api DTOs ↔ MongoDB-Dokumente)
- **Repository-Interfaces:** `MongoRepository`-Definitionen (sync), ergänzt um `MongoTemplate` für atomare Ops (`findAndModify`, Optimistic Locking via `@Version`)
- **Gemeinsame Services:** Scope-Resolution, Credential-Kaskade, Quota-Checking, Token-Tracking
- **LLM-Abstraktion:** `LlmFactory`, `ChatModelProvider` auf langchain4j-Basis, Provider-Resolution-Logik
- **Event-System:** Interne Spring Application Events (`EngineStatusChanged`, `TaskCompleted`, `QuotaExceeded`)
- **Security:** Account-Resolution, Permission-Checking, Credential-Encryption/Decryption
- **Konfiguration:** Gemeinsame Spring-Konfiguration, Property-Klassen (`@ConfigurationProperties`)

```xml
<!-- vance-shared/pom.xml (tatsächlich implementiert) -->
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

**Warum ein separates Modul?**

Wenn der Brain wächst, werden Teile in eigene Services ausgelagert (Brain Linker als eigener Prozess, Worker-Nodes, Scheduler). Diese brauchen alle dieselben MongoDB-Modelle, dieselbe Credential-Logik, dieselbe LLM-Factory. Ohne `vance-shared` müsste jeder Service das duplizieren oder direkt von `vance-brain` abhängen — was eine monolithische Kopplung erzeugt.

### 2.3 vance-brain — Der Brain Server

**Der Brain Server.** Spring Boot Applikation mit der Kern-Orchestrierungslogik. Nutzt `vance-shared` für Persistenz und Infrastruktur.

Inhalte:

- **Think-Process Registry & Lifecycle:** Erstellen, pausieren, fortsetzen, stoppen von Think-Processes
- **Task-Baum:** Planung (LLM-generiert), Traversierung, Ausführung, Invalidierung
- **Memory Manager:** Entity-System, RAG-Pipeline, Scope-aware Suche
- **Session Manager:** Session-Lifecycle, Account-Bindung
- **WebSocket Server:** Spring WebSocket (JSR-356 / `WebSocketHandler`), Protokoll-Handling, Streaming per Virtual Thread
- **REST API:** Spring MVC Endpunkte (nutzt vance-api DTOs als Response-Typen)
- **Lane Serializer:** Execution-Queues pro Think-Process
- **Autonomer Betrieb:** Scheduler (`@Scheduled`), Background-Execution auf Virtual-Thread-Executor
- **Spring-Boot-Main-Klasse** (`@SpringBootApplication`) samt `spring-boot-maven-plugin` für das ausführbare Fat-Jar

```xml
<!-- vance-brain/pom.xml (tatsächlich implementiert) -->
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
    <!-- MongoDB, langchain4j etc. kommen transitiv über vance-shared -->
</dependencies>
```

Sobald eine `@SpringBootApplication`-Main-Klasse existiert, kommt der `spring-boot-maven-plugin` in den Build-Block:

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

Aktuell ist er entfernt, weil `repackage` ohne Main-Klasse fehlschlägt.

### 2.4 vance-cli — Der CLI Client

**Der CLI Client.** Eigenständige Java-Applikation. Kennt nur `vance-api` — hat **keinen Zugriff** auf Server-Interna.

Inhalte:

- **WebSocket Client:** Verbindet sich zum Brain, spricht das Protokoll aus `vance-api`
- **Session Handling:** Connect, Resume, Disconnect
- **Kommandos:** Think-Process-Steuerung, Task-Liste, Memory-Operationen, Chat
- **Lokale Tool-Execution:** Shell-Befehle, Filesystem-Zugriff, Git-Operationen
- **Tool-Registry:** Registriert lokale Tools beim Brain via Handshake
- **Output-Rendering:** Task-Bäume als Text, Status-Anzeigen, Streaming-Output
- **Konfiguration:** Brain-URL, Auth-Token, Preferences (`~/.vancetope/config.yaml`)

Zwei Optionen für das CLI-Framework:

| Option | Vorteil | Nachteil |
|--------|---------|----------|
| **Picocli** | Leichtgewichtig, keine Spring-Dependency, schneller Start | Kein REPL out-of-the-box |
| **Spring Shell** | REPL eingebaut, Spring-Ökosystem, Auto-Completion | Spring-Boot-Startup, schwerer |

**Empfehlung:** Picocli für v1. Schneller Start, minimale Dependencies, klare Trennung vom Brain. Interaktiver Modus (REPL) kann mit JLine hinzugefügt werden.

```xml
<!-- vance-cli/pom.xml -->
<dependencies>
    <dependency>
        <groupId>de.mhus.vance</groupId>
        <artifactId>vance-api</artifactId>
    </dependency>
    <!-- KEIN vance-shared! CLI ist ein reiner Client. -->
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

## 3. Dependency-Graph

```
vance-api                    (API-Contract: DTOs, Enums, Protokoll)
    ↑           ↑
    │           │
    │       vance-shared     (DB-Modelle, Repos, LLM, Services)
    │           ↑
    │           │
    │       vance-brain       (Brain Server: Orchestrierung, API-Endpunkte)
    │
vance-cli                   (CLI Client: nur API-Contract, kein Server-Wissen)
```

Die Abhängigkeiten in der Übersicht:

| Modul | Hängt ab von |
|-------|-------------|
| **vance-api** | nichts (nur Jackson, Validation) |
| **vance-shared** | vance-api |
| **vance-brain** | vance-api + vance-shared |
| **vance-cli** | vance-api (nur!) |

Kritische Regel: `vance-cli` darf **niemals** von `vance-shared` oder `vance-brain` abhängen. Der CLI ist ein externer Client — er kennt nur den API-Contract.

---

## 4. TypeScript-Generierung aus vance-api

Das `vance-api` Modul ist so designed, dass TypeScript-Typen **generiert** werden können. Die Java-Klassen sind die Single Source of Truth.

### Generierungs-Strategie

| Ansatz | Wie | Vorteil | Nachteil |
|--------|-----|---------|----------|
| **OpenAPI-Generator** | vance-brain exponiert OpenAPI-Spec → Generator erzeugt TS-Client | Standard-Tooling, REST + Models | WebSocket-Messages nicht abgedeckt |
| **jsonschema2ts** | Jackson-Klassen → JSON-Schema → TypeScript-Interfaces | Alle Klassen, auch WS-Messages | Zwei Schritte, weniger verbreitet |
| **Eigenes Maven-Plugin** | Reflection über vance-api → TypeScript-Output | Volle Kontrolle, ein Schritt | Eigener Code, Wartung |
| **TypeScript-JsonSchema** | JSON-Schema aus Java generieren, ts-json-schema-generator | Bidirektional nutzbar | Zusätzliche Toolchain |

**Empfehlung für v1:** OpenAPI-Generator für REST-DTOs. Für WebSocket-Messages: einfaches Maven-Plugin oder Script das Jackson-annotierte Klassen → TypeScript-Interfaces mappt. Muss nicht sofort perfekt sein — der TypeScript-Stack kommt erst in Phase 6+.

### Was generiert wird

```
vance-api (Java)                    →  @vance/api (TypeScript, generiert)
  ProjectDto.java                   →  ProjectDto.ts (interface)
  ThinkProcessDto.java                    →  ThinkProcessDto.ts (interface)
  EngineStatus.java (enum)          →  EngineStatus.ts (enum / union type)
  HandshakeMessage.java             →  HandshakeMessage.ts (interface)
  ThinkProcessStartCommand.java           →  ThinkProcessStartCommand.ts (interface)
  ...                               →  ...
```

Das generierte `@vance/api` npm-Package wird dann von allen TypeScript-Clients importiert:

```typescript
import { ThinkProcessDto, EngineStatus, HandshakeMessage } from '@vance/api';
```

### Vorteile der Generierung

- **Single Source of Truth:** Protokoll-Änderungen werden in Java gemacht, TypeScript folgt automatisch
- **Keine Drift:** Kein manuelles Synchron-Halten von Java- und TypeScript-Typen
- **Contract-First:** Der API-Contract ist explizit in einem Modul isoliert, nicht über den Code verstreut

---

## 5. Abgrenzung: Was gehört wohin?

| Klasse/Konzept | vance-api | vance-shared | vance-brain | vance-cli |
|---------------|-----------|-------------|------------|-----------|
| `ThinkProcessDto` (API-Response) | ✅ | | | |
| `EngineStatus` (Enum) | ✅ | | | |
| `HandshakeMessage` | ✅ | | | |
| `ThinkProcessDocument` (MongoDB) | | ✅ | | |
| `ThinkProcessRepository` | | ✅ | | |
| DTO ↔ Document Mapper | | ✅ | | |
| `LlmFactory` | | ✅ | | |
| Credential-Kaskade | | ✅ | | |
| Quota-Service | | ✅ | | |
| Token-Tracking | | ✅ | | |
| `ThinkEngineRegistry` + Think-Process-Lifecycle | | | ✅ | |
| Tree Planner / Executor | | | ✅ | |
| WebSocket Server | | | ✅ | |
| REST Controller | | | ✅ | |
| Lane Serializer | | | ✅ | |
| WebSocket Client | | | | ✅ |
| CLI Kommandos | | | | ✅ |
| Lokale Tool-Execution | | | | ✅ |

---

## 6. Änderungen gegenüber der ursprünglichen Planung

| Aspekt | Ursprünglich | Jetzt (Start) | Später |
|--------|-------------|----------------|--------|
| CLI-Sprache | TypeScript / Node.js | **Java** | bleibt Java |
| CLI-Framework | Ink / Readline | **Picocli** (oder Spring Shell) | Picocli + JLine |
| Client SDK | TypeScript `@vance/sdk` | **vance-api (Java)** | `@vance/api` (generiert aus Java) |
| Build-System Clients | npm / pnpm monorepo | **Maven** (Teil des Brain-Builds) | npm für TypeScript-Clients |
| Lokale Tools | Node.js APIs | **Java ProcessBuilder, NIO** | gleich |
| WebSocket Client | TypeScript ws-Lib | **Java-WebSocket oder Spring WebSocketClient** | TypeScript für andere Clients |
| Anzahl Sprach-Stacks | 2 (Java + TypeScript) | **1 (Java)** | 2 wenn Desktop/Mobile kommen |
| TS-Typen | manuell geschrieben | — | **generiert aus vance-api** |
| Server-Shared | nicht vorgesehen | **vance-shared** | wächst mit Server-Architektur |

### Was sich NICHT ändert

- Brain bleibt Java / Spring Boot
- WebSocket-Protokoll bleibt identisch (JSON Messages)
- REST API bleibt identisch
- MongoDB Schema bleibt identisch
- Alle Spec-Dokumente zu Brain-Interna bleiben gültig
- Das Client-Protokoll in [client-protokoll-erweiterbarkeit](public/client-protokoll-erweiterbarkeit.md) bleibt die Referenz

---

## 7. Auswirkung auf den Projektplan

### Phase 1 Vorarbeit

- [ ] Maven Parent POM mit vier Modulen
- [ ] `vance-api` Modul anlegen mit ersten DTOs und Protokoll-Klassen
- [ ] `vance-shared` Modul anlegen mit MongoDB-Dokumentmodellen und Repos
- [ ] API-DTOs von Anfang an für REST-Responses und WebSocket-Messages nutzen
- [ ] Klare Trennung: DTO (api) ≠ Document (shared) von Tag 1

### Neue Phase 5 (ersetzt die TypeScript-Phase)

**Phase 5: Java CLI Client (Woche 12–14)**

- [ ] `vance-cli` Maven-Modul anlegen
- [ ] Picocli Setup mit Kommando-Struktur
- [ ] WebSocket-Client (Java-WebSocket oder Spring WebSocketClient)
- [ ] Handshake + Session-Management (Protokoll-Klassen aus vance-api)
- [ ] Kommandos: `vance connect`, `vance engines`, `vance continue`, `vance tasks`
- [ ] Think-Process-Steuerung: Start, Pause, Continue, Stop
- [ ] Task-Liste als Text-Output (projizierte Taskliste)
- [ ] Lokale Tool-Execution: Shell via ProcessBuilder, Filesystem via NIO
- [ ] Tool-Registry: lokale Tools beim Handshake registrieren
- [ ] Streaming: LLM-Output live im Terminal anzeigen
- [ ] Konfigurationsdatei: `~/.vancetope/config.yaml` (Brain-URL, Auth)
- [ ] Erster End-to-End: CLI → Brain → LLM → Ergebnis → lokaler Task → zurück

---

## 8. CLI Kommando-Übersicht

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

Interaktiver Modus (REPL) via `vance shell` — kommt in v1.1.

---

## 9. Migration zu TypeScript-Clients

Wenn Desktop, Mobile oder Web UI gebaut werden:

1. **TypeScript-Generierung einrichten:** Maven-Plugin oder Build-Step der aus `vance-api` ein `@vance/api` npm-Package erzeugt
2. **TypeScript Client SDK** (`@vance/sdk`) wird gebaut — nutzt die generierten Typen aus `@vance/api`
3. Der Java-CLI bleibt bestehen — er wird nicht ersetzt, sondern ergänzt
4. Protokoll-Änderungen werden in `vance-api` (Java) gemacht → TypeScript wird regeneriert → kein manuelles Sync

```
vance-api (Java, Source of Truth)
    │
    ├──→ vance-cli (Java, direkter Import)
    │
    └──→ @vance/api (TypeScript, generiert)
              │
              ├──→ @vance/sdk (TypeScript Client SDK)
              │       ├──→ Desktop (Electron + React)
              │       ├──→ Mobile (React Native / PWA)
              │       └──→ Web UI (React SPA)
              │
              └──→ @vance/ui (Shared React-Komponenten)
```

---

## 10. Zusammenfassung

```
Vier Module, klare Verantwortungen:

vance-api          Der Contract. Geht über die Leitung. Wird zu TypeScript.
vance-shared       Server-intern. DB-Modelle, LLM, Credentials, Repos.
vance-brain         Der Brain. Orchestrierung, API-Endpunkte, autonomer Betrieb.
vance-cli          Der Client. Kennt nur den Contract. Spricht WebSocket.
```

```
Jetzt:
  vance-api ←── vance-shared ←── vance-brain (Brain)
  vance-api ←── vance-cli (Java CLI)
  Ein Stack. Ein Build. Schneller zum ersten End-to-End.

Später:
  vance-api ──→ @vance/api (generiert) ──→ TypeScript-Clients
  Java bleibt Source of Truth. TypeScript folgt automatisch.
```

---

*Siehe auch: [vision](public/vision.md) | [architektur-scopes-clients](public/architektur-scopes-clients.md) | [client-protokoll-erweiterbarkeit](public/client-protokoll-erweiterbarkeit.md) | [llm-resource-management](public/llm-resource-management.md)*
