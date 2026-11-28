# Integration Tokens

> Langlebige, verengte Credentials für externe Integrationen — Browser-Extension, Skript, Webhook-Konsument. Status: **v1 gebaut**, Browser-Verifikation offen.

## 1. Wozu

Eine externe Integration braucht einen Ausweis, der **nicht** der volle Ausweis ihres Menschen ist. Ein Browser-Plugin, das Links in eine Liste legt, soll Links in eine Liste legen können — und sonst nichts. Es hält seinen Ausweis über Monate auf einem Gerät, das nicht der Server ist.

Damit stehen drei Anforderungen zusammen, die sich sonst gegenseitig ausschließen:

1. **Langlebig** — niemand tippt monatlich ein Passwort in eine Extension.
2. **Schmal** — der Ausweis darf nur die Fläche der Integration erreichen.
3. **Widerrufbar** — genau *weil* er langlebig ist und außer Haus liegt.

Der bestehende `ACCESS`-Token erfüllt nur (1) nicht, der `REFRESH`-Token nur (2) und (3) nicht. `INTEGRATION` ist die vierte Token-Art, die alle drei zusammen erfüllt.

## 2. Was es nicht ist

**Kein zweiter Autorisierungspfad.** Ein Integration-Token ist ein **Authentisierungsverfahren**, kein Grund, die Ausweispflicht zu umgehen. Es gibt keinen `/public/`-Namensraum, keinen Endpunkt, der seinen Key selbst prüft, und keinen Controller, der für diesen Fall etwas anderes tut als sonst. Der Token läuft durch dieselbe Filterkette, setzt dieselben drei Request-Attribute wie ein JWT und landet in demselben `SecurityContext`.

Der Grund ist mechanisch, nicht ästhetisch: `SecurityContextFactory.fromRequest` **wirft**, wenn die Attribute fehlen. Ein Controller hinter einem offenen Präfix kann `authority.enforce(request, …)` also gar nicht aufrufen — er müsste seine Autorisierung neben dem Permission-System erfinden, und dieselbe Ressource hätte zwei Türen mit verschiedenen Schlössern. Wer den Key hätte, hätte Rechte, die in keinem Grant stehen.

**Kein zweites Geheimnis.** Ein JWT mit `jti` plus Registry-Zeile *ist* die Kombination aus signiertem Token und widerrufbarem Key. Der signierte Teil transportiert die Claims, die Zeile trägt die Lebendigkeit. Zwei Credentials in einer Extension wären zwei Angriffsflächen für eine Eigenschaft.

**Kein API-Key-Tausch gegen kurzlebige Token.** Die Bauform (`REFRESH`-artig: langlebiger Key mintet 15-Minuten-Token) wurde erwogen und verworfen. Ihr einziger Vorteil ist ein signaturbasierter heißer Pfad ohne DB-Lookup — für eine Integration mit einer Handvoll Requests pro Tag eine Optimierung ohne Last. Bezahlt würde sie mit schlechterem Widerruf (der getauschte Token lebt bis zum Ablauf und ist nicht killbar), Refresh-Logik im Client, und der Frage, wie der Scope den Tausch überlebt.

## 3. Die zwei Verengungen

Ein Token trägt zwei Restriktionen, und beide sind nötig, weil jede allein ein Loch lässt.

### 3.1 Scope-Profile (`scp`) — welche Fläche

Ein **Name**, kein Pfad-Liste. Aufgelöst wird er zur **Prüfzeit** gegen die Beans im laufenden Prozess.

Das ist die tragende Entscheidung dieses Systems. Diese Token sind per Definition langlebig; eine zur Mint-Zeit eingebackene Pfadliste ist eine Berechtigungsentscheidung, die an dem Tag einfriert, während die URLs weiterlaufen. Konkret in diesem Baum: `POST`, `PATCH` und `DELETE` auf `/addon/links/entry` sind **derselbe Pfad**. Splittet das jemand auf, gälte ein Jahr alter Token zu viel oder zu wenig — ohne Fehler, ohne Spur.

