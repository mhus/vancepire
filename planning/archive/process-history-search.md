# Process History Search — durchsuchbare Chat-Persistenz mit Markern

> Erweiterung der bestehenden Chat-Persistenz (`ChatMessageDocument`,
> `ChatMessageService`) um **Marker-Tags** und ein **Such-/Recall-Tool**
> für Engines. Ziel: Wenn die LLM in einem späteren Turn auf vergangene
> Aktivitäten (Datei-Edits, Plan-Schritte, Tool-Calls, User-Inputs)
> zugreifen muss — auch nach Memory-Compaction — kann sie die History
> gezielt durchsuchen und einzelne Turns vollständig zurück in den
> Kontext holen.
>
> Verwandt: `planning/archive/brain-context-assembler.md` (Read-State, dedup) —
> bleibt davon unabhängig. Diese Erweiterung berührt den Assembler-Plan
> nicht.
>
> Stand: 2026-05-10.

---

## 0. Was bleibt, was wächst, was kommt neu

| Komponente | Modul | Status |
|---|---|---|
| `ChatMessageDocument` | `vance-shared` | **Wächst.** Neues Feld `tags: Set<String>`. |
| `ChatMessageRepository` | `vance-shared` | **Wächst.** Neue Finder für Tag-/Text-Suche. |
| `ChatMessageService` | `vance-shared` | **Wächst.** `search(...)`, `tag(...)` (atomares add). |
| `MemoryCompactionService` | `vance-brain` | **Bleibt unverändert.** Originale stehen weiterhin in Mongo mit `archivedInMemoryId` gesetzt — `history_search` traversiert auch archivierte Rows. |
| `ToolDispatcher` / `ContextToolsApi` | `vance-brain` | **Wächst.** Hook nach erfolgreichem `doInvoke` setzt `TOOL_CALL:*` + `RESOURCE:*` Tags auf der assistant-Message des Turns. |
| Arthur-Engine | `vance-brain` | **Wächst.** Hooks bei `PLAN_STEP_STARTED|DONE` setzen Tags. |
| `HistorySearchTool` / `HistoryRecallTool` | `vance-brain` (neu) | Brain-Built-In-Tools, deferred (LLM aktiviert per `describe_tool`). |
| `ChatMessageDocument.tags`-Backfill | – | Default leeres Set, keine Migration nötig. Alte Rows haben keine Tags und tauchen bei Tag-Filtern nicht auf — bei Text-Suche schon. |

Keine neue Collection, keine neue Service-Klasse. Persistenz-Architektur bleibt, wir hängen nur Marker dran.

---

## 1. Hintergrund

Aktuell kann die LLM ausschließlich auf das schauen, was im Prompt steht:

```
Heutiger Replay-Pfad:
  ChatMessageService.activeHistory(...)       → Rows ohne archivedInMemoryId
        │
        ▼
  langchain4j-Call mit allen aktiven Messages
```

Was passiert nach Compaction:

```
  MemoryCompactionService rollt Rows in ARCHIVED_CHAT-Memory
        │
        ▼
  ChatMessageDocument.archivedInMemoryId = <memoryId>
        │
        ▼
  activeHistory(...) liefert sie nicht mehr — Modell sieht NUR die Summary.
  Rohdaten stehen weiterhin in Mongo, sind aber für die LLM unsichtbar.
```

Die LLM weiß: „Ich habe vor 50 Turns Datei X editiert", findet aber den Pfad nicht mehr im Prompt. Heute muss sie raten oder den Workspace neu durchsuchen.

**Lösung:** Die Rohdaten sind sowieso schon da. Wir markieren sie beim Schreiben mit Tags und geben der LLM ein Tool, mit dem sie gezielt nachschlagen + einzelne Turns zurückholen kann. Default-Sicht (Replay) bleibt billig; Detail-Recall ist explizit.

---

## 2. Zielarchitektur

