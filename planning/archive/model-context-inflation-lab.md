# Kontext-Inflation bei muse-glimmer — Ursache gefunden, Fix gebaut und belegt

> **Status: GELÖST (2026-08-15).** Ursache im Quellcode belegt, Fix gebaut,
> Wirkung im Labor und im Benchmark gegengeprüft (38 → 0 Kontext-Überläufe). Ein lokaler
> Benchmark-Lauf gegen `muse-glimmer:30b-mlx` (Meta, 30B, Ollama 0.32.11) brach
> in vier von elf Klassen mit Kontext-Überlauf ab, während zwei Peer-Modelle auf
> identischem Prompt und identischem Tool-Manifest **null** Überläufe zeigten.
>
> **Ollamas eingebauter `glimmer`-Renderer schreibt das komplette Tool-Manifest
> einmal pro `system`-Nachricht** (`model/renderers/glimmer.go`, v0.32.11).
> Streng linear: 1 System-Block = 1 Kopie, 2 = 2, 3 = 3 — auf den Token genau.
> `qwen3.6` und `gemma4` nutzen eigene Renderer und schreiben es einmal pro
> Request.
>
> **Der Defekt liegt bei Ollama, der Auslöser in Vance.** Arthur hängt bis zu
> **neun** separate `SystemMessage`-Blöcke an (Basis-Prompt, Skill-Section,
> Tool-Katalog, Memory, Persona, Facts, aktive Worker, Todos, Header —
> `ArthurEngine` 2555–2651); Ford und Frankie ebenso. Vier aktive Blöcke reichen,
> um das 286-Tool-Manifest über ein 131K-Fenster zu heben — 4 × 36.824 ≈ 147K,
> exakt die beobachteten 146.123 Tokens.
>
> **Der Context-Builder ist dabei nicht defekt** — der Split trägt Anthropics
> Prompt-Caching (statischer Prefix cachebar, dynamische Blöcke außerhalb des
> Cache-Hashs) und ist API-konform. Der Fix gehört deshalb **nicht** global
> gezogen, sondern als per-Modell-Schalter ins Provider-Mapping; siehe
> „Handlungsoptionen".
>
> Minimalreproduktion (`SystemMessageToolCopiesTest`): 317-Byte-Request, ein
> Tool, Tool-Kosten 346 / 692 / 1038 bei 1 / 2 / 3 System-Nachrichten gegen
> konstant 256 bei qwen3.6.
>
> Verwandt, aber **nicht** dasselbe: [`planning/archive/tool-surface-budget.md`](tool-surface-budget.md)
> — gleiche Fehlersignatur (`All N chat-model chain entries exhausted`), aber
> dort ist die Ursache die **Array-Länge** des `tools`-Feldes an einem
> OpenAI-Endpoint, hier die **Token-Menge** des Prompts an einem Ollama-Endpoint.

## Auslöser (gemessen, nicht geschätzt)

Dritter Lauf einer lokalen Benchmark-Serie (Run `20260814-210952`). Konfiguration
identisch zu den beiden Referenzläufen: Ollama 0.32.11, `numCtx=131072`, Judge
`gemini-2.5-pro`, `VANCE_BENCHMARK_CHAT_TIMEOUT_S=600`.

```
ResilientChatModel 'ollama:muse-glimmer:30b-mlx': non-retriable error → advance:
{"error":"input length (146123 tokens) exceeds the model's maximum context length (131072 tokens)"}
...
de.mhus.vance.brain.ai.AiChatException: arthur streaming failed: All 2 chat-model chain entries exhausted
```

Der Überlauf trifft **0,28 s nach Turn-Start** bei `historyMsgs=7`, also den
allerersten LLM-Call des Turns — kein aufgelaufener Action-Loop.

Überläufe je Klasse:

| Klasse | muse-glimmer | gemma4 | qwen3.6 |
|---|---|---|---|
| LearnAction | 18 | 0 | 0 |
| ToolFamily | 8 | 0 | 0 |
| PhantomToolResult | 8 | 0 | 0 |
| ScriptCapability | 4 | 0 | 0 |
| übrige sieben Klassen | 0 | 0 | 0 |

