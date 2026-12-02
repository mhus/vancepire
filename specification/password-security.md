# Password Security — hashing, policy & brute-force protection

> Vancetope authenticates local user accounts via a password stored as a
> **BCrypt hash** (cost 12) in `UserDocument.passwordHash`. Around this
> foundation lie three layers of governance: a **global password policy**
> (minimum length, byte upper bound, blocklist of common passwords), a
> **temporary brute-force lockout** (Mongo-based, auto-unlock) and a
> **self-service password change** in the profile. All set paths run through
> **one** central policy choke point.
>
> **Guiding principle:** simple, but secure. Length beats complexity (close to NIST, no
> enforced character classes); the cryptography is encapsulated in one place and
> replaceable; the lockout state is business state in MongoDB (**no** Redis).
> The policy is a global minimum standard in code — not a per-tenant setting.
>
> **Distinction:** this describes **local password auth**. **Authorization**
> (who may do what) lives in
> [`permission-system.md`](permission-system.md); external secrets (`{{secret:…}}`,
> vault) in [`vault-access.md`](vault-access.md). SSO (e.g. Google) and 2FA are
> **not** implemented, but provided for in the data model (§8).
>
> Status: policy, uniform BCrypt cost, brute-force lockout (brain login +
> WebDAV) and self-service change built and tested (unit + `@Tag("it")` E2E
> `PasswordPolicyLockoutE2ETest`).

## 1. Hashing — `PasswordService`

`de.mhus.vance.shared.password.PasswordService` (`vance-shared`) is the **only**
place that hashes and verifies account passwords.

- **Algorithm:** BCrypt with salt (embedded in the hash string), work factor
  `BCRYPT_COST = 12`, uniform tenant-wide. No caller instantiates its
  own `BCryptPasswordEncoder` — anus and the setup wizard also hash via
  this service. Old hashes with an older cost keep verifying (the cost
  is part of the stored hash).
- **API:** `hash(plaintext)` → salted hash; `verify(plaintext, hash)` → boolean.
- **Timing side channel / user enumeration:** `verifyDecoy(plaintext)` runs a
  full BCrypt comparison against an internal decoy hash and discards
  the result. Every error path that would otherwise short-circuit **before** the real `verify`
  (unknown user, inactive, no hash, locked) calls `verifyDecoy`
  — so the response latency for "user does not exist" is indistinguishable from "wrong
  password". Applied consistently in the brain login.

The algorithm is encapsulated: a later change (e.g. Argon2) is a
change only in `PasswordService`.

## 2. Policy — `PasswordPolicyService`

`de.mhus.vance.shared.password.PasswordPolicyService` (`vance-shared`) enforces a
**global, hard-coded** minimum standard (deliberately **not** a per-tenant setting form
— a minimum standard, not a tenant auth configuration). Close to NIST:

| Rule | Value | Rationale |
|-------|------|-----------|
| Minimum length | **10 characters** | Length > complexity |
| Maximum (hard, UTF-8) | **72 bytes** → reject | BCrypt silently truncates at 72 bytes; longer passwords would be weakened unnoticed |
| Blocklist | bundled common-password list, **case-insensitive** | blocks common/leaked passwords that pass the length rule (`password123` etc.) |
| Character classes | **none** enforced | enforced classes are counterproductive according to NIST |

`validate(plaintext)` returns normally on success and otherwise throws
`PasswordPolicyException` with a **user-facing** English message (exactly one
failed rule). The blocklist (`common-passwords.txt`, classpath resource)
is loaded once at startup into a `HashSet`.

## 3. Brute-force lockout

Failed-attempt counter and temporary lock are fields on `UserDocument`
(§7) and are managed **atomically** via `MongoTemplate` in `UserService`
(data sovereignty). **No Redis** — lockout is persistent business state, not
volatile live state.

| Parameter | Value |
|-----------|------|
| Threshold | **5** consecutive failed attempts |
| Lock duration | **15 minutes**, then **auto-unlock** (no admin action needed) |

- `recordFailedLogin(tenant, name)` — increments `failedLoginAttempts` (`$inc` +
  `lastFailedLoginAt`); when the counter reaches the threshold, `lockedUntil = now +
  15min` is set **and the counter is reset to 0** (fresh window after
  expiry).
- `resetLoginFailures(tenant, name)` — zeroes counter + `lockedUntil` on a
  successful login (guarded in the happy path so that the normal case
  stays write-free) and on every password change.
- `isLocked(user)` — pure check `lockedUntil != null && now < lockedUntil`.

**Enforcement:** both password login surfaces check `isLocked` before `verify`
(including `verifyDecoy` + uniform 401/reject, so that a locked account is not distinguishable from
a wrong password) and count failed attempts:
`AccessController` (JWT mint, only the password path — the refresh-token path is
exempt, as it is no guessing attack) and `VanceWebDavSecurityManager`
(basic auth for WebDAV).

