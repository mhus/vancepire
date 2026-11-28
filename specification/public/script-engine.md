# Vancetope — Script Engine

> Eine **Script Engine** ist die JVM-interne Laufzeit für Inline-Code, den Tools, Engines oder Recipes ausführen. v1 stellt **GraalJS als Library** bereit (JavaScript), gekapselt hinter zentralen `ScriptExecutor`-Services mit eigenem Host-API, Sandbox-Policy und Resource-Limits. Es gibt **zwei** unabhängige Implementierungen — eine im Brain-Server und eine im Foot-Client — mit unterschiedlichem Host-API, weil das verfügbare Tooling pro Seite unterschiedlich ist. Andere Sprachen (GraalPy) sind explizit nicht Bestandteil von v1.
>
> Siehe auch: [server-tools](server-tools.md) | [think-engines](think-engines.md) | [llm-resource-management](llm-resource-management.md) | [mcp-tool-routing](mcp-tool-routing.md)

---

## 1. Begriffe und Abgrenzung

| Begriff | Was es ist |
|---|---|
| **Script Engine** | Polyglot-Runtime (`org.graalvm.polyglot.Engine`). Singleton pro JVM, teuer im Aufbau, threadsicher. |
| **Script Context** | Pro-Run aufgebauter `org.graalvm.polyglot.Context`. Trägt Sandbox-Policy, Resource-Limits, Host-Bindings. Wird nach jedem Run geschlossen. |
| **Host-API** | In den Context injiziertes Java-Objekt, über das Scripts kontrollierten Zugriff auf Brain- bzw. Foot-Funktionen bekommen. Die Surface ist pro Seite unterschiedlich. |
| **Script Source** | Der ausgeführte Code-String. v1: nur JavaScript. Persistenz ist Sache des Aufrufers (Tool-Definition, Document, Recipe). |
| **ScriptExecutor (Brain)** | Spring-Bean in `vance-brain`. Alleiniger Einstiegspunkt für **Server-seitige** Script-Runs. Host-API: `vance.*` (Tools, Process-Spawn, Context, Log). |
| **ClientScriptExecutor (Foot)** | Spring-Bean in `vance-foot`. Alleiniger Einstiegspunkt für **Client-seitige** Script-Runs, getriggert vom Brain via Remote-Tool-Call. Host-API: `client.*` (nur lokales Client-Tooling). |

### 1.1 Zwei Engines, zwei Surfaces

Die zwei Executoren existieren heute schon als `JsEngine` (`vance-brain/.../tools/js/JsEngine.java`) und `ClientJsEngine` (`vance-foot/.../tools/js/ClientJsEngine.java`). Beide werden im Rahmen dieser Spec auf das neue Setup gehoben. Sie teilen sich die GraalJS-Library und die Sandbox-/Limits-Konvention, aber **nicht** das Host-API:

| Aspekt | Brain (`ScriptExecutor`) | Foot (`ClientScriptExecutor`) |
|---|---|---|
| Host-API-Namespace | `vance.*` | `client.*` |
| Tool-Surface | Server-Tool-Cascade (`vance.tools.call`) — kann **Client-Tools** über den Tool-Dispatcher mitansprechen, weil der Brain das Routing kennt | Nur **lokal registrierte Client-Tools** (z.B. `client_exec_run`, file-Tools). **Niemals** Server-Tools, weil der Foot keine kennt. |
| Process-Surface | `vance.process.spawn`, `vance.process.sendEvent` | — (Client kennt keine Think-Processes) |
| Context-Info | Tenant/Project/Session/Process | Foot-Identity (foot-id, optional Session-Hint), keine Process-ID |
| Module-Loading | v1: aus, **v2 offen** (Server-Umgebung im Docker-Image kontrollierbar — Modul-Pfade, Whitelist o.ä. denkbar) | v1+v2: **dauerhaft aus** (User-Maschine, kein definierter Modul-Pfad) |
| Aufruf-Trigger | Engine-/Recipe-/Tool-Call im Brain | Remote-Tool-Aufruf vom Brain via WebSocket (siehe [mcp-tool-routing](mcp-tool-routing.md)) |
| Code-Isolation | Pro-Run frischer Context | Pro-Run frischer Context |

Die Trennung ist **hart**: kein gemeinsames Maven-Modul, kein gemeinsames Interface. Die Spec definiert Konventionen, die für beide Seiten gelten; der Code ist pro Modul eigenständig (gemäß CLAUDE.md-Regel: `vance-foot` darf nicht von `vance-shared`/`vance-brain` abhängen, und `vance-api` darf keine Polyglot-Deps tragen).

**Abgrenzung zu Built-in Tools:** Tools wie `web_search` sind reiner Java-Code mit Tool-Schnittstelle — keine Script-Engine. Die Script Engine wird nur dort verwendet, wo Aufrufer-Code ausgeführt werden soll (Brain: `JavaScriptTool` für LLM-getriebene Berechnungen; Foot: `ClientJavaScriptTool` für lokale Skripte, die der Brain remote anstößt).

**Keine `ScriptEngineManager`-Brücke (JSR-223).** Die Engine wird direkt über die Polyglot-API instanziiert. Damit ist das Verhalten unabhängig davon, welche Engines im JDK-Classpath als Service gemeldet sind. Das gilt für Brain **und** Foot.

---

## 2. Engine-Setup

### 2.1 Dependency

GraalJS als Maven-Library. Wird im Workbench-Parent-POM (`repos/vance/server/pom.xml`) im `dependencyManagement` zentral gepflegt:

```xml
<dependency>
  <groupId>org.graalvm.polyglot</groupId>
  <artifactId>polyglot</artifactId>
</dependency>
<dependency>
  <groupId>org.graalvm.polyglot</groupId>
  <artifactId>js-community</artifactId>
  <type>pom</type>
  <scope>runtime</scope>
</dependency>
```

`vance-brain` **und** `vance-foot` ziehen die Deps; `vance-api`/`vance-shared` **nicht**. Versionen kommen aus dem Property `graaljs.version` im Parent-POM — Brain und Foot dürfen die Version nicht divergieren lassen.

**Kein** Rhino, **kein** Nashorn, **kein** `js-scriptengine` (JSR-223-Adapter). Auf beiden Seiten. Die heutigen Probe-und-Fallback-Pfade (`tryGraal()` / `tryRhino()`) in `JsEngine` und `ClientJsEngine` entfallen ersatzlos — die Library ist da oder der Build ist kaputt.

### 2.2 Engine-Singleton

```java
@Configuration
public class ScriptEngineConfig {
    @Bean(destroyMethod = "close")
    public Engine scriptEngine() {
        return Engine.newBuilder("js")
            .option("engine.WarnInterpreterOnly", "false") // läuft auf Stock-OpenJDK ohne Graal-JIT
            .build();
    }
}
```

