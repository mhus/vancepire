# Vancetope — Settings Panel

> Eine geführte Fläche für alles Konfigurierbare pro Scope: Setting Forms,
> Settings-Dokument-Kinds, der freie Key/Value-Editor **und das komplette
> Verwaltungs-Inventar** (Mandant, Projektgruppen, Projekte, Sprachen,
> Session-Groups, Copy, Kits, Tool-Templates) an einem Ort. `settings.html` hat die alte
> Scopes-Page im Strangler-Gang **ersetzt** — `scopes.html` und
> `setting-forms.html` sind gelöscht (Design-Historie und Migrations-Regeln:
> specification/public/settings-panel.md); genutzt
> werden exakt dieselben Backends — kein eigener API-Stamm.
>
> Siehe auch: [setting-forms](setting-forms.md) (Form-Vertrag, `availableIn`)
> | [settings-system](settings-system.md) (Scopes, Cascaden, Wire-Layer)
> | wizards (Form-Engine) | [web-ui](web-ui.md)

---

## 1. Was die Fläche löst

Vor dem Settings-Panel war unklar, **wo** etwas konfiguriert wird:

- User-Settings: teils self-service in `profile.html`, teils als Docs/Settings
  im `_user_<login>`-Projekt, das in keiner UI als Scope wählbar war.
- Tenant-/Project-Settings: im Raw-Key/Value-Editor der Scopes-Page — nur wer
  die Keys kennt, kommt ans Ziel.
- Setting Forms: korrekt gelistet, aber an drei Stellen ohne gemeinsames
  Inventar.
- Settings-Doc-Kinds (`vance-research-source`, …): nur über
  Dokument-Browsing auffindbar.

Das Panel zeigt pro Scope, **was hier konfigurierbar ist** — in vier Tabs:
**Bereiche** (Settings-Doc-Kinds als Bereiche mit Entry-Verwaltung und
Inline-View), **Settings** (geführte Setting Forms), **Projekt/Mandant**
(Verwaltung: Properties, Gruppen, Session-Groups, Copy, Sprachen, Kits,
Tool-Templates —
nur für Tenant- und Projekt-Scopes) und **Erweitert**
(freier Key/Value-Editor).

---

## 2. Scope-Modell

Drei Scope-Rows in der Sidebar, identisch zur Wire-Form aus
[settings-system.md §3](settings-system.md):

| Sidebar-Row | Wire-`referenceType`/`referenceId` | `projectId` an Forms-/Doc-Endpoints |
|---|---|---|
| **Meine Einstellungen** | `user` / `<login>` | `_user_<login>` |
| **Mandant** | `tenant` / `<Tenant>` | `_tenant` |
| **Projekt `<name>`** | `project` / `<name>` | `<name>` |

Die User-Row ist neu: `_user_<me>` war vorher in keiner Oberfläche als Scope
selektierbar. Sie ist für den eigenen Login immer erreichbar (implizites
ADMIN auf dem eigenen Hub, siehe Permission-System R7); darunter liegen
persönliche Forms (`availableIn: ["_user_*"]`).

Default-Auswahl beim Boot: URL-Parameter → zuletzt genutztes Projekt
(`lastProject`) → Tenant-Row.

---

## 3. Der Tab „Bereiche“ — Settings-Doc-Kinds (pluggable)

Settings-Doc-Kinds bekommen ihren **eigenen Tab**, getrennt von den Setting
Forms: der Tab listet die Bereiche (Research, …) als Punkte; ein Klick
öffnet die Entry-Liste des Bereichs mit **Hinzufügen**- und **Löschen**-
Buttons; ein Klick auf einen Entry öffnet dessen View **inline in der
Settings-Page** — der einzige Cortex-Bezug ist der Absprung-Link des
geöffneten Entrys.

Ein Kind deklariert, dass seine Dokumente Konfigurationsoberflächen sind —
als optionales `settingsProvider`-Attribut am bestehenden `KindEntry`
(`@vance/kind-registry`, dieselbe `globalThis`-Registry-Weiche; **keine**
zweite Registry):

```ts
settingsProvider?: SettingsProvider;

interface SettingsProvider {
  /** i18n key für das Bereichs-Label (z.B. settings.areas.research.title). */
  titleKey: string;
  /** Entry-Inventar für einen Scope; Fehler → leere Liste. */
  list: (scope: SettingsScope) => Promise<SettingsDocRow[]>;
  /** Neuen Entry mit diesem Namen anlegen, Row zurück (öffnet sich direkt).
   *  Ohne create zeigt der Bereich keinen Hinzufügen-Button. */
  create?: (scope: SettingsScope, name: string) => Promise<SettingsDocRow>;
}

interface SettingsScope {
  kind: 'tenant' | 'user' | 'project';
  projectId: string;   // _tenant | _user_<login> | <projekt>
  login?: string;
}

interface SettingsDocRow {
  name: string;        // Instanz-Schlüssel (z.B. Datei-Stamm)
  title: string;
  description?: string;
  kindId: string;
  documentId: string;  // lädt und rendert die Settings-Page inline
  projectId: string;
  path?: string;
}
```

