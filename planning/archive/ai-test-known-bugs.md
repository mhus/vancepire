# Known ai-test bugs (unabhängig von LLM/Modell)

Sammelt Tests, die in `qa/ai-test/` aus **Code- oder Setup-Gründen** scheitern
— also nicht weil das gewählte LLM die Aufgabe nicht packt. Aufgenommen
beim Ollama-Bring-up am 2026-05-18 (komplette Suite mit qwen3:8b), als die
beiden Failures unter ~6 s im Bericht aufschlugen — schnell für eine
LLM-getriebene Test, daher offensichtlich Infrastruktur.

**Status 2026-05-19:** alle drei Bugs unten sind gefixt. Datei bleibt als
Historie / als Vorlage für künftige Test-Triagen.

- `ResilientChatStressTest` — Wire-Name-Mismatch in `FailingAiProvider`
  (Anfangs-Patch im Ollama-Bring-up).
- `GitKitImportTest` — fehlende Projekt-Anlage im `@BeforeAll` (siehe
  Bug 1 unten).
- `ScriptCortexExecuteE2ETest.cortex_cancelInterruptsLongRunningScript`
  — Test-Script lief in den Default-Statement-Limit (1M) statt
  endlos (siehe Bug 2 unten).

## Bug 1 — `GitKitImportTest.installFromGitMergesBothBaseInherits` (FIXED 2026-05-19)

### Symptom

```
expected: 200
 but was: 400
Time elapsed: 0.354 s
```

Voller HTTP-Body:
```
POST /brain/acme/admin/kits/qa-git-kit-test/install
→ 400 {"status":400,"error":"Bad Request","path":"…"}
```

Test scheitert in unter einer Sekunde — bevor irgendein LLM-Call passieren
würde. Es ist ein reines Kit-Install-Endpoint-Issue.

### Reproduzieren

```bash
VANCE_INIT_SETTINGS_FILE=confidential/init-settings-ollama.yaml \
  ./wb qa test -Dtest=GitKitImportTest -Dsurefire.failIfNoSpecifiedTests=false
```

Verlangt:
- Netz-Zugriff auf `https://github.com/mhus/vance-kits.git` (Test klont
  Branch `main`, Pfad `qa/test1`).
- Lokales `git`-Binary (sonst greift JGit/embedded Git, was anders
  reagieren kann).

### Hypothesen

1. **Test-Fixture im Remote-Repo geändert.** `qa/test1` existiert in
   `vance-kits`, aber die `kit.yaml`-Schema-Variante ist eventuell auf
   einer Vance-Version, die das aktuelle Backend nicht mehr akzeptiert.
   Test-Quelle nennt explizit zwei Base-Kits zum Merge — falls die
   `inherit:`-Form gewechselt hat, sieht der Validator das als Bad Request.
2. **Auth-Token-Pfad.** Test schickt `Bearer <token>` aus `auth.token()`.
   Bei 400 mit `path` aber ohne Auth-Fehler ist Auth eher OK, aber lohnt
   sich abzugleichen.
3. **Endpoint-Body-Schema.** Aktueller Request-Body:
   ```json
   {
     "projectId": "qa-git-kit-test",
     "source": {"url": "...", "path": "qa/test1", "branch": "main"},
     "keepPasswords": false
   }
   ```
   Vielleicht hat der Endpoint mittlerweile ein zusätzliches Pflichtfeld
   (z. B. `kitName` explizit) oder einen Renaming-Wechsel.

### Verifikations-Schritte

1. **Brain.log lesen** — der 400 hat einen Spring-Validation-/Custom-Error
   im Body. `qa/ai-test/target/ai-test/brain.log` zeigt das genaue
   Reject-Reason. Mit *dem* Reason ist der Fix vermutlich offensichtlich.
2. Endpoint-Quelle: `vance-brain/src/main/java/…/admin/KitAdminController.*`
   nach `install`-Handler greppen, Schema-Klasse anschauen.
3. Test gegen `init-settings-gemini.yaml` laufen lassen — wenn dort
   gleich rot, ist es definitiv Code/Setup und nicht Ollama-spezifisch.

### Priorität

Niedrig — eine einzelne Test-Methode, kein Code-Pfad in Produktion betroffen.
Aber zackiger Fix sobald die exakte Error-Message aus `brain.log` zur Hand ist.

### Fix (2026-05-19)

`brain.log` zeigte:
```
WARN  d.m.vance.brain.kit.KitAdminController : kit operation failed:
  project 'qa-git-kit-test' does not exist in tenant 'acme' — create
  it before installing a kit
```

Andere Kit-Tests wie `KitImportTest` nutzen ein bereits per
`BootstrapBrainService` gesäätes Projekt (`giant-slingshot`).
`GitKitImportTest` zog sich aber einen eigenen Projektnamen
(`qa-git-kit-test`), ohne ihn anzulegen — Endpoint antwortete daher mit
400.

