# Vancetope — Per-Scope-HOME für Subprozesse des Brains

> **Homes** geben jedem Scope (Projekt, Tenant, User) ein eigenes `HOME` für
> die Hilfsprogramme, die das Brain selbst startet (npm für Script-
> Bibliotheken, ffmpeg, whisper, yt-dlp, latexmk, Rserve). Kommandos von
> Agenten laufen auf dem **Runner**, der pro Projekt ein eigenes `HOME`
> hält (`readme/runner.md`); das Setting `home-scope` wirkt nur hier im Brain.
> Vorher teilten alle Projekte und Tenants einer Pod das Prozess-Home des
> Brain (Fix für `mhus/vance#63`).
>
> Siehe auch: agent-toolbox (versiegelte
> Exec-Env, `VANCE_EXEC_ENV`), work-target
> (Exec-Oberflächen), project-maintenance
> (delete/rename). Design-Historie: `planning/home-isolation.md`.

---

## 1. Zweck — und was ein Home nicht ist

Drei Gründe, warum `HOME` ein Scope-Verzeichnis ist und nicht das
Prozess-Home:

- **Isolation.** Caches und runtime-geschriebene Config eines Scopes
  treffen nicht den nächsten: ein `~/.npm`-Zustand, den ein Projekt
  hinterlässt, gehört nicht in den nächsten Build eines anderen.
- **Das Prozess-Home ist ein Credential-Lager.** Der Brain-Prozess lebt in
  einem Home, das Deployment-Material tragen kann — es gehört nie in die
  Umgebung eines agentengesteuerten Kommandos (dasselbe Argument wie das
  Sealed-Exec in `agent-toolbox.md`; das `HOME` ist dort Teil der
  Allow-Liste, und dieser Vertrag sagt, *welcher* Wert hineingehört).
- **Eviction.** Wachsende Tool-Caches sind ein Node-Disk- und damit ein
  k8s-Eviction-Pfad. Ein Home, das man kennt, kann man budgetieren (§3).

**Homes sind disposable State (Persistenz A):** was hier liegt, darf mit
dem Pod sterben. Caches und runtime-Config gehören hierher; Credentials
werden aus ihren Grants re-materialisiert und liegen nie als einzige
Kopie hier.

**Nicht hier:** Projekt-Dateien (die liegen auf dem Runner),
projektfremde Konfiguration, geteilte Artefakte zwischen Scopes.

## 2. Scope-Modell

Die Granularität wählt das Setting **`home-scope`** auf dem
Projekt-Cascade — ein Wert aus `project | tenant | user`:

| Wert | `HOME` des Subprozesses | Teilen |
|---|---|---|
| `project` (Default) | `<homes>/<tenant>/<projekt-name>` | nichts — volle Isolation |
| `tenant` | `<homes>/<tenant>/_tenant` | alle Projekte des Tenants |
| `user` | `<homes>/<tenant>/_user_<login>` | alle Projekte dieses Users |

- **Fail-safe ist `project`.** Fehlend oder unparabel ⇒ schmalste
  Isolation, mit WARN-Log — ein Tippfehler im Setting kann das Teilen nie
  *weiten*.
- **Auflösung ohne Think-Process-Scope.** Das Setting wird auf
  `user → project → _tenant` gelesen, nie über den Prozess — ein
  `setting_set` mit Prozess-Scope darf sein eigenes Gate nicht weiten
  (dasselbe Muster wie `wowbagger.allowed-models`).
- **Das Key-Vokabular ist das der Permission-Sprache** (`_tenant`,
  `_user_<login>`, sonst der Projekt-`name`) — der Verzeichnisname wird aus
  dem Enum **im Code** abgeleitet, nie aus Setting-Text.
- `user` ohne User-Kontext (z. B. ein Start ohne User) fällt auf das
  Projekt-Home zurück: weiterhin isoliert, nur weniger geteilt.

## 3. Layout, Budget, Konfiguration

```
<homes-root>/<tenant>/<scope-key>/        z. B. homes/acme/_user_alice
```

- **`vance.homes.root`** — Wurzel des Home-Baums (Default
  `~/.vancetope/homes`). Bewusst ein eigener Baum: nichts, was
  Projekt-Inhalte listet, serviert oder exportiert, erreicht ein Home,
  und kein Filter muss sich an eine Ausnahme erinnern.
- **`vance.homes.max-bytes`** — Größen-Budget pro Home-Verzeichnis
  (Default 2 GiB, `0` = aus). Gemessen wird grob (höchstens eine
  Baum-Wanderung alle 5 Minuten pro Scope); über Budget **startet der
  Subprozess nicht** — die Fehlermeldung nennt Zahl, Budget und die drei
  Wege (aufräumen, Budget erhöhen, `0`). Das Home selbst ist das des
  Agenten: aufräumen ist seine Sache.
