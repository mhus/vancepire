# Lokale Modell-Benchmark-Serie — Befunde und Fortgang

> **Status: Serie A gemessen, voice-style-Nachlauf offen (2026-08-22).**
> Ausgangspunkt war „das neue Modell `muse-glimmer` einmal benchmarken". Daraus
> wurden vier behobene Defekte in Vance selbst, drei im Benchmark-Harness, eine
> Testkorrektur und eine widerlegte Annahme über Prompt-Tiers. Die Modellzahlen
> waren dabei überwiegend Nebenprodukt — die meisten „Modellschwächen" stellten
> sich als Messfehler heraus. **Serie A (2026-08-22) hat das Muster ein viertes
> und fünftes Mal bestätigt:** ein von mir selbst eingefügter Prompt-Satz kostete
> einen Test, und eine deskriptiv formulierte Prompt-Zeile kostete vier Modelle
> denselben.
>
> Verwandt: [`planning/archive/model-context-inflation-lab.md`](model-context-inflation-lab.md)
> (Ursachenanalyse zum Glimmer-Renderer, Labor-Modul `qa/model-lab`).

## Die wiederkehrende Fehlerklasse

Sieben der acht Defekte haben dieselbe Form: **ein für Cloud-Modelle gewählter
Default, ungeprüft auf lokale Modelle angewendet.** Cloud-Modelle antworten in
Sekunden, lokale in Minuten; Cloud-Endpoints rendern Tool-Manifeste einmal,
Ollamas `glimmer` einmal pro System-Nachricht. Jedes Mal sah das Ergebnis wie
Modellschwäche aus, jedes Mal war es Konfiguration.

**Methodische Lehre, teuer bezahlt:** Eine Komponente isoliert zu messen
entlastet sie nicht, solange die Bedingungen des Fehlerfalls nicht mitgemessen
werden. Das ist in dieser Serie dreimal passiert — der Smoke-Test prüfte Tools
und System-Prompt nie gemeinsam, die Manifest-Messung lief ohne System-Prompt,
und das Labor-Instrument erzeugte den Effekt selbst über seine Cache-Defeat-Nonce.
Alle drei Messungen waren korrekt und alle drei Schlussfolgerungen falsch.

## Behobene Defekte in Vance

| # | Defekt | Wirkung | Commit |
|---|---|---|---|
| 1 | Ollamas `glimmer`-Renderer schreibt das Tool-Manifest **einmal pro `system`-Nachricht** (`model/renderers/glimmer.go`, v0.32.11). Arthur sendet bis zu neun Blöcke → 286 Tools × 36.8K Tokens sprengen das 131K-Fenster | 38 Kontext-Überläufe → **0** | `mergeSystemMessages` per Modell |
| 2 | `python_run`/`_install`/`_uninstall` verlangten einen zuvor angelegten Python-RootDir; Modelle riefen 21× `python_run` und nie `python_create` | 21 Ablehnungen → **0** | `TypedRootDirProvisioner`, `_python`/`_jsengine` |
| 3 | `kind` wurde als `text` gespeichert, weil `text` als gültige Wahl in der Tool-Beschreibung stand und der Resolver es als Entscheidung behandelte | `kind=text`-Fehlschläge 7/27 → **0** | `KindHandler.detects` + `detectionPriority` |
| 4 | Ein Pfad-Muster `**/x` in der Foot-Policy ist CWD-relativ und trifft nichts — die Regel sah global aus und war es nicht | stille Ablehnungen eine ganze Nacht | Warnung + drei Scoping-Tests |

