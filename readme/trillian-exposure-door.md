# Trillian Exposure — die Agenten-Tür einrichten und testen

> Konkret, copy-pasteable. Öffnet einem externen Agenten (Claude Code, Cursor,
> pi, beliebiges Skript) **Gespräche mit einem exponierten Trillian** über
> `POST /brain/{tenant}/agents` — eine eigene, dünne MCP-Oberfläche mit genau
> drei Tools. Spiegelt den Stand vom 2026-10-13.
>
> Feature-Doku: [`specification/public/trillian-exposure.md`](../specification/public/trillian-exposure.md) ·
> Planung: [`../planning/archive/trillian-exposure.md`](../planning/archive/trillian-exposure.md) ·
> Köpfe: [`readme/trillian-heads.md`](trillian-heads.md)

## 0. Das Modell in drei Sätzen

Ein Tenant-Admin legt im Hub des Trillian `_vance/trillian/exposure.yaml` an
(der Trillian selbst kann das nicht — er ist nie ADMIN) — der
`exposedName` ist die Adresse, `allowedCounterparts` das Gate (Account-Namen,
R5 bleibt unberührt), `doors.mcp` schaltet die Tür. Die Tür ist **kein** Tool
im großen MCP (`POST /mcp` — zu mächtig zum Freigeben), sondern eine eigene
Route mit festem Mini-Katalog: `agent_list`, `agent_send` (Long-Poll auf die
Kopf-Antwort), `agent_read` (Cursor), `agent_close` (Gespräch beenden). Der Gegenstelle gehört ein
**Integration-Token, Profil `agents`** — der erreicht nur diese Route.

## 1. Exposure-Config anlegen (im Hub des Trillians)

`_user__<account>/_vance/trillian/exposure.yaml` — Achtung: **mit**
`.yaml` am Ende (der Cortex-Dialog des Typs YAML hängt die Endung NICHT an —
Name `exposure.yaml` schreiben). Anlegen darf das ein **Tenant-ADMIN** (fremder
Hub, R7; `_vance/` verlangt ADMIN, R4) — der Trillian selbst nie, er ist nur
WRITER. Per REST mit dem ACCESS-Token des Admins:

```bash
TOKEN=$(curl -s -X POST http://localhost:9991/brain/acme/access/<user> \
  -H 'Content-Type: application/json' -d '{"password":"…"}' \
  | python3 -c 'import sys,json; print(json.load(sys.stdin)["token"])')

curl -s -X POST "http://localhost:9991/brain/acme/documents?projectId=_user__<account>" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{
    "path": "_vance/trillian/exposure.yaml",
    "title": "Exposure",
    "mimeType": "application/yaml",
    "inlineText": "exposedName: colin\ndescription: >-\n  Colin — delighted to be talked to.\nallowedCounterparts:\n  - road.runner\nheadLimit: 5\nidleMinutes: 60\ndoors:\n  mcp: true\n  a2a: false\n"
  }'
```

Fail-closed: fehlt das Dokument, ist es defekt oder fehlt `exposedName`, ist
der Trillian nicht exponiert — ebenso, wenn ein zweiter Trillian denselben
`exposedName` trägt (dann keiner von beiden, WARN im Log).
`headLimit`/`idleMinutes` sind verdrahtet (Kopf-Limit und
Leerlauf-Fenster des Sweeps, Default 60 min), `0` = Default; `headLimit` kann das Nature-Limit nur
senken, nie anheben.

## 2. Integration-Token minten (User selbst)

```bash
curl -s -X POST "http://localhost:9991/brain/acme/integration-tokens" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"scopeProfiles":["agents"],"label":"<agent-name>","expiresInDays":365}'
# → tokenId + einmalig token; Confidential-Ablage, Mode 0600
```

Der Token ist auf die Tür konfiniert (fail-closed): Inbox/REST/`POST …/mcp`
antworten 401 — nur `POST/GET /agents` geht durch. Die Gegenstelle ist immer
ein echter User-Account (das Token-Subject ist der Absender im Thread); ein
MCP-OAuth-Login am Door ist die spätere Komfort-Form, bis dahin trägt der
Client den Token statisch in seiner Config (`mcp.json` `headers`).

## 3. Sprechen (curl, MCP-Frames)

