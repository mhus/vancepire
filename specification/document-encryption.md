# Vancetope — Document Encryption (age)

> Documents whose content the server **never sees in plaintext**. A file `report.md.age` stores only armored age ciphertext; encryption and decryption run entirely in the client (web UI for editing, Foot for viewing, the standard `age` CLI everywhere else). The key stays with the user. age is the **second** barrier on the content — the server ACL remains the first.
>
> See also: [document-lock](document-lock.md) | [document-versioning](document-versioning.md) | [documents-channel](documents-channel.md) | webdav | [server-tools](server-tools.md)

---

## 1. Purpose & distinction

**Problem.** Backups, Mongo admin access, WebDAV sync targets, LLM context, RAG index: many places see document content that only the owner should read. Rights barriers (tenant/project/permission) regulate *who may access at all* — here it is about *even the server does not see the content*.

**Solution.** A document kind `age` carries only ciphertext. The server manages metadata and bytes without being able to interpret or open them. Clients decrypt locally: the web UI opens the normal editor *inside* the ciphertext, Foot shows the plaintext, and a file pulled via WebDAV is a valid age file for `age -d`.

**Threat model — what it protects:** content at rest (server, Mongo, backups, admin access, WebDAV consumers without a key, LLM tools/summary/RAG — the latter by exclusion, see §4).

**What it does not protect:** a compromised client (plaintext is in the editor — inherent), metadata (path, title; the double extension reveals the inner type — deliberate, otherwise unusable), availability (the server can delete ciphertext), the transport (a TLS task).

**Distinction from the [document lock](document-lock.md):** the lock catches *accidents* (soft lock, crypto-free). Age makes the content inaccessible *to the server* — whoever has the key still writes normally.

## 2. Format

