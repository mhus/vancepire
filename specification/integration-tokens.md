# Integration Tokens

> Long-lived, narrowed credentials for external integrations — browser extension, script, webhook consumer. Status: **v1 built**, browser verification open.

## 1. Why

An external integration needs an ID that is **not** the full ID of its human. A browser plugin that puts links into a list should be able to put links into a list — and nothing else. It holds its ID for months on a device that is not the server.

That brings together three requirements that otherwise exclude each other:

1. **Long-lived** — nobody types a password into an extension every month.
2. **Narrow** — the ID may reach only the surface of the integration.
3. **Revocable** — precisely *because* it is long-lived and lies outside the house.

The existing `ACCESS` token fails only (1), the `REFRESH` token fails (2) and (3). `INTEGRATION` is the fourth token kind that satisfies all three together.

## 2. What it is not

**Not a second authorization path.** An integration token is an **authentication method**, not a reason to bypass the identification requirement. There is no `/public/` namespace, no endpoint that checks its key itself, and no controller that does something different in this case than otherwise. The token runs through the same filter chain, sets the same three request attributes as a JWT and ends up in the same `SecurityContext`.

The reason is mechanical, not aesthetic: `SecurityContextFactory.fromRequest` **throws** if the attributes are missing. A controller behind an open prefix cannot call `authority.enforce(request, …)` at all — it would have to invent its authorization next to the permission system, and the same resource would have two doors with different locks. Whoever had the key would have rights that stand in no grant.

**Not a second secret.** A JWT with `jti` plus a registry row *is* the combination of a signed token and a revocable key. The signed part transports the claims, the row carries the liveness. Two credentials in an extension would be two attack surfaces for one property.

**Not an API-key exchange for short-lived tokens.** The design (`REFRESH`-like: a long-lived key mints 15-minute tokens) was considered and rejected. Its only advantage is a signature-based hot path without a DB lookup — for an integration with a handful of requests per day an optimization without load. It would be paid for with worse revocation (the exchanged token lives until expiry and is not killable), refresh logic in the client, and the question of how the scope survives the exchange.

## 3. The two narrowings

A token carries two restrictions, and both are necessary because each alone leaves a hole.

### 3.1 Scope profile (`scp`) — which surface

A **name**, not a path list. It is resolved at **check time** against the beans in the running process.

That is the load-bearing decision of this system. These tokens are by definition long-lived; a path list baked in at mint time is a permission decision that freezes on that day while the URLs keep moving. Concretely in this tree: `POST`, `PATCH` and `DELETE` on `/addon/links/entry` are **the same path**. If someone splits that up, a year-old token would apply too much or too little — without error, without a trace.

The price is that one cannot tell from a token alone what it may do. The profile registry answers that, and with today's truth.

A profile is a **ceiling**, never a permission.

**`scp` is a list**, because a third-party tool regularly does more than one thing
— a browser extension that remembers links *and* imports pages
needs two capabilities and should nevertheless be set up only once.

The alternative would have been to merge the surfaces into *one* profile. Then
someone would have to declare a profile that names routes of two foreign modules —
and a profile describes an **integration**, not an app. As a list each profile
stays with its owner, and the union is the human's decision when minting.

That does not break §4: the union of two ceilings stays capped by the grants of the
account and the project pin. The rule says that the token cannot do
more than the account — not that it may have only one capability.

Two rules when checking: **an unknown profile kills the token** (it was
issued to carry a capability this brain no longer has; quietly serving the
rest answers a different question), and **if any carried profile requires a project, the token needs one** — the alternative would be
to decide the pin per route hit; then "is this token
pinned?" would depend on which endpoint it is currently calling.

### 3.2 Project pin (`pid`) — which slice

The surface alone does not limit the **target**. `POST /addon/links/entry?projectId=…` takes the project as a query parameter — a token narrowed only by surface could write into the links app of *every* project. That would be the same breadth, just shifted.

