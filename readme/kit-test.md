# Kit-Subsystem testen

> Praxis-Anleitung zum Testen der Kit-Funktionalität (Install/Update/Apply/Export). Konzept und Schema-Details: [`specification/public/kits.md`](../specification/public/kits.md). Was implementiert ist: REST-Controller, KitService + Resolver/Installer/Exporter, fünf LLM-Tools, UI im Scopes-Editor.

## TL;DR

1. Kit-Verzeichnis irgendwo auf der Platte anlegen (siehe §3).
2. Brain starten (`mvn -pl vance-brain spring-boot:run`).
3. Im Scopes-Editor ein Projekt wählen → **Install…** → URL `/abs/pfad/zum/kit` eintragen → submit.
4. Manifest erscheint in der Kit-Card; Documents/Settings/Tools sind im Projekt persistiert.

Für Tests ohne UI siehe §5 (curl).

---

## 1. Was geht heute

| Operation | REST | Tool | UI |
|---|---|---|---|
| Status lesen | `GET /admin/kits/{projectId}/status` | `kit_status` | Kit-Card im Project-Detail |
| Install | `POST /admin/kits/{projectId}/install` | `kit_install` | „Install…" Modal |
| Update | `POST /admin/kits/{projectId}/update` | `kit_update` | „Update…" Modal |
| Apply | `POST /admin/kits/{projectId}/apply` | `kit_apply` | „Apply…" Modal |
| Export | `POST /admin/kits/{projectId}/export` | `kit_export` | „Export…" Modal |

Status liefert `204 No Content`, wenn kein Kit aktiv ist; sonst `200` mit `KitManifestDto`.

---

## 2. REST-Endpunkte im Detail

Alle Endpunkte liegen unter `/brain/{tenant}/admin/kits/...` und erfordern den üblichen Bearer-JWT (Tenant aus dem Token muss zum Path-Tenant passen, siehe `BrainAccessFilter`).

### `GET /admin/kits/{projectId}/status`

Antwort `200`: aktives Manifest (siehe §4 für die Felder).
Antwort `204`: kein Kit aktiv.

### `POST /admin/kits/{projectId}/install` / `update` / `apply`

Body — `KitImportRequestDto`:

```json
{
  "projectId": "demo",
  "source": {
    "url": "/path/to/kits/kernel-security",
    "path": null,
    "branch": null,
    "commit": null
  },
  "token": null,
  "vaultPassword": null,
  "mode": "INSTALL",
  "prune": false,
  "keepPasswords": false
}
```

- `projectId` und `mode` werden serverseitig aus dem URL-Verb gesetzt; was im Body steht, gewinnt **nicht**.
- `source.url` akzeptiert `https://…`, `file:///…`, oder einen absoluten Pfad (`/abs/path`).
- `prune` (nur Update): löscht Artefakte, die im alten Manifest standen, im neuen Kit aber nicht mehr.
- `keepPasswords` (nur Apply): überspringt PASSWORD-Settings im Kit, damit Projekt-Credentials erhalten bleiben.

Antwort `200`: `KitOperationResultDto` mit Listen der hinzugefügten/geänderten/entfernten Artefakte.
Antwort `400`: `KitException`-Pfad — fehlerhafte `kit.yaml`, fehlendes Manifest beim Update, Inherit-Cycle, etc. Die Message ist im Body verbatim.

### `POST /admin/kits/{projectId}/export`

Body — `KitExportRequestDto`:

```json
{
  "projectId": "demo",
  "url": null,
  "path": null,
  "branch": null,
  "token": "ghp_…",
  "vaultPassword": null,
  "commitMessage": null
}
```

Leere Felder werden aus `kit-manifest.origin` gefüllt. PASSWORD-Settings im Manifest erfordern ein `vaultPassword`.

---

## 3. Kit-Repo-Struktur (Test-Layout)

Ein Kit ist ein Verzeichnis mit `kit.yaml` und drei Sub-Trees. Für Tests reicht ein lokaler Ordner — `KitRepoLoader` erkennt absolute Pfade und `file://`-URLs ohne JGit-Clone.

