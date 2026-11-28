---
status: draft
date: 2026-07-04
---

# Pointers Channel — Ephemeral Live-Cursor Broadcast

Status: **Implementiert (siehe Spec).** Normative Spec:
`specification/public/pointers-channel.md`.
Dieses Planning-Dokument bleibt als historischer Entscheidungs-Pfad erhalten;
weitere Iterationen werden in der Spec gepflegt.

> Neuer Live-WS-Channel `pointers`: pro Dokument-Pfad subscriben, die eigene
> Zeiger-/Maus-Position senden, und die Positionen der anderen aktiven User
> empfangen. **Reines Fan-Out** — kein persistenter State, keine History,
> best-effort. Das Framework transportiert opake Koordinaten; die
> **Interpretation (Zoom, Pan, Canvas-Transform) ist Sache der Anwendung.**
>
> Erster Konsument: die **Canvas-App** (`planning/canvas.md` §14 listet
> Multi-User-Live-Cursor heute als out-of-scope) — aber der Channel ist
> anwendungs-neutral und für jede pfad-gebundene Fläche nutzbar.
>
> Siehe auch `specification/public/live-ws.md`
> (Envelope-Rahmen, Channel-Inventar) und
> `specification/public/documents-channel.md`
> (das Subscribe-/Identity-Muster, das hier wiederverwendet wird).

---

## 1. Warum — und die bewusste Spec-Ausnahme

Zwei Foundation-Specs klammern Cursor-Sharing heute **explizit** aus:

- `documents-channel.md` §11: *„Cursor-Position-Sharing — Bewusst raus.
  Awareness-Layer ist `presence` (wer da) + `changed` (wer schrieb), kein
  'wer steht wo'."*
- `live-ws.md` §9: CRDT / gleichzeitiges Multi-User-Editieren bewusst raus,
  „Vance bleibt Think-Tool, kein Google-Docs".

Diese Ausklammerung galt für den **`documents`-Channel als Editor-Awareness**.
Der `pointers`-Channel ist bewusst **etwas anderes**: ein **optionales,
anwendungs-getriebenes Primitive** für räumliche Flächen (Canvas), das nur
Zeiger-Positionen transportiert — kein Schritt Richtung Collab-Editor, kein
CRDT, keine geteilte Editier-Session. Der `documents`-Channel bleibt
unverändert cursor-frei.

Deshalb ist das eine **bewusste, dokumentierte Spec-Erweiterung** (neuer
Channel im Inventar), nicht ein ad-hoc-Nachziehen am „Was Vance nicht ist"-
Boundary vorbei.

**Nutzen:** Auf einer Canvas-Fläche sehen mehrere User (oder mehrere Tabs
desselben Users), wo die anderen gerade arbeiten — ein leichter
Awareness-Layer für ein räumliches Denk-Werkzeug. Rein additiv, opt-in pro
Anwendung.

## 2. Scope (v1)

**In Scope:**

- Neuer `pointers`-Channel-Handler server-seitig, parallel zu `session` und
  `documents`.
- Subscribe/Unsubscribe auf Dokument-Pfade (dasselbe Path-Modell wie
  `documents`), inkl. ACL-Check über den bestehenden Read-Gate.
- Sender: Client schickt `pointer-move { path, x, y, data? }`.
- Listener: Server broadcastet `pointer { path, editorId, userId, displayName,
  x, y, data? }` an die **anderen** Subscriber (Self-Filter).
- `pointer-leave { path, editorId }` bei Unsubscribe / Blur / Disconnect.
- Cross-Pod ausschließlich über **Redis Pub/Sub** (kein Redis-HASH-Roster).
- Client-Composable `usePointers({ path })` (Sender + Listener) + eine dünne
  Renderer-Ebene, die die App über einen Callback selbst positioniert.

**Out of Scope (bewusst):**

- **Kein Roster / kein persistenter State.** Anders als `documents`-Presence
  gibt es keinen Redis-HASH mit TTL. Wer gerade zeigt, ergibt sich rein aus
  dem Strom der Frames + Client-seitigem TTL-Fade.
