# Vancetope — Desktop Agent Tools

> **Planungsdokument (2026-10-09). Noch keine Spec** — das hier beschreibt
> das Design für `client_file_*`/`client_exec_*` in der Facelift-Desktop-App
> (Electron, macOS/Windows/Linux), bevor es gebaut ist. Wenn die Stufen
> umgesetzt sind, wandern die verbindlichen Anteile als
> `specification/public/desktop-agent-tools.md` in die Spec — mit den Fakten,
> die wirklich gebaut wurden — und die Feature-Beschreibung nach `readme/`.
> Bis dahin beschreibt diese Datei den Zielzustand, nicht das Ist.
>
> Kernidee: Die gehostete Web-UI stellt in der Desktop-App die beiden
> Tool-Familien bereit, sodass der Agent auf der User-Maschine wie am CLI
> arbeiten kann — inklusive Permission-Gate. Nicht-Desktops (Browser,
> iPad/iPhone, Android) bleiben außen vor: ohne Electron-Bridge kein Tool.
> Die vertrauenswürdige Grenze ist der **Electron-Main-Process** — niemals der
> Renderer mit dem Remote-Content. Die Berechtigungs-Policy nutzt **dasselbe
> Schema wie beim Foot-CLI** (deny→allow→ask, Glob/Regex-Matching,
> Default-Deny-Floor), liegt aber **pro Facelift-Account (Profil) in der
> Desktop-Config** — Workdir, Sandbox-Settings und Freigabe-Toggle sind
> Client-Eigenschaften pro Account, genau wie die Sandbox der Foot eine
> Client-Eigenschaft der Foot ist.
>
> Siehe auch: foot-sandbox |
> work-target |
> websocket-protokoll |
> client-protokoll-erweiterbarkeit |
> recipes §6a |
> settings-system |
> vance-facelift |
> tool-availability

---

## 1. Zweck und Abgrenzung

Das Foot-CLI ist heute der einzige Client, der dem Brain lokale Filesystem-
und Shell-Capabilities gibt. Die Desktop-App (Vancetope für den Desktop)
lädt dieselbe deployte Web-UI wie der Browser — sie hat aber als natives
Programm Zugriff auf die Maschine. Dieser Plan verdrahtet beides: Die Web-UI
erkennt die Desktop-Bridge, registriert die `client_file_*`/`client_exec_*`
-Familien unter ihrer Session, und die **Ausführung** mitsamt Permission-Gate
läuft im Electron-Main-Process.

**Was es nicht ist:**

- **Keine OS-Sicherheitsgrenze.** Dieselbe Abgrenzung wie foot-sandbox §1:
  Der Gate fängt Versehen ab und erzwingt User-in-the-Loop-Bestätigung; er
  ist kein seatbelt/Container. Wer harte Isolation braucht, kapselt die
  ganze App.
- **Kein Mobile-Feature.** iPad/iPhone/Android bekommen die Bridge nicht —
  dort existiert `window.vanceDesktopTools` schlicht nicht, die Web-UI
  registriert die Familien also nie.
- **Kein zweites Sandbox-Modell.** Verhalten und Schema der Policy sind 1:1
  foot-sandbox; dieser Plan definiert **Ort** (Electron-Main), **Ablage**
  (pro Account in der Desktop-Config statt der zentralen foot-Datei, §5)
  und **Transport** (Bridge/IPC) neu.

## 2. Architektur

```
vance-face (deployte Web-UI, pro Account-WebView)
  DesktopClientToolService
    • registriert client_file_* / client_exec_* Specs
      nur wenn 'vanceDesktopTools' in window       ← Capability-Gate
      UND lokal freigegeben (toolsEnabled)      ← Freigabe-Gate
    • Handler = dünner Forwarder auf die Bridge
        │ contextBridge (Preload, pro Account-WebView, sandboxed)
        ▼  window.vanceDesktopTools.invoke(op, params)
  ┌────────────────────────────────────────────────────────────┐
  │ Electron Main Process          — vertrauenswürdige Grenze │
  │  • DesktopToolService: Op-Implementierungen (fs/child_proc)│
  │  • DesktopPermissionService: Verdict ALLOW/DENY/ASK,       │
  │    per-Account permissions.yaml in der Desktop-Config     │
  │    (Schema wie foot, Ablage pro Profil)                    │
  │  • ASK → nativer Electron-Dialog (25 s Timeout → DENY)     │
  │  • Workdir pro Account (CWD für relative Pfade)             │
  └────────────────────────────────────────────────────────────┘
```

