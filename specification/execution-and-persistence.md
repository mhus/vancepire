# Vancetope — Execution & Persistence

> **State in Vancepire:** There is exactly one server process. The sections about pod ownership, session leases, forwarding between pods and pod shutdown describe Vancetope; memory types and write-through continue to apply. Projects: `specification/project-lifecycle.md`.

> How Vancetope organizes its runtime state: which data is persisted when, which pods may run which think processes, how clients access autonomous sessions.
> See also: [architecture-scopes-clients §2](architecture-scopes-clients.md) | [think-engines](think-engines.md) | [mcp-tool-routing](mcp-tool-routing.md) | [memory-knowledge-management](memory-knowledge-management.md)

---

## 1. Three memory types

Vancetope distinguishes three kinds of runtime data. They are orthogonal and live in separate MongoDB collections.

| Type | Collection | Scope | Content |
|-----|-----------|-------|--------|
| **Chat memory** | `ChatMessage` | Session | User↔assistant dialog, system prompts, tool call/result pairs that were visible in the chat |
| **Think-process memory** | `ThinkProcessMemoryEntry` | Think process | LLM conversation turns, tool calls, tool results, steering hints, intermediate results — the working memory of a think engine |
| **Task node status** | `Node` | Task | What is to be done next, results, status (`pending`/`running`/`done`/…), child relations — the structure model of the task tree |

### Distinction from knowledge memory

The three types named above are **runtime data** that arise in the course of work. That is **not** the same as the **knowledge memory** from [memory-knowledge-management](memory-knowledge-management.md) — that is about long-lived, user-curated documents with tags, folders and RAG indexing.

Direction of flow: think-process memory and task node status can be promoted into knowledge memory documents at the end of a task, but they are not the same.

### Field sketches

`ChatMessage`:
- `id`, `sessionId`, `thinkProcessId` (nullable — assignment to a think process if the message occurred during think-process work), `role` (`user`/`assistant`/`system`/`tool`), `content`, `timestamp`

`ThinkProcessMemoryEntry`:
- `id`, `thinkProcessId`, `nodeId` (nullable), `type` (`llm-turn`/`tool-call`/`tool-result`/`steer`), `content`, `timestamp`

`Node` (task tree node, internal to the think process): as in previous specs.

The concrete schema finalization happens with the first implementation.

---

## 2. Persistence principle: write-through

**Every** new chat message, **every** think-process memory entry, **every** task node status change is written to MongoDB immediately. There is no in-memory state that is only written away "on disconnect" or "on shutdown".

### Consequences

- Client disconnect is trivial — nothing has to be saved, because everything is already persistent.
- A pod crash loses at most the LLM call currently running — not the accumulated state.
- Multiple pods can read the same session state read-only in parallel (e.g. a brain web UI for monitoring).
- No "save" action in the UI, no "dirty" flags.

---

## 3. Session types

A session exists in two forms. The type is fixed **at creation** (field `sessionType: interactive | autonomous`) and is **fixed** afterwards — there is no runtime switch.

| Aspect | Interactive | Autonomous |
|--------|-------------|------------|
| **Pod binding** | on the project's **home pod** (entry pod proxies if needed) | **lease holder** via TTL lease |
| **Client tool use** | yes (shell, filesystem, git, client MCP) | no — server-side tools only |
| **Lives without a client?** | no — think processes are suspended on disconnect | yes — keeps running on the lease holder |
| **Steering by client** | via the entry pod, which proxies to the home pod | remote-controllable via any brain process (REST forward) |

### 3.1 Interactive session

- An interactive session is bound to the **home pod** of its project — the brain process that claimed the project. Identified via `ProjectDocument.homeNode` (cluster node name from the `brain_pods` registry, maintained by `ProjectService.claim` / `ProjectManagerService`); IP+port are resolved on demand via `ClusterService.resolveEndpoint(homeNode)`. The workspace and stateful tools of the project live there and cannot move to another brain process without data migration.
- The client can connect to any brain process (load balancer decision). This **entry pod** resolves the home pod via `Project.homeNode` + registry lookup and proxies the WebSocket connection there — the mechanics are specified in [engine-message-routing](engine-message-routing.md) (working WS, direct vs. tunnel mode, same-pod loopback).
- All think processes of the session run on the home pod. Tools of all location types are usable (see [mcp-tool-routing](mcp-tool-routing.md)).
- The `SessionDocument` stores the client connection ID and the brain endpoint of the current entry pod. The home pod binding of the session follows from the associated project and does not change on reconnect.

