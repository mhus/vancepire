# Vault Access — secret manager (external or settings)

> A secret channel with **one** reference form, integrated into the existing
> `{{secret:…}}` layer. Behind it hangs either an external manager
> (Infisical) or — without any configuration, as the default — Vancetope's own
> `hidden` settings. Secrets are **never** held in plaintext in Vancetope,
> but resolved at runtime **server-side** and usable wherever
> Vancetope already knows secrets — tool templates, SMTP, REST tools, **and** the
> `secrets:` block in compose. In addition secrets can be **provisioned** via two LLM tools
> (generated server-side, without the model seeing the value)
> or written.
>
> Status: v1 in production. Providers: **`settings`** (default, no setup) and
> **Infisical** (self-hostable); further managers (HashiCorp/OpenBao, Bitwarden
> Secrets Manager) dock on via the same SPI.
>
> Settings are referenceable via the same layer. `PASSWORD` remains neither
> readable nor writable for agents and scripts, but is **usable** by connectors;
> `HIDDEN` is for secrets that a script or compose task has to
> resolve itself (§4.1/§4.2).
>
> See also [`settings-system.md`](settings-system.md) (setting types §2,
> scope cascade §3), `damogran-system.md` (compose).
> Derivation of the type barrier: `planning/setting-type-hidden.md`.

## 1. Model

A secret has a **reference** (`vault:<key>`), never a value in the document. The
resolution happens server-side at access time; the value leaves the
server only into the outgoing call (HTTP header, exec environment). An agent
writes references, never values.

## 2. Binding — one vault per scope, cascaded

The vault connection is a group of cascading settings under `vault.*`:

| Key | Meaning |
|-----|-----------|
| `vault.type` | Provider discriminator (`settings` \| `infisical`) — **empty = `settings`** |
| `vault.baseUrl` | Endpoint (Infisical cloud or self-hosted) |
| `vault.project` | Infisical project/workspace ID |
| `vault.environment` | Environment slug (`prod`, …) |
| `vault.path` | Default folder (`/`) |
| `vault.clientId` | Machine identity client ID (universal auth) |
| `vault.clientSecret` | Machine identity client secret (`PASSWORD`, encrypted) |

**Exactly one binding per scope.** `VaultService` determines the **innermost**
cascade layer (user → project → tenant) that carries `vault.type`, and reads **all**
keys from exactly this layer — atomically, so that a partially configured user level
does not assemble a mixed clientId/clientSecret binding. A binding set at
user level thus wins as a whole over the project binding, that over
the tenant-wide `_tenant` binding. Headless/service runs (no user) fall back
cleanly to project/tenant. Configuration is via the setting form *Vault*
(profile for user scope, workspace for project scope). A **tenant-wide**
default vault can alternatively be seeded at boot — the `vault.*` keys in the
init settings template (`qa/init-settings.yaml.dist`) land via
`InitSettingsLoader` exactly in the `_tenant` layer that the cascade reads as a fallback.

### 2.1 Default without configuration: the settings vault

If on **no** layer a `vault.type` is set, that is **no error** — access
falls back to the `settings` provider (§3.1). `{{secret:vault:<key>}}`
thus works without any configuration, and a document written against
`vault:my-token` stays valid if Infisical is bound later:
the **value** moves, the **reference** does not. That is exactly what the
provider-agnostic prefix is for.

Practical consequence: `vault:` is from day 1 the one agent-suitable reference form.
Whoever does not want to operate anything externally uses it anyway — and later grows
into an external manager without a document change.

`VaultService.isConfigured(scope)` continues to say "**external** manager bound"
and is **no** precondition for a read — intended only for status displays,
never to skip the vault path. Which vault served a call
is on a **separate** series — `vance.vault.bindings{outcome=settings|external}`
—, so that it stays visible how many installations run without an external manager.
Deliberately not folded into the result metric: its `outcome` values are
*terminal* outcomes, and `success / sum(outcomes)` is supposed to be a success rate.
An additional binding value in the same series would count every call of the
default installation twice and push the rate to 50 %.

## 3. Providers

`VaultProvider` (SPI, `vance-shared`): `type()` + `readSecret(binding, scope, key)` +
`writeSecret(binding, scope, key, value)` (default `UnsupportedOperationException`)
+ `requiresEndpoint()` (default `true`).
`VaultService` selects the provider via `vault.type`. Providers are stateless —
they get the resolved `VaultBinding` per call.

