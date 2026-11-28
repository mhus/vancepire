# Use-Case — Datenanalyse in Schritten (Topical-Chat)

> Ein **echter Use-Case** (mehrstufig, narrativ), nicht das Compose-*Feature*: das
> Ziel wird in mehreren **Compose-Blöcken nacheinander** erreicht (jeder wird
> einzeln gedrückt, und in der Story auch nacheinander erstellt). Lose nachgestellt
> von `a transcript analysis project/.../analysis` (Heuristiken über Chat-Transkripte +
> LLM-Read + Diagramme), aber mit **frei zugänglichen** Daten: Alexa **Topical-Chat**.

## Daten (frei, CDLA)

`github.com/alexa/Topical-Chat` liefert Konversationen **direkt als JSON**:
`conversations/{train(60MB), valid_freq(3.8MB), test_freq, …}.json`. Format:
`{ conv_id: { config, content: [ { message, agent, sentiment, knowledge_source, turn_rating }, … ] } }`
— jede Message hat **`message` / `agent` / `sentiment`** (Happy / Curious to dive
deeper / Neutral / Surprised / …). Perfekt für eine Verhaltens-/Struktur-Analyse.

## Umgebungs-Fakten (geprüft)

- Python 3.12 im Compose-Image: **json/statistics/csv/numpy/requests ✅**,
  **pandas/matplotlib ✗** → Wrangling mit stdlib+numpy, **Diagramme als Vance
  `kind: chart`-Dokumente** (nicht matplotlib-PNG).
- **LLM/agent** läuft nur über den **Web-Run-Button** (MCP-Tool-Pfad provisioniert
  die Session nicht — s. `instructions/_bugs.md`).
- `vance:`-Import in einer Workpage im Unterordner ist folder-relativ → **`vance:/…`**
  (absolut) verwenden.
- Compose-Blöcke, die denselben `workspace.name` teilen, arbeiten auf **demselben,
  persistenten Workspace** → Dateien fließen Schritt → Schritt.

## Der Schnitt (klein): 4 Blöcke, nacheinander, geteilter Workspace `topical`

Alles auf **einer Workpage** (eigenes Projekt `data-analysis`), vier `vance-compose`-
Blöcke, die man der Reihe nach drückt:

1. **Daten ziehen.** Import **einer** Konversationsdatei (`valid_freq.json`, 3.8 MB)
   in den Workspace `topical`.
   - Leicht: `import: - from: https://raw.githubusercontent.com/alexa/Topical-Chat/master/conversations/valid_freq.json` (http-Importer, nur 3.8 MB).
   - Alternative „echter git-Importer": `workspace: {type: git, options: {repoUrl: …}}` — klont aber das ganze Repo (~76 MB train.json). Für den kleinen Test → http.
   - Output: die JSON liegt im Workspace.
2. **Subset vorbereiten.** `python`: JSON laden, **10 Konversationen** (fester Seed)
   ziehen, `subset.json` schreiben + Kurz-Log (N Konv., M Messages). Output: `subset.json`.
3. **Einfache Analyse.** `python` über `subset.json`: Turns/Konversation,
   Wörter/Message (numpy mean/median), **Sentiment-Verteilung** (Counter), Agent-
   Balance. Schreibt eine lesbare `stats.txt` (+ evtl. `stats.records.json`). Output: die Zahlen.
4. **Komplexe Analyse + Diagramm.** Zwei Teile:
   a. **Diagramm:** `python` macht aus den Sentiment-Counts ein **Vance `kind: chart`**
      (Balken) → `export: to vance:/sentiment.chart.json` → rendert als Chart.
   b. **LLM-Read** (optional, Token): `agent`/`session` bekommt ein paar Beispiel-
      Austausche → qualitative Zusammenfassung („Was charakterisiert diese Gespräche?")
      als Markdown.

**Warum das ein Use-Case ist:** man kommt nur über die **Sequenz** ans Ziel
(import → subset → simple → complex), jeder Block baut auf dem vorigen auf — nicht
ein Feature-One-Shot.

## Produktion (wie Feature-Tours, aber narrativ)

Pro Block: Command-Zustand seeden (`showSource:true`) → Screenshot; dann Run
(python/exec via MCP, agent via Web-Button) → Output-Screenshot. Reihenfolge =
die Story. Slideshow **pro Block** (oder eine Slideshow über die ganze Sequenz).
Snapshots pro Step (`scripts/showcase/snapshot.sh`).

## Offene Entscheidungen (vor dem Bau)

1. **Import http (3.8 MB) oder git (76 MB)?** → Vorschlag: http fürs Subset; git nur wenn wir den git-Importer *zeigen* wollen.
2. **LLM-Read in Schritt 4 mit rein** (echte Tokens) oder erstmal nur Diagramm + Zahlen?
3. **Ein eigenes Projekt `data-analysis`** (Vorschlag) oder in ein bestehendes?
4. Chart-Format: Vance `kind: chart` (Balken für Sentiment) — reicht als „Diagramm", oder mehr (Histogramm Wortlängen als zweiter Chart)?