## 4. Set paths — one policy choke point

Every path that sets a password calls `PasswordPolicyService.validate` **before**
`PasswordService.hash`:

| Path | Endpoint / command | Module |
|------|--------------------|-------|
| Admin: create user | `POST /brain/{tenant}/admin/users` | `UserAdminController` (`vance-brain`) |
| Admin: set password | `PUT /brain/{tenant}/admin/users/{name}/password` | `UserAdminController` |
| Self-service (§5) | `PUT /brain/{tenant}/profile/password` | `ProfileController` |
| Initial setup | Bootstrap file | `BootstrapFileLoader` |

A policy violation becomes **HTTP 400** with the
policy message on REST paths. A
**null/empty** password on creation produces a passwordless account (SSO-only,
§8) — the policy applies only when a password is set.

`UserService.setPasswordHash(tenant, name, hash)` is the only store point:
it stamps `passwordChangedAt` and **clears the lockout state** (a fresh
password restarts the failure window). The plaintext is never logged.

**Bootstrap exception:** `BootstrapBrainService` (Acme demo seed) hashes directly via
`PasswordService` (cost 12), **but bypasses the policy** — it is a seed path,
not user input. The demo seed passwords are deliberately short (coupled to QA fixtures)
and active only behind `vance.bootstrap.acme`.

## 5. Self-service password change

`PUT /brain/{tenant}/profile/password` (`ProfileController`) — the subject is the
authenticated user from the JWT, **no** path parameter: one can change only
one's **own** password. Body `ProfilePasswordRequest{currentPassword,
newPassword}`:

1. `currentPassword` is verified against the stored hash (wrong → 400;
   a passwordless/SSO-only account cannot use this flow).
2. `newPassword` is validated against the policy (violation → 400).
3. `setPasswordHash` stores the new hash (+ `passwordChangedAt` + lockout reset).

Admin-driven resets continue to run via the `/admin/users/{name}/password`
path (Action.ADMIN). Web UI: a **Security** tab of its own in `profile.html`
(current + new + repeat, client precheck + server-side
policy message); `users.html` shows the server 400 message in the set-password dialog.

## 6. Login flow (order of the gates)

`POST /brain/{tenant}/access/{username}` (`AccessController.createToken`),
password path — every rejection is a uniform **401** without a body, the reason only
in audit/DEBUG:

1. Exactly one of password / refresh token (otherwise 401).
2. User exists → otherwise `verifyDecoy` + 401.
3. `status == ACTIVE` → otherwise `verifyDecoy` + 401.
4. `loginEnabled` (service accounts / manually locked) → otherwise `verifyDecoy` + 401.
5. **Lockout** (`isLocked`, §3) → otherwise `verifyDecoy` + 401 (`reason=locked`).
6. Hash present → otherwise `verifyDecoy` + 401.
7. `verify` → wrong: `recordFailedLogin` + 401; correct: if the counter is
   non-empty `resetLoginFailures`, then issue JWT (+ optional refresh token).

Existing tokens stay valid until expiry — the JWT verification (filter)
consults neither `loginEnabled` nor the lockout; only the mint endpoints do.

## 7. Data model — `UserDocument`

Relevant fields (`de.mhus.vance.shared.user.UserDocument`, collection `users`):

| Field | Type | Meaning |
|------|-----|-----------|
| `passwordHash` | `@Nullable String` | BCrypt hash; `null` = no local password (SSO-only, §8) |
| `failedLoginAttempts` | `int` | consecutive failed attempts since the last success |
| `lockedUntil` | `@Nullable Instant` | in the future ⇒ locked (auto-unlock afterwards) |
| `lastFailedLoginAt` | `@Nullable Instant` | time of the last failed attempt (diagnosis) |
| `passwordChangedAt` | `@Nullable Instant` | last password change; carried along, not enforced today |

The lockout fields are deliberately named **login-generic** (not
`passwordFailed*`), so that a later 2FA failed attempt can share the same counter.

## 9. What password security does NOT do (v1)

- No password **expiry** / no enforced rotation (`passwordChangedAt` is only
  carried along).
- No **reuse ban** / password history.
- No **tenant-configurable** policy (deliberately a global minimum standard in code).
- No Redis for lockout (persistent state → MongoDB).


## Reference

- [`permission-system.md`](permission-system.md) — authorization (who may do what)
- [`vault-access.md`](vault-access.md) — external secrets (`{{secret:…}}` / vault)
- `audit-system.md` — `authLoginFailure`/`authLoginSuccess` trail
- [`architecture-scopes-clients.md`](architecture-scopes-clients.md) — tenant/user/session model