**Eine** `Engine`-Instanz pro JVM. Engines sind teuer (Compiler-Setup), Contexts sind billig — also Engine teilen, Context pro Run neu. Brain-JVM und Foot-JVM haben jeweils ihre eigene `Engine`-Bean (eigener Spring-Context, eigene `@Configuration`-Klasse pro Modul) — die JVMs laufen ja getrennt.

### 2.3 Runtime-Annahmen

- Produktion läuft auf **Oracle GraalVM JDK 25** (`deployment/docker/brain/Dockerfile`) — mit JIT und mit der Heap-Grenze aus §3.5.8.
- Läuft auch auf Stock-OpenJDK 25 (z.B. Temurin in der CI) — dann **interpreted mode**, deutlich langsamer, und **ohne** Heap-Grenze (die Runtime kennt sie nicht, §3.5.8). Scripts sind kein Hot-Path.
- Läuft potenziell unter `native-image` — explizites Goal, aber kein CI-Gate in v1. Falls native-image jemals Pflicht wird, sind die Reflektion-Hints für die Host-API in `META-INF/native-image/` mitzuliefern.

---

## 3. Sandbox / HostAccess / Resource-Limits

### 3.1 HostAccess-Policy

```java
HostAccess hostAccess = HostAccess.newBuilder()
    .allowAccessAnnotatedBy(HostAccess.Export.class)   // nur @Export-Methoden sichtbar
    .allowImplementationsAnnotatedBy(HostAccess.Implementable.class)
    .allowMapAccess(true)
    .allowListAccess(true)
    .allowArrayAccess(true)
    .allowIterableAccess(true)
    .allowIteratorAccess(true)
    .denyAccess(Class.class)   // keine Reflektion über JS
    .denyAccess(System.class)
    .build();
```

**Allow-List, kein Allow-All.** Nur Methoden mit `@HostAccess.Export` sind aus JS aufrufbar. Damit ist die `vance.*`-Surface die einzige offizielle Brücke.

### 3.2 Context-Builder

```java
Context ctx = Context.newBuilder("js")
    .engine(scriptEngine)
    .hostAccess(hostAccess)
    .allowAllAccess(false)
    .allowIO(IOAccess.NONE)
    .allowCreateThread(false)
    .allowNativeAccess(false)
    .allowHostClassLoading(false)
    .allowHostClassLookup(name -> false)
    .allowExperimentalOptions(false)
    .allowEnvironmentAccess(EnvironmentAccess.NONE)
    .resourceLimits(resourceLimits)
    .build();
```

Alle gefährlichen Features explizit aus. Wenn ein zukünftiger Use-Case eine Erweiterung braucht (z.B. `IOAccess` für Read-Only-Zugriff auf einen Workspace-Pfad), wird die Policy in `ScriptExecutor` an *einer* Stelle erweitert — nicht pro Aufrufer.

### 3.3 Resource-Limits

```java
ResourceLimits limits = ResourceLimits.newBuilder()
    .statementLimit(STATEMENT_LIMIT, null)   // CPU-Bremse, default z.B. 1_000_000
    .build();
```

Zusätzlich harter Wall-Clock-Timeout durch externen Watchdog: Aufruf in einem `ExecutorService.submit(...)` mit `future.get(timeout)`; bei Timeout `ctx.close(true)` (cancel-running).

Heap-, CPU-Zeit- und String-Längen-Grenze pro Context: §3.5.8.

### 3.4 Lifecycle pro Run

1. `ScriptExecutor` baut frischen `Context`
2. `vance`-Host-Object via `ctx.getBindings("js").putMember("vance", api)` injiziert
3. `Source` aus dem User-Code (`Source.newBuilder("js", code, "<run>").build()`)
4. `ctx.eval(source)` im Watchdog-Future
5. `ctx.close()` im `finally`-Block

Kein Context-Pooling, keine Re-Use. Pro Run alles neu — verhindert Cross-Run-Leaks (`globalThis`-Mutationen, kompromittierte Prototypen, etc.).

**Host-Surface-Check im Minimal-Gate (seit 2026-10):** `HactarService.validate` scannt zusätzlich deterministisch alle `vance.*`-Member-Zugriffe gegen die echte Host-Oberfläche (Reflexion auf die `@HostAccess.Export`-Felder/-Methoden von `VanceScriptApi` — kann nicht driften). Unbekannte Member: **ERROR** bei Call-Syntax (`vance.bogus(…)` — exakt der Punkt, an dem es zur Laufzeit stirbt), **WARN** bei Bare-Reads. Kommentare werden zuvor grob gestrippt (`//` nur ohne führenden `:`, damit URLs in Strings überleben). Ohne den Check starben Halluzinationen wie `vance.sleep(...)` erst im EXECUTING (`TypeError: Unknown identifier`) — obwohl Slart authored und deep-validate lief (Live-Fund 4): das LLM kennt die exakte Host-Oberfläche nicht zuverlässig, Syntax+Header+Allowlist können Member-Zugriffe nicht sehen. Der Check sitzt im minimalen Gate → Slart-Authoring (Draft-Validierung mit Recovery-Runde) und Hactar-LOADING (fail-fast vor dem ersten Statement) sehen dieselben Issues.

**Console-Live-Tap (seit 2026-10):** `ScriptRequest` trägt einen optionalen `consoleLineConsumer` — jede abgeschlossene Zeile (`\n`-terminiert) wird beim Schreiben durchgereicht (Callback-Fehler werden geschluckt: ein Live-Konsument darf den Lauf nie killen). Der Default ist null (kein Tap) — alle historischen Call-Sites nutzen den 13-arg-Kompat-Konstruktor. Konsument: Hactars `HactarConsoleLog` (Zeilen-Ring, 100 Zeilen, Kick resettet) — die Live-Hälfte der Console-Sichtbarkeit: der persistierte `consoleTail` existiert erst am Terminal, mid-run ist der Ring die einzige aktuelle Quelle.

**`vance.sleep(ms)` (seit 2026-10):** Der Sandbox fehlt jede Warte-Primitive — kein `setTimeout` (kein Event-Loop, Top-Level läuft bis zum Ende), ein Busy-Wait verbrennt das Statement-Limit. `vance.sleep(ms)` schläft den Eval-Thread und ist bewusst interruptibel: ein Runner-Stop (`hactar_stop`, Timeout-Watchdog) unterbricht, der Executor mappt auf CANCELLED. Negativ/Null returnet sofort.

