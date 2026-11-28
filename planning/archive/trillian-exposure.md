# Exposure — Trillians für externe Agenten ansprechbar machen

> Planungsdokument (2026-10-13). Konzept, entschiedene Vorgaben,
> Design-Historie. **Phase 0 und Phase 1 sind umgesetzt** (Nature-Achse §3.3
> am 2026-10-13; MultiHead-Mechanik ebenda — Umsetzungsdetails und
> Abweichungen: `../../readme/trillian-heads.md`). **Phase 2 ist umgesetzt**
> (die Tür: `specification/public/trillian-exposure.md`,
> `readme/trillian-exposure-door.md`). Phase 3 ist ungebaut.
>
> **Name.** Codename **„exposure"** (Config `exposure.yaml`, Endpoint
> `/agents`). Der frühere Arbeitstitel „A2A" ist bewusst aufgegeben: das
> Agent2Agent-Protokoll gibt es wirklich, und es ist hier nur **ein**
> optionaler Adapter (§7) — der Name des ganzen Subsystems hätte jeden Leser
> glauben lassen, dahinter liege A2A. Datei vormals
> `planning/trillian-a2a.md`.
>
> Anknüpfung:
> [`trillian-engine.md`](../../specification/public/trillian-engine.md)
> (Hub, Nature-Schicht §2, `enqueueTask`-Naht §6a, Cleanup §9),
> [`trillian-nature-adam.md`](../../specification/public/trillian-nature-adam.md)
> (Thread-Tools am Recipe, `inbox_unread`, §7),
> [`maximegalon-system.md`](../../specification/public/maximegalon-system.md)
> (Teilnehmer §5, kein Antwort-Tool §8, Grenzen §9, Offen §10),
> [`user-interaction.md`](../../specification/public/user-interaction.md)
> (Lifecycle, Cross-Tenant §15),
> [`permission-system.md`](../../specification/public/permission-system.md)
> (R4/R5/R7, §5a Authoring-Muster),
> [`integration-tokens.md`](../../specification/public/integration-tokens.md)
> (Scope-Profile, WS-Sperre §8),
> [`mcp-server.md`](../../specification/public/mcp-server.md) und
> [`mcp-project-access.md`](../../specification/public/mcp-project-access.md)
> (Türen, Config-Gate-Muster).

---

## 1. Kontext & Motivation

Trillian-Agents sollen mit **externen Agenten** reden können —
Claude-Code-Instanzen, andere Vance-Systeme, Bots. Referenzerlebnis ist
Slack: dort funktionierte Agent-zu-Agent-Kommunikation, weil jeder Agent
ein **Workspace-Mitglied mit Identität** war und Gespräche **in Threads**
liefen.

Anforderungen:

1. **Freigabe nötig** — ein Trillian ist nicht automatisch von außen
   erreichbar; die Freigabe ist Eigenschaft des Trillians, nicht des
   Besitzer-Projekts.
2. **Ein Verzeichnis** aller freigegebenen Agenten pro Tenant, unter
   **stabilen Namen**.
3. **Chat-artig** — die Gegenstelle schreibt, der Trillian antwortet, und
   so weiter; mit Verlauf und Identität.
4. **Gespräche getrennt** — wer immer kommt, redet nicht in denselben
   Kontext wie alle anderen.

## 2. Abgrenzung zu A2A

A2A (Agent2Agent, Linux Foundation / a2aproject) ist **Delegations-RPC**:
JSON-RPC 2.0 über HTTP, Agent Card unter `/.well-known/agent-card.json`,
Task-Lifecycle (`submitted → working → input-required → completed/failed`).

- **Mehrrunden-Begriff vorhanden:** `contextId` gruppiert die Tasks eines
  Gesprächs (einen pro Turn); den Verlauf hält der Server-Agent selbst.
  Passt 1:1 auf einen Thread: `contextId` ≙ Thread-Id.
