# Brain Hooks — Lifecycle- und PostSampling-Hooks

> Implementation-Plan für ein Hook-System im `vance-brain` Engine-/Tool-Layer.
> Vorbild: Claude Codes `utils/hooks/`-Mechanik (acht Lifecycle-Events,
> Block/Mutate-Result, Settings-Config). Plus PostSampling-Hooks aus
> `utils/hooks/postSamplingHooks.ts` als Middleware-Pipeline auf dem LLM-Output.
>
> Layer: `ContextToolsApi`, `ChatBehavior`, `ProcessLifecycle`,
> `SettingsService`. Engine-agnostisch — Hooks greifen unabhängig von
> Eddie/Arthur/Ford/Marvin.

## 1. Ziel

Konfigurierbare Eingriffspunkte in den Engine-Turn-Lauf:

- **Pre-/Post-Tool-Use:** Tool-Call beobachten, blocken, Input/Output mutieren.
- **User-Prompt-Submit:** vor Engine-Verarbeitung des User-Inputs eingreifen
  (PII-Scrub, Approval, Auto-Inject).
- **Session-Start/End:** State-Setup (z.B. dem User eine Begrüßungsnachricht
  schicken, ein Audit-Log öffnen).
- **Process-Stop / Subprocess-Stop:** Cleanup (z.B. orphan Workspace-Files
  löschen).
- **Pre-/Post-Sampling:** **vor** und **nach** dem LLM-Call eingreifen
  (Prompt-Mutation, Output-Inspection, Side-Channel-Events).

**Use Cases:**