Vier Schichten, klar getrennte Verantwortlichkeiten:

| Schicht | Ort | Verantwortung |
|---|---|---|
| Tool-Spezifikation + LLM-Sichtbarkeit | `vance-face` | `ToolSpec`s mit **Parität zu foot** (Name, `paramsSchema`, Beschreibungssemantik); Registrierung über das bestehende `client-tool-register` |
| Bridge | `facelift-desktop` Preload | Dünner, unveränderlicher Contract: `invoke(op, params)` → IPC. **Keine** Policy-Logik im Renderer, kein DOM-Zugriff des Mains |
| Execution | `facelift-desktop` Main | Op-Implementierung (Node `fs`/`child_process`), Job-Modell für exec |
| Gate | `facelift-desktop` Main | Verdict + Ask-Dialog + Policy-Persistenz — **ausschließlich hier** |

### 2.1 Warum der Renderer das Gate nicht kennen darf

Die Account-WebView lädt **Remote-Content** (die deployte Face-Instanz).
Alles, was im Renderer läuft — inklusive via Preload injizierten JS —, ist
aus Sicht des Mains potenziell kompromittierbar. Deshalb:

- Der Renderer kann nur **fördern** (`invoke(op, params)`), nie **entscheiden**.
  Das Verdict fällt der Main; ein manipulierter Renderer kann kein `ALLOW`
  erzeugen.
- Der Ask-Dialog ist ein **nativer** `dialog.showMessageBox` des Mains — kein
  HTML-Overlay, das Remote-Content fälschen könnte.
- Der Renderer kennt die Policy nicht einmal im Lesenden; `invoke` gibt nur
  Ergebnis oder Fehler mit `denyReason` zurück.

## 3. Connection-Profile `desktop`

Facelift war bei der Profile-Einführung nicht vorgesehen — `web` hieß
„Browser ohne lokale Tools". Die Desktop-App ist ein **dritter Client-Typ**:
Web-UI-Oberfläche, aber lokale Capabilities. Dafür ein neues kanonisches
Connection-Profile:

| Wert | Bedeutung | Lokale Tools |
|------|-----------|--------------|
| `desktop` | Facelift-Desktop-App (Electron) — **setzt die Account-WebView in die WS-Query** (`?profile=desktop`) | `client_file_*`/`client_exec_*` nur mit Bridge + lokaler Freigabe (§6) |

Regeln:

- **Kanonische Konstante** `Profiles.DESKTOP` in `vance-api`
  (`de.mhus.vance.api.ws.Profiles`), neben `FOOT`/`WEB`/`MOBILE`/
  `DAEMON`. Wire-Default bleibt `web` — bestehende Clients ändern nichts.
- **Session-Bindung gilt ungeändert** (client-protokoll-erweiterbarkeit
  §2.1a): Eine im Desktop angelegte Session trägt `profile=desktop` fest;
  ein Resume aus `foot` (oder vom iPad aus als `web`) scheitert mit
  `409 Profile Mismatch`. Das ist gewollt — Recipes lösen Tool-Sets und
  Prompt-Appendixe pro Profile auf; eine Desktop-Session, die auf einem
  Client ohne Bridge resumed, würde Tool-Aufrufe ins Leere schicken.
- **Recipe-Profile-Block**: Recipes, die lokale Tools armen wollen, tragen
  künftig einen `profiles.desktop`-Block (recipes §6a — die Keys sind
  offene Strings, kein Brain-Code nötig). Der bestehende
  `profiles.default`-Catch-all gilt weiter für Recipes ohne Desktop-Block.
- Die Web-UI sendet das Profile nur, wenn die Bridge existiert — ein
  Browser-Tab bleibt `web`, selbst wenn jemand den UA fälscht
  (`isFaceliftDesktop()` ist UI-Kosmetik, keine Capability; siehe
  vance-facelift §5).

## 4. Bridge-Contract

Der Preload (`facelift-desktop/src/preload-tools.ts`) wird **pro
Account-WebView** injiziert und exponiert über `contextBridge`:

```ts
interface VanceDesktopTools {
  /** Bridge-Version (App-Version der Contract-Datei). */
  version: string;
  /** Plattformkontext für den Environment-Prompt-Block (§7). */
  getContext(): {
    os: string; arch: string; shell: string;
    cwd: string; sandboxEnabled: boolean; timezone: string;
  };
  /**
   * Eine Operation ausführen. Aufrufender Code sieht nur Ergebnis oder
   * Fehler — nie das Verdict, nie die Policy.
   */
  invoke(op: string, params: Record<string, unknown>): Promise<
    | { ok: true; result: Record<string, unknown> }
    | { ok: false; error: string; denyReason?: string }
  >;
  /**
   * Read-only view of the per-account release (§6.1) — the web UI
   * consults it at bind time to decide the registration. The write
   * path lives in the shell (§6.2): remote content can honor the
   * release but never flip it.
   */
  toolsEnabled: {
    get(): Promise<boolean>;
  };
}
```

- **IPC-Kanal** `desktop-tools:invoke` (invoke + Korrelation), Handler
  registriert im Main pro Account-WebView; die WebView-Instanz ist die
  Isolationsgrenze (§8).
- `op` ist ein **geschlossener Namensraum** `file.*` / `exec.*` (siehe
  unten). Unbekannte Ops → Fehler, nie ein Fallthrough.
- Der Contract ist **stabil und dünn** gehalten: Neue Tool-Parameter
  fließen als `params` durch, ohne dass der Bridge-Code sich ändert.
  Version-Skew zwischen deployter Face-UI und App ist damit auf die
  Op-Namen + Params beschränkt — dieselbe Entkopplung wie zwischen Brain
  und Client beim `client-tool`-Protokoll.

### 4.1 Ops und Tool-Parität

| Op | Tool-Name (Wire) | Familie |
|---|---|---|
| `file.read` / `file.write` / `file.edit` / `file.list` / `file.grep` / `file.find` / `file.count` / `file.head_tail` | `client_file_*` | File |
| `file.delete` | `client_file_delete` | File (eigene Gate-Domäne, foot-sandbox §3.1) |
| `exec.run` / `exec.status` / `exec.tail` / `exec.kill` / `exec.stat` | `client_exec_*` | Exec (Job-Modell) |

**Parität ist der Contract:** Name, `paramsSchema`, Beschreibung,
Antwortform und Fehlerbild (inkl. `denyReason`) entsprechen dem Foot-CLI
(`vance-foot` `tools/file` + `tools/exec`). Der Brain dispatcht über die
generischen `file_*`/`exec_*`-Wrapper (work-target §1) auf die
`client_*`-Namen — ob dahinter eine Foot oder die Desktop-App steht, ist
dem WorkTargetDispatcher egal. **Abweichungen von der Foot-Parität sind
ein Spec-Bug**, kein Implementierungsdetail.

Die `ToolSpec.allowedProfiles` der registrierten Familien ist
`["desktop"]` (foot schickt `["foot", "mobile"]`, foot-sandbox
unberührt).

### 4.2 Exec muss das Job-Modell haben

Brain-seitig blockiert ein `client-tool-invoke` maximal
`INVOCATION_TIMEOUT_SECONDS = 30` (ClientToolSource). Ein synchroner
`exec.run`, der auf Prozess-Ende wartet, würde bei jedem längeren Befehl
in dieses Timeout laufen. Deshalb gilt dieselbe Form wie im Foot:
`exec.run` startet den Prozess, **kehrt sofort mit einer jobId** zurück;
`exec.status`/`exec.tail`/`exec.kill`/`exec.stat` adressieren den Job.
Jobs leben pro Account im Main-Process; App-Ende killt laufende Jobs
(Prozesse, keine Shell-Orphans hinterlassen).

## 5. Sandbox & Permissions

**Verhaltens-Spec: foot-sandbox.md, vollständig.** Matching (Glob für
Pfade, Regex für Commands), Pfad-Kanonisierung inkl. Symlink-Auflösung
(`fs.realpath`), Default-Deny-Floor
(`~/.ssh/** ~/.aws/** ~/.gnupg/** ~/.vancetope/**`), delete als eigene
Domäne, Tightening-only-Merge, exakte „always"-Regeln — alles identisch.
Diese Section definiert nur die Desktop-Deltas:

| Aspekt | Foot-CLI | Desktop-App |
|---|---|---|
| Policy-Datei | `~/.vancetope/permissions.yaml` (eine pro Maschine) | **eigenes File pro Account**: `<userData>/tools/<accountId>/permissions.yaml` in der Desktop-Config — **Schema identisch** zu foot, Ablage bewusst nicht geteilt (siehe unten) |
| CWD für relative Globs/Pfade | `--workdir` der Foot | **Workdir des Accounts** (§9) |
| `ASK`-Oberfläche | REPL-Menü, 25 s | **nativer Electron-Dialog**, 25 s, Timeout → `DENY` |
| „always“ | schreibt exakte Regel in die zentrale Datei + Reload | identisch — schreibt in die **per-Account**-Datei des fragenden Accounts |
| Serialisierung | eine Rückfrage gleichzeitig (Mutex) | identisch — Main-process-global |
| Abschalten | `--no-sandbox` / Config | **kein UI-Abschalter in v1.** `sandbox: false` steht **pro Account** in dessen Config-File; wer wirklich ohne Gate will, nutzt die Foot. Bewusst kein `--no-sandbox`-Äquivalent — der Operator editiert das File des Accounts |
| Headless-Fallback | kein REPL → sofort `DENY` | Dialog nicht darstellbar (z.B. Fenster zu) → sofort `DENY` |

**Warum per-Account-File statt der zentralen foot-Datei:** Die Sandbox
liegt — wie bei der Foot — **vollständig im Client**; ihr Zuständigkeitsbereich
ist der Client, also seine Konfiguration auch. Ein Facelift-Account kann ein
anderes Vertrauensniveau haben als der nächste (fremder Mandant vs. der eigene):
engeres Workdir, strengere Denies. Und relative Globs (`./**`) lösen gegen das
per-Account-Workdir auf — in einer geteilten Maschinen-Datei würden dieselben
Regeln pro Account etwas anderes bedeuten. Die Foot bleibt unberührt:
`~/.vancetope/permissions.yaml` gilt weiter exklusiv für die
Foot-Prozesse derselben Maschine.

**Dialog-Inhalt** (Englisch, wie alle LLM-/Runtime-Strings): Werkzeug,
Subjekt (Pfad/Command) und **Account-Kontext** — der User sieht, *wessen*
Session fragt:

```
🔒 Permission required: client_file_write
   path: /home/me/projects/x/out.txt
   account: me@vance.local (project: my-project)
   [ Allow once ]  [ Allow always ]  [ Deny once ]  [ Deny always ]
```

## 6. Freigabe + Toggle-Button

Die Funktion ist **per Default aus** (fail-safe) und wird vom User pro
Account freigegeben. Zwei Gates, beide müssen grün sein, sonst werden die
Familien nicht registriert:

1. **Capability-Gate** — `'vanceDesktopTools' in window` (nur die echte
   Electron-Bridge injiziert es; im Browser/iPad existiert es nicht, UA-
   Fälschung bringt nichts).
2. **Freigabe-Gate** — lokal in der Desktop-App, pro Account (§6.1).

### 6.1 Ablage: Client, nicht Brain-Setting

**Bewusste Entscheidung gegen ein serverseitiges Setting**
(`features.desktop_agent_tools` o.ä.): Die Capability existiert ausschließlich
auf dieser Maschine — Bridge-Präsenz, Gate und Policy leben im
Electron-Main-Process. Der Server könnte ein solches Setting nicht
erzwingen, er sähe nur, was der Client ohnehin registriert — es wäre
Beratung ohne Autorität, abgelegt in einem System, dessen Sinn
serverseitig aufgelöstes Verhalten ist. „Dieser Client-Account erlaubt dem
Agent Shell-Zugriff“ ist dieselbe Kategorie wie Sandbox-Policy (§5) und
Workdir (§9): eine **Eigenschaft des Clients pro Account** — wie die Foot ihre
Sandbox-Konfiguration vollständig in der Foot hält, hält die Desktop-App ihre
Client-Einstellungen vollständig in der Desktop-Config.
Nebeneffekt: die Freigabe reist nicht automatisch auf andere Maschinen —
bei einem sicherheitsrelevanten Grant ein Feature, kein Verlust.

| Ablage | Ort | Format |
|---|---|---|
| Desktop-Config (Main-Process) | `<userData>/` der App, neben den Account-Snapshots (`snapshots.ts`-Muster) | JSON, keyed by `accountId`, Feld `toolsEnabled: boolean`, Default `false` |

- **Granularität:** pro Facelift-Account = pro Brain-Login — dieselbe
  Auflösung, die ein per-User-Setting geliefert hätte, nur eben lokal
  entschieden und lokal durchsetzbar.
