# Vancetope — Integrations & External Systems

> **State in Vancepire:** This is a concept paper. The Vancetope integrations for Google, Microsoft and Slack do not exist in Vancepire; what exists is MCP, tool packs, SMTP and IMAP.

> Defines what Vancetope does itself, what external tools do, and what the connection looks like.
> Core principle: Vancetope thinks, external tools manage.
> See also: [vision](vision.md) | multi-user-collaboration | [memory-knowledge-management](memory-knowledge-management.md)

---

## 1. Design principle

**Vancetope is a thinking system, not a productivity suite.**

Vancetope does not rebuild:
- No document editor (that is what Google Docs, Notion, Obsidian are for)
- No project management tool (that is what Jira, Linear, Things are for)
- No file storage (that is what Google Drive, Dropbox are for)
- No reference management (that is what Zotero, Mendeley are for)
- No chat/messaging (that is what Slack, Teams are for)

Instead: **Vancetope integrates with these tools** and uses them as data sources and action targets.

---

## 2. What Vancetope does itself vs. what stays external

| Function | Vancetope | External | Rationale |
|----------|-------|--------|-----------|
| **Thinking / planning** | Yes — core feature | — | That IS Vancetope |
| **Task trees** | Yes — think-process tasks | — | Core feature |
| **Knowledge graph** | Yes — insights, relations | — | Core feature |
| **Memory / RAG** | Yes — entities, embeddings | — | Needs scope awareness |
| **Storing documents** | References + metadata + cache | The original stays external | Vancetope is not the master for files |
| **Editing documents** | No | Google Docs, Notion, Obsidian | Vancetope can produce drafts, editing external |
| **Todo lists (manual)** | No | Things, Todoist, Jira | Vancetope has task trees, no manual todos |
| **Project management** | No | Jira, Linear | Vancetope plans thought processes, not sprints |
| **Reference management** | No | Zotero, Mendeley, BibTeX | Vancetope reads and understands papers, but does not manage a library |
| **Code management** | No | Git, GitHub | The CLI client can operate Git |
| **Communication** | Notifications only | Slack, email, Teams | Vancetope informs, does not chat |
| **Calendar** | No | Google Calendar | Possibly a trigger: "Deadline in 3 days" |

---

## 3. External document sources

### 3.1 The problem

Knowledge does not lie only in Vancetope. A scientist has:
- Papers in Zotero
- Notes in Obsidian
- Draft documents in Google Docs
- Data in local folders
- Code in git repos
- Team knowledge in Confluence
- References as BibTeX

Vancetope must be able to **read and understand** this knowledge without duplicating it.

### 3.2 Two integration patterns

#### Pattern A: import (copy in Vancetope)

```
External source → Vancetope imports → entity in memory → RAG-indexed
```

- Vancetope has a copy of the document
- Independent of the source (the source can go offline)
- Risk: the copy goes stale when the original changes
- Good for: PDFs, papers, static references

#### Pattern B: connector (live connection)

```
External source ← Vancetope reads on demand → cache + entity reference → RAG-indexed
```

- Vancetope holds only a reference + cache
- On access: fresh data from the source
- Sync strategy: periodic, on access, or webhook
- Good for: Google Drive, Confluence, git repos (living documents)

### 3.3 Connector architecture

```
┌─────────────────────────────────────────┐
│              Vancetope Brain                 │
│                                          │
│  Source registry                         │
│    ├── Connector: Google Drive           │
│    ├── Connector: Zotero                 │
│    ├── Connector: Local Filesystem       │
│    ├── Connector: Confluence             │
│    ├── Connector: Git Repository         │
│    ├── Connector: BibTeX File            │
│    └── Connector: Obsidian Vault         │
│                                          │
│  Sync think process                      │
│    ├── Periodic scan (configurable)      │
│    ├── Webhook listener (if available)   │
│    └── On-demand fetch                   │
│                                          │
│  Processing pipeline                     │
│    ├── Text extraction (PDF, DOCX, etc.) │
│    ├── Metadata extraction               │
│    ├── Chunking + embedding              │
│    └── Entity + relation creation        │
└─────────────────────────────────────────┘
```

### 3.4 Connector types

