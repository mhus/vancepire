# Server-Tool-Provider für Vance

> Implementation-Plan für Multi-Tool-Provider auf der `ServerToolDocument`-
> Schicht: ein Document liefert via Pack-Factory mehrere Tools (REST-API
> per OpenAPI/Swagger, MCP-Server, Plugin-Bundles). Hervorgegangen aus
> der Diskussion nach Tool-Schema-Deferral
> (`planning/rejected/tool-schema-deferral.md`) — die Recipe-/Mode-Cascade dort
> referenziert Tools per Name oder Label, weiß aber nichts von ihrer
> Herkunft. Layer: `ServerToolService` / `ToolFactory` /
> `ConfiguredToolSource` / Foot-`ClientToolService`.

## 1. Ziel

`ServerToolDocument` ist heute strikt 1:1 mit einem `Tool` modelliert
(eine Mongo-Zeile → eine Factory.create() → ein Tool). Das blockiert die
zwei wichtigsten externen Anbindungen:

- **REST-APIs**: Eine OpenAPI/Swagger-Spec definiert N Endpunkte. Heute
  müsste man N Documents anlegen — ein Versions-Update der Spec wäre
  manueller Pflegeaufwand statt einem Resync.
- **MCP-Server** (Model-Context-Protocol): Ein Server bietet eine
  dynamische Tool-Liste über `tools/list` an. Liste kann sich zur
  Laufzeit per `notifications/tools/list_changed` ändern.

**Gemeinsamer Nenner:** beides sind **Multi-Tool-Provider** — eine
Konfiguration, viele Tools. REST hat eine statische Spec (parsed at
registration), MCP hat eine lebende Verbindung. Die Cache-/Discovery-
Mechanik (Tool-Schema-Deferral §4) und die Recipe-Mode-Cascade (§14)
arbeiten weiter über Namen + Labels und brauchen kein Wissen über die
Herkunft.

**Ziel:** ServerToolDocument wird zum **Pack-Definition-Container**.
Pack-Factory expandiert ein Document zu `Collection<Tool>`. Sub-Tool-
Namen sind `<pack>__<sub>`-Notation. Per-Sub-Tool-Disable über ein
neues Feld. Recipe-Cascade und Discovery-Block ziehen automatisch durch.

## 2. Status quo

```
ServerToolDocument (Mongo)        ToolFactoryRegistry        ToolDispatcher
{ name, type, parameters, ... }  ─►  factory.create(doc) ──►  Tool ────►  Source
                                    (heute: Tool, singular)               │
                                                                          ▼
                                                                        ContextToolsApi
                                                                        → LLM
```

Heute existiert genau eine ToolFactory: `DocLookupToolFactory`
(`type: doc_lookup`, ein Doc → ein Lookup-Tool, das einen festen
Document-Pfad ausliest). Das bundled `server-tools.yaml` registriert nur
drei `doc_lookup`-Instanzen (Manuals).

**Was nicht existiert:**
- Kein `rest_api`-Type
- Kein `mcp_server`-Type
- Kein Multi-Tool-Provider-Mechanismus
- Keine Sub-Tool-Disable-Möglichkeit
- Keine Pack-Refresh-Lifecycle

`Tool.deferred()` (aus `tool-schema-deferral.md`) und Recipe-Mode-
Cascade (§14 dort) sind **fertig**. Sie funktionieren über Tool-Name +
Labels und werden vom Pack-Refactor nicht angefasst.

## 3. Architektur-Target

### 3.1 ToolFactory liefert eine Collection

Bewusst **kein** paralleles Interface — der 1:1-Fall ist der Sonderfall,
der Multi-Tool-Fall die Regel.

```java
public interface ToolFactory {
    String typeId();
    Map<String, Object> parametersSchema();
    /**
     * Materialisiert das Document zu einem Tool-Pack. Singleton-Packs
     * (z.B. doc_lookup) returnen List.of(theTool). Multi-Tool-Packs
     * (rest_api, mcp_server) returnen die Sub-Tool-Liste mit
     * vollqualifizierten Namen ({@code <packName>__<sub>}).
     */
    Collection<Tool> create(ServerToolDocument document);
}
```

`DocLookupToolFactory.create()` ändert sich zu `return List.of(tool);` —
fertig. Eine Stelle, ein Pfad.

### 3.2 Naming-Konvention

Sub-Tools heißen `<packName>__<localName>` — Doppel-Underscore reserviert,
weil Tool-Namen oft `_` enthalten und ein einzelnes `_` kollidieren würde
(z.B. `kit_install`, `process_create`). Punkt (`jira.create_issue`) wäre
in OpenAI-/Anthropic-Tool-Names zwar erlaubt, aber `__` ist
Provider-agnostisch sicher und visuell klarer.

