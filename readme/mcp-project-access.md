# MCP Project Access — projektscharfer, reglementierter MCP-Zugang

> Implementations-Doku (2026-10-08) für die projektscharfe MCP-Fläche.
> Verbindliche Spec: [`specification/public/mcp-project-access.md`](../specification/public/mcp-project-access.md).
> Planung + Design-Entscheidungen: `planning/archive/mcp-project-access.md`.
> Gegenstück (globaler MCP-Server): [`specification/public/mcp-server.md`](../specification/public/mcp-server.md),
> Setup-How-to: `mcp-server-setup.md`.

## 1. Was gebaut ist

Zweite, bewusst enge MCP-Tür neben dem globalen `POST /brain/{tenant}/mcp`:

```
POST /brain/{tenant}/mcp/{project}   — JSON-RPC 2.0 / Streamable HTTP (wie global)
GET  /brain/{tenant}/mcp/{project}   — 405 (kein SSE-Push, spec-konform)
```

Verschiedenes Trust-Modell: Der globale Endpoint exponiert das volle
Tool-Inventar (Grenze = Grants des Accounts); die projektscharfe Fläche
bietet **feste Allow-Listen je Capability** (`doc_*`, `workflow_*`, `runner_file_*`, `runner_exec_*`) und wird pro Projekt durch
`_vance/config/mcp-access.yaml` reglementiert (Grenze = Config des
Projekt-Admins **und** Grants — Schnitt, nie Vereinigung).

## 2. Config: `_vance/config/mcp-access.yaml`

```yaml
default: deny                        # Pflicht-Wert; dokumentiert die Intent
access:
  - name: claude-code
    token: "<integration-token-id>"  # optional; leer = jeder authentifizierte Caller
    mode: rw                         # ro | rw
    capabilities: [doc]              # Pflicht: doc | workflow; ohne gibt der Eintrag nichts frei
    paths: ["spec/", "readme/"]      # Präfixe für doc (ohne führenden '/'); leer = ganzes Projekt
```

- **First-match-wins** in Dokumentreihenfolge; kein Treffer = deny.
- Lesen über die Document-Cascade (project → `_tenant`) — ein Operator
  kann alle Projekte eines Tenants aus dem System-Projekt vorregulieren.
- Fehlt die Datei oder ist sie defekt: **deny** (+ WARN-Log), nie ein 5xx.
- Cache pro `(tenant, project)`, invalidiert per `RoutedDocumentChangedEvent`
  (Muster wie `ServerToolRegistry`). Eine `_tenant`-Änderung räumt **alle**
  Projekte des Tenants ab (jedes Projekt ohne eigene Config hat den
  Tenant-Fallback unter seinem eigenen Key gecacht).
- **Zusätzlich TTL von 30 s** (`McpProjectAccessService.CACHE_TTL`): Der
  Router broadcastet nur `_tenant`-Änderungen; eine Projekt-Änderung erreicht
  nur den schreibenden Pod und den Lease-Holder. Die MCP-Fläche ist aber
  stateless HTTP auf jedem Pod — die TTL begrenzt, wie lange ein entzogener
  oder verengter Zugang auf einem nicht benachrichtigten Pod noch wirkt.

## 3. Tool-Oberfläche (fest, nicht konfigurierbar)

Was ein Eintrag sieht, bestimmt sein `capabilities:`; ohne gibt er nichts frei (kein Default,
keine Legacy-Lesart). `workflow` ist projektweit — zusammen mit `paths` ein Ladefehler.

**`capabilities: [workflow]`** (nur mit `vance.services.magrathea`): `ro` = `workflow_list`,
`workflow_get`, `workflow_runs`, `workflow_run_get`; `rw` zusätzlich `workflow_start` (nur per
`name`, `path` wird abgelehnt), `workflow_control`, `workflow_breakpoints`, `workflow_simulate`,
`workflow_restart`. Die Tools prüfen `Project READ`/`WRITE` selbst. Eine Test-Absicherung
(`McpProjectSurfaceLabelsTest`, Dev-Bundle) hält die explizite Liste und das Label `workflow` synchron.

**`capabilities: [file]` / `[exec]`** (Workspace-RootDirs, `dirs:` Pflicht): `runner_file_*` (lesend/`write`/`edit`, kein
Delete) und `runner_exec_*` (`run` plus Job-Tools an die Verzeichnisse gebunden). `exec` nur `rw` und für benannte
Aufrufer; beide verlangen `Project EXECUTE`, ohne Shooty-Guard (kein Prozess-Kontext).

**`capabilities: [doc]`:**

| Modus | Tools |
|---|---|
| `ro` | `doc_read`, `doc_read_lines`, `doc_list_in_folder`, `doc_list_folders`, `doc_grep_path` |
| `rw` | ro + `doc_write`, `doc_edit`, `doc_replace_lines`, `doc_move`, `doc_copy`, `doc_delete` |

Harte Regeln der Fläche (`McpProjectService.violationOf`):