```
/tmp/test-kit/
  kit.yaml
  documents/
    skills/hello/SKILL.md
    onboarding.md
    recipes/quickcheck.yaml
  settings/
    ai.alias.default.fast.yaml
    tracing.llm.yaml
  tools/
    grep-codebase.tool.yaml
```

### `kit.yaml`

```yaml
name: test-kit
description: Minimal test fixture for the kit subsystem
inherits: []
```

### `settings/<key>.yaml`

Eine Datei pro Setting. Dateiname ohne `.yaml` ist der Setting-Key (`ai.alias.default.fast`).

```yaml
type: STRING
value: gemini:gemini-2.5-flash
description: Default fast model alias
```

`type` ist eines aus `STRING`, `INT`, `LONG`, `DOUBLE`, `BOOLEAN`, `PASSWORD`. Für `PASSWORD` ist `value` **schon mit dem Vault-Passwort verschlüsselt** (siehe `AesEncryptionService.encryptWith` — gleiches Wire-Format, anderer Schlüssel); der Importer transcryptet beim Einspielen.

### `tools/<name>.tool.yaml`

```yaml
name: grep-codebase
type: javascript
description: Run a regex search across the workspace
parameters:
  pattern: ""
  ignoreCase: true
labels:
  - code
  - search
enabled: true
primary: false
```

`type` muss eine im Server registrierte ToolFactory adressieren — sonst lehnt `ServerToolService.create` ab und der Install schlägt mit 400 fehl. Beim Testen ohne reale Tool-Factory einfach das `tools/` weglassen.

### `documents/`

Beliebige Markdown/YAML/Text-Dateien. Der relative Pfad unter `documents/` ist 1:1 der Pfad im Project-Document-Tree. Skills (`skills/<name>/SKILL.md`) und Recipes (`recipes/<name>.yaml`) sind nur Convention — der Kit-Layer unterscheidet nicht.

---

## 4. Manifest (`_vance/kit-manifest.yaml`)

Wird beim Install/Update **als Dokument im Zielprojekt** unter Pfad `_vance/kit-manifest.yaml` geschrieben. Beispiel:

```yaml
kit:
  name: test-kit
  description: Minimal test fixture for the kit subsystem
origin:
  url: /tmp/test-kit
  installedAt: 2026-04-30T14:23:00Z
  installedBy: me
documents:                           # Top-Layer-Ownership (last-writer-wins)
  - skills/hello/SKILL.md
  - onboarding.md
  - recipes/quickcheck.yaml
settings:
  - ai.alias.default.fast
  - tracing.llm
tools:
  - grep-codebase
inherits: []
resolvedInherits: []
inheritArtefacts: []                 # Per-Inherit-Ownership; leer wenn keine Inherits
hasEncryptedSecrets: false
```

Bei einem Kit mit Inherits sieht das so aus:

```yaml
documents:
  - skills/cve-analysis/SKILL.md     # vom Top-Layer
settings:
  - ai.alias.default.analyze
inheritArtefacts:
  - name: c-development
    documents:
      - skills/code-review/SKILL.md  # vom c-development Inherit, nicht vom Top überschattet
    settings:
      - format.tabwidth
  - name: security-base
    documents:
      - skills/threat-modeling/SKILL.md
```

Jeder Pfad/Key/Name steht **genau einmal** im Manifest — entweder im Top-Abschnitt oder in **einer** `inheritArtefacts`-Entry. Layer, die durch spätere Layer komplett überschattet wurden, fehlen.

`origin.commit` ist bei `file://`-Quellen leer (es gibt keine SHA), bei git-Quellen die SHA des HEAD nach Clone-Zeitpunkt.

---

## 5. End-to-End mit curl

Auth-Token holen (Beispiel — siehe `specification/identity-credentials.md` für Details):

```bash
TENANT=demo
USER=hummel
PASS=...

TOKEN=$(curl -s -X POST -H 'Content-Type: application/json' \
  -d "{\"username\":\"$USER\",\"password\":\"$PASS\"}" \
  http://localhost:8080/brain/$TENANT/access/$USER | jq -r .accessToken)
```

