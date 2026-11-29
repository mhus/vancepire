# Empty-Response-Detection — Implementierung

> Gebaut 2026-09-14. Specs:
> [`specification/public/server-tools.md` §13.2](../specification/public/server-tools.md),
> [`specification/public/megadodo-system.md` §3.2](../specification/public/megadodo-system.md),
> `specification/public/fook-service.md` §8.1.
> Design und Entscheidungen: `planning/archive/empty-response-detection.md`.
> Wire-Evidence-Strecke ergänzt 2026-10-06 (s. eigener Abschnitt).

Post-mortem-Diagnostik für Chat-Calls, deren Retry-Kette auf leeren
Antworten endet. Auslöser war ein reproduzierbarer Produktionsfehler am
vLLM-hostierten GLM-5.3: emittiert das Modell einen Tool-Call auf einen
Namen **außerhalb** des `tools`-Arrays, verwirft der Endpoint den Call
still — nur `reasoning_content` kommt durch, dann
`finish_reason: stop`. Vance sieht eine leere Antwort; der hallucinierte
Name arriviert **nie als Daten**. Die einzige Evidenz ist der Request
selbst: Konversationstext plus tatsächlich angebotenes `tools`-Array.
Activate-First (server-tools.md §13) fixt den bekanntesten Fall — diese
Detection fängt ein, was trotzdem durchgeht.

## Architektur auf einen Blick

```
EngineChatFactory.applyDefaults          setzt Default-Sink (Prozess-Kontext)
        │
AiModelService.createChat(ChatBehavior) wendet Fire-Once-Guard an
        │
ResilientStreamingChatModel             feuert am Give-up-Punkt
ResilientChatModel                      (beide, nie bei finish=LENGTH)
        │
EmptyResponseDiagnosticSink             Interface: request, modelLabel, attempts

— parallel, HTTP-Layer —

OpenAiProvider.buildModels                hängt den Recorder an jeden Client
        │
EmptyResponseEvidenceHttpClient         puffert SSE-Frames nur, solange
        │                                  der Stream leer aussieht
EmptyResponseEvidenceStore               hält Captures (bounded, 10 min)
        │
EmptyResponseDiagnosticService          drainRecent(modelLabel) hängt das
                                         Transcript an Ticket + WARN-Log
```

## Dateien

| Datei | Rolle |
|---|---|
| `vance-brain/.../ai/EmptyResponseDiagnosticSink.java` | Interface + `once()`-Guard (AtomicBoolean: erster Feuer gewinnt) + `fire()`-Null-Safe-Helper. Der Guard sitzt am **Kompositionspunkt**, nicht am Sink — deshalb fängt jede Schicht einer Chain denselben |
| `vance-brain/.../ai/EmptyResponseDiagnosticService.java` | Diagnose + Reporting: Token-Diff, Origin, Dedup-Gate, Evidence-Text. Injiziert `BuiltInToolSource` via **ObjectProvider** (s. Fallstricke) |
| `vance-brain/.../ai/AiChatOptions.java` | neues Feld `emptyResponseDiagnosticSink`, gefüllt von `EngineChatFactory` wie `userNotifier`/`llmTraceWriter` |
| `vance-brain/.../ai/EngineChatFactory.java` | Default-Sink im `applyDefaults`: Lambda mit `DiagnosticCall(tenant, project, session, process, engine)`. Caller-Sink gewinnt (Tests/bewusste Abschaltung) |
| `vance-brain/.../ai/AiModelService.java` | Fire-Once-Guard in `createChat(ChatBehavior, …)`: Nicht-`null`-Sink wird einmal gewrappt, dann an alle Entries **und** die Outer-Chain von `ChainedAiChat` gereicht |
| `vance-brain/.../ai/ResilientStreamingChatModel.java` | Feuer im Give-up-Zweig von `handleEmptyComplete`: letzter Chain-Entry, Budget erschöpft, `!atOutputCap` |
| `vance-brain/.../ai/ResilientChatModel.java` | Sync-Zwilling: Feuer am finalen `lastEmpty`-Delivery, `totalEmptyAttempts` über alle Entries akkumuliert, `!isAtOutputCap(lastEmpty)` |
| `vance-shared/.../megadodo/MegadodoService.java` | zwei Emitter `llm.diagnostic` (beide WARN): `phantomToolCallSuspected` (refType **TOOL**, refId = erster Kandidat, traceId = processId) und `emptyModelResponse` (refType PROCESS). Kein `MegadodoRefType.MODEL` nötig — der Phantomfall referenziert das Tool, nicht das Modell |
| `vance-brain/.../ai/EmptyResponseEvidenceHttpClient.java` | Wire-Recorder (nur OpenAI-Provider): HttpClient-Decorator hinter dem ToolCallContent-Client. Puffert SSE-Frames nur, solange der Stream **leer aussieht** (kein Content-Delta mit Text, kein `tool_calls`); beim ersten gesunden Frame wird der Puffer sofort freigegeben. Sync-Path analog (JSON-Check der Message). Nie bei Stream-Fehlern
| `vance-brain/.../ai/EmptyResponseEvidenceStore.java` | Bounded Singleton-Speicher (max 8 Captures, 10 min TTL): das Bindeglied zwischen HTTP-Layer (register) und Diagnose-Layer (`drainRecent(modelLabel)` — drain entfernt, jede Capture hängt an höchstens einem Report)
| `vance-brain/.../ai/EmptyResponseEvidence.java` | Record der Capture: Zeitstempel, STREAM/SYNC, baseUrl, Modell, HTTP-Status, redigierte Response-Header (`x-request-id` & Co sind genau, was ein Provider-Support-Ticket braucht), Frames verbatim, Truncated-Flag. `matchesModelLabel` matcht `instance:model`-Label auf den Modellnamen
| `vance-brain/.../ai/openai/ToolCallContentHttpClientBuilder.java` | optionale `evidenceRecording(EvidenceSpec)`-Leg; `build()` wickelt den Recorder außen um den Content-Stripper
| `vance-brain/.../ai/EmptyResponseDiagnosticService.java` | Erweiterung: `drainRecent` pro Report; Transcript geht ins Fook-Ticket (Phantom-Fall) **und** als WARN ins Brain-Log (auch Blank-Fall, der kein Ticket filed) |