- Gelesen wird die Freigabe beim **Session-Bind/WS-Open** (gleicher
  Moment, in dem `client-tool-register` geht); ein Toggle wirkt also ab
  der nächsten Session-Bindung. Läuft der User mitten in der Session,
  bleibt der Zustand bis zum Rebind stabil (Neuregistrierung ersetzt die
  Liste, sie ist an die Session gebunden; es gibt kein Live-Erase
  zwischendurch).
- Was der Agent im **Einzelfall** darf (welcher Pfad, welcher Command),
  entscheidet weiterhin allein das Gate im Main-Process (§5). Die
  Freigabe schaltet nur die Registrierung der Familien frei.

### 6.2 Toggle im Shell-Renderer (doppelfunktional)

**Ort: die Facelift-App selbst**, nicht die gehostete Web-UI — der
Toggle sitzt in der Shell-Topbar (neben dem Home-Button), für den
**aktiven Account**. Begründung (nachgedreht aus der ersten Live-Abnahme,
bei der der Web-UI-Toggle je nach Route und Session-Bind verschwand und
gesucht werden musste):

- **Ownership folgt Enforcement.** Die Freigabe schaltet eine Capability des
  Main-Process — ihr Schalter gehört in die Client-UI (Shell), nicht in den
  Remote-Content. Dieselbe Trust-Grenze wie beim Gate (§2.1).
- **Konstante Sichtbarkeit.** Der Shell-Toggle ist auf jeder Seite sichtbar
  (Landing, Login, Picker, Chat, Documents) — unabhängig von Route und
  Session-Bind.
- **Besseres Aktivitätssignal.** Die Invokes laufen im Main-Process — er
  zählt In-Flight-Calls pro Account und pusht den Zustand an den Shell.
  Die Web-UI müsste die Activity dagegen rekonstruieren und sieht nur,
  was durch ihren eigenen Service fließt.
- **Mobile bleibt außen vor.** Die Shell (facelift-bridge) rendert den
  Toggle nur bei `isDesktop()`; auf iOS/Android existiert er nie —
  die Web-UI erfährt davon nichts.

Funktionen (wie geplant, doppelfunktional):

1. **Schalter** — liest/schreibt die per-Account-Freigabe über neue
   Shell-Preload-API (`faceliftDesktop.toolsEnabledGet/Set(accountId)`),
   wirkt auf den **aktiven Account**. Nach einem Wechsel registriert die
   Web-UI beim nächsten Bind (§6.1) — die Logik in der Face bleibt
   unverändert, sie verliert nur den UI-Schalter.
2. **Aktivitätsanzeige** — der Main pusst Zustandswechsel an den Shell
   (`desktop-tools:activity`-Event: `active`, Account, Op); der Toggle
   pulsiert, während der Agent auf der Maschine des aktiven Accounts
   arbeitet.

Zustände: `aus` (grauer Toggle), `an + idle` (normal), `an + aktiv`
(hervorgehoben, z.B. pulsierend). Kein Kill-Switch in v1 — ein aktiver Turn
läuft zu Ende; das Stoppen des Processes geschieht über die bestehende
Stop-/Force-Stop-Surface (session-lifecycle).

**Web-UI-Folge:** der `DesktopToolsToggle` samt Chat-/Cortex-Einbindung
wird wieder entfernt. Der `DesktopAgentToolService` bleibt — er fragt die
Freigabe weiterhin über die Account-WebView-Bridge ab (§4) und entscheidet
die Registrierung am Bind. Die Web-UI hat keinen Schalter und keine
Aktivitätsanzeige der Desktop-Tools.

## 7. Client-Context über WS-Query-Parameter

Foot legt `X-Vancetope-Client-Context` (os/arch/shell/cwd/sandboxEnabled/
timezone) als HTTP-Header auf den WS-Upgrade — Engines injizieren daraus
den `## Environment`-Block, damit das LLM den richtigen Command-Dialekt
erzeugt. **Eine Browser-WS kann keine Custom-Header** — die Desktop-App
braucht also einen zweiten Weg:

- **Query-Parameter `clientContext`** an der WS-URL:
  `?profile=desktop&clientContext=<urlencoded JSON>` — dasselbe
  `ClientContext`-DTO, dieselben Felder, vom Server identisch geparst
  (handshake-final; fehlt oder kaputt → ignoriert, bricht nie).
