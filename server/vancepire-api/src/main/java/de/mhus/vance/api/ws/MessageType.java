package de.mhus.vance.api.ws;

/**
 * Canonical {@code type} values for the {@link WebSocketEnvelope}.
 *
 * See {@code specification/public/websocket-protokoll.md} §6 for the catalog.
 */
public final class MessageType {

    public static final String WELCOME = "welcome";
    public static final String PING = "ping";
    public static final String PONG = "pong";
    public static final String LOGOUT = "logout";
    public static final String ERROR = "error";

    public static final String SESSION_CREATE = "session-create";
    public static final String SESSION_RESUME = "session-resume";
    public static final String SESSION_UNBIND = "session-unbind";
    public static final String SESSION_LIST = "session-list";

    /**
     * Client → brain: patch the user-facing metadata of the bound
     * session ({@code title}, {@code icon}, {@code color},
     * {@code tags}, {@code pinned}). Mirrors the REST
     * {@code PATCH /sessions/{id}/metadata} endpoint — exposed over
     * WS so that {@code foot} (WS-only) can edit metadata too.
     * Reply: {@code SessionMetadataDto} carrying the post-patch state.
     * See {@code specification/public/session-lifecycle.md} §14.2.
     */
    public static final String SESSION_METADATA_PATCH = "session-metadata-patch";

    /**
     * Server-initiated notification: the multi-user participant roster
     * for the bound session has changed. Payload is
     * {@code SessionRosterData}. Pushed to every connection in the
     * session whenever a register / unregister / bind-escalation
     * happens. See {@code planning/archive/multi-user-sessions.md} §7.
     */
    public static final String SESSION_ROSTER = "session-roster";

    /**
     * Client → brain: who is currently bound to my session? Returns
     * {@code SessionRosterData} as the reply payload — same shape as
     * the server-push frame, but on-demand instead of triggered by a
     * roster mutation. Used by the {@code /who} slash command and by
     * the foot CLI's participant lookup.
     */
    public static final String SESSION_WHO = "session-who";

    public static final String PROJECT_LIST = "project-list";
    public static final String PROJECTGROUP_LIST = "projectgroup-list";

    /**
     * Client → brain: move Eddie's spot pointer
     * ({@code ThinkProcessDocument.workingProjectId}) on the bound
     * session's chat process. Direct counterpart to the LLM-emitted
     * {@code project_switch} brain-tool — exposed over WS so the foot
     * client can use {@code /project &lt;name&gt;} without an LLM
     * round-trip. Reply: {@link ProjectSwitchResponse} with the
     * effective spot.
     */
    public static final String PROJECT_SWITCH = "project-switch";

    /**
     * Server-initiated notification: the working-project spot
     * ({@code ThinkProcessDocument.workingProjectId}) of the bound
     * session's chat process moved — via the LLM {@code project_switch}
     * brain-tool, the WS {@link #PROJECT_SWITCH} request, or Eddie's
     * DELEGATE side-effect after {@code project_create}. Payload:
     * {@link WorkingProjectNotification} with the new spot ({@code null}
     * = cleared). Pushed to every connection of the session, plus once
     * at welcome / resume / bootstrap so clients can show where the
     * hub's focus is without polling.
     */
    public static final String WORKING_PROJECT_CHANGED = "working-project-changed";

    public static final String PROCESS_CREATE = "process-create";
    public static final String PROCESS_STEER = "process-steer";
    public static final String PROCESS_LIST = "process-list";

    /**
     * Client → brain: the conversation of one think-process of the bound
     * session, for a process detail view ("what is that worker doing?").
     * Payload {@link de.mhus.vance.api.thinkprocess.ProcessMessagesRequest},
     * reply {@link de.mhus.vance.api.thinkprocess.ProcessMessagesResponse}.
     *
     * <p>Session-scoped by construction: the handler resolves the process
     * inside the bound session and refuses anything else.
     */
    public static final String PROCESS_MESSAGES = "process-messages";

    /**
     * Client → brain: the not-yet-drained queue of one think-process of the
     * bound session — the authoritative "queued messages" read behind the
     * composer's queue display. Payload
     * {@link de.mhus.vance.api.thinkprocess.ProcessInboxRequest}, reply
     * {@link de.mhus.vance.api.thinkprocess.ProcessInboxResponse}. Session-
     * scoped like {@link #PROCESS_MESSAGES}. See
     * {@code planning/archive/active-message-queue.md} §4 P3.
     */
    public static final String PROCESS_INBOX = "process-inbox";

