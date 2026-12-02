---
triggers: IMAP, mailbox, email, e-mail, mail, inbox, Mails lesen, read mail, mailing list, support queue, triage, Postfach, mark read, mark unread, flag mail, move mail, delete mail
summary: How to wire an IMAP mailbox tool — list folders, list messages, fetch bodies, and (opt-in) mark/flag/move/delete.
---
# IMAP mailbox tools

How to wire an IMAP-mailbox tool — for inbox processing, support-queue
triage, mailing-list digest building, or whatever else needs „read
recent mail" as a tool surface. Auth lives in user- or project-settings;
the LLM never sees the credentials.

## Scope of an `imap_mailbox` pack

Four read sub-tools are always emitted:

| Tool | What |
|---|---|
| `<name>__list_folders` | Folder tree of the configured mailbox. No args. |
| `<name>__list_messages` | Header summaries (subject/from/to/date/seen). Filterable: folder, limit, unread_only, since (ISO-8601). |
| `<name>__get_message` | Envelope + raw body (text/plain preferred, text/html fallback — NOT stripped). Args: `messageRef` (folder index or Message-ID), optional folder. Use when you need the original markup (link extraction, HTML parsing). |
| `<name>__preview_message` | Triage view: HTML stripped to plain text via jsoup (style/script/inline-image-CIDs gone), capped at the pack's `bodyMaxBytes` (default 64 KiB). Args: `messageRef`, optional `folder`, optional `maxBytes` override (0 = unlimited). Returns the envelope plus `body`, `bodyOriginalChars`, `bodyTruncated`, `bodyStrippedFromHtml`. |

When the pack sets `readonly: false`, four write sub-tools are added:

| Tool | What |
|---|---|
| `<name>__set_seen` | Mark read / unread. Args: `messageRef`, `seen` (bool, default true), `folder`. |
| `<name>__set_flagged` | Star / unstar. Args: `messageRef`, `flagged` (bool, default true), `folder`. |
| `<name>__move_message` | Move to another folder. Args: `messageRef`, `targetFolder` (required), `folder`. Implemented as `COPY + \Deleted + EXPUNGE` — works on every IMAP server. |
| `<name>__delete_message` | Soft-delete by default — moves to the pack's `trashFolder` (default "Trash"). `hard: true` sets `\Deleted` on the source and expunges immediately (irreversible). |

Body extraction is text-first: a multipart/alternative message yields
its `text/plain` part; HTML is the fallback. Attachments are ignored
(v1 — explicit attachment-fetch is a v2 feature once the file-blob
plumbing is settled).

