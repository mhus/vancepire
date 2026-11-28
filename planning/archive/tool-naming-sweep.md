# Tool-Namens-Sweep — alles auf ein Muster

Status: **Plan** (2026-08-06, erweitert 2026-08-07 um §2 und §6). Auslöser: beim Schärfen von
chat-attachments.md §5 fiel auf, dass für „Datei ↔ Dokument" drei
verschiedene Namensmuster nebeneinander existieren. Die Durchsicht des vollständigen
Tool-Inventars (283 registrierte Brain-Tools) hat weitere Ausreißer gefunden.

Der `work_*`-Rename von 2026-06-21 hat die heutige
Systematik etabliert — aber nicht alle Tools eingesammelt. Dieses Dokument ist die Nachlese.

## 1. Die geltende Systematik

| Präfix | Bedeutung |
|--------|-----------|
| `doc_*` | persistente Dokumente (Mongo) |
| `work_file_*` / `work_exec_*` | Dateien / Prozesse im Brain-RootDir |
| `client_file_*` / `client_exec_*` | Dateien / Prozesse auf dem Foot-Host |
| `file_*` / `exec_*` | **dispatcht** nach Work-Target auf eine der beiden Hälften |

Zwei harte Regeln, die aus `AbstractWorkTargetTool` folgen (Backends werden explizit deklariert,
z.B. `FileWriteTool` → `client_file_write` / `work_file_write`):

1. Der Präfix heißt **`work_`**, nie `workspace_` oder `scratch_`.
2. Wrapper-Name = Backend-Name minus Präfix. Der Verb-Teil ist in allen dreien identisch.

## 2. Präfix = Sichtbarkeitsklasse (Voraussetzung für alles Weitere)

> **Umgesetzt 2026-08-07.** Alle 26 Wrapper-Backends stehen auf `deferred=true` + `primary=false`,
> die Prompt-Prosa nennt die Wrapper, und `ToolBus.invokeDelegate` verhindert, dass der
> Wrapper-Dispatch sein Backend wieder ins Manifest aktiviert. Details und die zwei Korrekturen
> gegenüber §2.5 stehen in [tool-surface-followups.md](tool-surface-followups.md) Task 3.
>
> **Nachgemessen (C-Lauf, 2026-08-07) — zwei von drei Paaren erledigt.** `exec_run` und `file_read`
> werden von **7/7** Modellen gewählt, kein einziges greift noch zum Backend; beim `exec_run`-Intent
> war es vorher die Mehrheit. **`file_write` bleibt offen:** 5× `file_write`, aber 2× noch
> `work_file_write`.
>
> Der erste Nachlauf meldete alle drei Paare als einstimmig — er lief auf einem Harness, der dem
> Modell nur die primary Tools zeigte und den Deferred-Block wegließ, also einen Prompt, den keine
> Engine je sieht. Diese Zahl ist zurückgenommen. Harness-Fix, gültiger Lauf und der offene
> `file_write`-Fall stehen in `tool-surface-followups.md`.

### 2.1 Die Regel

Der Präfix sagt nicht nur, *wo* ein Tool arbeitet, sondern auch, *ob der Agent es sehen soll*:

| Präfix | Sichtbarkeit | Begründung |
|--------|--------------|------------|
| `file_*` / `exec_*` | **primary** | agent-facing; das Work-Target wird aufgelöst, der Agent entscheidet nicht |
| `client_*` / `work_*` | **non-primary** | Mechanik hinter dem Dispatch; erreichbar, aber nicht beworben |
| `transfer_*` (§3) | **primary** | agent-facing; zwei feste Endpunkte, deshalb nicht dispatch-fähig |

Das ist der eigentliche Zweck von `file_*`/`exec_*`: dem Agenten soll die Client/Work-Entscheidung
**abgenommen** werden. Solange beide Hälften daneben im Manifest stehen, ist die Überlagerung
wirkungslos — der Agent trifft die Entscheidung doch, nur schlechter informiert.

### 2.2 Der Ausgangszustand (vor dem 2026-08-07-Umbau)

`primary()` heißt laut `Tool.java:33` *„advertised to the LLM on every turn"*. Stand vorher:

| Gruppe | `primary=true` | Ausnahmen |
|--------|----------------|-----------|
| `work_file_*` (9) | **9** | `work_file_delete` zusätzlich `deferred=true` |
| `work_exec_*` (6) | **5** | nur `work_exec_kill` false |
| `client_file_*` (8) | **7** | nur `client_file_edit` false |
| `client_exec_*` (5) | **1** | nur `client_exec_run` true |

**22 von 28 Backends stehen im Primär-Manifest.** Und die Verteilung ist keine Entscheidung,
sondern Zufall: `work_exec_status` ist primary, `client_exec_status` nicht — dieselbe Operation,
gegenteilige Einstellung. `work_exec_run` trägt sogar `primary=true` **und** `deferred=true`.

