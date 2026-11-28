# LLM-Lane mit Modell-Stufen

Wie die `@Tag("llm")`-Tests aus `qa/ai-test` gegen günstige Modelle laufen, was
sie kosten und wie groß der Kontext wird. Der Einstieg ist
`scripts/qa-llm-usage.sh`; `scripts/qa.sh llm` ist der einfache Weg mit einem
einzigen Modell. Alles hier kostet echtes Geld und startet nur auf
ausdrückliche Aufforderung.

## Bausteine

| Datei | Zweck |
|---|---|
| `scripts/qa-llm-usage.sh` | Wrapper: startet Klassen einzeln, routet sie über Modell-Stufen, misst Kosten und Kontext |
| `scripts/llm_usage.py` | Auswertung eines `brain.log` (Calls, Tokens, größter Kontext, Kosten) |
| `scripts/qa-llm-tiers.txt` | Startstufe pro Klasse: `<Klasse> <Stufe> # Notiz`. Nicht gelistet = erste Stufe |
| `scripts/qa-llm-skip.txt` | Klassen, die der Wrapper ohne Argumente überspringt, mit Grund |
| `scripts/qa-llm-own-settings.txt` | Klassen mit eigener Settings-Datei und Preisen statt der Stufen-Datei: `<Klasse> <Datei rel. zum Root> <Preis-in> <Preis-out>` (z. B. `ModelPickerAiTest`, das zwei verschiedene Modelle voraussetzt) |
| `confidential/init-settings-<modell>.yaml` | Settings pro Modell (gitignored), per `VANCE_INIT_SETTINGS_FILE` |
| `FootProcess.java` | `VANCE_AITEST_CHAT_TIMEOUT_S` (Sekunden) hebt den Standard-Timeout von 150 s für einen Chat-Turn an; der Wrapper setzt 600 |

## Stufen

Stufen werden billigste zuerst angegeben: `--tier name:settings:preis-in:preis-out`
(Preise in USD pro 1 Mio. Tokens). Aktueller Stand (Preise Stand 2026-11-09,
OpenRouter):

| Stufe | Modell | Input | Output |
|---|---|---|---|
| `simple` | `qwen/qwen3.7-flash` | 0,03 | 0,13 |
| `complex` | `deepseek/deepseek-v4-flash-0731` | 0,043 | 0,30 |
| `hard` | `z-ai/glm-5.3` | 0,07 | 1,40 |

Eine Settings-Datei pro Modell entsteht aus `confidential/init-settings.yaml`,
indem alle Modell-IDs (Default-Modell und Aliase) auf das Testmodell gesetzt
werden. Bild-Aliase gehören dabei nicht ersetzt.

## Routing pro Klasse

1. Startstufe = Eintrag in `qa-llm-tiers.txt`, sonst die erste Stufe;
   `--min-tier <name>` hebt sie an.
2. Fehlschlag: ein zweiter Versuch auf derselben Stufe (Flakiness ist real,
   mehrere Klassen bestanden erst im zweiten Anlauf), danach jede höhere Stufe
   einmal.
3. Besteht die Klasse auf einer höheren Stufe als eingetragen, schreibt der
   Wrapper sie in `qa-llm-tiers.txt`; der nächste Lauf startet dort. Eine
   bestandene Klasse verlässt die Skip-Liste.
4. Eine Klasse in `qa-llm-own-settings.txt` läuft in jedem Versuch mit ihrer eigenen Settings-Datei.
5. Scheitert sie überall: `FAIL_ALL` in der Summary. Mit `--auto-skip` kommt sie
   zusätzlich auf die Skip-Liste, sonst entscheidet man selbst.
6. `--max-cost <USD>` startet keinen weiteren Versuch mehr, sobald die Summe das
   Limit erreicht hat. Ein laufender Versuch wird nicht abgebrochen: bei teuren
   Modellen kann das Limit um einen Versuch überschritten werden (Sonnet, Limit 8,
   Ergebnis 10,2 USD).

Ohne Klassenangabe laufen alle `@Tag("llm")`-Klassen außer `manual` und
Skip-Liste. Ausdrücklich genannte Klassen laufen immer.

## Aufruf

