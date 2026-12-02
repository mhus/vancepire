# Vancetope — Server Tools

> Ein **Server-Tool** ist eine konfigurierbare Instanz eines Tool-Typs, die von Engines/Recipes über ihren `name` adressiert wird. Server-Tool-Configs leben als YAML-Documents unter `server-tools/<name>.yaml` im DocumentService und werden über die Standard-Cascade (`project` → `_tenant` → `classpath:vance-defaults/server-tools/`) aufgelöst — Built-in Beans liegen darunter als zusätzlicher Fallback-Layer. Recipes referenzieren Tools per `name` oder per Label-Selektor (`@<label>`).
>
> **Storage-Refactor (Mai 2026):** Der frühere Mongo-Collection-Pfad (`server_tools` + `ServerToolDocument` als persistierte Entity + `ServerToolBootstrapService`) ist abgelöst. Implementierungs-Stand in [`readme/server-tools-config.md`](../../readme/server-tools-config.md), Migrationsplan in [`planning/archive/server-tools-to-documents.md`](../../planning/archive/server-tools-to-documents.md). Wo unten noch "Mongo" / "ServerToolDocument" steht, ist das historisch — die aktive Architektur ist Document-basiert.
>
> Siehe auch: [recipes](recipes.md) | [think-engines](think-engines.md) | [mcp-tool-routing](mcp-tool-routing.md) | [kits](kits.md)

---

## 1. Begriffe und Abgrenzung

| Begriff | Was es ist | Cardinality | Ort |
|---|---|---|---|
| **Tool-Typ** | Implementierungs-Klasse mit Logik (Java-Code, Spring-Bean `ToolFactory<T>`). Stateless, kennt nur das Schema seiner `parameters`. | wenige (5-15) | `vance-brain/.../tools/types/` |
| **Built-in Tool** | Spring-Bean, das `Tool` direkt implementiert. Code-only, keine Mongo-Persistenz, keine Konfiguration. (`whoami`, `web_search`, `process_spawn`, …) | viele | `vance-brain/.../tools/` |
| **Server-Tool** | YAML-Document unter `server-tools/<name>.yaml`. Instanziert einen Tool-Typ mit fixierter `parameters`-Konfiguration. Wird zur Laufzeit lazy zu einem `Tool`-Objekt expandiert. | viele (10-200) | `DocumentService` cascade (project / `_tenant` / classpath) |
| **Client-Tool** | `ClientTool` im `vance-foot`. Lokal ausgeführt, an Brain via WebSocket registriert. **Kein Thema dieser Spec** — siehe [mcp-tool-routing](mcp-tool-routing.md). | n pro Foot | `vance-foot/.../tools/` |

**Tool-Typen** sind selten und strukturell — ein neuer Typ ist Code-Arbeit (`McpToolFactory`, `RestToolFactory`, `DocLookupToolFactory`, …). **Server-Tools** sind viele und feature-getrieben — eine neue Server-Tool-Instanz ist Konfiguration, kein Code.

**Abgrenzung zu Built-in Tools:** Built-in Tools wie `whoami` oder `process_spawn` sind nicht parametrisch — sie haben keine Konfiguration und keinen Document-Eintrag. Sie bleiben Spring-Beans und erscheinen in der Cascade unterhalb des classpath-Resource-Layers als allerletzter Fallback.

---

## 2. Server-Tool-Config-Schema

Server-Tool-Configs sind YAML-Documents im Document-Store, gelesen vom `ServerToolLoader` und parsed in den Record `ServerToolConfig`.

```yaml
# documents/server-tools/<name>.yaml
name: my_tool             # optional, muss zum Dateinamen passen wenn gesetzt
type: mcp_server          # required, ToolFactory.typeId()
description: "…"          # required
enabled: true             # default true; false stoppt die Cascade
primary: false            # default false
labels: ["external"]      # optional
disabledSubTools: []      # optional (Multi-Tool-Packs)
defaultDeferred: false    # default false (Multi-Tool-Packs)
parameters:               # type-spezifisch (siehe §3); lazy validiert beim Lookup
  …
```

**Pflichtfelder**: `type`, `description`. `name` ergibt sich aus dem Dateinamen — wenn auch im YAML angegeben, muss er übereinstimmen (Sanity-Check beim Write). `parameters` darf leer sein, wenn der Type keine Config braucht.

**Storage**: ein `DocumentDocument` pro Tool, Path = `server-tools/<name>.yaml`. Cascade-Auflösung läuft über `DocumentService.lookupCascade(tenantId, projectId, path)` mit der bewährten Project → `_tenant` → classpath-Reihenfolge. Audit-Felder (`createdAt`/`updatedAt`/`createdBy`) leben auf dem darunterliegenden Document — die Tool-Config trägt sie nicht doppelt.

**`name`-Konvention**: lowercase-snake_case, wie bei Built-in Tools (`web_search`, `doc_how_to_arthur`). Der Recipe-Resolver matched case-sensitive.

**Carrier-Klasse `ServerToolDocument`**: existiert weiterhin als Parameter-Typ für `ToolFactory.create(...)` — ein reines POJO ohne Persistenz, mit der die Loader-Schicht ihre Config in das von Factories erwartete Format umkapselt. Nichts daran ist mehr Mongo-relevant.

---

## 3. Tool-Typen

Ein Tool-Typ ist ein Spring-Bean, der `ToolFactory` implementiert:

```java
public interface ToolFactory {
    /** Stabiler Type-Identifier — Wert von ServerToolDocument#type. */
    String typeId();

    /** JSON-Schema für ServerToolDocument#parameters (zur UI-/CLI-Validierung). */
    Map<String, Object> parametersSchema();

    /** Erzeugt ein konfiguriertes Tool aus dem Document. */
    Tool create(ServerToolDocument doc);
}
```

Built-in Types in v1 (Vorschlag, finaler Katalog wird über die Implementierungs-Aufträge gepflegt):

| Type | Zweck | `parameters` |
|---|---|---|
| `doc_lookup` | Dokument aus dem Document-Cascade-Layer als Tool exposen — LLM kann es lesen ohne `tool_list` | `{ path: "documents/how_to_arthur.md" }` |
| `mcp` | Tool-Aufruf an einen MCP-Server (server-seitig konfiguriert, nicht client-seitig) | `{ server: "jira", toolName: "search_issues" }` |
| `rest` | Generischer REST-Aufruf mit Parameter-Mapping | `{ url, method, headers, bodyTemplate, responseSchema }` |
| `prompt_template` | LLM-Aufruf mit fixiertem Prompt-Prefix; einfach zu erstellender "Mini-Agent" | `{ promptPrefix, model, modelSize }` |
| `scripted` | JavaScript-Snippet, der über den sandboxed `GraaljsScriptExecutor` läuft. Inputs werden als Top-Level-Variablen gebunden, das `vance.*`-Host-Object für Sibling-Tool-Calls ist verfügbar. Siehe §3.1. | `{ engine, inputs[], source \| scriptPath, timeoutMs }` |

### 3.1 `scripted` — Tool mit Inline-JavaScript

Ein `scripted`-Tool bündelt einen kleinen JavaScript-Body mit deklarierten Inputs. Beim Aufruf werden die Input-Werte als Top-Level-Variablen ins Script-Scope gebunden, das Script läuft im selben Sandbox-Profil wie das Built-in `execute_javascript`-Tool (kein IO, kein Threading, kein Native, statement-Limit + Wall-Clock-Timeout). Die `vance.*`-Host-API ist verfügbar — Scripts können `vance.tools.call(name, params)` für Sibling-Tool-Aufrufe nutzen.

**Konfiguration in `ServerToolDocument#parameters`:**

| Feld | Typ | Bedeutung |
|---|---|---|
| `engine` | `string` (default `javascript`) | Reserviert für spätere Engines (Python via GraalPy). Aktuell nur `javascript` erlaubt. |
| `timeoutMs` | `integer` (default `5000`, max `30000`) | Wall-Clock-Timeout pro Aufruf. |
| `inputs` | `array` (Pflicht, kann leer sein) | Liste deklarierter Tool-Inputs. Jeder Eintrag: `{ name, type, description?, required? }`. Aus `inputs` wird das LLM-sichtbare JSON-Schema des Tools generiert. |
| `source` | `string` | Inline-JavaScript-Source. Genau eines von `source` / `scriptPath` ist Pflicht. |
| `scriptPath` | `string` | Pfad eines Documents (Cascade `Project → _tenant → classpath`), das den Script-Source enthält. Wird pro Aufruf neu gelesen — Edits am Document werden ohne Tool-Reload aktiv. |

