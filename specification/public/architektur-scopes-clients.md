# Vancetope — Architektur: Scopes & Clients

> **Stand Vancepire:** Es gibt genau einen Server-Prozess. Was hier über Home Pods, Entry Pods, Lease Holder und autonome Sessions auf eigenen Pods steht, beschreibt Vancetope.

> Definiert die Hierarchie der Scopes, das Client-Modell und das Session-Konzept.
> Siehe auch: [vision](vision.md) | [workflows](workflows.md)

---

## 1. Scope-Hierarchie

Fünf Ebenen, von außen nach innen. Jede Ebene hat eigenes Memory das nach unten vererbt wird.

| Ebene | Lebensdauer | Beispiel | Memory-Inhalt |
|-------|-------------|----------|---------------|
| **Tenant** | Ewig | „Wiles Vancetope" | API-Keys, Preferences, Billing (v2+) |
| **Projekt-Gruppe** | Monate/Jahre | „Doktorarbeit", „Vancetope Dev" | Übergreifende Fakten, Begriffe, Personen |
| **Projekt** | Wochen/Monate | „Literature Review", „Brain Architecture" | Projekt-Kontext, Referenz-Dokumente, Tool-Config |
| **Session** | Stunden/Tage | „Montag vormittag Arbeitssession" | Chat-Verlauf, temporärer Kontext, Undo-History |
| **Think-Process** | innerhalb einer Session | „Papers zu Attention analysieren" | Process-Ziel, Task-Baum, Zwischenergebnisse |

### Memory-Kaskade (Sichtbarkeit nach unten)

```
Tenant Memory
  └→ Projekt-Gruppe Memory
       └→ Projekt Memory
            └→ Session Memory
                 └→ Think-Process Memory
```

Jeder Knoten sieht sein eigenes Memory plus alles darüber. Seitlich (zwischen Processes derselben Session, zwischen Sessions, zwischen Projekten) ist nichts sichtbar — Austausch nur über die gemeinsame Elternebene.

Internen Sub-Fokus innerhalb eines Think-Process (z.B. einzelne Task-Baum-Knoten) verwalten die Think-Engine-Implementierungen selbst — das ist keine globale Scope-Ebene mehr.

### Vereinfachung für v1

- **Tenant:** Ignorieren, aber `tenantId` Feld überall vorsehen
- **Projekt-Gruppe:** Optional — kann in v1 flach bleiben (nur Projekte)
- **Pflicht in v1:** Projekt → Session → Think-Process

---

## 2. Sessions

Eine Session ist ein **zusammenhängender Arbeitsblock** — nicht eine WebSocket-Connection und nicht ein einzelner Denkprozess. Sie ist in v1 gleichzeitig der **Owner-Scope** aller Think-Processes, die in ihr gestartet werden.

### Eigenschaften

| Aspekt | Beschreibung |
|--------|-------------|
| **Dauer** | Stunden bis Tage. „Ich arbeite heute vormittag an der Analyse" |
| **Scope** | Gehört zu einem Projekt. Ist Owner ihrer Think-Processes. |
| **Client-Bindung** | 0 oder 1 lokaler Client gleichzeitig (plus gespeicherter Fingerprint, siehe [think-engines §6](think-engines.md)) |
| **Inhalt** | Chat-Verlauf dieser Arbeitsphase, ihre Think-Processes, temporäre Notizen |
| **Persistenz** | In MongoDB. Überlebt Client-Disconnects |
| **Ende** | Explizit geschlossen oder Timeout — beendet auch alle zugehörigen Processes |

### Session ≠ Connection ≠ Think-Process

```
Session        lebt Stunden/Tage              → ein Arbeitsfenster
Think-Process  lebt innerhalb einer Session   → der Denkprozess
Connection     lebt Minuten                   → eine WebSocket-Verbindung
```

- Eine Session kann beliebig viele Think-Processes parallel besitzen.
- In v1 gehört jeder Think-Process fest zu einer Session und wandert **nicht** auf andere Sessions. Umhängen (inkl. Übergabe an eine Autonomous Session zur Fernsteuerung) ist v2 — siehe [think-engines §10](think-engines.md).
- Eine Connection ist die technische Verbindung eines Clients an eine Session.

