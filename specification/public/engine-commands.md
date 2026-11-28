# Vancetope — Engine Commands

> Ein **Engine Command** ist ein generischer, benannter Funktionsaufruf an einen **laufenden** Think-Process — die runtime-mutable Steuer-Schicht über dem spawn-statischen Recipe. Wo ein Recipe den Initial-State beim Spawn seedet und danach unverändert bleibt, erlaubt der Command-Channel, ein Verhalten *im Betrieb* zu setzen, umzukonfigurieren und wieder aufzuräumen — ohne Respawn. Der Kanal transportiert `name` + `args`; *welche* Verben existieren und *was* eine Engine damit tut, wächst pro Bedarf — ein festes Vokabular verdrahtet er nicht hart.
>
> **Abgrenzung:** Ein Command ist **Control-Plane** — deterministisch, kein LLM-Turn, kein Token. Das unterscheidet ihn scharf von einem `action:`/User-Prompt (der einen Modell-Turn auslöst) und von Tools (die das Modell selbst aufruft).
>
> Siehe auch: [skills](skills.md) (Skills feuern Command-Sequenzen bei activate/deactivate) | [shooty](shooty.md) (erste generische Verb-Familie `guard`) | [think-engines](think-engines.md) | [websocket-protokoll](websocket-protokoll.md)

---

## 1. Begriffe und Abgrenzung

Vieles war vorher als verstreute Einzelfelder mit je eigenem Handler vorhanden (`mode` + `PROCESS_MODE_CHANGED`, `promptOverride`, `activeSkills` + `SkillSteerProcessor`, `ExternalCommand` + `PROCESS_STEER`). Diese Schicht **vereinheitlicht** das: ein Envelope, ein Funnel, ein Dispatch.

| Begriff | Was es ist |
|---|---|
| **Engine Command** | Benannter Funktionsaufruf `name + args` an einen laufenden Process. |
| **Verb** | Der `name` eines Commands, namespaced (`guard`, `trillian`, künftig `mode.set`). |
| **Handler** | Engine-/subsystem-seitiger Empfänger eines Verbs (SPI-Bean). |
| **Dispatcher** | Registry `verb → handler`, führt ein Command auf der Lane aus. |

Grenze zu Nachbarkonzepten:

- **Recipe** — immutable für die Prozess-Lebensdauer. Seedet den Initial-State, mutiert danach nicht. Command ist der runtime-mutable Overlay darüber.
- **Tool** — vom Modell aufgerufen, im LLM-Turn. Command ist Control-Plane, vom User/Skill/System, **außerhalb** des Turns.
- **`action:` / User-Prompt** — löst einen Modell-Turn aus. Command nie.
- **`PROCESS_PROGRESS/STATUS`** — flüchtiger Aktivitäts-Status („searching web…"), fadet. Ein Command ist ein *Eingang*, kein Status-Ausgang.

---

## 2. Envelope

Der Kern ist ein generischer Funktionsaufruf, bewusst ohne festes Vokabular:

```
EngineCommand { name: "namespace.verb", args: Map<String,Object> }
```

- **Namespaced Verben** verhindern Kollisionen zwischen Subsystemen, analog zur Tool-Benennung. Generische Verben sind flach (`guard`, `echo`, `ping`), engine-scoped Verben tragen den Engine-Namen — entweder als ganzes Verb (`trillian`) oder als Präfix (`<engine>.<verb>`), wenn eine Engine mehrere unabhängige Verben braucht.
- **Result optional:** ein Command *darf* auf demselben Kanal ein Ergebnis liefern (`EngineCommandResult` → `ProcessCommandResponse` mit `outcome` + `message` + optionalem `value`). Nötig z.B. für Abfrage-Verben (`guard get`) und damit eine Skill-Sequenz weiß, ob ein Schritt fehlschlug.

**Arg-Grammatik (v1).** Die `//`-Surface schickt den rohen Rest der Zeile als **einen** `text`-Argument — `EngineCommand.parse("guard status set phase review")` ergibt Verb `guard`, `args={text: "status set phase review"}`. Handler mit Subcommands (`guard`, `scratchpad`) parsen den Subcommand selbst aus `text`. Strukturierte `k=v`-Argumente sind eine spätere Erweiterung — bis dahin baut man mehrwertige Konfiguration über **mehrere Setter-Commands** (siehe `llm` unten in §9: `//llm temperature 0.2` + `//llm topP 0.9` statt eines Commands mit zwei Argumenten).

---

## 3. Client-Surface: `//` vs `/`

Zwei Slash-Ebenen, sauber getrennt:

- **`//verb args`** = Pass-through an die Engine (roher Function-Call über den Command-Channel).
- **`/verb`** = Client/REPL-Command, lokal vom Client-Dispatcher behandelt (Foot: `/share`, `/aa`, `/skill`, …), erreicht die Engine nie als Command.

Merksatz: einfacher Slash = kuratierte Client-Commands, doppelter Slash = generisch an die Engine. In vance-foot zweigt `ChatInputService` die `//`-Eingabe ab, baut den `ProcessCommandRequest` und rendert die `ProcessCommandResponse`. Die Web-UI zieht dieselbe Surface nach.

---

## 4. Ein Funnel, viele Quellen

Alle Quellen erzeugen dasselbe `EngineCommand` → **ein** Dispatch:

1. **User** via `//command` (gebaut).
2. **Skill** activate/deactivate-Sequenzen (gebaut — siehe [skills](skills.md) §2a).
3. *(geplant)* **LLM selbst** (Selbstmodifikation, „ich gehe in Planning Mode").
4. *(geplant)* **Scheduler / Hook**.

---

## 5. Dispatch-Kontrakt

- **Registry `verb → handler`.** Jeder Handler ist eine Bean (`EngineCommandHandler`-SPI) mit `verb()` + `handle(process, command)`.
- **Unbekanntes Verb = definiertes No-op + WARN**, nie Crash. Ein Command an eine Engine/ein System, das das Verb nicht kennt, ist folgenlos und geloggt.
- **Lane-Semantik.** Ein Command mutiert einen laufenden Process → läuft **auf der Lane** (serialisiert über den `laneScheduler`), nie parallel zu einem Turn. Der Dispatcher bekommt einen **frisch geladenen** Process, damit er auf aktuellem State arbeitet.
- **Lane-Opt-out für fremd-adressierte Verben.** Gemeint ist die Lane des **mutierten** Process. Ein Verb, das den adressierten Process gar nicht anfasst — reine Abfrage, oder Ziel ist ein *anderer* Process (der dann auf **seiner** Lane serialisiert) — meldet `EngineCommandHandler.runsOnLane() = false` und läuft direkt im WS-Handler. Ohne das wäre ein Diagnose-Verb genau dann blockiert, wenn der adressierte Turn hängt, und ein Stop würde hinter dem Turn warten, den er abbrechen soll. Die Dispatcher-Abfrage ist bewusst negativ formuliert (`bypassesLane(verb)`): nur ein **explizites** Opt-out eines bekannten Handlers überspringt die Serialisierung — unbekanntes Verb, fehlender Handler oder ein Test-Double mit Zero-Value landen auf der Lane.
- **Batch-Atomizität.** Eine Skill-activate-Sequenz ist **eine Lane-Unit**, angewandt vor dem nächsten Turn — nicht über Turns verstreut.

**Transport (Ist-Zustand).** Kein `SteerMessage`-Variant und kein Reuse von `ExternalCommand` (das rendern Engines in den Prompt — falsche Control-Plane-Semantik). Stattdessen ein **direkter Lane-Dispatch im WS-Handler**:

```
Client  --PROCESS_COMMAND(ProcessCommandRequest{processId, command, text})-->  ProcessCommandHandler
        --laneScheduler.submit-->  EngineCommandDispatcher.dispatch(freshProcess, EngineCommand)
        --EngineCommandResult-->  ProcessCommandResponse{outcome, message, value}  --> Client
```

Interaktive `//`-Commands brauchen keine Crash-Survival; die Lane-Serialisierung (das eigentliche Requirement) ist erfüllt, ein durabler Pending-Queue-Pfad ist aufgeschoben, bis eine durable Command-Quelle (Scheduler) ihn braucht.

**Konvention: idempotente Setter, keine Imperative** (`mode.set(x)` statt `enterMode()`). Nur so sind Doppel-Ausführung und Cleanup wohldefiniert — Voraussetzung dafür, dass Skill-`deactivate:` auch nach *partieller* Aktivierung robust läuft.

---

## 6. Permanente engine-agnostische Verben

Zwei Diagnostik-Verben sind immer da (kein Engine-Opt-in), als Referenz-Implementierung des Kontrakts:

| Verb | Wirkung | Handler |
|---|---|---|
| `echo <text>` | antwortet mit demselben `text` als `message` | `SystemEchoCommandHandler` |
| `ping` | antwortet `pong` | `PingCommandHandler` |

`//ping` → `pong`, `//echo hallo` → `hallo` — nützlich, um Command-Round-Trip von einem Client aus zu prüfen.

---

## 7. Metriken

`vance.engine.commands{verb, outcome}` — Counter pro Dispatch. Der `verb`-Tag wird **nur bei bekannten Verben** gesetzt (Kardinalität: unbekannte Verben aus Tippfehlern dürfen die Metrik nicht sprengen), `outcome` trägt festen Wortschatz (`ack`/`error`/`no_handler`).

---

## 8. Status-Feld (geplant)

Verallgemeinerung von `ProcessMode` + `PROCESS_MODE_CHANGED` auf ein freies, **sticky** Status-Feld (Engine → Client), bewusst getrennt vom flüchtigen `PROCESS_PROGRESS/STATUS`:

| | `PROCESS_PROGRESS/STATUS` | Status-Badge (geplant) |
|--|--|--|
| Bedeutung | „gerade Aktivität" | „in welchem Modus bin ich" |
| Lifecycle | Event, fadet | sticky, bis Engine ihn ändert |
| Persistenz | keine | auf dem Prozess-Doc |

Geplant als kurzes, persistiertes `statusLabel`-Feld (Plain-Text, single line, harter Cap ~48 Zeichen), gesetzt über die ersten „echten" Verben `status.set(...)` / `status.clear()`, gepusht über das Live-Envelope. Noch **nicht** implementiert. Design-Historie: [planning/archive/engine-commands.md](../../planning/archive/engine-commands.md) §3.

---

## 9. Verb-Vokabular (laufend)

Der Channel verdrahtet **kein** festes Vokabular hart; konkrete Verben wachsen pro Bedarf:

| Verb-Familie | Scope | Status | Referenz |
|---|---|---|---|
| `echo`, `ping` | generisch | ✅ gebaut | §6 |
| `guard` (`script`/`inline`/`get`/`clear`/`status`) | generisch | ✅ gebaut | [shooty](shooty.md) §3 |
| `llm` (`<param> <value>`/`<param> clear`/`get`) | generisch | ✅ gebaut | unten |
| `thinking` (`<level>`/`get`/`clear`) | generisch (`runsOnLane=false`) | ✅ gebaut | unten |
| `model` (`<spec>`/`get`/`clear`) | generisch (`runsOnLane=false`) | ✅ gebaut | unten |
| `scratchpad` (`list`/`get <key>`/`delete <key>`/`block`) | generisch | ✅ gebaut | unten |
| `trillian` (`info`/`queue`/`task`/`stop`/`continue`/`clear`) | engine-scoped (Trillian-Control) | ✅ gebaut | [trillian-engine](trillian-engine.md) §6a |
| `zaphod` (`info`/`info <kopf>`) | engine-scoped (Zaphod-Diagnose, read-only, `runsOnLane=false`) | ✅ gebaut | [zaphod-engine](zaphod-engine.md) §15.5 |
| `wowbagger` (`info`/`state`) | engine-scoped (Wowbagger-Run-Diagnose, read-only, `runsOnLane=false`) | ✅ gebaut | [wowbagger-engine](wowbagger-engine.md) §7 |
| `status.set`/`status.clear` | generisch | geplant | §8 |
| `mode.set`, Planning-Mode | generisch | geplant | — |

**`llm` / `thinking` / `model` — Runtime-Overlay über die Recipe-`engineParams`.** Alle drei Verben schreiben denselben Overlay: das Feld `engineParamOverrides` (Map) auf dem `ThinkProcessDocument`. `EngineChatFactory.effectiveParams(process)` merged diesen Overlay **vor** die spawn-statischen `engineParams` und wird pro Turn frisch von `applySamplingParams` / `readThinkingLevel` gelesen — Precedence: **Override > Recipe-Default > Option-Default**. Kein Respawn nötig; die Änderung greift ab dem nächsten Model-Call. Sub-Caller mit `lockSampling` (Judges, Validatoren) sind unberührt — die überspringen `applySamplingParams`.

- **`llm`** überschreibt die Sampling-Knöpfe. Whitelist (case-insensitiv, canonical camelCase gespeichert): `temperature`, `topP`, `topK`, `maxTokens`, `seed`, `frequencyPenalty`, `presencePenalty`. `//llm temperature 0.2` setzt (typisiert: double/int/long, Nicht-Zahl → Fehler), `//llm topK clear` verwirft einen Key, `//llm get` (oder leer) listet die aktiven Overrides. Die Whitelist ist bewusst: **kein** `model` (der Weg dorthin ist `//model` mit Validierung) und **kein** `disableCache`. `stopSequences` (Liste) fehlt in v1, weil die v1-Arg-Grammatik den Rest als einen Text nimmt.
- **`thinking`** ist der ergonomische Alias für den Key `thinking` mit `ThinkingLevel`-Validierung: `//thinking <level>` (`off`/`minimal`/`low`/`medium`/`high`), `//thinking get`, `//thinking clear`. Provider-seitiges Capability-Gating bleibt das Sicherheitsnetz: ein Modell ohne Thinking-Capability downgraded still auf `off`.
- **`model`** wechselt das Modell des adressierten Prozesses (Model-Picker, [llm-resource-management](llm-resource-management.md) „Model-Picker"): `//model <spec>` nimmt `providerInstance:modelName` oder einen Alias, `ChatModelService.validate` prüft das **aufgelöste** Modell (Chat-Modell im Katalog, Provider-Instanz im Projekt konfiguriert, `chat.allowed-models`) und gespeichert wird der aufgelöste Spec — eine spätere Alias-Änderung verschiebt die Wahl nicht still. `//model get` (oder leer) und `//model clear` wie bei `thinking`. Jede Antwort trägt als `value` ein `ChatModelStateDto` (effektives Modell, Recipe-Modell, effektives Level, Recipe-Level `recipeThinking`, Override-Flags, ob das Modell Reasoning kann). Zeigt ein gespeicherter Override auf ein Modell, das sich nicht mehr auflösen lässt (Provider-Instanz entfernt), scheitert `//model get` nicht: `model` trägt dann den rohen Spec und `modelError` den Grund, damit der Picker den Override noch aufheben kann. Picker-Regel für das Level: bei einem Modell ohne Reasoning geht **kein** `//thinking` raus (das Level bleibt stehen), und wer das Level auf das Recipe-Level zurückstellt, schickt `//thinking clear` statt eines festen Werts. `ChatBehaviorBuilder.readModelSpec` liest über `effectiveParams`, also Override vor Recipe; **solange der Override gesetzt ist, verfallen die `fallbackModels` des Recipes** — wer ein Modell ausdrücklich wählt, soll dessen Ausfall sehen, nicht still auf ein anderes wechseln. Reichweite: nur dieser Prozess, gespawnte Worker behalten ihr Recipe-Modell; eine Engine, die ein zweites Modell per explizitem Spec fährt (`forSpec`), ist unberührt.

`thinking` und `model` laufen **ohne Lane** (`runsOnLane=false`): der Picker fragt und setzt, während ein Turn läuft, und darf darauf nicht warten. Das ist sicher, weil der einzige Schreibzugriff ein atomares Einzelfeld-Update auf `engineParamOverrides` ist (es gibt keinen Full-Document-Save auf `ThinkProcessDocument`, der es überschreiben könnte) und die Engine das Modell beim Bau des nächsten Turn-Chats frisch liest.

Alle drei engine-agnostisch — greifen bei jeder Engine, die ihren Turn-Chat über `EngineChatFactory.forProcess` baut (Arthur, Eddie, Frankie, Ford, Marvin, Zaphod, Trillian, Jeltz, Agrajag, Slartibartfast-Phasen).

**`scratchpad` — Einblick in die Notizen des laufenden Prozesses.** Die `scratchpad_*`-Tools schreiben und lesen nur *für die Engine*; dieses Verb gibt dem Menschen dieselbe Sicht:

- `//scratchpad list` (oder leer) — alle Slots mit ihrer Größe, ungekappt (im Gegensatz zum Prompt-Block).
- `//scratchpad get <key>` — voller Inhalt eines Slots. Unbekannter Key ist `OK` mit `(not set)`, kein Fehler.
- `//scratchpad delete <key>` (`del`/`rm`) — Slot fallen lassen (Tombstone via `ScratchpadService.delete`).
- `//scratchpad block` — der gerenderte Prompt-Block **wortwörtlich**, also exakt was das Modell pro Turn sieht, inklusive Caps und Größen-Hinweisen. Diagnose-Pfad für [prompt-caching](prompt-caching.md) §5c.

**Kein `set`.** Der Scratchpad ist der private Notizblock der Engine, und der Kanal, um ihr etwas mitzuteilen, ist der Chat. `delete` ist die begründete Ausnahme: seit der Prompt-Block jeden Slot in *jeden* Turn legt, ist eine veraltete Notiz dauerhafte Kontext-Verschmutzung, die der Nutzer sonst nur durch Prozessende loswird.

**Scope-Grenze:** das Verb trifft den adressierten Prozess. Notizen eines geschlossenen Prozesses oder eines Worker-Prozesses sind hier nicht erreichbar — dieselbe Grenze wie der Prompt-Block (siehe `planning/archive/scratchpad-review.md` §7).

---

## 10. Anker (Ist-Code)

- Envelope + Dispatch: `vance-brain/.../command/{EngineCommand, EngineCommandDispatcher, EngineCommandHandler, EngineCommandResult}`.
- Permanente Verben: `vance-brain/.../command/{SystemEchoCommandHandler, PingCommandHandler}`.
- Generische Runtime-Param-Overrides: `vance-brain/.../command/{LlmCommandHandler, ThinkingCommandHandler, ModelCommandHandler}` + `vance-brain/.../ai/ChatModelService` (Auswahl, Validierung, Zustand) + Overlay-Feld `ThinkProcessDocument.engineParamOverrides` + atomarer Setter `ThinkProcessService.setEngineParamOverride` + Merge/Precedence in `EngineChatFactory.effectiveParams` (konsumiert von `applySamplingParams` + `readThinkingLevel`).
- Scratchpad-Einblick: `vance-brain/.../command/ScratchpadCommandHandler` (liest `ScratchpadService`, rendert für `block` denselben `ScratchpadPromptBlock` wie der Prompt-Pfad).
- Transport: `vance-api/.../command/{ProcessCommandRequest, ProcessCommandResponse, EngineCommandOutcome}`, `MessageType.PROCESS_COMMAND`, `vance-brain/.../ws/handlers/ProcessCommandHandler`.
- Client-Surface: vance-foot `ChatInputService` (`//verb`-Branch + Render).
- Design-Historie & aufgeschobene Entscheidungen: [planning/archive/engine-commands.md](../../planning/archive/engine-commands.md).