- **Keine History, kein Replay, kein Persist.** Positionen sind flüchtig.
- **Keine Koordinaten-Interpretation im Framework.** Zoom/Pan/Transform macht
  die App. Das Framework kennt nur „ein Zahlenpaar + optionale App-Daten".
- **Kein reliable delivery / kein Buffering.** Fire-and-forget; verlorene
  Frames werden vom nächsten Move ersetzt.
- **Keine Selektions-/Editier-Sync.** Nur Zeiger-Position (+ opakes `data`).

## 3. Warum ein eigener Channel — nicht `documents` erweitern

Der `documents`-Channel ist an **Writes** gekoppelt und hält bewusst
persistenten Roster-State. Zeiger-Positionen sind fundamental anders:

| | `documents` | `pointers` |
|---|---|---|
| Frequenz | pro Save (selten) | 20–60 Frames/s pro aktivem User |
| Server-State | Redis-HASH-Roster + 90s-TTL + Heartbeat | **keiner** (reines Fan-Out) |
| Redis | HASH (Roster) + Pub/Sub | **nur** Pub/Sub |
| Zustellung | reliable-ish (Roster rekonstruierbar) | best-effort, fire-and-forget |
| Lebensdauer | überdauert Reconnect via TTL | endet mit dem Frame-Strom |

Würde man Zeiger auf den `documents`-Channel legen, müsste man entweder das
Roster mit Hochfrequenz-Writes verschmutzen (Redis-Kardinalitäts-/Write-
Problem) oder zwei fundamental verschiedene Zustellungs-Semantiken in einen
Handler mischen. Getrennte Channels halten beide sauber.

**Übernommen** wird nur das **pfad-basierte Subscribe/Unsubscribe** und die
**Identity** (`editorId`/`userId`/`displayName`) samt Self-Filter aus dem
`documents`-Channel — das ist bewährt und braucht kein neues Konzept.

## 4. Wire-Format

Jedes Frame liegt in einem `LiveEnvelope` mit `channel: "pointers"`:

```json
{ "channel": "pointers",
  "payload": { "type": "<frame-type>", "data": { ... } } }
```

| Type (`type`) | Richtung | Payload |
|---|---|---|
| `subscribe` | C → S | `{ path }` |
| `unsubscribe` | C → S | `{ path }` |
| `unsubscribe-all` | C → S | leer |
| `pointer-move` | C → S | `{ path, x, y, data? }` |
| `pointer` | S → C | `{ path, editorId, userId, displayName, x, y, data? }` |
| `pointer-leave` | S → C | `{ path, editorId }` |

- **`x` / `y`** — `double`, opake App-Space-Koordinaten. Das Framework
  interpretiert sie **nicht** (kein Clamping, keine Normalisierung, kein
  Transform).
- **`data`** — optionale, getypte Zusatz-Map (`Map<String, Object>`) für
  App-Extras (z.B. Zeiger-Farbe, Pointer-Typ, kleine Selektions-Info). Das
  Framework reicht sie 1:1 durch, ohne sie zu lesen.
- **Identity** entspricht `documents`-Channel §4: `editorId` (Per-Connection-
  UUID aus `WelcomeData`), `userId` (JWT-`subjectId`), `displayName`.

### 4.1 Self-Filter

`pointer`- und `pointer-leave`-Frames werden der auslösenden WS-Connection
**nicht** zugestellt (Filter im Broadcaster nach `editorId`). Der Sender sieht
seinen eigenen Zeiger nie zurückgespielt.

### 4.2 Subscribe-Limit

Gleiches hartes Limit wie `documents`: **100 Subscriptions pro Connection**.
Eine Canvas-App braucht i.d.R. genau eine (der offene Canvas-Pfad).

## 5. Server-Architektur

Gespiegelt zu `ws.documents`, aber **ohne Registry-State**:

| Klasse | Verantwortung |
|---|---|
| `PointerChannelHandler` | Frame-Demux (`subscribe`/`unsubscribe`/`unsubscribe-all`/`pointer-move`), ACL-Check, lokale Subscription-Menge pro Connection |
| `PointerBroadcaster` | Nimmt eingehende Moves, publisht zu Redis Pub/Sub + lokalem Fan-Out (Skip Sender-`editorId`) |
| `PointerSubscription` (per-Connection) | In-Memory-Set der subscribten Pfade **nur** um bei WS-Close `pointer-leave` zu senden — kein Cross-Pod-State |

