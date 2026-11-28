# qa/ai-test — End-to-End Tests für AI-Iteration

Maven-Modul `qa/ai-test` am **Workbench-Root** (nicht im vance-Reactor!). Bootet
**Mongo (Testcontainer) + Brain (Spring-Context im Test-JVM) + Foot
(Subprocess)** und treibt das System per HTTP über den Foot-Debug-Endpunkt.
Gedacht als Spielwiese für LLM-Agenten (Claude & Co.), die die Implementierung
und Prompts iterativ verbessern — Tests werden bewusst pro Szenario angepasst,
sind also nicht immer „vollständig" im klassischen Sinne.

Die `qa`-Aggregation läuft bewusst **außerhalb** des vance-Reactors, damit ein
gewöhnliches `mvn install` nicht jedes Mal Mongo-Container hochzieht. Sie kann
später weitere Submodule aufnehmen (Performance, Security, …); aktuell gibt es
nur `ai-test`.

## Voraussetzungen

- **Docker läuft.** Testcontainers spinnt einen MongoDB-Container hoch (Brain
  und Foot laufen *ohne* Docker — nur das Mongo-Setup nutzt einen Container).
- **JDK 25** wie der Rest des Workbench-Stacks.
- **`vance-foot.jar` aktuell gepackt.** Vorher `mvn install` ausführen — qa
  ist nicht im vance-Reactor, das Foot-Fat-JAR wird also nicht automatisch
  mitgebaut. `scripts/qa.sh` bricht mit Hinweis ab, falls das JAR fehlt.
- `confidential/init-settings.yaml` mit Gemini-Key — wird automatisch
  gefunden, weil der `InitSettingsLoader` von der Working-Dir aus aufwärts
  läuft, bis er den Pfad findet.

### Modell horizontal wechseln

Welche init-settings-Datei der Brain im Test lädt, hängt an der
Spring-Property `vance.init.settings-file` — Default
`confidential/init-settings.yaml`. Spring-Relaxed-Binding mappt
`VANCE_INIT_SETTINGS_FILE` darauf, Surefire vererbt das ENV vom Eltern-Prozess.
Damit kann derselbe Test horizontal gegen unterschiedliche
Provider-Konfigurationen laufen, ohne Code anzufassen:

```bash
# Default — confidential/init-settings.yaml
scripts/qa.sh -Dtest=ArthurPetClinicTest

# Alternative Settings, z.B. OpenAI statt Gemini
VANCE_INIT_SETTINGS_FILE=confidential/init-settings-openai.yaml \
  scripts/qa.sh -Dtest=ArthurPetClinicTest

# Gemini-Pendant
VANCE_INIT_SETTINGS_FILE=confidential/init-settings-gemini.yaml \
  scripts/qa.sh -Dtest=ArthurPetClinicTest
```

Welche Datei tatsächlich geladen wurde, steht in der ersten Sekunde von
`qa/ai-test/target/ai-test/brain.log`:

```
... InitSettingsLoader applied N setting(s) from '<absoluter-pfad>' (M skipped)
```

Konvention für die Varianten: `confidential/init-settings-<provider>.yaml`. Die
Dateien sind gitignored (über die `/confidential`-Regel).

### Neues Modell onboarden — Wire-Probe zuerst

Bevor ein frisch konfiguriertes Modell in einen echten Test geht, klärt
`ModelWireProbeAiTest`, welchen Request-Dialekt es überhaupt akzeptiert. Der
Test bootet nur den Brain, löst das per Settings gesetzte Default-Modell auf
und schickt pro Request-Parameter einen Ein-Satz-Call — eine Testmethode pro
Parameter, der Surefire-Report ist damit die Kompatibilitätsmatrix.

```bash
VANCE_MODEL_PROBE=1 \
VANCE_INIT_SETTINGS_FILE=$PWD/confidential/init-settings-openai-gpt56sol.yaml \
  scripts/qa.sh ModelWireProbeAiTest
```

Ohne `VANCE_MODEL_PROBE=1` überspringt der Test sich selbst, damit die normale
LLM-Lane keine Tokens dafür verbrennt. Was er findet, gehört anschließend in
den Modell-Katalog (`outputTokenParam`, `unsupportedParams`,
`reasoningEffortWhenOff` — siehe
`specification/public/llm-resource-management.md` §4.1.2), **nicht** in einen
Workaround an der Aufrufstelle.

