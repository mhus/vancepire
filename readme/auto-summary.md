# vance-brain — Document Auto-Summary

> Pod-lokaler Scheduler, der dirty markierte Text-Dokumente in
> regelmäßigem Abstand durch die [Jeltz-Engine](../specification/public/jeltz-engine.md)
> schickt und die Antwort als `summary` + `tags` zurück ans Dokument
> schreibt. Konzept und Architektur: [`planning/archive/auto-summary.md`](../planning/archive/auto-summary.md).

## Was passiert

1. Beim Anlegen eines Dokuments setzt `DocumentService.create` das Flag
   `autoSummary = true`, wenn der Mime-Type `text/markdown` oder
   `text/plain` ist (charset-Suffixe werden toleriert). Alle anderen Typen
   (PDF, JSON, Bilder, Code …) starten mit `autoSummary = false`.
2. Beim Update über `DocumentService.update` mit geändertem
   `inlineText` markiert der Service `summaryDirty = true`. Title-/
   Tags-/Path-only-Updates bleiben unmarkiert — die Zusammenfassung
   hängt am Inhalt, nicht an der Metadaten.
3. `DocumentSummaryScheduler` (Spring `@Scheduled`) tickt alle 5 Minuten
   auf jedem Brain-Pod:
   - lädt alle Projekte mit `Project.podIp == eigenerPod`,
   - prüft per Setting-Cascade, ob `autoSummary.enabled` aktiv ist
     (Default `true`),
   - klemmt sich per atomarem `findAndModify` bis zu zehn Dokumente, die
     `summaryDirty=true ∧ autoSummary=true ∧ claimedBy=null` erfüllen,
   - übergibt pro Dokument an den `DocumentSummaryDriver`.
4. Der Driver löst pro Doc das Recipe `jeltz` auf, spawnt einen
   ThinkProcess in der projekt-lokalen System-Session
   `_system_summary` (lazy create), startet die Engine synchron, liest
   die letzte Assistant-Nachricht, parsed den Jeltz-Wrapper
   (`{ success, attempts, data: { summary, tags } }`) und schreibt das
   Ergebnis via `DocumentService.writeSummary` zurück (`summary`,
   `tags`, `summarizedAt`, `summaryDirty = false`, Claim-Felder
   entfernt).
5. Bei Fehler im Driver wird der Claim freigegeben, `summaryDirty`
   bleibt `true` — der nächste Tick retried. Stale Claims (Pod-Crash)
   räumt der nächste Tick nach Ablauf der Claim-TTL auf.

## Konfiguration

### Pro Tenant / Projekt — Setting-Cascade

| Setting | Default | Effekt |
|---|---|---|
| `autoSummary.enabled` | `true` | Ausschalten pro Projekt (oder tenantweit über das `_tenant`-Projekt). Setze auf `false`, um das Feature abzuschalten. |

Die Cascade ist `think-process → project → _tenant` (siehe
[`specification/public/settings-system.md`](../specification/public/settings-system.md)).

### Pro Dokument

`DocumentDocument.autoSummary` ist ein Bool-Feld. Wer ein einzelnes
Dokument vom Auto-Run ausnehmen will, setzt es auf `false` (z.B. einen
generierten Index oder eine sensible Note). Wer den Default umgekehrt
auf ein PDF anwenden will, setzt es manuell auf `true` — der Driver
liest dann den Storage-Inhalt als UTF-8. Bilder/Binärdaten würden so
allerdings als Mojibake im Prompt landen; in v1 ist der MIME-Filter beim
Anlegen die einzige Schranke.

### Pod-weite Defaults — `application.yml`

```yaml
vance:
  autoSummary:
    intervalMs: 300000          # Tick-Frequenz (5 min)
    initialDelayMs: 60000       # Wartezeit nach Pod-Start vor dem ersten Tick
    batchSize: 10               # max. Dokumente pro Projekt pro Tick
    claimTtlMinutes: 10         # Stale-Claim-Recovery-Fenster
    maxContentBytes: 200000     # Prompt-Content-Cap (Head + Tail Truncation)
```

Diese Werte sind Pod-/Deployment-Parameter und laufen **nicht** über die
Setting-Cascade — Tenants/Projects können sie nicht überschreiben.

## Felder auf `DocumentDocument`

| Feld | Typ | Geschrieben von | Zweck |
|---|---|---|---|
| `autoSummary` | `boolean` | `create()` (mime-basiert), User/Tool | Opt-in pro Doc. |
| `summaryDirty` | `boolean` | `update()` bei Content-Change, `writeSummary()` clear | Marker für den Scheduler. |
| `summary` | `String?` | `writeSummary()` | LLM-generierte Zusammenfassung. |
| `summarizedAt` | `Instant?` | `writeSummary()` | Audit-Timestamp. |
| `claimedBy` | `String?` | `claimForSummary()` set, `writeSummary()`/`releaseClaim()` unset | Pod-Adresse des aktuellen Claims. |
| `claimedAt` | `Instant?` | `claimForSummary()` set, `writeSummary()`/`releaseClaim()` unset | Stale-Recovery-Anker. |

Compound-Index `tenant_project_summary_claim_idx` deckt die
Claim-Query ab.

## Operations

### Status prüfen

```javascript
db.documents.aggregate([
  { $group: {
      _id: { tenant: "$tenantId", project: "$projectId" },
      dirty: { $sum: { $cond: ["$summaryDirty", 1, 0] } },
      claimed: { $sum: { $cond: [{ $ne: ["$claimedBy", null] }, 1, 0] } },
      summarized: { $sum: { $cond: [{ $ne: ["$summary", null] }, 1, 0] } }
    }}
])
```

### Backlog manuell forcieren

`summaryDirty=true` per Mongo-Update auf einem Dokument setzen — der
nächste Tick zieht es. Pre-existierende Dokumente (vor Feature-Rollout)
sind alle `summaryDirty=false` und werden ignoriert, bis sie das nächste
Mal editiert werden oder bewusst markiert.

### Notfall — alles aus

`settingService.setBooleanValue(tenantId, "project", "_tenant",
"autoSummary.enabled", false)` schaltet das Feature tenantweit ab. Der
Scheduler tickt weiter, sieht aber bei jedem Projekt das `false` und
überspringt. Wieder einschalten = Setting löschen oder auf `true` setzen.

## Bezug

- [`planning/archive/auto-summary.md`](../planning/archive/auto-summary.md) — Architektur, offene Punkte.
- [`specification/public/jeltz-engine.md`](../specification/public/jeltz-engine.md) — strukturierte Single-Shot-Engine, wird hier ohne Recipe-Wrapper direkt benutzt.
- [`specification/public/settings-system.md`](../specification/public/settings-system.md) — Cascade-Lookup, Setter.