Status:

```bash
curl -s -H "Authorization: Bearer $TOKEN" \
  http://localhost:8080/brain/$TENANT/admin/kits/myproject/status
```

Install:

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{
    "source": { "url": "/tmp/test-kit" }
  }' \
  http://localhost:8080/brain/$TENANT/admin/kits/myproject/install | jq
```

Erwartete Antwort (gekürzt):

```json
{
  "kitName": "test-kit",
  "mode": "INSTALL",
  "documentsAdded": ["skills/hello/SKILL.md", "onboarding.md", "recipes/quickcheck.yaml"],
  "settingsAdded": ["ai.alias.default.fast", "tracing.llm"],
  "toolsAdded": ["grep-codebase"]
}
```

Update mit Prune:

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{ "source": { "url": "/tmp/test-kit" }, "prune": true }' \
  http://localhost:8080/brain/$TENANT/admin/kits/myproject/update | jq
```

Apply (kein Manifest):

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{ "source": { "url": "/tmp/test-kit" }, "keepPasswords": true }' \
  http://localhost:8080/brain/$TENANT/admin/kits/myproject/apply | jq
```

Export (zurück in ein git-Repo, **nicht** auf Folder-URL — JGit-Push braucht ein echtes Remote):

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{
    "url": "https://github.com/me/my-kit.git",
    "branch": "main",
    "token": "ghp_…"
  }' \
  http://localhost:8080/brain/$TENANT/admin/kits/myproject/export | jq
```

---

## 6. Test über das Web-UI

```bash
# Backend
cd vance/vance-brain && mvn spring-boot:run

# Web-Dev-Server (separates Terminal)
cd repos/vance/client && pnpm --filter @vance/vance-face dev
```

Im Browser:

1. Login → **Scopes**-Editor öffnen.
2. In der Sidebar ein Projekt wählen.
3. Kit-Card im Detail-Pane:
   - **Kein Kit installiert** → Buttons _Install…_ + _Apply…_.
   - **Kit aktiv** → Manifest-Daten + Buttons _Apply…_ + _Export…_ + _Update…_.
4. Modal ausfüllen (URL Pflicht für Install/Apply, optional für Update/Export — Felder werden aus Manifest vorausgefüllt).
5. Submit → Kit-Card aktualisiert, „Last operation"-Block zeigt das Diff.

---

## 7. Inherit-Chain testen

Mehrlagiges Test-Setup (alles lokal, ohne git):

```
/tmp/base-kit/
  kit.yaml             # name: base, inherits: []
  documents/baseline.md
  settings/feature.flag.yaml   # value: false

/tmp/feature-kit/
  kit.yaml             # name: feature, inherits: [{ url: /tmp/base-kit }]
  settings/feature.flag.yaml   # value: true   ← überschreibt base
  documents/feature.md
```

Install via `url: /tmp/feature-kit`. Erwartet:

- Project hat `baseline.md` (aus base) **und** `feature.md` (aus feature).
- Setting `feature.flag` = `true` (feature gewinnt — last-layer-wins).
- Manifest `documents: [feature.md]`, `settings: [feature.flag]` (Top-Layer).
- Manifest `inheritArtefacts: [{ name: base, documents: [baseline.md] }]` — `baseline.md` ist klar als „aus base" markiert.
- Manifest `resolvedInherits: ["base"]`.

**Prune-Test mit Inherit-Removal:** `baseline.md` aus `/tmp/base-kit/documents/` löschen, dann

```bash
curl -s -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{ "source": { "url": "/tmp/feature-kit" }, "prune": true }' \
  http://localhost:8080/brain/$TENANT/admin/kits/myproject/update | jq
```

Erwartet: `documentsRemoved: ["baseline.md"]`. Das funktioniert, weil das alte Manifest `inheritArtefacts.base.documents = [baseline.md]` listet und der neue Build-Tree den Pfad nicht mehr enthält.