Therefore the token additionally carries the project, and `PermissionService` cuts against it — against the resource the endpoint **actually touched**, not against a parameter whose name the filter would have to guess.

A profile that needs no project must say so explicitly (`requiresProject()`); the default is `true`, because a token that forgot which project reaches all of them.

Conversely a profile without project reference (`mcp`, `agents`) **refuses** a pin: minting answers 400 if such a profile is requested with `projectId` or is mixed with a project-requiring profile in one token, and `NarrowedCredentialCheck` rejects a token with `pid` and such a profile at runtime. Reason: behind these doors the tool execution builds the `SecurityContext` from the user alone — the pin would act only at the entry gate and look pinned without being so.

**The pin travels with the tool call.** Tools form their `SecurityContext` from the call context, not from the
request. Therefore `ToolInvocationContext.confinedToProject` carries the pin to there: the MCP project door sets it from
the token (`McpCaller`), and `SecurityContextFactory.forToolSubject(ctx)` / `writeActor(ctx, path)` as well as the
`ToolDispatcher` form `SecurityContext.restrictedUser` from it. A narrowing without a user is rejected, never turned into
SYSTEM. Whoever executes the call for **another** person (inbox owner, decider) continues to use the
form with a name. That no tool brings back the pattern `forToolSubject(ctx.tenantId(), ctx.userId())` is guarded by
`CredentialConfinementGuardTest` (the exception list is empty). Apps (`VanceApplication`) build their subject from
`ctx.toolContext()`; `CreateContext`/`RefreshContext` carry `confinedToProject` for that. Workflow runs under a pin: [workflows](workflows.md) §10a.

## 4. Intersection, never union

> **The security property:** an integration token can **never do more** than the account behind it — only less.

Enforced in `PermissionService.check`, at the same place that already guards "exactly one provider, otherwise boot fail". The `PermissionProvider` SPI does **not see** the narrowing at all — no provider, not even an EE governor, can accidentally widen a narrowed context.

Three subtleties, all with a test:

- **The narrowing is checked before the system-trust shortcut.** `WriteReason.SYSTEM` means "this write is legitimate on the policy side", not "this caller may go into another project". Scope is answered before policy, otherwise the system branch would carry a narrowed token out of its project.
- **Resources without a project are rejected** — tenant, user, team, inbox item, tenant-scoped setting. Fail-closed, because "we cannot classify it" must not be read as "that's fine": otherwise every new `Resource` kind would silently widen every token already issued.
- **The `switch` is exhaustive over the sealed `Resource`.** A new kind breaks compilation exactly here — the moment at which it must be decided whether it carries a project.

## 5. Revocation

A JWT is self-supporting: once signed it is valid until expiry, and there is no way back. The registry row (`integration_tokens`, key `jti`) is the way back.

- **An unknown `jti` counts as revoked.** Covers both: a mint that died between signing and writing, and a row deleted by hand.
- **Every write on the row touches exactly one field** (`$set` via `MongoTemplate`), never a `save()` of the just-read document. Otherwise `lastUsedAt` is a lost update on the field that must never lose: the request reads the row, the owner revokes, the request writes its stale copy back — and `revokedAt` is silently `null` again, permanently. The revocation is conditional on `revokedAt is null`, which keeps the original timestamp structurally instead of via read-then-write.
- **The project pin is cross-checked**, just like tenant and user: the signature proves that the claims are from us, the comparison proves that they were minted *for this row*. This is the place where a **project rename** stops the token instead of silently redirecting it — a signed claim cannot follow a rename. Without the check a token whose project was renamed would point to the **new** project that inherits the old name. In addition the maintenance handler stamps `revokedAt` on rename so that the owner's list says so too.
- **The row is written before the token.** The failure case is then a row without a token (harmless, shows up in the list) instead of a token without a row.
- **No TTL index.** An expired row stays — it is what the owner sees in "my tokens".
- **Minted with an OAuth login** (the caller is an OAuth `account` token): the row carries `parentGrantId` = the caller's grant and is revoked with the grant (oauth-server.md §5.4) — otherwise a token minted via a stolen, long since revoked CLI login would survive. Mere expiry of the grant does not revoke.
- **The token itself is never stored.** It appears exactly once, in the mint response. A surface that can display a credential again is a second place from which it leaks.