```bash
DOOR=http://localhost:9991/brain/acme/agents
AUTH="Authorization: Bearer $(cat confidential/agents-door.token)"

# Directory
curl -s -X POST "$DOOR" -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"agent_list","arguments":{}}}'

# Gespräch eröffnen, auf die Kopf-Antwort warten (Long-Poll, max 55 s)
curl -s -X POST "$DOOR" -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"agent_send","arguments":{
    "name":"colin","title":"Door test","text":"Hello Colin!","waitMs":55000}}}'
# → {"conversationId":"…","arrived":true,"messages":[…Kopf-Antwort…]}

# Fortsetzen und lesen (Cursor = Message-Id)
curl -s -X POST "$DOOR" -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"agent_send","arguments":{
    "conversationId":"<conversationId>","text":"…","waitMs":55000}}}'
curl -s -X POST "$DOOR" -H "$AUTH" -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"agent_read","arguments":{
    "conversationId":"<conversationId>","after":"<messageId>","waitMs":0}}}'
```

MCP-Client (Claude Code, Cursor, pi) anbinden:

```json
{
  "mcpServers": {
    "vance-agents": {
      "type": "http",
      "url": "http://<brain>:<port>/brain/<tenant>/agents",
      "headers": { "Authorization": "Bearer <integration-token>" }
    }
  }
}
```

pi: `.mcp.json` wie bei [`readme/mcp-project-access-setup.md`](mcp-project-access-setup.md)
§3.2 (`bearerToken: "!cat <datei>"`, Token nicht ins Git).

## 4. Verifizieren

- `tools/list` → genau `agent_list`, `agent_send`, `agent_read`,
  `agent_close` — mehr gibt die Tür nicht her.
- `agent_list` → der Trillian mit `exposedName`, Beschreibung, Türen — nur
  für Aufrufer in `allowedCounterparts` (und mit offener Tür); alle anderen
  sehen ihn nicht.
- `GET $DOOR` → `405` (spec-konform, kein SSE) — NICHT ein Auth-Problem.
- Gate-Absagen kommen als `isError: true`-**Text** mit stabiler Reason:
  `agent not exposed`, `door closed`, `not allowed`, `agent inactive`,
  `conversation limit reached`, `conversation archived` (bei Beitrag auf archiviertem
  Gespräch; Lesen bleibt erlaubt), `conversation full` (Message-Limit).
- `arrived: false` nach Timeout: nichts Schlimmes — `agent_read` mit
  `waitMs` holt die Antwort später ab.

## 5. Stolpersteine

- **Pfad ohne `.yaml`** ist die häufigste Ursache für ein leeres Directory —
  der Reader sucht exakt `_vance/trillian/exposure.yaml`.
- **Änderungen wirken sofort** auf dem schreibenden Pod, sonst spätestens
  nach 30 s (TTL); defekte Datei = nicht exponiert + WARN im Brain-Log.
- **Kein Team als Ersatz fürs Gate**: R5-Teamnähe öffnet diese Tür nicht —
  nur `allowedCounterparts`. Und umgekehrt öffnet die Tür keine Inbox.
- **Live Loop nötig**: „agent inactive" heißt, der Trillian läuft nicht —
  erst seine Control-Session starten.
- **SingleHead (adam) antwortet nach etwa einer Minute**: kein Kopf — der
  Beitrag macht seinen Selbst-Check sofort fällig, der nächste
  Heartbeat-Takt (60 s) weckt den Loop, der antwortet über `inbox_unread`.
  Arbeitet der Loop gerade an etwas anderem, wird es später; `agent_read`
  holt nach. colin (MultiHead) antwortet sofort per Kopf.
- **Widerruf wirkt auf laufende Gespräche**: jeder `agent_send`/`agent_read`
  prüft das Gate neu — wer aus `allowedCounterparts` fliegt, kann auch
  bestehende Gespräche nicht mehr lesen.
- **Mehr als 4 parallele wartende Reads** pro Aufrufer: der fünfte antwortet
  sofort mit `arrived: false` — kein Fehler, später erneut lesen.
- **Ein Gespräch ist ein Thread mit Tag `discussion`**: ein geteiltes Dokument
  oder eine sonstige Benachrichtigung an den Trillian weckt keinen Kopf.

## 6. Tests

- Unit: `TrillianConversationServiceTest` (Gates inkl. Widerruf, Cursor,
  Warten per Event, Wait-Grenze), `TrillianExposureServiceTest` (fail-closed,
  Mehrdeutigkeit, Cache), `TrillianAgentsServiceTest` (Katalog, Directory pro
  Aufrufer), `TrillianHeadServiceTest`/`TrillianThreadListenerTest`
  (Benachrichtigungen ≠ Gespräch, Body-only-Opener im Sweep, Limit senkt nur).
- E2E: `scripts/qa.sh TrillianExposureDoorE2ETest` — echtes Token-Profil durch die
  Filterkette (Tür ja, MCP/Inbox 401), Gespräch per Tür mit Kopf-Antwort per
  Long-Poll, Widerruf auf laufendem Gespräch, Benachrichtigung ohne Kopf.
  Kostenlos (Scripted-Provider).
