# LLM-Stream-Idle-Timeout + Lane-Hard-Kill

> Status: **Draft 2026-06-16.** Backlog. Eigenständiges Item — nicht
> Teil des `process-spawn-rewrite`.
>
> Beobachtung beim Smoke-Test des `process-spawn-rewrite`-Commits:
> `deepseek-v4-pro` lieferte einen Tool-Call, die Continuation lief
> auf `deepseek-v4-flash`, der Stream hörte einfach auf zu liefern.
> Brain blieb 60 s+ stumm — aus Web-UI-Sicht "hängt das Brain".
> Restart hat es gefixt. Mit Gemini lief der gleiche Pfad sauber durch.

## Problem

Drei verwandte Lücken in der LLM-Streaming-Resilienz:

### 1. Kein Idle-Timeout im Streaming-Reader

`ResilientStreamingChatModel` retried + advanced korrekt bei Timeouts
und Errors. Aber: wenn der Provider die TCP-Verbindung offen hält und
einfach **aufhört, Token zu senden**, kommt nur der **globale
Request-Timeout** (Default 60 s aus `ModelCatalog`) — und der zählt ab
*Request-Start*, nicht ab *letztem Token*. Bei einem Modell, das
schon 50 s liefert, dann 10 s nichts → kommt mit unter-60-s-Heuristik
durch, wird aber als "fertig" interpretiert oder bleibt im Reader.

Was fehlt: **Idle-Timeout** = Sekunden seit letztem Token-Chunk. Üblich
3–10 s. Wenn der Stream das überschreitet → `onError` mit
`StreamStalledException` triggern → `ResilientStreamingChatModel`-Retry
greift, oder advance zum Fallback.

### 2. Mid-Stream-Errors retryen nicht

Aktuell (`ResilientStreamingChatModel.java:154-160`):
```java
if (emitted) {
    log.warn("... mid-stream error after first partial — "
            + "propagating without retry: {}", errorSummary(error));
    caller.onError(error);
    return;
}
```

Das ist defensiv (kein Replay weil Caller schon Partials gesehen hat),
aber bei einem **Stream-Stall** vor dem ersten Tool-Call (also bevor
Arthur den Token überhaupt nutzen konnte) wäre ein Retry sicher. Die
Heuristik "schon emitted = kein Retry" ist zu grob — Differenzierung
nötig zwischen "Partials raus an UI" und "Partials nur intern
gesammelt".

### 3. Lane hat keinen Hard-Kill

`LaneScheduler` führt pro Process eine `Callable<T>` synchron aus. Wenn
diese Task im HTTP-Read blockiert (Stream-Stall ohne Timeout), bleibt
die Lane *belegt* — `engineService.stop(process)` markiert den
Process-Status, kann aber den laufenden Lane-Task **nicht
unterbrechen**. Folge: weiterer User-Input, der via WS reinkommt, queued
sich auf eine tote Lane.

Was fehlt: ein Hard-Kill-Pfad für Lane-Tasks. Optionen:
- `Future.cancel(true)` auf den Lane-Task — funktioniert nur wenn der
  blockierende Code Interrupts respektiert. Bei jdk-`HttpClient.send`
  wahrscheinlich ja, bei manchen langchain4j-Adaptern unklar.
- `Thread.interrupt()` plus `closeQuietly` auf den unterliegenden
  HTTP-Stream.
- Watchdog-Thread pro Lane, der nach N Sekunden Idle den Task abbricht.

## Beobachtete Symptomatik (aus 2026-06-16)

Log-Ausschnitt:
```
17:27:08  deepseek-v4-pro   → request gestartet
17:27:16  deepseek-v4-pro   → TimeoutException (8s) → "non-retriable → advance"
17:27:24  Arthur            → process_create tool-call (vom Fallback formuliert)
17:27:25  deepseek-v4-flash → Continuation-Request gestartet
17:27:25+ … Funkstille im Log, Lane blockiert
```