```bash
mvn install
C=/pfad/zu/confidential
QA_MAVEN_ARGS="-Dserver.port=18090" QA_LLM_SETTINGS_ROOT="$C/.." scripts/qa-llm-usage.sh \
  --tier simple:$C/init-settings-qwen.yaml:0.03:0.13 \
  --tier complex:$C/init-settings-deepseek-flash.yaml:0.043:0.30 \
  --tier hard:$C/init-settings-glm.yaml:0.07:1.40 \
  [--min-tier hard] [--auto-skip] [--max-cost <USD>] [--out <dir>] [Klasse ...]
```

Eine Klasse, die auch `hard` nicht besteht, lässt sich mit einer vierten Stufe prüfen
(`--tier sonnet:$C/init-settings-sonnet.yaml:3:15`); `SlartibartfastFramingLlmTest` braucht sie (Stand 2026-11-28, das
GLM-Modell verbraucht sein Ausgabelimit beim Nachdenken).

Ohne parallele Maven-Läufe starten (gemeinsame `~/.m2` und `target/`). Ein voller Lauf über alle Klassen dauerte
rund 9,5 Stunden. In zsh Klassenlisten als Array übergeben (`"${CL[@]}"`), zsh teilt eine Variable nicht in Wörter
auf.

## Messung

Ausgabe unter `qa/ai-test/target/llm-usage/<Zeitstempel>/` (oder `--out`):

- `summary.tsv`: eine Zeile pro Versuch mit Klasse, Stufe, Versuch, Ergebnis,
  Sekunden, Calls, Tokens in/out, `max_context`, `max_total`, Kosten.
- `<Klasse>.<Stufe>.<n>.log` und `.brain.log` pro Versuch.
- Schlusszeilen: Summe, Spitzenwert mit Klasse, Aufteilung nach Stufe.

`max_context` ist der größte Input eines einzelnen Calls, `max_total` der
größte Input plus Output eines Calls: das, was das Kontextfenster halten muss.
Die Kosten werden aus den `[tokens]`-Zeilen des Brain-Logs und den angegebenen
Preisen berechnet. Der OpenRouter-Credits-Endpunkt hinkt hinterher und taugt
dafür nicht. Das Brain-Log wird vor jedem Versuch gelöscht; Tests, die das
Brain nie starten oder keinen Modell-Call machen, melden 0 Calls. Ein grünes
Ergebnis ist dort keine Aussage über das Modell.

## Ergebnisse des ersten Gesamtlaufs (2026-11-09)

96 Klassen, 178 Testmethoden (Untergrenze), Kosten zusammen etwa 1,3 USD
(0,74 USD erster Lauf, 0,58 USD für die Hard-Stufe).

- **Kontext:** Basis rund 53 000 Tokens (System-Prompt plus Tool-Manifest) schon
  im einfachsten Arthur-Turn. Spitzenwert 150 668 Input / 151 449 Input plus
  Output (`PlanModeAskUserMidExecuteTest`, Sonnet 5.5); die günstigen Stufen
  liegen bis etwa 80 000. Fürs Kontextfenster mindestens 128 000, besser 200 000.
- **`simple`:** der Großteil der Klassen.
- **`complex`:** `FordLoopLlmTest`, `ArthurMarvinRecipeTest`,
  `ArthurMultiWorkerStressTest`, `ArthurVogonTest`, `EddieHubTest`,
  `HasenbratenAiTest`, `NutrimatWorkerLlmTest`, `RecipeCustomizationTest`,
  `RecipeSkillCompositionTest`, `SchoolEssayScriptLoopE2ETest`.
- **`hard`:** `ArthurVanceServerRefactorTest` (grün erst nach Korrektur des
  Scanners im Test, den Modellen lag es nie: ein Javadoc-Text zählte als
  Annotation; GLM-5.3: 1464 s, 0,03 USD), `ArthurLombokConstructorRefactorTest`,
  `ArthurPetClinicRefactorTest`, `PlanModePauseResumeTest`,
  `SlartibartfastFramingLlmTest`.