- **Move/Copy prüfen beide Enden**: `path` und `newPath` sind
  Pfad-Parameter; `doc_delete` verschiebt nach `_vance/trash/`, der als
  `_vance/`-Bereich für jedes Schreib-Tool gesperrt ist — der Papierkorb
  ist von außen weder leer- noch bearbeitbar (`doc_purge`/`doc_restore`
  fehlen bewusst).
- **Path-only-Adressierung**: `id`/`documentId` werden abgelehnt
  (`doc_read` by id prüft nur den Tenant — Präfix-Konfinement würde
  unterlaufen).
- **Projekt-Pin**: ein `projectId`-Argument, das vom Routen-Projekt
  abweicht, wird abgelehnt.
- **Pfad-Präfixe**: ist die Entry pfad-gefiltert, muss jeder Call einen
  expliziten Pfad-/`pathPrefix`-Scope innerhalb der Präfixe nennen.
  Geprüft wird **jeder** übergebene Pfad-Parameter, nicht nur der erste —
  `doc_list_in_folder` nimmt `pathPrefix` vor dem Alias `folder`, die Prüfung
  muss für beide halten. Wildcard `*` (ganzes Projekt) ist dann abgelehnt (fail-closed gegen
  Default-Scopes der Listing-Tools).
- **`_vance/` ist nie schreibbar** — hart im Code, nicht konfigurierbar;
  führende Slashes werden wie in `DocumentService` alle entfernt
  (`//_vance/…` landet sonst ungeprüft in `_vance/…`). Die Entry kann ihre eigene Config nicht umschreiben. Doppelt gesichert:
  der Document-Schreibpfad verlangt für `_vance/` ohnehin ADMIN (R4).

## 4. Autorisierung — drei Schichten, eine Richtung

1. **Filter-Kette + Endpoint-Gate**: JWT/Integration-Token → `READ` auf
   `Resource.Project` (prüft bei Integration-Tokens auch den Projekt-Pin).
2. **Config-Filter**: Entry-Match, `ro`/`rw`, Pfad-Präfixe — nur Engung.
3. **Tool-seitige Enforcement**: Schreib-Tools erzwingen per-document
   `WRITE` selbst (`KindToolSupport.enforceDocWrite`, R3/R4) — `rw` in
   der Config + READER-Account failt am Document-Schreibpfad.

Bewusst **nicht** durch den `ToolDispatcher`: dessen EXECUTE-Gate
(erzwingt WRITER) würde auch Lese-Tools für reine Leser blockieren —
read-only-Zugang für READER-Accounts ist aber genau die Eigenschaft,
für die diese Fläche existiert.

**Token:** Integration-Token mit Profil `mcp-project`
(`McpProjectScopeProfile`, Surfaces `POST/GET /mcp/*`). Der globale
Endpoint ist in **keinem** Profil deklariert → für diesen Token
unerreichbar (fail-closed Surface-Check). Menschen-ACCESS geht über die
gleiche Route, deren Grants gelten; routenbasiert trennen kann nur der
Integration-Token.

## 5. Code-Karte (`vance-brain/.../mcpserver/`)

| Datei | Rolle |
|---|---|
| `McpProtocol.java` | geteilte JSON-RPC-Schale beider Flächen (Frames, Envelopes, `initialize`, `tools/list`-Mapping, `Outcome`, `RpcError`) |
| `McpServerService/Controller` | globale Fläche (unverändertes Verhalten, nutzt jetzt `McpProtocol`) |
| `McpProjectController.java` | Route, READ-Gate, `tokenId` aus den JWT-Claims |
| `McpProjectService.java` | Dispatch + Flächen-Regulation (`violationOf`) + Direkt-Invocation + Fehlermodell (`isError`, `document_locked`, Hint) |
| `McpProjectAccessConfig.java` | geparste Config (SnakeYAML, fail-closed, Präfix-Normalisierung, `capabilities`) |
| `McpProjectCapability.java` | die Tool-Familien (`doc`, `workflow`), Wire-Name und Familien-Label |
| `McpProjectAccessService.java` | Laden/Cachen/Invalidieren der Config (Cascade + Event) |
| `McpProjectToolCatalog.java` | feste Allow-Listen je Capability aus den Tool-Beans; fehlender/doppelter Surface-Name = Boot-Fail (eine ganz fehlende optionale Familie — `workflow` ohne Magrathea — wird nur nicht angeboten) |
| `McpProjectScopeProfile.java` | Integration-Token-Profil `mcp-project` |

Tests: `McpProjectAccessConfigTest` (9), `McpProjectServiceTest` (15),
`McpServerServiceTest` (10, auf `McpProtocol` umgestellt) — alle grün
mit `mvn install`.

## 6. Client-Beispiel

```json
{
  "mcpServers": {
    "vance-showcase": {
      "type": "http",
      "url": "https://<brain>/brain/<tenant>/mcp/<project>",
      "headers": { "Authorization": "Bearer <integration-token>" }
    }
  }
}
```

## 7. Nicht in v1

Sessions/Chat (WS-Lock der Integration-Tokens), endgültiges Löschen
(`doc_purge`) und Papierkorb-Arbeit (`doc_restore`), Config-UI (§9 des Plans),
Result-Cap. Siehe `planning/archive/mcp-project-access.md` §8/§9.
