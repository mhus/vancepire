# Vancetope — Arthur Think Engine

> **Arthur** ist die reaktive **Session-Chat Think Engine** — die Default-Engine des Chat-Think-Process, der automatisch beim Erstellen einer Interactive Session angelegt wird. Arthur ist gleichzeitig das **Referenz-Implementierungsbeispiel**, an dem das allgemeine Think-Engine-Framework vollständig durchdekliniert wird. Wer eine neue Think Engine baut, findet hier die konkrete API, die Arthur nutzt — andere Engines (z.B. `deep-think`) implementieren dasselbe Framework.
> Siehe auch: [think-engines](think-engines.md) (Begriffe, Registry, Lifecycle-Kontrakt), [architektur-scopes-clients §2](architektur-scopes-clients.md) (Session-Ownership), [execution-und-persistenz](../execution-und-persistenz.md) (Memory-Typen, Pod-Binding), [engine-message-routing](../engine-message-routing.md) (Inbox-Persistenz, Working WS)

---

## 1. Rolle und Einordnung

Eine Interactive Session ist immer an einen Arthur-Process gekoppelt. Dieser Process:

- Hält den **Session-Chat** (`ChatMessage` mit `thinkProcessId = <arthurProcessId>`).
- Nimmt **User-Input** per `process-steer` entgegen.
- Nimmt **Events anderer Processes** der Session entgegen (Sub-Process fertig, blocked, Approval-Request).
- Ruft bei Bedarf Worker-Engines (`deep-think` etc.) über das Tool `process_spawn` auf.
- Fasst Zwischenergebnisse und Completions für den User **im Chat** zusammen.

Arthur ist **reaktiv**: ohne Inbound-Ereignis (User-Input, Event, Tool-Result) tut er nichts. Er erreicht nie `done` — er endet nur über `stopped` (bei Session-Close oder User-Stop) oder `suspended` (bei Session-Suspend).

Im Gegensatz dazu: `deep-think` ist **batch-artig**, plant einen Task-Baum, arbeitet ihn ab, erreicht `done`.

Das Framework in Kapitel 2 macht beide Welten mit demselben Interface bedienbar — der Unterschied entsteht durch Prompt, Tool-Pool und Reaktionslogik, nicht durch Typ-Unterscheidung.

Architektonisch ist Arthur ein **Coordinator**: ein Chat-Agent orchestriert Worker-Processes über Tool-Calls (`process_spawn`), die als eigene Engines auf eigenen Lanes laufen; Worker-Ergebnisse kommen asynchron als strukturierte `ProcessEvent`-Messages in Arthur's Inbox zurück (§3.4–§3.5).

---

## 2. Think-Engine-Framework

Dieses Kapitel beschreibt das **allgemeine** Framework für Think Engines. Arthur ist die erste Implementierung; `deep-think` und spätere Engines nutzen dasselbe Framework.

### 2.1 Das `ThinkEngine`-Interface

Jede Think Engine ist eine Spring-Bean, die `ThinkEngine` implementiert. Die Klasse ist **stateless bezüglich einer konkreten Instanz** — aller Zustand lebt im `ThinkProcessDocument` und wird pro Aufruf frisch hereingereicht.

```java
public interface ThinkEngine {

    // ─── Metadata (Registry-Felder, siehe think-engines §2) ──────────────
    String name();                              // unique, lowercase-kebab: "arthur", "deep-think"
    String title();                             // Display-Name: "Arthur Session Chat"
    String description();
    SemVer version();
    @Nullable SettingsSchema defaultSettings();

    // ─── Lifecycle (siehe think-engines §3) ──────────────────────────────
    void start(ThinkProcessDocument process, ThinkEngineContext context);
    void resume(ThinkProcessDocument process, ThinkEngineContext context);
    void suspend(ThinkProcessDocument process, ThinkEngineContext context);
    void steer(ThinkProcessDocument process, ThinkEngineContext context, SteerMessage message);
    void stop(ThinkProcessDocument process, ThinkEngineContext context);
}
```

**Discovery.** Eine dedizierte Annotation `@ThinkEngineBean` markiert die Klasse; der `ThinkEngineRegistry` sammelt beim Spring-Startup alle Beans dieses Typs, indiziert nach `name()`. Kein expliziter Eintrag in `application.yml`.

**Name-Konflikte.** Zwei Beans mit demselben `name()` → Fehler beim Startup (fail-fast).

**Version-Check.** Beim Resume eines persistierten Process wird `process.thinkEngineVersion` gegen `engine.version()` geprüft (SemVer-Kompatibilität: Major-Match). Inkompatibel → Process geht auf `stale`.

### 2.2 `ThinkEngineContext`

