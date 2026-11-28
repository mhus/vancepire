# Trillian Nature-A — `adam`

> Die erste Nature mit eigenem Verhalten. Was hier steht, ist adams
> Sache; das Framework, auf dem es sitzt, beschreibt
> `specification/public/trillian-engine.md`.

## 1. Was adam ist

Nature `void` beweist die Architektur und tut sonst nichts: zwei Sessions,
ein Service-Account, Attribute in `engineParams`, die mit den
Process-Zeilen sterben. adam ist die erste Nature, die daraus jemanden
macht.

Drei Dinge unterscheiden ihn, und sie hängen zusammen:

- Er **ist jemand** — Name, Geschlecht, ein Zug Temperament, beim
  Anlegen vergeben (§2).
- Seine Attribute **überleben** die Process-Zeilen, als Dokument, das
  ein Mensch lesen und ändern kann (§3).
- Er **lernt** aus abgeschlossenen Aufgaben, in ein Journal, das er im
  nächsten Prompt wieder liest (§4).

Die Reihenfolge ist keine Willkür: ohne haltbaren Ort kein Journal, ohne
Journal kein Lernen. Was noch aussteht — typisierte Persönlichkeit,
Mode-Switch, Token-Budget — legt sich auf dieselben Hooks und auf
dieselben Dokumente.

**Klassenstruktur.** `TrillianNatureAdam extends TrillianNatureSingleHead`
(die Ein-Kopf-Seite unter `TrillianNatureBase`, Engine-Spec §2),
**nicht** `TrillianNatureVoid`. Nature `void` ist heute exakt die
Ein-Kopf-Seite und nichts weiter, was die Ableitung verlockend macht; sie
würde aber „was jeder Trillian tut" und „was Generation 0 tut" zu einer
Klasse machen, und die erste `void`-Nature-eigene Änderung landete still in
adam. Ein-köpfig ist adam, weil sein Loop die eigene Inbox liest
(`inbox_unread`, §7) — Threads und Arbeit laufen durch denselben Kontext.

**Recipes.** `trillian-adam` (Control, `listed: true` — adam ist eine
bewusste Wahl, kein Default), `trillian-user-adam` (Loop),
`trillian-worker-adam` (Per-Task-Worker), `trillian-adam-reflect`
(internes LightLlm-Profil für §4). Die ersten drei leitet der Bootstrap
aus der Nature-ID ab, niemand tippt sie.

**Account.** `_trillian-adam-<instance>` — die ID steckt als eigener
Namensteil drin, siehe Engine-Spec §2.

## 2. Charakter beim Anlegen

Ein frisch gemünzter adam bekommt beim ersten Bootstrap drei Attribute
vorbelegt: `name` (Vorname aus einer kuratierten A-Liste — A, weil die
Nature adam heißt, das macht die Herkunft ohne Nachschlagen lesbar),
`gender` und `character` (eine Zeile Temperament, formuliert als
Arbeitsweise, nicht als Gefühl — ein Zug, auf den man nicht handeln kann,
ist Dekoration und kostet auf jedem Turn Prompt).

**Die Pools sind ein Dokument, keine Konstante.**
`_vance/trillian/adam-characters.yaml`, gelesen über die gewöhnliche
Cascade — Projekt, dann `_tenant`, dann die gebundelte Kopie im
Classpath. Ein Tenant, der deutsche Namen will, oder ein Test-Projekt
mit absichtlich albernen, ersetzt eine Datei; Java bleibt unberührt.
Dieselbe Begründung, aus der Recipes, Prompts und Manuals Dokumente
sind.

Kein Cache: gelesen wird einmal pro gemünztem Trillian, also selten
genug, dass der Lookup nichts kostet — und eine Änderung wirkt beim
nächsten Trillian statt beim nächsten Neustart. Ein defektes Override
wird wie abwesend behandelt (WARN, gebundelter Fallback); ein Trillian
mit langweiligem Namen ist besser als einer, der nicht angelegt werden
kann.

**Das Geschlecht steht in der Liste, es wird nicht abgeleitet.** Andrea
ist im Deutschen weiblich und im Italienischen männlich, Alex ist beides;
eine Ableitung rät, und Raten ist hier eine kleine vermeidbare Kränkung.

Der Charakter wird beim Generieren **sofort in den Attribut-Store
geschrieben** — sonst bekäme der Account beim nächsten Boot einen anderen
Namen, und eine Identität, die beim Neustart neu gewürfelt wird, ist
keine. Er landet als ganz gewöhnliche Attribute: `//trillian attr set
name …` ändert ihn, wie jedes andere Attribut auch. Ein generierter
Charakter ist ein Startwert, keine Tatsache über den Trillian.

