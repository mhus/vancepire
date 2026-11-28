# Jira-Anbindung via REST — Setup-Cookbook

> Konkret, copy-pasteable, durchlauffähig in ~15 Minuten. Spiegelt
> den **produktiv funktionierenden** Stand wider (Stand 2026-05-19):
> Atlassian's gehosteter Remote MCP geht nicht mit selbst-registrierten
> 3LO-Apps (siehe `jira-via-atlassian-mcp.md`),
> die direkte REST-API funktioniert tadellos.
>
> Nach DB-Reset einfach diese Schritte nochmal ausführen. Oder das
> Jira-Kit installieren (siehe §6 unten) — dann sind §3+§4 schon erledigt.

## 1. Voraussetzungen

- Brain läuft auf `:9990`, Web-UI auf `:9900` (siehe `deployment/local/`)
- Du hast Tenant-Admin-Rechte in deinem Atlassian-Cloud-Workspace
- Mongo + Brain sind frisch oder dein Atlassian-Setup ist mit DB-Reset weg

## 2. Atlassian-App registrieren (einmalig, überlebt DB-Reset)

1. Browser → https://developer.atlassian.com/console/myapps/
2. **Create → OAuth 2.0 integration**, Name z.B. `vance-<dein-name>`
3. Linkes Menü → **Permissions**:
   - **Add → Jira API** → „Configure" → folgende Scopes aktivieren:
     - `read:jira-work`
     - `read:jira-user`
     - `write:jira-work` (für Issue-Erstellung/Edit)
   - **Add → User identity API** → „Configure" → aktivieren:
     - `read:me`
     - `read:account`
4. Linkes Menü → **Authorization** → OAuth 2.0 (3LO) → „Configure":
   - **Callback URL**: `http://localhost:9900/brain/acme/oauth-client/atlassian/callback`
     (für Production: `https://<dein-host>/brain/<tenant>/oauth-client/atlassian/callback`)
5. Linkes Menü → **Settings**: `clientId` und `client secret` notieren.

**clientId** ist nicht-geheim (öffentlich in URLs sichtbar). **client secret**
ist geheim (geht gleich in eine Tenant-Setting in Vance).

## 3. OAuth-Provider in Vance konfigurieren

Login holen, dann Provider-Config + Secret per Admin-API anlegen:

```bash
JWT=$(curl -s -X POST http://localhost:9990/brain/acme/access/wile.coyote \
    -H "Content-Type: application/json" \
    -d '{"password":"acme-rocket"}' \
  | python3 -c "import sys,json; print(json.load(sys.stdin)['token'])")

# Provider-YAML (Scopes match what we registered above)
YAML='type: atlassian
clientId: <DEINE-CLIENT-ID-AUS-DEM-CONSOLE>
authorizeUrl: https://auth.atlassian.com/authorize
tokenUrl: https://auth.atlassian.com/oauth/token
scopes:
  - read:jira-work
  - read:jira-user
  - write:jira-work
  - read:me
  - read:account
  - offline_access
extra:
  usePkce: true
'

# Secret aus ~/tmp/key.txt (nicht in die Shell-History leaken).
# Falls die Datei nicht existiert: irgendwo mit `vim ~/tmp/key.txt` reinpasten.
python3 - "$YAML" <<'PY' > /tmp/atl-prov.json
import json, os, sys
with open(os.path.expanduser("~/tmp/key.txt")) as f:
    secret = f.read().strip()
print(json.dumps({"yaml": sys.argv[1], "clientSecret": secret}))
PY

curl -s -X PUT "http://localhost:9990/brain/acme/admin/oauth-client/providers/atlassian" \
    -H "Authorization: Bearer $JWT" -H "Content-Type: application/json" \
    --data-binary @/tmp/atl-prov.json \
  | python3 -c "import sys,json; d=json.load(sys.stdin); print('hasClientSecret:', d['hasClientSecret'])"
rm /tmp/atl-prov.json
```

Erwarteter Output: `hasClientSecret: True`.

## 4. Jira-REST-ServerTool anlegen

```bash
cat > /tmp/jira-rest.json <<'JSON'
{
  "type": "rest_api",
  "description": "Atlassian Jira via REST API. Works with our OAuth 3LO token — no Rovo / MCP. cloudId auto-injected.",
  "parameters": {
    "specUrl": "https://dac-static.atlassian.com/cloud/jira/platform/swagger-v3.v3.json",
    "baseUrl": "https://api.atlassian.com/ex/jira/{{secret:user:oauth.atlassian.cloud_id}}",
    "auth": {
      "type": "bearer",
      "token": "{{secret:user:oauth.atlassian.access_token}}"
    },
    "include": [
      "getCurrentUser",
      "searchAndReconsileIssuesUsingJqlPost",
      "getIssue",
      "createIssue",
      "editIssue",
      "addComment",
      "searchProjects"
    ],
    "labelOverrides": {
      "searchAndReconsileIssuesUsingJqlPost": ["read-only"]
    },
    "timeoutSeconds": 30
  },
  "labels": ["jira", "atlassian", "rest"],
  "enabled": true,
  "primary": false,
  "defaultDeferred": false,
  "disabledSubTools": [],
  "promptHint": "## Jira (REST API)\n\nAn Atlassian Jira workspace is connected via the REST API (NOT MCP). Tools available:\n\n- `jira_rest__getCurrentUser` — your own Atlassian user (no params)\n- `jira_rest__searchAndReconsileIssuesUsingJqlPost` — JQL search via POST. Body: `{\"jql\":\"...\",\"fields\":[\"summary\",\"status\",\"assignee\"]}`. To list a user's open tickets: `jql='assignee = currentUser() AND statusCategory != Done'`\n- `jira_rest__getIssue` — single issue. Path-param: `issueIdOrKey`\n- `jira_rest__createIssue` — Body: `{\"fields\":{\"project\":{\"key\":\"...\"},\"summary\":\"...\",\"issuetype\":{\"name\":\"Task\"}}}`\n- `jira_rest__editIssue` — Body: `{\"fields\":{...}}`, Path-param: `issueIdOrKey`\n- `jira_rest__addComment` — Body: `{\"body\":\"...\"}`, Path-param: `issueIdOrKey`\n- `jira_rest__searchProjects` — list visible Jira projects\n\nThe cloudId is auto-injected into the URL — do NOT include it in body params."
}
JSON

