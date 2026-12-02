# Vancetope — MCP Server

> Vancetope exposes its **own** tool inventory as an **MCP server** under
> `POST /brain/{tenant}/mcp`. An external MCP client (Claude Code, Cursor,
> any MCP host) connects, calls `tools/list` and `tools/call` and
> works in the project with it just as the internal LLM does — the same
> tools, the same permission chain. Transport is JSON-RPC 2.0 over streamable
> HTTP; auth is the existing bearer JWT.
>
> **Distinction:** this is the **server** direction. Vancetope as MCP **client**
> (Vancetope calls foreign MCP servers) is [`mcp-tool-routing.md`](mcp-tool-routing.md)
> + [`server-tools.md`](server-tools.md). Both share the JSON-RPC envelope
> code (`McpJsonRpc`).
>
> **Status:** v1 implemented. Designed for **closed test systems / internal
> networks** — not hardened for internet exposure (no API key system, no
> tool result cap; see §8). Login via OAuth (discovery from the 401,
> browser login + consent) is delivered by the OAuth server.
>
> See also: [`live-ws.md`](live-ws.md) · [`permission-system.md`](permission-system.md) · `identity-credentials.md`

> **Second door:** this spec describes the **global** surface `POST /brain/{tenant}/mcp`
> (full tool inventory, boundary = grants of the account). The regulated, project-precise
> counterpart for external agents — `POST /brain/{tenant}/mcp/{project}`, fixed `doc_*` allow list,
> `_vance/config/mcp-access.yaml`, integration token profile `mcp-project` — is a spec of its own:
> [`mcp-project-access.md`](mcp-project-access.md).

---

## 1. Purpose

An external agent should be able to **create and change** things in Vancetope —
documents, apps (workbook, canvasbook), kits, executions — without having to document the
71 SPA-oriented REST controllers individually as an agent API.

The insight: Vancetope has already built its agent API. It is called **tools**, not
REST. The internal tool interface
(`Tool`)
carries exactly the MCP schema — `name`, `description`, JSON schema `paramsSchema`,
`invoke`. An MCP server adapter therefore only has to map two things at its core:

- `tools/list` → the tool catalog listing of the project
- `tools/call` → a tool invocation

The external agent thereby gets the same surface for action as the internal LLM.
This is deliberately congruent with the Vancetope core idea: **everything is a document,
agent-controllable** — the external exposure is no new API, but a
second door into the same tool layer.

## 2. Endpoint & transport

A single endpoint, implemented in
`McpServerController`:

| Route | Method | Purpose |
|-------|---------|-------|
| `/brain/{tenant}/mcp` | `POST` | JSON-RPC 2.0 frames (see §3) |
| `/brain/{tenant}/mcp` | `GET` | `405 Method Not Allowed` — **no** server-initiated SSE stream is offered (spec-compliant) |

**Transport = MCP "streamable HTTP".** Every POST carries exactly one JSON-RPC frame
in the body and gets exactly one JSON response (`Content-Type: application/json`).
There is deliberately **no** SSE upgrade response and **no** `Mcp-Session-Id`: the
server is stateless, every POST is self-authenticating via the bearer.
Server→client notifications (e.g. `tools/list_changed`) are not part of v1 —
which is exactly why the synchronous JSON response suffices.

The query parameter `projectId` (business name of the project, not the Mongo id)
scopes the tool catalog. If it is missing, the server falls back to the tenant-wide
system project (`_tenant`,
`HomeBootstrapService.TENANT_PROJECT_NAME`).
MCP clients configure a fixed server URL — the query param on the
URL is the natural, static place for the project choice:

```
POST /brain/acme/mcp?projectId=showcase
```

## 3. JSON-RPC methods

The protocol logic lies HTTP-free in
`McpServerService`.
Four methods are implemented — the ones an MCP client needs for pure tool use:

| Method | Params | Result |
|---------|--------|--------|
| `initialize` | `{protocolVersion?, capabilities?, clientInfo?}` | `{protocolVersion, capabilities:{tools:{listChanged:false}}, serverInfo:{name:"vance-brain", version}}` |
| `notifications/initialized` | — (notification, no `id`) | HTTP `202`, no body |
| `ping` | — | `{}` |
| `tools/list` | `{}` | `{tools:[{name, description, inputSchema}, …]}` |
| `tools/call` | `{name, arguments}` | `{content:[{type:"text", text}], isError}` |

The MCP revision is `2025-03-26` (mirrors the client side in
`McpConnection`). `initialize` **echoes** the `protocolVersion` requested by the
client back, if present — the envelope is version-agnostic.

### 3.1 `tools/list`

The catalog comes from
`ServerToolService.listAll(tenant, project, ctx)`
— that is the server-managed view (built-in beans + configured cascade
`project → _tenant → built-in`). Deliberately **not**
`ToolDispatcher.resolveAll`: client-pushed foot tools (`ClientToolSource`) and
skill script tools are **not** exposed to the outside, because they require a
live WS connection with a profile.

Per tool it maps: `name` ← `name()`, `description` ← `description()`,
`inputSchema` ← `paramsSchema()`. `paramsSchema()` is already a
JSON schema `object` and is passed through 1:1; an empty or typeless schema
gets the minimal shell `{type:"object", properties:{}}`, so that strict
clients accept it.

### 3.2 `tools/call`

Invocation runs via
`ToolDispatcher.invoke(name, arguments, ctx)`
— **not** directly `tool.invoke`. The dispatcher is the trust boundary: it
enforces `permissionService.enforce(…, Action.EXECUTE)` (§7), resolves team grants,
does health/cooldown tracking and enriches error messages with
`troubleshootingHint`.

The `ToolInvocationContext`
is built per call: `tenantId` from the path/JWT, `projectId` from the
query param, `userId` from the authenticated account; `sessionId`/`processId`
are `null` (invocation outside a think process).

The flat result `Map` of the tool is serialized as JSON and packed into **one**
text content block: `{content:[{type:"text", text:<json>}], isError:false}`.

## 4. Error model

Two error channels, cleanly separated:

- **Protocol errors** → JSON-RPC `error` frame with code:
  - `-32700` parse error (body is no valid JSON; `id: null`)
  - `-32601` method unknown
  - `-32602` `tools/call` without `name`
- **Tool execution errors** (`ToolException` from a successful dispatch) →
  **no** JSON-RPC error, but a **successful** response with
  `{content:[{type:"text", text:<message>}], isError:true}`. This is
  MCP convention: the calling client LLM sees the error text and can
  react, instead of getting a protocol abort. Example: a
  `document_locked` error is passed through as `isError:true` content with the
  lock explanation.

## 5. Authentication

Auth is the **existing** bearer JWT chain — **no** new infrastructure. The
path `/brain/{tenant}/mcp` automatically passes correctly through
`BrainAccessFilter`:
the JWT requirement applies, `TokenType.ACCESS` is accepted, and the filter enforces
`pathTenant == claims.tenantId()` (tenant isolation for free). The token comes
via `Authorization: Bearer <jwt>`.

For a **non-interactive agent** (no human who logs in) the clean way is a **service account**
(username with `_` prefix, see `identity-credentials.md`)
with `loginEnabled=true` + password:

```bash
# fetch a 24h access token:
curl -X POST https://<brain>/brain/<tenant>/access/_showcase \
     -H 'Content-Type: application/json' -d '{"password":"…"}'
# → { "token": "<jwt>", "expiresAtTimestamp": …, "refreshToken": … }
```

The token lives 24h. The client carries it statically as a bearer header. A
`REFRESH` token is **rejected** by the filter as a bearer — the client cannot
refresh itself; after expiry it is minted anew. (A long-lived
API key system is v2, §8.)

**Two further ways, both narrowed to exactly this door** (profile `mcp`):

- **OAuth** (oauth-server.md): the client only enters the URL;
  the `401` names the protected-resource metadata in `WWW-Authenticate`,
  the client logs in in the browser, the human consents. Access 1 h,
  rotating refresh token.
- **Integration token** with profile `mcp` ([integration-tokens.md](integration-tokens.md)),
  long-lived and revocable.