```
ChatMessageDocument
  ├─ tenantId/sessionId/thinkProcessId
  ├─ role, content, createdAt
  ├─ archivedInMemoryId  (heute: aus Replay, drin in Mongo)
  └─ tags: Set<String>   (NEU)
         ▲
         │
  ┌──────┴──────────────────────────────────────┐
  │ Wer setzt Tags:                              │
  │ • Tool-Dispatcher-Hook (TOOL_CALL/RESOURCE)  │
  │ • Arthur-Engine (PLAN_STEP_*)                │
  │ • User-Input-Persister (USER_INPUT, implizit │
  │   per role, kein eigener Tag nötig)          │
  │ • Engine bei Tool-Exception (ERROR)          │
  │ • Plan-Mode-Übergänge (MODE:*)               │
  └──────────────────────────────────────────────┘

LLM-zugängliche Sicht:
  ┌──────────────────────────────────────────────┐
  │ history_search(tags?, query?, since?, limit) │
  │     → { hits: [{ turnId, snippet, tags }] }  │
  │                                              │
  │ history_recall(turnIds)                      │
  │     → { turns: [{ turnId, role, content }] } │
  └──────────────────────────────────────────────┘
```

`history_search` traversiert **alle** Rows des Processes (auch archivierte) — das ist der ganze Punkt. `history_recall` lädt Vollinhalt einzelner Turns in den Kontext, aber **nur** die explizit angeforderten — keine Auto-Expansion.

---

## 3. Datenmodell — `ChatMessageDocument`

Ein neues Feld, ein Mongo-Index dazu.

### 3.1 Feld

```java
// in ChatMessageDocument

/** Marker-Tags für die LLM-zugängliche Suche. Append-only — Engines/Tools
 *  fügen typisierte Marker zur Klassifikation hinzu, niemals zur Entfernung.
 *  Konvention: TYPE oder TYPE:VALUE. Beispiele:
 *  - "TOOL_CALL:client_file_edit"
 *  - "RESOURCE:CLIENT_FILE:/abs/path/Foo.java"
 *  - "FILE_EDIT"
 *  - "PLAN_STEP_STARTED:cleanup-debug-logs"
 *  - "ERROR"
 *  Set, nicht List — Mehrfach-Tagging derselben Message ist ein Spezialfall
 *  (mehrere Tool-Calls in einem Turn), aber jedes Tag ist einzigartig. */
@Builder.Default
private Set<String> tags = new LinkedHashSet<>();
```

`LinkedHashSet` (nicht `HashSet`) für stabile Reihenfolge bei Debug-Ausgaben — der Performance-Unterschied ist hier irrelevant.

### 3.2 Mongo-Indizes

Bestehender Index bleibt; zwei kommen dazu:

```java
@CompoundIndexes({
    // (bestehend) Hot-Path: history-by-process
    @CompoundIndex(
        name = "tenant_session_process_time_idx",
        def = "{ 'tenantId': 1, 'sessionId': 1, 'thinkProcessId': 1, 'createdAt': 1 }"),

    // (NEU) Tag-Filter pro Process
    @CompoundIndex(
        name = "tenant_process_tags_time_idx",
        def = "{ 'tenantId': 1, 'thinkProcessId': 1, 'tags': 1, 'createdAt': -1 }"),

    // (NEU) Text-Index auf content für Volltextsuche
    //   Mongo-only — TextIndexed-Annotation auf dem Feld:
})
public class ChatMessageDocument {
    ...
    @TextIndexed
    private String content = "";
    ...
}
```

**Vorsicht:** ein Mongo-Text-Index pro Collection. Falls bereits einer existiert (z.B. auf `DocumentDocument`), kein Konflikt — verschiedene Collections. Falls in `chat_messages` schon ein Text-Index existiert: prüfen, ggf. erweitern, statt einen zweiten zu legen.

---

## 4. Tag-Taxonomie

Strings mit Konvention, kein Enum. Wachsen darf wachsen — kein Schema-Refactor pro neuem Tag-Typ.

