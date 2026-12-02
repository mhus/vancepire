# Vancetope — MCP & Tool-Routing

> Definiert wo MCP-Tools leben (Server vs. Client), wie das Routing funktioniert, und was passiert wenn kein Client da ist.
> Siehe auch: [vision](vision.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [integrations-external-systems](integrations-external-systems.md)

---

## 1. Das Problem

Ein Task braucht ein Tool. Wo läuft das Tool?

| Situation | Beispiel | Wo muss es laufen? |
|-----------|---------|-------------------|
| Brain arbeitet autonom, kein Client verbunden | „Erstelle Jira-Issue mit dem Ergebnis" | **Server** — sonst geht's nicht |
| User arbeitet am Desktop | „Lies die Datei ~/papers/review.pdf" | **Client** — Datei liegt lokal |
| Tool existiert nur auf dem Server | „Suche im Web" (API-Key im Server) | **Server** |
| Tool existiert nur beim Client | „Lies meinen Obsidian Vault" (lokal) | **Client** |
| Tool existiert beidseitig | „Suche in Google Drive" (OAuth auf beiden Seiten möglich) | **Egal** — aber Server ist robuster |

---

## 2. Zwei MCP Runtimes

```
┌─────────────────────────────────────────────┐
│              Vancetope Brain                     │
│                                              │
│   Server MCP Client                          │
│     ├── Google Drive MCP Server              │
│     ├── Jira / Confluence MCP Server         │
│     ├── Gmail MCP Server                     │
│     ├── Slack MCP Server                     │
│     ├── Web Search Tool                      │
│     └── ... (remote-fähige Tools)            │
│                                              │
│   Tool Router                                │
│     → Entscheidet: Server oder Client?       │
│     → Fallback wenn Client offline?          │
│                                              │
└──────────────┬───────────────────────────────┘
               │ WebSocket
               │ (Tool-Request / Tool-Result)
┌──────────────▼───────────────────────────────┐
│           Lokaler Client                      │
│                                              │
│   Client MCP Client                          │
│     ├── Obsidian MCP Server (lokaler Vault)  │
│     ├── Filesystem MCP Server                │
│     ├── Git MCP Server                       │
│     ├── IDE MCP Server                       │
│     ├── Lokale DB Tools                      │
│     └── ... (lokal-gebundene Tools)          │
│                                              │
│   Native Tools (kein MCP)                    │
│     ├── Shell Execution                      │
│     ├── File Read/Write                      │
│     └── Process Management                   │
│                                              │
└──────────────────────────────────────────────┘
```

### Server-MCP

| Aspekt | Details |
|--------|---------|
| **Wann** | Immer verfügbar, 24/7 |
| **Für** | Remote-APIs, Cloud-Services, alles was einen API-Key braucht |
| **Vorteil** | Autonomer Betrieb — Brain kann nachts Jira-Issues erstellen |
| **Nachteil** | Kein Zugriff auf lokale Ressourcen des Users |
| **Auth** | API-Keys und OAuth-Tokens im Brain (verschlüsselt in MongoDB) |

### Client-MCP

| Aspekt | Details |
|--------|---------|
| **Wann** | Nur wenn ein Client verbunden ist |
| **Für** | Lokale Dateien, lokale Apps, lokale MCP-Server die der User schon hat |
| **Vorteil** | Zugriff auf alles Lokale, User hat MCP-Server ggf. schon konfiguriert |
| **Nachteil** | Offline wenn Laptop zu ist |
| **Auth** | Läuft lokal, nutzt die lokalen Credentials des Users |

---

## 3. Tool Registry

Jedes Tool das Vancetope kennt hat einen **Location-Typ**:

```yaml
tools:
  - name: jira_create_issue
    location: server               # server | client | both | prefer_server | prefer_client
    mcp_server: jira-mcp
    description: "Erstellt ein Jira-Issue"

  - name: read_local_file
    location: client
    type: native                    # native (kein MCP, direkt im Client SDK)
    description: "Liest eine lokale Datei"

  - name: obsidian_read_note
    location: client
    mcp_server: obsidian-mcp
    description: "Liest eine Notiz aus dem lokalen Obsidian Vault"

  - name: google_drive_search
    location: both                  # Server und Client können das
    mcp_server: google-drive-mcp
    prefer: server                  # Bei 'both': welche Seite bevorzugt?
    description: "Sucht in Google Drive"

  - name: shell_execute
    location: client
    type: native
    description: "Führt einen Shell-Befehl lokal aus"

  - name: web_search
    location: server
    type: built_in
    description: "Web-Suche"
```

### Location-Typen

| Typ | Bedeutung |
|-----|----------|
| `server` | Nur auf dem Server. Immer verfügbar. |
| `client` | Nur auf dem Client. Nur wenn verbunden. |
| `both` | Auf beiden Seiten verfügbar. `prefer` bestimmt Standard. |
| `prefer_server` | Shorthand für `both` + `prefer: server` |
| `prefer_client` | Shorthand für `both` + `prefer: client` |

---

## 4. Tool Router

Der Brain hat einen **Tool Router** der bei jedem Tool-Call entscheidet:

```
Task braucht Tool X
  │
  ├── Location = server?
  │     → Server führt aus. Fertig.
  │
  ├── Location = client?
  │     ├── Client verbunden?
  │     │     → Tool-Request via WebSocket an Client
  │     │     → Client führt aus, sendet Result zurück
  │     └── Client NICHT verbunden?
  │           → Task wird als 'blocked' markiert
  │           → blocked_reason: "Wartet auf Client für Tool: read_local_file"
  │           → Brain macht mit anderen Tasks weiter (wenn vorhanden)
  │           → Wenn Client sich verbindet → Task wird automatisch re-queued
  │
  ├── Location = both?
  │     ├── prefer = server?
  │     │     → Server führt aus.
  │     └── prefer = client?
  │           ├── Client verbunden? → Client führt aus.
  │           └── Client nicht da? → Fallback auf Server.
  │
  └── Tool unbekannt?
        → Task failed mit Fehler
```

### Fallback-Strategie

Das ist der Kern: **was passiert wenn der Brain autonom arbeitet und ein Client-Tool braucht?**

Dieser Fall tritt insbesondere in **Autonomous Sessions** auf (siehe [execution-and-persistence §3.2](execution-and-persistence.md)) — dort ist per Definition kein Client da, der `location: client`-Tools ausführen könnte. Die unten stehenden Strategien gelten dort regulär; in Interactive Sessions nur, solange der Client temporär nicht verbunden ist.

| Strategie | Verhalten | Konfigurierbar per |
|-----------|----------|-------------------|
| **block** | Task wird `blocked`, wartet auf Client | Default für `location: client` |
| **skip** | Task wird übersprungen, nächster Task | Think-Process-Setting |
| **fallback** | Nutzt Server-Alternative wenn vorhanden | Tool-Config `fallback_tool` |
| **queue** | Task kommt in eine „pending-client" Queue | Default für autonomen Betrieb |

```yaml
- name: read_local_file
  location: client
  offline_strategy: block          # block | skip | queue

- name: google_drive_search
  location: both
  prefer: client
  offline_strategy: fallback       # fällt auf Server-Version zurück
```

---

## 5. Client-Tool-Discovery

Wenn ein Client sich verbindet, meldet er seine verfügbaren Tools an:

```json
// Client → Brain bei Connect
{
  "type": "client_connected",
  "session_id": "sess_123",
  "client_type": "desktop",
  "available_tools": [
    {
      "name": "obsidian_read_note",
      "type": "mcp",
      "mcp_server": "obsidian-mcp-tools"
    },
    {
      "name": "shell_execute",
      "type": "native"
    },
    {
      "name": "read_local_file",
      "type": "native"
    },
    {
      "name": "git_status",
      "type": "native"
    }
  ]
}
```

Der Brain merged das mit seiner Server-Tool-Registry:

```
Server-Tools (immer da):
  jira_create_issue, gmail_send, web_search, google_drive_search, ...

+ Client-Tools (jetzt verfügbar):
  obsidian_read_note, shell_execute, read_local_file, git_status, ...

= Aktive Tool-Registry für diese Session
```

Wenn der Client disconnected, werden die Client-Tools aus der aktiven Registry entfernt. Laufende Tasks die Client-Tools brauchen werden `blocked`.

---

## 6. Tool-Routing im Task-Baum

Tasks können explizit angeben welche Tools sie brauchen:

```yaml
- id: extract_from_paper
  goal: "Extrahiere Kernthesen aus Paper"
  tools: [read_local_file]          # braucht Client
  execution_target: auto             # Router entscheidet

- id: create_jira_story
  goal: "Erstelle Jira Story aus Ergebnis"
  tools: [jira_create_issue]        # Server-Tool
  execution_target: auto

- id: analyze_code
  goal: "Analysiere den Code im Repo"
  tools: [shell_execute, git_status] # Client-Tools
  execution_target: client            # explizit Client
```

`execution_target`:
- `auto` — Router entscheidet basierend auf Tool-Location
- `server` — muss auf dem Server laufen
- `client` — muss auf dem Client laufen
- `any` — egal, nimm was verfügbar ist

---

## 7. Typische Konfigurationen

### Wissenschaftler (Desktop Client)

```
Server-MCP:
  - Google Scholar Search
  - Gmail (Paper-Anfragen senden)
  - Google Drive (geteilte Dokumente)

Client-MCP:
  - Obsidian Vault (lokale Notizen)
  - Zotero (lokale Bibliothek)
  - LaTeX Compiler (lokal)

Client Native:
  - Filesystem (Papers lesen)
  - PDF-Extraktion (lokal)
```

### Entwickler (CLI Client)

```
Server-MCP:
  - Jira (Issues erstellen)
  - Confluence (Docs lesen/schreiben)
  - Slack (Notifications)

Client-MCP:
  - Git MCP Server
  - IDE MCP Server (VS Code)

Client Native:
  - Shell (Befehle ausführen)
  - Filesystem (Code lesen/schreiben)
  - Build-Tools (Maven, npm)
```

### Autonomer Nacht-Betrieb (kein Client)

```
Nur Server-MCP verfügbar:
  - Web Search (Recherche)
  - Google Drive (Dokumente lesen)
  - Gmail (Ergebnis-Zusammenfassung senden)
  - Jira (Issues erstellen)

Tasks die Client-Tools brauchen:
  → blocked, warten auf nächste Client-Verbindung
```

---

## 8. Think-Process-Tool-Konfiguration

Pro Think-Process kann konfiguriert werden welche Tools verfügbar sind:

```yaml
engine:
  id: eng_literature_review
  tools:
    server: [web_search, google_drive_search, gmail_send]
    client: [obsidian_read_note, read_local_file, zotero_search]
    auto_fallback: true    # Bei Client-Offline auf Server-Alternative fallen
```

Das verhindert dass ein Think-Process unnötige Tools hat (z.B. ein Analyse-Think-Process braucht kein `shell_execute`) und macht das LLM-Toolset pro Think-Process fokussierter.

---

## 9. Umsetzungs-Phasen

| Phase | Was |
|-------|-----|
| **v1 (Phase 2)** | Nur Server-seitige Tools, hardcoded (Web Search, etc.) |
| **v1 (Phase 5)** | Client Native Tools (Shell, Filesystem) via WebSocket |
| **v1.5 (Phase 6)** | Server-MCP Client: erste MCP-Server im Brain |
| **v2 (Phase 10)** | Client-MCP: Client meldet lokale MCP-Server an |
| **v2 (Phase 10)** | Tool Router mit Fallback-Strategien |
| **v2 (Phase 10)** | Tool-Discovery bei Client-Connect |
| **v3** | Think-Process-spezifische Tool-Konfiguration |
| **v3** | MCP-Server Hot-Reload (neue Tools ohne Restart) |

---

*Siehe auch: [integrations-external-systems](integrations-external-systems.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [vision](vision.md)*
