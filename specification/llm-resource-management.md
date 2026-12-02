# Vancetope — LLM Resource Management

> Definiert wie LLM-Zugang verwaltet wird: Provider, Keys, Kontingente, Routing.
> Kernprinzip: Jeder LLM-Call läuft unter einem Account. Credentials und Kontingente können auf jeder Scope-Ebene definiert werden.
> Siehe auch: identity-credentials | [architecture-scopes-clients](architecture-scopes-clients.md) | [mcp-tool-routing](mcp-tool-routing.md)

---

## 1. Das Problem

Der Brain macht LLM-Calls. Aber:
- Verschiedene Accounts haben verschiedene Provider-Zugänge
- Verschiedene Projekte können eigene Budgets haben (z.B. Forschungs-Grant)
- Manche Accounts haben gar keinen eigenen Key (nutzen Projekt-, Team- oder Tenant-Key)
- Der Brain muss pro Call den richtigen Provider mit dem richtigen Key instanziieren
- Token-Verbrauch muss pro Account UND pro Projekt trackbar sein

---

## 2. LLM-Konfiguration auf jeder Scope-Ebene

LLM-Provider, Keys und Kontingente können auf **jeder Ebene** definiert werden:

> **Kontingente sind als Kostenbudgets umgesetzt — §5a.** Die `quota:`-Blöcke dieser frühen Skizze (Tokens, Account-/Team-Ebene) gibt es so nicht: begrenzt wird Geld, auf Tenant und Projekt, über Settings `ai.llm.budget.*`. Die YAML-Beispiele unten zeigen nur noch Provider und Preferences.

| Ebene | Beispiel | Use Case |
|-------|---------|----------|
| **Account** | Wiles persönlicher Claude-Key | Persönliche Nutzung |
| **Projekt** | Forschungsprojekt hat 5M Tokens/Monat aus Grant | Budget pro Projekt |
| **Team** | NLP-Team hat gemeinsamen Anthropic-Key | Geteilter Zugang |
| **Tenant** | Firmen-weiter Google AI Key | Default für alle |
| **Lokal** | Ollama auf dem Server | Kostenloser Fallback |

### LLM-Config am Account

```yaml
account:
  id: acc_mike
  llm_config:
    providers:
      - provider: anthropic
        model: claude-sonnet-4
        api_key_ref: cred_mike_anthropic
        priority: 1
      - provider: google
        model: gemini-2.5-pro
        api_key_ref: cred_mike_google
        priority: 2
    preferences:
      default_model: claude-sonnet-4
      planning_model: claude-sonnet-4
      execution_model: claude-sonnet-4
      light_model: gemini-2.5-flash
```

### LLM-Config am Projekt

```yaml
project:
  id: proj_transformer_review
  llm_config:
    providers:
      - provider: anthropic
        model: claude-sonnet-4
        api_key_ref: cred_proj_grant_anthropic   # Key aus dem Forschungs-Grant
        priority: 1
    preferences:
      planning_model: claude-sonnet-4
      execution_model: claude-sonnet-4
      light_model: gemini-2.5-flash               # fällt auf Account/Team/Tenant zurück
```

### LLM-Config am Team

```yaml
team:
  id: team_nlp_research
  llm_config:
    providers:
      - provider: anthropic
        api_key_ref: cred_team_anthropic           # Team-Key
```

### LLM-Config am Tenant

```yaml
tenant:
  id: tenant_acme
  llm_config:
    providers:
      - provider: google
        model: gemini-2.5-pro
        api_key_ref: cred_tenant_google            # Firmen-Key
        priority: 10
      - provider: local_ollama
        model: llama-3.3-70b
        endpoint: http://localhost:11434
        api_key: null
        priority: 99                                # letzter Fallback
```

---

## 3. Provider-Resolution Kaskade

```
Account → Projekt → Team → Tenant → Lokales LLM → Fehler
```

Wenn der Brain einen LLM-Call machen will:

```
1. Session hat Account (acc_mike) + Projekt (proj_transformer_review)

2. Welches Modell brauchen wir?
   → Zweck (planning/execution/light) → Modell bestimmen

3. Provider + Key finden (Kaskade):
   a. Account hat Provider für dieses Modell?      → nutze Account-Key
   b. Projekt hat Provider für dieses Modell?       → nutze Projekt-Key
   c. Team hat Provider für dieses Modell?          → nutze Team-Key
   d. Tenant hat Provider für dieses Modell?        → nutze Tenant-Key
   e. Lokales LLM kann dieses Modell (oder Äquivalent)? → nutze lokal
   f. Nichts? → Task failed

4. Kostenbudget prüfen (§5a) — vor jedem Versuch auf dem Draht:
   → Projekt-Budget hat noch Luft?   (Verbrauch dieses Projekts)
   → Tenant-Budget hat noch Luft?    (Verbrauch des ganzen Tenants)
   → ALLE gesetzten müssen Luft haben. Eines erschöpft = Call abgelehnt.
   → Ausgenommen: Nullsatz-/unbepreiste Modelle, _compaction, _triage.

5. Call ausführen, Kosten in den Ledger buchen (§9)
```

### Model-Alias-Resolution

Bevor die Provider-Kaskade greift, muss klar sein, *welches* konkrete Modell überhaupt gemeint ist. Recipes (siehe `recipes.md`) und Engine-Defaults referenzieren typischerweise **Aliase** statt direkter Provider-Modell-Strings — damit dieselbe Konfiguration auf jedem Tenant funktioniert, egal welche Provider-Keys er hat.

Implementiert in `AiModelResolver` (vance-brain). Format: `<prefix>:<rest>`.

```
input := <prefix>:<rest>

  prefix ist ein bekanntes Protokoll (ProviderType: gemini, anthropic, local, …)
    → DIREKT verwenden: (prefix, rest) als (provider, model)

  Setting `ai.alias.<prefix>.<rest>` gesetzt
    → REKURSIV mit dem aufgelösten Wert auflösen
       (Cycle-Detection + Tiefenlimit 8)

  prefix == "default" und kein Alias konfiguriert
    → Fallback: (ai.default.provider, ai.default.model)

  sonst
    → UnknownModelException
```

Der Resolver ist **modalitätsneutral**: er bindet Namen an Protokolle und fragt nicht, ob es einen Adapter gibt. Chat, Audio und Bild führen je eine eigene Adapter-Registry und lehnen beim Dispatch ab, was sie nicht bedienen können (`AiModelService.createChat` nennt den fehlenden Adapter). Verlangte der Resolver einen *Chat*-Adapter, wären `local:` (Offline-Whisper) und `systemone:` für jede Modalität unauflösbar — `default:stt → local:faster-whisper-small` scheiterte genau daran.

Der `default:`-Namespace hat den Sicherheitsnetz-Fallback: solange ein Tenant `ai.default.provider` + `ai.default.model` konfiguriert hat, funktionieren bundled Recipes wie `default:fast`, `default:analyze` ohne weitere Setup-Schritte.

**Beispiel-Settings für einen Tenant mit Multi-Provider-Setup:**

```yaml
acme:
  ai.default.provider:        { type: STRING, value: gemini }
  ai.default.model:           { type: STRING, value: gemini-2.5-flash }

  ai.alias.default.fast:      { type: STRING, value: gemini:gemini-2.5-flash }
  # chat = interaktive Chat-Oberflächen (Arthur/Eddie/Discuss-Recipes):
  # das höchste Turn-Volumen im System — bewusst unabhängig vom analyze-Tier
  # steuerbar. Ungesetzt = die Recipes fallen auf analyze zurück.
  ai.alias.default.chat:      { type: STRING, value: anthropic:claude-haiku-4-5 }
  ai.alias.default.analyze:   { type: STRING, value: anthropic:claude-sonnet-4-5 }
  ai.alias.default.deep:      { type: STRING, value: anthropic:claude-opus-4 }
  ai.alias.default.web:       { type: STRING, value: gemini:gemini-2.5-pro }
  ai.alias.default.code:      { type: STRING, value: anthropic:claude-sonnet-4-5 }

  # Optional: Fill-In-the-Middle-Completion für Follow-Up (Edit-Modus).
  # Ungesetzt = Chat-Pfad; gesetzt muss das Modell ein `fimTemplate`
  # haben (model-quirks.yaml / Per-Modell-YAML), sonst Fail-Closed.
  # Siehe follow-up.md §5.
  ai.alias.default.fim:       { type: STRING, value: lmstudio:qwen3-coder-30b }
```

**Wann lebt der Mechanismus relativ zur §3-Kaskade:** der Alias-Resolver läuft *vor* der Provider-Resolution. Erst wird das logische Modell-Label (z.B. `default:analyze`) zu einem konkreten `(provider, model)` aufgelöst, dann sucht §3 den passenden Key in der Account/Projekt/Team/Tenant-Cascade. Aliase und Quota-Cascade sind orthogonale Konzepte: Alias entscheidet *welches Modell*, Cascade entscheidet *wessen Key*.

**Modell-Größe als Tier-Hint:** `ai-models.yaml` deklariert zusätzlich `size: SMALL|LARGE` pro Modell. Das wird für Recipe-Prompt-Variant-Auswahl genutzt (siehe `recipes.md` §5.1). Aliase ändern die Klassifikation nicht — die Tier-Information stammt immer vom *aufgelösten* Modell.

#### Komma-Cascade über mehrere Specs

Der Input eines Modell-Specs kann eine **Liste** sein, getrennt durch Komma. Erstes Element, das *konfiguriert* ist, gewinnt. Beispiel im Recipe:

```yaml
params:
  model: default:arthur,default:chat,default:analyze
```

Liest sich als **Degradationsleiter**, erstes *konfiguriertes* Element gewinnt: „nimm das engine-spezifische `default:arthur`, falls der Tenant das definiert hat — sonst das Oberflächen-Tier `default:chat` — sonst das starke `default:analyze` — sonst (letztes Element) das Tenant-Sicherheitsnetz `ai.default.*`

**Die `chat`-Runge:** `ai.alias.default.chat` ist das kanonische Tier für **interaktive Chat-Oberflächen** — die Recipes `arthur`, `eddie` und `discuss` tragen die Leiter `default:<engine>,default:chat,default:analyze`. Grund: der Haupt-Chat ist die Oberfläche mit dem höchsten Turn-Volumen im System, und viele Turns sind Mini-Turns; welches Modell sie verdienen, ist eine andere Frage als „stärkstes Reasoning". Worker- und interne Recipes (ford, LightLlm, Judges, Trillian-Loops) bleiben auf `analyze` — das sind Work-Turns, keine Konversation. Die `analyze`-Runge **vor** dem Sicherheitsnetz hält die Migration neutral: Tenants, die `chat` nicht setzen, verhalten sich exakt wie vorher.

**Backward-Compat:** Single-Element (kein Komma) verhält sich identisch wie heute — `default:chat` ist syntaktisch eine 1-Element-Cascade.

**Resolution pro Element** (gleicher Regelsatz wie oben, aber mit anderer Miss-Semantik):

- Element ist direkter `<provider>:<model>` → gewinnt sofort.
- Element ist benannte Provider-Instance (`ai.provider.<prefix>.type` gesetzt **oder** `_vance/model/<prefix>/_provider.yaml` deklariert `wireType`) → gewinnt sofort.
- Element ist Alias und `ai.alias.<prefix>.<rest>` konfiguriert → rekursiv mit dem aufgelösten Wert (der selbst eine Cascade sein darf).
- Element ist **nicht** konfiguriert → *nicht* der `default:`-Safety-Net-Fallback wie sonst, sondern Sprung zum nächsten Cascade-Element.

**Last-resort-Fallback nur am Ende:** Das **letzte** Element der Cascade greift weiterhin auf die `default:`-Sicherheitsnetz-Regel zurück (`ai.default.provider` / `ai.default.model`). Damit landet `default:arthur,default:chat,default:analyze` im worst case (kein Alias der Leiter konfiguriert) am Tenant-Default — wirft nicht.

**Cascade auch in Alias-Werten:** Die Komma-Cascade gilt überall, wo ein Spec-String aufgelöst wird — also auch im *Target* eines Aliases. `ai.alias.default.chat = anthropic:claude-haiku-4-5,openai:gpt-4o-mini` ist gültig und wirkt als zweistufige Cascade ab dem Alias-Target. Cycle-Detection arbeitet pro Cascade-Element mit eigenem `seen`-Set; das Tiefen-Limit (`MAX_DEPTH=8`) gilt unverändert.

**Wann fällt die Cascade weiter:** Heute **ausschließlich bei fehlender Definition** (kein direkter Provider-Match, kein Instance-Type, kein Alias-Setting). **Runtime-Fehler** (Provider down, Quota erschöpft, Modell deaktiviert) brechen die Cascade *nicht* ab und schlagen wie bisher hart durch. Disable-Logik wandert später in **dieselbe** Resolver-Methode, sodass alle Cascade-Konsumenten automatisch profitieren — ohne API-Änderung.

**Abgrenzung zu `params.fallbackModels`:** `fallbackModels` (`ChatBehaviorBuilder`) ist eine **Runtime-Fallback-Chain** auf Provider-Ebene — das Primary-Modell wird tatsächlich angesprochen, nur bei Quota-/Provider-Failure schaltet die Chain weiter. Die Komma-Cascade ist eine **Setup-Time-Cascade** auf Alias-Definitions-Ebene — sie wählt *vor* dem ersten API-Call das erstbest *konfigurierte* Modell aus. Beide Mechanismen sind orthogonal und kombinierbar: ein Eintrag in `fallbackModels` darf selbst eine Komma-Cascade sein.

**Beispiel-Settings + Recipe:**

```yaml
# Tenant-Settings (acme)
ai.alias.default.arthur:  { type: STRING, value: anthropic:claude-opus-4 }
ai.alias.default.chat:    { type: STRING, value: gemini:gemini-2.5-flash }
```

```yaml
# Recipe arthur (bundled)
arthur:
  engine: arthur
  params:
    model: default:arthur,default:chat,default:analyze
```

Tenant `acme` hat `default:arthur` konfiguriert → arthur-Recipe nutzt `claude-opus-4`. Ein anderer Tenant ohne `default:arthur`, aber mit `default:chat` → `gemini-2.5-flash`; ohne beides, aber mit `default:analyze` → `claude-sonnet-4-5`; ohne alle drei → `ai.default.*`. Niemand muss leere Alias-Einträge nur für die Engine-Defaulting-Mechanik anlegen, und die Degradationsleiter entscheidet nur über *konfigurierte* Rungen — die Reihenfolge im Recipe ist die bewertete Präferenz.

**Whitespace und leere Elemente:** Whitespace um Komma-Trennzeichen wird getrimmt (`a , b` ≡ `a,b`). Leere Elemente (`a,,b`) werden übersprungen.

**Modell-Metadaten — Catalog-Storage:** Modell-Metadaten (Context-Window, Default-Max-Output, `size`, `capabilities`, `stripThinkTags`, Pricing) sind nicht in einer monolithischen Datei abgelegt, sondern leben als **eigenes Document pro Modell** unter zwei parallelen Pfaden: `_vance/model/<provider>/<slug>.yaml` (Operator-managed) und `_vance/model-auto/<provider>/<slug>.yaml` (Discovery-Service-managed). Storage, Cascade, Cache-Strategie und Discovery-Service sind in §3a beschrieben.

---

### Named Provider Instances

Der linke Teil eines Modell-Specs (`<prefix>:<model>`) ist semantisch eine **Provider-Instance**, nicht zwingend der Protokoll-Typ. Default: instance-Name == `ProviderType.wireName()` (`openai`, `anthropic`, …) — damit bleiben alle existierenden Specs und Settings unverändert gültig.

Tenants können zusätzliche **benannte Instances** definieren, um z.B. mehrere OpenAI-kompatible Endpoints (echtes OpenAI, DeepSeek-Direkt, OpenRouter, lokales vLLM) parallel zu nutzen — jede mit eigenem `apiKey` und `baseUrl`, aber demselben Wire-Protokoll:

```yaml
acme:
  # Standard-Instance "openai" → echtes OpenAI
  ai.provider.openai.apiKey:           { type: PASSWORD, value: sk-... }

  # Zusätzliche Instance "deepseek-direct" → OpenAI-Wire, aber DeepSeek-Endpoint
  ai.provider.deepseek-direct.type:    { type: STRING,   value: openai }
  ai.provider.deepseek-direct.baseUrl: { type: STRING,   value: https://api.deepseek.com/v1 }
  ai.provider.deepseek-direct.apiKey:  { type: PASSWORD, value: sk-... }

  # Alias referenziert die Instance direkt
  ai.alias.default.analyze:            { type: STRING,   value: deepseek-direct:deepseek-v4-flash }
```

**Resolution-Reihenfolge** in `AiModelResolver` (erweitert):

