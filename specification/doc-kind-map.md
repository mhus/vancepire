# Vancetope — Document Kind `map`

> Specifies the **`map` payload** for documents that carry geospatial features — markers (points), areas (polygons) and routes (polylines). Rendered in the web UI with Leaflet on top of OpenStreetMap tiles by default. JSON and YAML only on disk; markdown is intentionally **not** supported.
> See also: [doc-kind-graph](doc-kind-graph.md) | [web-ui](web-ui.md)

---

## 1. Purpose

Use cases: travel planning, district/location maps, simple geographic overviews (office sites, conference locations), route overviews for reports. **Not** a GIS tool — no contour lines, no layer management, no real-time tracks.

**Design principle:** three feature types suffice for 95 % of the "I want a map with a few points" use cases:

- **Marker** — a single point with optional title, color, description.
- **Area** — a closed polygon (city boundary, region, zone).
- **Route** — a line through an ordered list of waypoints. **As the crow flies**, no road routing.

Locations are **dual-shape**: every position can be given either as `place: "<place name>"` (LLM-friendly, geocoded server-side via Nominatim) or as `lat: X, lon: Y` (unambiguous). If both are set, the explicit coordinates win.

**What this spec determines:**
- Three feature models (marker, area, route) with a shared location sub-model.
- View block for the initial map position + zoom level.
- Format mapping JSON and YAML — no markdown.
- Geocoding contract: `place` is resolved via `GET /brain/{tenant}/geocode?q=<name>`, caching on the server.
- Tile provider configuration via the settings `maps.tile.url` + `maps.tile.attribution` (tenant cascade).
- Web UI renderer with Leaflet.

**What it does not determine:**
- Markdown form. Deliberately out — as with `graph` a textual form would be unwieldy and round-trip fragile.
- Road routing. Routes are pure polylines between waypoints. Real routing would require OSRM or similar; v2.
- Layer management, cluster markers, heatmaps, GeoJSON import. Out of scope.
- Interactive editing in v1 — the renderer is read-only. Editing runs via the raw code tab or via LLM tools (see the `kind-map-tools` manual, v2).

---

## 2. Schema

### 2.1 Marker

| Field         | Type                 | Required | Meaning                                                                |
|---------------|----------------------|---------|------------------------------------------------------------------------|
| `name`        | `string`             | no²     | Technical unique identifier. Stable — identity key.                    |
| `title`       | `string`             | no³     | Display name (tooltip, popup header). Alias: `label`.                  |
| `place`       | `string`             | no¹     | Free-text place name for geocoding (e.g. `"Hamburg Altona, Germany"`). |
| `lat`         | `number` (WGS84)     | no¹     | Latitude (-90 … 90).                                                   |
| `lon`         | `number` (WGS84)     | no¹     | Longitude (-180 … 180).                                                |
| `color`       | `string` (HTML hex)  | no      | Marker color (`#3b82f6` etc.). Activates the `circleMarker` variant.   |
| `description` | `string`             | no      | Popup body, single-line text.                                          |

¹ Either `place` OR `lat`+`lon` must be set. If both are present, the coordinates win. Markers without a position are discarded by the parser.
² If `name` is missing, the codec derives it from the slugified `title` (`"Hamburg Altona"` → `"hamburg-altona"`); if the title is also missing, it assigns `marker_<index>`. This way LLM outputs that write only a `label` survive.
³ `label` is accepted as an alias for `title` — that is the field name that an LLM intuitively chooses for "display label". On conflict `title` wins. On disk `title` is always written on re-serialization.

### 2.2 Area

| Field          | Type                      | Required | Meaning                                                    |
|----------------|---------------------------|---------|------------------------------------------------------------|
| `name`         | `string`                  | no²     | Technical unique identifier.                               |
| `title`        | `string`                  | no³     | Display name (tooltip, popup). Alias: `label`.             |
| `points`       | `Location[]`              | **yes** | Ring vertices. At least 3 points; otherwise the area is dropped. |
| `color`        | `string` (HTML hex)       | no      | Border + fill color. Default `#3b82f6`.                    |
| `fillOpacity`  | `number` (0…1)            | no      | Default 0.2.                                               |

`points` entries are objects with `place` OR `lat`/`lon` (the same rules as for the marker, see §2.1).

### 2.3 Route

| Field        | Type                      | Required | Meaning                                                    |
|--------------|---------------------------|---------|------------------------------------------------------------|
| `name`       | `string`                  | no²     | Technical unique identifier.                               |
| `title`      | `string`                  | no³     | Display name. Alias: `label`.                              |
| `waypoints`  | `Location[]`              | **yes** | Ordered nodes. At least 2; otherwise the route is dropped. |
| `color`      | `string` (HTML hex)       | no      | Line color. Default `#ef4444`.                             |
| `width`      | `integer` (pixels)        | no      | Stroke width. Default 3.                                   |

