# Vancetope — Knowledge Graph & Insights

> How Vancetope not only stores knowledge, but maps relations and prospectively actively finds connections.
> Designed to be extensible: v1 simple, later phases increasingly intelligent.
> See also: [memory-knowledge-management](memory-knowledge-management.md) | [vision](vision.md) | [architecture-scopes-clients](architecture-scopes-clients.md)

---

## 1. Design principle: extensible from the start

The data model is built from day 1 so that it can carry a complete knowledge graph. But the features are activated in stages:

| Phase | What | Brain intelligence |
|-------|-----|-------------------|
| **v1** | Documents + simple relations | None — users and think processes set relations manually |
| **v2** | Typed relations, insights as an entity type | Think-process tasks can produce relations as output |
| **v3** | Brain linker background process | The brain actively looks for contradictions, supports, gaps |
| **v4** | Complete knowledge graph with confidence | Automatic synthesis, gap detection, graph queries |

That means: v1 needs no AI-supported graph analysis. But the collections, fields and indexes are already there.

---

## 2. Data model (complete from the start)

### 2.1 Entities

Everything in the knowledge system is an entity. In MongoDB a collection `entities`:

```yaml
id: ent_abc123
tenant_id: tenant_1              # v2+, but the field exists from v1
scope:
  group_id: grp_1                # optional
  project_id: proj_5
  thinkProcessId: tp_12              # optional — null = project scope
  node_id: node_7_1              # optional — null = think-process scope

type: document                   # enum, see below
subtype: paper                   # free, type-specific

title: "Attention is All You Need"
content: "..."                   # text content, summary, or null for files
file_ref: "files/proj_5/vaswani2017.pdf"  # optional — path to the binary

tags: [attention, transformer, foundational, 2017]
metadata:                        # freely structured, type-specific
  author: "Vaswani et al."
  year: 2017
  relevance: high

status: active                   # active | stale | superseded | archived
confidence: null                 # 0.0-1.0, only for insights/claims (v2+)

source:                          # origin
  type: user_upload              # user_upload | user_manual | think_process_result | tool_output | brain_linker
  thinkProcessId: null
  node_id: null

created_at: 2026-04-23T10:00:00
updated_at: 2026-04-23T14:30:00
created_by: user                 # user | engine | brain_linker
```

### 2.2 Entity types

In the enum from the start, even if v1 does not actively use all of them:

| Type | v1 | Description |
|-----|-----|-------------|
| `document` | active | File, PDF, upload |
| `note` | active | Free-text note |
| `result` | active | Think-process task result |
| `fact` | active | Single fact ("Deadline is 15.06.") |
| `folder` | active | Organization container with `children` |
| `claim` | **field there, UI v2** | Assertion from a source |
| `insight` | **field there, UI v2** | Distilled insight |
| `hypothesis` | **field there, UI v2** | Assumption to be checked |
| `question` | **field there, UI v2** | Open question |
| `entity` | **field there, UI v2** | Concept, person, method, system |

### 2.3 Relations

A collection of its own `relations`:

```yaml
id: rel_001
type: cites                      # enum, see below
source_id: ent_abc123            # entity that has the relation
target_id: ent_def456            # entity it points to
direction: directed              # directed | bidirectional

scope:
  project_id: proj_5
  thinkProcessId: tp_12              # optional

confidence: null                 # 0.0-1.0 (v3+)
evidence: null                   # free text: why this relation (v3+)

tags: []
metadata: {}

source:                          # who created the relation
  type: user_manual              # user_manual | think_process_result | brain_linker
  thinkProcessId: null
  node_id: null

created_at: 2026-04-23T14:00:00
created_by: user                 # user | engine | brain_linker
```

### 2.4 Relation types

All defined in the enum from the start. v1 uses only the simple ones:

#### Content relations

| Relation | v1 | Description |
|----------|-----|-------------|
| `relates_to` | active | Generic connection ("has something to do with each other") |
| `supports` | **enum there, v2** | A supports B |
| `contradicts` | **enum there, v2** | A contradicts B |
| `extends` | **enum there, v2** | A extends B |
| `refines` | **enum there, v2** | A refines B |
| `depends_on` | **enum there, v2** | A presupposes B |
| `answers` | **enum there, v2** | A answers B |
| `raises` | **enum there, v2** | A raises question B |
| `compares_to` | **enum there, v2** | A is compared with B |

#### Provenance relations

| Relation | v1 | Description |
|----------|-----|-------------|
| `extracted_from` | active | A was extracted from B |
| `derived_from` | active | A was derived from B |
| `produced_by` | active | A was produced by think process B |
| `cites` | active | A cites B |
| `input_for` | active | A was input for task B |