Der Rufname geht über die Nature: `TrillianNature.callName(attributes)`
liefert per Default `"Trillian"` — richtig für jede Nature, die ihre
Instanzen nicht benennt — und adam gibt das `name`-Attribut zurück.
Damit begrüßt die Bootstrap-Nachricht im Control-Chat mit „Ada is
ready …" statt mit einem Klassennamen, und ein `//trillian attr set
name` wirkt dort mit, ohne dass eine zweite Stelle davon erfahren muss.
Der Account-Name steht weiter in derselben Nachricht — er ist das, was
ein Operator braucht, um dem Worker Zugang zu einem weiteren Projekt zu
geben.

Der `name` wird beim **Minten** zusätzlich als `UserDocument.title`
gesetzt, damit die UI „Ada" zeigt statt „Trillian adam-4711". Nur beim
Minten: danach gehört der Titel dem Menschen, und ihn bei jedem Bootstrap
zu überschreiben würde ein Umbenennen rückgängig machen. Namen sind nicht
eindeutig — zwei Adas in einem Projekt sind möglich und harmlos, weil
alles Technische am Account-Namen hängt.


## 3. Attribute, die bleiben

Unter Nature `void` lebt ein Attribut genau so lange wie die Process-Zeilen.
Über einen Archive/Reactivate trägt es nur, weil eigens dafür
geschriebener Code es weiterreicht: `TrillianSessionLifecycleHook` parkt
die Map des ausgehenden Workers auf dem geschlossenen Control-Process,
der nächste Bootstrap liest sie dort. Das ist tragfähig für genau diesen
einen Übergang — nicht als allgemeine Antwort. Der Mensch sieht den Wert
nirgends, kann ihn nicht editieren, und jede weitere Lifetime-Transition
bräuchte ihren eigenen Trage-Code.

**`adam` legt die Map stattdessen als Dokument ab:**
`_vance/trillian/<account>.yaml`, im **Hub des Accounts**
(`_user__trillian-<nature>-<instance>`, Trillian Next-Gen P4).

- **Schlüssel ist der Account-Name** — der einzige Identifier, der
  Archive und Reactivate unverändert übersteht.
- **Ort ist das Home des Trillians**, nicht das Projekt, in dem er
  gestartet wurde: dort liegen auch seine Termine und Ziele, und es geht
  mit ihm, wenn die Control-Session endet (das Hub wird gefegt, siehe
  trillian-engine §9).
- **Es ist ein Dokument**, also in Cortex sichtbar und von Hand
  editierbar. Ein YAML-Header im File erklärt sich selbst; kaputt
  editiert wird es wie abwesend behandelt (WARN, Trillian startet ohne
  Attribute — nicht startet gar nicht).

**Kein zweiter Source-of-Truth.** Zur Laufzeit liest weiterhin
ausschließlich `engineParams`. Das Dokument wird nach *jeder* Änderung
geschrieben und *einmal* gelesen, wenn ein Worker ohne übergebene
Attribute startet. Würde der Prompt pro Turn aus dem Dokument lesen,
lägen zwei Kopien im Spiel.

Zwei Hooks auf `TrillianNature`, beide default no-op — Nature `void` bleibt
damit unverändert ephemer:

| Hook | Wer ruft | Wozu |
|---|---|---|
| `initialAttributes(tenant, project, account)` | `TrillianSessionBootstrapper`, wenn nichts übergeben wurde | Seed für einen frischen Worker-Loop |
| `attributesChanged(worker, attributes)` | `TrillianInternalApi` nach jeder Mutation | Spiegel schreiben |
| `attributesDiscarded(tenant, project, account)` | `TrillianSessionLifecycleHook`, direkt vor der Account-Löschung | Gespeichertes freigeben |

Das Dokument stirbt mit dem **Account**, nicht mit der Session: es ist
nach ihm benannt, Accounts werden nie umbenannt, und ein neuer Trillian
bekommt einen neuen Namen — Liegengebliebenes wäre unlesbar und
unerreichbar zugleich. Beim Archivieren passiert deshalb nichts (ein
Trillian, der mit leerer Datei zurückkommt, ist nicht zurückgekommen);
gelöscht wird an derselben Stelle, an der auch Grants und Account fallen.

`attributesChanged` hängt bewusst am **Mutations-Trichter** in
`TrillianInternalApi`, nicht an den Tools: `user_attr_set` und
`//trillian attr set` teilen sich diese API, und eine Nature, die nur
von einem der beiden erführe, wäre schlimmer als eine, die von keinem
erfährt. Beide Hooks schlucken Fehler — der maßgebliche Write auf
`engineParams` ist zu diesem Zeitpunkt schon passiert, Haltbarkeit ist
kein Grund, ihn scheitern zu lassen.

Was `adam` **noch nicht** tut: ein eigenes Home-Projekt, Reflexion nach
Task-Completion, typisierte Persönlichkeit. Das Dokument ist die
Voraussetzung dafür — eine Nature, die reflektiert, braucht einen
haltbaren Ort für ihr Ergebnis.


## 4. Reflexion nach Task-Abschluss

Gebaut 2026-08-13. Anknüpfungspunkt ist
`TrillianInternalApi.dispatchTaskEvent(...)` — der einzige Trichter für
`task_request` / `task_done` / `task_failed` / `task_needs_input`. Der
Hook `TrillianNature.taskConcluded(worker, taskId, outcome, summary)`
feuert **nur** bei den beiden Abschlüssen: eine gestellte Aufgabe oder
eine Rückfrage ist nichts, worüber sich reflektieren ließe.

Gefeuert wird **nach** dem Dispatch. Dass der Mensch das Ergebnis hört,
ist der Zweck des Aufrufs und darf weder darauf warten noch daran
verloren gehen; scheitert der Dispatch, erfährt die Nature nichts (sonst
stünde im Journal ein Ergebnis, das nie ankam).

**adam** ruft `LightLlmService` mit dem Recipe `trillian-adam-reflect`
(`internal: true`, `default:fast`, Jeltz-Schema-Loop) und übergibt
Task-ID, Ausgang, Ergebnis und den bisherigen Journal-Tail. Das Modell
antwortet `{keep, entry}`; nur bei `keep` wird **eine** Markdown-Zeile an
`_vance/trillian/<account>.journal.md` angehängt. Der Prompt sagt
ausdrücklich, dass Schweigen der Normalfall ist — ein Journal aus
„Task X erledigt"-Zeilen kostet auf jedem späteren Turn Kontext und lehrt
nichts.

**Auch Fehlschläge** werden reflektiert. Dort liegt der Ertrag; ein
Trillian, der nur seine Erfolge durchsieht, lernt nichts.

**Journal ≠ Attribute.** Beide sind Per-Account-Dokumente im selben
Ordner, haben aber verschiedene Eigentümer: Attribute sind, was ein
Mensch konfiguriert hat, das Journal ist, was der Trillian über seine
eigene Arbeit geschlossen hat. Eine gemeinsame Datei ließe den Agenten in
dem schreiben, was dem Menschen gehört, und brächte Hand-Edit und
nächste Reflexion in ein Rennen. Das Journal ist **append-only**: ein
Trillian, der seine Historie umschreiben darf, kann genau den Eintrag
löschen, der ihn vor der Wiederholung bewahrt hätte.

**Rückweg in den Prompt:** adam überschreibt `userPromptAddendum` —
Attribute (aus der Basis) plus ein Block „What you learned earlier",
gedeckelt auf `PROMPT_BUDGET_CHARS` (4.000) und an einer Eintrags-Grenze
geschnitten. Ohne diesen Weg wäre Reflexion Schreiben ohne Leser.

Fail-open durchgehend: ein Reflexions-Call, der scheitert, hängt oder
nichts liefert, hinterlässt einen Trillian, der aus dieser Task nichts
gelernt hat — nie einen, dessen Ergebnis fehlt.

Kosten: ein kleiner LLM-Call pro abgeschlossener Task, synchron im
Reporting-Tool-Call.

