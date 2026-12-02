# Passwort-Sicherheit — Hashing, Policy & Brute-Force-Schutz

> Vancetope authentifiziert lokale Benutzerkonten über ein Passwort, das als
> **BCrypt-Hash** (Cost 12) in `UserDocument.passwordHash` liegt. Um dieses
> Fundament liegen drei Schichten Governance: eine **globale Passwort-Policy**
> (Mindestlänge, Byte-Obergrenze, Sperrliste gängiger Passwörter), ein
> **temporärer Brute-Force-Lockout** (Mongo-basiert, Auto-Unlock) und ein
> **Self-Service-Passwortwechsel** im Profil. Alle Setz-Pfade laufen durch
> **einen** zentralen Policy-Choke-Point.
>
> **Leitsatz:** einfach, aber sicher. Länge schlägt Komplexität (NIST-nah, keine
> erzwungenen Zeichenklassen); die Kryptografie ist an einer Stelle gekapselt und
> austauschbar; der Lockout-Zustand ist Business-State in MongoDB (**kein** Redis).
> Die Policy ist ein globaler Mindeststandard im Code — kein per-Tenant-Setting.
>
> **Abgrenzung:** Dies beschreibt die **lokale Passwort-Auth**. Die
> **Autorisierung** (wer darf was) liegt im
> [`permission-system.md`](permission-system.md); externe Secrets (`{{secret:…}}`,
> Vault) im [`vault-access.md`](vault-access.md). SSO (z.B. Google) und 2FA sind
> **nicht** implementiert, aber im Datenmodell vorgesehen (§8).
>
> Status: Policy, einheitlicher BCrypt-Cost, Brute-Force-Lockout (Brain-Login +
> WebDAV) und Self-Service-Wechsel gebaut und getestet (Unit + `@Tag("it")`-E2E
> `PasswordPolicyLockoutE2ETest`).

## 1. Hashing — `PasswordService`

`de.mhus.vance.shared.password.PasswordService` (`vance-shared`) ist die **einzige**
Stelle, die Kontopasswörter hasht und verifiziert.

- **Algorithmus:** BCrypt mit Salt (im Hash-String eingebettet), Work-Faktor
  `BCRYPT_COST = 12`, tenant-weit einheitlich. Kein Aufrufer instanziiert einen
  eigenen `BCryptPasswordEncoder` — anus und Setup-Wizard hashen ebenfalls über
  diesen Service. Alte Hashes mit älterem Cost verifizieren weiter (der Cost
  steckt im gespeicherten Hash).
- **API:** `hash(plaintext)` → salted Hash; `verify(plaintext, hash)` → boolean.
- **Timing-Side-Channel / User-Enumeration:** `verifyDecoy(plaintext)` führt einen
  vollständigen BCrypt-Vergleich gegen einen internen Decoy-Hash aus und verwirft
  das Ergebnis. Jeder Fehlerpfad, der sonst **vor** dem echten `verify`
  kurzschließt (unbekannter User, inaktiv, kein Hash, gesperrt), ruft `verifyDecoy`
  — so ist die Antwortlatenz für „User existiert nicht" nicht von „falsches
  Passwort" unterscheidbar. Konsequent angewandt im Brain-Login.

Der Algorithmus ist gekapselt: ein späterer Wechsel (z.B. Argon2) ist eine
Änderung nur in `PasswordService`.

## 2. Policy — `PasswordPolicyService`

`de.mhus.vance.shared.password.PasswordPolicyService` (`vance-shared`) erzwingt einen
**globalen, hartkodierten** Mindeststandard (bewusst **kein** per-Tenant-Setting-Form
— ein Mindeststandard, keine Tenant-Auth-Konfiguration). NIST-nah:

| Regel | Wert | Begründung |
|-------|------|-----------|
| Mindestlänge | **10 Zeichen** | Länge > Komplexität |
| Maximum (hart, UTF-8) | **72 Byte** → ablehnen | BCrypt schneidet bei 72 Byte still ab; längere Passwörter würden unbemerkt geschwächt |
| Sperrliste | gebundelte Common-Password-Liste, **case-insensitiv** | blockt gängige/geleakte Passwörter, die die Längenregel passieren (`password123` etc.) |
| Zeichenklassen | **keine** erzwungen | erzwungene Klassen sind laut NIST kontraproduktiv |