Cycle-Test: zwei Kits, die sich gegenseitig in `inherits` referenzieren → Install schlägt mit `inherit cycle detected at <url>|<path>` fehl.

---

## 8. PASSWORD-Settings + Vault

Setup:

1. Lokal mit dem Server-Code ein PASSWORD-Setting verschlüsseln. Schnell-Skript via JShell:

   ```java
   import de.mhus.vance.shared.crypto.AesEncryptionService;
   System.out.println(AesEncryptionService.encryptWith("supersecret", "vault-pass-123"));
   ```

2. Den Output in `settings/api.key.yaml` legen:

   ```yaml
   type: PASSWORD
   value: <output-aus-jshell>
   ```

3. Install mit `vaultPassword: vault-pass-123`. Server transcryptet auf den Server-Schlüssel und persistiert.

4. Falsches Vault-PW → das Setting landet in `result.skippedPasswords`, alle anderen Artefakte werden trotzdem installiert.

5. Export mit demselben Vault-PW: das Setting wird mit dem Vault-PW in das `settings/api.key.yaml` im Export-Repo geschrieben — Plaintext verlässt den Server nie.

### 8.1 Ohne Vault-PW: `encoding: plain`

Ein Setting kann das Credential auch direkt tragen:

```yaml
type: PASSWORD
encoding: plain
value: "sk-live-abc"
```

Der Server verschlüsselt es beim Ankommen mit dem Server-Key; kein Vault-PW im Spiel. **Nur aus ODE-Quellen** — aus einem Git- oder Folder-Kit bricht der Install mit `kit source '…' is of type GIT and may not deliver a credential in the clear`. Der Grund steht in [kits.md §8.1](../specification/public/kits.md): ein ODE-Bundle wird pro Anfrage gebaut, es gibt keine liegende Kopie, die ein Vault-PW schützen könnte.

Zum Testen der abgelehnten Richtung reicht ein Folder-Kit mit der Zeile — die erlaubte Richtung braucht einen ODE-Host (`vance-ode-kit`), lokal am einfachsten hrafnagud.

`hasEncryptedSecrets` bleibt bei so einem Kit **false**: das Flag fragt, ob der Install ein Vault-PW braucht, nicht ob das Kit ein Credential liefert.

---

## 9. Häufige Fehlerbilder

| Fehler-Body | Ursache |
|---|---|
| `missing kit.yaml at …` | URL/Path zeigt nicht auf das Kit-Root, oder die Datei heißt anders |
| `kit.yaml: missing required field 'name'` | Pflichtfeld fehlt — `name` und `description` sind Pflicht |
| `inherit cycle detected at …` | Inherit-Schleife |
| `project … already has an active kit` | Bei `install` — vorher uninstallen oder `update` nutzen |
| `project … has no active kit — install first` | Bei `update` — erst `install` |
| `tool …: missing required field 'type'` | Tool-YAML hat kein `type` (Pflicht für `ServerToolService.create`) |
| `Server tool already exists` | Tool-Name kollidiert mit einem bereits angelegten Tool außerhalb des Kit-Manifests; manuell entfernen |
| `vault password is required to export password-settings` | Manifest enthält PASSWORD-Settings, Export-Request ohne `vaultPassword` |
| `… may not deliver a credential in the clear: […] declare 'encoding: plain'` | `encoding: plain` in einem Kit, das nicht aus einer ODE-Quelle kommt (§8.1) |
| `unknown setting encoding 'plian'` | Tippfehler in `encoding:` — bewusst hart, statt still auf `vault` zurückzufallen |
| `encoding is only meaningful for an encrypted setting type` | `encoding:` auf einem `STRING`/`INT`-Setting |

---

## 10. Workspace-Inspektion

Tmp-Verzeichnisse pro Kit-Operation liegen unter `${java.io.tmpdir}/vance-kits/<purpose>-<uuid>/` (override per `vance.kit.workspace`). Bei Crashes bleibt der Dir liegen — gut für Forensik:

```bash
ls -la /tmp/vance-kits/ | head
```

Bei Erfolg räumt der `KitService` selbst auf.

---

## Referenzen

