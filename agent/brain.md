# Regeln — Server Side (`vancepire-brain`, `vancepire-shared`, Addons)

> Gilt bei jeder Arbeit an Server-Code. Java-Konventionen (Null-Safety,
> Property-Namen) in `agent/java.md`, Bauen/Testen in
> `agent/build-test.md`.
>
> Geteilte Regeldatei: von `CLAUDE.md` und `AGENT.md` referenziert.

## Architektur-Konventionen

### Inbound / Outbound / Business

- **Inbound:** REST-Controller und WebSocket-Handler. Validieren Parameter, mappen DTO → Service-Aufruf, geben Ergebnis als DTO zurück. **Keine Business-Logik.**
- **Outbound:** JPA/MongoDB-Repositories, externe REST-Clients, LLM-Clients. Werden ausschließlich von Services aufgerufen.
- **Business:** Services. Hier liegt die Domänenlogik.
- **Outbound-REST zu Fremdsystemen** läuft immer über einen dedizierten `*Client`-Service — nur er darf mit der Remote-API sprechen.

### Datenhoheit

Services haben die Datenhoheit über ihre Entities.

- Zugriff auf Daten **IMMER** über den zuständigen Service, **NIEMALS** direkt auf MongoDB Collections (`MongoTemplate`) oder Repositories anderer Services.
- Wenn Service A Daten von Entities eines anderen Services B braucht: Methode in Service B aufrufen, nicht direkt auf `BRepository`.
- Beispiel: `ThinkProcessService` hat Datenhoheit über `ThinkProcessDocument` → andere Services rufen `thinkProcessService.findBySession(...)` auf, nicht direkt `MongoTemplate.find(...)` oder `ThinkProcessRepository` aus einem Fremd-Service.

**Ausnahmen — bewusst, benannt, eng:**

Es gibt eine Ausnahme: `TrillianHubSweeper` räumt den Hub eines Trillian auf, wenn dessen Control-Session endet.

Eine neue Ausnahme gehört hierher, mit Grund. „Ist einfacher" ist keiner.

### Atomare Operationen

Für Operationen, die Repositories nicht atomar abbilden (z.B. Lane-Serialisierung, Status-Transitionen, Counter-Updates), `MongoTemplate`/`ReactiveMongoTemplate` mit `findAndModify`, `updateFirst` + Optimistic Locking, oder `@Version` nutzen. Diese Operationen gehören in den jeweiligen Service (Datenhoheit), nicht in den Controller.

### MongoDB-Version (Runtime-Ziel 7.0)

Ziel ist **MongoDB 7.0** (`docker-compose.yaml`, Testcontainers `mongo:7.0` in `qa/ai-test`). Persistenz-Code darf
Features bis einschließlich 7.0 nutzen. Stack-Referenz: `specification/java-cli-modulstruktur.md` §1.5.

### DTOs vs. Documents

- `vancepire-api`: `*Dto` Klassen — serialisiertes JSON über REST/WebSocket
- `vancepire-shared`: `*Document` Klassen — persistierte MongoDB-Objekte mit `@Document`, `@Id`, `@Field`
- Mapper (in `vancepire-shared`) übersetzen zwischen beiden. Niemals `*Document` über die API raus geben, niemals `*Dto` direkt persistieren.

### Entity-Parameter Konvention

- `id`: MongoDB-ObjectId, ausschließlich für die Persistenz. In der Anwendungslogik nicht zur Identifikation nutzen.
- `name`: technischer, eindeutiger Name innerhalb eines Scopes (z.B. Projekt, Session) — das ist der fachliche Schlüssel
- `title`: Display-Name, nicht eindeutig, für UI
- Felder mit Suffix `Id` (`projectId`, `engineId`, `sessionId`): verweisen auf das `name`-Feld (nicht die Mongo-`id`) eines anderen Entities — eindeutig im adressierbaren Scope

### Metriken (Micrometer)

Es gibt einen zentralen `MetricService` in `vancepire-shared` (`de.mhus.vance.shared.metric.MetricService`), der Counter, Timer, DistributionSummary und Gauge über einen Spring-injizierten `MeterRegistry` registriert und cached.