### 5.1 The cache TTL *is* the revocation latency

The liveness check is cached (`vance.integration-token.cache-ttl-seconds`, default 30). That is the deliberate trade: without a cache every request costs a Mongo read, with an unbounded cache a revoked token keeps working.

What matters is **who sets the number**: the latency is a configuration of the operator, not a property of a token issued a year ago. On the pod that revokes it takes effect immediately (local eviction); other pods notice within the window. A cross-pod invalidation channel is deliberately **not** built — a channel that can fail silently makes the barrier less reliable, not more.

`lastUsedAt` is written from the same cache miss, so at most once per window. It is the only thing by which a leaked or forgotten token is ever noticed.

## 6. Minting

`POST /brain/{tenant}/integration-tokens` — **only for oneself** and **only with an `ACCESS` token**.

The second condition is the more important one: a narrowed credential must not create credentials, otherwise it walks out of its own restriction profile by profile. The same rule from which `AccessController.refreshToken` accepts only `ACCESS`.

In addition the mint requires `WRITE` on the pinned project. The intersection from §4 would make a too-broad token ineffective anyway — but a token that logs in and then loses every call is a bad thing to pass on. Better to reject at the moment of the error.

| Route | |
|---|---|
| `GET …/integration-tokens/profiles` | What this brain offers — source of the mint form |
| `GET …/integration-tokens` | Own tokens (never with value) |
| `POST …/integration-tokens` | Mint; the response carries the token **once** |
| `DELETE …/integration-tokens/{tokenId}` | Revoke |

Lifetime: default 90 days, maximum 365. Generous, because revocation is the control and expiry the safety net — but not unlimited: a credential whose issuing nobody remembers should stop by itself.

A foreign token ID on revocation is **404, not 403** — a stranger should not learn from a "you may not" that an ID exists.

The mint writes an audit entry at **WARN**: unlike a login it creates something that keeps running while nobody is looking.

## 7. Declaring profiles

`IntegrationScopeProfile` is a bean, declared by whoever owns the surface — the same seam as `ShareHandler`, `RunSource`, `DamogranTask`. A duplicate `id` or a profile without surfaces **breaks the boot**: an ambiguity in an authorization input is a startup error, not a warning.

`IntegrationSurface` carries **method and path**, the path Ant-style and relative to the tenant root. A pattern without a leading `/` is rejected — it would never match and would look configured while doing so.

### 7.1 Shipped: `links-capture`

Exactly the three capture routes of the links app (`app-links.md` §6.1):

```
GET  /addon/links/groups
GET  /addon/links/entry/lookup
POST /addon/links/capture
```

That is a narrower permission than it looks: **a token of this profile cannot read the list.** It can ask for a URL it already knows, fetch the group names and save. Exactly what such a tool does — badge, dropdown, save.

Two omissions are instructive:

- **`GET /addon/links/scan`** is out. A capture tool wanted the full list only to answer "is this page already saved"; `/entry/lookup` answers that with one row.
- **`POST /addon/links/groups`** is out, although `GET` on the same path is in — and it *rewrites the headings*. That is the sharpest case for method-aware surfaces in this profile: reading the contents of a dropdown must not carry the right to redefine them. A path-based profile would have silently allowed both here.

Also out: `/entry` with all three verbs, `/entry/viewed` (a capture tool ticks nothing off — nothing it knows says that a human read a page), `reorder`, `group/rename`, `rebuild`.

### 7.0 Shipped: the MCP doors

`mcp-project` (`POST|GET /mcp/*`, pin mandatory), `agents` (`POST|GET /agents`,
without pin) and `mcp` (`POST|GET /mcp`, without pin; the global door, additionally
gated by `mcp-global-access.yaml`). The same three profiles also carry
the OAuth tokens of the doors — the OAuth server is a
second form of issuance for the same narrowing, not a second narrowing.