**Console-Capture (seit 2026-10):** Der Context läuft mit expliziten `out`/`err`-Streams auf einen gekappten In-Memory-Puffer (`ConsoleCapture`, Tail-Buffer 64 KB, oldest-half-drop bei Overflow; `out` und `err` teilen sich einen Puffer — chronologische Reihenfolge bleibt erhalten). Ohne die Streams ginge `console.log`/`console.error` auf den JVM-stdout (Container-Log), unsichtbar für jede Aufrufer-Fläche. Der Tail reist auf dem `ScriptResult` (`consoleOutput`) und auf der `ScriptExecutionException` (`consoleOutput()`) mit — Hactars Identität zeigt ihn in Terminal-Note, Status-Block und `//hactar`; der Persist-Cap auf dem Hactar-State liegt bei 8 KB. Pre-Eval-Fehler (Header-Parsing, Capability-Check) passieren vor dem Context-Bau und tragen daher keinen Console-Output. Zusätzlich installiert der Executor einen **Default-Log-Tee** für `vance.log.*`: Ohne Tee läuft der strukturierte Script-Logger nur auf SLF4J — derselbe Befund wie bei `console.*`. Der Tee schreibt `[<stream>] <line>` in dieselbe Capture (chronologisch mitgemischt); ein bereits aktiver Caller-Tee (Script Cortex) wird nicht angetastet und auch nicht im finally des Executors geräumt.

### 3.5 Script-Header — Per-Script Overrides

Jeder Script-Source darf am Anfang einen **JSDoc-Block-Kommentar** mitliefern, in dem der Author die Runtime-Parameter seines Scripts deklariert. Der `ScriptHeaderParser` liest **genau einen** Block — den ersten — und ignoriert alles danach. Damit lebt das „dieses Script braucht 10 Minuten und ruft `doc_write`"-Wissen mit dem Code, statt aus separaten Frontmatter-Quellen zusammengesammelt zu werden.

```js
/**
 * Chapter-loop orchestrator for school-essay-script-loop-kit.
 *
 * @description School-essay chapter-loop orchestrator
 * @version     1.2.0
 * @timeout     30m
 * @statements  500k
 * @requiresTools  process_spawn, doc_write
 * @allowTools     process_spawn, doc_write, doc_read
 */
(function () {
    // …
})();
```

#### 3.5.1 Tag-Allowlist v1

| Tag | Wert | Wirkung |
|---|---|---|
| `@timeout` | Duration (`30s`, `10m`, `1h`, blanke Zahl = Sek) | Wall-Clock-Timeout für diesen Run. Klemmt gegen `vance.script.timeout.max`. |
| `@statements` | Anzahl (`100k`, `5M`, `1_000_000`) | GraalJS `ResourceLimits.statementLimit`. Klemmt gegen `vance.script.statements.max`. |
| `@maxResultNodes` | Anzahl (`100k`, `5M`, `1_000_000`) | Obergrenze für die Anzahl Array-Elemente + Objekt-Member, die aus dem Return-Wert des Scripts materialisiert werden. Schützt beim Result-Marshalling gegen OOM durch ein riesiges Return-Array; `ScriptExecutionException(RESOURCE_EXHAUSTED)` bei Überschreitung. Klemmt gegen `vance.script.result.max`. Die zugehörige Rekursionstiefe (`vance.script.result.maxDepth`, Default 64) fängt zusätzlich zyklische Return-Werte (`a.self=a`) ab, bevor der Stack überläuft. |
| `@maxHeapMemory` | Größe (`64MB`, `512KB`, `1GB`, blanke Zahl = Bytes) | Heap-Grenze dieses Laufs (`sandbox.MaxHeapMemory`). Darf `vance.script.limits.max-heap-memory` nur **unterschreiten**; ein höherer Wert wird auf die Grenze geklemmt + warn-log. |
| `@maxCpuTime` | Duration (wie `@timeout`) | CPU-Zeit-Grenze dieses Laufs (`sandbox.MaxCPUTime`). Darf `vance.script.limits.max-cpu-time` nur **unterschreiten**; höher → geklemmt + warn-log. |
| `@allowTools` | Komma- oder Whitespace-getrennte Tool-Namen | Whitelist für `vance.tools.call`. Der Executor schneidet diese gegen die `effectiveAllowedTools` des aufrufenden Process — die schmälere Liste gewinnt. |
| `@requiresTools` | Komma- oder Whitespace-getrennte Tool-Namen | Pre-Flight-Check: alle hier deklarierten Tools müssen im effektiven Allow-Set sein, sonst `ScriptExecutionException(MISSING_CAPABILITY)` **vor** dem Eval. |
| `@description` | Free-Text bis Zeilenende | Cortex-Editor-Liste, Audit. |
| `@version` | Semver-String | Cortex-Diff-Anzeige, Audit. |

**`@server` ist kein Parser-Tag.** Die Cortex-Toolbar entscheidet an einer wertlosen `@server`-Zeile im Header, ob sie „▶ Run JS" und „✨ Update" überhaupt anbietet ([cortex.md](cortex.md) §5.1) — seit im selben Editor auch Frontend-JS liegt, ist die Endung dafür kein Beleg mehr. Der `ScriptHeaderParser` kennt den Tag **nicht** und `scripts/execute` prüft ihn nicht: eine Durchsetzung hier bräche jedes Bestandsskript (Guards, Kit-Skripte, `hactar_run`, Scheduler tragen ihn nicht). Weil `TAG_PATTERN` einen Wert verlangt, fällt die wertlose Zeile still durch — kein Unknown-Tag-Warn. Wer den Tag hier aufnimmt, muss beides zugleich klären: optionale Werte im Parser **und** die Migration der Bestandsskripte.

Bewusst **nicht** in v1: `@require`/`@import` (externe Libs — Sandbox-Loch), `@fixture` (Dry-Run-Input für Deep-Thought, kommt mit der Engine), `@maxSpawnDepth`/`@deterministic`/`@author`/`@retries` (alle v2+). Phase 4 (`specification/public/skills.md` §13.4) hat den Roadmap-Slot dafür.

#### 3.5.2 Parser-Regeln

- **Erster Block gewinnt.** Nur der erste `/** … */`-Block oberhalb des ersten ausführbaren Statements wird gelesen. Mehrere Header-Blöcke = Warn-Log + nur den ersten verwenden; spätere Blöcke sind reguläre Doku.
- **Tag-Format:** `^\s*\*?\s*@(\w+)\s+(.+?)\s*$` pro Zeile. Führendes `*` (JSDoc-Continuation) wird vor dem Match entfernt.
- **Unknown Tags:** warn-log mit `tag, value, scriptName`. Keine Exception — der Author lernt aus der Warnung, das Script läuft weiter mit Defaults.
- **Malformed Wert:** (`@timeout abc`, `@statements -1`) → `ScriptExecutionException(INVALID_HEADER, "tag=… value=… reason=…")` **vor** Eval.
- **Mehrfaches gleiches Tag:** letzter Wert gewinnt + warn-log. Vermeidet stille Inkonsistenzen.

#### 3.5.3 Duration-Format

