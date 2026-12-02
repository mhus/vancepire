# Maximegalon — Anliegen mit Klärung

> Die Entität hinter der Inbox: ein **Anliegen, das auf genau eine Entscheidung zuläuft**, mit einem
> Verlauf auf dem Weg dorthin. „Inbox" bleibt der Name der **Sicht** darauf
> ([`user-interaction.md`](user-interaction.md)); Maximegalon ist die Sache selbst.
>
> Zum Namen: `Thread` ist von `java.lang.Thread` besetzt, ein `ThreadService` in einem Baum voller
> Lane-Scheduler unlesbar. Maximegalon University ist im H2G2 das „Institute of Slowly and Painfully
> Working Out the Surprisingly Obvious" — eine Institution, in der beraten wird, bis die im Rückblick
> offensichtliche Entscheidung dasteht. In der Prosa heißt die Sache weiter **Thread**; der Codename
> trägt System, Package, Collection und Klassen.

## 1. Was ein Thread ist

Ein Thread ist **ein Anliegen mit höchstens einer Entscheidung**. Asks (`APPROVAL`, `DECISION`,
`FEEDBACK`, `ORDERING`, `STRUCTURE_EDIT`) haben genau eine, Outputs (`OUTPUT_*`) keine. Die Messages
sind die **Klärung auf dem Weg dorthin**, nie selbst Entscheidungen.

Daraus folgt die tragende Eigenschaft: **ein Thread endet.** Ein Messenger-Kanal ist endlos, weil er
ein Kanal ist; ein Anliegen ist erledigt, wenn entschieden wurde. Der Unterschied ist damit nicht per
Regel verboten, sondern im Modell nicht ausdrückbar — deshalb ist Maximegalon kein Messenger und wird
keiner. Taucht während der Klärung eine Nebenfrage auf, ist das ein **neuer Thread**, keine zweite
Frage im selben. Sonst wüsste ein blockierter Process nicht, welche Antwort seine ist.

**Der Thread ist der Wurzelknoten seines eigenen Baums.** Er trägt Inhalt (`title`/`body`/`payload`),
Lese-Zustand und Reactions wie jeder Knoten — und zusätzlich das Anliegen-Lifecycle
(`answer`/`status`/`assignedToUserId`), weil er die Klammer ist. `parentId = null` an einer Message
*ist* die Antwort auf die Fragestellung.

Das Item wird **nicht** in Thread + erste Message aufgeteilt: `body` und `payload` sind eine Einheit
(ein `DECISION` besteht aus Erklärung, Optionen und Antwort — ein Formular, kein Diskussionsbeitrag),
und `title` muss fürs Listing am Thread bleiben.

## 2. Drei Zustände auf zwei Ebenen

`answered`, `archived` und `read` sind **drei unabhängige Achsen**, nicht Werte eines Feldes:

| Zustand | Ebene | bedeutet |
|---|---|---|
| `answered` (`status` + `answer` + Effekt) | **Thread** | die Entscheidung ist getroffen |
| `archived` (`status` + `archivedAt`) | **Thread** | weg vom Schreibtisch — unabhängig davon, ob entschieden wurde |
| `read` (`readBy`) | **Message**, plus der Thread-Body als erste lesbare Einheit | dieser Beitrag ist zur Kenntnis genommen |

