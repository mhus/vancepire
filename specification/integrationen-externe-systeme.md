# Vancetope — Integrationen & externe Systeme

> **Stand Vancepire:** Dies ist ein Konzeptpapier. Die Integrationen von Vancetope für Google, Microsoft und Slack gibt es in Vancepire nicht; vorhanden sind MCP, Tool-Packs, SMTP und IMAP.

> Definiert was Vancetope selbst macht, was externe Tools machen, und wie die Verbindung aussieht.
> Kernprinzip: Vancetope denkt, externe Tools verwalten.
> Siehe auch: [vision](vision.md) | multi-user-collaboration | [memory-knowledge-management](memory-knowledge-management.md)

---

## 1. Designprinzip

**Vancetope ist ein Denk-System, kein Produktivitäts-Suite.**

Vancetope baut nicht nach:
- Kein Dokumenten-Editor (dafür gibt es Google Docs, Notion, Obsidian)
- Kein Projektmanagement-Tool (dafür gibt es Jira, Linear, Things)
- Kein Dateispeicher (dafür gibt es Google Drive, Dropbox)
- Kein Literaturverwaltung (dafür gibt es Zotero, Mendeley)
- Kein Chat/Messaging (dafür gibt es Slack, Teams)

Stattdessen: **Vancetope integriert sich mit diesen Tools** und nutzt sie als Datenquellen und Aktionsziele.

---

## 2. Was Vancetope selbst macht vs. was extern bleibt

| Funktion | Vancetope | Extern | Begründung |
|----------|-------|--------|-----------|
| **Denken / Planen** | Ja — Kern-Feature | — | Das IST Vancetope |
| **Task-Bäume** | Ja — Think-Process-Tasks | — | Kern-Feature |
| **Knowledge Graph** | Ja — Insights, Relations | — | Kern-Feature |
| **Memory / RAG** | Ja — Entities, Embeddings | — | Braucht Scope-Awareness |
| **Dokumente speichern** | Referenzen + Metadaten + Cache | Original bleibt extern | Vancetope ist nicht der Master für Dateien |
| **Dokumente editieren** | Nein | Google Docs, Notion, Obsidian | Vancetope kann Entwürfe erzeugen, Editing extern |
| **Todo-Listen (manuell)** | Nein | Things, Todoist, Jira | Vancetope hat Task-Bäume, keine manuellen Todos |
| **Projekt-Management** | Nein | Jira, Linear | Vancetope plant Denkprozesse, nicht Sprints |
| **Literaturverwaltung** | Nein | Zotero, Mendeley, BibTeX | Vancetope liest und versteht Papers, verwaltet aber keine Bibliothek |
| **Code-Verwaltung** | Nein | Git, GitHub | CLI-Client kann Git bedienen |
| **Kommunikation** | Notifications only | Slack, Email, Teams | Vancetope informiert, chattet nicht |
| **Kalender** | Nein | Google Calendar | Ggf. Trigger: „Deadline in 3 Tagen" |

---

## 3. Externe Dokument-Sourcen

### 3.1 Das Problem

Wissen liegt nicht nur in Vancetope. Ein Wissenschaftler hat:
- Papers in Zotero
- Notizen in Obsidian
- Draft-Dokumente in Google Docs
- Daten in lokalen Ordnern
- Code in Git-Repos
- Team-Wissen in Confluence
- Referenzen als BibTeX

Vancetope muss dieses Wissen **lesen und verstehen** können, ohne es zu duplizieren.

### 3.2 Zwei Integrations-Muster

#### Muster A: Import (Kopie in Vancetope)

```
Externe Quelle → Vancetope importiert → Entity in Memory → RAG-indiziert
```

- Vancetope hat eine Kopie des Dokuments
- Unabhängig von der Quelle (Quelle kann offline gehen)
- Risiko: Kopie veraltet wenn Original sich ändert
- Gut für: PDFs, Papers, statische Referenzen

#### Muster B: Connector (Live-Verbindung)

```
Externe Quelle ← Vancetope liest bei Bedarf → Cache + Entity-Referenz → RAG-indiziert
```