### Session hat maximal einen lokalen Client

```
Session
  └→ 0 oder 1 Client (CLI / Desktop / Mobile) via WebSocket
```

Nicht mehrere gleichzeitig. Das eliminiert Synchronisations-Komplexität. Wenn ein neuer Client sich an eine Session bindet, wird der alte getrennt.

Die Web UI ist **kein Client** im Session-Sinne. Sie greift stateless auf die Brain-API zu und ist nicht an Sessions gebunden.

### Suspend-Kaskade

Session-Status und Process-Status sind gekoppelt: geht die Session in `suspended` (Client weg, aber Session lebt weiter), gehen **alle** ihre Think-Processes mit in `suspended`. Grund: die Processes können jederzeit client-lokale Tools brauchen (Filesystem, Shell, Git), und die sind ohne Client nicht verfügbar. Beim Resume der Session gehen sie wieder auf `ready` — vorbehaltlich der Fingerprint-Policy (siehe [think-engines §6](think-engines.md)).

### Zwei Session-Typen: Interactive vs. Autonomous

Sessions existieren in zwei Ausprägungen. Der Typ wird bei Erstellung festgelegt und ist danach fix.

| Typ | Pod-Binding | Client-Tool-Nutzung | Lebt ohne Client? |
|-----|-------------|---------------------|-------------------|
| **Interactive** | am **Home Pod** des Projekts (Entry Pod proxied) | ja (Shell, Filesystem, Git, Client-MCP) | nein — Processes werden bei Disconnect suspended |
| **Autonomous** | **Lease Holder** mit TTL-Lease, fernsteuerbar | nein (nur server-side Tools) | ja — läuft auf dem Lease Holder weiter |

Interactive Sessions sind der Normalfall für aktives Arbeiten. Sie laufen auf dem Home Pod ihres Projekts (dem Brain-Prozess, der das Projekt geclaimt hat — Workspace und stateful Tools leben dort); Clients connecten an einen beliebigen Brain-Prozess (Entry Pod), der die WS-Verbindung zum Home Pod proxied. Autonomous Sessions sind der Mechanismus für autonomen Brain-Betrieb (Vision §6) — sie leben auf einem TTL-basierten Lease Holder und werden von Clients über REST-Forwards ferngesteuert. In v1 startet ein Think-Process direkt in dem Session-Typ, in dem er angelegt wird; Umhängen zwischen den Typen ist v2.

Jede Interactive Session bekommt beim Erzeugen **automatisch einen Session-Chat-Think-Process**. Welche Think-Engine dafür verwendet wird, liest der `SessionService` aus dem Setting `session.defaultChatEngine`:

- Initial / Entwicklungs-Phase: `ford` (minimal, keine Tools — siehe [ford-engine](ford-engine.md)) als Walking Skeleton.
- Zielzustand: `arthur` (reaktiv, mit Tools, orchestriert Worker-Processes — siehe [arthur-engine](arthur-engine.md)).

Der Chat-Process ist der primäre Interaktionskanal der Session. Autonomous Sessions haben keinen Chat-Process.

Persistenz-Details, Pod-Ownership, Lease-Mechanismus und Command-Routing stehen in [execution-und-persistenz](../execution-und-persistenz.md).

---

## 3. Client-Modell

### Zwei Kategorien

| | Lokale Clients | Brain Web UI |
|--|----------------|-------------|
| **Verbindung** | WebSocket, Session-gebunden | REST, stateless |
| **Lokale Tools** | Ja (Filesystem, Shell, Git, etc.) | Nein |
| **Session-Bindung** | Ja — genau einer pro Session | Nein |
| **Installation** | Ja (App/Binary) | Nein (nur Browser) |
| **Zweck** | Produktives Arbeiten, lokale Execution | Monitoring, Review, leichtes Editing |

### Tech Stack: TypeScript durchgängig

Alle Clients bauen auf einem gemeinsamen **TypeScript Client SDK**:

```
TypeScript Client SDK
  ├── WebSocket-Kommunikation mit Brain
  ├── Session-Management (connect, disconnect, resume)
  ├── Lokale Tool-Registry und -Execution (Node.js APIs)
  ├── Task-Empfang und Ergebnis-Rückmeldung
  └── Streaming von Brain-Output
```

