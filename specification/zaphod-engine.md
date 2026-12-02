# Vancetope — Zaphod Think Engine

> **Zaphod** ist die **Multi-Head**-Engine: mehrere unabhängige Agenten („Köpfe") arbeiten an derselben Frage und Zaphod synthetisiert ihre Sichten zu einer Antwort. Während Marvin **vertikal** dekomponiert (Sub-Tasks tiefer) und Vogon **zeitlich** strukturiert (Phasen mit Gates), arbeitet Zaphod **horizontal**: parallele Perspektiven zur selben Sache. Zwei Köpfe, drei Gehirne, eine Antwort.
>
> Siehe auch: [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [ford-engine](ford-engine.md) | [marvin-engine](marvin-engine.md) | [vogon-engine](vogon-engine.md) | [recipes](recipes.md)

---

## 1. Rolle und Einordnung

Zaphod ist die fünfte Engine-Klasse neben Arthur, Ford, Marvin, Vogon. Sie füllt eine bislang freie Architektur-Achse: **Multi-Perspektive zur selben Frage**.

| Engine | Achse | Datenmodell |
|---|---|---|
| `arthur` | Reactive Chat, User-IO | Chat-History (linear) |
| `ford` | Generalist-Worker, eine Frage → eine Antwort | Chat-History (linear) |
| `vogon` | Zeitlich strukturiert, Phasen mit Gates | Strategy-State (statisch) |
| `marvin` | Vertikale Decomposition, Sub-Trees | Task-Tree (dynamisch) |
| **`zaphod`** | **Horizontale Multi-Sicht, parallele Köpfe** | **Flache Heads-Liste** |

**Use-Cases:**

- **Beratung mit mehreren Sichten**: „Soll ich Architektur A oder B wählen?" → Optimist / Skeptiker / Pragmatiker
- **Strukturiertes Review**: „Ist dieser Plan tragfähig?" → Befürworter / Kritiker / Risiko-Analyst
- **Multi-Modell-Diversität**: dieselbe Frage durch mehrere Provider/Modelle laufen lassen, dann Synthese
- **Self-Consistency** (V2 / Branch-and-Vote-Pattern): N parallele Versuche, Best-of-N

**Was Zaphod nicht ist:**

- Kein Tree-Builder — die Köpfe sind eine *flache* Liste, keine Hierarchie. (Marvin's Job)
- Keine Phasen — alle Köpfe arbeiten an demselben Schritt. (Vogon's Job)
- Kein direkter User-Chat — User sieht nur die Synthese, via Arthur. (Arthur's Job)

---

## 2. Patterns

Zaphod kennt aktuell **zwei** Pattern (synonym: „Modi"). Zwei weitere bleiben Open Points für später:

| Pattern | Mechanik | Rounds | Implementiert |
|---|---|---|---|
| **`council`** | Alle Köpfe bekommen einmal dieselbe Frage. Synthesizer-LLM-Call fasst zusammen: Konsens + Dissenz + Empfehlung. | 1 (single-shot) | ✓ |
| **`debate`** | 2-N Köpfe mit gegenläufigen Rollen. Round 0: initiale Position. Round 1..N-1: jeder Kopf sieht die Antworten der anderen aus der vorigen Round und reagiert. Zwischen den Rounds prüft ein LightLlm-Call, ob Konsens erreicht ist; sonst läuft die nächste Round, bis Konsens oder `maxRounds` greift. Synthesizer fasst die letzte Round zusammen. | N (1..maxRounds) | ✓ |
| `generator-critic` (später) | Generator produziert, Critic kritisiert, Generator iteriert. Bounded auf max-N-Runden oder „Critic akzeptiert". | N | — |
| `branch-and-vote` (später) | N Köpfe lösen unabhängig dieselbe Aufgabe (gleiche Persona, leicht andere Temperatur). Judge wählt die beste Lösung. | 1 + Judge | — |

V1-Annahmen (lockern später):

- **Sequenziell** statt parallel — die Köpfe werden einer nach dem anderen synchron getrieben (analog Vogon-Phasen / Marvin-Worker). Parallelität ist Performance-Optimierung, kein V1-Feature; sie ändert die Round-Semantik aber nicht.
- **Direkter Synthesizer-LLM-Call** — Zaphod ruft am Ende selbst das LLM auf (analog Marvin's PLAN/AGGREGATE), kein eigener Synthesizer-Sub-Process.
- **Consensus-Check via LightLlm**, nicht Self-Report — siehe §6. Köpfe enden ihre Antworten *ohne* Marker (kein `[KONSENS]`); ein separater Light-LLM-Aufruf (Recipe `zaphod-consensus`, `internal: true`) entscheidet pro Round.

---

## 3. Datenmodell

`ZaphodState` lebt auf `ThinkProcessDocument.engineParams.zaphodState` — analog zu Vogon's `strategyState`. Pro Process nur eine Handvoll Köpfe (typisch 2–5), daher embedded statt eigene Mongo-Collection.

```
ZaphodState {
  pattern             "council" | "debate"
  heads               List<ZaphodHead>
  currentHeadIndex    int                // 0..heads.size()-1, Cursor innerhalb der aktuellen Round
  currentRound        int                // 0-indexed; bei council immer 0
  maxRounds           int                // aus Recipe; council=1, debate default=3
  consensusReached    boolean            // gesetzt vom Consensus-Check (nur debate)
  consensusReason     String?            // Begründung vom LightLlm-Check, audit/debug
  synthesizerPrompt   String?            // aus Recipe übernommen, oder null = engine-default
  synthesis           String?            // final result, nach Synthesizer-Call
  status              "spawning" | "running" | "checking_consensus" | "synthesizing" | "done" | "failed"
  failureReason       String?
}

ZaphodHead {
  name              "optimist" | "skeptiker" | …    // unique innerhalb der heads-Liste
  recipe            String                          // Ford-Recipe der den Kopf realisiert
  persona           String?                         // optionaler Steer-Postfix pro Kopf
  spawnedProcessId  String?                         // gesetzt beim ersten Spawn (Round 0)
                                                     // — bei debate wird derselbe Sub-Process über alle Rounds
                                                     // wiederverwendet, NICHT pro Round neu gespawnt
  replies           List<String>                    // eine pro Round; Länge == state.currentRound+1
                                                     // wenn der Kopf die aktuelle Round abgeschlossen hat
  status            "pending" | "running" | "done" | "failed"
                                                     // "done" = letzte Round erfolgreich
                                                     // "failed" = irgendeine Round leer/Exception, Kopf ist out
  failureReason     String?
}
```

**Wiederverwendung der Köpfe über Rounds (debate):** ein Kopf wird einmal gespawnt und über alle Rounds via `steer(...)` weiter getrieben. Der Worker-Process behält seine Chat-History, sieht also implizit, was *er selbst* in den vorigen Rounds gesagt hat. Die Zaphod-Engine injiziert die Last-Round-Replies der *anderen* Köpfe als zusätzliche User-Message vor der nächsten Round. Erst nach dem Synthesizer-Turn (oder beim Abbruch) wird der Kopf-Process via `stop(...)` beendet.

**Council bleibt unverändert:** `maxRounds=1`, `currentRound=0`, `consensusReached` und `consensusReason` ungenutzt. Council-Heads werden wie bisher gespawnt, einmal getrieben, dann gestoppt.

**Mongo-Persistenz:** komplettes State-Dokument wird via `ThinkProcessService.replaceEngineParams` atomar geschrieben (gleiches Muster wie Vogon).

---

## 4. Engine-Lifecycle

```
start(process, ctx):
  1. Lade Pattern + Heads-Spec aus Recipe-Params (engineParams).
  2. Validiere:
       - pattern in {"council", "debate"}.
       - heads non-empty, jeder head hat name+recipe, name unique.
       - bei debate: heads.size() >= 2 (single-head-debate ist sinnlos).
       - maxRounds: council immer 1; debate aus Recipe-Param maxRounds
         (default 3, hard-cap 10 — siehe §13).
  3. Initialisiere ZaphodState:
       pattern: aus Recipe
       heads: List<ZaphodHead> mit status=pending, replies=[] je head
       currentHeadIndex: 0
       currentRound: 0
       maxRounds: 1 (council) | params.maxRounds (debate)
       consensusReached: false
       synthesizerPrompt: aus params.synthesisPrompt (oder null)
       status: "running"
  4. persistState(); ThinkProcessStatus.READY
  5. eventEmitter.scheduleTurn(self) — Lane wird gestartet

runTurn(process, ctx):
  1. drainPending() — defensiv für InboxAnswer / ProcessEvents (V1 nicht erwartet
     im sync-Pattern, aber harmlos drained).
  2. State laden.
  3. Wenn status == "done"  → ThinkProcessStatus.DONE, return.
     Wenn status == "failed" → ThinkProcessStatus.STALE, return.

  4. Wenn currentHeadIndex < heads.size():
       // Innerhalb der laufenden Round: nächsten Kopf treiben.
       head := heads[currentHeadIndex]
       driveHeadForRound(head, currentRound)   // siehe §5
       state.currentHeadIndex++
       persistState()
       eventEmitter.scheduleTurn(self)
       return

  5. Sonst (alle Köpfe in dieser Round verarbeitet):
       Wenn pattern == "council" ODER currentRound + 1 >= maxRounds:
         // Round-Loop ist zu Ende — entweder weil single-shot oder
         // weil maxRounds erreicht wurde (Backstop ohne Konsens).
         runSynthesis()                         // §7
         finalizeDone()
         return

       // pattern == "debate" UND es sind Runden übrig — Consensus-Check.
       state.status = "checking_consensus"; persistState()
       result := runConsensusCheck()           // §6
       state.consensusReached = result.consensus
       state.consensusReason  = result.reason
       persistState()

       Wenn result.consensus:
         runSynthesis(); finalizeDone(); return

       // Nächste Round starten — Heads bleiben dieselben, Sub-Processes
       // werden NICHT erneut gespawnt.
       state.currentRound++
       state.currentHeadIndex = 0
       state.status = "running"
       persistState()
       eventEmitter.scheduleTurn(self)
       return
```

**Eine Round = ein Durchlauf aller Heads.** Der Round-Counter wird *nur* erhöht, wenn alle lebenden Heads (`status != failed`) in der aktuellen Round eine Antwort produziert haben — danach läuft der Consensus-Check (nur debate), und entweder wird synthesisiert oder die nächste Round beginnt.

**Lane-Disziplin** wie bei Vogon und Marvin: `runTurn` macht **eine Aktion** pro Aufruf (ein Kopf treiben, oder Consensus-Check, oder Synthese), dann scheduleTurn für den nächsten Schritt. So bleibt die Lane kurz belegt, andere Tasks (z.B. Arthur's `process_steer` no-op) können dazwischen laufen. Der Consensus-Check zählt als *ein* runTurn-Schritt — er ist ein synchroner LightLlm-Call (typisch <2 Sekunden), kein eigener Sub-Process.

---

## 5. Head-Spawn und sync-Drive

```
driveHeadForRound(head, round):
  // ── Spawn (nur in Round 0, oder wenn debate später re-runs erlaubt — V1 nicht) ──
  Wenn head.spawnedProcessId == null:
    Resolve Recipe via RecipeResolver.apply(tenantId, projectId, head.recipe).
    Spawn Sub-Process (parentProcessId = zaphod.id):
       name = "zaphod-<zaphodId>-<head.name>"
       title = "Zaphod head: <head.name>"
       goal = process.goal     // gleiche Frage für alle Köpfe
    head.spawnedProcessId = child.id; persistState().
    thinkEngineService.start(child).

  Sonst:
    child = thinkProcessService.findById(head.spawnedProcessId)   // bestehender Sub-Process

  // ── Steer-Content für diese Round ──
  Wenn round == 0:
    steerContent = process.goal
                   + (head.persona != null ? "\n\n[Deine Rolle / Persona]\n" + head.persona : "")
  Sonst:   // debate, round >= 1
    steerContent = "[Round " + (round+1) + " von " + maxRounds + "]\n\n"
                   + "Vorige Sicht der anderen Köpfe:\n"
                   + foreach otherHead in heads where otherHead.name != head.name:
                       "\n--- " + otherHead.name + " ---\n"
                       + (otherHead.replies.last() ?? "[in vorheriger Round failed]")
                   + "\n\nNimm dazu Stellung — bestätige, präzisiere, widersprich. "
                   + "Falls deine vorherige Sicht durch ein anderes Argument "
                   + "berechtigt korrigiert wurde, sage das explizit."

  // ── Drive (synchron, Lane-bound) ──
  driveSync(child, steerContent):
    laneScheduler.submit(child.id, () -> engine.steer(child, msg)).get()

  // ── Reply einsammeln ──
  reply = readLastAssistantText(child)   // letzte ASSISTANT-Message im Worker-Chat
  Wenn reply == null oder blank:
    head.status = "failed"
    head.failureReason = "worker produced no assistant reply in round " + round
  Sonst:
    head.replies.append(reply)
    head.status = "running"   // bleibt running bis Synthese läuft
  persistState()
```

**Worker-Process-Wiederverwendung über Rounds:** der Worker behält über die Rounds hinweg seine Chat-History. In Round 1 sieht der Worker im System-Prompt + Chat-History also den eigenen Round-0-Output plus den vom Zaphod-Engine-Code zugespielten Block mit den Antworten der anderen. Der Worker wird **erst nach Abschluss des Zaphod-Prozesses gestoppt** — Synthesizer-Turn (oder Failure / Stop durch User) ist der Stop-Trigger.

**Persona-Mechanik:** die Persona wird als Steer-Postfix unter dem Goal in **Round 0** mitgegeben (nicht in jeder Round wiederholt — die Worker-History trägt sie). Der Recipe-Prompt definiert die *Engine-Rolle* (z.B. „Du bist ein Ford-Worker..."); die *Persönlichkeit* (Optimist / Skeptiker / Pro / Contra) ist die Persona.

**Worker-Engine-Wahl:** typischerweise `ford` als Engine (= Generalist-Worker, eine Antwort). Theoretisch auch `marvin-worker` möglich (= Kopf der selbst eine Tiefen-Recherche fährt) — geht ohne Engine-Code-Change, der Recipe-Resolver erledigt das. V1 dokumentiert nur den Ford-Use-Case.

**Failure pro Kopf:** wenn ein Kopf in einer Round failed (leere Reply, Exception), wird er auf `failed` gesetzt und in folgenden Rounds übersprungen. Solange mindestens zwei Köpfe lebendig sind, läuft debate weiter. Fällt damit unter zwei → Round-Loop abbrechen, Synthese mit den vorhandenen Replies. Erst wenn ALLE Köpfe failed sind, geht der gesamte Process auf STALE.

---

## 6. Consensus-Check (debate-only)

Nach jeder vollständigen Round (alle lebenden Köpfe haben in der aktuellen Round geantwortet) prüft Zaphod, ob bereits Konsens vorliegt. Implementierung: ein synchroner Call gegen `LightLlmService` mit der Bundled-Recipe `zaphod-consensus` (`internal: true` — wird vom Standard-Recipe-Selector ignoriert).

```
runConsensusCheck() -> { consensus: bool, reason: string }:
  1. Sammle die Last-Round-Replies (replies[currentRound]) aller Heads mit status != failed.
  2. Render User-Message:
       Frage: <process.goal>

       Aktuelle Sichten (Round <currentRound+1> von <maxRounds>):
       --- <head1.name> ---
       <head1.replies[currentRound]>
       --- <head2.name> ---
       <head2.replies[currentRound]>
       ...

       Stimmen die Köpfe inhaltlich überein? Liefere JSON
       { "consensus": true|false, "reason": "<ein Satz Begründung>" }.
  3. lightLlmService.call(recipe="zaphod-consensus", user=<obigen Block>, schema=ConsensusCheckResult.class)
  4. Bei Schema-Fehler / Budget-Exhaustion: consensus=false, reason="check failed: <error>" — kein
     Process-Failure, sondern fall-through in nächste Round (bzw. maxRounds-Backstop).
```

**Schwellenwert:** der LightLlm-Prompt definiert Konsens als „die Köpfe stimmen in den **handlungsrelevanten Schlussfolgerungen** überein — minimale Nuancen, unterschiedliche Begründungen für dieselbe Empfehlung oder ergänzende statt widersprechende Sichten zählen als Konsens. Echter Dissenz = die Köpfe ziehen unterschiedliche praktische Schlüsse." Damit wird vermieden, dass der Check auf rein stilistische Unterschiede anschlägt.

**Cost-Bound:** ein Check-Call pro Round, also maximal `maxRounds - 1` zusätzliche LightLlm-Calls pro Process. Der Check läuft über den `default:fast`-Alias (siehe `zaphod-consensus`-Recipe), nicht den teuren Synthese-Modell-Alias.

**Consensus-Prompt** liegt im Recipe `_vance/recipes/zaphod-consensus.yaml` als `promptPrefix` (Pebble-Template). Anders als der Synthesizer-Prompt gibt es keinen separaten Cascade-Pfad unter `_vance/prompts/` — LightLlm-Recipes tragen ihren System-Prompt direkt in der YAML, Tenants/Projects überschreiben über die Standard-Recipe-Cascade (project → tenant → bundled).

---

## 7. Synthesizer (direkter LLM-Call)

Nach Abschluss des Round-Loops (Konsens oder maxRounds erreicht) ruft Zaphod **direkt** ein LLM auf — analog Marvin's AGGREGATE-Schritt. Kein Sub-Process, kein Recipe.

```
runSynthesis():
  1. Sammle alle Heads mit replies.last() != null. Failed Heads werden
     entweder weggelassen oder mit "[head failed: <reason>]"-Marker
     erwähnt, damit der Synthesizer versteht warum eine Sicht fehlt.
  2. Build prompt:
       systemMessage  = SYNTHESIS_SYSTEM_PROMPT  (engine-default; Cascade
                                                    aus _vance/prompts/zaphod-synthesis.md,
                                                    recipe-override via promptDocument)
       userMessage    = (state.synthesizerPrompt ?: "")
                        + "\n\nFrage: " + process.goal
                        + (pattern == "debate"
                            ? "\n\n[Debate über " + (state.currentRound+1)
                              + " Round(s), Konsens="
                              + (state.consensusReached ? "ja — " : "nein (maxRounds erreicht) — ")
                              + (state.consensusReason ?? "—") + "]"
                            : "")
                        + "\n\nFinale Kopf-Antworten:\n"
                        + foreach head in heads:
                            "--- " + head.name + " ---\n"
                            + (head.replies.last() ?? "[head failed: " + head.failureReason + "]")
  3. AiChat.chatModel().chat(request)   — non-streaming, wie Marvin AGGREGATE.
  4. state.synthesis = response.text (über strukturiertes JSON, siehe ZaphodEngine.java §6).
  5. state.status = "done".
  6. persistState().
```

**Synthesizer sieht nur die letzte Round.** Die Annahme: konvergierte Sichten sind in der letzten Round konsolidiert; ältere Rounds dienen nur dem Debate-Prozess selbst. Wenn dem Synthesizer der gesamte Round-Verlauf nutzt, müsste das Recipe das explizit anfordern — V1 ist auf die letzte Round fokussiert (cost + clarity).

**Engine-Default Synthesizer-System-Prompt** liegt unter `_vance/prompts/zaphod-synthesis.md` (Cascade-Pfad, recipe-override über `promptDocument`). Strukturiert die Empfehlung typisch in Konsens / Differenzen / Empfehlung.

Recipe-Param `synthesisPrompt` wird ans userMessage-Prefix gehängt — eignet sich, um Pattern-spezifische Synthese-Anweisungen zu geben („Fasse die drei Sichten zusammen mit Struktur: 1. Konsens, 2. Differenzen, 3. Empfehlung").

---

## 8. Recipe-Schema

### 8.1 Council (single-shot)

```yaml
- name: council-three-perspectives
  description: |
    3-Personen-Beratung zu einer Entscheidungsfrage: Optimist, Skeptiker,
    Pragmatiker. Jeder gibt seine Sicht ab, dann Synthese.
  engine: zaphod
  params:
    pattern: council
    heads:
      - name: optimist
        recipe: ford
        persona: |
          Du bist ein optimistischer Berater. Suche aktiv nach Chancen,
          positiven Effekten, machbaren Lösungswegen.
      - name: skeptiker
        recipe: ford
        persona: |
          Du bist ein skeptischer Reviewer. Hinterfrage Annahmen, suche
          Risiken, identifiziere worst-case-Szenarien.
      - name: pragmatiker
        recipe: ford
        persona: |
          Du gibst die bodenständige Sicht: was ist machbar mit den
          vorhandenen Mitteln, in welcher Zeit, zu welchem Aufwand?
    synthesisPrompt: |
      Fasse die drei Sichten zusammen. Struktur:
      1. Worüber sind sich alle einig?
      2. Wo sind die zentralen Differenzen?
      3. Eine konkrete Handlungsempfehlung.
```

### 8.2 Debate (multi-round, Konsens-Stop)

```yaml
- name: debate-pro-contra
  description: |
    Pro/Contra-Debate mit max. 3 Runden. Nach jeder Round prüft ein
    LightLlm-Check, ob Konsens erreicht ist; sonst läuft die nächste
    Round. Synthesizer fasst die finale Position zusammen.
  engine: zaphod
  params:
    pattern: debate
    maxRounds: 3              # optional — default 3, hard-cap 10
    heads:
      - name: pro
        recipe: ford
        persona: |
          Du argumentierst FÜR den Vorschlag. Suche die stärksten
          Gründe, warum er funktioniert. Antworte auf Gegenargumente
          sachlich; ändere deine Position nur, wenn das Gegenargument
          objektiv stärker ist.
      - name: contra
        recipe: ford
        persona: |
          Du argumentierst GEGEN den Vorschlag. Suche die stärksten
          Gründe, warum er scheitern könnte. Antworte auf Gegen-
          argumente sachlich; ändere deine Position nur, wenn das
          Gegenargument objektiv stärker ist.
    synthesisPrompt: |
      Fasse die finale Position beider Köpfe zusammen. Struktur:
      1. Worauf haben sich Pro und Contra geeinigt (oder: wo bleibt
         der Dissenz nach 3 Runden)?
      2. Welche Argumente waren entscheidend?
      3. Eine konkrete Handlungsempfehlung mit Begründung.
```

### 8.3 Validierung beim Spawn

- `pattern` muss `council` oder `debate` sein.
- `heads`: non-empty Liste, jedes Element mit `name` + `recipe`. Bei `debate` mindestens 2 heads.
- `name`s müssen unique innerhalb der Liste sein (gleicher Name würde Sub-Process-Namens-Kollision geben).
- `maxRounds`: nur bei `debate` ausgewertet. Default 3, hard-cap 10 (siehe §13). Bei `council` ignoriert (Engine erzwingt 1).
- `synthesisPrompt` ist optional — wenn fehlt, default-Prompt aus Engine.

---

## 9. Komposition mit anderen Engines

| Konstellation | Funktioniert? | Anmerkung |
|---|---|---|
| Arthur → Zaphod | ✓ | Default-Use-Case. Arthur spawnt ein `council-*` oder `debate-*`-Recipe, bekommt Synthese als ProcessEvent zurück. |
| Vogon → Zaphod | ✓ | Eine Vogon-Phase kann ein Zaphod-Council/Debate als Phase-Worker spawnen (z.B. „Phase: Architecture-Council"). Synthese landet als Phase-Artifact. |
| Marvin → Zaphod | ✓ | Marvin-WORKER-Knoten kann ein Council/Debate-Recipe nutzen wenn der Sub-Task Multi-Perspective ist. Saubere Rekursion: Marvin-Tree-Knoten ist horizontal multi-perspektiv. |
| Zaphod → Marvin/Vogon | ✓ | Ein Kopf kann selbst ein Marvin-Worker sein (z.B. „Architekt"-Kopf der tief recherchiert) oder ein Vogon-Phasen-Plan abfahren. Über Recipe-Indirektion ohne Engine-Code-Change. |
| Zaphod-in-Zaphod | technisch ✓, fragwürdig | Doppelte Synthese verwässert Information. Nur bei deutlich verschiedenen Patterns sinnvoll (z.B. äußerer Council mit innerem Debate-Kopf — eher exotisch). |

---

## 10. summarizeForParent

Zaphod überschreibt den Hook (analog Marvin/Vogon):

```java
ParentReport summarizeForParent(process, eventType):
  state := loadState(process)
  payload := {
    eventType,
    pattern,
    rounds: state.currentRound + 1,        // 1-basiert für Lesbarkeit
    maxRounds: state.maxRounds,
    consensusReached: state.consensusReached,
    consensusReason: state.consensusReason,
    heads: [{name, status, replyCount: replies.size()}, ...],
    synthesisChars: state.synthesis?.length ?? 0
  }
  if (state.status == "done" && state.synthesis != null):
    return new ParentReport(state.synthesis, payload)
  if (state.status == "failed"):
    return new ParentReport(
        "Zaphod " + pattern + " failed: " + state.failureReason,
        payload)
  // Intermediate event (STOPPED durch User; V1 sonst nicht erwartet)
  int doneCount = state.heads.count(h -> h.replies.size() > state.currentRound)
  return new ParentReport(
      "Zaphod " + pattern + " in progress (round " + (state.currentRound+1)
        + "/" + state.maxRounds + ", " + doneCount + "/" + state.heads.size()
        + " heads done in this round)",
      payload)
```

Damit liefert Zaphod im DONE-Fall **direkt die Synthese als humanSummary** — Arthur (oder Vogon) kann sie zitieren oder via Inbox-Item dem User vorlegen. Der `consensusReached`-Flag im Payload erlaubt aufrufenden Engines, zwischen „echtem Konsens" und „maxRounds-Backstop" zu unterscheiden.

---

## 11. Bundled-Recipes

Initiales Repertoire:

| Name | Zweck |
|---|---|
| `zaphod` | Engine-Default — bewusst minimal: Pattern muss explizit gesetzt sein, sonst Fehler. Catch-all für engine-direct-Spawns (Tests). |
| `council-three-perspectives` | Optimist / Skeptiker / Pragmatiker, single-shot Synthese |
| `debate-pro-contra` | Pro / Contra, max 3 Rounden mit Konsens-Stop |
| `zaphod-consensus` | LightLlm-Recipe (`internal: true`), per Round vom Engine-Code aufgerufen — entscheidet `consensus: bool`. Kein direkter Spawn durch Tools/User. |
| `council-chat` | SESSION-Mode-Session-Chat (§15): 3 Köpfe (Optimist/Skeptiker/Pragmatiker), `listed`, Kategorie `council` |
| `philosophical-council` | SESSION-Mode-Session-Chat (§15): 7 Philosophen von Sokrates bis Laozi, `listed`, Kategorie `council` |
| `council-member` | Ford-Worker für Köpfe: `default:fast`, `inheritContext: none` — Kostenregulator, von den Council-Recipes referenziert |

Specialists kommen mit Erfahrung dazu — analog zu Recipe-Reihen für Marvin/Vogon. Plausible V1.5-Kandidaten:
- `council-architecture-review` (Architektur / Sicherheit / UX)
- `council-decision-quick` (zwei Sichten, kürzere Synthese — für schnelle Entscheidungen)
- `debate-buy-vs-build`, `debate-now-vs-later`

---

## 12. State-Machine-Status mapping

`ThinkProcessStatus` wird aus `ZaphodState` abgeleitet — analog Marvin's Tree → Status:

```
state.status == "spawning" / "running" / "checking_consensus" / "synthesizing"
                                                          → RUNNING (transient während Lane-Turn)
                                                          → READY  (zwischen Lane-Turns)
state.status == "done"                                   → DONE
state.status == "failed"                                 → STALE
ALL heads failed AND no synthesis                        → STALE

**Sichtbarkeit und Fehlerpfad der Synthese.** Die Synthese ist die längste
stille Strecke eines Council-Laufs — ein schwerer Modell-Turn, der bei trägen
Modellen in Provider-Retries landet (beobachtet 2026-09-28: fünf Versuche über
fünf Minuten; der User las die nackten „transient failure"-Notizen als
„system fehler"). Die Engine meldet deshalb vor dem Synthesizer-Call einen
`WAITING`-Status („Synthesizing …"), unter dem die Resilience-Notizen hängen
(`StatusTag.PROVIDER`, mit Engine-Name-Präfix und „attempt n/m"); die
SESSION-Variante zeichnet zusätzlich ihr Conclusion-Todo. Ein erschöpfter
Retry-Chain landet als Exception am Call-Site und wird wie ein Fehlversuch
behandelt, nicht als abgestürzter Turn. Schlägt die Synthese endgültig fehl,
erhält der Parent-Chat in BATCH eine Reply mit Grund und Drafts-Pfad
(`_zaphod-drafts/<processId>/`) — der Close geht weiter als STALE, aber nicht
mehr still.
```

Der `ParentNotificationListener` reagiert auf den Übergang nach DONE und ruft `summarizeForParent` (siehe §10).

---

## 13. Bounds und Quotas

- **Max-Heads pro Process:** soft-cap 10 (warning + cut-off, keine harte Exception). Mehr als 10 Köpfe ist meist Konfigurations-Fehler.
- **Min-Heads bei debate:** 2 (single-head-debate ist sinnlos — wird beim Spawn abgelehnt).
- **Max-Rounds bei debate:** Recipe-Param `maxRounds`, default 3, hard-cap 10. Werte > 10 werden auf 10 geklemmt + Warning.
- **Consensus-Check-Budget:** ein Call pro Round, also `maxRounds - 1` zusätzliche LightLlm-Calls maximal. Modell-Default: `default:fast` via `zaphod-consensus`-Recipe.
- **Per-Head-Lane-Timeout:** kein eigenes Timeout in V1 — Sub-Process-Verhalten greift wie bisher.
- **Token-Bound für Synthesizer:** noch nicht im V1; bei Bedarf später analog Marvin AGGREGATE `maxOutputChars`.

Spätere Erweiterungen analog Vogon §11: `maxTotalCostUsd`, `maxWallclockSeconds`, `maxHeadSpawns` als Recipe-Bounds.

---

## 14. Open Points (später)

- **Parallele Köpfe.** V1 sequenziell. Später: Köpfe parallel auf eigenen Lanes treiben, warten auf alle DONE der aktuellen Round, dann Consensus-Check + ggf. nächste Round. Performance × N pro Round.
- **Generator-Critic-Pattern.** Alternierender Schritt G→C→G→C, bounded auf max-N-Runden oder „Critic akzeptiert". Strukturell wie debate, aber asymmetrische Rollen (nur ein Kopf revidiert sein Artefakt, der andere kritisiert).
- **Branch-and-Vote.** Self-Consistency mit identischen Köpfen + Judge. Recipe-Param `votingStrategy` (`majority`, `judge-llm`, `longest-reply`-Heuristik).
- **Brainstorm-Modus.** Multi-Round ohne harten Konsens-Anspruch — Stop-Kriterium ist „Ideen-Sättigung" (neue Round bringt nichts Neues mehr) statt „Köpfe einig". Eigener Check-Prompt nötig.
- **Per-Head-Konsens-Vote.** Heute entscheidet der LightLlm-Check pauschal. Variante: jeder Kopf antwortet zusätzlich mit `[KONSENS]`/`[DISSENS]`; Konsens erreicht wenn alle live-Heads `[KONSENS]` signalisieren. Mehr Self-Report-Risiko, dafür kein zusätzlicher LLM-Call.
- **Modell-Diversität.** Pro-Kopf-Recipe kann heute schon unterschiedliche Modelle wählen via Recipe-Params. Später: explizit dokumentiert + Bundled-Recipe das das demonstriert.
- **Persona-Komposition.** V1: Persona ist append-only zur Steer-Message. Später: separate Persona-Library mit wiederverwendbaren Rollen (`@personas/skeptic`, `@personas/cost-optimizer`, ...).
- **User-Steering während des Laufs.** „Füge einen weiteren Kopf hinzu", „beende die Synthese jetzt mit dem was da ist", „lass den Skeptiker nochmal anders argumentieren". Externe Commands, in V1 nicht implementiert.
- **Persistierte Round-Histories.** Bei höheren `maxRounds` wachsen die Replies — eigene Mongo-Collection `zaphod_replies` analog zu `marvin_nodes`, falls die State-Größe das engineParams-Embedding sprengt.
- **Synthese-Validierung.** Schließt der Synthesizer-Reply alle Köpfe explizit ein? Später: Validator-Loop wie bei Marvin Worker-Output (1-2 Korrektur-Re-Prompts wenn ein Kopf nicht referenziert wird).

---

## 15. Session-Mode (reaktiver Council-Chat)

> Implementiert 2026-09-11. Design-Plan mit Entscheidungsweg:
> `planning/archive/zaphod-session-mode.md`; Implementierungsdoku:
> `readme/zaphod-session-mode.md`.

Der Session-Mode (`ZaphodMode.SESSION`, Recipe-Param `sessionMode: true`)
macht einen Zaphod-Process zum **reaktiven Session-Chat**: Der User startet
eine Session mit einem Council-Recipe (`SessionBootstrapRequest.chatRecipe`
bzw. der Session-Picker), und **jede** User-Nachricht wird deterministisch
durch das Council getrieben — kein LLM entscheidet, ob das Council
zusammentritt. `ZaphodMode.BATCH` ist das bisherige Einmal-Verhalten
(weiterhin Default; persistierte alte States laden als BATCH).

**Kernregel:** *Ein Session-Turn ist ein Batch-Lauf.* Die Round-/Head-/
Synthese-Maschinerik bleibt unverändert; der Session-Mode ergänzt drei
Dinge: er **wartet** statt autostartet, er faltet User-Input am
**Turn-Boundary** in ein `turnGoal`, und er **re-armt** statt zu
terminieren.

### 15.1 Lifecycle

```
start:   Greeting als ASSISTANT-Chat-Message (mit den Kopf-Namen),
         Status IDLE, KEIN scheduleTurn — warten auf Input.
runTurn: Turn-Boundary (State nicht mid-turn):
             drainPending → alle UserChatInput zum turnGoal falten
             (Multi-Sender mit [name]-Präfix; keine User-Input → IDLE)
             heads reset (PENDING, replies=[], failureReason=null;
                 failed/verlorene Children → Respawn, gesunde behalten
                 ihre spawnedProcessId = Persona-Kontinuität)
             turnIndex++, TodoList setzen (N Köpfe + Conclusion, PENDING)
             → nächster runTurn treibt die Köpfe wie im Batch.
Mid-turn: NICHT drainen — Nachrichten, die während ein Kopf getrieben
             wird, bleiben in der Queue und starten den NÄCHSTEN Turn
             (Turn-Ende checkt pendingSize und scheduled nach).
Turn-Ende: Synthese als Chat-Reply, TodoList leeren, Status IDLE —
             KEIN closeProcess. Crash/All-heads-failed → Turn FAILED
             mit Chat-Note, Session bleibt offen.
stop:    stopAllHeads + closeProcess (Session-Close-Kaskade).
```

**Validation:** `sessionMode` nur mit `pattern: COUNCIL` in v1 (DEBATE
pro Turn wäre mechanisch gratis, das Kostenprofil wird aber erst mit
Erfahrung justiert). `maxRounds` bleibt Batch-only.

### 15.2 Langlebige Köpfe

Köpfe werden beim ersten Turn gespawnt und leben über alle Turns — ihre
eigene Chat-History trägt die Konversation (der Optimist *erinnert sich*,
was er Turn 3 gesagt hat). Der Round-0-Steer-Content nutzt `turnGoal`
statt `process.goal`. Auto-Compaction von Ford begrenzt die Kopf-Histories
(Trigger bei 90 % des Kontextfensters — Bedingung: `contextWindowTokens
> 0` im ModelCatalog, sonst feuert der Trigger still nie).

### 15.3 Sichtbarkeit

| Kanal | Inhalt |
|---|---|
| Chat, `KIND_INTERIM` | **pro Head-Antwort** eine lesbare, attribuierte Notiz `**<Name>:** …` auf dem Council-Chat-Process — live sichtbar, im Scrollback gedimmt, aus jedem LLM-Replay/Compaction-Pfad ausgeschlossen (Frankies `persistInterimAssistantReply`-Muster). |
| Chat (ASSISTANT) | Greeting einmalig; pro Turn genau **eine** echte Nachricht: die Synthese (ohne Draft-Footer — der Session-Mode schreibt **keine** Draft-Dokumente; Chat + Kopf-Histories sind die Sichtflächen, BATCH schreibt weiterhin Drafts). |
| TodoList | Turn-Fortschritt: ein Item pro Kopf + `Conclusion`, tickt pro Kopf, wird am Turn-Ende geleert. Nutzt die generische `todos`-Checklist (vgl. [plan-mode](plan-mode.md) §4, Frankie §9) — die UI rendert sie engine-agnostic. |
| Kopf-Rohtranscripts | **Silent machinery**: `ThinkProcessDocument.silent` (gesetzt beim Spawn) filtert die internen Steer-/Reply-Rows aus Live-Push und Session-Scrollback — dort steht auch der interne Single-Voice-Framing-Text. Audit bleibt via `//zaphod info <kopf>` und `process_history_text`. BATCH-Köpfe bleiben sichtbar. |

### 15.4 Synthese-Kontinuität

Der Synthesizer ist stateless; ab Turn 2 trägt die User-Message einen
Kontext-Block `[Previous council conclusion (turn N)]` mit Titel + Summary
des vorigen Turns (State-Felder, konstant klein). Die Köpfe brauchen ihn
nicht — ihre Histories tragen die Konversation.

### 15.5 Engine-Command `//zaphod`

Read-only Diagnose-Verb (Guard-Stil, ein Verb `zaphod` mit Subcommand im
`text`-Arg; leer fällt auf `info`):

- `//zaphod` bzw. `//zaphod info` — Kopf-Liste: pattern, mode, turn/round-
  Cursor, pro Kopf Status/Recipe/Reply-Anzahl/Prozess-Name/failureReason,
  plus Titel + Summary der letzten Synthese.
- `//zaphod info <kopf>` — Kopf-Details: Persona-Preview, Recipe, Status,
  Failure-Reason, letzte Reply (~300 Zeichen Preview), Head-Process-Name
  (Pointer für Runs-View / `process_history`).
- Unbekannter Kopf / fremde Engine / fehlender State → definierter
  ERROR-Outcome, kein Crash. `runsOnLane() = false` — pure Lesen, das
  Verb darf nicht hinter einem hängenden Kopf-Turn warten.

Mutierende Verbs (`//zaphod add`, `//zaphod reset`, …) sind §14
User-Steering vorbehalten und werden dann auf der Lane laufen.

### 15.6 Bounds

Fix pro Turn: N Kopf-Turns + 1 Synthese (Council) — im
`council-chat`-Default 4, im `philosophical-council` 8 Calls pro
User-Nachricht; alle über `llmCallTracker` quota-/metrik-erfasst. Kein
Turn-Cap — ein Chat ist unbounded by design, das Quota-System ist der
Dämpfer. Recipes pinnen die Synthese-Modelle explizit
(`model: default:analyze,default:fast`), damit ein kaputtes Tenant-
Default-Paar (Provider-Instanz ohne Wire-Type) nicht den Turn hart
abschießen kann; die Köpfe pinnen über `council-member` `default:fast`.