- **Einbau:** jede Hot-Path-Stelle in Services (Spawn, Trigger, Lifecycle-Terminierung, externe Calls) bekommt einen Counter und ggf. Timer — kein `@Counted`/`@Timed` AOP, sondern explizit über `metricService.counter(...)` / `.timer(...)`.
- **Naming-Konvention:** `vance.<bereich>.<thing>` (alle lowercase, `.`-getrennt). Beispiele: `vance.llm.calls`, `vance.memory.compaction`, `vance.events.triggers`, `vance.magrathea.workflow.starts`, `vance.scheduler.fires`.
- **Tags:** Low-Cardinality. Erlaubt sind enumerierbare Werte (`outcome`, `status`, `mode`, `model`, Engine-Name, Recipe-Name). **Niemals** `tenantId`/`projectId`/`sessionId`/Mongo-IDs/User-IDs als Tag — das ist die klassische Prometheus-Kardinalitätsexplosion. Brauchst du Mandantendimension: globaler Common-Tag via `MeterRegistryCustomizer` für die ganze Brain-Instanz.
- **Outcome-Pattern:** Für Counter, die Erfolg + verschiedene Fehlerklassen zählen sollen, ein `outcome`-Tag mit fixem Wortschatz (z.B. `success`, `unauthorized`, `not_found`, `disabled`, `spawn_failed`). Lieber ein Counter mit Outcome-Tag als drei separate Counter-Namen.
- **Scrape-Endpoint:** `/actuator/prometheus` (Spring-Boot-Actuator). Kein eigenes REST-Surface für Metriken.
- **UI-Zahlen vs. Metriken:** Micrometer ist für Prometheus/Grafana. Wenn die Web-UI Counter/Verlauf zeigen soll, separat aggregieren (`event_log`, `magrathea_journal`) — Micrometer-Daten sind nicht über die Brain-API abfragbar.

### Think-Process / Scope Besonderheiten

- **Scope-Hierarchie:** Tenant → Projekt-Gruppe → Projekt → Session → Think-Process. In v1 nur Projekt → Session → Think-Process, aber `tenantId` überall als Feld vorsehen. Siehe `specification/public/architektur-scopes-clients.md` §1.
- **Begriffe:** **Think Engine** = Algorithmus (Klasse, in der Registry). **Think Process** = laufende Instanz, persistiert als `ThinkProcessDocument`, Owner ist die Session. Details: `specification/public/think-engines.md`.
- **Lane-Serialisierung:** eine Execution-Queue pro Think-Process, eine pro Projekt. Verhindert parallele Lifecycle-Aufrufe desselben Processes. Implementierung in `vancepire-brain` (Orchestrierung).
- **Think-Process-Status:** `ThinkProcessStatus` (Enum in `vancepire-api`) = `INIT`, `RUNNING`, `IDLE`, `BLOCKED`, `PAUSED`, `SUSPENDED`, `CLOSED`. Ein `CLOSED`-Process trägt zusätzlich einen **`CloseReason`** (`DONE`, `INCOMPLETE`, `STOPPED`, `STALE`, `ARCHIVED`, `USER_DELETE`, `ABANDONED`, `AUTO_CLOSE`) — das ist der Terminierungsgrund, kein Status. (Terminale Transition immer über `closeProcess(id, reason)`; `updateStatus` verbietet `CLOSED`.)
- **Suspend-Kaskade:** Session suspended ⇒ alle ihre Think-Processes suspended. Pauschal, keine Tool-Kategorie-Differenzierung.
- **Memory-Kaskade:** RAG-Queries filtern entlang der Scope-Kaskade mit Gewichtung. Nie seitlich (Process zu Process, Session zu Session) — nur über die gemeinsame Elternebene.
- **Pending-Queue + ProcessEvent:** jeder Process hat eine persistente Inbox (`pendingMessages` auf `ThinkProcessDocument`). Inbound (User-Input, Sibling-`ProcessEvent`, Tool-Result, External-Command) wird atomar angehängt; im Lane-Turn called Engine `context.drainPending()`. Terminale Status-Übergänge eines Child-Process emittiert `ParentNotificationListener` automatisch als `ProcessEvent` an die Parent-Inbox. Auto-Wakeup hält den Drain in einer Schleife, bis die Queue leer ist.

## Recipes — User-Facing Worker-Configuration

**Engine vs. Recipe** ist die Zwei-Schichten-Architektur, mit der Vance ohne Engine-Wildwuchs skaliert. Engines sind wenige (3-5 strukturell unterschiedliche Algorithmen — `arthur`, `ford`, später `deep-think`). Recipes sind viele (10-100 benannte Konfigurationsbündel: Engine + Default-Params + Prompt-Prefix + Tool-Anpassungen). Die LLM-API spawnt per Recipe-Name (`process_create(recipe="analyze", …)`); welche Engine darunter liegt, entscheidet das Recipe.