**Important:** routes are **straight lines** between waypoints, no road routing.

### 2.4 View

| Field    | Type       | Required | Meaning                                                                     |
|----------|------------|---------|-----------------------------------------------------------------------------|
| `place`  | `string`   | no      | Center place name (geocoding).                                              |
| `lat`    | `number`   | no      | Center latitude.                                                            |
| `lon`    | `number`   | no      | Center longitude.                                                           |
| `zoom`   | `integer`  | no      | OSM zoom level (0=world, 19=detail).                                        |

If the view block is missing (or the center cannot be resolved), the renderer zooms to the bounding box of all rendered features. If no features are renderable either: world overview.

### 2.5 Top level

| Field      | Type          | Required | Meaning                                            |
|------------|---------------|---------|----------------------------------------------------|
| `kind`     | `"map"`       | yes     | Dispatcher detection.                              |
| `view`     | `View`        | no      | Initial map position + zoom.                       |
| `markers`  | `Marker[]`    | no      | Point features.                                    |
| `areas`    | `Area[]`      | no      | Polygon features.                                  |
| `routes`   | `Route[]`     | no      | Polyline features.                                 |

Unknown top-level keys stay in `doc.extra` and are re-emitted verbatim on writing (the same pattern as `graph`/`records`).

---

## 3. On-disk formats

### 3.1 JSON

```json
{
  "$meta": { "kind": "map" },
  "view": { "place": "Hamburg", "zoom": 11 },
  "markers": [
    { "name": "altona", "title": "Altona",
      "place": "Hamburg Altona, Germany",
      "color": "#3b82f6",
      "description": "District in the west" },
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
    description: District in the west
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

**Deliberately not supported.** Markdown bodies with `kind: map` are rejected by the codec; the web UI offers only the raw editor. Rationale see §1.

---

## 4. Server path

Like list/tree/records: **no endpoint of its own for the document**, no server-side map parser. The editor loads via `GET /documents/{id}`, parses in the browser, writes back via `PUT /documents/{id}`.

**Geocoding endpoint:** `GET /brain/{tenant}/geocode?q=<query>`. Implemented by `GeocodeService` (vance-brain), which calls Nominatim and caches results in memory. Response: `GeocodeResult { lat, lon, displayName }` or 404 if it cannot be resolved.

**Nominatim policy compliance:**
- Dedicated user agent including the `vance.geocode.contact` setting (default `contact@vance.local`).
- One request per unique query; repetitions hit the process-wide cache.
- Read timeout 10 s; errors are not cached.
- Mongo persistence of the cache is v2 (see §6).

---

## 5. Web UI

### 5.1 Editor activation (Cortex)

- **`kind === 'map'`** + format ∈ {json, yaml} → tabs `Map` (default, read-only) / `Raw` (CodeEditor).
- Markdown body → `Raw` only.

Editing of the content runs exclusively via the raw editor in v1 (LLM or manual). Interactive drag/draw editing is v2 (see §6).

### 5.2 Inline + embedded

`<MapView>` has a `mode` prop (`editor` | `inline` | `embedded`). For v1 all three modes are read-only — the geometries are displayed, the user can pan and zoom, but edit nothing.

- **Inline** (a ` ```map` fence in the chat): the `content` prop carries the body. Format detection: first non-whitespace char `{` → JSON, otherwise → YAML. Failures silently fall back to an empty map (with `console.warn`).
- **Embedded** (a `vance:` link to a map document): `document.inlineText` is parsed with the document MIME type.

The height depends on the mode — editor 65 vh / min 420 px, embedded 50 vh / min 22 rem, inline 22 rem / min 16 rem.

### 5.3 Library

**Leaflet** (`leaflet@1.x`, BSD-2, Vue-3-compatible, ~150 KB minified, MapView chunk including its own code 154 KB):
- Pan/zoom built in.
- Marker, polygon, polyline with popups + tooltips.
- Include the tile layer via `L.tileLayer(url, { attribution })`.
- No Vue wrapper library — `L.map()` is put directly on a `<div ref>`, cleanup in `onBeforeUnmount`.

### 5.4 Tile provider

Default: OpenStreetMap (`https://tile.openstreetmap.org/{z}/{x}/{y}.png` + `© OpenStreetMap contributors`). Allowed for browser-based, interactive single-user viewing — the load is spread over client IPs (cf. §5.5).

Override per tenant/project:
- `maps.tile.url` — tile URL template with `{z}/{x}/{y}` placeholders.
- `maps.tile.attribution` — an HTML snippet that Leaflet renders as attribution.

Cascade: project → `_vance` tenant default → hardcoded OSM defaults in the frontend. Storage: via `SettingService.getStringValueCascade(tenant, projectId, null, key)`.

