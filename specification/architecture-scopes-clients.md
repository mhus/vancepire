# Vancetope — Architecture: Scopes & Clients

> **State in Vancepire:** There is exactly one server process. What is written here about home pods, entry pods, lease holders and autonomous sessions on their own pods describes Vancetope.

> Defines the scope hierarchy, the client model and the session concept.
> See also: [vision](vision.md) | [workflows](workflows.md)

---

## 1. Scope hierarchy

Five levels, from the outside in. Each level has its own memory, which is inherited downwards.

| Level | Lifetime | Example | Memory content |
|-------|----------|---------|----------------|
| **Tenant** | Forever | "Wiles Vancetope" | API keys, preferences, billing (v2+) |
| **Project group** | Months/years | "Doctoral thesis", "Vancetope Dev" | Cross-cutting facts, terms, people |
| **Project** | Weeks/months | "Literature Review", "Brain Architecture" | Project context, reference documents, tool config |
| **Session** | Hours/days | "Monday morning work session" | Chat history, temporary context, undo history |
| **Think process** | Within a session | "Analyze papers on attention" | Process goal, task tree, intermediate results |

### Memory cascade (visibility downwards)

```
Tenant memory
  └→ Project group memory
       └→ Project memory
            └→ Session memory
                 └→ Think process memory
```

Each node sees its own memory plus everything above it. Sideways (between processes of the same session, between sessions, between projects) nothing is visible — exchange happens only through the shared parent level.

The internal sub-focus inside a think process (e.g. individual task-tree nodes) is managed by the think-engine implementations themselves — it is no longer a global scope level.

### Simplification for v1

- **Tenant:** ignore it, but provide a `tenantId` field everywhere
- **Project group:** optional — may stay flat in v1 (projects only)
- **Required in v1:** project → session → think process

---

## 2. Sessions

A session is a **coherent block of work** — not a WebSocket connection and not a single thought process. In v1 it is also the **owner scope** of all think processes started within it.

### Properties

| Aspect | Description |
|--------|-------------|
| **Duration** | Hours to days. "I'm working on the analysis this morning" |
| **Scope** | Belongs to a project. Owns its think processes. |
| **Client binding** | 0 or 1 local client at a time (plus a stored fingerprint, see [think-engines §6](think-engines.md)) |
| **Content** | Chat history of this work phase, its think processes, temporary notes |
| **Persistence** | In MongoDB. Survives client disconnects |
| **End** | Closed explicitly or by timeout — which also ends all associated processes |

### Session ≠ connection ≠ think process

```
Session        lives hours/days               → one working window
Think process  lives within a session         → the thought process
Connection     lives minutes                  → one WebSocket connection
```

- A session can own any number of think processes in parallel.
- In v1 every think process belongs to one session for good and does **not** move to other sessions. Re-parenting (including handing over to an autonomous session for remote control) is v2 — see [think-engines §10](think-engines.md).
- A connection is the technical link of a client to a session.

### A session has at most one local client

```
Session
  └→ 0 or 1 client (CLI / desktop / mobile) via WebSocket
```

Not several at once. This eliminates synchronization complexity. When a new client binds to a session, the old one is disconnected.

The web UI is **not a client** in the session sense. It accesses the brain API statelessly and is not bound to sessions.

### Suspend cascade

Session status and process status are coupled: when the session goes to `suspended` (client gone, but session lives on), **all** its think processes go to `suspended` with it. Reason: the processes may need client-local tools at any time (filesystem, shell, git), and these are unavailable without a client. When the session resumes, they return to `ready` — subject to the fingerprint policy (see [think-engines §6](think-engines.md)).

### Two session types: interactive vs. autonomous

Sessions exist in two forms. The type is set at creation and is fixed afterwards.

| Type | Pod binding | Client tool use | Lives without a client? |
|------|-------------|-----------------|-------------------------|
| **Interactive** | on the project's **home pod** (entry pod proxies) | yes (shell, filesystem, git, client MCP) | no — processes are suspended on disconnect |
| **Autonomous** | **lease holder** with TTL lease, remote-controllable | no (server-side tools only) | yes — keeps running on the lease holder |