**Source of Truth:** ein YAML pro Recipe, bundled unter `server/vancepire-brain/src/main/resources/vance-defaults/_vance/recipes/<name>.yaml`. Drei Konventions-Recipes (`default`, `arthur`, `ford`) tragen die Engine-Default-Prompts und Validator-Templates — im Source-Code stehen nur einzeilige Fallbacks. Recipes werden **nicht** beim Boot in eine Registry geladen, sondern **lazy pro Name** über den Document-Cascade aufgelöst (`RecipeLoader.load` → `DocumentService.lookupCascade` auf `_vance/recipes/<name>.yaml`, Cascade Project → `_tenant` → Bundled-Classpath, erstes-Treffer-gewinnt). Ein defektes Recipe schlägt beim ersten Zugriff mit `RecipeParseException` fehl (nicht beim Boot). Tenant-/Project-Overrides sind Documents am selben Pfad (kein dedizierter `recipes`-Collection).

**Model-Aliase:** `params.model` referenziert Aliase wie `default:fast`, `default:analyze`. `AiModelResolver` löst über die Cascade `<provider>:<model>`-direct → `ai.alias.<namespace>.<key>`-Setting → Fallback auf `ai.default.provider:ai.default.model`. Tenants konfigurieren Modell-Bindings per Settings, nicht per Recipe-Edit. Modell-Tier (`SMALL`/`LARGE` aus `ai-models.yaml`) wird als `tier`-Variable in den Pebble-Render-Kontext gelegt — siehe Prompt-Templating unten.

**Modell-Metadaten — Per-Modell-Documents in zwei Pfaden:** Jedes Modell ist ein eigenes Document; der Katalog kennt zwei parallele Pfad-Prefixe pro Scope: `_vance/model/<instance>/<slug>.yaml` (Operator-managed, "manual" — Pricing, Capabilities, custom Overrides) und `_vance/model-auto/<instance>/<slug>.yaml` (`ModelDiscoveryService`-managed, "auto" — Provider-Listing-Output). Cascade pro `(provider, model)`: **project-manual → project-auto → _tenant-manual → _tenant-auto → _vance-manual → _vance-auto → Bundled** (innermost wins; manual schlägt auto am selben Scope). Bundled liegt unter `server/vancepire-brain/src/main/resources/vance-defaults/_vance/model/<instance>/<slug>.yaml`. Merge ist *deep, per Feld*; Listen (`capabilities`) werden als Ganzes ersetzt. `ModelCatalog` cached den vollständig gemergten Katalog als immutable `Snapshot` im RAM und refreshed alle 30 Minuten plus on-demand über `POST /brain/{tenant}/admin/ai-models/refresh` (Profile→Aktionen "Refresh AI Model Catalog") — **atomic-swap**: neuer Snapshot vollständig aufbauen, dann Volatile-Write auf den Cache-Pointer; keine Document-Change-Events. Bundled-Layer wird beim ersten Boot durch `ModelCatalogBootstrapper` in den `_vance`-Tenant gespiegelt. `AiChatOptions` trägt `tenantId`/`projectId`; `EngineChatFactory` füllt das aus dem Process, sodass auch Provider-seitige Capability-Lookups die scope-spezifische Sicht bekommen. **Discovery (`ModelDiscoveryService` + `POST /brain/{tenant}/admin/ai-models/discover` + Profile-Button "Discover AI Models")**: jeder `AiModelProvider` exposiert `listAvailableModels(ProviderListingRequest)` (Default `UnsupportedOperationException`, alle 6 Provider implementieren — Anthropic/OpenAI/Gemini/Ollama/OllamaCloud/LM-Studio); der Service walkt pro Tenant alle Projekte, liest non-cascaded `ai.provider.<instance>.{type,apiKey,baseUrl}`, ruft pro Instance das Listing-Endpoint und schreibt eine YAML pro Modell ins **selbe** Projekt (Scope-Symmetrie). Pricing **und `kind`** kommen **nie** aus Auto-Discovery — nur aus dem Manual-Layer (Bundled für bekannte Modelle, Operator-Edit über das Eddie-Manual `_vance/eddie/manuals/ai-model-catalog.md` für neue). Discovery schreibt ausschließlich **Beobachtungen** (Wire-Name, Context-Window), niemals **Klassifikationen** — der Auto-Layer liegt über dem Bundled-Layer, ein behauptetes `kind: chat` würde also ein korrektes gebundeltes `kind: image` überschreiben (`DiscoveredModelInfo` hat deshalb kein `kind`-Feld). **Provider-Credentials** (`apiKey`/`baseUrl`) leben in Settings (`ai.provider.<instance>.*`); das **`_provider.yaml`-Sidecar** trägt die Endpunkt-Fakten (`displayName`/`wireType`/`authType`/`maxTools`) — `ModelCatalog` lädt es (`PROVIDER_FILE`) neben den Per-Modell-Documents in die providers-Map (Bundled unter `.../model/<instance>/_provider.yaml`). **`wireType` ist bindend, nicht dekorativ:** `AiModelResolver` erkennt einen freien Instanznamen als Provider-Instanz über `ai.provider.<instance>.type` **oder** über das `wireType` des Sidecars (Setting gewinnt = Tenant-Override schlägt mitgelieferten Default); `ModelDiscoveryService` liest dieselbe Reihenfolge, sonst chattet der Resolver mit einer Instanz, deren „Discover"-Knopf stumm nichts tut. Grund: wer ein Modell-Verzeichnis anlegt, hat das Protokoll bereits genannt — die Wiederholung als Setting war der Schritt, der ausblieb, und der Fehlschlag landete im Alias-Zweig („alias not configured", nennt weder Key noch Verzeichnis). Mitgeliefert als Beispiel: `_vance/model/cortecs/_provider.yaml` (`wireType: openai`; kuratierte Modell-Documents der QA-Workhorses — umgezogen aus `model/openai/`, als die `openai`-Instanz noch auf Cortecs zeigte — der Rest des Katalogs kommt aus Discovery). **Credentials pro Instanz = ein Setting-Form pro Instanz** (`_vance/setting_forms/llm-provider-<instance>.yaml`, bundled für anthropic/openai/openai-experimental/gemini/ollama/lmstudio/cortecs): `bindsTo.key` ist ein fester String, ein geteiltes Formular kann also nur *eine* Instanz adressieren — solange die Keys in `llm-setup.yaml` standen, war ein zweiter OpenAI-Wire-Endpunkt über die UI nicht konfigurierbar. `llm-setup.yaml` behält Aliase, Default-Paar, Embeddings, Tracing.

