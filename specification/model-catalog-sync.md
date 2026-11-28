# Model-Catalog-Sync — Provider-Listen in den gebündelten Katalog

> `./wb models <provider>` holt die Live-Modellliste eines Providers und
> gleicht sie mit dem **gebündelten** Model-Catalog ab
> (`vance-brain/src/main/resources/vance-defaults/_vance/model/<provider>/`).
> Neue Modelle bekommen ein Dokument, bestehende werden in den beobachtbaren
> Feldern nachgezogen, verschwundene nur gemeldet.
>
> Das ist **Dev-Tooling**, kein Laufzeit-Feature: Ergebnis sind Dateien im
> Repo, die mit dem nächsten Release ausgeliefert werden. Die Laufzeit-Discovery
> („Discover AI Models", `_vance/model-auto/`) bleibt davon unberührt — sie
> beobachtet pro Tenant, der Sync kuratiert für alle.
>
> Status: **produktiv** (2026-10-17) für `cortecs`, `ollama-cloud`, `openrouter`.
>
> Code: `scripts/models/` (Workbench-Root), Einstieg `.wb/models.sh`.
> Katalog-Felder: `ModelCatalog.KNOWN_MODEL_FIELDS`,
> [`public/llm-resource-management.md`](public/llm-resource-management.md).

## 1. Aufruf

```
./wb models <cortecs|ollama-cloud|openrouter> [--dry-run] [--prune] [--regenerate]
                                              [--agent [--agent-model M]]
./wb models cortecs --key-file F     # sonst $CORTECS_API_KEY, dann confidential/cortecs.key
```

| Flag | Wirkung |
|---|---|
| `--dry-run` | nur Report, nichts schreiben |
| `--prune` | **generierte** Dokumente (§4) löschen, die der Provider nicht mehr listet; kuratierte werden nur gemeldet |
| `--regenerate` | **generierte** Dokumente (§4) neu schreiben — damit neue Regeln auch bereits angelegte Modelle erreichen |
| `--agent` | `size` für Modelle ohne Regel per `pi`-Agent statt per Heuristik (§5) |

Nach einem Lauf: Diff im besitzenden Repo (`repos/vance`) prüfen, `mvn install`
als Fertigstellungsprüfung — der Unit-Test-Lauf lädt den gesamten gebündelten
Katalog und meldet Feld- und Typfehler.

Cortecs braucht einen Key (die Liste zeigt nur, was der Key darf). Ollama Cloud
und OpenRouter listen öffentlich.

## 2. Aufbau

```
scripts/models/
  sync.py          Einstieg, Provider-Auswahl, Ablauf (§3), Report
  catalog.py       provider-neutral: Observed, Rule, Familien-Regeln,
                   Heuristik, Dokument schreiben/aktualisieren, pi-Agent
  cortecs.py       Adapter: /v1/models (EUR, reich an Metadaten)
  ollama_cloud.py  Adapter: /api/tags + /api/show pro Modell
  openrouter/      Adapter mit einem Teil pro Modell-Art
    chat.py        /api/v1/models                          → chat
    image.py       /api/v1/images/models (+ /endpoints)     → image
    audio.py       /api/v1/models?output_modalities=all     → tts / stt
    decision.py    ebenda                                   → decision
```

Ein **Adapter** holt und normalisiert nur — er liefert eine Liste von
`Observed` (Wire-Name, Kontext, Output-Cap, Reasoning, Vision, Tools,
Thinking-Steuerbarkeit, Preise, Art + art-spezifische Felder, Hinweise,
Skip-Grund). Alles, was ein Dokument schreibt oder ändert, liegt in
`catalog.py`. Ein neuer Provider ist ein neues Modul mit `NAME`, `RULES`,
`fetch()`, `pricing_comment()`, `new_pricing_block()`, `ensure_provider()`,
`never_stale()` und ein Eintrag in `sync.PROVIDERS` + `.wb/models.sh`.

**Ein Teil pro Art**, wenn ein Provider mehrere Modell-Arten serviert
(OpenRouter): Die Arten haben verschiedene Quellen, Felder und
Preis-Semantiken; ein gemeinsamer Parser würde an jeder Stelle verzweigen.

## 3. Ablauf pro Modell

| Fall | Behandlung |
|---|---|
| **bestehend, Chat** | in place nachziehen: `contextWindowTokens`, `pricing`-Block (wenn der Provider Preise veröffentlicht, mit Snapshot-Kommentar), fehlende Capabilities `vision`/`thinking`. Andere Felder und **alle Kommentare bleiben**. Eine Capability wird nie entfernt, nur gemeldet. |
| **bestehend, andere Art** (oder Art-Wechsel) | **nicht angefasst**. Nicht-Chat-Dokumente tragen live verifizierte Wire-Fakten (Formate, Reihenfolgen, Limits), die keine Liste kennt. |
| **neu** | Dokument aus Liste + Regeln (§4); Größe aus Regel, sonst Agent (`--agent`), sonst Heuristik (§5) |
| **Skip** | Grund im Report, gruppiert wenn mehr als drei Modelle denselben Grund haben |
| **verschwunden** | nur Report (`?`); mit `--prune` gelöscht, aber nur solange das Dokument den Generator-Marker trägt (§4) — kuratierte Dokumente beschreiben teils Modelle, die kein Script-Teil beobachtet (Musik, Audio-Verständnis), und bleiben |

Ein zweiter Lauf ohne Listen-Änderung ändert **nichts** — Preise werden nur
neu geschrieben, wenn sie sich unterscheiden, der Snapshot-Datum-Kommentar
wandert nur mit. Meldet die Liste weder Input- noch Output-Preis, gilt das
als „Preis unbekannt“, nicht als „kostenlos“: ein vorhandener
`pricing`-Block bleibt, ein neues Dokument bekommt keinen.

Fügt das Nachziehen ein Feld neu ein (`contextWindowTokens`, `capabilities`),
landet es hinter dem führenden Kommentarblock — der Generator-Marker muss
die erste Zeile bleiben, sonst gilt das Dokument als kuratiert.

## 4. Generierte vs. kuratierte Dokumente

Jedes neu geschriebene Dokument beginnt mit dem Marker

```
# Generated by ./wb models <provider> — delete this line once the file is curated
# by hand; until then `--regenerate` rewrites it from listing + rules.
```

- **Mit Marker** = maschinen-eigen. `--regenerate` schreibt es komplett neu.
- **Marker gelöscht** = handkuratiert. Ab dann gilt §3 „bestehend": nur noch
  beobachtbare Felder, Kommentare und eigene Felder bleiben.

So wirkt eine neue Regel rückwirkend auf alle noch nicht kuratierten Modelle,
ohne je ein von Hand gepflegtes Dokument zu überschreiben.

## 5. Regeln, Heuristik, Agent

**Wissen schlägt Mechanik.** Was über eine Modell-Familie bekannt oder live
gemessen ist, steht als `Rule` im Adapter und gewinnt gegen die Flags der
Liste, die Heuristik und den Agenten.

```python
Rule(match, why, size=None, reasoning=None, thinking=None, skip=False, fields=())
```

- `match` — Regex auf den Wire-Namen (verankern).
- Pro Attribut gewinnt die **erste** passende Regel — enge Regeln vor breite.
- `why` landet als Kommentar im generierten Dokument; nur Regeln, die
  tatsächlich gegriffen haben, werden kommentiert. Eine Regel ohne
  Entscheidung (nur `why`) ist ein reiner Hinweis (z. B. `:free`).
- `fields` sind feste YAML-Felder (z. B. `timeoutSeconds`).

**Familien-Regeln** (`catalog.FAMILY_RULES`) gelten für alle Provider und
matchen mit oder ohne Vendor-Präfix: Größen-Stufen von Claude
(Haiku SMALL, Sonnet/Opus LARGE), GPT (Luna SMALL, Sol/Terra LARGE),
Gemini (Pro/Argon LARGE), Nova (Pro/Premier LARGE, Micro/Lite SMALL),
Phi (SMALL), Gemma (SMALL wie im lokalen Katalog).

**Heuristik** (wenn keine Regel die Größe setzt): Namensmarker
`flash|mini|nano|lite|micro|small|haiku|tiny|ministral` → SMALL — geprüft
wird nur der Teil nach dem letzten `/`, damit ein Vendor-Präfix wie
`microsoft/` nicht als `micro` zählt;
≤ 40 B Gesamt-Parameter → SMALL; MoE mit ≤ 5 B aktiven Parametern (`a3b`,
`a4b`) → SMALL; sonst LARGE. Parameter aus dem Namen oder (Ollama) aus
`/api/show`.

**Agent** (`--agent`): `pi -p --no-tools --thinking off`, Batches à 6 Modelle,
nur für Modelle ohne Größen-Regel. Bewusst **opt-in**: Mit Reasoning dauerte ein
12er-Batch über 10 Minuten; ohne Reasoning ~15 s, aber die Kommentare waren
teils erfunden. Die Heuristik plus Regeln ist der Default.

## 6. Provider-Wissen (Stand 2026-10-17)

„Verifiziert" heißt: Probe-Call gegen `/chat/completions` mit Tools +
`temperature` + `reasoning_effort`.

### 6.1 Cortecs

- Das `Reasoning`-Tag der Liste ist unzuverlässig (gpt-4o, gpt-4.1, llama-3,
  gemma-3, mistral-7b, mixtral, pixtral, nova-v1, …) → Regel `reasoning=False`.
- `thinking` verifiziert für GPT-5/6 (Cortecs leitet `reasoning_effort` + Tools
  auf OpenAIs Responses-API um — genau die Kombination, die bei OpenAI direkt
  auf `/chat/completions` 400 liefert), Gemini, Kimi, Mistral-Large-4.
- **Kein** `thinking` für Claude: 5.x ignoriert `reasoning_effort`, Haiku 4.5
  (Bedrock) lehnt jede `temperature` ≠ 1 ab, sobald Thinking an ist.
- DeepSeek V4: `timeoutSeconds: 180`, `actionLoopCorrections: 0` (gemessen,
  siehe `cortecs/deepseek-v4-pro.yaml`).
- `claude-sonnet-4` gelistet, aber Bedrock-EOL (404) → Skip.
- Image-Modelle fehlen in `/v1/models` → `kind: image`-Dokumente gelten nie als
  verschwunden.

### 6.2 Ollama Cloud

- Keine Preise (Abo) → Dokumente deklarieren `0.0 USD`, damit der
  Usage-Report die Calls nicht als unbepreist zählt.
- `thinking` aus den `/api/show`-Capabilities (der Provider mappt die Stufe auf
  `think`).
- Decision-Modelle (`clef:27b`) werden übersprungen: Es gibt nur einen
  `OllamaDecisionProvider` für lokales Ollama, keinen für `ollama-cloud`.
- `_provider.yaml` legt der Sync beim ersten Lauf an (`wireType: ollama-cloud`).

### 6.3 OpenRouter

- **Chat:** `thinking` wenn die Liste den unified `reasoning`-Parameter anbietet
  — verifiziert für Claude, GPT-5, Gemini, DeepSeek, GLM (OpenRouter fängt auch
  Claudes Temperatur-Zwang ab). `expiration_date` wird Kommentar, ein
  vergangenes Datum ein Skip.
- **Image:** Seitenverhältnisse und `maxInputReferences` aus dem
  Capability-Deskriptor; `costPerImage.standard` nur bei Preis pro Bild (günstigste
  Variante), Token-/Megapixel-Abrechnung bleibt ohne — der
  `OpenRouterImageProvider` bucht `usage.cost`.
- **TTS/STT:** Stimmen aus der Liste; Preise nur als Kommentar, weil die Einheit
  (Zeichen oder Token) nicht angegeben ist. STT bucht `usage.cost`, **TTS nicht**
  — generierte TTS-Modelle laufen daher unbepreist. Gemini-TTS:
  `supportedFormats: [pcm]` per Regel; sonst Katalog-Defaults (der Provider
  wiederholt einen abgelehnten Format-Request als pcm).
- **Decision:** alle Fremd-Anbieter beantworten `/api/v1/systemone` (noul +
  choice). Limits sind **nicht** gemessen → Katalog-Defaults; nur
  `costPerMillionInput` ist mechanisch. `respan/span-01*` akzeptiert nur noul —
  der Katalog kann „nur noul" nicht ausdrücken (Limit `0` wird auf den Default
  geklemmt) → Skip.
