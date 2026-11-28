# Ursa Trigger-Limits — Last der drei Trigger-Quellen begrenzen

> Stand 2026-11-19. Plan, noch nicht gebaut. Ziel: die Last, die Scheduler, Events
> und Hooks in der Cloud erzeugen können, nach oben begrenzen — mit einer
> Rechnung, die man vorrechnen kann.
>
> Siehe auch: scheduler |
> events |
> ursahooks |
> trigger-actions |
> project-archive-quota (Muster der Quota-Settings) |
> verworfen: ursa-cascade-guard

---

## 1. Ausgangslage

Ursa hat drei gleichrangige Trigger-Quellen über denselben `TriggerAction`-Vertrag
und denselben `ActionExecutorRegistry`:

| Quelle | Anlass | Ablage | Code | `TriggerKind` |
|---|---|---|---|---|
| Scheduler | Zeit (Cron / `at`) | `_vance/scheduler/<name>.yaml` | `ursascheduler` | `SCHEDULER` |
| Event | eingehender HTTP-Aufruf (Webhook) | `_vance/events/<name>.yaml` | `ursaeventtrigger` | `EVENT` |
| Hook | Brain-internes Lifecycle-Ereignis | `_vance/hooks/<event>/<name>.yaml` | `ursahooks` | `HOOK` |

**Begriff:** „Event" heißt in Ursa immer der eingehende Webhook. Das interne
Ereignis, auf das ein Hook lauscht, heißt **Lifecycle-Event** (`UrsaHookEventName`).
Der Name `UrsaEventRateLimiter` ist deshalb irreführend: er meint nur den Webhook.

### Was heute begrenzt

| Quelle | Schutz heute | Lücke |
|---|---|---|
| Scheduler | Cloud-Granularität stündlich (`vance.scheduler.granularity`, `CronGranularityPolicy`), Overlap-Policy | keine Obergrenze für die **Anzahl** pro Projekt |
| Event | Token-Bucket pro Event (`UrsaEventRateLimiter`, Default 120/min, `rateLimit` im YAML), Async-Slot-Pool, 429 + `Retry-After`, Weitergabe des 429 durch den `UrsaEventForwarder` | keine Obergrenze für die **Anzahl** pro Projekt |
| Hook | nur der Timeout pro Hook (max. 30 s) | **gar nichts:** weder Rate noch Parallelität noch Anzahl |

`ursahooks.md` §7.1 reserviert ein Budget als „v2", erzwungen wird nichts.

---

## 2. Entschieden

1. **Maximallast = Anzahl aktiver Configs × Last pro Config.** Beide Faktoren
   werden begrenzt, bei allen drei Quellen.
2. **Gezählt werden Configs (Dokumente), nicht Läufe.** Es gibt keinen
   projektweiten Laufzähler und keine Mongo-Collection.
3. **Alles In-Memory und pod-lokal.** Events werden vom `UrsaEventForwarder` an den
   Pod geleitet, der das Projekt hält; Scheduler und Hooks feuern dort. Ein Projekt
   hat einen Owner, also zählt dort genau ein Pod.
4. **Zu viel wird übersprungen, nie gequeued.** Ein Queue verschiebt die Last nur
   und wächst bei Rückkopplung endlos. Der Skip ist **sichtbar** (§5).
5. **Die Dokumente bleiben unverändert.** Kein Umschalten von `enabled` beim
   Schreiben (würde Kit-Dokumente verfälschen, wäre YAML-Manipulation und nicht
   umkehrbar). Die Quota wirkt beim **Laden**.

### Last pro Config

| Quelle | Last pro Config begrenzt durch | Aufwand |
|---|---|---|
| Scheduler | Cron, in der Cloud stündlich → höchstens 24 Läufe pro Tag | keiner |
| Event | Token-Bucket pro Event + Async-Slots | keiner |
| Hook | **fehlt** → Rate (`rateLimit`) + Parallelität (`maxConcurrent`) pro Hook | neu |

---

## 3. Anzahl-Quota

**Settings** im Projekt `_tenant`, Muster `project.quota.maxActive`
(leer oder `0` = kein Limit; Setting-Form in Kategorie `quotas`, nur in `_tenant`):

| Setting (Vorschlag) | Zählt |
|---|---|
| `ursa.quota.scheduler.maxActive` | aktive Scheduler-Configs pro Projekt |
| `ursa.quota.event.maxActive` | aktive Event-Configs pro Projekt |
| `ursa.quota.hook.maxActive` | aktive Hook-Configs pro Projekt |

### Zwei Schichten

**Schicht 1 — Garantie beim Laden.** Die Loader (`UrsaSchedulerLoader`,
`UrsaEventLoader`, `UrsaHookLoader`) entscheiden ohnehin, welche Dokumente aktiv
sind, und sind gecacht. Es gilt `wirksam = enabled ∧ innerhalb der Quota`.
- Auswahl: **älteste zuerst** (`createdAt`). Ein neues Dokument verdrängt nie ein
  bestehendes; Sortieren nach Name wäre willkürlich.
