# Tool-Discovery-Konsolidierung — `tool_list` + `tool_description`

> **Status: erledigt (2026-08-05).** `find_tools`/`describe_tool` sind
> durch `tool_list`/`tool_description` **ersetzt** (keine Aliase, kein
> Deprecation-Fenster). Spec: `specification/public/server-tools.md` §13.

## Ausgangslage

Sekundäre (deferred) Tools waren über vier Wege erreichbar:

1. **Discovery-Block** im System-Prompt (`ContextToolsApi.discoveryBlockMarkdown`) — Name + `searchHint`, nach Pack-Prefix gruppiert. Namen also im Context, Schemas nicht.
2. **`find_tools(query, includePrimary)`** — AND-Token-Substring-Match über `name` + `description`, gescoped auf `bus.invocableToolNames()`.
3. **`describe_tool(name)`** — Schema für *einen* Namen + Aktivierung via `ThinkProcessService.activateDeferredTool`.
4. **`how_do_i`** — semantische Discovery über den LightLlmService.

### Diagnostizierte Lücken

- **`find_tools` ignorierte `searchHint`.** Das Feld (80 Vorkommen) fütterte nur den Discovery-Block; gematcht wurde `description`. Ein Tool mit knapper Description und gutem searchHint war praktisch unfindbar.
- **Kein Batch.** Ein REST-Pack hat 15–20 Sub-Tools → 20 Roundtrips bis zur ersten echten Aktion. Beobachtetes Ergebnis: das Modell gibt vorher auf („ich kann das nicht").
- **Lexikalisch vs. LLM, nichts dazwischen.** Bei Vokabular-Mismatch („Mail verschicken" vs. `gmail_users_messages_send`) blieb nur der teure `how_do_i`-Pfad.
- **Vier überlappende Surfaces** — das Modell musste raten, welches gemeint war.

## Entscheidung

Statt `find_tools` schlauer zu machen (searchHint ins Matching, Label-Filter, Embeddings): **die Suche weglassen.** ~272 statisch registrierte Tools, Namen im Schnitt 13,6 Zeichen ⇒ eine vollständige Namensliste kostet ~1,3k Tokens. Damit ist Vollständigkeit billiger als jeder Matcher, und das Filtern macht das Modell — das kann es besser als ein Substring-Vergleich.

| Alt | Neu |
|---|---|
| `find_tools(query?, includePrimary?)` → `{tools:[{name,description,primary}], count}` | `tool_list(prefix?)` → `{count, inContext[], available[], packHints{}}` |
| `describe_tool(name)` → eine Spec | `tool_description(names[])` → `{tools[], unknown[], skipped[]}`, max. 25/Call |
| `invoke_tool(name, params)` | unverändert |

Details:

- **Zwei Buckets statt `primary`-Flag.** `inContext` = Schema liegt schon im Manifest (primary ∪ activatedDeferred, aus der gebundenen `ContextToolsApi` — die Per-Turn-Klassifikation schlägt den statischen Tool-Default). `available` = Rest. Verhindert `tool_description`-Calls auf Tools, deren Schema das Modell schon hat.
- **`prefix` statt `query`.** Prefix-Match auf den Namen, case-insensitive. Kein Fuzzy-Matching mehr — bewusst: bei sichtbarer Namensliste ist der Server-Matcher reine Fehlerquelle.
- **`packHints`.** Eine Zeile pro Multi-Tool-Pack (`<prefix>__*`), dedupliziert aus `Tool.promptHint()`. Maschinengenerierte Pack-Namen sind der einzige Fall, in dem der Name die Absicht nicht trägt (`gmail_users_messages_modify` = „als gelesen markieren", dokumentierter Fehlschlag in `ContextToolsApi:270-277`).
- **Lenient `names`.** Array ist der Kontrakt; ein Bare-String bzw. `"a, b"` wird akzeptiert (drei Zeilen Code gegen einen verlorenen Turn).
- **Fehlerkanal.** Teil-Treffer → `unknown`-Liste; löst **kein** Name auf → `ToolException` (kein leerer Erfolg, den das Modell als „existiert, hat keine Parameter" liest).

## Capability-Floor (2026-08-05, zweiter Schritt)

`ContextToolsApi.MANDATORY_TOOLS = {tool_list, tool_description}`, angewandt in `classify` **nach** Role-Gate, Profile-Gate, `remove` und `defer`:

```java
for (String name : MANDATORY_TOOLS) {
    if (dispatcher.resolve(name, ctx).isEmpty()) continue;  // nicht dispatchbar (Foot-Side) → skip
    effective.add(name); deferred.remove(name); primary.add(name);
}
```

- Immun gegen `allowedToolsRemove`/`allowedToolsDefer` **und** gegen ein Engine-`allowedTools()`, das sie vergisst. Letzteres ist der eigentliche Gewinn: der Fehler war bisher unsichtbar (Modell sagt „kann ich nicht", statt zu suchen).
- **Kein `Tool.mandatory()`-Flag.** „Was ist der Boden" ist eine Engine-Layer-Policy, keine Tool-Eigenschaft — ein Flag hätte jeden Tool-Autor eingeladen, sein Tool für essenziell zu erklären. Statt dessen eine Konstante an einer Stelle + `ContextToolsApiClassifyTest.mandatoryTools_membershipIsPinned`, der die Mitgliedschaft festnagelt.
- **Nicht im Floor:** `invoke_tool`, `how_do_i`, `manual_read` (Begründung in der Javadoc von `MANDATORY_TOOLS` und Spec §13.1).
- **Kein Verhaltensbruch heute:** kein bundled Recipe entfernt die beiden (alle `allowedToolsRemove`-Listen betreffen `client_*`/Write-Tools). Der Floor verhindert das stille Kaputtkonfigurieren später, inkl. Tenant-/Projekt-Overrides.
- **Engine-`base.add`-Zeilen bleiben** (Ford, Frankie, Trillian×2): `allowedTools()` wird auch als reine Deklaration konsumiert (`RecipeResolver:189` bildet daraus `(engineDefault ∪ add) ∖ remove`, `MagratheaWorkflowController` zeigt es an) — sie zu entfernen hätte die deklarierte Oberfläche unter-berichten lassen. Der Floor macht sie optional, nicht falsch.

### Mitgefixt: `tool_description` war nicht auf den Allow-Set gescoped

Geerbt von `describe_tool`: resolve lief über den rohen Dispatcher, also lieferte es auch Schemas von Tools, die die Engine nicht rufen darf. Solange das Tool wegkonfigurierbar war, ein Schönheitsfehler; als unabschaltbarer Boden eine Aussage. Jetzt dieselbe Sichtgrenze wie `tool_list` (`bus.invocableToolNames()`, leer = unrestricted): nicht-invokierbare Namen kommen als `unknown` zurück — kein Secret-Leak (Schemas sind keine Secrets, Invocation war immer gegated), aber ein gekäfigter Worker enumeriert nicht mehr das Tenant-Inventar, und die beiden Discovery-Tools widersprechen sich nicht mehr darüber, was existiert. Ausnahme: `MANDATORY_TOOLS` selbst bleiben immer beschreibbar, auch auf Surfaces, die ohne `classify` gebaut werden (Raw-Allow-Set, Sub-Tool-Pfade).

## Was angepasst wurde

- **Neu:** `ToolListTool`, `ToolDescriptionTool` (+ Tests), `ContextToolsApi.MANDATORY_TOOLS` + Floor in `classify` (+ 6 Tests in `ContextToolsApiClassifyTest`). **Entfernt:** `FindToolsTool`, `DescribeToolTool`, `FindToolsToolTest`.
- **Allow-Sets:** Ford, Frankie, Trillian-Control, Trillian-User.
- **Runtime-Text:** Discovery-Block (`ContextToolsApi`), Prompts (arthur, eddie, ford, trillian-control), Manuals (`tools`, `python`, `rest-tools`, `smtp-tools`, `search-tools`, `tool-installation`, `vault-secrets`, `frankie-work-target`), Recipes (`default`, `python`), `server-tools/doc_tools_overview.yaml`.
- **Javadoc/Kommentare** in vance-api/-toolpack/-shared/-brain durchgezogen (der Name stand in ~50 Kommentaren).
- **QA:** `ToolSurfaceDiscoveryProbeE2ETest` umgebaut — die Keyword-Hälfte ist obsolet, geprobt wird jetzt „in welchem Bucket listet `tool_list` das erwartete Tool" (unfiltert + mit Prefix). `EddieListEditedResourcesLlmTest`, `ToolSurfaceLintITTest` nachgezogen.
- **Tuning-Corpus** `tuning/manuals/` nachgezogen (`tools-meta.md` inhaltlich neu: Batch-Reflex statt Keyword-Reflex).

## Offen / bewusst nicht gemacht

- **`tuning/datasets/` + trainierte LoRA-Adapter sind stale** — sie kennen `find_tools`/`describe_tool`. Neu generieren, wenn der nächste Adapter-Run ansteht.
- **Historische Dokumente** (`planning/archive/`, `planning/rejected/`, `analysis/`, dated `readme/`-Audits) behalten die alten Namen — sie beschreiben den Stand ihrer Zeit.
- **Kein Embedding-/Alias-Layer** zwischen `tool_list` und `how_do_i`. Erst messen, ob der Vokabular-Mismatch bei sichtbarer Namensliste überhaupt noch auftritt.
- **Kein Label-/Safety-Filter** in `tool_list` (`read-only`, `deferred`-Marker pro Zeile). Additiv nachrüstbar, wenn das Inventar durch dynamische MCP-/REST-Packs auf 500+ wächst.