### 3.1 Area-Level

Der Tab hat drei Ebenen, jede mit eigener URL:

```
Bereiche (Area-Liste)
  └─ area=<kindId>    Entry-Liste + Hinzufügen/Löschen
       └─ entry=<documentId>   Inline-View des Entrys
```

**Der Host rendert, der Provider inventarisiert.** `AreaEntryView.vue` lädt
das Dokument (`GET documents/{id}` — Storage-backed Docs lesen den Body
über `GET documents/{id}/content`, denselben Pfad wie der Cortex-Tab),
parst ihn mit dem Codec des Kinds und rendert die registrierte `view`-
Komponente (`:doc` / `@update:doc`, der minimale Kind-Vertrag). **Zwei Save-
Verben:** „Anwenden“ persistiert und bleibt auf dem Entry (Banner „Gespeichert.“,
weiter editieren), „Speichern“ persistiert und springt zurück auf die Entry-
Liste (`@close` → Host cleart den `entry`-Parameter). Daneben der **Cortex-
Absprung** `↗`: ein Link auf `/cortex?project=<projectId>&path=<docPath>`,
der dasselbe Dokument im vollen Editor öffnet — Settings konfiguriert,
Cortex arbeitet; der Handoff ist ein Pfad-Link, kein zweiter Editor. Kinds
ohne View/Codec oder Bodies, die der Codec zurückweist, fallen auf einen
Rohtext-Editor mit denselben Save-Verben zurück — ein Entry ist nie eine
Sackgasse. **Löschen** ist generisch (`DELETE documents/{documentId}`), der
Provider braucht dafür keinen Hook.

**Erster Bereich: Research** (`vance-research-source`). Listet die
Zarniwoop-Quellen unter `_vance/config/research/` im Scope-Projekt
(`documents/folder?projectId=…&path=_vance/config/research/`,
client-gefiltert auf `kind === "vance-research-source"`); `create`
legt eine inaktive Minimal-Quelle an. Bedient nur die Tenant- und
Project-Layer — die Source-Config-Cascade (`project → _tenant →
classpath`) hat keine User-Schicht, die User-Row bekommt deshalb keine
Zeilen.

**Weitere Bereiche:** **Mounts** (`vance-mount-source`, Kern: Jaglan-Mounts unter
`_vance/config/mounts/`, Form mit `rootDir`/`writable` für das `local`-Protokoll) und
**Feed-Quellen** (`vance-feed-source`, `_vance/config/feeds/`). Letztere sind der
Beleg für die Addon-Pluggbarkeit: das **Centauri-Addon** registriert Kind,
`settingsProvider` und Form-View in seinem eigenen Client-Bundle über die
Federation-Naht; die Settings-Page lädt die Addon-Register beim Boot
(Manifest-deklarierte Kinds, einmalig, nur diese Seite) und die Bereiche
erscheinen, ohne dass der Host den Centauri-Namen kennt. Beide haben
serverseitige Kind-Handler (`MountSourceKindHandler`, `FeedSourceKindHandler`):
`detectsPath` tippt untypische Writes in den Config-Ordner, die Validierung
sagt am Editieren, was die Factory sonst still fallen lassen würde.
**Vierter Bereich: KI-Modelle** (`vance-model` + `vance-model-provider`, Kern-Client; Einzeldatei `modelCatalogSettingsProvider.ts`). Inventar ist **pfad-basiert wie der Katalog selbst** (`documents/search` mit `pathPrefix=_vance/model/`): Der ModelCatalog scannt den Pfad-Präfix und deep-merget, was er findet — ein Kind-Filter wäre seinem Kontrakt fremd; die Zeile bekommt ihr View-Kind am Dateinamen (`_provider.yaml` ⇒ Sidecar-Form). Create kennt beide Formen: `provider` sät ein Sidecar, `provider/modell` ein Modell-Dokument — mit der Wire-Name-Encodierung des Katalogs (`:` → `wireName`-Feld + Datei-Slug, `/` → Unterverzeichnisse); der Hint darunter sagt das (`createHintKey`, eine Vertrags­erweiterung am `SettingsProvider`). Die Form ist Partial-Override-first: geleerte Felder sind gestrichene Keys, gestrichene Keys erben — numerische owned Felder werden als YAML-Zahlen geschrieben, nicht als Ziffern-Strings. Serverseite: `ModelDocKindHandler` (`detectsPath` auf den MANUAL-Baum, `model-auto` bleibt draußen; Typfehler-Validierung, `wireType` im Sidecar hart).

