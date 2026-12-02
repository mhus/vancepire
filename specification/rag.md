# Vancetope — RAG (Retrieval-Augmented Generation)

> How Vancetope puts documents into a vector index, how the index is synchronized with the project lifecycle, and how LLM engines query hits from this index. Builds on the existing, low-level RAG subsystem (`RagDocument`/`RagChunkDocument`/`RagBackend`) and puts a canonical **project RAG layer** on top.
>
> See also: [project-lifecycle.md](project-lifecycle.md) | [auto-summary.md](../readme/auto-summary.md) | [llm-resource-management.md](llm-resource-management.md) | [knowledge-graph.md](knowledge-graph.md) (a system of its own, not RAG) | [planning/archive/project-rag.md](../planning/archive/project-rag.md)

---

## 1. Purpose

The documents of a project should be addressable for RAG queries without explicit tool calls. Concretely:

- a **default RAG per project** named `_documents`, created automatically on the first `bring()`,
- automatic indexing of all documents under `documents/**` (path filter, mime filter, user override),
- crash-safe incremental indexing via the same dirty-flag/scheduler pattern as the auto summary,
- manual reindex/rebuild actions via REST and web UI,
- a recipe-controlled AutoInject variant that patches RAG hits into the system prompt per turn.

Manual RAGs (with a non-`_` prefix) stay unchanged — user tools (`rag_create`, `rag_add_text`, `rag_query`, `rag_delete`) remain an equal path next to the default RAG.

---

## 2. Terms

| Term | What it is |
|---|---|
| **RAG** | A catalog unit (`RagDocument`) plus the set of its chunks (`RagChunkDocument`). Unique per `(tenantId, projectId, name)`. |
| **Project default RAG** | The RAG with the reserved name `_documents`. Created idempotently by `ProjectLifecycleService.bring()`, deleted on `close()`. Untouched on `suspend()`. |
| **Reserved name** | RAG names with a `_` prefix are system-owned (`_documents`, later possibly more). `rag_create`/`rag_delete` reject them. |
| **Eligibility** | A filter that decides whether a document lands in the project default RAG: path prefix `documents/` + textual mime type + `ragEnabled` override. |
| **`ragDirty`** | A boolean on the `DocumentDocument`. Set by the DocumentService on create/update if the filter applies; cleared by the indexer scheduler after successful writing. Analogous to the auto-summary `summaryDirty`. |
| **`ragClaimedBy`/`ragClaimedAt`** | Atomic claim for the indexer (analogous to summary `claimedBy`/`claimedAt`). TTL-based lock, recovery on pod crashes. |
| **Indexer tick** | `ProjectRagIndexScheduler` runs periodically, claims a batch per project and calls `ProjectRagIndexer.reindexDocument` per document. |

---

## 3. Data model

### 3.1 `ProjectDocument` (unchanged)

No new field. The default RAG is a standalone Mongo document (`RagDocument`) that references the project scope via `tenantId`+`projectId`+`name=_documents`.

### 3.2 `DocumentDocument` — RAG fields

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

Compound index `tenant_project_rag_claim_idx` on `(tenantId, projectId, ragDirty, ragClaimedBy)` for an efficient claim query.

### 3.3 `RagDocument` (unchanged)

Pins embedding provider, model and dimension on creation. Fields are **immutable** after create — a provider/model change is always "drop + re-create", no in-place re-embed (see §6.2).

### 3.4 `RagChunkDocument`

Fields unchanged. The existing `sourceRef` field is filled by the project RAG indexer with the **document ID**, so that `ragService.removeBySource(ragId, docId)` can remove a document from the RAG. The metadata map on the chunks carries two convention keys:

- `kind`: `"content"` for body chunks, `"summary"` for summary chunks (see §4.3).
- `path`: document path as plain text, primarily for debugging and UI display.

---

## 4. Indexing pipeline

### 4.1 Filter

A document lands in the `_documents` RAG exactly if all three conditions are met (checked by `DocumentService.isRagEligible`):

