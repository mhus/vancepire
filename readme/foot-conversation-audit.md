# Conversation Audit

Live conversation logging for the Foot CLI — appends every chat message
(USER and ASSISTANT) as a JSON line to a per-session `.jsonl` file, so
the full conversation is persisted on disk as it happens.

## What it does

When enabled, every `chat-message-appended` notification that arrives
at the foot is written to:

```
.vancetope/conversations/<YYYY>-<MM>/<sessionId>.jsonl
```

Each line is a self-describing JSON object with `timestamp`, `sessionId`,
`role`, `content`, `processName`, `thinkProcessId`, `chatMessageId`, and
optional fields (`thinking`, `createdAt`, `senderUserId`,
`senderDisplayName`, `meta`).

The year-month directory is derived from the wall-clock at write time, so
a session spanning midnight lands in two files — that's intentional (keeps
directories browsable by month).

The write is open-append-close per message: the file is opened, the JSON
line is appended, the file is closed. No file handles are kept open between
messages.

## How to enable

Three config sources, precedence: `application.yaml < .vancetope/config.yaml < CLI flags`.

### 1. CLI flags (per-run override)

```bash
# Enable for this run
java -jar vance-foot.jar --audit

# Disable for this run (overrides config.yaml)
java -jar vance-foot.jar --no-audit
```

### 2. `.vancetope/config.yaml` (per-project)

Create `.vancetope/config.yaml` in the project directory:

```yaml
conversationCapture:
  enabled: true
  # dir: conversations   # default; relative to the active .vancetope dir
```

This file is the home for per-project overrides. Future sections (recipe
presets, default profile, …) will be added here.

### 3. `application.yaml` (global default)

```yaml
vance:
  conversation-capture:
    enabled: false
    # dir: conversations
```

Default is `enabled: false`.

## Custom directory

The `dir` field controls the sub-directory under the active `.vancetope`
directory. Default is `conversations`. Set to any relative path:

```yaml
conversationCapture:
  enabled: true
  dir: chat-logs
```

Files then land in `.vancetope/chat-logs/<YYYY>-<MM>/<sessionId>.jsonl`.

## Implementation

- `ConversationAuditService` — core service, open-append-close per message
- `ChatMessageAppendedHandler` — hooks into the inbound message flow
- `VanceProjectConfig` / `VanceProjectConfigStore` / `VanceProjectConfigApplier`
  — load and apply `.vancetope/config.yaml`
- `FootConfig.ConversationCapture` — config model bound to
  `vance.conversation-capture.*`

Best-effort: I/O errors are logged at WARN and swallowed — the
conversation must never break because the audit file couldn't be written.
