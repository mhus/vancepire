# Vancetope — Document Kind `qrcode`

> Specifies the **`qrcode`** payload for documents whose body is a QR-Code-Payload (typischerweise eine URL), gerendert als scannbares Symbol. Server-seitig ein Name-Only-Kind (wie `formula`): Es gibt keinen strukturellen Codec und nichts zu validieren — die gesamte Interpretation des Bodys liegt im Client-Renderer.
> Siehe auch: [doc-kind-chart](doc-kind-chart.md) | [doc-kind-diagram](doc-kind-diagram.md) | [inline-and-embedded-content](inline-and-embedded-content.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Use-Cases: eine geteilte URL als Scan-Code (Invite, Gäste-WLAN, Login-Link), ein vCard- oder WLAN-String, ein kurzer Text als physisch scannbares Artefakt. Gespeichert als Projekt-Dokument, inline im Chat (Fence) oder eingebettet per Dokument-Referenz.

Abgrenzungen:
- **`text` / `markdown`**: Wer den Text nur lesen soll, braucht kein Symbol. `qrcode` existiert für den Übergang Bildschirm → Kamera.
- **`image`**: Ein als PNG abgelegter QR-Code ist ein Binär-Artefakt — nicht editierbar, nicht versionierbar sinnvoll. `qrcode` speichert die *Daten* und rendert das Symbol bei jedem Öffnen neu.
- **Link-Shortener / Tracking**: Explizit draußen. Vance generiert den Code clientseitig; es geht kein Request nach außen (dasselbe Prinzip wie `web-grab` umgekehrt: keine ausgehenden Requests durch das Rendering).

**Designprinzip — Der Body ist der Payload.** Kein verschachteltes Schema: der Dokumentinhalt ist der zu codierende Text, Render-Optionen sind flache Front-Matter-Keys. Damit bleibt das Rohdokument lesbar, ein LLM kann es in einem `doc_write` erzeugen, und das Bearbeiten im Raw-Editor ist Selbstzweckerklärung — die URL tippen ist das Editieren. YAML/JSON-Formulare existieren nur für Konsistenz mit den anderen Kinds (`content`-Key trägt den Payload), Markdown ist die empfohlene Form.

**Designprinzip — Client-only-Rendering, lenient.** Der Server generiert keine Bildbytes und validiert nichts (Name-Only-KindHandler); ein überlanger Payload scheitert erst beim Rendern mit einer klaren Fehlermeldung. Unbekannte Options-Keys und malformede Werte fallen still auf ihre Defaults zurück — ein QR-Dokument rendert immer, wenn der Payload in ein Symbol passt (~3 kB Obergrenze des QR-Formats), statt über einem Tippfehler in `ecc:` zu sterben.

**Was diese Spec festlegt:**
- Die drei Speicherformen (Markdown-Front-Matter, YAML, JSON) und die Bare-Payload-Form.
- Die geschlossene Options-Liste (`label`, `size`, `margin`, `ecc`, `dark`, `light`) samt Normalisierung (Clamping, Fallbacks).
- Die Inline-Fence-Form im Chat inkl. Fence-Parameter.
- Die Web-UI-Aktivierung: `QrCodeView` + `qrcode`-npm-Paket, Registrierung in Kind-Registry und Renderer-Registry.

**Was sie nicht festlegt:**
- Server-seitige QR-Bildgenerierung (Export/REST). Der PNG-Download passiert im Browser aus dem Canvas.
- Barcodes anderer Symbologien (EAN, Code128, DataMatrix) — ein eigener Kind, falls je gefragt.
- Dynamische Payloads (Templates, Server-Shortlinks), QR mit Logo-Overlay, Analytics.
- Foot-CLI-Rendering (der TUI zeigt den Roh-Text; ein ASCII-QR ist denkbar, aber nachrangig).

## 2. Daten-Modell

Es gibt kein typisiertes Server-Dokument. Der Client (`qrcodeCodec.ts`) hebt den Body in folgendes Modell:

| Feld     | Typ      | Pflicht | Bedeutung                                                       |
|----------|----------|---------|------------------------------------------------------------------|
| `payload`| `string` | ja      | Der encodierte Text. Leer → Empty-State statt Symbol.           |
| `label`  | `string` | nein    | Caption unter dem Symbol. Default `""`.                          |
| `size`   | `number` | nein    | Canvas-Größe in px, geclamped 64–2048. Default `320`.           |
| `margin` | `number` | nein    | Quiet-Zone in Modulen, geclamped 0–16. Default `4`.             |
| `ecc`    | `enum`   | nein    | `low` \| `medium` \| `quartile` \| `high`. Default `medium`.    |
| `dark`   | `string` | nein    | Modulfarbe (HTML-Hex `#rgb`/`#rrggbb`). Default `#000000`.      |
| `light`  | `string` | nein    | Hintergrund (HTML-Hex). Default `#ffffff`.                      |

Normalisierung: `size`/`margin` werden auf ganze Zahlen gerundet und in den Bereich geklemmt; unbekannte `ecc`-Werte und Nicht-Hex-Farben fallen auf den Default zurück. Alles Silent — kein Codec-Error, kein Banner.

## 3. Form-Mapping

### 3.1 Markdown (empfohlen)

Front-Matter (`---`-Fence) trägt `kind: qrcode` + flache Options-Keys; der Body **nach** dem schließenden Fence ist der Payload:

```markdown
---
kind: qrcode
label: Team invite
size: 512
ecc: high
---
https://example.com/invite
```

Werte werden als flache `key: value`-Zeilen gelesen (Quoting wie in `list`); ein Body ohne Front-Matter ist der komplette Payload. Markdown-Form kennt **keinen** `content`-Key — der Payload ist der Body.

### 3.2 YAML / JSON

Kanonische `$meta`-Form wie bei allen Kinds; der Payload steht im `content`-Key:

```yaml
$meta:
  kind: qrcode
content: https://example.com/invite
label: Team invite
```

```json
{ "$meta": { "kind": "qrcode" }, "content": "https://example.com/invite" }
```

### 3.3 Erkennung

Der Client snifft die Form: Body beginnt mit `---` → Markdown; mit `{` → JSON; enthält zeilenstartendes `$meta:` oder `content:` → YAML; sonst ist der gesamte (getrimmte) Body der Payload. Freitext-Payloads mit `key: value`-artigen Zeilen werden dadurch **nicht** fehlinterpretiert — das YAML-Parsing greift nur bei den eindeutigen Top-Level-Markern, und ein YAML-Parsefehler fällt auf Bare-Payload zurück. `content:` am Zeilenanfang im Freitext ist der eine bewusste Grenzfall: Er wird als YAML-Form gelesen, was im Ergebnis dasselbe liefert.

### 3.4 Inline-Fence (Chat)

```` ```qrcode ````-Fence; der Fence-Body ist der Payload, Optionen als Fence-Parameter (` ```qrcode size=512,ecc=high `) — dieselbe Key-Liste wie in §2, syntaktisch der `parseFenceLang`-Standard (`key=value`, komma-separiert).