Der Preis ist, dass man einem Token allein nicht ansieht, was er darf. Das beantwortet die Profil-Registry, und zwar mit der heutigen Wahrheit.

Ein Profil ist eine **Decke**, nie eine Erlaubnis.

**`scp` ist eine Liste**, weil ein Fremdwerkzeug regelmäßig mehr als eine Sache
tut — eine Browser-Erweiterung, die Links merkt *und* Seiten importiert,
braucht zwei Fähigkeiten und darf trotzdem nur einmal eingerichtet werden.

Die Alternative wäre gewesen, die Flächen in *ein* Profil zu verschmelzen. Dann
müsste jemand ein Profil deklarieren, das Routen zweier fremder Module nennt —
und ein Profil beschreibt eine **Integration**, keine App. Als Liste bleibt
jedes Profil bei seinem Besitzer, und die Vereinigung ist die Entscheidung des
Menschen beim Minten.

Das bricht §4 nicht: die Vereinigung zweier Decken bleibt durch die Grants des
Accounts und den Projekt-Pin gedeckelt. Die Regel sagt, dass der Token nicht
mehr kann als der Account — nicht, dass er nur eine Fähigkeit haben darf.

Zwei Regeln beim Prüfen: **ein unbekanntes Profil tötet den Token** (er wurde
ausgestellt, um eine Fähigkeit zu tragen, die dieser Brain nicht mehr hat; den
Rest still zu bedienen beantwortet eine andere Frage), und **verlangt irgendein
getragenes Profil ein Projekt, braucht der Token eines** — die Alternative wäre,
den Pin pro getroffener Route zu entscheiden, dann hinge „ist dieser Token
gepinnt?" davon ab, welchen Endpunkt er gerade ruft.

### 3.2 Projekt-Pin (`pid`) — welcher Ausschnitt

Die Fläche allein begrenzt das **Ziel** nicht. `POST /addon/links/entry?projectId=…` nimmt das Projekt als Query-Parameter — ein nur flächen-verengter Token dürfte in die Links-App *jedes* Projekts schreiben. Das wäre dieselbe Breite, nur verschoben.

Deshalb trägt der Token zusätzlich das Projekt, und `PermissionService` schneidet dagegen — gegen die Ressource, die der Endpunkt **tatsächlich angefasst hat**, nicht gegen einen Parameter, dessen Namen der Filter raten müsste.

Ein Profil, das kein Projekt braucht, muss das ausdrücklich sagen (`requiresProject()`); der Default ist `true`, weil ein Token, der vergessen hat welches Projekt, alle erreicht.

Umgekehrt **verweigert** ein Profil ohne Projektbezug (`mcp`, `agents`) einen Pin: das Minting antwortet 400, wenn ein solches Profil mit `projectId` angefragt wird oder mit einem projektpflichtigen Profil in einem Token gemischt ist, und `NarrowedCredentialCheck` weist einen Token mit `pid` und einem solchen Profil zur Laufzeit ab. Grund: hinter diesen Türen baut die Tool-Ausführung den `SecurityContext` aus dem User allein — der Pin wirkte nur am Eingangs-Gate und sähe angepinnt aus, ohne es zu sein.

**Der Pin reist mit dem Tool-Aufruf.** Tools bilden ihren `SecurityContext` aus dem Aufruf-Kontext, nicht aus dem
Request. Deshalb trägt `ToolInvocationContext.confinedToProject` den Pin bis dorthin: die MCP-Projekt-Tür setzt ihn aus
dem Token (`McpCaller`), und `SecurityContextFactory.forToolSubject(ctx)` / `writeActor(ctx, path)` sowie der
`ToolDispatcher` bilden daraus `SecurityContext.restrictedUser`. Eine Verengung ohne User wird abgelehnt, nie zu
SYSTEM. Wer den Aufruf dagegen für eine **andere** Person ausführt (Inbox-Besitzer, Entscheider), nutzt weiter die
Form mit Namen. Dass kein Tool das Muster `forToolSubject(ctx.tenantId(), ctx.userId())` zurückbringt, bewacht
`CredentialConfinementGuardTest` (die Ausnahmeliste ist leer). Apps (`VanceApplication`) bauen ihr Subjekt aus
`ctx.toolContext()`; `CreateContext`/`RefreshContext` tragen dafür `confinedToProject`. Workflow-Läufe unter einem Pin: [workflows](workflows.md) §10a.

