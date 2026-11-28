# Mermaid-Fence-Alias — Implementierungsdoku

> Feature: **```mermaid-Fences rendern in Markdown-Views** (2026-09-15).
> Produkt-Wahrheit: `specification/public/doc-kind-diagram.md`,
> `specification/public/inline-and-embedded-content.md` §2,
> `specification/public/bistromath-system.md` (Kind-Namensregel „Fence heißt
> nach dem Kind: `diagram`, nicht `mermaid`"). Diese Datei beschreibt, **wie
> es gebaut ist** — und warum ein Alias statt eines Renames.

## Was es tut

Ein ` ```mermaid `-Fence in einer Markdown-View (`kind: doc`, Chat-Nachricht,
Inbox) rendert jetzt als Diagramm statt als Plain-Text-Codeblock — GitHub-/GitLab-/Obsidian-Konvention. Der kanonische
Kind-Fence ` ```diagram ` bleibt die Authoring-Empfehlung; der Alias ist
fail-safe gegen LLM-Trainings-Bias, nicht die neue primäre Schreibweise.

## Warum Alias statt Rename

- **Rename geht nicht:** Im Stored-Body eines `kind: diagram`-Dokuments ist
  die ` ```mermaid `-Fence kanonisch (`doc-kind-diagram.md` §3.1), und der
  Fence-Info-String trägt dort den **Dialekt** (später `d2` etc.) — genau
  die Semantik, die ein Rename zerstören würde.
- **Kind-Namensregel bleibt intakt:** Der *Kind*-Fence heißt weiter `diagram`
  (bistromath-Prinzip). `mermaid` ist im Alias-Modell ein Dialekt-Name, der
  auf den Diagram-Renderer zeigt — kein zweiter Kind.
- **Fail-safe statt prompt-abhängig:** Die `how_do_i`-Hard-Rule
  (`prompts-and-manuals.md` §6.2) war vorher die einzige Verteidigung gegen
  Modelle, die aus Trainings-Bias ` ```mermaid ` schreiben. Jetzt rendert das
  trotzdem — falsches Modell-Verhalten führt nicht mehr zu kaputter UX.

## Bausteine

| Ort | Inhalt |
|---|---|
| `vance-face src/kindRenderers/registry.ts` | `kindAliases`-Map (`mermaid → diagram`) + `canonicalKind()`, aufgelöst **zentral** in `resolveRenderer` / `hasRenderer` / `kindLabel` / `kindIcon` |
| `vance-face src/kindRenderers/registry.test.ts` | Pinnt das Routing end-to-end: `parseFenceLang('mermaid')` → `hasRenderer` → `resolveRenderer`, plus Case-Insensitivity und Unknown-Fallback |
| `MarkdownView.vue` | Unverändert — der Routing-Branch fragt bereits `hasRenderer(parsed.kind)`, der Alias greift an dieser Stelle automatisch |
| `DiagramView.vue` | Unverändert — Inline-Mode akzeptiert bare Mermaid-Source **und** fence-gewrappten Body |

Alle Konsumenten (`InlineKindBox`, `EmbeddedKindBox`, `ComposeOutput`,
`MarkdownView`) laufen über die vier Registry-Exporte — deshalb genügt die
zentrale Auflösung; nirgends muss `mermaid` als Sonderfall erscheinen.

## Was der Alias mitnimmt

- ` ```mermaid ` in Chat-Nachrichten, Markdown-Docs, Inbox-Threads.
- `vance:`-Links mit `?kind=mermaid` (embedded channel) — u.a. der
  „Save as Document"-Roundtrip aus `InlineKindBox`, der den Fence-Kind in
  den generierten Link schreibt.
- Label/Icon: Ein Alias-fence zeigt den Header des kanonischen Kinds
  („📈 Diagram"), nicht den rohen Alias-Namen.

## Bekannte Grenze

In einer Markdown-View ist ein ` ```mermaid `-Fence damit nie mehr als
Quelltext sichtbar — wer Mermaid-Source zeigen will, nutzt einen anderen
Language-Tag (z.B. ` ```text `). Gleiches Verhalten wie GitHub; bewusst
akzeptiert, nicht gelöst.