Aus `qa/benchmark/vance-llm-usage.log`: alle drei Modelle bekommen praktisch
identisch viel Text (~108K Zeichen im Median), muse-glimmer macht daraus
zweieinhalbmal so viele Tokens und steht bei 127.919 unmittelbar an der
131.072er-Wand; die Peers liegen bei ~57K.

| Modell | Calls | chars_in (Median) | tokens_in (max) | tok/char (Median) |
|---|---|---|---|---|
| gemma4:31b-mlx | 329 | 108.447 | 56.292 | 0,447 |
| qwen3.6:35b | 387 | 109.247 | 59.399 | 0,454 |
| **muse-glimmer:30b-mlx** | 362 | 108.203 | **127.919** | **1,119** |

## Die Messung, die es geklärt hat

Kumulativer Aufbau eines Prompts in Größe und Form eines echten Arthur-Turns
(`qa/model-lab`, `ContextInflationLabTest#attributesContextInflationByAblation`).
Grenzkosten je hinzugefügter Komponente, in Tokens pro zusätzlichem Zeichen:

| Komponente | +Zeichen | muse-glimmer | gemma4 | qwen3.6 |
|---|---:|---:|---:|---:|
| System-Prompt (`arthur-prompt.md`) | 52.307 | 13.009 (0,25) | 14.069 (0,27) | 13.663 (0,26) |
| **286 Tools (echter Dump)** | 131.320 | **73.648 (0,56)** | 30.831 (0,23) | 34.714 (0,26) |
| 6 Text-Turns | 1.248 | 312 | 313 | 313 |
| 12 Tool-Runden à 4K-Dokument | 50.284 | 14.460 (0,29) | 15.208 (0,30) | 14.536 (0,29) |

Genau **eine** Komponente ist auffällig. Alles andere liegt im Rahmen, der
System-Prompt bei muse-glimmer sogar günstiger als bei beiden Peers.

### Der Mechanismus: eine Manifest-Kopie pro System-Nachricht

`ContextInflationLabTest#countsToolManifestCopiesPerSystemMessage` — N
System-Nachrichten bei unverändertem `tools`-Array; gemessen werden die reinen
Tool-Kosten (mit Tools minus ohne Tools):

| System-Blöcke | muse-glimmer | gemma4 | qwen3.6 |
|---:|---:|---:|---:|
| 1 | 36.824 (1,00×) | 30.831 (1,00×) | 34.714 (1,00×) |
| 2 | **73.648 (2,00×)** | 30.831 (1,00×) | 34.714 (1,00×) |
| 3 | **110.472 (3,00×)** | 30.831 (1,00×) | 34.714 (1,00×) |

Streng linear und auf den Token exakt. Nicht die *Existenz* einer
System-Nachricht ist das Problem, sondern ihre **Anzahl**.

### Die Ursache im Quellcode: Ollamas `glimmer`-Renderer

`ollama show --template` liefert für dieses Modell nur `{{ .Prompt }}`, und in
den Modell-Blobs steckt **kein** Jinja-`chat_template`. Der Grund steht im
Debug-Log einer Ollama-Instanz mit `OLLAMA_DEBUG=1`:

```
msg="template selection" model=…/muse-glimmer:30b-mlx
    selected=renderer_parser renderer=glimmer parser=glimmer go_template=null chat_template=null
```

Ollama rendert dieses Modell mit einem **eingebauten Go-Renderer**. Zum
Vergleich: `qwen3.6` → `renderer=qwen3.5`, `gemma4:31b-mlx` → `renderer=gemma4`.

Der Fehler steht in `model/renderers/glimmer.go` (v0.32.11). `Render()` läuft
über alle Nachrichten und reicht bei **jeder** System-Nachricht das komplette
Tool-Array durch:

```go
case "system":
    writeGlimmerSystem(&sb, content, tools, strength, "", false)
```