    /**
     * Server-initiated notification: the pending-message queue of a
     * think-process changed — entries were appended ({@code added}) or the
     * engine picked them up at a loop boundary ({@code drainedIds}). Payload
     * {@link de.mhus.vance.api.thinkprocess.ProcessQueueNotification}. Optimistic
     * side-channel; {@link #PROCESS_INBOX} is the authoritative read. See
     * {@code planning/archive/active-message-queue.md} §4 P3.
     */
    public static final String PROCESS_QUEUE = "process-queue";

    /**
     * Client → brain: stop a running think-process in the bound
     * session. User-initiated counterpart to the orchestrator-only
     * {@code process_stop} brain-tool. Triggers
     * {@code engine.stop(...)} on the target's lane and transitions
     * the process to {@code CLOSED} with {@code closeReason=STOPPED}.
     *
     * Use the softer {@link #PROCESS_PAUSE} for the "halt-and-correct"
     * UX — full close is intended for explicit teardown.
     */
    public static final String PROCESS_STOP = "process-stop";

    /**
     * Client → brain: pause one or more running think-processes. With
     * empty {@code processName}, the brain pauses all non-CLOSED
     * children of the bound session's chat-process — the typical
     * "user pressed ESC, wants to redirect" flow. Workers transition
     * to {@code PAUSED}; the chat-process itself is untouched.
     *
     * <p>Resume happens through the orchestrator (Arthur via
     * {@code process_resume} tool) once the user has clarified.
     * See {@code specification/public/session-lifecycle.md} §11.2.
     */
    public static final String PROCESS_PAUSE = "process-pause";

    /**
     * Client → brain: resume a previously paused think-process.
     * Symmetric counterpart to {@link #PROCESS_PAUSE}. Mostly for
     * tests and admin UIs — the regular resume path goes through
     * Arthur deciding via the {@code process_resume} brain-tool.
     */
    public static final String PROCESS_RESUME = "process-resume";

    /** Manual memory compaction trigger for a think-process. */
    public static final String PROCESS_COMPACT = "process-compact";

    /**
     * Activate / deactivate / list skills on a think-process.
     * Out-of-band steering signal — does not trigger an LLM turn,
     * only mutates the process's {@code activeSkills} list (or returns
     * a list view). See {@code specification/public/skills.md} §6.
     */
    public static final String PROCESS_SKILL = "process-skill";

    /**
     * Direct control-plane command to a think-process's engine — the
     * {@code //verb} client surface. Dispatched on the process lane to
     * the engine-command handler registry; an unknown verb is a defined
     * no-op. Unlike {@code process-steer} it does <b>not</b> feed the
     * LLM. The reply carries the command outcome. See
     * {@code planning/archive/engine-commands.md} §2.
     */
    public static final String PROCESS_COMMAND = "process-command";

    /** Compound command: session create/resume + processes + optional initial message. */
    public static final String SESSION_BOOTSTRAP = "session-bootstrap";

    /** Server-initiated notification: a chat message was appended to a process's log. */
    public static final String CHAT_MESSAGE_APPENDED = "chat-message-appended";

    /**
     * Server-initiated notification: a progressive chunk of an assistant reply
     * is available. The authoritative commit is still {@link #CHAT_MESSAGE_APPENDED} —
     * clients treat chunks as optimistic rendering to be discarded on commit.
     */
    public static final String CHAT_MESSAGE_STREAM_CHUNK = "chat-message-stream-chunk";

    /**
     * Server-initiated notification: a progressive chunk of the assistant's
     * reasoning ("thinking") for the current turn. Reuses
     * {@link de.mhus.vance.api.chat.ChatMessageChunkData} — {@code chunk}
     * carries a reasoning delta, not answer content. Emitted for reasoning
     * models before the answer streams; the full reasoning is still carried
     * on the {@link #CHAT_MESSAGE_APPENDED} commit ({@code thinking} field),
     * so clients that ignore this type degrade to showing thoughts at the end.
     */
    public static final String CHAT_MESSAGE_THINKING_CHUNK = "chat-message-thinking-chunk";

    /** Client → brain: declare the tools this connection exposes for the current session. */
    public static final String CLIENT_TOOL_REGISTER = "client-tool-register";

