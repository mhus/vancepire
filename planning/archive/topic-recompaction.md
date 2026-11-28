# Topic-Recompaction — Sub-Topic in Memory rollen ohne den roten Faden zu verlieren

> User-Pattern: an Thema A arbeiten, mittendrin Sub-Thema B erledigen,
> dann zu A zurück. Heute zieht B die ganze Conversation auf — die
> LLM verliert über mehrere Turns den Fokus auf A. Mit dieser Strecke
> kann B nach Abschluss in eine Summary gerollt werden; A's Faden
> bleibt klar.
>
> Trigger ist **nicht** ein LLM-Tool-Call (zu unzuverlässig), sondern
> der natürliche Hook am Plan-Mode-Completion: wenn ein Plan
> abgeschlossen ist und davor substantieller Pre-Plan-Kontext lag,
> bietet der Hook dem User eine strukturierte Recompaction-Offer an.
>
> Voraussetzung: `planning/archive/plan-mode-shared.md` umgesetzt — Plan-Mode-
> Logik lebt im `PlanModeService`, der Hook landet dort und gilt
> automatisch für jede Engine, die den Shared-Layer nutzt (Arthur,
> Eddie nach `planning/archive/eddie-plan-mode.md`).
>
> Stand: 2026-05-11.
>
> **Umsetzungsstand 2026-05-11:** Alle 6 Schritte aus §9 implementiert.
> `ChatMessageService.findActiveInRange`, `MemoryCompactionService.compactRange`,
> `RecompactionTags` (Konstanten, kein neuer `InboxItemType`), Hook in
> `PlanModeService.handleTodoUpdate`, `RecompactionOfferAnsweredListener`
> in `vance-brain.memory`. Bestehende `InboxAnsweredListener` filtert
> `RECOMPACTION_OFFER`-Items raus (kein Pending-Queue-Echo). Unit-Tests
> für jede Komponente plus AI-Test `TopicRecompactionAiTest` (~36s mit
> Gemini-Default) der den End-to-End-Flow durchläuft.

---

## 1. Was passiert mechanisch

Schritt-für-Schritt am konkreten Beispiel:

```
Turn 1   USER       "Lass uns den Refactor von X machen."  [Topic A start]
Turn 2   ASSISTANT  "OK, ich kümmere mich. Zuerst will ich die "
                    "Authentication klären — das ist Sub-Aufgabe B."
Turn 3   ASSISTANT  → emittiert START_PLAN für Sub-Aufgabe B   [tag MODE:plan]
Turn 4   ASSISTANT  → PROPOSE_PLAN: 3 Todos zum Auth-Setup
Turn 5   USER       "OK, mach."
Turn 6   ASSISTANT  → START_EXECUTION                          [tag MODE:execute]
…
Turn N   ASSISTANT  → TODO_UPDATE: alle 3 todos COMPLETED      [Plan-Completion]
                    
                    [Hook im PlanModeService schießt:]
                    - pre-plan-Turns existieren (Turn 1+2) → Recompaction sinnvoll
                    - Inbox-Item "Topic B abgeschlossen — soll ich
                      zusammenfassen?" wird in Eddies/Arthurs Inbox
                      gelegt
                    
Turn N+1 USER       klickt im UI „Ja, zusammenfassen"
                    
                    [Inbox-Handler ruft MemoryCompactionService.compactRange:]
                    1. Range = [Turn 3 (MODE:plan), Turn N (Plan-Completion)]
                    2. LLM-Summary über die Range erstellt
                    3. Neues MemoryDocument (kind=ARCHIVED_CHAT) gespeichert
                    4. Alle Turns in der Range bekommen archivedInMemoryId
                       gesetzt → fallen aus activeHistory() raus
                    5. SYSTEM-Message wird AM ENDE der Range eingefügt
                       (Tag RECOMPACTION:plan-<id>), Content = Summary

Turn N+2 ASSISTANT  sieht: Turn 1, Turn 2, SYSTEM-Summary-von-B, USER-N+1
                    → reagiert auf Topic A wieder
```

Der LLM sieht keinen „back to A"-Befehl — sie sieht nur eine zeitlich
geordnete Sequenz, in der das B-Segment durch eine ein-Absatz-Summary
ersetzt ist. Der rote Faden zu A bleibt natürlich erhalten.

---

## 2. Was bleibt, was wächst, was kommt neu

