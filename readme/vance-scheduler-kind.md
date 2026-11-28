# Scheduler-Dokument-Kind `vance-scheduler` — Implementierung

> Gebaut 2026-09-17. Spec: [`specification/public/scheduler.md`](../specification/public/scheduler.md) §2a
> (Kind-Abschnitt neu). Familien-Kontext: [`workflows.md`](../specification/public/workflows.md) §2.5.

Scheduler-Definitionen sind jetzt **typisierte Dokumente**: sie tragen den
Document-Kind `vance-scheduler` im reservierten `$meta`-Header — zweites
Mitglied der `vance-*`-Konfigurationskind-Familie nach `vance-workflow`.
Der Kind wird vom System gestanzt, nicht vom Autor, und eine Scheduler-Definition
ist überall im Projekt gültig (Entwurf, Vorlage, Kopie), aber nur unter
`_vance/scheduler/` aktiv. Kind ≠ Ort, wie bei Workflows.

## Backend — `vance-shared`

| Datei | Rolle |
|---|---|
| `UrsaSchedulerLoader.KIND` | Konstante `vance-scheduler` |
| `UrsaSchedulerLoader.parseValidated(name, yaml)` | statische Validierung; `validateYaml` delegiert dorthin. Statisch, damit der KindHandler auch ohne Loader-Bean validieren kann (Spiegel von `MagratheaWorkflowLoader.parseYaml`) |
| `UrsaSchedulerLoader.ensureKindMeta(yaml)` | Write-Time-Stempel: typisierter SnakeYAML-Roundtrip, der ein vorhandenes `$meta` (z.B. `privileged`) erhält und nur `kind` ergänzt. Ungültiges YAML / keine Map → unverändert zurück (die normale Validierung meldet den Fehler), bereits gestempelt → Byte-identisch zurück |
| `UrsaSchedulerKindHandler` | `KindHandler`-Bean, Validierung delegiert an `parseValidated`; Finding-Code `vance-scheduler-parse`, Location = Dokumentpfad, Scheduler-Name in der Meldung aus dem Datei-Stamm (analog `WorkflowKindHandler`) |

**Stempel-Sites:** `UrsaSchedulerToolSupport.upsert` (Tool `scheduler_set`,
Deckel Create **und** Update) und `UrsaSchedulerController.saveScheduler`
(REST `PUT`). Der Scheduler-Parser ignoriert `$meta`, ein gestempeltes Body
parst exakt wie vorher.

**Fallback-Verhalten Alt-Dokumente:** Docs ohne Kind laufen unverändert
weiter; beim nächsten Schreiben über Tool/REST wird der Kind nachgezogen.
KEIN Bootstrap-Backfill (Anti-Pattern gemäß `agent/brain.md`), KEIN
`@PostConstruct`.

**Manual:** `_vance/creator/manuals/scheduling.md` hat einen kurzen Abschnitt
zum Kind (das LLM schreibt `$meta` nie selbst) und `vance-scheduler` als
Trigger-Keyword.

**Document-Template:** `_vance/templates/scheduler.yaml` + `scheduler.tmpl.yaml`
(vance-brain resources). `folder: _vance/scheduler` gepinnt (nur dort ist ein
Scheduler aktiv), Cadence-Select (hourly/daily/weekly/monthly/once) + Felder für
Stunde/Minute/Interval/Wochentage/Monatstag/Zeitpunkt/Zeitzone, Recipe + Prompt.
Der Body rendert per Pebble den Cron (bzw. `at:`) und trägt selbst
`$meta.kind: vance-scheduler`. Template-Apply schreibt mit User-Actor →
reservierter Prefix → Project-ADMIN nötig (bewusst, gleiche Schwelle wie der
REST-Controller).

**Help-Docs:** `help/en/doc-kind-vance-scheduler.md` + `help/de/…` — Erstsicht
im Cortex-Hilfe-Panel, konventionsgemäß über
`kind-registry:vance-scheduler` → `doc-kind-<id>.md` aufgelöst.

## Frontend — `@vance/vance-face`