- Bare Zahl: Sekunden — `300` = 5 min
- Suffix `s`/`m`/`h` — `30s`, `10m`, `1h`
- Underscore-Tausender-Separator erlaubt: `100_000`, `1_000_000`
- Suffix `k`/`M` für Statement-Zahlen (nicht Durations) — `500k` = 500_000, `1M` = 1_000_000

#### 3.5.4 Liste-Format

Tool-Listen (`@allowTools`, `@requiresTools`) sind komma- ODER whitespace-getrennt. Beides parst zur gleichen `Set<String>`. Doppelte Einträge werden dedupliziert. Leerstring → leere Liste.

#### 3.5.5 Effektive Limits — Klemmungs-Regel

Pro Limit (`timeout`, `statementLimit`):

```
effective = clamp(
    header  ?? caller-supplied  ?? settings.default  ?? code-default,
    settings.min,
    settings.max
)
```

Header-Wert über `settings.max` wird auf `settings.max` geklemmt + warn-log mit Original- und Klemm-Wert. Header-Wert unter `settings.min` wird ebenso geklemmt. Aufrufer (z.B. `SkillScriptTool`) liefert das Caller-Supplied weiter; das ist NUR Fallback wenn der Header nichts sagt.

#### 3.5.6 Effektive Tool-Allow-Liste

`effectiveAllow = process.allowedTools ∩ (header.allowTools ?? process.allowedTools)`

Ein Header kann nur **einschränken**, nicht erweitern. Der `ContextToolsApi`, der ans Script geht, sieht die geschnittene Liste. Tool-Calls auf nicht-erlaubte Namen werfen `ToolException("not allowed: <name>")` wie auch sonst. Ein leeres `allowedTools` heißt **unrestricted**, nicht „nichts erlaubt".

Quer dazu liegt der **Scope-Level** des Laufs: in `TRIGGER_SCOPED`-Läufen (Scheduler, Hook, Event) sind alle `@SpawnTool`-markierten Tools — `process_spawn`, `workflow_start`, die `scheduler_*`/`event_*`/`hook_*`-Familien — unabhängig vom Allow-Set abgelehnt. Vollständige Liste und Begründung in `trigger-actions.md` §8.

#### 3.5.7 application.yaml-Konfiguration

```yaml
vance:
  script:
    timeout:
      default: 30s          # wenn weder Header noch Caller-Param was sagt
      min:     1s
      max:     1h           # harter Cap, Header-Wert darüber wird geklemmt
    statements:
      default: 1_000_000
      min:     1000
      max:     100_000_000
    result:                   # Result-Marshalling-Grenzen (Return-Wert)
      default: 1_000_000      # Node-Cap (Array-Elemente + Objekt-Member), @maxResultNodes-Default
      min:     1000
      max:     100_000_000    # harter Cap, Header-Wert darüber wird geklemmt
      maxDepth: 64            # Rekursionstiefe beim Marshalling; fängt zyklische Return-Werte
    capabilities:
      enforceRequires: true # @requiresTools-Check beim Load — wenn false,
                            # defer to runtime ToolException
    limits:                   # Sandbox-Grenzen während der Ausführung (§3.5.8)
      max-heap-memory: 256MB  # sandbox.MaxHeapMemory; @maxHeapMemory darf nur verengen
      max-cpu-time: 60s       # sandbox.MaxCPUTime; @maxCpuTime darf nur verengen
      max-string-length: 33554432  # js.string-length-limit (Zeichen)
```

Settings sind per-Tenant überschreibbar via `SettingService` unter den Keys `vance.script.timeout.default`, `vance.script.timeout.max`, `vance.script.statements.default`, `vance.script.statements.max`, `vance.script.result.default`, `vance.script.result.max`, `vance.script.result.maxDepth`. So kann ein Tenant-Admin enge Caps setzen ohne Recompile.

Die `result`-Grenzen bremsen nur das **Result-Marshalling**. Speicher und CPU **während der Ausführung** begrenzt §3.5.8.

#### 3.5.8 Sandbox-Grenzen während der Ausführung

`vance.script.limits.*` ist reine **Betreiber-Config** (kein Tenant-Setting): Ein Tenant darf die Grenzen nicht anheben. Der Script-Header kann nur verengen (`@maxHeapMemory`, `@maxCpuTime`).

| Property | GraalJS-Option | Wirkung |
|---|---|---|
| `max-heap-memory` (256 MB) | `sandbox.MaxHeapMemory` | Speicher, den der Context hält. Überschreitung → Context wird abgebrochen, `ScriptExecutionException(RESOURCE_EXHAUSTED)`. |
| `max-cpu-time` (60 s) | `sandbox.MaxCPUTime` | Verbrauchte CPU-Zeit. Warten auf Tool-Calls zählt nicht — das deckt der Wall-Clock-`timeout`. → `RESOURCE_EXHAUSTED`. |
| `max-string-length` (32 Mi Zeichen) | `js.string-length-limit` | Größter String. Fängt eine einzelne Riesen-Allokation, bevor die Heap-Prüfung sie sieht. → `RangeError: Invalid string length` im Script. |

- Die Optionen laufen unter der Standard-Policy `TRUSTED` mit dem geteilten Engine und der eigenen `HostAccess`. Eine strengere Sandbox-Policy ist dafür nicht nötig.
- **Die Heap-Grenze gibt es nur auf der Oracle-GraalVM-Runtime** (Produktion, `deployment/docker/brain/Dockerfile`). Auf anderen JDKs (z.B. Temurin in der CI) lehnt GraalJS die Option beim Bauen des Contexts ab. `ScriptSandboxLimits` prüft das einmal beim Erzeugen des Executors und lässt die Option dann weg (warn-log), statt jeden Lauf scheitern zu lassen. CPU- und String-Grenze wirken auf beiden.
- **Die Heap-Prüfung läuft periodisch:** Ein kurzer Allokations-Burst kann die Grenze überschreiten, bevor der Context abgebrochen wird. Sie ist ein Deckel für anhaltenden Verbrauch, kein harter Stopp pro Allokation. Eine harte Trennung vom Brain-Heap gäbe erst die Policy `ISOLATED` (bewusst nicht umgesetzt, `planning/multi-tenant-isolation.md` §3.5).
- **Selbsttest beim Start:** `ScriptSandboxSelfTest` lässt nach `ApplicationReadyEvent` Probe-Scripts gegen den Engine laufen und loggt, ob Heap- und CPU-Grenze tatsächlich greifen (`Script sandbox self-test passed` bzw. `FAILED`).

#### 3.5.9 Fehler-Klassen

Ergänzen `ScriptExecutionException.ErrorClass`:

- `INVALID_HEADER` — Parser hat ein malformed Tag-Wert gefunden. Message nennt Tag + Wert + Grund.
- `MISSING_CAPABILITY` — `@requiresTools` deklariert Tools, die nicht im effektiven Allow-Set sind. Message listet die fehlenden Namen. Wirft **vor** Eval, kein Token-Verbrauch für ein Script das eh nicht laufen kann.