| Tag | Wer setzt | Bedeutung |
|---|---|---|
| `TOOL_CALL:<tool_name>` | Tool-Dispatcher-Hook nach erfolgreichem `doInvoke` | „In diesem Turn wurde dieses Tool aufgerufen" |
| `RESOURCE:<typed-key>` | gleicher Hook, sofern Tool ein `write`-Label trägt | typed-key: `CLIENT_FILE:/abs/path`, `WORKSPACE:<process-id>/<rel>`, `DOCUMENT:<docId>` |
| `FILE_EDIT` / `FILE_WRITE` | Hook, denormalisiert für schnelle Filter | redundant zu `RESOURCE:` aber billiger zu indexieren |
| `DOC_EDIT` / `DOC_DELETE` | Hook | gleiche Denormalisierung für Document-Tools |
| `PLAN_STEP_STARTED:<plan-item-name>` | Arthur (oder generische Plan-Engine-Basis) bei TODO-Transition `pending → in_progress` | Anker für „wann hat Plan-Schritt X begonnen" |
| `PLAN_STEP_DONE:<plan-item-name>` | gleiche Quelle bei `in_progress → done` | |
| `ERROR` | Engine, wenn ein Tool-Call eine Exception wirft (zusätzlich zum normalen `TOOL_CALL:`) | „in diesem Turn ging etwas schief" |
| `MODE:plan` / `MODE:execute` | Plan-Mode-Übergang in Arthur | Anker für Mode-Wechsel |

**Was wir bewusst NICHT taggen v1:**
- `USER_INPUT` — `role == USER` reicht, kein zusätzlicher Tag.
- `INSIGHT` — bräuchte ein `record_insight`-Tool oder eine Heuristik. Späterer Schritt; Connection zum Knowledge-Graph noch zu klären.
- Granulare Plan-Item-State-Diffs (`PLAN_ITEM_ADDED`, `PLAN_ITEM_REMOVED`) — erst wenn ein Konsument das braucht.

### 4.1 Tag-Granularität: pro Turn, nicht pro Tool-Call

Eine assistant-Message kann mehrere Tool-Calls enthalten. Wir taggen die Message mit **allen** Tools/Resources die in dem Turn berührt wurden. Beispiel: ein Turn editiert drei Dateien → drei `RESOURCE:CLIENT_FILE:...` Tags + `FILE_EDIT` + drei `TOOL_CALL:client_file_edit` (durch Set dedupliziert auf einen).

Tool-Call-Granularität wäre möglich, würde aber pro Tool-Call ein eigenes Document-Insert verlangen. Aktueller Replay-Pfad hat 1 `ChatMessageDocument` pro Turn — den Vertrag behalten wir.

---

## 5. Wer setzt welche Tags (Hook-Punkte)

### 5.1 Tool-Dispatcher-Hook — `TOOL_CALL:` + `RESOURCE:` + denormalisierte Marker

Zentral, datengetrieben. In `ContextToolsApi.doInvoke(...)` direkt nach erfolgreichem `dispatcher.invoke(...)`:

```java
// pseudo, real implementation goes through ChatMessageService.tag(...)
private Map<String, Object> doInvoke(String name, Map<String, Object> params) {
    listener.before(name);
    long startMs = System.currentTimeMillis();
    try {
        Map<String, Object> result = dispatcher.invoke(name, params, ctx, this);
        listener.after(name, System.currentTimeMillis() - startMs, null);

        // NEW: history tagging
        Set<String> tags = computeTags(name, params, result, ctx);
        if (!tags.isEmpty() && currentAssistantTurnId() != null) {
            chatMessageService.tag(currentAssistantTurnId(), tags);
        }

        // (bestehend) activationRefresh ...
        return result;
    } catch (RuntimeException e) {
        listener.after(name, System.currentTimeMillis() - startMs, e);
        // NEW: ERROR-Tag setzen
        if (currentAssistantTurnId() != null) {
            chatMessageService.tag(currentAssistantTurnId(),
                Set.of("TOOL_CALL:" + name, "ERROR"));
        }
        throw e;
    }
}
```

`computeTags`-Logik (in einem schmalen `HistoryTagBuilder`-Service):