`validate(plaintext)` kehrt bei Erfolg normal zurück und wirft sonst
`PasswordPolicyException` mit einer **user-facing** englischen Meldung (genau eine
gescheiterte Regel). Die Sperrliste (`common-passwords.txt`, Classpath-Resource)
wird einmalig beim Start in ein `HashSet` geladen.

## 3. Brute-Force-Lockout

Fehlversuch-Zähler und temporäre Sperre liegen als Felder auf `UserDocument`
(§7) und werden **atomar** über `MongoTemplate` in `UserService` verwaltet
(Datenhoheit). **Kein Redis** — Lockout ist persistenter Business-State, kein
flüchtiger Live-State.

| Parameter | Wert |
|-----------|------|
| Schwelle | **5** aufeinanderfolgende Fehlversuche |
| Sperrdauer | **15 Minuten**, danach **Auto-Unlock** (keine Admin-Aktion nötig) |

- `recordFailedLogin(tenant, name)` — inkrementiert `failedLoginAttempts` (`$inc` +
  `lastFailedLoginAt`); erreicht der Zähler die Schwelle, wird `lockedUntil = now +
  15min` gesetzt **und der Zähler auf 0 zurückgesetzt** (frisches Fenster nach
  Ablauf).
- `resetLoginFailures(tenant, name)` — nullt Zähler + `lockedUntil` bei
  erfolgreichem Login (im Happy-Path guarded, damit der Regelfall schreibfrei
  bleibt) und bei jedem Passwortwechsel.
- `isLocked(user)` — reine Prüfung `lockedUntil != null && now < lockedUntil`.

**Enforcement:** Beide Passwort-Login-Flächen prüfen `isLocked` vor `verify`
(inkl. `verifyDecoy` + uniformer 401/Reject, damit ein gesperrtes Konto nicht von
einem falschen Passwort unterscheidbar ist) und zählen Fehlversuche:
`AccessController` (JWT-Mint, nur der Passwort-Pfad — der Refresh-Token-Pfad ist
ausgenommen, das ist kein Guessing-Angriff) und `VanceWebDavSecurityManager`
(Basic-Auth für WebDAV).

## 4. Setz-Pfade — ein Policy-Choke-Point

Jeder Pfad, der ein Passwort setzt, ruft `PasswordPolicyService.validate` **vor**
`PasswordService.hash`:

| Pfad | Endpoint / Command | Modul |
|------|--------------------|-------|
| Admin: User anlegen | `POST /brain/{tenant}/admin/users` | `UserAdminController` (`vance-brain`) |
| Admin: Passwort setzen | `PUT /brain/{tenant}/admin/users/{name}/password` | `UserAdminController` |
| Self-Service (§5) | `PUT /brain/{tenant}/profile/password` | `ProfileController` |
| Erst-Setup | Bootstrap-Datei | `BootstrapFileLoader` |

Eine Policy-Verletzung wird an REST-Pfaden zu **HTTP 400** mit der
Policy-Meldung. Ein
**null/leeres** Passwort beim Anlegen erzeugt ein passwortloses Konto (SSO-only,
§8) — die Policy greift nur, wenn ein Passwort gesetzt wird.

`UserService.setPasswordHash(tenant, name, hash)` ist der einzige Store-Punkt:
er stempelt `passwordChangedAt` und **löscht den Lockout-Zustand** (frisches
Passwort startet das Fehler-Fenster neu). Der Klartext wird nie geloggt.

**Bootstrap-Ausnahme:** `BootstrapBrainService` (Acme-Demo-Seed) hasht direkt über
`PasswordService` (Cost 12), **umgeht aber die Policy** — es ist ein Seed-Pfad,
kein User-Input. Die Demo-Seed-Passwörter sind bewusst kurz (an QA-Fixtures
gekoppelt) und nur hinter `vance.bootstrap.acme` aktiv.

## 5. Self-Service-Passwortwechsel