| Pack-Typ | Pack-Name | Sub-Tool-Name |
|---|---|---|
| `rest_api`, JIRA-Spec | `jira` | `jira__create_issue`, `jira__search_issues` |
| `mcp_server`, Filesystem | `fs` | `fs__read_file`, `fs__write_file` |
| `doc_lookup` (singleton) | `doc_processes` | `doc_processes` (kein Suffix) |

Die Pack-Factory hängt das Prefix beim Bauen dran; Sub-Tools innerhalb
der Factory rechnen mit ihrem lokalen Namen, der außen sichtbare
`Tool.name()` liefert den vollqualifizierten String.

### 3.3 ServerToolDocument-Erweiterung

```java
public class ServerToolDocument {
    // existing fields...
    private String name;          // ← jetzt Pack-Namespace, nicht Tool-Name
    private String type;          // doc_lookup, rest_api, mcp_server, …
    private Map<String, Object> parameters;
    private @Nullable List<String> labels;
    private boolean enabled;
    private boolean primary;

    /**
     * Sub-Tools dieses Packs, die deaktiviert sind. Nur sinnvoll bei
     * Multi-Tool-Packs. Jeder Eintrag matched gegen den lokalen
     * Sub-Namen (ohne {@code <pack>__}-Prefix).
     *
     * <p>Empty / null → alle Sub-Tools aktiv (Default). Ein einzelnes
     * Sub-Tool deaktivieren ändert nichts an der Pack-Konfiguration im
     * cascade — andere Tenants oder das _tenant-Pack bleiben unberührt.
     */
    @Builder.Default
    private @Nullable Set<String> disabledSubTools = new LinkedHashSet<>();

    /**
     * Pack-spezifische Default-Werte für die Sub-Tools. Per-Sub-Tool
     * Override geht über {@code parameters.subToolOverrides[<name>]}
     * — Pack-Factory liest das beim Bauen.
     */
    @Builder.Default
    private boolean defaultDeferred = false;
}
```

Die Felder `name` / `description` / `labels` / `primary` ändern sich
semantisch leicht: sie gelten **fürs Pack** und werden als Default an
jedes Sub-Tool weitergereicht (Pack-Factory mischt mit operationsspezifischen
Werten — z.B. `GET → read-only`, `POST → write+side-effect`).

### 3.4 ServerToolService-Fan-out

```java
public List<Tool> listAll(String tenantId, String projectId) {
    Map<String, Tool> merged = new LinkedHashMap<>();
    for (Tool t : builtInProvider.list()) merged.put(t.name(), t);
    applyLayer(merged, tenantId, VANCE_PROJECT_NAME);
    if (!VANCE_PROJECT_NAME.equals(projectId)) {
        applyLayer(merged, tenantId, projectId);
    }
    return new ArrayList<>(merged.values());
}

private void applyLayer(Map<String, Tool> acc, String tenantId, String projectId) {
    for (ServerToolDocument doc : repository.findByTenantIdAndProjectId(tenantId, projectId)) {
        // Disable: alle Sub-Tools UND der Pack-Name selbst raus
        if (!doc.isEnabled()) {
            acc.keySet().removeIf(name ->
                    name.equals(doc.getName())
                    || name.startsWith(doc.getName() + "__"));
            continue;
        }
        Set<String> subDisabled = doc.getDisabledSubTools() == null
                ? Set.of() : doc.getDisabledSubTools();
        ToolFactory factory = factoryRegistry.find(doc.getType()).orElseThrow(...);
        for (Tool t : factory.create(doc)) {
            String localName = stripPackPrefix(t.name(), doc.getName());
            if (subDisabled.contains(localName)) continue;
            acc.put(t.name(), t);
        }
    }
}

public Optional<Tool> lookup(String tenantId, String projectId, String name) {
    // 1. Exakter Match (1:1-Pack wie doc_lookup, oder Sub-Tool das
    //    zufällig den vollen Pack-Namen trägt).
    // 2. Prefix-Split: name = "<pack>__<sub>" → Pack-Doc finden,
    //    materialisieren, Sub-Tool herauspicken.
    int sep = name.indexOf("__");
    String packName = sep < 0 ? name : name.substring(0, sep);
    Optional<ServerToolDocument> doc = cascadeFindDoc(tenantId, projectId, packName);
    if (doc.isEmpty()) return Optional.empty();
    if (!doc.get().isEnabled()) return Optional.empty();
    if (sep < 0) {
        // Singleton-Pack — dispatcht auf den einzigen Sub-Tool, dessen
        // Name = Pack-Name. Wenn Pack mehrere Tools liefert, ist
        // ein "name == pack ohne Suffix"-Lookup ein Konfig-Fehler.
        Collection<Tool> tools = factoryRegistry.find(doc.get().getType())
                .orElseThrow(...).create(doc.get());
        return tools.stream().filter(t -> t.name().equals(name)).findFirst();
    }
    String localName = name.substring(sep + 2);
    if (doc.get().getDisabledSubTools() != null
            && doc.get().getDisabledSubTools().contains(localName)) {
        return Optional.empty();
    }
    Collection<Tool> tools = factoryRegistry.find(doc.get().getType())
            .orElseThrow(...).create(doc.get());
    return tools.stream().filter(t -> t.name().equals(name)).findFirst();
}
```