| Datei | Rolle |
|---|---|
| `kindViews/schedulerFormCodec.ts` | Codec: `parseSchedulerDoc`/`serializeSchedulerDoc` (js-yaml, `JSON_SCHEMA` — ISO-Datetimes bleiben Strings; leeres Body → `{}`), Cron-⇄Form-Analyse (`scheduleFromDoc`/`applySchedule`/`cronFromSchedule`), Target-Handling (`targetFromDoc`/`applyTarget`, die drei Ziel-Keys sind exklusiv) |
| `kindViews/SchedulerFormView.vue` | Form-View: Was/Wann/Identität-Sektionen, Modusauswahl stündlich (alle N Stunden + Minute)/täglich (Uhrzeit)/wöchentlich (Wochentage + Uhrzeit)/monatlich (Tag des Monats + Uhrzeit)/einmalig (Zeitpunkt)/**andere (roher Cron-String)** |
| `document/builtInKinds.ts` | Registrierung `vance-scheduler` mit parse/serialize + `SchedulerFormView`; Tab-Label `documents.schedulerView.tabLabel` |
| `cortex/components/CreateDocumentModal.vue` | Kind-Option + Label „Scheduler (Ursa)“ + YAML-only-Mime-Zwang + Stub (spiegelt exakt, was `scheduler_set` schreibt) |
| `components/` (Package) | `VInput.type` um `time`/`date`/`datetime-local` erweitert |

**Das Modell ist die ganze YAML-Map** (`Record<string, unknown>`), kein getypter
Schnitt: das Formular besitzt genau die Felder, die es rendert, und jeder andere
Key (`$meta`, `params`, `tags`, `lockMode`, …) überlebt jeden Round-Trip. Damit
kann das Formular nie Konfiguration verlieren, die es nicht kennt.

**Degradation statt Falschdarstellung:** ein Cron, den die Form nicht ausdrücken
kann (Quartz-Makros, `L`, `#`, 5-Feld-Unix, Sekunden-Granularität ≠ 0) wird als
Modus „andere“ mit dem **rohen Ausdruck** in einem Textfeld gezeigt — editierbar,
exakt wie gespeichert. Beim Speichern wird derselbe String zurückgeschrieben.
Bewusst: der Server upgradet 5-Feld-Crons beim `scheduler_set`; das Formular
schreibt nichts um, was es nicht versteht.

**Speicherpfad:** der View emittiert `update:doc`, der Shell serialisiert und
schreibt über den normalen Dokument-Pfad — der reservierte `_vance/`-Prefix
erzwingt dabei Project-ADMIN (gleiche Regel wie der Raw-Edit-Tab). Kein
Sonderweg über die Scheduler-REST-API: der Dokument-Tab ist schon der
Document-Pipeline-Pfad, ein zweiter würde Writer-Identity und Lock umgehen.

**Weekly-Kanonicalisierung:** Wochentagsbereiche (`MON-FRI`, auch Wrap-around
`FRI-MON`) expandiert der Codec in die kanonische MON-first-Menge; beim
Rückbau entsteht eine Liste (`MON,TUE,…`), kein Bereich. Semantik stabil,
Notation kann sich ändern.

**Draft-Banner:** Doc mit Kind außerhalb `_vance/scheduler/` zeigt einen
Hinweis (Entwurf, feuert nicht) — dieselbe Kind-≠-Ort-Semantik wie im
Workflow-Flow-View.

## Tests

- `vance-shared`: `UrsaSchedulerKindHandlerTest` (Validierung: gut, kaputter
  Cron, fehlender Trigger, Draft außerhalb des Prefix), erweitertes
  `UrsaSchedulerLoaderTest` (`ensureKindMeta`: Stempeln, `$meta`-Erhalt,
  Verbatim bei schon gesetzt / unparsembarem / Nicht-Map-YAML; `parseValidated`
  akzeptiert gestempeltes Body).
- `vance-face`: `schedulerFormCodec.test.ts` (26 Tests: Round-Trip-Erhalt
  fremder Keys, alle Cron-Formen ⇄ Form, Degradation, Ziel-Exklusivität).

## Verwandt

- [`specification/public/scheduler.md`](../specification/public/scheduler.md) — Produkt-Referenz
- [`specification/public/workflows.md`](../specification/public/workflows.md) §2.5 — das Vorbild des Kind-Abschnitts
- `readme/addon-development.md` — wie Addons eigene Kinds beitragen