Alle Kombinationen treten auf, insbesondere **archiviert-aber-unbeantwortet** und **vollständig
gelesen-aber-unbeantwortet** („ich habe die Frage gesehen, entscheide aber noch nicht"). Letzteres ist
der Beweis, dass `read` keine `status`-Ausprägung sein kann — als Status bräuchte es ein
`PENDING_READ`. `MaximegalonStatus` bleibt deshalb unverändert.

**Archivieren fasst den Lese-Zustand nicht an.** Stattdessen schließt die Badge-Query `ARCHIVED` aus.
Nebenwirkung, die gewollt ist: ein `unarchive` bringt den Thread mit seinen tatsächlich ungelesenen
Beiträgen zurück, statt sie verloren zu haben.

## 3. Ungelesen: Wahrheit an der Message, Index am Thread

```
thread.readBy               // wer Titel + Body gelesen hat        ← Wahrheit
thread.messages[].readBy    // wer diesen Beitrag gelesen hat      ← Wahrheit
thread.unreadFor            // wer irgendwo im Thread offen ist    ← Index
```

`unreadFor` = `{u : u ∉ thread.readBy}` ∪ `{u : ∃ Message mit u ∉ readBy}` — **ableitbar, aber
vorberechnet**, weil die Badge-Query es nicht ableiten kann, ohne zu scannen: die Alternative
`messages: {$elemMatch: {readBy: {$ne: me}}}` ist ein negativer Match und nicht index-eingrenzbar,
und die Query feuert bei jedem Page-Mount in jedem eigener HTML-Entry. Index dafür:
`(tenantId, unreadFor, status)`.

Der erste Term ist nicht Zierde: ein frisch erzeugter Thread hat **null Messages**, ein Modell, das
Ungelesenheit nur aus Messages ableitet, könnte einen neuen Ask gar nicht als ungelesen führen.

**Read liegt pro Message, nicht als Wasserzeichen am Thread.** Ein `lastReadAt` wäre für einen linear
gelesenen Verlauf äquivalent und billiger — es scheitert am Deep-Link auf eine einzelne Message: wer
direkt auf Beitrag fünf springt, hat drei und vier nicht gelesen, und ein Wasserzeichen würde sie
stillschweigend abhaken.

**Anzeige.** Die Liste markiert Zeilen, die der Betrachter noch nicht gelesen
hat (`readBy` ohne ihn) — „was habe ich schon gesehen" ist damit ohne Öffnen
beantwortet. Im Thread-Panel steht pro Beitrag, wer ihn gelesen hat (`readBy`
als Namensliste) bzw. explizit „ungelesen": in einem geteilten Thread ist die
Frage nicht „gelesen?", sondern „von wem?".

**Der Erzeuger startet als Leser.** Und ein auto-beantworteter Thread (LOW-Criticality mit `default`)
startet **vollständig gelesen**: er ist bei der Erzeugung entschieden und behelligt bewusst niemanden;
ein Badge darauf widerspräche dem Sinn der Auto-Antwort.

## 4. Der Badge zählt nur Ungelesenes

```
status != ARCHIVED  AND  unreadFor ∋ me
```

Eine gelesene, offene Entscheidung erscheint **nicht** im Badge. Der Konflikt dahinter ist ausgetragen
und so entschieden: eine offene Entscheidung *sollte* eigentlich sichtbar bleiben — aber genau wenn
sie **absichtlich** zurückgehalten wird (Infos fehlen, Zeitpunkt falsch), will man sie nicht dauerhaft
angezeigt bekommen. Ein Badge, der nicht auf Null gehen kann, ohne dass man entscheidet, erzieht zum
Wegklicken.

**Der Badge ist ein Alarm, kein Bestand.** Der Bestand steht in der Liste und im Tooltip. Daraus folgt
für die Bedienung: **Outputs erledigen sich durch Lesen, Asks nur durch Antworten** — niemand muss
mehr jedes `OUTPUT_TEXT` wegklicken, damit der Badge sinkt. `DISMISS` bleibt für „gesehen und
ausdrücklich verworfen".

Und die Konsequenz, die das tragfähig macht: **Erinnern wird ein Beitrag statt einer Dauerschleife.**
Wer zurück in die Aufmerksamkeit will, schreibt eine Message — datiert, im Verlauf nachlesbar.

`GET /brain/{tenant}/inbox/count` liefert vier Zahlen in zwei Gruppen, jede mit genau einem Leser:

| Feld | Grundmenge | Leser |
|---|---|---|
| `unread` | ungelesene Threads | die Zahl **im** Badge |
| `unreadRequiresAction` | davon offene Ask für mich | die **Färbung** |
| `pending` | offene Threads | der **Tooltip** |
| `requiresAction` | davon offene Asks | (Bestandsdimension) |

**Zahl und Färbung kommen aus derselben Grundmenge.** Auf `requiresAction` zu färben, während `unread`
gezählt wird, macht den Badge rot, weil irgendwo etwas offen ist — auch wenn jeder ungelesene Thread
ein harmloser Output ist. Bei einer Team-Ansicht bleiben die Alarm-Zahlen **null**: „ungelesen" ist
personenbezogen, es gibt kein Ungelesen-für-ein-Team.

## 5. Teilnehmer, Team, Zugriff

Drei Quellen, alle explizit, alle additiv:

| Feld | wer |
|---|---|
| `assignedToUserId` | wer dran ist — und **entscheiden** darf |
| `teamId` | wer zusehen darf, ohne Teilnehmer zu sein |
| `participants` | wer Updates bekommt und beiträgt |

`participants` ist ein **echtes Feld**, nicht abgeleitet. Aus Originator + Assignee + Autoren wäre ein
**Eingeladener** nicht darstellbar (er steht in keiner dieser Quellen), und **Abbestellen** unmöglich —
wer einmal geschrieben hat, bleibt für immer Autor.

`teamId` wird **beim Anlegen mitgegeben** und tritt **neben** die historische Ableitung (`null` = alte
Regel, Sichtbarkeit über die Teams des Assignee). Es behebt einen Nebeneffekt, den niemand bestellt
hat: mit der Ableitung allein nimmt eine Delegation von Team X nach Team Y dem Team X die Sicht. Ein
deklariertes Team verliert sie nicht.

**Es erweitert, es schließt nicht ein.** Die abgeleitete Assignee-Team-Regel gilt weiter *neben* dem
deklarierten Team — nach einer Delegation nach Y sehen also X **und** Y. Das ist keine Nachlässigkeit
und lässt sich hier auch nicht abstellen: wer entscheiden darf, muss lesen können, `mayDecide` lässt
das Team des Assignee per Design zu, und `maySee` ⊇ `mayDecide` ist die Invariante, die verhindert,
dass jemand blind entscheidet (festgehalten in `InboxAuthzTest`). Wer einen Thread vor den Kollegen
des neuen Assignee schützen will, delegiert ihn nicht dorthin — `teamId` ist ein Mittel, Leute
*drinzuhalten*, nie eines, Leute draußen zu halten.

### Sehen und entscheiden sind getrennt

- **entscheiden** (`answer`, `dismiss`, `delegate`, `archive`) — Assignee oder Team-Kollege des
  Assignee. **Unverändert**, in Regel und Population.
- **sehen und beitragen** — dieselbe Menge **plus** Teilnehmer **plus** deklariertes Team.

Die Trennung ist der Grund, warum Einladen sicher ist: bliebe es ein Prädikat, gewänne jeder
Eingeladene das Recht zu antworten — und damit das Recht, den `effectType` des Items auszuführen, der
Berechtigungen erteilt. **Erweitert wird nur die Sehen-Seite.**

Archivieren zählt als **entscheiden**, nicht als sehen: `status` ist eine Eigenschaft des geteilten
Threads, ein Teilnehmer würde ihn dem Assignee vom Schreibtisch räumen.

### Wie Zugriff geprüft wird

`participants` und `teamId` sind **Objekt-Eigenschaften, keine Permission** — wie `lockedFor` beim
[Document-Lock](document-lock.md), das auch neben der Autorisierung geprüft wird. `Resource.InboxItem`
bleibt dadurch unverändert, was zählt, weil **jeder** Resolver es implementiert.

Die Reihenfolge am Call-Site ist die Aussage: **erst der Provider, dann das Dokument.** Nur der
Provider sperrt Teilnehmer aus; nur das Dokument umgeht den Provider.

Das ist ein **Capability-Modell und bewusst so**: geprüft wird beim **Eintritt**, nicht bei jedem
Zugriff. Einladen *ist* zustellen und geht durch denselben Check wie
Milliways' `inbox`-Handler (`Resource.InboxItem` + `WRITE` auf die Inbox des
Eingeladenen); danach ist Mitgliedschaft die Antwort.

