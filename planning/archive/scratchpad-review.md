# Scratchpad-Tools — Bestandsaufnahme

Status: **Draft** (2026-08-07). Entstanden als Abfall der Diskussion zu
[tool-naming-sweep.md](tool-naming-sweep.md) §5. Dort ging es um den *Namen*; der ist
entschieden — **`scratchpad_*` bleibt, wird nicht umbenannt**. Was beim Nachsehen auffiel,
sind drei Befunde zur *Sache*, und die sind hier gesammelt.

§1–§5 stellen fest. §6/§7 sind nachgezogen, nachdem der Use Case dagegen gehalten wurde
(2026-08-07): **das Scratchpad bleibt und wird ausgebaut** — Entfernen ist vom Tisch. Die
Funktion, die es ausfüllt, und die daraus folgenden Anforderungen stehen in §7.

## 1. Was die Tools tun

Vier Tools in `vance-brain/.../tools/scratchpad/`:

| Tool | Wirkung |
|---|---|
| `scratchpad_set(title, content)` | benannten Slot schreiben; gleicher `title` überschreibt |
| `scratchpad_get(title)` | Slot lesen |
| `scratchpad_list()` | aktive Slots auflisten |
| `scratchpad_delete(title)` | Slot als gelöscht markieren |

Ein Key-Value-Notizblock für eine Engine über Turns hinweg. Keine eigene Collection: die Slots
sind `MemoryDocument`s mit `MemoryKind.SCRATCHPAD` in `memories`. Schreiben und Löschen sind
zerstörungsfrei — `set` legt ein **neues** Dokument an und markiert das alte per
`memoryService.supersede` als abgelöst, `delete` setzt nur `markDeleted` (Tombstone). Der
Audit-Trail bleibt damit vollständig.

Alle vier sind `primary=false`, laut `package-info.java` bewusst: *„they exist for engines that
take notes (Arthur, future planners). The LLM discovers them via `tool_list` when it needs them
and they stay out of the prompt otherwise."*

## 2. Befund A — der Scope trägt nicht, was ein Prompt behauptet

`ScratchpadService.set(...)` nimmt `tenantId, projectId, sessionId, thinkProcessId` entgegen und
speichert alle vier am Dokument. **Gelesen wird aber ausschließlich über
`(tenantId, thinkProcessId)`** — `get`, `list`, `delete` und das private `active` haben keine
andere Signatur. `projectId` und `sessionId` sind reine Metadaten, nie Suchkriterium.

Damit gilt: was Prozess A schreibt, sieht Prozess B nicht. Endet der Prozess, ist der Inhalt
über kein Tool mehr erreichbar.

Der Prozess-Scope ist dabei **nicht versehentlich**: das Klassen-Javadoc sagt ihn explizit an —
*„v1 is process-scoped only. Session- or project-wide scratchpads are a small extension when an
engine actually wants them — add additional methods rather than overloading the existing ones."*
Der Code widerspricht also seiner eigenen Doku nicht. Er widerspricht **einer** Prompt-Stelle:

- `eddie/manuals/learn.md:81` — *„the scratchpad is **their** notepad"* (die des Nutzers), in
  Abgrenzung zu LEARN als Eddies Modell des Nutzers. Das ist **falsch**: die Slots sind
  engine-privat und überleben den Prozess nicht. Für Eddie schlägt das besonders durch, weil ihre
  Prozesse kurzlebig sind — ein „Notizblock", der bei jedem Prozess wieder bei null anfängt,
  leistet nicht, was die Zeile beschreibt.