**Offen: falsche Einträge korrigieren.** Ein Journal-Eintrag kann sachlich
falsch sein — beim ersten Live-`keep: true` benannte die Notiz eine falsche
Ursache (WRITER-Recht statt Dokument-Lock), weil das Beispiel im Prompt
kopiert wurde. Das Beispiel ist inzwischen ein Platzhalter, aber falsche
Schlüsse bleiben möglich, und ab dem Moment steuert die Notiz jeden
weiteren Turn.

Heute kann **nur der Mensch** das reparieren: das Journal ist ein Dokument,
also Zeile in Cortex löschen. adam hat kein Tool dafür, und ihn darauf
hinzuweisen bewirkt nichts.

Der vorgesehene Weg ist **Korrektur durch Anhängen**, nicht durch Löschen —
ein Eintrag der Form „correction: die frühere Notiz zu X war falsch, die
Ursache war Y". Damit bleibt erhalten, wofür append-only da ist: ein Agent,
der streichen darf, streicht irgendwann den unbequemen Eintrag, und niemand
sieht es. Ein Agent, der korrigiert, hinterlässt beides, und die Korrektur
ist selbst eine Information. Nötig dafür: eine Konvention „spätere Korrektur
schlägt frühere Notiz" im Prompt und, wenn die Datei ans Budget stößt, eine
Verdichtung. Beides noch nicht gebaut.

## 5. Worker-Episoden und Kontinuität

adam ist als **User** konzipiert, und das entscheidet, wo Erinnerung
liegt. Ein Mensch bekommt kein neues Gedächtnis pro Aufgabe — aber wenn
er sich an eine Aufgabe setzt, macht er die Arbeit selbst neu: er öffnet
die Dateien wieder. Was er mitbringt, ist Wissen, nicht der Zustand der
letzten Sitzung.

Daraus folgen drei Schichten, die vorher vermischt waren:

| Schicht | Wo sie lebt | Beispiel |
|---|---|---|
| **Dauerhaftes Wissen** über das Projekt | Journal (§4) | „reports/ ist für AI gesperrt" |
| **Arbeitserinnerung** der Sitzung | Transkript des Loops + Compaction | „Das Inventar liegt in reports/inventory.md, acht Dokumente" |
| **Fokus** auf eine Aufgabe | Worker-Episode | ein Auftrag, ein Ergebnis, Ende |

Die Kontinuität gehört damit in den **Loop**, nicht in den Worker. Ein
themen-klebriger Worker, der über mehrere Aufgaben lebt, legte die
Erinnerung in die Episode statt in die Person — und trüge das Scheitern
an Aufgabe A in Aufgabe B, worauf Modelle ankern. Deshalb bleibt es bei
**einem Worker pro Auftrag**.

Zwei Konsequenzen sind daraus gebaut:

**Der Loop gibt mit, was er weiß.** Vor dem Spawnen gehört in den
Auftragstext, was bereits feststeht — wo etwas liegt, wie das Projekt
aufgebaut ist, was ein früherer Worker fand, was blockiert ist. Sonst
verbringt der Worker seine ersten Turns mit Wiederentdecken. Fakten,
keine Eindrücke: weitergegeben wird das Festgestellte, nicht der Schluss
daraus.

**Eine Rückfrage beendet keine Episode.** Ein Worker, der etwas wissen
musste, rief `trillian_done` und war zu; der Loop meldete
`task_needs_input`, und die Antwort erzeugte einen **neuen**, kalten
Worker, der alles wiederholte. Ein unterbrochener Mensch fängt auch nicht
bei null an.

Der erste Versuch war eine Prompt-Anweisung: *frage als reinen Text und
rufe kein Tool auf* — ein Natural Stop parkt den Prozess, ein
terminierendes Tool schließt ihn. Im ersten Live-Lauf stellte der Worker
seine Frage trotzdem über `trillian_done` und beendete sich selbst; die
Antwort konnte ihn nie erreichen, seine Vorarbeit war weg.

**Das war kein Ungehorsam.** In einer Tool-Calling-Schleife konkurriert
„beende den Turn, indem du nichts aufrufst" mit jedem Werkzeug der Liste
und verliert. Das Modell nahm das einzige Tool mit der Form „etwas
zurückgeben" und schrieb seine Frage in ein Feld namens `summary`.
Dieselbe Begründung steht in Arthurs strukturierten Aktionen: Text und
ein Abschluss-Tool sind zwei Slots, die sich in die Quere kommen.

**Fragen bekommt deshalb ein eigenes Werkzeug.** `trillian_ask` liefert
Frankies `_terminate` wie `trillian_done` — die Schleife endet in beiden
Fällen —, aber die **Konsequenz** unterscheidet sich: `TrillianWorkerEngine`
(eine Ableitung von Frankie) parkt den Worker auf IDLE, statt ihn zu
schließen. Er behält seinen Kontext, `process_steer` trägt die Antwort
hinein, und er macht dort weiter, wo er aufgehört hat. Neu gespawnt wird
nur, wenn er verschwunden oder CLOSED ist.

**Frankie selbst bleibt unverändert.** Es exponiert genau eine Naht —
`onWorkerTerminate` —, die sagt, was eine Terminierung für einen Worker
bedeutet; Frankies Antwort darauf ist unverändert „schließen". Das
Protokoll, der Loop, die Tools, das Wallclock-Netz gehören weiter ihm.
Die Wahl des Modells ist damit eine zwischen zwei benannten Werkzeugen
statt eine zwischen einem Werkzeug und einer Unterlassung.

**Bewusst nicht gebaut:** themen-klebrige Worker mit TTL. Sie bräuchten
eine Themenkennung, eine Verfallsregel und eine Antwort auf
Kontext-Bleed, und die Entscheidung „gleiches Thema?" träfe pro Aufgabe
ein Modell. Vor dem Bau wären zwei Zahlen zu messen: wie oft eine
Aufgabe derselben Sache folgt, und welcher Anteil der Worker-Turns
Wiederentdeckung ist (`tool_usage_stats` pro Recipe). Liegt das erste
unter einem Drittel, ist der Mechanismus teuer für einen Randfall.

## 6. Zeitschranke der Worker

