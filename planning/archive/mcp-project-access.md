# MCP Project Access — projektscharfer, reglementierter MCP-Zugang

> Planungsdokument (2026-10-08). Das hier beschreibt das Konzept, die entschiedenen Vorgaben und die Phasen.
> Status: **Phase 1 umgesetzt** (2026-10-08) — Route, Config-Doc mit Cascade + Event-Invalidierung, Integration-Token-Profil `mcp-project`, `ro`/`rw` + Pfad-Präfixe, feste Allow-List, 34 Unit-Tests grün (`./wb build`). Implementations-Doku: `readme/mcp-project-access.md`. Die verbindliche Spec ist inzwischen `specification/public/mcp-project-access.md` (Code-Review 20, Abtrag). Dies hier bleibt Design-Plan und Design-Historie.
> Anknüpfung: `specification/public/mcp-server.md`
> (globaler MCP-Server, v1 gebaut),
> `integration-tokens.md`,
> `document-lock.md`,
> `document-change-events.md`.

---

## 1. Kontext & Motivation

Der bestehende MCP-Endpoint `POST /brain/{tenant}/mcp` exponiert das **volle**
Tool-Inventar eines Projekts (Default-Fallback: `_tenant`-Systemprojekt) an
externe MCP-Clients. Sein Trust-Modell ist: **die Grenze sind die
Permission-Grants des Accounts** — ein Allow-List-Filter im Tenant-Bereich
wäre self-defeating, weil der Agent ihn selbst aufheben könnte
(Spec §7).

Es fehlt das Gegenstück für den umgekehrten Fall: **Ein Projekt-Admin will
einem externen Agenten (z. B. einem Coding-Agenten wie Claude Code) gezielt
Zugriff auf *bestimmte Dokumente* seines Projekts geben** — z. B. lesend und
schreibend auf die Spec-Dokumente — ohne ihm die volle Tool-Fläche oder gar
Tenant-Weite zu öffnen. Das ist ein **anderes Trust-Modell**: Die Grenze ist
eine Config im Projekt, geschrieben vom Projekt-Admin, nicht die Grants eines
breit aufgestellten Service-Accounts.

Zwei Türen mit verschiedenen Trust-Modellen, getrennte Endpoints — der
globale MCP bleibt unangetastet.

## 2. Entschiedene Vorgaben

1. **Route:** `POST /brain/{tenant}/mcp/{project}` (plus `GET` → 405 analog
   zum globalen Endpoint). Keine Kollision mit `/brain/{tenant}/mcp`; der
   `?projectId=`-Query-Param am globalen Endpoint bleibt unverändert
   Katalog-Scoping.
2. **Config-Dokument:** `_vance/config/mcp-access.yaml` **im jeweiligen
   Projekt**. Liegt unter `_vance/` → Schreibzugriff braucht ADMIN (Regel
   R4), ein ordinary WRITER kann die Regeln, die ihn einschränken, nicht
   selbst anfassen.
3. **Keine neue Fläche erfinden — Dokumente zuerst (v1):** Tool-Oberfläche
   ist eine **feste Allow-List** existierender `doc_*`-Tools, gefiltert auf
   `ro`/`rw` und Pfad-Präfixe. Kein neues Tool, keine Katalog-Weiterleitung
   auf `ServerToolService`. Sessions und weitere Flächen sind spätere Phasen
   (§8).
4. **Config = Engung, nie Weitung (Schnitt, nicht Vereinigung):** Die Config
   kann nie mehr Rechte schaffen als die Identität dahinter hat. Jeder Call
   läuft zusätzlich durch die normale Enforcement-Kette — dieselbe
   Eigenschaft wie Integration-Tokens §4. `mode: rw` + READER-Account =
   Schreibversuch failt.
5. **`_vance/` ist hart von der Schreibfläche ausgenommen:** Fail-closed im
   Code, **nicht konfigurierbar**. Sonst könnte ein `rw`-Eintrag mit
   Pfad-Präfix `""` (ganzes Projekt) seine eigene Zugangs-Config editieren
   und sich weiten — der §7-Selbstaufhebungs-Einwand des globalen MCP greift
   sonst reduziert wieder.
