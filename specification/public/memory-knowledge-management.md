# Vancetope — Memory & Knowledge Management

> Definiert wie Wissen in Vancetope strukturiert, gespeichert, getaggt und durchsuchbar gemacht wird.
> Siehe auch: [vision](vision.md) | [architektur-scopes-clients](architektur-scopes-clients.md) | [workflows](workflows.md)

---

## 1. Problem mit dem bisherigen Konzept

Das Memory-Modell aus dem [brainstorming think flow](../reference/brainstorming think flow.md) und dem Prototyp ist zu simpel:
- Flache Liste von Strings (`GlobalMemoryService`)
- Kein Dateibezug — nur Text
- Keine Struktur — kein Ordner, keine Akte, kein Zusammenhang
- Kein Tagging — nicht filterbar, nicht kategorisierbar
- Kein RAG — nicht semantisch durchsuchbar
- Keine Scope-Isolation — alles ist global oder gar nicht

Für ein echtes Projektsystem braucht es ein **Knowledge-Management-System** als integralen Teil des Brain.

---

## 2. Was Memory in Vancetope eigentlich ist

Memory ist nicht nur „Fakten die sich der Brain merkt". Es ist das gesamte Wissen das in einem Scope akkumuliert wird. Das umfasst:

| Typ | Beispiele | Herkunft |
|-----|-----------|----------|
| **Fakten** | „Betreuer ist Prof. Müller", „Deadline ist 15.06." | User, Think-Process-Ergebnis |
| **Dateien** | PDFs, Papers, Bilder, Code-Snippets | User-Upload, Think-Process-Output, Tool-Ergebnis |
| **Notizen** | Freitext-Notizen, Zusammenfassungen, Ideen | User, Think-Process-Ergebnis |
| **Ergebnisse** | Output eines Task-Knotens, Zwischen- und Endergebnisse | Think-Process-Execution |
| **Referenzen** | Links, Zitate, Querverweise zwischen Dokumenten | Think-Process, User |
| **Strukturierte Daten** | Tabellen, JSON, YAML-Konfigurationen | Tools, Think-Process-Output |

---

## 3. Organisationsstruktur

### 3.1 Dokumente als Grundeinheit

Alles in Memory ist ein **Dokument**. Ein Dokument hat:

```yaml
id: doc_abc123
scope: think-process/tp_12          # oder project/proj_5, group/grp_1
type: note                     # note | file | result | fact | reference
title: "Zusammenfassung: Attention is All You Need"
content: "..."                 # Text-Inhalt oder Dateipfad
mime_type: text/markdown       # oder application/pdf, image/png, etc.
tags: [attention, transformer, foundational, 2017]
source:
  type: think_process_result          # user_upload | think_process_result | tool_output | manual
  thinkProcessId: tp_12
  node_id: node_7_1
created_at: 2026-04-23T10:00:00
updated_at: 2026-04-23T14:30:00
metadata:
  author: "Vaswani et al."
  year: 2017
  relevance: high
```

### 3.2 Ordner / Akten

Dokumente können in **Ordnern** organisiert werden. Ein Ordner ist selbst ein Dokument vom Typ `folder`:

```yaml
id: doc_folder_papers
scope: project/proj_5
type: folder
title: "Papers"
tags: [literature]
children:
  - doc_abc123    # Attention is All You Need
  - doc_def456    # Sparse Attention Survey
  - doc_ghi789    # Flash Attention Paper
```

Ordner können verschachtelt sein:
```
Projekt: Literature Review
  └── Papers/
  │     ├── Foundational/
  │     │     ├── Attention is All You Need.pdf
  │     │     └── BERT.pdf
  │     ├── Efficiency/
  │     │     ├── Flash Attention.pdf
  │     │     └── Sparse Attention Survey.pdf
  │     └── Unread/
  └── Notizen/
  │     ├── Hypothese 1.md
  │     └── Widersprüche.md
  └── Ergebnisse/
        ├── Think-Process: Paper-Analyse/
        │     ├── Extraktion Vaswani.md
        │     └── Extraktion Flash Attention.md
        └── Think-Process: Hypothesen-Check/
              └── Gegenargumente.md
```

### 3.3 Tagging-System

Tags sind frei definierbar und hierarchisch nutzbar:

```
Tags:
  #attention          → Thema
  #efficiency         → Thema
  #foundational       → Kategorie
  #hypothesis         → Dokumenttyp
  #contradiction      → Status
  #unread             → Workflow-Status
  #high-relevance     → Bewertung
  #thinkProcess:tp_12      → automatisch gesetzt bei Think-Process-Ergebnis
  #2017               → Jahr
```