`HOST_EXCEPTION` / `GUEST_EXCEPTION` / `RESOURCE_EXHAUSTED` / `TIMEOUT` / `CANCELLED` bleiben unverändert.

#### 3.5.10 Was passiert ohne Header

Header ist **optional**. Script ohne Header bekommt die gesamte Default-Kette: Caller-Param > Settings-Default > Code-Default. Bestehende Aufrufer (`JavaScriptTool`, `SkillScriptTool`, `ScriptedToolFactory`, `ScriptActionExecutor` — der auch Ursahook-Scripts fährt) müssen nichts umstellen.

### 3.6 Node-Bibliotheken (`require`)

Opt-in über `vance.script.require.enabled` (Default `false`). Ein Script, das `@workspaceRoot` oder `@requires` trägt, bekommt `require()` aus einem Node-RootDir des Projekts (Default-Label `_jsengine`); ohne diese Tags bleibt es bei `IOAccess.NONE`.

- **Lesbar ist nur `<RootDir>/node_modules/`** — read-only, Symlinks aus dem Baum heraus werden abgewiesen. Das RootDir-Verzeichnis selbst ist erreichbar (GraalJS prüft seine CommonJS-Wurzel), Dateien direkt darin (`package.json`, Lockfile, alles andere) nicht.
- **`@requires`** listet Registry-Pakete: `name` oder `name@range` (`lodash@^4`, `@scope/pkg`), komma- oder whitespace-getrennt, ohne Leerzeichen in einem Range. Alles, was npm als Pfad, URL, Git-Quelle, Alias oder Option lesen würde (`file:…`, `./x`, `git+ssh://…`, `https://…`, `x@npm:y`, `--…`), ist ein `INVALID_HEADER` (`NpmPackageSpec`).
- **Nachinstallation:** Fehlt ein `@requires`-Paket in `node_modules`, installiert `ScriptLibraryProvisioner` es vor dem Lauf — RootDir bei Bedarf angelegt, pro RootDir serialisiert. Ein vorhandenes Paket gilt als erfüllt, die Version wird nicht gegen den Range geprüft. Die Installationszeit geht vom Wall-Clock-`timeout` ab; ist er aufgebraucht → `TIMEOUT`. Scheitert die Installation → `MISSING_CAPABILITY`. So kommt die Ablage nach einem Pod-Wechsel ohne Agent zurück (`planning/multi-tenant-isolation.md` §4.6).
- **npm-Aufruf** (`ScriptLibraryProvisioner`, Script-Bibliotheken für `@requires`): nur Registry-Specs, Spec hinter `--`, `--ignore-scripts`, Registry auf der Kommandozeile (`vance.script.libraries.registry`), npm-Binary nur aus der Konfiguration (`vance.script.libraries.*`) — nie aus RootDir-Metadaten. Eine Installation über dem Größenlimit wird zurückgenommen. (Der Runner hat für `node`-RootDirs dieselben Regeln auf seiner Seite.)

---

## 4. Host-API

Die Surface ist pro Seite unterschiedlich (siehe §1.1). Beide folgen denselben Prinzipien: **Java-POJO** mit `@HostAccess.Export`-Methoden, identitäts-tragende Felder kommen aus dem `ExecutionContext` (vom Aufrufer gesetzt), **nicht aus Script-Parametern**. Damit kann ein Script seinen Scope nicht verlassen.

### 4a. Brain — `vance.*`

```js
// Tools — ruft denselben Tool-Dispatcher wie LLM-Tool-Calls
const result = vance.tools.call("web_search", { query: "graaljs sandboxing" });

// Tool-Discovery — was darf dieses Script rufen? (effektive Allow-Liste
// des gebundenen Process minus trigger-scoped Denials)
vance.tools.list();            // string[] — sortierte Tool-Namen
vance.tools.has("file_write"); // boolean — Einzel-Check

// File-Adapter — ergonomische, capability-geprüfte Wrapper über die
// file_*-WorkTarget-Tools (dispatchen auf das aktive WorkTarget des Process).
if (vance.files.isEnabled()) {          // = tools.has("file_read")
  const text = vance.files.read("data.csv");  // → content-String (null wenn fehlt)
  const full = vance.files.readRaw("data.csv"); // → volles file_read-Result-Map
  vance.files.write("out.csv", sorted);       // → file_write
  vance.files.list("sub");                    // → file_list
}
// read/write/list werfen ScriptHostException, wenn isEnabled() false ist —
// kein stiller No-op. vance.files umgeht die Restriction NICHT: fehlen die
// file_*-Tools im Allow-Set des Process, bleibt der Adapter deaktiviert.

// Process-Spawn — dünner Wrapper über tools.call("process_spawn", ...)
const handle = vance.process.spawn({ recipe: "analyze", task: "..." });

// Magrathea — start ist ein Wrapper über tools.call("workflow_start", …),
// `name` geht durch die _vance/workflows/-Cascade, `path` startet exakt
// dieses Dokument im eigenen Projekt (workflows.md §8.8).
const run = vance.workflow.start({
  path: "workflows/helloworld.yaml", params: { ticket: "T-42" }
});
vance.workflow.status(run.workflowRunId);  // Snapshot aus der Journal-
                                           // Projektion, null wenn unbekannt
vance.workflow.current;                    // der eigene Run — nur im
                                           // script_task, sonst null. Read-only.
// Hinweis: sendEvent ist v1 nicht im API — es gibt aktuell kein passendes
// Tool dafür. Wer Events an Sibling-Processes schicken will, ruft direkt
// das jeweilige Tool über vance.tools.call(...).

// Read-only Scope-Info
vance.context.tenantId;     // String
vance.context.projectId;    // String
vance.context.sessionId;    // String, ggf. null
vance.context.processId;    // String — der Process, der den Run ausgelöst hat

// Strukturiertes Logging — landet im Process-Log, nicht in stdout
vance.log.info("step done", { count: 3 });
```

`vance` ist ein Java-POJO `VanceScriptApi` in `vance-brain`.

**Was die Brain-API NICHT tut (v1)**

- Kein direkter Mongo-Zugriff (kein `vance.mongo`, keine `*Repository`-Bindings).
- Kein Service-Bean-Zugriff (keine Spring-Bean-Lookups via Script).
- Kein Filesystem (`vance.fs`-Subsystem ist v2-Thema, sobald Workspace-Tools final sind).
- Keine HTTP-Surface jenseits dessen, was Tools ohnehin können.
- Kein WebSocket-Senden vom Script.

Wenn ein Script Funktionalität braucht, die in dieser Surface nicht existiert: **Tool bauen** (Built-in oder Server-Tool), nicht die Surface erweitern. Die Schleuse ist absichtlich eng.

