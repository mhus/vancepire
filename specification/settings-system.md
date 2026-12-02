# Vancetope — Settings System

> Einheitliches, typisiertes Settings-System für alle Konfigurationen.
> Kernprinzip: Alles ist ein Setting mit einem Typ. Secrets werden verschlüsselt. Kein separates Config/Secret-System.
> Siehe auch: identity-credentials | [llm-resource-management](llm-resource-management.md) | [architecture-scopes-clients](architecture-scopes-clients.md)

---

## 1. Designprinzip

Kein separates Config-System und Secret-System. Alles sind **typisierte Settings** auf verschiedenen Scope-Ebenen. Die beiden verschlüsselten Typen (`password`, `hidden`) werden verschlüsselt gespeichert und nie im Klartext zurückgegeben. Alles andere ist transparent lesbar.

Wie GitHub Repository Settings oder K8s ConfigMaps + Secrets — aber in einem System.

---

## 2. Setting-Typen

| Typ | Speicherung | Rückgabe via API | Beispiel |
|-----|------------|-----------------|---------|
| `string` | Klartext | Klartext | `project.name = "Literature Review"` |
| `int` | Klartext | Klartext | `ai.fenchurch.daily_images = 50` |
| `double` | Klartext | Klartext | `linker.confidence_threshold = 0.7` |
| `boolean` | Klartext | Klartext | `features.brain_linker_enabled = true` |
| `hidden` | **Verschlüsselt** | **`"[set]"`** (maskiert) | `deploy-token` (ein Skript löst ihn auf) |
| `password` | **Verschlüsselt** | **`"[set]"`** (maskiert) | `smtp.password`, `ai.provider.default.apiKey` |

### 2.1 Zwei Dimensionen: Werttyp und Schutzklasse

Der Enum trägt zwei Dinge. `string`/`int`/`double`/`boolean` sagen, **wie der Wert
geparst wird**. `hidden` und `password` sind keine Werttypen, sondern
**Schutzklassen über einem String** — eine Strecke steigenden Schutzes:

```
string  →  hidden  →  password        zunehmender Schutz
```

Sauber modelliert wären sie ein Flag an jedem Typ. Als Enum-Stufe passen sie in
das bestehende Konzept; der Preis ist, dass es **keinen geschützten `int`/`boolean`**
gibt (praktisch irrelevant, aber die Grenze). Zwei Prädikate auf
`SettingType` sind genau die Schwellen auf dieser Strecke, beide monoton:

| Stufe | `encrypted()` — verschlüsselt at rest | `referenceReadable()` — für dynamische Elemente auflösbar |
|---|---|---|
| `string` (und die anderen Werttypen) | nein | ja |
| `hidden` | **ja** | ja |
| `password` | ja | **nein** |

Eine künftige Stufe wird eingeordnet, indem man sagt, zwischen welchen Schwellen
sie liegt — anhängen, Prädikate setzen. Kein weiterer Vergleich im Code.

### 2.2 Regeln für beide verschlüsselten Typen

- Werden beim Schreiben verschlüsselt (AES-256, Master-Key aus Environment) —
  einziger Schreibpfad ist `setEncryptedSecret`, der generische `set()` lehnt sie ab
- Werden beim Lesen via API **nie** im Klartext zurückgegeben, nur `"[set]"`
- Werden **nur intern** im Brain entschlüsselt, im Moment des Tool-/LLM-Calls
- Erscheinen **nie** in Logs, Chat-Output, Think-Process-Ergebnissen oder Exports
- Können überschrieben und gelöscht werden, aber nicht gelesen
- Leere Eingabe heißt „nicht ändern", nicht „explizit leer" (§4)
- Beide teilen das **Ciphertext-Format**: ein Typwechsel `password` ↔ `hidden` ist
  ein reines Typ-Update, der Wert muss nicht neu eingegeben werden

### 2.3 `password` vs. `hidden` — wer den Wert liest

Der einzige Unterschied, und er entscheidet über den **Leser**, nicht über die
Verschlüsselung:

- **`password`** — echtes Geheimnis. Gelesen von kompiliertem Server-Code
  (LLM-Provider-Keys, `vault.clientSecret`) **und von Konnektoren**: einem
  SMTP-/IMAP-Tool-Dokument, einem REST- oder MCP-Tool-Pack. Für **dynamische
  Elemente** — Agenten und Skripte — ist es weder lesbar noch schreibbar.