Interactive sessions are the normal case for active work. They run on the home pod of their project (the brain process that claimed the project — workspace and stateful tools live there); clients connect to any brain process (entry pod), which proxies the WS connection to the home pod. Autonomous sessions are the mechanism for autonomous brain operation (vision §6) — they live on a TTL-based lease holder and are remote-controlled by clients through REST forwards. In v1 a think process starts directly in the session type in which it was created; moving between types is v2.

Every interactive session automatically gets a **session chat think process** on creation. Which think engine is used for it is read by the `SessionService` from the setting `session.defaultChatEngine`:

- Initial / development phase: `ford` (minimal, no tools — see [ford-engine](ford-engine.md)) as a walking skeleton.
- Target state: `arthur` (reactive, with tools, orchestrates worker processes — see [arthur-engine](arthur-engine.md)).

The chat process is the session's primary interaction channel. Autonomous sessions have no chat process.

Persistence details, pod ownership, lease mechanism and command routing are described in [execution-and-persistence](execution-and-persistence.md).

---

## 3. Client model

### Two categories

| | Local clients | Brain web UI |
|--|---------------|-------------|
| **Connection** | WebSocket, session-bound | REST, stateless |
| **Local tools** | Yes (filesystem, shell, git, etc.) | No |
| **Session binding** | Yes — exactly one per session | No |
| **Installation** | Yes (app/binary) | No (browser only) |
| **Purpose** | Productive work, local execution | Monitoring, review, light editing |

### Tech stack: TypeScript throughout

All clients build on a shared **TypeScript client SDK**:

```
TypeScript client SDK
  ├── WebSocket communication with the brain
  ├── Session management (connect, disconnect, resume)
  ├── Local tool registry and execution (Node.js APIs)
  ├── Receiving tasks and reporting results
  └── Streaming of brain output
```

All UIs are built on top of it:

```
Client SDK (TypeScript)
  ├── CLI (Node.js + Ink/Readline)
  ├── Desktop (Electron + React)
  ├── Mobile (React Native or PWA)
  └── Shared UI components (React)
         ├── Tree visualization (D3)
         ├── Think-process dashboard
         ├── Chat interface
         └── Memory browser
```

### Local clients in detail

#### CLI client

| Aspect | Details |
|--------|---------|
| **Audience** | Developers |
| **Runtime** | Node.js |
| **UI** | Terminal (Ink or Readline) |
| **Local tools** | Full — shell, filesystem, git, code analysis, build tools |
| **Platform** | macOS, Linux, Windows |

#### Desktop client

| Aspect | Details |
|--------|---------|
| **Audience** | Knowledge workers, scientists |
| **Runtime** | Electron (Node.js backend + Chromium frontend) |
| **UI** | React — tree visualization, dashboard, drag and drop, chat |
| **Local tools** | Full — filesystem, local scripts, PDF processing, possibly LaTeX |
| **Platform** | macOS, Linux, Windows |
| **Code sharing** | UI components shared with web UI and mobile |

#### Mobile client

| Aspect | Details |
|--------|---------|
| **Audience** | Everyone — on the go |
| **Runtime** | React Native or PWA |
| **UI** | Reduced variant of the desktop components |
| **Features** | Think-process status, task review, steering, chat, approval, notes |
| **Local tools** | Limited — no shell, no git, but camera, files, voice input |
| **Platform** | iOS, Android |

### Brain web UI

| Aspect | Details |
|--------|---------|
| **Audience** | Everyone — when no client is installed |
| **Runtime** | React SPA in the browser |
| **Connection** | REST + optionally server-sent events for live updates |
| **Features** | Dashboard, think-process overview, tree view (read/light edit), memory browser, result review |
| **Local tools** | None |
| **Session binding** | None |
| **Code sharing** | React components shared with desktop/mobile |

---

## 4. Overall architecture