**Kein `DocumentSubscriberRegistry`-Äquivalent mit Redis-HASH.** Die einzige
serverseitige State ist die per-Connection-Subscription-Menge im RAM (für
Leave-on-Disconnect + Fan-Out-Adressierung auf dem lokalen Pod).

### 5.1 Redis Pub/Sub (nur Cross-Pod)

```
Topic:   vance:{tenantId}:pointers
Payload: "{podId}|{base64(path)}|{editorId}|{x}|{y}|{base64(displayName)?}|{userId?}|{base64(dataJson)?}"
```

Self-Echo über `podId` verworfen (wie `documents.changed`). Empfänger-Pods
fannen an ihre lokalen Subscriber des Pfads aus. `pointer-leave` läuft über ein
zweites Topic `vance:{tenantId}:pointers.leave` mit `"{podId}|{base64(path)}|{editorId}"`.

### 5.2 Kein Redis → local-only

`vance.redis.enabled=false`: Channel funktioniert **lokal** (Fan-Out zwischen
Subscribern auf demselben Pod), aber nicht cross-pod — exakt das Failure-Mode-
Muster des `documents`-Channels. Für Single-Pod-Dev völlig ausreichend.

## 6. Lifecycle — Cursor erscheinen & verschwinden

Da es keinen persistenten Roster gibt, ergibt sich „wer zeigt gerade" rein aus
dem Frame-Strom. Drei Aufräum-Pfade:

1. **Explizit `pointer-leave`** — Client sendet bei `mouseleave` der Fläche,
   Tab-Blur oder `unsubscribe`. Server broadcastet `pointer-leave` an die
   anderen.
2. **WS-Disconnect** — der lokale Pod broadcastet für jede subscribte Pfad-
   Kombination der Connection ein `pointer-leave` (aus der per-Connection-
   Subscription-Menge). Cross-Pod deckt Pfad 3 ab.
3. **Client-TTL-Fade (Primär-Sicherung)** — der Empfänger-Client blendet einen
   fremden Zeiger aus, wenn ~3–5 s kein Update kam. Fängt verlorene Leaves,
   Cross-Pod-Lücken und Netz-Abrisse robust ab, ohne Server-State.

## 7. Throttling

Hochfrequente Maus-Events dürfen die WS nicht fluten:

- **Client-side coalescing (Pflicht):** Sender bündelt Moves auf
  `requestAnimationFrame` bzw. ~30 Hz (ein Frame pro Tick, letzte Position
  gewinnt). Kein Frame pro nativem `mousemove`.
- **Server-side Drop-if-flooding (Schutz):** Ein simpler Per-Connection-Rate-
  Cap (z.B. > N Moves/s → Drop) schützt vor kaputten/feindlichen Clients,
  analog zum Subscribe-Limit. Kein Buffering, nur Drop.

## 8. Client-Architektur

`usePointers({ path, onPointer, onLeave, throttleHz? })` —
Composable in `@vance/vance-face`.

- **Sender:** `report(x, y, data?)` — coalesct auf `requestAnimationFrame`,
  sendet `pointer-move`. Die App ruft es aus ihrem `pointermove`-Handler mit
  **App-Space-Koordinaten** (nach ihrer eigenen Zoom/Pan-Inverse) auf.
- **Listener:** hält eine reaktive `Map<editorId, RemotePointer>` (`{x, y,
  displayName, data, lastSeen}`), räumt via TTL-Fade auf, ruft `onPointer` /
  `onLeave` bzw. exposet die Map.
- **Rendering ist App-Sache:** Das Composable liefert nur App-Space-
  Koordinaten. Die Canvas-App wendet ihre aktuelle Transform an, um die
  Zeiger-Overlays zu positionieren (Zoom-korrekt). Farbe pro `editorId` z.B.
  deterministisch aus einem Hash.

Auf Reconnect (neue `editorId`) werden Subscriptions vom `wsConnectionStore`
replay't; alte fremde Zeiger fallen per TTL raus.

## 9. Canvas als erster Konsument

