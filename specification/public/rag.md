# Vancetope — RAG (Retrieval-Augmented Generation)

> Wie Vancetope Dokumente in einen Vektor-Index legt, wie der Index mit dem Projekt-Lifecycle synchronisiert ist, und wie LLM-Engines Treffer aus diesem Index abfragen. Setzt auf das bestehende, low-level RAG-Subsystem (`RagDocument`/`RagChunkDocument`/`RagBackend`) und legt eine kanonische **Project-RAG-Schicht** darüber.
>
> Siehe auch: [project-lifecycle.md](project-lifecycle.md) | [auto-summary.md](../../readme/auto-summary.md) | [llm-resource-management.md](llm-resource-management.md) | [knowledge-graph.md](knowledge-graph.md) (eigenständiges System, nicht RAG) | [planning/archive/project-rag.md](../../planning/archive/project-rag.md)

---

## 1. Zweck

Documents eines Projekts sollen ohne explizite Tool-Aufrufe für RAG-Queries adressierbar sein. Konkret:

- ein **Default-RAG pro Projekt** namens `_documents`, automatisch erzeugt beim ersten `bring()`,
- automatisches Indexing aller Documents unter `documents/**` (Pfad-Filter, Mime-Filter, User-Override),
- Crash-sicheres inkrementelles Indexing über das gleiche Dirty-Flag/Scheduler-Muster wie der Auto-Summary,
- manuelle Reindex/Rebuild-Aktionen über REST und Web-UI,
- Recipe-gesteuerte AutoInject-Variante, die RAG-Treffer pro Turn in den System-Prompt patcht.

Manuelle RAGs (mit Nicht-`_`-Prefix) bleiben unverändert — User-Tools (`rag_create`, `rag_add_text`, `rag_query`, `rag_delete`) sind weiterhin ein gleichberechtigter Pfad neben dem Default-RAG.

---

## 2. Begriffe

| Begriff | Was es ist |
|---|---|
| **RAG** | Eine Katalog-Einheit (`RagDocument`) plus die Menge ihrer Chunks (`RagChunkDocument`). Pro `(tenantId, projectId, name)` eindeutig. |
| **Project-Default-RAG** | Das RAG mit dem reservierten Namen `_documents`. Idempotent vom `ProjectLifecycleService.bring()` angelegt, beim `close()` gelöscht. Bei `suspend()` unangetastet. |
| **Reservierter Name** | RAG-Namen mit `_`-Prefix sind System-Eigentum (`_documents`, später ggf. weitere). `rag_create`/`rag_delete` lehnen sie ab. |
| **Eligibility** | Filter, der entscheidet, ob ein Dokument im Project-Default-RAG landet: Pfad-Prefix `documents/` + textueller Mime-Type + `ragEnabled`-Override. |
| **`ragDirty`** | Boolean am `DocumentDocument`. Wird vom DocumentService bei Create/Update gesetzt, wenn der Filter zutrifft; vom Indexer-Scheduler nach erfolgreichem Schreiben geclearter. Analog zum Auto-Summary-`summaryDirty`. |
| **`ragClaimedBy`/`ragClaimedAt`** | Atomarer Claim für den Indexer (analog Summary-`claimedBy`/`claimedAt`). TTL-basierter Lock, Recovery bei Pod-Crashes. |
| **Indexer-Tick** | `ProjectRagIndexScheduler` läuft periodisch, claimt eine Batch pro Projekt und ruft `ProjectRagIndexer.reindexDocument` pro Document. |

---

## 3. Datenmodell

### 3.1 `ProjectDocument` (unverändert)

Kein neues Feld. Das Default-RAG ist ein eigenständiges Mongo-Dokument (`RagDocument`), das den Projekt-Scope über `tenantId`+`projectId`+`name=_documents` referenziert.

### 3.2 `DocumentDocument` — RAG-Felder

```java
// Project-RAG inclusion override. null = auto (default per filter),
// true = always include, false = never include.
@Nullable Boolean ragEnabled;

// Dirty flag for the project-RAG indexer.
boolean ragDirty;

// Atomic claim — set by claimForRagIndex, cleared by markRagClean.
@Nullable String ragClaimedBy;
@Nullable Instant ragClaimedAt;
```

Compound-Index `tenant_project_rag_claim_idx` auf `(tenantId, projectId, ragDirty, ragClaimedBy)` für effizientes Claim-Query.

