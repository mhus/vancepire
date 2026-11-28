# Memory-Compaction — Replay statt Vergessen

> Heute archiviert die sliding-window-`MemoryCompactionService.compact()`
> alte Chat-Messages in eine `ARCHIVED_CHAT`-Memory, **aber niemand
> spielt diese Summary wieder in den nächsten Prompt zurück**. Das LLM
> sieht nach jeder HARD-Compaction nur noch die letzten ~10 Messages —
> die Conversation davor ist *de facto* vergessen, die Summary liegt
> unbenutzt in Mongo. Bei einem Frankie-Worker-Spawn ist die Lage noch
> krasser: der Worker startet mit komplett leerem Chat-Log, auch wenn
> der Parent gerade 50 Turns Conversation hatte.
>
> Diese Strecke gibt dem Compaction-Output einen Replay-Pfad zurück in
> den Prompt, ergänzt einen Erbe-Pfad für Worker-Spawns, schiebt Tool-
> Result-Elision als preiswertere First-Line-Defense davor und macht
> das Ganze engine-übergreifend.
>
> Stand: 2026-06-25. Auslöser: Session `sess_615bd03ad93b…` (`coding`-
> Recipe, glm-5.2 mit 131k-Window) hängt nach einer HARD-Compaction um
> 08:34:27 bei 88 % `tokensIn` fest — von 13 Chat-Messages sind 7
> archiviert, die 6 aktiven machen aber nur ~3 % des Prompts aus. Die
> Compaction-Summary (3253 Chars) wird nicht in den Prompt geschrieben.

---

## 1. Status quo — was passiert mechanisch

`FrankieEngine.runTurn` Z.296 baut die Message-Liste so:

1. `buildPromptMessages(process, chatLog, extras, …)`
   - Engine-Default-Prompt + Recipe-Overlay (via `SystemPromptComposer`)
   - `MemoryContextLoader.composeBlock(process)`: Languages, `memory.*`-
     Settings, Agent-Document, Client-Agent-Doc (CLAUDE.md), RAG-
     Auto-Inject — **kein** `ARCHIVED_CHAT`.
   - Skills, Date-Block, Reduced-TodoList
   - **Persisted Active-History**: `chatLog.activeHistory(tenantId,
     sessionId, processId)` — filtert alle Messages mit gesetztem
     `archivedInMemoryId` raus.
   - Inbox-Extras.

2. `memoryCompactionService.compactIfNeeded(process, config, messages,
   modelInfo)` evaluiert `tokensIn / contextWindowTokens` gegen
   `PrakProperties.compactionSoftThreshold` (0.40) /
   `compactionHardThreshold` (0.85) / `compactionEmergencyThreshold`
   (0.95).

3. Bei HARD/EMERGENCY ruft `compact()`:
   - `StrengthAwareSelector.selectForCompaction(active, mode)` wählt
     ältere Messages aus (behält `keepRecent=10` + PINNED/STRONG).
   - `callSummarizer(process, config, priorSummary, older)` erzeugt
     eine neue Summary; alte Summary wird via
     `memoryService.supersede(...)` gemarkt.
   - Selektierte Messages bekommen `archivedInMemoryId` gesetzt
     (`chatMessageService.markArchived(olderIds, saved.getId())`).
   - Ein `ChatMessageStatus.COMPACTION`-Side-Channel-Event geht an die
     UI.
   - **Keine** SYSTEM-Marker-Message in `chat_messages` (anders als
     `compactRange()` Z.395-405, das einen Marker für Topic-Recompaction
     einfügt).

4. Bei `compacted()=true` baut Frankie den Prompt neu via
   `buildPromptMessages` — und da `MemoryContextLoader` die Summary
   nicht kennt und `activeHistory()` die archivierten Messages
   rausfiltert, **fehlt die Summary im neuen Prompt komplett**.

### Konkret für die Beobachtungs-Session

