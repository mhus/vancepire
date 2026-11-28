# Recipe-Kategorien im Session-Start-Picker

> Implementiert: 2026-09. Spec: `specification/public/recipes.md` §2 (`category`) + §6e.

## Was es ist

Der Recipe-Picker der Web-UI („+ Neue Session" in `PickerView.vue` und im
Cortex-rechts `SessionPickerPanel.vue`) gruppiert die Recipes nach Kategorie,
statt eine lange alphabetische Liste zu zeigen:

- **`category:`** — neues, optionales Recipe-YAML-Feld (kebab-case, beim Parse
  normalisiert auf trim + lowercase). Reine Anzeige-Metadaten; Spawn-, Engine-
  und Tool-Logik lesen es nie.
- **`_vance/config/recipe_categories.yaml`** — Cascade-Dokument
  (Project → `_vance` → Bundled) mit Gruppenreihenfolge und lokalisierten
  Labels. Weder vollständig noch verpflichtend, fail-open bei malformeden
  Inhalten.

## Server (vance-brain)

- `RecipeLoader.parse` liest `category` über den `Spec`-Wrapper → die
  params-Shadowing-Warnung deckt das Feld automatisch ab. Falscher Typ =
  `RecipeParseException`, blank = „keine Kategorie".
- `RecipeCategoriesService` (neu, Package `recipe`) besitzt das Dokument:
  Read per `DocumentService.lookupCascade`, Parse, Gruppenrang-Berechnung und
  die Picker-Sortierung. `arrange(tenant, project, dtos)` liefert die ganze
  Response — der Controller mappt nur noch DTOs.
- Sortierung: dokumentierte Kategorien in Doc-Reihenfolge → undokumentierte
  alphabetisch → Recipes ohne `category` zuletzt; innerhalb der Gruppe wie
  bisher `title || name`, case-insensitive.
- REST-Endpoint antwortet jetzt mit Wrapper statt flacher Liste:

```
GET /brain/{tenant}/projects/{project}/recipes/listed
  → { categories: [ { id, title? } ], recipes: [ { name, title?, description?, category? } ] }
```

- `RecipeListedDto` hat `category` dazu; neue DTOs `RecipeCategoryDto`
  (id + Locale→Text-Map) und `RecipeListedResponse` in `vance-api`.
- Bundled: `vance-defaults/_vance/config/recipe_categories.yaml` mit den
  Kategorien *chat* / *coding* / *research* / *workers* (en + de); alle 17
  listed Recipes (inkl. App-Builder aus dem Bistromath-Addon) tragen `category:`.

- **Projektart-Filter (2026-09 nachgetragen):** das Recipe-YAML-Feld
  `projectKind: normal | system | any` (Default `normal`) filtert den Picker
  nach der Art des Zielprojekts — `RecipeController` liest `ProjectKind` des
  Projekts und lässt `system`-Recipes (nur `eddie.yaml`) ausschließlich in
  SYSTEM-Hub-Projekten (`_user_*`, `_tenant`) erscheinen, `normal`-Recipes
  ausschließlich in regulären. Parse in `RecipeLoader.parseProjectKind`
  (unbekannter Wert = `RecipeParseException`), Semantik im Enum
  `RecipeProjectKind.allowedIn(ProjectKind)`. Nur Anzeige: explizite
  `chatRecipe`-Namen über `session-bootstrap` bleiben frei — der Hub erzwingt
  ohnehin Eddie (`SessionChatBootstrapper`).

## Client (vance-face)

- `filterListedRecipes` + `groupListedRecipes` (beides in
  `src/recipes/recipePickerGroups.ts`, + vitest): ein schmales Suchfeld oben im Modal
  grenzt die Anzeige ein (case-insensitiver Substring über `title || name` und
  `description`, vor der Gruppierung — leere Gruppen verschwinden, Filter
  resettet beim Öffnen); danach Gruppierung per Key in
  Erstauftreten-Ordnung (vertraut der Server-Sortierung), Label-Auflösung
  exakte Locale → Basis-Sprache → `en` → humanisierte Id. Eine Liste ohne
  jede Kategorie rendert ohne Header; die „Weitere"-Gruppe bekommt den
  i18n-Key `chat.picker.recipeCategoryOther` (en „Other", de „Weitere"),
  der No-Match-Hinweis `chat.picker.recipeFilterNoMatch`.
- Beide Modale rendern „Default" ungruppiert oben, danach Gruppen-Header
  (`text-xs font-semibold uppercase …`) mit den Recipe-Cards darunter.
- Der Server löst bewusst **keine** Locale auf — er reicht die offene
  Locale-Map durch; jeder Client (Web, facelift) wählt selbst.


## Foot (vance-foot)

- `/ui-new` — der Web-Dialog als Lanterna-Fullscreen-Picker (vance-foot,
  `session/RecipePickerView.java`): Suchfeld oben (gleiches Filter-Kriterium
  wie Web: `title || name` + Description), Default-Eintrag zuerst,
  Kategorie-Gruppen mit Header-Zeilen in Server-Sortierung, `── Cancel ──`
  zuletzt. Enter startet, Esc bricht ab. Der Fokus liegt initial auf der
  Liste; das Suchfeld ist einen Tab entfernt.
- Kategorie-Labels: `title.en`, Fallback humanisierte Id — Foot hat kein
  Locale-Konzept; die Map bleibt für spätere Sprachkonfiguration offen.
- `/new [recipe]` — Text-Pendant ohne Dialog; beide teilen
  `session/NewSessionService` (Projekt = gebundene Session, sonst
  `vance.bootstrap.project-id`; Request identisch zum Web-Modal:
  `session-bootstrap` ohne Prozesse, Recipe als `chatRecipe`).
- Rezeptliste holt Foot über denselben REST-Endpoint
  (`BrainRestClientService.listedRecipes`) — JWT der WS-Verbindung.
- Explizite Namen bleiben frei: `--recipe`, `/session-bootstrap` und
  Spawn-Tools akzeptieren weiter alle Recipes, nicht nur gelistete.
## Betrieb / Anpassung

- Reihenfolge ändern: eigenes `_vance/config/recipe_categories.yaml` im
  Projekt oder Tenant (Cascade erstes-Treffer-gewinnt, kein Field-Merge —
  Titles mitführen). Editierbar über Cortex wie jedes Dokument.
- Neue Kategorie: einfach `category: <id>` ans Recipe schreiben — sie
  erscheint (alphabetisch hinten) auch ohne Dokument-Eintrag.
- Fuß (vance-foot) und das `recipe_list`-Tool sind unberührt.
