# Desktop Agent Tools — `client_file_*` / `client_exec_*` in der Desktop-App

Der Agent in der Facelift-Desktop-App (Vancetope, Electron) kann auf die
User-Maschine zugreifen wie ein CLI-Agent: Die deployte Web-UI registriert
unter ihrer Session die `client_file_*`- und `client_exec_*`-Familien (14
Tools, Foot-Parität), die Ausführung läuft im **Electron-Main-Process** mit
Permission-Gate — inklusive nativem Rückfrage-Dialog.

Spec: `specification/public/desktop-agent-tools.md`.
Planungshistorie: `planning/archive/desktop-agent-tools.md` (Stufe 1+2 umgesetzt).

## In Kürze

- **Zwei Gates:** Die Bridge `window.vanceDesktopTools` existiert nur in der
  echten Desktop-App (Preload injiziert sie pro Account-WebView); zusätzlich
  muss der User die Tools **pro Account freigegeben** haben — per Default aus.
- **Button in der Shell-Topbar** (neben Home): Hintergrundfarbe = Zustand
  (blau = an, grau = aus), Icon-Farbe = Aktivität (weiß = idle, **rot +
  pulsierend** während ein Invoke läuft). Schaltet die Freigabe des aktiven
  Accounts; wirksam ab der nächsten Session-Bindung.
- **Permission-Gate** mit foot-sandbox-Verhalten (deny→allow→ask, Glob auf
  Pfade, Regex auf Commands, Default-Deny-Floor, delete als eigene Domäne).
  `ASK` öffnet einen nativen Dialog (25 s Timeout → Deny).
- **Exec als Job-Modell:** `exec.run` startet und kehrt sofort mit einer
  `jobId` zurück (das Brain-Invocation-Timeout beträgt 30 s); `status` /
  `tail` / `kill` / `stat` adressieren den Job. App-Ende killt laufende Jobs.
- **Connection-Profile `desktop`:** Die WS verbindet sich mit
  `?profile=desktop` und liefert den `ClientContext` als
  `?clientContext=`-Query-Parameter (Browser-WS kann keine Custom-Header).
  Session-Bindung: Cross-Profile-Resume → 409.

## Dateien

| Paket | Datei | Aufgabe |
|---|---|---|
| `facelift-desktop` | `src/tools/types.ts` | IPC-Kanäle (`IPC` für Account-WebViews, `SHELL_IPC` für den Shell), `ToolsActivityEvent` |
| | `src/tools/accountConfig.ts` | `<userData>/tools/tools-config.json` — pro Account `toolsEnabled` + `workdir` (Default `~`) |
| | `src/tools/permissionPolicy.ts` | Policy laden/bewerten/persistieren; Schema wie foot, Ablage pro Account: `<userData>/tools/<accountId>/permissions.yaml` |
| | `src/tools/permissionGate.ts` | Verdict ALLOW/DENY/ASK; nativer Dialog, 25 s Timeout → DENY, Mutex (eine Rückfrage) |
| | `src/tools/fileOps.ts` | 9 File-Ops (read/write/edit/list/grep/find/count/head_tail/delete), Foot-Parität inkl. `contentHash`-If-Match, `FileWalkDefaults` |
| | `src/tools/execOps.ts` | `ExecJobs` pro Account: run/status/tail/kill/stat, Deadline-Watchdog, 32-Job-Prune, `killAll` beim Quit |
| | `src/tools/desktopTools.ts` | Service: Op-Dispatch, 3-Domain-Gate, Account-Zuordnung über `webContents.id`, In-Flight-Zähler + Activity-Push an den Shell |
| | `src/preload-tools.ts` | Account-WebView-Bridge (sandboxed, self-contained) |
| | `src/preload.ts` | Shell-Bridge: `toolsEnabledGet/Set`, `onToolsActivity` |
| `facelift-bridge` | `src/views/ShellView.vue` | Der doppelfunktionale Button (Zustand + Aktivität) |
| | `src/views/EditAccountView.vue` | Workdir-Konfiguration pro Account (Anzeige + nativer Verzeichnis-Dialog) |
| `@vance/shared` | `facelift/desktopTools.ts` | Typisierter `DesktopToolsBridge`-Contract für die Web-UI |
| `vance-face` | `src/platform/desktopAgentTools.ts` | `DesktopAgentToolService`: Registrierung der 14 Tool-Specs am Bind (`allowedProfiles: ["desktop"]`) |
| `vance-api` | `ws/Profiles.java` | `Profiles.DESKTOP = "desktop"` |
| `vance-brain` | `ws/VanceHandshakeInterceptor.java` | Query-Fallback für `clientContext` |
| Recipes | `coding.yaml`, `benjy-coding.yaml`, `benjy-do-coding.yaml` | `profiles.desktop`-Block (CLIENT-WorkTarget + Prompt-Append) |

## Bedienung

1. Button in der Shell-Topbar anklicken → Freigabe für den aktiven Account.
2. Session binden (neue Chat-Session oder Rebind) — erst ab jetzt registriert
   die Web-UI die Familien; ein Toggle wirkt immer erst ab dem nächsten Bind.
3. **Workdir** (Desktop, Account-Verwaltung → Edit Account): das Verzeichnis, gegen das
   relative Pfade und die Session-Umgebung (`cwd`) auflösen. Default `~`. Änderungen
   greifen mit dem nächsten Agent-Request.
