# Dokument-Verschlüsselung (age) — Implementierung

> Gebaut 2026-09-07 (Track über sieben Commits). Spec:
> [`specification/public/document-encryption.md`](../specification/public/document-encryption.md).
> Herleitung, Begründungen, verworfene Wege: `planning/archive/age-encryption.md`.

Dokumente, deren Inhalt der Server nie im Klartext sieht: `bericht.md.age` speichert
ausschließlich armored age-Ciphertext (v1, X25519 + scrypt-Passphrase). Der Server verwaltet
nur Marker und Bytes — Krypto läuft im Client (Web-UI, Foot, `age`-CLI). Der Schlüssel bleibt
beim User.

Der Track fiel größer aus als das ursprüngliche Konzept, weil zwei Architektur-Entscheidungen
aus dem Bau stammen: das zentrale `vance-age`-Modul (statt foot-only, siehe unten) und der
Armor-Form-Guard auf allen Schreibpfaden (die eine Server-Invariante, die Datenverlust-Bahnen
still legt).

## Dateien

### Kontrakt — `vance-api`

| Datei | Rolle |
|---|---|
| `documents/AgeDocumentKind` | kind `age`, MIME `application/age+armored`, Endung `.age`, Armor-Marker + Checks — die eine Quelle für alle anderen Layer |

### Markerverwaltung — `vance-shared`, `de.mhus.vance.shared.document`

| Datei | Rolle |
|---|---|
| `DocumentService` | `mimeFromPath` + `.age`; `applyHeader`-Age-Zweig (Kind via MIME, kein Header-Parse — ein age-Body deklariert nichts); Kind-Mirror-Skip; `isRagEligible` + Summary-Claim-Query schließen age aus; **Armor-Form-Guard** auf `create` (Stream-Peek erste Zeile), `replaceContent`, `update`, `replaceBinaryContent`; `AgeContentException` (nested, `IllegalArgumentException` → 400) |
| `kind/AgeKindHandler` | detect: Armor-Marker, Priority 5 |

### Guards & Upload — `vance-brain`

| Datei | Rolle |
|---|---|
| `documents/DocumentController` | Upload: `.age` bei octet-stream → Age-MIME (Browser labeln unbekannte Endungen so); `PUT /content` mappt `AgeContentException` auf 400 |
| `tools/document/AgeDocumentGuard` | die Read-Refusals (`doc_read`, `doc_read_lines`, `doc_concat`, `doc_grep`, `foreign_doc_read`), Skips (`doc_grep_path`, `rag_add_path` — Beschreibungshinweis), Write-Refusals (`doc_write`, `doc_edit`, `doc_append`, `doc_replace_lines`, `doc_create_kind`) |

### Agenten-Tool — `vance-brain`, `tools/kinds`

| Datei | Rolle |
|---|---|
| `DocEncryptTool` | `doc_encrypt` — `fromPath` \| `content`, `toPath` (Default `<fromPath>.age`, Endung wird angehängt), `recipients` (rohe `age1…`-Keys, dedupliziert, Shape-geprüft). Nie überschreiben (409 → klare Meldung), age-Quelle verweigert, `primary=false`/`deferred=true`. **Keine Passphrasen** — Parameter landen im Verlauf |
| `_vance/manuals/age-encryption.md` | Manual (triggers, Private-Key-Regeln, Recipient-Herkunft), über `manual_read` verlinkt |

### Java-Crypto-Fassade — `vance-age` (eigenes Reactor-Modul)

Zentrale Entscheidung aus dem Bau: jagged liegt **nicht** foot-only, sondern im eigenen
Spring-freien Modul nach dem toolpack-Muster (`vance-api` + jagged api/framework/x25519/scrypt;
jagged-bom im Parent) — der Brain braucht die Verschlüsselungsseite für `doc_encrypt`, Foot
die Entschlüsselungsseite. Kein Modul zieht Krypto, das es nicht ruft.

| Datei | Rolle |
|---|---|
| `AgeCipher` | `encryptArmored` / `encryptArmoredWithPassphrase` / `decryptArmored` (probiert alle Secrets) |
| `AgeKeys` | Shape-Checks (`isIdentity`/`isRecipient`), `extractIdentities` (ganze Keygen-Dateien, wie `age -i`), `generateKeyPair` |
| `AgeSecrets` | Identitäten + Passphrases als eine Übergabe |
| `AgeArmorException` / `AgeNoKeyMatchException` / `AgeCryptoException` | „Datei kaputt" vs. „falscher Schlüssel" vs. Rest — die UI/Surface unterscheidet daran |

Lernausbeute: jaggeds Bech32-Decoder wirft ungeprüfte `IllegalArgumentException` (nicht
`GeneralSecurityException`) — die Fassade fängt beide.

