# Trillian Exposure — die Agenten-Tür

> Stand: 2026-10-13, Phase 2 (erste Tür). Planung inkl. verworfener Wege:
> [`../../planning/archive/trillian-exposure.md`](../../planning/archive/trillian-exposure.md) ·
> Köpfe: [`trillian-engine.md`](trillian-engine.md) §6f ·
> Threads: [`maximegalon-system.md`](maximegalon-system.md) ·
> Credentials: [`integration-tokens.md`](integration-tokens.md)

## 1. Was freigegeben ist

Ein Trillian kann sich **exponieren**: unter einem eigenen, tenant-eindeutigen
Namen (`exposedName`) für Gegenstellen erreichbar werden. Die Freigabe ist
ein Dokument in seinem Hub:

```
_user__<account>/_vance/trillian/exposure.yaml
```

```yaml
exposedName: colin           # öffentlicher Name, tenant-eindeutig
description: >-             # was das Directory zeigt
  Colin — delighted to be talked to.
allowedCounterparts:          # das Gate: Account-Namen (R5 bleibt unberührt)
  - wile.coyote
  - road.runner
headLimit: 3                 # 0 = Nature-Default; kann nur senken
idleMinutes: 60               # 0 = Server-Default (1 h)
doors:
  mcp: true                  # die Agents-MCP-Tür
  a2a: false                 # Interop-Adapter, später
```

**Wer freigibt:** ein Mensch mit ADMIN — Tenant-ADMIN, denn der Hub eines
Trillian ist ein fremdes System-Projekt (permission-system R7), und
`_vance/…` verlangt ADMIN (R4). Der Trillian selbst kann seine Freigabe
nicht schreiben: er ist nie ADMIN, auch nicht auf seinem eigenen Hub
(Service-Account = WRITER) — eine Gegenstelle kann ihn also auch nicht dazu
bringen, sich weiter zu öffnen.

Fail-closed in jeder Form: fehlt das Dokument, ist es defekt oder fehlt der
`exposedName`, ist der Trillian **nicht** exponiert. Dasselbe gilt für einen
**mehrdeutigen** Namen: tragen zwei Trillians denselben `exposedName`, ist
keiner von beiden exponiert (WARN) — ein Name, der still auf den ersten
Treffer der User-Liste zeigt, wäre schlimmer als einer, der auf keinen zeigt,
und ein zweiter Account könnte einen Namen durch Kopieren übernehmen. Cache 30 s TTL plus
Event-Invalidierung (`RoutedDocumentChangedEvent`) — die Tür ist stateless
HTTP.

`headLimit`/`idleMinutes` sind **verdrahtet**, nicht deklarativ: das
Kopf-Limit (`TrillianHeadService.ensureHead`) nimmt `min(headLimit,
Nature-Limit)`, wenn > 0 — die Config **senkt** nur; das Nature-Limit ist die
Schranke gegen Kosten und Thread-Flut und darf nicht von einem Dokument
angehoben werden, das jeder mit Schreibrecht auf den Hub ändern kann. Das
Leerlauf-Fenster des Sweeps (trillian-engine §6f) nimmt den Config-Wert in
Minuten, wenn > 0, sonst den Server-Default (1 h).

## 2. Ein Protokoll-Eingang, dünne Schalen

Der **Protokoll-Eingang** (`TrillianConversationService`) ist die einzige
Stelle, die Gespräche anlegt, Beiträge schreibt und wartet. Die Gates leben
im Eingang, nie in der Schale:

- **exposed?** — Name muss auf einen exponierten Trillian auflösen.
- **Tür offen?** — `doors.mcp`.
- **erlaubt?** — Caller-Account in `allowedCounterparts`, zur Request-Zeit.
  Identität ist immer ein Account, nie ein Config-Mapping (maximegalon §9).
- **aktiv?** — live Loop; ohne: ehrliches „agent inactive" (kein Thread ohne
  Kopf, §6.7 — dass die Mechanik das trotzdem auffängt, ist ihr Fallback,
  nicht die Zusage der Tür).
- **voll?** — MultiHead: Kopf-Limit erreicht → ehrliches „conversation
  limit reached", bevor der Thread existiert. Zusätzlich hält **ein Aufrufer**
  höchstens so viele offene Gespräche mit einem Trillian, wie dieser Köpfe hat
  (MultiHead, `min(headLimit, Nature-Limit)`) bzw. **5** (SingleHead) — sonst
  ebenfalls „conversation limit reached". Gezählt wird über Maximegalon (offene
  Discussions des Aufrufers beim Trillian), Zählen und Anlegen sind pro
  Aufrufer und Trillian serialisiert. Ein **SingleHead**-Trillian
  (adam) ist ebenfalls erreichbar: der Thread landet in seiner Inbox, sein
  Loop beantwortet ihn über `inbox_unread` (adam §7). Der Beitrag macht den
  Selbst-Check sofort fällig, der nächste Heartbeat-Takt weckt den Loop —
  Antwort nach etwa einer Minute, meist noch im Long-Poll, sonst per
  `agent_read`.