```java
public Set<String> computeTags(String tool, Map<String,Object> params,
                               Map<String,Object> result, ToolInvocationContext ctx) {
    Set<String> tags = new LinkedHashSet<>();
    tags.add("TOOL_CALL:" + tool);

    Tool resolved = dispatcher.resolve(tool, ctx).map(Resolved::tool).orElse(null);
    if (resolved == null) return tags;
    Set<String> labels = resolved.labels();
    if (!labels.contains("write")) return tags;

    String resourceKey = null;
    if (labels.contains("client-file")) {
        Object p = result.get("path");
        if (p instanceof String s) {
            resourceKey = "CLIENT_FILE:" + Path.of(s).toAbsolutePath().normalize();
            tags.add("FILE_EDIT");
        }
    } else if (labels.contains("workspace")) {
        Object p = result.get("path");
        if (p instanceof String s) {
            resourceKey = "WORKSPACE:" + ctx.processId() + "/" + s;
            tags.add("FILE_EDIT");
        }
    } else if (labels.contains("document")) {
        Object id = result.getOrDefault("documentId", result.get("docId"));
        if (id instanceof String s) {
            resourceKey = "DOCUMENT:" + s;
            tags.add("DOC_EDIT");
        }
    }
    if (resourceKey != null) tags.add("RESOURCE:" + resourceKey);
    return tags;
}
```

**Voraussetzung:** Write-Tools tragen Resource-Type-Labels (`client-file` / `workspace` / `document`). Eigener Migrationsschritt — siehe §9.

**„currentAssistantTurnId":** Engines wissen welche `ChatMessageDocument`-Id ihre aktuelle Turn-Message hat (sie haben sie gerade selbst appended). Diese muss in den `ContextToolsApi`-Konstruktor reingereicht werden — ein neuer optionaler Parameter. Wenn null (z.B. bei System-internen Tool-Calls außerhalb eines Engine-Turns): kein Tagging. Kein Fail.

### 5.2 Engine-Hook — `PLAN_STEP_*`

In `ArthurEngine` (und perspektivisch `VogonEngine` / `MarvinEngine`) — überall wo `TodoItem.status` mutiert wird:

```java
// pseudo
private void transitionTodo(TodoItem item, TodoStatus next) {
    item.setStatus(next);
    String tag = switch (next) {
        case IN_PROGRESS -> "PLAN_STEP_STARTED:" + item.getName();
        case DONE        -> "PLAN_STEP_DONE:" + item.getName();
        default          -> null;
    };
    if (tag != null && currentAssistantTurnId != null) {
        chatMessageService.tag(currentAssistantTurnId, Set.of(tag));
    }
}
```

Plan-Mode-Übergang analog mit `MODE:plan` / `MODE:execute`.

### 5.3 Was nicht extra getagged wird

User-Messages: `role == USER` ist schon Filter genug.
Assistant-Messages ohne Tool-Call: kein Tag — sie tauchen bei text-search auf, das reicht.

---

## 6. `ChatMessageService`-Erweiterungen

Zwei neue Methoden. Datenhoheit bleibt im Service, kein direkter Mongo-Zugriff von außen.

```java
// NEW: atomares Tag-Hinzufügen, idempotent
public void tag(String messageId, Set<String> newTags) {
    if (newTags == null || newTags.isEmpty()) return;
    Query q = new Query(Criteria.where("_id").is(messageId));
    Update u = new Update().addToSet("tags").each(newTags.toArray());
    mongoTemplate.updateFirst(q, u, ChatMessageDocument.class);
}

// NEW: Suche
public List<ChatMessageDocument> search(SearchQuery q) {
    Criteria c = Criteria.where("tenantId").is(q.tenantId())
                         .and("thinkProcessId").is(q.thinkProcessId());
    if (!q.tags().isEmpty()) {
        c = c.and("tags").all(q.tags());  // AND across tags
    }
    if (q.since() != null) {
        c = c.and("createdAt").gte(q.since());
    }
    Query mongoQ;
    if (q.text() != null && !q.text().isBlank()) {
        TextCriteria tc = TextCriteria.forDefaultLanguage().matching(q.text());
        mongoQ = TextQuery.queryText(tc).addCriteria(c)
                          .sortByScore()
                          .with(Sort.by(Sort.Direction.DESC, "createdAt"))
                          .limit(q.limit());
    } else {
        mongoQ = new Query(c).with(Sort.by(Sort.Direction.DESC, "createdAt"))
                             .limit(q.limit());
    }
    return mongoTemplate.find(mongoQ, ChatMessageDocument.class);
}

public record SearchQuery(
    String tenantId,
    String thinkProcessId,
    Set<String> tags,
    @Nullable String text,
    @Nullable Instant since,
    int limit  // 1..50
) {}
```

