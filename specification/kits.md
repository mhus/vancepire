# Vancetope — Project Kits

> A **kit** is a bundle of skills, recipes, documents, settings and server tools that is imported from a git repo into a project. Kits are the clean answer to "my colleague has a good setup, give me that" and to reusable setups like `kernel-security`, `python-data-science`, `c-development`. Kit content lands via the respective services in Vancetope persistence — not in the project's filesystem. The kit source tree is only a transport format.
>
> **Several kits per project.** A project is specialized by *installing* kits — `security`, plus `c-development`, plus a colleague's document templates. Every installed kit remains a managed thing and can be updated individually. Separate from that is the question whether a project is itself the **source** of a kit: that is the role of the kit developer, to be chosen explicitly and a prerequisite for `export`.
>
> **Persistence:** kit content is written into Mongo on `install`/`apply` (documents via `DocumentService`, settings via `SettingService`). Server tool configs are documents too (`server-tools/<name>.yaml`) — see [server-tools.md](server-tools.md). What belongs to which kit stands under `_vance/kits/` — documents themselves (§4).
>
> See also: [recipes](recipes.md) | [skills](skills.md) | [settings-system](settings-system.md) | [server-tools](server-tools.md) | identity-credentials | project-kits-catalog
>
> Implementation track (decisions and rejected alternatives): `planning/kit-installed-multi.md`.

---

## 1. Terms

| Term | What it is |
|---|---|
| **Kit repo** | Git repo (or sub-path in a mono repo) with kit sources. Has a `kit.yaml`. |
| **Kit descriptor** | `kit.yaml` in the kit repo — name, description, `inherits`, optional metadata. |
| **Installed kit** | A kit brought in via `install`. Any number per project. Leaves an **install record** — which makes known what belongs to it, and `update`/`uninstall` are possible. |
| **Install record** | `_vance/kits/installed/<id>.yaml`. Machine-generated, completely rewritten on every update. Contains origin, the authored `kit.yaml` descriptor and all artifacts with hash and contributing layer (§4.1). |
| **Kit config** | `_vance/kits/config/<id>.yaml`. Optional and **hand-written**: update policy and order. The server reads it, never writes it (§4.2). |
| **Kit identity** | `(url, path)` of the source — not the name. Installing the same `(url, path)` again *is* an update; two kits of the same name from different sources coexist; a kit that renames itself stays the same kit. |
| **Kit source / authoring manifest** | `_vance/kits/manifest.yaml`. Says: *this project is the kit* and can be exported. At most one per project, only on explicit choice (§4.3). |
| **Apply** | One-time splat of a kit into the project, without any management. Files lose their kit identity afterwards and are "user files". No update, no export, no policy. |

**Engine ↔ recipe ↔ kit**: engines are code (Java), recipes are configurations (YAML documents), kits are **bundles** of recipes + skills + settings + tools + free documents. A kit delivers no new engines — only configuration material for the existing ones.

---

## 2. What is in a kit?

Two top-level directories, **one file per entity**. That is the basis for clean inherit/override (see §5): a child kit that contains `documents/recipes/analyze.yaml` overrides the same-named recipe of its parent kit — atomically, without merging YAML trees.

| Directory | Content | Persisted via |
|---|---|---|
| `documents/` | **All documents** — the relative path under `documents/` is 1:1 the document path in the project. The path determines the type: `skills/<name>/SKILL.md` is a skill (see [skills.md](skills.md)), `recipes/<name>.yaml` is a recipe (see [recipes.md](recipes.md)), `server-tools/<name>.yaml` is a server tool config (see [server-tools.md](server-tools.md)), everything else is a free document. A skill may bring its whole folder along (helper files, examples). | `DocumentService` with path = relative path under `documents/` |
| `settings/<key>.yaml` | One file per setting. Content: `{ type: STRING\|INT\|...\|PASSWORD, value: ..., description?: ..., encoding?: vault\|plain }`. The file name without `.yaml` is the setting key. `encoding` applies only to the encrypted types and decides whether `value` is a vault blob or the credential itself — §8.1. | `SettingService.set(...)` with `referenceType="project"` |

**Important:** the KitService does not distinguish between skills, recipes, server tools and free documents. Everything under `documents/` is on an equal footing — the meaning results from the path and is interpreted by the respective consumers (recipe loader, skill resolver, ServerToolLoader, document browser). That is the only convention the kit layer knows. Earlier versions knew a separate `tools/<name>.tool.yaml` path — that has been dropped, tool configs now travel as normal documents.

**What does not work in v1:** ThinkProcess templates, knowledge graph content, prefilled inboxes. If that comes later: each its own sub-directory, the same file-per-entity schema.

---

## 3. Kit repo structure

```
my-kit/                           ← repo root (or sub-path within a mono repo)
  kit.yaml                        ← descriptor (see §3.1)
  documents/
    onboarding.md
    architecture/overview.md
    skills/
      cve-analysis/
        SKILL.md
        examples.md
      kernel-navigation/SKILL.md
    recipes/
      analyze.yaml
      deep-think.yaml
    server-tools/
      grep-codebase.yaml
  settings/
    ai.alias.default.fast.yaml
    ai.alias.default.analyze.yaml
    tracing.llm.yaml
```

### 3.1 `kit.yaml`

```yaml
name: kernel-security
description: Linux Kernel Vulnerability Research
version: 1.2.0                    # optional, semver string, for audit logs
artifact: false                   # default. true ⇒ tuning bundle, must not land in the manifest.
installable: true                 # default. false ⇒ referenceable only as `inherits:`, no direct import.
sealed: false                     # default. true ⇒ must not be inherited by other kits.
policy:                           # optional. Update recommendation of the author, see §4.2.
  default: keep
  rules:
    - setting: "ai.alias.*"
      action: ignore
inherits:
  - url: https://github.com/mhus/kits.git
    path: c-development           # optional, sub-path in the repo. Default: repo root.
    branch: main                  # default: main
    commit: 4f3a2b1                # optional, pins the SHA. If set, wins over branch.
  - url: file:///abs/path/to/local-kit   # folder URL for tests
    branch: main
```

**Mandatory fields:** `name`, `description`. Everything else optional. `inherits` is an ordered list — see §5.

**`policy`** is a *suggestion*, no requirement: "my `ai.alias.*` are examples, never overwrite them". It is never materialized into the project, but applies only as long as the installing user has written no config of their own (§4.2). Thereby a kit may improve its recommendation in a later version without ever overwriting a decision of the user. The same grammar as the user config — one policy syntax, whether one builds or installs kits.

**`name`** identifies the kit logically and is written into the manifest. **`version`** is only metadata for logs/UI; the real identity on update comes from `(url, path, commit-sha)`.

### 3.2 Visibility/security flags

Three optional boolean fields that the kit author sets in `kit.yaml` to prevent misuse on import. The defaults correspond to a "normal, complete, installable and inheritable kit".

