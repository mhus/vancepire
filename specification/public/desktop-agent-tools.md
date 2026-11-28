# Desktop Agent Tools

> **Status: Implementiert (Stufe 1+2, 2026-10-09).** `client_file_*` und
> `client_exec_*` in der Facelift-Desktop-App (Electron, „Vancetope") — der
> Agent arbeitet auf der User-Maschine wie am Foot-CLI, mit Permission-Gate.
> Planungshistorie und verworfene Alternativen:
> `planning/archive/desktop-agent-tools.md`. Feature-Beschreibung (Dateien, Tests,
> Bedienung): `readme/desktop-agent-tools.md`.

## 1. Zweck und Abgrenzung

Die Desktop-App lädt dieselbe deployte Web-UI wie der Browser, hat aber als
natives Programm Zugriff auf die Maschine. Die Web-UI erkennt die
Electron-Bridge, registriert die File-/Exec-Familien unter ihrer Session —
die **Ausführung mitsamt Permission-Gate läuft im Electron-Main-Process**.

- **Keine OS-Sicherheitsgrenze** — dieselbe Abgrenzung wie
  [foot-sandbox](foot-sandbox.md) §1: Der Gate fängt Versehen ab und erzwingt
  User-in-the-Loop-Bestätigung; er ist kein seatbelt.
- **Kein Mobile-Feature** — iPad/iPhone/Android bekommen die Bridge nicht,
  `window.vanceDesktopTools` existiert dort nicht.
- **Kein zweites Sandbox-Modell** — Verhalten und Policy-Schema sind 1:1
  foot-sandbox; neu sind **Ort** (Electron-Main), **Ablage** (pro Account,
  §5) und **Transport** (Bridge/IPC).

## 2. Architektur

```
vance-face (deployte Web-UI, pro Account-WebView)
  DesktopAgentToolService
    • registriert client_file_* / client_exec_* Specs nur wenn
      'vanceDesktopTools' in window (Capability-Gate)
      UND lokal freigegeben (Freigabe-Gate, §6)
    • Handler = dünner Forwarder auf die Bridge
        │ contextBridge (preload-tools.ts, pro Account-WebView, sandboxed)
        ▼  window.vanceDesktopTools.invoke(op, params)
  ┌────────────────────────────────────────────────────────────┐
  │ Electron Main Process          — vertrauenswürdige Grenze   │
  │  • DesktopToolsService: Ops (fs/child_process), Job-Modell │
  │  • PermissionPolicy + PermissionGate: ALLOW/DENY/ASK,      │
  │    per-Account permissions.yaml                            │
  │  • ASK → nativer Dialog (25 s Timeout → DENY)              │
  │  • Workdir pro Account (CWD für relative Pfade)            │
  └────────────────────────────────────────────────────────────┘
```

| Schicht | Ort | Verantwortung |
|---|---|---|
| Tool-Spezifikation + LLM-Sichtbarkeit | `vance-face` (`platform/desktopAgentTools.ts`) | `ToolSpec`s mit **Parität zu foot**; Registrierung über das bestehende `client-tool-register` |
| Bridge | `facelift-desktop` `preload-tools.ts` | Düner, unveränderlicher Contract: `invoke(op, params)` → IPC. Keine Policy-Logik im Renderer |
| Execution | `facelift-desktop` `src/tools/` | Op-Implementierung, Exec-Job-Modell |
| Gate | `facelift-desktop` `src/tools/` | Verdict + Ask-Dialog + Policy-Persistenz — **ausschließlich hier** |

**Der Renderer entscheidet nie.** Die Account-WebView lädt Remote-Content;
alles dort Laufende gilt als potenziell kompromittierbar. Der Renderer kann
nur *fordern* (`invoke`), das Verdict fällt der Main. Der Ask-Dialog ist ein
nativer `dialog.showMessageBox` — kein HTML-Overlay. Die Policy ist im
Renderer nicht einmal lesbar.

## 3. Connection-Profile `desktop`

Die Desktop-App ist ein dritter Client-Typ: Web-UI-Oberfläche, lokale
Capabilities. Kanonische Konstante `Profiles.DESKTOP = "desktop"` in
`vance-api` (`de.mhus.vance.api.ws.Profiles`). Wire-Default bleibt `web`.

- Die Web-UI setzt `?profile=desktop` **nur, wenn die Bridge existiert** —
  ein Browser-Tab bleibt `web`, selbst mit gefälschtem UA
  (`isFaceliftDesktop()` ist UI-Kosmetik, keine Capability;
  [vance-facelift](vance-facelift.md) §5).
- **Session-Bindung gilt ungeändert** ([client-protokoll-erweiterbarkeit
  §2.1a](client-protokoll-erweiterbarkeit.md)): Desktop-Sessions tragen
  `profile=desktop` fest; Cross-Profile-Resume → `409 Profile Mismatch`.
  Gewollt — Recipes lösen Tool-Sets und Prompt-Appendixe pro Profile auf.
- Recipes, die lokale Tools armen wollen, tragen einen
  `profiles.desktop`-Block ([recipes](recipes.md) §6a); `profiles.default`
  gilt weiter als Catch-all.

## 4. Bridge-Contract

Der Preload (`facelift-desktop/src/preload-tools.ts`) wird **pro
Account-WebView** injiziert und exponiert über `contextBridge`:

```ts
interface VanceDesktopTools {
  version: string;
  getContext(): { os: string; arch: string; shell: string;
                  cwd: string; sandboxEnabled: boolean; timezone: string };
  invoke(op: string, params: Record<string, unknown>): Promise<
    | { ok: true; result: Record<string, unknown> }
    | { ok: false; error: string; denyReason?: string }>;
  /** Read-only view der per-Account-Freigabe (§6) — gelesen am Bind. */
  toolsEnabled: { get(): Promise<boolean> };
}
```

- Die Registrierung reitet auf `client-tool-register` mit `source: "desktop"` — die Account-WebView registriert ihre Agent-Tools und die Web-UI ihre UI-State-Tools (`source: "chat"`) über denselben Socket; serverseitig ersetzt eine Registrierung nur die deklarierten `source`-Gruppen ([websocket-protokoll](websocket-protokoll.md) §Client-Tool-Register).
- **Tool Packs:** die Bridge erweitert den Namensraum um `pack_invoke`
  mit `{pack, tool, args}` (geschlossene op-Grammatik — Pack-Namen werden
  nie Teil der op-Syntax) und `packs.list()` → `{tools, errors}` — die
  materialisierten Pack-Tools **plus die gescheiterten Packs mit Fehler**
  (ein fehlgeschlagener Server muss sichtbar sein, nicht still absent;
  §12).
- **IPC** `desktop-tools:invoke` (Kanal `desktop-tools:tools-enabled:get`
  für die Freigabe); Handler im Main lösen die Account-WebView über deren
  `webContents.id` auf — die WebView-Instanz ist die Isolationsgrenze (§8).
- `op` ist ein geschlossener Namensraum; unbekannte Ops → Fehler, kein
  Fallthrough. Der Contract ist dünn: neue Tool-Parameter fließen als
  `params` durch, ohne dass der Bridge-Code sich ändert.
- **Sandboxed Preloads sind self-contained:** sie dürfen nur `electron`
  requirieren; IPC-Kanal-Literale stehen inline im Preload, nicht in einem
  geteilten Modul (Crash-Gefahr, siehe readme).

### 4.1 Ops und Foot-Parität

| Op | Tool-Name (Wire) |
|---|---|
| `file.read` / `file.write` / `file.edit` / `file.list` / `file.grep` / `file.find` / `file.count` / `file.head_tail` | `client_file_*` |
| `file.delete` | `client_file_delete` (eigene Gate-Domäne, foot-sandbox §3.1) |
| `exec.run` / `exec.status` / `exec.tail` / `exec.kill` / `exec.stat` | `client_exec_*` (Job-Modell) |

**Parität ist der Contract:** Name, `paramsSchema`, Antwortform und
Fehlerbild (inkl. `denyReason`) entsprechen dem Foot-CLI; Abweichungen sind
ein Spec-Bug. `ToolSpec.allowedProfiles` ist `["desktop"]`. Der Brain
dispatcht über die generischen `file_*`/`exec_*`-Wrapper
([work-target](work-target.md)) auf die `client_*`-Namen — ob dahinter eine
Foot oder die Desktop-App steht, ist dem Dispatcher egal.

### 4.2 Exec-Job-Modell

Brain-seitig blockiert `client-tool-invoke` maximal 30 s. Deshalb gilt
dieselbe Form wie in der Foot: `exec.run` startet den Prozess und kehrt
sofort mit einer `jobId` zurück; `status`/`tail`/`kill`/`stat` adressieren
den Job. Jobs leben pro Account im Main-Process; App-Ende killt laufende
Jobs (`will-quit` → `killAll` — keine Shell-Orphans).

## 5. Sandbox & Permissions

**Verhaltens-Spec: [foot-sandbox](foot-sandbox.md), vollständig.** Matching
(Glob für Pfade, Regex für Commands), Pfad-Kanonisierung mit Symlink- und
`..`-Auflösung, Default-Deny-Floor (`~/.ssh|aws|gnupg|vancetope`), delete
als eigene Domäne, exakte „always"-Regeln — identisch. Deltas:

| Aspekt | Foot-CLI | Desktop-App |
|---|---|---|
| Policy-Datei | `~/.vancetope/permissions.yaml` (eine pro Maschine) | **pro Account**: `<userData>/tools/<accountId>/permissions.yaml` — Schema identisch, Ablage nicht geteilt |
| CWD für relative Pfade/Globs | `--workdir` | Workdir des Accounts (§9) |
| `ASK`-Oberfläche | REPL-Menü, 25 s | nativer Electron-Dialog, 25 s, Timeout → `DENY`; nicht darstellbar → sofort `DENY`; eine Rückfrage gleichzeitig (Mutex) |
| „always" | schreibt Regel + Reload | identisch — in die per-Account-Datei des fragenden Accounts |
| Regel-Verwaltung | Datei von Hand | **in der Account-Verwaltung** (Shell): Regelliste mit Widerruf pro Regel, Regel hinzufügen (Glob/Regex), Reset auf die leere Policy (§5.1) |
| Abschalten | `--no-sandbox` | UI-Schalter in der Account-Verwaltung (§5.1), Zwei-Klick-Bestätigung + Warnbanner; `sandbox: false` weiterhin direkt im Config-File möglich |

### 5.1 Regel-Verwaltung im Shell (implementiert)

Die Account-Verwaltung (Edit-Account-Ansicht, Desktop-gated) zeigt die Policy
des Accounts strukturiert (paths/commands/delete × allow/deny), erlaubt das
**Widerrufen einzelner Regeln** (inkl. „Allow always") über `desktop-shell:policy:*`
und das **Zurücksetzen** auf die leere Policy (alles fragt wieder). Der
Default-Deny-Floor ist nur lesbar sichtbar, nicht entfernbbar. Kanäle sind
Shell-only — die Account-WebView erreicht die Policy-Verwaltung nie.

**Master-Schalter:** „Disable sandbox" pro Account in derselben Sektion —
erster Klick armiert (auto-Entschärfung nach 5 s), zweiter bestätigt; aus =
das Gate lässt alles ohne Rückfrage zu, **inklusive des Deny-Floors**
(foot-sandbox §2). Während der Abschaltung bleibt ein rotes Warnbanner
sichtbar; der Client-Context meldet `sandboxEnabled: false`, damit der
Environment-Block des Agenten ehrlich bleibt.

**Confinement** (`confineToWorkdir`, Default aus): Pfade außerhalb des
Account-Workdir werden auf **DENY** gestellt statt ASK — das Workdir wird zur
sichtbaren Grenze des Agenten. Explizite Regeln gewinnen auch außerhalb
(deny bleibt deny, ein explizites Allow greift), Commands sind nicht
confinement-fähig (ihre Regeln sind ohnehin separat), die delete-Domäne
folgt dem Confinement. Der Check ist ein kanonischer Präfixvergleich
(realpath-Form des Workdir) in der Policy-Auswertung; ein Schalter in der
Account-Verwaltung (`desktop-shell:confine:*`).

**Warum per-Account statt der zentralen Foot-Datei:** Ein Facelift-Account
kann ein anderes Vertrauensniveau haben als der nächste (fremder Mandant vs.
der eigene), und relative Globs (`./**`) lösen gegen das per-Account-Workdir
— in einer geteilten Datei würden dieselben Regeln pro Account etwas anderes
bedeuten. Die Foot-Datei bleibt unberührt.

Der Ask-Dialog nennt Werkzeug, Subjekt (Pfad/Command) und Account — der
User sieht, *wessen* Session fragt (v1 zeigt die Account-ID als Label).

## 6. Freigabe + Shell-Button

Die Funktion ist **per Default aus** (fail-safe), pro Account freigegeben.
Zwei Gates, beide müssen grün sein, sonst werden die Familien nicht
registriert:

1. **Capability-Gate** — `'vanceDesktopTools' in window`.
2. **Freigabe-Gate** — lokal in der Desktop-App, pro Account.

**Ablage: Client, nicht Brain-Setting.** Die Capability existiert
ausschließlich auf dieser Maschine — der Server könnte ein Setting nicht
durchsetzen, er sähe nur, was der Client registriert. Die Freigabe ist
dieselbe Kategorie wie Sandbox-Policy und Workdir: eine **Eigenschaft des
Clients pro Account** (ein Facelift-Account = ein Brain-Login, also dieselbe
Granularität wie ein per-User-Setting, nur lokal entschieden und lokal
durchsetzbar; sie reist nicht auf andere Maschinen). Ablage:
`<userData>/tools/tools-config.json`, keyed by `accountId`, Felder
`toolsEnabled` (Default `false`) und `workdir`.

Gelesen wird die Freigabe beim **Session-Bind/WS-Open** (dem Moment, in dem
`client-tool-register` geht) — ein Toggle wirkt ab der nächsten Bindung. Die
Freigabe schaltet nur die Registrierung frei; was der Agent im Einzelfall
darf, entscheidet weiterhin allein das Gate (§5).

### 6.1 Button im Shell-Renderer (doppelfunktional)

Der Schalter sitzt in der **Shell-Topbar** (facelift-bridge, neben Home),
nicht in der gehosteten Web-UI. Begründung: **Ownership folgt Enforcement**
— die Freigabe schaltet eine Main-Process-Capability, ihr Schalter gehört in
die Client-UI; konstante Sichtbarkeit auf jeder Route; Mobile rendert ihn nie
(`isDesktop()`-Gated).

- **Hintergrundfarbe = Zustand:** blau = an, grau = aus. Klick toggelt die
  Freigabe des **aktiven Accounts** — Schreibpfad **nur** über die
  Shell-Preload-API (`faceliftDesktop.toolsEnabledGet/Set({accountId})` auf
  den `desktop-shell:*`-Kanälen). Die Account-WebView-Bridge ist
  **read-only** (`toolsEnabled.get()`): Remote-Content kann die Freigabe
  honorieren, nie umlegen.
- **Icon-Farbe = Aktivität:** Der Main zählt In-Flight-Invokes pro Account
  und pusht 0↔n-Übergänge als `desktop-shell:activity`-Event
  (`{accountId, active}`) an den Shell. Idle: weiß (an) bzw. grau (aus);
  aktiv: **rot + pulsierend**, Tooltip „Agent is working on your machine…".
- **Kein Kill-Switch in v1** — ein laufender Turn endet normal; Stoppen über
  die bestehende Stop-/Force-Stop-Surface (session-lifecycle).

**Web-UI-Folge:** Die Web-UI (`vance-face`) hat **keinen** Schalter und
keine Aktivitätsanzeige. Der `DesktopAgentToolService` bleibt — er fragt die
Freigabe über die Bridge ab und entscheidet die Registrierung am Bind.

## 7. Client-Context über Query-Parameter

Browser-WS kann keine Custom-Header; die Desktop-App liefert den
`ClientContext` (os/arch/shell/cwd/sandboxEnabled/timezone, Werte aus
`getContext()`) als **Query-Parameter `clientContext`** an der WS-URL:
`?profile=desktop&clientContext=<urlencoded JSON>`. Server parst ihn
generisch wie den Foot-Header (`handshake-final`; fehlt/kaputt → ignoriert,
bricht nie). Spoofbar und harmlos: Der Context trägt keine Autorität — wer
`windows` fälscht, sabotiert nur sich selbst. Der Header bleibt parallel
bestehen (foot ändert nichts); Details
[websocket-protokoll](websocket-protokoll.md) §Handshake.

## 8. Isolation (Multi-Account)

1. **Bridge-Instanz pro Account-WebView** — der Main kennt die Herkunft
   jeder `invoke`; Account A kann nie im Namen von B auslösen.
2. **Client-Config pro Account** — Policy inkl. `sandbox`-Flag und Freigabe
   je Account; ein Account kann die Tools abschalten, ohne andere zu
   berühren.
3. **Workdir pro Account** als CWD — relative Pfade/Globs eines Accounts
   lösen nie im Baum eines anderen auf.
4. **Der Ask-Dialog nennt den Account** — die Freigabe gehört dem fragenden
   Account, nicht „der App".

Keine Prozess-Ebenen-Isolation in v1: Alle Ops laufen im Main-Process unter
der User-Identität, identisch zur Foot. Die Grenze ist die Policy.

**Storage-Semantik der Face in der App:** Der Account-WebView ist der
„Tab" — er stirbt mit der App, die persistente Partition (localStorage)
überlebt. Was im Browser in `sessionStorage` liegt (pro Tab), verliert
in der App jeden App-Neustart, während localStorage weiterlebt — die
umgekehrte Asymmetrie zum Browser-Tab, der tagelang lebt bzw. samt
sessionStorage wiederhergestellt wird. Die Face wählt den Träger daher
nach Bridge-Präsenz (`getDesktopTools()`): das
Projekt-Gedächtnis (`lastProject`) liegt in der App in localStorage
(ein WebView pro Account = genau ein „Tab"; Restart-Verlust wäre das
Einzige, was die App vergisst). Bewusst NICHT umgezogen: age-Schlüssel
(`ageKeyStore` — sterben mit dem WebView, das ist das
Sicherheitsdesign) und rein kosmetische Zustände (Panel-Tab,
View/Edit-Reset beim Restart ist safe-by-default).

## 9. Workdir

Ein Workdir pro Account, persistiert in der Desktop-Config, Default `~`
(bewusst breit — das Gate fängt ab). Relative Pfad-Parameter und relative
Policy-Globs lösen dagegen auf. **Kein per-Projekt-Workdir in v1** — ein
Account, ein Workdir, wie foot eine JVM, ein Workdir.

**Konfiguration in der Account-Verwaltung** (Shell, Edit-Account-Ansicht):
Anzeige des aktuellen Workdir + nativer Verzeichnis-Dialog („Choose…",
`workdirPick`/`workdirSet` über die Shell-Preload-Bridge auf
`desktop-shell:workdir:*`) + Confinement-Schalter (§5.1). Der Main validiert (nicht-leerer absoluter Pfad);
Änderungen greifen mit dem **nächsten Invoke** (die Config wird pro
Operation gelesen), der `clientContext.cwd` mit dem **nächsten Bind**. Die
Account-WebView erreicht die Konfiguration nie — gleiche Trust-Grenze wie
bei der Freigabe (§6).

## 10. Bedrohungsmodell (Kurzfassung)

| Risiko | Gegenmittel |
|---|---|
| Kompromittiertes Face-Deployment (Hauptbedrohung) | Default-off-Freigabe, Capability-Gate, Main-Gate, Default-Deny-Floor, ASK mit Account-Kontext |
| XSS im Renderer | Renderer fördert nur, entscheidet nie (§2); Dialog nativ |
| Clipboard-Lesen durch Remote-Content (`clipboard-read` wird der WebView ohne Prompt gewährt — SheetView-Paste braucht es; Copy-Buttons brauchen `clipboard-sanitized-write`) | bewusster Tradeoff: ein kompromittiertes Face-Deployment könnte die Zwischenablage lesen; ein OS-Prompt existiert in Electron dafür nicht. Abgrenzung: der Grant gilt genau den zwei Clipboard-Permissions, alles andere bleibt deny-by-default |
| UA-/Profile-/Context-Spoofing | Ohne Bridge kein Tool, ohne Gate kein Exec; falscher Context sabotiert den Spoofenden |
| Zu weite Policy (`allow: ["~/**"]`) | User-Entscheidung wie bei foot; Default-Deny-Floor |
| Version-Skew Face ↔ App | Contract = Op-Namen + Params; Paritätspflicht (§4.1) |
| App-Ende mitten im exec-Job | `will-quit` killt Jobs (§4.2) |

## 11. Bewusste v1-Lücken

- **Kein `EXEC_FINISHED`-Push** — es gibt keinen Client→Brain-Push-Kanal für
  Job-Enden; der Agent pollt `exec.status` (Beendigung eines laufenden Turns
  ist damit möglich, nur nicht event-getrieben).
- **Ask-Dialog zeigt die Account-ID** als Label, nicht den Display-Namen.

## 12. Tool Packs (MCP-Durchreichung)

> Implementiert: Stufe 1 (stdio), 2026-10-09. Planungshistorie:
> `planning/archive/desktop-tool-packs.md` — dort auch die Ausbaustufen
> (HTTP-Transport, REST-Packs, Verwaltungs-UI, Foot-Migration auf die
> gemeinsame Datei).

Die Desktop-App ist ein **zweiter Pack-Host** neben der Foot: Sie startet
MCP-Server lokal und reicht deren Tools als Client-Tools durch — dieselbe
Maschinenrolle wie die Foot (foot-tool-packs.md), dieselben
Nutzerverträge, anderes Format (eine `mcp.json` statt Pack-Einzel-Dateien)
und andere Runtime (TypeScript-Client `@modelcontextprotocol/sdk`).

**Konfiguration — eine Datei, alle Clients (gestuft):**

| Ebene | Datei | Vertrauen |
|---|---|---|
| global | `~/.vancetope/mcp.json` | Nutzer-eigene Datei — fragt nie |
| projekt | `<workdir>/.vancetope/mcp.json` | kommt mit dem Workdir (Repo!) — **Trust-Dialog**: once / always for this workdir / no; 25 s Timeout = Ablehnung; „always" matcht Name+Command und landet in `<userData>/tools/<accountId>/trusted-packs.yaml` (nie im Workdir) |

Format: `mcpServers`-Map; Key = Pack-Name; Felder `command` (stdio),
`labels`, `enabled`, `disabledSubTools`. Merge: Union über den Namen,
Projekt gewinnt. Auswahl (welche Packs aktiv sind) separat in
`<workdir>/.vancetope/config.yaml` (`toolPacks:`-Block, wie foot-tool-packs
§3: `enabled`/`packs`/`disabledPacks`, exakte Namen, jedes Feld optional).

**Tool-Oberfläche:** `<pack>__<subtool>` (Budget-Familie = Pack-Name),
Labels = Pack-Labels + automatisch `mcp`, `mcp:<pack>`, `side-effect` —
bestehende `@label`-Recipes greifen unverändert. Registrierung mit den
Agent-Tools in einem `client-tool-register` (`source: "desktop"`,
`allowedProfiles: ["desktop"]`, `deferred: true`).

**Invocation:** `pack_invoke {pack, tool, args}` — **v1 ungated** (foot-
Parität: das Laden des Packs ist die Zustimmung; das Trust-Gate deckt das
Materialisieren). Der Brain-Invocation-Timeout (30 s) gilt unverändert.

**Lifecycle:** Materialisierung pro Account (Server-Start, `initialize` +
`tools/list`) lazy beim ersten Zugriff; **„Reload tool packs"** in der
Account-Verwaltung verwirft den Cache und verbindet neu (mcp.json-Edits
ohne App-Neustart). App-Ende killt die Server-Prozesse (`killAll`, wie
Exec-Jobs).

**Fehlschläge sind sichtbar:** `packs.list()` liefert `{tools, errors}`;
das Tool-Inventar (insights) und der Reload-Status zeigen pro Pack die
Fehlerursache (z.B. `spawn npx ENOENT`).

**Pack-Home pro Projekt (2026-10-12):** Pack-Prozesse laufen mit einem
HOME, das zum **aktuell in der Face selektierten Projekt** passt — die
Face reportet bei jeder effektiven Auswahl-Änderung
(`rememberProject`-Hook, Bridge-Member `packs.setProject`, optional für
Alt-Builds) `tenant + project`; der Main löst auf:
`packHomeByProject["tenant/project"] ?? packHome ?? echtes Home` und
respawnt die Server **nur bei echter Home-Änderung** (Projektwechsel ohne
eigenen Eintrag ist gratis). Spawn: `HOME` + `cwd` auf das Projekt-Home,
aber `npm_config_cache`/`XDG_CACHE_HOME` auf die echte User-Cache-Dirs
gepinnt — sonst lädt `npx` pro Projekt neu herunter. Config client-owned
in `tools-config.json` (`packHome`, `packHomeByProject`), UI im
EditAccount; Toggle-Tooltip im Shell zeigt Projekt + effektives Home.
Ein verwaistes/defektes Home-Dir wird vor dem Spawn rekursiv angelegt
(gelöschte Dirs erzeugen sonst einen irreführenden
`spawn <cmd> ENOENT`). Das Home ist client-privat, nicht geheim: der
Agent sieht es über `client_file_list`-Ergebnisse ohnehin; es wird
nicht aktiv versteckt und nicht extra in `clientContext` gemeldet.

**Pack-Credentials pro Account (2026-10-12):** Packs authentifizieren
sich über Env-Variablen; die `mcp.json` **deklariert** nur Referenzen
(`"env": {"JIRA_TOKEN": "${secret:envtest.token}"}` — Literale für
harmlose Konfig erlaubt, Klartext-Tokens nie: die Datei kann geteilt sein
oder im Repo liegen). Die **Werte** verwaltet der Endanwender per Klick in
der App (EditAccount → „Pack credentials": eine Zeile pro Referenz mit
Herkunfts-Pack und `set`/`missing`-Chip, Eingabe im Shell-Modal — der
Wert geht nur Renderer→Main, kommt nie zurück). Ablage pro Account in
`<userData>/tools/<accountId>/*.pack-secrets.yaml`, Werte
**`safeStorage`-verschlüsselt** (macOS Keychain; ohne Keychain
unlesbar); nur der Main-Process liest. Auflösung zur Spawn-Zeit; ein
fehlendes Secret ist ein **sichtbarer Pack-Fehler mit Name** („waiting
for credential ‚x' — set it in the app"), kein stiller 401 beim Call.
Setzen/Löschen triggert Respawn (wie Pack-Home). Syntax-Familie bewusst
wie die Foot (`${env:NAME}`) — `${secret:…}` = Client-Account-Store;
`{{secret:…}}` (Brain-Syntax) bleibt tabu: PASSWORD-Settings gehen nie
an Clients (settings-system.md).

**PATH-Vertrag (macOS):** Ein aus dem Finder gestartetes App erbt einen
Minimal-PATH — der Main holt beim Start den Login-Shell-PATH (`zsh -l`,
quotings beachten: die äußere `/bin/sh` expandiert `$PATH` ungequotet
selbst), mit Fallback auf übliche Dev-Pfade. Sonst wären `npx`/Homebrew-
Binaries für MCP-Spawns und `exec_run` unsichtbar.
