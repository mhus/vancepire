# Vancetope Desktop — Tool Packs (MCP durchreichen wie die Foot)

> **Planungsdokument (2026-10-09). Stufe 1 (stdio) ist gebaut und live
> abgenommen** — Spec: `desktop-agent-tools.md` §12,
> Implementierungs-Doku: `readme/desktop-tool-packs.md`. Stufen 2–5
> (HTTP, REST-Packs, Verwaltungs-UI, Foot-Migration) sind unten weiter
> als Plan beschrieben. Ziel:
> Die Desktop-App lädt Tool Packs (MCP-Server, später REST-APIs) und bietet
> deren Tools dem Agenten als Client-Tools an — **Parität zu
> `vance-foot`** (`specification/public/foot-tool-packs.md`). Zwei Ebenen,
> Auswahl, Trust-Gate — dieselbe Idee, derselbe Nutzervertrag, dieselben
> Dateiformate; neu sind **Ort** (Electron-Main statt JVM), **Ablage**
> (per Account) und **Host-Runtime** (TypeScript-MCP-Client statt
> Java-toolpack).
>
> Baut auf `planning/archive/desktop-agent-tools.md` (gebaut: Bridge, Gate, 14 Tools,
> Registrierung mit `source: "desktop"`-Merge, Workdir, Policy-Verwaltung,
> Confinement, Master-Schalter). Spec nach dem Bauen:
> `specification/public/foot-tool-packs.md` erweitern (zweiter Pack-Host)
> + `desktop-agent-tools.md` §4.

---

## 1. Zweck und Parität

Die Foot kann MCP-Server als Subprozess starten und deren Tools dem Brain als
`client-tool-register`-Angebot unterjubeln — `<pack>__<subtool>`
(`chrome__take_snapshot`), adressierbar über Labels (`@browser`). Die
Desktop-App hat dieselbe Maschinenrolle wie die Foot (lokale Capabilities über
eine session-gebundene WS): Sie soll dasselbe können, mit denselben
Nutzerverträgen.

**Parität ist der Contract** (wie bei den Agent-Tools): Pack-Dateiformat,
Namensschema, Labels, Auswahl-Mechanik, Trust-Semantik — identisch zur Foot.
Eine Pack-Datei ist ohne Umschreiben zwischen Foot und Desktop kopierbar.
Bestehende Tenant-Recipes, die `@browser`-Selektoren oder `chrome__*`-Namen
nutzen, funktionieren damit **ohne Änderung** auch für Desktop-Sessions.

**Was bewusst NICHT übertragen wird:**

- **Kein Teilen der foot-Dateien.** Foot: `~/.vancetope/foot-tools/` +
  `./.vancetope/foot-tools/`. Desktop: **per Account** unter
  `<userData>/tools/<accountId>/packs/` (globale Ebene) — dieselbe
  Isolationsentscheidung wie bei Policy und Freigabe: Ein Facelift-Account
  hat ein anderes Vertrauensniveau als der nächste, und die Foot bleibt
  unberührt. Die **Projekt-Ebene** bleibt dagegen identisch: das
  Account-**Workdir** IST das Foot-Äquivalent —
  `<workdir>/.vancetope/foot-tools/` (Kommt-mit-dem-Repo-Semantik wie bei
  Foot, gleicher Pfad im ausgecheckten Projekt).
- **Kein Java.** `vance-toolpack` (McpJsonRpc, Transports, ArgumentCoercer)
  läuft in der JVM der Foot — der Electron-Main ist Node. Der MCP-Client
> wird in TypeScript gebaut (§7).

## 2. Architektur

```
vance-face (pro Account-WebView)
  DesktopAgentToolService
    • liest die Pack-Tool-Specs über die Bridge (packs.list)
    • registriert sie MIT den 14 Agent-Tools in EINEM
      client-tool-register (source: "desktop" — der Registry-Merge
      macht die Koexistenz mit den UI-State-Tools kostenlos)
    • Invoke = dünner Forwarder auf die Bridge
        ▼  window.vanceDesktopTools.invoke('pack_invoke', {pack, tool, args})
  ┌────────────────────────────────────────────────────────────┐
  │ Electron Main Process                                      │
  │  • PackLoader: Pack-Dateien lesen, config.yaml-Auswahl,    │
  │    Trust-Gate (§5), Merge global+projekt (projekt gewinnt)│
  │  • McpConnections pro Account: stdio-Subprozesse + HTTP,   │
  │    initialize + tools/list → ToolSpecs, tools/call        │
  │  • Lifecycle: Start bei Account-Materialisierung,          │
  │    killAll beim App-Ende (wie Exec-Jobs)                   │
  └────────────────────────────────────────────────────────────┘
```