### 3.3 `RagDocument` (unverändert)

Pinnt Embedding-Provider, -Model und -Dimension beim Erstellen. Felder sind **immutable** nach Create — Provider/Model-Wechsel ist immer „Drop + Re-Create", kein in-place Re-Embed (siehe §6.2).

### 3.4 `RagChunkDocument`

Felder unverändert. Bestehender `sourceRef`-Feld wird vom Project-RAG-Indexer als **Document-ID** belegt, sodass `ragService.removeBySource(ragId, docId)` ein Document aus dem RAG entfernen kann. Metadaten-Map auf den Chunks führt zwei Konventions-Keys:

- `kind`: `"content"` für Body-Chunks, `"summary"` für Summary-Chunks (siehe §4.3).
- `path`: Document-Pfad als Klartext, primär für Debugging und UI-Anzeige.

---

## 4. Indexing-Pipeline

### 4.1 Filter

Ein Document landet im `_documents`-RAG genau dann, wenn alle drei Bedingungen erfüllt sind (vom `DocumentService.isRagEligible` geprüft):

1. `path.startsWith("documents/")` — alles unter `_vance/`, `_vance/trash/`, `_chatbox/`, `_slart/` etc. wird **nicht** indexiert.
2. `isTextual(mimeType)` — `text/*` oder einer der Code-Mime-Types aus der bestehenden `CODE_MIME_WHITELIST`.
3. `ragEnabled != false` — der User-Override schlägt den Default; bei `ragEnabled == true` wird sogar gegen Bedingungen 1+2 inkludiert.

Reihenfolge im Code: erst `ragEnabled`-Override (falls gesetzt), sonst Path-Prefix, dann Mime.

### 4.2 Dirty-Flag-Pflege

- **`DocumentService.create`** — nach dem Persistieren wird `ragDirty=true` gesetzt, wenn der Filter zutrifft.
- **`DocumentService.update`** — wenn Body-Inhalt, Pfad oder `ragEnabled` sich ändern, wird `ragDirty=true` gesetzt. Der Indexer prüft den Filter beim Pickup neu (Race-Schutz).
- **`DocumentService.delete`** — synchrone Bereinigung über `ragService.removeBySource(_documents, docId)`. Kein Polling-Pfad nötig: Delete ist ein Mongo-Delete + Mongo-Delete, keine Embed-Calls.
- **`DocumentSummaryDriver.run`** — nach erfolgreichem Summary-Write ruft `documentService.markRagDirty(docId)` damit der Summary-Chunk im nächsten Tick mitgeschrieben wird.

### 4.3 Indexer-Pipeline (pro Document)

`ProjectRagIndexer.reindexDocument(DocumentDocument)`:

```
1. Filter §4.1 erneut prüfen.
2a. Filter sagt "nein": ragService.removeBySource(_documents, docId) + markRagClean → fertig.
2b. Filter sagt "ja":
    a. ragService.removeBySource(_documents, docId)       # alte Chunks weg
    b. ragService.addText(_documents, docId, content, {kind: "content", path})
    c. wenn rag.project.includeSummaries == true UND summary != null:
         ragService.addText(_documents, docId, summary, {kind: "summary", path})
    d. markRagClean(docId)
```

Failures vom Embed-Call werden vom Scheduler-Tick gefangen → `releaseRagClaim(docId)` → TTL-basierter Recovery beim nächsten Tick.

### 4.4 Scheduler (`ProjectRagIndexScheduler`)

Periodisch (Default 30s, konfigurierbar via `vance.rag.indexer.interval-ms`):

```
1. Bestimme alle aktiven Projekte (`_tenant`).
2. Pro Projekt:
   a. rag.project.enabled cascade-setting prüfen → skip wenn false.
   b. claimForRagIndex(tenant, project, podId, batchSize, claimTtl).
   c. Pro geclaimed Doc: indexer.reindexDocument(doc).
      - Erfolg: counter "outcome=success".
      - Failure: releaseRagClaim(docId) + counter "outcome=failed".
```

Settings:

| Key | Default | Wirkung |
|---|---|---|
| `vance.rag.indexer.batch-size` | 10 | Max Documents pro Projekt pro Tick |
| `vance.rag.indexer.interval-ms` | 30000 | Tick-Interval |
| `vance.rag.indexer.initial-delay-ms` | 60000 | Verzögerung nach Pod-Boot |
| `vance.rag.indexer.claim-ttl-minutes` | 10 | Claim-TTL |

