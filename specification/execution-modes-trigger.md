# Vancetope — Execution Modes & Trigger

> Defines how think processes are triggered and how the uniform client session model works.
> Core principle: everything is a client. Everything runs in a session.
> See also: [architecture-scopes-clients](architecture-scopes-clients.md) | [mcp-tool-routing](mcp-tool-routing.md) | [workflows](workflows.md)

---

## 1. Design principle: everything is a client

There is no special path for autonomous work. Cron jobs, webhooks, the brain linker — everything connects as a client, opens a session, works, and disconnects.

The difference between the clients: **some bring tools, some do not.**

The brain always has the same code path: open session → register the client's tools → run think process → close session.

---

## 2. Client types

| Client type | Human? | Brings tools? | Session duration | Typical use |
|-----------|---------|-------------------|--------------|------------------|
| **CLI** | Yes | Yes (shell, git, FS, code analysis) | Hours | Developer works at the terminal |
| **Desktop** | Yes | Yes (FS, PDF, LaTeX, local scripts) | Hours | Scientist at the computer |
| **Mobile** | Yes | Few (camera, files) | Minutes | On the go, check status, approve |
| **Web UI** | Yes | No (but can open a session) | Minutes | Browser dashboard, review, light steering |
| **Cron** | No | No | Minutes | Time-controlled think-process continuation |
| **Webhook** | No | No | Seconds/minutes | External event triggers an action |
| **Brain linker** | No | No | Minutes | Internal knowledge-graph analysis |

### What the brain sees

For the brain every client is the same:

```yaml
session:
  id: sess_abc123
  client:
    type: cron                   # cli | desktop | mobile | web | cron | webhook | brain_linker
    is_human: false              # true for cli/desktop/mobile/web
    available_tools: []          # empty for cron/webhook/linker
  scope:
    project_id: proj_5
    thinkProcessId: tp_12
  started_at: 2026-04-24T09:00:00
```

---

## 3. Human vs. system clients

The only architectural difference:

| Aspect | Human client | System client |
|--------|-------------------|--------------|
| `is_human` | true | false |
| Chat history | Yes (persisted in session) | No |
| Approval | Inline — the user answers in the client | Async — task becomes `waiting_approval`, notification |
| Undo | Yes | No |
| Interactivity | The user can intervene at any time | Runs through until finished/blocked |
| Session duration | Open (until the user closes or timeout) | Short (one run, then close) |
| Multiple think processes | Yes (the user can switch) | No (one run = one think process/action) |

---

## 4. Web UI as a client

The web UI was previously planned as stateless/REST-only. But: if a user wants to approve a task in the browser, steer a think process, or start a workflow, that is an interactive action that needs a session.

**Solution:** the web UI can optionally open a session (WebSocket upgrade). It then behaves like a client — without local tools, but with chat and approval.

```
Web UI mode 1: dashboard (REST only, stateless)
  → Show think-process list, read results, browse memory
  → No session needed

Web UI mode 2: interactive (WebSocket, session)
  → Steer think process, approve tasks, chat with the brain
  → A session is opened, client type: "web"
  → No local tools, but full interaction
```

That means: the web UI is an **optional client**. It can work as a pure dashboard (no client) or as an interactive client (with session). The user decides as needed.

---

## 5. Trigger → client → session → execution

Every trigger produces the same flow:

```
Trigger
  │
  ├── User opens CLI/desktop/mobile
  │     → Client connects
  │     → Session is created (or resumed)
  │     → Client registers tools
  │     → User works interactively
  │     → Session stays open
  │
  ├── User opens web UI interactively
  │     → WebSocket upgrade
  │     → Session is created
  │     → No tools
  │     → User approves/steers
  │     → Session closes when the user closes the tab
  │
  ├── Cron fires
  │     → Internal system client connects
  │     → System session is created
  │     → No tools
  │     → Think-process continue or workflow start
  │     → Session closes after the run
  │
  ├── Webhook fires
  │     → Internal system client connects
  │     → System session is created
  │     → No tools
  │     → Execute the configured action
  │     → Session closes after the action
  │
  └── Brain linker scheduled
        → Internal system client connects
        → System session is created
        → No tools
        → Knowledge-graph analysis
        → Session closes after the run
```

