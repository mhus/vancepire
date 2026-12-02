# Regeln — Web-UI (`vance-face`) und der Client-Workspace

> Gilt bei jeder Arbeit unter `client/` (= `client/`).
> Vollständige Produkt-Spec: `specification/public/web-ui.md`. Hier stehen nur
> die Regeln, nicht die Beschreibung der Oberfläche.
>
> Geteilte Regeldatei: von `CLAUDE.md` und `AGENT.md` referenziert.

## Verortung

Der Client ist **kein Maven-Modul** — Java-Devs müssen Node nicht installiert
haben. Er ist ein pnpm-Workspace, dessen Root `` ist (**nicht**
`client/`), Workbench-Symlink `client/`.

## Stack

| Komponente | Technologie |
|-----------|-------------|
| Workspace | pnpm (kein Turbo, kein Nx) |
| Sprache | TypeScript |
| UI-Framework | Vue 3 |
| Build | Vite (ein Arbeitsbereich-Entry mit vue-router plus ein HTML-Entry je Einzelseite) |
| Styling | Tailwind 3 + DaisyUI |
| State | Pinia |
| i18n | vue-i18n |
| Tests | vitest (`pnpm -r test`, läuft in `pnpm -r build` mit) |
| Auth | JWT, Refresh über `/brain/{tenant}/refresh`; Storage plattform-spezifisch via `configurePlatform()` (Web: `localStorage`) |
| HTTP | fetch-Wrapper in `@vance/shared/rest`, Base-URL via `configurePlatform()` |
| WebSocket | `@vance/shared/ws` — Browser-`WebSocket`-API |
| Code-Editor | CodeMirror 6 (md, json, yaml, java, js, ts, py, sql, xml, …) |
| Markdown | marked + dompurify (Sanitize) |
| Mindmap / Tree | markmap-lib + markmap-view |
| Graph | @vue-flow/core + @dagrejs/dagre |
| PDF | native browser viewer (`<iframe>`) |
| Drag & Drop | vue-draggable-plus |

## Packages

```
(pnpm-Workspace-Root = Repo-Root)
  pnpm-workspace.yaml · package.json · tsconfig.base.json
  client/packages/
    generated/         @vance/generated      TS-Interfaces, vom Maven-Plugin generiert. index.ts handgepflegt.
    shared/            @vance/shared         Plattform-neutral: auth, rest, ws, speech, storage, platform,
                                             nav, kindCodecs, safeUrl. Hosts binden Storage + REST-BaseURL
                                             via configurePlatform({ storage, rest }) am Boot.
    components/        @vance/components     Die V*-Primitives + CodeEditor + FormFields.
    kind-registry/     @vance/kind-registry  Document-Kinds (registerKind / resolveKindFor).
    runner-registry/   @vance/runner-registry RunAdapter-SPI für die Cortex-Execute-Leiste (JS, Python, …).
    age/               @vance/age            age-Verschlüsselung im Browser.
    vance-face/        @vance/vance-face     Die Web-UI selbst.
```

`@vance/shared` ist plattform-neutral. Die Apps von Vancetope laufen gegen diese Web-UI; die Brücken zum Wrapper
(`window.vanceFacelift`, Desktop-Bridge, Produktkennung in der Runtime-Config) bleiben deshalb unverändert.

## Dependency-Regeln (hart)

| Package | Darf abhängen von |
|-------|-------------------|
| `@vance/generated` | **nichts** (keine Runtime-Deps) |
| `@vance/shared` | `@vance/generated`. **Plattform-neutral**: kein Vue, kein Tailwind, kein DaisyUI, keine direkten Browser-APIs. Plattform-Bindings (Storage, REST-Config) injiziert der Host via `configurePlatform()` |
| `@vance/components` | `@vance/shared` + Vue 3 + Tailwind + DaisyUI. **Kein** Zugriff auf vance-face-Interna (Stores, Composables) |
| `@vance/vance-face` | `@vance/shared` + `@vance/components` + Vue 3 + Pinia + Editor-Bibliotheken (CodeMirror, VueFlow, markmap, marked, …) — **kein direkter REST/WS-Code**, alles geht durch `@vance/shared` |

## Arbeitsbereich vs. Einzelseiten

`vance-face` zerfällt in **zwei Klassen** (`specification/public/web-ui.md` §3):