Tags können bei der Suche kombiniert werden:
- „Alle Papers mit `#attention` und `#efficiency`"
- „Alle Ergebnisse mit `#contradiction`"
- „Alles `#unread` im Projekt"

---

## 4. Scope-gebundenes Memory

Jeder Scope hat seinen eigenen Memory-Bereich. Dokumente gehören zu genau einem Scope, sind aber in höheren Scopes sichtbar.

### 4.1 Scope-Zugehörigkeit

| Scope | Typischer Inhalt |
|-------|-----------------|
| **Projekt-Gruppe** | Übergreifende Fakten, globale Referenzen, Team-Wissen |
| **Projekt** | Projekt-Dokumente, Papers, Referenz-Material, Konfiguration |
| **Session** | Chat-Verlauf, temporärer Kontext einer Arbeitsphase |
| **Think-Process** | Think-Process-Notizen, Zwischenergebnisse, Think-Process-spezifischer Kontext |

### 4.2 Sichtbarkeitsregel

Ein Think-Process sieht:
1. Eigenes Think-Process-Memory
2. Session-Memory der eigenen Session
3. Projekt-Memory des eigenen Projekts
4. Projekt-Gruppe-Memory der eigenen Gruppe

Ein Think-Process sieht NICHT:
- Memory anderer Think-Processes (nur über explizite Referenz)
- Memory anderer Sessions
- Memory anderer Projekte
- Memory anderer Projekt-Gruppen

### 4.3 Promotion / Demotion

Dokumente können zwischen Scopes verschoben werden:
- **Promote:** Think-Process-Ergebnis → Projekt-Memory (wenn es projektübergreifend relevant ist)
- **Demote:** Projekt-Dokument → Think-Process-spezifisch (wenn es nur für eine Think-Process gilt)
- **Auto-Promote:** Bestimmte Tags triggern automatische Promotion (z.B. `#project-relevant`)

---

## 5. RAG-Indizierung

### 5.1 Grundprinzip

Jedes Dokument wird beim Erstellen/Aktualisieren in einen **VectorStore** indiziert. Der VectorStore ist Scope-aware — Queries werden gegen den richtigen Scope-Bereich ausgeführt.

### 5.2 Indizierungs-Pipeline

```
Dokument erstellt/aktualisiert
  → Chunking (Markdown-Abschnitte, PDF-Seiten, etc.)
  → Embedding (via langchain4j `EmbeddingModel`)
  → Speichern in VectorStore mit Scope-Metadaten
       scope: think-process/tp_12
       session: sess_7
       project: proj_5
       group: grp_1
       tags: [attention, efficiency]
       doc_id: doc_abc123
       doc_type: note
```

### 5.3 Scope-aware RAG-Query

Wenn ein Think-Process einen RAG-Query macht:

```
Query: "Was wissen wir über Sparse Attention Skalierbarkeit?"
Scope: Think-Process tp_12, Session sess_7, Projekt proj_5, Gruppe grp_1

→ Suche in VectorStore mit Filter:
    (scope = think-process/tp_12)
    OR (scope = session/sess_7)
    OR (scope = project/proj_5)
    OR (scope = group/grp_1)
  
→ Ergebnisse gewichtet nach Scope-Nähe:
    Think-Process-Memory: Gewicht 1.0 (am relevantesten)
    Session-Memory:       Gewicht 0.8
    Projekt-Memory:       Gewicht 0.5
    Gruppe-Memory:        Gewicht 0.3
```

### 5.4 Tag-Filter in RAG

RAG-Queries können zusätzlich nach Tags gefiltert werden:

```
Query: "Skalierbarkeit"
Tags: [#efficiency, #benchmark]
→ Nur Chunks aus Dokumenten die BEIDE Tags haben
```

### 5.5 Was indiziert wird