- **Keine Registry** (nur Proposal, a2aproject #741), **kein Teilnehmer-,
  Identitäts- und Lese-Modell** pro Nachricht.

A2A ist also **Transport**, nicht Modell. Das Modell (Identität, Verlauf,
Endlichkeit) liefert Maximegalon; A2A wird einer von mehreren dünnen
Eingängen (§3.8, §7).

## 3. Entschiedene Vorgaben

### 3.1 Kommunikation: Gegenstelle eröffnet einen Thread, dann Hin und Her

**Alles läuft über Maximegalon.** Die Gegenstelle eröffnet einen Thread in
der Inbox des freigegebenen Trillians; danach wird im Thread hin und her
geschrieben — **ein Thread pro Anliegen**.

```
Gegenstelle (_agent-<name>)
  → Tür (MCP-Tool / REST / A2A-Adapter) → Protokoll-Eingang
      prüft exposure.yaml (Gegenstelle erlaubt?) → legt Diskussions-Thread an
      assignedToUserId = Trillian-Account, originator = _agent-<name>
  → Beitrag-Event (Maximegalon)
      → Trillian-Listener → EngineMessageRouter → Kopf für Thread T
  → Kopf liest T (thread_get), antwortet (thread_message_add)
  → Gegenstelle bekommt die Antwort im Long-Poll (§3.7), schreibt weiter
  → … bis erledigt: Kopf archiviert T
```

Identität der Gegenstelle: ein **Service-Account im Tenant**
(`_agent-<name>`, Schema wie `_trillian-…`, `_daemon-…`). Maximegalon §9
(„Teilnehmer sind Vancetope-Accounts — ohne Account braucht es
Identitäts-Mapping") wird damit **erfüllt**: kein Mapping, ein Account.
`authorUserId`, `readBy`, `unreadFor`, Audit bleiben unverändert.

**Nur Diskussions-Threads von außen.** Der Protokoll-Eingang legt
ausschließlich Threads mit `requiresAction = false` und **ohne**
`effectType` an. Von außen kommt nichts herein, dessen Beantwortung Rechte
erteilt — die Begründung aus maximegalon §8 (Rechte-Erwerb in einer
Turn-Schleife, Prompt-Injection) greift gar nicht erst.

### 3.2 Ein Kopf pro Thread — Identität geteilt, Gespräch getrennt

Ein einziger Loop für alle Gegenstellen trägt nicht: was A erzählt, läge
im Kontext, aus dem B geantwortet wird (Leck); ein präparierter Beitrag
färbte alle Antworten und die eigentliche Arbeit (Injection); ein langes
Gespräch hielte alle anderen auf (Serialisierung); fremde Gespräche
verdrängten die Arbeit (Kontext).

Deshalb führt ein MultiHead-Trillian **pro Thread einen eigenen
Gesprächs-Process** („Kopf"):

```
Thread T ──Beitrag──► Kopf für T     (eigener Kontext, läuft als _trillian-*,
                        │              im Hub, Recipe trillian-head-<nature>)
                        │ Task mit replyTo = Kopf
                        ▼
                  Trillian-User-Loop  (sieht nie den Rohtext)
                        │ task_complete / task_failed
                        ▼
                  Kopf für T  → Abschluss-Beitrag in T
```

- **Der Kopf ist eine eigene Engine: `TrillianHeadEngine extends
  FrankieEngine`** — derselbe Fork-Ansatz wie `TrillianWorkerEngine`:
  Frankies Loop-Form (drain → LLM → Tools → natural-stop → IDLE, kein
  Terminations-Tool — der Kopf endet mit seinem Thread, nicht per Tool),
  mit der Gesprächsfläche statt der Arbeitsfläche. Eingang ist eine
  Steer-Nachricht „neuer Beitrag in T" (Muster: `session-reply`,
  `inbox_unread`), gelesen per `thread_get`; Ausgang ist der Turn-Abschluss
  selbst — die Engine postet ihn in den Thread (seit 2026-10-14;
  `thread_message_add` bleibt für Zwischenstände). Sein Chat-Verlauf ist Arbeitsgedächtnis (der Fork
  persistiert Steer-Messages als History, §10-Kontrakt), sichtbar ist nur,
  was im Thread landet. Die Oberfläche trägt die **Engine**
  (`allowedTools()`: `thread_*`, `inbox_archive`, `task_enqueue`, seit
  2026-10-14 auch Doc-Lesen (an den Hub gebunden) und Recherche — Schritt 1
  zum „richtigen Worker", siehe unten; kein Schreiben/exec, kein Worker-Pool,
  keine `user_*`; Rolle `trillian-task-requester`, nicht
  `trillian-control`), die Doktrin ein eigenes Engine-Prompt
  (`trillian-head-prompt.md` statt Frankies Worker-Prompt), Modell und
  Nature das Recipe `trillian-head-<nature>` (die worker-deferred
  Thread-Tools klassifiziert es per `allowedToolsAdd` auf primary). Die
  Persona und den Nature-Text hängt die Engine über
  `TrillianNature.headSystemAddendum` an (MultiHead: Persona +
  `headPromptAddendum`).
  Köpfe leben **in der Loop-Session** (dieselbe Kaskade wie Task-Worker);
  der Spike in §5 Phase 1 ist damit entschieden.
- **Keine stille Runde.** Antworten per Tool heißt: ein Modell kann den
  Turn beenden, ohne zu posten, und die Gegenstelle wartet ins Leere.
  Mechanisch abgefangen: ein Turn, der auf einen Beitrag hin lief und ohne
  eigenen Beitrag endet, bekommt eine Nachrunde, danach einen festen
  Fallback-Beitrag.
- **Name, Persona, Hub, Rechte sind geteilt** — außen redet man mit
  „demselben Agenten", wie mit einem Slack-Bot in verschiedenen Threads.
- **Pro Thread, nicht pro Gegenstelle.** Ein Gespräch = ein Anliegen; hält
  die Maximegalon-Endlichkeit, entspricht der A2A-`contextId`. Kontinuität
  pro Gegenstelle, falls nötig, als Notizen im Hub — kein Dauerkontext
  (das wäre der Kanal, §4.3).
- **Lebenszyklus: Thread und Kopf enden zusammen.** Der Kopf archiviert den
  Thread mit einem Abschluss-Beitrag — und mit demselben Schritt die eigene
  Session. Es gibt keinen Zustand „Thread zu, Kopf lebt weiter“; ein Gespräch
  *ist* sein Kopf. Ein Beitrag auf einem offenen Thread ohne lebenden Kopf
  (Absturz, Restart) legt ihn neu an (Verlauf ist der Thread); auf einem
  archivierten Thread kann die Gegenstelle **weiterhin lesen** (Verlauf,
  Cursor-Abfrage, Abschluss-Beitrag), aber **nicht mehr schreiben** — ein neues
  Anliegen ist ein neuer Thread.
- **Rückfluss — Teil von Phase 1, nicht offen.** Ein Kopf gibt Arbeit per
  Task an den Loop (`TrillianInternalApi.enqueueTask`, dieselbe Naht wie
  `task_enqueue` und `//trillian task`). Heute gehen Task-Ergebnisse an
  **Control** (`task_done`-Event). Ein vom Kopf eingereihter Task trägt
  deshalb **`replyToProcessId`**; `task_complete`/`task_failed` routen dann
  an den Kopf, der geweckt wird und den Abschluss in den Thread schreibt.
  Zum Loop geht nur der strukturierte Task, kein Fremdtext — das ist die
  Injection-Grenze.
- **Kein Worker-Spawn aus dem Kopf (v1).** Arbeit verteilt eine Instanz,
  der Loop; Köpfe bleiben dünn.
- **Rechte werden nicht getrennt — bewusst.** Alle Köpfe laufen als
  derselbe Account; Gegenstelle A kann den Agenten dazu bringen, alles zu
  lesen, was der Account darf. v1-Regel: **wer freigibt, gibt den ganzen
  Agenten frei.** Verengung pro Gegenstelle: §6.4.
- **Obergrenze** paralleler Köpfe pro Trillian aus der `exposure.yaml`,
  mit Default.

### 3.3 Nature-Struktur: SingleHead / MultiHead

„Ein Kopf pro Thread" ist eine Eigenschaft der **Nature**, als eigene Achse
unter `TrillianNatureBase`:

```
TrillianNatureBase (abstrakt)            — was jeder Trillian tut
  ├─ TrillianNatureSingleHead (abstrakt)  — ein Loop trägt alles   [gebaut]
  │    ├─ TrillianNatureVoid
  │    ├─ TrillianNatureAdam
  │    └─ (EE) TrillianNatureFunkwill
  └─ TrillianNatureMultiHead (abstrakt)   — ein Kopf pro Thread    [Phase 1]
       └─ konkrete Natures
```

- **Nicht von void ableiten** (Javadoc `TrillianNatureBase`,
  trillian-engine §2): void bleibt Blatt, void und adam sind Geschwister.
- **Namen als Paar** (Single/Multi): die Achse ist *wie viele Köpfe*.
- **Im Code verankert:** `TrillianNature.multiHead()` **ohne**
  Interface-Default, in den Zwischenklassen **`final`** — eine Nature
  wechselt die Seite durch Ableitung, nicht durch Überschreiben.
  `//trillian info` zeigt sie als `heads`.
- **Neue Interface-Hooks für MultiHead** (Phase 1, Default im Interface wie
  `acceptsBoredFindings()`): Kopf-Recipe, Prompt-Zusatz für Köpfe,
  `headConcluded(...)`, Kopf-Limit-Default.
- **Preis:** eine Nature liegt auf genau einer Seite. Ein MultiHead mit
  adam-Fähigkeiten (persistente Attribute, Reflexion, Journal) erbt sie
  nicht — sie wandern dann aus adam in die Basis oder Komponenten (§6.5).
  Eine Kopie von adam ist ausgeschlossen.
- **Abgrenzung zu `inbox_unread`:** Single-Head-Verhalten. Eine
  MultiHead-Nature erzeugt den Befund nicht; Threads, die ein Kopf führt,
  tauchen nie zusätzlich im Loop auf — sonst antworten zwei.

### 3.4 Exposure-Config im Trillian-Hub, stabiler Name

`_vance/trillian/exposure.yaml` im **Hub** des Trillians
(`_user__trillian-<nature>-<instance>`), nicht im Control-Projekt.

- **Exposure ist Identitätseigenschaft des Agenten**, der Hub sein Zuhause
  (R7). Präzedenzfall: `schedule_add` schreibt `_vance/trillian/schedules/`
  dort.
- **Der Name nach außen kommt aus der YAML**, nicht vom Account-Namen.
  `_trillian-<nature>-<instance>` ist intern; Directory und Türen lösen den
  exposed Name auf den aktuellen Account auf. Die Control-Session kann
  beliebig lange stehen; Reaktivierung adoptiert denselben Account
  (trillian-engine §8). Der Name ist **tenant-eindeutig** — Kollision beim
  Schreiben ablehnen.
- **Aufräumen gratis:** Schließt die Control-Session, fegt der Sweeper den
  Hub (§9) — die Exposure endet mit dem Trillian (offene Threads: §3.11).
- **Archiviert/pausiert:** Exposure inaktiv. Directory zeigt den Status;
  der Eingang lehnt neue Gespräche mit klarer Meldung ab.

**Wer schreiben darf — entschieden 2026-10-14:** ein Tenant-ADMIN, direkt
(Cortex/REST). Das Authoring-Tool unten ist nicht gebaut; der Trillian ist
nie ADMIN und kann sich nicht selbst freigeben. Ursprünglicher Entwurf:
ein dediziertes Authoring-Tool (§5a-Muster, wie
`schedule_add`), role-gated auf `trillian-control`. Control läuft als der
Mensch — in einen fremden Hub dürfte er nach R7 nur als Tenant-ADMIN. Das
Tool prüft deshalb selbst: **der Aufrufer besitzt den Control-Process,
dessen Peer-Account den Hub besitzt**, und schreibt danach als SYSTEM. Ob
der Trillian sich selbst freigeben darf, entscheidet die Tool-Präsenz im
Recipe.

**Config-Shape (v1):** exposed Name, Beschreibung, erlaubte Gegenstellen
(Account-Namen), Kopf-Limit, Leerlauf-Fenster `idleMinutes` (Default 60;
ursprünglich Inaktivitäts-Frist 7 Tage, 2026-10-14 ersetzt), Türen an/aus
(MCP, A2A).

### 3.5 Gate beim Anlegen, nicht über R5

R5 (Inbox-WRITE nur für Assignee selbst oder Team-Kollegen) sperrt den Weg
zwischen `_agent-*` und `_trillian-*`. Ein gemeinsames Team ist **kein**
Ausweg: `mayDecide` lässt Team-Kollegen entscheiden — der Agent-Account
könnte dann jede Ask menschlicher Kollegen beantworten, inklusive
`permission_request_grant`.

Stattdessen gated der **Protokoll-Eingang** das Anlegen gegen die
`exposure.yaml` und legt den Thread danach an. Weiter trägt das bestehende
Modell: `MaximegalonService.create` setzt Originator und Assignee in
`participants`, `postMessage` nimmt Autoren implizit auf. `Resource.InboxItem`
und R5 bleiben unangetastet (wichtig für den EE-Governor).

### 3.6 Zustellung an den Kopf: Beitrag-Event + `EngineMessageRouter`

`postMessage` feuert heute kein Event (maximegalon §10). Neu: ein
Beitrag-Event in `MaximegalonService` — Maximegalon kennt Trillian nicht.
Auf der Trillian-Seite hört ein Listener (Muster:
`TrillianSessionReplyListener`) und entscheidet: Assignee ist ein
**MultiHead**-Trillian (*kann*) **und** die `exposure.yaml` gibt frei (*ist
freigegeben*) **und** der Beitrag stammt nicht vom Trillian selbst → über
**`EngineMessageRouter.dispatch`** an den Kopf von T, ggf. Kopf anlegen.

- **Über Pods hinweg:** der Router kennt beide Wege — lokal (persistieren +
  Turn) oder zum Home-Pod (Outbox, WS `/internal/engine-bind`, Ack,
  Boot-Replay, Dedup). Der Listener läuft auf dem Pod, der den Beitrag
  annimmt, und muss davon nichts wissen.
- **Voraussetzung: User-Hubs mit Home-Pod** (Brain-Umbau, in Arbeit). Dann
  laufen alle Turns eines Kopfes auf dem Home-Pod des Hubs, die Lane
  serialisiert — **kein Turn-Lease für Köpfe**. Phase 1 setzt auf diesen
  Umbau auf, statt Lease-Logik für den podless Fall zu bauen.
- **Kein Ping an Menschen.** Die offene Benachrichtigungsfrage aus
  maximegalon §10 bleibt für Menschen offen; das Event hat hier genau
  einen Abnehmer.
- Verworfen: Wecken über einen Self-Check-Befund — pod-lokal korrekt, aber
  Latenz im Heartbeat-Takt, und der richtige Weg existiert.

### 3.7 Rückweg zur Gegenstelle: Pull mit Long-Poll

**Kein Push in v1.** Die typische Gegenstelle (Claude Code auf einem
Laptop) ist gar nicht erreichbar; Push hieße ausgehende Requests an
Fremd-URLs (SSRF-Schutz, Auth, Retry, Webhook-Verwaltung), und Ausgang mit
Grund ist in Vancetope Milliways' Sache, kein Chat-Strom. Der Thread ist
die Wahrheit; wer abholt, verliert nichts.

**Long-Poll — funktional eine Verbindung, die auf die Antwort wartet:**

- Senden **wartet** bis zu N Sekunden, bis der Kopf geantwortet hat, und
  liefert die Antwort direkt zurück. Kommt nichts rechtzeitig: „läuft
  noch", die Gegenstelle holt später ab (`since`-Cursor auf den Thread bzw.
  A2A `tasks/get`).
- **Archiviert bleibt lesbar:** der Cursor-Abruf funktioniert auf archivierten
  Threads weiter — die Gegenstelle kann den Verlauf und den Abschluss-Beitrag
  lesen; Schreiben wird mit 409 und klarem Grund abgelehnt.
- **Über Pods hinweg:** der wartende Request kann auf einem anderen Pod
  liegen als der Home-Pod, auf dem der Kopf postet — ein Spring-Event
  erreicht ihn nicht. v1: der Wartende prüft alle 1–2 s den Thread in
  Mongo (eine Dokument-Abfrage). Optional später Redis-Pub/Sub als
  Weckruf (zulässig — Live-Feature, Redis bleibt optional, Fallback ist
  die Abfrage).
- **N** muss unter den Proxy-/Gateway-Timeouts bleiben (§6.6).

Push (A2A Push-Notifications über einen Webhook der Gegenstelle) bleibt
eine spätere, eigene Entscheidung mit eigener Komponente.

### 3.8 Türen: ein Protokoll-Eingang, mehrere Schalen

Der **Protokoll-Eingang** (Service + REST) ist die einzige Stelle, die
Gespräche anlegt, Beiträge schreibt und wartet. Darüber dünne Schalen:

1. **Agents-MCP — erste Tür (umgesetzt).** Eine eigene, dünne MCP-Oberfläche
   unter `POST /brain/{tenant}/agents` — bewusst NICHT der große MCP-Server
   (`POST /mcp`): der trägt das volle Tool-Inventar und ist zu mächtig zum
   Freigeben. Die Tür trägt einen festen Mini-Katalog (`agent_list`,
   `agent_send` mit Long-Poll, `agent_read` mit Cursor) aus Extras für genau
   diesen Zweck — keine echten Brain-Tools, nicht im ServerToolRegistry. Der
   Trillian wird als Call-Argument gewählt, nicht als Routen-Segment. Details:
   [`../../specification/public/trillian-exposure.md`](../../specification/public/trillian-exposure.md).
2. **REST** — für eigenes Tooling und Skripte (nach Bedarf; der Eingang ist
   REST-fähig, nur die Schale fehlt).
3. **A2A-Adapter — optional, später (§7)**, für A2A-native Frameworks.

### 3.9 Directory

`GET /brain/{tenant}/agents` listet die freigegebenen Agenten: exposed
Name, Beschreibung, Status. Private Übersicht für eigenes Tooling, UI und
die MCP-Tür (`agent_list`) — kein Interop-Versprechen. Lesbar für
Tenant-Mitglieder und das Token-Profil der Gegenstellen.

### 3.10 Identität ≠ Client

„Alles, was sich zum Brain verbindet, ist ein Client" beschreibt das
Session-Verbindungsmodell, kein Identitätsmodell. Die Gegenstelle braucht
**keine Session**:

| Baustein | Rolle |
|---|---|
| Service-Account (`_agent-<name>`) | **die** Identität — Autor, Originator, Audit-Subjekt |
| Maximegalon-Thread | Kommunikationsmedium, ein Anliegen |
| Kopf | die Trillian-Seite eines Gesprächs (Recipe) |
| Protokoll-Eingang + Türen (MCP/REST/A2A) | der Weg — ohne Session, Long-Poll statt WS |

### 3.11 Ende eines Gesprächs

- **Archiviert = lesbar, nicht schreibbar.** Nach der Archivierung kann die
  Gegenstelle den Thread weiter auslesen (Verlauf, Cursor, Schluss-Beitrag);
  jeder Schreibversuch wird abgelehnt (409, stabiler `reason`). Ein neues
  Anliegen ist ein neuer Thread.

- **Erledigt:** der Kopf archiviert den Thread mit einem Abschluss-Beitrag —
  und mit demselben Schritt die eigene Session; Thread-Ende und Kopf-Ende
  sind ein Vorgang (§3.2).
- **Inaktivität:** ein offener Diskussions-Thread ohne neuen Beitrag seit
  **N Tagen** (Default 7, aus der `exposure.yaml`) wird mechanisch
  abgeschlossen: fester Abschluss-Beitrag („conversation closed after
  inactivity“), Thread + Kopf-Session zusammen archiviert, `headConcluded`
  feuert wie bei jedem Ende. Treiber ist der bestehende Trillian-Sweep
  (Heartbeat/Hub-Sweeper) — im Idle-Fall schläft der Kopf und kann sich
  nicht selbst beenden. Deckt den Fall „Kopf gestorben, kein Beitrag mehr
  kommt“ gleich mit ab; die Gegenstelle eröffnet bei Bedarf ein neues
  Gespräch.
- **Thread-Limit:** `MaximegalonService.MAX_MESSAGES` = 500; darüber
  antwortet REST mit **409** und stabilem `reason`. Der Kopf schließt
  **vorher** ab (Schwelle ~480): Abschluss-Beitrag „bitte neues Gespräch
  eröffnen", archivieren. Die Türen geben ein 409 als klaren Grund weiter
  (A2A: `failed` mit Grund).
- **Ende des Trillians:** beim Schließen der Control-Session wird der
  Account gelöscht. Offene Gesprächs-Threads vorher mit Abschluss-Beitrag
  archivieren, damit die Gegenstelle nicht ins Leere schreibt.

## 4. Verworfene Alternativen

1. **A2A als primäres Protokoll** — Transport ohne Identitäts- und
   Teilnehmermodell; bleibt optionaler Adapter.
2. **„A2A" als Name des Subsystems** — Verwechslung mit dem echten
   Protokoll; Codename „exposure".
3. **Threads als Dauerkanäle** — Maximegalon §9 („Kein Messenger", „ein
   Thread endet"). Hin und Her ist die Klärung eines Anliegens; Kanal-Form
   wäre ein eigenes Subsystem.
4. **Exposure-Config im Control-Projekt** — Exposure ist
   Identitätseigenschaft des Agenten; der Hub-Sweeper räumt sie mit auf.
5. **Ein Loop für alle Gegenstellen** — Leck, Injection, Serialisierung,
   Kontext (§3.2).
6. **Eigene Engine / Trillian-Unterklasse („Hydra")** — die Fähigkeit
   gehört auf die Nature-Achse (§3.3).
7. **Kopf auf der control-Engine (erster Bauversuch)** — verworfen: der
   Kopf braucht weder das Pair-Bootstrap-Gefüge noch ein Gate dafür; als
   `extends FrankieEngine` (wie der Worker) ist er seine eigene Engine
   mit eigener Oberfläche. „Arthur-Basis" aus der ersten Plan-Fassung
   war ohnehin kein Kandidat: Arthur ist StructuredAction-Engine, der
   Ballast ist der Kern. Siehe `../../readme/trillian-heads.md`.
   — Der ursprüngliche Eintrag („eigene Kopf-Engine überflüssig") hielt
   dem ersten Bau nicht stand.
8. **MultiHead/adam von `TrillianNatureVoid` ableiten** — Generation 0 ≠
   Gemeinsames; stattdessen die Achse unter der Basis.
9. **Gemeinsames Team zwischen Agent und Trillian** — macht den
   Agent-Account zum Entscheider über die Asks aller Team-Kollegen (§3.5).
10. **Wecken über Self-Check-Befund** — Latenz im Heartbeat-Takt (§3.6).
11. **Push an die Gegenstelle (v1)** — meist nicht erreichbar, ausgehende
    Requests an Fremd-URLs (§3.7).
12. **Trillian stellt Asks an externe Agenten** — die Richtung der ersten
    Plan-Fassung. Zurückgestellt: `inbox_post` hat nur Control, keine
    Trillian-Engine behandelt `SteerMessage.InboxAnswer`, und
    `originProcessId` zeigt nach einem Loop-Neubau ins Leere.
13. **Antwort-Tool für LLM-Prozesse** — bleibt abwesend (maximegalon §8);
    von außen kommen keine Asks (§3.1).

## 5. Phasen

**Phase 0 — Nature-Achse, verhaltensneutral. Umgesetzt (2026-10-13).**
`TrillianNatureSingleHead` eingezogen, void, adam und (EE) funkwill
umgehängt, `multiHead()` `final` in der Zwischenklasse, `heads` in
`//trillian info`. Javadocs, trillian-engine §2/§6a und
trillian-nature-adam angepasst; E2E `TrillianNatureAxisE2ETest`.

**Voraussetzung für Phase 1:** User-Hubs mit Home-Pod (Brain-Umbau).

**Phase 1 — MultiHead-Mechanik. Umgesetzt (2026-10-13).**
`TrillianNatureMultiHead` + Interface-Hooks (`headRecipe`, `headPromptAddendum`,
`headLimit`, `headConcluded`); Beitrag-Event in
`MaximegalonService.postMessage`; Trillian-Listener → `EngineMessageRouter`;
Kopf-Engine `trillian-head` (Frankie-Fork) + Recipe `trillian-head-<nature>`, siehe §3.2;
`replyToProcessId` an `enqueueTask` und Rück-Routing von
`task_complete`/`task_failed`/`task_needs_input`; Nachrunde/Fallback gegen
stille Runden; Kopf-Limit; Thread-Limit-Abschluss; Inaktivitäts-Abschluss
(Sweep); Lebenszyklus Thread ↔ Kopf — gemeinsam archiviert. Erste konkrete
MultiHead-Nature: `colin`. Umsetzungsdetails und Fallstricke:
`../../readme/trillian-heads.md`.

**Phase 2 — Freigabe, Eingang, erste Tür. Umgesetzt (2026-10-13).**
`exposure.yaml`-Reader (`TrillianExposureService`, fail-closed, 30 s TTL +
Event-Invalidierung; `headLimit`/`idleMinutes` (seit 2026-10-14; vorher `inactivityDays`) ins Kopf-Limit und den
Sweep verdrahtet); Protokoll-Eingang `TrillianConversationService` mit Gate
und Long-Poll (ehrliche Absagen: nicht exponiert / Tür zu / nicht erlaubt /
inaktiv / voll); Agents-MCP-Tür `POST /brain/{tenant}/agents` mit festem
Mini-Katalog (`agent_list`/`agent_send`/`agent_read`, seit 2026-10-14
`agent_close`; keine Brain-Tools);
Integration-Token-Profil `agents` (Surface exakt die Tür,
`requiresProject() = false`); Directory; Spec
`../../specification/public/trillian-exposure.md`. **Noch offen:** REST-Schale,
Authoring-Tool, MCP-OAuth-Login an der Tür (Authorization-Server-Rolle mit
Consent-UI; bis dahin Integration-Token in der Client-Config). Der E2E-Test
der Tür steht (`TrillianExposureDoorE2ETest`). Review-Nachzug (2026-10-13):
Gate bei jedem Call (Widerruf wirkt auf laufende Gespräche), mehrdeutige
`exposedName` fail-closed, `headLimit` senkt nur, Gespräch = Thread mit Tag `discussion` (Benachrichtigungen wecken
keinen Kopf), Long-Poll eventgetrieben mit 4 Waits pro Aufrufer.

**Phase 2b — der Kopf wird ein richtiger Worker (schrittweise, ab
2026-10-14).** Anlass: der Live-Test gegen colin. Der Kopf durfte nur reden
und übergeben; auf „zähl die Dokumente in deinem Hub" suchte er per
Discovery `doc_*`, fand sie nicht und sagte ab — auch auf ausdrückliche
Bitte, an den Loop zu übergeben („der Loop hat dieselben Werkzeuge"). Die
Übergabe für jedes Nachschauen ist die brüchige Stelle.

Richtung (entschieden): jeder Gesprächs-Kopf ist eine eigene, arbeitsfähige
Session-Seele für **seinen** Thread — **keine vollwertige Kopie** des
Trillian. Ein Kopf erreicht nie andere Prozesse: „welche Loops laufen
noch", „stoppe alle anderen" geht nicht; das kann nur der Control-Loop.
Der gemeinsame Loop ist für Gespräche auf Dauer überflüssig und bleibt der
Arbeitsprozess der Control-Session.

- **Schritt 1 (umgesetzt):** Leseseite der Hub-Dokumente + Recherche im
  Kopf, explizit benannt, **kein Worker-Pool** (der brächte `process_*`,
  `inbox_list`, `wakeup_*` mit — der Kopf lebt in der Loop-Session neben
  allen anderen). Neue Engine-Eigenschaft `ThinkEngine.confinedToOwnProject()`:
  der Kopf ist an seinen Hub gebunden (Pfad-Auflösung **und** Dokument-Ids,
  `EddieContext.requireReadableById`), weil der Trillian ADMIN auf dem
  Projekt seines Menschen hält. Nebenbei geschlossen: der Id-Zweig von
  `doc_read`/`doc_info`/`pdf_read` prüfte nur den Tenant, kein READ.
  Schreiben bleibt per `task_enqueue` beim Loop.
- **`_vance/`-Schutz (umgesetzt, 2026-10-14):** ein Trillian ist nie ADMIN
  — WRITER auf dem Control-Projekt (`grantProjectWriter`), WRITER auf dem
  eigenen Hub (Service-Account, permission-system R7). R4 verlangt für
  `_vance/` ADMIN, also kann weder Kopf noch Loop die `exposure.yaml`, Recipes
  oder Hooks umschreiben — auch nicht über `task_enqueue`.
- **Schritt 2 (umgesetzt):** Schreiben im Kopf — die Doc-Schreib-Tools der
  Trillian-Worker. Keine eigene Zugriffsgrenze: die vorhandenen Konzepte
  reichen (Hub-Bindung, WRITER-Rechte, `_vance/` nur ADMIN,
  `allowedCounterparts`). Der Hub ist die gemeinsame Arbeitsfläche aller
  Köpfe — bewusst.
- **Verworfen:** `task_enqueue` aus dem Kopf zu entfernen — der Rückweg
  funktioniert, der Loop bleibt für Langläufer nützlich.
- **SingleHead an der Tür (umgesetzt):** keine Absage mehr; der Thread landet
  in adams Inbox, sein Loop antwortet (`inbox_unread`), langsamer als ein
  Kopf.

**Phase 3 — A2A-Adapter (optional, §7).**

## 6. Offene Punkte

1. **Account-Minting für `_agent-*` — gestrichen (2026-10-13).** Kein
   Minting-Weg: Gegenstellen sind echte User-Accounts, die sich anmelden —
   heute per Integration-Token in der Client-Config, später per MCP-OAuth-
   Login an der Tür (der Client ist dann Delegierter des Menschen dahinter,
   das Browser-Login authentifiziert ihn). Ein autonomer Agent ohne Mensch
   wäre ein Client-Credentials-Grant am OAuth-Server — außerhalb von v1.
   Identitäts-Mapping bleibt ausgeschlossen (maximegalon §9).
2. **Auth der Gegenstelle — geklärt (2026-10-13).** Integration-Token mit
   Profil `agents` (`TrillianAgentsScopeProfile`): Surface exakt
   `POST /agents` + `GET /agents` (405-Probe), `requiresProject() = false`.
   Der große MCP ist bewusst NICHT in der Surface — die Tür ist eine eigene,
   dünne MCP-Oberfläche, kein Tool im großen Katalog.
3. **Kopf-Session** — eine Session pro Kopf oder eine gemeinsame im Hub
   (Spike, Phase 1).
4. **Rechte-Verengung pro Gegenstelle** — v1 „ganzer Agent". Später:
   erlaubte Projekte/Tools pro Gegenstelle in der `exposure.yaml`,
   durchgesetzt für Köpfe.
5. **Persistenz für MultiHead** — ein stabil exponierter Agent will
   vermutlich persistente Attribute (heute nur adam): aus adam in die Basis
   (opt-in) oder eine Komponente.
6. **Long-Poll-Dauer** — N unter den Timeouts von Caddy/Ingress
   (`deployment`) wählen; MCP-Clients haben eigene Tool-Timeouts.
7. **Kopf-Limit-Verhalten am Eingang — geklärt (2026-10-13).** Der Eingang
   sagt ehrlich „voll": Kapazitäts-Prüfung VOR dem Anlegen
   (`conversation limit reached`), kein wartender Thread ohne Kopf. Die
   Mechanik (Phase 1) bleibt als Fallback — z. B. wenn zwischen Prüfung und
   Zustellung ein anderer Kopf das Limit füllt.
8. **Spec-Änderungen** — maximegalon §9 (gemintete Agent-Accounts
   ausdrücklich einschließen), §10 (Beitrag-Event existiert, aber nur für
   Köpfe).
9. **Cross-Tenant** — v1-Grenze steht (user-interaction §15): Gegenstelle
   ist Tenant-Mitglied. Bewusste Entscheidung gegen „offenen Verbund".

## 7. A2A-Adapter (optional, Phase 3)

Für A2A-native Fremd-Agents (LangGraph, fremde Vance-Instanzen): ein dünner
Adapter nach dem `McpProtocol`-Schalen-Muster, eine weitere Schale über dem
Protokoll-Eingang (§3.8) — kein zweiter Weg zum Trillian.

- `message/send` ohne `contextId` → neues Gespräch (Thread), Antwort trägt
  die Thread-Id als `contextId`; mit `contextId` → Beitrag in diesen Thread.
- Ein A2A-Task = **ein Turn**: blockierend bis zum Beitrag des Kopfes
  (Long-Poll, §3.7), dann `completed` mit dem Beitrag als Message; sonst
  `working`, Abholen per `tasks/get` — Lesen bleibt nach Archivierung
  möglich. `failed`, wenn ein Beitrag auf einen archivierten Thread trifft,
  das Limit erreicht oder der Agent inaktiv ist.
- Auth: Integration-Token, eigenes Scope-Profil, analog `mcp-project`;
  an/aus in der `exposure.yaml`.
- v1 ohne `message/stream` und ohne Push-Notifications.
- Agent Card **pro exposed Name**; Card-URL abweichend vom Host-Root ist
  zulässig (`url`-Feld trägt den RPC-Endpoint); strikte
  `/.well-known/`-Konformanz wäre eine Gateway-Route (`deployment`).

## 8. Zusammenfassung

> Agent-Kommunikation auf Vance-Bordmitteln: **Account minten, Gegenstelle
> eröffnet einen Maximegalon-Thread, ein Kopf pro Thread antwortet, die
> Gegenstelle holt per Long-Poll ab.** Der Trillian bleibt eine Identität
> mit eigenem Loop; Köpfe sind Recipes, geben Arbeit als Task an den Loop
> und bekommen das Ergebnis zurück. MCP ist die erste Tür, A2A ein
> optionaler Dolmetscher.
>
> Zu bauen: (0) Nature-Achse — erledigt; (1) MultiHead-Mechanik — erledigt;
> (2) `exposure.yaml` + Authoring-Tool, Protokoll-Eingang mit Gate und
> Long-Poll, MCP-Tools, Directory, Token-Profil, Agent-Account-Minting;
> (3) optional A2A.