- **Arbeitsbereich** — *eine* Anwendung mit Routen: `index.html` bedient `/`
  (Landing), `/cortex`, `/chat`, `/inbox`, `/documents`. Ein Wechsel dazwischen
  lädt die Seite nicht neu und **hält den WebSocket**.
- **Einzelseiten** — ein eigener HTML-Entry je Seltenes (`ls packages/vance-face/*.html`):
`login`, `connected-accounts`, `insights`, `profile`, `runs`, `settings`, `users`. Server-Tools und
Tool-Templates sind Teil von `settings`.

**Namensregel: was an `/` hängt, heißt `index.html`.** Deshalb trägt der
Arbeitsbereich den Namen und der Login heißt `login.html` — die
nginx-Konfiguration bleibt dadurch unverändert. Der Login ist bewusst ein
eigenes Bundle: er muss booten, wenn der Arbeitsbereich es nicht kann.

Admin-Action-Buttons (z.B. `POST /brain/{tenant}/admin/ai-models/refresh`) leben
im `profile.html` unter „Aktionen".

## UI-Konsistenz: Pflicht-Shell + Pflicht-Komponenten

Damit Editoren nicht visuell auseinanderdriften (siehe nimbus, wo jeder Editor
seinen eigenen Header baute), gilt hart:

- **`<EditorShell>`** ist das einzige erlaubte Top-Level-Layout für jeden Editor
  (außer `index.html`, das vor dem Login keinen Tenant kennt). Topbar,
  Sidebar-Slot, Main-Slot, Right-Panel-Slot — Geometrie ist in der Komponente
  zentralisiert. Niemand baut sein eigenes `<header>`.
- **Primitives kommen aus `@vance/components`** (`VButton`, `VInput`,
  `VTextarea`, `VSelect`, `VCombobox` (filterbares Select mit Freitext,
  für `allowCustom`-Fields in FormFields), `VCheckbox`, `VToggle`, `VRange`,
  `VFileInput`,
  `VAlert`, `VCard`, `VBadge`, `VModal`, `VDropdown`, `VEmptyState`,
  `VDataList`, `VPagination`, `VBackButton`, `VSideTabs`, `VTagEditor`,
  `VColorPicker`, `VEmojiPicker`, `VLinkPicker`, `VShareButton`, `CodeEditor`,
  `FormFields`). Aktuelle Liste: `ls packages/components/src/`.
  In `packages/vance-face/src/components/` liegen die **Domain**-Bausteine
  (`EditorShell`, `MarkdownView`, `SessionHeader`, `KindBox`, …); dessen
  `index.ts` re-exportiert `@vance/components` mit, damit `@components`-Importe
  weiter gehen. **Addon-Flächen importieren die Primitives direkt aus
  `@vance/components`**, nie über den Barrel einer Anwendung.
- **DaisyUI-Klassen** (`btn`, `input`, `alert`, `card`, `dialog`, `modal`,
  `select`, `checkbox`, `textarea`, `file-input`, `badge`, `tabs`, `navbar`)
  sind **nur** in `packages/components/src/` und
  `packages/vance-face/src/components/` erlaubt. Überall sonst verboten;
  Templates nutzen die Primitives plus reine Tailwind-Layout-Klassen (`flex`,
  `grid`, `gap-*`, `p-*`).
- **Code-Review-Block:** ein PR mit DaisyUI-Klassen außerhalb der zwei
  Verzeichnisse wird nicht gemerged. Style-Guide: `specification/public/web-ui.md` §7.
- **Aussehen nach `specification/public/corporate-design.md`** — vor jeder
  UI-Arbeit lesen. Kurzform: Grau ist die Oberfläche, Navy der einzige Akzent;
  höchstens ein Primär-Button pro Ansicht; Icons nur aus Lucide (über `VIcon`),
  **keine Emojis oder Unicode-Pfeile als Icons**; Werkzeugleisten = Icon-Buttons
  mit Tooltip, Dialoge = Text-Buttons; Blöcke als Gruppen mit Haarlinien, Schatten
  nur für Schwebendes; keine Tailwind-Palettenfarben (`bg-blue-500`).