- Die Werte liefert die Bridge (`getContext()`), die Face-UI hängt sie beim
  WS-Open an die URL — die Face-UI bleibt plattformneutral.
- **Spoofbar, und das ist akzeptiert:** Wer `windows` fälscht, schadet nur
  sich selbst — das LLM erzeugt dann `dir`-Commands, die auf der
  Linux-Maschine fehlschlagen. Der Context trägt **keine** Autorität; die
  Capability entscheidet weiterhin die Bridge-Präsenz, das Verdict das
  Main-Gate. (Gleiches Argument gilt für `?profile=` — der Server
  validiert Identität nie über das Profile.)

Brain-seitig gilt der Query-Parameter generisch: auch künftige
nicht-Browser-Clients können ihn statt des Headers nutzen. Der Header
bleibt parallel bestehen (foot ändert nichts).

## 8. Isolation (Multi-Account)

„Leichte Isolation, vor allem bei der Freigabe“ — vier Ebenen:

1. **Bridge-Instanz pro Account-WebView.** Der Preload wird in jede
   Account-WebView injiziert; der Main-Handler kennt die Herkunft jeder
   `invoke`. Account A kann nie Ops im Namen von Account B auslösen.
2. **Client-Config pro Account** — Sandbox-Policy inkl. `sandbox`-Flag
   (§5) und Freigabe-Toggle (§6.1) liegen per Account in der Desktop-Config.
   Ein Account kann die Tools komplett abschalten oder strenger konfigurieren,
   ohne den Rest zu berühren.
3. **Workdir pro Account** (§9) als CWD — relative Pfade und relative
   Glob-Regeln eines Accounts lösen nie im Baum eines anderen auf.
4. **Der Ask-Dialog nennt den Account** (§5) — die Freigabe ist dem
   Account zugeordnet, der gefragt hat, nicht „der App“.

Keine Isolation auf Prozess-Ebene in v1 (kein Sandbox-OS-User, keine
Chroot): alle Ops laufen im Main-Process unter der User-Identität —
identisch zum Foot-CLI. Was die Policy erlaubt, darf der Agent — die
Grenze ist die Policy, nicht der Prozess.

## 9. Workdir

Foot operiert gegen sein `--workdir`; der WorkTargetDispatcher ignoriert
`targetName` bei CLIENT (work-target §2). Die Desktop-App braucht
denselben Ankerpunkt:

- **Ein Workdir pro Facelift-Account**, gesetzt im Shell-Renderer
  (Account-Verwaltung, nativer Verzeichnis-Dialog via IPC), persistiert
  in der Desktop-Config (nicht in Brain-Settings — es ist eine
  Client-Einstellung pro Account). Default: `~` (Home) — bewusst breit, das
  Gate fängt ab.
- Relative Pfad-Parameter und relative Policy-Globs (`./**`) lösen gegen
  das Workdir des Accounts auf.
- **Kein per-Projekt-Workdir in v1** — ein Account, ein Workdir, wie foot
  eine JVM, ein Workdir. Ein späterer Schritt kann Workdirs pro Vance-
  Projekt wählbar machen; das berührt dann auch §8.

## 10. Bedrohungsmodell & bewusste Trade-offs

| Risiko | Bewertung | Gegenmittel |
|---|---|---|
| Remote-Content (Face-Deployment) kompromittiert, Agent soll Schaden anrichten | **Hauptbedrohung**, identisch zur Foot-Lage (auch dort vertraut der User seinem Brain) | Default-off-Freigabe, Capability-Gate, Main-Gate, Default-Deny-Floor, ASK-Dialog mit Account-Kontext |
| Renderer-seitiger Gate-Bypass (XSS in der Face) | Renderer kann nur fördern, nie entscheiden (§2.1); Dialog ist nativ | Architecture |
| UA-/Profile-/Context-Spoofing | Bringt keine Capability — ohne Bridge kein Tool, ohne Gate kein Exec; falscher Context sabotiert nur den Spoofenden (§7) | Capability-Gate |
| Falsch-geweite Policy (`allow: ["~/**"]`) | User-Entscheidung, wie bei foot | Default-Deny-Floor, bewusste Freiheit des Operators |
| Version-Skew Face-UI ↔ App (Op-Namen/Params driften) | Contract = Op-Namen + Params (§4); App ist der stabilize-Faktor, Face rollt nach | Dünner Bridge-Contract, Paritäts-Pflicht (§4.1) |
| App-Ende mitten im exec-Job | Prozesse laufen sonst als Orphans weiter | Main killt Jobs beim Quit (§4.2) |

