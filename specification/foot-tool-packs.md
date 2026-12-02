# Foot Tool Packs — zwei Ebenen, eine Auswahl, ein Trust-Gate

> Wie `vance-foot` MCP-Server und REST-APIs als Client-Tools lädt: Definitionen aus dem globalen **und** dem projekt-lokalen `.vancetope`, Auswahl über `.vancetope/config.yaml`, Zustimmungspflicht für Packs, die aus dem Arbeitsverzeichnis kommen.

## 1. Was ein Pack ist

Ein **Tool Pack** ist eine JSON-Datei, die eine Tool-Familie beschreibt, die foot dem Brain als Client-Tools anbietet. Zwei Typen:

| `type` | Bedeutung |
|--------|-----------|
| `mcp_server` | MCP-Server, entweder als Subprozess (`transport: stdio`) oder über HTTP (`transport: http`) |
| `rest_api` | OpenAPI-Spec → ein Tool pro Operation |

Die Sub-Tools erscheinen als `<pack>__<subtool>` (`chrome__take_snapshot`). Labels aus der Pack-Datei plus automatisch `mcp`, `mcp:<pack>`, `side-effect` — damit adressieren Recipes eine Capability statt generierter Namen (siehe [recipes.md](recipes.md) §6.2).

```json
{
  "name": "chrome",
  "type": "mcp_server",
  "labels": ["browser"],
  "parameters": {
    "transport": "stdio",
    "command": ["npx", "-y", "chrome-devtools-mcp@latest"]
  }
}
```

## 2. Zwei Ebenen

Pack-Definitionen werden aus **zwei** Verzeichnissen gelesen — dasselbe Dateiformat in beiden, eine Pack-Datei ist ohne Umschreiben zwischen ihnen kopierbar:

| Ebene | Ort | Herkunft |
|-------|-----|----------|
| **global** | `$VANCE_HOME/foot-tools/` bzw. `~/.vancetope/foot-tools/` | die eigene Werkzeugkiste des Nutzers |
| **projekt** | `./.vancetope/foot-tools/` | kommt mit dem Arbeitsverzeichnis (also ggf. aus einem geklonten Repo) |

**Merge-Regel:** Union über den Pack-**Namen**, das Projekt gewinnt. Ein Projekt kann damit

- eigene Packs beisteuern (Name kommt global nicht vor),
- einen globalen Pack umlenken (gleicher Name, andere `parameters`),
- einen globalen Pack lokal stilllegen (gleicher Name + `"enabled": false`),

ohne dass die anderen globalen Packs verloren gehen. Fehlt `./.vancetope/foot-tools/`, verhält sich foot exakt wie vorher.

Bewusst **anders** als die übrige `.vancetope`-Auflösung: `access.yaml`, `project.eddie.yaml`, `config.yaml` und die Session-Anchors folgen „Projekt **statt** global" (`VancePaths.activeDir()`). Für Packs ist Addition richtig — wer in einem Projekt einen eigenen MCP-Server ergänzt, will seine globalen Packs nicht verlieren.

`--no-local` schaltet die Projekt-Ebene für den ganzen Lauf ab; dann zählt nur die globale.

Die Spring-Property `vance.foot.tools.dir` ersetzt genau die **globale** Ebene (Testpfad), die Projekt-Ebene bleibt davon unberührt.

## 3. Auswahl über `.vancetope/config.yaml`

`config.yaml` steuert, **welche** Packs in diesem Projekt aktiv sind — sie definiert keine. Definition und Auswahl bleiben getrennt, damit die Datei kein zweites Pack-Format wird:

```yaml
toolPacks:
  enabled: true          # false = in diesem Projekt gar keine Packs
  packs: [chrome]        # Allow-List; fehlt/leer = alle gefundenen
  disabledPacks: [jira]  # Deny-List, wird nach packs angewendet
```

Jedes Feld ist einzeln optional: ein fehlender Block — oder ein fehlendes Feld im Block — bedeutet „nicht steuern", nicht „auf leer steuern". Wer nur `enabled: false` setzt, löscht damit keine Allow-List. Namen werden **exakt** verglichen; ein Pack-Name ist der Namespace-Prefix seiner Sub-Tools, Prefix-Matching wäre ein Footgun.

Reihenfolge der drei Filter vor dem Materialisieren: `enabled` der Pack-Datei → `toolPacks:`-Auswahl → Trust-Gate (§4).

## 4. Trust-Gate für Projekt-Packs