Zwei weitere Stellen sind **korrekt** und sollten so bleiben:
`manuals/tools.md:52` („per think-process") und `manuals/getting-started.md:34` („persist across
turns within the process").

`recipes/eddie.yaml:12` (*„keeps her own scratchpad in the user project"*) ist kein Fehler, sondern
eine **Wort-Kollision**: dasselbe File benutzt „scratchpad" 16 Zeilen später (`:28`) im
RAG-Kontext über `documents/` — dort meint es Notiz-*Dokumente*, nicht die Tool-Familie. Die Zeile
beschreibt Eddies Ablage, nicht `scratchpad_*`.

Der Befund ist damit kleiner als zunächst vermutet: eine falsche Zeile plus ein überladenes Wort.
Er verschwindet nicht durch Korrektur, sondern durch R2 in §7 — mit Session-Scope wird
`learn.md:81` wahr.

## 3. Befund B — unbegrenztes Wachstum

Es gibt zwei getrennte Ausprägungen. Die zweite ist die unangenehmere.

**B1 — verwaiste Einträge nach Prozessende.** `MemoryService` hat ein `deleteByProcess(...)`,
aber **niemand ruft es** (Grep über `vance-brain/src/main` + `vance-shared/src/main`: nur die
Definition). Aufgeräumt wird Memory ausschließlich beim **Session**-Delete
(`SessionLifecycleService:329`) und beim Session-Move (`SessionMoveService:105`). Schließt ein
Think-Process, bleiben seine Scratchpad-Einträge in `memories` liegen — unerreichbar, weil der
Lookup an der `thinkProcessId` hängt, aber nicht gelöscht. Ein TTL-Index existiert nicht
(`MemoryDocument` trägt nur `@Document(collection = "memories")`).

**B2 — Wachstum innerhalb eines lebenden Prozesses.** Weil `set` nie in-place schreibt, erzeugt
**jeder** Schreibvorgang auf denselben Slot ein weiteres Dokument. Ein Agent, der pro Turn seinen
`todo`-Slot fortschreibt, produziert pro Turn eine neue Version, die alle behalten werden. Das
ist bei einem langlebigen Chat-Prozess kein Verwaisen, sondern lineares Wachstum ohne Deckel.

Die Supersede-Kette ist als Feature gedacht („so an engine can revisit prior states"), hat aber
keine Retention: kein Cap auf die Kettenlänge, kein Compaction-Pfad, keine Löschung alter Glieder.
Zum Vergleich: `ARCHIVED_CHAT` hat mit `MemoryCompactionService` genau so einen Pfad — Scratchpad
nicht.

**Kopplung an Befund C, und an §7.** Solange C hält (wird nie gerufen), wächst faktisch nichts —
B ist heute theoretisch. Real wird es erst mit einer Anbindung. Und **B1 ist ein Artefakt des
Prozess-Scopes**: mit Session-Scope (R2) räumt der bestehende Session-Delete-Pfad mit auf, und
`MemoryService.deleteByProcess` muss gar nicht erst verdrahtet werden. Übrig bleibt B2, das R3
adressiert.

## 4. Befund C — faktisch nicht angebunden

Was nachweisbar ist:

- **Kein Recipe** nennt `scratchpad_*` (Grep über `vance-defaults/_vance/recipes/`: kein Treffer).
- **Keine Engine** listet sie in `allowedTools()`. Das *sperrt* sie nicht — Arthur hat
  `ALLOWED_TOOLS = Set.of()`, und leer heißt laut `RecipeResolver:346-352` „keine
  Engine-Restriktion" — aber es ist auch keine Anbindung.
- **Nicht im Manifest**, weil `primary=false`.
- **Im `how_do_i`-Katalog aber vorhanden** — seit `1bf4891f9` (2026-08-06) speist sich der
  Tool-Abschnitt aus `ContextToolsApi.listAll()`, non-primary Tools erscheinen als Kurz-Cards. Das
  hilft nur, wenn das Modell `how_do_i` überhaupt aufruft.
- Erreichbar bleiben sie über `find_tools` (Substring auf „scratchpad") und über zwei Manuals, die
  sie namentlich nennen (`manuals/tools.md:52`, `manuals/getting-started.md:34`) — daher findet
  `how_do_i` sie indirekt über die Manual-Card.

Die Beobachtung „wurde noch nie genutzt" ist damit plausibel, aber aus dem Code allein nicht
beweisbar. **Belegen ließe sie sich aus `llm_traces`** — Tool-Call-Namen über einen längeren
Zeitraum zählen.

Die *Ursache* ist nach §7 allerdings nicht die Auffindbarkeit, sondern die fehlende Sichtbarkeit
(R1): ein Notizblock, dessen Existenz in keinem Turn im Prompt steht, wird nicht gelesen — auch
wenn das Tool auffindbar ist. Gegenprobe, dass es kein Routing-Problem ist:
`ToolFamilyBenchmark.picksScratchFamily` zeigt, dass das Modell `scratchpad_set` **korrekt wählt**,
sobald die Aufgabe als Slot-Schreiben formuliert ist. Die Messung bleibt sinnvoll, aber als
**Baseline vor R1**, nicht als Entscheidungs-Gate.

## 5. Was dranhängt, falls etwas geändert wird

- `qa/benchmark/.../ToolFamilyBenchmark.java:135-140` fährt einen `scratchpad`-Family-Case und
  kommentiert explizit die `scratchpad_` vs. `scratch_`-Unterscheidung. Bleibt so — und dient als
  Regressionsnetz für die Änderungen aus §7.
- `arthur-prompt.md:831` nutzt *„Set the scratchpad 'todo' to 'rebuild brain'"* als Beispielzeile
  in der Routing-Tabelle (Kategorie „trivial state op").
- `eddie-prompt.md:91` und `:610` nennen `scratchpad_*` in Capability-Aufzählungen.
- `specification/public/plan-mode.md:255/266` ordnet `scratchpad_get/_list` als lesend und
  `scratchpad_set/_delete` als schreibend ein (Plan-Mode-Filter).
- `agrajag-engine.md:225` nennt `scratchpad_get` als typischen Kandidaten für eine
  `*-not-found`-Regel.

## 6. Richtung

Entfernen ist **verworfen** — die Funktion, die das Scratchpad ausfüllt, ist echt und von keinem
anderen Träger abgedeckt (Begründung in §7.1). Damit fallen die früheren „billigen" Varianten
zusammen: die Prompts werden nicht korrigiert, sondern durch den Ausbau **wahr**.

Umzusetzen ist die Anforderungsliste aus §7.2, in dieser Reihenfolge:

1. **R1 Sichtbarkeit** — die blockierende Anforderung. Ohne sie bleibt alles andere wirkungslos.
   ✅ **implementiert** (2026-08-07, Details in §7.2).
2. **R2 Session-Scope** — macht `learn.md:81` wahr und löst B1 nebenbei auf.
3. **R3 In-place + Cap** — löst B2.
4. **R5 Caps** — Folgepflicht aus R1, sonst frisst der injizierte Block den Prompt.

Die `llm_traces`-Messung aus §4 wird vorher einmal gefahren, als Baseline gegen die man R1 messen
kann — nicht als Gate. R6 (§7.3) ist die einzige noch offene Entscheidung und blockiert R1 nicht.

## 7. Use Case und abgeleitete Anforderungen

Die Befunde §2–§4 sagen, was nicht stimmt. Sie sagen nicht, wozu das Ding da ist. Ohne diese Frage
lässt sich nicht entscheiden, wie es implementiert sein muss — also zuerst der Gegenhalt.

### 7.1 Wer trägt heute Zustand über Turns, und was bleibt übrig?

| Träger | Scope | Form | Im Prompt sichtbar? |
|---|---|---|---|
| Conversation-History | Session | Prosa | ja, aber **compaction-verlustig** |
| `ThinkProcessDocument.todos` + `todo_create/_update/_remove` | Process | strukturiert, **in-place** | **ja** — `FrankieEngine.buildTodoListBlock`, DYNAMIC-Block pro Turn |
| Documents (`doc_write`) | Projekt | Datei | nur auf Abruf / RAG |
| LEARN → `UserMemoryService` (persona/facts) | User | Sätze | **ja**, auto-injiziert |
| `ARCHIVED_CHAT` + `MemoryCompactionService` | Session | Summary | ja (Replay) |
| Guard-Scratch (`loopValues`/`sessionValues`) | Loop/Session, in-memory | KV | nein, nur für Guard-Skripte |
| `readState` / `shownOnce` / `activatedDeferredTools` | Process | Bookkeeping | engine-intern, nicht agent-authored |
| **`scratchpad_*`** | **Process** | **KV, Supersede-Kette** | **nein — nur per `scratchpad_get`** |

Nach Abzug aller anderen bleibt genau eine Lücke, und sie ist echt:

> **Agent-privates, unstrukturiertes Notizfeld, das die Memory-Compaction überlebt, ohne ein
> user-sichtbares Artefakt zu erzeugen.**

Drei Gründe, warum das kein anderer Träger abdeckt:

- **Compaction-Festigkeit.** Was der Agent in Prosa „gemerkt" hat, ist nach der Kompaktierung
  Summary oder weg. `todos` überlebt (eigenes Feld), Facts überleben (eigene Collection), freie
  Zwischenergebnisse nicht.
- **Weder strukturiert noch eine Task.** „User hat Ansatz X abgelehnt", „aktuelle Arbeitshypothese",
  „der Key liegt unter Y" — kein Todo (`todos` erzwingt Status-Semantik) und kein Fakt über den
  Nutzer (LEARN ist ausdrücklich *„your model of them"*).
- **Kein Artefakt.** `doc_write` kann das technisch, kostet aber eine Pfad-Entscheidung und legt
  Agenten-Kladde in das Projekt des Nutzers.

**Damit ist auch die Ursache von §4 benannt.** Die Funktion ist „Notizen, die ich nächsten Turn
noch habe" — aber nichts zeigt dem Modell, dass es Notizen *hat*. Es müsste sich an einen Titel
erinnern, den es vor 30 Turns vergeben hat, und blind `scratchpad_get('todo')` raten. `todos`
funktioniert, weil der Block **in jedem Turn im Prompt steht**. Das ist der Unterschied — nicht
der Name, nicht die Auffindbarkeit über `find_tools`.

Für Eddie ist die Lücke am größten: sie hat keine `todos` (das ist Arthur-/Frankie-Terrain), keine
Dateien und die kürzesten Prozesse. Für Frankie/Arthur wäre der Fall schwächer — die haben Todos
und arbeiten ohnehin in Repos.

### 7.2 Anforderungen

**R1 — Sichtbarkeit. Blockierend. ✅ implementiert (2026-08-07).** Slot-Inventar als
DYNAMIC-Prompt-Block pro Turn: Titel plus Größe, bei kleinen Slots der Inhalt. Ohne R1 bleibt das
Feature tot, unabhängig vom Scope; mit R1 ist es womöglich schon brauchbar, ohne alles Weitere.

*Umsetzung:* `prompt/ScratchpadPromptBlock` (reiner Renderer, Caps, leer → `""`) +
`prompt/ScratchpadPromptContributor` (`@Service`, hält `ScratchpadService`, hängt die
`VanceSystemMessage.dynamic` an). Verdrahtet in allen sechs Engines mit Message-Assembly —
Arthur, Eddie, Frankie, Ford, TrillianControl, TrillianUser — jeweils direkt nach
`appendClientEnvMessage`. Eigener `@Service` statt Anbau an `PromptDateContextResolver`, weil hier
kein Session-Hop zu liften ist: die Slots hängen am Prozess. Kosten: eine indizierte Query pro Turn
(`tenant_process_kind_time_idx` deckt `(tenantId, thinkProcessId, kind)` exakt). Tests:
`ScratchpadPromptBlockTest` (9), `ScratchpadPromptContributorTest` (3). Spec-Eintrag:
`specification/public/prompt-caching.md` §5c.

*Nachgezogen im selben Zug:* Engine-Command `//scratchpad` (`ScratchpadCommandHandler`,
`ScratchpadCommandHandlerTest` mit 11 Tests, Spec in `engine-commands.md` §9) — `list`,
`get <key>`, `delete <key>`, `block`. Zwei davon hängen direkt an R1: `block` gibt den injizierten
Block wortwörtlich aus (Prüfpfad ohne Session-Export), und `delete` ist die Reparatur, die R1 erst
nötig macht — eine falsche Notiz steht seit R1 in *jedem* Turn und war ohne Prozessende nicht mehr
loszuwerden. Bewusst **kein** `set`: der Kanal zum Agenten ist der Chat, nicht sein Notizblock.

**Der Block wird nur bei nicht-leerem Inventar gerendert** — kein Slot, kein Block, keine Kosten.
Das ist die Bedingung, unter der R1 alle Engines treffen darf: die Tools sind bei leerem
`allowedTools()` (z.B. Arthur, `ALLOWED_TOOLS = Set.of()`) nicht gesperrt, also würde ein
bedingungsloser Block in *jedem* Turn *jeder* Engine mitlaufen. Bei Suppression zahlt nur, wer
tatsächlich schreibt.

Präzedenz für die Block-Form: `FrankieEngine.buildTodoListBlock` — `VanceSystemMessage.dynamic`,
damit der Anthropic-Mapper `cache_control` **vor** den Block setzt und Slot-Churn den gecachten
System-Prefix nicht invalidiert (`prompt-caching.md` §5a). Präzedenz für die Suppression dagegen
ist `promptDateContextResolver.appendClientEnvMessage` („DYNAMIC, no-op when no CLIENT connection
is bound"). Frankie macht bei leerer Liste bewusst das **Gegenteil** — es rendert eine Einladung
(*„No active plan. Use `todo_create(…)`"*), weshalb der `isBlank`-Check an seinem Call-Site nie
greift. Für das Scratchpad wollen wir das nicht: eine Dauer-Einladung in jeder Engine drängt zur
Nutzung, statt sie zu ermöglichen.

**Konsequenz, die man akzeptieren muss:** solange kein Slot existiert, erfährt das Modell aus dem
Prompt nicht, dass es Slots geben *kann*. Der erste Schreibvorgang bleibt also von `find_tools`,
`how_do_i` und den beiden Manuals (§4) abhängig — R1 löst das *Wiederfinden*, nicht das
*Erstmalig-Entdecken*.

**R2 — Scope = Lebensdauer der Notiz, also Session.** Lookup über `(tenantId, sessionId, title)`;
`thinkProcessId` bleibt als **Autor** am Dokument (Audit), nicht als Suchkriterium. „Notizblock
über Turns" ist per Definition an die *Konversation* gebunden, nicht an einen Prozess-Durchlauf.
Prozess-Scope bleibt als zweite Methode erhalten — das Javadoc plant genau das („add additional
methods rather than overloading the existing ones"). Projekt-/Cross-Projekt-Scope ist **kein**
Ziel: das wäre Ablage, und Ablage sind Documents.

**R3 — In-place schreiben.** Ein Slot, der jeden Turn fortgeschrieben wird, darf keine Kette
erzeugen. Entweder echtes Update mit `@Version` oder Supersede mit hartem Cap (letzte N Glieder).
Bei einer Kladde rechtfertigt der Audit-Trail kein lineares Wachstum.

**R4 — Lifecycle fällt mit R2 weg.** Bei Session-Scope räumt `SessionLifecycleService:329` mit auf;
`MemoryService.deleteByProcess` bleibt unverdrahtet und kann entfallen oder ungenutzt stehen
bleiben. Kein TTL-Index nötig.

**R5 — Caps, weil R1 Kontext kostet.** Obergrenze für Slots pro Session und Zeichen pro Slot.
Größenordnung: der injizierte Block insgesamt eher 2–4k Zeichen. `MAX_SCRATCHPAD_CHARS = 48_000`
aus `FookSessionAnalysisService` ist eine andere Baustelle und als Referenz für Injektion viel zu
groß.

### 7.3 Offene Entscheidung

**R6 — eigener Store oder Hidden-Documents?** Slots als Documents unter z.B.
`_vance/scratch/<session>/<title>.md` bekämen Versionierung, Locks, WebDAV und UI gratis. Dagegen:
sie tauchten in Doc-Listings und RAG auf — genau das, was „kein Artefakt" verhindern soll.
`MemoryKind.SCRATCHPAD` existiert und ist der billigere Weg; Empfehlung ist, dabei zu bleiben, aber
als Entscheidung notiert, nicht als Gegebenheit. Blockiert R1 nicht.

### 7.4 Nebenbefund

`MemoryKind.PLAN` ist im main-Code ebenfalls nirgends benutzt (Grep über `vance-brain` +
`vance-shared`: nur die Enum-Definition und ihr Javadoc) — dasselbe Muster wie SCRATCHPAD, ohne
dass hier ein Use Case gegengehalten wurde. Eigene Betrachtung, nicht Teil dieses Plans.