curl -s -X PUT "http://localhost:9990/brain/acme/admin/projects/_tenant/server-tools/jira_rest" \
    -H "Authorization: Bearer $JWT" -H "Content-Type: application/json" \
    --data-binary @/tmp/jira-rest.json \
  | python3 -c "import sys,json; d=json.load(sys.stdin); print('enabled:', d['enabled'], 'labelOverrides:', d['parameters'].get('labelOverrides'))"
rm /tmp/jira-rest.json
```

Erwarteter Output: `enabled: True labelOverrides: {'searchAndReconsileIssuesUsingJqlPost': ['read-only']}`.

## 5. User verbindet sein Atlassian-Konto

Im Browser:

1. http://localhost:9900 → Login als wile.coyote / acme-rocket
2. http://localhost:9900/connected-accounts.html → bei **atlassian** „Connect"
3. Atlassian-Consent-Screen prüft die Scopes (alle sechs müssen aufgelistet sein), bestätigen
4. Du landest zurück in Vance, atlassian zeigt „connected"

Im Hintergrund: Brain dekodiert das Token, schreibt es als PASSWORD-Setting,
ruft Atlassian's `accessible-resources`-Endpoint, persistiert
`cloud_id` + `site_url` als STRING-Settings.

## 6. Test

Frischer Chat, Frage:

> „zeig mir meine offenen Jira-Tickets"

Modell soll `tool_list(prefix="jira")` → `invoke_tool({name:"jira_rest__searchAndReconsileIssuesUsingJqlPost", params:{jql:"assignee = currentUser() AND statusCategory != Done"}})` rufen. Antwort sind deine Issues.

## 7. Alternative: Kit installieren statt §3+§4 manuell

Statt der zwei `curl`-Blöcke oben: das `vance-kits/tools/jira` Kit
installieren — das legt OAuth-Provider-YAML + Server-Tool-YAML als
Documents an (mit `clientId: REPLACE_ME_AFTER_INSTALL`).
clientSecret + clientId musst du danach noch ein-pflegen, das Kit
enthält keine Geheimnisse:

```bash
# Im Web-UI: Settings → Kits → "Apply" → URL: <vance-kits-repo>/tools/jira
# Oder per CLI (Eddie chat):
# > install kit tools/jira from <vance-kits-repo>
```

Das Kit ist `artifact: true` — kein Kit-Manifest wird im Projekt hinterlegt,
keine `update`/`export`-Fähigkeit. Reiner Content-Drop. Nach dem Apply:

```bash
# Real clientId in das angelegte oauth/atlassian.yaml einpflegen
# (oder einfach Schritt §3 oben nochmal laufen lassen — der überschreibt
# das Document und setzt das Secret).
```

## 8. Troubleshooting

| Symptom | Ursache | Fix |
|---|---|---|
| `init` returned 412 „no client secret" | clientSecret nicht gesetzt | §3 nochmal — secret-Datei muss vorhanden sein |
| Callback führt zu „404 Page not found" | Vite läuft nicht | `cd repos/vance/client && pnpm --filter @vance/vance-face dev` |
| Atlassian-Consent zeigt weniger Scopes als erwartet | Im Console "Configure" einer Permission vergessen | §2.3 + §2.4 — jede Permission braucht "Configure" mit den Scopes |
| Tool-Call → HTTP 401 | Token abgelaufen + Refresh fehlgeschlagen | Disconnect + Connect erneut |
| Modell sagt „kann keine Suche machen" | `searchAndReconsileIssuesUsingJqlPost` ist deferred | `labelOverrides`-Block fehlt — §4 nochmal mit dem vollen JSON |
| Tool-Call → leere Liste obwohl Issues vorhanden | falsche `cloudId` (Multi-Site-User) | Mongo: `db.settings.find({key:"oauth.atlassian.cloud_id"})` — prüfen ob's die richtige Site ist; ggf. site_url als `cloudId` versuchen |

## 9. Was wäre der Aufwand für andere OAuth-REST-APIs?

Mit der vorhandenen Infrastruktur (OAuth-Provider-Framework +
`rest_api`-Factory + baseUrl-Templating):

| Service | Aufwand | Hauptstolperstein |
|---|---|---|
| GitHub | ~15 Min | Github's OpenAPI-Spec ist 18 MB — `include`-Liste sorgfältig wählen |
| Slack | ~20 Min | Slack hat keine offizielle OpenAPI — entweder community spec oder inline mini-spec für die wichtigsten Calls |
| Google Workspace | ~20 Min | Spec pro Subservice (Drive, Calendar, Gmail) — jeweils eigener Pack |
| Microsoft Graph | ~30 Min | Spec ist riesig (>30 MB), aber gut strukturiert |
| Linear / Notion / etc. | ~15 Min | OpenAPI ist meist da, OAuth-Flow standardkonform |

Der Workflow ist immer der gleiche: OAuth-Provider in Vance konfigurieren,
`oauth/<provider>.yaml` mit den richtigen Scopes, REST-Tool mit
`specUrl`/`baseUrl`/`auth.token={{secret:user:oauth.<provider>.access_token}}`.