Die Canvas-App (`planning/canvas.md`) ist der erste Nutzer:

- `CanvasEditor.vue` ruft `usePointers({ path: canvasPath })`.
- Im `pointermove`-Handler rechnet es Screen- → Canvas-Koordinaten (VueFlow-
  Viewport-Inverse) und ruft `report(cx, cy)`.
- Für jeden `RemotePointer` rendert es ein kleines Zeiger-Overlay an
  `transform(cx, cy)` mit `displayName`-Label.
- `planning/canvas.md` §14 („Multi-User-CRDT-Edit" out of scope) bleibt gültig
  — **Live-Cursor ist kein Edit-Sync**, sondern reine Awareness und darf rein.

Der Channel ist aber nicht canvas-spezifisch: jede pfad-gebundene Fläche (spätere
Whiteboards, Mindmaps im App-Modus) kann ihn opt-in nutzen.

## 10. Code-Anker (geplant)

| Aspekt | Datei |
|---|---|
| Channel-Handler | `vance-brain/.../ws/pointers/PointerChannelHandler.java` |
| Broadcaster | `vance-brain/.../ws/pointers/PointerBroadcaster.java` |
| Wire-DTOs | `vance-api/.../ws/PointerMoveRequest.java`, `PointerNotification.java`, `PointerLeaveNotification.java`, `PointerSubscribeRequest.java` |
| Channel-Enum-Wert | `vance-api/.../ws/` (Channel-Inventar `pointers`) |
| Redis-Facade | bestehender `vance-shared/.../redis/VanceRedisMessagingService.java` |
| Client Composable | `vance-face/src/composables/usePointers.ts` |
| Client WS-Store | bestehender `vance-face/src/ws/wsConnectionStore.ts` (Subscription-Replay) |
| Tests | `vance-brain/.../ws/pointers/PointerBroadcasterTest.java` (Self-Filter, Cross-Pod-Frame-Parse, Leave-on-Disconnect) |

## 11. Umsetzungs-Reihenfolge

1. **vance-api DTOs + Channel-Wert** — `pointers` ins Channel-Inventar,
   Wire-DTOs mit `@GenerateTypeScript`.
2. **Server** — `PointerChannelHandler` (Demux + ACL + per-Connection-Sub-Set)
   + `PointerBroadcaster` (Redis Pub/Sub + local fan-out + Self-Filter) +
   Leave-on-Disconnect. Unit-Tests für Broadcaster (Self-Filter, Frame-Parse,
   Rate-Cap).
3. **Client** — `usePointers.ts` (Sender-Coalescing + Listener-Map + TTL-Fade)
   + Subscription-Replay-Hook.
4. **Canvas-Anbindung** — `CanvasEditor.vue` verdrahtet `usePointers` +
   Zeiger-Overlay; `planning/canvas.md` §14 auf „Live-Cursor implementiert
   (kein Edit-Sync)" aktualisieren.
5. **Spec** — `specification/public/pointers-channel.md` schreiben +
   `live-ws.md` §3.1 Channel-Inventar (`pointers` → produktiv) und §9
   entsprechend ergänzen. Dieses Planning-Doc auf „implementiert, siehe Spec"
   markieren.

## 12. Anti-Patterns

- **Zeiger-Positionen in einen Redis-HASH/Roster schreiben.** Verboten — reines
  Pub/Sub, kein persistenter State (§3, deckt sich mit der Redis-Scope-Regel:
  Pub/Sub *oder* ephemeral TTL, hier nur Pub/Sub).
- **Ein Frame pro nativem `mousemove`.** Immer client-side coalescen (§7).
- **Koordinaten server-seitig interpretieren/clampen/transformieren.** Das
  Framework transportiert opak; Zoom/Pan macht die App (§4, §8).
- **Auf den `documents`-Channel draufsetzen.** Getrennte Semantik, getrennter
  Channel (§3).
- **Zeiger als Editier-/Selektions-Sync missbrauchen.** Nur Awareness; kein
  CRDT, kein Edit — sonst Kollision mit „Was Vance nicht ist".
- **`pointer-leave` als einzige Aufräum-Quelle.** Client-TTL-Fade ist die
  robuste Primär-Sicherung (§6).