**Client disconnect** (clean or connection lost):
- Session status → `suspended`.
- All think processes of the session are set to `suspended` via the suspend cascade (the running LLM call or tool call is stopped at the next lane boundary; the think process is not `stopped` and also not user-side `paused`).
- Running task statuses are rolled back to a consistent state (the last successfully completed node result is the new anchor).
- Write-through guarantees that nothing is lost.

**Reconnect** (possibly at another entry pod):
- The client connects. The client fingerprint (`machineId`, `workingDir`) is checked against the stored value — policy see [think-engines §6](think-engines.md).
- With a matching fingerprint: the session is set to `active`, the new entry pod endpoint and `boundConnectionId` are atomically entered on the `SessionDocument`. The entry pod proxies the WS connection to the home pod. Think processes (on the home pod) go from `suspended` to `ready`.
- `ready` ≠ automatic continuation. Think processes execute the next step only on an explicit `process-resume` / `process-continue` — Wi-Fi flicker should not make a process flap back and forth.

### 3.2 Autonomous session

- Runs independently of client connections on a dedicated brain process (**lease holder**). In contrast to the home pod binding of an interactive session, this binding is TTL-based and can change.
- Ownership model: `SessionLeaseDocument` with `sessionId`, `ownerPodId`, `ownerPodIp` (brain endpoint in the format `host:port`), `leaseUntil` (TTL), `heartbeatAt`. The field names keep the `owner` prefix as a code identifier; in the spec texts we speak of the **lease holder**.
  - The lease holder renews the heartbeat at a fixed interval and extends `leaseUntil`.
  - On lease expiry (pod crash, network partition) another brain process can take over the session via atomic `findAndModify`.
  - On graceful pod shutdown: the lease holder explicitly releases the lease, think processes are set to `suspended`. Either another brain process picks the session up directly in a new lease (processes go back to `ready` there) — or the session stays suspended until a client nudges it.
- Think processes may use only tools with `location: server` (or `location: both` with server fallback). See [mcp-tool-routing](mcp-tool-routing.md). A think process that needs a `client` tool blocks with a clear error message.
- Steering by clients runs via the command routing in §4.

---

## 4. Command routing for autonomous sessions

The client connects to any brain process (the cluster load balancer decides). When the client sends a command to an autonomous session:

1. The **entry pod** reads the `SessionLeaseDocument` for the `sessionId` and finds `ownerPodIp` — the brain endpoint of the lease holder.
2. If the entry pod is itself the lease holder → process the command locally.
3. If another brain process is the lease holder → the entry pod makes an internal REST forward to `http://<ownerPodIp>/internal/session/<sessionId>/command` with the command payload (`ownerPodIp` is the `host:port` endpoint, the port is already in the field value).
4. The lease holder processes, returns the answer, the entry pod streams it to the client.

**Chosen solution: endpoint-based REST forward.** Reasons: `ownerPodIp` is persisted in the lease anyway, no pub/sub system needed, low latency, easy to debug.

### Caveats

- The internal REST endpoint is **not** exposed via ingress — a brain-to-brain call within the cluster, secured via Kubernetes NetworkPolicy.
- Brain endpoints change on pod restarts. Stale reads on the lease are caught via retry + re-lookup; the lease `ownerPodId` serves as a sanity check against the called endpoint.
- Streaming (LLM token streaming from the lease holder via the entry pod to the client): two-stage forward (lease holder ↔ entry pod via WebSocket or server-sent events, entry pod ↔ client as usual). Details with the first implementation.

A more general **remote control API** (generic remote control from outside, e.g. by other systems or other brain instances) will be specified separately later.

---

## 5. Pod shutdown behavior

**Graceful shutdown** (SIGTERM, Kubernetes pod termination with grace period):

