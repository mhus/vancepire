# Embeddings & RAG — Einrichtung pro Tenant

> Stand 2026-10-17. Erklärt, was die `ai.embedding.*`-Settings tun, welche
> Provider es gibt und wie man RAG für einen Tenant einschaltet.
> Code: `RagService`, `ProjectRagService`, Package `de.mhus.vance.brain.ai.embedding`.

## Was sind Embeddings?

Ein Embedding-Modell bildet einen Text auf einen Zahlenvektor ab. Texte mit
ähnlicher Bedeutung liegen im Vektorraum nah beieinander — damit wird Suche
nach *Bedeutung* statt nach exakten Wörtern möglich.

In Vancetope nutzt das ausschließlich **RAG** (Retrieval-Augmented Generation):

- Tools `rag_create`, `rag_add_*`, `rag_query`, `rag_list`, `rag_delete`
- `memory_search` (semantische Suche im Projekt-Gedächtnis)
- der automatische Projekt-RAG `_documents`: `ProjectRagService.ensureDefaultRag`
  legt ihn beim Hochfahren eines Projekts an und indexiert die Text-Dokumente
  unter `documents/`

**Der Chat selbst braucht keine Embeddings.** Die Chat-Provider
(`ai.provider.*`, `ai.default.*`, `ai.alias.*`) sind ein völlig getrennter
Settings-Namensraum.

## Settings

Gelesen wird faktisch auf **Tenant-Ebene**: Modell, Key und `baseUrl` löst
`RagService` immer ohne Projekt auf. Nur der An/Aus-Check
(`isEmbeddingEnabled`) berücksichtigt ein Projekt-Override von
`ai.embedding.provider` — ein Projekt kann RAG also abschalten, aber keinen
anderen Provider/Key bekommen.

| Key | Bedeutung |
|---|---|
| `ai.embedding.provider` | `none` (Default), `embedded`, `openai`, `gemini` |
| `ai.embedding.model` | Modellname (Default `gemini-embedding-001` — passt nur zu `gemini`, bei anderen Providern immer setzen) |
| `ai.embedding.apiKey` | PASSWORD; bei `embedded` nicht nötig, bei `openai` immer nicht-leer (Platzhalter reicht für keylose Endpoints) |
| `ai.embedding.baseUrl` | nur für `openai`: OpenAI-kompatibler Endpoint |

**Default ist `none` = RAG aus.** `createRag` lehnt ab, der Indexer-Scheduler
überspringt seine Ticks, kein externer Call. Ein gesetzter `ai.embedding.apiKey`
ohne `ai.embedding.provider` ist wirkungslos.

## Provider

| Provider | Was | Pro | Contra |
|---|---|---|---|
| `none` | RAG aus | kostet nichts | keine semantische Suche |
| `embedded` | E5-small-v2 in-process (ONNX, im Brain-Jar), 384 dim, 512 Token | kostenlos, kein externer Call, kein Key | primär Englisch — bei deutschen Texten deutlich schwächer; CPU-Last im Brain-Pod |
| `openai` | OpenAI oder jeder OpenAI-kompatible Endpoint über `baseUrl` (Cortecs, Ollama, TEI, vLLM, OpenRouter, …) | freie Modellwahl, mehrsprachige Modelle | externer Call, kostet pro Token |
| `gemini` | Google AI Studio | — | eigener Google-Key |

### Cortecs als Embedding-Endpoint

Cortecs bietet `POST /v1/embeddings` OpenAI-kompatibel an. Getestet
2026-10-17: `bge-m3` liefert 1024-dim Vektoren, mehrsprachig, Kosten im
Bereich weniger Token-Cents. **Embedding-Modelle stehen nicht in
`GET /v1/models`** — die Liste zeigt nur Chat-Modelle; das Modell trotzdem
direkt ansprechbar.

Derselbe Cortecs-Key wie für den Chat funktioniert, muss aber **separat**
unter `ai.embedding.apiKey` stehen (kein Rückgriff auf `ai.provider.cortecs.apiKey`).

Einschalten am Tenant (z. B. im Bootstrap-File, siehe `bootstrap.example.yaml`):

```yaml
tenants:
  lab:
    settings:
      ai.embedding.provider: { type: STRING, value: openai }
      ai.embedding.baseUrl: { type: STRING, value: "https://api.cortecs.ai/v1" }
      ai.embedding.model: { type: STRING, value: bge-m3 }
      ai.embedding.apiKey: { type: PASSWORD, value: "" }   # leer = unverändert
```

Schnelltest des Keys ohne Brain:

```
curl -s https://api.cortecs.ai/v1/embeddings \
  -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{"model":"bge-m3","input":"hallo"}'
```

## Fallstricke

- **Das Modell wird beim Anlegen eines RAG fixiert** (`RagDocument`). Ein
  späterer Wechsel von `ai.embedding.*` re-embeddet bestehende RAGs **nicht** —
  Vektoren verschiedener Modelle/Dimensionen sind nicht vergleichbar. Die Wahl
  also einmal bewusst treffen; ein Wechsel heißt RAGs löschen und neu befüllen.
- **Einschalten kostet laufend Geld:** sobald der Provider nicht `none` ist,
  bekommt jedes hochfahrende Projekt seinen `_documents`-RAG und indexiert
  seine Text-Dokumente. Embedding-Calls laufen durch das Kosten-Budget-Gate
  (`BudgetGatedEmbeddingModel`).
- Default-Modell `gemini-embedding-001` passt nur zu `gemini` — bei `openai`
  ohne `ai.embedding.model` geht der Call mit diesem Namen an den fremden
  Endpoint und scheitert.

## Stand auf der Test-Server (2026-10-17)

`ai.embedding.provider` ist in keinem Tenant gesetzt → RAG überall aus.
Gemini wurde aus dem Mandanten entfernt (inkl. eines nie wirksamen
`ai.embedding.apiKey`); `eddie` und `vancetope` laufen Chat-seitig nur über
Cortecs. Eine Entscheidung für einen Embedding-Provider steht aus.