[age v1](https://age-encryption.org/v1) (C2SP), exclusively the **armored** text format:

```
-----BEGIN AGE ENCRYPTED FILE-----
YWdlLWVuY3J5cHRpb24ub3JnL3YxCi0+IF...
...
-----END AGE ENCRYPTED FILE-----
```

**Why armored instead of binary format.** The ciphertext runs through the same text seams as every document body: `/content` endpoints, version archives, diff, WebDAV. PEM-like text works there without a change — and is the only form in which a file synchronized via WebDAV stays directly usable for `age -d`. The ~35 % base64 overhead is irrelevant for text documents.

**Standard scope v1:** X25519 recipients (`age1…`) and scrypt passphrases (work factor 18). Deliberately out: ssh stanzas and the typage extras (WebAuthn passkeys, post-quantum) — both not in the standard format, they break CLI interop.

**Interop is a design feature:** the reference Go CLI produces the checked-in test fixtures, the TS and Java implementations must read them (and the reverse direction via `age -d`). A Vance-encrypted document is an ordinary age file outside Vance.

## 3. Data model

The triad **kind `age` — MIME `application/age+armored` — extension `.age`**. The MIME is our own choice (nothing registered); it only has to arrive the same everywhere. All three markers are derived from one another: extension → MIME (upload/WebDAV mapping), MIME → kind (header application), appending the extension is enforced by the `doc_encrypt` tool path.

**Body** is the armored ciphertext as bytes in the StorageService — exactly like any other text body. `GET/PUT /documents/{id}/content` unchanged.

**Server invariant — armor form guard.** A document with `kind: age` stores *only* armored ciphertext. Every write path (`create` with stream peek at the first line, `replaceContent`, `update`, `replaceBinaryContent`) refuses plaintext with a named `AgeContentException` (REST: 400, WebDAV upload as well as content PUT). This is the one rule that lets every reader trust the body without a key round trip — and the classic data-loss path (plaintext saved over `secret.md.age`) ends in a named error instead of silent destruction of the ciphertext.

**Inner type.** The double extension (`report.md.age`) is the *hint* for the inner type — not a mandatory field. The inner type is recognized authoritatively only by the client, after decryption, by normal kind sniffing on the plaintext (front matter `$meta.kind` etc. — all existing, unchanged). The server knows nothing about the inner type. A regression test ensures that the armor header is not misinterpreted as front matter.

**Kind mirror skip.** Other kinds mirror their kind from the body header into the document field. An age body cannot declare its kind — without the skip, every save would pull the field to `null`. Skip criterion: age MIME or set kind `age`.

## 4. Server behavior — management without crypto

The server **encrypts and decrypts nothing** and gets to see no crypto decision: it stores, versions, moves, serves bytes. An architecture statement, not a convenience — if the key were on the server, the feature would protect only against DB reads, not against the server.

Content-reading server features exclude age docs **by name**:

| Feature | Behavior |
|---|---|
| `autoSummary` | excluded by MIME |
| RAG (`ragEnabled`, claim queries) | excluded (Jaglan pattern: not reachable via flag) |
| `doc_read` / `doc_read_lines` / `doc_concat` / `doc_grep` / `foreign_doc_read` | named refusal: "age-encrypted, plaintext exists only in the user's client; open in the web UI" |
| `doc_grep_path` / `rag_add_path` | silently skipped + description hint |
| `doc_write` / `doc_edit` / `doc_append` / `doc_replace_lines` | refuse — the agent could only destroy ciphertext with plaintext |
| `doc_create_kind` with `kind: age` | refused (a model-generated body would be plaintext); *passing through* real armored bytes via `doc_write` is allowed (workspace copy) |
| `doc_info` | `statsUnavailable` instead of lines/words over ciphertext |

**Continue to work unchanged** (all just copy bytes): version archives, trash, rename, move, copy, WebDAV delivery (delivers ciphertext — a feature: `age -d` locally), path/title search (reads metadata). Embeddings (chat embeds, canvas doc nodes, binder) show only an "encrypted" card — no decrypt in foreign renderers.

## 5. Clients

### 5.1 Web UI (Cortex)

**Age is a content transform, not an editor of its own.** Opening: load content → dearmor → decrypt (session key) → recognize inner type → the tab model carries the *inner* kind/mime → normal binding resolution. A decrypted markdown opens the code editor with preview, a workpage the block editor. Without a key: locked view (`AgeDocumentView`) with cipher preview and unlock form; only the *locked* state runs via the kind registry (serves Cortex and embeds with one entry).

**Key store** (Pinia, **memory only**): several identities and passphrases in parallel, on decrypt all are tried; the matching one is remembered for re-encryption. Identities before passphrases (X25519 is milliseconds, scrypt deliberately ~1 s CPU per encryption). No localStorage — re-import after reload, that is the deliberate price. The key never leaves the browser.

**Manual save.** Every save produces completely new ciphertext — a 3-way merge over ciphertext would be a merge over noise. Therefore: **no autosave** for age tabs, save explicit (🔐 button, Ctrl+S, File→Save). The `documents` channel stays subscribed: changed on a clean tab → silent reload + re-decrypt; on dirty → banner ("discard & reload" vs. "save own version"); If-Match 409 as a race fallback. Run controls and JS tool actions are hidden (the backend loads the body server-side = ciphertext).

**Actions → Encrypt / Decrypt** — the permanent conversion: `text.md` ⇄ `text.md.age`, **new file in the same folder, the original stays untouched** (v1; cleaning up is up to the user). Encrypt encrypts to the session identities — without a key the dialog is the first point of contact: paste, **generate (download keygen file — without it the document cannot be read later)** or passphrase (with a cost hint). Decrypt needs the key like any reader. Target occupied → server 409 as a clear message. Creating a new age document = write document + encrypt; no scaffold of its own.

### 5.2 Foot

`/ui-documents` → view: decrypt age docs before display — passphrase (masked prompt) or identity file (default path from the setting `vance.age.identity-file`; all `AGE-SECRET-KEY-1` lines are tried, like `age -i`). Wrong key → dialog + retry, abort ends without change. **Download stays encrypted** — the downloaded file is a valid age file. Foot never writes encrypted content (no encrypt in v1).

### 5.3 Agent tool `doc_encrypt`

One tool, two modes like `doc_write`: `fromPath` (existing plaintext document) or `content` (generated text) — plus `recipients`.

- **`recipients` are raw `age1…` public keys** — public keys are chat-safe, the user pastes them into the conversation. **Never passphrases as tool parameters**: they would land in the history and in session memory. Passphrase encryption stays a human matter (web UI dialog).
- `toPath` defaults to `<fromPath>.age`; a missing extension is appended (the extension↔MIME↔kind triad stays intact).
- The source stays untouched; an age-encrypted source → clear refusal (re-encrypt would need the private key, which only the user has).
- The target is **never overwritten** — the agent cannot check what it would destroy; 409 with a hint to switch.
- Metadata: `primary=false`, `deferred=true` — appears in the manifest only when needed. Manual `age-encryption` (triggers + the load-bearing rules: private key never leaves the user, passphrase never in the chat, where does the recipient come from) linked via `manual_read`.

## 6. Key custody

| Location | Lifetime | Purpose |
|---|---|---|
| Web UI key store | browser memory, session | Decrypt + re-encrypt on save |
| Keygen download | file with the user | Backup of the generated identity |
| Foot identity file | file with the user, path as a setting | Viewing in `/ui-documents` |
| Chat history | — | only `age1…` public keys, never secrets or passphrases |

The server has no key storage. Metadata (path, title, extensions) stays readable — that is the confirmed threat model, randomized names would be "real" E2EE, but unusable.

## 7. Rejected / v2 candidates

- **`participants` resolution** (user names instead of keys): v1 has no key directory. With a public key directory (v2 candidate: `_user_*` project setting + "encrypt to project members") the tool can additionally accept names — the recipient form stays as a universal fallback, no API break.
- Passphrase change / re-encrypt to other recipients (key rotation).
- Plaintext 3-way merge for live collab on age docs.
- Binary inner files (`image.png.age` → ImageView after decrypt), ssh stanzas, web worker for scrypt.

## 8. Implementation references

| Layer | File |
|---|---|
| Contract constants | `vance-api/.../api/documents/AgeDocumentKind.java` — kind/MIME/extension/armor marker |
| Marker management | `vance-shared/.../document/DocumentService.java` — `mimeFromPath`, `applyHeader` age branch, kind mirror skip, RAG/summary excludes, armor form guard, `AgeContentException` |
| Kind detection | `vance-shared/.../document/kind/AgeKindHandler.java` (armor marker, priority 5) |
| Upload mapping | `vance-brain/.../documents/DocumentController.java` — `.age` on octet-stream; `AgeContentException` → 400 |
| Tool guards | `vance-brain/.../tools/document/AgeDocumentGuard.java` |
| Agent tool | `vance-brain/.../tools/kinds/DocEncryptTool.java` + `_vance/manuals/age-encryption.md` |
| Java crypto facade | `vance-age/` — `AgeCipher`, `AgeKeys`, `AgeSecrets` (jagged; consumed by foot **and** brain) |
| TS crypto | `client/packages/age/` (`@vance/age`) — wrapper around typage, constant twin of `AgeDocumentKind`, Go CLI fixtures |
| Cortex | `vance-face/.../cortex/ageDocument.ts`, `stores/ageKeyStore.ts`, `kindViews/AgeDocumentView.vue`, `components/AgeTransformDialog.vue` |
| Foot | `vance-foot/.../command/UiDocumentsCommand.java` — `decryptForView` |
| Tests | `vance-shared` `DocumentServiceAgeTest`, `vance-brain` `AgeDocumentGuardTest` / `DocEncryptToolTest`, `vance-age`/`@vance/age` unit + interop, `qa/ai-test` `AgeEncryptionE2ETest` |