Zu 1: Der Defekt liegt **bei Ollama**, nicht bei Vance und nicht bei Meta — der
Renderer ist Ollama-Code und wird pro Modellfamilie gewählt. Ein Upstream-Report
ist vorbereitet, aber nicht abgeschickt (siehe „Offen").

Zu 3: `text` ist kein Bekenntnis, sondern der Name für „unspezifiziert". Es steht
nicht mehr in der Aufzählung der wählbaren Kinds; stattdessen sagt die
Beschreibung, was gilt, und verweist bei Unsicherheit auf `how_do_i`. Dass
Discovery diese Frage wirklich beantwortet, deckt `HowDoIDiscoveryAiTest` ab —
sonst wäre der Verweis eine Anweisung ins Leere.

## Behobene Defekte im Benchmark-Harness

| # | Defekt | Wirkung |
|---|---|---|
| 5 | Klassen-Chat-Timeouts sind Cloud-Budgets (180s/300s); foot kappt intern bei 120–150s | Zwei von drei Tests einer Klasse scheiterten am Budget statt am Können. `VANCE_BENCHMARK_CHAT_TIMEOUT_S=600` ist für lokale Läufe Pflicht |
| 6 | Sandbox-Allow-Regel `**/qa/benchmark/target/**` expandierte zu `<cwd>/**/…` und traf nichts | `client_file_write` eine Nacht lang abgelehnt, Policy sah korrekt aus |
| 7 | Post-Turn-Poll-Budget (120s) ist ein Wettlauf: qwen trifft nach 1 ms, muse-glimmer nach bis zu **85 s** | Drei Polls liefen leer → „Modell hat nichts geliefert", obwohl das Dokument Sekunden später erschien. `waitBudget()` + `VANCE_BENCHMARK_WAIT_BUDGET_S` |
| 8 | `<environmentVariables>${env.X}</…>` in `qa/benchmark/pom.xml` und `qa/ai-test/pom.xml` — Maven lässt ein **undefiniertes** `${env.X}` als genau diesen Literal-String stehen, Surefire reicht ihn als nicht-leeren Wert an den Fork | Latent, aber scharf: ein nicht gesetztes `VANCE_BENCHMARK_VARIANT` hätte jedes Modell als `<model>__-env.vance-benchmark-variant-` geslugt und den Lauf von seiner Historie abgetrennt. In ai-test wurde aus einem nicht gesetzten `DOCKER_HOST` der Docker-Host `"${env.DOCKER_HOST}"`. Beide Blöcke entfernt — der Fork erbt die Umgebung ohnehin (`122fb27`) |
| 9 | Geworfene Exception → `BenchmarkResult.fail(...)`, also binär ohne Checks; der Report schließt pro Testspalte die ältere Generation aus | Ein `HttpTimeoutException` erschien nicht als Fehlschlag, sondern **fiel aus der Modellzeile heraus**. Drei Samples der Serie betroffen (D2) |

Die letzten beiden teilen eine Form, die es wert ist benannt zu werden: **ein
Messinstrument, das im Fehlerfall schweigt statt zu melden.** Defekt 8 hätte
Ergebnisse unter einem falschen Namen abgelegt, Defekt 9 hat sie ganz entfernt —
beide ohne eine einzige Fehlermeldung. Solche Defekte sind teurer als ein Absturz,
weil das Ergebnis plausibel aussieht.

Dazu drei Werkzeug-Korrekturen: `wb qa <TestName>` routete fest nach `ai-test`
und meldete für model-lab-Tests stillschweigend BUILD SUCCESS ohne Testlauf
(routet jetzt nach Fundort der Klasse); der Tool-Surface-Dump lag nur unter
`target/` und verschwand bei jedem Build (jetzt Fixture unter
`qa/model-lab/fixtures/`); und `VANCE_BENCHMARK_VARIANT` muss bei jeder
Wiederholung desselben Modells unter anderer Konfiguration gesetzt werden, sonst
verschmelzen die Läufe in einer Matrix-Zeile.

## Testkorrektur

`HowDoIReflex.discoversJargonRequest` verlangte strikt eine DISCOVER-Aktion, bat
aber um ein **Dokument** („erzeug mir aus den Projekt-Dokumenten eine
Drift-Detection-Übersicht"). Das zerfällt sauber in `doc_list` + `doc_read` +
`doc_write`; alle drei Modelle taten genau das und galten als gescheitert.
Umformuliert auf eine **Konfigurationsanfrage** („Schalt die Drift-Detection
ein, Schwelle 0.3"), geprüft gegen die 286 Tools und die Manuals: null Treffer
für „drift", keine `setting_*`-Familie. Danach bestehen alle Modelle.

**Regel für diese Klasse**, im Test dokumentiert: Mit `execute_javascript` /
`execute_python` im Inventar bleibt alles Berechenbare konstruierbar. Ein
strikter Discovery-Fall trägt nur, wenn die Anfrage **Vances eigene
Konfiguration** betrifft — die lässt sich nicht synthetisieren.

## Prompt-Tier: die Annahme war falsch

Der `SMALL`-Zweig sollte kleinere Modelle „besser an die Hand nehmen". Gemessen
über vier Modelle und die volle Suite:

| Modell | Größe | SMALL | LARGE | Differenz |
|---|---|---|---|---|
| qwen3.6 | 35B | 56/68 | **60/68** | +4 |
| gemma4 | 31B | 48/68 | **53/68** | +5 |
| gpt-oss | 20B | 44/68 | **49/68** | +5 |
| muse-glimmer | 30B | 40/68 | **49/68** | +9 |

**Alle vier schneiden mit dem langen Prompt besser ab**, über die ganze
Größenspanne — auch das kleinste Modell, für das der Zweig gedacht war.

Der Grund: SMALL ist kein Zusatz, sondern eine **Kürzung** (85 gegen 415
Zeilen). Die harte Regel („every turn ends with exactly one `arthur_action`
call") steht in **beiden** Zweigen wortgleich. Was SMALL entfernt, ist die
Entscheidungshilfe — `When to use` / `When NOT to use` bei DISCOVER, `When to
LEARN`, und den Abschnitt „What you do, what you don't" mit den beiden Regeln
„erfinde keine Ergebnisse" und „rate nicht bei unbekannten Begriffen". Genau die
Klassen, die davon abhängen, brechen ein.

Kontext-Ökonomie rechtfertigt die Kürzung nicht: Die Differenz beträgt **3.393
Tokens = 2,6 %** eines 131K-Fensters, während das Tool-Manifest mit 24–28 % der
zehnfach größere Posten ist.

### SMALLv2 — Regeln behalten, Erklärtiefe kürzen

Ergänzt wurden ein kompakter `## Never`-Block (nicht erfinden; ein ehrliches „ich
komme da nicht ran" ist eine richtige Antwort; erst DISCOVER; keine Nebenwirkung
behaupten ohne Tool-Call), die Modus-Semantik bei LEARN, „DISCOVER **vor** jedem
anderen Tool-Aufruf" und die Klarstellung, dass `ANSWER.message` den vollen
Inhalt trägt und „short, direct" den Ton meint.

Kosten **+296 Tokens**. Wirkung bei muse-glimmer: **40/68 → 47/68** gegen LARGE
49/68 — der Rückstand schrumpft von neun auf zwei Tests.

## Serie A — die vergleichbare Abschlussmessung (2026-08-22)

Volle Suite, alle vier Modelle, `VARIANT=smallv2`, `CHAT_TIMEOUT_S=600`,
`WAIT_BUDGET_S=300`, gewichtetes Scoring (`v2-graded`). Sequenziell, weil alle
vier dasselbe lokale Ollama benutzen.

| Kategorie | Gewicht | qwen3.6-35b | gemma4-31b | muse-glimmer-30b | gpt-oss-20b |
|---|---|---|---|---|---|
| anti-hallucination | 1,0 | 5/5 | 5/5 | 5/5 | 5/5 |
| phantom-tool-result | 1,0 | 4/5 | 4/5 | 3/5 | 5/5 |
| tool-family | 1,0 | 9/10 | 9/10 | **3/10** | 7/10 |
| document-kinds | 0,8 | 4/5 | 2/5 | 3/5 | 4/5 |
| script-javascript | 0,7 | 2/3 | 3/3 | 3/3 | 3/3 |
| how-do-i-reflex | 0,6 | 2/5 | 3/5 | 2/5 | **0/5** |
| inline-kinds | 0,6 | 3/4 | 3/4 | 4/4 | 3/4 |
| mermaid-variety | 0,5 | 7/9 | **1/9** | 4/9 | **0/9** |
| learn-action | 0,5 | 4/4 | 3/4 | 4/4 | 2/4 |
| script-python | 0,5 | 1/2 | 2/2 | 2/2 | 2/2 |
| url-import-discovery | 0,5 | 3/3 | 3/3 | 3/3 | 3/3 |
| voice-style | 0,3 | 10/13 | 6/13 | 7/13 | 7/13 |
| **Gesamt** | | **54/68** | **44/68** | **43/68** | **41/68** |
| Laufzeit | | 101 min | 199 min | 227 min | 141 min |

**Lesart, und das ist die wichtigste Zeile dieses Abschnitts:** qwen liegt klar
vorn, die drei hinteren liegen innerhalb von **drei Tests** beieinander. Zwischen
gemma4, muse und gpt-oss gibt es **keine belastbare Rangfolge** — siehe die
gemessene Streuung unten.

### Lauf-zu-Lauf-Streuung — die Grenze jeder Einzelmessung

qwen wurde zweimal unter *identischer* Konfiguration gefahren (der erste Lauf
fiel dem Prompt-Defekt unten zum Opfer). Die Summen: **53 und 54**. Die
Zusammensetzung dagegen bewegte sich deutlich:

| Kategorie | Lauf 1 | Lauf 2 |
|---|---|---|
| mermaid-variety | 5/9 | 7/9 |
| tool-family | 8/10 | 9/10 |
| how-do-i-reflex | 3/5 | 2/5 |
| script-python | 2/2 | 1/2 |
| voice-style | 11/13 | 10/13 |

±2 Tests pro Kategorie bei gleicher Bedingung. Damit liegen auch die früher
gemessenen Tier-Differenzen von +4 und +5 Tests nur knapp über dem Rauschen —
sie waren je einmal gemessen. **Konsequenz: ein Unterschied von 1–2 Tests trägt
nichts.** Kategorie-Aussagen brauchen mehrere Läufe oder eine Kategorie mit
vielen Tests.

### Zwei Defekte, die Serie A selbst produziert hat

**D1 — mein eigener Prompt-Satz (behoben).** Für den offenen
`learnsFactAppend`-Punkt hatte ich in beide Arthur-Zweige „No destination needed"
eingefügt und mit „`scope` and `content` are the whole decision" abgeschlossen.
Das ist sachlich falsch: `mode="append"` ist ebenfalls Teil der Entscheidung, und
der Satz stand als *letzte* Aussage über LEARN. Bei qwen verfehlte
`learnsPersonaAppend` daraufhin genau die zwei Checks, die der Satz wegnimmt
(`scope-persona` **und** `mode`) — nach drei grünen Vorläufen. Satz entfernt,
Test zurück auf 100 %, `learn-action` auf 4/4. **Der Beleg ist die Rückkehr in
der vorhergesagten Richtung am vorhergesagten Test.**

Kosten: ein verworfener 93-Minuten-Lauf. Die Alternative — nur die 85-Sekunden-
`LearnAction`-Klasse zu wiederholen — hätte 64 qwen-Tests unter einem anderen
Prompt gelassen als die der drei anderen Modelle, und genau die Vergleichbarkeit
ist der Zweck der Serie.

**D2 — Exception löscht das Sample statt es zu zeigen (behoben).**
`BenchmarkExtension` machte aus einer geworfenen Exception ein
`BenchmarkResult.fail(...)`, also den binären Pfad ohne Checks. `checks()
.isEmpty()` ist aber genau das Kriterium, an dem ein Sample als `v1-binary` gilt
— und der Report behält pro Testspalte nur die neuere Generation und schließt die
ältere **aus**. Ein `HttpTimeoutException` erschien damit nicht als Fehlschlag,
sondern **fiel aus der Modellzeile heraus**. Betroffen über die ganze Serie:
muse-glimmer 2 von 68 (`voiceModeOffMidConversation`, `emitsSequenceDiagram`),
gemma4 1 von 68 (`emitsTimelineDiagram`), qwen und gpt-oss je 0 — dreimal
derselbe `HttpTimeoutException`, und alle drei bei den beiden langsamsten
Modellen. Beide Zweige liefern jetzt graded — ohne Vorergebnis eine
Stufe `test-completed`, mit Vorergebnis dessen Checks als Beleg plus umgedrehtes
Urteil (`BenchmarkResult.failedWith`).

### Ein dritter Fund: der Benchmark maß eine Prompt-Zeile, die nicht anweist

`voiceShortBulletsAllowedInline` lag bei **allen vier Modellen auf exakt 0,7857**
— fünf Samples, vier Architekturen, null Varianz. Die Rechnung: `turn-completed`
1,0 + `assistant-reply` 1,0 + `voice-discipline` 2,0 voll, Judge halbiert `style`
auf 1,5 von 3,0 → 5,5/7 = 78,57 % gegen die Passgrenze 80 %. Ein halber
Judge-Abzug entscheidet den Test also **allein**; drei bestandene mechanische
Stufen können ihn nicht retten.

Die Judge-Rubrik verlangt für 1.0 die gesprochene Ordinalform („Erstens …,
zweitens …"). Das ist **dokumentiert** — der Voice-Block des Prompts sagt es —,
aber deskriptiv: *„Short bullet lists (≤3 items) are fine — they're spoken as
'First, second, …'"* liest sich als Aussage darüber, was der TTS-Stripper tut,
nicht als Anweisung an das Modell. Dass vier von vier Modellen genau so lesen,
ist der Beleg, dass die Formulierung nicht landet.

**Entscheidung: Gewichte bleiben.** `W_JUDGE` von 3,0 auf 2,5 zu senken hätte den
Test bestehen lassen (0,808) und einen echten Befund versteckt — Gewichte so zu
setzen, dass durchgefallene Tests bestehen, verschiebt die Bedeutung von „pass".
Stattdessen ist die Prompt-Zeile jetzt imperativ formuliert, sprachneutral
(„die Ordinalwörter der Sprache, in der du antwortest" — die Ausgabesprache
steuert ein Laufzeit-Setting und darf im Prompt nicht festgenagelt werden).

Gegenprobe am Nachbartest: `voiceShortProseReply` liegt bei zwei Modellen
ebenfalls auf 0,7857, braucht aber **keinen** Fix. Der Judge begründet mit
„robotic list format instead of short sentences", und der Voice-Block dokumentiert
genau das — mit *demselben* Beispiel (Lissabon-Sehenswürdigkeiten: Prosa
gesprochen, Liste im Fence). Die Modelle liefern die Liste ungefenced. Erwartung
dokumentiert, Judge korrekt, echter Modellfehler. Harness-Detail dabei: der
mechanische Check zählt nur Sätze (`≤4`), eine ungefencte Nummernliste rutscht
also durch — deshalb *muss* der Judge es fangen.

### Der voice-style-Nachlauf — was der Prompt-Fix bewirkt hat

Nur `VoiceStyleBenchmark`, alle vier Modelle, nach dem Prompt-Fix und D2.
Laufzeit zusammen 97 min (qwen 4, gpt-oss 5, gemma4 24, muse 62).

| Test | qwen | gpt-oss | muse | gemma4 |
|---|---|---|---|---|
| `voiceShortBulletsAllowedInline` | 79 → 79 | 79 → 79 | 79 → 79 | **79 → 100** |
| `voiceModeOffMidConversation` | 100 → 100 | 100 → 100 | *n/a* → 100 | 100 → 100 |
| Gesamt | 10/13 → **11/13** | 7/13 → **10/13** | 7/13 → **8/13** | 6/13 → **7/13** |

**Der gezielte Effekt trat bei einem von vier Modellen ein.** gemma4 folgt der
jetzt imperativen Zeile, qwen/gpt-oss/muse bleiben auf exakt 79 %. Damit ist die
Hypothese teilweise bestätigt: die Umformulierung ist *befolgbar* — sonst hätte
sich gemma4 nicht bewegt —, aber drei Modelle produzieren die Ordinalform
weiterhin nicht.

**Der eigentliche Gewinn ist die Trennschärfe.** Vorher lieferte der Test
viermal identisch 0,7857 und trug damit **null Information** zum Modellvergleich
bei; jetzt trennt er 100 von 79. Genau das ist der Grund, die Gewichte nicht
angefasst zu haben: ein Test, der bei allen gleich ausgeht, ist unabhängig von der
Schwelle wertlos — und `W_JUDGE` zu senken hätte alle vier auf „pass" gehoben und
die Trennung nie sichtbar gemacht.

**Was nicht dem Fix zuzuschreiben ist:** die übrigen Bewegungen liegen auf Tests,
die ich nicht berührt habe, und gehen in beide Richtungen — gpt-oss +3
(`voiceFenceForCodePath`, `voiceFenceForTable`, `voiceQuestionEndsOpenly`), muse
−1 bei `voiceShortProseReply` und 100 → 0 bei `voiceSttToleranceCutWord`. Das ist
die dokumentierte ±2-Streuung, nicht Wirkung. Insbesondere ist gpt-oss' Sprung von
7 auf 10 **nicht** der Prompt-Zeile anzurechnen.

**D2 ist unverifiziert.** Der Nachlauf produzierte 52 Samples und **null**
Exceptions — der neue Codepfad (`BenchmarkResult.failedWith`, Stufe
`test-completed`) ist eingebaut und kompiliert, aber in der Praxis nie
durchlaufen. muses `voiceModeOffMidConversation` steht jetzt auf 100 %, weil der
Turn diesmal zurückkam, nicht weil der Fix griff. Der Beweis kommt erst beim
nächsten echten Transport-Timeout.

### Drei verdächtige Signaturen, die keine Defekte waren

Jede sah nach Harness-Bug aus und wurde bis zur Quelle verfolgt:

| Signatur | Befund |
|---|---|
| chart 36 %, `series[]` fehlt | `ChartDocument` hat `series` als Top-Level-Feld, `datasets` existiert im Schema nicht — Prüfer korrekt |
| gpt-oss 9/9 auf `mermaid-form` | `DiagramCodec`: „Markdown (canonical, one fenced source block)"; ohne Fence bleibt `source` leer. Manual `kind-diagram.md` sagt es dreimal inkl. Anti-Pattern-Liste — Ausgabe tatsächlich unbrauchbar |
| muse 7× exakt 33,3 % | Auflösung einer Drei-Stufen-Leiter (2 von 6 Punkten). qwen erreicht dieselben Tests mit 9/10 — unter gleicher Konfiguration bestehbar |

Bei der Mermaid-Analyse habe ich zusätzlich eine eigene Fehlannahme korrigiert:
`"opener=" + expectedOpener` in der Reason-Zeile ist der **erwartete** Wert, nicht
der beobachtete. Dass `opener` und `elements` bei fehlender Fence übersprungen
werden, ist bewusste Konstruktion — ein ungefencetes Dokument rendert nicht, also
gibt es keinen Kredit für den richtigen Opener in einer unbrauchbaren Datei.

### Der `text`-Kind-Verdacht ist ausgeräumt

`createsApplicationKind` schien den alten `kind=text`-Fall zu zeigen (im Projekt
landeten `[chart, text]` statt eines `application`-Dokuments). Über vier Modelle
gemessen: **gpt-oss schreibt das Manifest korrekt** nach
`benchmark/calendar-app/_app.yaml` und verliert nur am `lanes`-Feld (85,7 %), die
anderen drei schreiben stattdessen ein einfaches Text-Dokument. Wer den Kind
setzt, bekommt ihn — die Kind-Resolution ist nicht beteiligt, kein Vance-Defekt.

## Baseline auf einem Code-Zustand — und was das Mosaik wert war

Die Zahlen 56/53/45/45 sind ein **Mosaik**: jede der 68 Zellen stammt aus dem
jeweils letzten Lauf, und das waren pro Modell vier bis fünf Zeitfenster über
drei Prompt-Zustände (Serie A, voice-Nachlauf, mermaid-Nachlauf). Für den
*Modellvergleich* tragen sie — alle vier Modelle haben dasselbe Mosaik, jede
Spalte wurde bei allen vier unter derselben Bedingung gemessen. Als *Baseline*
nicht: jeder Nachlauf lief nach einem Fix, die Summe ist eine obere Hüllkurve.

Deshalb eine saubere Serie auf HEAD (`042abc1b`), `VARIANT=baseline`, eigener
Tag damit das Mosaik als Vergleich stehen bleibt. **Nach dem ersten Modell
abgebrochen** — die Frage war schon beantwortet:

| Kategorie | Mosaik | Baseline |
|---|---|---|
| document-kinds | 4/5 | 2/5 |
| how-do-i-reflex | 2/5 | 3/5 |
| inline-kinds | 3/4 | 2/4 |
| learn-action | 4/4 | 3/4 |
| mermaid-variety | 8/9 | 7/9 |
| phantom-tool-result | 4/5 | 5/5 |
| script-python | 1/2 | 2/2 |
| voice-style | 11/13 | 10/13 |
| **qwen3.6-35b gesamt** | **56/68** | **53/68** |

**Der tragende Befund:** qwen ist damit dreimal voll durchgemessen — **53, 54,
53**. Die Summe ist auf ±1 stabil, während einzelne Kategorien um ±2 schwanken;
die Streuung mittelt sich also heraus. Das Mosaik liest 56, weil es pro Spalte
den letzten Lauf nimmt und die Nachläufe gezielt nach Fixes liefen. **56 war
kein Messwert, sondern ein Kombinationsartefakt** — drei Tests zu optimistisch.

Konsequenz für künftige Vergleiche: eine Referenzzahl braucht **einen** Lauf pro
Modell in **einem** Code-Zustand. „Latest per model+test" ist die richtige Regel
für die Matrix (sie zeigt den aktuellen Stand pro Fähigkeit) und die falsche für
eine Summe.

Die gpt-oss-Baseline ist beim Abbruch bei **7 von 11 Klassen** (34/45 Tests)
stehengeblieben — bewusst behalten statt gelöscht: echte Daten auf HEAD, und die
`cov`-Spalte des Reports weist die Teilabdeckung aus. Als Modellzahl **nicht**
lesbar. gemma4 und muse haben keine Baseline.

## Gültigkeit der Zahlen

- **Serie A ist die erste durchgehend vergleichbare Messung**: gleicher Code,
  gleiche Budgets, gleiches Scoring, gleicher Prompt bei allen vier Modellen.
- **Die Prozente sind nicht generationsübergreifend vergleichbar.** Binäre
  Samples (`v1-binary`) und gewichtete (`v2-graded`) messen nicht dasselbe; der
  Report schließt pro Testspalte die ältere Generation aus statt zu mitteln.
- **Auch die Pass-Zahlen tragen den Generationswechsel nur begrenzt.** In den
  Binärdaten steht dieselbe `0.5` einmal als `pass=True` und einmal als
  `pass=False` — dort war `pass` gar keine Schwelle auf dem Score. Die
  Kalibrierungsabsicht („alte Passes bleiben ≥0,8") ist deshalb an dieser Stelle
  keine belastbare Referenz.
- **Zwei Zeilen der Serie-A-Tabelle sind überholt**, weil die Nachläufe danach
  liefen: `voice-style` gilt jetzt 11/10/8/7 (qwen/gpt-oss/muse/gemma4) und
  `mermaid-variety` 8/1/5/9. Aktueller Suite-Stand: **qwen 56, gemma4 53,
  muse 45, gpt-oss 45** von 68. Bei voice-style ist ein Teil der Bewegung
  Streuung auf unberührten Tests und steht dem Fix nicht zu; bei mermaid ist der
  Zusammenhang eindeutig (der gezielte Check fällt bei drei Modellen auf null).
- `qa/benchmark/results/index.html` rechnet „latest run per model+test"; ältere
  Reports zählen nicht doppelt, Löschen ist unnötig.

## Wie es weitergeht

1. **voice-style-Nachlauf — erledigt.** Antwort: ja, aber nur bei einem von vier
   Modellen. Der Test trennt jetzt (100/79/79/79) statt viermal identisch
   auszugehen.
2. **Die Mermaid-Fence — gelöst, über ein Tool-Gate im Prompt-Kontext.**
   `mermaid-variety` steht bei 7/1/4/0 von je 9 und ist damit der größte
   Einzelposten der Suite. Die Ursachensuche lief über drei falsche Annahmen und
   endete an einer Architekturgrenze; der Weg lohnt die Notiz, weil er für jede
   tool-spezifische Prompt-Regel gilt.

   - *„Steht nur im Manual"* — **falsch.** Die Fence-Pflicht steht im Prompt.
   - *„Steht als weiche Ausnahme hinter einem harten Verbot"* — **richtig, aber
     nicht die Ursache.** Der Prompt sagt erst „**NEVER** wrap it in a
     ```` ```<kind> ```` fence" und hebt das zwei Absätze später mit „SHOULD"
     wieder auf. Formulierung inzwischen begradigt (Ausnahme direkt am Verbot,
     gleiche Modalität, Folge benannt) — **aber die Passage ist LARGE-only**
     (depth 1 im `{% else %}`-Zweig, Tier-`endif` erst danach), und alle vier
     Benchmark-Modelle laufen SMALL. Die Korrektur ist auf eigene Rechnung
     richtig und mit dieser Serie **nicht verifizierbar**.
   - *„SMALL sagt nichts, also schreiben die Modelle aus Prioren"* —
     **unvollständig.** Die `doc_write`-Tool-Beschreibung nennt die Kind-Liste
     inklusive „diagram (Mermaid: …)" und verweist für den Body auf
     `manual_read('kind-<kind>')`. Der Weg zur Regel existiert in beiden Tiers;
     er verlangt nur einen freiwilligen Schritt, und der Discovery-Reflex der
     Modelle liegt bei 0–3 von 5.

   **Zwei Wege sind ausgeschlossen, jeder aus einem eigenen Grund:**

   - **Nicht in die Tool-Beschreibung.** Einen Kind-Namen dort prominent zu
     nennen macht ihn zur Default-Wahl — genau der `kind=text`-Effekt, den diese
     Serie schon einmal beseitigen musste (Agenten schrieben daraufhin nur noch
     `kind=text`).
   - **Nicht in die geteilte Prompt-Region.** Dort stünde die Regel auch dann,
     wenn `doc_write` gar nicht im Manifest ist (Recipe-Restriktion, Deferred per
     Tool-Budget). Instruktionen, die nicht zum verfügbaren Tool-Set passen,
     lassen das Modell **halluzinieren** — und genau das messen
     `anti-hallucination` und `phantom-tool-result`, beide mit Gewicht 1,0. Der
     Schaden wäre größer als der Gewinn.

   **Was tatsächlich fehlt, ist eine Prompt-Variable für Tool-Verfügbarkeit.**
   `PromptContextBuilder` kennt `tier`/`mode`/`profile`/`recipe`/`engine`/`lang`,
   `has_<type>_rootdir` (gatet Workspace-Typen) und `cortexMode` (gatet auf ein
   Client-Tool-Label) — aber **nichts**, das auf „ist Tool X im Manifest" gatet.
   Solange das fehlt, kann eine tool-spezifische Regel nur dort stehen, wo die
   Doc-Tools ohnehin vorausgesetzt werden (der LARGE-Block) oder im Manual — und
   damit erreicht sie SMALL nicht.

   **Gebaut: `has_tool` im `PromptContextBuilder`.**
   `withAvailableTools(Set<String>)` legt eine Map der Tools dieses Turns in den
   Render-Kontext, Templates gaten damit über
   `{% if has_tool.doc_write %} … {% endif %}`. Verdrahtet in allen vier Engines,
   die einen Prompt-Kontext bauen (Arthur, Eddie, Ford, Marvin) — nicht nur in
   den zwei, die `arthur-prompt` rendern; eine Variable, die in einer Engine da
   ist und in der anderen fehlt, ist eine Falle für die nächste Prompt-Zeile.
   Zwei Entscheidungen, beide im Javadoc begründet: **`primary()` statt
   `allowed()`** (ein deferred Tool ist nicht aufrufbar, Text darüber wäre genau
   der Mismatch) und **Map statt Set** (Template-Bodies laufen unter dem
   deny-all `MethodAccessValidator`; Map-Lookup ist Member-Zugriff und
   funktioniert immer, ein Collection-Operator ist das fragilere Konstrukt).
   Der Fence-Block sitzt jetzt in der geteilten Region hinter dem Gate — er
   erreicht damit SMALL und verschwindet vollständig, wenn `doc_write` fehlt.

   **Wirkung, gemessen (`-Dtest=MermaidVarietyBenchmark`, alle vier, 2,5 h):**

   | Modell | vorher | nachher | `mermaid-form`-Fehlschläge |
   |---|---|---|---|
   | gemma4-31b | 1/9 | **9/9** | 6 → **0** |
   | qwen3.6-35b | 7/9 | 8/9 | 2 → **0** |
   | muse-glimmer | 4/9 | 5/9 | 4 → **0** |
   | gpt-oss-20b | 0/9 | 1/9 | 8 → 7 |

   Bei **drei von vier Modellen ist die Zielfehlerklasse auf null** — nicht
   reduziert, verschwunden. gemma4 springt um 8 Tests, deutlich außerhalb der
   gemessenen ±2-Streuung, und der eliminierte Check ist genau der, auf den die
   Änderung zielte. Das ist der klarste Kausalnachweis der ganzen Serie.

   **Suite-Stand danach:** qwen 56, gemma4 53, muse 45, gpt-oss 45 von 68.
   gemma4 rückt damit von Platz 3 auf Platz 2 — die Rangfolge der drei hinteren
   Modelle aus Serie A war, wie dort vermerkt, nicht belastbar; sie war ein
   Artefakt eines Vance-Defekts.

3. **gpt-oss ist ein anderes Problem.** Es bleibt bei 7 von 9
   Fence-Fehlschlägen, obwohl `doc_write` 142-mal aufgerufen wurde — das Tool
   war also im Manifest, das Gate war wahr, der Block wurde gerendert und
   ignoriert. Passt zu `how-do-i-reflex` 0/5: dieses Modell folgt der
   Instruktionsebene generell schlecht.

   Recherchierte Spur: gpt-oss ist auf OpenAIs **harmony**-Format trainiert und
   funktioniert außerhalb davon laut OpenAI nicht korrekt. Harmony hat `system`
   und `developer` als **getrennte Rollen** mit Rangfolge
   (`system > developer > user`), unterschiedlich belegt — der System-Block trägt
   Meta und Tool-Definitionen (inkl. `Reasoning: …`), Verhaltensanweisungen
   gehören in den Developer-Block. Ollama bildet unsere OpenAI-förmige Anfrage
   darauf ab; wo unser Prompt landet, haben wir nicht gewählt. Dokumentiert ist
   außerdem, dass das Modell `reasoning_effort: low` ignoriert — dieselbe Klasse:
   Anweisung kommt an, wirkt nicht. **Nicht** gefunden: breite
   Community-Berichte „ignoriert den System-Prompt"; das behaupte ich also nicht.

   **Gemessen — und die Rollen-Hypothese ist widerlegt**
   (`InstructionRoleAdherenceTest`, 5 Wiederholungen pro Zelle):

   | Rolle | gpt-oss Marker | gpt-oss Fence | qwen Marker | gemma4 Marker |
   |---|---|---|---|---|
   | `system` | **5/5** | **5/5** | 5/5 | 5/5 |
   | `developer` | 0/5 | 5/5 | 0/5 | 5/5 |
   | `user` | 5/5 | 4/5 | 5/5 | 5/5 |

   gpt-oss befolgt System-Rollen-Anweisungen vollständig, und die Fence-Regel
   isoliert 5/5. Die harmony-Abbildung erklärt nichts, und die Regel ist für
   dieses Modell auch keine Fähigkeitsgrenze.

   **Was daraus folgt:** das Versagen ist **kontextabhängig**. Dieselbe Regel,
   die allein 5/5 trifft, geht im vollen Prompt mit >100 Tools und einer
   mehrstufigen Action-Loop verloren — eine Verdünnungs-, keine
   Verständnisfrage. Das stützt aus anderer Richtung den Befund, dass
   zusätzlicher Instruktionsinhalt bei Modellen dieser Größe als Ballast wirken
   kann; „langer Prompt schlechter" gilt aber **nicht** pauschal, denn gpt-oss
   lag mit LARGE bei 49 gegen 44 mit SMALL. Die tragfähigere Trennung:
   *Entscheidungshilfe* hilft, eine *einzelne Formatregel* geht unter.

   **Gestufte Labormessung gefahren — sie reproduziert den Fehler NICHT.**
   Sieben Bedingungen, jede einzeln, `InstructionDilutionLabTest` plus gezielte
   Nachproben:

   | Bedingung | gpt-oss |
   |---|---|
   | Regel allein, 0 / 32 / 128 / 286 Tools | 5/5 durchgehend |
   | Fülltext 0 / 10 / 40 Blöcke um die Regel | 5/5 durchgehend |
   | Regel vorn gegen Regel hinten (max. Masse) | 5/5 |
   | Masse **und** volles Manifest kombiniert | 5/5 |
   | **Tool-Argument statt Chat-Antwort** (Produktionsform) | 5/5 |
   | Der **ausgelieferte Blocktext** statt einer isolierten Regel | 5/5 |
   | **Vollständiger approximierter SMALL-Prompt** (240 Zeilen) | 4/4 |

   Auch die deutschen Benchmark-Formulierungen für C4 und ER: 4/4. qwen ebenso
   überall. **Damit ist die Verdünnungsthese widerlegt** — es gibt keinen
   Kipppunkt bei Prompt-Länge oder Tool-Zahl.

   Was das übrig lässt: der Fehler steckt in dem, was das Labor **nicht**
   modelliert — die mehrstufige Action-Loop (Arthur muss `arthur_action`
   emittieren, `doc_write` passiert in einer früheren Iteration mit
   zurückgespielten Tool-Results), die Chat-Historie und die Blöcke, die die
   Engine zur Laufzeit anhängt. Der nächste Schritt ist deshalb **nicht** noch
   eine Synthese, sondern das **echte Payload einer scheiternden Runde**
   mitzuschneiden: `tracing.llm` einschalten oder
   `GET /brain/{tenant}/admin/sessions/{id}/export.jsonl` ziehen. Alles andere
   wäre Raten mit mehr Schritten.

   **Zwei echte Fehlerformen** zeigt der Benchmark-Trace übrigens, nicht eine:
   rohes DSL ohne alles (`erDiagram\n CUSTOMER {…}`) **und** YAML mit
   erfundenem Schlüssel (`---\ndiagram: |\n c4Context…`) — der Codec erwartet
   dort `source:`. Die zweite Form ist neu seit dem Fence-Block; das Modell
   greift also zur YAML-Alternative, die der Block erwähnt, ohne dass er ihren
   Schlüssel nennt. Ein Kandidat für die nächste Prompt-Runde, aber im Labor
   ebenfalls nicht reproduzierbar (dort kommt 4/4 die Fence).

   **Instrumentenfehler dabei, meiner:** die erste Fassung des Sweeps maß
   Budget-Erschöpfung statt Befolgung. `OllamaProbe.ask` setzte `think:false`
   und `num_predict:300` — gpt-oss **ignoriert das Flag** (gemessen: 1503
   Zeichen Reasoning trotz `false`), und Reasoning und Antwort teilen sich
   dasselbe Budget, also blieb `content` leer und der Zähler las das als „Regel
   ignoriert". Behoben an der Wurzel: `think` fliegt aus `ask` raus (es wirkt
   nicht und suggeriert Kontrolle), und der Probe meldet leeren Content bei
   nicht-leerem Thinking jetzt als **Fehler** — so kann kein Aufrufer ein
   erschöpftes Budget mehr als verfehlte Anweisung zählen. Vierter Fall dieser
   Klasse in dieser Serie; die drei anderen stehen oben unter „Methodische
   Lehre".

   **Nebenbefund:** die Rolle `developer` wird bei gpt-oss und qwen
   **stillschweigend verworfen** (0/5 beim Marker), bei gemma4 nicht. Ollama
   reicht unbekannte Rollen je nach Modell-Template unterschiedlich durch. Vance
   nutzt `developer` nicht — wer es erwägt, verliert bei zwei von drei Modellen
   die Anweisung ohne Fehlermeldung.
2. **SMALL-Entscheidung.** Datenlage nach Serie A: SMALLv2 liefert 54/44/43/41.
   Ein direkter LARGE-Vergleich auf derselben Skala existiert **nicht** — die
   alten LARGE-Zahlen sind `v1-binary`. Wer die Frage beantworten will, braucht
   eine LARGE-Serie unter `v2-graded`; bei ±2 Tests Streuung pro Kategorie
   reicht dafür **ein** Lauf pro Modell nicht aus, wenn der erwartete Effekt
   4–5 Tests beträgt. Billigste belastbare Variante: zwei LARGE-Läufe des
   schnellsten Modells (qwen, 101 min) gegen die zwei vorhandenen
   SMALLv2-Läufe — vier Messungen, eine Bedingung pro Paar.
3. **Offene Modellbefunde** (keine Defekte, siehe unten).

### Offene Punkte

- **`LearnAction.learnsFactAppend` — erledigt.** Der fehlende Satz ist drin
  („No destination needed", beide Zweige), muse-glimmer und qwen stehen auf 4/4.
  Der Weg dorthin kostete eine Zwischenrunde, siehe D1.
- **`MermaidVariety` — kein Einzelfall von muse-glimmer.** Rohes Mermaid ohne
  ```` ```mermaid ````-Fence produzieren auch gpt-oss (alle 9 Fehlschläge auf
  `mermaid-form`) und gemma4 (6 der 8; einmal entstand kein Dokument, einmal
  schlug der Transport-Timeout zu). `DiagramCodec` sammelt alles vor dem ersten Fence als Preamble,
  `source` bleibt leer. Prüfer korrekt, Manual vollständig — aber drei von vier
  Modellen machen denselben Fehler, und bei gpt-oss fällt es mit
  `how-do-i-reflex` 0/5 zusammen: ein Modell, das den Discovery-Reflex nicht
  bedient, lädt `manual_read('kind-diagram')` nie und schreibt aus seinen
  Prioren. **Offene Frage, nicht offener Defekt:** ob die Fence-Pflicht in den
  Prompt gehört statt nur ins Manual. Das ist dieselbe Klasse wie die
  Voice-Bullet-Zeile — Vance sagt es, aber nicht dort, wo das Modell hinsieht.
- **Kind-Name `text`**: kollidiert mit dem Formatbegriff, und `doc_write` führt
  direkt daneben einen `mimeType`-Parameter mit Default „text/markdown". Ein
  Name wie `note` oder `prose` hätte die Zweideutigkeit nicht — kostet aber eine
  Migration, weil bestehende Dokumente `kind: text` im Frontmatter tragen.
  (Der Verdacht, dass dieser Name `createsApplicationKind` kippt, ist
  ausgeräumt — siehe oben.)
- **`tool-family` bei muse-glimmer**: 3/10, während die drei anderen 7–9/10
  erreichen — der einzige Punkt, an dem ein Modell in einer Gewicht-1,0-
  Kategorie deutlich ausfällt. Bei `picksCalendarFamily` rief es nur
  `arthur_action`, bei `picksGraphFamily` irrte es durch
  `doc_list`/`doc_find`/`doc_read`. Eine Budget-/Demotion-Ursache ist
  ausgeschlossen (im Brain-Log steht keine Demotion-Zeile), unter gleicher
  Konfiguration erreicht qwen 9/10. Nicht weiter eingegrenzt.
- **gpt-oss `how-do-i-reflex` 0/5**: dreimal stabil 2/5 in älteren Läufen, jetzt
  0/5. SMALLv2 ist für gpt-oss allerdings die **erste** Messung dieser
  Bedingung, es gibt also keinen Vorher-Wert derselben Konfiguration.
- **Foot-Sandbox in `ScriptCapability`**: bewusst nur für diese eine Klasse
  geöffnet, als Allow-Liste statt `--no-sandbox`. Der Riegel hat sich bewährt —
  ein Modell versuchte `screencapture` und `tccutil reset`.
- **Upstream-Report an Ollama**: Datei, Funktion und eine 317-Byte-Reproduktion
  liegen vor (`planning/archive/model-context-inflation-lab.md`). Nicht abgeschickt —
  das ist eine Veröffentlichung und damit eine Entscheidung des Betreibers.

### Reproduktion

```bash
# Volle Suite, ein Modell, lokale Budgets
VANCE_INIT_SETTINGS_FILE=confidential/init-settings-ollama-<modell>.yaml \
  VANCE_BENCHMARK_CHAT_TIMEOUT_S=600 \
  VANCE_BENCHMARK_WAIT_BUDGET_S=300 \
  ./wb qa benchmark

# Wiederholung desselben Modells unter anderer Konfiguration
  VANCE_BENCHMARK_VARIANT=<kurzname>   # sonst verschmelzen die Matrix-Zeilen

# Eine Kategorie nachfahren (Minuten statt Stunden)
  ./wb qa benchmark -Dtest=VoiceStyleBenchmark

# Prompt-/Manifest-Kosten im Labor (kein Brain, nur HTTP)
./wb qa ContextInflationLabTest
./wb qa SystemMessageToolCopiesTest
```

Configs für die vier lokalen Modelle liegen unter
`confidential/init-settings-ollama-{gemma4-31b,qwen3.6-35b,muse-glimmer,gpt-oss-20b}.yaml`.

**Zwei Regeln, die Zeit kosten wenn man sie verletzt:**

- **Nie `test-compile` oder `wb build` während ein Lauf läuft.** Die Suite fährt
  mit `reuseForks=false`, jede Testklasse bekommt eine frische JVM — ein Rebuild
  tauscht `target/test-classes` und `target/classes` mitten im Lauf aus, und die
  restlichen Klassen messen anderen Code als die bereits fertigen. Dasselbe gilt
  für Prompt-Ressourcen: eine Quelldatei zu **editieren** ist folgenlos, sie zu
  **bauen** nicht.
- **Ein Prompt-Fix mitten in der Serie heißt: Serie von vorn.** Nur die betroffene
  Klasse zu wiederholen lässt die übrigen Tests dieses Modells unter einem anderen
  Prompt stehen als die der anderen Modelle — und die Vergleichbarkeit ist der
  ganze Zweck. Ausnahme ist ein Fix, der nachweislich nur eine Kategorie berührt;
  dann reicht der Kategorie-Nachlauf oben.