Metriken (Micrometer-Counter): `vance.rag.indexer.runs` mit Tag `outcome ∈ {success, failed, skipped}`.

### 4.5 Cascade-Settings

| Key | Default | Wirkung |
|---|---|---|
| `rag.project.enabled` | `true` | Schaltet das `_documents`-RAG für ein Projekt komplett aus. Indexer no-op, AutoInject no-op. Manuelle RAGs unbeeinflusst. |
| `rag.project.includeSummaries` | `true` | Ob `summary`-Chunks zusätzlich zum `content`-Chunk geschrieben werden. |
| `rag.autoInject.enabled` | `null` | Tenant/Projekt-**Default** für Recipes ohne explizite RAG-Haltung. Nimmt `ON`/`OFF`/`AUTO` **und** Legacy-`true`/`false` (siehe §5). `null`/`AUTO` = kein Zwang an diesem Scope. Schlägt **nicht** ein Recipe, das explizit `ON`/`OFF` setzt (innermost-wins). |
| `ai.embedding.provider` | `none` | Embedding-Backend für RAG. Werte: `none` (RAG aus für den Tenant — kein Indexing, kein Embed-Call, keine WARN-Logs), `embedded` (in-process E5-small-v2, keyless, 384-dim, ~120 MB im JAR), `gemini`, `openai`. Beim **Erstellen** neuer RAGs gepinnt; existierende RAGs nutzen weiter ihr ursprüngliches Backend, solange der Tenant nicht auf `none` zurückschaltet (Kill-Switch — siehe §6.1). |
| `ai.embedding.model` | provider-abhängig (Gemini: `gemini-embedding-001`) | Modellname. Für `embedded` wird das Feld ignoriert; für `openai` z.B. `text-embedding-3-small` oder ein Ollama-Modellname (`nomic-embed-text`) hinter `baseUrl`. |
| `ai.embedding.apiKey` | — | PASSWORD-Setting, separat vom Chat-LLM-Credential-Namespace (`ai.provider.*.apiKey`). Wird für `embedded`/`none` ignoriert. Pflicht für `gemini`/`openai` — auch bei keyless OpenAI-Compat-Endpoints (Ollama/TEI) muss ein nicht-leerer Platzhalter stehen. |
| `ai.embedding.baseUrl` | — | Nur vom `openai`-Provider gelesen. Leer = `https://api.openai.com`. Routet OpenAI-kompatible Endpoints: Ollama (`http://localhost:11434/v1`), TEI im Cluster, vLLM, OpenRouter, Cortecs. |

---

## 5. AutoInject — RAG-Treffer im System-Prompt

**Status:** implementiert für **Arthur** (Reactive-Chat-Engine). Andere Engines (Ford, Marvin, Vogon, Eddie, Jeltz) sind noch nicht angeschlossen — der Service `RagAutoInjectService` ist generisch und kann per `ObjectProvider`-Injection an jede Engine angedockt werden, die einen dynamischen System-Block hinzufügen kann.

Variante C — Pre-Turn-Hybrid mit Threshold:

```
1. Pre-Turn-Hook (in der Engine, nach dem Memory-Block) löst die
   Enablement per innermost-wins auf (erste entscheidende Ebene gewinnt):
     a. Recipe-Param rag.autoInject == ON/OFF → gewinnt (Recipe-Identität).
     b. sonst Cascade-Setting rag.autoInject.enabled (Tenant/Projekt),
        ON/OFF (auch true/false) → gewinnt.
     c. AUTO / nicht gesetzt überall → harter Default OFF.
   Off → skip, kein RAG-Block.
2. Letzte User-Message des Turns aus dem Inbox extrahieren.
   (Bei mehreren UserChatInput-Einträgen: Konkatenation.)
3. ragService.query(_documents, userMessage, topK) — der RagService
   macht den Embed-Call intern mit dem gepinnten Modell des RAGs.
4. Hits mit score < rag.minScore aussortieren.
5. Bei ≥1 Hit: dynamische SystemMessage (Markdown-Block <rag-context>)
   wird unter dem Memory-Block hinzugefügt:

     <rag-context>
     Top relevant excerpts from the project's documents. Cite the
     source path when you use these.

     - documents/notes/topic.md (score 0.81)
       Vancetope ist ein Think-Tool, kein Produktivitäts-Tool. …
     - documents/architecture.md [summary] (score 0.72)
       Multi-Pod-Cluster mit Mongo-zentriertem State. …

     </rag-context>

6. Tool-Surface: rag_query bleibt unverändert in der Tool-Whitelist
   (kein gesonderter expose-Mechanismus in v1 — das Tool ist Recipe-
   getrieben über das normale allowedTools-Schema).
```

