# Vancetope — Think Engines und Think Processes

> Eine **Think Engine** ist ein austauschbarer Algorithmus. Ein **Think Process** ist eine laufende Instanz, die nach dem Algorithmus einer Think Engine arbeitet. Die Architektur ist auf mehrere, namentlich registrierte Think Engines ausgelegt. Registriert sind (Stand Code, Quelle der Wahrheit ist die Registry):
>
> - **Session/Chat:** [`arthur`](arthur-engine.md), [`eddie`](eddie-engine.md), [`zaphod`](zaphod-engine.md) (Multi-Head-Council)
> - **Worker:** [`ford`](ford-engine.md), [`frankie`](frankie-engine.md), [`benjy`](benjy-engine.md), [`wonko`](wonko-engine.md) (Review-Loop)
> - **Tiefe/Struktur:** [`marvin`](marvin-engine.md), [`vogon`](vogon-engine.md)
> - **Masse/Entscheidung:** [`wowbagger`](wowbagger-engine.md), [`zem`](zem-engine.md), [`jeltz`](jeltz-engine.md)
> - **Autonomie:** [`trillian`](trillian-engine.md) — technisch vier Engines `trillian-control`, `trillian-head`, `trillian-user`, `trillian-worker`
> - **Authoring/System:** [`slartibartfast`](slartibartfast-engine.md), [`hactar`](hactar-engine.md), [`agrajag`](agrajag-engine.md)
> - **Addon (experimentell):** [`nutrimat-*`](nutrimat-engine.md) — eine Engine pro Loop-Typ
>
> Keine Engines, aber oft daneben genannt: die Workflow-Runtime `magrathea` ([workflows](workflows.md)) und das Trigger-Subsystem `ursa`.
>
> **Engines vs. Recipes:** Engines sind die Algorithmus-Schicht (wenige, strukturell verschiedene Klassen). Die *User-facing* Konfiguration heißt **Recipe** — benannte Bündel aus Engine + Default-Params + Prompt-Prefix + Tool-Anpassungen. Recipes sind die Sicht, mit der Arthur und Clients spawnen. Details: [recipes](recipes.md).
>
> Siehe auch: [vision §6 Denk-Engine](vision.md) | [workflows](workflows.md) | [architektur-scopes-clients](architektur-scopes-clients.md) | [arthur-engine](arthur-engine.md)

---

## 1. Begriffe

Die beiden Begriffe sind sauber getrennt:

| Begriff | Was es ist |
|---------|-----------|
| **Think Engine** | Der **Algorithmus** (Klasse / Implementation), nach dem gedacht wird. Stateless in Bezug auf eine konkrete Instanz. Registriert mit eindeutigem Namen in der Think Engine Registry. |
| **Think Process** | Eine **laufende Instanz**, die nach einer Think Engine arbeitet. Hat Status (`ready/running/paused/blocked/suspended/done/stopped/stale`), einen Task-Baum, ein Goal, eine Session als Owner. Persistiert als `ThinkProcessDocument`. |

Beim Erzeugen eines Think Process wird die Think Engine per Name ausgewählt. Die Auswahl bleibt fix (kein Laufzeit-Wechsel — siehe §10). Der Process hält nur den Namen (`thinkEngine`-Feld); der Algorithmus-Code wird bei jedem Lifecycle-Aufruf frisch aus der Registry geholt. Das erlaubt Deployment-weite Updates einer Think Engine, ohne laufende Processes zu migrieren.

---

## 2. Think Engine Registry

Im Brain existiert eine **Think Engine Registry** — ein Name→Implementierung-Mapping, das beim Brain-Startup befüllt wird und zur Laufzeit gelesen wird, wenn ein Process gestartet oder fortgesetzt wird.

Eintrags-Schema:

| Feld | Typ | Zweck |
|------|-----|-------|
| `name` | String (unique, lowercase-kebab) | Technischer Schlüssel, persistiert in `ThinkProcessDocument.thinkEngine`. Fachlicher Schlüssel, keine Mongo-ID. |
| `title` | String | Display-Name für UI/CLI |
| `description` | String | Kurze Beschreibung, was der Algorithmus tut (für Auswahl-UIs) |
| `defaultSettings` | Settings-Schema | (Spec-only, **nicht v1 implementiert**) Typed Parameter-Schema der Engine. Heute trägt diese Information das Engine-zugehörige Recipe (siehe [recipes](recipes.md) §10) als ungetypte Map; Schema-Validierung ist offener Punkt. |
| `allowedTools` | `Set<String>` | Default-Tool-Whitelist der Engine. Recipes können `allowedToolsAdd`/`Remove` darüberlegen. Empty Set = unrestricted. |
| `version` | Semver | Für Kompatibilitäts-Checks beim Resume persistierter Processes |

Die Registry wird als Spring-Service (`ThinkEngineService`) mit Auto-Discovery über `List<ThinkEngine>`-Autowire umgesetzt.

