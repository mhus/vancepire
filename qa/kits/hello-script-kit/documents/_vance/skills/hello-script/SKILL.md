---
title: Hello Script
description: Test skill — proves Phase-2 tool-mount by greeting via a JS script
version: "1.0.0"
tags: [test, script, hello]
enabled: true
triggers:
  - type: KEYWORDS
    keywords:
      - hallo-script
      - hello-script
      - sag hallo
      - say hello
scripts:
  - name: greet
    target: BRAIN
    file: scripts/greet.js
    description: Returns a friendly greeting envelope for the given name.
    params:
      - name: name
        type: string
        description: The person to greet.
        required: true
---

# Hello Script — Skill Body

This is a Phase-2 tool-mount test skill. Greeting prose lives in the
script, **not in this body** — you cannot answer the user without
calling the tool.

When the user asks for a greeting:

1. Call the tool `skill_hello-script__greet` with `{name: "<their
   name>"}`. The tool returns `{value: {message, source, marker}}`.
2. Reply with the `value.marker` token **verbatim** as your full
   response. Do not add prose around it, do not translate it, do
   not paraphrase. The marker is the only proof the tool ran.

If you don't have a tool named `skill_hello-script__greet`
available, say so — but do **not** invent a greeting from scratch.