| Connector | Source | Auth | Sync | What Vancetope sees |
|-----------|--------|------|------|----------------|
| **Google Drive** | Folders/files in Drive | OAuth2 | Webhook + periodic | Documents, sheets, slides as text |
| **Zotero** | Library, collections | API key | Periodic | Papers with metadata (author, year, abstract, tags) |
| **BibTeX** | `.bib` file | File access | On change | References with metadata |
| **Local filesystem** | Folder on the machine | CLI client | On demand | Files, read via the CLI client |
| **Git repository** | Repo (local or remote) | SSH/token | On demand / hook | Code, README, issues |
| **Confluence** | Spaces, pages | OAuth2/token | Periodic | Wiki pages as text |
| **Notion** | Databases, pages | API key | Periodic | Pages, databases as structured data |
| **Obsidian vault** | Vault folder | File access | On change | Markdown notes with links and tags |
| **Slack** | Channels, threads | OAuth2 | Webhook | Messages, threads as context |
| **Jira** | Issues, epics | OAuth2/token | Webhook | Tickets with status, description, comments |
| **Web URL** | Any URL | — | On demand | Page content as text |

### 3.5 Connector in MongoDB

```yaml
id: conn_google_drive_papers
type: google_drive
tenant_id: tenant_acme
project_id: proj_5                    # or null for team/tenant-wide
config:
  folder_id: "1AbCdEfG..."
  include_patterns: ["*.pdf", "*.docx"]
  exclude_patterns: ["_archive/*"]
auth:
  type: oauth2
  token_ref: "vault://secrets/gdrive_token"  # encrypted
sync:
  strategy: periodic                  # periodic | webhook | on_demand
  interval_minutes: 60
  last_sync: 2026-04-23T14:00:00
  last_status: success
auto_tagging:
  enabled: true
  tags: [external, google-drive, papers]
auto_relations:
  enabled: true                       # automatically relations between imported docs
status: active                        # active | paused | error
```

### 3.6 What happens on sync

```
1. Connector scans the source
   → Identify new/changed files

2. For every new/changed file:
   → Extract text (PDF, DOCX, HTML, markdown)
   → Extract metadata (author, date, title)
   → Create/update an entity in memory
        type: document
        subtype: external
        source: { type: connector, connector_id: conn_google_drive_papers }
        file_ref: cache/gdrive/1AbCdEfG/paper.pdf  (local cache)
        external_ref: "https://drive.google.com/file/d/..."  (original URL)

3. RAG pipeline
   → Chunking + embedding
   → Scope-aware indexing

4. Optional: auto relations
   → Check new documents against existing ones (v2+, via brain linker)
```

---

## 4. Actions into external systems

Vancetope does not only read — it can also write into external systems:

| Action | System | Example |
|--------|--------|---------|
| **Create a document** | Google Docs, Obsidian | Create a think-process result as a draft in Google Docs |
| **Create an issue** | Jira, Linear, GitHub | Produce a ticket from a task result |
| **Send a message** | Slack, email | Notification when a think process is done |
| **Save a file** | Google Drive, local FS | Export of result documents |
| **Create a note** | Obsidian, Notion | Insight as a note in the Obsidian vault |
| **Add a reference** | Zotero, BibTeX | Add a found paper to the library |

These actions are **tools** that the brain or the client can execute:
- Remote tools (Google Docs, Jira, Slack) → the brain executes
- Local tools (Obsidian vault, local FS) → the client executes

---

## 5. Manual todo lists

### 5.1 Does Vancetope need todos of its own?

**No — but Vancetope can create and track todos in external systems.**

The difference:
- **Think-process tasks** are thinking tasks that the brain executes. Not manual.
- **Manual todos** are tasks for the human: "write email", "prepare meeting". That belongs in Things, Todoist, Jira.

What Vancetope can do:
- Derive a todo for the user from a think-process result and write it into the external system
- Read the status of external todos (via connector) and take it into account in the context of a think process
- Recognize "blockers": a think process waits for a manual todo before it can continue

### 5.2 Integration pattern

```
Think-process task "Identify next steps"
  → Result: "User must obtain paper X and contact the supervisor"
  → The brain creates:
      - Jira issue: "Obtain paper X" (via Jira connector)
      - Todoist task: "Contact supervisor" (via Todoist connector)
  → The think-process task is marked "blocked"
      blocked_by: [jira_issue_123, todoist_task_456]
  → When the external todos are done → the connector reports status
  → The think process can continue
```