**Plugin-Mechanismus** (dritte Parteien bringen eigene Think Engines mit) ist **nicht v1**. In v1 sind alle Einträge fest im Brain-Code enthalten.

**Rolle vs. Recipe:** Die Engine bestimmt das *Verhalten* (Lifecycle, Inbox-Handling, Tool-Loop, Streaming). Das *Auftreten* (System-Prompt, Validator-Wortlaut, Default-Params, Tool-Whitelist-Justierung) lebt im Recipe. Beim Spawn eines Process wird das passende Recipe (entweder explizit benannt oder über die `engine`-Name-Konvention) auf den Process kopiert (Snapshot); die Engine konsumiert beim Turn die Override-Felder vom Process, nicht vom Recipe direkt. Damit überleben laufende Processes Recipe-Edits unverändert, und Engines bleiben stateless.

---

## 3. Think Engine Lifecycle-Kontrakt

Jede Think Engine implementiert ein einheitliches Lifecycle-Interface. Alle Aufrufe bekommen den `ThinkProcessDocument` (mutable Persistenz) und einen `ThinkEngineContext` (Zugriffsfläche, §4). Die Think-Engine-Klasse selbst ist **stateless** — sie hält keinen Bezug zu einer konkreten Instanz, und kein laufzeit-relevanter Zustand wohnt in Instanzvariablen.

| Methode | Zweck |
|---------|-------|
| `start(process, context)` | Erstmaliger Einstieg aus dem Status `INIT`. Initialer Plan (Task-Baum) aus Goal + Kontext. Der erste Task wird vorbereitet und je nach Think Engine direkt oder nach User-Approval ausgeführt. Status-Übergang: `INIT → IDLE` (oder `RUNNING`, wenn `start` direkt einen Turn fährt). |
| `pause(process, context)` | **User-getriebene Pause.** Lane fährt den aktuellen Turn bis zum nächsten sicheren Boundary (Tool-Grenze, Step-Grenze, LLM-Call-Ende — engine-spezifisch) zu Ende und stoppt dann. Process geht auf `PAUSED`. Steuermessages werden weiter angenommen, lösen aber **keinen** Lane-Wakeup aus, bis `resume` gerufen wird. Abgrenzung zu `suspend`: dort *system-getrieben*, hier *user-getrieben*. Wakeup-Verhalten identisch (kein Auto), Auslöser und Resume-Trigger verschieden — siehe [session-lifecycle §3 + §11](session-lifecycle.md). |
| `resume(process, context)` | Fortsetzen aus `PAUSED` oder `SUSPENDED`. Lane wird wieder freigeschaltet, drained alle pending-Nachrichten (inkl. zwischenzeitlich angekommener Steerungen) und fährt einen Turn. Status-Übergang: `PAUSED / SUSPENDED → IDLE → (drain) → RUNNING`. |
| `suspend(process, context)` | **System-getriebene Halt.** Auslöser: Session-Suspend-Cascade (Disconnect bei `onDisconnect=SUSPEND`, Idle-Sweep), Pod-Shutdown, Lease-Verlust. Status-Übergang: → `SUSPENDED`. Läufer hält am nächsten Boundary an, Zustand bleibt im `process`. Wird *nicht* vom Pause-Pfad gerufen. |
| `steer(process, context, message)` | User liefert neue Info/Richtung zur Laufzeit. Die Think Engine entscheidet, wie sie die Info in Memory und Plan integriert. Erlaubt in `RUNNING`, `IDLE`, `BLOCKED`, `PAUSED`; im `PAUSED`-Fall wartet die Korrektur in der Pending-Queue auf `resume`. Eine Message, die **während eines laufenden Turns** ankommt, wird gequeue't und am nächsten Loop-Rand aufgenommen (aktive Message-Queue — „Weitere Kontrakt-Anforderungen", `planning/archive/active-message-queue.md` §4 P1). |
| `stop(process, context)` | Finaler Stop durch User oder Parent. Status-Übergang: → `CLOSED` mit `closeReason=STOPPED`. Keine Fortsetzung mehr. |

### Weitere Kontrakt-Anforderungen

- **Lane-Serialisierung:** alle Lifecycle-Aufrufe zu einem Process laufen seriell durch dessen Think-Process-Lane. Die Think Engine muss nicht thread-safe sein. Siehe [architektur-scopes-clients §5](architektur-scopes-clients.md).
- **Pause/Resume über Brain-Restart:** alle laufzeit-relevanten Daten leben im `ThinkProcessDocument`. Nach einem Brain-Neustart muss jeder Process aus seinem persistierten Zustand wiederaufnehmbar sein.
- **Versions-Kompatibilität:** bei inkompatiblem `version`-Unterschied zwischen Persistenz und Resume geht der Process in `stale`; er wird nicht automatisch fortgesetzt.
- **Keine eigenen LLM-Clients / Tool-Handles:** alle externen Zugriffe laufen ausschließlich über den `ThinkEngineContext`.
- **Aktive Message-Queue (Aufnahme am Loop-Rand):** Inbound, das während eines Turns ankommt, liegt in der Inbox, bis die Engine es an einer **sicheren Boundary** aufnimmt (nach abgeschlossenem Tool-Result, vor dem nächsten LLM-Call — nie mitten in einer Tool-Chain). `context.hasPending()` meldet „es liegt etwas"; die Aufnahme selbst ist **Opt-in pro Engine** (`pickupPendingMidLoop`, Default aus — deterministische Runner wie Hactar/Wowbagger/Vogon behalten turn-atomare Verarbeitung, Sub-Prozesse ebenso: deren Turn wird vom Parent abgewartet). Die abgebrochene Runde endet ohne Terminal-Action und gibt ihre In-Turn-Narration als ASSISTANT-Message aus; die aufgenommene Message wird im nächsten Turn als Current-Turn-Input verarbeitet. Der persist-gebundene `process-steer`-Ack ist die Client-Seite derselben Kette — `planning/archive/active-message-queue.md` §2 + §4 P1.

