# Vancetope — Document Kind `map`

> Specifies the **`map` payload** for documents that carry geospatial features — markers (points), areas (polygons) and routes (polylines). Rendered in the Web-UI with Leaflet on top of OpenStreetMap tiles by default. JSON and YAML only on disk; markdown is intentionally **not** supported.
> Siehe auch: [doc-kind-graph](doc-kind-graph.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Use-Cases: Reiseplanung, Stadtteil-/Standort-Karten, einfache geografische Übersichten (Bürobetriebe, Konferenzorte), Routen-Übersichten für Berichte. **Kein** GIS-Werkzeug — keine Höhenkurven, kein Layer-Management, keine Echtzeit-Tracks.

**Designprinzip:** Drei Feature-Typen reichen für 95 % der "ich will eine Karte mit ein paar Punkten" Use-Cases:

- **Marker** — einzelner Punkt mit optionalem Titel, Farbe, Beschreibung.
- **Area** — geschlossenes Polygon (Stadtgrenze, Region, Zone).
- **Route** — Linie durch eine geordnete Liste von Wegpunkten. **Luftlinie**, kein Straßen-Routing.

Locations sind **dual-shape**: jede Position kann entweder als `place: "<Ortsname>"` (LLM-freundlich, wird serverseitig via Nominatim geocodiert) oder als `lat: X, lon: Y` (eindeutig) angegeben werden. Sind beide gesetzt, gewinnen die expliziten Koordinaten.

**Was diese Spec festlegt:**
- Drei Feature-Modelle (Marker, Area, Route) mit gemeinsamem Location-Sub-Modell.
- View-Block für initiale Karten-Position + Zoom-Stufe.
- Format-Mapping JSON und YAML — kein Markdown.
- Geocoding-Vertrag: `place` wird über `GET /brain/{tenant}/geocode?q=<name>` aufgelöst, Caching auf Server.
- Tile-Provider-Konfiguration via Settings `maps.tile.url` + `maps.tile.attribution` (Tenant-Cascade).
- Web-UI-Renderer mit Leaflet.

**Was sie nicht festlegt:**
- Markdown-Form. Bewusst draußen — wie bei `graph` wäre eine textuelle Form unhandlich und round-trip-fragil.
- Straßen-Routing. Routen sind reine Polylinien zwischen Wegpunkten. Echtes Routing würde OSRM o.ä. erfordern; v2.
- Layer-Management, Cluster-Marker, Heatmaps, GeoJSON-Import. Out-of-scope.
- Interaktives Editing im v1 — der Renderer ist read-only. Bearbeitung läuft über den Raw-Code-Tab oder über LLM-Tools (siehe `kind-map-tools` Manual, v2).

---

## 2. Schema

### 2.1 Marker

| Feld          | Typ                  | Pflicht | Bedeutung                                                              |
|---------------|----------------------|---------|------------------------------------------------------------------------|
| `name`        | `string`             | nein²   | Technischer eindeutiger Bezeichner. Stabil — Identitäts-Schlüssel.     |
| `title`       | `string`             | nein³   | Display-Name (Tooltip, Popup-Header). Alias: `label`.                  |
| `place`       | `string`             | nein¹   | Frei-Text-Ortsname für Geocoding (z.B. `"Hamburg Altona, Germany"`).   |
| `lat`         | `number` (WGS84)     | nein¹   | Breitengrad (-90 … 90).                                                |
| `lon`         | `number` (WGS84)     | nein¹   | Längengrad (-180 … 180).                                               |
| `color`       | `string` (HTML-Hex)  | nein    | Marker-Farbe (`#3b82f6` etc.). Aktiviert die `circleMarker`-Variante.  |
| `description` | `string`             | nein    | Popup-Body, einzeiliger Text.                                          |

¹ Entweder `place` ODER `lat`+`lon` müssen gesetzt sein. Sind beide vorhanden, gewinnen die Koordinaten. Marker ohne Position werden vom Parser verworfen.
² Fehlt `name`, leitet der Codec ihn vom slugifizierten `title` ab (`"Hamburg Altona"` → `"hamburg-altona"`); fehlt auch der Titel, vergibt er `marker_<index>`. Damit überleben LLM-Outputs, die nur ein `label` schreiben.
³ `label` wird als Alias für `title` akzeptiert — das ist der Feldname, den ein LLM intuitiv für "Display-Bezeichnung" wählt. Beim Konflikt gewinnt `title`. Auf Disk wird beim Re-Serialisieren stets `title` geschrieben.

### 2.2 Area

| Feld           | Typ                       | Pflicht | Bedeutung                                                  |
|----------------|---------------------------|---------|------------------------------------------------------------|
| `name`         | `string`                  | nein²   | Technischer eindeutiger Bezeichner.                        |
| `title`        | `string`                  | nein³   | Display-Name (Tooltip, Popup). Alias: `label`.             |
| `points`       | `Location[]`              | **ja**  | Ring-Vertices. Mind. 3 Punkte; sonst wird das Area gedroppt. |
| `color`        | `string` (HTML-Hex)       | nein    | Rahmen- + Füllfarbe. Default `#3b82f6`.                    |
| `fillOpacity`  | `number` (0…1)            | nein    | Default 0.2.                                                |

`points`-Einträge sind Objekte mit `place` ODER `lat`/`lon` (gleiche Regeln wie beim Marker, siehe §2.1).

### 2.3 Route

| Feld         | Typ                       | Pflicht | Bedeutung                                                  |
|--------------|---------------------------|---------|------------------------------------------------------------|
| `name`       | `string`                  | nein²   | Technischer eindeutiger Bezeichner.                        |
| `title`      | `string`                  | nein³   | Display-Name. Alias: `label`.                              |
| `waypoints`  | `Location[]`              | **ja**  | Geordnete Knoten. Mind. 2; sonst wird die Route gedroppt.  |
| `color`      | `string` (HTML-Hex)       | nein    | Linienfarbe. Default `#ef4444`.                            |
| `width`      | `integer` (Pixel)         | nein    | Strichbreite. Default 3.                                   |

**Wichtig:** Routes sind **Luftlinien** zwischen Waypoints, kein Straßen-Routing.

### 2.4 View

| Feld     | Typ        | Pflicht | Bedeutung                                                                   |
|----------|------------|---------|-----------------------------------------------------------------------------|
| `place`  | `string`   | nein    | Center-Ortsname (Geocoding).                                                |
| `lat`    | `number`   | nein    | Center-Latitude.                                                            |
| `lon`    | `number`   | nein    | Center-Longitude.                                                           |
| `zoom`   | `integer`  | nein    | OSM-Zoom-Level (0=Welt, 19=Detail).                                         |

Fehlt der View-Block (oder kann der Center nicht aufgelöst werden), zoomt der Renderer auf die Bounding-Box aller gerenderten Features. Sind auch keine Features renderbar: Welt-Übersicht.

### 2.5 Top-Level

| Feld       | Typ           | Pflicht | Bedeutung                                          |
|------------|---------------|---------|----------------------------------------------------|
| `kind`     | `"map"`       | ja      | Dispatcher-Erkennung.                              |
| `view`     | `View`        | nein    | Initiale Karten-Position + Zoom.                   |
| `markers`  | `Marker[]`    | nein    | Punkt-Features.                                    |
| `areas`    | `Area[]`      | nein    | Polygon-Features.                                  |
| `routes`   | `Route[]`     | nein    | Polylinien-Features.                               |

Unbekannte Top-Level-Keys bleiben in `doc.extra` und werden beim Schreiben verbatim re-emittiert (gleiches Pattern wie `graph`/`records`).

---

## 3. On-Disk-Formate

### 3.1 JSON

```json
{
  "$meta": { "kind": "map" },
  "view": { "place": "Hamburg", "zoom": 11 },
  "markers": [
    { "name": "altona", "title": "Altona",
      "place": "Hamburg Altona, Germany",
      "color": "#3b82f6",
      "description": "Stadtteil im Westen" },
    { "name": "stpauli", "title": "St. Pauli",
      "lat": 53.5570, "lon": 9.9650 }
  ],
  "areas": [
    { "name": "hamburg", "title": "Hamburg",
      "points": [
        { "lat": 53.60, "lon": 9.70 },
        { "lat": 53.60, "lon": 10.30 },
        { "lat": 53.40, "lon": 10.30 },
        { "lat": 53.40, "lon": 9.70 }
      ],
      "color": "#10b981",
      "fillOpacity": 0.15 }
  ],
  "routes": [
    { "name": "hh-berlin", "title": "Hamburg → Berlin",
      "waypoints": [
        { "place": "Hamburg" },
        { "place": "Berlin" }
      ],
      "color": "#ef4444", "width": 4 }
  ]
}
```

### 3.2 YAML

```yaml
$meta:
  kind: map
view:
  place: Hamburg
  zoom: 11
markers:
  - name: altona
    title: Altona
    place: "Hamburg Altona, Germany"
    color: "#3b82f6"
    description: Stadtteil im Westen
  - name: stpauli
    title: St. Pauli
    lat: 53.5570
    lon: 9.9650
areas:
  - name: hamburg
    title: Hamburg
    points:
      - { lat: 53.60, lon: 9.70 }
      - { lat: 53.60, lon: 10.30 }
      - { lat: 53.40, lon: 10.30 }
      - { lat: 53.40, lon: 9.70 }
    color: "#10b981"
    fillOpacity: 0.15
routes:
  - name: hh-berlin
    title: "Hamburg → Berlin"
    waypoints:
      - place: Hamburg
      - place: Berlin
    color: "#ef4444"
    width: 4
```

### 3.3 Markdown

**Bewusst nicht unterstützt.** Markdown-Bodies mit `kind: map` werden vom Codec abgelehnt; das Web-UI bietet nur den Raw-Editor an. Begründung siehe §1.

---

## 4. Server-Pfad

Wie list/tree/records: **kein eigener Endpoint für das Document**, kein server-seitiger Map-Parser. Editor lädt via `GET /documents/{id}`, parsed im Browser, schreibt via `PUT /documents/{id}` zurück.

**Geocoding-Endpoint:** `GET /brain/{tenant}/geocode?q=<query>`. Implementiert von `GeocodeService` (vance-brain), der Nominatim aufruft und Ergebnisse in-memory cached. Antwort: `GeocodeResult { lat, lon, displayName }` oder 404 wenn nicht auflösbar.

**Nominatim-Policy-Compliance:**
- Dedizierter User-Agent inkl. `vance.geocode.contact`-Setting (Standard `contact@vance.local`).
- Ein Request pro eindeutiger Anfrage; Wiederholungen treffen den Process-weiten Cache.
- Read-Timeout 10 s; Fehler werden nicht gecached.
- Mongo-Persistierung des Caches ist v2 (siehe §6).

---

## 5. Web-UI

### 5.1 Editor-Aktivierung (Cortex)

- **`kind === 'map'`** + Format ∈ {json, yaml} → Tabs `Map` (Default, read-only) / `Raw` (CodeEditor).
- Markdown-Body → nur `Raw`.

Bearbeitung des Inhalts läuft im v1 ausschließlich über den Raw-Editor (LLM oder manuell). Interaktive Drag-/Draw-Editierung ist v2 (siehe §6).

### 5.2 Inline + Embedded

`<MapView>` hat einen `mode`-Prop (`editor` | `inline` | `embedded`). Für v1 sind alle drei Modi read-only — die Geometrien werden dargestellt, der User kann pannen und zoomen, aber nichts editieren.

- **Inline** (` ```map` Fence im Chat): `content`-Prop trägt den Body. Format-Erkennung: erstes Non-Whitespace-Char `{` → JSON, sonst → YAML. Fehlschläge fallen still auf leere Karte zurück (mit `console.warn`).
- **Embedded** (`vance:`-Link auf ein map-Document): `document.inlineText` wird mit der Document-MimeType geparst.

Höhe ist mode-abhängig — Editor 65 vh / min 420 px, Embedded 50 vh / min 22 rem, Inline 22 rem / min 16 rem.

### 5.3 Library

**Leaflet** (`leaflet@1.x`, BSD-2, Vue-3-kompatibel, ~150 KB minified, MapView-Chunk inkl. eigenem Code 154 KB):
- Pan/Zoom built-in.
- Marker, Polygon, Polyline mit Popups + Tooltips.
- Tile-Layer einbinden via `L.tileLayer(url, { attribution })`.
- Keine Vue-Wrapper-Library — `L.map()` wird direkt auf einen `<div ref>` gelegt, Cleanup in `onBeforeUnmount`.

### 5.4 Tile-Provider

Standard: OpenStreetMap (`https://tile.openstreetmap.org/{z}/{x}/{y}.png` + `© OpenStreetMap contributors`). Erlaubt für browserbasiertes, interaktives Single-User-Viewing — die Last verteilt sich über Client-IPs (vgl. §5.5).

Override pro Tenant/Projekt:
- `maps.tile.url` — Tile-URL-Template mit `{z}/{x}/{y}`-Placeholdern.
- `maps.tile.attribution` — HTML-Snippet, das Leaflet als Attribution rendert.

Cascade: Projekt → `_vance` Tenant-Default → Hardcoded-OSM-Defaults im Frontend. Storage: über `SettingService.getStringValueCascade(tenant, projectId, null, key)`.

**Delivery zum Browser:** `GET /brain/{tenant}/settings/cascade?projectId=X&key=maps.tile.url&key=maps.tile.attribution` (vgl. `SettingsCascadeController`). Whitelist im Backend (`PUBLIC_CASCADE_KEYS`) verhindert, dass der Endpoint generisch wird. Frontend cached die Antwort pro `projectId` (`platform/projectSettings.ts`), `MapView` lädt die Config in `onMounted` async vor dem Leaflet-Boot — beim Projekt-Wechsel kommen frische Settings ohne Re-Login.

**Warum nicht via Cookie?** Das `vance_data`-Cookie wird beim Login geminted und kann einem Projekt-Wechsel innerhalb der Session nicht folgen. Das Cookie trägt ohnehin nur noch Authentifizierungs-Fakten; die user-scoped Einstellungen (`webui.*` plus `chat.language`) kommen aus `GET /me` ([web-ui](web-ui.md)).

### 5.5 OSM-Tile-Usage-Policy

[`https://operations.osmfoundation.org/policies/tiles/`](https://operations.osmfoundation.org/policies/tiles/) — wir erfüllen:

| Pflicht | Erfüllung |
|---|---|
| Unique User-Agent | Browser-UA / WKWebView-UA — kein generischer Lib-Default |
| Valid Referer | Browser/WKWebView sendet Referer auf Vancetope-Domain |
| HTTP-Caching ≥ 7 Tage | Browser respektiert Tile-Server-Header |
| Kein Prefetching | Leaflet lädt nur Viewport-Tiles |
| Attribution | Im Renderer hartcodiert eingehängt |

Für sehr große, kommerzielle Deployments empfiehlt die Policy einen eigenen Tile-Provider — der `maps.tile.url`-Setting ist genau dafür da.

### 5.6 Komponente

`<MapView>` (`packages/vance-face/src/document/MapView.vue`):

- Bekommt `mode`, `doc` (editor mode), `content`+`meta` (inline) oder `document` (embedded).
- Mountet Leaflet einmal in `onMounted`, räumt auf in `onBeforeUnmount`.
- `watch(resolvedDoc)` triggert `redraw()` bei Doc-Wechsel.
- `redraw()` läuft asynchron (für Geocoding); `renderToken` schützt vor Race zwischen rechnenden Resolutions und Doc-Wechsel.
- Marker mit `color` → `L.circleMarker`. Ohne Color → klassisches Sprite-Icon.
- Unauflösbare `place`-Einträge landen in `unresolved`-Ref und werden unter der Karte als Warnung gelistet ("Could not resolve location for: …").

### 5.7 Geocoding-Flow

1. Parser ergibt Locations mit `place` und/oder `lat`/`lon`.
2. `resolveLocation(loc)` prüft erst `hasCoords` → Koords direkt zurück. Sonst `needsGeocode` → `geocodePlace(place)` aufrufen.
3. `geocodePlace` cached in-memory pro Seite über `Map<query, Promise<GeocodeResult|null>>`. Erste Anfrage löst einen `GET /brain/{tenant}/geocode?q=…` aus, weitere Anfragen warten auf dasselbe Promise.
4. Backend cached weiter im `GeocodeService` (in-memory, prozess-weit) — kein Mongo, kein TTL.

---

## 6. Future (v2+)

### 6.1 Interaktives Editing
- Marker per Klick setzen / verschieben.
- Polygone per Klick-Sequenz zeichnen.
- Wegpunkte per Drag re-ordnen.
- LLM-Tools (`kind-map-tools`-Manual) für `marker_add`/`marker_remove`/`marker_set_position`.

### 6.2 Persistenter Geocode-Cache
Mongo-Collection `geocode_cache` mit TTL-Index. Verhindert Re-Lookups nach Brain-Restart und teilt Cache über mehrere Pods im Cluster.

### 6.3 Straßen-Routing
Eigener `RoutingService` mit OSRM-Backend (oder Drittprovider). Routes bekommen eine `mode: straight | road`-Flag; default bleibt `straight`. Optional `roadDetail`-Feld für die expandierten Polylinien-Punkte (gecached).

### 6.4 GeoJSON-Import/Export
Frontend-Action im Editor: GeoJSON-File hochladen, in das `kind: map`-Schema konvertieren. Export umgekehrt.

### 6.5 Layer-Management
Mehrere Tile-Layer, Layer-Toggle (Marker an/aus, Areas an/aus). v1 zeichnet alles in **einer** Feature-Group.

### 6.6 Mindeste Pflicht-Felder
Schema-Validierung mit hartem Throw (statt silent-drop) bei: leerem Marker-Name, ungültiger Latitude (>90), Polygon mit < 3 Punkten, Route mit < 2 Punkten. v1 dropped silently; v2 logged + UI-Hinweis.

---

## 7. Offene Punkte

- **Position fester Marker-Icons:** v1 nutzt für nicht-gefärbte Marker das Leaflet-Default-Sprite. Das hat im Bundler/Vite-Setup gelegentlich Pfad-Probleme (`marker-icon-2x.png`). Falls das auftaucht: per `L.Icon.Default.mergeOptions({...})` auf base64 / CDN umstellen.
- **Marker-Cluster** bei vielen Punkten (>50). Leaflet-Plugin `markercluster` ist Standard, aber zusätzliche Dependency — erst einbauen wenn ein realer Use-Case auftaucht.
- **Nominatim-Rate-Limit-Schutz:** v1 hat keinen serverseitigen Rate-Limiter über den User. Bei Missbrauch (LLM, das hundert `place`-Marker pro Sekunde generiert) wird Nominatim uns blocken bevor wir es merken. v2 sollte einen einfachen `Semaphore(1)` über den Service legen (Sequenzialisierung) plus Cap "max N upstream calls per minute pro Tenant".
- **`description`-Format:** v1 ist Plain-Text mit HTML-Escape. Markdown-Support im Popup wäre nett, ist aber XSS-relevant (auch wenn dompurify das könnte) — bleibt erstmal Text.
