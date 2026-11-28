# Eddie als Moderator: Output-Triage + Working-Memory

> Entwurf für eine spätere Implementierung. Aufbauend auf der Eddie-Hub-
> Mechanik (`specification/public/eddie-engine.md` §6 Channel-Adapter, §7 Working
> WS) und dem Plan-Mode-Forwarding aus `planning/archive/eddie-plan-mode.md`
> (geteilte Datenstruktur `WorkerLinkSnapshot`).
>
> Ziel: Eddie soll Worker-Output kontrolliert an den User durchreichen,
> ohne bei kritischen Inhalten zu improvisieren — und gleichzeitig den
> Faden im Dialog behalten, wenn Output nur weitergeleitet oder in die
> Inbox gelegt wird.

## Problem

Eddie ist Hub-Persona, sie delegiert Arbeit an Worker (Arthur, Ford,
Marvin, Vogon) in fachlichen Projekten. Worker-Outputs kommen über die
Working-WS rein und werden heute von Eddie wahlweise reformuliert,
1:1 durchgereicht oder in den Inbox-Editor geschoben. Zwei Schwächen:

1. **Eddie improvisiert bei kritischen Outputs.** Plan-Vorlagen,
   Approval-Fragen, Daten-Lösch-Bestätigungen sollten unverändert beim
   User landen — Eddies Reformulierung verliert Spezifität.