| Field | Default | Meaning |
|---|---|---|
| `artifact` | `false` | `true` = the kit is a **tuning bundle**, no complete setup (e.g. only extra tools, local settings). It must not become the **source** of a project, because `export` would work on an incomplete basis. **Validation:** an authoring manifest is rejected (also retroactively via promote). Installing and updating is allowed — carrying a tuning bundle along is useful and was earlier forbidden only because record and manifest were the same file. |
| `installable` | `true` | `false` = the kit may be used only as `inherits:` of another `kit.yaml`, **no direct import** (not even `apply`). Use case: abstract base kits like `base-arthur-prompts`, which are always combined with concrete configuration. |
| `sealed` | `false` | `true` = the kit **must not be inherited by other kits**. Use case: customer-specific end product configurations that should allow no reuse as a base. Direct import remains allowed. |

**Consistency check at parse:** `installable: false` together with `sealed: true` makes the kit unusable (neither directly nor via inherit). The YAML parser rejects this combination with `KitException`.

**What the flags do NOT do:** they control nothing about the exported state — on export the top layer `kit.yaml` is regenerated from the origin repo, so the flags travel via the repo, not via the project. In the install record they stand as part of the carried `descriptor:` block, but there as documentation of what the kit declared.

---

## 4. What lands in the project

Three files under `_vance/kits/`, with three different writers — that is the load-bearing distinction of the whole subsystem:

```
_vance/kits/installed/<id>.yaml   ← machine-generated, the server writes
_vance/kits/config/<id>.yaml      ← optional, only the user (or the UI) writes
_vance/kits/manifest.yaml         ← authoring/export, only on explicit choice
```

All three are normal documents — no Mongo special tables. That makes them migration-safe and viewable via the document editors. **Kits must bring nothing under `_vance/kits/`:** a kit that wrote there could forge its own record, give a competing kit `ignore` or rewrite ownership. The installer rejects such paths with an error.

### 4.1 Install record

`<id>` is `<name-slug>-<hash6(url+path)>`. The hash is the reason why the identity is right: the name is a display text that an author chooses freely, so two providers can both ship a kit `security`. The complete origin stands in the record, the hash is thereby verifiable.

The name in the file name is **only readability**. A record is searched via `(url, path)`, not via the derived id — otherwise a kit that renames itself in a new version would branch on update into a second record: the prune would find nothing to compare, and every already installed file would look foreign under `keep`. The id that the first install assigned therefore stays; a rename changes the label, never the identity.

A **different source is consequently a different kit**, no move: moving a kit to a new repo means uninstalling and installing anew.

```yaml
# _vance/kits/installed/kernel-security-a4f32b.yaml
id: kernel-security-a4f32b
kit:
  name: kernel-security
  description: Linux Kernel Vulnerability Research
  version: 1.2.0
origin:
  url: https://github.com/mhus/vance-kits.git
  path: kernel-security
  branch: main
  commit: a4f32b1                  # the installed state
  installedAt: 2026-08-17T10:00:00Z
  installedBy: jane@example.com
descriptor:                        # the authored kit.yaml, parsed
  artifact: false
  installable: true
  sealed: false
  inherits:
    - url: https://github.com/mhus/vance-kits.git
      path: c-development
      branch: main
artefacts:
  documents:
    - path: skills/cve-analysis/SKILL.md
      hash: sha256:1f0c…
      layer: kernel-security       # top layer or name of the inherit layer
    - path: skills/code-review/SKILL.md
      hash: sha256:8ba2…
      layer: c-development
  settings:
    - key: ai.alias.default.analyze
      hash: sha256:44de…
      layer: kernel-security
hasEncryptedSecrets: false
```

**`layer` instead of separate sections.** Every artifact carries the layer whose version won by last-writer-wins. Export thereby filters on `layer == kit.name`, prune knows the origin of every entry — one structure instead of two parallel lists.

**`hash`** answers exactly one question: *did the user touch this since the install?* No security purpose — a kit that could forge the record could forge the hashes too; that is why the path is blocked and the hash not hardened. For encrypted settings it is `null`: their ciphertext is re-randomized on every write, a comparison would compare noise.

**`descriptor`** is no extension, but a summary — it replaces the formerly individually copied-out `inherits`/`resolvedInherits` and makes the record self-explanatory without network access.

**Invariant:** within a record every artifact stands exactly once. **Across records it may repeat** — two kits may bring the same file; which one applies is decided by the layer order (§4.2).

### 4.2 Kit config: update policy and order

Optional and hand-written. If it is missing — the normal case —, `keep` without exceptions applies.

```yaml
# _vance/kits/config/kernel-security-a4f32b.yaml
sortIndex: 20                      # optional; higher wins on collisions
overwriteSecrets: false            # optional; default no — see 4.2a
policy:                            # short form `policy: keep` allowed
  default: keep
  rules:
    - document: "recipes/*.yaml"
      action: overwrite
    - setting: "ai.alias.*"
      action: ignore
```

**Why a file of its own?** Because of write sovereignty. The record is completely rewritten on every update, this file is edited by hand. In one file every kit update would overwrite a document that the user touches — exactly the problem that the policy is meant to solve, one level up.

**The four actions:**

| Action | Meaning | applies |
|---|---|---|
| `keep` **(default)** | updates, **as long as the user has not changed the artifact** | only on local change |
| `overwrite` | the kit always wins | always |
| `ignore` | never write, even if unchanged — frozen | always |
| `merge` | 3-way against the last installed state | only on local change |

`keep` and `ignore` feel similar, but are different: `keep` keeps the kit alive and protects only the own edits, `ignore` freezes. "Overwrite everything except XYZ" is `default: overwrite` plus an `ignore` line.

**Rule evaluation:** one rule key per namespace (`document:` or `setting:`, exactly one per rule), **last match wins** like `.gitignore`. For document paths `*` stops at `/` and `**` crosses it; for setting keys `*` matches everything, dots included — otherwise `ai.alias.*` would not match `ai.alias.default.fast`, which nobody means who writes the line. There is no `tool:` key: server tools are documents and are addressed as `document: "server-tools/*.yaml"`.

**Cascade:** user config → suggestion from the `kit.yaml` (§3.1) → `keep`. All-or-nothing, no rule merge: whoever writes a policy has thought about this kit, and a silent blending would yield behavior that neither of the two wrote down.

**Order:** without `sortIndex`, `origin.installedAt` applies — last installed wins on collisions. Whoever wants to reorder creates a config.

**Drift is uncritical.** Config without a kit is ignored, but **not deleted** (the user wrote it; it takes effect again when the kit is installed again). Kit without config is the normal case.

#### 4.2a `overwriteSecrets` — may an update replace a credential?

Default **no**. A credential that lies in the project is set once and not touched afterwards.

**Why that is not `overwrite` in the policy.** The policy decides via hash comparisons, and an encrypted value has no hash — it cannot distinguish "the operator rotated" from "unchanged since install". `overwrite` would thus be a guess there, and guessing wrong resets a working key: an outage, not an update. In addition, ODE sources default to `overwrite` for **documents** anyway (§12) — folding credentials into the same word would mean that every ODE kit resets every credential on every update.

