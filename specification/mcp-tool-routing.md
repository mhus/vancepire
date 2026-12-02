# Vancetope — MCP & Tool Routing

> Defines where MCP tools live (server vs. client), how routing works, and what happens when no client is there.
> See also: [vision](vision.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [integrations-external-systems](integrations-external-systems.md)

---

## 1. The problem

A task needs a tool. Where does the tool run?

| Situation | Example | Where must it run? |
|-----------|---------|-------------------|
| Brain works autonomously, no client connected | "Create a Jira issue with the result" | **Server** — otherwise it does not work |
| User works at the desktop | "Read the file ~/papers/review.pdf" | **Client** — the file is local |
| Tool exists only on the server | "Search the web" (API key in the server) | **Server** |
| Tool exists only at the client | "Read my Obsidian vault" (local) | **Client** |
| Tool exists on both sides | "Search in Google Drive" (OAuth possible on both sides) | **Either** — but the server is more robust |

---

## 2. Two MCP runtimes

```
┌─────────────────────────────────────────────┐
│              Vancetope Brain                     │
│                                              │
│   Server MCP Client                          │
│     ├── Google Drive MCP Server              │
│     ├── Jira / Confluence MCP Server         │
│     ├── Gmail MCP Server                     │
│     ├── Slack MCP Server                     │
│     ├── Web Search Tool                      │
│     └── ... (remote-capable tools)           │
│                                              │
│   Tool Router                                │
│     → Decides: server or client?             │
│     → Fallback if the client is offline?     │
│                                              │
└──────────────┬───────────────────────────────┘
               │ WebSocket
               │ (tool request / tool result)
┌──────────────▼───────────────────────────────┐
│           Local client                        │
│                                              │
│   Client MCP Client                          │
│     ├── Obsidian MCP Server (local vault)    │
│     ├── Filesystem MCP Server                │
│     ├── Git MCP Server                       │
│     ├── IDE MCP Server                       │
│     ├── Local DB tools                       │
│     └── ... (locally bound tools)            │
│                                              │
│   Native tools (no MCP)                      │
│     ├── Shell execution                      │
│     ├── File read/write                      │
│     └── Process management                   │
│                                              │
└──────────────────────────────────────────────┘
```

### Server MCP

| Aspect | Details |
|--------|---------|
| **When** | Always available, 24/7 |
| **For** | Remote APIs, cloud services, everything that needs an API key |
| **Advantage** | Autonomous operation — the brain can create Jira issues at night |
| **Disadvantage** | No access to the user's local resources |
| **Auth** | API keys and OAuth tokens in the brain (encrypted in MongoDB) |

### Client MCP

| Aspect | Details |
|--------|---------|
| **When** | Only when a client is connected |
| **For** | Local files, local apps, local MCP servers that the user already has |
| **Advantage** | Access to everything local, the user may already have configured MCP servers |
| **Disadvantage** | Offline when the laptop is closed |
| **Auth** | Runs locally, uses the user's local credentials |

---

## 3. Tool registry

Every tool that Vancetope knows has a **location type**:

```yaml
tools:
  - name: jira_create_issue
    location: server               # server | client | both | prefer_server | prefer_client
    mcp_server: jira-mcp
    description: "Creates a Jira issue"

  - name: read_local_file
    location: client
    type: native                    # native (no MCP, directly in the client SDK)
    description: "Reads a local file"

  - name: obsidian_read_note
    location: client
    mcp_server: obsidian-mcp
    description: "Reads a note from the local Obsidian vault"

  - name: google_drive_search
    location: both                  # server and client can do this
    mcp_server: google-drive-mcp
    prefer: server                  # for 'both': which side is preferred?
    description: "Searches in Google Drive"

  - name: shell_execute
    location: client
    type: native
    description: "Runs a shell command locally"

  - name: web_search
    location: server
    type: built_in
    description: "Web search"
```

### Location types

| Type | Meaning |
|-----|----------|
| `server` | Only on the server. Always available. |
| `client` | Only on the client. Only when connected. |
| `both` | Available on both sides. `prefer` determines the default. |
| `prefer_server` | Shorthand for `both` + `prefer: server` |
| `prefer_client` | Shorthand for `both` + `prefer: client` |

---

## 4. Tool router

The brain has a **tool router** that decides on every tool call:

```
Task needs tool X
  │
  ├── Location = server?
  │     → Server executes. Done.
  │
  ├── Location = client?
  │     ├── Client connected?
  │     │     → Tool request via WebSocket to the client
  │     │     → Client executes, sends result back
  │     └── Client NOT connected?
  │           → Task is marked 'blocked'
  │           → blocked_reason: "Waiting for client for tool: read_local_file"
  │           → Brain continues with other tasks (if any)
  │           → When the client connects → task is automatically re-queued
  │
  ├── Location = both?
  │     ├── prefer = server?
  │     │     → Server executes.
  │     └── prefer = client?
  │           ├── Client connected? → Client executes.
  │           └── Client not there? → Fallback to server.
  │
  └── Tool unknown?
        → Task failed with an error
```

### Fallback strategy

This is the core: **what happens when the brain works autonomously and needs a client tool?**

This case occurs in particular in **autonomous sessions** (see [execution-and-persistence §3.2](execution-and-persistence.md)) — there, by definition, no client is there that could execute `location: client` tools. The strategies below apply there regularly; in interactive sessions only as long as the client is temporarily not connected.

| Strategy | Behavior | Configurable via |
|-----------|----------|-------------------|
| **block** | Task becomes `blocked`, waits for the client | Default for `location: client` |
| **skip** | Task is skipped, next task | Think-process setting |
| **fallback** | Uses a server alternative if available | Tool config `fallback_tool` |
| **queue** | Task goes into a "pending-client" queue | Default for autonomous operation |

```yaml
- name: read_local_file
  location: client
  offline_strategy: block          # block | skip | queue

- name: google_drive_search
  location: both
  prefer: client
  offline_strategy: fallback       # falls back to the server version
```

---

## 5. Client tool discovery

When a client connects, it announces its available tools:

```json
// Client → brain on connect
{
  "type": "client_connected",
  "session_id": "sess_123",
  "client_type": "desktop",
  "available_tools": [
    {
      "name": "obsidian_read_note",
      "type": "mcp",
      "mcp_server": "obsidian-mcp-tools"
    },
    {
      "name": "shell_execute",
      "type": "native"
    },
    {
      "name": "read_local_file",
      "type": "native"
    },
    {
      "name": "git_status",
      "type": "native"
    }
  ]
}
```

The brain merges this with its server tool registry:

```
Server tools (always there):
  jira_create_issue, gmail_send, web_search, google_drive_search, ...

+ Client tools (now available):
  obsidian_read_note, shell_execute, read_local_file, git_status, ...

= Active tool registry for this session
```

When the client disconnects, the client tools are removed from the active registry. Running tasks that need client tools become `blocked`.

---

## 6. Tool routing in the task tree

Tasks can state explicitly which tools they need:

```yaml
- id: extract_from_paper
  goal: "Extract key theses from the paper"
  tools: [read_local_file]          # needs client
  execution_target: auto             # router decides

- id: create_jira_story
  goal: "Create a Jira story from the result"
  tools: [jira_create_issue]        # server tool
  execution_target: auto

- id: analyze_code
  goal: "Analyze the code in the repo"
  tools: [shell_execute, git_status] # client tools
  execution_target: client            # explicitly client
```

`execution_target`:
- `auto` — router decides based on the tool location
- `server` — must run on the server
- `client` — must run on the client
- `any` — does not matter, take what is available

---

## 7. Typical configurations

### Scientist (desktop client)

```
Server MCP:
  - Google Scholar search
  - Gmail (send paper requests)
  - Google Drive (shared documents)

Client MCP:
  - Obsidian vault (local notes)
  - Zotero (local library)
  - LaTeX compiler (local)

Client native:
  - Filesystem (read papers)
  - PDF extraction (local)
```

### Developer (CLI client)

```
Server MCP:
  - Jira (create issues)
  - Confluence (read/write docs)
  - Slack (notifications)

Client MCP:
  - Git MCP server
  - IDE MCP server (VS Code)

Client native:
  - Shell (run commands)
  - Filesystem (read/write code)
  - Build tools (Maven, npm)
```

### Autonomous night operation (no client)

```
Only server MCP available:
  - Web search (research)
  - Google Drive (read documents)
  - Gmail (send result summary)
  - Jira (create issues)

Tasks that need client tools:
  → blocked, wait for the next client connection
```

---

## 8. Think-process tool configuration

Per think process it can be configured which tools are available:

```yaml
engine:
  id: eng_literature_review
  tools:
    server: [web_search, google_drive_search, gmail_send]
    client: [obsidian_read_note, read_local_file, zotero_search]
    auto_fallback: true    # fall back to the server alternative when the client is offline
```

This prevents a think process from having unnecessary tools (e.g. an analysis think process does not need `shell_execute`) and makes the LLM toolset more focused per think process.

---

## 9. Implementation phases

| Phase | What |
|-------|-----|
| **v1 (phase 2)** | Only server-side tools, hardcoded (web search, etc.) |
| **v1 (phase 5)** | Client native tools (shell, filesystem) via WebSocket |
| **v1.5 (phase 6)** | Server MCP client: first MCP servers in the brain |
| **v2 (phase 10)** | Client MCP: client announces local MCP servers |
| **v2 (phase 10)** | Tool router with fallback strategies |
| **v2 (phase 10)** | Tool discovery on client connect |
| **v3** | Think-process-specific tool configuration |
| **v3** | MCP server hot reload (new tools without restart) |

---

*See also: [integrations-external-systems](integrations-external-systems.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [vision](vision.md)*