`InfisicalVaultProvider` (`vance-brain`) delegates to `InfisicalClient`: universal
auth login (`POST /api/v1/auth/universal-auth/login`) with an access token cache per
`(baseUrl, clientId)` + a one-time 401 refresh retry; secrets via the v4 API
(`/api/v4/secrets/{name}` with `projectId`/`environment`/`secretPath`, value under
`secret.secretValue`). Older self-hosted instances may need a different
API version.

## 4. Reference grammar

A fixed, provider-agnostic prefix `vault:` (which manager hangs behind it
is stated by `vault.type` alone — a provider switch invalidates no references):

```
{{secret:vault:<key>}}
```

hangs in `SettingsSecretResolver` next to the existing scopes
(`project:`/`tenant:`/`user:`/cascade default). An error (provider not
reachable, auth rejected) falls **fail-closed** to empty + WARN — the dependent
call then fails with 401 instead of propagating. A **missing binding** is
no longer an error: it chooses the settings vault (§2.1).

### 4.0a The counterpart: `{noop}` for a declared literal

```
{noop}sk-abc123
```

A value that begins with `{noop}` is taken **literally**: prefix off, no
resolution. The notation is that of Spring Security's
`DelegatingPasswordEncoder`. Valid everywhere `{{secret:…}}` is valid.

**Whether a credential stands as a reference or in plaintext is decided by the
person setting it up** — this layer does not make the choice. What it provides is a
notation in which the choice is *visible*: a bare literal value passes through
unchanged anyway, so `{noop}` is first a **declaration** and only then
a mechanism. It becomes mandatory for a literal value that itself contains `{{`.
A literal that is supposed to begin with `{noop}` is written
`{noop}{noop}…`.

It is implemented in `SecretResolver` itself, not in the implementations: an
implementation delivers only `substitute`/`substituteForConnector`, the
literal is caught by the default method `resolve`. The difference is not
academic — the passthrough resolver that `McpConnection`, `RestHttpInvoker` and
`McpHttpTransport` use without an injected resolver would otherwise have passed the prefix on
into an `Authorization` header. (For the same reason the constant is called
`SecretResolver.PASSTHROUGH` and no longer `NOOP`: it means the
opposite of `{noop}`.)

The first big consumer are the source configuration documents of Zarniwoop —
there the credential stands in a file, and whether it is a reference or a
declared plaintext must be recognizable from the file.

### 4.1 Who may resolve: connector vs. dynamic element

The criterion is **not** whether a reference is involved — but **who reads the
value**:

| Caller | Examples | may resolve |
|---|---|---|
| **Connector** (operator config) | SMTP/IMAP tool document, REST and MCP tool pack | `PASSWORD` **and** `HIDDEN` |
| **Dynamic element** | script `vance.secret(…)` (JS/Python), compose `secrets:` | only `HIDDEN` |

A connector is configuration, not a dynamic element — even if its
config contains a `{{secret:…}}` reference. That is why a credential that
only it uses stays `PASSWORD`: **usable, but neither readable
nor writable for agents and scripts.** That is exactly the point of the two types. Without this
separation every tool credential set up by the operator would become `HIDDEN`
and `PASSWORD` would remain only for what compiled code reads with a fixed key —
the distinction would be practically worthless.

Technically: `SecretResolver` has two ways. `resolve(…)` is the **restrictive**
default (HIDDEN only), `resolveForConnector(…)` reads both types. The default is
deliberately the narrower — an implementation that does not know the separation
thus becomes only **narrower**, never wider. The three dynamic surfaces call
`resolve` unchanged; the eight connector places (REST invoker, MCP transport +
connection, SMTP, IMAP factory) call `resolveForConnector`.

If a dynamic element hits a `PASSWORD` setting, it does **not** substitute
empty, but throws a `SecretAccessDeniedException` with key and
solution. Reason: a denied secret would otherwise be indistinguishable from a missing one
and would arrive below as an opaque 401 — the same logic as with
`OAuthExpiredException`. Per channel this arrives as a JS `Error`, HTTP 403
(Python endpoint) or a visible compose task failure.

**`vault:` follows the provider.** With an external manager no setting type
is involved. With the **settings vault** (default, §2.1) it is settings — and there
HIDDEN-only applies, because the caller in this case is a dynamic element.