**Fünfter Bereich: Recipes** (`vance-recipe`, Kern-Client; `recipeSettingsProvider.ts`) —
die erste Verwaltungs-Fläche, die Recipes je hatten. **Rohtext, bewusst**: Das Kind registriert
keine View und keinen Codec, der Settings-Host fällt auf seinen Rohtext-Editor mit Save zurück —
Recipe-YAMLs sind die komplexesten Konfigurations-Dokumente des Systems (Engine, Params,
Prompt-Templates, Tool-Adjustments, Profiles, Guards); eine Form würde entweder einen Bruchteil
rendern oder den Loader-Parser duplizieren. Das Inventar ist **flach und pfad-basiert** wie der
Loader selbst (`documents/folder`, eine Ebene): was namentlich aufgelöst wird — die
Slart-Arbeitsbäume `_user/`/`_slart/` bleiben draußen. `create` sät den Minimal-Body, den der
Loader verlangt (`description` + `engine`), der Kebab-Case-Name wird der Datei- und damit der
Recipe-Name. Serverseite: `RecipeDocKindHandler` — Findings sind allesamt Fehler, denn der
Loader loggt WARN und das Recipe ist dann **still weg**.

**Sechste und siebte Fläche: Chat-Themes und Report-Themes** (`vance-chat-theme`,
`vance-report-theme`, Kern-Client; eine Factory `themeSettingsProvider.ts` — die Mechanik ist in
beiden Systemen identisch, nur das Vokabular differiert). Wie Recipes ohne View/Codec (Rohtext,
hier mit CSS-Highlighting über den MIME-Typ), Inventar flach und pfad-basiert, Create mit dem
Namens-Check der Resolver (`[a-z0-9-]+`) und je einem Vokabular-Kommentar als Seed. **Bewusst
keine serverseitigen Kind-Handler:** beide Pipelines sind fail-open — ein invalides Theme fällt
auf `default.css` zurück bzw. wird geskippt; es gibt kein Finding, das die Runtime nicht selbst
absorbierte. Theme-Dateien tragen keinen Kind-Marker (CSS hat keinen Ort dafür) — die Identität
liegt in den Zeilen des Bereichs, die Dokumente bleiben überall plain CSS.

**Achter Bereich: Prompts** (`vance-prompt`, Kern-Client; `promptSettingsProvider.ts`) —
die Engine-Prompt-Overrides unter `_vance/prompts/` (`<engine>-prompt.md`, Plan-Mode-Varianten).
**Create ist der Override-Workflow:** Der Name des gebündelten Prompts schattiert ihn by Name
für jeden Spawn des Scopes — der Hint sagt es, der Seed trägt die Konvention als Kommentar.
Rohtext-Editor wie bei Recipes/Themes (Markdown über den MIME-Typ); ein leeres Override ist
bewusst erlaubt (der Resolver filtert leeren Inhalt, die gebündelte Version bleibt am Zug —
der Server-Handler meldet es als Hinweis). **Anders als bei Themes gibt es einen Handler:**
`PromptDocKindHandler` kompiliert den Body als Pebble — ein Syntaxfehler bricht den Turn, nicht
einen Fallback; das Finding ist der Unterschied zwischen Edit-Zeit-Meldung und spawn-Ende.


**Neunter bis elfter Bereich: Scheduler, Workflows, Hooks** — drei
Betriebs-Konfigurationen mit bestehenden Server-Kind-Handlern bzw.
neuem Handler, alle pfad-basiert inventarisiert (Loader scannen, nie Kind-Marker):

- **Scheduler** (`vance-scheduler`, `schedulerSettingsProvider.ts`): `_vance/scheduler/`,
  flach, **typed** — die registrierte SchedulerFormView + Codec öffnen inline,
  der Cron-Abbau-Vertrag ist derselbe wie im Cortex-Document-Tab. Feuern und
  Ereignis-Protokoll bleiben bewusst im Insights-Tab (beide lesen dieselben
  Dokumente, keine Datenredundanz). Seed erfüllt die zwei Loader-Regeln: genau ein
  Ziel (recipe/workflow/script), genau ein Trigger (cron oder at). Server-Handler
  `UrsaSchedulerKindHandler` existiert bereits.
- **Workflows** (`vance-workflow`, `workflowSettingsProvider.ts`): `_vance/workflows/`,
  flach, **typed-viewer** — die registrierte WorkflowFlowView rendert den
  State-Graph inline (parse/serialize sind Identität, die View emittiert nie
  `update:doc`): der Graph ist die Karte, nicht die Straße; Workflow-YAML wird als
  Text editiert. Erste Verwaltungsfläche für Definitionen — das Magrathea-Admin
  inspiziert Runs, nicht Workflows. Seed ist ein gültiger Ein-State-Workflow
  (`start: work`, ein `agent_task`, terminal ohne `transitions:`).