#### Temporal relations

| Relation | v1 | Description |
|----------|-----|-------------|
| `version_of` | active | A is a new version of B |
| `supersedes` | **enum there, v2** | A replaces B |
| `invalidated_by` | **enum there, v2** | A became invalid through B |

---

## 3. What v1 can do concretely

### 3.1 Setting simple relations manually

Users and think processes can create relations:

```
# User in the client
memory link vaswani2017.pdf --relates-to flash_attention.pdf
memory link extraction_result --extracted-from vaswani2017.pdf
memory link note_hypothesis --cites paper_x paper_y

# Think-process task output
An extract node automatically produces:
  result_doc --extracted_from-- input_doc
  result_doc --produced_by-- engine/node
```

### 3.2 Automatic provenance relations

On task execution the brain automatically sets:

| Event | Relation | Automatic |
|-------|----------|------------|
| Task gets an input document | `input_for` | Yes |
| Task produces a result | `produced_by` + `derived_from` | Yes |
| Task explicitly references a document | `extracted_from` or `cites` | Yes |
| User uploads a new version | `version_of` | Yes (if same title/tag) |

### 3.3 Simple graph queries

```
# Find everything connected to a document
GET /api/entities/{id}/relations

# Find all results that come from a certain paper
GET /api/entities?related_to={id}&relation=extracted_from

# Find all documents without relations (orphans)
GET /api/entities?orphans=true&scope=project/proj_5
```

### 3.4 Simple visualization

Desktop/web client shows:
- Document detail view with a "Related" section
- Simple connection lines between documents
- No force-graph visualization in v1 — only lists

---

## 4. What v2 adds: typed relations + insights

### 4.1 Think-process tasks produce typed relations

An `analyze` node can now deliver as output not only text, but also relations:

```yaml
- id: analyze_comparison
  goal: "Compare Flash Attention with Reformer"
  output_types: [result, relations]
  # LLM output is parsed:
  #   → result stored as a document
  #   → relations such as "Flash supports Hypothesis X" are extracted
```

### 4.2 Insights and claims as entity types

Users and think processes can now explicitly create insights and claims:

```
memory insight "Flash Attention optimizes IO, not compute" \
  --derived-from extraction_flash.md roofline_analysis.md \
  --supports hypothesis_sparse_orthogonal
```

### 4.3 Confidence values

Relations and insights get confidence scores:
- Manual: the user sets confidence
- Think-process-based: a verify node assesses confidence
- Later (v3): the brain linker computes from the amount of evidence

### 4.4 Richer visualization

- Graph view per project (D3 force graph)
- Color coding by entity type and relation type
- Filter by confidence, scope, tags

---

## 5. What v3 adds: brain linker

### 5.1 Background process

A brain task of its own that runs periodically or event-triggered:

```yaml
# Brain linker as a special think-process kind
think_engine: brain_linker
trigger:
  - on: new_entity              # new document/result
  - on: cron                    # periodic
    schedule: "*/30 * * * *"    # every 30 min
  - on: user_request            # "Find connections"
scope: project
```

### 5.2 Linker strategies (individually activatable)

| Strategy | What it does | LLM costs |
|-----------|-------------|------------|
| **Contradiction scan** | Check new claims against existing ones | Medium |
| **Support scan** | Check new evidence against hypotheses | Medium |
| **Orphan linking** | Connect unconnected entities | Low (embedding prefilter) |
| **Synthesis suggestion** | N claims on the same topic → suggest an insight | High |
| **Gap detection** | Hypotheses without evidence, unanswered questions | Low |

Each strategy can be switched on/off individually and has its own token budget.

### 5.3 Prefilter via embeddings

Before the LLM is asked, the brain filters by cosine similarity:

```
New claim C
  → Compute the embedding of C
  → Find the top-20 most similar existing claims/insights
  → Present only these 20 to the LLM: "Does C contradict any of them?"
  → Saves ~95% of the LLM calls
```

---

## 6. What v4 adds: complete knowledge graph

- Graph traversal queries: "Show the path from paper A to hypothesis Z"
- Automatic confidence computation from the evidence network
- Cross-project links at group level
- Timeline view: how an insight has developed
- Export as a knowledge base (JSON-LD, RDF, or simply markdown)
- Possibly migration from MongoDB adjacency lists to Neo4j if necessary

---

## 7. MongoDB schema (v1-ready, v4-capable)

### Collection: `entities`