    /** Brain → client: invoke a client-registered tool. */
    public static final String CLIENT_TOOL_INVOKE = "client-tool-invoke";

    /** Client → brain: the result of a prior {@link #CLIENT_TOOL_INVOKE}. */
    public static final String CLIENT_TOOL_RESULT = "client-tool-result";

    /**
     * Daemon → brain: register this connection as a project-scoped foot
     * daemon. Carries {@code projectId}, {@code daemonName} and the
     * client-tool manifest in one envelope. Required after WELCOME for
     * any connection that authenticated with {@code profile=daemon}.
     * Unlike {@link #CLIENT_TOOL_REGISTER} this does NOT require a
     * bound session — daemons live outside the session model.
     */
    public static final String DAEMON_REGISTER = "daemon-register";

    /**
     * Client → brain: upload the local {@code agent.md} (or whatever
     * client-side agent doc) so the brain can splice it into the
     * conversation's memory block. One-shot, snapshot-at-bind. Stored
     * on the bound session; surviving until session close or a new
     * upload (e.g. via foot's {@code /reload}). Only consumed when the
     * recipe's profile-block opts in via
     * {@code params.useClientAgentDoc=true}.
     */
    public static final String CLIENT_AGENT_UPLOAD = "client-agent-upload";

    /**
     * Client → brain: register a JetBrains MCP server endpoint with
     * the brain's tool registry. Triggered by the foot's
     * {@code --intellij-mcp[=<url>]} switch. The brain upserts a
     * {@code mcp_server} {@code ServerToolDocument} in the tenant's
     * {@code _vance} system project, so all 40+ IntelliJ tools become
     * callable from any project. Idempotent — same URL re-registers as
     * a no-op, different URL updates the doc in place.
     */
    public static final String INTELLIJ_MCP_REGISTER = "intellij-mcp-register";

    // ─── User-Interaction (Inbox) Subsystem ──────────────────────

    /** Client → brain: list inbox items for the bound user/session. */
    public static final String INBOX_LIST = "inbox-list";

    /** Client → brain: fetch one item by id. */
    public static final String INBOX_ITEM = "inbox-item";

    /** Client → brain: submit an answer for a PENDING item. */
    public static final String INBOX_ANSWER = "inbox-answer";

    /** Client → brain: delegate an item to another user. */
    public static final String INBOX_DELEGATE = "inbox-delegate";

    /** Client → brain: archive an item (move out of live view). */
    public static final String INBOX_ARCHIVE = "inbox-archive";

    /** Client → brain: dismiss a pending item without a substantive answer. */
    public static final String INBOX_DISMISS = "inbox-dismiss";

    /** Brain → client: a new item has been created for the receiving user. */
    public static final String INBOX_ITEM_ADDED = "inbox-item-added";

    /** Brain → client: an item's status / assignment changed. */
    public static final String INBOX_ITEM_UPDATED = "inbox-item-updated";

    /** Brain → client (welcome-time): summary of pending items waiting. */
    public static final String INBOX_PENDING_SUMMARY = "inbox-pending-summary";

    // ─── User-Progress Side-Channel ──────────────────────────────

    /**
     * Server-initiated notification: live progress update from a running
     * think-process. Unified envelope ({@code ProcessProgressNotification})
     * with three payload variants (metrics / plan / status) discriminated
     * by {@code kind}. Side-channel — never enters conversation history.
     *
     * See {@code specification/public/user-progress-channel.md}.
     */
    public static final String PROCESS_PROGRESS = "process-progress";

    // ─── Process-Counts (status-bar badge) ────────────────────────

    /**
     * Server-initiated notification: how many think-processes of the
     * bound session are running / waiting / blocked. Payload
     * {@link de.mhus.vance.api.thinkprocess.ProcessCountsNotification}.
     * Pushed once at session welcome / resume and afterwards only when
     * the numbers change — the per-turn {@code RUNNING ↔ IDLE} flapping
     * is coalesced away server-side.
     *
     * <p>Counts only, no rows: it is the trigger information for a
     * status-bar badge, from which the user opens the detail view that
     * pulls {@link #PROCESS_LIST}. Distinct from
     * {@link #PROCESS_PROGRESS} (what one process is doing right now).
     *
     * <p>See {@code planning/archive/process-visibility.md} §4.A.
     */
    public static final String PROCESS_COUNTS = "process-counts";

    // ─── User-Notification Side-Channel ───────────────────────────

