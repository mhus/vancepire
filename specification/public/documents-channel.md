# Documents Channel — Live Presence + Changed Events

> Live-WS-Channel `documents`: subscribe/unsubscribe pro Pfad, Viewer-Roster
> ("wer guckt"), und Server-zu-Client-Push wenn ein Dokument geschrieben
> wurde. Mit Writer-Identity, automatischem 3-way-Merge bei dirty-Editoren
> und ⏺-Awareness-Badge. Siehe auch [`specification/public/live-ws.md`](live-ws.md) für den
> Envelope-Rahmen, [`specification/public/web-ui.md`](web-ui.md) für die
> Editor-Integration und [`specification/document-change-events.md`](../document-change-events.md)
> für die *brain-internen* Cache-Coherence-Events (separate Schiene, siehe §3.2).

## 1. Zweck

Drei Awareness-Bedürfnisse für editierbare Dokumente:

1. **Presence** — wer guckt dieses Dokument gerade an? (Avatar-Strip)
2. **Changed** — jemand hat gerade geschrieben, dein Editor soll reagieren.
3. **Identity** — sehen können *wer* geschrieben hat, ohne Chat zu öffnen.

Der Channel ist **nicht** ein vollwertiger CRDT-/OT-Editor. Für die meisten
Use-Cases reicht "saubere Merges fließen silent rein, harte Konflikte
zeigen einen Banner". Vancetope bleibt ein Think-Tool, kein Google Docs.

## 2. Wire-Format

### 2.1 Frame-Schichtung