- **Hooks** (`vance-hook`, neu, `hookSettingsProvider.ts`): `_vance/hooks/`,
  **rekursiv** (Event ist Pfadsegment: `_vance/hooks/<event>/<name>.yaml`),
  Rohtext — ein Hook-Body ist genau eine TriggerAction (recipe/script/workflow)
  plus Lifecycle-Keys, keine Form wert. **Strukturierter Create-Name** wie bei
  Modellen: `event/hook-name`, Event gegen die sieben Wire-Namen validiert,
  Hook-Name gegen die Loader-Grammatik. Server-Handler `HookDocKindHandler`
  **delegiert an den kanonischen `UrsaHookYamlParser`** — ein Finding bedeutet
  exakt, was der Loader tut (skip, geloggt, nie fatal); das Event-Segment wird
  zuerst geprüft (Registry listet per Event — unbekanntes Event = unsichtbar).
  Hooks registrieren sich erst mit Projekt-Aktivierung — der Bereich schreibt
  das Dokument, der Loader lädt es beim Bootstrap/Refresh.
  Der Schreib-Pfad über die Document-REST akzeptiert User-Actor (verifiziert) —
  der Bereich nutzt denselben Pfad wie jedes Operator-Edit; die Hook-Tools
  bleiben zusätzlich der Agenten-Weg mit Admin-Gate und SYSTEM-Actor fürs Audit.

**Zwölfter und dreizehnter Bereich: Guards, Wizards** — die letzten beiden
Bereichs-Kandidaten aus dem `_vance/`-Inventar, beide pfad-basiert, beide
Rohtext (keine View/Codec):

- **Guards** (`vance-guard`, neu, `guardSettingsProvider.ts`): `_vance/guards/`,
  flach, `.js` — die **Skript-Bibliothek**, nicht das Wiring: welches Recipe
  welchen Guard an welchem Punkt feuert, bleibt im Recipe-`guard:`-Block, der
  den Pfad zitiert. Server-Handler `GuardDocKindHandler` **delegiert an den
  parse-only GraalJS-Validator** (`JsValidationService`) — dasselbe
  `Source.newBuilder + Context.parse` wie im Executor. Begründung: die Punkte
  sind nicht einheitlich — STOP/TERMINATE und START fail-open (Skriptfehler
  wird absorbiert, der Guard läuft still nie), COMMAND fail-closed (Skript-
  fehler bricht den Command). Ein Syntax-Finding ist beides wert. Der Fix am
  Der Fix am Validator (`js.top-level-await` + experimental gate wie im Executor)
  verhindert False-Positives: die gebündelte `llm-judge.js` versandte mit
  Top-Level-`return` — ein GraalJS-SyntaxError, den fail-open schluckt, der
  Guard lief still nie; das Skript ist repariert (if/else statt Early-Return).
- **Wizards** (`vance-wizard`, neu, `wizardSettingsProvider.ts`):
  `_vance/wizards/`, flach — **der erste Bereich mit User-Layer**: die
  Wizard-Cascade ist `project → _user_<login> → _vance → classpath`, und der
  User-Scope des Panels ist exakt die `_user_`-Ebene; derselbe Provider bedient
  alle drei Scopes unverändert. Server-Handler `WizardDocKindHandler` läuft
  über eine `validateBody`-Naht am kanonischen `WizardLoader.parse` — ein
  Finding ist das, was der Loader mit WARN überspringt (lokalisiertes
  title/description, mind. ein Field, Pebble-kompilierendes `promptTemplate`).
**Vererbte Einträge (Vertrags-Erweiterung).** Bisher listete jeder Bereich
nur die Dokumente des gewählten Scopes. Für Kinds mit Kaskade ist das zu
wenig: wer ein Projekt wählt, will auch sehen, was es vom Mandanten oder aus
den mitgelieferten Defaults erbt. Ein Provider darf deshalb neben seinen
`SettingsDocRow`s (`documentId`, der Scope besitzt das Dokument) auch
`SettingsInheritedRow`s liefern — `inherited: 'tenant' | 'bundled'`, **ohne**
`documentId`; `list` liefert `SettingsAreaRow[]` (die Union). Der Host zeigt
geerbte Zeilen unter den eigenen, mit Herkunfts-Badge, ohne Löschen und ohne
Öffnen; die einzige Aktion ist **„Hier überschreiben“** → der optionale
Provider-Hook `override(scope, row)` legt eine lokale Kopie mit dem
aufgelösten Inhalt an und liefert ihre `SettingsDocRow`, der Host öffnet sie
sofort. Die Kopie schattiert das Original nur in diesem Scope; wer sie löscht,
bekommt das geerbte zurück. Geerbte Zeilen ohne `override` wären eine
Sackgasse — der Vertrag koppelt beides. Bestehende Provider bleiben
unverändert (`SettingsDocRow` ist derselbe Typ wie vorher, nur mit
`inherited?: undefined` als Diskriminator). Kandidaten für denselben Weg:
Prompts, Recipes, Themes — dort steht er noch aus.

