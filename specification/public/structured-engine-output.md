# Vancetope — Structured Engine Output

> Wie eine konversationelle Think-Engine einen Turn **beendet** und daraus ihren Post-Turn-Status (`BLOCKED` vs. `IDLE`) ableitet. Zwei Mechanismen sind heute produktiv: **strukturierte Action** (Arthur, Eddie) und **Natural-Stop** (Ford). Beide sind sprach-agnostisch — der Turn-End und das „warte ich auf den User?"-Signal werden **strukturell** bestimmt, nicht aus Freitext geraten.
>
> Siehe auch: [arthur-engine](arthur-engine.md) | [ford-engine](ford-engine.md) | [think-engines](think-engines.md) | [recipes](recipes.md)

---

## 1. Das Problem, das gelöst wird

Ein LLM hat pro Turn zwei Output-Kanäle: Freitext und Tool-Calls. Eine Engine, die daraus einen Chat-Turn baut, braucht zwei Entscheidungen **verlässlich**:

1. **Ist der Turn zu Ende** oder soll das Modell weiterarbeiten (nächstes Tool)?
2. **Wartet die Engine danach auf User-Input** (`BLOCKED`) oder läuft sie autonom weiter (`IDLE`, Auto-Wakeup auf die nächste Pending-Message)?

Historisch wurde (1) über eine **Intent-without-Action-Regex-Heuristik** geraten (Freitext gegen Pattern wie „I'll do X" / „Ich werde X tun") und (2) über ähnliche Textmuster. Das war sprach-biased (nur EN/DE erkannt), produzierte False-Positives auf User-Nachfragen und trieb manche Provider (Gemini) in Leerantworten. Beide Mechanismen unten ersetzen das durch ein **strukturelles** Signal.

## 2. Mechanismus A — Strukturierte Action (Arthur, Eddie)

Arthur und Eddie erben von `StructuredActionEngine`. Jeder Turn endet mit **genau einem** Call des engine-eigenen Action-Tools — `arthur_action` bzw. `eddie_action` — das ein typisiertes Objekt trägt:

- `type` — die gewählte Aktion (`ANSWER`, `DELEGATE`, `ASK_USER`, `RELAY`, …).
- `reason` — kurze Begründung (für Logs/Trace).
- `message` — der User-facing Text (bei antwortenden Aktionen).
- Das gewählte `type` bestimmt den Post-Turn-Status (z.B. `ANSWER`/`ASK_USER` → `BLOCKED`, weiterarbeitende Aktionen → weiter im Loop).

Der Action-Loop, der Judge (verlängert bei Bedarf ohne feste Obergrenze), das Mid-Loop-ESC und das Wallclock-Net sind in [arthur-engine.md §3.4](arthur-engine.md) beschrieben; der geteilte Kern liegt in `StructuredActionEngine`.

**Warum ein Tool-Call statt Freitext?** Der `type`/`awaiting`-Diskriminator kommt explizit vom Modell und ist typisiert — kein Raten aus Prosa, sprach-unabhängig. Ein Turn ohne Action-Call ist ein Vertragsbruch und wird mit einer sprach-agnostischen Korrektur (max. `actionLoopCorrections` Runden) nachgefordert.

## 3. Mechanismus B — Natural-Stop (Ford)

Ford implementiert `ThinkEngine` direkt (kein `*_action`-Tool). Ford beendet einen Turn durch **Natural-Stop**, wie Frankie / der Claude-Code-Agent-Loop:

- Solange das Modell Tool-Calls emittiert, führt der Loop sie aus und iteriert weiter.
- Die **erste** Assistant-Message **ohne** Tool-Call ist das Turn-Ende — dieser Text **ist** die Reply. Es gibt kein Pflicht-Terminal-Tool.
- Nach einer Antwort geht Ford in beiden Rollen auf `IDLE` (Worker: der Parent kann erneut steuern; Primary: bereit für die nächste User-Message). `BLOCKED` ist dem Hindernis vorbehalten (Chat-Safety-Stop) — Orchestratoren lesen es als Frage.

Es gibt kein routinemäßiges Runden-Limit. Ein Mid-Loop-ESC/`/pause` bricht ohne Antwort ab; die Safety-Nets messen Feststecken statt Volumen (Idle-Stuck, leere Antwort, LLM-Fehler, Wallclock pro Turn, opt-in `maxIterations`) und enden immer mit einem Stop-Text — als Worker terminal `incomplete`, als Primary fortsetzbar `blocked`. Details in [ford-engine.md §4/§4a](ford-engine.md) und `planning/archive/ford-natural-stop.md`.

## 4. Warum zwei Mechanismen

- Arthur/Eddie sind **konversationelle Orchestratoren** mit einem festen Vokabular an Aktionen (antworten, delegieren, nachfragen, relayen). Der typisierte `*_action`-Diskriminator bildet dieses Vokabular direkt ab und steuert Delegation/Lifecycle strukturiert.
- Ford ist ein **Reflex-Worker**: er arbeitet mit Tools und ist fertig, wenn er nichts mehr zu tun hat. Ein Pflicht-Terminal-Tool wäre unnatürlicher Overhead; Natural-Stop ist der schlichtere, robustere Kontrakt. Das per-Rolle abgeleitete `awaiting` deckt seine Doppelrolle (Worker vs. Primary) ohne Extra-Signal ab.

## 5. Historie — der `respond`-Ansatz (retired)

Eine frühere Iteration führte ein Pflicht-Tool `respond(message, awaiting_user_input)` ein, das **jeder** chat-orientierte Turn (Arthur, Ford, Eddie) am Ende rufen musste. Dieser Ansatz ist **vollständig abgelöst**:

- Arthur/Eddie migrierten auf das typisierte `*_action`-Tool (Mechanismus A).
- Ford migrierte auf Natural-Stop (Mechanismus B).

Das `RespondTool` existiert als Klasse noch, wird aber von keiner Engine mehr genutzt. Der Vertrag „ein Turn muss mit `respond` enden" gilt **nicht mehr**.

## 6. Bezug zu anderen Specs

- [arthur-engine §3.4](arthur-engine.md) — Action-Loop, Judge, ESC, Wallclock (Mechanismus A, geteilt mit Eddie).
- [ford-engine](ford-engine.md) — Natural-Stop-Loop (Mechanismus B).
- [think-engines §2.1](think-engines.md) — `pause`-Kontrakt (Turn hält am nächsten sicheren Boundary; von allen Loops via Mid-Loop-Interrupt erfüllt).
- [recipes.md](recipes.md) — `maxIterations` als Per-Recipe-Budget/Safety-Net.