**What it is for then.** The opposite direction: a host that rotates **its own** key otherwise has no way to bring the new one to the projects that read it. The revision moves on, the kit updates — and the project keeps a key that unlocks nothing any more.

**It opens only one gate.** With `true` the `policy` rules continue to apply and can **only restrict**: a rule that hits the key and says `keep` or `ignore` freezes exactly this one credential again. With `false` (or without the line) **no** rule can replace a credential — an `overwrite` rule written for a neighboring setting key must not accidentally catch a secret.

```yaml
overwriteSecrets: true             # pull in host-rotated keys
policy:
  rules:
    - setting: "kit.token.*"       # ... except this one, I set it myself
      action: ignore
```

**No kit can ask for it.** Unlike `policy`, the flag has **no** counterpart in the `kit.yaml`. A kit that declares it may overwrite credentials would grant itself the permission.

**An unchanged value is not rewritten.** Otherwise every provisioning round would write the same value again and the audit log would fill with "credential changed" for one that has not changed. It is checked as a predicate (`SettingService.encryptedSecretEquals`) or within `encryptFromImport` — the installer never gets the plain text in hand. "Cannot determine" counts as "unequal": that costs a superfluous write instead of a swallowed rotation.

**What the flag is not:** no way to *delete* a credential, and ineffective for `apply` (untracked, without a config document).

### 4.3 Authoring manifest — "this project *is* the kit"

A completely different question than "which kits are installed here":

| | Install record | Authoring manifest |
|---|---|---|
| File | `_vance/kits/installed/<id>.yaml` | `_vance/kits/manifest.yaml` |
| Count | any number | **exactly one** or none |
| arises | on **every** install, automatically | **only** on explicit choice |
| Audience | every user | kit developer |

Content-wise it is the former `kit-manifest.yaml`: top layer artifacts, `inherits` and `inheritArtefacts` — what `export` writes back. It arises in **three** ways:

1. `writeManifest` on install (REST/UI parameter, deliberately **not** on the `kit_install` tool),
2. **retroactively via promote** from an existing record — the more important way, because at install time nobody knows that they will adapt the kit later. Because the record carries origin, descriptor and layer ownership anyway, promote costs neither re-clone nor reinstallation,
3. **From scratch** via `kit_source_create` (creator tool): for a kit that was installed nowhere — the author writes the kit content as normal project documents and settings and then declares by a name list what belongs to the kit. Every listed artifact must exist (otherwise the writer would silently export it away), the `hasEncryptedSecrets` flag is computed by the server from the real setting types, and descriptor + manifest are written together. The `origin_url` is mandatory — a manifest without origin does not parse.

Once set, the manifest is written along on **every** update of this kit. Being a source is a state, not a one-time act — otherwise it would stay at the state at which the checkbox was set, and the next export would push an outdated tree into the repo.

The kit on project create is **not** created manifest-managed: "I create a project and specialize it to `security`" creates a record and nothing else.

---

## 5. Inherit resolution

Inherits are resolved in order, **last layer wins** at file level (relative path within the kit tree).

```
Effective kit := merge(inherits[0], inherits[1], …, inherits[n-1], top-layer)
                                                                    ↑ wins on conflict
```

**Algorithm (KitResolver):**

1. Clone the top layer (into `tmp/<uuid-top>/`).
2. Resolve each element from `kit.yaml#inherits` recursively (DFS, own tmp dir per kit).
3. Cycle detection via `(url, path)` as visited set. Cycle → fail-fast with path.
4. Initialize the build tree in `tmp/<uuid-build>/`. Copy layers over in the order `inherits[0] … top-layer` — the file of the respectively later layer overwrites the earlier.
5. The build tree is the input for the service persistence (§6).

**What does not happen:**

- **No settings merging.** If a parent kit defines `tracing.llm.yaml` and the child does too, the child wins completely. The `value` is not merged, because that would destroy the file-per-entity rule.
- **No recipe merging.** Same reason. If a child wants to change a recipe only slightly, it copies the whole file.
- **No version resolver.** If two inherit paths pin the same transitive inherit kit differently, the **first** seen in the DFS wins. Conflicts are logged; v1 has no SAT solver.

---

## 6. Operations

### 6.1 Install / update

**Install** brings a kit newly into the project, **update** rolls an installed one to the state of its source. Both run through the same code path; the target is the record with the id from `(url, path)`.

*Installing* the same `(url, path)` twice is rejected with a pointer to `update` — the user who says "install" does not expect a silent rewrite. An update without an explicit source takes url, path and branch from the record, **not** the pinned commit: that records what is installed, not what is to be installed.

**Pipeline:**

1. Clone the source repo (or read in the folder) → `tmp/<uuid-src>/`.
2. Resolve inherits → build tree `tmp/<uuid-build>/` (§5). Every loaded inherit layer is checked for `sealed: true` — a chain via a sealed kit is an error.
3. **Validate the resolved layer:** `installable: false` → error. `artifact: true` together with a requested authoring manifest → error (§3.2).
4. Resolve the policy (§4.2) and decide per artifact:

   | Situation | `keep` | `overwrite` | `ignore` | `merge` |
   |---|---|---|---|---|
   | does not exist | write | write | skip | write |
   | exists, hash == record | write | write | skip | write |
   | exists, identical to what the kit wants to write | write | write | skip | write |
   | exists, demonstrably belongs to a **different** installed kit | write | write | skip | write |
   | exists, changed by the user | skip | write | skip | 3-way |

   Row three prevents an artifact from becoming unclaimable: if it falls out of the record (update without prune, uninstall without prune) and the kit later delivers it byte-identically, there is nothing to protect. Row four separates "the user edited" from "a sibling kit wrote" — without it the file of the respective other kit would freeze forever.
5. Persist via the services. Settings of type `PASSWORD` are decrypted beforehand with the vault password (§8) — except with `encoding: plain`, where the credential arrives directly and is only encrypted with the server key (§8.1).
6. **Prune** for artifacts that stood in the old record and are missing in the new version: default is **non-destructive** (they merely fall out of the record). With `--prune` they are deleted — **except** if another installed record lists them too; otherwise an update would tear apart a kit that the user never touched.
7. Write the record. If an authoring manifest exists for exactly this kit, it is written along (§4.3).

**Merge in detail.** The common base is the state that the kit installed last — reconstructed from the pinned `origin.commit`, and **lazily**: that costs a second clone plus inherit resolution and happens only if an artifact really stands under `merge` *and* is locally changed. Three properties:

- If the base is not reconstructible (folder source without commit, cleaned-up commit, remote not reachable), `merge` falls back to `keep` and says so in the result. No guessing.
- A **conflict never overwrites**: the marked version lands as `<path>.kit-merge` next to it, the original stays. This file belongs to no kit, so it is never pruned — cleaning up is the user's business, its existence the reminder.
- On **settings** `merge` behaves like `keep`. Merging a setting value line by line would be theater.

After a merge the hash of the **merged** text stands in the record, not that of the kit version — otherwise the next update would read the merge as a fresh user change.

