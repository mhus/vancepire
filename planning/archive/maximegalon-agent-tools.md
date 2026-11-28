# Maximegalon-Tools für Agenten — Recherche und Definition

> **Status:** Entwurf, kein Code. Ziel ist eine LLM-Tool-Familie, mit der Agenten
> Maximegalon-Threads **lesen** und **beitragen** können, ohne die Invarianten aus
> `specification/public/maximegalon-system.md`
> zu brechen.
>
> **Maßstab (Nutzer-Vorgabe):** *„hier wäre eine saubere Recherche und Definition der
> Tools wichtig, damit Agenten nicht falsche Instruktionen bekommen."* Jede
> Tool-Beschreibung, die ein Modell in die Irre führt, ist ein Fehler im Design,
> nicht im Modell. Deshalb steht in diesem Dokument bei jedem Tool nicht nur *was*
> es tut, sondern die **Formulierung**, die den bekannten Fehlgriff abfängt.

---

## 1. Ist-Zustand

### 1.1 Das einzige Tool

Es gibt **genau ein** Inbox-Tool:
`vance/vance-brain/src/main/java/de/mhus/vance/brain/tools/inbox/InboxPostTool.java`
(`inbox_post`, 302 Zeilen).

| Eigenschaft | Wert | Referenz |
|---|---|---|
| `name()` | `inbox_post` | `InboxPostTool.java:99` |
| `primary()` | `false` | `InboxPostTool.java:110` |
| `deferred()` | *nicht überschrieben* → `false` | `Tool.java:137` |
| `searchHint()` | *nicht überschrieben* → `""` | `Tool.java:250` |
| `labels()` | `{executive}` | `InboxPostTool.java:120` |
| Autorisierung | `Resource.InboxItem(tenant, null, targetUserId)` + `WRITE`, Subjekt `forToolSubject(tenant, ctx.userId())` | `InboxPostTool.java:135-138` |
| Zusatz-Check | `Resource.Document(...)` + `READ` für `documentRef` | `InboxPostTool.java:231-235` |
| Datenhoheit | ruft `MaximegalonService.create` | `InboxPostTool.java:166` |

Das Tool **schreibt** — es kann einen Thread erzeugen. Es kann **nichts lesen**,
nichts fortsetzen, nichts abschließen. Für einen Agenten ist die Inbox damit heute
eine **Einbahnstraße**: er kann hineinlegen und nie wieder hineinsehen.

Konkret fehlt:

- Ein Agent, der einen `FEEDBACK`-Ask gestellt hat, kann nicht nachsehen, ob geantwortet
  wurde. (Er wird über den Steer-Pfad benachrichtigt, aber er kann nicht *nachfragen*.)
- Ein Agent kann den Verlauf eines Threads nicht lesen — die Klärung, für die
  §6 der Spec eigens gebaut wurde, ist für ihn unsichtbar.
- Ein Agent kann nichts zu einem laufenden Anliegen beitragen. §4 der Spec sagt
  ausdrücklich: *„Erinnern wird ein Beitrag statt einer Dauerschleife."* Genau dieser
  Beitrag ist die naheliegendste Agenten-Handlung und existiert nicht.
- Der Nutzer kann „was liegt in meiner Inbox?" nicht an einen Agenten delegieren.

### 1.2 Das Manual dazu

`vance/vance-brain/src/main/resources/vance-defaults/_vance/manuals/inbox-post.md`
(142 Zeilen, Header mit `triggers:` + `summary:`, konventionskonform). Es beschreibt
ausschließlich das Erzeugen. Der Thread-Teil des Modells (Messages, `readBy`,
`participants`, Reactions) kommt darin **nicht vor** — ein Agent hat also heute
nicht nur kein Werkzeug, sondern auch keinen Begriff davon, dass es Threads gibt.

### 1.3 Wer sonst Threads erzeugt und mutiert

**15 erzeugende Call-Sites.** `MaximegalonRepository` ist package-private
(`vance/vance-shared/.../inbox/MaximegalonRepository.java:12`) — es gibt **keinen**
Weg an `MaximegalonService.create` vorbei. Die Datenhoheit ist heute intakt und
darf es bleiben.

| Call-Site | Kontext | Besonderheit |
|---|---|---|
| `InboxPostTool.java:166` | LLM-Tool `inbox_post` | das einzige generische Post-Tool |
| `InboxController.java:493` | REST `POST /share/inbox` | iOS-Share-Extension |
| `GateTaskExecutor.java:154` | Magrathea-Gate | Id vorab, `linkInboxItem:151` |
| `SlartibartfastEngine.java:1225` | ESCALATION | **`assignedToUserId = null`** |
| `slartibartfast/phases/ConfirmingPhase.java:282` | CONFIRMATION | **unassigned** |
| `MarvinEngine.java:1694` | `USER_INPUT`-Node | `setInboxItemId:1695` |
| `thinkengine/plan/PlanModeService.java:333` | Recompaction-Offer | **unassigned (`""`)**, Tag `RECOMPACTION_OFFER` |
| `fook/FookService.java:477` | Support-Quittung | Service-Accounts werden übersprungen (`:449`) |
| `fook/upstream/FookUpstreamService.java:350` / `:377` | Upstream-Status / -Kommentar | `OUTPUT_TEXT` bzw. `FEEDBACK` |
| `milliways/InboxShareHandler.java:132` | Milliways-`inbox`-Handler | Empfänger vorab per `InboxItem` WRITE gefiltert |
| `ursahooks/UrsaHookService.java:201` | Hook-Parse-Fehler | |
| `ursascheduler/UrsaSchedulerService.java:960` | Auto-Disable-Notiz | |
| `kit/provisioning/KitProvisioningCheck.java:163` | Kit-Divergenz | `effectType="kit.provisioning.divergence"` — **für den existiert kein `InboxEffect`-Bean** |
| `vance-addon-brain-simpleauth/.../PermissionRequestSupport.java:117` | Permission-Request | `APPROVAL`, immer `CRITICAL`, `effectType=permission-request` |

Mutierende Nicht-UI-Pfade: `MagratheaWorkflowService.java:535` (`dismiss` mit
Actor `_magrathea` beim Run-Stop), `FookUpstreamService.java:187`/`:206`
(`updateContent`), `MagratheaGateChatAnswerService.java:85` (`answer`, siehe §1.6).

**Der Effekt-Pfad:** `InboxEffect` / `InboxEffectRegistry`
(`vance-shared/.../inbox/`), ausgelöst aus `MaximegalonService.answer` →
`runEffect` (`MaximegalonService.java:458`). Einzige Implementierung:
`vance-addon-brain-simpleauth/.../PermissionRequestEffect.java:45`
(`EFFECT_TYPE="permission-request"`, `onApproved:73`). **Das ist der
sicherheitsrelevante Teil** — §3.3.

### 1.4 Was ein Agent heute schon über Inbox-Items bekommt — ungefragt

`InboxAnsweredListener.java:65` verwandelt ein `MaximegalonAnsweredEvent` in eine
`SteerMessage.InboxAnswer` (`:88`), hängt sie an die Pending-Queue des
Ursprungs-Process (`appendPending:95`) und plant einen Turn (`scheduleTurn:101`).

Das ist wichtig für die Motivation der Familie: **ein Agent, der einen Ask gestellt
hat, wird über die Antwort informiert — er braucht kein Polling.** Was ihm fehlt,
ist nicht die Antwort, sondern **die Klärung davor** (Spec §6) und der Blick auf
alles, was er nicht selbst gestellt hat. Ein Tool-Set, das als Polling-Ersatz
verkauft wird, würde am falschen Problem ansetzen.

### 1.5 Agenten-Tools, die heute *indirekt* Items erzeugen

| Tool | Weg | Erzeugt |
|---|---|---|
| `inbox_post` | direkt | jeden Typ |
| `vance_support_request` (`fook/VanceSupportRequestTool.java:46`) | → `fookService.submit:220` → `FookService.writeInboxItem` | Quittung |
| `permission_request_grant` (`.../PermissionRequestGrantTool.java:33`) | → `support.raise:100` | `APPROVAL` + `effectType=permission-request` |
| `permission_request_revoke` (`.../PermissionRequestRevokeTool.java:33`) | → `support.raise:91` | dito |
| `user_project_request` (`trillian/tools/UserProjectRequestTool.java:48`) | → `PermissionRequestPort.requestProjectWriter:101` → `support.raise` | dito |
| Eddie-Action `RELAY_INBOX` (`EddieEngine.java:2017`) | ruft intern `inbox_post`, Ziel immer der Session-User (`:2000`) | |

**Das ist die konkrete Eskalations-Kette**, gegen die §3.3 argumentiert: ein Agent
darf heute schon einen Permission-Request *stellen*. Gäbe es ein Antwort-Tool,
dürfte er ihn auch *genehmigen* — beide Hälften eines Rechte-Erwerbs in derselben
Tool-Familie derselben Turn-Schleife.

