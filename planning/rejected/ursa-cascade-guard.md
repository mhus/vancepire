# Ursa Cascade Guard — Kaskaden-Schutz für Hook-getriggerte Ketten

> **Status: VERWORFEN — wird nicht umgesetzt (2026-06-29).** Ein
> Prototyp (CascadeContext + Guard am `UrsaHookDispatcher` + Spawn-Vererbung)
> wurde gebaut und wieder zurückgerollt. Grund: Der Guard ist nur ein
> **vollständiges** Sicherheitsnetz, wenn der Cascade-Kontext durch **jeden**
> Träger reist — Recipe-Spawn, Script (JS in-JVM + Python-Subprocess),
> Workflow-Run, Inbox-Item **und** das Document-Event. Der gebaute Prototyp
> deckte nur den Recipe→Process-Pfad ab; alle anderen Kanten (insb. Scripts)
> blieben Löcher. Ein Sicherheitsnetz mit bekannten Löchern ist keins.
> **Konsequenz (User-Entscheidung):** Statt den Guard vollständig zu bauen,
> wird der **auslösende Risiko-Pfad nicht gebaut** — siehe
> `specification/public/ursahooks.md`
> §3: ein `document.*`-Change-Hook wird **bewusst nicht** eingeführt, weil die
> Flip-Flop-Gefahr besteht und sich kein praktikabler Gegenmechanismus
> (Stack-Trace / Cascade-Guard) sinnvoll über alle Träger umsetzen lässt.
> Dieses Dokument bleibt als **Analyse-Archiv** stehen (warum welche Optionen
> verworfen wurden).
>
> Schutzmechanismus gegen unkontrollierte, hook-getriggerte Rekursion
> (Flip-Flop / unendliche Kaskaden), wenn Document-Writes künftig Scripts
> und Engines auslösen. Ursprüngliche Idee-Skizze:
> `../../instructions/archive/process-stacktrace.md`
> (dort „UrsaStacktrace" genannt — die JSONL-Stream-Idee daraus ist
> **verworfen**, siehe §7).
>
> **Vision.** Wenn ein Document-Save einen Hook auslöst, der ein Script
> startet, das wieder Documents anpasst, die wieder Hooks auslösen … muss
> das System an einer wohldefinierten Stelle **stoppen**. Der Guard trägt
> einen minimalen Kaskaden-Kontext durch die Ausführungskette und bricht
> am Hook-Fire ab, bevor eine weitere Runde startet — fail-closed, ohne
> neue Infrastruktur.

---

## 1. Warum

### 1.1 Der Use Case (Workbook-Dynamik)

In Workbook-Documents (Notion-artig, `kind: workpage` / `app: workbook`)
soll mehr **Dynamik** möglich werden: Records ändern → speichern → ein
hook-getriggertes Script läuft → aktualisiert andere Records → … ggf. mit
LLM-Magie dazwischen (Zusammenfassungen, Ableitungen). Im Zweifel entsteht
ein **Flip-Flop**:

```
document.updated (daten/quellen)
  → hook → script → doc_write("canvas/views/chart")
    → document.updated (canvas/views/chart)
      → hook → script → doc_write("canvas/views/text")
        → document.updated (canvas/views/text)
          → … (∞)
```

Das muss verhindert werden — ohne legitime, terminierende Ableitungsketten
(DAG: A → B → C, jeder ein anderes Doc, konvergiert) zu killen.

### 1.2 Entscheidender Befund: die Kaskade existiert HEUTE NICHT

Verifiziert am Code (2026-06-29):

- **Kein `document.*` → Hook-Fire-Pfad.** `UrsaHookDocumentListener`
  (`UrsaHookDocumentListener.java:36-63`) reagiert auf
  `RoutedDocumentChangedEvent`, steigt aber für **alles außerhalb
  `_vance/hooks/...` sofort aus** (`:38-40`) — er macht nur
  Registry-Reload der Hook-*Definitionen*, **feuert keine Hooks**.