- **Bausteine der CI** (alle aus `@vance/components`): Icons nur über
  `<VIcon name="…">` mit einer **Bedeutung** aus `icons.ts` (`delete`,
  `add-folder` — nie ein Lucide-Name, nie ein Emoji); reine Icon-Aktionen über
  `<VIconButton icon="…" label="…">` (Label ist Pflicht); `VButton` nur mit
  `primary` (höchstens einer pro Ansicht) / `secondary` / `plain` / `danger`
  (`filled` nur im Bestätigungsdialog) — andere Varianten gibt es nicht, der Typ
  erzwingt das; Leisten über `VToolbar`,
  Einstellungen/Details über `VGroup` + `VGroupRow`. Fehlt eine Bedeutung in
  `icons.ts`, dort ergänzen. Referenz: `/preview.html`.
- **Dialoge** (corporate-design §6.4): `VModal` mit `title`/`description`,
  `size="sm"` für wenige Felder, Buttons **nur** im `#actions`-Slot (Formular
  per `form="…"`), höchstens ein Primär-Button — gleichwertige Antworten sind
  alle Sekundär. Modus-Umschalter = `VSegment`, Auswahllisten = `VGroup` +
  `VGroupRow` (`description`, `meta`, `navigates`). **Nie `window.confirm`** —
  `const confirmAction = useConfirm()` im Setup, dann
  `await confirmAction({ message, confirmLabel, danger })`.
- **Tokens, Theme, Schriften** liegen in `@vance/components`
  (`tokens.css`, `theme.css`, `fonts.css`); `fonts.css` wird aus dem JS-Einstieg
  importiert, nicht aus der Tailwind-CSS.
- **Markdown nur über den etablierten marked+DOMPurify-Pfad** rendern
  (`MarkdownView`). Jeder User-/LLM-Inhalt, der per `v-html` ins DOM geht,
  muss durch den Sanitizer — ein eigener Renderer daneben ist eine
  XSS-Lücke mit Extra-Schritten.
- **Bestehende Registries und host-injizierte Callbacks benutzen**
  (`@vance/kind-registry`, `@vance/runner-registry`, `vance:embed-component`,
  `resolveImageSrc`/`resolveEmbedDoc`). Kein YAML-Parsing und keine
  Server-Codecs in beliebigen Komponenten nachbauen — der Server ist die
  Single Source of Truth für das Format.

## Breiten auf den Wrapper, nicht aufs Feld

`VInput`/`VSelect`/`VTextarea` tragen selbst `w-full`, und Vue **mergt** ein
mitgegebenes `class` dazu statt es zu ersetzen. Ein `flex-1` aufs Feld
kollabiert deshalb das Nachbarfeld. Breite immer auf ein Wrapper-`div`.

## REST/WS-Aufteilung

WebSocket ist Leitkanal des Backends (`vancepire-foot` ist WS-only). REST darf
Funktionalität additiv duplizieren, ist aber Convenience für die Web-UI.
Web-UI v1: **Live-Updates ausschließlich im Chat-Editor** plus die explizit
gebauten Kanäle (`documents`, `pointers`, `signals`); alle anderen Editoren
laden REST-Snapshots und werden manuell refresht.
Details: `specification/public/web-ui.md` §3–§4, Kanal-Topologie
`specification/public/live-ws.md`.

## DTO-Generierung

`server/vancepire-api/pom.xml` aktiviert das `generate-java-to-ts-maven-plugin` in der
`generate-resources`-Phase und schreibt nach
`client/packages/generated/src/`; jedes `vancepire-addon-*` generiert
zusätzlich in sein eigenes `client/src/generated/`.

Zwei Fallen:

- Das Plugin überschreibt `.ts` pro annotierter Klasse mit
  Auto-Generated-Header, **löscht aber keine veralteten Dateien** — bei einer
  Java-Umbenennung muss die alte `.ts` **manuell** weg.
- `packages/generated/src/index.ts` ist **handgepflegt** und re-exportiert die
  Interfaces. Eine neue DTO-Klasse ist ohne Eintrag dort nicht importierbar.

## pnpm-Footguns

- Workspace-Root ist ``, **nicht** `client/`. Lockfile liegt dort
  und muss bei jedem Dependency-Bump mit-reconciled und committed werden.
- `pnpm.overrides` schlägt Ranges und **friert Patches ein**. Vue workspace-weit
  auf **einer** Version halten, indem die Ranges gleich gehalten werden — nicht
  per Override.
