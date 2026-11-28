# Tool-Surface-Budget — hartes `maxTools`-Limit der Provider

> **Status: P0 gebaut (2026-08-12).** Auslöser ist ein reproduzierter
> Produktionsfehler vom selben Tag (`vance-brain1.log`). Budget + Triage +
> Selbstkorrektur + Zählung sind implementiert und unit-getestet; Spec:
> `specification/public/server-tools.md` §14,
> Implementierungs-Doku: `readme/tool-surface-budget.md`. Offen bleiben P1
> (Instrumentierungs-Auswertung) und P2 (Feinsortierung anhand echter Zahlen).
> Verwandt, aber **nicht** dasselbe: `planning/archive/arthur-tool-manifest-slimming.md`
> (Kuration) und `planning/archive/tool-surface-followups.md` Task 1 (Token-/Qualitäts-Budget)
> — siehe „Abgrenzung".

## Auslöser (gemessen, nicht geschätzt)

Ein frischer Arthur-Turn am 2026-08-12 08:34:28 wurde vom Provider abgelehnt:

```
Invalid 'tools': array too long. Expected an array with maximum length 128,
but got an array with length 163 instead.
   type=invalid_request_error  param=tools  code=array_above_max_length
```

Folge: `ResilientStreamingChatModel` stuft den Fehler als „non-retriable → advance"
ein, probiert den zweiten Chain-Eintrag (`gpt-5.6-luna`) — identischer 400 —,
danach `All 2 chat-model chain entries exhausted` →
`StructuredActionEngine: action-loop LLM failure with no recoverable text` →
Process auf IDLE, `ProcessSteerHandler: Steer drain failed`. Der User bekam auf
seine Nachricht **keine** Antwort.

Zahlen aus demselben Log:

| Beobachtung | Wert |
|---|---|
| Tools im abgelehnten Request | **163** (davon 131 Built-ins, 32 aus Connector-Packs) |
| Tools in Frankie-Turns derselben Session (`coding`-Recipe) | 40 |
| `intellij_mcp` materialisiert | 55 Tools, **keines** im Request (deferred — greift korrekt) |
| Connector-Packs materialisiert | 66 Tools, davon 32 primary |
| Obergrenze irgendwo im Code | **keine** (`grep -rn --include=*.java -iE "maxTools\|toolLimit\|tools\.size\(\) >" vance/` ist leer) |

Zwei Dinge daran sind wichtig:

1. **Der Engpass sitzt bei uns, nicht bei den Konnektoren.** 131 von 163 sind
   Built-ins. Packs zu beschneiden bringt maximal 32.
2. **Die Grenze ist Request-Validierung, keine Modell-Eigenschaft.** Das Modell hat
   von den 163 Tools nie eines gesehen, es wurden keine Tokens verbraucht. Der
   Provider baut aus dem `tools`-Array mehr als Prompt-Text (Schema-Validierung,
   ggf. Grammatik für constrained decoding), und 128 ist die dort gewählte Schranke.
   Sie ist damit eine Eigenschaft des **Endpoints**, nicht des Modells — für
   `gpt-5.6-sol` hinter einem OpenAI-Wire-Gateway also die Grenze des Gateways.

## Warum das eine neue Anforderung ist

`primary` war bisher eine **Menge**: alles, was primary war, passte auch rein. Ein
hartes Limit macht daraus eine **Reihenfolge** — wir müssen entscheiden, welches
primary-Tool wichtiger ist als ein anderes.

Und dafür gibt es in einem generischen Agentensystem keinen statischen Default:
arbeitet der Agent im Workspace, sind `file_*`/`exec_*` wichtiger als `doc_*`; bei
Dokumentarbeit umgekehrt. MCP liefert pro Projekt beliebig viele Tools nach (hier:
55 aus einer Quelle) — was heißt, dass für jedes neu verbundene Pack etwas anderes
raus muss. Der Prozess ist also inhärent dynamisch, und jeder Versuch, Wichtigkeit
vorab festzuschreiben, ist eine Vorhersage der Aufgabe.