- Überzählige Configs werden nicht aktiviert, ihr Dokument bleibt unverändert.
  Status `inactive: quota` in Liste, Cortex und REST.
- Wird die Quota nachträglich gesenkt oder erhöht, wirkt das beim nächsten Laden
  (Cache-Invalidierung über `DocumentChangedEvent`; Setting-Änderung muss den Loader
  ebenfalls invalidieren).
- Deckt alle Eingänge ab: Kit-Apply, WebDAV, Restore, Move, REST.

**Schicht 2 — frühe Ablehnung für interaktive Schreiber (Komfort).**
`scheduler_set`/`hook_set`/REST legen ein aktives Dokument über der Quota nicht an
und melden klar „3 von 2 aktiven". Kit-Apply und SYSTEM-Writes werden **nicht**
abgelehnt; dort greift nur Schicht 1. Muster: ein prüfender (nicht verändernder)
Schritt wie `enforceExecutionIdentity` mit dem `RunAsReader`-SPI.

### Offene Punkte

- **Tenant-Dokumente** (`_tenant/hooks/…`) gelten für alle Projekte. Vorschlag: nur
  **Projekt**-Dokumente zählen; `_tenant`-Write ist ohnehin TENANT_ADMIN.
- **Trillian/Service-Accounts** (`_vance-*`): vermutlich ausgenommen — zu klären.
- **`createdAt`** im Loader: prüfen, ob an der Stelle verfügbar.

---

## 4. Limit pro Hook (neu)

- `rateLimit` (Aufrufe pro Minute) im Hook-YAML, Default systemweit
  (`vance.hooks.rate-limit-per-minute`), `0` = aus. Dasselbe Muster wie
  `vance.events.rate-limit-per-minute`.
- `maxConcurrent` pro Hook, Gegenstück zu den Async-Slots der Events. Last ist
  Rate × Laufzeit; mit 30-s-Timeout und 60/min wären das sonst bis zu 30 parallele
  Läufe pro Hook.
- Der Bucket wird **vor** `executeBounded` im `UrsaHookDispatcher` gefragt.
  Schlüssel: Tenant, Projekt, Lifecycle-Event, Hook-Name.

### Limiter herauslösen

`UrsaEventRateLimiter` ist package-private in `ursaeventtrigger` und trägt einen
Webhook-Namen. Er ist aber ein neutraler Token-Bucket pro String-Schlüssel mit
injizierbarer Uhr. Schritte:
1. Umbenennen in `UrsaRateLimiter`, `public`, in ein neutrales Package (`ursa`).
2. `UrsaEventService` und `UrsaEventRateLimiterTest` ziehen mit.
3. `UrsaHookDispatcher` nutzt ihn.

---

## 5. Verhalten bei Überlauf

| Quelle | Antwort |
|---|---|
| Event | unverändert: **429 + `Retry-After`** an den HTTP-Absender, Outcome `rate_limited` |
| Scheduler | Tick wird übersprungen, `SKIPPED:rate-limited` im Run-Log — **vor** `systemSessionResolver.resolve`, damit keine Session entsteht |
| Hook | Lauf übersprungen, `SKIPPED:rate-limited` im Event-Log |

Das 429 ist eine Antwort an einen HTTP-Absender und existiert nur bei Events.

Sichtbarkeit:
- Hooks (Schritt 2, gebaut): **eine** Zeile pro Hook und Stunde im Aktivitäts-Feed
  (`outcome=skipped`, WARN), die die Zahl der übersprungenen Läufe nennt. Ein
  Inbox-Item an `createdBy` ist **nicht** gebaut — offen, falls der Feed als
  Sichtbarkeit nicht reicht.
- Metrik-Zähler pro Config (`outcome=rate_limited`): bei Hooks noch offen (Events haben ihn).
- Überzählige Configs (§3): einmalige Meldung beim Laden in Log und Aktivitäts-Feed.

**Preis:** Ein übersprungener Hook-Lauf ist verloren — kein Retry, keine
Dead-Letter-Queue (offener Punkt in `ursahooks.md`). Für Lifecycle-Hooks
(Benachrichtigung, Nebenwirkung) vertretbar. Wer mehr braucht, erhöht das Limit.

### In-Memory: Ränder

- Beim Pod-Neustart oder Projekt-Handover startet der Bucket voll — einmal ein
  kleiner Burst, danach gilt das Limit.
- Prüfstelle sind die **drei Aufrufer**, nicht die Registry: sie bedient auch
  `TOOL`, `USER` und `WORKFLOW`, und an den Aufrufern ist vorher schon Arbeit
  passiert (System-Session beim Scheduler, Async-Annahme bei Events).

---

## 6. Nicht Teil dieses Plans