`addToSet` ist atomar — race-frei, falls zwei Tool-Calls in unterschiedlichen Threads die gleiche Message taggen. Existierende Tags bleiben unangetastet.

---

## 7. Brain-Built-In-Tools

Zwei Tools, beide `labels = {"read"}`, beide deferred (Schemata erst nach `describe_tool` ausgeliefert — sparen Tokens für die seltenen Fälle, in denen die LLM tatsächlich zurückblättern muss).

### 7.1 `history_search`

```java
@Component
@RequiredArgsConstructor
public class HistorySearchTool implements Tool {

    private static final Map<String,Object> SCHEMA = Map.of(
        "type", "object",
        "properties", Map.of(
            "tags", Map.of(
                "type", "array",
                "items", Map.of("type", "string"),
                "description", "Marker tags to filter by (AND). Examples: "
                    + "FILE_EDIT, DOC_EDIT, PLAN_STEP_STARTED:cleanup, "
                    + "RESOURCE:CLIENT_FILE:/abs/path, TOOL_CALL:client_file_edit, "
                    + "ERROR, MODE:plan."),
            "query", Map.of(
                "type", "string",
                "description", "Optional full-text query against message content."),
            "since", Map.of(
                "type", "string",
                "description", "Optional ISO-8601 timestamp (inclusive)."),
            "limit", Map.of(
                "type", "integer",
                "description", "Max hits (default 10, max 50).")));

    @Override public String name() { return "history_search"; }
    @Override public String description() {
        return "Search this process's past conversation history, including "
             + "turns no longer in the active context window. Returns turn IDs "
             + "+ short snippets; use history_recall to load full turn content.";
    }
    @Override public boolean deferred() { return true; }
    @Override public String searchHint() {
        return "look up earlier turns, files edited, plan steps, "
             + "previous decisions, past tool calls";
    }
    @Override public Set<String> labels() { return Set.of("read"); }
    @Override public Map<String,Object> paramsSchema() { return SCHEMA; }

    @Override
    public Map<String,Object> invoke(Map<String,Object> params, ToolInvocationContext ctx) {
        // validate, build SearchQuery, call chatMessageService.search(...)
        // map hits to { turnId, createdAt, role, tags, snippet (first 200 chars) }
    }
}
```

### 7.1a `list_edited_resources` (v2)

Spezialisierter „what have I touched"-Endpoint — verhindert dass die LLM
faul den `history_search` → manuelle Dedup-Schritt überspringt.

```
Tool: list_edited_resources
Description: List the deduplicated set of resources (client files,
             workspace files, documents) edited within this process.
Params:
  scope:     "process" | "children" | "session" (default "process")
  since:     optional ISO-8601 timestamp (lower bound)
  sinceTag:  optional marker tag whose latest occurrence acts as the
             floor (e.g. "PLAN_STEP_STARTED:cleanup", "MODE:execute",
             "FILE_EDIT", "ERROR"). When set and resolvable, wins
             over `since`; when unresolvable, falls through to `since`.
Returns:
  { resources: [{ type, key }], count, scope, since?, resolvedFrom? }
```