6. **Auth: kein neues Token-System.** Wiederverwendung der
   **Integration-Tokens** (lang-lebig, widerrufbar, projekt-gepinnt) plus
   einem neuen Scope-Profil; alternativ/zusätzlich der normale
   ACCESS-Bearer eines Menschen (dessen Grants greifen dann). Kein zweiter
   Authentifizierungspfad (Integration-Tokens §2).

## 3. Endpoint

```
POST /brain/{tenant}/mcp/{project}
GET  /brain/{tenant}/mcp/{project}   → 405 (kein SSE-Push, wie global)
```

- Transport wie global: Streamable HTTP, ein JSON-RPC-Frame pro POST,
  synchrone JSON-Antwort, stateless, keine `Mcp-Session-Id`.
- JSON-RPC-Methoden wie global: `initialize`, `ping`, `tools/list`,
  `tools/call` — Protokoll-Logik aus
  `McpServerService`
  wiederverwenden (gemeinsame Schale, unterschiedliche Tool-Quelle: statt
  `ServerToolService.listAll` die feste, config-gefilterte Allow-List).
- `{project}` ist der **Business-Name** (kein Mongo-Id) — konsistent mit
  `projectId`-Semantik überall. Project-Delete → Route failt sauber
  (unbekanntes Projekt), Project-Rename widerruft einen gepinnten
  Integration-Token ohnehin (Integration-Tokens §9).
- Endpoint-Gate: `READ` auf dem Projekt wie im globalen Controller.

## 4. Config: `_vance/config/mcp-access.yaml`

Skizze:

```yaml
# MCP project access — reglementierte, projektscharfe MCP-Fläche.
default: deny
access:
  - name: claude-code
    token: "<integration-token-id>"     # optional; leer = jeder authentifizierte Caller
    mode: rw                            # ro | rw
    paths: ["spec/", "readme/"]         # Präfixe, ohne führenden '/'; leer = gesamtes Projekt
```

### 4.1 Semantik