**Atomicity:** the build tree lies in the tmp dir, Mongo operations run per service. The operation counts as successful as soon as the record is written; a crash before it leads on the next run to the same diff. Idempotent.

### 6.2 Uninstall

Removes the record. Without `--prune` the artifacts stay — the user may have built on them. With `--prune` they go along, except those that another installed kit also owns.

The **kit config stays**. It is user input; clearing it away on uninstall would be the same kind of data destruction that we otherwise avoid — and it takes effect again when the same kit is installed again.

### 6.3 Reapply

Reapplies all installed kits at their respectively **pinned** state in layer order. Repairs the state on disk after the order was changed; installs nothing newer — update is for that. The ordinary policy continues to apply, so local changes stay protected.

### 6.4 Apply

The one-time splat without any management: no record, no update path, no export.

**Without a policy** — and that is no oversight: without a record there are no hashes against which "did the user touch it" could be decided, and a splat that skips half because of an invisible policy would simply be broken. The `KIT` lock (see [document-lock](document-lock.md)) and `--keep-passwords` continue to apply.

### 6.5 Migration of legacy projects

Projects that were set up before this changeover still carry `_vance/kit-manifest.yaml`. An explicitly to-be-called step (`kit_migrate_legacy` or `POST …/migrate-legacy`) makes an install record out of it and deletes the legacy file. Deliberately explicit instead of automatic on reading: a silent conversion in the middle of an uninvolved operation is not traceable afterwards.

The migration forms the hashes from the **current** project content. The legacy manifest carries none, and `null` would mark every artifact as "possibly belonging to the user" and freeze the kit under `keep` — that these artifacts belong to the kit is what the manifest itself claims. The authoring manifest is taken over only on request: under the old model *every* tracked install wrote one, its existence therefore says nothing about whether someone maintains the kit here.

Kits applied via `apply` are not migratable — by design they never left a trace.

### 6.6 Export

Publishes the top layer of the **kit source** (§4.3) back into the origin repo. Without an authoring manifest there is nothing to export; the error points to the three ways of arising (promote / from-scratch create / `writeManifest`). Before the push the creator has `kit_source_validate` available as a pre-flight check (manifest parses, artifacts exist, secrets flag honest, descriptor consistent) — errors there are sentences, no stack trace, and are fixed before the export, not discovered by it.

**Pipeline:**

1. Initialize locally `tmp/<uuid-out>/` as an empty git repo (or freshly clone the origin repo+branch).
2. Read all artifacts listed in the manifest from the current project state and write them file-per-entity into the tmp tree.
3. **PASSWORD settings**: decrypt the plaintext with the server key, immediately re-encrypt with the user vault password, store as `value: <vault-ciphertext>`. The `kit.yaml` then gets `hasEncryptedSecrets: true`.
4. Write `kit.yaml` — `inherits:` passed through.
5. Commit with auto message, push if origin is set.

**Important:** export includes **only** top layer artifacts. Inherits are referenced via `kit.yaml#inherits`, not copied inline — that is the whole point of file-per-entity + last-layer-wins.

---

## 7. Tech stack & pipeline details