    /**
     * Server-initiated notification: short attention-grabbing ping
     * ("beep, process done"). Payload {@code NotificationDto} carries
     * text + severity + optional source block (process/session) for
     * deep-link click handling. Side-channel — never enters conversation
     * history, not persisted, not replayed on reconnect.
     *
     * <p>Distinct from {@link #PROCESS_PROGRESS} (live status without
     * audio) and from inbox items (persistent, with answer lifecycle).
     *
     * <p>See {@code specification/public/user-notification-channel.md}.
     */
    public static final String NOTIFY = "notify";

    // ─── Plan-Mode Notifications (Arthur) ─────────────────────────

    /**
     * Brain → client: a think-process changed its
     * {@link de.mhus.vance.api.thinkprocess.ProcessMode}. Carries the
     * old + new mode plus the process id. Drives Foot's mode-indicator
     * in the prompt and the plan-box visibility in the scrollback.
     *
     * See {@code planning/archive/arthur-plan-mode.md} §9.
     */
    public static final String PROCESS_MODE_CHANGED = "process-mode-changed";

    /**
     * Brain → client: TodoList of a think-process was created or
     * updated. Payload carries the full current TodoList — clients
     * replace their local copy verbatim. Foot renders this above the
     * prompt as a scrollable status block.
     *
     * See {@code planning/archive/arthur-plan-mode.md} §9.
     */
    public static final String TODOS_UPDATED = "todos-updated";

    /**
     * Brain → client: a Plan was proposed by Arthur (PROPOSE_PLAN).
     * Sent <em>in addition</em> to the regular ChatMessage stream so
     * UIs can highlight the plan-text visually (box, color, "Plan v2"
     * header). Payload carries summary + plan-version (count of plans
     * proposed in this process so far). The full plan text is in the
     * ChatMessage.
     *
     * See {@code planning/archive/arthur-plan-mode.md} §9.
     */
    public static final String PLAN_PROPOSED = "plan-proposed";

    // ─── Session switch (specification/public/eddie-engine.md §8.5) ───

    /**
     * Server → client: instructs the client to drop its current WS and
     * open a fresh one bound to the session named in the payload. The
     * client tracks the previous session id locally for a later
     * {@code switch-back} (e.g. via the {@code /hub} slash command).
     *
     * <p>Used by Eddie's {@code MEDIATE} action to hand the user over
     * to a worker project's Arthur for a direct conversation. Generic
     * primitive — future flows (multi-project context switching,
     * peer-hub jumps) reuse the same frame.
     *
     * <p>Payload: {@link de.mhus.vance.api.eddie.SwitchToNotification}.
     */
    public static final String SWITCH_TO = "switch-to";

    // ─── Cross-Side Execution Registry ───────────────────────────

    /**
     * Foot → Brain: push a single shell-job life-cycle event
     * (started / tick / ended). Drives the brain's
     * {@code ExecutionRegistryService} so the brain knows about
     * foot-side executions even outside the LLM tool-call window.
     */
    public static final String EXEC_EVENT = "exec-event";

    /**
     * Foot → Brain: send the full list of currently known foot-side
     * jobs. Sent at connect / reconnect for reconciliation; brain
     * replaces every entry it owns for this connection.
     */
    public static final String EXEC_LIST_SNAPSHOT = "exec-list-snapshot";

    /**
     * Client → Brain: start a Magrathea workflow run in the bound
     * session's project. Payload:
     * {@link de.mhus.vance.api.magrathea.MagratheaWorkflowStartRequest}
     * (workflow name + optional params). Reply:
     * {@link de.mhus.vance.api.magrathea.MagratheaWorkflowStartResponse}
     * carrying the new {@code workflowRunId}.
     *
     * <p>Symmetric to {@code POST .../workflows/{name}/start}.
     * See {@code planning/archive/workflow-service.md} §8.3.
     */
    public static final String WORKFLOW_START = "workflow-start";

    /**
     * Script Cortex execution lifecycle — pushed to the WebSocket-session
     * that subscribed to a given {@code executionId} via
     * {@link #SCRIPT_EXECUTION_SUBSCRIBE}. See
     * {@code planning/archive/script-cortex.md} §"WS-Messages".
     */
    public static final String SCRIPT_EXECUTION_STARTED = "script-execution-started";

