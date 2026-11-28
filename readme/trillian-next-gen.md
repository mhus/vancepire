# Trillian Next-Gen — Implementierung

Stand 2026-10-08. Plan: `planning/archive/trillian-next-gen.md`, Spec:
`specification/public/trillian-engine.md`.

Gebaut in zwei Schritten: P1–P8 am 2026-10-04, danach eine Validierung
(2026-10-08), die eine Reihe von Fehlern fand und behob. Dieses Dokument
beschreibt den Stand nach der Nacharbeit und warum die Teile so sind, wie
sie sind.

## Wo was liegt

| Thema | Klasse(n) |
|---|---|
| Bootstrap, fluider Loop | `TrillianSessionBootstrapper` (`maybeBootstrap`, `ensureUserLoop`) |
| Gatter | `TrillianActivationGate` (`trillian.enabled`), `TrillianModelGate` (`trillian.allowed-models`), `ModelAllowlist` |
| Wecken | `TrillianHeartbeatTick`, `TrillianWakeupService` (Leiter + Schedule-Marke) |
| Termine/Ziele | `TrillianScheduleStore`, `TrillianAgendaService`, `tools/Schedule*Tool` |
| Sessions in Projekten | `TrillianOwnSessions`, `tools/Session*Tool`, `TrillianSessionReplyListener` |
| Lebensende | `TrillianSessionLifecycleHook`, `TrillianHubSweeper` (`UserHubSweeper`-SPI in shared), `TrillianProjectDataHandler` (shared) |
| Arbeitsweise operator (P7) | Recipes `trillian-operator`, `trillian-user-operator` |
| Doktrin | Manuals `trillian-schedules`, `trillian-sessions`; Hooks in `trillian-user-prompt.md` |

## Entscheidungen aus der Nacharbeit

**Tools müssen im Engine-Basisset stehen.** `user_activity`, `schedule_*`
und `session_*` waren als Beans registriert und rollen-gegatet, aber nicht
in `ENGINE_DEFAULT_TOOLS` — damit für das Modell unsichtbar. Die E2E-Tests
hatten es nicht gemerkt, weil sie `tool.invoke()` direkt rufen. Probe dafür
jetzt `TrillianToolSurfaceE2ETest` (prüft die Tool-Fläche des Kontexts und
lässt einen echten Control-Turn `user_activity` rufen).

**Alles, was ablehnen kann, vor dem Minten.** Das Modell-Gate lief nach
`createServiceAccount`/`ensureHome`/Grant; bei Ablehnung wurde der Name nie
gespeichert, also münzte jeder Control-Turn einen weiteren Account mit
Projekt-ADMIN. Jetzt: Namen wählen (ohne Schreiben) → Recipe → Gate →
Engine → Mint, und der Name wird sofort auf den Control-Prozess
geschrieben. Der Grant läuft bei jedem Bootstrap (idempotent).

**Gate-Cascade mit Projekt-Ebene.** Das Gate bekam das Hub als
`projectId` und las damit Hub → Hub → `_vance`. Jetzt: Modell aufgelöst im
Hub (dort läuft der Loop), Allowlist über Hub → **Control-Projekt** →
`_vance` (D8).

**Leases statt `synchronized`.** `synchronized` auf dem Bean schützt nur
einen Pod und entschied außerdem auf einer veralteten Prozess-Kopie.
`trillian_wakeup_claims` trägt jetzt neben Wake-Claims auch Leases
(`lease/<key>`, Übernahme nach TTL): `bootstrap/<tenant>/<controlId>`
(2 min) und `turn/<tenant>/<loopId>` (30 min). Unter dem Lease wird frisch
gelesen. Der Turn-Lease schließt die Lücke „Self-Check auf Pod A,
Session-Reply auf Pod B → zwei Turns"; wer ihn nicht bekommt, überlässt die
Inbox dem laufenden Turn, der nach dem Release nachschaut.

**Hub wirklich fegen.** `ProjectService.deleteUserHub` löscht nur das
Projekt-Dokument (und sagt im eigenen Javadoc, dass man es nur über die
Wartung rufen darf). Schedules, Ziele, Loop-Session und Chat blieben unter
dem Hub-Namen liegen — geerbt vom nächsten Trillian gleichen Namens.
`TrillianHubSweeper` lässt alle `ProjectDataHandler` auf dem Hub laufen;
das ist die **eine benannte Ausnahme** zu „Handler sammelt nur die
Admin-Shell" (agent/brain.md, Datenhoheit), eng durch die Form: nur
`_user__trillian-…`. Bleibt etwas übrig, bleibt auch der Account
(Namensreservierung). Der Projekt-Löschpfad nutzt dieselbe SPI
(`ProjectMaintenanceService.deleteUserHub`).
Neue Namen meiden Hubs, die noch existieren.

**Termine feuern im Scan-Raster.** Fällige Schedules wurden nur beim
Leiter-Wake geprüft (bis ~1 h, nachts ~2 h zu spät, bei laufendem Worker
nie). Jetzt trägt der Loop eine Schedule-Marke (frühestes `due`), die der
Heartbeat jede Minute vergleicht; der Wake ist ein eigener Claim-Slot
(`s<millis>` neben `w<millis>`). Zustellung schreibt nur die gemeldeten
Termine fort, einzeln.

**Schedule-Robustheit.** Namen ohne `/`; ungequotete Zeitstempel
(YAML-Date) werden gelesen; unberechenbares `next` macht den Eintrag
unwirksam; Speicherfehler erreichen das Tool.

**`[bored]` opt-in.** `TrillianNature.acceptsBoredFindings()`, nur `adam`.

**Session-Marker an den Account gebunden.** Client-Name
`trillian-session:<mode>:<account>` statt `…:<loopId>`: der Loop ist fluid,
der Account nicht — Antworten erreichen den jetzt lebenden Loop. Jede Stelle
prüft, dass der Owner der Account im Namen ist (sonst konnte jeder Nutzer
Text in einen Loop schleusen). Die Loop-Session trägt keinen Marker und ist
für die Session-Tools tabu.

**Rückfluss nur der Unterhaltung.** Nur der Chat-Prozess, keine Interims,
nur Menschen als USER-Absender, nie die eigene Zeile; Zustellung über den
`EngineMessageRouter`. `<session-reply>` rendert den Text mit «…» und
Herkunftshinweis.

**`@ai` wirkt jetzt.** `session_send` ging direkt an `steer` vorbei am
Mention-Gating. Jetzt: an die Engine (Router) nur, wenn adressiert;
`@person …` landet nur im Chat.

**Ein Aufenthalt pro (Projekt, Recipe)**, Idle-Close nach 4 h, SOLO öffnet
privat, Rechte bei jedem Aufruf erneut geprüft, Ausgaben begrenzt
(`session_read` max 100 Zeilen, `user_activity` nur lebende Worker).

## Bewusst nicht gebaut

- **Timeout-Eskalation pro `session_send`** (A6.4): als Doktrin im Manual
  (`task_needs_input`, wenn eine Antwort ausbleibt), nicht als Java-Timer —
  der Loop entscheidet, wie lange eine Aufgabe warten kann.
- **`statusLabel`-Publikation** des Loops (A1, optional).
- **Cron-Ausdrücke** in Schedules — nur `every` (`m|h|d`).