**Vierzehnter Bereich: Server-Tools** (`vance-server-tool`, neu, Kern-Client;
`serverToolSettingsProvider.ts`, `ServerToolFormView.vue`, `serverToolCodec.ts`)
— hat die eigene Seite `tools.html` **ersetzt**. `_vance/server-tools/`, flach,
**typed**: das Formular der alten Seite als Kind-View (Typ, Beschreibung,
Aktiv/Primary, Pack-Vorgaben, Labels, jetzt auch `promptHint`), für
`mcp_server` das strukturierte Server-Formular mit JSON-Umschalter, Login-Block
und Verbindungstest (mcp-client-oauth.md §6), für alle
anderen Typen JSON-Parameter mit dem Parameter-Schema des Typs. Modell ist die
ganze YAML-Map; der Codec schreibt in der Reihenfolge des Server-Writers
(`ServerToolConfigYamlWriter`), damit Diffs gleich aussehen. Der **erste
Bereich mit vererbten Zeilen**: eigene Dokumente kommen aus
`documents/folder`, die Kaskade samt Tier aus der unveränderten Admin-Liste
(`GET admin/projects/{p}/server-tools`, `source` `TENANT`/`BUNDLED`);
`override` liest das aufgelöste Tool (`GET …/server-tools/{name}`) und schreibt
es als Dokument in den Scope. `create` sät einen **abgeschalteten** MCP-Server
(ein Server ohne URL würde beim ersten Lookup scheitern). Nur Tenant- und
Projekt-Layer — die Kaskade hat keine User-Schicht.
Gespeichert wird über die Dokument-Pipeline; die Registry folgt über den
bestehenden `ServerToolDocumentListener`. Weil die Admin-REST bisher der
einzige prüfende Schreibweg war, prüft jetzt `ServerToolDocKindHandler`
dasselbe am Dokument: `ServerToolLoader.validateYaml` (was der Loader still
überspringen würde) und den Typ gegen die `ToolFactoryRegistry` (was
`ServerToolService` ablehnt). Login und Test wirken auf den **gespeicherten**
Stand (der Server löst das Tool per Name auf) — die View sagt das. Der
MCP-Login kehrt über `returnTo` mit `mcpLogin=1` auf genau die offene Ansicht
zurück (Settings-Eintrag oder Cortex-Tab). Die Admin-REST
(`/admin/projects/{p}/server-tools…`) bleibt unverändert bestehen.

**MCP-Packs und Skills sind keine Bereiche** (Entscheidung): MCP-/REST-Packs
sind Client-Dateien des Foot (`.vancetope/foot-tools/`), kein Dokument im
Scope; Skills sind kit-gebundelte Manuals, kein Konfigurations-Dokument.
Beide haben nichts, was ein Bereich inventarisieren könnte.

**Perspektivisch (bewusst noch nicht):** die Bereichs-Deklaration serverseitig
mittragen und fail-fast beim Boot validieren (wie der Setting-Form-Loader).
Bis dahin ist der Client-Registry-Eintrag die Wahrheit.

**Standard-Shell-Verhalten (Fokus-Modell):** Die Settings-Page fährt die
EditorShell im Standard-Modus wie jeder andere Editor (Cortex, Chat,
Insights, Tools, Runs, …): `focus-model="auto"` + `v-model:focus-zone` +
`full-height` (Spec `web-ui.md` §7.2.1). Damit kollabieren auf kleinen
Viewports (≤900px) die Seitenleisten auf 0, die Reclaim-Handles an den
Zonenrändern holen sie zurück, die fokussierte Zone hebt sich ab — und die
Projekt-Auswahl links meldet `@focus-main`, sodass das Wählen eines Projekts
zurück in den Content springt. Die linke Seitenleiste ist die überall
genutzte `ProjectListSidebar`.

**Kontext-Hilfe über das Standard-Drawer** (Resolution in `settingsHelp.ts`):
Die Settings-Page nutzt den **helpPath-Prop der EditorShell** — dasselbe
„?“-Toggle in der Topbar, derselbe Drawer, derselbe `useHelp`-Load wie im
Cortex. Der Settings-Beitrag ist nur die **Auflösung**, welche Datei der
Kontext will (drei Ebenen):

1. **Entry offen** → `doc-kind-<kindId>.md` — die **Cortex-Konvention**:
  exakt dieselbe Datei, die der Cortex-Help-Tab für dieses Dokument zeigt.
  Eine Datei pro Dokumentart, ein Ort zum Pflegen.
2. **Bereich offen** (Entry-Liste) → `settings-area-<areaId>.md` — was dieser
  Bereich konfiguriert, Namens-Konventionen, Kaskade, Fallstricke. Ohne
  Cortex-Pendant.
3. **Sonst** (Bereichsliste, Forms/Properties/Erweitert) → `settings.md` —
  die Seite selbst.

Ein Pfad-Wechsel lässt den Drawer, wie der User ihn gesetzt hat, offen und
tauscht den Text (EditorShell-Vertrag). Fehlende Dateien sind ein „noch keine
Hilfe“-Hinweis, kein Fehler — die Hilfe wächst inkrementell. Alle Bereiche und
ihre Editor-Dokumentarten sind abgedeckt; die Feed-Quellen-Hilfen liegen im
**Centauri-Addon** (Classpath-Ressourcen wandern mit dem Addon,
`ClassPathResource` findet sie).