**Erlaubte `inputs[].type`-Werte:** `string`, `number`, `integer`, `boolean`, `object`, `array`. Default `required` ist `true` — wer einen optionalen Input deklariert, setzt ihn explizit. Der Input-Name `vance` ist reserviert (Host-Object).

**Return-Konvention:** Der Wert des letzten Ausdrucks im Script ist das Tool-Ergebnis. Das Tool gibt `{ value, durationMs }` an die LLM zurück; bei Script-Fehler `{ error: <ErrorClass>, message }` (analog zu `execute_javascript`).

**Beispiel `tools/add.tool.yaml`:**

```yaml
name: add_numbers
type: scripted
description: Add two numbers and return the sum.
enabled: true
parameters:
  engine: javascript
  timeoutMs: 1000
  inputs:
    - name: a
      type: number
      description: First operand
    - name: b
      type: number
      description: Second operand
  source: |
    a + b
```

**Beispiel mit `scriptPath` (separater Document-Editor, Syntax-Highlighting):**

```yaml
# tools/jira_summary.tool.yaml
name: jira_summary
type: scripted
description: Summarise a Jira ticket via the configured 'jira_get_issue' tool.
parameters:
  inputs:
    - name: ticket
      type: string
      description: Jira ticket id, e.g. ABC-123
  scriptPath: scripts/jira_summary.js
```

```javascript
// documents/scripts/jira_summary.js
const issue = vance.tools.call("jira_get_issue", { id: ticket });
({ summary: issue.summary, status: issue.status })
```

**Sicherheits-Hinweis:** `scripted`-Tools haben Zugriff auf alle Sibling-Tools, die der spawnende Process via Allow-Filter sehen würde — also dasselbe Sandbox-Profil wie `execute_javascript`. Ein bösartiges Kit kann via Script-Tool also potentiell viel anrichten. **Kit-Installation ist ein Vertrauensakt** — review den `source` / `scriptPath`-Inhalt vor dem Import wie sonst auch Configuration aus fremder Quelle.

Tool-Typen sind **immer Code** und nicht selbst über `ServerToolDocument` konfigurierbar — sonst kreiseln wir.

---

## 4. Cascade — wie ein Tool-Name aufgelöst wird

`ServerToolService.lookup(tenantId, projectId, name)` läuft analog zu `DocumentService.lookupCascade`:

```
1. Projekt-Layer:   ServerToolRepository.find(tenantId, projectId, name) — wenn projectId != "_tenant"
2. _tenant-Layer:    ServerToolRepository.find(tenantId, "_tenant",   name)
3. Built-in-Layer:  BuiltInToolRegistry.find(name)   — Spring-Bean Tool
4. Optional.empty()
```

**Erstes-Treffer-gewinnt.** Project-Override schlägt `_tenant` schlägt Built-in. Ein deaktiviertes Document (`enabled=false`) gilt als Treffer und **bricht die Cascade ab** — d.h. ein Projekt kann ein System-Tool gezielt ausknipsen, indem es ein gleichnamiges Document mit `enabled=false` anlegt. Soll das System-Tool durchschlagen, wird das Project-Document gelöscht statt deaktiviert.

**`projectId == "_tenant"`**: kollabiert die ersten beiden Schritte zu einem einzigen Read (Konsistenz mit `DocumentService.lookupCascade`).

Für Listing-Endpoints (`ServerToolService.listAll(tenantId, projectId)`) wird die Cascade outer-to-inner gemerged: Built-in → `_tenant` → Projekt. Innere Schicht überschreibt äußere **per `name`**, deaktivierte Documents werden aus dem Result entfernt.

---

## 5. Override-Semantik

Wenn ein Project-Doc ein `_tenant`-Doc oder ein Built-in mit gleichem `name` überschreibt:

- **Vollständiger Replace, kein Field-Merge.** Override-Document beschreibt das Tool komplett — sonst wird unklar, welche Felder gerade aktiv sind. Konsistent mit Recipe-Cascade (§3 in [recipes.md](recipes.md)).
- **`primary` ist explizit.** Wird im Override nicht aus der überschriebenen Quelle vererbt — `primary` muss im Project-Doc gesetzt sein. Default ist `false` (Tool ist nur via `tool_list` erreichbar). Wer ein System-Primary-Tool im Projekt zum sekundären Tool machen will, schreibt `primary=false`.
- **Labels werden ersetzt, nicht gemerged.** Override-Doc trägt die vollständige Label-Liste. Wer System-Labels behalten will, kopiert sie in das Project-Doc.
- **`type` darf wechseln.** Ein Project-Doc darf einen anderen `type` als das überschriebene `_tenant`-Doc verwenden — der Override ist konzeptuell ein neues Tool mit demselben Namen.

---

## 6. Labels und Recipe-Zuordnung

Recipes referenzieren Tools heute per Name (`allowedToolsAdd: ["web_search"]`). Mit Server-Tools kommt eine zweite Selektor-Form hinzu:

```yaml
allowedToolsAdd:
  - web_search          # by name (wie bisher)
  - "@web"              # by label — alle Tools mit Label `web` aus dem Project-Lookup
  - "@docs"
allowedToolsRemove:
  - "@destructive"
```

**Konvention**: `@`-Prefix kennzeichnet einen Label-Selektor. `@` ist in Tool-`name` nicht erlaubt, deshalb keine Kollision.

**Resolver-Zeitpunkt**: Beim Spawn eines `ThinkProcessDocument` löst `RecipeResolver.applyDefaulting` Label-Selektoren über `ServerToolService.findByLabel(tenantId, projectId, label)` zu konkreten Tool-Namen auf. Das Ergebnis wird in `ThinkProcessDocument.allowedToolsOverride` als flache Name-Liste persistiert — eingefrorener Snapshot, keine späten Re-Evaluierungen.

**Konsequenz**: Wird nach dem Spawn ein neues Tool mit demselben Label angelegt, bekommt der laufende Process es nicht. Das ist gewollt — Reproduzierbarkeit eines Spawn-Ergebnisses ist wichtiger als Live-Updates. Ausnahme ist der Worker-Pool (§15.2): Er ist keine Recipe-Forderung, sondern die Freigabe-Menge, und wird pro Turn aufgelöst.

**Built-in Tools können Labels tragen.** Der Built-in-Layer der Cascade wird beim Boot eingelesen; ein Bean kann `Set<String> labels()` auf `Tool` (Default-Methode, leeres Set) implementieren. Damit funktioniert `@web` auch ohne dass `web_search` als `ServerToolDocument` existiert.

---

## 7. Integration in den ToolDispatcher

Der bestehende `ToolDispatcher` aggregiert heute `ServerToolSource` (Built-in Beans) + `ClientToolSource`. Mit Server-Tools kommt eine dritte Quelle dazu:

```
ToolDispatcher
  ├── ConfiguredToolSource   ← ServerToolDocument (Project + _tenant)
  ├── BuiltInToolSource      ← Spring-Bean Tools  (heute "ServerToolSource")
  └── ClientToolSource       ← Foot-Tools via WebSocket
```

**Reihenfolge der Quellen** entspricht der Cascade: `ConfiguredToolSource` first-wins gegenüber `BuiltInToolSource`. Der Dispatcher fragt sie sequenziell an.

**Der heutige Spring-Bean-Sammler** wird umbenannt von `ServerToolSource` → `BuiltInToolSource`, damit der neue `ConfiguredToolSource` den frei werdenden Namen nicht erbt und semantisch klar bleibt: "configured" = aus Document, "built-in" = aus Code.

`ContextToolsApi` (Engine-Whitelist-Filter) bleibt unverändert — sie sieht nach wie vor flache Tool-Namen aus dem aufgelösten Recipe.

---

## 8. ServerToolService — API

```java
public interface ServerToolService {

    // ────────── Cascade Lookup ──────────
    Optional<Tool> lookup(String tenantId, String projectId, String name);
    List<Tool> listAll(String tenantId, String projectId);
    List<Tool> findByLabel(String tenantId, String projectId, String label);

    // ────────── CRUD im Project-Layer ──────────
    ServerToolDocument create(String tenantId, String projectId, ServerToolDocument doc);
    ServerToolDocument update(String tenantId, String projectId, String name, ServerToolDocument doc);
    void delete(String tenantId, String projectId, String name);

    // ────────── Type-Registry (read-only) ──────────
    List<ToolFactory> listTypes();
    Optional<ToolFactory> findType(String typeId);
}
```