```javascript
{
  _id: ObjectId,
  tenant_id: String,              // v2+, index
  scope: {
    group_id: String,             // optional, index
    project_id: String,           // index
    thinkProcessId: String,            // optional, index
    node_id: String               // optional
  },
  type: String,                   // index, enum
  subtype: String,                // optional
  title: String,                  // text index for search
  content: String,                // optional, for RAG chunking
  file_ref: String,               // optional, path to the binary
  tags: [String],                 // index (multikey)
  metadata: Object,               // freely structured
  status: String,                 // index, enum
  confidence: Number,             // optional, 0.0-1.0
  source: {
    type: String,                 // enum
    thinkProcessId: String,
    node_id: String
  },
  children: [ObjectId],           // for type=folder
  created_at: Date,               // index
  updated_at: Date,
  created_by: String              // user | engine | brain_linker
}

// Indexes:
// { "scope.project_id": 1, "type": 1 }
// { "scope.thinkProcessId": 1 }
// { "tags": 1 }
// { "status": 1 }
// { "title": "text", "content": "text" }  // full-text search
```

### Collection: `relations`

```javascript
{
  _id: ObjectId,
  tenant_id: String,
  type: String,                   // index, enum
  source_id: ObjectId,            // index, ref → entities
  target_id: ObjectId,            // index, ref → entities
  direction: String,              // directed | bidirectional
  scope: {
    project_id: String,           // index
    thinkProcessId: String             // optional
  },
  confidence: Number,             // optional, 0.0-1.0
  evidence: String,               // optional, free text
  tags: [String],
  metadata: Object,
  source: {
    type: String,                 // user_manual | think_process_result | brain_linker
    thinkProcessId: String,
    node_id: String
  },
  created_at: Date,
  created_by: String
}

// Indexes:
// { "source_id": 1, "type": 1 }
// { "target_id": 1, "type": 1 }
// { "scope.project_id": 1 }
// Compound for graph traversal:
// { "source_id": 1, "target_id": 1 }
```

### Collection: `entity_embeddings`

```javascript
{
  _id: ObjectId,
  entity_id: ObjectId,            // ref → entities
  chunk_index: Number,            // 0-based, for multi-chunk documents
  chunk_text: String,             // the embedded text
  embedding: [Number],            // vector (1536-dim or similar)
  scope: {
    project_id: String,           // for scope filter in RAG
    thinkProcessId: String
  },
  created_at: Date
}

// Vector index (MongoDB Atlas):
// { "embedding": "vectorSearch" }
// Filter index:
// { "scope.project_id": 1 }
```

---

## 8. API (v1)

### Entities

```
POST   /api/entities                       → create entity
GET    /api/entities?scope=...&type=...&tags=...  → list filtered
GET    /api/entities/{id}                  → read entity
PUT    /api/entities/{id}                  → update entity
DELETE /api/entities/{id}                  → delete entity (soft: status=archived)

POST   /api/entities/{id}/upload           → upload a file to an entity
GET    /api/entities/{id}/file             → download file

POST   /api/entities/search                → RAG search
         Body: { query: "...", scope: "...", tags: [...] }
```

### Relations

```
POST   /api/relations                      → create relation
GET    /api/entities/{id}/relations         → all relations of an entity
GET    /api/relations?type=...&scope=...    → list filtered
DELETE /api/relations/{id}                  → delete relation
```

### Graph queries (v2+)

```
GET    /api/graph/neighbors/{id}?depth=2   → neighbors up to depth N
GET    /api/graph/path?from=...&to=...     → path between two entities
GET    /api/graph/orphans?scope=...        → unconnected entities
GET    /api/graph/contradictions?scope=... → all contradictions (v3+)
```

---

## 9. Summary of the phases

```
v1: Documents + tags + simple relations (cites, extracted_from, relates_to)
    Automatic provenance relations on task execution
    MongoDB schema is complete, UI shows "Related" lists
    RAG search scope-aware

v2: Typed relations (supports, contradicts, extends, ...)
    Insights, claims, hypotheses as entity types
    Think processes produce relations as output
    Confidence values
    Graph visualization in the client

v3: Brain linker background process
    Active contradiction and support detection
    Synthesis suggestions
    Gap detection
    Embedding prefilter for LLM costs

v4: Complete knowledge graph
    Cross-project links
    Timeline / version history
    Automatic confidence computation
    Possibly Neo4j migration
```

In every phase: the data model does NOT change. Only more fields are filled and more logic is activated.

---

*See also: [memory-knowledge-management](memory-knowledge-management.md) | [vision](vision.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [workflows](workflows.md)*