Fix: `ProjectService` autowire und im `@BeforeAll` einmalig
`projectService.create(TENANT, PROJECT_ID, ...)` aufrufen, falls das
Projekt fehlt. Idempotent, weil der Mongo-Container pro Test-Klasse
lebt.

---

## Bug 2 — `ScriptCortexExecuteE2ETest.cortex_cancelInterruptsLongRunningScript` (FIXED 2026-05-19)

### Symptom

```
[cancel() must report success while the script is still running]
Expecting value to be true but was false
Time elapsed: 0.827 s
```

`ScriptCortexExecutionService.cancel(executionId)` returnt `false`, obwohl
das Script gerade noch laufen sollte (Test wartet 500 ms nach `start()`
bevor er `cancel()` ruft).

### Reproduzieren

```bash
./wb qa test -Dtest=ScriptCortexExecuteE2ETest#cortex_cancelInterruptsLongRunningScript \
  -Dsurefire.failIfNoSpecifiedTests=false
```

Kein LLM-Call beteiligt — der Test feuert reines GraalJS in einer
Endlos-Schleife (`while (true) { i++; … }`) und versucht es zu canceln.

### Hypothesen

1. **Race im Cancel-Pfad.** `cancel()` greift, wenn das Script noch in
   einer Init-/Schedule-Phase ist, in der die Cancel-Buchhaltung den
   "running"-Status noch nicht eingetragen hat. 500 ms reichen
   möglicherweise nicht für GraalJS-Warm-up auf einer kalten JVM.
   Mögliche Lösung: Test wartet auf Status RUNNING bevor er cancelt,
   nicht auf einen Wallclock-Sleep.
2. **`cancel()` returnt false wenn Status bereits DONE/FAILED.** Wenn
   die JS-Endlosschleife trotz `while (true)` aus irgendeinem Grund
   sofort terminiert (z.B. weil GraalJS aus einem Cache antwortet),
   wäre der Status bereits final beim Cancel-Aufruf. Wenig wahrscheinlich
   bei `while (true)`.
3. **Bug in ScriptCortexExecutionService.cancel.** Wenn die Boolean-
   Semantik "wir haben tatsächlich abgebrochen" ist und der Service
   das Interrupt-Signal feuert aber nicht acked, könnte das die
   Rückgabe sein.

### Verifikations-Schritte

1. `ScriptCortexExecutionService.cancel(executionId)` lesen — was genau
   führt zu `false`-Rückgabe? (Status-Check, Interrupt-Dispatch-Result,
   …)
2. Pre-cancel-Status loggen: zwischen `executionService.start()` und
   `cancel()` einen `getStatus(executionId)`-Call einbauen, um zu sehen,
   in welchem Zustand der Service zum Zeitpunkt des Cancel-Aufrufs ist.
3. `Thread.sleep(500)` durch `pollUntil(... status == RUNNING)` ersetzen.
   Wenn der Test mit dem Polling grün wird, ist es ein Race im Test.
   Wenn er weiterhin rot ist, ist es ein Service-Bug.

### Priorität

Mittel — wenn `cancel()` in Produktion ähnlich unsicher meldet, könnte
das UX bei langlaufenden Scripts beeinträchtigen. Aber: zweite
Test-Methode in der gleichen Klasse (passiv-positiv Pfad) ist grün, der
Cancel-Pfad ist also nur in dem einen Edge-Case betroffen.

### Fix (2026-05-19)

`brain.log` zeigte:
```
DEBUG d.m.v.b.script.GraaljsScriptExecutor : ctx.close() raised after run:
  PolyglotException: Statement count limit of 1000000 exceeded.
  Statements executed 1000001.
```

GraalJS hat einen Default-Statement-Budget von 1M
(`GraaljsScriptExecutor.DEFAULT_STATEMENT_LIMIT`, konfigurierbar via
`vance.script.statements.*`). Die `while (true) { i++ }`-Schleife
beendet sich nach ~500 ms wegen dieses Limits — der Test sah dann beim
`cancel()` schon `state=failed` und der Service-Check
`if (!"running".equals(ex.state)) return false;` greift korrekt.

Es war also kein Service-Race, sondern ein **Test-Bug**: das vermeintlich
endlose Script war nicht endlos genug.

Fix: Test-Code-Header pragma `@statements 100000000` setzen (max laut
`ScriptEngineProperties.StatementLimits.max`). Zusätzlich:
`Thread.sleep(500)` durch `pollUntil(... state==running)` ersetzt, damit
der Test nicht auf Wallclock vertraut. Beide Methoden in
`ScriptCortexExecuteE2ETest` grün in 6 s.

---

## Geschichte

- 2026-05-18: Erstmaliger Suite-Lauf mit Ollama/qwen3:8b deckt Bug 1 und
  Bug 2 auf. ResilientChatStressTest-Wire-Name-Issue wird im selben
  Sitzungs-Patch direkt gefixt; die anderen beiden landen hier zum
  separaten Angehen.