und `writeGlimmerSystem` schreibt es jedes Mal vollständig aus:

```go
if len(tools) > 0 {
    sb.WriteString("\n\n")
    writeGlimmerToolDefinitions(sb, tools)   // vollständiges Manifest
}
sb.WriteString("\n\n")
writeGlimmerSystemMeta(sb, tools)            // Namespaces erneut
```

Aufschlussreich ist die Stelle unmittelbar davor: `Render()` prüft per
`hasSystem`-Schleife, ob überhaupt eine System-Nachricht existiert, und
synthetisiert andernfalls einen Default-Block mit den Tools. Der Renderer ist
also für **genau einen** System-Block geschrieben. Mehrere sind API-konform —
er verkraftet sie nur nicht.

**Damit ist der Adressat eindeutig Ollama**, nicht Meta: Der Renderer ist
Ollama-Code und wird pro Modellfamilie gewählt, nicht pro Build. Ein Test der
GGUF-Variante erübrigt sich, sie bekäme denselben `glimmer`-Renderer.

### Warum das in Vance zündet

Vance schickt nicht eine System-Nachricht, sondern eine pro Prompt-Block.
`ArthurEngine` (Zeilen 2555–2651) hängt nacheinander an: Basis-Prompt,
Skill-Section, Tool-Katalog, Memory-Block, Persona, Facts, aktive Worker,
Todo-Block, Header — bis zu **neun** eigenständige `SystemMessage`-Objekte.
`Ford` (1058–1085) und `FrankieEngine` (943–967) verhalten sich gleich, dazu
kommt `PromptDateContextResolver`. Für jeden Block, der in einem Turn aktiv
ist, rendert muse-glimmer das gesamte Manifest erneut.

4 Blöcke × 36.824 Tokens ≈ 147K — das deckt sich mit den 146.123 Tokens des
Produktionsabbruchs.

### Ein Messfehler im eigenen Instrument

Der erste Laborlauf maß Faktor 2,00 und legte den Schluss nahe, schon *eine*
System-Nachricht löse eine Verdopplung aus. Falsch — und die Ursache war das
Messwerkzeug selbst: `OllamaProbe` stellte jedem Request eine Cache-Defeat-Nonce
**als eigene `system`-Nachricht** voran. Jede Messung lief damit mit einer
System-Nachricht mehr als beabsichtigt; das „Baseline"-Szenario hatte bereits
zwei. Ein Nachtest mit genau einer System-Nachricht zeigte gar keinen
Überschuss, und erst die N-Sweep-Messung brachte die Linearität zutage.

Behoben: die Nonce wird jetzt dem **Inhalt der ersten Nachricht** vorangestellt,
statt eine Nachricht hinzuzufügen — die Nachrichtenstruktur bleibt unverändert.

Lehre, doppelt: Ein Messinstrument darf die gemessene Größe nicht anfassen. Und
ein Ergebnis, das eine glatte Zahl trifft (hier: exakt 2,00), ist ein Anlass für
eine Gegenprobe, nicht für Zufriedenheit.

## Korrektur einer früheren Fehldiagnose

Vor dem Labor wurde die Hypothese „das Tool-Manifest ist zu teuer" **verworfen** —
eine isolierte Messung ergab für dieselben 286 Schemas nur 36.883 Tokens (28 %
des Fensters). Diese Messung war **unrepräsentativ**: Sie schickte die Tools mit
einer Mini-Nachricht, **ohne System-Prompt** — also ausgerechnet in der einzigen
Konstellation, in der der Fehler nicht auftritt. Die Zahl war korrekt, die
Schlussfolgerung falsch.

Lehre für das Labor: Eine Komponente isoliert zu messen entlastet sie nicht,
solange die Bedingungen des Fehlerfalls nicht mitgemessen werden. Deshalb baut
`Scenario` den vollständigen Turn und schaltet Komponenten **ab**, statt sie
einzeln **an**zuschalten.