Daneben meldet jede Schicht, die eine leere Antwort ersetzt, diese an die `DiscardedResponseSink` (`AiChatOptions.discardedResponseSink`). Das ist keine Diagnose, sondern Zählung: der Fortschritts-Zähler nimmt die verworfenen Tokens auf ([user-progress-channel](../specification/public/user-progress-channel.md)); das Usage-Ledger bucht ohnehin jeden Versuch.

## Kandidaten-Diff (der Kern)

Rein aus dem Request rekonstruiert, kein Zustand:

1. **Tokenisierung**: System-/User-/Ai-/ToolResult-Texte einmal
   lowercased durch `[a-z0-9_]+` — O(Text) für alle Namen statt
   O(317 Namen × Text).
2. **Vokabular**: Built-in-Inventar (`BuiltInToolSource.list()`, lazy
   gecacht), **minus** die im Request angebotenen Namen
   (`toolSpecifications()`).
3. **Kandidat** = Inventar-Name, dessen Token im Konversationstext
   vorkommt, obwohl er nicht angeboten wurde. Token-Grenzen verhindern
   Substring-Treffer (`doc_write_lines` macht `doc_write` **nicht**
   zum Kandidaten).
4. **Origin**: höchste Priorität gewinnt — `prompt` (Name in einer
   SystemMessage: Engine/Recipe lehrt ein Tool ohne `allowedToolsAdd`),
   sonst `user` (User fragt nach einem Tool außerhalb der Surface),
   sonst `context` (Historie).

Lowercase-Normalisierung ist bewusst: Nutzer schreiben Tool-Namen in
jeder Caps-Form, und ein Name ist ein Name — Großschreibung darf einen
Phantom-Kandidaten nicht verstecken. Der Substring-Schutz kommt aus den
Wortgrenzen, nicht aus der Schreibweise.

## Dedup-Gate (nur der Phantom-Fall)

Phantom-Calls sind deterministisch — derselbe Prompt, dasselbe Recipe,
dasselbe Modell reproduzieren sie jede Runde. Ohne Gate: ein Ticket pro
Turn. Das Gate ist ein Pair aus Tenant-Settings (`_tenant`-Layer):

| Key | Semantik |
|---|---|
| `ai.diagnostic.phantomToolCall.reArmDays` | Fenster in Tagen, Default **14**. `0` = jedes Vorkommen melden. Ungültige Werte: Warn-Log + Default — der Reporter fällt nie aus |
| `ai.diagnostic.phantomToolCall.reported.<sig>` | Marker mit Report-Zeitpunkt; `<sig>` = 22-Zeichen-Base64url(SHA-256) aus Modell-Label + sortierten Kandidaten |