### 7.1a Shipped: `web-grab`

Exactly one surface, `POST /grab` — see web-grab.md. No
read route: a grab writes what the browser already has. Kept separate from
`links-capture` instead of merged into a "browser-extension" profile, because a
token can carry both and the union is then the human's decision
instead of one baked into a profile that nobody rereads.

Such a tool never needs deletion: `/capture` is idempotent on the URL and reports which of the two cases occurred.

## 7.2 Surface

There is (not yet) a central "my tokens" page; minting happens where the
access is needed — for `links-capture` behind the ⚙ of the links app
(`app-links.md` §8.2). The REST binding nevertheless lies in **`@vance/shared`**
(`rest/integrationTokens.ts`), not in the addon: the credential belongs to the
account, not to the app that happens to offer the button — and the profile page
as a second caller should not have to rebuild it.

### The connection string

What a third-party tool needs, in one field to copy
(`@vance/shared/rest/integrationConnection.ts`):

```
vancetope1.<base64url({brainUrl, tenant, projectId, target?, profile, token, expiresAt?})>.<checksum>
```

- **`target` is a destination, not a boundary.** The token is narrowed to the *project*;
  the folder only says where to write. Every surface
  that displays it must say so.
- **Built in the browser**, because the external brain URL is the only thing that a
  server behind a proxy reliably answers wrongly.
- **The checksum covers what the JWT signature does not** — URL, project,
  folder. A damage check, not a security measure.

## 8. Limits (v1)

- **The WebSocket is blocked.** After the upgrade the `SecurityContext` is built from `ConnectionContext`, which carries only tenant and user — a pinned token would come out **unpinned**. Today nobody declares that; precisely for this reason the block is in place already, otherwise the first profile with `/ws` would silently hand out an unnarrowed socket. Opening it properly means: teach `ConnectionContext` the narrowing.
- **Minting only at the place of need.** Minting exists only where a profile
  offers a surface for it (today: the ⚙ of the links app). **Listing and
  revoking** across all profiles has existed since the OAuth server on
  `connected-accounts.html` ("Apps with access to your account", together with
  the OAuth grants).
- **No CORS.** The brain sets no CORS headers; that is a header question and not an auth question. From an MV3 background worker with `host_permissions` none is needed, from a content script even an open endpoint would not help.
- **The project pin is a single project**, not a list.

## 9. Maintenance

`integration_tokens` carries `projectId` **and** `userId`, so it has both handlers:

- **User handler**, `OWNED`, order **400** (before the ordinary block): an orphaned credential is not a stale record but a living secret — and here sharper, because the row is *the* revocation authority. If it stayed, the token would keep authenticating outside as a user who no longer exists. The early position is a safety margin, not a cascade: a half-failed run should not be the one that left behind a working credential.
- **Project handler**, order 100: deleting **is** revoking (unknown `jti` = dead). If the row stayed, the next project of the same name would come into the world with the living credential of a stranger. The **rename revokes**: the pin lives in the signed claims and cannot follow a rename, so the row no longer describes the token afterwards — the cross-check in §5 closes the hole, the `revokedAt` stamp makes it visible in the list.

## 10. Reference

- `TokenType.INTEGRATION`, `VanceJwtClaims.integration(…)` (`vance-shared/jwt`)
- `IntegrationTokenDocument` / `-Repository` / `-Service` (`vance-shared/integration`)
- `SecurityContext.restrictedUser(…)`, `PermissionService.withinCredentialScope` (`vance-shared/permission`)
- `IntegrationScopeProfile`, `IntegrationSurface`, `IntegrationScopeRegistry`, `IntegrationTokenAuthService`, `IntegrationTokenController` (`vance-brain/access`)
- `LinksCaptureScopeProfile` (`vance-addon-brain-links`)
