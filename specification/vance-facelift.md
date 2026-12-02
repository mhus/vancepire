# Vancetope Facelift — Specification

> **State in Vancepire:** The apps do not live in this repository. The spec describes the contract that the web UI fulfills for the Vancetope apps.

> Status: v1. This spec is binding for the Capacitor shell
> under `client_web/packages/facelift-bridge/`, the custom plugin
> `client_web/packages/facelift-account-webview/`, as well as for the
> Facelift-specific code paths in `client_web/packages/vance-face/`
> and `client_web/packages/shared/`. Ongoing decisions + non-
> stable plans (share extension, push, …) live under
> `planning/vance-facelift*.md`.

## 1. Goals and delineation

`vance-facelift` is a **native iOS shell around the deployed Vancetope
web UI**. Instead of writing a mobile client from scratch, a
Capacitor wrapper loads the existing `vance-face` website per
account in an isolated WKWebView. Multi-identity, native
bridges (share, voice, push, files, camera, …) and security-
specific affordances (PIN/biometric lock) live in the wrapper; the
editor logic stays in the unchanged Vue website.

**What Facelift is:**

- A thin native wrapper (iOS, later Android) around the existing
  Vue web UI stack. A single code path for editor features —
  browser, Facelift, a future desktop wrapper share the same
  `vance-face` bundle files.
- Successor to the React Native skeleton under
  `client_web/packages/vance-fingers/`. Fingers is no longer
  developed further; mobile features land in Facelift.
- An App Store distribution with clear native added value (multi-
  identity isolation, share extension, PIN lock, files export, …) —
  sufficiently non-trivial to satisfy Apple review rule 4.2.

**What Facelift v1 explicitly is not:**

- No editor reimplementation. The website stays the truth;
  the wrapper does **nothing** with chat / inbox / documents / … itself.
- No offline mode. The WebView has internet or shows the error page
  of the website.
- No auth stack in the wrapper. Login happens in the website; the
  wrapper knows brain URLs + optionally display names + (for phase 2
  via the share extension) a bearer token mirrored from the login.
- No WebView added value beyond a user-typing URL bar. Facelift is focused on
  Vancetope deployments; wrapper-side validation prevents
  non-Vancetope URLs from being stored (§6).

## 2. Module structure

```
client_web/packages/
├── facelift-bridge/         @vance/facelift-bridge
├── facelift-account-webview/ @vance/facelift-account-webview
├── shared/                  @vance/shared        ← isFacelift(), requestBackToPicker(), …
└── vance-face/              @vance/vance-face    ← the hosted website; knows Facelift
                                                    via UA suffix detect, otherwise unchanged
```

### 2.1 `@vance/facelift-bridge` — the wrapper

Capacitor app (Capacitor 6, iOS 17 deployment target, Vue 3 + Vite +
Vue Router 4 + Tailwind). Bundle: only the picker/manage/lock UI.

- `src/main.ts` — boot. `configurePlatform` is **NOT** wired up;
  the wrapper hosts no website logic, only the native bridges
  on top of it.
- `src/router.ts` — hash history. Routes: `/shell`, `/manage`,
  `/add`, `/edit/:id`, `/lock/setup`, `/lock/unlock`. The auth guard
  (lock) checks `isUnlocked()` and otherwise routes to
  `/lock/unlock` or `/lock/setup`.
- `src/accounts/accountStore.ts` — persistent account list in
  `@capacitor/preferences`. `Account = { id (UUID), faceUrl,
  displayName, createdAt, lastUsedAt }` — `faceUrl` is the URL of the
  `vance-face` deployment; the brain is reachable same-origin via the `/brain/*`
  proxy within it. Auto-activation on add.
- `src/lock/lockStore.ts` — PIN hash + salt in preferences,
  unlocked flag in memory (§7).
- `src/views/ShellView.vue` — host for the native per-account
  WKWebView. Persistent header (account switcher + home + reload
  + manage); the native WebView fills the rest (`VanceAccountWebView`
  plugin).
- `ios-template/` — committed source files for the native iOS setup,
  pushed into the Xcode project by `scripts/cap-add-ios.sh`:
  - `App.entitlements` (app group)
  - `VanceShareExtension/{ShareViewController.swift, Info.plist,
    MainInterface.storyboard, VanceShareExtension.entitlements}`