- **`hidden`** — verschlüsselt, aber zusätzlich von dynamischen Elementen
  auflösbar: `vance.secret(…)` in einem Skript, ein `secrets:`-Block in Compose,
  ein per `vault_secret_generate` provisioniertes Secret.

**Ein Konnektor ist kein dynamisches Element**, auch wenn seine Config eine
`{{secret:…}}`-Referenz enthält — sie ist Operator-Konfiguration. Deshalb bleibt
ein SMTP-Passwort oder ein Jira-Token `password`: **benutzbar, aber für Agenten
und Skripte unsichtbar.** Genau das ist der Sinn der beiden Typen. Wäre jede
Referenz gleich „dynamisch", würde jede eingerichtete Tool-Credential `hidden`
und `password` bliebe nur für kompilierten Code — die Unterscheidung wäre wertlos.

Ein dynamisches Element, das auf ein `password`-Setting trifft, scheitert mit
einem **benannten Fehler** statt mit einer leeren Substitution. Die Frage bei der
Wahl ist also nicht „wie geheim ist das", sondern **„muss ein Skript oder ein
Compose-Task den Wert selbst auflösen"**.

Die Unterscheidung ist bewusst **keine Permission**: ein Agent handelt mit dem
`SecurityContext` des Menschen, deshalb kann keine Rollenprüfung „der Mensch hat
den Wert getippt" von „das Modell hat ein Tool gerufen" trennen. Details,
Schreibregeln und die Herleitung: [`vault-access.md`](vault-access.md) §4 sowie
`planning/setting-type-hidden.md`.

#### Reservierte Keys — die zweite Schranke

Weil Konnektoren `password` lesen, ist der **Typ** nicht mehr das, was eine
Referenz von `ai.provider.<instance>.apiKey` fernhält. Ein Tool-Dokument deklariert
seine Ziel-URL direkt neben seinen Headern; eine Referenz auf den Provider-Key im
Header würde ihn also dorthin schicken, wohin das Dokument zeigt. Konnektor-Dokumente
liegen im reservierten `_vance/`-Namensraum und brauchen ADMIN zum Schreiben — das
ist eine Autorisierungs-, keine Containment-Grenze.

Deshalb prüft `SecretReferenceKeyPolicy` **vor jedem Lookup** und auf **beiden**
Pfaden (`resolve` wie `resolveForConnector`) den Key-Namen gegen
`vance.settings.secret-reference-deny-keys` (Default `ai.provider.*,vault.*`). Ein
Treffer wirft — wie beim Typ-Verstoß — einen benannten Fehler, keine leere
Substitution. Die Liste ist getrennt von `vance.settings.agent-write-deny-keys`
(gleiche Grammatik, gleicher Default): „ein Agent darf das nicht schreiben" und
„keine Referenz darf das auflösen" sind verschiedene Fragen, und eine geteilte
Liste hieße, dass das Härten der einen Seite still die andere verändert. Beides
sind Operator-Properties aus `application.yml`, **keine** Settings — sonst könnte
ein Agent mit Settings-Schreibrecht seine eigene Reichweite erweitern.

Der `vault:`-Scope ist ausgenommen: dessen Key benennt einen Eintrag im
Namensraum des Vaults, kein Setting.

#### Schreibschutz — drei Schichten, ein Operator-Ausweg

Der Lese-Schutz durch reservierte Keys betrifft nur die `{{secret:…}}`-Auflösung.
Die **Schreib-Seite** hat einen analogen, aber eigenständigen Schutz — der Kern
der Schnittstelle zwischen Brain (policy-pflichtig) und `anus` (Operator-Escape):

**Schicht 1 — hartkodierter System-Namespace.** Keys mit dem Prefix
`vancetope.` sind im Code als Operator-Settings markiert. Sie sind über den
normalen `set`-Pfad nie schreibbar, weder in `_tenant` noch in User-Projekten.
Das Prefix ist im Code (`VancetopePolicy.SYSTEM_KEY_PREFIX`) — nicht
überschreibbar per YAML, damit eine Deployment-Konfiguration den Schutz nicht
aus Versehen deaktivieren kann. Damit kann sich ein Agent nicht selbst eine
Schreib-Permitence auf Operator-Settings geben.

