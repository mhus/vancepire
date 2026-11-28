# Engine Context-Assembly und Memory-Compaction

Wie das Context-Fenster für LLM-Calls in den Think-Engines zusammengebaut wird, und wie Memory-Compaction in diesen Aufbau eingreift. Schwerpunkt: was ist **fix** über den Process-Lifetime, was wird **pro Turn** neu zusammengebaut, und wie passt das MongoDB-Schema dazu.

Quellen:
- `specification/public/memory-compaction.md`
- `specification/public/recipes.md`
- `specification/public/prompts-and-manuals.md`
- Code: `vance-brain/.../memory/`, `vance-brain/.../thinkengine/`, `vance-shared/.../chat/`, `vance-shared/.../memory/`

## Zwei Schichten: Fix vs. Loop

```
┌─ FIX (einmal pro Process-Spawn / Tenant-Level) ──────────────┐
│  • AI-Model + Fallbacks (AiModelResolver)                    │
│  • Provider-Instance + API-Key                               │
│  • Recipe-Parameter (temperature, thinking, sampling)        │
│  • Tool-Inventory (Primary/Deferred aus Recipe-Mode-Block)   │
│  • Engine-Default-Prompt Template (als Pebble-Quelle)        │
│  • Recipe-Override Template (als Pebble-Quelle)              │
└──────────────────────────────────────────────────────────────┘
                            │
                            ▼
┌─ PRO TURN (jeder LLM-Call neu zusammengebaut) ───────────────┐
│  1. System-Prompt Rendering (Pebble mit Live-Vars)           │
│  2. Memory-Context-Block                                     │
│  3. Message-History (full oder Summary+Recency)              │
│  4. Pending-Queue Drain (Arthur: inbox → 1 LLM-Call)         │
│  5. Tool-Definitions (Re-Classify gegen aktuellen Mode)      │
└──────────────────────────────────────────────────────────────┘
```

### Fixe Bestandteile

Beim `EngineChatFactory.forProcess()` einmal aufgesetzt und für den Lebenslauf des Processes konstant:

- **Model + Provider** über `AiModelResolver` aus dem Alias (`default:fast`, `default:analyze`, …).
- **API-Key** aus der `SettingService`-Cascade.
- **Sampling-Params** (temperature, top_p, thinking-Level) aus dem Recipe — `applySamplingParams()` einmalig appliziert.
- **Tool-Pool** — der erlaubte Tool-Set wird vom Recipe + Profile festgelegt; was im LLM-Call wirklich landet, wird allerdings pro Turn neu klassifiziert.

Die Pebble-Templates (`promptPrefix`, Engine-Default-MD, `profileBlock.promptPrefixAppend`) gehören streng genommen auch zu "fix" — die **Quelle** ändert sich nicht. Aber sie werden bei jedem Turn neu **gerendert**.

### Pro-Turn-Bestandteile

`SystemPrompts.compose()` baut pro Turn:

```
Profile-Append rendern  →  als {{ profileAppend }} verfügbar
Engine-Default rendern  →  mit ctx { tier, model, provider, mode,
                                     profile, lang, params, profileAppend }
Recipe-Override rendern →  mit demselben ctx
Blend (APPEND | OVERWRITE) → finaler System-Prompt
```

Variabel im ctx ist alles was sich zur Turn-Zeit ändern kann: `mode` (Arthur: EXPLORING/PLANNING/EXECUTING), `lang` (vom `LanguageResolver`), aktuelle Modell-Tier-Info wenn ein Fallback-Modell gerade aktiv ist.

**Memory-Block** (`MemoryContextLoader.composeBlock`): memory-Settings, Agent-Doc, Archived-Chat-Summary (wenn Compaction gelaufen ist) — wird jeden Turn neu aus Mongo geladen und in den System-Prompt gespliced.

**History**: jeder Turn lädt frisch via `ChatMessageService.activeHistory()`. Sobald `CompactionTriggerService` getriggert hat, ersetzt **eine** `ARCHIVED_CHAT`-Memory-Summary die alten Turns; nur die jüngsten Turns bleiben verbatim.

**Pending-Queue (Arthur-spezifisch)**: Jeder Turn startet mit `context.drainPending()` — User-Input, `ProcessEvent`s von Children, Tool-Results werden zu einem konsolidierten LLM-Call gebündelt. Das ist das Herzstück der Reactive-Engine-Schleife.