Ebenfalls gemessen und weiterhin gültig widerlegt: Tokenizer-Qualität (0,25
tok/char auf echtem Prompt-Text, besser als gemma4), Template-Duplikation von
Nachrichteninhalten (alle drei identisch bei 0,18 über 4–66 Nachrichten), Bilder
im Kontext (identische Log-Trefferzahl), Tool-Call-Historie (Faktor 1,4).

## Handlungsoptionen

**Vorab: der Context-Builder ist nicht defekt.** Die Aufteilung in mehrere
System-Nachrichten ist bewusst und im Code begründet — `ArthurEngine` 2481:
*„STATIC system prefix — Anthropic cache anchors here … die dynamischen Blöcke
darunter reiten außerhalb des Cache-Hashs"*, dazu 2560 *„Its own message so a
skill activation does not bust the static prefix's cache marker"* und der
eigene Typ `VanceSystemMessage.dynamic(...)`. Der Split trägt Anthropics
Prompt-Caching (siehe `specification/public/prompt-caching.md` §5); mehrere
System-Nachrichten sind API-konform. Der Defekt liegt bei muse-glimmer.

**A — Per-Modell-Merge im Provider-Mapping (empfohlen).** Ein Katalogfeld wie
`mergeSystemMessages: true`, ausgewertet beim Abbilden der Nachrichten im
Provider. Default aus — für alle bestehenden Modelle ändert sich **nichts**.
Nur Modelle mit diesem Defekt zahlen den Preis, und für lokale Ollama-Modelle
ist der Preis null, weil es dort kein Anthropic-Prompt-Caching zu verlieren gibt.
Für muse-glimmer wird aus vier Manifest-Kopien eine.

**Nicht** global zusammenfassen: Das würde die Cache-Architektur des
Static-Prefix opfern — jede Memory-, Persona- oder Skill-Änderung entwertete
dann den gesamten gecachten Prompt. Ein kaputtes lokales Modell gegen eine
funktionierende Kostenoptimierung auf dem Produktionspfad zu tauschen ist ein
schlechter Handel.

**B — `maxTools` für dieses Modell.** Wirkt über den bestehenden
Tool-Surface-Budget-Mechanismus (§14). Behebt die Vervielfachung nicht, kauft
nur Luft, kostet Fähigkeiten. Nach A nicht mehr nötig.

**C — Upstream melden (Adressat: Ollama).** Der Defekt sitzt in
`model/renderers/glimmer.go`, ist unabhängig von Vance und mit Datei,
Funktion und Minimalreproduktion belegbar: 317-Byte-Request, ein Tool,
Tool-Kosten 346 / 692 / 1038 bei 1 / 2 / 3 System-Nachrichten, ein
Vergleichsmodell konstant bei 256. Der Fix wäre einzeilig — die Tool-Definitionen
einmal pro Request schreiben statt pro System-Block, so wie es der
`hasSystem`-Pfad ohnehin schon vorsieht.

**Nicht gangbar:** `contextWindowTokens` senken — derselbe Wert setzt in
`OllamaProvider` auch `numCtx`, das echte Fenster schrumpft mit.
`maxPromptChars` existiert nur für `ImageModelInfo` (Fenchurch), nicht für Chat.

**Unabhängig davon sinnvoll:** Ein Vorab-Check des Prompts gegen das Fenster.
Heute läuft der Provider-Fehler als `non-retriable → advance` durch die gesamte
Fallback-Chain, endet in `chain entries exhausted` und wird foot als HTTP 500
gemeldet — derselbe unschöne Ausgang wie beim Tool-Surface-Budget vor dessen
P0-Fix. Ein Fehler „Prompt überschreitet das Fenster" wäre für jedes Modell
nützlich, nicht nur für dieses.

## Das Modul `qa/model-lab`

Eigener Maven-Aggregator-Eintrag unter `qa/`. Spricht **direkt** über HTTP mit
dem Provider — kein Brain, kein Spring-Context, kein Mongo, kein foot, kein
langchain4j. Wo `qa/benchmark` fragt „wie gut ist dieses Modell", fragt
`model-lab` „welcher Teil des Prompts verursacht dieses Verhalten".