**Das Gate gilt bei jedem Call**, nicht nur beim Öffnen: `agent_send` und
`agent_read` auf ein laufendes Gespräch prüfen exposed / Tür offen / erlaubt
erneut (`TrillianExposureService.findByAccount` über den Account des
Threads). Ein Widerruf — Gegenstelle aus `allowedCounterparts`, `doors.mcp:
false`, Dokument gelöscht — wirkt sofort auf laufende Gespräche, auch aufs
Lesen, spätestens nach der Cache-TTL.

**Das Gate ersetzt R5, es lockert es nicht.** Niemand schreibt hier in die
Inbox eines anderen Accounts: der Eingang prüft gegen die Exposure-Config und
legt den Thread dann selbst an — auf dem selben Ausnahmeweg, den ein Mensch
mit WRITE-Recht nehmen würde. `Resource.InboxItem` und R5 bleiben unberührt.

- **Größe** — ein Beitrag höchstens 16 384 Zeichen (wie jede Inbox-Nachricht,
  `InboxMessagePostRequest.MAX_BODY_CHARS`), ein Titel höchstens 200 (wie beim
  Discussion-Öffnen über REST). Die Tür ist der billigste Weg in den Kontext
  eines Modells und darf nicht der größte sein.

Jede Absage ist ein `isError`-Text mit **stabiler, greppbarer Reason**:
`agent not exposed`, `agent inactive`, `conversation limit reached`,
`conversation not found`, `conversation archived`, `conversation full`
(Message-Limit des Threads erreicht), `contribution too long`, `title too
long`.

**Absagen zählen nichts auf.** Ein abgewiesener Aufrufer erfährt nicht mehr,
als `agent_list` ihm zeigt: nicht exponiert, Tür zu und Aufrufer nicht
erlaubt antworten alle `agent not exposed`; ein Gespräch, das es nicht gibt,
das kein Gespräch dieser Tür ist oder einem anderen gehört, antwortet
`conversation not found`. Die Unterscheidung steht im Log (`debug`).

**Archiviert = lesbar, nicht schreibbar** (§3.11): Lesen überlebt das
Archiv — die Gegenstelle kann den Schluss-Beitrag noch abholen; jeder
Schreibversuch wird abgelehnt. Ein neues Anliegen ist ein neues Gespräch.

## 3. Die Tür: `POST /brain/{tenant}/agents`

Eine **eigene, dünne MCP-Oberfläche** — kein „mcp" im Namen nötig, MCP ist das
Protokoll, nicht die Adresse. Streamable HTTP, JSON-RPC 2.0
(`initialize`, `tools/list`, `tools/call`), `GET` antwortet spec-konform
`405` (kein SSE-Stream). Jeder MCP-fähige Client (Claude Code, Cursor, pi)
dockt an `http://<brain>:<port>/brain/<tenant>/agents` mit Bearer-Token an.

**Bewusst nicht der große MCP-Server** (`POST /brain/{tenant}/mcp`): der trägt
das volle Server-Tool-Inventar und ist zu mächtig zum Freigeben. Die Tür
trägt einen **festen Mini-Katalog** (`TrillianAgentsToolCatalog`) aus vier
Extras für genau diesen Zweck — keine echten Brain-Tools, nicht im
ServerToolRegistry, von keinem Recipe und keiner Engine erreichbar:

| Tool | Zweck |
|------|-------|
| `agent_list` | Directory: die exponierten Agenten, mit denen **der Aufrufer** über diese Tür sprechen darf (Tür offen, Aufrufer erlaubt) — die Liste verrät niemandem, mit wem ein Trillian sonst spricht. Ist sie leer, trägt die Antwort einen `hint` (kein Agent lässt diesen Account zu, der Besitzer entscheidet) — ohne zu sagen, ob es ablehnende Agenten gibt, und ohne die Identität des Aufrufers zu wiederholen |
| `agent_send` | Gespräch eröffnen (`name` + `text`, optional `title`) oder Beitrag (`conversationId` + `text`); wartet per Long-Poll (`waitMs`, Default 20 s, max 55 s) auf die Kopf-Antwort. Timeout ⇒ `arrived: false`, später per `agent_read` abholen |
| `agent_read` | Beiträge ab Cursor (`after` = Message-Id, fehlt oder unbekannt = alle), mit Long-Poll |
| `agent_close` | Gespräch beenden (`conversationId`) — das ausdrückliche Ende für eine Gegenstelle, die fertig ist, statt nur zu verstummen; bleibt lesbar. Zweimal beenden ist kein Fehler |

