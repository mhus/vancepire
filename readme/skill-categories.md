# Skill-Kategorien — Gruppierung im Skill-Panel

> Implementiert nach [specification/public/skills.md](../specification/public/skills.md)
> §2 (`category:`-Frontmatter) und §4f (Kategorie-Dokument + LIST-Contract).
> Dasselbe Konzept wie die Recipe-Picker-Kategorien
> ([specification/public/recipes.md](../specification/public/recipes.md) §6e).

## Was es tut

Skills können im SKILL.md-Frontmatter ein `category:`-Feld tragen
(technischer, normalisierter Name — trim + lowercase). Das Web-UI
Skill-Panel (`SkillPanel.vue`) gruppiert die Liste danach mit
lokalisierten Gruppen-Headern; die Reihenfolge und die Labels kommen aus
dem Tenant-Dokument `_vance/config/skill_categories.yaml`. Reine
Anzeige-Metadaten: Aktivierung, Auto-Trigger, Spawns und Tool-Whitelists
lesen das Feld nie.

## Kernpunkte der Implementierung

- **Server sortiert, Client gruppiert.** Der `process-skill`-LIST-Aufruf
  liefert die Skills flach, aber vorsortiert (dokumentierte Kategorien in
  Doc-Reihenfolge → undokumentierte alphabetisch → ohne Kategorie zuletzt;
  innerhalb `title || name` case-insensitive) plus die Kategorie-Metadaten
  im neuen `ProcessSkillResponse.categories`. Der Client gruppiert per Key
  nach Erstauftreten — reproduziert die Gruppenordnung ohne zweiten
  Roundtrip, wie beim Recipe-Picker.
- **`SkillCategoriesService`** (vance-brain, `skill/`): liest das Dokument
  über `DocumentService.lookupCascade` (project → `_vance` → gebündelte
  Resource), mit `SkillLoader.effectiveProjectId` für den projektlosen
  Scope. Fail-open: ein malformedes Dokument wird geloggt und ignoriert —
  das Listing funktioniert trotzdem (worst case alphabetische Gruppen
  ohne Labels). Duplikat-Ids und leere `title`-Einträge sind malformed,
  kein stilles Wegfiltern.
- **Offene Locale-Definition.** `title: { <lang>: <text> }` — der Server
  löst nie eine Locale auf; der Client wählt nach UI-Sprache mit
  Fallback `title[locale] || title[base-lang] || title.en ||
  humanisierte Id` (`code-read` → „Code Read“).
- **Generischer Client-Helfer.** Die Gruppierungs- und Label-Logik liegt
  einmalig in `vance-face/src/util/categoryGroups.ts`
  (`groupCategorized` mit `categoryOf`-Accessor für genestete Keys);
  `recipes/recipePickerGroups.ts` ist die Recipe-typisierte Delegation
  darüber, das Skill-Panel nutzt den Helfer direkt. Kein zweiter
  Implementationspfad für dieselben Regeln.
- **DTOs:** `SkillCategoryDto` (vance-api, `@GenerateTypeScript("skills")`)
  und `SkillSummaryDto.category` (`@Nullable`, `@JsonInclude(NON_NULL)`).
  `ResolvedSkill` hat eine neue Record-Komponente; ein
  rückwärtskompatibler Konstruktor (ohne `category`) hält bestehende
  Call-Sites kompilierbar.
- **Gebündelte Vorlage:** `vance-defaults/_vance/config/skill_categories.yaml`
  (`coding` / `decisions` / `design`) als lebendes Beispiel für Tenants.
  Die drei gebündelten Skills (`code-review`, `decision-frame`,
  `design-blueprint`) tragen passende `category:`-Felder.
- **Aktiv-aber-nicht-gelistet:** Synthetische Panel-Rows (Skill aktiv,
  aber nicht mehr in der Available-Liste) haben keine Kategorie und
  landen in der abschließenden „Weitere“-Gruppe — dieselbe Semantik wie
  Recipes ohne `category`.