```
Active chat_messages (nach Compaction um 08:34:27):
  07:59:42 USER       (6 chars)         "Frage 1"  ─┐
  08:01:43 ASSISTANT  (8451 chars)      tool_calls │
  08:03:58 USER       (49 chars)        "Frage 2"  │  6 Messages
  08:10:58 ASSISTANT  (3350 chars)      tool_calls │  ~15.7 KB
  08:28:07 USER       (145 chars)       "Frage 3"  │  ~4 k Token
  08:36:25 ASSISTANT  (3708 chars)      tool_calls ┘

Archiviert (7 Messages, archivedInMemoryId gesetzt):
  → Memory "Compaction 2026-06-25T08:34:27" (3253 chars Summary)
                                              ↑ liegt in Mongo,
                                              ↑ wird nirgends gelesen
```

Tatsächliche LLM-Input-Tokens: ~115 k = 88 %. Davon 97 % System-Prompt
+ Tools + Manuals + Kit-Content. Compaction kann nichts mehr stripen,
weil `compact()` bei `active.size() ≤ keepRecent(=10)` no-op'ed (Z.142
in `MemoryCompactionService`). Effekt: HARD-Trigger feuert auf jedem
Turn, lehnt jedes Mal ab.

### Worker-Spawn-Pfad

`FrankieEngine.buildPromptMessages` ruft `chatLog.activeHistory(tenantId,
sessionId, processId)` — gefiltert auf den **eigenen** `processId`.
Ein Worker (`parentProcessId != null`) hat per Definition keine eigenen
historischen `chat_messages`; er sieht ausschließlich die Kickoff-
Message + Inbox-Extras. Der Parent-Process-Kontext (samt seiner
laufenden Summary) ist unsichtbar.

Für Arthur als Session-Primary funktioniert das, weil Arthur typisch
auf einem stabilen Chat sitzt; für Frankie-Worker im Pi-Style ist es
absichtlich knapp gehalten — aber heute ist es *zu* knapp: nicht mal
ein Hinweis auf den Parent-Prozess oder dessen aktuelle Mission.

---

## 2. Ziel

Nach einer Compaction soll das LLM weiterhin den groben Konversations-
faden sehen, ohne dass das Window erneut volläuft. Konkret:

- **Replay**: ARCHIVED_CHAT-Summary erscheint im nächsten Prompt als
  fester, gepinnter Block — direkt nach dem System-Prompt-Memory-Block,
  vor der Active-History.
- **Hierarchie**: bei der nächsten HARD-Compaction wird die alte
  Summary zur Eingabe für den Summarizer (passiert bereits via
  `priorSummary`-Pfad Z.175-178); der Replay-Block zeigt immer die
  *aktive* Summary, supersedete sind raus.
- **Worker-Erbe**: ein Frankie-Worker erbt eine kompakte Kontext-
  Notiz vom Parent — Parent-Prozess-Name, dessen aktive Summary (wenn
  vorhanden), und Pointer auf die wichtigsten archivierten Memories.
  Kein 1:1-Erben der vollen Parent-Conversation.
- **Token-First-Aid**: Tool-Result-Elision als separater Pfad vor
  Compaction, der den größten Brocken (file_read / exec_run / file_grep
  mit hunderten Output-Zeilen) im Active-History angreift, ohne die
  Reasoning-Spur zu summarizen.
- **Engine-Übergriff**: die Strecke ist Sache von `MemoryCompactionService`
  + `MemoryContextLoader`, nicht von einer einzelnen Engine. Arthur /
  Eddie / Ford / Marvin / Frankie erben automatisch.

---

## 3. Streckenüberblick

Vier Strecken, in Reihenfolge sinkender Kritikalität / steigender
Komplexität:

| # | Strecke | Effekt | Aufwand |
|---|---------|--------|---------|
| 1 | Summary-Replay | Compaction wird sinnvoll | klein |
| 2 | Tool-Result-Elision | Größter Token-Hebel bei Coding-Agents | mittel |
| 3 | Worker-Spawn-Kontext | Workers wissen wenigstens worum's geht | klein |
| 4 | Engine-Cascade + Pinned-Audit | Konsistenz, keine Engine-Sondernudeln | mittel |

