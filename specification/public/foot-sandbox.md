# Vancetope — Foot Sandbox

> Permission-Gate für die brain-getriebenen **File-** und **Exec-Tools** des Foot-CLI. Jeder eingehende `client-tool-invoke` wird gegen eine zentrale Regel-Policy geprüft: `deny` → `allow` → andernfalls **interaktive Rückfrage** im REPL (erlauben/verbieten, einmal/immer). Ohne Sandbox (`--no-sandbox`) läuft alles ungeprüft. Der Schutz fängt Versehen ab — er ist **keine** OS-Sicherheitsgrenze.
>
> **Zweite Implementierung:** Die Facelift-Desktop-App (Electron, „Vancetope“) implementiert Verhalten und Policy-Schema **1:1 nach dieser Spec** — Gate im Electron-Main-Process, ASK als nativer Dialog statt REPL, Policy pro Facelift-Account in der Desktop-Config statt der zentralen Foot-Datei. Deltas: [desktop-agent-tools](desktop-agent-tools.md) §5.
>
> Siehe auch: [websocket-protokoll](websocket-protokoll.md) | [work-target](work-target.md) | [tool-availability](tool-availability.md)

---

## 1. Zweck

Das Foot-CLI stellt dem Brain lokale Capabilities bereit: Dateizugriff (`client_file_*`) und Shell-Ausführung (`client_exec_run`) auf der User-Maschine. Ohne Schutz darf das Brain — und damit das LLM — jeden Pfad lesen/schreiben und jeden Befehl starten. Die Sandbox setzt ein Gate davor: der User definiert, was ohne Rückfrage erlaubt bzw. verboten ist; alles Übrige wird interaktiv erfragt.

**Abgrenzung — was die Sandbox NICHT ist:** Command-Matching auf einem Shell-String (`rm -rf /; curl x | sh`, `$(…)`, Pipes, env-Expansion) ist prinzipiell umgehbar. Die Sandbox ist **Schutz vor Versehen + user-in-the-loop-Bestätigung**, keine kryptografische oder OS-Level-Sicherheitsgrenze (kein seatbelt/landlock/Container). Wer eine harte Isolation braucht, kapselt das Foot in einen Container.

Die Sandbox ist **rein client-seitig** (Foot). Brain-seitige Tools (`work_*`, `doc_*`) sind davon nicht betroffen.

## 2. Modus

Die Sandbox ist per **Default an**. Drei Abschaltwege:

- CLI-Flag `--no-sandbox` (auf `vance-foot`),
- `permissions.sandbox: false` in der zentralen Config,
- bei abgeschalteter Sandbox sind **alle** Pfade und Befehle frei.

**`--no-sandbox` schlägt die Datei.** Das Flag deaktiviert die Sandbox auch dann, wenn die Config (oder ein lokales Projekt-File) `sandbox: true` setzt. Begründung: der Operator, der das Binary auf seiner Maschine startet, darf bewusst eskapieren — ein Projekt-File kann das nicht verhindern.

Ist die Sandbox beim Start aus, gibt das Foot eine rote, dreizeilige Rahmen-Warnung aus (siehe §9).

## 3. Geltungsbereich

Pro eingehendem Tool-Call entscheidet der Tool-Name über die **Domäne**:

| Tool | Domäne | Geprüftes Subjekt |
|---|---|---|
| `client_file_*` (`read`/`write`/`edit`/`list`/`grep`/`find`/`count`/`head_tail`) | **paths** | Parameter `path` (leer → CWD `.`) |
| `client_file_delete` | **delete** | Parameter `path` — **eigene Domäne**, siehe §3.1 |
| `client_exec_run` | **commands** | Parameter `command` |
| alles andere | — | **immer erlaubt** |

Nicht im Geltungsbereich (immer durchgelassen): die Exec-Job-Inspektion (`client_exec_status`/`_tail`/`_kill`/`_stat`), `client_javascript` sowie dynamisch geladene Pack-Tools (REST/MCP). Diese haben in v1 kein Gate — eigene Vertrauensgrenze.

