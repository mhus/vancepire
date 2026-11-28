# Brain AutoDream — Off-Loop Memory-Konsolidierung

> **STATUS: ARCHIVIERT (2026-05-27).** Dieser Planungs-Entwurf ist durch
> zwei nachfolgende Dokumente überholt:
>
> - **Output-Pfad:** `specification/auto-dream.md` (420 Zeilen, produktive
>   Spec) hat den Output-Pfad neu festgelegt — AutoDream schreibt Dream-
>   **Documents** unter `_vance/autodream/<iso-ts>.md` in einen eigenen
>   `_autodream`-RAG, **nicht** mehr `MemoryKind.INSIGHT`-Einträge wie in
>   diesem Entwurf vorgeschlagen. Zusätzlich: `homeCluster`-Affinity,
>   Recipe `_autodream`, Checkpoint-Chain via `AUTODREAM_CHECKPOINT`.
>
> - **Klassifikator-Pfad:** `planning/archive/memory-evaluation-pipeline.md` hat
>   den Klassifikator-Pfad reorganisiert — AutoDream ist Trigger §5.3
>   eines übergreifenden Analyzer-Vorgangs (zusammen mit Hot-Path-Marker,
>   Compaction-Side-Channel und Background-Consistency). Ein einheitliches
>   `items[]`-Schema, ein Compaction-Side-Channel-Call statt Per-Turn,
>   Strength wird Java-side abgeleitet.
>
> Inhalt dieses Files bleibt als historische Referenz erhalten —
> insbesondere §6 (Distributed Lock pro Projekt), §7 (Scope-Modelle)
> und §11 (Trade-offs) sind weiterhin lesenswerte Hintergrund-Diskussion.
> Konkrete Umsetzung folgt aber dem Spec + der Pipeline, nicht diesem
> Entwurf.

---

> Background-Konsolidierungs-Mechanismus im `vance-brain`. Vorbild:
> `services/autoDream/` in Claude Code — eine Forked-Sub-Agent-Schleife, die
> in inaktiven Phasen über Session-Transkripte läuft und konsolidierte
> Memory-Einträge schreibt. Bei Vance besser positioniert als bei Claude
> Code, weil Brain ohnehin server-seitig, persistent und Scheduler-fähig ist.
>
> Layer: `LaneScheduler`, `MemoryService`, `ProcessLifecycleService`,
> Quartz/Spring-Scheduler. Engine-agnostisch — AutoDream selbst nutzt ein
> dediziertes Recipe (`autodream-consolidator`).

## 1. Ziel

Während eine Tenant-/Project-Umgebung leer-läuft (kein User-Input, keine
Active-Processes), nutzt Brain die Gelegenheit, **stille
Konsolidierungs-Arbeit** zu machen:

- Über alle Session-Transkripte des Projekts laufen und wiederkehrende
  Muster identifizieren (Topics, Entitäten, Workflows).
- `INSIGHT`-Memory-Einträge schreiben oder bestehende verfeinern
  (Supersede-Kette in `MemoryDocument`).