- **Hook-Rückkopplung** (`process.completed` → Recipe → Prozess endet → …). Der
  direkte Fall ist schon gebrochen: ein von einem Hook gespawnter Prozess trägt
  `triggerOrigin.kind=HOOK` und feuert keine Lifecycle-Hooks erneut
  (`ursahooks/package-info.java`, `UrsaHookProcessLifecycleListener`). Indirekte
  Ketten (Hook → Script → Dokument → …) deckt das nicht ab; der Kaskaden-Guard dafür
  wurde bewusst verworfen (`rejected/ursa-cascade-guard.md`), weil er nur bei
  vollständiger Abdeckung aller Träger ein Netz ist. Das Limit pro Hook ist der
  **Boden**: es verhindert solche Ketten nicht, begrenzt aber ihren Schaden.
- **Kosten eines Laufs.** Ein Hook mit `recipe:` spawnt einen Prozess; was der
  kostet, regeln die LLM-Kostenbudgets (`llm-resource-management.md` §5a). Die
  Limits hier sagen nur, **wie oft** gefeuert wird.
- **Auto-Disable** bei Fehler-Quorum und **Tenant-Deckel** über alle Projekte:
  spätere zweite Stufe.
- **Mongo-Zähler / Projekt-Summe über alle Quellen:** verworfen, weil die Rechnung
  Anzahl × Rate ohne ihn aufgeht (siehe §2).

---

## 7. Reihenfolge

1. `UrsaEventRateLimiter` → `UrsaRateLimiter` (public, neutral), Tests umziehen.
2. ~~Hook-Limit: `rateLimit`, `maxConcurrent`, Default-Setting, Aufruf im Dispatcher,
   Skip-Eintrag im Feed.~~ **Gebaut (2026-11-19):** `UrsaHookLimits`, Felder in
   `UrsaHookDef`/`UrsaHookYamlParser`, `vance.hooks.rate-limit-per-minute` (60) und
   `vance.hooks.max-concurrent` (4), `MegadodoService.hookRunSkipped`; Spec
   `ursahooks.md` §4/§7.1. Offen daraus: Inbox-Item, Metrik.
3. ~~Anzahl-Quota: Settings + Setting-Form, Schicht 1 in den drei Loadern.~~ **Gebaut
   (2026-11-19):** `UrsaQuotaService` (`brain.ursa`), `UrsaSkipNotices`,
   `createdAt` an `ResolvedUrsaScheduler`/`ResolvedUrsaEvent`/`UrsaHookDef`,
   Setting-Form `ursa-quota`, Deny-Liste `ursa.quota.*`. **Abweichung vom Plan:** die
   Entscheidung fällt nicht in den Loadern, sondern dort, wo die Config **benutzt**
   wird (Hook-Dispatcher, Scheduler-Tick, Event-Endpoint), mit 30 s Cache. Das deckt
   auch ein nachträglich geändertes Limit ab, ohne dass die Loader Setting-Änderungen
   kennen müssten. Spec: `trigger-actions.md` §10.
4. ~~Schicht 2 an `scheduler_set`/`hook_set`/`event_set`/REST.~~ **Gebaut (2026-11-19):**
   `UrsaQuotaService.requireRoom` + `UrsaQuotaExceededException` (Werkzeug-Fehler bzw.
   `409` über `UrsaQuotaExceptionAdvice`), dazu `overQuota` in den Listen-DTOs
   (`SchedulerSummary`, `UrsaHookSummary`, `EventSummary`), in `scheduler_list`/
   `hook_list`/`event_list` und als Hinweis in den Insights-Tabs.
   **E2E:** `qa/ai-test` `UrsaTriggerQuotaE2ETest` (`it`-Lane, kein LLM) — Hooks, Events
   und Scheduler im echten Brain gegen echtes Mongo; 3/3 grün.
5. ~~Spec~~ **Erledigt:** `trigger-actions.md` §10 (gemeinsam), Verweise in `scheduler.md`,
   `events.md`, `ursahooks.md` (§7.1 ersetzt).
6. ~~Tests~~ **Erledigt:** Unit-Tests für Limiter, Hook-Limit, Quota-Auswahl,
   `requireRoom`, Dispatcher, Event-Endpoint, Scheduler-Kandidaten; E2E siehe 4.

## 8. Noch offen

- **Inbox-Item** an `createdBy` bei übersprungenen Hook-Läufen (der Feed-Eintrag
  steht, ein Inbox-Item nicht).
- **Metrik-Zähler** pro Hook (`rate_limited`); Events haben ihn, Hooks noch nicht.
- **Dokument-Editor / Kit-Apply** werden bewusst nicht abgelehnt (nur Schicht 1).
  Der Editor zeigt `overQuota` nicht — nur die Insights-Tabs.
- **Trillian/Service-Accounts** sind nicht ausgenommen.
- **Auto-Disable** bei Fehler-Quorum und **Tenant-Deckel** über alle Projekte.