Die Ausnahme ist eng gefasst und jedes Mal zu begründen: eine Surface bekommt nur etwas, das **kein** Tool sein soll. `vance.settings`/`vance.secret` lesen Werte, die ein LLM nicht sehen darf; `vance.workflow.status` liefert einen Run-Snapshot, den ein Agent laut `plans`-Manual ausdrücklich *nicht* pollen soll — ein Tool wäre genau die Einladung dazu. Alles, was ein LLM auch dürfen soll, bleibt ein Tool und wird von der Surface höchstens gewrappt (`vance.process.spawn`, `vance.workflow.start`, `vance.files.*`); dadurch greifen Allow-Set, Quoten und die trigger-scoped Spawn-Sperre unverändert.

**Permission/Quota-Pfad**

`vance.tools.call(...)` delegiert an denselben `ToolDispatcher`, den auch der LLM-Tool-Loop nutzt. Damit greifen automatisch:

- Tool-Resolution durch die Server-Tool-Cascade (Project → `_tenant` → Built-in)
- `enabled`/`primary`-Flags
- Recipe-Restriktionen (`allowedTools…`-Liste des Parent-Process)
- Quoten-Buckets aus [llm-resource-management](llm-resource-management.md)
- Tenant-Isolation
- **Client-Tool-Routing** über WebSocket (siehe [mcp-tool-routing](mcp-tool-routing.md)) — das Script muss nicht wissen, ob ein Tool lokal im Brain oder remote im Foot läuft

Ein Script kann also **nichts**, was der ausführende Process im LLM-Tool-Loop nicht auch könnte.

### 4b. Foot — `client.*`

```js
// Lokal registrierte Client-Tools — was der Foot dem Brain bei Bootstrap gemeldet hat
const out = client.tools.call("client_exec_run", { command: "ls", cwd: "/tmp" });
client.tools.call("client_file_read", { path: "/tmp/foo.txt" });

// Read-only Foot-Identity
client.context.footId;       // String — wer dieser Foot ist
client.context.sessionId;    // String, ggf. null — Session-Hint vom Brain-Aufruf
client.context.requestId;    // String — eindeutige ID des Remote-Calls, für Logging-Korrelation

// Logging — landet im Foot-Log und wird via WebSocket an den Brain-Process zurückgespiegelt
client.log.info("script step", { handled: 7 });
```

`client` ist ein Java-POJO `ClientScriptApi` in `vance-foot`.

**Surface-Beschränkung — hart:**

- **Nur lokale Client-Tools** sind sichtbar. Der `ClientToolService` im Foot kennt seine eigenen Tools (`client_exec_run`, `client_file_*`, `client_javascript`, …). Diese Liste ist die einzige Quelle für `client.tools.call`.
- **Keine** Server-Tools, **keine** Process-Surface, **keine** Recipes. Der Foot kennt diese Konzepte schlicht nicht und soll sie auch nicht durch Script-Code "erfinden".
- Skript läuft im Kontext eines Brain-getriggerten Remote-Tool-Calls. `client.context.requestId` ist der Schlüssel, mit dem der Brain das Ergebnis dem ursprünglichen Tool-Call zuordnet.

**Was die Foot-API NICHT tut (v1+v2):**

- Kein WebSocket-Direktzugriff (kein `client.brain.send(...)`). Kommunikation geht ausschließlich über Tool-Calls und Tool-Result.
- Kein Module-Loading. Auf User-Maschinen gibt es keinen verlässlichen Modul-Pfad — die Surface bleibt dauerhaft eine flache Source.
- Kein direkter Service-Bean-Zugriff im Foot.

### 4c. Fehler-Mapping (beide Seiten)

- Java-Exception in Host-Methode → JS-`Error` mit `name` = Java-Klassen-Simple-Name, `message` = `getMessage()`. Stacktrace wird **nicht** in JS exponiert.
- JS-Exception (uncaught) → Executor fängt `PolyglotException`, wrapt in `ScriptExecutionException` mit `errorClass` (`HOST_EXCEPTION`, `GUEST_EXCEPTION`, `RESOURCE_EXHAUSTED`, `TIMEOUT`, `CANCELLED`).
- Aufrufer (`JavaScriptTool` im Brain bzw. `ClientJavaScriptTool` im Foot) entscheidet, wie er die Exception ans LLM bzw. an das Tool-Result weiterreicht.

---

## 5. Aufruf-Site

Zwei eigenständige Services — kein gemeinsames Interface, weil `vance-foot` nicht von `vance-brain`/`vance-shared` abhängen darf und `vance-api` keine Polyglot-Dep tragen darf. Die Verträge sind **strukturell parallel**, aber separat erklärt:

### 5a. Brain — `ScriptExecutor`

```java
public interface ScriptExecutor {
    ScriptResult run(ScriptRequest request);
}

public record ScriptRequest(
    String language,            // "js" — andere werden in v1 abgelehnt
    String code,
    @Nullable String sourceName, // für Stacktraces, default "<run>"
    ExecutionContext executionContext,
    Duration timeout            // default aus Settings
) {}

public record ScriptResult(
    @Nullable Object value,     // null wenn Script kein Wert liefert
    Duration duration,
    long statementsExecuted     // aus ResourceLimits, falls verfügbar
) {}
```

- Liegt in `vance-brain` unter `de.mhus.vance.brain.script` (final Path beim Implementieren konkretisieren). Ersetzt `JsEngine`.
- **Einziger Einstiegspunkt** im Brain. Niemand außer `ScriptExecutor` baut `Context`/`Engine`-Objekte.
- `ExecutionContext` trägt Tenant/Project/Session/Process plus Quoten-Bucket. Pflicht-Parameter — keine Default-Construction ohne Scope.
- Settings für Limits (Statement-Limit, Default-Timeout) via [settings-system](settings-system.md), Scope-Cascade. Defaults im Code.
- `language != "js"` → `IllegalArgumentException`. Sprung-Punkt für spätere GraalPy-Erweiterung; bewusst restriktiv in v1.

### 5b. Foot — `ClientScriptExecutor`

```java
public interface ClientScriptExecutor {
    ClientScriptResult run(ClientScriptRequest request);
}

public record ClientScriptRequest(
    String language,            // "js"
    String code,
    @Nullable String sourceName,
    ClientExecutionContext executionContext,  // footId, optional sessionId, requestId
    Duration timeout
) {}

public record ClientScriptResult(
    @Nullable Object value,
    Duration duration,
    long statementsExecuted
) {}
```