    public static final String SCRIPT_EXECUTION_LOG = "script-execution-log";
    public static final String SCRIPT_EXECUTION_FINISHED = "script-execution-finished";
    public static final String SCRIPT_EXECUTION_FAILED = "script-execution-failed";
    public static final String SCRIPT_EXECUTION_CANCELLED = "script-execution-cancelled";

    /**
     * Client-initiated subscription to a Script Cortex execution.
     * Payload: {@code { executionId: string }}. After subscribing the
     * client receives all {@code script-execution-*} notifications for
     * that id. Unsubscribed on WebSocket close.
     */
    public static final String SCRIPT_EXECUTION_SUBSCRIBE = "script-execution-subscribe";

    // ── documents channel (Live-WS multi-channel envelope) ─────────────
    //
    // Inner WebSocketEnvelope.type values used **only on**
    // LiveEnvelope.channel == "documents". See
    // planning/document-presence.md §4.

    /**
     * Client → server: subscribe to presence/changes for a document path.
     * Payload: {@link DocumentSubscribeRequest}. Idempotent. Triggers a
     * server-side {@link #DOCUMENT_PRESENCE} push to the new subscriber
     * (and to all existing subscribers of the same path).
     */
    public static final String DOCUMENT_SUBSCRIBE = "subscribe";

    /**
     * Client → server: drop a previously-registered subscription.
     * Payload: {@link DocumentSubscribeRequest} (same shape — only the
     * {@code path} field is used). Triggers a presence push to the
     * remaining subscribers.
     */
    public static final String DOCUMENT_UNSUBSCRIBE = "unsubscribe";

    /**
     * Client → server: drop all of this WebSocket's documents-channel
     * subscriptions in one frame. Convenience for app-unload paths;
     * implicit unsubscribe happens automatically on WS close anyway. No
     * payload.
     */
    public static final String DOCUMENT_UNSUBSCRIBE_ALL = "unsubscribe-all";

    /**
     * Client → server: subscribe to {@link #DOCUMENT_CHANGED} frames for
     * every document path under a folder prefix. Payload:
     * {@link DocumentPrefixSubscribeRequest}. The prefix MUST end with
     * {@code /} so it never matches a path that merely happens to share
     * a name-stem (e.g. {@code foo/} matches {@code foo/x} but not
     * {@code foobar/x}).
     *
     * <p>Unlike {@link #DOCUMENT_SUBSCRIBE}, prefix subscriptions are
     * silent watchers — they don't appear in the per-path Redis
     * presence roster and don't trigger {@link #DOCUMENT_PRESENCE}
     * pushes. The mental model is "tell me when anything under here
     * changes", not "show me to others as a viewer of these docs".
     *
     * <p>The per-WS subscription cap (100, see
     * {@code MAX_PATHS_PER_WS}) is shared with path subscriptions —
     * one prefix counts as one slot.
     */
    public static final String DOCUMENT_SUBSCRIBE_PREFIX = "subscribePrefix";

    /**
     * Client → server: drop a previously-registered prefix subscription.
     * Payload: {@link DocumentPrefixSubscribeRequest} (same shape — only
     * the {@code prefix} field is used).
     */
    public static final String DOCUMENT_UNSUBSCRIBE_PREFIX = "unsubscribePrefix";

    /**
     * Server → client: presence roster for a document path. Payload:
     * {@link DocumentPresenceNotification}. The {@code viewers} list is
     * pre-filtered per recipient — the receiver's own {@code editorId}
     * is omitted server-side so the client never sees itself.
     */
    public static final String DOCUMENT_PRESENCE = "presence";

    /**
     * Server → client: a document at {@code path} was written or deleted
     * on some server in the cluster. Payload:
     * {@link DocumentChangedNotification} (path + kind). The frame is a
     * pure invalidation signal — no body, no diff. Clients refetch via
     * REST or take whatever editor-specific action they want (reload
     * banner, soft-merge, ignore).
     *
     * <p>Sent only to WebSocket sessions that have a live
     * {@link #DOCUMENT_SUBSCRIBE} on the affected path. Cross-process
     * fan-out runs through Redis pub/sub on the {@code documents.changed}
     * topic — independent from the brain-internal cache-coherence
     * dispatcher ({@code /internal/document/changed}), which only
     * targets project-home servers and therefore cannot reach WS-subscribers
     * on other servers.
     */
    public static final String DOCUMENT_CHANGED = "changed";