2. **Eddie verliert den Faden.** Wenn Worker-Output durchgeleitet oder
   in die Inbox geschoben wird, hat Eddie ihn nicht „gelesen". Beim
   nächsten User-Turn („nimm Variante B") fehlt der Kontext.

## Lösung in drei Bausteinen

### 1. Output-Triage-Service (engine-agnostisch, vorgelagert)

Vor dem bestehenden Channel-Adapter (`eddie-engine.md` §6) läuft ein
**kleiner LLM-Call** auf einem schnellen Modell (`default:fast`). Er
entscheidet strukturiert pro eingehendem Worker-Frame:

```json
{
  "decision": "VERBATIM" | "REFORMULATE" | "INBOX",
  "criticality": "LOW" | "MEDIUM" | "HIGH",
  "spokenAnnouncement": "Arthur hat einen Plan vorgelegt",
  "memorySummary": "arthur-1 hat Plan für Auth-Refactoring vorgelegt: Variante A (3 Schritte) oder B (2 Schritte + Migration). Approval pending."
}
```

**Heuristik vor LLM-Call** spart geschätzt 70–80% der Calls. Schwellen
sind **voice-mode-abhängig** (Eddie ist Voice-Default, siehe
`eddie-engine.md` §5):

| Heuristik | Voice-Mode (Default) | Text-Mode |
|---|---|---|
| Kurz → VERBATIM | `len < 60 chars && plain prose` | `len < 200 chars && kein code/json/diff` |
| Lang → INBOX | `len > 400 chars` | `len > 2000 chars` |
| Markdown / Code / JSON / Diff | **gesperrt für VERBATIM** — INBOX (oder REFORMULATE mit `info`-Begleitblock) | INBOX oder VERBATIM, kein REFORMULATE |
| Worker setzt `outputHint` | respektieren (skip LLM) | respektieren (skip LLM) |

**Hard-Override:** Bei `criticality: HIGH` ist `REFORMULATE` verboten.
Eddie wählt VERBATIM oder INBOX. Schutz vor Halluzination bei
Plan-Approval, Daten-Lösch-Bestätigung etc.

**Im Voice-Mode** ist VERBATIM zusätzlich gesperrt für Outputs mit
Markdown-/Code-Anteilen — der TTS-Layer kann sie nicht sinnvoll
vorlesen. Eddie konvertiert solche Outputs entweder in einen reinen
Voice-Text (REFORMULATE mit optionalem `info`-Begleitblock fürs
visuelle Rendering) oder schiebt sie in die Inbox.

**Plan-Frames (`todos-updated`, `plan-proposed`, `process-mode-changed`)
laufen NICHT durch die Triage** — die haben ihren eigenen Pfad
(siehe `eddie-plan-mode.md`). Triage greift nur bei Chat-Output und
ProcessEvents.

### 2. Working-Memory in `WorkerLinkSnapshot`

Die geteilte Datenstruktur ist in `eddie-plan-mode.md` definiert. Die
Triage-spezifischen Felder darauf:

```java
class WorkerLinkSnapshot {
    // ... Identität + Connection (siehe eddie-plan-mode.md) ...

    // Working-Memory aus Triage:
    @Nullable String triageSummary;       // letzte memorySummary
    Criticality lastCriticality;
    Instant lastUpdate;
    @Nullable String lastInboxItemId;     // wenn letztes Routing INBOX war
}
```

**Update-Strategie:** upsert by `workerProcessId`. Eine Zeile pro Worker,
immer letzte Summary. Memory wächst linear in Anzahl Worker, nicht in
Anzahl Worker-Events.

**Render im System-Prompt:**

```
<delegated_workers>
- arthur-1 (running, last update 12s ago): Plan für Auth-Refactoring vorgelegt: Variante A (3 Schritte) oder B (2 Schritte + Migration). Approval pending.
- ford-2 (done): Tests für Login-Component erstellt, alle grün.
- arthur-3 (blocked): warte auf User-Entscheidung zur DB-Wahl.
</delegated_workers>
```

Block ist token-cache-stabil (ändert sich nur bei Worker-Events).
Cleanup: nur die letzten 10 aktiven Worker rendern. `DONE`-Einträge
fallen nach N Eddie-Turns aus dem Render-Block (Snapshot bleibt
persistiert für Audit).

### 3. ChannelAdapter erweitert um Triage + Memory-Update

Der bestehende `eddie-engine.md` §6 Channel-Adapter wird vor dem
Pass-Through-Routing erweitert:

```java
class EddieChannelAdapter {
    void onWorkerFrame(Frame frame, WorkerLinkSnapshot link) {
        if (isPlanFrame(frame)) {
            // siehe eddie-plan-mode.md §4
            updatePlanMirror(link, frame);
            triggerPlanFusion();
            return;
        }

        if (frame instanceof ChatOutputOrProcessEvent) {
            TriageResult t = triageService.classify(frame, link);

            // Memory: persistieren auf Eddies ThinkProcessDocument
            link.triageSummary = t.memorySummary();
            link.lastCriticality = t.criticality();
            link.lastUpdate = Instant.now();

            // Pass-Through: ergänzt um relayMode + announcement
            switch (t.decision()) {
                case VERBATIM -> userWs.send(frame.toRelay(verbatim=true));
                case REFORMULATE -> userWs.send(frame.toRelay(verbatim=false));
                case INBOX -> {
                    String itemId = inboxService.create(frame, t.spokenAnnouncement());
                    link.lastInboxItemId = itemId;
                    userWs.sendVoice(t.spokenAnnouncement());
                }
            }
        }
    }
}
```

Atomic via `findAndModify` auf Parent-Document (Working-Memory-Update
ist embedded array).

## Eddies Action-Schema-Anpassung

Eddies Code wird **kleiner** für den Pass-Through-Pfad: sie muss nicht
mehr selbst entscheiden, ob reformulieren — der Channel-Adapter hat das
schon gemacht. Eddie liest aus ihrer Pending-Queue nur noch das
Triage-Ergebnis (`relayMode`, `spokenAnnouncement`) und kann auf der
nächsten Lane-Aktion direkt darauf reagieren (zustimmen, weiterleiten,
neuen Worker-Befehl emittieren).

System-Prompt verliert „entscheide ob du den Worker reformulieren
willst", gewinnt „beim eingehenden ProcessEvent ist `relayMode`
vorgegeben — folge ihm. Working-Memory zeigt, was alle deine Worker
gerade tun."

## Wo wird Triage konfiguriert?

Drei Schichten:

- **Tenant-Setting** `triage.model = default:fast` (default)
- **Recipe-Property** `triageMode = enabled | disabled | hint-only`
  (default `enabled` für Eddie-Recipe)
- **Engine-Default** `Eddie.usesTriage() = true`

Power-User kann pro Project „keine Triage" wählen.

## Edge-Cases

**Stale-Detection.** `lastUpdate` mitrendern (`12s ago`, `47min ago`).
Eddie kann von sich aus „Arthur ist still seit 47min, soll ich pingen?"
melden.

**Approval-Resolved.** `InboxAnsweredListener` emittiert `ProcessEvent`
an Worker → Worker reagiert, schickt Folge-Event → Triage updated
Summary auf „Variante B akzeptiert, Worker führt aus". Kein Sonderpfad.

**Memory-Reset.** Bei `DONE`-Status + User-Bestätigung („danke, fertig")
fällt Eintrag aus Render-Block. Snapshot bleibt persistiert.

**Memory-Bloat.** Hard-Limit: max 10 aktive Worker im Render. Mehr →
Audit-Tool zur Nachfrage (`delegated_worker_history(processId)`).

**Cross-Project-Eddie.** Working-Memory ist Eddie-Process-scoped, bleibt
Session-lang gültig. Korrekt — Eddie soll nicht über Sessions hinweg
„erinnern".

**Pod-Caveat.** Eddies User-Projekt hat keinen Home Pod
(`eddie-engine.md` §2.4) — bei Reconnect ggf. anderer Pod. Da
`WorkerLinkSnapshot` als embedded Array auf `ThinkProcessDocument` in
Mongo persistiert, übersteht der Working-Memory-State den Pod-Wechsel
ohne weiteres Zutun. Die WS-Connection selbst wird auf dem neuen Pod
neu aufgebaut (Reconnect via gespeichertem `workerSessionId`).

## Implementierungs-Reihenfolge

1. **`WorkerLinkSnapshot` als embedded Liste in `ThinkProcessDocument`**
   (vance-shared). Definiert in `eddie-plan-mode.md` (Doc 3); hier nur
   die Triage-Felder ergänzen. Repository-Methode
   `upsertWorkerLink(processId, snapshot)`.
2. **`OutputTriageService`** (vance-brain): Heuristik-Vorab,
   JSON-strukturiertem LLM-Output, `default:fast`-Modell-Alias,
   `criticality`-Hard-Override.
3. **`EddieChannelAdapter`** (vance-brain) erweitern: ruft Triage,
   updatet `WorkerLinkSnapshot.triageSummary`, dispatched
   Pass-Through gemäß `decision`.
4. **`PendingMessageDocument`** um Felder `relayMode`, `criticality`,
   `spokenAnnouncement` erweitern (vance-shared).
5. **Eddies Action-Schema** (vance-brain): Pass-Through liest
   `relayMode` deterministisch.
6. **`EddieEngine.buildSystemPrompt()`** rendert
   `<delegated_workers>`-Block aus `WorkerLinkSnapshot`-Liste
   (gefiltert auf aktive, sortiert nach `lastUpdate`).
7. **End-to-End-Test in qa/ai-test/**: Eddie spawnt Worker, Worker
   emittiert kritisches Event, Triage entscheidet INBOX, Eddie macht
   `RELAY_INBOX`, Working-Memory enthält Summary, User fragt nach
   „Variante B" → Eddie weiß Bescheid.

**Aufwand:** ~5–7 Tage zusammen, davon Test ~1 Tag.

## Trennung zu Plan-Mode (`eddie-plan-mode.md`)

Diese Erweiterung ist **engine-agnostisch und unabhängig vom
Plan-Mode-Forwarding**. Beide Erweiterungen teilen sich die Datenstruktur
`WorkerLinkSnapshot` (eine Quelle pro Worker), aber der Code-Pfad ist
disjunkt:

- **Triage-Pfad** (dieses Doc): Chat-Output und ProcessEvents → Triage →
  Pass-Through.
- **Plan-Pfad** (`eddie-plan-mode.md`): Plan-Frames → Mirror-Update →
  Fusion → User-Push.

Plan-Approval-Items profitieren automatisch: Plan-Vorlagen kommen über
den Plan-Pfad an den User, der Triage-Pfad sieht parallel das
ProcessEvent „Plan vorgelegt", schreibt das in Working-Memory; Eddie
kennt also den Status, ohne den Plan-Inhalt selbst zu sehen.

## Offene Fragen

- **Triage-Modell-Latency-Budget:** akzeptable Obergrenze pro
  Worker-Event? (Wenn `default:fast` mal 800ms braucht, kommt das beim
  User an.)
- **Heuristik-Tuning:** wann gilt etwas als „enthält Code-Block"?
  Markdown-Triple-Backtick reicht? Oder auch Python-Indentation-Block?
- **Tool für Eddie zum aktiven Working-Memory-Lookup:**
  `delegated_worker_history(processId)` — nice-to-have oder muss?
- **Persistenz-Audit:** sollen alle historischen Summaries pro Worker
  in eine eigene Mongo-Collection (`workingMemoryAudit`) wandern, oder
  reicht „letzte Summary überschreibt" + Worker-eigener Process-Log?