Darauf bauen alle UIs:

```
Client SDK (TypeScript)
  ├── CLI (Node.js + Ink/Readline)
  ├── Desktop (Electron + React)
  ├── Mobile (React Native oder PWA)
  └── Shared UI Components (React)
         ├── Baum-Visualisierung (D3)
         ├── Think-Process-Dashboard
         ├── Chat-Interface
         └── Memory-Browser
```

### Lokale Clients im Detail

#### CLI Client

| Aspekt | Details |
|--------|---------|
| **Zielgruppe** | Entwickler |
| **Runtime** | Node.js |
| **UI** | Terminal (Ink oder Readline) |
| **Lokale Tools** | Voll — Shell, Filesystem, Git, Code-Analyse, Build-Tools |
| **Plattform** | macOS, Linux, Windows |

#### Desktop Client

| Aspekt | Details |
|--------|---------|
| **Zielgruppe** | Wissensarbeiter, Wissenschaftler |
| **Runtime** | Electron (Node.js Backend + Chromium Frontend) |
| **UI** | React — Baum-Visualisierung, Dashboard, Drag-and-drop, Chat |
| **Lokale Tools** | Voll — Filesystem, lokale Skripte, PDF-Verarbeitung, ggf. LaTeX |
| **Plattform** | macOS, Linux, Windows |
| **Code-Sharing** | UI-Komponenten shared mit Web UI und Mobile |

#### Mobile Client

| Aspekt | Details |
|--------|---------|
| **Zielgruppe** | Alle — unterwegs |
| **Runtime** | React Native oder PWA |
| **UI** | Reduzierte Variante der Desktop-Komponenten |
| **Features** | Think-Process-Status, Task-Review, Steering, Chat, Approval, Notizen |
| **Lokale Tools** | Eingeschränkt — kein Shell, kein Git, aber Kamera, Dateien, Spracheingabe |
| **Plattform** | iOS, Android |

### Brain Web UI

| Aspekt | Details |
|--------|---------|
| **Zielgruppe** | Alle — wenn kein Client installiert |
| **Runtime** | React SPA im Browser |
| **Verbindung** | REST + ggf. Server-Sent Events für Live-Updates |
| **Features** | Dashboard, Think-Process-Übersicht, Baum-Ansicht (read/light-edit), Memory-Browser, Ergebnis-Review |
| **Lokale Tools** | Keine |
| **Session-Bindung** | Keine |
| **Code-Sharing** | Shared React-Komponenten mit Desktop/Mobile |

---

## 4. Gesamtarchitektur

```
┌──────────────────────────────────────────────────────────┐
│                 TypeScript Client SDK                      │
│   WebSocket · Session · Local Tools · Task Runner          │
├──────────┬───────────────┬───────────────────────────────┤
│ CLI      │ Desktop       │ Mobile                         │
│ Node.js  │ Electron+React│ React Native / PWA             │
│ Terminal │ Volle UI      │ Reduzierte UI                  │
│ Alle     │ Alle lokale   │ Eingeschränkte                 │
│ lokale   │ Tools         │ lokale Tools                   │
│ Tools    │               │                                │
└────┬─────┴──────┬────────┴──────────┬────────────────────┘
     │            │                   │
     └────────────┼───────────────────┘
                  │ WebSocket (max 1 pro Session)
                  ▼
┌──────────────────────────────────────────────────────────┐
│                     Vancetope Brain                           │
│                   Java / Spring Boot                      │
│                                                           │
│  Think-Process Registry · Task-Baum · Memory Manager             │
│  LLM Orchestration · Invalidation · Tool Dispatcher       │
│  Session Manager · Lane Serializer                        │
│  Autonomer Betrieb (Cron, Background Think-Processes)             │
│                                                           │
│  REST API  ◄─── Brain Web UI (React SPA, stateless)       │
│  WebSocket ◄─── Lokale Clients (Session-gebunden)         │
│                                                           │
├──────────────────────────────────────────────────────────┤
│  MongoDB · LLM Providers · Remote Tools                   │
└──────────────────────────────────────────────────────────┘
```

### Sprachaufteilung

