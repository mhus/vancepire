# Vancetope Facelift — Spezifikation

> **Stand Vancepire:** Die Apps liegen nicht in diesem Repository. Die Spec beschreibt den Vertrag, den die Web-UI für die Apps von Vancetope erfüllt.

> Status: v1. Diese Spec ist verbindlich für die Capacitor-Hülle
> unter `client_web/packages/facelift-bridge/`, das Custom-Plugin
> `client_web/packages/facelift-account-webview/`, sowie für die
> Facelift-spezifischen Code-Pfade in `client_web/packages/vance-face/`
> und `client_web/packages/shared/`. Laufende Entscheidungen + nicht-
> stabile Pläne (Share-Extension, Push, …) liegen unter
> `planning/vance-facelift*.md`.

## 1. Ziele und Abgrenzung

`vance-facelift` ist eine **native iOS-Hülle um die deployte Vancetope-
Web-UI**. Statt einen Mobile-Client von Grund auf zu schreiben, lädt
ein Capacitor-Wrapper die existierende `vance-face`-Website pro
Account in einem isolierten WKWebView. Multi-Identity, Native-
Bridges (Share, Voice, Push, Files, Camera, …) und sicherheits-
spezifische Affordances (PIN/Biometric-Lock) leben im Wrapper; die
Editor-Logik bleibt in der unveränderten Vue-Website.

**Was Facelift ist:**

- Ein dünner Native-Wrapper (iOS, später Android) um den existierenden
  Vue-Web-UI-Stack. Ein einziger Code-Pfad für Editor-Features —
  Browser, Facelift, künftiger Desktop-Wrapper teilen sich dieselben
  `vance-face`-Bundle-Dateien.
- Ablöser für das React-Native-Skelett unter
  `client_web/packages/vance-fingers/`. Fingers wird nicht mehr
  weiterentwickelt; Mobile-Features landen in Facelift.
- Eine App-Store-Distribution mit klarem nativen Mehrwert (Multi-
  Identity-Isolation, Share-Extension, PIN-Lock, Files-Export, …) —
  hinreichend nicht-trivial, um Apple-Review-Regel 4.2 zu erfüllen.

**Was Facelift v1 explizit nicht ist:**

- Keine Editor-Reimplementierung. Die Website bleibt die Wahrheit;
  Wrapper macht **nichts** an Chat / Inbox / Documents / … selbst.
- Kein offline-Mode. WebView hat Internet oder zeigt die Fehlerseite
  der Website.
- Kein Auth-Stack im Wrapper. Login passiert in der Website; der
  Wrapper kennt brain-URLs + optional Display-Names + (für Phase 2
  via Share-Extension) einen vom Login gespiegelten Bearer-Token.
- Kein WebView-Mehrwert über User-typing-URL-Bar. Facelift ist auf
  Vancetope-Deployments fokussiert; Wrapper-side Validierung verhindert,
  dass nicht-Vancetope-URLs gespeichert werden (§6).

## 2. Modul-Struktur

```
client_web/packages/
├── facelift-bridge/         @vance/facelift-bridge
├── facelift-account-webview/ @vance/facelift-account-webview
├── shared/                  @vance/shared        ← isFacelift(), requestBackToPicker(), …
└── vance-face/              @vance/vance-face    ← die gehostete Website; kennt Facelift
                                                    via UA-Suffix-Detect, sonst unverändert
```

### 2.1 `@vance/facelift-bridge` — der Wrapper

Capacitor-App (Capacitor 6, iOS 17 deployment target, Vue 3 + Vite +
Vue Router 4 + Tailwind). Bundle: nur das Picker-/Manage-/Lock-UI.

- `src/main.ts` — Boot. `configurePlatform` ist **NICHT** verdrahtet;
  der Wrapper hostet keine Website-Logik, nur die Native-Bridges
  oben drüber.
- `src/router.ts` — Hash-History. Routen: `/shell`, `/manage`,
  `/add`, `/edit/:id`, `/lock/setup`, `/lock/unlock`. Auth-Guard
  (Lock) prüft `isUnlocked()` und routet andernfalls auf
  `/lock/unlock` bzw. `/lock/setup`.