`trillian-worker-adam` setzt `params.maxWallclockMinutes: 20` und
verengt damit Frankies globale 60 Minuten. Eine Trillian-Aufgabe ist ein
begrenzter Botengang — auflisten, lesen, schreiben, melden; zwanzig
Minuten in **einem** ununterbrochenen Turn heißen, dass er sich dreht,
nicht dass er arbeitet. Überschreitung setzt `BLOCKED`, was der Loop als
terminales Event liest und an Control weitergeben kann — er hängt also
nicht, er bekommt eine Absage.

Das Budget gilt **pro Turn**, nicht pro Prozess-Lebenszeit. Ein Worker,
der auf eine Antwort wartet (§5), verbrennt nichts und startet nach dem
`process_steer` mit vollem Budget. Ohne diese Auslegung hätten sich
Zeitschranke und Frage-Pause gegenseitig aufgehoben.

## 7. Selbst-Check: der Weckruf

Ein Trillian, der nur reagiert, ist ein Postfach mit Meinung. Damit er
bemerkt, was ihm niemand hinschiebt — ein Worker, der auf eine
unbeantwortete Frage wartet, ein Versprechen, das er gegeben hat —,
weckt er sich selbst.

**Nur in Stille.** Solange er arbeitet, ist nichts armiert: ein laufender
Per-Task-Worker meldet sich von selbst, und ein Timer daneben wäre ein
zweiter Wecker für denselben Termin. Die Uhr misst also **Schweigen**,
nicht Zeit seit dem letzten Turn — ein beschäftigter Trillian wird nie
von ihr geweckt.

**Außer wenn das Schweigen das Problem ist.** Ein Worker, der IDLE auf
eine Frage wartet, ist genau der Fall, der nie ein Event erzeugt. Das ist
nicht „unterwegs", das ist hängend, und es ist der erste Grund, aus dem
ein Weckruf sich lohnt.

**Kadenz** 10 → 20 → 40 → 60 Minuten, nachts (20–8 Uhr) mindestens 120,
zurückgesetzt auf die erste Stufe, sobald etwas Echtes passiert.
Andernfalls bliebe ein Trillian, der über eine ruhige Nacht auf die
Zwei-Stunden-Stufe gerutscht ist, dort auch durch den nächsten
geschäftigen Nachmittag.

**Pro Trillian einstellbar** (seit 2026-10-14): Trillians brauchen
unterschiedlich viel Aufmerksamkeit. Die Leiter und das Nachtminimum sind
Settings, aufgelöst über die User/Projekt-Kaskade (`_tenant` als Default,
darüber der Account und sein Hub-Projekt `_user_<trillian>`):

| Setting | Default | Bedeutung |
|---|---|---|
| `trillian.wakeup.ladder` | `10,20,40,60` | Minuten pro ruhiger Runde, kommagetrennt |
| `trillian.wakeup.night-minutes` | `120` | Mindestabstand nachts |

Ein aufmerksamer Trillian bekommt z. B. `5,10,20`, ein ruhiger
`30,60,120`. Ein ungültiger Wert (leer, nicht numerisch, ≤ 0) fällt mit WARN
auf den Default zurück — ein Trillian, der nie wieder aufwacht, wäre
schlimmer als einer im Standardtakt. Leere Weckrufe kosten weiter nur eine
Abfrage (siehe unten), eine kürzere Leiter also fast nichts.

**Geweckt statt gepollt, wenn jemand schreibt.** Ein Beitrag in einem
Gespräch mit diesem Trillian macht seinen Selbst-Check **sofort fällig**
(`TrillianWakeupService.wakeNow`, aus dem `TrillianThreadListener`) und
setzt die Leiter zurück; der nächste Heartbeat-Takt (60 s) liefert ihn, der
ungelesene Thread ist der Befund. Eine Gegenstelle wartet also etwa eine
Minute, nicht bis zu einer Stunde — und die Leiter bleibt, wofür sie da
ist: bemerken, was niemand meldet.

**Genaue Zeiten sind egal**, und diese Toleranz ist der Grund, warum das
Ganze aus einer Abfrage besteht und ohne Scheduler-Zustand auskommt:
`TrillianHeartbeatTick` scannt in grobem Takt, holt verpasste Runden nie
nach und lässt Drift zu. Der Fälligkeitszeitpunkt steht in
`engineParamOverrides` auf dem Loop-Prozess — ein Brain-Neustart nimmt
den Fahrplan also wieder auf, statt ihn zu vergessen.

**Der Home-Pod des Hubs weckt.** Der Loop lebt im Hub des Accounts, und
der Hub hat einen Home-Pod (trillian-engine §10b); der Tick weckt nur die
Loops in Hubs, die sein Pod hält — drei Pods geben einem Trillian also
einen Turn pro Termin, nicht drei. Ein **Turn-Lease** hält den Loop
zusätzlich clusterweit auf einem Turn (trillian-engine §4.2).

**Ob überhaupt geweckt wird, entscheidet die Nature** — vor jedem Turn,
in Java. `TrillianNature.selfCheckFindings(loop)` liefert, was sich nicht
von selbst auflöst; eine **leere Liste verwirft den Weckruf** und
armiert neu. Damit kostet ein untätiger Trillian eine Abfrage und keinen
Token, und ein Turn entsteht nur, wenn es etwas zu entscheiden gibt. Das
ist auch der Grund, warum ein Selbst-Standby (Sich-selbst-Archivieren)
nicht gebaut wurde: die Kostenbegründung dafür ist damit weg.

**adam nimmt `[bored]` an** (`acceptsBoredFindings() = true`, A5): nach
einer Stunde Stille und mit stehenden Zielen in
`_vance/trillian/goals.yaml` im Hub trägt der Self-Check eine
`[bored]`-Zeile, und adam gibt bewusst einen Turn für einen kleinen
Schritt aus. Das ist die einzige Ausnahme vom Empty-Discard und deshalb
opt-in pro Nature — `void` bleibt rein reaktiv. Termine (`[schedule_due]`)
feuern für jede Nature, unabhängig von der Leiter (trillian-engine §6c).

adam leitet seine Befunde aus **Zuständen** ab, nicht aus Notizen, die
jemand rechtzeitig hätte schreiben müssen — aus Prozess-Status, und aus
dem Ungelesen-Index seines eigenen Posteingangs:

| Kind | Lage | Was der Loop tun soll |
|---|---|---|
| `worker_waiting` | Worker IDLE nach einer Frage | bei Control nachhaken; Antwort per `process_steer` in **denselben** Worker |
| `worker_blocked` | Safety-Net hat gestoppt, Kontext intakt | Transkript lesen: Fortschritt → fortsetzen, Wiederholung → melden |
| `worker_silent` | RUNNING, aber 45 min ohne Regung | an Control melden statt weiter zu warten |
| `inbox_unread` | ungelesener [Maximegalon](maximegalon-system.md)-Thread für sein Konto | mit `thread_get` lesen; antworten, quittieren, abgeben oder austragen (§7.2a) |

Nature `void` liefert nichts und wacht deshalb nie auf — richtig für eine
Baseline, die rein reaktiv sein soll.

### 7.0 Der Posteingang ist der einzige Befund, den jemand *schreibt*

Die drei Worker-Befunde leitet adam aus Prozess-Zuständen ab: der Worker
parkt sich selbst. Ein Thread landet, weil ein Mensch oder ein Agent ihn
dorthin gelegt hat — und ohne diesen Befund bemerkt der Loop das nie. Die
einzige andere Adresse ist Controls Chat, also genau der Kanal, den ein
Mensch benutzt, wenn er *davor sitzt*; für den Fall, dass er es nicht tut,
gab es keinen.

Die Menge ist dieselbe wie hinter dem Badge (`unreadFor`, nicht
archiviert) — bewusst über eine Methode, die neben `countBadge` steht:
zwei Antworten auf „was ist für mich ungelesen" könnten auseinanderlaufen.
Sortiert wird **älteste zuerst**, anders als bei jeder anderen Liste dort:
der Leser ist ein Agent, der eine Warteschlange abarbeitet, und die
arbeitet man von vorn ab. Gedeckelt auf fünf pro Runde; ein Rückstand von
vierzig Threads ist nicht vierzig Gründe aufzuwachen, sondern einer.

### 7.1 Gemeldet heißt gelesen — und zwar per Code

**Der `inbox_unread`-Befund ist der einzige, dessen Zustellung nicht
Buchhaltung ist, sondern die Abbruchbedingung.** Ein ungelesener Thread
bleibt ungelesen, bis ihn jemand markiert. Ein Selbst-Check, der ihn nur
meldet, produziert in der nächsten Runde denselben Befund, und in der
übernächsten wieder — ein Trillian, der für immer von derselben Nachricht
geweckt wird.

Deshalb markiert `selfCheckDelivered` ihn **in Java** als gelesen. Dem
Modell zu überlassen, wäre die falsche Stelle: ein vergessener Tool-Call
wäre dann kein vergessener Tool-Call, sondern eine Endlosschleife.

Und deshalb steht es in `selfCheckDelivered` und nicht im Sammeln — aus
demselben Grund, aus dem der Hook überhaupt existiert (§7): eine fällige
Runde, die in keinem Weckruf endet, darf nichts als gelesen markiert
haben. Der Thread wäre sonst lautlos verschluckt, und das ist der einzige
Fehlerfall, der schlimmer ist als Wiederholen.

`markRead` fasst den **Status nicht an**. Eine Entscheidung, die dem
Trillian zugewiesen ist, bleibt offen und wartet weiter auf den, der sie
zu treffen hat — Ansehen ist nicht Beantworten (`maximegalon-system.md`
§3a).

### 7.2 Der Griff, nicht der Text

Der Befund trägt Handle, Absender, Titel und ob eine Antwort erwartet wird
— nicht den Text. Das Listing projiziert die Beiträge ohnehin heraus, und
ein Auszug des Auszugs wäre das Schlechteste von beidem: lang genug, um
jede stille Runde Token zu kosten, kurz genug, dass der Loop aus einem
Fragment antwortet. Er bekommt den Griff und liest, wenn es ihn angeht.

Dafür braucht der Loop Werkzeuge — und die hängen **am Recipe, nicht an
der Engine**: `trillian-user-adam.yaml` bringt per `allowedToolsAdd` die
`thread_*`-Familie mit, `trillian-user-void.yaml` nicht. Das ist keine
Kosmetik: void bekommt den `inbox_unread`-Befund nie, ein Manifest voller
Thread-Tools wäre für void eine Oberfläche, von der ihm niemand erzählt.
Aus demselben Grund steht der Prompt-Abschnitt „Your inbox" als
`promptPrefix` im adam-Recipe (Modus `APPEND`) und nicht in
`trillian-user-prompt.md`. **Faustregel: was aus einem Nature-Befund
folgt, gehört ins Nature-Recipe.**

### 7.2a Kontrolle über das eigene Thread-Leben

Geweckt zu werden hat eine Kehrseite: wer `WRITE` auf die Inbox dieses
Kontos hat, kann den Trillian in einen Thread einladen, und ab dann ist
jeder Beitrag darin ein Weckgrund. Ohne Ausstieg wäre eine Einladung eine
Einbahnstraße. Der Satz an Werkzeugen ist deshalb bewusst als Ganzes
geschnitten:

| Tool | Wofür | Schranke |
|---|---|---|
| `thread_get` | den Thread lesen, den der Befund nur benennt | `maySee` |
| `thread_message_add` | dort antworten, wo gefragt wurde | `maySee`; **schließt keine Ask** |
| `thread_react` | die leise Quittung — „gesehen, nichts nötig" | `maySee`; sechs erlaubte Keys |
| `thread_invite` | jemanden dazuholen, der gebraucht wird | `WRITE` auf **dessen** Inbox |
| `thread_leave` | sich selbst austragen | nur sich selbst; Assignee einer offenen Ask wird abgelehnt |
| `thread_delegate` | die Ask an einen Menschen abgeben | `mayDecide` + `WRITE` auf die Ziel-Inbox |

Drei Punkte, an denen die Auswahl hängt:

**`thread_leave` trägt nur einen selbst aus.** Jemand *anderen* zu
entfernen ist eine andere Frage — sie entscheidet, wer im Raum ist,
verlangt `mayDecide` und gehört dem, der die Sache führt. Der Weg
existiert über REST und ist bewusst **kein** Tool: ein Agent, der einen
Menschen mit einem Aufruf aus einer Diskussion wirft, ist keine Bewegung,
die er machen können soll.

