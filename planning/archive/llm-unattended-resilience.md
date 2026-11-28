# LLM-Ausfall und unbeaufsichtigte Läufe — Deadline, Isolation, Breaker (F6)

> Stand 2026-11-18. Teil A ist umgesetzt, Teil C ist Planung (Entscheidung nach der zweiten Messrunde).
> Herkunft: Loadtest-Befund B3 (`readme/loadtest/findings.md`), Maßnahme F6 in `planning/archive/scheduler-wakeup.md`.
> Betroffene Spec: `specification/public/llm-resource-management.md`, `specification/public/scheduler.md` §4.

## 1. Befund

Fällt das LLM-Backend aus oder antwortet es überlastet (`too_many_concurrent` von Iris), wiederholt
`ResilientChatModel` jeden Aufruf bis zu 5-mal mit 5/10/20/40 s Pause (`RetryPolicy.DEFAULT`). Der Aufruf
**schläft im aufrufenden Thread** (`Thread.sleep` in `sleepBeforeRetry`). Im Loadtest hingen so 100–400 Threads
in der Pause; der Heartbeat blieb 4–15 Minuten aus.

Seit F1/F2 hält das keinen Scheduler- und keinen Liveness-Thread mehr. Es füllt aber weiter den
**Fire-Executor** (`UrsaFireExecutor`), der pro Pod von allen Mandanten geteilt wird. Ist er voll, werden
neue Läufe als `rejected` verworfen.

Was schon da ist und was fehlt:

| Baustein | Stand |
|---|---|
| Streaming-Pfad | hält **keinen** Thread (Pause über gemeinsamen Scheduler in `ResilientStreamingChatModel`) |
| Gesamtbudget `AiChatOptions.syncCallDeadline` | vorhanden, von `LightLlmServiceImpl` und `FimCompletionService` gesetzt; **Engines setzen es nicht** (`null` = unbegrenzt) |
| Isolation zwischen Mandanten | fehlt: ein hängender Endpunkt kann den geteilten Fire-Executor belegen |
| Circuit-Breaker | fehlt |

## 2. Randbedingung der Cloud

Es gibt **einen** eigenen Provider, das Gateway `iris`, und dazu **BYOM** (Mandanten bringen eigene,
externe Endpunkte mit, die wir nicht kontrollieren). Daraus folgt:

- Ein Fallback auf einen anderen Anbieter existiert für Iris nicht. Ein Breaker bringt dort kein
  „Chain springt weiter", nur schnelles Scheitern statt langem Warten.
- Bei BYOM ist das Risiko **Noisy Neighbor**: Der Endpunkt eines Mandanten hängt, und seine Läufe
  belegen Threads, die allen anderen Mandanten fehlen.
- Ein BYOM-Endpunkt kann **langsam statt fehlerhaft** sein. Er scheitert nie, belegt aber jeden Thread bis
  zum HTTP-Timeout. Ein Breaker, der Fehler zählt, sieht das nicht.

## 3. Teil A — Deadline für unbeaufsichtigte Läufe (umgesetzt)

`EngineChatFactory.applyDefaults` setzt `syncCallDeadline`, wenn der Aufrufer es nicht gesetzt hat **und** der
Prozess unbeaufsichtigt gestartet wurde (`TriggerOrigin.kind` ∈ `SCHEDULER`, `EVENT`, `WORKFLOW`, `HOOK`). Interaktive
Prozesse (`USER`, `TOOL`, kein Origin) bleiben unbegrenzt: dort wartet ein Mensch, und die Meldung über die
Wiederholung wird ihm angezeigt.

- **Property:** `vance.llm.unattended-deadline`, Default `PT60S`. `PT0S` schaltet es ab.
- **Warum 60 s und nicht 90 s:** Ein Retry startet nur, wenn das Restbudget **größer als die nächste Pause** ist (5/10/20/40 s). Für den 5. Versuch braucht es mehr als 75 s; mit 90 s lief ein schnell scheiternder Fake-Endpunkt (503) alle 5 Versuche und rund 82 s (gemessen 2026-11-18). Mit 60 s endet er nach dem 4. Versuch bei rund 35 s.
- **Gilt pro `chat()`-Aufruf**, nicht pro Prozess. Jeltz mit drei Versuchen kann bis zum Dreifachen brauchen.
  Begrenzt wird, wie lange wir *weiter versuchen*; eine laufende Anfrage endet erst mit ihrem HTTP-Timeout.