| Component | Technology |
|---|---|
| Git operations | [JGit](https://www.eclipse.org/jgit/) (`org.eclipse.jgit:org.eclipse.jgit`) |
| Tmp directories | `<workspace>/tmp/kits/<uuid>/` — automatic cleanup after successful import/export, on crash the dir stays (for forensics) |
| YAML parsing | SnakeYAML / Jackson (as elsewhere in the project) |
| Three-way merge | JGit `MergeAlgorithm` / `MergeFormatter` — the same library that provides the git layer anyway, so no additional dependency |
| Module | `vance-brain/.../kit/KitService.java` (orchestrates), `KitRepoLoader` (JGit), `KitResolver` (inherits), `KitInstaller` (persistence + policy), `KitRecordStore` (records, config, manifest), `KitPolicy`/`KitGlob`/`KitHash` (decision), `KitBaseTree`/`KitMerge` (3-way), `KitLegacyMigrator`, `KitExporter` (push) |
| Tool exposure | `kit_install`, `kit_update`, `kit_uninstall`, `kit_apply`, `kit_export`, `kit_status`, `kit_migrate_legacy` as server tools. `kit_update` without an argument updates **all** installed kits. The **authoring tools** `kit_promote`, `kit_source_create` (from-scratch manifest, §4.3 way 3) and `kit_source_validate` (pre-flight check: manifest parses, artifacts exist, secrets flag honest, descriptor consistent) are **creator-exclusive** (recipe `creator`, label `kit-authoring`): no other recipe carries them, and the default chats (arthur/discuss/eddie) exclude the family via their `_destructive_excludes`. The manual `_vance/creator/manuals/kit-authoring.md` deliberately lies in the creator manual path — no other agent sees it |
| REST | `/brain/{tenant}/admin/kits/{projectId}/…` — `status` (list), `manifest`, `install`, `update`, `update/{kitId}`, `update-all`, `reapply-all`, `uninstall/{kitId}`, `promote/{kitId}`, `config/{kitId}` (GET/PUT), `migrate-legacy`, `apply`, `export` |
| Web UI | Kit section in `settings.html` (tab "Project"), kit row in `/documents` (see §10) |

**Tmp workspace:** lies below the brain workspace (e.g. `~/.vancetope/tmp/kits/`), not in the project itself. Own UUID per operation, lifecycle-managed via `Path.toFile().deleteOnExit()` as fallback + explicit cleanup in the finally.

**JGit auth:** token-based via `UsernamePasswordCredentialsProvider("x-access-token", token)` for GitHub/GitLab. SSH keys are not supported in v1 — tokens are more portable and suffice for 99 % of cases. Folder URLs (`file://...` or absolute path) go straight through JGit without auth.

---

## 8. Settings crypto: vault password as transport key

PASSWORD settings are encrypted in the server with `AesEncryptionService` (see `vance-shared/.../crypto/AesEncryptionService.java`). On export we have to re-encrypt them **newly** with the user-supplied vault password, so that the resulting repo is portable and does not exfiltrate the server key. On import the other way round.

**Required extension in the SettingService** (belongs in [settings-system.md](settings-system.md), referenced here):

- `decryptForExport(tenantId, ref, key, vaultPw) → vaultCiphertext` — fetch plaintext via server key, encrypt with vault PW, return vault ciphertext. Never hand out plaintext.
- `encryptFromImport(tenantId, ref, key, vaultPw, vaultCiphertext)` — decrypt vault ciphertext with vault PW, re-encrypt with server key, persist.

**Vault PW detection:** `kit.yaml` sets `hasEncryptedSecrets: true` if the kit (or one of its inherits) contains PASSWORD settings **with `encoding: vault`**. The importer then prompts for the vault PW. The question is "does the install need a vault password", not "does the kit deliver a credential" — a kit whose encrypted settings all arrive as `plain` (§8.1) needs none, and asking for one that is never used cannot be answered wrongly. Without PW → skip all PASSWORD settings + warning. Wrong PW → decryption fail per setting → skip + warning, no abort.

**Inherits & vault:** per inherit layer an own vault PW may be necessary (other repo, other authors). v1: a **single** vault PW per operation that is tried on all layers. Wrong PW per layer = skip settings, continue. If that disturbs in practice, v2 comes with a PW map.

### 8.1 `encoding:` — what the vault password actually protects against

The vault password protects a credential **at rest in a store from which the reader fetches**: a git repo that anyone can clone who can reach it; a library archive that is a file on a server. Exactly for that reason it is shared out of band — one cannot entrust the secret to the store itself.

An **ODE source** has no such store. The bundle is built per request and delivered to a caller authenticated by the host over TLS. There is no copy that a vault password could protect, and no channel over which one would agree on one — an ODE host provisions a project precisely so that nobody has to type anything. That is the same argument already recorded for signatures at `KitSourceType.ODE`: token and TLS say what the additional mechanism would have said.

`settings/<key>.yaml` therefore carries a field `encoding:`:

| Value | `value:` contains | Allowed by |
|------|------------------|-------------|
| `vault` (default, omittable) | `AesEncryptionService.encryptWith(plaintext, vaultPassword)` blob | any source |
| `plain` | the credential itself; the install encrypts it on arrival with the server key | **only** `ODE` |

**The restriction to ODE is the complete security statement** — nothing else holds it. It is enforced as a gate (`KitPlaintextSecretGate`), **per layer** and **hard**: an ODE top layer says nothing about a base kit from a git repo behind it, and a skipped credential is invisible (the install reports success, the setting is simply missing, and the first symptom is days later an opaque 401). A `plain` from a non-ODE source breaks the install and names the file.

Two rules on the field itself, both rejections instead of leniency: an unknown word is a typo in a security-relevant field (reading `plian` as `vault` creates a decryption error far from the cause), and `encoding:` on a non-encrypted type means that the author believed something about the file that is not true — presumably that it would be encrypted.

What this **does not** change: a delivered credential is set if the project has none, and never touched again afterwards (§8, `keep`). A rotated key stays rotated.

**The next value, named so that it arrives as an addition and not as a redesign:** `sealed` — the host encrypts against the reader's public key (hybrid: ephemeral AES key, wrapped with it). What that buys beyond `plain` is real, but narrow: the bundle is unpacked into a temp directory on install, a TLS-terminating proxy in front of the reader sees the body, and a debug dump of a bundle would carry the credential. `sealed` closes all three. It closes **no** active man-in-the-middle as long as the public key travels along in the build request — whoever can read the request swaps the key, decrypts, re-encrypts and passes on, and again only TLS holds. That is the same mistake as a vault password next to its blob, and that is why the key belongs in the registration that issues the host token, not in the call. Additive by construction: an unknown `encoding` is already rejected at parse, the gate gets one case more, and no kit written today changes its meaning.

---

## 9. Auth & source URLs

**Supported URL forms:**

- `https://github.com/org/repo.git` — standard HTTPS, token via form.
- `https://gitlab.intern.example/group/repo.git` — likewise.
- `file:///absolute/path` or `/absolute/path` — local folder, no clone, JGit reads directly.

**What does not work:** SSH (`git@github.com:...`) in v1, because that presupposes system keys; later possible via user settings that hold a path to the private key.

**Token storage:** tokens are a PASSWORD setting at user level (`_user_<id>` project) with key `kit.token.<host>`. In the web form the value is stored encrypted on first entry and prefilled on subsequent operations — like any other provider key.

---

## 10. Web UI

Kits live in two places: they are managed in the settings page, touched in everyday use in `/documents`.

### 10.1 `settings.html` — the kit section at the project (tab "Project")

Lists the installed kits in layer order, each with name, version, origin and artifact counts. Per kit four actions:

| Action | |
|---|---|
| **Update** | opens the import dialog with prefilled source — token and vault password can differ per kit |
| **Rules…** | policy editor: default action, order (`sortIndex`), exception list with namespace, pattern and action |
| **Develop further** | promote (§4.3). Visible only as long as the project is not already the source of another kit and the kit is no `artifact` |
| **Uninstall** | two separate confirmations: first "remove entry?", then separately "also delete the files?" with cancel as the safe answer |

Plus **Update all** (from two kits on) and **Install…**.

**Form fields on install/update:**

| Field | Type | Note |
|---|---|---|
| Repo URL | `text` | Mandatory on install. Accepts HTTPS, `file://`, absolute paths. |
| Path in repo | `text` | Optional. Default: repo root. |
| Branch | `text` | Default: `main`. |
| Commit SHA | `text` | Optional, pins the state. |
| Token | `password` | Optional, for private repos. |
| Vault password | `password` | Mandatory if the kit declares `hasEncryptedSecrets: true`. |
| Manage as installed kit | `checkbox` | Default **on** = install/update with record. Off = `apply`. |
| This project is the kit source | `checkbox` | Default **off**. On = authoring manifest (§4.3) — for kit developers. |
| Cleanup mode | `checkbox` | `--prune` — only on update. |
| Protect passwords | `checkbox` | `--keep-passwords` — only on `apply`. |

**Export** has a form of its own (target URL/branch, token, vault password, commit message) and appears only if the project is a kit source.

### 10.2 `/documents` — kit row at the project root

At the project root a row "N kits installed" with the names and a button **Update kits**; afterwards the document list reloads, because kits write documents. Deliberately **no** "update available" badge — that would mean querying every kit remote on load.

The row disappears silently if the kit endpoints are not accessible: they require project `ADMIN`, and for a reader who only looks at documents kits are no topic.

**Both surfaces are available in every project** — also in the `_tenant` and `_user_<id>` project. The latter is even useful: a user kit can synchronize personal skills + settings across several Vancetope installations.

---

## 11. What kits do NOT do

- **No auto-update.** There is no "pull on every login". `update` runs only when someone triggers it.
- **No version resolver / SAT.** Inherit conflicts (same transitive inherit, different branches) are logged, not resolved — first seen wins.
- **No partial import.** Either the whole kit (incl. inherits) or none. Whoever wants only skills builds a kit with only skills.
- **No diff viewer in the web.** Update shows a result list of what changed. Side-by-side diff is editor work.
- **No rematerializing on prune.** If a kit deletes an artifact that a deeper-lying kit also owns, it stays — with the content of the deleting kit, not that of the owner. `reapply` (§6.3) restores that.
- **No trust model for foreign kits.** A kit brings recipes, server tool configs and settings, i.e. executable surface. Signature and origin checking are prepared (record identity, blocked `_vance/kits/**`), but not built — see §12.
- **No partial inherit pruning.** `--prune` works on the union of all layers of a kit; detaching individual inherit layers and keeping their files is not possible. Whoever wants to get rid of an inherit removes it from `kit.yaml` and does `update --prune`.

---

## 12. Where kits may come from

`_vance/config/kit-sources.yaml` in the `_tenant` project says which sources are allowed and under which rules. Optional and purely **additive**: if the file is missing, everything behaves as before.

```yaml
sources:
  - id: vancetope-library
    type: library                    # git | folder | library | ode
    url: https://library.vancetope.com
    signature: required              # off | warn | required
    publicKeys:                      # optional; missing = built-in library keys (§12.1)
      vancetope-library-2026: |      # keyId → PEM
        -----BEGIN PUBLIC KEY-----
        …
  - id: house-kits
    type: git
    url: https://git.intern.example/kits.git
    signature: off
```

**Assignment via the longest URL prefix.** A host can thereby be configured loosely and a single repo on it strictly. The kit reference stays a `(url, path)` pair — adding a source never changes the identity of an installed kit.

A URL that no source claims still gets one: guessed from its form (git or folder), without a signature requirement. Rejecting unknown URLs would mean that a tenant first has to enter every colleague's repo before being able to install from it — and every existing installation would break the moment the file appears.

> **YAML trap:** `signature: off` is in YAML 1.1 a *boolean* and arrives as `false`. The parser catches that. `on`/`true`, on the other hand, is rejected instead of guessed — "on" does not say whether it is checked or demanded.

### 12.1 Signature

A kit brings executable surface — server tool configs, recipes, settings. The signature answers whether it really comes from the stated source and nothing was added on the way. **Vancetope only verifies, it never signs:** signing needs the private key and the delivery context, both belong at the other end.

Detached as `kit.sig.yaml` next to `kit.yaml`:

```yaml
algorithm: Ed25519
keyId: vancetope-library-2026
treeHash: sha256:…
signedAt: 2026-08-17T10:00:00Z
signature: base64…
```

**A purchased file is called `<kitId>.kit`** (media type
`application/vnd.vancetope.kit+zip`). In it lies a perfectly ordinary
ZIP — renaming suffices to look inside. The own extension says *what* the
file is, and quietly warns against the obvious mistake: unpacking, changing something
and re-zipping yields a kit whose signature no longer holds, because
the personalized delivery is signed.

**The tree hash** is deliberately no archive hash: packing order, timestamps, permissions and compression differ between the machine that signs and the one that checks — each of them would break a signature without anything being wrong.

```
treeHash = sha256( per file, sorted by path: "<path>\0sha256(content)\n" )
```

Directories are not hashed (git does not preserve empty ones anyway), and `kit.sig.yaml` is excluded — a signature cannot be part of what it signs.

**One key ring per source, selected via the `keyId`.** `publicKeys` maps the `keyId` from `kit.sig.yaml` to the public key. It is checked **only** against the key that the kit names — not round-robin against all. Otherwise a retired key would continue to verify under any `keyId`, and retiring would work only by deleting. Three failures are therefore different and reported differently: no key configured (`NO_KEY`), key configured but not this one (`UNKNOWN_KEY` — names the demanded and the known ids), key does not fit (`INVALID`). The single form `publicKey:` (without id) is rejected with a pointer to `publicKeys`, not read as a ring with one entry: without id there is no faithful translation, only a guess.

**The ring is checked on reading the file, not only on verifying.** Every entry must be readable as a PEM-encoded Ed25519 key, otherwise the whole `kit-sources.yaml` counts as faulty (and thereby refused, §12.3). Noticed only on verifying, a broken key would look like an invalid signature — and send the operator to the kit instead of to the file. Likewise rejected: two ids that are equal after trimming, and duplicate YAML keys altogether — in this one file the parser reads strictly, instead of letting the later entry silently replace the earlier. Which key applies should not depend on line order.

**The library signs, not the vendor.** The signature says "this copy comes from this library, unchanged, licensed to this account" — the license fields are written by the delivery on download, not by the vendor. A key per vendor would separate nothing either: all would lie in the same delivery process. And a brain trusts a *source*; with vendor keys it would not know which to expect.

**The keys of the default library are built in** (`KitLibraryKeys` in the brain), not fetched from the library: a key distributed over HTTPS would prove only control over the domain, and whoever had that would distribute their own key along with their own kits. An entry for `library.vancetope.com` in `kit-sources.yaml` that brings **no** `publicKeys` (e.g. to change title or policy) keeps the built-in ones; one **with** `publicKeys` replaces them. Other sources never inherit the built-in keys.

**Key rotation.** The delivery signs anew on every download (personalized), there is no stock to re-sign; installed kits are not affected, because the signature is checked only on loading from the source (install/update) and the result is recorded on the install record. Only brains that do not yet know the new key are affected. From that two ways:

- **Planned:** a release brings the current **and** the next public key along. Only when it is widespread does the delivery sign with the new one (switching the active `keyId`, kit-store §10); a later release removes the old one. Whoever does not skip several releases notices nothing.
- **Compromised:** waiting for a release is too slow. The delivery switches immediately, and a tenant sets `publicKeys` for the library in their `kit-sources.yaml` to the new key — that replaces the built-in ring and thereby the compromised one. This gap for tenants that do not follow is deliberately accepted: the alternative (fetching keys from the library) would make the signature a statement about TLS.

**Limits of the emergency way** — known and deliberately not closed by further mechanics:

- **a) The tenant ring replaces the built-in one permanently.** It applies as long as the entry stands in `kit-sources.yaml` — even when a later release has long brought the new key along. New built-in keys are thereby no longer seen by this tenant; the *next* planned rotation fails for it as `UNKNOWN_KEY`. After the emergency the `publicKeys` entry therefore belongs to be removed again as soon as a release with the new key runs (an entry that changes only title or policy may stay).
- **b) Distrust works only with a replacement.** There is no form "no longer trust built-in key X" without naming another at the same time: missing `publicKeys` mean "the built-in ones", an empty ring is rejected (§12.1 above). If the successor is not yet published, the compromised key cannot be withdrawn alone by configuration — until then the only thing left is to install or update nothing from the library.
- **c) No installation-wide override.** `kit-sources.yaml` is a tenant file in the `_tenant` project; a brain property that replaces the ring for all tenants of an installation does not exist. An operator with several tenants enters the new key in each one — or rolls out a release with changed `KitLibraryKeys`.