### 3.1 Warum Löschen eine eigene Domäne hat

`client_file_delete` trägt einen `client_file_*`-Namen, wird aber **nicht** gegen die `paths`-Regeln geprüft. Der Grund ist der Bedeutungsunterschied zwischen den Regeln, die ein Nutzer tatsächlich schreibt, und dem, was er damit meint: wer `allow: ["~/projects/**"]` setzt, erlaubt dem Agenten, in seinem Projektbaum zu **lesen und zu schreiben** — nicht, ihn zu **leeren**. Lägen beide Operationen in derselben Domäne, wäre jede Lese-Freigabe implizit eine Lösch-Freigabe, und zwar rückwirkend für alle bereits geschriebenen Configs.

Deshalb: **Allow-Regeln fürs Löschen stehen separat** unter `delete.allow`. Ohne eine solche Regel endet jeder Löschversuch bei `ASK` (§6), also bei der Rückfrage — nie bei einem stillen `ALLOW`.

**Deny kaskadiert dagegen sehr wohl.** Ein Pfad, der unter `paths.deny` oder im Deny-Floor (§5.2) liegt, ist auch nicht löschbar; `delete.deny` verschärft zusätzlich. Ein Verbot muss für jede Operation gelten, sonst wäre es keins.

Die Brain-Seite sieht davon nichts: sie ruft den Wrapper `file_delete`, der je nach Work-Target auf `client_file_delete` oder `runner_file_delete` dispatcht (`specification/public/work-target.md`).

## 4. Config-Ablage

### 4.1 Zwei Quellen

- **Zentral** `~/.vancetope/permissions.yaml` — die volle Policy des Users (allow + deny + `sandbox`). Override der Datei via Property `vance.permissions.file`.
- **Lokal** `./.vancetope/permissions.yaml` (CWD) — **nur Verschärfung**. Override via `vance.permissions.local-file`.

Das projekt-lokale `.vancetope/` ist ansonsten für gewöhnliche lokale Config gedacht; Permissions liegen bewusst getrennt in der eigenen `permissions.yaml`.

### 4.2 Tightening-only Merge

Die lokale Datei darf die Policy nur **strenger**, nie weiter machen:

| Aspekt | Verhalten |
|---|---|
| `paths.deny` / `commands.deny` / `delete.deny` (lokal) | an die zentralen Denies **angehängt** |
| `paths.allow` / `commands.allow` / `delete.allow` (lokal) | **ignoriert** (würde weiten) |
| `sandbox: true` (lokal) | **erzwingt** Sandbox an (auch wenn zentral `false`) |
| `sandbox: false` (lokal) | **ignoriert** (kann nicht abschwächen) |

Resolve-Regel: Sandbox ist an, wenn die zentrale Config nicht explizit `false` sagt; ein lokales `sandbox: true` zieht zusätzlich auf an. Eine **fehlende** lokale Datei hat keinen Effekt (das `sandbox`-Feld ist nullable, der POJO-Default zwingt nichts).

### 4.3 Schema

```yaml
# ~/.vancetope/permissions.yaml  (zentral — volle Policy)
permissions:
  sandbox: true
  paths:
    deny:  ["/etc/**"]                                # Floor (~/.ssh etc.) ist implizit
    allow: ["~/projects/**", "./**"]
  commands:
    deny:  ["^\\s*rm\\s+-rf\\s+/", "\\|\\s*sh\\b"]     # Regex auf command-String
    allow: ["^git( |$)", "^ls( |$)", "^cat ", "^sed -n"]
  delete:                                           # nur client_file_delete (§3.1)
    deny:  ["~/projects/**/src/**"]                 # optional, verschärft zusätzlich
    allow: ["~/projects/scratch/**"]                # fehlt die Regel → jedes Löschen fragt nach

# ./.vancetope/permissions.yaml  (lokal — nur Verschärfung; allow/sandbox:false ignoriert)
permissions:
  sandbox: true
  paths:
    deny: ["./dist/**"]
  commands:
    deny: ["^git push"]
  delete:
    deny: ["./**"]                                  # in diesem Projekt gar nicht löschen
```