| Komponente | Sprache | Begründung |
|-----------|---------|-----------|
| **Brain** | Java 25 / Spring Boot 4 | Erfahrung, Prototyp existiert, langchain4j + langgraph4j, Kubernetes-nativ. Verbindlicher Stack: [java-cli-modulstruktur](../java-cli-modulstruktur.md) §1.5 |
| **Client SDK** | TypeScript | Ein SDK für alle Clients, Node.js für lokale Tools |
| **CLI** | TypeScript / Node.js | SDK direkt nutzen |
| **Desktop** | TypeScript / Electron + React | SDK + UI, volle lokale Tools via Node.js |
| **Mobile** | TypeScript / React Native oder PWA | Gleiche Codebase wie Desktop (reduziert) |
| **Web UI** | TypeScript / React | Shared Komponenten mit Desktop |
| **Shared UI** | React-Komponentenbibliothek | Baum, Dashboard, Chat — einmal bauen, überall nutzen |

---

## 5. Lanes

Lanes sind **Execution-Queues die Serialisierung garantieren**.

| Lane-Typ | Scope | Zweck |
|----------|-------|-------|
| **Think-Process Lane** | 1 pro Think-Process | Verhindert dass zwei Lifecycle-Aufrufe desselben Process gleichzeitig laufen |
| **Project Lane** | 1 pro Projekt | Serialisiert projektweite Operationen (Memory-Updates, etc.) |

Wenn ein Client `continue` sagt und die Process-Lane gerade busy ist (Brain arbeitet am nächsten Task), wird der Request queued. Kein Race-Condition, kein verschränkter State.

---

## 6. Wie ein Arbeitstag aussieht

```
08:00  Wissenschaftler öffnet Desktop Client (Electron)
       → Verbindet sich mit Projekt „Literature Review"
       → Erstellt neue (Interactive) Session
       → Startet Think-Process (deep-think): „Papers zu Transformer-Effizienz"
       → Brain plant Task-Baum, Wissenschaftler arbeitet 3 Tasks durch
       → Pausiert den Process

09:30  Startet zweiten Think-Process: „Hypothese: Sparse Attention skaliert besser"
       → Brain plant Baum, arbeitet ersten Task
       → Wissenschaftler gibt Feedback via Steering
       → Brain integriert, passt Baum an

10:00  Desktop Client disconnected (Meeting)
       → Session geht in suspended → beide Processes ebenfalls suspended
       → Brain wartet, keine autonome Fortsetzung (Interactive Session)

12:00  Checkt auf dem Handy (Mobile Client / PWA)
       → Neuer Fingerprint (andere machineId) → Resume der Desktop-Session verweigert
       → Sieht Session-Liste read-only: Status der laufenden Processes, letzte Ergebnisse
       → Kann optional eine neue Mobile-Session im selben Projekt eröffnen
       → Disconnected

14:00  Zurück am Rechner, Desktop Client wieder offen
       → Gleicher Fingerprint → Resume der ursprünglichen Session
       → Processes gehen von suspended zurück auf ready
       → Continue bei Process 1 → Brain schickt lokalen Task
       → Desktop führt ihn aus (PDF parsen), Ergebnisse fließen in den Baum

18:00  Entwickler-Kollege nutzt CLI Client für anderes Projekt
       → Eigene Session, eigenes Projekt
       → Brain schickt Shell-Tasks → CLI führt aus
       → Gleicher Brain, verschiedene Arbeitskontexte

20:00  Wissenschaftler checkt Brain Web UI im Browser zu Hause
       → Sieht Gesamtstatus aller Processes (quer über Sessions/Projekte)
       → Liest Ergebnis-Zusammenfassungen
       → Keine lokale Execution nötig, kein Client-Install
```

**Hinweis zu autonomer Fortsetzung:** Das obige Szenario nutzt eine Interactive Session — wenn der Client weg ist, ruhen die Processes. Wer seinen Denkprozess während eines Meetings weiterlaufen lassen will, kann in v2 den Process auf eine Autonomous Session umhängen (Fernsteuerung ohne Client-Abhängigkeit). In v1 ist das nicht implementiert.

---

*Siehe auch: [vision](vision.md) | [workflows](workflows.md) | [brainstorming think flow](../reference/brainstorming think flow.md)*
