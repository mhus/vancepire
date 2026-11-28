# Vancetope Web-UI — Spezifikation

> Status: v1 Initial Draft. Diese Spec ist verbindlich für die Entwicklung der Web-UI unter `repos/vance/client/` (Symlink `client_web/`).

## 1. Ziele und Abgrenzung

Vancetope bekommt eine Browser-basierte UI als Ergänzung zu den bestehenden CLI-Clients (`vance-cli` v1, `vance-foot` v2). Die Web-UI ist ein separater Client, der **nicht** Feature-Parität mit den CLIs anstrebt. Sie nutzt das bestehende Backend (`vance-brain`) über REST und WebSocket.

**Was die Web-UI ist:**
- **Ein Arbeitsbereich plus eine Reihe eigenständiger Seiten.** Der Arbeitsbereich (Landing, Cortex, Chat, Inbox, Documents) ist *eine* Anwendung mit Routen; alles Seltenere — Profil, Scopes, Nutzer, Werkzeuge, Insights, Runs — bleibt ein eigener HTML-Entry. Der Schnitt folgt der Nutzungshäufigkeit, nicht einer Architektur-Idee: §3.
- Fokus auf visuelle Übersichten (Inbox, Process-Tree, Document-Liste) und auf Chat als Live-Erlebnis.
- Eingangstor für nicht-technische Mit-User in einem Tenant.

**Was die Web-UI explizit nicht ist (v1):**
- Kein Echtzeit-Status-Mirror der gesamten Backend-Welt — Live-Updates gibt es **ausschließlich im Chat**. Andere Editoren zeigen den Stand zum Zeitpunkt des Page-Loads und werden manuell refresht.
- Kein Cross-Tab-State-Sharing. Jeder Browser-Tab ist isoliert.
- Keine Offline-Fähigkeiten, kein Service-Worker, kein PWA-Manifest.
- Kein eigenes Auth-System. Ausschließlich JWT vom `/brain/{tenant}/access/{username}`-Endpoint.

Die bewusste Asymmetrie zur CLI: `vance-foot` hat Live-Updates für alles über WebSocket. Die Web-UI hat das nur für Chat. Das ist v1-Scope und wird in Folge-Versionen ggf. erweitert.

## 2. Architektur

### 2.1 Repository-Layout

```
repos/vance/client/                          (Workbench-Symlink: vance-wb/client_web)
├── pnpm-workspace.yaml
├── package.json                             (Root, devDeps + Workspace-Scripts)
├── tsconfig.base.json                       (gemeinsame Compiler-Optionen)
├── tsconfig.json                            (Project References)
└── packages/
    ├── generated/        @vance/generated
    ├── shared/           @vance/shared
    └── vance-face/       @vance/vance-face
```

**Workspace-Tool:** pnpm. Kein Turbo, kein Nx, keine Build-Orchestrierung außerhalb der pnpm-eigenen Filter (`pnpm --filter @vance/shared build`). Build-Reihenfolge ergibt sich aus den `dependencies`-Einträgen.

**Referenz:** `nimbus-wb/client_world` setzt dasselbe Pattern um (ohne den Engine-Teil) und dient als praktische Vorlage.

### 2.2 Package-Verantwortlichkeiten

| Package | Scope | Inhalt |
|---|---|---|
| `@vance/generated` | DTOs aus Java | TypeScript-Interfaces, generiert vom Maven-Plugin aus `vance-api`. Manuell gepflegter `index.ts`. Keine Logik. |
| `@vance/shared` | Client-Logik (UI-frei) | JWT-Storage, Refresh-Flow, REST-Client, WS-Connection-Manager, Persistence-Helpers. **Kein Vue, kein Tailwind.** Wiederverwendbar für späteren Electron-/Mobile-Client. |
| `@vance/vance-face` | Web-UI | Vue 3 + Vite + Tailwind + DaisyUI. Ein Arbeitsbereich-Entry mit Routen (vue-router) plus ein HTML-Entry je Einzelseite — siehe §3. Komponenten und Composables intern wiederverwendet. |

### 2.3 Dependency-Regeln (hart)

| Package | Darf abhängen von |
|---|---|
| `@vance/generated` | nichts (keine Runtime-Deps) |
| `@vance/shared` | `@vance/generated` |
| `@vance/vance-face` | `@vance/shared` (transitiv `@vance/generated`) |

**`@vance/vance-face` darf keinen direkten REST- oder WebSocket-Code enthalten.** Alle Netzwerk-Aufrufe gehen durch `@vance/shared`. Damit bleibt `@vance/shared` der einzige Ort für Auth-Header-Setzung, Reconnect-Logik und URL-Konstanten.

## 3. Editor-Inventar und Kanal-Mapping

Die Oberfläche zerfällt in **zwei Klassen**, und die Grenze ist die Häufigkeit, mit der ein Mensch
dorthin wechselt.

**Der Arbeitsbereich** — Landing, Cortex, Chat, Inbox, Documents — ist *eine* Anwendung
(`index.html`) mit Routen. Zwischen diesen fünf springt man den ganzen Tag; jeder Sprung war früher
ein voller Seitenaufbau, inklusive abgerissenem WebSocket, was die Anwesenheit dieses Nutzers **bei
allen anderen** flackern ließ. Als Routen kostet ein Wechsel nichts.

**Die Einzelseiten** — Profil, Settings, Nutzer, Insights,
Runs, Connected Accounts, OAuth-Provider, die OAuth-Consent-Seite, die Addon-Area — bleiben je ein eigenes Top-Level-HTML.
Dorthin wechselt man wenige Male am Tag, und der vollständige Abbau beim Verlassen ist dort ein
Vorteil.

**Der Login** (`login.html`) ist bewusst weder das eine noch das andere: er ist die einzige
Oberfläche, die booten muss, *wenn die andere es nicht kann*. Er trägt kein Addon-Manifest, keine
Kind-Registry, keinen WebSocket und keinen Tenant — ein Fehler im Arbeitsbereich-Bundle sperrt damit
niemanden aus.

**Namensregel:** was an `/` hängt, heißt `index.html`. Der Arbeitsbereich bedient `/`, trägt also
diesen Namen; der Login, der `/` verliert, heißt nach dem, was er tut. Das ist keine Kosmetik — die
nginx-Direktiven `index` und `try_files` zeigen ohnehin dorthin, sodass der Umbau die
Server-Konfiguration **nicht** angefasst hat.

Die verbindliche Liste:

| Editor | Adresse | Kanal | Live | Zweck |
|---|---|---|---|---|
| Login | `/login.html` | REST | – | Tenant-/User-Eingabe, Token-Mint, Weiterleitung auf `?next=`. Eigenes Bundle — siehe oben. |
| Landing | `/` | REST | – | Startseite des Arbeitsbereichs: gemerkte Dokumente, Editor-Liste, Addon-Kacheln (gefiltert nach Mandanten-Rolle via `minRole`; Insights/Users ab Rolle ADMIN, Settings/Runs nach UI-Level). Route, kein eigener Entry — sie ist der Knotenpunkt, über den man zwischen den Editoren wechselt. |
| Chat | `/chat` | **WS** + REST (History) | ✅ | Session-Chat mit dem Brain. Picker- und Live-Mode (siehe §6). Eine WS-Connection pro Tab. Streaming-Response. History-Snapshot beim Mount via REST. |
| Inbox | `/inbox` | REST | – | Drei-Spalten-Layout (Sidebar: Inbox / Tags / Archive / Team-Inbox je Team · Item-Liste · Item-Detail mit type-spezifischer Action-Bar — APPROVAL: Yes/No · DECISION: option-buttons · FEEDBACK: textarea+Send · plus Insufficient-Info / Undecidable / Delegate-Modal / Archive / Dismiss). Team-Inbox zeigt items anderer Team-Mitglieder (eigene Items leben in „Inbox"). |
| Documents | `/documents` | REST | – | Multi-Projekt-**Explorer**: Projekt-Sidebar + Ordner-Navigation (virtuelle Pfade) + Datei-Metadaten-Liste. Rendert **keine** Bodies — Zeilen-Klick öffnet das Dokument in Cortex. Multi-Select (Dateien **und** Ordner) mit Bulk-Aktionen (ZIP-Export gestreamt, Verschieben, Papierkorb — Ordner-Ops server-seitig chunked/cursor-basiert mit Fortschritt/Abbruch), Per-Zeilen-„⋯"-Menü (Auspacken bei ZIP, Umbenennen, Löschen), Finder-Drag&Drop-Upload und „+ Ordner" (virtuell). |
| Cortex | `/cortex` | **WS** + REST | ✅ (Chat) | Vereinte Chat + Document + Execute-Arbeitsumgebung pro Projekt. Eintritt aus dem Chat via *"In Cortex öffnen"* sowie direkt aus dem Datei-Explorer. File-Tree + Tabs mit dynamischem Doc-Type-Dispatch (kind-registry + hand-rolled Bindings) + persistentes Chat-Panel mit Help-Sub-Tab. **`kind: application`-Manifests öffnen direkt als immersiver App-View** (Calendar / Kanban / Slideshow Federation-Bundles via `application:<type>`-Kind-Registry-Eintrag) — kein separater Entry mehr, siehe doc-kind-application §7. Run-Button für `.js`/`.py` mit Live-Log; Validate + Hactar als JS-only-Aktionen. Spec: [cortex.md](cortex.md). **Ersetzt das frühere `scripts.html`**, das ersatzlos gestrichen wurde. |
| Profil | `/profile.html` | REST | – | Self-service Profil des eingeloggten Users: Identität, per-user Präferenzen (`webui.*` + `chat.language` + `display.timezone`), Speech-Settings, Team-Mitgliedschaften (read-only) sowie admin-getriggerte Aktionen (Model-Catalog Refresh/Discover). Details in §3.1. |

**Regel:** Neue Editoren folgen demselben Pattern. Wenn ein neuer Editor Live-Updates braucht, wird er WS-fähig — und es muss begründet werden, warum REST nicht reicht. Ohne Begründung bleibt es REST.

**Wo ein neuer Editor hingehört:** in den Arbeitsbereich, wenn man aus ihm heraus regelmäßig in einen
anderen der fünf wechselt; sonst eine eigene Seite. Die Frage ist nicht „ist er wichtig", sondern
„wird er *im Wechsel* benutzt".

### 3.0a Was der Arbeitsbereich verlangt

Fünf Regeln, jede aus einem Fehler entstanden, der ohne sie wieder entsteht.

**1. Der Router besitzt den Pfad, der Editor besitzt seine Query — aber geschrieben wird durch den
Router.** Jeder Editor verwaltet seinen URL-Zustand selbst (Cortex seine offenen Tabs, Chat seine
Session, Inbox den gewählten Thread). *Was* in der Query steht, entscheidet er; *wie* sie in die
Adresse kommt, nicht: `pushUrl`/`replaceUrl` aus `platform/navigate.ts`. Ein rohes
`history.pushState(null, …)` überschreibt den Zustandsblock, den vue-router auf jedem History-Eintrag
führt — danach zeigt die Adresszeile das eine und der Router erinnert sich an das andere, und der
Zurück-Knopf stellt seine Erinnerung wieder her. Gemessen: Chat mit Session verlassen und
zurückkommen ergab `/chat` ohne Session, der Chat kam leer hoch.

**2. Der Router filtert die Query nicht.** Wer navigiert, baut die Ziel-URL und ist die Autorität
darüber, was drin steht. Ein Filter „editor-eigene Parameter beim Sprung verwerfen" war einmal
eingebaut und hat drei Wege gebrochen, weil er genau die Parameter wegwarf, die ein Editor dem
anderen *absichtlich* schickt (`doc=`, `create=1`, `createDraft=1`, `sessionId=`). Ein veralteter
Parameter ist ein Fehler an der Aufrufstelle.

**3. Nichts, was im Arbeitsbereich bleibt, benutzt `window.location`.** Sprünge zwischen den fünf
Editoren gehen über `navigateTo`, Links bleiben echte `<a href>` und fangen den einfachen Linksklick
mit `handleShellLinkClick` ab — modifizierte Klicks nie, cmd-Klick heißt „neuer Tab". Beides fällt
ohne Router auf eine echte Navigation zurück, was auf den Einzelseiten das richtige Verhalten ist.

**4. Addons gehen über die Bridge.** Ein federiertes Addon kann das Navigate-Modul des Hosts nicht
importieren; `vanceNavigate()` aus `@vance/shared` ist der Weg (Muster wie `configureVanceWs`).
Anders als die WS-Bridge hat sie einen **Fallback** auf `location.href`, also auf das alte Verhalten
— ein Addon außerhalb des Arbeitsbereichs funktioniert weiter.

**5. Was einmal registriert wird, wird abgemeldet.** Eine Sitzung dauert jetzt einen Arbeitstag statt
einer Navigation; ein vergessenes `unsubscribe` lebt so lange mit. Der WS-Singleton endet mit dem
**Tab** (`pagehide` im `wsConnectionStore`), nicht mit einer Komponente — eine Komponente, die ihn
schließt, reißt ihn bei jedem Routenwechsel ab.

**Und ein Reset muss gebaut sein**, weil keiner mehr nebenbei passiert: ein fehlgeschlagener
Route-Chunk lädt neu (nach einem Deploy zeigt die alte Sitzung auf Dateinamen, die es nicht mehr
gibt), ein Versionswechsel wird angeboten statt erzwungen, und `login.html` bleibt der garantierte
harte Reset.

**Konsequenz:** `@vance/shared/ws` wird **nur** vom Chat-Editor importiert. Andere Editoren ziehen die WS-Lib gar nicht ins Bundle (Vite/Rollup macht Tree-Shaking pro Entry).

### 3.1 Profil-Editor (`profile.html`)

Die Self-Service-Profilseite (`ProfileApp.vue`). Autorisierungsmodell: **ausschließlich das eigene Profil** — jeder Endpunkt löst das Subjekt aus dem JWT-Claim auf, es gibt **keinen** `username`-Pfadparameter. Cross-User-Verwaltung läuft getrennt über `/brain/{tenant}/admin/users` (braucht `ADMIN`). Die Seite nutzt ausschließlich die Pflicht-Shell + Pflicht-Komponenten aus §7 (`EditorShell`, `VCard`, `VInput`, `VSelect`, `VCheckbox`, `VButton`, `VAlert`).

**Abschnitte (VCards):**

| Abschnitt | Controls | Persistenz |
|---|---|---|
| **Identität** | `tenantId` + `name` (read-only), Display-Name (`title`), E-Mail (`email`) | `PUT /profile` (Batch mit Save-Button; Status/Rollen sind hier nicht änderbar — keine Selbst-Eskalation) |
| **Präferenzen** | UI-Sprache (`webui.language`), Assistenten-Sprache (`chat.language`), **Zeitzone (`display.timezone`)**, Theme (`webui.theme`), Surface/UI-Level (`webui.uiLevel`, `standard|expert` — reine Aufräum-Präferenz; Befugnis bestimmt die Rolle), Dokumente in neuem Tab öffnen (`webui.document.openInNewTab`) | pro Control sofort via `PUT`/`DELETE /profile/settings/{key}` |
| **Speech & Audio** | Stimme (`webui.speech.voiceUri`), Rate (`webui.speech.rate`), Lautstärke (`webui.speech.volume`) — nur sichtbar wenn der Browser `SpeechSynthesis` unterstützt; Stimmen sind nach der aufgelösten `chat.language` gefiltert | pro Control sofort via `PUT`/`DELETE` |
| **Aktionen** (admin) | „Refresh AI Model Catalog" (`POST admin/ai-models/refresh`), „Discover AI Models" (`POST admin/ai-models/discover`) | direkter Trigger; der Server erzwingt `Action.ADMIN`, Client-Gating ist bewusst permissiv (ein 403 wird als Fehler angezeigt). Siehe [recipes](recipes.md) / Model-Catalog. |
| **Teams** | Liste der Team-Mitgliedschaften | read-only |

**REST-Contract** (alle unter `/brain/{tenant}/profile`, Subjekt = JWT-User):

- `GET /profile` → `ProfileDto` (`tenantId`, `name`, `title`, `email`, `teams`, `webUiSettings`). `webUiSettings` enthält alle `webui.*`-Keys **plus** die Allowlist-Extra-Keys (`chat.language`, `display.timezone`).
- `PUT /profile` — Identität patchen (`title`, `email`), Body `ProfileUpdateRequest`.
- `PUT /profile/settings/{key}` — ein einzelnes Setting schreiben, Body `ProfileSettingWriteRequest{value}`.
- `DELETE /profile/settings/{key}` — Setting löschen.

**Self-Service-Allowlist:** `PUT`/`DELETE settings/{key}` akzeptiert nur Keys mit `webui.`-Präfix **oder** aus der Extra-Allowlist (`chat.language`, `display.timezone`). Alles andere → `400`. So wird die Profilseite kein Backdoor in beliebige user-scope Settings (die `AdminSettingsController` mit Admin-Permission absichert).

**Konventionen:**

- **Default = Löschen.** Der Default-Wert eines Settings wird als *Abwesenheit* gespeichert: `theme=auto`, `uiLevel=standard`, UI-Sprache „Browser-Default" (`""`), `openInNewTab=true` → `DELETE`. Ein konkreter Nicht-Default → `PUT`. Hält die DB schlank.
- **Nach jeder Mutation `/me` neu laden.** `getActiveTheme`/`getActiveLanguage`/`getActiveUiLevel` und die Sprachausgabe-Werte lesen aus der `/me`-Antwort (unten); Theme/Locale werden zusätzlich sofort im DOM angewandt, ohne Reload.

**Der angemeldete User — `GET /brain/{tenant}/me[?project=]`.** Eine Antwort (`MeDto`) mit allem, was die Oberfläche über den User wissen muss: Identität (`username`, `tenantId`, `displayName`), Rollen (`tenantRole`; mit `?project=` die eigene `projectRole`), UI-Einstellungen (`settings`: `webui.*` plus die Allowlist-Extras) und die Status-Hinweise (`status`: LLM-Hauptschalter, Budget — mit `?project=` auf Projektebene, falls lesbar —, Speicher-Quota). Ersetzt den früheren Einstellungs-Schnappschuss im Cookie, `/home/status` und `/me/roles`.

- **Das `vance_data`-Cookie trägt nur Authentifizierungs-Fakten** — `username`, `tenantId`, die beiden Ablaufzeiten. Es wird nur bei Login und Refresh neu ausgestellt; alles, was sich anders ändern kann (Rolle durch einen Admin, Setting durch einen Agenten, Quota), wäre darin veraltet.
- **Stale-while-revalidate** (`platform/me.ts`): Die letzte Antwort liegt im `prefsStore` (Schlüssel `vance.me.snapshot`, an die Identität aus dem Cookie gebunden), damit eine Seite im ersten Frame Theme, Sprache und rollenabhängige Kacheln richtig hat. Der Boot (`bootWeb.ts`) lädt `/me` frisch; Theme und Locale folgen einer geänderten Antwort über `onMeChanged`. Der Login lädt `/me` vor der Weiterleitung, damit die erste Seite einen warmen Schnappschuss hat; Logout löscht ihn. Gleichzeitige Aufrufe teilen sich einen Request.
- **Nur Anzeige.** Der Server prüft jeden Zugriff selbst; `/me` gewährt nichts.
- **Zeitzone — Browser-Default-Seed.** Ist `display.timezone` beim ersten Laden nicht gesetzt, persistiert die Seite einmalig die Browser-Zone (`Intl.DateTimeFormat().resolvedOptions().timeZone`), damit auch headless-Turns (Scheduler, Auto-Wakeup) und der Current-Date-Block die echte Zone bekommen — analog zum Foot-`/timezone`-Seed. Der Selektor listet die volle IANA-Liste (`Intl.supportedValuesOf('timeZone')`). Semantik + Konsumenten: [settings-system](settings-system.md) (`display.timezone`), [prompt-caching](prompt-caching.md) §5b, [scheduler](scheduler.md) §10c.

## 4. REST/WS-Aufteilung

> **WS-Architektur:** Client-WS auf `/brain/{tenant}/ws` mit Multi-Channel-Envelope (`LiveEnvelope`, v1 nur `session`-Channel aktiv). Wire-Format und Cross-Pod-Routing sind separat in [live-ws.md](live-ws.md) spezifiziert; die WS-Abschnitte in diesem Web-UI-Dokument hier konzentrieren sich auf den Browser-Lifecycle und das Editor-Shell-Integration.

### 4.1 Allgemeine Regel

WebSocket ist der Leitkanal des Backends — `vance-foot` (CLI v2) ist WS-only und der gesamte CLI-Funktionsumfang ist über WS erreichbar. REST-Endpunkte sind ein **additiver Convenience-Layer für die Web-UI**:

- REST darf Funktionalität duplizieren, die parallel auch via WS verfügbar ist.
- REST ist der bevorzugte Kanal für statische Listen, große Payloads, Bestandsabfragen ohne Live-Aspekt.
- WebSocket bleibt der einzige Kanal für Streaming, Live-Status, Push-Events und alles, was der CLI-Client braucht.
- Bei Konflikten gewinnt WS — neue Backend-Features werden WS-first entworfen, REST wird optional nachgezogen.

### 4.2 Konkrete Endpunkte (v1)

**REST (Brain → Web-UI):**
- `POST /brain/{tenant}/access/{username}` — JWT-Mint (existiert)
- `POST /brain/{tenant}/refresh` — JWT-Refresh (neu, siehe §5)
- `GET /brain/{tenant}/admin/settings/...` — Settings-CRUD (existiert)
- `GET|PUT /brain/{tenant}/profile` + `PUT|DELETE /brain/{tenant}/profile/settings/{key}` — Self-Service-Profil (Identität + per-user Settings), siehe §3.1
- `GET /brain/{tenant}/sessions/{sessionId}/messages` — Chat-History-Pull für den Chat-Editor (neu, siehe §6.5). Auch vom Picker für Last-Message-Preview genutzt.
- `GET /brain/{tenant}/sessions/{sessionId}/processes` + `.../processes/{name}/messages` — read-only Think-Process-Vorschau einer **beliebigen** Session des Tenants (`Resource.Session` + `READ`). Pfad hinter dem 🧵-Button je Session-Karte im Picker: „was läuft dort?“ ohne die Session zu binden. Steuern (Steer/Pause/Stop) bleibt WS-only auf der gebundenen Session.
- *Weitere REST-Endpunkte für Editoren werden bei Bedarf nachgezogen, jeweils mit DTOs in `vance-api`.*

**WebSocket (Brain ↔ Chat-Editor):**
Vollständige Frame-Liste in `specification/public/websocket-protokoll.md` §6. Der Chat-Editor verwendet eine bewusst eingeschränkte Untermenge — siehe §10.

## 5. Authentifizierung

### 5.1 JWT-Lifecycle

- **Mint:** `POST /brain/{tenant}/access/{username}` mit Passwort liefert Token (`AccessTokenResponse`: `token`, `expiresAtTimestamp`). Existiert.
- **Lebensdauer:** 24 Stunden (Hardcoded im `AccessController`).
- **Refresh:** Neuer Endpoint `POST /brain/{tenant}/refresh` — siehe §5.4. Akzeptiert ein gültiges, nicht-abgelaufenes Token im `Authorization: Bearer`-Header und gibt ein frisches Token zurück.
- **Speicherung im Browser:** `localStorage` unter den Keys
  - `vance.jwt` — der Token-String
  - `vance.tenantId` — für `/brain/{tenant}/...`-Pfade
  - `vance.username` — für UI-Anzeige
  - `vance.activeSessionId` — die letzte aktive Chat-Session (siehe §6)

`localStorage` ist für v1 akzeptiert. XSS-Härtung über strikte CSP-Header und keine `dangerouslySetInnerHTML`-Verwendung. `HttpOnly-Cookie`-Migration ist eine spätere Option und wird hier nicht vorbereitet.

### 5.2 Verwendung in REST-Calls

`@vance/shared/rest` setzt automatisch `Authorization: Bearer <jwt>` aus `localStorage`. Bei `401` versucht der Wrapper einmalig einen Refresh; gelingt der Refresh nicht, wird `localStorage` geleert und auf `index.html?next=<currentUrl>` redirectet.

### 5.3 Verwendung in WebSocket

JWT geht im HTTP-Upgrade-Request mit (Header oder Query-Parameter — ist im `BrainAccessFilter` schon implementiert). Der WS-Handshake validiert das Token; Ablauf während laufender Connection führt nicht zu Disconnect, aber neue Frames können vom Server abgelehnt werden. **Der Chat-Editor pollt das Token-Ablaufdatum lokal** und triggert vor Ablauf einen Refresh und einen Reconnect.

### 5.4 Refresh-Endpoint (neu)

**Request:** `POST /brain/{tenant}/refresh`, `Authorization: Bearer <currentJwt>`, leerer Body.
**Response:** `RefreshTokenResponse { token, expiresAtTimestamp }` (gleiche Form wie `AccessTokenResponse`).
**Errors:** `401` wenn Token abgelaufen oder Tenant-Mismatch, `403` wenn Tenant im Pfad ≠ `tid`-Claim.

Zugehöriges DTO in `de.mhus.vance.api.access`:
- `RefreshTokenResponse` — strukturell wie `AccessTokenResponse`, eigene Klasse für Endpoint-Symmetrie und sauberere TS-Generierung. Mit `@GenerateTypeScript("access")` annotiert.

Kein Request-Body und damit kein `RefreshTokenRequest` — der Endpoint identifiziert den Aufrufer ausschließlich über das `Authorization`-Header-Token.

## 6. Session-Handling im Chat-Editor

Der Chat-Editor lebt in zwei klar getrennten Modi. **Picker-Mode** (URL ohne `sessionId`) zeigt eine Auswahl aus eigenen und Projekt-Sessions, ohne dass eine WS-Connection an eine Session gebunden ist. **Live-Mode** (URL mit `sessionId`) bindet die WS-Connection an genau eine Session und streamt Chat. Der Wechsel passiert per Routing innerhalb desselben HTML-Entries.

Begründung für die Sub-Page-Trennung: vor dem Bind muss die Picker-Liste mit `bound`-Flags (siehe `websocket-protokoll.md` §5.1) sichtbar sein, damit der User eine besetzte Session erkennt, ohne erst einen Resume-Versuch mit 409 zu kassieren. Außerdem ist die Picker-URL bookmarkbar als Einstieg, und Deep-Links auf eine konkrete Session als zweite Form.

### 6.1 Persistenz im Browser

`localStorage`-Keys, die der Chat-Editor liest und schreibt:

- `vance.activeSessionId` — die zuletzt aktiv aufgerufene Session-ID (für Auto-Redirect aus dem Picker)
- `vance.lastPickerProject` — letzte im Picker ausgewählte Projekt-Card (für Reorder/Highlight)

Eine Session-ID in `localStorage` ist **kein autoritativer State**, sondern nur ein UX-Hint für die Picker-Vorauswahl. Die Source of Truth ist immer die `session-list`-Antwort vom Server.

### 6.2 Picker-Mode (`/chat`, ohne `sessionId`)

Beim Mount:

1. JWT prüfen. Bei abgelaufen / fehlend: Redirect auf `login.html?next=...`.
2. WS connecten — die Verbindung bleibt im **unbound**-Zustand.
3. Parallel: `project-list` und `session-list` (ohne Filter) abfragen.
4. `<EditorShell>` mit Picker-View rendern. Layout:
   - **Sidebar:** Projekt-Liste (DataList). Erstes Element ist die Pseudo-Gruppe **„Persönlich"** mit der eigenen User-Session `_user_<username>` (Auto-erstellt beim ersten Klick falls noch nicht vorhanden). Darunter alle sichtbaren Projekte.
   - **Main:** Sessions des selektierten Projekts (Card-Liste). Pro Session sichtbar: `displayName` oder `sessionId`-Suffix als Titel, `lastActivityAt` relativ („3h ago"), `bound`-Status als `<VStatusDot variant="rot">` mit Tooltip „occupied by another client", sonst grau (= verfügbar). Letzte gebundene Session steht oben.
   - **Footer der Main-Spalte:** Button **„New session"** (Primary) und optional Recipe-Dropdown — wird beim Klick als `recipeName`-Param an `session-bootstrap` mitgegeben.
5. Auswahl einer verfügbaren Session → Routing auf `/chat?sessionId=<id>` (innerhalb derselben Vue-App, kein Vollbild-Reload). Auswahl einer **occupied** Session ist deaktiviert; ein zusätzlicher „Force resume"-Pfad ist v1 nicht vorgesehen.
6. „New session"-Klick → `session-bootstrap` mit dem aktiven Projekt + ausgewähltem Recipe → Server vergibt `sessionId` → URL-Update.

Die Picker-View ist ein eigenes Vue-Sub-View innerhalb des Chat-Editor-Bundles, kein zweiter HTML-Entry — Vue-Router (oder ein einfacher Watch auf `URLSearchParams`) reicht.

### 6.3 Live-Mode (`/chat?sessionId=<id>`)

Beim Mount:

1. JWT prüfen wie in 6.2.
2. WS connecten.
3. `session-resume` mit der URL-`sessionId` senden.
4. Server-Antworten:
   - **Erfolg:** WS ist gebunden, Connection-Dot wird **grün**. Parallel REST-Aufruf für Chat-History (siehe §6.5), dann sind `process-progress` und `chat-message-*` Live-Frames willkommen.
   - **404 / 403:** Session existiert nicht mehr / fremd → User-facing Fehler-Toast und Redirect auf den Picker (`?sessionId` aus URL entfernen).
   - **409 (already bound):** Connection-Dot wird **rot**. UI zeigt im Right-Panel-Slot eine Banner-Aktion „Session occupied — pick another / wait" mit Live-Re-Try-Button (alle ~10s neuer `session-resume`-Versuch optional). Der grundsätzliche Pfad bleibt: User geht zurück zum Picker.
5. `vance.activeSessionId` mit der erfolgreich gebundenen ID aktualisieren.

**WS-Disconnect zur Laufzeit** (Netzwerk weg, Server-Restart): Connection-Dot wird **grau**, Re-Connect-Versuche im Hintergrund mit Backoff. Beim erfolgreichen Re-Connect erneutes `session-resume` — landet die Session in der Zwischenzeit auf 409 (z.B. anderer Tab hat sie übernommen), springt der Dot auf rot mit derselben Banner-Aktion wie oben.

**Mehrere Tabs auf derselben Session**: Sind über das `bound`-Flag verhindert — der zweite Tab läuft auf 409. Mehrere Tabs auf **unterschiedlichen** Sessions sind explizit erlaubt; jeder Tab hält seine eigene WS-Connection.

### 6.4 Connection-Dot — Drei States

Die `<VStatusDot>`-Komponente in der `<EditorShell>`-Topbar (rechts neben dem User-Menü) ist die einzige Anzeige des Verbindungszustands. Drei States, einheitlich für alle WS-Editoren (v1 nur Chat):

| Farbe | Bedeutung | Tooltip |
|---|---|---|
| 🟢 grün | WS connected, Session bound, Live-Stream aktiv | „Connected — live" |
| ⚪ grau | Picker-Mode (unbound) ODER Disconnect mit Re-Connect-Versuch | „Reconnecting…" / „Pick a session to start" |
| 🔴 rot | Letzter Bind-Versuch hat 409 ergeben (occupied by another connection) | „Session is occupied" |

Kein gelber State und keine Bewegung in der Punkt-Komponente — Animation lenkt ab. Reine Farbänderung ist genug.

### 6.4a Inbox-Badge in der Topbar

`<InboxBadge>` steht in der `<EditorShell>`-Topbar links neben dem Process-Badge und zeigt die Anzahl **pendender** Inbox-Einträge des angemeldeten Users — damit eine wartende Frage auf jeder Editor-Seite sichtbar ist, nicht erst nach dem Öffnen der Inbox.

- **Datenquelle:** `GET /brain/{tenant}/inbox/count` → `InboxCountResponse { pending, requiresAction }`. Der Server zählt in Mongo; der Badge zieht nie die Item-Liste (Bodies/Payloads) nur um `.length` zu lesen. Der `assignedTo`-Parameter hat dieselbe Grammatik wie `GET /inbox` (fehlend = persönliche Inbox).
- **Farbe:** neutral-outline solange nur reine Outputs (Shares, Notizen) pending sind, `warning` sobald `requiresAction > 0` — also ein Prozess tatsächlich auf eine Antwort wartet.
- **Bei 0 unsichtbar** — anders als der Process-Badge, der als einziger Einstieg in die Prozessliste auch bei Null bleibt; die Inbox hat ihre eigene Landing-Kachel.
- **Refresh-Punkte:** Mount der Seite, Tab-Refocus (`visibilitychange`) und jede Inbox-Mutation im Inbox-Editor. Bewusst **kein** Live-Push: v1 hält Live-Updates im Chat-Editor (§3–§4), und `inbox-item-added` erreicht nur einen Socket mit gebundener Chat-Session. Ein Live-Badge außerhalb des Chats wäre eine Spec-Erweiterung, kein Nachziehen.

### 6.5 Chat-History vs. Live-Stream

Die Web-UI rendert **zwei voneinander getrennte Datenquellen** im Chat-Editor:

| Quelle | Kanal | Frame / Endpoint | Inhalt | Rendering |
|---|---|---|---|---|
| **History** | REST | `GET /brain/{tenant}/sessions/{id}/messages?limit=N` (neu, siehe unten) | persistierte `ChatMessageDocument`s, einmal beim Mount geladen | Statisch im Main-Scroll, von oben nach unten |
| **Live-Stream** | WS | `chat-message-stream-chunk` + `chat-message-appended` | Streaming-Tokens und neue persistierte Messages | Ans Ende des Main-Scrolls angehängt; Chunks optimistisch, Append-Frame ersetzt sie |
| **Live-Progress** | WS | `process-progress` (`metrics`/`plan`/`status`) | flüchtige Status-Pings, kein Conversation-Inhalt | **Right-Panel-Slot**, NICHT im Chat-Stream — siehe `user-progress-channel.md` |

History und Live-Stream dürfen sich beim Übergang nicht überlappen: `chat-message-appended`-Frames, deren Message-ID schon in der geladenen History steht, werden vom Client deduped (ID-Match). Optimistische Stream-Chunks, die zu einer noch nicht vorhandenen Message gehören, werden gepuffert und beim ersten `chat-message-appended` ersetzt.

**Rohe Gedanken ("Gedanken").** Bei Reasoning-Modellen (Qwen3, DeepSeek-R1, GPT-OSS) streamt der Live-Kanal während des Turns die rohe Denk-Narration mit; beim `chat-message-appended` wird der Chunk durch den finalen `content` (aus dem Action-`message`) ersetzt und die Narration verschwände sonst. Damit die Gedanken nachlesbar bleiben, kapselt das Backend die **rohe Narration verbatim** (ungefiltert, inkl. `<think>`-Markup) und persistiert sie separat als `thinking`-Feld (siehe [llm-resource-management](llm-resource-management.md) §4.1 und [websocket-protokoll](websocket-protokoll.md) §6) — verfügbar sowohl auf dem History-`ChatMessageDto` als auch auf `ChatMessageAppendedData`. `<MessageBubble>` rendert `thinking` (wenn nicht leer) als aufklappbaren, per Default eingeklappten "Gedanken"-Bereich unter dem Antworttext (natives `<details>`), **verbatim** (kein Markdown-Render, damit `<think>`-Markup nicht vom Sanitizer geschluckt wird). Antworten ohne gestreamten Freitext (z.B. reiner Action-Call) liefern kein `thinking` → kein Bereich.

**Neuer REST-Endpoint** (in `vance-brain` zu implementieren, Spec wandert dann in `websocket-protokoll.md` §0 oder eine eigene `rest-protokoll.md`):

- `GET /brain/{tenant}/sessions/{sessionId}/messages?limit=200&before=<messageId>` — Page durch Chat-History rückwärts, neueste zuerst. Auth: JWT Bearer wie alle REST-Endpoints. Antwort: `List<ChatMessageDto>` (neues DTO in `vance-api` mit `@GenerateTypeScript("chat")`). Felder: `messageId`, `processId`, `role` (`user`/`assistant`/`system`/`tool`), `content`, `createdAt`, optional `thinking` (rohe Gedanken-Narration, verbatim — siehe oben), optional `toolCallId`/`toolName` für Tool-Bubbles.

Begründung gegen einen WS-basierten History-Pull: REST ist für statische Listen mit Paging (§4.1), und der Picker-Vorschau kann denselben Endpoint nutzen — ein Snippet der letzten Message pro Session wird im Picker als Sub-Title gezeigt. WS-Pull würde die Connection ohne Live-Aspekt belasten.

### 6.6 Slash-Command-Subset für die Web-UI

In `vance-foot` werden Slash-Commands lokal interpretiert und als WS-Frames an den Server geschickt. Im Web ist das **Server-seitig** identisch (Frames sind dieselben) — die Frage ist nur, welche Commands die Web-UI dem User in der Eingabezeile **anbietet**.

**Erlaubt im Web v1:**

| Command | Wirkt auf |
|---|---|
| `/help` | rein client-seitig, listet die folgenden Commands |
| `/clear` | scrollt UI; löscht keine Server-State |
| `/skill <on\|off> <name>` | mappt auf `process-skill` |
| `/compact` | mappt auf `process-compact` |

**Nicht erlaubt im Web v1** (wären Lifecycle-Befehle, die der Picker bzw. das EditorShell-Menü managen):

- `/session-create`, `/session-resume`, `/session-list`, `/logout`
- `/process-create`, `/process-list`, `/process-steer` (steering ist die normale Eingabe ohne `/`)
- `/connect`, `/disconnect` (WS-Connection ist Editor-implizit)

User-Eingabe ohne `/` geht direkt als `process-steer` an den aktiven Think-Process der Session. Der Bootstrap (Recipe / Engine) ist beim Picker einmalig parametrisiert und wird vom Client als `session-bootstrap` gesendet — er ist kein User-Command.

### 6.7 Composer — Senden, Stop und Queue-Anzeige

Zwei feste Buttons: **▶ Senden** und **⏸ Pause/Stop**. Der Send-Button ist nur
bei leerer Eingabe, laufendem lokalem Send/Upload oder fehlender Session
gesperrt — **ein laufender Engine-Turn sperrt ihn nicht** (der
`process-steer`-Ack ist persist-gebunden, siehe [websocket-protokoll §6](websocket-protokoll.md)).

Der Stop-Button ist **jederzeit sichtbar und feuerbar**, zusätzlich über `Esc`
(im Composer-Fokus; das Input-History-Overlay beansprucht Esc zuerst, solange
es offen ist), und **nie über den Busy-Zustand gesperrt**: die Busy-Rekonstruktion
ist client-seitig (Turn-Pings) und wird bei einem Reconnect mid-turn stale — der
User-Interrupt darf daran nicht hängen. Die Engine entscheidet, was
unterbrechbar ist (`SessionLifecycleService.isInterruptible`). Derselbe Vertrag
wie Fußs ESC (`ChatInputService#requestPauseFromInterrupt`). Ohne gebundene
Session ist der Stop ein stiller No-op.

Zustände (`ChatComposer`): `sendBlocked` (eigener Send + Upload) ist das
einzige, was das Abschicken sperrt; `sending` (`sendBlocked` + `turnActive`)
steuert Busy-Anzeigen, Talk-Modus und Auto-Send.

Queue-Anzeige: eine User-Bubble, die während eines laufenden Turns abgeschickt
wurde, trägt ein „queued"-Badge bis zum `process-queue`-Drain (`drainedIds`).
Die autoritative Queue-Sicht kommt aus dem `process-inbox`-Read — die
Client-Queue bildet ab, sie führt nicht. Plan: `planning/archive/active-message-queue.md` §4 P3.

### 6.8 URL-Schema — Übersicht

| URL | Mode | Verhalten |
|---|---|---|
| `/chat` | Picker | §6.2 |
| `/chat?sessionId=<id>` | Live | §6.3, mit Bookmark- und Deep-Link-Eignung |
| `/chat?projectId=<id>` | Picker mit vorausgewähltem Projekt | optional, Sidebar-Selection wird gesetzt |

## 7. UI-Style-Guide

> **Grund-Annahme:** Ein Style-Guide als reiner Markdown-Text reicht nicht — sobald drei Editoren parallel entwickelt werden, driftet das Aussehen. Die Konsistenz wird hier durch eine **Pflicht-Shell** und eine **Pflicht-Komponentenbibliothek** erzwungen, nicht durch Disziplin allein. Direkte Verwendung von DaisyUI-Klassen außerhalb der Komponentenbibliothek ist ein Code-Review-Block.

### 7.1 Theme

- **Aussehen ist in corporate-design festgelegt** — Farben
  (Navy als einziger Akzent, neutrale Rollen-Tokens), Typografie, Icon-Satz
  (Lucide), Button-Rollen, Flächen und Abstände. Dieser Abschnitt regelt nur die
  technische Einbindung.
- **Tailwind 4 + DaisyUI 5**; die eingebauten Themes `light` / `dark` sind in
  `@vance/components/theme.css` auf die Tokens aus
  `@vance/components/tokens.css` umgebogen; `src/style/app.css` importiert
  beide (corporate-design §10.1).
- **Themes:** hell und dunkel. Default: System-Preference (`prefers-color-scheme`). Toggle in der Topbar.
- **Globales CSS:** `packages/vance-face/src/style/app.css` — von **jedem** `main.ts` importiert. Tailwind-Direktiven, DaisyUI-Theme-Wahl.

### 7.2 Pflicht-Shell — `<EditorShell>`

Jeder Editor (außer `login.html`, das vor dem Login keinen Tenant kennt) **muss** sein Top-Level-Layout über `<EditorShell>` rendern. Niemand baut sein eigenes `<header>` oder `<main>`.

```
┌─────────────────────────────────────────────────────────────┐
│ Topbar: [Logo][Crumbs Projekt › Session › ...] [WS] [User] │
├─────────┬───────────────────────────────────────────┬───────┤
│         │                                           │       │
│ Sidebar │            Main Content                   │ Right │
│ (opt.)  │            (Editor-spezifisch)            │ Panel │
│         │                                           │ (opt.)│
├─────────┴───────────────────────────────────────────┴───────┤
│ Footer (opt., spans full width — e.g. chat composer)        │
└─────────────────────────────────────────────────────────────┘
```

**Instanz-Titel in der Topbar.** Der Titel neben der Wortmarke gehört dem Mandanten: Setting **`ui.title`** im `_tenant`-Projekt (Schreibrecht wie jede Mandanten-Konfiguration, `TENANT_ADMIN`). Ohne Wert gilt der Titel aus der pod-geschriebenen `/config.json` (`title`, pro Deployment gleich). Gelesen wird über `GET /settings/cascade?key=ui.title` ohne Projekt — deshalb steht der Key in der `PUBLIC_CASCADE_KEYS`-Allowlist des Endpunkts. Fail-open: kein Wert, leerer Wert oder ein Fehler lassen den Instanz-Titel stehen. Der `backlink` aus `/config.json` bleibt unberührt; `login.html` kennt vor dem Login keinen Mandanten und zeigt weiter den Instanz-Titel.

Verwendung:

```vue
<template>
  <EditorShell title="Inbox" :breadcrumbs="['Project foo', 'Inbox']">
    <template #sidebar><InboxFilters /></template>
    <InboxList />
    <template #right-panel><InboxItemDetails /></template>
    <template #footer><InboxReplyComposer /></template>
  </EditorShell>
</template>
```

`<EditorShell>` rendert die Topbar mit fester Geometrie (Logo links, Breadcrumbs daneben, optionaler Connection-State-Dot, User-Menu mit Tenant/Logout/Theme-Toggle rechts) und einen CSS-Grid-Body mit bis zu vier Zellen — Sidebar (Slot `#sidebar`), Main (Default), Right-Panel (Slot `#right-panel`), Footer (Slot `#footer`, spannt die volle Breite). Eine Zelle existiert nur dann im Grid, wenn ihr Slot belegt ist. Geometrie, Spacing und Transitions sind in der Komponente zentralisiert — kein Editor passt sie an.

#### 7.2.1 Focus-Modell — Single-Focus-Zone

> Konzeptionelle Spec, Designer-API und Vergleich mit verwandten Layout-Patterns: `specification/public/responsive-focus-layout.md`. Dieser Abschnitt hier beschreibt nur die `<EditorShell>`-API.

EditorShell betreibt ein **Single-Focus-Modell**: genau eine Zone (Sidebar, Main, Right, Footer) ist „im Focus", die anderen sind „nicht im Focus". Die fokussierte Zone bekommt mehr Platz und einen hellen Background; die nicht-fokussierten schrumpfen auf eine Kompakt-Breite und nehmen den Editor-Background (DaisyUI `base-200`) an. Damit ist immer klar, wo der User gerade arbeitet, ohne dass Zonen ausgeklappt/eingeklappt werden müssen.

**Props an `<EditorShell>`:**

| Prop | Typ | Default | Bedeutung |
|---|---|---|---|
| `focusModel` | `'off' \| 'auto'` | `'off'` | `off` = Spalten haben feste Breite, kein Background-Highlight, keine Reclaim-Handles. `auto` = Focus-Mechanik aktiv. |
| `focusZone` | `'main' \| 'sidebar' \| 'right' \| 'footer'` | `'main'` | Aktuell fokussierte Zone. Nur wirksam wenn `focusModel='auto'`. |

**Trigger** (gehört zu `focusModel='auto'`):

- `pointerdown` auf eine Zone → diese Zone wird fokussiert.
- `focusin` auf den Footer (oder ein fokussierbares Element darin, z.B. die Composer-Textarea) → Footer wird fokussiert. `focusin` statt `pointerdown`, weil ein Tab-in von außen über die Tastatur ebenfalls den Footer adressieren soll.
- `Escape` global → Focus zurück auf `main` (sofern aktuell nicht schon dort).
- `pointerdown` außerhalb des Editor-Body-Grids (Topbar, alles drumherum) → Focus zurück auf `main`. Die Main-Zone ist die implizite „Home".

**Reclaim-Handles** — kleine Chips am Rand jeder nicht-fokussierten optionalen Zone. Sie bleiben klickbar auch wenn die Zone auf Breite 0 kollabiert ist (z.B. auf Phone-Viewports), und sind damit der einzige Weg zurück in eine versteckte Zone. Bei Focus auf eine Zone ist *ihr eigener* Handle ausgeblendet (`opacity: 0`).

| Zone | Handle-Glyph | Position |
|---|---|---|
| Sidebar | `›` | rechter Rand der Sidebar (zwischen Sidebar und Main) |
| Right | `‹` | linker Rand der Right-Zone (zwischen Main und Right) |
| Footer | `▴` | oberer Rand des Footers (zwischen Main-Row und Footer-Row) |
| Main | — | kein Handle (Main ist immer reclaimable via Escape oder Topbar-Click) |

Reclaim-Handles sind die einzige Form „manueller Focus-Bedienung" — sie ersetzen Toggle-Icons im Header oder Keyboard-Shortcuts in v1.

**Zone-Sizing** — als CSS-Variablen im scoped Style-Block der `<EditorShell>` definiert, damit Tuning ohne Code-Edit möglich ist. Pro Zone existieren drei Werte: `--sidebar-base` (default, wenn Zone nicht fokussiert), `--sidebar-expanded` (wenn fokussiert), `--sidebar-collapsed` (wenn ein Sibling-Zone fokussiert ist, der die Sidebar wegdrückt — z.B. wenn Right voll auf ist und Sidebar Platz machen muss). Analog für `--right-*` und `--footer-*`. Für Viewport-Responsivität dürfen die Werte `clamp(min, vw-fraktion, max)` verwenden.

**Responsive Collapse auf schmalen Viewports** — über Media-Queries lassen sich `--right-base` / `--sidebar-base` / `--footer-base` auf `0` setzen, sodass die Zone bei Focus≠ihr-name komplett verschwindet. Reclaim-Handles bleiben sichtbar und sind dann die einzige Möglichkeit, die Zone wieder zu öffnen.

**Background-Highlight** — alle Zonen zeigen per Default DaisyUI `base-200` (= Editor-BG, „grau"). Die fokussierte Zone wechselt auf `base-100` („weiß"), mit einer 200ms `transition-colors`. Transitions auf Background-Color und Grid-Track-Width laufen synchron (gemeinsame `--focus-duration`-CSS-Variable).

**Übergangs-Status (2026-06-01):** Pilot in `/chat` läuft *innerhalb* von `ChatView.vue` (eigener CSS-Grid, eigene CSS-Variablen, nur Right-Reclaim-Handle), nicht über die EditorShell-Props. Der Shell-Lift überträgt das Modell in die EditorShell und ergänzt Sidebar- und Footer-Handles. Bis dahin haben `focusModel`/`focusZone` an EditorShell zwar Code-seitig Wirkung (Spaltenbreite), aber keine Listener/Handles/Background-Highlights — Editoren außer Chat sollten `focusModel='off'` (Default) lassen.

### 7.3 Pflicht-Komponenten

Alle UI-Elemente werden über die folgenden Primitives gebaut. **Kein Editor verwendet DaisyUI-Klassen wie `btn`, `input`, `alert`, `card`, `dialog`, `select`, `textarea`, `file-input` direkt.** Erlaubt sind nur Tailwind-Layout-Klassen (`flex`, `grid`, `gap-*`, `p-*`, `space-*`, `min-h-*`) — die sind Layout, nicht Style.

**Zwei Orte, und die Trennung ist die Adressierbarkeit für Addons:** die `V*`-Primitives plus `CodeEditor` und `FormFields` liegen im eigenen Workspace-Package `@vance/components` (`packages/components/src/`) — sie dürfen deshalb **nichts** aus `vance-face` kennen (keine Stores, keine Composables), sonst sind sie in einer föderierten Addon-Fläche nicht ladbar. Alles, was Anwendungs-Interna braucht, liegt in `packages/vance-face/src/components/` (`EditorShell`, `MarkdownView`, `KindBox`, `SessionHeader`, …). Der `index.ts` dort re-exportiert `@vance/components` mit, damit bestehende `@components`-Importe in `vance-face` weiter auflösen; **eine Addon-Fläche importiert die Primitives direkt aus `@vance/components`**, nie über den Barrel einer Anwendung (Grund — Bundle-Größe: §9).

Status: ✅ = implementiert und exportiert. – = geplant, wird angelegt sobald der erste Editor sie braucht. Die Spalte **Ort** sagt, aus welchem der beiden Verzeichnisse die Komponente kommt (`components` = `@vance/components`, `face` = `packages/vance-face/src/components/`).

**Layout & Navigation**

| Komponente | Status | Ort | Wrappt | Zweck |
|---|---|---|---|---|
| `<EditorShell>` | ✅ | face | – | Top-Level-Layout: Topbar (Logo, Title, Breadcrumbs, optionaler Connection-Dot, User-Menu mit Logout) + optionale Sidebar (`#sidebar`) + Main (default) + optionaler Right-Panel (`#right-panel`) + optionaler Footer (`#footer`, full-width) + optionaler Topbar-Slot (`#topbar-extra`). Focus-Modell via `focusModel`/`focusZone`-Props — siehe §7.2.1. |
| `<VBackButton>` | ✅ | components | – | Konsistenter Zurück-Button für Sub-Pages, mit Pfeil-Icon. Erwartet ein `@click`-Listener; nutzt selbst keine Routing-Logik. |
| `<VSideTabs tabs sync-hash>` | ✅ | components | DaisyUI `tabs` | Vertikale Tab-Leiste. `modelValue` ist die aktive Tab-Id; `syncHash` spiegelt sie in `location.hash`, womit Tabs deep-linkbar werden und Back/Forward zwischen ihnen läuft. |

**Form-Inputs**

| Komponente | Status | Ort | Wrappt | Zweck |
|---|---|---|---|---|
| `<VButton variant size href loading>` | ✅ | components | DaisyUI `btn` | Einziger erlaubter Knopf. Varianten: `primary` \| `secondary` \| `ghost` \| `danger` \| `link`. Render als `<a>` wenn `href` gesetzt (anchor-as-button für Editor-Navigation). Eigene `loading`-Prop mit Spinner. |
| `<VInput>` | ✅ | components | DaisyUI `input` | Text-Input mit Label, Help-Text, Error-State. Pflicht für alle Single-Line-Inputs. |
| `<VTextarea>` | ✅ | components | DaisyUI `textarea` | Mehrzeiliger Plain-Text-Input. `font-mono` per Default. **Für strukturierte Inhalte (Markdown / JSON / YAML) `<CodeEditor>` verwenden.** |
| `<CodeEditor mime-type>` | ✅ | components | CodeMirror 6 | Mehrzeiliger Editor mit Syntax-Highlighting. Sprache wird via `mime-type` gewählt: `text/markdown`, `application/json`, `application/yaml` (plus üblichere Aliase). Andere Mime-Types fallen auf Plain-Text zurück. Line-Numbers, Folding, Bracket-Matching, Undo/Redo aktiv. Pflicht für alle Editoren die Code-/Konfig-/Markdown-Inhalte editieren — VTextarea bleibt für reinen Plaintext. |
| `<VSelect>` | ✅ | components | DaisyUI `select` | Dropdown mit Optgroup-Support: `options: { value, label, group?, disabled? }[]`. Aufeinanderfolgende Options mit gleichem `group` landen unter einem `<optgroup>`. Generic über den value-Type (`string \| number`). |
| `<VCheckbox>` | ✅ | components | DaisyUI `checkbox` | Checkbox mit Label. |
| `<VToggle v-model label title>` | ✅ | components | DaisyUI `toggle` | Schalter für einen booleschen Zustand. `label` ist optional — ein Toggle direkt neben der Aktion, die er verändert, braucht oft keine Worte; ohne `label` ist `title` Pflicht (sonst ist der Hebel nur für seinen Autor lesbar). |
| `<VRange v-model min max step size>` | ✅ | components | DaisyUI `range` | Schieberegler für einen numerischen Wert. |
| `<VFileInput multiple accept>` | ✅ | components | DaisyUI `file-input` | Drag-and-Drop-Zone mit File-Picker als Fallback. v-model ist immer `File[]` (auch bei `multiple={false}`: 1-elementig). Multi-Mode appended (Dedup nach `name+size+lastModified`), Picker-Reset nach Auswahl. Per-File-`✕`-Remove + "clear all". |
| `<VTagEditor v-model max-tags max-tag-chars>` | ✅ | components | – | Tag-Eingabe als Pillen mit `✕`. Caps spiegeln die Backend-Konstanten in `SessionService` (Default 20 Tags / 50 Zeichen) — die Grenze steht an beiden Enden, damit die UI nicht anbietet, was der Server ablehnt. |
| `<VColorPicker v-model allow-clear>` | ✅ | components | – | Chip-Reihe für einen Akzent-Farbwert aus dem `AccentColor`-Vokabular. `allowClear` ergänzt einen „keine Farbe"-Chip. |
| `<VEmojiPicker v-model>` | ✅ | components | emoji-picker-element | Ein Emoji als Icon-Wert (Workpage-Icon, App-Kachel). |
| `<VLinkPicker>` | ✅ | components | – | Link-Auswahl in zwei Reitern: **Projekt-Dokument** (serverseitige Suche über alle Kinds, emittiert `vance:/<pfad>` mit dem Kind als Hinweis) und **direkte URL**. Fünf Reiter in der App-Variante — siehe inter-links. |
| `<FormFields fields v-model>` | ✅ | components | – | Rendert eine `FormFieldDto`-Liste als Formular — die geteilte Engine hinter Wizards, Setting-Forms und Document-Templates. Die `vance-face`-Fassung ist ein dünner Wrapper, der die Labels der Host-Sprache beisteuert. `@vance/components` importiert **nie** `vue-i18n` — wo eine Komponente dort selbst eine Übersetzung braucht, geht sie über `useT()`, das das `$t` des Hosts vom App-Kontext liest (Mechanik: `agent/face.md`, „i18n über die Federation-Grenze“). |
| `<MarkdownView source inline>` | ✅ | face | marked + DOMPurify | Read-only Markdown-Renderer. GFM-aktiviert (Tables, Task-Lists, Fenced Code). **Math-Rendering via KaTeX** — erkennt `$...$`, `$$...$$`, `\(...\)`, `\[...\]` und rendert sie als gesetzte Formeln (siehe [inline-and-embedded-content](inline-and-embedded-content.md) §11.7.1). DOMPurify sanitisiert die HTML-Ausgabe — Pflicht für jeden User-/LLM-Inhalt der via `v-html` ins DOM kommt. `inline`-Prop für one-line-Vorschauen (Chat-Bubble, List-Row-Preview). Im Block-Modus läuft ein Token-Walker, der Vancetope-spezifische Fenced-Blocks und `vance:`-Markdown-Links auf `<InlineKindBox>`/`<EmbeddedKindBox>` dispatcht — siehe [inline-and-embedded-content](inline-and-embedded-content.md) §11. |
| `<KindBox>` / `<InlineKindBox>` / `<EmbeddedKindBox>` | ✅ | face | — | Frame für Rich-Content-Artefakte. Inline = Fenced-Body mit Kind-Tag (` ```mindmap`, ` ```tree`, ` ```list`, ` ```records`). Embedded = Markdown-Link mit `vance:`-URI auf ein Document. Beide Channels nutzen dieselbe Registry kind→View. Action-Buttons: Inline = Download + Raw (Toggle); Embedded = Copy + Open. Vollspec: [inline-and-embedded-content](inline-and-embedded-content.md). |
| `<QuestionsView>` | ✅ | face (`src/kindViews/`) | — | Renderer des `questions`-Fence: Wizard für mehrere Fragen, Kompaktform für eine (ASK_USER von Arthur/Eddie). Ersetzt `<QuestionCanvas>` (2026-10-14, ASK_USER hat keine `meta.askUserOptions` mehr) — siehe [doc-kind-questions](doc-kind-questions.md) §4. |

**Container & Dialoge**

| Komponente | Status | Ort | Wrappt | Zweck |
|---|---|---|---|---|
| `<VCard title>` | ✅ | components | DaisyUI `card` | Uniformes Padding/Shadow/Rounding. `#header`/default/`#actions`-Slots. |
| `<VModal v-model close-on-backdrop>` | ✅ | components | DaisyUI `<dialog>` | Two-way bound Sichtbarkeit. ESC + Backdrop-Click (optional via Prop) + X-Button schließen. `#header`/default/`#actions`-Slots. Primary-Action rechts, Cancel links. |
| `<VDropdown position trigger-variant menu-class>` | ✅ | components | DaisyUI `dropdown` | Kontextmenü an einem Trigger-Slot. Öffnungsrichtung `bottom` \| `top` \| `end`. |

**Feedback**

| Komponente | Status | Ort | Wrappt | Zweck |
|---|---|---|---|---|
| `<VAlert variant>` | ✅ | components | DaisyUI `alert` | Banner. Varianten: `info` \| `warning` \| `error` \| `success`. |
| `<VEmptyState headline body>` | ✅ | components | – | Zentriert, `#icon` + Headline + Body + `#action`-Slot. |
| `<VToast>` | – | – | – | Auto-dismiss-Notification (oben rechts). 3s success, 5s error. Globaler Stack via `useToast()`-Composable. |
| `<VLoading>` | – | – | DaisyUI `skeleton` / `loading` | Skeleton für Listen, Spinner für Inline-Actions. |

**Display**

| Komponente | Status | Ort | Wrappt | Zweck |
|---|---|---|---|---|
| `<VBadge variant size outline soft>` | ✅ | components | DaisyUI `badge` | Status-Marker. `soft` mischt die Variantenfarbe nur einige Prozent in den Seitenhintergrund — bleibt damit in beiden Themes lesbar. |
| `<VShareButton>` | ✅ | components | – | Icon-Knopf, der einen Eintrag an Milliways übergibt („zeig das jemandem"). Liegt hier statt in jeder App, weil drei Apps dasselbe wollen (Suchtreffer, Feed-Eintrag, Link-Eintrag). Der Vertrag ist das `ShareSubject`; alles nach dem Klick ist Milliways-Logik — siehe milliways-system. |
| `<VStatusDot variant>` | – | – | – | Farbiger Dot für Connection-/Process-Status. Varianten: `green` \| `grey` \| `red` (kein Gelb, keine Animation — siehe §6.4). Tooltip-Slot für Hover-Text. Pflicht im Topbar-Slot der `<EditorShell>` für jeden WS-Editor. |

**Listen & Paging**

| Komponente | Status | Ort | Wrappt | Zweck |
|---|---|---|---|---|
| `<VDataList items selectable selectedId @select>` | ✅ | components | – | Card-Liste mit Default-Slot per Item. Optional `selectable` (Cursor + Hover + emit `select`). Für Sessions, Processes, Documents — überall, wo Metadaten sichtbar sein sollen. |
| `<VPagination v-model:page page-size total-count>` | ✅ | components | – | Zero-based Page-Indikator mit `« ‹ N/M › »`-Buttons und "X–Y of Z"-Anzeige. v-model emittiert `update:page` mit der neuen Page-Nummer. |
| `<VDataTable rows columns>` | – | – | – | Tabelle für Settings, Recipes, Audit-Logs (Spaltenstruktur dominant). |
| `<VTree node>` | – | – | – | Hierarchische Anzeige — nur für Marvin-Task-Tree. |

Neue Primitives werden hier ergänzt **bevor** sie in einem Editor verwendet werden. Wer ein Element baut, das nur er selbst braucht, baut es nicht als Primitive — er baut es in seinem Editor-Verzeichnis. Wenn ein zweiter Editor dasselbe braucht, wird daraus ein Primitive.

**Geteilte Domain-Bausteine** (kein Primitive, aber auch kein Editor-Eigentum — genau der Fall aus dem Satz oben, eingetreten):

| Komponente | Ort | Zweck |
|---|---|---|
| `<ChatSidePanel>` | face (`src/chat/`) | Eine Agenten-Konversation in einer Seitenspalte. Besitzt den Session-Bind, die Takeover-/Occupied-Zustände, das optionale Client-Tool-Attach und das `ChatView`/`ChatComposer`-Paar. Alles Host-Spezifische kommt als Prop (`boundDocumentId`, `boundDocSelection`, `activeApp`, `activeInbox`, `currentFileSource`, `draftKey`); die Komponente liest **keinen** Store. |
| `<SessionPickerPanel>` | face (`src/components/`) | Session-Liste eines Projekts für einen Right-Panel-Slot, mit Inline-Recipe-Modal für „neue Session". Emittiert `open-session`; was Öffnen bedeutet, entscheidet der Host. |

Der Grund für `<ChatSidePanel>` ist nicht Wiederverwendung von Chat-Markup, sondern dass fast nichts daran *Chat* ist: es ist der WebSocket-Lebenszyklus — das Tool-Attach, das auf den server-bestätigten Bind warten muss, der Reconnect, der den Socket unter einem tauscht, die „woanders offen"-Gabel. Eine zweite Fassung davon wäre eine zweite Fassung derselben Bugs. Konsumenten heute: Cortex (mit Help-Tab, Dokument-Kontext) und die Inbox (ohne Help-Tab, mit `activeInbox` statt Dokument-Kontext — siehe [`maximegalon-system.md`](maximegalon-system.md) §8).

### 7.4 Erzwingung

- **Code-Review:** PRs werden gegen Style-Drift geprüft. Direkte DaisyUI-Klassen (`btn`, `input`, `alert`, `card`, `dialog`, `modal`, `select`, `checkbox`, `textarea`, `file-input`, `badge`, `tabs`, `navbar`, `toggle`, `range`, `dropdown`) außerhalb von `packages/components/src/` **und** `packages/vance-face/src/components/` sind ein Block. Das gilt auch für Addon-Flächen (`vance-addon-*/client/`) — die haben keinen dritten erlaubten Ort, sie importieren aus `@vance/components`.
- **Editor-Template:** `packages/vance-face/src/_template/` enthält ein Skelett (`_TemplateApp.vue` + `main.ts`), das `<EditorShell>` korrekt einbindet. Neue Editoren werden daraus kopiert. (Anlegen sobald der zweite Editor entsteht — vorher überdimensioniert.)
- **`/preview.html`:** Eigener Editor-HTML als visuelle Referenz, der jedes Primitive in jedem State zeigt (loading/empty/error/normal). Wird beim Hinzufügen eines neuen Primitives gepflegt. Dient als Smoke-Test bei Theme- und DaisyUI-Updates. Umgesetzt (`src/preview/`), ohne Anmeldung erreichbar; hell/dunkel umschaltbar.
- **ESLint-Regel** (Eskalationsstufe, nicht v1): `no-restricted-syntax` blockt DaisyUI-Direktverwendungen außerhalb der zwei erlaubten Verzeichnisse. Wird aktiviert, wenn die Review-Disziplin nicht reicht.

### 7.5 Dialoge — Modal vs. Sub-Page vs. Side-Panel

| Variante | Komponente | Wann | Beispiele |
|---|---|---|---|
| **Modal** | `<VModal>` | Bestätigungen, Quick-Edits ≤ 5 Felder, Tool-Approvals. Nicht bookmarkbar. | "Session löschen?", "Setting setzen", "Tool-Call freigeben" |
| **Sub-Page** | eigene Route, gleiche `<EditorShell>` | Längere Editoren, Wizards, alles wo der User die URL teilen können soll. | Document-Editor mit mehreren Tabs |
| **Side-Panel** | `#right-panel`-Slot der `<EditorShell>` | Kontextuelle Details, Hauptansicht bleibt nutzbar. | Process-Inspector, Inbox-Item-Details |

**Zurück-Button bei Sub-Pages:** `<VBackButton>` oben links in der Content-Area, nicht in der Topbar (die bleibt statisch). Browser-Back muss genauso funktionieren.

### 7.6 States

| State | Komponente | Verhalten |
|---|---|---|
| Loading | `<VLoading variant="skeleton\|spinner">` | Skeleton in Listen, Spinner inline |
| Empty | `<VEmptyState>` | Zentriert, Icon + Headline + Action |
| Error transient | `<VToast variant="error">` | Auto-dismiss 5s |
| Error permanent | `<VAlert variant="error">` | Bleibt, schließbar (z.B. WS disconnected) |
| Success | `<VToast variant="success">` | Auto-dismiss 3s |

### 7.7 Forms

- Labels über dem Feld via `<VInput label="...">`. Help-Text und Errors gehen in Props der Komponente, nicht ins Template.
- Inline-Validation (Feld-Level). Submit-Button (`<VButton variant="primary">`) ist disabled bis alle Pflichtfelder valid sind.
- Form-Footer (Modal oder Form-Card): Cancel links (`<VButton variant="ghost">`), Primary rechts.

#### 7.7.1 Cancel / Apply / Save — Pflicht-Pattern für Edit-Dialoge

Edit-Dialoge (Modal **und** Sub-Page wenn die Seite eine konkrete Detail-Editor-Card ist) nutzen drei Footer-Buttons mit klar getrennten Semantiken:

| Button | Variant | Wirkung |
|---|---|---|
| **Cancel** | `ghost`, links | Verwirft Änderungen seit dem letzten Apply / Open. Verlässt den Dialog. |
| **Apply** | `secondary`, mitte | Persistiert die Änderungen, **bleibt im Dialog**. Bei Server-Fehler bleibt der Dialog auch — der Fehler wird im Dialog angezeigt. |
| **Save** | `primary`, rechts | Persistiert + verlässt den Dialog (== Apply ▶ Cancel-on-success). Bei Server-Fehler bleibt der Dialog stehen, die Fehlermeldung erscheint genauso wie bei Apply — der User kann korrigieren und nochmal Save oder Apply drücken. |

**Implementierungs-Konvention:**

```ts
async function apply(): Promise<boolean> {
  // … persistiere; setze editError bei Server-Fehler;
  // gibt true zurück wenn erfolgreich.
}

async function save(): Promise<void> {
  if (await apply()) closeDialog();
}
```

Das hält die Logik DRY: `save = apply + close-on-success`. Der Dialog-Komponent / Editor entscheidet was "close" konkret heißt (Back-To-List, Modal-Close, Side-Panel-Collapse).

**Warum die Trennung:** Wer iterativ editiert ("Title ändern, schauen ob's gut aussieht, Path ändern, schauen ob die Liste ihn richtig zeigt") will Apply. Wer fertig ist und zurück zur Übersicht will, drückt Save. Vor dieser Konvention war es ein Save-Button mit unscharfem Verhalten — manche Editoren schlossen, manche nicht; das verwirrt User.

**Gilt nicht für:**
- Reine Bestätigungs-Modals (z.B. "Delete?" → Cancel + Confirm). Da reicht ein einzelner Action-Button.
- Tool-Approval-Modals (z.B. "Tool X ausführen lassen?" → Cancel + Run). Single-Shot.
- Wizards mit Next/Back-Navigation. Eigene Konvention.

### 7.8 Refresh-Konvention für REST-Editoren

Jeder REST-only Editor hat einen Refresh-Trigger — entweder als Icon-Button oben in der Content-Area oder als `<VButton variant="ghost">` mit Refresh-Icon. F5 ist immer eine valide Alternative, da Editoren ihren State on-mount laden.

### 7.8a Projekt-Gedächtnis pro Browser-Tab

Jeder Editor hat eine eigene Projektauswahl, und jeder hatte eine eigene Vorstellung von „nichts gewählt": der Dokumenten-Explorer nahm das alphabetisch erste Projekt, Server-Tools und Setting-Forms öffneten auf `_tenant`, Run-Sicht und Chat-Picker auf gar nichts. Ein Editor-Wechsel hieß damit jedes Mal: dasselbe Projekt erneut anklicken.

`platform/lastProject.ts` hält deshalb das zuletzt bearbeitete Projekt — **in `sessionStorage`, also pro Browser-Tab**. Das ist die Gegenentscheidung zum Sidebar-Collapse-State, der auf dem Server liegt (`me/ui-state/sidebar`): der ist eine dauerhafte Vorliebe, dies ist der Ort, an dem der Leser *gerade* ist. Zwei Tabs stehen routinemäßig in zwei Projekten — dafür sind Tabs da —, ein geteilter Speicher würde also genau die Störung erzeugen, die das Feature beseitigen soll. `sessionStorage` überlebt zugleich die vollen Seitenladungen zwischen den Einzelseiten-Editoren, und das ist die ganze Spanne, die abzudecken ist. Der Schlüssel trägt Mandant und Login, damit ein Kontowechsel im selben Tab nichts erbt.

Drei Regeln:

1. **Explizit schlägt erinnert.** Ein `?project=` in der URL, eine Session, die ihr Projekt mitbringt, ein Deep-Link — alles davon hat „anders angegeben" gesagt. Der Recall beantwortet nur die Frage, was gelten soll, wenn *niemand* etwas gesagt hat.
2. **Gemerkt wird die wirksame Auswahl**, egal wie sie zustande kam — auch die aus der URL hydrierte. Wer einem Deep-Link in ein Projekt folgt, arbeitet dort; der nächste Editor soll dort öffnen.
3. **Geprüft wird gegen die Liste, die der Host wirklich anbietet** (`recallProject(namen)`), nicht gegen die Mandantenliste: der Setting-Forms-Picker blendet die `_user_*`-Hub-Projekte aus, und ein Wert, den das Dropdown nicht führt, ließe das Feld leer. Ein erinnertes Projekt kann außerdem gelöscht oder umbenannt worden sein.

**Wann ein erinnertes Projekt einen eingebauten Default ersetzen darf:** wenn dieser Default in derselben Auswahl weiter erreichbar ist. Setting-Forms führt „mandantenweit" dauerhaft im Dropdown, Insights „alle Projekte", Scopes den Mandanten-Knoten — dort ist der Default einen Klick entfernt und der Recall gewinnt. **Server-Tools ist die Ausnahme**: sein `_tenant` ist nur der Startwert, die Sidebar hat keine Zeile dafür, ein erinnertes Projekt würde die mandantenweiten Tool-Defaults also unerreichbar machen. Diese Seite merkt sich das gewählte Projekt, öffnet aber weiter auf `_tenant`. Aus demselben Grund wird der `_tenant`-Sentinel **nie** gemerkt: er ist die Defaults-Schicht, kein Projekt, in dem jemand arbeitet — ihn zu speichern verdrängte das echte.

Leer ist kein Löschen: `rememberProject(null)` ist ein No-op. Editoren führen „kein Projekt" ständig als Zwischenzustand (der Chat-Picker gibt seine Auswahl ab, sobald eine Session bindet), und keiner davon heißt, dass der Leser das Projekt verlassen hat.

Konsumenten: Cortex, Dokumente, Chat, Run-Sicht, Insights, Scopes, Setting-Forms (Recall + Remember) und Server-Tools (nur Remember).

### 7.9 Drucken — `data-print-root`

Ein Editor, der druckbar sein soll, markiert **einen** Teilbaum mit dem Attribut `data-print-root`. Alles Weitere macht die globale Print-Schicht `style/print.css` (aus `app.css` importiert, also auf jedem Entry aktiv):

- Jeder Vorfahre des Druckbereichs blendet die Zweige aus, die weder der Bereich sind noch ihn enthalten (`:has([data-print-root])`) — Topbar, Sidebar, Right-Panel, Composer verschwinden, ohne dass ein Editor sie einzeln benennt.
- Die Shell-Geometrie wird aufgelöst: `EditorShell` ist ein `h-screen overflow-hidden`-Grid mit Scroll-Regionen darin, und ein Browser druckt aus einem Scroll-Container nur den **sichtbaren** Ausschnitt. Ohne das Auflösen bekäme man genau einen Bildschirm statt des ganzen Inhalts.
- `.no-print` an Bildschirm-Bedienelementen, die *innerhalb* des Bereichs liegen (Hover-Buttons, Vorschlags-Ghosts, transiente Meldungen). `.print-only` ist die Gegenrichtung: ein Körper, den es nur fürs Papier gibt.
- Für die Dauer des Druckjobs wird das **Light-Theme** erzwungen (`ensurePrintLightTheme` in `platform/themeWeb.ts`, gehängt an `beforeprint`/`afterprint` plus die `print`-Media-Query für Safari). Der Dark-Mode erreicht den Drucker sonst als helle Schrift auf einer Füllung, die die Druckpipeline verwirft — also weiß auf weiß.

Eine Seite **ohne** `data-print-root` druckt unverändert: die `:has()`-Selektoren treffen nichts.

**Den Druckbereich beansprucht nur, wer die Seite ist.** Eine Komponente, die sowohl als Seite als auch als Seitenpanel läuft, darf das Attribut nicht fest setzen — sie würde sonst dort, wo sie nur Beiwerk ist, Cmd+P kapern und das eigentliche Ziel ausblenden. `ChatView` ist genau dieser Fall (Chat-Editor, Cortex-Panel, Inbox-Panel) und bekommt deshalb ein Prop `printable`, das allein `ChatApp` setzt. In Cortex und Inbox bleibt die Print-Schicht damit inert und die Seite druckt wie vorher.

**Konsumenten (v1):**

- **Chat-Verlauf** (`/chat`) — die vollständige Konversation inklusive aller Kind-Darstellungen, ohne Shell drumherum.
- **Cortex** (`DocumentTabShell`) — das **Dokument**, nie das Chat-Panel, auch wenn es offen ist. Jeder sichtbare Körper markiert sich selbst, gedruckt wird also, worauf der Leser gerade schaut: die gerenderte Ansicht, das Bild, die Code-Vorschau. Nur ein Tab ist gleichzeitig gemountet, es kann also nie zwei Druckbereiche geben.

**Der Edit-Modus ist der Sonderfall, und zwar ein stiller.** CodeMirror hält nur die Zeilen um den Viewport im DOM — den Editor zu drucken hieße, zwei Drittel einer langen Datei zu verlieren, ohne dass man dem Ausdruck etwas ansieht. Cortex rendert deshalb im Quelltext-Fall den vollen Text aus dem Modell in ein `.print-only`-`<pre>`, das den Druckbereich trägt (`printsSource`). Das ist die Ausnahme von „kein zweiter Renderpfad" — sie existiert, weil die Alternative ein unvollständiger Ausdruck wäre, der wie ein vollständiger aussieht.

**Lazy geladene Inhalte müssen sich am Druckbereich orientieren.** Gemessen gegen Chromes Print-Pipeline: was ein `beforeprint`-Handler **synchron** (oder in einem Microtask) ändert, landet noch im Ausdruck — ein `setTimeout(…, 0)` bereits nicht. Ein Fetch, der beim Druckstart losläuft, erreicht den laufenden Job also nie; ein `beforeprint`-Hook repariert bestenfalls den *zweiten* Ausdruck. Die Entscheidung muss vorher fallen, und das Signal steht im DOM: **innerhalb eines `[data-print-root]` zu sitzen ist die Erklärung „das hier ist fürs Papier bestimmt"**. `LinkCard` löst deshalb dort seine Vorschau beim ersten Leerlauf auf, auch ungesehen; außerhalb eines Druckbereichs (Cortex- und Inbox-Chat-Panel) bleibt es beim `IntersectionObserver`. Der Preis ist ein Vorschau-Request pro Link statt nur für die gescrollten — der Brain cached sie 7 Tage. Neue lazy Renderer folgen derselben Regel.

Kein eigener Print-Button, keine Print-Route.

## 8. Build und Dev-Workflow

### 8.1 DTO-Generierung

Das `generate-java-to-ts-maven-plugin` (siehe `vance/plugins/generate-java-to-ts-maven-plugin/`) wird in `vance-api/pom.xml` konfiguriert. Output-Verzeichnis ist relativ vom Modul aus:

```xml
<plugin>
  <groupId>de.mhus.vance.tools</groupId>
  <artifactId>generate-java-to-ts-maven-plugin</artifactId>
  <execution>
    <phase>generate-resources</phase>
    <goals><goal>generate</goal></goals>
    <configuration>
      <inputDirectory>${project.basedir}/src/main/java</inputDirectory>
      <outputDirectory>${project.basedir}/../../client/packages/generated/src</outputDirectory>
    </configuration>
  </execution>
</plugin>
```

Pfad-Begründung: `vance-api/` liegt unter `repos/vance/server/vance-api/`, Ziel ist `repos/vance/client/packages/generated/src/` — daher `../../client/...` (server → vance → client).

**Konvention:**
- Plugin überschreibt `.ts`-Dateien pro annotierter Java-Klasse mit Auto-Generated-Header.
- Plugin **löscht keine** veralteten Dateien. Wenn ein Java-DTO umbenannt oder gelöscht wird, muss die alte `.ts`-Datei manuell entfernt werden.
- Plugin generiert **Cross-File-Imports automatisch**: für jeden referenzierten Typ, der ebenfalls im Modell vorhanden ist (z.B. `MaximegalonType` referenziert von `MaximegalonDto`), wird ein `import { ... } from './…'` gesetzt. Der Scanner liest die *resolvierten* TS-Typen (nicht die rohen Java-Typen), damit Mappings wie `Map<K, V>` → `Record<string, V>` keine Phantom-Imports auf den Key-Typ erzeugen. TS-Builtins (`string`, `number`, `Date`, `Record`, `Promise`, …) sind ausgeschlossen.
- Der `index.ts` in `packages/generated/src/index.ts` ist **manuell gepflegt** und re-exportiert die DTOs, die ein Konsument tatsächlich braucht. Wird beim Hinzufügen neuer Editoren erweitert.
- Nimbus-Beispiel: `nimbus-wb/server/world-shared/pom.xml` und `nimbus-wb/client_world/packages/shared/src/generated/`.

### 8.2 Build-Befehle

**Java-Seite (Maven):**
```bash
cd vance/vance-api && mvn install        # Generiert DTOs als Seiteneffekt
```

**Frontend-Seite (pnpm):**
```bash
cd repos/vance/client
pnpm install
pnpm --filter @vance/generated build     # tsc → dist/
pnpm --filter @vance/shared build        # tsc → dist/
pnpm --filter @vance/vance-face build    # vite build → dist/
# oder kürzer:
pnpm -r build
```

**`wb`-Wrapper:** `mvn install` macht vier Schritte:

1. `mvn -pl vance-api,<alle vance-addon-brain-*> -am install -DskipTests` — existiert **nur**, um die TypeScript-DTOs neu zu generieren. Die Addon-Liste kommt aus einem Glob, ein neues Addon wird also automatisch mitgenommen; die Tests der per `-am` mitgezogenen Module (`vance-shared`, `vance-brain`) sind für das face-Bundle irrelevant und laufen deshalb nicht.
2. `cd repos/vance && pnpm install && pnpm -r build`
4. `pnpm -r test` — die vitest-Suiten laufen im face-Build **mit**.

Java-Devs müssen Node nicht installiert haben — der Frontend-Build wird nur bei `mvn install` getriggert. `mvn install` baut weiterhin nur Java.

### 8.3 Dev-Server

```bash
cd repos/vance/client
pnpm --filter @vance/vance-face dev      # vite dev mit HMR
```

Vite proxyt API-Aufrufe an den lokalen Brain (`http://localhost:9990` oder konfigurierbar via `VITE_BRAIN_URL`). Konfiguration analog `nimbus-wb/client_world/packages/controls/vite.config.ts`.

### 8.4 Vite-Konfiguration (Entries)

`packages/vance-face/vite.config.ts` deklariert **einen Rollup-Input je HTML-Datei**. Die Liste steht
dort und wird hier bewusst **nicht** abgeschrieben — eine Spec, die eine Konfiguration kopiert,
driftet von ihr weg, und genau das war bei dieser Passage jahrelang der Fall.

Was verbindlich ist, sind die drei Eigenschaften der Datei:

- **`index` ist der Arbeitsbereich**, nicht eine von vielen Seiten. Die vier Editor-Routen tauchen
  dort *nicht* als Inputs auf; sie sind lazy `import()`s in `src/shell/router.ts`, damit der
  Shell-Entry klein bleibt und ein Editor erst beim Betreten geladen wird.
- **Kein History-Fallback nötig.** Vites `appType` steht per Default auf `'spa'` und liefert für
  jeden extensionslosen Pfad die `index.html` — `/cortex` beantwortet der Dev-Server also von selbst.
  Wird `appType: 'mpa'` gesetzt, ändert sich das und die Routen brauchen eine eigene Rewrite-Regel.
- **Addons kommen zur Laufzeit**, nicht über die Config: `remotes` ist leer, die Registrierung macht
  `registerRemotes()` aus dem Manifest (§ Addon-System). Ein neues Addon erfordert keinen
  Config-Eintrag.

## 9. Editor-Konvention

**Eine Route im Arbeitsbereich** ist eine Komponente, kein Entry:

```
packages/vance-face/
├── index.html                               der Arbeitsbereich (ein Entry für alle Routen)
└── src/
    ├── shell/
    │   ├── main.ts                          Boot: Auth, Kind-Registry, Addon-Manifest, Router
    │   ├── router.ts                        Pfad → Komponente; die Regeln aus §3.0a
    │   └── ShellApp.vue                     <RouterView> plus session-weite Chrome
    └── <name>/<Name>App.vue                 die Route selbst — lazy geladen aus router.ts
```

**Eine Einzelseite** behält den alten Aufbau, weil sie ihn braucht:

```
packages/vance-face/
├── <name>.html                              Top-Level HTML mit <script type="module" src="/src/<name>/main.ts">
└── src/<name>/
    ├── main.ts                              Auth-Check → Vue-App mounten
    └── <Name>App.vue                        Root-Komponente
```

Sub-Komponenten und Sub-Views leben in `src/<name>/components/` und `src/<name>/views/`. Geteilte
Komponenten (Topbar, Sidebar, Modal-Wrapper) liegen in `src/components/`, geteilte Logik in
`src/composables/`.

**Ein Entry, der nur eine Handvoll Primitives braucht, importiert sie direkt** aus
`@vance/components` statt über den `@/components`-Barrel der Anwendung. Der Barrel re-exportiert
unter anderem `MarkdownView`, und eine Anwendung kann sich nicht seitenwirkungsfrei erklären
(`@/platform/bootWeb` wird genau *wegen* seiner Nebenwirkung importiert) — er ist damit strukturell
nicht tree-shakebar. Gemessen: `login.html` fiel dadurch von 609 auf 399 KB. Für Route-Chunks ist es
gleichgültig, die teilen sich den Chunk ohnehin.

**Vue-Router:** im Arbeitsbereich einer für alle Routen (`src/shell/router.ts`). Innerhalb einer
Einzelseite erlaubt, aber nicht verpflichtend — Seiten mit internen Tabs/Sub-Views können einen
eigenen mitbringen, Single-View-Seiten verzichten darauf.

### 9.1 Boilerplate `main.ts`

```typescript
import { createApp } from 'vue';
import { createPinia } from 'pinia';
import { ensureAuthenticated } from '@vance/shared/auth';
import App from './<Name>App.vue';
import '@/style/app.css';

await ensureAuthenticated();   // Redirect auf login.html falls kein gültiges JWT
const app = createApp(App);
app.use(createPinia());
app.mount('#app');
```

### 9.2 Auth-Check in `@vance/shared/auth`

```typescript
export async function ensureAuthenticated(): Promise<void> {
  const jwt = localStorage.getItem('vance.jwt');
  const exp = parseExp(jwt);
  if (!jwt || exp < Date.now()) {
    const next = encodeURIComponent(window.location.pathname + window.location.search);
    window.location.href = `/login.html?next=${next}`;
    return new Promise(() => {}); // Block weitere Ausführung
  }
}
```

## 10. WebSocket-Frames im Chat-Editor

`specification/public/websocket-protokoll.md` §6 ist die Quellspec; die Web-UI verwendet die folgenden bereits existierenden Frames, ohne neue Top-Level-Typen einzuführen:

| Wer | Frame | Zweck im Chat-Editor |
|---|---|---|
| Client → Server | `session-bootstrap` | Picker → Live-Übergang: Session create-or-resume + initiale Recipe / Engine |
| Client → Server | `session-resume` | Direkt-Resume bei Deep-Link (URL `?sessionId=...`) |
| Client → Server | `session-unbind` | Tab schließt sauber, ohne die Session zu beenden |
| Client → Server | `process-steer` | User-Eingabe ans Think-Process — Chat-Send-Pfad |
| Client → Server | `process-skill`, `process-compact` | Wenige erlaubte Slash-Commands (siehe §6.6) |
| Server → Client | `chat-message-stream-chunk` | Streaming-Tokens; optimistisches Rendering |
| Server → Client | `chat-message-appended` | Persist-Commit; ersetzt optimistische Chunks |
| Server → Client | `process-progress` | Side-Channel-Updates (`metrics` / `plan` / `status`) — Right-Panel, nicht Chat-Stream |
| Server → Client | `inbox-item-added`, `inbox-item-updated` | Optional, falls Chat-Editor einen Inbox-Badge in der Topbar zeigt |
| Server → Client | `error` | Bind-Fehler (siehe `websocket-protokoll.md` §5.1) und Frame-spezifische Errors |

**Web-Clients verwenden `client-tool-register` / `client-tool-invoke` / `client-tool-result` nicht** — Workspace-Tools sind CLI-/Desktop-Konzern.

Neuer Bedarf entsteht aus §6.5 nicht im WS-Protokoll, sondern im REST-Layer (`GET /brain/{tenant}/sessions/{id}/messages`).

## 11. Was später kommt (explizit nicht v1)

- Cross-Tab-Sync via BroadcastChannel oder SharedWorker.
- Live-Updates in Inbox/Process/Session-Editoren.
- API-Versionierung im WS-Welcome-Frame.
- HttpOnly-Cookie-Auth.
- Service-Worker, Offline, PWA.
- Eigenes Branding/Custom-Theme.

Diese Punkte sind bewusst aus v1 entfernt. Wenn ein Bedarf entsteht, wird hier eine v2-Sektion ergänzt.

## 12. Referenzen

- `nimbus-wb/client_world/` — pnpm-Workspace, Multi-Entry-Pattern, `tailwind.config.js`, `vite.config.ts`
- `nimbus-wb/server/world-shared/pom.xml` — Plugin-Konfiguration als Vorlage
- `vance/plugins/generate-java-to-ts-maven-plugin/` — der Generator selbst
- `specification/public/websocket-protokoll.md` — bestehende WS-Frames
- `specification/public/architektur-scopes-clients.md` — Scope-Hierarchie und Client-Modell
- `CLAUDE.md` — wird ergänzt um Web-UI-Modul-Struktur und Dependency-Regeln
