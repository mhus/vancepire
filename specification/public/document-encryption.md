# Vancetope — Dokument-Verschlüsselung (age)

> Dokumente, deren Inhalt der Server **nie im Klartext sieht**. Eine Datei `bericht.md.age` speichert ausschließlich armored age-Ciphertext; Ver- und Entschlüsselung laufen vollständig im Client (Web-UI zum Bearbeiten, Foot zum Ansehen, Standard-`age`-CLI überall sonst). Der Schlüssel bleibt beim User. age ist die **zweite** Schranke auf dem Inhalt — die Server-ACL bleibt die erste.
>
> Siehe auch: [document-lock](document-lock.md) | [document-versioning](document-versioning.md) | [documents-channel](documents-channel.md) | webdav | [server-tools](server-tools.md)

---

## 1. Zweck & Abgrenzung

**Problem.** Backups, Mongo-Admin-Zugriff, WebDAV-Sync-Ziele, LLM-Kontext, RAG-Index: viele Stellen sehen Dokumentinhalte, die nur der Eigentümer lesen soll. Rechte-Schranken (Tenant/Projekt/Permission) regeln *wer überhaupt* zugreift — hier geht es um *selbst der Server sieht den Inhalt nicht*.

**Lösung.** Ein Dokument-Kind `age` trägt ausschließlich Ciphertext. Der Server verwaltet Metadaten und Bytes, ohne sie deuten oder öffnen zu können. Clients entschlüsseln lokal: die Web-UI öffnet den normalen Editor *im Inneren* des Ciphertexts, Foot zeigt den Klartext an, und eine per WebDAV gezogene Datei ist ein gültiges age-File für `age -d`.

**Bedrohungsmodell — was es schützt:** Inhalt at rest (Server, Mongo, Backups, Admin-Zugriff, WebDAV-Konsumenten ohne Schlüssel, LLM-Tools/Summary/RAG — die letzten per Ausschluss, siehe §4).

**Was es nicht schützt:** einen kompromittierten Client (Plaintext liegt im Editor — inhärent), Metadaten (Pfad, Titel; die Doppel-Extension verrät den Innentyp — bewusst, sonst unbedienbar), Verfügbarkeit (der Server kann Ciphertext löschen), den Transport (TLS-Aufgabe).

**Abgrenzung zum [Document-Lock](document-lock.md):** der Lock fängt *Unfälle* ab (weiche Sperre, krypto-frei). Age macht *dem Server* den Inhalt unzugänglich — wer den Schlüssel hat, schreibt trotzdem normal.

## 2. Format

