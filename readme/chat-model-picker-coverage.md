# Chat-Model-Picker — Reichweite und Lücken

> Gebaut 2026-10-17 (`feat(chat): model picker`). Diese Datei beschreibt,
> *wo* der Laufzeit-Modellwechsel greift und wo bewusst oder unbewusst
> nicht — Bestandsaufnahme vom 2026-10-18.

## Wie es gebaut ist — engine-agnostisch, nicht Arthur-spezifisch

Der Picker ist **kein** Arthur-Feature. Er besteht aus drei Stücken, die
alle unterhalb jeder Engine liegen:

1. **`//model` als generischer Engine-Command.** `ModelCommandHandler`
   (`vance-brain/.../command/`) ist ein normaler `EngineCommandHandler`-Bean
   im zentralen `EngineCommandDispatcher`. Jeder Think-Process kann
   `//model <spec>|get|clear` empfangen — Verben sind offen pro Prozess,
   nicht pro Engine registriert. Läuft off-lane
   (`runsOnLane() == false`), damit der Picker mitten im Turn antwortet;
   das ist über die atomare Ein-Feld-Schreib-Regel von
   `ThinkProcessService.setEngineParamOverride` abgesichert.
2. **Override am Process, nicht am Chat.** Der Handler schreibt
   `engineParamOverrides.model` (gelöst, d. h. `providerInstance:modelName`,
   nie ein Alias — ein späterer Alias-Wechsel verschiebt die User-Wahl
   nicht still). `ChatBehaviorBuilder.readModelSpec` liest über
   `EngineChatFactory.effectiveParams` (Overlay vor Recipe-Params).
   Solange der Override steht, werden die Recipe-`fallbackModels`
   ignoriert (`readFallbackAliases`). Der Override gilt **nur für diesen
   Process** — gespawnte Worker behalten ihr Recipe-Modell.
3. **Validierung im `ChatModelService`**: Katalog, konfigurierte
   Provider-Instanz, `chat.allowed-models` (Cascade project → `_tenant`,
   unset = `*`). Surface: Web-UI (`ModelPickerDialog`), foot
   (`/model`, `/models`, `/ui-models`), `GET …/chat-models`.

## Wo es greift — der Factory-Pfad

Alle Engines, die ihren Chat über `EngineChatFactory.forProcess(...)`
bauen, lesen den Override automatisch beim nächsten Chat-Spawn:

- **Direkt am Factory-Call**: arthur, zaphod, eddie (Haupt-Turn), ford,
  frankie, jeltz, agrajag, marvin, wowbagger (der Ford-Agent am Kopf),
  trillian control/user/worker, nutrimat (alle Sorten via
  `AbstractNutrimat`).
- **Über `AbstractEngineSessionLoop`** (Session-Loop-Basisklasse, ruft
  intern `forProcess`): vogon, marvin-Session-Loop, hactar.
- **Slartibartfast**: alle Phasen (Framing, Classifying, Decomposing,
  ExecutionPlanning, Proposing, ContentValidating).
- **Wonkos gespawnte Worker**: eigene Prozesse mit eigener Recipe
  (`process_spawn`) — dort wirkt `//model` auf *dem* Prozess, nicht
  über den Spawner hinweg (by design, s. Javadoc `ModelCommandHandler`).

## Wo es nicht greift — die Lücken

### 1. Benjy (echte Lücke)

Benjy ruft das Modell **nirgends** über `EngineChatFactory` — alle Calls
(route / interpret / evaluate / reflect) laufen über `LightLlmService`
mit Stage-Recipes. `LightLlmServiceImpl.buildChat` liest sein Modell aus
den **Recipe-Params** des Light-Recipes; der aufrufende Prozess und
dessen `engineParamOverrides` sind dort unbekannt.

**Folge:** `//model` auf einem Benjy-Prozess wird gesetzt und validiert,
ändert aber an den tatsächlichen LLM-Calls nichts. `//model get` zeigt
einen Override an, der keine Wirkung hat.

**Fix-Optionen** (nicht umgesetzt):
- `LightLlmServiceImpl` den Process-Override berücksichtigen lassen —
  breitet den Override über alle Light-Caller aus (Wonko-Stage-Calls,
  Discovery, FollowUp, Zaphod-Judge …),semantic Rückwirkung prüfen;
- `LightLlmServiceImpl` den Process-Override berücksichtigen lassen —
  breitet den Override über alle Light-Caller aus (Wonko-Stage-Calls,
  Discovery, FollowUp, Zaphod-Judge …), semantische Rückwirkung prüfen;
  ohne Factory-Pfad ehrlich sagen, dass der Override keine Wirkung hat.

### 2. Wonkos eigene Light-Calls (by design, gleiche Ursache)

Wonkos Prüfliste (check / interpret / compare) läuft über `LightLlm`
mit `wonko-*`-Recipes — gleiche Ursache wie Benjy, nur dass Wonko
bewusst schmale schema-gebundene Ränder hat. Die gespawnten
Coding-Worker (`frankie`-Recipe) hingegen laufen über den Factory-Pfad
und sind schaltbar.

### 3. Gepinnte Seitenmodelle (by design)

Diese Pfade lösen ihr Modell bewusst aus anderen Quellen als der
Process-Recipe und reagieren daher nicht auf `//model`:

| Pfad | Modell-Quelle |
|---|---|
| Eddies Triage-Stage (`DefaultLlmTriageStage`) | fester `ai.fast-model`-Alias |
| Wowbagger-Worker-Pool | eigenes Gate `wowbagger.allowed-models`, Worker-Modell konfiguriert der Pool |
| Zem (`ZemService`) | katalog-gepinnte Entscheidungsmodelle (`ZemDecisionCatalog`) |
| Fenchurch / Hotblack | eigene Provider-Instanz-Settings (`apiKey`/`baseUrl`-Cascade) |
| Memory-Compaction (`MemoryCompactionService`) | eigene AiChatConfig, kein Recipe-Pfad |

Diese Liste gehört gepflegt, wenn neue Seitenmodell-Pfade entstehen.

## Warum die Aufteilung sinnvoll ist

Der Factory-Pfad ist die eine Stelle, an der „Modell des Prozesses"
verstanden wird — alle Turn-treibenden Engines teilen ihn, deshalb
reichte eine Implementierung für (fast) alle. Die Light-Llm-Welt ist
bewusst ein zweiter Kontext: Single-Shot-Config-Profile, kein Spawn,
kein Lane-Lock. Die Lücke in Benjy entsteht genau an dieser Grenze:
ein Orchestrierungs-Engine, das nie selbst einen Turn-Chat baut.
