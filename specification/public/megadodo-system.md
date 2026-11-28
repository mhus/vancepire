# Megadodo — Aktivitäts-Feed pro Projekt

> **Megadodo** ist das grobe Aktivitäts-Log eines Projekts: was ist passiert, und vor allem — was ist schiefgegangen. Benannt nach Megadodo Publications, dem Verlagshaus des Guides auf Ursa Minor Beta: ein Ort, der veröffentlicht, ohne selbst schlau zu sein.

Status: **v1 produktiv** (Entity + Service + REST + Insights-Tab), im Browser verifiziert am 2026-08-23. Design-Historie: `planning/archive/megadodo.md`.

## 1. Wofür

Der Nutzer sieht die eigentlichen Logs nicht (SLF4J, Loki, Grafana) und soll sie nicht sehen — es sind zu viele, sie beantworten eine andere Frage und stehen hinter Betriebszugängen. Trotzdem läuft in seinem Projekt Arbeit, die er nicht angestoßen hat: Scheduler feuern, Hooks reagieren, Events treffen ein, Tools fallen aus.

Megadodo beantwortet zwei Fragen und sonst keine:

1. **Was passiert in meinem Projekt?** — ein Ereignis, eine Zeile.
2. **Was ist schiefgegangen?** — der wichtigere Fall. Ein kaputtes Skript in einem Ursa-Event, ein Scheduler, der seit Dienstag fehlschlägt, ein Tool, das Agrajag stillgelegt hat.

Daraus folgen drei harte Regeln:

- **Fehlerzeilen tragen eine lesbare Ursache.** „Skript `cleanup.js` Zeile 14: `todo is not defined`", nicht „script execution failed". Eine Fehlerzeile, aus der man nicht weiß, was zu tun ist, hat ihren Zweck verfehlt.
- **Aufnahmekriterium für ein neues Ereignis:** *würde der Projekt-Verantwortliche es wissen wollen?* — nicht *ist es technisch interessant?*
- **Fehler sind ohne Suche auffindbar** — hervorgehoben, plus „nur Fehler" als ein Schalter.

**Abgrenzung.** Megadodo ersetzt **nicht** SLF4J/Loki (Betreiber-Ebene), **nicht** `llm_traces` (LLM-Roundtrips), **nicht** die Detail-Logs unter `_vance/logs/` (ein Protokoll pro Lauf) und **nicht** die [Run-Sicht](runs-view.md) (`runs.html` zeigt *laufende* Instanzen, Megadodo die Chronik). Es ist die Ebene darüber, die auf diese verweist.

## 2. Datenmodell

`MegadodoEventDocument` (`vance-shared`, Collection `megadodo_events`) — append-only, niemand updatet je eine Zeile.

| Feld | Bedeutung |
|---|---|
| `tenantId` | |
| `projectId` | `null` = tenant-weit (User angelegt, Projekt angelegt) |
| `timestamp` | |
| `action` | dotted, lowercase: `scheduler.run`, `session.lifecycle` |
| `phase` | `START` / `END` / `SINGLE` |
| `outcome` | `success` / `failure` / `skipped`; `null` auf `START` |
| `severity` | `INFO` / `WARN` / `ERROR` |
| `traceId` | klammert die Zeilen **eines Vorgangs** |
| `actor` | wer; `null` = System |
| `refType` + `refId` | **welches Ding** — das UI verdrahtet daraus den Link |
| `message` | menschenlesbar; bei Fehlern die Ursache |
| `logPath` | Projekt-Pfad des Detail-Logs, wenn es eines gibt |
| `details` | Freiform |
| `expiresAt` | TTL-Anker; `null` = unbegrenzt |

### 2.1 `refId` vs. `traceId`

> **`refId` identifiziert das *Ding*, `traceId` den *Vorgang*.**

Beim Scheduler fallen sie auseinander (`refId` = Scheduler-Name, `traceId` = die `correlationId` **eines** Laufs) — daran sieht man, dass es zwei Felder sein müssen. Beim Session-Leben fallen sie zusammen; das ist in Ordnung und kein Anlass, sie zu verschmelzen.

`traceId` wird **nie neu erfunden**: er ist die Id, die der Vorgang ohnehin hat — `correlationId` bei Scheduler/Hook/Event, `sessionId` beim Session-Leben, der Name bei Projekt und User.