```
input := <prefix>:<rest>

  prefix ∈ ProviderType.wireName() (openai, anthropic, …)
    → (protocolType=prefix, instance=prefix, model=rest)

  Setting `ai.provider.<prefix>.type` gesetzt
    → instance erkannt; (protocolType=<wert>, instance=prefix, model=rest)
       Unbekannter type-wireName → UnknownModelException

  Document `_vance/model/<prefix>/_provider.yaml` deklariert `wireType`
    → instance erkannt; (protocolType=<wireType>, instance=prefix, model=rest)
       Unbekannter wireType → UnknownModelException (nennt das Document)

  Setting `ai.alias.<prefix>.<rest>` gesetzt
    → rekursiv mit aufgelöstem Wert auflösen

  prefix == "default" und kein Alias
    → Fallback (ai.default.provider, ai.default.model)

  sonst
    → UnknownModelException
```

**Was die Instance auswählt:**
- **`AiChatConfig.providerInstance`** entscheidet, unter welchem Pfad `ai.provider.<instance>.{apiKey,baseUrl}` gelesen wird.
- **`ModelCatalog`** indiziert seine YAML-Sektionen per Instance-Name. Eine benannte Instance trägt ihre eigene Metadata-Sektion:
  ```yaml
  deepseek-direct:
    deepseek-v4-flash:
      contextWindowTokens: 1048576
      size: SMALL
  ```
- **`AiChatConfig.providerType`** liefert weiterhin das Protokoll für den Adapter-Dispatch in `AiModelService` (welcher `AiModelProvider`-Bean baut den Chat).

**Was die Instance nicht ändert:** der Wire-Modellname, der an die API geht (`rest`-Teil). Wer dieselbe Modell-Bezeichnung mit unterschiedlichen Metadata-Configs nutzen will, legt zwei Instances mit demselben `type` an, die sich pro Instance unter `_vance/model/<instance>/<modelName>.yaml` unterscheiden (siehe §3a).

#### Protokoll aus dem Katalog: `_provider.yaml` → `wireType`

Das Protokoll darf statt per Setting auch vom **Provider-Sidecar** deklariert werden: `_vance/model/<instance>/_provider.yaml` mit `wireType: openai`. Beide Wege binden dieselbe Sache; das **Setting gewinnt**, wo es gesetzt ist (per-Tenant-Override), das Document ist der mitgelieferte Default.

Der Grund ist eine gemessene Fehlerform, keine Bequemlichkeit: wer ein Modell-Verzeichnis anlegt, hat damit bereits gesagt, welches Protokoll der Endpunkt spricht. Musste dieselbe Aussage ein zweites Mal als Setting stehen, war genau das der Schritt, der ausblieb — und der Fehlschlag war weder erklärend noch am richtigen Ort: die Auflösung fiel durch auf den Alias-Zweig und meldete „alias not configured", also weder den fehlenden Key noch das Verzeichnis, um das es ging.

Zwei Konsequenzen, die dazugehören:

- **Sichtbarkeit folgt dem Katalog-Snapshot.** Ein zur Laufzeit geschriebenes Sidecar wirkt erst nach dem nächsten Refresh (30 min oder `POST /brain/{tenant}/admin/ai-models/refresh`) — dieselbe Latenz wie bei einem neu angelegten Modell-Document. Ein Setting wirkt sofort.
- **Discovery liest dieselbe Reihenfolge.** `ModelDiscoveryService` leitet das Protokoll sonst aus dem Instanznamen ab; eine so deklarierte Instanz fiele durch `ProviderType.fromWireName` und würde still übersprungen. Eine Instanz, mit der der Resolver chatten kann, deren „Discover AI Models"-Knopf aber nichts tut, ist ein Zustand, den niemand von außen erklären kann.

Mitgeliefert ist genau eine Instanz dieser Bauform: **`cortecs`** (`wireType: openai`; kuratierte Modell-Documents der QA-Workhorses — umgezogen aus `model/openai/`, als die `openai`-Instanz noch auf Cortecs zeigte — der Rest des Katalogs kommt aus Discovery). Sie ist zugleich das Beispiel für „eigenes Gateway hinzufügen“: Sidecar anlegen, Credential-Form kopieren (siehe unten), fertig.

#### Credentials: ein Setting-Form pro Instanz

Zugangsdaten liegen in **einem Formular je Provider-Instanz** (`_vance/setting_forms/llm-provider-<instance>.yaml`), nicht in einem gemeinsamen LLM-Formular. Das ist keine Geschmacksfrage: `bindsTo.key` ist ein fester String, ein Formular kann also genau eine Instanz adressieren. Solange die Credentials in einem geteilten Formular standen, war eine zweite OpenAI-Wire-Instanz über die Oberfläche schlicht nicht konfigurierbar — der einzige angebotene Weg war, `ai.provider.openai.baseUrl` umzubiegen, was Key und Endpunkt der echten OpenAI-Instanz mit übernimmt.

Mitgeliefert: `anthropic`, `openai`, `openai-experimental`, `gemini`, `ollama`, `lmstudio`, `cortecs`. Keyless-Provider (Ollama, LM Studio) haben kein Key-Feld — `ProviderType.requiresApiKey()` ist dort `false`, das Feld läse niemand. Anthropic und Gemini haben kein `baseUrl`-Feld: ihre Adapter lesen eine Base-URL nur für den Modell-**Listing**-Call, nicht für Chat.

`llm-setup.yaml` behält, was tatsächlich global ist: Aliase, Default-Paar, Embeddings, Tracing.

### Scope-Pinning: `params.aiScope`