**Reserved keys — R3, independent of the type.** Since connectors read `PASSWORD`,
the type alone no longer separates the provider key from a reference. A
tool document names target URL and header next to each other; a
`{{secret:project:ai.provider.openai.apiKey}}` in the header would thus go to wherever
the same document points. `SecretReferenceKeyPolicy` therefore rejects keys from
`vance.settings.secret-reference-deny-keys` **before any lookup** — on
both paths (`resolve` and `resolveForConnector`) and independent of whether the
setting exists at all (otherwise it would be a probing channel). Deliberately
a list of its own next to `agentWriteDenyKeys`: the same grammar, but writing and
resolving are different questions — and therefore also lists of different length
(e.g. `kit.token.*` stands only on the write list, because a
provisioning document legitimately *references* the key).

**The `vault:` exception is an exception of the resolver level, no gap.**
`SettingsSecretResolver` exempts the `vault:` scope from the check, because a
vault key usually names an entry in a *foreign* namespace: an
Infisical secret named `ai.provider.openai.apiKey` is not the setting of the same name,
and rejecting it would be a rejection because of a coincidental
spelling match. Since the **settings vault** is the default, however, this
rationale no longer holds for it — the key it gets **is** a
setting key and goes literally to `getReferenceSecretCascade`. So
`SettingsVaultProvider.readSecret` applies the list **itself**, before any lookup. An
external manager does not do that. This keeps the second barrier ("a
reserved key is unreachable via its name, whatever type it has")
intact for the default installation, without claiming anything about foreign vaults.

### 4.2 Write side: `PASSWORD` is untouchable for agents

Symmetric to reading. There are exactly two agent-reachable
setting write paths — `tool_template_apply` and the kit install — and for both
the following applies (`SettingWriteOrigin.AGENT`):

| Rule | Effect |
|---|---|
| **W1** | an existing `PASSWORD` setting is never overwritten |
| **W3** | keys from `vance.settings.agent-write-deny-keys` (default `ai.provider.*,vault.*,store.*,kit.*,ai.llm.budget.*`) may not be written by an agent at all — independent of the type and of whether the setting exists. The read counterpart is `secretReferenceDenyKeys` (§4.1) |

**The type follows the usage, not the origin.** A kit template that installs an
SMTP or REST credential writes `PASSWORD` — even if an agent
triggered the apply and the value ran through the model context once. A
one-time exposure on writing does not justify a permanent weakening of the
credential that is afterwards used only by a connector. `HIDDEN` is written only by whoever
knows that a script or a compose task has to resolve the value itself — for example
`vault_secret_generate`.

W3 is a property and **not** a setting — as a setting an agent with
settings write permission could extend its own rights.

## 5. Compose injection (`secrets:`)

An `exec` task declares a `secrets:` map (env name → reference). The values
are resolved at run time and injected as a **sealed environment** into exactly this
command (**RUNNER target only**; the runner takes them in the `env` argument of `exec.start`):

```yaml
tasks:
  - type: exec
    secrets:
      DEPLOY_TOKEN: vault:deploy-token
    command: 'curl -H "Authorization: Bearer $DEPLOY_TOKEN" …'
```

Env names are parse-validated (identifier). Two leak controls:

- **State deny list:** the exec state wrapper skips injected secret names
  in the env delta serialization, so that a script that sets the same name anew
  does not persist it into the state store (the process env form is excluded anyway via
  the baseline snapshot).
- **Output masking:** a `SecretMasker` replaces known injected values in the
  LLM/document-facing result log with `***` (best-effort, exact substring).

## 6. Script access (`vance.secret`)

Scripts pull secrets via `vance.secret('<ref>')` (full grammar) — the
leak-free pull, counterpart to the compose env injection. The value lives only in a
script variable, never in env or state.

- **JS (in-JVM)**: `ScriptSecretApi` on `vance.secret`, resolves directly via the
  `SecretResolver` with the bound run scope (never script-supplied). Pulled
  values go into a per-run tee; a string return is masked.
- **Python (subprocess)**: `vance.py` `secret(ref)` → `GET /brain/{tenant}/script/secret`
  (only with a SCRIPT_RUN token). Server-side a runId-keyed
  `ScriptSecretAccumulator` records the pulled values; `ExecJobRenderer` uses them to mask
  stdout/stderr of the run.

Boundary: the capability hangs on the standard script API — available where
`vance.documents` is also available (Cortex spawn). Python runs on the runner (Cortex Python, `exec_run`) get no SCRIPT_RUN token and do not have the contract.

## 7. Write tools

Both `deferred` + non-primary (opt-in, sensitive), gated on project-scope
`Action.WRITE`:

- **`vault_secret_generate(key, [format], [length])`** — generates the value
  server-side (`SecureRandom`; `alphanumeric`/`hex`/`uuid`), writes it and
  returns **only** the reference, never the value. The leak-free way to
  provision credentials.
- **`vault_secret_set(key, value)`** — writes a supplied value (which by
  definition already ran through the model context); does not echo it back.

Provider-side write is a create-or-update (PATCH→POST); the hard backstop
remains the scope of the machine identity — a read-only token makes the write
fail, no matter what the Vancetope gate says.

### 7.1 Git credentials — the namespace `credential.*`

A git token is an encrypted setting (PASSWORD or HIDDEN) under the fixed key
`credential.git.<user>@<host>` (`GitCredentialKey`; project wins against `_tenant`, per account). The model
chooses no credential: the host of the `repoUrl` (with several accounts the user in the URL, `https://user@host/…`)
chooses the entry, without an entry the repository is public, `public: true` forces that. It is read only by
server code (`GitCredentialStore.token` → `getDecryptedPassword`, with audit); `credential.*` is therefore in the default of
`vance.settings.secret-reference-deny-keys`, so that neither script nor compose task nor model can resolve it via
`{{secret:…}}`. It is written like any secret (settings panel, anus, `vault_secret_set`);
a new value under the same key is the re-authentication — there is no cache.

- **`git_login(host, user)`** — checks that the key is there and readable, and reports key, scope
  (`project`/`tenant`) and `ready`; never the token. If it is missing: *"Key credential.git.<user>@<host> not found. Store the
  token under exactly that key first … then call git_login again"*, so that the model can react. Gate: project `READ`.
- **`git_logout(host, user)`** — revokes the credential of the project (project `WRITE`); the tenant-wide one
  is deleted only by an administrator in the settings.

Both `deferred` + non-primary. The key is never a tool argument — the source is fixed, not freely selectable.

## 8. Security & v1 limits

- **Settings are referenceable only as `HIDDEN`** (§4.1/§4.2). Until the
  introduction of the type the `{{secret:…}}` layer handed **every** encrypted
  setting out to models and scripts — including `vault.clientSecret`, i.e.
  the vault credential itself, with which a script could read out the vault completely.
  This is closed; `PASSWORD` is neither readable nor writable for agents.
- **Leak reversal on writing:** reading never exposes the value to the model; a
  value written via `vault_secret_set`, by contrast, has already run through the context.
  For real secrecy use `vault_secret_generate`.
- **Masking is best-effort:** only exact raw values in the result log; transformed
  forms (base64, URL-encoded, copied into another variable) slip through.
  Live exec tail and server-local exec log files are **not** masked in v1.
  For `vance.secret` (script pull) a JS string return or Python stdout
  is masked — an object graph return or console/log output is not.
- **RUNNER-only:** `secrets:` injection on CLIENT/DAEMON targets is
  ignored with a warning (no sealed env channel there).
- **No value cache** in v1 (token cache in the client yes); one remote GET per
  resolve, consistent with the existing `{{secret:project:}}` resolution.

## 9. Implementation

`vance-shared`: `de.mhus.vance.shared.vault.{VaultProvider, VaultService,
VaultBinding, VaultScope, VaultException, SettingsVaultProvider}`. `vance-brain`:
`de.mhus.vance.brain.vault.{InfisicalVaultProvider, InfisicalClient,
ComposeSecretResolver, SecretMasker, ScriptSecretAccumulator, VaultToolSupport,
VaultSecretGenerateTool, VaultSecretSetTool}`, plus `secrets:` processing in
`damogran.{DamogranManifest, DamogranManifestParser, ComposeExec,
WorkspaceComposeExec, ExecDamogranTask, DamogranTaskSupport}`, the `vault:` scope in
`tools.rest.SettingsSecretResolver`, and the script pull via
`script.{VanceScriptApi.ScriptSecretApi, ScriptSecretController}` +
`tools.exec.ExecJobRenderer` masking + `python-helpers/vance.py`. Setting form
`_vance/setting_forms/vault.yaml`, manual `_vance/manuals/vault-secrets.md`.

The type barrier from §4.1/§4.2 lies in `vance-shared`:
`settings.{SettingType (predicates encrypted/referenceReadable),
SecretAccessDeniedException, SettingWriteOrigin, AgentSettingKeyPolicy}` plus
`SettingService.{getReferenceSecret, getReferenceSecretCascade,
getReferenceUserSecret, setAgentSecret, setEncryptedSecret}`. Origin threading in
`brain.kit.{KitService, KitInstaller, TemplateApplier}`. Legacy data:
`shared.schema.migrations.Migrator_2026_08_11_001_HiddenSettingType`.
