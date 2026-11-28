# Maximegalon — Inbox-Items werden Threads

Status: **gebaut und im Browser verifiziert** (2026-08-23). Entstanden aus der Frage, wie weit
Vancetope ein Kommunikationswerkzeug ist (siehe §7).

**Die Produkt-Spec ist `specification/public/maximegalon-system.md`**
— was gilt, steht dort. Dieses Dokument ist die Herleitung: welche Entwürfe verworfen wurden und
warum, inklusive der Irrwege.

- **Gebaut:** Rename (§8, Migration `2026-08-23_002`), Datenmodell und Autorisierungs-Split (§2–§5,
  §7a), Badge (§4b), REST, Web-UI.
- **Im Browser gefunden**, was Build und Typecheck durchließen: der `@Field("id")`-Fallstrick (embedded
  `id` wird `_id`, `arrayFilters` matchten lautlos nichts), ein TDZ-Crash beim ersten Öffnen, die
  „neu ab hier"-Linie war per Konstruktion unsichtbar, Fehler waren in der Detailansicht nie sichtbar
  (vorbestehend), und ein abgelehnter Toggle log über seinen Zustand.
- **Offen:** §8a.

## 1. Das Problem

Ein `InboxItem` ist heute ein **einmaliger Austausch**: eine Frage, eine Antwort, fertig. Wer
zurückfragen will, kann es nicht — es gibt keinen Ort dafür. Der Nachfrage-Fall ist aber der
Normalfall, sobald ein Ask nicht trivial ist: „welche der drei Optionen?" — „was ist der
Unterschied zwischen 2 und 3?" — *und dann* die Entscheidung.

Zweitens fehlt eine Zwischenstufe zwischen „fordert Aufmerksamkeit" (`PENDING`) und „erledigt".
Solange ein Item nur einen Status hat, ist jeder Beitrag entweder unsichtbar oder ein neuer Alarm.

## 2. Der Schnitt: Thread = ein Anliegen mit einer Entscheidung

Das heutige `InboxItem` **ist** der Thread. Nicht die erste Message eines Threads.

| | trägt |
|---|---|
| **Thread** | Betreff, Objekt-Referenz, Typ, Criticality, Tags, Teilnehmer, `requiresAction`, `answer`, `assignedToUserId`, `originProcessId`, Status/Lifecycle |
| **Message** | Autor, Text, Zeitpunkt. **Kein** eigener Lifecycle, **keine** eigene Antwort |

Ein Thread trägt **höchstens eine** Entscheidung — Asks (`APPROVAL`, `DECISION`, `FEEDBACK`,
`ORDERING`, `STRUCTURE_EDIT`) genau eine, Outputs (`OUTPUT_*`) keine. Die Messages sind die
**Klärung auf dem Weg dorthin**, nie selbst Entscheidungen.

Der Code stützt das an einer Stelle, die in der Spec nicht steht: `InboxItemDocument` trägt
`effectType`/`effectRef` — ein serverseitiger Effekt, der beim Beantworten läuft (z.B. das Gewähren
eines Permission-Requests), bewusst als typisiertes Feld statt im `payload`, weil „was eine Antwort
ausführt" sicherheitsrelevant ist. Es gibt genau **einen** pro Item. Eine Entscheidung mit Wirkung
ist damit schon heute eine Eigenschaft des Ganzen, nicht eines Beitrags.

Der verworfene Gegenentwurf war, das Item zur *Message* zu machen und `answer`/`requiresAction`/
`originProcessId` an die Message zu hängen, damit ein Thread mehrere Fragen tragen kann. Das ist
falsch, aus zwei Gründen: es zerreißt den Process-Vertrag (ein blockierter Process wartet auf *eine*
Antwort, und bei mehreren Ask-Messages wüsste er nicht, welche seine ist), und es macht aus einem
Anliegen einen Kanal. Taucht während der Klärung eine Nebenfrage auf, ist das ein **neuer Thread**
mit Referenz auf den alten — nicht eine zweite Frage im selben.

### Warum das die Messenger-Frage erledigt

Ein Messenger-Thread ist endlos, weil er ein Kanal ist. Ein Anliegen-Thread **endet**, wenn die
Entscheidung getroffen ist. Der Unterschied ist damit nicht per Regel verboten, sondern im Modell
nicht ausdrückbar — das ist die belastbarere Form der Grenze. Vgl. `planning/centauri-mastodon.md`
§3.3 und §7 hier.

## 3. Was das kostet: fast nichts

Weil der Thread das heutige Item *ist*, bleibt alles Bestehende gültig — `AnswerPayload` mit
3-State-Outcome, der `(originProcessId, status)`-Index, `SteerMessage.InboxAnswer`,
`InboxAnsweredListener`, Criticality/Auto-Answer, die Vogon-Checkpoint-Kopplung. Kein Engine-Pfad
wird angefasst.

`title` und `body` bleiben **am Thread**, sie wandern nicht in eine erste Message: `title` ist die
Headline der Liste (kein Join fürs Listing), `body` ist die Fragestellung, also das Thema und nicht
der erste Beitrag. Ein Thread mit null Messages ist der Normalfall und verhält sich exakt wie ein
Item heute. Die Migration ist damit ein Rename ohne Datenbewegung.

Preis, ausgesprochen: die Detailansicht hat zwei Quellen — Fragestellung oben, Verlauf darunter.
Das ist ohnehin die richtige Darstellung, weil die Frage beim Scrollen nicht verschwinden soll.

### Der Thread wird keine erste Message

Naheliegend wäre, aus jedem Item **zwei** Dinge zu machen: einen Thread plus eine erste Message mit
dem Body. Das ist falsch, weil `body` und `payload` **eine Einheit** sind: ein `DECISION` besteht aus
`body` (Erklärung), `payload.options` (Wahlmöglichkeiten) und `answer` — ein Formular, kein
Diskussionsbeitrag. Wanderte `body` in eine Message, während `payload`/`answer` am Thread bleiben,
wäre die Frage auseinandergerissen; bei `STRUCTURE_EDIT` (Body erklärt, `payload.schema` definiert)
noch deutlicher. Dazu müsste `title` fürs Listing ohnehin am Thread bleiben, und ein `OUTPUT_TEXT`
wäre ein Thread mit genau einer Message, die nie eine Diskussion wird.