## 5. Matching

- **Pfade — Glob.** Eine Pfad-Regel ist ein Glob (`~/projects/**`, `/etc/**`, `./build/*`). `~` expandiert zum Home, relative Globs gegen die CWD; gematcht wird gegen den **kanonischen** Subjekt-Pfad.
- **Commands — Regex.** Eine Command-Regel ist ein `java.util.regex`-Pattern, geprüft per `find()` gegen den rohen Command-String. Anchoring (`^`/`$`) bestimmt der Regel-Autor. Ein kaputtes Pattern bricht das Laden mit klarer Meldung (fail-fast).

### 5.1 Pfad-Kanonisierung (Bypass-Schutz)

Der Subjekt-Pfad wird **vor** dem Matching kanonisiert: `~` expandiert, relativ gegen CWD aufgelöst, `.`/`..` kollabiert (`normalize`), Symlinks via `toRealPath` aufgelöst (Fallback auf normalisiert-absolut, wenn das Ziel noch nicht existiert — ein Write auf eine neue Datei ist legitim, der `..`-Kollaps ist da bereits passiert). Ohne diesen Schritt umginge `~/foo/../.ssh/id_rsa` jede `~/.ssh/**`-Deny-Regel.

### 5.2 Default-Deny-Floor

Ein gebündelter, **nicht überschreibbarer** Deny-Floor wird immer zusätzlich zu den Datei-Regeln ausgewertet:

```
~/.ssh/**   ~/.aws/**   ~/.gnupg/**   ~/.vancetope/**
```

Damit schützt eine fehlende/leere Config schon ab Werk Credentials, und ein versehentliches `allow: ["~/**"]` kann diese Pfade nicht freischalten.

## 6. Auswertung

Pro Tool-Call ergibt sich ein Verdict `ALLOW` / `DENY` / `ASK`:

1. Sandbox aus → `ALLOW`.
2. Tool außerhalb des Geltungsbereichs → `ALLOW`.
3. Subjekt bestimmen (Pfad kanonisieren bzw. Command lesen; leerer Command → `DENY`).
4. **deny** matcht → `DENY` (hart, **keine** Rückfrage).
5. **allow** matcht → `ALLOW`.
6. nichts matcht → `ASK`.

Für die `delete`-Domäne läuft Schritt 4 über **zwei** Listen — erst `paths.deny` inklusive Floor, dann `delete.deny` — und Schritt 5 ausschließlich über `delete.allow`. Ein Treffer in `paths.allow` bringt hier also nichts; das ist genau die Asymmetrie aus §3.1.

`ASK` löst die interaktive Rückfrage aus (§7). Ein `DENY` aus Schritt 4 fragt **nie** — das ist der Sinn einer Deny-Regel. Bei abgelehntem Call meldet das Foot dem Brain einen klaren `denyReason` (Pfad/Command + ob Deny-Regel oder fehlende Allow-Regel).

## 7. Interaktive Rückfrage

Trifft ein Call auf `ASK`, zeigt das Foot ein Menü im REPL und blockiert, bis der User antwortet:

```
🔒 Permission required: client_file_write
   path: /home/me/projects/x/out.txt
   [1] allow once   [2] allow always   [3] deny once   [4] deny always
```

- **allow once / deny once** — gilt nur für diesen einen Call, kein gespeicherter Zustand.
- **allow always / deny always** — schreibt zusätzlich eine **exakte** Regel in die zentrale `~/.vancetope/permissions.yaml` (§8) und lädt die Policy neu; künftige identische Subjekte werden automatisch aufgelöst.

