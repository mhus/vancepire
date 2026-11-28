# MCP Project Access — Zugang einrichten und einen Client (pi) anbinden

> Konkret, copy-pasteable. Öffnet einem externen Agenten (Claude Code, Cursor,
> pi, beliebiger MCP-Host) **reglementierten Zugriff auf die Dokumente eines
> Projekts** über `POST /brain/{tenant}/mcp/{project}`. Spiegelt den Stand vom
> 2026-10-08.
>
> Feature-Doku: [`readme/mcp-project-access.md`](mcp-project-access.md) ·
> Planung: `planning/archive/mcp-project-access.md` ·
> Gegenstück (globaler MCP, volle Tool-Fläche):
> `mcp-server-setup.md`.

## 0. Das Modell in drei Sätzen

Die projektscharfe Route bietet eine **feste `doc_*`-Tool-Liste** (nur Dokumente:
lesen, listen, greppen; `rw` zusätzlich schreiben) und wird pro Projekt durch
`_vance/config/mcp-access.yaml` reglementiert — `ro`/`rw`, Pfad-Präfixe,
Einträge pro Token. Fail-closed: fehlt die Datei oder matched kein Eintrag,
ist **alles dicht**; die Config ist eine Engung, nie eine Weitung (Schreiben
braucht zusätzlich die echten WRITE-Rechte des Accounts; `_vance/` ist nie
schreibbar). Der Agent authentifiziert sich mit einem **Integration-Token,
Profil `mcp-project`**, projekt-gepinnt — dieser Token erreicht *nur* diese
Route, nicht den globalen MCP.

## 1. Config-Dokument anlegen (Projekt-Admin)

`_vance/config/mcp-access.yaml` **im Zielprojekt** — per Web-UI/Cortex, oder
per REST mit dem eigenen ACCESS-Token (24 h):

```bash
# Login → Token (Beispiel-Tenant acme, User wile.coyote):
TOKEN=$(curl -s -X POST http://localhost:9991/brain/acme/access/wile.coyote \
  -H 'Content-Type: application/json' -d '{"password":"…"}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["token"])')

# Config-Dokument anlegen:
curl -s -X POST "http://localhost:9991/brain/acme/documents?projectId=<projekt>" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{
    "path": "_vance/config/mcp-access.yaml",
    "title": "MCP project access: <projekt>",
    "inlineText": "default: deny\naccess:\n  - name: coding-agent\n    mode: rw\n    capabilities: [doc]\n    paths: [\"specs/\"]\n  - name: humans\n    mode: ro\n    capabilities: [doc, workflow]\n"
  }'
```

```yaml
default: deny          # einziger erlaubter Wert — dokumentiert die Intent
access:
  - name: coding-agent        # Menschen-Name der Regel (Logs/Fehler)
    token: "<integration-token-id>"   # optional: gilt NUR für dieses Credential
    mode: rw                  # ro | rw
    capabilities: [doc]       # Pflicht: doc | workflow — ohne gibt der Eintrag NICHTS frei
    paths: ["specs/"]         # Präfixe für doc ohne führenden '/'; leer = ganzes Projekt
```

Regeln, die man kennen sollte:

- **`capabilities` ist Pflicht** und hat keinen Default: ein Eintrag ohne
  (fehlend oder `[]`) trifft seine Aufrufer, gibt aber kein Tool frei —
  `tools/list` ist leer, OAuth-Consent verweigert. **Alte Configs aus der Zeit
  vor `capabilities` müssen einmal ergänzt werden** (meist `capabilities: [doc]`).
  Unbekannte Namen sind ein Ladefehler (deny), `workflow` zusammen mit `paths`
  ebenfalls.
