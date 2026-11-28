# Vancetope — Document Review

> Wer hat den Inhalt eines Dokuments zuletzt geschrieben, und hat ein Mensch ihn seither geprüft? Jedes Dokument trägt einen `reviewState`, den der `DocumentService` bei jedem inhaltlichen Write zentral setzt — unabhängig davon, ob irgendjemand einen Freigabeprozess eingeschaltet hat. Die Tatsache selbst wird immer festgehalten und angezeigt; nur die Herausgabe nicht freigegebener Dokumente hängt an einem Setting.
>
> Siehe auch: [document-lock](document-lock.md) | [document-versioning](document-versioning.md) | [documents-channel](documents-channel.md) | [web-ui](web-ui.md) | corporate-design

---

## 1. Zweck

Dokumente werden von Menschen und von AI geschrieben. Bevor ein Dokument nach außen geht (an einen Kunden, in ein Fremdsystem), will man wissen, ob nach der letzten AI-Änderung ein Mensch daraufgeschaut hat. Dieses Konzept beantwortet genau diese Frage — und nur sie. Es ist **keine** Zugriffssperre (dafür: [document-lock](document-lock.md)) und **kein** Lifecycle (dafür: `DocumentStatus` `ACTIVE`/`ARCHIVED`).

Der Zustand wird **immer** geschrieben. Damit lässt sich ein Freigabeprozess jederzeit einschalten, ohne dass die Historie fehlt.

## 2. Datenmodell

`ReviewState` (Enum in `vance-api`, `@GenerateTypeScript("documents")`), am `DocumentDocument.reviewState`:

| Wert | Bedeutung |
|---|---|
| `UNKNOWN` | Herkunft nicht bekannt: Altbestand, Fremdquellen (Mounts), Kit-Inhalt. Weder als menschlich noch als AI behauptet. |
| `HUMAN` | Von einem Menschen geschrieben, seither nie von einer AI angefasst. |
| `AI_EDITED` | Zuletzt von einer AI angefasst; kein Mensch hat seither freigegeben. |
| `REVIEW_REQUESTED` | Freigabe angefordert. |
| `APPROVED` | Ein Mensch hat genau diesen Inhalt freigegeben. |
| `REJECTED` | Ein Mensch hat abgelehnt. |

- Ein **Zustandsfeld**, orthogonal zu `status` und `lockedFor`.
- **Altbestand:** kein gespeicherter Wert gilt als `UNKNOWN` (`DocumentDocument.effectiveReviewState()`); es gibt keine Migration. Die Anzeige behauptet damit nichts über Dokumente, deren Herkunft nicht festgehalten wurde.
- `DocumentDto` und `DocumentSummary` tragen `reviewState` (nie `null`, Default `UNKNOWN`). Das Feld ist über `PUT /documents/{id}` nicht beschreibbar.

## 3. Zustandsregel

Die Regel lebt an **einer** Stelle (`DocumentReviewPolicy`) und ist rein und zustandslos. `DocumentService` ruft sie aus den Schreibpfaden auf, die ändern, was ein Empfänger zu sehen bekäme. Die Rolle des Schreibers kommt aus `writerRoleOf(WriterIdentity)` — dieselbe Ableitung wie beim Soft-Lock (`AI`, `USER`, `KIT`).

Neues Dokument:

| Schreiber | Start-Zustand |
|---|---|
| `AI` | `AI_EDITED` |
| `USER` | `HUMAN` |
| `KIT` | `UNKNOWN` — der Inhalt wurde nicht hier von einer Person geschrieben |

Inhaltliche Änderung eines bestehenden Dokuments:

| Schreiber | von | nach |
|---|---|---|
| `AI` | beliebig (auch `APPROVED`) | `AI_EDITED` |
| `USER` | `HUMAN` | `HUMAN` |
| `USER` | `UNKNOWN` | `UNKNOWN` — Bearbeiten klärt die Herkunft nicht; heraus führt nur eine Freigabe |
| `USER` | `AI_EDITED` | `AI_EDITED` — Bearbeiten ist keine Freigabe |
| `USER` | `APPROVED` | `HUMAN` — die Freigabe galt dem alten Inhalt |
| `USER` | `REVIEW_REQUESTED`, `REJECTED` | `AI_EDITED` — die Herkunft des Inhalts ist hier nicht festgehalten, es gilt die vorsichtige Lesart |
| `KIT` | beliebig | unverändert |