**Performance-Sorge:** `factory.create(doc)` läuft pro Tool-Lookup. Bei
einem REST-Pack mit 50 Endpunkten heißt das, dass jeder einzelne
Sub-Tool-Lookup die Spec parsed. **Lösung:** Pack-Cache auf
`ServerToolService`-Ebene, key = `(tenantId, projectId, packName, doc.getUpdatedAt())`,
value = `Collection<Tool>`. Cache-Invalidate bei Doc-Update über
`updatedAt`-Vergleich. Ein einzelner ConcurrentHashMap reicht für v1.

### 3.5 Cascade-Override

`ServerToolDocument`-Cascade ist heute `Project → _tenant → built-in`.
Mit Multi-Tool-Packs gilt:

- **Pack-Override**: Project-Doc mit Name = `jira` ersetzt das
  `_tenant`-`jira`-Pack komplett. Alle Sub-Tools des Pack-Override
  ersetzen alle Sub-Tools der oberen Schicht. Wer in einem Project nur
  einzelne Operationen ändern will, muss sie alle redundant kopieren.
- **Disable-Override**: Project-Doc mit Name = `jira`, `enabled: false`
  schaltet das _tenant-Pack im Project ab — egal ob Project selbst eine
  jira-Definition hat. (Heute schon das Verhalten für 1:1.)
- **Sub-Tool-Disable** ist ein **Within-Pack**-Feature, nicht
  cross-cascade. Wer im Project ein Sub-Tool des _tenant-Packs
  deaktivieren will, ohne das ganze Pack zu duplizieren, schreibt:

  ```yaml
  # project-level shadow
  - name: jira
    type: jira_disable_overlay   # ← neuer Type, der das _tenant-Pack
                                  #   konsultiert und disabledSubTools
                                  #   mergt
    parameters:
      additionalDisabled: ["admin_users"]
  ```

  Das ist **§13.2 (offen)** — v1 kommt ohne aus.

## 4. Pack-Factories

### 4.1 `DocLookupToolFactory` — Migration zu Collection

Trivial:

```java
@Override
public Collection<Tool> create(ServerToolDocument document) {
    Object pathRaw = document.getParameters().get("path");
    if (!(pathRaw instanceof String path) || path.isBlank()) {
        throw new IllegalArgumentException(
                "doc_lookup tool '" + document.getName()
                        + "' is missing required parameter 'path'");
    }
    return List.of(new DocLookupTool(document, path, documentService));
}
```

DocLookupTool.name() bleibt `document.getName()` — Singleton-Pack hat
keinen Sub-Suffix.

### 4.2 `RestApiToolPackFactory` — neu

`type: rest_api`, parameters:

```yaml
- name: jira
  type: rest_api
  description: "JIRA REST API access"
  parameters:
    specUrl: "https://jira.acme.com/openapi.json"   # oder specInline:
    baseUrl: "https://jira.acme.com"
    auth:
      type: bearer                                   # bearer | basic | apiKey | none
      token: "{{secret:jira-api-token}}"             # aufgelöst aus credentials-Service
    # Nur Operationen mit diesem Pattern als Tool exposen.
    include: ["issue.*", "search.*"]                 # Glob auf operationId
    exclude: ["admin_*"]
    # Default-Labels pro HTTP-Methode. Override pro Operation in labelOverrides.
    methodLabels:
      GET:    [read-only]
      POST:   [write, side-effect]
      PUT:    [write, side-effect]
      PATCH:  [write, side-effect]
      DELETE: [write, side-effect]
    labelOverrides:
      issueGetWatchers: [read-only]                  # Override per operationId
    # Wenn die Spec keine sinnvollen Schemas liefert, hier Fallback.
    paramsSchemaOverrides:
      createIssue: {...}
    deferredByDefault: true                          # alle Sub-Tools deferred
    deferredOverrides:                               # Whitelist gegen Default
      createIssue: false
  labels: [external, jira]                            # zusätzlich auf jedes Sub-Tool
  enabled: true
  disabledSubTools: ["adminInternal"]
```

Implementierungs-Skizze:

```java
@Component
@RequiredArgsConstructor
public class RestApiToolPackFactory implements ToolFactory {

    public static final String TYPE_ID = "rest_api";

    private final OpenApiSpecLoader specLoader;     // Wrapper um swagger-parser
    private final HttpClient httpClient;            // JDK HttpClient + per-pack auth
    private final SecretResolver secrets;           // {{secret:...}} → cleartext
    private final RestApiPackCache cache;           // (tenantId, packName, updatedAt) → Collection<Tool>

    @Override
    public Collection<Tool> create(ServerToolDocument doc) {
        return cache.computeIfAbsent(doc, this::buildFresh);
    }

    private Collection<Tool> buildFresh(ServerToolDocument doc) {
        RestApiConfig cfg = RestApiConfig.parse(doc.getParameters());
        OpenApiSpec spec = specLoader.load(cfg.specUrl());
        List<Tool> out = new ArrayList<>();
        for (OpenApiOperation op : spec.operations()) {
            if (!cfg.matchesIncludeExclude(op.operationId())) continue;
            String fullName = doc.getName() + "__" + op.operationId();
            Set<String> labels = mergeLabels(
                    doc.getLabels(),
                    cfg.labelsFor(op),                        // method/override
                    Set.of("rest", "rest:" + doc.getName())); // konventional
            boolean deferred = cfg.deferredFor(op);
            out.add(new RestEndpointTool(
                    fullName, op, cfg, httpClient, secrets,
                    labels, deferred, doc.isPrimary()));
        }
        return List.copyOf(out);
    }
}

final class RestEndpointTool implements Tool {
    @Override public String name()           { return fullName; }
    @Override public String description()    { return op.summary(); }
    @Override public boolean primary()       { return primary; }
    @Override public boolean deferred()      { return deferred; }
    @Override public String searchHint()     { return op.summary(); }   // erste 80 Zeichen
    @Override public Set<String> labels()    { return labels; }
    @Override public Map<String, Object> paramsSchema() { return op.requestSchemaAsObject(); }
    @Override public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        // 1. params gegen op.requestSchema validieren (Schnellfailure)
        // 2. URL bauen (path-params, query-params)
        // 3. Body bauen (für POST/PUT/PATCH)
        // 4. Auth-Header anhängen
        // 5. HTTP-Call ausführen, Status + Body als Map zurückgeben
        ...
    }
}
```

OpenAPI-Library: **Swagger-parser** (`io.swagger.parser.v3:swagger-parser`)
ist die etablierte Wahl, kommt mit Validation, lädt YAML+JSON, kennt
die neueste OpenAPI-Version. Spec-Loader cached die geparsten Specs
intern (URL → spec) mit Etag/Last-Modified-Heuristik.

**Heikle Punkte:**
- **Auth-Token-Lifecycle**: Bearer-Token können ablaufen. v1: nur
  statische Tokens via `{{secret:...}}`. OAuth-Flow ist `§13.4`
  (offen).
- **Streaming-Responses**: REST-APIs mit chunked / SSE / WebSocket sind
  nicht v1 — `invoke()` ist synchron + return-once.
- **Error-Mapping**: HTTP 4xx/5xx werden zu `ToolException` mit
  `{ "status": 4xx, "body": "..." }`. Konventional, kein Pack-Override.
- **Rate-Limits**: Pack-Factory hält per-Doc keinen Counter. Wer Limits
  braucht, baut das auf der nächsten Schicht (z.B. Quota-Service).

### 4.3 `McpToolPackFactory` — neu

`type: mcp_server`, parameters:

```yaml
- name: fs
  type: mcp_server
  description: "Local filesystem access via MCP"
  parameters:
    transport: stdio                               # stdio | ws | http
    # für stdio:
    command: ["npx", "@modelcontextprotocol/server-filesystem", "/tmp/workspace"]
    cwd: "/var/lib/vance/mcp-fs"                   # optional
    env:
      MCP_LOG_LEVEL: "info"
    # für ws/http:
    # url: "ws://localhost:8765/mcp"
    # auth: { type: bearer, token: "{{secret:fs-mcp-token}}" }
    initTimeoutMs: 5000
  labels: [external, mcp]
  enabled: true
```

Implementierungs-Skizze:

```java
@Component
@RequiredArgsConstructor
public class McpToolPackFactory implements ToolFactory {

    public static final String TYPE_ID = "mcp_server";

    private final McpConnectionPool pool;       // hält Verbindungen pro Doc-Identity
    private final McpToolPackCache cache;       // tools-Liste pro Verbindung; bricht bei list_changed

    @Override
    public Collection<Tool> create(ServerToolDocument doc) {
        McpConnection conn = pool.acquire(doc);     // verbindet bei Bedarf, lazy
        List<McpToolMeta> tools = cache.get(conn);  // cached letzte tools/list-Antwort
        List<Tool> out = new ArrayList<>(tools.size());
        for (McpToolMeta m : tools) {
            String fullName = doc.getName() + "__" + m.name();
            out.add(new McpEndpointTool(
                    fullName, m, conn, mergeLabels(doc.getLabels(), m.labels()),
                    deferredByDefault(doc), doc.isPrimary()));
        }
        return List.copyOf(out);
    }
}

final class McpConnection {
    // Hält stdin/stdout zu einem stdio-MCP-Server, oder WS/HTTP-Client
    // für die anderen Transports. JSON-RPC-2.0 Layer auf einer
    // BlockingQueue für Requests. Subscribed auf
    // notifications/tools/list_changed → callback an pack-cache.
}
```

