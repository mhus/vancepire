# Vancetope — Knowledge Graph & Erkenntnisse

> Wie Vancetope nicht nur Wissen speichert, sondern Beziehungen abbildet und perspektivisch aktiv Verbindungen findet.
> Erweiterbar angelegt: v1 einfach, spätere Phasen zunehmend intelligent.
> Siehe auch: [memory-knowledge-management](memory-knowledge-management.md) | [vision](vision.md) | [architecture-scopes-clients](architecture-scopes-clients.md)

---

## 1. Designprinzip: Erweiterbar von Anfang an

Das Datenmodell wird von Tag 1 so gebaut, dass es einen vollständigen Knowledge Graph tragen kann. Aber die Features werden stufenweise aktiviert:

| Phase | Was | Brain-Intelligenz |
|-------|-----|-------------------|
| **v1** | Dokumente + einfache Beziehungen | Keine — User und Think-Processes setzen Beziehungen manuell |
| **v2** | Typed Relations, Insights als Entity-Typ | Think-Process-Tasks können Beziehungen als Output produzieren |
| **v3** | Brain Linker Hintergrundprozess | Brain sucht aktiv Widersprüche, Stützungen, Lücken |
| **v4** | Vollständiger Knowledge Graph mit Confidence | Automatische Synthese, Lücken-Erkennung, Graph-Queries |

Das heißt: v1 braucht keine KI-gestützte Graph-Analyse. Aber die Collections, Felder und Indizes sind schon da.

---

## 2. Datenmodell (von Anfang an komplett)

### 2.1 Entities

Alles im Knowledge-System ist eine Entity. In MongoDB eine Collection `entities`:

```yaml
id: ent_abc123
tenant_id: tenant_1              # v2+, aber Feld existiert ab v1
scope:
  group_id: grp_1                # optional
  project_id: proj_5
  thinkProcessId: tp_12              # optional — null = Projekt-Scope
  node_id: node_7_1              # optional — null = Think-Process-Scope

type: document                   # Enum, siehe unten
subtype: paper                   # Frei, typ-spezifisch

title: "Attention is All You Need"
content: "..."                   # Text-Inhalt, Summary, oder null bei Dateien
file_ref: "files/proj_5/vaswani2017.pdf"  # optional — Pfad zum Binary

tags: [attention, transformer, foundational, 2017]
metadata:                        # Frei strukturiert, typ-spezifisch
  author: "Vaswani et al."
  year: 2017
  relevance: high

status: active                   # active | stale | superseded | archived
confidence: null                 # 0.0-1.0, nur für insights/claims (v2+)

source:                          # Herkunft
  type: user_upload              # user_upload | user_manual | think_process_result | tool_output | brain_linker
  thinkProcessId: null
  node_id: null

created_at: 2026-04-23T10:00:00
updated_at: 2026-04-23T14:30:00
created_by: user                 # user | engine | brain_linker
```

### 2.2 Entity-Typen

Von Anfang an im Enum, auch wenn v1 nicht alle aktiv nutzt:

| Typ | v1 | Beschreibung |
|-----|-----|-------------|
| `document` | aktiv | Datei, PDF, Upload |
| `note` | aktiv | Freitext-Notiz |
| `result` | aktiv | Think-Process-Task-Ergebnis |
| `fact` | aktiv | Einzelner Fakt ("Deadline ist 15.06.") |
| `folder` | aktiv | Organisationscontainer mit `children` |
| `claim` | **Feld da, UI v2** | Behauptung aus einer Quelle |
| `insight` | **Feld da, UI v2** | Destillierte Erkenntnis |
| `hypothesis` | **Feld da, UI v2** | Zu prüfende Annahme |
| `question` | **Feld da, UI v2** | Offene Frage |
| `entity` | **Feld da, UI v2** | Konzept, Person, Methode, System |

### 2.3 Relations

Eigene Collection `relations`:

```yaml
id: rel_001
type: cites                      # Enum, siehe unten
source_id: ent_abc123            # Entity die die Beziehung hat
target_id: ent_def456            # Entity auf die sie zeigt
direction: directed              # directed | bidirectional

scope:
  project_id: proj_5
  thinkProcessId: tp_12              # optional

confidence: null                 # 0.0-1.0 (v3+)
evidence: null                   # Freitext: warum diese Beziehung (v3+)

tags: []
metadata: {}

source:                          # Wer hat die Beziehung erstellt
  type: user_manual              # user_manual | think_process_result | brain_linker
  thinkProcessId: null
  node_id: null

created_at: 2026-04-23T14:00:00
created_by: user                 # user | engine | brain_linker
```

