# Chat-Attachments — Bilder rein, Dateien im CLI, Tool-Ergebnisse als Bild

Status: **Phasen 1–3 gebaut** (2026-08-06) — MCP-Bilder werden geerntet, als Dokument abgelegt und
in **Frankie, Arthur und Eddie** dem Modell gezeigt; im Foot-CLI hängt `/attach` Dateien an die
nächste Nachricht. Offen: Phase 4 (Tools + Umbenennungen).

Auslöser: `chrome__take_screenshot` liefert ein Bild — und es kommt beim Modell nicht an. Die
Analyse dazu hat drei unabhängige Lücken freigelegt, die zusammen das Bild „Vance kann keine
Bilder" ergeben, aber technisch nichts miteinander zu tun haben. Dieser Plan macht das komplette
Paket: **(1)** MCP-Bild-Ergebnisse nutzbar, **(2)** Attachments für alle Engines statt nur Arthur,
**(3)** Attachments im Foot-CLI, **(4)** die fehlenden Datei↔Dokument-Tools plus `doc_attach`.

## 0. Ausgangslage

Was heute existiert — jede Zeile hier ist ein Anschlusspunkt, kein Neubau:

| Baustein | Ort | Zustand |
|----------|-----|---------|
| `AttachmentRef(documentId)` | `vance-api/.../attachment/` | nur **inbound**, nur an `UserChatInput` |
| `ProcessSteerRequest.attachments` | `vance-api/.../thinkprocess/` | Wire-Feld **existiert bereits** |
| `AttachmentResolver` | `vance-brain/.../ai/attachment/` | Doc-ID → Bytes + MIME, Limits, Scope-Enforcement |
| `StandardAiChat.toContentBlock` | `vance-brain/.../ai/` | `ResolvedAttachment` → lc4j-Content-Block, provider-/capability-abhängig |
| Web-Upload | `useChatboxUpload.ts` | `POST documents/upload?projectId` → Ordner `_chatbox/` → `AttachmentRef` |
| Fenchurch-Muster | `ImageGenerateTool` | Agent erzeugt Datei → Dokument → gibt **Pfad** zurück → Markdown `![](path)` im Antworttext |

Und die vier Lücken:

1. **MCP-Bilder verpuffen.** `McpEndpointTool.invoke` reicht die Result-Map unverändert durch; im
   MCP-Paket gibt es keine Image-Behandlung. Der `content:[{type:"image",data:"<base64>"}]`-Block
   landet als JSON-**Text** in der History und wird ab 32 KB
   (`ToolResultStorage.DEFAULT_THRESHOLD_BYTES`) in den Result-Store ausgelagert. Das Modell sieht
   nie ein Bild — nur Base64-Müll oder eine Referenz darauf.
2. **Attachments sind Arthur-only.** `attachmentResolver` wird ausschließlich von `ArthurEngine`
   benutzt (`buildUserMessageWithAttachments`, privat). Frankie verwirft `uci.attachments()`
   kommentarlos — im `coding`-Recipe kommt ein angehängtes Bild nicht an.
3. **Foot kennt keine Attachments.** Kein Treffer in `vance-foot/src/main`. Anhängen ist heute
   reine Web-Funktion.
4. **Der Agent kann nichts anhängen.** Es gibt keinen Outbound-Weg; `ChatMessageDocument` hat kein
   Attachment-Feld.

## 1. Die Kernentscheidung: Bilder reiten auf einer Folge-`UserMessage`, nicht am Tool-Result

Der naheliegende Reflex — „dann hängen wir das Bild eben an die `ToolExecutionResultMessage`" —
funktioniert nicht portabel: ein Tool-Result ist in der OpenAI-kompatiblen API **Text**. Anthropic
erlaubt Image-Blöcke im `tool_result`, OpenAI nicht, und Vance fährt beide über dieselbe
langchain4j-`ToolExecutionResultMessage` (String-Content).

Deshalb der Mechanismus, auf dem **Phase 1 und Phase 4 gemeinsam** aufsetzen:

```
Tool liefert Bild
  → Bild wird Dokument im Projekt          (Default-Ablage, §6)
  → Tool-Result-Text nennt Pfad + Doc-ID   ("screenshot saved to …, attached below")
  → Engine merkt sich einen Pending-Visual  (AttachmentRef)
  → vor dem nächsten LLM-Call: eine zusätzliche UserMessage mit den Image-Content-Blöcken
```

Damit ist es **derselbe Pfad wie ein User-Attachment** — `AttachmentResolver` +
`StandardAiChat.toContentBlock` inklusive Limits, MIME-Whitelist und Capability-Prüfung. Kein
zweiter Multimodal-Weg im Code.

Konsequenzen, die vorab akzeptiert werden müssen:

- **Ein Bild kostet einen Extra-Turn-Block.** Das Modell sieht den Screenshot erst im nächsten Call,
  nicht im selben Schritt, in dem es das Tool aufgerufen hat. Das ist inhärent — es ist der Preis
  dafür, dass der Turn keine Provider-spezifische Sonderbehandlung braucht.
- **Modelle ohne Vision** müssen sauber degradieren. `toContentBlock` wirft heute
  `AttachmentException`, Arthur loggt + überspringt. Für Tool-Bilder soll stattdessen der
  Result-Text den Hinweis tragen („image not shown — model has no vision capability"), damit das
  Modell nicht auf ein Bild wartet, das nie kommt.
- **Cap pro Turn.** Ein Agent in einer Screenshot-Schleife kippt sonst das Kontextfenster. Vorschlag:
  max. 2 Bilder pro LLM-Call, max. N pro Turn, älteste fallen raus (Zahl beim Bau festlegen).

## 2. Phase 1 — MCP-Bild-Ergebnisse verwerten ✅ gebaut

**Ziel:** `chrome__take_screenshot` (und jedes andere MCP-Tool mit Image-Content) wird nutzbar.

Gebaut: `ToolImageHarvester` (`vance-brain/.../ai/attachment/`) erkennt `type:"image"`-Blöcke,
dekodiert Base64, legt die Bytes über `DocumentService.createOrReplaceBinary` als Dokument ab und
ersetzt den Block durch eine kurze Referenz (`path`, `mimeType`, `sizeBytes` plus einen Satz, der
dem Modell sagt, dass das Bild folgt). Der Aufruf sitzt in `ContextToolsApi.doInvoke` **vor**
Tag-Extraktion und Truncation — dadurch löst ein Screenshot den 32-KB-Stub gar nicht erst aus.

Die Refs laufen über einen `ToolAttachmentSink` (per Turn, wie der History-Tag-Sink) an die Engine.
Frankie leert ihn nach jedem Tool-Batch und hängt die Bilder über den Composer aus Phase 2 als
eigene `UserMessage` an.

**Zwei Dinge, die sich beim Bauen als anders herausgestellt haben als geplant:**

- **`vance-toolpack` musste gar nicht angefasst werden.** Das MCP-Wire-Format ist bereits
  strukturiert (`content[]` mit `type`/`data`/`mimeType`); die Ernte passiert brain-seitig, wo
  Dokumente existieren. Die befürchtete Dependency-Frage stellt sich damit nicht.
- **Fund nebenbei:** `ContextToolsApi.withAdditional` / `narrowTo` bauten ihre Kopie mit dem kurzen
  Konstruktor und verloren dabei Output-Truncation, History-Tags, Tool-Health und den
  Activation-TTL-Refresh. `withAdditional` ist genau das, was Arthur und Frankie bei **aktivem
  Skill** aufrufen — ein solcher Turn lief also ohne 32-KB-Cap. Mit repariert (`copyWith`),
  Regressionstest dabei.

**Arthur und Eddie** hängen ebenfalls dran: der geteilte `StructuredActionEngine` bekam den
Composer und einen `appendToolAttachments`-Aufruf an derselben Stelle, an der er nach einem
Read-Tool-Batch ohnehin die Tool-Sicht neu baut. Die Modell-Metadaten kommen als
`AttachedUserMessageComposer.Context`-Parameter durch `runActionLoopWithJudge` →
`runStructuredActionLoop` herein — `null` heißt schlicht „diese Engine zeigt keine Bilder", und die
kurzen Overloads reichen genau das durch.

**Foot-Pfad ungetestet:** läuft der MCP-Pack im Client, kommt das Bild als Base64 über den
Client-Tool-Result-Kanal zurück, bevor die Ernte greift. Größenlimit dieses Kanals prüfen, ggf. am
Foot herunterskalieren.

## 3. Phase 2 — Attachments für alle Engines ✅ gebaut

`ArthurEngine.buildUserMessageWithAttachments` (privat, ~40 Zeilen) ist nach
`vance-brain/.../ai/attachment/AttachedUserMessageComposer` gezogen:

```java
UserMessage compose(Context ctx, String text, List<AttachmentRef> refs);
// Context(tenantId, projectId, processId, chatName, providerType, capabilities)
```

Arthur ruft es statt der privaten Methode (sein eigener Anteil bleibt der Sender-Prefix für
Multi-User-Sessions — der Composer bekommt den **fertigen** Text). **Frankie** ist angeschlossen:
weil es seinen Prompt aus der persistierten History rendert (die nur Text kennt), werden bei einem
Turn mit Attachment die zugehörigen Trailing-Einträge übersprungen und aus der Inbox neu gerendert —
dieselbe Form, die Arthur schon benutzt.

Zwei Punkte, die beim Bauen dazukamen:

- **Rebuild nur bei tatsächlichem Attachment.** Attachment-freie Turns (die große Mehrheit) laufen
  byte-identisch wie vorher aus der History. Nebeneffekt und eigentlicher Grund: die
  Provider-Auflösung (`ProviderType.requireWireName`) wirft bei einem Provider außerhalb des Enums,
  und ein Turn ohne Attachment darf davon nicht abhängen.
- **Alle Trailing-UCIs werden neu gerendert, nicht nur die mit Attachment** — History-Einträge und
  Inbox-Items müssen 1:1 ausgerichtet bleiben, sonst landet die neu gebaute Nachricht hinter dem
  falschen History-Eintrag.

**Eddie und Ford lesen `attachments()` weiterhin nicht** — sie verwerfen sie wie Frankie vorher. Das
ist jeweils derselbe Handgriff und bleibt offen.

## 4. Phase 3 — Attachments im Foot-CLI ✅ gebaut

Ziel: `/attach` als Gegenstück zum Web-Composer.

- **Command** `/attach <pfad>` (mehrfach aufrufbar, staged bis zum nächsten Senden),
  `/attach` ohne Argument listet, `/attach --clear` verwirft. Staging-Zustand gehört in einen
  kleinen `PendingAttachmentService` (analog zu `AutoAiService`).
- **Upload:** `POST documents/upload?projectId` mit Multipart. `BrainRestClientService` kann heute
  nur JSON (`BodyPublishers.ofString`) — ein Multipart-Publisher muss dazu. Ordner `_chatbox/`
  wie im Web, damit beide Clients dieselbe Konvention nutzen.
- **Senden:** `ChatInputService` füllt `ProcessSteerRequest.attachments` — **das Feld existiert
  bereits**, es fließt also kein neues Protokoll.
- **Anzeige:** Anzahl gestageter Attachments in der Statuszeile, Echo beim Senden
  (`📎 screenshot.png`), analog zum `attachmentEchoPrefix` des Web-Composers.
- **Sandbox:** `/attach` liest eine lokale Datei auf **User-Initiative** — kein brain-getriebener
  Zugriff, also kein `ClientSecurityService`-Gate. Das ist der Unterschied zu Phase 4 (s.u.), und
  er muss im Code kommentiert sein, sonst wird beim nächsten Sicherheits-Review die falsche Hälfte
  „nachgezogen".

## 5. Phase 4 — Datei ↔ Dokument, und das eigentliche Attach-Tool

Zwei Bedeutungen von „attach" müssen getrennt bleiben:

| Richtung | Bedeutung | Weg |
|----------|-----------|-----|
| **(a) Modell sieht die Datei** | „schau dir dieses Bild an" | Mechanismus aus §1 — Dokument → Content-Block im nächsten Call |
| **(b) User sieht die Datei** | „hier ist das Ergebnis" | Fenchurch-Muster: Dokument + Markdown-Referenz im Antworttext |

**v1 baut nur (a)** und überlässt (b) dem bestehenden Markdown-Weg. Ein Assistant-seitiges
Attachment-Feld an `ChatMessageDocument` wäre ein zweites Konzept für etwas, das der Fenchurch-Weg
schon leistet — das ist bewusst kein Ziel (§7).

### 5.1 Was schon da ist — drei konkurrierende Namensmuster

| Tool | Richtung | Muster |
|------|----------|--------|
| `doc_import_url` | URL → Dokument | Verb „import", doc-präfigiert |
| `client_file_upload` | Client-Datei → Brain-**Workspace** | Richtungsverb, client-präfigiert |
| `client_file_download` | Brain-Workspace → Client-Datei | dito |
| `work_file_to_doc` | Workspace-Datei → Dokument | `<quelle>_to_<ziel>` |
| `doc_to_work_file` | Dokument → Workspace-Datei | dito |

Drei Muster für dieselbe Art Operation — das ist die unsaubere Stelle. Der
`work_*`-Rename von 2026-06-21 hat die
`file_*`/`client_*`/`work_*`-Systematik etabliert, aber diese vier Tools nicht mit eingesammelt.

Zwei konkrete Folgen:

- **Die Transfer-Tools sehen aus wie Work-Target-Backends, sind aber keine.** `client_file_upload`
  sitzt im `client_file_*`-Namensraum, es gibt aber weder `file_upload` noch `work_file_upload`.
  Für ein Modell, das die Systematik gelernt hat, ist das die CLIENT-Hälfte eines Paares, das nicht
  existiert. Ihre Aufgabe (Client ↔ Workspace) hat zwei **feste** Endpunkte und ist deshalb gar
  nicht dispatch-fähig — sie gehören nicht in die `file_*`-Familie, sondern daneben.
- **Die Doc-Brücke ist halb da, aber text-only.** `work_file_to_doc` cappt auf
  `MAX_IMPORT_CHARS` Zeichen, `doc_to_work_file` schreibt den *inline body*. Für Attachments
  (Bilder, PDFs) brauchen wir **Binär** — die Namen existieren, die Fähigkeit nicht. Und die
  CLIENT-Seite fehlt ganz.

### 5.2 Namenskonvention (hart, aus dem Dispatcher abgeleitet)

`AbstractWorkTargetTool` deklariert seine Backends explizit (`FileWriteTool`:
`clientBackend()="client_file_write"`, `workBackend()="work_file_write"`). Daraus folgen zwei
Regeln:

1. Präfix ist **`work_`**, nicht `workspace_`.
2. Der Verb-Teil ist in allen dreien **identisch** — der Wrapper-Name ist der Backend-Name minus
   Präfix. Kein `to_doc` in der einen und `_doc` in der anderen Variante.

Regel 2 entscheidet auch die Richtungsfrage: `upload`/`download` sind aus Sicht des Workspace
sinnlos (er *ist* server-seitig), `<quelle>_to_<ziel>` ist eindeutig und existiert bereits im Code.
Der dispatchte Teil bleibt aber `file_`-präfigiert, weil genau dieses Präfix „wird nach Work-Target
aufgelöst" bedeutet — deshalb `file_from_doc` statt `doc_to_file`, sonst ist der Wrapper nicht mehr
durch Präfix-Streichen aus dem Backend ableitbar.

### 5.3 Vorgeschlagenes Zielschema

**Dispatcht (Datei-Seite variiert → `file_*`-Familie):**

| Wrapper | CLIENT-Backend | WORK-Backend | Status |
|---------|----------------|--------------|--------|
| `file_to_doc` | `client_file_to_doc` | `work_file_to_doc` | WORK ✅ vorhanden (text-only), CLIENT neu |
| `file_from_doc` | `client_file_from_doc` | `work_file_from_doc` | Umbenennung von `doc_to_work_file`, CLIENT neu |

**Feste Endpunkte (nicht dispatch-fähig → eigener Namensraum):**

| Neu | Heute |
|-----|-------|
| `transfer_client_to_work` | `client_file_upload` |
| `transfer_work_to_client` | `client_file_download` |

`doc_import_url` bleibt wie es ist — eigener Quelltyp, etablierter Name.

`file_from_doc` ist kein Selbstzweck: es ist der Weg, wie ein Agent ein Dokument dorthin bringt,
wo ein Kommandozeilen-Werkzeug es lesen kann.

**Die Umbenennungen sind ausgelagert:** [tool-naming-sweep.md](tool-naming-sweep.md) — dort Tier A
(diese vier, vor Phase 4 fällig, ~19 Dateien) und Tier B (weitere Ausreißer im Inventar, unabhängig
von Attachments). Kein Recipe-YAML und kein Test betroffen.

### 5.4 Das Attach-Tool: `doc_attach`, ohne Varianten

Anhängen operiert auf einem **Dokument**, nicht auf einer Datei — und ein Dokument liegt in genau
einem Namensraum (dem Projekt). Damit ist die Work-Target-Frage für diesen Schritt gegenstandslos:
**`doc_attach(path)` braucht keine client/work-Varianten.** Varianten braucht nur der Schritt, der
Bytes von irgendwo liest, also §5.3.

Damit löst sich auch die Redundanz-Frage auf: mit `file_to_doc` in der Familie wäre ein
kombiniertes `file_attach` (importieren **und** anhängen) genau die Dopplung, die es zu vermeiden gilt.
Der Ablauf ist stattdessen komponiert:

```
chrome__take_screenshot(filePath=/tmp/x.png)
file_to_doc('/tmp/x.png')          → legt das Dokument an, gibt den Pfad zurück
doc_attach('<pfad>')               → Modell sieht es im nächsten Call
```

Der Preis sind zwei Tool-Calls statt einem, also ein zusätzlicher LLM-Roundtrip. Wer den sparen will,
gibt `file_to_doc` ein optionales `attach: true` — ein Flag am richtigen Tool statt eines
zweiten Tools mit überlappender Aufgabe. (Entscheidung offen, §9.)

**Für Screenshots braucht es beides ohnehin nicht:** Phase 1 macht aus dem MCP-Bild direkt ein
Dokument und hängt es an. Die Tools decken den anderen Fall ab — „da liegt eine Datei, schau sie
dir an".

**Sicherheitspunkt:** auf `WorkTarget=CLIENT` liest `client_file_to_doc` eine Datei auf dem
Nutzer-Rechner, und zwar **brain-getrieben** — exakt der Fall, für den die Foot-Sandbox existiert.
Es muss also durch `ClientSecurityService` wie `client_file_read`, mit demselben Glob-Gate. Ohne das
wäre es ein Sandbox-Bypass für beliebige Dateien. `doc_attach` selbst braucht kein Gate: es liest
nur ein Dokument, für das die Projekt-Autorisierung ohnehin gilt.

MIME-Whitelist: dieselbe wie `AttachmentResolver.ALLOWED_MIMES` — nichts Eigenes.

## 6. Wo das Dokument landet, und wie groß es sein darf

Kein eigener Ordner nötig: der Zielpfad ist ein **optionaler Parameter** von `file_to_doc`. Fehlt
er, greift die Konvention des Web-Composers — `_chatbox/<random>_<dateiname>` —, damit beide Wege
dieselbe Ablage benutzen und ein automatisch erzeugter Anhang später auffindbar ist.

Größenlimits: es gibt heute **zwei** verschiedene, und das neue Tool muss sich für eines entscheiden.

| Grenze | Wert | Gilt für |
|--------|------|----------|
| `vance.ai.attachment.max-bytes-per-file` | 20 MB | was in einen LLM-Call darf |
| `vance.ai.attachment.max-bytes-per-request` | 32 MB | Summe pro Call |
| `DocImportUrlTool.MAX_IMPORT_BYTES` | 10 MB | URL-Import |

Für `file_to_doc` zählt die Attachment-Grenze, denn genau dorthin ist die Datei unterwegs — und
zwar **früh geprüft**, mit klarer Fehlermeldung statt eines Abbruchs erst beim LLM-Call. Kein
automatisches Aufräumen in v1; eine Retention-Policy ist ein eigenes Thema und die einzige Stelle,
an der dieses Feature sonst langsam den Speicher füllt.

## 7. Nicht-Ziele (v1)

- **Kein Attachment-Feld an `ChatMessageDocument`.** Attachments reiten heute nur auf dem Turn, der
  sie eingereicht hat (`ProcessSteerRequest`-Javadoc sagt das explizit); das bleibt so. Ein Bild aus
  Turn 3 ist in Turn 8 nicht mehr im Kontext — wer es wieder braucht, hängt es wieder an bzw. das
  Modell hängt es mit `doc_attach` erneut an.
- **Keine Inline-Bilder im Terminal.** Foot zeigt Anhänge als Namen/Pfad. iTerm2-/kitty-Bildprotokolle
  sind ein separates, rein kosmetisches Thema.
- **Kein Audio/Video.** MIME-Whitelist bleibt wie sie ist.
- **Kein automatisches Aufräumen** von `_chatbox/`.

## 8. Reihenfolge

```
Phase 2 (Composer extrahieren, Frankie anschließen)   ← klein, entblockt alles andere für coding/
Phase 1 (MCP-Bilder → Dokument → Pending-Visual)      ← der eigentliche Screenshot-Fix
Phase 4 (file_to_doc / file_from_doc / doc_attach + Umbenennungen, nutzt den Mechanismus aus 1)
Phase 3 (foot /attach)                                ← unabhängig, jederzeit einschiebbar
```

Phase 2 zuerst, weil Phase 1 und 4 sonst nur in Arthur wirken. Phase 3 hängt an nichts und kann
parallel laufen.

## 9. Offene Entscheidungen

- **Bild-Cap pro Call/Turn** (Vorschlag: 2 pro Call).
- **Downscaling am Foot**, bevor ein Screenshot über den Client-Tool-Kanal geht — ab welcher Größe,
  und macht es der Foot oder das Brain?
- **Verhalten ohne Vision-Capability**: Result-Text-Hinweis (Vorschlag) vs. Tool-Fehler.
- **Ein Roundtrip oder zwei**: optionales `attach: true` an `file_to_doc` (spart den zweiten
  Call) vs. striktes Komponieren aus `file_to_doc` + `doc_attach`.
- **Binär-Import**: `work_file_to_doc` erweitern (ein Tool, Text *und* Binär) vs. daneben stellen.
  Der Zeichen-Cap gilt für inline-body-Dokumente; ein Bild muss über den Storage-Pfad.
- **Umbenennung jetzt oder mit Phase 4?** Sie ist von den Attachments unabhängig und in sich
  abgeschlossen (§5.3) — als eigener Commit vorziehbar.

## 10. Tests

- **Phase 1:** Unit auf dem Image-Extraktor (MCP-Result mit/ohne Image-Block, Base64-Müll,
  mehrere Bilder), plus ein Engine-Test, dass die Folge-`UserMessage` die Blöcke trägt.
- **Phase 2:** Composer-Unit (Blöcke + Text-Reihenfolge, Resolver-Fehler → Text-Fallback),
  Frankie-Loop-Test analog zum bestehenden `FrankieEngineSkeletonTest`.
- **Phase 3:** `/attach`-Command-Unit (Staging, Clear, fehlende Datei), Multipart-Publisher-Unit.
- **Phase 4:** Sandbox-Gate-Test (`client_file_to_doc` gegen eine deny-Regel → verweigert) — der
  wichtigste Test des ganzen Pakets.
- **E2E:** ein `@Tag("it")`-Test in `qa/ai-test/`, der ein Bild-Dokument anlegt, es per
  `ProcessSteerRequest.attachments` an eine Frankie-Session hängt und prüft, dass der Content-Block
  im ausgehenden Request landet (Mock-Provider, kein echter Model-Call).