§4-§7 detaillieren je eine Strecke. §8 sortiert die Reihenfolge.

---

## 4. Strecke 1 — Summary-Replay

### Designentscheidung

Zwei Varianten denkbar:

**Variante A** — `MemoryContextLoader` lädt das aktive
`ARCHIVED_CHAT`-Memory pro Turn und hängt es als Markdown-Section in
den Memory-Block. Tut nichts an `chat_messages`. Einziger Touchpoint:
`composeBlock(...)` + neue Methode `appendArchivedChatSummary(sb,
process)`.

**Variante B** — `MemoryCompactionService.compact()` fügt zusätzlich
zum Archivieren einen `SYSTEM`-Role-Marker mit der Summary in
`chat_messages` ein (analog `compactRange()` Z.395-405). Dann taucht
die Summary automatisch in `activeHistory()` auf, ohne dass die Engines
oder `MemoryContextLoader` etwas wissen müssen.

**Empfehlung: Variante A.** Begründung:

- Sauber getrennt: persistierte Conversation bleibt unverändert; nur
  der Prompt-Bau injiziert die Summary. Audit-Pfade
  (`chatMessageService.history(...)`-Endpunkt) sehen weiterhin die
  echten Messages.
- Wenn die Summary supersedet wird (neue Compaction), zeigt der
  Replay-Block automatisch nur die aktuelle aktive — keine Marker-
  Spam-Reihen in der UI-Scrollback.
- Variante B koppelt Compaction an Chat-Message-Schreibwege; bei
  Recompaction-Verschachtelung (Topic-Recompaction + sliding-window)
  müsste man Marker-Stacking sortieren.

Variante A ist isolierter und reversibler.

### Code-Änderung

**`MemoryContextLoader.composeBlock(...)`** — neuer Append:

```java
private void appendArchivedChatSummary(
        StringBuilder sb, ThinkProcessDocument process) {
    if (process.getTenantId() == null || process.getId() == null) return;
    List<MemoryDocument> active = memoryService.activeByProcessAndKind(
            process.getTenantId(), process.getId(), MemoryKind.ARCHIVED_CHAT);
    if (active.isEmpty()) return;
    MemoryDocument summary = active.getLast();  // newest active
    String body = summary.getContent();
    if (body == null || body.isBlank()) return;
    if (sb.length() > 0) sb.append('\n');
    sb.append("## Earlier Conversation (compacted)\n\n");
    sb.append(body);
    sb.append("\n");
}
```

Eingehängt in `composeBlock(...)` zwischen `appendClientAgentDoc(...)`
und `appendRagAutoInject(...)`. Dependency: `MemoryService` ist bereits
im Konstruktor verfügbar — kein neuer Spring-Wire nötig (verify beim
Implementieren).

**Token-Budget**: heutige Summaries sind ~3-5 KB. Bei einem 131k-
Window: ~1 % des Budgets. Bei hierarchischer Re-Summarizing (alte
Summary + neue Messages → neue Summary) wächst die Summary nicht
unbegrenzt — `callSummarizer(...)` kürzt selbst auf
`compactionMaxSourceChars` (`PrakProperties`-Default, im Code via
`getCompactionMaxSourceChars()` referenziert).

**Cache-Verhalten**: der Memory-Block kommt aktuell als Teil von
`base = ... + "\n\n" + memoryBlock` und wandert in eine *statische*
`SystemMessage` (Z.708-710 in Frankie). Damit ist der Replay-Block
**vor** dem `cache_control`-Cut, der vor dem dynamischen Date-Block /
TodoList sitzt. Folge: Summary-Wechsel bricht den Cache. Das ist
hinnehmbar — Compaction passiert nicht jeden Turn; pro Compaction ein
Cache-Reset ist OK. Falls das später relevant wird, kann der Replay-
Block auf eine eigene `VanceSystemMessage.dynamic(...)` umgezogen werden
(Anthropic-Cache-Cut wandert davor — siehe `specification/public/
prompt-caching.md`).