### 2.4 Relation-Typen

Alle von Anfang an im Enum definiert. v1 nutzt nur die einfachen:

#### Inhaltliche Beziehungen

| Relation | v1 | Beschreibung |
|----------|-----|-------------|
| `relates_to` | aktiv | Generische Verbindung ("hat was miteinander zu tun") |
| `supports` | **Enum da, v2** | A stützt B |
| `contradicts` | **Enum da, v2** | A widerspricht B |
| `extends` | **Enum da, v2** | A erweitert B |
| `refines` | **Enum da, v2** | A präzisiert B |
| `depends_on` | **Enum da, v2** | A setzt B voraus |
| `answers` | **Enum da, v2** | A beantwortet B |
| `raises` | **Enum da, v2** | A wirft Frage B auf |
| `compares_to` | **Enum da, v2** | A wird verglichen mit B |

#### Herkunftsbeziehungen

| Relation | v1 | Beschreibung |
|----------|-----|-------------|
| `extracted_from` | aktiv | A wurde extrahiert aus B |
| `derived_from` | aktiv | A wurde abgeleitet aus B |
| `produced_by` | aktiv | A wurde erzeugt von Think-Process B |
| `cites` | aktiv | A zitiert B |
| `input_for` | aktiv | A war Input für Task B |

#### Zeitliche Beziehungen

| Relation | v1 | Beschreibung |
|----------|-----|-------------|
| `version_of` | aktiv | A ist neue Version von B |
| `supersedes` | **Enum da, v2** | A ersetzt B |
| `invalidated_by` | **Enum da, v2** | A wurde ungültig durch B |

---

## 3. Was v1 konkret kann

### 3.1 Einfache Beziehungen manuell setzen

User und Think-Processes können Beziehungen erstellen:

```
# User im Client
memory link vaswani2017.pdf --relates-to flash_attention.pdf
memory link extraktion_ergebnis --extracted-from vaswani2017.pdf
memory link notiz_hypothese --cites paper_x paper_y

# Think-Process-Task Output
Ein extract-Knoten erzeugt automatisch:
  result_doc --extracted_from-- input_doc
  result_doc --produced_by-- engine/node
```

### 3.2 Automatische Herkunfts-Beziehungen

Der Brain setzt bei Task-Ausführung automatisch:

| Event | Relation | Automatisch |
|-------|----------|------------|
| Task bekommt Input-Dokument | `input_for` | Ja |
| Task erzeugt Ergebnis | `produced_by` + `derived_from` | Ja |
| Task referenziert explizit ein Dokument | `extracted_from` oder `cites` | Ja |
| User lädt neue Version hoch | `version_of` | Ja (wenn gleicher Titel/Tag) |

### 3.3 Einfache Graph-Queries

```
# Finde alles was mit einem Dokument zusammenhängt
GET /api/entities/{id}/relations

# Finde alle Ergebnisse die aus einem bestimmten Paper stammen
GET /api/entities?related_to={id}&relation=extracted_from

# Finde alle Dokumente ohne Beziehungen (Orphans)
GET /api/entities?orphans=true&scope=project/proj_5
```

### 3.4 Einfache Visualisierung

Desktop/Web Client zeigt:
- Dokument-Detail-Ansicht mit „Related" Sektion
- Einfache Verbindungslinien zwischen Dokumenten
- Keine Force-Graph-Visualisierung in v1 — nur Listen

---

## 4. Was v2 hinzufügt: Typed Relations + Insights

### 4.1 Think-Process-Tasks produzieren typisierte Beziehungen

Ein `analyze`-Knoten kann jetzt als Output nicht nur Text liefern, sondern auch Relations:

```yaml
- id: analyze_comparison
  goal: "Vergleiche Flash Attention mit Reformer"
  output_types: [result, relations]
  # LLM-Output wird geparst:
  #   → result als Dokument gespeichert
  #   → Relations wie "Flash supports Hypothesis X" werden extrahiert
```