**One code path. Always.**

---

## 6. Cron jobs

### Configuration

```yaml
cron_jobs:
  # Think-process level: "Keep working on this think process"
  - id: cron_eng12_daily
    schedule: "0 9 * * *"
    scope:
      project_id: proj_5
      thinkProcessId: tp_12
    action: process_continue
    constraints:
      max_tasks: 3
      max_tokens: 50000
      stop_on_approval: true
      stop_on_client_tool: true

  # Project level: "Start workflow regularly"
  - id: cron_weekly_review
    schedule: "0 9 * * MON"
    scope:
      project_id: proj_5
    action: run_workflow
    workflow_id: wf_weekly_review
    input:
      scope: "Last 7 days"

  # Brain linker
  - id: cron_linker_proj5
    schedule: "*/30 * * * *"
    scope:
      project_id: proj_5
    action: brain_linker
    strategies: [contradiction_scan, support_scan]
    constraints:
      max_llm_calls: 10
```

### What happens on a cron run

```
1. Scheduler fires
2. System client connects, system session is created
3. Execute the action:
   - process_continue: execute the next task(s) of the think process
   - run_workflow: instantiate and start the workflow
   - brain_linker: run the knowledge-graph analysis
4. If needed:
   - Task needs a client tool → task becomes 'blocked'
   - Task needs approval → task becomes 'waiting_approval', notification
5. Write the run log
6. Close the session
```

---

## 7. Webhooks

### Endpoint

```
POST /api/webhooks/{webhook_id}
  Headers: X-Webhook-Secret: <secret>
  Body: { ... event payload ... }
```

### Configuration

```yaml
webhooks:
  - id: wh_gdrive_new_paper
    source: google_drive
    secret: "vault://secrets/gdrive_webhook"
    action:
      type: run_workflow
      workflow_id: wf_ingest_paper
      input:
        file_url: "${event.file.url}"

  - id: wh_jira_done
    source: jira
    secret: "vault://secrets/jira_webhook"
    filter:
      event_type: issue_transitioned
      status_to: "Done"
    action:
      type: unblock_tasks
      match:
        blocked_by_external: "jira:${event.issue.key}"
```

### Flow

```
1. HTTP request comes in
2. Validate the secret
3. System client connects, system session is created
4. Execute the configured action
5. Close the session
6. Return HTTP 200
```

---

## 8. Run log

Every run (whether user or system) is logged:

```yaml
run_log:
  id: run_456
  session_id: sess_sys_789
  client_type: cron
  trigger:
    type: cron
    cron_id: cron_eng12_daily
  scope:
    project_id: proj_5
    thinkProcessId: tp_12
  started_at: 2026-04-24T09:00:00
  finished_at: 2026-04-24T09:03:42
  status: completed_partial
  tasks_executed: 3
  tasks_blocked: 1
  blocked_reasons:
    - task_id: node_7_4
      reason: "Requires client tool: read_local_file"
  tokens_used: 12450
  notifications_sent:
    - type: push
      user: user_mike
      message: "Think process 'Literature Review': 3 tasks done, 1 waiting for client"
```

Visible in the web UI dashboard and queryable via CLI: `vance runs --engine tp_12`.

---

## 9. Summary

> **Everything is a client. Everything runs in a session.**
>
> Human clients bring tools and work interactively.
> System clients bring no tools and run through.
> The web UI can do both — dashboard without a session or interactive with a session.
>
> The brain has one code path. Always. No special treatment.

---

*See also: [architecture-scopes-clients](architecture-scopes-clients.md) | [mcp-tool-routing](mcp-tool-routing.md) | [workflows](workflows.md) | [knowledge-graph](knowledge-graph.md)*