[age v1](https://age-encryption.org/v1) (C2SP), ausschließlich das **armored** Textformat:

```
-----BEGIN AGE ENCRYPTED FILE-----
YWdlLWVuY3J5cHRpb24ub3JnL3YxCi0+IF...
...
-----END AGE ENCRYPTED FILE-----
```

**Warum armored statt Binärformat.** Der Ciphertext läuft durch dieselben Text-Nahten wie jeder Dokumentkörper: `/content`-Endpunkte, Versions-Archive, Diff, WebDAV. PEM-artiger Text funktioniert dort ohne eine Änderung — und ist die einzige Form, in der eine per WebDAV synchronisierte Datei für `age -d` direkt brauchbar bleibt. Der ~35 % Base64-Overhead ist für Text-Dokumente irrelevant.

**Standardumfang v1:** X25519-Recipients (`age1…`) und scrypt-Passphrases (Workfactor 18). Bewusst draußen: ssh-Stanzas und die typage-Extras (WebAuthn-Passkeys, Post-Quantum) — beides nicht im Standardformat, bricht die CLI-Interop.

**Interop ist Konstruktionsmerkmal:** die Referenz-Go-CLI erzeugt die eingecheckten Test-Fixtures, die TS- und Java-Implementierungen müssen sie lesen (und die Gegenrichtung per `age -d`). Ein Vance-verschlüsseltes Dokument ist außerhalb von Vance ein normales age-File.

## 3. Datenmodell

Das Dreiklang **kind `age` — MIME `application/age+armored` — Endung `.age`**. Der MIME ist unsere eigene Wahl (nichts registriert); er muss nur überall gleich ankommen. Alle drei Marker entstehen voneinander abgeleitet: Endung → MIME (Upload/WebDAV-Mapping), MIME → Kind (Header-Anwendung), Endungs-Anhängung erzwingt der `doc_encrypt`-Tool-Weg.

**Body** ist der armored Ciphertext als Bytes im StorageService — exakt wie jeder andere Textkörper. `GET/PUT /documents/{id}/content` unverändert.

**Server-Invariante — Armor-Form-Guard.** Ein Dokument mit `kind: age` speichert *nur* armored Ciphertext. Jeder Schreibpfad (`create` mit Stream-Peek auf die erste Zeile, `replaceContent`, `update`, `replaceBinaryContent`) verweigert Plaintext mit einer benannten `AgeContentException` (REST: 400, WebDAV-Upload wie auch Content-PUT). Das ist die eine Regel, die jeden Leser den Body ohne Key-Roundtrip vertrauen lässt — und die klassische Datenverlust-Bahn (Plaintext über `geheim.md.age` gespeichert) endet in einem benannten Fehler statt in stiller Zerstörung des Ciphertexts.

**Innentyp.** Die Doppel-Extension (`bericht.md.age`) ist der *Hinweis* auf den inneren Typ — kein Pflichtfeld. Verbindlich erkannt wird der Innentyp erst vom Client, nach dem Entschlüsseln, per normalem Kind-Sniffing auf dem Plaintext (Front-Matter `$meta.kind` etc. — alles Bestehende, unverändert). Der Server weiß vom Innentyp nichts. Regressionstest sichert, dass der Armor-Header nicht als Front-Matter fehlinterpretiert wird.

**Kind-Mirror-Skip.** Andere Kinds spiegeln ihr Kind aus dem Body-Header in das Document-Feld. Ein age-Body kann sein Kind nicht deklarieren — ohne Skip würde jeder Save das Feld auf `null` ziehen. Skip-Kriterium: Age-MIME bzw. gesetztes Kind `age`.

## 4. Server-Verhalten — Verwaltung ohne Krypto

Der Server **verschlüsselt und entschlüsselt nichts** und bekommt keine Crypto-Entscheidung zu sehen: er speichert, versioniert, verschiebt, serviert Bytes. Architektur-Aussage, nicht Bequemlichkeit — wäre der Schlüssel auf dem Server, schützte das Feature nur vor DB-Reads, nicht vor dem Server.

Inhaltslesende Server-Features schließen age-Docs **benannt** aus:

| Feature | Verhalten |
|---|---|
| `autoSummary` | mime-basiert ausgeschlossen |
| RAG (`ragEnabled`, Claim-Queries) | ausgeschlossen (Jaglan-Muster: nicht per Flag erreichbar) |
| `doc_read` / `doc_read_lines` / `doc_concat` / `doc_grep` / `foreign_doc_read` | benannte Verweigerung: „age-encrypted, Klartext existiert nur im Client des Users; in der Web-UI öffnen" |
| `doc_grep_path` / `rag_add_path` | still übersprungen + Beschreibungshinweis |
| `doc_write` / `doc_edit` / `doc_append` / `doc_replace_lines` | verweigern — der Agent könnte Ciphertext nur mit Plaintext zerstören |
| `doc_create_kind` mit `kind: age` | verweigert (modellgenerierter Body wäre Plaintext); *Durchreichen* echter Armored-Bytes über `doc_write` ist erlaubt (Workspace-Kopie) |
| `doc_info` | `statsUnavailable` statt Zeilen/Wörter über Chiffretext |

**Unverändert funktionieren** (alles kopiert nur Bytes): Versions-Archive, Trash, Rename, Move, Copy, WebDAV-Auslieferung (liefert Ciphertext — Feature: `age -d` lokal), Pfad-/Titel-Suche (liest Metadaten). Einbettungen (Chat-Embeds, Canvas-Doc-Nodes, Binder) zeigen nur eine „verschlüsselt"-Karte — kein Decrypt in fremden Renderern.

## 5. Clients

### 5.1 Web-UI (Cortex)

**Age ist ein Content-Transform, kein eigener Editor.** Öffnen: Content laden → dearmor → decrypt (Session-Schlüssel) → Innentyp erkennen → das Tab-Modell trägt die *inneren* kind/mime → normale Binding-Auflösung. Ein entschlüsseltes Markdown öffnet den Code-Editor mit Preview, ein workpage den Block-Editor. Ohne Schlüssel: gesperrte Ansicht (`AgeDocumentView`) mit Chiffre-Preview und Unlock-Form; nur der *locked* Zustand läuft über die Kind-Registry (bedient Cortex und Embeds mit einem Eintrag).

**Schlüssel-Store** (Pinia, **nur Speicher**): mehrere Identitäten und Passphrases parallel, beim Decrypt werden alle probiert; die passende wird fürs Re-Verschlüsseln gemerkt. Identitäten vor Passphrases (X25519 ist Millisekunden, scrypt bewusst ~1 s CPU pro Verschlüsselung). Kein localStorage — nach Reload neu importieren, das ist der bewusste Preis. Der Schlüssel verlässt den Browser nie.

**Manueller Save.** Jeder Save erzeugt komplett neuen Ciphertext — ein 3-Way-Merge über Ciphertext wäre Merge über Rauschen. Deshalb: **kein Autosave** für age-Tabs, Save explizit (🔐-Button, Ctrl+S, File→Save). Der `documents`-Channel bleibt abonniert: changed bei cleanem Tab → silent Reload + Re-Decrypt; bei dirty → Banner („verwerfen & neu laden" vs. „eigene Version speichern"); If-Match-409 als Race-Fallback. Run-Controls und JS-Tool-Aktionen sind ausgeblendet (das Backend lädt den Body serverseitig = Chiffretext).

**Actions → Encrypt / Decrypt** — die dauerhafte Umwandlung: `text.md` ⇄ `text.md.age`, **neue Datei im selben Ordner, das Original bleibt unangetastet** (v1; aufräumen macht der User). Encrypt verschlüsselt auf die Session-Identitäten — ohne Schlüssel ist der Dialog der erste Berührungspunkt: Einfügen, **Generieren (Keygen-Datei herunterladen — ohne sie ist das Dokument später nicht lesbar)** oder Passphrase (mit Kosten-Hinweis). Decrypt braucht den Schlüssel wie jeder Leser. Ziel belegt → Server-409 als klare Meldung. Ein neues age-Dokument anlegen = Dokument schreiben + Encrypt; kein eigener Scaffold.

### 5.2 Foot

`/ui-documents` → View: age-Docs entschlüsseln vor der Anzeige — Passphrase (maskierter Prompt) oder Identity-Datei (Default-Pfad aus dem Setting `vance.age.identity-file`; alle `AGE-SECRET-KEY-1`-Zeilen werden probiert, wie `age -i`). Falscher Schlüssel → Dialog + Retry, Abbruch endet ohne Änderung. **Download bleibt verschlüsselt** — die heruntergeladene Datei ist ein gültiges age-File. Foot schreibt nie verschlüsselten Content (kein Encrypt in v1).

### 5.3 Agenten-Tool `doc_encrypt`

Ein Tool, zwei Modi wie `doc_write`: `fromPath` (bestehendes Klartext-Dokument) oder `content` (generierter Text) — plus `recipients`.

- **`recipients` sind rohe `age1…`-Public-Keys** — öffentliche Schlüssel sind chat-sicher, der User pastet sie ins Gespräch. **Niemals Passphrasen als Tool-Parameter**: sie landeten im Verlauf und im Session-Memory. Passphrase-Verschlüsselung bleibt Menschen-Sache (Web-UI-Dialog).
- `toPath` defaultet auf `<fromPath>.age`; fehlende Endung wird angehängt (Endung↔MIME↔Kind-Dreiklang bleibt gewahrt).
- Quelle bleibt unangetastet; age-verschlüsselte Quelle → klare Verweigerung (Re-Encrypt bräuchte den Private Key, den nur der User hat).
- Ziel wird **nie überschrieben** — der Agent kann nicht prüfen, was er zerstören würde; 409 mit Wechsel-Hinweis.
- Metadaten: `primary=false`, `deferred=true` — taucht erst bei Bedarf im Manifest auf. Manual `age-encryption` (triggers + die tragenden Regeln: Private Key verlässt den User nie, Passphrase nie in den Chat, woher kommt der Recipient) über `manual_read` verlinkt.

## 6. Schlüssel-Verwahrung

| Ort | Lebensdauer | Zweck |
|---|---|---|
| Web-UI Key-Store | Browser-Speicher, Session | Entschlüsseln + Re-Verschlüsseln beim Save |
| Keygen-Download | Datei beim User | Backup der erzeugten Identität |
| Foot-Identity-Datei | Datei beim User, Pfad als Setting | Ansehen in `/ui-documents` |
| Chat-Verlauf | — | nur `age1…`-Public-Keys, niemals Secrets oder Passphrasen |

Der Server hat keine Schlüsselablage. Metadaten (Pfad, Titel, Extensions) bleiben lesbar — das ist das bestätigte Threat-Modell, randomisierte Namen wären „echtes" E2EE, aber unbedienbar.

## 7. Verworfen / v2-Kandidaten

- **`participants`-Auflösung** (Nutzernamen statt Keys): v1 hat kein Key-Verzeichnis. Mit einem Public-Key-Verzeichnis (v2-Kandidat: `_user_*`-Projekt-Setting + „auf Projektmitglieder verschlüsseln") kann das Tool zusätzlich Namen akzeptieren — die Recipienten-Form bleibt als universeller Fallback, kein API-Bruch.
- Passphrase-Wechsel / Re-Encrypt auf andere Recipients (Key-Rotation).
- Plaintext-3-Way-Merge für Live-Collab auf age-Docs.
- Binäre Innendateien (`bild.png.age` → ImageView nach Decrypt), ssh-Stanzas, Web Worker für scrypt.

## 8. Implementierungs-Referenzen

| Layer | Datei |
|---|---|
| Kontrakt-Konstanten | `vance-api/.../api/documents/AgeDocumentKind.java` — kind/MIME/Endung/Armor-Marker |
| Markerverwaltung | `vance-shared/.../document/DocumentService.java` — `mimeFromPath`, `applyHeader`-Age-Zweig, Kind-Mirror-Skip, RAG/Summary-Excludes, Armor-Form-Guard, `AgeContentException` |
| Kind-Erkennung | `vance-shared/.../document/kind/AgeKindHandler.java` (Armor-Marker, Priority 5) |
| Upload-Mapping | `vance-brain/.../documents/DocumentController.java` — `.age` bei octet-stream; `AgeContentException` → 400 |
| Tool-Guards | `vance-brain/.../tools/document/AgeDocumentGuard.java` |
| Agenten-Tool | `vance-brain/.../tools/kinds/DocEncryptTool.java` + `_vance/manuals/age-encryption.md` |
| Java-Crypto-Fassade | `vance-age/` — `AgeCipher`, `AgeKeys`, `AgeSecrets` (jagged; konsumiert von foot **und** brain) |
| TS-Crypto | `client/packages/age/` (`@vance/age`) — Wrapper um typage, Konstanten-Zwilling von `AgeDocumentKind`, Go-CLI-Fixtures |
| Cortex | `vance-face/.../cortex/ageDocument.ts`, `stores/ageKeyStore.ts`, `kindViews/AgeDocumentView.vue`, `components/AgeTransformDialog.vue` |
| Foot | `vance-foot/.../command/UiDocumentsCommand.java` — `decryptForView` |
| Tests | `vance-shared` `DocumentServiceAgeTest`, `vance-brain` `AgeDocumentGuardTest` / `DocEncryptToolTest`, `vance-age`/`@vance/age` Unit + Interop, `qa/ai-test` `AgeEncryptionE2ETest` |