## 4. Schnitt, nie Vereinigung

> **Die Sicherheitseigenschaft:** ein Integration-Token kann **niemals mehr** als der Account dahinter — nur weniger.

Durchgesetzt in `PermissionService.check`, an derselben Stelle, die schon „genau ein Provider, sonst Boot-Fail" bewacht. Der `PermissionProvider`-SPI sieht die Verengung **gar nicht** — kein Provider, auch kein EE-Governor, kann einen verengten Kontext versehentlich weiten.

Drei Feinheiten, die alle einen Test haben:

- **Die Verengung wird vor der System-Trust-Abkürzung geprüft.** `WriteReason.SYSTEM` heißt „dieser Schreibvorgang ist policy-seitig legitim", nicht „dieser Aufrufer darf in ein anderes Projekt". Scope wird vor Policy beantwortet, sonst trüge der System-Zweig einen verengten Token aus seinem Projekt heraus.
- **Ressourcen ohne Projekt werden abgelehnt** — Tenant, User, Team, Inbox-Item, tenant-scoped Setting. Fail-closed, weil „können wir nicht einordnen" nicht als „geht in Ordnung" gelesen werden darf: sonst weitete jede neue `Resource`-Art still jeden bereits ausgegebenen Token.
- **Das `switch` ist exhaustiv über das sealed `Resource`.** Eine neue Art bricht die Kompilierung genau hier — dem Moment, in dem zu entscheiden ist, ob sie ein Projekt trägt.

## 5. Widerruf

Ein JWT ist selbsttragend: einmal signiert gilt es bis zum Ablauf, und es gibt keinen Rückweg. Die Registry-Zeile (`integration_tokens`, Schlüssel `jti`) ist der Rückweg.

- **Unbekannte `jti` gilt als widerrufen.** Deckt beides ab: einen Mint, der zwischen Signieren und Schreiben starb, und eine von Hand gelöschte Zeile.
- **Jeder Schreibvorgang auf der Zeile fasst genau ein Feld an** (`$set` via `MongoTemplate`), nie ein `save()` des gerade gelesenen Dokuments. Sonst ist `lastUsedAt` ein Lost Update auf dem Feld, das nie verlieren darf: Request liest die Zeile, der Besitzer widerruft, der Request schreibt seine veraltete Kopie zurück — und `revokedAt` ist still wieder `null`, dauerhaft. Der Widerruf ist auf `revokedAt is null` bedingt, was den ursprünglichen Zeitstempel strukturell hält statt per Read-then-Write.
- **Der Projekt-Pin wird gegengeprüft**, genau wie Tenant und User: die Signatur beweist, dass die Claims von uns sind, der Abgleich beweist, dass sie *zu dieser Zeile* geminted wurden. Das ist die Stelle, an der ein **Projekt-Rename** den Token anhält statt ihn still umzulenken — ein signierter Claim kann einem Rename nicht folgen. Ohne die Prüfung würde ein Token, dessen Projekt umbenannt wurde, auf das **neue** Projekt zeigen, das den alten Namen erbt. Der Wartungs-Handler stempelt beim Rename zusätzlich `revokedAt`, damit die Liste des Besitzers das auch sagt.
- **Die Zeile wird vor dem Token geschrieben.** Der Fehlerfall ist dann eine Zeile ohne Token (harmlos, taucht in der Liste auf) statt eines Tokens ohne Zeile.
- **Kein TTL-Index.** Eine abgelaufene Zeile bleibt — sie ist, was der Besitzer in „meine Tokens" sieht.
- **Mit einem OAuth-Login geminted** (Aufrufer ist ein OAuth-`account`-Token): die Zeile trägt `parentGrantId` = Grant des Aufrufers und wird mit dem Grant widerrufen (oauth-server.md §5.4) — sonst überlebte ein über eine gestohlene, längst widerrufene CLI-Anmeldung geminteter Token. Ein bloßes Ablaufen des Grants widerruft nicht.
- **Der Token selbst wird nie gespeichert.** Er erscheint genau einmal, in der Mint-Antwort. Eine Oberfläche, die ein Credential erneut anzeigen kann, ist eine zweite Stelle, aus der es abfließt.