**Schicht 2 — Tenant-Deny-Liste.** Setting `vancetope.denied.tenant` im
`_tenant`-Projekt. Eine komma-separierte Liste von Patterns (gleiche Grammatik
wie `vance.settings.agent-write-deny-keys` — exakter Key oder Prefix mit `*`).
`set` in das `_tenant`-Projekt wirft `SecretAccessDeniedException`, wenn der Key
eines der Patterns matcht. Wird vom Cache im `SettingService` gehalten und über
`vancetope.denied.tenant`-Schreibvorgänge refresht.

**Schicht 3 — Project-Deny-Liste.** Setting `vancetope.denied.project`, gleiche
Grammatik. `set` in ein User-Projekt (jedes `referenceType=project`-Scope, das
nicht `_tenant` ist) wirft, wenn der Key eines der Patterns matcht. Das schützt
davor, dass ein Operator zwar Operator-Settings in `_tenant` konfigurieren darf,
aber nicht-projekt-eigene Defaults per User-Projekt überschrieben werden.

**Force-Ausweg für anus.** `anus` (Admin-Shell) umgeht die Listen mit der
`forceSet`-Familie: `forceSet`, `forceSetAs`, `forceDelete`, `forceDeleteByPrefix`,
`forceSetEncryptedSecret`, `forceSetEncryptedPassword`, `forceGetStringValue`.
Diese Methoden prüfen **nichts**: der Betreiber darf jeden Key schreiben, auch
jeden `vancetope.*`-Key (so entstehen solche Settings überhaupt, z. B. die
Deny-Listen selbst oder `vancetope.model.source`). Der Schutz gilt dem
`set`-Pfad, den Brain, Agenten und Admins benutzen; die Admin-Shell ist der
Betreiber-Zugang und per Passwort geschützt.

**Warum getrennte Lese- und Schreib-Schutz-Policies?** Wie bei
`agent-write-deny-keys` vs. `secret-reference-deny-keys`: das Falten der
beiden Listen auf eine hätte zur Folge, dass das Härten der einen Seite still
die andere verändert. „Niemand darf das lesen" und „Niemand außer anus darf
das schreiben" sind verschiedene Fragen.

**Diagnose-Sicht.** `anus` schreibt die Deny-Listen über `forceSet`, liest sie
für Reports über `forceGetStringValue`/`forceFindAll` — der normale `getStringValue`-Pfad
filtert `vancetope.*` aus der User-Sicht heraus, was konsistent ist mit dem
Schutz der Konfiguration vor dem User.

**Beispiel-Ablauf:**

```yaml
# _tenant-Projekt, gesetzt via anus forceSet:
vancetope.denied.tenant: "ai.llm.budget.*,storage.quota.*"
vancetope.denied.project: "billing.*,internal.*"
```

```java
// In brain — schlägt fehl:
settingService.set(tenant, "project", "_tenant", "ai.llm.budget.daily", "100", INT, null);
// → SecretAccessDeniedException("ai.llm.budget.daily",
//     WRITE_TENANT_DENY_LIST, "matches vancetope.denied.tenant in _tenant")

// In anus — geht durch:
settingService.forceSet(tenant, "project", "_tenant", "ai.llm.budget.daily", "100", INT, null);
```

**Cache.** Die Listen sind pro Tenant und Prozess 30 s gecacht
(`VancetopePolicy.CACHE_TTL`, ein `TtlTenantCache`). anus ist ein eigener
Prozess — eine Änderung, die anus via `forceSet`/`forceDelete` schreibt, erreicht
jeden Brain-Pod also spätestens nach dieser TTL; im schreibenden Prozess selbst
wird der Eintrag sofort verworfen. Eine prozessübergreifende Invalidierung gibt
es bewusst nicht: für eine Operator-Einstellung reichen 30 s.

**Alle Schreibwege, nicht nur `set`.** Die Policy gilt für jeden Weg, der im
Brain einen Wert ablegt:

- `setAgentSecret` (Agenten-Tools wie `vault_secret_set`) prüft sie zusätzlich zu
  `agent-write-deny-keys` — ein Agent kann damit weder einen gesperrten Key noch
  eine `vancetope.denied.*`-Liste schreiben.
