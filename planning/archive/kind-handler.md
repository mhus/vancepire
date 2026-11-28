# Planning — Kind-Handler (Server-Side Kind-Service + `kind_validate`)

> Status: **Draft / noch nicht implementiert.** Track aus der Content-App-Analyse
> (2026-07-20, umbenannt 2026-07-21 von `kind-validation` → `kind-handler`).
>
> **Kern-Idee:** `KindHandler` ist ein **Service pro Kind** — nicht nur ein Validator.
> `validate()` ist die **erste** Capability; weitere (Codec-Normalisierung, Migration,
> Metadaten-/Link-Extraktion) kommen bei Bedarf dazu. Der erste, treibende Use-Case ist
> der **Agenten-Self-Check** über das Tool **`kind_validate`**: *„ist das Kind-File / das
> Embedding, das ich gerade erzeugt habe, korrekt?"*
>
> Siehe auch: addon-system §7b.1 (`KindHandler`),
> doc-kind-application §1 (getriggert, nicht kaskadierend),
> block-extension-registry (Block-Granularitäts-Analogie).

---

## 1. Motivation

Vance kennt viele Document-Kinds (`records`, `sheet`, `chart`, `workpage`, `canvas`,
`calendar`, …). Content wird heute an drei Stellen unterschiedlich geprüft — es fehlt eine
**einheitliche, aufrufbare** Antwort auf: *„ist dieser Inhalt ein valides `<kind>`?"*

**Treibender Use-Case — Agenten-Self-Check.** Der Agent erzeugt ein Kind-File (`records`-JSON,
`canvas`, `workpage` mit Embeddings) und will *vor* dem „fertig"-Melden prüfen, ob es korrekt
ist. Heute geht das nur für Workbooks (`workbook_validate`); für andere Kinds nichts
Generisches. Daneben: Web-UI-Findings-Panel, Kit-Import.

**Weiter gedacht — `KindHandler` als Service.** Validierung ist nur der Anfang. Ein Kind hat
mehr Server-Logik, die heute über Codecs und Addons verstreut liegt: Normalisierung/Codec,
Format-Migration, Metadaten-/Link-Extraktion (z.B. Outbound-Links → Backlinks). Der
`KindHandler` bündelt das künftig als **Capability-tragenden Service pro Kind**.

| Capability | Was | Läuft natürlich… |
|---|---|---|
| `validate()` | Content ↔ Kind-Shape (**dieser Track**) | beide (Server-Autorität + Client-Live-Feedback) |
| `codec` (parse/serialize/canonicalize) | kanonische Form ↔ Modell | beide bei client-editierten Kinds; sonst Server |
| `migrate(fromVersion)` | Alt-Format hochziehen | Server |
| `extract` (summary, Outbound-Links, RAG) | Metadaten/Index | Server |
| render/edit-UI | | nur Client (`@vance/kind-registry`) |

---

## 2. Was heute existiert (drei Schichten)

| Schicht | Was | Status | Ort |
|---|---|---|---|
| **Codec-Parse-Zeit** | Codecs werfen `KindCodecException` bei struktureller Malformung | ✅ pro Kind, verstreut | `vance-shared/.../document/kind/*Codec.java` + Addon-Codecs |
| **Block-Validierung** (semantisch, innerhalb `workpage`) | `BlockValidator`-SPI: ein `@Component` pro Block-Typ, `WorkbookValidationService` sammelt + dispatcht, Findings `ERROR`/`WARNING` | ✅ gebaut (workbook-Addon) | `vance-addon-brain-workbook/.../validate/` |
| **Dokument-Kind-Validierung** (ganzes Doc gegen `kind`) | `KindHandler` reserviert im Javadoc einen „validation hook" — trägt heute nur `getName()` | 🔲 spec'd, leer | `vance-shared/.../document/kind/KindHandler.java` |

Die mittlere Schicht ist der **Blueprint**: sie hat die Vokabel erprobt, die die dritte
Schicht braucht. Diese Vokabel wird jetzt herausgehoben und generalisiert.

### 2.1 Bestehende Vokabel (aus dem workbook-Addon)

```java
// Finding — eine Prüf-Feststellung, LLM-/UI-aktionierbar
record Finding(Level level, String location, String code, String message) {
    enum Level { ERROR, WARNING }
    static Finding error(...); static Finding warning(...); Map<String,Object> toMap();
}

// DocRefs — Referenz-Facade (KEIN DocumentService-Leak in die pure Schicht)
interface DocRefs {
    boolean exists(String path);
    @Nullable String kindOf(String path);
    @Nullable Map<String,Object> readYaml(String path);
}

// Result — Aggregat: { target, ok, errors, warnings, findings[] }
```