### 3.2 Der Tab „Settings“ — Setting Forms

`GET /brain/{tenant}/setting-forms?projectId=<projectId>` — unverändert.
Ohne Parameter (= Tenant-Row) gilt der Tenant-Kontext; für die User-Row
wird `_user_<login>` als `projectId` übergeben, wodurch `availableIn`-Globs
(`_user_*`) und die Live-Cascade-Werte korrekt filtern. Klick auf eine Card
öffnet das Form **inline** (`SettingFormView.vue`, unverändert wiederverwendet)
mit Zurück-Button; Apply/Validate/Reset laufen über die bestehenden
Setting-Forms-Endpoints.

### 3.3 Der Tab „Projekt/Mandant“ — Verwaltung (nur Tenant- und Projekt-Scopes)

Der komplette Verwaltungs-Port der Scopes-Page, mit denselben Backends und
i18n-Keys (`scopes.project.*`, `scopes.group.*`, `scopes.tenant.*`,
`scopes.kit.*`, `scopes.sessionGroups.*` — das Vokabular der Scopes-Page
lebt hier weiter):

- **Tenant-Card** (`TenantCard.vue`, Tenant-Scope): Name read-only, Titel,
  Enabled, Speichern über `admin/tenant` (`useAdminTenant`).
- **Group-Card** (`GroupCard.vue`, bei gewählter Gruppen-Row): Name
  read-only, Titel, Enabled, Löschen (reserved Group `archived` ist
  read-only) über `admin/project-groups` (`useAdminProjectGroups`).
- **`ProjectTab.vue`** (Projekt-Scope):
  - Properties-Card: Titel, Enabled, Gruppe (Move), die read-only Fakten
    (Status, Pod, beansprucht, Lifecycle-Typ + Erklärung, Placement-
    pending, erstellt) über `admin/projects` (`useAdminProjects`);
    Speichern via `PUT`, Archivieren via `archive` (confirm-guarded),
    **Kopieren** (Dialog mit Report — bleibt offen, weil der Report der
    Punkt der Operation ist; der Öffnen-Button springt zum Kopie-Projekt).
  - Sprachen-Card: `chat.language` / `content.language` als Dropdowns über
    die Settings-REST (`useScopeSettings`, Projekt-Wire-Scope) — „nicht
    gesetzt“ löscht den Override, die Cascade fällt nach außen. Sprachnamen
    aus `Intl.DisplayNames`, keine zweite Label-Tabelle.
  - Session-Groups-Card: Liste (mit Session-Zähler), Umbenennen inline,
    Löschen (confirm), Anlegen mit Slugify — `admin/session-groups`
    (`useSessionGroups`).
  - `KitAdminSection.vue`: installierte Kits (Signatur-Status, Lizenz-Ablauf,
    Origin-Artefakte), Installieren (Projekt-Picker für `project:`-Quellen +
    Library-Picker + Git-Form), Update/Einzeln/Alle, Apply (trackInstall
    aus), Export (Quellen-Rolle), Uninstall (prune-Frage), Per-Kit-Config
    (Update-Policy-Regeln, sortIndex) — über `useKitAdmin` /
    `useKitSourceProjects`, unverändert wiederverwendet.
  - `ToolTemplatesSection.vue`: der Tool-Template-Katalog
    (`_tenant/config/tool-templates.yaml`) mit Suche, Eingabe-Dialog,
    Vorbelegung aus dem letzten Apply und Ergebnis-Report — **ersetzt die
    eigene Seite `tool-templates.html`**. Steht neben den Kits, weil ein
    Template ein Kit mit Formular ist: es installiert Dokumente, Settings und
    Server-Tools in den Scope — eine Aktion am Scope, kein Bereich. Ziel ist
    der Scope selbst (das freie Projekt-Feld der alten Seite entfällt); im
    Mandanten-Scope steht die Sektion unter der Tenant-Card und schreibt nach
    `_tenant`. Der Katalog ist Tenant-Admin-only — bei `403` bleibt die
    Sektion verborgen. Backend (`admin/tool-templates/*`) unverändert.

Der Tab ist **scope-gegart**: er erscheint nur für Tenant- und Projekt-
Scopes (Label „Mandant“ bzw. „Projekt“ — der Scope, nicht ein generisches
Wort); eine URL mit `tab=properties` auf der User-Row fällt auf den
Settings-Tab zurück (`effectiveTab`), und ein Scope-Wechsel mit offenem
Tab landet auf dem Settings-Tab.

**Sidebar im Edit-Modus:** die wiederverwendete `ProjectListSidebar`
(`edit-enabled`, `show-group-rows`) bringt Projekt-/Gruppen-Anlegen (mit
Kit-Katalog-Dropdown), Drag&Drop-Move und die Status-Badges (deaktiviert,
archiviert, ⏳ wartet auf Pod) mit; die Settings-Page reagiert auf
`@data-changed` wie früher die Scopes-Page (Reload, Auswahl, Banner — inkl.
„angelegt, wartet auf Platzierung“).