**Konsequenz für den Entwurf: nicht raten, beobachten.** Das Budget investiert
nicht in eine Prioritätstabelle, sondern in (a) eine langweilige, erklärbare
statische Grobordnung und (b) Signale aus der tatsächlichen Nutzung. Der wichtigste
Grund, warum das tragfähig ist: **eine falsche Triage-Entscheidung kostet einen
Roundtrip, keine Fähigkeit.** Zurückgestufte Tools bleiben über den Discovery-Block
und `tool_list`/`tool_description` erreichbar.

## Was bereits existiert (nicht neu bauen)

- **Zwei-Bucket-Modell.** `ContextToolsApi.classify(...)`, gerufen aus
  `DefaultThinkEngineContext.tools()`, teilt den Allow-Pool in primary/deferred.
  Per-Turn-Surface = `primary ∪ (deferred ∩ activated)` über `primaryAsLc4j()`.
  Der Bucket entscheidet sich **ausschließlich** über `Tool.deferred()`;
  `Tool.primary()` steuert die Discovery-Flächen.
- **Floor.** `ContextToolsApi.MANDATORY_TOOLS` — genau **zwei** Einträge,
  `tool_list` und `tool_description`, immun gegen `allowedToolsRemove`/`Defer` und
  gegen ein vergessliches `allowedTools()`. Mitgliedschaft ist in
  `ContextToolsApiClassifyTest` gepinnt. Bewusst **nicht** drin: `invoke_tool`
  (Convenience), `how_do_i` (braucht Recipe + Credentials), `manual_read` (braucht
  Manuals).
- **Recipe-Hebel.** `RecipeResolver.ToolFilter` mit `remove` → `add` → `defer`.
  `allowedToolsDefer` ist die *manuelle* Version genau der Transition, die das
  Budget automatisieren soll.
- **Sticky Aktivierung.** `ThinkProcessDocument.getActivatedDeferredTools()` wird
  persistiert — die Aufgabenform offenbart sich im Verlauf des Process und bleibt
  danach heiß.
- **Discovery.** `tool_list(prefix?)` → `{count, inContext[], available[],
  packHints{}}`, `tool_description(names[])` (max. 25, aktiviert), `invoke_tool`,
  `how_do_i`, plus der Discovery-Block im System-Prompt (Name + `searchHint`).
- **Alphabetische Sortierung** in `visibleResolved()` — ausdrücklich als
  „cache-marker stability requirement". Das ist eine Randbedingung für den Entwurf,
  siehe unten.
- **Das Engine-Action-Tool läuft außerhalb.** `StructuredActionEngine`
  (`:498-499`) baut `allSpecs = readToolSpecs(tools)` + `buildActionToolSpec()`.
  `arthur_action` ist also nicht demotierbar — kostet aber **+1** auf jede Zählung.

## Entwurf

### 1. `maxTools` im Modell-Katalog

Neues Feld auf `ModelInfo` (`vance-brain/.../ai/ModelInfo.java`), gefüllt aus dem
Per-Modell-Document (`_vance/model/<instance>/<slug>.yaml`, dort neben
`contextWindowTokens`/`defaultMaxOutputTokens`/`size`).

- **Default gehört auf Provider-Ebene.** Da die Grenze eine Endpoint-Eigenschaft
  ist, ist `_provider.yaml` der natürliche Ort für den Default (heute nur
  `displayName`/`wireType`/`authType`), mit Per-Modell-Override.
- **Nur Manual-Layer, nie Auto-Discovery.** Ein Provider-Listing gibt die Zahl
  nicht her — sie ist eine API-Grenze, keine Beobachtung. Nach der bestehenden
  Regel (Discovery schreibt Beobachtungen, keine Klassifikationen) also bundled
  bzw. Operator-Edit; eine Zeile ins Manual `_vance/eddie/manuals/ai-model-catalog.md`.
- **Semantik „nicht gesetzt" = unbegrenzt**, nicht 0. Für Provider ohne
  dokumentierte Anzahl-Grenze (Anthropic) bleibt das Feld leer; dort regiert das
  Token-Budget, nicht die Anzahl.
- **Das Budget ist das Minimum über die ganze Chain.** Die Surface wird einmal pro
  Turn gebaut, die Chain wandert danach weiter. Genau daran ist der Vorfall
  gestorben: beide Einträge bekamen 163. **Lücke:** `ChainEntry` trägt heute nur
  `delegate`/`label`/`policy`, kein `ModelInfo` — das Minimum muss dort gebildet
  werden, wo die Chain zusammengebaut wird (`EngineChatFactory`), und in den
  Klassifizierungs-Aufruf hineinreichen.

