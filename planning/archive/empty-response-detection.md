# Empty-Response-Detection — Megadodo + Fook-Eskalation

> **Status: umgesetzt am 2026-09-14.** Plan für die Erkennung von
> Phantom-Tool-Calls („empty response") und ihrer Meldung. Entscheidungsstand
> vom 2026-09-14 mit dem User abgestimmt. Umsetzung: `EmptyResponseDiagnosticSink`
> (Fire-once-Guard in `AiModelService.createChat`) + `EmptyResponseDiagnosticService`
> (Kandidaten-Diff, Origin, Gate, Evidence) + zwei `llm.diagnostic`-Emitter in
> `MegadodoService`; Specs: megadodo-system.md §3.2, fook-service.md §8.1,
> server-tools.md §13.2. Tests: `EmptyResponseDiagnosticServiceTest` (15),
> je 3 neue in `ResilientChatModelTest` / `ResilientStreamingChatModelTest`.
> Eine Abweichung vom Plan: kein `MegadodoRefType.MODEL` nötig — der Phantom-Fall
> referenziert das TOOL (`refId` = erster Kandidat), der generische das PROCESS.

## 1. Wurzelbefund (Warum das ein eigenes Thema ist)

Gemessene Kette (Wire-Beweis via Recording-Proxy, s. `scripts/wire-proxy.md`):

1. Der Prompt nennt ein Tool, das im aktuellen `tools`-Array des
   Requests **nicht** angeboten wird (deferred/demoted, has_tool-Gate
   fehlt, oder User nennt es explizit).
2. Das Modell emittiert trotzdem einen Tool-Call mit dem Namen.
3. **vLLM verwirft den Call still**: nur `reasoning_content` kommt
   durch, dann `finish_reason: stop` — kein Fehler, kein Content.
   Auf Vance-Seite arrivierte das als „empty response"; die
   Retry-Kette brannte deterministisch (das Modell wiederholt den
   invaliden Call).
4. Fixes (Activate-First, `has_tool`-Gating, repos/vance `26af6ebeb`)
   dämmen das Verhalten ein — aber jeder neue Prompt/Recipe kann das
   Muster wieder einführen. Der Server-Bug (vLLM Silent-Drop) bleibt
   offen und verwandelt jeden Rückfall in ein schwer diagnostizierbares
   „Modell antwortet nicht".

**Grundsatz des Users**: Ein falscher Tool-Call (Tool, das es im
aktuellen Set nicht gibt) ist **immer ein Fehler, der zu fixen ist** —
Prompt-Bug (Regelfall) oder expliziter User-Wunsch (Sonderfall). Beides
muss sichtbar werden, ohne bei chronischen Fällen zu spammen.

## 2. Entscheidungen (mit User geklärt)

| Punkt | Entscheidung |
|---|---|
| Trigger-Enge | Feuern **nur** wenn das Kandidaten-Diff nicht-leer ist (Signal statt Rauschen) — **aber**: generisches Empty (Diff leer) bekommt **auch** eine Megadodo-Nachricht (s. §4) |
| Megadodo-Severity | **WARN** |
| Ticket-Inhalt | Läuft über die **bestehende Fook-Governance** (Tenant-Admin-Settings, `fook-upstream.yaml`: never/automatic/manual + Anonymisierungs-Pipeline) — kein neuer Mechanismus |
| Non-Streaming-Replay | **Erstmal nicht** — als Phase 2 vermerkt (§7) |
| Re-Arm-Fenster | 14 Tage, als Setting konfigurierbar |
| Agrajag | Bewusst **nicht** (falsche Domäne: Agrajag prodiert fehlgeschlagene Tools; hier erreicht kein Dispatch das System) |

## 3. Detection-Layer (Resilient-Schicht)

**Ort**: `ResilientStreamingChatModel.handleEmptyComplete` (+ das
Non-Streaming-Pendant `ResilientChatModel`) — die eine
modell-agnostische Stelle unter allen Engines. Dort liegt der komplette
`ChatRequest` vor: alle Messages **und** das `tools`-Array.

**Signatur** (bereits heute unterscheidbar):
- leer: kein Text, kein Tool-Call (`isEmpty()` existiert)
- `finish != LENGTH` — die Output-Cap-Wand ist schon separiert und
  wird **nicht** gemeldet (deterministisch, kein Fehler)

**Anreicherung — Kandidaten-Diff** (mechanisch, ohne Zusatz-LLM-Call):
- Vokabular: globales Tool-Inventar (Dispatcher/ToolSources)
- Kandidat = Inventar-Name, der im Konversationstext des Requests
  vorkommt (Backticks, Prosa, Tool-Schema-Erwähnungen), aber **nicht**
  im `tools`-Array des Requests steht
- **Herkunft** wird mitgeführt: Name im System-Prompt/Recipe-Block →
  Prompt-Bug (has_tool-Gate fehlt); Name in der User-Message →
  User-Wunsch (Surface sollte aktivieren oder ablehnen). Unterschiedliche
  Fix-Richtungen, gleiche Meldungswürdigkeit.

**Fire-Once pro Retry-Kette**: das Event feuert, wenn die Kette
aufgibt (Chain-Advance / finales Scheitern), nicht pro Attempt —
sonst vervielfacht sich jedes Ereignis ×3 (`EMPTY_MAX_ATTEMPTS`).

**Kontext-Injektion**: Der Resilient-Layer kennt heute kein
Tenant/Project/Process. Das bestehende Muster ist die Injektion über
den Chat-Factory-Pfad (`userNotifier` als `Consumer<String>` fließt
bereits via `AiChatOptions` hinein). Analog: ein schmaler
**`EmptyResponseDiagnosticSink`** wird über `AiChatOptions` beim
Bau des Chats übergeben — `EngineChatFactory` kennt dort
Tenant/Project/Process. Der Resilient-Layer selbst bleibt frei von
Persistenz-Abhängigkeiten (kein direkter Megadodo/Fook-Import).

## 4. Megadodo — immer, zwei Event-Typen

Philosophie von Megadodo: *„One specialised method per event type,
called directly at the place where the thing happens — the call site
is the decision."* Zwei neue Methoden:

| Methode | Wann | Severity | Inhalt |
|---|---|---|---|
| `phantomToolCallSuspected(tenant, project, modelAlias, candidates, origin, traceRef)` | Diff nicht-leer, Kette aufgebraucht | WARN | Modell, Kandidaten-Tool-Namen, Herkunft (prompt/user), Fix-Hinweis (has_tool-Gate / Activate-First), Trace-Referenz |
| `emptyModelResponse(tenant, project, modelAlias, attempts)` | Diff **leer**, Kette aufgebraucht | WARN | Modell, „no tool named in conversation missing from the offered set — unknown cause", Retry-Zähler, Trace-Referenz |

Der zweite Event-Typ deckt den User-Wunsch ab: auch Empty-Responses
**ohne** Tool-Bezug (andere Ursachen: Provider-Glitch, Modell-Aussetzer)
landen im Projekt-Feed — der Owner sieht die Anomalie, auch wenn die
Ursache diesmal nicht mechanisch rekonstruierbar ist. `(Severity für
den generischen Fall: wie Phantom WARN — die Retry-Kette ist
aufgebraucht, das ist per Definition anormal; Alternative INFO wäre
vertretbar, falls sich Noise zeigt.)`

## 5. Fook-Eskalation — einmal pro Signatur, mechanisch gegtet

Nur für den **Phantom-Fall** (Diff nicht-leer); generisches Empty
bleibt bei Megadodo (keine Agent-Aktivierung ohne actionable Namen).

- **Signatur** = Hash(modelAlias + sortierte Kandidaten-Liste)
- **Gate VOR `FookService.submit()`** (mechanisch, nicht in der
  Triage — Fooks `duplicateOf` entscheidet erst nach der
  Agent-Aktivierung):
  - Setting-Row `phantomToolCallReported.<sig>` (Tenant-Scope) mit
    Zeitstempel
  - nicht vorhanden → `submit()` (Reporter SYSTEM, Evidenz: Modell,
    Kandidaten, Herkunft, Tools-Array-Auszug, Megadodo-Referenz,
    Trace-Referenz) + Zeitstempel schreiben
  - vorhanden und < 14 Tage → Skip (Megadodo dokumentiert jeden Fall
    trotzdem)
  - Fenster abgelaufen → erneutes Submit — chronische Fälle pingen
    periodisch nach, ohne Agent-Spam
- **Re-Arm-Fenster**: Setting `ai.diagnostic.phantomToolCall.reArmDays`
  (Default 14), Tenant-Admin-konfigurierbar
- **Inhalt/Governance**: fließt vollständig durch die bestehende
  Fook-Steuerung (Tenant-Admin: Upstream never/automatic/manual,
  Anonymisierungs-Pipeline bei externem Transfer) — das lokale
  `_vance`-Ticket darf volle Evidenz tragen

## 6. Agrajag — bewusst nicht

Agrajag prodiert **fehlgeschlagene Tools** (Error-Patterns,
Tool-Health, Cooldowns). Hier erreicht kein Tool-Dispatch das System:
kein Tool-Fehler, keine Health zu führen, nichts zu proberen. Die
Error-Pattern-Infrastruktur (`error-patterns.yaml`) passt ebenso nicht —
das ist ein Model-Call-Versagen. Kein Eingriff.

## 7. Phase 2 (vermerkt, nicht jetzt)

1. **Non-Streaming-Diagnose-Replay**: beim ersten Detektionserfolg
   einer Signatur denselben Request einmalig non-streaming wiederholen.
   *Falls* vLLM/LiteLLM im Non-Streaming-Pfad den invaliden Call
   durchreicht oder mit Fehler antwortet, bekommen wir den **echten**
   Tool-Namen statt der Kandidaten-Inferenz. Braucht vorab ein
   Experiment am Gateway (Verhalten unbekannt).
2. **Token-Delta als Evidenz**: `usage.completionTokens` minus
   sichtbarem Reasoning/Content ≈ verworfener Inhalt — stärkt das
   Silent-Drop-Signal, sofern der Provider Usage im Stream liefert.
   Wire-Probe: `scripts/wire-proxy.md` (Analyze-Schritt 4).

## 8. Umsetzungsschritte

1. **Megadodo**: zwei Event-Methoden in `MegadodoService` (+ ggf. ein
   `refType.MODEL`), Javadoc im Stil der bestehenden Methoden
2. **Diagnostic-Sink**: schmales Interface im `ai`-Package
   (`EmptyResponseDiagnosticSink`), Injektion via `AiChatOptions` aus
   `EngineChatFactory` (Tenant/Project/Process dort bekannt); Callback
   feuert einmal pro Kette
3. **Kandidaten-Diff-Helper**: rein, testbar — Inventar-Namen gegen
   Request-Text + `tools`-Array; Herkunfts-Klassifikation
   (System-Prompt vs. User-Message)
4. **Fook-Gate**: Setting-basiertes Dedup + Re-Arm, Aufruf nur im
   Phantom-Fall; Fook-Submit mit Evidenz-Text (Reporter SYSTEM)
5. **Spec-Sync**: `megadodo-system.md` (zwei neue Event-Typen ins
   Inventar), `fook-service.md` (Submission-Quelle „diagnostic"),
   `server-tools.md` §13 (Querverweis auf die Detection)
6. **Tests**: Unit für Diff-Helper (Prompt-Fall, User-Fall, leer),
   Gate (Dedup, Re-Arm-Ablauf), Sink (Fire-once pro Kette) —
   Scripted-ChatModel-Pattern wie `FramingPhaseTest` für den
   Resilient-Level-Test

## 9. Offene Kleinpunkte (bei Umsetzung klären)

- Severity des generischen Empty-Events (Vorschlag WARN, s. §4)
- Setting-Key-Namensraum: `ai.diagnostic.*` vs. `fook.*` (Gate gehört
  der Diagnose, nicht Fook — Vorschlag `ai.diagnostic.*`)
- Inventar-Vokabular für den Text-Scan: nur primäre Tools oder auch
  deferred Backends? (Vorschlag: primäre — der Prompt nennt primäre)