### 4.2 Insights und Claims als Entity-Typen

User und Think-Processes können jetzt explizit Insights und Claims anlegen:

```
memory insight "Flash Attention optimiert IO, nicht Compute" \
  --derived-from extraktion_flash.md roofline_analysis.md \
  --supports hypothesis_sparse_orthogonal
```

### 4.3 Confidence-Werte

Relations und Insights bekommen Confidence-Scores:
- Manuell: User setzt Confidence
- Think-Process-basiert: Verify-Knoten bewertet Confidence
- Später (v3): Brain Linker berechnet aus Evidenz-Menge

### 4.4 Reichere Visualisierung

- Graph-Ansicht pro Projekt (D3 Force-Graph)
- Farbkodierung nach Entity-Typ und Relation-Typ
- Filter nach Confidence, Scope, Tags

---

## 5. Was v3 hinzufügt: Brain Linker

### 5.1 Hintergrundprozess

Ein eigener Brain-Task der periodisch oder event-getriggert läuft:

```yaml
# Brain Linker als spezielle Think-Process-Art
think_engine: brain_linker
trigger:
  - on: new_entity              # neues Dokument/Ergebnis
  - on: cron                    # periodisch
    schedule: "*/30 * * * *"    # alle 30 min
  - on: user_request            # "Finde Verbindungen"
scope: project
```

### 5.2 Linker-Strategien (einzeln aktivierbar)

| Strategie | Was sie tut | LLM-Kosten |
|-----------|-------------|------------|
| **Widerspruchs-Scan** | Neue Claims gegen bestehende prüfen | Mittel |
| **Stützungs-Scan** | Neue Evidence gegen Hypothesen prüfen | Mittel |
| **Orphan-Linking** | Unverbundene Entities verbinden | Niedrig (Embedding-Vorfilter) |
| **Synthese-Vorschlag** | N Claims zum gleichen Thema → Insight vorschlagen | Hoch |
| **Lücken-Erkennung** | Hypothesen ohne Evidence, unbeantwortete Fragen | Niedrig |

Jede Strategie ist einzeln ein-/ausschaltbar und hat ein eigenes Token-Budget.

### 5.3 Vorfilter über Embeddings

Bevor der LLM gefragt wird, filtert der Brain per Cosine-Similarity:

```
Neuer Claim C
  → Embedding von C berechnen
  → Top-20 ähnlichste bestehende Claims/Insights finden
  → Nur diese 20 dem LLM vorlegen: "Widerspricht C einem davon?"
  → Spart ~95% der LLM-Calls
```

---

## 6. Was v4 hinzufügt: Vollständiger Knowledge Graph

- Graph-Traversal-Queries: "Zeige den Pfad von Paper A zu Hypothese Z"
- Automatische Confidence-Berechnung aus Evidenz-Netzwerk
- Cross-Projekt-Verknüpfungen auf Gruppen-Ebene
- Timeline-Ansicht: wie hat sich eine Erkenntnis entwickelt
- Export als Wissensbasis (JSON-LD, RDF, oder einfach Markdown)
- Ggf. Migration von MongoDB-Adjazenzlisten zu Neo4j wenn nötig

---

## 7. MongoDB-Schema (v1-ready, v4-fähig)

### Collection: `entities`

```javascript
{
  _id: ObjectId,
  tenant_id: String,              // v2+, Index
  scope: {
    group_id: String,             // optional, Index
    project_id: String,           // Index
    thinkProcessId: String,            // optional, Index
    node_id: String               // optional
  },
  type: String,                   // Index, Enum
  subtype: String,                // optional
  title: String,                  // Text-Index für Suche
  content: String,                // optional, für RAG-Chunking
  file_ref: String,               // optional, Pfad zum Binary
  tags: [String],                 // Index (Multikey)
  metadata: Object,               // frei strukturiert
  status: String,                 // Index, Enum
  confidence: Number,             // optional, 0.0-1.0
  source: {
    type: String,                 // Enum
    thinkProcessId: String,
    node_id: String
  },
  children: [ObjectId],           // für type=folder
  created_at: Date,               // Index
  updated_at: Date,
  created_by: String              // user | engine | brain_linker
}

// Indizes:
// { "scope.project_id": 1, "type": 1 }
// { "scope.thinkProcessId": 1 }
// { "tags": 1 }
// { "status": 1 }
// { "title": "text", "content": "text" }  // Volltext-Suche
```