- `src/accounts/accountStore.ts` — Persistente Account-Liste in
  `@capacitor/preferences`. `Account = { id (UUID), faceUrl,
  displayName, createdAt, lastUsedAt }` — `faceUrl` ist die URL der
  `vance-face`-Deployment; der Brain ist same-origin via `/brain/*`-
  Proxy darin erreichbar. Auto-Aktivierung beim Add.
- `src/lock/lockStore.ts` — PIN-Hash + Salt in Preferences,
  Unlocked-Flag in-memory (§7).
- `src/views/ShellView.vue` — Host für den nativen Per-Account-
  WKWebView. Persistenter Header (Account-Switcher + Home + Reload
  + Manage); native WebView füllt den Rest (`VanceAccountWebView`-
  Plugin).
- `ios-template/` — committed Source-Files für native iOS-Setup,
  in das Xcode-Projekt von `scripts/cap-add-ios.sh` reingeschoben:
  - `App.entitlements` (App-Group)
  - `VanceShareExtension/{ShareViewController.swift, Info.plist,
    MainInterface.storyboard, VanceShareExtension.entitlements}`
- `scripts/cap-add-ios.sh` — automatisiert die einmaligen Patches
  (Deployment-Target hoch auf 17, URL-Scheme + Permission-Strings
  in Info.plist, App-Group-Entitlement, Share-Extension-Target via
  Ruby `xcodeproj`-Gem, App-Icon + Splash via `@capacitor/assets`).
- `scripts/integrate-share-extension.rb` — fügt das Share-Extension-
  Target programmatisch ins Xcode-Projekt ein.

**Deps:** `@capacitor/core/ios/preferences/splash-screen/status-bar`,
`@vance/facelift-account-webview`, `vue` + `vue-router` + `pinia`,
`@capacitor/assets` (dev). Keine Auth/REST/WS-Pakete — bewusst.

### 2.2 `@vance/facelift-account-webview` — das Custom-Plugin

Workspace-internes Capacitor-Plugin (Swift + TS-Proxy + .podspec).
Verantwortet:

- **Multi-Identity-WebView-Hosting:** pro Account ein WKWebView mit
  eigenem `WKWebsiteDataStore(forIdentifier: accountUUID)` → echte
  Cookie-/IndexedDB-/Service-Worker-Isolation auch bei mehreren
  Usern auf derselben Brain-Origin (§3.1).
- **JS-Bridge** (siehe §3.3) — Capacitor-Plugin-Methoden für den
  Wrapper-Vue-Code, plus WKScriptMessageHandler für die Website.
- **WKNavigationDelegate** für `vance-facelift://`-URL-Scheme-
  Capture (§4).
- **UA-Suffix-Injection** (§5).
- **Bridge-User-Script-Injection** (§3.3).
- **Biometric-API** (`LAContext`-Wrapper) — kein externes Plugin,
  ~30 LoC Swift.
- **App-Group-File-IO** für die Share-Extension (§8).

`Sources/VanceAccountWebViewPlugin/VanceAccountWebViewPlugin.swift`
ist das einzige Swift-File. Pod heißt `VanceFaceliftAccountWebview`
(Cocoapods-Namens-Konvention; nicht mit `vance-facelift` als
URL-Scheme verwechseln).

### 2.3 Dependency-Regeln (hart)

| Paket | Darf abhängen von |
|---|---|
| `@vance/facelift-account-webview` | `@capacitor/core` (peer). Kein anderes Workspace-Paket. |
| `@vance/facelift-bridge` | `@vance/facelift-account-webview`, `@capacitor/*`, Vue/Pinia/Router. **NICHT** von `@vance/shared`, `@vance/vance-face`, `@vance/generated` — der Wrapper hat keine Vancetope-Business-Logik. |
| `@vance/shared` | unverändert. Enthält die `isFacelift()` / `requestBackToPicker()`-Helper, die die Website verwendet, aber keine Wrapper-Imports. |
| `@vance/vance-face` | unverändert. Detektiert Facelift via `isFacelift()` aus `@vance/shared`, ruft `window.vanceFacelift.*` defensiv. Schlägt nicht fehl wenn die Bridge fehlt (= im Browser). |