**Lifecycle-Sorgen:**
- **Connection-Pooling**: ein MCP-Server-Doc = ein Connection-Manager.
  Pool-Key = `(tenantId, projectId, packName)`. Doc-Update (via
  `updatedAt`) zwingt Pool zu reconnect (alte Connection schließen, neue
  öffnen, tools-Liste re-fetchen).
- **Process-Lifecycle (stdio)**: Subprocess wird beim ersten
  `tools()`-Lookup gestartet, läuft im Spring-Container-Lifetime, wird
  bei Brain-Shutdown sauber beendet. Tot-Erkennung (Process exit) →
  Auto-Reconnect mit exponential backoff (max 3 retries).
- **Tool-List-Refresh**: `notifications/tools/list_changed` invalidiert
  den Cache; nächster `tools()`-Lookup macht ein frisches `tools/list`.
  Cache-Bruch propagiert über die normale `ContextToolsApi`-Schicht zum
  System-Prompt — das bricht den Anthropic-Cache-Marker einmal.
  **Konsequenz**: MCP-Tools sollten per Default `deferredByDefault: true`
  gesetzt werden, damit der Discovery-Block stabil bleibt (siehe §6).

**Was nicht v1 ist:**
- Tool-Result-Streaming (MCP-`tools/call` mit `progress`-Updates) →
  `§13.5`
- MCP-Resources / Prompts (das andere MCP-Capability) → `§13.6`
- TLS/mutualTLS für ws/http → erst wenn ein Tenant es braucht

### 4.4 Singleton-Sonderfall: Pack-Name = Tool-Name

Bei `doc_lookup` (1:1) heißt das Sub-Tool wie der Pack: kein
`__`-Suffix. `ServerToolService.lookup(name)` muss das erkennen:

```java
if (sep < 0) {
    // Lookup ohne Suffix: kann Singleton-Pack sein, oder ein Sub-Tool
    // das im Pack-Doc nur einen Eintrag hat. Beide Fälle: passe das
    // einzige Sub-Tool aus factory.create().
}
```

Konvention: **Singleton-Pack-Factory liefert genau ein Tool, dessen
`Tool.name()` = `doc.getName()`** (kein Suffix). Multi-Tool-Pack-Factory
liefert immer Sub-Namen mit `__`. Pack-Factory garantiert das selbst,
Service vertraut darauf.

## 5. Foot-Symmetrie

`ClientToolService` (Foot) ist das Spiegelbild von `BuiltInToolSource`
(Brain) — autowired `List<ClientTool>`, ein Bean = ein Tool. Wenn der
User lokal einen MCP-Server laufen hat (z.B. den Filesystem-Server auf
seinem Rechner) und den als Tools an Brain durchreichen will, braucht
Foot dasselbe Pack-Konzept.

### 5.1 ClientToolPackFactory

```java
public interface ClientToolPackFactory {
    String typeId();
    Collection<ClientTool> create(ClientToolPackConfig cfg);
}
```

Konfiguration kommt aus einer foot-side YAML-Datei (`~/.vance/client-tools.yaml`)
oder aus einem brain-pushed Bootstrap. Foot's `ClientToolService` liest
die Configs beim Boot, ruft Factory.create(), pflegt die ClientTool-
Map mit den expandierten Sub-Tools, sendet die Specs auf Session-Bind
zur Brain.

Brain-Seite ändert sich **nichts**: `ClientToolSource` empfängt eh
`List<ToolSpec>` und materialisiert die als 1:1-`ClientTool`-Wrapper.
Aus Brain-Sicht ist ein lokales-MCP-Sub-Tool wie ein normaler
client-pushed Tool — der Pack-Mechanismus lebt komplett im Foot.

### 5.2 Naming + Cascade in Foot

Sub-Tool-Namen folgen derselben `<pack>__<sub>`-Konvention. Da Foot kein
Cascade-Modell hat (nur eine Source pro Session), ist das einfacher:
einfach flache Liste expandieren, an Brain pushen.

### 5.3 Wann Foot, wann Brain?

| Use-Case | Empfehlung | Grund |
|---|---|---|
| Public REST-API (z.B. JIRA Cloud) | Brain | Tenant-weit konfigurierbar, kein Foot nötig |
| Internal REST-API hinter Firewall | Brain via VPN, oder Foot wenn nur lokal erreichbar | Connectivity |
| Local stdio-MCP (Filesystem, Git) | Foot | Subprocess auf User-Maschine |
| Remote ws-MCP (Hosted Service) | Brain | Service-Account-Auth, Tenant-Sharing |
| User-spezifischer API-Token | Brain via per-User-Settings | Cascade `_user_<login>` deckt das |

