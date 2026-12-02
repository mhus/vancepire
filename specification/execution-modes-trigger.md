# Vancetope — Execution Modes & Trigger

> Definiert wie Think-Processes getriggert werden und wie das einheitliche Client-Session-Modell funktioniert.
> Kernprinzip: Alles ist ein Client. Alles läuft in einer Session.
> Siehe auch: [architecture-scopes-clients](architecture-scopes-clients.md) | [mcp-tool-routing](mcp-tool-routing.md) | [workflows](workflows.md)

---

## 1. Designprinzip: Alles ist ein Client

Es gibt keinen Sonderpfad für autonome Arbeit. Cron-Jobs, Webhooks, der Brain Linker — alles verbindet sich als Client, öffnet eine Session, arbeitet, und disconnected.

Der Unterschied zwischen den Clients: **manche bringen Tools mit, manche nicht.**

Der Brain hat immer denselben Codepfad: Session öffnen → Tools des Clients registrieren → Think-Process ausführen → Session schließen.

---

## 2. Client-Typen

| Client-Typ | Mensch? | Bringt Tools mit? | Session-Dauer | Typischer Einsatz |
|-----------|---------|-------------------|--------------|------------------|
| **CLI** | Ja | Ja (Shell, Git, FS, Code-Analyse) | Stunden | Entwickler arbeitet am Terminal |
| **Desktop** | Ja | Ja (FS, PDF, LaTeX, lokale Skripte) | Stunden | Wissenschaftler am Rechner |
| **Mobile** | Ja | Wenig (Kamera, Dateien) | Minuten | Unterwegs Status checken, approven |
| **Web UI** | Ja | Nein (kann aber Session öffnen) | Minuten | Browser-Dashboard, Review, leichtes Steering |
| **Cron** | Nein | Nein | Minuten | Zeitgesteuerte Think-Process-Fortsetzung |
| **Webhook** | Nein | Nein | Sekunden/Minuten | Externes Event triggert Aktion |
| **Brain Linker** | Nein | Nein | Minuten | Interne Knowledge-Graph-Analyse |

### Was der Brain sieht

Für den Brain ist jeder Client gleich:

```yaml
session:
  id: sess_abc123
  client:
    type: cron                   # cli | desktop | mobile | web | cron | webhook | brain_linker
    is_human: false              # true für cli/desktop/mobile/web
    available_tools: []          # leer bei cron/webhook/linker
  scope:
    project_id: proj_5
    thinkProcessId: tp_12
  started_at: 2026-04-24T09:00:00
```

---

## 3. Menschliche vs. System-Clients

Der einzige architekturelle Unterschied:

| Aspekt | Menschlicher Client | System-Client |
|--------|-------------------|--------------|
| `is_human` | true | false |
| Chat-Verlauf | Ja (persistiert in Session) | Nein |
| Approval | Inline — User antwortet im Client | Async — Task wird `waiting_approval`, Notification |
| Undo | Ja | Nein |
| Interaktivität | User kann jederzeit eingreifen | Läuft durch bis fertig/blocked |
| Session-Dauer | Offen (bis User schließt oder Timeout) | Kurz (ein Run, dann close) |
| Mehrere Think-Processes | Ja (User kann switchen) | Nein (ein Run = eine Think-Process/Aktion) |

---

## 4. Web UI als Client

Web UI war bisher als stateless/REST-only geplant. Aber: wenn ein User im Browser einen Task approven, eine Think-Process steeren, oder einen Workflow starten will, ist das eine interaktive Aktion die eine Session braucht.

**Lösung:** Web UI kann optional eine Session öffnen (WebSocket-Upgrade). Dann verhält sie sich wie ein Client — ohne lokale Tools, aber mit Chat und Approval.

```
Web UI Modus 1: Dashboard (REST only, stateless)
  → Think-Process-Liste anzeigen, Ergebnisse lesen, Memory browsen
  → Keine Session nötig

Web UI Modus 2: Interaktiv (WebSocket, Session)
  → Think-Process steeren, Tasks approven, Chat mit Brain
  → Session wird geöffnet, Client-Typ: "web"
  → Keine lokalen Tools, aber volle Interaktion
```

Das heißt: die Web UI ist ein **optionaler Client**. Sie kann als reines Dashboard arbeiten (kein Client) oder als interaktiver Client (mit Session). Der User entscheidet je nach Bedarf.

---

## 5. Trigger → Client → Session → Execution

Jeder Trigger erzeugt denselben Flow:

```
Trigger
  │
  ├── User öffnet CLI/Desktop/Mobile
  │     → Client verbindet sich
  │     → Session wird erstellt (oder resumed)
  │     → Client meldet Tools an
  │     → User arbeitet interaktiv
  │     → Session bleibt offen
  │
  ├── User öffnet Web UI interaktiv
  │     → WebSocket-Upgrade
  │     → Session wird erstellt
  │     → Keine Tools
  │     → User approved/steert
  │     → Session schließt wenn User Tab schließt
  │
  ├── Cron feuert
  │     → Interner System-Client verbindet sich
  │     → System-Session wird erstellt
  │     → Keine Tools
  │     → Think-Process-Continue oder Workflow-Start
  │     → Session schließt nach Run
  │
  ├── Webhook feuert
  │     → Interner System-Client verbindet sich
  │     → System-Session wird erstellt
  │     → Keine Tools
  │     → Konfigurierte Aktion ausführen
  │     → Session schließt nach Aktion
  │
  └── Brain Linker scheduled
        → Interner System-Client verbindet sich
        → System-Session wird erstellt
        → Keine Tools
        → Knowledge-Graph-Analyse
        → Session schließt nach Run
```

**Ein Codepfad. Immer.**

---

## 6. Cron-Jobs

### Konfiguration

```yaml
cron_jobs:
  # Think-Process-Level: "Arbeite diese Think-Process weiter"
  - id: cron_eng12_daily
    schedule: "0 9 * * *"
    scope:
      project_id: proj_5
      thinkProcessId: tp_12
    action: process_continue
    constraints:
      max_tasks: 3
      max_tokens: 50000
      stop_on_approval: true
      stop_on_client_tool: true

  # Projekt-Level: "Starte Workflow regelmäßig"
  - id: cron_weekly_review
    schedule: "0 9 * * MON"
    scope:
      project_id: proj_5
    action: run_workflow
    workflow_id: wf_weekly_review
    input:
      scope: "Letzte 7 Tage"

  # Brain Linker
  - id: cron_linker_proj5
    schedule: "*/30 * * * *"
    scope:
      project_id: proj_5
    action: brain_linker
    strategies: [contradiction_scan, support_scan]
    constraints:
      max_llm_calls: 10
```

### Was passiert bei einem Cron-Run

```
1. Scheduler feuert
2. System-Client verbindet sich, System-Session wird erstellt
3. Aktion ausführen:
   - process_continue: nächste(n) Task(s) der Think-Process ausführen
   - run_workflow: Workflow instanziieren und starten
   - brain_linker: Knowledge-Graph-Analyse laufen lassen
4. Bei Bedarf:
   - Task braucht Client-Tool → Task wird 'blocked'
   - Task braucht Approval → Task wird 'waiting_approval', Notification
5. Run-Log schreiben
6. Session schließen
```

---

## 7. Webhooks

### Endpunkt

```
POST /api/webhooks/{webhook_id}
  Headers: X-Webhook-Secret: <secret>
  Body: { ... event payload ... }
```

### Konfiguration

```yaml
webhooks:
  - id: wh_gdrive_new_paper
    source: google_drive
    secret: "vault://secrets/gdrive_webhook"
    action:
      type: run_workflow
      workflow_id: wf_ingest_paper
      input:
        file_url: "${event.file.url}"

  - id: wh_jira_done
    source: jira
    secret: "vault://secrets/jira_webhook"
    filter:
      event_type: issue_transitioned
      status_to: "Done"
    action:
      type: unblock_tasks
      match:
        blocked_by_external: "jira:${event.issue.key}"
```

### Flow

```
1. HTTP Request kommt rein
2. Secret validieren
3. System-Client verbindet sich, System-Session wird erstellt
4. Konfigurierte Aktion ausführen
5. Session schließen
6. HTTP 200 zurück
```

---

## 8. Run-Log

Jeder Run (egal ob User oder System) wird geloggt:

```yaml
run_log:
  id: run_456
  session_id: sess_sys_789
  client_type: cron
  trigger:
    type: cron
    cron_id: cron_eng12_daily
  scope:
    project_id: proj_5
    thinkProcessId: tp_12
  started_at: 2026-04-24T09:00:00
  finished_at: 2026-04-24T09:03:42
  status: completed_partial
  tasks_executed: 3
  tasks_blocked: 1
  blocked_reasons:
    - task_id: node_7_4
      reason: "Requires client tool: read_local_file"
  tokens_used: 12450
  notifications_sent:
    - type: push
      user: user_mike
      message: "Think-Process 'Literature Review': 3 Tasks erledigt, 1 wartet auf Client"
```

Sichtbar im Web UI Dashboard und abfragbar via CLI: `vance runs --engine tp_12`.

---

## 9. Zusammenfassung

> **Alles ist ein Client. Alles läuft in einer Session.**
>
> Menschliche Clients bringen Tools mit und arbeiten interaktiv.
> System-Clients bringen keine Tools mit und laufen durch.
> Web UI kann beides — Dashboard ohne Session oder interaktiv mit Session.
>
> Der Brain hat einen Codepfad. Immer. Keine Sonderbehandlung.

---

*Siehe auch: [architecture-scopes-clients](architecture-scopes-clients.md) | [mcp-tool-routing](mcp-tool-routing.md) | [workflows](workflows.md) | [knowledge-graph](knowledge-graph.md)*