- **`home-scope`** — Setting, siehe §2 (kein Property: die Wahl gehört in
  den Scope-Cascade, nicht in die Deployment-Config).

## 4. Vertrag für Subprozesse

- Das scoped `HOME` steht in der **versiegelten** Kind-Env
  (`ExecEnvPolicy`-Basis → scoped `HOME` → Caller-Extras), auf beiden
  Exec-Flächen (`runner_exec_run` im Brain, Script-/Python-Runs) — das
  Prozess-Home des Brain ist für keinen Subprozess zu sehen.
- **Jeder andere Starter im Brain** (npm, pip/venv, ffmpeg, whisper,
  yt-dlp, latexmk, Rserve) startet über den `ProcessLauncher`
  (`vance-shared`, Implementierung `SealedProcessLauncher` im Brain) mit
  derselben versiegelten Env. Starter mit Projekt-Scope (npm, latexmk) bekommen das scoped `HOME`; Starter ohne Scope (ffmpeg, whisper,
  yt-dlp, Rserve) ihr Arbeitsverzeichnis bzw. das JVM-Temp-Verzeichnis.
  Nicht geheime Variablen, die ein Starter braucht, reicht er ausdrücklich
  durch (whisper: `HF_HOME`, `XDG_CACHE_HOME` für den Modell-Cache). Ohne
  `ProcessLauncher` (Admin-Shell) starten die Handler keinen
  Prozess, statt unversiegelt zu starten.
- **Reihenfolge ist Vertrag:** Caller-Extras dürfen `HOME` (und `PATH`)
  überschreiben — ein Skript-Run, der sein eigenes `HOME` pinnt, gewinnt
  über das aufgelöste; die Basis gewinnt nie über ein Extra.
- Die **Foot** erbt bewusst weiter das User-Home des Hosts: sie läuft auf
  der Workstation des Menschen, ihr `HOME` *ist* dessen Home. Homes sind
  eine Brain-Konstruktion für die Hilfsprogramme des Brains.

## 5. Wartung (delete / rename)

Die drei Wartungsfragen beantworten zwei Data-Handler in `vance-shared`
(`homes` — bewusst kein Mongo-Entity, sondern Dateisystem-Zustand):

- **`project delete`** löscht genau das **projekt-scopes** Home. Unter
  `tenant`/`user` ist das Home geteilt und bleibt — der Handler meldet das
  als `deleteNote` statt es als gelöscht zu zählen.
- **`user delete`** löscht `_user_<login>` (OWNED: es existiert wegen des
  Accounts).
- **`rename`** (Projekt und User) zieht das Home mit: der Scope-Key folgt
  dem Namen. Existiert das Ziel schon, blockiert `renameBlocker`, statt
  still zu verschmelzen.
- **Pfad-Segment-Härtung:** Tenant und Scope-Key werden gegen `/`, `\`,
  NUL, `.` und `..` geprüft, bevor sie zu Pfad-Segmenten werden — die
  Regel, die eine Namens-Konvention zur Pfad-Sicherheit macht.

## 6. Entscheidungen und Fallstricke

- **Warum Setting statt Property:** die Teilen-Granularität ist eine
  Entscheidung des Projekt-Betreibers, nicht des Deployments — und die
  Scope-Kaskade erlaubt einen Tenant-Default mit Projekt-Ausnahme.
- **Warum ein eigener Baum:** ein Home enthält Caches und
  Credential-Material; es darf in keiner Projekt-Liste, keinem Export
  und keinem Sync auftauchen. Ein Baum außerhalb macht das zur Struktur
  statt zur Filter-Disziplin.
- **Warum Budget statt Verbot:** der Agent braucht Caches (maven, npm,
  pip); ein Verbot würde sie heimlich ins Pod-FS treiben. Budget + klarer
  Fehler lenkt, statt zu sperren.
- **Fallstrick `home-scope`-Wechsel:** ein Home, das unter `project`
  entstand, verschwindet nicht beim Wechsel auf `tenant` — es bleibt als
  ungenutztes Verzeichnis liegen und wird nur über die Wartung sauber.
  Bekannt, akzeptiert (die Wartung zählt es weiter als projekt-scopes
  Home).
- **Größen-Probe ist grob per Design:** zwischen zwei Proben kann ein Job
  mehr schreiben als das Budget. Der Boden ist die Pod-Quota, das Budget
  ist die *sichtbare* Grenze — nicht die letzte.