# Vancetope — Memory Compaction

> Lange Sessions akkumulieren mehr Chat-History als jedes Modell-Kontext-Fenster fasst. Memory-Compaction faltet ältere Turns in eine **`ARCHIVED_CHAT`-Summary** und spielt diese in jedem nachfolgenden Prompt zurück — die LLM sieht weiterhin den roten Faden, ohne dass der Prompt explodiert. Diese Spec beschreibt **Trigger, Selektion, Persistenz, Replay und die Pinned-Konvention**, die garantiert dass kritische Messages keine Compaction überleben müssen weil sie sie nie betrifft.
>
> Siehe auch: [memory-knowledge-management](memory-knowledge-management.md) | [arthur-engine](arthur-engine.md) | [frankie-engine](frankie-engine.md) | [trillian-engine](trillian-engine.md) | [plan-mode](plan-mode.md) | `planning/archive/memory-compaction.md` | `planning/archive/topic-recompaction.md`

---

## 1. Zweck und Abgrenzung

**Problem.** Eine LLM-Engine, die im Chat-Modus lange läuft (Frankie-Coding-Session, Arthur-Plan-Session, Trillian-`void`-Loop), sammelt pro Turn USER- und ASSISTANT-Messages an. Ohne Eingriff überschreitet das Replay-Volume irgendwann das Context-Window des Modells — `tokensIn` rast Richtung 100 %, der nächste Call schlägt fehl oder die Kosten explodieren.

**Lösung.** Vor jedem LLM-Call prüft die Engine das Token-Volumen gegen Schwellwerte. Bei Überschreiten verdichtet `MemoryCompactionService` ältere Messages zu einer Summary und markiert die Originale als archiviert. `MemoryContextLoader` spielt die aktive Summary in den nächsten Prompt zurück. Die LLM verliert den Faden nicht.

**Was Compaction nicht ist:**

- **Kein User-sichtbares Vergessen.** Originale bleiben in `chat_messages` mit `archivedInMemoryId`-Pointer; sie sind über `history(...)` weiterhin lesbar (Audit, `history_search`-Tool).
- **Kein Persona-Memory.** Compaction summarisiert die Conversation, nicht "was der User mag". Persistente Profil-Facts gehören in den `_user_<login>`-Hub (siehe [memory-knowledge-management](memory-knowledge-management.md)).
- **Keine Topic-Sortierung.** Sliding-Window arbeitet rein chronologisch / strength-basiert. Der **Range-Recompaction-Pfad** (§3.2) ist die topic-bewusste Alternative bei Plan-Completion.

---

## 2. Datenmodell

Eine Compaction lebt als spezielles Memory-Dokument:

| Feld | Wert |
|---|---|
| `kind` | `ARCHIVED_CHAT` (Enum in `MemoryKind`) |
| `tenantId` / `projectId` / `sessionId` / `thinkProcessId` | Scope der zusammengefassten Conversation |
| `content` | LLM-erzeugte Summary über den verdichteten Bereich |
| `sourceRefs` | IDs der archivierten `ChatMessageDocument`-Rows |
| `metadata.compactedMessages` | Anzahl verdichteter Messages |
| `metadata.provider` / `metadata.model` | Welcher LLM die Summary erzeugt hat |
| `metadata.supersededMemoryId` | Bei hierarchischer Compaction: ID der älteren `ARCHIVED_CHAT`-Row, die jetzt retired ist |
| `metadata.recompaction` | `true` für den Range-Pfad (sonst absent) |
| `metadata.topicLabel` | Range-Pfad: vom Plan vergebener Topic-Name |
| `metadata.rangeFromAt` / `metadata.rangeToAt` | Range-Pfad: Zeitfenster der Kompaktion |
| `supersededAt` | Auf den Zeitpunkt der nächsten Compaction gesetzt — danach ist die Row nicht mehr aktiv |

Die Original-`ChatMessageDocument`-Rows bekommen `archivedInMemoryId` auf die ID des neuen `ARCHIVED_CHAT`-Memory gesetzt:

- `ChatMessageService.history(...)` liefert sie weiter (Audit / Debug / Trace).
- `ChatMessageService.activeHistory(...)` filtert sie raus — das ist der LLM-Replay-Pfad. Die LLM sieht nur die Summary plus die jüngsten unarchivierten Messages.
- `history_search` / `history_recall`-Tools (siehe process-history-search) finden sie über Tags und Volltext.

`markArchived(messageIds, memoryId)` ist idempotent — eine Message, die bereits einen `archivedInMemoryId` trägt, wird vom zweiten Pfad übersprungen.

---

## 3. Compaction-Pfade

Zwei orthogonale Pfade, beide schreiben dasselbe Datenmodell:

### 3.1 Sliding-Window-Pfad (automatisch, größenbasiert)

`MemoryCompactionService.compactIfNeeded(process, config, outgoingPrompt, modelInfo)` läuft am Anfang eines Turns. Sie schätzt das Token-Volumen des outgoing Prompts (`compactionTriggerService.estimateTokens`, cheap chars/4-heuristik) und vergleicht gegen drei Schwellwerte aus `PrakProperties`:

| Schwelle | Default | Verhalten | Anchor (verbatim) |
|---|---|---|---|
| `compactionSoftThreshold` | 0.40 | SOFT — nur Hinweis / Inbox-Offer; Selector spart NORMAL+STRONG+PINNED | `softAnchor` (10) |
| `compactionHardThreshold` | 0.85 | HARD — erzwungene Compaction; Selector spart STRONG+PINNED | `hardAnchor` (5) |
| `compactionEmergencyThreshold` | 0.95 | EMERGENCY — letzter Ausweg; Selector spart **nur** PINNED | `emergencyAnchor` (3) |

Unterhalb von 0.40 → `CompactionMode.NONE`, no-op. Im NONE-Fall macht die Engine den LLM-Call direkt mit der ungekürzten History.

Die **Anchor** ist die Menge der letzten K Messages, die *immer* verbatim bleiben — unabhängig von Strength-Tag. Sie ist der "frische Kontext" eines Turns. `keepRecent` (Default 10) wird beim Selektions-Start zusätzlich als Mindest-Schranke geprüft: wenn `active.size() ≤ keepRecent`, ist die Compaction von vornherein ein No-Op (es gibt nichts vor der Anchor zu falten).