Eine Pack-Definition enthält eine **Kommandozeile**, die foot startet (`npx -y chrome-devtools-mcp@latest`), oder einen Endpoint, an den Tool-Traffic geht. Solange Packs nur aus dem Home kommen, hat der Nutzer sie selbst geschrieben. Eine Definition auf der Projekt-Ebene ist dagegen Inhalt des Arbeitsverzeichnisses: `git clone` + `vancetope` würde ausführen, was der Repo-Autor dort hinterlegt hat — und zwar **vor** jedem Sandbox-Gate, denn die [Foot-Sandbox](foot-sandbox.md) prüft brain-getriebene `client_exec_run`/`client_file_*`-Aufrufe, nicht das Materialisieren eines Packs.

Deshalb fragt jeder Projekt-Pack einmal:

```
Project tool pack 'chrome' from /Users/me/src/repo/.vancetope/foot-tools/chrome.json
  wants to run: npx -y chrome-devtools-mcp@latest
Load it? [1] once  [2] always for this project  [3] no ›
```

- **Globale Packs fragen nie.**
- **„always"** landet in `<globales .vancetope>/trusted-packs.yaml` — nie im Projekt, sonst könnte sich das Repo selbst autorisieren.
- Ein Eintrag matcht auf **Name + gestartetes Kommando/Endpoint**. Tauscht das Repo später das Kommando, greift die Zustimmung nicht mehr und es wird erneut gefragt.
- Ohne interaktives Terminal (Daemon, `--no-ui`, `--skill`-One-Shot, Dumb-Terminal) gibt es niemanden zu fragen: der Pack wird **nicht** geladen, mit einer WARN-Zeile. Stilles Laden wäre genau im Zweifelsfall die falsche Voreinstellung. Wer ihn dort braucht, verschiebt ihn ins globale `foot-tools/`.
- Timeout (25 s) und unklare Antwort zählen als Ablehnung.

```yaml
# ~/.vancetope/trusted-packs.yaml
trustedPacks:
  /Users/me/src/repo:
    - name: chrome
      reach: npx -y chrome-devtools-mcp@latest
```

## 5. Ladezeitpunkt

Der Boot-Load läuft asynchron auf einem Daemon-Thread, **angestoßen aus `VanceFootCommand`** — nicht aus einem `@PostConstruct`. Alles, wovon er abhängt, steht erst im Command-Startup fest: `--no-local` (zählt die Projekt-Ebene?), die `toolPacks:`-Auswahl aus `config.yaml`, und ob dieser Lauf ein Terminal für die Rückfrage haben wird. Ein Bean-Init-Hook würde mit allen drei um die Wette laufen.

Zwei Konsequenzen:

- `--no-tools` überspringt das Laden komplett. Vorher wurden die MCP-Subprozesse trotzdem gestartet und nur die Registrierung unterdrückt.
- Die Rückfrage kann warten, bis die REPL steht (begrenzt), weil der Ladethread vor `ChatRepl.run()` startet.

`/tools reload` fährt denselben Pfad synchron: bereits zugestimmte Packs fragen nicht erneut.

## 6. Was v1 nicht macht

- **Keine Pack-Definitionen in `config.yaml`.** Definitionen bleiben Dateien; die YAML steuert nur Auswahl.
- **Kein Vertrauens-Downgrade pro Sub-Tool.** Zustimmung gilt für den Pack, nicht für einzelne Sub-Tools (`disabledSubTools` in der Pack-Datei bleibt die Stellschraube).
- **Kein Prompt über die REST-Debug-Schnittstelle.** `--rest-api` ohne PTY zählt als „nicht fragbar" → Projekt-Packs werden abgelehnt.
- **Kein Widerruf-Kommando.** Zustimmung zurücknehmen heißt: Zeile aus `trusted-packs.yaml` löschen.

## 7. Der zweite Pack-Host: die Desktop-App

Die Facelift-Desktop-App (Vancetope) lädt MCP-Server mit **denselben
Nutzerverträgen** (zwei Ebenen, Auswahl über `config.yaml`,
Trust-Pflicht für Projekt-Packs), aber einem anderen Dateiformat und
einer anderen Ablage: **eine** `~/.vancetope/mcp.json` (`mcpServers`-Map)
statt Einzel-Pack-Dateien, Projekt-Ebene am Account-Workdir
(`<workdir>/.vancetope/mcp.json`), Trust per nativem Dialog statt REPL,
`trusted-packs.yaml` pro Account statt global. Siehe
[desktop-agent-tools](desktop-agent-tools.md) §12. Die Foot liest ihre
klassischen Verzeichnisse unverändert weiter; das gemeinsame Lesen der
mcp.json ist Roadmap.