**Ein Capability muss zurücknehmbar sein.** Genau daran fehlte es zuerst: `follow(true)` schreibt den
Aufrufer in `participants`, und weil `participants` *vor* allem Abgeleiteten geprüft wird, friert ein
Selbstbeitritt eine Sichtbarkeit ein, die bis dahin nur dem Assignee folgte — nach einer Delegation
aus dem Team heraus sieht die Person weiterhin jeden Beitrag. Rückgängig machen konnte das niemand
außer ihr selbst. Deshalb `POST .../participants/remove`, gegated auf **entscheiden**, nicht auf
sehen: wer im Raum ist, gehört zum Führen des Anliegens, und ein Teilnehmer darf keinen anderen
Teilnehmer entfernen. Zwei Personen sind nicht entfernbar — der Assignee einer offenen Ask (ein
Prozess wartet auf ihn; Delegieren ist der Weg) und der Originator (er ist der Herkunftsnachweis des
Threads).

Zwei Schranken:

1. **Teilnahme ist Leseberechtigung für den Thread — nicht für das Objekt.** Ein Eingeladener sieht
   Titel, Body und Verlauf; ein `documentRef` bleibt ein Zeiger, der ohne eigenes `READ` am
   Permission-System scheitert. Dieselbe Grenze wie bei Milliways: teilen erteilt kein Recht am
   Geteilten. Wer einlädt, öffnet **den Thread**.
2. **Der Assignee einer offenen Ask kann nicht abbestellen** (409 `assignee_must_stay`). Ein Process
   wartet auf ihn; wer raus will, delegiert.

**Einladung erzeugt Ungelesenes, Selbstbeitritt nicht.** Ein Anstoß von außen muss auffallen; wer
selbst folgt, schaut ohnehin hin.

## 6. Der Verlauf

```
Message { id, authorUserId, body, createdAt, parentId?, readBy[], reactions[] }
```

**Ein Baum, eine Ebene tief.** `parentId = null` ist die Antwort auf die Fragestellung, eine Ebene
darunter sind Antworten darauf; eine Antwort auf eine Antwort wird abgelehnt (409 `invalid_parent`).
Die Tiefe ist **Politik, nicht Struktur** — sie zu erhöhen ist eine UI-Änderung, keine Migration.
Grund für die Begrenzung: das Inbox-Detail sitzt in einem Panel, und ein Baum zerstört die
Chronologie, die bei einer Entscheidungsfindung die Reihenfolge der Argumente ist.

Innerhalb einer Ebene **chronologisch**, nie nach Reaktions-Zahl: Score-Sortierung verschiebt, was
oben steht, und damit die Kausalität der Klärung.