Der Context ist die **einzige Zugriffsfläche** der Engine zur Laufzeit. Er wird pro Lifecycle-Aufruf **frisch** vom Brain gebaut und nie von der Engine zwischengespeichert.

```java
public interface ThinkEngineContext {

    // ─── Identität & Scope ───────────────────────────────────────────────
    ScopeChain scope();                         // Tenant → Gruppe → Projekt → Session → Process
    UserId user();                              // Owner der Session

    // ─── Wissen ──────────────────────────────────────────────────────────
    MemoryApi memory();                         // RAG-Query mit Scope-Kaskade, KG-Zugriff, Dokumente
    ChatApi chat();                             // Lesen + Schreiben von ChatMessages dieser Session

    // ─── Ausführung ──────────────────────────────────────────────────────
    LlmProvider llm();                          // per-Call Client-Instanziierung (siehe llm-resource-management)
    ToolDispatcher tools();                     // generischer Tool-Call (server/client/MCP, transparent)
    SettingsApi settings();                     // typed settings mit Scope-Kaskade

    // ─── Inbound-Queue ───────────────────────────────────────────────────
    List<SteerMessage> drainPending();          // pending messages seit letztem Lane-Turn
    boolean hasPending();                       // „liegt etwas in der Queue?" — non-destruktiv, für die Aufnahme am Loop-Rand

    // ─── Outbound ────────────────────────────────────────────────────────
    EventPublisher events();                    // push an gebundenen Client (Streaming, Status-Updates)
    ProcessOrchestrator processes();            // sibling-Processes derselben Session lesen/steuern
}
```

Der Context macht den **Transport** von Tools transparent: ob ein Tool server-side ausgeführt wird, via WebSocket beim Client, oder über einen MCP-Server — die Engine ruft immer `context.tools().invoke(toolName, params)`. Siehe [mcp-tool-routing](mcp-tool-routing.md).

### 2.3 `SteerMessage` — das Inbound-Protokoll

Jede Nachricht, die an einen Think-Process geht — ob vom User, von einem Sibling-Process, oder als Tool-Result — läuft als `SteerMessage`. Das ist bewusst ein Sum-Type (sealed interface), damit Engines alle Fälle explizit behandeln.

```java
public sealed interface SteerMessage {

    Instant at();                               // Zeitpunkt der Zustellung
    @Nullable MessageId idempotencyKey();       // für Retry-Safety

    /** Der User hat im Chat getippt. */
    record UserChatInput(
        Instant at, @Nullable MessageId idempotencyKey,
        UserId from, String content
    ) implements SteerMessage {}

    /** Ein Sibling-Process meldet einen Status-Wechsel. */
    record ProcessEvent(
        Instant at, @Nullable MessageId idempotencyKey,
        ThinkProcessId sourceProcessId,
        ProcessEventType type,                   // started | blocked | done | failed | stopped | summary
        @Nullable String humanSummary,
        @Nullable Map<String, Object> payload
    ) implements SteerMessage {}

    /** Ergebnis eines async dispatcheten Tool-Calls. */
    record ToolResult(
        Instant at, @Nullable MessageId idempotencyKey,
        ToolCallId toolCallId, String toolName,
        ToolCallStatus status,                   // success | error | timeout
        @Nullable Object result, @Nullable String error
    ) implements SteerMessage {}

    /** Aus dem Client direkt adressiertes High-Level-Command (z.B. UI-Button). */
    record ExternalCommand(
        Instant at, @Nullable MessageId idempotencyKey,
        String command, Map<String, Object> params
    ) implements SteerMessage {}
}
```

### 2.4 Pending-Message-Queue und Lane-Serialisierung

Jeder Think-Process hat eine **persistierte Inbox** in der zentralen `EngineMessageDocument`-Collection (siehe [engine-message-routing §3](../engine-message-routing.md)). Inbound-Ereignisse werden vom Sender als Mongo-Document-Insert mit `targetProcessId = <this>` persistiert (atomar) — egal ob der Process gerade `running` ist oder idle.

Ein **Lane-Turn** (serialisierte Ausführung eines Lifecycle-Aufrufs) läuft so:

1. Brain holt den Lane-Lock für `processId` (Per-Process-Queue in `vance-brain`).
2. Process-Status → `running`.
3. Engine-Methode wird aufgerufen (z.B. `steer` mit einer Message, oder `resume`).
4. Die Engine drained die Inbox mit `context.drainPending()` — query gegen `EngineMessageDocument` mit `targetProcessId = self AND deliveredAt != null AND drainedAt = null`. Verarbeitet **alle** gepufferten Messages in einem Turn, nicht nur eine.
5. Engine schreibt Chat-Messages, ruft Tools, führt LLM-Calls aus, persistiert Memory-Entries.
6. Engine markiert die gedrainten Messages als `drainedAt = now`.
7. Engine setzt den Endstatus: `ready` (idle), `blocked` (wartet auf User), `done` (Goal erreicht), `stopped`.
8. Lane-Lock wird freigegeben.