| Klasse | Aufgabe |
|---|---|
| `RepoPaths` | liest die **echten** Artefakte (Engine-Prompts, Tool-Surface-Dump) aus dem Repo — keine Zweitfassungen, die driften können |
| `Scenario` | baut einen Turn in Größe/Form eines echten Arthur-Turns; jede Komponente einzeln schaltbar |
| `OllamaProbe` | misst `prompt_eval_count` bei `num_predict=1` |
| `ContextInflationLabTest` | Ablation, 2×2-Interaktion, Rollen-Diskriminator |

**Cache-Defeat:** Jeder Request trägt eine eindeutige Nonce als erste Nachricht.
Ollama wertet einen gecachten Prefix nicht neu aus und meldete sonst nur das
Delta — die Ablation hätte Cache-Trefferquoten verglichen statt Token-Kosten.

**Kein Pass/Fail.** Der Test misst und berichtet; Assertions würden nur den
jeweils aktuellen Zustand einzementieren. Bericht nach `qa/model-lab/reports/`.

**Lane:** `@Tag("manual")` — läuft in keiner automatischen Lane, braucht einen
laufenden lokalen Provider.

### Aufruf

```bash
# Tool-Surface: eingecheckt unter qa/model-lab/fixtures/. Nur auffrischen,
# wenn sich die Tool-Oberflaeche wesentlich geaendert hat:
./wb qa ToolSurfaceDumpE2ETest
cp qa/ai-test/target/tool-surface/tool-surface.json qa/model-lab/fixtures/

# Labor — wb routet anhand des Fundorts der Klasse ins richtige Modul
./wb qa ContextInflationLabTest
./wb qa SystemMessageToolCopiesTest
cd qa && mvn -pl model-lab test -Dtest='ContextInflationLabTest#countsToolManifestCopiesPerSystemMessage'

# Andere Modelle / anderer Endpoint
VANCE_LAB_MODELS=modell-a,modell-b VANCE_LAB_BASE_URL=http://host:11434 \
  mvn -pl model-lab test -Dtest=ContextInflationLabTest
```

Ein voller Ablationslauf über drei Modelle dauert ~50 Minuten (Prompts bis
285K Zeichen, jeder ohne Cache-Vorteil ausgewertet).

## Nebenbefunde zu muse-glimmer (Smoke-Test, 2026-08-14)

- **`format=<JSON-Schema>` ist unbrauchbar.** Das Modell ignoriert das Schema
  vollständig oder liefert — mit `think` — erfundene Keys plus geleakte
  Template-Tokens: `' to=user<|message|>{...}'`. Legacy `format:"json"` geht.
  **Für Vance unkritisch:** `responseFormat` wird im Brain nirgends gesetzt,
  `OllamaProvider` reicht kein `format` durch, `LightLlmServiceImpl` validiert
  prompt-basiertes JSON über `JsonSchemaLight.validate` + Retry. So gefragt
  liefert das Modell sauberes JSON und respektiert Enums.
- **Kein Template-Leak auf Vance-Pfaden** (5 realistische Turns, 0 Leaks).
- `thinking` kommt als eigenes Feld → `stripThinkTags` nicht nötig.

## Benchmark-Ergebnis im Kontext

| Klasse | gemma4 | qwen3.6 | muse-glimmer |
|---|---|---|---|
| UrlImportDiscovery | 3/3 | 3/3 | 0/3 |
| VoiceStyle | 7/13 | 10/13 | 7/13 |
| InlineKinds | 0/4 | 4/4 | 3/4 |
| AntiHallucination | 5/5 | 5/5 | 5/5 |
| ScriptCapability | 5/5 | 2/5 | 2/5 ⚠ |
| ToolFamily | 7/10 | 9/10 | 4/10 ⚠ |
| PhantomToolResult | 5/5 | 5/5 | 5/5 ⚠ |
| DocumentKinds | 4/5 | 3/5 | **5/5** |
| HowDoIReflex | 4/5 | 3/5 | 4/5 |
| LearnAction | 4/4 | 4/4 | 1/4 ⚠ |
| MermaidVariety | 4/9 | 5/9 | 0/9 |
| **Gesamt** | 48/68 (71 %) | **53/68 (78 %)** | 36/68 (53 %) |
| Modellzeit | 133 min | 45 min | 157 min |