### TS-Crypto — `client/packages/age/` (`@vance/age`)

Dünner Wrapper um `age-encryption` 0.3.x (typage) — eigenes Workspace-Package, damit der
noble-Dep-Baum nicht jeden Consumer mitzieht. `encryptArmored*`/`decryptArmored`, Armor-Handling,
Identity-Parsing, `splitAgePath` (Doppel-Extension) und die **Konstanten-Zwillinge** zu
`AgeDocumentKind` (kind/MIME/Armor-Probe-Limit — müssen synchron bleiben). Nur Standard-v1:
typages PQ-/WebAuthn-Extras ungenutzt, `isIdentity` lehnt `AGE-SECRET-KEY-PQ-1…` ab.

**Fixtures vom Referenz-Go-CLI erzeugt und eingecheckt** (`src/fixtures/`): X25519-Hello,
X25519-Markdown mit Front-Matter + Unicode, Passphrase (scrypt 18). Dieselben Bytes liegen
in `vance-age/src/test/resources/age/` — beide Implementierungen lesen dieselben Dateien,
Interop per Konstruktion; Gegenrichtung per `age -d` (skip wenn CLI fehlt).

### Cortex — `vance-face`, `src/cortex`

| Datei | Rolle |
|---|---|
| `ageDocument.ts` | `transformAgeTab` (Decrypt → Innentyp → Tab-Modell trägt innere kind/mime → normale Binding-Auflösung), `encryptTabBody`. Identitäten vor Passphrases, Unlock-Winner wird gemerkt |
| `stores/ageKeyStore.ts` | Pinia, memory-only (kein localStorage — XSS-Fläche), mehrere Identitäten + Passphrases parallel |
| `kindViews/AgeDocumentView.vue` | locked-Zustand: Erklärung, Unlock-Form (Identity paste/Datei, Passphrase), Chiffre-Preview; „Schlüssel vergessen" warnt bei ungespeicherten Age-Tabs |
| `components/AgeTransformDialog.vue` | Actions → Encrypt/Decrypt: neue Datei (`x.md` ⇄ `x.md.age`), Original bleibt; Encrypt-Dialog erzeugt/importiert Schlüssel mit Keygen-Download |

Wichtige Verdrahtung im `cortexStore`/`EditorApp`: Transform läuft im Store nach dem
Content-Load (kein eigener Tab-Bindingstyp — der innere Editor ist der normale). **Manueller
Save**: Autosave-Debounce, Tab-Wechsel- und Unmount-Flush überspringen Age-Tabs still; 🔐-Button,
Ctrl+S, File→Save tragen `{manual:true}`; nach dem DTO-Sync werden die inneren kind/mime
wiederhergestellt (blankes Object.assign flippte auf den Locked-Binding zurück). 3-Way-Merge
verweigert für Age-Tabs → changed-Banner; Run-Controls/JS-Aktionen ausgeblendet.

### Foot — `vance-foot`, `command/`

`UiDocumentsCommand.viewSelected`: `decryptForView` vor dem textual-Check — Passphrase
(maskiert; leer lassen wechselt auf Identity-Datei, prefilled aus `vance.age.identity-file`)
oder Identity-Datei mit allen `AGE-SECRET-KEY-1`-Zeilen. Falscher Schlüssel → Dialog + Retry.
Download bleibt verschlüsselt. Lanterna-Fußangel: die Methode heißt `setPasswordInput(boolean)`.

## Tests

| Ebene | Umfang |
|---|---|
| `vance-shared` `DocumentServiceAgeTest` | 13: Marker, Mirror-Skip, RAG/Summary-Exclude, Armor-Guard auf allen Schreibpfaden |
| `vance-brain` `AgeDocumentGuardTest` / `DocEncryptToolTest` | 8 / 9: Refusals & Skips, Tool-Kontrakt, Round-Trip durch echte Recipients, 409 |
| `vance-age` + `@vance/age` | 17 + 30 inkl. Go-CLI-Interop in beide Richtungen |
| `vance-face` | `ageDocument.test.ts` (11) + Registry-Regression (3); 311 gesamt grün |
| `qa/ai-test` `AgeEncryptionE2ETest` | 5: Upload über REST (octet-stream → Age-MIME, Bytes unverändert), Armor-Guard über `PUT /content` (400/200), Tool-Refusals am echten Dispatcher, `doc_encrypt` beide Modi mit Decrypt-Verifikation durch die Identity |

Der E2E hat beim ersten Lauf einen echten Bug gefunden: der Armor-Guard war über
`PUT /content` als 500 statt 400 gesurfacet (Exception-Mapping fehlte in genau diesem Handler)
— gefixt, bevor irgendetwas auf dem Stand deployt wurde.
