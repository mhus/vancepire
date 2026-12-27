# Tool-Calls: Parameter-Reihenfolge und OpenRouter-Anbieter

Stand 2026-12-23. Gemessen an `deepseek/deepseek-v4-flash-0731` über OpenRouter mit dem Tool `timer_set`.

Die Messungen stammen aus Vancetope. `timer_set`, `timer_list` und `TimerSetToolTest` gibt es in Vancepire nicht;
die Regel für Tool-Schemas und die Befunde zu `toolChoice` gelten unabhängig davon.

## Befund

Manche Hoster lassen ein Modell die Parameter eines Tool-Calls **nur in Schema-Reihenfolge** nennen. Beginnt das
Modell mit einem Parameter, ist alles, was im Schema davor steht, nicht mehr erreichbar. Der Parameter fehlt dann
im Aufruf, obwohl das Modell ihn braucht.

Das ist aus dem Verhalten erschlossen (welche Parameter fehlen, abhängig von der Reihenfolge). Die Implementierung
der Hoster haben wir nicht gesehen.

Beispiel mit der alten Reihenfolge `remind, message, in, at, every, until` auf „Remind me at 22:44 to …“:
Das Modell beginnt mit `at` und kann `remind` nicht mehr nennen. Stattdessen kommt
`{"at": …, "every": "1d", "until": …}`: aus der einmaligen Erinnerung wird eine tägliche ohne Inhalt.

## Regel für Tool-Schemas

1. **Pflichtfelder stehen vorne und sind in `required` eingetragen.** Ein Pflichtfeld kann nicht übersprungen
   werden, damit bleibt alles danach erreichbar.
2. **Ein Feld mit Unterscheidung statt zweier Alternativfelder.** `message` + `type` statt `remind` *oder*
   `message`: „genau eins von beiden“ lässt sich im Schema nicht als Pflicht ausdrücken.
3. Optionale Felder danach, in der Reihenfolge, in der ein Modell sie vermutlich nennt.
4. Die Reihenfolge muss erhalten bleiben (`LinkedHashMap`, nie `Map.of` für `properties`).
   In Vancetope sichert `TimerSetToolTest` sie für `timer_set`.

## Messungen

Direkt gegen OpenRouter, ein Tool, ein Anbieter pro Aufruf (`provider.only`).

| Schema | Aufrufe | richtig | falsch | Fehler der API |
|---|---|---|---|---|
| Texte zuerst (`remind, message, in, at, …`), ohne `required`, 7 Anbieter × 6 | 42 | 18 | 24 | 0 |
| Zeit zuerst (`in, at, every, until, message, type`), `message`+`type` Pflicht | 96 | 78 | 17 | 1 |
| Pflicht zuerst (`message, type, in, at, every, until`) | 96 | 91 | 0 | 5 |

Zeit zuerst **ohne** `required` (Felder `remind`/`message`) war zwischenzeitlich 112 von 112 richtig. Mit
Pflichtfeldern am Ende fiel dafür die Zeitangabe weg: Das Modell begann mit `message`. Die Reihenfolge allein
reicht also nicht, die Pflichtfelder gehören nach vorne.

## Anbieter

### Problematisch (halten die Schema-Reihenfolge ein)

| Anbieter (Name bei OpenRouter) | Texte zuerst: falsch von 6 | Zeit zuerst: falsch von 8 |
|---|---|---|
| Wafer | 5 | 5 |
| DigitalOcean | 5 | 3 |
| Cohere | 5 | 2 |
| Doubleword | 5 | 2 |
| Relace | 4 | 1 |
| SiliconFlow | nicht gemessen | 4 |

SiliconFlow war in einem früheren Lauf mit 5 Aufrufen unauffällig und fiel erst mit Pflichtfeldern am Ende auf.
Ein Anbieter, der hier nicht steht, ist damit nicht freigesprochen: Ob er auffällt, hängt vom Schema ab.

Mit Pflicht zuerst hat **keiner** der gemessenen Anbieter einen falschen Aufruf geliefert.

### Unauffällig in diesen Läufen

CoreWeave, DeepInfra, BaseTen, StreamLake, Parasail, Alibaba. Inworld und Sail Research wurden nur in früheren
Läufen mitgemessen; Sail Research lieferte dort einmal `remind, until` ohne Zeit (1 von 10).

### API-Fehler ohne Diagnose

Bei einer Anfrage mit Tool-Verlauf (assistant-Tool-Call plus Tool-Ergebnis) schlug **DigitalOcean** in 6 von 6
Fällen fehl, BaseTen in 2 von 6. Den Fehlertext haben wir nicht festgehalten.

## Anbieter einschränken

