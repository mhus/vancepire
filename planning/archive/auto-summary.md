# Document Auto-Summary

> Implementation-Plan für automatische Tags + Summary auf Dokumenten via
> Spring-Boot-Scheduler + Jeltz-Engine.
>
> Layer: `vance-shared/document` (Schema, Service-Pfade), `vance-brain/document`
> (Scheduler + Jeltz-Driver), `SettingService` (Cascade-Toggle).

## 1. Ziel

Dokumente, die durch User-/Tool-Edits berührt wurden, bekommen automatisch
einen `summary` und eine `tags`-Liste. Trigger ist ein Per-Pod-Scheduler, der
Dirty-Documents claimt und pro Doc einen Jeltz-Process spawnt, der eine
schema-validierte `{summary, tags[]}`-Antwort liefert.

Zielgruppe: RAG-Indizierung, Document-Browser-Discovery, später
Cross-Project-Recall. Tagging + Summary sind die Datengrundlage, nicht das
Feature.

**Was das nicht ist:** kein Live-Update bei jedem Save (zu teuer), keine
User-facing Generierung im UI (separater Workflow), kein Re-Embedding
(orthogonal).

## 2. Architektur-Überblick

```
              ┌──────────────────────────────────┐
              │  DocumentSummaryScheduler        │
              │  @Scheduled(fixedDelayString=    │
              │   "${vance.autoSummary.          │
              │    intervalMs:300000}")          │
              └──────────────┬───────────────────┘
                             │ pro Tick
                             ▼
              ┌──────────────────────────────────┐
              │ projectService.findRunningByPod  │   nur Projekte mit
              │  (locationService.getPodAddress) │   Status RUNNING,
              └──────────────┬───────────────────┘   die diesem Pod gehören
                             │
                             ▼
              ┌──────────────────────────────────┐
              │ Filter: settingService           │
              │  .getBooleanValueCascade(        │
              │   project, "autoSummary.enabled")│   default true
              └──────────────┬───────────────────┘
                             │ enabled-Projekte
                             ▼
              ┌──────────────────────────────────┐
              │ Claim N Dirty-Docs via           │   atomar pro Doc:
              │ DocumentService.claimForSummary  │    summaryDirty=true ∧
              │  (project, batchSize, podId)     │    autoSummary=true ∧
              └──────────────┬───────────────────┘    claimedBy=null
                             │ pro Doc
                             ▼
              ┌──────────────────────────────────┐
              │ DocumentSummaryDriver.run(doc)   │   spawnt Jeltz,
              │  → spawn Jeltz                   │   wartet sync auf done,
              │  → readLastAssistant (JSON)      │   parsed Wrapper.data
              │  → mongoTemplate.updateFirst:    │
              │     set summary, tags,           │
              │     summarizedAt, summaryDirty=  │
              │     false, unset claimedBy,      │
              │     unset claimedBy, claimedAt   │
              └──────────────────────────────────┘
```