**Mark-before-submit**: der Marker wird geschrieben, bevor
`fookService.submit` läuft. Eine Burst identischer Vorkommen, die die
Prüfung konkurrierend passiert, filed so maximal ein Ticket pro Fenster;
leidet der Submit, meldet das nächste Vorkommen nach dem Fenster erneut.
Ein unparsebarer Marker re-armt sofort — ein Ticket zu viel ist besser
als eins verloren. Reporter ist `SERVICE_ACCOUNT "ai-diagnostics"`
(erster Fall dieser Art, kein Inbox-Item — es gibt keinen menschlichen
Adressaten), Kontext via `TicketContext` (project/session/process/
engine, Recipe leer).

**Marker-Hygiene:** Das Schreiben eines Markers purgt gleichzeitig alle
*abgelaufenen* Marker des Tenants (Fenster verstrichen oder unparsebar) —
ein Marker außerhalb seines Fensters ist semantisch tot (das Gate re-armt
die Signatur ohnehin), also wird die Collection begrenzt statt pro
Modell×Kandidaten-Set ewig zu wachsen. Best effort: Ein Purge-Fehler
blockiert nie den Report.

## Bewusster Scope

- **LightLm-Calls feuern nicht.** `LightLlmServiceImpl` baut eigene
  leere `AiChatOptions` — kein Default-Sink. Gewollt: Light-Calls sind
  tool-lose Single-Shots; ohne `tools`-Array degeneriert der Diff
  (jeder im Text genannte Built-in-Name wäre ein Kandidat), und ein
  Prozess-/Engine-Kontext für die `DiagnosticCall` existiert dort
  teilweise gar nicht. Der Phantom-Fall braucht ein Tool-Angebot, das
  verweigert wurde.
- **`finish=LENGTH` feuert nie.** Leere Antwort am Output-Token-Cap ist
  eine deterministische Wand (Reasoning aß das Budget) — Retry beweist
  nichts, und als Evidenz taugt sie nicht. Die Chain-Advance bleibt
  davon unberührt: ein Fallback mit größerem Cap darf es weiter
  versuchen.
- **Megadodo bekommt jede Erscheinung** — der Feed ist das Zählwerk
  auch für den Blank-Fall (`emptyModelResponse`), der nie ein Ticket
  filed: keine Evidenz, kein Hebel.
- **Pack-Tools sind nicht im Inventar.** Kandidaten werden nur gegen
  Built-in-Server-Tools (`Tool`-Beans, Addons inklusive) gedifft — MCP-/REST-
  Packs leben client-seitig, ihre Namen stehen in keiner Server-Bean-
  Liste. Ein Phantom-Call auf einen Pack-Namen klassifiziert als Blank-Fall:
  zählbar, aber vom Diff nicht greifbar. Gleiches gilt für vollkommen
  halluzinierte Namen, die kein Tool matchen.

## Wire-Evidence: rohe SSE-Frames (2026-10-06)

Auslöser war ein Vorfall auf `deepseek-v4-pro-0813` via cortecs: ein
VALIDATION-CHECK-Re-Emit-Turn endete **dreimal deterministisch leer** —
`finish=STOP`, `outputTokenCount=1`, 1,1–1,7 s auf einem ~79k-Token-Prompt.
Der identische Request lief auf dem Fallback-Modell sauber durch, also war
der Prompt valide; die Ursache (Gateway-Tool-Args-Mangling, Cache-Stub,
Content-Filter — alle nur im rohen Strom sichtbar) blieb aber unsichtbar,
weil Vance nur die **aggregierte** leere `AiMessage` sieht. Der Recorder
schließt diese Evidenz-Lücke: er hält die Frames genau der Responses vor,
die leer ankamen.

- **Capture-Regel** spiegelt den Aggregator: kein Content-Delta mit Text,
  kein `tool_calls` ⇒ capture. Reasoning-only-Responses
  (`reasoning_content` ohne `content`) zählen als leer — so sieht sie der
  Caller auch. Eine bewusste Abweichung: rein whitespace Content gilt als
  „nicht leer“ (Unterscheidung bräuchte einen JSON-Parse pro Frame auf
  dem heißen Streaming-Pfad) — solch ein Fall reportet ohne Transcript.
- **Kosten-Nähe gegen null:** gesunde Responses flippen beim ersten
  Content-Frame ein Flag, geben den Puffer sofort frei und hinterlassen
  keine Capture. Buffer-Grenzen: 256 Frames / 64 KB gesamt, Einzel-Frame
  4 KB; darüber markiert `truncated` und es bleibt, was da ist.