- `storeServerEncrypted` (Kit-Import eines bereits server-verschlüsselten Blobs)
  prüft sie, obwohl es am `set` vorbei schreibt.
- `deleteByPrefix` prüft **jeden** Key, den der Prefix abdeckt — nicht den
  Prefix-String. Sonst entfernte `"oauth."` einen gesperrten
  `oauth.provider.apiKey`, und `"v"` die Deny-Listen selbst. Ein abgelehnter Key
  lehnt das ganze Löschen ab. `forceDeleteByPrefix` prüft analog jeden Key gegen
  den System-Namespace.

Die Policy unterscheidet nicht zwischen User- und Server-Schreibvorgängen im
Brain: sperrt ein Operator einen Key, den der Server selbst pflegt (etwa
`oauth.*`, das der Token-Refresh schreibt), scheitert auch dieser Write. Die
Listen gehören deshalb auf Keys, die nur Menschen setzen.

**Lese-Sicht in anus.** `findAll`/`findByKey` filtern `vancetope.*` heraus;
`anus setting list` nutzt `forceFindAll`/`forceFindByKey`, damit der Operator
die Listen sieht, die er schreibt.

---

## 3. Scope-Ebenen

Settings sind **project attributes**: jedes Setting hängt an einem Project (oder einem Think-Process). Tenant- und User-Scopes sind syntactic sugar — sie kollabieren auf das `_tenant`-System-Project bzw. die per-user `_user_<login>`-Projects.

### Storage-Layer (was wirklich in Mongo steht)

Nur zwei `referenceType`-Werte werden persistiert:

| `referenceType` | `referenceId` | Bedeutung |
|---|---|---|
| `project` | `_tenant` | Tenant-weite Defaults |
| `project` | `_user_<login>` | Per-user Settings |
| `project` | `<projectId>` | Project-spezifisch |
| `think-process` | `<processId>` | Innermost — nur für die Lebenszeit des Process |

### Wire-Layer (was die Admin-API zeigt)

Der `AdminSettingsController` mappt Wire ↔ Storage transparent. Die UI sieht weiterhin vier Reference-Types und muss nichts vom `_tenant`/`_user_<login>`-Trick wissen:

| Wire-`referenceType` | Wire-`referenceId` | wird gemappt auf Storage |
|---|---|---|
| `tenant` | (egal) | `project / _tenant` |
| `user` | `<login>` | `project / _user_<login>` |
| `project` | `<projectId>` | passthrough |
| `think-process` | `<processId>` | passthrough |

Reads übersetzen die Storage-Reference zurück in die Wire-Form. Das ist auch der Grund, warum es `tenant`-Settings im UI weiterhin gibt — nur die Persistenz wurde konsolidiert.

### Resolution — zwei getrennte Cascaden

`SettingService` exposiert **zwei** Lookup-APIs, mit unterschiedlichem Scope. Sie sind absichtlich getrennt, damit per-User-Präferenzen nicht versehentlich Tenant-/Project-Defaults für sicherheitsrelevante Keys (LLM-Provider, API-Keys) überschreiben.

#### a) Project-Cascade — `getStringValueCascade(tenantId, projectId, processId, key)`

Inner-to-outer, erstes-Treffer-gewinnt. **Kein User-Layer**:

```
1. Think-Process tp:                  storage think-process/tp
2. <projectId>-Project (z.B. "p"):    storage project/p
3. _tenant-Project:                    storage project/_tenant
4. → null
```

Für alles, was sich auf den Worker-Kontext bezieht: `ai.*` (Provider, Modell, Aliase, API-Keys), `web.*` (Search-Keys), `memory.*`-Hints. Eine Cascade-Variante für Passwords gibt es als `getDecryptedPasswordCascade(...)` — gleiche Reihenfolge.

#### Empty vs. Unset — `""` bricht die Cascade, `null` nicht

Die Cascade fragt **nicht** „ist hier ein nicht-leerer Wert?", sondern „ist der Key hier gesetzt?". Damit sind drei Zustände pro Schicht unterscheidbar, und der mittlere ist der wichtige:

| Zustand der Schicht | Cascade |
|---|---|
| Key existiert nicht | läuft weiter nach außen |
| Key existiert, Wert `null` | läuft weiter nach außen |
| Key existiert, Wert `""` | **stoppt hier** und liefert `""` |

