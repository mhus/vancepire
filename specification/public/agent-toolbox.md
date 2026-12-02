# Agent-Toolbox — Gebackenes vs. Selbst-Installiertes

> **Stand Vancepire:** Das Repository baut kein Brain-Image und kein Deployment. Kommandos laufen auf dem Runner
> (`server/vancepire-runner/Dockerfile`); was hier über den „Brain-Container" und Pods steht, beschreibt Vancetope.

> Die Toolchain des Brain-Containers hat zwei Schichten: eine kleine, deterministische Grundausstattung **im Image** (`gh`, Installer-Set, JDK 25 via GraalVM-Basis) und alles Weitere als **Laufzeit-Selbstversorgung des Agenten** — user-space, ohne Root, nach `/app/data/tools`, per `env.sh` boot-zeitig auf `PATH`. Der `VANCE_EXEC_ENV`-Marker sagt dem Agenten, welcher Ausführungskontext gerade gilt (Container vs. Workstation); dieses Dokument ist die Design-Referenz, das LLM-facing Muster (Befehle, Regeln) steht im Manual `self-installed-tools` (`_vance/manuals/`).

## 1. Zwei Schichten der Toolchain

| Schicht | Inhalt | Wer entscheidet |
|----------|--------|-----------------|
| **Image** | `gh`, Installer-Set (`curl`, `git`, `unzip`, `tar`, `zip`), JDK 25 (GraalVM, inkl. `javac`), Node 20 + npm, Python 3.12 + pip | Operator, per Dockerfile-Change + Redeploy |
| **Runtime** | JVM-Toolchains (Maven, Gradle, weitere Java-Versionen), statische Einzelbinaries | der Agent, on demand, im laufenden Pod |

Die Grenze ist bewusst so gezogen:

- **`gh` ist gebacken**, weil es ab der ersten Runde da sein muss — es ist das Standard-Interface zu GitHub (Issues, PRs, Releases, Clone-Credentials via `gh auth setup-git`) und damit oft genau das Tool, das *vor* der ersten Selbst-Installation gebraucht wird.
- **JDK/Maven sind nicht gebacken.** Die GraalVM-Basis ist bereits die **aktuelle LTS** (JDK 25) als volle JDK — `javac` inklusive; „aktuelles LTS-JDK installieren" ist durch die Basis abgedeckt. Maven & Co. sind hohe, bewegliche Massen auf dem Wire (vgl. die Layer-Disziplin im Dockerfile: „One RUN per concern, ordered most-stable-first"), aber geringe Installationskosten im User-Space — sie gehören in die Runtime-Schicht.
- **Das Installer-Set ist gebacken** (`curl`, `git`, `unzip`, `tar`, `zip`), damit die Selbstversorgung niemals an fehlenden Werkzeugen scheitert. Der Agent installiert die *Werkzeuge*, nicht die *Installer*.

**Zwei Image-Varianten** (ein Dockerfile, `ARG VARIANT`, Stufen `base` → `tools-solo` | `tools-cloud` → App):

| Image | Inhalt | RootDirs |
|---|---|---|
| `vancetope-brain` (`solo`) | alles oben, dazu ffmpeg, faster-whisper, yt-dlp | `local` |
| `vancetope-brain-cloud` (`cloud`) | JDK, Node 20 + npm (Script-Bibliotheken), Python 3.12 + `pymongo` (nur fürs Addon-Staging im Entrypoint), `curl`, `unzip`, bubblewrap — **kein** `gh`/`git`/`zip`, kein ffmpeg/whisper/yt-dlp (`tar` bringt das Basis-Image mit) | `off` (Image-Default) |

Im Cloud-Brain gibt es keine Exec-Jobs, also auch keine Selbstversorgung des Agenten; dieses Dokument beschreibt das Solo-Image. Die schweren Programme wandern dort in den Runner (`planning/multi-tenant-isolation.md` E9, O12). Was das Image tatsächlich trägt, leitet der Brain beim Start selbst ab (`PodCapabilities`, ein Probe-Lauf pro Programm) — nicht aus Konfiguration.

## 2. Ausführungskontexte und der Marker

`exec_run` läuft je nach Konstellation an grundverschiedenen Orten — ein Manual, das nur einen davon beschreibt, wäre auf den anderen **falsch** statt nur nutzlos:

| Kontext | Wo läuft `exec_run` | Marker |
|---|---|---|
| **A. Deployed Brain, RUNNER-Target** | im Container | `VANCE_EXEC_ENV=container` |
| **B. Lokaler Dev-Brain (IDE, MacBook)** | auf der Workstation des Entwicklers | unset |
| **C. Deployed Brain, CLIENT-Target** | auf dem Rechner des Users via foot (`client_exec_run`) | unset |

