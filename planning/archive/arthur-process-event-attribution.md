# Chat-Engines — Event-Attribution beim Drain & RELAY (Arthur + Eddie)

**Status (2026-06-14):** Bug bestätigt in Live-Session `sess_74370018d45746c0b84232cb465a06bb` (Projekt `vibecoding`, Tenant `acme`, Arthur). Das zugrundeliegende Schema-Pattern existiert identisch in Eddie — siehe Abschnitt „Eddie-Symmetrie" unten. Trace-Material und MongoDB-Dumps unter `analysis/sess_74370018/`. Spec-Referenzen: `specification/public/arthur-engine.md`, Eddie-Pendant in `instructions/eddie-engine.md`. Diese Datei sammelt zusammenhängende Hardening-Punkte rund um den Umgang von Parent-Engines mit parallelen Worker-Replies; weitere Punkte werden unten ergänzt.

## Symptom

User-Turn `15:29:13` „Mache einen ausführlicheren bericht, **nutze marvin engine dafür**".

Arthur reagierte korrekt:

```
15:29:26.8  arthur_action {
  "type": "DELEGATE",
  "preset": "marvin",
  "message": "Verstanden. Ich starte eine ausführliche Recherche…",
  "prompt": "Erstelle einen ausführlichen Bericht … Recherchiere
             auch den Begriff 'Claude Opus 4.8' …"
}
```

`think_processes` zeigt `marvin-d62f4b` mit `thinkEngine: marvin` als Folge. Spawn ist sauber.

