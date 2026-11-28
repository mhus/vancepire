# Zarniwoop — Research-/Search-Provider-System

> Persona: **Zarniwoop** (*The Hitchhiker's Guide*) — der Imperium-Mitarbeiter,
> der ein elektronisches Modell des Universums in seinem Büro hat. Wer
> etwas wissen will, fragt nicht das Universum direkt — er fragt
> Zarniwoop, und der weiß, welcher Sub-Index zuständig ist.
>
> **Status:** Plan / nicht implementiert. Heutige Search-Tools
> (`web_search`, `image_search`, `video_search`, `pdf_search`,
> `rich_search`) sind 1:1 an Serper.dev gekoppelt und bleiben so lange
> in Betrieb bis die Migration in §10 durchgelaufen ist.
>
> Siehe auch: agrajag-engine |
> light-llm-service |
> addon-system
>
> **Trennung Protokoll / Instanz.** Ein `SearchProtocol` (Spring-Bean) ist
> der Code, der ein Wire-Format spricht (Serper-JSON, Wikipedia-REST,
> OpenAlex-REST, …). Eine `SearchProviderInstance` ist eine konkrete
> URL + Credentials, durch die `SearchProviderFactory` aus den
> `research.endpoint.*`-Settings instanziiert. Die `id()` einer Instanz
> ist der Endpoint-Name (`serper-main`, `serper-eu`,
> `home-searxng`), nicht das Protokoll. Damit lassen sich beliebig
> viele Endpoints desselben Protokolls parallel betreiben — eigene
> Quotas, eigene Cooldowns, eigene Scopes.
>
> **Instanzen sind Projekt-gebunden, nicht Tenant-gebunden.** Der
> `SearchProviderFactory`-Cache schlüsselt nach `(tenantId, projectId)`
> und hängt damit am `ProjectLifecycle`. Suspendiert sich das Projekt
> (`ProjectEnginesStopRequested`-Event), fliegen seine Provider-Instanzen
> raus. Geladene PDFs/HTMLs landen im `workspaceService.getOrCreateTempRootDir(...)`-Verzeichnis
> desselben Projekts — `workspaceService.suspendAll(...)` räumt das beim
> Suspend automatisch mit ab. Ein Projekt ohne Scope (z.B. Admin-Flow,
> Discovery außerhalb eines `ThinkProcess`) kann Zarniwoop **nicht**
> aufrufen — `ToolException("research tools require a project scope")`.
> Doppelt instanziierte Endpoints (Projekt A und Projekt B beide mit
> `serper-main`) sind bewusst akzeptiert: jede Instanz hat ihren eigenen
> Quota-Cache, ihren eigenen Cooldown, ihren eigenen Lifecycle. Das ist
> günstiger als ein tenant-weiter Singleton mit komplizierter
> Reference-Counting-Mechanik.

---

## 1. Zweck & Abgrenzung

**Problem.** Vance hat heute pro Such-Modalität (Web, Image, Video, PDF)
ein eigenes Tool, jedes mit hartem Serper-Aufruf, hartem Setting-Key
`web.serper.apiKey`, eigener Result-Map-Form. Erweiterungen erfordern
neuen Tool-Code und neue Tool-Schemata für den LLM. Quoten und
Provider-Ausfälle haben keine zentrale Stelle — bei aufgebrauchtem
Serper-Kontingent fallen *alle vier* Tools zugleich aus, ohne dass ein
Alternativ-Provider übernimmt.

**Lösung.** Zarniwoop ist ein **Service + Provider-SPI + dünne
Tool-Schicht**:

- `ZarniwoopService` — der eine Einstiegspunkt. Löst Instanz-Auswahl
  für `(scope, modality, tier)` auf, dispatcht, fängt Fehler ab, gibt
  an Agrajag weiter, kaskadiert Fallbacks.
- `SearchProtocol`-SPI — Java-Interface in `vance-toolpack`, Beans
  registriert via Spring (Singleton pro Wire-Format). Add-ons bringen
  neue Protokolle als zusätzliche Beans mit (kein Code-Patch in
  `vance-brain`).
- `SearchProviderFactory` — baut pro Projekt aus den
  `research.endpoint.*`-Settings konkrete `SearchProviderInstance`-Objekte,
  cached sie und räumt sie beim `ProjectEnginesStopRequested`-Event auf.
- Vier Frontend-Tools (`research_search`, `research_search_expert`,
  `research_rich`, `research_providers`) ersetzen die heutigen sechs
  modality-spezifischen Tools.
- **Keine eigene Cooldown-Mechanik** — Zarniwoop reicht Instanz-Fehler
  an den bestehenden `AgrajagChecker` weiter, der schreibt
  `ToolHealthService`-Cooldowns auf einen Sub-Key
  `research:<providerInstanceId>:<modality>` (Scope PROJECT). So killt
  ein Image-429 von `serper-main` nicht den Web-Search derselben Instanz
  und nicht den Web-Search von `serper-eu`.

**Was es nicht ist:**

- **Kein URL-Loader.** `web_fetch` ist orthogonal und bleibt
  unverändert — Zarniwoop liefert Trefferlisten, fetch lädt Inhalte.
- **Keine eigene Engine.** Single-Shot-Tool-Call, kein
  `ThinkProcess`-Lifecycle, kein Lane-Lock. Bauform wie Fenchurch /
  Fook: Spring-`@Service` + Tool-Adapter.
- **Kein RAG-Index-Owner.** Ein `LocalIndexProtocol` implementiert die
  SPI und greift auf den bestehenden RAG-Stack zu; Zarniwoop bündelt
  nur die Auswahl.
- **Kein LLM-basiertes Re-Ranking v1.** Die LLM-Anrufer-Engine
  entscheidet, welche Treffer wichtig sind. Ein optionales Re-Rank-Recipe
  ist als v2-Erweiterungspunkt reserviert (Setting
  `research.rerank.recipe`).

---

## 2. Designentscheidungen

| Frage | Entscheidung | Begründung |
|---|---|---|
| Scope der Provider-Instanzen | **Projekt** (nicht Tenant). | So hängt die Instanz-Lifetime am `ProjectLifecycle`-Event-Stream (`ProjectEnginesStopRequested`), die geladenen Bytes im `workspaceService`-Temp-Root des Projekts werden vom bestehenden `suspendAll(...)` mit aufgeräumt. Doppelte Instanzen über Projekte hinweg sind akzeptiert — kein Reference-Counting nötig. |
| Aufruf ohne Projekt-Scope | **Wird abgelehnt.** | Zarniwoop hat ohne Projekt keinen sicheren Ort für Content-Stash und keinen Lifecycle-Anker. `ToolException("research tools require a project scope")`. |
| Modality als Tool oder als Param? | **Param.** Ein `research_search`-Tool mit `modality`-Feld. | Sonst skaliert die Tool-Liste linear mit (Provider × Modality). LLM kommt mit einem klaren Schema besser zurecht als mit 12 Tool-Varianten. |
| Normal vs. Expert? | **Zwei Tools** (`research_search`, `research_search_expert`). Expert ist `deferred`. | Normalfall hat kurzes Schema (query, modality, num). Expert legt die Filter-Felder offen (site, filetype, dateRange, instance-pin) — würden im Normalpfad nur stören. Deferred = der LLM aktiviert es nur wenn er weiß, dass er feinere Kontrolle braucht. |
| Instanz-Selektion: Pull oder Push? | **Pull** — Service fragt die Instanzen via SPI, nicht Instanzen melden sich. | Protokolle sind stateless Beans, Instanzen kennen ihre eigene Verfügbarkeit. Service hat die Settings, nicht die Instanz. |
| Fallback-Kette? | **Ja, settings-getrieben.** `research.default.<modality>` setzt die primäre Instanz, `research.fallback.<modality>` eine Komma-Liste weiterer Instanz-IDs. | Eingeschränktes Quotum einer Instanz darf nicht zum Total-Ausfall führen. Reihenfolge ist deterministisch (settings), nicht heuristisch. |
| Cooldown bei Quotum? | **Über `ToolHealthService`** (Agrajag-Mechanik), neue Patterns für HTTP 402/429 + Body-Match. Sub-Key `research:<providerInstanceId>:<modality>`, Scope **immer PROJECT**. | Cooldown-Persistenz und Recovery in Agrajag sind erprobt. Project-Scope hält den Cooldown an derselben Granularität fest wie die Instanz-Lifetime — kein Cross-Projekt-Leak. |
| Proaktiver Quota-Check? | **Ja, mit Cache.** `currentQuota(scope)` darf vor jedem Call befragt werden, Cache-TTL per Setting (default 10 min). | Vermeidet eine kaputte 429-Anfrage pro Instanz-Wechsel. Instanzen ohne quota-Endpoint geben `Optional.empty()` zurück — Service überspringt den Check stillschweigend. |
| Add-on-Pfad? | **Spring-Bean-Discovery.** Add-on liefert `@Component class FooProtocol implements SearchProtocol`, `SearchProviderFactory` sammelt es per `List<SearchProtocol>` Injection auf. | Konsistent mit dem bestehenden Add-on-Mechanismus aus `addon-system.md`. Keine Registry-API zu pflegen. Endpoints werden über Settings, nicht über Code aktiviert. |
| Modality-Set? | Fix **v1**, erweiterbar per `enum`-Append. | Reichhaltige Enum-Werte halten das Tool-Schema kompakt. Add-on darf Werte nicht hinzufügen — Erweiterungen gehen über Pull-Request. |
| Logging? | `WebToolLogService` → **`ZarniwoopLogService`**, Pfad `_vance/logs/research/<modality>/<providerInstanceId>/<ts>-<corrId>.md`. Bei Fallback-Cascade selbe `correlationId` über alle Versuche. | Forensik bleibt zusammenhängend (eine LLM-Frage = eine Korrelation), Instanz-Vergleichs-Statistik wird per `providerInstanceId`-Tag aggregierbar. |

---

## 3. Architektur

```
┌─ Engine (Eddie / Arthur / Marvin-Worker / …) ─────────────────────────┐
│                                                                       │
│  Tool-Call research_search({query, modality?=web, num?})              │
│       │                                                               │
│       ▼                                                               │
│  ResearchSearchTool ─── delegate ───┐                                 │
│                                      │                                │
└──────────────────────────────────────┼────────────────────────────────┘
                                       ▼
┌─ ZarniwoopService (per Pod) ──────────────────────────────────────────┐
│                                                                       │
│  1. build SearchScope from ToolInvocationContext                      │
│     ── reject if projectId missing                                    │
│  2. factory.assemble(scope) → List<SearchProviderInstance>            │
│     (project-scoped cache, evicted on ProjectEnginesStopRequested)    │
│  3. resolveProviders(scope, modality, tier) :                         │
│       a) primary  = settings[research.default.<modality>]             │
│       b) fallback = settings[research.fallback.<modality>] (CSV)      │
│       c) implicit = all instances supporting the modality             │
│       d) filter by                                                    │
│             - availability(scope) == READY                            │
│             - no active ToolHealthCooldown for                        │
│               subject = "research:<instanceId>:<modality>"            │
│             - optional currentQuota(scope).remaining > 0              │
│  4. for each instance in order:                                       │
│       try   instance.search(req, scope)                               │
│       catch agrajagChecker.handle(subject, error, ctx)                │
│             ── sets cooldown via existing pattern matching            │
│             continue to next instance                                 │
│  5. log every attempt (success or fail) via ZarniwoopLogService       │
│  6. return first success or aggregated unavailable-result             │
│                                                                       │
└───────────────────────────────────────────────────────────────────────┘
                                       │
                  ┌────────────────────┼─────────────────────┐
                  ▼                    ▼                     ▼
        ┌─ ProviderInstance ┐ ┌─ ProviderInstance ┐ ┌─ ProviderInstance ┐
        │  id=serper-main   │ │  id=serper-eu     │ │  id=wiki-de       │
        │  protocol=serper  │ │  protocol=serper  │ │  protocol=wiki    │
        │  WEB, IMG, VID,   │ │  WEB, IMG, VID,   │ │  ENCYCLOPEDIA     │
        │  PDF              │ │  PDF              │ │                   │
        └───────────────────┘ └───────────────────┘ └───────────────────┘
```

---

## 3a. Lifecycle & Workspace-Integration

`SearchProviderFactory` cached pro `(tenantId, projectId)`. Es gibt
**drei Eviction-Pfade**, alle laufen über bestehende Vance-Mechanik:

```java
@Service
@RequiredArgsConstructor
@Slf4j
public class SearchProviderFactory {

    private final List<SearchProtocol> protocols;
    private final SettingService settings;
    /** ScopeKey → assembled instances. Kein TTL — der Lifecycle räumt. */
    private final Map<ScopeKey, List<SearchProviderInstance>> cache =
            new ConcurrentHashMap<>();

    public List<SearchProviderInstance> assemble(SearchScope scope) {
        if (scope.projectId() == null || scope.projectId().isBlank()) {
            throw new ToolException("research tools require a project scope");
        }
        return cache.computeIfAbsent(
                new ScopeKey(scope.tenantId(), scope.projectId()),
                k -> buildFromSettings(scope));
    }

    /** Projekt-Suspend → Instanzen freigeben. */
    @EventListener
    void onProjectStop(ProjectEnginesStopRequested ev) {
        ScopeKey key = new ScopeKey(ev.tenantId(), ev.projectName());
        List<SearchProviderInstance> released = cache.remove(key);
        if (released != null) {
            log.debug("Zarniwoop: released {} provider instances for '{}/{}'",
                    released.size(), ev.tenantId(), ev.projectName());
            released.forEach(SearchProviderInstance::dispose);   // Connection-Pool etc.
        }
    }

    /** Settings-Change → gezielt evicten (nicht den ganzen Cache flushen). */
    @EventListener
    void onSettingChange(SettingChangedEvent ev) {
        String k = ev.key();
        if (k.startsWith("research.endpoint.")
         || k.startsWith("research.default.")
         || k.startsWith("research.fallback.")) {
            cache.remove(new ScopeKey(ev.tenantId(), ev.projectId()));
        }
    }

    record ScopeKey(String tenantId, String projectId) { }
}
```

`SearchProviderInstance` bekommt eine optionale `dispose()`-Methode
(Default no-op), damit HTTP-Clients, Connection-Pools etc. sauber
zumachen können. Instanzen ohne State (z.B. `WikipediaInstance`)
ignorieren das.

**Content-Stash über Workspace.** Geladene PDFs/HTMLs landen in
`workspaceService.getOrCreateTempRootDir(tenantId, projectId, processId)`
unter `zarniwoop/<timestamp>-<filename>`. Eigentumsmodell ist damit
identisch zum übrigen Workspace — `workspaceService.suspendAll(...)`
schnapped beim Suspend Snapshot zu Mongo (oder verwirft je nach
Workspace-Policy); `workspaceService.dispose(...)` beim Close räumt
das mit weg. **Kein eigener TTL-Cache, kein eigener Reaper.**

```java
@Service
@RequiredArgsConstructor
public class ZarniwoopContentStore {

    private final WorkspaceService workspaceService;

    public Path stash(SearchScope scope, String filename,
                      byte[] bytes, String mimeType) {
        Path tempRoot = workspaceService.getOrCreateTempRootDir(
                scope.tenantId(), scope.projectId(), scope.processId());
        Path dir = tempRoot.resolve("zarniwoop");
        Files.createDirectories(dir);
        Path target = dir.resolve(
                Instant.now().toEpochMilli() + "-" + sanitize(filename));
        Files.write(target, bytes);
        return target;
    }
}
```

Damit fallen die drei Auflösungsstrategien aus der Diskussion zusammen
auf zwei reale Pfade:

| Strategie | Wann | Wo |
|---|---|---|
| **Inline-Text** | Snippets, kurze Wiki-Bodies (< ~30 KB) | direkt in `SearchHit.snippet` / `extras.fullText` — geht in Tool-Result-JSON |
| **Workspace-Stash** | PDFs, lange HTMLs, alles Binäre | `ZarniwoopContentStore.stash(...)` → Engine hängt den Pfad an den nächsten LLM-Call als `document`/`image` Content-Block |

`research_save(contentId, path)` als **explizites Tool** verschiebt den
Stash-Pfad in einen permanenten Doc-Pfad via `DocumentService`. Ohne
diesen Call ist der Content ephemeral — beim Suspend weg.

---

## 4. Package-Layout

```
vance-toolpack/
  de.mhus.vance.toolpack.research/
    SearchProtocol.java            ← SPI: das Wire-Format
    SearchProviderInstance.java    ← SPI: eine konkrete Endpoint-Instanz
    ProviderInstanceConfig.java    ← record  (instanceId, baseUrl, credentialKey, extras)
    SearchModality.java            ← enum
    SearchTier.java                ← enum  (NORMAL, EXPERT)
    SearchDomain.java              ← enum  (GENERAL, NEWS, ACADEMIC, …)
    SearchRequest.java             ← record
    SearchResult.java              ← record
    SearchHit.java                 ← record  (mit optionaler ContentReference)
    ContentReference.java          ← record  (contentId, mimeType, size, stash-path)
    SearchScope.java               ← record  (tenant/project/process/user)
    ProviderAvailability.java      ← enum  (READY, NO_CREDENTIALS, QUOTA_EXHAUSTED, COOLDOWN, DISABLED)
    QuotaStatus.java               ← record

vance-brain/
  de.mhus.vance.brain.zarniwoop/
    ZarniwoopService.java          ← Router/Dispatcher
    SearchProviderFactory.java     ← Project-scoped Instanz-Cache + Lifecycle-Listener
    QuotaCache.java                ← Project-scoped Quota-Cache
    ZarniwoopContentStore.java     ← Workspace-Stash für PDFs/HTMLs
    ZarniwoopLogService.java       ← Audit-Doc-Writer (analog WebToolLogService)
    ZarniwoopSettings.java         ← Konstanten für Setting-Keys
    tools/
      ResearchSearchTool.java
      ResearchSearchExpertTool.java
      ResearchRichTool.java
      ResearchProvidersTool.java
      ResearchSaveTool.java         ← stash → persistenter DocumentService-Pfad
    protocols/                      ← SearchProtocol-Implementierungen (Singletons)
      SerperProtocol.java
      WikipediaProtocol.java
      DuckDuckGoProtocol.java
      LocalIndexProtocol.java       ← greift auf RAG-/Doc-Stack zu

vance-addon-research-brave/          ← Add-on-Beispiel
  BraveProtocol.java
vance-addon-research-tavily/
  TavilyProtocol.java
vance-addon-research-openalex/
  OpenAlexProtocol.java
```

`SearchProtocol` und `SearchProviderInstance` liegen bewusst in
**`vance-toolpack`** (nicht `vance-brain`), damit Add-ons die Interfaces
implementieren können, ohne gegen `vance-brain` zu linken — gleiches
Muster wie das bestehende `Tool`-Interface.

**Wichtig:** `SearchProtocol` ist ein Singleton-Bean (stateless,
beherrscht das Wire-Format). `SearchProviderInstance` ist **kein**
Spring-Bean — es wird von der `SearchProviderFactory` pro Projekt
instanziiert und im project-scoped Cache gehalten. Lifecycle siehe §3a.

---

## 5. SPI

### 5.1 `SearchProtocol` — Wire-Format-Bean (Singleton)

```java
public interface SearchProtocol {

    /** Stabile Protokoll-ID, kebab-case. */
    String id();                                         // "serper", "wikipedia"

    /** Anzeigename für UI/Logs. */
    String displayName();

    /** Welche Modalitäten dieses Protokoll beherrschen kann. */
    Set<SearchModality> modalitiesSupported();

    /** Welche Tiers das Protokoll unterstützt. */
    Set<SearchTier> tiersSupported();

    /**
     * Eine konkrete Instanz dieses Protokolls bauen. Wird von
     * SearchProviderFactory pro Projekt aufgerufen, sobald die
     * research.endpoint.<id>.protocol-Settings ausgewertet sind.
     */
    SearchProviderInstance instantiate(ProviderInstanceConfig cfg);
}
```

### 5.2 `SearchProviderInstance` — eine konkrete Endpoint-Instanz (project-scoped)

```java
public interface SearchProviderInstance {

    /** Endpoint-Name (= research.endpoint.<id>), nicht Protokoll-Name. */
    String id();                                         // "serper-main", "wiki-de"

    /** Anzeigename für UI/Logs. */
    String displayName();

    /** Modalitäten — kann eine Untermenge der Protocol-Capabilities sein. */
    Set<SearchModality> modalities();

    /** Inhaltliche Domänen — Re-Ranking-Hinweis für den Dispatcher. */
    Set<SearchDomain> domains();

    /** Tiers — kann eine Untermenge der Protocol-Capabilities sein. */
    Set<SearchTier> tiers();

    /** Verfügbarkeit im konkreten Scope (Key da? Setting an?). */
    ProviderAvailability availability(SearchScope scope);

    /**
     * Aktueller Quota-Stand. {@code Optional.empty()} wenn die Instanz
     * keinen Quota-Endpoint hat — der Dispatcher überspringt dann den
     * proaktiven Check.
     */
    Optional<QuotaStatus> currentQuota(SearchScope scope);

    /** Führt die Suche durch. Wirft Exception bei Fehlern (Agrajag fängt). */
    SearchResult search(SearchRequest req, SearchScope scope);

    /**
     * Lädt den Content eines Treffers. Implementierung bestimmt selbst,
     * ob das ein HTTP-GET ist, ein lokaler File-Read oder ein
     * Provider-spezifischer Volltext-Endpoint. Stash-Pfad kommt vom
     * {@link ZarniwoopContentStore}, das im Workspace-Temp-Root des
     * Projekts schreibt.
     */
    LoadedContent loadContent(ContentReference ref, SearchScope scope);

    /** Optionaler Hinweis für das System-Prompt der Anrufer-Engine. */
    default String promptHint() { return ""; }

    /**
     * Wird beim Projekt-Suspend aufgerufen, bevor die Instanz aus dem
     * Cache fliegt. Default no-op; Implementierungen mit
     * HTTP-Connection-Pool / persistenten Sockets sollten hier
     * aufräumen.
     */
    default void dispose() { /* no-op */ }
}
```

### 5.3 Records & Enums

```java
public record ProviderInstanceConfig(
        String instanceId,                   // "serper-main"
        String protocolId,                   // "serper"
        String baseUrl,                      // "https://google.serper.dev"
        String credentialSettingKey,         // "research.provider.serper-main.apiKey"
        Map<String, Object> extras           // proxy, timeout, regionHint, …
) { }

public record SearchRequest(
        String query,
        SearchModality modality,
        SearchTier tier,
        int maxResults,
        @Nullable Locale locale,
        @Nullable String pinnedProviderId,         // EXPERT-only, instance-id
        Map<String, Object> expertParams           // site, filetype, dateFrom, …
) { }

public record SearchResult(
        String query,
        SearchModality modality,
        String providerInstanceId,           // welche Instanz hat geantwortet
        SearchTier tier,
        List<SearchHit> hits,
        int returnedCount,
        int droppedCount,
        @Nullable String note,
        @Nullable String errorMessage
) {
    public boolean ok() { return errorMessage == null; }
}

public record SearchHit(
        String title,
        String url,
        @Nullable String snippet,
        @Nullable String source,
        SearchModality modality,
        @Nullable ContentReference content,        // null wenn nur Metadata
        Map<String, Object> extras                 // imageUrl, embedFence, …
) { }

public record ContentReference(
        String contentId,                          // "<instanceId>:hit:<uuid8>"
        String mimeType,
        long sizeBytes,
        ContentInline inline,                      // EMBED_TEXT | STASH_ON_DEMAND
        @Nullable String inlineText,               // bei EMBED_TEXT direkt da
        @Nullable Path stashPath                   // bei STASH gefüllt nach loadContent
) { }

public enum ContentInline { EMBED_TEXT, STASH_ON_DEMAND }

public record LoadedContent(
        String mimeType,
        Path stashPath,                            // im Workspace-Temp-Root
        @Nullable String extractedText
) { }

public record QuotaStatus(
        long remaining,
        @Nullable Long limit,
        @Nullable Instant resetsAt,
        @Nullable Duration refreshInterval
) { }

public enum SearchModality { WEB, IMAGE, VIDEO, PDF, NEWS, ACADEMIC, BOOK, MAP, CODE, INTERNAL_DOC, RAG }
public enum SearchTier     { NORMAL, EXPERT }
public enum SearchDomain   { GENERAL, NEWS, ACADEMIC, ENCYCLOPEDIA, INTERNAL, BOOK, CODE }
public enum ProviderAvailability { READY, NO_CREDENTIALS, QUOTA_EXHAUSTED, COOLDOWN, DISABLED }
```

---

## 6. `ZarniwoopService` — Dispatch-Vertrag

```java
@Service
@RequiredArgsConstructor
public class ZarniwoopService {

    private final SearchProviderFactory factory;         // pro-Projekt Cache
    private final SettingService settings;
    private final ToolHealthService healthService;
    private final AgrajagChecker agrajagChecker;
    private final ZarniwoopLogService logService;
    private final QuotaCache quotaCache;

    public SearchResult search(SearchRequest req, SearchScope scope, ToolInvocationContext ctx) {
        if (scope.projectId() == null || scope.projectId().isBlank()) {
            throw new ToolException("research tools require a project scope");
        }
        String correlationId = mintCorrelationId();
        List<SearchProviderInstance> ordered = resolveProviders(scope, req);
        if (ordered.isEmpty()) {
            return SearchResult.unavailable(req, "no providers available");
        }

        SearchResult lastError = null;
        for (SearchProviderInstance p : ordered) {
            Instant firedAt = Instant.now();
            try {
                SearchResult result = p.search(req, scope);
                if (result.ok()) {
                    logService.recordSuccess(correlationId, p, req, scope, result, firedAt);
                    return result;
                }
                lastError = result;
                logService.recordSoftFailure(correlationId, p, req, scope, result, firedAt);
            } catch (Throwable t) {
                String subject = "research:" + p.id() + ":" + req.modality();
                agrajagChecker.handle(subject, t, ctx);
                logService.recordHardFailure(correlationId, p, req, scope, t, firedAt);
            }
        }
        return lastError != null
                ? lastError
                : SearchResult.unavailable(req, "all providers failed");
    }

    List<SearchProviderInstance> resolveProviders(SearchScope scope, SearchRequest req) {
        // factory.assemble() liefert die Projekt-spezifischen Instanzen
        // — Cache ist project-scoped, wird vom Lifecycle invalidiert.
        List<SearchProviderInstance> instances = factory.assemble(scope);

        // EXPERT mit pinnedProviderId: kein Fallback, genau diese Instanz.
        if (req.tier() == SearchTier.EXPERT && req.pinnedProviderId() != null) {
            return instances.stream()
                    .filter(p -> p.id().equals(req.pinnedProviderId()))
                    .filter(p -> p.modalities().contains(req.modality()))
                    .filter(p -> isUsable(p, scope, req.modality()))
                    .toList();
        }

        String mod = req.modality().name().toLowerCase();
        String defaultId  = settings.getStringValueCascade(
                scope.tenantId(), scope.projectId(), scope.processId(),
                "research.default." + mod);
        List<String> fallbackIds = csv(settings.getStringValueCascade(
                scope.tenantId(), scope.projectId(), scope.processId(),
                "research.fallback." + mod));

        Map<String, SearchProviderInstance> byId = instances.stream()
                .collect(toMap(SearchProviderInstance::id, p -> p));

        LinkedHashSet<SearchProviderInstance> ordered = new LinkedHashSet<>();
        if (defaultId != null && byId.containsKey(defaultId)) ordered.add(byId.get(defaultId));
        for (String id : fallbackIds) if (byId.containsKey(id)) ordered.add(byId.get(id));
        // Implizite Kandidaten: alle restlichen Instanzen die die Modality können
        for (SearchProviderInstance p : instances) {
            if (p.modalities().contains(req.modality())) ordered.add(p);
        }
        return ordered.stream()
                .filter(p -> p.tiers().contains(req.tier()))
                .filter(p -> isUsable(p, scope, req.modality()))
                .toList();
    }

    private boolean isUsable(SearchProviderInstance p, SearchScope scope, SearchModality m) {
        if (p.availability(scope) != ProviderAvailability.READY) return false;
        // Cooldown-Lookup: Scope ist IMMER PROJECT — Instanz lebt am Projekt.
        Optional<ToolHealthCooldown> cd = healthService.lookupActiveCooldown(
                scope.tenantId(), ToolHealthScope.PROJECT, scope.projectId(),
                "research:" + p.id() + ":" + m,
                /*signature*/ null, /*userKey*/ null, Instant.now());
        if (cd.isPresent()) return false;

        // Proaktiver Quota-Check (QuotaCache ist ebenfalls project-scoped
        // und hört auf ProjectEnginesStopRequested für eviction).
        Optional<QuotaStatus> q = quotaCache.get(p, scope);
        if (q.isPresent() && q.get().remaining() <= 0) {
            healthService.setCooldown(
                    scope.tenantId(), ToolHealthScope.PROJECT, scope.projectId(),
                    "research:" + p.id() + ":" + m,
                    /*signature*/ "proactive_quota_zero", /*userKey*/ null,
                    ToolHealthClassification.QUOTA_EXHAUSTED,
                    cooldownUntil(q.get()),
                    "proactive: remaining=0, resetsAt=" + q.get().resetsAt());
            return false;
        }
        return true;
    }
}
```

`QuotaCache` ist eine kleine `@Service`-Komponente mit
`Caffeine.newBuilder().expireAfterWrite(10, MINUTES)`. Cache-TTL über
Setting `research.quota.cache.ttlMinutes` (default 10) tenant-cascade
überschreibbar.

---

## 7. Frontend-Tools

### 7.1 `research_search` (primary)

```json
{
  "type": "object",
  "properties": {
    "query":    {"type": "string"},
    "modality": {"type": "string", "enum": ["web","image","video","pdf","news","academic","book","internal_doc"]},
    "num":      {"type": "integer", "minimum": 1, "maximum": 10}
  },
  "required": ["query"]
}
```

`modality` default `web`. Routet stur durch `ZarniwoopService` mit
`tier=NORMAL`.

### 7.2 `research_search_expert` (deferred)

```json
{
  "type": "object",
  "properties": {
    "query":     {"type": "string"},
    "modality":  {"type": "string"},
    "instance":  {"type": "string", "description": "Endpoint-Instanz-ID pinnen (z.B. 'wiki-de', 'serper-eu'). Liste via research_providers."},
    "domain":    {"type": "string"},
    "locale":    {"type": "string"},
    "dateFrom":  {"type": "string", "format": "date"},
    "dateTo":    {"type": "string", "format": "date"},
    "site":      {"type": "string"},
    "filetype":  {"type": "string"},
    "num":       {"type": "integer"}
  },
  "required": ["query","modality"]
}
```

`searchHint`: *"Pin search endpoint, filter by date/site/filetype/locale."*
LLM aktiviert via `describe_tool` wenn der User explizit feiner steuern
will (*"such mir nur arxiv-Papers von 2024"*).

### 7.3 `research_rich` (primary)

Nachfolger von `rich_search` — parallel über alle Modalitäten der
default-Instanzen. Schema unverändert (`{query}`). Sub-Limits per
Setting `research.rich.<modality>.num`, default
text=4 / image=4 / video=2 / pdf=2.

### 7.4 `research_providers` (deferred)

Listet die im aktuellen Projekt-Scope assemblierten Provider-Instanzen
+ Quota. Schema: `{}`. Ergebnis:

```json
{
  "instances": [
    {"id": "serper-main", "protocol": "serper",
     "modalities": ["web","image","video","pdf"],
     "availability": "READY", "quota": {"remaining": 1552, "limit": 2500}},
    {"id": "serper-eu",   "protocol": "serper",
     "modalities": ["web","image","video","pdf"],
     "availability": "QUOTA_EXHAUSTED",
     "quota": {"remaining": 0, "resetsAt": "2026-07-01T00:00:00Z"}},
    {"id": "wiki-de",     "protocol": "wikipedia",
     "modalities": ["encyclopedia"], "availability": "READY"},
    {"id": "brave-news",  "protocol": "brave",
     "modalities": ["web","news"], "availability": "NO_CREDENTIALS"}
  ]
}
```

Nützlich für Admin-UI und Self-Debug (*"warum hast du nicht
`wiki-de` genommen"* → *"weil ich's nicht wusste, dass es da ist"*).

---

## 8. Settings

Alle Keys laufen durch die Standard-`SettingService`-Cascade
(Tenant → Project → Process). Provider-Instanzen sind Projekt-bound
(§3a) — d.h. ein Projekt sieht nur Endpoints die in seinem Cascade-Stand
deklariert sind.

```
# ── Endpoint-Definitionen ──────────────────────────────────────────
# Pro Endpoint vier Keys: protocol (Pflicht), baseUrl (Pflicht für
# externe Protokolle), credentials (optional, abhängig vom Protokoll),
# enabled (optional, default true). Beliebig viele Endpoints pro
# Protokoll, kein Hard-Cap.
research.endpoint.serper-main.protocol      = serper
research.endpoint.serper-main.baseUrl       = https://google.serper.dev
research.endpoint.serper-main.apiKey        = <PASSWORD>

research.endpoint.serper-eu.protocol        = serper
research.endpoint.serper-eu.baseUrl         = https://eu.serper.dev
research.endpoint.serper-eu.apiKey          = <PASSWORD>

research.endpoint.home-searxng.protocol     = serper     # serper-kompat
research.endpoint.home-searxng.baseUrl      = https://search.home.internal
research.endpoint.home-searxng.apiKey       = <PASSWORD>

research.endpoint.wiki-de.protocol          = wikipedia
research.endpoint.wiki-de.baseUrl           = https://de.wikipedia.org/w/api.php

research.endpoint.openalex.protocol         = openalex
research.endpoint.openalex.contactEmail     = me@x.de    # protocol-extra

research.endpoint.local.protocol            = local-index
research.endpoint.local.indexPath           = /vol/projects/<id>/index

research.endpoint.<id>.enabled              = true|false # default true

# ── Default-Routing (per Modality, zeigt auf Endpoint-IDs) ────────
research.default.web          = serper-main
research.default.image        = serper-main
research.default.video        = serper-main
research.default.pdf          = serper-main
research.default.news         = brave-news
research.default.academic     = openalex
research.default.book         = openlibrary
research.default.encyclopedia = wiki-de
research.default.internal_doc = local

# ── Fallback-Kette (CSV, in Reihenfolge probieren) ────────────────
research.fallback.web         = serper-eu,home-searxng,duckduckgo,wiki-de
research.fallback.news        = duckduckgo
research.fallback.academic    = crossref,arxiv

# ── Service-weite Einstellungen ───────────────────────────────────
research.quota.cache.ttlMinutes  = 10
research.rich.web.num            = 4
research.rich.image.num          = 4
research.rich.video.num          = 2
research.rich.pdf.num            = 2
research.log.retentionDays       = 7                 # tri-state wie WebToolLogService
```

**Validierung**: Endpoints mit unbekanntem `protocol` werden von
`SearchProviderFactory.assemble(...)` still aussortiert und in
`research_providers` als `availability: DISABLED` mit Reason
`unknown_protocol` gemeldet. Operator sieht's, der Startup bricht nicht.

**Default-Endpoints aus `init-settings.yaml`** für frische Tenants:

```yaml
research.endpoint.serper-main.protocol  = serper
research.endpoint.serper-main.baseUrl   = https://google.serper.dev
research.endpoint.serper-main.apiKey    = <bisheriger Wert von web.serper.apiKey>
research.endpoint.wiki-de.protocol      = wikipedia
research.endpoint.wiki-de.baseUrl       = https://de.wikipedia.org/w/api.php
research.default.web                    = serper-main
research.default.image                  = serper-main
research.default.video                  = serper-main
research.default.pdf                    = serper-main
research.default.encyclopedia           = wiki-de
```

**Setting-Migration:** `web.serper.apiKey` wird übergangsweise von
`SerperProtocol` als Fallback gelesen — wenn weder
`research.endpoint.serper-main.apiKey` noch ein anderer
`research.endpoint.*.apiKey` mit `protocol=serper` greift, zieht der
Protokoll-Code den alten Key und loggt eine Deprecation-Warning. Nach
einer Release-Runde entfällt der Fallback.

---

## 9. Agrajag-Integration

### 9.1 Cooldown-Subject

Heute: `AgrajagChecker.handle(toolName, error, ctx)` → Cooldown auf
`toolName`.

Zarniwoop ruft mit
`toolName = "research:<providerInstanceId>:<modality>"`,
**Scope immer `PROJECT`** — gleiche Granularität wie die Instanz selbst
(§3a). Dieselbe `AgrajagChecker`-Methode, kein API-Bruch.
`ToolHealthService` speichert es als eigenes Subject;
`web_search`-Cooldowns aus der Alt-Welt kollidieren nicht.

Damit:
- `serper-main` läuft in Quota → nur `research:serper-main:WEB` (und ggf.
  IMAGE/VIDEO/PDF separat) bekommen Cooldown.
- `serper-eu` bleibt unbeeinträchtigt.
- Tenant B sieht den Cooldown nicht — sein Projekt hat seine eigene
  Instanz mit eigenem Cooldown-Slot.

`ZarniwoopService.isUsable()` macht den Lookup auf demselben Subject und
filtert betroffene Instanzen raus.

### 9.2 Neue Error-Patterns

Erweiterung in `ToolErrorPatternResolver` (Datei-Pattern in
`_vance/agrajag/patterns/*.yaml`, dafür existiert die Bauform schon):

```yaml
- id: research-quota-402
  httpStatus: 402
  classification: QUOTA_EXHAUSTED
  healthAction: MARK_UNAVAILABLE
  cooldown: PT24H
  note: "Endpoint quota depleted (HTTP 402)"

- id: research-quota-429-quota
  httpStatus: 429
  bodyContains: ["quota", "credit", "limit exceeded"]
  classification: QUOTA_EXHAUSTED
  healthAction: MARK_UNAVAILABLE
  cooldown: FROM_RETRY_AFTER
  note: "Endpoint quota depleted (HTTP 429 + quota body)"

- id: research-rate-429
  httpStatus: 429
  classification: INTERMITTENT          # nicht QUOTA — kurzer Cool
  healthAction: NONE
  cooldown: PT30S
  note: "Endpoint rate-limited"
```

`AgrajagCheckResult` braucht keinen Umbau; die neue Klassifikation
`QUOTA_EXHAUSTED` ist eine Append-Operation in
`ToolHealthClassification`.

### 9.3 Recovery

`ToolHealthService` macht Cooldowns automatisch ablauf-basiert
(`nextSpawnAllowedAt`). Bei `FROM_RETRY_AFTER` setzt der Service den
Wert aus dem `Retry-After`-Header der Upstream-Antwort (Erweiterung:
`SearchResult` trägt ein `Map<String,String> upstreamHeaders`-Feld → der
`AgrajagChecker`-Pattern-Resolver liest `Retry-After` darüber). Bei
`QuotaStatus.resetsAt` (Endpoint-spezifisch — z.B. Brave: 1. des
nächsten Monats) bevorzugt der Service diesen Wert vor dem
Default-Cooldown.

---

## 10. Migrationspfad

1. **SPI + Service-Skelett.**
   `vance-toolpack/research/*` (`SearchProtocol`, `SearchProviderInstance`,
   `ProviderInstanceConfig`, Records, Enums) + `ZarniwoopService` +
   `SearchProviderFactory` + `ZarniwoopContentStore` ohne konkrete
   Protokolle. `research_providers`-Tool liefert leere Liste, Service
   kompiliert.

2. **`SerperProtocol` als erstes Protokoll + Default-Endpoint.**
   `SerperProtocol`-Bean (Singleton) implementiert WEB / IMAGE / VIDEO /
   PDF — übernimmt den Code aus den heutigen vier Tools (Endpoints,
   Schema-Parsing, ImageValidator / YouTubeValidator / PdfHEAD-Probe).
   `init-settings.yaml` legt den `serper-main`-Endpoint an und mappt
   `research.default.{web,image,video,pdf} = serper-main`. Übergangsweise
   liest das Protokoll auch den alten `web.serper.apiKey`-Key falls der
   neue fehlt. `currentQuota()` ruft `https://google.serper.dev/account`.

3. **Frontend-Tools live, alt-Tools bleiben.**
   `research_search`, `research_rich`, `research_providers` werden
   ausgeliefert. `web_search`, `image_search`, `video_search`,
   `pdf_search`, `rich_search` bleiben **funktional unverändert** — sie
   verschwinden nicht. Recipes werden eins nach dem anderen auf die
   neuen Tools umgezogen (Eddie zuerst, dann Arthur, dann die
   Worker-Plans).

4. **Agrajag-Patterns aktivieren.**
   `_vance/agrajag/patterns/` bekommt die drei Patterns aus §9.2.
   `QuotaCache` wird scharf geschaltet (proaktiver Check).
   `upstreamHeaders`-Feld in `SearchResult` wird scharf geschaltet
   für die `FROM_RETRY_AFTER`-Auflösung.

5. **Zweite Wave Protokolle.**
   `WikipediaProtocol`, `DuckDuckGoProtocol`, `LocalIndexProtocol` im
   Core. `BraveProtocol`, `TavilyProtocol`, `OpenAlexProtocol` als
   eigene `vance-addon-research-*` Module. Default-Endpoints
   (`wiki-de`, `duckduckgo`, `local`) wandern in `init-settings.yaml`.

6. **Alt-Tools deprecaten.**
   `web_search`/etc. werden auf `deferred = true` umgestellt. LLM sieht
   sie nur noch wenn ausdrücklich gesucht. Discovery-Hint zeigt auf das
   Nachfolger-Tool. Mindestens eine Release-Runde so laufen lassen.

7. **Alt-Tools entfernen.**
   Wenn die Logs zeigen, dass kein Recipe / kein Custom-Skill mehr
   alte Tools aufruft → `@Component`-Annotationen entfernen, Bean-Code
   archivieren. Der `web.serper.apiKey`-Fallback in `SerperProtocol`
   entfällt, der Key wird aus `init-settings.yaml` gestrichen.

8. **Recherche-Modus aktivieren** (siehe §13).
   `ZarniwoopResearchService` + drei Recipes + `research_investigate`-Tool
   ausliefern. Initial nur Standard-Refine (Query-Reformulation) im
   Refine-Recipe; Modality-/Endpoint-Switch folgt in einer zweiten
   Iteration sobald die Telemetrie zeigt wann das tatsächlich greift.

---

## 11. Offene Fragen

- **Multi-Endpoint-Merge.** Soll `research_rich` pro Modality nur die
  default-Instanz fragen, oder gleichzeitig mehrere mergen (z.B. Web von
  `serper-main` *und* `brave-main`, dedupliziert)? v1: nur default.
  Multi-Endpoint-Merge ist v2-Erweiterungspunkt.
- **EXPERT-Tier ohne pin.** Wenn EXPERT-Filter (site/dateRange) gesetzt
  sind aber keine Instanz gepinnt — Fallback wie NORMAL, oder Filter als
  Hard-Constraint? v1: Fallback wie NORMAL, Instanz darf Filter
  ignorieren wenn das Protokoll sie nicht unterstützt. EXPERT mit pin
  ist die "strenge" Variante.
- **Locale-Routing.** Wikipedia / OpenAlex haben sprach-spezifische
  Endpoints — liest das Protokoll `req.locale()`, oder selektiert der
  Dispatcher anhand der Frage-Sprache eine passende Instanz
  (`wiki-de` vs. `wiki-en`)? v1: das Protokoll entscheidet pro Request
  selbst. Wenn das LLM eine spezifische Sprach-Instanz braucht, geht
  das via EXPERT-Pin.
- **Schema-Disclosure.** Sollen die Tool-Schemata die ganze
  Modality-Enum auflisten, oder nur die im Projekt-Scope verfügbaren?
  Statische Enum ist einfacher, aber LLM könnte `modality: book`
  aufrufen ohne dass eine Book-Instanz im Projekt da ist. Vorschlag:
  statische Enum + Service antwortet mit `errorMessage: "no provider
  instance for modality=book"`. `research_providers` zeigt dem LLM was
  da ist, wenn er nachschauen will.
- **Result-Schema-Konvergenz.** Heute hat Image-Search ein anderes
  `results[]`-Schema als Video-Search (embedFence vs. imageUrl).
  Zarniwoop's `SearchHit.extras` lässt das frei — gute Sache (Image hat
  eigene Felder), aber LLM muss pro Modality wissen was er kriegt. Doku
  im Tool-`description()` muss das klarmachen.
- **Protocol-Plugin-API-Stabilität.** Add-ons implementieren
  `SearchProtocol` direkt in `vance-toolpack` — das macht die Schnittstelle
  zu einer öffentlichen API. Erweiterungen (`modalitiesSupported()`-Enum-Werte,
  neue Methoden) müssen `default`-Implementierungen mitbringen, sonst
  brechen externe Add-ons. Versionierung folgt dem `Tool`-Pattern: neue
  Methoden bekommen `default`, breaking changes nur über Major-Release.
- **Instanz-Duplizierung über Projekte.** Bei vielen Projekten mit
  identischer Endpoint-Konfig laufen viele identische
  `SearchProviderInstance`-Objekte im Pod. Das ist akzeptiert (§2), aber
  wenn das HTTP-Connection-Footprint zum Problem wird, könnten Protokolle
  einen geteilten HTTP-Client-Pool als Singleton-Bean injizieren und nur
  die Auth-Header pro Instanz halten. v2-Optimierung.

---

## 12. Tests (Skizze)

- `ZarniwoopServiceTest` — Dispatch-Reihenfolge, Fallback bei Exception,
  Cooldown-Filter, Pin-Instance-Override (EXPERT).
- `SerperProtocolTest` — Schema-Parsing pro Modality (übernimmt heutige
  Tool-Tests). Probt Endpoint-Instanziierung über
  `ProviderInstanceConfig`.
- `SearchProviderFactoryTest` — Assembly aus Settings, Cache-Eviction
  bei `ProjectEnginesStopRequested`, gezielter Evict bei
  `SettingChangedEvent` für `research.endpoint.*`.
- `QuotaCacheTest` — TTL, Refresh-on-miss, parallele Anfragen
  deduplizieren, Project-Scope-Isolation.
- `ZarniwoopAgrajagIntegrationTest` — 429-Antwort → `setCooldown`-Aufruf
  mit korrektem Subject (`research:<instanceId>:<modality>`, Scope
  PROJECT); nächste Anfrage filtert betroffene Instanz; nach Ablauf
  wieder verfügbar; andere Instanzen desselben Protokolls bleiben
  unbeeinflusst.
- `ResearchSearchToolTest` — Schema-Validation, Default-Modality,
  Param-Truncation auf `maxResults=10`.
- `MigrationCompatibilityTest` — alter Setting-Key `web.serper.apiKey`
  wird gelesen wenn neuer Key fehlt; Warning im Log.
- `ZarniwoopResearchServiceTest` — Plan → Execute → Evaluate Happy-Path;
  Refine-Trigger bei `keptHits < minResults`; Refine-Trigger durch
  Plan-Recipe (`continueAfterStep`-Flag) auch bei vollem Treffer-Set;
  Stop bei `refineDepth == maxDepth`; sourceAffinity-Multiplikation;
  Deepen-Limit (max N per Run).
- `ZarniwoopResearchRecipeTest` — Plan-/Evaluate-/Refine-Recipe gegen
  Fixture-Frage liefern stabile JSON-Shapes (gleiches Pattern wie
  `FookRecipeTest`).

---

## 13. Recherche-Modus — `research_investigate`

> **Recherche ist nicht Synthesis.** Output ist eine bewertete,
> sortierte, ggf. gekürzte Trefferliste — keine ausformulierte Antwort,
> kein Bericht, kein Markdown-Text. Wenn der Anrufer aus dem Ergebnis
> einen Text bauen will, ist das sein Job; `research_investigate`
> liefert ihm dafür den kuratierten Korpus.

### 13.1 Abgrenzung

| Aspekt | `research_search` | `research_investigate` |
|---|---|---|
| Eingabe | Query-String | Fragestellung |
| Quelle | ein Provider (+ Fallback) | mehrere Provider parallel, mehrere Wellen |
| LLM-Einsatz | keine | drei LightLlm-Recipes (Plan, Evaluate, Refine-Query) |
| Output | Trefferliste, raw | Trefferliste, **bewertet + sortiert + gefiltert** |
| Laufzeit | sub-second | Sekunden bis 1-2 Minuten |
| Lifecycle | synchroner Tool-Call | synchroner Tool-Call, mit `ProgressEmitter`-Heartbeats wie Fenchurch |

### 13.2 Designentscheidungen

| Frage | Entscheidung | Begründung |
|---|---|---|
| Eigene Worker-Engine? | **Nein**, `LightLlmService` + Recipes + `@Service`-Orchestrator. Heartbeats via `ProgressEmitter` wie Fenchurch. | Bauform ist erprobt (Fook, Discovery, Follow-Up, Fenchurch). Keine `ThinkProcess`-Sichtbarkeit, keine Cross-Pod-Resume-Anforderung in v1. Engine-Upgrade bleibt offen für später falls User-Steering im Loop gewünscht. |
| Recherche-Modell | **Kuration**, nicht Synthesis. Output ist `RankedHitSet`, kein Markdown-Bericht. | Trennt Recherche (Daten finden + bewerten) von Schreiben (Antwort formulieren). Anrufer-Engine entscheidet was sie mit dem Korpus tut. |
| Refine-Strategie | **Konstitutiv, nicht Notfall.** Plan-Recipe darf von Anfang an Erweiterungswellen einplanen. Auch ein zufriedenstellendes erstes Ergebnis kann zu einer breiteren zweiten Welle führen, wenn der Plan das vorsieht. | „Suchraum ausweiten" ist Wesensmerkmal von Recherche, nicht Fallback-Mechanik. Stop-Kriterien greifen zusätzlich, nicht stattdessen. |
| Refine-Achsen | Query-Reformulation, Modality-Switch, Endpoint-Switch — alle drei. Recipe wählt pro Fall, darf mischen. | Nicht hartcodieren — LLM entscheidet was sinnvoll ist. v1 implementiert nur Query-Reformulation, andere Achsen folgen sobald Telemetrie sie braucht. |
| Score-Modell | **Zweidimensional:** `finalScore = relevanceScore × sourceAffinity`. Evaluate-Recipe bewertet Relevanz pro Hit (0..1). Plan-Recipe bestimmt einmal pro Frage eine `sourceAffinity`-Map ({modality/instance → 0..1}). Multiplikation passiert deterministisch im Service. | „Mittelalter aus den News" ist kein guter Treffer, egal wie relevant der einzelne Artikel formuliert. Source-Authority gehört zur Frage, nicht zum Treffer — saubere Trennung. |
| Deepen-Limit | Max **N Hits pro Run** dürfen für Volltext-Inspektion markiert werden (`research.investigate.deepen.maxPerRun`, default 3). | Quota- und Token-Kosten: Volltext-Laden ist teuer. LLM wählt die vielversprechendsten Kandidaten anhand der Snippets, nicht alle. |
| Output-Größe | **Hybrid.** Inline im Tool-Result bis `research.investigate.inline.maxBytes` (default 8 KB), darüber als JSON-Doc im Workspace via `ZarniwoopContentStore` + `reportPath`-Verweis. | Spart LLM-Tokens bei großen Korpora, ohne kleine Recherchen umständlich zu machen. |
| Caching | **Aus per default.** Setting `research.investigate.cache.ttlMinutes` (default 0). | Recherche ist meistens kontextspezifisch, Cache-Treffer riskieren Stale-Daten ohne dass der Anrufer es merkt. Wer Caching will, schaltet's pro Projekt ein. |
| `gaps`-Feld | **Behalten, nur befüllt wenn das Evaluate-Recipe explizit Lücken meldet.** | Hilfreich für Debug + Refine-Trigger; leere Liste ist OK. |

### 13.3 Pipeline

```
ZarniwoopResearchService.investigate(question, scope, ctx)
   │
   1. PLAN ───────────────────────── LightLlm "zarniwoop-research-plan"
   │   in:  question + research_providers-Snapshot + Modality-Whitelist?
   │   out: ResearchPlan
   │        { initialSteps: [ { modality, query, providerPin?, num } ],
   │          sourceAffinity: { "modality:web": 0.7, "modality:academic": 1.0, … },
   │          plannedRefinements: [ { whenCondition: …, achseTried: … } ],
   │          minResults: 5,
   │          deepenBudget: 3 }
   │
   2. EXECUTE ──────────────────── ZarniwoopService.search() parallel
   │   über initialSteps; URL-dedupe; aggregiert raw SearchHit[]
   │
   3. EVALUATE ────────────────── LightLlm "zarniwoop-research-evaluate"
   │   in:  question + raw hits (title/url/snippet/providerInstanceId/modality)
   │   out: pro Hit: { hitId, relevanceScore 0..1, verdict: keep|drop|needsDeeper,
   │                    dropReason?, relevanceNote? (kurz) }
   │   ──> Service multipliziert mit sourceAffinity → finalScore
   │
   4. DEEPEN (optional, limited by deepenBudget) ────────────────────────
   │   für Hits mit verdict=needsDeeper:
   │     loadContent() → Workspace-Stash
   │     LightLlm "zarniwoop-research-evaluate-deep"
   │       sieht Volltext (truncated), liefert finalen relevanceScore
   │       + 1-Satz-Summary pro Hit
   │
   5. REFINE? ─────────────────── LightLlm "zarniwoop-research-refine-query"
   │   trigger:
   │     - Plan hat plannedRefinements vorgesehen → immer
   │     - sonst: nur wenn keptHits.count < minResults
   │              ODER top1Score < goodScoreThreshold (default 0.6)
   │   stop:
   │     - refineDepth >= research.investigate.refine.maxDepth (default 2)
   │     - minResults erreicht UND top1Score >= 0.8
   │   in:  question + bisherige Queries + score-Verteilung + gaps
   │   out: neue Plan-Steps (Query-Reformulation v1; Modality-/Endpoint-Switch v1.5)
   │   ──> goto 2 mit refineDepth+1, neue Hits werden in den Gesamtpool gemerged
   │
   6. RANK & RETURN ─────────────────────────────────────────────────────
       sort keptHits by finalScore desc
       build RankedHitSet
       size < inline.maxBytes → inline im Tool-Result
       size >= inline.maxBytes → write JSON-Doc to ZarniwoopContentStore,
                                  Tool-Result returns top-5 inline + reportPath
```

`ProgressEmitter` während aller Phasen, Heartbeat alle N Sekunden mit
Status-Text (`"Planning research strategy …"`, `"Searching web + academic in parallel …"`, `"Evaluating 14 hits …"`, `"Refining query, second wave …"`, `"Done — 8 relevant results"`). Exakt das Pattern aus
`FenchurchService` Schritt 9-12.

### 13.4 Tool — `research_investigate`

```json
{
  "type": "object",
  "properties": {
    "question":         {"type": "string",  "description": "Die Fragestellung in natürlicher Sprache."},
    "modalities":       {"type": "array", "items": {"type": "string"},
                         "description": "Optional: Whitelist von Modalitäten. Ohne Angabe entscheidet das Plan-Recipe."},
    "minResults":       {"type": "integer", "description": "Override für research.investigate.minResults."},
    "maxRefineDepth":   {"type": "integer", "description": "Override für research.investigate.refine.maxDepth."}
  },
  "required": ["question"]
}
```

`primary: true`. Tool-`description()` macht die Abgrenzung zu
`research_search` explizit:

> *"Use this for **research questions** — multi-source investigations
> that need to find, evaluate, filter, and rank results across several
> endpoints. Slower (seconds to ~1 min) than research_search, returns
> scored hits + 1-sentence summaries. Returns a curated list, NOT a
> written report — synthesise prose yourself from the hits."*

### 13.5 Result-Shape

```java
public record RankedHitSet(
        String question,
        List<RankedHit> keptHits,            // sortiert nach finalScore desc
        List<DroppedHit> droppedHits,        // transparent für Debug, max ~20 Einträge
        int refineDepth,                     // 0 .. maxDepth
        Set<String> instancesUsed,           // ["serper-main", "wiki-de"]
        Map<String, Double> sourceAffinity,  // wie das Plan-Recipe gewichtet hat
        List<String> gaps,                   // explizite Lücken — meist leer
        @Nullable Path reportPath            // gesetzt wenn Result als Doc gestasht wurde
) { }

public record RankedHit(
        String title,
        String url,
        double finalScore,                   // relevance × sourceAffinity
        double relevanceScore,
        double sourceAffinityApplied,
        SearchModality modality,
        String providerInstanceId,
        @Nullable String summary,            // 1 Satz (default) — leer wenn nicht deepened
        @Nullable ContentReference content   // wenn deepen erfolgt ist
) { }

public record DroppedHit(
        String title,
        String url,
        String dropReason
) { }
```

### 13.6 Recipes

Drei interne LightLlm-Recipes (`internal: true`, `engine: jeltz`), liegen
in `_vance/recipes/`:

- **`zarniwoop-research-plan`** — gibt `ResearchPlan`-JSON zurück.
  Prompt-Prefix erklärt das Endpoint-Inventar (wird dynamisch eingefügt),
  fordert Schritte mit `modality` + `query` + optional `providerPin` +
  `num`. Erlaubt mehrere Schritte pro Welle und mehrere geplante
  Refinement-Wellen. `sourceAffinity` als Map pro Modality/Instance ist
  Pflichtfeld.

- **`zarniwoop-research-evaluate`** — gibt pro Hit ein
  `{hitId, relevanceScore, verdict, dropReason?, relevanceNote?}`-Objekt
  zurück. Sieht alle Hits gleichzeitig (für Kalibrierung). Darf max
  `deepenBudget` Hits als `needsDeeper` markieren.

- **`zarniwoop-research-refine-query`** — gibt neue Plan-Steps zurück.
  Sieht: ursprüngliche Frage, alle bisherigen Queries, Score-Verteilung,
  `gaps`-Liste. v1 produziert nur reformulierte Queries (gleiche
  Modality, neue Wörter); v1.5 darf Modality oder Endpoint-Instanz wechseln.

Optionales viertes Recipe `zarniwoop-research-evaluate-deep` für den
Deepen-Schritt — sieht den Volltext-Auszug (max 8 KB Truncation) plus
die Frage und gibt finalen Score + 1-Satz-Summary zurück. In v1 darf das
auch dasselbe Recipe wie evaluate sein, mit erweitertem Input.

### 13.7 Settings

```
research.investigate.minResults              = 5
research.investigate.refine.maxDepth         = 2
research.investigate.goodScoreThreshold      = 0.6     # Stop-Kriterium
research.investigate.deepen.maxPerRun        = 3
research.investigate.inline.maxBytes         = 8192
research.investigate.cache.ttlMinutes        = 0       # off
research.investigate.summary.maxLength       = 200     # Zeichen pro Hit-Summary
research.investigate.summary.locale          = auto    # auto = Sprache der Frage
```

### 13.8 Lifecycle / Project-Scope

`ZarniwoopResearchService` ist ein normaler `@Service`, nicht
project-scoped. Lifecycle-Aspekte:

- **Workspace-Stash**: Deepen-Loads und (falls > inline-Schwellwert)
  der Final-Report landen via `ZarniwoopContentStore` im
  Projekt-Temp-Root. `workspaceService.suspendAll(...)` räumt das
  automatisch ab.
- **Cooldowns** (geerbt aus §9): wenn eine Instanz während der
  Recherche fällt, schaltet `ZarniwoopService` sie pro Projekt ab.
  `research_investigate` läuft mit den verbleibenden Instanzen weiter,
  meldet die Reduktion im `gaps`-Feld.
- **Heartbeats**: Bei Projekt-Suspend mitten in der Recherche bricht
  der Anrufer-Engine die Lane ab (heute schon so). Der Service hat
  keinen persistenten State; ein zweiter Aufruf nach Resume startet
  von vorne.

### 13.9 Was später kommt (v2-Marker)

- **Engine-Upgrade**: `ZarniwoopEngine` mit `pendingMessages`-Inbox, wenn
  User-Steering im Loop gewünscht wird oder Recherchen Pod-Wechsel
  überleben sollen. `ZarniwoopResearchService` bleibt und wird vom
  Engine-Worker gerufen.
- **Modality-/Endpoint-Switch im Refine** (v1.5).
- **Caching mit Frage-Embedding-Similarity** statt exakter Frage-Match
  (v2).
- **Multi-Step-Investigations** mit Folge-Fragen, die aus den `gaps`
  des ersten Reports automatisch eine zweite Recherche anstoßen
  (eigener Use-Case, evtl. ein eigenes Tool `research_followup`).