- Vancetope hält nur eine Referenz + Cache
- Bei Zugriff: frische Daten von der Quelle
- Sync-Strategie: periodisch, on-access, oder webhook
- Gut für: Google Drive, Confluence, Git-Repos (lebende Dokumente)

### 3.3 Connector-Architektur

```
┌─────────────────────────────────────────┐
│              Vancetope Brain                 │
│                                          │
│  Source Registry                         │
│    ├── Connector: Google Drive           │
│    ├── Connector: Zotero                 │
│    ├── Connector: Local Filesystem       │
│    ├── Connector: Confluence             │
│    ├── Connector: Git Repository         │
│    ├── Connector: BibTeX File            │
│    └── Connector: Obsidian Vault         │
│                                          │
│  Sync Think-Process                             │
│    ├── Periodischer Scan (configurable)  │
│    ├── Webhook-Listener (wenn verfügbar) │
│    └── On-Demand Fetch                   │
│                                          │
│  Processing Pipeline                     │
│    ├── Text-Extraktion (PDF, DOCX, etc.) │
│    ├── Metadaten-Extraktion              │
│    ├── Chunking + Embedding              │
│    └── Entity + Relation Erstellung      │
└─────────────────────────────────────────┘
```

### 3.4 Connector-Typen

| Connector | Quelle | Auth | Sync | Was Vancetope sieht |
|-----------|--------|------|------|----------------|
| **Google Drive** | Ordner/Dateien in Drive | OAuth2 | Webhook + periodisch | Dokumente, Sheets, Slides als Text |
| **Zotero** | Bibliothek, Collections | API Key | Periodisch | Papers mit Metadaten (Autor, Jahr, Abstract, Tags) |
| **BibTeX** | `.bib` Datei | Dateizugriff | On-change | Referenzen mit Metadaten |
| **Local Filesystem** | Ordner auf der Maschine | CLI-Client | On-demand | Dateien, via CLI-Client gelesen |
| **Git Repository** | Repo (lokal oder remote) | SSH/Token | On-demand / Hook | Code, README, Issues |
| **Confluence** | Spaces, Pages | OAuth2/Token | Periodisch | Wiki-Seiten als Text |
| **Notion** | Databases, Pages | API Key | Periodisch | Seiten, Datenbanken als strukturierte Daten |
| **Obsidian Vault** | Vault-Ordner | Dateizugriff | On-change | Markdown-Notizen mit Links und Tags |
| **Slack** | Channels, Threads | OAuth2 | Webhook | Nachrichten, Threads als Kontext |
| **Jira** | Issues, Epics | OAuth2/Token | Webhook | Tickets mit Status, Beschreibung, Kommentare |
| **Web URL** | Beliebige URL | — | On-demand | Seiteninhalt als Text |

### 3.5 Connector in MongoDB

```yaml
id: conn_google_drive_papers
type: google_drive
tenant_id: tenant_acme
project_id: proj_5                    # oder null für Team/Tenant-weit
config:
  folder_id: "1AbCdEfG..."
  include_patterns: ["*.pdf", "*.docx"]
  exclude_patterns: ["_archive/*"]
auth:
  type: oauth2
  token_ref: "vault://secrets/gdrive_token"  # verschlüsselt
sync:
  strategy: periodic                  # periodic | webhook | on_demand
  interval_minutes: 60
  last_sync: 2026-04-23T14:00:00
  last_status: success
auto_tagging:
  enabled: true
  tags: [external, google-drive, papers]
auto_relations:
  enabled: true                       # Automatisch Relations zwischen importierten Docs
status: active                        # active | paused | error
```

### 3.6 Was passiert beim Sync

```
1. Connector scannt Quelle
   → Neue/geänderte Dateien identifizieren

2. Für jede neue/geänderte Datei:
   → Text extrahieren (PDF, DOCX, HTML, Markdown)
   → Metadaten extrahieren (Autor, Datum, Titel)
   → Entity erstellen/updaten in Memory
        type: document
        subtype: external
        source: { type: connector, connector_id: conn_google_drive_papers }
        file_ref: cache/gdrive/1AbCdEfG/paper.pdf  (lokaler Cache)
        external_ref: "https://drive.google.com/file/d/..."  (Original-URL)

3. RAG-Pipeline
   → Chunking + Embedding
   → Scope-aware indizieren

4. Optional: Auto-Relations
   → Neue Dokumente gegen bestehende prüfen (v2+, via Brain Linker)
```