Der Verlauf liegt **embedded im Thread-Dokument**, nicht in einer zweiten Collection. Tragender Grund
ist **Atomarität**: „Message anhängen **und** `unreadFor` setzen" ist so *ein* Update; über zwei
Collections bräuchte es eine Transaktion, oder der Index driftet von der Wahrheit ab. Das Array bleibt
dabei **flach** — ein Update-Pfad (`messages.$[m]`) statt einem pro Ebene, und der Client baut den
Baum.

Drei Auflagen dazu:

1. **Obergrenze** (`MAX_MESSAGES`, 500), weil ein unbegrenztes embedded Array ins 16-MB-Limit läuft
   und ein geplatztes Dokument über die API weder lesbar noch reparierbar ist. Für ein Anliegen ist
   die Grenze ohnehin gesund — sie sagt dasselbe wie „ein Thread endet".
   **Eine Anzahl ohne eine Größe ist aber keine Grenze:** 500 unbegrenzte Bodies erreichen 16 MB
   mühelos. Der Body ist deshalb bei 16 KB gekappt (`InboxMessagePostRequest.MAX_BODY_CHARS`), und
   `messageIds` im Read-Aufruf bei 500 — es geht direkt in ein `$in`.
2. **Listen blenden `messages` aus.** Ein Listing braucht Titel, keine Protokolle. Die zurückgegebenen
   Dokumente sind dadurch unvollständig und dürfen nie gespeichert werden — jede Mutation aktualisiert
   feldweise.
3. **Eigene Message-Ids.** Embedded bekommt keine `_id` vom Server, und der Deep-Link braucht eine.
   **Fallstrick:** Spring Data mappt ein Feld namens `id` per Konvention auf `_id` — ohne explizites
   `@Field("id")` matcht jedes `arrayFilters` auf `messages.$[m].id` nichts, und zwar **lautlos**.

## 7. Reactions

```
Reaction { key, userIds[] }
```

Ein Array von User-Ids trägt Zuordnung **und** Anzahl — dasselbe Muster wie `readBy` und `unreadFor`,
und der Grund, warum kein Zähler daneben steht: eine Zahl, die von der Liste abweichen kann, ist eine
zweite Wahrheit.

`key` ist ein **Shortcode** (`thumbsup`), nie das Zeichen: Skin-Tone-Varianten sind eigene Codepoints
und würden dieselbe Reaktion zweimal ablegen.

Begrenzt wird die **Anzahl verschiedener Keys pro Knoten** (`MAX_REACTION_KEYS`, 32), nicht deren
Form. Eine Grammatik (`[a-z0-9_+-]`) wäre die naheliegende Regel und würde den dokumentierten
Rückfall auf `detail.emoji.unicode` brechen — ein Zeichen. Und sie zielte ohnehin daneben: was ein
Thread-Dokument wachsen lässt, ist die Zahl der Array-Einträge, nicht die Länge eines einzelnen.
Ein neuer Key über der Grenze wird mit 409 abgelehnt; sich einem vorhandenen anschließen und eine
Reaction zurücknehmen gehen immer — eine Regel, die man nicht rückgängig machen kann, wäre eine
Falle.

Drei Regeln:

1. **Eine Reaction ist keine Entscheidung.** Ein 👍 auf eine Ask beantwortet sie nicht — sonst gäbe es
   einen zweiten Weg zu entscheiden, ohne `AnswerPayload`, ohne Effekt-Ausführung, ohne Audit.
2. **Eine Reaction erzeugt kein Ungelesenes.** Fünf Zustimmungen dürfen nicht fünf Alarme sein;
   Reactions sind der bewusst *leise* Kanal. Wer laut sein will, schreibt eine Message.
3. **Sie sortieren nichts** (§6).

Reactions gibt es am Thread und an jeder Message. Angezeigt werden **nur vorhandene**, als Chip mit
Zähler, plus ein Hinzufügen-Knopf — eine dauerhaft ausgestellte Palette wären dreißig Kontrollen auf
einer kurzen Diskussion, und die Zahl, die interessiert, ginge zwischen den ungedrückten unter.

## 8. Oberfläche

REST unter `/brain/{tenant}/inbox/{id}`, additiv zu den bestehenden Endpunkten:

| Endpunkt | tut |
|---|---|
| `POST .../messages` | Beitrag anhängen (`body`, optional `parentId`) |
| `POST .../read` | ganzen Thread oder benannte Messages als gelesen melden |
| `POST .../invite` | jemanden hinzuziehen |
| `POST .../follow` | Updates an-/abbestellen (ein Endpunkt, weil Umschalter) |
| `POST .../react` | Reaction umschalten (Thread oder eine Message) |
| `POST .../participants/remove` | jemanden wieder herausnehmen — als einziger auf **entscheiden** gegated |
| `GET /inbox/by-document/{documentId}` | die Threads, deren Objekt dieses Dokument ist — siehe unten |
| `POST /inbox/discussions` | eine Diskussion eröffnen — an ein Dokument angeheftet oder frei |