- **Skip-Liste: leer.** Alle LLM-Klassen laufen in der Lane.
- **`EssayPipelineLlmTest`:** veraltete Assertion, kein Pipeline-Fehler. Marvin v2
  führt seine Knoten selbst aus (`kind=WORKER` im Task-Baum) und startet keine
  `vogon`-/`ford`-Prozesse; der Test prüft jetzt, dass der Marvin-Baum existiert
  (ob er sich aufteilt, entscheidet das Modell: Sonnet legt Kapitel-Knoten an, Qwen
  schreibt alles in der Wurzel). Ohne gespawntes Marvin wartet er nicht mehr 15
  Minuten. Auf `simple` ist er instabil: ob Arthur `essay-pipeline` wirklich
  delegiert, entscheidet Qwen mal so, mal so (Versuch 1 rot, Versuch 2 grün).
- **`PlanModeAskUserMidExecuteTest` ist kein LLM-Test mehr.** Er verlangte von einem
  echten Modell, mitten in der Ausführung nachzufragen, während der Brain das Modell im
  Ausführungsmodus anweist zu arbeiten; mit keinem Modell (Qwen, DeepSeek, GLM-5.3,
  Sonnet 5.5) war er grün, ein Sonnet-Versuch kostete 6,4 USD. Jetzt skriptet der
  `ScriptedAiProvider` die Aktionsfolge (START_PLAN, PROPOSE_PLAN, START_EXECUTION,
  TODO_UPDATE, ASK_USER, TODO_UPDATE, ANSWER) und der Test prüft den Lebenszyklus der
  Engine in der kostenlosen `it`-Lane.
- **Als Testdrift oder Setup erkannt und repariert** (bestehen danach):
  - `FookSessionAnalysisLlmTest`: das Produkt verlangt jetzt die Einwilligung
    `TicketContext.sessionAccess`; der Test setzt sie.
  - `KitToolPackLlmTest`: (1) Pack-Tools sieht ein Worker nur mit dem Label
    `worker` (Spec `server-tools.md` §15), das Kit-Fixture in `vance-kits`
    trägt es jetzt; (2) der Egress-Guard (§16) blockt Loopback, das Testprofil
    `application-aitest.yaml` setzt dafür `vance.net.ssrf.allow-private: true`.
  - `PrakPeriodicTriggerAiTest`: die Hot-Path-Marker sind sprachabhängig; der
    Test setzt jetzt `chat.language=de` für seine deutschen Prompts.
  - `ArthurVogonRecipeTest`: echter Produktfehler. Magrathea-`agent_task`-Worker
    haben kein Verbindungsprofil und damit keine `client_*`-Tools, bekamen aber bei
    gebundenem Foot den WorkTarget-Default `CLIENT` und liefen in eine Fehlerschleife.
    `AgentTaskExecutor` pinnt jetzt das serverseitige Ziel
    (`WorkTargetService.pinServerSideIfClientDefault`); der Test besteht auf `complex`.
  - `SlartibartfastFullPipelineLlmTest` und `SlartibartfastNullableScanLlmTest`:
    Slartibartfast schreibt Pläne jetzt als Magrathea-Workflow nach
    `_vance/workflows/<name>.yaml` (Audit daneben, Pfad in `state.auditPath`);
    `VOGON_STRATEGY` heißt `VOGON_PLAN`/`MAGRATHEA_WORKFLOW`. Der Test las den
    alten Audit-Pfad, die gemeinsame `SlartibartfastAssertions` verlangte
    `name:`/`engine:` eines Recipes. Beide sind jetzt schemaabhängig.
  - `ModelPickerAiTest`: kein Modellproblem, braucht die Original-Settings
    (`qa-llm-own-settings.txt`).
  - `TopicRecompactionAiTest`: Produktfehler. `MemoryCompactionService` las
    `ai.default.provider` als Protokoll-Wire-Namen und konnte keine benannte
    Instanz (`openrouter`) auflösen. Die Summarizer-Konfiguration läuft jetzt über
    den `AiModelResolver`; der Test besteht mit den normalen Settings.

## Bekannte Grenzen

- Die Einordnung hängt an einer Stichprobe pro Klasse und am Modellstand vom
  November 2026; Läufe sind nicht deterministisch. Einträge in
  `qa-llm-tiers.txt` löschen, um die billigste Stufe erneut zu probieren.
- Bild-, Audio- und Embedding-Tests laufen über andere Modelle und Preise; die
  Kostenrechnung des Wrappers (Token-Preise) gilt dort nicht.
