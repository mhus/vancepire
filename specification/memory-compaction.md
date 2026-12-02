# Vancetope — Memory Compaction

> Long sessions accumulate more chat history than any model context window holds. Memory compaction folds older turns into an **`ARCHIVED_CHAT` summary** and plays it back in every subsequent prompt — the LLM keeps seeing the common thread without the prompt exploding. This spec describes **trigger, selection, persistence, replay and the pinned convention**, which guarantees that critical messages do not have to survive a compaction because it never concerns them.
>
> See also: [memory-knowledge-management](memory-knowledge-management.md) | [arthur-engine](arthur-engine.md) | [frankie-engine](frankie-engine.md) | [trillian-engine](trillian-engine.md) | [plan-mode](plan-mode.md) | `planning/archive/memory-compaction.md` | `planning/archive/topic-recompaction.md`

---

## 1. Purpose and distinction

**Problem.** An LLM engine that runs for a long time in chat mode (Frankie coding session, Arthur plan session, Trillian `void` loop) accumulates USER and ASSISTANT messages per turn. Without intervention the replay volume eventually exceeds the context window of the model — `tokensIn` races toward 100 %, the next call fails or the costs explode.

**Solution.** Before every LLM call the engine checks the token volume against thresholds. When exceeded, `MemoryCompactionService` condenses older messages into a summary and marks the originals as archived. `MemoryContextLoader` plays the active summary back into the next prompt. The LLM does not lose the thread.

**What compaction is not:**

- **No user-visible forgetting.** Originals stay in `chat_messages` with an `archivedInMemoryId` pointer; they remain readable via `history(...)` (audit, `history_search` tool).
- **No persona memory.** Compaction summarizes the conversation, not "what the user likes". Persistent profile facts belong in the `_user_<login>` hub (see [memory-knowledge-management](memory-knowledge-management.md)).
- **No topic sorting.** The sliding window works purely chronologically / strength-based. The **range recompaction path** (§3.2) is the topic-aware alternative on plan completion.

---

## 2. Data model

A compaction lives as a special memory document:

| Field | Value |
|---|---|
| `kind` | `ARCHIVED_CHAT` (enum in `MemoryKind`) |
| `tenantId` / `projectId` / `sessionId` / `thinkProcessId` | Scope of the summarized conversation |
| `content` | LLM-generated summary over the condensed range |
| `sourceRefs` | IDs of the archived `ChatMessageDocument` rows |
| `metadata.compactedMessages` | Number of condensed messages |
| `metadata.provider` / `metadata.model` | Which LLM generated the summary |
| `metadata.supersededMemoryId` | On hierarchical compaction: ID of the older `ARCHIVED_CHAT` row that is now retired |
| `metadata.recompaction` | `true` for the range path (otherwise absent) |
| `metadata.topicLabel` | Range path: topic name assigned by the plan |
| `metadata.rangeFromAt` / `metadata.rangeToAt` | Range path: time window of the compaction |
| `supersededAt` | Set to the time of the next compaction — after that the row is no longer active |

The original `ChatMessageDocument` rows get `archivedInMemoryId` set to the ID of the new `ARCHIVED_CHAT` memory:

- `ChatMessageService.history(...)` continues to deliver them (audit / debug / trace).
- `ChatMessageService.activeHistory(...)` filters them out — that is the LLM replay path. The LLM sees only the summary plus the most recent unarchived messages.
- The `history_search` / `history_recall` tools (see process-history-search) find them via tags and full text.

`markArchived(messageIds, memoryId)` is idempotent — a message that already carries an `archivedInMemoryId` is skipped by the second path.

---

## 3. Compaction paths

Two orthogonal paths, both writing the same data model:

### 3.1 Sliding-window path (automatic, size-based)

`MemoryCompactionService.compactIfNeeded(process, config, outgoingPrompt, modelInfo)` runs at the start of a turn. It estimates the token volume of the outgoing prompt (`compactionTriggerService.estimateTokens`, a cheap chars/4 heuristic) and compares against three thresholds from `PrakProperties`:

| Threshold | Default | Behavior | Anchor (verbatim) |
|---|---|---|---|
| `compactionSoftThreshold` | 0.40 | SOFT — only a hint / inbox offer; the selector spares NORMAL+STRONG+PINNED | `softAnchor` (10) |
| `compactionHardThreshold` | 0.85 | HARD — forced compaction; the selector spares STRONG+PINNED | `hardAnchor` (5) |
| `compactionEmergencyThreshold` | 0.95 | EMERGENCY — last resort; the selector spares **only** PINNED | `emergencyAnchor` (3) |

Below 0.40 → `CompactionMode.NONE`, no-op. In the NONE case the engine makes the LLM call directly with the untruncated history.

The **anchor** is the set of the last K messages that *always* stay verbatim — independent of the strength tag. It is the "fresh context" of a turn. `keepRecent` (default 10) is additionally checked as a minimum barrier at selection start: if `active.size() ≤ keepRecent`, the compaction is a no-op from the outset (there is nothing before the anchor to fold).

**Selection via [StrengthAwareSelector](#52-selector-protection):**

| Strength | SOFT | HARD | EMERGENCY |
|---|---|---|---|
| `STRENGTH:pinned` | stay | stay | stay |
| `STRENGTH:strong` | stay | stay | compact |
| `STRENGTH:normal` (or absent + substantive) | stay | compact | compact |
| `STRENGTH:weak` (or absent + trivial) | compact | compact | compact |

"trivial" = the message matches `TrivialPatterns.isAck` or `isSelfNarration` — the optimistic fallback if no explicit tag is set and Prak was not active.

**Summarizer.** `callSummarizer(process, config, priorSummary, older)` calls the configured ChatModel (the same recipe model choice that the engine itself uses) with two inputs: (a) the previous active `ARCHIVED_CHAT` summary if present (hierarchy chain), and (b) the messages to be archived. Output: a new summary that combines both. Thus the summary grows over several compaction runs in a **controlled** way because the summarizer prompt itself asks for shortening; but it does not grow without bound — `compactionMaxSourceChars` caps the input.

**Persistence order:**

1. Store the new `ARCHIVED_CHAT` memory.
2. `markArchived(olderIds, savedMemoryId)` on the selected chat rows.
3. If a prior active summary existed: `memoryService.supersede(priorId, newId)` — the old one becomes inactive, the audit chain via `supersededByMemoryId` stays navigable.

If step 2 fails, the chat rows stay unarchived; the next turn tries again. If step 3 fails, there are briefly two active summaries — `MemoryContextLoader.appendArchivedChatSummary` takes the newest via `getLast()` in that case.

**Client-visible signal.** `ChatMessageStatus.COMPACTION` is emitted via the progress channel — the web UI renders a `[compaction]` status stitch in the chat history, so that the user sees "here Vancetope summarized the thread".

### 3.2 Range recompaction path (plan mode hook, opt-in)

`MemoryCompactionService.compactRange(process, fromCreatedAt, toCreatedAt, topicLabel)` condenses an **explicit time range** instead of the oldest N turns — a sub-topic block that the user has actively completed.

**Trigger:** the last todo of a plan flips to `COMPLETED`, before the `MODE:plan` marker there are ≥ 2 USER turns on other topics → `PlanModeService.maybeOfferRecompaction` posts an inbox item (`type=APPROVAL`, tag `RECOMPACTION_OFFER`). If the user accepts, `RecompactionOfferAnsweredListener` calls `compactRange` with the range coordinates stored in the payload.

**In addition to normal compaction writing** the range path inserts a `SYSTEM` marker with tag `RECOMPACTION:<topicLabel>` at the range end in `chat_messages` — it stands visibly in the chat as a topic stitch, unlike sliding-window compaction, which only archives the originals and relies on the replay block (§4.1).

The trigger is semantic (topic completion), it aims at **focus** instead of size. It works engine-agnostically thanks to the shared `PlanModeService`.

Details: [plan-mode](plan-mode.md) §15, `planning/archive/topic-recompaction.md`.

### 3.3 Relation of the two paths

Both are **orthogonal and non-competing:**

- Sliding window runs even if no plan is in play (pure long-session hygiene).
- Range runs only on plan completion with a history — user-confirmed.
- Both use the same persistence (`ARCHIVED_CHAT` memory + `archivedInMemoryId`). A turn can theoretically be archived by both paths; `markArchived` is idempotent.

---

## 4. Prompt integration

Compaction without replay would be *de-facto forgetting*: the summary would lie in Mongo, but the LLM would never see it. `MemoryContextLoader` therefore injects it in every turn.

### 4.1 Summary replay

`MemoryContextLoader.appendArchivedChatSummary(sb, process)` runs as part of `composeBlock(process, userQuery)` between the client agent doc and the RAG auto-inject. Implementation:

1. `memoryService.activeByProcessAndKind(tenantId, processId, ARCHIVED_CHAT)` — sorted ASC by `createdAt`.
2. If empty → no-op.
3. Otherwise: take `list.getLast()` (the newest active summary).
4. Append under `## Earlier Conversation (compacted)` to the memory block.

| Rule | Behavior |
|---|---|
| At most one active summary per process | `supersede()` retires older rows on the next `compact()`. In a stable state `activeByProcessAndKind` delivers at most one row. On a race on two: `getLast()` takes the newer one. |
| Visible in every turn | Lives in the static system prompt block — placed *before* the `cache_control` cut in the Anthropic prompt cache strategy. A compaction update breaks the cache once; one cache reset per compaction is acceptable. |
| Audit path untouched | No `chat_messages` mutations — the replay block exists only in the in-memory prompt build. `history(...)` / `activeHistory(...)` stay unchanged. |
| Hierarchy is transparent | With several compactions in a session the LLM always sees the *current* (hierarchically condensed) summary, not a chain of old summaries — `supersede()` retires the predecessors. |

### 4.2 Worker spawn context inheritance

`MemoryContextLoader.appendParentContext(sb, process)` adds a `## Parent Context` block if `process.parentProcessId != null`. A newly spawned worker is otherwise completely blind to the mission of its parent (its own `processId` → its own empty `chat_messages` view).

Implementation:

1. `thinkProcessService.findById(parentProcessId)`. On an exception or empty → graceful skip.
2. Identity block always: parent name, recipe, engine, title.
3. **Confidentiality cut** on `process.projectId == parent.projectId`:
   - **Same-project workers** additionally get the active `ARCHIVED_CHAT` summary of the parent under `### Parent Conversation Summary`. This lets the worker work with context, without having to ask the parent for goals.
   - **Cross-project workers** (engines with `allowsCrossProjectSpawn=true` such as [Trillian control](trillian-engine.md)) see **exclusively** the identity. The parent summary stays in the parent project — `activeByProcessAndKind` is not even fired. Workers that need more context get it explicitly as a `goal` parameter at spawn.

| Scenario | Identity block | Parent summary |
|---|---|---|
| Same-project Frankie worker with an active parent summary | ✓ | ✓ |
| Same-project Frankie worker without a parent summary | ✓ | (none present) |
| Cross-project Trillian worker | ✓ | ✗ (confidential) |
| Parent orphaned (`findById` empty) | ✗ | ✗ (graceful skip) |
| Mongo down on lookup | ✗ | ✗ (exception swallowed) |

Defensive rendering: missing fields (`name`, `recipeName`, `thinkEngine`) are rendered as `?` — never `null` in the prompt.

---

## 5. Pinned convention

PINNED messages survive **every** compaction level including EMERGENCY. The convention for the tag and the auto-pin rule:

### 5.1 Tag format

Strength tags follow the format `STRENGTH:<lowercase-enum>` from `SpanStrength.tag()`:

- `STRENGTH:weak` — compaction first, 5-turn TTL in the working buffer
- `STRENGTH:normal` — default for substantive messages, 20-turn TTL
- `STRENGTH:strong` — important items / hot path, 50-turn TTL
- `STRENGTH:pinned` — compaction-immune, **never derived** — only set explicitly

Sources for the `STRENGTH:pinned` tag:

| Source | Mechanism |
|---|---|
| Auto-pin of the first USER message | Server default (§5.3) |
| Recipe / engine policy at spawn | Directly in the `tags` set before `chatMessageService.append(...)` |
| Prak side-channel output | If `sideChannelEnabled=true` — currently **off by default** |
| User-explicit `/pin` | Follow-up item, not yet implemented |

### 5.2 Selector protection

`StrengthAwareSelector.shouldCompact()` line 81: `if (s == SpanStrength.PINNED) return false;` — as the first condition, before any mode logic. PINNED is equally sacrosanct in SOFT, HARD and EMERGENCY.

### 5.3 Auto-pin of the first USER message

`ChatMessageService.maybeAutoPinOriginalTask(message)` is called from `append(...)` directly before `repository.save` and sets `STRENGTH:pinned` iff all conditions hold:

1. `message.role == ChatRole.USER`
2. `tenantId` and `thinkProcessId` are set
3. **No** `STRENGTH:*` tag already on the message — caller override wins (a deliberate `STRENGTH:weak` rating is never overwritten)
4. `mongoTemplate.exists(...)` shows: there is **no** row for this `thinkProcessId` yet — the user message is the first, hence by definition the original task

One Mongo `exists` round trip per USER message append (cheap). Race-tolerant: two parallel USER appends that both see an empty history both pin — harmless, both remain unburned in compaction.

Short-circuit order: role check → tag check → only then the Mongo query. ASSISTANT/SYSTEM messages or messages with an explicit STRENGTH tag cost nothing extra.

### 5.4 Prak side channel (informative, currently off)

If `PrakProperties.sideChannelEnabled=true` is activated (today default `false` with the rationale "burns tokens without an active memory consumer"), the `PrakService` analysis runs over every message and writes `STRENGTH:*` tags based on item importance and hot-path markers.

With `PrakProperties.inlineOnCompaction=true` (today default `false`) Prak additionally fires **directly before** a HARD compaction, so that the selector sees fresh tags instead of relying on the optimistic fallback (`TrivialPatterns`).

This description is informative — standard compaction in Vancetope runs without Prak, supported by auto-pin (§5.3) plus `StrengthAwareSelector`'s optimistic fallback for unrated messages.

---

## 6. Engine participation

Which engines take part in the sliding-window path (call `composeBlock` + `compactIfNeeded`) and which do not:

| Engine | Participation | Rationale |
|---|---|---|
| [Arthur](arthur-engine.md) | ✓ | Chat host, long sessions |
| [Eddie](eddie-engine.md) | ✓ | Chat host, long sessions |
| Ford | ✓ | Own sessions with a memory block |
| [Frankie](frankie-engine.md) | ✓ | Pi-style endless by design |
| [Trillian control](trillian-engine.md) | ✓ | Agentic control loop, accumulates chat history |
| [Trillian user](trillian-engine.md) | ✓ | Nature `void` user loop, runs autonomously over many turns |
| Marvin | ✗ | Tree-of-nodes architecture, per-node prompts without chat history |
| Zaphod | ✗ | Single-shot synthesizer, own `LanguageContextResolver` |
| Vogon / Slartibartfast / Hactar / Jeltz / Agrajag | n/a | No permanent LLM loop — helper / script executor / LightLlmService |

**Whoever takes part in the path** calls at turn start in `runTurn` (or equivalent):

```java
List<ChatMessage> messages = buildPromptMessages(process, chatLog, …);
CompactionResult cr = memoryCompactionService.compactIfNeeded(
        process, bundle.primaryConfig(), messages, modelInfo);
if (cr.compacted()) {
    messages = buildPromptMessages(process, chatLog, …);  // rebuild
}
```

And in `buildPromptMessages` the system prompt appends a memory block from `MemoryContextLoader.composeBlock(process)` — there languages, agent doc, ARCHIVED_CHAT replay, parent context and RAG auto-inject sit in a chain.

---

## 7. Tunables

All values in `PrakProperties` (`vance.prak.*`):

| Property | Default | Effect |
|---|---|---|
| `compactionSoftThreshold` | 0.40 | SOFT trigger ratio `tokensIn / contextWindow` |
| `compactionHardThreshold` | 0.85 | HARD trigger ratio |
| `compactionEmergencyThreshold` | 0.95 | EMERGENCY trigger ratio |
| `compactionKeepRecent` | 10 | Minimum barrier under which `active.size()` no compaction runs |
| `softAnchor` / `hardAnchor` / `emergencyAnchor` | 10 / 5 / 3 | Number of messages at the end that stay verbatim in every mode |
| `compactionMaxSourceChars` | (see code) | Cap on the summarizer input size, protects against model window overflow in the summarizer call itself |
| `sideChannelEnabled` | false | Master switch for Prak (strength tagging analyzer). Off by default — "burns tokens without an active memory consumer" |
| `inlineOnCompaction` | false | If Prak is on: additionally run inline before every HARD compaction for fresh STRENGTH tags |

Override via `application.yml`:

```yaml
vance:
  prak:
    compactionHardThreshold: 0.75   # compact earlier
    compactionKeepRecent: 6         # allow deeper cutting
```

A cascade override (tenant/project-specific) is possible via the standard settings system; see [settings-system](settings-system.md).

---

## 8. Relation to other tracks

- **[RAG / knowledge graph](memory-knowledge-management.md) §5.** RAG indexes curated memory documents for topic search; compaction folds chat history. Both write into `MemoryDocument`, but under different `kind` values — the RAG index uses `KNOWLEDGE` / `FACT`, compaction `ARCHIVED_CHAT`. They do not compete.
- **[Plan mode](plan-mode.md) §15.** The range recompaction path (§3.2) hangs on the plan completion hook. Sliding window runs independently of that — whoever does not use plan mode profits only from the automatic path.
- **[Inbox](user-interaction.md).** The SOFT trigger posts no inbox offer in the standard path; HARD and EMERGENCY run silently. The only inbox interface is `RECOMPACTION_OFFER` from the range path (§3.2).
- **Process history search.** Lets the LLM read archived originals on demand again — the replay block (§4.1) suffices to keep the thread; if the LLM needs a concrete detail, it goes via `history_search`.

---

## 9. Observability

Micrometer counters (all low-cardinality):

- `vance.memory.compaction{mode}` — incremented per compaction, tag value `soft` / `hard` / `emergency` / `range`.
- `vance.memory.compaction.messages{mode}` — DistributionSummary over the number of archived messages per run.
- Log lines at `INFO` with the pattern `Frankie.turn id='…' compaction (turn-start) ok: N msgs → C chars (memory='…')` (engine-prefixed for grep).

Web UI: per compaction a `[compaction]` status stitch in the chat history (`ChatMessageStatus.COMPACTION` side-channel event).

Mongo audit: `db.memories.find({kind: "ARCHIVED_CHAT", thinkProcessId: …}).sort({createdAt: -1})` delivers the whole compaction chain of a process; active rows have `supersededAt == null`.

---

*See also: [memory-knowledge-management](memory-knowledge-management.md) | [arthur-engine](arthur-engine.md) | [frankie-engine](frankie-engine.md) | [trillian-engine](trillian-engine.md) | [plan-mode](plan-mode.md) | [recipes](recipes.md)*