deepseek-v4-flash hat den Continuation-Request angenommen aber nicht
beendet. Default 60 s Request-Timeout hätte greifen sollen — wurde im
Log nicht sichtbar (entweder griff er und blieb still, oder der Stream
hörte mid-stream auf und der `emitted=true`-Pfad in §2 trat zu).

User-Workaround: Brain restart. LLM-Provider-Switch (Gemini) löste das
gleiche Prompt-Szenario sauber.

## Lösungsskizze (drei Iterationen)

### Iteration A — Streaming-Idle-Timeout (klein, hoher Wert)

- `ResilientStreamingChatModel`-Decorator bekommt einen
  `Duration idleTimeout` (Default 8 s, konfigurierbar via `ai.stream.idleTimeoutSec`).
- Wrap des `caller` mit einem Tracker, der bei jedem `onPartialResponse`
  einen Timer-Reset macht.
- Bei Idle-Überschreitung: `caller.onError(new StreamStalledException(...))`
  + Stream-Connection schließen.
- Reuse der bestehenden Retry-Logik via `RetryPolicy.shouldRetry` —
  `StreamStalledException` als retriable klassifizieren.

**Aufwand:** halber Tag inkl. Tests. **Risk:** niedrig.

### Iteration B — Mid-Stream-Retry-Differentiation (mittel)

- Unterscheidung "Partials wurden an UI gestreamt" vs. "Partials nur
  intern". Das ist ein Architektur-Touch — derzeit gibt
  `onPartialResponse` direkt durch.
- Pufferung des Streams bis `onComplete` ODER ein Tool-Call-Boundary
  erreicht ist. Erst dann commit an UI.
- Wenn der Stream vorher stirbt → safe retry.

**Aufwand:** 1-2 Tage. **Risk:** medium — UI-Latency steigt minimal,
braucht Test-Coverage.

**Alternative (geringer):** wenn `emitted=true` aber `Caller` ist ein
Tool-Routing-Internal (nicht User-WS), retry trotzdem erlauben — über
ein Flag im `StreamingChatResponseHandler`-Wrapper.

### Iteration C — Lane-Hard-Kill (eigenständig)

- `LaneScheduler.submit(...)` gibt `CompletableFuture<T>` zurück; Wrapper
  in `LaneTask` mit `cancel(true)`-Pfad.
- Watchdog pro Lane: nach `N s` Idle (kein Process-Lifecycle-Event,
  keine LLM-Aktivität) → `Future.cancel(true)` + `Thread.interrupt()`
  auf den Worker-Thread.
- `engineService.stop(process)` triggert zusätzlich `cancel(true)` auf
  den aktuellen Lane-Task.

**Aufwand:** 1 Tag. **Risk:** medium — Interrupt-Verhalten je
LLM-Adapter unterschiedlich; einige langchain4j-Adapter respektieren
Interrupts nicht sauber.

## Reihenfolge

Iteration A zuerst — höchster Hebel, niedrigster Aufwand. Danach C
(Cancel-Pfad), zuletzt B (UI-Stream-Pufferung) wenn überhaupt nötig.

## Akzeptanzkriterien

- Wenn ein LLM-Stream nach N Sekunden ohne neue Token stehen bleibt:
  - Log zeigt `StreamStalledException` + retry/advance.
  - Lane wird nicht länger blockiert als `idleTimeout + maxRetries × backoff`.
  - User sieht in UI: entweder ein Resultat (Fallback-Modell), oder
    eine Fehler-Notification ("Modell-Stream stalled — switched to X").
- Wenn alle Chain-Entries exhausted sind: `caller.onError` mit klarem
  Reason → Process-Status FAILED, kein Lane-Lockup.
- Manueller "Stop"-Button im Foot / Web-UI bricht die Lane in
  &lt; 3 s ab, auch bei laufendem LLM-Call.

## Out-of-Scope

- Token-Streaming-Backpressure (separates Performance-Thema).
- Provider-spezifische Reconnect-Logik (z. B. OpenAI Stream-Resume).
- Sticky-Affinity beim Fallback (heute jeder Fallback ist ein
  fresh-call — OK so).