### 3.1 Welche Pfade zählen

Maßgeblich ist, ob sich der **Inhalt** (oder dessen Darstellung) ändert, nicht welche Methode aufgerufen wurde.

| Pfad | Ändert den Zustand? |
|---|---|
| `create` (alle Überladungen) | ja — Start-Zustand aus der Identität |
| `replaceContent` | ja, nur wenn Inhalt oder Mime sich ändern (No-Op-Writes bewegen nichts) |
| `replaceBinaryContent` | ja, nur wenn die Bytes oder der Mime sich ändern |
| `update` | ja bei geändertem Inline-Text, Titel oder Mime-Type; nein bei Tags, Pfad und den Pflege-Flags |
| `restoreArchive`, "als neues Dokument wiederherstellen" | ja — Zustand aus der archivierten Version (§3.4), nicht vom Wiederherstellenden |
| `setKind` | ja, nur bei geändertem Kind — ändert, wie der Inhalt gelesen und gerendert wird; entschieden nach dem Schreiber (ohne Identität als AI) |
| Farbe, Notizen, Lock, Summary, RAG-Flags, Claim/Release, Deep-Review-Cache | nein |
| Papierkorb, Löschen | nein (Lifecycle) |

Die Auto-Summary und die übrigen Hintergrund-Pflegepfade laufen am `DocumentService` vorbei über direkte Updates und berühren den Zustand nie.

### 3.2 Identität ohne Editor-Id

Ein Write ohne Editor-Id zählt als `AI` (`writerRoleOf`). Der REST-Controller legt deshalb neue Dokumente mit einer eigenen Mensch-Identität an (`_rest`), damit ein über die Oberfläche oder die REST-API angelegtes Dokument als `HUMAN` startet. Tool-, Script- und Scheduler-Pfade nutzen `TOOL_IDENTITY` und gelten damit als AI.

### 3.3 Abgeleitete Dokumente

Duplizieren, Kopieren in ein anderes Projekt und der PDF-Export erben die Herkunft der Quelle (`DocumentReviewPolicy.forDerivedCopy`, als ausdrücklicher Start-Zustand an `create`): `AI_EDITED`, `REVIEW_REQUESTED` und `REJECTED` → `AI_EDITED`; `UNKNOWN` → `UNKNOWN`; `HUMAN` und `APPROVED` → `HUMAN` (eine Freigabe gehört der Quelle und wird nicht mitkopiert). Sonst ließe sich ein AI- oder Fremd-Dokument durch „Duplizieren" zu einem scheinbar menschlichen machen.

### 3.4 Wiederhergestellte Versionen

Das Archiv (`document_archives`) schreibt den `reviewState` der Version **mit**, in beiden Archivier-Wegen (`archiveCurrent` beim Überschreiben, `archiveSnapshot` bei "Version jetzt anlegen"). Beim Wiederherstellen gilt dieselbe Regel wie bei Kopien (`DocumentReviewPolicy.forRestoredVersion` → `forDerivedCopy`): der Inhalt hat nicht die wiederherstellende Person geschrieben, er behält seine Herkunft.

| Zustand der archivierten Version | nach dem Wiederherstellen |
|---|---|
| `AI_EDITED`, `REVIEW_REQUESTED`, `REJECTED` | `AI_EDITED` |
| `HUMAN`, `APPROVED` | `HUMAN` — eine Freigabe gehörte dem damaligen Stand und wird nicht zurückgeholt |
| `UNKNOWN` | `UNKNOWN` |
| kein Zustand gespeichert (Archive von vor dem Feature) | `UNKNOWN` |

Die laufende Version, die dabei überschrieben wird, wird zuerst mit **ihrem** Zustand archiviert — ein "Rückgängig" holt sie samt Zustand zurück. Ohne diese Regel bliebe ein freigegebenes Dokument `APPROVED`, obwohl sein Inhalt ein anderer geworden ist, und eine alte AI-Fassung könnte als Mensch-Text wiederkommen.