`PUT /brain/{tenant}/profile/password` (`ProfileController`) — Subjekt ist der
authentifizierte User aus dem JWT, **kein** Pfad-Parameter: man kann ausschließlich
das **eigene** Passwort ändern. Body `ProfilePasswordRequest{currentPassword,
newPassword}`:

1. `currentPassword` wird gegen den gespeicherten Hash verifiziert (falsch → 400;
   ein passwortloses/SSO-only-Konto kann diesen Flow nicht nutzen).
2. `newPassword` wird gegen die Policy validiert (Verstoß → 400).
3. `setPasswordHash` speichert den neuen Hash (+ `passwordChangedAt` + Lockout-Reset).

Admin-getriebene Resets laufen weiterhin über den `/admin/users/{name}/password`-
Pfad (Action.ADMIN). Web-UI: eigener **Security**-Tab in `profile.html`
(aktuelles + neues + Wiederholung, Client-Vorabprüfung + serverseitige
Policy-Meldung); `users.html` zeigt die Server-400-Meldung im Set-Password-Dialog.

## 6. Login-Flow (Reihenfolge der Gates)

`POST /brain/{tenant}/access/{username}` (`AccessController.createToken`),
Passwort-Pfad — jede Ablehnung ist ein uniformer **401** ohne Body, der Grund nur
im Audit/DEBUG:

1. Genau eines von Passwort / Refresh-Token (sonst 401).
2. User existiert → sonst `verifyDecoy` + 401.
3. `status == ACTIVE` → sonst `verifyDecoy` + 401.
4. `loginEnabled` (Service-Accounts / manuell gesperrt) → sonst `verifyDecoy` + 401.
5. **Lockout** (`isLocked`, §3) → sonst `verifyDecoy` + 401 (`reason=locked`).
6. Hash vorhanden → sonst `verifyDecoy` + 401.
7. `verify` → falsch: `recordFailedLogin` + 401; korrekt: bei nicht-leerem
   Zähler `resetLoginFailures`, dann JWT (+ optional Refresh-Token) ausstellen.

Bestehende Tokens bleiben bis zum Ablauf gültig — die JWT-Verifikation (Filter)
konsultiert weder `loginEnabled` noch den Lockout; nur die Mint-Endpoints tun das.

## 7. Datenmodell — `UserDocument`

Relevante Felder (`de.mhus.vance.shared.user.UserDocument`, Collection `users`):

| Feld | Typ | Bedeutung |
|------|-----|-----------|
| `passwordHash` | `@Nullable String` | BCrypt-Hash; `null` = kein lokales Passwort (SSO-only, §8) |
| `failedLoginAttempts` | `int` | aufeinanderfolgende Fehlversuche seit letztem Erfolg |
| `lockedUntil` | `@Nullable Instant` | in der Zukunft ⇒ gesperrt (Auto-Unlock danach) |
| `lastFailedLoginAt` | `@Nullable Instant` | Zeitpunkt des letzten Fehlversuchs (Diagnose) |
| `passwordChangedAt` | `@Nullable Instant` | letzte Passwortänderung; mitgeführt, heute nicht erzwungen |

Die Lockout-Felder sind bewusst **login-generisch** benannt (nicht
`passwordFailed*`), damit ein späterer 2FA-Fehlversuch denselben Zähler mitnutzen
kann.

## 9. Was Passwort-Sicherheit NICHT macht (v1)

- Kein Passwort-**Ablauf** / keine erzwungene Rotation (`passwordChangedAt` wird
  nur mitgeführt).
- Keine **Reuse-Sperre** / Passwort-History.
- Keine **tenant-konfigurierbare** Policy (bewusst globaler Mindeststandard im Code).
- Kein Redis für Lockout (persistenter State → MongoDB).


## Referenz

- [`permission-system.md`](permission-system.md) — Autorisierung (wer darf was)
- [`vault-access.md`](vault-access.md) — externe Secrets (`{{secret:…}}` / Vault)
- `audit-system.md` — `authLoginFailure`/`authLoginSuccess`-Trail
- [`architecture-scopes-clients.md`](architecture-scopes-clients.md) — Tenant/User/Session-Modell