Die Listen gelten für ein Modell und einen Messtag, Anbieter ändern ihre Laufzeit. Eine Sperre einzelner
Anbieter ersetzt die Schema-Regel nicht. Über OpenRouter legt `provider.only` bzw. `provider.ignore` fest,
welche Anbieter antworten dürfen.

## Wiederholungsschleife in Arthur: `tool_choice: required`

**Behoben am 2026-12-23:** `deepseek-v4*` steht in `model-quirks.yaml` nicht mehr auf `toolChoice: required`,
sondern auf `correction` (siehe „Lösung“ unten). Die folgenden Messungen begründen das.
Im echten Chat bestätigt, je 5 Erinnerungen mit festgelegtem Anbieter SiliconFlow, DeepInfra und Inworld: jedes
Mal genau ein Timer, kein Fehler.

DeepSeek wiederholt in einem Teil der Chats einen **erfolgreichen** `timer_set` (beobachtet: bis 23 Timer auf
eine Bitte). Auslöser ist `tool_choice: required`, gesetzt über `toolChoice: required` für `deepseek-v4*` in
`model-quirks.yaml`: Das Modell **muss** auch nach dem Erfolg ein Tool aufrufen, und auf manchen Hostern wählt es
dasselbe noch einmal statt `arthur_action`.

Eine aufgezeichnete Arthur-Anfrage (Timer bereits erfolgreich gesetzt, 101 Tools), 8 Aufrufe je Anbieter und
Variante; gezählt sind erneute `timer_set`:

| Variante | SiliconFlow | DeepInfra | Inworld | Wafer, CoreWeave, BaseTen |
|---|---|---|---|---|
| `required` (heute) | 7 von 8 | 4 von 8 | 3 von 8 | 0 |
| `required` + Hinweis „nicht wiederholen“ | 8 von 8 | 5 von 8 | 7 von 8 | 0 |
| `auto` | 0 | 0 | 0 | 0 |
| erzwungen `arthur_action` | 0 | 0 | 0 | 0 |

Ohne Wirkung waren außerdem: `reasoning_content` zurückgeben, System-Nachrichten zusammenfassen, `content: ""`,
`name` an der Tool-Nachricht, nur zwei Tools.

Die Anbieter für diese Schleife sind **andere** als die mit dem Reihenfolge-Problem oben: SiliconFlow, DeepInfra,
Inworld. In früheren 6er-Läufen ohne Schleife: Cohere, Relace, StreamLake, Parasail, Alibaba, Sail Research.

`required` war eingeführt worden, weil `deepseek-v4-pro` unter `auto` Pflichtfelder der Aktion leer ließ (Commit
`ed8235515`). Das ließ sich nicht nachstellen, siehe die Messung je Anbieter unten.

OpenRouter blieb in unseren Läufen über viele Anfragen beim selben Anbieter (37 von 37 bei Relace). Ob die
Schleife auftritt, wirkt deshalb in einem Zeitfenster systematisch und im nächsten gar nicht. Reproduzieren heißt:
Anbieter mit `provider.only` festlegen.

Zwei Lücken der Bremse `ToolLoopSafetyNet.isIdleStuck` (greift nach 5 gleichen Runden):

- Sie vergleicht die Argumente als Text. `{"at":"01:28"}` und `{"at": "01:28"}` gelten als verschieden.
- Jeder andere Aufruf dazwischen (hier `timer_list`) setzt sie zurück.

## Pflichtfelder der Aktion: `auto` gegen `required`, je Anbieter

Gemessen am 2026-12-23 mit der echten Arthur-Anfrage (erster Turn, 101 Tools), drei Bitten mit je einem anderen
Pflichtfeld: merken (`LEARN.content`), delegieren (`DELEGATE.prompt`), antworten (`ANSWER.message`). Flash 6
Aufrufe je Anbieter, Bitte und Modus, Pro 3.

„Leer“ heißt: Aktion aufgerufen, Pflichtfeld fehlt.

| Modell | Modus | leere Pflichtfelder | bei welchen Anbietern |
|---|---|---|---|
| flash-0731 (13 Anbieter) | `auto` | 3 | Sail Research 3 |
| flash-0731 | `required` | 33 | Inworld 15, Alibaba 8, Sail Research 4, SiliconFlow 3, Doubleword 2, Cohere 1 |
| pro-0813 (15 Anbieter) | `auto` | 9 | Inworld 9 (alle) |
| pro-0813 | `required` | 22 | Inworld 9, Alibaba 8, Baidu 5 |

- Heute ist `auto` bei den Pflichtfeldern **besser** als `required`, und die Wiederholungsschleife gibt es dort
  nicht. Der Befund aus `ed8235515` („4/4 falsch unter `auto`“) ließ sich nicht nachstellen; möglich, dass alle
  Versuche damals beim selben Anbieter landeten (nicht belegt).
