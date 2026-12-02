# Vancetope — Document References

> A **document reference** addresses a document from within another document — in a recipe, skill, guard, embed, link. There is **one** grammar for it, resolved deterministically (no LLM) by a central `DocumentRefResolver`. On a web surface the same grammar stands as a **URI** with the scheme `vance:`; in config/YAML as a **bare path** without a scheme. The path part is identical.
>
> See also: [script-document-api](script-document-api.md) (`vance.documents.*`) | [shooty](shooty.md) (first consumer) | doc-kind-workpage / app-binder (`vance:` embeds) | inter-links (`?entry=`)

---

## 1. Grammar — RFC 3986 reference resolution

A reference is a **URI reference** and is resolved against the **base** `vance://<currentProject>/<referrerDir>/` — per RFC 3986, with **one** stated deviation: the scheme `vance:` is optional and does *not* make the reference absolute (see below).

| Form | Meaning |
|---|---|
| `path` | **relative** — against the directory of the *referring* document ("next to the skill"). |
| `/path` | **absolute** in the *current* project (from its root). |
| `//projectId/path` | the same path in a **different** project (authority = project `name`, unique). |
| `vance:path` · `vance:/path` · `vance://projectId/path` | the same thing with scheme. |

`project == projectId` is the **project name** (not the Mongo `id`) — consistent with the entity convention, where `*Id` fields reference the `name`. The URI authority *is* the project name.

**The scheme is a marker, not a mode.** `vance:` says "this is one of our references" and nothing else; **what stands behind it decides** — `vance:foo` is relative, just like `foo`, `vance:/foo` absolute, `vance://p/foo` foreign project. That makes three forms, not six, and the rule can be stated in one sentence: **slashes decide, the scheme does not.**

This deviates deliberately from RFC 3986, where a scheme makes the reference absolute. The reason is that a reference here is always written from within a document and "the file next to it" is the most frequent case; an author who writes `vance:` in front in order to *mark* the reference would otherwise silently move its target. Whoever wants the RFC reading writes `vance:/foo` — that is one character more and visible.

### 1.1 Known query parameters

The query is **not** part of the addressing — it never changes *which* document is meant. It
tells the consumer what to do with it, and is therefore passed on unchanged to `DocumentRef.query`.
A consumer that does not know a parameter ignores it.

| Parameter | Reader | Meaning |
|---|---|---|
| `kind` | embed/kind renderer | Render hint if the kind of the target is not sufficient or not set |
| `entry` | the addressed **application** | a place *within* the app — see inter-links |
| `mode`, `caption` | markdown embeds | Presentation (`preview`/`reference`), caption |

`entry` is the only parameter whose value is interpreted by **nobody but the target**: it is an
opaque, app-owned handle. It must be percent-encoded on creation — foreign text with `&` or `=`
would otherwise break the query — and it is neither validated nor resolved on resolution; whether it
still means something is decided by the app on opening.

---

## 2. Resolution

The `DocumentRefResolver` (`vance-shared`, `@Service`, **pure** — no I/O, no document store):

```
resolve(ref, DocumentRefContext{currentProjectId, referrerDir}) → DocumentRef{projectId, path, query}
```

1. `#fragment` is discarded, `?query` is split off and returned on `DocumentRef.query` (see §1.1 — consumers that need it do not re-parse it).
2. An optional `vance:` scheme is **only cut off** — no slash added, no special treatment; from here on a reference with scheme is indistinguishable from one without.
3. `//authority/path` → other project; `/path` → current project from root; `path` → relative to `referrerDir`.
4. **Canonicalization:** `.`/`..` collapsed, empty and duplicate separators removed; a `..` **beyond the project root** is a `DocumentRefException` (no silent escape).

`DocumentRefContext.root(project)` for config that addresses from the root; `DocumentRefContext.fromReferrerDocument(project, referrerDocPath)` sets `referrerDir` to the parent folder of the referring document (so `guard.js` next to `_vance/skills/x/skill.yaml` becomes `_vance/skills/x/guard.js`).

### 2.1 The same resolution in the browser

A `vance:` link in a rendered document is resolved **on the client side** — the server never sees it. `parseVanceUri` (`vance-face`) is the twin of the resolver: the same three forms, the same canonicalization, the same abort on escaping over the project root.

What it lacks is the referrer: the renderer gets a string of markdown and does not know which document it comes from. This information therefore comes **from the host** via `provide`/`inject` (`DOCUMENT_REFERRER_KEY`, `provideDocumentReferrer(pathRef)`) and is deliberately declared **per document**, not per page:

| Provider | declares |
|---|---|
| Cortex tab (`DocumentTabShell`) | the document of the tab |
| `EmbeddedKindBox` | the **embedded** document — references in it lie next to *it*, not next to the host |
| nobody (chat, inbox, search hits) | empty = project root |

The last case is the **right** answer and not a stopgap: a chat text belongs to no document, so there is nothing it could be relative to. That is precisely why it is `provide` and not a property — the innermost provider wins at every nesting depth, and a property would have to be passed through every intermediate component.

**Limit:** only the *path* travels, not the project. A relative reference **within** a document embedded from a foreign project still lands in the current project.

---

## 3. Enforcement stays at the call site

The resolver computes **only** the target `(projectId, path)` — a cross-project reference implies **no** access. The caller loads the document via its normal path and applies the usual permission check to the resolved project (READ, analogous to [`foreign_*`](foreign-document-access.md)). Separation as in the [permission system](permission-system.md): resolver = pure computation, enforcement = separate. Where a consumer has operator-trusted input (recipe/runtime guard config), it can skip the check — that is a call-site decision, not a resolver property.

---

## 4. Consumers

The resolver is usable as an **`@Service`** (`resolve`) **and** as a pure **static** method (`resolveRef`) — static call sites that cannot hold a bean share the same logic.

**Consumers (v1):**
- [Shooty guard](shooty.md) script loader — guard script refs project-relative from the root, so that `/absolute` and `//other-project/…` work (injected bean).
- `ScriptDocumentApi` (`vance.documents.read/write/exists/delete/meta`) — single-document access via `resolveRef` (relative to `documentBasePath`), **with a same-project clamp**: a cross-project reference is rejected (sandbox invariant), `..` is canonicalized (hardening).

**Deliberately NOT targets** (no authored ref or different semantics — forcing would change behavior or need hacks):
- **`ScriptDocumentApi.list(prefix)`** — the prefix is a `startsWith` match in which the **trailing slash is meaningful** (`notes/` ≠ `notes`). Canonicalization would strip it → stays literal.
- **`BinderResolver.stripToPath`** — a **project-agnostic, same-project, URL-decoding** path reducer (static, widely used). Deliberately discards the authority and percent-decodes (`vance:` URIs are encoded). A real migration would need a placeholder project context + would treat `//` refs differently — no clean gain. Cross-project binder entries would be a **feature**, not a refactor.
- **Fixed-path `lookupCascade` loaders** (recipe/skill/manual/…) — load **fixed internal paths** (`_vance/recipes/<name>.yaml`), no authored refs; nothing to resolve.

---

## 5. Anchors (actual code)

- `vance-shared/.../document/DocumentRefResolver.java` (+ `DocumentRef`, `DocumentRefContext`, `DocumentRefException`).
- First consumer: `vance-brain/.../guard/CompletionGuardService.java` (`loadScript`).