**Der Marker:** `ENV VANCE_EXEC_ENV=container` im brain-Dockerfile. Er ist ein bewusstes First-Class-Signal statt Pfad-Heuristik: gesetzt = Kommandos laufen im Image, unset = Workstation. **Ein Wert genügt** für docker-compose wie k8s, weil das Manual Persistenz gegen die **Pod-Lebenszeit** formuliert, nicht gegen konkrete Volume-Mounts — gibt das Deployment später persistenten Storage unter `/app/data`, bleibt die Formulierung unverändert korrekt, nur die Wiederholungshäufigkeit der Installationen sinkt.

**Sealed-Exec-Vertrag:** Der Marker steht in der INHERITABLE-Basis der `ExecEnvPolicy` (Sealed-by-default, Issue #62) — `exec_run`-Kinder sehen ihn also immer, sonst wäre der Container für das Manual ununterscheidbar von einer Workstation. Die Toolchain-Variablen des `env.sh`-Hooks (`SDKMAN_DIR`, `SDKMAN_CANDIDATES_DIR`, `JAVA_HOME`, `MAVEN_OPTS`, `GRADLE_USER_HOME`, `PIP_CACHE_DIR`, ggf. `GH_TOKEN`) sind bewusst **kein** Basis-Default, sondern liegen als `VANCE_EXEC_ENV_ALLOW` (=`vance.exec.env.allow`) im brain-Dockerfile neben dem Marker — alles andere, vor allem die Credentials der Deployment-Env, bleibt den Subprozessen vorenthalten.

Kontext B und C teilen sich den Workstation-Zweig des Manuals (brew/apt, ask-first, kein `/app/data`). Der Unterschied: In C steht mit der foot-Sandbox bereits ein **Mechanismus-Gatter** (deny→allow→ask, Default-Deny — siehe foot-sandbox.md) vor jeder Installation; in B gibt es kein Gatter, dort trägt die Prompt-Disziplin („ask first") die gleiche Last allein.

## 3. Der Tool-Ort und seine Lebenszeit

Der Container mountet `/app/data` und `/app/logs`; im k8s-Deployment (der Test-Server) sind beide **`emptyDir`**. Daraus folgt der Vertrag:

- `/app/data/tools` ist der agent-beschreibbare Tool-Ort **für die Lebenszeit des Pods**: Container-Restarts im selben Pod überlebt er, **jeder Rollout wischt ihn**. Selbst-Installationen sind damit **Cache, kein Besitz** — wiederholbar per gepinnter Befehlsfolge, die das Manual selbst bereithält. Das Manual (in `vance-defaults`, in jedem Tenant) *ist* der Persistenzlayer für das Install-Wissen.
- **`HOME` (`/app`) ist strenger verboten als das Tools-Verzeichnis:** Pod-FS stirbt sogar beim Container-Restart und zählt zusätzlich zur Node-Ephemeral-Quota — volle Node-Disk ist ein k8s-**Eviction**-Pfad. Caches gehören deshalb aktiv auf `/app/data` gelenkt (`MAVEN_OPTS=-Dmaven.repo.local=…`, `PIP_CACHE_DIR=…`), nicht nach `~/.m2` und Konsorten.
- **RootDirs sind kein Tool-Ort** — nicht wegen Ephemeralität, sondern weil sie projekt-scoped sind und mit dem Projekt verschwinden: Ein 300-MB-JDK im RootDir frisst Projekt-Platz und geht mit dem Projekt. (Auf dem Runner liegen RootDirs unter `/app/data/workspaces`, im selben Volume wie `/app/data/tools` — Checkouts/venvs/node_modules und Tools teilen ein deklariertes Budget.)
- **Per-Pod, nicht per-Tenant:** `/app/data` ist pro Pod. Ein zweiter Pod installiert seine eigene Kopie beim ersten Bedarf; eingerechnete Duplikation, alternativ Synchronisation wäre teurer.
- **Zugriff nur über `exec_run`:** Die `runner_file_*`-Tools sind auf den RootDir konfiniert und erreichen `/app/data` bewusst nicht. Das Exec-Isolations-Feature (work-target.md §8, bubblewrap) schaltet bei Aktivierung die Install-Pfade mit ab.

## 4. Die `env.sh`-Mechanik

`/app/data/tools/env.sh` ist eine Agent-geschriebene Datei mit `export`-Zeilen (`PATH`, `JAVA_HOME`, `MAVEN_OPTS`, ggf. `GH_TOKEN`). Der Entrypoint (Phase 2b) sourced sie **vor** dem JVM-Start:

- Die Exporte landen in der Prozess-Umgebung der JVM und damit in jedem `runner_exec_run`-Kindprozess — ein installiertes Tool ist nach dem **nächsten Container-Restart** pod-weit auf `PATH`, ohne per-Call-PATH-Handgriffe.
- **Syntax-Guard:** Der Entrypoint prüft die Datei mit `sh -n`, bevor er sie sourced. Eine kaputte `env.sh` darf das Brain-Boot nicht kosten — sie wird mit Warnung übersprungen; Folge ist, dass alle Selbst-Installationen von PATH verschwinden, bis jemand die Datei repariert. Der Manual-Disziplin „append-only, eine Zeile pro Tool" ist genau das Gegenmittel.
- Bis zum Restart setzt der Agent `PATH` im Call selbst (`exec_run` erlaubt volle Shell-Syntax, hat aber bewusst keinen env-Parameter).
- Ein neuer Pod startet mit leerem Tools-Verzeichnis: kein `env.sh`-Inlining verspricht dort etwas, was nicht mehr da ist.

## 5. Pflichten des Agenten

Die Regeln sind LLM-facing im Manual `self-installed-tools` festgehalten; die Design-Begründung hier:

| Regel | Warum |
|-------|-------|
| Versionen pinnen, nie `latest` | Reproduzierbarkeit; jedes Modell lädt sonst still etwas anderes |
| Keine parallelen Installationen | sdkman ist nicht nebenläufigkeitssicher |
| Alte Versionen räumen, Caches lenken | Das Volume ist ein Budget, geteilt mit den RootDirs und Exec-Logs; Node-Eviction ist ein harter Kill-Pfad |
| `gh`-Token pro Call, nicht persistieren | `env.sh` liegt im Klartext auf dem Volume; persistente Tokens nur auf ausdrücklichen Wunsch des Users |
| Nur `/app/data/tools` anfassen | „Cleanup" jenseits des eigenen Verzeichnisses trifft Projektdaten |
| Auf der Workstation: ask-first | Kein Gatter vor einer Installation auf der Maschine eines Menschen (Kontext B); in C greift die foot-Sandbox |

## 7. Grenzen & verworfene Alternativen

- **Kein Homebrew (im Container):** Default-Prefix braucht Root, Custom-Prefix ist unsupported, bräuchte eine Build-Toolchain, die das Slim-Image nicht hat, ~1 GB Masse. sdkman + statische Binaries decken denselben Bedarf mit zwei Curl-Aufrufen. Auf der Workstation ist brew natürlich das Mittel der Wahl — der Marker entscheidet.
- **Kein sdkman-Template im Image:** Alles unter `/app/data` wird vom Volume-Mount überdeckt — eine gebackene Kopie wäre unsichtbar. Der Bootstrap-Installer (`get.sdkman.io`) ist der eine bewusst akzeptierte Runtime-Download; danach installiert sdkman selbst.
- **Kein PVC statt emptyDir (Stand heute):** hätte Node-Pinning, Storage-Klassen-Diskussion und ReadWriteOnce-Kanten gebracht und ein Brain-seitiges Persistenz-Versprechen gegeben, das es nicht mehr gibt. Upgrade-Pfad bleibt offen: Der Vertrag „Tools unter `/app/data/tools`, Formulierung gegen die Pod-Lebenszeit" übersteht einen späteren PVC-Tausch unverändert.
- **Kein zweiter Marker-Wert fürs k8s:** das Agenten-Verhalten unterscheidet sich nicht, nur die Erwartungshaltung — und die ist bereits defensiv formuliert.
- **Supply-Chain-Restrisiko:** Die Laufzeit-Selbstversorgung bedeutet, dass das LLM Binaries aus dem Netz lädt und ausführt. Mitigation: gepinnte Releases als Manual-Pflicht, unprivilegierter User ohne Root, Container-Grenze, opt-in bubblewrap-Isolation. Ein deterministisches Gesamt-Image wäre nur mit Verlust der Selbstversorgung zu haben.
- **Image-Änderungen bleiben die Ausnahme:** Jede gebackene Ergänzung kostet einen Redeploy aller Pods. Die Schwelle fürs Einbacken ist: „ab der ersten Runde nötig" (gh) oder „sonst geht gar keine Selbstversorgung" (Installer-Set).

## 8. Verweise

- Manual: `vance-brain/src/main/resources/vance-defaults/_vance/manuals/self-installed-tools.md`
- Umsetzung des Runner-Images: `server/vancepire-runner/Dockerfile`
- Ausführungsorte: work-target.md (CLIENT/RUNNER/DAEMON, §8 Isolation) · foot-Gatter: foot-sandbox.md · Runner: `readme/runner.md`