Both additionally need an entry in `_vance/config/mcp-global-access.yaml`
of the `_tenant` project — the tenant admin decides who may hand the full
tool catalog to a foreign program (oauth-server.md §6.2).
Fail-closed: without the file no narrowed credential gets through this door. The full
login token above is unaffected by this.

## 6. Client configuration

Example for an MCP host (Claude Code / Cursor), streamable-HTTP server with
static bearer:

```json
{
  "mcpServers": {
    "vance": {
      "type": "http",
      "url": "https://<brain>/brain/<tenant>/mcp?projectId=<project>",
      "headers": { "Authorization": "Bearer <jwt>" }
    }
  }
}
```

After `initialize`, `tools/list` delivers the complete tool inventory of the project;
the agent calls `document_create`, `workbook_app_create`, `canvasbook_page_create`
etc. directly.

## 7. Authorization — where the boundary really lies

In v1 there is **no** tool allow-list filter in the MCP server. On a
closed test system the complete inventory is exposed. This is a
deliberate decision, not an omission:

**A filter that lies as a setting or tenant document would be self-defeating** —
as soon as the agent has a tool that writes settings/permissions/`_vance/` documents
(`setting_*`, `doc_write`), it can lift the lock
itself. The lock would lie within the access area of the one it is meant to lock.

The **effective** boundary lies in two places outside the tool reach of the
account:

1. **The roles of the calling account.**
   `ToolDispatcher.invoke` enforces `Action.EXECUTE` per call against the
   identity from the `ToolInvocationContext` (see
   [`permission-system.md`](permission-system.md)). If `_showcase` is only
   READER/MEMBER of a project (not ADMIN), write accesses to `_vance/…`
   (project ADMIN required) fail automatically, and no tool changes roles —
   the `role_request_*` tools only request. That is the actual filter, and
   it is tamper-proof, because the roles cannot be changed via tools of the account.
2. **An optional server config allow list** (`application.yaml`, **never** a
   tenant document), evaluated in `McpServerService`. The docking point is marked in the
   service Javadoc (`toolsList`/`toolsCall`). v2 (§8).

For test operation: `_showcase` gets the rights the showcase needs;
later simply trim the grants — no code change needed, the
enforcement chain already applies.

## 7a. Operator switches per door

The three external doors — global MCP (`/mcp`), agents (`/agents`) and project MCP
(`/mcp/{project}`) — can be locked per tenant by the operator. The switches are
settings in the `_tenant` project, in the protected `vancetope.*` namespace, so settable only via the
admin shell (anus, `force` family):

| Setting | Door |
|---|---|
| `vancetope.mcp.brain.enabled` | `/mcp` |
| `vancetope.mcp.agents.enabled` | `/agents` |
| `vancetope.mcp.project.enabled` | `/mcp/{project}` |

Open is the default; only the value `false` closes the door. A closed door answers
`403` before tokens or access configuration are evaluated. The OAuth consent refuses
grants for a closed door. The values are read with a short TTL (15 s) — the
switch is an emergency off, not a cache topic. It locks only the external access; internal
callers (web UI, foot, Trillian) do not run through these doors. The finer layer
(`mcp-access.yaml`, `mcp-global-access.yaml`, exposure) remains separate from it.

## 8. Limits (v1) & reserved (v2)

- **Only `initialize`/`tools/list`/`tools/call`/`ping`.** No MCP `resources`,
  `prompts` or `sampling` capabilities. An external agent uses Vancetope tools,
  not Vancetope resource handles.
- **No server push.** No SSE, no `notifications/tools/list_changed`. A
  client that wants to see tool changes calls `tools/list` again.
- **No API key system.** Only 24h `ACCESS` tokens (service account login) or
  out-of-band minted tokens. Long-lived API keys for service accounts are v2.
- **No tool result cap.** The internal path truncates large tool results
  (`ToolResultStorage`); the MCP path passes them to the client untruncated. For
  exposure outside a test system a cap is advisable.
- **No JSON-RPC batching.** The body must be a single JSON object
  (`McpJsonRpc.parse` accepts no top-level array).