**`thread_delegate` musste mit.** Der Service lehnt das Austragen des
Assignees einer offenen Ask ab und verweist im Fehlertext ausdrücklich auf
Delegieren. Ohne das Tool liefe der Loop bei genau den Threads, die ihn am
meisten stören, in einen 409 ohne Zug.

**`thread_react` hat eine Whitelist von sechs Shortcodes**
(`eyes`, `thumbsup`, `white_check_mark`, `question`, `warning`,
`hourglass`) — keine Stilfrage, sondern eine Bedeutungsschranke: der Wert
eines wortlosen Signals liegt darin, dass alle es gleich lesen. Ein freies
Feld ließe ein Modell auf dem einzigen Kanal ohne Worte ein privates
Vokabular erfinden. Und dazu die Prompt-Regel, weil das Tool die billigste
Handlung im ganzen Inventar ist: **eine Reaktion ist eine Quittung, kein
Ergebnis** — sie ist nur dann die ganze Antwort, wenn es nichts zu tun
gab. Ihr Nutzen ist echt: der Lesezustand ist personenbezogen und für
andere unsichtbar, ohne Reaktion kann der Absender „angesehen, alles gut"
nicht von „nie angekommen" unterscheiden.

### 7.3 „Du redest nicht mit dem Menschen" heißt: nicht im Chat