- Outdated Memory-Einträge identifizieren und als `archived` markieren.
- Cross-Session-Referenzen erkennen („User hat in Session A nach X gefragt,
  in Session B nach Y — X und Y hängen über Z zusammen").

**Wirkung:** Memory-System wird über Zeit reicher und kohärenter, ohne dass
der User explizit Recall-Reviews macht. „Verarbeitung im Schlaf" — der
Name `autodream` ist Programm.

**Vance-Bonus gegenüber Claude Code:** Claude Code muss raten, wann der
User idle ist (Time-Gate + Session-Count-Gate). Brain weiß es genau —
Process-Status, Inbox-State, Session-LifecycleEvents sind alle persistent
und queryable.

## 2. Was AutoDream nicht ist

- **Kein Topic-Recompaction** (`planning/archive/topic-recompaction.md`): das ist
  intra-Session-Mechanik, läuft synchron, vom User getriggert.
- **Kein Tool-Result-Aging** (`brain-context-assembler.md` §12): das ist
  Per-Turn-Mechanik, läuft im Turn-Loop, ohne LLM.
- **Kein Memory-Compactor** (`MemoryCompactionService`): der läuft synchron,
  vom Context-Manager getriggert wenn Token-Budget überschritten.
- **Kein Auto-Editor:** AutoDream schreibt keine Documents um, modifiziert
  keine Settings, ändert keine Recipes. Es lebt ausschließlich im
  `MemoryDocument`-Layer.

AutoDream ist **asynchron**, **scheduled**, **per Projekt isoliert**,
**LLM-getrieben**, **idempotent** (mehrfacher Lauf produziert keine
Duplikate).

## 3. Trigger-Mechanik

### 3.1 Scheduler

Spring `@Scheduled`-Task im `vance-brain` (oder Quartz, wenn schon im Stack):

```java
@Component
public class AutoDreamScheduler {

    @Scheduled(fixedDelayString = "${vance.autodream.scanIntervalMs:1800000}")  // 30 min
    public void scanForCandidates() {
        autoDreamScanner.scan();
    }
}
```

Scan-Intervall default 30 Minuten. Aufgabe des Schedulers ist nur Periodizität —
die echte Eligibility-Logik liegt im `AutoDreamScanner`.

### 3.2 Eligibility-Kriterien

Ein Projekt ist Dream-Kandidat, wenn **alle** der folgenden Bedingungen
gelten:

| Kriterium | Default | Begründung |
|---|---|---|
| `lastSessionActivity` älter als `idleThresholdMinutes` | 60 min | User ist offline / hat das Projekt verlassen |
| Keine Active-Processes (`status ∈ {running, blocked}`) im Projekt | — | Wir wollen nichts unterbrechen |
| Keine pending User-Approvals in der Inbox | — | User-Aktion steht aus, nicht ablenken |
| `lastDreamRun` älter als `minDreamIntervalMinutes` | 240 min | Dreams nicht zu oft, kostet Tokens |
| Mindestens `minNewMessagesSinceLastDream` neue Chat-Messages seit letztem Dream | 50 | Nichts neues zu konsolidieren = nichts zu tun |
| Tenant hat AutoDream nicht deaktiviert (`vance.autodream.enabled`) | true | Master-Switch |
| Tenant-Quota erlaubt LLM-Calls | — | Sonst silently skip |

`lastSessionActivity` und `lastDreamRun` werden auf `ProjectDocument`
persistiert (neue Felder, default null).

### 3.3 Spezial-Projekte ausschließen

Projekte mit `name` beginnend mit `_` (z.B. `_tenant`, `_user_<name>`) sind
ausgeschlossen (Memory `user_projects_no_home_pod.md`). User-Projekte
haben keinen Home-Pod, sind volatil — AutoDream macht da keinen Sinn.

## 4. Dream-Worker-Architektur

### 4.1 Dream als Sub-Process

AutoDream nutzt die existierende Process-Infrastruktur: ein **dedizierter
ThinkProcess** auf einem speziellen Recipe `autodream-consolidator`. Vorteil:
keine neue Engine-Schicht, kein Sonder-Lifecycle, alle Trace- und
Quota-Mechaniken greifen automatisch.

```yaml
recipes:
  autodream-consolidator:
    engine: arthur                    # Plain Arthur, Read-Only-Tools dominiert
    params:
      model: "default:fast"           # Konsolidierung muss nicht groß sein
      maxTurns: 20                    # Hard-Limit
      bundleConfig:
        preActivated: ["@memory", "@search"]
        idleTurnsThreshold: 5
      hooks:
        - event: PROCESS_STOP
          action:
            type: PERSIST_AUDIT
            collection: "audit_autodream"
    promptPrefix: |
      Du bist AutoDream — ein still arbeitender Konsolidierer für Vance.

      Deine Aufgabe: über die jüngsten Chat-Sessions dieses Projekts laufen
      und {{ params.consolidationGoals | join: ", " }} konsolidieren.

      Du bist **Read-Only** in Bezug auf User-Daten. Du darfst nur:
      - Memory-Einträge mit kind=INSIGHT erstellen oder verfeinern
      - Existierende INSIGHTs als superseded markieren

      Gib am Ende eine kurze Summary ab, was du gemacht hast (oder warum
      es nichts zu tun gab).
```

### 4.2 Verfügbare Tools

Dream-Worker bekommt **ausschließlich** Read-Tools auf Memory + History:

- `memory_list(kind?)` — alle Memory-Einträge des Projekts
- `memory_read(id)` — einzelnen Eintrag
- `memory_write_insight(title, body, supersedes?)` — schreibt
  `MemoryKind.INSIGHT` (mit optionaler Supersede-Kette)
- `memory_archive(id)` — markiert als archived
- `session_list(limit?)` — Sessions des Projekts
- `session_read_transcript(sessionId, sinceTimestamp?)` — Chat-History
- `process_history_search(query)` — bestehende Search-Mechanik
  (`process-history-search.md`)

**Nicht** verfügbar: `edit_file`, `web_fetch`, `shell`, `process_create`,
`inbox_post`, irgendwelche Cross-Project-Tools. AutoDream darf nicht
nach außen wirken.

### 4.3 Sub-Engine-Spawn

```java
@Service
@RequiredArgsConstructor
public class AutoDreamRunner {

    private final ThinkProcessService processService;
    private final SessionService sessionService;
    private final ProjectService projectService;

    public void runForProject(String projectId) {
        // 1. Lock erwerben (siehe §6)
        if (!autoDreamLockService.tryAcquire(projectId)) return;
        try {
            // 2. Anonymen System-Session anlegen oder reusen
            Session dreamSession = sessionService.findOrCreateSystemSession(projectId, "autodream");

            // 3. ThinkProcess spawnen
            String processId = processService.create(
                ProcessSpawnSpec.builder()
                    .session(dreamSession)
                    .recipe("autodream-consolidator")
                    .params(buildConsolidationParams(projectId))
                    .owner("system:autodream")
                    .build()
            );

            // 4. Erste User-Message injizieren mit Konsolidierungs-Auftrag
            String prompt = buildDreamPrompt(projectId);
            pendingMessageService.append(processId, userInput(prompt));

            // 5. Laufen lassen — LaneScheduler übernimmt
            laneScheduler.enqueue(processId);
            // → Engine läuft normal, terminiert von selbst nach maxTurns
            //   oder wenn das Modell "fertig" sagt.
        } finally {
            // Lock wird im PROCESS_STOP-Hook released (siehe §6.3)
        }
    }
}
```

Der Dream-Process erscheint **nicht** im normalen Session-Listing des
Users — er läuft in einer System-Session (`session.systemOwned: true`,
neues Feld). Web-UI filtert system-owned Sessions per default raus
(opt-in zum Anzeigen für Audit).

### 4.4 Konsolidierungs-Phasen

Der Dream-Prompt führt durch mehrere Phasen:

1. **Inventur** — `memory_list` und `session_list` aufrufen, sich einen
   Überblick verschaffen.
2. **Neues Material** — Transcripts seit `lastDreamRun` lesen.
3. **Pattern-Erkennung** — wiederkehrende Topics, Entitäten, Workflows
   benennen.
4. **Vergleich mit existierenden Insights** — Duplikate vermeiden.
5. **Schreiben** — neue oder verfeinerte Insights.
6. **Cleanup** — überholte Insights archivieren.
7. **Summary** — kurzer Bericht im finalen Assistant-Turn.

Phasen sind Soft-Steering im Prompt, nicht Engine-States. Arthur (oder ein
zukünftiger Vogon-Recipe) führt sie sequenziell.

## 5. Output: Memory-Einträge

### 5.1 Bestehende `MemoryKind`-Werte

Aus `MemoryKind.java`: `ARCHIVED_CHAT, SCRATCHPAD, PLAN, INSIGHT, OTHER`.
`INSIGHT` passt — AutoDream schreibt ausschließlich Insights.

### 5.2 Insight-Schema (innerhalb `MemoryDocument.body`)

Konvention für AutoDream-generierte Insights:

```yaml
title: "User arbeitet wiederkehrend mit Postgres-Migrations-Workflow"
tags: ["postgres", "migrations", "workflow"]
sourceSessions: ["session-abc-123", "session-def-456"]
firstObserved: 2026-03-04T12:00:00Z
lastObserved: 2026-05-10T08:30:00Z
confidence: 0.85
generatedBy: "autodream@2026-05-12T03:15:00Z"
body: |
  Über drei Sessions hinweg folgt der User einem Muster: zuerst
  `\\dt` zur Inspektion, dann ALTER TABLE, dann ein expliziter Test.
  ...
```

Felder sind Konvention, nicht Schema-Pflicht. `generatedBy`-Prefix `autodream@`
ist der Discriminator, mit dem Web-UI AutoDream-Insights herausfiltern und
zeigen kann („von Vance konsolidiert").

### 5.3 Supersede-Kette

Wenn AutoDream einen bestehenden Insight verfeinert, nutzt es
`memory_write_insight(title, body, supersedes=<oldId>)`. Existierende
Supersede-Mechanik in `MemoryDocument` greift — der alte Eintrag bleibt
auditbar, taucht aber nicht mehr im default-Listing auf.

## 6. Lock & Konfliktauflösung

### 6.1 Distributed Lock pro Projekt

```java
@Service
public class AutoDreamLockService {

    private final MongoTemplate mongo;

    public boolean tryAcquire(String projectId) {
        AutoDreamLock newLock = AutoDreamLock.builder()
            .projectId(projectId)
            .heldBy(podId())
            .acquiredAt(Instant.now())
            .expiresAt(Instant.now().plus(lockTtl()))
            .build();

        try {
            mongo.insert(newLock);  // unique index on projectId
            return true;
        } catch (DuplicateKeyException e) {
            return tryStealExpiredLock(projectId, newLock);
        }
    }

    public void release(String projectId, String heldBy) {
        mongo.remove(
            Query.query(Criteria.where("projectId").is(projectId)
                .and("heldBy").is(heldBy)),
            AutoDreamLock.class);
    }
}
```

Lock-Collection: `autodream_locks`, Unique-Index auf `projectId`. TTL-Index
auf `expiresAt` für Auto-Cleanup wenn ein Pod stirbt und seinen Lock nicht
released.

**`tryStealExpiredLock`:** atomic findAndModify — gewinnt nur, wenn
`expiresAt < now()`. Verhindert Race zwischen zwei Pods, die parallel
einen verwaisten Lock stehlen.

### 6.2 Lock-TTL

Default 30 Minuten. Dream-Process sollte schneller fertig sein
(`maxTurns: 20` × ~10 s/Turn = 3,5 min Erwartung). TTL ist Safety-Net
gegen abgestürzte Pods.

### 6.3 Release im PROCESS_STOP-Hook

Der Dream-Process trägt im Recipe einen `PROCESS_STOP`-Hook
(siehe `brain-hooks.md` §6), der den Lock freigibt:

```yaml
hooks:
  - event: PROCESS_STOP
    action:
      type: CALL_SERVICE
      service: AutoDreamLockService
      method: release
      args: ["{projectId}", "{podId}"]
```

Damit ist Lock-Release an Process-Lifecycle gekoppelt — auch bei Failure
oder Stale-Process wird der Lock freigegeben.

## 7. Scope-Modelle

### 7.1 Per-Projekt (Default)

Eine Dream-Sitzung läuft pro Projekt. Memory bleibt projekt-lokal. Das ist
die Default-Konfiguration und in der ersten Iteration die einzige.

### 7.2 Per-Tenant (späteres Feature)

Tenant-weite Konsolidierung über alle Projekte hinweg — z.B. wenn ein User
ähnliche Muster über mehrere Projekte zeigt. Spec offen:
- Welcher Memory-Scope? (Tenant-Memory existiert noch nicht als eigene
  Stufe; aktuell ist Memory project-scoped)
- Quota-Verbrauch über Tenant-Budget statt Project-Budget

In v1 explizit ausgeschlossen. Mögliche Erweiterung in
`specification/public/llm-resource-management.md`.

### 7.3 Per-User (nicht geplant)

User-übergreifende Konsolidierung (z.B. User arbeitet in mehreren Tenants)
ist außerhalb des Scope — verletzt Tenant-Isolation. Nicht geplant.

## 8. Konfiguration

Alle Settings unter `vance.autodream.*`-Prefix, Cascade Tenant → Project:

| Key | Default | Bedeutung |
|---|---|---|
| `vance.autodream.enabled` | `true` | Master-Switch |
| `vance.autodream.scanIntervalMs` | `1800000` (30 min) | Scheduler-Tick |
| `vance.autodream.idleThresholdMinutes` | `60` | Stille Pause vor Trigger |
| `vance.autodream.minDreamIntervalMinutes` | `240` (4 h) | Mindestabstand zwischen Dreams |
| `vance.autodream.minNewMessagesSinceLastDream` | `50` | Nichts neues = kein Dream |
| `vance.autodream.maxConcurrentDreams` | `3` | Globaler Cap pro Pod, gegen Resource-Spike |
| `vance.autodream.recipe` | `autodream-consolidator` | Recipe-Name |
| `vance.autodream.lockTtlMinutes` | `30` | Lock-TTL |
| `vance.autodream.consolidationGoals` | `["recurring-topics", "entity-relationships", "outdated-insights"]` | Soft-Steering für Recipe-Prompt |

Quota-Settings (LLM-Token-Budget) sind orthogonal — sie greifen über die
existierende Quota-Mechanik (`specification/public/llm-resource-management.md`).
Wenn der Tenant kein Token-Budget für AutoDream hat, scheitert der Spawn
mit Quota-Exceeded und der nächste Scheduler-Tick versucht es nicht erneut
für dieselbe Stunde.

## 9. Lifecycle-Sequenz

```
[t0]   Scheduler-Tick:
        ├─ scanner.findCandidates() → [project-A, project-D]
        ├─ project-A: lockService.tryAcquire(A) → OK
        ├─ project-D: lockService.tryAcquire(D) → bereits gehalten von Pod-2
        └─ project-A: runner.runForProject(A)

[t0+1] runner spawnt ThinkProcess in System-Session
        ├─ ProcessSpawn-Event (existing infrastructure)
        ├─ LaneScheduler picks up
        └─ Engine läuft Turn 1..N

[t0+3] Engine emittiert finale Assistant-Message
        ├─ Process-Status → done
        ├─ PROCESS_STOP-Hook feuert
        ├─ Hook ruft AutoDreamLockService.release(A)
        └─ Lock-Eintrag aus DB entfernt

[t0+3] AuditAction PERSIST_AUDIT schreibt nach audit_autodream:
        ├─ projectId, processId, turnCount, insightsWritten, insightsArchived
        └─ Telemetrie: Histogram autodream.duration.ms, Counter autodream.runs.total

[scheduler+1] Nächster Tick: project-A.lastDreamRun jetzt frisch → 4 h Cooldown
```

## 10. Implementation-Stufen

### Stufe 1 — Felder + Eligibility-Logik (1 Tag)
- `ProjectDocument`: `lastSessionActivity`, `lastDreamRun`.
- `SessionDocument`: `systemOwned: boolean`.
- `AutoDreamScanner.findCandidates()` mit Eligibility-Query.

### Stufe 2 — Lock-Service (0,5 Tage)
- `AutoDreamLock`-Document + `autodream_locks`-Collection mit
  Unique-Index auf `projectId`, TTL-Index auf `expiresAt`.
- `AutoDreamLockService.tryAcquire/release/tryStealExpiredLock`.

### Stufe 3 — Recipe + Tool-Whitelist (1 Tag)
- `autodream-consolidator`-Recipe in `recipes.yaml`.
- `memory_write_insight`-Tool als Built-in (falls noch nicht da).
- Tool-Whitelist im Recipe via `allowedToolsAdd` (Read-only-Memory-Tools).

### Stufe 4 — Runner + Scheduler (1 Tag)
- `AutoDreamRunner.runForProject(...)`.
- `AutoDreamScheduler` mit `@Scheduled` und `maxConcurrentDreams`-Semaphor.
- Integration mit `PROCESS_STOP`-Hook für Lock-Release.

### Stufe 5 — Prompt-Engineering + Konsolidierungs-Goals (1 Tag)
- Recipe-Prompt finalisieren.
- Default-`consolidationGoals` evaluieren in echtem Test-Tenant.
- Iteration auf Insight-Qualität (subjektiv, von Hand zu sehen).

### Stufe 6 — Telemetrie + Audit (0,5 Tage)
- Counter `autodream.runs.total{result}`, Histogram
  `autodream.duration.ms`.
- `audit_autodream`-Collection-Schema (kann Hook-Action-Default sein).

### Stufe 7 — Tests (1 Tag)
- Unit:
  ```java
  @Test void scannerExcludesUnderscoreProjects();
  @Test void scannerRespectsIdleThreshold();
  @Test void scannerRespectsMinDreamInterval();
  @Test void lockServiceRefusesDoubleAcquire();
  @Test void lockServiceStealsExpiredLock();
  @Test void runnerSkipsWhenLockUnavailable();
  ```
- Integration (`qa/ai-test/`):
  ```java
  @Test @EnabledIfApiKeys
  void autoDreamCreatesInsightFromTwoSessions() {
    // 1. Seed-Projekt mit 2 Sessions, beide auf ähnliches Topic
    // 2. lastSessionActivity rückdatieren über idleThreshold
    // 3. AutoDreamRunner.runForProject() direkt aufrufen
    // 4. Assert: mindestens ein neuer INSIGHT mit generatedBy=autodream@*
  }
  ```

### Stufe 8 — Web-UI-Toggle (optional, 0,5 Tage)
- Settings-Editor zeigt `vance.autodream.enabled` als Toggle pro Projekt.
- Insights-Editor markiert AutoDream-Insights mit kleinem Icon.

**Gesamt-Aufwand:** 5,5–6 Tage.

## 11. Trade-offs

### 11.1 Token-Kosten

Jeder Dream-Run verbrennt LLM-Tokens. Bei `default:fast` und kleinen
Sessions ist das vernachlässigbar (~1.000 Tokens), bei großen Projekten
mit langen Histories (5.000+ Tokens). Mitigation:
- `minDreamIntervalMinutes` und `minNewMessagesSinceLastDream` zusammen
  halten die Frequenz niedrig.
- Tenant-Quota-System ist der ultimative Stop.
- AutoDream nutzt `default:fast`, nicht `default:large` — Konsolidierung
  ist Routine-Arbeit, kein tiefes Reasoning.

### 11.2 False-Positive Insights

Das LLM könnte über zwei Sessions ein „Muster" erkennen, das gar keins
ist (Halluzination). Mitigation:
- `confidence`-Feld im Insight-Body. AutoDream wird im Prompt instruiert,
  konservativ zu schätzen.
- Web-UI zeigt AutoDream-Insights mit visuellem Marker — User kann sie
  manuell ablehnen.
- Eingebauter Sanity-Check: nur Insights mit `sourceSessions.size >= 2`
  schreiben. Single-Session-„Patterns" sind keine.

### 11.3 Pod-Affinität bei Multi-Pod-Deployment

Wenn Vance mehrere Brain-Pods hat, könnte derselbe Project-Scan auf
mehreren Pods parallel laufen. Lock-Service (§6) schützt davor — aber
das ist eine zusätzliche Mongo-Operation pro Tick. Bei Single-Pod
(aktueller Default) eine Pre-Check (`@Scheduled` läuft pro Pod, aber
nur Pod-Leader macht den Scan) sparen sich die Race. Für später, nicht v1.

### 11.4 Surprise-Memory

User schaut eines Morgens in seine Memory-Liste und sieht 5 neue Einträge,
die er nicht selbst geschrieben hat. Erschrickt. Mitigation:
- Klare visuelle Markierung („Von Vance konsolidiert").
- Opt-In: `vance.autodream.enabled` default `true`, aber erstes Onboarding
  erklärt das Verhalten und bietet Opt-Out.
- Notification im Inbox „Vance hat 3 Insights für dich konsolidiert"
  (optional, `vance.autodream.notify: true`).

### 11.5 Datenschutz

Dream-Process liest alle Project-Sessions. Wenn ein Tenant
DSGVO-sensible Daten hat, ist das ein zusätzlicher Datenzugriff durch eine
„nicht-User-initiierte" Komponente. Mitigation: AutoDream ist per
`vance.autodream.enabled: false` deaktivierbar; Audit-Collection (§6.3)
protokolliert jeden Lauf.

## 12. Offene Fragen

### 12.1 Sub-Bundles für `consolidationGoals`

Default ist `["recurring-topics", "entity-relationships", "outdated-insights"]`.
Ist das Pebble-templated im Recipe-Prompt? Sollten Goals Recipe-Override
sein? Vorschlag: ja, beides.

### 12.2 Cross-Pod-Leader-Election

Wenn der gleiche Scheduler-Tick auf zwei Pods parallel läuft, machen beide
denselben Scan und versuchen denselben Lock. Lock schützt, aber Scan-
Aufwand ist verdoppelt. Vorschlag: später `vance.cluster.leaderId`-Setting,
nur Leader macht den Scan. Für Single-Pod-v1 nicht relevant.

### 12.3 Schedule-Frequenz adaptiv

`scanIntervalMs: 1800000` (30 min) ist statisch. Bei aktivem System
verschwendet das CPU. Idee: Backoff bei wiederholten leeren Scans
(nichts zu tun → nächster Scan in 2× Zeit, max 4 h). Nice-to-have, nicht v1.

### 12.4 Dream-Output Visibility

Soll der Dream-Prozess in der Web-UI sichtbar sein? Aktuell: nein
(System-Session, gefiltert). Aber Audit-View wäre wertvoll. Erweiterung
des Insights-Editors.

### 12.5 Marvin als Dream-Engine

`autodream-consolidator` nutzt Arthur. Marvin (`marvin-engine.md`,
Task-Tree-Engine) wäre besser geeignet — Dream-Process hat dynamische
Sub-Tasks (pro Session ein Sub-Knoten). Verschoben auf nach Marvin
production-ready ist.

## 13. Was AutoDream NICHT erweitert

Nicht-Funktionalität, die manchmal als „autodream" missverstanden wird:

- **Kein Auto-Lernen aus User-Korrekturen.** Wenn ein User einen
  AutoDream-Insight ablehnt, lernt das System daraus nicht. Reject ist
  einfach `memory_archive(id)` durch den User — kein Feedback-Loop ins
  LLM.
- **Kein Cross-Tenant-Insight-Sharing.** Insights bleiben tenant-lokal.
- **Kein Document-Auto-Generate.** Keine Wikis, kein README-Schreiben.
  Memory-Insights, mehr nicht.

## 14. Referenz

- `services/autoDream/` (Claude Code) — Vorbild für das Time-/Count-
  Gate-Pattern
- `vance/vance-shared/src/main/java/de/mhus/vance/shared/memory/` —
  `MemoryDocument`, `MemoryKind`, `MemoryService`
- `planning/archive/brain-hooks.md` — `PROCESS_STOP`-Hook für Lock-Release
- `planning/archive/dynamic-tool-bundles.md` — `bundleConfig.preActivated`
  in Dream-Recipe
- `planning/archive/process-history-search.md` — `process_history_search`-Tool,
  das der Dream-Worker nutzt
- `specification/public/recipes.md` — Recipe-Format für `autodream-consolidator`
- `specification/public/llm-resource-management.md` — Quota-Mechanik
- `specification/public/architektur-scopes-clients.md` — Project-Scope,
  Spezial-Projekte (`_tenant`, `_user_*`)
- `instructions/_todo.md` — nicht explizit gelistet, aber thematisch
  verwandt mit „hooks im foot/brain?" und „Topic-Recompaction"
