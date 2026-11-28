# Vancetope — Session Compact (manual)

> „Compact" stößt die Memory-Compaction einer Session manuell an: ältere
> Chat-Turns werden in eine `ARCHIVED_CHAT`-Summary gefaltet, damit das
> Kontextfenster kleiner wird — dieselbe Mechanik, die die Engine sonst
> automatisch an ihrer Schwelle fährt. Die Aktion sitzt im Session-Menü der
> Chat-Liste (`🗜`). Läuft **auf der Prozess-Lane** (serialisiert mit Turns),
> ist owner-only, und ein No-op („nichts mehr zu verdichten") ist ein
> normales Ergebnis, kein Fehler.
>
> Siehe auch: [session-lifecycle](session-lifecycle.md) | [session-crop](session-crop.md) | [memory-compaction](memory-compaction.md) | [websocket-protokoll](websocket-protokoll.md)

---

## 1. Ausgangslage

`MemoryCompactionService.compact(process)` existiert und wird von den Engines
mitten im Turn über `compactIfNeeded(...)` gefahren. Manuell war Compaction
bisher **nur per WebSocket** (`PROCESS_COMPACT` → `ProcessCompactHandler`,
Foot `/compact`) erreichbar — **kein REST-Endpoint**. `compact(process)` ist
selbstgenügsam: es löst seinen Summarizer-`AiChatConfig` aus den Settings auf
(`ai.default.provider`/`ai.default.model`) und braucht **kein** `ModelInfo`
(das nur der schwellwert-gesteuerte `compactIfNeeded`-Pfad benötigt).

## 2. Lane-Sicherheit (und ein mitbehobener Race)

Compaction schreibt eine neue `MemoryDocument` und ruft
`chatMessageService.markArchived(...)` auf den aktiven Chat-Zeilen. Läuft das
parallel zu einem Turn, der seinen Prompt bereits aus `activeHistory(...)`
gebaut hat, wird dessen In-Memory-Prompt/Anchor inkonsistent. Deshalb läuft
manuelle Compaction über `LaneScheduler.submit(chatProcessId, …)`: die
Prozess-Lane ist FIFO, die Compaction läuft **zwischen** Turns, nie parallel.

Der bestehende WS-Handler `ProcessCompactHandler` rief `compact(process)`
vorher **synchron auf dem WS-Thread** (off-lane) — dieser Race wurde
mitbehoben: auch der WS-/Foot-Pfad läuft jetzt über die Lane.

## 3. „Schon compacted" / No-op

`compact()` gibt ein `CompactionResult` mit `compacted=false` + `reason`
zurück, wenn nichts zu tun ist — v.a. wenn die aktive History ≤ `keepRecent`
(`FordProperties`, Default 10) ist, oder alles PINNED/STRONG/im recent-Anchor
liegt, oder der Summarizer leer/fehlerhaft antwortet. Nach einer Compaction
schrumpft die aktive History auf ~10 → ein sofortiger zweiter Aufruf ist ein
sauberer No-op. Die UI zeigt das als neutrale Info („Nichts zu verdichten"),
**nicht** als Fehler.

## 4. „Jemand arbeitet gerade daran"

Signale: `SessionConnectionRegistry.connectionCount(sessionId)`,
`SessionDocument.boundConnectionId` (≠ null = gebunden),
`ThinkProcessDocument.getStatus() == RUNNING`.

Policy: **Warnen + Bestätigen bei verbundenem Client.** Die Web-UI prüft das
`bound`-Flag der Session (bereits in der Listen-Daten) und zeigt bei
verbundener Session einen Bestätigungsdialog. Ausgeführt wird trotzdem sicher
auf der Lane — die Bestätigung ist reine Nutzer-Vorwarnung, keine technische
Notwendigkeit.

## 5. API

**`POST /brain/{tenant}/sessions/{id}/compact`** (owner-only, `Action.EXECUTE`):

- Löst den Chat-Prozess auf (`sessionId → chatProcessId → ThinkProcessDocument`;
  fehlt er, No-op-Antwort `reason="no chat process"`).
- Reiht `compact(process)` auf der Lane ein und wartet bis
  `COMPACT_TIMEOUT_MS` (60 s). Bei Timeout: `deferred=true` — die Compaction
  bleibt eingereiht und läuft nach dem aktuellen Turn.
- Antwort `SessionCompactResponse { compacted, messagesCompacted,
  summaryChars, memoryId, reason, deferred }`.

WS-Pfad unverändert im Vertrag (`PROCESS_COMPACT` / `ProcessCompactResponse`),
nur intern auf die Lane umgestellt.

## 6. Web-UI

`🗜 Verdichten` im `SessionActionsMenu` (owner-gated, in jedem Session-Zustand).
Bei verbundener Session Bestätigungsdialog. Das Ergebnis erscheint als
transiente Info-Banner in der Session-Liste (`PickerView`): „Verdichtet: N
Nachrichten zusammengefasst" / „Nichts zu verdichten" / „Verdichtung
eingereiht". Geteilte Aktions-Logik im Composable `useSessionActions`
(`compact()`), gemeinsam mit den übrigen Session-Aktionen.

## 7. Grenzen (v1)

- Keine eigene Fortschrittsanzeige während der Summarizer-LLM-Call läuft; die
  UI wartet auf die HTTP-Antwort bzw. bekommt bei laufendem Turn „eingereiht".
  Verbundene Clients sehen zusätzlich das bestehende `StatusTag.COMPACTION`-
  Progress-Frame.
- Wirkt auf den `chat`-Prozess der Session. Worker-Sub-Prozesse haben keinen
  eigenen manuellen Compact-Trigger.
- Kein Range-/Topic-Recompaction über diese Aktion (nur Sliding-Window); die
  Range-Variante bleibt engine-/Plan-Mode-intern.
