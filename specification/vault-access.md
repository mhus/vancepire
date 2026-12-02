# Vault Access — Secret-Manager (extern oder Settings)

> Ein Secret-Kanal mit **einer** Referenzform, integriert in die bestehende
> `{{secret:…}}`-Schicht. Dahinter hängt entweder ein externer Manager
> (Infisical) oder — ohne jede Konfiguration, als Default — Vancetopes eigene
> `hidden`-Settings. Secrets werden **nie** in Vancetope im Klartext gehalten,
> sondern zur Laufzeit **server-seitig** aufgelöst und überall dort nutzbar, wo
> Vancetope schon Secrets kennt — Tool-Templates, SMTP, REST-Tools, **und** der
> `secrets:`-Block in Compose. Zusätzlich lassen sich Secrets über zwei LLM-Tools
> **provisionieren** (server-seitig generiert, ohne dass das Modell den Wert sieht)
> bzw. schreiben.
>
> Status: v1 produktiv. Provider: **`settings`** (Default, kein Setup) und
> **Infisical** (self-hostbar); weitere Manager (HashiCorp/OpenBao, Bitwarden
> Secrets Manager) docken über dieselbe SPI an.
>
> Settings sind über dieselbe Schicht referenzierbar. `PASSWORD` bleibt dabei für
> Agenten und Skripte weder lesbar noch schreibbar, ist aber von Konnektoren
> **benutzbar**; `HIDDEN` ist für Secrets, die ein Skript oder Compose-Task selbst
> auflösen muss (§4.1/§4.2).
>
> Siehe auch [`settings-system.md`](settings-system.md) (Setting-Typen §2,
> Scope-Cascade §3), `damogran-system.md` (Compose).
> Herleitung der Typ-Schranke: `planning/setting-type-hidden.md`.

## 1. Modell

Ein Secret hat eine **Referenz** (`vault:<key>`), nie einen Wert im Dokument. Die
Auflösung passiert server-seitig zum Zugriffszeitpunkt; der Wert verlässt den
Server nur in den ausgehenden Call (HTTP-Header, exec-Environment). Ein Agent
schreibt Referenzen, nie Werte.

## 2. Bindung — ein Vault pro Scope, kaskadiert

Die Vault-Verbindung ist eine Gruppe cascading Settings unter `vault.*`:

| Key | Bedeutung |
|-----|-----------|
| `vault.type` | Provider-Diskriminator (`settings` \| `infisical`) — **leer = `settings`** |
| `vault.baseUrl` | Endpoint (Infisical-Cloud oder self-hosted) |
| `vault.project` | Infisical Project-/Workspace-ID |
| `vault.environment` | Environment-Slug (`prod`, …) |
| `vault.path` | Default-Folder (`/`) |
| `vault.clientId` | Machine-Identity Client-ID (Universal Auth) |
| `vault.clientSecret` | Machine-Identity Client-Secret (`PASSWORD`, verschlüsselt) |

**Pro Scope genau eine Bindung.** `VaultService` bestimmt den **innersten**
Cascade-Layer (user → project → tenant), der `vault.type` trägt, und liest **alle**
Keys aus genau diesem Layer — atomar, damit eine teil-konfigurierte User-Ebene
nicht eine gemischte clientId/clientSecret-Bindung zusammensetzt. Eine auf
User-Ebene gesetzte Bindung gewinnt so als Ganzes über die Projekt-Bindung, diese
über die tenant-weite `_tenant`-Bindung. Headless-/Service-Runs (kein User) fallen
sauber auf Projekt/Tenant. Konfiguriert wird über das Setting-Form *Vault*
(Profile für User-Scope, Workspace für Projekt-Scope). Ein **tenant-weiter**
Default-Vault lässt sich alternativ beim Boot seeden — die `vault.*`-Keys im
Init-Settings-Template (`qa/init-settings.yaml.dist`) landen über
`InitSettingsLoader` genau im `_tenant`-Layer, den die Kaskade als Fallback liest.

### 2.1 Default ohne Konfiguration: der Settings-Vault