- [`specification/public/kits.md`](../specification/public/kits.md) — vollständige Spec (Konzept, Schema, Operationen, Crypto, UI-Form, Nicht-Features)
- [`specification/public/settings-system.md`](../specification/public/settings-system.md) — Setting-Scopes & Cascade
- [`specification/public/server-tools.md`](../specification/public/server-tools.md) — Tool-Schema (für `tools/<name>.tool.yaml`)
- `vance-brain/.../kit/KitService.java` — public API
- `vance-brain/.../kit/KitAdminController.java` — REST
- `vance-brain/.../tools/kit/Kit*Tool.java` — fünf LLM-Tools
- `vance-face/.../scopes/ScopesApp.vue` + `useKitAdmin.ts` — Web-UI

---

## Automatisierter Test: `KitImportTest`

Liegt im ai-test-Modul (`qa/ai-test`, Workbench-Root, **nicht** im vance-Reactor). Phase 1 testet **nur Import**; Export-Round-Trip kommt später (siehe „Open Points" am Ende).

### Fixture

Statisches Kit unter `qa/kits/test-kit-v1/` (und `test-kit-v2/`, `parent-kit/` für Inherits-Cascade):

```
test-kit/
├── kit.yaml                  Kit-Descriptor (hasEncryptedSecrets: true)
├── documents/
│   └── intro.md              Markdown mit Marker `test-kit-intro-v1`
├── settings/
│   ├── api_endpoint.yaml     STRING — Plaintext
│   └── api_token.yaml        PASSWORD — Placeholder, wird zur Laufzeit
│                             mit AES-GCM(vault-pass) frisch geschrieben
└── tools/
    └── echo_tool.tool.yaml   HTTP-Tool-Definition
```

Die statische Fixture funktioniert für alles AUSSER dem PASSWORD-Setting:
AES-GCM ist nicht stabil reproduzierbar (Random-IV). Beim Test-Setup wird
die Fixture nach `target/ai-test/test-kit-source/` kopiert und
`api_token.yaml` mit
`AesEncryptionService.encryptWith("test-kit-secret-value", VAULT)`
neu geschrieben.

### Was der Test prüft

1. JWT minten (`wile.coyote` / Tenant `acme`)
2. Scratch-Kit unter `target/ai-test/test-kit-source/` anlegen + Vault-Encrypt
3. `POST /brain/acme/admin/kits/giant-slingshot/install` mit `file://`-URL und Vault-Pass
4. Response-Asserts: `documentsAdded=[intro.md]`, `settingsAdded=[api_endpoint, api_token]`, `toolsAdded=[echo_tool]`, `skippedPasswords=[]`
5. Mongo-Asserts:
   - `documents`: `intro.md` mit Marker im `inlineText`
   - `documents`: `_vance/kit-manifest.yaml` als Spezial-Dokument vorhanden
   - `settings`: 2 Einträge mit `referenceType=project, referenceId=giant-slingshot`
   - PASSWORD-Wert NICHT identisch mit Vault-Ciphertext aus dem File (= Server-Re-Encrypt funktioniert)
   - `server_tools`: 1 Eintrag mit `name=echo_tool, type=http`

### Lauf

```bash
scripts/qa.sh test -Dtest=KitImportTest
```

Brain-Boot ~5 s, Test ~3 s. Foot wird nicht gebraucht — alles geht über die Admin-REST-API.

### Open Points (Phase 2+)

- **Export-Round-Trip**: Heute nimmt `KitExporter` nur HTTPS-Git-Remotes. Für lokales Round-Trip-Testing müsste `file://` für lokale Bare-Repos akzeptiert werden — kleine Änderung in `KitRepoLoader.isFolderUrl` / `openForWrite`.
- **Inherits-Cascade**: Test deckt nur Single-Layer-Kit ab. Multi-Layer (kit-A inherits kit-B) bräuchte zwei Fixturen.
- **Recipes / Skills / Prompts**: Sobald `KitInstaller` diese Subdirs supported, kommen sie als zusätzliche Test-Assertions dazu.
