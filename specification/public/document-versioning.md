# Vancetope — Document Versioning

> Jedes überschriebene Dokument hinterlässt eine archivierte Version. Versionen leben in einer eigenen Mongo-Collection, sind durch eine stabile `lineageId` an das aktive Dokument geknüpft, lassen sich einsehen, wiederherstellen oder einzeln löschen. Das Feature ist per Setting-Cascade pro Projekt deaktivierbar.
>
> Siehe auch: [project-lifecycle](project-lifecycle.md) | [rag](rag.md) | [settings-system](settings-system.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Vancetope ist ein Think-Tool — User schreiben, refactoren und löschen Notizen, Tabellen, Mindmaps und kleine Code-Snippets häufig. Ohne Versionierung kostet jeder Überschreiber den alten Inhalt unwiderruflich. Document Versioning ist das Sicherheitsnetz: nach jedem nennenswerten Edit liegt die vorherige Fassung als eigenständige, jederzeit wiederherstellbare Archive-Version vor.

Bewusst ausgeklammert (v1):

- **kein Diff-Viewer** — nur Read-only Preview pro Version, Vergleich macht der Browser, wenn der User die Tabs nebeneinander öffnet.
- **kein automatisches Ausdünnen** — Versionen bleiben, bis sie manuell gelöscht werden oder das aktive Dokument gelöscht wird. Retention-Policies sind explizit später.
- **keine Versionierung für trash/`_vance/trash/`** — Soft-Delete und Versionierung sind orthogonal, eine zweite Schutzschicht für gelöschte Dokumente ist nicht nötig.
- **keine versionierte Restore-Historie** — der Restore selbst archiviert die vorherige Live-Fassung (siehe §4), aber Vancetope trackt nicht „wer hat wann auf welche Version restored". Das Wer-/Wann lebt im `createdBy`-Feld der entstandenen Archive-Einträge.

## 2. Datenmodell

### 2.1 Lineage-ID am aktiven Dokument

`DocumentDocument` bekommt drei neue Felder:

| Feld | Typ | Beschreibung |
|------|------|-------------|
| `lineageId` | `String` (UUID, indexed) | Beim Create einmal vergeben, danach unveränderlich. Wird beim Rename, beim Inline⇄Storage-Wechsel und beim Restore mitgeschleppt. Verbindet das aktive Dokument mit allen Archive-Einträgen seiner Geschichte. |
| `lastArchivedAt` | `@Nullable Instant` | Wall-Clock des letzten Archive-Eintrags für dieses Dokument. `null` bis der erste Archive-Schritt gelaufen ist. Entscheidet zusammen mit dem Min-Interval-Setting, ob der nächste Save eine neue Archive-Version erzeugt. |
| `version` (`@Version`) | `@Nullable Long` | Spring Data Optimistic Lock. Wirft `OptimisticLockingFailureException` bei parallelen Schreibern, damit Archive-then-Overwrite nicht durch eine parallele Save-Race kollidiert. |

### 2.2 Archive-Collection

Eigene Collection `document_archives`. Bewusst getrennt von `documents`, weil:

- Aktive Lookups (`tenantId + projectId + path` unique) bleiben performant — kein Filter auf einen Status nötig.
- Andere Query-Patterns: aktiv → nach `path`, archiv → nach `lineageId + archivedAt`.
- Lifecycle-Trennung — Archive können nie versehentlich über die Live-API zurückkommen.

```java
@Document(collection = "document_archives")
class DocumentArchiveDocument {
    @Id String id;
    String lineageId;            // shared with live + all siblings
    String originalDocumentId;   // live doc id at time of archive
    String tenantId;
    String projectId;
    String path;
    String name;
    @Nullable String title;
    List<String> tags;
    @Nullable String mimeType;
    long size;
    @Nullable String storageId;  // moved from live (no blob copy)
    @Nullable String inlineText; // snapshot for inline docs
    @Nullable String kind;
    Map<String, String> headers;
    @Nullable String createdBy;  // original creator (not the archiver)
    Instant archivedAt;          // = version label
}
```

Indizes:

- `(tenantId, projectId, lineageId, archivedAt desc)` — Hauptzugriff: Versionsliste pro Dokument.
- `(lineageId)` — Fall-Backs (z.B. Lineage-wide Delete).

`archivedAt` (Millisekunden-Auflösung) reicht als menschenlesbares Versions-Label. Eindeutigkeit garantiert Mongo's `_id` (ObjectId).

## 3. Storage-Lifecycle

Storage-Blob-Ownership ist **strikt exklusiv** — kein Reference-Counting, kein Sharing zwischen Live und Archive. Dadurch lassen sich Blobs ohne Komplikation löschen, sobald ihr besitzendes Document oder Archive verschwindet.

### 3.1 Archive-on-Write (Pointer-Move, kein Copy)

Beim Überschreiben in `DocumentService.update`:

1. Live-Dokument lesen (`findById`).
2. Wenn Content sich tatsächlich ändert UND die Cascade-Setting `documents.archive.enabled` aktiv ist UND `lastArchivedAt` (bzw. `createdAt`, falls noch kein Archive existiert) älter als das Min-Interval ist: `DocumentArchiveService.archiveCurrent(live)`.
3. `archiveCurrent` baut den Archive-Eintrag und **bewegt** `live.storageId` (Pointer-Kopie auf das neue Archive-Document, danach `null` am Live). Inline-Text wird als String mit kopiert (klein, billig).
4. Live-Update schreibt den **neuen** Blob (oder neuen Inline-Text) — der alte Blob lebt jetzt unter dem Archive-Eintrag weiter, der bestehende "delete old storage blob"-Branch im Update-Pfad muss in diesem Fall übersprungen werden.

Konsequenz: das Archivieren selbst kostet nur eine Mongo-Insert und ein Pointer-Update — keinen Blob-Read/Write, keine zweite GridFS-Datei.

### 3.2a Restore als Kopie (neue Datei)

Neben dem Overwrite-Restore (§3.2) kann eine Version in ein **neues** Dokument neben dem Live-Dokument wiederhergestellt werden (`DocumentService.restoreArchiveToNewDocument`) — das Live-Dokument bleibt vollständig unberührt. Der Content wird über den regulären `create`-Pfad geschrieben (frische `lineageId`, Uniqueness-Check, Header-Parse, Event). Ohne expliziten `newPath` wird der Name aus dem Live-Pfad abgeleitet: `foo.yaml` → `foo-version-<N>-<datum>.yaml`, mit `N` = 1-basierte chronologische Position der Version und `datum` = deren `archivedAt` (UTC, `yyyyMMdd-HHmmss`). Das Datum verhindert, dass der generierte Name je eine echte User-Datei überschreibt; ein Restkonflikt (dieselbe Version zweimal in derselben Sekunde) bekommt einen Zähler-Suffix. Autorisierung: `READ` auf die Quelle, `CREATE` auf das Ziel (im `create`-Pfad).

### 3.2 Restore (Copy)

Asymmetrisch zum Archivieren — beim Restore wird kein Pointer geteilt:

1. `DocumentArchiveService.restore(archive)` liefert ein `RestorePayload`.
2. Bei einem Inline-Archive trägt das Payload den Snapshot-Text.
3. Bei einem Storage-Archive ruft `restore` `StorageService.duplicate(archive.storageId, archive.tenantId)` — neuer Blob entsteht, der Archive-Blob bleibt unangetastet.
4. `DocumentService.restoreArchive(liveDocId, archiveId)` ruft **zuerst** `archiveCurrent(live)` (so wird die aktuelle Fassung als Version festgehalten, der Restore ist als undo-fähiges Ereignis sichtbar), dann das Payload auf den Live-Datensatz angewandt.

Restore ist also: "alte Version übernehmen, aktuelle Fassung als neue Version sichern". Niemand verliert versehentlich Arbeit, indem er einen Restore ausführt.

### 3.3 Delete

| Aktion | Effekt auf Live | Effekt auf Archive |
|---|---|---|
| `DocumentService.trash(id)` (Soft-Delete in `_vance/trash/`) | Pfad-Move, Datensatz bleibt. | unverändert — Archive sind an `lineageId` gehängt, nicht an `path`. |
| `DocumentService.delete(id)` (Hard-Delete aus `_vance/trash/`) | Live-Row + Live-Blob gelöscht. | `DocumentArchiveService.deleteAllForLineage(tenantId, projectId, lineageId)` — alle Archive-Rows + jeweils ihre Blobs gelöscht. |
| `DocumentService.deleteArchive(archiveId)` | unverändert. | Ein Archive entfernt: Row + Blob. |

Hard-Delete eines Live-Documents räumt die Versionsgeschichte mit auf — Archive ohne lebendes Pendant wären verwaiste Speicher.

### 3.4 Orphan-Sweep (Cluster-Master, Safety-Net)

Die Normalpfade in §3.1–§3.3 sind so geschnitten, dass kein Blob „verwaisen" sollte — `archiveCurrent` macht Pointer-Move, `restore` dupliziert, `delete` räumt kaskadierend mit. In der Praxis bleiben trotzdem Reste:

- **Crash im Hard-Delete.** `DocumentService.delete` ruft (1) `storageService.delete(liveBlob)`, (2) `repository.delete(doc)`, (3) `archiveService.deleteAllForLineage(...)`. Stirbt der Prozess zwischen Schritt 2 und 3, bleibt die komplette Archive-Reihe hängen — keine Live-Doc-Row mehr, an die sie sich anhängen könnte.
- **Crash beim Doc-Write.** Beim Create/Update schreibt `DocumentService` zuerst den Blob (`storageService.store`) und persistiert die `DocumentDocument`-Row erst danach. Stirbt der Prozess zwischen den beiden Schritten, bleibt der Blob ohne Referenz zurück.

`OrphanStorageSweepTick` ruft stündlich `StorageOrphanCleanupService.sweepOnce(now, gracePeriod, batchSize)` in zwei Phasen:

**Phase 1 — Orphan-Archives.** Für jeden Archive-Eintrag wird geprüft, ob mindestens eine Live-Doc mit derselben `lineageId` existiert. Wenn nicht, wird das Archive (inkl. Blob via `deleteArchive`) gelöscht. **Kein Grace-Period** — ein Archive wird in der Normalwelt nie ohne lebendigen Anchor erzeugt, weil `archiveCurrent` per Pointer-Move arbeitet und der Live-Doc-Row die `lineageId` bis zum Ende des `update`-Aufrufs trägt. Ein Archive ohne Live-Doc ist also definitiv Hard-Delete-Krümel.

**Phase 2 — Orphan-Storage.** Cursor über `storage_data` mit `isFinal: true AND createdAt < now − gracePeriod` (default `PT1H`). Pro Batch ein einziger `$in`-Lookup gegen `documents.storageId` und `document_archives.storageId`; alles im Batch, was weder Doc noch Archive referenziert, wird via `storageService.delete` soft-gelöscht. Der bestehende `StorageCleanupScheduler` macht den finalen Chunk-Wipe nach dem Soft-Delete-Fenster.

**Warum die `gracePeriod` nötig ist.** Wegen des Crash-im-Doc-Write-Falls oben: zwischen `storageService.store()` und `repository.save(doc)` gibt es ein Fenster, in dem der Blob ohne Referenz lebt — würde der Sweep ihn sofort räumen, träfe er auch noch laufende, legitime Schreibvorgänge. `gracePeriod` muss länger sein als der längste erwartete Doc-Write; `PT1H` ist großzügig für reguläre Use-Cases (typische Doc-Writes liegen im Millisekunden-Bereich).

**Warum für Archives keine `gracePeriod` nötig ist.** `archiveCurrent` schreibt **keinen** neuen Blob — es übernimmt den `storageId` vom Live-Doc per Pointer-Move. Während des Archive-Save in Mongo zeigt die Live-Doc-Row weiterhin auf denselben Blob (der Caller updated den Live-Doc-Storage-Id erst, nachdem `archiveCurrent` returned). Zu keinem Zeitpunkt existiert ein Blob, auf den weder Doc noch Archive zeigen, **weil ein Archive einen Blob neu zugewiesen bekäme**.

**Memory + Index.** Cursor-basiert, Batch-Größe per Config (`vance.storage.orphanSweep.batchSize`, default 500). Drei Indexe tragen die Sweep-Queries:

- `documents.storageId` — `@Indexed(sparse=true)` (inline-Docs ohne Storage tragen nicht im Index).
- `document_archives.storageId` — `@Indexed(sparse=true)`.
- `storage_data.final_createdAt_idx` — Compound-Partial `{ isFinal: 1, createdAt: 1 }` mit `partialFilter: { isFinal: true }`. Ein Eintrag pro Blob, nicht pro Chunk.

**Was der Sweep nicht versucht:**

- Race gegen normal-Cleanup: zwischen Schritt 2 und 3 von `DocumentService.delete` würden Archives einer noch-zu-räumenden Lineage als Orphan erscheinen. Der Sweep löscht sie dann selbst — räumt also nur das, was die Standard-Cascade ohnehin gewollt hätte. Mehrfach-Delete derselben Row ist bei `storageService.delete` idempotent (Soft-Delete-Marker), beim Archive selbst läuft die zweite Variante in `findById.isEmpty()` und ist no-op.
- RootDir-Dateien auf dem Runner (`readme/runner.md`) — die liegen ausserhalb von `storage_data`. Eigener Cleanup-Pfad.
- RAG-Chunks (`rag_chunks`) — separate Domäne, eigener Service.

## 4. Trigger-Logik

`DocumentService.update` entscheidet vor jedem inline-Text-Write, ob ein Archive-Eintrag entsteht. Cascade-Order (erste falsche Antwort gewinnt):

1. **Operator-Kill-Switch** `vance.documents.archive.enabled` (`application.yml`, default `true`). `false` ⇒ niemals archivieren.
2. **Cascade-Setting** `documents.archive.enabled` (Project → `_vance` → application-Default `true`). `false` ⇒ niemals archivieren.
3. **Content-Diff**: nur archivieren, wenn `newInlineText != existing.inlineText`. Reine Metadaten-Edits (Title, Tags, Path, MIME-Type, ragEnabled) erzeugen keine Version.
4. **Min-Interval**: `lastArchivedAt` (oder `createdAt` als Fallback bei der ersten Version) plus dem Cascade-Setting `documents.archive.minVersionIntervalSeconds` (Default 600s/10min) muss in der Vergangenheit liegen. Save-Bursts innerhalb dieses Fensters kollabieren auf die zuletzt geschriebene Version — der Nutzer bekommt eine Version pro Edit-Session, nicht pro Tastendruck.

`shouldArchiveOnSave(doc)` (package-private in `DocumentService`) kapselt die Entscheidung — getestet einzeln.

**Restore** ignoriert die Trigger-Logik bewusst und archiviert immer. Sonst würde ein Restore direkt nach einem Save den aktuellen Stand verlieren.

**Manuelle Version ("Neue Version erstellen")** — `DocumentService.createVersionNow(docId, actor)` schreibt auf explizite User-Aktion hin einen Snapshot. Es **umgeht das Min-Interval** (Punkt 4) — der Cooldown existiert nur, um Autosave-Bursts zu bündeln, ein bewusster Klick ist keiner. Es **behält aber den Content-Diff** gegen die *jüngste Archive-Version* (`DocumentArchiveService.findLatestForLineage`): ist der aktuelle Inhalt byte-identisch zur letzten Version, entsteht **keine** neue Version (`Reason.UNCHANGED`). So verhindert wiederholtes Klicken Duplikate. Die On/Off-Kaskade (Punkte 1+2) gilt weiter (`Reason.DISABLED`, wenn Archivierung aus ist). Snapshot läuft über `DocumentArchiveService.archiveSnapshot` — Blob-**Duplicate** statt Pointer-Move, weil kein neuer Content folgt und das Live-Dokument seinen Blob behalten muss (symmetrisch zum Restore-Duplicate).

**Concurrency**: das `@Version`-Feld am Live-Dokument schützt vor Archive-then-Overwrite-Races. Verliert ein paralleler Schreiber, läuft die UI in ihren Standard-Retry / Error-Pfad.

## 5. REST-API

Alle Endpunkte unter `/brain/{tenant}/documents/{id}/archives*`, JWT-authorisiert, Resource-Permissions wie auf dem Live-Dokument:

| Methode | Pfad | Permission | Beschreibung |
|---------|------|-----------|--------------|
| `POST` | `/archives` | `WRITE` | Manueller Snapshot ("Neue Version erstellen"). Umgeht das Min-Interval, behält den Content-Diff. Antwort: `DocumentArchiveCreateResponse{created, reason, archive?}` — `reason ∈ CREATED/UNCHANGED/DISABLED`. |
| `GET` | `/archives` | `READ` | Liste aller Archive-Versionen (newest first) + Count. Lightweight — `DocumentArchiveSummary` ohne `inlineText`. |
| `GET` | `/archives/{archiveId}` | `READ` | Vollständiger `DocumentArchiveDto` inkl. Snapshot-`inlineText` bei inline-Versionen. |
| `GET` | `/archives/{archiveId}/content` | `READ` | Stream-Body — gleicher Vertrag wie `/documents/{id}/content`. Für Storage-backed Previews / Download. |
| `POST` | `/archives/{archiveId}/restore` | `WRITE` | Archiviert die aktuelle Live-Fassung, schreibt den Archive-Inhalt aufs Live. Antwort: aktualisierter `DocumentDto`. |
| `POST` | `/archives/{archiveId}/restore-copy` | `READ` (Quelle) + `CREATE` (Ziel) | Restore in eine **neue** Datei neben dem Live-Dokument — Live bleibt unangetastet. Optionaler `?path=`; ohne den wird `foo-version-<N>-<datum>.<ext>` generiert (kollisionsfrei). Antwort: `DocumentDto` des neuen Dokuments. |
| `DELETE` | `/archives/{archiveId}` | `DELETE` | Entfernt eine Version permanent (Row + Blob). Live bleibt unangetastet. |

Lineage-Sicherheit: jeder Endpunkt validiert, dass `archive.lineageId == document.lineageId && archive.tenantId == document.tenantId`. Mismatch ⇒ 404 (nicht 403/400 — kein Leak über die Existenz fremder Lineages).

DTO-Inventar (`vance-api`):

- `DocumentArchiveSummary` (`@GenerateTypeScript`) — Listen-Eintrag.
- `DocumentArchiveDto` (`@GenerateTypeScript`) — Detailansicht.
- `DocumentArchiveListResponse` (`@GenerateTypeScript`) — Wrapper mit `totalCount`.
- `DocumentArchiveCreateResponse` (`@GenerateTypeScript`) — Ergebnis des manuellen Snapshots (`created`/`reason`/`archive?`).

TypeScript-Typen entstehen automatisch via `generate-java-to-ts-maven-plugin`; der `index.ts` von `@vance/generated` reexportiert sie händisch (siehe CLAUDE.md → DTO-Generierung).

## 6. Settings

| Key | Typ | Scope-Cascade | Default | Wirkung |
|-----|-----|---------------|---------|--------|
| `documents.archive.enabled` | `BOOLEAN` | Project → `_vance` → `application.yml` (`vance.documents.archive.enabled`) | `true` | `false` schaltet Archivierung für das Projekt komplett ab. Bestehende Archive bleiben erhalten — sie sind nur weiterhin lesbar, neue entstehen nicht. |
| `documents.archive.minVersionIntervalSeconds` | `LONG`/`STRING` | Project → `_vance` → `application.yml` (`vance.documents.archive.min-version-interval-seconds`) | `600` (10 min) | Mindestabstand zwischen zwei Archive-Einträgen pro Dokument. |

Operator-Override (höchste Priorität): `vance.documents.archive.enabled` in `application.yml` — `false` deaktiviert das Feature für die gesamte Brain-Instanz, unabhängig von Project-/Tenant-Settings.

Setting-Lesungen laufen über die existierende `SettingService`-Cascade (`getBooleanValueCascade`, `getStringValueCascade`), keine neuen Resolver.

## 7. Web-UI

Im Document-Editor (`vance-face`) erscheint **unterhalb des Auto-Summary-Panels** ein neuer Block "Versions":

- **Header** zeigt den Count immer; klickbar zum Aus-/Einklappen.
- **Button "Neue Version erstellen"** oben im ausgeklappten Panel: löst den manuellen Snapshot (`POST /archives`) aus. Bei Erfolg wird die Liste neu geladen; bei `UNCHANGED`/`DISABLED` erscheint eine kurze Inline-Meldung statt eines neuen Listeneintrags.
- **Expanded-Liste**: scrollbar, jede Zeile = ein Archive-Eintrag mit `archivedAt`-Datum (lokale Zeitzone), Pfad, Größe und `[Restore]` / `[Delete]`-Buttons.
- **Klick auf eine Zeile**: öffnet ein Preview-Modal mit Read-only-Anzeige des `inlineText`. Speichern dort gibt es nicht.
- **Restore-Bestätigung** im eigenen Modal: erklärt explizit, dass der aktuelle Inhalt automatisch als neue Version gesichert wird (keine Datenverluste durch versehentlichen Restore).
- **"In neue Datei"** pro Zeile: Restore als Kopie (§3.2a). Bestätigungs-Modal erklärt, dass ein neues Dokument mit auto-generiertem Namen daneben entsteht und nichts überschrieben wird. Nach Erfolg lädt der Cortex die Datei-Liste neu und öffnet die neue Datei in einem Tab (`@created` → `store.loadList` + `store.openFile`).
- **Delete-Bestätigung** ebenfalls im Modal, mit Hinweis darauf, dass nur diese Version entfernt wird und das Live-Dokument unberührt bleibt.

Komponente: `DocumentArchives.vue` — verwendet die Vancetope-Primitives (`VModal`, `VButton`, `VAlert`), keine direkten DaisyUI-Klassen außerhalb von `src/components/`. Composable: `useDocumentArchives.ts` kapselt die sechs REST-Aufrufe (list/get/content/restore/delete/create) + lokalen Listen-/Preview-State.

Nach erfolgreichem Restore swapt `DocumentArchives` über das `restored`-Event in `DocumentApp.vue` die Selection aus, sodass das geöffnete Dokument sofort den wiederhergestellten Inhalt zeigt — kein zweiter Roundtrip nötig.

i18n-Strings unter `documents.archives.*` in `en.ts` + `de.ts`.

## 8. Service-Schnitt

```
DocumentService              Live-Document-Lifecycle, Trigger-Entscheidung
   │
   ├─ archiveCurrent ────►   DocumentArchiveService.archiveCurrent
   ├─ delete         ────►   DocumentArchiveService.deleteAllForLineage
   ├─ listArchives   ────►   DocumentArchiveService.listForLineage
   ├─ countArchives  ────►   DocumentArchiveService.countForLineage
   ├─ findArchive    ────►   DocumentArchiveService.findById
   ├─ deleteArchive  ────►   DocumentArchiveService.deleteArchive
   └─ restoreArchive ──┬─►   DocumentArchiveService.archiveCurrent (live)
                       └─►   DocumentArchiveService.restore (payload)

DocumentArchiveService       Datenhoheit über document_archives
                             Blob-Move on archive, Blob-Copy on restore
                             Blob-Delete on row delete
```

Datenhoheit-Regel (aus CLAUDE.md): kein anderer Service greift direkt auf `document_archives`. `DocumentArchiveRepository` ist package-private; `DocumentService` ist der einzige Caller.

## 9. Was-NICHT-im-Scope (v1)

- **Diff-Viewer** zwischen zwei Versionen.
- **Ausdünnung / Retention** (verdichtetes Behalten älterer Versionen, z.B. eine pro Stunde / Tag / Woche).
- **Quotas** — kein Limit auf Anzahl oder Gesamt-Bytes pro Document oder Projekt.
- **Cross-Tenant-Restore** — alle Operationen sind strikt scoped (Tenant, Projekt, Lineage).
- **Archives in RAG / Auto-Summary** — nur die Live-Fassung wird indexiert; Versions-Inhalte fließen nie in den Vector-Store oder die Summary.
- **CLI-Surface** — die Foot-CLI hat keine eigenen Archive-Kommandos; die Web-UI ist v1-Frontend.
- **Audit / Activity-Feed** — kein eigenes Event-Log; das normale `event_log` bekommt keine Versionierungs-Events. Bei Bedarf wird das in `events.md` ergänzt.

## 10. Migration

Neu eingeführte Felder am `DocumentDocument`:

- `lineageId` — bei vorhandenen Dokumenten ist das Feld nach dem Mongo-Default leer (`""`). Beim ersten Lesen muss `DocumentService` keine Migration durchführen; **aber**: ein leerer `lineageId` blockiert das Archivieren (`archiveCurrent` wirft sonst). Daher legt der nächste Save für jedes Dokument einen frischen `UUID` an (siehe Punkt unten). Alternative wäre ein Boot-Time-Migrator; in v1 reicht der lazy Path.
- `lastArchivedAt` — `null` startet OK.
- `version` — Spring Data startet mit `null`; der erste `save()` schreibt `1`.

**Lazy Backfill** für Dokumente, die vor diesem Feature angelegt wurden: `DocumentService.update` füllt einen leeren `lineageId` beim ersten Save mit einer frischen UUID auf. Es gibt keinen separaten Migrator — die Versionsgeschichte beginnt mit dem ersten Edit nach Roll-Out.

**Hinweis für Tests / Bootstrap**: Wenn Code direkt mit `DocumentDocument`-Buildern arbeitet, muss er einen `lineageId` setzen — sonst greift die Schutz-Check in `archiveCurrent`. `DocumentService.create` macht das automatisch (`UUID.randomUUID()`); der Update-Pfad ergänzt es lazy.

## 11. LLM-Tools

Drei Tools geben dem Agenten Zugriff auf die Versionsgeschichte — dünne Adapter über `DocumentService`, Autorisierung an der Auflösungsquelle (`KindToolSupport.loadDocumentForWrite`/`loadDocument`) **und** am `DocumentService`-Chokepoint (F1, doppelt). Doc-Selektor `path` **oder** `id` (wie `doc_read`). Namespace bewusst `doc_version_*`, um nicht mit dem bestehenden `doc_restore` (Trash-Restore, andere Domäne) zu kollidieren.

| Tool | Permission | Backing | Beschreibung |
|------|-----------|---------|--------------|
| `doc_version_snapshot` | `WRITE` | `createVersionNow` | Manueller Snapshot. Umgeht den Cooldown, behält den Content-Diff. Rückgabe `created`/`reason` (`CREATED`/`UNCHANGED`/`DISABLED`) + bei Erfolg `archiveId`/`archivedAtMs`. `UNCHANGED` ist **kein** Fehler. |
| `doc_version_list` | `READ` | `listArchives` | Versionen newest-first: `archiveId`, `archivedAtMs`, `size`, `path`. Liefert dem Modell die `archiveId` für den Restore. |
| `doc_version_restore` | `WRITE` (overwrite) / `READ`+`CREATE` (copy) | `restoreArchive` / `restoreArchiveToNewDocument` | Schreibt eine gewählte Version (per `archiveId`) auf das Live-Dokument zurück (vorher archiviert, undo-fähig). Mit `newFile:true` oder `newPath` stattdessen Restore in eine **neue** Datei daneben (§3.2a). Lineage-Mismatch → Fehler. |

Klassen unter `vance-brain/tools/kinds/` (`DocVersionSnapshotTool`/`DocVersionListTool`/`DocVersionRestoreTool`), `@Component` → Auto-Discovery. Labels `doc-management`/`eddie`/`document` + `read`/`write`. Manual `_vance/manuals/document-versions.md` (via `how_do_i` discoverbar, ohne Prompt-Hook). **Abgrenzung:** `doc_version_restore` revertiert Content eines lebenden Dokuments; ein *gelöschtes* Dokument holt weiterhin `doc_restore` aus `_vance/trash/` zurück.