Was schiefging: 5 Sekunden später, im *nächsten* Arthur-Turn (turnId-Wechsel `399e12` → `31cb6d`), drained Arthur ein stale Ford-PROCESS_EVENT, das um 15:29:19 erzeugt wurde — also als Antwort auf den *vorherigen* User-Turn vom 15:27:45 („Übersicht der modelle"). Arthur emittierte:

```
15:29:31.79  arthur_action {
  "type": "RELAY",
  "source": "delegated-9ced90",    ← Ford, nicht Marvin
  "prefix": "Der Worker hat die Recherche abgeschlossen. Hier ist
             die ausführliche Übersicht …",
  "reason": "Der Marvin-Worker hat die Recherche … abgeschlossen."
}
```

Marvins erster Trace ist `15:29:36` — Arthur konnte zum RELAY-Zeitpunkt unmöglich Marvin-Output gehabt haben. Der User bekam Fords Reply als „Marvin-Ergebnis" verkauft.

Folgeschaden im selben Faden: User fragt „Läuft marvin noch?", Arthur ruft `process_list` (gut), gibt aber als erste Antwort „Nein, abgeschlossen" aus und korrigiert sich erst in einem Nachsatz auf „IDLE" (falsch — war PAUSED).

## Root Cause

Zwei lose gekoppelte Probleme an derselben Stelle:

### (a) PROCESS_EVENT trägt keine Korrelations-ID

`SteerMessage.ProcessEvent` (vance-brain/`thinkengine/SteerMessage.java` Z. 118-125) hat:

```java
record ProcessEvent(
        Instant at,
        @Nullable String idempotencyKey,
        String sourceProcessId,
        ProcessEventType type,
        @Nullable String humanSummary,
        @Nullable Map<String, Object> payload) implements SteerMessage { }
```

Kein Feld, das sagt: *„Dies ist die Antwort auf User-Input X / Turn Y / DELEGATE-Job Z."* Arthur kann beim Drain nicht unterscheiden, ob ein Ford-Reply zur aktuellen oder zur vorigen User-Frage gehört.

### (b) RELAY-Schema lässt deterministische Felder frei

`ArthurActionSchema.java` (Z. 295-305) definiert für RELAY:

- `source: <string>` — Process-Name, freie LLM-Wahl
- `prefix: <string>` — freier String, vom LLM formuliert
- `reason: <string>` — Audit-Text, vom LLM formuliert

Es gibt **keinen** Engine-Check, dass `prefix`/`reason` und `source` semantisch konsistent sind. Das LLM kann „source=delegated-9ced90" eintragen und im prefix „Der Marvin-Worker sagt…" schreiben — die Engine validiert nichts.

Generelles Muster: *jedes Mal, wenn das Tool-Schema dem LLM einen freien String erlaubt, wo eine deterministische Wahl möglich wäre, ist das eine Bug-Fabrik.*

## Fix-Vorschlag

### Fix 1 — Correlation-ID an PROCESS_EVENT (engine-agnostisch)

`SteerMessage.ProcessEvent` ist shared infrastructure und wird von **allen** Engines empfangen (Arthur, Eddie, Vogon, Slartibartfast, Marvin-Parent). Die Erweiterung um ein Feld, das den auslösenden User-Input / DELEGATE-Job referenziert, hebelt das Attribution-Problem überall gleichzeitig:

```java
record ProcessEvent(
        Instant at,
        @Nullable String idempotencyKey,
        String sourceProcessId,
        ProcessEventType type,
        @Nullable String humanSummary,
        @Nullable Map<String, Object> payload,
        @Nullable String inResponseTo  // ← neu: e.g. parent-turnId or
                                       //   user-input messageId
        ) implements SteerMessage { }
```

`inResponseTo` wird vom `ParentNotificationListener` (siehe `arthur-engine.md` §Inbox) gesetzt, wenn ein Worker einen terminal-status erreicht — und zwar auf den `messageId` des `USER_CHAT_INPUT` (oder DELEGATE-Job), der den Worker ursprünglich angestoßen hat.

Konsequenz für den Drain-Renderer in `ArthurEngine`:

> *Pending PROCESS_EVENTs*
> *• [eventId=e1] from delegated-9ced90 (status=blocked) — re: your turn @ 15:27:45 („Übersicht der modelle…")*
> *• [eventId=e2] marvin-d62f4b — STILL WORKING (gespawnt @ 15:29:26 für turn @ 15:29:13)*

Damit ist die Attribution im Kontext **explizit**. Das LLM muss nicht raten.

### Fix 2 — RELAY-Schema mit `eventRef` + deterministischem Prefix (Arthur **und** Eddie)

`ArthurActionSchema` **und** `EddieActionSchema` umbauen — Eddie hat dieselben freien `PARAM_SOURCE`/`PARAM_PREFIX`-Strings, plus `RELAY_INBOX` mit derselben Schwäche:

- `source: <process-name>` → **entfernt**
- `eventRef: <eventId>` → **neu, pflichtig für RELAY (Arthur + Eddie) und `RELAY_INBOX` (Eddie)** — verweist auf einen `eventId` aus dem aktuellen Drain
- `prefix: <string>` → **entfernt** (oder reduziert auf optionalen Frei-Kommentar VOR dem Block)
- Header des relayten Blocks wird von der Engine deterministisch aus `eventRef` gerendert: `**[Worker {processName} → {humanSummary-short}]**` o.ä.

Engine-seitige Validation in `ArthurEngine` (relevanter Drain-Spot bei Z. 2122 / 2157) und **analog in `EddieEngine`** (Drain-Spot Z. 2611):

1. `eventRef` muss zu einem PROCESS_EVENT gehören, der im aktuellen Drain-Snapshot enthalten war.
2. Event-Status muss terminal (`BLOCKED`/`DONE`) sein — kein RELAY auf Progress-Events.
3. Wenn ungültig → Tool-Call-Reject mit klarer Fehlerbeschreibung an das LLM (Force-retry oder andere Action wählen).

Damit ist Bug 1 strukturell tot — egal ob Deutsch/Mandarin, egal welches Thema. Das LLM hat keine Möglichkeit mehr, „Ford-Source mit Marvin-Wording" zu mischen.

## Beziehung zu Bug 2 (Status-Lüge)

Arthurs widersprüchliche Marvin-Status-Antwort („abgeschlossen" → „IDLE") ist ein verwandtes Muster: Arthur formuliert frei über deterministisches Tool-Output (`process_list`). Auch da gilt: wenn die Engine den Status-Block deterministisch rendert und in den Kontext injektiert, statt das LLM die Status-Strings selbst formulieren zu lassen, schrumpft die Angriffsfläche. Aufgenommen unten als Erweiterungspunkt.

## Erweiterungen — offene Punkte für diese Datei

Hier sammeln wir verwandte Hardening-Ideen, die das gleiche Muster („Engine traut LLM mit deterministischer Entscheidung") betreffen und in dieselbe PR-Familie passen:

- **Status-Grounding statt freier Statusformulierung.** Vor jedem Arthur-Turn, in dem ein `process_list`/`process_status`-Ergebnis frisch im Kontext liegt, eine deterministische Fact-Section in den Prompt injektieren (z.B. *„Worker laut DB: chat=BLOCKED, marvin-d62f4b=PAUSED, …"*). Validator-Pass (LightLlmService) erkennt, wenn das Response davon abweicht, und fordert Korrektur.
- **Drain-Gate nach DELEGATE.** Im selben Drain wie ein frisch emittiertes DELEGATE darf kein RELAY mit `eventRef != freshly spawned worker` passieren — oder es muss explizit begründet werden (separates Tool-Feld). Verhindert das hier beobachtete „spawnen + 5 s später vermeintliches Ergebnis".
- **PROCESS_EVENT-Aging im Drain-Render.** Events, die älter als der aktuelle User-Turn sind, mit deutlicher Markierung (`STALE — answered prior turn`) zeigen. Funktioniert sprach-/topic-agnostisch.
- **Arthur: `<active_workers>`-Block analog zu Eddies `<delegated_workers>` — umgesetzt 2026-06-14.** `ArthurEngine.composeActiveWorkersBlock` + `renderActiveWorkersBlock` (pure-function, testbar). Datenquelle: `thinkProcessService.findByParentProcessId(arthurId)`. Format: Markdown-Liste mit `name (engine, status=…, last activity Xm ago)`, CLOSED-Worker ausgeblendet, Limit 8 Einträge, sortiert nach `updatedAt` desc. Injektion zwischen Memory-Block und TodoList-Block in `buildPromptMessages`. Wenn Arthur keine offenen Kinder hat → Block-null und nichts gerendert.
- **Ford: Multi-Turn mit Inbox-Drain — umgesetzt 2026-06-14.** `Ford.runTurn(process, ctx)` jetzt overridden (statt Default-Pro-Message-Drain), drained Pending komplett und ruft `runTurnFor(process, ctx, List<SteerMessage>)` pro Drain. UserChatInputs landen wie gehabt im chat_log, Nicht-UCI-Items (ProcessEvent, ToolResult, ExternalCommand) werden nach der History als User-Role-Messages mit XML-Markern angehängt (`<process-event ... eventId="…" respondingToTurnAt="…">…</process-event>`) — Fords eigene `renderForLlm`-Methode trägt die Fix-1-Attribute. Ford bleibt action-frei (kein RELAY-Schema, freier Text-Output) — was sich ändert ist nur Fords Sichtfeld, nicht die Output-Grammatik. Damit profitiert Ford auch von Fix 1 strukturell.
- **(weitere Punkte hier ergänzen, wenn neue Sessions zusätzliche Failure-Modes zeigen)**

## Eddie-Symmetrie

`EddieActionSchema.java` (Z. 69-70, 158-178) hat die identische Schwäche:

```
TYPE_RELAY        = "RELAY";          // Arthur reply via voice
TYPE_RELAY_INBOX  = "RELAY_INBOX";    // Arthur reply als Inbox-Item
PARAM_SOURCE      = "source";          // process name, freie LLM-Wahl
PARAM_PREFIX      = "prefix";          // freier String
```

Beide Eddie-RELAY-Varianten teilen die Konsistenz-Lücke zwischen `source` und freiem Text. Fix 2 wird also symmetrisch auf Eddie angewandt — gleicher Cut: `source` raus, `eventRef` rein, Header deterministisch.

Eddie hat zusätzlich `RELAY_INBOX`-spezifische Felder (`itemTitle`, `spokenAnnouncement`); die bleiben unangetastet, betreffen Inbox-Item-Metadaten, nicht die Attribution.

## Referenzen

- Session-Analyse: `analysis/sess_74370018/` (chat_messages, llm_traces, engine_messages_sender/target, think_processes)
- Spec: `specification/public/arthur-engine.md`; Eddie-Doku siehe `instructions/eddie-engine.md`
- Code:
  - `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/arthur/ArthurActionSchema.java`
  - `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/arthur/ArthurEngine.java` (Drain um Z. 2122)
  - `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/eddie/EddieActionSchema.java`
  - `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/eddie/EddieEngine.java` (Drain um Z. 2611)
  - `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/thinkengine/SteerMessage.java` (ProcessEvent-Record Z. 118)
  - `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/thinkengine/ProcessEventEmitter.java` (Setter für `inResponseTo`)