Recipe-Params (auf `process.engineParams`):

```yaml
rag:
  autoInject: AUTO     # ON | OFF | AUTO (default AUTO → harter Floor OFF)
  minScore: 0.65       # Threshold, modellabhängig
  topK: 5
```

**Drei-Werte-Vokabular (`ON`/`OFF`/`AUTO`) auf Recipe-Param *und* Setting `rag.autoInject.enabled`.** Legacy-Booleans werden gemappt (`true`→`ON`, `false`→`OFF`) — der Setting-Key bleibt `.enabled`, kein neuer Key. Achtung YAML: bare `ON`/`OFF` werden von SnakeYAML zu Booleans kollabiert — für den Enum-Wert im Recipe **quoten** (`"OFF"`) oder `AUTO`/`false` schreiben.

Warum drei Werte statt nur die Präzedenz auf einem Boolean zu drehen: ein Boolean kann „Recipe sagt explizit OFF" (→ Setting schlagen) nicht von „Recipe sagt nichts" (→ Setting entscheiden) unterscheiden — beides wäre `false`. Erst der dritte Wert `AUTO` (= Default) macht „deferrn" ausdrückbar.

Präzedenz **innermost-wins** (konsistent mit allen anderen Vancetope-Cascades):

- **Recipe `ON`/`OFF` gewinnt** über das Setting — die RAG-Haltung ist Teil der Recipe-Identität. Ein `discuss`-artiges Recipe pinnt `OFF` und kann von keinem Projekt zwangs-aktiviert werden.
- Recipe `AUTO`/absent → Cascade-Setting `rag.autoInject.enabled` entscheidet: `ON`/`OFF` gewinnt, `AUTO`/absent deferrt weiter.
- `AUTO`/absent auf allen Ebenen → harter Default `OFF`.

`AUTO` heißt „kein Zwang an diesem Scope": an einem Scope gesetzt, überschattet es ein äußeres `ON`/`OFF` zurück auf den Default. Ein absoluter Operator-Kill-Switch (Setting schlägt auch Recipe-`ON`) existiert bewusst **nicht** — das widerspräche innermost-wins; falls je nötig, käme ein expliziter `rag.autoInject.force` dazu (YAGNI).

Failure-Modes:

- Kein `_documents`-RAG vorhanden (z.B. Embed-Provider nicht konfiguriert) → silent skip.
- Embed/Query-Call schlägt fehl → warn-log, silent skip (kein RAG-Block, Turn läuft normal weiter).
- Inbox enthält keinen User-Text (z.B. reiner Wakeup-Turn) → silent skip.

Render-Stil ist **statisch in `RagAutoInjectService.composeBlock` festgelegt**, nicht Pebble-templated. Wenn ein Recipe einen anderen Stil will, ist das ein Folge-Refactor (separate `rag.template`-Param oder Pebble-Var).

---

## 6. Lifecycle-Integration

### 6.1 Projekt-Lifecycle

| Hook | Aktion | Toleranz |
|---|---|---|
| `ProjectLifecycleService.bring()` (nach `workspaceService.init`) | `ProjectRagService.ensureDefaultRag(tenant, project)` | Tenant mit `ai.embedding.provider=none` ⇒ silent skip (Optional empty, kein WARN, kein RAG-Doc angelegt). Sonst best-effort: Embedding-Provider-Misconfig wirft nicht, sondern warn-log. Projekt erreicht in beiden Fällen RUNNING. |
| `ProjectLifecycleService.suspend()` | keine RAG-Aktion | — |
| `ProjectLifecycleService.close()` (nach `workspaceService.dispose`) | `ProjectRagService.disposeDefaultRag(tenant, project)` | Best-effort: warn-log bei Fehler. |