1. `path.startsWith("documents/")` — everything under `_vance/`, `_vance/trash/`, `_chatbox/`, `_slart/` etc. is **not** indexed.
2. `isTextual(mimeType)` — `text/*` or one of the code mime types from the existing `CODE_MIME_WHITELIST`.
3. `ragEnabled != false` — the user override beats the default; with `ragEnabled == true` it is even included against conditions 1+2.

Order in code: first the `ragEnabled` override (if set), otherwise path prefix, then mime.

### 4.2 Dirty flag maintenance

- **`DocumentService.create`** — after persisting, `ragDirty=true` is set if the filter applies.
- **`DocumentService.update`** — if body content, path or `ragEnabled` change, `ragDirty=true` is set. The indexer re-checks the filter on pickup (race protection).
- **`DocumentService.delete`** — synchronous cleanup via `ragService.removeBySource(_documents, docId)`. No polling path needed: delete is a Mongo delete + Mongo delete, no embed calls.
- **`DocumentSummaryDriver.run`** — after a successful summary write it calls `documentService.markRagDirty(docId)` so that the summary chunk is written along in the next tick.

### 4.3 Indexer pipeline (per document)

`ProjectRagIndexer.reindexDocument(DocumentDocument)`:

```
1. Re-check the filter §4.1.
2a. Filter says "no": ragService.removeBySource(_documents, docId) + markRagClean → done.
2b. Filter says "yes":
    a. ragService.removeBySource(_documents, docId)       # old chunks gone
    b. ragService.addText(_documents, docId, content, {kind: "content", path})
    c. if rag.project.includeSummaries == true AND summary != null:
         ragService.addText(_documents, docId, summary, {kind: "summary", path})
    d. markRagClean(docId)
```

Failures of the embed call are caught by the scheduler tick → `releaseRagClaim(docId)` → TTL-based recovery on the next tick.

### 4.4 Scheduler (`ProjectRagIndexScheduler`)

Periodic (default 30 s, configurable via `vance.rag.indexer.interval-ms`):

```
1. Determine all active projects (`_tenant`).
2. Per project:
   a. Check the rag.project.enabled cascade setting → skip if false.
   b. claimForRagIndex(tenant, project, podId, batchSize, claimTtl).
   c. Per claimed doc: indexer.reindexDocument(doc).
      - Success: counter "outcome=success".
      - Failure: releaseRagClaim(docId) + counter "outcome=failed".
```

Settings:

| Key | Default | Effect |
|---|---|---|
| `vance.rag.indexer.batch-size` | 10 | Max documents per project per tick |
| `vance.rag.indexer.interval-ms` | 30000 | Tick interval |
| `vance.rag.indexer.initial-delay-ms` | 60000 | Delay after pod boot |
| `vance.rag.indexer.claim-ttl-minutes` | 10 | Claim TTL |

Metrics (Micrometer counter): `vance.rag.indexer.runs` with tag `outcome ∈ {success, failed, skipped}`.

### 4.5 Cascade settings

| Key | Default | Effect |
|---|---|---|
| `rag.project.enabled` | `true` | Switches the `_documents` RAG off completely for a project. Indexer no-op, AutoInject no-op. Manual RAGs unaffected. |
| `rag.project.includeSummaries` | `true` | Whether `summary` chunks are written in addition to the `content` chunk. |
| `rag.autoInject.enabled` | `null` | Tenant/project **default** for recipes without an explicit RAG stance. Takes `ON`/`OFF`/`AUTO` **and** legacy `true`/`false` (see §5). `null`/`AUTO` = no constraint at this scope. Does **not** beat a recipe that explicitly sets `ON`/`OFF` (innermost wins). |
| `ai.embedding.provider` | `none` | Embedding backend for RAG. Values: `none` (RAG off for the tenant — no indexing, no embed call, no WARN logs), `embedded` (in-process E5-small-v2, keyless, 384-dim, ~120 MB in the JAR), `gemini`, `openai`. Pinned on **creating** new RAGs; existing RAGs keep using their original backend as long as the tenant does not switch back to `none` (kill switch — see §6.1). |
| `ai.embedding.model` | provider-dependent (Gemini: `gemini-embedding-001`) | Model name. For `embedded` the field is ignored; for `openai` e.g. `text-embedding-3-small` or an Ollama model name (`nomic-embed-text`) behind `baseUrl`. |
| `ai.embedding.apiKey` | — | PASSWORD setting, separate from the chat LLM credential namespace (`ai.provider.*.apiKey`). Ignored for `embedded`/`none`. Mandatory for `gemini`/`openai` — even with keyless OpenAI-compat endpoints (Ollama/TEI) a non-empty placeholder must be present. |
| `ai.embedding.baseUrl` | — | Read only by the `openai` provider. Empty = `https://api.openai.com`. Routes OpenAI-compatible endpoints: Ollama (`http://localhost:11434/v1`), TEI in the cluster, vLLM, OpenRouter, Cortecs. |

