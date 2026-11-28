# Zarniwoop — Suchquellen Exa, Firecrawl, SearXNG + Exhaustion & Defaults

> Gebaut 2026-10-05. Spec: [`specification/public/zarniwoop-service.md`](../specification/public/zarniwoop-service.md)
> (§5 Katalog, §8.1/§8.2 Defaults, §9.3 Exhaustion). Entscheidungs-Historie,
> Live-Probes beider MCP-Endpunkte und die Free-Tier-Rechnung:
> `planning/archive/zarniwoop-exa-firecrawl-searxng.md`.

Drei neue Built-in-Such-Quellen im Zarniwoop-Dispatcher, dazu zwei
Verhaltensänderungen, die die Fallback-Kette überhaupt erst nutzbar machen:
**erschöpfte Quellen treten beiseite** und **leere Ergebnisse reichen weiter**.

## Wire: REST statt MCP

Die Arbeitsauftrag-Linie nannte die MCP-Endpunkte `mcp.firecrawl.dev/v2/mcp`
und `mcp.exa.ai/mcp`. Beide sind **verworfen** zugunsten der REST-Such-Endpunkte:

- Die MCP-Such-Tools sind **Agent-Tool-Surfaces**: Exas Default-Tool antwortet
  LLM-Prosa („Title: … Highlights: …"), Firecrawl hängt `agent_hints` an.
  REST ist der versionierte Datenvertrag mit echten Fehlercodes.
- Die Free-Tiers sitzen **hinter denselben REST-Calls**: Exa-Free-Account
  ($10 Credits/Monat, dokumentierter 402/429), Firecrawl-Keyless **auch auf
  REST** (live verifiziert 2026-10-05 — `POST /v2/search` ohne `Authorization`).
- MCP hat in Vance seinen Platz in `foot-tool-packs` (Agent-Tools). Wollen wir
  Firecrawl-Scrape/Crawl als Tool, geht es dorthin — nicht in den Such-Dispatcher.

## Die drei Quellen

| Protocol | Call | Modalitäten | Key | Besonderheit |
|---|---|---|---|---|
| `searxng` | `GET {baseUrl}/search?format=json&categories=…` | WEB, NEWS, IMAGE, VIDEO, PDF, ACADEMIC, CODE | keiner | self-hosted Metasearch; Kategorie-Mapping pro Modality; eine Instanz ohne `format=json` meldet das als **konfigurative** Soft-Failure, ohne Cooldown |
| `exa` | `POST https://api.exa.ai/search` | WEB, NEWS, ACADEMIC | `x-api-key` (Free-Account reicht) | neuronal; `category: news\|publication`; Highlights als Body-Kanal; `402` = Quota erschöpft |
| `firecrawl` | `POST https://api.firecrawl.dev/v2/search` | WEB, NEWS, IMAGE | **optional** | `sources` pro Modality; Body = `description` (web) / `snippet` (news) / `imageUrl`-Extra (images); `GET /v2/team/credit-usage` speist `currentQuota()` |

Firecrawl-Keyless ist bewusst **letzte Kette statt Default**: per-IP-Budget,
kein SLA, und die Historie zeigt Schwankungen (keyless → Accounts → seit
28.08.2026 wieder keyless).

## Exhaustion-Fallbacks (§9.3)

- **Quota erschöpft** (`SearchQuotaExceededException`, geworfen bei `402` /
  „out of credits"): Quota-Cooldown bis `resetsAt` (sonst 24 h), die Kaskade
  **läuft weiter**. Kein Agrajag — eine leere Quota ist ein terminierter
  Zustand, kein Defekt. `ProviderAvailability.QUOTA_EXHAUSTED` bekommt damit
  Produzenten (Firecrawl meldet echten Restbestand aus `credit-usage`).
- **Rate-Limit** (`SearchProviderHttpException` mit `RetryAfterError`): der
  lange offene `cooldown: header:retry-after`-Slot in Agrajag liest jetzt den
  echten `Retry-After`-Hinweis statt still auf 30 s zu fallen.
- **Leeres Ergebnis reicht weiter**: der Dispatcher stoppt erst bei
  *nicht-leerem* Treffer-Set (erstes nicht-leeres gewinnt; sind alle leer,
  gewinnt die erste leere Antwort). Ein Default, der nichts weiß, verhungert
  seine Fallbacks nicht mehr.

## Defaults (§8.1/§8.2)

- **Routing-Auslieferungskette** in `ZarniwoopSettings`: pro Modality
  `default` + `fallbacks`, Reihenlogik *Vertrag → Keyless → self-hosted →
  eingebaut*. Ein gesetztes Setting ersetzt die Kette, ein explizit leeres
  heißt „keine Kette"; **nicht konfigurierte Instanz-Ids werden still
  übersprungen** — die Kette degradiert, statt zu scheitern.
- **Ausgelieferte Quellen-Dokumente** auf der Classpath-Schicht von
  `_vance/config/research/`: `wikipedia`, `openalex`, `arxiv`, `pubmed`,
  `openlibrary`, `hackernews`, `firecrawl-keyless` (aktiv) und `searxng`
  (deaktiviertes Beispiel mit Platzhalter-URL). Dokumente gleichen Namens in
  `_tenant`/Projekt ersetzen sie ganz.

## Dateien

| Datei | Was |
|---|---|
| `vance-toolpack/.../research/SearchQuotaExceededException.java` | Vertrag: Quota erschöpft (Zustand, `resetsAt`) |
| `vance-toolpack/.../research/SearchProviderHttpException.java` | Vertrag: non-2xx mit Status + `Retry-After` |
| `vance-api/.../toolhealth/RetryAfterError.java` | generischer Retry-Hint, gelesen von `AgrajagChecker` |
| `vance-brain/.../zarniwoop/protocols/{SearXNG,Exa,Firecrawl}Protocol.java` | die drei Quellen |
| `vance-brain/.../zarniwoop/protocols/JsonHttpClient.java` | HTTP-Naht (GET/POST + Header) für die drei |
| `vance-brain/.../zarniwoop/protocols/ProtocolErrors.java` | 402 → Quota-State, Rest → typisierter HTTP-Fehler |
| `vance-brain/.../zarniwoop/ZarniwoopService.java` | Empty-Cascade + Quota-Cooldown-Pfad |
| `vance-brain/.../zarniwoop/ZarniwoopSettings.java` | Auslieferungs-Routing-Ketten |
| `vance-brain/src/main/resources/vance-defaults/_vance/config/research/` | ausgelieferte Quellen-Dokumente |
| `vance-brain/src/main/resources/vance-defaults/_vance/templates/research-source-{searxng,exa,firecrawl}*` | Vorlagen (Formular + Body) |
| `vance-brain/src/main/resources/vance-defaults/_vance/manuals/search-tools.md` | Default-Tabelle + Exhaustion-Abschnitt für Agenten |

Tests: `SearXNGProtocolTest`, `ExaProtocolTest`, `FirecrawlProtocolTest`,
`ZarniwoopSettingsTest`, `ShippedResearchSourcesTest`, erweitert
`ZarniwoopServiceTest` (Empty-Cascade, Quota-Fall-through) und
`AgrajagCheckerTest` (Retry-After-Hint).