- Liegt in `vance-foot` unter `de.mhus.vance.foot.script`. Ersetzt `ClientJsEngine`.
- **Einziger Einstiegspunkt** im Foot.
- `ClientExecutionContext` trägt nur Foot-relevante Felder — kein Tenant, kein Project, kein Quoten-Bucket. Diese Konzepte gehören zum Brain.
- Aufgerufen wird der Executor ausschließlich vom `ClientJavaScriptTool`, das wiederum vom Brain via WebSocket-Tool-Routing getriggert wird (siehe [mcp-tool-routing](mcp-tool-routing.md)).
- `language != "js"` → `IllegalArgumentException`.

**Hinweis zur Code-Duplikation:** Die zwei Records und Service-Klassen sind strukturell ähnlich, aber bewusst getrennt. Ein gemeinsames Modul würde die Dependency-Regeln aus CLAUDE.md verletzen. Die Duplikation ist überschaubar (~50 Zeilen) und stabil — Änderungen an Brain-spezifischen Konzepten (Quoten, Scope) ziehen den Foot **nicht** mit.

### 5c. Script-Quelle: Inline-String vs. File

Primär-Eingabe ist **immer** ein String (`ScriptRequest.code`). Damit bleibt die Sandbox dicht (`IOAccess` muss nicht geöffnet werden) und die Aufrufer-Identität für „wer darf welche Datei lesen" bleibt im Java-Code, nicht im Polyglot-Context.

**Brain-Convenience.** Der Brain-`ScriptExecutor` bekommt eine zweite Methode für File-Loading:

```java
default ScriptResult runFile(Path path, ExecutionContext ctx, Duration timeout) {
    String code = Files.readString(path, StandardCharsets.UTF_8);
    return run(new ScriptRequest("js", code, path.toString(), ctx, timeout));
}
```

- Reine Convenience: liest die Datei mit JVM-Rechten und delegiert an `run(...)`.
- `sourceName = path.toString()` → Stacktraces tragen den echten Pfad.
- Kein neuer Code-Pfad, keine zweite Eval-Variante. Insbesondere **kein** GraalJS-`Source`-aus-`File`-Zweig — der Polyglot-Context sieht nur Strings.
- Aufrufer ist verantwortlich, dass der Pfad gelesen werden darf (z.B. nur aus einem Whitelist-Verzeichnis im Docker-Image, sobald §8 v2 das eröffnet). Die Methode validiert nicht.

**Source-Caching** ist explizit out-of-scope. Wenn dasselbe Script wiederholt läuft und Parsing-Latenz misst, bauen wir später ein eigenes `CompiledScript`-Konzept — aber erst, wenn ein konkreter Use-Case das fordert.

**Foot.** `ClientScriptExecutor` bekommt **keine** File-Variante. Foot-Skripte kommen ausschließlich als String aus dem Remote-Tool-Call vom Brain — es gibt keinen vertrauenswürdigen Foot-Pfad. Wenn ein Foot-Skript Files lesen will, geht das über ein Client-Tool (`client_file_read`), nicht über den Script-Loader.

---

## 6. Tools auf den Executoren

### 6a. Brain — `JavaScriptTool`

Bestandsbau (`vance-brain/.../tools/js/JavaScriptTool.java`), wird auf den `ScriptExecutor` umgezogen.

- Tool-Schema unverändert: `{ "code": "...", "timeoutMs": 5000 }` (oder analog).
- Tool-Implementation ruft nur noch `scriptExecutor.run(...)` mit dem aktuellen `ExecutionContext`.
- Kein eigener `ScriptEngine`-/Polyglot-Code mehr im Tool, kein `JsEngine`-Singleton mehr.
- Tool-Result enthält `value` (JSON-serialisierbar gemacht — komplexe Objects via `JSON.stringify`-Konvention im Script bzw. Mapper im Tool) und Fehler-Info.

### 6b. Foot — `ClientJavaScriptTool`

Neu (oder Refactor des bisherigen Foot-seitigen JS-Tool-Pfads, der heute `ClientJsEngine` nutzt).

- Wird via `ClientToolService` registriert und beim Bootstrap an den Brain gemeldet (Tool-Inventory-Sync, siehe [mcp-tool-routing](mcp-tool-routing.md)).
- Tool-Schema analog Brain: `{ "code": "...", "timeoutMs": 5000 }`.
- Implementation ruft `clientScriptExecutor.run(...)` mit dem `ClientExecutionContext` aus dem Remote-Call.
- Tool-Result wird über die WebSocket-Tool-Antwort an den Brain zurück gereicht — der Brain mappt es in den `vance.tools.call`-Result-Pfad bzw. den LLM-Tool-Loop.
- Kein eigener Polyglot-Code, kein `ClientJsEngine`-Singleton mehr.

### 6c. Aufräumen

`JsEngine` und `ClientJsEngine` als Klassen werden mit der Implementierung dieser Spec **gelöscht**. Sie haben keine Daseinsberechtigung mehr neben den Executoren — gleichzeitige Co-Existenz ist explizit nicht vorgesehen.

---

## 7. Unit-Tests

Pflicht-Tests, die mit der Implementierung gemeinsam landen. **Beide Seiten** kriegen ihre Test-Suite — Brain-Tests in `vance-brain/src/test/java/de/mhus/vance/brain/script/`, Foot-Tests in `vance-foot/src/test/java/de/mhus/vance/foot/script/`. Die Strukturen 7.1–7.7 gelten für **beide** Suites; foot-spezifische Abweichungen sind in §7.8 ergänzt.

### 7.1 Executor-Test (happy paths)

- `run_returnsPrimitiveValue` — `42;` ergibt `ScriptResult.value == 42` (Wert des letzten Ausdrucks; ein top-level `return` wäre ein SyntaxError).
- `run_returnsString` — String-Roundtrip.
- `run_returnsNullForVoidScript` — Script ohne Rückgabewert.
- `run_executesMultipleStatements` — Variablen, Schleifen, normales JS.
- `run_durationIsMeasured` — `duration > Duration.ZERO`.

### 7.2 Sandbox-Tests (must-fail)

- `run_deniesJavaTypeAccess` — `Java.type('java.lang.System')` wirft `PolyglotException` (kein `Java`-Builtin sichtbar).
- `run_deniesFileIo` — Versuch eines `java.io.File`-Zugriffs schlägt fehl.
- `run_deniesThreadCreation` — `new Thread(...)` bzw. Worker-Konstrukte sind blockiert.
- `run_deniesProcessExec` — `Java.type('java.lang.Runtime').getRuntime().exec(...)` wirft.
- `run_deniesReflection` — Zugriff auf `Class`-Objekt eines Host-Objects schlägt fehl.
- `run_deniesEnvAccess` — `process.env`-artige Zugriffe sind nicht da bzw. liefern leer.

### 7.3 Resource-Limit-Tests