**Prompt-Templating:** `promptPrefix` (und `profileBlock.promptPrefixAppend`, plus die Engine-Default-Markdowns unter `prompts/<engine>-prompt.md`) sind **Pebble-Templates**. Pro Turn rendert `PromptTemplateRenderer` mit `tier`/`model`/`provider`/`mode`/`profile`/`recipe`/`engine`/`lang`/`params`. Tier-/Modell-Varianten leben **innerhalb** des Templates (`{% if tier == "small" %}…{% else %}…{% endif %}`); kein separates `promptPrefixSmall`-Feld mehr. Es steht die **volle Pebble-Grammatik** zur Verfügung (inkl. `{% for %}`, Filter, `{% if x is matching("regex") %}`, `{% raw %}`); Template-Bodies sind untrusted (DB-Dokumente), daher ist die Sicherheitsgrenze **kein Syntax-Subset, sondern ein deny-all `MethodAccessValidator`** (`DenyMethodAccessValidator`) — aus Templates lässt sich keine Methode/Reflection aufrufen (`{{ x.getClass()… }}` scheitert fail-closed), Map-/Listen-/Filter-Zugriff bleibt frei. Compile-Validation ist **Syntax-only** beim Recipe-Load und in Slartibartfasts `ValidatingPhase`; die Sicherheitsprüfung greift zur Render-Zeit. Details: `specification/public/recipes.md` §5.2, `planning/archive/prompt-template-migration.md`.

**Zentraler Spawn-Pfad:** `RecipeResolver.applyDefaulting(recipe, engine, callerParams)` wird von **allen** vier Spawn-Pfaden gerufen (`ProcessCreateTool`, `ProcessCreateHandler`, `SessionBootstrapHandler`, `SessionChatBootstrapper`). Defaulting-Regel: `recipe` → `engine`-Name als Recipe → `default`-Recipe.

Details: `specification/public/recipes.md`. Alias-Cascade: `specification/public/llm-resource-management.md` §3a.

## WS-Architektur (Live-WS Foundation)