| Dokumenttyp | Chunking-Strategie |
|-------------|-------------------|
| Markdown-Notizen | Abschnitte (## Headings als Separator) |
| PDFs | Seiten, ggf. Absätze bei textlastigen PDFs |
| Think-Process-Ergebnisse | Gesamter Output als ein Chunk (meist kurz genug) |
| Fakten | Jeder Fakt als eigener Chunk |
| Code-Snippets | Gesamter Snippet als ein Chunk |
| Strukturierte Daten | Key-Value-Paare als einzelne Chunks |

### 5.6 VectorStore-Technologie

| Option | Pro | Contra |
|--------|-----|--------|
| **MongoDB Atlas Vector Search** | Gleiche DB wie Rest, kein Extra-Service | Weniger ausgereift als spezialisierte Lösungen |
| **Qdrant** | Performant, gute Filter, Open Source | Zusätzlicher Service |
| **pgvector (PostgreSQL)** | Bewährt, SQL-Queries | Zweite DB neben MongoDB |
| **Embedded (In-Memory)** | Einfach für v1 | Skaliert nicht |

**Empfehlung:** MongoDB Atlas Vector Search für v1 — ein Service, eine DB, alles drin. Migration zu Qdrant wenn Performance-Bedarf wächst. langchain4j abstrahiert den VectorStore über `EmbeddingStore` ohnehin.

---

## 6. Memory-Operationen

### 6.1 Für den User (via Client)

```
memory add "Deadline ist 15. Juni"              → Fakt zum aktuellen Scope
memory upload paper.pdf --tags attention,2024   → Datei mit Tags hochladen
memory search "Sparse Attention"                → Semantische Suche
memory browse                                    → Ordner-Ansicht im aktuellen Scope
memory tag doc_abc123 --add important            → Tag hinzufügen
memory promote doc_abc123 --to project           → Hochstufen auf Projekt-Ebene
memory list --tags hypothesis --scope engine     → Gefilterte Auflistung
```

### 6.2 Für den Brain (automatisch)

```
Bei Think-Process-Start:
  → Lade relevantes Memory in Think-Process-Kontext
  → RAG-Index für diesen Scope vorbereiten

Bei Task-Execution:
  → RAG-Query gegen Scope-Kaskade
  → Ergebnis wird automatisch als Dokument gespeichert
  → Auto-Tagging basierend auf Knoten-Typ (extract→#extraction, verify→#verification)

Bei Task-Änderung:
  → Betroffene Ergebnis-Dokumente als #stale markieren
  → Re-Indizierung nach neuer Ausführung
```

### 6.3 Für Think-Processes (via Tools)

Think-Processes haben Memory-Tools zur Verfügung:

```
memory_store(content, tags, scope)     → Dokument speichern
memory_query(question, tags, scope)    → RAG-Suche
memory_list(tags, scope)               → Dokumente auflisten
memory_read(doc_id)                    → Dokument lesen
memory_tag(doc_id, tags)               → Tags setzen
```

---

## 7. Zusammenspiel mit Task-Baum

### 7.1 Input-Memory

Jeder Task-Knoten kann **Input-Dokumente** referenzieren:

```yaml
- id: extract_paper_1
  goal: "Extrahiere Kernthesen"
  input_docs: [doc_abc123]         # Explizite Referenz
  input_query: "Sparse Attention"  # Oder RAG-Query
  input_tags: [#unread, #attention] # Oder Tag-Filter
```

### 7.2 Output-Memory

Jedes Task-Ergebnis wird automatisch als Dokument gespeichert:

```yaml
id: doc_result_node_7_1
scope: think-process/tp_12
type: result
title: "Extraktion: Attention is All You Need"
tags: [extraction, attention, foundational, #auto:node_7_1]
source:
  type: think_process_result
  thinkProcessId: tp_12
  node_id: node_7_1
```

### 7.3 Memory-Anreicherung durch den Baum

Der Task-Baum produziert ständig neues Wissen:
```
extract    → neue Fakten, Zusammenfassungen
analyze    → neue Erkenntnisse, Bewertungen  
verify     → Bestätigungen, Widersprüche
synthesize → aggregierte Dokumente
```

Dieses Wissen fließt automatisch ins Think-Process-Memory und ist für nachfolgende Tasks via RAG verfügbar. Der Baum baut sich sein eigenes Wissen auf.

---

## 8. Beispiel: Wissenschaftler-Workflow

```
Projekt: "Transformer-Effizienz Review"

Projekt-Memory:
  ├── Papers/
  │     ├── vaswani2017.pdf         #foundational #attention
  │     ├── dao2022_flashattention.pdf  #efficiency #hardware
  │     └── kitaev2020_reformer.pdf     #efficiency #sparse
  ├── Fakten/
  │     ├── "Betreuer: Prof. Müller"
  │     ├── "Deadline: 15.06.2026"
  │     └── "Fokus: Inference-Effizienz, nicht Training"
  └── Referenzen/
        └── survey_overview.md       #meta #survey

Think-Process "Paper-Analyse" Memory:
  ├── Ergebnisse/
  │     ├── extraktion_vaswani.md    #extraction #foundational
  │     ├── extraktion_flash.md      #extraction #efficiency
  │     └── vergleich_methoden.md    #synthesis #comparison
  └── Notizen/
        ├── "Flash Attention optimiert IO, nicht Compute"  #insight
        └── "Reformer und Flash Attention sind orthogonal"  #insight

Think-Process "Hypothesen-Check" Memory:
  ├── Ergebnisse/
  │     └── gegenargumente.md        #verification #hypothesis
  └── Notizen/
        └── "Hypothese 1 hält unter Einschränkung X"  #finding
```

RAG-Query in Think-Process "Hypothesen-Check":
```
"Was sind die Hardware-Anforderungen von Flash Attention?"

→ Durchsucht:
  1. Think-Process "Hypothesen-Check" Memory (nichts relevant)
  2. Projekt Memory → findet dao2022_flashattention.pdf Chunks
  3. Auch: Ergebnisse aus Think-Process "Paper-Analyse" → extraktion_flash.md

→ Aber NICHT: Memory aus anderen Projekten
```

Warte — hier ist ein Problem: Think-Process "Hypothesen-Check" sieht die Ergebnisse von Think-Process "Paper-Analyse" nur wenn diese auf Projekt-Ebene promoted wurden. Sonst sind sie in Think-Process-Scope isoliert.

**Lösung:** Think-Process-Ergebnisse die als `#project-relevant` getaggt sind, werden automatisch auf Projekt-Scope promoted. Oder: eine explizite "publish to project" Aktion nach Think-Process-Abschluss.

---

## 9. Offene Fragen

1. **Automatische vs. manuelle Promotion:** Sollen Think-Process-Ergebnisse automatisch ins Projekt-Memory fließen, oder muss der User das explizit tun? Automatisch = weniger Friction, aber Risiko von Noise. Manuell = sauberer, aber mehr Arbeit.

2. **Cross-Think-Process-Sichtbarkeit:** Sollen Think-Processes im selben Projekt die Ergebnisse anderer Think-Processes sehen? Das würde die Scope-Isolation aufweichen, aber ist oft nützlich. Mögliche Lösung: opt-in per Think-Process-Config.

3. **Versionierung:** Wenn ein Dokument aktualisiert wird (z.B. nach Re-Run eines Tasks), alte Version behalten? Wichtig für Nachvollziehbarkeit, aber kostet Storage.

4. **Embedding-Kosten:** Jedes Dokument wird embedded. Bei vielen PDFs kann das teuer werden. Strategie: nur relevante Chunks embedden? Oder lazy embedding bei erstem Query?

5. **Dateigrößen-Limits:** Große PDFs (100+ Seiten) müssen anders behandelt werden als kurze Notizen. Chunking-Strategie pro Typ definieren.

---

## 10. Conversation-History-Compaction

Chat-Verlauf wächst pro Turn — bei langen Sessions sprengt er irgendwann das Modell-Kontext-Fenster und treibt die Token-Kosten. Vancetope faltet ältere Turns in eine `ARCHIVED_CHAT`-Summary und spielt diese in jedem nachfolgenden Prompt zurück; die Originale bleiben in `chat_messages` audit-readable, archiviert über `archivedInMemoryId`.

Zwei Pfade arbeiten orthogonal:

- **Sliding-Window-Pfad** — automatisch beim Turn-Start wenn `tokensIn / contextWindow` einen Schwellwert überschreitet (`compactionSoftThreshold` / `HardThreshold` / `EmergencyThreshold`). Strength-aware Selektion: PINNED-Messages überleben jede Stufe.
- **Range-Recompaction-Pfad** — semantisch, am Plan-Completion-Hook. Verdichtet einen User-bestätigten Zeitbereich (Sub-Topic-Abschluss) und schreibt einen sichtbaren Topic-Stitch.

Beide schreiben dasselbe `ARCHIVED_CHAT`-Memory-Format; `markArchived` ist idempotent.

`MemoryContextLoader.composeBlock(...)` re-injiziert die jeweils aktive Summary als `## Earlier Conversation (compacted)`-Block in jeden Prompt — ohne Replay wäre Compaction *de-facto-Vergessen*. Workers mit `parentProcessId != null` bekommen zusätzlich einen `## Parent Context`-Block; same-project Worker erben die Parent-Summary, cross-project Worker nur die Parent-Identity (Confidential-Boundary).

Die erste USER-Message pro Process wird automatisch mit `STRENGTH:pinned` getaggt (`ChatMessageService.maybeAutoPinOriginalTask`), damit der Original-Auftrag jede Compaction-Stufe inkl. EMERGENCY übersteht.

**Vollständige Spec mit Datenmodell, Selector-Tabelle, Pinned-Konvention, Engine-Teilnahme-Liste und Tunables**: [memory-compaction](memory-compaction.md). Range-Pfad-Details: [plan-mode](plan-mode.md) §15 und `planning/archive/topic-recompaction.md`.

---

*Siehe auch: [vision](vision.md) | [architektur-scopes-clients](architektur-scopes-clients.md) | [workflows](workflows.md) | [brainstorming think flow](../reference/brainstorming think flow.md) | [plan-mode](plan-mode.md)*