---

## 5. AutoInject — RAG hits in the system prompt

**Status:** implemented for **Arthur** (reactive chat engine). Other engines (Ford, Marvin, Vogon, Eddie, Jeltz) are not yet connected — the service `RagAutoInjectService` is generic and can be docked to any engine that can add a dynamic system block via `ObjectProvider` injection.

Variant C — pre-turn hybrid with threshold:

```
1. The pre-turn hook (in the engine, after the memory block) resolves the
   enablement per innermost-wins (the first deciding level wins):
     a. Recipe param rag.autoInject == ON/OFF → wins (recipe identity).
     b. otherwise cascade setting rag.autoInject.enabled (tenant/project),
        ON/OFF (also true/false) → wins.
     c. AUTO / not set everywhere → hard default OFF.
   Off → skip, no RAG block.
2. Extract the last user message of the turn from the inbox.
   (With several UserChatInput entries: concatenation.)
3. ragService.query(_documents, userMessage, topK) — the RagService
   does the embed call internally with the pinned model of the RAG.
4. Sort out hits with score < rag.minScore.
5. With ≥1 hit: a dynamic SystemMessage (markdown block <rag-context>)
   is added below the memory block:

     <rag-context>
     Top relevant excerpts from the project's documents. Cite the
     source path when you use these.

     - documents/notes/topic.md (score 0.81)
       Vancetope is a think tool, not a productivity tool. …
     - documents/architecture.md [summary] (score 0.72)
       Multi-pod cluster with Mongo-centered state. …

     </rag-context>

6. Tool surface: rag_query stays unchanged in the tool whitelist
   (no separate expose mechanism in v1 — the tool is recipe-
   driven via the normal allowedTools schema).
```

Recipe params (on `process.engineParams`):

```yaml
rag:
  autoInject: AUTO     # ON | OFF | AUTO (default AUTO → hard floor OFF)
  minScore: 0.65       # threshold, model-dependent
  topK: 5
```

**Three-value vocabulary (`ON`/`OFF`/`AUTO`) on the recipe param *and* the setting `rag.autoInject.enabled`.** Legacy booleans are mapped (`true`→`ON`, `false`→`OFF`) — the setting key stays `.enabled`, no new key. Note YAML: bare `ON`/`OFF` are collapsed to booleans by SnakeYAML — **quote** the enum value in the recipe (`"OFF"`) or write `AUTO`/`false`.

Why three values instead of just turning the precedence on a boolean: a boolean cannot distinguish "recipe says explicitly OFF" (→ beat the setting) from "recipe says nothing" (→ the setting decides) — both would be `false`. Only the third value `AUTO` (= default) makes "defer" expressible.

Precedence **innermost wins** (consistent with all other Vancetope cascades):

- **Recipe `ON`/`OFF` wins** over the setting — the RAG stance is part of the recipe identity. A `discuss`-like recipe pins `OFF` and cannot be force-activated by any project.
- Recipe `AUTO`/absent → the cascade setting `rag.autoInject.enabled` decides: `ON`/`OFF` wins, `AUTO`/absent defers further.
- `AUTO`/absent on all levels → hard default `OFF`.

`AUTO` means "no constraint at this scope": set at a scope, it shadows an outer `ON`/`OFF` back to the default. An absolute operator kill switch (setting beats even recipe `ON`) deliberately does **not** exist — that would contradict innermost-wins; if ever needed, an explicit `rag.autoInject.force` would be added (YAGNI).

Failure modes:

- No `_documents` RAG present (e.g. embed provider not configured) → silent skip.
- The embed/query call fails → warn log, silent skip (no RAG block, the turn continues normally).
- The inbox contains no user text (e.g. a pure wakeup turn) → silent skip.

The render style is **fixed statically in `RagAutoInjectService.composeBlock`**, not Pebble-templated. If a recipe wants a different style, that is a follow-up refactor (a separate `rag.template` param or Pebble var).

---

## 6. Lifecycle integration

### 6.1 Project lifecycle

| Hook | Action | Tolerance |
|---|---|---|
| `ProjectLifecycleService.bring()` (after `workspaceService.init`) | `ProjectRagService.ensureDefaultRag(tenant, project)` | Tenant with `ai.embedding.provider=none` ⇒ silent skip (Optional empty, no WARN, no RAG doc created). Otherwise best-effort: an embedding provider misconfig does not throw, but warn-logs. The project reaches RUNNING in both cases. |
| `ProjectLifecycleService.suspend()` | no RAG action | — |
| `ProjectLifecycleService.close()` (after `workspaceService.dispose`) | `ProjectRagService.disposeDefaultRag(tenant, project)` | Best-effort: warn log on error. |

**Tenant kill switch.** `ai.embedding.provider=none` acts not only on creation, but also continuously against legacy stock. `ProjectRagIndexScheduler` checks per tick + per tenant `RagService.isEmbeddingEnabled(tenantId)` and skips the claim path completely (counter `vance.rag.indexer.runs{outcome=tenant_disabled}`). `RagService.modelFor(rag)` throws a clear exception if someone nevertheless makes an embed/query call directly against an old RAG — so that a tenant cannot accidentally keep issuing embed calls after it has officially deactivated RAG.

`suspend` deliberately leaves the RAG in place — the index storage is cheap in Mongo, resume uses it immediately.

### 6.2 Provider change = drop + re-create

`RagDocument.embeddingProvider`/`-Model`/`-Dimension` are **immutable after create**. A switch from e.g. `gemini:text-embedding-004` to `openai:text-embedding-3-small` always runs as:

1. `rag.reindex(rebuild=true)` (REST/UI button or service call).
2. Server: `disposeDefaultRag` → `ensureDefaultRag` with the current setting → `markAllForReindex`.
3. The scheduler re-indexes all eligible docs into the fresh RAG.

Rationale: embeddings are not model-portable. Vector spaces of different models are geometrically not comparable; a mixed index would be garbage. Drop + re-create is the only clean migration.

---

## 7. REST surface

Under `/brain/{tenant}/projects/{project}/rag`, JWT-protected, permission `WRITE` on the project resource (the same gate for status read and reindex):

| Method | Path | Description |
|---|---|---|
| `POST` | `/reindex?rebuild={bool}` | `rebuild=false` queues all docs for re-index. `rebuild=true` drops first and creates anew with current settings. Returns `{rebuild, documentsQueued}`. |
| `GET` | `/status` | Read-only snapshot: `{exists, ragId, embeddingProvider, embeddingModel, chunkCount, createdAt}` for the web UI. |

Manual RAGs continue to be managed via the `rag_*` tools on the WebSocket tool surface — no REST surface for that in v1.

---

## 8. Web UI

### 8.1 Documents editor — `ragEnabled` tri-state

In the document detail next to the `autoSummary` block a radio tri-state "Project RAG":

- **Auto** — follows filter §4.1 (default).
- **Always index** — `ragEnabled=true`.
- **Never index** — `ragEnabled=false`.

Wire format: `DocumentUpdateRequest.ragEnabled: "auto" | "on" | "off"`. The server parses into Boolean|null and calls `documentService.setRagEnabledOverride(docId, value)`. Sets `ragDirty=true` so that the indexer adjusts the chunks on the next tick.

### 8.2 Insights editor — RAG tab

A top tab of its own "RAG" in the Insights editor (next to sessions, recipes, …). Content:

- Status card: `_documents` RAG present? Provider/model, chunk count, created-at.
- Action card with three buttons:
  - **Reindex** — `POST .../rag/reindex?rebuild=false`, incremental rebuild with the pinned model.
  - **Rebuild with current embedding model** — `POST .../rag/reindex?rebuild=true`, confirmation dialog. Drop + re-create + bulk dirty set.
  - **Refresh** — a new GET status call.

Manual RAGs are **not** managed in the UI in v1 — they appear only as a side effect of tool calls and are visible via tooling.

---

## 9. Manual RAGs (user tools)

Still available, unchanged in v1:

- `rag_create(name, title?, description?, chunkSize?, chunkOverlap?)` — rejects reserved names with a `_` prefix.
- `rag_add_text(ragId, sourceRef?, text, metadata?)`
- `rag_add_document(ragId, documentId)` and `rag_add_path(ragId, pathPrefix)` — user-triggered bulk import of individual docs.
- `rag_query(ragId, query, topK)` — manual querying.
- `rag_delete(ragId)` — rejects reserved names.
- `rag_list(projectId)` — lists all RAGs (default + manual) of a project.

User tools may **read** the `_documents` RAG (`rag_query`, `rag_list`), but **not delete or rename** it. Writing (`rag_add_*`) to the default RAG is allowed, but the next indexer tick comes through and overwrites manually added chunks for the same `sourceRef` — sensible only as a quick test, not as a production pattern.

---

## 10. Failure modes

| Scenario | Behavior |
|---|---|
| Embedding provider not configured | `ensureDefaultRag` warn log, the lifecycle reaches RUNNING anyway. `findDefaultRag` returns empty until corrected. The indexer tick implicitly skips projects without a RAG (the indexer calls `ensureDefaultRag` itself and fails there). |
| Embed call fails (network, rate limit) | The indexer warn-logs, `releaseRagClaim`, TTL expiry → the next tick tries again. Self-healing. |
| Bulk import via kit / restore | Sets `ragDirty=true` on all eligible docs. The indexer works the queue off with `batchSize` — no embed storm. |
| Process crash between claim and write | The claim TTL expires, the same process claims again after reboot. |
| `_documents` RAG deleted manually (Mongo direct access) | Re-created empty on the next `bring()` or reindex. Existing docs are `ragDirty=false` and are picked only on the next touch — therefore: after such a reset call `rag.reindex(rebuild=false)` once (bulk dirty set over all ACTIVE docs). |
| Race "doc update + claim in parallel" | The update sets `ragDirty=true` again. The claim holds the TTL lock. When the indexer finishes, it sees the second dirty marking and the doc is collected again on the next tick. Duplicate work, but consistent. |

---

## 11. What this spec does NOT regulate

- **Federated query** over several RAGs in one call. Whoever wants that calls `rag_query` per RAG.
- **Token-based chunking.** Char-based as today. Token chunking when LLM context boundaries get tight.
- **Background reindex for very large projects.** v1 does `rag.reindex` synchronously (markAllForReindex), the web UI button blocks briefly. With >1000 documents possibly a follow-up PR with `GET /rag/reindex/status`.
- **JSON export into the `_vance/...` document layer.** Mongo is the source of truth, no double storage.
- **In-place re-embed** on a provider change. Always "drop + re-create" (§6.2).
- **Cross-project search.** A RAG query lies in project scope; tenant-wide search is not v1.
- **AutoInject variant A or B** (pre-turn without threshold / tool-only). The plan is variant C (hybrid with threshold).

---

## 12. Relation to other specs

- [project-lifecycle.md §5.1, §5.3](project-lifecycle.md) — `bring()`/`close()` as the RAG lifecycle anchor.
- [auto-summary.md (readme)](../readme/auto-summary.md) — identical dirty flag/claim pattern; the summary driver bumps `ragDirty` so that summary chunks land.
- [llm-resource-management.md §3a](llm-resource-management.md) — cascade resolution for `ai.embedding.*` settings.
- [knowledge-graph.md](knowledge-graph.md) — a system of its own (relations + insights), not RAG. Both can exist in parallel per project.
- [recipes.md](recipes.md) — `params.rag.*` as the recipe surface for AutoInject (phase 5).
- [planning/archive/project-rag.md](../planning/archive/project-rag.md) — implementation plan + phases + trade-offs.