### 5.1 Die Cache-TTL *ist* die Widerrufs-Latenz

Der Liveness-Check ist gecacht (`vance.integration-token.cache-ttl-seconds`, Default 30). Das ist der bewusste Handel: ohne Cache kostet jeder Request einen Mongo-Read, mit unbegrenztem Cache arbeitet ein widerrufener Token weiter.

Entscheidend ist, **wer die Zahl setzt**: die Latenz ist eine Konfiguration des Betreibers, keine Eigenschaft eines vor einem Jahr ausgegebenen Tokens. Auf dem Pod, der widerruft, wirkt es sofort (lokale Eviction); andere Pods merken es innerhalb des Fensters. Ein Cross-Pod-Invalidierungskanal ist bewusst **nicht** gebaut — ein Kanal, der still ausfallen kann, macht die Schranke unzuverlässiger, nicht zuverlässiger.

`lastUsedAt` wird aus demselben Cache-Miss geschrieben, also höchstens einmal pro Fenster. Es ist das Einzige, woran ein abgeflossener oder vergessener Token je auffällt.

## 6. Minten

`POST /brain/{tenant}/integration-tokens` — **nur für sich selbst** und **nur mit einem `ACCESS`-Token**.

Die zweite Bedingung ist die wichtigere: ein verengtes Credential darf keine Credentials erzeugen, sonst läuft es Profil für Profil aus seiner eigenen Beschränkung heraus. Dieselbe Regel, aus der `AccessController.refreshToken` nur `ACCESS` akzeptiert.

Zusätzlich verlangt der Mint `WRITE` auf das gepinnte Projekt. Der Schnitt aus §4 machte einen zu breiten Token ohnehin wirkungslos — aber ein Token, der sich anmeldet und dann jeden Call verliert, ist ein schlechtes Ding zum Weitergeben. Besser im Moment des Fehlers ablehnen.

| Route | |
|---|---|
| `GET …/integration-tokens/profiles` | Was dieser Brain anbietet — Quelle des Mint-Formulars |
| `GET …/integration-tokens` | Eigene Tokens (nie mit Wert) |
| `POST …/integration-tokens` | Minten; Antwort trägt den Token **einmal** |
| `DELETE …/integration-tokens/{tokenId}` | Widerrufen |

Lebensdauer: Default 90 Tage, Maximum 365. Großzügig, weil der Widerruf die Kontrolle ist und der Ablauf das Sicherheitsnetz — aber nicht unbegrenzt: ein Credential, an dessen Ausgabe sich niemand erinnert, soll von selbst aufhören.

Fremde Token-Id beim Widerruf ist **404, nicht 403** — ein Fremder soll nicht durch ein „darfst du nicht" erfahren, dass eine Id existiert.

Der Mint schreibt einen Audit-Eintrag auf **WARN**: anders als ein Login erzeugt er etwas, das weiterläuft, während niemand hinsieht.

## 7. Profile deklarieren