## 4. Anzeige

Der Zustand erscheint als Icon (Lucide, Vokabular `review-*` in `@vance/components`):

| Zustand | Icon | Tooltip (`en.ts`) |
|---|---|---|
| `UNKNOWN` | Fragezeichen | Origin unknown |
| `HUMAN` | Gesicht | Written by a person |
| `AI_EDITED` | Roboter | Last edited by AI, not yet reviewed |
| `REVIEW_REQUESTED` | Uhr | Waiting for approval |
| `APPROVED` | Haken | Approved by a person |
| `REJECTED` | Kreuz | Rejected |

Orte:

- **Dokumentliste** der Documents-Seite: eigene Spalte „RS" (Review Status, Tooltip „Review status") zwischen Name und Kind.
- **Cortex:** im Kopf des Dokument-Tabs, neben dem Lock-Badge.

Die Herkunft (`UNKNOWN`, `HUMAN`, `AI_EDITED`) wird **immer** angezeigt; ein Modus-Setting betrifft nur den Freigabeprozess und die Herausgabe nicht freigegebener Dokumente, nie die Anzeige. Die Form trägt die Bedeutung (nie Farbe allein); Tooltip und `aria-label` nennen den Zustand. Gemeinsame Komponente: `VReviewBadge` (`vance-face/src/components`). Der Tab im Cortex übernimmt den Zustand nach jedem Save aus der Server-Antwort.

## 5. Freigabe

Ein Mensch gibt den Inhalt eines Dokuments frei oder lehnt ihn ab. Beides läuft über **einen** Service-Pfad und **einen** Endpunkt, für ein einzelnes Dokument wie für eine Auswahl.

### 5.1 Service

`DocumentService.decideReview(id, decision, comment, identity, actor)` mit `ReviewDecision` `APPROVE` / `REJECT`:

- **Nur eine Person entscheidet.** Eine Identität, die auf `AI` oder `KIT` abbildet (kein Editor-Id, Tool, Script, Kit), wird mit `ReviewDeniedException` abgewiesen. Es gibt kein Agent-Tool zum Freigeben.
- Sonst braucht der Aufrufer `WRITE` auf dem Dokument (`PermissionService`, wie bei jedem Write).
- Zustand danach: `APPROVED` bzw. `REJECTED`, aus jedem Ausgangszustand.
- **Beleg** (`DocumentReview`, `DocumentDto.review`): wer, wann, SHA-256 des Inhalts, Kommentar (getrimmt, leer = keiner). Er bleibt stehen, wenn spätere Writes den Zustand zurücksetzen, bis die nächste Entscheidung ihn ersetzt.
- **An den Inhalt gebunden:** Der Hash wird vor dem Schreiben berechnet, und das Update ist an den aktuellen `storageId` geknüpft. Schreibt jemand dazwischen (jeder Content-Write ersetzt den Blob), trifft das Update nichts, und es bleibt bei `ReviewContentChangedException` — nichts wird für Inhalt festgehalten, den niemand angesehen hat.
- Review ist Metadaten: es bewegt weder `updatedAt` noch zählt es als Content-Write.

### 5.2 Endpunkt

`POST /brain/{tenant}/documents/review` mit `DocumentReviewRequest` (`ids`, höchstens 1000, `decision`, optional `comment`). Jede ID wird für sich entschieden und im `DocumentReviewResponse` gemeldet (`ReviewOutcome`: `DONE`, `DENIED`, `NOT_FOUND`, `CHANGED`, `FAILED`, dazu `done`/`failed`); eine Verweigerung stoppt die übrigen nicht. Doppelte IDs zählen einmal; ein Dokument eines anderen Tenants ist `NOT_FOUND`. Der Controller übergibt die Mensch-Identität aus §3.2.

### 5.3 Oberfläche

