# Vancetope — Help System

> Ein **generisches Help-Subsystem** liefert Markdown-/Text-Hilfeinhalte vom Brain an die Web-UI (und perspektivisch andere Clients). Inhalte liegen als statische Resources im Brain, Auslieferung über einen einzigen REST-Endpoint mit **Sprach-Fallback auf Englisch**. Die Web-UI (z.B. der Recipes-Editor) lädt einzelne Hilfedateien on demand und rendert sie im rechten Panel.
> Siehe auch: [web-ui](web-ui.md) | [recipes](recipes.md)

---

## 1. Zweck

Editoren der Web-UI brauchen kontextsensitive Hilfe — eine Field-Reference für YAML-Editoren, How-Tos für Workflows, Glossar für Begriffe. Diese Inhalte sollen:

- **Wartbar im Backend** sein (kein Frontend-Rebuild beim Doku-Update einer einzelnen Resource).
- **Mehrsprachig** wachsen können, ohne pro Sprache jedes File anlegen zu müssen.
- **Format-flexibel** sein: primär Markdown, aber auch HTML, Plain Text oder JSON sind möglich.
- **Generisch wiederverwendbar** sein für jeden zukünftigen Client (Web-UI, Mobile, Electron) — keine Editor-spezifische API.

Das Help-System ist absichtlich **read-only** und **statisch zur Laufzeit**: Inhalte werden mit dem Brain ausgeliefert und ändern sich nur per Deploy / Restart. Tenant- oder projekt-spezifische Hilfe ist explizit kein Ziel — dafür gibt es Settings, Recipes und Documents.

---

## 2. Resource-Layout

```
vance-brain/src/main/resources/help/
  en/
    recipe-field-docs.md
    <topic>.md
    <topic>/<sub>.md          ← geschachtelt erlaubt
  de/
    recipe-field-docs.md      ← optional, überschreibt en
    ...
```

**Regeln:**
- **`en` ist Pflicht** für jede Resource. Andere Sprachen sind optionale Übersetzungen.
- Pfade dürfen nur `[A-Za-z0-9._-]` und `/` enthalten. Keine `..`, keine absoluten Pfade — der Loader weist sie als 400 ab.
- Dateiendung steuert den `Content-Type` der Antwort: `.md` → `text/markdown`, `.txt` → `text/plain`, `.html` → `text/html`, `.json` → `application/json`. Unbekannte Extensions: `application/octet-stream`.

---

## 3. REST-Endpoint

```
GET /brain/{tenant}/help/{lang}/{*path}
```

**Auth:** wie alle Brain-Routen über JWT (`BrainAccessFilter`). Tenant-in-Path muss zur `tid`-Claim passen — Help-Inhalte sind generisch, aber die Auth-Wand bleibt einheitlich.

**Parameter:**

| Parameter | Wert | Validierung |
|---|---|---|
| `lang` | ISO-639-1 zweistellig (`en`, `de`, …) | Regex `^[a-z]{2}$` — sonst 400 |
| `*path` | beliebig tiefer Resource-Pfad | Regex `^[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*$` — sonst 400 |

**Auflösung:**

1. Versuche `help/{lang}/{path}` aus dem Classpath zu laden.
2. Wenn nicht vorhanden **und** `lang != "en"` → versuche `help/en/{path}`.
3. Wenn auch nicht vorhanden → **404**.

**Response-Header:**
- `Content-Type` per Extension (siehe oben).
- `Cache-Control: max-age=300` — Hilfeinhalte ändern sich nur per Deploy, kurzes Browser-Caching reicht.

**Fehler:**

| Status | Wann |
|---|---|
| 200 | Resource gefunden (lang oder en-Fallback) |
| 400 | Lang oder Path invalid (siehe Regexes) |
| 401 | JWT fehlt oder ungültig |
| 403 | Tenant in Path passt nicht zur JWT-`tid` |
| 404 | Weder `{lang}` noch `en` haben die Resource |

---

## 4. Frontend-Integration

In `@vance/shared/rest`:

```ts
// GET-only Variante von brainFetch, gibt Body als String oder null bei 404.
brainFetchText(path: string): Promise<string | null>
```

In `@vance/vance-face/src/composables/useHelp.ts`:

```ts
const help = useHelp();
await help.load('recipe-field-docs.md');
help.content.value;   // string | null
help.loading.value;   // boolean
help.error.value;     // string | null
```

**Sprachwahl:** `useHelp` liest `navigator.language`, kürzt auf zwei Buchstaben (`en-US` → `en`, `de-DE` → `de`) und sendet das als `lang`-Pfadsegment. Browser ohne erkennbare Sprache fallen auf `en`.

**Render:** Editoren reichen `help.content` an `<MarkdownView>` (oder eine andere geeignete Render-Komponente) durch.

---

## 5. Konventionen für neue Hilfe-Resources

1. **Englische Datei zuerst** — `resources/help/en/<topic>.md`. Andere Sprachen folgen optional.
2. **Naming:** kebab-case, sprechend für den jeweiligen UI-Kontext (`recipe-field-docs.md`, nicht `help1.md`).
3. **Tonalität:** sachlich, kompakt, "wie ein Field-Manual" — kein Marketing-Text. Field-Referenzen mit Typ + Default + 1-Zeilen-Erklärung pro Feld; tieferer Kontext nur, wenn er ohne Lesen des Source-Codes nicht erschließbar ist.
4. **Keine externen Bilder/Assets.** Wenn doch nötig, gehören sie ins gleiche `help/`-Subtree und referenzieren über relative Pfade.
5. **Wenn ein Inhalt sehr Editor-spezifisch ist**, halte ihn neben dem Editor wartbar — Linkstruktur in der MD klar dokumentieren, damit der Bezug bei Spec-Drift nachvollziehbar bleibt.

---

## 6. Was das Help-System NICHT ist

- **Keine CMS-Funktion** — keine UI zum Editieren von Hilfeinhalten zur Laufzeit. Wer Hilfe ändern will, ändert die Resource und deployed.
- **Keine Tenant-/Project-Variante** — Hilfe ist global. Verhaltensanpassungen pro Tenant gehören in Settings/Recipes.
- **Keine Templating-Engine** — Inhalte werden 1:1 ausgeliefert. Variablen-Substitution (z.B. `{{tenant}}`) macht der Client, falls nötig.
- **Keine Suche, kein Index** — kommt erst wenn der Bedarf real ist. Erstmal: bekannter Pfad, bekannter Topic.

---

## 7. Status

| Komponente | Stand |
|---|---|
| `HelpController` (`/brain/{tenant}/help/{lang}/{*path}`) | implementiert |
| Pfad-/Lang-Validierung + en-Fallback | implementiert |
| `brainFetchText` in `@vance/shared` | implementiert |
| `useHelp` Composable in `@vance/vance-face` | implementiert |
| `recipes-editor` Right-Panel mit `recipe-field-docs.md` | implementiert |
| Bundled `help/en/recipe-field-docs.md` | implementiert |
| Übersetzungen (`de/`) | offen |
| Weitere Topics (Inbox, Scopes, Document-Editor, …) | offen, on demand |