**Tool-Definitions**: `ContextToolsApi.classify()` läuft pro Turn — Primary-Tools immer, Deferred-Tools nur wenn Mode/Status sie zulässt.

### Engine-Unterschiede in Kürze

| Engine | Fix | Loop-Eigenheit |
|---|---|---|
| **Arthur/Eddie** | Mode-System (EXPLORING/PLANNING/EXECUTING) | Pending-Drain + Mode-abhängige Prompt-Variation, Compaction aktiv |
| **Ford** | Single-Shot | Kein Loop, ein Turn dann Process tot |
| **Frankie** | Endless-by-design | Worker-Loop iteriert; Compaction zwingend wegen langer Laufzeit |
| **Marvin** | Task-Tree | Pro Tree-Node ein LLM-Call, eigener pre-order DFS |
| **Vogon** | Phasen-Strategy | Phase wechselt → System-Prompt-Kontext ändert sich |

## Memory-Compaction — Wie sie eingreift

Compaction ist kein "History-Trimmen", sondern eine **Verdichtungs-Schicht**: alte Messages bleiben in Mongo, werden aber via `archivedInMemoryId`-Filter aus der LLM-Sicht ausgeblendet und durch **eine** Summary im System-Prompt-Block ersetzt.

### Trigger — Token-Schwelle, nicht Turn-Count

`CompactionTriggerService` läuft **vor jedem LLM-Call**, synchron im `runTurn()`. Geschätzt wird mit der Cheap-Heuristik `chars/4 ≈ tokens`, dann gegen drei Schwellwerte des Kontextfensters geprüft:

| Mode | Default-Ratio | Anchor (verbatim erhalten) |
|---|---|---|
| SOFT | 40% | letzte 10 Messages |
| HARD | 85% | letzte 5 Messages |
| EMERGENCY | 95% | letzte 3 Messages |

Bei NONE: early return, kein Eingriff. Bei Treffer: compact → Messages rebuilden → LLM-Call. Failures werden gefangen, der Turn läuft trotzdem.

### Compaction-Run mechanisch

```
runTurn()
 ├─ buildPromptMessages()
 ├─ compactIfNeeded(messages, modelInfo)
 │   ├─ StrengthAwareSelector wählt aus:
 │   │   • STRENGTH:pinned → IMMER bewahrt
 │   │   • STRENGTH:strong → nur in EMERGENCY kompaktiert
 │   │   • normal/weak → kompaktiert
 │   │   • Anchor-Bereich (letzte K) → bewahrt
 │   ├─ callSummarizer(priorSummary, olderMessages)
 │   │   System-Prompt: "You are a conversation summarizer.
 │   │   Compact… neutral past tense, third person, ~30% length"
 │   │   Body: [date, prior_summary?, older_messages]
 │   ├─ save(MemoryDocument kind=ARCHIVED_CHAT)
 │   ├─ chatMessageService.markArchived(olderIds, memoryId)
 │   │   ↳ setzt archivedInMemoryId-Feld; KEINE Löschung
 │   ├─ memoryService.supersede(priorSummary, newMemory)
 │   │   ↳ alte Summary bekommt supersededAt
 │   └─ emit ChatMessageStatus.COMPACTION (UI-Side-Channel)
 └─ buildPromptMessages() noch mal — diesmal ohne archivierte
```

Wichtig: Die Originale werden **nicht gelöscht**. Sie kriegen nur `archivedInMemoryId` gesetzt. `ChatMessageService.activeHistory()` filtert die raus — die LLM sieht sie nicht mehr, der Audit-Trail bleibt aber erhalten.

### Re-Inject in den Context

`MemoryContextLoader.appendArchivedChatSummary()` holt die **neueste aktive** `ARCHIVED_CHAT`-Memory und spliced sie in den Memory-Block des System-Prompts:

```markdown
## Earlier Conversation (compacted)

[2026-06-25] USER wanted to implement feature X. ASSISTANT
suggested approach Y. Decided: use library Z. Open question…
```