- **Grenze:** Nur der vom Trigger gestartete Prozess trägt den Origin. Von ihm gespawnte Worker haben keinen und
  bleiben unbegrenzt. Wird das relevant, muss der Origin an Kinder vererbt werden.

## 4. Teil B — asynchroner sync-Pfad (verworfen)

Den sync-Pfad (Jeltz, Marvin, Slartibartfast, Kompaktierung, `LightLlmService`) auf Callbacks umzubauen ist groß
und riskant. Mit A (Haltezeit begrenzt) und C (Isolation) ist der Gewinn gering. Nicht geplant.

## 5. Teil C — Isolation und Breaker pro Endpunkt (geplant)

Zwei Bausteine, in dieser Reihenfolge der Wichtigkeit. **Beide standardmäßig aus**, per Property schaltbar,
weil sie Verhalten für interaktive Chats ändern.

### C1 — Bulkhead: gleichzeitige unbeaufsichtigte Läufe pro Mandant/Endpunkt

Obergrenze, wie viele unbeaufsichtigte LLM-Aufrufe ein Mandant (bzw. ein Endpunkt) gleichzeitig halten darf.
Darüber hinaus wartet der Lauf nicht im Thread, sondern wird abgelehnt oder zurückgestellt. Das fängt den
langsamen BYOM-Endpunkt, den ein Fehlerzähler nicht sieht.

- Gezählt wird am Aufruf (`chat()`), nicht am Lauf; ein Lauf mit mehreren Aufrufen hält je Aufruf einen Platz.
- Schlüssel: Mandant + Endpunkt (Instanz, `baseUrl`). Zugangsdaten sind pro Mandant, ein Ausfall bei einem
  darf keinen anderen sperren.
- Metrik `vance.llm.bulkhead.rejected` (Tag `provider`, **kein** Tenant — Kardinalität).
- Offene Frage: ablehnen (Lauf scheitert sichtbar) oder kurz warten? Ablehnen ist einfacher und hält Threads frei.

### C2 — Circuit-Breaker pro Endpunkt

Decorator `CircuitBreakingChatModel` plus Streaming-Zwilling, pro Chain-Eintrag in `StandardAiChat.wrapSync` /
`wrapStreaming` zwischen Logging und Retry.

- Zustände CLOSED → OPEN (nach N aufeinanderfolgenden Fehlern, z. B. 5) → HALF_OPEN (nach Abkühlzeit, z. B. 30 s,
  ein Probeaufruf) → CLOSED.
- **Zählt nur 5xx, Timeouts und Verbindungsfehler. 429, `quota` und `rate limit` zählen nicht.** Das ist das
  Limit des Aufrufers selbst; zählte es mit, würde das Limit eines Mandanten bei Iris den Breaker öffnen und
  andere mitsperren. Dort bleibt Retry mit Backoff richtig. Die Klassifikation muss deshalb **enger** sein als
  `RetryPolicy.shouldRetry`.
- Offener Breaker wirft einen **nicht wiederholbaren** Fehler: keine Retry-Schleife, und eine Chain mit Fallback
  springt direkt weiter.
- Schlüssel wie bei C1. Metriken `vance.llm.circuit.state`, `vance.llm.circuit.rejected` (Tag `provider`).

### Tests (Plan)

- Bulkhead: Obergrenze greift, Platz wird auch bei Exception freigegeben, Mandanten sind getrennt.
- Breaker: Zustandsautomat mit steuerbarer Uhr, 429 öffnet nicht, offen heißt kein Retry, Chain-Advance.
- Wiring: Konfiguration aus bis aus, Defaults ändern nichts.

## 6. Entscheidung nach der zweiten Messrunde

Die Runde soll beide Fälle getrennt messen: **(a)** Iris fällt aus oder meldet Überlast, **(b)** ein simulierter
BYOM-Endpunkt antwortet sehr langsam, ohne zu scheitern. Daraus ergibt sich, ob C1, C2 oder beides gebaut wird und
mit welchen Grenzwerten. Bis dahin gilt: A ist an, C existiert nicht.