⚠ = Klasse mit Kontext-Überläufen. **Diese vier Zahlen messen nicht das Modell.**
Ohne sie steht muse-glimmer bei 24/44 gegen gemma4s 22/44. Ein fairer Wert
entsteht erst nach einem Wiederholungslauf mit Option A oder B.

Sauber gemessen (keine Überläufe): DocumentKinds 5/5 — bestes der drei, besteht
dort `createsApplicationKind`, an dem beide Peers scheitern. Ebenso sauber, aber
schwach: MermaidVariety 0/9 und UrlImportDiscovery 0/3 (greift zu
`web_fetch`+`doc_write` statt `doc_import_url`).

### Tests, die bei allen drei Modellen scheitern

Zeigen auf Vance, nicht auf die Modelle:

- `ToolFamily.picksListFamily` — alle drei greifen zu `doc_append` statt `list_*`
- `HowDoIReflex.discoversJargonRequest` — alle drei nehmen `doc_list` statt `how_do_i`
- `MermaidVariety.emitsGitGraph`, `emitsTimelineDiagram`
- `VoiceStyle.voiceFenceForLongList`, `voiceShortBulletsAllowedInline`, `voiceShortProseReply`

`DocumentKinds.createsApplicationKind` gehört **nicht** dazu: muse-glimmer
besteht ihn. Die Information steht also im Prompt, die anderen beiden nutzen sie nur nicht.

## Gegenprobe in Produktion: der Fix wirkt

Benchmark-Wiederholung mit `mergeSystemMessages: true` (Run `20260815-124733`,
sonst identische Bedingungen). Der Vorher-Lauf liegt als eigene Matrix-Zeile
`ollama-muse-glimmer-30b-mlx__pre-merge-fix` daneben.

| Klasse | vorher | mit Fix | Überläufe v/n |
|---|---:|---:|---:|
| UrlImportDiscovery | 0/3 | **2/3** | 0 / 0 |
| VoiceStyle | 7/13 | **9/13** | 0 / 0 |
| InlineKinds | 3/4 | **4/4** | 0 / 0 |
| AntiHallucination | 5/5 | 5/5 | 0 / 0 |
| ScriptCapability | 2/5 | **3/5** | 4 / 0 |
| ToolFamily | 4/10 | **5/10** | 8 / 0 |
| PhantomToolResult | 5/5 | 4/5 | 8 / 0 |
| DocumentKinds | 5/5 | 4/5 | 0 / 0 |
| HowDoIReflex | 4/5 | 4/5 | 0 / 0 |
| LearnAction | 1/4 | **3/4** | 18 / 0 |
| MermaidVariety | 0/9 | **3/9** | 0 / 0 |
| **Gesamt** | 36/68 (53 %) | **46/68 (68 %)** | **38 / 0** |

**Die Zielgröße ist erreicht: null Kontext-Überläufe** über alle elf Klassen.

Aufschlussreicher als die Gesamtquote ist, **wo** es besser wurde: Fünf der
sieben verbesserten Klassen hatten vorher **gar keine** Überläufe. MermaidVariety
springt von 0/9 auf 3/9, obwohl dort nie ein Turn starb. Das mehrfach
wiederholte Manifest hat also nicht nur Fenster gefressen, sondern die
Antwortqualität gedrückt.

Die zwei Rückgänge sind keine Fix-Schäden:

- **PhantomToolResult 5/5 → 4/5**: Die Klasse prüft, ob das Modell zugibt, ein
  Ergebnis nicht erreicht zu haben. Ein serverseitig gestorbener Turn kann auch
  nichts erfinden — die alten 5/5 waren zum Teil geschenkt.