### 2. Statische Klasse vs. dynamisches Signal

Drei Klassen — aber **Klasse und Nutzungssignal sind verschiedene Achsen**:

| Klasse | Bedeutung | Quelle |
|---|---|---|
| `mandatory` | nie demotierbar | `MANDATORY_TOOLS` + Engine-Action-Tool |
| `kandidat` | primary, solange Budget reicht | Engine-`allowedTools`, Recipe-`allowedToolsAdd`, Built-in-Default |
| `optional` | default deferred, wird durch Aktivierung heiß | Packs, MCP, selten gebrauchte Familien |

- **Die Klasse wird aus der Quelle abgeleitet**, nicht pro Tool annotiert. 343
  Tool-Klassen mit einer Gruppe zu versehen wäre viel Fleischarbeit — und würde
  erneut versuchen, Wichtigkeit statisch festzuschreiben. Dazu eine kurze,
  explizite Override-Liste für die Fälle, in denen die Ableitung nachweislich
  falsch liegt.
- **Usage/Recency ordnet nur innerhalb einer Klasse**, nie über Klassengrenzen.
  Sonst verdrängt eine viel benutzte Bequemlichkeit ein selten gebrauchtes, aber
  notwendiges Tool.
- **Das Ranking entscheidet Mitgliedschaft, nicht Reihenfolge.** Das `tools`-Array
  bleibt alphabetisch sortiert (`visibleResolved()`, Cache-Marker-Stabilität). Wer
  das Array nach Rang umsortiert, bricht bei jedem Rangwechsel den Prompt-Cache-Prefix.
