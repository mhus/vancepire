# Ursa — Last der Trigger begrenzen (Implementierung)

Spec: `specification/public/trigger-actions.md` §10, `ursahooks.md` §7.1. Plan und
Entscheidungen: `planning/archive/ursa-trigger-limits.md`.

**Rechnung:** Maximallast pro Projekt = Anzahl aktiver Configs × Last pro Config. Alles im
Speicher.

## Bausteine (`vance-brain`, Package `de.mhus.vance.brain.ursa`)

| Klasse | Aufgabe |
|---|---|
| `UrsaRateLimiter` | Token-Bucket pro Schlüssel (vorher `UrsaEventRateLimiter`, jetzt für Events **und** Hooks) |
| `UrsaSkipNotices` | höchstens eine Feed-Meldung pro Config und Stunde, zählt die Skips mit |
| `UrsaQuotaService` | Anzahl-Quota: Limit aus `_tenant`, „älteste zuerst", 30-s-Cache, `requireRoom` für die frühe Ablehnung |
| `UrsaQuotaExceededException` / `UrsaQuotaExceptionAdvice` | Ablehnung als Werkzeug-Fehler bzw. `409` |
| `ursahooks.UrsaHookLimits` | Rate + Parallelität pro Hook (`rateLimit`, `maxConcurrent`) |

Wo geprüft wird: `UrsaHookDispatcher.dispatch` (Hook), `UrsaSchedulerService.safeFire` (Scheduler-Tick,
vor Claim und Session), `UrsaEventService.trigger` (Event, nach dem Auflösen). Interaktive Saves:
`scheduler_set`/`hook_set`/`event_set` und die `PUT`-Endpunkte von Scheduler und Hook.

Properties: `vance.hooks.rate-limit-per-minute` (60), `vance.hooks.max-concurrent` (4),
`vance.ursa.quota.cache-ttl` (`PT30S`). Settings im `_tenant`: `ursa.quota.{scheduler,event,hook}.maxActive`
(Setting-Form `ursa-quota`; auf der Deny-Liste für Agent-Schreibzugriffe).

## E2E

`qa/ai-test` — `UrsaTriggerQuotaE2ETest` (`it`-Lane, kein LLM): Hooks, Events und Scheduler im echten
Brain gegen echtes Mongo. Je Quelle: interaktiver Save über der Grenze → `409`; ein Dokument, das wie
bei einem Kit-Apply ankommt, läuft **nicht**, das älteste schon; die Liste zeigt `overQuota`; nach dem
Anheben des Limits läuft es. Die Cache-Zeit wird im Test auf `PT1S` gekürzt, der Scheduler tickt per
`vance.scheduler.granularity=seconds` alle zwei Sekunden.

```bash
cd /path/to/vancepire && scripts/qa.sh it -Dtest=UrsaTriggerQuotaE2ETest
```

**Port:** die aitest-Brains hören auf `18080` — dort läuft aber auch der lokale Kill-Bill-Stack
(`wb dev killbill`, Container `kbdev-killbill-1`). Ist er oben, scheitert der Kontext mit
`PortInUseException`. Statt den Stack zu stoppen: `-Dserver.port=18090` anhängen (der Test liest den
Port aus `server.port`). Das `anus-test`-Modul der `it`-Lane meldet bei `-Dtest=` „No tests matching" —
das ist der Filter, kein Fehler.