**Tenant-Kill-Switch.** `ai.embedding.provider=none` wirkt nicht nur beim Anlegen, sondern auch laufend gegen Altbestand. `ProjectRagIndexScheduler` prüft pro Tick + pro Tenant `RagService.isEmbeddingEnabled(tenantId)` und überspringt den Claim-Pfad komplett (Counter `vance.rag.indexer.runs{outcome=tenant_disabled}`). `RagService.modelFor(rag)` wirft eine klare Exception, wenn jemand trotzdem direkt einen Embed-/Query-Aufruf gegen einen alten RAG macht — so kann ein Tenant nicht aus Versehen weiter Embed-Calls absetzen, nachdem er RAG offiziell deaktiviert hat.

`suspend` lässt das RAG bewusst liegen — der Index-Speicher ist günstig in Mongo, Resume nutzt ihn sofort.

### 6.2 Provider-Wechsel = Drop + Re-Create

`RagDocument.embeddingProvider`/`-Model`/`-Dimension` sind **immutable nach Create**. Ein Wechsel von z.B. `gemini:text-embedding-004` auf `openai:text-embedding-3-small` läuft immer als:

1. `rag.reindex(rebuild=true)` (REST/UI-Button oder Service-Aufruf).
2. Server: `disposeDefaultRag` → `ensureDefaultRag` mit aktuellem Setting → `markAllForReindex`.
3. Scheduler indexiert alle eligible Docs neu in das frische RAG.

Begründung: Embeddings sind nicht modell-portabel. Vektor-Räume verschiedener Modelle sind geometrisch nicht vergleichbar; ein gemischter Index wäre Müll. Drop + Re-Create ist die einzige saubere Migration.

---

## 7. REST-Surface

Unter `/brain/{tenant}/projects/{project}/rag`, JWT-protected, Permission `WRITE` auf der Project-Resource (gleicher Gate für Status-Read und Reindex):

| Methode | Pfad | Beschreibung |
|---|---|---|
| `POST` | `/reindex?rebuild={bool}` | `rebuild=false` queued alle Docs zum Re-Index. `rebuild=true` droppt erst und legt mit aktuellen Settings neu an. Returns `{rebuild, documentsQueued}`. |
| `GET` | `/status` | Read-only Snapshot: `{exists, ragId, embeddingProvider, embeddingModel, chunkCount, createdAt}` für die Web-UI. |

Manuelle RAGs werden weiterhin über die `rag_*`-Tools auf der WebSocket-Tool-Surface verwaltet — kein REST-Surface dafür v1.

---

## 8. Web-UI

### 8.1 Documents-Editor — `ragEnabled`-Tristate

Im Document-Detail neben dem `autoSummary`-Block ein Radio-Tristate „Project RAG":

- **Auto** — folgt Filter §4.1 (default).
- **Always index** — `ragEnabled=true`.
- **Never index** — `ragEnabled=false`.

Wire-Format: `DocumentUpdateRequest.ragEnabled: "auto" | "on" | "off"`. Server parsed in Boolean|null und ruft `documentService.setRagEnabledOverride(docId, value)`. Setzt `ragDirty=true` damit der Indexer den nächsten Tick die Chunks anpasst.

### 8.2 Insights-Editor — RAG-Tab

Eigene Top-Tab „RAG" im Insights-Editor (neben Sessions, Recipes, …). Inhalt:

- Status-Card: `_documents` RAG vorhanden? Provider/Model, Chunk-Anzahl, Created-At.
- Action-Card mit drei Buttons:
  - **Reindex** — `POST .../rag/reindex?rebuild=false`, inkrementeller Neuaufbau mit gepinntem Modell.
  - **Rebuild with current embedding model** — `POST .../rag/reindex?rebuild=true`, Bestätigungsdialog. Drop + Re-Create + Bulk-Dirty-Set.
  - **Refresh** — neuer GET-Status-Call.

Manuelle RAGs werden in der UI v1 **nicht** verwaltet — sie tauchen nur als Side-Effect von Tool-Calls auf und sind über Tooling sichtbar.

---

## 9. Manuelle RAGs (User-Tools)

Weiterhin verfügbar, unverändert in v1:

- `rag_create(name, title?, description?, chunkSize?, chunkOverlap?)` — lehnt Reserved-Names mit `_`-Prefix ab.
- `rag_add_text(ragId, sourceRef?, text, metadata?)`
- `rag_add_document(ragId, documentId)` und `rag_add_path(ragId, pathPrefix)` — User-getriggerter Bulk-Import einzelner Docs.
- `rag_query(ragId, query, topK)` — manuelles Querying.
- `rag_delete(ragId)` — lehnt Reserved-Names ab.
- `rag_list(projectId)` — listet alle RAGs (Default + manuell) eines Projekts.