Der Javadoc in `BaseEngineTools` behauptete das Gegenteil — *„They're `primary=false` at
the per-tool level so the LLM manifest stays clean"*. Das beschrieb eine Absicht, die nie
implementiert war, und war für die `work_*`-Hälfte schlicht falsch. Inzwischen korrigiert.

### 2.3 Der Schaden ist gemessen, nicht vermutet

[`tool-surface-followups.md`](tool-surface-followups.md) führt unter Task 3 als **HOCH („beide
primary")**: `file_*` ↔ `work_file_*` und `exec_*` ↔ `work_exec_*`. Der C-Lauf (8 Modelle × 15
Intents, primary-only) hat den Split real gesehen:

> **Divergenz=2:** `exec_run`↔`work_exec_run` (glm/kimi wählen `exec_run`, Rest `work_`) und
> `file_read`↔`work_file_read` (minimax wählt `file_read`).

Der dort ursprünglich vorgeschlagene Fix war Wording (*„use X unless you specifically need the brain
workspace"*) — eine Bitte an das Modell statt einer Entfernung des Rauschens. **Der
richtige Fix ist mechanisch: Backends raus aus dem Primär-Manifest.**

### 2.4 Warum das hier sicher ist — und bei `doc_create` nicht war

Derselbe Audit dokumentiert die Gegenprobe: `doc_create` non-primary zu haben war ein echter Defekt
(Divergenz=5) — das Tool fehlte im Manifest, und nichts anderes erledigte seine Aufgabe.

Nicht der Grund ist die Discovery: `how_do_i` sieht seit `1bf4891f9` (2026-08-06) **alle**
aufrufbaren Tools, non-primary als Kurz-Cards (Quelle ist `ContextToolsApi.listAll()`, nicht mehr
die Tool-Beans). Der Punkt ist ein anderer: ein Tool, das nicht im **Turn-Manifest** steht, wird nur
gefunden, wenn das Modell überhaupt erst `how_do_i` aufruft — bei einer geradlinigen Aufgabe tut es
das nicht, es nimmt, was es sieht.

Bei den Backends greift das **nicht**, weil der Wrapper den Anwendungsfall vollständig abdeckt.
Das Modell muss `work_file_read` nie finden — es ruft `file_read`. Genau diese Abdeckung ist das
Kriterium: deferrierbar ist ein Tool nur, wenn ein primary Wrapper seinen Zweck erfüllt.

Daraus folgt unmittelbar §6: **ein Backend ohne Wrapper darf nicht non-primary werden**, sonst
entsteht die `doc_create`-Falle.

### 2.5 Was dazu zu tun ist

- `deferred()=true` **und** `primary()=false` auf den Backends. Der ursprüngliche Wortlaut hier
  nannte nur `primary()` — das war falsch: `ContextToolsApi.classify` entscheidet den Manifest-Bucket
  allein über `deferred()`. `primary()` regiert die Discovery-Flächen. Beide werden gebraucht.
- **Prompt-Cleanup:** `arthur.yaml`, `analyze.yaml`, `code-read.yaml` und Arthurs Mode-Prompts
  wiesen das Modell an, `client_file_read` & Co. zu rufen — nach der Deferral eine Anweisung auf
  Tools, die nicht mehr im Manifest stehen. (Die frühere Vermutung, die Recipes zögen sie per
  `allowedToolsAdd` nach vorn, war falsch: sie nutzen `allowedToolsRemove`, also Verschärfung.)
- **Aktivierungs-Leak schließen:** der Wrapper-Dispatch darf sein Backend nicht als „vom LLM
  entdeckt" markieren, sonst steht es ab dem Folge-Turn wieder im Manifest.
- `BaseEngineTools`-Javadoc auf den tatsächlichen Stand bringen.
- Wirkung messen: der C-Lauf ist reproduzierbar, die Divergenz-Paare sind die Metrik.

**Ausführung gehört nicht hierher.** Sie ist Verhaltensänderung, nicht Umbenennung, und der Befund
liegt samt Messdaten schon in `tool-surface-followups.md` Task 3 — dort wird der Wording-Fix durch
den mechanischen ersetzt. Hier steht nur die **Regel**, weil sie das Naming bestimmt (§3).

**Reihenfolge:** die Umsetzung muss der Umbenennung nicht vorausgehen — sie fasst
`client_file_read` an, die Umbenennung nicht. Nur die *Regel* muss vorher entschieden sein.

## 3. Tier A — blockiert die Attachment-Arbeit

Diese vier gehören zu chat-attachments.md §5 und sollten **vor** dessen
Phase 4 umbenannt werden, weil Phase 4 neue Tools in genau diese Familie legt.

| Heute | Neu | Warum |
|-------|-----|-------|
| `client_file_upload` | `transfer_client_to_work` | Client ↔ Workspace hat **zwei feste Endpunkte**, ist also nicht dispatch-fähig. Im `client_file_*`-Namensraum sieht es aus wie die CLIENT-Hälfte eines Paares, das es nicht gibt — und liegt nach §2 in einer Klasse, die non-primary ist, obwohl der Agent es direkt rufen soll. |
| `client_file_download` | `transfer_work_to_client` | dito |
| `doc_to_work_file` | `work_file_from_doc` | damit `file_from_doc` als Wrapper durch Präfix-Streichen ableitbar wird (Regel 2) |
| `work_file_to_doc` | *(bleibt)* | passt bereits zu `file_to_doc` |

**Warum ein eigener Präfix und nicht `client_*` erweitern.** Das Argument ist *Stelligkeit* plus
*Sichtbarkeitsklasse*, nicht Ästhetik:

- `file_*`/`exec_*` = Datei-Seite variiert nach Work-Target.
- `client_*`/`work_*` = ein Endpunkt fest, der andere ist die Hälfte eines dispatchbaren Paars.
- Transfer = **beide** Endpunkte fest, nichts variiert.

Es gibt keinen Namen in der zweiten Kategorie, der „beide Endpunkte fest" signalisiert:
`client_file_to_work` beginnt mit `client_` und wird genau so gelesen. Und nach §2 wäre ein
agent-facing Tool in einem per Konvention non-primary Namensraum ein Widerspruch in sich.

Blast-Radius (ohne `target/`, `dist/`, Benchmark-Logs): 6 / 5 / 4 / 4 Dateien — im Kern die
Tool-Klasse, `transfer/package-info.java`, `specification/public/file-transfer.md` und das
Eddie-Manual `_vance/manuals/storage-surfaces.md`. **Keine Recipe-YAML, kein Test.**

## 4. Tier B — dieselbe Systematik, unabhängig von Attachments

| Heute | Neu | Warum | Dateien |
|-------|-----|-------|---------|
| `document_link` | `doc_link` | 36 Tools heißen `doc_*`, vier `document_*` | 14 (davon 4 auto-generierte `en/`-Spiegel) |
| `document_lock_add` | `doc_lock_add` | dito | 3 |
| `document_lock_remove` | `doc_lock_remove` | dito | 5 |
| `document_lock_set` | `doc_lock_set` | dito | 4 |
| `rag_add_scratch_file` | `rag_add_work_file` | „scratch" ist genau das Vokabular, das der 2026-06-Rename abgeschafft hat | 2 |
| `script_run_workspace` | `script_run_work` | `workspace` ausgeschrieben statt `work` | 6 |

Die vier `document_*` sind die einzigen Ausreißer im gesamten Doc-Namensraum (36:4). `document_link`
sieht mit 14 Dateien teuer aus, aber vier davon sind die auto-generierten `specification/public/en/`,
die ohnehin aus der deutschen Quelle regeneriert werden — bleiben 10, davon 2 Java
(`DocumentLinkTool`, `Ford.java`). Suchen-Ersetzen, keine Abwägung.

## 5. Kein Ausreißer (bewusst so)

- **`exec_kill` / `exec_run` / `exec_status` / `exec_tail` ohne Präfix** — das *sind* die
  Dispatcher-Wrapper, genau wie `file_*`. Korrekt.
- **`doc_import_url`** — eigener Quelltyp (URL), kein Work-Target beteiligt. Der Name ist
  etabliert und kollidiert mit nichts.
- **`scratchpad_*`** — anderes Konzept (Key-Value-Notizblock in `memories`), nicht der alte
  `scratch_*`-Namensraum. **Entschieden 2026-08-07: bleibt.** Die Kollision ist historisch — den
  `scratch_*`-Namensraum gibt es seit dem 2026-06-Rename nicht mehr; `scratchpad` ist ein
  eigenständiges Wort, und die vier Tools sind non-primary, also kein Dauerrauschen im Manifest.
  Beim Nachsehen sind allerdings Sach-Befunde aufgefallen (Scope widerspricht den Prompts,
  unbegrenztes Wachstum in `memories`, faktisch nicht angebunden) — die liegen als eigener Draft
  in [scratchpad-review.md](scratchpad-review.md) und gehören nicht in diesen Sweep.

## 6. `file_delete` — Dispatch-Symmetrie nachziehen

**Gebaut (2026-08-07).** Umgesetzt wie unten beschrieben: `FileDeleteTool` (primary) im
`worktarget`-Package, `ClientFileDeleteTool` (deferred, Verzeichnisse werden abgelehnt) auf der
Foot, dritte Rule-Domain `DELETE` mit der Auswertung aus §6.1, plus Spec-Nachzug in
`foot-sandbox.md` §3.1/§4.2/§4.3/§6 und `work-target.md`. `work_file_delete` blieb unverändert —
es ist über `deferred()=true` bereits ein deferred Backend; das `primary()`-Flag-Aufräumen aller
28 Backends gehört zu §2 und nicht in diesen Punkt.

Heute existierte `work_file_delete` ohne `file_delete`-
Wrapper und ohne CLIENT-Entsprechung. Mit §2 ist das keine Stilfrage mehr, sondern ein Widerspruch:
`work_file_delete` ist bereits `deferred=true`, also unsichtbar — und ohne Wrapper damit exakt die
`doc_create`-Falle aus §2.4. Löschen wäre praktisch nicht erreichbar.

Zu bauen:

| Tool | Anmerkung |
|------|-----------|
| `file_delete` | Wrapper, `primary` — wie die übrigen elf |
| `work_file_delete` | vorhanden; wird regulärer Backend (non-primary) |
| `client_file_delete` | **neu**, mit eigenem Sandbox-Gate (s.u.) |

### 6.1 Warum das CLIENT-Backend ein eigenes Gate braucht

`ClientSecurityService.evaluate` kennt heute zwei Scopes: PATH (Glob, gilt für **alle**
`client_file_*`) und COMMAND (Regex, `client_exec_run`) — siehe `PermissionDomain`. Ein
`client_file_delete` im PATH-Scope würde bedeuten: **jede Allow-Regel, die Lesen erlaubt, erlaubt
auch Löschen.** Wer `~/projects/**` zum Lesen freigibt, hat damit brain-getriebenes Löschen im
ganzen Projektbaum freigegeben. Das ist nicht das, was der Nutzer beim Setzen der Regel gemeint hat.

Vorschlag — dritte Rule-Domain, symmetrisch zur bestehenden Struktur (`PermissionConfig.DomainRules
{deny, allow}` ist bereits generisch):

- `PermissionDomain.DELETE` + `PermissionConfig.delete` + `PermissionPolicy.deleteDeny/deleteAllow`.
- Auswertung: **Deny-Floor gilt weiter** (`~/.ssh/**` etc. bleibt unlöschbar). Danach
  `delete.deny` → DENY, `delete.allow` → ALLOW, **sonst ASK** — kein Durchfallen auf `paths.allow`.
  Eine breite Lese-/Schreib-Freigabe impliziert also nie Löschen.
- ASK verhält sich wie gehabt: REPL-Prompt, headless/Timeout → deny, „immer" persistiert die Regel
  in die `delete:`-Domain.

Damit ist der Default „Löschen fragt nach", ohne dass Löschen unmöglich wird — und ohne eine
Sonderlocke im Code: es ist dieselbe Mechanik wie PATHS/COMMANDS, nur eine dritte Instanz.

`specification/public/foot-sandbox.md` ist entsprechend zu erweitern (Domain-Tabelle +
Auswertungsreihenfolge), ebenso die `permissions.yaml`-Vorlage.

## 7. Reihenfolge und Risiko

**§2 als Entscheidung zuerst.** Die Regel „Präfix = Sichtbarkeitsklasse" begründet `transfer_*` und
`file_delete` — sie muss stehen, bevor umbenannt oder gebaut wird. Ihre *Umsetzung* läuft separat in
`tool-surface-followups.md` Task 3 und blockiert nichts davon.

**Tier A vor Attachment-Phase 4.** Wer erst baut und dann umbenennt, schreibt neuen Code gegen
Namen, die er sofort wieder anfasst — und vermischt im Commit Umbenennung mit Verhalten, was Review
und `git bisect` gleichermaßen wertlos macht.

**Tier B jederzeit, eigener Commit.** Hängt an nichts und blockiert nichts.

**§6 nach Tier A**, weil `file_delete` in eine Familie greift, deren Namen dann feststehen. Es ist
als einziger Punkt hier echte Neuentwicklung (inkl. Foot-Änderung + Sandbox-Spec) und braucht
Tests — die anderen Punkte nicht.

**Beide Tiers jeweils in einem Rutsch, nicht scheibchenweise.** Tool-Namen sind LLM-facing: ein
laufender Prozess, der den alten Namen noch im Kontext hat, ruft ihn nach dem Deploy ins Leere
(Tool-not-found). Persistierte Historie und `activatedDeferredTools`-Einträge mit alten Namen sind
harmlos (nur Karteileichen), aber der Zeitraum, in dem beide Namen im Umlauf sind, soll kurz sein.
Deshalb: umbenennen, bauen, Brain neu starten — nicht über Tage verteilen.