- **Cortex:** Tab „Review" in den Dokument-Einstellungen — Zustand, letzte Entscheidung (wer, wann, Kommentar), Kommentarfeld, „Approve" / „Reject". Er wirkt sofort und wartet nicht auf „Save properties". Der Tab-Kopf übernimmt den neuen Zustand.
- **Dokumentliste:** In der Auswahlleiste „Approve" und „Reject" mit Bestätigungsdialog (optionaler Kommentar). Nur Dokumente zählen, ausgewählte Ordner nicht. Danach lädt die Liste neu und meldet, wie viele Entscheidungen festgehalten wurden und warum andere nicht.

Die Aktionen stehen immer zur Verfügung; das Setting (§7.2) betrifft nur die Herausgabe.

## 6. Freigabe anfordern

Ein Agent kann einen Menschen um Freigabe bitten, aber nie selbst freigeben.

- **Tool `doc_review_request`** (deferred, Label `worker`): `path` oder `id`, optional `note`. Es setzt das Dokument auf `REVIEW_REQUESTED` (`DocumentService.requestReview` — wer `WRITE` hat, darf bitten; auch ein Agent) und legt einen **Approval-Eintrag** in die Inbox der Person, für die die Session arbeitet. Ohne eine solche Person (headless) gibt das Tool einen Fehler. Ist schon eine Anfrage offen, legt es keine zweite an. Ist das Dokument bereits auf dem aktuellen Inhalt freigegeben, gibt es nichts anzufordern.
- **Die Antwort ist die Entscheidung.** Der Eintrag trägt einen Inbox-Effekt (`DocumentReviewEffect`, `effectType` `document-review`, `effectRef` `<documentId>@<Inhalts-Hash>`). „Ja" ruft `decideReview(APPROVE)`, „Nein" `REJECT` — als die antwortende Person, mit deren Rechten, nicht als System. Nur eine Person entscheidet: eine Auto-Antwort oder Enthaltung löst keinen Effekt aus, ein fehlender Antwortender wird abgewiesen.
- **An den Inhalt gebunden.** Hat sich der Inhalt seit der Anfrage geändert, wird die Antwort **nicht** angewendet; der Eintrag bleibt beantwortet und das Scheitern wird an ihm vermerkt. Der Agent muss nach dem Schreiben neu anfragen — eine Freigabe über eine alte Frage auf ungesehenen Inhalt wäre sinnlos.
- **Anzeige der Fakten.** `describe` liefert dem Entscheidenden Dokument, aktuellen Zustand und ob der Inhalt seit der Anfrage unverändert ist — aus dem Dokument selbst, nicht aus dem Text des Eintrags, den der Agent geschrieben hat.
- Die Person kann stattdessen jederzeit im Cortex-Tab „Review" oder in der Dokumentliste entscheiden (§5); beides führt über `decideReview`.

## 7. Herausgabe

Ziel des Konzepts: **von AI erzeugte, nicht freigegebene Inhalte werden nicht unbemerkt nach außen gegeben.**

### 7.1 `isReleasable` und das Urteil

`DocumentReleaseService.isReleasable(doc)` ist die Tatsache über den Inhalt; `DocumentReviewPolicy.releaseVerdict` leitet sie aus dem Zustand ab:

| Zustand | Urteil |
|---|---|
| `HUMAN` | `RELEASABLE` |
| `APPROVED`, Hash der Freigabe = aktueller Inhalt | `RELEASABLE` |
| `APPROVED`, anderer Inhalt oder kein Beleg | `NOT_APPROVED` |
| `AI_EDITED`, `REVIEW_REQUESTED`, `REJECTED` | `NOT_APPROVED` |
| `UNKNOWN` | `UNVERIFIED` — wird **nie blockiert**, nur mit Hinweis versehen, damit ein blockierender Modus auf Altbestand und Mounts benutzbar bleibt |

„Freigegeben“ ist damit nachprüfbar, kein Flag: der Hash wird nur berechnet, wenn eine Freigabe verglichen werden muss.

### 7.2 Das Setting

`documents.review.releaseCheck` — `off` (Standard) · `warn` · `block`, auf Tenant und Projekt. Gelesen wird beides, **der strengere Wert gilt**: ein Projekt kann die Einstellung des Mandanten verschärfen, nie lockern. Ein unbekannter Wert wird als `warn` gelesen, nicht als `off`. Es betrifft nur die Herausgabe; die Anzeige des Zustands und die Freigabe-Aktionen sind davon unabhängig. Es gibt keine Einschränkung, wer freigeben darf: wer `WRITE` hat, darf es.