Ein verletzter Invariant antwortet **409 mit stabilem `reason`-Code** (`assignee_must_stay`,
`message_limit_reached`, `invalid_parent`, `participant_must_stay`, `reaction_limit_reached`), damit
der Client sagen kann, welche Regel er getroffen hat, statt „ein Fehler ist aufgetreten".

**Wann gelesen wird, entscheidet der Client** (beim Öffnen, beim Scrollen, nach einer Verzögerung) —
**dass** gelesen wurde, muss der Server wissen, sonst zeigt ein zweites Gerät einen Badge, der schon
erledigt ist. Dieselbe Trennung wie bei Presence. Und: **Lesen schließt keinen Ask.** Eine Entscheidung
ansehen ist keine Entscheidung.

Die Web-UI zeigt den Verlauf **unter** dem Aktions-Tray des Inbox-Details: die Frage und ihre Buttons
bleiben der Punkt, die Klärung stützt sie. Die „neu ab hier"-Linie ist ein **Schnappschuss beim
Öffnen** — aus dem aktuellen Lese-Zustand abgeleitet wäre sie nach der Lesemeldung immer leer.

**In der Listenzeile stehen zwei Dinge, die der Thread ohnehin trägt.** Die Zahl der Beiträge
(`1 Antwort` / `3 Antworten`) kommt aus dem neuen `messageCount` am DTO — nötig, weil die Listen-Query
`messages` herausprojiziert und ein leeres Array dort *nichts* darüber sagt, ob es eine Diskussion
gibt; `null` heißt „nicht abgefragt" und ist von „keine Antwort" unterschieden. Gezählt wird in Mongo
(`$size` in einer Aggregation, `MaximegalonService.countMessages`), **nicht** in einem Zähler neben
dem Array — das wäre dieselbe zweite Wahrheit, die bei den Reactions schon abgelehnt wurde. Und die
Reaction-Leiste ist dieselbe Komponente wie im Thread (Chips + ein Hinzufügen-Knopf, vier
Einsatzorte: Thread-Frage, Message, Reply, Listenzeile), damit Zustimmen aus der Liste keine zweite,
ähnlich aussehende Bedienung ist. Klicks stoppen an der Leiste — die Zeile öffnet das Item, und einer
Frage zuzustimmen ist nicht dieselbe Geste wie reinzugehen.

**Neben der Liste kann eine Chat-Spalte stehen** (dieselbe `ChatSidePanel` wie im Cortex, ohne
Help-Tab). Sie ist **seitenweit**, nicht pro Thread: ein Thread trägt bewusst kein `projectId` (§9),
also gibt es nichts zu erben, und es vom gewählten Thread zu nehmen würde die Session-Liste — und den
offenen Chat mit ihr — bei jedem Klick durch die Liste austauschen. Das Projekt ist deshalb fest das
Hub-Projekt des Nutzers (`?project=` überschreibt). Was der Leser gerade ansieht, reist als
per-Turn-Hinweis `activeInbox {threadId, messageId?}` mit — **nur Ids**, der Inhalt wird bei Bedarf
mit `thread_get` geholt, dieselbe Teilung wie Cortex' `boundDocSelection`. Ein eigenes Feld und nicht
`activeApp`: das löst `app` über die `VanceApplication`-Registry und `folder` als Manifest-Ordner auf,
und die Inbox ist keine App. Rückkanal ist ein Client-Tool `inbox_show_thread`, mit dem der Agent den
Leser auf einen Thread und einen Beitrag führt.