Implementation: Mongo aggregation pipeline
({match → unwind → match → group → sort}) over `chat_messages.tags`
with prefix `RESOURCE:`. The `RESOURCE:` prefix is stripped in the
response, so the LLM sees `CLIENT_FILE:/abs/Foo.java` and not the raw
tag form.

Deferred — same activation pattern as the other two history tools.
`read-only` labelled. Strictly tenant + process scoped via the same
`HistoryScopeResolver` that `history_search` uses.

### 7.2 `history_recall`

```java
@Component
@RequiredArgsConstructor
public class HistoryRecallTool implements Tool {

    private static final Map<String,Object> SCHEMA = Map.of(
        "type", "object",
        "properties", Map.of(
            "turnIds", Map.of(
                "type", "array",
                "items", Map.of("type", "string"),
                "description", "Turn IDs from a prior history_search call.")),
        "required", List.of("turnIds"));

    @Override public String name() { return "history_recall"; }
    @Override public String description() {
        return "Load the full content of one or more past turns into context. "
             + "Use sparingly — each recalled turn costs the full message tokens.";
    }
    @Override public boolean deferred() { return true; }
    @Override public String searchHint() {
        return "read full content of an earlier turn returned by history_search";
    }
    @Override public Set<String> labels() { return Set.of("read"); }
    @Override public Map<String,Object> paramsSchema() { return SCHEMA; }

    @Override
    public Map<String,Object> invoke(Map<String,Object> params, ToolInvocationContext ctx) {
        // Limit auf max 10 turnIds pro Aufruf — Schutz vor "lade alles zurück".
        // Per ID lookup; nur Rows zurückgeben deren tenantId+thinkProcessId zu ctx passen.
        // → Tenant-Isolation muss strikt sein.
    }
}
```

**Sicherheit:** Beide Tools filtern strikt auf `ctx.tenantId() + ctx.processId()`. Cross-Process- oder Cross-Tenant-Lookup ist v1 ausgeschlossen.

### 7.3 Discovery-Hint

Damit die LLM die Tools überhaupt findet, werden ihre `searchHint`-Strings im Discovery-Block aller Engines gelistet (Standard-Mechanik aus `tool-schema-deferral.md`). Recipes können sie für bestimmte Engines deaktivieren (`disabledTools: [history_search, history_recall]`), falls jemand eine engere Engine bauen will.

---

## 8. Engine-Integration

Engines müssen lediglich `ChatMessageService.tag(...)` rufen können. Konkrete Touchpoints:

1. **Tool-Dispatcher-Hook** ist die Hauptquelle. Implementiert in `ContextToolsApi` — alle Engines profitieren automatisch.
2. **Arthur**: bei TODO-Transitionen (`PLAN_STEP_*`), bei Plan-Mode-Wechsel (`MODE:*`).
3. **Vogon / Marvin / Eddie**: keine v1-Anpassung — `TOOL_CALL:*` und `RESOURCE:*` werden über den Dispatcher-Hook abgedeckt. Plan-spezifische Tags können später nachgezogen werden.

Der Engine-Turn-Build muss die `currentAssistantTurnId` an den `ContextToolsApi` reichen — neuer optionaler Parameter. Wenn nicht gesetzt: kein Tagging, kein Fail, nur Log-DEBUG.

---

## 9. Tool-Label-Migration (Voraussetzung für `RESOURCE:`-Tags)

Damit der Dispatcher-Hook Resource-Keys bilden kann, brauchen Write-Tools ein Resource-Type-Label (`client-file` / `workspace` / `document`). Aufgeteilt in drei Phasen, jede einzeln mergebar:

### 9.1 Phase A — Filesystem-Tools (Foot + Brain-Workspace)

| Tool | Datei | Labels heute | Labels nach |
|---|---|---|---|
| `client_file_edit` | `vance-foot/.../ClientFileEditTool.java` | `write, side-effect` | `write, side-effect, client-file` |
| `client_file_write` | `vance-foot/.../ClientFileWriteTool.java` | `write, side-effect` | `write, side-effect, client-file` |
| `workspace_write` | `vance-brain/.../WorkspaceWriteTool.java` | (prüfen) | + `workspace` |