Der Probe sieht nur die Parameter-Ebene. Konflikte, die erst mit einem
Tool-Manifest auftreten (gpt-5.6-sol lehnt `reasoning_effort` zusammen mit
Function-Tools ab), zeigen sich erst in einem echten Engine-Turn — dafür
reicht ein kleiner E2E wie `EddieLearnAiTest` mit derselben init-settings-Datei.

Zwei Fallen bei OpenAI-Läufen, beide 2026-08-10 gefixt, hier als Merkposten:
Surefire reicht `VANCE_AI_OPENAI_BASE_URL` **immer** durch — leer, wenn die
Shell sie nicht setzt —, und ein leerer Wert erfüllt den Spring-Placeholder,
sodass der `@Value`-Default nicht greift. Beide OpenAI-Provider normalisieren
blank inzwischen selbst auf `https://api.openai.com/v1`.

## Lauf

Vom Workbench-Root:

```bash
# Foot-JAR aktualisieren, dann alle QA-Tests
mvn install && scripts/qa.sh

# Nur ai-test, mit Reactor-Reach-Around
scripts/qa.sh -pl ai-test -am verify

# Nur einen Test
scripts/qa.sh test -Dtest=HelloAiTest#connectAndSendHello
```

`scripts/qa.sh` macht intern `cd qa && mvn …`. Wer lieber Maven direkt ruft, kann das
genauso aus `qa/` heraus tun.

Hinweis: `scripts/qa.sh -pl ai-test -am test` reicht **nicht** für Foot-Code-Änderungen
— Maven läuft die Upstream-Module nur durch `compile + test-compile`, **ohne**
`package`. Das Foot-Fat-JAR wird dabei nicht erneuert. Sicherer ist immer
`mvn install` vorab oder ein `verify`-Goal mit `package` im Lebenszyklus.

Auf einem warmen Build dauert ein Lauf ~10–15 s, davon ~3–5 s für den
Brain-Spring-Boot-Start und ~2–3 s für den Foot-Subprocess.

## Test-Lanes: `@Tag` (`it` / `llm` / `manual`)

Jede Testklasse in `ai-test` MUSS **genau eines** der beiden Kern-Tags
`it` oder `llm` tragen (einzige Ausnahme: `manual`, siehe unten). Das Tag
entscheidet, in welcher Lane der Test läuft und ob er einen echten
Provider treffen darf:

| Tag | Bedeutung | Lane | Creds |
|---|---|---|---|
| `@Tag("it")` | Integration/E2E **ohne** LLM: deterministisch, kein Model-Call. Nutzt Mock-Provider (`ScriptedAiProvider`/`VogonLoopMock`) oder fährt nur Services/Tools/REST. | Default `scripts/qa.sh` (`-Dgroups=it`) | **hart gestrippt** — `VANCE_INIT_SETTINGS_FILE`→`init-settings-empty.yaml`, ein falsch getaggter Test kann so keinen echten Provider treffen. Kostenlos. |
| `@Tag("llm")` | Echter Model-Call (Chat-Turn, Embeddings, LightLlm, Image, **LLM-Judge**). | Nur `scripts/qa.sh all` | Braucht `confidential/init-settings.yaml`, verbraucht echte Tokens. **Strikt opt-in** — nie ohne expliziten Auftrag erweitern. |
| `@Tag("manual")` | On-Demand-Dumps/Tools, die von **keiner** automatischen Lane laufen. | Keine (`scripts/qa.sh` filtert auf `it`, `scripts/qa.sh all` schließt `manual` explizit aus) | — nur direkt per Namen: `scripts/qa.sh <TestName>`. Bewusst statt `@Disabled`, weil ein `@Disabled`-Test auch beim direkten Aufruf übersprungen würde. |

**Einordnungs-Faustregel:** `it` **nur** bei nachweislich keinem echten
Model-Call; im Zweifel `llm`. Wer einen deterministischen Provider
(`scripted`) verdrahtet, ist `it`; wer gegen das echte Modell prüft
(auch für einen Judge), ist `llm`.

```bash
scripts/qa.sh                     # DEFAULT-Lane: nur @Tag("it") — Creds gestrippt
scripts/qa.sh all                 # volle Suite: it + llm — echte Provider-Creds
scripts/qa.sh ZaphodHeadLeafLlmTest   # eine Klasse direkt (llm/manual so aufrufbar)
```

## Ports & Pfade (alle fix, alle non-default)