**v1-Scope**: Nur Brain-Seite (Multi-Tool-Pack-Factory + REST + MCP).
Foot-Symmetrie ist `§13.1` — wenn lokales MCP konkreter Need wird.

## 6. Schnittstelle zu Tool-Schema-Deferral

Pack-Factories produzieren Tools mit `deferred()` und `searchHint()`
genauso wie alle anderen Tools. Ein Pack mit 50 REST-Endpoints sollte
**per Default deferred=true** setzen — sonst stehen 50 Schemas auf
einen Schlag im LLM-Tool-Manifest. Stattdessen:

```
[System-Prompt Discovery-Block]

## Available deferred tools

- jira__create_issue — Create a new JIRA issue
- jira__search_issues — Search issues using JQL
- jira__get_issue — Get an issue by key or id
- ...
- fs__read_file — Read a file from local filesystem
- fs__write_file — Write content to a file
- ...
```

Das Modell ruft `describe_tool(name="jira__search_issues")` → Pack-
Factory hat das Schema schon im Cache → kommt sofort zurück → ab
nächstem Turn ist das Tool im primary Manifest. Sliding-TTL
(§6 in `tool-schema-deferral.md`) sorgt dafür, dass es bleibt solange
es genutzt wird.

**Pack-Default-Override per Recipe-Mode-Cascade:**

```yaml
# arthur.yaml für ein Project, das viel mit JIRA arbeitet
profiles:
  default:
    modes:
      EXECUTING:
        allowedToolsAdd:                        # JIRA-Pack hochpromoten
          - "@rest:jira"                         # Label-Selektor — alle JIRA-Tools
```

Das Label `rest:<packName>` wird konventional von der RestApiToolPackFactory
auf jedes Sub-Tool geschrieben (siehe §4.2-Skizze). Damit kann eine
Recipe ohne den Pack-Inhalt zu kennen ihn als Bündel schalten.

## 7. Schnittstelle zu Recipe-Mode-Cascade

Funktioniert ohne Anpassung. Die `ContextToolsApi.classify()`-Logik
(siehe `tool-schema-deferral.md` §14.5) greift auf `Tool.deferred()`
und `Tool.labels()` — beides liefert die Pack-Factory pro Sub-Tool.

`@<label>`-Selektoren expandieren via `ServerToolService.findByLabel`
auf konkrete Tool-Namen — also auch auf `jira__create_issue` wenn der
Pack das Label `write` trägt. Der Mode-Filter
`allowedToolsRemove: ["@write"]` zieht so automatisch jeden POST/PUT/
DELETE-Endpoint des JIRA-Packs raus.

Zwei neue konventionale Pack-Labels, die die Pack-Factories schreiben
sollten:

| Label | Bedeutung |
|---|---|
| `rest`, `rest:<packName>` | Tool stammt aus einem `rest_api`-Pack |
| `mcp`, `mcp:<packName>` | Tool stammt aus einem `mcp_server`-Pack |

Recipes können dann z.B. `allowedToolsRemove: ["@mcp"]` schreiben, um
in einem bestimmten Mode keine externen MCP-Tools zuzulassen.

## 8. Cache-Layout-Konsequenzen

Siehe `planning/archive/cache-layout-audit.md` (Update einplanen). Die
relevanten Punkte:

- **Pack-Materialisierung ist gecacht** (RestApiPackCache, McpToolPackCache).
  Cache-Key auf `doc.getUpdatedAt()` — Doc-Update invalidiert. Spec-URL-
  Reload (REST) ist **nicht** automatisch — `RestApiPackCache.refresh()`
  als Admin-Endpoint, oder TTL-basiert (Setting `tooling.restPackTtl`,
  default 24h).
- **MCP-Tool-List-Änderungen** invalidieren die `tools/list`-Cache-Layer
  und brechen den System-Prompt-Cache-Marker einmal. Akzeptiert (siehe
  §4.3). Wenn ein Tenant das nicht will, kann das Pack mit
  `enabled: false` außerhalb der EXECUTING-Mode gehalten werden.
- **Cascade-Reads** sind nicht erst-mal-cached — `listAll` liest aktuell
  jedes mal alle Docs aus Mongo. Das ist heute schon so, mit Packs
  potenziert sich das nur (jeder Doc-Read löst ein factory.create() aus).
  Mongo-Lese-Cache ist eine separate Iteration und nicht in v1 dieses
  Plans.

## 9. ServerToolBootstrap

`ServerToolBootstrapService` provisioniert beim ersten Login eines
Tenants die Default-Server-Tools aus `server-tools.yaml` ins
`_tenant`-Project. Mit Multi-Tool-Packs ändert sich das Bootstrap nicht
— eine Zeile `name: jira` im YAML wird zu einem Mongo-Document, das
zur Laufzeit fan-outed wird.

