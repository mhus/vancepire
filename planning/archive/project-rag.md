# Project RAG — Default-RAG pro Projekt, Auto-Indexing, AutoInject

> **Status:** Plan (noch nicht implementiert). Macht aus dem heutigen Tool-getriebenen,
> N-RAGs-pro-Projekt-System ein **Default-RAG `_documents`** pro Projekt, das beim
> `bring()` automatisch existiert, alle Documents unter `documents/**` automatisch
> einliest, mit dem Document-Lifecycle synchronisiert ist, und über einen
> Pre-Turn-AutoInject (Variante C, Recipe-gesteuert) in den System-Prompt der
> Engines fließt.
>
> Layer: `vance-shared` (Document-Hook-Listener, `ragEnabled`-Feld), `vance-brain`
> (Default-RAG-Lifecycle, Reindex-API, REST-Endpoint, Context-Assembler-Patch),
> `vance-face` (UI-Button).

## 1. Motivation

Heute (Status quo, siehe Analyse in der Session-History):

- RAG ist Tool-getrieben: das LLM muss `rag_query` selbst aufrufen, sonst nichts.
- N RAGs pro Projekt sind möglich, aber keiner ist „der eine" — kein kanonisches
  Project-RAG.
- Document-Save triggert nichts: der Index wird manuell via `rag_add_document`
  oder `rag_add_path` befüllt und veraltet ab dem Moment, wo niemand das Tool ruft.
- Kein Pfad-Filter, keine Text-Detection, kein `ragEnabled`-Switch pro Document.
- Document-Summaries (`DocumentSummaryDriver`) landen am Document, **nicht** im RAG.
- Kein Reindex-Eintrittspunkt für die UI; man müsste eigenhändig `rag_delete` +
  `rag_add_path` rufen.

Ergebnis: RAG ist heute ein Werkzeug für Power-User, nicht ein Default-Mechanismus,
der „einfach läuft". Dieser Plan macht es zum Default.

## 2. Was wir NICHT bauen

- **Kein JSON-Export** ins `_vance/...`-Document-Layer. Mongo (`rag_chunks`) ist
  schon persistent — eine zweite Source-of-Truth bringt nur Sync-Aufwand.
- **Kein in-place Re-Embed** bei Provider-/Embedding-Modell-Wechsel.
  `RagDocument.embeddingProvider`/`-Model`/`-Dimension` sind **immutable nach
  Create**. Provider-Wechsel ist immer „RAG löschen + neu anlegen" — explizite
  User-Aktion, kein Auto-Switch.
- **Kein Federated-Query** über mehrere RAGs in einem Aufruf. Wer das will, ruft
  `rag_query` pro RAG. Default-RAG `_documents` deckt 95% der Fälle ab.
- **Kein Auto-Reindex bei Settings-Change.** Wenn der User `rag.project.enabled`
  togglt oder eine Summary aktualisiert, läuft der inkrementelle Listener — kein
  voller Reindex.
- **Kein Token-basiertes Chunking** in Phase 1. Char-basiert wie heute reicht;
  Token-Chunking ist ein eigenes Refactor-Thema, wenn LLM-Context-Boundaries
  knapp werden.

## 3. Status quo, kompakt

- `vance-shared/rag/`: `RagDocument` (Mongo-Katalog, pinnt embedding-Modell + Dim),
  `RagChunkDocument` (Chunks mit `List<Float>`-Vector), `RagCatalogService`,
  `MongoRagBackend` (brute-force cosine, TopK via Min-Heap).
- `vance-brain/rag/RagService`: `createRag`, `addText` (char-Chunker), `query`.
- 8 Tools in `vance-brain/tools/rag/` + `…/tools/kinds/` — kein Document-Listener,
  kein Projekt-Lifecycle-Hook, kein Context-Assembler-Hook.
- Embedding-Settings: `ai.embedding.provider` (`gemini`), `ai.embedding.model`
  (`text-embedding-004`).
- `_vance/...`-Pfade reserviert für `events`/`hooks`/`scheduler`/`workflows`, aber
  nicht für RAG. Documents leben unter `documents/...` (alles andere ist Systeminternes).