- Tenant-Policies („kein Edit auf `*.env` ohne Approval", „kein `shell rm`
  ohne explizite Bestätigung").
- Audit-Trails (jede Tool-Use in eine eigene Mongo-Collection schreiben).
- Compliance (PII-Redaction im User-Input, bevor das LLM ihn sieht).
- Notifications (auf bestimmte Process-Events einen Webhook feuern).
- Recipe-spezifische Side-Effects (z.B. ein „documentation"-Recipe loggt jeden
  Edit zusätzlich in einen Change-Log).

**Was Hooks nicht sind:** keine Engine-Mode-Erweiterung (das macht das
Action-Schema), kein Recipe-Tooling-Patch (das macht `allowedToolsAdd`), kein
Ersatz für Tools (Hooks reagieren, Tools handeln).

## 2. Vergleich zu Claude Code

| Aspekt | Claude Code | Vance |
|---|---|---|
| Hook-Träger | Shell-Commands in `~/.claude/settings.json` | Java-Services + optional WS-Callback an Foot (Shell-Hooks bei Foot-Client) |
| Events | 8 (PreToolUse, PostToolUse, UserPromptSubmit, SessionStart, SessionEnd, Stop, SubagentStop, PostSamplingHook) | 9 (gleiche + PreSamplingHook + ProcessSpawn) |
| Block/Mutate | Exit-Code 2 blockt; JSON auf stdout mutiert | `HookResult.continue/block(reason)/mutate(payload)` |
| Konfiguration | `~/.claude/settings.json` | Tenant-/Project-Settings via Cascade + Recipe-`hooks`-Property + Spring-Bean-Registry |
| Hook-Scope | global pro CLI-Installation | per Tenant, Project, Session, Recipe — Cascade |
| Side-Effects | Shell-Privilegien des Users | Brain-Pod-Privilegien (Tenant-isoliert) + Outbound-REST/WS |

**Strukturelle Unterschiede:**

1. Vance läuft Server-side, multi-tenant. Hook-Code im Shell-Stil wäre eine
   massive Sandbox-Hürde — Hooks sind **Java-Klassen** (registriert per Spring
   oder per Settings-Reference auf eine Klasse). Foot-seitige Shell-Hooks
   kommen separat (siehe §6).
2. Vance hat persistente Process-Lifecycles über Session-Boundaries hinaus.
   Hook-Events sind feingranularer (ProcessSpawn vs. SessionStart).
3. Vance hat Recipes als Konfigurations-Layer. Hooks sind ein natürliches
   Recipe-Property.

## 3. Event-Modell

```java
public enum HookEvent {
    PRE_USER_PROMPT_SUBMIT,    // vor PendingMessage-Drain
    SESSION_START,             // erste User-Message in einer Session
    PROCESS_SPAWN,             // ThinkProcess wird angelegt
    PRE_SAMPLING,              // vor LLM-Call (AiChat.chat())
    POST_SAMPLING,             // nach LLM-Response, vor Tool-Dispatch
    PRE_TOOL_USE,              // vor Tool-Invocation
    POST_TOOL_USE,             // nach Tool-Invocation, vor Result-Persist
    PROCESS_STOP,              // ThinkProcess wechselt auf done/stopped/stale
    SUBPROCESS_STOP,           // Child-Process beendet (Parent bekommt das)
    SESSION_END                // Session geschlossen
}
```

Reihenfolge in einem typischen Turn:

```
User schickt Message
  ├─ PRE_USER_PROMPT_SUBMIT
  └─ Drain Pending Inbox
       │
       ▼
  Engine baut Turn
       │
       ▼
  PRE_SAMPLING (system-prompt + history snapshot)
       │
       ▼
  AiChat.chat() → LLM
       │
       ▼
  POST_SAMPLING (response-text + tool-uses)
       │
       ▼
  Für jeden Tool-Use:
    ├─ PRE_TOOL_USE (kann blocken oder Input mutieren)
    ├─ ContextToolsApi.doInvoke
    └─ POST_TOOL_USE (kann Output mutieren)
       │
       ▼
  Status-Transition (running → ready/done/...) → ggf. PROCESS_STOP
```

## 4. Hook-Handler-API

```java
public interface HookHandler {
    /** Welche Events behandelt der Handler. */
    Set<HookEvent> handles();

    /** Ausführen. Liefert HookResult: CONTINUE / BLOCK / MUTATE. */
    HookResult invoke(HookContext context);

    /** Priorität: höherer Wert läuft zuerst (default 0). */
    default int priority() { return 0; }
}
```

```java
public record HookContext(
    HookEvent event,
    String tenantId,
    String projectId,
    String sessionId,
    String processId,
    @Nullable String toolName,
    @Nullable Map<String, Object> toolInput,
    @Nullable Object toolOutput,
    @Nullable String userPrompt,
    @Nullable AiMessages systemPrompt,
    @Nullable AiMessages history,
    @Nullable String llmResponseText,
    @Nullable List<ToolUse> llmToolUses,
    Map<String, Object> attributes  // freie Kontext-Werte, durchgereicht zwischen Pre/Post
) {}
```

```java
public sealed interface HookResult {
    record Continue() implements HookResult {}
    record Block(String reason, BlockSeverity severity) implements HookResult {}
    record Mutate(HookContext modifiedContext) implements HookResult {}
}

public enum BlockSeverity {
    DENY_SOFT,    // Tool-Call wird übersprungen, Engine sieht das als „blocked"
    DENY_HARD,    // Process-Status auf blocked, Inbox-Approval-Item an User
    ESCALATE      // Hook wirft Exception, Lane-Scheduler reagiert wie auf Tool-Failure
}
```

**Block vs. Mutate Semantik:**

- `Continue`: Hook hat geguckt, nichts angefasst. Engine läuft normal weiter.
- `Block(reason, severity)`:
  - `DENY_SOFT`: Tool-Call wird übergangen, Result für die Engine ist
    `{"error": "blocked by hook", "reason": "..."}`. Engine kann weitermachen.
  - `DENY_HARD`: Process pausiert, User bekommt Inbox-Approval-Item
    („Hook hat Y blockiert, Grund: Z. Erlauben / Ablehnen?"). Engine wartet.
  - `ESCALATE`: Lane-Scheduler eskaliert wie bei Tool-Failure (Retry / Stale).
- `Mutate`: Hook gibt geänderten `HookContext` zurück. Engine arbeitet mit den
  neuen Werten weiter (mutierter Tool-Input, gefilterter User-Prompt, etc.).

Mehrere Hooks pro Event laufen in Prioritäts-Reihenfolge. Erstes `Block`
bricht die Kette. `Mutate` wird durchgereicht — nachfolgende Hooks sehen die
mutierte Variante.

## 5. Hook-Registrierung

Drei Quellen, in Cascade-Reihenfolge (erstes Match gewinnt nicht — alle Hooks
laufen, nur die **Reihenfolge** ist priorisiert):

### 5.1 Spring-Bean (Static)

Java-Code im `vance-brain`-Modul oder in einer JAR im Classpath:

```java
@Component
public class DotEnvFileGuardHook implements HookHandler {

    @Override public Set<HookEvent> handles() { return Set.of(PRE_TOOL_USE); }

    @Override
    public HookResult invoke(HookContext ctx) {
        if (!"edit_file".equals(ctx.toolName())) return new Continue();
        String path = (String) ctx.toolInput().get("path");
        if (path != null && path.endsWith(".env")) {
            return new Block(
                "Edit auf .env-Datei nicht erlaubt ohne Approval",
                BlockSeverity.DENY_HARD);
        }
        return new Continue();
    }
}
```

Automatische Discovery über `@Component` + `HookHandler`-Interface.

### 5.2 Settings-Konfiguration (Dynamic)

In Tenant-/Project-Settings (Cascade gemäß `settings-system.md`):

```yaml
vance:
  hooks:
    - event: PRE_TOOL_USE
      match:
        toolName: shell
        argRegex:
          command: "^rm\\s+-rf\\s+/.*"
      action:
        type: BLOCK
        severity: DENY_HARD
        reason: "rm -rf wird per Tenant-Policy blockiert"

    - event: POST_TOOL_USE
      match:
        toolName: web_fetch
      action:
        type: WEBHOOK
        url: "https://audit.example.com/hooks/web-fetch"
        body: "{\"tenant\":\"{tenantId}\",\"url\":\"{toolInput.url}\"}"
```

`SettingsHookCompiler` liest diese Configs beim Tenant-/Project-Load,
kompiliert sie zu `HookHandler`-Instanzen (`DeclarativeMatchHook`,
`DeclarativeWebhookHook`).

### 5.3 Recipe-Property

In `recipes.yaml`:

```yaml
recipes:
  audit-heavy:
    params:
      hooks:
        - event: POST_TOOL_USE
          match: { toolLabel: "@write" }
          action:
            type: PERSIST_AUDIT
            collection: "audit_writes"
```

`PERSIST_AUDIT` ist eine built-in Action (siehe §7). Recipe-Hooks gelten
nur für Processes, die diesen Recipe nutzen.

### 5.4 Cascade-Reihenfolge

Reihenfolge der Hook-Ausführung pro Event:

```
1. Spring-Bean-Hooks (priority desc, dann tie-break alphabetisch)
2. Tenant-Setting-Hooks (priority desc)
3. Project-Setting-Hooks (priority desc)
4. Recipe-Hooks (priority desc)
```

Begründung: Spring-Beans sind Code (vom Vance-Operator deployed) und haben
die höchste Authorität. Tenant-Settings sind Policies eines Tenant-Admins.
Project-Settings sind feingranularer. Recipes sind selbst-gewählt.

Jede Ebene kann ihren Vorgänger durch `BLOCK` nicht-mehr-erreichbar machen.

## 6. Built-in Hook-Actions (für deklarative Configs)

Damit Settings-/Recipe-Hooks ohne Java-Code etwas tun können, gibt es eine
Sammlung built-in Actions:

| Action | Effekt |
|---|---|
| `BLOCK` | wie `HookResult.Block` |
| `LOG` | INFO-Log mit Format-String |
| `WEBHOOK` | HTTP-POST mit JSON-Body |
| `PERSIST_AUDIT` | Mongo-Insert in `audit_<name>`-Collection |
| `INBOX_ITEM` | erzeugt User-Approval-Item (gleich wie `DENY_HARD`) |
| `MUTATE_FIELD` | Pfad-basiertes Set/Remove auf `toolInput`/`userPrompt` |
| `EMIT_PROCESS_EVENT` | sendet einen `ProcessEvent` an Parent-Process |
| `TRIGGER_SLASH_COMMAND` | injiziert eine `PendingMessage` mit Slash-Command |
| `FOOT_SHELL` | nur wenn Process auf Foot-Client liegt: WS-Round-Trip an Foot, dort wird Shell-Command ausgeführt (siehe §7) |

Actions sind chainable: ein Hook kann mehrere Actions sequenziell ausführen.

## 7. Foot-side Shell-Hooks (`FOOT_SHELL`)

Manche Hooks brauchen Privilegien des **End-Users** — z.B. ein lokales
`pre-commit`-Script ausführen, eine Datei im User-Workspace lesen, eine
Native-Notification feuern. Brain kann das nicht direkt (läuft als Brain-Pod,
nicht als End-User).

Mechanik:

1. Hook-Action `FOOT_SHELL` mit `command: "git diff --cached"` wird auf Brain
   evaluiert.
2. Brain schickt eine WS-Message `HOOK_SHELL_EXEC` an den Foot-Client der
   Session (gleiche Session-Affinity wie Tool-Client-Calls).
3. Foot führt das Kommando aus, sendet `HOOK_SHELL_RESULT` mit
   exitCode/stdout/stderr zurück.
4. Brain wartet (mit Timeout) und entscheidet auf Basis des Results:
   `exitCode != 0` → Block, sonst Continue.

Voraussetzung: aktive WS-Verbindung von Foot. Wenn Foot offline: Hook ist
no-op (mit Log-Warning) oder `Block` (Konfigurierbar:
`onFootMissing: SKIP | BLOCK`).

## 8. Architektur-Eingriff

### 8.1 `HookDispatcher` (neuer Service)

```java
@Service
@RequiredArgsConstructor
public class HookDispatcher {

    private final HookRegistry registry;       // Spring-Beans + kompilierte Configs
    private final RecipeResolver recipeResolver;

    public HookContext dispatch(HookEvent event, HookContext ctx) {
        List<HookHandler> handlers = registry.handlersFor(event, ctx);

        HookContext current = ctx;
        for (HookHandler h : handlers) {
            HookResult result = h.invoke(current);
            switch (result) {
                case Continue() -> {}
                case Mutate(HookContext modified) -> current = modified;
                case Block(String reason, BlockSeverity sev) -> throw new HookBlockException(reason, sev);
            }
        }
        return current;
    }
}
```

`HookBlockException` ist runtime — der Aufrufer fängt sie ab und reagiert
gemäß `severity`.

### 8.2 Integration in `ContextToolsApi.doInvoke`

```java
public Map<String, Object> doInvoke(ToolCall call, ToolInvocationContext ctx) {
    HookContext pre = HookContext.forTool(call, ctx);
    try {
        pre = hookDispatcher.dispatch(PRE_TOOL_USE, pre);
    } catch (HookBlockException e) {
        return blockedResult(e);   // bei DENY_SOFT
        // bei DENY_HARD: Exception propagiert hoch zur Engine, dort Inbox-Item
    }

    Map<String, Object> result = dispatcher.invoke(call.toolName(), pre.toolInput(), ctx);

    HookContext post = pre.withToolOutput(result);
    post = hookDispatcher.dispatch(POST_TOOL_USE, post);

    return (Map<String, Object>) post.toolOutput();
}
```

Existierende Aufrufe (`HistoryTagBuilder`, `ReadStateService`) bleiben — sie
sind selbst Hook-Kandidaten, könnten später auf das Hook-System portiert
werden. v1: koexistieren.

### 8.3 Integration in `ChatBehavior` / `AiChat`

```java
public class ChatBehavior {

    public AiMessages chat(AiMessages systemPrompt, AiMessages history) {
        HookContext pre = HookContext.forSampling(systemPrompt, history, ctx);
        pre = hookDispatcher.dispatch(PRE_SAMPLING, pre);

        AiMessages response = aiChat.chat(pre.systemPrompt(), pre.history());

        HookContext post = pre.withLlmResponse(response);
        post = hookDispatcher.dispatch(POST_SAMPLING, post);

        return (AiMessages) post.llmResponse();
    }
}
```

`POST_SAMPLING` läuft **vor** Tool-Dispatch — Hooks können Tool-Uses
inspizieren und z.B. ein bestimmtes Tool aus der Response strippen
(Mutate-Result mit reduzierter `llmToolUses`-Liste).

### 8.4 Integration in `LaneScheduler` (Process-Lifecycle)

`ProcessSpawn`, `ProcessStop`, `SubprocessStop`, `SessionStart`, `SessionEnd`
werden im `LaneScheduler` bzw. `ProcessLifecycleService` gefeuert. Identisches
Pattern: `hookDispatcher.dispatch(...)` mit passendem Event und Context.

### 8.5 `HookRegistry`

```java
@Service
public class HookRegistry {

    private final Map<HookEvent, List<HookHandler>> staticHandlers;  // Spring-Beans
    private final SettingsHookCompiler settingsCompiler;
    private final RecipeHookCompiler recipeCompiler;

    /** Liefert alle relevanten Handler in korrekter Reihenfolge. */
    public List<HookHandler> handlersFor(HookEvent event, HookContext ctx) {
        List<HookHandler> result = new ArrayList<>();
        result.addAll(staticHandlers.getOrDefault(event, List.of()));
        result.addAll(settingsCompiler.compile(event, ctx.tenantId(), ctx.projectId()));
        result.addAll(recipeCompiler.compile(event, ctx.processId()));
        return sortByPriorityDesc(result);
    }
}
```

`SettingsHookCompiler` und `RecipeHookCompiler` cachen ihre Resultate per
Tenant/Project bzw. Recipe-Name (Cache-Invalidation bei Settings-Update via
Event-Bus oder TTL).

## 9. Telemetrie

Per Hook-Invocation ein Span im Trace-System:

```
hook.dispatch
  event=PRE_TOOL_USE
  handler=DotEnvFileGuardHook
  result=BLOCK
  reason="Edit auf .env-Datei nicht erlaubt"
  durationMs=2
```

Counter `hook.invocations.total{event,result}` und Histogram
`hook.duration.ms{event,handler}`. Hilft, langsame oder dauer-blockierende
Hooks zu identifizieren.

## 10. Sicherheit

- **Settings-Hooks sind sandboxed:** sie können nur built-in Actions nutzen
  (siehe §6), nicht beliebigen Java-Code laden. Java-Code-Hooks brauchen
  Spring-Bean-Deployment (Operator-Privileg).
- **Webhook-Actions:** Outbound-URL muss gegen eine Tenant-Allowlist
  geprüft werden (`vance.hooks.webhook.allowedHosts`). Default-Deny, sonst
  exfiltrieren Hooks Daten.
- **Webhook-Timeouts:** 5 s default, hart konfigurierbar. Hook darf den
  Turn-Loop nicht aufhalten.
- **Foot-Shell:** läuft mit User-Privilegien — der User hat sich beim Login
  authentifiziert. Tenant-Admin kann Foot-Shell-Hooks per Setting deaktivieren
  (`vance.hooks.footShell.enabled: false`).
- **Hook-Loops verhindern:** ein Hook, der ein Tool aufruft, darf nicht
  rekursiv weitere Hooks auslösen. Max-Depth-Counter im `HookContext`
  (default 3).

## 11. Implementation-Stufen

### Stufe 1 — Core-API + Dispatcher (1 Tag)
- `HookEvent`, `HookContext`, `HookResult`, `HookHandler`.
- `HookDispatcher` + `HookRegistry` mit nur Spring-Bean-Quelle.
- Integration in `ContextToolsApi.doInvoke` für `PRE_TOOL_USE` / `POST_TOOL_USE`.

### Stufe 2 — Sampling-Hooks (0,5 Tage)
- `PRE_SAMPLING` / `POST_SAMPLING` im `ChatBehavior`.
- Test-Hook (`PrePromptLoggerHook`) zum Sanity-Check.

### Stufe 3 — Lifecycle-Hooks (1 Tag)
- `PROCESS_SPAWN`, `PROCESS_STOP`, `SUBPROCESS_STOP` im `LaneScheduler`.
- `SESSION_START`, `SESSION_END`, `PRE_USER_PROMPT_SUBMIT` im Session-Layer.

### Stufe 4 — Settings-Compiler (1,5 Tage)
- YAML-Schema für `vance.hooks.*`.
- `SettingsHookCompiler` mit Built-in-Actions (BLOCK, LOG, MUTATE_FIELD).
- Cascade-Test (Tenant + Project gleichzeitig).

### Stufe 5 — Recipe-Hooks (0,5 Tage)
- `recipe.params.hooks` parsen.
- `RecipeHookCompiler` als Adapter auf den Settings-Compiler.

### Stufe 6 — Webhook + Audit-Action (0,5 Tage)
- `WEBHOOK`-Action mit Tenant-Allowlist und Timeout.
- `PERSIST_AUDIT`-Action mit Collection-Auto-Create.

### Stufe 7 — Foot-Shell-Hooks (1 Tag)
- WS-Message-Types `HOOK_SHELL_EXEC` / `HOOK_SHELL_RESULT` in `vance-api`.
- Foot-Handler im `vance-foot` (Picocli-Modul kann `ProcessBuilder` nutzen).
- Brain wartet mit Future + Timeout.

### Stufe 8 — Inbox-Block-Approval (1 Tag)
- `DENY_HARD` erzeugt Inbox-Item `HOOK_APPROVAL` mit `accept/reject`.
- Auf `accept`: Tool wird nochmal versucht, diesmal mit `hookBypass: true`
  im Context (Hook darf das prüfen).
- Auf `reject`: Process bekommt Tool-Failure-Result.

### Stufe 9 — Tests (1 Tag)
```java
@Test void preToolUseBlockReturnsBlockedResultForSoftDeny();
@Test void postToolUseMutationChangesPersistedOutput();
@Test void settingsHookMatchesByToolNameAndArgRegex();
@Test void cascadeOrderIsBeanThenTenantThenProjectThenRecipe();
@Test void webhookActionRespectsAllowedHosts();
@Test void footShellHookTimesOutAndProducesBlock();
@Test void hookDepthLimitPreventsRecursiveDispatch();
```

Plus Integration-Test in `qa/ai-test/`: Process mit `.env`-Guard-Hook,
LLM versucht `edit_file(.env)` → Inbox-Item erscheint, User accepts,
Edit gelingt.

**Gesamt-Aufwand:** 7–8 Tage.

## 12. Trade-offs

### 12.1 Performance

Jeder Hook-Event kostet einen Methodenaufruf, im Worst Case eine
Settings-Lookup-Kette (gecached). Für `PRE_TOOL_USE` / `POST_TOOL_USE` ist
das pro Tool-Call relevant — Overhead muss <1 ms bleiben. Bei
Webhook-Actions explodiert die Latenz (~5–500 ms je nach Endpoint) — wer
sie nutzt, weiß was er tut.

### 12.2 Komplexitätsexplosion

Hooks sind ein Distributed-Event-System. Falsch konfigurierte Hooks können
Engines stall'n, Token-Kosten explodieren lassen (Mutate-Hook injiziert
Riesen-Kontext), oder versehentlich blocken. Mitigation: Telemetrie (§9),
Dry-Run-Modus (`hookDispatchMode: DRY_RUN` → logged, ignoriert Result).

### 12.3 Inbox-Approval-UX

`DENY_HARD` mit Inbox-Item kann den User nerven, wenn ein Hook auf häufige
Tool-Calls feuert. Mitigation: `INBOX_ITEM`-Action kann `cooldown` setzen
(„nicht öfter als 1× pro Stunde derselbe Hook für diesen Process").

### 12.4 Hook-Reihenfolge-Bugs

Wenn ein User einen Recipe-Hook gegen einen Spring-Bean-Hook erwartet,
gewinnt der Spring-Bean (höhere Cascade-Stufe). Das kann frustrieren.
Dokumentation in `specification/hooks.md` mit Sequenz-Diagrammen.

### 12.5 Abgrenzung zu Audit-Logging

Heutige `LlmTraceRecorder` / Audit-Log-Mechaniken bleiben — Hooks sind nicht
deren Ersatz. Hooks sind **konfigurierbarer User-Code**, Trace ist
**System-Telemetrie**. Wer wirklich alles auditieren will, nutzt einen
Hook **plus** Trace.

## 13. Was wir NICHT tun

- **Keine clientseitige Hook-Konfiguration in der Web-UI.** v1 ist
  YAML/Bean-Code. Visual-Editor ist späteres Tooling.
- **Keine Cron-Hooks** (zeitgesteuerte Hooks ohne User-Aktion). Für
  Scheduled-Tasks gibt es `specification/auto-dream.md`,
  `specification/public/scheduler.md` und Quartz-Routinen.
- **Keine Hook-Inheritance über Parent-Process-Boundaries hinaus.** Ein
  Subprocess sieht die Hooks seines eigenen Recipes + die Tenant-/Project-
  Hooks, **nicht** Hook-Configs des Parent-Process. Vermeidet implizite
  Side-Effects.
- **Keine Mutate-Action auf `llmResponseText`.** Den LLM-Output post-hoc
  umzuschreiben würde Trace-Integrität brechen. Nur `llmToolUses` und
  Pre-Sampling-Inputs sind mutierbar.

## 14. Offene Fragen

### 14.1 Async-Hooks?
Heute synchron im Turn-Loop. Für reine Side-Effect-Hooks (LOG, WEBHOOK,
PERSIST_AUDIT) wäre Fire-and-Forget besser. Vorschlag: `async: true`-Flag
in der Action-Config — der Hook läuft auf einem ExecutorService, Engine
wartet nicht. Block/Mutate-Hooks bleiben sync.

### 14.2 Hook-Versionierung?
Wenn ein Tenant ein Hook-Set hat und Vance-Brain updated wird, könnte das
HookContext-Schema sich ändern. Vorschlag: in der Config ein
`schemaVersion`-Feld, Compiler weigert sich bei Mismatch — verhindert
silent breakage.

### 14.3 UI-Visualisierung
Soll die Web-UI (Insights-Editor) zeigen, welche Hooks für einen Process
aktiv waren? Wäre wertvoll für Debugging, aber neuer Editor-Aufwand.
Verschoben auf nach v1.

### 14.4 Recipe-Hooks vs. Pre-Activated Bundles
`planning/archive/dynamic-tool-bundles.md` führt `bundleConfig.preActivated` ein
(Bundle wird beim Process-Spawn promotet). Ähnlicher Zweck wie ein
`PROCESS_SPAWN`-Hook der ein Bundle aktiviert. Vorschlag: beide
Mechanismen koexistieren, Bundle-PreActivation ist die deklarative
Kurzform, Hook-basiert ist die programmierbare Langform.

## 15. Referenz

- `services/api/messages.ts` (Claude Code) — `normalizeMessagesForAPI`,
  Vorbild für PostSampling-Inspection
- `utils/hooks/types.ts` + `utils/hooks/postSamplingHooks.ts` — Hook-Schema
- `planning/archive/dynamic-tool-bundles.md` — Bundle-PreActivation als
  Alternative zu Process-Spawn-Hooks
- `planning/archive/brain-context-assembler.md` §4, §7 — bestehende Hook-Punkte
  (`ContextToolsApi.doInvoke`), die das neue System mitnutzt
- `specification/public/settings-system.md` — Cascade-Mechanik, in die
  `vance.hooks.*` einsortiert wird
- `specification/public/recipes.md` §6 — `params`-Block, in den `hooks` einzieht
- `specification/public/architektur-scopes-clients.md` — Foot-Affinität, Basis
  für `FOOT_SHELL`-Hooks
- `instructions/_todo.md` — TODO „hooks im foot/brain?"