`WorkbookValidateTool` gibt `{ ok, errors, warnings, findings[] }` zurück. Genau dieses
Response-Shape erbt `kind_validate`.

---

## 3. Ziel-Architektur

### 3.1 `KindHandler` als Service — `validate()` ist Capability #1 (dezentral, kein Switch)

`KindHandler` bekommt eine **Default-Methode** — bestehende Handler brechen nicht:

```java
public interface KindHandler {
    String getName();

    /**
     * Validate content against this kind. Default: no checks (structural
     * parse errors are surfaced by the codec elsewhere). A kind opts into
     * semantic validation by overriding this. Erste von mehreren künftigen
     * Capabilities (codec / migrate / extract) — KindHandler ist ein Service,
     * kein reiner Validator.
     */
    default List<Finding> validate(String content, KindValidationContext ctx) {
        return List.of();
    }
}
```

Prinzip wie bei `BlockValidator`: **einen validierbaren Kind hinzufügen = `validate` seines
`KindHandler` überschreiben — kein zentraler Switch.** Kinds ohne Override sind „strukturell
valide, keine semantischen Checks".

### 3.2 Generischer `KindValidationService`

```
KindValidationService.validate(kind, content, ctx) → Result        // by-value
KindValidationService.validate(tenantId, projectId, path) → Result  // by-path (lädt + löst kind auf)
  1. kind auflösen (Argument, sonst aus $meta.kind des Contents/Docs)
  2. KindRegistry / KindHandler-Lookup nach kind-Name
  3. handler.validate(content, ctx)  → List<Finding>   (kein Handler → siehe §4)
  4. Result(target, findings, …) aggregieren
```

- **Strukturell:** der Handler entscheidet selbst, ob er seinen Codec zum Parse ruft und einen
  Parse-Fehler als `Finding.error(...)` meldet (statt `KindCodecException` durchzureichen) —
  einheitlicher Findings-Report statt „Exception oder nichts".
- **Semantisch:** Referenz-Existenz (`ctx.docs().exists(...)`), Pflichtfelder, Kreuzverweise.

### 3.3 Geteilte Vokabel nach `vance-shared`

`Finding`, `DocRefs` und ein dokument-level `KindValidationContext(tenantId, projectId,
docPath, DocRefs)` wandern nach `vance-shared` (heute im workbook-Addon). Das workbook-
`ValidationContext` (block-level, mit `location`) baut künftig auf denselben `Finding`/
`DocRefs` auf. **Eine Vokabel für beide Granularitäten.**

### 3.4 Surfaces

