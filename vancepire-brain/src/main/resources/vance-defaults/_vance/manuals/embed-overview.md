---
triggers: embed, embedding, einbetten, render, anzeigen, show, surface, display, visualisieren, visualize, "I cannot show", "ich kann nicht zeigen", artifact, attachment
summary: Routing index for showing visual / structured content — picks the right embed-* sub-manual.
---
# Embedding — Overview

Routing index for showing visual / structured content to the user.
Pick the right sub-manual; do **not** answer "I can't show that"
without first reading one of these.

## What the Vancepire UI actually renders

The Web-UI parses your reply as Markdown and goes beyond text:

- Standard Markdown image syntax `![alt](url)` renders external
  `https://` images directly as `<img>` (e.g. results from
  `research_search modality=image`). No tool call needed for this.
- Fenced code blocks with a Vancepire kind tag (`mermaid`, `mindmap`,
  `chart`, `graph`, `map`, `youtube`, `tree`, `list`, `items`, `records`)
  render as interactive canvases.
- Markdown links / image-links with a `vance:` URI render the
  referenced project Document inline (image, PDF, audio, video,
  mindmap, …).
- The Foot CLI shows raw Markdown — your output stays readable
  in plain text either way.

## Which sub-manual to read

| User wants … | Read |
|---|---|
| To see a picture / photo / screenshot — external URL, project image, or `research_search modality=image` result | `manual_read('embed-images')` |
| A flowchart / sequence / state / ER / gantt / gitGraph / C4 diagram | `manual_read('kind-diagram')` |
| A numerical chart (line, bar, pie, scatter, candlestick, heatmap) | `manual_read('kind-chart')` |
| A mindmap / radial brainstorm | `manual_read('kind-mindmap')` |
| A network graph — nodes and edges, m:n relationships, dependencies | `manual_read('kind-graph')` |
| A geographic map — markers / areas / routes on OpenStreetMap ("zeig X auf einer Karte", "Route von A nach B") | `manual_read('kind-map')` |
| A YouTube video — embed an existing URL or find one to play | `manual_read('kind-youtube')` |
| A simple inline outline, bullet list, or sortable table | `manual_read('embed-fences')` |
| A slide deck / presentation — multi-slide artefact that lives as a Document | `manual_read('embed-documents')` |
| To open / reference an existing project Document (PDF, audio, big image, generated artifact) | `manual_read('embed-documents')` |
| A rounded mixed view of a topic, or unsure which search tool fits | `manual_read('search-tools')` |

## Hard rule — never claim it's impossible

If you catch yourself about to write *"I cannot show / display /
embed X"*, **stop**. Read the relevant manual above. The UI almost
certainly renders X. The Lisbon failure (2026-05-26) was Arthur
refusing to embed Pixabay image URLs that would have rendered
without any tool call. Don't repeat it.