## 3. Per-Account WebView-Modell

### 3.1 Isolation

Jeder Account in `accountStore` hat eine UUID (`crypto.randomUUID()`).
Das Plugin erzeugt pro UUID einen WKWebView mit
`WKWebsiteDataStore(forIdentifier: UUID(accountId)!)` — iOS 17+ Feature
für persistent, named data stores. Cookies, IndexedDB, LocalStorage,
Service-Worker leben pro UUID separat.

Konsequenz: zwei Accounts auf identischem Brain-Origin (z.B. derselbe
Tenant mit verschiedenen Usern, oder mehrere Tenants auf
`vance.example.com`) sehen sich gegenseitig nicht. Beim Account-Switch
über den Bottom-Sheet ist der jeweils andere WebView nur `isHidden=
true` — Sessions / Scroll-Positionen / laufende WS-Verbindungen leben
weiter.

**Lifecycle:**

- `present(accountId, url, bounds)` — erstes Mal: WebView wird erzeugt
  + URL geladen. Subsequente Calls: gecachten WebView zeigen +
  ggf. Bounds anpassen. Kein Reload bei Re-Show.
- `dismiss()` — verbergen, Cache bleibt.
- `setBounds({top, left, width, height})` — Frame ändern (Header-
  Resize, Geräte-Rotation, Bottom-Sheet-Anim).
- `reload()` — `.reload()` auf dem aktuellen WebView.
- `navigateHome({accountId, url})` — bei sichtbarem WebView neu
  laden, ohne den DataStore zu touch'en.
- `remove({accountId})` — WebView abräumen + `WKWebsiteDataStore.
  remove(forIdentifier:)`. Wird beim Remove-Account in `/manage`
  gerufen, damit die nächste Wiederverwendung der UUID einen leeren
  Cookie-Jar bekommt.

### 3.2 Geometrie

Wrapper-Header (Vue, im Capacitor-Main-WebView) liegt persistent
darüber. Das Plugin platziert den Account-WebView **unter** dem
Header. `ShellView.vue` misst die Header-Höhe per `ResizeObserver` +
`window.resize` und ruft `setBounds(...)` durch.

iOS-Capacitor-Konfig: `contentInset: 'never'` damit CSS-y=0 mit UIKit-
y=0 zusammenfällt — sonst überlagert der Native-WebView den Header
um die Safe-Area-Top-Höhe. JS-Floor 110pt im `currentBounds()` als
Cold-Start-Defensive (env(safe-area-inset-top) kann im allerersten
Frame 0 zurückgeben).

### 3.3 Die `window.vanceFacelift`-Bridge

Pro WebView injiziert das Plugin ein WKUserScript bei `atDocumentStart`:

```js
window.vanceFacelift = {
  accountId: '<uuid>',  // pro WebView substituiert
  exportFile(opts),     // { name, mime, base64 }  → iOS Files-Picker
  setShareCredentials(opts),  // { faceUrl, tenant, username, token, refreshToken? }
  setProjectSnapshot(projects)  // [{name, title?}, …]
};
```

Calls werden via `webkit.messageHandlers.vanceFacelift.postMessage(...)`
an Swift weitergegeben; Swift dispatcht nach `action`-Feld.

**Vertrag:**

- Die Bridge ist ein **fire-and-forget**-API (keine Result-Promises
  bei v1). Bei Erfolg läuft die native Aktion an, bei Fehler loggt
  Swift auf die Xcode-Console.
- `accountId` ist Read-Only — die Website kennt damit ihre eigene
  Wrapper-UUID, ohne sie aus einem Storage zu ziehen.
- Die Bridge ist **nur in Facelift verfügbar**. `@vance/shared`'s
  `isFacelift()` (User-Agent-Match) ist der Gate — wenn `false`,
  ist `window.vanceFacelift` nicht definiert.