- **`default: deny`**: Fehlt die Config-Datei oder matched kein Eintrag →
  der Endpoint antwortet auf `tools/list` mit leerer Liste, `tools/call`
  mit Tool-Fehler (kein 5xx, kein Protokollbruch — der Agent sieht „kein
  Zugriff" als Text, nicht als Crash).
- **`token`**: referenziert die Token-**Id** (`jti`-Zeile, nicht den
  geheimen Wert). Leerer Eintrag = Regel gilt für jeden authentifizierten
  Caller, der sonst nichts trifft.
- **`mode`**: `ro` = nur Lese-Tools, `rw` = Lese- + Schreib-Tools aus der
  festen Allow-List (§5).
- **`paths`**: **Präfix-Match auf Vance-Doc-Pfade** (kein führender `/`,
  z. B. `notes/thesis/ch1.md`). Fail-closed bei unklaren Mustern — ein
  Präfix, das nie matcht, darf nicht wie eine Sperre aussehen. Dokumente
  unter `_vance/` sind **immer** ausgenommen (Lesen ausdrücklich erlaubbar,
  Schreiben nie — Vorgabe 5).
- **Schreib-Ausnahme ist doppelt gesichert**: Pfad-Filter (`_vance/` nie im
  Write-Set) **plus** die normale `DocumentService`-Grenze (R4 braucht eh
  ADMIN) — die Fläche verlässt sich nicht nur auf die Config.

### 4.2 Cache & Invalidierung

Config pro `(tenant, project)` cachen; Änderungen invalidieren per
`DocumentChangedEvent` → Listener → Refresh — exakt das Muster von
`ServerToolDocumentListener`/`ServerToolRegistry` über
`RoutedDocumentChangedEvent`. `_tenant`-Änderungen evicten den ganzen Tenant.
Weil der Router Projekt-Änderungen nur an Schreiber + Lease-Holder schickt,
die MCP-Fläche aber auf jedem Pod läuft, gilt zusätzlich eine Cache-TTL
(30 s) als Obergrenze der Widerrufs-Latenz.

## 5. Tool-Oberfläche (v1: Dokumente)

Feste Allow-List, nicht erweiterbar über die Config (die Fläche ist
*Dokumente*, kein LLM-API-Schlupfloch):

| Modus | Tools |
|---|---|
| `ro` | `doc_read`, `doc_read_lines`, `doc_list_in_folder`, `doc_list_folders`, `doc_grep_path` |
| `rw` | ro + `doc_write`, `doc_edit`, `doc_replace_lines` |

Verworfen für v1: `doc_delete`, `doc_move`, `doc_copy`, `doc_create`
(Verzeichnis-Manipulation/destruktive Operationen) — bei Bedarf eigene
Config-Flags in einer Folgephase, nicht Day 1.

Zwei Verhaltensweisen, die geschenkt mitkommen und bewusst mitgenommen
werden:

- **If-Match-Norm:** `doc_write` kennt `expectedContentHash` (ContentHash
  aus `doc_read`). Für externe Agents, die neben der Web-UI auf denselben
  Docs arbeiten, wird das die dokumentierte Norm — die Live-Collab-Pushes
  der documents-channel bleiben konsistent (gleiche Dokumente, gleicher
  Merge-/Lock-Konflikt-Weg wie für den internen Agenten).
- **Locks:** Der externe Agent ist ein AI-Aktor; Docs mit
  `lockedFor: [AI]` blocken ihn automatisch über den bestehenden
  `document_locked`-Pfad im `ToolDispatcher` (`DocumentLockedException`
  → saubere ToolException mit Erklärung). Konsistent mit
  `document-lock.md`, kein Sondercode.

## 6. Auth & Autorisierung

### 6.1 Integration-Token + Scope-Profil `mcp-project`

Neues Profil (Bean, `IntegrationScopeProfile`, deklariert vom Besitzer der
Fläche — hier brain):

```
Surface: POST /brain/{tenant}/mcp/{project}
requiresProject: true
```

Der Token bringt mit: Langlebigkeit, Widerrufbarkeit (`revokedAt`,
`lastUsedAt`, Cache-TTL als Widerrufs-Latenz), Projekt-Pin inkl.
Rename/Delete-Wartung — alles geschenkt aus Integration-Tokens v1. Mint
braucht `WRITE` auf dem gepinnten Projekt (nur wer ohnehin schreiben darf,
verschenkt Schreibzugriff).

### 6.2 Enforcement-Kette pro Call

1. Filter-Kette: JWT/Integration-Token → `SecurityContext` (ein Pfad, keine
   Ausnahme).
2. Endpoint-Gate: `READ` auf `{project}`.
3. Config-Filter: matched Eintrag? Mode? Pfad-Präfix? (Engung)
4. Tool-Ausführung über den existierenden Weg (`DocumentService` bzw.
   bei Wiederverwendung des Dispatcher-Wegs `Action.EXECUTE`) — Grants der
   Identität greifen weiter. (Engung × Grants = Schnitt.)


### 6.3 Route-Trennung zum globalen Endpoint

Die Frage, wie ein Agent auf /mcp/{project} autorisiert wird, aber nicht auf
/mcp, beantwortet der Integration-Token-Mechanismus selbst — per
fail-closed: Ein Token erreicht nur Routen, die mindestens eines seiner
scp-Profile **explizit** als IntegrationSurface deklariert
(IntegrationTokenAuthService.isAcceptable, noneMatch(covers(...)) →
Ablehnung im Filter, vor jedem Controller). Das Profil mcp-project
deklariert nur:

```
surfaces: POST /mcp/*   (Projekt-Route, relativ zum Tenant-Root)
         GET  /mcp/*   (Transport-Test sieht die spec-konforme 405 statt einer Filter-Ablehnung)
```

Der globale Endpoint POST /mcp matcht kein Pattern (ein Segment, kein
Wildcard-Treffer) und ist in **keinem** Profil deklariert — er ist für diesen
Token unerreichbar, ohne dass irgendwo eine Sperre stehen müsste. Profile sind
Ceilings, keine Grants.

**Nuance, die zeigt, warum die Surface-Deklaration trägt:** Der Projekt-Pin
allein würde *nicht* trennen — der globale Endpoint nimmt den Query-Param
projectId und erzwingt READ auf Resource.Project(tenant, projectId); ein
auf X gepinnter Token mit ?projectId=X passierte die Credential-Attenuation
(PermissionService.withinCredentialScope). Die Route-Grenze ist also
ausschließlich die Surface-Deklaration.

**Konsequenz:** ACCESS-Bearer (Mensch oder Service-Account) können die
Trennung nicht abbilden — Grants sind ressourcen-basiert, nie routen-
basiert. Wer *nur* auf die projektscharfe Fläche darf, bekommt zwingend einen
Integration-Token mit Profil mcp-project; wer zusätzlich den globalen
Endpoint soll, bekommt ein bewusst zweites, anderes Credential
(Service-Account-ACCESS). Zwei Trust-Modelle, zwei Ausweise.
**Konsequenz:** Der reglementierte Endpoint ersetzt nie die Permission-Kette,
er stapelt sich darüber. Eine falsche Config kann nur *weniger* erlauben.

## 7. Abgrenzung zum globalen MCP

| | Global `POST /mcp` | Project `POST /mcp/{project}` |
|---|---|---|
| Trust-Modell | Grants des Service-Accounts | Config im Projekt (Admin) |
| Tool-Inventar | volles `ServerToolService`-Cascade | feste `doc_*`-Allow-List |
| Zielgruppe | interner/eigener Agent, volle Fläche | externer Agent, gezielte Dokument-Zugriffe |
| Pfad-Scoping | keins (Katalog-Projekt nur wählbar) | Präfix-Filter, `_vance/` nie schreibbar |
| Config | `application.yaml`-Allowlist (v2, ungebaut) | `_vance/config/mcp-access.yaml` |

Beide Endpoints bleiben dauerhaft nebeneinander — der reglementierte ist
**kein** Ersatz, sondern die zweite Tür mit dem anderen Schloss.

## 8. Phasen

- **Phase 1 (dieser Plan):** Route, Config-Doc + Loader/Registry-Refresh,
  Integration-Token-Profil, `ro`/`rw` + Pfad-Präfixe, feste Allow-List,
  Tests (Unit auf Service-Ebene wie `McpServerServiceTest`, IT analog
  ai-test).
- **Phase 2 (vermerkt, nicht geplant):** Config-Flags für destruktive
  Tools (`doc_delete` …), ggf. eigene Tokens pro Eintrag statt nur
  Token-Id-Referenz.
- **Phase 3 (explizit zurückgestellt):** **Sessions/Chat über MCP.** Bedeutet
  Think-Spawns, Quotas und die WS-Thematik — Integration-Tokens sind auf
  dem WebSocket heute bewusst gesperrt (§8), weil `ConnectionContext` die
  Verengung nicht trägt. Erst öffnen, wenn das Addressiert ist; Dokumente
  first deckelt v1 sauber.

## 9. Offene Punkte

- Config ergänzen/ändern über welchen Weg? Vorhandene
  Settings-Oberfläche (`settings.html`, Settings-Doc-Kinds via
  `settingsProvider`) vs. reines Dokument — der Settings-Panel-Weg wäre
  die etablierte geführte Fläche.
- Sollen `ro`-Agents `doc_grep_path` über das **ganze** Projekt suchen
  dürfen (Pfad-Filter gilt auch hier?) — Default: ja, Pfad-Filter gilt für
  alle Tools der Fläche.
- Result-Cap: der globale MCP-Pfad kürzt Tool-Results nicht (Spec §8) —
  für die Projektscharfe gilt dasselbe, oder ein Cap? `doc_read` kürzt
  ohnehin bei 50.000 Zeichen, damit ist v1 unkritisch.