Die `permission_grant_*`-Tools (`GrantToolSupport.java:14`) mutieren Grants
direkt und sind ADMIN-gegated; sie berühren die Inbox nicht.

### 1.6 Der eine Präzedenzfall, an dem eine Maschinen-Umgebung einen Ask schließt

`MagratheaGateChatAnswerService.tryAnswer` (`:63`) beantwortet ein Gate-Item aus
**Chat-Text**. Das sieht wie ein Gegenbeispiel zu §3.3 aus und ist in Wahrheit ihre
beste Bestätigung, weil zwei Schranken davor stehen:

1. `VogonEngine.java:486` ruft es **nur** bei `isHumanSender(input.fromUser())`
   (`VogonEngine.java:511-515` — kein `process:`, kein `_`-Präfix, kein `@`),
   mit dem Kommentar *„'…' is not a person, so it cannot answer a gate"*.
2. `MagratheaGateChatAnswerService.mayAnswer` (`:110`) lehnt blanke und
   SYSTEM-Sprecher ausdrücklich ab — Javadoc wörtlich: *„It would otherwise
   resolve to the SYSTEM subject, which passes every check — and a gate that a
   scheduler-authored line can close is not a gate."*

Dort sind es die **Worte eines Menschen**, die die Entscheidung sind; das Modell
parst sie nur. Ein Antwort-Tool machte die Worte des Modells zur Entscheidung.
Und die zweite Schranke ist wörtlich die Regel, die §3.1 für die ganze Familie
aufstellt — sie ist im Haus schon einmal getroffen worden.

### 1.7 Skript-API

**Kein Inbox-Zugriff für Skripte.** `VanceScriptApi.java:42` exportiert `tools`,
`files`, `context`, `log`, `process`, `workflow`, `params`, `documents`, `llm`,
`settings`, `secret`, `guard` — kein `vance.inbox.*`. Ein Skript kommt nur über
`vance.tools.call('inbox_post', …)` heran (`ScriptToolsApi:464`), wie es das
bestehende Manual zeigt. Siehe Q9.

### 1.8 Die Fähigkeits-Landkarte (REST)

`vance/vance-brain/src/main/java/de/mhus/vance/brain/inbox/rest/InboxController.java`

| Zeile | Endpunkt | Gate | Service |
|---|---|---|---|
| 105 | `GET /inbox` | `Resource.Tenant` READ + `resolveTargetUsers` | `listFiltered` + `countMessages` |
| 134 | `GET /inbox/count` | `Resource.Tenant` READ | `countPending` + `countBadge` |
| 159 | `GET /inbox/{id}` | `loadVisible` | `findById` |
| 180 | `GET /inbox/{id}/effect` | `loadVisible` | `effectRegistry.describe` |
| 196 | `GET /inbox/tags` | `Resource.Tenant` READ | `distinctTags` |
| 214 | `POST /inbox/{id}/answer` | `loadDecidable` + `InboxItem` WRITE | `answer` |
| 239 | `POST /inbox/{id}/archive` | `loadDecidable` + `InboxItem` WRITE | `archive` |
| 257 | `POST /inbox/{id}/unarchive` | `loadDecidable` + `InboxItem` WRITE | `unarchive` |
| 270 | `POST /inbox/{id}/dismiss` | `loadDecidable` + `InboxItem` WRITE | `dismiss` |
| 283 | `POST /inbox/{id}/delegate` | `loadDecidable` + `InboxItem` WRITE | `delegate` |
| 310 | `POST /inbox/{id}/messages` | `loadVisible` | `postMessage` |
| 329 | `POST /inbox/{id}/read` | `loadVisible` | `markRead` / `markMessagesRead` |
| 353 | `POST /inbox/{id}/invite` | `loadVisible` + `InboxItem(invitee)` WRITE | `invite` |
| 380 | `POST /inbox/{id}/participants/remove` | `loadDecidable` + `InboxItem` WRITE | `removeParticipant` |
| 396 | `POST /inbox/{id}/follow` | `loadVisible` | `setFollowing` |
| 411 | `POST /inbox/{id}/react` | `loadVisible` | `react` |
| 452 | `POST /share/inbox` | `Resource.Tenant` READ | `create` |

Die zwei Gates:

- `loadVisible` (`:572`) — **erst der Provider** (`authority.check(… InboxItem … READ)`),
  **dann das Dokument** (`inboxAuthz.maySee`). Die Reihenfolge ist die Aussage:
  nur der Provider sperrt Teilnehmer aus, nur das Dokument umgeht den Provider.
- `loadDecidable` (`:598`) — ausschließlich `inboxAuthz.mayDecide`.

**17 Endpunkte. Das ist die Landkarte, nicht die Tool-Liste.** Siehe §5.

### 1.9 Die WS-Oberfläche — und was ihr fehlt

`vance/vance-brain/.../inbox/handlers/`, Frame-Namen aus `MessageType.java:204-228`:

| Handler | Frame | Autorisierung |
|---|---|---|
| `InboxListHandler.java:31` | `inbox-list` | `Resource.Tenant` + READ (`:55`) |
| `InboxItemHandler.java:24` | `inbox-item` | `Resource.InboxItem` + READ (`:56-60`) |
| `InboxAnswerHandler.java:35` | `inbox-answer` | `InboxItem` + WRITE (`:83-87`) |
| `InboxArchiveHandler.java:24` | `inbox-archive` | `InboxItem` + WRITE (`:58-62`) |
| `InboxDismissHandler.java:24` | `inbox-dismiss` | `InboxItem` + WRITE (`:58-62`) |
| `InboxDelegateHandler.java:24` | `inbox-delegate` | `InboxItem` + WRITE (`:59-63`) |

**Zwei Befunde, die für das Tool-Design zählen:**