**Der Hinweis löst einen Bezug auf, er ist keine Leseanweisung.** Der Prompt-Block dazu sagt: zeigt
die Nachricht auf etwas, ohne es zu nennen („das hier", „das eine", „die Anfrage"), ist der offene
Thread gemeint und wird mit `thread_get` gelesen; geht sie um etwas anderes, ist er nur zufällig auf
dem Bildschirm; und lässt es sich nicht entscheiden, wird gefragt. Ein unbedingtes „lies ihn zuerst"
stand kurz drin und war falsch — die meisten Turns in einem Chat neben der Inbox haben mit dem
offenen Thread nichts zu tun, das wäre ein verschenkter Roundtrip pro Turn. Ebenso falsch war das
kurzzeitige Verbot zurückzufragen: es drängt das Modell bei einer echt mehrdeutigen Frage zum Raten.
Im Turn belegt: „Was steht da drin?" — ein Deiktikum ohne anderes Bezugsobjekt — führt zu
`thread_get` und einer inhaltlichen Antwort, ohne dass eine Id genannt wurde; „Worum geht es hier?"
beantwortet Eddie mit einer Selbstbeschreibung, was in einem Chatfenster die vertretbare Lesart ist.
Beides ist richtiges Verhalten, nicht ein Defizit.

**Kein WebSocket** in v1: die Web-UI lädt REST-Snapshots (Live-Updates gibt es nur im Chat), und `foot`
hat keine Thread-Oberfläche. Frames ohne Leser werden nicht gebaut.

### Das Objekt eines Threads

Worüber ein Thread geht, ist ein **Feld** (`documentRef`, Typ `MaximegalonDocumentRef` mit
`{documentId, projectId, path, title?, mimeType?}`), nicht ein Eintrag in `payload`. Es lag dort, bis
die Inbox aufhörte eine **Ablage** zu sein und eine **Abfrage** wurde: „welche Threads sind über
dieses Dokument" geht quer durch alle `MaximegalonType`, und `payload` ist laut Vertrag
*type-specific*. Eine typübergreifende Abfrage an einer per-Typ-Map bricht an dem Tag, an dem ein
weiterer Produzent einen anderen Schlüssel schreibt — still, indem sie nichts findet. Index
`tenant_docref_idx` auf `{tenantId, documentRef.documentId}`, weil die Abfrage an einer Oberfläche
hängt, die bei jedem Dokument-Öffnen mountet.

Der Name ist bewusst nicht `DocumentRef`: das gibt es in `shared.document` schon als *authored*
reference (`projectId`, `path`, `query`, keine Document-Id) und im falschen Modul — `vance-api` darf
nicht auf shared zeigen. Gleiches Wort, anderes Ding. Und es ist ein **Schnappschuss**: `title` und
`path` sind, wie das Dokument beim Eröffnen hieß. Der Thread bleibt lesbar, wenn das Dokument
umbenannt oder gelöscht wird — der Punkt des Threads ist das Anliegen, und `documentId` bleibt der
Weg zu dem, was heute dort steht.

**Sichtbarkeit bleibt `maySee`**, und das ist die tragende Entscheidung an dieser Abfrage: ein
Dokument lesen zu dürfen darf **keine Hintertür** in fremde Gespräche darüber sein. Dokument-Zugriff
und Gesprächs-Zugriff sind verschiedene Rechte; zusammengefaltet wäre jedes Teilen eine Offenlegung.
Die Folge ist beabsichtigt und muss vom Client getragen werden: die Antwort kann **leer sein, obwohl
Threads existieren**. Der Leerzustand sagt deshalb „keine Diskussionen", nie „keine, die du sehen
darfst" — die zweite Formulierung würde bestätigen, was der Filter schützt. Der Service liefert
ungefiltert, der Controller filtert: „wer darf sehen" ist eine Entscheidung mit Namen und gehört
neben das Subjekt, nicht in eine Lookup-Methode.

**Cortex-Reiter „Diskussion"** neben `chat` und `help`, zweistufig wie der Chat (erst die Threads zum
Dokument, dann einer in place). Zwei Zuschnitte darin: **keine Antwort-Buttons** — ein offener Ask
zeigt „wartet auf Antwort" und einen Link in den Posteingang, weil Entscheiden dorthin gehört, wo das
Item mit seinen Optionen *und* seiner Effekt-Warnung gerendert wird; und das **„+" ist kein zweiter
Teilen-Dialog** — jemanden auf ein Dokument zeigen ist ein
Milliways-Share und landet in derselben Liste. `POST /inbox/discussions`
bedient die drei Fälle, die das nicht kann: einen Thread **an sich selbst** (Milliways verweigert
Selbst-Zustellung), einen, dessen Punkt eine Frage ist, und einen **freien** — ohne Dokument, nur
Titel und Text; `documentId` ist optional, und die Diskussion ohne Objekt wird als `OUTPUT_TEXT`
angelegt (mit Dokument: `OUTPUT_DOCUMENT` mit Ref-Schnappschuss). Der Eröffnungstext ist der Body
— der Thread-Store legt ihn nicht noch einmal als Message ab, und ein Verbraucher, der auf
Beiträge reagiert (wie der Trillian-Gesprächskopf), muss die Body-Form als Beitrag behandeln.
Er erzeugt **nie einen Ask** (`requiresAction=false`): ein Ask ist, worauf ein *Prozess* wartet,
und auf eine von Hand eröffnete Diskussion wartet nichts — ein Ask daraus wäre ein dauerhaft
offenes Item ohne Prozess dahinter, der es auflöst. Wer eine Antwort will, bekommt sie in der
Klärung. Drei Prüfungen, jede für eine andere Frage: Tenant-READ (darf die Person hier sein),
**Dokument-READ** nur bei angeheftetem Dokument (der Ref ist ein Schnappschuss von Titel und
Pfad — über ein unlesbares Dokument eine Diskussion zu eröffnen verriete seinen Namen),
Inbox-WRITE auf den Empfänger (dieselbe Regel wie `invite`/`delegate`/`inbox_post`). Herkunft am Tag
unterscheidbar: `share` gegen `discussion`. Die Form einer Diskussion hat **eine** Stelle
(`MaximegalonService.discussion(...)`, Tag `MaximegalonService.TAG_DISCUSSION`), die jeder Opener
nutzt — die REST-Route und die Agents-Tür der Trillians ([trillian-exposure](trillian-exposure.md)).
Der Tag ist auch die Grenze für antwortende Verbraucher: der Trillian-Gesprächskopf behandelt nur
Diskussionen als Gespräch, nie eine Benachrichtigung, die bloß einen Body trägt.

