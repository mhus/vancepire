# QA Configurations

Ready-to-use CLI configs for the seed users created by
`de.mhus.vance.brain.bootstrap.BootstrapBrainService`. They match the local
brain's default state, so they work once the brain is up (port 9971 with
`scripts/dev.sh`; adjust `http-base`/`ws-base` if yours differs).

## Seeded users (tenant `acme`)

| User              | Password           | Display name    | Notes                                    |
|-------------------|--------------------|-----------------|------------------------------------------|
| `marvin.acme`     | `toon-boss`        | Marvin Acme     | Tenant admin                             |
| `wile.coyote`     | `acme-rocket`      | Wile E. Coyote  |                                          |
| `road.runner`     | `beep-beep`        | Road Runner     |                                          |
| `_acme-automaton` | `anvils-fall-down` | Acme Automaton  | Service account for headless foot daemons|

## Usage

After `mvn install`, start one CLI per terminal to drive the brain as different
identities:

```bash
java -jar server/vancepire-foot/target/vancepire-foot.jar chat --config qa/configurations/wile.coyote.yaml
java -jar server/vancepire-foot/target/vancepire-foot.jar chat --config qa/configurations/road.runner.yaml
```

The CLI status bar shows `tenant=… user=…`, so the windows are easy to tell
apart.

## Notes

- The passwords are intentionally committed: they only unlock seed data on a
  local brain. Never put real credentials under `qa/`; use `confidential/`
  (ignored by git).
- Against a fresh MongoDB the seed users are recreated on startup. Existing
  databases are left alone (`BootstrapBrainService` is idempotent).