**What is signed is the tree hash *plus* the delivery fields** (`licensedTo`, `purchaseId`, `licenseExpiresAt`, §3.1). Signing only the tree would leave `licensedTo` editable without breaking anything — the tenant binding would then be a recommendation. Missing fields enter as an empty string, otherwise deleting would be a way to keep a signature valid.

### 12.2 Tenant binding and expiry

Signature answers whether a kit is **genuine**. Whether it is **yours** is a different question — a correctly signed kit that was licensed to another tenant is completely genuine and completely not yours. Hence a second gate:

- `licensedTo` must correspond to the installing tenant.
- `licenseExpiresAt` in the past refuses **install and update**. What is installed stays untouched — an expired license stops authorizing new things; removing artifacts from a running system is a different operation, on which no date in a metadata field decides. The error message says that explicitly.

**Both apply only with a verified signature.** Unsigned these fields are text that anyone can edit; enforcing them would stop the honest and nobody else, and suggest a guarantee that does not exist. Where they appear without a signature, they are logged and ignored.

### 12.3 Enforcement

It is checked **per layer**, not per installation: the inherits of a kit can come from completely different sources, and a trustworthy top layer says nothing about a base kit from elsewhere.

| Result | `off` | `warn` | `required` |
|---|---|---|---|
| valid | — | through | through |
| no signature | through | log | **rejected** |
| no key configured | through | log | **rejected** |
| key id unknown | through | log | **rejected** |
| content deviates from the signed | through | log | **rejected** |
| signature invalid | through | log | **rejected** |