```
┌──────────────────────────────────────────────────────────┐
│                 TypeScript Client SDK                      │
│   WebSocket · Session · Local Tools · Task Runner          │
├──────────┬───────────────┬───────────────────────────────┤
│ CLI      │ Desktop       │ Mobile                         │
│ Node.js  │ Electron+React│ React Native / PWA             │
│ Terminal │ Full UI       │ Reduced UI                     │
│ All      │ All local     │ Limited                        │
│ local    │ tools         │ local tools                    │
│ tools    │               │                                │
└────┬─────┴──────┬────────┴──────────┬────────────────────┘
     │            │                   │
     └────────────┼───────────────────┘
                  │ WebSocket (max 1 per session)
                  ▼
┌──────────────────────────────────────────────────────────┐
│                     Vancetope Brain                           │
│                   Java / Spring Boot                      │
│                                                           │
│  Think-Process Registry · Task Tree · Memory Manager             │
│  LLM Orchestration · Invalidation · Tool Dispatcher       │
│  Session Manager · Lane Serializer                        │
│  Autonomous operation (cron, background think processes)             │
│                                                           │
│  REST API  ◄─── Brain Web UI (React SPA, stateless)       │
│  WebSocket ◄─── Local clients (session-bound)             │
│                                                           │
├──────────────────────────────────────────────────────────┤
│  MongoDB · LLM Providers · Remote Tools                   │
└──────────────────────────────────────────────────────────┘
```

### Language split

| Component | Language | Rationale |
|-----------|----------|-----------|
| **Brain** | Java 25 / Spring Boot 4 | Experience, prototype exists, langchain4j + langgraph4j, Kubernetes-native. Binding stack: [java-cli-module-structure](java-cli-module-structure.md) §1.5 |
| **Client SDK** | TypeScript | One SDK for all clients, Node.js for local tools |
| **CLI** | TypeScript / Node.js | Use the SDK directly |
| **Desktop** | TypeScript / Electron + React | SDK + UI, full local tools via Node.js |
| **Mobile** | TypeScript / React Native or PWA | Same codebase as desktop (reduced) |
| **Web UI** | TypeScript / React | Components shared with desktop |
| **Shared UI** | React component library | Tree, dashboard, chat — build once, use everywhere |

---

## 5. Lanes

Lanes are **execution queues that guarantee serialization**.

| Lane type | Scope | Purpose |
|-----------|-------|---------|
| **Think-process lane** | 1 per think process | Prevents two lifecycle calls of the same process from running at the same time |
| **Project lane** | 1 per project | Serializes project-wide operations (memory updates, etc.) |

When a client says `continue` and the process lane is busy (the brain is working on the next task), the request is queued. No race condition, no interleaved state.

---

## 6. What a working day looks like

```
08:00  Scientist opens the desktop client (Electron)
       → Connects to the project "Literature Review"
       → Creates a new (interactive) session
       → Starts a think process (deep-think): "Papers on transformer efficiency"
       → Brain plans the task tree, scientist works through 3 tasks
       → Pauses the process

09:30  Starts a second think process: "Hypothesis: sparse attention scales better"
       → Brain plans the tree, works on the first task
       → Scientist gives feedback via steering
       → Brain integrates it, adjusts the tree

10:00  Desktop client disconnected (meeting)
       → Session goes to suspended → both processes suspended as well
       → Brain waits, no autonomous continuation (interactive session)

12:00  Checks on the phone (mobile client / PWA)
       → New fingerprint (different machineId) → resume of the desktop session refused
       → Sees the session list read-only: status of running processes, latest results
       → Can optionally open a new mobile session in the same project
       → Disconnects

14:00  Back at the desk, desktop client open again
       → Same fingerprint → resume of the original session
       → Processes go from suspended back to ready
       → Continue on process 1 → brain sends a local task
       → Desktop executes it (parse PDF), results flow into the tree

18:00  A developer colleague uses the CLI client for another project
       → Own session, own project
       → Brain sends shell tasks → CLI executes them
       → Same brain, different working contexts

20:00  Scientist checks the brain web UI in the browser at home
       → Sees the overall status of all processes (across sessions/projects)
       → Reads result summaries
       → No local execution needed, no client install
```

**Note on autonomous continuation:** The scenario above uses an interactive session — when the client is gone, the processes rest. Anyone who wants their thought process to keep running during a meeting can, in v2, move the process to an autonomous session (remote control without client dependency). This is not implemented in v1.

---

*See also: [vision](vision.md) | [workflows](workflows.md) | [brainstorming think flow](reference/brainstorming think flow.md)*