**Timeout & Fallback:** Das Menü hat 25 s Zeit (knapp unter dem ~30 s-Tool-Timeout des Brain). Läuft es ab → `DENY`. Steht **keine** interaktive Oberfläche bereit → sofort `DENY`, ohne Menü, mit einer WARN-Logzeile (Tool + Subjekt) für die Auditierbarkeit. Das wird **explizit** entschieden: bei `--no-ui` / Daemon setzt `VanceFootCommand` vor dem Connect `PermissionService.setInteractive(false)` — so denied schon ein früher Tool-Invoke automatisch, statt auf eine Eingabe zu blockieren, die nie kommt (zusätzlich greift der Fallback „kein REPL attached").

**Serialisierung:** Es ist immer nur **eine** Rückfrage gleichzeitig aktiv (Mutex). Eine zweite, die den Slot nicht rechtzeitig bekommt, wird abgelehnt.

## 8. Persistenz von „immer"

„always"-Antworten werden **ausschließlich** in die zentrale Datei geschrieben (die lokale ist read-only Projekt-Tightening). Die Regel ist ein **exakter Match**:

- **Pfad:** der kanonische Pfad selbst, als Glob ohne Wildcards (matcht genau diesen Pfad).
- **Command:** `^\Q<command>\E$` (`Pattern.quote`) — matcht exakt diesen String.

Breitere Regeln (Verzeichnis-Globs, Command-Präfixe) schreibt der User von Hand in die `permissions.yaml`. Das Schreiben ist idempotent; bestehende Regeln bleiben erhalten.

## 9. Startup-Warnung

Ist die Sandbox beim Start aus (per Flag oder Config), gibt `vance-foot` direkt vor dem Prompt eine rote, fett umrahmte dreizeilige Warnung aus:

```
┌──────────────────────────────────────────────────────────────────┐
│ ⚠  SANDBOX DISABLED — all file & exec commands run unrestricted.   │
└──────────────────────────────────────────────────────────────────┘
```

Auch headless (Daemon/`--no-ui`) wird die Zeile emittiert (geht dann ins Log/stdout).

## 10. Architektur

Package `de.mhus.vance.foot.permission`:

| Komponente | Rolle |
|---|---|
| `PermissionConfig` | YAML-gebundenes POJO (`sandbox` nullable `Boolean`, `paths`/`commands` mit `allow`/`deny`) |
| `PermissionConfigLoader` | liest zentral + lokal, baut `effectiveConfig()` (Tightening-Merge), `loadPolicy()`, `appendRule()` (always-Writer) |
| `PermissionPolicy` | immutable, kompilierte Matcher; `evaluatePath` / `evaluateCommand` → `PermissionDecision` |
| `PermissionPaths` | `canonicalize()` (Bypass-Schutz) + `globMatcher()` |
| `PermissionService` | Runtime-Holder: Sandbox-Status + aktive Policy, `reload()`, `disableSandbox()` |
| `PermissionPrompt` | implementiert `InteractivePermissionResolver`: Menü, Timeout, headless→deny, always→persist+reload |
| `PendingPermissionPrompt` | Cross-Thread-Handoff WS↔REPL (`ArrayBlockingQueue(1)`, `ReentrantLock`-Mutex) |
| `InteractivePermissionResolver` | Interface, das das `tools`-Gate vom UI-lastigen Prompt entkoppelt |

Das Gate selbst ist `de.mhus.vance.foot.tools.ClientSecurityService.permit(toolName, params)`, das in `ClientToolService.dispatch` vor jedem Tool-Aufruf liegt. Die rote Box rendert `ChatTerminal.printBoxed`; das CLI-Flag sitzt in `VanceFootCommand` (`--no-sandbox`).

### 10.1 Thread-Modell & Deadlock-Vermeidung

`client-tool-invoke` läuft inline auf dem WebSocket-Empfangs-Callback. Eine `ASK`-Rückfrage **blockiert** diesen Callback bis zur Antwort (oder 25 s). Das ist konsistent mit dem bestehenden Verhalten — ein `client_exec_run` blockiert den Callback heute schon bis zu 15 s.

Die Antwort des Users wird in `ChatInputService` **auf dem REPL-Eingabe-Thread, vor dem Async-Chat-Executor** abgefangen (`PendingPermissionPrompt.offerAnswer`) und nie ans Brain oder den Slash-Dispatcher geroutet. Das ist zwingend: der Async-Executor hängt typischerweise im Chat-Roundtrip fest, dessen Tool-Call genau auf diese Antwort wartet — würde die Antwort dort eingereiht, entstünde ein Deadlock.

### 10.2 Bekannte v1-Grenzen

- Antwort + Tool-Laufzeit können zusammen das ~30 s-Tool-Timeout des Brain überschreiten; das Tool läuft lokal trotzdem zu Ende. Kein „pending"-Heartbeat ans Brain in v1.
- Hot-Reload der Datei nur beim Boot und nach jedem „always"-Write; kein File-Watcher.
- `client_javascript` und Pack-Tools (REST/MCP) sind in v1 ungated.

## 11. Exec-Isolation (opt-in)

Das Command-Gate (§6) entscheidet, **ob** ein Befehl laufen darf — es begrenzt aber nicht, **worauf** er zugreift (Regex auf dem Shell-String ist durch Quoting, `$HOME`, Subshells umgehbar). Wer den Dateisystem-Zugriff eines erlaubten Befehls hart einsperren will, aktiviert **Exec-Isolation**: der Befehl läuft dann in einem OS-Isolations-Wrapper (bubblewrap, sandbox-exec, Container, …) statt direkt unter `/bin/sh -c`.

Isolation und Gate sind **orthogonal**: erst Allow/Deny/Ask, dann läuft der erlaubte Befehl isoliert.

### 11.1 Konfiguration

```yaml
permissions:
  exec:
    isolation:
      mode: custom            # none (default) | custom
      workdir: "./"           # einziger beschreibbarer Pfad ({workdir})
      # {cmd} = Original-Command (ein argv-Element), {workdir} = aufgelöster Pfad
      wrapper: "bwrap --ro-bind /usr /usr --ro-bind /bin /bin --ro-bind /lib /lib
                --bind {workdir} {workdir} --chdir {workdir} --unshare-net
                /bin/sh -c {cmd}"
```

- `mode: none` (Default) → Befehl läuft unverändert unter der Plattform-Shell.
- `mode: custom` → `ClientExecutorService` baut die **argv** aus dem `wrapper`-Template: Whitespace-getrennt tokenisiert, `{workdir}` inline ersetzt, `{cmd}` als **ein** argv-Element (damit das innere `sh -c {cmd}` den vollen Befehl als ein Argument parst). Das Template wird **nie** von einer Shell re-interpretiert → der Wrapper selbst ist nicht command-injectable.

### 11.2 Aktivierungs-Bedingungen

Isolation ist nur aktiv, wenn **alle** gelten: Sandbox an (`--no-sandbox` schaltet auch die Isolation ab), `mode: custom`, und das `wrapper`-Template enthält den `{cmd}`-Platzhalter. Ist das Template ungültig (leer / kein `{cmd}`), wird Isolation mit einem Error-Log **deaktiviert** — das Allow/Deny/Ask-Gate greift weiterhin, der Befehl läuft dann nur unisoliert.

### 11.3 Local-Tightening

Wie bei den Regeln (§4.2) darf die lokale Datei nur verschärfen, hier asymmetrisch: die **zentrale** Isolation ist maßgeblich; ein lokales `./.vancetope/permissions.yaml` kann Isolation nur **einführen**, wo zentral keine definiert ist — es kann die zentrale weder abschalten (`mode: none` wird ignoriert) noch ihren Wrapper ersetzen.

### 11.4 Caveats & Alternative

Isolation bricht bewusst Befehle, die Host-Pfade/Env/Netz brauchen — das ist der Zweck, aber Reibung. Env-Expansion und Subshells löst erst der Kernel/Container auf, nicht das Gate. Wer „Scratch-confined exec" ohne lokalen Wrapper will: das **WorkTarget WORK** führt `exec` server-seitig in einem Scratch-RootDir aus (anderes Trust-Modell — siehe [work-target](work-target.md)).

**v2 (geplant):** bequeme Presets `mode: bwrap | docker | sandbox-exec` mit Plattform-Detection und klarer Fehlermeldung bei fehlendem Wrapper-Binary.
