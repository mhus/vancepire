# Desktop Tool Packs — MCP-Durchreichung wie die Foot

Die Desktop-App (Vancetope) startet MCP-Server lokal und reicht deren
Tools dem Agenten als Client-Tools durch — Parität zur Foot
(`foot-tool-packs.md`), aber mit **einer gemeinsamen Konfigurationsdatei**
für alle Clients: `~/.vancetope/mcp.json`.

Spec: `specification/public/desktop-agent-tools.md` §12.
Planung: `planning/archive/desktop-tool-packs.md` (Stufe 1 gebaut; HTTP-Transport,
REST-Packs, Verwaltungs-UI und die Foot-Migration auf die gemeinsame
Datei sind dort als Stufen 2–5 geplant).
Agent-seitige Anleitung: `_vance/creator/manuals/mcp-packs.md`.

## In Kürze

- **Konfiguration:** `~/.vancetope/mcp.json` (global, nie vertrauens-
  pflichtig) + `<workdir>/.vancetope/mcp.json` (Projekt-Ebene, Trust-
  Dialog: once / always / no). `mcpServers`-Map, Key = Pack-Name, Felder
  `command`/`labels`/`enabled`/`disabledSubTools`. Merge: Projekt gewinnt
  pro Namen.
- **Auswahl:** `<workdir>/.vancetope/config.yaml` → `toolPacks:`
  (`enabled`/`packs`/`disabledPacks`) — wie foot-tool-packs §3.
- **Tool-Oberfläche:** `<pack>__<tool>` mit Labels `mcp`, `mcp:<pack>`,
  `side-effect` + Pack-Labels → bestehende `@label`-Recipes greifen
  unverändert; deferred, `source: "desktop"`, Budget-Familie = Pack.
- **Invocation:** Bridge-Op `pack_invoke {pack, tool, args}`, v1 ungated
  (foot-Parität); Brain-Invocation-Timeout 30 s gilt.
- **Runtime:** offizielles `@modelcontextprotocol/sdk` (stdio), Server-
  Start bei Materialisierung, `killAll` beim App-Ende.
- **Fehlschläge sind sichtbar:** `packs.list()` liefert `{tools, errors}`
  — Insights-Inventar und Reload-Status zeigen die Ursache pro Pack.

## Dateien (Stufe 1)

| Datei | Aufgabe |
|---|---|
| `facelift-desktop/src/tools/packs.ts` | Pure Logik: mcp.json parsen, Merge, `toolPacks`-Auswahl, Trust-Match (Name+reach), Spec-Mapping (`<pack>__<tool>`, Labels), Sub-Tool-Filter — 16 Tests |
| `facelift-desktop/src/tools/packService.ts` | SDK-Verbindungen pro Account, Trust-Dialog (nativ, 25 s Timeout = Ablehnung), Materialisierung, `reload` (Connect-Option), `killAll` |
| `facelift-desktop/src/tools/desktopTools.ts` | `pack_invoke`-Dispatch (ungated), `desktop-tools:packs:list` (Account-WebView), `desktop-shell:packs:reload` (Shell) |
| `facelift-desktop/src/main.ts` | **Login-Shell-PATH** beim Start (macOS-Finder-Launches erben sonst einen Minimal-PATH) |
| `facelift-bridge/src/views/EditAccountView.vue` | „Reload tool packs" + Status (N server, M tools, K failed) |
| `vance-face/src/platform/desktopAgentTools.ts` | Pack-Tools in EINEM `client-tool-register` mit den 14 Agent-Tools; `inventory()` für den Insights-Inspector (session-los) |
| `vance-face/src/insights/ProjectToolsTab.vue` | „Tool-Inventar dieser App anzeigen": 14 Agent-Tools + Pack-Tools + rote Fehlerzeilen pro gescheitertem Pack |

## Bedienung

1. `~/.vancetope/mcp.json` anlegen (oder den Agenten im Desktop-Chat
   erstellen lassen — `client_file_write`; siehe Creator-Manual).