---

## 4. Aktionen in externe Systeme

Vancetope liest nicht nur — er kann auch in externe Systeme schreiben:

| Aktion | System | Beispiel |
|--------|--------|---------|
| **Dokument erstellen** | Google Docs, Obsidian | Think-Process-Ergebnis als Draft in Google Docs anlegen |
| **Issue erstellen** | Jira, Linear, GitHub | Aus Task-Ergebnis ein Ticket erzeugen |
| **Nachricht senden** | Slack, Email | Notification wenn Think-Process fertig |
| **Datei speichern** | Google Drive, lokales FS | Export von Ergebnis-Dokumenten |
| **Notiz anlegen** | Obsidian, Notion | Insight als Notiz in Obsidian-Vault |
| **Referenz hinzufügen** | Zotero, BibTeX | Gefundenes Paper zur Bibliothek hinzufügen |

Diese Aktionen sind **Tools** die der Brain oder der Client ausführen kann:
- Remote-Tools (Google Docs, Jira, Slack) → Brain führt aus
- Lokale Tools (Obsidian Vault, lokales FS) → Client führt aus

---

## 5. Manuelle Todo-Listen

### 5.1 Braucht Vancetope eigene Todos?

**Nein — aber Vancetope kann Todos in externen Systemen erzeugen und tracken.**

Der Unterschied:
- **Think-Process-Tasks** sind Denk-Aufgaben die der Brain ausführt. Nicht manuell.
- **Manuelle Todos** sind Aufgaben für den Menschen: „Email schreiben", „Meeting vorbereiten". Das gehört in Things, Todoist, Jira.

Was Vancetope kann:
- Aus einem Think-Process-Ergebnis ein Todo für den User ableiten und in das externe System schreiben
- Den Status von externen Todos lesen (via Connector) und im Kontext einer Think-Process berücksichtigen
- „Blockers" erkennen: Think-Process wartet auf manuelles Todo bevor sie weitermachen kann

### 5.2 Integration-Pattern

```
Think-Process-Task "Identifiziere nächste Schritte"
  → Ergebnis: "User muss Paper X beschaffen und Betreuer kontaktieren"
  → Brain erzeugt:
      - Jira-Issue: "Paper X beschaffen" (via Jira-Connector)
      - Todoist-Task: "Betreuer kontaktieren" (via Todoist-Connector)
  → Think-Process-Task wird als "blocked" markiert
      blocked_by: [jira_issue_123, todoist_task_456]
  → Wenn externe Todos erledigt → Connector meldet Status
  → Think-Process kann continue
```

---

## 6. Dokument-Bearbeitung

### 6.1 Vancetope erzeugt, extern wird editiert

Vancetope kann Dokumente **erzeugen** (Think-Process-Output: Draft eines Papers, einer Analyse, einer Story). Aber das Editieren passiert extern:

```
Think-Process "Paper Draft" 
  → Ergebnis: Markdown-Text des Drafts
  → User sagt: "Exportiere nach Google Docs"
  → Brain erstellt Google Doc via Connector
  → User editiert in Google Docs
  → Bei nächstem Sync: Vancetope liest die aktuelle Version
  → Think-Process "Review Draft" nutzt die editierte Version als Input
```

### 6.2 Round-Trip Pattern

```
Vancetope erzeugt Draft → Export in externes System → User editiert extern
      ↑                                                    │
      └────── Connector synct geänderte Version zurück ────┘
```

Das ist sauberer als einen eigenen Editor zu bauen. Vancetope ist der Denker, nicht der Schreibtisch.

---

## 7. MCP als universeller Connector

Viele der oben genannten Integrationen existieren bereits als **MCP Server**:
- Google Drive MCP
- Slack MCP
- Jira/Confluence MCP
- GitHub MCP
- Obsidian MCP