| Komponente | Modul | Status |
|---|---|---|
| `MemoryDocument` mit `kind=ARCHIVED_CHAT` | `vance-shared` | **Bleibt.** Wird wiederverwendet — kein neuer Memory-Typ nötig. |
| `ChatMessageDocument.archivedInMemoryId` | `vance-shared` | **Bleibt.** Wird auf Range-Mitglieder gesetzt; `activeHistory()` filtert sie raus. |
| `MemoryCompactionService` | `vance-brain.memory` | **Wächst.** Neue Methode `compactRange(processId, fromCreatedAt, toCreatedAt)` neben dem heutigen Sliding-Window-Pfad. |
| `ChatMessageDocument.tags` (v2) | `vance-shared` | **Bleibt.** Konstanten `MODE:plan`, `MODE:execute`, `PLAN_STEP_DONE:*`, neu `RECOMPACTION:plan-<id>`. |
| `PlanModeService.handleTodoUpdate` (shared) | `vance-brain.thinkengine.plan` | **Wächst.** Bei „alle Todos COMPLETED" prüft sie pre-plan-Kontext und legt eine `RECOMPACTION_OFFER`-Inbox-Item an. |
| `InboxItemKind` Enum | `vance-api` | **Wächst** um Variante `RECOMPACTION_OFFER`. |
| `InboxAnswerHandler` für `RECOMPACTION_OFFER` | `vance-brain.inbox` | **Neu.** Bei User-Antwort `ACCEPT` ruft er `compactRange` mit der vorher gespeicherten Range. |
| Inbox-Item-Payload (Range-Start-Timestamp, Plan-Name) | `vance-shared.inbox` | **Wächst.** Neue Payload-Felder, kompatibel rückwärts. |

Kein neues persistierendes Subsystem, keine neue Mongo-Collection — alles auf existierender Infrastruktur.

---

## 3. `MemoryCompactionService.compactRange(...)` — die zentrale Operation

Heute hat der Service einen Sliding-Window-Pfad (`compact(process, config)` — kompaktiert die ältesten N Turns wenn der Trigger zuschlägt). Wir ergänzen einen **range-basierten** Pfad:

```java
public CompactionResult compactRange(
        String processId,
        Instant fromCreatedAtInclusive,
        Instant toCreatedAtInclusive,
        String topicLabel) {
    // 1. Active-history-Slice in [from, to] laden — schon archivierte
    //    Rows überspringen (idempotent)
    List<ChatMessageDocument> range = chatMessageService.findActiveInRange(
            tenantId, processId, fromCreatedAtInclusive, toCreatedAtInclusive);
    if (range.isEmpty()) return CompactionResult.skipped("empty range");

    // 2. LLM-Summary-Call (gleicher Mechanismus wie heute)
    String summary = summariseTurns(range, topicLabel);

    // 3. Neues MemoryDocument(kind=ARCHIVED_CHAT) anlegen
    MemoryDocument memory = memoryService.append(MemoryDocument.builder()
            .tenantId(...).thinkProcessId(processId)
            .kind(MemoryKind.ARCHIVED_CHAT)
            .content(summary)
            .label("topic-recompaction:" + topicLabel)
            .build());

    // 4. archivedInMemoryId atomar auf alle range-rows setzen
    chatMessageService.markArchived(range.stream().map(ChatMessageDocument::getId).toList(),
                                    memory.getId());

    // 5. SYSTEM-Message am Range-Ende einfügen mit Summary
    //    (createdAt = range.last().createdAt + 1ms damit chronologisch korrekt)
    chatMessageService.append(ChatMessageDocument.builder()
            .tenantId(...).thinkProcessId(processId)
            .role(ChatRole.SYSTEM)
            .content(summary)
            .tags(Set.of("RECOMPACTION:" + topicLabel))
            .createdAt(range.getLast().getCreatedAt().plusMillis(1))
            .build());

    return CompactionResult.compacted(range.size(), summary.length(), memory.getId());
}
```

**Was hier neu vs. existing ist:**
- `ChatMessageService.findActiveInRange(...)` — kleines neues Finder-Method (Mongo `tenantId + processId + archivedInMemoryId IS NULL + createdAt BETWEEN ...`)
- `summariseTurns(...)` — Helper, der die Summary-Prompt-Kette und LLM-Call macht. Lebt entweder im Service oder wird aus der bestehenden Sliding-Window-Implementierung extrahiert (DRY).