### Collection: `relations`

```javascript
{
  _id: ObjectId,
  tenant_id: String,
  type: String,                   // Index, Enum
  source_id: ObjectId,            // Index, Ref → entities
  target_id: ObjectId,            // Index, Ref → entities
  direction: String,              // directed | bidirectional
  scope: {
    project_id: String,           // Index
    thinkProcessId: String             // optional
  },
  confidence: Number,             // optional, 0.0-1.0
  evidence: String,               // optional, Freitext
  tags: [String],
  metadata: Object,
  source: {
    type: String,                 // user_manual | think_process_result | brain_linker
    thinkProcessId: String,
    node_id: String
  },
  created_at: Date,
  created_by: String
}

// Indizes:
// { "source_id": 1, "type": 1 }
// { "target_id": 1, "type": 1 }
// { "scope.project_id": 1 }
// Compound für Graph-Traversal:
// { "source_id": 1, "target_id": 1 }
```

### Collection: `entity_embeddings`

```javascript
{
  _id: ObjectId,
  entity_id: ObjectId,            // Ref → entities
  chunk_index: Number,            // 0-basiert, für Multi-Chunk-Dokumente
  chunk_text: String,             // der eingebettete Text
  embedding: [Number],            // Vektor (1536-dim o.ä.)
  scope: {
    project_id: String,           // für Scope-Filter bei RAG
    thinkProcessId: String
  },
  created_at: Date
}

// Vector-Index (MongoDB Atlas):
// { "embedding": "vectorSearch" }
// Filter-Index:
// { "scope.project_id": 1 }
```

---

## 8. API (v1)

### Entities

```
POST   /api/entities                       → Entity erstellen
GET    /api/entities?scope=...&type=...&tags=...  → Gefiltert listen
GET    /api/entities/{id}                  → Entity lesen
PUT    /api/entities/{id}                  → Entity updaten
DELETE /api/entities/{id}                  → Entity löschen (soft: status=archived)

POST   /api/entities/{id}/upload           → Datei zu Entity hochladen
GET    /api/entities/{id}/file             → Datei herunterladen

POST   /api/entities/search                → RAG-Suche
         Body: { query: "...", scope: "...", tags: [...] }
```

### Relations

```
POST   /api/relations                      → Relation erstellen
GET    /api/entities/{id}/relations         → Alle Relations einer Entity
GET    /api/relations?type=...&scope=...    → Gefiltert listen
DELETE /api/relations/{id}                  → Relation löschen
```

### Graph-Queries (v2+)

```
GET    /api/graph/neighbors/{id}?depth=2   → Nachbarn bis Tiefe N
GET    /api/graph/path?from=...&to=...     → Pfad zwischen zwei Entities
GET    /api/graph/orphans?scope=...        → Unverbundene Entities
GET    /api/graph/contradictions?scope=... → Alle Widersprüche (v3+)
```

---

## 9. Zusammenfassung der Phasen

```
v1: Dokumente + Tags + einfache Relations (cites, extracted_from, relates_to)
    Automatische Herkunfts-Relations bei Task-Ausführung
    MongoDB-Schema ist komplett, UI zeigt "Related"-Listen
    RAG-Suche Scope-aware

v2: Typed Relations (supports, contradicts, extends, ...)
    Insights, Claims, Hypotheses als Entity-Typen
    Think-Processes produzieren Relations als Output
    Confidence-Werte
    Graph-Visualisierung im Client

v3: Brain Linker Hintergrundprozess
    Aktive Widerspruchs- und Stützungs-Erkennung
    Synthese-Vorschläge
    Lücken-Erkennung
    Embedding-Vorfilter für LLM-Kosten

v4: Vollständiger Knowledge Graph
    Cross-Projekt-Verknüpfungen
    Timeline / Versionshistorie
    Automatische Confidence-Berechnung
    Ggf. Neo4j-Migration
```

In jeder Phase: das Datenmodell ändert sich NICHT. Es werden nur mehr Felder befüllt und mehr Logik aktiviert.

---

*Siehe auch: [memory-knowledge-management](memory-knowledge-management.md) | [vision](vision.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [workflows](workflows.md)*