## 4. Architektur

### 4.1 Default-RAG `_documents` pro Projekt

Reserved-Name `_documents` markiert das Project-Default-RAG. Garantien:

- Existiert für jedes RUNNING-Projekt nach dem ersten `bring()`.
- Idempotent erzeugt durch `ProjectRagService.ensureDefaultRag(tenant, project)`
  — wird vom `ProjectLifecycleService.bring()` direkt nach dem Status-Wechsel
  auf `RECOVERING` (vor `workspaceService.init`) aufgerufen.
- Verwendet die aktuell konfigurierten Embedding-Settings beim Erstellen
  (Cascade `ai.embedding.provider`/`-model`).
- Bei `lifecycleService.close()` wird das RAG (samt Chunks) gelöscht. Bei
  `suspend()` bleibt es liegen (Persistenz ist günstig, Resume nutzt es sofort).
- User-Tools können das `_documents`-RAG **nicht löschen** — `rag_delete` lehnt
  Reserved-Names ab. Re-Create geht nur via expliziter `reindex(rebuild=true)`
  (siehe §4.5).

Manuelle RAGs (mit Nicht-`_`-Prefix) bleiben unverändert — `rag_create`, alle
Add-Tools, `rag_delete` funktionieren wie heute.

### 4.2 Document-Filter

Ein Document landet im `_documents`-RAG genau dann, wenn alle Bedingungen erfüllt sind:

1. **Pfad-Prefix:** `path.startsWith("documents/")`. Alles unter `_vance/...`
   (recipes, scheduler, hooks, …) wird **nicht** indexiert — das ist
   Konfigurations-/Systeminternes.
2. **Document-Kind ist Text:** der Document-Kind-Resolver muss „is text"
   liefern. Heute schon implizit über `inline` / `inlineText`-Felder vs.
   Binary-Blob-Refs; wir formalisieren das mit einer
   `DocumentKindRegistry.isTextKind(kind)`-Methode.
3. **`ragEnabled != false`:** neues Boolean-Feld auf `DocumentDocument` (siehe §4.3).

Reihenfolge ist relevant: Pfad-Filter zuerst (billigster Check), dann Kind, dann
das User-Override. Negativliste vor Positivliste.

### 4.3 `ragEnabled`-Feld auf DocumentDocument

```java
public class DocumentDocument {
    // … existing fields …

    /**
     * Steuert, ob dieses Document ins Projekt-Default-RAG (_documents)
     * indexiert wird. {@code null} bedeutet "Default" — für Text-Documents
     * unter `documents/**` greift {@code true}, sonst {@code false}.
     * Explizites {@code false} schließt das Document immer aus
     * (User-Override für "zu groß", "nicht related", o.ä.).
     */
    private @Nullable Boolean ragEnabled;
}
```

Analog zur `summaryEnabled`-Semantik im Auto-Summary-Subsystem
(`planning/archive/auto-summary.md`). Default-`null` heißt „berechnen aus Doc-Kind +
Path"; explizite Werte schlagen den Default.

`DocumentDto` bekommt das Feld als Read+Write (Web-UI: Toggle pro Document).

### 4.4 Dirty-Flag + ProjectRagIndexScheduler

Indexing läuft **nicht** über Spring-Events, sondern analog zum bestehenden
Auto-Summary-Pattern: Dirty-Flag am Document, periodischer Scheduler-Tick,
atomarer Claim mit TTL, retry-by-claim-expiry. Begründung: crash-safe und
multi-pod-safe (Documents können auf jedem Pod geschrieben werden, ein
beliebiger Pod arbeitet sie ab), Backpressure (Bulk-Import explodiert nicht
in einen Embed-Storm), konsistent mit `DocumentSummaryScheduler` (gleiches
mentales Modell, gleiche Failure-Modes).

**Schema-Erweiterung am `DocumentDocument`:**

```java
public class DocumentDocument {
    // existing summary fields: summary, summaryDirty, summaryClaimedBy, summaryClaimedAt …

