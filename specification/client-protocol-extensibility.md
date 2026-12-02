# Vancetope — Client Protocol & Extensibility

> Defines the WebSocket protocol, how external systems connect as a client, and how Vancetope thereby becomes an open platform.
> See also: [execution-modes-trigger](execution-modes-trigger.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [mcp-tool-routing](mcp-tool-routing.md)

---

## 1. Core idea

Everything that connects to the brain is a client. The protocol is the same — no matter whether a human sits at the terminal, a cron job fires, or an external robot knocks.

This makes Vancetope an **open platform**: any system that speaks WebSocket + JSON can use Vancetope as a thinking backend.

---

## 2. Client protocol (WebSocket + JSON)

### 2.1 Connection setup

```
1. The client opens a WebSocket to wss://brain.example.com/api/ws?profile=<profile>[&name=<name>]
2. The client sends: handshake (incl. JWT)
3. The brain answers: session_created or session_resumed
4. Client and brain exchange messages
5. The client sends: disconnect (or the connection breaks)
```

### 2.1a URL query parameters

Before the handshake the client sets two connection properties via the WebSocket URL. They are known to the server **before** the first message and control behavior/routing:

| Param | Required | Values | Purpose |
|---|---|---|---|
| `profile` | no (default `web`) | open string, shape `^[a-z][a-z0-9_-]{0,31}$` | Connection profile. Selects the recipe profile block on spawns (see [recipes](recipes.md) §6a) |
| `name` | no | string, shape `^[a-zA-Z0-9_-]{1,64}$` | Client identifier for logs/UI |
| `clientContext` | no | URL-encoded JSON, `de.mhus.vance.api.ws.ClientContext` | Platform info (os/arch/shell/cwd/sandboxEnabled/timezone) — query fallback for clients that cannot set custom headers ([websocket-protocol](websocket-protocol.md) handshake; [desktop-agent-tools](desktop-agent-tools.md) §7) |

**Profile is an open string, not an enum.** The server checks only the form (lowercase, alphanumeric + `_-`, ≤ 32 characters). Identity is *not* validated — tenants can introduce their own profile names (`ci-bot`, `kiosk`, `slack-relay`, …) and create corresponding recipe profile blocks without the brain having to be changed in code. What happens with an unknown profile name is decided exclusively by the recipe resolver (cascade: exact-match block → `profiles.default` block → recipe base).

**Canonical values** (maintained as string constants in `de.mhus.vance.api.ws.Profiles`; recipes can use them as profile block keys):

| Value | Meaning |
|---|---|
| `foot` | Terminal client (`vance-foot`) — brings shell + filesystem tools + client-side `agent.md` |
| `desktop` | Facelift desktop app (Electron) — web UI surface with local capabilities: `client_file_*`/`client_exec_*` only with the Electron bridge + local approval ([desktop-agent-tools](desktop-agent-tools.md)) |
| `web` | Browser UI (`@vance/vance-face`) — no local tools, no client manual. **Wire default** if `?profile=` is missing |
| `mobile` | Mobile app (planned) — restricted tool set, shorter sessions |
| `daemon` | Reserved name for `vance-foot -d` headless mode (planned). Currently *no* special behavior — connect runs through like any other string, falls back to the default for lack of a recipe block |
| `default` | Pseudo profile — used by the recipe resolver as the catch-all key in `profiles.default`, never sent by the client |

**Daemon — planned, not implemented:** when daemon mode comes, `vance-foot -d` (Spring Boot without JLine/REPL) takes over the login like any other foot connect, but after the connect hangs as a pure tool provider in a `DaemonRegistry`. Brain tools with `tool_type: daemon` and a matching `daemon_name` route calls there. Until then the token `daemon` has no special effect in the server — it is reserved in the spec text, not in the code.

Open spec points for the daemon iteration: conflict resolution on a duplicate `name`, tool manifest dynamically at connect vs. statically in the brain tool entry, lifecycle on JWT refresh failure, `chat-process` spawn suppression on daemon connects.

**Profile binding of the session:** when creating a session the brain writes the profile of the connection firmly into `SessionDocument.profile` and into every spawned process as `connectionProfile`. The session is thereby **bindingly bound to this profile** — a later resume attempt with a different profile is rejected with `409 Profile Mismatch` (see `websocket-protocol.md` §5.1). Reason: tools/manuals/prompt defaults were resolved at spawn via the recipe profile block; a cross-profile resume would offer the new client incompatible tools. `session-list` delivers the profile in `SessionSummary.profile`, so that pickers can hide mismatched sessions or mark them as unselectable. Auto-resume in `session-bootstrap` (without an explicit `sessionId`) filters automatically on the server side to the current profile.

**Relation to `client.type` in the handshake** (§2.2): the two fields are **orthogonal**.
- `profile` (URL param) → behavior routing: which tools/manuals/recipe defaults apply
- `client.type` (handshake JSON) → identity tag: what *is* this client (`cli`, `slack-bot`, `cron-job`, `external` …) — for logs, service account selection, audit

Examples: an `external` robot client can choose `profile=web` (not bring client tools). A `cli` can theoretically set `profile=web` if it deliberately wants to forgo its local tools. Consistency between the two is the client's responsibility, not enforced.

### 2.2 Handshake

```json
// Client → brain
{
  "type": "handshake",
  "client": {
    "type": "cli",                    // cli | desktop | mobile | web | cron | webhook
                                      // | brain_linker | external | robot
    "name": "Wile's CLI",             // human-readable name
    "version": "1.2.0",
    "is_human": true,
    "capabilities": {
      "chat": true,                   // can display chat messages
      "approval": true,               // can answer approval requests
      "streaming": true,              // can display streamed results
      "notifications": true           // can receive notifications
    },
    "tools": [                        // empty list = no local tools
      {
        "name": "shell_execute",
        "type": "native",
        "description": "Execute shell commands locally"
      },
      {
        "name": "obsidian_read_note",
        "type": "mcp",
        "mcp_server": "obsidian-mcp-tools",
        "description": "Read notes from local Obsidian vault"
      }
    ]
  },
  "auth": {
    "token": "jwt_abc123..."         // auth token
  },
  "session": {
    "resume": "sess_abc123"          // optional: resume an existing session
    // or: "project_id": "proj_5"    // new session in this project
  }
}
```

```json
// Brain → client
{
  "type": "session_created",          // or "session_resumed"
  "session_id": "sess_abc123",
  "project": {
    "id": "proj_5",
    "name": "Literature Review"
  },
  "active_think_processes": [
    {
      "id": "tp_12",
      "title": "Flash Attention analysis",
      "status": "paused",
      "pending_tasks": 3
    }
  ],
  "server_tools": ["web_search", "jira_create_issue", "gmail_send"]
}
```

### 2.3 Message types

#### Client → brain

| Type | Purpose | Payload |
|------|-------|---------|
| `process-start` | Start a new think process | `{ goal, workflow_id?, input? }` |
| `process-continue` | Execute the next task | `{ thinkProcessId }` |
| `process-pause` | Pause the think process | `{ thinkProcessId }` |
| `process-stop` | End the think process | `{ thinkProcessId }` |
| `process-steer` | Give a running think process new info | `{ thinkProcessId, message }` |
| `task-list` | Query the projected task list | `{ thinkProcessId }` |
| `task-move` | Reprioritize a task | `{ task_id, before_task_id }` |
| `task-cancel` | Cancel a task | `{ task_id }` |
| `task-rerun` | Run a task again | `{ task_id }` |
| `task-approve` | Approve a task result | `{ task_id, approved: true/false }` |
| `memory-add` | Add an entity | `{ type, title, content, tags }` |
| `memory-search` | RAG search | `{ query, scope?, tags? }` |
| `memory-link` | Create a relation | `{ source_id, target_id, type }` |
| `tool-result` | Result of a client tool call | `{ request_id, result }` |
| `chat` | Chat message to the brain | `{ message }` |
| `disconnect` | Disconnect cleanly | `{}` |

#### Brain → client

| Type | Purpose | Payload |
|------|-------|---------|
| `process-status` | Think-process status changed | `{ thinkProcessId, status, current_task? }` |
| `task-update` | Task status changed | `{ task_id, status, result? }` |
| `task-list` | Answer to task-list | `{ thinkProcessId, tasks: [...] }` |
| `tool-request` | The brain needs a client tool | `{ request_id, tool_name, args }` |
| `approval-request` | The brain needs approval | `{ task_id, result_preview }` |
| `stream-chunk` | LLM output streaming | `{ thinkProcessId, task_id, chunk }` |
| `stream-end` | Streaming done | `{ thinkProcessId, task_id }` |
| `notification` | Notification | `{ level, message, context? }` |
| `chat` | The brain answers in chat | `{ message }` |
| `memory-result` | Answer to memory-search | `{ results: [...] }` |
| `error` | Error | `{ code, message, context? }` |

---

## 3. External / robot clients

### 3.1 What is a robot client?

Any external system that connects as a client and interacts with the brain automatically:

| Robot type | Example | What it does |
|----------|---------|-----------|
| **CI/CD step** | GitHub Actions, Jenkins | After deploy: starts an architecture review think process |
| **n8n / Zapier node** | n8n workflow | On event: triggers a Vancetope workflow, waits for the result |
| **External coding agent** | IDE or CLI coding assistant with a Vancetope tool | Uses Vancetope as a deep-think backend for complex questions |
| **Another Vancetope system** | Vancetope instance B | Cross-system knowledge exchange |
| **Custom script** | Python/Node.js script | Batch import of documents, result export |
| **Monitoring bot** | Alerting system | On anomaly: starts an analysis think process |
| **Slack bot** | Slack app | User writes in Slack, the bot delegates to Vancetope |

### 3.2 Handshake of a robot client

```json
{
  "type": "handshake",
  "client": {
    "type": "external",
    "name": "GitHub Actions CI Bot",
    "version": "1.0.0",
    "is_human": false,
    "capabilities": {
      "chat": false,
      "approval": false,              // the robot cannot approve
      "streaming": false,
      "notifications": false
    },
    "tools": [
      {
        "name": "github_api",
        "type": "native",
        "description": "Access GitHub API for repo operations"
      }
    ]
  },
  "auth": {
    "token": "service_token_xyz..."   // service account token
  },
  "session": {
    "project_id": "proj_vance_dev"
  }
}
```

### 3.3 Typical robot flow

```
The robot connects
  → Handshake: type=external, is_human=false, tools=[...]
  → A session is created

The robot starts a workflow:
  → { type: "process-start", goal: "Review Architecture after deploy v2.3.1",
      workflow_id: "wf_architecture_review",
      input: { commit_sha: "abc123", changed_files: [...] } }

The brain works:
  → The brain plans the tree, executes tasks
  → Needs a tool? → If a robot tool: tool-request to the robot
  → Needs approval? → The task is blocked (the robot cannot approve)
     → Notification to the human user

The robot waits for the result:
  → Receives: process-status, task-update, stream-chunk
  → When the think process is done: reads the result

The robot disconnects:
  → The session closes
  → If the think process is still running: the brain continues autonomously
```

### 3.4 A robot client that brings tools

The special thing: a robot client can announce **tools of its own**. Example: a CI/CD bot brings `github_api`, `docker_inspect`, `kubectl_get`. The brain can use these tools in its tasks — as long as the robot is connected.

```
The CI bot connects with tools: [github_api, docker_inspect]
  → Brain: "Ah, I can now query GitHub and Docker"
  → Think-process task: "Check whether the new container starts healthy"
  → The brain sends: tool-request { tool: "docker_inspect", args: { container: "app-v2.3.1" } }
  → The CI bot executes locally, sends the result back
  → The brain uses the result for the next thinking step
```

---

## 4. Vancetope as a backend for other AI systems

### 4.1 External coding agent as a client

An IDE or CLI coding agent can embed Vancetope as a deep-think tool:

```
User in the coding agent: "Analyze the architecture of this repo thoroughly"
The agent:
  → Connects as a client to the Vancetope brain
  → Starts a think process: "Architecture review for repo X"
  → Brings tools: [shell_execute, read_file, git_log]
  → The brain plans the tree, uses the agent's local tools
  → The result flows back into the agent conversation
```

### 4.2 MCP server mode

Alternatively: Vancetope exposes itself as an **MCP server**. Then any MCP-capable system (desktop chats, IDE extensions, coding agents) can use Vancetope as a tool without implementing the client protocol.

```
MCP tool: vance_start_engine
  Input: { goal: "...", project_id: "..." }
  Output: { thinkProcessId: "tp_42", status: "running" }

MCP tool: vance_get_result
  Input: { thinkProcessId: "tp_42" }
  Output: { status: "done", result: "..." }

MCP tool: vance_search_knowledge
  Input: { query: "...", project_id: "..." }
  Output: { results: [...] }
```

This is simpler than a full client — but without session, without tools, without streaming. Good for quick queries, not for interactive work.

### 4.3 Dual mode

Vancetope can offer both at the same time:

```
Vancetope Brain
  ├── WebSocket API (full client protocol, sessions, tools, streaming)
  │     ├── CLI client
  │     ├── Desktop client
  │     ├── Mobile client
  │     ├── Web UI (optional)
  │     ├── Cron / webhook / linker
  │     └── External robot clients
  │
  └── MCP server (simple tool calls, stateless)
        ├── Desktop chat apps
        ├── IDE extensions
        ├── Coding agents
        └── Other MCP-capable systems
```

---

## 5. Authentication for external clients

| Client type | Auth method |
|-----------|-------------|
| Human clients | OAuth2 / JWT (user login) |
| Cron / linker | Internal service token (no external auth) |
| Webhook | Shared secret in the header |
| External robot clients | Service account + API key or OAuth2 client credentials |
| MCP server | API key in the MCP config |

### Service accounts

For robot clients there are service accounts:

```yaml
service_account:
  id: sa_github_ci
  tenant_id: tenant_acme
  name: "GitHub CI Bot"
  permissions:
    - project: proj_vance_dev
      role: editor                 # can start and edit think processes
    - project: proj_research
      role: viewer                 # can only read
  api_key: "vance_sk_..."         # encrypted
  created_by: user_mike
  created_at: 2026-04-23
```

---

## 6. Client SDK variants

The TypeScript client SDK is for human clients (CLI, desktop, mobile). For robot clients there are lightweight variants:

| Variant | Language | For |
|----------|---------|-----|
| `@vance/sdk` | TypeScript | CLI, desktop, mobile, web |
| `@vance/sdk-lite` | TypeScript | Node.js bots, n8n custom nodes |
| `vance-sdk-python` | Python | Python scripts, Jupyter notebooks, ML pipelines |
| `vance-sdk-java` | Java | JVM-based systems, Spring integrations |
| REST documentation | Any language | For everything else — raw WebSocket + JSON |

The lite SDKs wrap only the WebSocket protocol and the message types. No UI components, no local tool registry.

---

## 7. Examples

### n8n node

```javascript
// n8n custom node: Vancetope deep think
const ws = new VanceLiteClient({
  url: 'wss://brain.example.com/api/ws',
  apiKey: 'vance_sk_...',
  clientType: 'external',
  clientName: 'n8n Workflow: Weekly Report'
});

await ws.connect({ projectId: 'proj_5' });

const process = await ws.startThinkProcess({
  goal: 'Create a weekly report from the data of the last week',
  workflowId: 'wf_weekly_report',
  input: { data: inputData }
});

// wait for the result (polling or event)
const result = await ws.waitForThinkProcess(process.id, { timeout: 300000 });

await ws.disconnect();
return result;
```

### Python script (scientist)

```python
# Batch import of papers into a Vancetope project
from vance_sdk import VanceClient

client = VanceClient(
    url='wss://brain.example.com/api/ws',
    api_key='vance_sk_...',
    client_type='external',
    client_name='Paper Import Script'
)

client.connect(project_id='proj_literature_review')

for pdf_path in glob('papers/*.pdf'):
    client.memory_add(
        type='document',
        subtype='paper',
        title=extract_title(pdf_path),
        file=pdf_path,
        tags=['imported', 'unread', '2026']
    )

# Start an analysis think process for the new papers
client.start_engine(
    goal='Analyze the newly imported papers',
    workflow_id='wf_paper_analysis'
)

client.disconnect()
```

### GitHub Actions

```yaml
# .github/workflows/architecture-review.yml
name: Architecture Review
on:
  push:
    branches: [main]
    paths: ['src/main/**']

jobs:
  review:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4

      - name: Trigger Vancetope Architecture Review
        uses: vance-ai/github-action@v1
        with:
          brain_url: ${{ secrets.VANCE_URL }}
          api_key: ${{ secrets.VANCE_API_KEY }}
          project_id: proj_vance_dev
          workflow_id: wf_architecture_review
          input: |
            commit_sha: ${{ github.sha }}
            changed_files: ${{ steps.changed.outputs.files }}
          wait_for_result: true
          timeout: 600
```

---

## 8. Implementation phases

| Phase | What |
|-------|-----|
| **v1 (phase 4)** | Define the WebSocket protocol, human clients |
| **v1 (phase 5)** | TypeScript client SDK |
| **v2 (phase 10)** | Lite SDK, service accounts, external client auth |
| **v2** | MCP server mode |
| **v3** | Python SDK, GitHub Action, n8n node |
| **v3** | Robot client documentation + examples |

---

## 9. Summary

> **Vancetope is an open platform.**
>
> Everything that speaks WebSocket + JSON is a valid client.
> Human clients bring UIs and local tools.
> Robot clients bring automation and external tools.
> MCP server mode gives lightweight access without WebSocket.
>
> That makes Vancetope the thinking backend for arbitrary systems.

---

*See also: [execution-modes-trigger](execution-modes-trigger.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [mcp-tool-routing](mcp-tool-routing.md) | [integrations-external-systems](integrations-external-systems.md)*
