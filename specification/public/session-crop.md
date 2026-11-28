# Vancetope — Session Modify / Crop

> „Crop" entfernt Nachrichten aus der **Erinnerung** einer Session, ohne sie
> zu löschen. Der Nutzer kann einzelne Turns mittendrin entfernen oder „ab
> hier abschneiden" (diese Nachricht und alle folgenden) — und alles jederzeit
> wieder herstellen. Entfernte Nachrichten bleiben in der Datenbank
> (audit-lesbar), sind aber für die KI unsichtbar: raus aus jedem
> LLM-Replay-, Compaction-, Recompaction- und History-Search-Pfad und aus
> dem Chat-Verlauf. Die Aktion sitzt im Session-Menü der Chat-Liste (`✂`) und
> öffnet ein Modal — die Ziel-Session muss nicht geöffnet sein.
>
> Siehe auch: [session-lifecycle](session-lifecycle.md) | [session-duplicate](session-duplicate.md) | [memory-compaction](memory-compaction.md) | [websocket-protokoll](websocket-protokoll.md)

---

## 1. Markierung — kein neues Attribut

„Removed" wird über den **bestehenden** `meta.kind`-Typ auf `ChatMessageDocument`
ausgedrückt (dieselbe Mechanik wie `kind=interim`), mit dem neuen Wert
**`meta.kind = "removed"`**:

- `ChatMessageDocument.KIND_REMOVED = "removed"` + Helfer `isRemoved()` —
  parallel zu `KIND_INTERIM`/`isInterim()`.
- **Kein neues DB-Feld.** Da `ChatMessageDto.meta` ohnehin zum Client geht,
  sieht die Crop-UI den Zustand (`meta.kind === 'removed'`) ohne DTO-Änderung.
- Nur der Marker ändert sich — `content`, `role`, `tags`, Zeitstempel bleiben
  unangetastet. Reversibel: Marker entfernen = Nachricht zurück in der
  Erinnerung.

Abgrenzung zu den anderen Ausschluss-Mechanismen: `archivedInMemoryId`
(Compaction) faltet Nachrichten in eine Summary; `STRENGTH:*`-Tags sind ein
Soft-Filter. „removed" ist die **explizite Nutzer-Entscheidung** „das gehört
nicht in die Erinnerung".

## 2. Wo „removed" respektiert wird

| Pfad | Methode | Verhalten |
|------|---------|-----------|
| LLM-Replay (alle Engines, Compaction, Prak) | `ChatMessageService.activeHistory` | removed **raus** (zusätzlich zu interim) |
| Chat-Scrollback (REST) | `activeHistoryWithInterim` | removed **raus**, interim bleibt (gedimmt) |
| Crop-Editor | `historyForCrop` | removed **drin** (zum Wiederherstellen), interim raus |
| Recompaction-Range | `findActiveInRange` | removed **raus** (Query-Criteria) |
| history_search-Tool | `search` | removed **raus** (Query-Criteria) |
| WS-Resume-Push | `SessionCreateHandler.pushAppendedMessages` | removed nicht re-emittiert |
| Audit / voller Verlauf | `history` | removed **drin** (nichts geht verloren) |

## 3. Mutation

`ChatMessageService`:
- `markRemoved(tenantId, sessionId, ids)` — `$set meta.kind=removed`, tenant+session-gescoped, idempotent.
- `unmarkRemoved(tenantId, sessionId, ids)` — `$unset meta.kind`, nur auf Zeilen die aktuell `removed` sind (schützt einen evtl. `interim`-Marker).

## 4. API

- **`GET /brain/{tenant}/sessions/{id}/messages?includeRemoved=true`** —
  Crop-Liste (logische Konversation inkl. entfernter, ohne interim).
  **Owner-only** (der normale Scrollback bleibt für geteilte Sessions
  lesbar; die Crop-Sicht nicht).
- **`PATCH /brain/{tenant}/sessions/{id}/messages/crop`** — Body
  `SessionCropRequest { remove: string[], restore: string[] }` (beide
  optional/idempotent). Owner-only, `Action.WRITE`. Antwort: die frische
  Crop-Liste (`ChatMessageDto[]`), damit das Modal in einem Roundtrip
  neu rendert. Crop-ab-Punkt drückt der Client als `remove`-Liste aller
  Nachrichten ab dem gewählten Punkt aus.

## 5. Web-UI

`✂ Zuschneiden` im `SessionActionsMenu` (owner-gated, in jedem Session-Zustand
— die History übersteht Archivierung). Ist die Session gerade verbunden
(`session.bound` — jemand arbeitet ggf. daran), warnt die UI vorab per
Bestätigungsdialog, bevor das Modal öffnet (konsistent mit der Compact-Aktion,
siehe [session-compact](session-compact.md) §4). Öffnet `SessionCropModal` (Host:
`PickerView`): Liste aller Nachrichten mit Checkbox pro Turn, `✂`-Button „ab
hier abschneiden", Live-Vorschau (entfernt = durchgestrichen/rot, wiederher-
gestellt = grün), Batch-Apply mit Änderungs-Zähler. Persistiert erst bei
„Anwenden" (Diff → `remove`/`restore`), davor rein lokal und verwerfbar.

## 6. Grenzen (v1)

- Keine WS-Live-Benachrichtigung an eine gerade offene Chat-Ansicht derselben
  Session: wer den Chat parallel offen hat, sieht die Entfernung erst nach
  Reload/Reconnect. (Die REST- und Resume-Pfade sind konsistent; nur der
  laufende Live-Stream wird nicht rückwirkend bereinigt.)
- Cropping wirkt auf den `chat`-Prozess der Session (die Nutzer-Konversation).
  Worker-Sub-Prozesse haben keine eigene Crop-Oberfläche.
- Keine Kaskade auf bereits erzeugte Compaction-Summaries: eine Summary, die
  eine später entfernte Nachricht zusammenfasste, wird nicht neu berechnet.
  Neue Compactions berücksichtigen den removed-Status.
