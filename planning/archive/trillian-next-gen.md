# Trillian Next-Gen — Identität, Home und Arbeitsweisen

> Status: **UMGESETZT** (P1–P8 am 2026-10-04, Validierung und Nacharbeit am
> 2026-10-08). Verbindliche Produktreferenz ist
> `specification/public/trillian-engine.md` (§6c Termine/Ziele, §6d
> Sessions, §6e operator, §8 Bootstrap, §9 Lebensende, §10b Pods); dieses
> Dokument ist ab hier Design-Historie. Implementierungsstand und
> Abweichungen: `readme/trillian-next-gen.md`.

---

## 0. Auslöser

Analyse-Fragen des Users, in deren Verlauf das Zielbild entstand:

- „Wie erledigt Trillian-User seine Dinge — direkt oder via Worker-Sessions?"
- „Wozu der eigene User, wenn unter ihm keine Session gespawnt wird?"
- „Trillian ist ein User. Der läuft im User-Home, nicht irgendeines Projekts."
- „Sollte Trillian nicht ein *User* sein, der Dinge tut, die ihm aufgetragen
  wurden?"

Der Leitsatz, auf den die Diskussion konvergiert: **Trillian ist ein User wie
jeder andere — eigenes Home, eigene Identität, Aufträge angenommen und
erledigt. Die Control-Session ist nur *ein* Kanal zu dieser Identität, nicht
die Identität selbst.**

## 1. Bestandsaufnahme — was schon da ist

Nicht neu bauen, sondern an vorhandene Nahtstellen andocken:

| Baustein | Stand | Stelle |
|---|---|---|
| Identität | Service-Account `_trillian-<nature>-<instance>`, Session-Owner der User-Loop-Session | `TrillianSessionBootstrapper` §8 |
| Zwei-Session-Paar | Control (Mensch, Chat) + User-Loop (Account, headless, `system=true`) | trillian-engine.md §3 |
| Arbeit | Worker-**Prozesse** via `cross_process_create` — in der eigenen Session, mit `process.projectId`-Override aufs Ziel-Projekt | §7, §12 (`newContext`) |
| Rechte | Bootstrap-Grant ADMIN auf genau das Control-Projekt; Cross-Projekt per `user_project_request` (WRITER, Admin-Genehmigung via Inbox), fail-closed | §8 Schritt 1b, §13 |
| Aufträge | `task_enqueue` → Engine-Inbox → `task_complete`/`task_failed`/`task_needs_input`; `//trillian`-Commands als deterministischer Kanal | §6, §6a |
| Behavior | `TrillianNature`-SPI (Prompt-Addenda, Turn-Hooks, Attribute, `selfCheckFindings`), Recipe-Familie `trillian-<n>` / `trillian-user-<n>` / `trillian-worker-<n>` | §2, §4 |
| Session-Tools (eingehend) | `trillian_session_create` / `trillian_session_send` — externe Engines öffnen/sprechen Trillian-Sessions | §6 |
| Persistenz | Nature `adam`: Attribute/Journal als `_vance/trillian/<account>.yaml` **im Control-Projekt** | trillian-nature-adam.md §3 |
| Lifecycle | Session-Ende = Account-Tod (Revoke → Delete), Archivierung behält Account; Attribute reisen per `carriedWorkerAttributes` | §9, §9a |
| User-Pflege | `user inspect|delete|rename` inkl. Hub-Handler (`HubProjectUserDataHandler`), `TrillianProjectDataHandler` (Project-Delete), `TrillianAccountUserDataHandler` (Delete-Blocker) | user-maintenance.md |
| Hub-Muster | `_user_<login>`-Projekt pro Account (`HomeBootstrapService`), podless | eddie-engine.md §2.3/2.4 |

## 2. Befunde — die Diskrepanzen

### 2.1 Oberfläche trägt den Charakter, Identität die Arbeit

Die Control-Session ist als *Management-Ebene* eingeführt, die User-Loop als
*Identität*. Aber der Charakter steckt in der Oberfläche: §10a rendert die
Attribute auf **beide** Seiten (Control-Prompt *und* User-Prompt, per
Peer-Lookup) — ein Symptom dafür, dass Identität und Oberfläche auseinander-
fallen und per Hand wieder zusammengeklebt werden. Ziel: Identität = User
(Account, Dauer, Persona, Rechte); alles Sichtbare sind **Kanäle** zu dieser
Identität (Control-Chat, Projekt-Sessions), und die Persona steckt in der
Identität, nicht im Kanal.

### 2.2 Trillian hat kein Home

`HomeBootstrapService.ensureHome` provisioniert pro Account ein Hub-Projekt
`_user_<login>` — aber nur bei Login (Menschen) oder lazy bei Session-Create
gegen den Hub-Namen. Service-Accounts loggen sich nie ein, der
Trillian-Bootstrap ruft `ensureHome` nie auf: **kein `_user_<trillian>`
existiert** (trillian-engine.md §13 listet es als offen, adam-Spec §3 ebenso).
Folge: Session, Grant und Attribut-Datei hängen am **fremden** Control-Projekt,
und ein Trillian stirbt faktisch mit diesem Projekt
(`TrillianProjectDataHandler`). Das widerspricht dem Leitsatz aus §0.

### 2.3 Die Podless-Gleichung ist über den Namen implementiert

`ProjectService.isPodless(name)` = `name.startsWith("_")`. Die Eigenschaft
heißt aber eigentlich **„hat eine WS-Anbindung"** („live pod-locally on
whichever brain process the user's WS lands on", eddie-engine.md §2.4) — und
die Namens-Regel trifft sie nur zufällig korrekt für Menschen:

- **Eddie läuft im `_user_*`-Hub** (Widerlegung von „kein Lauf in podless
  Projekten"): er ist WS-ankergebunden und reaktiv — sein Taktgeber ist der
  anwesende Mensch.
- **Trillian-User-Loop ist headless und selbstweckend** (`TrillianHeartbeatTick`
  scannt `findRunningByHomeNode(selfNode)`, daemon-style `onIdle: NONE`).
  Podless = kein `homeNode` = wird nie geweckt; der Bootstrap weist deshalb
  podless Projekte ab (`TrillianSessionBootstrapper` Schritt 0, WARN).

Präzise Regel: **kein *selbstgetakteter* Lauf in podless Projekten.** Für
einen dauerhaften Trillian muss die Gleichung korrigiert werden (siehe D2),
nicht Trillian aus dem Home vertrieben.

## 3. Zielbild

```
Identität:  _trillian-<name>  (User; Home = _user_<trillian-name>)
            Dauer: Lebensdauer der Control-Session (D1 entschieden); Persona/Attribute/Journal im Home
            Rechte: Home = eigenes (ACL-Owner), Arbeitsprojekte = freigegeben
                    (user_project_request → Admin-Genehmigung, fail-closed)

Kanäle:     Control-Chat          — Management/Dialog mit dem Menschen (EIN Kanal)
            Session in Projekt B  — Aufenthalt, solange dort Arbeit ist
            Session in Projekt C  — Aufenthalt / Beobachtung

Arbeit:     Prozesse in der jeweiligen Projekt-Session (Worker etc.)
            oder direkte Tool-Calls — je nach Arbeitsweise (§5)
Aufträge:   task_enqueue/Inbox heute; langfristig generische User-Inbox
            (Maximegalon-Threads, Mention-Routing)
```

**Granularitäts-Regel:** *Session = „Trillian ist in diesem Projekt anwesend"*
(adressierbar, konversativ, über mehrere Aufträge hinweg) — *Prozess =
„Trillian produziert etwas"* (Task, DONE, weg). Nicht Session pro Task —
das hat trillian-engine.md §7 zu Recht verworfen.

**Control-Session als Anker** (D1, Merksatz 2026-10-04): „deshalb heißt es
ja auch Control-Session — alle anderen Sessions sind **fluid**.“ Sie entstehen
bei Bedarf und werden ersetzt, nicht gepflegt; die Control-Session ist der
Anwesenheits-Wille des Menschen und damit die Lebensdauer des Trillian.

## 4. Anforderungen

### 4.1 A1: Control-Session als Auftritt der Identität

> Anforderung des Users 2026-10-04: „Ich möchte die Control-Session so
> umstellen, dass sie die **Identität** von Trillian ist. Ich spreche dort
> direkt mit Trillian — nicht ‚ich schicke das an Trillian in einer Queue',
> sondern ‚ich merke mir das für später'. Und ‚was machst du gerade?' zeigt,
> was der User-Loop gerade tut. Damit haben wir echte User-Interaktion.“

Übersetzt: die Control-Session soll vom **Interface zur Identität** zum
**Auftritt der Identität** werden — der operative Schnitt von Befund 2.1.
Bewusst im heutigen Zwei-Session-Paar machbar, ohne D3 anzufassen:
Control = Auftritt, User-Loop = Identität.

| # | Anforderung | Heute | Urteil |
|---|---|---|---|
| **R1** | **First-Person-Stimme**: der Chat spricht *als* Trillian (Persona, Rufname), nicht als Gatekeeper mit einem „Worker“ | `trillian-control-prompt.md` ist dispatcher-geformt („a chat host paired with a worker“, „You are the gatekeeper, not the worker“, `Queued (taskId=…)`) | **Prompt** — Rewrite des Control-Prompts; Nature-Addendum liefert Persona/Rufname |
| **R2** | **Auftragsannahme als Zusage**: „merke ich mir“ statt „an die Queue gestellt“ | `task_enqueue` = „delegate a confirmed task … quote the taskId“ | **Prompt + Tool-Descriptions** — die Tool-Strings in `trillian/tools/*.java` formen den LLM-Duktus mit; `task_enqueue` wird semantisch „noted“, die `taskId` wird Metadaten statt Rede. Mechanik bleibt Inbox (`user_clear` = „vergiss das“) |
| **R3** | **Zustands-Transparenz**: „was machst du gerade?“ zeigt die *laufende* Arbeit des User-Loops | `user_status` liefert nur Status + Inbox-Tiefe + Account-Name | **Code** (einziger echter Baustein): Activity-Snapshot — Loop-Status, laufende Worker mit Zielprojekt/Alter (hat `//trillian info` schon), ChatLog-Verlauf, aktueller Task; für „in diesem Moment“ ein sticky `statusLabel` (`status.set`/`status.clear` aus engine-commands), das der Loop nach jedem Schritt publiziert |
| **R4** | **Ergebnisse als Plauderei im selben Kanal**: „Übrigens, das ist fertig“ statt Event-Report | `task_done` → Control-Wakeup → Zusammenfassung existiert | **Prompt** (Phrasierung; Mechanik ist da) |

**Ehrlichkeits-Regeln** (die bestehende Prompt-Sektion „Saying a thing
happened“ ist genau wegen dieses Risikos da):

- Der Auftritt darf nur wissen, was das Snapshot-Tool **diesem Turn**
  liefert — „was machst du gerade“ wird nie aus dem Transkript erfunden.
- „Ich merke mir das“ darf nicht über die Haltbarkeit lügen: die Inbox ist
  Mongo-persistent, `user_clear` verwirft aber „gemerktes“ — „vergiss das“
  muss weiter `user_clear` auslösen.
- Die `//trillian`-Ebene bleibt die deterministische Management-Schicht
  (trillian-engine.md §6a) — Persona-UX schluckt sie nicht.
- Kein Zusammenlegen der Engines — R1–R4 sind ohne D3 machbar.

**Aufwand:** R1/R2/R4 = Prompt-Rewrite + ~10 Tool-Description-Strings;
R3 = neues Read-only-Tool `user_activity` (Daten sind da,
`TrillianCommandHandler` rendert sie schon) + optional die Loop-seitige
`statusLabel`-Publikation im Nature-Hook.

### 4.2 A2: Modell-Gate für die User-Loop-Identität

> Anforderung (2026-10-04): „Beschränkung wie bei Wowbagger auf Modelle,
> die erlaubt sind.“ Präzisierung: „hier geht es nur um die Trillian User
> Identity Session, da diese ggf. teuer ist soll sie einschränkbar sein,
> z.B. auf self-hosted Modelle. Sollte pro Trillian im `_user_...` als
> Setting angelegt werden. Default aus project/tenant cascade oder `*`.
> Hier entspannte Policy, aber möglich machen.“

Wowbagger-Mechanik (Allowlist + Pattern-Match), bewusst **entspannter**
konfiguriert (D8 entschieden):

- Setting **`trillian.allowed-models`** — CSV mit `*`-Wildcards gegen
  `providerInstance:modelName` **und** den bloßen Modellnamen (geteilter
  Helper aus `WowbaggerPoolService.modelApproved`).
- **Auflösung über die Settings-Cascade mit Hub-Ebene:**
  `_user_<trillian>` (hier pinnt der Operator pro Trillian, z.B. nur
  self-hosted) → Projekt → Tenant → **Default `*` (alles erlaubt)**.
  Kein Fail-Closed wie bei Wowbagger — die Policy ist entspannt, aber
  möglich.
- **Gate nur die User-Loop-Identity-Session** (der teure Dauerläufer),
  geprüft beim Start/Rebuild des Loops: verweigertes Modell = Loop
  startet nicht, klare Meldung mit dem erlaubten Set. Control und
  Worker werden nicht geprüft.
- Gelesen **ohne** think-process-Scope — ein `setting_set` darf sich
  nicht selbst freigeben (Eigenschaft aus Wowbagger übernommen).
- Offen: wer schreibt das Setting (Operator-UI / Admin) — kein
  LLM-Zugriff empfohlen.

### 4.3 A3: Modell-Auflösung über die Cascade (Nature/Rolle)

> Anforderung (2026-10-04): „Modell laden aus Cascade von Nature … also
> z.B. `trillian-admin`, `trillian`, … (ist ggf. schon so).“

**Ist schon so — strukturell.** `AiModelResolver` löst eine Spec wie
`default:analyze,default:fast` als **Alias-Comma-Cascade** auf: das erste
Element, dessen Alias konfiguriert ist, gewinnt; Aliases liegen in
Settings (`ai.alias.<prefix>.<rest>`), die Auflösung läuft über die
Settings-Cascade (`processId`/`projectId` → `_user_<acc>` → Projekt →
`_vance`), Fallback `ai.default.provider`/`ai.default.model`. Neue
Cascade-Mechanik braucht es also **nicht** — nur eine Namenskonvention:

| Prozess | Rezept-Spec (Vorschlag) | Operator pinnt per Setting |
|---|---|---|
| Control | `trillian-admin:analyze,trillian:analyze,default:analyze,default:fast` | `ai.alias.trillian-admin.analyze` |
| User-Loop | `trillian-<nature>:analyze,trillian:analyze,default:analyze,default:fast` | `ai.alias.trillian-adam.analyze` |
| Worker | dieselbe Spec-Familie in `trillian-worker-<n>` | `ai.alias.trillian-adam.analyze` o.ä. |

Damit greift die volle Hierarchie (Nature → Trillian-Familie → System-
Default) und — dank `_user_<acc>`-Ebene in der Cascade — später auch
pro Trillian-Instanz (P4). Namenskonvention final entscheiden: D9.

### 4.4 A4: Scheduling-Dokumente (dauerhafte Termine)

> Anforderung (2026-10-04): „Erweiterung um scheduling documents in
> `_user_.../....` — im Loop werden Dokumente gescannt und geschaut, ob
> ein Event erreicht wurde, das abgearbeitet werden soll + Tool zum
> Schreiben, im Grunde wie das `wakeup_in`-Tool.“

Das schließt eine **dokumentierte Lücke**: `wakeup_in` ist in-memory
(trillian-engine.md §6: „ein Brain-Neustart verwirft geplante Wakeups
spurlos … nicht für eine stehende Agenda über Tage“).

**Umsetzung über den Self-Check** (Korrektur 2026-10-04): Die Termine
leben als Dokumente und werden **im Self-Check des User-Loops gescannt**
— **nicht** als eigene Runs über den Ursa-Scheduler. Ursa
(`specification/public/scheduler.md`) feuert *Prozesse* (Recipe-/Workflow-
Runs in `_ursascheduler_*`-System-Sessions); Trillian braucht Events
**in seinen eigenen Turns**. Träger-Mechanik ist die vorhandene:
`TrillianHeartbeatTick` + `selfCheckFindings(loop)` → `<self-check>`-Block
→ Abarbeitung im selben Turn (das `[inbox_unread]`-Muster).


**Mechanik-Befund (2026-10-04):** Der Self-Check-Wakeup läuft **nicht**
über Ursa — `TrillianHeartbeatTick` ist ein Spring-`@Scheduled`-Scan
(60 s, nur `findRunningByHomePodId(selfPodId())`), der Termin lebt in
`engineParamOverrides` (`trillianNextWakeupAt`/`trillianWakeupStep`,
Leiter 10/20/40/60 min ± 20 % Jitter, Nachtsperre), gefeuert wird ein
ExternalCommand `trillian_self_check` mit `PARAM_FINDINGS` in die Inbox
des Loops. Aber der Termin *ist* ein Scheduler-Eintrag in Maskierung —
genau das A4-Konzept „Wakeup mit selbst aktualisiertem `due`“, nur
unsichtbar. Daraus:

- **A4 = derselbe Scan, sichtbar:** interner Wecktermin und User-Termine
  werden in einem Rutsch geprüft (eine Dokument-Familie, ein Scanner, ein
  Findings-Block); der Self-Check ist der *selbstgeschriebene* Termin.
- **D2 sitzt am Scan:** `findRunningByHomePodId` ist die Stelle, die den
  Home-Pod braucht („drei Pods wecken dreimal“). Ursa-Muster als Vorbild:
  Claim pro (Loop, Slot) statt Projekt-Scan → Takt ohne Home-Pod.
- **Ursa als Taktgeber** (jedes `arm()` = `at:`-One-Shot) wäre möglich,
  bräuchte aber „feuern → bestehenden Prozess steuern“ (Ursa spawnt
  Runs) und würde die Leiter in Doc-Schreibvorgänge verlagern. **Bleibt:**
  Tick + Claim-Muster, Ursa nur Referenz.
**Ein Konzept:** jedes Scheduling-Dokument ist ein **dauerhafter Wakeup
mit selbst aktualisiertem `due`**:

- **`due`** — nächster Fälligkeitszeitpunkt (absolut). Der Scanner prüft
  nur `due <= now`; er kennt keine Wiederholungslogik.
- **`next`** (optional) — Regel für den übernächsten Termin (`every` ≥ 5m
  oder grobes cron). Nach dem Abarbeiten wird `due` daraus neu berechnet
  **und ins Dokument geschrieben**. Ohne `next` = Single Wakeup → `done`
  (oder gelöscht).
- **`label`**, **`payload`**/Anweisung; gemeinsam `enabled`, `lastRun`.
  `every` < 5 Minuten wird **abgelehnt** (Tool-Fehler).
- **Catch-up (D10):** ergibt sich aus der Mechanik — `due` wird beim
  Abarbeiten **ab jetzt** neu berechnet (`next(now)`): versäumte Termine
  materialisieren sich nie und stauen sich nicht auf, der fällige Eintrag
  feuert spätestens beim nächsten Scan und reiht sich neu ein. One-Shot
  ohne `next` = genau ein Termin → einmal **nachholen**. Kein Flag.

Dokumente liegen im Home unter `_user_<trillian>/_vance/scheduler/…`
(ein Lookup-Helper kapselt den Ort — vor P4 ggf. im Control-Projekt).
Tools `schedule_add` / `schedule_update` / `schedule_remove` /
`schedule_list` schreiben sie (Schreib-Tool analog `wakeup_in`).

**Übergabe in den Loop** (die eigentliche Idee): Java entscheidet nur
*dass* (trivialer `due`-Vergleich im Scan), der **Loop analysiert
*was***. Fällige Einträge gehen als **anstehende Events** in seinen
nächsten Turn: ein `<self-check>`-Block mit `[schedule_due]`-Findings
(Handle, `label`, `payload`) — alle fälligen in **einem** Block, nicht in
Einzel-Wakeups. **Feuern = Übergeben** wie `[inbox_unread]` („genau
einmal informiert“): `lastRun` setzen, `due` berechnen, einmalig
übergeben.

**Was wir vom Ursa-Scheduler mitnehmen** (Semantik-Referenz, **nicht**
Ausführungsweg): durable One-Shot-Marker (`OneShotFireDocument`:
„feuert genau einmal, auch über Crashes“ → `lastRun`/`done`), Overlap-`skip`
(kein Doppelt-Abarbeiten bei laufendem Turn), `at`/`cron`-
Schema-Konvention, TZ-Behandlung. Komplementär — nicht A4: wer für
einen Trillian prozess-artige Läufe will (Recipe-Runs), nutzt den
Ursa-Scheduler direkt (`scheduler_set`, `runAs: _trillian-…`).

**Zeit-Genauigkeit:** Resolution = Scan-Raster (≤ 5 Minuten, getrennt von
der gestaffelten Selbst-Prüfungs-Cadence); fällig heißt „beim ersten
Scan nach Fälligkeit“, Drift erlaubt.

**Abgrenzung zu `wakeup_in`:** bleibt das billige in-memory-Werkzeug für
Minuten-Skalen im laufenden Betrieb; die Scheduling-Dokumente sind die
Variante, die einen Neustart überlebt.

Offen: **Catch-up** (D10) — dieselbe Frage wie scheduler.md §12.3
(„Notification-Hook für `at`-Catch-up“); eine Regelung dort deckt beides.

### 4.5 A5: Autonomer Betrieb — das `boring`-Event

> Anforderung (2026-10-04): „Damit ist es auch möglich, Trillian autonom
> arbeiten zu lassen? Wir brauchen nur in einer Nature die Self-Findings
> so anpassen, dass es auch ein ‚boring'-Event gibt?“

**Ja — der Nahtpunkt stimmt.** `selfCheckFindings(loop)` entscheidet vor
jedem Turn in Java, ob ein Weckruf einen Turn bekommt (adam-Spec: „eine
leere Liste verwirft den Weckruf und armiert neu“). Eine Nature, die bei
Stille ein `[bored]`-Finding liefert, macht aus dem Trillian einen von
selbst losgehenden Agenten — **ohne Engine-Änderung**. Material liefert der
Identity-Rahmen (D1 + Home + A4-Schedules): Persona, Journal, Termine.

Aber ein Finding allein reicht nicht — drei Sachen gehören zur Doktrin:

1. **Wann ist „boring“?** Die Stille-Messung hat der Tick schon: seine
   gestaffelte Cadence („zurückgesetzt auf die erste Stufe, sobald etwas
   Echtes passiert“). Die Nature feuert `[bored]` bei erreichter
   Stille-Schwelle — mit **Cadence-Floor** (z.B. ≥ 1h), Bored nie im
   Minuten-Takt.
2. **Woran arbeiten?** Ein Bored-Turn ohne Inhalt ist nur Reflexion.
   Strukturierte Pflichten deckt A4 ab; für offene Initiative braucht es
   **standing goals** — Vorschlag `goals.yaml` im Home, gleiche
   Dokument-Familie wie A4 (Attribute sind Persona, keine Ziele). Das
   Finding trägt Kontext: letzte Aktivität, offene Schedules/Threads,
   Ziele.
3. **Kosten-Disziplin.** Der Empty-Discard ist eine bewusste
   Kostenentscheidung („kostet ein untätiger Trillian eine Abfrage und
   keinen Token“ — deshalb wurde Selbst-Standby nicht gebaut). `[bored]`
   führt Leerlauf-Tokens *bewusst* ein: Floor, sauberes Turn-Ende bei
   „nichts zu tun“, A2-Modell-Gate gilt, **opt-in pro Nature** (eine
   Watchdog-Nature bleibt beim Empty-Discard).

**Bewertung:** reine **Nature-Arbeit** (Findings-Policy + Prompt-Doktrin +
`userPromptAddendum`); neu ist nur `goals.yaml` als Dokument — geteilter
Dokument-Layer mit A4.
### 4.6 A6: Ausgehende Session-Tools (Geschmacksrichtung 2)

> Anforderung (2026-10-04): „Wenn Trillian andere Sessions aufmachen und
> steuern soll, ist es dann nicht sinnvoll, dafür auch Tools zu haben?
> Sonst geht das ja nicht.“

Richtig — Geschmacksrichtung 2 lebt oder fällt mit der Tool-Surface.
Die **eingehende** Richtung gibt es als Werkzeug (`trillian_session_create`
/
`trillian_session_send` — externe Engines sprechen Trillian-Sessions an);
das ausgehende Gegenstück ist dieser Baustein. Role-Gate `trillian-user`
wie `cross_process_create`.

| Tool | Semantik |
|---|---|
| `session_open(projectId, recipe, purpose, firstMessage?)` | Öffnet eine Session im Ziel-Projekt **unter der eigenen Identität** (Owner = `_trillian-*`) mit dem dort üblichen Recipe (z.B. `arthur`) — Trillian tippt wie ein User in seinem Projekt-Chat. `enforce(START)` wie `cross_process_create`, fail-closed. Rückgabe: `sessionId` + erste Antwort |
| `session_send(sessionId, message)` | Spricht eine bestehende Session an — **asynchron**: die Antwort kommt als `<session-reply>`-Event |
| `session_read(sessionId, since?)` | Chat-Verlauf der Ziel-Session lesen (Muster `process_history_text` / `peer_read_chat_memory`) |
| `session_list()` | Eigene offenen Projekt-Sessions: Projekt, Recipe, Alter, letzte Aktivität |
| `session_close(sessionId)` | Beendet den Aufenthalt (Idle-Close machts ohnehin) |


**Geltungsbereich (D6 entschieden): nur eigene Sessions.** `session_send`
/
`session_read` / `session_close` wirken ausschließlich auf Sessions, die
dieser Trillian selbst geöffnet hat (Owner = `_trillian-*`). Fremde
Sessions sind unantastbar — die Tools steuern den eigenen Aufenthalt,
nicht die Arbeit anderer.
**Vertragspunkte, die das Tool-Design mitmachen muss:**

1. **Reply-Korrelation:** Ask↔Reply über Turns — `<session-reply …>` wird
   gerendert und persistiert wie `<worker-reply>` (trillian-engine.md §10);
   die A1-Ehrlichkeitsregel gilt („sessionId aus dem Tool-Result, nie aus
   dem Transkript“).
2. **Lifecycle in Java:** Lease pro (Trillian × Projekt), Idle-Close — das
   LLM sagt `session_open`, nicht „manage Session 4711“.
3. **Rechte:** START-Gate + `user_project_request` wie heute; eine Session
   in Projekt B ist Anwesenheit, kein Rechte-Sprung.
4. **Antwort-Kultur:** `session_send` ist async; ohne Antwort nach Timeout
   → Eskalation an Control (Analogie `task_needs_input`), nie endloses
   Warten im Turn.
5. **Wer antwortet:** die Engine des Ziel-Projekts (Recipe-Argument,
   z.B. dessen `arthur`) — genau das ist der Punkt von GR2: Fähigkeiten
   des Projekts erben statt eigene Tools mitzuschleppen.

**Drei Vertragspunkte zur Sichtbarkeit** (Anforderung 2026-10-04):

> „Sessions sollen immer ‚shared' sein, damit da auch mal jemand reinsehen
> kann. Sie sollen irgendwie markiert sein, dass sie von einem Trillian
> sind — ggf. schon im User ersichtlich?! Wenn ‚shared', kann es sein,
> dass immer ‚@ai' mitgesendet werden muss — klären — das sollte dann
> intern automatisch passieren.“

1. **Immer shared — zum Mitarbeiten, nicht nur zugucken.** `session_open`
   legt die Session **immer** mit `allowMultipleClients=true` an —
   Project-Sessions haben den Default schon, der Tool-Vertrag pinnt ihn
   explizit und erlaubt dem LLM kein Umflippen auf private. Ein Mensch kann
   joinen, mitschreiben, die History lesen — Roster und Sender-Identity
   machen daraus ein gemeinsames Arbeitsturn (Trillian rendert als
   `_trillian-*`, Menschen als sie selbst). Dieselben Mention-Regeln
   gelten für alle. **Nicht** `system=true` — sonst filtert die UI die
   Session, und Mitarbeit setzt Sichtbarkeit voraus.
2. **Markierung.** Strukturell ist sie da: Owner =
   `_trillian-<nature>-<instance>` (`SessionDocument.userId`), im Chat
   rendert die Sender-Identity (`applySenderPrefix`) den Namen — sichtbar
   *im Verlauf* und *in der Session-Liste*. Empfehlung: **kein neues
   Feld**, UI-Badge aus „Owner ist Service-Account“ ableiten (wie das
   👥-Icon für shared); optional `displayName`-Präfix „Trillian: 
   <purpose>“.
3. **`@ai`-Automatik.** Die Mention-Pflicht ist real:
   `addressedToAgent = !collabActive || ChatMentionParser.isAddressedToAgent(content)`
   (multi-user-sessions.md §2). Sobald ein Mensch in der geteilten Session
   ist, erreichen Messages ohne `@ai`/`@vance` den Agenten **nicht**.
   `session_send` **prependet `@ai ` automatisch** (interner Auto-AI wie
   beim Client; solo unnötig, aber unschädlich — die Regel „garantiert
   adressiert“ ist einfacher als „nur wenn collab“). `@no`-Escape ist
   Client-Sache und gilt nicht für Tool-Sends.
**Kollaborationsstärke entscheidet die Nature selbst** (Entscheidung
2026-10-04): **keine** Recipe-Konfiguration, sondern ein Hook der
`TrillianNature` — die abgeleitete Klasse darf den Mode **fixieren** oder
pro Aufruf nach Purpose/Projekt wählen:

- `TrillianNature.sessionCollab(context)` → `JOIN | WATCH | SOLO`;
  Default in `TrillianNatureBase` (Vorschlag: `watch` — transparent, aber
  ruhig; eine kollaborative Nature überschreibt mit `join`).
- `session_open` befragt die aktive Nature beim Invoke — **kein**
  `collab`-Parameter für das LLM („der Turn wählt nicht“).
- Vorteil: pro Aufruf variierbar (kollaborativer Auftrag = `join`,
  Hintergrund-Monitor im selben Projekt = `watch`), und die Doktrin sitzt
  dort, wo jede Nature-Doktrin sitzt: in der abgeleiteten Klasse.

| Mode | Verhalten | Für wen |
|---|---|---|
| `join` | shared + Menschen schreiben mit + Rückfluss als Events zum Loop (Punkt 4) | Projekt-Begleiter, Berater |
| `watch` | shared + zugucken erlaubt, **kein** Rückfluss, keine Chat-Wakeups | Watchdog/Operator |
| `solo` | private Arbeitsraum | Sonderfälle |

**Nicht** Nature-Sache: die `@ai`-Automatik (Korrektheit, keine Doktrin)
und die Markierung (strukturell). Die Kosten-Disziplin von Punkt 4 gilt
in `join`, `watch` spart sie sich ganz.
4. **Mitarbeit fließt zurück.** Ohne Rückfluss ist „mitarbeiten“ ein
   Monolog: Messages von Menschen in einer Trillian-Projekt-Session
   erreichen den Projekt-Agenten wie jede User-Message, aber **Trillian
   muss sie bemerken**. Vorschlag: sie laufen als Events zum Loop
   (`<session-message>`, Muster `<session-reply>`) — mit
   Kosten-Disziplin wie A5: **gebündelt pro Turn**, kein Wakeup pro
   Message. Trillian reagiert per `session_send` oder arbeitet weiter;
   der Mensch sieht beides im selben Verlauf. Damit wird die Session zum
   gemeinsamen Arbeitsraum: Mensch + Trillian steuern gemeinsam die
   Projekt-Engine (die kollaborative Form von GR2).
**Bewertung:** neu ist die Ausrichtung auf *fremde Sessions* + die
Reply-Events; Transport und Session-Mechanik existieren. Voraussetzung D1
(Identität), am besten nach P4 (Home) — Umsetzung in P8.
## 5. Zwei Geschmacksrichtungen der Arbeit

Beide sinnvoll, **von Nature zu Nature handelbar** (User-Entscheidung
2026-10-04). Die dritte Position (Worker) existiert bereits und ist 1 mit
Auslagerung:

| | **1 — Operator** (direkt) | **1b — Worker** (heute) | **2 — Botschafter** (chat-chat) |
|---|---|---|---|
| Handwerkszeug | eigene Content-Tools (`doc_*`, `file_*`, `exec_*`, `foreign_*` mit `projectId`) | Worker-Rezepte `trillian-worker-<n>` (voller Toolset + `trillian_done`) | keine Content-Tools — `session_open` / `session_send` / `session_read` |
| Wer arbeitet | Trillian selbst | eigener Prozess, eigene Identität | die Agenten des Zielprojekts (dortiger Arthur, dessen Worker) |
| Stärke | schnell, billig, deterministisch | parallel, lange Tasks, DONE-Kultur | erbt Fähigkeiten/Skills/Kits des Projekts; Dialog + Anwesenheit |
| Grenze | „soweit es die Tools hergeben" | Session-Grenze heute die eigene | Antwort-Kultur, Timeouts, Stille-Post-Risiko |

**Zuordnung:** Recipe legt die **Tool-Surface** fest
(`trillian-user-<n>` mit `allowedToolsAdd`/`-Remove`), die **Nature** die
Doktrin (Prompt + Turn-Hooks). **Der Turn wählt nicht** — ein LLM, das pro
Turn entscheidet, *wie* es arbeitet, ist die Komplexitätsfalle. Beispielhaft:
PR-Watchdog = 1, Projekt-Begleiter = 2, Research-Auftrag = 1b.

**Geschmacksrichtung 2 ist das ausgehende Gegenstück** zu den vorhandenen
eingehenden `trillian_session_create`/`trillian_session_send` — dieselbe
Bauform, andere Richtung. Transport gibt es (`EngineMessageRouter` cross-pod,
`process_steer`, `peer_read_chat_memory`); neu sind: Session-Create in fremdem
Projekt (dasselbe fail-closed `enforce(START)`-Gate wie `cross_process_create`,
inkl. `user_project_request`) und die **Reply-Korrelation** über Turns — das
Muster `<worker-reply …>` / persistierte ProcessEvents (trillian-engine.md §10) wandert 1:1 auf
`<session-reply …>`. Ohne Timeout-/Eskalations-Disziplin (analog
`task_needs_input`) hängt der Loop an schlafenden Ziel-Arthurs.

## 6. Offene Entscheidungen

| # | Frage | Optionen | Empfehlung |
|---|---|---|---|
| **D1** | **Dauer/Lifecycle** — Wann endet ein Trillian? | **entschieden (2026-10-04): Lebensdauer = Control-Session.** Control-Ende (close/delete) entfernt den Trillian vollständig — Account, Grants, Home inkl. Schedules/Goals. Die **User-Loop-Session ist fluid und ersetzbar**: ihr Ende (closed **oder archiviert**) entfernt nichts — beim nächsten Turn wird lazy eine neue erstellt (gleicher Account via Adoption, Attribute via `carriedWorkerAttributes`-Muster). Archivieren der **Control**-Session = pausiert (Account + Home bleiben, Reaktivierung adoptiert) | Umsetzung P5; §9/§9a bleiben im Kern wie sie sind |
| **D2** | **Placement** — wer besitzt den Pod des Trillian-Homes (Lane-Owner + Wakeup)? | (a) Podless-Regel ändern · (b) Compute-Projekt neben dem Home · (c) reaktiv | **Revidiert 2026-10-13 → (a): User-Hubs (auch Trillian-Homes) haben einen Home-Pod, `ownerRequired` über einen lebenden Loop, Heartbeat weckt nur eigene Hubs; Turn-Lease bleibt. Siehe `planning/user-hub-home.md`.** Ursprünglich entschieden (2026-10-04): kein Home-Pod, kein Podless-Regel-Umbau. (1) Scan-/Wakeup-Takt **claim-basiert** (Muster `UrsaFireClaimService`, Claim pro (Loop, Slot)) statt `findRunningByHomePodId` — jeder Pod scannt, genau einer feuert. (2) **Lane = pro Turn beim claimenden Pod** (fluid wie D1, kein permanenter Owner); Podverlust im Turn → nächster Claim feuert neu (Catch-up: D10). (3) `isPodless` bleibt unverändert, `_user_*` bleibt podless. **P3 verifiziert:** Cross-Pod-Routing (`EngineMessageRouter`) trägt „Turn läuft auf dem Claim-Pod“ mit |
| **D3** | **Control-Kanal** — bleibt das Zwei-Session-Paar oder wird Trillian Teilnehmer in Sessions des Menschen (Roster, Mention-Routing, multi-user)? | (a) Paar bleibt, Control = ein Kanal · (b) Teilnehmer-Modell | **entschieden (2026-10-04): (a) — das Paar bleibt.** Es *ist* die Identitäts-Trennung (Control = Auftritt, Loop = Identität, A1), zwei Laufzeiten mit eigenen Taktgebern/Kosten, und D1 (Control = Lebensdauer, Loop = fluid) setzt zwei Sessions voraus. **(b)** bleibt als additive Evolution offen (A6-shared-Sessions decken die kollaborative Form bereits ab; Teilnahme in *fremden* Sessions ist später dazubaubar, ohne das Paar anzufassen) |
| **D4** | **Naming** — Hub des Trillian = `_user__trillian-<nature>-<instance>` (doppeltes `_`) | Hub-Namensableitung anpassen · oder so lassen | **entschieden (2026-10-04): so lassen.** Das doppelte `_` stört nicht — es markiert den technischen Charakter sogar stärker; Instanznummerierung bleibt gültig (D1: Lebensdauer = Control-Session) |
| **D5** | **Auftragsannahme** — `task_*`-Inbox oder generische User-Inbox? | (a) task_*-Inbox · (b) Maximegalon-Threads | **entschieden (2026-10-04): (a)** — `task_*`-Inbox bleibt; (b) bleibt im Zuge von D3(b) offen |
| **D6** | **Session-Tools (ausgehend)** — Baustein für Geschmacksrichtung 2 | nur eigene Sessions steuern · auch fremde | **entschieden (2026-10-04): bauen — nur eigene Sessions.** `session_open` öffnet unter eigener Identität; `session_send`/`_read`/`_close` wirken **ausschließlich auf selbst geöffnete Sessions** (Owner = `_trillian-*`) — fremde Sessions sind unantastbar. Verträge in A6, Umsetzung P8 |
| **D7** | **Granularität direkt vs. Worker** | Faustregel: klein/direkt = 1, lang/parallel = 1b | **entschieden (2026-10-04): Nature-Doktrin** — Faustregel dokumentieren, nicht engine-seitig erzwingen |
| **D8** | **Modell-Gate (A2)** — welche Prozesse, wo konfiguriert? | Gate für alle drei · nur Loop · nur Worker | **entschieden (2026-10-04): nur die User-Loop-Identity-Session** (der teure Dauerläufer). Setting **pro Trillian im Hub** (`_user_<trillian>`), Auflösung über die Settings-Cascade User → Projekt → Tenant, **Default `*`** (entspannte Policy — Einschränkung z.B. auf self-hosted Modelle möglich, aber kein Fail-Closed). Control/Worker nicht gedeelt. → §4.2 |
| **D9** | **Alias-Namenskonvention (A3)** — `trillian-admin` vs. `trillian-<nature>` vs. `trillian` | Reihenfolge der Specs; eigener Namespace für Control? | **entschieden (2026-10-04): Vorschlag aus §4.3** — `trillian-admin` (Control), `trillian-<nature>` (Loop/Worker), `trillian` (Familie) → `default`; feste Konvention, keine Sonderfälle pro Rezept |
| **D10** | **Scheduling Catch-up (A4)** — Termine, die während Downtime fällig waren | überspringen · nachholen · pro Dokument | **entschieden (2026-10-04): ergibt sich aus der `next`-Mechanik, keine Policy.** Wiederkehrend: `due` wird beim Abarbeiten **ab jetzt** neu berechnet (`next(now)`) — versäumte Termine materialisieren sich nie, es staut sich nichts auf; der fällige Eintrag feuert spätestens beim nächsten Scan und reiht sich dann neu ein. One-Shot (ohne `next`): genau ein Termin → **einmal nachholen**, weil es sonst keinen gibt. Kein `catchUp`-Flag. Entspricht scheduler.md §12.3 — dort analog |

## 7. Auswirkungen auf Bestehendes (Karte)

- `specification/public/trillian-engine.md`: §3 (Paar → Identität/Kanäle),
  §7 (Cross-Projekt: Worker-Prozess → ggf. Projekt-Session), §8 (Bootstrap:
  Hub-Provisioning statt Grant aufs Control-Projekt), §9/§9a (Lifecycle-Dauer),
  §10a (Attribute → Home statt Peer-Lookup-Doppelrender), §10b (Pod-Pinning
  via Home), §13 (Punkt „Eigenes Home-Projekt" streichen).
- `specification/public/trillian-nature-adam.md` §3: Attribut-/Journal-Lagerung
  wandert vom Control-Projekt ins Home.
- Placement/Cluster: `isPodless`-Semantik (D2), `LifecycleType.HOMELESS` nicht
  mehr hard-wired auf SYSTEM; `ProjectPlacementService.isPlaced`,
  `ProjectStartupReclaimer`, `TrillianHeartbeatTick`-Scan prüfen.
- `TrillianSessionBootstrapper` (Schritt 0 podless-Check, Schritt 1
  `ensureHome`, Schritt 1b Grant), `TrillianSessionLifecycleHook`,
  `TrillianCleanupListener`, `TrillianProjectDataHandler`,
  `TrillianAccountUserDataHandler` — Aufräum-/Schutzlogik verschiebt sich
  (Account-Lebensdauer ≠ Session-Lebensdauer).
- Settings/Skills/Cascade: die `_user_<account>`-Ebene wird für Trillian
  plötzlich real (sprache, Modelle, Persona) — bewusst als Feature.
- `user-maintenance.md`: Trillian wird regulär über User-Pfade administrierbar
  (inspect/delete/rename inkl. Hub-Kaskade — Handler existieren).
- A1 (§4): `trillian-control-prompt.md` (Rewrite), Dispatcher-Duktus in den
  Tool-Descriptions der `trillian/tools/*.java`, neues `user_activity`-Tool,
  optional `statusLabel`-Publikation im User-Loop.
- A2/A3 (§4.2/§4.3): `modelApproved` als geteilten Helper (aus
  `WowbaggerPoolService`), Setting `trillian.allowed-models` im Hub
  (Default `*`, nur User-Loop, D8); Rezept-`model`-Specs der
  `trillian-*`-Familie auf Alias-Cascade umbiegen (D9).
- A4 (§4.4): Scheduling-Dokumente + **Self-Check-Scan** (`[schedule_due]`)
  + `schedule_*`-Tools; Ursa-Scheduler nur als **Semantik-Referenz**, nicht
  als Ausführungsweg (Korrektur 2026-10-04).
- A5 (§4.5): reine Nature-Arbeit (`[bored]`-Finding in
  `selfCheckFindings`, Prompt-Doktrin); neu nur `goals.yaml` im Home
  (geteilter Dokument-Layer mit A4).
- A6 (§4.6): `session_open` / `session_send` / `session_read` /
  `session_list` / `session_close` + `<session-reply>`-Events (P8) —
  ausgehendes Gegenstück zu `trillian_session_create`/`_send`.
  Dazu: immer `allowMultipleClients=true` (nie `system=true`), UI-Badge
  aus Owner = Service-Account, `@ai`-Auto-Präfix in `session_send`.

## 8. Vorgehen (Phasen, je einzeln mit `./wb build`)

1. **P0 — Entscheidungen festlegen:** ✅ **erledigt (2026-10-04)** — D1–D10
   entschieden; Kernpunkte nach `agent/subsystems.md` übertragen (erledigt).
2. **P1 — A1 Control-Auftritt:** Prompt-Rewrite `trillian-control-prompt.md`
   (R1/R2/R4) + Tool-Descriptions umtexten; R3-Snapshot `user_activity`,
   optional `statusLabel`-Publikation im User-Loop. Unabhängig, früh wirksam.
3. **P2 — A2/A3 Modelle:** `trillian.allowed-models`-Gate **nur User-Loop**
   (Setting im Hub, Cascade User → Projekt → Tenant, Default `*`);
   Rezept-Specs auf Alias-Cascade umbiegen (D9-Konvention).
4. **P3 — Placement (D2 entschieden):** claim-basierten Scan-Tick bauen
   (Ursa-Muster, Claim pro (Loop, Slot)) inkl. Turn-Ausführung durch den
   Claimenden; Tests: genau-einmal-Wakeup bei N Pods, Podverlust im Turn;
   `isPodless` bleibt unangetastet.
5. **P4 — Home:** `ensureHome` im Bootstrap, Session ins Home umbiegen,
   Attribute/Cascade umziehen, `CrossProcessCreateTool`-Gate unverändert.
6. **P5 — Lifecycle (D1 entschieden):** Control-Ende = Trillian entfernen
   (Account, Grants, Home inkl. Schedules/Goals); User-Loop-Session fluid —
   closed/archiviert → lazy Rebuild beim nächsten Turn (gleicher Account,
   Attribute mitgenommen); optional der Tick stellt sicher, dass eine
   autonome Nature ohne Control-Turn weiterläuft; Archivieren der Control- 
   Session = pausiert.
7. **P6 — A4 Scheduling + A5 `boring`:** Dokument-Layer
   (`_user_<trillian>/_vance/scheduler/`) + `schedule_*`-Tools +
   Self-Check-Scan (`[schedule_due]`) + `goals.yaml`; A5 als Nature-Doktrin
   (`[bored]`-Finding, Cadence-Floor); D10 mit scheduler.md §12.3
   zusammenlegen.
8. **P7 — Geschmacksrichtung 1:** direkte Cross-Projekt-Tools
   (`foreign_*`-Stil mit `projectId`) als Recipe-Variante.
9. **P8 — Geschmacksrichtung 2:** ausgehende Session-Tools (A6) +
   Reply-Korrelation + Timeout-Kultur.
## 9. Verworfene Wege (Design-Historie)

- **Session pro Auftrag** (= Eddies `DELEGATE_PROJECT`): Session-Geflacker,
  bewusst verworfen (§7). Granularität: Session pro *Projekt-Aufenthalt*.
- **Arbeitsweise pro Turn vom LLM wählen:** Komplexitätsfalle; die Recipe
  legt die Tools fest, die Nature die Doktrin.
- **Hub als Session-Anker ohne Placement-Änderung:** Trillian würde nie
  geweckt (§2.3) — genau deshalb weist der Bootstrap podless heute ab.
- **Compute-Home als separates Projekt neben dem Hub:** spaltet „Home" in
  zwei Orte und widerspricht dem Leitsatz.
- **Geschmacksrichtung 2 als einzige Arbeitsweise:** verliert die billige
  Direktarbeit (Watchdogs/Triage) und macht jedes „leg die Datei ab" zum
  Dialog — zu teuer.