**Atomizität.** Während ein Lane-Turn läuft, können weitere Messages per Insert in `EngineMessageDocument` zur Inbox hinzukommen — sie werden im **nächsten** Turn abgearbeitet. Kein Race, kein Verlust.

**Aufnahme am Loop-Rand (aktive Message-Queue).** Engines mit Opt-in (`pickupPendingMidLoop`, bei Arthur und Eddie aktiv, nur top-level; Recipe-Override `params.midTurnPickup`) prüfen `context.hasPending()` am Iterationskopf ihrer Action-Loop — nach abgeschlossenem Tool-Result, vor dem nächsten LLM-Call. Liegt User-Input, beendet die laufende Runde **ohne Terminal-Action** und gibt ihre In-Turn-Narration als ASSISTANT-Message aus (die Chat-History ist das einzige Quer-Gedächtnis über Turns — dieselbe Begründung wie der max-iters-Yield); die Message wird im nächsten Turn gedraint und als Current-Turn-Input verarbeitet. Der erste Iterationsschritt nimmt nie auf (`iter > 0`): ein Turn, der seine Input-Messages direkt per `steer()` bekam, muss eine volle Runde erhalten. `planning/archive/active-message-queue.md` §4 P1.

**Auto-Wakeup.** Wenn nach einem Turn die Inbox **nicht leer** ist (neue Messages während des Turns angekommen), wird sofort ein weiterer Turn gescheduled — bis die Inbox leer ist.

### 2.5 Persistenz-Integration

Eine Think-Engine **berührt MongoDB niemals direkt**. Alle Schreibvorgänge laufen über den Context:

| Wohin | Über welche Context-API |
|-------|------------------------|
| Chat-Messages (sichtbar im UI) | `context.chat().append(...)` |
| Memory-Entries (internes Arbeitsgedächtnis, `ThinkProcessMemoryEntry`) | `context.memory().recordTurn(...)` |
| Task-Baum-Nodes (falls die Engine einen Baum nutzt) | `context.processes().current().tree().append(...)` |
| Settings-Updates | `context.settings().set(...)` |

Das `ThinkProcessDocument` selbst wird vom Brain verwaltet — die Engine gibt ihren beabsichtigten End-Status durch Return-Value oder einen dedizierten Setter zurück; das Brain persistiert.

### 2.6 Event-Streaming an den Client

Während eines Lane-Turns kann die Engine `context.events()` nutzen, um Zwischenereignisse an den gebundenen Client zu streamen (LLM-Token-Chunks, Status-Updates, Progress). Typen:

```java
public sealed interface ChatStreamEvent {
    record TokenChunk(String text) implements ChatStreamEvent {}
    record ToolCallStarted(ToolCallId id, String toolName, Object params) implements ChatStreamEvent {}
    record ToolCallCompleted(ToolCallId id, ToolCallStatus status) implements ChatStreamEvent {}
    record ProcessSpawned(ThinkProcessId childProcessId, String goal) implements ChatStreamEvent {}
    record StatusChanged(ProcessStatus from, ProcessStatus to) implements ChatStreamEvent {}
}
```

Bei suspendierter Session (kein Client gebunden) werden Events **verworfen** — die dauerhaften Daten (Chat-Messages, Memory) liegen ohnehin persistent; Events sind nur live-Overlay.

---

## 3. Arthur konkret

### 3.1 Auto-Start bei Session-Erstellung

Beim Erzeugen einer **Interactive** Session legt der `SessionChatBootstrapper` (vance-brain) atomar einen Session-Chat-Think-Process an, ausgelöst von `SessionCreateHandler` und `SessionBootstrapHandler`. Die konkret verwendete Engine wird aus dem Setting `session.defaultChatEngine` gelesen (Default: `arthur`):

```
sessionCreate(userId, projectId, type=INTERACTIVE) →
  1. SessionDocument persistieren (Status: ready)
  2. engine = settings.get("session.defaultChatEngine")   // default "arthur"
  3. RecipeResolver.applyDefaulting(recipe=null, engine=engine)
     → wendet Recipe `<engine>` (z.B. `arthur`) auf den Spawn an
     → liefert AppliedRecipe mit Prompt-Override + Validator-Overrides
  4. ThinkProcessDocument persistieren (Name: "chat", recipeName=engine,
                                          plus alle Recipe-Felder gespiegelt)
  5. SessionDocument.chatProcessId = <neuer Process> (atomarer setChatProcessId)
  6. engine.start(process, context) läuft auf der Process-Lane (synchron via .get())
```

