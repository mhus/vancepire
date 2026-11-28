# Vancetope — Document Lock

> Weiche, freiwillige Edit-Schutz-Mechanik pro Dokument. Jedes Dokument trägt ein `lockedFor: Set<WriterRole>` mit den geblockten Writer-Klassen (`AI`, `USER`, `KIT`); ein Write-Versuch durch eine geblockte Klasse wird vom `DocumentService` abgewiesen. Der Lock ist orthogonal zum echten Rechte-System — er fängt Unfälle ab, nicht böswillige Zugriffe. Jeder Beteiligte kann ihn jederzeit lösen.
>
> Siehe auch: [document-versioning](document-versioning.md) | [documents-channel](documents-channel.md) | [kits](kits.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Vancetope-Dokumente werden von vielen Akteuren geschrieben: Mensch im Cortex / Foot, LLM via Document-Tools, Skripte via `vance.documents.write`, Engines, Kit-Apply beim Import. Das **Rechtesystem** (Tenant/Projekt-Membership, Role) bleibt davon unberührt — es regelt **wer überhaupt** auf ein Document zugreifen darf. Hier geht es um die orthogonale Frage: **soll ein bestimmtes Document versehentliche Schreibzugriffe abfangen, obwohl der Schreiber prinzipiell darf?**

Typische Auslöser:

- **Kit-Import:** Skills, Manuals, Recipe-Files aus einem Kit sollen vom LLM nicht überschrieben werden, wenn dieses während der Session "kreativ" wird.
- **User-Fork:** User hat ein Kit-Default stark angepasst und will gegen zukünftige Kit-Updates schützen — aber selbst weiter dran arbeiten.
- **Operator-Freeze:** Audit-/Vertrags-Document soll vom Menschen nicht versehentlich geändert werden; Kit-Apply darf es aber refreshen, wenn die Vorlage upstreamed wurde.
- **Vollfrost:** Notiz als "fertig" markiert — niemand fasst sie ohne expliziten Unlock an.

**Soft Lock:** Jeder Beteiligte (Mensch über UI, LLM über eigenes Tool, Kit-Operator über CLI-Flag) kann die Sperre lösen, wenn er die bewusste Entscheidung trifft. Es gibt keine Master-Override-Hierarchie, keine kryptografische Verriegelung. Das ist Absicht — Vancetope-Daten sollen jederzeit reparierbar bleiben.

## 2. Datenmodell

### 2.1 WriterRole-Enum

Drei Writer-Klassen, in `vance-api`:

```java
public enum WriterRole {
    AI,     // LLM/Tools, Engine-Spawns, Skript-API
    USER,   // manueller User-Write (Cortex Save, Foot, REST PUT /content)
    KIT     // KitApplyService beim Install/Update
}
```

Die Rollen sind **unabhängig wählbar** — keine Auto-Add-Logik, keine "wenn X dann auch Y"-Magie. Der User markiert was er sperren will, der Server speichert exakt das. Häufige sinnvolle Kombinationen:

| `lockedFor`        | Bedeutung                                            |
|--------------------|------------------------------------------------------|
| `{}`               | kein Lock (Default)                                  |
| `{AI}`             | AI-Schutz: Kit-Default, das LLM nicht anfassen soll  |
| `{AI, USER}`       | Operator-Freeze: nur Kit-Apply refresht noch         |
| `{AI, KIT}`        | User-Fork: User editiert, Kit/AI bleiben weg         |
| `{AI, USER, KIT}`  | Vollfrost: niemand schreibt mehr                     |

Andere Kombinationen (`{USER}`, `{KIT}`, `{USER, KIT}` ohne AI) sind ebenfalls zulässig — auch wenn semantisch ungewöhnlich.

### 2.2 Persistenz — Live-State vs. Initial-Hint

**Live, autoritativ** auf `DocumentDocument` (`vance-shared`):

```java
@Builder.Default
private Set<WriterRole> lockedFor = EnumSet.noneOf(WriterRole.class);
```

Das Feld ist Live-State im Mongo-Record, **nicht** Teil des Datei-Inhalts. Jede User-/LLM-Aktion ändert nur diesen Wert. Migration: fehlend ⇒ leeres Set, keine Backfill-Aktion nötig.

**Initial-Hint** im `$meta`-Header der Datei (optional, nur Markdown):

```yaml
---
$meta:
  lockedForInitial: [AI, KIT]
---
# Skill: Threat Modeling
…
```

Verhalten:

- Bei Document-Create wird `DocumentDocument.lockedFor` einmalig aus `$meta.lockedForInitial` geseedet (via `DocumentService.parseLockedForInitial`).
- Bei späteren Writes wird das Feld **gelesen aber ignoriert** — User-Toggles wandern nicht in den Datei-Inhalt zurück.
- Unterschiedliche Feldnamen (`lockedFor` vs. `lockedForInitial`) machen bei einem Diff sofort sichtbar: das eine ist Seed, das andere Live-State.
- YAML- und JSON-`$meta`-Strategien droppen Listen-Werte beim Parsen — Header-Inhalt landet als `Map<String,String>`. Für diese Formate seedet `$meta.lockedForInitial` daher **nicht**; Kit-Manifest-Override (`documents: [{path, lockedForInitial}]`) ist der Fallback.

### 2.3 API-Surface

`DocumentDto` (in `vance-api`) führt das Feld als sortiertes Array:

```typescript
interface DocumentDto {
  …
  lockedFor: WriterRole[];
}
```

TS-Generierung produziert `WriterRole` als echtes Enum (`WriterRole.AI` etc.); Sets serialisieren stabil über `EnumSet`-Iterationsreihenfolge.

## 3. Enforcement

### 3.1 WriterIdentity → WriterRole Mapping

Der `DocumentService` mappt eine inbound `WriterIdentity` (mit `editorId` / `userId` / `displayName`) auf die `WriterRole` des Schreibers:

| `WriterIdentity.editorId` | → Rolle |
|---------------------------|---------|
| `_kit` (sentinel `EDITOR_ID_KIT`) | `KIT` |
| `_tool` (sentinel `EDITOR_ID_TOOL`), null | `AI` |
| jede andere ID (echte Client-UUID) | `USER` |

`DocumentService.KIT_IDENTITY` und `TOOL_IDENTITY` sind die fertigen Sentinel-Records. `KitApplyService` ruft alle Document-Writes mit `KIT_IDENTITY` auf; LLM-Tools nutzen `TOOL_IDENTITY`; REST-Controller bauen die Identity aus JWT + `X-Editor-Id`-Header — siehe `documents-channel.md` §Writer-Identity.

### 3.2 Check-Matrix

`DocumentService.requireWriteAllowed(doc, identity)` ist der zentrale Gate, aufgerufen in jeder mutierenden Methode (`replaceContent`, `update`, `delete`, `trash`):

```
lockedFor enthält →    AI                | USER              | KIT
─────────────────────┼───────────────────┼───────────────────┼───────────────────
Writer-Rolle: AI    | DocumentLocked    | OK                | OK
Writer-Rolle: USER  | OK                | DocumentLocked    | OK
Writer-Rolle: KIT   | OK                | OK                | DocumentLocked
```

Die `DocumentService.DocumentLockedException` (inner class) trägt `blockedRole` + `lockedFor` (defensive Kopie, unmodifiable). Eine User-driven REST-Lock-Änderung läuft **nicht** durch diesen Check — sonst könnte man ein gelocktes Document nie unlocken. `setLockedFor(id, roles)` schreibt nur das `lockedFor`-Feld, keinen Content.

### 3.3 Fehlerverhalten — drei Surfaces

**REST.** `@ExceptionHandler` im `DocumentController` mappt `DocumentLockedException` auf HTTP 409 mit strukturiertem Body:

```json
{
  "error": "document_locked",
  "blockedRole": "USER",
  "lockedFor": ["AI", "USER"],
  "message": "Document is locked against USER writes (lockedFor=[AI, USER])"
}
```

Web-UI fängt das ab und kann eine "Document is locked — unlock first?"-Aktion anbieten.

**LLM-Tools.** Der `ToolDispatcher` hat einen spezifischen Catch für `DocumentLockedException` und übersetzt in eine `ToolException` mit klarem `document_locked:`-Präfix:

```
document_locked: write blocked because the document's lockedFor set
contains USER (full set: [AI,USER]). Ask the user to unlock via the
document properties panel, or call doc_lock_remove if you have
a clear reason.
```

So sieht das Modell ein wiedererkennbares Signal statt eines generischen "Tool failed: …"-Wrappers und kann entscheiden, ob es den User fragt oder selbst entlockt.

**Kit-Apply.** Der `KitInstaller` fängt `DocumentLockedException(KIT)` pro File ab und behandelt es als Skip-with-Log: das einzelne Document bleibt unverändert, andere Files des gleichen Kit-Updates laufen normal durch. Skipped-Pfade landen in `KitOperationResultDto.documentsSkipped` und sind im Op-Report sichtbar.

## 4. Lock-Mutation

### 4.1 REST

```
PATCH /brain/{tenant}/documents/{id}/lock
Body: { "lockedFor": ["AI", "KIT"] }
```

Bewusst eigener Endpoint, **nicht** Teil von `PUT /documents/{id}` — verhindert, dass ein einziger Write-Call versehentlich Content **und** Lock-Status gleichzeitig ändert. Body ist `DocumentLockRequest` (in `vance-api`); `null`/empty `lockedFor` clearen den Lock. Response ist das frische `DocumentDto`.

### 4.2 LLM-Tools

Drei Tools im Document-Tool-Set:

- **`doc_lock_set(documentId, lockedFor)`** — Komplettes Reassignment. Leeres Array clear den Lock.
- **`doc_lock_add(documentId, role)`** — Eine Rolle hinzufügen. No-op wenn schon drin.
- **`doc_lock_remove(documentId, role)`** — Eine Rolle entfernen. No-op wenn nicht drin.

Alle drei Tools schreiben über `DocumentService.setLockedFor(...)`, das selbst nicht vom Lock-Check geblockt wird (sonst keine Unlock-Möglichkeit). Es gibt **keine** "reason"-Pflicht beim Entfernen von Rollen — die drei Rollen sind unabhängig und der User wird über die Tool-Description darauf hingewiesen.

### 4.3 Web-UI

`DocumentPropertiesPanel` in Cortex zeigt drei unabhängige Checkboxen (`AI` / `USER` / `KIT`) mit Hover-Tooltips ("Block LLM / tool writes", "Block manual user writes", "Freeze against Kit-Apply updates"). Keine UI-Magic — Boxen sind frei wählbar. Lock-Änderungen werden zusammen mit Title/Tags/MIME/Color über den einzigen "Save properties"-Button persistiert; intern feuert der Save erst den `PATCH /lock` und dann den `PUT /documents/{id}`, falls beides dirty ist.

`VLockBadge` (in `packages/vance-face/src/components/`) rendert in der Tab-Header neben dem Pfad ein 🔒-Icon mit kompakten Role-Initials (z.B. `A·K` für `{AI, KIT}`) plus Tooltip "Locked against: AI, KIT". Leeres `lockedFor` rendert das Badge gar nicht.

**USER-Lock und Code-Editor.** Wenn `USER ∈ lockedFor`, gibt der `DocumentTabShell` den `CodeEditor` in `readOnly`-Modus an die User-Tab — der Edit-View wird weiterhin angezeigt (User kann lesen, Syntax-Highlighting bleibt, Notes sichtbar), aber Tastendrücke fallen auf der CodeMirror-Ebene weg. Save wird durch den 409 aus dem Server zusätzlich abgefangen. Typed-Model-Views (ChecklistView, MindmapView, …) haben aktuell **kein** generelles Lock-Gating — Follow-up.

## 5. Kit-Apply

Mit dem `$meta.lockedForInitial`-Seed aus §2.2 ist die Seed-Seite trivial. Der eigentliche Effekt eines `KIT`-Eintrags im Lock-Set zeigt sich beim Re-Apply:

| Apply-Zustand                                | Verhalten                            |
|----------------------------------------------|--------------------------------------|
| Document existiert nicht                     | Create + Seed aus `$meta.lockedForInitial` |
| Existiert, `KIT ∉ lockedFor`                 | Content wird überschrieben; `lockedFor` bleibt |
| Existiert, `KIT ∈ lockedFor`                 | Write geskippt; Pfad im Op-Report `documentsSkipped` |

Lock-Level **wandert nicht** vom Kit-Update auf existierende Documents — wenn der Kit-Author seine `$meta.lockedForInitial` zwischen zwei Versionen ändert, sehen nur Neu-Installationen den neuen Seed. Force-Reset auf Kit-Defaults erfordert ein expliziter Operator-Befehl (geplant: `wb kit apply --reset-locks --force`; noch nicht implementiert).

**Binär-Dateien** (PDFs, Bilder, …) tragen keinen `$meta`-Header. Optional-Fallback im Kit-Manifest:

```yaml
documents:
  - path: assets/cheatsheet.pdf
    lockedForInitial: [AI]
```

Bewusst gleicher Feldname wie der `$meta`-Key, damit der mentale Mapper stimmt.

## 6. Was der Lock NICHT macht

- **Kein Rechte-Modell.** Tenant-/Projekt-Membership und Action-Permissions bleiben die einzigen Autorisierungs-Quellen. Ein User ohne Write-Permission scheitert weiterhin am Permission-Check, völlig unabhängig vom Lock.
- **Keine kryptografische Verriegelung.** Ein Operator mit Mongo-Zugriff kann das Feld direkt setzen / clearen. Das ist Absicht — die Verriegelung soll Unfälle blocken, nicht ein Disaster-Recovery verhindern.
- **Kein Document-Delete-Schutz auf System-Ebene.** Garbage-Collection (z.B. `_chatbox/...`-Ablauf, Session-Cleanup) läuft heute über `delete(id)` mit `TOOL_IDENTITY` → `AI`-Rolle. Ein User, der unbedingt einen Session-Workspace einfrieren will, kann `USER`-Lock setzen, aber Cleanup würde ihn dann nicht mehr aufräumen können. Wenn der Bedarf real wird: vierte `SYSTEM`-Rolle als Bypass.
- **Keine Vererbung über Verzeichnis-Hierarchien.** Locks sind pro Document. Pattern-basierte Locks (z.B. `_vance/manuals/*` als Gruppe) sind out-of-scope für v1.
- **Kein Audit-Log für Lock-Änderungen.** `document_archives` (siehe `document-versioning.md`) wird Lock-Level später mit-archivieren, wenn der Bedarf entsteht — aktuell gibt es keinen Wer-/Wann-Trace.
- **Kein zeitbasiertes Auto-Unlock.** Locks bleiben bis sie manuell entfernt werden.

## 7. Implementierungs-Referenzen

| Layer | Datei |
|-------|-------|
| Enum | `vance-api/.../api/documents/WriterRole.java` |
| DTOs | `vance-api/.../api/documents/DocumentDto.java`, `DocumentLockRequest.java` |
| Document-Feld | `vance-shared/.../document/DocumentDocument.java` (`lockedFor`) |
| Service-Gate | `vance-shared/.../document/DocumentService.java` — `requireWriteAllowed`, `setLockedFor`, `writerRoleOf`, `normalizeLockedFor`, `parseLockedForInitial`, `DocumentLockedException`, `KIT_IDENTITY` |
| REST | `vance-brain/.../brain/documents/DocumentController.java` — `updateLock`, `handleDocumentLocked` |
| LLM-Tools | `vance-brain/.../brain/tools/document/DocLock{Set,Add,Remove}Tool.java` |
| Tool-Dispatcher | `vance-brain/.../brain/tools/ToolDispatcher.java` — `document_locked:`-Übersetzung |
| Kit-Apply | `vance-brain/.../brain/kit/KitInstaller.java` — Skip-on-KIT + `documentsSkipped`-Report |
| Web-UI | `vance-face/.../cortex/components/DocumentPropertiesPanel.vue`, `DocumentTabShell.vue` (USER-readonly), `components/VLockBadge.vue` |
| Tests | `vance-shared/.../test/.../document/DocumentLockTest.java` |