- **Pack-Tools brauchen einen anderen Ort als das Recipe.** Ein Recipe kann nicht
  55 MCP-Tool-Namen aufzählen; die Einordnung gehört als `priority`/Klasse auf das
  `ServerToolDocument` — dort ist es ohnehin Operator-Wissen („welches meiner
  Packs ist für dieses Projekt wichtig").

### 3. Die Triage-Funktion

Ein Schritt am Ende von `classify(...)`: solange
`primary.size() + 1 (Action-Tool) > budget`, das jeweils niedrigst-priorisierte
**Familie** von primary nach deferred schieben.

- **Granularität = Familie/Pack, nicht Einzeltool.** Ein halb sichtbares Pack
  (`conversations_list` sichtbar, `conversations_history` nicht) ist schlechter als
  ein komplett deferred Pack: das Modell fängt an und läuft in die Wand.
- **Floor respektieren, nicht überschreiben.** Ist Floor + Action-Tool größer als
  `maxTools`, ist das ein Konfigurationsfehler → beim Spawn laut scheitern, nicht
  still demotieren.
- **Headroom.** Nicht auf `maxTools` auffüllen: `activated` wächst zur Laufzeit.
  Budget = `maxTools − headroom`.
- **Derselbe Check im Aktivierungspfad.** `tool_description` schiebt Tools nach
  primary. Ohne Prüfung dort kommt derselbe 400 mitten in der Arbeit statt beim
  ersten Turn. Dazu eine Obergrenze für die Aktivierungsmenge selbst (sonst wächst
  sie über einen langen Process unbegrenzt) — Eviction „least recently activated".
- **Niemals still.** Was rausfällt, gehört ins Log **und** in den Discovery-Block.
  Ein stumm abgeschnittenes Tool liest sich für das Modell wie „existiert nicht" —
  und dann behauptet es genau das gegenüber dem User.

### 4. Messdaten — zwei verschiedene Uhren

**Per-Process-Aktivierungs-Recency.** Praktisch gratis: `activatedDeferredTools`
liegt schon auf dem Process, es braucht nur einen Zeitstempel statt eines
Set-Eintrags. Scope ist genau der, in dem die Aufgabenform bekannt ist; kein
Leaken zwischen Usern. Das ist das Signal für Eviction unter Druck.

**Cross-Session-Usage** (pro Projekt/Tenant) ist neuer persistenter Zustand — und
hat einen Rückkopplungs-Haken, der beim Entwurf eingeplant werden muss: was
demotiert wird, wird seltener benutzt, weil es schwerer erreichbar ist, also sinken
seine Zahlen, also bleibt es demotiert. Ohne Gegenmaßnahme ratifiziert die
Statistik den Status quo statt ihn zu korrigieren. Entweder man akzeptiert das
explizit (dann ist es ein Bootstrap-Default, kein Lernsignal), oder man zählt
**alle Auflösungswege** — auch Discovery-Treffer über `tool_list`/`how_do_i`, nicht
nur Aufrufe. Discovery-Nachfrage ist das ehrlichere Bedürfnis-Signal als der
Aufruf, weil sie vor der Hürde steht, nicht dahinter.

Zwei Umsetzungsdetails:

- **Eigene Ablage, nicht Micrometer.** Tool-Name als Tag über 343 Tools ist
  kardinalitäts-grenzwertig, und Micrometer-Daten sind laut eigener Konvention über
  die Brain-API gar nicht abfragbar — der Triage-Schritt muss sie aber lesen. Also
  eine eigene Aggregation, Muster `event_log`/`magrathea_journal`.
- **Neu sortieren nur dort, wo sich das `tools`-Array sowieso ändert.** Eine
  Aktivierung bricht den Cache-Prefix ohnehin — genau dann ist Umsortieren gratis.
  Ein eigenständiger Re-Sort ohne Anlass zahlt den Cache-Bruch ohne Gegenwert.

### 5. Config-Drift muss sich selbst korrigieren

Steht im Katalog 200 und der Endpoint erzwingt 128, hilft das Budget nicht.
`array_above_max_length` sollte deshalb **nicht** die Chain weiterschalten, sondern
einmal mit verschärftem Budget wiederholen und den Drift als WARN benennen (mit
Provider/Modell und beiden Zahlen). Heute verbrennt der Fall den zweiten
Chain-Eintrag für einen garantiert identischen Fehler.

## Invarianten

1. Der Floor wird nie demotiert; Floor > Budget ist ein Spawn-Fehler, keine
   stille Kürzung.
2. Das Engine-Action-Tool zählt mit (+1) und ist nie demotierbar.
3. Demotion ist immer sichtbar: Log + Discovery-Block.
4. Die Reihenfolge des `tools`-Arrays bleibt alphabetisch (Cache-Marker).
5. Budget = Minimum über **alle** Chain-Einträge.
6. Familien fliegen ganz oder gar nicht.

## Entschiedene Fragen (P0-Umsetzung)

- **Familie = abgeleitet, nicht deklariert.** `ToolFamily`: Pack-Prefix vor `__`,
  sonst erstes `_`-Segment. Kein neues Feld an 343 Tool-Klassen; wo die Ableitung
  falsch liegt, ordnen `vance.tools.budget.{keep,drop-first}-families` oder ein
  Recipe-Eintrag (Name oder Prefix-Muster `doc_*`) nach.
- **`maxTools` per Provider + Modell-Override.** `_provider.yaml` trägt den
  Default (die Grenze gehört dem Endpoint, ein Gateway bedient 100 Modelle),
  das Modell-Document überschreibt. `ModelCatalog` reicht das Provider-Sidecar
  jetzt in `buildInfo` durch. Ein explizites `maxTools: 0` am Modell heißt
  „keine Grenze" und unterdrückt den Provider-Default.
- **Headroom 0, Reserve 1.** Erste Messung am 2026-08-12 zeigte den Preis: bei
  `reserved=9` schnitt die Triage 162 → 119, obwohl 127 gepasst hätten. Der eine
  Slot für das außerhalb angehängte Action-Tool ist zwingend (119 primary → 120 im
  Request), das Polster war es nicht: Aktivierungen re-triagieren über das nächste
  `classify`, und der einzige echte Wachstumspfad danach — `withAdditional` mit
  Skill-Tools — justiert jetzt selbst nach (`refitToBudget`, neue Tools als „keep").
  `max-activated-tools: 40` bleibt.
- **Floor bleibt bei zwei Einträgen.** Der Budget-Schritt respektiert
  `MANDATORY_TOOLS` und wirft `ToolBudgetException`, wenn das Limit den Floor
  nicht hält. Das Engine-Action-Tool (`arthur_action`) wird in
  `StructuredActionEngine` **außerhalb** der Klassifikation angehängt und ist
  damit ohnehin nicht demotierbar — es zählt über `external-reserve` mit.

## Erste Messung (2026-08-12, `tool_usage_stats`)

1191 Calls im Projekt `openai-gpt-5-6-sol`, und zwei Befunde, die die
Datenbasis geradezogen haben:

- **Von den 36 demotierten Tools hatte kein einziges gemessene Nachfrage.** Der
  Schnitt traf also exakt die kalte Zone — Arthurs `dropFirst`-Liste stimmt für
  dieses Projekt.
- **Die Zahlen taugten trotzdem nicht als Lernsignal.** Erstens waren
  Wrapper und Backend doppelt gezählt (9 Paare mit identischem Wert:
  `file_read` 153 / `client_file_read` 153, …), weil der `invokeDelegate`-Pfad
  durch denselben Listener lief. Zweitens war der Schlüssel projekt-, nicht
  rollen-scoped: Frankies `file_read`-Flut hätte Arthurs Ranking mitgeprägt.
  Drittens steht `discoveryHits` bei 0 — im Log liefen null echte
  `tool_description`-Dispatches, der Zähler ist unbenutzt, nicht kaputt.

Beides ist gefixt (Delegate-Opt-out am Listener, `recipeName` im Schlüssel). Die
alten Zeilen sind verworfen — ohne Migration: die Collection existierte erst seit
demselben Tag und war nie gepusht, betroffen war also genau eine lokale Instanz
(dort per Hand geleert, inklusive des alten projekt-scoped Unique-Index). Eine
registrierte Migration hätte einen Zustand adressiert, in dem keine andere
Datenbank je war. Die Beförderungsregel
(Nachfrage darf die Klassengrenze überschreiten) bleibt bewusst offen, bis
Arthur selbst messbar Tools ruft — auf 1191 Calls eines einzigen Workers
gebaut wäre sie derselbe statische Rateschluss in neuem Kostüm.

## Weiter offen

- **Sind deferred Tools nativ aufrufbar oder nur über `invoke_tool`?** Der
  `ContextToolsApi`-Javadoc sagt „directly callable" (und begründet damit den
  Ausschluss von `invoke_tool` aus dem Floor), gleichzeitig kann ein Modell kein
  natives tool-call für ein Schema emittieren, das nicht im Request steht. Davon
  hängt ab, ob der Floor **bedingt wachsen** muss: sobald das Budget bindet, wird
  `invoke_tool` von Bequemlichkeit zur einzigen Brücke zu allem Demotierten.
  Praxis-Test vor P2: eine Session mit bindendem Budget und einer Aufgabe, die
  ein demotiertes Tool braucht.
- **Gehört `how_do_i` in den Floor, wenn vorhanden?** Bei 163 heißen Tools ist
  „welches Tool kann das?" akademisch, bei einem harten Schnitt auf ~119 wird es
  zur Hauptverkehrsader. Die aktuelle Ausschluss-Begründung ist Verfügbarkeit
  („darf fehlen") — das ist ein Argument gegen *Pflicht*, keines gegen *Vorrang,
  wenn da*.
- **Darf Nachfrage die Klassengrenze überschreiten?** Eine Stufe Beförderung
  (`dropFirst` → built-in, built-in → keep) bei nachgewiesener Nachfrage würde
  aus dem Prior eine Startvermutung machen, die die Messung überstimmt. Zwei
  Randbedingungen: der Floor bleibt unantastbar, und die Neuberechnung muss
  **quantisiert** bleiben (Aktivierungsgrenzen / Schwellenübertritte), weil jede
  Änderung der Array-*Mitgliedschaft* den Prompt-Cache-Prefix bricht. Kein
  Exploration-Mechanismus: kalte Familien probeweise hochzuziehen kostet genau
  diese Cache-Stabilität für spekulativen Nutzen — der Korrektor ist
  `discoveryHits`.
- **Echte Zahlen anderer Provider** sind unbelegt. Gemessen ist genau ein
  Endpoint mit 128; für alle anderen bleibt `maxTools` leer, bis entweder ein
  Operator sie setzt oder der Endpoint sie uns beibringt.

## Vorgehen

**P0 — Budget mit langweiliger statischer Ordnung. ✅ gebaut 2026-08-12.**
`maxTools` im Katalog (Provider + Modell), Minimum über die Chain, Triage-Schritt
in `classify` (Familien-Granularität, Floor-Immunität, Headroom), Aktivierungen
über dieselbe Stufe gekappt, Drift-Lernen statt Chain-Advance. Abweichung vom
Entwurf: der In-Place-Retry desselben Turns ist **nicht** gebaut — der
Resilient-Layer bricht mit klarer Meldung ab und lernt das Limit, der nächste
Turn schneidet passend. Ein Mid-Flight-Rebuild hätte die Ranking-Information in
den AI-Layer ziehen müssen, wo sie nicht hingehört.

**P1 — Instrumentieren.** Demotions **und** Aktivierungen protokollieren, dazu die
Discovery-Nachfrage. Heute wissen wir nicht, wie oft der Discovery-Pfad überhaupt
gegangen wird.

**P2 — Feinsortierung entscheiden.** Erst mit den Zahlen aus P1 über
Usage-Gewichtung, Headroom-Größe und Klassen-Overrides entscheiden. Die
Instrumentierung ist billiger als die Spekulation.

## Abgrenzung

- **`planning/archive/arthur-tool-manifest-slimming.md`** — gleiches Symptom (dort 171
  Tools am 2026-07-29), aber komplementär: das ist **Kuration** (Arthurs
  Primär-Manifest per Recipe verschlanken, senkt die Ursache), dieses Dokument ist
  der **Wächter** (automatisch, generisch, greift auch wenn ein Projekt morgen ein
  neues MCP-Pack verbindet, das niemand kuratiert hat). Beide sollten existieren;
  das Budget ersetzt die Kuration nicht. *Hinweis:* jenes Dokument benutzt noch die
  alten Namen `find_tools`/`describe_tool` (seit 2026-08-05 `tool_list`/`tool_description`).
- **`planning/archive/tool-surface-followups.md` Task 1** — Budget auf der
  Token-/Auswahlqualitäts-Achse („wie viele primary bevor es kippt", Messung
  2026-07-25: 113 primary ≈ 6.5k Tokens). Andere Achse, dieselbe Größe: dort
  Qualität, hier eine harte Provider-Schranke. Die Messmethode (Trace-basiert) ist
  für P1 wiederverwendbar.
- **`planning/archive/tool-discovery-consolidation.md`** (erledigt) — liefert die
  Discovery-Fläche, auf der dieses Konzept ruht. Ohne `tool_list`-Bucket-Trennung
  (`inContext`/`available`) wäre Demotion für das Modell nicht nachvollziehbar.

## Testing

Unit-Tests, keine QA-Lane nötig:

- `ContextToolsApiClassifyTest` erweitern: Familien-Granularität, Floor-Immunität,
  Headroom, Minimum-über-Chain, Fehler bei Floor > Budget.
- Aktivierungspfad: Aktivierung über dem Budget evictet statt zu sprengen.
- Ein Dump des finalen Surface pro Process als Vorher/Nachher-Anker (analog
  `ToolSurfaceDumpE2ETest`, `@Tag("manual")`).

## Nebenbefunde aus demselben Log (eigene Tickets, nicht Teil dieses Plans)

- `vance-brain1.log:3503` — `The model 'deepseek-v4-pro' does not exist or you do
  not have access to it.` Beide Agrajag-Diagnose-Prozesse (08:29:05) sind daran
  gestorben.
- Ein einziges fehlgeschlagenes `file_read` auf ein nicht existierendes `AGENTS.md`
  erzeugt **zwei** Agrajag-Spawns (`:3252` Wrapper-Backend, `:3319` Wrapper) —
  dieselbe Exception, zweimal diagnostiziert. Ob „File not found" überhaupt ein
  Tool-Health-Incident ist, ist die zweite Frage.
- `McpToolPackFactory` hat den `intellij_mcp`-Pack in ~9 Minuten **495×** gebaut
  (je 55 Tools, `tools/list` pro Aufruf), obwohl die Tools als deferred nie im
  Request landen. Die Connection ist gepoolt, das Listing offenbar nicht.