`refType` ist ein geschlossenes Enum (`PROJECT`, `SESSION`, `PROCESS`, `USER`, `TOOL`, `SCHEDULER`, `HOOK`, `EVENT`, `DOCUMENT`), und das UI verdrahtet pro Wert **ein** Sprungziel hart. Bewusst so statt einer generischen URI im Datensatz: wo eine Session am besten gezeigt wird, entscheidet die Sicht, nicht der Emitter. Ein dem UI unbekannter Wert rendert einfach ohne Link.

### 2.2 `SINGLE` ist Pflicht

„User angelegt" hat keine Dauer. Ein reines START/END-Paar würde Punktereignisse zwingen, ein Ende zu erfinden.

Umgekehrt gilt: wo ein START rausgegangen ist, **muss** ein END folgen — auch im Übersprungen-Fall. Ein Vorgang ohne END liest sich in der zusammengeklappten Ansicht als „läuft noch", und genau das ist das Signal für hängende Vorgänge; ein übersprungener Scheduler-Tick darf es nicht fälschlich auslösen.

## 3. Emittieren

`MegadodoService` (`vance-shared`) — **eine spezialisierte Methode pro Ereignistyp**, direkt an der Stelle aufgerufen, an der das Ereignis passiert.

Kein Fan-out-Layer, keine Konfigurationsliste, die entscheidet, was zählt: die Call-Site *ist* die Entscheidung, und das vollständige Inventar dessen, was im Feed erscheinen kann, ist die Menge der öffentlichen Methoden dieser Klasse.

Verworfen und warum — Details in `planning/archive/megadodo.md`:

- **Megadodo als zweiter `AuditConsumer`.** `AuditService` verwirft Events bei voller Queue (by design: „Audit must never block a producer"). Für ein Compliance-Log vertretbar; für einen Feed, der „ist mein Scheduler heute Nacht gescheitert?" beantwortet, ist die lautlos fehlende Zeile genau der Fehler, den das Feature verhindern soll.
- **Eine Emit-Allowlist als Property.** Sie hätte gefiltert, was ohnehin einzeln hand-gesetzt wird — eine zweite Stelle für dieselbe Entscheidung, und ein vergessener Eintrag scheitert lautlos.

### 3.1 Schreibpfad

Synchron, ein Mongo-Insert, in `try/catch`, Fehler nur geloggt. Kein Worker, keine Queue: **Diagnostik darf den Lauf nie gefährden, den sie protokolliert** — dieselbe Regel, nach der `SchedulerLogService` seinen Dokument-Upsert wegfängt.

**Beim Schreiben wird nichts verworfen.** Das Leise-Machen passiert beim Lesen (Paare zusammenklappen, Action-Prefix filtern, „nur Fehler"): eine Fehlentscheidung dort ist ein Filter-Fix, beim Schreiben wäre sie Datenverlust.

### 3.1a Der Retention-Lookup dreht die Abhängigkeit um

`MegadodoService` löst seine Retention über die Settings-Cascade auf und hängt damit an `SettingService`. Ein Emit **aus** `SettingService` heraus schließt den Kreis, und kein Spring-Context startet mehr.

Aufgelöst wird das auf der Settings-Seite mit einem `ObjectProvider<MegadodoService>` — bewusst dort und nicht umgekehrt: Settings sind Kern-Infrastruktur, der Feed ist Diagnostik, und der Kern darf den Diagnose-Service nicht offenhalten. Dasselbe Muster nutzt `ProjectService` für die Permission-Schicht.

**Für neue Emit-Punkte heißt das:** ein Service, den `MegadodoService` selbst braucht, darf Megadodo nur lazy halten. Das sind heute genau `RetentionSettingCache` und `MongoTemplate`.

**Und der Lookup ist gecached.** Er lief pro Feed-Zeile über `SettingService.getStringValueCascade` — bis zu drei ungecachte Mongo-Reads, für eine Zahl, die sich praktisch nie ändert. `RetentionSettingCache` (`vance-shared`, TTL 1 min) sitzt davor; das LLM-Ledger nutzt denselben Cache und hatte dasselbe Problem doppelt (zweimal pro Modell-Aufruf-*Versuch*). Bewusst **kein** allgemeiner Settings-Cache: die meisten Setting-Reads sind korrektheitsrelevant, ein veraltetes Credential ist ein Fehler. Dieser hier ist durch seine Signatur begrenzt — Schlüssel rein, `int` raus, und die einzigen Leser sind Retention-Pfade.

### 3.2 Emit-Punkte v1

| Bereich | Aktion | Form |
|---|---|---|
| Projekt | `project.lifecycle` | `SINGLE` bei create/close/reopen, tenant-weit; zusätzlich Soll-Status-Wechsel in `ProjectService.transitionStatus` (einziger Schreibpunkt): *suspended* (**WARN**), *running again* (nur aus `SUSPENDED`/`IDLE`; `IDLE` (Systementscheidung) und `INIT → RUNNING` bleiben still, die Create-Zeile deckt den Erststart) |
| Projekt-Home | `project.home` | `SINGLE`, tenant-weit, **vier** Zeilen: *claimed* (`success`), *released* (**WARN**), *lost* (**ERROR**), *homeless* (**ERROR**). `traceId` = Projekt-Name, die Residenzen lesen sich als eine Historie |
| Session | `session.lifecycle` | `START` bei create, `END` bei delete, `traceId = sessionId` |
| User | `user.lifecycle` | `START`/`END`, tenant-weit |
| Agrajag | `tool.health` | `START` bei DOWN/DEGRADED, `END` bei OK — **nur echte Übergänge** |
| Ursa Scheduler | `scheduler.run` | `START` beim Tick, `END` bei Erfolg/Fehler/Skip |
| Ursa Hooks | `hook.run` | `START`/`END` |
| Ursa Events | `event.trigger` | `SINGLE` — die Trigger-Oberfläche meldet nur einmal, wenn es vorbei ist |
| Settings | `setting.change` | `SINGLE`; `WARN` bei verschlüsselten Typen. Projekt-scoped Settings landen im Projekt-Feed, tenant-/user-scoped tenant-weit |
| Trillian | `trillian.wakeup` | `SINGLE` — **nur der geglückte Weckruf**, mit den Befunden als Grund; `traceId` = Idempotency-Key des `<self-check>`-Befehls |
| Kits | `kit.lifecycle` | `SINGLE` bei install/update/apply/uninstall. Vier Ausgänge: `success`, `incomplete` (**WARN** — geschrieben, aber etwas zurückgehalten), `failure` (**ERROR**), Uninstall als **WARN**/`success`. `traceId` = eine Operation |
| Kit-Provisioning | `kit.provisioning` | `SINGLE`/`failure` (**ERROR**) — **nur** was scheitert, *bevor* ein Kit einen Namen hat: unerreichbarer Host, unlesbare `provisioning.yaml` |
| LLM-Diagnostik | `llm.diagnostic` | `SINGLE`, **WARN** — Post-mortem einer erschöpften Empty-Response-Kette: `phantomToolCallSuspected` (ref = erstes genanntes Tool, `traceId` = processId) und `emptyModelResponse` (generisch, ref = processId). Nie bei `finish=LENGTH` |

**LLM-Diagnostik ist Evidenz-Rekonstruktion, kein Engine-Zustand.** Der Anlass ist der stille Drop einzelner Provider (beobachtet: vLLM mit GLM-5.3): ein hallucinierter Tool-Call auf einen Namen außerhalb des `tools`-Arrays wird samt Antwort verworfen — die Engine sieht nur eine leere Antwort, der Name selbst kommt **nie als Daten** an. Die Resilient-Layer feuert nach Erschöpfung der Empty-Retries den vollen `ChatRequest` (Messages **und** `tools`-Array) an die Diagnose; die rekonstruiert mechanisch, welche Built-in-Namen im Konversationstext stehen, aber nicht angeboten wurden (`origin`: `prompt` = Prompt/Recipe lehrt ein Tool, das das Recipe nicht in `allowedToolsAdd` hat · `user` = User fragt nach einem Tool außerhalb der Surface · `context` = Historie). Kein Kandidat → `emptyModelResponse`, ein echtes Blank ohne Handlungshebel. Zwei Zeilen bewusst gleich (WARN): das Phantom ist der actionable Fall, aber auch das Blank muss zählbar sein. Der Feed bekommt **jede** Erscheinung — er ist das Zählwerk.
**Der Wert einer Einstellung wird nie aufgezeichnet** — auch nicht bei unverschlüsselten Typen. Ein Schlüssel, der heute harmlos aussieht, hält morgen einen Token, und eine Feed-Zeile ist deutlich leichter zu lesen als die Settings-Collection. Wer was wo geändert hat, reicht zum Nachschauen. (Dieselbe Regel gilt im Audit-Log; siehe `AuditService.settingsUpdate`.)

**Das „wer" muss dafür aber ankommen.** `SettingService.set(...)` kennt den Aufrufer nicht, also gibt es daneben `setAs(...)`/`setEncryptedSecretAs(...)` mit einem Akteur-Parameter, den die Pfade füllen, die ihn *haben*: Admin-REST, Setting-Forms, Profil-Editor. Ein `null` ist dabei keine Unbekannte, sondern eine Aussage — **kein Mensch, sondern der Server**: ein Token-Refresh, ein Bootstrap, ein Dienst, der sein eigenes Salt schreibt. Genau deshalb zwei Formen statt einer Pflichtangabe, die die Hälfte der Aufrufer erfinden müsste.

**Die stille Runde bekommt keine Zeile.** Ein fälliger Trillian-Selbst-Check, dessen Nature nichts findet, armiert neu und läuft weiter — stündlich, pro Loop, für immer. Das ist der Normalfall, und Normalfälle gehören nicht in einen Feed, den man liest, um Auffälliges zu finden. Dasselbe Prinzip wie bei `tool.health`, wo nur echte Übergänge zählen: aufgezeichnet wird die Änderung, nicht der Takt. Die Gegenprobe („läuft der Heartbeat überhaupt?") beantwortet die `log.trace`-Zeile des Ticks, nicht der Feed.

**Wo ein Projekt gelebt hat.** Ein Projekt gehört zu jedem Zeitpunkt genau einem Pod und wandert, wenn ein Pod stirbt, neu startet oder der Master umverteilt. „Auf welchem Pod lag es, als das passierte" war danach nicht beantwortbar: es gab nur den *aktuellen* `homePodId` und eine Log-Zeile auf einem Pod, der womöglich weg ist.

**Vier Zeilen, eine pro Sache, die tatsächlich beobachtbar ist:**

| Zeile | Severity | wer bemerkt es | wann |
|---|---|---|---|
| `claimed` | INFO | der übernehmende Pod, in `ProjectService.claim` | ein Projekt kommt hier an |
| `released` | WARN | der abgebende Pod, `@PreDestroy` | sauberes Herunterfahren |
| `lost` | **ERROR** | der verlierende Pod, `ProjectLeaseService`-Abgleich | Pod lief noch, Lease war trotzdem weg — GC-Pause, Mongo-Aussetzer, Master-Umverteilung |
| `homeless` | **ERROR** | der Master, `ClusterDistributorTick` | niemand hält es und es ließ sich nicht platzieren |

Eine einzelne Ankunfts-Zeile reicht **nicht**, und das ist der Grund für die Aufteilung: „angekommen auf B" sagt, dass A fertig ist — aber nicht, ob A sauber gegangen ist, nicht, ob A noch läuft und es nur nicht mehr hat, und vor allem nichts über ein Projekt, das **gar kein** Zuhause hat. Letzteres erzeugt gerade *deshalb* keine Ankunfts-Zeile, weil nichts es übernommen hat.

**Die Ankunfts-Zeile trägt, woher es kam — und wann jenes Lease zuletzt erneuert wurde.** Ohne den Zeitstempel sagen zwei aufeinanderfolgende Claims nur „dazwischen ist irgendwas passiert"; mit ihm sagen sie, *wie lange* das Projekt in der Luft hing, und damit, ob die Übergabe geordnet war oder ein Ausfall. Das ist nötig, weil eine Abgangs-Art unbeobachtbar bleibt: ein mit SIGKILL beendeter Pod führt weder Shutdown-Hook noch Reconcile-Tick aus.

**Die Zeile enthält `ip:port`**, nicht nur die Pod-Id: die Frage eines Betreibers ist „welche Maschine", und eine Pod-Id beantwortet die nicht mehr, sobald der Pod verschwunden ist. Quelle ist `LocationService.getPodAddress()` über `ClusterService.selfEndpoint()` — dieselbe Adresse, die der Pod auch in die Cluster-Registry schreibt.

**Geschrieben wird beim Übergang, nicht beim Takt.** `claim` ist idempotent und ist gleichzeitig die Lease-Erneuerung; jeder Pfad, der ein Projekt *benutzt*, läuft dort durch — eine Zeile pro Aufruf wäre eine Zeile pro Session-Create. Ein abgelehnter Claim (ein anderer Pod hält ein lebendes Lease) schreibt ebenfalls nichts, es hat sich ja nichts bewegt. Und der Erneuerungs-Beat läuft im Minutentakt auf jedem Pod: eine gesunde Runde schreibt nichts.

**`homeless` ist die eine Ausnahme davon und wiederholt sich** — einmal pro Distributor-Runde, solange der Zustand anhält. Anders als eine Tool-Störung, die einen Zustandsübergang hat, ist das kein einmaliges Ereignis, sondern ein laufender Vorfall: jede Runde ist eine weitere, in der ein Projekt laufen wollte und nicht lief. Ein erfolgreich platziertes Projekt bekommt hier **keine** Zeile — die schreibt der Ziel-Pod beim Claim, samt Herkunft.

**Warum Kits überhaupt hier stehen.** Ein Kit ist das Einzige, was *Software* in ein Projekt installiert: Dokumente, Recipes, Tool-Definitionen, Credentials. Ob das passiert ist — und ob **alles** davon passiert ist — muss der Besitzer des Projekts nachschlagen können. Über den Provisioning-Pfad passiert es zudem, ohne dass jemand zusieht, und seine Fehlschläge sind von Natur aus leise: ein Host, der nicht antwortet; ein Credential, das nicht ausgeliefert werden konnte und den Install trotzdem als Erfolg meldet. Bis diese Zeilen existierten war die einzige Spur eine Log-Zeile auf dem Pod, der das Projekt gerade besaß. Genau diese Klasse — „hat nicht funktioniert und niemand hat es gemerkt" — ist das, wofür der Feed da ist.

**Emittiert wird in `KitService`, nicht am Aufrufer.** Damit erzeugen Admin-REST, LLM-Tools, Project-Create und Provisioning dieselben Zeilen — und der eine Pfad, der unbeaufsichtigt läuft, ist nicht der eine, der schweigt.

Drei Abgrenzungen, alle absichtlich:

- **`incomplete` ist eine eigene Zeile**, kein Detail an einer Erfolgszeile: ein Install, der meldet er sei durch, während ein Credential fehlt, sieht sonst exakt aus wie ein vollständiger.
- Was wegen eines **Document-Locks** übersprungen wurde, steht *nicht* im Feed — das ist das Lock bei der Arbeit, kein Ausfall.
- **Argument-Fehler bekommen keine Zeile.** „apply und writeManifest zusammen" sieht der Aufrufer sofort; der Emit sitzt deshalb *innerhalb* des Blocks, der Resolve und Schreiben umschließt, nicht um die Parameterprüfungen davor.

**Die ereignislose Provisioning-Runde bekommt keine Zeile** — dasselbe Prinzip wie oben. Der Tick läuft alle vier Stunden über jedes Projekt des Pods; „geprüft, nichts zu tun" wäre der Normalfall und würde den Feed unlesbar machen. Ein *dauerhaft* kaputter Host meldet sich dagegen bei jeder Runde erneut, und das ist beabsichtigt: anders als eine Tool-Störung, die einen Zustandsübergang hat, ist hier jede Runde ein eigener fehlgeschlagener Versuch.

**`kit.provisioning` ist bewusst eine eigene Aktion** und nicht Teil von `kit.lifecycle`: sie feuert, *bevor* ein Kit einen Namen hat — unerreichbarer Host, unlesbares Provisioning-Dokument —, es gibt also keine Kit-Operation, an die sie gehören könnte. Die Fehlschläge der Operationen, die eine Runde *startet*, meldet `kit.lifecycle` wie bei jedem anderen Aufrufer auch.

Der Scheduler-`START` entsteht am Tick (nicht nach dem Spawn): der Leser will sehen, dass etwas begonnen hat, und der Detail-Log-Pfad ist nur dort berechenbar. Das `END` kommt je nach Aktionsart aus dem Prozess-Terminierungs-Listener (Recipe), synchron (Script) oder gar nicht (Workflow — dafür gibt es `runs.html`).

## 4. Retention

`expiresAt` wird pro Write aus der Settings-Cascade berechnet, Mongo's TTL-Monitor räumt ab. **Kein Prune-Job** — ein Job, der laufen muss, damit die Daten begrenzt bleiben, läuft irgendwann nicht; der Vorgänger `EventLogService.deleteOlderThan` hatte überhaupt keinen Aufrufer.

Tri-state, dieselbe Konvention wie bei den Scheduler-/Event-/Web-Run-Logs:

| Wert | Bedeutung |
|---|---|
| `> 0` | Retention in Tagen, auf 3650 geklammert |
| `0` | `expiresAt` bleibt `null` → unbegrenzt (Mongo überspringt Dokumente ohne das indizierte Feld) |
| `< 0` | gar nicht schreiben |

Property `vance.megadodo.retention-days` (Default 90), pro Tenant/Projekt überschreibbar über das Setting `megadodo.retentionDays`. Gelesen über den `RetentionSettingCache` (§3.1a) — eine Änderung greift also bis zu eine Minute verzögert, was für „ab wann laufen künftige Zeilen ab" folgenlos ist.

## 5. Lesen

REST unter `/brain/{tenant}/megadodo`:

| Endpunkt | Zweck |
|---|---|
| `GET ?projectId&from&to&minSeverity&action&refType&refId&actor&q&cursor&limit` | eine Feed-Seite, neueste zuerst |
| `GET /trace/{traceId}` | alle Zeilen eines Vorgangs, älteste zuerst |

**Paging ist keyset**, nicht Offset — der Feed wächst, während er gelesen wird, und ein Offset verschiebt die Grenze zwischen zwei Seiten (dieselbe Lehre, auf der der Centauri-Merge aufbaut). Der Cursor ist Base64 von `(epochMillis, mongoId)` und opak; ein kaputter Cursor bedeutet „von vorn", keine Fehlerseite — ein alter Bookmark soll die neueste Seite zeigen.

Die Abfrage holt **eine Zeile mehr** als das Limit, um die Existenz der nächsten Seite ohne zweite Count-Query zu erkennen; die Extra-Zeile erreicht den Aufrufer nie.

### 5.1 Autorisierung

`Action.ADMIN`, bewusst: der Feed zeigt, was unter fremden Identitäten lief und welche Tools versagt haben.

- mit `projectId` → `Resource.Project(tenant, projectId)`
- ohne → `Resource.Tenant(tenant)`

Tenant-weite Zeilen (User angelegt, Projekt angelegt) tragen keinen `projectId` und können deshalb keinem Projekt-Scope gehören — sie zu lesen ist eine Tenant-Admin-Entscheidung.

**Der geprüfte Scope ist der gelesene Scope.** Das gilt für *beide* Endpunkte, und beim Trace ist es die Stelle, an der es schiefgehen kann: `projectId` kommt dort als Query-Parameter, wird geprüft — und muss dann auch in die Abfrage. `byTrace` filtert deshalb auf `(tenantId, traceId, projectId)`. Sonst wäre `?projectId=<eigenes>` mit einer fremden `traceId` ein funktionierender Blick in ein anderes Projekt, und die `traceId` ist dafür kein Hindernis: sie wird nie neu erfunden (§2.1), ist also eine geborgte Id — `sessionId`, `correlationId`, und bei `setting.change` wörtlich `scope:scopeId:key`, also aufzählbar.

## 6. Web-UI

Tab **Activity** in `insights.html` (`MegadodoTab.vue`) — nicht zu verwechseln mit dem bestehenden `EventsTab`, das Ursa-Event-*Definitionen* zeigt.

**Zeilen werden per `traceId` zusammengeklappt**: eine Zeile pro Vorgang mit Dauer, Outcome und farbiger Statusleiste; ein Klick expandiert und zeigt die Einzelzeilen. Damit ist der Store vollständig und die Ansicht trotzdem ruhig.

- Farbleiste links ist das „ist etwas kaputt"-Signal: rot = fehlgeschlagen, gelb = läuft/übersprungen, grün = fertig.
- „Only failures" ist ein Umschalter, keine zusammengeklickte Filterzeile.
- Ein Vorgang **ohne END** erscheint als `running` — bei einem in `BLOCKED` hängenden Scheduler-Run ist das die gewünschte Sichtbarkeit.
- **Das Aufklappen lädt `GET /trace/{traceId}` nach**, statt die geladene Seite zu recyceln. Unter „nur Fehler" enthält die Seite nur die END-Zeile — Dauer und Run-Log-Link hängen aber an der START-Zeile, und die braucht man ausgerechnet bei einem Fehler.
- Dauer wird **nicht** denormalisiert; sie steht in den zwei Zeitstempeln.

## 7. Was v1 nicht macht

Kein Live-Push (die Sicht wird manuell refresht — Insights-Konvention), kein Export, kein LLM-Tool, keine severity-abhängige Retention (das Feld erlaubt sie, v1 nutzt sie nicht), keine Aggregation („dieser Scheduler ist diese Woche 12× gescheitert").