4. **Sandbox-Policy** (gleiche Sektion): Regeln anzeigen/widerrufen (jedes „Allow always"
   ist hier rückholbar), Regeln hinzufügen (Pfad-Globs, Command-Regex), Reset auf die
   leere Policy. Dazu **„Restrict to workdir"**: Pfade außerhalb des Workdir werden
   abgelehnt statt erfragt — explizite Regeln gewinnen trotzdem.
5. **Sandbox-Master-Schalter** (Fuße der Policy-Sektion): „Disable sandbox…"
   → Zwei-Klick-Bestätigung (5 s Auto-Entschärfung). Aus = alles läuft ungefragt
   (inkl. Deny-Floor), rotes Warnbanner bleibt, `clientContext.sandboxEnabled`
   wird ehrlich `false`.
6. Agent nutzen: „Liste die Dateien in meinem Home-Verzeichnis" — beim ersten
   Zugriff außerhalb vorhandener Regeln erscheint der native Dialog
   (Allow once / Allow always / Deny once / Deny always; Timeout 25 s → Deny).
   „Allow always" schreibt die exakte Regel in die per-Account-Policy-Datei.

## Tests & Verification

- Unit: `src/tools/permissionPolicy.test.ts` (15), `src/tools/execOps.test.ts`
  (8) — `pnpm --filter @vance/facelift-desktop test`.
- Brain: `VanceHandshakeInterceptorTest` (Query-Param-Fallback).
- Live-Verifikation (2026-10-09, CDP auf `--remote-debugging-port=9222`):
  Button sichtbar + blau; Activity-Icon rot/pulsierend während eines
  `file.grep`; Dialog-Timeout → DENY bei ungefragtem `exec.run`;
  End-to-End `file.list`/`file.grep` mit echten Ergebnissen.

## Fallstricke (aus dem Bau gelernt)

- **Sandboxed Preloads dürfen nur `electron` requirieren.** Ein Import aus
  einem Geschwister-Modul crasht den Preload still — die Bridge fehlt dann
  komplett, und die Symptome liegen woanders (u.a. greift der mobile
  App-Lock, weil `isDesktop()` false wird). Deshalb: IPC-Kanal-Literale
  stehen inline in beiden Preloads (`preload.ts`, `preload-tools.ts`), die
  kanonischen Konstanten in `tools/types.ts` sind nur für den Main-Process.
- **Dev-Run und gepacktes App teilen sich `userData`** — beide gleichzeitig
  gestartet, verliert die zweite Instanz die Storage („no account yet").
  Seit diesem Fund: `requestSingleInstanceLock()` in `main.ts` — ein zweiter
  Start fokussiert die laufende Instanz statt ein kaputtes Profil zu lesen.
- Der **erste Wurf des Toggles saß in der Web-UI-Topbar** (Chat/Cortex) und
  verschwand je nach Route und Session-Bind aus dem Blickfeld. Er gehört in
  die Shell: Ownership folgt Enforcement (die Freigabe schaltet eine
  Main-Process-Capability). Die Account-WebView-Bridge ist deshalb
  bewusst **read-only** (`toolsEnabled.get()`), der Schreibpfad liegt im
  Shell-Preload.

- **Zwei Provider auf einer Verbindung:** Der erste Live-Turn zeigte „keine client_*-Tools“, obwohl die Registrierung im Brain-Log ankam — die Web-UI registriert ihre UI-State-Tools (`location_get`, `source: "chat"`) 16 ms nach unseren 14 Agent-Tools über denselben Socket, und der Server ersetzte die Liste komplett (Einzelsender-Annahme). Fix: `ClientToolRegistry.register` ersetzt pro `source`-Gruppe; unsere Specs tragen `source: "desktop"`. Siehe `websocket-protokoll.md` §Client-Tool-Register.

- **Fremd-Antwort-Rennen am Invoke:** Nach dem Registry-Fix lief der nächste Live-Turn
auf „Unknown client tool“ — jeder Client-Tool-Service der Face (chat/cortex/inbox/Desktop)
antwortete **jeden** `client-tool-invoke`, auch fremde, sofort mit Fehler. Auf einer
Connection mit mehreren Providern gewinnt der synchrone Fehler immer gegen den
IPC-Rundflug des Desktop-Service (das Brain nimmt die erste Antwort). Fix: Services
antworten nur ihre eigenen Tools. Dritte Instanz derselben Klasse: Einzelsender-Annahmen
fallen erst mit dem ersten Multi-Provider-Client — die Desktop-App ist der erste.

- **Default-Import-Falle unter Vitest-ESM:** `import yaml from 'js-yaml'` ist im
Vitest-Kontext `undefined` — der Import-Crash wurde im Corrupt-File-Test still vom
`catch` geschluckt, und `yaml.dump` war ungetestet (in der App lief es, weil der
Main-Prozess CJS lädt). Named Imports (`import { load, dump }`) sind in beiden
Welten korrekt — bei der nächsten CJS/ESM-Dual-Use-Bibliothek direkt so schreiben.

## Bekannte v1-Lücken

- Kein `EXEC_FINISHED`-Push zum Brain — der Agent pollt `exec.status`.
- Der Ask-Dialog zeigt die Account-ID, nicht den Display-Namen.