Die richtige Formulierung ist stattdessen: **der Thread *ist* der Wurzelknoten des Baums.** Er trägt
Inhalt (`title`/`body`/`payload`), Lese-Zustand und Reactions wie jeder Knoten — und zusätzlich das
Anliegen-Lifecycle (`answer`/`status`/`assignedToUserId`), weil er die Klammer ist. Damit sind
`thread.readBy` (§4) und Reactions am Thread (§3c) keine Sonderfälle, sondern die Eigenschaften des
Wurzelknotens.

Das klärt auch die Baumtiefe: `parentId = null` **ist** die Antwort auf die Fragestellung.
Wurzel-Messages hängen am Body, eine Ebene darunter sind Antworten darauf.

**Keine neue Collection.** Der Verlauf ist ein embedded Array im Thread-Dokument:

```
maximegalon_threads {
    … alles vom heutigen InboxItemDocument …
    readBy:    List<String>        // §4 — wer title+body gelesen hat
    reactions: List<Reaction>      // §3c
    teamId:       String?          // §5 — Zugriffsträger; null = Ableitung über Assignee
    participants: List<String>     // §5 — wer Updates bekommt, togglebar
    unreadFor: List<String>        // §4 — Index für den Badge, ⊆ participants
    messages:  List<Message>
}

Message {
    id, authorUserId, body, createdAt,
    parentId:  String?             // null = Antwort auf die Fragestellung (§3b)
    readBy:    List<String>
    reactions: List<Reaction>      // { key, userIds }
}
```

### Warum embedded, nicht eine zweite Collection

Der tragende Grund ist **Atomarität**: „Message anhängen **und** `unreadFor` aktualisieren" ist über
zwei Collections nicht atomar (oder braucht eine Transaktion) — der Index könnte real driften. Im
einen Dokument ist es ein Update (`$push` + `$addToSet`), Konsistenz gilt per Konstruktion statt per
Reparatur-Lauf.

Dazu passt das Zugriffsmuster, das §3b schon festlegt: alle Messages laden, Baum im Client bauen.
Einzelne Messages einzeln zu lesen war nie das Ziel. Präzedenz gibt es im selben Dokument —
`history` ist bereits ein embedded Array.

`unreadFor` bleibt trotzdem, aber aus einem anderen Grund als bei zwei Collections: nicht gegen
Drift, sondern wegen des **Index**. Die Alternative wäre `messages: {$elemMatch: {readBy: {$ne: me}}}`,
und `$ne` ist nicht index-eingrenzbar — auf einer Query, die bei jedem Page-Mount feuert, wäre das
ein Collection-Scan. `unreadFor ∋ me` ist ein positiver Multikey-Match.

**Drei Auflagen**, ohne die embedded kippt:

1. **Obergrenze für `messages`** (Vorschlag: 500, danach kein Post mehr). Ein unbounded embedded
   Array läuft ins 16-MB-Limit, und ein gesprengtes Dokument ist über die normale API weder lesbar
   noch reparierbar. Bei einem Anliegen-Thread ist die Grenze ohnehin gesund — sie sagt dasselbe wie
   „ein Thread endet".
2. **Das Listing blendet `messages` aus** (`fields().exclude`). `list()` gibt heute volle Dokumente
   zurück; ohne Projektion schleppt jede Inbox-Liste alle Verläufe mit. Das ist der eine Ort, an dem
   embedded teuer wird, wenn man es vergisst.
3. **Eigene Message-Ids** (`ObjectId` im Sub-Dokument) — embedded bekommt kein `_id` vom Server, und
   der Deep-Link auf eine Message (§6) braucht eine.

Updates auf verschachtelte Felder (`readBy`, `reactions` einer bestimmten Message) laufen über
`arrayFilters` (`messages.$[m].readBy`).

## 3a. Drei Zustände auf zwei Ebenen

`answered`, `archived` und `read` sind **drei unabhängige Achsen**, nicht Werte eines Feldes:

| Zustand | Ebene | bedeutet |
|---|---|---|
| `answered` (`status` + `answer` + Effekt) | **Thread** | die Entscheidung ist getroffen — das Anliegen ist inhaltlich erledigt |
| `archived` (`status` + `archivedAt`) | **Thread** | weg vom Schreibtisch — unabhängig davon, ob entschieden wurde |
| `read` (`readBy`) | **Message** (und der Thread-Body als erste lesbare Einheit, §4) | dieser Beitrag ist zur Kenntnis genommen |

Die Unabhängigkeit ist keine Theorie, alle vier Kombinationen treten auf:

- **beantwortet, nicht archiviert** — der Normalfall, bis `inbox.autoArchiveAfterDays` greift.
- **archiviert, nicht beantwortet** — existiert heute schon; der Service-Kommentar zu `unarchive`
  benennt genau diesen Fall („archive of an open ask vs. archive of a resolved item").
- **beantwortet, mit ungelesenen Messages** — jemand kommentiert nach der Entscheidung (§5).
- **vollständig gelesen, unbeantwortet** — „ich habe die Frage gesehen, entscheide aber noch nicht."
  Das ist die Zwischenstufe, die heute fehlt, und der Beweis, dass `read` keine `status`-Ausprägung
  ist: als Status bräuchte es dafür ein `PENDING_READ`.

`InboxItemStatus` bleibt deshalb **unverändert** — kein neuer Enum-Wert.

## 3b. Messages verzweigen

Der Verlauf ist ein **Baum**, keine flache Liste: `parentId` (nullable Message-Id, `null` =
Wurzelebene). Sobald mehr als zwei Menschen klären, verzweigt es von selbst — zwei fragen unabhängig
nach, und in einer flachen Liste verschränken sich die Fäden. „Ich antworte auf *diesen* Punkt" ist
außerdem die normale Bewegung an einem objekt-gebundenen Thread; das ist der Grund, warum es bei
GitHub-Review-Kommentaren trägt.

Drei Begrenzungen, alle bewusst:

- **Tiefe 1 in v1** — man antwortet auf eine Wurzel-Message, Antworten verzweigen nicht weiter. Das
  Schema kann mehr; die Grenze ist Politik, nicht Struktur, und eine Änderung daran ist eine
  UI-Änderung ohne Migration. Grund: das Inbox-Detail sitzt in einem Panel neben dem Cortex-Editor,
  und Tiefe 6 ist auf 400px unlesbar. Dazu der ehrliche Verlust jedes Baums — er zerstört die
  Chronologie, und bei einer Entscheidungsfindung zählt „wie sind wir hierher gekommen".
- **Chronologisch innerhalb einer Ebene**, nie nach Reaktions-Zahl. Score-Sortierung ist die eine
  Reddit-Eigenschaft, die hier nicht hingehört: sie verschiebt, was oben steht, und damit die
  Kausalität der Klärung. (Gleiche Linie wie „Ordnung ist nicht personalisierbar", Centauri §5.2.)
- **Baum im Client bauen.** Ein Anliegen hat 5–50 Messages — alle laden, verschachteln, fertig. Kein
  `$graphLookup`, keine materialized paths.

**`parentId` statt echter Verschachtelung**, obwohl das embedded Dokument (§3) den Baum tragen
könnte: das Array bleibt **flach**, die Struktur ist logisch. Drei Gründe, der erste ist der
tragende:

- **Ein Update-Pfad statt einem pro Ebene.** `readBy` schreiben heißt bei flachem Array immer
  `messages.$[m]` mit `arrayFilters: [{m.id: …}]` — egal, wo die Message logisch hängt. Verschachtelt
  wäre eine Wurzel-Message `messages.$[m].readBy` und eine Antwort
  `messages.$[m].children.$[c].readBy`: zwei Statements, und der Code müsste vorher wissen, auf
  welcher Ebene sie sitzt. Das trifft den heißesten Schreibpfad (jedes Lesen, jede Reaction).
- **Die Tiefe bleibt Politik.** Mit `children` wird sie Struktur — Tiefe 2 erlauben heißt dann neue
  Update-Pfade *und* eine Datenmigration, statt einer UI-Änderung.
- `unreadFor` neu berechnen oder „alles gelesen" setzen ist über ein flaches Array ein Durchlauf,
  über einen Baum eine Rekursion.

Der Gewinn von embedded (Atomarität, §3) bleibt davon unberührt — er hängt am *einen Dokument*, nicht
an der Form des Arrays darin.

`readBy`/`unreadFor` (§4) sind gegen die Struktur gleichgültig und tragen unverändert. Der Baum macht
das Wasserzeichen-Argument sogar noch stärker: in einem Baum ist „linear von oben nach unten" nicht
definiert, ein `lastReadAt` wäre also nicht bloß ungenau, sondern bedeutungslos.

Der Deep-Link auf eine Message (§6) muss den Pfad zu ihr aufklappen — bei Tiefe 1 trivial.

**Kein „Zweig geklärt"-Zustand** (GitHubs *Resolve conversation*). Nützlich, aber es gäbe drei
Lifecycles — Thread, Zweig, Message — und die Entscheidung gehört dem Thread. Ein Zweig ist ein
Klärungspfad, kein Anliegen.

## 3c. Reactions statt Votes

Slack-Form: ein Satz Emoji-Reaktionen pro Message, gespeichert als das `readBy`-Muster — ein Array
von userIds pro Reaktion, das Zuordnung **und** Anzahl in einem Feld liefert.

```
Reaction { key: String, userIds: List<String> }
```

Reactions statt Up/Down-Votes, weil sie **nichts sortieren** (siehe §3b) und mehrdimensional sind —
was bei einer Klärung funktional ist: 👀 „ich bin dran" ist genau das Signal, das man sonst als
Message schreiben müsste, und 👍 beendet einen Nebenfaden ohne Beitrag.

Vier Regeln:

1. **`key` ist ein Shortcode, kein Unicode-Zeichen** (`thumbsup`, nicht `👍`). Sonst sind `👍` und
   `👍🏽` zwei verschiedene Reaktionen. Konkret bei `emoji-picker-element` (liegt schon im Baum, im
   Workbook-Addon für Page-Icons): im `emoji-click`-Detail ist `detail.unicode` der **skin-tone
   angewandte** Wert, `detail.emoji.unicode` der Basis-Wert, und `detail.emoji.shortcodes` ist
   `string[] | undefined` — der Key ist also erster Shortcode, Fallback `detail.emoji.unicode`,
   **nie** `detail.unicode`.
2. **Eine Reaction ist keine Entscheidung.** Ein 👍 auf die Ask beantwortet sie nicht. Sonst gibt es
   zwei Wege zu entscheiden, und einer davon ohne `AnswerPayload`, ohne `effectType`-Ausführung, ohne
   Audit — bei einem Permission-Grant wäre das ein Sicherheitsloch.
3. **Eine Reaction löst kein Unread aus.** Sonst wird der Badge zur Klingel: fünf Zustimmungen, fünf
   Alarme. Reactions sind der bewusst *leise* Kanal — wer laut sein will, schreibt eine Message.
4. **Auch am Thread**, nicht nur an Messages: der Thread-Body ist eine lesbare Einheit (§4), also
   auch eine reagierbare — und die häufigste Reaktion ist die auf die Ask selbst.

Freie Auswahl über den Picker plus eine Schnellauswahl der vier häufigen. Der Picker ist heute
Addon-Dependency, für `vance-face` also neu hinzuzufügen.

## 4. Ungelesen: Wahrheit an der Message, Index am Thread

**Befund zuerst** (geprüft am 2026-08-23): es gibt **kein Read-Konzept** — kein Feld in
`InboxItemDocument`, keines im `InboxItemDto`, keine Route, keine Client-Logik. Der einzige Zustand
ist `status` (`PENDING`/`ANSWERED`/`DISMISSED`/`ARCHIVED`). Was heute die Rolle von „ungelesen"
spielt, ist `PENDING`, und „gelesen" heißt entweder antworten, wegklicken oder archivieren.

Der Badge kommt aus `InboxItemService.countPending(tenantId, userIds)` und liefert zwei Zahlen:
`pending` (alle offenen) und `requiresAction` (die Teilmenge, auf die ein Process wartet — sie färbt
den Badge). Gezählt werden also **schon heute Items, nie Messages**; die Aussage „wie viele Dinge
wollen etwas von mir" bleibt beim Thread-Modell wörtlich dieselbe. Der Kommentar am Store nennt die
Eigenschaft, die dabei nicht verloren gehen darf: *„Cheap by design — the endpoint counts in Mongo
and returns two numbers, no item bodies"* — die Query feuert bei jedem Page-Mount und bei jedem
Tab-Focus, in jedem MPA-Entry.

Genau daran scheitert die naheliegende Lösung. Eine separate `inbox_read_state`-Collection (das
Session-Groups-Muster: per-User-Zeile hält den Zustand) macht aus dem Badge-Count eine Bedingung
über **zwei** Collections — „`PENDING` **oder** ungelesen" ist dann ein `$lookup` auf dem
heißesten Pfad des Systems, und der bestehende Index `tenant_assigned_status_crit_idx` trägt ihn
nicht mehr. Bei den Session-Groups war die umgedrehte Referenz richtig, weil dort niemand in einem
Badge nach „erfüllt A **oder** gehört mir" fragt. Hier tut es jeder Seitenaufruf.

Deshalb liegt die **Wahrheit** an der lesbaren Einheit und der **Index** am Thread:

```
thread.readBy               List<String>   // wer Titel + Body gelesen hat      ← Wahrheit
thread.messages[].readBy    List<String>   // wer diesen Beitrag gelesen hat    ← Wahrheit
thread.unreadFor            List<String>   // wer irgendwo im Thread offen ist  ← Index
```

Formal: `unreadFor` = `{u : u ∉ items.readBy}` ∪ `{u : ∃ Message mit u ∉ message.readBy}`.

Der erste Term ist nicht Zierde. Weil `title`/`body` am Thread bleiben (§3), hat ein frisch
erzeugter Thread **null Messages** — ein Modell, das Ungelesenheit nur aus Messages ableitet, könnte
einen neuen Ask gar nicht als ungelesen führen. Der Thread-Body ist der erste zu lesende Inhalt,
also trägt er seinen eigenen `readBy`. Nebeneffekt: ein Output-Thread ohne Verlauf ist genau dann
erledigt, wenn sein Body gelesen ist.

Der Index ist **ableitbar**, aber vorberechnet, weil die Badge-Query ihn nicht ableiten kann, ohne
zu joinen. Er ist stets eine Teilmenge von `participants` (§5), und geschrieben wird er in denselben
Pfaden wie die Wahrheit: beim Create (Teilnehmer außer dem Erzeuger), beim Message-Post
(`readBy = [autor]`, `$addToSet` auf `unreadFor` für alle anderen Teilnehmer), beim Read (`$addToSet`
auf die betroffenen `readBy`, `$pull` aus `unreadFor`, wenn danach nichts Offenes des Nutzers übrig
ist) sowie bei Einladung und Abbestellen — die vollständige Tabelle steht in §5.

Denormalisierung heißt Drift-Risiko, und das ist hier tragbar, weil der Index **rekonstruierbar**
ist: ein Reparatur-Lauf rechnet `unreadFor` aus den Messages neu. Genau das unterscheidet ihn von
einem Zähler, der nach einer verlorenen Erhöhung für immer falsch bleibt. Mengen-Mitgliedschaft ist
zusätzlich idempotent — doppeltes Markieren ist folgenlos.

Kein `Map<userId, Instant>`: Mongo liest Punkte in Map-Keys als Pfad-Separator, und Logins haben
Punkte (`marvin.acme`). Arrays von Strings haben das Problem nicht.

**Warum pro Message und nicht ein Wasserzeichen pro Thread.** Ein `lastReadAt` wäre für einen linear
von oben nach unten gelesenen Verlauf äquivalent und billiger — es scheitert am Deep-Link auf eine
einzelne Message (§6): wer per Link direkt auf Beitrag 5 springt, hat 3 und 4 nicht gelesen, und ein
Wasserzeichen würde sie stillschweigend als gelesen abhaken.

**Schreib-Aufwand:** ein Thread-Öffnen markiert N Messages, aber nicht mit N Writes — ein
`updateMulti` über `{threadId, _id ∈ [...]}` mit `$addToSet` genügt.

Die **Zahl** neuer Messages pro Thread wird nicht gespeichert. Sie ist nur interessant, wenn der
Thread offen ist, und dann sind die Messages geladen — dann ist sie `readBy`-abzählbar. Der Badge
zählt Threads, nicht Beiträge.

Damit entsteht die fehlende Zwischenstufe: **Status unverändert, aber es gibt Neues.** Ein
Klärungsbeitrag macht den Thread nicht wieder `PENDING` und löst keinen Ask-Alarm aus — er macht ihn
ungelesen.

## 4a. Auto-Read

Gibt es nicht, in keiner Form. Das Nächstliegende ist heute der Bulk-Archive-Dialog (client-seitig
über die sichtbare Liste, per-Typ, Outputs vorausgewählt) und das Auto-Archivieren beim
„zu Dokument befördern".

Die Aufteilung, die ich vorschlage: **wann** gelesen wird, entscheidet der Client (Detail geöffnet,
Verlauf gescrollt, n Sekunden sichtbar) — **dass** gelesen wurde, muss der Server wissen, sonst
zeigt das zweite Gerät einen falschen Badge. Also eine explizite Mutation (`POST …/inbox/{id}/read`
bzw. WS `inbox-read`), die der Client nach eigener Politik schickt. Dieselbe Trennung wie bei
Presence.

Zwei harte Regeln dafür, beide direkt aus der Achsen-Trennung in §3a:

1. **Lesen schließt keinen Ask.** Eine Entscheidung ansehen ist keine Entscheidung: Auto-Read
   schreibt `readBy`/`unreadFor` und lässt `status = PENDING` stehen.
2. **Archivieren fasst den Lese-Zustand nicht an.** Stattdessen schließt die Badge-Query `ARCHIVED`
   aus — Archivieren heißt „nicht auf dem Schreibtisch", nicht „gelesen". Das ist sauberer als
   `unreadFor` zu leeren, und es hat die richtige Nebenwirkung: ein `unarchive` bringt den Thread mit
   seinen tatsächlich ungelesenen Beiträgen zurück, statt sie verloren zu haben.

## 4b. Der Badge zählt nur Ungelesenes — entschieden

```
status != ARCHIVED  AND  unreadFor ∋ me
```

Eine Query, eine Collection, ein Grund. `requiresAction` verschwindet aus der **Bedingung** und
bleibt nur als **Färbung** der ungelesenen Threads (heute schon so gemeint: *„a shared note is worth
showing, not worth alarming"*).

Der Konflikt, der dahinter liegt, und warum er so und nicht anders aufgelöst ist: eine offene
Entscheidung *sollte* eigentlich sichtbar bleiben. Aber genau dann, wenn sie **absichtlich**
zurückgehalten wird — Infos fehlen, der Zeitpunkt ist falsch —, will man sie nicht dauerhaft
angezeigt bekommen. Ein Badge, der nicht auf Null gehen kann, ohne dass man entscheidet, erzieht zum
Wegklicken. Der Nutzer hat den Thread gelesen; dass die Entscheidung offen ist, weiß er.

Damit gilt: **der Badge ist ein Alarm, kein Bestand.** Der Bestand steht in der Inbox-Liste, die
Status-Filter schon hat — offene Asks sind dort jederzeit auffindbar, nur nicht aufdringlich.

Die Konsequenz, die diese Entscheidung tragfähig macht: **Erinnern wird ein Beitrag statt einer
Dauerschleife.** Wer zurück in die Aufmerksamkeit will, schreibt eine Message („brauchen wir noch?")
— das macht den Thread ungelesen und den Badge sichtbar. Das ist explizit, datiert und im Verlauf
nachlesbar, statt ein Zähler, der drei Wochen leuchtet. Ein blockierter Process könnte auf demselben
Weg nach N Tagen selbst nachfassen (nicht v1, aber der Mechanismus wäre vorhanden).

**Folge für die API.** `pending` und `unread` sind **zwei verschiedene Zahlen**, kein Umbenennen:
`pending` ist Bestand („wie viel ist offen"), `unread` ist Alarm („wie viel will Aufmerksamkeit").
Der Badge liest künftig `unread`.

Die eigentliche Falle liegt bei der Färbung, nicht beim Namen: **Zahl und Färbung müssen aus
derselben Grundmenge kommen.** `InboxBadge.vue` färbt heute über `requiresAction`, eine Teilmenge von
`pending`. Bleibt das so, während die Zahl auf `unread` umstellt, färbt der Badge rot, weil irgendwo
eine offene Ask liegt — auch wenn alle ungelesenen Threads harmlose Outputs sind. Die Färbung braucht
also `unreadRequiresAction` (ungelesen **und** offene Ask), nicht das heutige Feld.

`pending` **bleibt** und wandert in den Tooltip. Das ist die passende Stufe zwischen Alarm und
Bestand: die aufdringliche Zahl am Badge ist das Ungelesene, der Bestand steht daneben, sobald man
hinzeigt. Damit behält das Feld einen echten Leser, und niemand muss die Inbox öffnen, um „wie viel
liegt hier eigentlich" zu beantworten.

Der Endpunkt liefert danach drei Zahlen mit je einem Leser:

| Feld | Grundmenge | Leser |
|---|---|---|
| `unread` | ungelesene Threads | die Zahl **im** Badge |
| `unreadRequiresAction` | davon mit offener Ask | die **Färbung** des Badge |
| `pending` | offene Threads (Bestand) | der **Tooltip** |

`InboxBadge.vue` hat für die Tooltip-Zeile schon zwei i18n-Varianten (mit und ohne Zusatzzahl) — die
Struktur trägt, nur die Belegung und die Texte ändern sich.

Mitgenommen wird dabei eine Aufräum-Möglichkeit, die heute fehlt: **Outputs erledigen sich durch
Lesen, Asks nur durch Antworten.** Niemand muss mehr jedes `OUTPUT_TEXT` von Hand wegklicken, damit
der Badge sinkt — Lesen genügt. `DISMISS` bleibt für den Fall „gesehen und ausdrücklich verworfen",
ist aber nicht mehr der einzige Weg, Ruhe zu bekommen.

## 5. Teilnehmer statt eines Zuständigen

Heute hat ein Item `originatorUserId` (immutable) und `assignedToUserId` (mutable). Beide bleiben,
aber sie beantworten künftig nur noch **„wer ist dran"**, nicht mehr „wer sieht das".

`participants` ist ein **explizites Feld**, keine abgeleitete Liste:

```
participants: List<String>     // wer Updates bekommt — und wer den Thread lesen darf
```

Abgeleitet (aus Originator + Assignee + Delegations-Historie + Message-Autoren) trägt es nicht, an
zwei Stellen: ein **Eingeladener** steht in keiner dieser Quellen, und **Abbestellen** wäre unmöglich
— wer einmal eine Message geschrieben hat, bleibt für immer Message-Autor.

Invariante: **`unreadFor ⊆ participants`.** Abbestellen zieht aus beiden, sonst bleibt der Badge
stehen.

### Wie die Liste wächst und schrumpft

| Ereignis | `participants` | `unreadFor` |
|---|---|---|
| Create | Originator + Assignee | Teilnehmer **außer** dem Erzeuger |
| Message-Post | Autor dazu, falls nicht drin | alle Teilnehmer außer dem Autor |
| Delegation | neuer Assignee dazu, alter **bleibt** | neuer Assignee dazu |
| Einladung | Eingeladener dazu | Eingeladener dazu |
| Selbstbeitritt („ich folge dem") | ich dazu | **unverändert** |
| Abbestellen | ich raus | ich raus |

**Einladung erzeugt Unread, Selbstbeitritt nicht.** Eine Einladung ist ein Anstoß von außen — sie
muss auffallen. Wer selbst beitritt, schaut ohnehin gerade hin.

Das Szenario dahinter: Alice fragt Bob (`[alice, bob]`, unread `[bob]`) → Bob antwortet (unread
`[alice]`) → Alice lädt Cecilia ein (`[alice, bob, cecilia]`, unread `[cecilia]`). Ohne explizite
Teilnehmerliste bricht es beim dritten Schritt.

Das repariert außerdem die Delegation: heute verschiebt `InboxDelegateHandler` `assignedToUserId`,
und der Delegierende verliert die Sache aus den Augen. Künftig bleibt er Teilnehmer und sieht die
Entscheidung.

### `teamId` — der Zugriffsträger wird deklariert, nicht abgeleitet

„Delegation ändert Zuständigkeit, nicht Sichtbarkeit" ist heute **nicht wahr**, und `participants`
allein macht es nicht wahr: `isAuthorized` prüft „Assignee **oder Team-Kollege des Assignee**", die
Sichtbarkeit hängt also am *jeweils aktuellen* Assignee. Delegiert Bob (Team X) an Carol (Team Y),
sehen anschließend Team-Y-Leute den Thread und Team-X-Leute nicht mehr — ein Nebeneffekt, den niemand
bestellt hat.

Deshalb ein **explizites** `teamId`, beim Anlegen mitgegeben:

```
teamId: String?      // Zugriffsträger; null = Ableitung über den Assignee (Status quo)
```

Es tritt **daneben**, nicht an die Stelle der Ableitung: bei `teamId == null` gilt weiter die heutige
Regel. Damit sind Bestandsdaten unberührt (§7a) und neue Threads bekommen das vorhersagbare
Verhalten — der Zugriffsträger steht fest, Delegation bewegt nur `assignedToUserId`.

Der Thread hat damit drei Zugriffsquellen, alle explizit und alle additiv:

| Quelle | wer |
|---|---|
| `assignedToUserId` | wer dran ist — und **entscheiden** darf |
| `teamId` | wer zusehen darf, ohne Teilnehmer zu sein |
| `participants` | wer Updates bekommt und beiträgt |

Kein neuer Berechtigter zum Entscheiden: `teamId` und `participants` speisen `maySee`, nicht
`mayDecide` (siehe unten).

### Berechtigung

**Einladen *ist* zustellen** — derselbe Check, den Milliways für seinen `inbox`-Handler schon fährt:
`Resource.InboxItem(tenant, null, empfänger)` + `WRITE`, geprüft bei der Auswahl **und** bei der
Ausführung, damit das Formular niemanden anbietet, dem das Zustellen verweigert würde. Einladen darf
jeder Teilnehmer (er hat selbst Zugriff und trägt die Verantwortung); der `history`-Eintrag hält es
fest, analog zum bestehenden `DELEGATE`.

**Entscheiden bleibt unverändert — das ist die harte Bedingung.** Wer heute antworten darf, darf es
weiterhin; **niemand gewinnt durch Teilnahme Entscheidungsrecht.** Drei Rechte, die vorher eines
waren:

| Recht | wer | Änderung |
|---|---|---|
| **sehen** (Titel, Body, Verlauf) | Assignee, Team-Kollege des Assignee, **oder Teilnehmer** | erweitert (additiv) |
| **beitragen** (Message, Reaction) | dieselben | neu, aber nur additiv |
| **entscheiden** (`answer`, `delegate`, `dismiss`) | Assignee oder Team-Kollege — **wie heute** | **keine** |

Heute steckt beides in *einer* Methode: `InboxAuthz.isAuthorized(tenant, user, assignee)` prüft
„see/touch" zusammen, und dieselbe Regel liegt ein zweites Mal in
`MongoPermissionResolver.inboxAllowed` (R5) — physisch getrennt, weil das Addon nicht von
`vance-brain` abhängen darf. (Das Javadoc an `InboxAuthz` behauptet, der Provider nutze diesen
Helper; das ist nicht der Fall.) Der Eingriff ist deshalb: die bestehende Methode bleibt **Zeile für
Zeile wie sie ist** und heißt künftig, was sie tut (`mayDecide`); daneben kommt `maySee`, das
zusätzlich `participants` akzeptiert.

**`participants` ist eine Objekt-Eigenschaft, keine Permission** — wie `lockedFor` beim
Document-Lock, das auch *neben* der Autorisierung geprüft wird. Damit bleiben `Resource.InboxItem`,
die Permission-SPI und `MongoPermissionResolver.inboxAllowed` **unangetastet**; ein `participants`-Feld
im Resource-Record hätte jeden Resolver getroffen, auch den EE-Governor. Die Prüfung sitzt am
Call-Site: erlaubt, wenn die Permission ja sagt **oder** ich Teilnehmer bin.

Das ist ein Capability-Modell und bewusst so: **Teilnahme wird beim Eintritt geprüft, nicht bei jedem
Zugriff.** Die Einladung selbst geht durch `Resource.InboxItem(tenant, null, eingeladener)` + `WRITE`
— dort fällt die Entscheidung, danach ist sie eine Eigenschaft des Threads.

Zwei weitere Schranken:

1. **Teilnahme ist die Leseberechtigung für den Thread — nicht für das Objekt.** Cecilia sieht
   Titel, Body und Verlauf; der `documentRef` bleibt ein Zeiger, der beim Öffnen am
   Permission-System scheitert, wenn sie kein `READ` auf das Dokument hat. Das ist dieselbe Grenze
   wie bei Milliways: teilen erteilt kein Recht am Geteilten. Wer einlädt, muss wissen, dass er
   **den Thread** öffnet.
2. **Der Assignee kann nicht abbestellen, solange seine Ask offen ist.** Sonst wartet ein Process auf
   jemanden, der sich stillgelegt hat. Wer raus will, delegiert — das ist der vorhandene Weg.

**Nach der Entscheidung** darf weiter geschrieben werden — aber ein Beitrag eröffnet nichts neu
(kein Rücksprung nach `PENDING`). Ohne diese Regel degeneriert der Anliegen-Thread genau hier zum
Kanal. Was danach entschieden werden muss, ist ein neuer Thread.

**Archivieren betrifft den ganzen Thread**, Messages eingeschlossen — es archiviert das Anliegen, und
das Anliegen ist der Thread. Die bestehenden Pfade bleiben damit gültig, auch der Bulk-Archive-Dialog
(client-seitig über die sichtbare Liste, per-Typ) und `unarchive`. Einzige Ergänzung ist Regel 2 aus
§4a.

## 6. Objekt-Referenz und Andockstellen

Der Thread bekommt das Feld, das Milliways schon definiert hat: `ShareSubject` mit
`title`/`link`/`snippet`/`document` und der Invariante „mindestens eines von document/link/snippet".
Der `inbox`-Handler legt heute bereits `payload.documentRef` ab — die Bindung existiert, sie steht
nur untypisiert im `payload` und wird hochgezogen.

Damit ist die Regel *Kommunikation hat immer ein Objekt* nicht mehr ein Vorsatz, sondern Struktur.

Drei Andockstellen, alle brauchen dasselbe: **stabile Ids für Thread und Message** (weshalb
Messages eine eigene Collection sind und nicht ein Array im Thread-Dokument):

- **Chat** — Thread-Panel neben der Session, analog zum `SessionPickerPanel`.
- **Cortex** — ein Tab neben `chat` und `help`: die Threads, deren Objekt dieses Dokument ist.
  `chat` ist die Session mit dem Agenten, der neue Tab die Diskussion zwischen Menschen über *dieses*
  Dokument. Zwei Tabs, zwei verschiedene Dinge — niemand muss überlegen, welcher gemeint ist.
- **Links / Deep-Link** — auf einen Thread oder eine einzelne Message.

WS-Protokoll additiv: `inbox-message-post`, `inbox-message-added` (push), `inbox-read`,
`inbox-invite`, `inbox-follow` (Toggle, beide Richtungen — ein Frame, weil es ein Umschalter ist).
Die bestehenden acht Frames bleiben unverändert.

## 7. Zwei Grenzen, die vorab festgenagelt sind

1. **Teilnehmer sind Vancetope-Accounts.** Hier wird das Thread-Modell zum Messenger durch die
   Hintertür: sobald ein Teilnehmer keinen Account hat, braucht es Identitäts-Mapping, Zustellung
   nach außen und Verlaufshaltung für Fremde. Threads sind die **interne** Kommunikationsschicht;
   nach außen bleibt es bei Ausgang-mit-Grund (Milliways).
2. **Note ≠ Thread.** Am Dokument liegen schon Notes. Grenze: eine Note hat keinen Adressaten und
   keine Antworterwartung (geschrieben für den, der später liest), ein Thread hat beides. Test: eine
   Note wird nicht ungelesen, ein Thread schon. Wenn eine Note jemanden benachrichtigt, war sie ein
   Thread.

## 7a. Für Bestehende ändert sich nichts

Harte Bedingung, nicht Absicht: alles, was heute die Inbox benutzt — Engines, Tools, REST-Clients,
`foot`, andere Subsysteme — läuft unverändert weiter. Konkret unangetastet:

- **Der Antwort-Pfad in Gänze.** `AnswerPayload` mit 3-State-Outcome, `SteerMessage.InboxAnswer`,
  `InboxAnsweredListener`, `(originProcessId, status)`, Criticality/Auto-Answer,
  Vogon-Checkpoint-Kopplung, `InboxEffect`/`effectType`.
- **Entscheidungs-Berechtigung** (§5): dieselbe Regel, dieselben zwei Implementierungen, kein neuer
  Berechtigter.
- **Die Permission-SPI.** `Resource.InboxItem` behält seine Form,
  `MongoPermissionResolver.inboxAllowed` seine Logik — der EE-Governor merkt nichts.
- **Wire-Format und Pfade.** JSON-Feldnamen, Enum-*Werte* (`APPROVAL`, `PENDING`, …), REST-Routen
  unter `/brain/{tenant}/inbox`, die acht WS-Frames. Klassennamen stehen in keinem JSON, ein
  DTO-Rename ist deshalb kein Wire-Break.
- **`inbox_post` und die Engine-Erzeugungspfade.** Ein erzeugter Thread hat null Messages und
  verhält sich exakt wie ein Item heute.
- **`inboxItemId` und `inboxItemType` als Fremdschlüssel.** Die Felder liegen persistiert in
  mindestens vier fremden Strukturen — `PermissionRequestDocument`, Fooks `TicketDocument`, Marvins
  Task-Tree-Knoten (`findByInboxItemId`) und `PendingMessageDocument`/`EngineMessageDocument` über
  `SteerMessage.InboxAnswer`. Der Rename **darf dort nicht hineinreichen**: eine Umbenennung wäre
  eine Migration über fünf Collections und würde Nachrichten brechen, die beim Deploy in der Queue
  liegen. Der Codename betrifft Klassen und Collection — **keine Feldnamen in Fremd-Dokumenten**.

Alles Neue ist additiv: neue Felder am Dokument (alte Clients ignorieren sie), neue WS-Frames, neue
Routen.

**Die eine Ausnahme** ist der Badge (§4b): er zählt künftig Ungelesenes statt aller `PENDING` — eine
bewusst entschiedene Verhaltensänderung an der Oberfläche, keine an der Schnittstelle. Wer den
Count-Endpunkt direkt liest, bekommt zusätzliche Felder und eine geänderte Bedeutung von `pending`
nicht (das Feld behält seine Semantik, siehe §4b) — nur der Badge liest künftig ein anderes.

## 8. Rename + Migration

**Ein Codename für das Subsystem — ja.** Die Konvention im Baum vergibt Namen an Akteure (Ursa
*feuert*, Magrathea *führt aus*, Agrajag *sperrt*, Fook *triagiert*, Megadodo *schreibt auf*) und
lässt Bestände beschreibend heißen (Documents, Settings, Permissions, Kits, Runs). Nach *dieser*
Regel allein wäre ein Thread ein Bestand und bekäme keinen Namen.

Es gibt aber ein zweites, praktisches Kriterium, das die Heuristik schlägt: **ein Codename ist die
Antwort, wenn der richtige beschreibende Name nicht verfügbar ist.** `Thread` ist von
`java.lang.Thread` besetzt — kein Compile-Fehler, aber eine Import- und Lesefalle in einem Baum
voller Lane-Scheduler und Executors; `ThreadService`/`ThreadRepository` sind unbrauchbar. Präzedenz
dafür gibt es zweimal im Haus: **Megadodo** löst `event_log` ab, koexistiert eine Weile damit und
konnte deshalb nicht `EventLog` heißen; **Ursa** heißt nicht `Scheduler`, weil `LaneScheduler` und
Springs `TaskScheduler` den Begriff belegen.

Der Codename löst zusätzlich ein Problem, das ein Präfix nicht löst: er ist **scope-neutral**. Ein
`InboxThread*` würde falsch, sobald der Thread vom Inbox-Objekt zum Projekt-Objekt wird (§8a.1) —
dann müsste ein zweites Mal umbenannt werden. Ein Codename entkoppelt die Namenswahl von der offenen
Scope-Frage.

Der Name ist **Maximegalon** (von der Maximegalon University, dem „Institute of Slowly and Painfully
Working Out the Surprisingly Obvious"): eine **Institution, in der beraten wird**, bis die im
Rückblick offensichtliche Entscheidung dasteht. Das ist ein Klärungs-Thread in einem Satz. Ein Ort,
keine Figur (Figuren sind die Engines), kollisionsfrei in Java, Spring und Mongo, und
`MaximegalonDocument` (19 Zeichen) ist kaum länger als das heutige `InboxItemDocument` (17).

Die Wahl fiel gegen `Stavromula` (Stavromula Beta, Ort des Abschlusses), weil der Abschluss das
**geerbte** Teil ist — `answer`/`status`/`resolvedBy` existieren heute schon. Was hier gebaut wird,
ist der **Verlauf**: Klärung, Teilnehmer, Verzweigung, Ungelesenes. Der Name soll benennen, was das
System ausmacht, nicht was es mitbringt. Dazu wäre Stavromula erzählerisch Agrajags Ort, und Agrajag
ist als Cooldown-Gate belegt — bei Fook/Lunkwill signalisiert Namens-Nähe im Baum inhaltliche Nähe,
hier gäbe es keine.

Ebenfalls verworfen: `Golgafrincham` (Ausschussbeschluss, zu lang), `Bethselamin`; `Vogsphere`
kollidiert mit der Vogon-Engine.

**Der Name trägt System, Package, Collection und Klassen — nicht die Prosa.** Im Text bleibt „Thread"
das genaue Wort; kollidieren tut es nur im Code. Also wie bei Megadodo: das System hat den Namen, die
Sache darin heißt, was sie ist.

### Was umbenannt wird

Die **Entität**, nicht die Sicht. „Inbox" bleibt richtig und unangetastet: `inbox.html`,
`InboxApp.vue`, `/brain/{tenant}/inbox`, die `inbox-*`-WS-Frames — eine Inbox *ist* die Sicht auf
Threads, die mich betreffen (passt zu §8a.1). Das macht den Rename deutlich kleiner, als er klingt.

| heute | danach |
|---|---|
| Collection `inbox_items` | `maximegalon_threads` |
| `InboxItemDocument` | `MaximegalonDocument` |
| `InboxItemRepository` / `-Service` | `MaximegalonRepository` / `-Service` |
| `InboxItemDto` | `MaximegalonDto` |
| `InboxItemType` / `InboxItemStatus` | `MaximegalonType` / `MaximegalonStatus` |
| `InboxItemHistoryEntry` | `MaximegalonHistoryEntry` |
| die fünf `InboxItem*Event` | `Maximegalon*Event` |

**Das Package bleibt `…shared.inbox`** (Revision gegenüber dem ersten Entwurf): `InboxEffect` und
`InboxEffectRegistry` liegen dort und bleiben, wie sie heißen — in einem `maximegalon`-Package wären
sie falsch einsortiert. Das Package beherbergt die Inbox-Domäne, die Entität darin heißt Maximegalon.
Ein Package-Move wäre zusätzliches Risiko ohne Gewinn.

**`InboxMapper` bleibt** ebenfalls: er mappt auch die Request/Response-DTOs der Sicht, nicht nur die
Entität.

`InboxEffect`/`InboxEffectRegistry` und `InboxAuthz` bleiben — der Effekt hängt an der *Antwort* und
die Autorisierung an der *Inbox-Sicht*, beides nicht an der Entität.

Zwei Dinge, die dabei erfahrungsgemäß vergessen werden:

- Die **generierte TS-Datei** wird beim Java-Rename nicht gelöscht (das Plugin überschreibt nur) —
  alte `.ts` manuell entfernen und `index.ts` nachziehen.
- **`foot`** hängt an den Frame-Namen: `InboxItemAddedHandler`, `InboxItemUpdatedHandler`,
  `InboxCommand`, `UiInboxCommand`. Bleiben die Frames gleich (siehe oben), sind es nur
  Klassennamen — aber die Handler-Registrierung ist zu prüfen.

„Inbox" bleibt daneben der Name der **Sicht** (`inbox.html`, `/brain/{tenant}/inbox`, die
`inbox-*`-Frames) — der Codename bezeichnet die Entität und ihren Service, nicht das Fenster.

Die Datenmigration ist danach **klein**, weil kein Dokument aufgeteilt wird (§3): Collection
umbenennen (`renameCollection` nimmt die Indizes mit), dann fünf Felder auf den Bestandszeilen
defaulten — `messages: []`, `reactions: []`, `readBy: []`, `participants: …`, `unreadFor: …`.

`participants` wird aus `originatorUserId` + `assignedToUserId` geseedet (dedupliziert, Leerwerte
weg). Das ist der eine Fall, in dem Ableiten *richtig* ist: für Bestandsdaten gibt es keine andere
Quelle, und Einladungen hat es nie gegeben. Ohne diesen Seed bekäme niemand mehr Updates auf
Altbestände.

**Die eine echte Entscheidung darin: womit wird `unreadFor` geseedet?** Alles leer heißt, der Badge
ist nach dem Deploy auf Null — auch für Asks, die heute leuchten. Vorschlag: `PENDING` →
`unreadFor = [assignedToUserId]`, alles andere leer. Kontinuität schlägt Ruhe; niemand soll nach
einem Update „0" sehen und eine wartende Entscheidung übersehen. `readBy` bleibt in beiden Fällen
leer — ein Bestandsitem als „gelesen" zu behaupten, wäre eine Erfindung.

Reihenfolge: Rename zuerst und **allein** (eigene `SchemaMigration`, keine neuen Felder), erst danach
die Struktur. Zwei Namen für eine Sache ist die Drift, die bei `connectionId`/`editorId` schon
Wartungsschuld ist — aber ein Rename, der gleichzeitig Semantik ändert, ist nicht reviewbar.

## 8a. Bleibt offen

1. **Wird die Inbox eine Abfrage?** Wenn Threads von Dokumenten und Links aus referenzierbar sind,
   ist „Inbox" nur noch eine Sicht: *Threads mit offener Ask oder ungelesenen Messages, die mich
   betreffen.* Das ist die konsequentere Lesart, hat aber keine Folgen fürs Datenmodell mehr — siehe
   §8b.
2. **Notes-Zusammenführung.** §7.2 zieht die Grenze, sagt aber nicht, ob Notes langfristig
   eigenständig bleiben.
3. **Dürfen Chat-Messages einen Thread referenzieren** (statt nur umgekehrt)?
4. **Permissions.** Heute „jeder im Tenant darf delegieren/antworten". Mit Teilnehmerlisten und
   dokument-gebundenen Threads wird das eine echte Frage — `InboxAuthz` existiert, deckt aber den
   Assignee-Fall ab, nicht Teilnehmer-Sichtbarkeit.

## 8b. Kein `projectId` — die Scope-Frage ist keine

Zwischenzeitlich stand hier die Frage, ob ein Thread projekt-gescoped werden muss; ein Item ist heute
tenant-weit und kennt nur `tenantId` + `assignedToUserId`, nirgends im Inbox-Pfad gibt es ein
`projectId`. **Die Frage löst sich auf**, aus zwei Gründen:

- **Ein Thread hat nicht zwangsläufig ein Objekt.** Das Subject verlangt *eines* von
  document/link/snippet — ein Ask von einem Worker hat oft nur Text. „Das Objekt liegt in einem
  Projekt" ist also keine allgemeine Aussage.
- **Wo eines ist, steht das Projekt im Ref.** `documentRef` trägt Projekt und Pfad; die
  Cortex-Query (§6) indexiert darauf. Ein zweites `projectId` am Thread wäre eine zweite Wahrheit —
  dasselbe Drift-Risiko, das bei `unreadFor` bewusst in Kauf genommen wurde, hier aber ohne Gegenwert
  (dort erzwingt es die Badge-Query, hier nichts).

Auch die Löschkaskade ist kein Argument dafür: ein Thread über ein später gelöschtes Dokument bleibt
sinnvoll („damals haben wir X entschieden"), wie eine Mail über eine gelöschte Datei.

Was hinter der Frage wirklich stand, war **Zugriff** — und dafür ist die Antwort `teamId` (§5),
nicht ein Scope.

## 9. Was hier nicht entschieden wird

Der Messenger. Der ist abgelehnt, nicht verschoben (§2, `planning/centauri-mastodon.md` §3.3):
fremder Konversations-Zustand bleibt beim Fremdsystem, weil Vancetope Verlauf nur hält, wo das
Objekt hier lebt.