- **Hooks feuern nur auf 3 Events** (`UrsaHookEventName.java:13-37`):
  `process.completed`, `process.failed`, `inbox.item.created`.
  `session.*`, `insight.saved`, `relation.created` sind reserviert,
  ohne Listener.
- **Publisher von `UrsaHookFireableEvent`:** nur
  `UrsaHookProcessLifecycleListener` (`:68-69`) und
  `UrsaHookInboxLifecycleListener` (`:62-64`).

> **Konsequenz:** Das Flip-Flop-Szenario aus §1.1 ist ein **noch nicht
> gebautes Feature**. Es entsteht erst mit einem neuen
> `DOCUMENT_UPDATED`/`DOCUMENT_CREATED`-Hook-Event. **Dieser
> Document-Trigger ist ein eigenes Feature und nicht Teil dieses
> Dokuments** (User-Entscheidung 2026-06-29). Dieses Doc spezifiziert nur
> den **Guard-Mechanismus** — generisch, sodass der Document-Trigger (wie
> auch die bestehenden Lifecycle-Hooks) ihn beim Hinzukommen einfach
> nutzt. Der Guard ist damit **kein Retrofit in den Trigger**, sondern
> liegt unter dem Choke-Point, den jeder Hook-Fire ohnehin passiert.

### 1.3 Latente Kaskade schon heute

Auch ohne Document-Hooks gibt es bereits eine ungebremste Schleife:
`process.completed`-Hook → spawnt Recipe/Process → der completed →
`process.completed` feuert wieder → Loop. Der Tiefen-Check am Hook-Fire
(§4) bremst das mit, unabhängig vom Document-Feature — der Guard hat also
**eigenständigen Wert**.

---

## 2. Warum kein „Stacktrace" und kein Counter

Zwei Begriffe aus der Diskussion, bewusst verworfen bzw. präzisiert:

- **Kein JVM-Call-Stack / ThreadLocal.** Die Kette ist **nicht** ein
  synchroner Aufruf-Stack. `UrsaHookDispatcher` ist `@Async` auf einem
  bounded 4-Thread-Pool (`UrsaHookDispatcher.java:71,74`) — der Hook
  feuert auf einem **anderen Thread** als der auslösende Write. Ein
  ThreadLocal überlebt das **nicht mal in einem Pod**. Und cross-pod
  (`DocumentChangeRouter` self/remote/broadcast) ist es ohnehin weg.
  → Der Kontext muss als **Daten** durch die bestehenden Träger reisen.

- **Kein reiner Counter (auch kein Redis-TTL-Counter).** Ein Zähler
  unterscheidet nicht **legitimen Fan-out** (1 Save → 12 abhängige
  Records, fertig) von **Flip-Flop** (A→B→A→B…). Der getragene
  **Touched-Doc-Stack** kann das: „Ziel-Doc in dieser Kaskade schon
  N-mal geschrieben" ist das präzise Flip-Flop-Signal und greift bei
  Schritt 2–3, nicht erst beim Tiefen-Limit. Ein Counter wirft genau
  diese Information weg.

- **Warum der Stack bei LLM zwingend ist.** Die billige erste Bremse
  (Content-Hash: gleicher Output → kein Write → Kaskade stirbt) greift
  bei reinen, konvergierenden Ableitungen. Sobald aber eine LLM-
  Zusammenfassung im Spiel ist, ist der Output **nie** zweimal
  byte-identisch → Content-Hash konvergiert nie → nur der Stack stoppt.

---

## 3. Der getragene Cascade-Kontext

Ein kleines, unveränderliches Kontext-Objekt, das durch die Kette wandert:

| Feld | Zweck |
|---|---|
| `cascadeId` | identifiziert eine Kaskade ab ihrer Auslöse-Aktion (trennt parallele Kaskaden) |
| `depth` | Anzahl **automatischer Hook-Kanten** seit dem Ursprung (Backstop) |
| `frames` | kompakter Stack: pro automatischer Kante `{ source, targetDoc }` — für Flip-Flop-Erkennung; bounded durch `maxDepth` |