For **mailbox triage** (incoming inbox, deciding "is this worth
reading"), use `preview_message` — Zoho/Gmail HTML mails routinely
carry 50–500 KiB of embedded CSS + inline-image CIDs that explode
the LLM token bill. The preview tool strips that to ~1–5 KiB of
plain text. Only fall back to `get_message` when the raw markup
actually matters (link extraction, attachment-detection by
Content-Type sniffing, etc.).

The default `readonly: true` is the safe pick — most triage/digest
flows only ever need to read. Opt into write only when the agent
should genuinely mutate the mailbox (delegated inbox processing,
auto-archiving, status-based moves).

## Per-user vs. per-project credentials

Common case: **per-project**. Project owns the shared mailbox
(support@, sales@, monitoring@). Scheduler-driven polling works
naturally — the scheduler's project-scoped context resolves the
credentials.

Per-user is fine for personal inbox tools but breaks down for
schedulers (they have no user identity) and for delegated work
(a project task delegated to another user wouldn't see the original
user's credentials).

Use the resolver-syntax prefix to choose:

```yaml
# Shared project mailbox
parameters:
  host:     "{{secret:project:imap.host}}"
  user:     "{{secret:project:imap.user}}"
  password: "{{secret:project:imap.password}}"

# Personal mailbox (chat-only, won't work in schedulers)
parameters:
  host:     "{{secret:user:imap.host}}"
  user:     "{{secret:user:imap.user}}"
  password: "{{secret:user:imap.password}}"
```

The referenced settings should be typed **`PASSWORD`** — the type for connector
credentials, which the IMAP connector resolves. `HIDDEN` only when a script or a
compose task has to resolve the same value itself; never ask for a working
`PASSWORD` setting to be re-typed. See `manual_read('vault-secrets')`.

## Minimal config

```yaml
type: imap_mailbox
description: "Sales mailbox (sales@example.com) — read recent threads."
labels: [mail, sales]
primary: false
defaultDeferred: false
parameters:
  host:          "imap.example.com"
  port:          993                 # default 993 (implicit-TLS)
  tls:           true                # default true
  user:          "{{secret:project:sales.imap.user}}"
  password:      "{{secret:project:sales.imap.password}}"
  defaultFolder: "INBOX"
  readonly:      true                # default true. Set false to enable
                                     # set_seen / set_flagged / move /
                                     # delete sub-tools.
  trashFolder:   "Trash"             # ignored when readonly=true; used
                                     # as soft-delete target otherwise.
  bodyMaxBytes:  65536               # preview_message cap. 0 = no cap.
  timeoutSeconds: 30
promptHint: |
  ## Sales mailbox
  Read-only IMAP into the sales@ inbox. Use `list_messages` with
  `unread_only: true` and `since` to find recent unprocessed threads.
  `get_message` returns the plain-text body; attachments aren't
  exposed in v1.
```

Mailbox-mutation example (auto-triage moves spam to junk):

```yaml
type: imap_mailbox
description: "Support inbox — read + auto-archive."
parameters:
  host:          "imap.example.com"
  user:          "{{secret:project:support.imap.user}}"
  password:      "{{secret:project:support.imap.password}}"
  defaultFolder: "INBOX"
  readonly:      false
  trashFolder:   "Trash"
```

## STARTTLS vs implicit-TLS

- **Implicit-TLS (port 993, default)** — TLS from the first byte.
  `tls: true`, `starttls: false`, `port: 993` (the default).
- **STARTTLS (port 143)** — plain connect, upgrade-to-TLS via the
  `STARTTLS` command. `tls: false`, `starttls: true`, `port: 143`.
  Required by some on-prem servers.
- **Plain (port 143, no TLS)** — only for localhost test mailboxes.
  `tls: false`, `starttls: false`. Never in production.

The Atlassian / Google / Outlook hosted servers all support
implicit-TLS on 993; that's the default and almost always right.

## Auth modes

Only user + password is supported (use an app password where the provider
requires one). XOAUTH2 is not supported.

## Diagnostics

Common failure modes:

| Error | Likely cause |
|---|---|
| `IMAP connect/close failed: AuthenticationFailedException` | user/password wrong, or app-password needed for an account with 2FA |
| `Folder not found: <name>` | Folder names are case-sensitive on most servers; `Sent` vs `SENT` matters |
| `IMAP operation failed: BYE` | Server rate-limit or session-timeout; reduce poll frequency |
| Empty `body` field | Multipart with attachment but no text part — current v1 limitation |

## In a workflow

A workflow calls the tools of a pack with a `tool_task`; the pack shows up in the editor's palette under its
own name, with the mail icon. Because the pack is called what you called it, a call is
`<pack>__<operation>`.

**Read new mail on a schedule.** The simplest way is the catalog trigger: in the workflow editor choose
*Add source*, pick *Mailbox (IMAP) → new-mail* and give the name of the pack. That makes a workflow and a
scheduler (every five minutes): the workflow asks the pack for unread mail (`list_messages`, default
folder), loops over the new ones and remembers their `messageId`, so a mail is handed over once even if it
stays unread. The first look only notes what is there. The body of the loop is the state `handle` — edit it.

**Mark a mail read** inside that loop with a further state:

```yaml
mark:
  type: tool_task
  tool: sales__set_seen          # only exists when the pack is set up with readonly: false
  params:
    messageRef: "${state.item.messageId}"
    seen: true
  on: { success: next }
```

**Read a mail's text** with `preview_message` (HTML stripped, short) rather than `get_message`.

**Send mail** from the same workflow with an SMTP pack: `noreply__send_message` with `to` (a list), `subject`
and `body` — see `manual_read('smtp-tools')`.

Without the trigger, build the same by hand: a scheduler that starts a workflow whose first state is a
`tool_task` on `<pack>__list_messages` (`unread_only: true`), then a `for_each_task` over
`${state.mails.messages}`.

## Recipe: scheduled polling

A scheduler-job that runs every 10 min on a project, calling
`list_messages` with `unread_only: true` + `since: <last-poll>`, then
spawning a think-process per new thread. Credentials live in
project-settings; the scheduler has the project's
ToolInvocationContext, no user-impersonation needed. See
`scheduler-jobs.md` (TBD) for the wiring.