`""` ist also die kanonische Repräsentation für **„auf dieser Ebene explizit nichts"**. Consumer behandeln blank durchgängig als „nicht konfiguriert" und fallen auf ihren eigenen Default zurück (`ChatBehaviorBuilder.resolveBaseUrl` → `null` → Provider-Default; `getIntValue`/`getBooleanValue*` → `defaultValue`). Der Effekt: eine innere Schicht kann einen äußeren Wert **abschalten**, ohne ihn zu ersetzen — z.B. Tenant leitet OpenAI-Verkehr über einen Firmen-Proxy (`ai.provider.openai.baseUrl`), ein Projekt läuft mit `""` gegen den echten Provider-Default.

Es gibt dafür **keinen Platzhalter-Sentinel** (kein `-`, kein `__none__` auf dieser Ebene). Ein Magic-Value müsste jeder der Dutzenden Cascade-Consumer kennen und würde überall sonst als Literal durchschlagen. Wer explizit leer schreiben will, schreibt `""`:

- **Setting Forms:** Feld leeren — die Form-Engine entscheidet anhand der Live-Schicht zwischen `DELETE` (eigener Override) und `WRITE ""` (geerbt), siehe [setting-forms.md §6.4](setting-forms.md).
- **Admin-REST / Raw-Editor:** `PUT .../admin/settings/{referenceType}/{referenceId}/{key}` mit `{"value": "", "type": "STRING"}`. `value: null` (oder weggelassen) legt dagegen eine Zeile an, die **weiter kaskadiert** — das ist selten das, was gemeint ist.

**Ausnahme verschlüsselte Typen (`password`/`hidden`):** dort bedeutet eine leere Eingabe „nicht ändern", nicht „explizit leer" — ein Credential wird nie durch eine Leer-Eingabe gecleart (siehe §2.2).

#### b) User-API — `getUserStringValue(tenantId, userId, key)` und `getUserStringValueWithDefault(...)`

Direkter Read im `_user_<login>`-Project. **Kein Project-Layer**, optional Fallback auf `_tenant`:

```
getUserStringValue(tenantId, userId, key) :=
  storage project/_user_<userId>
  → null (kein Fallback)

getUserStringValueWithDefault(tenantId, userId, key) :=
  1. storage project/_user_<userId>
  2. storage project/_tenant              (kein <projectId>-Layer!)
  3. → null
```

Für rein per-user Präferenzen die **nicht** mit dem Projekt-Kontext gemischt werden sollen: `webui.language`, `display.timezone`, `telegram.conversation_id`, `notification.channel`, Terminal-Theme, … Der `<projectId>`-Layer wird absichtlich übersprungen — sonst „verändert" das Wechseln in ein anderes Projekt unerwartet die UI-Sprache oder die angezeigte Uhrzeit.

#### Sprache: drei Settings, drei Cascades

Sprache zerfällt in drei Konzepte mit unterschiedlichen Cascades. Aufgelöst über `LanguageResolver`:

| Setting | Bedeutung | Cascade |
|---|---|---|
| `webui.language` | UI-Chrome (Buttons, Labels). | User-only (keine Cascade). |
| `chat.language` | Sprache, in der der Assistent antwortet/zuhört. | `think-process → _user_<userId> → <projectId> → _tenant` — User-Default kann durch ein Projekt überschrieben werden (z.B. ein englisches Code-Review-Projekt für einen deutschsprachigen User). |
| `content.language` | Sprache, in der Documents/Insights/Memory-Einträge geschrieben werden. | `think-process → <projectId> → _tenant` — bewusst **ohne** User-Layer, weil Inhalte dem Projekt gehören (sonst Projekt mit Documents in drei Sprachen je nach Autor). |