Bei **Autonomous** Sessions wird **kein** Chat-Process angelegt — autonome Sessions haben keinen Session-Chat.

Der Chat-Process kann nicht separat erzeugt oder gelöscht werden. Er existiert 1:1 zur Interactive Session, solange die Session lebt. Session-Close → Chat-Process `stopped`. Während der Session-Lebenszeit ist die gewählte Engine fix — kein Laufzeit-Swap von Ford auf Arthur innerhalb derselben Session.

### 3.2 System-Prompt und Rolle

Arthur's System-Prompt lebt im **bundled `arthur`-Recipe** in `vance-brain/src/main/resources/vance-defaults/recipes/arthur.yaml`. Beim Spawn eines Arthur-Process (z.B. durch `SessionChatBootstrapper` für jede neue Interactive Session) löst der `RecipeResolver` automatisch `recipe="arthur"` auf und schreibt `promptOverride` (Pebble-Template, unrendered) + Validator-Overrides auf das `ThinkProcessDocument`. Tier-/Mode-Varianten leben innerhalb des Templates und werden pro Turn gerendert; im Source-Code hält Arthur nur einen einzeiligen Fallback für den (in Praxis nicht eintretenden) Fall ohne Recipe-Override. Siehe [recipes](recipes.md) §5 für Komposition + Render-Kontext.

Hot-swappable: Recipe-YAML editieren → Brain neu starten → ab dem nächsten Spawn ist der neue Prompt aktiv. Laufende Processes behalten ihren Snapshot (Recipe-Inhalt wird beim Spawn auf den Process kopiert, nicht referenziert).

Inhaltlich positioniert das Recipe Arthur als:

- Gesprächspartner für den User in der Session.
- **Orchestrator** für deep-work: wenn eine Anfrage mehr als einen LLM-Turn braucht, startet Arthur einen Worker-Process (`process_spawn` Tool, idealerweise mit Recipe-Name).
- Synthesizer: er liest Ergebnisse/Events der Worker und fasst sie für den User **im Chat** zusammen.
- **Kein** Tiefen-Arbeiter: Arthur plant keine Task-Bäume, führt keine mehrstufigen Analysen selbst aus. Lieber delegieren.

Arthur hält sich explizit aus Sub-Process-Memory heraus — er sieht Worker-Ergebnisse nur in der Zusammenfassungsform, die der Worker-Process via `ProcessEvent` meldet.

### 3.3 Arthur's Tool-Pool

Arthur hat einen bewusst **begrenzten** Tool-Pool (gesetzt in `ArthurEngine.allowedTools()`):

| Tool | Was es tut |
|------|-----------|
| `process_spawn` | Worker-Process in dieser Session starten. Bevorzugt mit `recipe`, optional `engine` direkt |
| `process_steer` | Steer-Message an einen Worker-Process schicken |
| `process_stop` | Worker-Process beenden |
| `process_list` | Alle Sibling-Processes der Session auflisten (Status, Engine, Goal). Default: ohne terminale States, `--all` für Audit |
| `process_status` | Detail eines einzelnen Process |
| `recipe_list` | Verfügbare Worker-Recipes (Cascade Project → Tenant → Bundled). Primary, damit Arthur den Catalog jederzeit konsultieren kann |
| `recipe_describe` | Volles Recipe-Document (Default-Params, Prompt, Tool-Anpassungen). Secondary |
| `manual_list` | Liste der recipe-konfigurierten Markdown-Manuals (Anleitungen, Spec-Auszüge). Pfad-Liste kommt aus `params.manualPaths` |
| `manual_read` | Inhalt eines konkreten Manuals (per Name) |

**Nicht v1 in Arthur's Pool** (in arthur-spec ursprünglich vorgesehen): `memory.query`, `memory.read`, `knowledge.graph`. Diese Memory- und Knowledge-Graph-Tools existieren noch nicht als Server-Tools; werden ergänzt, wenn die zugehörigen Subsysteme bereit sind.

**Discovery via `DISCOVER`-Action.** Arthur hat zusätzlich einen strukturellen Discovery-Eintrittspunkt: die continuing-Action `type=DISCOVER` mit `intent: "<term>"` ruft synchron `DiscoveryService` auf und reicht das Result als Tool-Result an den Action-Loop. Verwendet wenn der User-Input einen Begriff enthält den Arthur nicht kennt (Vancetope-Jargon, Kit-Feature, erfundenes Wort). Das `how_do_i`-Tool bleibt für proaktive Mid-Turn-Lookups verfügbar. Vollständige Beschreibung: [how-do-i §1a](how-do-i.md).

Was Arthur **nicht** hat: Filesystem, Shell, Web-Fetch, direkte LLM-Calls (außer seinem eigenen Turn), MCP-Tools. Wer konkret arbeitet, ist ein Worker. Das hält Arthur's Kontext klein und seinen LLM-Call schnell/billig.