    /** Markiert das Document für die nächste RAG-Indexing-Runde. */
    private boolean ragDirty = false;

    /** Atomarer Claim — gesetzt von claimForRagIndex, gelöscht nach Erfolg/Failure. */
    private @Nullable String ragClaimedBy;
    private @Nullable Instant ragClaimedAt;
}
```

**Dirty-Flag setzen:** im `DocumentService.create()` / `.update()`-Pfad wird,
nachdem das Document persistiert ist, geprüft, ob Filter §4.2 zutrifft. Wenn ja
→ `ragDirty=true` als zweites atomares Update auf das Document. Wenn nein
(z.B. weil `ragEnabled` explizit auf `false` gesetzt wurde, oder das Doc unter
`_vance/...` liegt) → `ragDirty=false` und zusätzlich
`ragService.deleteBySourceRef(_documents, docId)` synchron rufen, damit
verwaiste Chunks weg sind. (Lazy-Lösung wäre, das dem Scheduler zu überlassen,
aber dann zeigt der RAG kurz veraltete Treffer — wir nehmen das synchrone
Cleanup mit, es ist billig.)

**Doc-Delete:** `DocumentService.delete()` ruft synchron
`ragService.deleteBySourceRef(_documents, docId)`. Kein Polling-Pfad nötig —
das Löschen ist ein Mongo-Delete, kein Embed-Call.

**Scheduler:** neuer `ProjectRagIndexScheduler` in `vance-brain.rag.indexer`,
nach dem Vorbild von `DocumentSummaryScheduler`:

```java
@Component
@RequiredArgsConstructor
@Slf4j
public class ProjectRagIndexScheduler {

    @Scheduled(fixedDelayString = "${vance.rag.indexer.intervalMs:30000}",
               initialDelayString = "${vance.rag.indexer.initialDelayMs:60000}")
    public void tick() {
        String selfCluster = clusterService.selfNodeName();
        List<ProjectDocument> projects = new ArrayList<>(
                projectService.findRunningByHomeNode(selfCluster));
        projects.addAll(projectService.findPodlessActive());
        if (projects.isEmpty()) return;

        Duration claimTtl = Duration.ofMinutes(claimTtlMinutes);
        for (ProjectDocument project : projects) {
            if (!isEnabled(project)) continue;          // rag.project.enabled cascade
            List<DocumentDocument> claimed = documentService.claimForRagIndex(
                    project.getTenantId(), project.getName(),
                    podId, batchSize, claimTtl);
            for (DocumentDocument doc : claimed) {
                try {
                    indexer.reindexDocument(project, doc);
                    documentService.markRagClean(doc.getId());
                } catch (RuntimeException e) {
                    log.warn("RAG indexing failed tenant='{}' project='{}' doc='{}': {}",
                            project.getTenantId(), project.getName(), doc.getPath(), e.toString());
                    // claim läuft per TTL ab, doc bleibt dirty, nächster Tick versucht's
                }
            }
        }
    }
}
```

**Settings (Defaults analog Auto-Summary):**

| Key | Default | Wirkung |
|---|---|---|
| `vance.rag.indexer.batchSize` | `10` | Max Documents pro Projekt pro Tick |
| `vance.rag.indexer.intervalMs` | `30000` | Tick-Interval |
| `vance.rag.indexer.initialDelayMs` | `60000` | Verzögerung nach Pod-Boot |
| `vance.rag.indexer.claimTtlMinutes` | `10` | TTL des Claims; nach Ablauf wird neu probiert |

**Chunk-Pipeline pro Document** (`ProjectRagIndexer.reindexDocument`):

```
1. Filter §4.2 erneut prüfen (Race-Schutz, falls sich das Doc zwischen dirty-set und claim geändert hat)
   → wenn raus, dann delete-by-sourceRef und return
2. ragService.deleteBySourceRef(_documents, docId)  # alte Chunks weg
3. ragService.addText(_documents, docContent, {sourceRef: docId, kind: "content"})
4. wenn rag.project.includeSummaries == true UND doc.summary != null:
       ragService.addText(_documents, doc.summary, {sourceRef: docId, kind: "summary"})