### 3.4 Der Tab „Aktionen“ — Operator-Aktionen (nur Tenant- und Projekt-Scopes)

Operator-Befehle hinter einem **Backend-SPI**: jede Aktion ist ein
`AdminAction`-Spring-Bean im Brain (id, mehrsprachige title/description-
Maps mit `en`-Fallback, Scope-Typ, run) — die Registry sammelt alle Beans,
Addons können welche beisteuern, ohne Host-Code. REST:
`GET admin/actions` (Deskriptoren) und `POST admin/actions/{id}?projectId=…`.
Der Controller enforced ADMIN auf Tenant (und bei Projekt-Läufen auf das
Projekt); eine `TENANT_ONLY`-Aktion mit projectId ist ein 400, bevor sie läuft.

Das Ergebnis ist **eine generische Form für alle Aktionen**
(`AdminActionRunResultDto`: ok, summary, Items mit key/ok/detail/durationMs)
— der Tab rendert jede Aktion, ohne sie zu kennen. Ein Befund (fehlgeschlagener
Modell-Ping) ist ok=false mit HTTP 200; nur Ausführungsabbrüche werden Errors.

Aktionen (v1):
- **`model-catalog-refresh`** (TENANT_ONLY) — sofortiger Katalog-Reload statt
  30-Minuten-Timer. Aus dem Profile hierher migriert.
- **`model-discovery`** (TENANT_ONLY) — ein Discovery-Lauf über den Tenant
  (walkt alle Projekte, schreibt `_vance/model-auto/`). Aus dem Profile migriert.
- **`model-check`** (TENANT_AND_PROJECT) — prüft **nur die konfigurierten
  Aliase** (`ai.alias.*`, z.B. default:code), nicht den ganzen Katalog:
  jeder Alias wird aufgelöst wie ein Spawn ihn auflösen würde, jedes
  **verschiedene** Zielmodell bekommt genau einen minimalen Call („Hallo“).
  Bounded parallel (5, je 20 s Deadline).
- **`research-check`** (TENANT_AND_PROJECT) — eine minimale Untersuchung über
  denselben Dispatcher wie die Research-Tools; Mandant prüft `_tenant`.

Der Tab ist scope-gefiltert: auf Projekt-Zeilen verschwinden TENANT_ONLY-Aktionen,
User-Scope zeigt den Tab nicht. Die URL `tab=actions` ist Zustand wie überall.

### 3.5 Der Tab „Erweitert“ — Raw-Editor


Freies Key/Value-Editieren pro Scope über die bestehende
`AdminSettingsController`-Oberfläche (`useScopeSettings`-Composable, ohne
Änderung wiederverwendet): Liste, Inline-Edit, Löschen, Anlegen mit Typwahl.
Derselbe Editor wie der Raw-Tab der alten Scopes-Page — als **neue,
eigenständige Komponente** gebaut (`RawSettingsPanel.vue`), nicht aus
`ScopesApp.vue` extrahiert.

Semantiken wie in der Scopes-Page: leer bei verschlüsselten Typen heißt
„nicht ändern"; `""` bei Klartext-Typen ist das explizite
Cascade-Breaker; `null`-Werte kaskadieren weiter (Anzeige unterscheidet
„leer — erbt" von „leer — erbt nicht").

**Permission-Hinweis:** das Listen des Admin-Settings-REST erfordert
Tenant-ADMIN (bestehendes Verhalten, gleiche Backend-Regel wie die
Scopes-Page). Nutzer ohne diese Rolle sehen im Raw-Tab die Fehlermeldung
des Endpoints — die geführten Forms bleiben nutzbar, sie autorisieren pro
Scope beim Apply.

---

## 4. Navigation — die URL ist der Zustand

Die Seite folgt dem Cortex-Vertrag (`cortexUrl.ts`): **die URL ist der
State**, kein versteckter Session-Speicher. Besitzer des Query-Vertrags ist
`settingsUrl.ts` (Parse/Serialize/Push/Replace an einem Ort):

| Parameter | Bedeutung |
|---|---|
| `scope` | `tenant` \| `user` \| Projektname (jeder Nicht-Keyword-Wert) |
| `tab` | `areas` (Bereiche) \| `properties` (Verwaltung, nur Tenant/Projekt) \| `actions` (Aktionen, nur Tenant/Projekt) \| `raw` (Erweitert); fehlt = Settings (Forms, Default, wird nicht serialisiert) |
| `form` | Name des geöffneten Setting Forms; fehlt = Form-Listing |
| `area` | Kind-Id des geöffneten Bereichs; fehlt = Bereichs-Liste |
| `entry` | Document-Id des geöffneten Entrys; fehlt = Entry-Liste |
| `group` | Gewählte Projektgruppen-Row (nur sinnvoll mit `scope=tenant&tab=properties`); fehlt = keine Gruppe. Wird bei jedem Scope-Wechsel gestrichen. |