### 3.4 Inbound-Handling (der Turn-Loop)

Alle Methoden landen letztlich in derselben Kernroutine. Pseudocode-Skizze:

```java
void steer(process, context, message) {
    runTurn(process, context);
}
void resume(process, context) {
    runTurn(process, context);
}

private void runTurn(process, context) {
    List<SteerMessage> inbox = context.drainPending();

    // Inbox → neue Chat-Messages + interne Signale übersetzen
    List<Message> llmInput = buildLlmInput(process, context, inbox);

    // LLM-Aufruf mit Tool-Definitionen
    ChatLanguageModel llm = context.llm().acquire(/* per-call */);
    AiResponse response = llm.respond(llmInput, arthurToolSpecs());

    // Tool-Calls abarbeiten (sequentiell in v1). `respond` ist der
    // strukturierte Final-Marker — siehe structured-engine-output.md.
    for (ToolCall call : response.toolCalls()) {
        ToolCallResult result = context.tools().invoke(call);
        // Result → nächste LLM-Iteration, oder, bei process_spawn, async über ProcessEvent
    }

    // `respond` muss alleine in seinem Turn stehen. Trifft `respond`
    // zusammen mit Work-Tools ein, werden die Work-Tools ausgeführt,
    // `respond` mit Tool-Result-Error zurückgewiesen, und der Loop
    // läuft weiter — sonst sieht das LLM die Tool-Results nicht.
    // Im sauberen Fall liefert `respond` Message + awaiting-Flag.
    RespondArgs respond = response.respondCall();   // Pflicht-Tool
    context.chat().append(ChatMessage.assistant(respond.message()));

    // Status-Entscheidung — explizit aus respond.awaiting_user_input,
    // nicht aus Freitext geraten:
    process.setStatus(respond.awaitingUserInput() ? BLOCKED : READY);
}
```

Details pro Message-Typ:

- **`UserChatInput`** → als User-Role-Message in den LLM-Input gepusht. Wird zusätzlich über `context.chat().append(ChatMessage.user(...))` persistiert — das ist derselbe Kanal, aus dem spätere Turns die Chat-History lesen.
- **`ProcessEvent`** mit `type=done|failed|blocked` → als User-Role-Message mit XML-Wrapper `<process-event sourceProcessId="..." type="...">summary</process-event>` in den LLM-Input. Arthur erkennt an dem Tag: das ist **nicht** der User, sondern ein Sibling-Process. XML-Wrapper deshalb, weil LLMs strukturierte Tags zuverlässig als „nicht User-Text" erkennen, ohne dass eine zusätzliche Rolle nötig wäre.
- **`ToolResult`** → wird dem LLM als Tool-Result-Content-Block zugeordnet (matching `toolCallId`). Standard-LLM-Protokoll.
- **`ExternalCommand`** → Mapping auf internen Aktionstyp, ggf. direkter Dispatch ohne LLM-Turn (z.B. „User hat Approve-Button geklickt" → `process-steer` an den Zielprozess ohne Umweg durch Arthur).

**Freitext vor der Action geht nicht verloren** (gilt für Arthur und Eddie). Antwortet das Modell ohne Action-Aufruf, schickt der Loop eine Korrekturrunde. Der Text ist da aber schon zum User gestreamt. Liefert die Korrektur eine Action, deren `message` deutlich kürzer ist (< 80 % der Prosa — typisch ein „wie oben erklärt, was nun?"), stellt die Engine die Prosa der gespeicherten Chat-Nachricht voran (außerhalb eines `questions`-Fence); ein stiller Ausgang (z.B. `WAIT`) speichert die Prosa allein. Eine `message` vergleichbarer Länge gilt als Wiederholung und ersetzt die Prosa. Nicht als Antwort zählen Text unter 400 Zeichen (Vorrede), `<think>`-Blöcke und als Text geschriebene Actions.

**Action-Loop-Grenzen — Judge, ESC, Wallclock.** Der Turn-Loop läuft ein Per-Runde-Budget (`maxIterations`, Recipe-Param, Default `6`) und muss mit **genau einer** Terminal-Action enden. Wird das Budget ohne Terminal-Action erschöpft, entscheidet der **Action-Loop-Judge** (LightLlm-Recipe `action-loop-judge`), ob der Loop *gesund* ist (→ verlängern) oder *festgefahren/fertig* (→ eine Antwort synthetisieren). Der Judge verlängert **ohne feste Obergrenze**, solange er den Loop für gesund hält — insbesondere `extend`, wenn das Modell eine **konkrete nächste Aktion angekündigt**, aber noch nicht ausgeführt hat (sonst würde Arthur mit einem „ich mache gleich X" stehen bleiben). Da Arthur an Ford **delegiert** statt selbst viele Tools zu rufen, ist eine kurze Tool-Liste **kein** Loop-Signal (die geringe Zahl allein stoppt also nichts). Wiederholt sich dagegen **derselbe Batch Read-Tools** fünfmal hintereinander (reine Status-Polls ausgenommen), endet der Loop mit dem besten Freitext (`idle-stuck`), außer die Antwort enthält zugleich eine Action — das gilt als Fortschritt — dasselbe gilt für Eddie, beide über `StructuredActionEngine`. Statt eines Iterations-Caps bounden zwei Bremsen: **ESC / `/pause`** greift jetzt **mitten** im Loop durch (Status-Flip oder Halt-Flag am Iterations-Kopf geprüft — erfüllt den `pause`-Kontrakt aus [think-engines.md §2.1](think-engines.md)) und ein **Wallclock-Net** (30 min pro Turn, über alle Verlängerungen geteilt) als automatische Runaway-Bremse für headless Turns. Abgrenzung zum [Completion Guard](shooty.md): der Judge bringt einen *unfertigen* Turn zu einer Terminal-Action; der Guard läuft am Yield-Punkt eines *fertig aussehenden* Turns.

### 3.5 Spawning anderer Processes

Wenn das LLM `process_spawn(recipe="<X>", name="<...>", goal="<...>")` aufruft (oder `engine="..."` direkt):

1. `RecipeResolver.applyDefaulting` löst die Spec auf: Recipe → Cascade Project/Tenant/Bundled → `AppliedRecipe` mit Default-Params + Caller-Merge + Prompt-Override + Validator-Templates.
2. Engine wird aus `appliedRecipe.engine()` (nicht aus Tool-Param) bezogen — der Recipe-Author entscheidet, welche Engine den Worker antreibt.
3. Neuer `ThinkProcessDocument` wird persistiert (Status: `ready`, `sessionId` = aktuelle Session, `parentProcessId` = Arthur's id, plus `recipeName`, `promptOverride`, `engineParams` etc.).
4. `engine.start(..)` läuft auf der eigenen Lane des neuen Process — Arthur blockiert nicht darauf, da `process_spawn` synchron auf der Tool-Aufrufer-Lane wartet, das Engine-Start aber auf die Worker-Lane geht (LaneScheduler).
5. Arthur bekommt synchron als Tool-Result die finale `name`, `status`, `engine` und ggf. `recipe`-Felder zurück. „Ist gestartet."
6. Wenn der Worker terminal wird (DONE/BLOCKED/STOPPED/STALE), erzeugt der `ParentNotificationListener` automatisch ein `EngineMessageDocument` mit `senderProcessId = <Worker>`, `targetProcessId = <Arthur>`, `type = PROCESS_EVENT`. Ein Wakeup wird auf Arthur's Lane gescheduled, beim nächsten Lane-Turn drained Arthur die Inbox und sieht den Event als `SteerMessage.ProcessEvent`.

Das Muster ist also: Launch via `process_spawn` → Tool-Result kommt sofort zurück („gestartet, Name X, Status ready") → später, wenn der Worker terminal wird, kommt der `<process-event>` als User-Role-Message in Arthur's nächsten Turn. Spawning und Resultat-Konsumption sind durch die Inbox entkoppelt; Arthur blockiert nie auf einem laufenden Worker.

### 3.6 Message-Adressierung vom Client

Jede `ChatMessage` im System trägt `thinkProcessId`. Der Client tippt Input im Chat — welcher Process empfängt ihn?

| Client-State | Adressat |
|-------------|----------|
| Kein Process fokussiert (Default) | **Arthur** (Arthur's `thinkProcessId`) |
| User hat Worker-Process fokussiert (UI-Auswahl) | **Worker-Process** direkt — Message wird als `UserChatInput` an den Worker gesteert |

Der Fokus-Zustand lebt **am Client**, aber der Client sendet mit jeder Input-Message explizit `targetThinkProcessId`. Der Server routet stur. Kein Server-seitiger „aktiver Prozess"-Zustand pro Session.

Bei Autonomous Sessions (kein Arthur): Input muss **immer** explizit an einen Process adressiert sein, sonst Fehler.

**Strukturierte Asks via Inbox** (optional): Arthur darf für klar abgrenzbare Decision-Asks („pick one of these recipes for the worker") statt einer Plaintext-Frage ein Inbox-Item vom Type `DECISION` erzeugen. Vorteil: der User sieht ein Optionen-Menü, das LLM muss die Antwort nicht aus Freitext rückparsen, und das Item bleibt mit Audit-Trail erhalten. v1 nicht zwingend — Arthur darf weiter Plaintext-Chat nutzen; das Inbox-Subsystem ([`user-interaction.md`](user-interaction.md)) ist primär für Vogon-Checkpoints und Tool-getriebenes Item-Posting gebaut, Arthur kann es opt-in mitnutzen wenn das Recipe / der Use Case es nahelegt.

### 3.7 Foreground/Background

Arthur selbst ist immer „im Vordergrund" (er ist der Session-Chat). Worker-Processes sind per Default **Background**: sie erscheinen in der UI als Status-Card/Pill im Session-Chat mit aktuellem Status + letztem Event-Summary. Der User kann einen Worker „foregrounden" (Client-seitiges UI-Konzept), dann:

- Der Worker-Chat-Transcript wird primär angezeigt.
- Input-Adressierung wechselt auf den Worker (§3.6).
- Arthur läuft weiter im Hintergrund, empfängt aber keinen neuen User-Input mehr, bis der User zurückswitcht.

Server-seitig ist das reines Client-State — kein zusätzliches Feld am `SessionDocument`.

### 3.8 LLM-Kontext-Management

Arthur's LLM-Kontext bei jedem Turn:

1. **System-Prompt** (statisch; Content aus Resource-File)
2. **Session-Kontext** aus `context.scope()`: aktueller Tenant/Gruppe/Projekt, User-Name, Datum
3. **Projekt-Memory-Summary** (top-relevante Einträge per RAG-Query auf Projekt-Scope) — optional, per Settings abschaltbar
4. **Projekt-RAG-AutoInject** (Variante C / Pre-Turn-Hybrid) — wenn AutoInject für den Turn zu `ON` auflöst (Recipe-Param `rag.autoInject: ON` gewinnt über das Cascade-Setting `rag.autoInject.enabled`; innermost-wins, siehe [rag.md §5](rag.md)), embeddet Arthur die Inbox-User-Texte gegen das `_documents`-RAG und fügt einen dynamischen `<rag-context>`-Block in den System-Prompt ein. Threshold via `rag.minScore`, Top-K via `rag.topK`. Silent-skip bei fehlendem RAG / Embed-Fehler / leerer Inbox.
5. **Chat-History** der Session (alle `ChatMessage` mit `thinkProcessId = arthurId` oder `targetThinkProcessId = arthurId`, chronologisch)
6. **Tool-Definitions** (Arthur's Tool-Pool, §3.3)
7. **Current-Turn-Input** (die gedrainten `SteerMessage`s als User-Role-Messages) — inklusive derer, die **während** des vorigen Turns ankamen und am Loop-Rand eingesammelt wurden (§2.4)

**Limit-Handling.** Wenn Chat-History zu lang wird:

- **v1:** hartes Token-Budget pro Turn (per Setting `arthur.maxContextTokens`, Default 64k). Bei Überschreitung werden älteste Messages abgeschnitten (keine Compaction) und ein System-Hinweis eingefügt: „Earlier conversation was truncated."
- **v2:** Rolling Summary — alle N Turns wird ein Summary der älteren History generiert (via LLM-Call) und ersetzt die alten Messages. Nicht v1, aber Feld `chatHistorySummary` an `ThinkProcessDocument` bereits vorsehen.

### 3.9 Status-Verhalten von Arthur

| Ausgangsstatus | Event | Neuer Status |
|---------------|-------|-------------|
| `ready` | UserChatInput / ProcessEvent / ToolResult | `running` (im Turn) → `ready` (idle) |
| `running` | (alle Inbound-Msgs werden gequeued) | bleibt `running` bis Turn-Ende — bei aktivierter Aufnahme am Loop-Rand (§2.4) beendet die laufende Runde vorzeitig und die Queue fließt in den Folgeturn |
| `ready`/`running` | Arthur's LLM formuliert offene Frage an User | `blocked` |
| `blocked` | UserChatInput mit Antwort | `running` → `ready` |
| `ready`/`running` | Session-Suspend (kaskadiert) | `suspended` |
| `suspended` | Session-Resume | `ready` (kein automatischer Turn) |
| any | Session-Close | `stopped` |

Arthur erreicht **nie** `done` — offener Chat hat kein Goal-Done-Kriterium.

---

## 4. Beispiel-Flow

```
T+0   User connected Desktop-Client, legt neue Interactive Session im Projekt "Literature Review" an
      Brain: SessionDocument(sess_7) + ThinkProcessDocument(arth_42, engine=arthur) persistiert
      Arthur.start(arth_42, ctx) im Lane-Turn:
        → Begrüßungs-Message in Chat: "Hi, ich bin Arthur. Womit kann ich helfen?"
        → Status: ready

T+30s User tippt: "Analysiere mir die 5 PDFs im Ordner /papers/ auf Widersprüche"
      Client sendet WS: { type: "process-steer", targetThinkProcessId: arth_42,
                          message: UserChatInput(content: "...") }
      Brain: Queue an arth_42 anhängen, Lane-Turn scheduled
      
      Arthur.runTurn(...) Turn:
        → drainPending: [UserChatInput(...)]
        → LLM-Call mit Tool-Pool
        → LLM antwortet: tool_use process_spawn(recipe="analyze",
                                                 goal="Analysiere 5 PDFs auf Widersprüche",
                                                 name="paper-diff")
        → context.tools().invoke(...) → RecipeResolver applies "analyze"
                                       → neuer ThinkProcess(dp_99, engine=ford,
                                          sessionId=sess_7, recipeName="analyze")
        → Tool-Result: { name: "paper-diff", status: "READY", engine: "ford",
                         recipe: "analyze" }
        → LLM formuliert finale Assistant-Message: "Starte DeepThink-Analyse zu den 5 PDFs.
           Id: dp_99. Ich melde mich, wenn das Ergebnis da ist."
        → ChatMessage(role=assistant, thinkProcessId=arth_42) persistiert + streamed
        → Status: ready
      
      (parallel läuft der DeepThink-Process mit eigenem Lane-Turn, plant seinen Task-Baum, ...)

T+3min DeepThink emittiert ProcessEvent(type=blocked, summary="Darf ich das Paper Vaswani2017
                                                                als Baseline annehmen?")
       Brain routet an Arthurs Inbox, Lane-Turn scheduled
       
       Arthur.steer(...) Turn:
         → drain: [ProcessEvent(source=dp_99, type=blocked, summary="...")]
         → LLM-Call: liest das Event als <process-event>-Tag
         → LLM antwortet direkt (ohne Tool-Call): "DeepThink (paper-diff) fragt: 'Darf ich
            das Paper Vaswani2017 als Baseline annehmen?'"
         → ChatMessage persistiert
         → Status: ready

T+4min User tippt: "Ja, mach."
       Arthur.steer(UserChatInput(...)):
         → drain: [UserChatInput("Ja, mach.")]
         → LLM entscheidet: Antwort soll an DeepThink → tool_use process_steer(
              targetProcessId="dp_99", message="Ja, nimm Vaswani2017 als Baseline")
         → Tool-Result: { ok: true }
         → Finale Assistant-Message: "Weitergeleitet."
         → Status: ready

T+15min DeepThink fertig, emittiert ProcessEvent(type=done, summary="3 Widersprüche gefunden",
                                                  payload: { report_id: "mem_abc" })
       Arthur.steer(...) Turn:
         → LLM formuliert: "DeepThink ist fertig. Drei Widersprüche: ... (liest payload)"
         → Status: ready (wartet auf nächste User-Interaktion)
```

---

## 5. Offene Punkte

- **Spring-Beans vs. Plugins.** Arthur ist v1 ein fester Spring-Bean im `vance-brain`-Modul. Plugin-Mechanismus (Dritte laden eigene Think-Engines dynamisch) ist v2+ und in `think-engines §2` explizit als nicht-v1 gekennzeichnet.
- **Streaming-Protokoll zum Client.** WebSocket-Frames für `ChatStreamEvent` noch nicht final festgezurrt — konkretes Wire-Format in [websocket-protokoll](websocket-protokoll.md) zu ergänzen, sobald die erste Implementierung steht.
- **Multi-User-Sichtbarkeit von Arthur-Chat.** Wenn später Multi-User dazukommt: können andere User den Chat-Verlauf einer fremden Session lesen (read-only)? Aktuell nein — Session ist per-User. Die Regeln in `multi-user-collaboration.md §3.4` gelten.
- **Arthur-Settings.** Konkrete Settings (`arthur.maxContextTokens`, `arthur.includeProjectMemorySummary`, `arthur.llmProvider`, `arthur.llmModel`) werden im Settings-System definiert (`settings-system.md`) — hier nur erwähnt, Default-Werte mit erster Implementierung festlegen.
- **Rolling Summary (v2).** Wann triggern, wie speichern, wie rekonstruieren nach Resume — Detailspec bei Implementierung.
- **Parallel Tool-Calls.** In v1 serialisiert Arthur Tool-Calls innerhalb eines LLM-Turns. Ob Provider-seitige Parallel-Tool-Use-Features aktiviert werden, bleibt eine spätere Performance-Entscheidung.
- **User-Fokus-Switch mitten im Worker-Turn.** Wenn der User einen Worker foregrounded, während Arthur gerade `running` ist — was passiert mit unfertigen Assistant-Messages in Arthur's Chat? In v1: zu Ende schreiben, User sieht Ergebnis später, wenn er zu Arthur zurückswitcht. Feinere UX (abort-and-resume) v2.