Statt für jeden Service einen eigenen Connector zu bauen, könnte Vancetope MCP als universelles Integrations-Protokoll nutzen:

```
Vancetope Brain
  └→ MCP Client
       ├── Google Drive MCP Server
       ├── Slack MCP Server
       ├── Jira MCP Server
       ├── Obsidian MCP Server
       └── Custom MCP Server (für eigene Integrationen)
```

### Vorteile
- Hunderte existierende MCP Server
- Standardisiertes Protokoll
- Community-maintained
- Neuer Service = neuer MCP Server installieren, kein Vancetope-Code nötig

### Nachteile
- MCP ist für Tool-Calls optimiert, nicht für Bulk-Sync
- Kein nativer Webhook/Polling-Support
- Ggf. Hybrid nötig: MCP für Einzelaktionen, eigene Connectoren für Sync

### Empfehlung
- **MCP für Aktionen** (Issue erstellen, Nachricht senden, Datei lesen)
- **Eigene Connectoren für Sync** (periodischer Scan, Webhook-Listener, Bulk-Import)
- **MCP als Tool-Layer für Think-Processes** (Think-Process hat Zugriff auf MCP-Tools: „Suche in Google Drive")

---

## 8. Connector-Architektur im Brain

```
┌──────────────────────────────────────────────┐
│                 Vancetope Brain                    │
│                                                │
│  ┌──────────────┐    ┌───────────────────┐    │
│  │ MCP Client   │    │ Sync Connectors   │    │
│  │              │    │                   │    │
│  │ Tool-Calls:  │    │ Bulk-Import:      │    │
│  │ - read file  │    │ - Google Drive    │    │
│  │ - create doc │    │ - Zotero          │    │
│  │ - post msg   │    │ - Confluence      │    │
│  │ - search     │    │ - Obsidian Vault  │    │
│  │              │    │ - Git Repo        │    │
│  │ Für Think-Processes  │    │ - BibTeX          │    │
│  │ und Brain    │    │                   │    │
│  └──────────────┘    │ Periodisch oder   │    │
│                      │ Webhook-getriggert │    │
│                      └──────────┬────────┘    │
│                                 ▼              │
│                    ┌────────────────────┐      │
│                    │ Processing Pipeline│      │
│                    │ Text-Extraktion    │      │
│                    │ Metadaten          │      │
│                    │ Chunking+Embedding │      │
│                    │ Entity+Relations   │      │
│                    └────────────────────┘      │
└──────────────────────────────────────────────┘
```

---

## 9. Umsetzungs-Phasen

| Phase | Was | Wann |
|-------|-----|------|
| **v1** | Manueller Import (Upload), lokales Filesystem via CLI-Client | Phase 3 (Memory) |
| **v1.5** | MCP Client im Brain — Think-Processes können MCP-Tools nutzen | Phase 5 |
| **v2** | Erste Sync-Connectoren: Google Drive, Obsidian Vault | Phase 6+ |
| **v2** | Export-Aktionen: Dokument in Google Docs erstellen, Jira-Issue | Phase 6+ |
| **v3** | Weitere Connectoren: Zotero, Confluence, Notion, Slack, BibTeX | Phase 8+ |
| **v3** | Webhook-Listener für Live-Sync | Phase 8+ |
| **v4** | External Todo-Tracking (blocked_by externe Tasks) | Phase 10+ |

---

## 10. Zusammenfassung

> **Vancetope denkt. Externe Tools verwalten.**
>
> Vancetope baut keine Editoren, keine Todo-Listen, keine Dateimanager.
> Stattdessen liest Vancetope aus externen Quellen (Connectors + MCP),
> denkt darüber nach (Think-Processes + Knowledge Graph),
> und schreibt Ergebnisse in externe Systeme zurück (MCP + Export).
>
> Der Kreislauf: Extern → Import → Denken → Export → Extern

---

*Siehe auch: [vision](vision.md) | multi-user-collaboration | [memory-knowledge-management](memory-knowledge-management.md) | [knowledge-graph](knowledge-graph.md)*