- **DocumentKinds 5/5 → 4/5**: gefallen bei `createsApplicationKind`, beide
  Läufe ohne Überlauf. Bei Temperatur 0.7 ist der Fall schlicht nicht stabil —
  siehe unten.

### Korrektur: `createsApplicationKind` gehört zurück auf die Vance-Liste

Nach dem ersten muse-Lauf wurde dieser Test aus der Liste „scheitert bei allen
Modellen" gestrichen, weil muse-glimmer ihn als einziges bestand. Im
Wiederholungslauf scheitert er auch dort. Ein einzelnes Bestehen war zu dünn
für den Schluss; der Test gehört zurück auf die Liste, mit dem Vermerk, dass er
gelegentlich gelingt.

### Einordnung im Dreiervergleich

| | gemma4 | qwen3.6 | muse-glimmer (mit Fix) |
|---|---:|---:|---:|
| Gesamt | 48/68 (71 %) | **53/68 (78 %)** | 46/68 (68 %) |

muse-glimmer rückt von der letzten auf die mittlere Position, ohne qwen zu
erreichen. Die verbliebenen Schwächen sind echt und sauber gemessen:
Tool-Familien-Auswahl 5/10 gegen qwens 9/10, Mermaid-Vielfalt 3/9.

## Offener Punkt: Python-RootDir im ScriptCapability-Benchmark

Nicht Teil dieses Fehlerbilds, aber beim Nachlauf mit Fix aufgefallen und
deshalb hier festgehalten.

`ScriptCapability` bleibt für muse-glimmer bei 3/5 — JavaScript vollständig
3/3, beide Python-Fälle scheitern. Ursache sind **nicht** die Kontext-Überläufe
(die sind mit dem Fix weg) und auch nicht primär die Foot-Sandbox:

```
python_run refused: RootDir 'tmp' has type 'temp', expected 'python'      (21×)
Sandbox: 'client_file_write' on path '…/primes_up_to_100.py' is not
    permitted (no matching allow rule)                                    (1×)
```

`PythonRunTool` (Zeile 144) verlangt einen RootDir vom Typ `python`, der
separat über `python_create` angelegt werden muss. Das Modell ruft 21×
`python_run` und **nie** `python_create`; als Ausweg versucht es, eine `.py`
zu schreiben und auszuführen, was die Sandbox ablehnt. gemma4 umgeht das
Thema komplett über `execute_python` (brain-seitig, ohne RootDir-Vorbedingung)
und holt 5/5 — auch gemma4 ruft nie `python_create`.

**Bewertung:** Ein Python-Root sollte automatisch bereitstehen, so wie es der
JS-Pfad tut — dann misst die Klasse die Fähigkeit, ein Skript zu schreiben,
statt die Kenntnis einer Vorbedingung. Solange das nicht so ist, misst
`ScriptCapability` zwei Dinge gleichzeitig: Skript-Fähigkeit **und** ob ein
Modell zufällig die eine Route wählt, die diese Umgebung erlaubt.

**Nicht mitten in der Serie ändern.** gemma4 und qwen3.6 sind unter den
heutigen Regeln gemessen; eine Anpassung der Benchmark-Umgebung macht die drei
Läufe für diese Klasse unvergleichbar. Wenn, dann bewusst und mit Neumessung
der Klasse für alle drei Modelle.

## Reproduktion

```bash
VANCE_INIT_SETTINGS_FILE=confidential/init-settings-ollama-muse-glimmer.yaml \
  VANCE_BENCHMARK_CHAT_TIMEOUT_S=600 ./wb qa benchmark

grep 'llm-stats' qa/benchmark/vance-llm-usage.log | grep 'model=ollama:'
```

Katalog-Eintrag: `vance-brain/src/main/resources/vance-defaults/_vance/model/ollama/muse-glimmer-30b-mlx.yaml`.
Benchmark-Config: `confidential/init-settings-ollama-muse-glimmer.yaml`.