**Ursprung (`depth = 0`, frische `cascadeId`):** jede Top-Level-Aktion —
User speichert, LLM schreibt, Scheduler feuert. Nur Folge-Arbeit erbt.

### 3.1 Träger (Hops existieren, Fracht ist neu)

Die Wege existieren bereits, tragen unsere Daten aber noch nicht:

| Hop | Stelle | Änderung |
|---|---|---|
| Hook-Event → Action-Params | `UrsaHookDispatcher.withEventInParams()` (`:216-242`, `event`-Key) | Kontext mit anhängen |
| Action → Script | `ScriptRunEnvironmentBuilder` (`:64-80`, ENV-Vars) | neues `VANCE_CASCADE`-Token; Script gibt es beim REST-Callback zurück |
| Document-Write → Event | `DocumentChangedEvent` (`DocumentService.java:3040-3076`) | **❗ echte Lücke:** Event trägt heute nur Addressing (tenant/project/path/documentId), **nicht** `WriterIdentity` und keinen Kontext → Feld ergänzen, auch über `/internal/document/changed` cross-pod |
| Spawn-Vererbung (persistiert) | `ThinkProcessDocument` neben `parentProcessId` (`:229`), gesetzt in `SpawnActionExecutor` (`:166`) | Kontext-Feld; vererbt beim Spawn |

### 3.2 Persistenz: nur teilweise nötig

| Zweig | Träger | Persistenz? |
|---|---|---|
| reiner Script-Hook (Hauptfall) | Event-Payload → ENV → DocumentChangedEvent-Feld | **Nein** — alles in-flight, nie geparkt |
| LLM-/Recipe-Spawn | `ThinkProcessDocument`-Feld | **Ja** — Process geht durch die Lane-Queue, pausiert, schreibt evtl. Stunden später; Event + Thread sind dann weg |

> **Falsches Vehikel — `MemoryDocument`** (`MemoryDocument.java:59-102`):
> separate Collection (`memories`), feuert keine Events, ist
> prozess-intern ephemer. Der Cascade-Kontext ist kein „Gedächtnis eines
> Prozesses", sondern die Linie quer über viele Scripts/Prozesse/Events.
> Anderer Scope.

---

## 4. Der Check — eine Stelle

**Choke-Point:** `UrsaHookDispatcher.runOne()` (`:92-144`), **vor**
`actionRegistry.execute()` (`:137`). Jede Iteration jeder hook-getriggerten
Schleife läuft hier durch — eine Prüfung hier deckt die ganze Klasse ab.

Prüfung gegen den aus dem Event geerbten Kontext:

1. **Flip-Flop:** `targetDoc` kommt in `frames` schon ≥ N-mal vor
   (N = 2 oder 3, vergebend gegen legitimes Doppel-Schreiben) → Abbruch.
2. **Backstop:** `depth >= maxDepth` (z.B. 50) → Abbruch.

Abbruch = `MaxCascadeDepthException` (Name final tbd), Hook feuert **nicht**,
Eintrag ins `eventLogService` mit Outcome. Kein weiterer Write, kein weiterer
Trigger.

### 4.1 Nur automatische Kanten zählen

`depth`++ **nur an der automatischen Hook-Kante** (Hook feuert von selbst
wegen eines Events). **Nicht** bei explizitem, vom LLM/User entschiedenem
`process_create`. Sonst killt der Guard legitime tiefe Workflows
(Marvin-Task-Tree, Trillian cross-project, bewusste Multi-Agent-Läufe) —
die haben eigene Limits. `frames` sammelt nur hook-getriggerte Kanten.

### 4.2 Zwei-Schicht-Terminierung

| Schicht | fängt | Mechanismus |
|---|---|---|
| Content-Hash | gutartige, konvergierende Ableitungen (DAG) | identischer Write → kein Event → natürliches Ende (Short-Circuit existiert konzeptuell schon, vgl. `documents-channel`) |
| Stack-Guard | pathologische, nicht-konvergierende Fälle (Zyklus + LLM) | §4 |