| Komponente   | Wert                          | Hintergrund                                    |
|--------------|-------------------------------|------------------------------------------------|
| Mongo        | host-Port `47017` → `27017`   | Default ist `27017`; Testcontainer-Pin via `setPortBindings` |
| Brain HTTP   | `18080`                       | Default ist `9990`                             |
| Foot Debug   | `127.0.0.1:18766`             | Default ist `8766`                             |
| Foot WD      | `qa/ai-test/target/ai-test/`  | wird vor jedem Lauf neu beschrieben            |
| Brain-Log    | `qa/ai-test/target/ai-test/brain.log` | per `logging.file.name` im aitest-Profil |
| Foot-Log     | `qa/ai-test/target/ai-test/foot.log`  | gesammelter stdout/stderr (siehe Logging)|

Fixe Ports machen die Mongo / die HTTP-Endpunkte für externes Tooling
erreichbar (`mongosh mongodb://localhost:47017`, `curl 127.0.0.1:18766/debug/state`),
solange ein Test pausiert läuft.

## Was der Test tut

`HelloAiTest.connectAndSendHello`:

1. **Mongo-Container starten** (`MongoFixture.start()`, JVM-Singleton).
2. **Brain hochfahren** über `@SpringBootTest(classes = VanceBrainApplication.class)`
   im Test-JVM. Die Mongo-URI wird per `@DynamicPropertySource` injiziert,
   bevor Spring Properties bindet.
   - `InitBrainService.@PostConstruct` legt Tenant `acme`, 3 User, 4 Project
     Groups, 8 Projekte, 2 Teams, 2 Demo-Documents an.
   - `InitSettingsLoader` lädt `confidential/init-settings.yaml` →
     Gemini-Key + Aliase landen in der `settings`-Collection.
3. **Foot-Subprocess starten** über `FootProcess.start(...)`:
   - kopiert `foot-application-aitest.yaml` → `target/ai-test/application.yaml`
   - kopiert `foot-logback-aitest.xml` → `target/ai-test/foot-logback-aitest.xml`
   - `java -Dlogging.config=... -jar vance-foot.jar daemon --no-bootstrap --config application.yaml`
   - `ProcessBuilder.directory(target/ai-test)` setzt das Working-Directory
   - stdout + stderr → `foot.log` (overwrite)
4. **Health-Wait** auf `GET http://127.0.0.1:18766/debug/health` (max. 60 s).
5. **`/connect`** an `POST /debug/command` schicken; auf `connectionOpen=true`
   pollen (max. 30 s) — der WebSocket steht damit zwischen Foot und Brain.
6. **„Hello"** an `POST /debug/chat` schicken. Geht durch `ChatInputService.sendChat`
   in den Brain-Pfad — exakt der gleiche Code-Pfad wie bei einer manuellen
   REPL-Eingabe. Ohne Session-Bootstrap antwortet `ChatInputService` mit
   `ok=false, error="No bound session …"`; ein Folgetest, der vorher
   `/session-create` und `/process-create` schickt, sieht `ok=true` und
   befüllte `chat_messages` im Mongo.
7. **MongoDB-Asserts**: `tenants ≥ 1`, `users ≥ 3`, `project_groups ≥ 4`,
   `projects ≥ 8`, `teams ≥ 2`, `settings ≥ 1`, `chat_messages == 0`.
8. **Log-Files-Asserts**: `brain.log` und `foot.log` existieren.
9. **Teardown**: Foot-Process `destroy()` (10 s Grace, dann `destroyForcibly`).
   Brain wird vom Spring-Test-Framework gestoppt. Mongo-Container bleibt für
   den nächsten Test im selben JVM laufen, JVM-Shutdown-Hook stoppt ihn.

## Foot-Fernsteuerung (Debug-REST)

Foot's `DebugRestServer` (Bean wird per `vance.debug.rest.enabled=true`
gezündet) macht Foot vollständig fernsteuerbar — alles, was ein Mensch am
JLine-Prompt eingeben kann, geht auch via HTTP. Endpunkte (alle auf
`http://127.0.0.1:18766` im Test):