**Was unverändert ist:** der LLM-Summary-Mechanismus selbst. Wir kompaktieren denselben Inhalt nur mit anderer Range-Selektion.

---

## 4. Hook im `PlanModeService.handleTodoUpdate`

Nach erfolgreichem TODO_UPDATE wird geprüft: alle Todos jetzt `COMPLETED`?

```java
// in PlanModeService.handleTodoUpdate, nach erfolgreichem Status-Update:
if (allTodosCompleted(refreshedProcess) && hasSubstantialPrePlanHistory(refreshedProcess)) {
    Instant planStart = findPlanStartMarker(refreshedProcess);   // tag MODE:plan auf einem turn
    if (planStart != null) {
        inboxItemService.create(InboxItemDocument.builder()
                .kind(InboxItemKind.RECOMPACTION_OFFER)
                .tenantId(refreshedProcess.getTenantId())
                .thinkProcessId(refreshedProcess.getId())
                .payload(Map.of(
                        "rangeStartAt", planStart.toString(),
                        "rangeEndAt",   "now",
                        "topicLabel",   "plan-" + refreshedProcess.getId() + "-" + planStart.toEpochMilli(),
                        "todoCount",    refreshedProcess.getTodos().size()))
                .build());
    }
}
```

**`hasSubstantialPrePlanHistory`:** zählt USER-Turns vor `planStart`. ≥ 2 → es gibt eine vorherige Konversation, die wir nicht verlieren wollen. < 2 → der Plan war wahrscheinlich die Hauptarbeit, kein Recompaction-Offer.

**`findPlanStartMarker`:** sucht in den Process-Tags nach dem letzten `MODE:plan`-Turn. Ist via `history_search`-Logik trivial:
```java
Optional<Instant> findLatestCreatedAtForTag("MODE:plan");
```
(Methode existiert seit v2 in `ChatMessageService`.)

---

## 5. Inbox-Offer-Pattern statt freie Chat-Frage