### 9.2 Phase B — `doc_edit` und unmittelbar verwandte Doc-Lifecycle-Tools

| Tool | Aktion |
|---|---|
| `doc_edit` | + `document` |
| `doc_copy` / `cross_doc_copy` | + `document` |
| `doc_move` / `cross_doc_move` | + `document` |
| `doc_delete` / `doc_purge` / `doc_restore` | + `document` |
| `doc_create_kind` | + `document` |
| `doc_add_tag` / `doc_remove_tag` | + `document` |
| `doc_replace_lines` | + `document` |

### 9.3 Phase C — Kind-Tools

Liste / Tree / Records / Sheet / Data / Graph / RAG — alle in `vance-brain/.../tools/kinds/`. Sammelt sich über `KindToolSupport`-Basis. Wenn die Basis ein gemeinsames Label `document` setzen kann, ist Phase C ein Einzeiler. Ansonsten ~30 Tools einzeln.

**Reihenfolge:** A vor B vor C. Nach Phase A funktioniert Edit-Tracking für Files bereits — der häufigste Use-Case. B/C kommen nach.

---

## 10. Umsetzungs-Reihenfolge

Schmaler Pfad, jede Stufe einzeln mergebar:

1. **`ChatMessageDocument.tags` + Indizes + Repository-Findern.** Reine Datenmodell-Erweiterung. Test: Persist-und-find mit Tags.
2. **`ChatMessageService.tag(...)` + `search(...)`.** Service-API mit `addToSet`-Update und `Query`/`TextQuery`. Test: idempotenz, Tag-AND, Text-Score-Sortierung, Tenant-Isolation.
3. **Tool-Label-Migration Phase A.** ClientFile + Workspace bekommen Resource-Type-Labels.
4. **Dispatcher-Hook in `ContextToolsApi.doInvoke`** + `HistoryTagBuilder`. Engines müssen `currentAssistantTurnId` durchreichen (Konstruktor-Param). Test: write-labeled Tool taggt; read-labeled nicht; Exception → `ERROR`-Tag.
5. **`HistorySearchTool` + `HistoryRecallTool`** als Brain-Built-Ins, deferred. Test: leere Suche, Tag-Suche, Text-Suche, Tenant-Filter, Limit-Cap.
6. **Arthur-Plan-Hook**: TODO-Transitionen schreiben `PLAN_STEP_*`-Tags. Test: ein Plan-Run hinterlässt drei `PLAN_STEP_STARTED:*`-Marker.
7. **Tool-Label-Migration Phase B + C.** Inkrementell.
8. **(Optional)** AI-Test in QA: Arthur editiert mehrere Files über 3 Turns, History-Compaction läuft, Arthur fragt im 4. Turn per `history_search(tags: ["FILE_EDIT"])` nach — bekommt korrekte Liste zurück. Opt-in, braucht API-Key.

---

## 11. Tests (Unit-Level)

| Test | Modul | Was es prüft |
|---|---|---|
| `ChatMessageDocumentTagsTest` | `vance-shared` | Default leeres Set, Persist/Load roundtrip |
| `ChatMessageServiceTagTest` | `vance-shared` | `tag(...)` ist idempotent, mehrere parallele tag-Aufrufe verlieren keine Tags (atomaritäts-Eigenschaft von `$addToSet`) |
| `ChatMessageServiceSearchTest` | `vance-shared` | Tag-AND, Text-Suche mit Score-Sort, since-Filter, Tenant-Isolation, Limit-Cap |
| `HistoryTagBuilderTest` | `vance-brain` | Mapping Labels → Tags pro Resource-Typ, fehlender Path → nur `TOOL_CALL:` |
| `ContextToolsApiHistoryHookTest` | `vance-brain` | Hook setzt Tags nur bei Erfolg + `currentAssistantTurnId != null` |
| `HistorySearchToolTest` | `vance-brain` | Param-Validierung, Limit-Cap (50), Tenant-Filter |
| `HistoryRecallToolTest` | `vance-brain` | Param-Validierung, max-10-Cap, Tenant-Filter |
| `ArthurPlanStepTagTest` | `vance-brain` | TODO-Transition setzt korrekten Tag mit Item-Namen |