---

## 4. ThinkEngineContext

Der `ThinkEngineContext` ist die **einzige Zugriffsfläche**, die eine Think Engine zur Laufzeit bekommt. Er abstrahiert:

| Bereich | Inhalt |
|---------|--------|
| **Wissen** | Memory-API mit Scope-Kaskade (Tenant → Projekt-Gruppe → Projekt → Session), RAG-Queries, Knowledge-Graph-Zugriff, lesender Zugriff auf Projekt-Dokumente. |
| **Tools** | Einheitliche Tool-Invocation (server-side Tools, client-side Tools via Session, MCP-Tools). Die Think Engine ruft Tools nur über den Context auf — sie kennt nicht, ob der Tool lokal beim Client oder server-seitig läuft. |
| **LLM** | Zugriff über `LlmResourceManagement` mit per-Call-Client-Instanziierung. Die Think Engine hält keine eigenen LLM-Clients. |
| **Settings** | Typed Settings mit Scope-Kaskade. Think-Engine-eigene Keys liegen im Namensraum der Think Engine. |
| **Events** | Streaming von Zwischenergebnissen und Task-Tree-Updates an den gebundenen Client der Session. |

Der Context wird **pro Lifecycle-Aufruf frisch gebaut**. Die Think Engine darf den Context nicht zwischenspeichern. Grund: Session-Zustand ändert sich (Client-Bindung, Tool-Verfügbarkeit, aktiver Fingerprint) und der Context muss den aktuellen Stand abbilden.

**Tool-Bedarf ist dynamisch:** welche Tools ein Task braucht, entscheidet sich beim konkreten Task — nicht pauschal pro Think Engine oder pro Process. Deshalb gibt es keine statische Tool-Kategorie-Deklaration auf Engine-Ebene. Welche Tools beim Aufruf verfügbar sind, ergibt sich aus dem Session-Zustand (Client-gebunden / Autonomous).

---

## 5. Think-Process Status und Session-Bindung

### Status

Sieben Stati, plus `closeReason` als Beifeld zu `CLOSED`. Vollständige Tabelle inkl. Wakeup-Verhalten in [session-lifecycle §3](session-lifecycle.md); hier die Kurzform:

| Status | Wann | Auto-Wakeup auf neue Pending-Msg? |
|--------|------|---|
| `INIT` | Default beim Erzeugen, vor `engine.start()` | n/a |
| `RUNNING` | Lifecycle-Aufruf läuft gerade innerhalb der Lane | (läuft) |
| `IDLE` | Zwischen Turns, Pending-Queue leer | **ja** |
| `BLOCKED` | Engine hat über die Inbox gefragt, wartet auf User-Antwort | **ja** (Antwort kommt als Pending-Msg) |
| `PAUSED` | User hat explizit pausiert | nein |
| `SUSPENDED` | System hat angehalten (Cascade, Pod-Shutdown, Lease-Verlust) | nein |
| `CLOSED` | Terminal | (terminal) |

`closeReason` (Beifeld zu `CLOSED`): `DONE` (Goal erreicht), `INCOMPLETE` (ohne Goal terminiert, z.B. Tool-Iterations-Budget aufgebraucht), `STOPPED` (User/Parent-Stop über `engine.stop`), `FORCE` (Force-Stop: `CLOSED` off-lane geschrieben, kein `engine.stop` — der Schnitt, siehe [session-lifecycle §12.1](session-lifecycle.md)), `STALE` (Version-Mismatch, hängt), `ARCHIVED` / `USER_DELETE` / `ABANDONED` / `AUTO_CLOSE` (Session-Kaskaden, siehe [session-lifecycle §3](session-lifecycle.md)). Audit-Info, kein Verhalten.

`PAUSED` und `SUSPENDED` haben gleiches Wakeup-Verhalten (kein Auto), aber unterschiedliche Auslöser und Resume-Trigger — siehe [session-lifecycle §3](session-lifecycle.md).

