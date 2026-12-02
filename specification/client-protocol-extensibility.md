# Vancetope — Client-Protokoll & Erweiterbarkeit

> Definiert das WebSocket-Protokoll, wie externe Systeme sich als Client verbinden, und wie Vancetope dadurch zu einer offenen Plattform wird.
> Siehe auch: [execution-modes-trigger](execution-modes-trigger.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [mcp-tool-routing](mcp-tool-routing.md)

---

## 1. Kernidee

Alles was sich zum Brain verbindet ist ein Client. Das Protokoll ist dasselbe — egal ob ein Mensch im Terminal sitzt, ein Cron-Job feuert, oder ein externer Roboter anklopft.

Das macht Vancetope zu einer **offenen Plattform**: jedes System das WebSocket + JSON spricht kann Vancetope als Denk-Backend nutzen.

---

## 2. Client-Protokoll (WebSocket + JSON)

### 2.1 Verbindungsaufbau

```
1. Client öffnet WebSocket zu wss://brain.example.com/api/ws?profile=<profile>[&name=<name>]
2. Client sendet: handshake (incl. JWT)
3. Brain antwortet: session_created oder session_resumed
4. Client und Brain tauschen Messages aus
5. Client sendet: disconnect (oder Verbindung bricht ab)
```

### 2.1a URL Query-Parameter

Vor dem Handshake setzt der Client zwei Verbindungs-Eigenschaften über die WebSocket-URL. Sie sind für den Server **vor** der ersten Message bekannt und steuern Verhalten/Routing:

| Param | Pflicht | Werte | Zweck |
|---|---|---|---|
| `profile` | nein (default `web`) | offener String, Shape `^[a-z][a-z0-9_-]{0,31}$` | Connection-Profile. Wählt den Recipe-Profile-Block bei Spawns (siehe [recipes](recipes.md) §6a) |
| `name` | nein | String, Shape `^[a-zA-Z0-9_-]{1,64}$` | Client-Identifier für Logs/UI |
| `clientContext` | nein | urlencodiertes JSON, `de.mhus.vance.api.ws.ClientContext` | Plattform-Info (os/arch/shell/cwd/sandboxEnabled/timezone) — Query-Fallback für Clients, die keine Custom-Header setzen können ([websocket-protocol](websocket-protocol.md) Handshake; [desktop-agent-tools](desktop-agent-tools.md) §7) |

**Profile ist ein offener String, kein Enum.** Der Server prüft nur die Form (Lowercase, Alphanumerisch + `_-`, ≤ 32 Zeichen). Identität wird *nicht* validiert — Tenants können eigene Profilnamen einführen (`ci-bot`, `kiosk`, `slack-relay`, …) und entsprechende Recipe-Profile-Blocks anlegen, ohne dass das Brain im Code geändert werden muss. Was bei einem unbekannten Profilnamen passiert, entscheidet ausschließlich der Recipe-Resolver (Cascade: exact-match-Block → `profiles.default`-Block → Recipe-Base).

**Kanonische Werte** (in `de.mhus.vance.api.ws.Profiles` als String-Konstanten gepflegt; Recipes können sie als Profile-Block-Keys nutzen):

| Wert | Bedeutung |
|---|---|
| `foot` | Terminal-Client (`vance-foot`) — bringt Shell- + Filesystem-Tools + client-seitiges `agent.md` mit |
| `desktop` | Facelift-Desktop-App (Electron) — Web-UI-Oberfläche mit lokalen Capabilities: `client_file_*`/`client_exec_*` nur mit Electron-Bridge + lokaler Freigabe ([desktop-agent-tools](desktop-agent-tools.md)) |
| `web` | Browser-UI (`@vance/vance-face`) — keine lokalen Tools, kein Client-Manual. **Wire-Default** wenn `?profile=` fehlt |
| `mobile` | Mobile-App (geplant) — eingeschränkter Tool-Satz, kürzere Sessions |
| `daemon` | Reservierter Name für `vance-foot -d` Headless-Mode (geplant). Aktuell *kein* Sonderverhalten — Connect läuft durch wie jeder andere String, fällt mangels Recipe-Block auf Default zurück |
| `default` | Pseudo-Profil — wird vom Recipe-Resolver als Catch-all-Key in `profiles.default` verwendet, niemals vom Client gesendet |

**Daemon — geplant, nicht implementiert:** Wenn Daemon-Mode kommt, übernimmt `vance-foot -d` (Spring-Boot ohne JLine/REPL) den Login wie jeder andere Foot-Connect, hängt aber nach dem Connect als reiner Tool-Provider in einer `DaemonRegistry`. Brain-Tools mit `tool_type: daemon` und passendem `daemon_name` routen Calls dorthin. Bis dahin hat der Token `daemon` keinen Sondereffekt im Server — er ist im Spec-Text reserviert, nicht im Code.

Offene Spec-Punkte für die Daemon-Iteration: Konfliktauflösung bei doppeltem `name`, Tool-Manifest dynamisch beim Connect vs. statisch im Brain-Tool-Eintrag, Lifecycle bei JWT-Refresh-Failure, `chat-process`-Spawn-Suppression bei Daemon-Connects.

**Profile-Bindung der Session:** Beim Anlegen einer Session schreibt der Brain das Profile der Connection in `SessionDocument.profile` fest und in jeden gespawnten Process als `connectionProfile`. Die Session ist damit **bindend an dieses Profile gebunden** — ein späterer Resume-Versuch mit einem anderen Profile wird mit `409 Profile Mismatch` abgewiesen (siehe `websocket-protocol.md` §5.1). Grund: Tools/Manuals/Prompt-Defaults wurden beim Spawn per Recipe-Profile-Block aufgelöst; ein Cross-Profile-Resume würde dem neuen Client inkompatible Tools anbieten. `session-list` liefert das Profile in `SessionSummary.profile` mit, damit Picker mismatched Sessions ausblenden oder als unselectable markieren können. Auto-Resume in `session-bootstrap` (ohne explizite `sessionId`) filtert serverseitig automatisch auf das aktuelle Profile.

**Verhältnis zu `client.type` im Handshake** (§2.2): die zwei Felder sind **orthogonal**.
- `profile` (URL-Param) → Verhaltens-Routing: welche Tools/Manuals/Recipe-Defaults gelten
- `client.type` (Handshake-JSON) → Identitäts-Tag: was *ist* dieser Client (`cli`, `slack-bot`, `cron-job`, `external` …) — für Logs, Service-Account-Selection, Audit

Beispiele: ein `external` Robot-Client kann `profile=web` wählen (keine Client-Tools mitbringen). Ein `cli` kann theoretisch `profile=web` setzen, wenn er bewusst auf seine lokalen Tools verzichten will. Konsistenz zwischen den beiden ist Client-Verantwortung, nicht erzwungen.

### 2.2 Handshake

```json
// Client → Brain
{
  "type": "handshake",
  "client": {
    "type": "cli",                    // cli | desktop | mobile | web | cron | webhook
                                      // | brain_linker | external | robot
    "name": "Wiles CLI",              // Human-readable Name
    "version": "1.2.0",
    "is_human": true,
    "capabilities": {
      "chat": true,                   // Kann Chat-Nachrichten anzeigen
      "approval": true,               // Kann Approval-Requests beantworten
      "streaming": true,              // Kann gestreamte Ergebnisse anzeigen
      "notifications": true           // Kann Notifications empfangen
    },
    "tools": [                        // Leere Liste = keine lokalen Tools
      {
        "name": "shell_execute",
        "type": "native",
        "description": "Execute shell commands locally"
      },
      {
        "name": "obsidian_read_note",
        "type": "mcp",
        "mcp_server": "obsidian-mcp-tools",
        "description": "Read notes from local Obsidian vault"
      }
    ]
  },
  "auth": {
    "token": "jwt_abc123..."         // Auth-Token
  },
  "session": {
    "resume": "sess_abc123"          // Optional: bestehende Session fortsetzen
    // oder: "project_id": "proj_5"  // Neue Session in diesem Projekt
  }
}
```

```json
// Brain → Client
{
  "type": "session_created",          // oder "session_resumed"
  "session_id": "sess_abc123",
  "project": {
    "id": "proj_5",
    "name": "Literature Review"
  },
  "active_think_processes": [
    {
      "id": "tp_12",
      "title": "Flash Attention Analyse",
      "status": "paused",
      "pending_tasks": 3
    }
  ],
  "server_tools": ["web_search", "jira_create_issue", "gmail_send"]
}
```

### 2.3 Message-Typen

#### Client → Brain

| Type | Zweck | Payload |
|------|-------|---------|
| `process-start` | Neue Think-Process starten | `{ goal, workflow_id?, input? }` |
| `process-continue` | Nächsten Task ausführen | `{ thinkProcessId }` |
| `process-pause` | Think-Process pausieren | `{ thinkProcessId }` |
| `process-stop` | Think-Process beenden | `{ thinkProcessId }` |
| `process-steer` | Laufender Think-Process neue Info geben | `{ thinkProcessId, message }` |
| `task-list` | Projizierte Taskliste abfragen | `{ thinkProcessId }` |
| `task-move` | Task umpriorisieren | `{ task_id, before_task_id }` |
| `task-cancel` | Task abbrechen | `{ task_id }` |
| `task-rerun` | Task erneut ausführen | `{ task_id }` |
| `task-approve` | Task-Ergebnis freigeben | `{ task_id, approved: true/false }` |
| `memory-add` | Entity hinzufügen | `{ type, title, content, tags }` |
| `memory-search` | RAG-Suche | `{ query, scope?, tags? }` |
| `memory-link` | Relation erstellen | `{ source_id, target_id, type }` |
| `tool-result` | Ergebnis eines Client-Tool-Calls | `{ request_id, result }` |
| `chat` | Chat-Nachricht an den Brain | `{ message }` |
| `disconnect` | Sauber trennen | `{}` |

#### Brain → Client

| Type | Zweck | Payload |
|------|-------|---------|
| `process-status` | Think-Process-Status geändert | `{ thinkProcessId, status, current_task? }` |
| `task-update` | Task-Status geändert | `{ task_id, status, result? }` |
| `task-list` | Antwort auf task-list | `{ thinkProcessId, tasks: [...] }` |
| `tool-request` | Brain braucht Client-Tool | `{ request_id, tool_name, args }` |
| `approval-request` | Brain braucht Freigabe | `{ task_id, result_preview }` |
| `stream-chunk` | LLM-Output Streaming | `{ thinkProcessId, task_id, chunk }` |
| `stream-end` | Streaming fertig | `{ thinkProcessId, task_id }` |
| `notification` | Benachrichtigung | `{ level, message, context? }` |
| `chat` | Brain antwortet auf Chat | `{ message }` |
| `memory-result` | Antwort auf memory-search | `{ results: [...] }` |
| `error` | Fehler | `{ code, message, context? }` |

---

## 3. Externe / Robot-Clients

### 3.1 Was ist ein Robot-Client?

Jedes externe System das sich als Client verbindet und automatisiert mit dem Brain interagiert:

| Robot-Typ | Beispiel | Was er tut |
|----------|---------|-----------|
| **CI/CD Step** | GitHub Actions, Jenkins | Nach Deploy: startet Architektur-Review Think-Process |
| **n8n / Zapier Node** | n8n Workflow | Bei Event: triggert Vancetope-Workflow, wartet auf Ergebnis |
| **Externer Coding-Agent** | IDE- oder CLI-Coding-Assistent mit Vancetope-Tool | Nutzt Vancetope als Deep-Think-Backend für komplexe Fragen |
| **Anderes Vancetope-System** | Vancetope Instanz B | Cross-System Knowledge-Austausch |
| **Custom Script** | Python/Node.js Script | Batch-Import von Dokumenten, Ergebnis-Export |
| **Monitoring-Bot** | Alerting-System | Bei Anomalie: startet Analyse-Think-Process |
| **Slack-Bot** | Slack App | User schreibt im Slack, Bot delegiert an Vancetope |

### 3.2 Handshake eines Robot-Clients

```json
{
  "type": "handshake",
  "client": {
    "type": "external",
    "name": "GitHub Actions CI Bot",
    "version": "1.0.0",
    "is_human": false,
    "capabilities": {
      "chat": false,
      "approval": false,              // Robot kann nicht approven
      "streaming": false,
      "notifications": false
    },
    "tools": [
      {
        "name": "github_api",
        "type": "native",
        "description": "Access GitHub API for repo operations"
      }
    ]
  },
  "auth": {
    "token": "service_token_xyz..."   // Service-Account Token
  },
  "session": {
    "project_id": "proj_vance_dev"
  }
}
```

### 3.3 Typischer Robot-Flow

```
Robot verbindet sich
  → Handshake: type=external, is_human=false, tools=[...]
  → Session wird erstellt

Robot startet Workflow:
  → { type: "process-start", goal: "Review Architecture after deploy v2.3.1",
      workflow_id: "wf_architecture_review",
      input: { commit_sha: "abc123", changed_files: [...] } }

Brain arbeitet:
  → Brain plant Baum, führt Tasks aus
  → Braucht Tool? → Falls Robot-Tool: tool-request an Robot
  → Braucht Approval? → Task wird blocked (Robot kann nicht approven)
     → Notification an menschlichen User

Robot wartet auf Ergebnis:
  → Empfängt: process-status, task-update, stream-chunk
  → Wenn Think-Process fertig: liest Ergebnis

Robot disconnected:
  → Session schließt
  → Falls Think-Process noch läuft: Brain macht autonom weiter
```

### 3.4 Robot-Client der Tools mitbringt

Das Besondere: ein Robot-Client kann **eigene Tools** anmelden. Beispiel: ein CI/CD-Bot bringt `github_api`, `docker_inspect`, `kubectl_get` mit. Der Brain kann diese Tools in seinen Tasks nutzen — solange der Robot verbunden ist.

```
CI-Bot verbindet sich mit Tools: [github_api, docker_inspect]
  → Brain: "Ah, ich kann jetzt GitHub und Docker abfragen"
  → Think-Process-Task: "Prüfe ob der neue Container gesund startet"
  → Brain sendet: tool-request { tool: "docker_inspect", args: { container: "app-v2.3.1" } }
  → CI-Bot führt lokal aus, sendet Ergebnis zurück
  → Brain nutzt Ergebnis für nächsten Denk-Schritt
```

---

## 4. Vancetope als Backend für andere AI-Systeme

### 4.1 Externer Coding-Agent als Client

Ein IDE- oder CLI-Coding-Agent kann Vancetope als Deep-Think-Tool einbinden:

```
User im Coding-Agent: "Analysiere die Architektur dieses Repos gründlich"
Agent:
  → Verbindet sich als Client zum Vancetope Brain
  → Startet Think-Process: "Architektur-Review für repo X"
  → Bringt Tools mit: [shell_execute, read_file, git_log]
  → Brain plant Baum, nutzt die lokalen Tools des Agents
  → Ergebnis fließt zurück in die Agent-Conversation
```

### 4.2 MCP Server Mode

Alternativ: Vancetope exponiert sich als **MCP Server**. Dann kann jedes MCP-fähige System (Desktop-Chats, IDE-Erweiterungen, Coding-Agents) Vancetope als Tool nutzen ohne das Client-Protokoll zu implementieren.

```
MCP Tool: vance_start_engine
  Input: { goal: "...", project_id: "..." }
  Output: { thinkProcessId: "tp_42", status: "running" }

MCP Tool: vance_get_result
  Input: { thinkProcessId: "tp_42" }
  Output: { status: "done", result: "..." }

MCP Tool: vance_search_knowledge
  Input: { query: "...", project_id: "..." }
  Output: { results: [...] }
```

Das ist einfacher als ein voller Client — aber ohne Session, ohne Tools, ohne Streaming. Gut für schnelle Abfragen, nicht für interaktive Arbeit.

### 4.3 Dual-Mode

Vancetope kann beides gleichzeitig anbieten:

```
Vancetope Brain
  ├── WebSocket API (volle Client-Protokoll, Sessions, Tools, Streaming)
  │     ├── CLI Client
  │     ├── Desktop Client
  │     ├── Mobile Client
  │     ├── Web UI (optional)
  │     ├── Cron / Webhook / Linker
  │     └── Externe Robot-Clients
  │
  └── MCP Server (einfache Tool-Calls, stateless)
        ├── Desktop-Chat-Apps
        ├── IDE-Erweiterungen
        ├── Coding-Agents
        └── Andere MCP-fähige Systeme
```

---

## 5. Authentifizierung für externe Clients

| Client-Typ | Auth-Methode |
|-----------|-------------|
| Menschliche Clients | OAuth2 / JWT (User-Login) |
| Cron / Linker | Interner Service-Token (kein externer Auth) |
| Webhook | Shared Secret im Header |
| Externe Robot-Clients | Service-Account + API Key oder OAuth2 Client Credentials |
| MCP Server | API Key im MCP-Config |

### Service-Accounts

Für Robot-Clients gibt es Service-Accounts:

```yaml
service_account:
  id: sa_github_ci
  tenant_id: tenant_acme
  name: "GitHub CI Bot"
  permissions:
    - project: proj_vance_dev
      role: editor                 # kann Think-Processes starten und bearbeiten
    - project: proj_research
      role: viewer                 # kann nur lesen
  api_key: "vance_sk_..."         # verschlüsselt
  created_by: user_mike
  created_at: 2026-04-23
```

---

## 6. Client SDK Varianten

Das TypeScript Client SDK ist für menschliche Clients (CLI, Desktop, Mobile). Für Robot-Clients gibt es leichtgewichtige Varianten:

| Variante | Sprache | Für |
|----------|---------|-----|
| `@vance/sdk` | TypeScript | CLI, Desktop, Mobile, Web |
| `@vance/sdk-lite` | TypeScript | Node.js Bots, n8n Custom Nodes |
| `vance-sdk-python` | Python | Python Scripts, Jupyter Notebooks, ML Pipelines |
| `vance-sdk-java` | Java | JVM-basierte Systeme, Spring-Integrationen |
| REST-Dokumentation | Jede Sprache | Für alles andere — raw WebSocket + JSON |

Die Lite-SDKs wrappen nur das WebSocket-Protokoll und die Message-Typen. Keine UI-Komponenten, keine lokale Tool-Registry.

---

## 7. Beispiele

### n8n Node

```javascript
// n8n Custom Node: Vancetope Deep Think
const ws = new VanceLiteClient({
  url: 'wss://brain.example.com/api/ws',
  apiKey: 'vance_sk_...',
  clientType: 'external',
  clientName: 'n8n Workflow: Weekly Report'
});

await ws.connect({ projectId: 'proj_5' });

const process = await ws.startThinkProcess({
  goal: 'Erstelle Weekly Report aus den Daten der letzten Woche',
  workflowId: 'wf_weekly_report',
  input: { data: inputData }
});

// Warte auf Ergebnis (polling oder event)
const result = await ws.waitForThinkProcess(process.id, { timeout: 300000 });

await ws.disconnect();
return result;
```

### Python Script (Wissenschaftler)

```python
# Batch-Import von Papers in ein Vancetope-Projekt
from vance_sdk import VanceClient

client = VanceClient(
    url='wss://brain.example.com/api/ws',
    api_key='vance_sk_...',
    client_type='external',
    client_name='Paper Import Script'
)

client.connect(project_id='proj_literature_review')

for pdf_path in glob('papers/*.pdf'):
    client.memory_add(
        type='document',
        subtype='paper',
        title=extract_title(pdf_path),
        file=pdf_path,
        tags=['imported', 'unread', '2026']
    )

# Starte Analyse-Think-Process für die neuen Papers
client.start_engine(
    goal='Analysiere die neu importierten Papers',
    workflow_id='wf_paper_analysis'
)

client.disconnect()
```

### GitHub Actions

```yaml
# .github/workflows/architecture-review.yml
name: Architecture Review
on:
  push:
    branches: [main]
    paths: ['src/main/**']

jobs:
  review:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4

      - name: Trigger Vancetope Architecture Review
        uses: vance-ai/github-action@v1
        with:
          brain_url: ${{ secrets.VANCE_URL }}
          api_key: ${{ secrets.VANCE_API_KEY }}
          project_id: proj_vance_dev
          workflow_id: wf_architecture_review
          input: |
            commit_sha: ${{ github.sha }}
            changed_files: ${{ steps.changed.outputs.files }}
          wait_for_result: true
          timeout: 600
```

---

## 8. Umsetzungs-Phasen

| Phase | Was |
|-------|-----|
| **v1 (Phase 4)** | WebSocket-Protokoll definieren, menschliche Clients |
| **v1 (Phase 5)** | TypeScript Client SDK |
| **v2 (Phase 10)** | Lite SDK, Service-Accounts, externe Client-Auth |
| **v2** | MCP Server Mode |
| **v3** | Python SDK, GitHub Action, n8n Node |
| **v3** | Robot-Client Dokumentation + Beispiele |

---

## 9. Zusammenfassung

> **Vancetope ist eine offene Plattform.**
>
> Alles was WebSocket + JSON spricht ist ein gültiger Client.
> Menschliche Clients bringen UIs und lokale Tools.
> Robot-Clients bringen Automatisierung und externe Tools.
> MCP Server Mode gibt leichtgewichtigen Zugang ohne WebSocket.
>
> Das macht Vancetope zum Denk-Backend für beliebige Systeme.

---

*Siehe auch: [execution-modes-trigger](execution-modes-trigger.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [mcp-tool-routing](mcp-tool-routing.md) | [integrations-external-systems](integrations-external-systems.md)*