Externer Client-WS ist `/brain/{tenant}/ws` (Multi-Channel-Envelope `LiveEnvelope` mit Channels — `session`, `documents`, `pointers`, `signals` sind v1 produktiv; `notify`/`progress`/`control` reserviert). Cross-Pod-Chat-Streaming läuft über den Pod-zu-Pod-Tunnel `/internal/{tenant}/ws/chat` (Shared-Secret + forwarded Identity). Cross-Pod für `documents`/`pointers`/`signals` läuft über Redis Pub/Sub — ausschließlich in der Cloud-Edition (`vance-ee-redis`); Kern-Code spricht nur `VanceRedisMessagingService` (Pub/Sub, Hashes, Werte mit TTL, atomare Zähler für Quotas), eine Einzelinstanz läuft auf dem In-Process-`LocalMessagingService`. Der Kern hat keinen Redis-Client; WebDAV-Locks und Sidecar-Cache liegen auf denselben TTL-Werten. Property-Struktur: `vance.ws.paths.external` und `vance.ws.paths.internalChat`. Spec: `specification/public/live-ws.md` (Endpoint-Topologie, Envelope, Cross-Pod-Routing), `specification/public/websocket-protokoll.md` (inneres Chat-Frame-Format), `specification/public/documents-channel.md` (Presence + Live-Push + 3-way-Merge + Writer-Identity). Refactor-Historie: `planning/archive/live-ws.md`, `planning/archive/document-presence.md`.

## Invarianten, die an jeder Call-Site gelten

Kurzliste der Regeln, die man beim Schreiben von Server-Code verletzt, ohne
dass ein Test es merkt. Die Begründungen stehen in
den verlinkten Specs.

- **Autorisierung** immer über `PermissionService.enforce(context, resource,
  action)`. Kein `if (isAdmin())`, keine Rollennamen an der Call-Site — was eine
  Rolle darf, steht in der Rollentabelle des Kerns, nicht im Aufrufer. Direkt
  nach Rollen fragen nur die Stellen, die *von* Rollen handeln (Vergabe,
  `/me`, Bootstrap, `mayActAs`). Genau **ein** `PermissionProvider` muss
  existieren (0 oder >1 → Boot-Fail); der Kern bringt den lokalen mit.
- **Dokument-Schreibpfad** ist `DocumentService`, nie eine Collection direkt.
  Nur darüber bleiben Lock (`lockedFor`), Change-Events, Writer-Identity,
  Archivierung und Live-Push intakt.
- **Authored Referenzen** löst `DocumentRefResolver` auf. Der Resolver rechnet
  nur — Cross-Project-Auflösung erteilt **keinen** Zugriff, das Enforcement
  bleibt an der Call-Site.
- **Setting-Typen** nie per `== SettingType.PASSWORD` vergleichen, sondern über
  `encrypted()` / `referenceReadable()` (TS: `isEncryptedSettingType()`). Ein
  Vergleich schließt `HIDDEN` still aus und persistiert im Schreibpfad ein
  Secret im Klartext.
- **Secret-Auflösung**: `SecretResolver.resolve(…)` ist der restriktive Default
  für dynamische Elemente (Skripte, Agenten, Compose); nur Konnektoren nehmen
  `resolveForConnector(…)`. Nie Klartext-Secrets in Logs, State, Outputs oder
  Dokumente.
- **Terminaler Prozess-Status**: `CLOSED` trägt immer einen `CloseReason` und
  wird ausschließlich über `closeProcess(id, reason)` erreicht — `updateStatus`
  verbietet `CLOSED`.
- **Lane-Serialisierung** für Prozess- und Projekt-Lifecycle nicht umgehen.
  Inbound gehört atomar in die persistente Pending-Queue und wird im Lane-Turn
  gedrained; ein zweiter Weg in einen laufenden Prozess ist keine Abkürzung,
  sondern eine Race-Condition.
- **Signals** sind flüchtiges Fan-Out. Transienten Zustand („läuft grade")
  nicht als Dokument-Marker persistieren, nur um ihn anzeigen zu können.
- **Kein neuer Wire-Pfad**, wo ein Kanal existiert: kein eigener Socket, kein
  Polling neben `documents`/`pointers`/`signals`.

## Schema-Migrationen

Eine neue Mongo-Migration ist eine benannte `SchemaMigration`-**Klasse** (keine
Bean) plus **eine Zeile** in der Registry `BrainSchemaMigrations.MIGRATIONS`
(liegt in **`vancepire-shared`**, `de.mhus.vance.shared.braindb`):

```java
new Registered("2026-09-03_001", Migrator_2026_09_03_001_Something.class)
```

- ID ist **ISO-Datum + dreistelliger Counter**, damit lexikographisch =
  chronologisch gilt. Registry ist linear.
- Eine Migration bekommt **nur `MongoTemplate`**, keine Services.
- Drittes Argument `runOnBaseline=true` nur für Migrationen, deren Überspringen
  später nicht mehr korrigierbar wäre.
- **Anti-Pattern:** neue Backfills als `@PostConstruct`-Service.

Vor Migrations-Arbeit `specification/schema-migration.md` lesen.