- `scripts/cap-add-ios.sh` — automates the one-time patches
  (raise deployment target to 17, URL scheme + permission strings
  in Info.plist, app group entitlement, share extension target via
  the Ruby `xcodeproj` gem, app icon + splash via `@capacitor/assets`).
- `scripts/integrate-share-extension.rb` — inserts the share extension
  target programmatically into the Xcode project.

**Deps:** `@capacitor/core/ios/preferences/splash-screen/status-bar`,
`@vance/facelift-account-webview`, `vue` + `vue-router` + `pinia`,
`@capacitor/assets` (dev). No auth/REST/WS packages — deliberately.

### 2.2 `@vance/facelift-account-webview` — the custom plugin

Workspace-internal Capacitor plugin (Swift + TS proxy + .podspec).
Responsible for:

- **Multi-identity WebView hosting:** per account a WKWebView with its
  own `WKWebsiteDataStore(forIdentifier: accountUUID)` → real
  cookie/IndexedDB/service-worker isolation even with several
  users on the same brain origin (§3.1).
- **JS bridge** (see §3.3) — Capacitor plugin methods for the
  wrapper Vue code, plus WKScriptMessageHandler for the website.
- **WKNavigationDelegate** for `vance-facelift://` URL scheme
  capture (§4).
- **UA suffix injection** (§5).
- **Bridge user script injection** (§3.3).
- **Biometric API** (`LAContext` wrapper) — no external plugin,
  ~30 LoC Swift.
- **App group file IO** for the share extension (§8).

`Sources/VanceAccountWebViewPlugin/VanceAccountWebViewPlugin.swift`
is the only Swift file. The pod is called `VanceFaceliftAccountWebview`
(CocoaPods naming convention; not to be confused with `vance-facelift` as
the URL scheme).

### 2.3 Dependency rules (hard)

| Package | May depend on |
|---|---|
| `@vance/facelift-account-webview` | `@capacitor/core` (peer). No other workspace package. |
| `@vance/facelift-bridge` | `@vance/facelift-account-webview`, `@capacitor/*`, Vue/Pinia/Router. **NOT** on `@vance/shared`, `@vance/vance-face`, `@vance/generated` — the wrapper has no Vancetope business logic. |
| `@vance/shared` | unchanged. Contains the `isFacelift()` / `requestBackToPicker()` helpers that the website uses, but no wrapper imports. |
| `@vance/vance-face` | unchanged. Detects Facelift via `isFacelift()` from `@vance/shared`, calls `window.vanceFacelift.*` defensively. Does not fail if the bridge is missing (= in the browser). |

## 3. Per-account WebView model

### 3.1 Isolation

Every account in `accountStore` has a UUID (`crypto.randomUUID()`).
The plugin creates per UUID a WKWebView with
`WKWebsiteDataStore(forIdentifier: UUID(accountId)!)` — an iOS 17+ feature
for persistent, named data stores. Cookies, IndexedDB, LocalStorage,
service workers live separately per UUID.

Consequence: two accounts on an identical brain origin (e.g. the same
tenant with different users, or several tenants on
`vance.example.com`) do not see each other. On account switch
via the bottom sheet the respective other WebView is merely `isHidden=
true` — sessions / scroll positions / running WS connections live
on.

**Lifecycle:**

- `present(accountId, url, bounds)` — first time: the WebView is created
  + URL loaded. Subsequent calls: show the cached WebView +
  adjust bounds if needed. No reload on re-show.
- `dismiss()` — hide, cache stays.
- `setBounds({top, left, width, height})` — change the frame (header
  resize, device rotation, bottom sheet animation).
- `reload()` — `.reload()` on the current WebView.
- `navigateHome({accountId, url})` — with a visible WebView reload,
  without touching the DataStore.
- `remove({accountId})` — tear down the WebView + `WKWebsiteDataStore.
  remove(forIdentifier:)`. Called on remove-account in `/manage`
  so that the next reuse of the UUID gets an empty
  cookie jar.

### 3.2 Geometry

The wrapper header (Vue, in the Capacitor main WebView) lies persistently
above. The plugin places the account WebView **below** the
header. `ShellView.vue` measures the header height via `ResizeObserver` +
`window.resize` and passes it through with `setBounds(...)`.