Was sich ändert: `BundledServerTool` (das Java-Record für eine
YAML-Zeile) bekommt `disabledSubTools` und `defaultDeferred`. Der
Bootstrap-Service kopiert die Felder durch ohne sie zu interpretieren —
Service-Logik lebt in der Pack-Factory.

## 10. Implementation-Stufen

### Stufe 1 — Pack-Refactor des bestehenden Mechanismus (1-1.5 Tage)

1. `ToolFactory.create()` Signatur auf `Collection<Tool>` ändern
2. `DocLookupToolFactory` migrieren: `return List.of(tool)`
3. `ServerToolDocument`: `disabledSubTools`, `defaultDeferred` ergänzen
4. `ServerToolService.lookup` + `listAll` Fan-out + Pack-Disable-Logik
5. Pack-Cache (ConcurrentHashMap mit `(tenantId, packName, updatedAt)`-Key)
6. Bestehende Tests anpassen

**Akzeptanzkriterium**: alles was vor dem Refactor lief läuft weiter,
plus ein neuer Test der nachweist, dass eine `disabledSubTools`-Liste
das Sub-Tool tatsächlich aus `lookup`/`listAll` filtert (mit einem
zweiten Stub-Pack-Factory der zwei Tools liefert).

### Stufe 2 — REST-API-Pack (2-3 Tage)

1. Dependency: `swagger-parser` in `vance-brain/pom.xml`
2. `RestApiToolPackFactory` + `RestEndpointTool`
3. `OpenApiSpecLoader` mit URL-Cache (Etag/Last-Modified)
4. `SecretResolver` für `{{secret:...}}` in `parameters.auth` —
   Integration mit existierendem Credential-Service
5. Test mit Mock-OpenAPI-Spec (httpmock o.ä.)
6. Bundled `server-tools.yaml`-Beispiel (kommentiert, default disabled)

**Akzeptanzkriterium**: ein REST-Pack mit 3 Endpunkten (GET/POST/DELETE)
macht echte HTTP-Calls gegen einen Mock-Server, Auth-Header werden
korrekt gesetzt, Labels (read-only / write+side-effect) sind pro
Endpoint richtig.

### Stufe 3 — MCP-Server-Pack (3-4 Tage)

1. `McpJsonRpcClient`-Schicht (JSON-RPC 2.0 über stdio + ws + http)
2. `McpConnection` + `McpConnectionPool`
3. `McpToolPackFactory` + `McpEndpointTool`
4. `notifications/tools/list_changed` Subscription
5. Test mit echtem `@modelcontextprotocol/server-filesystem` (npm)
   in einem Junit-Helper-Subprocess

**Akzeptanzkriterium**: ein MCP-Pack lädt zur Laufzeit die `tools/list`
des Filesystem-Servers (read_file, write_file, list_directory),
dispatcht einen Call, bekommt das Resultat zurück. Dynamic refresh
testbar mit einem Mock-MCP, der seine Liste nach 1 Sekunde ändert.

### Stufe 4 — Foot-Symmetrie (1 Tag)

Nur wenn Use-Case konkret. Spiegel-Refactor von `ClientToolService`
analog Stufe 1.

### Stufe 5 — Tests + Doku (1 Tag)

- `RestApiToolPackFactoryTest`, `McpToolPackFactoryTest`
- `ServerToolServiceFanOutTest` — Pack-Disable, Sub-Tool-Disable,
  Cascade-Override
- Update `cache-layout-audit.md` mit Pack-Cache-Layer

**Gesamtaufwand:** 7-10 Tage. Stufen sind unabhängig stagebar nach
Stufe 1 (REST und MCP können parallel oder sequentiell, je nach Need).

## 11. Tests

Pflicht-Coverage in vance-brain (Unit, ohne Mongo-Container):

```java
@Test void packDoc_disabled_removesAllSubToolsFromListAll();

@Test void disabledSubTool_removesOnlyThatSubFromListAll();

@Test void packDoc_overridesParentPack_replacingAllSubTools();

@Test void singletonPackName_lookup_resolvesViaExactMatch();

@Test void multiPackName_lookupBySubName_returnsCorrectSubTool();

@Test void packCache_invalidatesOnDocUpdate();
```

Plus pro Factory:

```java
@Test void restApiPack_parsesOpenApiSpec_andEmitsOneToolPerOperation();
@Test void restApiPack_includeFilter_skipsExcludedOperations();
@Test void restApiPack_methodLabels_setReadOnlyOnGet_writeOnPost();
@Test void restApiPack_invokesEndpoint_withAuthHeader();

@Test void mcpPack_loadsTools_fromMockJsonRpcServer();
@Test void mcpPack_listChanged_invalidatesCacheAndRefreshes();
@Test void mcpPack_invoke_dispatchesViaJsonRpcCall();
```