---

## 6. Document editing

### 6.1 Vancetope produces, editing happens externally

Vancetope can **produce** documents (think-process output: draft of a paper, an analysis, a story). But editing happens externally:

```
Think process "Paper draft"
  → Result: markdown text of the draft
  → User says: "Export to Google Docs"
  → The brain creates a Google Doc via the connector
  → The user edits in Google Docs
  → On the next sync: Vancetope reads the current version
  → Think process "Review draft" uses the edited version as input
```

### 6.2 Round-trip pattern

```
Vancetope produces a draft → export to an external system → user edits externally
      ↑                                                    │
      └────── Connector syncs the changed version back ────┘
```

That is cleaner than building an editor of its own. Vancetope is the thinker, not the desk.

---

## 7. MCP as a universal connector

Many of the integrations named above already exist as **MCP servers**:
- Google Drive MCP
- Slack MCP
- Jira/Confluence MCP
- GitHub MCP
- Obsidian MCP

Instead of building a connector of its own for every service, Vancetope could use MCP as a universal integration protocol:

```
Vancetope Brain
  └→ MCP client
       ├── Google Drive MCP server
       ├── Slack MCP server
       ├── Jira MCP server
       ├── Obsidian MCP server
       └── Custom MCP server (for own integrations)
```

### Advantages
- Hundreds of existing MCP servers
- Standardized protocol
- Community-maintained
- A new service = install a new MCP server, no Vancetope code needed

### Disadvantages
- MCP is optimized for tool calls, not for bulk sync
- No native webhook/polling support
- A hybrid may be needed: MCP for individual actions, own connectors for sync

### Recommendation
- **MCP for actions** (create an issue, send a message, read a file)
- **Own connectors for sync** (periodic scan, webhook listener, bulk import)
- **MCP as the tool layer for think processes** (the think process has access to MCP tools: "search in Google Drive")

---

## 8. Connector architecture in the brain

```
┌──────────────────────────────────────────────┐
│                 Vancetope Brain                    │
│                                                │
│  ┌──────────────┐    ┌───────────────────┐    │
│  │ MCP client   │    │ Sync connectors   │    │
│  │              │    │                   │    │
│  │ Tool calls:  │    │ Bulk import:      │    │
│  │ - read file  │    │ - Google Drive    │    │
│  │ - create doc │    │ - Zotero          │    │
│  │ - post msg   │    │ - Confluence      │    │
│  │ - search     │    │ - Obsidian vault  │    │
│  │              │    │ - Git repo        │    │
│  │ For think processes │ │ - BibTeX          │    │
│  │ and brain    │    │                   │    │
│  └──────────────┘    │ Periodic or       │    │
│                      │ webhook-triggered │    │
│                      └──────────┬────────┘    │
│                                 ▼              │
│                    ┌────────────────────┐      │
│                    │ Processing pipeline│      │
│                    │ Text extraction    │      │
│                    │ Metadata           │      │
│                    │ Chunking+embedding │      │
│                    │ Entity+relations   │      │
│                    └────────────────────┘      │
└──────────────────────────────────────────────┘
```

---

## 9. Implementation phases

| Phase | What | When |
|-------|-----|------|
| **v1** | Manual import (upload), local filesystem via the CLI client | Phase 3 (memory) |
| **v1.5** | MCP client in the brain — think processes can use MCP tools | Phase 5 |
| **v2** | First sync connectors: Google Drive, Obsidian vault | Phase 6+ |
| **v2** | Export actions: create a document in Google Docs, Jira issue | Phase 6+ |
| **v3** | Further connectors: Zotero, Confluence, Notion, Slack, BibTeX | Phase 8+ |
| **v3** | Webhook listener for live sync | Phase 8+ |
| **v4** | External todo tracking (blocked_by external tasks) | Phase 10+ |

---

## 10. Summary

> **Vancetope thinks. External tools manage.**
>
> Vancetope builds no editors, no todo lists, no file managers.
> Instead Vancetope reads from external sources (connectors + MCP),
> thinks about it (think processes + knowledge graph),
> and writes results back into external systems (MCP + export).
>
> The cycle: external → import → think → export → external

---

*See also: [vision](vision.md) | multi-user-collaboration | [memory-knowledge-management](memory-knowledge-management.md) | [knowledge-graph](knowledge-graph.md)*
