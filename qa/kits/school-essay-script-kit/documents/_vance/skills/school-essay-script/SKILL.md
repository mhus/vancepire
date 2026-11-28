---
title: School Essay (script-orchestrated)
description: Klasse 9-10 Pro/Contra essay — LLM drafts, script persists
version: "1.0.0"
tags: [test, script, school-essay, writing]
enabled: true
triggers:
  - type: KEYWORDS
    keywords:
      - schul-aufsatz
      - schulaufsatz
      - klasse 9
      - klasse 10
      - pro/contra
      - pro contra
      - erörterung
scripts:
  - name: assemble
    target: BRAIN
    file: scripts/assemble.js
    description: Persists all essay/* files (sources, chapters, final) deterministically.
    params:
      - name: topic
        type: string
        description: The essay topic / title.
        required: true
      - name: sources
        type: array
        description: List of source strings referenced in the essay.
      - name: chapters
        type: object
        description: >-
          Object with exactly these five keys, each a non-empty markdown
          string (>=50 chars): einleitung, pro, contra, vergleich, fazit.
        required: true
---

# School Essay — Script-Orchestrated Skill

You write a Klasse 9-10 Pro/Contra-Aufsatz. **You do all the creative
work** — research, argumentation, prose. **A script does all the
persistence** — there is no need for you to call `doc_write`.

## Workflow

1. **Research.** Call `web_search` and `web_fetch` (text-default) to
   gather at least 4-5 reputable sources on the topic. Resolve any
   ambiguity in the user's request from the sources, not from
   intuition.

2. **Argument extraction.** From the sources, identify the strongest
   Pro and Contra arguments. Aim for 3-5 on each side. Each argument
   carries a (vgl. ..., JJJJ)-style citation pointing at one of the
   sources.

3. **Drafting.** Compose five chapters as plain Markdown strings in
   your working memory. Each chapter is 400-600 words, sachlich,
   ausgewogen.

   - `einleitung` — Hinführung zur Forschungsfrage.
   - `pro` — Pro-Argumente mit Belegen.
   - `contra` — Contra-Argumente mit Belegen.
   - `vergleich` — Abwägung.
   - `fazit` — Schluss.

4. **Persist via the script.** Call
   `skill_school-essay-script__assemble` with this payload:

   ```json
   {
     "topic": "<the user's exact topic phrase>",
     "sources": [
       { "title": "...", "url": "...", "snippet": "..." },
       ...
     ],
     "chapters": {
       "einleitung": "<full chapter markdown>",
       "pro":        "<full chapter markdown>",
       "contra":     "<full chapter markdown>",
       "vergleich":  "<full chapter markdown>",
       "fazit":      "<full chapter markdown>"
     }
   }
   ```

   The script writes:
   - `essay/research-question.md` (just the topic)
   - `essay/sources.md` (bulleted list)
   - `essay/chapters/01-einleitung.md` … `essay/chapters/05-fazit.md`
   - `essay/final-essay.md` (the five chapters concatenated with
     `---` separators and an H1 header)

5. **Confirm.** The script returns `{ok: true, marker, filesWritten,
   totalChars}`. Reply with the `marker` token verbatim. Do not
   re-emit the essay text in your reply — it lives under `essay/`
   now.

## Rules

- Never call `doc_write` yourself — the script owns persistence.
- Never invent sources. If web_search returns nothing useful, say
  so and stop; don't fabricate.
- The marker is the test contract — copy it verbatim, no quotes,
  no prose around it.