Jedes Frame liegt in einem [`LiveEnvelope`](live-ws.md#3-frame-format)
mit `channel: "documents"`:

```json
{ "channel": "documents",
  "payload": { "type": "<frame-type>", "data": { ... } } }
```

`type`-Werte sind in `MessageType`
gesammelt:

| Type (`type`) | Richtung | Payload |
|---|---|---|
| `subscribe` | C → S | `{ path }` |
| `unsubscribe` | C → S | `{ path }` |
| `unsubscribe-all` | C → S | leer |
| `subscribePrefix` | C → S | `{ prefix }` |
| `unsubscribePrefix` | C → S | `{ prefix }` |
| `presence` | S → C | `{ path, viewers: [{ editorId, userId, displayName }, …] }` |
| `changed` | S → C | `{ path, kind, editorId?, editorUserId?, editorDisplayName? }` |

`kind` ist `"upserted"` oder `"deleted"`. Die Server-Side-Logik produziert
das gemeinsame Wire-Modell für REST-Writes und für Tool-Writes — der einzige
Unterschied ist die Identity (siehe §4).

**Prefix-Subscriptions.** `subscribePrefix { prefix }` registriert einen
**stillen Watcher** für jeden Doc-Write unter `prefix`. Genutzt von
folder-bound Clients, die mit *einer*
Subscription Manifest + alle Sub-Dokumente abdecken wollen, ohne die
Pfade aus dem Manifest zu enumerieren. Der Server schickt für jeden
matchenden Write ein normales `changed`-Frame an die Connection;
**keine** Presence-Roster-Einträge, keine `presence`-Pushes — eine
Prefix-Sub macht die Connection nicht zum sichtbaren Viewer der
darunterliegenden Dokumente.

Validierung beim Subscribe:

- Prefix MUSS auf `/` enden (sonst 400) — `foo/` matched `foo/x` aber
  nicht `foobar/x`.
- Mindestlänge 2 Zeichen inkl. trailing `/` (verhindert die "alles
  abonnieren"-Falle mit einem einzelnen `/`).
- `..` und `\` in der Prefix-Form sind 400 — Standard-Path-Sanitization.

### 2.2 Subscribe-Limit

Hartes Limit: **100 Subscriptions pro WebSocket-Connection** — geteilt
zwischen Path-Subs und Prefix-Subs (eine Prefix-Sub belegt einen Slot
wie eine Path-Sub). Cortex mit dutzenden Tabs liegt deutlich darunter;
das Limit schützt vor kaputten / feindlichen Clients.

### 2.3 Self-Filter

`presence`-Frames enthalten **niemals** den Recipient's eigenen `editorId`.
Der Server filtert pro Empfänger. Damit muss der Client seine eigene
`editorId` nicht kennen, um sich selbst aus dem Roster auszublenden.

`changed`-Frames werden für den Writer's eigene WS-Connection **gar nicht
zugestellt** (Filter im Broadcaster). Damit sieht der Writer nicht sein
eigenes Banner / Badge.

## 3. Server-Architektur

### 3.1 Komponenten

| Klasse | Verantwortung |
|---|---|
| `DocumentSubscriberRegistry` | Presence-State, Redis-HASH als Source-of-Truth, Pub/Sub für Cross-Pod-Roster-Updates |
| `DocumentChannelHandler` | Frame-Demux von subscribe/unsubscribe/unsubscribe-all |
| `DocumentChangedBroadcaster` | Hört `DocumentLiveChangedEvent`, publisht zu Redis + lokaler Fan-Out |
| `DocumentLiveChangedEvent` | Spring-ApplicationEvent (vance-shared), wird von `DocumentService` gefired |

### 3.2 Abgrenzung zu `DocumentChangedEvent`

Es gibt zwei parallele Event-Typen:

- **`DocumentChangedEvent`** —
  *Brain-interne Cache-Coherence* für YAML-Caches (ServerToolRegistry,
  UrsaScheduler, UrsaHook, …). Filter: nur `_vance/...` minus `_vance/logs/...`.
  Verteilung an Project-Home-Pod via `DocumentChangeRouter` /
  `/internal/document/changed`. **Nicht** das Vehikel für Live-Push an
  WS-Subscriber — der Router trifft nicht die Home-Pods aller Subscriber.
- **`DocumentLiveChangedEvent`** — der hier beschriebene Live-Push für
  WS-Subscriber. Wider filter: alles außer `_vance/logs/`, `_vance/trash/`,
  `_slart/`, `_chatbox/` (Noise-Pfade die nie subscribed werden). Reichweite
  innerhalb des Prozesses.

Beide Events feuert `DocumentService` parallel beim selben Write — sie
sind voneinander entkoppelt und haben unterschiedliche Lebensdauer und
Reichweite.

### 3.2a Paralleler Pfad: `DOCUMENT_INVALIDATE` (Chat-WS-Side-Channel)

Komplementär zum Live-Push auf der documents-channel feuert
`DocumentInvalidationEmitter`
bei jedem `doc_*`-Tool-Schreibvorgang ein
[`DOCUMENT_INVALIDATE`](websocket-protokoll.md#6-typen-katalog-aktuell)-Frame
auf der **Chat-WS** (Session-Channel) der initiierenden Session.

Zweck: das `documents.changed`-Fan-Out braucht Redis Pub/Sub für Cross-Pod
und einen aktiven `documents.subscribe` für den Empfänger. Für den
Single-Session-Agent-Schreibt-Fall (Cortex-Tab des selben Users, der den
Tool-Call ausgelöst hat) ist das overkill — der Frame reist stattdessen
über den ohnehin existierenden Chat-WS-Tunnel, der auch ohne Redis
cross-pod stabil zustellt.

Beide Frames kommen ggf. parallel beim Cortex-Tab an; der client-side
Refresh ist via ETag/`storageId` idempotent. Details:
`planning/archive/cortex-document-invalidation.md`.

### 3.3 Roster-Storage (Redis in der Cloud, im Prozess in der Community)

Der Roster liegt auf den HASH-Primitiven des `VanceRedisMessagingService`: im Speicher des Prozesses (`shared.messaging.MessagingService`, mit TTL). Presence-Roster pro Pfad als HASH:

```
Key:    vance:{tenantId}:documents:viewers:{base64url(path)}
Type:   HASH
Field:  editorId
Value:  JSON { editorId, userId, displayName, podId }
TTL:    90s auf dem Key (Heartbeat alle 30s schreibt Felder neu)
```


## 4. Writer Identity

### 4.1 Konzept

Drei optionale Felder begleiten jedes `changed`-Frame:

- **`editorId`** — der Per-Connection-Identifier der WS-Connection die den
  Write ausgelöst hat (siehe [editorId-Konvention](#42-editorid)). Der
  Broadcaster filtert diese Connection aus der Fan-Out raus.
- **`editorUserId`** — Username des Writers (= `subjectId` des
  `SecurityContext`).
- **`editorDisplayName`** — Display-Name des Writers (heute = userId, da
  `UserDocument` kein separates Feld hat; reserviert für Zukunft).

### 4.2 editorId

Ein zufälliger UUID pro WebSocket-Connection, vom Server beim Handshake
generiert und im `welcome`-Frame an den Client geschickt
(`WelcomeData.editorId`). Live für die Lebenszeit der WS — Reconnect
produziert einen neuen Wert.

Der Client schickt den editorId bei jedem REST-Write als HTTP-Header
**`X-Editor-Id`**. Der Brain-REST-Filter weiß damit, welche Connection den
Write ausgelöst hat, und der Broadcaster filtert sie aus dem Live-Push raus
(kein Self-Banner).

### 4.3 TOOL_IDENTITY

LLM-Tools, Scripts, Slartibartfast, Scheduler, Kit-Installer haben keine
WS-Connection. Sie nutzen
`DocumentService.TOOL_IDENTITY` —
`editorId = "_tool"`, `userId/displayName = null`. Echte Clients haben
zufällige UUID-editorIds, niemals den Literal `"_tool"`, also fällt kein
echter Subscriber dem Writer-Filter zum Opfer.

Die `null`-User-Felder sorgen dafür, dass das ⏺-Badge nicht mit einem
verwirrenden "_tool hat das geändert" auftaucht.

### 4.4 Plumbing-Pfad

```
HTTP-Header X-Editor-Id ────┐
                            ▼
JWT (Spring SecurityCtx) ─→ DocumentController.writerIdentity()
                            │
                            ▼
                  DocumentService.WriterIdentity(editorId, userId, displayName)
                            │
                            ▼
                  publishUpserted/publishDeleted
                            │
                            ▼
                  DocumentLiveChangedEvent(..., editorId, editorUserId, editorDisplayName)
                            │
                            ▼
                  DocumentChangedBroadcaster
                            │
                            ▼
                  local fan-out (skip writer's WS)
                            │
                            ▼
                  DocumentChangedNotification frame
```

## 5. REST-Integration

### 5.1 ETag-basiertes Browser-Caching

`GET /brain/{tenant}/documents/{id}/content` setzt:

- `ETag: "<storageId>"` — `storageId` wechselt bei jedem Content-Write.
- `Cache-Control: private, no-cache` — Browser darf cachen, MUSS aber bei
  jedem Read mit `If-None-Match` revalidieren.

Solange der Body unverändert ist: `304 Not Modified`. Bei Änderung:
`200` mit neuem Body und neuem ETag. Das löst den vorigen Bug "Reload zeigt
alten Content" der von `Cache-Control: private, max-age=300` verursacht
wurde.

### 5.1a Bedingtes Schreiben mit `If-Match` (optional)

Dieselbe Version, die §5.1 beim Lesen ausgibt, nimmt
`PUT /brain/{tenant}/documents/{id}/content` beim Schreiben entgegen:

- **`If-Match: "<storageId>"`** → geschrieben wird nur, wenn das Dokument noch
  auf dieser Version steht. Sonst **`412 Precondition Failed`**, und es wird
  **nichts** geschrieben.
- Die Antwort trägt den **neuen** `ETag`. Ein Aufrufer in einer
  Read-modify-write-Schleife müsste sonst nach jedem Speichern erneut lesen,
  nur um zu erfahren, was er beim nächsten Mal senden soll.

**Der Header ist optional, und das ist Absicht.** Ohne ihn schreibt der
Endpunkt wie bisher — jeder bestehende Aufrufer bleibt unverändert, und die
Bedingung stellt nur, wer eine Version zu nennen hat. Es gibt also keinen
Migrationsschritt und keinen Zeitpunkt, an dem alte Clients brechen.

**Wogegen es hilft.** Ohne Bedingung gewinnt der letzte Schreiber lautlos: zwei
Leser, die dasselbe Dokument geöffnet haben und beide speichern, hinterlassen
den zweiten Body, und die erste Änderung ist ohne ein Wort weg. Für den
Text-Editor mildert das der 3-way-Merge dieses Kanals; der rohe PUT hatte
nichts. Am deutlichsten trifft es ein Programm, das read-modify-write macht —
ein Feld, das inzwischen jemand anders gesetzt hat, verschwindet beim
Zurückschreiben des ganzen Dokuments.

**Was es nicht tut: mergen.** Es verwandelt einen stillen Verlust in eine
Ablehnung, auf die der Aufrufer reagieren kann — neu lesen, fragen, nochmal.

**`storageId` ist keine echte Version**, sondern ein undurchsichtiger
Inhalts-Handle: er sagt nicht, *wie viel* sich geändert hat, und ordnet zwei
Schreibvorgänge nicht. Für die Frage, die ein Validator stellt — *ist es noch
dasselbe* —, genügt Identität.

**Zwei Stellen, an denen die Prüfung bewusst nicht greift:**

- **Gemountete Pfade** (`_ext/…`) tragen konstruktionsbedingt keine
  `storageId`. Der Fallback verglich dann gegen die *unveränderliche*
  Dokument-Id und würde immer passen — eine Prüfung, die nicht fehlschlagen
  kann, ist schlechter als keine, weil sie wie Schutz aussieht. Schreibzugriffe
  dort regelt der [Document-Lock](document-lock.md).
- **Dokumente ohne `storageId`** (Inline-Dokumente von vor der
  Storage-Migration, leerer Inhalt) fallen aus demselben Grund auf die Id
  zurück und sind damit ungeschützt. Bekannte Grenze, kein Sonderfall im Code.

Die Versionsregel steht in **einer** Funktion (`DocumentController.contentEtag`),
die Leser und Schreiber teilen: zwei Stellen, die sie getrennt berechnen, sind
ein Refactoring davon entfernt, sich zu widersprechen — und das Ergebnis wäre
ein still abgelehnter oder ein still angenommener Schreibvorgang.

### 5.2 Content-Equality-Short-Circuit

`DocumentService.replaceContent(...)` puffert den eingehenden Body und
vergleicht byte-für-byte mit der aktuellen Storage-Version. Bei Identität
*und* unverändertem MIME: kompletter no-op — kein Storage-Write, kein
Archive, kein Mongo-Save, kein Live-Event. Behebt das Cortex-Auto-Save-
Spam-Symptom (Editor markiert dirty auf reinen Clicks, schickt aber
identischen Body).

### 5.3 X-Editor-Id Header

Optionaler Header auf `PUT /content`, `PUT /{id}` und `DELETE /{id}`.
Wert kommt aus dem Client-WelcomeData. Fehlt der Header (z.B. interne
Server-Side-Aufrufe), wird `TOOL_IDENTITY` verwendet — bedeutet alle
Subscriber sehen das Event (kein Writer-Skip).

## 6. Client-Architektur

### 6.1 Baseline-Tracking

Jeder Editor merkt sich pro Dokument den "zuletzt mit dem Server
synchronisierten" Text als **Baseline**:

- DocumentApp: `baselineInlineText: Ref<string>` — gesetzt in `fillEditor`
  und nach erfolgreichem `replaceContent`.
- Cortex: `CortexDocument.baselineInlineText` Tab-Feld — gesetzt in
  `dtoToDocument`, `openTab`, `reloadTab`, nach `saveActive`.

Dirty-Check ist `editorBuffer !== baseline`. Beim 3-way-Merge ist die
Baseline `text1` (gemeinsamer Vorfahr).

### 6.2 Reaction-Composable

`useDocumentChangeReaction({ path, tryApply, forceApply })` —
Source.
Editor übergibt:

- **`path: Ref<string | null>`** — der subscribed Pfad. Reactive.
- **`tryApply(notification)`** — Editor-Logik: "kann ich diese Änderung
  silent absorbieren?" Returns `true` (done) oder `false` (Banner zeigen).
- **`forceApply(kind)`** — "User klickte 'Remote übernehmen'": unconditional
  apply.

Composable returns:

- **`pendingChange: Ref<string | null>`** — `kind` wenn Banner anzeigen.
- **`recentEditor: Ref<RecentEditor | null>`** — `{displayName}` für ⏺-Badge,
  auto-clear nach 2500 ms.
- **`keepLocal()` / `acceptRemote()`** — Banner-Actions.

### 6.3 Per-Tab in Cortex

Cortex (Multi-Tab-Editor) nutzt **nicht** den Single-Path-Composable
sondern eine eigene per-Tab-Map. Jeder offene Tab hat seine eigene
`onDocumentChanged`-Subscription mit eigenem `pendingChange` und
`recentEditor`. Das eliminiert Race-Conditions wenn der User Tabs wechselt
während Events in-flight sind: jedes Event landet bei *seinem* Tab,
unabhängig vom Active-State.

Banner und Badge im Topbar zeigen den Zustand des aktiven Tabs.

### 6.4 3-way-Merge

`tryThreeWayMerge(baseline, local, remote)` in
`useDocumentChangeReaction.ts`.
Nutzt `diff-match-patch` (MIT, ~30 KB):

```
patches = patch_make(baseline, local)      // User's eigene Edits relativ zum Vorfahr
[merged, results] = patch_apply(patches, remote)  // Auf das Remote anwenden
```

Konservatives Tuning: `Match_Threshold = 0` und `Patch_DeleteThreshold = 0`
— jede Kontext-Verschiebung gilt als Konflikt, kein Fuzzy-Match. Lieber
sicher als zu aggressiv mergen.

Trivial-Cases short-cuts:
- `baseline === remote` → keine Remote-Änderung → `local` durchreichen.
- `baseline === local` → kein Local-Edit → `remote` übernehmen.

### 6.5 Reaction-Matrix

Was passiert wenn `documents.changed` für einen geöffneten Editor reinkommt:

| Editor-State | Mime | Aktion |
|---|---|---|
| Clean | text/binary (nicht AV) | **Silent reload**. Baseline aktualisieren. Badge anzeigen. |
| Dirty, Text, mergebar | text/* | **Silent 3-way-Merge**. Baseline auf neues Remote setzen. Badge anzeigen. |
| Dirty, Text, Konflikt | text/* | **Konflikt-Banner**: `[Meine behalten]` / `[Remote übernehmen]`. Baseline unverändert. |
| Audio / Video | audio/*, video/* | **Banner** — silentes Re-Bind könnte Playback unterbrechen, immer User-Entscheidung. |
| Bild / PDF / sonstige Binary | application/*, image/* | **Silent reload** (Browser-Cache lädt via ETag neu). Badge anzeigen. |

`tryApply` returns `true` für Silent-Pfade, `false` für Banner-Pfade.

### 6.6 ⏺-Awareness-Badge

Nach jedem **erfolgreichen** silent apply (egal ob Merge oder Reload) wird
der Writer's `editorDisplayName` (oder fallback `editorUserId`) als
`⏺ {name}` im Topbar angezeigt — opacity-fade über 0.6s, sichtbar für
2500 ms, dann wieder weg.

Pro Tab eigener Fade-Timer; ein neuer Save vom selben Writer resettet den
Timer.

## 7. Failure Modes

| Szenario | Verhalten |
|---|---|

| WS reconnect | Welcome-Frame bringt eine **neue** `editorId`. Subscriptions werden vom Client (`wsConnectionStore`) automatisch replay't. Per-Tab-Composables in Cortex behalten ihre `pendingChange`-Banner über den Reconnect. |
| WS-Close ohne Cleanup | Heartbeat-TTL läuft nach 90 s ab, Roster-Eintrag verschwindet von selbst. |
| Concurrent writes auf dasselbe Document | **Last-write-wins** im Server (kein OCC in dieser Phase). Mit Auto-Merge in den Editoren fängt dies die meisten Fälle ab; bei echten Überlappungs-Konflikten zeigt sich der Banner. Geplant: optimistic concurrency mit `If-Match`-Header (siehe §11). |
| Client-Crash mit dirty buffer | Lokaler buffer ist weg. Server hat den letzten erfolgreich gespeicherten Stand. |

## 8. Trace-Logs

Brain-Seite (auf `de.mhus.vance` TRACE aktivieren):

```
DocumentChangedBroadcaster: documents.changed[local|remote] podId={} path={} kind={} writer={} → publish/fanOut
DocumentChangedBroadcaster: documents.changed[*] skip writer ws='{}' editorId='{}'
DocumentSubscriberRegistry: documents.subscribe/unsubscribe ws='{}' user='{}' path='{}'
DocumentService: publishUpserted contentChanged={} liveEligible={} writer={}
DocumentService: Skipping no-op content replace tenantId='{}' projectId='{}' path='{}' size={}
```

Client-Seite (`console.debug`):

```
[documents.changed] path='X' kind=upserted writer='alice' → tryApply
[documents.changed] path='X' → silent | banner
[documents.changed] tab='X' merged silently | conflict → banner | (AV)
```

## 9. UI-Konsistenz

- Banner und Badge leben im **Topbar-Extra-Slot** der `EditorShell` neben
  dem `DocumentPresenceStrip`. Layout fixed: Badge links (kleiner Text mit
  ⏺), Banner mittig (warning-Border, 2 Buttons), Strip rechts (Avatars).
- i18n-Keys unter `documents.externallyChanged.{upserted,deleted,
  upsertedTooltip,deletedTooltip,keepLocal,acceptRemote}` und
  `documents.recentEditor.tooltip`. DE und EN.

## 10. Code-Anker

| Aspekt | Datei |
|---|---|
| Live-Event | `vance-shared/.../document/DocumentLiveChangedEvent.java` |
| WriterIdentity + Service-Plumbing | `vance-shared/.../document/DocumentService.java` |
| REST-Header-Plumbing | `vance-brain/.../documents/DocumentController.java` |
| Subscriber-Registry | `vance-brain/.../ws/documents/DocumentSubscriberRegistry.java` |
| Changed-Broadcaster | `vance-brain/.../ws/documents/DocumentChangedBroadcaster.java` |
| Channel-Handler | `vance-brain/.../ws/documents/DocumentChannelHandler.java` |
| Wire-DTOs | `vance-api/.../ws/DocumentChangedNotification.java`, `DocumentPresenceNotification.java`, `DocumentSubscribeRequest.java`, `DocumentViewer.java` |
| Messaging | `server/vancepire-shared/.../messaging/MessagingService.java` (im Prozess) |
| Client Composable | `vance-face/src/composables/useDocumentChangeReaction.ts` |
| Client WS-Store | `vance-face/src/ws/wsConnectionStore.ts` |
| Client Banner/Badge | `vance-face/src/document/DocumentApp.vue`, `vance-face/src/cortex/CortexApp.vue` |
| Tests | `vance-brain/src/test/.../DocumentChangedBroadcasterTest.java`, `DocumentSubscriberRegistryTest.java`, `vance-shared/.../document/DocumentLiveEventFilterTest.java` |

## 11. Nicht im Scope (Phase B / C / D — geplant)

| Punkt | Status |
|---|---|
| **OCC mit `If-Match`** — Server lehnt veraltete PUTs mit 412 ab, Client retried mit fresh-fetched + 3-way-merge | Phase C, offen. Löst den Last-Write-Wins-Verlust bei echten Race-Conditions. |
| **CodeMirror-Gutter-Highlight** — Zeilennummern der geänderten Lines leuchten kurz auf nach Merge | Phase D, offen. CSS-Decoration über das Diff-Resultat. |
| **Partial-Apply bei Konflikten** — nicht-kollidierende Hunks silent übernehmen, nur kollidierende im Banner | Bewusst raus — Editor-Buffer in Zwischenzustand wäre verwirrender als All-or-Nothing. |
| **Operational Transformation / CRDT** | Bewusst raus — Vancetope ist Think-Tool, nicht Google-Docs. |
| **Cursor-Position-Sharing** | Bewusst raus — Awareness-Layer ist `presence` (wer da) + `changed` (wer schrieb), kein "wer steht wo". |

## 12. Reload-Kompatibilität / Rolling-Deploy

- Wire-Payload-Format von `documents.changed` ist variabel: 3 Parts (legacy)
  bis 6 Parts (current). Empfänger akzeptieren alle Varianten und füllen
  fehlende Felder mit `null` auf. Während eines Rolling-Deploys können
  Pods unterschiedliche Versionen publishen ohne Probleme.
- `X-Editor-Id`-Header ist *optional* — fehlt er, fällt der Server auf
  `TOOL_IDENTITY` zurück (keine writer-skip-Filter, alle Subscriber
  bekommen das Event). Alte Client-Bundles funktionieren weiter.
- `If-None-Match` ist optional — alte Browser ohne ETag-Support holen
  einfach immer den Body.