## 11. Ausbaustufen

Schrittweise, jede Stufe einzeln nutzbar und testbar:

1. **Stufe 1 — Fundament + File-Familie.** Profile `desktop`
   (Konstante + WS-Query), Bridge-Contract, Main-Gate mit Policy-Datei +
   Ask-Dialog, Freigabe + Toggle-Button, `client_file_*` (inkl. `delete`
   mit eigener Domäne). Brain-seitig: Parsing des `?clientContext=`-
   Query-Parameters (analog zum bestehenden Header-Pfad) + Konstante
   `Profiles.DESKTOP`. Die zugehörigen Spec-Aktualisierungen stehen in
   §12.

   > **Nachdreh aus der Live-Abnahme (2026-10-09):** Der Toggle
   > landete in Stufe 1 zunächst in der Web-UI (Chat-/Cortex-Topbar) und
   > verschwand dort je nach Route und Session-Bind aus dem Blickfeld.
   > Er wandert in den Shell-Renderer (§6.2) — Schalter + Activity-Push
   > für den aktiven Account; die Web-UI behält nur die
   > Registrierungslogik. Aufräumen: `DesktopToolsToggle.vue` entfernen,
   > Account-Bridge auf `toolsEnabled.get()` reduzieren, Shell-Preload um
   > `toolsEnabledGet/Set` + Activity-Event erweitern.
2. **Stufe 2 — Exec-Familie mit Job-Modell.** `exec.run` (sofortige
   jobId) + `status`/`tail`/`kill`/`stat`; Quit-Kill; Recipe-Profile-
   Blocks `desktop` für die Coding-Recipes (`frankie`/`coding`,
   `benjy-coding`), damit der Environment-Block + die Tool-Armen zusammen
   stimmen.
3. **Später (explizit nicht v1).** Lokale Tightening-Datei
   (`./.vancetope/permissions.yaml` gegen das Account-Workdir), Kill-
   Switch im Toggle, per-Projekt-Workdir, `tool_list`-/Manual-Fragmente
   für die Desktop-Variante.

## 12. Angeschlossene Spec-Änderungen

**Bereits erledigt** (beschreibt heutigen Ist-Zustand, kein Future-State):

- **websocket-protokoll.md** — Drift-Fix: „Web-Clients dürfen
  `client-tool-*` nicht verwenden“ war falsch; jetzt steht dort, dass
  Web UI-State-Tools registriert, File-/Exec-Familien nur aus einer Foot
  kommen.

**Bei Umsetzung mitliefern** — diese Specs erst anfassen, wenn der Code
gebaut und getestet ist, mit den Fakten aus der Implementierung:

- **websocket-protokoll.md** — Profile-Tabelle um `desktop` erweitern;
  Client-Context-Query-Parameter dokumentieren.
- **client-protokoll-erweiterbarkeit.md §2.1a** — `desktop` als kanonischer
  Profile-Wert; Query-Parameter `clientContext`.
- **recipes.md §6a** — Desktop-Profile-Block (Motivation + Beispiel).
- **foot-sandbox.md** — Querverweis: die Desktop-App implementiert
  Verhalten + Schema 1:1 (Verweis auf diese Spec), mit eigener
  per-Account-Ablage in der Desktop-Config.
- **work-target.md** — CLIENT kann durch die Desktop-App erfüllt werden
  (Session-gebundene WS, gleiche Backend-Namen).
- **settings-system.md** — **entfällt**: die Freigabe liegt lokal in der
  Desktop-Config (§6.1), es gibt keinen Brain-Setting-Key.
- **vance-facelift.md** — Brücke: `isFaceliftDesktop()` ist UI-Gate, die
  Electron-Bridge ist das Capability-Gate.
- **CLAUDE.md** — Referenz-Eintrag in der Spec-Tabelle.
- **server-tools.md §14** — Budget-Check: 13 zusätzliche Tools auf der
  Desktop-Session-Surface; Familien-Demotion beachten.
- **Neu: `specification/public/desktop-agent-tools.md`** — die verbindlichen
  Anteile dieses Planungsdokuments, gekürzt auf das, was wirklich gebaut
  wurde. Feature-Beschreibung nach `readme/`.

