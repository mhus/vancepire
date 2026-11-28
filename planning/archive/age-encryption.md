# Age — Client-seitige Dokument-Verschlüsselung

Status: **Fertig gebaut, E2E-getestet** (2026-09-07). Produkt-Wahrheit: `specification/public/document-encryption.md`;
dieser Track hält Herleitung, Begründungen und verworfene Wege.

Ziel: Dokumente, deren Inhalt der Server **nie im Klartext sieht**. Ver- und Entschlüsselung
laufen ausschließlich im Client — Web UI (Cortex) fürs Editieren, Foot fürs Ansehen. Als Format
dient ausschließlich das **armored** (PEM-artige Text-)Format von [age v1](https://age-encryption.org/v1).

Kein Persona-Name (anders als Jaglan/Milliways): „age" ist ein externer Standard mit eigenem Namen —
wie beim Mime-Typ zählt hier, dass der Name das externe Ökosystem meint, nicht eine Vance-Instanz.

## 0. Ziel und Nicht-Ziele

**Ziele (v1)**

- Ein Dokument `text.md.age` speichert nur Ciphertext; Server, DB, Backups und WebDAV-Konsumenten
  sehen ihn nie im Klartext.
- Öffnen im Cortex: entschlüsseln, Innentyp erkennen (z. B. Markdown → Code-Editor mit Preview),
  bearbeiten, **manuell speichern** (re-verschlüsselt).
- Ansehen im Foot: `/ui-documents` → View entschlüsselt; Download bleibt verschlüsselt.
- Dauerhafte Verwandlung über **Actions → Encrypt / Decrypt**: neue Datei, Original bleibt.
- Interop mit dem Standard-`age`/`rage`-CLI — eine per WebDAV gezogene Datei ist überall lesbar.

**Nicht-Ziele (v1, teils v2 in §9)**

- Keine serverseitige Krypto — der Brain verschlüsselt und entschlüsselt nichts, bekommt keine
  Crypto-Dependency. Das ist Architektur-Aussage, nicht Bequemlichkeit.
- Kein Key-Verzeichnis am Server (§1.8), kein Mehrbenutzer-Sharing-Workflow, kein Key-Rotation.
- Keine Live-Collab auf verschlüsselten Docs: kein Autosave, kein 3-Way-Merge (§1.5).
- Innere Typen v1: **Textformate** (markdown, workpage, yaml, json, code). Binärdateien trägt das
  Format zwar, aber Viewer/Sniffing wären blob-fähig zu bauen — v2.
- Keine ssh-Recipient-Stanzas, keine typage-Extras (WebAuthn-Passkeys, Post-Quantum-Hybrid) —
  beides nicht im Standardformat, bricht die CLI-Interop.

## 1. Entscheidungen der Konzeptrunde

| # | Entscheidung | Warum |
|---|---|---|
| 1 | Krypto ausschließlich im Client | Sonst bräuchte der Brain den Schlüssel — dann schützt es nur vor DB-Reads, nicht vor dem Server. |
| 2 | Nur das armored Format | Text-Pipeline (Content-Endpunkte, WebDAV, Diff, Versions-Archive) bleibt unangetastet; Interop mit `age`/`rage`-CLI; ~35 % Base64-Overhead ist für Text-Dokumente irrelevant. |
| 3 | age v1 Standard: X25519 + scrypt-Passphrase | Das vollständige Standardformat, von allen vier Implementierungen getragen. |
| 4 | X25519-Identität ist das Primärmodell zum Verschlüsseln | Kosten-Asymmetrie: X25519-Encrypt kostet Millisekunden, scrypt bewusst ~1 s CPU **pro Verschlüsselung** (neuer Salt). Passphrase ist zum Öffnen externer Dateien gleichwertig und als Verschlüsselungs-Ziel mit manuellem Save tolerabel — aber nicht der empfohlene Weg. |
| 5 | **Manueller Save** für age-Docs statt Autosave | Jeder Save erzeugt komplett neuen Ciphertext → 3-Way-Merge wäre Merge über Chiffre, sinnlos; die Live-Features sind für diesen Typ nicht sauber zu bekommen. Einfacher Weg: Save-Button, changed-Push nur „reload oder Banner" (§5.3). |
| 6 | Actions → Encrypt / Decrypt als dauerhafte Umwandlung, **neue Datei, Original bleibt** | `text.md` → `text.md.age` und zurück. Aufräumen kann der User selbst — keine implizite Löschung in v1. |
| 7 | Key-Verwaltung v1 minimal | Web UI: Session-Key-Store (nur Speicher). Foot: Prompt pro View. Kein Server-Roundtrip, keine Persistenz. |
| 8 | Public-Key-Verzeichnis im `_user_*`-Projekt → **v2** | Die Idee trägt (Public Keys sind unbedenklich als Setting speicherbar, „auf Projektmitglieder verschlüsseln" wird möglich) — aber erst mit Multi-Key-Verwaltung plus Erstellungs-/Import-UI (z. B. Setting-Form-Template) lohnenswert. |
| 9 | Foot-Download bleibt verschlüsselt | Die heruntergeladene Datei ist ein gültiges age-File, mit jedem Tool dekodierbar. Konsistent, kein Sonderfall. |
| 10 | Metadaten bleiben lesbar (Pfad, Name, Titel; Doppel-Extension verrät den Innentyp) | Bestätigtes Threat-Modell (§8). Randomisierte Namen wären „echtes" E2EE, aber unbedienbar. |

## 2. Warum age, warum armored

**Warum age.** Kleines, modernes, spezifiziertes Format (age-encryption.org/v1, C2SP) von Filippo
Valsorda — ohne Zertifikats-Hierarchie, ohne Web of Trust, ohne Algorithmen-Verhandlung. Das
Ökosystem hat Referenz-Implementierungen auf allen vier Plattformen, die Vance berühren:

| Plattform | Implementierung | Rolle in Vance |
|---|---|---|
| Referenz (Go) | `age`-CLI | erzeugt die Test-Fixtures, ist der Interop-Beweis (§7) |
| TypeScript | [`age-encryption`](https://github.com/FiloSottile/typage) (typage, FiloSottile selbst) | Web UI |
| Java | [`com.exceptionfactory.jagged`](https://github.com/exceptionfactory/jagged) | Foot |
| Rust | `rage`-CLI | keiner — bestätigt aber, dass das Format lebendig ist |

**Warum armored.** Der Binärformat-Weg würde am Storage nichts ändern (Bytes sind
Bytes), aber an jeder Text-Naht: WebDAV-Consumer, Diff-Ansichten, Versions-Archive, der
`/content`-Endpunkt als Text. Armored ist PEM-artiger Text (`-----BEGIN AGE ENCRYPTED FILE-----`),
funktioniert dadurch über die bestehende Pipeline ohne eine Änderung — und ist nebenbei die
einzige Form, in der ein per WebDAV synchronisiertes Dokument als Datei für `age -d` brauchbar
bleibt.

**Verworfen:** PGP/GPG (Komplexität, kein sauberes Browser-/Java-Ökosystem, Key-Signing-Modell
unpassend), Eigenbau-Format (Interop wäre verloren, und „eigene Krypto" ist kein Ziel), libsodium
sealed boxes (kein Text-Format, kein Multi-Recipient-Standard).

## 3. Dependencies

**TypeScript — `age-encryption` 0.3.x (typage).**
BSD-3-Clause, ESM-only, ES2023, Browser + Node 20+. Deps nur die noble-Bibliotheken
(ciphers/curves/hashes/scure-base) — reines JS, braucht kein WebCrypto-X25519, läuft also auch in
Workern. Armor ist eingebaut (`age.armor.encode/decode`), X25519 und Passphrase sind Standard-v1.
Bewusst ungenutzt: WebAuthn-Passkeys und Post-Quantum-Hybrid (typage-Extrawürste, nicht im
Standardformat).

**Platzierung:** eigenes Workspace-Package `packages/age/` → `@vance/age`. Nicht in
`@vance/shared`, weil der noble-Dep-Baum nicht jeden Consumer (capture, facelift-bridge) mitziehen
soll; `@vance/age` ist der dünne Wrapper um encrypt/decrypt/armor + Identity-Parsing
(`AGE-SECRET-KEY-1…`) + Innertyp-Sniffing und die vitest-Heimat der Krypto-Tests.
pnpm-Lockfile-Reconcile nicht vergessen (face.md-Fußangel).

**Java — `com.exceptionfactory.jagged` 1.0.0 (Apache-2.0, Maven Central).**
Module `jagged-api` + `jagged-framework` (Armor + Streaming-Channels) + `jagged-x25519` +
`jagged-scrypt` — **nur in `vance-foot`**. Pure JCA, keine transitiven Dependencies, Java 21+
(Vance fährt 25). `jagged-ssh` bewusst nicht mitgenommen (§0).

**Der Brain bekommt keine dritte Krypto-Dependency** — er speichert, versioniert, verschiebt und
serviert Bytes, mehr nicht (§4).

## 4. Datenmodell & Server — Verwaltung ohne Krypto

Der Server lernt das Dokument nur als Metadaten-Marker kennen:

- **Kind `age`**, MIME `application/age+armored`, Endung `.age`. Der MIME ist unsere eigene Wahl
  (nichts registriert); er muss nur überall gleich ankommen: Upload-Mapping und WebDAV
  („MIME aus Endung") ergänzen.
- **Body** ist der armored Ciphertext als Bytes im `StorageService` — exakt wie jeder andere
  Textkörper auch („inline→storage migration"). `GET/PUT /documents/{id}/content` unverändert.
- **Kind-Mirror-Skip.** Der `DocumentService` spiegelt bei Saves das Kind aus dem Body
  (`$meta.kind` JSON/YAML, Front-Matter Markdown, `{Json,Yaml,Markdown}HeaderStrategy`). Ein
  age-Body kann sein Kind nicht deklarieren — ohne Skip würde jeder Save das Feld auf `null`
  ziehen. Skip-Kriterium: MIME `application/age+armored` bzw. gesetztes Kind `age`.
- **Innentyp-Erkennung** (Client-Sache, aber hier festgehalten): Doppel-Extension
  `bericht.md.age` ist der **Hinweis** (kein Pflichtfeld — Extensions können fehlen), danach
  Sniffing über `readKindFromBody(plaintext, innerMime)` auf dem entschlüsselten Body: workpage
  (Front-Matter `kind:`), canvas (`$meta`), compose, … alles Bestehende funktioniert unverändert,
  weil der Plaintext ein ganz normaler Dokumentkörper ist. Regressionstest: Armor-Header wird
  **nicht** als Front-Matter fehlinterpretiert (Regex verifiziert — `-----BEGIN` matcht `^---\s*\n`
  nicht; trotzdem absichern).
- **Binding im Client:** age-Eintrag matcht auf `kind === 'age'` **oder** MIME — doppelt gehalten,
  damit auch ein per WebDAV hochgeladenes `.age` ohne gesetztes Kind den age-Tab bekommt.

**Server-Features, die den Inhalt lesen würden — benannt ausgeschlossen:**

- `autoSummary` ist mime-basiert → mit dem neuen MIME automatisch draußen (Test ergänzen).
- RAG / Deep-Review: `ragEnabled` für age-Docs `false`, aus Claim-Queries ausschließen
  (Jaglan-Muster), `lastDeepReviewed*` nie anfassen.
- Knowledge-Graph / Insights / Dokument-Summary-Treiber: am MIME erkennen und auslassen.
- **LLM-Tools** (`doc_read`, `doc_grep`, `doc_find`, `foreign_doc_read`): benannte Antwort statt
  Ciphertext in den Kontext laden — Meldung `document is age-encrypted` im Stil der
  Jaglan-Patterns („sag der User soll es in der UI entschlüsseln", kein Rätselraten).
- Suche: Pfad/Title-Suche ist der einzige Suchmodus und funktioniert weiter — sie liest Metadaten.

**Unverändert funktionieren** (alles kopiert nur Bytes): Versions-Archive, Trash, Rename, Move,
Copy, WebDAV-Auslieferung (liefert Ciphertext — Feature, kein Bug: `age -d` lokal).

## 5. Web UI / Cortex

### 5.1 AgeDocumentTab — Transform um einen anderen Kind

Der Kern des Features ist ein **Content-Transform**: age ist kein „neuer Dateityp mit eigenem
Editor", sondern eine Schicht **um** einen anderen Kind. Deshalb:

- Eigener Tab-Bindungstyp (Muster: `PdfView` — view-Komponente ohne sync-parse), **nicht** ein
  `KindEntry`-Codec: `parse`/`serialize` der Registry sind synchron, Entschlüsseln nicht.
- **Open:** Content über die bestehende Content-URL laden (same-origin, Cookie-Auth) → dearmor →
  decrypt mit dem Session-Key → Doppel-Extension + `readKindFromBody` → **synthetisches inneres
  DocumentDto** (`inlineText` = Plaintext, inner kind/mime) → normale Binding-Auflösung. Ein
  entschlüsseltes Markdown öffnet den normalen Code-Editor mit Markdown-Preview, ein workpage den
  Block-Editor — „auf einmal ergibt sich ein neuer Dateityp".
- **Save (manuell):** inner-Modell serialisieren → verschlüsseln → armored → `PUT content` mit
  If-Match. Save-Button + dirty-Indikator; die 2-s-Autosave-Debounce des normalen Editors greift
  für age-Docs nicht. Tab schließen mit dirty → bestehende Unsaved-Warnung.
- **Ohne Key:** read-only Cipher-Ansicht + Aufforderung, einen Schlüssel zu importieren (Fallback
  statt Fehler).

### 5.2 Key-Store

Pinia-Store (arbeitstitel `ageKeyStore`), **nur Speicher** — kein localStorage/sessionStorage
(XSS-Fläche), nichts Persistentes. Mehrere Identitäten und Passphrases parallel; beim Decrypt
werden alle durchprobiert (age-Dateien können mehrere Stanzas tragen). Lock-Aktion wiped; nach
Reload neu importieren — das ist der bewusste Preis, kein Versehen. Der Schlüssel verlässt den
Browser nie. Unlock-UI: Identity **einfügen** (`AGE-SECRET-KEY-1…`), Identity-**Datei** wählen oder
Passphrase.

### 5.3 Live-Verhalten — der einfache Weg

Kein Autosave, kein 3-Way-Merge (Merge über Ciphertext ist Merge über Rauschen). Was bleibt:

- `documents`-Channel **bleibt abonniert**: changed-Push bei cleanem Tab → silent reload +
  re-decrypt; bei dirty → Banner („verwerfen & neu laden" / „eigene Version speichern").
- If-Match-409 als Race-Fallback mit derselben Ausfrage.
- Presence („wer guckt zu") bleibt, ist harmlos und kostenlos.

### 5.4 Actions → Encrypt / Decrypt

Ins bestehende Cortex-Menü `cortex.menu.actions` (dort liegen Share/Star): zwei Einträge, je nach
aktivem Tab plausifiziert (Encrypt auf Klartext-Docs, Decrypt auf age-Docs; auf dem anderen Typ
disabled).

- **Dauerhafte Umwandlung in eine neue Datei im selben Ordner:** `text.md` → `text.md.age`,
  `text.md.age` → `text.md`. Confirm-Dialog mit Zielpfad (Default wie oben, editierbar).
- **Original bleibt unangetastet** (v1) — der User räumt selbst.
- Zielpfad belegt → Server-409 als klare Meldung (umbenennen oder vorher räumen).
- Encrypt verschlüsselt auf die freigeschaltete Session-Identität; ist keine importiert → Prompt
  (Identity angeben/erzeugen oder Passphrase — Passphrase mit Kosten-Hinweis). Decrypt braucht den
  Schlüssel wie View.
- Innentyp-Hinweis entsteht automatisch aus der Quelldatei-Extension (`bericht.md` → `bericht.md.age`).

**Neues age-Dokument anlegen** = normales Dokument schreiben + Encrypt. Kein eigener Scaffold, kein
Template. **Upload** vorhandener `.age`-Dateien per Drag&Drop funktioniert unverändert, sobald das
`.age`-MIME-Mapping steht.

### 5.5 Randflächen

- **Einbettungen** (Chat-Embeds, Canvas-Doc-Nodes, Binder): v1 nur eine „verschlüsselt"-Karte —
  kein Decrypt in fremden Renderern.
- **i18n:** alle Strings en + de (face.md-Regel), inklusive Banner, Unlock-UI, Action-Labels.
- **scrypt-Kosten:** Passphrase-Open ~1 s → Ladeindikator; X25519 ist ms-schnell. Web Worker ist
  spätere Optimierung, kein v1-Baustein.
- **Sicherheits-Notizen:** Schlüssel und Plaintext nie loggen, nie in URL/Query, Memory-only.

## 6. Foot

`UiDocumentsCommand.viewSelected()` — der einzige Berührungspunkt:

- Kind `age` / MIME `application/age+armored` (foots Textual-Check erkennt beides heute nicht —
  deshalb explizite Behandlung) → Bytes laden (bestehender `downloadDocument`), jagged:
  dearmor + decrypt → TextBox wie heute.
- **Key-Quelle v1: Prompt pro View** — Passphrase (Lanterna `TextInputDialogBuilder` mit
  `setPassword(true)`) oder Pfad zu einer Identity-Datei. Falscher Schlüssel → klare Fehlermeldung,
  kein Ciphertext-Müll im Terminal. Optionaler Baustein, wenn billig: foot-lokales Setting
  `vance.foot.age-identity-file` als Default-Pfad (kebab-case-Regel für Properties).
- Download/Rename/Delete unverändert — **Download bleibt verschlüsselt** (§1.9).
- „Nur beim Ansehen" heißt auch: Foot schreibt nie verschlüsselten Content (kein Encrypt in v1).

## 7. Testen

- **Fixtures, einmal mit dem Referenz-`age`-CLI (Go) erzeugt und eingecheckt:** X25519-armored und
  Passphrase-armored, plus Edge Cases (leerer Body, mehrzeiliger Body, Sonderzeichen). Beide
  Vance-Implementierungen (vitest + JUnit) müssen sie lesen — Interop per Konstruktion statt
  Round-trip-gegen-sich-selbst.
- Unit `@vance/age`: Round-trips, Armor-Fehlerfälle, Identity-Parsing, falscher Schlüssel.
- Unit Foot: jagged-Wrapper gegen dieselben Fixtures.
- Unit Server: Kind-Mirror-Skip, MIME-Mapping (Upload + WebDAV), autoSummary/RAG-Exclude,
  Tool-Antwort `document is age-encrypted`.
- Regression: `readKindFromBody` auf Armor (kein Front-Matter-False-Positive).
- `qa/ai-test`: E2E — age-Doc (Fixture-Upload), Foot `/ui-documents` View entschlüsselt.
- Manuell: per WebDAV gezogene Datei mit `age -d` öffnen (der Interop-Beweis nach außen).

## 8. Bedrohungsmodell

**Schützt:** Inhalt at rest — Server, Mongo, Backups, Admin-DB-Zugriff, WebDAV-Konsumenten und
Sync-Ziele ohne Schlüssel, LLM-Tools/Summary/RAG (per Ausschluss aus §4).

**Schützt nicht:** einen kompromittierten Client/Browser (Plaintext liegt im Editor — inhärent),
Metadaten (Pfad, Name, Titel; die Doppel-Extension verrät den Innertyp — §1.10 bestätigt),
Verfügbarkeit (der Server kann Ciphertext löschen), den Transport (Aufgabe von TLS).

Die Server-ACL bleibt die **erste** Schranke: wer das Dokument nicht lesen darf, sieht es gar
nicht. Age ist die **zweite** Schranke auf dem Inhalt. Schlüssel-Austausch läuft v1 out-of-band —
das ist genau die Lücke, die das v2-Key-Verzeichnis schließt.

## 9. Verworfen / v2-Kandidaten

- **`participants` als Tool-Parameter** (Nutzernamen statt Keys): v1 hat kein Key-Verzeichnis (unten),
  es gäbe nichts aufzulösen. `doc_encrypt` nimmt stattdessen **`recipients`** — rohe age-Public-Keys
  (`age1…`), die der User bedenkenlos in den Chat pastet. Öffentliche Schlüssel sind chat-sicher;
  **Passphrasen wären es nicht** (Verlauf, Session-Memory, ggf. Memory-Compaction) — deshalb
  verschlüsselt der Agent ausschließlich an öffentliche Schlüssel, Passphrase bleibt
  Menschen-Sache (Web UI). Mit dem v2-Key-Verzeichnis kann das Tool zusätzlich Nutzernamen
  akzeptieren — die Recipienten-Form bleibt als universeller Fallback, kein API-Bruch.
- **Public-Key-Verzeichnis im `_user_*`-Projekt** (Setting; Public Keys sind öffentlich, HIDDEN
  unnötig) + „auf Projektmitglieder verschlüsseln“ + Import über ein Setting-Form-Template. Der
  echte Mehrbenutzer-Pfad — braucht Multi-Key-Verwaltung und Erstellungs-/Import-UI, deshalb v1
  weggelassen (§1.8).
- Passphrase-Wechsel / Re-Encrypt auf andere Recipients (Key-Rotation).
- Plaintext-3-Way-Merge für Live-Collab auf age-Docs.
- ssh-Recipient-Stanzas (`jagged-ssh` läge bereit — nach Nachfrage).
- Binäre Innendateien (`bild.png.age` → ImageView nach Decrypt).
- Web Worker für scrypt, entschlüsselter Direkt-Export aus dem Download-Button (Actions → Decrypt
  deckt es ab — in eine eigene Datei).
- Passkey-/Post-Quantum-Stanzas (typage-Extras, nicht Standard).

## 10. Umsetzungsreihenfolge

1. **Server** (kein Crypto!): kind `age` + MIME `application/age+armored` + Endungs-Mapping
   (Upload/WebDAV) + Kind-Mirror-Skip + Excludes (autoSummary, RAG, Tools) + Tests.
2. **`@vance/age`**: Package, Wrapper, Fixtures, vitest.
3. **Cortex**: `ageKeyStore` + Unlock-UI + AgeDocumentTab (Open → Decrypt → Inner-Dispatch →
   manueller Save → changed-Banner).
4. **Actions → Encrypt / Decrypt** im Actions-Menü.
5. **Foot**: jagged-Deps + View-Decrypt + Unit-Tests.
6. **Agenten-Tool `doc_encrypt`** (§7b) — Encrypt auf Brain-Seite über das zentrale `vance-age`-
   Modul; Recipients statt Participants (§9).
7. **qa-E2E**; danach Produkt-Wahrheit `specification/public/document-encryption.md` schreiben,
   `readme/`-Eintrag, `agent/subsystems.md` + Referenzlisten ergänzen.

## 11. Baustand

**Schritt 1 (Server) gebaut, unit-getestet** (2026-09-07). Kein Crypto im Server — nur
Markerverwaltung. Zwei Erweiterungen über §4 hinaus, beide aus dem Bau entstanden:

- **Armor-Form-Guard auf jedem Schreibpfad.** `kind: age` Dokumente speichern *nur* armored
  Ciphertext — `create` (Stream-Peek auf die erste Zeile, Replay ohne Voll-Puffer),
  `replaceContent`, `update` (Inhalt-Zweig), `replaceBinaryContent`. Verstoß → benannte
  `AgeContentException` (400 über REST/WebDAV, kein neues Mapping nötig). Das ist die eine
  Server-Invariante, die jeden Leser (Web-UI, Foot, `age -d` via WebDAV) den Body ohne
  Key-Roundtrip vertrauen lässt — und die klassische Datenverlust-Bahn (Plaintext über
  `secret.md.age` gespeichert) endet in einem benannten Fehler statt in stiller Zerstörung.
- **Write-Guards in den Tools** (über die geplanten Read-Guards hinaus): `doc_write`/`doc_edit`/`doc_append`/`doc_replace_lines` verweigern age-Docs; `doc_write`/
  `doc_create_kind` verweigern `kind: age` mit Modell-generiertem Body (Armored Bytes
  durchreichen — z. B. Workspace-File-Kopie — ist erlaubt und legal). Sonst würde der Agent
  mit Plaintext den Ciphertext zerstören, was er nicht ersetzen kann.

Umgesetzt im Einzelnen:

| Fläche | Was |
|---|---|
| `vance-api` | `AgeDocumentKind` — Kontrakt-Konstanten (kind/MIME/Endung/Armor-Marker) + Marker-Checks |
| `vance-shared` | `mimeFromPath` + `.age`; `applyHeader`-Age-Zweig (Kind via MIME, kein Header-Parse, Header leer); `isRagEligible` + Summary-Claim-Query schließen age aus (nicht per Flag erreichbar, wie bei Mounts); Armor-Form-Guard auf allen Schreibpfaden; `AgeContentException`; `AgeKindHandler` (detects: Armor-Marker, Priority 5) |
| `vance-brain` | Upload: `.age` bei octet-stream → Alters-MIME; Guards: `doc_read`, `doc_read_lines`, `doc_concat`, `doc_grep`, `foreign_doc_read` (lesen), `doc_grep_path` (skip + Beschreibungshinweis), `rag_add_document` (verweigern), `rag_add_path` (skip + Hinweis), `doc_write`, `doc_edit`, `doc_append`, `doc_replace_lines`, `doc_create_kind` (schreiben/erzeugen); `doc_info` stats → `statsUnavailable` |
| Tests | `DocumentServiceAgeTest` (13), `AgeDocumentGuardTest` (8), `KindDetectionTest` +1, client `readKindFromBody`-Regression +1 — alles grün |

Verworfen für v1 und nicht gebaut: Transform-Guards (`doc_transform` auf age-Docs
produziert Ciphertext-Export — nutzlos, aber weder LLM-Kontext noch destruktiv).

**Schritt 2 (`@vance/age`) gebaut, grün** (2026-09-07):

- Package `client/packages/age/` (source-shipped wie kind-registry, kein Build-Script, vitest).
  Dependency `age-encryption` 0.3.1 (typage) — Lockfile gereconciled. Bewusst nur Standard-v1-Oberfläche:
  X25519-Identitäten + Passphrase + Armor; typages PQ-/WebAuthn-Extras bleiben ungenutzt (`isIdentity`
  lehnt `AGE-SECRET-KEY-PQ-1…` bewusst ab).
- API: `encryptArmored`/`encryptArmoredWithPassphrase`/`decryptArmored` (probiert alle Secrets),
  `looksArmored`/`encodeArmor`/`decodeArmor`, Identity-Handling (`generateKeyPair`,
  `isIdentity`/`isRecipient` mit Bech32-Shape, `extractIdentity`/`extractRecipient` für ganze
  Keygen-Dateien), `splitAgePath` (Doppel-Extension) + Kontrakt-Konstanten (Zwilling von
  `AgeDocumentKind`). Fehler: `AgeArmorError` (kein Armor) vs. `AgeNoKeyMatchError` (falscher
  Schlüssel) — die UI unterscheidet „Datei kaputt" von „Schlüssel importieren".
- **Fixtures vom Referenz-Go-CLI erzeugt und eingecheckt** (`src/fixtures/`): X25519-Hello,
  X25519-Markdown (mit Front-Matter `kind: workpage` + Unicode), Passphrase-File (scrypt 18).
  Tests (30, grün): Go→typage in beiden Richtungen — Fixtures entschlüsseln UND
  typage-Verschlüsseltes mit `age -d` lesen (skip wenn CLI fehlt); Round-Trips, Multi-Recipient,
  Fehler-Mapping. Messung: scrypt 18 (256 MB) in Node ~1 s — Passphrase ist für gelegentliche
  Saves akzeptabel, Identitäten bleiben das Empfehlungsmodell.

**Schritt 3 (Cortex) gebaut, grün** (2026-09-07):

- Architektur wie geplant als Content-Transform — aber an einer Stelle anders umgesetzt als
  §5.1 skizziert: **kein eigener Tab-Bindungstyp.** Die Transformation läuft im `cortexStore`
  (openFile/reloadTab, direkt nach dem Content-Load, vor dem Addon-Load), und das Tab-Modell
  trägt nach dem Entschlüsseln die *inneren* kind/mime. `resolveBinding` dispatcht dadurch auf
  den ganz normalen inneren Editor (workpage → Block-Editor über das Workbook-Addon, Markdown
  → CodeEditor mit Preview-Toggle) — keine Duplizierung der Shell-Dispatch-Logik. Nur der
  *locked* Zustand läuft über die Kind-Registry (`registerKind 'age'` → `AgeDocumentView`),
  weil die Registry ohnehin Cortex und Embeds mit einem Eintrag bedient (embedded-Mode =
  „verschlüsselt"-Karte, kein Decrypt — §5.5).
- `ageKeyStore` (Pinia, memory-only — nichts Persistentes), `AgeDocumentView` (editor:
  Erklärung + Unlock-Form (Identity paste/Datei, Passphrase) + Chiffre-Preview; „Schlüssel
  vergessen" warnt bei ungespeicherten Age-Tabs, weil Save ohne Schlüssel scheitert),
  `ageDocument.ts` (`transformAgeTab`/`encryptTabBody` — Identitäten vor Passphrases, der
  Winner wird fürs Re-Verschlüsseln gemerkt).
- **Manueller Save** wie §5.3: `saveTab(manual-Flag)` — Autosave-Debounce, Tab-Wechsel-Flush
  und Unmount-Flush überspringen Age-Tabs still; der 🔐-Save-Button in der Toolbar, Ctrl+S
  und File→Save/SaveAll tragen das Flag explizit. PUT läuft mit dem Age-MIME (Server-Invariante:
  Armor-Guard aus Schritt 1 prüft den Body); nach dem DTO-Sync werden die inneren kind/mime
  wiederhergestellt — ein blankes Object.assign würde mitten im Edit auf den Locked-Binding
  zurückflippen.
- **Live**: `runTryApply` verweigert den 3-Way-Merge für Age-Tabs (Remote-Body ist Chiffretext)
  → Banner mit „keep local" (nächster manueller Save gewinnt, If-Match-409 als Race-Fallback)
  bzw. „accept remote" (Reload + Re-Decrypt). Run-Controls und JS-Tool-Aktionen sind für
  Age-Tabs ausgeblendet (das Backend lädt den Body server-seitig = Chiffretext); der
  View/Edit-Toggle ist im Locked-Zustand unterdrückt („Rohquelle" wäre Chiffretext).
- Tests: `ageDocument.test.ts` (11: Inner-Derivation, Unlock/Lock, Passphrase-Index,
  Re-Encrypt) + `docTypeRegistry.test.ts` (+3: locked dispatch, mime-only dispatch,
  unlocked = normales Code-Binding) — vance-face 311 Tests grün, vue-tsc clean, Prod-Build
  grün. Form-Glue der View ohne eigenen Test (Logik sitzt in den getesteten Modulen).

**Schritt 4 (Actions → Encrypt/Decrypt) gebaut, grün** (2026-09-07):

- Menü: `cortex.menu.actions` + 🔐 „Encrypt…“ / 🔓 „Decrypt…“ — Encrypt nur für gewöhnliche
  Text-Tabs (keine Age-Docs, keine Binaries, keine parametrisierten Sichten), Decrypt nur
  für Age-Tabs (locked wie unlocked).
- `AgeTransformDialog` (VModal): editierbarer Zielpfad (Default `x.md` ⇄ `x.md.age`, gleicher
  Ordner). Die Bestätigung erzeugt via `createFile` eine **NEUE Datei — das Original bleibt
  unangetastet** (Server-409 bei belegtem Ziel als Fehler im Dialog).
  - Encrypt nutzt den Tab-Buffer („what you see is what gets encrypted“) und verschlüsselt auf
    die Sitzungs-Identitäten; ohne Schlüssel ist der Dialog der erste Schlüsselberührungspunkt:
    Einfügen / **Generieren (mit Download im Keygen-Format — ohne die Datei ist das Dokument
    später nicht lesbar)** / Passphrase (mit Kosten-Hinweis). Nach dem Anlegen läuft
    `transformAgeTab` über den neuen Tab — er öffnet sich entschlüsselt, nicht locked (bei
    Passphrase wandert diese mit in den Key-Store, sonst würde der neue Tab locked öffnen).
  - Decrypt arbeitet auf dem gespeicherten Armored-Body (Dirty-Tab → Warnhinweis, dass
    ungespeicherte Änderungen nicht enthalten sind) und braucht einen passenden Schlüssel wie
    jeder Leser; ungültige Eingaben im Einfügefeld brechen ab statt still vom No-Key-Fehler
    überdeckt zu werden.
- vue-tsc clean, 311 Tests grün, Prod-Build grün. Dialog-Form-Glue ohne eigenen Test (Logik
  sitzt in den getesteten Bausteinen `transformAgeTab` / `encryptArmored` / `createFile`).

**Schritt 5a (`vance-age`-Modul) gebaut, grün** (2026-09-07):

- Neue Architektur-Entscheidung (User): jagged liegt **zentral** statt foot-only — der Brain
  braucht Zugriff für das Agenten-Tool („verschlüsselte Datei erzeugen, Schlüssel beim
  User“), das als letzter Schritt des Tracks gebaut wird. Deshalb: eigenes Reactor-Modul
  `vance-age` nach dem toolpack-Muster (kein Spring, kein MongoDB; `vance-api` + jagged),
  als Dependency in **foot und brain** verdrahtet, jagged-bom im Parent-DependencyManagement.
  CLAUDE.md-Modulkarte und -Zähler (34 Module) synchronisiert.
- Fassade `de.mhus.vance.age`: `AgeCipher` (encryptArmored/WithPassphrase, decryptArmored —
  jagged probiert alle Reader), `AgeKeys` (Shape-Checks, extract*, generateKeyPair),
  `AgeSecrets` + die drei Fehlerklassen (`AgeArmorException` vs. `AgeNoKeyMatchException` —
  dieselbe Unterscheidung wie in `@vance/age`). scrypt-Workfactor 18 wie überall.
  Lernausbeute: jaggeds Bech32-Decoder wirft ungeprüfte `IllegalArgumentException` (nicht
  `GeneralSecurityException`) — die Fassade fängt beide.
- Tests (17, grün) gegen **dieselben Fixture-Bytes** wie der TS-Zwilling (kopiert nach
  `src/test/resources/age/`): Go-CLI-Fixtures (X25519, Markdown byte-exakt, Passphrase)
  entschlüsseln, Round-Trips, Multi-Recipient, Fehler-Mapping. Die Gegenrichtung
  (Java-verschlüsselt → Go-CLI) deckt jaggeds eigene C2SP-Community-Testvektoren ab.

**Schritt 5b (Foot View-Decrypt) gebaut, grün** (2026-09-07):

- `UiDocumentsCommand.viewSelected`: age-Docs (Kind/MIME) laufen vor dem textual-Check in
  `decryptForView` — Passphrase-Prompt (maskiert, „leer lassen“ wechselt auf Identity-Datei)
  oder Identity-Datei-Pfad (prefilled aus `vance.age.identity-file` — Achtung: foot
  konfiguriert nach dem `vance.<area>.*`-Schema, nicht `vance.foot.*` wie im Plan skizziert).
  Die Datei wird mit **allen** `AGE-SECRET-KEY-1`-Zeilen probiert (wie `age -i`, dafür der neue
  `AgeKeys.extractIdentities`). Falscher Schlüssel → Dialog + Retry-Schleife (Cancel
  jederzeit); Abbruch/CANCEL → View endet ohne Änderung. Foot schreibt nie verschlüsselten
  Content (Download/Rename/Delete unverändert — Download bleibt verschlüsselt, §1.9).
- Lernausbeute: Lanterna-Builder-Methode heißt `setPasswordInput(boolean)` (nicht
  `setPassword`); `BrainRestClientService.downloadDocument` wirft checked `Exception`.
- Alles reines UI-Glue auf der getesteten `vance-age`-Fassade; foot-Tests unverändert grün,
  `wb build` grün (siehe unten).

**Schritt 7 (Agenten-Tool `doc_encrypt`) gebaut, grün** (2026-09-07):

- **Ein Tool, zwei Modi** (die beiden diskutierten Signaturen zusammengeführt): `fromPath`
  (bestehendes Klartext-Dokument verschlüsseln) oder `content` (generierten Text direkt
  verschlüsseln) — wie `doc_write` create-oder-overwrite auch. Parameter-Namen nach
  Familien-Konvention: `fromPath`/`toPath` (nicht fromFile/toFile).
- **`recipients` statt `participants`** (Begründung §9): rohe `age1…`-Public-Keys, mindestens
  einer, dedupliziert, Shape-geprüft. Der User pastet den öffentlichen Schlüssel ins Gespräch —
  öffentliche Schlüssel sind chat-sicher. **Keine Passphrase im Tool** — sie landete im Verlauf
  und in Session-Memory und bräche „der Schlüssel liegt beim User".
- `toPath` defaultet auf `<fromPath>.age`, fehlende `.age`-Endung wird angehängt
  (Endung↔MIME↔Kind-Dreiklang bleibt gewahrt — Upload-/WebDAV-Mapping und
  Doppel-Extensions-Hint hängen alle daran). Content-Modus ohne `toPath` → Fehler.
- Quelle bleibt unangetastet; age-verschlüsselte Quelle → klare Verweigerung (Re-Encrypt
  bräuchte den Private Key, den nur der User hat). Ziel wird **nie überschrieben** — der Agent
  kann nicht prüfen, was er zerstören würde; 409 wird als klare Meldung mit toPath-Wechsel-
  Hinweis gesurfacet. Erstellen läuft über `documentService.create` mit dem Age-MIME —
  Armor-Guard aus Schritt 1 prüft den Body serverseitig.
- Tool-Metadaten: `primary=false`, `deferred=true` (selten — taucht erst bei Bedarf im Manifest
  auf), `searchHint „Encrypt documents with age (rare)"`, `troubleshootingHint` mit den drei
  Failure-Patterns (kein Recipient / Quelle schon verschlüsselt / Ziel belegt).
- Manual `_vance/manuals/age-encryption.md` (triggers + die tragenden Regeln: Private Key
  verlässt den User nie, Passphrase nie in den Chat, woher kommt der Recipient) — über
  `manual_read('age-encryption')` aus der Tool-Beschreibung verlinkt.
- Tests (9): Parameterkontrakt, Pfad-Normalisierung, Age-Quell-Guard, Create-Funnel mit
  echtem Round-Trip durch die gegebenen Recipients, 409-Meldung.

**Schritt 7 abgeschlossen, Track fertig** (2026-09-07):

- **qa-E2E** `qa/ai-test/AgeEncryptionE2ETest` (5 Tests, deterministisch, kein LLM-Provider):
  Upload-Schiene über REST (octet-stream-`.age` → Age-MIME, Bytes unverändert, byte-exakt),
  Armor-Guard über `PUT /content` (Plaintext → 400 + Meldung, armored → 200, kind überlebt),
  Tool-Refusals am echten `ToolDispatcher`, `doc_encrypt` beide Modi mit Decrypt-Verifikation
  durch die frisch generierte Identity (derselbe `vance-age`-Fassade-Kern, den Foot nutzt —
  damit ist die Foot-Entschlüsselungslogik indirekt E2E-abgedeckt; die Lanterna-Dialogkette
  selbst bleibt manueller QA). Tools brauchen eine existierende Projekt-Entity
  (`EddieContext.resolveProject`), REST-Paths allein genügen nicht — ein Tool-Project wird in
  `@BeforeAll` angelegt.
- **Echter Bug vom E2E gefunden und gefixt:** der Armor-Guard surfacierte über `PUT /content`
  als 500 statt 400 — das `AgeContentException`-Mapping stand nur in den Upload-/Create-Handlern
  des `DocumentController`. Fix: benannter Catch im `replaceContent`-Handler. Lernregel: benannte
  Exceptions brauchen den Mapping-Catch pro Handler, nicht nur dort, wo sie zuerst gebaut wurden.
- **Produkt-Wahrheit** `specification/public/document-encryption.md` geschrieben (Stil
  document-lock.md); `readme/age-encryption.md` (Impl-Doku), `agent/subsystems.md` (Kurz-Invariante
  + Dokumente-Eintrag), CLAUDE.md-Referenzliste ergänzt. Statuskopf oben aktualisiert.