- `vue-tsc -b` ist incremental → zur Verifikation `--force` bzw. Cache löschen.
- Nach einem Vite-Upgrade `pnpm dev` testen, nicht nur den Prod-Build.

## Sprachen: nur Englisch wird gepflegt

**Bei jeder Änderung an UI-Texten nur `client/packages/vance-face/src/i18n/en.ts` anfassen.** Es gibt keine weiteren
Sprachdateien; sie kommen später per Skript.

- Labels in Modul-Level-Arrays (Tabs, Select-Optionen) gehören in ein `computed`.
- Datumsformate und Namen von Monaten und Wochentagen kommen aus `Intl.DateTimeFormat(locale.value, …)`.
- Vorsicht mit `t` als lokalem Namen, das verdeckt den Übersetzer.
- In einem Paket ohne `vue-i18n` kein `$t` im Template, dort `const t = useT()`.
- Jeder literale Key muss im Bundle existieren; `vue-tsc` prüft das nicht.

## Linting (ESLint)

Der Workspace läuft unter ESLint (Flat-Config):

- `eslint.config.mjs` am Repo-Root deckt `client/packages/*` ab.
- Aufruf: `pnpm lint` im Repo-Root. Stack: ESLint 10 +
  `eslint-plugin-vue` + `@vue/eslint-config-typescript` (typescript-eslint,
  **ohne** type-checked-Modus) + `@eslint/js`-Recommended.

Gilt:

- **Korrektheit statt Stil**: `js/recommended` + TS-`recommended` +
  `vue/flat-recommended`, aber Template-Formatierungsregeln aus und
  `vue/require-default-prop` aus (optionale Props ohne Default sind in
  Vue-3-TS idiomatisch). Keine Formatierungs-Debatte — Prettier wäre ein
  eigenes Thema.
- **`vue/no-v-html` ist ein Error** (XSS-Grenze): jede `v-html`-Stelle geht
  durch den Sanitizer-Pfad **oder** trägt ein Inline-Disable **mit
  Begründung** (`<!-- eslint-disable-next-line vue/no-v-html -- … -->`).
  Bei mehrzeiligen Elementen greift `disable-next-line` nicht auf der
  `v-html`-Zeile — dort Block-Form (`disable`/`enable`) nutzen.
- **Corporate Design ist ein Error** (`vance/corporate-design`,
  `vue/no-restricted-syntax`): im Template kein Emoji/Unicode-Symbol als Text
  (→ `VIcon`/`VIconButton`) und keine Tailwind-Palettenfarbe in `class` oder
  `:class` (→ `--v-*`-Token, z.B. `text-(--v-danger)`). Echte Ausnahmen (QR-Code
  braucht Weiß, `<option>` kann kein Icon) mit Inline-Disable **und Begründung**.
  Nutzer-Inhalte sind Daten, keine Template-Texte, und bleiben frei. In
  Ansichten (Web-UI) zusätzlich verboten: die
  DaisyUI-Klassen `btn`/`badge`/`alert` samt Modifikatoren (→ `VButton`,
  `VIconButton`, `VBadge`, `VAlert`). Die Button-Rollen erzwingt der Typ von
  `VButton`, nicht ESLint.
- **Ausgespart**: Generiertes (`packages/generated`, `**/src/generated`,
  `*.vue.d.ts`/`*.vue.js`), Build-Output (`dist`, `target`, `.__mf__temp`),
  Native-Bäume (`ios`, `android`) und Server-Runtime-JS
  (`server/**/src/main/resources` — app-libs, Guards, Admin-Surfaces mit
  injizierten Globals).
- Stale `eslint-disable`-Direktiven sind Fehler (`pnpm exec eslint --fix`
  räumt auf) — ebenso `no-unused-vars`-Discards: `_`-Präfix ist die
  vereinbarte Ausnahme.

## Bauen

Siehe `agent/build-test.md` („Web-UI").
Dev-Server: `cd client && pnpm --filter @vance/vance-face dev`.

## Was die Web-UI nicht macht (v1)

Cross-Tab-Sync, Live-Updates außerhalb der gebauten Kanäle, API-Versionierung,
PWA. Wenn ein Vorschlag in diese Richtung geht: **stoppen** und mit der
Spec-Erweiterung beginnen, nicht ad-hoc nachziehen.