1. **Für die Thread-Hälfte gibt es keine WS-Handler.** `postMessage`, `read`,
   `invite`, `participants/remove`, `follow`, `react`, `unarchive`, `count`, `tags`
   existieren **nur** über REST. Das deckt sich mit Spec §8 („`foot` hat keine
   Thread-Oberfläche") — heißt aber: **die hier vorgeschlagene Tool-Familie wäre
   der erste Konsument der Thread-Operationen außerhalb der Web-UI.** Sie geht
   nicht über REST, sondern direkt auf `MaximegalonService` (§3.7); ein
   Wire-Contract entsteht dadurch nicht.
2. **Nebenbefund (nicht Teil dieses Auftrags):** `InboxDelegateHandler` prüft
   WRITE nur auf dem *Quell*-Item, während REST-`invite`
   (`InboxController.java:361`) zusätzlich WRITE auf die Inbox des Ziels prüft.
   Wenn `inbox_delegate` je gebaut wird (Q3), muss es den Ziel-Check haben — die
   WS-Variante ist hier nicht das Vorbild.

### 1.10 Der blinde Fleck, den ein Tool erbt

Vier Erzeuger legen Threads **ohne Assignee** ab (`SlartibartfastEngine.java:1225`,
`ConfirmingPhase.java:282`, `PlanModeService.java:333`). `InboxAuthz.mayDecide`
gibt für einen `null`-Assignee immer `false` (`InboxAuthz.java:79`, Javadoc: „An
item with no assignee is never freely accessible"), und jede Listen-Query filtert
auf `assignedToUserId in [...]` (`MaximegalonService.java:369`).

Diese Threads erscheinen also **weder in der persönlichen Inbox eines Menschen noch
in `inbox_list`**. Das ist gewollt so übernommen: ein Tool, das mehr sieht als die
Oberfläche, berichtet dem Nutzer von Dingen, die er nicht finden kann. Der Fleck
ist ein Problem des Erzeugers, nicht des Lesers.

---

## 2. Die Invarianten, an denen ein Tool-Set scheitern kann

| # | Invariante | Quelle | Konsequenz für Tools |
|---|---|---|---|
| I1 | `answered` / `archived` / `read` sind **drei unabhängige Achsen**, keine Status-Werte | Spec §2 | Kein Tool darf zwei davon in einem Aufruf setzen. Kein `inbox_done`. |
| I2 | `read` liegt **pro Message** (`messages[].readBy` + Index `unreadFor`), kein Wasserzeichen | Spec §3, `MaximegalonDocument.java:161-182` | Ein Read-Tool, das „bis hier" meldet, ist nicht ausdrückbar. |
| I3 | Der Badge zählt **nur Ungelesenes** und ist ein **Alarm, kein Bestand** | Spec §4, `MaximegalonService.java:1068` | Ein Agent, der liest und dabei markiert, **löscht den Alarm eines Menschen**. |
| I4 | **Lesen schließt keinen Ask** | Spec §8, `MaximegalonService.java:768` (Javadoc) | `status` bleibt unberührt. Ein Read-Tool ist nie eine Erledigung. |
| I5 | `maySee` ⊋ `mayDecide` — wer antworten darf, führt den `effectType` aus | Spec §5, `InboxAuthz.java:22-27` | **Der Grund, warum kein Antwort-Tool existiert.** Siehe §3.3. |
| I6 | `participants`/`teamId` sind **Objekt-Eigenschaften, keine Permission**; erst Provider, dann Dokument | Spec §5, `InboxController.java:576-588` | Tools müssen dieselbe Reihenfolge fahren, nicht `maySee` allein. |
| I7 | Einladung erzeugt Ungelesenes, Selbstbeitritt nicht | Spec §5, `MaximegalonService.java:824-852` | Ein Tool, das einlädt, erzeugt Aufmerksamkeit bei Dritten. |
| I8 | `MAX_MESSAGES` = 500, Body 16 KB; Listen projizieren `messages` heraus, `messageCount` ist der Ersatz | `MaximegalonService.java:81`, `InboxMessagePostRequest.java:48`, `InboxMapper.java:75-77` | Rückgaben müssen kappen und paginieren. Ein Thread darf keinen Prompt sprengen. |
| I9 | Reactions: keine Entscheidung, kein Unread, keine Sortierung | Spec §7 | Kein Reaction-Tool. Siehe §6. |
| I10 | Kein `projectId` am Thread | Spec §9 | Tools dürfen nicht nach Projekt filtern. Projekt steht ggf. im `documentRef`. |
| I11 | **Ein Thread endet** — kein Messenger | Spec §1 | Ein Tool-Set, das freies Hin-und-Her erlaubt, baut den Messenger, den das Modell verweigert. |

---

## 3. Die tragenden Entscheidungen

*(diese Sektion steht bewusst **vor** der Tool-Liste — jede Zeile der Liste folgt aus ihr)*

### 3.1 Wer ist der Agent, wenn er „die Inbox" liest?

**Antwort: der Besitzer des Prozesses — `ctx.userId()` — und niemand sonst.**

Ein Agent hat keine eigene Inbox. Was er sieht, ist das, was sein Mensch sehen
darf; das gesamte Gate-Werk (`Resource.InboxItem` + R5 + `InboxAuthz`) beantwortet
genau diese Frage schon und muss nicht ergänzt werden.

**Die Falle dabei ist bereits im Baum:** `SecurityContextFactory.forToolSubject`
(`SecurityContextFactory.java:74-80`) gibt bei leerem `userId`
**`SecurityContext.SYSTEM`** zurück. Für `inbox_post` ist das vertretbar (ein
headless Worker darf ausliefern). Für ein **Lese**-Tool ist es ein Datenleck:
SYSTEM passiert R1 (SYSTEM-Allow) und würde jeden Thread des Mandanten
zurückgeben.

> **Harte Regel für die ganze Familie:** kein Fallback auf SYSTEM. Ist
> `ctx.userId()` leer oder blank, bricht der Aufruf mit einer benannten Meldung ab
> (§5.7). Ein headless Prozess hat keine Inbox — das ist kein Fehlerfall, den ein
> Modell umgehen soll, sondern eine Aussage.

**Diese Regel ist im Haus schon einmal getroffen worden**, an genau dieser Stelle
und mit genau dieser Begründung: `MagratheaGateChatAnswerService.mayAnswer`
(`:110`) lehnt blanke und SYSTEM-Sprecher ab, weil sie sonst *„resolve to the
SYSTEM subject, which passes every check — and a gate that a scheduler-authored
line can close is not a gate."* Die Familie übernimmt die Formulierung, nicht nur
das Verhalten.

**Ein Service-Account ist davon nicht betroffen.** `_daemon-prod-01` oder
`_trillian-void-XXXX` haben einen `userId`, also eine eigene Inbox, und dürfen sie
lesen. Die Unterscheidung „Mensch oder nicht" (`VogonEngine.isHumanSender`,
`:511-515`) braucht diese Familie **nicht** — und zwar genau deshalb, weil sie
keine Entscheidung enthält. Sobald ein Antwort-Tool dazukäme, bräuchte sie den
Prädikat-Check, und das ist ein weiteres Argument gegen es.

**Verifiziert — die Familie ist implementierbar.** Der `userId` im
`ToolInvocationContext` kommt aus
`ThinkEngineService.java:182` → `SessionService.actingUserId`
(`SessionService.java:161-167`) → `DefaultThinkEngineContext.java:109`. Die Kette
liefert:

| Prozess-Art | `ctx.userId()` | Folge für die Familie |
|---|---|---|
| Session eines Menschen (Chat, Eddie, gespawnter Worker darin) | die Login-Kennung | liest die Inbox dieses Menschen |
| Session eines Service-Accounts (`_daemon-…`, `_trillian-void-…`) | die Account-Kennung | liest die Inbox dieses Accounts — korrekt |
| System-Session (`isSystem()` **und** Owner `SYSTEM_OWNER`) | **`null`** | Abbruch mit Meldung (§5.7) |

Der letzte Fall ist eine **bewusste Abweichung vom Framework-Default**: der
Javadoc von `actingUserId` (`SessionService.java:155-157`) sagt ausdrücklich
*„permission-aware call sites turn it into `SecurityContext.SYSTEM`"*. Für einen
**Schreib**-Pfad wie `inbox_post` ist das richtig (ein Scheduler darf ausliefern).
Für das **Lesen** einer persönlichen Inbox gibt es in diesem Fall keine Person —
und damit nichts zu lesen, nicht „alles zu lesen".

### 3.2 Markiert ein Agent-Read als gelesen?

**Nein. Lesen über ein Tool schreibt niemals Lese-Zustand.**

Begründung in beide Richtungen:

*Dafür (verworfen):* `readBy`/`unreadFor` sind die einzige Erledigungs-Mechanik für
Outputs (Spec §4: „Outputs erledigen sich durch Lesen"). Wenn ein Agent 40 Outputs
zusammenfasst, hat der Mensch den Inhalt konsumiert und der Badge müsste sinken.

*Dagegen (entschieden):*

1. `readBy` ist eine Menge von **Personen**. Die einzige Id, die der Agent hätte,
   ist die seines Besitzers. Den Besitzer eintragen, weil eine *Maschine*
   hingesehen hat, ist eine **Lüge in den Daten** — und zwar die eine Lüge, die
   I3 direkt trifft: sie löscht einen Alarm.
2. Spec §8: *„Wann gelesen wird, entscheidet der Client"* — gemeint ist die Fläche,
   auf die ein Mensch schaut. Ein Agent ist diese Fläche nicht.
3. Die Asymmetrie der Kosten ist eindeutig: nicht-markieren kostet einen zweiten
   Blick, markieren kostet im schlechten Fall eine verpasste Entscheidung.
   Man irrt in Richtung des Menschen.

**Daraus folgt aber nicht, dass Markieren verboten ist** — nur, dass es eine
**eigene, benannte Handlung** ist und nie ein Nebeneffekt des Lesens. Deshalb
existiert `inbox_mark_read` (§5.4) als getrenntes Tool mit zwei Auflagen: nur
explizit genannte Ids (**kein** Filter, **kein** „alle") und eine Beschreibung, die
das Aufräumen nach eigenem Lesen ausdrücklich verbietet. Die Blast-Radius bleibt so
im Transkript nachlesbar.

### 3.3 Dürfen Agenten antworten oder entscheiden?

**Nein. Es gibt kein Antwort-Tool, kein Dismiss-Tool und kein Delegate-Tool.**
Nicht deferred, nicht gegated — **abwesend**.

Die Begründung ist die Sicherheitsnaht I5, wörtlich aus `InboxAuthz.java:22-27`:
wer antworten darf, *führt den `effectType` aus, der Berechtigungen erteilt*
(`MaximegalonService.answer` → `runEffect` → `InboxEffectRegistry.dispatch`,
`MaximegalonService.java:458`).

Ein Antwort-Tool würde damit folgende Kette eröffnen — und **jedes Glied davon
existiert heute**, es fehlt nur das letzte:

1. Ein Agent ruft `permission_request_grant`
   (`.../PermissionRequestGrantTool.java:33`) oder `user_project_request`
   (`trillian/tools/UserProjectRequestTool.java:48`).
2. Beide gehen über `PermissionRequestSupport.raise:88` und erzeugen ein
   `APPROVAL` mit `effectType="permission-request"`
   (`PermissionRequestSupport.java:117`).
3. Eine Antwort darauf führt `PermissionRequestEffect.onApproved:73` aus — das
   Recht ist erteilt.
4. **Heute:** nur ein Mensch kann Schritt 3 auslösen. **Mit Antwort-Tool:**
   derselbe Agent, der den Request gestellt hat.

Rechnet man Prompt-Injection über ein gelesenes Dokument dazu, ist der Angreifer
nicht einmal der Agent. Das ist keine hypothetische Kette; sie besteht aus lauter
Schritten, die das System heute schon kann, und der einzige fehlende ist der, den
dieses Dokument nicht baut.

Zweite, unabhängige Begründung: **ein Ask existiert, weil eine menschliche
Entscheidung gewollt war.** Ein Magrathea-Gate, das „Deployment freigeben?" fragt,
beantwortet vom Agenten, der deployen will, ist die Verneinung seines eigenen
Zwecks. Wenn ein Agent entscheiden dürfte, hätte der aufrufende Prozess gleich
selbst entscheiden können — dann braucht es das Ask nicht.

Dieselbe Begründung erledigt `dismiss` (setzt `resolvedBy=USER` + `resolvedAt`,
`MaximegalonService.java:661` — ein Agent würde ein menschliches Urteil
schreiben) und, schwächer aber ausreichend, `delegate` (verschiebt eine
Entscheidung auf einen anderen Menschen und liefert ihm zu; `mayDecide`-gegated;
selten gebraucht; billig nachzurüsten, teuer zurückzunehmen → nicht in v1).

**Der scheinbare Gegenbeweis ist der beste Beleg.** Magrathea-Gates *werden* aus
Chat-Text beantwortet (`MagratheaGateChatAnswerService.tryAnswer:63`) — aber nur,
wenn der Sprecher ein Mensch ist (`VogonEngine.java:486` + `isHumanSender:511`) und
nicht SYSTEM (`mayAnswer:110`). Dort ist der Chat nur der **Transportweg** einer
menschlichen Entscheidung; das Modell parst, es entscheidet nicht. Ein Tool machte
die Ausgabe des Modells zur Entscheidung. Der Unterschied ist die ganze Sache.

**Regel, die man einem Modell sagen kann:** *ein Ask ist die Stelle, an der die
Maschine aufhört.*

### 3.4 Dürfen Agenten archivieren?

**Ja — außer bei einem offenen Ask.**

*Dafür:* Archivieren ist die Aufräum-Handlung, die man delegieren will („räum die
erledigten Sachen weg"), und sie ist **umkehrbar** (`unarchive` existiert, und
Spec §2 hält fest, dass Archivieren den Lese-Zustand nicht anfasst — ein
`unarchive` bringt die ungelesenen Beiträge zurück).

*Dagegen:* Archivieren zählt laut Spec §5 als **entscheiden**, nicht als sehen —
`status` ist eine Eigenschaft des geteilten Threads. Und der gefährliche Fall ist
scharf benennbar: ein Thread mit `status == PENDING && requiresAction == true` ist
ein Ask, auf den möglicherweise ein Prozess blockiert wartet, und die
Badge-Query schließt `ARCHIVED` aus (`MaximegalonService.java:1071`) — der Alarm
verschwindet, während gewartet wird.

**Also: Guard im Tool.** `inbox_archive` lehnt offene Asks ab, mit einer Meldung,
die den Grund nennt. Was übrig bleibt, ist genau die Klasse, die Spec §4 als
„erledigt sich durch Lesen" beschreibt — Outputs und schon aufgelöste Threads.
Die Regel ist damit aus der Spec abgeleitet, nicht erfunden.

*Kein `unarchive`-Tool:* Zurückholen ist eine menschliche Korrektur an einer
menschlichen Ansicht; ein Agent, der etwas zurückholt, das ein Mensch weggeräumt
hat, ist ein Ärgernis ohne Anwendungsfall.

### 3.5 Dürfen Agenten beitragen?

**Ja — das ist der eigentliche Zweck der Familie.**

Spec §6: *„Die Messages sind die Klärung auf dem Weg dorthin, nie selbst
Entscheidungen."* Ein Beitrag ist damit die einzige Thread-Mutation, die ein Agent
tun kann, ohne eine der drei Achsen zu verstellen. Spec §4 nennt sie sogar
ausdrücklich als Ersatz für die Dauerschleife: *„Erinnern wird ein Beitrag statt
einer Dauerschleife."*

Konkrete, heute unmögliche Fälle: „hier sind die Zahlen, die du für die
Entscheidung wolltest"; „das Deploy-Fenster ist zu, die Frage ist gegenstandslos";
„ich habe drei Alternativen geprüft, B fällt weg".

Gate: `maySee` — genau wie der REST-Endpunkt (`InboxController.java:310`), und mit
derselben Reihenfolge (erst Provider, dann Dokument).

**Ein offenes Problem bleibt: die Autorschaft.** `postMessage` nimmt einen
`authorUserId` (`MaximegalonService.java:690`), und der einzige, den der Agent hat,
ist der seines Besitzers. Ein Mensch, der den Thread liest, kann Beitrag von
Maschine nicht unterscheiden. Vorschlag in §9 (Q1): ein nullable Feld an
`MaximegalonMessage` (`authorProcessId` oder `byAgent`), durchgereicht vom Mapper,
in der UI als Marker. Bis dahin trägt das Manual die Auflage, dass ein
Agenten-Beitrag sich in der ersten Zeile ausweist — das ist eine Konvention und
kein Mechanismus, und das Dokument sagt das so.

### 3.6 Der Name der Familie

**`inbox_*`.** Begründet gegen die zwei Alternativen:

- **`maximegalon_*`** — der Codename trägt System, Package, Collection und Klassen
  (Spec §Präambel), aber er ist **intern**. Ein Modell hat das Wort nie gehört, es
  trägt null Signal, und es widerspricht der Hausregel, dass Nutzer-Sichtbares
  beschreibend heißt (`inbox.html`, `/inbox`, `inbox-*`-Frames, `inbox_post`).
- **`thread_*`** — zwei Schäden. Erstens kollidiert es mit dem stärksten Prior des
  Modells („conversation thread"), also genau mit dem Messenger-Missverständnis, das
  I11 verbietet. Zweitens — und das ist der harte Grund — bestimmt das erste
  `_`-Segment die **`ToolFamily`** und damit die Demotions-Einheit des
  Tool-Budgets (`server-tools.md` §14.2). `thread_*` neben `inbox_post` wären
  **zwei** Familien, die unabhängig demotieren; §14.2 nennt „ein halb sichtbares
  Pack" ausdrücklich den schlechtesten Zustand.

`inbox_*` hält alles in **einer** Familie, passt auf die REST-Pfade und auf das
Wort, das der Nutzer benutzt.

**Trägt sie `thread`/`message` im Namen?** Ja, wo es Verwechslung verhindert:
`inbox_thread_get` vs. `inbox_list` (Einzelstück vs. Liste), `inbox_message_add`
vs. `inbox_post` (an ein bestehendes Anliegen anhängen vs. ein neues abliefern).
Das Wort `read` erscheint **nur** im Markier-Tool (`inbox_mark_read`), nie im
Lese-Tool — sonst wären „lesen" und „als gelesen markieren" für ein Modell
dasselbe Verb.

### 3.7 Datenhoheit

Alle Tools rufen **ausschließlich** `MaximegalonService` und für die
Sichtbarkeits-Frage `InboxAuthz` + `PermissionService`. Kein `MongoTemplate`, keine
`MaximegalonRepository`, kein `InboxMapper` (der ist auf die Wire-DTO gemünzt und
liefert `messages` und `payload` unbeschnitten — für den Prompt untauglich, siehe
§4).

Das ist heute kein Wunsch, sondern erzwungen: `MaximegalonRepository` ist
**package-private** (`MaximegalonRepository.java:12`). Ein Tool in
`de.mhus.vance.brain.tools.inbox` kommt gar nicht daran. Der Service ist die
einzige Tür, und alle 15 Erzeuger aus §1.3 gehen durch sie.

`InboxAuthz` liegt in `vance-brain` (`InboxAuthz.java:52`), die Tools liegen in
`vance-brain/.../tools/inbox/` — kein Modul-Bruch.

---

## 4. Formung der Rückgaben — ein Ort, nicht sechs

Ein Thread kann 500 Beiträge à 16 KB tragen (I8) und einen `payload`, der bei
`STRUCTURE_EDIT` ein ganzes vorgeschlagenes Dokument enthält
(`inbox-post.md:75`). Ein ungeschütztes `inbox_thread_get` sprengt jeden Prompt.

Nach dem Muster von `SearchHitRows.shape`
(`vance-brain/src/main/java/de/mhus/vance/brain/zarniwoop/tools/SearchHitRows.java`)
entsteht **ein** Helper — Arbeitsname `InboxRows` in
`vance-brain/.../tools/inbox/` — der als einziger die LLM-Form baut. Begründung
wörtlich aus der Zarniwoop-Lehre: es formten drei Tools ihre Zeile selbst und nur
eines härtete den Fremdtext.

Regeln des Helpers:

| Regel | Wert | Grund |
|---|---|---|
| Fremdtext härten | Whitespace-Kollaps via `de.mhus.vance.brain.prompt.UntrustedContent` auf **alle** Textfelder | Titel, Body und Beiträge sind von anderen Nutzern geschrieben. |
| Titel | 160 Zeichen, Schnitt am Wort, `…` | Listen-Zeile. |
| Thread-Body | 4000 Zeichen | Der Body *ist* die Fragestellung — kürzer macht ihn unbrauchbar. |
| Beitrag-Body | 1000 Zeichen | wie die Zarniwoop-`body`-Kappung; Hinweis, den Thread einzeln zu holen. |
| `payload` | Schlüssel immer, Werte nur unter 400 Zeichen; darüber `"…(1.2 kB)"` | Ein `STRUCTURE_EDIT`-`proposed` ist ein Dokument, kein Prompt-Inhalt. |
| Kanonische Felder **zuletzt** setzen | — | Sonst überschreibt ein Payload-Schlüssel `title` den kollabierten Titel mit Rohtext (exakt der Zarniwoop-Fund). |
| `omitted` / `truncated` immer melden | Zahl, nie stillschweigend | Ein stillschweigend gekürztes Ergebnis liest sich für das Modell wie „das ist alles". |

---

## 5. Die Tool-Liste

**Fünf neue Tools.** Die Landkarte in §1.4 hat 16 Endpunkte; die Auswahl ist eine
Auswahl, keine Spiegelung. Kriterium: ein Tool existiert, wenn es (a) einen Fall
bedient, den ein Agent heute nicht lösen kann, und (b) keine der Achsen aus I1
verstellt, die einem Menschen gehören.

Alle fünf: `deferred() = true`, `primary() = false`, Familie `inbox`
(`ToolFamily` = erstes `_`-Segment). Begründung §7.

| Tool | Kern | Gate | Achsen berührt |
|---|---|---|---|
| `inbox_list` | Welche Anliegen liegen bei mir? | `Tenant` READ + Ziel-User = Besitzer | keine |
| `inbox_thread_get` | Ein Anliegen samt Klärung lesen | Provider → Dokument (`maySee`) | keine |
| `inbox_message_add` | Zur Klärung beitragen | Provider → Dokument (`maySee`) | keine |
| `inbox_mark_read` | Genannte Threads als gelesen melden | Provider → Dokument (`maySee`) | `read` |
| `inbox_archive` | Erledigtes wegräumen | `mayDecide` + `InboxItem` WRITE | `archived` |

### 5.1 `inbox_list`

**Zweck (ein Satz):** Lists the inbox threads assigned to you — one line each,
newest first, with the badge numbers.

**Warum es existiert:** Ohne dieses Tool kann ein Agent die Frage „was liegt an?"
nicht beantworten und wird sie, wie §8.2 zeigt, mit einer Verneinung beantworten.
Es ist außerdem der einzige Weg, an eine `threadId` zu kommen — jedes andere Tool
in der Familie braucht eine.

**Parameter:**

| Name | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `status` | enum `PENDING`\|`ANSWERED`\|`DISMISSED`\|`ARCHIVED` | nein | Default: alle außer `ARCHIVED`. |
| `onlyUnread` | boolean | nein | Default `false`. `true` = nur was für den Besitzer ungelesen ist. |
| `onlyAsks` | boolean | nein | Default `false`. `true` = nur `requiresAction`. |
| `tag` | string | nein | Ein Tag. |
| `limit` | integer | nein | Default 20, Max 50. |

**Bewusst *kein* Parameter:** `assignedTo`. Die REST-Grammatik kennt
`team:<name>` (`InboxController.java:529`), aber die Team-Sicht ist Zuschauen,
kostet Token und öffnet die Frage „wessen Inbox liest der Agent gerade" für jedes
Modell neu. v1: der Besitzer, immer. (Offen: Q6.) Ebenso **kein** `projectId` — I10.

**Rückgabe:**

```
{
  counts: { unread, unreadRequiresAction, pending },
  threads: [ { threadId, type, status, criticality, requiresAction,
               unread, title, tags, messageCount, createdAt,
               assignedToUserId } ],
  returned: 12, truncated: false
}
```

`counts` kommt aus `countBadge` + `countPending` und ist der Grund, warum es
**kein** eigenes Count-Tool gibt: ein Aufruf beantwortet „wie viele" und „welche".
Kein `body`, kein `payload` — dafür ist `inbox_thread_get` da. `messageCount` kommt
aus `countMessages`, weil `listFiltered` die Beiträge herausprojiziert (I8).

**Autorisierung:** `Resource.Tenant(tenant)` + `READ` (wie
`InboxController.java:112`), Ziel-User hart `ctx.userId()`.

**`deferred()`:** ja — siehe §7.

**Fehlerfälle:**

| Situation | Text, den das Modell sieht |
|---|---|
| kein `userId` im Kontext | `inbox tools act as the process owner, and this process has no user bound — there is no inbox to read.` |
| `limit` > 50 | still auf 50 geklemmt, `truncated: true` (kein Fehler — eine Ablehnung würde einen Turn kosten für nichts) |

---

### 5.2 `inbox_thread_get`

**Zweck:** Reads one inbox thread — its question, its state, and the
clarification posted on it.

**Warum es existiert:** Der Verlauf ist der Teil des Modells, für den §6 der Spec
gebaut wurde, und er ist für Agenten heute vollständig unsichtbar. Ohne ihn kann
ein Agent nicht wissen, was schon gesagt wurde, und beiträgt Redundanz.

**Parameter:**

| Name | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `threadId` | string | **ja** | Aus `inbox_list`. |
| `messageOffset` | integer | nein | Default 0. |
| `messageLimit` | integer | nein | Default 20, Max 50. |

**Rückgabe:**

```
{
  threadId, type, status, criticality, requiresAction,
  title, body,                      // body gekappt (§4)
  payload,                          // Werte gekappt (§4)
  hasEffect: true|false,            // aus effectType != null — NICHT effectType selbst
  answer: { outcome, value, reason, answeredBy } | null,
  assignedToUserId, originatorUserId, participants, teamId,
  messageCount, messageOffset, messages: [
    { messageId, authorUserId, createdAt, parentId, body }
  ],
  omittedMessages: 480
}
```

Drei Feinheiten:

- **`hasEffect` statt `effectType`.** `InboxMapper` reicht `effectType` an die
  Web-UI durch (`InboxMapper.java:51`), aber `effectRef` bewusst nicht
  (`InboxMapper.java:48-50`). Für ein Modell ist der Typname eines
  Server-Effekts eine Einladung, ihn auszulösen — es gibt kein Tool dafür (§3.3),
  also ist die Information nutzlos und die Versuchung überflüssig. `true` genügt,
  um zu sagen: hier hängt mehr dran als eine Antwort. (Nebenbei robuster: es gibt
  mindestens einen `effectType` ohne zugehöriges Bean —
  `"kit.provisioning.divergence"` aus `KitProvisioningCheck.java:53`. Ein Name, der
  nirgends auflöst, im Prompt wäre reine Verwirrung.)
- **`unreadFor` wird nicht ausgeliefert.** Es ist ein Server-Index (Spec §3), und
  wer im Thread ungelesen ist, ist keine Information, mit der ein Agent etwas
  Richtiges tun kann.
- **Beiträge chronologisch**, nie nach Reaktions-Zahl (Spec §6). `reactions`
  werden **gar nicht** ausgeliefert — I9: sie entscheiden nichts, erzeugen kein
  Ungelesenes und sortieren nichts; im Prompt sind sie reine Kosten.

**Autorisierung:** exakt die Reihenfolge aus `loadVisible`
(`InboxController.java:576-588`) — erst `PermissionService.enforce`/`check` mit
`Resource.InboxItem(tenant, threadId, assignee)` + `READ`, dann
`InboxAuthz.maySee`. **Nicht** `maySee` allein (I6: das umgeht den Provider).

**`deferred()`:** ja.

**Fehlerfälle:**

| Situation | Text |
|---|---|
| nicht sichtbar **oder** nicht vorhanden | `no inbox thread '<id>' is visible to you.` — **dieselbe** Meldung für beide Fälle, wie REST beides mit 404 beantwortet (`InboxController.java:608-612`); eine unterscheidende Meldung bestätigte die Existenz. |
| `messageOffset` > `messageCount` | leere `messages`, `omittedMessages` korrekt — kein Fehler. |

---

### 5.3 `inbox_message_add`

**Zweck:** Adds one contribution to an inbox thread's clarification. **This does
not answer the thread's question.**

**Warum es existiert:** §3.5. Es ist die einzige Mutation, die einem Agenten
gehört, und die Spec nennt sie ausdrücklich als das Mittel, ein Anliegen wieder in
die Aufmerksamkeit zu holen.

**Parameter:**

| Name | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `threadId` | string | **ja** | |
| `body` | string | **ja** | Markdown, max 16 384 Zeichen (`InboxMessagePostRequest.MAX_BODY_CHARS`). |
| `parentId` | string | nein | Ein Beitrag der Wurzelebene, auf den geantwortet wird. Tiefe ist auf eins begrenzt. |

**Rückgabe:** `{ threadId, messageId, messageCount }` — knapp mit Absicht. Den
Thread danach zurückzugeben würde bei jedem Beitrag den halben Verlauf erneut in
den Prompt legen.

**Autorisierung:** `loadVisible`-Reihenfolge (wie 5.2). Autor ist hart
`ctx.userId()` — nie ein Parameter (`InboxMessagePostRequest`-Javadoc:
„Accepting one would let a client post under someone else's name").

**`deferred()`:** ja.

**Fehlerfälle:**

| Situation | Text |
|---|---|
| Thread voll | `this thread holds 500 contributions, its limit. A matter that needs more is a new matter — open a new thread with inbox_post.` (aus `MESSAGE_LIMIT_REACHED`) |
| `parentId` ist selbst eine Antwort | `'<id>' is already a reply; replies go one level deep. Post at the root level instead (omit parentId).` (aus `INVALID_PARENT`) |
| `parentId` unbekannt | `no contribution '<id>' in this thread.` |
| Body zu lang | `body is longer than 16384 characters — shorten it or write the long form into a document and reference it.` |
| nicht sichtbar | wie 5.2 |

---

### 5.4 `inbox_mark_read`

**Zweck:** Marks the named threads as read for their owner — this clears their
unread badge.

**Warum es existiert:** Weil Spec §4 das Lesen zur Erledigungs-Mechanik für
Outputs macht und „räum die gelesenen Sachen weg" damit eine legitime Delegation
ist. Und weil es die **Alternative** zu implizitem Markieren beim Lesen ist
(§3.2) — getrennt und benannt statt still und nebenbei.

**Parameter:**

| Name | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `threadIds` | array\<string\> | **ja** | 1–25 Ids. |

**Bewusst *kein* Parameter:** irgendein Filter, `all`, `status`, `olderThan`. Die
Blast-Radius muss enumerierbar sein: das Modell muss jede Id genannt haben, also
vorher gelistet haben, also steht im Transkript, welcher Alarm gelöscht wurde.
Ein `markAll` wäre ein Knopf, mit dem ein Agent eine Aufmerksamkeits-Anlage
abschalten kann.

**Bewusst *kein* Parameter:** `messageIds`. `markMessagesRead` existiert für den
Deep-Link-Fall eines Menschen (Spec §3); ein Agent hat keinen Deep-Link und
teilweises Markieren wäre für ihn nur eine zusätzliche Art, es falsch zu machen.

**Rückgabe:** `{ marked: [ids], skipped: [{threadId, reason}] }`

**Autorisierung:** `loadVisible`-Reihenfolge pro Id. Markiert wird für
`ctx.userId()`, nie für andere.

**`deferred()`:** ja.

**Fehlerfälle:**

| Situation | Text |
|---|---|
| mehr als 25 Ids | `at most 25 threads per call — name them in batches.` |
| eine Id nicht sichtbar | landet in `skipped`, bricht den Rest nicht ab |

**Beschreibungs-Auflage** (die Formulierung ist Teil des Designs): *„Only call
this when the user asked you to mark or clear something. Never call it to tidy up
after your own reading — the badge is their alarm, not your bookkeeping. Marking
read never answers an ask."*

---

### 5.5 `inbox_archive`

**Zweck:** Archives a settled inbox thread — off the desk, still in the record.

**Warum es existiert:** §3.4. Es ist die zweite Hälfte des Aufräumens und die
einzige `mayDecide`-Handlung in der Familie, weil sie umkehrbar ist und weil der
gefährliche Fall scharf benennbar ist.

**Parameter:**

| Name | Typ | Pflicht |
|---|---|---|
| `threadId` | string | **ja** |

Ein Thread pro Aufruf, kein Array — anders als 5.4, weil Archivieren `status`
verändert und ein Batch die Prüfung pro Stück verwischt.

**Rückgabe:** `{ threadId, status: "ARCHIVED" }`

**Autorisierung:** `InboxAuthz.mayDecide` **und** `Resource.InboxItem` + `WRITE`
(wie `InboxController.java:245-246`).

**Guard:** `status == PENDING && requiresAction == true` → Ablehnung.

**`deferred()`:** ja.

**Fehlerfälle:**

| Situation | Text |
|---|---|
| offener Ask | `'<id>' is an open request waiting on a person, and archiving it would hide a decision something may be blocked on. Leave it, or add a contribution explaining why it is moot.` |
| nur `maySee`, nicht `mayDecide` | `you may read '<id>' but not settle it — archiving belongs to whoever it is assigned to.` (hier **darf** unterschieden werden: die Existenz ist über 5.2 schon bekannt) |
| schon archiviert | `{ threadId, status: "ARCHIVED", alreadyArchived: true }` — kein Fehler (der Service ist idempotent, `MaximegalonService.java:513`) |

---

### 5.6 Nachtrag zu `inbox_post` (bestehend)

Zwei Empfehlungen, damit die Familie einheitlich ist (siehe Q7):

1. `deferred() = true` + `searchHint()` setzen. Heute ist `primary()=false` und
   `deferred()=false` (`InboxPostTool.java:110`, `Tool.java:137`) — eine
   Kombination, die keine Discovery-Zeile erzeugt: `deferred=false` heißt laut
   `Tool.java:138-139` „ships in every turn's tool list as primary", `primary=false`
   heißt „only discoverable via `tool_list`". Welche der beiden Aussagen
   `ContextToolsApi.classify` gewinnen lässt, ist zu prüfen (Q7) — in jedem Fall
   ist das Tool ohne `searchHint` im Discovery-Block namenlos.
2. Der Javadoc-Caveat „`targetUserId` is taken at face value — no permission check"
   (`InboxPostTool.java:33-35`) ist **veraltet**: der Check steht seit
   `InboxPostTool.java:135-138` im Code. Beim nächsten Anfassen mitkorrigieren,
   sonst liest ihn der nächste Leser als Lücke.

### 5.7 Was alle fünf teilen

- **Kein SYSTEM-Fallback.** `ctx.userId()` blank → Abbruch mit der Meldung aus
  5.1. (§3.1)
- **Kein `MongoTemplate`, kein Repository, kein `InboxMapper`.** (§3.7)
- **`contributesPrak()`** — `inbox_list` und `inbox_thread_get` sind Listings bzw.
  Lookups, aber `inbox_thread_get` liefert substanziellen Fremdtext, aus dem der
  Assistant durchaus etwas synthetisiert. Vorschlag: `false` für `inbox_list` und
  `inbox_mark_read`, `true` für die anderen drei (Kriterium aus
  `Tool.java:141-172`).
- **`labels()`** — `read-only` für `inbox_list` und `inbox_thread_get` (das macht
  sie über `Tool.safety()` automatisch zu `SAFE_PROBE`, `Tool.java:267`),
  `write` für `inbox_message_add` und `inbox_mark_read`, `executive` für
  `inbox_archive` (Statuswechsel an einem geteilten Objekt) — konsistent mit
  `inbox_post`, das `executive` trägt.
- **`troubleshootingHint()`** — eine Zeile, gemeinsam: `"Thread ids come from
  inbox_list. Nothing here answers an ask — that is a person's decision."`

---

## 6. Was bewusst KEIN Tool wird

| Nicht gebaut | Endpunkt-Pendant | Grund |
|---|---|---|
| **`inbox_answer`** | `POST /answer` | Der wichtigste Eintrag der Liste. Antworten führt `effectType` aus, der Berechtigungen erteilt (I5) — ein prompt-injizierbarer Agent hätte damit einen Rechte-Eskalationspfad. Und ein Ask existiert, *weil* ein Mensch entscheiden sollte. §3.3. |
| **`inbox_dismiss`** | `POST /dismiss` | Setzt `resolvedBy=USER` + `resolvedAt` (`MaximegalonService.java:661`). Ein Agent würde ein menschliches Urteil in die Akte schreiben. Und `DISMISS` heißt laut Spec §4 „gesehen und ausdrücklich verworfen" — beides kann ein Agent nicht. |
| **`inbox_delegate`** | `POST /delegate` | Verschiebt eine Entscheidung auf einen anderen Menschen **und** liefert ihm zu (`addToSet unreadFor`, `MaximegalonService.java:629`). Selten gebraucht, billig nachzurüsten, teuer zurückzunehmen. (Q3) |
| **`inbox_unarchive`** | `POST /unarchive` | Ein Agent, der zurückholt, was ein Mensch weggeräumt hat, ist ein Ärgernis ohne Anwendungsfall. |
| **`inbox_invite`** | `POST /invite` | Erzeugt Aufmerksamkeit bei einem Dritten (I7). Die Frage „wer ist im Raum" gehört laut Spec §5 zum Führen des Anliegens, nicht zum Beitragen — die Spec setzt `participants/remove` genau deshalb auf `mayDecide`. (Q4) |
| **`inbox_participant_remove`** | `POST /participants/remove` | Entzieht einem Menschen Sicht. Nie. |
| **`inbox_follow`** | `POST /follow` | Abonniert den *Besitzer* auf einen Thread. Harmlos und ohne Anwendungsfall — ein Tool-Slot für nichts. |
| **`inbox_react`** | `POST /react` | I9: keine Entscheidung, kein Unread, keine Sortierung. Eine Reaction ist das billige Signal eines Menschen; das eines Automaten kostet nichts und bedeutet nichts. Sie stünde außerdem als 👍 neben menschlichen. |
| **`inbox_effect_describe`** | `GET /effect` | Beschreibt, was eine Antwort ausführen würde. Es gibt kein Antwort-Tool — die Information hat keinen Leser und wäre nur eine Einladung. |
| **`inbox_tags`** | `GET /tags` | Ein Sidebar-Füller. `inbox_list` gibt `tags` pro Zeile zurück; das genügt, um zu wissen, was es gibt. |
| **`inbox_count`** | `GET /count` | In `inbox_list.counts` gefaltet. Ein eigener Slot für drei Zahlen, die die Liste ohnehin mitbringt, ist Budget-Verschwendung (§7). |
| **`inbox_thread_update`** | — (`updateContent`) | Existiert für System-Komponenten, die ein fortschreitendes Ereignis in einem Item nachziehen (Fook-Upstream, `MaximegalonService.java:577`). Ein Agent, der Titel und Body eines Threads überschreibt, verändert die Fragestellung, auf die andere schon geantwortet haben. |
| **`inbox_mark_read(all)`** | — | §5.4: die Blast-Radius muss enumerierbar bleiben. |

**Muster hinter der Liste:** Alles, was eine der drei Achsen aus I1 für einen
Menschen verstellt, ist draußen — mit der einen begründeten Ausnahme
`inbox_archive` (umkehrbar, mit Guard). Was übrig bleibt, sind zwei Lese-Tools,
ein Beitrag und zwei Aufräum-Handlungen.

---

## 7. Budget-Rechnung

`server-tools.md` §14: Ein OpenAI-Wire-Endpoint lehnt ein `tools`-Array über
`maxTools` (bundled 128) mit HTTP 400 ab, bevor Tokens fließen. Der Baum hat
~340 statisch registrierte Tools.

**Kosten der Familie:** 5 neue Namen. Die `ToolFamily` ist `inbox` (erstes
`_`-Segment, §14.2), die Familie ist damit **eine** Demotions-Einheit von dann
6 Tools (mit `inbox_post`).

**Alle fünf `deferred() = true`.** Begründung pro Tool, nicht pauschal:

| Tool | deferred? | Begründung |
|---|---|---|
| `inbox_list` | ja | Der Einstieg — aber die Inbox ist in der klaren Mehrheit der Turns kein Thema. §14.3: der Preis einer Demotion ist **ein Roundtrip, keine Fähigkeit**. Ein „was liegt an?"-Turn zahlt einen Roundtrip; ein Coding-Turn zahlt sonst jedes Mal ein Schema. |
| `inbox_thread_get` | ja | Kommt nie ohne vorheriges `inbox_list` — wenn das aktiviert ist, ist der Weg schon offen. |
| `inbox_message_add` | ja | Folgt immer auf ein Lesen. |
| `inbox_mark_read` | ja | Nur auf ausdrückliche Anweisung (§5.4) — ein Tool, das nie unaufgefordert gerufen werden soll, gehört nicht ins Standard-Manifest. |
| `inbox_archive` | ja | dito. |

Nichts in der Familie ist `MANDATORY` (§13.1 — der Floor ist
`{tool_list, tool_description}`), und keines braucht `allowedToolsKeep`.
**Aktivierungspfad:** Discovery-Block (`name — searchHint`) → direkter Aufruf, die
Engine aktiviert beim ersten Gebrauch (§14.3). Damit sind `searchHint()`-Texte
Pflicht, nicht Zierde:

| Tool | `searchHint()` (5–15 Wörter) |
|---|---|
| `inbox_list` | `what is waiting in the user's inbox — decisions, approvals, results` |
| `inbox_thread_get` | `read one inbox thread with its discussion and current state` |
| `inbox_message_add` | `contribute to an inbox thread without answering its question` |
| `inbox_mark_read` | `clear the unread badge on named inbox threads` |
| `inbox_archive` | `move a settled inbox thread off the desk` |

**Recipe-Sicht:** Recipes, deren Rolle die Inbox trägt (Eddie, Arthur-Chat), können
`inbox_list` per `allowedToolsAdd` promoten. Das ist eine Recipe-Entscheidung, keine
Tool-Entscheidung, und dieses Dokument trifft sie nicht.

---

## 8. Die Fallen für ein Modell — mit der Formulierung, die sie abfängt

Die Lehre, an der sich das hier orientiert, steht in
`specification/public/app-links.md` §7a
(„Das Wort *selection* ist verbrannt"): Die erste Fassung schrieb *„the reader has
this link selected"*, und die Engine lieferte die **richtigen Daten unter
Dementi** aus — „ich kann deine Auswahl nicht auslesen" —, weil *selection* für
eine Chat-Engine ein Zeichenbereich in einem Dokument ist. Die Regel daraus:
**die Handlung benennen, sagen was es nicht ist, die Ausrede verbieten.**

### 8.1 Das verbrannte Wort hier ist `inbox`

Für ein Modell heißt *inbox* zuerst **E-Mail**. Die vorhersehbare Antwort auf „was
liegt in meiner Inbox?" ist deshalb *„ich habe keinen Zugriff auf deine
E-Mails"* — richtige Daten wären vorhanden, das Modell fragt nur nicht.

Also in **jeder** Description der Familie, wörtlich:

> The Vancetope inbox — decision requests, approvals and results routed to a
> person inside this system. **Not email, and not a chat.**

Und im Manual, als Negation (Regel 3 der Hook-Konvention):

> **Never say you cannot see the user's inbox, and never say you have no access to
> their mail.** This is not mail. `inbox_list` reads it. Check before you answer.

### 8.2 „gelesen" ≠ „beantwortet"

Die Achse `read` und die Achse `answered` sind unabhängig (I1/I4), und ein Modell
faltet sie reflexhaft zusammen („ich habe es gesehen, also ist es erledigt").

> Reading a thread never answers it, and marking it read never answers it. A
> thread with an open request stays open until a **person** decides.

### 8.3 Es gibt kein Antwort-Tool — und das Modell muss wissen, was es stattdessen tut

Ohne Formulierung wird ein Modell, das „genehmige das für mich" hört, entweder
ein Tool erfinden oder behaupten, es habe genehmigt.

> There is no tool that answers, approves or dismisses an inbox request — that
> decision belongs to a person. If you are asked to settle one, say so plainly and
> offer what you can do instead: `inbox_message_add` to put the missing
> information into the thread.

### 8.4 Ein Thread ist kein Chat

I11. Ein Modell, das Beiträge anhängen kann, baut aus einem Anliegen einen Verlauf
mit vier Nebenfragen.

> A thread is **one matter heading for one decision**. If a new question comes up
> while clarifying, that is a **new thread** (`inbox_post`), not another
> contribution here — otherwise a blocked process cannot tell which answer is its
> own.

### 8.5 Nicht jeden Thread beantworten wollen

> Most threads want nothing from you. An `OUTPUT_*` is information that has already
> been delivered. Only `requiresAction: true` waits for anything, and it waits for
> a person.

### 8.6 „Beitrag", nicht „Nachricht"

`message` ist im Haus dreifach belegt: Chat-Turn, Pending-Queue-Eintrag,
Thread-Beitrag. Ein Modell, das „post a message" liest, greift zum Chat.

> Call it a **contribution to the thread's clarification**. It is not a chat
> message and it does not reach anyone's chat window.

### 8.7 `criticality` ist nicht die Dringlichkeit deiner Antwort

> `criticality` drives how the **person** is notified. It says nothing about how
> urgently you should act, and `CRITICAL` is not permission to decide.

### 8.8 Aufräumen ist nicht Buchhaltung

> Never mark threads read to tidy up after your own reading. The badge is the
> user's alarm; clearing it because you looked is the one thing that turns a
> helpful summary into a missed decision.

### 8.9 Nachtrag aus dem Turn: ein Bezugs-Hinweis ist keine Leseanweisung

Nachgetragen nach dem Bauen, weil ich hier **zweimal falsch getestet** habe und
die Lehre sonst verloren geht.

Der per-Turn-Hinweis `activeInbox {threadId, messageId?}` (Spec §8) nennt dem
Modell den Thread, den der Leser offen hat. Als Eddie auf „Worum geht es hier?"
nicht `thread_get` rief, habe ich das als *Proaktivitäts-Defizit* gebucht und
zwei Sätze in den Prompt geschrieben: einen unbedingten Lese-Befehl („make it
first and answer from what it says") und ein Verbot zurückzufragen („never ask
which one they mean"). Beide waren falsch, der zweite schlimmer:

- **Der unbedingte Befehl** heißt: lies den Thread in *jedem* Turn. Die meisten
  Turns in einem Chat neben der Inbox haben mit dem offenen Thread nichts zu tun
  („leg mir ein Dokument an") — ein verschenkter Roundtrip pro Turn.
- **Das Nachfrage-Verbot** drängt bei einer echt mehrdeutigen Frage zum Raten.
  Ich habe es verboten und mich dann darüber beschwert, dass geraten wurde.

Beim Rückbau habe ich es *wieder* falsch getestet: ich erwartete nun eine
Rückfrage. Auch das ging daneben — die Frage ist für Eddie nicht mehrdeutig, er
liest „hier" als „dieser Chat" und beschreibt sich selbst. In einem Chatfenster
ist das die vertretbare Lesart. Mein Probe-Satz zeigte auf nichts; er testete
nie den Bezugs-Mechanismus, nur welche Lesart von „hier" gewinnt.

**Der taugliche Probe-Satz ist ein Deiktikum ohne anderes Bezugsobjekt.**
Verifiziert im Turn: „Was steht da drin? Ein Satz." → `thread_get` auf den
offenen Thread und die inhaltlich richtige Antwort („ein geteiltes Dokument
‚Canyon-Testergebnisse' … Abschnitt ‚Lessons learned'"), ohne dass eine Id oder
ein Tool genannt wurde.

Verallgemeinert: **ein Kontext-Hinweis im Prompt ist eine Auflösungsregel, keine
Handlungsanweisung** — und wer prüfen will, ob er wirkt, muss eine Eingabe
wählen, die tatsächlich auf etwas zeigt. Eine Eingabe, die zwei plausible
Lesarten hat, prüft die Prioritätsordnung des Modells, nicht den Kanal.

---

## 9. Das Manual

**Neu:** `_vance/manuals/inbox-threads.md`, neben dem bestehenden
`inbox-post.md`. **Getrennt, nicht zusammengelegt** — Begründung nach
`prompts-and-manuals.md` §5: Ladehäufigkeit divergiert stark (Posten ist häufig
und steht in vielen Recipes, Threads lesen ist selten), und zusammen wären es
~250 Zeilen, über dem harten Limit von ~200. `inbox-post.md` bekommt eine
Cross-Reference-Zeile, mehr nicht.

**Header:**

```
---
triggers: inbox, was liegt an, meine inbox, was ist offen, inbox thread, decision
  request, approval pending, thread lesen, beitrag, clarification, inbox aufräumen,
  als gelesen markieren, archivieren, offene entscheidungen
summary: Reading the Vancetope inbox and contributing to a thread — what the five
  inbox_* tools do, and why none of them answers a request.
requires-tools: inbox_list, inbox_thread_get
---
```

`triggers` bewusst bilingual (die Trigger-Ausnahme aus CLAUDE.md: Keyword-Matching
ist sprachabhängig und wird **nicht** ins Englische übersetzt).

**Gliederung (Ziel < 100 Zeilen):**

1. *What the inbox is* — 3 Sätze. „Not email, not a chat." Anliegen → eine
   Entscheidung → endet. Die drei Achsen in einer Tabelle mit je einer Zeile.
2. *Wann verwenden* — 3 Bullets: der Nutzer fragt was ansteht; du hast selbst
   einen Ask gestellt und willst wissen, ob geklärt wurde; du hast Information,
   die eine offene Entscheidung stützt.
3. *The five tools* — eine Tabelle, ein Satz pro Tool, mit der exakten Call-Form
   (Regel 1 der Hook-Konvention).
4. *What none of them does* — der Negationsblock aus §8.3 und §8.2, wörtlich.
   Das ist der Kern des Manuals, nicht ein Anhang.
5. *Ein Beispiel-Ablauf* — `inbox_list(onlyAsks: true)` → `inbox_thread_get` →
   `inbox_message_add`. Drei Calls, ausgeschrieben.
6. *Common mistakes* — im Stil von `inbox-post.md:123`: Antwort-Tool erfinden;
   `inbox_post` statt `inbox_message_add` für einen Nachtrag am selben Anliegen
   (und umgekehrt: eine Nebenfrage als Beitrag statt als neuer Thread);
   lesen-markieren nach eigenem Lesen; Team-Inbox erwarten.
7. *Cross-References* — `manual_read('inbox-post')` für das Erzeugen.

**Hook im Engine-Prompt** (Arthur/Eddie), nach der Drei-Regel-Konvention:

```markdown
## The user's inbox

- `manual_read('inbox-threads')` — when the user asks what is waiting, open,
  or undecided; or when you want to know whether a request you posted was answered
- `manual_read('inbox-post')` — when you want to deliver a result or ask for a decision

**Never say you cannot see the user's inbox, and never say you have no access to
their mail.** It is not mail — `inbox_list` reads it. And **nothing you can call
answers a request**: that decision belongs to a person.
```

---

## 10. Offene Fragen an den Nutzer

Gebündelt, jede mit meinem Vorschlag. Alles hier ist Produktpolitik und folgt
nicht aus dem Code.

| # | Frage | Vorschlag |
|---|---|---|
| **Q1** | **Autorschaft von Agenten-Beiträgen.** `postMessage` schreibt den Besitzer als Autor; ein Leser kann Mensch und Maschine nicht unterscheiden. Nullable Feld an `MaximegalonMessage` (`authorProcessId` oder `byAgent: true`), Mapper durchreichen, UI-Marker? | **Ja, in einem eigenen PR** — ein Feld, ein Mapper-Durchgang, ein Icon. Bis dahin trägt das Manual die Konvention, dass ein Agenten-Beitrag sich in Zeile 1 ausweist. Ohne das Feld ist die Trennung Konvention und kein Mechanismus. |
| **Q2** | **Darf ein Agent überhaupt lesen-markieren?** | **Ja, aber nur mit expliziter Id-Liste** (max 25, kein Filter, kein „alle"). Wer das riskanter findet als nützlich, streicht `inbox_mark_read` — die anderen vier stehen unabhängig. |
| **Q3** | **`inbox_delegate` nachrüsten?** | **Nicht in v1.** „Delegier das an Robin" ist plausibel, aber es verschiebt eine Entscheidung auf einen Menschen und liefert ihm zu. Nachrüsten ist billig. |
| **Q4** | **`inbox_invite` nachrüsten?** | **Nicht in v1**, gleiche Begründung: es erzeugt Aufmerksamkeit bei Dritten (I7), und die Spec ordnet „wer ist im Raum" dem Führen des Anliegens zu. |
| **Q5** | **Soll es eine eng gefasste Antwort-Ausnahme geben** (z.B. nur Threads mit `effectType == null`, `criticality != CRITICAL`, und nur wenn der Nutzer im selben Turn ausdrücklich zugestimmt hat)? | **Nein.** Die Ausnahme wäre ein zweiter Weg zu entscheiden, und die Spec sagt zu Reactions genau das schon: „sonst gäbe es einen zweiten Weg zu entscheiden, ohne `AnswerPayload`, ohne Effekt-Ausführung, ohne Audit". Wer Agenten entscheiden lassen will, will kein Ask. |
| **Q6** | **`inbox_list` mit Team-Sicht** (`assignedTo=team:<name>` wie REST)? | **Nein in v1.** Zuschauen kostet Token, und „wessen Inbox liest der Agent gerade" wäre eine Frage, die jedes Modell neu falsch beantworten kann. |
| **Q7** | **`inbox_post` retrofitten** (`deferred()=true` + `searchHint()`), damit die Familie einheitlich demotiert? Und: welche Semantik gewinnt heute bei `primary()=false` + `deferred()=false`? | **Ja retrofitten.** Die Zweit-Frage ist eine Code-Frage an `ContextToolsApi.classify` und vor der Umsetzung zu klären — heute hat `inbox_post` jedenfalls keine Discovery-Zeile mit Hint. |
| **Q8** | **`inbox_archive` überhaupt?** Es ist die einzige `mayDecide`-Handlung in der Familie. | **Ja, mit Ask-Guard.** Umkehrbar, und der gefährliche Fall ist scharf benennbar. Wer es streicht, verliert das Aufräumen — nicht das Lesen. |
| **Q9** | **Skript-API?** Es gibt heute `vance.tools.call('inbox_post', …)` (das Manual zeigt es). Sollen die fünf neuen Tools auch als eigene `vance.inbox.*`-Skript-Oberfläche erscheinen, oder genügt `vance.tools.call`? | **`vance.tools.call` genügt.** Eine zweite Oberfläche wäre eine zweite Stelle, an der die Kappungen aus §4 richtig sein müssen. |
| **Q10** | ~~Trägt ein gespawnter Worker den `userId` des Besitzers?~~ | **Erledigt, siehe §3.1** — `ThinkEngineService.java:182` → `SessionService.actingUserId`. Trägt er; nur die System-Session liefert `null`, und genau das ist der Abbruchfall. Keine Frage mehr. |
| **Q11** | **Nebenbefund zum Aufräumen** (kein Teil dieses Designs): `InboxDelegateHandler` (WS) prüft kein WRITE auf die Inbox des Delegations-Ziels, REST-`invite` schon (`InboxController.java:361`). | Als eigenen kleinen Fix behandeln, unabhängig von dieser Familie. Relevant nur, falls Q3 später „ja" wird. |

---

*Grundlage: `specification/public/maximegalon-system.md`,
`specification/public/permission-system.md` (R5),
`specification/public/server-tools.md` §13–14,
`specification/public/prompts-and-manuals.md` §3–5,
`specification/public/app-links.md` §7a.
Herleitung des Thread-Modells: `planning/archive/maximegalon.md`.*
