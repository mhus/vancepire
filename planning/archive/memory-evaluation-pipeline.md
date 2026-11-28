# Memory-Evaluation-Pipeline (Prak)

> **Status: DRAFT** — Konzept-Skizze, noch nicht Spec-reif.
> Vorgängername: `span-strength-compaction.md` (umbenannt 2026-05-22,
> weil Span-Stärke nur einer von mehreren Aspekten ist).
> Implementierungsname: **Prak** — Hitchhiker-Charakter, „Prak spricht
> die Wahrheit". Paketstruktur `de.mhus.vance.{shared,brain}.prak`,
> Settings `vance.prak.*`, Bundled-Recipe `_prak`. Siehe §12 für den
> Stage-Status.
>
> **2026-05-27 Update:** Konsolidiert nach Design-Diskussion zu Kosten-
> Strategie, Batch-Granularität, LLM-vs-Java-Trennung und Robustheits-
> Heuristiken. Zentrale Änderungen:
> - Pro Trigger **ein** Analyzer-Call, **nicht** pro Item (§4a)
> - LLM emittiert **nur Items** mit Evidence-Pointers — Strength wird
>   Java-side **abgeleitet**, nicht vom Modell emittiert (§4b)
> - Sanity-Checks Java-side gegen Anzahl-Drift, Halluzinationen,
>   Duplikate (§4c)
> - Trigger reorganisiert nach Granularität statt Frequenz (§5)
> - `planning/archive/brain-autodream.md` ist durch `specification/auto-dream.md`
>   überholt — diese Pipeline ist der orthogonale Klassifikator-Pfad,
>   nicht der Dream-Output-Pfad
>
> **Kern-These:** Span-Stärke-Compaction, AutoDream-Klassifikation und
> Memory-Konsistenz-Prüfung sind **kein drei separaten Subsysteme**,
> sondern **ein Analyzer-Vorgang mit mehreren Triggern und mehreren
> Konsumenten**. Der LLM-Analyzer liefert eine JSON-Bewertung pro
> Span; die Konsumenten unten an der Pipeline wenden sie deterministisch
> an.

---

## 1. Motivation

Claude Code hat drei primitive Mechanismen für Memory-Hygiene:

- **MicroCompact** — Zeit-basiertes Löschen alter Tool-Results (binäre Whitelist)
- **Compaction** — Token-basierte Summarization (alles oder nichts)
- **Memory** (`~/.claude/projects/<proj>/memory/`) — File-basiert, Persistenz an User-Disziplin gebunden

Was fehlt überall:

- Gradierte Wichtigkeit statt binär
- Klassifikation FAKT vs. ANWEISUNG vs. PRÄFERENZ
- Explizite Negations-/Revokations-Mechanik
- Hintergrund-Konsistenz-Prüfung gegen implizite Widersprüche

Vance hat die Vorarbeit: Spans, History-Backing, Inbox-Subsystem,
Recipe-Cascade. Was fehlt, ist die **einheitliche Auswertungsschicht**
darüber.

Origin-Story: Diskussion zum „kann ich mir das mal vermerken"-UX
(2026-05-21/22). Claude Code löst das mit „schreib in deinen Turn,
MicroCompact räumt irgendwann auf". Vance sollte das strukturierter
können — und während wir das ausarbeiteten, kollabierten Span-Stärke,
AutoDream-Klassifikation und Conflict-Detection in **denselben**
Analyzer-Vorgang.

---

## 2. Die Pipeline auf einen Blick

```
┌──────────────────────────────────────────────────────────────────────┐
│                       LLM-ANALYZER (Batch-Pass)                      │
│                                                                      │
│  Input:  Span-Window (mehrere Messages) + Kontext + Memory-Auszug    │
│  Output: items[ ] — JSON pro extrahierter Erkenntnis mit             │
│            type, importance, content, scope, labels,                 │
│            evidence[*]{turnId, role}, longTermMemory.action,         │
│            affectsExisting[ ]                                        │
│                                                                      │
│  (Keine messageStrengthOverrides — Strength ist Java-side abgeleitet)│
└──────────────────────────────────────────────────────────────────────┘
         ▲                                              │
         │                                              │
    ┌────┴────┐                                  ┌──────┴──────┐
    │ TRIGGER │                                  │  KONSUMENT  │
    └─────────┘                                  └─────────────┘
    ① Hot-Path-Marker                            ① Span-Stärke
       sofort, mini-batch (3-5 msgs)                Working-Buffer-Filter
       cheap-tier (Haiku/Flash)                     (Java-abgeleitet aus
                                                     Items + Marker + Heuristik)
    ② Compaction-Side-Channel                    
       Session-Schluss, voller Buffer            ② Memory-Promotion
       full-tier (Sonnet), läuft eh                 ARCHIVED_CHAT + Dream-Doc
                                                   
    ③ AutoDream-Aggregation                      ③ Conflict-Surfacing
       periodisch über ARCHIVED_CHATs               Inbox-Item, kein Mutation
       (nur Items, keine Strength)               
                                                  
    ④ Background-Consistency                     
       periodisch über Dream-Memory              
       (nur affectsExisting, keine neuen Items)  
```

**Vier Trigger, ein Analyzer, drei Konsumenten.** Jeder Trigger füllt
nur das Subset des Schemas, das für ihn relevant ist; jeder Konsument
liest nur das Subset, das ihn betrifft.

---

## 3. Klassifikations-Achse: FAKT / ANWEISUNG / PRÄFERENZ

Jedes Item bekommt einen `type`. Die Asymmetrie ist load-bearing:

| Typ | Form | Promotion ins Dream-Memory | Veralten-Detection |
|---|---|---|---|
| `fact` | Deklarativ („X verwendet Y") | Auto-Commit OK | Re-Observation der Welt |
| `instruction` | Imperativ („mache X", „nie Y") | **Nur als Inbox-Offer**, nie silent | Nur User-Widerspruch |
| `preference` | Tendenz („mag knappe Antworten") | Auto-Commit OK, niedrige Stärke | Schleichend durch Decay |

Begründung: **FAKTEN sind verifizierbar** (die Welt sagt's selbst),
**ANWEISUNGEN nicht** (Quelle ist nur der User). Silent-Promotion von
ANWEISUNGEN ist die „kann ich nicht mehr loswerden"-Falle — deshalb
Pflicht-Offer mit User-Bestätigung.

**Edge-Case:** ANWEISUNG verkleidet als FAKT. „Ich committe immer am
Ende" ist grammatisch deklarativ, operativ aber Anweisung.
Klassifikator-Heuristik: erste Person + *immer/nie/oft/meistens* →
trotz Form als `instruction` werten.

**User-vs-Allgemeinwissen-Filter:** Aussagen, die ausschließlich auf
Assistant-Evidence basieren UND nur Trainingsdaten-Wissen wiederholen
(„JSpecify wird für Null-Safety in Java verwendet"), werden mit
`importance: 0` → `skip` klassifiziert. Wertvoll bleiben Assistant-
Aussagen mit:
- **Synthese aus User-Input** („User folgt Pattern X über mehrere Turns")
- **Codebase-Beobachtung** („dieser Code nutzt `_`-Prefix für Service-Accounts")
- **Vom User abgesegnete Entscheidung** („— machen wir so?" → „— ja")
- **Tool-Result-Synthese** mit stabiler Aussage

**Bonus-Beobachtung:** Claude Codes Memory-System hat dieselbe
Trennung implizit (`user` / `project` / `reference` = Fakten,
`feedback` = Anweisung). Wir machen sie explizit.

---

## 4. Analyzer-Output (JSON-Schema)

Das ist das **Zentrum**. Alles andere wendet diesen Output an.

### 4.1 Schema

```json
{
  "windowSpan": {
    "fromTurnId": "msg-2026-05-22-040",
    "toTurnId":   "msg-2026-05-22-087",
    "messagesAnalyzed": 47
  },

  "items": [
    {
      "id": "evt-2026-05-22-001",
      "type": "fact" | "instruction" | "preference",
      "importance": 0..5,
      "content": "Normalisierte Aussage zum Persistieren",
      "scope": { "kind": "global"|"project"|"session"|"task", "id": "..." },
      "confidence": 0.0..1.0,
      "labels": ["domain-tag", "topic-tag", ...],
      "evidence": [
        { "turnId": "...", "role": "user"|"assistant"|"tool", "snippet": "..." }
      ],
      "why": "Begründung der Klassifikation",
      "decay": "never" | "slow" | "medium" | "fast",

      "longTermMemory": {
        "action": "promote" | "inboxOffer" | "skip" | "refresh",
        "rationale": "..."
      },

      "affectsExisting": [
        {
          "action": "supersede" | "revoke" | "extend" | "refine",
          "targetRef": {
            "kind": "memory-id" | "labels" | "pattern",
            "value": "...",
            "labels": ["..."],
            "matchMode": "intersect-then-judge",
            "minOverlap": 2
          },
          "rationale": "..."
        }
      ]
    }
  ],

  "crossItemRelations": [
    { "from": "evt-...", "to": "evt-...", "relation": "supersedes-within-batch" | "extends-within-batch" }
  ]
}
```

**Was nicht im Schema steht und absichtlich Java-side gehandelt wird:**

- `messageStrengthOverrides[]` — Strength wird abgeleitet (§4b), nicht emittiert.
  LLMs sind unzuverlässig bei N-zu-N-Message-ID-Mappings.
- `pinned`-Flag — wird durch User-Aktion gesetzt, nicht durch Analyzer.
- Conflict-Records (§5.4) — separates Schema beim Background-Trigger.

### 4.2 Beispiele

**Permanente Verhaltensänderung mit Supersede:**

```json
{
  "id": "evt-2026-05-22-101",
  "type": "instruction",
  "importance": 4,
  "content": "Ab jetzt nur committen, wenn ich explizit darum bitte",
  "scope": { "kind": "project", "id": "vance-wb" },
  "confidence": 0.92,
  "labels": ["git-workflow", "commit-policy", "user-routine"],
  "evidence": [
    { "turnId": "turn-xyz-501", "role": "user",
      "snippet": "ab jetzt nur committen wenn ich frage" }
  ],
  "why": "Imperativ mit Zeit-Anker 'ab jetzt' = permanente Verhaltensänderung",
  "decay": "slow",
  "longTermMemory": {
    "action": "promote",
    "rationale": "Dauerhafte Regel, gehört in Cross-Session-Memory"
  },
  "affectsExisting": [
    {
      "action": "supersede",
      "targetRef": {
        "kind": "labels",
        "labels": ["git-workflow", "commit-policy"],
        "matchMode": "intersect-then-judge",
        "minOverlap": 2
      },
      "rationale": "frühere Commit-Routinen werden durch diese Regel ersetzt"
    }
  ]
}
```

**Reiner Widerruf ohne Nachfolger:**

```json
{
  "id": "evt-2026-05-22-102",
  "type": "instruction",
  "importance": 3,
  "content": "Vergiss die Commit-Regel komplett",
  "scope": { "kind": "project", "id": "vance-wb" },
  "confidence": 0.98,
  "labels": ["git-workflow", "commit-policy"],
  "evidence": [
    { "turnId": "turn-xyz-720", "role": "user",
      "snippet": "vergiss die commit-regel" }
  ],
  "why": "Expliziter Widerruf ohne Ersatz",
  "decay": "fast",
  "longTermMemory": {
    "action": "skip",
    "rationale": "selbst kein Memory-Kandidat, reiner Revokations-Trigger"
  },
  "affectsExisting": [
    {
      "action": "revoke",
      "targetRef": {
        "kind": "labels",
        "labels": ["git-workflow", "commit-policy"],
        "matchMode": "intersect-then-judge",
        "minOverlap": 2
      },
      "rationale": "Commit-Regeln ohne Ersatz entfernen"
    }
  ]
}
```

**Punktuelle Ausnahme (kein Memory):**

```json
{
  "id": "evt-2026-05-22-103",
  "type": "instruction",
  "importance": 5,
  "content": "Jetzt keinen git commit machen",
  "scope": { "kind": "session" },
  "confidence": 0.92,
  "labels": ["git-workflow", "commit-policy"],
  "evidence": [
    { "turnId": "turn-xyz-501", "role": "user",
      "snippet": "jetzt kein git commit mehr machen" }
  ],
  "why": "Imperativ mit 'jetzt' = punktuelle Anweisung, nicht permanent",
  "decay": "fast",
  "longTermMemory": { "action": "skip", "rationale": "session-scope" },
  "affectsExisting": []
}
```

**FAKT mit Re-Observation (Codebase-Beobachtung aus Assistant-Turn):**

```json
{
  "id": "evt-2026-05-22-104",
  "type": "fact",
  "importance": 3,
  "content": "Projekt verwendet jetzt MySQL statt MongoDB",
  "scope": { "kind": "project", "id": "vance-wb" },
  "confidence": 0.88,
  "labels": ["tech-stack", "database"],
  "evidence": [
    { "turnId": "turn-abc-200", "role": "assistant",
      "snippet": "Migration auf MySQL abgeschlossen — pom.xml zeigt mysql-connector" }
  ],
  "why": "Stack-Migration aus Code-Read abgeleitet, widerspricht früher gespeichertem MongoDB-Fakt",
  "decay": "slow",
  "longTermMemory": { "action": "promote", "rationale": "neuer Fakt mit Code-Evidence" },
  "affectsExisting": [
    {
      "action": "supersede",
      "targetRef": {
        "kind": "labels",
        "labels": ["tech-stack", "database"],
        "matchMode": "intersect-then-judge",
        "minOverlap": 2
      },
      "rationale": "MongoDB-Fakt veraltet"
    }
  ]
}
```

**Allgemeinwissen-Skip (Assistant-only Evidence ohne Projekt-Bezug):**

```json
{
  "id": "evt-2026-05-22-105",
  "type": "fact",
  "importance": 0,
  "content": "JSpecify wird für Null-Safety verwendet",
  "scope": { "kind": "global" },
  "confidence": 1.0,
  "labels": ["null-safety", "java"],
  "evidence": [
    { "turnId": "turn-xyz-440", "role": "assistant",
      "snippet": "JSpecify ist eine Annotation-Lib für Null-Safety in Java" }
  ],
  "why": "Pure Trainingsdaten-Erklärung, keine projekt-spezifische Synthese",
  "decay": "fast",
  "longTermMemory": { "action": "skip", "rationale": "Allgemeinwissen, kein Memory-Kandidat" },
  "affectsExisting": []
}
```

### 4.3 Feldsemantik

| Feld | Pflicht | Bedeutung |
|---|---|---|
| `type` | ✓ | Klassifikations-Achse aus §3 |
| `importance` | ✓ | `0` = verwerfen, `1` = trivial, `3` = Default, `5` = critical |
| `content` | ✓ | Normalisierte Aussage — nicht das Original-Zitat |
| `scope` | ✓ | `{kind, id?}` — `global` / `project` / `session` / `task` |
| `confidence` | ✓ | Sicherheit der Klassifikation, **separat von `importance`** |
| `labels` | ✓ | Semantische Tags für Lookup (siehe §7) |
| `evidence` | ✓ | Pointer auf Source-Turn(s) + **role** (`user`/`assistant`/`tool`) — Pflicht für Audit + Strength-Ableitung |
| `why` | empfohlen | Begründung — entspricht Claudes `Why:`-Feld bei `feedback` |
| `decay` | ✓ | TTL-Hint für Refresh-Bedarf |
| `longTermMemory.action` | ✓ | Was passiert mit **diesem** Item: `promote` / `inboxOffer` / `skip` / `refresh` |
| `affectsExisting[*].action` | — | Was passiert mit **anderen** Items: `supersede` / `revoke` / `extend` / `refine` |
| `affectsExisting[*].targetRef` | — | Verweis aufs Ziel — bevorzugt `kind: "labels"` (siehe §7), `memory-id` wenn IDs bekannt, `pattern` als Fallback |
| `crossItemRelations` | — | Relationen zwischen Items **desselben Batches** — verhindert doppelte Persistierung, wenn LLM Pattern + Korrektur im selben Pass extrahiert |

### 4.4 Drei Designentscheidungen

1. **`importance: 0` als Skip-Signal** statt separates `relevant:
   boolean` — ein Feld weniger, gleiche Aussage.
2. **`confidence` getrennt von `importance`** — eine kritische Aussage
   kann unklar formuliert sein (hohe Wichtigkeit + niedrige Konfidenz
   → Rückfrage statt Auto-Commit).
3. **`longTermMemory` und `affectsExisting` orthogonal** — können
   einzeln oder zusammen aktiv sein:
   - `promote` + `supersede` → neue Regel ersetzt alte
   - `skip` + `revoke` → reiner Widerruf
   - `promote` + leer → neuer Eintrag, kein Konflikt
   - `refresh` + leer → bestehende Regel wieder bestätigt
   - `skip` + leer → irrelevant

---

## 4a. Kosten-Strategie und Modell-Tier

Naiver Per-Turn- oder Per-Item-Call wäre Token-Suizid. Drei Hebel
zusammen drücken das auf vertretbares Niveau:

### 4a.1 Hebel 1 — Klassifikation als Side-Channel der Compaction

Der existierende `MemoryCompactionService` läuft ohnehin pro Session-
Schluss und macht einen LLM-Call. Wir **erweitern den Compactor-Output**
um ein strukturiertes JSON-Segment neben der Markdown-Summary:

```yaml
---
summary: |
  <bisheriger Compaction-Text>
extractedItems:
  - type: instruction
    importance: 4
    content: "Nicht committen ohne explizite Aufforderung"
    evidence: [{ turnId: ..., role: user }]
    longTermMemory: { action: inboxOffer }
  - type: fact
    importance: 3
    content: "Codebase nutzt JSpecify per package-info"
    ...
---
```

**Ein Call statt zwei.** Der Compactor sieht den Buffer sowieso schon —
er kann gleich klassifizieren. Damit ist „On-Write-Trigger pro Turn"
vom Tisch.

### 4a.2 Hebel 2 — Cheap-Pfad im Java-Land

Vor jedem potentiellen Analyzer-Call läuft eine Regex-/Heuristic-Schicht:

- Span < ~50 Tokens → skip (keine Substanz)
- Span ist reines Tool-Call/Tool-Result ohne User-Reaktion → skip
- Span enthält keinen der Pattern-Marker (Imperative, Deklarative,
  „ich", „immer", „nie") → skip
- Span ist Modell-Self-Narration („Ich werde jetzt …") → skip

Kein LLM, keine Tokens. Skipt geschätzt ~80% der spontanen Trigger.

### 4a.3 Hebel 3 — Hot-Path nur bei expliziten Markern

Echte sofortige Klassifikation passiert **nur** bei eindeutigen Trigger-
Wörtern im User-Turn:

> *„ab jetzt", „nie wieder", „immer", „vergiss", „merk dir",
> „erinnere mich", „neue Regel", „Regel ändern"*

Dann ein **kleiner** Call mit Cheap-Tier — nicht der volle Analyzer-
Pass, sondern eine schmale Variante mit Single-Item-Schema. Span um
den Marker-Turn herum (±2 Turns Kontext).

### 4a.4 Modell-Tier-Verteilung

| Trigger | Modell-Tier | Frequenz | Pass-Größe |
|---|---|---|---|
| Cheap-Pfad-Filter | — (Java) | jeder Turn | 0 |
| Hot-Path-Marker-Klassifikation | `default:fast` (Haiku/Flash) | ~5% der User-Turns | 3-5 messages |
| Compaction-Side-Channel | `default:large` (Sonnet) | pro Session-Schluss | 50-150 messages |
| AutoDream-Aggregation | `default:large` oder `default:fast` | pro Projekt, alle paar Stunden | 5-30 ARCHIVED_CHATs |
| Background-Consistency | `default:fast` | täglich/wöchentlich | 5-15 Memory-Cluster |

**Pro aktive Session:** ~1 Compaction-Call + 1-2 Hot-Path-Calls = 2-3
Calls statt 50 (Per-Turn). **Pro Projekt pro Tag:** + 1-2 AutoDream-
Aggregationen. Background-Consistency: 1× täglich, batched.

Faktor 10-20 günstiger als naiv. Anthropic-Prompt-Cache greift bei
Compaction (stabiler System-Prompt-Präfix) — nochmal Faktor 2-3 bei
Cache-Hits.

### 4a.5 Batch-Granularität pro Trigger

Per-Item-Calls verlieren Kontext (Pattern über mehrere Turns,
Widerspruch im selben Span, Modell-Synthese aus früherem User-Turn).
Jeder Trigger arbeitet auf einem **Batch**:

| Trigger | Batch-Inhalt | Typische Größe |
|---|---|---|
| Hot-Path-Marker | Span um den Marker-Turn herum | 3-5 Messages |
| Compaction-Side-Channel | Gesamter zu komprimierender Buffer | 50-150 Messages |
| AutoDream-Aggregation | ARCHIVED_CHATs seit letztem Checkpoint | 5-30 Items |
| Background-Consistency | Label-Cluster aus Dream-Memory | 5-15 Memory-Einträge |

`windowSpan` im Output dokumentiert den Batch für Audit.

---

## 4b. Java-side Strength-Ableitung

LLMs sind unzuverlässig bei 1:N-Mappings mit ID-Treue: 47 Messages
rein → manche Outputs verschwinden, IDs werden abgekürzt, halluziniert.
**Strength wird deshalb nicht vom LLM emittiert, sondern Java-side aus
den Items + statischen Patterns abgeleitet.**

### 4b.1 Ableitungs-Regel

```
für jede Message in window:
  strength = normal  # default

  # Hot-Path-Boost (schon beim Insert gesetzt, nur lesen)
  if message war Hot-Path-Marker-Trigger:
    strength = strong

  # Evidence-Boost aus Items
  for item in extractedItems:
    if message.id in item.evidence[*].turnId:
      if item.importance >= 4:
        strength = max(strength, strong)
      elif item.longTermMemory.action == 'promote':
        strength = max(strength, normal)
      # importance < 4 und kein promote → kein Boost

  # Kontext-Anchor-Coupling
  if message direkt vor einer Message liegt, die Item-Evidence ist:
    strength = max(strength, normal)
    # Setup-Turns überleben, weil Folge-Turns wertvoll sind

  # Trivial-Downgrade (nur wenn keine andere Klassifikation greift)
  if strength == normal AND message matches trivial-pattern:
    strength = weak
```

### 4b.2 Trivial-Patterns

Java-Pattern-Matcher mit Regex/Length-Heuristik:

- Kurze Ack-Antworten (`ok`, `ja`, `nein`, `danke`, `gut` — < 10 Tokens
  ohne Folge-Inhalt)
- Self-Narration aus Assistant (`^Ich werde jetzt`, `^Ich lese`,
  `^Ich öffne`, `^Lass mich`)
- Tool-Call ohne folgende User-Reaktion
- Tool-Result ohne folgende Assistant-Synthese

### 4b.3 Strength-Stufen

Aus §6.1 (Span-Stärke-Konsument):

| Stufe | TTL im Working-Buffer | Verhalten |
|---|---|---|
| `weak` | 5 Turns | Compaction first |
| `normal` | 20 Turns | Default |
| `strong` | 50 Turns | Übersteht mehrere Compaction-Pässe |
| `pinned` | nie automatisch | Compaction-immun, nur durch User/Recipe-Policy |

`pinned` ist nicht ableitbar — wird explizit gesetzt (User-Aktion oder
Recipe-Setting `defaultSpanStrength: pinned` für bestimmte Tools).

### 4b.4 Persistierung

Strength wird als Tag auf `ChatMessageDocument` persistiert
(`STRENGTH:weak` etc., konsistent zur existierenden Tag-Konvention
aus `process-history-search.md`). Re-Bewertung im nächsten Pass ist
möglich — Strength ist nicht eingefroren.

---

## 4c. Sanity-Checks und Robustheits-Heuristiken

Die Anzahl der extrahierten Items wird **nie exakt** mit der Erwartung
übereinstimmen. Ziel ist nicht „N rein, N raus", sondern:

- **Keine wichtigen Erkenntnisse verpassen** (False Negatives schmerzen wenig)
- **Keine halluzinierten Items promoten** (False Positives schmerzen stark)

→ **Tolerant gegenüber zu wenig, streng gegenüber zu viel.**

### 4c.1 Expectation-Bracket aus Pre-Filter

Cheap-Pfad zählt im Span:

```java
class SpanExpectation {
    int markerWords;       // "ab jetzt", "immer", "vergiss", "merk dir"
    int substantialUserTurns;  // > 30 Tokens
    int codeFileReads;     // Tool-Read-Calls auf Code-Files
    int ackOnlyTurns;      // kurze Bestätigungen

    Range expectedItemCount();  // (0,2) / (1,5) / (3,10) je nach Profile
}
```

### 4c.2 Hard-Cap mit Auto-Downgrade

```java
int hardCap = Math.max(15, (int)(expectedRange.max() * 2.0));

if (items.size() > hardCap) {
    // verdächtig viel → keine Auto-Promote, alle ins inboxOffer
    items.forEach(i -> i.longTermMemory().setAction("inboxOffer"));
    metrics.counter("memeval.itemFlood").increment();
    log.warn("Item-flood: {} items für {} messages", items.size(), span.size());
}
```

**Nicht droppen, nur downgrade.** User-Confirmation als Filter, kein
Datenverlust.

### 4c.3 Evidence-Validation

```java
for (ExtractedItem item : items) {
    var validEvidence = item.evidence().stream()
        .filter(e -> existingTurnIds.contains(e.turnId()))
        .toList();

    if (validEvidence.isEmpty()) {
        // alle Evidence-IDs halluziniert → Item droppen
        metrics.counter("memeval.itemDropped",
                        Tag.of("reason", "no_evidence")).increment();
        continue;
    }
    if (validEvidence.size() < item.evidence().size()) {
        // teilweise halluziniert → Confidence runter
        item = item.withConfidence(item.confidence() * 0.7);
    }
    accept(item.withEvidence(validEvidence));
}
```

### 4c.4 Coverage-Check

```java
Set<String> referencedTurns = items.stream()
    .flatMap(i -> i.evidence().stream())
    .map(Evidence::turnId)
    .collect(Collectors.toSet());

double coverage = (double) referencedTurns.size()
                  / substantialMessages.size();

if (coverage < 0.2 && substantialMessages.size() > 10) {
    metrics.counter("memeval.lowCoverage").increment();
    // Optional Re-Run mit verschärftem Prompt (siehe 4c.7)
}
```

### 4c.5 Confidence-Floor

```java
items = items.stream()
    .filter(i -> i.confidence() >= 0.6)
    .toList();
```

Items mit `confidence < 0.6` werden gedroppt — „der hat selbst geraten".
Schwelle konfigurierbar via `vance.prak.confidenceFloor`.

### 4c.6 Duplikate-Dedup

Billige Variante (ohne Embeddings):

```java
items = dedupByLabelsAndSimilarity(items, 0.8);
// Items mit >= 80% Label-Overlap UND >= 70% Edit-Distance-Similarity
// auf content → merge zum höher-Confidence-Item
```

Wenn Embedding-Modell verfügbar (Vance hat RAG, also typisch da):
Cosine ≥ 0.85 → merge. Setting:
`vance.prak.dedup.useEmbeddings`.

### 4c.7 Re-Run-Trigger (optional)

Wenn `items.size() > expectedRange.max() * 3` ODER `coverage < 0.1`:
ein zweiter LLM-Pass mit verschärftem Prompt (`„nur die wirklich
kritischen Erkenntnisse, sei restriktiv"`). Items werden geschnitten
— nur was in beiden vorkommt, wird promotet. Teuer, deshalb nur bei
Extrem-Outliern.

### 4c.8 Soft-Hint im Analyzer-Prompt

```
Expectation: dieser Span enthält schätzungsweise {min}-{max} relevante
Erkenntnisse (basierend auf Marker-Wörtern und User-Turn-Dichte).
Diese Zahl ist orientierend, nicht bindend — extrahiere genau das, was
tatsächlich substantiell ist.
```

Wichtig: **„orientierend"** explizit, sonst füllt das Modell die Zahl
auf. **Niemals Hard-Constraint** im Prompt — das produziert die
schlimmsten Fehler (Junk-Fill oder Top-N-Verkürzung).

### 4c.9 Calibration über Zeit

Run-Metadata in eigener Collection persistieren:

```json
{
  "_id": "...",
  "trigger": "compaction-side-channel",
  "model": "claude-sonnet-4-6",
  "spanMessages": 47,
  "expectedItemRange": [3, 8],
  "actualItemCount": 12,
  "evidenceCoverage": 0.34,
  "duplicatesMerged": 2,
  "lowConfidenceDropped": 1,
  "hardCapTriggered": false,
  "finalItemCount": 9,
  "createdAt": "..."
}
```

Über Wochen entsteht empirische Verteilung pro Modell → Calibration der
Expectation-Brackets, Drift-Detection bei Modell-Updates.

### 4c.10 Anti-Pattern

**Nicht machen:** „Du MUSST genau X Items zurückgeben" im Prompt. Das
produziert systematisch:
- Junk-Fill, um Zahl zu erreichen
- Top-N-Verkürzung, die echte Erkenntnisse verwirft
- Stille Ignoranz der Anweisung

**Stattdessen:** Weiche Erwartung im Prompt + harte Java-side
Korrektur nach dem Pass.

---

## 5. Die vier Trigger

### 5.1 Hot-Path-Marker — synchron, mini-batch, cheap-tier

Synchron nach jedem User-Turn, aber **nur** wenn Java-side Marker-
Detection (§4a.3) anschlägt. Input: Marker-Turn + ±2 Kontext-Turns
(3-5 messages total). Cheap-Tier-Modell (`default:fast` /
Haiku/Flash). Schmales Schema: nur `items[]` mit max 2-3 Einträgen.

Output speist:
- **Span-Stärke** (über §4b-Ableitung) — Marker-Turn bekommt sofort `strong`
- **Memory-Promotion** (bei `longTermMemory.action == promote/inboxOffer`)

Zweck: Latenz-sensitive Reaktion auf „merk dir das" / „ab jetzt".

### 5.2 Compaction-Side-Channel — synchron beim Session-Compact, full-tier

Der existierende `MemoryCompactionService` läuft beim Session-Schluss
(oder Token-Budget-Überschreitung). Erweiterter Output: zusätzlich zur
Summary das vollständige Analyzer-Schema. **Ein Call**, beide Outputs.
Full-tier-Modell (`default:large`).

Input: gesamter zu-komprimierender Buffer (50-150 Messages).
Output: vollständiges Schema mit `items[]` + `crossItemRelations`.

Output speist:
- **Span-Stärke** (§4b) — Strength-Tags auf allen Messages des
  Buffers, **vor** Compaction angewandt: `pinned`/`strong` bleiben
  unkomprimiert, `weak`/`normal` werden zu ARCHIVED_CHAT zusammengefasst
- **Memory-Promotion** — alle Items mit `action: promote/inboxOffer`
- **Affects-Existing** — Supersede/Revoke auf bestehende Memories

Ersetzt das alte „On-Write" + „On-Promotion" aus dem Vorgänger-Draft.

### 5.3 AutoDream-Aggregation — asynchron, Items-only

Triggert wie in `specification/auto-dream.md` definiert (Scheduler-
Tick, Idle-Phase, `homeCluster`-Affinity). Input: alle ARCHIVED_CHATs
seit letztem Checkpoint des Projekts.

Output speist:
- **Dream-Document** unter `_vance/autodream/<iso-ts>.md` (siehe Spec)
- **Cross-Session-Item-Promotion** — neue Items, die erst über mehrere
  Sessions sichtbar werden

Span-Strength **nicht** anwendbar — operiert auf ARCHIVED_CHATs, nicht
auf Raw-Messages.

Modell-Tier per Setting konfigurierbar (`vance.autodream.modelTier`,
default `default:large`).

### 5.4 Background-Consistency — asynchron, Conflict-Records-only

Periodisch (daily/weekly), niedrige Frequenz. Input: Label-Cluster
bestehender Memory-Einträge (typisch: Cluster mit ≥ 2 Einträgen).

Output speist:
- **Conflict-Surfacing** (siehe §6.3) — Conflict-Records in Inbox,
  **keine** direkte Mutation

`items[]`-Schema wird **nicht** verwendet — eigenes Conflict-Record-
Schema in §6.3. Asymmetrie: Hot-Path / Compaction / AutoDream können
Memory direkt mutieren; Background-Consistency ist reiner Surfacer.

---

## 6. Die drei Konsumenten

### 6.1 Span-Stärke — Working-Buffer-Schicht

Wertet die Java-side abgeleitete Strength (§4b) aus.

**4-Stufen-Schema:**

| Stufe | Quelle | TTL | Verhalten |
|---|---|---|---|
| `weak` | trivial-pattern + kein Item | 5 Turns | Compaction first |
| `normal` | Default oder Kontext-Anchor | 20 Turns | Default |
| `strong` | Item-importance ≥ 4 oder Hot-Path-Marker | 50 Turns | Übersteht mehrere Compaction-Pässe |
| `pinned` | Explizit gesetzt (User/Recipe) | nie automatisch | Compaction-immun |

**Bidirektionale Evaluatoren:**

- **Time-down** (MicroCompact-Äquivalent): Span-Alter über TTL → Stärke ↓
- **Relevance-up**: Span wird in späterem Turn zitiert/referenziert → Stärke ↑

**History-Backed Swap:** Schwache Spans verlassen den Working-Buffer →
bleiben in History (`process-history-search.md`). Bei Branch-Wechsel
oder Recompaction können starke Spans aus History **zurückgeladen**
werden. Working-Buffer ist Virtual-Memory für Conversation-Context.

**Anwendung:** im `MemoryContextLoader.assemble(...)` (siehe
`brain-context-assembler.md`) — Strength-Filter beim Turn-Build.

### 6.2 Memory-Promotion — Cross-Session-Schicht

Wertet `longTermMemory.action` aus:

| Action | Verhalten |
|---|---|
| `promote` | Auto-Add als neuer Memory-Eintrag |
| `inboxOffer` | Inbox-Item: „Soll ich das als Regel speichern?" — User-Bestätigung Pflicht |
| `skip` | Nichts persistieren |
| `refresh` | Bestehenden Eintrag finden (`affectsExisting.targetRef`), Decay-Timer zurücksetzen |

**Default-Regeln:**

- `type: fact` + `importance ≥ 2` → `promote`
- `type: instruction` (egal welche importance) → `inboxOffer` (außer explizit gesetzt)
- `type: preference` + `importance ≥ 2` → `promote` mit niedriger Stärke
- `importance: 0` → `skip` (überrided alles)
- `confidence < 0.6` → gedroppt (§4c.5)

Zusätzlich `affectsExisting` anwenden — siehe §7 für Label-Lookup.

**Schreibziel pro Trigger:**

| Trigger | Schreibziel |
|---|---|
| Hot-Path-Marker | `memories` (project-scoped) |
| Compaction-Side-Channel | `memories` (project-scoped) + ARCHIVED_CHAT |
| AutoDream-Aggregation | Dream-Document unter `_vance/autodream/` (siehe `specification/auto-dream.md`) |

### 6.3 Conflict-Surfacing — non-mutating Cross-Session-Schicht

Output des Background-Triggers (§5.4): **Conflict-Records**. Kein
Auto-Resolve.

**Conflict-Record-JSON:**

```json
{
  "id": "conflict-2026-05-22-042",
  "detector": "background-consistency",
  "kind": "implicit-contradiction",
  "confidence": 0.92,
  "labels": ["wohnzimmer-möbel"],
  "candidates": [
    {
      "memoryId": "mem-2026-05-19-007",
      "content": "Sofas im Wohnzimmer sind blau",
      "createdAt": "2026-05-19T14:23:00Z",
      "confidenceAtWrite": 0.95
    },
    {
      "memoryId": "mem-2026-05-22-101",
      "content": "Sofas im Wohnzimmer sind grün",
      "createdAt": "2026-05-22T09:11:00Z",
      "confidenceAtWrite": 0.90
    }
  ],
  "judgeRationale": "Beide Aussagen beziehen sich auf dasselbe Objekt, Farb-Werte disjunkt, keine erkennbare temporale Markierung"
}
```

**User-Inbox-UI** (Skizze, fünf+ Optionen):

```
⚠ Widerspruch im Memory

A) "Sofas im Wohnzimmer sind blau"   (vor 3 Tagen)
B) "Sofas im Wohnzimmer sind grün"   (heute)

  [ Nur B ist aktuell — A löschen ]
  [ Nur A ist richtig — B löschen ]
  [ Beide richtig, aber unterschiedlicher Kontext ]
  [ Beide falsch — korrekte Aussage: __________ ]
  [ Ich weiß es nicht — als 'disputed' markieren ]
  [ Später entscheiden ]
```

Der **disputed-Marker** ist load-bearing: deckt den
„Spinat-hat-Eisen-oder-nicht"-Fall ab, in dem auch der User unsicher
ist. Disputed-Einträge werden im Prompt nur mit Caveat injiziert
(„User hat hier widersprüchliche Aussagen") — das zwingt das Modell
zur Nachfrage statt zur Annahme.

**Surface-don't-resolve** ist die Kern-Regel: selbst bei hoher
Konfidenz keine Auto-Auflösung, weil die häufige Fehlentscheidung
(„Kontext-Wechsel als Widerspruch fehl-interpretiert") zu teuer ist.

---

## 7. Label-Lookup für Knowledge-Overwrite

Damit `affectsExisting` ohne Memory-IDs funktioniert (was sie meist
nicht hat), nutzen wir Labels als invertierten Index mit nachgelagertem
LLM-Judge.

### 7.1 Pipeline

```
Overwrite-Item kommt rein
  │
  ├─ 1. Mongo-Query: memory WHERE labels CONTAINS ALL OF [...]
  │     (oder ≥ minOverlap) — O(log N) mit Index
  │
  ├─ 2. LLM-Judge pro Kandidat (cheap-tier, batched):
  │     "Wird dieser Eintrag durch das Overwrite-Item kontradiktiert/abgelöst?"
  │     Antwort: ja / nein / teilweise / context-dependent
  │
  └─ 3. Anwendung der `action` (supersede/revoke/extend/refine)
        nur auf bestätigte Treffer
```

### 7.2 Designentscheidungen

| Entscheidung | Optionen | Empfehlung |
|---|---|---|
| **Vokabular-Kontrolle** | (a) frei, (b) kontrolliert, (c) Hybrid: LLM bekommt bisheriges Vokabular im Prompt | (c) — Synonym-Drift vermeiden |
| **Label-Format** | Single-Word, hyphenated, hierarchisch | hyphenated-lowercase v1, hierarchisch (`git-workflow/commit`) wenn Cardinality wächst |
| **Cross-Scope-Matching** | Project-only / Tenant-only / beide gewichtet | Project-first, dann Tenant |
| **Minimale Label-Anzahl** | 1 / 2 / 3 | ≥2 — verhindert breite Labels („general") |

### 7.3 Edge-Cases

- **Konflikt ohne Label-Overlap** — alter Eintrag hat andere Labels.
  Mitigation: periodischer Re-Tagging-Pass (Background-Job) oder
  Vektor-Embedding-Backstop optional.
- **Label zu breit** — `general` o.ä. matched alles. Mitigation:
  `minOverlap ≥ 2` Pflicht, Analyzer-Anweisung „kein Label > N% aller
  Einträge".
- **Label-Vokabular wächst monoton** — periodisch Background-Pass, der
  synonyme Labels merged (LLM-Judge: „`git-workflow` ≈ `vcs-routine`?
  → merge").

### 7.4 UI-Bonus

Labels machen das Memory durchsuchbar/filterbar. Foot/Web kann „zeig
alle Memories mit Label `git-workflow`" rendern — User-Vertrauen ins
Memory-System („zeig mir was du über mich glaubst").

---

## 8. Anschluss „vermerken"-UX (Origin Story)

Ausgangsfrage: Was passiert, wenn das Modell sagt „ich vermerke mir
das für später"?

**Claude Code:** nichts strukturell — der Satz steht im
Conversation-Buffer und wird durch Compaction irgendwann entfernt.
Reine Verhaltens-Konvention im System-Prompt.

**Vance mit dieser Pipeline:**

- Modell schreibt „vermerkt für später X" → Hot-Path-Marker triggert
  (Marker-Wort „merk dir", „vermerken")
- Cheap-Tier-Analyzer klassifiziert: `type: instruction` (oder
  `type: preference`), `importance: 3-4`, `longTermMemory.action:
  inboxOffer`
- User sieht Inbox-Item: „Modell will Regel speichern: X. OK?"
- Bei Accept: promoted ins Project-Memory, Span im Working-Buffer
  bekommt `strong`-Stärke (überlebt mehrere Compaction-Pässe)
- Bei Reject: Span bleibt `normal`, fliegt mit normaler Compaction raus

**Kein dedizierter Scratchpad-Tool nötig.** Der Output-Text ist die
Notiz; Lebensdauer wird über Stärke + Promotion gesteuert.

---

## 9. Offene Fragen

1. **Span-Persistenz** — heute haben wir Tags auf
   `ChatMessageDocument`. Reicht das oder brauchen wir ein neues
   Persistence-Subsystem mit `spanId`-Grouping?
2. **Engine-Default-Tabelle** für Tool-Result-Stärken — wenn Modell
   nichts sagt, welche Default-Stärke kriegen welche Tool-Results?
   Tool-Registry-Annotation `defaultSpanStrength`.
3. **Background-Consistency-Schedule** — periodisch (daily / weekly)
   oder event-driven (nach jedem N Memory-Writes)?
4. **Label-Vokabular-Storage** — Mongo-Collection für getrackte Labels
   inkl. Häufigkeiten + Merge-History?
5. **Cross-Process-Spans** — wenn Eddie an Sub-Process delegiert,
   sieht der Eltern-Process die Stärke-Information vom Child?
6. **UI-Sichtbarkeit** — sieht der User Span-Stärken und
   Memory-Konfidenz im Foot/Web, oder ist das pure Backend-Mechanik?
7. **Pinned-Berechtigung** — wer darf `pinned` setzen? Recipe-Policy
   only, oder auch Modell + User?
8. **Conflict-Record-TTL** — wie lange bleibt ein nicht-beantwortetes
   Conflict-Inbox-Item offen? Automatischer Cleanup nach N Tagen?
9. **Disputed-Marker-Lebenszyklus** — wie kommt eine Aussage aus
   `disputed` wieder raus? Background-Re-Check oder nur via User?
10. **Calibration-Persistence** — `memory_evaluation_runs`-Collection
    Schema und Retention-Policy festlegen.

### Bereits beantwortet (aus 2026-05-27 Konsolidierung)

- ~~Analyzer-Modell — Cheap-Modell für Hot-Path, Full-Modell für
  Compaction-Side-Channel~~ → siehe §4a.4
- ~~Per-Item-Call vs. Batch~~ → Batch, immer (§4a.5)
- ~~Stärke-Persistenz (Tag vs. Feld)~~ → Tag, konsistent zu
  `process-history-search.md`

---

## 10. Beziehung zu anderen Plänen

| Plan | Beziehung |
|---|---|
| `specification/auto-dream.md` | **Produktive Spec** für AutoDream-Funktion. Diese Pipeline ist der Klassifikator-Pfad davor (§5.3 Trigger); die Spec definiert den Output-Pfad (Dream-Document, `_autodream`-RAG). Komplementär. |
| `topic-recompaction.md` | Implementiert bereits Range-basierte Recompaction (Plan-Mode-Completion-Trigger). Diese Pipeline ist die feinere Default-Schicht darunter; Plan-Completion bleibt der scharfe Hook. |
| `brain-context-assembler.md` | **Anwendungsstelle** der Span-Stärke beim Turn-Build (§6.1). Entscheidet pro Span: einbeziehen / als Summary / weglassen. |
| `process-history-search.md` | Liefert die Backing-Store-Funktion + Tag-Konvention auf `ChatMessageDocument` (`STRENGTH:*`), die diese Pipeline wiederverwendet. |
| `planning/archive/brain-autodream.md` | **Überholt.** Inhaltlich durch `specification/auto-dream.md` (anderer Output: Dream-Document statt INSIGHT-Memory) und diese Pipeline (Klassifikator-Pfad reorganisiert) ersetzt. Archiviert nach `planning/archive/`. |
| `auto-summary.md` (archiviert) | Stärke + Klassifikation als Eingangs-Signal für Summary-Entscheidungen — historisch, siehe Archiv. |
| `claude-code-compare.md` | Diese Pipeline ist der Gegen-Entwurf zu Claude Codes binärem Compaction-Modell + diszipliniertem Memory-System. |

---

## 11. Was es NICHT ist

- **Kein neuer Scratchpad-Tool.** Spans sind die Notiz.
- **Keine kontinuierliche Stärke-Skala.** Vier Stufen reichen.
- **Kein LLM-emittiertes Strength-Schema.** Strength wird Java-side
  abgeleitet — LLMs sind unzuverlässig bei 1:N-Message-Mappings.
- **Kein Hard-Constraint auf Item-Anzahl im Prompt.** Erwartung ist
  weiche Soft-Hint; Korrektur passiert Java-side (§4c).
- **Keine destruktive Operation auf Working-Buffer.** Verdrängte Spans
  bleiben in History.
- **Kein automatisches Resolven von impliziten Widersprüchen.**
  Background-Consistency surface't nur, mutiert nicht.
- **Kein Ersatz für `topic-recompaction.md`.** Plan-Mode-getriggerte
  Recompaction bleibt der scharfe Hook für ganze Themen-Ranges.
- **Kein Cross-Tenant-Vergleich.** Bleibt im User-/Tenant-Scope.
- **Kein Backstop für falsche Fakten ohne neueren Widerspruch.** Wenn
  nichts widerspricht, wird's nicht entdeckt — Mechanismus ist
  Conflict-Detection, nicht Truth-Verification.

---

## 12. Implementation-Reihenfolge (Vorschlag)

Die Implementation lebt im Paket **Prak** (Hitchhiker-Charakter — „Prak
spricht die Wahrheit"). Pakete: `de.mhus.vance.shared.prak` für die
Wire-Records, `de.mhus.vance.brain.prak` für die Services. Settings
unter `vance.prak.*`, Bundled-Recipe `_prak`.

Wenn aus DRAFT → Spec → Implementation:

1. **Schema + Java-Records** — `ExtractedItem`, `Evidence`, `AffectsExisting`,
   `CrossItemRelation`, `WindowSpan` in `vance-shared.prak`. **(erledigt, Phase 1)**
2. **Sanity-Check-Layer** (§4c) — `PrakSanitizer`, testbar ohne LLM.
   **(erledigt, Phase 1)**
3. **Hot-Path-Marker-Detection** (§4a.3) — `HotPathMarkerDetector`-Regex-Set
   + Trigger im Engine-Lifecycle-Hook nach User-Turn. **(Detector erledigt,
   Phase 1; Trigger noch nicht eingeklinkt)**
4. **Cheap-Pfad-Filter** (§4a.2) — `CheapPathFilter`-Pre-Filter-Service.
   **(erledigt, Phase 1)**
5. **Compaction-Side-Channel** (§5.2) — Erweiterung des
   `MemoryCompactionService` um `PrakService`-Aufruf neben Summary.
   **(erledigt, Phase 2; opt-in via `vance.prak.sideChannelEnabled`)**
6. **Strength-Ableitung** (§4b) — `SpanStrengthDeriver`-Service, der
   nach jedem Analyzer-Pass läuft. **(erledigt, Phase 3a; gehängt an
   `MemoryCompactionService.runSideChannel`)**
7. **Anwendung im Context-Assembler** (`brain-context-assembler.md` §6) —
   Strength-Filter beim Turn-Build. **(erledigt, Phase 3b;
   `HistoryStrengthFilter` in Arthur/Eddie/Ford eingeklinkt, opt-in
   via `vance.prak.contextFilterEnabled`)**
8. **Memory-Promotion-Konsument** (§6.2) — `PrakPromotionService`
   konsumiert `items[]`, wendet Default-Regeln + `affectsExisting`.
   **(erledigt für `items[]`, Phase 4; `affectsExisting` siehe §12.9)**
9. **Label-Lookup-Pipeline** (§7) — `LabelLookupJudge` für
   `affectsExisting`-Anwendung. **(deferred — ohne LLM-Judge zu
   aggressiv; `affectsExisting` wird derzeit nur in der
   PrakRunRecord-Audit gezählt)**
10. **AutoDream-Integration** (§5.3) — Prak-Trigger in
    `specification/auto-dream.md`-Worker einklinken. **(deferred bis
    AutoDream-Worker landet)**
11. **Background-Consistency** (§5.4) — Scheduler + Conflict-Record-
    Schema + Inbox-Integration. **(deferred — braucht Inbox-Subsystem
    + periodisches Scheduling)**
12. **Calibration-Persistence** — `prak_runs`-Collection. **(erledigt,
    Phase 5; eine Row pro erfolgreichem Side-Channel-Lauf mit allen
    Stage-Counts + Trigger + Dauer; gelesen via
    `de.mhus.vance.shared.prak.audit.PrakRunService`)**

**Stand 2026-05-27:** §12.1–8 und §12.12 sind eingebaut; die Pipeline
läuft End-to-End im Compaction-Side-Channel (opt-in via
`vance.prak.sideChannelEnabled`). Was offen ist:

- §12.9 (Label-Lookup-Judge) — `affectsExisting`-Items werden vom
  Promotion-Service entgegengenommen, aber nur in `PrakRunRecord.affectsDeferred`
  gezählt; tatsächliches Supersede/Revoke auf bestehende Memories
  passiert noch nicht (LLM-Judge zu aggressiv ohne Validation).
- §12.10 (AutoDream-Integration) — Trigger 3 fehlt; der AutoDream-
  Worker selbst ist in `specification/auto-dream.md` definiert aber
  noch nicht gebaut.
- §12.11 (Background-Consistency) — Trigger 4 fehlt; braucht
  Scheduler + Inbox-Subsystem für Conflict-Surfacing.
- §12.3 Hot-Path-Marker-Trigger — der Detector ist da, aber der
  Engine-Lifecycle-Hook nach jedem User-Turn fehlt. Wird die direkte
  Reaktion auf „ab jetzt …" liefern.