`IntegrationScopeProfile` ist eine Bean, deklariert von dem, der die Fläche besitzt — dieselbe Naht wie `ShareHandler`, `RunSource`, `DamogranTask`. Doppelte `id` oder ein Profil ohne Flächen **brechen den Boot**: eine Mehrdeutigkeit in einer Autorisierungs-Eingabe ist ein Startfehler, keine Warnung.

`IntegrationSurface` trägt **Methode und Pfad**, Pfad Ant-artig und relativ zum Tenant-Root. Ein Pattern ohne führenden `/` wird abgelehnt — es würde nie matchen und sähe dabei konfiguriert aus.

### 7.1 Mitgeliefert: `links-capture`

Genau die drei Capture-Routen der Links-App (`app-links.md` §6.1):

```
GET  /addon/links/groups
GET  /addon/links/entry/lookup
POST /addon/links/capture
```

Das ist eine engere Erlaubnis, als es aussieht: **ein Token dieses Profils kann die Liste nicht lesen.** Es kann nach einer URL fragen, die es ohnehin schon kennt, die Gruppennamen holen und speichern. Genau das tut so ein Werkzeug — Badge, Dropdown, Speichern.

Zwei Auslassungen sind lehrreich:

- **`GET /addon/links/scan`** ist draußen. Ein Capture-Tool wollte die volle Liste nur, um „ist diese Seite schon gespeichert" zu beantworten; `/entry/lookup` beantwortet das mit einer Zeile.
- **`POST /addon/links/groups`** ist draußen, obwohl `GET` auf demselben Pfad drin ist — und es *schreibt die Überschriften um*. Das ist der schärfste Fall für methoden-bewusste Flächen in diesem Profil: die Inhalte eines Dropdowns zu lesen darf nicht das Recht mittragen, sie neu zu definieren. Ein pfad-basiertes Profil hätte hier stillschweigend beides erlaubt.

Ebenfalls draußen: `/entry` mit allen drei Verben, `/entry/viewed` (ein Erfassungswerkzeug hakt nichts ab — nichts, was es weiß, sagt, dass ein Mensch eine Seite gelesen hat), `reorder`, `group/rename`, `rebuild`.

### 7.0 Mitgeliefert: die MCP-Türen

`mcp-project` (`POST|GET /mcp/*`, Pin Pflicht), `agents` (`POST|GET /agents`,
ohne Pin) und `mcp` (`POST|GET /mcp`, ohne Pin; die globale Tür, zusätzlich
gegated durch `mcp-global-access.yaml`). Dieselben drei Profile tragen auch
die OAuth-Tokens der Türen — der OAuth-Server ist eine
zweite Ausstellungsform für dieselbe Verengung, keine zweite Verengung.

### 7.1a Mitgeliefert: `web-grab`

Genau eine Fläche, `POST /grab` — siehe web-grab.md. Keine
Leseroute: ein Grab schreibt, was der Browser schon hat. Getrennt von
`links-capture` statt zu einem „browser-extension"-Profil verschmolzen, weil ein
Token beide tragen kann und die Vereinigung dann die Entscheidung des Menschen
ist statt eine, die in einem Profil festgebacken ist, das niemand nochmal
liest.

Löschen braucht so ein Werkzeug nie: `/capture` ist idempotent auf der URL und meldet, welcher der beiden Fälle eintrat.

## 7.2 Oberfläche

Es gibt (noch) keine zentrale „meine Tokens"-Seite; geminted wird dort, wo der
Zugang gebraucht wird — für `links-capture` hinter dem ⚙ der Links-App
(`app-links.md` §8.2). Die REST-Anbindung liegt trotzdem in **`@vance/shared`**
(`rest/integrationTokens.ts`), nicht im Addon: das Credential gehört dem
Account, nicht der App, die zufällig den Knopf anbietet — und die Profilseite
als zweiter Aufrufer soll das nicht nachbauen müssen.

### Der Verbindungs-String

Was ein Fremdwerkzeug braucht, in einem Feld zum Kopieren
(`@vance/shared/rest/integrationConnection.ts`):