---

## 5. Phasen

| Phase | Inhalt | Eigenschaft |
|---|---|---|
| **1 — der Fix** | getragener Kontext (`cascadeId` + `depth` + `frames`) über die Träger aus §3.1; Check in `runOne()` (§4); ENV-Weitergabe an Scripts | fail-closed, **keine neue Infra** |
| **2 — Observability (optional, später)** | Micrometer-Tracing + OTel-Bridge, `cascadeId` **als** `traceId` wiederverwenden, Span pro Hook/Script → Tempo/Jaeger + Loki-Korrelation | best-effort, fail-open ist hier ok |
| **3 — bei Bedarf** | Gesamt-Fan-out-Budget via `traceId`/`cascadeId`-Store (Redis, TTL) | nur wenn Breite (nicht Tiefe) ein echtes Problem wird |

> **Warum nicht Tracing/Baggage als Träger des Guards (verworfen für
> Phase 1):** Baggage ist **fail-open** — fällt ein Hop aus, ist der
> Zähler weg und der Guard lässt durch. Ein Safety-Mechanismus darf nicht
> von Best-Effort-Telemetrie abhängen. Außerdem summiert Baggage Fan-out
> nicht (nur per-Linie), und die Touched-Doc-Liste passt schlecht in
> header-basiertes Baggage. Tracing ist heute **nicht** im Stack (nur
> Micrometer-**Metrics** + Prometheus) → wäre eine ganze neue Säule, nur
> um einen Integer zu transportieren, den wir über die ohnehin
> angefassten Träger fail-closed mitschicken können.

---

## 6. Offene Entscheidungen

1. ~~Scope dieses Specs~~ — **entschieden (2026-06-29):** der
   `DOCUMENT_*`-Hook-Trigger kommt als **eigenes Feature**; dieses
   Dokument beschreibt nur den generischen Guard. *(geschlossen)*
2. **`maxDepth`-Wert** und **Flip-Flop-`N`**: konkrete Defaults +
   Konfigurierbarkeit (Setting-Cascade?). Tiefe muss großzügig sein, weil
   der Flip-Flop-Check die eigentliche Arbeit billig macht.
3. **Exception-Name + Surfaces:** wie wird der Abbruch nach außen sichtbar
   (Event-Log-Outcome, Inbox-Item an den Owner, Notify)?
4. **Bewusste Abwägung Phase 1:** depth/frames werden fail-closed über
   `DocumentChangedEvent` + ENV getragen — bestätigen, dass wir das eine
   neue Feld auf `DocumentChangedEvent` (und `/internal/document/changed`)
   akzeptieren.

---

## 7. Verworfen

- **JSONL-Stream `_vance/traces/_stream.jsonl`** (Original-Idee): geteilter
  Stream über alle Kaskaden, Tiefenprüfung via `items.length` →
  (a) misst Stream-Länge statt Kaskaden-Tiefe, (b) `length ≠ depth`,
  (c) `list_get`→check→`list_append` ist ein TOCTOU-Race,
  (d) `_vance/traces/...` würde selbst `document.updated` feuern (Publish-
  Filter ist „nur `_vance/...` minus `_vance/logs/...`") und sich selbst
  triggern. Der Debug-Wert (Pfad/Timing/Quelle) wandert nach Phase 2
  (echtes Tracing) bzw. ins Event-Log.
- **`MemoryDocument` als Speicher** — falscher Scope (§3.2).
- **OTel/Baggage als Guard-Träger in Phase 1** — fail-open (§5).

---

## Referenzen

- `../../instructions/archive/process-stacktrace.md` — Original-Idee-Skizze
- `planning/archive/brain-hooks.md`, `planning/archive/hook-trigger-unification.md` — Hook-System-Kontext
- `specification/document-change-events.md` — `DocumentChangedEvent` / Router / Dispatcher
- `specification/public/app-workbook.md`, `specification/public/doc-kind-workpage.md` — der Use-Case-Kontext (Workbook-Dynamik)