**Wann ein Gespräch endet:** wenn die Gegenstelle es sagt — ein Abschied in
Worten (der Kopf archiviert) oder `agent_close` —, sonst nach Leerlauf
(nichts geschuldet, der Kopf arbeitet nicht und wartet auf keine Aufgabe,
`idleMinutes` lang nichts passiert). Schweigen von Fertig-Sein zu
unterscheiden geht nur über die Zeit; gemessen wird deshalb am Kopf, damit
lange Arbeit nicht als Leerlauf zählt.

**Warten.** Ein wartender Read wird vom Message-Event des Threads geweckt, eine
Antwort des Kopfes kommt sofort; zusätzlich liest er den Thread alle 2 s neu. Endet das Gespräch, während ein Read
wartet (Archiv, Leerlauf), endet auch das Warten — es kommt nichts mehr; die
Antwort trägt dann `closed: true`. Jede Antwort von `agent_send`/`agent_read`
trägt `arrived` (etwas Neues kam) und `closed` (das Gespräch ist beendet).
Ein Aufrufer (pro Tenant) hält höchstens **4**
wartende Reads gleichzeitig; darüber antwortet ein Read sofort
(`arrived: false`), statt einen weiteren Request-Thread zu parken. Den
Request-Thread selbst hält das Warten weiter (Servlet, keine virtuellen
Threads) — die Grenze pro Aufrufer ist die Schranke dafür.

Beiträge des Trillian tragen als `author` seinen **`exposedName`**, nie den
internen Service-Account (`_trillian-…`) — die Gegenstelle spricht mit dem
Namen, der Account ist Sache des Servers. Ein unerwarteter Serverfehler
kommt als generischer `isError`-Text mit Referenz-Id zurück; die Details
stehen nur im Log unter dieser Id.

Der Trillian wird **als Call-Argument gewählt** — eine Route, nicht eine
Route pro Agent. Das Gespräch ist ein Maximegalon-Thread: die
`conversationId` ist die Thread-Id, es gibt kein zweites Zustands-Modell. Der
Kopf des Trillian antwortet im Thread (Kopf-Mechanik: trillian-engine §6f);
der Long-Poll ist der Ersatz für den fehlenden Push-Kanal.

## 4. Auth: Integration-Token, Profil `agents`

Standard-Filterkette: ein **Integration-Token mit Profil `agents`**
(`TrillianAgentsScopeProfile`) — `requiresProject() = false` (die Tür ist
tenant-weit, das Ziel wird pro Call gewählt), Surface exakt
`POST /agents` + `GET /agents` (die 405-Probe gehört dazu, damit ein
Transport-Test die Protokoll-Antwort sieht, keinen Filter-Reject). Fail-closed:
Der Token passiert **nur** die benannten Routen — Inbox, REST, der große MCP
antworten 401. Normale ACCESS-Tokens laufen parallel durch die Tür.

Minten (User selbst, nur mit ACCESS-Token):

```bash
curl -s -X POST "http://<brain>:<port>/brain/<tenant>/integration-tokens" \
  -H "Authorization: Bearer $ACCESS" -H 'Content-Type: application/json' \
  -d '{"scopeProfiles":["agents"],"label":"<name>","expiresInDays":365}'
```

**Identität ≠ Client** (§3.10): das Token-Subject **ist** die Gegenstelle —
immer ein echter User-Account, der sich angemeldet hat (per Login + Mint des
Integration-Tokens). Ein Client, der einen Menschen vertritt (Claude Code,
Cursor), ist dessen Delegierter — der Thread zeigt den Menschen als Autor.
Account-Minting für Agent-Identitäten ist **gestrichen**; Ein gemeinsames Team mit dem
Trillian ist kein Zustell-Weg: `mayDecide` würde die Asks aller Team-Kollegen
entscheidbar machen — das Gate ist die Exposure-Config, nie R5-Teamnähe.

## 5. Nicht (noch) Teil von Phase 2

- **Account-Minting für `_agent-*`** — gestrichen: Gegenstellen sind echte
  User-Accounts; Identity-Mapping bleibt ausgeschlossen (maximegalon §9).
- **A2A-Adapter** — Phase 3, optional; `doors.a2a` ist vorbereitet.
- **OAuth-Login an der Tür** — gibt es in Vancepire nicht; Anmeldung nur per Token.
- **Authoring-Tool** — die Config ist ein Dokument im Hub, das ein
  Tenant-ADMIN per Cortex/REST anlegt. Ein Werkzeug, mit dem der Besitzer
  ohne Tenant-ADMIN seinen eigenen Trillian freigibt, ist bewusst nicht
  gebaut.
- **Cross-Tenant** — v1-Grenze: Gegenstelle ist Tenant-Mitglied.