- **Sync-Path** (LightLlm & Co.): Substring-Pre-Check, dann ein
  JSON-Parse des Body — nur Kandidaten zahlen den Parse. Bodies ohne
  `choices`-Array werden nie gecaptured.
- **Korrelation ohne Kante:** Recorder (tief im Provider gebaut) und Sink
  (Resilience-Layer) teilen kein Objekt; der Singleton-Store ist der
  Treffpunkt. `drainRecent(modelLabel)` entfernt — eine Capture hängt an
  höchstens einem Report, unreportede Captures laufen nach 10 min ab.
- **Scope: nur der OpenAI-Provider** (cortecs/OpenRouter/vLLM — dort spielt
  der Vorfall). Gemini hatte früher Empty-Completions; wenn sie wieder
  auftreten, lässt sich derselbe Store von dort mit füllen.
- **Restrisiko:** zwei gleichzeitige Leeren auf demselben Modell können
  vertauscht zuordnen — Zeitstempel und URL im Transcript machen das
  sichtbar; Session-Scoped-Korrelation durch den Provider-Stack wäre
  teurer als die seltene Mehrdeutigkeit.


## Fallstricke aus dem Bau

- **Bean-Zirkel.** Direkte Injektion von `BuiltInToolSource` steht im
  Kreis: tools → Engines → `EngineChatFactory` → Service → tools. Der
  Context-Smoke-Test (`VanceBrainContextSmokeTest`) deckte das auf.
  Lösung: `ObjectProvider<BuiltInToolSource>`, Auflösung erst beim
  ersten `diagnose()` — lange nach dem Boot. Der Test-Konstruktor
  wrappt die Direkt-Referenz in einen minimalen Provider-Adapter.
- **Geschachtelte Resilient-Layer.** Ein Chained-Setup hat die
  Resilient-Schicht zweimal (inner pro Entry, outer über Entries).
  Ohne Fire-Once-Guard am Kompositionspunkt würde eine leere Kette
  pro Entry feuern — N Events und bis zu N Tickets für einen Call.
- **`never throws`.** Der Service fängt alles: eine Diagnostik, die
  den Call zerbricht, über den sie berichtet, wäre schlimmer als gar
  keine. Megadodo-Ausfall wird geloggt, nicht weitergereicht.
- **langchain4j-Builder-Semantik** (Test-Bau): `messages(…)` und
  `toolSpecifications(…)` sind **Setter** — jeder Aufruf ersetzt. Fixtures
  sammeln Listen und setzen einmal.

## Tests

- `EmptyResponseDiagnosticServiceTest` (20): Diff (System/User/History),
  Origin-Priorität, Offered-Ausschluss, Substring-Grenzen,
  Caps-Normalisierung, Event-Selektion (Phantom vs. Blank),
  Megadodo-Crash-Resilienz, Gate (Erstzulassung, Fenster-Block,
  Re-Arm am Ablauf, Garbage-Marker, `0`-Fenster, invalider Dial,
  Marker-Purge), Signatur-Stabilität; Wire-Evidence: Captures im
  Ticket-Text, Fremd-Modell-Captures bleiben draußen, Blank-Fall
  drain't ohne Ticket.
- `ResilientChatModelTest` (+3): Fire-once über zwei Entries
  (`ollama:b x6`), kein Feuer am Cap, kein Feuer nach Recovery.
- `ResilientStreamingChatModelTest` (+3): Fire bei persistenter Leere (`primary x3`), kein Feuer bei `finish=LENGTH`, Fire-once über die Advance-Chain.
- `EmptyResponseEvidenceHttpClientTest` (12): Capture-Regel Stream (leer, reasoning-only, Content, Tool-Calls, null Daten-Events, Fehler), Sync (leer, Content, Tool-Calls, kein `choices`), Bounds (Frame-Cap ⇒ truncated), verbatim Forwarding aller Callbacks.
- `EmptyResponseEvidenceStoreTest` (5): Label-Match mit Instance-Präfix, Drain-entfernt, TTL-Ablauf, Entry-Bound (älteste zuerst raus), Fenster > Backoff-Ketten.

Phase 2 (im Plan vermerkt, bewusst nicht gebaut): Non-Streaming-Replay
des Requests als Beweis-Fallback und Token-Delta-Diagnose für
Teil-Ausgaben.