Reihenfolge im Memory-Block:
1. Languages
2. Project Memory (`memory.*`-Settings)
3. Agent Document
4. Parent Context (bei Worker)
5. **➜ ARCHIVED_CHAT Summary**
6. RAG Auto-Inject

Statisch im System-Prompt, also vor dem Anthropic `cache_control`-Cut. Ein Compaction-Run bricht den Cache einmal — akzeptiert.

### Edge-Cases

**Auto-Pin der ersten USER-Message**: `ChatMessageService.maybeAutoPinOriginalTask()` tagged die erste USER-Message eines Processes automatisch mit `STRENGTH:pinned` (nur wenn nicht schon getaggt). Damit überlebt der ursprüngliche Auftrag jede Compaction-Stufe — das LLM verliert nie den Aufhänger.

**Sliding-Window vs. Range-Recompaction** — orthogonal:
- **Sliding** = automatisch, token-getriggert, hierarchische Summary-Verkettung (`priorSummary` fließt in nächsten Summarizer-Call ein).
- **Range** = vom User via Inbox-Offer bestätigt, explizites Zeitfenster, kein priorSummary, hinterlässt einen `RECOMPACTION:<topicLabel>`-Marker als SYSTEM-Message.

Beide nutzen denselben `markArchived`-Mechanismus, sind idempotent — ein Turn kann von beiden betroffen sein.

**Worker-Spawn-Vererbung** in `appendParentContext()`:
- **Same-project Worker**: Parent's neueste `ARCHIVED_CHAT`-Summary wird unter `### Parent Conversation Summary` injiziert. Der Worker hat den Konversationsstand des Parents.
- **Cross-project** (Trillian mit `allowsCrossProjectSpawn=true`): Nur Identity-Block (Name, Engine, Recipe, Title). Confidentiality-Cut — Parent-Summary bleibt versteckt.

## MongoDB-Schema

Drei Collections tragen die Pipeline: `chat_messages`, `memories`, `think_processes`. Die Compaction lebt von zwei Verbindungen — `ChatMessageDocument.archivedInMemoryId` zeigt auf die einrollende Summary, `MemoryDocument.sourceRefs[]` listet die eingerollten Original-Messages.

### Collection `chat_messages` (ChatMessageDocument)

`vance-shared/src/main/java/de/mhus/vance/shared/chat/ChatMessageDocument.java`

| Feld | Typ | Bedeutung |
|------|-----|-----------|
| `id` | String | MongoDB ObjectId |
| `tenantId` | String | Tenant-Anker |
| `sessionId` | String | `SessionDocument.sessionId` (Business-ID) |
| `thinkProcessId` | String | Mongo-ID von `ThinkProcessDocument` (Owner) |
| `role` | ChatRole | USER, ASSISTANT, SYSTEM |
| `content` | String | Message-Text (text-indexed für Suche) |
| `archivedInMemoryId` | String? | `MemoryDocument.id` wenn in Compaction gerollt |
| `tags` | Set\<String\> | `STRENGTH:pinned`, `TOOL_CALL:…`, `RECOMPACTION:…` — append-only |
| `meta` | Map\<String,Object\> | `actionType`, `prakToolLabels`, `kind`, `questionsAnswered` |
| `createdAt` | Instant | Erstellungszeitstempel |

**Indexes:**
- `tenant_session_process_time_idx`: `(tenantId, sessionId, thinkProcessId, createdAt)` — Hot-Path Chronologie
- `tenant_process_tags_time_idx`: `(tenantId, thinkProcessId, tags, createdAt DESC)` — Tool-Marker-Suche

**Lifecycle:** Archiviert ⇒ `archivedInMemoryId` gesetzt. Original bleibt lesbar (Audit, Range-Recompaction kann es nochmal anfassen).

### Collection `memories` (MemoryDocument)

`vance-shared/src/main/java/de/mhus/vance/shared/memory/MemoryDocument.java`