```
vancetope1.<base64url({brainUrl, tenant, projectId, target?, profile, token, expiresAt?})>.<checksum>
```

- **`target` ist ein Ziel, keine Grenze.** Der Token ist auf das *Projekt*
  verengt; der Ordner sagt nur, wohin geschrieben werden soll. Jede Oberfläche,
  die ihn anzeigt, muss das dazusagen.
- **Im Browser gebaut**, weil die externe Brain-URL das Einzige ist, was ein
  Server hinter einem Proxy zuverlässig falsch beantwortet.
- **Die Prüfsumme deckt ab, was die JWT-Signatur nicht abdeckt** — URL, Projekt,
  Ordner. Damage-Check, keine Sicherheitsmaßnahme.

## 8. Grenzen (v1)

- **Der WebSocket ist gesperrt.** Nach dem Upgrade wird der `SecurityContext` aus `ConnectionContext` gebaut, der nur Tenant und User trägt — ein gepinnter Token käme **ungepinnt** heraus. Heute deklariert das niemand; genau deshalb steht die Sperre jetzt schon da, sonst reichte das erste Profil mit `/ws` still einen unverengten Socket heraus. Richtig öffnen heißt: `ConnectionContext` die Verengung beibringen.
- **Minten nur am Ort des Bedarfs.** Minten gibt es nur dort, wo ein Profil
  eine Oberfläche dafür anbietet (heute: das ⚙ der Links-App). **Auflisten und
  Widerrufen** über alle Profile hinweg gibt es seit dem OAuth-Server auf
  `connected-accounts.html` („Apps mit Zugriff auf dein Konto“, zusammen mit
  den OAuth-Grants).
- **Kein CORS.** Der Brain setzt keine CORS-Header; das ist eine Header-Frage und keine Auth-Frage. Aus einem MV3-Background-Worker mit `host_permissions` braucht es keins, aus einem Content-Script hülfe auch ein offener Endpunkt nicht.
- **Der Projekt-Pin ist ein einzelnes Projekt**, keine Liste.

## 9. Wartung

`integration_tokens` trägt `projectId` **und** `userId`, hat also beide Handler:

- **User-Handler**, `OWNED`, Order **400** (vor dem gewöhnlichen Block): ein verwaistes Credential ist kein schaler Datensatz, sondern ein lebendes Secret — und hier schärfer, weil die Zeile *die* Widerrufsinstanz ist. Bliebe sie, authentisierte der Token draußen weiter als ein Benutzer, den es nicht mehr gibt. Die frühe Position ist Sicherheitsmarge, keine Kaskade: ein halb gescheiterter Lauf soll nicht der sein, der ein funktionierendes Credential zurückließ.
- **Projekt-Handler**, Order 100: Löschen **ist** Widerrufen (unbekannte `jti` = tot). Bliebe die Zeile, käme das nächste Projekt gleichen Namens mit dem lebenden Credential eines Fremden zur Welt. Der **Rename widerruft**: der Pin lebt in den signierten Claims und kann einem Rename nicht folgen, die Zeile beschreibt den Token danach also nicht mehr — der Gegenabgleich in §5 schließt das Loch, der `revokedAt`-Stempel macht es in der Liste sichtbar.

## 10. Referenz

- `TokenType.INTEGRATION`, `VanceJwtClaims.integration(…)` (`vance-shared/jwt`)
- `IntegrationTokenDocument` / `-Repository` / `-Service` (`vance-shared/integration`)
- `SecurityContext.restrictedUser(…)`, `PermissionService.withinCredentialScope` (`vance-shared/permission`)
- `IntegrationScopeProfile`, `IntegrationSurface`, `IntegrationScopeRegistry`, `IntegrationTokenAuthService`, `IntegrationTokenController` (`vance-brain/access`)
- `LinksCaptureScopeProfile` (`vance-addon-brain-links`)