### Tests

- Unit: `MemoryContextLoaderTest.appendArchivedChatSummary_*` —
  no-active / single-active / multiple-active-picks-newest.
- AI-Test in `qa/ai-test/`: `MemoryCompactionReplayAiTest`. Aufbau:
  Frankie-Session, 30 forcierte Turns mit dummy-`exec_run`, Compaction
  erzwingen, eine Frage stellen, die nur durch Zugriff auf eine alte
  USER-Message beantwortbar ist (z.B. "Was war meine erste Frage in
  diesem Chat?"). Vorher: falsche Antwort. Nachher: richtige Antwort.

### Risiken

- Summary kann irreführend sein (LLM-Halluzination im Summarizer-Call).
  Mitigation: der Hierarchie-Pfad ist bereits da — neue Summary nutzt
  alte Summary + neue Messages, also keine Drift von Null. Plus:
  Setting `memory.compaction.summaryStyle` für User-Override des
  Summarizer-Prompts (out-of-scope dieser Strecke, in einer separaten
  planning).
- User-Verwirrung "warum redet Vance über alten Kram, der ist doch
  raus" — der Replay-Block kriegt `## Earlier Conversation (compacted)`
  als klaren Marker. Falls weiter unklar: spätere Verfeinerung via
  Setting `memory.compaction.replay.enabled` (Default `true`).

---

## 5. Strecke 2 — Tool-Result-Elision

### Befund

In der Beobachtungs-Session sind die drei aktiven ASSISTANT-Messages
3.3 / 3.7 / 8.5 KB groß — das sind nicht Reasoning-Texte, das sind
tool_call-Bündel mit `RESOURCE:CLIENT_FILE:...`-Tags. Bei `coding`-
Recipes ist das Standard: jeder file_read / file_grep / exec_run
hinterlässt einen massiven Output, der in `chat_messages` (mit
zugehöriger `ToolMessage`) landet. Über 20 Turns akkumulieren sich
schnell 80-100 k Token rein aus alten Tool-Results.

History-Compaction summarized das auf einen Bruchteil — aber nicht
strukturerhaltend. Eine bessere Frühmaßnahme: ältere Tool-Results
direkt durch einen Stub ersetzen, ohne die Conversation zu summarizen.

### Mechanik

Ein neuer Service `ToolResultElisionService` läuft *vor* dem
Compaction-Trigger im Turn-Start:

```
für jede ToolMessage in der Active-History, älter als T_keep_full
und größer als N_max_chars:
  wenn nicht PINNED:
    Ersetze content durch:
      "[elided: tool=<toolName>, originalChars=<n>, ts=<iso>]"
    Setze tag ELIDED_TOOL_RESULT
```

Implementierung:

- Neuer `ChatMessageService.elideToolResult(messageId, stub)` —
  schreibt `content` neu, setzt Tag, lässt `archivedInMemoryId` leer.
- Hook in den Engines: vor `compactIfNeeded(...)` ein
  `toolResultElisionService.elideIfNeeded(process, messages, modelInfo)`.
  Eingebaut zentral über eine neue Method-Convenience `prepareTurn(...)`
  am `MemoryCompactionService`, die Elision + Compaction zusammen
  macht — Engines rufen nur eine Stelle.

### Heuristik

Defaults (in `PrakProperties` erweitern):

| Property | Default | Bedeutung |
|----------|---------|-----------|
| `toolResult.elide.keepRecentTurns` | 5 | Tool-Results der letzten 5 Turns bleiben verbatim |
| `toolResult.elide.maxCharsPerResult` | 4000 | Darüber wird gekürzt |
| `toolResult.elide.minTotalCharsToTrigger` | 30000 | Unter dieser Summe nicht angreifen |

Pinned-Schutz: wenn eine ToolMessage Tag `PINNED` oder `STRONG` hat
(via Prak / Manual / User-Action), wird sie nicht elidiert. Damit
können User wichtige Tool-Outputs (z.B. ein Compiler-Error, an dem die
Conversation hängt) explizit erhalten.

### Was wir damit *nicht* gewinnen

- Nicht-Tool-ASSISTANT-Reasoning bleibt unverändert. Wenn Frankie
  selbst lange Erklär-Texte schreibt, hilft nur History-Compaction.
- Tool-Results, die kürzlich geschrieben wurden (innerhalb `keepRecent`)
  bleiben voll — das ist gewollt: aktuelle Diff-Reviews, Tail-Outputs
  von gerade gelaufenen Tests etc. müssen scharf sein.

### Reihenfolge im Turn

```
1. drainPending()
2. buildPromptMessages(...)                           ← initial
3. toolResultElisionService.elideIfNeeded(...)        ← NEU
4. memoryCompactionService.compactIfNeeded(...)
5. if (elided || compacted) rebuild prompt
6. LLM-Call
```

### Tests

- Unit: `ToolResultElisionServiceTest` mit MongoDB-Mock + Mockito-
  basiertem `ChatMessageService`.
- AI-Test: `ToolResultElisionAiTest` — `coding`-Recipe, 10 forcierte
  file_read-Calls auf eine große Datei, prüfen dass nach Turn 6 die
  alten Reads als `[elided: ...]` im Prompt erscheinen.

---

## 6. Strecke 3 — Worker-Spawn-Kontext

### Befund

`FrankieEngine.buildPromptMessages` filtert `chatLog.activeHistory(...)`
strikt auf `process.getId()`. Ein neu gespawnter Worker (z.B. via
`process_create(recipe="...", parentProcessId=…)`) hat noch keine
eigenen Messages — die Worker-Conversation startet bei 0.

Das ist im Pi-Style **gewollt**: Worker sollen fokussiert sein, nicht
mit Parent-Kontext überfrachtet. Aber heute ist die Fokus-Bedingung
*so* eng, dass der Worker nicht mal weiß, was die übergeordnete
Mission ist, außer dem expliziten `goal`-Parameter im
`process_create`-Tool-Call.

### Mechanik

Erweitere `MemoryContextLoader.composeBlock(...)` um einen Worker-
Kontext-Block, der nur greift wenn `process.getParentProcessId()`
gesetzt ist:

```java
private void appendParentContext(StringBuilder sb, ThinkProcessDocument process) {
    String parentId = process.getParentProcessId();
    if (parentId == null || parentId.isBlank()) return;
    ThinkProcessDocument parent = thinkProcessService.findById(parentId).orElse(null);
    if (parent == null) return;

    sb.append("## Parent Context\n\n");
    sb.append("Parent process: `").append(parent.getName())
      .append("` (recipe: ").append(parent.getRecipeName())
      .append(", engine: ").append(parent.getThinkEngine()).append(")\n");
    if (parent.getTitle() != null && !parent.getTitle().isBlank()) {
        sb.append("Parent mission: ").append(parent.getTitle()).append("\n");
    }

    // Aktive Parent-Summary, falls vorhanden
    List<MemoryDocument> parentSummaries = memoryService.activeByProcessAndKind(
            process.getTenantId(), parentId, MemoryKind.ARCHIVED_CHAT);
    if (!parentSummaries.isEmpty()) {
        sb.append("\n### Parent Conversation Summary\n\n");
        sb.append(parentSummaries.getLast().getContent()).append("\n");
    }
    sb.append("\n");
}
```

### Designfragen (offen — siehe §9)

- Soll der Worker auch die *letzten N* aktiven Parent-Messages sehen,
  oder reicht die Summary? Default-Vorschlag: nur Summary, weil ein
  Worker sonst die Parent-Conversation zerredet.
- Soll das opt-in per Recipe-Param sein (`worker.inheritParentContext:
  summary|none|tail-N`)? Antwort vermutlich ja — Trillian-Worker
  wollen vielleicht andere Defaults als Pi-Worker.
- Cross-Project-Worker (Trillian-Pattern, siehe `specification/
  trillian-engine.md`): hier ist Parent-Project ≠ Worker-Project. Die
  Parent-Summary aus einem anderen Projekt zu zeigen kann Confidential-
  Issues haben. Default für `allowsCrossProjectSpawn=true`: kein
  Parent-Context, expliziter Opt-In nötig.

### Tests

- Unit: `MemoryContextLoaderTest.appendParentContext_*` — kein-Parent /
  Parent-ohne-Summary / Parent-mit-Summary / Cross-Project-Parent.
- AI-Test: `WorkerSpawnContextAiTest` — Trillian-Control-Spawn eines
  Frankie-Workers; Worker bekommt Parent-Summary; prüfen dass Worker
  in seiner ersten Antwort die Parent-Mission referenzieren kann.

---

## 7. Strecke 4 — Engine-Cascade + Pinned-Audit

### Engine-Cascade

**Audit-Ergebnis 2026-06-25.** Annahme aus dem Planning-Erstwurf war
"alle LLM-Engines rufen `composeBlock`". Stimmt nicht — Realität:

| Engine | Ruft `composeBlock`? | Ruft `compactIfNeeded`? | Status |
|--------|----------------------|-------------------------|--------|
| Arthur | ✓ | ✓ | Step-1-Fix greift |
| Eddie | ✓ | ✓ | Step-1-Fix greift |
| Ford | ✓ | ✓ | Step-1-Fix greift |
| Frankie | ✓ | ✓ | Step-1-Fix greift |
| Marvin | ✗ | ✗ | Tree-of-Nodes-Architektur, per-Node-Prompts. ARCHIVED_CHAT-Replay-Modell passt nicht 1:1 — bräuchte eigene Plan-Snapshot-Hygiene-Strecke |
| Zaphod | ✗ | ✗ | Single-shot Synthesizer mit eigenem `LanguageContextResolver`. By-design ohne Memory-Block — Kommentar Z.208 dokumentiert das |
| Trillian Control | ✗ | ✗ | **Gap.** Eigener `composeSystemPrompt`, `activeHistory(...)` ohne Kompaktion. Agentic-Control-Loop läuft theoretisch endlos |
| Trillian User | ✗ | ✗ | **Gap.** Headless User-Loop, `activeHistory(...)` ohne Kompaktion. Nature-0 produktiv |
| Vogon | ✗ (kein LLM-Call) | n/a | Strategy-Orchestrator, kein direkter LLM-Call |
| Slartibartfast | ✗ (LightLlmService) | n/a | Schema-Loop via LightLlm, single-shot |
| Hactar | ✗ (kein LLM) | n/a | Script-Executor, v2-Spec ohne LLM |
| Jeltz | ✗ (LightLlmService) | n/a | Schema-Validator-LightLlm-Loop |
| Agrajag | ✗ | n/a | Internal-only |
| StructuredActionEngine | n/a | n/a | Basisklasse / Mixin |

**Echte Lücke: Trillian Control + Trillian User.** Beide bauen
eigenes System-Prompt-Setup (`composeSystemPrompt` Z.475 in
`TrillianUserEngine` und Pendant in `TrillianControlEngine`), laden
`chatLog.activeHistory(...)` und feuern *keine* Compaction. Bei
Nature-0 läuft der User-Loop autonom mit `_trillian-0XXXX`-Service-
Account und akkumuliert Conversation über viele Turns. Sobald
Window-Druck entsteht: hartes Versagen oder Bill-Shock, statt
graceful Compaction.

Marvin braucht eine eigene Hygiene-Strecke (Plan-Snapshot-Compaction
für ältere DONE-Nodes), liegt aber außerhalb dieses Planning-
Dokuments. Zaphod ist by-design draußen.

**Pre-Check vor Implementierung neuer Strecken:** in jedem Engine-Modul
`grep -n "memoryContextLoader\|composeBlock\|compactIfNeeded"` und
sicherstellen, dass die Engine die zentralen Hooks nutzt. Falls eine
Engine eigene Memory-Logik hat: explizit dokumentieren (siehe Tabelle
oben), nicht stillschweigend divergent halten.

### Folge-Strecke: Trillian-Compaction-Anschluss

Eigener Schritt (Step 3a) zwischen aktuellem Step 3 (Audit) und
Step 4 (Worker-Spawn-Kontext) einschieben:

- `TrillianUserEngine.buildPromptMessages` um `memoryContextLoader.
  composeBlock(process)` zwischen System-Prompt und Date-Block.
- `runTurn` um `memoryCompactionService.compactIfNeeded(process,
  config, messages, modelInfo)` vor dem LLM-Call, mit Rebuild bei
  `compacted()`.
- Pendant in `TrillianControlEngine`.
- AI-Test der Nature-0-User-Loop über 20+ Turns laufen lässt und
  prüft dass nach Compaction die ARCHIVED_CHAT-Summary im
  System-Prompt erscheint.

### Pinned-Audit

`StrengthAwareSelector.selectForCompaction(active, mode)` schützt
heute Messages mit Tag `PINNED` oder `STRONG` (via Prak-Output). In
der Beobachtungs-Session ist Prak vermutlich nie gelaufen (kein
STRENGTH:*-Tag im Active-History). Folge: nicht-pinnbare User-Original-
Task wird beim ersten HARD-Trigger mit-archiviert.

Maßnahmen:

- **Auto-Pin der ersten USER-Message** eines Prozesses — die ist per
  Definition die Mission. Ein neuer Tag `PINNED:ORIGINAL_TASK` wird
  beim ersten `chatMessageService.append(...)` mit Role USER gesetzt.
  Selector respektiert ihn.
- **Inline-Prak-Tagging** aktivieren (`PrakProperties.inlineOnCompaction`)
  wenn nicht schon Default — bei HARD-Trigger einmal Prak laufen
  lassen, um STRENGTH-Tags frisch zu ziehen.
- **User-Pin via Slash-Command** `/pin <messageId>` und
  `/unpin <messageId>` in Foot, plus UI-Action im Web-Cortex.
  Schreibt Tag `PINNED:USER`. Out-of-scope dieser Strecke, aber in
  der Spec als Erweiterung markieren.

---

## 8. Reihenfolge / Migrationsstrategie

```
Step 1   Strecke 1 (Summary-Replay) — implementiert 2026-06-25.
         MemoryContextLoader.appendArchivedChatSummary in composeBlock.
         Greift bei Arthur/Eddie/Ford/Frankie.