**Pause ist eine Anforderung, kein Quittungsbeleg.** Sie läuft über zwei
Kanäle, und nur einer ist prompt: das Halt-Flag (`requestHalt`) wird
synchron geschrieben und ist das, was ein Engine-Loop-Kopf mitten im Turn
liest — daran hängt, dass ESC *innerhalb* des laufenden Turns wirkt. Der
Statuswechsel auf `PAUSED` ist dagegen ein Lane-Task und landet erst am
nächsten sicheren Boundary, also nach dem aktuellen Modell-Call.

**Niemand wartet auf diesen Lane-Task.** Die Lane, auf die man warten würde,
ist konstruktionsbedingt die beschäftigte — deswegen wurde ja pausiert. Der
Aufrufer ist immer ein Request-Thread (WS-Frame, REST), und gemessen waren
das 70 s an einem einzigen Modell-Call, die die ganze WS-Verbindung
mitgerissen haben ([live-ws §7.1a](live-ws.md)). `pausedProcessNames` in der
Antwort nennt also, was *angefordert* wurde; wer den gelandeten Zustand
braucht, hört auf den `ENGINE_PAUSED`-Progress-Ping.

`INIT` ist transient: nur `engine.start()` ist im Status `INIT` erlaubt; alle anderen Lifecycle-Calls in `INIT` → 409.

### Session als Owner

In v1 gilt: **ein Think Process gehört zu genau einer Session**. Die Session ist Owner:

- `ThinkProcessDocument` trägt `sessionId` als Pflichtfeld.
- Die Liste aller Processes einer Session wird per Session-Query ermittelt.
- Session-Close (siehe [session-lifecycle §9](session-lifecycle.md)): alle non-`CLOSED`-Processes laufen über `engine.stop` und gehen auf `CLOSED` mit `closeReason=STOPPED`.
- Die Session erbt den `projectId` — der Process liegt damit implizit auch im Projekt-Scope (für Memory-Kaskade).

**Nicht in v1:** Umhängen eines Processes auf eine andere Session (z.B. auf eine event-driven Session zur Fernsteuerung eines Denkprozesses ohne lokalen Client). Die Architektur blockt das nicht grundsätzlich — das Feature kommt in v2 (siehe offene Punkte).

---

## 6. Suspend-Kaskade und Client-Fingerprint

### Disconnect-Verhalten und Suspend-Kaskade

Was bei Client-Disconnect passiert, hängt am typed Property `onDisconnect` der Session (`SUSPEND` / `KEEP_OPEN` / `CLOSE`), nicht direkt am Profile. Das Profile speist nur die Defaults beim `session-create` über das Recipe — zur Laufzeit liest die Lifecycle-Maschine ausschließlich die Property. Konsolidierte Übersicht in [session-lifecycle §5 + §8](session-lifecycle.md); hier die Auswirkungen für Engines:

| `onDisconnect` | Bei Disconnect | Engine-Auswirkung |
|---------|----------------|-------------------|
| `SUSPEND` | Session → `SUSPENDED` (Cascade), `suspendCause=DISCONNECT` | Alle non-`CLOSED`-Processes → `SUSPENDED`; `engine.suspend(process, ctx)` auf jeder Lane. |
| `CLOSE` | Session → `CLOSED` direkt | Alle Processes → `CLOSED` mit `closeReason=STOPPED`; `engine.stop(process, ctx)` auf jeder Lane. |
| `KEEP_OPEN` | Session bleibt `OPEN` | Engines laufen weiter. Ein späteres `SUSPENDED` kommt nur über die Idle-Detection ([session-lifecycle §7](session-lifecycle.md)). |

`SUSPENDED` bedeutet: keine neuen Lifecycle-Aufrufe mehr. Ein gerade laufender Aufruf läuft bis zum nächsten sicheren Punkt zu Ende (Lane-Boundary, nächste Task-Grenze).

Beim Resume der Session (neuer Client-Bind oder Manual-Resume, [session-lifecycle §10](session-lifecycle.md)) gehen alle Processes zurück auf `IDLE` — vorbehaltlich der Fingerprint-Policy unten. `IDLE` ≠ automatisches Weiterlaufen: der nächste Turn startet erst, wenn die Pending-Queue eine Message trägt (Auto-Wakeup) oder durch explizites `process-resume`. WLAN-Flackern soll keinen Process hin- und herwackeln lassen.

### Client-Fingerprint