- **`file` und `exec`** (Workspace-Dateien und -Befehle) brauchen `dirs: [<RootDir>, …]` —
  die Namen der Workspace-Verzeichnisse, die der Eintrag benutzen darf; `dirName` ist bei
  jedem Aufruf Pflicht und muss dort stehen. `exec` zusätzlich nur mit `mode: rw` und mit
  `token:` oder `users:` (nie für „jeden"). Beide verlangen `Project EXECUTE`; der
  Shooty-Guard greift auf dieser prozess-losen Tür nicht. Beispiel:
  ```yaml
  - name: ci-agent
    token: "<integration-token-id>"
    mode: rw
    capabilities: [file, exec]
    dirs: [build]
  ```
- **First-match-wins** in Dokumentreihenfolge — token-gepinnte Einträge
  **nach oben**, die letzte Entry ohne `token` ist der Catch-all für Menschen.
- `token` ist die **Token-Id** (`jti`, aus der Mint-Antwort bzw.
  `GET /brain/{tenant}/integration-tokens`) — **niemals** der geheime
  Token-Wert (der wird nie gespeichert und matcht hier auch nie).
- `_tenant`-Fallback: fehlt die Datei im Projekt, greift die aus dem
  System-Projekt — ein Operator kann alle Projekte eines Tenanten
  vorregulieren.
- Änderungen wirken sofort (Event-Invalidierung; spätestens 30 s TTL).
- Defekte Datei = deny + WARN-Log im Brain, nie 5xx.

## 2. Integration-Token minten (User selbst)

Minten ist ein Credential-Akt auf der **eigenen** menschlichen Fläche — mit
dem eigenen ACCESS-Token, auf ein Projekt mit WRITE-Recht gepinnt:

```bash
curl -s -X POST "http://localhost:9991/brain/acme/integration-tokens" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"scopeProfiles":["mcp-project"],"projectId":"<projekt>",
       "label":"<agent-name>","expiresInDays":365}'
```

Die Antwort trägt `tokenId` (für die Config-Entry) und **einmalig** den
`token`-Wert (für den Client). Widerruf: `DELETE …/integration-tokens/{tokenId}`
— die gepinnte Config-Entry kann stehenbleiben, sie matcht danach nie wieder.

## 3. Client anbinden

### 3.1 Generischer MCP-Host (Claude Code, Cursor, …)

```json
{
  "mcpServers": {
    "vance-<projekt>": {
      "type": "http",
      "url": "http://<brain>:<port>/brain/<tenant>/mcp/<projekt>",
      "headers": { "Authorization": "Bearer <integration-token>" }
    }
  }
}
```

### 3.2 pi (`pi-mcp-adapter`)

pi (mit installiertem `pi-mcp-adapter`) liest **`.mcp.json` im Projekt-Root**
(geteilt, landet im Git — deshalb **kein Secret in die Datei**) und
`.pi/mcp.json` als projekt-lokale Override-Schicht. Statischer Bearer ohne
Secret im File und ohne Shell-Env-Zwang: `auth: "bearer"` +
`bearerToken: "!cat <datei>"` — der Adapter führt den Befehl beim Verbinden
aus (≤ 10 s, stdout = Token). Das hier im Workbench aktive Beispiel
(`.mcp.json`, Token liegt als `confidential/mcp-instant-hole.token`, Mode
`0600`, git-ignoriert):

```json
{
  "mcpServers": {
    "vance-instant-hole": {
      "type": "http",
      "url": "http://localhost:9991/brain/acme/mcp/instant-hole",
      "auth": "bearer",
      "bearerToken": "!cat confidential/mcp-instant-hole.token",
      "directTools": false,
      "lifecycle": "lazy"
    }
  }
}
```

Alternativen: `"bearerTokenEnv": "VANCE_MCP_TOKEN"` (Token als Shell-Env) oder
`"bearerTokenStore": true` + `pi-mcp-adapter token set <server>` (macOS
Keychain). Nach dem Anlegen/Ändern: `pi` neu starten bzw. `/reload`, dann
`/mcp` zeigt den Server und sein Tool-Inventar.

## 4. Verifizieren

```bash
curl -s -X POST "http://localhost:9991/brain/acme/mcp/<projekt>" \
  -H "Authorization: Bearer <integration-token>" -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'
```

- **5 Tools** (`doc_read`, `doc_read_lines`, `doc_list_in_folder`,
  `doc_list_folders`, `doc_grep_path`) → Entry matched mit `mode: ro`,
  `capabilities: [doc]`.
- **11 Tools** (zusätzlich `doc_write`, `doc_edit`, `doc_replace_lines`,
  `doc_move`, `doc_copy`, `doc_delete`) → `rw`.
- Mit `capabilities: [file]` `runner_file_read/list/find/grep/head_tail/count` (`ro`) bzw. zusätzlich
  `runner_file_write/edit` (`rw`), mit `[exec]` `runner_exec_run/status/tail/stat/check/kill` — jeweils nur
  in den Verzeichnissen aus `dirs`.
- Mit `capabilities: [workflow]` kommen `workflow_list`, `workflow_get`,
  `workflow_runs`, `workflow_run_get` (`ro`) bzw. zusätzlich `workflow_start`,
  `workflow_control`, `workflow_breakpoints`, `workflow_simulate`,
  `workflow_restart` (`rw`) — nur auf einem Brain mit `vance.services.magrathea`.
- **Leere Liste** → kein Eintrag gematcht (Config prüfen, Token-Id?) **oder** der
  Eintrag hat keine `capabilities`.
- Ein Pfad außerhalb der Präfixe muss als `isError: true`-**Text** antworten
  ("outside the prefixes …"), nicht als 5xx — genau so soll es sein.

## 5. Stolpersteine

- **`id`-Adressierung geht nicht**: die Fläche nimmt nur `path`-Argumente
  (bewusst — `doc_read` by id prüft nur den Tenant).
- **`projectId`-Argument** muss fehlen oder dem Routen-Projekt entsprechen.
- **Listing-Tools ohne `pathPrefix`** werden abgelehnt, sobald die Entry
  Pfad-Präfixe hat — der Agent muss seinen Scope explizit nennen.
- **`_vance/` ist nie schreibbar** — auch nicht mit `paths: []` und ADMIN.
- **`rw` + READ-only-Account**: Config erlaubt es, der Document-Schreibpfad
  nicht — der Agent sieht einen sauberen Permission-Fehler. Beabsichtigt
  (Schnitt, nie Vereinigung).
- **Token abgelaufen** (Default 90 Tage, Max 365): neu minten, Id in der
  Config-Entry ersetzen. Neu minten ist günstiger als verlängern — der
  alte ist sofort tot.