iOS Capacitor config: `contentInset: 'never'` so that CSS y=0 coincides with UIKit
y=0 — otherwise the native WebView overlaps the header
by the safe-area-top height. JS floor 110pt in `currentBounds()` as
cold-start defensive (env(safe-area-inset-top) can return 0 in the very first
frame).

### 3.3 The `window.vanceFacelift` bridge

Per WebView the plugin injects a WKUserScript at `atDocumentStart`:

```js
window.vanceFacelift = {
  accountId: '<uuid>',  // substituted per WebView
  exportFile(opts),     // { name, mime, base64 }  → iOS Files picker
  setShareCredentials(opts),  // { faceUrl, tenant, username, token, refreshToken? }
  setProjectSnapshot(projects)  // [{name, title?}, …]
};
```

Calls are passed to Swift via `webkit.messageHandlers.vanceFacelift.postMessage(...)`;
Swift dispatches by the `action` field.

**Contract:**

- The bridge is a **fire-and-forget** API (no result promises
  in v1). On success the native action starts, on error
  Swift logs to the Xcode console.
- `accountId` is read-only — the website thereby knows its own
  wrapper UUID without pulling it from a storage.
- The bridge is **available only in Facelift**. `@vance/shared`'s
  `isFacelift()` (user-agent match) is the gate — if `false`,
  `window.vanceFacelift` is not defined.
- Extensions of the bridge are **additive**: a new action without
  a schema bump is permitted as long as existing calls keep working.

## 4. `vance-facelift://` URL scheme

Registered in `Info.plist` via `CFBundleURLTypes`. WebView
navigation to `vance-facelift://<action>[?params]` is intercepted by the plugin
WKNavigationDelegate, canceled and emitted to
JS as a `urlOpen` event. `ShellView.vue` listens + routes.

**v1 actions (the host segment is the action name):**

| URL | Effect in the wrapper |
|---|---|
| `vance-facelift://back-to-picker` | Native WebView `dismiss()`, router → `/manage`. |
| `vance-facelift://add-account` | dismiss, router → `/add`. |
| `vance-facelift://switch-account` | Open the bottom sheet (account switcher). |

**Contract:**

- The website uses these URLs as "raise an event" — typically in
  buttons / menu entries that are visible only under Facelift
  (cf. the user menu of `EditorTopbar.vue`).
- In the browser these clicks are no-ops (the scheme is not
  registered).
- New actions: the wrapper has to extend the switch case in
  `ShellView.handleFaceliftUrl()`. Unknown actions
  are logged + ignored.

## 5. Facelift detection

The per-account WebView sets `WKWebViewConfiguration.applicationName-
ForUserAgent = "VanceFacelift/<version>"`. iOS appends this suffix
to the normal Safari UA:

```
Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15
(KHTML, like Gecko) Mobile/15E148 VanceFacelift/0.1.0
```

The Electron desktop (**Vancetope**, `facelift-desktop`) appends **two**
tokens — first the general one, then a desktop-only addition
(`DESKTOP_USER_AGENT_TOKEN` in `account-view-manager.ts`):

```
… Chrome/130.0.0.0 Electron/44.3.0 Safari/537.36 VanceFacelift/0.1.0 VanceFaceliftDesktop/0.1.0
```

The addition is the gate for **desktop-only extensions** of the web UI:
features that make no sense on iPad/iPhone branch on
`isFaceliftDesktop()` and are thereby dormant on iOS/Android (and in the browser).
Never sniff by device string (`iPhone`/`iPad`) — the
explicit token is the contract. The tokens also flow as the HTTP `User-Agent`
header to the brain, so that differentiation could also happen server-side.

**Detection contract (`@vance/shared/facelift/index.ts`):**

```ts
export function isFacelift(): boolean;
export function getFaceliftVersion(): string | null;
export function isFaceliftDesktop(): boolean;
export function getFaceliftDesktopVersion(): string | null;
export function requestBackToPicker(): void;
export function requestSwitchAccount(): void;
export function requestAddAccount(): void;
```

`isFacelift()` matches `/\bVanceFacelift\//`. Brain-side identical via the
`User-Agent` HTTP header — the brain may answer Facelift differently
(cookie settings, optionalized routes, etc.), v1 does not do
that though.
`isFaceliftDesktop()` matches `/\bVanceFaceliftDesktop\//` and always implies `isFacelift()`.