### Agenten: zwei Tool-Familien

Maximegalon trägt **zwei Themen in einer Entität** — die Warteschlange („was wartet auf mich") und die
Klärung eines Anliegens. Die Synergie ist echt (ein Anliegen, das endet, braucht genau einen
Adressaten und einen Lese-Zustand, deshalb liegt beides in einem Dokument), aber für die Tool-Namen
ist es eine Naht: das Wort „inbox" verdient seinen Platz beim ersten, wo die mail-förmige Vorannahme
eines Modells meist richtig ist; beim zweiten ist sie falsch und zieht es zum freien Antworten auf
eine Korrespondenz. Die Grenzregel steht wörtlich in jeder Tool-Description:

> `inbox_*` ist meine Warteschlange und mein Zustand darauf. `thread_*` ist das Anliegen selbst —
> Inhalt, Klärung, Beteiligte.

| Familie | Tool | tut |
|---|---|---|
| `inbox_*` | `inbox_list` | was wartet, plus die Badge-Zahlen; einzige Quelle von Thread-Ids |
| | `inbox_mark_read` | genannte Threads (1–25 Ids, kein Filter, kein „alle") |
| | `inbox_archive` | genannte Threads wegräumen, Guard **pro Eintrag**, `{archived, skipped}` |
| | `inbox_post` | etwas in jemandes Warteschlange legen (bestand vorher) |
| `thread_*` | `thread_get` | ein Anliegen samt Klärung, Beiträge paginiert |
| | `thread_message_add` | Beitrag zur Klärung — beantwortet nichts |
| | `thread_delegate` | an die Person geben, die entscheiden soll |

Drei Regeln, die die Auswahl erklären:

- **Es gibt kein Antwort-Tool** — nicht deferred, nicht gegated, **abwesend**. Wer antworten darf,
  führt den `effectType` aus, der Berechtigungen erteilt (§5); die Kette
  `permission_request_grant` → `APPROVAL` → `PermissionRequestEffect.onApproved` ist vollständig
  gebaut, es fehlt nur das letzte Glied. Ein Antwort-Tool legte beide Hälften eines Rechte-Erwerbs in
  dieselbe Turn-Schleife — und mit Prompt-Injection über ein gelesenes Dokument ist der Angreifer
  nicht einmal der Agent. Zweitens: ein Ask existiert, weil eine menschliche Entscheidung gewollt
  war. `dismiss` fällt aus demselben Grund weg und ist sogar schlechter: es ist ein terminaler
  Statuswechsel **ohne** `AnswerPayload` und ohne Effekt-Ausführung, bringt also einen wartenden
  Prozess zum Schweigen, ohne zu entscheiden.
- **Lesen schreibt niemals Lese-Zustand.** `readBy` ist eine Menge von *Personen*; den Besitzer
  einzutragen, weil eine Maschine hingesehen hat, ist die eine Lüge in den Daten, die einen Alarm
  löscht (§4). Markieren ist deshalb eine eigene, benannte Handlung mit enumerierbarem Blast-Radius.
- **Kein SYSTEM-Fallback.** Ein Agent liest die Inbox seines Besitzers und keine andere;
  `SecurityContextFactory.forToolSubject` antwortet auf einen leeren `userId` mit
  `SecurityContext.SYSTEM`, was jede Prüfung passiert. Für einen Schreibpfad wie `inbox_post` ist das
  richtig (ein Scheduler darf ausliefern), für ein Lese-Tool ein mandantenweites Leck. Ist kein
  Nutzer gebunden, bricht der Aufruf ab: es gibt dann keine Person, also nichts zu lesen — nicht
  alles.

Weiterleiten ist die Ausnahme, die die Regel bestätigt: `thread_delegate` **routet** eine Entscheidung,
ohne eine zu treffen. Es braucht zwei Gates — `mayDecide` auf den Thread **und** `WRITE` auf die Inbox
des Ziels, weil jemandem ein Anliegen hinzulegen seine Aufmerksamkeit verbraucht. Die zweite Prüfung
fehlte auf **beiden** Delegate-Pfaden (REST und WS), solange nur ein Mensch sie auslösen konnte; mit
einem Tool ist das Ziel ein roher Modell-Parameter, und sie wurde nachgezogen. `invite` hatte sie von
Anfang an — dieselbe Regel, deshalb behauptet ein Test sie jetzt für beide gemeinsam.

Nicht gebaut, mit Grund: `unarchive` (Wiederherstellung nach einem Irrtum, selten), `react` (der leise
Kanal; ein reagierender Agent ist Rauschen), `follow` (das eigene Abo), Tag-Schreiben (es gibt gar
keinen Schreibpfad, und Tags setzt der Erzeuger, um Herkunft zu beschreiben), `invite` (Gate korrekt,
aber es verbraucht die Aufmerksamkeit eines Dritten für etwas, das für den Menschen ein Klick ist).
Manual: `_vance/manuals/inbox-threads.md`, getrennt von `inbox-post.md` wegen divergierender
Ladehäufigkeit. Herleitung und die verworfenen Alternativen: `planning/archive/maximegalon-agent-tools.md`.

## 9. Grenzen

- **Teilnehmer sind Vancetope-Accounts.** Hier würde das Modell zum Messenger durch die Hintertür:
  ohne Account braucht es Identitäts-Mapping, Zustellung nach außen und Verlaufshaltung für Fremde.
  Threads sind die **interne** Kommunikationsschicht; nach außen bleibt es bei Ausgang-mit-Grund
  (Milliways).
- **Note ≠ Thread.** Eine Note am Dokument hat keinen Adressaten und keine Antworterwartung; ein
  Thread hat beides. Test: eine Note wird nicht ungelesen, ein Thread schon.
- **Kein `projectId`.** Ein Thread hat nicht zwangsläufig ein Objekt (ein Worker-Ask hat oft nur
  Text), und wo eines ist, steht das Projekt im `documentRef` — ein zweites Feld wäre eine zweite
  Wahrheit. Ein Thread über ein später gelöschtes Dokument bleibt sinnvoll.
- **Kein Messenger.** Abgelehnt, nicht verschoben: fremder Konversations-Zustand bleibt beim
  Fremdsystem, weil Vancetope Verlauf nur hält, wo das Objekt hier lebt.

## 10. Offen

- Zusammenführung mit den Dokument-Notes (§9 zieht die Grenze, sagt aber nicht, ob Notes langfristig
  eigenständig bleiben).
- Ob Chat-Messages einen Thread referenzieren dürfen (heute nur umgekehrt).
- Freie Emoji-Auswahl (braucht ein Unicode→Shortcode-Mapping; die vorhandene Picker-Komponente liefert
  das Zeichen).
- **Ob ein Beitrag benachrichtigt — und wen.** Der `NotificationDispatcher` hört auf genau zwei
  Events, `MaximegalonCreatedEvent` und `MaximegalonDelegatedEvent`, beide gegated auf
  `status == PENDING`. `postMessage` feuert **kein** Event (im `MaximegalonService` gibt es sechs
  `publishEvent`-Stellen — create, answer, archive, update, delegate — keine für einen Beitrag),
  `invite` ebenso nicht. Ein Beitrag hebt also `unreadFor` und damit den Badge, löst aber kein
  aktives Signal aus.

  Für ein **Ask** ist das richtig: das Ask hat beim Anlegen gepingt, und die Klärung ist ein Detail
  innerhalb von etwas, worauf schon aufmerksam gemacht wurde. Bei einem **Diskussions-Thread** (§8,
  `POST /inbox/discussions`) ist die Klärung dagegen der *ganze* Inhalt — die erste Zeile pingt, jede
  weitere nicht. Wer Vancetope nicht offen hat, erfährt vom Verlauf nichts.

  Zwei Schranken, zwischen denen die Antwort liegen muss. Gegen eine Route: **der Badge ist die
  Benachrichtigung** — §4 argumentiert, dass er nur Ungelesenes zählt und damit erreichbar null wird;
  ein Beitrag hebt ihn, eine zweite Route wäre Redundanz. Für eine Route: ein Badge ist eine Zahl in
  einer Topbar, und für einen Thread ohne Ask ist er der *einzige* Kanal. Falls je eine kommt, dann
  **nicht** als Ping pro Beitrag — das wäre der Benachrichtigungsstrom, den §9 mit „kein Messenger"
  ausschließt —, sondern einer pro Thread pro Ruhephase („in *X* gibt es Neues"), und die Frage
  „Assignee oder alle `participants`" ist dann mit zu entscheiden.

  **Teilweise entschieden (2026-10-13):** `postMessage` feuert jetzt ein `MaximegalonMessageEvent` —
  aber mit genau **einem** Abnehmer: `TrillianThreadListener`, der die Gesprächsköpfe einer
  MultiHead-Nature weckt (`trillian-engine.md` §6f). Der Empfänger ist eine Maschine, die genau dafür
  da ist — die Messenger-Sorge gilt nicht für sie. Am Notification-Dispatcher ändert das nichts:
  die Frage hier bleibt offen und unangetastet, Menschen werden weiterhin nicht pro Beitrag
  gepingt.

---

*Historie und Herleitung: `planning/archive/maximegalon.md`. Sicht und
Notification-Subsystem: [`user-interaction.md`](user-interaction.md).*