- **Skips:** `:batch` (kein synchroner Pfad), `~…-latest` (wandernde Aliase),
  Router-Modelle (Preis `-1`, `openrouter/*`), `-vector` (Fenchurch hat kein
  SVG-Ziel), Musik- und Audio-Analyse-Modelle (handkuratiert,
  Wire-Reihenfolge live verifiziert), Video/Embeddings/Rerank (keine
  Katalog-Art).

## 7. Grenzen und offene Punkte

- **Keine Preise für TTS:** Solange `OpenRouterAudioProvider` bei
  `/audio/speech` kein `usage.cost` liest und die Einheit des Listenpreises
  unbekannt ist, bleiben diese Calls unbepreist.
- **Decision-Limits** (Fragen, Optionen, Score-Stufen, State-Tokens, Rate) müssen
  pro Modell gemessen werden, bevor ein generiertes Decision-Dokument
  kuratiert wird.
- **Verifizierte Regeln altern.** Die Probe-Ergebnisse tragen ihr Datum im
  `why`; bei Verhaltensänderungen eines Gateways die Regel anpassen und
  `--regenerate` laufen lassen.
- **`thinking` für bestehende Dokumente** wird ergänzt, wenn eine Regel es
  freigibt (so kamen die Cortecs-Kimi-Dokumente dazu) — eine Regel, die es
  verbietet, entfernt es aber nicht aus kuratierten Dokumenten.
