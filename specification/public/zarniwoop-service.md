# Vancetope — Zarniwoop Service (Research / Search Provider System)

> Persona: **Zarniwoop** (*The Hitchhiker's Guide to the Galaxy*) — der Imperium-Mitarbeiter, der ein elektronisches Modell des Universums in seinem Büro hat. Wer etwas wissen will, fragt nicht das Universum direkt — er fragt Zarniwoop, und der weiß, welcher Sub-Index zuständig ist.
>
> Zarniwoop ist Vancetope's **Research-/Search-Provider-System**: ein zentraler Dispatcher, eine Plugin-fähige Protocol-SPI, eine projekt-gebundene Factory und eine dünne LLM-Tool-Schicht über mehreren Provider-Backends (Serper, Wikipedia, OpenAlex, arXiv, PubMed, OpenLibrary, HackerNews). Ein Tool-Schema pro Aufgabe, eine Modality-Param-Achse, kein hartes Provider-Coupling im LLM-Vertrag.
>
> Siehe auch: [agrajag-engine](agrajag-engine.md) | [light-llm-service](light-llm-service.md) | [recipes](recipes.md) | [tool-availability](tool-availability.md) | [addon-system](addon-system.md)

---

## 1. Zweck & Abgrenzung

**Problem.** Ohne zentralen Layer braucht jede Such-Modalität (Web, Image, Video, PDF, Academic, Encyclopedia, Books, News) ein eigenes hart verdrahtetes Tool mit eigenem Setting-Key, eigener Result-Form und eigenem Quota-Check. Provider-Ausfall = Total-Ausfall der Modality; neuer Provider = neues Tool + neues LLM-Schema + neuer Migration-PR.

**Lösung.** Zarniwoop trennt drei Schichten:

1. **`SearchProtocol`-SPI** — eine Spring-Bean pro Wire-Format (Serper-JSON, Wikipedia-REST, arXiv-Atom, OpenAlex-JSON, PubMed-E-utilities, …). Wissens-Implementierung des Adapters.
2. **`SearchProviderInstance`** — eine konkrete URL + Credentials + Endpoint-Konfiguration, durch die `SearchProviderFactory` aus den Dokumenten unter `_vance/config/research/` instanziiert. Mehrere Instanzen desselben Protokolls sind erlaubt (`serper-main`, `serper-eu`).
3. **`ZarniwoopService`** — der eine Dispatcher-Einstiegspunkt. Resolved Kandidaten-Cascade für `(scope, modality, tier)`, dispatched, fängt Hard-Failures ab und reicht sie an `AgrajagChecker` für Cooldown-Setzung weiter.

Frontend-Surface sind fünf LLM-Tools (siehe §6), die mit Modality-Param arbeiten. Schema bleibt bei neuen Providern stabil — Add-ons bringen `SearchProtocol`-Beans mit, nicht neue Tools.

**Was Zarniwoop nicht ist:**

- **Kein URL-Loader.** [`web_fetch`](server-tools.md) bleibt orthogonal — Zarniwoop liefert Trefferlisten, fetch lädt Inhalte.
- **Keine eigene Engine.** Single-Shot-Tool-Calls, kein `ThinkProcess`-Lifecycle, kein Lane-Lock. Bauform wie [Fenchurch](fenchurch-service.md) / Fook: Spring-`@Service` + Tool-Adapter.
- **Kein RAG-Index-Owner.** Ein `LocalIndexProtocol` könnte die SPI implementieren und auf den RAG-Stack zugreifen; Zarniwoop bündelt nur Auswahl + Dispatch.
- **Kein LLM-basiertes Re-Ranking pro Hit.** Das übernimmt der `ZarniwoopResearchService` (siehe §7) optional als kurated Pipeline — nicht der Dispatcher selbst.

---

## 2. Architektur-Übersicht

```
                            ┌─────────────────────────┐
   LLM ──tool-call────────► │ research_search /       │
                            │ research_search_expert /│
                            │ research_rich /         │
                            │ research_investigate /  │
                            │ research_providers      │
                            └────────────┬────────────┘
                                         │
                                         ▼
                            ┌─────────────────────────┐
                            │ ZarniwoopService        │
                            │ (dispatch, gating,      │
                            │  Agrajag-Cooldown)      │
                            └────────────┬────────────┘
                                         │
                            ┌────────────┴────────────┐
                            │ SearchProviderFactory   │
                            │ (per-project cache,     │
                            │  ProjectStop-Eviction)  │
                            └────────────┬────────────┘
                                         │
       ┌──────────────────┬──────────────┼──────────────┬──────────────┐
       ▼                  ▼              ▼              ▼              ▼
  SerperProtocol    WikipediaProtocol  OpenAlex...  PubMed...     arXiv...
  (Web/Img/Vid/PDF) (Encyclopedia)     (Academic)   (Academic)    (Academic)
```

**Beteiligte Klassen** (alle in `vance-brain`-Package `de.mhus.vance.brain.zarniwoop`):

| Klasse | Verantwortung |
|---|---|
| `ZarniwoopService` | Single-Shot-Dispatcher. Resolvet Instanz-Cascade für `(scope, modality, tier)`, ruft `search()` auf der Instanz, fängt Throwables und gibt sie an `AgrajagChecker` weiter (Cooldown). |
| `ZarniwoopResearchService` | Curated Multi-Source-Pipeline. Ruft Plan-Recipe → parallele Searches → Evaluate-Recipe → Ranking. Backend des `research_investigate`-Tools. |
| `ZarniwoopGateService` | Pre-Dispatch-Gate. Liest `enabled` aus dem Konfigurations-Dokument (über den Factory-Cache, nicht per Setting-Query), prüft Cooldown via `ToolHealthService`, prüft Quota-Status. Hard-disabled Endpoints fliegen vor dem Call raus. |
| `ZarniwoopContentStore` | Auf-Demand-Loader für Hits mit `ContentInline.STASH_ON_DEMAND`. Lädt Body über `loadContent()` der Instanz, persistiert im `workspaceService`-Temp-Root des Projekts. |
| `ZarniwoopInsightsService` | Hits → Knowledge-Graph-Insights (siehe [knowledge-graph](knowledge-graph.md)). Optional, von `research_investigate` aktiviert. |
| `ZarniwoopUsageCounter` | Persistente Aufzeichnung von Provider-Calls pro Instanz/Modality, MongoDB-Collection `research_call_records`. Speist `QuotaStatus`. |
| `QuotaCache` | In-Memory-TTL-Cache für `QuotaStatus`-Antworten. Vermeidet pro-Call-Quota-Polling beim Provider. |
| `SearchProviderFactory` | Baut pro Projekt aus den Dokumenten unter `_vance/config/research/` konkrete `SearchProviderInstance`-Objekte, cached (Caffeine, 5min TTL), räumt beim `ProjectEnginesStopRequested`-Event auf. Hält die geparsten Configs neben den Instanzen, damit das Gate sie liest statt Settings. |
| `ZarniwoopSettings` | Setting-Key-Konstanten (`PREFIX_ENDPOINT`, `cooldownSubject(...)`, …). Eine Source of Truth für Factory, Dispatcher, Tools. |
| `ZarniwoopException` | RuntimeException für Hard-Failures innerhalb der Service-Schicht. |

---

## 3. Lifecycle & Scope

**Provider-Instanzen sind projekt-gebunden.** Cache-Key ist `(tenantId, projectId)`. Aufruf ohne Projekt-Scope → `ZarniwoopException("research tools require a project scope")`. Das stellt sicher:

- Lifetime hängt am `ProjectLifecycle`. Suspendiert sich das Projekt (`ProjectEnginesStopRequested`-Event), fliegen alle Instanzen aus dem Cache, `dispose()` wird auf jeder gerufen.
- Geladene Bytes (PDFs, HTMLs, Image-Bins via `ZarniwoopContentStore`) landen im `workspaceService`-Temp-Root des Projekts. Der Temp-Root verschwindet mit dem Workspace (Close/Archive); ein Suspend lässt ihn liegen.
- Doppelte Instanzen über Projekte hinweg (Projekt A und B beide mit `serper-main`) sind bewusst akzeptiert. Jede hat eigenen Quota-Cache, eigenen Cooldown, eigenen Workspace. Kein Reference-Counting.

**Setting-Cascade.** Endpoint-Definitionen können auf jeder Ebene leben (Tenant, Project, Process). `SettingService.findByPrefixCascade(...)` löst sie auf — innerste Ebene gewinnt pro Key. Empfehlung: Endpoints werden tenant-weit (`_tenant`) gesetzt, Per-Projekt-Overrides nur im Ausnahmefall (z.B. `_user_*`-Projekt deaktiviert teure Provider).

---

## 4. Search-Contract

Datentypen leben in `vance-toolpack`, Package `de.mhus.vance.toolpack.research`:

### 4.1 `SearchRequest`

```java
record SearchRequest(
    String query,                  // Freitext, required
    SearchModality modality,       // ACADEMIC, WEB, …, required
    SearchTier tier,               // NORMAL | EXPERT, required
    int maxResults,                // > 0
    @Nullable Locale locale,
    @Nullable String pinnedProviderId,    // EXPERT-only: instance-pin
    Map<String,Object> expertParams,      // site, filetype, dateFrom, …
    Map<String,List<String>> facets       // deklarierte Dimensionen, §4.1a
)
```

#### 4.1a Facetten

`facets` ist der **strukturierte** Filter neben dem freien `expertParams`, und der Unterschied ist die Verbindlichkeit:

| | `expertParams` | `facets` |
|---|---|---|
| Vokabular | quellen-eigen, frei | deklariert, mit Werten und Labels |
| Unbekannter Schlüssel | die Quelle ignoriert ihn | die **Quelle fällt aus der Kandidatenliste** |
| Tier | nur EXPERT | jedes |

Deklariert wird über `SearchProviderInstance.facets()` (Typ `de.mhus.vance.toolpack.facet.Facet`, geteilt mit Centauri — siehe `centauri-service.md` §4.3a für Schlüssel-Konvention, Wertesysteme und den 500er-Deckel). Semantik: **Konjunktion über die Schlüssel, Disjunktion innerhalb eines Schlüssels.**

**Kein Feld am Treffer, und hier zwingender als beim Feed.** Eine Suche hat keinen Cursor: ein lokal verworfener Treffer ist einer, der nicht nachrückt, aus einer Rangliste von zwanzig würden drei, und nachladen kann man nicht. Deshalb wird ein Provider, der eine gewählte Dimension nicht deklariert, **übersprungen** statt gefragt — die unrestringierte Antwort still zu liefern wäre die schlechtere Hälfte.

`OdeSearchCapabilities.facets` und `OdeSearchQuery.facets` tragen dasselbe über die Ode-Grenze; `GET /ode/search/facets?key=&parent=` liefert eine Baumebene für zu große Taxonomien.

### 4.2 `SearchModality` (enum, v1 fixiert)

`WEB`, `IMAGE`, `VIDEO`, `PDF`, `NEWS`, `ACADEMIC`, `ENCYCLOPEDIA`, `BOOK`, `MAP`, `CODE`, `INTERNAL_DOC`, `RAG`. Neue Modalitäten sind PR-pflichtig — silent-add über Add-on ist bewusst nicht erlaubt, weil Tool-Schemas die Werte explizit aufzählen.

### 4.3 `SearchTier`

| Tier | Verhalten |
|---|---|
| `NORMAL` | Standard-Dispatch. Cascade über alle aktivierten Instanzen der Modality; **erstes nicht-leeres Ergebnis gewinnt** (§9.3). |
| `EXPERT` | Erweiterte Filter (`expertParams`). Wenn `pinnedProviderId` gesetzt: keine Cascade, exakt diese Instanz oder leer. |

### 4.4 `SearchResult` & `SearchHit`

```java
record SearchResult(
    String query, SearchModality modality, String providerInstanceId,
    SearchTier tier,
    List<SearchHit> hits,
    int returnedCount, int droppedCount,
    @Nullable String note, @Nullable String errorMessage,
    Map<String,String> upstreamHeaders
)

record SearchHit(
    String title, String url,
    @Nullable String snippet, @Nullable String source,
    SearchModality modality,
    @Nullable ContentReference content,    // EMBED_TEXT / STASH_ON_DEMAND
    Map<String,Object> extras              // per-modality additions
)
```

`ContentReference` mit `ContentInline.EMBED_TEXT` trägt kurze Bodies inline (Abstracts, Wiki-Lead-Snippets). `STASH_ON_DEMAND` markiert Bodies, die der `ZarniwoopContentStore` über `SearchProviderInstance.loadContent(...)` lazy lädt.

#### 4.4.1 Der Body-Kanal — wer ihn liest, und wie viel davon

Bis 2026-08-19 las ihn **niemand**: `ContentReference` kam im ganzen Baum nur in den Vertragsdateien
und in den Protokollen vor, die es erzeugen. OpenAlex und arXiv holten den Abstract, Wikipedia den
Artikel-Extract (mit einem eigenen HTTP-Call pro Treffer, Budget 3) — und die Tool-Schicht verwarf
alles davon. Das ist behoben; die Regel gilt seitdem für beide Konsumenten, aber mit **zwei
verschiedenen Grenzen**:

| Konsument | Feld | Kappung | Begründung |
|---|---|---|---|
| LLM-Tools (`research_search`, `_expert`, `_rich`) | `body` in der Treffer-Zeile | **1000 Zeichen**, Schnitt am letzten Wort, Ende auf `…` | ein Abstract ≈ 300–500 Token; zehn akademische Treffer wären 3–5k pro Suche |
| Such-App (REST, app-search) | `SearchHitView.body` | **keine** | im Browser kosten Zeichen nichts |

Die Kappung ist eine **Kostenentscheidung, keine technische**: tausend Zeichen reichen, um zu
beurteilen, ob ein Paper das richtige ist, und genau dafür ist ein Suchergebnis da. Das `…` steht in
der Tool-Beschreibung mit dem Hinweis, die URL zu lesen statt einen gekappten Body als vollständig zu
zitieren — sonst zitiert ein Modell den halben Satz als ganzen.

Die LLM-Form entsteht in **einem** Helper (`SearchHitRows.shape(hit)`), und das ist der eigentliche
Grund, dass es einen gibt: es formten **drei** Tools ihre Treffer-Zeile selbst, und nur
`research_search` schickte Titel/Snippet/Source durch `UntrustedContent.collapseWhitespace`. Eine
Formungsregel in drei Kopien ist, wie zwei davon ohne eine Härtung enden, die die dritte hat — und
einen tausend Zeichen langen Fremdtext dort ungeschützt einzuführen hätte aus einer Unsauberkeit ein
Problem gemacht.

Gehärtet wird **alles, was der Provider geschrieben hat, `extras` eingeschlossen**, und die
kanonischen Felder werden **zuletzt** gesetzt. Beide Hälften zählen: `extras` ist so fremd wie der
Titel daneben, und ein Provider, der einen `title`-Key in `extras` legen kann, überschriebe damit den
bereits kollabierten Wert mit Rohtext — die Härtung, die dieser Helper zentralisiert, wäre am fernen
Ende abwählbar. Zahlen und Booleans gehen unverändert durch, alles Textuelle durch
`collapseWhitespace`.

**`STASH_ON_DEMAND` ist weiterhin halb verdrahtet.** `loadContent` ist nur in `OdeSearchInstance`
implementiert (§5a), **keines** der zehn Built-in-Protokolle überschreibt es, und der einzige
Aufrufer ist der `content`-Endpunkt der Such-App. Kurze Bodies gehören deshalb inline; für Wikipedia
(Volltext statt Snippet) und PubMed (das heute gar keinen Abstract liefert) ist ein `loadContent`
geplant.

### 4.5 `SearchProtocol` (SPI)

```java
interface SearchProtocol {
    String id();                                    // "serper", "pubmed", …
    String displayName();
    Set<SearchModality> modalitiesSupported();
    Set<SearchTier> tiersSupported();
    SearchProviderInstance instantiate(ProviderInstanceConfig cfg);
}
```

`ProviderInstanceConfig` trägt `instanceId`, `protocolId`, `baseUrl`, `credentialKey` und `extras` (alle Setting-Suffixe außerhalb der vier Grundfelder).

### 4.6 `SearchProviderInstance`

```java
interface SearchProviderInstance {
    String id(); String displayName();
    Set<SearchModality> modalities();
    Set<SearchDomain> domains();              // WEB / ACADEMIC / NEWS / …
    Set<SearchTier> tiers();
    ProviderAvailability availability(SearchScope);
    Optional<QuotaStatus> currentQuota(SearchScope);
    @Nullable String statusText(SearchScope); // default null
    String promptHint();                       // default ""
    SearchResult search(SearchRequest, SearchScope);
    default LoadedContent loadContent(ContentReference, SearchScope);
    default void dispose();
}
```

`promptHint()` ist die Markdown-Beschreibung, die der Plan-Recipe-Renderer in den Source-Catalog injiziert — *"PubMed indexes biomedical literature…"*. Add-on-Provider tragen ihren Hint selbst.

---

## 5. Built-in Provider-Katalog

Der `vance-brain`-Default-Bundle bringt diese Protocols mit:

| Protocol-ID | Klasse | Modalities | Key benötigt? | Beschreibung |
|---|---|---|---|---|
| `serper` | `SerperProtocol` | WEB, IMAGE, VIDEO, PDF, NEWS | **ja** (`X-API-KEY`) | Kommerzieller Google-SERP-Provider. Free-Tier 2 500 Calls/Monat. Bedient die vier Multi-Media-Modalities aus einer Quelle. |
| `wikipedia` | `WikipediaProtocol` | ENCYCLOPEDIA, WEB (fallback) | nein | REST-API. Pro Tenant eine Sprache (Setting `baseUrl` mit `de.wikipedia.org` / `en.wikipedia.org`). Lead-Snippets inline. |
| `openalex` | `OpenAlexProtocol` | ACADEMIC | nein | Scholarly Works, 250M+ Papers. Polite-Pool via `contactEmail`. Abstracts inline (inverse-index-Rekonstruktion). |
| `arxiv` | `ArxivProtocol` | ACADEMIC | nein | Atom-XML-API. STEM-Preprints. Abstracts inline. |
| `pubmed` | `PubMedProtocol` | ACADEMIC | nein (optional API-Key für 10 req/s) | NCBI E-utilities, zwei-Call-Flow (esearch → esummary). MEDLINE-Biomedizinik. Abstracts v2 (efetch). |
| `openlibrary` | `OpenLibraryProtocol` | BOOK | nein | Internet-Archive-Buch-Index. |
| `hackernews` | `HackerNewsProtocol` | NEWS, WEB (sekundär) | nein | Algolia-HN-Search-API. Tech-News + Discussions. |
| `searxng` | `SearXNGProtocol` | WEB, NEWS, IMAGE, VIDEO, PDF, ACADEMIC, CODE | nein (self-hosted) | Metasearch über eine eigene Instanz (`GET /search?format=json`). Kategorie-Mapping pro Modality (`general`/`news`/`images`/`videos`/`files`/`science`/`it`); `format=json` muss auf der Instanz an sein — sonst eine **konfigurative** Meldung („does not serve JSON"), kein Cooldown. |
| `exa` | `ExaProtocol` | WEB, NEWS, ACADEMIC | **ja** (`x-api-key`) | Neuronale Suche über die REST-API (`POST /search`). `category: news`/`publication` mappt NEWS/ACADEMIC; Highlights als Body-Kanal. Free-Account: 10 $ Credits/Monat, `402` = erschöpft (§9.3). |
| `firecrawl` | `FirecrawlProtocol` | WEB, NEWS, IMAGE | **optional** (Bearer; keyless = Free-Tier) | `POST /v2/search`, `sources` pro Modality (Web-Treffer tragen `description` als Body, News `snippet`, Images `imageUrl` als Extra). `GET /v2/team/credit-usage` speist `currentQuota()`. Keyless: per-IP-Limits ohne SLA (Relaunch 2026-08-28) — gehört hinter Vertrags-Quellen in die Fallback-Kette. |
| `ode` | `OdeSearchProtocol` | **deklariert die Quelle** | optional (Bearer) | Fremdanwendung, die `vance-ode-zarniwoop` einbettet. Siehe §5a. |

Routing-Hinweis: Bei mehreren ACADEMIC-Instanzen (OpenAlex + arXiv + PubMed gleichzeitig aktiv) entscheidet der `ZarniwoopResearchService` über das Plan-Recipe, welche Quelle welche Affinität zur konkreten Frage hat — der `ZarniwoopService`-Dispatcher allein cascadet stur in der definierten Reihenfolge.

**Add-on-Protokolle.** Beliebige weitere `@Component`-Beans, die `SearchProtocol` implementieren, werden vom `SearchProviderFactory` beim Boot eingesammelt (Constructor `List<SearchProtocol>`). Add-ons brauchen keinen Eingriff in `vance-brain` — sie bringen ihr Protocol und ihre Setting-Form-Erweiterung mit.

---

## 6. LLM-Tools

Sechs Tools, gemeinsame `research_`-Präfixierung. Alle laufen über den `ZarniwoopService`-Dispatcher; Modality ist Parameter, nicht Tool-Achse. Die ersten fünf sind read-only (Korpus zurück in den Turn); `research_document` ist das einzige **mutierende** — es persistiert das Ergebnis (siehe §7a).

| Tool | Was es macht | Wann benutzen |
|---|---|---|
| `research_search` | Standard-Treffer-Liste für `(query, modality)`. `tier=NORMAL`. | Erstkontakt mit einer Frage — der LLM kennt den Provider nicht, will Treffer sehen. |
| `research_search_expert` | Erweiterte Filter (`site`, `filetype`, `dateFrom`, `dateTo`, `domain`, optional `pinnedProviderId`). `tier=EXPERT`. | Gezielte Vertiefung: "nur arxiv.org", "nur 2024-2026", "nur PDFs". |
| `research_rich` | Mixed-Modality-Pass: WEB + IMAGE + VIDEO + NEWS in einem Call, eine query. | "Was gibt es zu X" — der LLM will visuellen Kontext + Web in einem Schritt. |
| `research_investigate` | Curated Pipeline (siehe §7). Plan-Recipe → multi-source-search → Evaluate-Recipe → RankedHitSet. | Tiefe Recherche-Fragen, wo Hit-Filter Wert hat — biomed-Reviews, Cross-Discipline-Synthese. |
| `research_document` | Curated Pipeline **+ Synthese + Persistierung** (siehe §7a): schreibt ein Markdown-Dokument, hängt Quellen als Notes an, gibt Pointer + Summary zurück. Mutierend (`CREATE`). | Wenn das Deliverable ein **Dokument** ist statt einer Chat-Antwort — "recherchiere X und schreib's auf", Hintergrund-Recherche, Übergabe an Sub-Arbeit. |
| `research_providers` | Read-only: listet alle Instanzen im aktuellen Project-Scope plus Availability, Quota-Status, Cooldown-State. | LLM darf vor der Suche schauen, was überhaupt verfügbar ist. UI nutzt's für Provider-Übersicht. |

Tool-Schemas sind in `vance-toolpack` modality-agnostisch — eine neue Modality kommt als neuer Enum-Value, kein neues Tool.

Die Treffer-Zeile der drei Such-Tools trägt `title`/`url`/`snippet`/`source`, die per-Modality-`extras`
(`imageUrl`, `doi`, `citedByCount`, `videoId`, …) und — wo die Quelle eigenen Text mitliefert — ein
gekapptes `body` (§4.4.1).

---

## 7. Curated Research Pipeline (`ZarniwoopResearchService`)

Drei-Phasen-Pipeline hinter `research_investigate`:

### Phase 1 — Plan

`LightLlmService.callForJson(...)` mit Recipe `zarniwoop-research-plan`. Eingabe: Freitext-Frage + verfügbare Provider (rendered als Pebble-Variable `{{ providers }}` aus den `promptHint()`-Strings). Antwort:

```json
{
  "searches": [
    {"query": "…", "modality": "ACADEMIC", "sourceAffinity": {"openalex": 1.0, "pubmed": 1.4}},
    {"query": "…", "modality": "WEB", "sourceAffinity": {"serper-main": 1.0}}
  ],
  "rationale": "…"
}
```

Plan-Recipe ist `internal: true` (siehe [light-llm-service §3](light-llm-service.md)) — kein Spawn-Pfad, nur LightLlm-API.

### Phase 2 — Multi-Source-Search

Parallele `ZarniwoopService.search(...)`-Calls (eigener `ExecutorService`), eine `CompletableFuture` pro Plan-Entry. Hits werden mit ihrer Quelle (`providerInstanceId`) und der Plan-Affinität annotiert in einer `Map<HitKey, HitWithKey>` deduppliziert (URL-normalisiert).

### Phase 3 — Evaluate

`LightLlmService.callForJson(...)` mit Recipe `zarniwoop-research-evaluate`. Eingabe: die deduplizierten Hits + Original-Frage. Antwort pro Hit:

```json
{
  "verdicts": [
    {"key": "…", "verdict": "keep|drop", "relevanceScore": 0.0..1.0, "reason": "…"}
  ]
}
```

Final-Score = `relevanceScore × sourceAffinity` (Plan-Output). Survivors werden sortiert, droppedHits separat als `DroppedHit` zurückgegeben (mit Begründung — wichtig für Audit + LLM-Erklärung).

### v1-Lücken (bewusst)

`RankedHitSet.refineDepth = 0` markiert zwei reservierte Erweiterungspunkte:

- **Deepen.** Kein per-Hit Content-Fetch. Evaluate-Recipe sieht Title + Snippet + Source und entscheidet ohne Body-Dive.
- **Refine.** Keine zweite Query-Welle. Plan produziert eine Welle; bei dünnem Ergebnis entscheidet der Caller (oder End-User), ob er nachschärft.

Beide Lücken sind additiv erweiterbar ohne Vertragsänderung.

---

## 7a. Curated Research → persistiertes Dokument (`research_document`)

`ResearchDocumentService` sitzt **eine Schicht über** `ZarniwoopResearchService` und ist ein **Superset** von `research_investigate`, kein zweiter Research-Pfad: es ruft dasselbe `investigate(...)`, verarbeitet dessen `RankedHitSet` aber nicht im Turn, sondern zu einem persistierten Dokument.

**Abgrenzung (die Kernentscheidung).** `research_investigate` gibt den Korpus **in den Turn** zurück — gut, wenn der Caller inline darüber nachdenkt. `research_document` gibt nur einen **Pointer + Summary** zurück; der Korpus landet im Dokument statt im Kontextfenster. Damit kann ein Parent-Process das (potenziell große) Dokument übergeben und danach mit Range-Reads / grep + der Summary weiterarbeiten, statt den ganzen Body im Kontext zu halten.

**Ablauf (ein Call, kein Process-Spawn):**

1. `investigate(question, scope, ctx)` → `RankedHitSet` (leere `keptHits` ⇒ Abbruch mit klarer Meldung, **kein** leeres Dokument).
2. Synthese via `LightLlmService.callForJson(...)` mit Recipe `research-synthesize` (`internal: true`, engine `jeltz`, Alias `default:research-synthesize,default:analyze`). Input: Frage + die Top-Hits (Titel/URL/Snippet/relevanceNote) + `gaps` als Pebble-Vars. Output: `{title, body, summary, tags}`; `body` zitiert Quellen inline als `[n]`, **ohne** Referenz-Liste (die URLs hängen als Notes).
3. `DocumentService.createText(...)` schreibt das Dokument (Default-Pfad `research/<slug-der-frage>.md`, Kollision → `-N`; expliziter `path` möglich).
4. `setSummary(...)` stampt die Summary maschinen-lesbar auf das Dokument (billiger Wiederverwendungs-Handle für spätere Prozesse).
5. Pro `RankedHit` ein `addNote(...)` — Quelle als Sticky-Note-Zitat (`Titel — relevanceNote`).

**Rollen-Trennung im Dokument:** Notes = Quellen-Zitate; `summary`-Feld = Abstract; `tags` = Marker-Tag `research` + Synthesizer-Tags + Caller-Tags. Bewusst getrennt, nicht vermischt.

**Permission.** Kein SYSTEM-Bypass: das Tool resolved das Projekt wie `doc_write`, enforced `Action.CREATE` **vor** der Recherche (fail-fast, keine verbrannten Tokens) und schreibt unter der `WriteActor`-Autorität des Callers. Ein Caller kann nur dort ein Dokument erzeugen, wo er `CREATE` hat.

**Body-Tiefe** erbt die v1-Lücke aus §7: Synthese läuft aus Snippet + relevanceNote, nicht aus Volltexten. Der **Deepen**-Erweiterungspunkt (§12) ist der Hebel für tiefere Dokumente — orthogonal, ohne Vertragsänderung nachrüstbar.

Routing-Hinweis für Agents: Manual `_vance/manuals/research-to-document.md` (+ Querverweis in `search-tools.md`), zusätzlich über `how_do_i` auffindbar.

---

## 8. Konfiguration

### 8.1 Endpoint-Dokumente

**Ein Dokument pro Provider-Instanz:** `_vance/config/research/<id>.yaml`. **Der
Dateiname ist die Id** und ist frei wählbar (`serper-main`, `serper-eu`,
`pubmed`, `wiki-de`, `home-searxng`).

**Ausgelieferte Quellen-Dokumente.** Die Classpath-Schicht trägt die keyless
Built-ins (`wikipedia`, `openalex`, `arxiv`, `pubmed`, `openlibrary`,
`hackernews`, `firecrawl-keyless`) plus ein **deaktiviertes** `searxng`-Beispiel
(eine lauffähige Instanz-URL kann niemand für den Betreiber erfinden). Eine
frische Installation hat damit sofort Suchquellen; ein Dokument gleichen Namens
unter `_tenant` oder im Projekt ersetzt das ausgelieferte vollständig.

Die Kaskade ist die des `DocumentService` — Projekt → `_tenant` → Classpath,
innerster gewinnt, und zwar **ganzheitlich pro Pfad**: ein Projekt-Dokument
ersetzt das gleichnamige `_tenant`-Dokument vollständig, es wird nicht pro Feld
gemergt.

```yaml
# _vance/config/research/serper-main.yaml
$meta:
  kind: vance-research-source
protocol: serper
baseUrl: https://google.serper.dev
apiKey: "{{secret:research.serper-main.apiKey}}"
enabled: true
```

| Feld | Typ | Required | Bedeutung |
|---|---|---|---|
| `protocol` | string | **ja** | Protocol-ID — muss zu einer `SearchProtocol`-Bean passen. Ohne `protocol` wird die Quelle von der `SearchProviderFactory` ignoriert. |
| `baseUrl` | string | abhängig | Provider-spezifischer Endpoint. Default fällt protokoll-intern zurück (z.B. PubMed → `https://eutils.ncbi.nlm.nih.gov/entrez/eutils`). |
| `apiKey` | string | abhängig | Credential. Serper: required. PubMed: optional (lift rate-limit 3→10 req/s). Siehe unten. |
| `enabled` | bool | nein | Fehlender Wert = `true`. `false` lässt die Instanz im Cache, aber `ZarniwoopGateService` weist Dispatches ab. |
| beliebige weitere | frei | nein | Werden als `extras` an `instantiate(ProviderInstanceConfig)` durchgereicht — mit ihrer YAML-Form, eine Liste bleibt eine Liste. Beispiele: `contactEmail` (OpenAlex, PubMed), `capsTtlSeconds` (`ode`, §5a.4), `userAgent`. |

**Das Credential steht nicht zwangsläufig im Dokument.** `apiKey` nimmt zwei
Formen, und welche davon richtig ist, entscheidet der Einsteller:

- `"{{secret:<key>}}"` — Referenz auf ein `PASSWORD`- oder `HIDDEN`-Setting bzw.
  einen Vault-Eintrag. At rest verschlüsselt.
- `"{noop}sk-abc123"` — erklärtes Literal. Steht im Klartext im Dokument, ist
  also für jeden mit Projekt-READ lesbar und reist über WebDAV und in einen
  Export mit.

Aufgelöst wird **pro Aufruf** in der Factory, über `resolveForConnector` (eine
Suchquelle ist ein Konnektor, kein dynamisches Element) — ein rotiertes Secret
wirkt ohne Cache-Ablauf. Die Protokolle bekommen einen `Supplier` in der
`ProviderInstanceConfig` und lesen selbst keine Settings mehr; das ist der
Grund, warum Serpers Fallback auf `web.serper.apiKey` entfallen ist (dieses
Setting lebt weiter, gehört aber den eigenständigen `web_search`-Tools).

**Angelegt wird über Vorlagen.** Pro mitgeliefertem Protokoll gibt es ein
Document Template `research-source-<protocol>`, Tag
`source`. Es pinnt seinen Zielordner (`folder:`), fragt nur die
protokoll-spezifischen Felder ab und schreibt die Datei an die richtige Stelle.

**Das Dokument trägt einen Kind: `vance-research-source`.** Der Marker
(`$meta.kind`) steht in jeder Vorlage, im Setup-Wizard und im Formular selbst;
er ist es, der das Dokument in der Web-UI in sein Bearbeitungs-Formular öffnet
(Kind-Registry, wie `vance-scheduler`). **Kind und Ort sind unabhängig**: ein
Dokument mit diesem Kind ist überall im Projekt eine Quellen-Definition —
*aktiv* ist es nur unter `_vance/config/research/`. Dokumente von vor dem Kind
bekommen ihre Kind-Zeile von der Schema-Migration `2026-10-03_001` bzw. beim
ersten Speichern aus dem Formular — und ein `doc_write` ohne `kind` in den
Config-Tree vergibt sie automatisch über die Ortserkennung (nächster Absatz).

**Validierung** über den `KindHandler` `ResearchSourceKindHandler`
(`kind_validate` / `POST /documents/validate`) — Findings sind adverbial und
blockieren keinen Schreibvorgang. Die Codes spiegeln, was die
`SearchProviderFactory` sonst still tut (die Quelle fallen lassen):

| Code | Level | Auslöser |
|---|---|---|
| `research-source-parse` | ERROR | Body ist kein YAML-Mapping |
| `research-source-protocol` | ERROR | kein `protocol` gesetzt |
| `research-source-protocol-unknown` | ERROR | Protokoll-Id unbekannt (die Meldung nennt die hier installierten) |
| `research-source-base-url` | WARNING | kein `baseUrl` — die meisten Protokolle verweigern `instantiate` |
| `research-source-credential-undeclared` | WARNING | `apiKey` ist weder `{{secret:…}}`-Referenz noch erklärtes `{noop}`-Literal |

`detects()` ist bei diesem Kind bewusst **nicht** implementiert: die Body-Form
ist die geteilte `SourceConfig`-Form (Feeds und Jaglan-Mounts sehen genauso
aus), ein Detector würde fremde Dokumente beanspruchen. Wohl aber
`detectsPath()`: der Ordner `_vance/config/research/` gehört ausschließlich
diesem Subsystem, also ist *der Ort* der Marker. Ein `doc_write` ohne `kind`
in diesen Tree landet als `vance-research-source` statt als `text` — damit läuft
die Validierung oben auch auf dem Weg, und ein kaputter Body meldet sich,
statt still als Prosa zu verschwinden. Der Body-Marker `$meta.kind` bleibt die
dauerhafte Absicherung; erkannt wird Ort vor Body (Reihenfolge in
`KindRegistry.detectKind(path, content)`).

### 8.2 Routing-Defaults

| Key | Bedeutung |
|---|---|
| `research.default.<modality>` | Default-Provider-Instance-ID, die der Dispatcher zuerst probiert (Lower-Case-Modality). Z.B. `research.default.academic = openalex`. |
| `research.fallback.<modality>` | Komma-getrennte Liste von Fallback-Instanzen. Z.B. `research.fallback.academic = pubmed,arxiv`. |

**Ausgelieferte Defaults (seit 2026-10-05).** Ohne gesetztes Setting läuft die in
`ZarniwoopSettings` hinterlegte Auslieferungskette — sie benennt Wunsch-Instanzen, und eine
**nicht konfigurierte Instanz-Id wird still übersprungen**: die Kette degradiert, statt zu
scheitern (was nicht als Quellen-Dokument existiert, zieht keine Kosten und erzeugt keinen
Fehler).

| Modality | `research.default.<m>` | `research.fallback.<m>` |
|---|---|---|
| `web` | `exa` | `firecrawl,firecrawl-keyless,searxng,wikipedia,hackernews` |
| `news` | `exa` | `firecrawl,hackernews,searxng` |
| `image` | `firecrawl` | `serper,searxng` |
| `video` | `serper` | `searxng` |
| `pdf` | `serper` | `searxng` |
| `academic` | `openalex` | `pubmed,arxiv` |
| `encyclopedia` | `wikipedia` | — |
| `book` | `openlibrary` | — |

Reihenlogik: **Vertrag vor Keyless vor selbstgehostet vor eingebaut** — eine bezahlte
Quelle antwortet zuerst, eine erschöpfte tritt beiseite (§9.3), die nächste übernimmt.
Ein gesetztes Setting ersetzt die Kette vollständig; ein **explizit leer** gesetztes Setting
heißt „keine Kette" — dann greift die Reihenfolge aus `SearchProviderFactory.assemble(scope)`.

Beide Keys werden bevorzugt über das Setting-Form **`research-routing`** gepflegt (§8.4); roh bleiben sie über `setting_set` setzbar, und Projekt-Overrides überschreiben die `_tenant`-Werte über die normale Cascade.

### 8.3 Service-weite Knobs

| Key | Default | Bedeutung |
|---|---|---|
| `research.quota.cache.ttlMinutes` | 5 | `QuotaCache`-TTL pro Provider-Instanz/Modality. |
| `research.factory.cache.ttlMinutes` | 5 | `SearchProviderFactory`-Cache-TTL bevor ein Re-Build aus den Dokumenten passiert. Eine Änderung an einem Quellen-Dokument verkürzt das über `SourceConfigDocumentListener` — ein `_tenant`-Schreiben invalidiert **alle** Projekte des Mandanten, weil die Konfiguration kaskadiert und der Cache pro Projekt gekeyt ist. |
| `research.log.retentionDays` | 30 | Aufbewahrungsdauer des `research_call_records`-Audit-Logs. |

### 8.4 Keine Setting-Form mehr

Es gab eine (`_vance/setting_forms/research.yaml`) mit acht fest verdrahteten
Instanz-Ids und einem `computed:`-Block pro Endpoint, der das `.protocol`-Setting
nachtrug. Sie ist **gelöscht**. Der Grund war nie Bequemlichkeit: die Id saß im
Setting-*Key*, und die Form-Engine rendert nur den *Wert* als Template — ein
Formular für `research.endpoint.<frei-gewählt>.*` ist nicht baubar. Deshalb die
festen Slots, deshalb „weitere laufen über Raw-Settings".

Mit einem Dokument pro Instanz verschwindet das Problem, und an die Stelle des
Formulars treten die Vorlagen aus §8.1 und, am Dokument selbst, das
Bearbeitungs-Formular des Kinds `vance-research-source`. Was **bleibt**, ist das Routing
(§8.2): dort benennt der Key eine Modalität, also einen Enum-Wert, und das kann
eine Form rendern: das Setting-Form **`research-routing`**
(`_vance/setting_forms/research-routing.yaml`) — pro Modalität ein `default`-Feld
als Picker über die konfigurierten Quellen (`choicesFrom: research-sources`,
[setting-forms §3](setting-forms.md#dynamische-choices-choicesfrom)) und ein
`fallback`-Feld als Komma-Liste. Damit hat die Research-Konfiguration für beide
Seiten eine Oberfläche: Quellen als Dokumente mit Kinds-Formular (§8.1),
Routing als Setting-Form. Beim Anlegen neuer Quellen-Vorlagen muss das Formular
nicht angefasst werden — die Choices kommen live aus dem Dokument-Bestand.

Add-on-Protokolle bringen ihre eigene Vorlage mit — sie liegt in den Resources
des Moduls, das das Protokoll definiert. Eine Vorlage ohne ihr Protokoll wäre
nutzlos.

---

## 9. Failure-Handling & Cooldowns

Zarniwoop hat **keine eigene Cooldown-Mechanik**. Hard-Failures werden an `AgrajagChecker` weitergereicht, der via `ToolHealthService` einen Cooldown-Eintrag schreibt:

```
Subject:    research:<providerInstanceId>:<modality>
Scope:      PROJECT
Source:     Throwable (Provider-spezifische Klassifikation in AgrajagChecker)
```

Das hat zwei wichtige Eigenschaften:

1. **Modality-isoliert.** Ein Image-429 von `serper-main` kappt nicht Web-Searches derselben Instanz.
2. **Instanz-isoliert.** Ein Ausfall von `serper-main` kappt nicht `serper-eu`.

Während eines aktiven Cooldowns überspringt `ZarniwoopGateService` die Instanz und der Dispatcher fällt durch die Cascade weiter.

### 9.1 ProviderAvailability-Schritte

| `ProviderAvailability` | Was Dispatcher tut |
|---|---|
| `READY` | Aufruf. |
| `EXHAUSTED` (Quota leer) | Skip, ohne neuen Cooldown — quota-Zustand wird via `QuotaCache` periodisch revalidiert. |
| `COOLDOWN` (`AgrajagChecker` aktiv) | Skip bis Cooldown-Ende. |
| `DISABLED` (`enabled=false` oder kein `baseUrl`) | Skip permanent (bis Setting-Reload). |

### 9.2 Soft- vs Hard-Failure

`SearchResult.errorMessage != null` → Soft-Failure, kein Cooldown, Dispatcher cascadet weiter. (Beispiel: PubMed wird mit `modality=WEB` aufgerufen — Soft-Failure, da Modality nicht supported.)

Throwable aus `search(...)` → Hard-Failure, geht an Agrajag, Cooldown-Eintrag.

### 9.3 Typisierte Zustände: Erschöpfung und Rate-Limit (seit 2026-10-05)

Zwei Zustände sind **keine Analyse-Fälle** und laufen deshalb nicht als generischer
Hard-Failure durch Agrajag:

| Zustand | Signal (Vertrag in `vance-toolpack.research`) | Was der Dispatcher tut |
|---|---|---|
| **Quota erschöpft** | `SearchQuotaExceededException` mit `resetsAt` — die Protokolle werfen sie bei `402` / „out of credits" (Exa: Credits/Key-Budget, Firecrawl: Plan-Credits) | Quota-Cooldown bis `resetsAt` (sonst 24 h) auf `research:<instanz>:<modality>`, **Kaskade läuft weiter**: die Quelle tritt beiseite, statt die Suche mitzunehmen. Kein Agrajag — eine leere Quota ist ein bekannter, terminierter Zustand, kein Defekt |
| **Rate-Limit / Druck** | `SearchProviderHttpException` (Status + geparster `Retry-After`; implementiert `RetryAfterError`) | Hard-Failure → Agrajag; die Pattern-Regel `cooldown: header:retry-after` löst jetzt den **echten** Hinweis aus — die Zeile stand seit jeher in `_vance/agrajag/error-patterns.yaml`, vorher fiel sie still auf 30 s zurück |

Beide Pfade teilen sich `applyQuotaCooldown` mit dem proaktiven Gate (§9.1): dieselbe
Subject-Form, dieselbe UserId-Logik. Dass **leere Ergebnisse weiterreichen** (§4.3), ist
dieselbe Denkweise: ein Default, der nichts weiß, verhungert seine Fallbacks nicht —
„leer ist kein Fehler" und „leer ist kein Ergebnis" gelten gleichzeitig.

---

## 10. Metrics

Micrometer-Counter und -Timer, alle unter `vance.research.*`. Tags sind low-cardinality (siehe CLAUDE.md §Metriken) — `tenantId`/`projectId`/Mongo-IDs niemals als Tag.

| Metric | Tags | Was |
|---|---|---|
| `vance.research.dispatch` | `modality`, `tier`, `outcome` (`success`/`empty`/`error`/`disabled`/`cooldown`) | Counter aller Dispatcher-Aufrufe. |
| `vance.research.provider.calls` | `protocol`, `instance`, `modality`, `outcome` | Counter pro Provider-Instance-Aufruf. |
| `vance.research.provider.duration` | `protocol`, `instance`, `outcome` | Timer pro Provider-Aufruf. |
| `vance.research.curated.runs` | `outcome` (`success`/`plan_failed`/`evaluate_failed`/`empty`) | Counter über `ZarniwoopResearchService`-Pipeline-Runs. |
| `vance.research.curated.duration` | `outcome` | Timer der Curated-Pipeline (Phase-1 + Phase-2 + Phase-3 zusammen). |
| `vance.research.quota.lookups` | `instance`, `modality`, `source` (`cache`/`provider`) | Wie oft Quota aus Cache vs. Provider-Call gezogen wurde. |

Scrape-Endpoint: `/actuator/prometheus`.

---

## 11. Audit & Usage-Counter

`ZarniwoopUsageCounter` schreibt für jeden Provider-Call eine Zeile in die MongoDB-Collection `research_call_records`:

```
{ tenantId, projectId, instanceId, protocol, modality, tier,
  queryHash,                  // SHA-256 des query-Strings, nicht der Klartext
  hitCount, ok, errorMessage,
  startedAt, durationMs }
```

Retention via `research.log.retentionDays`. Kein Klartext-Query in der Persistenz (Datenschutz / Logs sind nicht für Inhalt). Daraus gewinnt `currentQuota()` (Provider-spezifisch) seine Verbrauchszahlen für lokal getrackte Quotas.

---

## 12. Status & Roadmap

**v1 (produktiv).** Alle in §2 genannten Klassen sind implementiert, alle in §5 gelisteten Protokolle laufen — inklusive `ode` (§5a), dessen Ode-Gegenstück `vance-ode-zarniwoop` im Ode-Repo liegt, und seit **2026-10-05** die drei REST-Quellen `searxng`/`exa`/`firecrawl` samt Exhaustion-Fallbacks (§9.3), Auslieferungs-Routing (§8.2) und ausgelieferten keyless Quellen-Dokumenten (§8.1). Wire-Entscheidung „REST statt MCP" inkl. Free-Tier-Rechnung und Live-Probes: `planning/archive/zarniwoop-exa-firecrawl-searxng.md`. Setting-Form `research-routing.yaml` (§8.4) pflegt das Routing. `ZarniwoopResearchService` läuft hinter `research_investigate`; `ResearchDocumentService` hinter `research_document` (§7a). Tests in `vance-brain/src/test/java/de/mhus/vance/brain/zarniwoop/`.

**v2 — Erweiterungspunkte:**

- **Deepen.** Per-Hit-Body-Fetch (`loadContent()`) als optionaler Step zwischen Phase 2 und Phase 3 der Curated-Pipeline. Hilft bei Abstracts, die nicht inline kommen (z.B. PubMed-efetch). Aktivierungs-Flag: `RankedHitSet.refineDepth > 0`.
- **Refine.** Zweite Plan-Welle, wenn Phase-3 unter Threshold-Hits liefert. LightLlm-Recipe rendert "die ersten Treffer waren X, formuliere die Suche neu".
- **Re-Rank-Recipe** (`research.rerank.recipe`) — generisches LLM-basiertes Re-Ranking als optionale Phase, orthogonal zur Curated-Pipeline.
- **`LocalIndexProtocol`** — Anbindung des RAG-Stacks an die SPI, sodass Knowledge-Base-Treffer in derselben Pipeline wie Web/Academic-Hits landen.
- **Multi-Sprache Wikipedia** — pro Tenant aktuell eine Sprache. v2: mehrere `wiki-<lang>`-Instanzen parallel mit Sprach-Routing.

Reihenfolge ist priorisiert nach Caller-Bedarf — bisher gibt es keinen harten Treiber für eine konkrete Roadmap.

---

## Referenzen

- Implementierung: `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/zarniwoop/`
- Toolpack-Contract: `repos/vance/server/vance-toolpack/src/main/java/de/mhus/vance/toolpack/research/`
- Setting-Form: `repos/vance/server/vance-brain/src/main/resources/vance-defaults/_vance/setting_forms/research.yaml`
- Recipes: `repos/vance/server/vance-brain/src/main/resources/vance-defaults/_vance/recipes/zarniwoop-research-plan.yaml`, `zarniwoop-research-evaluate.yaml`, `web-research.yaml`, `research-synthesize.yaml` (§7a)
- Manuals: `_vance/manuals/search-tools.md`, `_vance/manuals/research-to-document.md` (§7a), `_vance/manuals/ode-search-source.md` (§5a)
- Ode-Gegenstück (§5a): `repos/vance-ode/vance-ode-zarniwoop/`, Wache in `repos/vance-ode/vance-ode-core/src/main/java/de/mhus/vance/ode/inbound/`
- Tests: `repos/vance/server/vance-brain/src/test/java/de/mhus/vance/brain/zarniwoop/`
- Planning-Historie (älter, breiter, teilweise forward-looking): `planning/archive/zarniwoop-service.md`, `planning/zarniwoop-ode.md` (§5a)