Ist auf **keinem** Layer ein `vault.type` gesetzt, ist das **kein Fehler** — der
Zugriff fällt auf den `settings`-Provider zurück (§3.1). `{{secret:vault:<key>}}`
funktioniert damit ohne jede Konfiguration, und ein Dokument, das gegen
`vault:my-token` geschrieben wurde, bleibt gültig, wenn später Infisical gebunden
wird: der **Wert** zieht um, die **Referenz** nicht. Genau dafür ist das
provider-agnostische Prefix da.

Praktische Folge: `vault:` ist von Tag 1 die eine agenten-taugliche Referenzform.
Wer nichts extern betreiben will, benutzt sie trotzdem — und wächst später ohne
Dokument-Änderung in einen externen Manager hinein.

`VaultService.isConfigured(scope)` sagt weiterhin „**externer** Manager gebunden"
und ist **keine** Vorbedingung für einen Read — nur für Status-Anzeigen gedacht,
nie um den Vault-Pfad zu überspringen. Welcher Vault einen Call bedient hat,
steht auf einer **eigenen** Serie — `vance.vault.bindings{outcome=settings|external}`
—, damit sichtbar bleibt, wie viele Installationen ohne externen Manager laufen.
Bewusst nicht in die Ergebnis-Metrik gefaltet: deren `outcome`-Werte sind
*terminale* Ausgänge, und `success / sum(outcomes)` soll eine Erfolgsquote sein.
Ein zusätzlicher Binding-Wert in derselben Serie zählte jeden Call der
Default-Installation doppelt und drückte die Quote auf 50 %.

## 3. Provider

`VaultProvider` (SPI, `vance-shared`): `type()` + `readSecret(binding, scope, key)` +
`writeSecret(binding, scope, key, value)` (Default `UnsupportedOperationException`)
+ `requiresEndpoint()` (Default `true`).
`VaultService` selektiert den Provider per `vault.type`. Provider sind stateless —
sie bekommen die aufgelöste `VaultBinding` pro Call.

`InfisicalVaultProvider` (`vance-brain`) delegiert an `InfisicalClient`: Universal-
Auth-Login (`POST /api/v1/auth/universal-auth/login`) mit Access-Token-Cache pro
`(baseUrl, clientId)` + einmaligem 401-Refresh-Retry; Secrets über die v4-API
(`/api/v4/secrets/{name}` mit `projectId`/`environment`/`secretPath`, Wert unter
`secret.secretValue`). Ältere self-hosted Instanzen brauchen ggf. eine andere
API-Version.

## 4. Referenz-Grammatik

Festes, provider-agnostisches Prefix `vault:` (welcher Manager dahinter hängt,
sagt allein `vault.type` — ein Provider-Wechsel invalidiert keine Referenzen):

```
{{secret:vault:<key>}}
```

hängt in `SettingsSecretResolver` neben den bestehenden Scopes
(`project:`/`tenant:`/`user:`/Cascade-Default). Ein Fehler (Provider nicht
erreichbar, Auth abgelehnt) fällt **fail-closed** auf leer + WARN — der abhängige
Call scheitert dann mit 401, statt zu propagieren. Eine **fehlende Bindung** ist
kein Fehler mehr: sie wählt den Settings-Vault (§2.1).

### 4.0a Das Gegenstück: `{noop}` für ein erklärtes Literal

```
{noop}sk-abc123
```

Ein Wert, der mit `{noop}` beginnt, wird **wörtlich** genommen: Prefix ab, keine
Auflösung. Die Schreibweise ist die von Spring Securitys
`DelegatingPasswordEncoder`. Gültig überall, wo `{{secret:…}}` gültig ist.

**Ob ein Credential als Referenz oder im Klartext steht, entscheidet der
Einsteller** — diese Schicht trifft die Wahl nicht. Was sie liefert, ist eine
Notation, in der die Wahl *sichtbar* ist: ein nackter Literalwert geht ohnehin
unverändert durch, `{noop}` ist also zuerst eine **Erklärung** und erst danach
ein Mechanismus. Zwingend nötig wird es für einen Literalwert, der selbst `{{`
enthält. Ein Literal, das mit `{noop}` beginnen soll, schreibt sich
`{noop}{noop}…`.