End-to-End (`qa/ai-test`) opt-in: ein REST-Pack mit Mock-Server + ein
MCP-Pack mit echtem npm-Server, je ein Test der nachweist dass ein
Arthur-Worker das Tool über die volle Cascade aufruft.

## 12. Migration

Bestehende `_tenant`-Tenants haben drei `doc_lookup`-Documents. Nichts
ändert sich für sie:
- `name` bleibt der Tool-Name (Singleton-Pack-Konvention)
- `disabledSubTools` ist leer (Default)
- `Tool.name()` = `name` (kein Suffix)

Schema-Änderung: zwei neue Felder auf `ServerToolDocument`. Mongo
ignoriert fehlende Felder beim Lesen, Lombok-Builder defaulted leer →
keine Migration nötig.

Bei einem Update zu einem Multi-Tool-Pack (z.B. `_tenant`-Tenant kriegt
ein bundled JIRA-Pack-Beispiel) muss das Bundled-YAML ein neues Doc
mit anderem Namen sein — nicht ein bestehendes überschreiben.

## 13. Offene Punkte

### 13.1 Foot-Symmetrie

Lokales MCP via Foot ist als symmetrischer Refactor angelegt aber nicht
v1-Scope. Konkreter Auslöser wäre ein User-Need: lokaler git-MCP, lokaler
filesystem-MCP, oder Custom-Plugins die der User auf seiner Maschine
laufen lässt. Bis dahin reicht der existierende `ClientTool`-Mechanismus.

### 13.2 Sub-Tool-Override in Cascade

Heute: Project-Doc mit Pack-Name ersetzt `_tenant`-Pack komplett. Eine
"nimm das _tenant-Pack, deaktivier nur Sub-Tool X"-Lösung erfordert
einen neuen Type `<pack>_overlay` oder eine Cascade-Merge-Semantik (im
Gegensatz zur heutigen Override-Semantik). Beides ist fragmentierend —
v1 zwingt zur Pack-Duplizierung. Wenn das schmerzt, lohnt sich
`disabled_subtool_overlay`-Type später.

### 13.3 Pack-Validation auf write

`ServerToolService.create/update` ruft heute `validateType` →
`factoryRegistry.find(type)`. Das fängt unbekannten Type. **Neu** soll
`factory.parametersSchema()` gegen `doc.parameters` validieren — bei
REST z.B. `specUrl` als Pflichtfeld. Heute wird das erst beim ersten
`create()`-Call sichtbar (Lazy-Failure). Eager-Validation auf write ist
einfacher als Lazy-Recovery; gehört in §10 Stufe 1.

### 13.4 OAuth-Flow für REST-Auth

v1 nur statische Bearer/Basic/ApiKey-Tokens via SecretResolver. OAuth
(Authorization Code, Client Credentials, Refresh Token) ist eine eigene
Iteration — braucht Per-User-Token-Storage und einen OAuth-Callback-
Endpoint im Brain.

### 13.5 MCP Tool-Result-Streaming

MCP-`tools/call` kennt `progress`-Notifications. Vance' `Tool.invoke()`
ist heute synchron. Streaming-Output bräuchte Async-Tool-Results, was
auf Engine-Schicht teuer wird (langchain4j unterstützt es, aber unsere
Action-Loop nicht). Aufschiebbar.

### 13.6 MCP Resources + Prompts

MCP hat neben Tools auch `resources/list` (Datenquellen) und
`prompts/list` (Prompt-Templates). Beide sind interessant, aber v1
fokussiert auf Tools. Resources könnten an `DocumentService` gekoppelt
werden, Prompts an `EnginePromptResolver` — eigene Specs.

### 13.7 Pack-Versionierung

Wenn eine OpenAPI-Spec ein Breaking-Change durchmacht und sich der
operationId-Set ändert, kollidiert ein Recipe das Sub-Tools per Name
referenziert. Pack-Versionsfeld auf `ServerToolDocument`
(`packVersion: "1.2.0"`) und Cascade die das berücksichtigt — Aufschub
bis konkretes Beispiel auftaucht.

## 14. Referenz

- Spec-Schicht: `specification/public/server-tools.md` (existierend; muss
  Multi-Tool um Erwähnung erweitert werden)
- Cache-Layout: `planning/archive/cache-layout-audit.md` (Update einplanen)
- Recipe-Mode-Cascade: `planning/rejected/tool-schema-deferral.md` §14
- Discovery-Block + Default-Deferred: `planning/rejected/tool-schema-deferral.md`
  §4.5, §5.2
- OpenAPI/Swagger-Parser: <https://github.com/swagger-api/swagger-parser>
- MCP-Spec: <https://modelcontextprotocol.io/specification>
- Cascade-Heimat: `de.mhus.vance.brain.servertool.ServerToolService`