Vier Schichten wie bei den Agent-Tools: Spezifikation/Registrierung in
`vance-face`, dünner Bridge-Contract, Ausführung (MCP-Client) und
Trust/Config im Main. Der Renderer kennt die Pack-Dateien und Server nie
direkt — er sieht nur die gemappten ToolSpecs.

## 3. Eine mcp.json, alle Clients (Entscheidung 2026-10-09)

> **Hintergrund:** Nutzer wechseln zwischen Foot (Terminal), Desktop-App (GUI)
> und später Daemon — derselbe Mensch, dieselbe Maschine. Der Werkzeugkasten
> ist eine Eigenschaft des **Users auf der Maschine**, nicht des Clients: Eine
> gemeinsame Datei macht Terminal- und GUI-Nutzer werkzeuggleich.

**Format: eine Datei mit `mcpServers`-Map** (bewusst am bekannten Claude-Desktop-
Format orientiert; der Map-Key ist der Pack-Name, unsere Erweiterungen sind
Felder pro Server):

```json
{
  "mcpServers": {
    "chrome": {
      "command": ["npx", "-y", "chrome-devtools-mcp@latest"],
      "labels": ["browser"]
    },
    "jira": {
      "command": ["jira-mcp", "--cloud"],
      "labels": ["jira"],
      "enabled": false,
      "disabledSubTools": ["dangerous_reset"]
    }
  }
}
```

| Ebene | Ort | Bedeutung |
|-------|-----|-----------|
| **global (Default)** | `~/.vancetope/mcp.json` | der gemeinsame Kasten — Desktop, Foot, später Daemon lesen dieselbe Datei |
| **global (Override pro Account)** | Desktop-Config-Feld `mcpConfig: string \| null` (Datei-Pfad) | null = Default-Datei; wer Arbeit/Privat-Kästen je Brain-Account trennt, zeigt auf eine andere Datei. Pointer ist **Client-Metadaten** in `<userData>/tools/tools-config.json` — kein Brain-Setting (Capability bleibt client-owned wie die Freigabe), kein zweiter Profil-Begriff unter `~/.vancetope` |
| **projekt (kommt mit dem Workdir)** | `<workdir>/.vancetope/mcp.json` | gleiches Dateiformat am Workdir — Kommt-mit-dem-Repo-Semantik wie foots `./.vancetope/foot-tools/`, unterliegt dem Trust-Gate (§5) |

- **Merge-Regel:** Server-Map-Union über den Server-Namen, Projekt gewinnt
  (beitragen / umlenken / stilllegen mit `enabled: false`).
- **Foot migriert mit:** Die Foot liest künftig zusätzlich `~/.vancetope/
  mcp.json` + `./.vancetope/mcp.json`; legacy `foot-tools/*.json` bleibt
  lesbar (Kompatibilität). Ein Kasten, drei Clients — der Punkt der
  Änderung gegenüber foot-tool-packs §2.
- Noch **kein** UI zum Anlegen — die Datei ist Datei (wie bei Foot);
  Verwaltungs-UI (anzeigen, aktivieren, trust widerrufen, Override-Pfad
  setzen) ist Stufe 4.

## 4. Auswahl über `config.yaml`

Derselbe Block wie Foot (foot-tool-packs §3), gelesen aus
**`<workdir>/.vancetope/config.yaml`** — steuert, **welche** Server aus der
gemergten mcp.json (globale Ebene des Accounts + Projekt-Ebene) aktiv sind:

```yaml
toolPacks:
  enabled: true
  packs: [chrome]
  disabledPacks: [jira]
```

Definition und Auswahl bleiben getrennt; jedes Feld einzeln optional; Namen
exakt verglichen. Filter-Reihenfolge vor dem Materialisieren:
`enabled` der Pack-Datei → `toolPacks:`-Auswahl → Trust-Gate.

## 5. Trust-Gate für Projekt-Packs

Dasselbe Bedrohungsmodell wie Foot §4: Eine Pack-Datei aus dem Workdir
enthält eine **Kommandozeile**, die die App startet — `git clone` + App
würde ausführen, was der Repo-Autor hinterlegt hat, **vor** jedem Gate.
Deshalb:

- **Globale Packs fragen nie** (hat der Nutzer selbst geschrieben).
- **Projekt-Packs fragen einmal** mit dem **nativen Electron-Dialog**
  (gleiche Mechanik wie der Permission-Gate, eigener Dialog-Kontext):
  Name, Herkunft, `wants to run: <command>` — Load once / Always for this
  workdir / No.