5. markRagClean(docId)
```

**Idempotenz** kommt über `sourceRef=docId`-Tagging auf `RagChunkDocument`. Das
Feld existiert noch nicht und muss neu rein. Beim Re-Index eines Documents
werden zuerst alle Chunks mit dem `sourceRef` gelöscht, dann frisch eingefügt.

**Summary-Integration:** wenn `DocumentSummaryDriver` eine Summary schreibt,
setzt er nebenbei `ragDirty=true` (im selben atomaren Update wie das Schreiben
der Summary). Der RAG-Indexer pickt das Doc beim nächsten Tick und schreibt
beide Chunk-Typen (`content` + `summary`) neu. Cascade-Setting
`rag.project.includeSummaries` (default `true`) entscheidet, ob der Summary-
Chunk geschrieben wird oder nicht.

**Failure-Counter** (Micrometer): `vance.rag.indexer.runs` mit Tag
`outcome ∈ {success, failed, skipped}`. Naming-Konvention aus
`CLAUDE.md`-Metriken-Abschnitt.

### 4.5 Reindex-API

```java
public class ProjectRagService {
    /**
     * Erzeugt {@code _documents} idempotent. Wird vom Lifecycle gerufen,
     * kann auch aus dem REST-Endpoint ohne weitere Effekte gerufen werden.
     */
    public RagDocument ensureDefaultRag(String tenantId, String projectId);

    /**
     * Walked durch {@code documents/**}, wendet Filter §4.2 an, ersetzt
     * alle existierenden Chunks im {@code _documents}-RAG mit frischen.
     * Behält Provider/Model/Dimension bei. Synchron (kann pro Doc
     * sekunden-lang dauern bei langen Inhalten), aber paralleler
     * Embed-Pool wäre ein Folge-PR.
     *
     * @param rebuild wenn {@code true}, wird das {@code _documents}-RAG
     *     vorher gelöscht und mit den aktuellen Embedding-Settings neu
     *     angelegt — der eine Pfad, um auf einen neuen Provider zu
     *     wechseln.
     */
    public ReindexResult reindex(String tenantId, String projectId, boolean rebuild);

    /** Beim {@code lifecycleService.close()}-Pfad. Löscht das _documents-RAG. */
    public void disposeDefaultRag(String tenantId, String projectId);
}

public record ReindexResult(
    int documentsScanned,
    int documentsIndexed,
    int documentsSkipped,
    int chunksWritten,
    Duration duration
) {}
```

**REST:** `POST /brain/{tenant}/projects/{name}/rag/reindex?rebuild={bool}` →
`ReindexResultDto`. Im Admin-Controller, JWT-protected, Permission "manage project".

### 4.6 AutoInject (Variante C — Pre-Turn-Hybrid)

Engine-Pre-Turn-Hook in `vance-brain.context.ContextAssemblerService`
(oder vergleichbarer Klasse). Logik:

```
1. Recipe-Param rag.autoInject lesen. False → skip, return.
2. Letzte User-Message extrahieren (Text-Content, ohne System-Messages, ohne
   eigene LLM-Responses).
3. Embed über `RagService.embedQuery(_documents-RAG, lastUserMessage)`.
4. Top-K = rag.topK Chunks holen. Score-Filter: nur Hits mit
   score >= rag.minScore behalten.
5. Wenn 0 Hits nach Filter → leerer Block, nichts injiziert.
6. Sonst: System-Prompt um Pebble-Template-Block ergänzen:
       <rag-context>
       - {{ chunk.sourceRef }} (score {{ chunk.score | round(2) }}): "{{ chunk.content }}"
       …
       </rag-context>
7. Tool-Surface: wenn rag.expose.tool == true, `rag_query` bleibt in der
   Tool-Whitelist (Modell kann zusätzlich gezielt querien).
```

Recipe-Params (in `recipes.yaml` / `Recipe.params`):

```yaml
rag:
  autoInject: false    # default
  minScore: 0.65
  topK: 5
  expose:
    tool: true