Folge-Verhalten: Browser Back/Forward navigiert zwischen besuchten
Scopes/Formularen, F5 hält den Zustand, geteilte Links reproduzieren die
Sicht. Ein Stale-Form (Scope-Wechsel, Listing hat das Form nicht mehr)
wird aus dem View gestrichen statt tot gerendert.

**Deep-Link aus dem User-Menu:** der Topbar-Menüeintrag „Einstellungen"
baut `editorHref('settings', { scope: 'user' })` — damit ist er kein
Sonderfall, sondern eine der gewöhnlichen Adressen dieser Seite.
`editorHref` (`platform/editorHref.ts`) ist der eine Ort für Surface-URLs;
`settings` ist eine `StandaloneSurface` mit eigenem Vite-Entry
(`settings.html`).

---

## 5. UI-Struktur

```
settings.html (Standalone-Surface)
└── EditorShell (Pflicht-Shell)
    ├── Sidebar
    │   └── ProjectListSidebar (Komponente wiederverwendet: Gruppen-Rows,
    │       Filter, Edit-Modus: Anlegen + Drag&Drop-Move, Kit-Katalog,
    │       Status-Badges)
    └── Main
        ├── Scope-Header (Label + Wire-Id) + Banner
        ├── Tab-Leiste: Bereiche | Settings | Projekt/Mandant* | Erweitert
        │             (* nur Tenant-/Projekt-Scopes, Label = der Scope)
        ├── Bereiche: Bereichs-Liste → Entry-Liste (+Hinzufügen/Löschen)
        │   └── Entry geöffnet: Zurück + AreaEntryView (Inline-Kind-View)
        ├── Settings: Form-Listing nach Kategorie
        │   └── Form geöffnet: Zurück + SettingFormView
        ├── Projekt/Mandant:
        │   ├── Gruppe gewählt (group=…): GroupCard
        │   ├── Tenant: TenantCard, ToolTemplatesSection
        │   └── Projekt: ProjectTab — Properties-Card (Titel, Enabled,
        │       Gruppe, Fakten, Archivieren, Kopieren), Sprachen-Card
        │       (chat/content.language), Session-Groups-Card,
        │       KitAdminSection (installierte Kits, Install/Update/Export,
        │       Per-Kit-Config), ToolTemplatesSection
        └── Erweitert: RawSettingsPanel
```

Komponenten-Regeln nach `agent/face.md`: Primitives aus `@vance/components`,
DaisyUI nur in den erlaubten Verzeichnissen, i18n im eigenen
`settings.*`-Namespace (en + de), alles user-facing übersetzt.

---

## 6. Cutover-Stand und Offenes

- **Scopes-Page ist weg:** die Parität ist vollständig (Tenant-, Group-,
  Projekt-Card inkl. Sprachen, Session-Groups, Copy, Kits, Raw-Editor,
  Setting-Forms-Listing, Create/Move/Badges) und die Link-Prüfung ist
  gelaufen — `scopes.html`, `setting-forms.html` samt Apps und
  Vite-Entries sind gelöscht; `editorHref` kennt die Surfaces nicht mehr.
  Alle Einstiege (Landing-Tile, Megadodo-Kit-Link, User-Menu) zeigen auf
  `settings.html`. Die `scopes.*`-i18n-Keys, die die portierten Komponenten
  nutzen, leben weiter; toter Seiten-Ballast (`scopes.settingsPanel.*`,
  `scopes.sidebar.*`, …) ist entfernt.
- **Tools- und Tool-Templates-Seite sind weg:** `tools.html` und
  `tool-templates.html` samt Apps, Vite-Entries, `editorHref`-Surfaces und
  Landing-Kacheln sind gelöscht. Server-Tools sind ein Bereich (§3.1), die
  Templates eine Sektion im Projekt/Mandant-Tab (§3.3). Die Hilfe der alten
  Seite lebt als `doc-kind-vance-server-tool.md` weiter, dazu
  `settings-area-vance-server-tool.md`.
- **Keine serverseitige Kind-Deklaration** (siehe §3.2) — client-Registry
  bleibt die Wahrheit bis zum Nachziehen.
- **Bereiche erweitert (erledigt):** KI-Modelle, Recipes, Chat-Themes,
  Report-Themes und Prompts (Kern-Client, pfad-basierte Inventare) sind als
  `settingsProvider`-Beiträge da; MCP-Packs und Skills sind bewusst keine
  Bereiche (keine Konfigurations-Dokumente, §3.1).
- **Offen:** Kategorie-Vokabular der Bereiche (grobe Gruppen im
  Bereichs-Listing) und die serverseitige Bereichs-Deklaration (§3.1).

---

*Siehe auch: specification/public/settings-panel.md
(Design-Historie, Strangler-Phasen, Parity-Checkliste) |
specification/public/settings-panel.md (Implementations-Doku)*