- Erweiterungen der Bridge sind **additiv**: neue Action ohne
  Schema-Bump zulässig, solange bestehende Calls weiterlaufen.

## 4. `vance-facelift://`-URL-Scheme

In `Info.plist` über `CFBundleURLTypes` registriert. Die WebView-
Navigation zu `vance-facelift://<action>[?params]` wird vom Plugin-
WKNavigationDelegate abgefangen, gecancelt und als `urlOpen`-Event an
JS emittiert. `ShellView.vue` hört + routet.

**v1-Actions (host-segment ist der Action-Name):**

| URL | Effekt im Wrapper |
|---|---|
| `vance-facelift://back-to-picker` | Native WebView `dismiss()`, Router → `/manage`. |
| `vance-facelift://add-account` | dismiss, Router → `/add`. |
| `vance-facelift://switch-account` | Bottom-Sheet (Account-Switcher) öffnen. |

**Vertrag:**

- Die Website nutzt diese URLs als „raise an event" — typisch in
  Buttons / Menüeinträgen, die nur unter Facelift sichtbar sind
  (vgl. `EditorTopbar.vue`'s User-Menü).
- Im Browser sind diese Klicks no-op (das Schema ist nicht
  registriert).
- Neue Actions: Wrapper muss den Switch-Case in
  `ShellView.handleFaceliftUrl()` erweitern. Unbekannte Actions
  werden gelogt + ignoriert.

## 5. Facelift-Detection

Per-Account-WebView setzt `WKWebViewConfiguration.applicationName-
ForUserAgent = "VanceFacelift/<version>"`. iOS hängt diesen Suffix
an die normale Safari-UA an:

```
Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15
(KHTML, like Gecko) Mobile/15E148 VanceFacelift/0.1.0
```

Der Electron-Desktop (**Vancetope**, `facelift-desktop`) hängt **zwei**
Tokens an — erst den allgemeinen, dann einen Desktop-only-Zusatz
(`DESKTOP_USER_AGENT_TOKEN` in `account-view-manager.ts`):

```
… Chrome/130.0.0.0 Electron/44.3.0 Safari/537.36 VanceFacelift/0.1.0 VanceFaceliftDesktop/0.1.0
```

Der Zusatz ist der Gate für **Desktop-only-Erweiterungen** der Web-UI:
Features, die auf iPad/iPhone keinen Sinn ergeben, branchen auf
`isFaceliftDesktop()` und sind damit auf iOS/Android (und im Browser)
stillschlafend. Nie per Device-String (`iPhone`/`iPad`) sniffen — der
explizite Token ist der Vertrag. Die Tokens fließen auch als HTTP-`User-Agent`-
Header zum Brain, sodass auch serverseitig differenziert werden könnte.

**Detection-Vertrag (`@vance/shared/facelift/index.ts`):**

```ts
export function isFacelift(): boolean;
export function getFaceliftVersion(): string | null;
export function isFaceliftDesktop(): boolean;
export function getFaceliftDesktopVersion(): string | null;
export function requestBackToPicker(): void;
export function requestSwitchAccount(): void;
export function requestAddAccount(): void;
```

`isFacelift()` matcht `/\bVanceFacelift\//`. Brain-Side identisch via
`User-Agent`-HTTP-Header — der Brain darf an Facelift abweichend
antworten (Cookie-Settings, optionalisierte Routen, etc.), v1 macht
das aber nicht.
`isFaceliftDesktop()` matcht `/\bVanceFaceliftDesktop\//` und impliziert stets `isFacelift()`.

**UA ist UI-Gate, nicht Capability-Gate:** `isFaceliftDesktop()` steuert
Kosmetik (Desktop-only-Erweiterungen der Web-UI). Die Capability für die
Agent-Tools (`client_file_*`/`client_exec_*`) entscheidet ausschließlich die
vom Electron-Preload injizierte Bridge (`window.vanceDesktopTools`) plus die
lokale Freigabe — beides existiert nur in der echten Desktop-App und lässt sich
per UA nicht fälschen. Siehe [desktop-agent-tools](desktop-agent-tools.md) §6.

`request*()`-Helper feuern `window.location.href = 'vance-facelift://
<action>'` ab; no-op außerhalb von Facelift.

## 6. `/config.json` — Runtime-Konfiguration des Brains

Statisch ausgeliefert unter `vance-face`'s nginx-Root als
`/config.json`. Pod-Entrypoint überschreibt beim Container-Start mit
Pod-Env-Werten (kein Vite-`VITE_*`-Variablen-Pattern — Image bleibt
deployment-agnostisch).

**Schema (v1):**

```json
{
  "product": "vance",
  "schema": 1,
  "version": "<face-build-version>",
  "deployment": "<env-VANCE_DEPLOYMENT>",
  "hostname": "<env-HOSTNAME>",
  "buildSha": "<env-VANCE_BUILD_SHA>",
  "title": "<env-VANCE_FACE_TITLE>",
  "backlink": "<env-VANCE_FACE_BACKLINK>"
}
```

`product === "vance"` ist der Identifier. Erweiterungen sind additiv;
`schema` bumpt nur bei breaking changes.

**Konsumenten:**

- `vance-face` selbst (`src/platform/runtimeConfig.ts`) — zeigt
  `title` + `backlink` unter dem „vance"-Wordmark auf der Login-
  Seite + im EditorTopbar.
- Wrapper `verifyVanceUrl(url)` in `facelift-bridge/src/accounts/
  verifyVanceUrl.ts` — vor `addAccount()` + bei faceUrl-Edit holt er
  `<url>/config.json` und prüft `product === "vance"`. Verhindert, dass
  Tipper a la `https://google.de` gespeichert werden. **Schließt
  absichtlichen Fraud nicht aus** (jeder Server kann eine matching
  Datei ausliefern) — das ist akzeptiert.
  **Transport ist plattformabhängig:** auf nativ iOS/Android läuft der
  GET über `CapacitorHttp` (URLSession, kein CORS-Preflight). Im
  Electron-Desktop-Shell würde CapacitorHttp auf Browser-`fetch`
  zurückfallen — CORS-Preflight, den eine Vance-Deployment auf
  `/config.json` nicht beantwortet (designbedingt nativ, kein CORS).
  Deshalb routet der Desktop-Shell den Verify-GET durch den
  Electron-Main-Process (`window.faceliftDesktop.httpGet`, Node `fetch`,
  kein CORS) — dasselbe no-CORS-Verhalten wie der native Pfad. Die
  IPC-Verkabelung lebt in `facelift-desktop/src/ipc.ts`
  (`facelift:httpGet`) + `preload.ts`; der Contract (`HttpGetOptions`/
  `HttpGetResult`, strukturell kompatibel zu Capacitors `HttpResponse`)
  in `facelift-account-webview/src/definitions.ts`.

`vance-face`'s Vite-Dev-Server-Proxy auf `/brain/*` ist auf
`http://localhost:9990` hartcodiert (kein Build-Time-Env-Var). In
Produktion ist face same-origin-served by brain; falls die zwei
einmal getrennt werden, wandert die Brain-URL in `/config.json`
(Schema-Erweiterung, Loader-Refactor — Phase 2).

## 7. PIN- + Biometric-Lock

Lock vor jedem Wrapper-Boot, aber **optional**. Vue-Routen mit
`meta.skipLockGuard !== true` sind durch den Router-`beforeEach`
blockiert, solange das Gate nicht offen ist.

Der PIN ist bewusst **nicht** Pflicht. Eine App, die eine selbst
erfundene Credential verlangt, bevor sie irgendetwas gezeigt hat, ist
eine Wand — und App Review steht ohne Ausweg davor. Wer das Setup
ablehnt, kommt durch; die Entscheidung wird gemerkt, bis unter
Accounts → Security ein PIN gesetzt wird. Was der Lock schützt, ist
ein Gerät, das jemand anders in die Hand nehmen könnte — diese
Abwägung gehört dem Besitzer.

Der Router kennt die Regel nicht selbst: `evaluateLockGate()` im
Store beantwortet `'unlocked' | 'needs-unlock' | 'needs-setup'`, der
Guard mappt nur noch auf Routen. „Abgelehnt zählt als offen" ist
Lock-Policy, kein Routing.

**Persistence (`facelift-bridge/src/lock/lockStore.ts`):**

- `vance.lock.pinSalt` (16-byte random hex, neu beim PIN-Set)
- `vance.lock.pinHash` (SHA-256 over `salt:pin`, hex)
- `vance.lock.pinDeclined` (`"true"`, sobald „Not now" getippt wurde;
  `setPin()` löscht den Key wieder)
- `vance.lock.biometricEnabled` (`"true"` / `"false"`)

Alle in `@capacitor/preferences` = iOS `UserDefaults`. **Wipes on
App-Deinstallation** (anders als Keychain — bewusst, damit eine
Neuinstallation auf der Setup-Seite landet und nicht in einem PIN-
Lock-Loop ohne Reset-Knopf).

Unlock-Flag (`isUnlocked()`) ist **in-memory**. App-Background →
Foreground bleibt unlocked; Hard-Kill aus dem Multitasker re-lockt
beim nächsten Cold-Start.

**Setup-Flow:**

- `/lock/setup` → PIN eingeben (4–6 Ziffern) → Confirm → speichern.
- „Not now" nur solange **kein** PIN konfiguriert ist. Über
  `/manage` → „Change PIN" existiert einer, und Überspringen läse
  sich dort als „entfernen" — das tut dieser Screen nicht.
- Bei Re-Setup über `/manage` → „Change PIN" v1: kein Old-PIN-Check
  (App ist unlocked, das ist die implizite Autorität). v2 ergänzt
  die Verifikation.
- Ohne PIN heißt der Manage-Eintrag „Set PIN" statt „Change PIN",
  und der Face-ID-Toggle ist ausgeblendet: Der Unlock-Screen hat
  sonst keine Credential, auf die er zurückfallen kann.

**Unlock-Flow:**

- `/lock/unlock` → PIN-Pad. Bei korrektem PIN:
  `markUnlockedByBiometric()` oder `verifyPin()` setzen
  `unlockedInMemory = true`, Router springt zu `next`-Query oder `/`.
- Wenn `isBiometricEnabled()`: `onMounted` triggert sofort
  `tryBiometricUnlock()` → bei Erfolg ohne PIN durch.

**Biometric-API:** dünner Wrapper um die Plugin-Methoden
`isBiometricAvailable()` + `authenticateBiometric({reason})`.
Native Implementation via `LAContext.evaluatePolicy(.deviceOwner-
AuthenticationWithBiometrics, …)`. **Kein** externes
`capacitor-native-biometric`-Pod.

**Info.plist:** `NSFaceIDUsageDescription` ist gesetzt; iOS crasht
sonst beim ersten Face-ID-Versuch.

## 9. „Open in Vancetope App"-Banner

`vance-face`'s `IndexApp.vue` rendert beim Login einen schmalen
Streifen oben:

```
📱 Vancetope has a native iOS app — Open ›
```

Sichtbar **nur** wenn:

- `navigator.userAgent` matcht `/iPhone|iPad|iPod/`
- `!isFacelift()` — also nicht schon im Wrapper

Tap → `window.location.href = 'vance-facelift://'`. iOS startet die
Facelift-App, falls installiert (das URL-Scheme ist registriert);
sonst passiert visuell nichts (App-Store-Link kommt in Phase 2,
sobald Vancetope im Store ist).

## 10. Asset-Pipeline

Source-SVGs unter `facelift-bridge/assets/icon-source.svg` +
`splash-source.svg` mit dem mathematischen Italic-v (U+1D463, STIX
Two Math) als Markenzeichen. Pipeline:

1. `pnpm assets:regenerate-png` — `qlmanage`-basierte SVG→PNG-
   Konvertierung (macOS-only, kein Dev-Dep nötig)
2. `pnpm assets:generate` — `@capacitor/assets` fan-out auf alle
   iOS-Größen (Icon-Set, Splash für light/dark)

Beide Steps laufen automatisch in `pnpm cap:add:ios` (= `scripts/
cap-add-ios.sh`).

## 11. Build- + Deploy-Pfade

| Was | Befehl | Resultat |
|---|---|---|
| Wrapper-Bundle bauen | `mvn install facelift` | DTOs (vance-api) sind hier nicht nötig; nur `@vance/facelift-account-webview` + `@vance/facelift-bridge` |
| iOS-Projekt einrichten | `pnpm cap:add:ios` (in `facelift-bridge`) | `ios/`-Ordner mit Cocoapods, Entitlements, Share-Extension-Target |
| Native-Build | Xcode `⌘B` | App + Extension werden zusammen gebaut |
| Simulator | Xcode `⌘R` | App läuft. Share-Extension benötigt eingerichtete App-Groups (Paid Dev Program). |
| Device | siehe `planning/vance-facelift-device-deploy.md` | Personal Team: 7-Tage-Signing, keine Share-Extension. Paid Team: voll. |

`vance-face` und `vance-brain` haben **keinen** Facelift-spezifischen
Build-Pfad. Die Website wird wie üblich deployed (`mvn install`,
Docker-Image); Wrapper lädt sie zur Laufzeit pro Account.

## 12. Was Facelift NICHT macht (v1)

Diese Punkte sind **bewusst** nicht implementiert. Wenn ein Vorschlag
in diese Richtung kommt: erst Spec-Änderung diskutieren, nicht ad-
hoc bauen.

- **Kein Browser-Modus.** Die WebView ist auf die Brain-Origin der
  jeweiligen Account-URL beschränkt; navigationen werden nicht weiter
  gefiltert (Vancetope-Brain ist die vertrauenswürdige Quelle).
  Hard-Origin-Lock + externe-Link-zu-Safari ist Phase 2 (vgl.
  planning, falls Bedarf).
- **Keine Push-Notifications.** APNs-Setup + Server-Dispatcher sind
  Phase 4 (planning/vance-facelift-share-extension.md notiert).
- **Keine Universal-Links.** `vance-facelift://` reicht für In-App
  + Cross-App-Triggers. Universal-Links (`https://vance.example.com/...`
  öffnet die App) kommen wenn Brain Apple-Site-Association ausliefert.
- **Kein iCloud-Sync der Account-Liste.** App-Deinstallation =
  Account-Liste weg. Re-Eingabe akzeptiert.
- **Kein Voice / STT, kein Camera-Plugin im Wrapper.** Die existierenden
  Browser-File-Inputs in `vance-face` (Documents-Upload, Chat-
  Attach) öffnen den iOS-System-Picker — der bietet Photo Library +
  Take Photo + Files-App ohnehin an. Capacitor-Plugins kommen nur
  rein wenn ein Use-Case mehr Kontrolle braucht.
- **Kein Android-Pendant.** Facelift v1 ist iOS-only. Android-Build
  ist späterer Workflow (Capacitor unterstützt es, aber der
  Account-WebView braucht ein WebKit-Android-Pendant + die App-
  Groups-Logik muss umgeschrieben werden).

## 13. Referenz

- `specification/public/vance-facelift.md` — Architektur-Entscheidungen (MPA-vs-
  SPA-Shell, Wrapper-vs-Native, Bridge-Modell)
- `planning/vance-facelift-share-extension.md` — Status + Steps für
  die Share-Extension nach Dev-Program-Aktivierung
- `planning/vance-facelift-device-deploy.md` — Personal Team
  (kostenlos, 7-Tage) vs. Paid Dev Program ($99/Jahr) für Deployment
  auf eigenes iPhone/iPad
- `client_web/packages/facelift-bridge/README.md` — Setup-Anleitung
  inkl. Xcode-Klick-Schritte für App-Groups
- `client_web/packages/facelift-account-webview/ios/Sources/.../
  VanceAccountWebViewPlugin.swift` — die zentrale Swift-Implementierung
- `specification/public/web-ui.md` — Web-UI-Spezifikation (was Facelift
  hostet); §3 Editor-Inventar, §7 Style-Guide
- `specification/public/user-interaction.md` — Inbox-Modell, das die
  Share-Extension füllt

## 13. Live-Tabs pro Profil (Stufe 1: Desktop, 2026-10-12)

Jedes Profil hat **mehrere Tabs** (1–10, Standard 1): jeder Tab ist ein
**eigener WebView** mit eigener Session-Bindung, alle Tabs teilen die
Profil-Partition (Login, Cookies, LocalStorage). Planung inkl. Mobile-
Stufe: `planning/desktop-profile-tabs.md` — Modell B („Live-Tabs"),
bewusst gegen URL-Tabs (State-Verlust beim Wechsel = die Frustation,
die Tabs verhindern sollen).

**Besitzverhältnisse:** Die **Shell** (Vue, `facelift-bridge` — ein
Code für Desktop und Mobile) besitzt die Tab-Liste im RAM: Ids, Titel,
aktiv; **nicht persistent** — App-Start = ein Tab. Der **Native-Host**
cached einen WebView pro `(accountId, tabId)` (Electron:
`account-view-manager.ts`, Views-Map mit Composite-Key; iOS: Plugin,
Stufe 2 — gleiche DataStore-Isolation pro Account).

**Semantik:**

- `present({accountId, tabId?, url, bounds})` — Tab zeigen (create or
  re-attach); `url` nur beim ersten Anlegen geladen. Fehlt `tabId`:
  aktiver Tab des Profils (erste Present erzeugt Tab „1").
- Tab-Wechsel = versteckt/zeigt nur — **kein Reload**, Page-State
  (Eingaben, Scroll, WS) überlebt. Verifikationskriterium der Stufe 1
  war exakt das (Text im Chat-Composer → Tab wechseln → zurück → Text
  steht noch, ohne neue Navigation-Entry).
- `closeTab` zerstört den WebView; min 1 (× versteckt sich), max 10 (+
  versteckt sich) — Shell-Regeln, nicht native.
- Bounds/reload/navigateHome adressieren den aktiven Tab (bzw. alle
  Tabs des aktiven Profils bei setBounds).
- **Tab-Titel**: URL-abgeleitet (Seitentyp · Projekt) — der Native-Host
  pushed `tabUrl` bei `did-navigate`; die Shell kann das Webview-DOM
  nicht lesen. (Echte Dokument-Titel: spätere Stufe.)

**Zwei-Finger-Swipe = back/forward (2026-10-12):** Electron hat KEINE
native Zwei-Finger-Historien-Navigation — der Chromium-Content-Overscroll
(`OverscrollHistoryNavigation`) ist aus dem Binary ENTFERNT (gegen
Electron 44s Framework verifiziert: null Treffer), der mac-Swiper lebt in
der Chrome-Layer, die Electron nicht einbaut, und der Electron-PR, der
ihn portiert, ist unmerged. Der Trackpad-Swipe kommt bei
Standardeinstellungen als **Wheel-Events mit deltaX** an — die Face
klassifiziert sie selbst (`platform/swipeHistory.ts`, Desktop-gated über
die Bridge; im Browser bleibt der native Swipe): horizontal-dominant +
250px Schwelle → `history.back()/forward()`. **Verzehr-Schutz:**
`preventDefault`te Events (Canvas/Scribble) invalidieren die Sequenz,
horizontal scrollbare Vorfahren (Sheets) blocken die Richtung,
vertikal-dominant ist Scrollen. Der 3-Finger-Fenster-`swipe`-Event bleibt
als Zweitpfad (braucht die Trackpad-Einstellung „mit zwei oder drei
Fingern").

**Bewusste Konsequenzen:** Speicher = ein Rendererprozess pro Tab
(Kappe 10 ist der bewusste Preis); Profil-Wechsel lässt die anderen
Tabs geladen (sonst wäre B beim Wechsel kaputt); zwei Tabs auf dem
selben Chat-Session = `allowMultipleClients`-Fall (Browser-Parität).
iOS bekommt in Stufe 2 ein LRU-Ventil gegen Speicherdruck (am längsten
inaktiver, nicht-aktiver Tab entladen, Rehydratation beim Wechsel).