User-Tools dürfen das `_documents`-RAG **lesen** (`rag_query`, `rag_list`), aber **nicht löschen oder umbennen**. Schreibend (`rag_add_*`) auf das Default-RAG ist erlaubt, kommt der nächste Indexer-Tick aber durch und überschreibt manuell hinzugefügte Chunks für dieselbe `sourceRef` — sinnvoll nur als Quick-Test, nicht als Produktions-Pattern.

---

## 10. Failure-Modes

| Szenario | Verhalten |
|---|---|
| Embedding-Provider nicht konfiguriert | `ensureDefaultRag` warn-log, Lifecycle erreicht trotzdem RUNNING. `findDefaultRag` returns empty bis zur Korrektur. Indexer-Tick skipped Projekte ohne RAG implizit (Indexer ruft `ensureDefaultRag` selbst und scheitert dort). |
| Embed-Call schlägt fehl (Network, Rate-Limit) | Indexer warn-log, `releaseRagClaim`, TTL-Verfall → nächster Tick versucht erneut. Self-healing. |
| Bulk-Import via Kit / Restore | Setzt `ragDirty=true` auf alle eligible Docs. Indexer arbeitet die Queue mit `batchSize` ab — kein Embed-Storm. |
| Prozess-Crash zwischen Claim und Write | Claim-TTL verfällt, derselbe Prozess claimt nach Reboot erneut. |
| `_documents`-RAG manuell gelöscht (Mongo-Direktzugriff) | Beim nächsten `bring()` oder Reindex re-erzeugt, leer. Existierende Docs sind `ragDirty=false` und werden erst beim nächsten Touch gepickt — daher: nach einem solchen Reset einmal `rag.reindex(rebuild=false)` rufen (Bulk-Dirty-Set über alle ACTIVE Docs). |
| Race „Doc-Update + Claim parallel" | Update setzt `ragDirty=true` erneut. Claim hält den TTL-Lock. Wenn Indexer fertig wird, sieht er die zweite Dirty-Markierung und der Doc wird im nächsten Tick erneut eingesammelt. Doppelarbeit, aber konsistent. |

---

## 11. Was diese Spec NICHT regelt

- **Federated-Query** über mehrere RAGs in einem Aufruf. Wer das will, ruft `rag_query` pro RAG.
- **Token-basiertes Chunking.** Char-basiert wie heute. Token-Chunking wenn LLM-Context-Boundaries knapp werden.
- **Background-Reindex für sehr große Projekte.** v1 macht `rag.reindex` synchron (markAllForReindex), der Web-UI-Button blockt kurz. Bei >1000 Documents ggf. Folge-PR mit `GET /rag/reindex/status`.
- **JSON-Export ins `_vance/...`-Document-Layer.** Mongo ist die Source-of-Truth, kein Doppel-Storage.
- **In-place Re-Embed** bei Provider-Wechsel. Immer „Drop + Re-Create" (§6.2).
- **Cross-Project-Search.** Ein RAG-Query liegt im Projekt-Scope; tenant-weite Suche ist nicht v1.
- **AutoInject Variante A oder B** (Pre-Turn ohne Threshold / Tool-only). Plan ist Variante C (Hybrid mit Threshold).

---

## 12. Bezug zu anderen Specs

- [project-lifecycle.md §5.1, §5.3](project-lifecycle.md) — `bring()`/`close()` als RAG-Lifecycle-Anker.
- [auto-summary.md (readme)](../../readme/auto-summary.md) — identisches Dirty-Flag/Claim-Pattern; Summary-Driver bumped `ragDirty` damit Summary-Chunks landen.
- [llm-resource-management.md §3a](llm-resource-management.md) — Cascade-Resolution für `ai.embedding.*`-Settings.
- [knowledge-graph.md](knowledge-graph.md) — eigenständiges System (Relations + Insights), nicht RAG. Beide können parallel pro Projekt existieren.
- [recipes.md](recipes.md) — `params.rag.*` als Recipe-Surface für AutoInject (Phase 5).
- [planning/archive/project-rag.md](../../planning/archive/project-rag.md) — Implementierungs-Plan + Phasen + Trade-offs.