Kein `@SpringBootTest`, kein Testcontainer für die `vance-shared`-Tests — `@DataMongoTest` reicht. Brain-Tests mit Mockito.

---

## 12. Bewusst draußen v1

| Feature | Warum nicht jetzt |
|---|---|
| Vector-Embeddings auf Chat-Turns | BM25/Text-Index reicht für die ersten Konsumenten. Embeddings können später additiv kommen — Score-Aggregation aus beiden bleibt v2. |
| Auto-Retrieve | Brain entscheidet automatisch, was zurückzuholen ist. Erst bauen, wenn der manuelle Pfad bewährt ist. |
| ~~Cross-Process-Sicht (Eddie sieht Arthur)~~ | **Implementiert in v2** — `scope=children` / `scope=session` Param auf `history_search` + `history_recall`. Resolver: `HistoryScopeResolver` über `ThinkProcessService.findDescendantIds` (BFS) bzw. `findBySession`. Tenant-Pin bleibt unconditional. |
| UI-History-Viewer im Foot/Web | Frontend-Thema. Tools liefern strukturierte Daten — UI kann später drauf aufsetzen. |
| `INSIGHT`-Marker | Braucht `record_insight`-Tool oder Knowledge-Graph-Anbindung. Eigener kleiner Plan, sobald gewünscht. |
| Granulare Plan-Item-Diff-Tags | Nur wenn ein Konsument das braucht — heute reicht `PLAN_STEP_STARTED|DONE`. |
| Rewind / Disk-Snapshots | Ist `fileHistory.ts`-Territorium. v2/getrennt — siehe Hinweis in `planning/archive/brain-context-assembler.md`. |
| Compaction-Druck auf `tags` selbst | Tags sind klein (Strings), pro Message höchstens ~10 Stück. Kein Memory-Druck zu erwarten. Wenn doch: später trimmen. |

---

## 13. Beziehung zu anderen Plänen

- `planning/archive/brain-context-assembler.md` — bleibt unverändert. ReadStateService dort kümmert sich um **Read-Dedup** (gleiche Datei nicht zweimal injizieren). Wir kümmern uns um **History-Search** (alte Turns wiederfinden). Orthogonal.
- `planning/archive/arthur-plan-mode.md` — wird im Implementations-Schritt 6 berührt (Plan-Step-Hooks), aber inhaltlich nicht widersprochen.
- `planning/rejected/tool-schema-deferral.md` — `HistorySearchTool` / `HistoryRecallTool` sind die ersten Tools, die das Deferred-Pattern für „selten genutzt, aber wichtig" exemplarisch nutzen. Gute Validierung der Deferred-Mechanik.
- `specification/public/knowledge-graph.md` — der spätere `INSIGHT`-Marker wird hier andocken; aber das ist v2.

---

## 14. Erfolgskriterien

Wenn diese Features implementiert sind, soll Folgendes funktionieren:

1. „Welche Dateien habe ich in dieser Session geändert?" → Arthur ruft `history_search({tags: ["FILE_EDIT"]})`, bekommt die Liste, kann sie zusammenfassen — auch nach Compaction.
2. „Was war nochmal die Entscheidung von vorhin zum Provider-Caching?" → Arthur ruft `history_search({query: "provider caching"})` + `history_recall([turnId])`, bekommt den Original-Turn zurück in den Kontext.
3. „Welcher Plan-Schritt hat den Fehler ausgelöst?" → `history_search({tags: ["PLAN_STEP_STARTED", "ERROR"], since: "..."})`.
4. Manuelles Audit: Operator schaut in `chat_messages`-Collection, filtert nach `tags: "ERROR"`, sieht alle fehlgeschlagenen Tool-Calls einer Session.

Wenn keiner dieser vier Use-Cases nach Implementation realistisch ist, ist der Build fehlgeschlagen.