Alias, `ai.default.*`, `ai.provider.<instance>.apiKey`, `.baseUrl` und die `ModelCatalog`-Sicht sind **separate** Cascade-Lookups (`think-process → project → _tenant`). Ein Projekt, das nur einen Teil davon überschreibt, mischt damit Layer: setzt es `ai.provider.openai.baseUrl` auf einen anderen Endpoint, erbt aber den Modellnamen aus `_tenant`, geht das Tenant-Modell an den Projekt-Endpoint (Symptom: 404 „model does not exist" trotz gültiger Config auf beiden Ebenen).

Ein Recipe kann seine AI-Config deshalb per Param auf den äußersten Layer festnageln:

```yaml
params:
  aiScope: tenant     # Default: cascade
```

`tenant` heißt: **alle** genannten Lookups laufen mit `projectId=null`/`processId=null`, die Cascade kollabiert also auf `_tenant`. Modell und Endpoint kommen dadurch per Konstruktion aus derselben Ebene. Es gibt bewusst **keinen** Rückfall auf die Projekt-Ebene, wenn der Tenant nichts konfiguriert hat — „mal Tenant, mal Projekt, je nachdem welcher Key gesetzt ist" wäre genau die Nicht-Determiniertheit, die das Pinning beseitigt. Der pinned Engine schlägt dann fehl (für Best-Effort-Services heißt das: keine Ausführung).

**Kriterium für das Pinning** ist nicht „Service-Engine", sondern *ist der Output Control-Data für andere*: [Agrajag](agrajag-engine.md) markiert Tools UNAVAILABLE und setzt Cooldowns, die fremde Prozesse ausbremsen — diese Entscheidung darf nicht am Experimentiermodell eines Projekts hängen. User-facing Helfer (`how_do_i`, `follow-up`) bleiben absichtlich auf `cascade` und folgen dem Projektmodell. Der Prozess selbst bleibt in seinem Projekt; gepinnt wird ausschließlich die AI-Config (`AiConfigScope`, gelesen in `ChatBehaviorBuilder`/`EngineChatFactory`).

### Model-Picker: Modell und Reasoning im laufenden Chat wählen

Der User wechselt im laufenden Chat Modell und Reasoning-Level — Web-UI über einen Dialog an der Prompt-Eingabe, foot über `/model`, `/models [filter]` und `/ui-models`. Wählbar ist, was **drei** Bedingungen zugleich erfüllt (`ChatModelService`, die eine Stelle für „wählbar"):

1. Chat-Modell in der `ModelCatalog`-Sicht des Projekts,
2. Provider-Instanz dort konfiguriert — API-Key in der Cascade, bei key-losen Protokollen (Ollama, LM Studio) eine ausdrückliche `ai.provider.<instance>.baseUrl`, sonst sähe eine key-lose Instanz immer verfügbar aus,
3. Treffer im Setting **`chat.allowed-models`** (Komma-Muster mit `*`, wie `wowbagger.allowed-models`/`trillian.allowed-models`, Matcher `ModelAllowlist`).

`chat.allowed-models` ist **relaxt** wie bei Trillian: auf keiner Ebene gesetzt heißt `*`. Gelesen über **Projekt → `_tenant`, ohne** den Think-Process-Layer — ein prozess-skopierter `setting_set` darf seine eigene Schranke nicht weiten. Ein leerer Wert auf einer Ebene wird übersprungen; eine Tenant-Einschränkung für ein Projekt aufzuheben braucht dort ausdrücklich `*`. Die Allowlist beschränkt **nur die Wahl des Users** — ein Recipe, das ein Modell außerhalb vorgibt, läuft weiter. Formular: `agent-model-allowlists` (Feld „Chat").

Die Liste kommt über `GET /brain/{tenant}/projects/{project}/chat-models` (`ChatModelListDto`: Modelle mit Größe, Kontextfenster, Reasoning-Fähigkeit, Katalog-Preis input/output pro 1M Tokens; dazu das `//thinking`-Vokabular), Recht `READ` auf das Projekt. Die Liste ist Komfort, **nicht** Durchsetzung: gesetzt wird über das Engine-Command `//model` ([engine-commands](engine-commands.md) §9), das dieselben drei Bedingungen erneut prüft.

**Reichweite und Lebensdauer.** Der Override lebt im Prozess-Dokument (`engineParamOverrides.model`) und endet mit dem Prozess. Neue Sessions starten wieder mit dem Recipe-Modell — es gibt keine gemerkte Vorgabe pro User. Gespawnte Worker erben den Override **nicht**: wer wegen einer Fähigkeit wechselt („XY kann Japanisch besser"), meint den Gesprächspartner, nicht den Coding-Worker mit bewusst kleinem Recipe-Modell. Ein Ausfall („XY ist kaputt") ist eine andere Frage — „statt XY nimm ZZ", eine Ersetzung für alle, die XY nutzen, kein Override eines Prozesses — und gehört nicht in diesen Mechanismus. Während der Override gesetzt ist, verfallen die `fallbackModels` des Recipes. Ein `aiScope: tenant`-Prozess validiert und löst in der Tenant-Sicht auf, die Allowlist bleibt projektbezogen.

---

## 3a. Model Catalog Storage — Per-Modell-Documents

Modell-Metadaten werden **nicht** in einer monolithischen `ai-models.yaml` gehalten. Jedes Modell ist ein eigenes Document — getrennt in zwei Pfad-Prefixe pro Scope: `_vance/model/**` (Operator-managed, "manual") und `_vance/model-auto/**` (`ModelDiscoveryService`-managed, "auto"). Das macht Single-Modell-Overrides trivial, vermeidet Merge-Konflikte in einer Sammeldatei und macht den Discovery-Service (§3a.6) sicher gegen Operator-Edits. Die ausgelieferte (Bundled-)Schicht dieses Katalogs kann ein Cloud-Betreiber zentral durch einen Datenbank-Stand ersetzen; Tenant- und Projekt-Documents liegen unverändert darüber.

### 3a.1 Pfad-Konvention

Der Katalog kennt **zwei parallele Pfad-Prefixe** pro Scope — bewusst durch Pfad und nicht durch Flag getrennt, damit Auto-Writes nie Manual-Daten überschreiben können und umgekehrt:

```
_vance/model/<providerInstance>/<filenameSlug>.yaml          ← MANUAL  (Operator/Maintainer)
_vance/model-auto/<providerInstance>/<filenameSlug>.yaml     ← AUTO    (Discovery-Job, §3a.6)
_vance/model/<providerInstance>/<sub>/<filenameSlug>.yaml    ← geschachtelt für '/' im Wire-Modellnamen
```

| Pfad-Prefix | Owner | Provenienz | Wer schreibt |
|---|---|---|---|
| `_vance/model/**` | Operator / Maintainer | Hand-gepflegt; trägt Pricing, Capabilities, Custom-Overrides | UI/Setting-Forms, Eddie via `manual_read('ai-model-catalog')`, direkte Doc-Edits |
| `_vance/model-auto/**` | Automation | Provider-Listing-Output; nur was die Vendor-API liefert | `ModelDiscoveryService` (§3a.6); **niemals Hand** |

Beide Pfade leben in jedem Scope (Project, `_tenant`, `_vance`). Innerhalb eines Scopes wird **manual nach auto angewendet** — manual gewinnt also feld-weise (siehe §3a.4). Discovery darf in seiner eigenen Subbaum-Hälfte frei überschreiben.

**Naming-Konvention** (gilt für beide Prefixe identisch):

- **`providerInstance`** — Instance-Name aus §3 (Default: `ProviderType.wireName()` wie `anthropic`, `openai`, `gemini`, `ollama`, `lmstudio`, `ollama-cloud`; oder benannt wie `deepseek-direct`). Verzeichnisname muss `[a-z0-9._-]+` matchen.
- **`filenameSlug`** — Dateiname ohne `.yaml`. Muss `[A-Za-z0-9._-]+` matchen. Unterverzeichnisse unter dem Provider-Dir tragen den `/`-Anteil eines Wire-Modellnamens (siehe nächster Punkt).
- **Wire-Modellname** (was an die Provider-API geht):
  - Default: relativer Pfad unter dem Provider-Verzeichnis, ohne `.yaml`-Endung. Beispiel: `_vance/model/lmstudio/mlx-community/Qwen3.6-35B-A3B-4bit.yaml` → Wire-Name `mlx-community/Qwen3.6-35B-A3B-4bit`.
  - Override per YAML-Feld `wireName: ...` — für Modellnamen mit `:` (Ollama-Tags wie `qwen3:30b`) oder anderen filename-unsicheren Zeichen. Beispiel: `_vance/model/ollama/qwen3-30b.yaml` mit `wireName: "qwen3:30b"`.
- **Provider-Sidecar für Endpunkt-Fakten, nicht für Credentials.** Pro Verzeichnis darf ein `_provider.yaml` liegen. Es trägt, was für **alle** Modelle hinter demselben Endpunkt gilt und nicht pro Modell wiederholt gehört: `wireType` (das Protokoll — bindend, siehe §3 „Protokoll aus dem Katalog"), `maxTools` (die Tool-Array-Grenze des Endpunkts) und Anzeige-Metadaten (`displayName`, `authType`). **Credentials bleiben Settings** (`ai.provider.<instance>.{apiKey,baseUrl}`) — ein Secret in einem Katalog-Document wäre in jedem Kit-Export und jedem `doc_read` mit dabei.
- **Kinds:** Der MANUAL-Baum trägt die Kinds `vance-model` (Modell-Dokument) und `vance-model-provider` (`_provider.yaml`-Sidecar) — der Ordner ist der Marker (`ModelDocKindHandler.detectsPath`, derselbe Pfad-Claim-Kontrakt wie die Source-Config-Kinds; `_vance/model-auto/` bleibt ausdrücklich draußen). Die Validierung ist bewusst leicht: Partielle Dokumente sind legal (Deep-Merge), Findings melden nur, was der Katalog sonst still defaulten würde (Typfehler), plus `wireType` als harten Fehler im Sidecar. **Verwaltet** wird der MANUAL-Baum als Bereich „KI-Modelle“ auf der Settings-Page ([settings-panel.md](settings-panel.md) §3) — Inventar ist pfad-basiert wie der Katalog selbst, Create kennt beide Formen (`provider` → Sidecar, `provider/modell` → Modell-Dokument mit Wire-Name-Encodierung).
- Validierung passiert beim Catalog-Build. Ungültige Provider-Namen oder Datei-Slugs → Skip + WARN-Log, sodass ein einzelner Tippfehler nicht den ganzen Katalog blockiert.

### 3a.2 Modell-Document — YAML-Schema

Identisches Schema für MANUAL und AUTO Pfad — was sich unterscheidet ist nur, *welche* Felder typischerweise gesetzt werden.

```yaml
# _vance/model/anthropic/claude-sonnet-4-6.yaml         (Beispiel manual)
wireName: "claude-sonnet-4-6"    # nur wenn vom Pfad abweichend (z.B. Ollama-Tags)
contextWindowTokens: 200000
defaultMaxOutputTokens: 8192
size: LARGE                      # SMALL | LARGE — Recipe-Tier-Hint
kind: chat                       # chat | image (default chat)
capabilities:                    # Liste, wird als Ganzes ersetzt
  - vision
  - pdf
  - thinking
stripThinkTags: false            # default false — siehe §4.1
messageParser: null              # optional — Name eines registrierten MessageParser-Beans
                                 # (gemma4, deepseek-v4, …). Fällt auf model-quirks.yaml
                                 # Pattern-Match zurück, siehe §4.1.1.
outputTokenParam: max_tokens     # optional — OpenAI-Wire-Feld für das Output-Cap
                                 # (max_tokens | max_completion_tokens), siehe §4.1.2
fimTemplate: null               # optional — Fill-In-the-Middle-Prompt-Shape eines
                                 # Completion-trainierten Modells, z.B.
                                 # "<fim_prefix>{prefix}<fim_suffix>{suffix}<fim_middle>".
                                 # Familien-spezifisch (Qwen/StarCoder, DeepSeek, Codestral
                                 # unterscheiden sich); fällt auf model-quirks.yaml
                                 # Pattern-Match zurück. Konsument: FimCompletionService
                                 # (follow-up §5), Gate: ai.alias.default.fim
pricing:                         # Operator-Wert — gewinnt per Feld; discovery schreibt nur auto:true-Dateien
  currency: USD
  inputPerMTok: 3.00
  outputPerMTok: 15.00
  cacheReadPerMTok: 0.30
  cacheWritePerMTok: 3.75
discoveredBy: manual             # "manual" im manual-Pfad, "discovery-job" im auto-Pfad
discoveredAt: "2026-06-27T10:00:00Z"
```

**Felder typischerweise pro Layer:**

| Feld | Bundled (manual) | _tenant manual | _tenant auto | project manual | project auto |
|---|---|---|---|---|---|
| `contextWindowTokens` | ja | bei Override | bei Override (Gemini liefert es) | bei Override | bei Override |
| `pricing` | ja (Vendor-Standard) | ja (Enterprise-Deals) | **nie** | ja | **nie** |
| `capabilities` | ja | bei Override | **nie** (API-Listing kennt das nicht) | bei Override | **nie** |
| `kind` | ja | bei Override | wenn Listing es liefert | bei Override | wenn Listing es liefert |
| `stripThinkTags` | ja (Reasoning-Modelle) | bei Override | **nie** | bei Override | **nie** |
| `messageParser` | selten (nur wenn Pattern in `model-quirks.yaml` nicht reicht) | bei Override | **nie** | bei Override | **nie** |
| `fimTemplate` | selten (nur wenn Pattern in `model-quirks.yaml` nicht reicht) | bei Override | **nie** | bei Override | **nie** |
| `timeoutSeconds` | ja (bei langsamen Modellen) | bei Override | **nie** | bei Override | **nie** |

**Pflichtfelder**: `contextWindowTokens`, `size` (effektiv per Cascade-Resolve — ein Auto-Doc allein muss sie nicht haben, solange Bundled/Manual sie liefert). Alles andere optional. `pricing` null bedeutet „unpriced" für Cost-Tracking: der Call landet **trotzdem** im Ledger (Tokens, Calls, Modell, Caller), nur die Kosten-Spalten bleiben 0 und `currency` null. Ein unpreisiges Modell darf in der Usage-Statistik nie aussehen wie ein nie benutztes.

`timeoutSeconds` (Default 60) ist die Call-Budget-Achse pro Modell — sie muss den **Thinking-Pass** decken, nicht nur die sichtbare Antwort. Ein Modell, dessen schwere Turns (Synthese, langes Fazit) über 60 s laufen, muss den Wert in seiner Spec tragen: beobachtet 2026-09-28 lief eine Zaphod-Synthese in 55,6 s und wurde viermal bei exakt 60 s getimeoutet, bevor der fünfte Versuch unter dem Limit durchkam (die deepseek-v4-Familie trägt seitdem `timeoutSeconds: 180`). Wer ein neues träges Modell aufnimmt, setzt den Wert beim Aufnehmen — nicht erst beim ersten Timeout.

Fehlendes `pricing` heißt **„Preis unbekannt", nicht „kostenlos"** — der Tages-Bucket zählt solche Calls in `unpricedCalls` und der Report weist seine Abdeckung aus, statt eine Null still in die Summe zu addieren. Damit das eindeutig bleibt, tragen lokal laufende Modelle (ollama/lmstudio) einen **expliziten Nullsatz** (`inputPerMTok: 0.0`) statt gar keinen Block.

**`defaultMaxOutputTokens` bei Reasoning-Modellen.** Auf der OpenAI-Wire zählen `reasoning_content`-Tokens **gegen** `max_tokens`. Ein Cap, das nur für die sichtbare Antwort bemessen ist, wird deshalb vom Thinking-Pass aufgefressen: der Provider antwortet mit HTTP 200, `finish_reason: "length"` und **komplett leerem** Content — kein Text, kein Tool-Call. Für jedes reasoning-fähige Modell muss das Cap also Thinking **plus** Antwort abdecken (Bundled-Wert für GLM-/DeepSeek-Familien: 32768). Die Resilienz-Schicht behandelt genau diese Kombination (leer + `finish=LENGTH`) als **nicht retry-fähig** — ein identischer Re-Request läuft in dieselbe Wand — und reicht den `finishReason` an die Engine durch, damit die User-Meldung „Output-Limit erreicht" statt „transienter Provider-Glitch" sagt (siehe §8).

**Provider-Document — `_provider.yaml`.** Pro Provider-Verzeichnis optional, ein Dokument neben den Modell-Dateien, nach denselben Cascade-Regeln gemergt:

```yaml
displayName: Cortecs (OpenAI-wire gateway)
wireType: openai        # Protokoll der Instanz — siehe §3
authType: api-key
maxTools: 128           # Grenze des Endpunkts, nicht des Modells
tlsInsecure: true       # optional: Endpunkt hinter interner CA — Trust-all-TLS für Chat + Listing
```

**`tlsInsecure` — Entschärfung für Endpunkte hinter einer internen CA.**
Ein Gateway mit Zertifikat auf einer Firmen-Root-CA scheitert an jedem Chat-
und Listing-Call mit `PKIX path building failed` — der JVM-Truststore kennt
die CA nicht. Das operator-seitige Fix ist der CA-Import in den JVM-
Truststore (global, restart-gebunden); das per-Instance-Fix ist
`tlsInsecure: true` im Sidecar: Chat-Calls (`AiChatConfig.insecureTls`, über
den Resolver aus demselben Sidecar-Lookup wie `wireType`) und Discovery-
Listing (`ProviderListingRequest.insecureTls`) dieser Instanz laufen dann über
einen Trust-all-`SSLContext` (`TlsInsecure`). Fail-closed: fehlt das Feld oder
ist es kein explizites `true`, bleibt Validierung an. Bewusst ein Opt-in pro
Instanz mit ADMIN-Schreibgate auf das `_vance/`-Dokument — Zertifikats-
Prüfung (inkl. Hostname und Chain) wird für genau eine benannte Endpunkt-
Familie abgeschaltet; Embedding-Endpoints sind nicht abgedeckt.

Die Trennlinie zu den Settings ist **nicht** „Metadaten hier, Config dort", sondern **wer die Aussage besitzt**: `wireType`/`maxTools` sind Eigenschaften des Endpunkts, die für jeden Tenant gleich sind und darum mitgeliefert werden können; `apiKey`/`baseUrl` gehören dem Tenant und bleiben Settings. Deshalb überschreibt das `type`-Setting den `wireType` des Documents — ein Tenant darf eine mitgelieferte Zuordnung umbiegen, nur eben nicht umgekehrt.

### 3a.3 Override-Cascade

`ModelCatalog` mergt **sieben Layer** pro `(providerInstance, modelName)` — drei Scope-Ebenen × {auto, manual} plus Bundled als Boden. Innen gewinnt, manual gewinnt innerhalb eines Scopes über auto:

```
project-manual  ← innermost, beats everything
project-auto
_tenant-manual
_tenant-auto
_vance-manual   (system tenant, global Maintainer-Layer)
_vance-auto     (typischerweise leer — Discovery läuft per-Tenant)
bundled         ← outermost (classpath)
```

Pseudo-Code der Anwendungs-Reihenfolge (outer → inner; jedes Layer überschreibt Felder, die es setzt):

```
apply bundled
apply (_vance, _tenant) auto      then manual
if tenant given:
  apply (tenant, _tenant) auto    then manual
  if project != _tenant:
    apply (tenant, project) auto  then manual
```

- **Merge ist deep, per Feld.** Ein Override liefert nur die Felder, die er ändert; nicht-gesetzte Felder erben.
- **Listen werden als Ganzes ersetzt** (insb. `capabilities`, `supportedAspectRatios`) — damit Owner einzelne Werte sowohl hinzufügen als auch entfernen können. Konkatenations-Semantik wäre mehrdeutig.
- **Manual über Auto pro Scope.** Innerhalb eines `(tenant, project)`-Scopes wird der manual-Layer *nach* dem auto-Layer angewendet — manuelle Hand-Edits gewinnen also feld-weise gegen frische Discovery-Daten am selben Scope. Discovery darf in seinem Subbaum (`_vance/model-auto/**`) frei überschreiben, ohne dass manuelle Overrides verloren gehen.
- **Inner-Scope-Auto schlägt Outer-Scope-Manual.** Beispiel: `(tenant, project)` auto setzt `contextWindowTokens = 50000`; `(tenant, _tenant)` manual hat `100000`. Lookup an `(tenant, project)` liefert `50000` — Project ist innerer Scope. Das ist gewollt: Project-spezifische Realität schlägt Tenant-Default, egal von wem geschrieben.
- **Bundled-Layer** liegt unter `vance-brain/src/main/resources/vance-defaults/_vance/model/<providerInstance>/<filenameSlug>.yaml` (Pfad-Spiegel im Classpath, gleiche Konvention wie `DocumentService.RESOURCE_PREFIX = "vance-defaults/"`). Es gibt **keinen** Bundled-Layer für `model-auto/**` — Bundled ist immer manual-shaped. Bei einer neuen Brain-Version werden Bundled-Updates **nicht** automatisch in Tenant-Docs gespiegelt.

Engines geben `tenantId`/`projectId` vom Process automatisch über `AiChatOptions` an die Per-Call-Provider weiter, sodass auch deren Capability-Lookups (Vision/PDF-Packaging) die scope-spezifische Sicht sehen.

**Einsicht: Insights-Tab „Models".** Weil Katalog, Aliase und Credentials pro Projekt verschieden sein können, zeigt die Web-UI unter Insights → Models die Sicht des in der Sidebar gewählten Projekts — **ungefiltert**, alle Modalitäten (chat, image, tts, stt, music, au, decision). Wo der Model-Picker nur Wählbares listet, sagt dieser Tab, *warum* etwas fehlt: pro Chat-Modell die Urteile „Provider-Instanz konfiguriert" und „von `chat.allowed-models` erlaubt" — dieselben Prüfungen wie `ChatModelService`, keine zweite Implementierung. Dazu das aufgelöste Default-Modell, die effektive Chat-Allowlist und jedes in der Cascade sichtbare `ai.alias.*` mit Herkunft (Projekt/Tenant), Auflösungskette (`AiModelResolver.resolveTraced`) und Ziel — oder dem Fehler, an dem die Auflösung scheitert. Ein Klick auf ein Modell zeigt jedes Feld des gemergten Dokuments und des `_provider.yaml` mit dem Layer, aus dem es kommt (die sieben Layer oben, `ModelCatalogLayer`); der Katalog rechnet das aus denselben Layern nach, aus denen er die Sicht baut. Weil der Merge auf oberster Feldebene ersetzt, kommt ein verschachtelter Wert (`pricing`) immer ganz aus einem Layer.

REST: `GET /brain/{tenant}/admin/projects/{project}/insights/models` (`ModelInsightsDto`) und `…/insights/models/detail?spec=<instance>:<model>` (`ModelDetailInsightsDto`; Query-Parameter, weil Modellnamen `/` und `:` enthalten). Recht wie die übrigen Projekt-Tabs von Insights: `READ` auf das Projekt. Lesend, nichts zu konfigurieren — Änderungen laufen über die Modell-Documents und die Settings.

### 3a.4 Cache — Atomic-Swap-Refresh

`ModelCatalog` hält Bundled + Per-Scope-Layer (manual und auto getrennt) im Speicher als immutable `Snapshot`. Lookup ist O(1) und im Hot-Path jedes LLM-Calls; eine memoisierte Merged-View pro `(tenantId, projectId)` wird lazy beim ersten Zugriff gebaut und im Snapshot gecached.

**Initial-Load** beim Boot:
1. Classpath-Scan über `vance-defaults/_vance/model/**/*.yaml` → Bundled-Layer (manual-shaped).
2. `findAllByPathPrefix("_vance/model/")` → eine Map `(tenantId, projectId) → Manual-Layer`.
3. `findAllByPathPrefix("_vance/model-auto/")` → eine Map `(tenantId, projectId) → Auto-Layer`.
4. Vollständigen neuen `Snapshot` in einer lokalen Variable aufbauen, dann mit **einem atomaren Volatile-Write** dem aktiven Cache-Pointer zuweisen.

**Refresh (alle 30 Minuten, scheduled):** identischer Loader — neuer Snapshot vollständig aufgebaut, dann atomic swap. **Keine partiellen Updates am laufenden Cache**, damit Reader nie eine inkonsistente Zwischenstufe sehen.

**Refresh on Demand:**
- REST: `POST /brain/{tenant}/admin/ai-models/refresh` (Admin-Recht via `RequestAuthority.enforce(Tenant, ADMIN)`). Body leer. Response: `{ refreshedAt, bundledModelsLoaded, bundledProvidersLoaded, overrideScopes, durationMs }`. Synchron — Antwort kommt erst nach Swap.
- UI: Button im Profile-Editor (`Aktionen`-Abschnitt) ruft denselben Endpoint und zeigt die Counter als Toast.

**Bewusst keine `DocumentChangedEvent`-Invalidierung.** Catalog-Inhalte ändern sich selten (Modelle pro Tenant in der Größenordnung Dutzende, Update-Frequenz Tage bis Wochen). Eine 30-Min-Sliding-Frische plus expliziter Trigger ist genug — und vermeidet einen Listener-Pfad, der bei jedem Settings/Wizard-Write reagieren müsste.

**Lokalität:** Der Brain hält seinen Cache im Speicher. Refresh ist bewusst nicht verteilt koordiniert, da es nur einen Serverprozess gibt.

### 3a.5 Bootstrap & Migration

**First-Boot-Bootstrap:** Ein `ModelCatalogBootstrapper` läuft beim Brain-Start einmal. Wenn der `_vance`-Tenant **keine** Dokumente unter `_vance/model/**` enthält, kopiert er alle Bundled-Files dorthin. Damit ist der initiale Tenant produktiv ohne dass jemand vorher per Hand YAML schreiben muss. Spätere Brain-Versionen führen den Bootstrap erneut aus, fügen aber **nur fehlende** Modelle hinzu — bestehende Tenant-Edits werden nicht überschrieben. **`_vance/model-auto/`** wird vom Bootstrapper nie befüllt — das ist Discovery-Domäne.

**Kein Migrations-Pfad von alter monolithischer `ai-models.yaml`.** Das alte Format wird mit dieser Spec ersetzt — Brain liest weder `_vance/ai-models.yaml`, `_tenant/ai-models.yaml` noch Project-`ai-models.yaml`. Vorhandene Bundled-`ai-models.yaml` wurde beim Build in die neue Verzeichnis-Struktur überführt (einmaliger Code-Change, kein Runtime-Fallback).

### 3a.6 Discovery-Service

`ModelDiscoveryService` befüllt den Auto-Layer (`_vance/model-auto/**`) deterministisch aus den Vendor-Listing-APIs. Operator-Edits unter `_vance/model/**` werden nie angefasst — die beiden Layer sind physisch durch den Pfad-Prefix getrennt.

**Trigger:**
- REST `POST /brain/{tenant}/admin/ai-models/discover` (Admin-Recht). Synchron, gibt Counter zurück.
- UI: Button "Discover AI Models" im Profile-Editor neben "Refresh".
- (Optional) UrsaScheduler-Recipe für gescheduled Runs (Default off).

**Scope-Symmetrie:** Discovery liest Provider-Credentials non-cascaded pro `(tenant, project)` und schreibt die Auto-Docs in *denselben* Scope. Heißt: Settings in Projekt `_tenant` produzieren Auto-Docs in Projekt `_tenant`; Settings in Projekt `acme-research` produzieren Auto-Docs in Projekt `acme-research`. Kein Cross-Scope-Bleeding.

**Pro Scope:**
1. `SettingService.findAll(tenant, "project", projectId)` liefert alle Settings im Scope. Schlüssel `ai.provider.<instance>.{type,apiKey,baseUrl}` werden pro `<instance>` gruppiert.
2. Protokoll-Typ bestimmen — **dieselbe Reihenfolge wie im Resolver**: `ai.provider.<instance>.type`, sonst `wireType` aus `_vance/model/<instance>/_provider.yaml`, sonst `instance == ProviderType.wireName()`. Unbekannter Typ → skip + WARN. Die Reihenfolge muss mit §3 übereinstimmen: eine Instanz, mit der der Resolver chattet, die Discovery aber überspringt, hat einen Knopf, der ohne Fehlermeldung nichts tut.
3. API-Key dekrypten via `SettingService.getDecryptedPassword(...)`. Bei Providern mit `requiresApiKey()` und leerem Key → skip + DEBUG.
4. `AiModelService.findProvider(type).listAvailableModels(ProviderListingRequest)` aufrufen. Jeder Provider-Bean implementiert dieselbe SPI; intern wird die jeweilige Listing-API gecallt:

   | Provider | Endpoint | Datenfelder |
   |---|---|---|
   | Anthropic | `GET /v1/models` (`x-api-key`) | id only |
   | OpenAI / OpenAI-wire Gateways | `GET /v1/models` (`Bearer`) | id only |
   | Gemini | `GET /v1beta/models?key=...` | id + `inputTokenLimit` |
   | Ollama | `GET /api/tags` (no auth) | id (mit `:`-Tag-Konvention) |
   | OllamaCloud | `GET /api/tags` (`Bearer`) | id (mit `:`-Tag) |
   | LM Studio | `GET /v1/models` (kein Auth nötig) | id only |

5. Pro gefundenem Modell zwei Dokumente schreiben. **a) Auto-Doc** nach `_vance/model-auto/<instance>/<slug>.yaml` (Slug-Encoding: `:` → `-` plus `wireName:`-Feld; `/` → genestete Subverzeichnisse): `wireName` (wenn nötig) plus die Limit-<em>Beobachtungen</em> (`contextWindowTokens`, `maxOutputTokens`, `ownedBy`, jeweils nur wenn vorhanden) sowie `discoveredBy: discovery-job`, `discoveredAt: <ISO-8601>`. Klassifikationen (`kind`, capabilities) und **Pricing** stehen nie im Auto-Doc — der Auto-Layer outrankt bundled pro Feld und wird bei jedem Lauf komplett überschrieben (s.u.). OpenAI-eigen liefert nur `id`/`owned_by`; der Parser normalisiert die Limit-Dialekte: `context_window`/`context_length`/`context_size`/`max_context_length`/`max_input`/`max_input_tokens`/`max_tokens` → `contextWindowTokens`; `max_output`/`max_output_tokens`/`max_completion_tokens` → `maxOutputTokens`. **b) Preis-Doc** (Pricing-Absatz s.u.): meldet der Endpoint Preise (cortecs EUR/MTok, OpenRouter per-Token-USD → konvertiert), landen sie im manual-Layer als `auto: true`-Datei.

**Failure-Isolation:** Pro-Instance-`try/catch` — eine 401 oder ein hängender Provider blockiert nicht die anderen. Fehlgeschlagene Instances landen in `DiscoveryResult.skippedInstances` mit der Fehlermeldung und werden vom UI als WARN-Liste angezeigt; das ganze Pass-Resultat ist trotzdem `200 OK`.

**Pricing — automatisiert im manual-Layer über `auto: true`, niemals im Auto-Doc.** Meldet der Listing-Endpoint selbst Preise (cortecs EUR/MTok, OpenRouter per-Token-USD → konvertiert), verwertet Discovery sie — aber an der Stelle, wo Preise hingehören: dem **manual-Layer** (`_vance/model/<instance>/<slug>.yaml`), als maschinen-eigene Datei mit `auto: true`-Marker. Der Vertrag (Ownership am Marker, Bistromath-Muster):

- **Keine Datei da** → Discovery legt sie an: `auto: true` + `wireName` (falls nötig) + `pricing:`-Block. Keine Hand-Arbeit.
- **Datei mit Marker** → weiter maschinen-eigen: jeder Discovery-Lauf aktualisiert die Preise (Preise ändern sich — niemand will sie neu eintippen).
- **Datei ohne Marker** → operator-eigen: Discovery fasst sie nie wieder an, was drinsteht, gewinnt über die Cascade.
- Operator übernimmt eine maschinelle Datei, indem er den Marker entfernt (und korrigiert dann beliebig); zurück an die Automation durch Neu-Anlegen des Markers.

Warum dieser Umweg statt Preise direkt ins Auto-Doc (§3a.6 Schritt 5a): der Auto-Layer outrankt bundled pro Feld und wird pro Lauf komplett überschrieben — ein Gateway-Preis als Auto-Wert würde kuratierte Bundled-Preise shadowen (inkl. Währungsmix Bundled-USD vs. Gateway-EUR im Usage-Report), sobald Instance-Namen zusammenfallen (historisches Beispiel: cortecs lief über die Instance `openai`, bevor es eine eigene Instanz bekam). Der manual-Layer ist dagegen die richtige Stelle: er ist die Preis-Heimat, und die Marker-Regel garantiert, dass eine bestehende Operator-/Bundled-Angabe nicht verdrängt wird — es wird nur eine *fehlende* Datei ergänzt bzw. eine maschinen-eigene aktualisiert. Was nach wie vor nicht passiert: Preise aus anderen Quellen herleiten (LightLlm/Web-Search gegen Preisseiten — Halluzinations-Risiko, v1 bewusst nicht enthalten). Modelle, deren Endpoint keine Preise meldet, bleiben unpriced, bis ein Operator ein Manual-Doc schreibt (siehe Eddie-Manual `manuals/ai-model-catalog` für den Workflow).

**`kind` — ebenfalls bewusst nicht auto-discovered.** Discovery schreibt ausschließlich **Beobachtungen** (Wire-Name, Limits, Owned-By), niemals **Klassifikationen** (`kind`, `capabilities`) — und niemals Preise (s.o.). Grund ist die Cascade-Richtung: der Auto-Layer liegt *über* dem Bundled-Layer, ein behauptetes `kind: chat` überschreibt also ein korrektes gebundeltes `kind: image`. Konkret: Gemini listet `gemini-2.5-flash-image` mit `generateContent` — es passt jeden „chat-capable"-Filter, ist aber ein Bildmodell. Vor diesem Fix hat ein Discovery-Run es zum Chat-Modell umdeklariert, wodurch es aus `listAllImages` und damit aus den Fenchurch-Alias-Pickern verschwand, während `ai.alias.default.image` weiter darauf zeigte → `invalid_choice` beim Speichern des LLM-Formulars. Provider melden `kind` deshalb gar nicht mehr (`DiscoveredModelInfo` hat kein solches Feld).

**Idempotenz:** Auto-Docs sind immer überschreibbar; jeder Discovery-Run schreibt sie neu. Operator-Edits leben im disjunkten `_vance/model/**`-Pfad und sind dadurch automatisch sicher — kein `discoveredBy`-Check nötig.

**Refresh nach Job-Ende:** `ModelCatalog.refresh()` wird intern direkt aufgerufen, sodass die neuen Auto-Docs ohne zweiten REST-Call sichtbar werden.

**Scheduled Discovery (`ModelDiscoveryTick`) — opt-in, default aus:** Ein Spring-Tick kann Discovery regelmäßig für alle Tenants laufen lassen, **2 Minuten nach Boot und dann alle 6 Stunden** (`vance.ai-models.discovery.interval` / `vance.ai-models.discovery.initial-delay`, ISO-8601-Durations). Aktiviert per `vance.ai-models.discovery.enabled: true` — **Default false**: ein lokaler Dev-Brain soll nicht alle paar Stunden Listing-Calls gegen jeden konfigurierten Endpoint machen; Produktion setzt den Flag. Failure-Isolation pro Tenant wie im Service selbst (ein toter Endpoint stoppt die anderen Tenants nicht). Wenn aktiv, erscheinen neue Modelle automatisch und die `auto: true`-Preise bleiben ohne menschliches Zutun aktuell; die manuellen Trigger bleiben der *Sofort*-Weg.

---

### Kontingent-Prüfung: alle Ebenen gleichzeitig

Ein Call belastet **jede Ebene**, auf der ein Budget gesetzt ist (Tenant, Projekt, User), und muss an jeder vorbei. Jede Ebene misst dabei ihren **eigenen** Verbrauch (Details §5a). Wenn ein Call in Projekt `research` läuft:

```
Projekt research:  monthly  31.20 / 50.00 USD   ✓
Tenant:            daily     4.10 /  5.00 USD   ✓
→ Call erlaubt
```

Ist eine Ebene erschöpft, hilft die andere nicht:
```
Projekt research:  monthly  31.20 / 50.00 USD   ✓
Tenant:            daily     5.02 /  5.00 USD   ✗
→ abgelehnt: "Tenant LLM budget exhausted: 5.02 of 5.00 USD today. …"
```

---

## 4. Pro Call ein neues LLM-Objekt

Der Brain hält **keinen globalen ChatClient**. Für jeden LLM-Call wird ein frischer Client mit den richtigen Credentials erstellt:

```java
public class LlmFactory {

    public ChatClient createForSession(Session session, String purpose) {
        Account account = session.getAccount();
        Project project = session.getProject();
        
        // Modell basierend auf Zweck — Preferences Kaskade
        String model = resolveModel(purpose, account, project);
        
        // Provider und Key finden — Kaskade
        ProviderCredential cred = resolveProvider(model, account, project);
        
        // Kostenbudget: kein Aufruf hier — der Budget-Gate-Decorator
        // prüft vor jedem Versuch (§4.1, §5a), auch bei Retries/Fallbacks.
        
        // Frischen ChatClient bauen
        return ChatClient.builder()
            .model(cred.getProvider(), model)
            .apiKey(cred.decryptApiKey())
            .build();
    }
}
```

### 4.1 Provider-Decorator-Chain

Jeder Per-Call `AiChat` (über `StandardAiChat` gebaut) stackt eine optionale Decorator-Schicht um den langchain4j `ChatModel` des Providers. Dieselbe Schicht erledigt zwei Aufgaben gegen den raw Response — Think-Tag-Strip und Model-spezifisches Message-Parsing — und ist genau dann eingehängt, wenn mindestens eine der beiden aktiv ist:

```
engine / Light-LLM / StandardAiChat.ask
  ↑ cleaned ChatResponse  ←  engines never know which markup was stripped
                          ←  or which inline tool-call format was rewritten
SanitizingChatModel       ←  optional — wrapped iff modelInfo.stripThinkTags = true
                          ←  OR a MessageParser is bound for the model
  ↑ raw ChatResponse
LoggingChatModel          ←  AiTraceLogger debug-log + LlmTraceRecorder persistence
                          ←  Trace sees RAW (forensic audit, training-data analysis)
  ↑ raw ChatResponse
BudgetGatedChatModel      ←  always — asks the UsageGate before every attempt (§5a);
                          ←  a refusal never reaches the layers below
UsageAccountingChatModel  ←  always — books every attempt into the ledger (§9)
  ↑ raw ChatResponse
provider ChatModel        ←  AnthropicDirectChatModel / GoogleAiGeminiChatModel /
                          ←  OpenAiChatModel / OllamaChatModel / …
```

Streaming hat dieselbe Topologie mit `SanitizingStreamingChatModel` als äußerstem Layer — wird nur eingehängt, wenn ein `MessageParser` gebunden ist; der Parser greift im `onCompleteResponse`-Callback, partielle Tokens laufen unverändert durch.

**Kontrakt der Schichten:**

- **`LoggingChatModel`** ist immer aktiv. Schreibt jeden Request/Response in `de.mhus.vance.brain.ai.trace`-Logger plus optional über `LlmTraceWriter` in die `LlmTraceDocument`-Collection. Sieht IMMER die rohe Modell-Antwort inkl. eventuell vorhandenem Reasoning-Markup oder inline emittierten Tool-Calls.
- **`SanitizingChatModel`** verarbeitet den Response in zwei Stufen:
  1. **Message-Parser-Stage** (wenn ein `MessageParser` gebunden ist, siehe §4.1.1): rewriting des `AiMessage` — typisch synthesisiert es `ToolExecutionRequest`s aus inline emittiertem Tool-Call-Text (Gemma-4) oder repariert malformed `function.arguments` (DeepSeek-V4).
  2. **Think-Tag-Strip-Stage** (wenn `modelInfo.stripThinkTags() == true`): klont die `ChatResponse` mit gesäuberter `AiMessage` (Tool-Execution-Requests bleiben unangetastet), so dass alle Konsumenten oberhalb (Engines, chat_messages-Persistierung, History-Replay, Judges) nur den finalen User-Text sehen. Entfernt werden `<think>…</think>`-Blöcke, Harmony-Kanäle und — seit 2026-10-14 — ein **verwaistes `</think>`** samt allem davor (DeepSeek V4: das Reasoning ging nach `reasoning_content`, nur das schließende Tag rutschte in den Text). Was nach außen geht, säubert sein Absender zusätzlich unbedingt (`LlmResponseSanitizer.stripUnconditional`), unabhängig vom Flag — so der Trillian-Gesprächskopf beim Posten in den Thread.

  Default-Verhalten (beide Flags inaktiv, kein Parser gebunden): kein Wrap, kein Overhead.

**Warum nicht im Engine:** Engines (Arthur, Eddie, Ford, Marvin, …) konsumieren `response.aiMessage().text()` und `aiMessage().toolExecutionRequests()` und sollen NICHT pro Provider/Modell wissen müssen, welches Markup zu erwarten ist oder welches Modell statt strukturierter Tool-Calls Text emittiert. Sanitizer und MessageParser sind *cross-cutting* und gehören auf die Provider-Seite — analog zum Trace-Logger.

**Raw-Thoughts-Capture (statt reines Verwerfen).** Die rohe Narration, die das Modell während des Turns streamt (bei Reasoning-Modellen die `<think>…</think>`-Monologe von Qwen3/DeepSeek-R1/Granite bzw. Harmony-`analysis`-Channels bei GPT-OSS), ist für den Nutzer wertvoll — er will seine live gesehenen Gedanken später nachlesen können. Statt sie zu verwerfen, akkumulieren die Engines der Structured-Action-Familie (Arthur, Eddie) den **rohen Antwort-Text jeder Loop-Iteration verbatim** pro Turn (analog zum `historyTagSink`-Muster, im `TurnReasoningBuffer`) und schreiben ihn beim Persistieren als eigenes Feld `thinking` auf die `ChatMessageDocument` — getrennt vom finalen `content` (das aus dem strukturierten Action-`message`-Feld kommt). Es wird **nichts gefiltert**: der `thinking`-Wert ist exakt der Text, den der Client hat streamen sehen. Modelle die nur den Action-Tool-Call ohne Freitext emittieren (typisch Non-Reasoning-Modelle wie Claude) liefern leeren Text → `null`, kein Feld. Der `thinking`-Inhalt geht über `ChatMessageDto`/`ChatMessageAppendedData` an die Clients; die Web-UI zeigt ihn als aufklappbaren, verbatim gerenderten "Gedanken"-Bereich unter der Antwort (siehe [web-ui.md](web-ui.md) §6.5). Wichtig: auf dem **Streaming-Pfad** greift die Strip-Stage nicht (partielle Tokens laufen roh durch), daher steht die rohe Narration für den Chat-Turn im aggregierten `aiMessage().text()` und wird dort gekapselt.

### 4.1.1 MessageParser-SPI

Manche LLMs liefern strukturierte Tool-Calls nicht zuverlässig (Gemma-4-Familie via LM Studio/llama.cpp serialisiert sie als Text mit Gemma-internem `<|"|>`-Quote-Token; DeepSeek-V4-Pro hängt Trailing-Garbage an valide `function.arguments` an). Anstatt jeden Engine-Pfad mit Fallback-Logik zu belasten, gibt es eine kleine SPI:

```java
package de.mhus.vance.brain.ai.parser;

public interface MessageParser {
    String name();                          // z.B. "gemma4", "deepseek-v4"
    ChatResponse parse(ChatResponse raw);   // pure transform, no I/O
}
```

Konkrete `@Component`-Implementierungen (`Gemma4MessageParser`, `DeepSeekV4MessageParser`) leben unter `de.mhus.vance.brain.ai.parser`. Die `MessageParserRegistry` (auch Spring-Bean) sammelt sie by `name()`. `AbstractChatProvider.createChat` löst den Parser aus `modelInfo.messageParser()` auf und reicht ihn an `StandardAiChat` durch.

**Kontrakt jeder Implementierung:**

- **Pure** — keine I/O, keine Mongo-Zugriffe, keine Engine-State-Reads.
- **Defensive** — wenn der Response bereits gut aussieht (z.B. `aiMessage().hasToolExecutionRequests() == true`), MUSS der Parser den Input verbatim zurückgeben. Die Cascade kann den Parser für ein Modell anschalten, das *meistens* den Quirk hat; gelegentliche saubere Turns müssen unverändert durchlaufen.
- **Stateless** — Spring instanziiert eine Bean pro Parser; viele Chat-Calls laufen concurrent durch.

**Resolution-Cascade für `messageParser`** (outermost → innermost; innermost gewinnt):

```
1. Project-Layer YAML    _vance/model/<provider>/<model>.yaml    (explizit)
2. _tenant-Layer YAML    _vance/model/<provider>/<model>.yaml    (explizit)
3. _vance-Layer YAML     _vance/model/<provider>/<model>.yaml    (explizit)
4. Bundled per-Modell    vance-defaults/_vance/model/<...>.yaml  (explizit)
5. Bundled Quirks-File   vance-defaults/model-quirks.yaml        (Pattern-Match by Name)
6. null  (no parser — pass-through)
```

Layer 1–4 sind die normale [§3a.3](#3a3-override-cascade)-Cascade über das `messageParser`-Feld. Layer 5 ist die **Quirks-Default-Schicht** — eine einzige Bundled-YAML mit Glob-Pattern, die provider-übergreifend gilt:

```yaml
# vance-brain/src/main/resources/vance-defaults/model-quirks.yaml
rules:
  - match: "deepseek-v4*"
    messageParser: "deepseek-v4"
  - match: "gemma-4*"
    messageParser: "gemma4"
```

`match` ist ein case-insensitive Glob (`*` = 0+ Zeichen, `?` = 1 Zeichen) gegen den Wire-Modellnamen. Erstes Match gewinnt. Provider-agnostisch — derselbe `deepseek-v4-pro` über echtes DeepSeek, OpenRouter, lokales vLLM bekommt denselben Parser.

**Warum so:**

- **Zero-Config für den Default-Fall.** Neue Modelle der Gemma-4- oder DeepSeek-V4-Familie werden automatisch erkannt, ohne dass irgendwo per-Modell-YAMLs gepflegt werden müssen.
- **Eine Stelle für „bekannte Quirks".** `model-quirks.yaml` ist mit dem Brain-Code versioniert und im Code-Review sichtbar — keine verstreuten Settings.
- **Spezifisch schlägt allgemein.** Ein Override im per-Modell-YAML (`messageParser: null` oder ein anderer Parser-Name) gewinnt gegen das Pattern.
- **Kein Auto-Detection im Hot-Path.** Selektion ist data-driven und einmal beim Modell-Resolve aufgelöst — kein Per-Turn-Regex-Wettlauf. Defensive `canParse`-Checks leben *innerhalb* der konkreten Parser-Implementierung, nicht im Routing.

**Neuen Parser hinzufügen:**

1. `@Component` unter `de.mhus.vance.brain.ai.parser` mit `MessageParser`-Implementierung.
2. Eine Zeile in `model-quirks.yaml` mit `match`-Pattern + `messageParser`-Name (falls cross-provider).
3. Unit-Test mit dem konkreten LLM-Output-Snippet (gerne verbatim aus Brain-Log).

Der `name()` wird beim Boot durch `MessageParserRegistry` validiert; unbekannte Namen in `messageParser`-Feldern produzieren eine WARN-Logzeile, aber keinen Boot-Fehler — der Response läuft dann einfach unverändert durch.

#### 4.1.2 Request-Quirks — `outputTokenParam`, `unsupportedParams`, `reasoningEffortWhenOff`

Dieselbe Quirks-Datei trägt neben Response-Rewrites auch **Request**-Quirks: drei `ModelInfo`-Felder, die beschreiben, welchen Dialekt ein Modell auf dem Draht verlangt. Alle drei sind am 2026-08-10 gegen `openai:gpt-5.6-sol` verifiziert (`ModelWireProbeAiTest`, siehe unten) — jedes einzelne war ein harter HTTP 400, der den Turn killte.

**`outputTokenParam`** (`max_tokens` | `max_completion_tokens`, Default `max_tokens`) — welches Feld das Output-Cap trägt; der `OpenAiProvider` liest es beim Bau des Request-Builders. OpenAIs Reasoning-Modelle (o-Serie, gpt-5 aufwärts) lehnen `max_tokens` mit HTTP 400 ab und verlangen `max_completion_tokens`; alle anderen OpenAI-wire-Endpunkte (cortecs, LM Studio, Ollama, GLM, DeepSeek) kennen nur das historische Feld. Damit ist das eine **per-Modell-Tatsache**, kein Provider-Schalter.

**`unsupportedParams`** (Liste aus `temperature`/`top_p`/`top_k`/`frequency_penalty`/`presence_penalty`/`seed`/`stop`, Default leer) — Sampling-Knöpfe, die das Modell ablehnt. `AbstractChatProvider` nullt sie **zentral** vor `buildModels`, also für jeden Provider gleich; das Modell läuft dann auf seinen eigenen Defaults, statt die Anfrage zu verweigern. Das ist keine Kosmetik: `AiChatOptions` setzt `temperature` per Builder-Default, ein Reasoning-Modell ohne diesen Eintrag ist also in **jedem** Turn tot. Eine **leere Liste im YAML ist eine Aussage** („akzeptiert alles") und schlägt das Pattern; ein fehlendes Feld erbt es.

**`reasoningEffortWhenOff`** (String, Default unset) — was gesendet wird, wenn Vance *kein* Reasoning will. Normalfall: gar nichts senden. Reasoning-native Modelle (gpt-5.x) denken aber per Default und verweigern das dann in Kombination mit Function-Tools (`"Function tools with reasoning_effort are not supported … set reasoning_effort to 'none'"`) — da jeder Engine-Turn ein Tool-Manifest trägt, muss das Aus explizit gesagt werden. Konsequenz im Katalog: die `gpt-5.6-*`-Modelle führen **bewusst keine** `thinking`-Capability, sonst könnte ein `thinking: medium`-Recipe den Pin wieder überschreiben.

```yaml
rules:
  - match: "gpt-5*"
    outputTokenParam: "max_completion_tokens"
    unsupportedParams: ["temperature", "top_p", "frequency_penalty", "presence_penalty", "stop"]
    reasoningEffortWhenOff: "none"
```

Cascade identisch zu `messageParser` (per-Modell-YAML schlägt Pattern schlägt Default), mit zwei Zusätzen:

- **Auflösung pro Feld.** Eine Regel darf `messageParser`, `outputTokenParam` oder beides tragen; gesucht wird jeweils die erste Regel, die das *angefragte* Feld setzt. So verdeckt eine Parser-Regel keine spätere Token-Regel für dasselbe Modell.
- **Patterns gelten auch ohne Katalog-Eintrag.** Der synthetische `ModelInfo`-Fallback für ein unbekanntes Modell durchläuft die Quirks ebenfalls — ein noch nicht katalogisiertes gpt-5-Derivat würde sonst am 400er sterben, nur weil niemand seine YAML geschrieben hat.

**Neues Modell onboarden — `ModelWireProbeAiTest`.** Die Dialekt-Fakten oben wurden nicht geraten, sondern gemessen. `qa/ai-test/.../ModelWireProbeAiTest` (opt-in via `VANCE_MODEL_PROBE=1`) bootet ein Brain, löst das per Settings konfigurierte Default-Modell auf und feuert pro Request-Parameter **einen** Ein-Satz-Call — ohne Engine, ohne Session, ohne Tool-Manifest. Jeder Parameter ist eine eigene Testmethode, der Surefire-Report ist damit die Kompatibilitätsmatrix; die Provider-Fehlermeldung im Assert ist die Formulierung, die ins Modell-YAML gehört.

```bash
VANCE_MODEL_PROBE=1 \
VANCE_INIT_SETTINGS_FILE=$PWD/confidential/init-settings-<modell>.yaml \
    scripts/qa.sh ModelWireProbeAiTest
```

Der Probe deckt die Parameter-Ebene ab; die Tool-Ebene (z.B. der `reasoning_effort`-mit-Tools-Konflikt) zeigt sich erst in einem echten Engine-Turn — dafür genügt ein kleiner E2E wie `EddieLearnAiTest` mit derselben init-settings-Datei.

### 4.2 Provider-Implementierungs-Konvention — `AbstractChatProvider`

Jeder konkrete Provider (`AnthropicProvider`, `GeminiProvider`, `OpenAiProvider`, `OllamaProvider`, `OllamaCloudProvider`, `LmStudioProvider`) erbt von `AbstractChatProvider`. Die Basisklasse hält die wiederkehrende Orchestrierung:

```
final AiChat createChat(config, options):
  1. validate getType().wireName() == config.provider()
  2. modelInfo = modelCatalog.lookupOrDefault(...)
  3. effective = applyOptionGates(options, modelInfo)  ← optional override
  4. parser   = messageParserRegistry.get(modelInfo.messageParser()).orElse(null)
  5. built    = buildModels(config, effective, modelInfo) ← abstract
  6. return new StandardAiChat(... modelInfo.stripThinkTags(), responseSanitizer, parser)
  7. catch RuntimeException → AiChatException wrap
```

Subklassen implementieren nur `buildModels(...)` (langchain4j `ChatModel`/`StreamingChatModel`-Konstruktion) und überschreiben optional `applyOptionGates(...)` für provider-spezifische Option-Transformationen (z.B. Anthropic's Capability/Cache-Kill). Provider-spezifische `@Value`-Configs (BaseURL, cacheEnabled) bleiben in der konkreten Klasse.

**Was das Pattern erkauft:** neue Cross-Cutting-Schichten (z.B. eine zukünftige Rate-Limiter-Decorator, ein neuer Trace-Layer) landen in **einer** Stelle (`AbstractChatProvider.createChat` oder `StandardAiChat`) statt sechsfach in jedem Provider. Konkrete Beispiele:

- `stripThinkTags`-Feld + `SanitizingChatModel`-Layer wurde nachgerüstet, ohne dass einer der sechs Provider eigene Logik dafür bekam.
- `messageParser`-Feld + `MessageParserRegistry`-Lookup + Gemma-4-/DeepSeek-V4-Parser (siehe §4.1.1) wurden später ebenfalls ausschließlich in der Template-Method ergänzt — Provider-Konstruktoren bekamen nur die Registry als zusätzlichen Parameter durchgereicht.

---

## 5. Token-Tracking

Jeder LLM-Call wird getrackt — mit Referenz auf alle Scope-Ebenen:

```yaml
usage_record:
  id: usage_001
  project_id: proj_5               # für Projekt-Budget-Tracking
  team_id: team_nlp                # für Team-Budget-Tracking
  tenant_id: tenant_acme
  session_id: sess_abc123
  thinkProcessId: tp_12
  node_id: node_7_1
  provider: anthropic
  model: claude-sonnet-4
  purpose: execution
  tokens_input: 2450
  tokens_output: 890
  tokens_total: 3340
  cost_usd: 0.012
  credential_source: project       # woher kam der Key: account | project | team | tenant | local
  duration_ms: 2340
  timestamp: 2026-04-23T14:30:00
```

> Das `usage_record`-Beispiel oben ist die frühe Skizze. Gebaut ist der zweistufige Ledger aus §9 (Tagesbilanz + Detailzeilen), ohne Account-/Team-Dimension.

## 5a. Kostenbudgets

**Gebaut (2026-10-16).** Ein Admin setzt für den **Tenant** und/oder ein **Projekt** ein Kostenbudget für Chat-Aufrufe: pro Tag, pro Monat und/oder absolut ab einem Startdatum. Ohne Einstellung ist alles **unbegrenzt**. Plan und Entscheidungsweg: `../../planning/archive/llm-quota.md`.

### Einheit: Geld

Begrenzt wird Geld, nicht Tokens — eine Million Opus-Tokens kostet ein Vielfaches von einer Million Flash-Tokens, ein modellübergreifendes Token-Limit sagt nichts. Gezählt wird `costTotalMicros` der Tagesbilanz (§9), nur `kind: chat|embedding`; Bilder, Audio und Zem-Entscheidungen haben eigene Call-Quotas und zählen nicht ins Chat-Budget. Fehlversuche zählen nicht (der Ledger nimmt sie aus dem Betrag heraus, das Budget folgt dem Betrag).

### Ebenen: alle müssen bestehen

| Ebene | Settings-Scope | gezählter Verbrauch |
|---|---|---|
| Tenant | `_tenant` | ganzer Tenant |
| Projekt | das Projekt (auch `_user_*`-Hubs, wenn dort gesetzt) | nur dieses Projekt |
| User | `_tenant` (Default für alle, Override pro Login — siehe „User-Budget") | alles, was für diesen User lief, in jedem Projekt |

Ein Call geht nur raus, solange **jede** gesetzte Grenze auf **jeder** zutreffenden Ebene noch Luft hat. Bewusst **nicht** die Cascade-Semantik „innerste gewinnt" (wie bei Fenchurch): ein Projekt kann sich nur enger fassen, das Tenant-Budget hält immer. Deshalb darf der Projekt-Admin das Projekt-Budget setzen, und `LlmBudgetService` liest die Settings **pro Scope einzeln**, nicht über die Cascade. Calls ohne Projekt zählen nur gegen das Tenant-Budget. Team- und Modell-Budgets gibt es nicht (Teams sind keine Abrechnungsebene). Die User-Ebene ist die dritte, siehe unten.

### Settings

Je Scope (`_tenant` oder Projekt), Setting-Form `_vance/setting_forms/llm-budget.yaml` (Kategorie `quotas`):

| Key | Bedeutung |
|---|---|
| `ai.llm.budget.daily` | Budget pro UTC-Tag |
| `ai.llm.budget.monthly` | Budget pro UTC-Kalendermonat |
| `ai.llm.budget.total` | Budget absolut … |
| `ai.llm.budget.total-since` | … ab diesem Tag (`yyyy-MM-dd`, UTC); ohne Datum gilt `total` nicht |
| `ai.llm.budget.currency` | Währung der Budgets, Default `USD` |
| `ai.llm.budget.warn-percent` | Warnschwelle `1..99`, Default `80`, `0` = aus |

Ungesetzt, leer, `0`, negativ, außerhalb des Bereichs (mehr als 12 Vorkommastellen, z.B. `1e999999999`) oder nicht parsebar = unbegrenzt — ein Tippfehler kann ein Budget nur lockern, nie einen Tenant aussperren. Alles außer ungesetzt/leer/`0` schreibt dabei eine WARN-Zeile ins Log. Beträge werden exakt (BigDecimal) in Mikro-Einheiten gelesen, ohne die Zahl je auszuschreiben (ein Exponent wie `1e999999999` würde sonst eine Milliarde Ziffern allozieren); ein positiver Betrag unter einer Mikro-Einheit ist das kleinste Limit (1 Mikro-Einheit), nicht „unbegrenzt". Das Setting-Form lässt negative Beträge gar nicht erst durch (`integerMin: 0` auf den `number`-Feldern; der `FormValidator` wendet `integerMin`/`integerMax` auch auf `number` an und weist Zahlen mit mehr als 18 Vor- oder Nachkommastellen ab). `warn-percent` außerhalb `0..99` (also auch `100`) schaltet die Warnung **ab** statt zu kappen, mit WARN im Log: bei 100 % ist die Ablehnung selbst die Meldung, eine Schwelle dort kann nie feuern.

**Kein Agenten-Schreibrecht.** `ai.llm.budget.*` steht in der Default-Liste von `vance.settings.agent-write-deny-keys` (`AgentSettingKeyPolicy`) — ein Agent darf sein eigenes Budget nicht anheben; gesetzt wird es von Menschen über das Setting-Form. Zeiträume sind Kalenderfenster passend zu den `day`-Buckets; rollierende Fenster gibt es nicht. Ein `total-since` in der Zukunft gilt erst ab diesem Tag; liegt es vor dem Retention-Horizont der Tagesbilanz (`usage.retentionDays`, Default für immer), rechnet das Budget mit den vorhandenen Daten.

**Währung:** gezählt wird nur Verbrauch in `ai.llm.budget.currency`. Kosten in anderen Währungen werden **nie umgerechnet**; der Status weist sie als „nicht erfasst" aus. Ein Tenant auf Cortecs (EUR-Preise) setzt also `EUR`.

### User-Budget

Ein Tenant kann den Verbrauch **pro User** begrenzen, über alle Projekte hinweg. Die Werte liegen **ausschließlich im `_tenant`-Projekt** und werden nur dort gelesen — nie aus dem eigenen `_user_<login>`-Hub, denn der User ist genau der, für den die Grenze gilt; er darf sie nicht selbst anheben (wie beim Power-Schalter, §5b). Anders als bei Tenant und Projekt gibt es hier eine Cascade: ein Default für alle, überschrieben pro Login.

| Key (in `_tenant`) | Bedeutung |
|---|---|
| `ai.llm.user-budget.daily` / `.monthly` / `.total` / `.total-since` / `.currency` / `.warn-percent` | Default für jeden User des Tenants; Bedeutung wie bei `ai.llm.budget.*` |
| `ai.llm.user-budget.user.<login>.<feld>` | Override für einen Login, **feldweise**: ein genanntes Feld gewinnt, alle anderen kommen vom Default |
| `ai.llm.user-budget.user.<login>.enabled` | `false` schaltet das User-Budget für diesen Login ab, egal was der Default sagt |

Nur „aus" ist ein Ausnahmefall; es gibt keine zweite Ausnahme-Mechanik. Das gilt für Menschen und für **Trillian-Accounts** gleich: ein Trillian ist ein User (Service-Account, `user-quota.md` §5.2), das Tenant-Default trifft ihn automatisch, und wer ihn ausnehmen will, setzt `…user.<login>.enabled=false`. Ein User-Wert darf über dem Tenant-Default liegen (ein Admin hebt für einen Power-User an); eine Deckelung „nie über dem Tenant-Budget" gibt es nicht — das Tenant-Budget gilt ohnehin zusätzlich (alle Ebenen müssen bestehen).

**Wem ein Call gehört.** `CallOwnerResolver` (brain) beantwortet das an **einer** Stelle: die `userId` der Attribution, sonst der Besitzer der Session, sonst der Besitzer der Session des Prozesses. Power-Gate, Budget-Gate, Turn-Limit und Ledger fragen dort, keiner läuft Prozess → Session → User selbst. Ein Call, dessen User sich nicht bestimmen lässt, **zählt für keinen User** (für Tenant und Projekt zählt er weiter).

**Verbraucht wird einmal gebucht.** Die Tagesbilanz (`llm_usage_daily`) trägt `userId` als zusätzliche Schlüsseldimension (`_none`, wenn kein User). Es wird **nicht** zusätzlich auf den `_user_*`-Hub gebucht: dessen Projekt-Budget hätte sonst eine Doppelrolle (Eigenverbrauch des Hubs und Gesamtverbrauch des Users). Die Bucket-ID einer Zeile ohne User ist unverändert, ältere Zeilen bleiben gültig — sie gehören nur keinem User.

### Zähler statt Aggregation

Das Gate liest **Zähler**, nicht die Bilanz. Je Ebene, Währung und Fenster (samt Fensterstart) gibt es einen Zähler in `VanceRedisMessagingService` — Redis in der Cloud-Edition, in-process im Single-Node-Betrieb (`LocalMessagingService`; dort ist die Zählung simuliert, es gibt ja nur einen Pod). Die Bilanz bleibt die **Wahrheit**; ein Zähler ist daraus abgeleitet:

- **Buchen:** nachdem `LlmUsageService` den Tages-Bucket geschrieben hat, meldet er den Betrag an den `UsageBookingListener` (`LlmBudgetService`). Der addiert ihn **atomar auf jeden Zähler, der existiert** (`counterAddIfPresent`); ein fehlender Zähler bleibt fehlend.
- **Prüfen:** fehlt ein Zähler (erste Nutzung, Redis neu gestartet, TTL abgelaufen), wird er **einmal** aus der Bilanz aufgebaut und per `counterSeedIfAbsent` gesetzt. Weil die Bilanz zuerst geschrieben wird, steckt eine Buchung, die den Aufbau überholte, schon in der Summe, und eine spätere findet den Zähler und addiert — nichts doppelt, nichts verloren.
- **TTL: zehn Minuten, für jedes Fenster.** Ein Zähler ist eine schnelle Kopie, die Bilanz die Wahrheit; ein Zähler, der alle paar Minuten aus der Bilanz neu entsteht, kann nicht länger falsch bleiben. So heilt sich jede Abweichung selbst: eine Buchung, die einem Zähler entging (Redis-Hänger, ein Pod mit älterem Budget im Cache), ein Limit, das aus- und wieder eingeschaltet wurde, ein Aufbau, der mit einer Buchung zusammenfiel (doppelt oder verpasst — die weiche Grenze, sie hält höchstens bis zum nächsten Ablauf). Preis: eine Bilanz-Aggregation je Ebene und Fenster alle zehn Minuten statt eine je Call.
- **Nur gesetzte Grenzen:** ein Scope ohne Limit wird gar nicht gezählt.
- **Ausfall:** lässt sich der Zähler-Speicher nicht lesen, fällt `check` auf die Bilanz zurück (derselbe Pfad wie der Bericht), das Budget gilt also weiter; erst wenn auch die Bilanz nicht lesbar ist, wird durchgelassen (`check` wirft nie). Die Warnung im Log kommt höchstens einmal pro Minute.
- **Ein Prozess.** Es läuft genau ein Brain; `LocalMessagingService` zählt in-process. Redis gibt es nicht und braucht es dafür nicht.
- **Wartung (User/Projekt löschen oder umbenennen):** die Bilanzzeilen werden umgehängt (siehe User-Budget); die Zähler des alten Namens laufen von selbst ab (Geld: zehn Minuten, danach baut ein neuer Konto-Name sie aus der Bilanz ohne den Vorgänger auf; Turns: höchstens ein Fenster, bei einer Umbenennung beginnt das Fenster neu). 

Der **Bericht** (`status`, `GET /usage/budget`) liest weiter die Bilanz, denn er braucht, was ein Zähler nicht trägt: unbepreiste Calls und Kosten in Fremdwährungen.

### Was nie gestoppt wird

- **Nullsatz-Modelle** (`pricing:` mit Rate 0, lokale Ollama/LM-Studio-Modelle) — kosten nichts. Eine Fallback-Chain, die auf so einem Modell endet, hält den Tenant arbeitsfähig, wenn das Geld weg ist.
- **Unbepreiste Modelle** (kein `pricing:`-Block) — Kosten unbekannt, gebucht als 0, können ein Budget nicht erschöpfen. Bekanntes Schlupfloch; der Status zeigt ihre Call-Zahl, damit die Lücke sichtbar ist.
- **Ungegatete Caller** (`LlmBudgetService.UNGATED_CALLERS`): `_compaction` und `_triage`. Sie laufen immer, ihre Kosten werden normal gebucht, die Grenze greift beim nächsten regulären Call. Eine Session, die nicht mehr verdichten kann, läuft sich am Kontextfenster tot; ein halb triagierter Report ist schlechter als ein ganzer. Eigenschaft des Callers, daher Konstante, kein Setting.

### Durchsetzung

`BudgetGatedChatModel` / `BudgetGatedStreamingChatModel` sitzen in der Decorator-Kette direkt **außerhalb** des Accounting-Decorators (§4.1), angehängt in `AbstractChatProvider.createChat` — derselben Stelle, an der jeder Chat vorbeikommt; kein Aufrufer kann das Gate umgehen. Vor jedem Versuch fragt der Decorator das `UsageGate` (`LlmBudgetGate` → `LlmBudgetService.check`). Eine Ablehnung erreicht den Provider nie und bucht nichts.

**Embeddings** zählen ins Budget, also gehen sie durch dasselbe Gate: `EmbeddingModelService.createEmbeddingModel(config, attribution)` hängt `BudgetGatedEmbeddingModel` an, das vor jedem `embed`/`embedAll` `UsageGate.admit` fragt. Embedding-Modelle haben (noch) keinen Katalog-Eintrag und damit keine Rate — `RagService` bucht sie unbepreist, und das Gate urteilt mit demselben Snapshot, lässt sie also nach der Regel für unbepreiste Modelle durch. Sobald Embeddings eine Rate tragen, greift das Gate ohne Änderung am Aufrufer.

**Weiche Grenze.** Chat-Kosten sind erst nach dem Call bekannt, eine Reservierung wie bei Fenchurch/Hotblack geht nicht. Geprüft wird der bisher gebuchte Verbrauch: der Call, der die Grenze überschreitet, läuft noch zu Ende, und parallel laufende Calls können sie gleichzeitig passieren.

**Was gecacht ist, was nicht.** Die Grenzen (Settings) liegen 30 s im Cache — ein erhöhtes Budget wirkt also binnen 30 s, ohne Invalidierung über Pods. Der Verbrauch kommt aus den Zählern (siehe oben), nicht aus einem Cache: eine Buchung ist für den nächsten Check sofort sichtbar, auf jedem Pod — ein gecachter Verbrauch würde nach dem Erschöpfen eine ganze Salve von Calls durchlassen. Nur der **Bericht** liest die Bilanz, und dort liegen die abgeschlossenen Tage (`[Fensterstart, gestern]`) pro Ebene und Fensterstart 5 min im Cache, damit ein Monats- oder Absolut-Budget nicht bei jedem Aufruf seine ganze Historie neu summiert.

**Fehlerfall.** `check` wirft nie: ein Budget, das sich nicht lesen lässt, blockiert nicht (WARN im Log) — ein kaputter Settings-Read darf den Chat nicht abschalten.

### Ablehnung und Resilience-Schicht

Die Ablehnung ist `LlmBudgetExceededException extends NonRetriableException` (langchain4j). Der typisierte Marker schlägt die Textmuster der `RetryPolicy` (dort steht `quota`): **kein Retry** desselben Modells, aber **Weiterschalten** der Fallback-Chain — das nächste Modell kann ein Nullsatz-Modell sein und durchgehen. Ist die Chain erschöpft und war die letzte Ursache eine Ablehnung, reichen `ResilientChatModel`/`ResilientStreamingChatModel` sie **unverpackt** durch statt als „All N chain entries exhausted" — die Meldung ist die Antwort, nicht ein Provider-Fehler.

Die Meldung ist englisch und nennt Ebene, Fenster, Verbrauch, Limit und das Setting: `Project 'research' LLM budget exhausted: 50.12 of 50.00 USD this month. Ask a project admin to raise 'ai.llm.budget.monthly'.` Auf **Tenant-Ebene ohne Beträge** (`Tenant LLM budget exhausted this month. Ask a tenant admin to raise 'ai.llm.budget.monthly'.`): die Meldung erreicht jede Session des Tenants, der Verbrauch des ganzen Tenants ist aber nur für Tenant-Admins (dieselbe Linie wie `GET /usage/budget`). Die Tenant-Warnung nennt nur den Anteil in Prozent. Im Chat-Turn endet sie als Turn-Fehler beim Client (`Engine turn failed: …`); der Prozess bleibt nicht `RUNNING`.

### Warnung und Hinweis

Die erste Warnung (ab `warn-percent`) und die erste Ablehnung pro Ebene, Fenster und Zeitraum gehen als `NOTIFY` an die **Session, deren Call es bemerkt** (Severity `WARN` bzw. `ERROR`), plus eine WARN-Zeile im Log — einmal pro Pod. Die Admins einer Ebene werden **nicht** direkt angeschrieben: die Permission-SPI listet bewusst nicht, wer ein Recht hält. Kein automatischer Wechsel auf ein Light-Modell bei 95 % (frühere Skizze); wer weiterarbeiten will, hängt ein Nullsatz-Modell in die Fallback-Chain.

### Turn-Limit (5 h / 240 Nachrichten)

Eine **zweite, unabhängige** Grenze pro User: wie viele **Turns** (Nachrichten, die einen Agenten wecken) er in einem gleitenden Fenster starten darf — Default-Fenster fünf Stunden. Sie teilt mit dem Geld-Budget Identität (`CallOwnerResolver`) und Zähler-Speicher, sonst nichts; eine kann gesetzt sein ohne die andere, jede hat ihre eigene Meldung. Gezählt wird **einmal pro Turn**, nicht pro Modell-Call, und im Brain — nicht in Iris.

Settings, ebenfalls nur in `_tenant` gelesen, mit derselben Cascade wie das User-Budget:

| Key (in `_tenant`) | Bedeutung |
|---|---|
| `ai.llm.turn-limit.max-turns` | Turns pro Fenster; ungesetzt/`0`/ungültig = unbegrenzt |
| `ai.llm.turn-limit.window-minutes` | Fensterlänge in Minuten, Default `300`, `1..44640` |
| `ai.llm.turn-limit.user.<login>.max-turns` / `.window-minutes` | Override für einen Login, feldweise |
| `ai.llm.turn-limit.user.<login>.enabled` | `false` schaltet das Limit für diesen Login ab (auch für einen Trillian) |

**Wo gezählt wird** (`TurnLimitService.admit`, vor dem Annehmen): der WebSocket-Steer (`ProcessSteerHandler`, nur eine an den Agenten adressierte Nachricht — eine Hintergrundnachricht im Mehrnutzer-Chat weckt ihn nicht), die erste Nachricht beim Session-Bootstrap (abgelehnt, **bevor** etwas angelegt wird), ein Trillian, der in seinen eigenen Sessions spricht (`TrillianOwnSessions.deliver`; eine Nachricht an einen Menschen zählt nicht), und die Tools `trillian_session_send` / `trillian_session_create` (die Nachricht ist ein Turn des Absenders; abgelehnt, bevor die Session entsteht). **Nicht gezählt** werden Nachrichten, die ein Agent an andere Agenten schickt (Eddie `project_chat_send`, `process_steer`, `process_spawn`, Skill- und Guard-Injektionen): das ist die interne Arbeit eines Turns, kein Turn des Users — sonst verbrauchte ein Auftrag mit Verteilung auf zehn Worker zehn Nachrichten. Das Geld-Budget bleibt dort die Grenze. Eine Ablehnung ist `429` bzw. ein Tool-Fehler mit Text: `Turn limit reached: 240 of 240 turns within 5 h. The next turn is possible from about 14:35 UTC. …`.

**Zählung.** Ein gleitendes Fenster aus höchstens 60 Bucket-Zählern pro User (`quota:turns:<login>:<bucket>`), jeder mit der Fensterlänge als TTL; ein Check liest sie in **einem** Roundtrip (`counterGetMany`, MGET) und zählt nur, wenn er durchlässt (eine abgelehnte Nachricht verbraucht nichts). Das Fenster ist auf einen Bucket genau (bei 5 h: 5 Minuten): der älteste Bucket fällt als Ganzes heraus, ein Turn verlässt die Zählung also bis zu einen Bucket **früher** als das Fenster sagt, nie später; die Länge wird auf ganze Buckets aufgerundet. Wer `window-minutes` ändert, ändert die Bucket-Größe — die Zähler der alten Größe werden nicht mehr gelesen, das Fenster beginnt neu. Weich: zwei gleichzeitige Turns können beide den letzten freien Platz bekommen. **Anzeige.** `GET /me` trägt den eigenen Stand als `status.turnQuota` (`used`, `limit`, `windowMinutes`, `resetsInSeconds`; fehlt, wenn kein Limit gilt, für den User abgeschaltet ist oder der Zähler nicht lesbar ist). Berechnet aus denselben Zählern wie die Zulassung, **ohne** einen Turn zu zählen (`TurnLimitService.usage`), und nur für den Aufrufer selbst. Das Web-UI zeigt ihn als Balken „Messages“ an der Chat-Kachel (`storage-quota.md`, Chat-Tile). Iris kennt weder das 5-Stunden-Fenster noch ein Request-Limit mehr; die frühere Anzeige daraus (`providerQuota.window*`/`requests*`) entfällt. Das 5-Stunden-**Geld**-Kontingent, das Iris früher hatte, ist das Session-Limit (nächster Abschnitt); das Turn-Limit ist der reine Spamschutz.

Es gibt keine Bilanz dahinter — gehen die Zähler verloren (Redis-Neustart), beginnt das Fenster neu, was für ein Rate-Limit der richtige Fehlerfall ist. Ein nicht lesbarer Zähler blockiert nicht (fail-open, WARN).

### Session-Limit (5 h Kontingent)

Eine **dritte, unabhängige** Grenze pro User, in Geld: wie viel er innerhalb **einer Sitzung** für bepreiste Chat-Calls ausgeben darf. Eine Sitzung beginnt mit dem **ersten bepreisten Call** des Users und endet **genau ein Fenster später** (Default fünf Stunden, `ai.llm.session-limit.window-minutes`); der nächste bepreiste Call danach beginnt die nächste. Das ist das Session-Limit eines Plans (Claude, Langdock), kein gleitendes Fenster: der User sieht es auslaufen und wiederkommen. Es verhindert, dass ein User — mit einem teuren Modell oder einem Agenten in der Schleife — das Monatskontingent in kurzer Zeit verbraucht, und dient damit auch als Bremse für Agenten (Trillian-Accounts sind User und fallen darunter). Das **Monatskontingent** bleibt Sache des Tenants und des Providers (Iris); Iris kennt weder ein Fenster noch den User.

Settings, nur in `_tenant` gelesen, mit derselben Cascade wie Turn-Limit und User-Budget:

| Key (in `_tenant`) | Bedeutung |
|---|---|
| `ai.llm.session-limit.amount` | Betrag je Sitzung (`12.5`); ungesetzt/`0`/negativ/ungültig = unbegrenzt |
| `ai.llm.session-limit.currency` | ISO-Code, in dem der Betrag steht, Default wie bei den Budgets; nur Kosten in dieser Währung zählen |
| `ai.llm.session-limit.window-minutes` | Länge der Sitzung in Minuten, Default `300`, `1..44640` |
| `ai.llm.session-limit.user.<login>.amount` / `.currency` / `.window-minutes` | Override für einen Login, feldweise |
| `ai.llm.session-limit.user.<login>.enabled` | `false` schaltet das Limit für diesen Login ab |

**Durchsetzung.** `LlmBudgetGate` fragt nach dem Budget `SessionLimitService.check`: ist die Sitzung verbraucht, ist die Ablehnung eine `LlmBudgetExceededException` (kein Retry, Weiterschalten der Fallback-Chain — wie beim Budget) mit dem Text `Session limit reached: 5.20 of 5.00 EUR within 5 h. A new session can start from about 14:35 UTC. Ask a tenant admin to raise 'ai.llm.session-limit.amount'.` Wie beim Budget gilt: Nullsatz- und unbepreiste Modelle und die ungegateten Caller (`_compaction`, `_triage`) laufen weiter. Die erste Ablehnung je Sitzung geht als `NOTIFY` an die Session, die sie bemerkt.

**Zählung.** Zwei Zähler je User in `VanceRedisMessagingService` — `quota:session:<login>:used` (Mikro-Einheiten) und `quota:session:<login>:start` (Epoch-Sekunden) — beide mit der Fensterlänge als TTL. Der erste gebuchte Call legt sie an (`counterSeedIfAbsent`), jeder weitere addiert auf `used` (`counterAddIfPresent`), **ohne** die Laufzeit zu verlängern: die Sitzung endet genau ein Fenster nach ihrem Beginn, egal was dazwischen geschah. Gebucht wird aus `LlmBudgetService.onCostBooked`, also aus derselben Quelle wie das User-Budget. Anders als das Budget hat die Sitzung **kein Ledger dahinter** — sie ist keine Abrechnungsperiode —; gehen die Zähler verloren (Redis-Neustart), beginnt eine neue Sitzung. Weich: der Call, der das Limit überschreitet, läuft zu Ende, und zwei gleichzeitige Calls können beide durch.

**Anzeige.** `GET /me` trägt den eigenen Stand als `status.sessionQuota` (`usedMicros`, `limitMicros`, `currency`, `windowMinutes`, `resetsInSeconds`; fehlt, wenn kein Limit gilt, für den User abgeschaltet ist oder der Zähler nicht lesbar ist). Das Web-UI zeigt ihn als Balken „Session“ an der Chat-Kachel (`storage-quota.md`). Umbenennen und Löschen eines Users nehmen die Overrides mit (`LlmQuotaOverrideService`).

### Status

`GET /brain/{tenant}/usage/budget[?projectId=…]` → Liste von `LlmBudgetStatusDto` (Projekt-Ebene zuerst, dann Tenant), je Ebene die heute geltenden Fenster mit `limit`, `used`, `percent`, `exhausted`, `warning`, `unpricedCalls` und den nicht erfassten Fremdwährungsbeträgen. Ohne `projectId`: Tenant-`ADMIN`. Mit `projectId`: Projekt-`ADMIN` genügt; die Tenant-Ebene (sie trägt den Verbrauch des ganzen Tenants) kommt nur für Tenant-Admins mit. Eine Ebene ohne Limit erscheint mit leerer Fensterliste — „unbegrenzt" ist eine Antwort. Die User-Ebene (`LlmBudgetService.status(tenant, project, user)`) liefert der Service bereits; der REST-Endpunkt und die UI zeigen sie noch nicht. Die Web-UI zeigt die Tenant-Ebene als Karte „Cost budget" im Insights-Tab „Usage & Cost".

## 5b. Power-Schalter (Not-Aus)

Ein Tenant-Admin schaltet den LLM-Zugriff ab — für den **ganzen Tenant** oder für **einzelne User**. Kein Budget, sondern ein Not-Aus: aus heißt aus.

### Keine Ausnahmen

Anders als das Budget (§5a „Was nie gestoppt wird") lässt ein ausgeschalteter Schalter **nichts** durch: weder Compaction noch Triage, weder Nullsatz- noch lokale Modelle. Erfasst sind Chat (sync + streaming), Embeddings, Bild (Fenchurch), Audio (Hotblack) und Entscheidungen (Zem). Ein Not-Aus mit Ausnahmeliste wäre eine Kostenbremse.

### Speicherung

Im `_tenant`-Projekt des Tenants, als Settings — **nur der Aus-Zustand wird geschrieben**, „an" ist die Abwesenheit:

| Key | Bedeutung |
|---|---|
| `llm.power.enabled` = `false` | Hauptschalter des Tenants aus |
| `llm.power.user.<login>` = `false` | Schalter dieses Users aus |

Einschalten löscht den Key. Ein Key pro User statt einer Liste in einem Setting: zwei Admins, die gleichzeitig zwei User schalten, schreiben zwei Dokumente statt sich gegenseitig zu überschreiben. Gelesen wird **direkt** im `_tenant`, nie über die User-Kaskade — sonst könnte ein Wert im eigenen `_user_<login>` den Schalter überdecken, und genau der User darf ihn nicht wieder einschalten. Die Beschreibung des Settings hält fest, wer ausgeschaltet hat; die Zeit ist `updatedAt`. Speicher-Service: `LlmPowerService` (vance-shared).

### Durchsetzung

`LlmPowerGate` ist ein `UsageGate` und sitzt in `UsageGateChain` (`@Primary`) **vor** dem Budget-Gate: eine Ablehnung nennt den Schalter, nicht das Budget, und die Budget-Aggregation läuft für einen Call nicht, der ohnehin nicht rausgeht. Chat und Embeddings erreichen das Gate über die Decorator-Kette (§5a „Durchsetzung"); Fenchurch, Hotblack und Zem fragen `LlmPowerGate.refusal` am eigenen Eingang und melden die Ablehnung über ihren eigenen Fehlertyp (`DISABLED`).

**Wer der User ist.** Der Tenant-Schalter braucht nur den Tenant. Für den User-Schalter trägt `CallAttribution` ein optionales `userId` (gesetzt von LightLlm; Fenchurch und Hotblack reichen den User ihres Requests direkt an `refusal`); fehlt es, löst das Gate den User über die Session bzw. den Prozess → Session auf (Session-Owner) und merkt sich die Antwort. Der Lookup passiert **nur**, solange im Tenant mindestens ein User aus ist. Ein Call ohne User, Session und Prozess (Scheduler, Hooks, Hintergrund-Dienste) unterliegt nur dem Hauptschalter. Die Auflösung Session/Prozess → Owner wird höchstens 5 min gemerkt (begrenzter Cache) — ein umbenannter Login fällt damit von selbst heraus.

**Bekannte Lücke: Multi-User-Sessions.** Weil der User über den Session-Owner aufgelöst wird, gilt in einer Session mit `allowMultipleClients` der Schalter des **Owners** für alle Teilnehmer: ein abgeschalteter Teilnehmer, der nicht Owner ist, löst in fremden Sessions weiter Calls aus. Schließen lässt sich das nur, wenn die Engines den Absender des Turns ([multi-user-sessions](multi-user-sessions.md), Sender-Identity) als `CallAttribution.userId` mitgeben — der Tenant-Hauptschalter ist davon nicht betroffen.

**Zem.** `ZemService` fragt den Schalter in `prepare` (mit dem User des Requests) **und** vor jedem Provider-Call in `decide` — ein einmal vorbereiteter Wowbagger-Bulk-Lauf stoppt also beim nächsten Record, nicht erst beim nächsten Lauf.

**Ablehnung.** `LlmPowerOffException extends NonRetriableException`. Anders als die Budget-Ablehnung schaltet sie die Fallback-Chain **nicht** weiter — der Schalter gilt für jedes Modell, also bricht `ResilientChatModel`/`ResilientStreamingChatModel` sofort ab und reicht sie unverpackt durch. Die Meldung nennt den Schalter und dass ein Tenant-Admin ihn unter Insights > Power wieder einschaltet. Ein Call, der schon auf dem Draht ist, läuft zu Ende.

### Cache und Wirkzeit

Der Zustand wird bei jedem Versuch gefragt, Retries eingeschlossen. `LlmPowerSwitch` hält ihn pro Tenant im RAM; nur der allererste Call eines Tenants auf einem Pod liest synchron. Ein Hintergrund-Tick lädt alle gehaltenen Tenants neu — per **Cron auf der Wanduhr** (`vance.llm.power.refresh-cron`, Default `0 * * * * *`, also Sekunde 00 jeder Minute), nicht als Delay seit dem Boot: so ticken alle Pods im selben Moment, und die UI weiß, wann eine Änderung überall angekommen ist. Ein Tenant, der 10 min nicht gefragt wurde, fällt aus dem Cache. Der Tick läuft auf einem **eigenen** Single-Thread-Scheduler mit Cron in **UTC** (nicht auf dem geteilten Spring-Scheduler, wo andere Jobs ihn über die Prüf-Toleranz hinaus verzögern könnten). Jeder Ladevorgang trägt eine fortlaufende Nummer; ein langsamer Refresh überschreibt nie einen neueren Stand aus dem Schreibpfad.

- Auf dem Pod, der die Änderung schreibt: **sofort** (der Schreibpfad lädt neu).
- Auf allen anderen Pods: mit dem nächsten Tick.
- User-Wartung: der Handler `llm-power-user-switch` (user-maintenance) löscht `llm.power.user.<login>` beim `user delete` und trägt ihn beim `user rename` zum neuen Login — ein Rename schaltet einen abgeschalteten User nicht wieder ein.
- Fehlschlagender Refresh: der letzte bekannte Zustand bleibt — ein Mongo-Schluckauf schaltet weder ab noch wieder ein. Fehlschlagender **erster** Load: der Call geht durch und nichts wird gecacht.

### REST und UI

`GET /brain/{tenant}/llm-power` → `LlmPowerStatusDto`; `PUT /brain/{tenant}/llm-power` und `PUT …/llm-power/users/{userId}` mit `{ "enabled": … }`. Alle drei verlangen Tenant-`ADMIN`. Die Antwort trägt **beide Sichten**: `enabled` (gespeichert, frisch gelesen ohne den Cache anzufassen) und `effectiveEnabled` (was der antwortende Pod gerade durchsetzt), pro User ebenso. Dazu `serverTime` und `verifyAt` = nächster Tick + 2 s Karenz (der Tick braucht einen Moment zum Lesen; bei Sekunde 00 zu prüfen wäre ein Race). Die Benutzerliste umfasst alle User des Tenants plus ausgeschaltete Logins, die es nicht mehr gibt — damit sie sich wieder einschalten lassen.

Insights-Tab **„Power"**: großer runder Hauptschalter (grün an, rot aus; Ausschalten mit Rückfrage), darunter die User mit je einem Schalter, Suche und Filter „nur ausgeschaltet", Refresh-Button. Nach einem Klick wechselt die Farbe sofort, ein Spinner läuft; die UI wartet `verifyAt − serverTime` (relativ zur Server-Uhr, eine abweichende Client-Uhr stört nicht), liest dann neu und nimmt den Spinner weg, sobald gespeicherter und durchgesetzter Zustand übereinstimmen — sonst alle 2 s erneut, höchstens fünfmal, danach der Hinweis „nicht bestätigt". Welcher Pod die Prüfung beantwortet, ist egal: alle ticken zur selben Sekunde.

---

## 6. Lokales LLM als Free-Tier

```yaml
tenant:
  llm_providers:
    - provider: local_ollama
      model: llama-3.3-70b
      endpoint: http://localhost:11434
      api_key: null
      priority: 99
      capabilities:
        planning: adequate
        execution: limited
        light: good
```

Free-Accounts ohne eigenen Key nutzen nur das lokale LLM. Projekte mit Grant-Budget nutzen Cloud-LLMs. Der Fallback auf lokal funktioniert transparent. Ein lokales Modell trägt einen expliziten Nullsatz im `pricing:`-Block — damit bleibt es auch bei erschöpftem Kostenbudget erreichbar (§5a).

---

## 7. Modell-Routing pro Task-Typ

| Task-Typ | Typisches Modell | Warum |
|----------|-----------------|-------|
| **Tree Planning** | Stark (Claude Sonnet) | Baum-Struktur braucht Reasoning |
| **Extract** | Mittel (Gemini Flash) | Einfacher |
| **Analyze / Verify** | Stark | Braucht kritisches Denken |
| **Synthesize** | Stark | Kreativ + analytisch |
| **Tag / Classify** | Leicht (lokales LLM) | Einfache Kategorisierung |
| **Brain Linker** | Mittel | Viele Calls, budgetfreundlich |

Konfigurierbar pro Account, Projekt und Think-Process:

```yaml
engine:
  id: tp_12
  llm_overrides:
    extract: gemini-2.5-flash
    synthesize: claude-sonnet-4
```

Preferences-Kaskade für Modell-Wahl: Think-Process-Override → Projekt-Preferences → Account-Preferences → Tenant-Default.

---

## 7a. Modell-Charakteristiken: Context-Discipline vs. Training-Trust

Modelle der gleichen Leistungsklasse verhalten sich **unterschiedlich diszipliniert**, wenn Tool-Outputs oder User-Korrekturen ihrem Trainings-Snapshot widersprechen. Für Vancetope ist das nicht akademisch — die Architektur ist darauf ausgelegt, dass Worker frische Daten beschaffen und das Modell daraus eine Antwort *synthetisiert*. Wenn das Modell die frischen Daten zugunsten seines Trainings ignoriert, ist die ganze Recherche-Pipeline wirkungslos.

### Zwei Dimensionen

| Dimension | Beschreibung | Failure-Mode |
|---|---|---|
| **Context-Discipline** | Wie stark respektiert das Modell den Inhalt seines Context-Windows (Tool-Outputs, frühere Assistant-Replies mit Quellenangabe, User-Korrekturen) gegen sein Training? | Modell lehnt frische Fakten als „nicht offiziell" / „existiert nicht" ab, obwohl die eigene Web-Recherche sie eine Nachricht vorher belegt hat |
| **Tool-Loop-Persistence** | Schafft es das Modell, einen mehrstufigen Tool-Loop bis zur Antwort durchzuhalten (Decompose → Call Recipe → Use Result)? | Modell läuft Dutzende LLM-Calls ohne einen einzigen Tool-Call, weil es „weiß" was die Antwort ist |

### Beobachtete Profile (Stand 2026-06-15)

Diese Tabelle ist **empirisch**, nicht abschließend. Sie basiert auf Vancetope-internen Recherche-Sessions (siehe `analysis/sess_*/COMPARISON.md` für die zugrundeliegenden Traces) und ist explizit erlaubt zu falsifizieren, sobald Vendor-Releases das Verhalten ändern. Modell-Charakter-Drift ist real — Anthropic / OpenAI / Google patchen das Tool-Use-Verhalten regelmäßig.

| Modell | Context-Discipline | Tool-Loop-Persistence | Vancetope-Empfehlung |
|---|---|---|---|
| `gemini:gemini-2.5-pro` | **Schwach** — bekannter Training-Override-Bias bei Faktenfragen | Mittel | Codegen / Boilerplate / Sprachübersetzung. **Nicht** für Recherche-Workflows als Default-`analyze`/`web`-Alias setzen. |
| `gemini:gemini-2.5-flash` | Schwach (gleicher Bias-Mechanismus wie Pro) | Stark | Cheap-Tier für Klassifikation, Tag-Erkennung, Inbox-Triage — wo Training-Wissen die Antwort sowieso liefert |
| `cortecs:gemma-4-26b-a4b-it` | **Stark** — dokumentiert eigene Konflikte zwischen Recherche und Training explizit, entscheidet sich für die Recherche | Stark | Recherche-Default, `analyze` / `web` / `code`-Alias geeignet |
| `cortecs:deepseek-v4-pro` | Stark (in beobachteten Sessions) | Stark | Frontier-Recherche, Deep-Think (Marvin) |
| `anthropic:claude-sonnet-4-6` | Stark | Stark | Frontier-Recherche, Deep-Think — bevorzugt wenn Budget vorhanden |
| `anthropic:claude-opus-4-7` / `4-8` | Stark | Sehr stark | Premium-Recherche, agentische Tool-Loops |
| Lokale Ollama-Modelle (qwen3:30b, gemma4:31b-mlx, …) | Variabel je Modell — testen | Variabel | Free-Tier; Eignung pro Modell verifizieren bevor sie auf einen Recherche-Alias gesetzt werden |

### Konsequenz für Recipe-Defaults

Vancetope-Recipes haben einen sinnvollen Default-Modell-Alias (`default:analyze`, `default:web`, `default:deep`). Tenant-Operatoren konfigurieren die *Bindung* dieser Aliase. Die Empfehlung an Operatoren:

- `default:fast` darf ein Modell mit schwacher Context-Discipline sein (Klassifikation / Triage profitiert von Training-Trust)
- `default:analyze`, `default:web`, `default:deep` **sollten** auf Modelle mit starker Context-Discipline gebunden sein, sonst sind Ford-Worker und Marvin-Trees Selbstbeschäftigungs-Theater

In Vancetope v1 wird das **nicht** über einen automatischen Selektor erzwungen — Mandanten haben ihre eigenen Provider-Verträge. Die Charakter-Information in dieser Tabelle ist Entscheidungs-Hilfe für `init-settings-*.yaml` und Web-UI-Setting-Forms, nicht Code.

### Symptome im Trace (Diagnose-Heuristik)

Wenn ein Tenant über schlechte Recherche-Ergebnisse klagt, prüfe in dieser Reihenfolge:

1. **Tool-Loop-Persistence** — wieviele LLM-Calls pro Tool-Call? Wenn ratio > 20:1 in einer Marvin/Ford-Session: Modell macht Selbstbeschäftigung. Wechseln.
2. **Context-Discipline** — Suche im Final-Reply nach Phrasen wie „existiert nicht", „nicht öffentlich verfügbar", „kein offizielles Modell", obwohl frühere Assistant-Replies oder Tool-Results das Gegenteil belegen. Wenn so eine Stelle gefunden wird: Modell überschreibt Context mit Training. Wechseln.
3. **Quellenattribution** — Final-Reply ohne `[source: url]`-Anker bei Recherche-Tasks heißt: Modell hat seine eigenen Tool-Outputs nicht als Belege ernst genommen. Marginalfall — kann Symptom 2 voraussagen.

### Was diese Tabelle NICHT tut

- **Kein** allgemeines „Modell A ist besser als Modell B"-Ranking. Gemini 2.5 Pro ist für viele Aufgaben (Code-Generation, Sprache, Multi-Modal) hervorragend; nur nicht für Recherche-Workflows die frische Fakten gegen Training abgleichen müssen.
- **Kein** Versprechen, dass die Profile stabil bleiben. Vendor-Updates können Verhalten innerhalb von Wochen umkehren.
- **Kein** Maßnahmen-Default — Operations entscheidet pro Tenant, was bindet.

---

## 8. Multi-Provider Failover

```
Provider A (Priorität 1) → Fehler → Retry → Fehler
  → Provider B (Priorität 2) → Erfolg
  → Log: "Failover von anthropic zu google"
```

```yaml
llm_config:
  failover:
    max_retries: 2
    retry_delay_ms: 2000
    fallback_enabled: true
    fallback_to_local: true
```

### 8.1 Leere Completions — retry-fähig vs. deterministisch

`ResilientStreamingChatModel` retryt nicht nur Exceptions, sondern auch **erfolgreiche, aber leere** Completions (kein Text, kein Tool-Call) — die kommen über `onCompleteResponse` und würden den Exception-Pfad nie erreichen. Zwei Ursachen, zwei Behandlungen:

| Fall | Symptom | Behandlung |
|---|---|---|
| Provider-Glitch / Modell-Kollaps | leer, `finish` ≠ `LENGTH` (z.B. Gemini mit `STOP`) | retry, max. 3 Versuche mit Backoff, danach Chain-Advance |
| Output-Cap erschöpft | leer, `finish = LENGTH` | **kein** Retry — Chain-Advance direkt, sonst leere Response ausliefern |

Der `LENGTH`-Fall ist deterministisch: das Modell hat sein `max_tokens`-Budget verbraucht (bei Reasoning-Modellen typischerweise komplett im `reasoning_content`), ein identischer Re-Request läuft in dieselbe Wand. Retries kosten dort nur Tokens und Wall-Clock. Chain-Advance bleibt erlaubt — ein Fallback-Entry kann ein größeres Cap tragen und den Turn retten.

In beiden Fällen wird die leere Response **unverändert** an den Caller ausgeliefert (inklusive `finishReason`), nicht in einen Fehler verwandelt. Die Engine entscheidet, was daraus wird.

**Engine-Seite: `StreamedReply`.** Engines reduzieren eine Completion nicht mehr direkt auf ihr `AiMessage` — das warf den `finishReason` weg, genau die Information, mit der die beiden Fälle unterscheidbar sind. Stattdessen kapselt `StreamedReply` (`vance-brain/.../ai/`) `message` + `finishReason` + `maxOutputTokens` (letzteres vom Request gelesen, nicht von der Model-Config — der User soll den Wert sehen, der wirklich auf der Wire war) und bietet `isEmpty()`, `atOutputCap()` und `emptyReplyMessage(collapseMessage, stateNote)`. Der Truncation-Text ist dort **einmal** formuliert (Diagnose + Knöpfe sind überall dieselben); die Nicht-Truncation-Formulierung bleibt pro Engine, weil sich unterscheidet, wie geparkt wird und ob ein Rephrase überhaupt hilft.

Konsumenten:

- **Frankie** — persistiert die Assistant-Message und parkt `BLOCKED`.
- **Trillian-Control** — hat *zusätzlich* zur Resilienz-Schicht einen eigenen Einmal-Retry; der wird bei `LENGTH` übersprungen und die Meldung sagt „Output-Limit" statt „Rephrase die Frage". Exit bleibt `IDLE`.
- **Trillian-User** — headless, ein stiller Turn ist normal und es gibt keinen User zu benachrichtigen. Statt einer Message gibt es bei `LENGTH` eine WARN-Zeile, damit die Config-Ursache nicht als „ruhiger Turn" im Log verschwindet.

### 8.2 Retry-Budget für unbeaufsichtigte Läufe

Der **sync-Pfad** (`ResilientChatModel`: Jeltz, Marvin, Slartibartfast, Kompaktierung, `LightLlmService`) wartet zwischen den Versuchen mit `Thread.sleep` — die Standard-`RetryPolicy` (5 Versuche, 5/10/20/40 s) hält einen Thread also minutenlang, wenn das Backend ausfällt. Bei einem Chat wartet dabei ein Mensch, der die Wiederholungsmeldung sieht; bei einem **unbeaufsichtigten** Lauf (Scheduler, Event, Workflow, Hook) hält der Thread den geteilten Fire-Executor des Pods (siehe [scheduler.md](scheduler.md) §4) und nützt niemandem. Der Streaming-Pfad plant seine Pausen über einen gemeinsamen Scheduler und hält keinen Thread.

`EngineChatFactory` setzt deshalb für Prozesse mit `TriggerOrigin.kind` ∈ `SCHEDULER`, `EVENT`, `WORKFLOW`, `HOOK` das Gesamtbudget `AiChatOptions.syncCallDeadline`: `vance.llm.unattended-deadline`, Default `PT60S`, `PT0S` schaltet es ab. Ein Retry startet nur, wenn das Restbudget größer ist als seine Pause (5/10/20/40 s); 60 s heißt also vier Versuche und rund 35 s, jeder Wert über 75 s ändert bei einem schnell scheiternden Backend nichts. Prozesse von `USER`/`TOOL` und ohne Origin bleiben unbegrenzt; ein vom Aufrufer gesetzter Wert gewinnt.

- **Pro `chat()`-Aufruf**, nicht pro Prozess: ein Lauf mit mehreren Aufrufen kann ein Vielfaches brauchen.
- **Begrenzt, wie lange weiter versucht wird.** Eine laufende Anfrage endet mit ihrem HTTP-Timeout.
- **Kein Origin bei Kindern:** nur der vom Trigger gespawnte Prozess trägt ihn, seine Worker nicht.

Isolation zwischen Mandanten (Bulkhead) und Breaker pro Endpunkt sind geplant, nicht gebaut: `planning/archive/llm-unattended-resilience.md`.

---

## 9. LLM-Usage Dashboard

**Gebaut (v2):** zwei Ebenen, ein Schreibpfad.

**Erfasst wird an der Naht, nicht an der Aufrufstelle.** Ein `UsageAccountingChatModel` sitzt als Decorator in der Modell-Kette, angehängt in `AbstractChatProvider.createChat` — der einzigen Stelle, durch die jeder Chat gebaut wird. Er liegt **innerhalb** von `ResilientChatModel` und **unterhalb** des Trace-Logs und sieht damit jeden Versuch: Retries, Chain-Fallbacks, abgebrochene Streams und Fehlversuche, die vorher alle unsichtbar waren. Vorher buchten die Aufrufer selbst, und wer nicht buchte, existierte nicht — Jeltz (und damit Magratheas `agent_task`), Agrajag, Eddies LLM-Triage und der Cortex-Deep-Validate liefen komplett unabgerechnet.

**Wer zahlt, ist Pflichtparameter.** `createChat(config, options, attribution)` nimmt eine `CallAttribution` (`vance-shared`, ein Objekt statt sechs loser Felder, unverpackt bis in den Ledger-Write). Ein Aufrufer, der sie nicht angibt, ist ein Compile-Fehler. **Nicht zu verwechseln mit `AiChatOptions.tenantId/projectId`** — die sagen, gegen welche Ebene der Modell-Katalog auflöst (ein tenant-gepinnter Process lässt `projectId` dort bewusst leer), während die Abrechnung trotzdem das Projekt nennen muss, das die Tokens verbraucht hat. Zwei Fragen, zwei Felder.

Statt `engineName` heißt die Dimension **`caller`**: Think-Engines unter ihrem Namen, alles andere benennt sich selbst — `_light` (Single-Shot-Helper: Discovery, Follow-Up, Title-Gen), `_triage`, `_compaction`, `_fenchurch` (Bilder), `_rag` (Embeddings), `_deep-validate`. „Engine" stimmte schon länger nicht. Nicht `source`: das Wort meint in diesem Baum die Gegenrichtung (Zarniwoop/Centauri/Jaglan — fremde Daten, die hereinkommen).

**Zwei Ebenen, zwei Lebensdauern:**

- **`llm_usage_daily`** ist die Abrechnung: ein Bucket pro `(tenant, UTC-Tag, projekt, caller, recipe, modell, währung, kind)`, live per atomarem `$inc`-Upsert hochgezählt (deterministische `bucketId` = der Schlüssel selbst, gehasht; Duplicate-Key-Race → ein Retry). Kein Nacht-Job, kein Lease, kein Watermark — und „heute" ist vollständig, statt eine dauerhafte Sonderbehandlung im Report zu brauchen. Default-Retention: für immer.
  **Beträge sind ganzzahlige Mikro-Einheiten** (`cost*Micros`, 1e-6 der Währung), kein `double`. Diese Felder werden per `$inc` einmal pro Versuch addiert und nie neu berechnet — und wenn die Detailzeilen nach 60 Tagen weg sind, sind sie der einzige verbliebene Nachweis. IEEE-754-Akkumulation ist verlustbehaftet *und* reihenfolgeabhängig; für einen Diagnose-Zähler egal, für die Zahl auf der Rechnung nicht. `LlmUsageService.toMicros/fromMicros` sind die einzigen Umrechner, konvertiert wird erst beim Lesen. Die Detailzeilen behalten `double` — dort summiert nichts. Migration: `2026-08-24_001`.
- **`llm_usage_records`** ist die Diagnose: eine Zeile pro Versuch mit Session/Process/Attempt/Rate-Snapshot. Kurzlebig (60 Tage Erfolg, 14 Tage Fehlversuche) und per Setting abschaltbar — was erst geht, seit die Tagesbilanz die Abrechnung ist.

Retention über die Kaskade (`usage.retentionDays`, `usage.detailRetentionDays`, `usage.detailRetentionDaysFailed`) plus TTL-Index, wie beim Megadodo-Feed. Detail ist tri-state (`>0` Tage / `0` für immer / `<0` gar nicht schreiben), die Tagesbilanz bi-state — Abrechnung dreht man nicht per Zahl ab.

**Ein Ledger für alle drei Arten** (`kind: chat | embedding | image`). Bilder buchen zusätzlich zur Quota-Collection `image_call_records` eine Ledger-Zeile aus `costUsd`; die beiden dürfen **nie** addiert werden, weil die Quota bewusst auch `pending`-Reservierungen zählt — eine Reservierung ist keine Kosten. Embeddings werden pro `embedAll`-Batch gebucht, mit echten Token-Zahlen, aber **unbepreist**: der Katalog kennt nur `kind: chat|image`, und ein erfundener Satz wäre schlimmer als eine sichtbare Lücke.

**Abdeckung wird ausgewiesen, nicht geglättet.** Ein Modell ohne `pricing:`-Block ist *unbekannt*, nicht *gratis*; die Zeile trägt echte Token und 0 Kosten, und der Bucket zählt `unpricedCalls`, damit der Report sagen kann „der Betrag deckt 94 % der Aufrufe". Damit „kein Block" eindeutig „Preis fehlt" heißt, deklarieren lokal laufende Modelle (ollama/lmstudio) einen **expliziten Nullsatz**. Fehlversuche zählen getrennt und gehen nie in den Betrag ein.

Eine Stufe darunter liegt `unmeasuredCalls`: ein erfolgreicher Aufruf, für den der Provider **gar keine** Token-Zahlen gemeldet hat (manche Ollama-/LM-Studio-Endpunkte). Solche Aufrufe wurden zunächst *verworfen* — „eine Nullzeile fügt keine Information hinzu". Die verworfene Information war, dass der Aufruf **stattgefunden hat**: der Endpunkt verschwand vollständig aus dem Report, und eine fehlende Zeile liest sich als „da lief nichts". Jetzt wird gebucht und markiert. Der Unterschied zu `unpricedCalls` ist die Frage, die offen ist: dort fehlt der *Satz*, hier fehlen die *Token*.

Read-Seite: `GET /brain/{tenant}/usage/{summary,by-project,by-model,by-caller,by-recipe}` (Tenant-`ADMIN`, `by-engine` bleibt als Alias), gerendert im Insights-Tab „Usage & Cost". Alle fünf sind Projektionen desselben Bucket-Schlüssels, summiert über Buckets statt über Millionen Einzelzeilen — deshalb ist auch ein Mehrjahresfenster beantwortbar. `detailHorizon` im DTO sagt, ab wann es noch Drill-down gibt; er wird aus der ältesten vorhandenen Detailzeile gelesen, nicht aus dem Setting gerechnet (das würde nach jeder Änderung lügen).

`LlmCallTracker` behält den Live-HUD und die Prometheus-Zähler — die brauchen den Process und sind keine Abrechnung.

Das folgende Mockup ist die **Zielskizze** — die Budget-Zeilen darin sind inzwischen als Kostenbudgets gebaut (§5a, Karte „Cost budget"), die Aufschlüsselung pro Account nicht:

```
Token Usage — Today (Account: Wile)
  ├── Total: 142k / 500k (28%)
  ├── By Project:
  │     Transformer Review: 89k / 5M monthly (1.8%)
  │     Vancetope Architecture: 53k / no project limit
  ├── By Provider:
  │     Anthropic (project key): 89k
  │     Google (personal key): 53k
  └── Estimated daily cost: $0.48

Token Usage — This Month (Project: Transformer Review)
  ├── Total: 890k / 5M (17.8%)
  ├── By Account:
  │     Wile: 540k
  │     Sarah: 350k
  └── Estimated monthly cost: $3.20
```

---

## 10. Zusammenfassung

```
LLM Credentials + Kontingente auf jeder Ebene:
  Account → Projekt → Team → Tenant → Lokal

Pro Call:
  1. Modell bestimmen (Zweck → Preferences-Kaskade)
  2. Provider + Key finden (Credential-Kaskade)
  3. Kostenbudget prüfen (Tenant + Projekt, alle gesetzten müssen Luft haben — §5a)
  4. Frischen ChatClient instanziieren
  5. Call ausführen
  6. Usage tracken auf allen Ebenen
```

> **Jeder LLM-Call ist ein frischer Client.**
> Credentials und Budgets können auf Account, Projekt, Team oder Tenant liegen.
> Alle zutreffenden Kostenbudgets werden gleichzeitig geprüft und belastet.

---

## 11. Umsetzungs-Phasen

| Phase | Was |
|-------|-----|
| **v1** | Ein Provider, ein Key (Environment), globales Tracking |
| **v1.5** | Account-Level Keys, Provider-Resolution, Kontingent pro Account |
| **v2** | Projekt-Level Keys + Kontingente, Multi-Provider, Failover |
| **v2** | Lokales LLM als Free-Tier, Modell-Routing pro Task-Typ |
| **v3** | Team/Tenant-Level Sharing, Usage-Dashboard, Warnungen |
| **v3** *(gebaut 2026-10-16)* | Kostenbudgets Tenant + Projekt (Tag/Monat/absolut), Gate in der Decorator-Kette, Warnung/Ablehnung als NOTIFY, Status-REST + Insights-Karte (§5a) |

---

*Siehe auch: identity-credentials | [architecture-scopes-clients](architecture-scopes-clients.md) | [execution-modes-trigger](execution-modes-trigger.md)*
