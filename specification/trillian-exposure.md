# Trillian Exposure — the agent door

> As of 2026-10-13, phase 2 (first door). Planning including rejected paths:
> [`../planning/archive/trillian-exposure.md`](../planning/archive/trillian-exposure.md) ·
> Heads: [`trillian-engine.md`](trillian-engine.md) §6f ·
> Threads: [`maximegalon-system.md`](maximegalon-system.md) ·
> Credentials: [`integration-tokens.md`](integration-tokens.md)

## 1. What is released

A Trillian can **expose** itself: become reachable for counterparts under its own,
tenant-unique name (`exposedName`). The release is
a document in its hub:

```
_user__<account>/_vance/trillian/exposure.yaml
```

```yaml
exposedName: colin           # public name, tenant-unique
description: >-             # what the directory shows
  Colin — delighted to be talked to.
allowedCounterparts:          # the gate: account names (R5 stays untouched)
  - wile.coyote
  - road.runner
headLimit: 3                 # 0 = nature default; can only lower
idleMinutes: 60               # 0 = server default (1 h)
doors:
  mcp: true                  # the agents MCP door
  a2a: false                 # interop adapter, later
```

**Who releases:** a human with ADMIN — tenant ADMIN, because the hub of a
Trillian is a foreign system project (permission-system R7), and
`_vance/…` requires ADMIN (R4). The Trillian itself cannot
write its release: it is never ADMIN, not even on its own hub
(service account = WRITER) — a counterpart cannot get it
to open itself further either.

Fail-closed in every form: if the document is missing, broken or the
`exposedName` is missing, the Trillian is **not** exposed. The same applies to an
**ambiguous** name: if two Trillians carry the same `exposedName`, neither
of them is exposed (WARN) — a name that silently points to the first
hit of the user list would be worse than one that points to none,
and a second account could take over a name by copying. Cache 30 s TTL plus
event invalidation (`RoutedDocumentChangedEvent`) — the door is stateless
HTTP.

`headLimit`/`idleMinutes` are **wired**, not declarative: the
head limit (`TrillianHeadService.ensureHead`) takes `min(headLimit,
nature limit)` if > 0 — the config only **lowers**; the nature limit is the
barrier against costs and thread flooding and must not be raised by a document
that anyone with write rights on the hub can change. The
idle window of the sweep (trillian-engine §6f) takes the config value in
minutes if > 0, otherwise the server default (1 h).

## 2. One protocol entry, thin shells

The **protocol entry** (`TrillianConversationService`) is the only
place that creates conversations, writes contributions and waits. The gates live
in the entry, never in the shell:

- **exposed?** — the name must resolve to an exposed Trillian.
- **door open?** — `doors.mcp`.
- **allowed?** — caller account in `allowedCounterparts`, at request time.
  Identity is always an account, never a config mapping (maximegalon §9).
- **active?** — live loop; if not: an honest "agent inactive" (no thread without
  a head, §6.7 — that the mechanics catch this anyway is their fallback,
  not the promise of the door).
- **full?** — MultiHead: head limit reached → honest "conversation
  limit reached" before the thread exists. In addition **one caller**
  holds at most as many open conversations with a Trillian as it has heads
  (MultiHead, `min(headLimit, nature limit)`) or **5** (SingleHead) — otherwise
  likewise "conversation limit reached". Counting is done via Maximegalon (open
  discussions of the caller with the Trillian), counting and creating are serialized per
  caller and Trillian. A **SingleHead** Trillian
  (adam) is reachable too: the thread lands in its inbox, its
  loop answers it via `inbox_unread` (adam §7). The contribution makes the
  self-check due immediately, the next heartbeat beat wakes the loop —
  answer after about a minute, usually still in the long poll, otherwise via
  `agent_read`.

**The gate applies on every call**, not only on opening: `agent_send` and
`agent_read` on a running conversation check exposed / door open / allowed
again (`TrillianExposureService.findByAccount` via the account of the
thread). A revocation — counterpart removed from `allowedCounterparts`, `doors.mcp:
false`, document deleted — takes effect immediately on running conversations, also on
reading, at the latest after the cache TTL.

**The gate replaces R5, it does not loosen it.** Nobody writes here into the
inbox of another account: the entry checks against the exposure config and
then creates the thread itself — on the same exceptional path that a human
with WRITE right would take. `Resource.InboxItem` and R5 remain untouched.

- **Size** — a contribution of at most 16 384 characters (like every inbox message,
  `InboxMessagePostRequest.MAX_BODY_CHARS`), a title of at most 200 (like when opening a
  discussion via REST). The door is the cheapest way into the context
  of a model and must not be the biggest.

Every refusal is an `isError` text with a **stable, greppable reason**:
`agent not exposed`, `agent inactive`, `conversation limit reached`,
`conversation not found`, `conversation archived`, `conversation full`
(message limit of the thread reached), `contribution too long`, `title too
long`.

**Refusals reveal nothing.** A rejected caller learns no more
than `agent_list` shows it: not exposed, door closed and caller not
allowed all answer `agent not exposed`; a conversation that does not exist,
that is not a conversation of this door or belongs to someone else answers
`conversation not found`. The distinction is in the log (`debug`).