| Feld | Typ | Bedeutung |
|------|-----|-----------|
| `id` | String | MongoDB ObjectId |
| `tenantId` | String | Tenant-Anker |
| `projectId` | String | Pod-Affinität via Projekt (immer gesetzt) |
| `sessionId` | String? | null wenn projekt-weit |
| `thinkProcessId` | String? | null wenn breiter |
| `kind` | MemoryKind | `ARCHIVED_CHAT`, `SCRATCHPAD`, `PLAN`, `INSIGHT`, `OTHER` |
| `title` | String? | Label wie "Compaction 2026-04-26" |
| `content` | String | Summary-Body / Plan / Notizen |
| `sourceRefs` | List\<String\> | IDs der `ChatMessageDocument`s die zusammengefasst wurden |
| `metadata` | Map\<String,Object\> | mode (SOFT/HARD/EMERGENCY), provider, model, count, `supersededMemoryId` |
| `supersededByMemoryId` | String? | Verweis auf neuere Summary (Kompaktions-Kette) |
| `supersededAt` | Instant? | wann diese Memory durch eine neuere ersetzt wurde |
| `createdAt` | Instant | Erstellungszeitstempel |

**Indexes:**
- `tenant_process_kind_time_idx`: `(tenantId, thinkProcessId, kind, createdAt)` — Hot-Path für `activeByProcessAndKind`
- `tenant_session_kind_idx`: `(tenantId, sessionId, kind)`
- `tenant_project_kind_idx`: `(tenantId, projectId, kind)`

**Scope-Hierarchie:** Tenant → Project → Session → Process. Breitere Scopes sind Defaults; engere überschreiben (Compaction-Summaries sind immer process-gebunden).

### Enum `MemoryKind`

`vance-shared/src/main/java/de/mhus/vance/shared/memory/MemoryKind.java`

| Wert | Bedeutung |
|------|-----------|
| `ARCHIVED_CHAT` | Compaction-Summary; `sourceRefs` → archivierte Chat-Messages |
| `SCRATCHPAD` | Engine-interne Notizen (Entwürfe, Zwischenergebnisse) |
| `PLAN` | Aktiver/historischer Plan; Kompaktions-Kette via `supersededByMemoryId` |
| `INSIGHT` | Abgeleitetes Wissen (projektgebunden, Knowledge Graph) |
| `OTHER` | Fallback für Engine-spezifische Records |

### Referenz-Graph

```
ChatMessageDocument
  ├─ thinkProcessId ────→ ThinkProcessDocument.id
  └─ archivedInMemoryId ─→ MemoryDocument.id        (wenn kompaktiert)

MemoryDocument
  ├─ sourceRefs[] ──────→ ChatMessageDocument.id[]  (was eingeklappt wurde)
  ├─ thinkProcessId ────→ ThinkProcessDocument.id   (Owner-Process)
  ├─ sessionId ─────────→ SessionDocument.sessionId (Owner-Session)
  └─ supersededByMemoryId → MemoryDocument.id       (neuere Version)

ThinkProcessDocument
  └─ sessionId ─────────→ SessionDocument.sessionId
```

**Audit-Kette pro Compaction-Run:**

```
[Chat-Messages mit archivedInMemoryId=null]
        │
        ▼ compact()
[Neues MemoryDocument kind=ARCHIVED_CHAT, sourceRefs=[id1,id2,...]]
        │
        ▼ markArchived(ids, memoryId)
[Chat-Messages mit archivedInMemoryId=<memoryId>]   ← bleiben in Mongo
        │
        ▼ supersede(priorSummary, newMemory)
[Vorherige Summary bekommt supersededAt+supersededByMemoryId=<newMemory>]
```

**Query-Pfad beim Re-Inject** (`MemoryContextLoader.appendArchivedChatSummary`):

```
memoryService.activeByProcessAndKind(tenantId, processId, ARCHIVED_CHAT)
    → Filter: supersededAt IS NULL
    → Index: tenant_process_kind_time_idx
    → getLast() → neueste aktive Summary
    → append("## Earlier Conversation (compacted)\n\n" + content)
```

## Zentrale Dateien

- `CompactionTriggerService.java` — Schwellwert-Check pro LLM-Call
- `MemoryCompactionService.java` — Compaction-Run (Selector + Summarizer + Persist)
- `StrengthAwareSelector.java` — Strength-Tag-basierte Auswahl
- `MemoryContextLoader.java` — Replay-Inject in System-Prompt
- `ChatMessageService.java` — Auto-Pin + `markArchived` + `activeHistory`
- `EngineChatFactory.java` — Fix-Setup beim Process-Spawn
- `SystemPrompts.compose()` — Pro-Turn Pebble-Rendering