Eine Instanz pro Pod, kein Cluster-Lock nötig — `findRunningByPod` filtert
schon auf den eigenen Pod, und der atomare Per-Doc-Claim schützt die
Race-Fälle (`_user_<name>`-Projekte mit wechselndem Empfangs-Pod, vgl.
Memory-Notiz „User-Projekte haben keinen Home Pod").

## 3. Schema-Erweiterung `DocumentDocument`

Vier neue Felder auf `vance/vance-shared/.../document/DocumentDocument.java`:

```java
/** Opt-in marker — set at creation based on document kind, user-editable. */
private boolean autoSummary;

/** Dirty flag — set in {@link DocumentService#save} on content change. */
@Indexed
private boolean summaryDirty;

/** LLM-generated summary, written by {@link DocumentSummaryDriver}. */
private @Nullable String summary;

/** When the summary was last produced. */
private @Nullable Instant summarizedAt;

/** Pod that currently holds the claim (null = unclaimed). */
private @Nullable String claimedBy;

/** When the claim was acquired — used for stale-claim recovery. */
private @Nullable Instant claimedAt;
```

`tags` existiert bereits (Zeile 65), wird vom Driver beim Erfolg überschrieben.

**Index:** Compound-Index `(tenantId, projectId, summaryDirty, autoSummary,
claimedBy)` — primäre Claim-Query. Wenn das pro Pod alle 5min läuft, ist
dieser Index Lese-warm; gegenüber den existierenden `tenant_project_status_idx`
ist er orthogonal.

**Migration:** Bestehende Docs haben die Felder nicht (Mongo: `null`/`absent`).
`autoSummary` defaultet auf `false` (kein Boolean-Migrationsproblem,
`!= true` greift). `summaryDirty` ebenfalls `false`. Kein Bulk-Update nötig —
die Felder füllen sich beim nächsten `save()`.

## 4. `DocumentService`-Erweiterungen

### 4.1. `save()` setzt `summaryDirty` und Default-`autoSummary`

Beim Anlegen:

```java
if (doc.getMimeType() != null
        && (doc.getMimeType().startsWith("text/markdown")
            || doc.getMimeType().equals("text/plain"))) {
    doc.setAutoSummary(true);
}
```

Hardcoded MIME-Liste v1: `text/markdown`, `text/plain`. PDFs/Bilder
explizit `false` als Default — User kann pro Doc umstellen, aber der
Auto-Pfad rührt sie nicht an.

Beim Update mit Content-Änderung:

```java
if (!Objects.equals(oldContent, newContent)) {
    doc.setUpdateMe(true);
}
```

Nur **Content-**Änderung setzt `summaryDirty`. Title/Headers/Tags-only-Edit
zählt nicht — Summary hängt am Inhalt, nicht an Metadaten. Headers werden
allerdings beim Render in den Prompt-Kontext gegeben (§5.3), daher
Headers-Änderung könnte auch markieren — Entscheidung: **nein**, bewusst
nicht, weil das Header-Updates billig macht (z.B. Tagging im UI ohne
LLM-Roundtrip).

### 4.2. `claimForSummary(...)` — atomarer Per-Doc-Claim

```java
public List<DocumentDocument> claimForSummary(
        String tenantId, String projectId,
        String podId, int batchSize, Duration claimTtl) {

    // Schritt 1: Stale-Claim-Recovery
    Query stale = new Query(Criteria.where("tenantId").is(tenantId)
            .and("projectId").is(projectId)
            .and("claimedBy").ne(null)
            .and("claimedAt").lt(Instant.now().minus(claimTtl)));
    mongoTemplate.updateMulti(stale,
            new Update().unset("claimedBy").unset("claimedAt"),
            DocumentDocument.class);

    // Schritt 2: Claim-Loop (findAndModify pro Doc, bis batch voll)
    List<DocumentDocument> claimed = new ArrayList<>();
    for (int i = 0; i < batchSize; i++) {
        Query q = new Query(Criteria.where("tenantId").is(tenantId)
                .and("projectId").is(projectId)
                .and("summaryDirty").is(true)
                .and("autoSummary").is(true)
                .and("claimedBy").is(null));
        Update u = new Update()
                .set("claimedBy", podId)
                .set("claimedAt", Instant.now());
        DocumentDocument doc = mongoTemplate.findAndModify(
                q, u, FindAndModifyOptions.options().returnNew(true),
                DocumentDocument.class);
        if (doc == null) break;
        claimed.add(doc);
    }
    return claimed;
}
```

`updateMulti` für Stale-Recovery vor dem Claim-Loop — fängt Pod-Crash-Reste
auf. Per-Doc-`findAndModify` ist atomar; mehrere Pods auf dem gleichen Projekt
(User-Projekt-Roaming) sehen disjunkte Claims.

### 4.3. `writeSummary(...)` — Update ohne save()-Side-Effects

```java
public void writeSummary(String docId, String summary, List<String> tags) {
    mongoTemplate.updateFirst(
        Query.query(Criteria.where("_id").is(docId)),
        new Update()
            .set("summary", summary)
            .set("tags", tags)
            .set("summarizedAt", Instant.now())
            .set("summaryDirty", false)
            .unset("claimedBy")
            .unset("claimedAt"),
        DocumentDocument.class);
}
```

Direkter `mongoTemplate`-Update statt `save()` — vermeidet:
- Re-Trigger von `summaryDirty=true` durch `save()`-Logik (Punkt 4.1 würde
  greifen, weil der Content unverändert ist, aber wir gehen den Weg gar
  nicht erst).
- Audit-Log-Re-Emission (falls vorhanden).
- Document-Listener (falls einer beim normalen Edit-Pfad hängt).

Sauberer Bypass — explizit dokumentiert in der Methode.

### 4.4. `releaseClaim(...)` — bei Jeltz-Fehler

```java
public void releaseClaim(String docId) {
    mongoTemplate.updateFirst(
        Query.query(Criteria.where("_id").is(docId)),
        new Update().unset("claimedBy").unset("claimedAt"),
        DocumentDocument.class);
}
```

`summaryDirty` bleibt `true` — nächster Tick versucht es erneut. Wenn ein Doc
dauerhaft fehlschlägt (z.B. Schema-Verstoß bei Mini-Models), läuft es
indefinit retry. Mitigation: §10 Pkt. 2 (Fail-Counter).

## 5. `DocumentSummaryScheduler` + `DocumentSummaryDriver`

Layer: **`vance-brain`**, neues Package `de.mhus.vance.brain.document.summary`.

### 5.1. Scheduler

```java
@Component
@RequiredArgsConstructor
@Slf4j
public class DocumentSummaryScheduler {

    private final ProjectService projectService;
    private final LocationService locationService;
    private final SettingService settingService;
    private final DocumentService documentService;
    private final DocumentSummaryDriver driver;

    @Value("${vance.autoSummary.batchSize:10}")
    private int batchSize;

    @Value("${vance.autoSummary.claimTtlMinutes:10}")
    private int claimTtlMinutes;

    @Scheduled(fixedDelayString = "${vance.autoSummary.intervalMs:300000}")
    public void tick() {
        String podId = locationService.getPodAddress();
        List<ProjectDocument> projects = projectService.findRunningByPod(podId);

        for (ProjectDocument p : projects) {
            boolean enabled = parseBoolean(settingService.getStringValueCascade(
                    p.getTenantId(), p.getName(), /*processId*/ null,
                    "autoSummary.enabled"));
            if (!enabled) continue;

            List<DocumentDocument> claimed = documentService.claimForSummary(
                    p.getTenantId(), p.getName(), podId,
                    batchSize, Duration.ofMinutes(claimTtlMinutes));

            for (DocumentDocument doc : claimed) {
                try {
                    driver.run(p, doc);
                } catch (RuntimeException e) {
                    log.warn("auto-summary failed tenant='{}' project='{}' doc='{}': {}",
                            p.getTenantId(), p.getName(), doc.getId(), e.toString());
                    documentService.releaseClaim(doc.getId());
                }
            }
        }
    }
}
```

**Sequenziell pro Pod-Tick.** Kein Worker-Pool — wenn 100 Dokumente dirty
sind und 5min Tick-Frequenz ist, werden im ersten Tick 10 abgearbeitet
(`batchSize`), im zweiten weitere 10, etc. Tradeoff: Backlog wandert langsam
ab, aber kein paralleler LLM-Druck pro Pod.

**Setting-Resolver:** `getBooleanValueCascade(...)` existiert noch nicht
(`SettingService` hat nur den String-Cascade). Optionen:
- (a) `getBooleanValueCascade` als Convenience auf `SettingService` ergänzen
  — sauber, lebt im selben Service.
- (b) im Scheduler den String selbst parsen — pragmatisch, aber dupliziert
  die `Boolean.parseBoolean`-Konvention an mehreren Stellen.

Vote: **(a)**, das ist ein 6-Zeiler.

### 5.2. Driver

```java
@Component
@RequiredArgsConstructor
@Slf4j
public class DocumentSummaryDriver {

    private final SessionService sessionService;
    private final ThinkProcessService thinkProcessService;
    private final ThinkEngineService thinkEngineService;
    private final RecipeResolver recipeResolver;
    private final LaneScheduler laneScheduler;
    private final ChatMessageService chatMessageService;
    private final DocumentService documentService;
    private final ObjectMapper jsonMapper;

    private static final Map<String, Object> SUMMARY_SCHEMA = Map.of(
        "type", "object",
        "properties", Map.of(
            "summary", Map.of(
                "type", "string",
                "description", "1-3 sentence summary of the document content"),
            "tags", Map.of(
                "type", "array",
                "items", Map.of("type", "string"),
                "description", "3-8 topical tags, lowercase, single-word or hyphenated")),
        "required", List.of("summary", "tags")
    );

    public void run(ProjectDocument project, DocumentDocument doc) {
        // 1. System-Session resolven (lazy create)
        SessionDocument session = sessionService.getOrCreateSystem(
                project.getTenantId(), project.getName(),
                "_system_summary", /*system*/ true);

        // 2. Recipe + Engine via RecipeResolver auflösen (Recipe "jeltz")
        AppliedRecipe applied = recipeResolver.apply(
                project.getTenantId(), project.getName(), "jeltz",
                /*connectionProfile*/ null,
                Map.of(
                    "prompt", buildPrompt(doc),
                    "schema", SUMMARY_SCHEMA,
                    "maxAttempts", 3
                ));

        // 3. Process anlegen
        String childName = "summary-" + doc.getId() + "-"
                + Instant.now().toEpochMilli();
        ThinkProcessDocument child = thinkProcessService.create(
                project.getTenantId(), project.getName(), session.getId(),
                childName, applied.engine(), /*engineVersion*/ "1",
                "Auto-summary for " + doc.getPath(),
                /*initialMessage*/ null,
                /*parentProcessId*/ null,
                applied.params(), applied.name(),
                applied.promptOverride(), applied.promptOverrideAppend(),
                applied.promptMode(), applied.dataRelayCorrection(),
                applied.effectiveAllowedTools(), applied.connectionProfile(),
                applied.defaultActiveSkills(),
                applied.allowedSkills() == null
                        ? null : Set.copyOf(applied.allowedSkills()));

        // 4. Start + synchroner Lane-Drive
        thinkEngineService.start(child);
        try {
            laneScheduler.submit(child.getId(),
                    () -> {/* Jeltz läuft in start() schon zu DONE */}).get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("interrupted", ie);
        } catch (ExecutionException ee) {
            throw new RuntimeException(
                    "Jeltz lane-submit failed: " + ee.getCause(), ee);
        }

        // 5. Result einsammeln
        List<ChatMessageDocument> history = chatMessageService.history(
                project.getTenantId(), session.getId(), child.getId());
        ChatMessageDocument last = history.isEmpty()
                ? null : history.get(history.size() - 1);
        if (last == null || last.getRole() != ChatRole.ASSISTANT) {
            throw new RuntimeException("no assistant message in Jeltz history");
        }

        // 6. Wrapper parsen
        JsonNode wrapper = jsonMapper.readTree(last.getContent());
        if (!wrapper.path("success").asBoolean(false)) {
            throw new RuntimeException("Jeltz failure: "
                    + wrapper.path("message").asText("unknown"));
        }
        JsonNode data = wrapper.path("data");
        String summary = data.path("summary").asText();
        List<String> tags = new ArrayList<>();
        data.path("tags").forEach(n -> tags.add(n.asText()));

        // 7. Schreiben + Cleanup
        documentService.writeSummary(doc.getId(), summary, tags);
        thinkEngineService.stop(child);
    }

    private String buildPrompt(DocumentDocument doc) {
        String content = doc.getInlineText() != null
                ? doc.getInlineText()
                : /* storage-load wenn out-of-band — siehe §5.3 */;
        return "Summarize the following document.\n\n"
                + "Title: " + (doc.getTitle() != null ? doc.getTitle() : doc.getName())
                + "\nPath: " + doc.getPath()
                + "\n\n---\n\n" + content;
    }
}
```

**Lifecycle-Annahme:** Jeltz schließt im `start()` zur `DONE`-Transition
(siehe `specification/public/jeltz-engine.md` §5: „führt den Validator-Loop direkt
aus und schließt am Ende mit `closeProcess(DONE)`"). Das `laneScheduler.submit`
ist hier nur Synchronisation auf andere parallele Lane-Operationen, kein
zweiter Steer-Roundtrip — anders als Vogon, das eine `UserChatInput` reinpipet.

**Zu prüfen beim Code-Touch:** Genügt `thinkEngineService.start(child)`, oder
muss ich wie Vogon eine initiale `UserChatInput` per `steer()` einliefern?
Jeltz-Spec §3.1 sagt „Initial-Steer ist leer — Jeltz zieht alles aus
`context.params()`. Eine initiale `UserChatInput` wird vom Engine-Code
synthetisiert (aus `prompt`)" — also vermutlich reicht `start()`. Aber das
ist die einzige nicht-verifizierte Annahme im Plan.

### 5.3. Content-Loading

Inline-Docs: `doc.getInlineText()` reicht.
Out-of-band: über `StorageService.load(storageId)` → Bytes → String
(UTF-8). v1 gilt nur für `text/markdown` und `text/plain`, also keine
PDF-Extraktion. Falls Storage-Load-Fehler: Driver wirft, Claim wird
released.

**Size-Cap:** Wenn `doc.getSize() > N` (z.B. 200KB), trunken auf erste/letzte
N/2 Bytes mit `[... truncated ...]`-Marker dazwischen. Verhindert
Token-Explosion bei großen Markdown-Docs. Wert konfigurierbar via
`vance.autoSummary.maxContentBytes` (Default: 200_000).

## 6. Recipe `jeltz` für Auto-Summary?

**Nein — keine eigene Recipe-Variante.** Wir nutzen das Bundled-Recipe
`jeltz` (siehe `specification/public/jeltz-engine.md` §7) direkt mit den
Spawn-Params `prompt`, `schema`, `maxAttempts`. Recipe-Cascade greift
automatisch — Tenants können das `jeltz`-Recipe in ihrem `_tenant`-Projekt
überschreiben (z.B. anderes Default-Model), das wirkt sich auch auf
Auto-Summary aus.

Tradeoff: wenn ein Tenant das `jeltz`-Recipe für andere Zwecke konfiguriert
(größeres Model, andere `maxAttempts`), läuft Auto-Summary mit denselben
Settings. Akzeptabel — wenn Bedarf da ist, gibt's `auto-summary-jeltz` als
separates Recipe.

## 7. Settings & Defaults

| Key | Scope-Cascade | Default | Bedeutung |
|-----|---------------|---------|-----------|
| `autoSummary.enabled` | Project → `_tenant` → Bundled | `true` | Master-Switch pro Projekt |

Default ist `true` — Auto-Summary läuft out-of-the-box. Wer Token-Kosten
sparen will, setzt das Setting im Projekt (oder tenantweit im `_tenant`-
Projekt) auf `false`. Der Default wird im Java-Aufruf hardcoded
(`getBooleanValueCascade(..., "autoSummary.enabled", true)`); kein
zusätzliches Bundled-Settings-YAML nötig.

**Application.yaml** (in `vance-brain`):

```yaml
vance:
  autoSummary:
    intervalMs: 300000        # 5 Minuten Default
    batchSize: 10             # Docs pro Pod-Tick
    claimTtlMinutes: 10       # Stale-Claim-Recovery
    maxContentBytes: 200000   # Truncation-Cap
```

Nicht über Settings-Cascade — das sind Pod-/Deployment-Parameter, kein
Tenant-Concern.

## 8. Was v1 NICHT macht

- **Keine PDF-/Bild-Summary.** MIME-Whitelist nur `text/markdown` und
  `text/plain` beim Auto-Default. User kann `autoSummary: true` manuell
  setzen, aber Driver lädt nur Inline-Text + Storage-Text — kein PDF-Parser,
  kein Vision-Model.
- **Kein User-Override beim Re-Summarize.** Wenn ein Doc nach Edit neu
  zusammengefasst wird, überschreibt es Tags und Summary kommentarlos.
  Wer eigene Tags pflegen will, setzt `autoSummary: false`.
- **Kein Live-Update im UI.** Wenn das WebUI offen ist während der Scheduler
  zuschlägt, sieht der User die neue Summary erst beim Refresh. Live-WS-Push
  ist v2.
- **Kein Cross-Tenant-Scheduling.** Pod prüft nur eigene Projekte.
- **Kein eigenes `auto-summary-jeltz`-Recipe.** Wiederverwendung des
  Bundled-`jeltz` (siehe §6).
- **Kein Fail-Counter / Backoff.** Schlägt ein Doc dauerhaft fehl, wird es
  bei jedem Tick erneut versucht. Mitigation: §10.

## 9. Implementations-Phasen

Drei Phasen, jede in sich lauffähig.

### Phase 1: Schema + Service-Hooks (~½ Tag)

1. `DocumentDocument` um die fünf Felder erweitern (`autoSummary`,
   `summaryDirty`, `summary`, `summarizedAt`, `claimedBy`, `claimedAt`).
2. `DocumentService.save()` setzt `autoSummary`-Default bei Create + setzt
   `summaryDirty=true` bei Content-Änderung.
3. `DocumentService.claimForSummary(...)`, `writeSummary(...)`,
   `releaseClaim(...)` ergänzen.
4. `SettingService.getBooleanValueCascade(...)` ergänzen.
5. Unit-Tests:
   - `DocumentServiceTest.save_setsUpdateMeOnContentChange`
   - `DocumentServiceTest.save_skipsUpdateMeOnHeaderOnlyChange`
   - `DocumentServiceTest.claimForSummary_atomicAcrossPods` (Concurrency-Test)
   - `DocumentServiceTest.claimForSummary_recoversStaleClaims`
   - `DocumentServiceTest.writeSummary_clearsUpdateMe`

### Phase 2: Scheduler + Driver (~1 Tag)

1. `vance-brain/src/main/java/de/mhus/vance/brain/document/summary/`
   anlegen.
2. `DocumentSummaryScheduler` mit `@Scheduled`.
3. `DocumentSummaryDriver` mit Jeltz-Spawn + Sync-Wait + Result-Parse.
4. `application.yaml` mit den `vance.autoSummary.*`-Defaults.
5. Spring-`@EnableScheduling` falls noch nicht aktiviert — prüfen.
6. Test:
   - `DocumentSummaryDriverIT` (Integration, mit Mongo-Container und
     Mock-LLM-Provider, der ein gültiges Schema-Result liefert).
   - `DocumentSummaryDriverIT.recovers_onLlmFailure` (Mock liefert Müll,
     Driver released Claim, leaves `summaryDirty=true`).

### Phase 3: Doku + Settings-Editor-Discovery (~½ Tag)

1. Doku: README-Eintrag (im `readme/`-Verzeichnis, nicht
   `instructions/`), wie Tenants/Projekte das Feature **disablen** (Default
   ist on) und einzelne Dokumente per `autoSummary: false` ausnehmen.
2. WebUI-Settings-Editor: kein Sonder-UI, Setting taucht via generischem
   Settings-Editor auf.

**Total:** ~2 Tage, parallelisierbar wenn jemand parallel die SettingService-
Cascade-Erweiterung übernimmt.

## 10. Offene Punkte

1. **Fail-Counter:** Wenn ein Dokument dauerhaft Schema-Verstöße produziert
   (Mini-Model + komplexer Markdown), läuft es alle 5min erneut. Ein
   `summaryFailCount`-Feld + Backoff (z.B. `if count > 3: skip until
   summaryDirty-Edit`) wäre die saubere Lösung. **Nicht in v1** — erstmal
   Beobachten, ob das in Praxis auftritt.

2. **Stale-Lock-TTL-Tuning:** 10 Minuten Default ist konservativ. Bei
   Brain-Restart mit unfinished Claims wartet der nächste Tick bis zur
   TTL — kann sich zu mehreren Minuten Backlog summieren. Reduzieren oder
   beim Project-`bring()` aktiv `releaseClaimsForPod(podId)` aufrufen.
   Letzteres wäre saubere Selbstheilung; nicht in v1.

3. **Out-of-band-PDF-Handling:** v2-Erweiterung. Braucht PDF-Text-Extraktion
   (Apache PDFBox?) oder Vision-Model-Path. Separater Plan.

4. **Audit-Trail:** Wer/wann/welches-Model hat dieses Summary erzeugt?
   Heute nicht persistiert. Falls Compliance: `summarizedByModel`,
   `summarizedByEngine`-Felder nachziehen.

5. **Per-Doc-Re-Summarize-Tool:** User-Workflow „neu zusammenfassen jetzt"
   ist nur durch `set summaryDirty=true + warte 5min` lösbar. Ein
   `document_resummarize(path)`-Tool wäre nett — nicht in v1.

## 11. Bezug zu anderen Specs

- jeltz-engine — die Engine, die wir
  pro Doc spawnen. Recipe-Wrapper + Result-Schema werden direkt
  übernommen.
- scheduler — **bewusst nicht** als
  Träger genutzt: Auto-Summary ist Infrastruktur pro Pod, kein
  benutzerdefinierter Trigger (siehe §2).
- recipes — `jeltz`-Recipe-Cascade greift,
  kein neues Recipe nötig.
- settings-system — Cascade für
  `autoSummary.enabled`, neue Boolean-Cascade-Methode.