```

Default für alle Recipes: `autoInject: false, expose.tool: true` (kein Token-
Overhead, Tool bleibt verfügbar für proaktive Queries).

Empfohlene Recipes mit `autoInject: true`:
- `default` (Stock-Chat): erstmal `false`, weil nicht jeder Chat RAG braucht;
  Tenants/Projekte können das per Setting overriden (siehe §4.7).
- Spätere Recipes wie `research-deep` / `analyze-codebase`: `autoInject: true, topK: 10`.

Recipes, die RAG **nicht** wollen (Eddie als Hub-Engine, knappe Antworten, etc.):
`autoInject: false, expose.tool: false` — kein Tool, kein Inject. Eddie würde
das setzen, weil sie kein Domänen-RAG hat (sie sitzt im User-Projekt).

### 4.7 Cascade-Settings

| Key | Default | Wirkung |
|---|---|---|
| `rag.project.enabled` | `true` | Schaltet das `_documents`-RAG für ein Projekt komplett aus. Doc-Listener no-op, AutoInject no-op. Manuelle RAGs unbeeinflusst. |
| `rag.project.includeSummaries` | `true` | Ob `DocumentSummaryUpdatedEvent` zu Summary-Chunks (`kind=summary`) führt. |
| `rag.autoInject.enabled` | `null` | Tenant/Projekt-Override für `rag.autoInject` aus dem Recipe. `null` = Recipe gewinnt; explizit `true`/`false` schlägt das Recipe. |

**Recipe vs. Cascade-Hierarchie:** Recipe-Param ist der **Basis-Default**,
Cascade-Setting `rag.autoInject.enabled` ist der Tenant/Projekt-Override. Beispiel:
- Recipe `default` hat `rag.autoInject: false`.
- Tenant „acme" setzt `rag.autoInject.enabled: true` (Projekt-Group, Project, …).
- → Für alle Projekte unter acme mit Recipe `default` ist AutoInject aktiv.

`expose.tool` und `minScore`/`topK` bleiben Recipe-only (keine Cascade), weil
sie inhaltlich Recipe-spezifisch sind („will diese Engine das Tool überhaupt?").

## 5. Lifecycle-Integration

| Hook | Aktion | Pfad |
|---|---|---|
| `ProjectLifecycleService.bring()` (nach `transitionStatus INIT → RECOVERING`) | `projectRagService.ensureDefaultRag(tenant, project)` | sync, idempotent |
| `lifecycleService.suspend()` | keine RAG-Aktion | — |
| `lifecycleService.close()` | `projectRagService.disposeDefaultRag(tenant, project)` + alle manuellen RAGs des Projekts löschen | nach `workspaceService.dispose`, vor `projectService.close` |

Bei Bring auf ein bestehendes (SUSPENDED → RECOVERING → RUNNING) Projekt ist
`ensureDefaultRag` ein no-op (das RAG existiert noch).

## 6. Web-UI

Zwei Touchpoints, beide v1-tauglich:

### 6.1 Documents-Editor: pro-Doc `ragEnabled`-Toggle

In der Doc-Detail-View (existierender Editor unter `client_web/packages/vance-face/src/editors/documents/`):

- Neuer Checkbox-Block neben dem bestehenden `summaryEnabled`-Block (analog
  positioniert).
- Drei Zustände: „Auto (default)", „Always index", „Never index". Mapping:
  `null` / `true` / `false`.
- Bei Save: Document-Update via REST. Document-Listener triggert sich von selbst,
  schreibt/löscht Chunks.

### 6.2 RAG-Status-Widget (im Documents- oder Insights-Editor)

Eigene Sektion (oder kleinerer Panel-Bereich):

- Anzeige: „Default-RAG `_documents` — Provider: gemini/text-embedding-004 —
  X Documents indexed, Y Chunks". Daten via neuem REST-Endpoint
  `GET /brain/{tenant}/projects/{name}/rag/status` (read-only Snapshot).
- Button **„Reindex"** (`POST .../rag/reindex?rebuild=false`). Inkrementeller
  Neuaufbau, behält Provider.
- Button **„Reindex with current embedding model"** — secondary,
  Bestätigungsdialog, `rebuild=true`. Erklärung: „Löscht das aktuelle RAG und
  baut es mit den aktuell konfigurierten Embedding-Settings neu auf. Nötig
  nach Provider-Wechsel."

Liste der manuellen RAGs darunter (read-only Übersicht), ohne Operationen — die
laufen wie heute über die Tool-Surface der Engines.

## 7. Migration / Initial-Rollout

Bestehende Projekte haben kein `_documents`-RAG. Migrationsstrategie:

- **Lazy:** beim ersten `bring()` nach Deploy wird `ensureDefaultRag` aufgerufen,
  RAG entsteht leer. Erster Reindex-Klick füllt es. Akzeptabel für die meisten
  Projekte.
- **Optional:** ein einmaliges Boot-Job, das alle RUNNING-Projekte enumeriert
  und `ensureDefaultRag` + optional ein Hintergrund-Reindex schedulet.
  Eher nicht für v1 — passt zu Multi-Pod-Bringt-Sturm-Diskussion aus
  `project-home-cluster-refactor.md` §10.

Bestehende manuelle RAGs bleiben unangefasst (anderer Name, andere Existenz).

## 8. Out-of-band-Failures / Edge Cases

- **Reindex auf großes Projekt (Web-UI-Button):** Embed-Calls dauern. v1 macht
  synchron; REST blockiert. Bei `wb` typischen Projektgrößen (<1000 Documents)
  akzeptabel. Folge-PR: Background-Job + `GET /…/rag/reindex/status`.
  (Der periodische Scheduler ist davon unabhängig — der arbeitet stetig im
  Hintergrund, batchSize-begrenzt.)
- **Embed-Provider down:** Doc-Save-Pfad scheitert nicht (der setzt nur
  `ragDirty=true`, kein Embed-Call). Der Scheduler-Tick rennt in den Fehler,
  warn-loggt, der Claim läuft per TTL ab, beim nächsten Tick wird's neu
  versucht. Self-healing, ohne dass das Document selbst inkonsistent bleibt.
- **`_documents`-RAG fehlt aber soll existieren:** wenn jemand das via Mongo
  manuell gelöscht hat. Beim nächsten `bring()` / `ensureDefaultRag` wird's
  wieder angelegt, **leer**. Reindex muss der User triggern, oder die
  bestehenden Documents sind alle `ragDirty=false` und werden erst beim
  nächsten Doc-Touch wieder gepickt — daher: nach `ensureDefaultRag` für ein
  re-created RAG ein One-Shot-Bulk-Dirty-Set über `documents/**` erwägen
  (Phase-3-Aufgabe, im Rebuild-Pfad ohnehin nötig).
- **Document mit `inlineText` aber `kind=binary`:** Filter `isTextKind` gewinnt
  über das Inline-Feld. Wenn der Resolver das nicht eindeutig sagen kann
  (fehlender Kind, NULL), → conservative: skip.
- **Recipe mit AutoInject + leerem RAG:** Embed-Call läuft trotzdem (kostet
  Tokens), Top-K liefert 0 Treffer, leerer Block. Verschwendung. Optional:
  Vor dem Embed prüfen, ob `RagCatalogService.getChunkCount(_documents) > 0`
  — wenn 0, skip. Kleine Optimierung, nice-to-have.
- **Race: Doc-Update zwischen `ragDirty=true` und Claim:** ein zweites Update
  setzt `ragDirty=true` erneut, der Claim hält aber den TTL-Lock. Akzeptabel
  — wenn der Indexer mit dem alten Stand fertig ist, sieht er `ragDirty=true`
  und der Doc wird im nächsten Tick erneut eingesammelt. Doppelarbeit kostet
  einen Embed-Call extra, aber ist korrekt.

## 9. Tests

- **Unit (vance-shared):**
  - `RagCatalogService.reservedName`-Schutz (`_documents` darf nicht via `rag_delete` gelöscht werden).
  - `DocumentKindRegistry.isTextKind`-Edge-Cases.
  - `DocumentService.create/update`: Filter §4.2 → `ragDirty`-Pflege (true bei
    Match, false + synchroner `deleteBySourceRef` sonst).
  - `DocumentService.claimForRagIndex`: TTL-basierter atomarer Claim,
    analog zum existierenden `claimForSummary`-Test.
- **Unit (vance-brain):**
  - `ProjectRagIndexer.reindexDocument`: gemockter `RagService`, gemocktes Doc
    → erwartete `deleteBySourceRef`+`addText`-Aufrufe inkl. Summary-Chunk.
  - `ProjectRagIndexScheduler`: gemocktes Projekt-Set, gemockter Claim → erwartete
    Indexer-Calls. Skipping-Pfad bei `rag.project.enabled=false`.
  - `ProjectRagService.reindex(rebuild=true)`: alter RAG weg, neuer mit
    aktuellen Embedding-Settings entsteht, alle Docs sind `ragDirty=true`.
  - `ContextAssemblerService`-AutoInject: Recipe-Param × Cascade-Override × Score-Threshold.
- **Integration (qa/ai-test, opt-in):**
  - End-to-End: Document erstellen → ragDirty=true → Tick warten → Chunks da →
    Document löschen → Chunks weg (synchron) → Reindex-Button → konsistenter Zustand.
  - AutoInject: Recipe mit `autoInject=true`, RAG mit relevantem Chunk, User-Frage
    trifft den Chunk, System-Prompt enthält den `<rag-context>`-Block.

## 10. Phasen

### Phase 1 — Schema + Filter + `ensureDefaultRag`

- `DocumentDocument.ragEnabled` (`@Nullable Boolean`), `ragDirty`,
  `ragClaimedBy`, `ragClaimedAt`.
- `DocumentKindRegistry.isTextKind(kind)` formalisieren.
- `RagChunkDocument.sourceRef`-Feld + `deleteBySourceRef(ragId, docId)` auf
  `RagService`/`RagCatalogService`.
- `ProjectRagService.ensureDefaultRag` + Reserved-Name-Schutz in `RagCatalogService`.
- `ProjectLifecycleService.bring()` ruft `ensureDefaultRag`; `close()` ruft `disposeDefaultRag`.
- Unit-Tests.

### Phase 2 — Dirty-Flag-Pflege im DocumentService

- In `DocumentService.create()`/`.update()`: nach dem Persistieren Filter §4.2
  prüfen; bei Match `ragDirty=true`, sonst `ragDirty=false` + synchroner
  `ragService.deleteBySourceRef(_documents, docId)`.
- In `DocumentService.delete()`: synchroner `deleteBySourceRef` vor dem
  eigentlichen Doc-Delete.
- `claimForRagIndex(tenant, project, claimedBy, batchSize, ttl)`-Methode auf
  `DocumentService` analog `claimForSummary`.
- `markRagClean(docId)` + Failure-Pfad (`releaseRagClaim` ohne `markRagClean` →
  TTL-Verfall regelt das).

### Phase 3 — ProjectRagIndexScheduler

- `@Scheduled` Tick analog `DocumentSummaryScheduler` (homeNode-Filter,
  Podless-Active, claim, indexer).
- `ProjectRagIndexer.reindexDocument(project, doc)`: Pipeline aus §4.4.
- Settings `vance.rag.indexer.batchSize`/`intervalMs`/`initialDelayMs`/
  `claimTtlMinutes`.
- Counter `vance.rag.indexer.runs` mit `outcome`-Tag.
- Rebuild-Pfad (Phase 4) braucht Bulk-Dirty-Set über alle Docs eines Projekts —
  zentrale Helper-Methode `markAllForReindex(tenantId, projectId)` einziehen.

### Phase 4 — Reindex-API + REST + Summary-Integration

- `ProjectRagService.reindex(rebuild=bool)`:
  - `rebuild=true` → RAG droppen, `ensureDefaultRag` mit aktuellen
    Embedding-Settings, `markAllForReindex(tenant, project)`. Der Scheduler
    arbeitet die Liste im Hintergrund ab.
  - `rebuild=false` → nur `markAllForReindex`, RAG bleibt mit gepinntem Modell.
- Admin-Controller-Endpoint `POST /brain/{tenant}/projects/{name}/rag/reindex?rebuild={bool}`.
- Status-Endpoint `GET .../rag/status` für die UI (Chunk-Count, Embedding-
  Modell, Anzahl `ragDirty=true` als „Pending"-Indikator).
- `DocumentSummaryDriver` setzt `ragDirty=true` nach Summary-Schreibvorgang.
  Cascade-Setting `rag.project.includeSummaries` respektiert der Indexer.

### Phase 5 — AutoInject im Context-Assembler (Arthur done; other engines TODO)

- Recipe-Params `rag.autoInject` / `rag.minScore` / `rag.topK` werden aus
  `process.engineParams` gelesen (dotted-Key oder nested-Map).
- Cascade-Setting `rag.autoInject.enabled` (String-Cascade, `true`/`false`-
  Parse) überschreibt das Recipe.
- `RagAutoInjectService.composeBlock(process, userText)` rendert einen
  Markdown-`<rag-context>`-Block mit Pfad/Score/Kind und Content-One-Liner.
- Arthur ruft den Service nach dem Memory-Block — als zusätzliche
  `VanceSystemMessage.dynamic(...)` SystemMessage.
- Engines Ford / Marvin / Vogon / Eddie / Jeltz sind noch nicht
  angeschlossen — der Service ist generisch, der `ObjectProvider`-Inject
  pattern macht's pro Engine einfach.

### Phase 6 — Web-UI

- `ragEnabled`-Tristate-Toggle im Documents-Editor.
- RAG-Status-Widget mit zwei Reindex-Buttons im Insights-Editor.

### Phase 7 — End-to-End-qa-Tests (opt-in)

- `ProjectRagIndexingE2ETest`: Doc-Create + Tick → Chunks da; Doc-Update + Tick →
  Chunks neu; Doc-Delete → Chunks weg synchron.
- `ProjectRagAutoInjectE2ETest`: Recipe mit `autoInject=true` + relevantem Chunk
  → LLM-Prompt enthält den erwarteten `<rag-context>`-Block.

## 11. Offene Punkte

1. **UI-Verortung des RAG-Widgets:** als Sektion im Insights-Editor (passt
   thematisch), als Sub-Editor neben Documents (näher am Doc-Layer), oder als
   eigener „RAG"-Editor in der Sidebar (eigener Tab)? Tendenz: Insights-
   Sektion erstmal; ein eigener Editor lohnt nur, wenn RAG-Operationen
   substanziell wachsen.
2. **Score-Threshold-Default:** `0.65` ist Gemini-spezifisch. Für andere
   Embedding-Modelle muss der Default ggf. anders sein. Pro-Modell-Default
   in `ai-models.yaml` hinterlegen? Erstmal Recipe-Default `0.65`, Tenant
   überschreibt bei Bedarf. v1 lässt den globalen Default; Pro-Modell-
   Defaults sind Phase-N-Aufgabe.
3. **Web-UI-Reindex-Latenz:** der UI-Button macht `markAllForReindex`
   synchron und blockt kurz bei großen Projekten. Bei >1000 Documents ggf.
   Background-Job + `GET /rag/reindex/status`. Folge-PR. Der periodische
   Scheduler ist unabhängig — er arbeitet die Dirty-Queue im Hintergrund ab.
4. **Multi-Provider-RAG-Mix:** wenn ein Tenant mehrere RAGs mit verschiedenen
   Embedding-Providern hat (z.B. `_documents` mit Gemini, manuelles
   `research-archive` mit OpenAI), gibt es **kein technisches Problem** —
   jeder RAG ist gepinnt. Banner im RAG-Status, der das pro RAG anzeigt,
   nur wenn der Bedarf konkret wird.