Umgesetzt ist es in `SecretResolver` selbst, nicht in den Implementierungen: eine
Implementierung liefert nur noch `substitute`/`substituteForConnector`, das
Literal fängt die Default-Methode `resolve` ab. Der Unterschied ist nicht
akademisch — der Passthrough-Resolver, den `McpConnection`, `RestHttpInvoker` und
`McpHttpTransport` ohne injizierten Resolver benutzen, hätte das Prefix sonst in
einen `Authorization`-Header durchgereicht. (Aus demselben Grund heißt die
Konstante `SecretResolver.PASSTHROUGH` und nicht mehr `NOOP`: sie bedeutet das
Gegenteil von `{noop}`.)

Erster großer Konsument sind die Quellen-Konfigurations-Dokumente von Zarniwoop —
dort steht das Credential in einer Datei, und ob es eine Referenz oder ein
erklärter Klartext ist, muss man der Datei ansehen können.

### 4.1 Wer auflösen darf: Konnektor vs. dynamisches Element

Das Kriterium ist **nicht**, ob eine Referenz im Spiel ist — sondern **wer den
Wert liest**:

| Aufrufer | Beispiele | darf auflösen |
|---|---|---|
| **Konnektor** (Operator-Config) | SMTP-/IMAP-Tool-Dokument, REST- und MCP-Tool-Pack | `PASSWORD` **und** `HIDDEN` |
| **Dynamisches Element** | Skript-`vance.secret(…)` (JS/Python), Compose-`secrets:` | nur `HIDDEN` |

Ein Konnektor ist Konfiguration, kein dynamisches Element — auch wenn seine
Config eine `{{secret:…}}`-Referenz enthält. Deshalb bleibt ein Credential, das
nur er benutzt, `PASSWORD`: **verwendbar, aber für Agenten und Skripte weder
lesbar noch schreibbar.** Genau das ist der Sinn der beiden Typen. Ohne diese
Trennung würde jede vom Operator eingerichtete Tool-Credential `HIDDEN` werden
und `PASSWORD` bliebe nur für das, was kompilierter Code mit festem Key liest —
die Unterscheidung wäre praktisch wertlos.

Technisch: `SecretResolver` hat zwei Wege. `resolve(…)` ist der **restriktive**
Default (nur HIDDEN), `resolveForConnector(…)` liest beide Typen. Der Default ist
absichtlich der engere — eine Implementierung, die die Trennung nicht kennt, wird
dadurch nur **schmaler**, nie breiter. Die drei dynamischen Surfaces rufen
unverändert `resolve`; die acht Konnektor-Stellen (REST-Invoker, MCP-Transport +
-Connection, SMTP-, IMAP-Factory) rufen `resolveForConnector`.

Trifft ein dynamisches Element auf ein `PASSWORD`-Setting, substituiert es
**nicht** leer, sondern wirft eine `SecretAccessDeniedException` mit Key und
Lösung. Grund: ein verweigertes Secret wäre sonst von einem fehlenden nicht
unterscheidbar und käme unten als opaker 401 an — dieselbe Logik wie bei
`OAuthExpiredException`. Pro Kanal kommt das als JS-`Error`, HTTP 403
(Python-Endpunkt) bzw. sichtbare Compose-Task-Failure an.

**`vault:` folgt dem Provider.** Bei einem externen Manager ist kein Setting-Typ
im Spiel. Beim **Settings-Vault** (Default, §2.1) sind es Settings — und dort
gilt HIDDEN-only, weil der Aufrufer in diesem Fall ein dynamisches Element ist.