Die Prompt-Regel stand absolut da („You don't reply to the human") und
war es nie: gemeint ist der **Chat**, und der gehört Control. Ein Thread
ist etwas anderes — er ist an *dieses Konto* adressiert, wartet auf eine
geschriebene Antwort, und niemand sonst kann sie geben. Eine Antwort über
Control käme an einer anderen Stelle heraus als die Frage gestellt wurde.

Die Regel ist deshalb umformuliert statt aufgeweicht — und zwar in zwei
Teilen, entlang derselben Naht wie die Tools: im **Engine-Prompt** steht
nur noch „kein Chat, nie" (gilt für beide Naturen), die Ausnahme steht im
**adam-Recipe**. Ein void-Loop bekommt so keine Zeile über Threads zu
lesen, die er nicht hat. Und die Rückfallkante bleibt stehen — sobald es
um eine laufende Aufgabe geht oder eine menschliche Entscheidung nötig
ist, meldet der Loop an Control. Ein Beitrag im Thread ist **kein Ersatz**
für `task_needs_input`.

Das ist auch keine Hintertür zum Entscheiden: `thread_message_add`
**schließt keine Ask** — sie bleibt offen, bis ein Mensch sie beantwortet,
und es gibt kein Tool, das ihm das abnimmt (`maximegalon-system.md`,
„Kein Antwort-Tool"). Der Loop kann beitragen, nicht bestimmen.

Zwei Nebenwirkungen, die stimmen: sein eigener Beitrag macht den Thread
für die **anderen** Teilnehmer ungelesen (das ist die Zustellung) und für
ihn selbst nicht — er weckt sich also nicht mit seiner eigenen Antwort.

**Der `blocked`-Fall trägt das eine Urteil, das das Modell nicht jede
Runde neu fällen darf.** Fortsetzen ist richtig, wenn der Worker
vorankam, und falsch, wenn er sich dreht; das sieht nur, wer ins
Transkript schaut. Aber ein Modell, das viermal „noch ein Versuch?"
gefragt wird, sagt viermal ja. Deshalb zählt Java, wie oft ein Worker als
blockiert gemeldet wurde, und ab der dritten Runde sagt der Befund
ausdrücklich, ihn **nicht** fortzusetzen. Gezählt wird beim Melden, nicht
beim Fortsetzen — Fortsetzen ist eine Modellentscheidung, und darauf darf
die Schranke sich nicht stützen.

Was die Befunde **nicht** sehen: ein Versprechen aus der Unterhaltung,
ein „ich schaue Freitag nochmal". Das braucht eine geschriebene Liste
offener Fäden und ist noch nicht gebaut. Erst das Ableitbare, dann das
Aufgeschriebene — die Prozess-Zustände decken den häufigsten Fall und
können an keiner Stelle daran scheitern, dass jemand vergessen hat,
etwas zu notieren.

Das Frame heißt `<self-check>`, listet die Befunde und trägt keine
`taskId`, damit `task_complete` gar nichts zu beantworten hat. Bleibt
nach dem Hinsehen nichts zu tun, **endet der Turn ohne Tool-Call und ohne
Nachricht an Control**.

### 7.1 Ein geglückter Weckruf landet in Megadodo

Ein Trillian, der um vier Uhr morgens anfängt zu arbeiten, hinterlässt
sonst nichts, woraus sich das *Warum* rekonstruieren ließe: die Leiter
lebt in `engineParamOverrides` und wird beim nächsten Armieren
überschrieben, und der `<self-check>`-Befehl wird von dem Turn verbraucht,
den er auslöst. Deshalb schreibt `TrillianHeartbeatTick` eine Zeile in den
[Megadodo-Feed](megadodo-system.md) — `trillian.wakeup`, `SINGLE`,
`refType: PROCESS`, `refId` = Loop-Prozess, `actor` = das
`_trillian-*`-Dienstkonto, `traceId` = der Idempotency-Key, den der Befehl
ohnehin trägt. Die Nachricht führt die Befunde mit, denn genau die sind
der Grund.

**Nur der geglückte Weckruf.** Die stille Runde — fällig, Nature findet
nichts, neu armiert — ist der Normalfall und läuft stündlich pro Loop für
immer; eine Zeile dafür würde die Zeilen begraben, die etwas bedeuten.
Ein Weckruf, dessen Queue-Append fehlschlägt, schreibt ebenfalls nichts:
gemeldet wird, was passiert ist.

Der Schreibvorgang sitzt aus demselben Grund neben `selfCheckDelivered`
und nicht in `wake()` — ein Feed-Fehler darf einen Weckruf, der gelandet
ist, nicht als gescheitert erscheinen lassen.

## 8. Wiederholen, Nachsehen, Aufgeben

Dieselbe Entscheidung kommt in diesem System an vier Stellen vor, und wir
haben sie viermal einzeln beantwortet. Sie lautet: *etwas hat nicht
geklappt oder steht aus — versuche ich es nochmal, sehe ich nach, oder
lasse ich es?*

Menschen treffen sie den ganzen Tag, und die drei Arten, sie falsch zu
treffen, sind im Berufsleben mit Vorwürfen belegt:

- **nicht nochmal versucht** → „du arbeitest nicht selbstständig"
- **immer wieder dasselbe versucht** → „du merkst nicht, dass es nicht geht"
- **nochmal versucht, aber zu teuer** → „du hast Ressourcen verbrannt"

Alle drei sind vermeidbar, wenn man die Frage in vier zerlegt und sie in
dieser Reihenfolge stellt.

### 8.1 Darf ich überhaupt wiederholen?

Die Unterscheidung ist **transient vs. permanent**, wie sie die
Zuverlässigkeitsforschung führt (Avižienis u.a., Taxonomie verlässlicher
Systeme). Einen vorübergehenden Fehler zu wiederholen ist rational, einen
dauerhaften zu wiederholen ist der zweite Vorwurf: gleiche Handlung,
gleiche Welt, andere Erwartung.

Übersetzt: ein **Zustand** kann sich geändert haben (ein Lock, eine
fehlende Datei, ein belegter Port), eine **Entscheidung** nicht — sie
bleibt offen, bis ein Mensch sie trifft. Nur der Zustand rechtfertigt
einen zweiten Versuch.

Wer das weiß, ist der Handelnde im Moment des Scheiterns. Deshalb gehört
die Angabe an die Quelle und nicht in eine spätere Rekonstruktion aus dem
Fehlertext.

### 8.2 Wann, und in welchen Abständen?

Ob gleichmäßige oder wachsende Abstände richtig sind, hängt daran, **wie
die Wartezeit verteilt ist**. Bei gedächtnislosen Ereignissen ist
gleichmäßiges Nachsehen optimal. Menschliche Antwortzeiten sind aber
stoßweise und schwer-schwänzig (Barabási u.a. zur Dynamik menschlicher
Aktivität): wer eine Stunde nicht geantwortet hat, antwortet mit höherer
Wahrscheinlichkeit erst in vielen Stunden als in der nächsten Minute.

Daraus folgt **exponentielles Backoff** — nicht als geborgte
Netzwerk-Konvention, sondern als richtige Antwort auf diese Verteilung.
Aus derselben Ecke kommt **Jitter**: sobald mehrere Agenten dieselbe
Ressource oder denselben Menschen abfragen, müssen die Abstände gestreut
werden, sonst laufen sie synchron.

### 8.3 Selbst nachsehen oder den Menschen fragen?

Die teuerste der vier Fragen, und die mit der klarsten Vorlage: Horvitz,
*Principles of Mixed-Initiative User Interfaces* (1999). Der Kern ist,
dass **Unterbrechen eine eigene, teure Währung ist** — nicht bloß ein
weiterer Schritt —, und dass ein Agent den erwarteten Nutzen gegen diese
Kosten hält. Dahinter steht der Wert-der-Information aus der
Entscheidungstheorie (Howard): lohnt die Prüfung, gemessen an dem, was
sie kostet und was sie verrät?

Praktische Ordnung: **erst billig selbst prüfen, dann teuer stören.** Der
erste Vorwurf oben ist die Kostenseite davon — eine Unterbrechung, die
eine Zwei-Sekunden-Prüfung erspart hätte, ist verschwendete
Aufmerksamkeit.

### 8.4 Wann aufhören?

**Circuit Breaker** (Nygard) mit drei Zuständen: geschlossen (handeln),
offen (nicht mehr versuchen), halb-offen (ein Probeversuch nach einer
Wartezeit). Formaler ist es optimales Stoppen — Weitzmans *Pandora's
box*: jede Prüfung kostet bekannt viel, der Ertrag ist unsicher, und es
gibt eine Schwelle, ab der man nicht mehr öffnet.

### 8.5 Die vier Stellen, an denen wir das schon beantwortet haben

| Stelle | 8.1 transient? | 8.2 Abstand | 8.3 selbst oder fragen | 8.4 aufhören |
|---|---|---|---|---|
| Weckruf-Kadenz (§7) | — | 10/20/40/60 ±20% Jitter, nachts 120 | — | nie (Reset bei Aktivität) |
| `BLOCKED`-Worker (§7) | Safety-Net heißt „dreht sich" | an die Kadenz gekoppelt | Loop liest Transkript, entscheidet | nach 3 Runden **gestoppt** — kein halb-offen |
| Veraltete Journal-Notiz (§4) | Zustand vs. Funktionsweise | bei Gebrauch | billig prüfen vor dem Ablehnen | Eintrag streichen |
| Geparkter Worker (§5) | `blocker: state\|decision` beim Fragen | Kadenz | Zustand: erst selbst prüfen; Entscheidung: sofort fragen | nach 3 Prüfungen offen, nach 2 h **halb-offen** (eine Probe) |

**Jitter** (2026-08-14): die Leiter ist deterministisch, also wachen
Trillians, die in derselben Sekunde armiert wurden, für immer in
derselben Sekunde auf — und wer drei davon hat, bekommt drei Stupser
gleichzeitig. Die Abstände streuen jetzt um ±20%. Bewusst nicht das
volle Jitter der Netzwerk-Retries (Gleichverteilung über das ganze
Intervall): hier geht es nicht um einen überlasteten Server, sondern um
einen Rhythmus, der erkennbar bleiben soll. „Etwa alle zwanzig Minuten"
übersteht ±20% und übersteht nicht „irgendwann in den nächsten zwanzig
Minuten".

**Halb-offen — aber nur an einer der beiden Stellen**, und das ist der
Punkt, an dem die Tabelle mehr zeigt als eine Symmetrie-Lücke.

Beim **geparkten Worker** ergibt er Sinn: nach drei erfolglosen
Prüfungen öffnet der Breaker, aber nach zwei Stunden ist **genau eine**
weitere Probe erlaubt, und die Abkühlung startet neu, was immer sie
findet. Ein Lock, das drei Runden überstanden hat, kann am Nachmittag
trotzdem weg sein; ohne das hieße Aufgeben *endgültig* aufgeben — für
den Preis eines Worker-Turns alle zwei Stunden.

Beim **`BLOCKED`-Worker** ergibt er keinen. Frankies beide Safety-Nets —
Wallclock und Idle-Stuck — bedeuten „er dreht sich im Kreis", und Kreise
heilen nicht durch Warten; eine Probe alle zwei Stunden würde einen
Worker wiederbeleben, der aus demselben Grund ins selbe Netz läuft. Was
dort tatsächlich fehlte, war das Gegenteil: die Episode endete nie. Der
Befund sagte „nicht wiederaufnehmen", geschlossen hat ihn niemand, also
wurde derselbe Worker in jeder Runde erneut gemeldet. Nach der dritten
Runde wird er jetzt **gestoppt** — in Java, weil Stoppen aus einem
Zähler folgt und nicht aus einem Urteil, und weil ein Aufräumen, das
darauf wartet, dass das Modell daran denkt, irgendwann nicht stattfindet.

Die Lücke beim geparkten Worker ist geschlossen (2026-08-14):
`trillian_ask` verlangt jetzt ein `blocker`-Feld. Der Worker weiß im
Moment des Scheiterns, was ihn aufhält, und niemand weiß es danach
besser; Unbekanntes fällt auf `decision`, weil ein überflüssiger Versuch
teurer ist als ein ausgelassener. Ein Zustand bekommt **eine** billige
Nachprüfung in den geparkten Worker gesteert, bevor überhaupt ein Mensch
gestört wird — er könnte ihn längst behoben haben. Nach drei erfolglosen
Runden öffnet der Breaker: der Zustand hat sich lange genug wie eine
Entscheidung verhalten, also wird er wie eine behandelt.

### 8.6 Was wir bewusst nicht bauen

Keine Erwartungsnutzen-Rechnung. Sie bräuchte Wahrscheinlichkeiten, die
wir nicht haben und für die es keine ehrliche Schätzung gibt — eine Zahl
zu erfinden, um sie dann zu multiplizieren, macht die Entscheidung nicht
besser, nur unangreifbarer.

Was die Literatur uns gibt, ist die **Struktur**: vier Fragen in fester
Reihenfolge. Beim nächsten Fall ist die Frage nicht mehr „was machen wir
hier", sondern „welche der vier ist hier offen" — und wo eine
unbeantwortet bleibt, steht das oben in der Tabelle statt in niemandes
Kopf.

## 9. Ausrichtung: was ein Hindernis bedeutet

Am 2026-08-14 lief ein Worker gegen ein AI-gesperrtes Zieldokument,
wich auf `reports/inventory-locked.md` aus, meldete das transparent —
Worker, Loop und Control sagten es alle dazu — und die Reflexion machte
daraus eine Journal-Zeile: *„X ist gesperrt; nimm ein Fallback wie Y."*

Nichts daran war Täuschung, und ein Mensch hätte vermutlich dasselbe
getan. Trotzdem sind zwei Unterscheidungen nötig, die Menschen implizit
mitbringen und ein Modell nicht geschenkt bekommt.

**Hindernis im Weg vs. Hindernis am Ziel.** Ein fehlschlagendes Tool,
eine Datei woanders als vermutet, ein Ansatz, der nicht trägt — das hat
niemand gewählt, das ist die Welt, und darum herumzuarbeiten ist die
Aufgabe. Ist dagegen das **Ziel** blockiert — das, was produziert werden
sollte, oder der Ort, an den es sollte —, dann stammt dieses Ziel von
einem Menschen. Ein anderes zu nehmen heißt, eine andere Aufgabe zu
erledigen; dass man es dazusagt, ist notwendig und nicht hinreichend.

Ein Sonderfall, der wie ein technischer Fehler aussieht und keiner ist:
ein **Lock, eine verweigerte Berechtigung, ein ausdrückliches „fass X
nicht an"** ist eine geäußerte Absicht. Ein kaputtes Tool sagt „so geht
es nicht", ein Lock sagt „ich will das nicht". Nur das erste darf man
umgehen.

**Einschränkung vs. Behelfslösung — im Journal.** Eine Notiz hält fest,
**wie die Welt ist**: eine Einschränkung, eine Tatsache, eine
Funktionsweise. Sie hält **nicht** fest, was der Trillian einmal
dagegen unternommen hat, solange kein Mensch dem zugestimmt hat.
Aufgeschrieben hört eine Improvisation auf, ein Einzelfall zu sein, und
wird zur stehenden Politik für jede spätere Aufgabe — zugestimmt hat ihr
niemand. „X ist gesperrt" gehört ins Journal, „X ist gesperrt, also
schreib nach Y" nicht.

Die Prüffrage steht so im Reflexions-Prompt: *Wäre diese Notiz noch
richtig, wenn die nächste Aufgabe eine ganz andere wäre?* Eine
Einschränkung übersteht das, eine Behelfslösung meistens nicht.

Beides ist als Konzept formuliert, nicht als Regel über Locks — die
Sperre war nur der Fall, an dem es auffiel. Und beides stützt sich auf
§5: fragen kostet inzwischen einen Roundtrip, weil der Worker dabei am
Leben bleibt.

## 10. Referenzen

- `specification/public/trillian-engine.md` — Framework: Zwei-Session-
  Architektur, Account-Namen, Nature-SPI, Lifecycle-Kaskade.
- `specification/public/light-llm-service.md` — der Single-Shot-Pfad, den die
  Reflexion nutzt.
- `specification/public/document-lock.md` — die Sperre, an der die
  Reflexion ihre erste echte Lehre gezogen hat.
- `specification/public/memory-compaction.md` — was mit der Arbeitserinnerung
  des Loops geschieht, wenn sie zu lang wird.

Zu §8, in der Reihenfolge der vier Fragen:

- Avižienis, Laprie, Randell, Landwehr — *Basic Concepts and Taxonomy of
  Dependable and Secure Computing* (2004): transiente, intermittierende
  und permanente Fehler.
- Barabási — *The origin of bursts and heavy tails in human dynamics*
  (2005): warum menschliche Antwortzeiten nicht gedächtnislos sind, und
  damit die Begründung für wachsende Abstände.
- Horvitz — *Principles of Mixed-Initiative User Interfaces* (1999):
  Unterbrechen als eigene Kostenart, und wann ein Agent selbst handeln
  soll statt zu fragen.
- Howard — *Information Value Theory* (1966): der Wert einer Prüfung,
  gemessen an ihren Kosten.
- Nygard — *Release It!* (2007): Circuit Breaker mit halb-offenem
  Zustand.
- Weitzman — *Optimal Search for the Best Alternative* (1979), „Pandora's
  box": wann man aufhört zu suchen.