The five failure cases are distinguished because they have different causes and different remedies — "signature check failed" would let the operator guess between five possibilities.

**A faulty `kit-sources.yaml` locks, instead of being passed over.** "No sources" would not be the narrowest reading, but the widest: without entries no prefix claims the URL any more, it is guessed as git and gets `off` — a typo in one line would lift `signature: required` for every source of the file. Install and update are therefore refused until the file is repaired; the error message names the file and the place. The same applies to the library overview: it reports the error, instead of showing an empty list that would look like "no library configured".

---

**Operator switch.** `vancetope.ode.enabled=false` (`_tenant`, protected `vancetope.*` namespace) closes the protocol `ode` for kit sources: a kit from a `KitSourceType.ODE` source is rejected in `KitSourceLoaders` with a named error message before loading. That is the lock for the plaintext secrets exception (§8), because `encoding: plain` is allowed only for ODE. The default is open, only `false` closes; checked before the instance cache (TTL 15 s), hidden instead of deleted.

## 12a. Provisioning — the source says which kits should lie here

§12 answers "where **may** a kit come from". That is a different question than "which kits **should** this project have", and the second has a file of its own.

**Two axes, and only one is open.** The kind of acquisition (`KitSourceType`: `git`/`folder`/`library`/`ode`) is a closed enum — "get me a directory full of files" is not a question that multiplies, and four core places branch on it. The **provisioning mechanism** on the other hand is an open handler registry (`KitProvisioningHandler`, string `id()`, contributable from any module): where a kit target list comes from multiplies — an application host, a list in a git repo, a sweep over the store entitlements of an account.

One mechanism is built in: **`ode`**. It asks a third-party application which kits a project should have, and fetches them on demand. The counterpart is the module `vance-ode-kit` (see its README); a host implements an interface and is a kit source, without Vancetope knowing it.

### 12a.1 The declaration in the project

```yaml
# _vance/kits/provisioning.yaml
provisioning:
  - type: ode                                    # mechanism id, not KitSourceType
    url: https://crm.intern.example
    token: "{{secret:project:kit.token.crm}}"
    authority: notify                            # notify | update | manage
    params:                                      # what one would like to have
      lang: de
      modules: [crm, invoicing]
```

**Read without a cascade.** Every other kit document goes through the chain project → `_tenant` → bundled; this one does not. An entry in `_tenant` would be visible in every project of the tenant and would thereby install **everywhere** — the opposite of a project decision.

**The token is a reference, no value.** A document lies in plain text in the database and travels into exports. It is resolved via the connector path, so a `PASSWORD` target is legitimate (see [settings-system](settings-system.md)). `params` are **not** resolved: they go to a third party, and the token is the field intended for this third party.

**A broken document is reported, not ignored.** Also an unknown `authority` — a typo in `manage` would otherwise mean the opposite of what was written, and the writer would learn of it by nothing happening.

### 12a.2 Three triggers, three different reasons

| Trigger | what it does | why |
|---|---|---|
| **Project start** | provision | a new or long sleeping project does not have its kits yet |
| **Change to `provisioning.yaml`** | provision | someone entered a source and expects it to come |
| **every 4 hours** | only **check** | the *host* has published something while the project lay open |

The split is not arbitrary: the first two react to a change **on our side** and may therefore install; the third reacts to a change **at the host** and may do so only if the entry allows it.

The tick runs over the projects that this pod owns. Thereby "only as long as the project runs" and "exactly once" count as the same fact — a project belongs to one pod. Interval: `vance.kits.provisioning.check-interval` (default 4h), switchable off via `check-enabled`. A kit is no feed.

### 12a.3 How much authority the host gets

| Level | the host may |
|---|---|
| `notify` (default) | nothing unattended — deviations go out as an inbox item |
| `update` | update **installed** kits |
| `manage` | additionally pull up **new** kits |

Graded instead of boolean, because the two operations are of different size: "a kit has a new revision" changes the *content* of what is installed, "this project should from now on also have X" changes the *tool surface* of the project. One flag for both would mean granting the second to get the first.

The higher the level, the more the host is **administrator of this project**. For a company host that is the purpose; that is why it stands in the entry and not in the code, and why writing `_vance/**` is ADMIN.

**Uninstalling is in no level.** A deleted line removes nothing. A target state that deletes documents from the project on a deleted line turns a typo into data loss; `uninstall` is a verb that someone types deliberately. Honestly named: bootstrap-and-catch-up, no reconciler.

**Credentials via this path.** Provisioning carries no vault password — there is nobody who could type one, and that is the point of the thing. A kit can therefore deliver a `PASSWORD` setting here only if it uses `encoding: plain`, and only ODE sources may do that (§8.1). An `encoding: vault` in this path is skipped.

**Every round lands in the [Megadodo feed](megadodo-system.md)** — see §12b. An uneventful round writes **nothing**; the tick runs every four hours over every project.

### 12a.4 How "has something changed" is answered

The host declares per kit a **revision** on a cheap, cacheable call — that is why the regular question costs no download. On installing it is folded together with the `params` into a `provisioningStamp` on the install record.

**The params must go in.** They go to the build, not to the cacheable call — the revision has therefore never seen them. Without the folding it would be: change `params:`, revision equal, check says "nothing to do", the new params **never** take effect. Silently.

Four cases stay deliberately silent, and each for its own reason:

- **Host unreachable** — no deviation, but someone's outage.
- **Record without stamp** — installed by hand or before the field; otherwise the first tick after an upgrade would make noise.
- **Source without revision** — not checked instead of guessed; guessing would mean fetching anew every tick or never.
- **An open inbox item for the same kit** — six unanswered reports a day are a reason to switch the feature off. The open item is at the same time the memory that spares a "last seen" store.

The recipient of the report is the **author** of the `provisioning.yaml`. Whoever enters a source is the one whose deviation concerns them; notifying all tenant admins would make a project configuration into everybody's inbox.

### 12a.4a The policy default depends on the kind of acquisition

If nobody writes a policy — no `_vance/kits/config/<id>.yaml`, no `policy:` in the `kit.yaml` —, the kind of acquisition decides, and for `ode` **differently per artifact class**:

| Artifact | Default for `ode` | why |
|---|---|---|
| Documents | `overwrite` | The host composes the bundle; a new revision *is* the statement "this has changed". With `keep` the change would be fetched and then discarded — the mechanism would look functioning and silently do nothing |
| Settings | `keep` | A setting is a *configured* value, and whoever set it is usually right about their own installation |

The difference describes two artifact *classes*: documents are content composed by the source, settings are values configured by the operator.