**Reservierte Keys — R3, unabhängig vom Typ.** Da Konnektoren `PASSWORD` lesen,
trennt der Typ allein den Provider-Key nicht mehr von einer Referenz. Ein
Tool-Dokument benennt Ziel-URL und Header nebeneinander; ein
`{{secret:project:ai.provider.openai.apiKey}}` im Header ginge also dorthin, wohin
dasselbe Dokument zeigt. `SecretReferenceKeyPolicy` lehnt Keys aus
`vance.settings.secret-reference-deny-keys` deshalb **vor jedem Lookup** ab — auf
beiden Wegen (`resolve` und `resolveForConnector`) und unabhängig davon, ob das
Setting überhaupt existiert (sonst wäre es ein Probier-Kanal). Bewusst eine
eigene Liste neben `agentWriteDenyKeys`: gleiche Grammatik, aber Schreiben und
Auflösen sind verschiedene Fragen — und deshalb auch verschieden lange Listen
(z.B. `kit.token.*` steht nur auf der Schreib-Liste, weil ein
Provisioning-Dokument den Key legitim *referenziert*).

**Die `vault:`-Ausnahme ist eine Ausnahme der Resolver-Ebene, keine Lücke.**
`SettingsSecretResolver` nimmt den `vault:`-Scope von der Prüfung aus, weil ein
Vault-Key in der Regel einen Eintrag in einem *fremden* Namensraum benennt: ein
Infisical-Secret namens `ai.provider.openai.apiKey` ist nicht das gleichnamige
Setting, und es abzulehnen wäre eine Ablehnung wegen einer zufälligen
Schreibgleichheit. Seit der **Settings-Vault** der Default ist, gilt diese
Begründung für ihn aber nicht mehr — der Key, den er bekommt, **ist** ein
Setting-Key und geht wörtlich an `getReferenceSecretCascade`. Also wendet
`SettingsVaultProvider.readSecret` die Liste **selbst** an, vor jedem Lookup. Ein
externer Manager tut das nicht. Damit bleibt die zweite Schranke („ein
reservierter Key ist über seinen Namen unerreichbar, egal welchen Typ er hat")
für die Default-Installation intakt, ohne über fremde Vaults etwas zu behaupten.

### 4.2 Schreibseite: `PASSWORD` ist für Agenten unberührbar

Symmetrisch zum Lesen. Es gibt genau zwei agenten-erreichbare
Setting-Schreibpfade — `tool_template_apply` und der Kit-Install — und für beide
gilt (`SettingWriteOrigin.AGENT`):

| Regel | Wirkung |
|---|---|
| **W1** | ein bestehendes `PASSWORD`-Setting wird nie überschrieben |
| **W3** | Keys aus `vance.settings.agent-write-deny-keys` (Default `ai.provider.*,vault.*,store.*,kit.*,ai.llm.budget.*`) darf ein Agent überhaupt nicht schreiben — unabhängig vom Typ und davon, ob das Setting existiert. Lese-Gegenstück ist `secretReferenceDenyKeys` (§4.1) |

**Der Typ folgt der Nutzung, nicht der Herkunft.** Ein Kit-Template, das eine
SMTP- oder REST-Credential installiert, schreibt `PASSWORD` — auch wenn ein Agent
den Apply ausgelöst hat und der Wert einmal durch den Modell-Kontext lief. Eine
einmalige Exposition beim Schreiben rechtfertigt keine dauerhafte Schwächung des
Credentials, das danach nur ein Konnektor benutzt. `HIDDEN` schreibt nur, wer
weiß, dass ein Skript oder ein Compose-Task den Wert selbst auflösen muss — etwa
`vault_secret_generate`.

W3 ist ein Property und **kein** Setting — als Setting könnte ein Agent mit
Settings-Schreibrecht seine eigenen Rechte erweitern.

## 5. Compose-Injektion (`secrets:`)

Ein `exec`-Task deklariert eine `secrets:`-Map (env-Name → Referenz). Die Werte
werden zur Run-Zeit aufgelöst und als **sealed environment** in genau diesen
Befehl injiziert (**RUNNER-Target only**; der Runner nimmt sie im `env`-Argument von `exec.start`):

```yaml
tasks:
  - type: exec
    secrets:
      DEPLOY_TOKEN: vault:deploy-token
    command: 'curl -H "Authorization: Bearer $DEPLOY_TOKEN" …'
```

Env-Namen sind parse-validiert (Identifier). Zwei Leak-Kontrollen:

- **State-Deny-List:** der exec-State-Wrapper überspringt injizierte Secret-Namen
  in der env-Delta-Serialisierung, damit ein Script, das denselben Namen neu setzt,
  ihn nicht in den State-Store persistiert (die Prozess-env-Form ist ohnehin über
  den Baseline-Snapshot ausgeschlossen).
- **Output-Masking:** ein `SecretMasker` ersetzt bekannte injizierte Werte im
  LLM-/Dokument-facing Ergebnis-log durch `***` (best-effort, exakter Substring).

## 6. Script-Zugriff (`vance.secret`)

Scripts pullen Secrets über `vance.secret('<ref>')` (volle Grammatik) — der
leak-freie Pull, Gegenstück zur Compose-env-Injektion. Der Wert lebt nur in einer
Script-Variable, nie in env oder State.

- **JS (in-JVM)**: `ScriptSecretApi` auf `vance.secret`, resolved direkt über den
  `SecretResolver` mit dem gebundenen Run-Scope (nie script-supplied). Gepullte
  Werte gehen in einen Per-Run-Tee; ein String-Return wird maskiert.
- **Python (subprocess)**: `vance.py` `secret(ref)` → `GET /brain/{tenant}/script/secret`
  (nur mit SCRIPT_RUN-Token). Server-seitig recordet ein runId-gekeyter
  `ScriptSecretAccumulator` die gepullten Werte; `ExecJobRenderer` maskiert damit
  stdout/stderr des Runs.

Grenze: die Capability hängt an der Standard-Script-API — verfügbar dort, wo auch
`vance.documents` verfügbar ist (Cortex-Spawn). Python-Läufe auf dem Runner (Cortex-Python, `exec_run`) bekommen keinen SCRIPT_RUN-Token und haben den Vertrag
nicht.

## 7. Write-Tools

Beide `deferred` + non-primary (opt-in, sensibel), gated auf Projekt-Scope
`Action.WRITE`:

- **`vault_secret_generate(key, [format], [length])`** — erzeugt den Wert
  server-seitig (`SecureRandom`; `alphanumeric`/`hex`/`uuid`), schreibt ihn und
  gibt **nur** die Referenz zurück, nie den Wert. Der leak-freie Weg,
  Credentials zu provisionieren.
- **`vault_secret_set(key, value)`** — schreibt einen mitgegebenen Wert (der per
  Definition schon durch den Modell-Kontext lief); echot ihn nicht zurück.

Provider-seitig ist Write ein Create-or-Update (PATCH→POST); der harte Backstop
bleibt der Scope der Machine-Identity — ein read-only Token lässt den Write
fehlschlagen, egal was das Vancetope-Gate sagt.

### 7.1 Git-Credentials — der Namensraum `credential.*`

Ein Git-Token ist ein verschlüsseltes Setting (PASSWORD oder HIDDEN) unter dem festen Schlüssel
`credential.git.<user>@<host>` (`GitCredentialKey`; Projekt gewinnt gegen `_tenant`, je Konto). Das Modell
wählt kein Credential: der Host der `repoUrl` (bei mehreren Konten der User in der URL, `https://user@host/…`)
wählt den Eintrag, ohne Eintrag ist das Repository öffentlich, `public: true` erzwingt das. Gelesen wird nur von
Servercode (`GitCredentialStore.token` → `getDecryptedPassword`, mit Audit); `credential.*` steht deshalb im Default von
`vance.settings.secret-reference-deny-keys`, damit weder Skript noch Compose-Task noch Modell es per
`{{secret:…}}` auflösen kann. Geschrieben wird es wie jedes Secret (Settings-Panel, anus, `vault_secret_set`);
ein neuer Wert unter demselben Schlüssel ist die Re-Authentifizierung — es gibt keinen Cache.

- **`git_login(host, user)`** — prüft, dass der Schlüssel da und lesbar ist, und meldet Schlüssel, Scope
  (`project`/`tenant`) und `ready`; den Token nie. Fehlt er: *„Key credential.git.<user>@<host> not found. Store the
  token under exactly that key first … then call git_login again“*, damit das Modell reagieren kann. Gate: Projekt-`READ`.
- **`git_logout(host, user)`** — widerruft das Credential des Projekts (Projekt-`WRITE`); das mandantenweite
  löscht nur ein Administrator in den Settings.

Beide `deferred` + non-primary. Der Schlüssel ist nie ein Tool-Argument — die Quelle ist fest, nicht frei wählbar.

## 8. Sicherheit & v1-Grenzen

- **Settings sind nur als `HIDDEN` referenzierbar** (§4.1/§4.2). Bis zur
  Einführung des Typs gab die `{{secret:…}}`-Schicht **jedes** verschlüsselte
  Setting an Modelle und Skripte heraus — inklusive `vault.clientSecret`, also
  des Vault-Credentials selbst, womit ein Skript den Vault komplett auslesen
  konnte. Das ist geschlossen; `PASSWORD` ist für Agenten weder lesbar noch
  schreibbar.
- **Leak-Umkehr beim Schreiben:** Lesen exponiert den Wert nie ans Modell; ein
  über `vault_secret_set` geschriebener Wert lief dagegen schon durch den Kontext.
  Für echte Geheimhaltung `vault_secret_generate` nutzen.
- **Masking ist best-effort:** nur exakte Roh-Werte im Ergebnis-log; transformierte
  Formen (base64, url-encoded, in eine andere Variable kopiert) rutschen durch.
  Live-Exec-Tail und server-lokale Exec-Logfiles sind in v1 **nicht** maskiert.
  Bei `vance.secret` (Script-Pull) wird ein JS-String-Return bzw. Python-stdout
  maskiert — ein Objekt-Graph-Return bzw. console/log-Ausgaben nicht.
- **RUNNER-only:** `secrets:`-Injektion auf CLIENT/DAEMON-Targets wird mit Warnung
  ignoriert (kein sealed-env-Kanal dorthin).
- **Kein Value-Cache** in v1 (Token-Cache im Client ja); ein Remote-GET pro
  Resolve, konsistent mit der bestehenden `{{secret:project:}}`-Auflösung.

## 9. Implementierung

`vance-shared`: `de.mhus.vance.shared.vault.{VaultProvider, VaultService,
VaultBinding, VaultScope, VaultException, SettingsVaultProvider}`. `vance-brain`:
`de.mhus.vance.brain.vault.{InfisicalVaultProvider, InfisicalClient,
ComposeSecretResolver, SecretMasker, ScriptSecretAccumulator, VaultToolSupport,
VaultSecretGenerateTool, VaultSecretSetTool}`, plus `secrets:`-Verarbeitung in
`damogran.{DamogranManifest, DamogranManifestParser, ComposeExec,
WorkspaceComposeExec, ExecDamogranTask, DamogranTaskSupport}`, der `vault:`-Scope in
`tools.rest.SettingsSecretResolver`, und der Script-Pull über
`script.{VanceScriptApi.ScriptSecretApi, ScriptSecretController}` +
`tools.exec.ExecJobRenderer`-Masking + `python-helpers/vance.py`. Setting-Form
`_vance/setting_forms/vault.yaml`, Manual `_vance/manuals/vault-secrets.md`.

Die Typ-Schranke aus §4.1/§4.2 liegt in `vance-shared`:
`settings.{SettingType (Prädikate encrypted/referenceReadable),
SecretAccessDeniedException, SettingWriteOrigin, AgentSettingKeyPolicy}` plus
`SettingService.{getReferenceSecret, getReferenceSecretCascade,
getReferenceUserSecret, setAgentSecret, setEncryptedSecret}`. Origin-Threading in
`brain.kit.{KitService, KitInstaller, TemplateApplier}`. Bestandsdaten:
`shared.schema.migrations.Migrator_2026_08_11_001_HiddenSettingType`.