**UA is a UI gate, not a capability gate:** `isFaceliftDesktop()` controls
cosmetics (desktop-only extensions of the web UI). The capability for the
agent tools (`client_file_*`/`client_exec_*`) is decided exclusively by the
bridge injected by the Electron preload (`window.vanceDesktopTools`) plus the
local approval — both exist only in the real desktop app and cannot be forged
via UA. See [desktop-agent-tools](desktop-agent-tools.md) §6.

The `request*()` helpers fire `window.location.href = 'vance-facelift://
<action>'`; no-op outside Facelift.

## 6. `/config.json` — runtime configuration of the brain

Statically delivered under the nginx root of `vance-face` as
`/config.json`. The pod entrypoint overwrites it at container start with
pod env values (no Vite `VITE_*` variable pattern — the image stays
deployment-agnostic).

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

`product === "vance"` is the identifier. Extensions are additive;
`schema` bumps only on breaking changes.

**Consumers:**

- `vance-face` itself (`src/platform/runtimeConfig.ts`) — shows
  `title` + `backlink` under the "vance" wordmark on the login
  page + in the EditorTopbar.
- Wrapper `verifyVanceUrl(url)` in `facelift-bridge/src/accounts/
  verifyVanceUrl.ts` — before `addAccount()` + on faceUrl edit it fetches
  `<url>/config.json` and checks `product === "vance"`. Prevents
  typos like `https://google.de` from being stored. **Does not exclude
  deliberate fraud** (any server can deliver a matching
  file) — that is accepted.
  **Transport is platform-dependent:** on native iOS/Android the
  GET runs via `CapacitorHttp` (URLSession, no CORS preflight). In the
  Electron desktop shell CapacitorHttp would fall back to browser `fetch`
  — a CORS preflight that a Vance deployment does not answer on
  `/config.json` (native by design, no CORS).
  Therefore the desktop shell routes the verify GET through the
  Electron main process (`window.faceliftDesktop.httpGet`, Node `fetch`,
  no CORS) — the same no-CORS behavior as the native path. The
  IPC wiring lives in `facelift-desktop/src/ipc.ts`
  (`facelift:httpGet`) + `preload.ts`; the contract (`HttpGetOptions`/
  `HttpGetResult`, structurally compatible with Capacitor's `HttpResponse`)
  in `facelift-account-webview/src/definitions.ts`.

The Vite dev server proxy of `vance-face` on `/brain/*` is hard-coded to
`http://localhost:9990` (no build-time env var). In
production face is served same-origin by the brain; if the two
are ever separated, the brain URL moves into `/config.json`
(schema extension, loader refactor — phase 2).

## 7. PIN + biometric lock

Lock before every wrapper boot, but **optional**. Vue routes with
`meta.skipLockGuard !== true` are blocked by the router `beforeEach`
as long as the gate is not open.

The PIN is deliberately **not** mandatory. An app that demands a self-
invented credential before it has shown anything is
a wall — and app review stands in front of it with no way out. Whoever
declines the setup gets through; the decision is remembered until under
Accounts → Security a PIN is set. What the lock protects is
a device that someone else could pick up — this
trade-off belongs to the owner.

The router does not know the rule itself: `evaluateLockGate()` in the
store answers `'unlocked' | 'needs-unlock' | 'needs-setup'`, the
guard only maps onto routes. "Declined counts as open" is
lock policy, not routing.

**Persistence (`facelift-bridge/src/lock/lockStore.ts`):**

- `vance.lock.pinSalt` (16-byte random hex, new on PIN set)
- `vance.lock.pinHash` (SHA-256 over `salt:pin`, hex)
- `vance.lock.pinDeclined` (`"true"` as soon as "Not now" was tapped;
  `setPin()` deletes the key again)
- `vance.lock.biometricEnabled` (`"true"` / `"false"`)

All in `@capacitor/preferences` = iOS `UserDefaults`. **Wiped on
app uninstall** (unlike keychain — deliberately, so that a
reinstall lands on the setup page and not in a PIN
lock loop without a reset button).

The unlock flag (`isUnlocked()`) is **in-memory**. App background →
foreground stays unlocked; a hard kill from the multitasker re-locks
on the next cold start.

**Setup flow:**

- `/lock/setup` → enter PIN (4–6 digits) → confirm → save.
- "Not now" only as long as **no** PIN is configured. Via
  `/manage` → "Change PIN" one exists, and skipping would read
  there as "remove" — which this screen does not do.
- On re-setup via `/manage` → "Change PIN" v1: no old-PIN check
  (the app is unlocked, that is the implicit authority). v2 adds
  the verification.
- Without a PIN the manage entry is called "Set PIN" instead of "Change PIN",
  and the Face ID toggle is hidden: the unlock screen otherwise
  has no credential to fall back on.

**Unlock flow:**

- `/lock/unlock` → PIN pad. On correct PIN:
  `markUnlockedByBiometric()` or `verifyPin()` set
  `unlockedInMemory = true`, the router jumps to the `next` query or `/`.
- If `isBiometricEnabled()`: `onMounted` immediately triggers
  `tryBiometricUnlock()` → on success through without PIN.

**Biometric API:** a thin wrapper around the plugin methods
`isBiometricAvailable()` + `authenticateBiometric({reason})`.
Native implementation via `LAContext.evaluatePolicy(.deviceOwner-
AuthenticationWithBiometrics, …)`. **No** external
`capacitor-native-biometric` pod.

**Info.plist:** `NSFaceIDUsageDescription` is set; otherwise iOS crashes
on the first Face ID attempt.

## 9. "Open in Vancetope App" banner

`vance-face`'s `IndexApp.vue` renders on login a narrow
strip at the top:

```
📱 Vancetope has a native iOS app — Open ›
```

Visible **only** if:

- `navigator.userAgent` matches `/iPhone|iPad|iPod/`
- `!isFacelift()` — so not already in the wrapper

Tap → `window.location.href = 'vance-facelift://'`. iOS starts the
Facelift app if installed (the URL scheme is registered);
otherwise visually nothing happens (the App Store link comes in phase 2,
as soon as Vancetope is in the store).

## 10. Asset pipeline

Source SVGs under `facelift-bridge/assets/icon-source.svg` +
`splash-source.svg` with the mathematical italic v (U+1D463, STIX
Two Math) as the brand mark. Pipeline:

1. `pnpm assets:regenerate-png` — `qlmanage`-based SVG→PNG
   conversion (macOS-only, no dev dep needed)
2. `pnpm assets:generate` — `@capacitor/assets` fan-out to all
   iOS sizes (icon set, splash for light/dark)

Both steps run automatically in `pnpm cap:add:ios` (= `scripts/
cap-add-ios.sh`).

## 11. Build + deploy paths

| What | Command | Result |
|---|---|---|
| Build the wrapper bundle | `mvn install facelift` | DTOs (vance-api) are not needed here; only `@vance/facelift-account-webview` + `@vance/facelift-bridge` |
| Set up the iOS project | `pnpm cap:add:ios` (in `facelift-bridge`) | `ios/` folder with CocoaPods, entitlements, share extension target |
| Native build | Xcode `⌘B` | App + extension are built together |
| Simulator | Xcode `⌘R` | App runs. The share extension needs set-up app groups (paid dev program). |
| Device | see `planning/vance-facelift-device-deploy.md` | Personal team: 7-day signing, no share extension. Paid team: full. |

`vance-face` and `vance-brain` have **no** Facelift-specific
build path. The website is deployed as usual (`mvn install`,
Docker image); the wrapper loads it at runtime per account.

## 12. What Facelift does NOT do (v1)

These points are **deliberately** not implemented. If a proposal
in this direction comes: first discuss a spec change, do not build
ad hoc.

- **No browser mode.** The WebView is restricted to the brain origin of the
  respective account URL; navigations are not filtered further
  (the Vancetope brain is the trusted source).
  A hard origin lock + external link to Safari is phase 2 (cf.
  planning, if needed).
- **No push notifications.** APNs setup + server dispatcher are
  phase 4 (noted in planning/vance-facelift-share-extension.md).
- **No universal links.** `vance-facelift://` suffices for in-app
  + cross-app triggers. Universal links (`https://vance.example.com/...`
  opens the app) come when the brain delivers the Apple site association.
- **No iCloud sync of the account list.** App uninstall =
  account list gone. Re-entry accepted.
- **No voice / STT, no camera plugin in the wrapper.** The existing
  browser file inputs in `vance-face` (documents upload, chat
  attach) open the iOS system picker — which offers photo library +
  take photo + Files app anyway. Capacitor plugins only come
  in if a use case needs more control.
- **No Android counterpart.** Facelift v1 is iOS-only. An Android build
  is a later workflow (Capacitor supports it, but the
  account WebView needs a WebKit-Android counterpart + the app-
  groups logic has to be rewritten).

## 13. Reference

- `specification/vance-facelift.md` — architecture decisions (MPA vs.
  SPA shell, wrapper vs. native, bridge model)
- `planning/vance-facelift-share-extension.md` — status + steps for
  the share extension after dev program activation
- `planning/vance-facelift-device-deploy.md` — personal team
  (free, 7-day) vs. paid dev program ($99/year) for deployment
  onto one's own iPhone/iPad
- `client_web/packages/facelift-bridge/README.md` — setup guide
  incl. Xcode click steps for app groups
- `client_web/packages/facelift-account-webview/ios/Sources/.../
  VanceAccountWebViewPlugin.swift` — the central Swift implementation
- `specification/web-ui.md` — web UI specification (what Facelift
  hosts); §3 editor inventory, §7 style guide
- `specification/user-interaction.md` — inbox model that the
  share extension fills

## 13. Live tabs per profile (stage 1: desktop, 2026-10-12)

Every profile has **several tabs** (1–10, default 1): each tab is a
**WebView of its own** with its own session binding, all tabs share the
profile partition (login, cookies, LocalStorage). Planning incl. the mobile
stage: `planning/desktop-profile-tabs.md` — model B ("live tabs"),
deliberately against URL tabs (state loss on switching = the frustration
that tabs are meant to prevent).

**Ownership:** the **shell** (Vue, `facelift-bridge` — one
code for desktop and mobile) owns the tab list in RAM: IDs, titles,
active; **not persistent** — app start = one tab. The **native host**
caches one WebView per `(accountId, tabId)` (Electron:
`account-view-manager.ts`, views map with composite key; iOS: plugin,
stage 2 — same DataStore isolation per account).

**Semantics:**

- `present({accountId, tabId?, url, bounds})` — show a tab (create or
  re-attach); `url` is loaded only on first creation. If `tabId` is missing:
  the active tab of the profile (the first present creates tab "1").
- Tab switch = only hides/shows — **no reload**, page state
  (inputs, scroll, WS) survives. The verification criterion of stage 1
  was exactly that (text in the chat composer → switch tab → back → text
  still there, without a new navigation entry).
- `closeTab` destroys the WebView; min 1 (× hides itself), max 10 (+
  hides itself) — shell rules, not native.
- Bounds/reload/navigateHome address the active tab (or all
  tabs of the active profile for setBounds).
- **Tab titles**: URL-derived (page type · project) — the native host
  pushes `tabUrl` on `did-navigate`; the shell cannot read the webview DOM.
  (Real document titles: a later stage.)

**Two-finger swipe = back/forward (2026-10-12):** Electron has NO
native two-finger history navigation — the Chromium content overscroll
(`OverscrollHistoryNavigation`) is REMOVED from the binary (verified against
Electron 44's framework: zero hits), the mac swiper lives in the
Chrome layer that Electron does not include, and the Electron PR that ports
it is unmerged. The trackpad swipe arrives at
default settings as **wheel events with deltaX** — the face
classifies them itself (`platform/swipeHistory.ts`, desktop-gated via
the bridge; in the browser the native swipe stays): horizontal-dominant +
250px threshold → `history.back()/forward()`. **Consumption protection:**
`preventDefault`ed events (canvas/scribble) invalidate the sequence,
horizontally scrollable ancestors (sheets) block the direction,
vertical-dominant is scrolling. The 3-finger window `swipe` event stays
as a second path (needs the trackpad setting "with two or three
fingers").

**Deliberate consequences:** memory = one renderer process per tab
(the cap of 10 is the deliberate price); a profile switch leaves the other
tabs loaded (otherwise B would be broken on switching); two tabs on the
same chat session = the `allowMultipleClients` case (browser parity).
iOS gets in stage 2 a LRU valve against memory pressure (the longest
inactive, non-active tab is unloaded, rehydration on switching).