| Methode | Pfad             | Body                            | Zweck                                                          |
|---------|------------------|---------------------------------|----------------------------------------------------------------|
| GET     | `/debug/health`  | —                               | Liveness                                                       |
| GET     | `/debug/state`   | —                               | Connection-State, UI-Mode, Verbosity, gebundene Session        |
| GET     | `/debug/output?limit=N` | —                          | Letzte N `ChatTerminal`-Lines als JSON                         |
| POST    | `/debug/command` | `{"line":"/connect"}`           | Slash-Only mit Auto-Prefix (legacy). Antwort: `{line,matched}` |
| POST    | `/debug/input`   | `{"line":"/connect"}` oder `{"line":"hi"}` | REPL-Replikat: Slash → Command, sonst → Chat. Antwort: `{kind,line,ok,error}` |
| POST    | `/debug/chat`    | `{"line":"hi"}`                 | Chat-Only, kein Slash-Routing. Gleiche Antwortform             |

`/debug/input` und `/debug/chat` gehen durch denselben `ChatInputService`,
den auch die JLine-REPL benutzt. Damit hat ein Test- oder LLM-Agent zwei
Modi:

- **REPL-genau** über `/debug/input` — geeignet, wenn der Test ein
  Skript mit gemischten Slash- und Chat-Zeilen abspielt.
- **Strikt getrennt** über `/debug/command` (nur Commands) +
  `/debug/chat` (nur Chat) — geeignet, wenn das Test-Framework die
  Semantik kennt und Misrouting ausschließen will.

Die Helfer in `FootProcess` heißen entsprechend `command(...)`,
`input(...)` und `chat(...)`.

## Komponenten

```
qa/ai-test/
  pom.xml                        Reactor-Eintrag, Surefire-System-Properties
  src/test/java/de/mhus/vance/aitest/
    MongoFixture.java            Testcontainers-Singleton, fixer Host-Port 47017
    FootProcess.java             Subprocess-Lifecycle + REST-Client für /debug/*
    AbstractAiTest.java          Geteilte @SpringBootTest-Konfiguration + Helfer
                                 (connect+session-create, pollForOne, pollUntil)
    HelloAiTest.java             Smoke-Test: Boot + /connect + /debug/chat
    ArthurFordRecipeTest.java    Arthur delegiert an Ford-Worker (quick-lookup)
    ArthurVogonRecipeTest.java   Arthur delegiert an Vogon-Worker (waterfall-feature)
    ArthurZaphodRecipeTest.java  Arthur delegiert an Zaphod-Worker (council)
    ArthurMarvinRecipeTest.java  Arthur delegiert an Marvin (deep-think Task-Tree)
  src/test/resources/
    application-aitest.yaml      Brain-Profil (Port 18080, Log-Pfad)
    foot-application-aitest.yaml Foot-Profil (Brain-URLs, Debug-REST, no-history)
    foot-logback-aitest.xml      Foot-Logback: alles über stdout (siehe Logging)
```

`pom.xml` reicht zwei System-Properties an Surefire:

- `vance.foot.jar` → `${project.basedir}/../../vance/vance-foot/target/vance-foot.jar`
- `vance.aitest.workdir` → `${project.build.directory}/ai-test`