    /**
     * Server → client: a sticky-note on the document at {@code path}
     * was added / updated / deleted. Payload:
     * {@code DocumentNoteChangedNotification}. Sent only to subscribers
     * of the affected path; the writer's own connection is filtered out
     * server-side via {@code editorId} so the user doesn't see their
     * own edits echo back.
     *
     * <p>Conflict policy is intentionally simple: last-writer-wins. The
     * client merges the change verbatim into its local notes map (or
     * removes the entry on {@code deleted}).
     */
    public static final String DOCUMENT_NOTE_CHANGED = "note-changed";

    /**
     * Server → client (session-channel side-channel): the document at
     * {@code documentId} was mutated by a server-side tool on behalf of
     * the bound session — body or notes. Cortex tabs that have the doc
     * open should refresh it (with merge if the buffer is dirty).
     *
     * <p>Complements the documents-channel {@link #DOCUMENT_CHANGED} /
     * {@link #DOCUMENT_NOTE_CHANGED}: those need a subscribe roster and
     * cross-process fan-out via Redis. This frame travels the chat-WS
     * tunnel that the user is already on, so it works without Redis and
     * without an explicit subscribe. Fired only for the originating
     * session; other sessions watching the same doc rely on the
     * documents-channel (when Redis is enabled).
     *
     * <p>Payload:
     * {@link de.mhus.vance.api.documents.DocumentInvalidateNotification}.
     * See {@code planning/archive/cortex-document-invalidation.md}.
     */
    public static final String DOCUMENT_INVALIDATE = "document-invalidate";

    // ── pointers channel (Live-WS multi-channel envelope) ──────────────
    //
    // Inner WebSocketEnvelope.type values used **only on**
    // LiveEnvelope.channel == "pointers". Ephemeral live-cursor broadcast
    // — pure fan-out, no roster, no persistence. See
    // planning/archive/pointers-channel.md §4.

    /**
     * Client → server: subscribe to the pointer stream of a document path.
     * Payload: {@link PointerSubscribeRequest}. Idempotent. Enables both
     * sending ({@link #POINTER_MOVE}) and receiving ({@link #POINTER})
     * for that path. Unlike the {@code documents} channel there is no
     * presence push on subscribe — participants only become visible once
     * they move.
     */
    public static final String POINTER_SUBSCRIBE = "subscribe";

    /**
     * Client → server: drop a previously-registered pointer subscription.
     * Payload: {@link PointerSubscribeRequest} (only {@code path} is used).
     * Broadcasts a {@link #POINTER_LEAVE} for this connection to the
     * remaining subscribers.
     */
    public static final String POINTER_UNSUBSCRIBE = "unsubscribe";

    /**
     * Client → server: drop all of this WebSocket's pointer subscriptions
     * in one frame. Implicit on WS close anyway. No payload.
     */
    public static final String POINTER_UNSUBSCRIBE_ALL = "unsubscribe-all";

    /**
     * Client → server: "my pointer is now here". Payload:
     * {@link PointerMoveRequest} (path + opaque {@code x}/{@code y} +
     * optional app {@code data}). Coalesced client-side to ~30 Hz; the
     * server fans it out to the other subscribers of the path and never
     * persists it.
     */
    public static final String POINTER_MOVE = "pointer-move";

    /**
     * Server → client: another participant's pointer moved. Payload:
     * {@link PointerNotification}. Sent only to subscribers of the path,
     * with the sender's own connection filtered out via {@code editorId}.
     * Cross-process fan-out runs through Redis pub/sub on the {@code pointers}
     * topic; without Redis the channel works server-locally only.
     */
    public static final String POINTER = "pointer";

    /**
     * Server → client: a participant's pointer left the path. Payload:
     * {@link PointerLeaveNotification}. Emitted on explicit unsubscribe,
     * mouse-leave/blur, or WS disconnect. The client-side TTL fade is the
     * robust primary cleanup; this frame is the fast path.
     */
    public static final String POINTER_LEAVE = "pointer-leave";

    // ─── signals channel ────────────────────────────────────────────────
    // A generic ephemeral, document-scoped, fire-and-forget signal channel
    // ("signals"): subscription by path + cross-process Redis fan-out, no roster,
    // no history, no persistence. The single frame type SIGNAL carries a
    // {@code signal} discriminator + free-form {@code data}, so new signal
    // kinds ride the same transport without
    // new wire types. See {@link SignalFrame}.