**Datenhoheit**: `ServerToolService` ist die einzige Stelle, die `ServerToolRepository` direkt anspricht — andere Services rufen `ServerToolService` auf (siehe CLAUDE.md "Datenhoheit"). Insbesondere greift weder `RecipeResolver` noch der `ToolDispatcher` selbst auf das Repository zu.

**Caching**: v1 keine. Lookups sind Mongo-Reads pro Spawn — der Spawn-Pfad ist nicht hot genug, um einen Cache zu rechtfertigen. Wenn das Tool-Listing beim WebSocket-Connect zum Engpass wird, wird ein einfacher per-Project-LRU nachgezogen.

---

## 9. Bundled Defaults

Bundled System-Tools werden nicht mehr beim Tenant-Boot in Mongo gespiegelt. Stattdessen liegt **ein YAML pro Default-Tool** als Classpath-Resource im Brain-JAR:

```
vance-brain/src/main/resources/vance-defaults/server-tools/
   doc_getting_started.yaml
   doc_processes_overview.yaml
   doc_tools_overview.yaml
   …
```

`DocumentService.lookupCascade` zieht die Resource-Layer-Einträge automatisch ein, wenn weder `_tenant` noch das User-Project etwas zum gleichen Namen sagen. Tenant-Overrides entstehen, sobald ein Tenant explizit ein `_vance/server-tools/<name>.yaml` schreibt — danach gewinnt das Tenant-YAML. Default zurückspielen = Tenant-Document löschen.

Das frühere `ServerToolBootstrapService` ist entfallen; es gibt keinen Tenant-Seed-Schritt mehr.

**Hot-Reload**: nicht v1. Classpath-Resources sind beim Brain-Start fix. Tenant- und Project-YAMLs werden über `ServerToolRegistry.refreshOne` direkt aktualisiert — Restart ist dafür nicht nötig.

---

## 10. Verhältnis zu MCP-Tool-Routing

[mcp-tool-routing.md](mcp-tool-routing.md) beschreibt, wann ein Tool **server-seitig** vs. **client-seitig** ausgeführt wird. Server-Tools fallen klar in den Server-Bucket: ihr Code läuft im Brain. Ein MCP-Server, der nur lokal vom Foot erreichbar ist (z.B. `chrome-devtools`-MCP), bleibt ein **Client-Tool** und gehört nicht in `ServerToolDocument`.

Ein Brain-erreichbarer MCP-Server mit OAuth-Login (`type: mcp_server`, `auth.type: oauth`) — Discovery, Selbstregistrierung, Login-Scope `user|project|tenant`, Anmelden aus dem Settings-Bereich Server-Tools — steht in mcp-client-oauth.md.

Die saubere Trennung:

| Wo läuft die Logik | Wo wird konfiguriert |
|---|---|
| Brain-Prozess (incl. Brain-erreichbare MCP-Server) | `ServerToolDocument` (diese Spec) |
| Foot-Prozess (lokale Files, lokale MCP-Server, Browser, IDE) | `ClientToolService` im Foot, registriert per WebSocket |

---

## 11. Out of Scope (v1)

- **Per-User-Tools.** Tools sind project-scoped, nicht user-scoped. Das deckt die heutigen Use-Cases ab und vermeidet einen vierten Cascade-Layer.
- **Tool-Versionierung.** Es gibt kein History-Doc; Updates überschreiben in-place (`@Version` schützt nur vor Concurrent-Writes). Auditing kommt mit dem allgemeinen Audit-System, nicht hier.
- **Per-Tool Quota / Rate-Limit.** Cross-Tool Quotas laufen weiter über `LlmResourceService` und `CredentialService` — nicht hier.
- ~~**UI für Tool-Konfiguration.**~~ Überholt: der Settings-Bereich **Server-Tools** (Kind `vance-server-tool`, [settings-panel.md](settings-panel.md) §3.1) editiert alle Typen (JSON-Parameter), MCP-Server mit eigenem Formular und Login (mcp-client-oauth.md §6), zeigt geerbte Tools (Mandant, mitgeliefert) und überschreibt sie per Kopie. `ServerToolDocKindHandler` prüft das Dokument wie die Admin-REST (Loader-Parse, bekannter Typ). Tool-Templates liegen im Projekt/Mandant-Tab neben den Kits.
- **Live-Re-Evaluierung von Label-Selektoren** in laufenden Processes (siehe §6).
- **Per-Process Tool-Override.** Es gibt heute `ThinkProcessDocument.allowedToolsOverride` — diese Spec ändert daran nichts. Wer eine fest definierte Tool-Liste pro Process will, nutzt diesen Mechanismus weiter.

---

## 12. Migration der bestehenden Code-Tools

Für den Übergang gilt:

1. **Alle bestehenden Spring-Bean-Tools bleiben Built-in** und werden über den Built-in-Layer aufgelöst. Kein Forced Migration zu `ServerToolDocument`.
2. **`ServerToolSource` wird in `BuiltInToolSource` umbenannt** (siehe §7).
3. **Der neue `ConfiguredToolSource` + `ServerToolService` + `ServerToolRepository` + `ServerToolDocument` wird in `vance-shared` (Document/Repository) und `vance-brain` (Service, Source, Factories) angelegt** — analog zur DocumentService-Aufteilung.
4. **`server-tools.yaml`-Bootstrap** legt die Default-`_tenant`-Tools an (Doc-Lookups für die `documents/how_to_*.md`-Resources, eventuell pre-konfigurierte MCP-Stubs).
5. **Recipes-YAML wird nicht angefasst** — bestehende `allowedToolsAdd / allowedToolsRemove`-Listen funktionieren unverändert. Label-Selektoren (`@<label>`) werden additiv ergänzt, wo sinnvoll.

Zeitpunkt der Migration einzelner Built-in Tools nach `ServerToolDocument`: nur, wenn sie tatsächlich konfigurierbar werden müssen. Keine Massen-Migration „weil's geht".

---

## 13. Discovery-Surface — wie die LLM sekundäre Tools findet

Primary-Tools stehen mit vollem Schema in jedem Turn im Manifest; deferred/sekundäre Tools nicht. Der Weg dorthin sind drei Meta-Tools (`vance-brain/.../tools/builtins/`, alle `primary=true`, `read-only`, `contributesPrak=false`) plus ein passiver Prompt-Block:

| Surface | Was es liefert |
|---|---|
| **Discovery-Block** (passiv, kein Tool) | `ContextToolsApi.discoveryBlockMarkdown()` rendert die deferred Tools des Allow-Sets **namentlich, eine Zeile pro Familie** (`ToolFamily`), gruppiert nach Pack-Prefix mit einem `promptHint` pro Pack; nur eine Familie mit einem einzigen Tool trägt zusätzlich ihren `searchHint`. Bei mehreren hundert Tools kostete eine Zeile mit Hint je Tool mehr als die gesparten Schemas. Namen sind also **im Context**, nur die Schemas nicht. |
| **`tool_list(prefix?)`** | Namen **aller** aufrufbaren Tools, ohne Descriptions: `inContext` (Schema liegt schon im Manifest) und `available` (aufrufbar, Schema auf Anfrage), plus `packHints` — eine Nutzungszeile pro Multi-Tool-Pack (`<prefix>__*`). `prefix` filtert case-insensitive auf Namens-Prefix. |
| **`tool_description(names)`** | Description + `paramsSchema` für eine **Liste** von Namen (max. 25 pro Call; Überhang landet in `skipped`). Aktiviert deferred Tools per `ThinkProcessService.activateDeferredTool` — ab dem nächsten Turn stehen sie im Primary-Manifest (bis der Decay-TTL ohne Nutzung abläuft). Unbekannte Namen kommen in `unknown`; löst **kein** Name auf, ist es ein Fehler. |
| **`invoke_tool(name, params)`** | Named-Call-Indirection über die gebundene `ContextToolsApi` — dieselbe Allow-Set-/Rollen-/Profile-Prüfung wie ein direkter Tool-Call. Für den Regelfall unnötig: Aktivierung läuft über `tool_description`. **Kein Direkt-Call auf nicht im Manifest stehende Namen (2026-09-12):** Endpoints mit eingeschränkter Tool-Call-Dekodierung (beobachtet: GLM-5.3-verda via vLLM) verwerfen Calls auf Namen außerhalb des `tools`-Arrays im Streaming **still** — die Engine sieht eine leere Antwort und der Turn stirbt. Der Prompt-Block (Discovery + Demoted) schreibt deshalb Activate-First: `tool_description(names=[…])`, Call sobald das Tool im Manifest steht. Auf durchlässigen Endpoints (Ollama, Anthropic) kostet das einen Extra-Roundtrip beim Erstmgebrauch — bewusst eingetauscht gegen Turns, die nirgends sterben. |