Client-seitige Tools (Shell, Filesystem, Git) greifen auf **einen konkreten Rechner in einem konkreten Arbeitsverzeichnis** zu. Wenn sich zwischen Suspend und Resume der Client-Kontext ändert, zeigen laufende Tool-Referenzen (z.B. „analysiere `./paper.pdf`") ins Leere oder — schlimmer — auf eine ganz andere Datei gleichen Namens.

Die Session speichert deshalb beim erstmaligen Client-Bind einen **Fingerprint**:

- `machineId` — stabiler Gerät-Identifier (OS-seitig abfragbar)
- `workingDir` — absoluter Pfad, in dem der Client gestartet wurde
- optional: `userHome`, OS-Username

Beim Resume prüft Brain den neuen Fingerprint gegen den gespeicherten:

| Fall | Policy |
|------|--------|
| **identisch** | Normales Resume. Alle Processes gehen aus `suspended` in `ready`. |
| **`machineId` unterschiedlich** | Resume verweigert (HTTP 409 bzw. WS-Fehlercode). Client muss eine neue Session anlegen. Die alte Session bleibt `suspended` und ist vom ursprünglichen Client wieder aufnehmbar. |
| **gleiche Maschine, anderer `workingDir`** | Resume möglich, aber Processes bleiben in `suspended` und bekommen das Flag `contextDrift=true`. Der User entscheidet pro Process explizit: `resume` (auf eigene Verantwortung), `stop`, oder `reset` (Process löschen / neu starten). |

Hintergrund der milderen Policy bei `workingDir`-Wechsel: der User könnte denselben Client bewusst in einem anderen Unter-Arbeitsverzeichnis öffnen, ohne dass die laufende Analyse betroffen wäre. Die Entscheidung liegt beim User, nicht beim System.

**Offen erkannt:** Client-Kontext-Drift ist nicht vollständig lösbar. Dateien auf dem Client können zwischen Suspend und Resume verschoben, umbenannt, gelöscht, geändert werden — ohne dass Brain davon etwas mitbekommt. Die Fingerprint-Policy adressiert nur den groben Fall „anderer Ort". Feinere Invalidierung (z.B. Hash pro referenzierter Datei) bleibt v2+.

---

## 7. Konkrete Think Engines

### `ford` — minimaler Chat (Walking Skeleton)

Zwei Köpfe, kein Hirn. Minimale Chat-Engine: User-Message → LLM → Antwort. Keine Tools, kein Memory, keine Orchestrierung. Zweck: erste Implementierung, die das ganze Think-Engine-Framework End-to-End validiert. Bleibt danach als Debug-/Smoke-Test-Engine in der Registry.

Bis Arthur produktionsfähig ist, ist Ford der **Default** für Interactive Sessions (über Setting `session.defaultChatEngine`).

Siehe **[ford-engine](ford-engine.md)**.

### `arthur` — Session-Chat (reaktiv, mit Tools)

Die Ziel-Default-Engine des Session-Chat-Process. Reaktiv: hält den Chat mit dem User, orchestriert Worker-Processes über Tool-Calls (`process.start`, `process.steer`, `process.stop`), erreicht nie `done`.

Siehe **[arthur-engine](arthur-engine.md)** — enthält gleichzeitig die konkrete Framework-API (Interface, Context, SteerMessage, Pending-Queue, Persistenz-Integration), an der sich alle Engines orientieren.

### `marvin` — Deep-Think (dynamischer Task-Tree)

Asynchroner Tree-Runner: persistenter, dynamisch wachsender Task-Tree (PLAN/WORKER/USER_INPUT/AGGREGATE-Knoten). Synchroner Worker-Pattern (Marvin treibt Worker-Lane direkt, liest strukturiertes JSON-Output, routet). User-IO erfolgt indirekt — Marvin reicht via `summarizeForParent` an Arthur weiter, der entscheidet ob Inbox-Item.

Siehe **[marvin-engine](marvin-engine.md)**.

### `vogon` — Strategy-Runner (deterministische Multi-Phasen-Choreographie)

Liest YAML-Strategies (Bundled in `strategies.yaml`, später auch Tenant/Project-Mongo) und fährt sie phase-by-phase ab. Pro Phase: Worker-Spawn (Recipe-driven, synchron) → optionaler Inbox-Checkpoint → Gate-Auswertung → nächste Phase. State persistent in `engineParams.strategyState`, brain-restart-safe. v1: lineare Phasenliste, AND/OR-Gates. v2: Loops, Forks, Escalations, Bounds.

Siehe **[vogon-engine](vogon-engine.md)**.

### `zaphod` — Multi-Head-Council (horizontale Multi-Sicht)

Mehrere unabhängige Köpfe (jeder ein Ford-Sub-Process mit eigener Persona) bearbeiten dieselbe Frage; ein Synthesizer-LLM-Call kombiniert die Antworten zu einer einzigen Empfehlung mit Konsens / Differenzen / Schluss. v1: nur `council`-Pattern, sequentielle Köpfe, direkter Synthesizer-LLM-Call. v2: parallele Köpfe, weitere Patterns (`debate`, `generator-critic`, `branch-and-vote`).

Siehe **[zaphod-engine](zaphod-engine.md)**.

### `deep-think` — batch-artige Tiefenanalyse (historisch)

Erste Skizze einer LLM-generierten Task-Baum-Planung. Wurde durch `marvin` abgelöst — `marvin` ist die konkrete Implementierung dieses Patterns. Eintrag bleibt für Historie der Vision; siehe `marvin-engine.md` für den Stand-der-Dinge.

Referenzen: [vision §6 Denk-Engine](vision.md), [workflows](workflows.md), [brainstorming think flow](../reference/brainstorming think flow.md) (historisch).

### `agrajag` — Tool-Health-Diagnose (Service-Engine)

Erste Service-Engine (siehe §7b). Diagnostiziert mehrdeutige Tool-Fehler, klassifiziert sie, schreibt den Tool-Health-State in `tool_health`. Spawn ist nicht User-getrieben sondern aus einem `AgrajagChecker` im Tool-Dispatch-Pfad oder per System-Event-Queue. Zwei-Schichten-Modell — der synchrone Checker macht 80–90 % der Klassifikation programmatisch ohne LLM, nur mehrdeutige Fälle landen bei der LLM-Engine.

Siehe **[agrajag-engine](agrajag-engine.md)** und **[tool-availability](tool-availability.md)**.

### Ableitungen bestehender Engines (Forks)

Neben neuen Algorithmen gibt es **Ableitungen**: eine Engine, die den
Algorithmus einer anderen erbt und nur an benannten Nahtstellen abweicht —
etwa `trillian-worker` und `trillian-head`, beide `extends FrankieEngine`.
Die Regel „neue Fähigkeit = Recipe, nicht Engine" gilt weiter; ein Fork ist
die Ausnahme für genau das, was ein Recipe nicht kann: die Konsequenz eines
Ausgangs (`_terminate` parkt statt zu schließen), die Tool-*Mitgliedschaft*
und Engine-Rollen, das Rendering und die Persistenz von Steer-Messages, ein
Engine-Prompt, der dem der Basis widerspricht. Die Basis-Engine dokumentiert
ihre Nahtstellen und Ableitungen in ihrer Spec (Frankie:
[frankie-engine](frankie-engine.md) §11.4).

### Weitere — nicht verbindlich

Die Registry öffnet den Weg für weitere Algorithmen. Konkrete Namen und Spezifikationen kommen erst, wenn wir sie tatsächlich bauen — **nicht vorwegnehmen**. Brainstorming-Richtungen (keine Zusage): leichtere Varianten ohne Iteration, Multi-Perspektiv-Varianten mit mehreren Rollen, strikt template-getriebene Varianten ohne LLM-Planung.

---

## 7a. Hierarchie-Rolle: Top-Level vs. Sub — eine Recipe-Eigenschaft

Engines sind **generisch nestbar**. Ein konkreter Prozess hat eine **Hierarchie-Rolle** (Top-Level oder Sub), aber die liegt **nicht im Engine-Code**, sondern wird durch das *Recipe* bestimmt, mit dem der Prozess gespawnt wurde.

**Konkret:**

| Komponente | Trägt was |
|---|---|
| **Engine-Code** | Algorithmus + Default-Tool-Pool (`allowedTools()`). Weiß **nicht**, ob der laufende Prozess top oder sub ist. Keine `if(parentProcessId == null)`-Logik. |
| **Recipe** | Konfiguration eines Use-Cases: Prompt + Param-Defaults + `allowedToolsAdd`/`allowedToolsRemove`. Macht aus einer Engine entweder einen Top-Level- oder einen Sub-Prozess. |
| **Spawner** | Wählt das passende Recipe für den Spawn-Kontext (Session-Bootstrap → `arthur`-Recipe; Vogon-Phase → ein Sub-Recipe). |

**Die zentrale Konsequenz: User-IO-Tools (`inbox_post` etc.) gehören in Top-Level-Recipes — nicht ins Engine-Default.**

Heute existiert genau ein Top-Level-Recipe (`arthur`) — sein Engine `arthur` hat `inbox_post` im Default-Pool, sein Recipe-Prompt ist auf User-Chat ausgerichtet. Andere Engines (`marvin`, `ford`, ggf. `vogon`) haben `inbox_post` *nicht* im Default-Pool; ihre Default-Recipes (`marvin`, `ford`, `marvin-worker`) sind sub-orientiert.

**Künftige Erweiterungen ohne Engine-Code-Änderung:**

```yaml
# Sub-Variante einer heute top-level-Engine:
- name: arthur-sub
  engine: arthur
  promptPrefix: |
    Du bist ein Sub-Arthur unter einem Vogon. Dein Ergebnis fließt
    zurück zu deinem Aufrufer. Du redest NICHT direkt mit dem User.
  allowedToolsRemove: [inbox_post]

# Top-Level-Variante einer heute sub-orientierten Engine:
- name: vogon-cron
  engine: vogon
  promptPrefix: |
    Du bist ein automatischer Workflow-Runner ohne User-Chat. Lege
    am Ende ein OUTPUT_TEXT-Inbox-Item mit deiner Synthese an.
  allowedToolsAdd: [inbox_post]
```

Der Engine-Code muss dafür nichts wissen — er hat seinen Default-Pool, das Recipe modifiziert ihn, der `ContextToolsApi` filtert Tool-Aufrufe gegen den effektiven Pool. Wer nicht im Pool steht, kann's nicht aufrufen, fertig.

**Projekt-Bindung: Sub-Prozess vs. Engine-Confinement.** Ein Sub-Prozess
(mit `parentProcessId`) bleibt bei projekt-adressierten Tools in seinem
geerbten Projekt — ein halluziniertes `projectId` wird still umgebogen
(`EddieContext.resolveProject`), ein Schutz gegen Halluzination. Strenger ist
die Engine-Eigenschaft **`ThinkEngine.confinedToOwnProject()`** (seit
2026-10-14): eine Vertrauensgrenze für Prozesse, die im Auftrag Dritter
handeln (der Trillian-Gesprächskopf spricht mit einer externen Gegenstelle
mit den Rechten des Trillian). Ein fremdes `projectId` wird **abgelehnt**
(„out of reach") statt umgebogen — sonst meldet das Modell das fremde Projekt
als leer —, und ein per Id geladenes Dokument muss im eigenen Projekt liegen
(`EddieContext.requireReadableById`).

**Was über die Hierarchie nach oben fließt:**

Egal an welcher Stelle ein Prozess steht: wenn er auf einen terminalen Status wechselt (`DONE`, `BLOCKED`, `STOPPED`, `FAILED`), wird sein **Parent** über einen `ProcessEvent` benachrichtigt. Den Inhalt des Events liefert die Engine selbst über den Hook:

```java
default ParentReport summarizeForParent(
        ThinkProcessDocument process, ProcessEventType eventType);
```

Default produziert eine generische Status-Zeile. Engines, die ein eigenständiges Endergebnis synthetisieren (Marvin's Tree-AGGREGATE, Vogon's Phasen-Synthese), überschreiben den Hook und liefern den echten Inhalt — `humanSummary` (Markdown für LLM-Konsum) plus optionalen `payload` (strukturiert für Workflow-Orchestratoren).

`ParentNotificationListener` ruft den Hook bei jeder relevanten Status-Transition. Top-Level-Prozesse (kein Parent) ignorieren das Signal — sie haben dafür User-IO-Tools im Pool und nutzen die direkt (z.B. Arthur `inbox_post` mit der Faustregel im Recipe-Prompt: bei substantiellen DONE-Reports ein Inbox-Item, bei Quick-Lookups nur Chat).

**Damit ist beliebige Verschachtelungstiefe rekursiv konsistent**: Arthur → Vogon → Marvin, Arthur → Vogon → Arthur-Sub → Ford, alles mit derselben Mechanik.

---

## 7b. Service-Engine-Topologie

Neben Top-Level- und Sub-Prozessen (§7a) gibt es eine dritte Topologie: **Service-Engines**. Sie sind keine eigene Klassenhierarchie und kein neues Interface — sondern eine Kombination von Recipe-Markern und Spawn-Mechanik, die zusammen einen anderen Lebenslauf ergibt als ein User-Worker.

### Worker vs. Service — die Achse

| Aspekt | Worker (z.B. Ford als Sub) | Service (z.B. Agrajag) |
|---|---|---|
| Wer triggert den Spawn? | Eine User-Engine via `process_spawn` | System-Event, AgrajagChecker im Dispatcher, oder REST-Endpoint |
| Wartet ein Caller auf das Ergebnis? | Ja — Parent-Engine bekommt `ParentReport` | Nein — Ergebnis ist Side-Effect (Doc-Update, Inbox-Item) |
| Output-Pfad | `ProcessEvent` an Parent | Doc-Update + optional Inbox-Item |
| Owner-Session | Parent's User-Session | System-Session pro Projekt mit `system: true`, `userId: _system` |
| User-Visibility | Indirect (über Parent im Chat) | Versteckt — nur über Inspector / Admin-UI |
| Lifecycle | abhängig vom Task | spawn-per-task, kurz |

Beide Topologien teilen sich denselben Engine-Lifecycle-Kontrakt (§3). Eine Service-Engine ist in jedem strukturellen Sinn eine reguläre Think Engine; was sie zur „Service"-Engine macht, ist die Trigger- und Owner-Seite plus die Recipe-Marker unten.

### Recipe-Marker

Service-Engines deklarieren sich im Recipe:

```yaml
agrajag:
  engine: agrajag
  category: service                   # UI-Filter, Session-Listing skip
  roles: [tool-prober, tool-health-writer]
  ...
```

- `category: service` schaltet UI- und Listings-Filter ein (Process taucht nicht in der User-Process-Liste auf; Session ist `system: true`).
- `roles: [...]` sind Audience-Tags, die mit `requiresEngineRoles` in Tool-Manifesten matchen — Service-Engines bekommen Spezial-Tools sichtbar, die anderen Engines nicht zur Verfügung stehen.

### Engine-Rollen als Audience-Filter

Tool-Manifeste können `requiresEngineRoles: [...]` deklarieren. Der Manifest-Builder filtert beim Tool-Listing pro Engine — Tools, deren Rollen nicht von der Engine getragen werden, sind im Manifest unsichtbar. Damit sind LLM-facing Spezial-Tools (Tool-Health-Schreiber, Audit-Read-APIs, Repair-Aktoren) **auch dann sicher**, wenn eine Engine sie via Name kennen würde — sie existieren für sie schlicht nicht.

Plus ein orthogonaler `safety`-Marker (`SAFE_PROBE` vs. `MUTATING`), den eine Engine bei Bedarf hart enforcen kann (Agrajags Probe-Turn lässt nur `SAFE_PROBE`-Tools zu).

### System-Session-Bootstrap

Service-Engines leben in einer System-Session pro `(tenantId, projectId, serviceName)`:

- `userId: _system`, `displayName: _<service>`, `system: true`.
- Lifecycle-Properties: typisch `onIdle: SUSPEND`, kurzer `idleTimeoutMs` (z.B. 5 min), `onSuspend: KEEP`.
- Bootstrapping läuft analog zum Scheduler-Pattern — lazy beim ersten Auftrag oder eager beim Project-Bring auf dem hostenden Pod.
- User-Context-Threading: der Spawn-Auftrag trägt `originatingUserId`; der Service-Process wird mit diesem User im `ThinkEngineContext` instanziiert (relevant für Tools wie Agrajags `tool_probe_as_user`).

### Wer kommt sonst noch?

Agrajag ist die erste konkrete Service-Engine. Im Adams-Universum bereits benannt und absehbar als gleicher Engine-Typ:

- **Frankie** — generischer Pi-style Executor-Engine, aktiv (siehe [frankie-engine](frankie-engine.md)). Bisher mit User-spawnbarem `coding`-Recipe; geplante Service-Recipes: `frankie-repair` (MCP-Reconnect, Token-Refresh-Trigger; Rollen: `tool-health-writer`, `repair-actor`), `frankie-fook-upstream` (GitHub-Ticket-Worker).
- **Prak** — Audit-Engine (Read-Scan über Tool-Calls + Anomaly-Detection). Rollen: `audit-reader`, `audit-writer`.
- **Agrajag** — Failure-Tracking (kategorisiert wiederkehrende Engine-Failures). Rollen: `audit-reader`, `failure-tracker`.

Die hier definierte Infrastruktur (Queue mit Coalescing, System-Session-Bootstrap, Engine-Rollen, `category: service`) ist generisch für alle vier auslegt — siehe [agrajag-engine §12](agrajag-engine.md).

---

## 8. Client-Sicht

- **Process-Erstellung** (WS): Client schickt Goal + `thinkEngine` (Name aus Registry). Implizit gebunden an die aktuelle Session. Default, wenn `thinkEngine` nicht angegeben: `deep-think`.
- **Process-Liste**: pro Session abrufbar; jeder Process trägt Status, Goal, Think-Engine-Name, letzter Task, ggf. `contextDrift`-Flag.
- **Discovery**: ein Endpoint (`GET /think-engines` oder WS-Handler `thinkengines-list`) liefert verfügbare Registry-Einträge (`name`, `title`, `description`, `defaultSettings`) für Auswahl-UIs.
- **Lifecycle-Commands**: der Client schickt high-level Commands (`process-create`, `process-start`, `process-pause`, `process-resume`, `process-steer`, `process-stop`, `process-reset`) — das Brain löst sie in Lifecycle-Aufrufe der Think Engine auf.

---

## 9. Beziehung zu Workflows

Workflows (Task-Baum-Templates, siehe [workflows](workflows.md)) sind **orthogonal** zu Think Engines. Ein Template instanziiert einen vorbefüllten Task-Baum — welche Think Engine diesen Baum dann ausführt, ist eine separate Auswahl beim Process-Start.

In v1 wird jeder Template-Start mit `deep-think` ausgeführt. Später können Templates optional eine Think Engine vorschreiben (z.B. „dieser Workflow verlangt den `debate`-Algorithmus"), das ist aber nicht v1-Scope.

---

## 10. Offene Punkte

- **Kein Laufzeit-Wechsel der Think Engine:** ein Process kann nicht seine Think Engine wechseln. Wenn das je anders wird, ist das ein Versions-Bump mit Migrations-Story.
- **Entfernte Registry-Einträge:** was passiert, wenn ein persistierter Process `thinkEngine=x` hat, aber `x` nicht mehr in der Registry steht? Default: Process geht in `stale`, kein Fallback-Algorithmus.
- **Session-Ende-Policy für Processes:** werden Processes bei Session-Close auf `stopped` gesetzt oder mit-gelöscht? Details pro Policy (Timeout-Cleanup, User-Close, Admin-Force) präzisieren, wenn Cleanup gebaut wird.
- **Process-Umhängen (v2):** Umhängen eines Think-Process auf eine andere Session, inkl. Autonomous Session zur Fernsteuerung eines Denkprozesses ohne lokalen Client. Heute nicht, Architektur blockt es nicht.
- **Feinere Fingerprint-Invalidierung:** pro-Datei-Hash oder Git-HEAD als zusätzliche Fingerprint-Komponente. v2, wenn sich zeigt, dass `machineId + workingDir` nicht reicht.