**Archived = readable, not writable** (§3.11): reading survives the
archive — the counterpart can still pick up the closing contribution; every
write attempt is rejected. A new concern is a new conversation.

## 3. The door: `POST /brain/{tenant}/agents`

A **dedicated, thin MCP surface** — no "mcp" needed in the name, MCP is the
protocol, not the address. Streamable HTTP, JSON-RPC 2.0
(`initialize`, `tools/list`, `tools/call`), `GET` answers spec-compliant
`405` (no SSE stream). Every MCP-capable client (Claude Code, Cursor, pi)
docks onto `http://<brain>:<port>/brain/<tenant>/agents` with a bearer token.

**Deliberately not the big MCP server** (`POST /brain/{tenant}/mcp`): that one carries
the full server tool inventory and is too powerful to release. The door
carries a **fixed mini catalog** (`TrillianAgentsToolCatalog`) of four
extras for exactly this purpose — no real brain tools, not in the
ServerToolRegistry, reachable by no recipe and no engine:

| Tool | Purpose |
|------|-------|
| `agent_list` | Directory: the exposed agents **the caller** may talk to via this door (door open, caller allowed) — the list reveals to nobody with whom a Trillian otherwise talks. If it is empty, the answer carries a `hint` (no agent allows this account, the owner decides) — without saying whether there are rejecting agents, and without repeating the identity of the caller |
| `agent_send` | Open a conversation (`name` + `text`, optionally `title`) or contribution (`conversationId` + `text`); waits via long poll (`waitMs`, default 20 s, max 55 s) for the head's answer. Timeout ⇒ `arrived: false`, pick up later via `agent_read` |
| `agent_read` | Contributions from cursor (`after` = message id, missing or unknown = all), with long poll |
| `agent_close` | End the conversation (`conversationId`) — the explicit end for a counterpart that is done, instead of just falling silent; stays readable. Ending twice is no error |

**When a conversation ends:** when the counterpart says so — a farewell in
words (the head archives) or `agent_close` —, otherwise after idleness
(nothing owed, the head is not working and waits for no task,
nothing happened for `idleMinutes`). Telling silence apart from being done
works only via time; it is therefore measured at the head, so that
long work does not count as idleness.

**Waiting.** A waiting read is woken by the message event of the thread, an
answer of the head arrives immediately; in addition it re-reads the thread every 2 s. If the conversation ends while a read
is waiting (archive, idleness), the waiting also ends — nothing more comes; the
answer then carries `closed: true`. Every answer of `agent_send`/`agent_read`
carries `arrived` (something new came) and `closed` (the conversation has ended).
A caller (per tenant) holds at most **4**
waiting reads at the same time; above that a read answers immediately
(`arrived: false`), instead of parking another request thread. The
request thread itself is still held by the waiting (servlet, no virtual
threads) — the limit per caller is the barrier for that.

Contributions of the Trillian carry as `author` its **`exposedName`**, never the
internal service account (`_trillian-…`) — the counterpart talks to the
name, the account is the server's business. An unexpected server error
comes back as a generic `isError` text with a reference id; the details
are only in the log under this id.

The Trillian is **chosen as a call argument** — one route, not one
route per agent. The conversation is a Maximegalon thread: the
`conversationId` is the thread id, there is no second state model. The
head of the Trillian answers in the thread (head mechanics: trillian-engine §6f);
the long poll is the substitute for the missing push channel.

## 4. Auth: integration token, profile `agents`

Standard filter chain: an **integration token with profile `agents`**
(`TrillianAgentsScopeProfile`) — `requiresProject() = false` (the door is
tenant-wide, the target is chosen per call), surface exactly
`POST /agents` + `GET /agents` (the 405 probe belongs to it, so that a
transport test sees the protocol answer, not a filter reject). Fail-closed:
the token passes **only** the named routes — inbox, REST, the big MCP
answer 401. Normal ACCESS tokens run through the door in parallel.

Minting (user themselves, only with an ACCESS token):

```bash
curl -s -X POST "http://<brain>:<port>/brain/<tenant>/integration-tokens" \
  -H "Authorization: Bearer $ACCESS" -H 'Content-Type: application/json' \
  -d '{"scopeProfiles":["agents"],"label":"<name>","expiresInDays":365}'
```

**Identity ≠ client** (§3.10): the token subject **is** the counterpart —
always a real user account that has logged in (via login + mint of the
integration token). A client that represents a human (Claude Code,
Cursor) is their delegate — the thread shows the human as author.
Account minting for agent identities is **dropped**; a shared team with the
Trillian is no delivery path: `mayDecide` would make the asks of all team colleagues
decidable — the gate is the exposure config, never R5 team proximity.

## 5. Not (yet) part of phase 2

- **Account minting for `_agent-*`** — dropped: counterparts are real
  user accounts; identity mapping remains excluded (maximegalon §9).
- **A2A adapter** — phase 3, optional; `doors.a2a` is prepared.
- **OAuth login at the door** — does not exist in Vancepire; login only via token.
- **Authoring tool** — the config is a document in the hub that a
  tenant ADMIN creates via Cortex/REST. A tool with which the owner
  releases their own Trillian without tenant ADMIN is deliberately not
  built.
- **Cross-tenant** — v1 limit: the counterpart is a tenant member.