- Unter `auto` antwortet das Modell oft als Text statt mit `ANSWER`. Das fängt `actionLoopCorrections: 0` ab
  (alle DeepSeek-V4-Einträge). Für `LEARN` geht dabei das Merken verloren: 2 von 78 (flash, StreamLake),
  1 von 42 (pro, DeepInfra).
- Grenzen: nur erster Turn, nur eine Formulierung je Bitte. Beim Delegieren las das Modell oft erst Rezepte, die
  Aktion selbst ist dort bei vielen Anbietern nicht gemessen. Der Anbieter `DeepSeek` antwortete auf alle
  Anfragen mit 404.

## QA-Gegenprobe: ohne die Regel werden zwei Tests rot

`qa/ai-test` mit `deepseek-v4-pro-0813`, 2026-12-23, Anbieter nicht festgelegt:

| Test | ohne Regel (aktueller Stand) | mit Regel |
|---|---|---|
| `EddieLearnAiTest` | 0 von 2 grün: `LEARN` ohne `content` | 2 von 2 grün |
| `SkillDelegationE2ETest` | 0 von 2 grün: `DELEGATE` ohne `prompt` | 1 von 2 grün, 1 HTTP-Timeout |

Die Einzelaufruf-Messungen oben haben das **nicht** erfasst: nur Arthur, nur erster Turn, eine Formulierung je
Bitte. Die Aussage, der Befund aus `ed8235515` lasse sich nicht nachstellen, ist damit widerlegt. Das Entfernen
der Regel behebt die Schleife und bricht zugleich das Merken und Delegieren mit DeepSeek Pro.

### Lösung: Pflichtfeld-Prüfung plus `toolChoice: correction`

1. `RequiredActionFields`: Arthur und Eddie führen eine Aktion ohne Pflichtfeld nicht aus, sondern schicken sie
   mit Hinweis zurück (`validateActionSemantics`). Die Felder stehen als `REQUIRED_FIELDS` neben dem Schema.
2. `toolChoice: correction` (`ToolChoicePolicy`, für `deepseek-v4*`): Nur diese Korrekturrunde verlangt einen
   Tool-Aufruf und bietet nur das Aktions-Tool an. Der erste Aufruf bleibt offen, die Schleife entsteht nicht.

Je 2 Läufe pro Test:

| Stand | `EddieLearnAiTest` | `SkillDelegationE2ETest` | Verlauf |
|---|---|---|---|
| Prüfung allein | 0 von 2 | 0 von 2 | 2 Korrekturen ohne Erfolg, dann aufgegeben |
| Prüfung + `correction` | 2 von 2 | 2 von 2 | je 1 Korrektur, danach richtig |

Ein Hinweis allein bringt `deepseek-v4-pro` also nicht dazu, das Feld zu füllen, der erzwungene Aufruf schon.

## GLM-5.3 im selben Test

Gleiche Anfrage wie oben, zusätzlich der Schleifentest. `glm-5.3-flash` 2 Aufrufe je Anbieter, Bitte und Modus,
`glm-5.3` 1.

| Modell | Modus | leere Pflichtfelder | wiederholter `timer_set` | Antwort als Text statt `ANSWER` |
|---|---|---|---|---|
| glm-5.3 | `auto` | 0 | 0 von 32 | 0 von 32 |
| glm-5.3 | `required` | 0 | 1 von 29 (SiliconFlow) | 0 |
| glm-5.3-flash | `auto` | 0 | 0 von 69 | 49 von 67 |
| glm-5.3-flash | `required` | 2 | 6 von 70 (Inworld, Hyperbolic, SiliconFlow) | 2 |

- `glm-5.3` war unter `auto` in allen Fällen sauber, bei allen Anbietern.
- `glm-5.3-flash` antwortet unter `auto` meist als Text. Die GLM-Einträge haben kein `actionLoopCorrections: 0`,
  jede solche Antwort kostet also voraussichtlich eine Korrekturrunde (nicht gemessen).

Tatsächliche Kosten je erfolgreichem Aufruf (dieselbe Anfrage, Summe aus `usage.cost` über alle Anbieter):

| Modell | ct je Aufruf |
|---|---|
| deepseek-v4-flash-0731 | 0,14 |
| glm-5.3-flash | 0,16 |
| deepseek-v4-pro-0813 | 1,1 |
| glm-5.3 | 1,1 |

Antwortzeiten wurden nicht verglichen.

## Weitere DeepSeek-Eigenheit

Für `at` schickt das Modell oft nur eine Uhrzeit (`"00:30"`) statt eines ISO-Datums. `timer_set` nimmt das an und
versteht es als nächstes Vorkommen dieser Uhrzeit.