Die Recompaction wird dem User nicht über eine Chat-Message angefragt („Eddie/Arthur sagt: soll ich…"), sondern über ein strukturiertes Inbox-Item:

```
┌─────────────────────────────────────────────────────────────┐
│ 📋 Plan abgeschlossen — Topic in Memory rollen?              │
│                                                             │
│ "Auth-Setup-Plan" — 3 Todos, 12 Turns, gestartet 14:23      │
│                                                             │
│ Wenn du dieses Thema jetzt abschließt, kann ich die zwölf   │
│ Plan-Turns zu einer kurzen Zusammenfassung verdichten — der │
│ rote Faden zum vorherigen Thema bleibt klar.                │
│                                                             │
│   [ ✓ Ja, zusammenfassen ]                                  │
│   [ ✗ Nein, im Kontext behalten ]                           │
│   [ — Light: Summary erzeugen, aber Originale aktiv lassen ]│
└─────────────────────────────────────────────────────────────┘
```

Drei Antwort-Optionen:
- **Accept** → `compactRange` läuft, Range archiviert, Summary als SYSTEM-Message inserted
- **Reject** → Inbox-Item bleibt mit Status `dismissed`, keine Mutation
- **Light** (optional v1) → nur Summary als SYSTEM-Message inserted, Originale bleiben aktiv (Halb-Compactness für Power-User, die noch Detail-Zugriff wollen)

v1 reicht **Accept + Reject**; Light kommt nach.

---

## 6. Tag-Konvention

| Tag | Wer setzt | Bedeutung |
|---|---|---|
| `MODE:plan` | `PlanModeService.handleStartPlan` (existiert seit v2) | Plan-Start-Marker — Range-Anker |
| `MODE:execute` | `PlanModeService.handleStartExecution` (existiert seit v2) | Mode-Übergang, kein Recompaction-Anker |
| `PLAN_STEP_DONE:<id>` | `PlanModeService.handleTodoUpdate` (existiert seit v2) | pro Todo-Completion |
| `RECOMPACTION_OFFER` | Inbox-Item-Tag, sitzt im Inbox-Sub-System | „Hook hat zugeschlagen, User wurde gefragt" |
| `RECOMPACTION:<topic-label>` | SYSTEM-Message-Tag nach erfolgreicher Recompaction (NEU) | Markiert die Summary-Message; `history_search` findet sie später |

**Kein neuer Marker** im normalen Conversation-Stream. Die Existing-Tags reichen.

---

## 7. Edge-Cases & Entscheidungen

### Verschachtelte Pläne

A startet Plan-für-B, B startet Plan-für-C, C completed → Hook auf C; B noch active. Drei Optionen:
- **(v1) Stack-basiert:** Plan-Start-Marker wird im Service auf einen LIFO-Stack im Process gelegt. Bei Plan-Completion wird der jüngste gepoppt. Empfohlene Default-Variante — funktioniert sauber bei korrekter Verschachtelung.
- **(v2) Explizite `parentPlanId`** in PROPOSE_PLAN, damit Plan-Hierarchie persistent ist.

Für v1: einfacher Stack reicht; nested Recompactions sind realistisch eher selten.

### Was wenn der Plan abgebrochen wird (nicht alle Todos done)

Der Hook feuert nicht. Korrekt — wir kompaktieren nur abgeschlossene Topics. Wer manuell Recompaction auf abgebrochenen Plan will, kann später eine `/recompact <since>` User-Command bekommen (v1.5 Bonus).

### Pre-Plan-Kontext-Schwelle

`hasSubstantialPrePlanHistory` zählt **USER-Rolle** vor `planStart` ≥ 2. Konfigurierbar via Setting `vance.recompaction.minPrePlanUserTurns`, Default 2.

### Range-Inklusion: bezieht die Recompaction die `MODE:plan`-Turn selbst ein?

Ja. Der `START_PLAN`-Turn ist Teil von B, gehört in die Summary mit rein. Range `[planStart, planEnd]` inklusive.

### LLM kann nach Recompaction noch auf Original-Turns zugreifen

Über `history_search` (v2) findet die LLM die archivierten Turns via Tag-/Text-Suche. `history_recall` lädt sie konkret. Kein Datenverlust — nur kein automatischer Prompt-Inject.

### Wann ist Recompaction destruktiv

Nie. Original-Rows bleiben mit `archivedInMemoryId` gesetzt in Mongo. `history(...)` (audit-Pfad) liefert sie weiterhin. Nur `activeHistory(...)` (LLM-Replay) filtert sie raus.

### Kosten pro Recompaction

Ein zusätzlicher LLM-Summary-Call (gleiche Größenordnung wie heutige Compaction). Bei N=10 Turns à 500 Token = ~5k Token input → 1 Summary-Call ~5-10k Token total. Marginal.

---

## 8. Tests

**Unit-Level:**

| Test | Was |
|---|---|
| `MemoryCompactionServiceRangeTest` | `compactRange` selektiert korrekt, archivedInMemoryId wird gesetzt, SYSTEM-Message landet, Idempotenz auf bereits archivierte Rows |
| `PlanModeServiceRecompactionHookTest` | Hook feuert bei „alle COMPLETED" + pre-plan-Kontext vorhanden; feuert NICHT ohne pre-plan-Kontext; korrekte Inbox-Item-Payload |
| `RecompactionInboxAnswerHandlerTest` | Accept → `compactRange` Call; Reject → keine Mutation |
| `InboxItemKindTest` | RECOMPACTION_OFFER serialisiert + deserialisiert |

**End-to-End (opt-in AI-Test):**

`TopicRecompactionAiTest` in `qa/ai-test/`:
1. Arthur in instant-hole, 2 User-Turns zum „Topic A" stellen
2. User prompt: „Bitte erstmal das Auth-Setup als Sub-Aufgabe planen und durcharbeiten" → Arthur emittiert START_PLAN → PROPOSE_PLAN → START_EXECUTION → TODO_UPDATE bis alle done
3. Verifizieren: RECOMPACTION_OFFER-Inbox-Item existiert
4. Programmatisch Inbox-Item beantworten (Accept)
5. Verifizieren: B-Range hat `archivedInMemoryId` gesetzt; SYSTEM-Message mit `RECOMPACTION:*`-Tag existiert; nächster Arthur-Turn sieht in seiner activeHistory die Topic-A-Turns + die Summary, NICHT die B-Turns

Aufwand AI-Test: ~30 Min + 1 LLM-Call.

---

## 9. Umsetzungs-Reihenfolge

**Voraussetzung:** `planning/archive/plan-mode-shared.md` und (für Eddie-Nutzung) `planning/archive/eddie-plan-mode.md` umgesetzt.

1. ✅ **`ChatMessageService.findActiveInRange(...)`** — kleines Finder-Method in `vance-shared`. 4 Unit-Tests (`ChatMessageServiceFindActiveInRangeTest`).
2. ✅ **`MemoryCompactionService.compactRange(...)`** — neue Methode neben `compact(...)`. `callSummarizer(...)` mit `priorSummary=null` wiederverwendet. 4 Unit-Tests (`MemoryCompactionServiceRangeTest`).
3. ✅ **`RecompactionTags`-Konstanten** statt neues `InboxItemType` — `APPROVAL` als type, `RECOMPACTION_OFFER` als Tag-Discriminator. Payload-Keys identisch zu §4-Entwurf. Klasse `vance-brain.memory.RecompactionTags`.
4. ✅ **Hook in `PlanModeService.handleTodoUpdate`**: `maybeOfferRecompaction(refreshed)` nach erfolgreichem TODO_UPDATE. Pre-plan-Threshold `MIN_PRE_PLAN_USER_TURNS = 2`. 5 Unit-Tests (`PlanModeServiceRecompactionHookTest`).
5. ✅ **`RecompactionOfferAnsweredListener`** in `vance-brain.memory` — hört auf `InboxItemAnsweredEvent`, filtert nach `TAG_INBOX_OFFER`, ruft `compactRange` bei `DECIDED + approved=true`. Existierender `InboxAnsweredListener` skipt `RECOMPACTION_OFFER` damit kein Pending-Queue-Echo zur Engine geht. 7 Unit-Tests (`RecompactionOfferAnsweredListenerTest`).
6. ✅ **AI-Test `TopicRecompactionAiTest`** in `qa/ai-test/` — End-to-End-Validation mit echtem LLM (Gemini-Run in ~36s, 4 LLM-Calls). 2 USER-Turns Topic-A-Chitchat, dann Plan-Trigger → Arthur emittiert `START_PLAN` + `PROPOSE_PLAN` mit 2 Todos. Test fast-forwarded die TODO-Completion + ruft Hook direkt; Inbox-Offer landet; Test akzeptiert via `inboxItemService.answer`; Listener triggert `compactRange`; SYSTEM-Marker + archivedInMemoryId + `ARCHIVED_CHAT`-Memory mit `metadata.recompaction=true` werden verifiziert.

Jeder Schritt eigener Commit, einzeln mergebar.

---

## 10. Geschätzter Aufwand

- Schritte 1-5 (Code + Unit-Tests): ~1 Tag
- Schritt 6 (AI-Test): ~30 Min Code + 1 LLM-Call

**Gesamt: ~1 Tag.** So gering weil 80% existierende Infrastruktur ist (`MemoryCompactionService` Summary-Pattern, Inbox-Item-System, Plan-Mode-Tags aus v2). Der einzige strukturelle Neuteil ist die Range-Variante des Compactors.

---

## 11. Was es NICHT ist

- **Kein LLM-Tool `recompact_topic`.** Hook ist semantischer Trigger im Plan-Mode-Flow.
- **Keine destructive Operation.** Original-Rows bleiben in Mongo, weiterhin auditbar + recallbar.
- **Kein neuer Memory-Typ.** `MemoryKind.ARCHIVED_CHAT` wird wiederverwendet.
- **Keine automatische Ausführung ohne User-Bestätigung.** Inbox-Offer ist Pflicht-Zwischenstep.
- **Keine ungerichtete Verschachtelung.** v1 deckt nur sauber gestapelte Pläne ab — verschränkte Topics sind aus dem Scope.

---

## 12. Beziehung zu anderen Plänen

- `planning/archive/plan-mode-shared.md` — **Voraussetzung.** Hook lebt im PlanModeService.
- `planning/archive/eddie-plan-mode.md` — sobald Eddie den Shared-Layer nutzt, gilt der Hook für Eddie automatisch. Kein zusätzlicher Code.
- `planning/archive/process-history-search.md` (umgesetzt) — `history_search` + `history_recall` machen archivierte B-Turns wiederfindbar. Recompaction nutzt die existierende Tag-Konvention (`MODE:plan` als Range-Anker).
- `planning/archive/brain-context-assembler.md` — `MemoryCompactionService` ist hier orthogonal: wir erweitern den Service, brechen aber nichts in seinem Sliding-Window-Pfad.