- **LLM-Tool `kind_validate`** — der Agenten-Self-Check. Prüft gegen den *Kind* (die
  Invariante), nicht gegen ein Document (den zufälligen Träger — in 2 von 3 Modi gar nicht da):

  ```
  kind_validate(
    content?: string,    # Inhalt, gerade erzeugt        → PRE-write self-check
    path?:    string,    # ODER bereits gespeichertes Doc → POST-write self-check
    kind?:    string,    # optional; sonst aus $meta.kind abgeleitet
    projectId?: string   # Pfad-Auflösung + Cross-Ref-Checks (DocRefs)
  ) -> { ok, errors, warnings, findings: [{ level, location, code, message }] }
  ```

  - **Genau eins von `content` / `path`.** `content` = Kern-Flow („prüf, *bevor* du speicherst"),
    `path` = Nachkontrolle.
  - **`kind` optional** → aus `$meta.kind` des Contents bzw. Docs abgeleitet; explizit nur, wenn
    der Content keinen Header trägt (nackter Embedding-Fence-Body).
  - **Zwei Granularitäten, ein Tool:** ganzes File (`records`/`canvas`/`workpage`…) — `workpage`
    rekursiert in seine **Embeddings** (Block-Validatoren, `location` zeigt auf den Fence); oder
    gezielt ein Embedding-Body + sein Block-Kind.
  - **Advisory, blockt nie** — der Agent nutzt die Findings zum Selbst-Korrigieren und schreibt neu.

- **REST** `GET /brain/{tenant}/documents/validate?path=&projectId=` (Web-UI-Findings-Panel).
  REST bleibt ressourcen-orientiert (`/documents/…` — ein gespeichertes Doc per Pfad); die
  LLM-Tool-Sprache ist agenten-orientiert (`kind_validate`). **Tool-Name ≠ REST-Pfad** ist
  bewusst — verschiedene Zielgruppen.
- `workbook_validate` bleibt bestehen; der `workpage`-`KindHandler.validate` **delegiert an
  `WorkbookValidationService`** — saubere Endschichtung, keine Doppelung.

---

## 4. Unknown-Toleranz — nie Error

Damit neue Kinds und **nicht-installierte Addons** nicht fälschlich als „kaputt" gemeldet
werden, gilt eine gestaffelte Toleranz:

| Fall | Verhalten | `ok` |
|---|---|---|
| **Kein Kind** (`kind=null`, plain Markdown/Text) | nichts zu validieren → **kein Finding** | `true` |
| **Unbekannter Kind** (gesetzt, aber kein `KindHandler`) | **ein `WARNING`** (`code: kind-unknown`, „no validator for kind `<x>` — addon installed?") | `true` |
| **Bekannter Kind, valide** | keine/positive Findings | `true` |
| **Bekannter Kind, semantisch falsch** | `ERROR`-Findings | `false` |

Warnings kippen `ok` **nicht** — nur `errors > 0` tut das (wie `workbook_validate`). Der Agent
bekommt bei unbekanntem Kind also **grünes Licht mit Hinweis**, keinen Fehler.

**Block-Ebene (innerhalb `workpage`):** ein *unbekannter Fence* wird **übersprungen** (gar kein
Finding — noch leiser als eine Warnung), ein *bekannter-aber-malformter* Fence erzeugt eine
`WARNING` (`code: fence-unparsed`). Der Skip bleibt v1-Default: bei vielen Fences pro Seite
würde ein Warning-pro-fremdem-Addon-Block das Panel zufluten. Das ist die **Preserve-Through-
Philosophie** (block-extension-registry §3) auf der Validierungs-
Schicht — sie darf nicht wegoptimiert werden.

---

## 5. Java ↔ JS — Parität ohne Drift

Kind-Logik lebt teils auf **beiden** Seiten (Server-`KindHandler` + Client-Verarbeitung). Das
ist derselbe Drift-Risiko-Typ wie bei `slug.ts` ↔ `WikiFolderReader.slugify`, nur allgemeiner.

**Wo liegt was — Prinzip:**

- **Default: server-authoritative.** Der Client konsumiert normalisiertes JSON und parst die
  kanonische Form **nicht** selbst. `canvas` macht das vorbildlich („Server = Single Source of
  Truth, Client parst kein YAML") → **kein Drift**, weil keine Duplikation.
- **Nur-Server:** `migrate`, `extract`, semantische/Cross-Ref-Validierung (brauchen
  `DocumentService`/`DocRefs`).
- **Nur-Client:** render/edit-UI (`@vance/kind-registry`).
- **Genuin beide (Drift-Fläche):** *strukturelle Validierung + Codec* für Kinds, die der Client
  **live editiert**. Heute im Wesentlichen **`workpage`** (der `@vance/block-editor`-Markdown-
  Codec IST client-seitige `workpage`-Verarbeitung).

**Anti-Drift-Mechanismus für die duplizierte Fläche:** ein **geteiltes Fixture-Corpus**
`fixtures/<kind>/*.json` mit `(input → erwartetes Ergebnis)` als *Single Source of Truth*, gegen
das **beide** Seiten testen — JUnit gegen den Java-`KindHandler`, vitest gegen das JS-Modul.
Drift bricht dann **auf beiden Seiten CI**.

`slug` ist der **Pilot** dieses Musters (in kleiner Form): Java `WikiFolderReader.slugify` ↔
Client `slug.ts`, abgesichert durch die Paritäts-Tabelle in `slug.test.ts` + bidirektionale
Kommentar-Referenzen. Für Kinds wird daraus die geteilte Fixture-Datei (beide Seiten getestet,
nicht nur die TS-Seite). Optional zusätzlich **ein JSON-Schema pro Kind** als einzige Quelle für
rein *strukturelle* Checks (Java via json-schema-validator, Client via ajv) — deckt
Pflichtfelder/Typen/Enums ohne jeden Code-Drift.

---

## 6. Verhältnis zur Block-Extension-Registry

Dieser Track legt den **Contract** fest; die Block-Registry konsumiert ihn:

- **Block-Registry Phase 4** (opt-in Java-Fence-Descriptor) ist die Block-Granularitäts-Analogie:
  ein Addon liefert einen `validate`-Hook für seinen Custom-Block, den `WorkbookValidationService`
  per **Fence-Name** aufruft.
- Deshalb **zuerst dieser Track** (Finding-/`DocRefs`-Vokabel + `KindValidationContext` in
  `vance-shared`), **dann** Block-Registry Phase 4 dagegen bauen.

---

## 7. Phasenplan

- **Phase 1 — Vokabel nach `vance-shared`.** `Finding`, `DocRefs`, `KindValidationContext`
  promoten; workbook-Validatoren auf die geteilten Typen umziehen (mechanisch, ein PR).
- **Phase 2 — `KindHandler.validate` + `KindValidationService` + `kind_validate`.** Default-
  Methode, generischer Service (by-value **und** by-path), `kind_validate`-Tool + REST
  `/documents/validate`. `workpage`-Handler delegiert an `WorkbookValidationService`.
- **Phase 3 — Erster echter Kind-Validator: `records`.** `RecordsKindHandler.validate` prüft
  JSON gegen sein Schema (der genannte Use-Case). Beweist den Pfad an einem strukturierten Kind.
- **Phase 4 (nach Bedarf) — weitere Kinds** (`sheet`, `chart`, `calendar`, …), ein Kind pro PR.
- **Parallel/nach Bedarf — Fixture-Parität** (§5) für jeden Kind, dessen Logik auch im JS lebt
  (zuerst `workpage`).

---

## 8. Non-Goals (v1)

- ~~**Auto-Validierung on-save.**~~ — **korrigiert (nachträglich implementiert):** die
  kanonischen LLM-Body-Write-Tools (`doc_create`/`doc_write`/`doc_append`/`doc_edit`/
  `doc_replace_lines`) validieren den frisch geschriebenen Body und hängen actionable Findings
  als `validation`-Feld an ihre Rückgabe. Das ist **kein** Save-Hook auf der
  `DocumentService`-Persistenz-Ebene (die würde bei Kit-Import / REST-PUT / WebDAV / Buffer-Idle-
  Flush mitfeuern und „getriggert, nicht kaskadierend" verletzen) — der Check hängt am
  **Tool-Layer** (`KindToolSupport.writeBody`/`validateWritten`) und wird ausschließlich durch den
  expliziten Tool-Aufruf des Agenten getriggert. Er bleibt strikt advisory (siehe nächster Punkt)
  und liefert kein `validation`-Feld bei sauberem Body oder validatorlosem Kind. Der explizite
  `kind_validate`-Self-Check bleibt für Pre-Write-Checks (`content` ohne Save) bestehen.
- **Writes blocken bei Findings.** v1 ist **advisory** — ein invalides Doc lässt sich weiterhin
  speichern; der Report sagt nur, was nicht passt.
- **Tiefe Cross-Document-Semantik** über Referenz-Existenz + Kind-Check hinaus.
- ~~Client-seitige Kind-Validierung~~ — **korrigiert:** Client-Kind-Logik existiert bereits
  (`workpage`-Codec) und ist legitim; sie wird **minimiert** (server-authoritative als Default,
  canvas-Modell) und, wo unvermeidbar, über den **Fixture-Parity-Vertrag** (§5) gegen Drift
  gesichert — **nicht** verboten. Die Web-UI-*Findings-Anzeige* bleibt aber v1-mäßig eine reine
  Konsumentin der Server-Validierung (kein zweiter Validator-Codepfad im Client).

---

## 9. Offene Entscheidungen

1. **Ort von `KindValidationService`** — `vance-shared` (Datenhoheits-Schicht, braucht nur
   `DocumentService` + `KindRegistry`, kein LLM) vs. `vance-brain`. Vorschlag: `vance-shared`;
   Tool + REST in `vance-brain`.
2. **Strukturelle Prüfung zentral oder pro Handler?** — Vorschlag: **pro Handler** (dezentral,
   konsistent mit `BlockValidator`); der Service ruft nur `handler.validate`.
3. **`workbook_validate` behalten oder in `kind_validate` mergen?** — v1 behalten (bekannter
   Name, `read-only`-Label), langfristig ggf. Alias.
4. **`Finding.Level` — reicht ERROR/WARNING?** — v1 ja. `INFO`/`HINT` nur bei konkretem Bedarf.
5. ~~Tool-Name~~ — **entschieden: `kind_validate`** (kind-zentrisch, deckt die Modi ohne
   Document ab, bildet eine `kind_*`-Familie neben generischem `document_*`). REST bleibt
   `/documents/validate`.

---

## 10. Referenzen (Code)

- `vance-shared/.../document/kind/KindHandler.java` — der Service-Hook (§3.1)
- `vance-shared/.../document/KindRegistry.java` — Handler-Lookup
- `vance-addon-brain-workbook/.../validate/Finding.java` — Finding-Vokabel (zu promoten)
- `vance-addon-brain-workbook/.../validate/BlockValidator.java` — SPI-Blueprint
- `vance-addon-brain-workbook/.../validate/WorkbookValidationService.java` — Dispatch + Unknown-Fence-Toleranz (§4)
- `vance-addon-brain-workbook/.../validate/ValidationContext.java` + `DocRefs` — zu teilende Facade
- `vance-addon-brain-workbook/.../workbook/tool/WorkbookValidateTool.java` — Response-Shape-Vorbild
- `vance-addon-brain-wiki/.../WikiFolderReader.java#slugify` ↔ `.../client/src/slug.ts` + `slug.test.ts` — Parität-Pilot (§5)