### 13.1 Capability-Floor — `tool_list` + `tool_description` sind nicht wegkonfigurierbar

`ContextToolsApi.MANDATORY_TOOLS` = `{tool_list, tool_description}`. `classify` zwingt diese beiden **nach** Role-Gate, Profile-Gate, `allowedToolsRemove` und `allowedToolsDefer` in den Primary-Bucket — und fügt sie einem Engine-`allowedTools()` hinzu, das sie nicht listet.

**Warum hart:** Die beiden sind der Ausgang aus einem schlanken Manifest. Ein Recipe (oder der Allow-Set einer neuen Engine), das sie wegnimmt, produziert keinen Fehler, sondern ein Modell, das „das kann ich nicht" antwortet, während das Tool im Dispatcher steht. Dieser Failure-Mode ist in Logs unsichtbar und in Vertrauen teuer; der Floor kostet zwei kleine Schemas (~150 Tokens).

**Der Floor gibt Discovery, nicht Zugriff.** Beide Tools sind auf `invocableToolNames()` gescoped — eine eng gekäfigte Vogon-Phase mit Allow-Set `{doc_write}` sieht durch `tool_list` genau `doc_write`, und `tool_description` beschreibt nichts außerhalb dieses Käfigs (nicht-invokierbare Namen kommen als `unknown` zurück; die Discovery-Pair selbst bleibt immer beschreibbar). Der Allow-Set bleibt die Autorität darüber, was aufrufbar ist.

**Bewusst nicht im Floor:** `invoke_tool` (deferred Tools sind direkt aufrufbar → Convenience, und seine Präsenz verleitet Modelle dazu, jeden Call zu wrappen), `how_do_i` (braucht Recipe + LLM-Creds, darf legitim fehlen), `manual_read` (hängt an existierenden Manuals). Erweitern ist eine Policy-Entscheidung — `ContextToolsApiClassifyTest` nagelt die Mitgliedschaft fest, damit sie nicht still driftet.

Engines dürfen die Namen weiter selbst deklarieren (Ford, Frankie, Trillian tun das): `allowedTools()` wird auch als reine Deklaration gelesen — `RecipeResolver` bildet daraus `(engineDefault ∪ add) ∖ remove`, der Magrathea-Controller zeigt es an. Der Floor macht die Deklaration optional, nicht falsch.

Ergänzend, aber **kein** Ersatz: `how_do_i` ([how-do-i](how-do-i.md)) beantwortet Intent-Fragen semantisch (LLM-Call über Manuals + Skills + Non-Primary-Tool-Karten). `tool_list` beantwortet die deterministische Frage „was existiert".

**Designentscheidung (2026-08-05).** `tool_list`/`tool_description` haben `find_tools`/`describe_tool` **ersetzt** (keine Aliase). Begründung:

- **Namen statt Substring-Suche.** ~272 statisch registrierte Tool-Namen kosten ~1,3k Tokens — billiger als der alte Discovery-Block mit searchHints und vollständig. Der alte Matcher suchte per Substring über `name` + `description` und ignorierte `searchHint` komplett; ein Tool mit knapper Description war faktisch unfindbar. Sichtbare Namen filtert das Modell besser als ein Server-Matcher.
- **Batch statt N Roundtrips.** Ein REST-Pack hat 15–20 Sub-Tools; einzeln beschrieben sind das 20 Roundtrips, bevor die LLM handeln kann — in der Praxis endet das in „ich kann das nicht" statt in einem Tool-Call.
- **Pack-Hints statt Pack-Descriptions.** Maschinengenerierte Namen (`gmail_users_messages_modify` = „Mail als gelesen markieren") sind der eine Fall, in dem der Name die Absicht nicht trägt. Eine Hint-Zeile pro Pack kostet eine Zeile statt einer Description pro Sub-Tool.

### 13.2 Empty-Response-Detection — der Proof für den stillen Phantom-Drop

Activate-First (§13) verhindert den bekanntesten Fall. Die Detection fängt ein, was trotzdem durchgeht: Ein Modell nennt einen Tool-Namen **außerhalb** des `tools`-Arrays — der Call wird nie dekodiert, und auf Drop-Endpoints stirbt der Turn still (§13, `invoke_tool`). Ein falscher Tool-Call ist immer ein Fehler, der zu fixen ist; der Name selbst kommt aber **nie als Daten** beim Server an. Die Evidenz-Rekonstruktion läuft deshalb im Resilient-Layer, wo der vollständige `ChatRequest` noch existiert:

1. **Feuer-Punkt:** Beide Resilient-Modelle (sync + streaming) feuern nach Erschöpfung der Empty-Retries den Request an den `EmptyResponseDiagnosticSink` — **nie** bei `finish=LENGTH` (deterministische Wand, kein Evidence), **genau einmal** pro logischem Call (Fire-Once-Guard in `AiModelService.createChat`, weil Chained-Setups die Layer schachteln).
2. **Kandidaten-Diff:** Die Diagnose (`EmptyResponseDiagnosticService`) tokenisiert den Konversationstext und schneidet ihn gegen die Built-in-Inventar-Namen und das tatsächlich angebotene `tools`-Array — ein Name, der im Text steht, aber nicht angeboten wurde, ist der Phantom-Kandidat. `origin` klassifiziert die Herkunft: `prompt` (Recipe/Prompt lehrt ein Tool ohne `allowedToolsAdd`), `user` (User-Wunsch außerhalb der Surface), `context` (Historie).
3. **Reporting:** Megadodo bekommt **immer** eine WARN-Zeile (`llm.diagnostic`, siehe [megadodo-system](megadodo-system.md) §3.2) — Phantom wie Blank; Fook nur fürs Phantom und durch ein Dedup-Gate (fook-service §8.1).

Warum die Diagnose nicht im Engine-Code sitzt: Die Engines sehen nur die leere Antwort — der Request ist ihr Interface hinaus. Die Detection gehört dorthin, wo der Fehler sichtbar wird, nicht dorthin, wo er vermutet wird.

## 14. Tool-Surface-Budget — Endpoint-Grenze und Schema-Tokens

OpenAI-Wire-Endpoints validieren die Länge des `tools`-Arrays, **bevor** das Modell etwas sieht. Ein zu großes Manifest kommt als HTTP 400 zurück:

```
Invalid 'tools': array too long. Expected an array with maximum length 128,
but got an array with length 163 instead.   (code=array_above_max_length)
```

Keine Tokens verbraucht, keine Inferenz — und jeder weitere Chain-Eintrag hinter demselben Endpoint antwortet identisch. Die Grenze ist damit eine Eigenschaft des **Endpoints**, nicht des Modells: ein Gateway (Cortecs, OpenRouter, vLLM) erzwingt sie für alle Modelle, die es bedient.

Daraus folgt eine Anforderung, die es vorher nicht gab: `primary` war eine *Menge* (alles, was primary war, passte), jetzt braucht es eine *Reihenfolge*. Und weil Wichtigkeit aufgabenabhängig ist (im Workspace zählen `file_*`/`exec_*`, bei Dokumentarbeit `doc_*`), lässt sie sich nicht statisch festschreiben.
**Desktop-Session-Surface:** Eine Desktop-Session (`?profile=desktop`, Facelift-App) registriert neben den UI-State-Tools bis zu **14 zusätzliche Agent-Tools** (`client_file_*` ×9, `client_exec_*` ×5, [desktop-agent-tools](desktop-agent-tools.md) §4.1). Die Familien-Demotion rechnet damit: Demotions-Einheit ist das erste `_`-Segment, also **eine** `client`-Familie — UI-State- und Agent-Tools werden gemeinsam demotiert, nie einzeln. Das Budget einer Desktop-Session entspricht damit einer Foot-Session (derselbe `client`-Familienblock), die Grenze wird nicht durch die Desktop-App gesprengt.


### 14.1 Wo die Grenze steht

`maxTools` im Modell-Katalog — Provider-Default in `_provider.yaml`, per-Modell-Override im Modell-Document:

| Ort | Bedeutung |
|---|---|
| `_vance/model/<instance>/_provider.yaml` → `maxTools: 128` | Default für jedes Modell dieser Instanz. Bundled für `openai` gesetzt. |
| `_vance/model/<instance>/<slug>.yaml` → `maxTools: 64` | Override für ein Modell. |
| `maxTools: 0` im Modell-Document | Explizit „dieses Modell hat keine Grenze" — unterdrückt den Provider-Default (gleiche Konvention wie eine leere `unsupportedParams`-Liste). |
| Feld fehlt überall | Keine bekannte Anzahl-Grenze (Anthropic heute); es wirkt nur das Token-Budget (unten). |

**Der Sidecar hängt am Instanz-Namen, nicht am `wireType`.** `ModelCatalog.providerSpec` schlägt `_provider.yaml` unter dem Verzeichnis `<instance>` nach. Eine Gateway-Instanz `cortecs` erbt den gebundelten `openai`-Default deshalb **nicht** — die Grenze steht in ihrem eigenen `_vance/model/cortecs/_provider.yaml`. Das ist gewollt: die Zahl ist eine Eigenschaft des Endpoints, und ein Gateway ist ein anderer Endpoint als OpenAI, auch wenn es dasselbe Wire-Format spricht.

Das gebundelte `cortecs`-Sidecar setzt aus demselben Grund **kein** `maxTools`: welche Grenze dieses Gateway durchsetzt, ist ungemessen. Eine erfundene Zahl verkleinerte die Tool-Surface still, eine fehlende lässt `ObservedToolLimitRegistry` das echte Limit aus der ersten Ablehnung lernen. Das Sidecar trägt dort nur den `wireType` (siehe [llm-resource-management](llm-resource-management.md) §3).

**Nie aus Auto-Discovery.** Kein Listing-Endpoint nennt die Zahl — sie ist eine API-Grenze, keine Beobachtung, also Manual-Layer wie Pricing.

**Minimum über die Chain.** Das Manifest wird einmal pro Turn gebaut, der Resilient-Layer wandert danach ggf. zum Fallback. `ToolBudgetService` nimmt deshalb `min` über Primary + alle `fallbackModels`; ein Budget, das nur den ersten Eintrag kennt, produziert ein Manifest, das der Fallback ablehnen muss.

**Selbstkorrektur bei Drift.** Lehnt ein Endpoint trotzdem ab, lernt `ObservedToolLimitRegistry` die Zahl aus der Fehlermeldung (per Pod, in-memory) und der nächste Turn schneidet passend. Der Resilient-Layer schaltet in diesem Fall **nicht** die Chain weiter — dieselbe Request-Form scheitert überall gleich — sondern bricht mit klarer Meldung ab. Die dauerhafte Korrektur ist `maxTools:` im Katalog; die WARN-Zeile sagt das.

### 14.2 Was beschnitten wird

`ContextToolsApi.classify` beendet die Bucket-Entscheidung mit einer Budget-Stufe (`ToolTriage`): passt `primary ∪ activated` nicht ins Budget, wandern **ganze Tool-Familien** nach deferred.

Es gibt zwei Budgets, eine Familie muss in beide passen:

| Budget | Quelle | Zählt |
|---|---|---|
| Anzahl | `maxTools` des Endpoints (§14.1) minus Reserve | Tools im Array |
| Schema-Tokens | `vance.tools.budget.max-schema-tokens` (Default `20000`, `0` = aus) | geschätzte Tokens aus Name, Description und Parameter-Schema (4 Zeichen je Token) |

Das Token-Budget ist weich und unabhängig davon, was der Endpoint annimmt: bei einigen hundert Tools kosten allein die Schemas zehntausende Tokens je Call. Es greift auch ohne bekanntes `maxTools`, aber nur für Engines, die mit deferred Tools umgehen können (`ThinkEngine.supportsDeferredTools()`: sie nennen die deferred Tools im Prompt und laden die Fläche nach einer Aktivierung neu — Arthur, Eddie, Ford, Frankie, Hactar, Marvin, Vogon, Nutrimat). Für alle anderen gilt nur die Anzahl-Grenze des Endpoints.

Was das Token-Budget nicht herausnimmt: der Floor (§13.1), Tools, die die Engine-Prompts voraussetzen (`ToolTriage.ESSENTIAL`: Dokument lesen/schreiben/editieren, `how_do_i`, `manual_read`, `invoke_tool`, Prozess-Spawn/-Status, `skill_activate`, `tool_result_read`), und was das Recipe per `allowedToolsKeep`/`allowedToolsAdd` nennt. **Aktivierungen** haben ein eigenes Kontingent in Höhe des Budgets, damit sie nicht verdrängen, was das Recipe hält; die jüngste Aktivierung bleibt unabhängig von ihrer Größe (sonst aktiviert das Modell sie immer wieder). Ein Tool, das zwar ohnehin primary ist, aber vom Modell angefragt wurde (`tool_description`), zählt ebenfalls als Aktivierung und kann ein demotiertes Tool zurückholen. Die Anzahl-Grenze gilt für alle.

**Engine-Rollen greifen auf jedem Klassifizierungspfad (Fix 2026-10).** Unbeschränkte Engines (`allowedTools()` leer, der Ford-Default) materialisieren ihre Basis seit dem Fix **vor** allen Sonderwegen aus dem vollen Dispatcher-Universum — **role-gefiltert**. Vorher sprang `classify` bei leerer Basis + leerem Filter auf einen „unrestricted"-Marker-Frühpfad, dessen per-Tool-`primary()`-Fallback (`visibleResolved`, `budgetUnrestricted`) die `requiresEngineRoles`-Prüfung übersprang: jede unbeschränkte Engine sah sämtliche role-gefährteten Familien (`hactar_*`, `wowbagger_*`, `trillian_*`, `cross_process_create`, Agrajag-Health-Writer …). Live beobachtet als ein Hactar-Operator `cross_process_create` (role-gefährt auf `trillian-user`) rief und der Spawn mangels Params kollabierte. Der Marker-Frühpfad ist entfernt — Materialisierung kostet heute ein `resolveAll` pro Turn (Map-Lookups), dafür gilt §7b wörtlich: Rollen-zugehörigkeit ist eine Eigenschaft der Engine-Identität, nicht des Klassifizierungsmodus. Reihenfolge — grobe Klasse zuerst, gemessene Nachfrage nur innerhalb einer Klasse:

| Klasse | Quelle |
|---|---|
| mandatory | `MANDATORY_TOOLS` (§13.1); nie demotierbar |
| aktiviert | `activatedDeferredTools` des Process — beobachtete Aufgabenform statt Vorhersage |
| `allowedToolsKeep` | Recipe: „wichtig" |
| `allowedToolsAdd` | Recipe: namentliche Promotion |
| Built-in | handgeschriebene Server-Tools |
| Pack | `<pack>__<op>` (REST/MCP/IMAP) — kommen in Bulk pro verbundenem Konto |
| `allowedToolsDropFirst` | Recipe: „weniger wichtig" |

- **Familie = Demotions-Einheit** (`ToolFamily`): Pack-Prefix vor `__`, sonst das erste `_`-Segment. Ein halb sichtbares Pack ist der schlechteste Zustand — das Modell fängt an und läuft in die Wand.
- **Ein namentlicher Hinweis schneidet ein Tool aus seiner Familie heraus.** `doc_note_add` in `allowedToolsDropFirst` trennt es von `doc_*`, statt die ganze Familie mitzunehmen. Ein Eintrag darf auch ein Prefix-Muster sein (`doc_*`), um eine Gruppe ohne 40 Namen zu ranken.
- **Reihenfolge entscheidet Mitgliedschaft, nicht Sortierung.** Das gesendete Array bleibt alphabetisch (`visibleResolved`) — das ist die Cache-Prefix-Stabilität.
- **Reserve.** `vance.tools.budget.external-reserve` (Default 1) hält den Slot für das Engine-Action-Tool frei, das **außerhalb** der Klassifikation an die Spec-Liste gehängt wird (`StructuredActionEngine`) — bei 128 klassifizierten Tools wären es sonst 129 auf der Leitung. `activation-headroom` ist **0**: jeder Pfad, der das Manifest nach der Klassifikation vergrößert, läuft erneut durch die Triage — eine `tool_description`-Aktivierung, weil `tools()` neu klassifiziert, und `withAdditional` (Skill-Tools), weil es explizit nachjustiert. Ein stehendes Polster würde nur Fähigkeit ohne Gegenwert im Discovery-Block parken. `max-activated-tools` (Default 40) verhindert, dass ein langer Process das Manifest mit Aktivierungen füllt.
- **Nachträgliche Erweiterung wird nachjustiert.** `ContextToolsApi.withAdditional` (Skill-Tools) ist die einzige Stelle, die primary *nach* dem Schnitt vergrößert. Sie führt die Triage auf der vereinigten Menge erneut aus und rankt die neuen Tools als „keep" — ein Skill ist explizit aktiv, also schlagen seine Tools das, was das Recipe ohnehin nur als Default im Manifest hatte. Dafür trägt die Surface den Budget-Kontext (`withBudget`) mit sich.
- **Floor > Budget** ist ein Konfigurationsfehler und wirft `ToolBudgetException`, statt still den Ausgang wegzuschneiden.

### 14.3 Nichts verschwindet

Demotierte Tools bleiben im Allow-Set, behalten ihre Discovery-Zeile und sind direkt aufrufbar (Auto-Aktivierung beim ersten Call). Der Preis einer falschen Triage-Entscheidung ist **ein Roundtrip, keine Fähigkeit** — deshalb darf die Regel grob und erklärbar sein. Jede Demotion wird geloggt (INFO mit Familien + Zahlen, TRACE mit jedem Tool-Namen in Demotions-Reihenfolge); ein still abgeschnittenes Manifest liest sich für das Modell wie „existiert nicht".

**Der Discovery-Block ist deshalb zweigeteilt** — und das ist keine Kosmetik, sondern die Bedingung dafür, dass §14.2's alphabetisches Array überhaupt etwas nützt:

| Hälfte | Inhalt | Wo sie gerendert wird |
|---|---|---|
| `discoveryBlockMarkdown()` | deferred **minus** die diese Runde Demotierten | im **statischen** System-Prefix, hinter dem Prompt-Cache-Marker |
| `demotedDiscoveryBlockMarkdown()` | genau die diese Runde Demotierten | in einer **eigenen dynamischen** System-Message hinter dem Marker |

Die Mitgliedschaft in der zweiten Hälfte folgt Aktivierungs-Recency und gemessener Nachfrage (§14.4), ändert sich also **zwischen Turns**. Stünde sie im cache-verankerten Prefix, kostete jede Verschiebung des Rankings ein vollständiges Neulesen von Engine-Prompt + Recipe-Prefix + Manual-Hooks — also genau die Eigenschaft, für die das Tool-Array alphabetisch sortiert wird. Das war real: die demotierten Namen lagen im statischen Prefix und brachen den Cache bei jeder Turn-Änderung.

Die zweite Hälfte ist **leer im Normalfall** (das Budget schneidet nichts), und ihr Header sagt dem Modell ausdrücklich, dass ein Aufruf beim Namen trotzdem funktioniert — die Engine aktiviert das Tool beim ersten Gebrauch.

### 14.4 Messdaten

Zwei Uhren, strikt getrennt:

- **Aktivierungs-Recency** pro Process (`activatedDeferredTools`, Zeitstempel) — das starke Signal, kostenlos, kein Leaken zwischen Nutzern.
- **Cross-Session-Nachfrage** pro Projekt **und Rolle** (`tool_usage_stats`, `ToolUsageService`): Schlüssel ist `(tenantId, projectId, recipeName, toolName)`, wobei `recipeName` auf den Engine-Namen zurückfällt, wenn ein Process kein Recipe trägt. Rollen-scoped, weil Nachfrage rollenspezifisch ist — ein Coding-Worker mit 153 `file_read` sagt nichts darüber, was der Chat-Orchestrator im selben Projekt braucht; ein gemeinsamer Pool ließe den fleißigsten Worker das Ranking aller anderen erziehen. Gezählt werden `calls` (erfolgreiche Aufrufe) **und** `discoveryHits` (`tool_description`-Lookups). Nur Aufrufe zu zählen wäre selbstverstärkend — was demotiert ist, wird seltener gerufen und bliebe demotiert; die Discovery-Nachfrage steht vor der Hürde und ist das ehrlichere Signal. **Nicht** gezählt wird die delegierte Hälfte eines Wrapper-Calls (`file_read` → `client_file_read`): das ist eine mechanische Folge, keine zweite Nachfrage — dafür trägt `ToolInvocationListener` eigene `beforeDelegate`/`afterDelegate`-Hooks, die per Default wie die normalen wirken (Progress-Pings bleiben) und nur vom Zähler stillgelegt werden. Eigene Collection, nicht Micrometer: Tool-Name als Metrik-Tag ist über ~340 Tools grenzwertig, und Prometheus-Daten sind aus dem Brain nicht abfragbar. **Sichtbar** im Insights-Tab „Tool Usage" (`GET /brain/{tenant}/admin/projects/{project}/insights/tool-usage`) — pro Rolle eine Tabelle mit Calls, Discovery-Lookups und letzter Nutzung; read-only, weil die Zahlen Folge des Agenten-Verhaltens sind und nichts zu konfigurieren ist.

  **Keine Retention, und das ist ein Verzicht, kein Versäumnis.** Nichts löscht eine Zeile — auch nicht für ein `_user_<login>`-Projekt, dessen Nutzer weg ist. Die Kardinalität ist `(tenant × projekt × recipe × tool)`, beide Repository-Queries laufen über den Unique-Index, eine alte Zeile kostet also Speicher, nicht Query-Zeit; und eine Zeile, die nie wieder geschrieben wird, hört von selbst auf, das Ranking zu beeinflussen, weil die Ordnung vergleichend ist. Vor allem: es gibt im Baum **keinen Projekt-Lösch-Pfad**, ein TTL hier wäre also die einzige Aufräum-Regel in einem System, das sonst keine hat. Kommt eine, gehört das Beschneiden dieser Collection dort hinein.

### 14.5 Turn-Stabilität der Fläche

§14.2 sortiert das Array alphabetisch und §14.3 teilt den Discovery-Block — aber Sortierung und Block-Layout allein stabilisieren den Token-Strom nicht: **Mitgliedschafts-Änderungen busten den Präfix**. Der OpenAI-Wire cacht implizit, blockweise über den Token-Strom ab Position 0 — `tools`-Array zuerst, dann Messages. Weicht der Anfang ab, ist der ganze Cache weg, egal wie identisch der Rest ist (live gegen Cortecs gemessen: identischer Prompt → 2048 von 2176 Tokens gecacht; gleicher Prompt mit ~14 abweichenden Anfangs-Tokens → 0). Drei Regeln machen die Fläche deshalb turn-stabil:

- **Demand-Ranking friert pro Process** (`ToolBudgetService.frozenDemand`): Der Demand-Snapshot wird pro `(tenant, processId, role)` bei der ersten Fläche des Processes gepinnt. Demand-Zähler mutieren nach jedem Tool-Call und brechen nur Ties *innerhalb* einer Klasse — aber genau die Tie-Breaks entscheiden, welche Familien der Schnitt demotet. Pro Turn neu zu ranken flippt das demotierte Set daher Turn für Turn, und jeder Flip verschiebt alphabetische Positionen im Array. Live bleiben: Limit (Limit-Learn ist ein Neu-Frier-Grund), Aktivierungs-Recency (Wachstum), der Mode-Filter (Plan-Mode-Übergänge ändern die Fläche legitim). Ein neuer Process sampelt frisch — langlebige Nachfrage formt neue Spawns weiterhin.
- **Pack-Materialisierung ist deklariert, nicht getaktet** (`ServerToolRegistry.ResolvedTool`): Das materialisierte Pack-Listing wird pro `(Config, User-Scope)` 60 s gecacht; ein Materialisierungs-Fehler liefert die letzte gute Liste statt die Fläche still zu verkleinern — die Fläche ist eine Deklaration, kein Liveness-Probe. Ein Pack, das nie materialisierte, fällt wie bisher per Fail-Open raus.
- **Drift ist messbar** (`llm_traces`): Jeder Round-Trip trägt `toolsCount` + `toolsBytes` auf der ersten Zeile des Turns — gleichbleibende Fläche ⇒ gleichbleibende Zahlen, Drift liest sich als Änderung. Die Verifikationsmetrik ist `cacheReadTokens` im Usage-Ledger: zwei konsekutive Turns desselben Processes mit stabiler Fläche müssen cachen.

Verblieben offen: Health-Suffixe an Tool-Beschreibungen (`primaryAsLc4j` + `ToolHealthService`) ändern Schemas mid-process — sie in den dynamischen Discovery-Block zu verschieben ist der verbleibende Schritt zur vollständigen Turn-Stabilität (Track in `planning/archive/tool-surface-stability.md`, B4).

## 15. Freigabe per Label — der Worker-Pool

Die Worker-Engines (Ford, Frankie, und was von Frankie erbt) sind Arbeitstiere: Sie sollen jedes Tool erreichen, das für Task-Arbeit taugt. Bis 2026-10 trug jede Engine dafür eine Namensliste, und ein Tool außerhalb dieser Liste existierte für den Worker nicht — weder im Manifest noch deferred, auch `tool_list` und `tool_description` reichten nicht hinüber. Jedes neue Tool musste in jeder Engine und jedem Recipe nachgetragen werden. Der Fehlschlag war still: `setting_get` stand in Fords Liste, fehlte in Frankies, und ein Coding-Worker entschlüsselte das HIDDEN-Setting deshalb selbst aus Mongo, statt das Tool zu rufen; `execute_javascript` fehlte beiden.

### 15.1 Die Entscheidung liegt beim Tool

Jedes eingebaute Tool trägt **genau eine** Freigabe-Entscheidung als Label (`ToolLabels` im `vance-toolpack`):

| Label | Bedeutung |
|---|---|
| `worker` | für Worker freigegeben — der Default für Task-Arbeit (Dokumente, Kinds, Apps, Dateien, Exec, Scripting, Recherche, Medien, Prozess-Spawn) |
| `operator` | bewusst **nicht** für Worker: Setup-, Admin- und Authoring-Flächen — `setting_set`, `vault_secret_*`, `ai_models_discover`, Kit-Lifecycle (`kit_install`/`apply`/`update`/…, lesend bleiben `kit_list`/`kit_status`), Hooks, Scheduler, Events, `tool_template_*`, UI-Branding, Permission-Tools, `doc_lock_*` (eine Sperre gegen die KI darf die KI nicht lösen), `doc_purge`, `project_create` |
| `internal` | gehört einer Engine und ist außerhalb bedeutungslos — Trillians Session-/Task-/User-Tools, Agrajags Health-/Probe-Tools, `hactar_*`/`marvin_*`/`wowbagger_*` (Steuerung *dieses* Prozesses), Frankies `todo_*`, Arthurs `respond`, Eddies Hub-Navigation. Die eigene Engine erreicht sie per Name in ihrer Allow-Set oder per Rollen-Gate |

**Warum am Tool und nicht an der Engine:** Wer ein Tool schreibt, weiß, ob es für Worker taugt — die Engine weiß es nicht. Mit dem Label wird einmal entschieden, dort wo das Wissen liegt; Engines und Recipes konsumieren die Menge, statt jedes Tool zu bewerten. Das passt zur Addon-Regel: ein Addon-Tool kommt zu den Workern, ohne dass der Kern es kennt.

**Warum Opt-in statt offener Pool:** Ein offener Default („alles außer…“) gäbe jedes neue Admin-/Creator-Tool still an jeden Worker weiter. Die Freigabe ist eine bewusste Aussage des Autors.

**Die Entscheidung ist Pflicht.** `ToolReleaseDecisionTest` (im Dev-Bundle `vance-brain-community`, dem einzigen Modul mit Brain und allen Addons auf einem Classpath) scannt alle `@Component`-Tools und verlangt genau eines der drei Labels. Ein neues Tool ohne Entscheidung bricht den Build — es kann weder still unsichtbar bleiben noch still durchrutschen. Factory-Tools aus Operator-Konfiguration (MCP-/REST-Packs, SMTP/IMAP, scripted, doc-lookup) tragen die konfigurierten Labels und sind nicht im Scope; ein Operator gibt ein Pack-Tool für Worker frei, indem er ihm das Label `worker` gibt.

Das Label ist **keine Berechtigung**: Jeder Call wird weiterhin gegen die Grants des Aufrufers geprüft. Es sagt nur, ob das Tool auf der Fläche eines Workers erscheint.

**Label-Vokabular.** Neben der Freigabe-Entscheidung tragen Tools **Wirkungs-Labels** (`read-only`, `write`, `executive`, `side-effect` — `read-only` bestimmt zusätzlich `Tool.safety()`) und **Familien-/Domänen-Labels** (`document`, `calendar`, `gtd`, `settings`, …). Die Labels, auf die Laufzeit-Code selektiert, stehen als Konstanten in `ToolLabels`. Beim Aufräumen 2026-10 vereinheitlicht: `read` → `read-only` (Tools, die eine Datei anlegen — `scribble_ocr`, Scribble-PDF-Export — wurden `write`), `documents` → `document`; das Zielgruppen-Label `eddie` (172 Tools, von niemandem ausgewertet) ist entfernt — es gibt genau ein Zielgruppen-Konzept, die Freigabe-Entscheidung. `prakLabels()` ist ein eigenes Vokabular (Domänen für Prak-Insights) und davon unberührt.

**Selektoren müssen treffen.** `RecipeLabelSelectorTest` (ebenfalls `vance-brain-community`) prüft, dass jeder `"@label"`-Selektor in einem gebündelten Recipe mindestens ein eingebautes Tool trifft — ein unbekannter Selektor expandiert sonst still zu nichts, und ein Tippfehler oder ein umbenanntes Label hebelte ein `allowedToolsRemove` unbemerkt aus. Ausgenommen sind Labels, die erst zur Laufzeit existieren: `browser` (Foot-Packs) und `mail` (SMTP/IMAP aus Operator-Konfiguration).

### 15.2 Kern und Pool

Eine Engine deklariert zwei Dinge:

- **`allowedTools()` — der Kern.** Das Manifest: die Tools, die ein Worker bei den meisten Aufgaben braucht (`WorkerEngineTools.CORE`, Ford und Frankie teilen ihn; Frankie ergänzt `todo_*`). Klein mit Absicht — bis 2026-06-21 lief Ford uneingeschränkt, und der volle Katalog im Manifest ließ Modelle der Gemini-Flash-Klasse den Fokus verlieren.
- **`toolPoolLabels()` — der Pool.** Für die Worker `{worker}`. Jedes Tool mit einem dieser Labels kommt **pro Turn** in die Fläche, als **deferred** (Name im Discovery-Block, Schema auf Abruf über `tool_description`). Rollen-Gate, Profil-Gate und `allowedToolsRemove` (auch per Label, z. B. `"@side-effect"`) greifen auf Pool-Tools genauso; ein `allowedToolsAdd`-Eintrag, der ein Pool-Tool nennt, zieht es ins Manifest.

**Aktivierung wirkt im laufenden Turn.** Nach einem Tool-Batch mit `tool_description` (`ContextToolsApi.activatesTools`) liest die Engine ihre Fläche neu, das aktivierte Tool steht also in der nächsten Runde im Manifest. Das gilt für Ford, Frankie, Wowbagger, `AbstractEngineSessionLoop` und die Nutrimat-Natures. Ford, Frankie und Nutrimat nennen die deferred Tools zudem im Prompt (§14.3).

Mechanik: `ContextToolsApi.classify` nimmt nach der Basis die gelabelten Tools des Dispatchers auf (vor der `add`-Aufnahme, damit `add` auf ein Pool-Tool „hochziehen“ heißt) und ordnet sie deferred ein. Leere Labels oder eine uneingeschränkte (leere) Basis machen den Pool zum No-op.

**Pro Turn, nicht beim Spawn.** Anders als die Label-Selektoren eines Recipes (§6, eingefrorener Snapshot) wird der Pool bei jedem Turn aufgelöst. Der Snapshot dient der Reproduzierbarkeit dessen, was ein Recipe *verlangt*; der Pool dagegen beschreibt, was *freigegeben* ist — ein später freigegebenes Tool erreicht auch laufende Prozesse, und Prozesse mit einer alten eingefrorenen Allow-Set bekommen es ebenfalls. Für die Turn-Stabilität (§14.5) ändert sich die Pool-Mitgliedschaft nur, wenn sich Tools oder Labels ändern, also mit einem Deploy oder einer Pack-Konfiguration.

### 15.3 Pool abschalten oder öffnen

Engine-Param `toolPool: false` schaltet den Pool für einen Prozess ab. Zwei Spawn-Pfade setzen ihn, weil sie den Worker bewusst verengen und der Pool das Entfernte sonst pro Turn zurückgäbe:

- **Zaphod-Heads** (`ZaphodEngine.withoutToolPool`) — ohne Orchestrierungs-Familie (`process_spawn`, `process_steer`, `process_stop`, …).
- **Magrathea-`agent_task`** (`AgentTaskExecutor`) — ohne `process_spawn`, damit der Schritt der ganze Schritt bleibt.

Ein Recipe setzt ihn, wenn ein Worker bewusst schlank bleiben soll (kleines Modell, eng geschnittene Aufgabe). Nur ein explizites `false` schaltet ab.

**`toolPool: all`** öffnet den Pool für Generalisten-Worker auf nahezu jedes dispatchbare Tool, verbundene Dienste (Connector-Packs) eingeschlossen. Gebündelt gesetzt in den Recipes `ford`, `default` und `frankie`. **Nur ein Recipe kann es setzen:** ein Spawner-Parameter `toolPool=all`, den das Recipe nicht selbst deklariert, wird vom `RecipeResolver` verworfen (WARN). Alle Pool-Tools sind deferred; Rollen-Gate, Profil-Gate und `allowedToolsRemove` greifen weiter, und die Berechtigungsprüfung je Call bleibt. Der Wert wirkt nur bei Engines mit nicht-leeren `toolPoolLabels()`.

Ausgenommen sind (`WorkerEngineTools.excludedFromFullPool`), sofern ein Tool nicht ausdrücklich das Label `worker` trägt:

- die destruktiven und Lifecycle-Operationen in `NEVER_FROM_FULL_POOL` (u. a. `doc_delete`, `doc_purge`, `doc_restore`, `kit_install`, `rag_delete`) und jedes Tool mit dem Label `destructive`;
- die Verwaltung der Installation: Familien `account_`, `team_`, `role_`, `setting_`, `vault_`, `scheduler_`, `hook_`, `event_`, `project_`, `kit_`, `tool_template_`, `doc_lock_` und `git_log` — ein unbeaufsichtigter Worker, der fremde Inhalte liest, soll nicht eine eingeschleuste Anweisung davon entfernt sein, Rechte, Geheimnisse oder Sperren zu ändern. Ihre **lesenden** Tools (Label `read-only`) bleiben erreichbar.

## 16. Egress-Guard — Ziele aus Tenant-Config

Jede Verbindung, deren Ziel ein Tenant bestimmt (Pack-URL, Quellen-Dokument, Mount, Vault-Binding, Provider-Basis-URL, Kit-Quelle), läuft über den `SsrfGuard` (`vance-shared`, `de.mhus.vance.shared.net`). Ein Script hat kein eigenes Netz — es erreicht das Netz nur über Tools —, deshalb sitzt die Prüfung an den Tools und gilt für LLM- und Script-Aufrufe gleich.

### 16.1 Eine Adressregel

`PublicAddresses.isPublic(InetAddress)` ist die einzige Definition von „global erreichbare Unicast-Adresse": IPv4 als Deny-Liste der Sonderbereiche (RFC 6890 ff. — privat, Loopback, Link-Local inkl. `169.254.169.254`, CGNAT `100.64/10`, `0/8`, Benchmark `198.18/15`, Doku-Netze, Multicast, reserviert), IPv6 als Allow-Liste `2000::/3` minus 6to4, Teredo/`2001::/23` und Doku-Präfixe — NAT64, IPv4-mapped/-compatible, ULA, Link-Local fallen damit heraus. Die Regel ist rein (keine Konfiguration); `ClientAddresses` klassifiziert damit auch Client-IPs.

`SsrfGuard.assertAllowed(URI)` lässt nur `http(s)` zu und prüft **jede** aufgelöste Adresse des Hosts gegen drei Schichten.

### 16.2 Drei Schichten

Der Betreiber weiß nicht, was ein Kunde erreichen will — er weiß, was er **nicht** erreichen darf. Deshalb eine Sperrliste, keine Freigabeliste.

1. **Immer gesperrt**, nicht konfigurierbar: Loopback (das Brain selbst samt Management-Port), Link-Local inkl. `169.254.169.254` (Cloud-Metadata), unspezifizierte Adresse, Multicast, Broadcast.
2. **Sperrliste des Betreibers** `vance.net.ssrf.denied`: kommagetrennte CIDR-Bereiche (`10.42.0.0/16`, `fd00::/8`; eine nackte IP = eine Adresse) oder Hostnamen (exakt, ohne Groß/Klein). Hier stehen Cluster-Netze, Datenbank-Hosts, Nodes. Gilt in beiden Modi. Nur Bereiche schützen wirklich — ein Hostname ist umgangen, sobald jemand die IP schreibt.
3. **Private Netze** `vance.net.ssrf.private-networks`: `deny` (Default) — nur global erreichbare Adressen (§16.1); `allow` — auch RFC 1918, CGNAT, ULA. `allow` ist für Installationen, in denen das Netz des Kunden ein legitimes Ziel ist (LAN-Ollama, Infisical on-prem, interne MCP-Server); dann gehört die Sperrliste dazu. `allow` mit leerer Sperrliste loggt beim Start eine Warnung.

IPv6-Formen mit eingebetteter IPv4-Adresse (IPv4-mapped, IPv4-compatible, NAT64, 6to4) werden auch mit der eingebetteten Adresse gegen Schicht 1 und 2 geprüft — `::ffff:169.254.169.254` führt nicht daran vorbei.

`vance.net.ssrf.allow-private` bleibt eine reine Dev-/Test-Notluke: Sie hebt **alle** Schichten auf (für `localhost` in der Entwicklung). Nie in Produktion.

Alles Betreiber-Config, nie ein Tenant-Setting.

### 16.3 Wo der Guard sitzt

- **`SsrfGuard.guard(HttpClient, followRedirects)`** — ein `HttpClient`, der jeden Request **und jeden Redirect-Hop** prüft. Der Delegate muss `Redirect.NEVER` haben; mit `followRedirects` folgt der Wrapper `GET`/`HEAD`-Redirects selbst. Bei einem Hop auf einen **anderen Origin** (Schema/Host/Port) gehen keine Zugangsdaten mit — übernommen werden nur unkritische Header (siehe `GuardedHttpClient`). Genutzt von: Jaglan-, Centauri- und Zarniwoop-Protokollen (alle `baseUrl` sind pro Quelle überschreibbar), Kit-Bibliothek/-ode-Loadern, `InfisicalClient`, REST- und MCP-HTTP-Packs und den OAuth-Providern (über den Decorator von `PackHttpClient` — `vance-toolpack` selbst kennt den Guard nicht, der Foot reicht keinen Decorator).
- **AI-Provider:** Die Tenant-Basis-URL (`ai.provider.<instance>.baseUrl`, `ai.embedding.baseUrl`) wird beim Lesen geprüft (`ChatBehaviorBuilder.resolveBaseUrl`, `ModelDiscoveryService`, `RagService`). Die Boot-Default-URL (`vance.ai.<provider>.base-url`) ist Betreiber-Config und darf lokal sein. Der JDK-Client von langchain4j folgt keinen Redirects; der Listing-Client ebenfalls nicht.
- **Kit-URLs** (`KitSourceUrlPolicy`): Remotes nur `http(s)` und durch den Guard; lokale Ordner (`file:`, absoluter Pfad — Lesen beim Laden, **Schreiben** beim Export) nur mit `vance.kit.allow-local-sources` (Default `true` für Single-Tenant/Dev; ein geteilter Pod schaltet es ab). `ssh://`, `git@`, `git://` und relative Pfade sind abgelehnt.

### 16.4 Bekannte Reste

- **DNS-Rebinding** zwischen Prüfung und Connect ist nicht geschlossen (der JDK-Client löst beim Connect neu auf). Die harte Antwort ist Netz-Ebene (NetworkPolicy/Egress-Proxy).
- **JGit folgt HTTP-Redirects selbst** — bei Kit-Remotes wird nur die Start-URL geprüft.
- Clients mit **festem** Fremd-Host (Gravatar, Geocoding, OpenRouter-Audio/-Bild, Store, TeX-Dienst, YouTube-oEmbed) und **cluster-interne** Clients laufen bewusst ohne Guard.

## 17. Git-Credentials-Tools

`git_login` und `git_logout` (`deferred`, non-primary, Label `operator`) verwalten die Git-Anmeldung eines Hosts, ohne
dass ein Token durch einen Tool-Parameter oder eine Tool-Antwort läuft: Parameter sind nur `host` und `user`, der
Setting-Schlüssel `credential.git.<user>@<host>` ist daraus fest abgeleitet. Verhalten, Gates und der gesperrte
Namensraum `credential.*`: [vault-access §7.1](vault-access.md). Checkout-Tools (`runner_root_create`,
`python_create`, `node_create`, Damogran `git:`) kennen kein Credential-Argument mehr, nur `public`.