## 4. Web-UI-Aktivierung

- **Rendering**: `QrCodeView.vue` (`kindViews/`), Canvas-Rendering über das npm-Paket `qrcode` (MIT). Modi `editor` / `inline` / `embedded` — derselbe Drei-Modus-Vertrag wie MapView/FormulaView. Read-only in allen Modi; der PNG-Download liest das Canvas (`toDataURL`), kein Server-Roundtrip.
- **Cortex**: Registrierung in `builtInKinds.ts` mit Identity-Codec (`parse`/`serialize` = String) — der View/Edit-Toggle zeigt gerendertes Symbol vs. Raw-CodeEditor. Match auf `kind === "qrcode"` und Text-Mime (markdown/plain/yaml/json); Binär-Mimes fallen bewusst durch.
- **Chat/Embeds**: Eintrag in `kindRenderers/registry.ts` für beide Kanäle; Icon `🔳`, Label "QR Code".
- **i18n**: `kindViews.qrcode.*` (empty/error/canvasLabel/download) in `en` + `de`.
- **Server**: Name-Only-`KindHandler` in `BuiltInKindHandlers` (wie `formula`) — registriert den Namen für `doc_write`/`doc_create_kind`-Schemata, keine Validierung. Manual `kind-qrcode.md`, Help `doc-kind-qrcode.md`.

## 5. Ausblick (nicht v1)

- Export als SVG statt/neben PNG.
- Fuß-CLI: ASCII-QR-Rendering in der TUI.
- `qrcode` als Block-Fence im WorkPage-Editor (der Inline-Kanal deckt Chat; WorkPage-Fences folgen dem allgemeinen Fence-Rollout).