**A written policy applies to both classes.** Whoever writes down a `default:` has thought about this kit; the split exists only for the case that nobody has. Credentials are protected one level further (§12a.5) and are never replaced even under `overwrite`.

### 12a.5 What a provisioned kit must not do

**No provider config, no vault binding.** `vance.kits.setting-deny-keys` (default `ai.provider.*,vault.*`) keeps a kit away from the settings with which it could bend the model traffic or the secret resolution of the project. Origin-independent: the provisioning writes as `USER`, a pure agent filter would have walked past it. The knob is the operator's — there is deliberately no per-entry extension, because on the import request it would be a bypass.

**Overwrite no secrets.** A delivered `PASSWORD` value is set if none is there, and afterwards not touched any more — also under `overwrite`. An encrypted value has no comparable hash, the policy therefore *cannot* distinguish "unchanged" and "rotated", and a run that resets a rotated key is an outage and no update.

**Nothing under `_vance/kits/**`.** Thereby no kit can provision a further kit — the self-propagation path is closed.

**No mount with `protocol: local`.** A mount document (`_vance/config/mounts/<name>.yaml`) may be delivered by a kit — an `ode` mount is a connector like a feed source, and an archive serving its own files is the case for which provisioning exists. `local` is something else: it points to the filesystem of *this* pod. `KitInstaller.requireNotLocalMount` rejects it, and a mount document that cannot be read as a YAML mapping as well — on this path "I cannot recognize it" must mean no. This guard decides who may decide that.

**No signature.** With an `ode` host author and deliverer are the same machine; a signature would prove nothing that TLS and token do not already say. `signature` stands for this type at `off`, and that is a decision, no gap. The trust anchor is the hand-written entry in `kit-sources.yaml`.

### 12a.6 What the host learns

Instance (`vance.instance.name`, without default — not set means omit the field), tenant, project name, the id of a **previous** installation, the URL under which we reached it, and the `params`. So *location* — enough to build the right kit and to find a failure again in its own log.

**No persons.** No `userId`, no display name, no "who triggered". The field list is closed; `params` stands next to it and is open, because it says *what* and not *who*.

The instance label is self-declared and **no basis for authorization** — the host authorizes via the token.

The accessUrl is inserted on **our** side into the kit files (the host declares in the `kit.yaml` under `render:` which files carry placeholders). If the host inserted it itself, it could answer with a different address than the one used.

---

## 12b. What lands in the activity feed

A kit is the only thing that installs **software** into a project: documents, recipes, tool definitions, credentials. Whether that happened — and whether **all** of it happened — must be something the owner of the project can look up. Every operation therefore writes a row into the [Megadodo feed](megadodo-system.md).

| Action | Outcome | when |
|---|---|---|
| `kit.lifecycle` | `success` | installed, updated, applied |
| `kit.lifecycle` | `incomplete` (**WARN**) | written, but something withheld — typically a credential not delivered (§8.1) |
| `kit.lifecycle` | `failure` (**ERROR**) | resolve or write threw |
| `kit.lifecycle` | `success` (**WARN**) | uninstalled; the row says whether the artifacts went along |
| `kit.provisioning` | `failure` (**ERROR**) | host not reachable or `provisioning.yaml` unreadable |

`traceId` is **one operation** — the UI folds rows by it into one entry, a longer-lived id would collapse the whole history of a kit into a single one.

**It is emitted in `KitService`**, not at the caller: thus admin REST, LLM tools, project create and provisioning produce the same rows — and the one path that runs unattended is not the one that stays silent. This is the repair of a real failure pattern: the result of the install was discarded in the provisioning path, whereby an incomplete install could not be distinguished from a complete one. The first symptom was days later a 401 from what the kit configured, and the only trace a log line on the pod that happened to own the project.

Three delimitations, all deliberate: what was skipped because of a **document lock** is no `incomplete` (that is the lock at work); **argument errors** like "apply plus writeManifest" write nothing (the caller sees them immediately); and `kit.provisioning` stays an **action of its own**, because it fires before a kit has a name.

---

## 13. Open points

**Kit library and shop.** The `library` source type is defined and configurable, the loader for it does not exist yet — a source configured accordingly reports that explicitly on loading. Delivery, purchase and fingerprinting: see `planning/kit-shop.md`.

**No copy protection.** Kit content is prompt text that has to go into the model in plain text and lies as a document in the project. Copying cannot be prevented; the signature answers origin, not onward distribution. The considerations are in `planning/kit-shop.md` §2.

**Kit catalog.** The tenant-wide catalog of preconfigured kits (see project-kits-catalog) is the natural place where entries from a remote source would come from.

---

## 14. Example: kernel-security

```yaml
# kernel-security/kit.yaml
name: kernel-security
description: Linux Kernel Vulnerability Research
inherits:
  - url: https://github.com/mhus/kits.git
    path: c-development
  - url: https://github.com/mhus/kits.git
    path: security-base
```

```
kernel-security/
  kit.yaml
  documents/
    skills/cve-analysis/SKILL.md
    skills/custom-triage/SKILL.md
    references/kernel-api.md
    references/project-notes.md
    recipes/triage.yaml
  settings/
    ai.alias.default.analyze.yaml      # value: anthropic:claude-opus
```

After `install` in project `kvuln`:

```yaml
# _vance/kits/installed/kernel-security-a4f32b.yaml
id: kernel-security-a4f32b
kit:
  name: kernel-security
  description: Linux Kernel Vulnerability Research
origin:
  url: https://github.com/mhus/kits.git
  path: kernel-security
  branch: main
  commit: a4f32b1
  installedAt: 2026-04-30T14:23:00Z
  installedBy: jane@example.com
descriptor:
  inherits:
    - url: https://github.com/mhus/kits.git
      path: c-development
    - url: https://github.com/mhus/kits.git
      path: security-base
artefacts:
  documents:
    - path: skills/cve-analysis/SKILL.md
      hash: sha256:1f0c…
      layer: kernel-security
    - path: recipes/triage.yaml
      hash: sha256:7c31…
      layer: kernel-security
    - path: skills/code-review/SKILL.md
      hash: sha256:8ba2…
      layer: c-development
    - path: skills/threat-modeling/SKILL.md
      hash: sha256:e550…
      layer: security-base
  settings:
    - key: ai.alias.default.analyze
      hash: sha256:44de…
      layer: kernel-security
    - key: format.tabwidth
      hash: sha256:9a17…
      layer: c-development
```

Installing a second kit next to it is the normal case — it gets its own record, and on colliding paths the later installed one wins (or the one with the higher `sortIndex`).

If `c-development` removes `skills/code-review/SKILL.md` in a later version: the next `update --prune` sees the path in the old record with `layer: c-development`, but **no longer** in the new build tree → the file is deleted, provided no other installed kit also owns it.

Whoever wants to develop this kit further here makes the project the kit source via **promote**. Only then does `_vance/kits/manifest.yaml` arise, and only then can `export` write the top layer back — inherit artifacts stay with their kits, referenced via `kit.yaml#inherits`.