**Delivery to the browser:** `GET /brain/{tenant}/settings/cascade?projectId=X&key=maps.tile.url&key=maps.tile.attribution` (cf. `SettingsCascadeController`). A whitelist in the backend (`PUBLIC_CASCADE_KEYS`) prevents the endpoint from becoming generic. The frontend caches the answer per `projectId` (`platform/projectSettings.ts`), `MapView` loads the config in `onMounted` asynchronously before the Leaflet boot — on project switch fresh settings arrive without re-login.

**Why not via cookie?** The `vance_data` cookie is minted at login and cannot follow a project switch within the session. The cookie carries only authentication facts anyway; the user-scoped settings (`webui.*` plus `chat.language`) come from `GET /me` ([web-ui](web-ui.md)).

### 5.5 OSM tile usage policy

[`https://operations.osmfoundation.org/policies/tiles/`](https://operations.osmfoundation.org/policies/tiles/) — we comply with:

| Obligation | Fulfilment |
|---|---|
| Unique user agent | Browser UA / WKWebView UA — no generic library default |
| Valid referer | Browser/WKWebView sends a referer on the Vancetope domain |
| HTTP caching ≥ 7 days | The browser respects tile server headers |
| No prefetching | Leaflet loads only viewport tiles |
| Attribution | Hardcoded into the renderer |

For very large, commercial deployments the policy recommends a tile provider of one's own — the `maps.tile.url` setting is there for exactly that.

### 5.6 Component

`<MapView>` (`packages/vance-face/src/document/MapView.vue`):

- Gets `mode`, `doc` (editor mode), `content`+`meta` (inline) or `document` (embedded).
- Mounts Leaflet once in `onMounted`, cleans up in `onBeforeUnmount`.
- `watch(resolvedDoc)` triggers `redraw()` on doc change.
- `redraw()` runs asynchronously (for geocoding); `renderToken` protects against a race between computing resolutions and a doc change.
- Marker with `color` → `L.circleMarker`. Without color → classic sprite icon.
- Unresolvable `place` entries land in the `unresolved` ref and are listed below the map as a warning ("Could not resolve location for: …").

### 5.7 Geocoding flow

1. The parser yields locations with `place` and/or `lat`/`lon`.
2. `resolveLocation(loc)` first checks `hasCoords` → return the coordinates directly. Otherwise `needsGeocode` → call `geocodePlace(place)`.
3. `geocodePlace` caches in memory per page via `Map<query, Promise<GeocodeResult|null>>`. The first request triggers a `GET /brain/{tenant}/geocode?q=…`, further requests wait for the same promise.
4. The backend caches further in the `GeocodeService` (in-memory, process-wide) — no Mongo, no TTL.

---

## 6. Future (v2+)

### 6.1 Interactive editing
- Set / move markers by click.
- Draw polygons by click sequence.
- Re-order waypoints by drag.
- LLM tools (`kind-map-tools` manual) for `marker_add`/`marker_remove`/`marker_set_position`.

### 6.2 Persistent geocode cache
A Mongo collection `geocode_cache` with a TTL index. Prevents re-lookups after a brain restart and shares the cache across several pods in the cluster.

### 6.3 Road routing
A `RoutingService` of its own with an OSRM backend (or a third-party provider). Routes get a `mode: straight | road` flag; the default stays `straight`. Optional `roadDetail` field for the expanded polyline points (cached).

### 6.4 GeoJSON import/export
Frontend action in the editor: upload a GeoJSON file, convert into the `kind: map` schema. Export the other way round.

### 6.5 Layer management
Several tile layers, layer toggle (markers on/off, areas on/off). v1 draws everything in **one** feature group.

### 6.6 Minimum mandatory fields
Schema validation with a hard throw (instead of a silent drop) on: empty marker name, invalid latitude (>90), polygon with < 3 points, route with < 2 points. v1 drops silently; v2 logs + UI hint.

---

## 7. Open points

- **Position of fixed marker icons:** v1 uses the Leaflet default sprite for non-colored markers. In the bundler/Vite setup this occasionally has path problems (`marker-icon-2x.png`). If that appears: switch to base64 / CDN via `L.Icon.Default.mergeOptions({...})`.
- **Marker cluster** for many points (>50). The Leaflet plugin `markercluster` is standard, but an additional dependency — build in only when a real use case appears.
- **Nominatim rate-limit protection:** v1 has no server-side rate limiter per user. In case of abuse (an LLM generating a hundred `place` markers per second) Nominatim will block us before we notice. v2 should put a simple `Semaphore(1)` over the service (sequentialization) plus a cap "max N upstream calls per minute per tenant".
- **`description` format:** v1 is plain text with HTML escape. Markdown support in the popup would be nice, but is XSS-relevant (even if dompurify could do it) — stays text for now.
