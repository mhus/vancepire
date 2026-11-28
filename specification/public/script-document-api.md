# Script Document API — Spezifikation

> Status: v1. Verbindliche Produkt-Spec für den Zugriff laufender Cortex-Skripte
> auf Projekt-Dokumente. **Seit dem Workspace-Removal (2026-11) gibt es nur noch den
> JavaScript-Pfad (GraalJS in-JVM).** Python-Läufe (Cortex-Python) laufen auf dem Runner
> ohne `vance.py`-Helper und ohne SCRIPT_RUN-Token (der Runner ist kein Loopback-Aufrufer);
> die Abschnitte zu Python-Subprocess und ENV-Vertrag (§3) beschreiben den entfernten Weg
> und bleiben als Vertrag für einen späteren Runner-Rückkanal stehen. Vier stabile Kontrakte: ENV-Vertrag für gespawnte
> Subprocesses, SCRIPT_RUN-JWT, Label-Konvention auf `ExecJob`s, und die
> `vance.documents.*`-API-Oberfläche (JS in-JVM + Python via REST) plus
> die `vance.llm.*`-Surface für synchrone LightLlm-Calls (JS-only).
>
> Siehe auch: [cortex.md](cortex.md) | [llm-resource-management.md](llm-resource-management.md)

## 1. Begriff und Abgrenzung

Ein **Skript-Run** ist die einzelne Ausführung eines Cortex-Skripts (heute JavaScript via GraalJS; Python läuft separat auf dem Runner, ohne Document-API). Die Document-API ist die Oberfläche, über die der laufende Skript-Code Projekt-Dokumente lesen und schreiben kann — symmetrisch in beiden Sprachen, mit unterschiedlichem Transport.

**Was die API ist:**

- Stabiler Vertrag `vance.documents.{read, write, exists, list, delete, meta}` auf beiden Seiten.
- Scope-pinned auf den Tenant und das Projekt des Run-Owners — Skripte können nicht in fremde Projekte greifen.
- Permissions des spawnenden Users — keine Privileg-Eskalation durch den Subprocess.

**Was die API nicht ist:**

- Keine Binary-Surface (`readBytes`/`writeBytes`) in v1 — Plain-Text deckt die heutigen Use-Cases ab, die GraalJS-Byte-Boundary ist die Mehrarbeit nicht wert.
- Kein dynamisches Listing/Globbing — `list(prefix)` ist Prefix-Match, nicht Pattern-Match.
- Kein Python-Zugriff: Python-Läufe (Cortex-Python, `exec_run`) laufen auf dem Runner und haben keinen Document-Access. Document-Access funktioniert ausschließlich aus JavaScript.

## 2. Spawn-Pfade und Verfügbarkeit

| Spawn-Pfad | Sprache | Document-API verfügbar |
|---|---|---|
| Cortex Run-Button auf JS-Doc | JavaScript (GraalJS, in-JVM) | Ja — als `vance.documents` Host-Binding |
| Cortex Run-Button auf Python-Doc | Python (Runner-`exec`) | **Nein** — kein Helper, kein Token |
| LLM `execute_javascript` Tool | JavaScript (GraalJS, in-JVM) | Ja — gleicher Host-Binding-Pfad |
| Magrathea `shell_task` | Shell | **Nein** — nicht-skriptale Execution |

Python hat keinen Document-Access: der Runner ist kein Loopback-Aufrufer (`ScriptRunAuthService` lässt nur Loopback zu), und das Brain gibt dem Runner keine Credentials mit.

## 3. ENV-Vertrag (entfernt — Vertrag für einen späteren Rückkanal)

Wenn der Brain einen Python-Subprocess für einen Skript-Run spawnt, ist die Subprocess-Umgebung **versiegelt**: die JVM-Environment wird vor dem `ProcessBuilder.start()` komplett geleert (`pb.environment().clear()`), und nur die im Folgenden aufgelisteten Variablen werden gesetzt. Das schützt vor Leaks von Brain-Geheimnissen (Provider-Keys, DB-Credentials) in den Skript-Scope.

Garantiert gesetzte Variablen pro Skript-Run:

| Variable | Wert | Erwartung im Skript |
|---|---|---|
| `VANCE_BRAIN_URL` | `http://localhost:<server.port>/brain/<tenant>` | Basis-URL für REST-Calls — `vance.py` hängt `/documents/...` dran |
| `VANCE_TENANT` | Tenant-ID | nur informational; URL hat den Tenant schon |
| `VANCE_PROJECT` | Project-ID | als `?projectId=...` Query-Param an REST-Endpoints |
| `VANCE_SESSION` | Session-ID, falls vorhanden | informational; kann fehlen wenn der Spawn keine Session hat |
| `VANCE_RUN_ID` | UUID, vom Brain pro Run allokiert | im JWT als `srid`-Claim |
| `VANCE_TOKEN` | SCRIPT_RUN-JWT (siehe §4) | als `Authorization: Bearer ...` Header |

Plus minimale Shell-Defaults damit der Subprocess funktional bleibt (Python's `subprocess` Modul, pip-Caches):

```
PATH=/usr/local/bin:/usr/bin:/bin
HOME=<JVM user.home>
LANG=C.UTF-8
LC_ALL=C.UTF-8
```

**Vertragsdetail Loopback-Adressierung**: `VANCE_BRAIN_URL` adressiert immer `localhost` mit dem lokalen Spring-Port. Subprocess und Brain teilen sich denselben Pod (gleiche JVM-Instanz). Cross-Pod-Routing ist Out-of-Scope in v1 — Long-Running-Skripte die Pod-Migration überleben sollen sind eine eigene zukünftige Erweiterung.

Die Implementierung (`ScriptRunEnvironmentBuilder`, gebündeltes `vance.py`) wurde mit dem Brain-Workspace entfernt. Die Token-Infrastruktur (§4: `SCRIPT_RUN` in `JwtService`, `ScriptRunAuthService`, Filter-Acceptance) besteht weiter und hat vorerst keinen Mint-Aufrufer — eine Bereinigung oder ein Runner-Rückkanal ist Folgearbeit.

## 4. SCRIPT_RUN-JWT

Ein eigener JWT-Typ mit Lifecycle-Bindung an die Registry, nicht an die TTL. Das Token bleibt gültig solange der Run als `RUNNING` im `ExecutionRegistryService` steht.

### 4.1 Claims

Zusätzlich zu den Standard-Claims aus `VanceJwtClaims`:

| Claim | Name | Beschreibung |
|---|---|---|
| `sub` | (Standard) | Username des spawnenden Users — bestimmt die Permissions |
| `tid` | `tid` | Tenant-ID |
| `tt` | `tt` | `script_run` (lowercase enum-name) |
| `srid` | `srid` | Run-ID (UUID), die vom Brain bei Spawn allokiert wird; identisch zum `cortex.runId`-Label auf dem ExecJob |
| `pid` | `pid` | Project-ID — Scope-Pin auf das spawnende Projekt |
| `sid` | `sid` | Session-ID, optional (nur gesetzt wenn der Spawn eine Session hat) |
| `iat` / `exp` | (Standard) | issuedAt / expiresAt — `exp` ist 24h Safety-Net |

Issuance: `JwtService.createScriptRunToken(tenantId, username, runId, projectId, sessionId, expiresAt)`. Signiert mit dem Tenant-`JWT_SIGNING`-Key — derselbe Mechanismus wie Standard-Tokens. Keine separaten Signing-Keys.

### 4.2 Validierung

Beim Eintreffen über den `BrainAccessFilter` durchläuft das Token zusätzliche Checks (über die Signatur-Verifikation hinaus, die der `AccessFilterBase` macht):

1. **Token-Typ-Acceptance:** `BrainAccessFilter.isTokenTypeAcceptable` öffnet `SCRIPT_RUN` explizit zusätzlich zu `ACCESS`. `REFRESH` bleibt hart abgelehnt.
2. **Loopback-Origin:** `request.getRemoteAddr()` muss eine Loopback-Adresse sein (`127.0.0.1`, `::1`, `0:0:0:0:0:0:0:1`). HTTP-spoofbare Header wie `X-Forwarded-For` werden **nicht** konsultiert.
3. **Registry-RUNNING-Check:** Das `srid`-Claim muss als `cortex.runId`-Label auf einer `ExecutionRegistryEntry` auftauchen, deren Status `RUNNING` ist und deren Tenant/Project mit den Claims übereinstimmen.

Schlägt einer der drei Checks fehl → 401 Unauthorized. Implementierung der zusätzlichen Checks: `ScriptRunAuthService` in `vance-brain/src/main/java/de/mhus/vance/brain/access/`.

### 4.3 Lifecycle

Die Token-Validität endet **automatisch** sobald die ExecJob den Terminal-Status erreicht (`COMPLETED`, `FAILED`, `KILLED`, `ORPHANED`). Kein Blocklist-Pflegen nötig: der Registry-Status-Check sieht den Übergang sofort.

Das `exp`-Claim ist nur Safety-Net für orphaned Registry-Entries (z.B. Brain-Restart mitten im Run). 24h ist generös, weil ein orphaned Run sowieso schon ein Defekt ist.

## 5. ExecJob-Label-Konvention

Cross-cutting Per-Instance-Metadaten auf `ExecJob.labels()` und `ExecutionRegistryEntry.labels()`, definiert in `vance-brain/src/main/java/de/mhus/vance/brain/tools/exec/ExecLabels.java`. Stehen In-Memory, gehen **nie** an Micrometer/Prometheus (vgl. CLAUDE.md Metrik-Tag-Regel — die gilt hier nicht, weil keine Aggregation).

### 5.1 Reserved Keys

| Key | Werte | Wer setzt |
|---|---|---|
| `cortex.source` | `cortex` / `llm-tool` / `workflow` / `manual` | Spawn-Caller |
| `cortex.language` | `python` / `js` / `shell` | Spawn-Caller |
| `cortex.runKind` | `script` / `shell` / `install` / `uninstall` / `validate` | Spawn-Caller |
| `cortex.document` | Voller Doc-Path (z.B. `scripts/foo.py`) | Spawn-Caller, wenn der Run an einer Doc hängt |
| `cortex.runId` | UUID, identisch zum `srid`-JWT-Claim | `ScriptRunEnvironmentBuilder`, automatisch beim Token-Mint |

### 5.2 User-/Tool-set Keys

Frei vergebbar. Konvention: `meta.*`-Namespace oder unprefixed. Reserved Keys (Prefix `cortex.`) sind dem Spawn-Site vorbehalten.

### 5.3 Filtering

`ExecutionRegistryService.list(filter, labelSelector)` macht AND-Equals-Match über alle übergebenen Selector-Keys. Entries ohne den geforderten Key matchen nicht. Verwendet von `ScriptRunAuthService` für den runId-Lookup; Phase 5 (Runs-Panel) wird dieselbe API für Doc-Filterung nutzen.

## 6. `vance.documents.*` API-Oberfläche

Symmetrisch in JS und Python. Same Vertrag, sprachidiomatisches Binding.

### 6.1 Methoden

| Methode | Signatur | Verhalten |
|---|---|---|
| `read(path)` | → String (UTF-8) | Wirft bei Missing |
| `write(path, content)` | → void / DocumentDto | Idempotent (Upsert). Refused bei `_vance/trash/`-Prefix |
| `exists(path)` | → bool | Nie-werfender Check |
| `delete(path)` | → bool | Soft-Delete (Move nach `_vance/trash/`). Returnt `false` bei Missing |
| `list(prefix?)` | → List of Summaries | `_vance/trash/` und `_vance/` automatisch ausgenommen |
| `meta(path)` | → Summary | Wirft bei Missing |

### 6.2 Summary-Form

```
{
  id, path, name, title,
  kind, mimeType, size,
  tags,        # List<String>
  createdAt,   # ISO-String
  version      # Long
}
```

JS gibt JS-Objects zurück, Python gibt Dicts zurück. Felder identisch.

### 6.3 Path-Konvention

- Forward-Slash-getrennt.
- **Relativer Pfad → relativ zum `documentBasePath` des Runs** („current path"),
  **Leading-Slash → projekt-root-absolut** (Slash wird gestrippt). Der
  `documentBasePath` wird beim Spawn gesetzt: Workbook-Form/Input/Button-Runs
  setzen ihn auf den **Ordner des Scripts** (z.B. `apps/grades` für
  `apps/grades/calc.js`), sodass `read('data/x.json')` →
  `apps/grades/data/x.json` auflöst. **Default ist leer (= Projekt-Root)** — für
  alle anderen Consumer (Cortex, Hactar, Python-REST) bleiben relative Pfade
  damit root-relativ, exakt wie bisher. Gilt gleichermaßen für `read`/`write`/
  `exists`/`delete`/`meta` und den `list(prefix)`-Prefix.
- **Root-relative Pfade sind vollqualifiziert im Projekt-Scope — der Root-Folder ist Teil des Pfads.** Eine Datei, die in der Cortex-Web-UI unter dem Tree-Knoten „documents" als `mail-rules.md` erscheint, wird programmatisch als `documents/mail-rules.md` (bzw. `/documents/mail-rules.md`) adressiert. Die Web-UI rendert den Root-Folder als Tree-Section (kosmetisch); im API-/`scriptRef`-Pfad muss er drinstehen. Gleiches gilt für `scripts/foo.js`, `data/bar.csv` usw.
- Abgrenzung: dies ist das **Dokumenten-System** (Documents + Paths). Die
  Runner-RootDir (`runner_file_*`) ist ein separates System (Files + Directories)
  mit eigenem Workdir — nicht zu verwechseln.
- Standard-Folder: `documents/`, `scripts/`, `data/`, `notes/`.
- Reserved-Prefixes (Schreibverbot aus Skripten): `_vance/trash/` (Trash), `_vance/` (System-managed Configs/Manuals).
- `_chatbox/`, `_slart/`, `_user_<login>/` sind ebenfalls system-managed; Schreibversuche dorthin gehen durch den `DocumentService`-Permission-Check, der die Ablehnung im Skript-Subjekt-Scope vornimmt.

### 6.4 Fehler-Semantik

| JS | Python | Auslöser |
|---|---|---|
| `Error("not found …")` | `VanceError("Document not found: …")` | Doc existiert nicht (read/meta) |
| `Error("path must not be empty")` | `VanceError("…")` | Leerer/null Path |
| `Error("project-scoped run required")` | `VanceError("…")` | Skript läuft ohne Projekt-Scope |
| — | `VanceError("HTTP 401 …")` | Token revoked (Run nicht mehr RUNNING) — sollte das LLM nicht abfangen |
| — | `VanceError("HTTP 403 …")` | Permission-Check fehlgeschlagen |

### 6.5 Implementierung

- **JavaScript:** `ScriptDocumentApi` Inner-Class in `VanceScriptApi`, ruft `DocumentService` direkt auf (in-JVM, kein REST, kein JWT). Nur verfügbar wenn der Constructor mit `DocumentService` aufgerufen wurde — Legacy-Pfade ohne den Service bekommen `vance.documents = null`.
- **Python:** Bundled `vance.py` Helper unter `vance-brain/src/main/resources/python-helpers/`. Nutzt `urllib.request` aus stdlib — kein `requests`-Dependency-Zwang im User-Venv. Wird beim Spawn von `PythonHelperBundler` ins Workspace kopiert.

## 7. `vance.llm.*` API-Oberfläche

Synchrone Single-Shot-LLM-Aufrufe aus dem Skript heraus — kein Process-Spawn, kein Lane-Lock, kein async Event-Flow. Backend ist der [`LightLlmService`](light-llm-service.md); die Skript-Oberfläche ist nur ein dünner Adapter, der Tenant/Project/Process-Scope aus dem `ToolInvocationContext` zieht und an den Service durchreicht.

**Verfügbarkeit.** Nur in JavaScript (in-JVM GraalJS).

### 7.1 Methoden

```js
// Raw text reply — der Caller post-processt selbst (Free-Text-Label,
// Titel, Zusammenfassung).
const text = vance.llm.call(recipeName, userPrompt, pebbleVars?);

// Schema-validierte Antwort — Jeltz-Style Retry-Loop. Returns
// das geparste JSON als Map.
const obj = vance.llm.callForJson(recipeName, userPrompt, pebbleVars?);

// Dasselbe, plus die Identität des Modells — für Skripte, die die
// Antwort dauerhaft ablegen. `{ result: {...}, model: "openai:gpt-4o" }`,
// geschachtelt statt gemerged, damit die Felder des Modells nicht mit
// unserem `model` kollidieren.
const ans = vance.llm.callForJsonWithModel(recipeName, userPrompt, pebbleVars?);
```

| Methode | Rückgabe | Verhalten |
|---|---|---|
| `call(recipe, prompt)` / `(recipe, prompt, vars)` | String | Leere/null `vars` erlaubt; Recipe-Pebble-Template rendert ohne zusätzliche Variablen. |
| `callForJson(recipe, prompt)` / `(recipe, prompt, vars)` | Map | Recipe muss den LLM zum JSON-Output anweisen; `LightLlmService` retried automatisch bei Parse-/Schema-Fehlern bis `maxAttempts`. |
| `callForJsonWithModel(recipe, prompt)` / `(recipe, prompt, vars)` | Map mit `result` + `model` | Wie `callForJson`. `model` ist der **aufgelöste** Name (`<providerInstance>:<modelName>`), nicht der Alias aus dem Recipe — aus dem Recipe allein nicht ableitbar, weil die Kaskade sich ändern kann, ohne dass das Recipe sich ändert. Für Skripte, die das Ergebnis archivieren: ohne den Wert lässt sich ein späterer Lauf nicht gegen einen früheren stellen. `model` kann `null` sein und muss dann als *unbekannt* abgelegt werden. |

### 7.2 Recipe-Anforderung

Das adressierte Recipe **muss** im YAML `internal: true` tragen — `LightLlmService` lehnt non-internal Recipes ab. Damit bleiben Spawn-Recipes (für `process_spawn`) und LightLlm-Config-Profile sauber getrennt. Beispiele Bundled: `discovery`, `follow-up`, `engine-output-translator`, `hactar-args-extract`. Tenant-/Project-Overrides per `recipes`-Collection sind erlaubt; der `internal`-Flag muss beibehalten werden.

### 7.3 Scope-Cascade

Der Service-Aufruf erbt automatisch:

- `tenantId` — aus dem gebundenen Scope (required). Ein Skript ohne Tenant-Scope wirft `ScriptHostException`.
- `projectId` — aus dem Scope, optional. Setting-Cascades (Modell-Aliase, Quotas, Prompt-Defaults) berücksichtigen den Projektpfad.
- `processId` — aus dem Scope, optional. Per-Process-Setting-Overrides greifen (z.B. eine Process-spezifische `ai.alias.fast` aus dem Magrathea-Workflow).

**Niemand** dieser Werte kommt aus dem Skript-Code — analog `vance.documents.*` ist die Trust-Boundary serverseitig.

### 7.4 Fehler-Semantik

| Auslöser | Geworfen als |
|---|---|
| Recipe nicht `internal: true` / nicht gefunden / LLM-Provider erschöpft | `ScriptHostException` mit Recipe-Name + LightLlm-Message |
| `callForJson` retry-budget ausgeschöpft | `ScriptHostException` „schema validation exhausted: …" |
| Leerer Recipe-Name | `ScriptHostException` „recipeName must not be empty" |
| `null` als Prompt | `ScriptHostException` „userPrompt must not be null" |
| Skript ohne Tenant-Scope | `ScriptHostException` „vance.llm requires a tenant-scoped run" |
| `LightLlmService` nicht injiziert (trigger-scoped, Unit-Test-Stub) | `vance.llm` ist `null` — JS-Zugriff `vance.llm.call(...)` schlägt mit TypeError fehl |

### 7.5 Abgrenzung zu `vance.process.spawn`

Faustregel:

- **`vance.llm.callForJson`** wenn das Skript pro Item eine sub-second-Klassifikation / Bewertung braucht und das Recipe ein klares JSON-Schema hat. Kein Engine-Boot, kein Lane-Cost, kein History-Write.
- **`vance.process.spawn`** wenn ein langlaufender Worker entstehen soll (Eddie/Arthur/Vogon/Marvin) der eine Session beerbt, Tools nutzt, History führt, mit dem User chattet.

LightLlm ist explizit kein Ersatz für die Engine-Schicht — keine Tool-Calls, keine Multi-Turn-History, kein Streaming. Wenn das Skript ein Reasoning braucht, das diese Eigenschaften nutzt: spawnen. Wenn es nur eine Klassifikation / einen Title / eine Mini-Summary braucht: `vance.llm`.

### 7.6 Implementierung

- **JavaScript:** `ScriptLightLlmApi` Inner-Class in `VanceScriptApi`, delegiert an einen injizierten `LightLlmService` (in-JVM, kein REST, kein JWT). Constructor-Pfad: 8-arg `VanceScriptApi(...)` mit `lightLlmService`; alle anderen Overloads setzen `vance.llm = null`. `GraaljsScriptExecutor` injiziert das Spring-Bean.
- **Python:** Out of Scope für v1 — siehe §10.

## 7a. `vance.guard.*` API-Oberfläche (nur Guard-Runs)

Nur präsent, wenn das Skript als [Shooty-Guard](shooty.md) läuft (sonst `null`). Der `ShootyGuardService` baut die Surface mit Run-Kontext (Point-spezifisch), einem Point-Hook und den transienten Scratch-Stores. Die Scratch-Stores sind über alle Points eines Processes **geteilt** (per Process bzw. per Session keyed, nicht per Point).

### 7a.1 Kontext (read-only)

| Member | Typ | Bedeutung |
|---|---|---|
| `guard.point` | `String` | Der Point dieses Laufs: `'start' \| 'command' \| 'stop' \| 'terminate'`. |
| `guard.task` | `String` | Erste User-Message der bewerteten Aufgabe; am START-Point: der User-Input **dieses** Turns. |
| `guard.output` | `String` | Finaler Output, den die Engine ausliefern würde (`''` am START/COMMAND-Point). |
| `guard.round` | `int` | Bisherige Guard-Fires dieses Process (0 beim ersten Yield). |
| `guard.maxRounds` | `int` | Harter Cap — `continueWith` verweigert darüber hinaus (nur Yield-Punkt). |
| `guard.naturalStop` | `boolean` | `true` Natural-Stop, `false` expliziter Terminate. |
| `guard.command` | `Object?` | Am COMMAND-Point: `{ name, args }` des zu urteilenden Commands; sonst `null`. |

### 7a.2 Aktionen (Point-spezifisch; nicht verfügbare werfen `ScriptHostException`)

- `guard.continueWith(prompt)` → `boolean` — STOP/TERMINATE: injiziert `prompt` in die eigene Pending-Queue (Präfix `[completion-guard]`, Sender `_guard`) und schedult einen Turn, sodass die Engine weiterarbeitet. **Cap-aware:** returnt `false` (keine Injektion), wenn `maxRounds` erreicht ist. *Named `continueWith`, weil `continue` ein JS-Reserved-Word ist.*
- `guard.deny(reason)` — COMMAND: verweigert den Command hart (fail-closed; das Ergebnis ist `outcome=ERROR`, `deniedByGuard=true`, `reason` in der Message). Skript-Fehler am COMMAND-Point sind dasselbe harte Verweigern.
- `guard.activateSkill(name, args?)` → `boolean` — jeder Point: sticky Skill-Aktivierung, auto-trigger-artig (kein eigener Action-Turn; am START-Point vor dem Prompt-Bau greift der Skill im selben Turn). Returnt `false`, wenn der Skill bereits aktiv war.

### 7a.3 Scratch-Stores

`guard.loopValues` (pro Process/Loop) und `guard.sessionValues` (pro Session) — je ein Store, der über die re-entranten Guard-Läufe hinweg überlebt (**transient, in-memory, nicht persistent**). So merkt sich ein Skript „schon gefragt" und stellt eine Sorge genau **einmal**:

| Methode | Wirkung |
|---|---|
| `get()` | ganze Map als read-only Kopie (für `lv.get().key`) |
| `get(key)` | Einzelwert (oder `undefined`) |
| `set(key, value)` | speichert (deep-copied); `null`/`undefined` löscht den Key |
| `has(key)` | ob der Key gesetzt ist |
| `remove(key)` | Key löschen |

```js
if (!vance.guard.loopValues.get('askedTests')) {
  vance.guard.loopValues.set('askedTests', true);
  if (needsTests) vance.guard.continueWith("Bitte Tests schreiben.");
}
```

Loop-Scratch wird bei einem echten User-Turn zusammen mit dem Round-Cap zurückgesetzt (siehe [shooty.md](shooty.md) §7) — deshalb gehören „einmal pro Process"-Flags eines START-Guards in `sessionValues`, das den Reset überlebt.

### 7a.4 Implementierung

`ScriptGuardApi` + `ScriptGuardScratchApi` Inner-Classes in `VanceScriptApi`; die Hooks sind das `GuardScriptHost`-Interface (`continueWith` / `deny` / `activateSkill`, Impl im `ShootyGuardService` — Point-spezifisch, nicht verfügbare Ops werfen). Durchgereicht via `ScriptRequest.guardApi` an den `VanceScriptApi`-Constructor. Tool-Surface und Re-Entranz-Regel siehe [shooty.md](shooty.md) §4/§6.

## 8. `vance.settings.*` API-Oberfläche

Synchroner Read-Only-Zugriff auf die Setting-Cascade aus dem Skript heraus. Schreibend ist die Surface bewusst nicht — Settings werden von Kits, Setting-Forms oder Admin-REST geschrieben, nicht aus User-Skripten.

**Verfügbarkeit.** Nur in JavaScript (in-JVM GraalJS).

### 8.1 Methoden

```js
const v   = vance.settings.get('mail.pack');                    // String | null
const s   = vance.settings.get('mail.pack', 'fallback');        // String mit Default
const i   = vance.settings.getInt('mail.maxPerRun', 5);
const l   = vance.settings.getLong('mail.byteLimit', 1048576);
const d   = vance.settings.getDouble('mail.threshold', 0.7);
const b   = vance.settings.getBoolean('mail.dryRun', false);
```

Alle Accessoren liefern den Default bei „missing / blank / unparseable". Bei `getBoolean` werden `true | 1 | yes | on` (case-insensitive) als true gelesen, alles andere als false.

### 8.2 Cascade

Delegiert an `SettingService.getStringValueCascade(tenant, projectId, processId, key)` bzw. die `Boolean`-Variante. Walk-Reihenfolge: **think-process → project → `_tenant`**. Die User-Schicht wird bewusst ausgespart — siehe `SettingService`-JavaDoc. Tenant/Project/Process kommt aus dem gebundenen Scope, identisch zu `vance.documents.*` und `vance.llm.*`.

### 8.3 Fehler-Semantik

| Auslöser | Geworfen als |
|---|---|
| Leerer Key | `ScriptHostException` „vance.settings: key must not be empty" |
| Skript ohne Tenant-Scope | `ScriptHostException` „vance.settings requires a tenant-scoped run" |
| `SettingService` nicht injiziert | `vance.settings` ist `null` — JS-Zugriff schlägt mit TypeError fehl |

### 8.4 Password-Filter

`SettingService` blendet `SettingType.PASSWORD`-Einträge im Cascade-Lookup aus. Skripte sehen IMAP-Passwörter, API-Keys etc. nie via `vance.settings.get(...)` — Credentials reisen ausschließlich durch `resolver:`-Templates in Tool-Configs.

### 8.5 Implementierung

- **JavaScript:** `ScriptSettingsApi` Inner-Class in `VanceScriptApi`. Constructor-Pfad: 9-arg `VanceScriptApi(...)` mit `settingService`; alle anderen Overloads setzen `vance.settings = null`. `GraaljsScriptExecutor` injiziert das Spring-Bean.

## 9. Cross-Refs zu anderen Specs

- [cortex.md](cortex.md) §5 ("Run / Validate / Hactar") — die Cortex-UI-Seite des Run-Buttons.
- [llm-resource-management.md](llm-resource-management.md) — JWT-Issuance generell.
- [light-llm-service.md](light-llm-service.md) — Backend hinter `vance.llm.*` (§7); Recipe-as-Config, Schema-Loop.
- `planning/archive/script-document-api.md` — Implementation-Plan mit Phasen-Aufteilung und Architektur-Diskussion, archivierbar nachdem alle Phasen durch sind.

## 10. Out of Scope (Migrations-Pfad für später)

- **Binary-API:** `readBytes` / `writeBytes` plus Multipart-Upload für große Files.
- **Cross-Project-Read:** lese-only Zugriff auf das Tenant-Default-Projekt für Manuals/Configs, ggf. `vance.documents.tenantRead(path)`.
- **Cortex Runs-Panel:** Phase 5 aus dem Planning-Doc — konsumiert das Label-System für die Doc-bound Runs-Liste.
- **Long-Running-Pod-Migration:** Subprocess in eigenem Worker-Pod mit PVC; Brain-URL muss dann Service-Discovery statt Loopback nutzen.