**Selektion via [StrengthAwareSelector](#52-selector-schutz):**

| Strength | SOFT | HARD | EMERGENCY |
|---|---|---|---|
| `STRENGTH:pinned` | stay | stay | stay |
| `STRENGTH:strong` | stay | stay | compact |
| `STRENGTH:normal` (oder absent + substantive) | stay | compact | compact |
| `STRENGTH:weak` (oder absent + trivial) | compact | compact | compact |

"trivial" = die Message matcht `TrivialPatterns.isAck` oder `isSelfNarration` — der Optimistic-Fallback wenn kein expliziter Tag gesetzt ist und Prak nicht aktiv war.

**Summarizer.** `callSummarizer(process, config, priorSummary, older)` ruft den konfigurierten ChatModel (gleiche Recipe-Modellwahl wie die Engine selbst nutzt) mit zwei Inputs: (a) die bisherige aktive `ARCHIVED_CHAT`-Summary falls vorhanden (Hierarchie-Kette), und (b) die zu archivierenden Messages. Output: eine neue Summary, die beide kombiniert. Damit wächst die Summary über mehrere Compaction-Runs **kontrolliert** weil der Summarizer-Prompt selbst zur Kürzung auffordert; sie wächst aber nicht unbegrenzt — `compactionMaxSourceChars` deckelt den Input.

**Persistenz-Reihenfolge:**

1. Neues `ARCHIVED_CHAT`-Memory speichern.
2. `markArchived(olderIds, savedMemoryId)` auf den selektierten Chat-Rows.
3. Falls eine prior aktive Summary existierte: `memoryService.supersede(priorId, newId)` — alt wird inaktiv, Audit-Kette über `supersededByMemoryId` bleibt navigierbar.

Wenn Schritt 2 fehlschlägt, bleiben die Chat-Rows un-archiviert; der nächste Turn versucht es neu. Wenn Schritt 3 fehlschlägt, gibt es kurz zwei aktive Summaries — `MemoryContextLoader.appendArchivedChatSummary` nimmt in dem Fall die neueste via `getLast()`.

**Client-sichtbares Signal.** `ChatMessageStatus.COMPACTION` wird über den Progress-Channel emittiert — die Web-UI rendert einen `[compaction]` Status-Stitch im Chat-Verlauf, damit der User sieht "hier hat Vancetope den Faden zusammengefasst".

### 3.2 Range-Recompaction-Pfad (Plan-Mode-Hook, opt-in)

`MemoryCompactionService.compactRange(process, fromCreatedAt, toCreatedAt, topicLabel)` verdichtet einen **expliziten Zeitbereich** statt der ältesten N Turns — ein Sub-Topic-Block, den der User aktiv abgeschlossen hat.

**Trigger:** das letzte Todo eines Plans flippt auf `COMPLETED`, vor dem `MODE:plan`-Marker liegen ≥ 2 USER-Turns über andere Themen → `PlanModeService.maybeOfferRecompaction` postet ein Inbox-Item (`type=APPROVAL`, Tag `RECOMPACTION_OFFER`). Akzeptiert der User, ruft `RecompactionOfferAnsweredListener` `compactRange` mit den im Payload gespeicherten Range-Koordinaten auf.

**Zusätzlich zum normalen Compaction-Schreiben** fügt der Range-Pfad einen `SYSTEM`-Marker mit Tag `RECOMPACTION:<topicLabel>` am Range-Ende in `chat_messages` ein — er steht im Chat sichtbar als Topic-Stitch, anders als die Sliding-Window-Compaction die nur die Originale archiviert und auf den Replay-Block (§4.1) angewiesen ist.

Trigger ist semantisch (Topic-Abschluss), zielt auf **Fokus** statt Größe. Funktioniert engine-agnostisch dank shared `PlanModeService`.

Details: [plan-mode](plan-mode.md) §15, `planning/archive/topic-recompaction.md`.

### 3.3 Verhältnis der zwei Pfade

Beide sind **orthogonal und nicht-konkurrierend:**

- Sliding-Window läuft auch wenn kein Plan im Spiel ist (reine Lang-Session-Hygiene).
- Range läuft nur bei Plan-Completion mit Vorgeschichte — User-bestätigt.
- Beide nutzen dieselbe Persistenz (`ARCHIVED_CHAT`-Memory + `archivedInMemoryId`). Ein Turn kann theoretisch von beiden Pfaden archiviert werden; `markArchived` ist idempotent.

---

## 4. Prompt-Integration

Compaction ohne Replay wäre *de-facto-Vergessen*: die Summary läge in Mongo, aber die LLM würde sie nie sehen. `MemoryContextLoader` injiziert sie deshalb in jedem Turn.

### 4.1 Summary-Replay

`MemoryContextLoader.appendArchivedChatSummary(sb, process)` läuft als Teil von `composeBlock(process, userQuery)` zwischen Client-Agent-Doc und RAG-Auto-Inject. Implementierung:

1. `memoryService.activeByProcessAndKind(tenantId, processId, ARCHIVED_CHAT)` — Sortierung ASC by `createdAt`.
2. Wenn leer → no-op.
3. Sonst: nimm `list.getLast()` (neueste aktive Summary).
4. Hänge unter `## Earlier Conversation (compacted)` an den Memory-Block.

| Regel | Verhalten |
|---|---|
| Pro Process höchstens eine aktive Summary | `supersede()` retiriert ältere Rows beim nächsten `compact()`. In stabilem Zustand liefert `activeByProcessAndKind` maximal eine Row. Bei Race auf zwei: `getLast()` nimmt die neuere. |
| Sichtbar in jedem Turn | Lebt im statischen System-Prompt-Block — wird in der Anthropic-Prompt-Cache-Strategie *vor* dem `cache_control`-Cut platziert. Ein Compaction-Update bricht den Cache einmal; pro Compaction ein Cache-Reset ist akzeptabel. |
| Audit-Pfad unangetastet | Keine `chat_messages`-Mutationen — der Replay-Block existiert nur im in-memory Prompt-Bau. `history(...)` / `activeHistory(...)` bleiben unverändert. |
| Hierarchie ist transparent | Bei mehreren Compactions in einer Session sieht die LLM immer die *aktuelle* (hierarchisch verdichtete) Summary, nicht eine Kette alter Summaries — `supersede()` retiriert die Vorgänger. |

### 4.2 Worker-Spawn-Kontext-Vererbung

`MemoryContextLoader.appendParentContext(sb, process)` ergänzt einen `## Parent Context`-Block wenn `process.parentProcessId != null`. Ein neu gespawnter Worker ist sonst komplett blind für die Mission seines Parents (eigener `processId` → eigene leere `chat_messages`-Sicht).

Implementierung:

1. `thinkProcessService.findById(parentProcessId)`. Bei Exception oder Empty → graceful skip.
2. Identity-Block immer: Parent-Name, Recipe, Engine, Title.
3. **Confidentiality-Cut** auf `process.projectId == parent.projectId`:
   - **Same-project Worker** bekommen zusätzlich die aktive `ARCHIVED_CHAT`-Summary des Parents unter `### Parent Conversation Summary`. Damit kann der Worker mit Kontext arbeiten, ohne den Parent nach Goals fragen zu müssen.
   - **Cross-project Worker** (`allowsCrossProjectSpawn=true`-Engines wie [Trillian-Control](trillian-engine.md)) sehen **ausschließlich** die Identity. Die Parent-Summary bleibt im Parent-Projekt — `activeByProcessAndKind` wird gar nicht erst gefeuert. Workers die mehr Kontext brauchen, kriegen ihn explizit als `goal`-Parameter beim Spawn.

| Szenario | Identity-Block | Parent-Summary |
|---|---|---|
| Same-project Frankie-Worker mit aktiver Parent-Summary | ✓ | ✓ |
| Same-project Frankie-Worker ohne Parent-Summary | ✓ | (keine vorhanden) |
| Cross-project Trillian-Worker | ✓ | ✗ (Confidential) |
| Parent verwaist (`findById` empty) | ✗ | ✗ (graceful skip) |
| Mongo-Down beim Lookup | ✗ | ✗ (Exception geschluckt) |

Defensive Rendering: fehlende Felder (`name`, `recipeName`, `thinkEngine`) werden als `?` gerendert — niemals `null` im Prompt.

---

## 5. Pinned-Konvention

PINNED-Messages überleben **jede** Compaction-Stufe inkl. EMERGENCY. Die Konvention für das Tag und die Auto-Pin-Regel:

### 5.1 Tag-Format

Strength-Tags folgen dem Format `STRENGTH:<lowercase-enum>` aus `SpanStrength.tag()`:

- `STRENGTH:weak` — Compaction first, 5-Turn-TTL im Working-Buffer
- `STRENGTH:normal` — Default für substantive Messages, 20-Turn-TTL
- `STRENGTH:strong` — Wichtige Items / Hot-Path, 50-Turn-TTL
- `STRENGTH:pinned` — Compaction-immun, **never derived** — nur explizit gesetzt

Quellen für das `STRENGTH:pinned`-Tag:

| Quelle | Mechanismus |
|---|---|
| Auto-Pin der ersten USER-Message | Server-Default (§5.3) |
| Recipe / Engine-Policy beim Spawn | Vor `chatMessageService.append(...)` direkt im `tags`-Set |
| Prak-Side-Channel-Output | Wenn `sideChannelEnabled=true` — derzeit **off by default** |
| User-explizites `/pin` | Folge-Strecke, noch nicht implementiert |

### 5.2 Selector-Schutz

`StrengthAwareSelector.shouldCompact()` Z.81: `if (s == SpanStrength.PINNED) return false;` — als erste Bedingung, vor jeder Mode-Logik. PINNED gilt in SOFT, HARD und EMERGENCY gleichermaßen sakrosankt.

### 5.3 Auto-Pin der ersten USER-Message

`ChatMessageService.maybeAutoPinOriginalTask(message)` wird aus `append(...)` direkt vor `repository.save` gerufen und setzt `STRENGTH:pinned` iff alle Bedingungen gelten:

1. `message.role == ChatRole.USER`
2. `tenantId` und `thinkProcessId` sind gesetzt
3. **Kein** `STRENGTH:*`-Tag bereits auf der Message — Caller-Override gewinnt (eine bewusste `STRENGTH:weak`-Wertung wird nie überschrieben)
4. `mongoTemplate.exists(...)` zeigt: noch **keine** Row für diesen `thinkProcessId` — die User-Message ist die erste, also per Definition der Original-Auftrag

Ein Mongo-`exists`-Round-Trip pro USER-Message-Append (cheap). Race-tolerant: zwei parallele USER-Appends, die beide eine leere History sehen, pinnen beide — harmlos, beide bleiben in der Compaction unverbrannt.

Short-Circuit-Reihenfolge: Role-Check → Tag-Check → erst dann der Mongo-Query. ASSISTANT/SYSTEM-Messages oder Messages mit explizitem STRENGTH-Tag kosten nichts extra.

### 5.4 Prak-Side-Channel (informativ, derzeit off)

Wenn `PrakProperties.sideChannelEnabled=true` aktiviert wird (heute Default `false` mit Begründung "burns tokens ohne aktiven Memory-Consumer"), läuft die `PrakService`-Analyse über jede Message und schreibt `STRENGTH:*`-Tags basierend auf Item-Importance und Hot-Path-Markern.

Mit `PrakProperties.inlineOnCompaction=true` (heute Default `false`) feuert Prak zusätzlich **direkt vor** einer HARD-Compaction, damit der Selektor frische Tags sieht statt sich auf den Optimistic-Fallback (`TrivialPatterns`) zu verlassen.

Diese Beschreibung ist informativ — die Standard-Compaction in Vancetope läuft ohne Prak, gestützt auf Auto-Pin (§5.3) plus `StrengthAwareSelector`'s Optimistic-Fallback für unrated Messages.

---

## 6. Engine-Teilnahme

Welche Engines am Sliding-Window-Pfad teilnehmen (`composeBlock` + `compactIfNeeded` aufrufen) und welche nicht:

| Engine | Teilnahme | Begründung |
|---|---|---|
| [Arthur](arthur-engine.md) | ✓ | Chat-Host, lange Sessions |
| [Eddie](eddie-engine.md) | ✓ | Chat-Host, lange Sessions |
| Ford | ✓ | Eigene Sessions mit Memory-Block |
| [Frankie](frankie-engine.md) | ✓ | Pi-style endless-by-design |
| [Trillian-Control](trillian-engine.md) | ✓ | Agentic Control-Loop, akkumuliert Chat-History |
| [Trillian-User](trillian-engine.md) | ✓ | Nature `void` User-Loop, läuft autonom über viele Turns |
| Marvin | ✗ | Tree-of-Nodes-Architektur, per-Node-Prompts ohne Chat-History |
| Zaphod | ✗ | Single-shot Synthesizer, eigener `LanguageContextResolver` |
| Vogon / Slartibartfast / Hactar / Jeltz / Agrajag | n/a | Kein dauerhafter LLM-Loop — Helper / Script-Executor / LightLlmService |

**Wer am Pfad teilnimmt**, ruft in `runTurn` (oder Äquivalent) am Turn-Start:

```java
List<ChatMessage> messages = buildPromptMessages(process, chatLog, …);
CompactionResult cr = memoryCompactionService.compactIfNeeded(
        process, bundle.primaryConfig(), messages, modelInfo);
if (cr.compacted()) {
    messages = buildPromptMessages(process, chatLog, …);  // rebuild
}
```

Und in `buildPromptMessages` hängt der System-Prompt einen Memory-Block aus `MemoryContextLoader.composeBlock(process)` an — dort sitzen Languages, Agent-Doc, ARCHIVED_CHAT-Replay, Parent-Context und RAG-Auto-Inject in einer Kette.

---

## 7. Tunables

Alle Werte in `PrakProperties` (`vance.prak.*`):

| Property | Default | Wirkung |
|---|---|---|
| `compactionSoftThreshold` | 0.40 | SOFT-Trigger-Quote `tokensIn / contextWindow` |
| `compactionHardThreshold` | 0.85 | HARD-Trigger-Quote |
| `compactionEmergencyThreshold` | 0.95 | EMERGENCY-Trigger-Quote |
| `compactionKeepRecent` | 10 | Mindest-Schranke unter dem `active.size()` keine Compaction läuft |
| `softAnchor` / `hardAnchor` / `emergencyAnchor` | 10 / 5 / 3 | Anzahl Messages am Ende, die in jedem Modus verbatim bleiben |
| `compactionMaxSourceChars` | (siehe Code) | Cap auf Summarizer-Input-Größe, schützt vor Modell-Window-Overflow im Summarizer-Call selbst |
| `sideChannelEnabled` | false | Master-Switch für Prak (Strength-Tagging-Analyzer). Off by default — "burns tokens ohne aktiven Memory-Consumer" |
| `inlineOnCompaction` | false | Wenn Prak an ist: zusätzlich vor jeder HARD-Compaction inline laufen lassen für frische STRENGTH-Tags |

Override per `application.yml`:

```yaml
vance:
  prak:
    compactionHardThreshold: 0.75   # früher kompakten
    compactionKeepRecent: 6         # tieferes Schneiden zulassen
```

Cascade-Override (Tenant-/Project-spezifisch) ist über das Standard-Settings-System möglich; siehe [settings-system](settings-system.md).

---

## 8. Verhältnis zu anderen Strecken

- **[RAG / Knowledge-Graph](memory-knowledge-management.md) §5.** RAG indiziert kuratierte Memory-Documents für Themen-Suche; Compaction faltet Chat-History. Beide schreiben in `MemoryDocument`, aber unter unterschiedlichen `kind`-Werten — RAG-Index nutzt `KNOWLEDGE` / `FACT`, Compaction `ARCHIVED_CHAT`. Sie konkurrieren nicht.
- **[Plan-Mode](plan-mode.md) §15.** Der Range-Recompaction-Pfad (§3.2) hängt am Plan-Completion-Hook. Sliding-Window läuft unabhängig davon — wer keinen Plan-Mode nutzt, profitiert nur vom automatischen Pfad.
- **[Inbox](user-interaction.md).** SOFT-Trigger postet kein Inbox-Offer im Standard-Pfad; HARD und EMERGENCY laufen still. Die einzige Inbox-Schnittstelle ist `RECOMPACTION_OFFER` aus dem Range-Pfad (§3.2).
- **Process-History-Search.** Erlaubt der LLM, archivierte Originale on-demand wieder zu lesen — der Replay-Block (§4.1) reicht für Faden-Wahrung; wenn die LLM ein konkretes Detail braucht, geht sie über `history_search`.

---

## 9. Beobachtbarkeit

Micrometer-Counter (alle low-cardinality):

- `vance.memory.compaction{mode}` — pro Compaction inkrementiert, Tag-Wert `soft` / `hard` / `emergency` / `range`.
- `vance.memory.compaction.messages{mode}` — DistributionSummary über die Anzahl archivierter Messages pro Run.
- Log-Lines auf `INFO` mit Pattern `Frankie.turn id='…' compaction (turn-start) ok: N msgs → C chars (memory='…')` (Engine-präfixiert für Grep).

Web-UI: pro Compaction ein `[compaction]`-Status-Stitch im Chat-Verlauf (`ChatMessageStatus.COMPACTION` Side-Channel-Event).

Mongo-Audit: `db.memories.find({kind: "ARCHIVED_CHAT", thinkProcessId: …}).sort({createdAt: -1})` liefert die ganze Compaction-Kette eines Prozesses; aktive Rows haben `supersededAt == null`.

---

*Siehe auch: [memory-knowledge-management](memory-knowledge-management.md) | [arthur-engine](arthur-engine.md) | [frankie-engine](frankie-engine.md) | [trillian-engine](trillian-engine.md) | [plan-mode](plan-mode.md) | [recipes](recipes.md)*