- `run_aborts_onStatementLimitExceeded` — `while(true){}` führt zu `ScriptExecutionException(RESOURCE_EXHAUSTED)` innerhalb des erwarteten Zeitfensters.
- `run_aborts_onWallClockTimeout` — Script mit langer Polyglot-Operation hinter `timeout=200ms` wird via `ctx.close(true)` abgebrochen.
- `run_doesNotLeakContext_onTimeout` — nach Timeout sind keine offenen `Context`-Referenzen mehr (Smoke-Check über Engine-State, falls API verfügbar; sonst Mock-Verifikation auf `close`).

### 7.4 Host-API-Tests

Brain (`vance.*`):

- `vanceContext_isReadable` — `vance.context.tenantId` liefert den Wert aus `ExecutionContext`.
- `vanceContext_isReadOnly` — Zuweisung `vance.context.tenantId = 'x'` wirft (oder no-op, je nach GraalJS-Strict-Mode — Test fixiert das gewünschte Verhalten).
- `vanceTools_call_dispatchesToToolDispatcher` — Mock-Dispatcher; verifiziert, dass Tool-Call mit korrektem `ExecutionContext` weitergereicht wurde, **niemals** mit script-übergebenen Tenant/Project-Werten.
- `vanceTools_call_returnsToolResult` — Roundtrip einer `Map<String,Object>`-Antwort als JS-Object.
- `vanceTools_call_unknownTool_throwsInJs` — fehlendes Tool wird in JS-`Error` umgesetzt, fängt sich mit `try/catch`.
- `vanceTools_call_respectsRecipeRestrictions` — Tool, das im Recipe-Filter blockiert ist, wirft auch via Script (Mock-Dispatcher meldet Block).
- `vanceProcess_spawn_dispatchesToProcessService` — analoges Mock-Setup für `process.spawn`.
- `vanceLog_info_writesToProcessLogger` — Mock-Logger erhält Eintrag mit korrektem Process-Kontext.

Foot (`client.*`):

- `clientContext_isReadable` — `client.context.footId` liefert den Wert aus `ClientExecutionContext`.
- `clientContext_isReadOnly` — Zuweisung schlägt fehl bzw. ändert nichts.
- `clientTools_call_dispatchesToClientToolService` — Mock; verifiziert, dass das Tool über den `ClientToolService` (nicht über einen Brain-Pfad) aufgerufen wird.
- `clientTools_call_unknownTool_throwsInJs` — Tool, das nicht im lokalen Inventory ist, wirft.
- `clientTools_call_doesNotExposeServerTools` — Test, dass kein "vance"-Namespace im Foot-Context existiert (`typeof vance === 'undefined'`).
- `clientLog_info_writesToFootLoggerWithRequestId` — Logger-Mock erhält die `requestId` des Remote-Calls.

### 7.5 Cross-Run-Isolation

- `run_doesNotShareGlobalsBetweenRuns` — erster Run setzt `globalThis.foo = 1`, zweiter Run sieht `typeof globalThis.foo === 'undefined'`.
- `run_doesNotShareHostBindingsBetweenRuns` — erster Run versucht `vance` zu überschreiben, zweiter Run hat das originale `vance`.

### 7.6 Fehler-Mapping

- `run_javaException_inHostMethod_isMappedToJsError` — Mock-Tool wirft `RuntimeException`, JS sieht `Error` mit erwarteter `message`, **kein** Stacktrace.
- `run_uncaughtJsError_isWrapped` — `throw new Error("boom")` wird zu `ScriptExecutionException(GUEST_EXCEPTION)`.

### 7.7 Was nicht getestet wird

Performance-Benchmarks, Heap-Leak-Stress, native-image-Kompatibilität — bewusst out-of-scope für die v1-Test-Suite. Native-image-Smoke-Test wird, wenn überhaupt, separat als CI-Gate aufgesetzt.

Tests dürfen den `Engine`-Singleton aus dem Spring-Context wiederverwenden (Test-Klasse mit `@SpringBootTest` oder explizit gebaute Engine in `@BeforeAll`). Pro Test-Methode ein frischer `Executor.run`-Call (genauso wie in Produktion).

### 7.8 Foot-spezifische Tests

Zusätzlich zu §7.1–§7.7:

- `clientExecutor_rejectsServerToolNames` — Aufruf von `client.tools.call("web_search", …)` (ein bekanntes Server-Tool) schlägt fehl, weil der Foot dieses Tool nicht lokal kennt. Verhindert, dass jemand „aus Versehen" Server-Surface in Client-Scripts erwartet.
- `clientExecutor_doesNotPersistAcrossRequests` — zwei aufeinanderfolgende Remote-Calls mit unterschiedlichen `requestId`s sehen einen frischen Context (analog zu §7.5, aber explizit für den Remote-Call-Pfad).

---

## 8. Bewusst NICHT in v1

- **GraalPy** — separate Spec, sobald ein konkreter Python-only-Tool-Bedarf existiert. Surface (`vance.*` / `client.*`) wäre dann sprachübergreifend identisch.
- **Module-Loading im Foot** — der Brain lädt npm-Pakete über §3.6 (opt-in); der Foot bekommt das **nicht** — auf User-Maschinen gibt es keinen verlässlichen Pfad. ESM-`import` aus dem Dateisystem gibt es auch im Brain nicht.
- **Persistente Script-Sessions** — kein Resume eines Contexts über Runs hinweg. Wer Zustand braucht, persistiert ihn explizit über Tools/Documents.
- **Streaming-Output** aus dem Script — Rückgabewert ist ein einzelnes Resultat. Logging via `vance.log` / `client.log` ist Side-Effect.
- **Sandbox-Policy `CONSTRAINED`/`ISOLATED`** — die Grenzen aus §3.5.8 laufen unter `TRUSTED`; ein eigener Isolate-Heap ist bewusst nicht umgesetzt (`planning/multi-tenant-isolation.md` §3.5).
- **Direkter Mongo-/Service-Bean-Zugriff** — nur über die `vance.*`-/`client.*`-Schleuse.
- **JSR-223-Brücke** — kein `ScriptEngineManager`-Pfad.
- **Geteiltes Script-Modul zwischen Brain und Foot** — bewusst getrennt gehalten (siehe §5).

---

## 9. Referenzen

- [server-tools](server-tools.md) — Tool-Cascade, an die `vance.tools.call` andockt
- [mcp-tool-routing](mcp-tool-routing.md) — Brain-zu-Foot-Tool-Routing, das den `ClientJavaScriptTool`-Pfad trägt
- [think-engines](think-engines.md) — Engine-Lifecycle, in dem Scripts indirekt laufen
- [llm-resource-management](llm-resource-management.md) — Quoten-Buckets, an die der Brain-Script-Aufruf hängt
- [settings-system](settings-system.md) — Defaults für Statement-Limit / Timeout
- GraalJS Polyglot-API: `org.graalvm.polyglot.Context`, `Engine`, `HostAccess`, `ResourceLimits`, `IOAccess`
