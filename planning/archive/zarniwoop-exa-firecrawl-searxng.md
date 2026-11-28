# Plan — Zarniwoop: Exa, Firecrawl, SearXNG + Exhaustion-Fallbacks & Defaults

> **Status:** **umgesetzt 2026-10-05** (alle vier Schritte). Dispatcher: Empty-Cascade,
> Exhaustion-Pfad (`SearchQuotaExceededException`/`SearchProviderHttpException` +
> `RetryAfterError`), Routing-Defaults, ausgelieferte keyless Quellen; Protokolle
> `searxng`/`exa`/`firecrawl` über REST (§3); Spec §4.3/§5/§8.1/§8.2/§9.3/§12, Manual
> `search-tools.md`, `agent/subsystems.md` und `readme/zarniwoop-search-sources.md`
> nachgezogen. `./wb build` grün (Tests neu: 6+6+5 Protokolle, 3+3+13 Dispatcher/Defaults,
> 10 Agrajag). Aus `instructions/_todo.md` („firecrawl und exa anbinden,
> https://mcp.firecrawl.dev/v2/mcp und https://mcp.exa.ai/mcp, SearXNG, exhaustion fallbacks und
> defaults"). Architektur-Entscheidung gefallen **2026-10-05**: **REST statt MCP** (§2), Free-Tier
> wird **nicht** über verstecktes MCP abgegriffen (§2.1). Umsetzung in `vance-brain`
> (`de.mhus.vance.brain.zarniwoop`), nicht als Addon. Die vier offenen Punkte aus §9 sind am
> **2026-10-05 entschieden** (§9, jeweils mit Antwort notiert) — der Plan ist umsetzungsbereit.
>
> **Vorgehen:** erst Umsetzung, danach Spec. `specification/public/zarniwoop-service.md`,
> `agent/subsystems.md` und `readme/` werden **nach** der Implementierung am tatsächlich gebauten
> Stand ergänzt — nicht vorher mit Absichten gefüllt.
## 1. Ziel & Abgrenzung

**Drei Ziele, ein Track:**

1. **Drei neue Such-Quellen** im Zarniwoop-Quellen-Register: `exa`, `firecrawl`, `searxng` — je ein
   `SearchProtocol` in `vance-brain`, konfiguriert als Quellen-Dokument unter
   `_vance/config/research/<id>.yaml` wie alle anderen.
2. **Exhaustion-Fallbacks:** eine erschöpfte (Quota) oder ausgefallene Quelle fällt durch die
   Kaskade; ein **leeres** Ergebnis reicht heute *nicht* weiter und soll es künftig tun.
3. **Defaults:** ausgelieferte Quellen-Dokumente (keyless Built-ins) + Default-Routing-Ketten, damit
   Recherche ohne Konfiguration läuft und bezahlte Quellen sich selbst aus der Kette nehmen, wenn
   ihre Quota leer ist.

**Nicht im Scope (bewusst):**

- **MCP-Transport für Such-Quellen.** Begründung §2. Der MCP-Client in `vance-toolpack/mcp`
  bleibt, wo er ist: `foot-tool-packs` (MCP-Packs für Agent-Tools).
- Firecrawls `firecrawl_scrape`/`crawl`/`interact` als **Agent-Tools** — das gehört zu
  `server-tools`/`foot-tool-packs`, nicht in den Such-Dispatcher.
- Exa Agent / deep-Search-Typen, Firecrawl Agent/Monitor/Alexandria.
- Firecrawl Research-Index (`GET …/research/search`) als ACADEMIC-Quelle — **v2 vorgemerkt**,
  in v1 bedient ACADEMIC weiter OpenAlex/arXiv/PubMed.
- Betrieb einer SearXNG-Instanz (liegt in `../infrastructure/`, nicht hier).

## 2. Entscheidung: REST statt MCP (geklärt 2026-10-05)

Die `_todo`-Zeile nennt die MCP-URLs beider Anbieter. Geprüft gegen beide Wire-Flächen
(Live-Probes 2026-10-05) und **verworfen** zugunsten der REST-Such-Endpunkte:

| Argument | Befund |
|---|---|
| **Rolle in der Kaskade** | Eine Quelle ist ein Dienst, den ein Dispatcher deterministisch und budgetiert abfragt. Die MCP-Flächen sind *Agent-Tool-Surfaces*: Firecrawl hängt `agent_hints` an (Prosa-Steuerung ans Modell) und hat `objective`; Exas Default-Tool `web_search_exa` liefert **kein typisiertes Ergebnis**, sondern „Title: … Highlights: …"-Prosa. |
| **Vertrag vs. Präsentation** | REST ist der versionierte Datenvertrag (JSON-Schema, Fehlercodes). MCP-Tools sind eine Präsentationsschicht darüber. Die drei Quellen-Zusicherungen (cachebar, Sekunden, leeres Ergebnis ist kein Fehler) sind HTTP-Eigenschaften. |
| **MCP hat in Vance schon einen Platz** | `foot-tool-packs` + `server-tools`. Wollen wir Firecrawl-Tools für den Agenten, gehen sie dorthin — die Trennung hält beide Flächen ehrlich. |
| **Quota nur bei REST echt** | Exa: `costDollars` pro Call + dokumentierter `402`. Firecrawl: `creditsUsed` + `GET /v2/credit-usage`. Über MCP läge das in Tool-Payloads verstreut. |
| **Auth** | `x-api-key` / `Bearer fc-…` passen 1:1 aufs `apiKey`-Feld der Quellen-Dokumente (`{{secret:…}}`-Auflösung der Factory). |

**Belegende Live-Probes (2026-10-05, keyless):** Exa MCP `web_search_exa` → Prosa,
`web_search_advanced_exa` (über `?tools=`) → JSON; Firecrawl MCP `firecrawl_search` → JSON
(`data.web[]`, `creditsUsed`, `agent_hints`); **Firecrawl REST `POST /v2/search` und `/v1/search`
antworten ohne `Authorization`** — der Keyless-Zugang ist eine Eigenschaft der REST-API.

### 2.1 Free-Tiers — und warum „MCP verstecken" vom Tisch ist

| | Free-Tier | Bedingung | Vertrag |
|---|---|---|---|
| **Exa** | **$10 Credits / Monat** (Reset, keine Akkumulation) + $10 Einmal-Bonus | Free-**Account**, REST `x-api-key` | dokumentiert: 10 QPS, `402` bei leer, `429` + `Retry-After` |
| **Firecrawl** | **1.000 Credits / Monat** (keine Karte) **und** keyless | Account *oder* kein Key | Free-Plan dokumentiert; keyless **undokumentiert** (per-IP, kein SLA) |
| **SearXNG** | unbegrenzt | self-hosted, kein Key | eigene Instanz |

Rechnung für die Vance-Arbeitslast (menschen-/agentgetaktet, grob 10–100 Suchen/Tag): Exa-Suche
(auto, ≤10 Treffer) ≈ **$0,004** → $10/Monat ≈ **~2.500 Suchen/Monat**; Firecrawl ≈ 1 Credit/Suche →
**~1.000 Suchen/Monat**. Beide Free-Tiers decken den Normalbetrieb kostenlos — **über denselben
REST-Weg**, den wir ohnehin bauen.

Damit ist die Idee „MCP verstecken, um free abzugreifen" obsolet: Exas Free-Account-Tier schlägt
den Keyless-MCP-Zugang in jeder Hinsicht (dokumentiert statt undokumentiert), und Firecrawl-Keyless
läuft genauso über REST. Kein zweites Wire, kein Handshake, keine Tool-Payload-Parserei.

### 2.2 Risiken der Keyless-Tiers (dokumentiert, nicht ignoriert)

- **Per-IP-Budget:** geteilte Egress-IP im Cluster (ein Cluster) = ein Budget für alle Pods.
- **Kein SLA:** Limits und Bedingungen können sich ändern; Firecrawl war schon einmal von keyless
  zu Accounts gewechselt (Relaunch 28.08.2026).
- **ToS/Fair Use:** keyless ist als „free for agents" beworben, bleibt aber unverbindlich.

Deshalb steht keyless in der Kette **hinter** Quellen mit Vertrag und **neben** SearXNG — ein
Ausfall ist ein Ketten-Fall-through (§4), kein Totalausfall.

## 3. Wire-Mapping (gemessen, Stand 2026-10-05)

Alle drei Protokolle hängen als `@Component`-`SearchProtocol`-Beans unter
`vance-brain/src/main/java/de/mhus/vance/brain/zarniwoop/protocols/` und werden wie Serper aus
einem Quellen-Dokument instanziiert. Treffer laufen durch `SearchHitRows.shape()` — `body` auf
**1000 Zeichen** gekappt, alles Fremde durch `collapseWhitespace`, `extras` mitgehärtet.

### 3.1 `exa` — `ExaProtocol`

| | |
|---|---|
| Call | `POST https://api.exa.ai/search` (`x-api-key`), `baseUrl`-Default `https://api.exa.ai` |
| Request | `query`, `numResults` (= `maxResults`, Deckel 100), `type` (Default `auto`), `category`, `includeDomains`/`excludeDomains`, `startPublishedDate`/`endPublishedDate`, `contents: {highlights: true}` |
| Response | `results[]`: `title`/`url` → Kernfelder, `highlights[0]` → `snippet`, `text` → `body`, `publishedDate`/`author`/`image`/`favicon` → `extras`; `costDollars`, `searchTime` |
| Modalitäten | `WEB` (ohne `category`), `NEWS` (`category: news`), `ACADEMIC` (`category: publication`) |
| expertParams (Durchreiche) | `type`, `category`, `includeDomains`, `excludeDomains`, `startPublishedDate`, `endPublishedDate` |
| Quota/Exhaustion | **`402` = Quota erschöpft** (`SearchQuotaExceededException`, Reset: Monatserster bzw. Key-Budget), **`429`** → Cooldown via `Retry-After`; `costDollars` pro Call wird **nicht** im Usage-Counter vermerkt (bewusst weggelassen) |
| Credential | **required** (Free-Account-Key), `{{secret:…}}` |

### 3.2 `firecrawl` — `FirecrawlProtocol`

| | |
|---|---|
| Call | `POST https://api.firecrawl.dev/v2/search` (`Authorization: Bearer fc-…`), `baseUrl`-Default `https://api.firecrawl.dev` |
| Request | `query`, `limit`, `sources: [web,news,images]` je Modality, `categories`, `tbs`, `includeDomains`/`excludeDomains` |
| Response | `data.web[]`/`data.news[]`/`data.images[]`: `url`/`title`/`description`→`body`/`snippet`, `position`, `category` → `extras` (bei `images`: Bild-URL → `extras.imageUrl`); **`creditsUsed`** pro Call |
| Modalitäten | `WEB`, `NEWS`, `IMAGE` |
| expertParams | `sources`, `categories`, `tbs`, `includeDomains`, `excludeDomains` |
| Quota/Exhaustion | `GET /v2/team/credit-usage` → `currentQuota()` (Restbestand, Plan-Limit, Perioden-Ende); `429` → `Retry-After`-Cooldown; `creditsUsed` pro Call bleibt unvermerkt |
| Credential | **optional** — ohne Key = Keyless-Tier (§2.2). `availability()` bleibt `READY`; `statusText()` nennt „keyless (per-IP free tier)", damit Insights den Zustand zeigt |

### 3.3 `searxng` — `SearXNGProtocol`

| | |
|---|---|
| Call | `GET {baseUrl}/search?q=…&format=json&categories=…&language=…&time_range=…&pageno=…`, **kein Key** |
| Response | `results[]`: `url`/`title`/`content`→`body`, `publishedDate`, `img_src`→`extras.imageUrl`, `engine`→`source`; `answers`/`suggestions` optional nach `extras` |
| Modalitäten | Kategorie-Mapping: `general`→`WEB`, `news`→`NEWS`, `images`→`IMAGE`, `videos`→`VIDEO`, `files`→`PDF`, `science`→`ACADEMIC`, `it`→`CODE` |
| expertParams | `language`, `time_range`, `pageno`, `safesearch` |
| Quota | keine |
| Credential | keine; `baseUrl` = Instanz-URL, **required** |
| Hinweis | `format=json` muss die Instanz erlauben (`formats:` in deren `settings.yml`) — verweigert sie es, ist das eine **konfigurative** Meldung („instance does not serve JSON"), kein Cooldown |

## 4. Exhaustion-Fallbacks (Dispatcher-Änderung)

Ist-Stand: `ZarniwoopService.resolveProviders()` ordnet `default` → `fallbacks` → alle
unterstützenden Instanzen; `isUsable()` filtert DISABLED / Cooldown / proaktive Quota-Zero; der
Dispatcher nimmt das **erste `ok()`-Ergebnis** (`ok()` = „kein `errorMessage`") — auch wenn es
**null Treffer** hat. Zwei Lücken:

### 4.1 Leeres Ergebnis reicht weiter (Verhaltensänderung)

`ZarniwoopService.search()`: Kaskade stoppt künftig erst bei **nicht-leerem** Treffer-Set. Die
erste leere Antwort wird als `lastEmpty` gemerkt und nur zurückgegeben, wenn **alle** Kandidaten
leer/fehlgeschlagen sind. Begründung: die Fallback-Kette (§5.2) ist genau dafür gebaut — ein
erschöpftes/ungeeignetes Default antwortet oft leer, nicht mit Fehler. „Leer ist kein Fehler"
(Quellen-Zusicherung) bleibt wahr: leer wird nicht geahndet, nur weitergereicht.

- Metric `vance.research.dispatch` bekommt das Outcome `empty` verlässlich auch beim
  Weiterreichen (Tag-Werte bleiben wie in Spec §10).
- Spec §4.3 („erste OK-Antwort gewinnt") wird nach der Umsetzung angepasst.

### 4.2 Quota-Erschöpfung als eigener Pfad

`ProviderAvailability.QUOTA_EXHAUSTED` existiert als Enum-Wert **ohne Produzenten**. Änderung:

- Protokolle melden Erschöpfung **typisiert** statt als generischen Hard-Failure:
  - **Exa `402`** (Credits leer / Key-Budget erreicht) → `QUOTA_EXHAUSTED` mit `resetsAt`
    (Monatserster bzw. aus der Fehler-Antwort), analog zum bestehenden proaktiven
    Quota-Zero-Gate in `ZarniwoopService.applyProactiveQuotaCooldown`.
  - **`429`** bleibt Hard-Failure → Agrajag, Cooldown-Dauer aus `Retry-After`
    (Mechanismus `COOLDOWN_FROM_RETRY_AFTER` existiert).
  - Firecrawl: `creditsUsed` gegen `GET /v2/credit-usage` → `currentQuota()`; bei `remaining <= 0`
    greift das bestehende proaktive Gate.
- In beiden Fällen: **kein** generischer 24h-Cooldown über einen „kaputt"-Signal — eine leere
  Quota ist ein bekannter, terminierter Zustand. Die Kaskade läuft weiter (§4.1 + `isUsable`).

### 4.3 Was unverändert bleibt

Agrajag-Cooldowns für echte Ausfälle, `ZarniwoopGateService` (`enabled=false`), Facet-Filter,
`pinnedProviderId` (EXPERT, keine Kaskade), Soft- vs. Hard-Failure-Trennung aus Spec §9.2.

## 5. Defaults

### 5.1 Ausgelieferte Quellen-Dokumente

Die Lookup-Kaskade des `DocumentService` endet in der Classpath-Schicht
(`vance-defaults/<path>`, `LookupResult.Layer.RESOURCE`) — ausgelieferte Quellen-Dokumente sind
also ohne DB-Seed wirksam. Neu unter
`vance-brain/src/main/resources/vance-defaults/_vance/config/research/`:

| Dokument | protocol | enabled | Anmerkung |
|---|---|---|---|
| `wikipedia.yaml` | `wikipedia` | `true` | keyless Built-in |
| `openalex.yaml` | `openalex` | `true` | keyless |
| `arxiv.yaml` | `arxiv` | `true` | keyless |
| `pubmed.yaml` | `pubmed` | `true` | keyless |
| `openlibrary.yaml` | `openlibrary` | `true` | keyless |
| `hackernews.yaml` | `hackernews` | `true` | keyless |
| `firecrawl-keyless.yaml` | `firecrawl` | `true` | **ohne `apiKey`** — Keyless-Tier, §2.2-Risiken als Kommentar im Dokument |
| `searxng.yaml` | `searxng` | `false` | Beispiel mit `baseUrl`-Platzhalter (`http://searxng:8080`) — eine lauffähige Instanz kann niemand für den Betreiber erfinden |

Die zwei neuen Dokumente (`firecrawl-keyless`, `searxng`) kommen **mit ihren Protokollen** in
Schritt 2/3 — ein Dokument für einen noch unbekannten Protocol-Id würde die Factory nur mit
einer Warnung überspringen. Die sechs keyless Built-ins sind in Schritt 1 ausgeliefert.
Der §5.1-Listing-Check ist erledigt: `listByPrefixCascade` mischt die Ressourcen-Schicht zuerst,
`_tenant` und Projekt überschreiben pro Datei (ganzheitlich) — gedeckt durch
`ShippedResearchSourcesTest`.

**Check im Schritt 1:** das *Listing* der Quellen muss die Classpath-Schicht sehen
(`SearchProviderFactory.assemble` → `SourceConfigLoader`; `DocumentService` kennt das Glob
`classpath:vance-defaults/<prefix>*`). Lookup-Kaskade und Listing-Kaskade müssen gleiche
Priorität haben (Projekt → `_tenant` → Classpath, ganzheitlich pro Datei).

**Projekt-/Mandanten-Overrides gewinnen** wie überall: ein gleichnamiges Dokument unter
`_tenant` oder im Projekt ersetzt die ausgelieferte Datei vollständig.

### 5.2 Routing-Defaults

Als Auslieferungswerte für `research.default.<modality>` / `research.fallback.<modality>`
(Setting-Form `research-routing` bleibt die Oberfläche). **Nicht konfigurierte Instanz-Ids werden
von `resolveProviders` still übersprungen** — die Kette degradiert also elegant: was nicht als
Quellen-Dokument existiert, zieht keine Kosten und erzeugt keinen Fehler.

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

Reihenlogik: **Vertrag vor Keyless vor selbstgehostet vor eingebaut** — `serper` bleibt dort
erste Wahl, wo es die einzige Multi-Media-Quelle ist. Die Kette ist Vorschlag und per
`research-routing`-Formular änderbar (§9 offene Punkte).

### 5.3 Settings

Keine neuen Setting-Keys außer den Routing-Defaults. „Ein Per-Instanz-Knopf kommt in die
Quellen-Datei, nie in einen Setting-Key" (`agent/subsystems.md`) bleibt die Regel.

## 6. Umsetzungsschritte

Reihenfolge wie besprochen — kleinstes Stück zuerst, jedes mit `./wb build` als
Fertigstellungsprüfung und Unit-Tests (Muster: `SerperProtocolTest`/`SerperInstanceTest`).

1. **Dispatcher: Exhaustion + Defaults.** *(erledigt 2026-10-05)*
   - `ZarniwoopService.search()` §4.1 (leer → weiterreichen).
   - §4.2 typisierter Quota-Pfad (`402`/`QUOTA_EXHAUSTED`, `429`/`Retry-After`).
   - Ausgelieferte Quellen-Dokumente (Schritt 1: die sechs keyless Built-ins; die zwei neuen mit
     ihren Protokollen) + Routing-Defaults (§5); Listing-Check Classpath-Schicht: **bestätigt**.
   - Tests: Kaskade über leeres Ergebnis, Exhaustion-Fall-through, Default-Order, Classpath-Defaults.
2. **`SearXNGProtocol`** *(erledigt 2026-10-05)* — einfaches REST-Muster, legt die Form fest (Protocol + Instance +
   Fixture-Test + Vorlage `research-source-searxng` im Kind `vance-research-source`).
3. **`ExaProtocol` + `FirecrawlProtocol`** *(erledigt 2026-10-05)* — Muster aus Schritt 2, plus Quota-Mapping
   (`GET /v2/team/credit-usage` → `currentQuota()`; `costDollars`/`creditsUsed` pro Call bewusst
   **nicht** im Usage-Counter), Keyless-Statuszeile in `statusText()`.
4. **Docs nach der Implementierung** *(erledigt 2026-10-05)*: Spec `zarniwoop-service.md` (§5-Katalog, §4.3, §9, §12),
   `agent/subsystems.md` (Eintrag + Fallstricke), `readme/`, Manuals
   (`_vance/manuals/search-tools.md` um die neuen Quellen ergänzen), ggf. Setting-Form-Hilfetexte.

## 7. Tests

- Protokoll-Tests mit JSON-Fixtures (Exa-Response, Firecrawl-`data.web[]`, SearXNG-`results[]`),
  inkl. Fehlerfälle: `402`, `429`+`Retry-After`, SearXNG ohne `format=json`, kaputter Body.
- Dispatcher-Tests: leere Kette → letzte leere Antwort; leere Default-Instanz → Fallback mit
  Treffern; alle erschöpft → `unavailable`-Meldung; `QUOTA_EXHAUSTED` ohne Cooldown-Ahnung.
- Factory-/Gate-Tests: Classpath-Dokumente werden gelistet, Projekt-Override ersetzt sie,
  `enabled: false` (searxng-Beispiel) erzeugt keine Instanz-Dispatches.
- Quota-Tests: `currentQuota()` aus `credit-usage`/`costDollars`, proaktives Gate bei `remaining <= 0`.
- QA/End-to-End **nur auf Aufforderung** (`wb qa`); im Zweifel reichen Unit-Tests + `./wb build`.

## 8. Nicht im Scope (Wiederholung, weil es verlockend wird)

MCP-Transport für Quellen; Firecrawl-Scrape/Crawl/Interact als Agent-Tools (→ `server-tools` /
`foot-tool-packs`); Exa Agent/deep; Firecrawl Agent/Monitor/Alexandria/Research-Index (v2);
SearXNG-Betrieb; Re-Rank/Deepen/Refine (Spec §12).

## 9. Offene Punkte — entschieden 2026-10-05

1. **`firecrawl-keyless` als Default aktiviert?** → **ja.** Wird als aktivierte Quelle ausgeliefert
   (§5.1), Risiken §2.2 stehen als Kommentar im Dokument.
2. **Exa `type`-Default `auto` mit expertParams-Durchreiche** (`type`, `category`, Datumsfilter,
   Domains) → **ok.**
3. **Ketten-Reihenfolge** (§5.2) → **ok.** Pro Projekt/Tenant per `research-routing`-Setting
   (bzw. Projekt-Override der Settings-Kaskade) umkonfigurierbar; die Auslieferung ist der Vorschlag.
4. **Wikipedia in der `web`-Fallback-Kette** → **ja.** War schon so gedacht: `WikipediaProtocol`
   deklariert `WEB` ausdrücklich (Code-Kommentar: „also doubles as a WEB-fallback when other web
   instances die"), Spec §5 führt „ENCYCLOPEDIA, WEB (fallback)".
## Referenzen

- Spec (wird nachgezogen): `specification/public/zarniwoop-service.md`
- Regeln: `agent/subsystems.md` (Zarniwoop-Eintrag), `agent/brain.md`, `agent/java.md`,
  `agent/build-test.md`
- Implementierung: `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/zarniwoop/`
  (`ZarniwoopService`, `SearchProviderFactory`, `ZarniwoopGateService`, `QuotaCache`,
  `protocols/`), Contract `repos/vance/server/vance-toolpack/src/main/java/de/mhus/vance/toolpack/research/`
- Quellen-Loader: `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/sourceconfig/`
- Externe Referenzen (Stand 2026-10-05):
  - Exa Search API: https://exa.ai/docs/reference/search
  - Exa Billing/Rate Limits (Free-Tier $10/Monat): https://exa.ai/docs/admin/billing
  - Firecrawl API v2: https://docs.firecrawl.dev/api-reference/v2-introduction
  - Firecrawl Pricing (1.000 Credits/Monat free): https://www.firecrawl.dev/pricing
  - Firecrawl-Keyless-Relaunch (28.08.2026, undokumentierte Limits):
    https://www.explainx.ai/blog/firecrawl-free-keyless-agent-web-search-scrape-august-2026
  - SearXNG Search-API: https://docs.searxng.org/dev/search_api.html