    /** Client → Brain: subscribe to the signal stream for a path. Payload:
     *  {@link SignalSubscribeRequest}. */
    public static final String SIGNAL_SUBSCRIBE = "subscribe";

    /** Client → Brain: unsubscribe a path. Payload: {@link SignalSubscribeRequest}. */
    public static final String SIGNAL_UNSUBSCRIBE = "unsubscribe";

    /** Client → Brain: drop all signal subscriptions for this connection. */
    public static final String SIGNAL_UNSUBSCRIBE_ALL = "unsubscribe-all";

    /**
     * Server → client: a document-scoped ephemeral signal fired. Payload:
     * {@link SignalFrame} ({@code path}, {@code signal} discriminator,
     * free-form {@code data}). Sent only to subscribers of the path;
     * cross-process fan-out via Redis on the {@code signals} topic (in-memory
     * without Redis).
     */
    public static final String SIGNAL = "signal";

    // ─── clients channel (foot remote control) ──────────────────────────
    // Session-independent remote control of a running CLI client ("clients"
    // channel). A foot announces itself with a process-stable clientId; a
    // watcher (web/mobile) lists, attaches, and feeds input. Routing is keyed
    // by clientId, never by server — see planning/archive/foot-remote-control.md §3.2.
    // Every frame on this channel is a notification: no request/reply, hence
    // no cross-process RPC. The command result arrives through the output stream
    // the watcher is already subscribed to.

    /**
     * Foot → Brain: announce this client. Payload:
     * {@link RemoteClientAnnounce}. Sent after every WELCOME (so a reconnect
     * — including onto a different server — re-establishes the roster entry) and
     * on a runtime {@code /remote on}.
     */
    public static final String CLIENT_ANNOUNCE = "client-announce";

    /**
     * Foot → Brain: refresh the roster TTL and report live state. Payload:
     * {@link RemoteClientState}. A missing heartbeat expires the roster entry.
     */
    public static final String CLIENT_HEARTBEAT = "client-heartbeat";

    /**
     * Foot → Brain → watchers: a batch of terminal lines. Payload:
     * {@link RemoteOutputBatch}. Only produced while at least one watcher is
     * attached; carries a monotonic per-client {@code seq} so a watcher can
     * resume after a gap.
     */
    public static final String CLIENT_OUTPUT = "client-output";

    /**
     * Foot → Brain → watchers: the client's live state (connection, bound
     * session, UI mode, busy). Payload: {@link RemoteClientState}. This is
     * what the pinned terminal UI would show — the line stream never carries
     * it (see planning/archive/foot-remote-control.md §1).
     */
    public static final String CLIENT_STATE = "client-state";

    /**
     * Foot → Brain → watchers: the client is blocked on a question (sandbox
     * permission ask, {@code ask_user}, line prompt). Payload:
     * {@link RemoteClientPrompt}, {@code open=false} when it resolved.
     */
    public static final String CLIENT_PROMPT = "client-prompt";

    /**
     * Watcher → Brain: request the roster of own clients. No payload; the
     * answer is a {@link #CLIENT_ROSTER} push (one roster per user, so no
     * correlation is needed).
     */
    public static final String CLIENT_LIST = "client-list";

    /** Brain → watcher: the roster snapshot. Payload: {@link RemoteClientRoster}. */
    public static final String CLIENT_ROSTER = "client-roster";

    /**
     * Watcher → Brain → foot: start watching a client. Payload:
     * {@link RemoteAttachRequest} with an optional {@code sinceSeq} for
     * backlog replay. Turns on output streaming at the foot end.
     */
    public static final String CLIENT_ATTACH = "client-attach";

    /** Watcher → Brain → foot: stop watching. Payload: {@link RemoteAttachRequest}. */
    public static final String CLIENT_DETACH = "client-detach";

    /**
     * Watcher → Brain → foot: submit one input line, exactly as if typed at
     * the JLine prompt. Payload: {@link RemoteInputRequest}. Fire-and-forget
     * — the effect shows up in the output stream.
     */
    public static final String CLIENT_INPUT = "client-input";

    /**
     * Watcher → Brain → foot: interrupt the running turn (pause, or stop with
     * {@code hard=true}). Payload: {@link RemoteInterruptRequest}.
     */
    public static final String CLIENT_INTERRUPT = "client-interrupt";

    private MessageType() {}
}
