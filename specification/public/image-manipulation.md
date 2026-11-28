# Vancetope — Image Manipulation Tools

> Pure-Java Bildbearbeitung auf bereits existierenden Document-Assets. Ergänzt [Fenchurch](fenchurch-service.md): wo Fenchurch ein **neues** Bild erzeugt, manipulieren diese Tools ein **bestehendes**. Implementiert als `ImageManipulationService` + Tool-Set in `vance-brain`, parallel zu Fenchurchs Aufbau, aber ohne LLM-/Provider-Schicht — die gesamte Verarbeitung läuft lokal im Pod über die [Scrimage](https://sksamuel.github.io/scrimage/)-Library.
>
> Sieben Tools sind im Default-Tool-Inventar jeder Engine: `image_crop`, `image_resize`, `image_rotate`, `image_flip`, `image_adjust`, `image_filter`, `image_auto_enhance`. Schreibziel ist immer ein Document-Pfad — beim Überschreiben greift automatisch das Document-Versioning, so dass jede Manipulation eine wiederherstellbare Vorgängerversion hinterlässt.
>
> Siehe auch: [fenchurch-service](fenchurch-service.md) | [document-versioning](document-versioning.md) | [settings-system](settings-system.md) | [user-progress-channel](user-progress-channel.md)

---

## 1. Zweck & Abgrenzung

**Problem.** Fenchurch liefert frische Bilder. Sobald sie im Document-Store liegen, braucht Vancetope einen genauso sauberen Pfad, um sie zu **bearbeiten** — und zwar deterministisch, schnell, ohne externen API-Aufruf und ohne dass der LLM dafür Python-Code schreiben oder ein externes Tool bemühen muss. Typische Cases:

- Chat-User: "Crop das Bild auf den oberen linken Quadranten", "Mach das schwarz-weiß", "Vergrößer das auf 1920×1080".
- Magrathea-Workflows: Bild-Asset normalisieren (Thumbnails generieren, einheitliche Aspect-Ratio), bevor es ins finale Dokument geht.
- Document-Pipelines: Auto-Enhance einlesener Foto-Scans, Rotation per EXIF-Hint, Filter-Pass für Stil-Konsistenz.

Bildmanipulation ist genau wie Bildgenerierung **ein Single-Shot-Vorgang** ohne Multi-Turn-Reasoning. Worker-Engine wäre Overkill. Das Pattern folgt exakt Fenchurchs Architektur: ein Spring-`@Service`, der von einer Tool-Klasse gerufen wird, sync, blockierend, mit Heartbeats über [PROCESS_PROGRESS](user-progress-channel.md) für längere Operationen.

**Lösung.** Drei Bausteine:

- `ImageManipulationService` — der eine Einstiegspunkt. Eine Methode pro Tool. Macht Load → Op → Write inkl. Quota-light (Counter), Limit-Check, Format-Inferenz, Heartbeats.
- `ImageManipulationTools` — sieben Tool-Klassen, jede ein dünner Wrapper um eine Service-Methode (gleicher Stil wie `ImageGenerateTool`).
- Manuals (folgt nach Implementierung) — erklären dem LLM, *wann* welches Tool greift und *welche* Parameter sich lohnen.

**Was es nicht ist:**

- **Kein neuer Bildgenerator.** Wenn nichts da ist, ruft der LLM `image_generate` (Fenchurch). Diese Tools brauchen einen Document-Pfad als Eingabe.
- **Kein WebP-/HEIC-Support.** Pure Java über `javax.imageio` — PNG, JPEG, GIF, BMP. WebP würde `scrimage-webp` mit libwebp-JNI bedeuten; das ist Day 1 **explizit ausgeschlossen**, weil es das Pod-Image an glibc bindet und die Build-Komplexität nicht trägt. WebP-Input wird mit einem klaren `format_unsupported`-Fehler abgelehnt.
- **Kein AI-Enhancement / Upscaling / Restoration.** Auto-Enhance ist klassisch (Histogram-Stretch + Gamma + Sättigung), kein ML. Wenn später echtes AI-Upscaling gewünscht ist, kommt das als separates Tool (`image_enhance_ai`) mit Provider-Call — getrennte Kostenklasse, getrennte Quota.
- **Kein Inpainting / Outpainting / Variation.** Das gehört konzeptionell zu Fenchurch (siehe dort §1 — als Erweiterungspfad reserviert).
- **Kein Batch-Tool.** Mehrere Manipulationen in einem Call → mehrere Tool-Calls. Marvin / Magrathea parallelisieren über Lanes, nicht über Sammel-APIs.
- **Keine Format-Konvertierung als eigenes Tool.** Output-Format folgt Input. Wer JPEG → PNG will, generiert es neu (Fenchurch) oder kopiert über `document_copy`.
- **Kein Watermark / Annotation v1.** Mit Scrimage einfach nachrüstbar; v1 trotzdem nicht im Inventar.

---

## 2. Architektur

```
┌─ Engine (Arthur / Eddie / Marvin-Worker / …) ─────────────────────┐
│                                                                   │
│  Tool-Call image_crop({path, x, y, width, height})                │
│       │                                                           │
│       ▼                                                           │
│  ImageCropTool ─── delegate ───┐                                  │
│                                 │                                 │
└─────────────────────────────────┼─────────────────────────────────┘
                                  ▼
┌─ ImageManipulationService (per Pod) ──────────────────────────────┐
│                                                                   │
│  1. validate request (path exists, params well-formed)            │
│  2. resolve source DocumentDocument via DocumentService           │
│  3. ensure mimeType ∈ {png, jpeg, gif, bmp}                       │
│  4. read bytes (StorageService.read), enforce maxInputBytes       │
│  5. ImmutableImage.loader().fromBytes(bytes)                      │
│  6. ProgressEmitter.emitStatus(WAITING, "Cropping image …")       │
│  7. start heartbeat scheduler (every 2 s)                         │
│  8. apply operation (Scrimage call)                               │
│  9. enforce maxOutputDimension                                    │
│ 10. encode to outputFormat (= inputFormat)                        │
│ 11. write via DocumentService.createOrReplaceBinary               │
│       → triggers document-versioning archive-on-write             │
│ 12. cancel heartbeat                                              │
│ 13. record metric vance.image.tools.calls{tool, outcome}          │
│ 14. return ToolResult { path, mimeType, width, height, sizeBytes }│
│                                                                   │
└───────────────────────────────────────────────────────────────────┘
                                  │
                                  ▼
                  DocumentDocument(path, mime, dimensions)
                                  │
                                  ▼
          Web-/Foot-/Mobile-UI sieht die neue Version sofort,
          Vorgängerversion liegt in document_archives.
```

Pure Java, keine Provider-Schicht. Es gibt keinen `ImageManipulationProvider`, weil es keine Anbieter-Wahl gibt — Scrimage ist die einzige Implementierung. Wenn das Feature einmal mehr Filter braucht, kommen sie als Methoden in den Service, nicht als neuer Provider.

---

## 3. Library & Dependencies

Genau zwei Artefakte in `vance-brain/pom.xml`:

```xml
<dependency>
    <groupId>com.sksamuel.scrimage</groupId>
    <artifactId>scrimage-core</artifactId>
    <version>4.x.x</version>
</dependency>
<dependency>
    <groupId>com.sksamuel.scrimage</groupId>
    <artifactId>scrimage-filters</artifactId>
    <version>4.x.x</version>
</dependency>
```

**Explizit ausgeschlossen:**

- `scrimage-webp` — bringt libwebp als JNI-Binary. Kein Bedarf v1, würde Pod-Build-Image an glibc binden.
- `scrimage-formats-extra` — bringt zusätzliche Reader, die wir nicht brauchen.
- `scrimage-scala_*` — Scala-Modul; wir sind Pure-Java.

Begründung in einem Satz: **Pod-Images bleiben glibc-frei und Native-lib-frei**. Wenn WebP irgendwann zum Need wird, ist das ein bewusster Schritt mit Diskussion über Base-Image, nicht ein Drive-by.

Scrimage-`core` seit Major-Version 4 ist reines Java, keine Scala-Runtime im Klassenpfad. `ImmutableImage`-API passt zum Vancetope-Pattern *load → transform → write* — jede Operation gibt ein neues `ImmutableImage` zurück, keine versteckte Mutation auf einer geteilten `BufferedImage`-Instanz.

---

## 4. Tool-API

Alle sieben Tools sind im Default-Tool-Inventar, ohne Recipe-Whitelist.

Gemeinsame Felder, die jedes Tool hat:

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `path` | string | ✓ | Source-Document-Pfad. Muss existieren, MIME muss ∈ {png, jpeg, gif, bmp} sein. |
| `targetPath` | string | ✗ | Wenn gesetzt und `≠ path`: Ergebnis wird als **neues** Document unter `targetPath` geschrieben (kein Archive der Source). Wenn `null` oder `== path`: Source wird überschrieben, Document-Versioning archiviert die alte Fassung. |

Erfolgs-Response für **jedes** Tool (uniform):

```json
{
  "path": "images/cat.png",
  "mimeType": "image/png",
  "width": 800,
  "height": 600,
  "sizeBytes": 412104,
  "durationMs": 184
}
```

Fehler-Response (typisierte Map, kein Throw — gleicher Stil wie Fenchurch):

```json
{
  "error": "format_unsupported|parameter_invalid|not_an_image|source_not_found|limit_exceeded|target_blocked|processing_error",
  "message": "User-readable Erklärung",
  "retryable": false
}
```

`retryable` ist fest pro `error`-Wert. `processing_error` ist als einziger `retryable: true` (transiente IO-/Decoder-Glitches).

### 4.1 `image_crop`

Schneidet einen rechteckigen Bereich aus. Koordinaten in Pixeln, Ursprung oben links.

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `x` | int | ✓ | Linke Kante, `0 ≤ x < imageWidth`. |
| `y` | int | ✓ | Obere Kante, `0 ≤ y < imageHeight`. |
| `width` | int | ✓ | `> 0`, `x + width ≤ imageWidth`. |
| `height` | int | ✓ | `> 0`, `y + height ≤ imageHeight`. |

Implementierung: `image.subimage(x, y, width, height)`.

### 4.2 `image_resize`

Ändert die Dimensionen. Fünf Modi.

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `mode` | enum | ✗ | `exact` (Default) / `width` / `height` / `cover` / `contain`. |
| `width` | int | bedingt | Pflicht für `exact`, `width`, `cover`, `contain`. |
| `height` | int | bedingt | Pflicht für `exact`, `height`, `cover`, `contain`. |
| `background` | string | ✗ | Nur für `contain`: Hex-Farbe für Padding, z.B. `#ffffff`. Default `#00000000` (transparent für PNG, schwarz für JPEG). |

Modus-Verhalten:

- `exact` — `image.scaleTo(w, h)`. Verzerrt, wenn Aspect-Ratio nicht passt.
- `width` — Skaliert auf `width`, Höhe proportional. `image.scaleToWidth(w)`.
- `height` — Skaliert auf `height`, Breite proportional. `image.scaleToHeight(h)`.
- `cover` — Füllt die Box, schneidet Überstand. `image.cover(w, h)`.
- `contain` — Passt in die Box, padded mit `background`. `image.fit(w, h, Color)`.

Beide Output-Dimensionen werden gegen `image.tools.max_dimension` (Default 8192) geprüft.

### 4.3 `image_rotate`

Rotation um beliebigen Winkel.

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `degrees` | number | ✓ | Drehwinkel im Uhrzeigersinn. Erlaubt: jeder Wert; für `90`/`180`/`270` nutzt der Service `image.rotateLeft()`/`.rotateRight()`/`.flip()`-Kombinationen (verlustfrei), für andere Winkel `image.rotate(Radians.fromDegrees(d), background)`. |
| `background` | string | ✗ | Hintergrundfarbe für die durch Rotation entstehende Fläche. Default `#00000000` (transparent für PNG, weiß für JPEG). |

### 4.4 `image_flip`

Spiegelung.

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `axis` | enum | ✓ | `horizontal` (links↔rechts) / `vertical` (oben↔unten). |

Implementierung: `image.flipX()` / `image.flipY()`.

### 4.5 `image_adjust`

Kombinierter Ton-/Farb-Adjust. Nur die explizit gesetzten Felder werden angewandt; nicht gesetzte Felder lassen den Kanal unverändert.

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `brightness` | number | ✗ | `-1.0 … +1.0`. `0` = neutral. `+0.2` ≈ deutlich heller. |
| `contrast` | number | ✗ | `-1.0 … +1.0`. `0` = neutral. |
| `saturation` | number | ✗ | `-1.0 … +1.0`. `-1.0` = grayscale, `0` = neutral, `+1.0` = sehr stark gesättigt. |
| `gamma` | number | ✗ | `0.1 … 5.0`. `1.0` = neutral. Werte `< 1.0` heller (höhere Lichter), `> 1.0` dunkler. |

Mindestens **ein** Feld muss gesetzt sein, sonst `parameter_invalid`.

Reihenfolge der Anwendung ist fix: `gamma → brightness → contrast → saturation`. Dokumentiert, damit der LLM weiß, was passiert, wenn er mehrere Werte gleichzeitig setzt.

### 4.6 `image_filter`

Dispatcher für Effekt-Filter mit eigenem Parameter-Set pro Filter.

| Feld | Typ | Pflicht | Bedeutung |
|------|-----|---------|-----------|
| `filter` | enum | ✓ | Name aus der unten gelisteten Tabelle. |
| `params` | object | ✗ | Filter-spezifische Parameter. Ohne Angabe: sinnvolle Defaults. |

Verfügbare Filter v1:

| `filter` | Params | Default-Params | Scrimage-Klasse |
|----------|--------|----------------|-----------------|
| `blur_gaussian` | `radius` (1–50) | `radius=5` | `GaussianBlurFilter` |
| `sharpen` | — | — | `SharpenFilter` |
| `grayscale` | — | — | `GrayscaleFilter` |
| `sepia` | — | — | `SepiaFilter` |
| `invert` | — | — | `InvertFilter` |
| `edge` | — | — | `EdgeFilter` |
| `emboss` | — | — | `EmbossFilter` |
| `posterize` | `levels` (2–8) | `levels=4` | `PosterizeFilter` |
| `solarize` | — | — | `SolarizeFilter` |
| `threshold` | `threshold` (0–255) | `threshold=128` | `ThresholdFilter` |

Bewusst ein Dispatcher statt zehn Tools: Skalierung über das Manual, das die Tabelle bringt, statt über die Tool-Liste — sonst zerstören wir die LLM-Kontext-Effizienz. Neue Filter werden hier hinzugefügt, ohne dass neue Tool-Klassen entstehen.

**Day-1-Abgrenzungen am Filter-Set:** kein `blur_box` (Scrimage 4.3.0 hat `BoxBlurFilter` nur im `thirdparty/jhlabs/`-Namespace, nicht in der gepflegten `com.sksamuel.scrimage.filter`-Surface — wir holen es nicht durch die JHLabs-Tür herein); kein `intensity`-Parameter für `sepia` (Scrimage's `SepiaFilter()` ist parameterfrei). Beide Lücken sind v2-Material, wenn ein User danach fragt.

### 4.7 `image_auto_enhance`

Der Zauberstab. Kein Parameter außer Source/Target.

Implementierung — siehe §5.

---

## 5. Auto-Enhance Algorithmus

Klassische Auto-Levels-Kette, deterministisch, ohne externen Call. Schrittfolge:

1. **Histogramm bauen** über alle drei RGB-Kanäle separat, 256 Bins.
2. **Perzentil-Clip** — für jeden Kanal das untere und obere `0.5 %` Pixelvolumen finden. Diese Werte sind `low`/`high`.
3. **Linear stretchen** pro Kanal: `out = clamp((in - low) * 255 / (high - low), 0, 255)`. Wenn `high - low < 8` (extrem flacher Kanal, z.B. monochromer Hintergrund): Skip für diesen Kanal, sonst entstehen Posterisierungs-Artefakte.
4. **Gamma-Correction** `0.95` — leicht heller in den Mitten, kompensiert die Wahrnehmung nach dem Stretch.
5. **Sättigung +10 %** über HSB-Konversion. Begrenzt auf `1.0`.

Implementierung: nicht Scrimage-Composite (Scrimage hat **kein** Auto-Levels), sondern Histogramm-Code auf `BufferedImage` (über `ImmutableImage.awt()`) + `image.filter(new BrightnessFilter(...))` etc. für die Sub-Steps.

Diese Kette ist absichtlich konservativ — sie macht flaue Bilder besser, lässt gute Bilder weitgehend in Ruhe. Aggressivere Pipelines (auto-WB, auto-exposure) sind v2-Material.

**Settings** (Cascade `tenant → project`, gelesen pro Call):

| Setting | Default | Bedeutung |
|---------|---------|-----------|
| `image.tools.auto_enhance.percentile_clip` | `0.005` | Perzentil-Wert für Lows/Highs. `0.0` = exakte Min/Max (riskant für Spikes), `0.02` = aggressiv. |
| `image.tools.auto_enhance.gamma` | `0.95` | Gamma-Faktor nach Stretch. `1.0` deaktiviert effektiv. |
| `image.tools.auto_enhance.saturation_boost` | `0.10` | Sättigungs-Plus. `0.0` deaktiviert. |

Eine Tenant-Setting `… = 0.0` ist genauso gültig wie eine Override-Pipeline mit aggressiveren Werten.

---

## 6. Format & Output

**Output-Format folgt Input-Format.** Eine `cat.png` bleibt PNG, eine `photo.jpeg` bleibt JPEG. Begründung: kein Tool soll als Side-Effect das MIME ändern (Document-Renderer, RAG-Index, RSS-Sniffer etc. hängen am MIME).

JPEG-Qualität: fix `0.92` (Scrimage `JpegWriter().withCompression(92)`). Konfigurierbar v2.

PNG-Encoding: PNG mit Alpha-Erhalt. Scrimage `PngWriter` Default.

GIF/BMP: read+write Roundtrip, keine Optimierung; in der Praxis selten relevant.

**Wenn der Input ein nicht-unterstütztes MIME hat** (z.B. `image/webp`, `image/heic`, `application/pdf`): `format_unsupported`-Fehler, kein Convert-Versuch. Wenn der Document-Pfad gar kein Bild ist (Plaintext, JSON, …): `not_an_image`.

---

## 7. Limits & Schutz

Alle Limits sind harte Reject-Grenzen, keine Auto-Downscales.

| Limit | Default | Setting-Key |
|-------|---------|-------------|
| Max Input-Bytes | 20 MB | `image.tools.max_input_bytes` |
| Max Input-Dimension (Breite oder Höhe) | 8192 px | `image.tools.max_input_dimension` |
| Max Output-Dimension (Breite oder Höhe) | 8192 px | `image.tools.max_output_dimension` |
| Max Output-Bytes | 30 MB | `image.tools.max_output_bytes` |

Cascade: `tenant → project`. Project-Setting darf strenger sein als Tenant, aber nicht lockerer (`SettingService`-Validierung bei Write).

Überschreitung → `limit_exceeded`-Fehler mit konkretem Limit in `message`.

Hintergrund: ein einziges 30000×30000-PNG kann mehrere GB als entpackter Pixel-Buffer fressen und den Pod-Heap killen. Die Limits sind nicht zur User-Schikane da, sondern zur Pod-Stabilität.

---

## 8. Fehlerbehandlung

Fehlerklassen sind fest und in der Tool-Response typisiert (siehe §4):

| `error` | retryable | Auslöser |
|---------|-----------|----------|
| `source_not_found` | false | `path` existiert nicht im aktuellen Projekt. |
| `not_an_image` | false | Document existiert, ist aber nicht als Bild typisiert (`mimeType` startet nicht mit `image/`). |
| `format_unsupported` | false | MIME ist Bild, aber nicht in {png, jpeg, gif, bmp}. Inkl. WebP, HEIC, SVG, TIFF. |
| `parameter_invalid` | false | Parameter-Validierung: Crop-Box außerhalb, Resize ohne Dimensionen, `image_adjust` ohne gesetztes Feld, Filter-`filter`-Enum unbekannt, etc. |
| `limit_exceeded` | false | Input zu groß, Output würde zu groß. `message` benennt das Limit. |
| `target_blocked` | false | `targetPath` zeigt auf existierendes Document mit anderem Type, oder auf einen geschützten Pfad. |
| `processing_error` | true | Decoder-Fehler, IO-Glitches, unerwartete `IOException` während Scrimage-Op. Loggen mit Stacktrace, Tool-Result anonymisiert. |

`retryable: true` heißt: der LLM darf ohne Rückfrage einen zweiten Versuch starten. `false` heißt: Plan ändern, nicht stur wiederholen.

---

## 9. Service-Architektur

`ImageManipulationService` lebt in `vance-brain/src/main/java/de/mhus/vance/brain/image/`. Eine Methode pro Tool, gemeinsame Schritte in einem `executeOp(...)`-Helper:

```java
@Service
public class ImageManipulationService {

    public ToolResult crop(CropRequest req, ToolContext ctx) {
        return executeOp(req.path(), req.targetPath(), ctx, "crop",
            img -> img.subimage(req.x(), req.y(), req.width(), req.height()));
    }

    public ToolResult resize(ResizeRequest req, ToolContext ctx) { … }
    public ToolResult rotate(RotateRequest req, ToolContext ctx) { … }
    public ToolResult flip(FlipRequest req, ToolContext ctx) { … }
    public ToolResult adjust(AdjustRequest req, ToolContext ctx) { … }
    public ToolResult filter(FilterRequest req, ToolContext ctx) { … }
    public ToolResult autoEnhance(AutoEnhanceRequest req, ToolContext ctx) { … }

    private ToolResult executeOp(
        String sourcePath,
        @Nullable String targetPath,
        ToolContext ctx,
        String opName,
        Function<ImmutableImage, ImmutableImage> op
    ) {
        // 1. resolve source DocumentDocument
        // 2. validate mime, size, dimensions
        // 3. load ImmutableImage
        // 4. emit PROCESS_PROGRESS, start heartbeat
        // 5. apply op
        // 6. validate output dimensions/bytes
        // 7. encode to inputFormat
        // 8. write via DocumentService.createOrReplaceBinary
        // 9. cancel heartbeat, record metric
        // 10. return ToolResult
    }
}
```

Die Tool-Klassen sind Dünn-Wrapper:

```java
@Component
public class ImageCropTool implements VanceTool {
    @Override public String name() { return "image_crop"; }
    @Override public ToolResult run(Map<String, Object> args, ToolContext ctx) {
        return service.crop(CropRequest.from(args), ctx);
    }
}
```

DTOs (`CropRequest`, `ResizeRequest`, …) sind Records im selben Package; sie sind **nicht** in `vance-api`, weil sie nur Tool-internes Argument-Shape sind und nicht über das WS-Protokoll laufen.

`ImageManipulationService` ruft `DocumentService` (Datenhoheit über Documents) und `StorageService` (über `DocumentService` indirekt). Kein direkter Mongo-Zugriff. Document-Versioning kommt automatisch über den `createOrReplaceBinary`-Pfad — der Service hier braucht davon nichts zu wissen.

---

## 10. Heartbeats

Operationen unter ~500 ms sind die Regel (Crop, Flip, Adjust, kleine Resize). Resize auf 8000×8000, Gaussian Blur mit `radius=30`, Rotation um nicht-rechteckige Winkel: bis ~5 s.

Schwelle für Heartbeat-Emission: Operation startet → `ProgressEmitter.emitStatus(WAITING, "<opName> image …")` direkt. Wenn nach 2 s noch nicht fertig: alle 2 s einen weiteren Status-Heartbeat. Genau wie [Fenchurch](fenchurch-service.md) §10 — die Web-UI rendert den Spinner, ohne dass das Tool-Result fertig sein muss.

---

## 11. Metriken

Genau zwei Meter (siehe `MetricService` Convention in CLAUDE.md):

- **`vance.image.tools.calls`** — Counter. Tags: `tool` (z.B. `image_crop`, `image_filter:blur_gaussian` — für `image_filter` wird der Filter-Name als Suffix mit `:` angehängt, low-cardinality weil enum), `outcome` (`success`, `format_unsupported`, `parameter_invalid`, `not_an_image`, `source_not_found`, `limit_exceeded`, `target_blocked`, `processing_error`).
- **`vance.image.tools.duration`** — Timer. Tag: `tool` (gleicher Schema wie oben). Endet bei jedem Outcome, nicht nur Success.

Keine Pfade, keine Document-IDs, keine User-IDs als Tag — Kardinalitätsexplosion. Wenn jemand das Volumen pro Project sehen will, schreibt das Aggregations-Layer (Grafana, eigene Pipeline) das nachträglich an.

---

## 12. Settings (Cascade `tenant → project`)

| Setting-Key | Typ | Default | Bedeutung |
|-------------|-----|---------|-----------|
| `image.tools.enabled` | bool | `true` | Master-Switch. `false` → alle sieben Tools antworten mit `disabled`-Outcome (nicht in §8 als Error-Klasse, sondern als Counter-Outcome mit User-Hinweis). |
| `image.tools.max_input_bytes` | long | `20_000_000` | Siehe §7. |
| `image.tools.max_input_dimension` | int | `8192` | Siehe §7. |
| `image.tools.max_output_dimension` | int | `8192` | Siehe §7. |
| `image.tools.max_output_bytes` | long | `30_000_000` | Siehe §7. |
| `image.tools.auto_enhance.percentile_clip` | double | `0.005` | Siehe §5. |
| `image.tools.auto_enhance.gamma` | double | `0.95` | Siehe §5. |
| `image.tools.auto_enhance.saturation_boost` | double | `0.10` | Siehe §5. |

Setting-Form unter `_vance/setting_forms/image-tools.yaml` (Form-Engine wie Fenchurch-Settings — gleicher Stil wie [setting-forms](setting-forms.md)).

---

## 13. Manuals (folgt nach Implementierung)

Die Tools brauchen Manuals — knappe, geladene Erklärungen, *wann* welcher Aufruf richtig ist und welche Parameter-Größenordnungen Sinn machen. Konvention aus CLAUDE.md → Abschnitt "Prompts und Manuals":

- **Routing-Manual** `vance-brain/src/main/resources/vance-defaults/manuals/image-tools/image-manipulation.md` — listet die sieben Tools mit One-Liner-Triggern, verweist auf die Detail-Manuals.
- **Detail-Manuals** pro logischer Gruppe:
  - `image-geometry.md` — `image_crop`, `image_resize`, `image_rotate`, `image_flip`. Mit konkreten Beispielen für Aspect-Ratio-Sorgen, `cover` vs. `contain`, EXIF-Rotation-Caveats.
  - `image-color.md` — `image_adjust`, `image_auto_enhance`. Mit Hinweisen wann `image_auto_enhance` reicht und wann manueller Adjust besser ist.
  - `image-filter.md` — `image_filter`. Mit Filter-Tabelle (Wirkung + sinnvolle Parameter-Bereiche) und Anti-Beispielen ("benutze nicht `sepia` für reine Schwarz-Weiß-Konversion — nimm `grayscale`").

Prompt-Hooks in den Engine-Prompts (Arthur, Eddie, Ford) sind dann je einer pro Detail-Manual; Routing-Manual selbst muss nicht im Prompt referenziert werden, weil `manual_read('image-geometry')` direkt ansprechbar ist. Discovery (`how_do_i`) findet die Manuals automatisch.

Manuals werden geschrieben, **nachdem** die Tools implementiert sind — sonst dokumentieren wir Verhalten, das beim Build noch kippen kann.

---

## 14. Day-1-Scope-Abgrenzung

Was **nicht** in v1 ist (mit Begründung in einem Satz, damit klar ist, ob es geparkt oder verworfen ist):

- **WebP / HEIC / SVG / TIFF Read+Write** — geparkt, kommt erst mit echtem Bedarf und akzeptiertem Native-lib-Footprint.
- **Watermark / Text-Overlay** — geparkt, einfach mit Scrimage nachrüstbar, aber kein dringender Use-Case.
- **Composite (mehrere Bilder zusammenfügen)** — geparkt; Vancetope-Workflows produzieren bisher keinen Sammel-Bedarf.
- **AI-Enhancement / Upscaling / Restoration** — bewusst getrennt; eigene Tool-Familie mit Provider-Call, eigene Quota.
- **Batch-Operationen in einem Call** — verworfen; mehrere Tool-Calls hintereinander sind die richtige Granularität für LLM-Sicht.
- **Auto-EXIF-Rotation beim Read** — geparkt; wenn Foot-/Web-User Foto-Uploads anliefern, kann das mal kippen. Aktuell verlassen wir uns auf den Document-Pfad ohne Rotation-Magic.
- **Format-Convert als eigenes Tool** — verworfen; Output folgt Input, Konvertierung läuft über Regenerate (Fenchurch) oder `document_copy`.

---

## 15. Offene Punkte

- **EXIF-Erhalt.** Scrimage erhält EXIF beim Roundtrip nicht garantiert. Für reine Generated-Images egal, für User-Uploads relevant. Konkrete Entscheidung kommt, wenn das erste User-Foto durch das System läuft.
- **Animierte GIFs.** Scrimage behandelt nur den ersten Frame. Output ist statisch. Wenn das wehtut: später `scrimage-formats-extra` oder eigene Loop-Logik. Day 1: erster Frame, dokumentiert im Manual.
- **Color-Space.** Wir gehen von sRGB aus. Adobe-RGB oder ProPhoto-Bilder werden ohne Konversion gerendert (Scrimage-Default). Kein praktisches Problem bisher.