Das **Setting-Template** (`_vance/setting_forms/document-review.yaml`, Kategorie `documents`, verfügbar im Tenant und in normalen Projekten) bietet die drei Werte in der geführten Einstellungsfläche an.

| Modus | Nicht freigegeben (`NOT_APPROVED`) | Unbekannte Herkunft (`UNVERIFIED`) |
|---|---|---|
| `off` | nichts | nichts |
| `warn` | geht raus, mit Hinweis | geht raus, mit Hinweis |
| `block` | **wird nicht verschickt** | geht raus, mit Hinweis |

### 7.3 Wo geprüft wird

Geprüft wird im **Mail-Handler** (`smtp`), bevor etwas gelesen oder gesendet wird: `block` verweigert mit einer `ShareException` („… It was not sent.“), `warn` hängt der Erfolgsmeldung einen Hinweis an und trägt `releaseCheck` in die Audit-Details ein. Nur ein **angehängtes Dokument** wird geprüft; ein reiner Link oder Snippet nicht. Nach innen führende Wege (`inbox`, `app`) werden nicht geprüft — dort geht der Anforder-Eintrag hin.

Nicht erfasst: Download und Export durch die Person selbst, WebDAV, MCP-Lesezugriff. Das ist kein Versand durch Vancetope.

## 8. Randbedingungen

- Der Zustand ist eine **Tatsache über den Inhalt**, kein Schutz. Er verhindert keinen Write und keinen Versand.
- Mount-Dokumente (`_ext/…`, von einer Fremdquelle gespiegelt) tragen ebenfalls einen Zustand, haben aber keinen Schreiber im Sinne dieses Konzepts; sie erscheinen als `UNKNOWN`.
- Wer `WRITE` auf dem Dokument hat, darf freigeben oder ablehnen; es gibt bewusst keine eigene Freigeber-Rolle — das Ziel ist der Schutz vor Herausgabe, nicht eine Rollenhierarchie.

## 9. Tests

- `DocumentReviewPolicyTest` — die Übergangstabelle aus §3, Zeile für Zeile.
- `DocumentServiceReviewStateTest` — die Schreibpfade aus §3.1 (Create je Identität und mit ausdrücklichem Start-Zustand, Update mit Inhalt/Titel/Tags/Pfad, Altbestand).
- `DocumentControllerDuplicateTest` — die Vererbung aus §3.3 (alle vier Quell-Zustände).
- `DocumentServiceReviewStateTest` (Wiederherstellen, Kind) — Herkunft je Archiv-Zustand, Archiv ohne Zustand, die laufende Version wird zuerst archiviert, "als neues Dokument", `setKind` je Schreiber und bei gleichem Kind; `DocumentArchiveServiceTest` — beide Archivier-Wege schreiben den Zustand mit.
- `DocumentServiceReviewStateTest` (Freigabe) — Entscheidung samt Hash und Kommentar, AI-/Kit-Identität abgewiesen, Inhalt zwischenzeitlich geändert, unbekannte ID.
- `DocumentControllerReviewTest` — ein Ergebnis pro ID in Reihenfolge, Verweigerung stoppt die übrigen nicht, fremder Tenant, Mensch-Identität, doppelte IDs.
- `DocumentReviewPolicyTest` (Urteil), `ReleaseCheckModeTest`, `ReleaseAssessmentTest`, `DocumentReleaseServiceTest` — Urteil je Zustand, Modus-Lesen und Verschärfung, `blocks`/`warns`/Meldung, Hash nur bei Vergleich.
- `SmtpShareHandlerTest` — `block` verschickt und liest nichts, `warn` schickt mit Hinweis, ohne Dokument keine Prüfung.
- `DocumentReviewEffectTest`, `DocReviewRequestToolTest` — Antwort entscheidet als die antwortende Person, geänderter Inhalt wird nicht angewendet, Tool legt Eintrag an und markiert das Dokument.