`FootProcess` liest beide und scheitert mit klarer Fehlermeldung, wenn die
JAR fehlt („run mvn -pl vance-foot package first").

## Logging

Der Brain schreibt nach `target/ai-test/brain.log` über die Standard-
Spring-Boot-`logging.file.name`-Property (im `application-aitest.yaml`).

Foot's Produktion-Logback (`logback-spring.xml`) hat den Datei-Pfad
hartcodiert auf `vance-foot.log`, was im Test stört (zwei Log-Dateien
gleichzeitig). Der Test kippt das, indem er per
`-Dlogging.config=foot-logback-aitest.xml` ein Test-Logback aufzwingt, das
**nur** auf stdout schreibt. `ProcessBuilder.redirectErrorStream(true)` plus
`redirectOutput(append)` schiebt stdout+stderr in **eine** Datei
(`foot.log`) — ChatTerminal-Prints, Logback-Logs und JVM-Warnings landen
dort gemeinsam, in chronologischer Reihenfolge.

## Recipe-Tests (Arthur + X)

Drei Tests prüfen je eine Engine-Kombi, die Arthur in der Praxis treibt:

| Test | User-Prompt-Tenor | Erwartete Delegation |
|---|---|---|
| `ArthurFordRecipeTest` | „Lookup current server time" | `process_create(recipe=quick-lookup)` → Ford-Worker mit `current_time`/`exec_run`-Tool |
| `ArthurVogonRecipeTest` | „Plan + implement waterfall feature: hello endpoint" | `process_create(recipe=waterfall-feature)` → Vogon-Engine, geht in Phase `planning` und spawnt seinen ersten Worker (`analyze`) |
| `ArthurZaphodRecipeTest` | „Multi-Perspektive auf Architektur-Frage" | `process_create(recipe=council-…)` → Zaphod-Engine, `zaphodState` mit `heads`-Liste |
| `ArthurMarvinRecipeTest` | „Decompose + work through structured analysis" | `process_create(recipe=marvin)` → Marvin-Engine, Root-Node erscheint in `marvin_nodes` |

Jeder Test:
1. Bootet Brain + Foot, `/connect`, `/session-create instant-hole` (regulärer Project → Default-Engine `arthur`).
2. Schickt eine Chat-Nachricht via `foot.chat(...)`.
3. Pollt Mongo `think_processes` auf `(thinkEngine == X, parentProcessId == arthur.id)` mit großzügigem Timeout (120–150 s).
4. Prüft Recipe-Name + Engine-spezifischen Initial-State (Vogon: `engineParams.strategyState`, Zaphod: `engineParams.zaphodState`, Marvin: Root-Row in `marvin_nodes` mit `parentId == null`).

Die User-Prompts nennen die Recipes namentlich („use the waterfall-feature recipe", „use the council-three-perspectives recipe"). Das macht den Test stabil — wir prüfen primär, dass die Engine-Spawn-Pipeline arbeitet, nicht Arthur's Recipe-Selection-Intelligenz. Eine spätere Iteration kann die Recipe-Hinweise weglassen und das Auswahl-Verhalten testen — wenn Arthur dann die falsche Recipe wählt, wird per Recipe-Description oder Arthur-Prompt nachjustiert.

**Aktueller Stand:** Auf einem warmen Setup mit Gemini Flash/Pro laufen alle drei Tests grün ohne Prompt-/Recipe-Anpassungen — Arthur trifft die richtige Wahl, Vogon und Zaphod laufen ihren Lifecycle an.

**Lauf-Modus:** Jeder Test hat sein eigenes `@SpringBootTest` mit `WebEnvironment.DEFINED_PORT=18080`. Spring's Context-Cache teilt Kontexte heute nicht zuverlässig zwischen zwei dieser Tests im selben JVM (Tomcat-Doppelbind). Lauf einzeln mit `-Dtest=<Name>`. Eine Konsolidierung auf einen Random-Port + Property-Override für den Brain ist sinnvoll, sobald mehr Tests dazukommen.

## Ergebnis-Validierung per LLM-Judge

LLM-Ausgaben (Synthesen, Antworten, Zusammenfassungen) lassen sich oft
nicht mit Keyword-/Längen-Heuristiken (`LlmReplyAssertions`) sauber
prüfen — sie sind zu grob. Statt darauf einen brüchigen String-Match zu
bauen, kann ein `@Tag("llm")`-Test das Ergebnis von einem **LLM-Judge**
bewerten lassen. Das ist kein neues Framework, sondern der bestehende
[`LightLlmService`](../specification/public/light-llm-service.md) mit einem
Judge-Recipe als Config-Profil (Single-Shot, Jeltz-Schema-Loop, **kein**
Process-Spawn, kein Lane-Lock).

**Muster:**

1. **Judge-Recipe** — ein Recipe mit `engine: jeltz` und
   `internal: true` (letzteres ist Pflicht — `LightLlmService` weist
   spawnbare Recipes ab). Der `promptPrefix` ist ein Pebble-Template mit
   den zu bewertenden Größen als Variablen und einer klaren Ja/Nein-
   Rubrik; die Antwort ist **genau ein** JSON-Objekt. Vorbild:
   `_vance/recipes/action-loop-judge.yaml`. Für einen Test kann das
   Recipe im `@BeforeAll` als Dokument geseedet werden
   (`documentService.createText(..., "_vance/recipes/<name>.yaml", ...)`
   im `_tenant`-Layer, damit die Cascade es fürs Test-Projekt auflöst).

2. **Aufruf** — `LightLlmService.callForJson(request)` mit `recipeName`,
   den Pebble-Vars und dem Tenant-Scope; die Rückgabe ist die geparste
   `Map<String,Object>`. Ohne explizites `schema` reicht die Rubrik im
   Recipe-Prompt (so macht es auch Zaphods `zaphod-consensus`-Check):

   ```java
   Map<String,Object> vars = Map.of("idea", idea, "synthesis", synthesis);
   Map<String,Object> verdict = lightLlmService.callForJson(
           LightLlmRequest.builder()
                   .recipeName("zaphod-synthesis-judge-test")
                   .userPrompt("")
                   .pebbleVars(vars)
                   .tenantId(TENANT).projectId(TEST_PROJECT)
                   .build());
   assertThat((Boolean) verdict.get("evaluatesIdea")).isTrue();
   ```

**Referenz-Test:** `ZaphodHeadLeafLlmTest` bewertet so, ob eine
Council-Synthese die eingereichte Idee tatsächlich *bewertet* statt sich
nur *vorzustellen* — die Unterscheidung, die eine Keyword-Prüfung nicht
zuverlässig trifft. Der Test kombiniert das mit **strukturellen**
Assertions (Köpfe sind Blätter, kein `process_spawn` im Head-Manifest),
sodass der Regressions-Schutz nicht allein am Judge hängt.

**Nur in der `llm`-Lane.** Ein Judge ist ein echter Model-Call → der
Test ist zwingend `@Tag("llm")`; in einem `it`-Test sind die Creds
gestrippt und `callForJson` würde scheitern.

## Anpassen für neue Szenarien

Der Test ist als **Scaffold** gedacht. Für ein neues Szenario:

- **Eine eigene Test-Klasse pro Szenario.** Sie können sich `MongoFixture`
  und `FootProcess` teilen.
- **Brain-Properties pro Test** über `@DynamicPropertySource` oder
  `@TestPropertySource` überschreiben.
- **Foot-Konfiguration** ändern, indem entweder eine andere YAML-Resource an
  `FootProcess.start("…")` übergeben oder die bestehende Datei vor dem
  Start überschrieben wird.
- **Mongo-State zwischen Tests resetten** über `mongoTemplate.getDb().drop()`
  in einer `@BeforeEach`-Methode (achtung: dann muss `InitBrainService`
  erneut feuern — entweder den Bean direkt aufrufen oder den Spring-Context
  per `@DirtiesContext` neu starten).
- **Echte Chat-Nachrichten an den Brain schicken** geht über
  `POST /debug/chat` (oder `POST /debug/input` für REPL-replikatives
  Routing). Beide laufen durch `ChatInputService` — gleiche Logik wie die
  JLine-REPL. Ohne gebundene Session/aktiven Process kommt
  `ok=false, error="No bound session …"`. Ein vollständiger Chat-Test
  bootet vorher per `foot.command("/session-create …")` und
  `foot.command("/process-create …")`, schickt dann `foot.chat("Hi")` und
  pollt anschließend `chat_messages` im Mongo.
- **Ergebnisse aus dem Foot abgreifen** über `GET /debug/output?limit=N`
  (liefert die letzten N `ChatTerminal.Line`-Einträge als JSON) oder das
  Inspizieren von `foot.log`.

## Brain als Maven-Dependency

Damit `qa/ai-test` Brain-Klassen sieht, packt das `spring-boot-maven-plugin`
in `vance-brain/pom.xml` mit `<classifier>exec</classifier>`:

- `vance-brain-1.0.0-SNAPSHOT.jar` ← reguläres Library-JAR (von qa konsumiert)
- `vance-brain-1.0.0-SNAPSHOT-exec.jar` ← Executable-JAR

`mvn spring-boot:run` ist davon nicht betroffen, weil es das Plugin direkt
ausführt und kein JAR braucht. Falls jemand Brain als Fat-JAR ausliefern
will, ist jetzt der Klassifier `exec` notwendig.

## Grenzen / TODO

- Nur **eine** Test-Klasse vorhanden. Weitere Szenarien (Session-Bootstrap,
  Process-Steer, Recipe-Lookup, …) ergänzen, sobald die Implementierung
  in eine Richtung ausgereift ist.
- Brain läuft im **selben JVM** wie der Test. Das ist bequem für
  MongoTemplate-Asserts, vermischt aber Test-Klassenpfad mit Brain-Klassenpfad
  — bei Versionskonflikten umstellen auf Brain-als-Subprocess (bauen + per
  `java -jar vance-brain-…-exec.jar` starten).
- **Kein Cleanup zwischen Tests** im selben JVM. Aktuell unkritisch, weil es
  nur einen Test gibt; sobald mehrere Tests Daten anlegen, eine
  Mongo-Reset-Strategie wählen (s.o.).
- **Docker-Pflicht.** Wer Mongo lokal nicht hochfährt, kann den Test nicht
  laufen lassen. Alternative wäre eine Embedded-Mongo (`flapdoodle`), aber
  Testcontainers ist konsistenter mit Prod.