Step 2   GESTRICHEN. Strecke 2 (Tool-Result-Elision) wirkungslos auf
         chat_messages — Tool-Calls + Tool-Results existieren nur
         in-memory pro Turn, persistiert wird nur der finale
         ASSISTANT-Text. Token-Last sitzt bei Tool-Specs + CLAUDE.md
         + Engine-Prompt, nicht bei alten Tool-Outputs.

Step 3   Strecke 4a (Engine-Cascade-Audit) — durchgeführt 2026-06-25.
         Ergebnis siehe §7-Tabelle. Echte Gaps: Trillian Control + User.

Step 3a  Trillian-Compaction-Anschluss — composeBlock + compactIfNeeded
         in TrillianUserEngine und TrillianControlEngine. Eigener PR
         (siehe §7 unten).

Step 4   Strecke 3 (Worker-Spawn-Kontext) — separat, weil sie ein
         neues Recipe-Param (worker.inheritParentContext) braucht und
         spec-relevant ist (specification/public/frankie-engine.md +
         specification/public/trillian-engine.md anfassen).

Step 5   Strecke 4b (Pinned-Audit) — Auto-Pin original task + Prak-
         Trigger verifizieren. /pin-Commands optional / Folge-planning.
```

Jeder Schritt ein PR, eigener AI-Test, eigener Spec-Eintrag (siehe
§10).

---

## 9. Offene Fragen

1. **Summary-Cap im Replay-Block.** Heute ist eine Summary ~3-5 KB.
   Wenn die Konversation 100+ Turns geht und mehrfach
   hierarchisch summariert wird, kann das Summary auf 10-20 KB
   anwachsen. Soll der Replay-Block eine eigene Trunkierungsgrenze
   haben (z.B. `memory.compaction.replay.maxChars=8000`)?

2. **Replay-Block-Position.** Aktuell in `MemoryContextLoader` zwischen
   ClientAgentDoc und RAG-Auto-Inject. Alternative: ganz oben (direkt
   nach Engine-Prompt) — dann sieht das LLM "Earlier Conversation"
   früher und tendiert vielleicht eher dazu, es zu referenzieren.
   Empirisch zu testen.

3. **Worker-Erbe — Recipe-Param.** Default `summary` für Frankie,
   `none` für Trillian-Cross-Project? Oder einheitlich `summary` und
   bei Cross-Project zusätzlich Confidential-Check? Diskussion mit
   Spec-Owner.

4. **Tool-Result-Elision bei Frankie-Coding-Loop.** Frankie macht
   im Pi-Style mid-loop viele Tool-Calls hintereinander. Wirkt
   Elision schon mid-loop (zwischen LLM-Calls innerhalb eines
   Turns), oder nur am Turn-Start? Spec-Vorschlag: nur Turn-Start
   — mid-loop ist Performance-kritisch und sollte nicht durch Mongo-
   Updates ausgebremst werden.

5. **Elision-Recovery.** Wenn der User eine elidierte Tool-Result
   doch wieder braucht — gibt's einen Recovery-Pfad (`/show
   <messageId>`)? Out-of-scope dieser Strecke; wenn überhaupt: Tool
   `history_search` mit explizitem ID-Lookup nutzen, der die elidierten
   Originale aus `chat_messages` mit Tag `ELIDED_TOOL_RESULT` finden
   kann — der **echte** Original-Content müsste dafür allerdings
   irgendwo erhalten bleiben. Variante: original content in ein neues
   `chat_message_attachments` schieben statt zu überschreiben. Tech-
   Debt-Spur.

6. **UI-Sichtbarkeit.** Soll der User in Cortex / Foot sehen, dass eine
   Compaction stattgefunden hat, und/oder dass eine Summary aktiv im
   Prompt mitgegeben wird? Heute gibt es `ChatMessageStatus.COMPACTION`-
   Side-Channel — reicht das, oder braucht der User einen klickbaren
   "show summary"-Button im Chat-Verlauf? UX-Diskussion.

---

## 10. Spec-Auswirkungen

Dieses Planning landet sich selbst als `planning/archive/memory-compaction.md`.
Nach Umsetzung pro Schritt:

- **Step 1 (Replay)**: neue Spec-Datei `specification/public/memory-compaction.md`
  mit den drei Replay-Regeln (Variante A, Position im Memory-Block,
  Hierarchie via supersede). Verlinkt aus `specification/frankie-
  engine.md` und `CLAUDE.md`.
- **Step 2 (Elision)**: ergänzt `specification/public/memory-compaction.md`
  um Tool-Result-Elision-Sektion + Defaults in `PrakProperties`.
- **Step 3 (Worker-Spawn)**: ergänzt sowohl
  `specification/public/frankie-engine.md` (Default-Verhalten) als auch
  `specification/public/trillian-engine.md` (Cross-Project-Sonderfall) und
  `specification/public/recipes.md` (neuer Recipe-Param).
- **Step 4 (Pinned)**: ergänzt `specification/public/memory-compaction.md`
  um Auto-Pin-Regel + Tag-Konvention; ggf. eigene
  `specification/message-pinning.md` wenn /pin-Commands dazukommen.

Migrations-Notiz: kein Daten-Migration nötig — alle Änderungen wirken
auf neue Compactions / neue Spawns. Bestehende `ARCHIVED_CHAT`-Memories
werden vom neuen Replay-Pfad automatisch eingelesen, sobald sie
aktiv sind (`memoryService.activeByProcessAndKind(...)`).
