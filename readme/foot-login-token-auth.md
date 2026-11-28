# Foot Login & Token-Auth (`.vancetope/`)

Beschreibt, wie der CLI-Client `vance-foot` sich authentifiziert: persistierte,
refreshbare Tokens in einem projekt-lokalen `.vancetope/`-Verzeichnis, die
`/login` / `/logout`-Commands und das Startup-Verhalten. Das ist die
umgesetzte **Phase 1** aus `specification/cli-token-auth-plan.md`;
der langfristige OAuth-/Browser-Flow (Phasen 2–4) ist dort beschrieben.

Alle Klassen liegen im Package `de.mhus.vance.foot.auth` (Ausnahmen:
`LoginSlashCommand`/`LogoutSlashCommand` in `command/`, `PendingLinePrompt` in
`ui/`).

## Zwei-Datei-Split: Bindung vs. Secret

Das `.vancetope/`-Verzeichnis trennt bewusst in zwei Dateien, damit die
Server-/Projekt-Bindung teilbar bleibt, das Credential aber nie ins Repo
gerät:

- **`.vancetope/project.yaml`** — die **Bindung** (kein Secret, committbar):

  ```yaml
  brain:
    httpBase: https://brain.example.com
    wsBase: wss://brain.example.com
  tenant: acme
  project: my-project
  username: wile        # nur Default-Vorschlag für /login
  ```

  Use-Case A („der Ordner gehört zu Server X / Projekt Y"): committen — wer
  klont, ist sofort auf dem richtigen Server und muss nur `/login`
  (eigener Account). Use-Case B (solo): einfach nicht committen.

- **`.vancetope/access.yaml`** — das **Secret** (`chmod 600`, nie committen):

  ```yaml
  username: wile
  accessToken: <jwt>
  accessExpiresAt: 1753500000000     # Unix-millis
  refreshToken: <jwt>
  refreshExpiresAt: 1756000000000
  ```

DTOs: `ProjectBinding` / `AccessData`. I/O: `ProjectBindingStore` /
`AccessStore`. `AccessStore` schreibt owner-only (POSIX `600`; auf
Nicht-POSIX-FS still übersprungen) und legt die Datei vor dem Schreiben
restriktiv an, damit der Token nie kurz world-readable ist.

## Pfad-Auflösung: „Projekt gewinnt, sonst global"

`VancePaths` ist die einzige Stelle, die die Location kennt:

1. **Projekt-lokal** `./.vancetope` (relativ zum CWD) — aktiv, wenn es existiert
   **und** Local-Mode an ist.
2. sonst **globaler Home** — `$VANCE_HOME` falls gesetzt, sonst `~/.vancetope`
   (die historische Location, geteilt mit permissions/history/foot-tools).

- **Lesen** beim Start: `activeDir()` (projekt-lokal wenn vorhanden, sonst global).
- **Schreiben** eines frischen `/login`: `loginTargetDir()` — projekt-lokal per
  Default (wird angelegt), global nur wenn Local-Mode aus ist.
- `--no-local` schaltet die projekt-lokale Ebene für einen Lauf ab
  (`VancePaths.setLocalEnabled(false)`).
- Test-Overrides: `-Dvance.local.dir` / `-Dvance.home` (die QA-E2E-Harness
  isoliert damit den globalen Home pro Testlauf).

## Token-Cascade beim Connect

`FootAuthService.acquireAccessToken()` wird von `ConnectionService.connect()`
gerufen und probiert in dieser Reihenfolge:

1. **Gültiger Access-Token** in `access.yaml` (mit 60 s Skew) → direkt nutzen,
   kein Netzwerk.
2. **Gültiger Refresh-Token** → `POST /brain/{tenant}/access/{username}` mit
   `refreshToken` + `requestRefreshToken=true` (rollierend); neue Tokens werden
   in dieselbe Datei zurückgeschrieben.
3. **Konfiguriertes `vance.auth.password`** → Passwort-Mint, aber **nicht
   persistiert**. Das ist der unveränderte Dev-Zero-Config-Pfad
   (`acme/wile.coyote/acme-rocket` aus `application.yaml`) — Foot in einem
   beliebigen Ordner starten legt so kein Token-File an.
4. sonst `AuthRequiredException` → „No valid stored credentials — run /login".

Der Mint-HTTP-Call sitzt hinter `AccessTokenClient` (Default
`HttpAccessTokenClient`), damit die Cascade ohne echtes HTTP testbar ist.
Der Server-Endpoint (`AccessController`) ist unverändert — er kann
password-**oder** refreshToken-Login schon lange.

## `/login` und `/logout`

`/login [username [project [password]]]`:

- Läuft **asynchron** auf einem Worker-Thread — der REPL-Input-Thread muss frei
  bleiben, weil er die Prompt-Antworten liefert (sonst Deadlock, analog zum
  Sandbox-Permission-Prompt).
- Feld-Auflösung (`computeDefaults`): Argument → bestehende `project.yaml` →
  Config. Fehlende Felder werden interaktiv abgefragt; der **Username** wird bei
  fehlender Bindung bewusst abgefragt (Config-Default nur als Prefill), damit
  man sich nicht versehentlich als Dev-Account einloggt. Bei einer frischen
  Bindung wird auch die **Brain-URL** abgefragt (`wsBase` aus `httpBase`
  abgeleitet, `https→wss` / `http→ws`).
- Positional: 1 Arg = Username, 2 = Username + Projekt, 3 = + Passwort.
- Mintet mit `requestRefreshToken=true`, schreibt `access.yaml` + `project.yaml`
  (`FootAuthService.login`), prüft die `.gitignore`, (re)connectet und
  bootstrappt ins gebundene Projekt.

`/logout`: trennt die Verbindung und löscht `access.yaml`. Der Refresh-Token
ist ein self-expiring JWT ohne Server-Revocation (das kommt in Phase 2), daher
ist Logout ein lokaler Delete.

### Passwort-Prompt (maskiert)

`PendingLinePrompt` ist der generische Cross-Thread-Handoff (wie
`PendingPermissionPrompt`): der Worker-Thread blockiert in `ask(...)`, die
REPL liefert die Zeile via `offerAnswer(...)`. Bei `masked=true` rendert
`LiveRegion` die Eingabe als `•` (gleiche Zeichenzahl → Cursor-Mathe bleibt
korrekt, Ghost-Completion aus). `ChatRepl.onSubmit` erkennt einen aktiven
Line-Prompt und schreibt die Antwort **weder in die History noch ins Echo** —
so leakt ein Passwort nicht auf Platte oder in den Scrollback. Eine leere Zeile
ist während eines Prompts eine gültige Antwort (Default akzeptieren / überspringen).

## `.gitignore`-Schutz

`GitignoreGuard.ensureAccessIgnored(vanceDir)` läuft nach jedem `/login`:

- sucht per Aufwärtssuche das enclosing `.git`;
- kein Repo → nichts zu tun;
- prüft die Repo-Root-`.gitignore` (Textscan der gängigen Formen: die Datei
  selbst, das `.vance`-Verzeichnis bare/mit Slash, root-anchored, `**/.vancetope/`);
- fehlt der Schutz → hängt **`.vancetope/access.yaml`** an (nur das Secret, damit
  ein bewusst geteiltes `project.yaml` committbar bleibt) und weist den User
  darauf hin.

## Startup

`VanceFootCommand.call()` legt vor den CLI-Flag-Overrides die `project.yaml`-
Bindung über `FootConfig` (`ProjectBindingApplier`) — Präzedenz
`application.yaml` < `project.yaml` < CLI-Flags. Setzt die Bindung ein Projekt,
armt das automatisch den Welcome-Auto-Bootstrap (`AutoBootstrapService`): ein
Ordner mit gespeichertem Login bootet ohne Flags direkt in sein Projekt.
`--no-connect` / `--no-bootstrap` / `--resume` überschreiben das wie bisher.

## Transport-Sicherheit

`TransportGuard` (geteilt von Connect **und** Login) lehnt Plaintext
(`http://`/`ws://`) zu einem Nicht-Loopback-Brain ab, außer
`vance.brain.allowInsecureTransport=true`. Loopback-Plaintext (lokale Dev) ist
immer erlaubt; ein Plaintext-Ziel mit gesetztem Passwort wird gewarnt.

## Tests

Unit-Tests unter `vance-foot/src/test/.../auth/` und `.../command/`:
`VancePathsTest`, `AccessStoreTest`, `ProjectBindingStoreTest`,
`ProjectBindingApplierTest`, `FootAuthServiceTest` (Cascade mit Fake-Client +
injizierbarer Uhr), `GitignoreGuardTest`, `LoginSlashCommandTest`
(`computeDefaults` / `deriveWsBase`) sowie `ConnectionServiceTransportTest`
(delegiert an `TransportGuard`). Der interaktive maskierte Prompt braucht ein
echtes PTY und wird nicht automatisiert getestet.