- **„Always"** landet in
  `<userData>/tools/<accountId>/trusted-packs.yaml` — **nie im Workdir**
  (sonst autorisiert sich das Repo selbst). Match auf **Name +
  Kommando/Endpoint** („reach"); tauscht das Repo das Kommando, greift die
  Zustimmung nicht mehr.
- **Kein Dialog möglich** (Fenster zu, headless) → Pack wird **nicht**
  geladen + Log-Warnung — fail-closed wie Foot.
- Timeout 25 s → Ablehnung (gleiche Konstante wie der Permission-Gate).
- Widerruf: Zeile aus `trusted-packs.yaml` — UI dafür in Stufe 4.

## 6. Tool-Oberfläche

- **Namen:** `<pack>__<subtool>` — identisch zur Foot. Die Budget-Familie
  ist damit der Pack-Name (`ToolFamily`: Pack-Prefix vor `__`) — ein
  29-Tool-MCP-Pack ist **eine** Demotion-Einheit, wie bei Foot-Sessions auch.
- **Labels:** Pack-Labels + automatisch `mcp`, `mcp:<pack>`, `side-effect`
  (Merge wie `McpPackBuilder`). Damit greifen bestehende
  `@label`-Selektoren und Recipe-Blöcke unverändert.
- **Registrierung:** mit den 14 Agent-Tools in **einem**
  `client-tool-register`; `source: "desktop"`, `allowedProfiles:
  ["desktop"]`, `deferred: true` (Manifest-Flut-Schutz wie Foot-Packs).
  Die Bridge bekommt dafür einen **read-only** `packs.list()` (die Face
  baut die Spec-Liste), nie eine Datei-Ansicht.
- **Specs aus MCP:** `tools/list` → Name/Description/inputSchema → direkt
  als `paramsSchema` (JSON-Schema ist der gemeinsame Nenner);
  Argument-Coercing (McpArgumentCoercer-Äquivalent) beim Call.

## 7. Invocation und MCP-Client

- **Bridge-Op `pack_invoke`** mit `{ pack, tool, args }` — der op-Namensraum
  bleibt geschlossen; Pack-Namen werden nie Teil der op-Grammatik. Der Main
  löst `pack` über die Materialisierung des Accounts auf, `tool` über die
  gecachten MCP-Tools.
- **MCP-Client in TypeScript:** Entscheidung nötig (offene Frage §10) —
  Empfehlung: das offizielle **`@modelcontextprotocol/sdk`** (stdio +
  HTTP-Client, Spec-Revisionen werden gepflegt; ein eigener JSON-RPC-Client
  wie `McpJsonRpc` wäre ein Wartungsfalle). Läuft im Electron-Main (Node).
- **Timeout:** Der Brain blockiert `client-tool-invoke` 30 s
  (`ClientToolSource`) — **dieselbe Grenze wie bei der Foot**. Langlaufende
  MCP-Calls (Browser-Steuerung) scheitern am Brain-Timeout, obwohl der
  Desktop weiterläuft: bekannte Foot-Parität, kein Desktop-Extras. Ein
  Job-Modell wie `exec` wäre eine spätere Stufe, falls MCP-Aufrufe real zu
  lang werden.
- **Lifecycle:** Server-Prozesse starten bei der **Materialisierung** des
  Accounts (App-Start/Account-Anlage — nicht erst beim Invoke, weil
  `initialize` + `tools/list` für die Registrierung nötig sind), enden mit
  `killAll` beim App-Ende (Vertrag wie Exec-Jobs, keine Orphans).

## 8. Ladezeitpunkt und Bind

- **Materialisierung** (Packs lesen, Auswahl, Trust-Dialog, Server starten,
  `tools/list`) läuft **pro Account bei Aktivierung** — asynchron, damit
  ein langsamer `npx`-Download den App-Start nicht blockiert.
- **Registrierung** passiert am **Session-Bind** (bestehender Pfad). Sind
  die Packs zum Bind noch nicht materialisiert, fehlen sie in diesem Bind —
  der nächste Bind (Reconnect/Session-Wechsel) holt sie nach. Bewusst
  simpel: kein Re-Register-Push v1 (gleiche Haltung wie beim
  ToolsEnabled-Flip).
- Das Trust-Gate kann dabei auf den Dialog warten (bounded) — Server ohne
  Zustimmung starten nie.

## 9. Verhältnis zum Sandbox-Gate

- **Pack-Aufrufe sind in v1 ungated** — Parität zur Foot
  (foot-sandbox: „Pack-Tools v1 ungated"). Das Trust-Gate deckt das
  **Materialisieren** (Start des Servers); der Path/Command-Gate deckt
  `client_file_*`/`client_exec_*` — nicht die Pack-Calls. Bewusste Lücke
  mit derselben Begründung wie bei der Foot: der Nutzer hat den Pack
  explizit geladen.
- **Sandbox-Master-Schalter:** bleibt path/command-Gate-Semantik — er
  blendet die Packs nicht aus. (Abwägung offen: ob „Disable sandbox" auch
  Pack-Trust umgehen soll — Nein, siehe §10.)
- **Confinement** berührt Packs nicht (keine Pfade).

## 10. Ausbaustufen

1. **Stufe 1 — MCP stdio-Packs.** Pack-Loader (2 Ebenen + Merge +
   config.yaml-Auswahl), Trust-Gate mit nativem Dialog +
   `trusted-packs.yaml`, TS-MCP-Client (stdio), `packs.list()` +
   `pack_invoke` auf der Bridge, Registrierung mit Labels/deferred,
   Lifecycle mit killAll. Tests: Loader-Merge/Selection, Trust-Match,
   Spec-Mapping (MCP→ToolSpec), Invocation-Routing.
2. **Stufe 2 — HTTP-Transport** (remote MCP-Server; Trust auf Endpoint).
3. **Stufe 3 — REST-API-Packs** (OpenAPI → Tool pro Operation; braucht
   OpenAPI-Parsing in TS —Aufwand klären, foot hat `swagger-parser`).
4. **Stufe 4 — Verwaltungs-UI** in der Account-Verwaltung: Packs anzeigen
   (Name, Typ, Labels, Server-Status), aktivieren/stilllegen, Trust
   widerrufen, Override-Pfad (`mcpConfig`) setzen — die Lese-Site der
   bereits gebauten Policy-UI.
5. **Stufe 5 — Foot-Migration:** `~/.vancetope/mcp.json` +
   `./.vancetope/mcp.json` als zweite Lesequelle in `vance-foot`
   (legacy `foot-tools/` bleibt) — der eine Kasten gilt dann für
   Terminal und GUI. Kann parallel früher erfolgen.

## 11. Offene Fragen (bei Umsetzung entscheiden)

- **SDK vs. eigener Client:** Empfehlung SDK (§7); Versions-Pinning im
  Workspace prüfen (Electron-Node-Kompatibilität).
- **Secrets:** Foot auflösen `{{secret:...}}` über den SecretResolver
  (Vault). Desktop v1: **nur Literale** — Secret-Substitution braucht eine
  eigene Geschichte (Brain-vault per REST? lokale .env?). Bewusst offen.
- **`--no-local`-Äquivalent:** Braucht die Desktop-App einen „Projekt-Ebene
  ignorieren"-Schalter? Kandidat: Checkbox in der Account-Verwaltung
  (Stufe 4), kein CLI.
- **Override-Semantik:** Ersetzt der `mcpConfig`-Pfad nur die globale Ebene
  (Projekt-Ebene gilt weiter — Empfehlung) oder auch die Projekt-Ebene?
  Empfehlung: nur global; die Projekt-Ebene ist Workdir-Eigentum.
- **Pack-Health:** `toolhealth`-Integration (Server tot → Tools DOWN
  markieren wie Client-Disconnect-Handling) — Foot-Pendant prüfen.
- **Version-Skew:** MCP-Tool-Sets ändern sich zwischen Server-Restarts —
  Re-Register-Push (Brain → Client geht nicht; Client → Brain via
  vorhandenem WS-Frame) wäre Stufe 2/3-Würdigung.

## 12. Angeschlossene Spec-Änderungen (bei Umsetzung mitliefern)

- **`foot-tool-packs.md`** — Umbenennen/Erweitern zu „Client Tool Packs":
  die Desktop-App ist der zweite Pack-Host; Tabelle der Ebenen um die
  Desktop-Spalte ergänzen; Trust-Gate-Paragraf um den nativen Dialog +
  per-Account-Ablage erweitern.
- **`desktop-agent-tools.md`** — §4 Bridge-Contract um `packs.list()` +
  `pack_invoke` ergänzen; §8 Isolation (Packs sind per Account); neuer §12
  Tool Packs mit Verweis auf foot-tool-packs.
- **`recipes.md` §6.2** — prüfen, ob die Label-Selektor-Doku den Desktop
  erwähnen muss (vermutlich nur ein Satz: gleiche Labels, gleiche Wirkung).