2. Manage accounts → Edit → **„Reload tool packs"** (verbindet neu;
   Status zeigt die Zähler).
3. Session (neu) binden — die Pack-Tools registrieren mit.
4. Im Agent: `tool_list` zeigt die `<pack>__*`-Familie (deferred);
   z.B. „Take a snapshot with chrome".

## Fallstricke (aus dem Bau gelernt)

- **Finder-PATH:** macOS-Apps aus Finder/Dock bekommen
  `/usr/bin:/bin:…` — `npx`/Homebrew wären unsichtbar; MCP-Spawns und
  `exec_run` scheitern mit ENOENT. Der Main löst den Login-Shell-PATH
  auf (`zsh -l`) — **mit korrektem Quoting**: `execSync('/bin/zsh -l
  -c echo $PATH')` geht durch `/bin/sh`, die äußere Shell expandiert
  `$PATH` ungequotet selbst, zsh echoed einen Leerstring und der Fix
  läuft ins Leere (genau so passiert — der erste Fix war wirkungslos,
  sichtbar erst durch die Pack-Fehleranzeige).
- **Stille Pack-Fehlschläge sind Gift:** Der erste Wurf loggte nur in
  die (bei Finder-Start unsichtbare) Hauptprozess-Konsole. Seit
  `packs.list()` Fehler mitliefert, zeigt das Inventar die Ursache.
- **Log-Buffering:** logback spült verzögert — wer Brain-Logs per Grep
  auf „gerade eben" prüft, sieht phantom-leere Ergebnisse. Für
  Zeitreihen den Flush abwarten oder live tailen.

## Pack-Home pro Projekt (2026-10-12)

Pack-Prozesse laufen mit `HOME`/`cwd` des zum **aktuell selektierten
Projekt** passenden Verzeichnisses — die Face reportet die effektive
Auswahl (`packs.setProject`, Tenant + Projekt), der Main löst
`packHomeByProject["tenant/project"] ?? packHome ?? ~` auf und respawnt
nur bei echter Änderung. Config client-owned
(`tools-config.json`: `packHome` + `packHomeByProject`), UI im
EditAccount (Default + Projektzeilen + native Chooser), Shell-Toggle-
Tooltip zeigt Projekt + Home. **Cache-Pin:** `npm_config_cache` und
`XDG_CACHE_HOME` bleiben auf der echten User-Ebene — sonst würde `npx`
pro Projekt-Home alles neu herunterladen (siehe Fallstricke unten:
das war beim ersten Test exakt der sichtbare Fehler).

**Zusätzlicher Fallstrick:** Ein *nicht existierendes* Pack-Home-Dir
liefert `spawn <command> ENOENT` — der Fehler nennt das Kommando, nicht
das fehlende Verzeichnis. Der Spawn legt das Home deshalb rekursiv an
(best effort).

## Pack-Credentials pro Account (2026-10-12)

Packs loggen sich über Env-Variablen ein: die `mcp.json` **deklariert**
Referenzen (`"env": {"JIRA_TOKEN": "${secret:jira.token}"}`), die App
**verwaltet die Werte** — EditAccount → „Pack credentials", pro Referenz
eine Zeile mit `[Set…]`, Wert landet `safeStorage`-verschlüsselt (Keychain)
im Account-Store, nur der Main liest. Fehlt ein Secret, startet der Pack
nicht mit künftigem 401, sondern mit einem sichtbaren Fehler („waiting
for credential ‚jira.token' — set it in the app"); Inventar und
Reload-Status zeigen ihn. Setzen → Respawn mit dem Wert. Endanwender
sehen keine Syntax und keine Datei. Wieder bewusst abgegrenzt:
`${secret:…}` = Desktop-Account-Store, `${env:NAME}` = Foot-Maschinen-Env,
`{{secret:…}}` = Brain-Settings (nie an Clients).
