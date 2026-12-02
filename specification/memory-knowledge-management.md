# Vancetope — Memory & Knowledge Management

> Defines how knowledge in Vancetope is structured, stored, tagged and made searchable.
> See also: [vision](vision.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [workflows](workflows.md)

---

## 1. Problem with the previous concept

The memory model from the [brainstorming think flow](reference/brainstorming think flow.md) and the prototype is too simple:
- Flat list of strings (`GlobalMemoryService`)
- No file reference — only text
- No structure — no folder, no file, no context
- No tagging — not filterable, not categorizable
- No RAG — not semantically searchable
- No scope isolation — everything is global or not at all

A real project system needs a **knowledge management system** as an integral part of the brain.

---

## 2. What memory in Vancetope actually is

Memory is not just "facts that the brain remembers". It is all the knowledge that is accumulated in a scope. This includes:

| Type | Examples | Origin |
|-----|-----------|----------|
| **Facts** | "Supervisor is Prof. Müller", "Deadline is 15 June" | User, think-process result |
| **Files** | PDFs, papers, images, code snippets | User upload, think-process output, tool result |
| **Notes** | Free-text notes, summaries, ideas | User, think-process result |
| **Results** | Output of a task node, intermediate and final results | Think-process execution |
| **References** | Links, quotes, cross-references between documents | Think process, user |
| **Structured data** | Tables, JSON, YAML configurations | Tools, think-process output |

---

## 3. Organization structure

### 3.1 Documents as the basic unit

Everything in memory is a **document**. A document has:

```yaml
id: doc_abc123
scope: think-process/tp_12          # or project/proj_5, group/grp_1
type: note                     # note | file | result | fact | reference
title: "Summary: Attention is All You Need"
content: "..."                 # text content or file path
mime_type: text/markdown       # or application/pdf, image/png, etc.
tags: [attention, transformer, foundational, 2017]
source:
  type: think_process_result          # user_upload | think_process_result | tool_output | manual
  thinkProcessId: tp_12
  node_id: node_7_1
created_at: 2026-04-23T10:00:00
updated_at: 2026-04-23T14:30:00
metadata:
  author: "Vaswani et al."
  year: 2017
  relevance: high
```

### 3.2 Folders / files

Documents can be organized in **folders**. A folder is itself a document of type `folder`:

```yaml
id: doc_folder_papers
scope: project/proj_5
type: folder
title: "Papers"
tags: [literature]
children:
  - doc_abc123    # Attention is All You Need
  - doc_def456    # Sparse Attention Survey
  - doc_ghi789    # Flash Attention Paper
```

Folders can be nested:
```
Project: Literature Review
  └── Papers/
  │     ├── Foundational/
  │     │     ├── Attention is All You Need.pdf
  │     │     └── BERT.pdf
  │     ├── Efficiency/
  │     │     ├── Flash Attention.pdf
  │     │     └── Sparse Attention Survey.pdf
  │     └── Unread/
  └── Notes/
  │     ├── Hypothesis 1.md
  │     └── Contradictions.md
  └── Results/
        ├── Think process: paper analysis/
        │     ├── Extraction Vaswani.md
        │     └── Extraction Flash Attention.md
        └── Think process: hypothesis check/
              └── Counterarguments.md
```

### 3.3 Tagging system

Tags are freely definable and usable hierarchically:

```
Tags:
  #attention          → topic
  #efficiency         → topic
  #foundational       → category
  #hypothesis         → document type
  #contradiction      → status
  #unread             → workflow status
  #high-relevance     → rating
  #thinkProcess:tp_12      → set automatically on think-process result
  #2017               → year
```

Tags can be combined in search:
- "All papers with `#attention` and `#efficiency`"
- "All results with `#contradiction`"
- "Everything `#unread` in the project"

---

## 4. Scope-bound memory

Every scope has its own memory area. Documents belong to exactly one scope, but are visible in higher scopes.

### 4.1 Scope membership

| Scope | Typical content |
|-------|-----------------|
| **Project group** | Cross-cutting facts, global references, team knowledge |
| **Project** | Project documents, papers, reference material, configuration |
| **Session** | Chat history, temporary context of a work phase |
| **Think process** | Think-process notes, intermediate results, think-process-specific context |

### 4.2 Visibility rule

A think process sees:
1. Its own think-process memory
2. Session memory of its own session
3. Project memory of its own project
4. Project group memory of its own group

A think process does NOT see:
- Memory of other think processes (only via explicit reference)
- Memory of other sessions
- Memory of other projects
- Memory of other project groups

### 4.3 Promotion / demotion

Documents can be moved between scopes:
- **Promote:** think-process result → project memory (if it is relevant across the project)
- **Demote:** project document → think-process-specific (if it applies only to one think process)
- **Auto-promote:** certain tags trigger automatic promotion (e.g. `#project-relevant`)

---

## 5. RAG indexing

### 5.1 Basic principle

Every document is indexed into a **VectorStore** on creation/update. The VectorStore is scope-aware — queries are run against the right scope area.

### 5.2 Indexing pipeline

```
Document created/updated
  → Chunking (markdown sections, PDF pages, etc.)
  → Embedding (via langchain4j `EmbeddingModel`)
  → Store in VectorStore with scope metadata
       scope: think-process/tp_12
       session: sess_7
       project: proj_5
       group: grp_1
       tags: [attention, efficiency]
       doc_id: doc_abc123
       doc_type: note
```

### 5.3 Scope-aware RAG query

When a think process makes a RAG query:

```
Query: "What do we know about sparse attention scalability?"
Scope: think process tp_12, session sess_7, project proj_5, group grp_1

→ Search in VectorStore with filter:
    (scope = think-process/tp_12)
    OR (scope = session/sess_7)
    OR (scope = project/proj_5)
    OR (scope = group/grp_1)
  
→ Results weighted by scope proximity:
    Think-process memory: weight 1.0 (most relevant)
    Session memory:       weight 0.8
    Project memory:       weight 0.5
    Group memory:         weight 0.3
```

### 5.4 Tag filter in RAG

RAG queries can additionally be filtered by tags:

```
Query: "scalability"
Tags: [#efficiency, #benchmark]
→ Only chunks from documents that have BOTH tags
```

### 5.5 What is indexed

| Document type | Chunking strategy |
|-------------|-------------------|
| Markdown notes | Sections (## headings as separator) |
| PDFs | Pages, possibly paragraphs for text-heavy PDFs |
| Think-process results | Entire output as one chunk (usually short enough) |
| Facts | Each fact as its own chunk |
| Code snippets | Entire snippet as one chunk |
| Structured data | Key-value pairs as individual chunks |

### 5.6 VectorStore technology

| Option | Pro | Con |
|--------|-----|--------|
| **MongoDB Atlas Vector Search** | Same DB as the rest, no extra service | Less mature than specialized solutions |
| **Qdrant** | Performant, good filters, open source | Additional service |
| **pgvector (PostgreSQL)** | Proven, SQL queries | Second DB next to MongoDB |
| **Embedded (in-memory)** | Simple for v1 | Does not scale |

**Recommendation:** MongoDB Atlas Vector Search for v1 — one service, one DB, everything in. Migration to Qdrant when performance needs grow. langchain4j abstracts the VectorStore via `EmbeddingStore` anyway.

---

## 6. Memory operations

### 6.1 For the user (via client)

```
memory add "Deadline is 15 June"                → fact in the current scope
memory upload paper.pdf --tags attention,2024   → upload file with tags
memory search "Sparse Attention"                → semantic search
memory browse                                    → folder view in the current scope
memory tag doc_abc123 --add important            → add tag
memory promote doc_abc123 --to project           → promote to project level
memory list --tags hypothesis --scope engine     → filtered listing
```

### 6.2 For the brain (automatic)

```
On think-process start:
  → Load relevant memory into the think-process context
  → Prepare the RAG index for this scope

On task execution:
  → RAG query against the scope cascade
  → Result is automatically stored as a document
  → Auto-tagging based on node type (extract→#extraction, verify→#verification)

On task change:
  → Mark affected result documents as #stale
  → Re-indexing after new execution
```

### 6.3 For think processes (via tools)

Think processes have memory tools available:

```
memory_store(content, tags, scope)     → store document
memory_query(question, tags, scope)    → RAG search
memory_list(tags, scope)               → list documents
memory_read(doc_id)                    → read document
memory_tag(doc_id, tags)               → set tags
```

---

## 7. Interplay with the task tree

### 7.1 Input memory

Every task node can reference **input documents**:

```yaml
- id: extract_paper_1
  goal: "Extract key theses"
  input_docs: [doc_abc123]         # explicit reference
  input_query: "Sparse Attention"  # or RAG query
  input_tags: [#unread, #attention] # or tag filter
```

### 7.2 Output memory

Every task result is automatically stored as a document:

```yaml
id: doc_result_node_7_1
scope: think-process/tp_12
type: result
title: "Extraction: Attention is All You Need"
tags: [extraction, attention, foundational, #auto:node_7_1]
source:
  type: think_process_result
  thinkProcessId: tp_12
  node_id: node_7_1
```

### 7.3 Memory enrichment through the tree

The task tree constantly produces new knowledge:
```
extract    → new facts, summaries
analyze    → new insights, assessments
verify     → confirmations, contradictions
synthesize → aggregated documents
```

This knowledge flows automatically into think-process memory and is available for subsequent tasks via RAG. The tree builds its own knowledge.

---

## 8. Example: scientist workflow

```
Project: "Transformer Efficiency Review"

Project memory:
  ├── Papers/
  │     ├── vaswani2017.pdf         #foundational #attention
  │     ├── dao2022_flashattention.pdf  #efficiency #hardware
  │     └── kitaev2020_reformer.pdf     #efficiency #sparse
  ├── Facts/
  │     ├── "Supervisor: Prof. Müller"
  │     ├── "Deadline: 15.06.2026"
  │     └── "Focus: inference efficiency, not training"
  └── References/
        └── survey_overview.md       #meta #survey

Think process "Paper analysis" memory:
  ├── Results/
  │     ├── extraction_vaswani.md    #extraction #foundational
  │     ├── extraction_flash.md      #extraction #efficiency
  │     └── comparison_methods.md    #synthesis #comparison
  └── Notes/
        ├── "Flash Attention optimizes IO, not compute"  #insight
        └── "Reformer and Flash Attention are orthogonal"  #insight

Think process "Hypothesis check" memory:
  ├── Results/
  │     └── counterarguments.md      #verification #hypothesis
  └── Notes/
        └── "Hypothesis 1 holds under restriction X"  #finding
```

RAG query in think process "Hypothesis check":
```
"What are the hardware requirements of Flash Attention?"

→ Searches:
  1. Think process "Hypothesis check" memory (nothing relevant)
  2. Project memory → finds dao2022_flashattention.pdf chunks
  3. Also: results from think process "Paper analysis" → extraction_flash.md

→ But NOT: memory from other projects
```

Wait — there is a problem here: think process "Hypothesis check" sees the results of think process "Paper analysis" only if these were promoted to project level. Otherwise they are isolated in think-process scope.

**Solution:** think-process results tagged `#project-relevant` are automatically promoted to project scope. Or: an explicit "publish to project" action after think-process completion.

---

## 9. Open questions

1. **Automatic vs. manual promotion:** should think-process results flow automatically into project memory, or must the user do that explicitly? Automatic = less friction, but a risk of noise. Manual = cleaner, but more work.

2. **Cross-think-process visibility:** should think processes in the same project see the results of other think processes? This would soften the scope isolation, but is often useful. A possible solution: opt-in per think-process config.

3. **Versioning:** when a document is updated (e.g. after re-running a task), keep the old version? Important for traceability, but costs storage.

4. **Embedding costs:** every document is embedded. With many PDFs this can get expensive. Strategy: embed only relevant chunks? Or lazy embedding on the first query?

5. **File size limits:** large PDFs (100+ pages) have to be handled differently from short notes. Define the chunking strategy per type.

---

## 10. Conversation history compaction

The chat history grows per turn — in long sessions it eventually bursts the model context window and drives token costs. Vancetope folds older turns into an `ARCHIVED_CHAT` summary and plays this back in every subsequent prompt; the originals stay audit-readable in `chat_messages`, archived via `archivedInMemoryId`.

Two paths work orthogonally:

- **Sliding-window path** — automatically at turn start when `tokensIn / contextWindow` exceeds a threshold (`compactionSoftThreshold` / `HardThreshold` / `EmergencyThreshold`). Strength-aware selection: PINNED messages survive every level.
- **Range-recompaction path** — semantic, at the plan-completion hook. Condenses a user-confirmed time range (sub-topic completion) and writes a visible topic stitch.

Both write the same `ARCHIVED_CHAT` memory format; `markArchived` is idempotent.

`MemoryContextLoader.composeBlock(...)` re-injects the respectively active summary as a `## Earlier Conversation (compacted)` block in every prompt — without replay, compaction would be *de-facto forgetting*. Workers with `parentProcessId != null` additionally get a `## Parent Context` block; same-project workers inherit the parent summary, cross-project workers only the parent identity (confidential boundary).

The first USER message per process is automatically tagged `STRENGTH:pinned` (`ChatMessageService.maybeAutoPinOriginalTask`), so that the original task survives every compaction level including EMERGENCY.

**Full spec with data model, selector table, pinned convention, engine participation list and tunables**: [memory-compaction](memory-compaction.md). Range path details: [plan-mode](plan-mode.md) §15 and `planning/archive/topic-recompaction.md`.

---

*See also: [vision](vision.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [workflows](workflows.md) | [brainstorming think flow](reference/brainstorming think flow.md) | [plan-mode](plan-mode.md)*