1. Stop accepting new WebSocket connections.
2. For all **interactive sessions whose home pod is this brain process:** inform the active client (via the respective entry pod) (`session.suspended` message), all think processes to `suspended` (suspend cascade), session to `suspended`. The project claims (`ProjectDocument.homeNode`) of this brain process technically remain, but are recognized as stale and nullified at the next pod boot by `ProjectStartupReclaimer` (see [project-lifecycle.md §6.1](project-lifecycle.md)) — the working data lies on the runner and is reachable from every brain process.
3. For all interactive sessions for which this brain process is only the **entry pod** (i.e. only a connection proxy to another home pod): close only the client connection — the session itself keeps running on its home pod and takes up the connection again on reconnect via a new entry pod.
4. For all **autonomous sessions** with a lease on this brain process: think processes to `suspended`, release the lease explicitly, session status is retained. Other brain processes or the next client command can reactivate them (processes go to `ready` there).
5. The write-through principle means: no explicit flush actions needed.
6. The process terminates.

**Pod crash** (no graceful shutdown):

- Write-through has persisted everything up to the last synchronous write.
- **Interactive (entry pod crashed):** the client connection breaks. The client reconnects to another brain process, which again proxies to the home pod. From the home pod's point of view only the connection was torn — think processes go to `suspended` via the suspend cascade as soon as the connection counts as lost, and back to `ready` on reconnect.
- **Interactive (home pod crashed):** the session is unreachable until the cluster reacts. The `ProjectStartupReclaimer` of the next starting (or already running) brain process no longer sees the dead cluster node in the registry and nullifies `Project.homeNode`. With `requiresOwnerPod=true` the `ProjectWakeupTick` (see [project-lifecycle.md §6.2](project-lifecycle.md)) actively pulls the project to a live pod; otherwise the next trigger / the next client request takes over. Stale reads on `Project.homeNode` are caught by the entry pod routing cache via retry + re-lookup (`PodRoutingCache`, `brain/cluster/forward`). If the brain process is permanently dead, another pod takes over via lease; working data lies on the runner and does not go along.
- **Autonomous:** the lease expires. Another brain process can take over via atomic `findAndModify` as soon as a client or a scheduler triggers it.

---

## 6. Relation to other specs

- [architecture-scopes-clients.md §2](architecture-scopes-clients.md) — basic session model, client binding; the two session types are referenced there.
- [think-engines.md](think-engines.md) — think engine registry, think-process lifecycle and status set. The `suspended` status is triggered here by disconnect and pod shutdown; `paused` remains user pause.
- [mcp-tool-routing.md](mcp-tool-routing.md) — the existing `location` field (`server`/`client`/`both`) regulates which tools are permissible in autonomous sessions. The `offline_strategy` applies where autonomous sessions would address tools with `location: client`.
- [memory-knowledge-management.md](memory-knowledge-management.md) — knowledge memory (documents, tags, RAG) is separate from the three runtime memory types here.
- [engine-message-routing.md](engine-message-routing.md) — working WS pattern for client→engine and engine→engine, EngineMessageDocument persistence, tunnel vs. direct mode.

---

## 7. Open points

- **Internal REST endpoint for command forward**: auth between brain processes (internal JWT, service account token, mTLS?) and the exact path — open for the first implementation. The port is in the `host:port` brain endpoint, so it is no longer a separate config point.
- **Streaming across pod boundaries**: the concrete protocol for token streaming from the lease holder via the entry pod to the client — open.
- **Sharding strategy for new projects**: who decides on which brain process a newly created project finds its home (created-by-pod, lazy claim, round robin, headroom-aware)? In v1 presumably created-by-pod as a pragmatic default with later re-sharding migration. Open for the first cluster deployments.
- **Lease TTL and heartbeat interval**: set initial values (e.g. TTL 30 s, heartbeat every 10 s) empirically with the first implementation.
- **Promotion of think-process memory into knowledge memory**: trigger points (task completion, think-process completion, manual user command) and selection rules open. Part of a later knowledge memory iteration.
- **Creating an autonomous session from an interactive session**: no runtime switch, but possibly a convenience feature "start a new autonomous session with this goal" — later.