Default-Fallback: konfigurierbar über die Property `vance.language.default` (`application.yml`), Code-Default `en`. `LanguageResolver` fällt auf diesen Wert zurück, wenn kein Scope-Setting greift — lokale Installationen setzen so eine installationsweite Default-Sprache (z.B. `de`), ohne per-User-Settings zu pflegen. Der Fallback wirkt über die **defaultenden** Methoden `chatLanguage()` / `contentLanguage()` (Wizard-/Template-/Setting-Form-Rendering). Die **nullable** `findChatLanguage()` / `findContentLanguage()` bleiben davon unberührt (`null` bei echter Absence). Der MemoryContextLoader rendert beide Sprachen in einem `## Languages`-Block in den System-Prompt — Engines bekommen damit ohne weiteres Zutun den richtigen Sprach-Kontext. **Hinweis:** `formatLanguageBlock` nutzt die `find*`-Auflösung und bleibt bei fehlendem Setting leer („no opinion") — der `vance.language.default`-Fallback steuert damit die Rendering-Defaults, aber (noch) nicht den Engine-Sprachblock; ihn dort greifen zu lassen ist ein bewusster Verhaltenswechsel, der zur Umstellung der Prompts auf Englisch gehört (siehe `planning/archive/prompt-language-english-migration.md`). Der historische `context.language`-Key existiert nicht mehr; eine Migration ist „manuell" (Settings-Rows ersetzen, der Resolver liest den alten Key nicht).

#### Timezone: `display.timezone`

Die anzuzeigende Zeitzone des Users ist ein einzelnes per-user Setting `display.timezone` (IANA-ID, z.B. `Europe/Berlin`), aufgelöst über `TimezoneResolver` via `getUserStringValueWithDefault` — Cascade `_user_<userId> → _tenant`, Code-Fallback `UTC`. Konsumenten:

- der **Current-Date-Block** im Prompt (rendert in der User-Zone statt Server-Zone — siehe [prompt-caching](prompt-caching.md) §5b),
- das **`current_time`**-Tool (Default-Zone ohne expliziten `zone`-Parameter),
- der **Scheduler** (`scheduler_set` schreibt die User-Zone beim Anlegen ins YAML — [scheduler](scheduler.md) §10c).

Der `PromptDateContextResolver` (vance-brain) liftet dafür `Process → Session → userId` und ist headless-fest. Gesetzt wird `display.timezone` im Web-UI-Profil (Timezone-Selektor mit Browser-Default-Seed beim ersten Laden) oder im Foot-CLI über `/timezone`; beide schreiben über den self-service `PUT /brain/{tenant}/profile/settings/display.timezone`-Pfad (Key steht in der Profile-Allowlist).

Für Passwords analog: `getDecryptedUserPassword(tenantId, userId, key)` — direct, kein Fallback (per-user Secrets sind explicit).


---

## 4. Datenmodell

### MongoDB Collection: `settings`

```javascript
{
  _id: ObjectId,
  tenantId: "acme",
  referenceType: "project",                  // project | think-process
  referenceId: "_tenant",                     // siehe Storage-Layer §3
  key: "ai.providers.anthropic.api_key",     // Dot-Notation, hierarchisch
  type: "PASSWORD",                          // STRING | INT | LONG | DOUBLE | BOOLEAN | HIDDEN | PASSWORD
  value: "enc:aes256:...",                   // bei PASSWORD/HIDDEN verschlüsselt, sonst Klartext
  description: "Anthropic API Key",          // optional, für UI/Doku
  createdAt: ISODate,
  updatedAt: ISODate
}

// Compound index:
// { tenantId: 1, referenceType: 1, referenceId: 1, key: 1 }  — unique
```

### Bootstrap-Reihenfolge

Damit Settings ins `_tenant`-Project geschrieben werden können, muss das Project bei Settings-Operationen bereits existieren. Zwei Pfade:

- **Demo-Tenant `acme`:** `InitBrainService` ruft `homeBootstrapService.ensureVance(ACME)` direkt vor `InitSettingsLoader.loadIfPresent()` — der Loader landet seine YAML-Einträge in `(project, _tenant)` ohne dass der Caller das wissen muss.
- **Andere Tenants:** `_tenant` wird beim ersten User-Login per `AccessController` lazy angelegt (idempotent), bevor Settings über die Admin-REST gesetzt werden können.

---

## 5. Namenskonventionen (Keys)

Dot-Notation, gruppiert nach Bereich:

### Präferenzen (per-user)

```
display.timezone                     string     "Europe/Berlin"
webui.language                       string     "de"
chat.language                        string     "de"
```

Per-user Keys (Storage im `_user_<login>`-Project, Cascade User → `_tenant`). `display.timezone` + `webui.language` sind über den self-service Profile-Endpoint schreibbar; siehe §3b.

### LLM

```
llm.default_model                    string     "claude-sonnet-4"
llm.planning_model                   string     "claude-sonnet-4"
llm.execution_model                  string     "claude-sonnet-4"
llm.light_model                      string     "gemini-2.5-flash"
llm.providers.anthropic.api_key      password   "sk-ant-..."
llm.providers.anthropic.priority     int        1
llm.providers.google.api_key         password   "AIza..."
llm.providers.google.priority        int        2
llm.providers.ollama.endpoint        string     "http://localhost:11434"
llm.failover.enabled                 boolean    true
llm.failover.max_retries             int        2
llm.failover.fallback_to_local       boolean    true
```

### Credentials (externe Services)

```
credentials.jira.type                string     "oauth2"
credentials.jira.access_token        password   "eyJ..."      # der Jira-Konnektor nutzt ihn
credentials.jira.refresh_token       password   "dGhp..."
credentials.jira.instance_url        string     "https://acme.atlassian.net"
credentials.google_drive.type        string     "oauth2"
credentials.google_drive.token       password   "ya29..."
credentials.slack.webhook_url        password   "https://hooks.slack.com/..."
```

### Features

```
features.brain_linker_enabled              boolean    true
features.auto_continue                     boolean    false
features.max_think_processes_per_project   int        20
features.max_concurrent_think_processes    int        5
```

### Think-Process-Defaults

```
process.stop_after_each_task         boolean    true
process.max_depth                    int        5
process.allow_dynamic_children       boolean    true
process.auto_promote_results         boolean    false
```

### Connectors

```
connectors.sync_interval_minutes     int        60
connectors.max_per_project           int        10
```

### Routing

```
routing.fallback.recipe              string     hactar
```

Recipe-Name, der beim selector-routed `process_spawn` gespawnt wird,
wenn der Trigger-gated Selector NONE liefert (User-Text triggert keine
Spezial-Recipe). Empty-String = kein Fallback (Caller bekommt NONE
zurück und entscheidet selbst). Siehe
[recipe-routing.md](recipe-routing.md) §6.

---

## 6. API

### Settings lesen

```
GET /api/settings?scope=account/acc_mike
  → Alle Settings dieses Accounts (passwords maskiert)

GET /api/settings?scope=project/proj_5&key=llm.*
  → Alle LLM-Settings dieses Projekts

GET /api/settings/resolved?scope=think-process/tp_12&account=acc_mike&project=proj_5
  → Aufgelöste Settings (Kaskade angewendet), zeigt effektive Werte
  → Inkl. "source" Feld: woher kommt der Wert (tenant/team/project/account/engine)
```

Response:
```json
{
  "settings": [
    {
      "key": "llm.default_model",
      "type": "string",
      "value": "claude-sonnet-4",
      "source": "account/acc_mike"
    },
    {
      "key": "llm.providers.anthropic.api_key",
      "type": "password",
      "value": "***",
      "source": "project/proj_5"
    },
    {
      "key": "quota.monthly_tokens",
      "type": "int",
      "value": 5000000,
      "source": "project/proj_5"
    }
  ]
}
```

### Settings schreiben

```
PUT /api/settings
  Body: {
    "scope": { "type": "account", "id": "acc_mike" },
    "key": "llm.providers.anthropic.api_key",
    "type": "password",
    "value": "sk-ant-new-key-123"
  }
  → Gespeichert (verschlüsselt bei password)
```

### Settings löschen

```
DELETE /api/settings?scope=account/acc_mike&key=llm.default_model
  → Override entfernt, fällt auf nächste Scope-Ebene zurück
```

### Bulk-Operations

```
PUT /api/settings/bulk
  Body: {
    "scope": { "type": "project", "id": "proj_5" },
    "settings": [
      { "key": "quota.monthly_tokens", "type": "int", "value": 5000000 },
      { "key": "llm.providers.anthropic.api_key", "type": "password", "value": "sk-..." }
    ]
  }
```

---

## 7. CLI

```
vance settings list
  llm.default_model          = claude-sonnet-4     (account)
  llm.light_model            = gemini-2.5-flash    (tenant)
  ai.llm.budget.daily        = 5                   (tenant)
  ai.llm.budget.monthly      = 50                  (project)
  credentials.jira.api_key   = ***                 (account)

vance settings get llm.default_model
  claude-sonnet-4 (source: account/acc_mike)

vance settings set llm.default_model claude-opus-4
  Updated: llm.default_model = claude-opus-4 (account/acc_mike)

vance settings set credentials.jira.api_key --type password
  Enter value: ****
  Updated: credentials.jira.api_key = *** (account/acc_mike)

vance settings delete llm.default_model
  Deleted: llm.default_model (account/acc_mike)
  Effective value now: claude-sonnet-4 (from: tenant/tenant_acme)

vance settings resolved --engine tp_12
  → Zeigt alle effektiven Settings mit Herkunft
```

---

## 8. Im Brain (intern)

```java
@Service
public class SettingsService {

    // Resolvet einen Setting-Wert durch die Scope-Kaskade
    public <T> T get(String key, Class<T> type, SettingsContext ctx) {
        // ctx enthält: thinkProcessId, accountId, projectId, teamId, tenantId
        // Prüft: engine → account → project → team → tenant → default
    }

    // Resolvet ein Secret (entschlüsselt) — der Pfad für kompilierten
    // Server-Code mit festem Key. Liest beide verschlüsselten Typen.
    // NUR intern nutzen, nie an API/Client zurückgeben
    public String getSecret(String key, SettingsContext ctx) {
        Setting s = resolve(key, ctx);
        if (!s.getType().encrypted()) throw ...;
        return decrypt(s.getValue());
    }

    // Resolvet ein Secret für eine authored {{secret:…}}-Referenz.
    // Gibt nur HIDDEN heraus, PASSWORD wirft SecretAccessDeniedException.
    public String getReferenceSecret(String key, SettingsContext ctx) { ... }

    // Alle Settings für einen Scope
    public List<Setting> list(Scope scope) { ... }

    // Alle effektiven Settings (Kaskade aufgelöst)
    public List<ResolvedSetting> resolved(SettingsContext ctx) { ... }
}
```

### LLM-Factory nutzt Settings

```java
public ChatClient createForSession(Session session, String purpose) {
    SettingsContext ctx = SettingsContext.from(session);
    
    String model = settings.get("llm." + purpose + "_model", String.class, ctx);
    String provider = determineProvider(model, ctx);
    String apiKey = settings.getSecret("llm.providers." + provider + ".api_key", ctx);
    
    return ChatClient.builder()
        .model(provider, model)
        .apiKey(apiKey)
        .build();
}
```

---

## 9. Desktop / Web UI

Settings-Seite im Client, gruppiert nach Bereich:

```
Settings
├── LLM
│   ├── Default model:     [claude-sonnet-4  ▼]     (account)
│   ├── Planning model:    [claude-sonnet-4  ▼]     (tenant default)
│   ├── Light model:       [gemini-2.5-flash ▼]     (tenant default)
│   ├── Anthropic API Key: [••••••••••] [Edit]       (project)
│   └── Google API Key:    [Not set]    [Set]        
│
├── Quotas
│   ├── Daily tokens:      [500,000]                 (account)
│   └── Monthly tokens:    [5,000,000]               (project)
│
├── Integrations
│   ├── Jira:              Connected ✓  [Revoke]     (account)
│   ├── Google Drive:      Connected ✓  [Revoke]     (account)
│   └── Slack:             Not connected [Connect]
│
├── Think-Process Defaults
│   ├── Stop after task:   [✓]                       (tenant default)
│   └── Max depth:         [5]                       (tenant default)
│
└── Features
    ├── Brain Linker:      [✓]                       (tenant)
    └── Auto-continue:     [ ]                       (account)

(source) zeigt woher der Wert kommt — hover für Details
```

---

## 10. Zusammenfassung

```
Alles ist ein Setting.
Settings haben Typen: string, int, double, boolean — plus die Schutzklassen hidden und password.
Beide verschlüsselten Typen werden verschlüsselt gespeichert und nie im Klartext zurückgegeben.
Nur hidden ist über eine {{secret:…}}-Referenz auflösbar; password liest nur Server-Code.
Settings leben auf Scope-Ebenen: Tenant → Team → Projekt → Account → Think-Process.
Niedrigere Ebene überschreibt höhere.
Ein System, ein Codepfad, ein API.
```

---

*Siehe auch: identity-credentials | [llm-resource-management](llm-resource-management.md) | [architecture-scopes-clients](architecture-scopes-clients.md)*
