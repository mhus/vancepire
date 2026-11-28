# Events: synchrone Antwort + `async`-Schalter

> Status: **implementiert 2026-08-19.** Output-Durchreichung, `async`,
> Auth-Pflicht (§8b), `outputToAgents` (§8c) und `event_fire`-Output (§8a)
> stehen; Spec `specification/public/events.md` nachgezogen. Zwei
> Abweichungen vom Entwurf sind in §13 begründet.
>
> Auslöser: die Anbindung von Fremdsoftware über vance-ode.
> Konkreter Erstfall ist ein News-Sammler (Hrafnagud), der Artikel-Titel und
> -Teaser übersetzen lassen will. Der naheliegende Weg — ein Event feuern und
> die Übersetzung zurückbekommen — scheitert heute daran, dass der
> Event-Endpoint nur eine Spawn-ID zurückgibt.
>
> **Kern-Befund:** Es muss dafür fast nichts erfunden werden. `ActionResult`
> trägt seit jeher ein `output`-Feld, `ScriptOutcomeMapper` füllt es
> vollständig aus dem JS-Rückgabewert, und Script-Actions laufen im
> Event-Handler ohnehin schon **synchron**. Das Ergebnis wird an genau einer
> Stelle weggeworfen (`UrsaEventService:310`). Die Erweiterung besteht im
> Wesentlichen darin, ein bereits berechnetes Ergebnis durchzureichen.
>
> Zwei verworfene Entwürfe sind in §3 dokumentiert, damit die Entscheidung
> nachvollziehbar bleibt — beide waren aufgesetzt statt eingepasst.

---

## 1. Ausgangslage

Events sind der externe Trigger-Pfad (`specification/public/events.md`):
`GET|POST /brain/{tenant}/event/{project}/{event}`, JWT-frei, Bearer-Token
aus der Event-YAML (inline oder als Setting-Referenz), POST-Body landet
unausgepackt unter `params.payload`.

Drei Trigger-Pfade teilen sich dieselbe Action-Hierarchie:

| Pfad | Auslöser | Wartet ein Aufrufer? |
|---|---|---|
| Scheduler | Zeit | nein |
| Ursahook | Vancetope-internes Lifecycle-Event | nein |
| **Event** | externer HTTP-Call | **ja** |

```java
// vance-api/.../action/TriggerAction.java:21
public sealed interface TriggerAction
        permits TriggerAction.Recipe, TriggerAction.Script, TriggerAction.Workflow
```

Alle drei laufen durch denselben `ActionExecutorRegistry`
(`ActionExecutor<A extends TriggerAction>`, Dispatch nach Klasse).

Die Spec formuliert die heutige Grenze explizit:

> Events sind v1 **synchron im Spawn**: der Caller bekommt 200 mit
> `workflowRunId` […] zurück, sobald die Action **angemeldet** wurde. Es gibt
> keine Wait-for-Completion-Variante, kein Polling-Token, kein Rate-Limiting.
> — `events.md` §Vorspann

> **Keine Output-Sammlung.** Der Caller bekommt die spawned-ID […] und muss
> selbst pollen. Script-Actions geben keine ID und keinen Output zurück (sind
> sync, der HTTP-`200` ist das Acknowledge). — `events.md` §8 („Was Events nicht sind“)

---

## 2. Der Befund: das Ergebnis existiert bereits

### 2.1 `ActionResult` trägt Output

```java
// vance-brain/.../action/ActionResult.java:22
public record ActionResult(
        ActionOutcome outcome,
        @Nullable String spawnedId,
        @Nullable Map<String, Object> output,      // ← existiert
        @Nullable String errorMessage)
```

Mit Fabrikmethoden, die die beiden Modi bereits unterscheiden:

| Fabrik | Bedeutung | Zeile |
|---|---|---|
| `ActionResult.success(output)` | abgeschlossen, Ergebnis liegt vor | 37 |
| `ActionResult.scheduled(spawnedId)` | angestoßen, Ergebnis kommt später | 42 |
| `ActionResult.scheduled(spawnedId, output)` | angestoßen **und** Zwischeninfo | 53 |

Das Modell sagt also schon: *manche Actions liefern, manche melden nur an.*

### 2.2 `ScriptOutcomeMapper` füllt ihn vollständig

```java
// vance-brain/.../action/ScriptOutcomeMapper.java:31
public static ActionResult mapValue(@Nullable Object value)
```

| JS-Rückgabe | Ergebnis | Zeile |
|---|---|---|
| `null` / `undefined` / void | `success(Map.of())` | 34 |
| Objekt (Map) | `mapObjectReturn(...)` — inkl. Wrapper-Pattern-Erkennung | 117/131 |
| Array (List) | `success({value: [...]})` | 42 |
| String / Number / Boolean | `success({value: x})` | 46 |
| Function / Promise / Host-Objekt | **explizites `failure`** mit `non-serializable-return:` | 51 |

Das ist keine Skizze, sondern eine ausgearbeitete Konvention mit
Fehlerbehandlung — gebaut, damit Workflow-`catch:`-Blöcke sauber routen
können.

### 2.3 Auch Spawn nutzt `output`

`SpawnActionExecutor:364` gibt `ActionResult.success(out)` mit einer
`hint`-Map zurück, wenn ein Process desselben Namens bereits existiert
(Soft-Success). `output` ist also kein totes Feld, sondern in Benutzung.

### 2.4 Und dann wird es fallengelassen

```java
// vance-brain/.../ursaeventtrigger/UrsaEventService.java:310
return new UrsaEventTriggerResult(targetName, result.spawnedId(), correlationId, firedAt);
```

`result.output()` taucht in `UrsaEventTriggerResult` (:78) nicht auf. Der
Controller baut daraus:

```java
// vance-api/.../ursaevents/EventTriggerResponse.java:21
public class EventTriggerResponse {
    private String event;
    private String workflowName;
    private String workflowRunId;
}
```

Der Spec-Satz „Script-Actions geben keinen Output zurück" beschreibt damit
keine Designentscheidung, sondern **dieses weggeworfene Feld**.

### 2.5 Script-Actions laufen bereits synchron

```java
// vance-brain/.../action/ScriptActionExecutor.java:124 → :150
result = scriptExecutor.run(new ScriptRequest(...));
```

Inline, im Thread des Aufrufers. Der HTTP-Caller wartet heute schon auf das
Script — er bekommt nur nichts. Ein `async: false` für Scripts **beschreibt
den Ist-Zustand, es ändert ihn nicht.**

### 2.6 `vance.llm` ist LightLlm, nicht ein zweiter Modell-Zugang

```
vance.llm.call(...) / .callForJson(...)
  └─ ScriptLightLlmApi            (VanceScriptApi.java:1390)
       └─ LightLlmService.call / .callForJson
```

Damit gelten automatisch: Erzwingung von `internal: true` auf dem Recipe,
Modell-Aliase samt Fallback-Ketten über die normale Cascade, Scope-Bindung
über den `ToolInvocationContext` (ein Script kann seinen Tenant/Projekt-Scope
nicht verlassen), und beide Rückgabeformen (Text bzw. Schema-JSON mit
Retry-Budget).

Ein Übersetzungs-Recipe ist deshalb ein Config-Profil wie `follow-up` oder
`how-do-i` — kein Sonderweg.

---

## 3. Verworfene Alternativen

### 3.1 Vierte `TriggerAction`-Variante `llm:`

Erster Entwurf: eine Action-Variante, die direkt einen LightLlm-Call macht
und dessen Text zurückgibt.

**Verworfen, weil sie zwei von drei Trigger-Pfaden nicht bedienen kann.**
Scheduler und Ursahook haben keinen wartenden Aufrufer; eine Action, deren
ganzer Zweck „Ergebnis an den Caller" ist, hätte dort eine Ablehnungsregel
beim Config-Load gebraucht. Eine sealed-Hierarchie, deren Varianten je nach
Trigger-Pfad gültig oder ungültig sind, sagt nicht mehr „das sind die Dinge,
die ein Trigger tun kann".

Dazu kommt: die Variante wäre überflüssig. `vance.llm.call(...)` in einem
dreizeiligen Script leistet dasselbe, und der Prompt liegt in beiden Fällen
als Recipe-Dokument vor.

### 3.2 Wait-for-Completion für Recipe- und Workflow-Spawns

Zweiter Entwurf: der Event hält die HTTP-Verbindung, bis der gespawnte
ThinkProcess bzw. Magrathea-Run terminiert.

**Verworfen für v1, aus drei Gründen:**

1. **Unbegrenzte Laufzeit.** Ein ThinkProcess ist lane-serialisiert und kann
   Minuten laufen. Eine so lange gehaltene Verbindung stirbt an der nächsten
   Zwischenstation — Reverse-Proxy, Load-Balancer, der Proxy des Aufrufers.
2. **Die Fehlersemantik hat keine Antwort.** Was liefert der Endpoint, wenn
   der Process auf `BLOCKED` geht und auf Nutzereingabe wartet? Oder auf
   `SUSPENDED`? Es gibt weder Ergebnis noch Fehler, nur „wartet" — und das
   ist kein Response-Code.
3. **Es verdoppelt die Semantik jedes Events**, weil jede Konfiguration eine
   synchrone und eine asynchrone Lesart bekäme.

§6 hält den Pfad offen, auf dem das später nachgezogen werden *könnte*, ohne
die Response-Form zu ändern.

---

## 4. Entwurf A: Output durchreichen

Zwei additive Feld-Ergänzungen, kein neues Vokabular.

```java
// UrsaEventService.UrsaEventTriggerResult (:78)
public record UrsaEventTriggerResult(
        String targetName,
        @Nullable String workflowRunId,
        @Nullable Map<String, Object> output,      // NEU
        String correlationId,
        Instant firedAt)
```

```java
// EventTriggerResponse
private String event;
private String workflowName;
private String workflowRunId;
private Map<String, Object> output;                // NEU
```

`workflowRunId` bleibt unverändert stehen. Die Spec nennt den Namen selbst
„aus historischen Gründen" und einen Rename Backlog — das ist ein eigener
Vorgang, nicht Teil dieser Änderung.

`EventTriggerResponse` trägt `@GenerateTypeScript("events")`; das neue Feld
erscheint also automatisch in `@vance/generated`. Kein manueller Schritt,
aber der Client-Build muss einmal durchlaufen.

**Response-Formen** spiegeln damit direkt `ActionResult`:

```json
{ "event": "translate-article", "output": { "value": "…" } }
{ "event": "import-all", "workflowName": "import", "workflowRunId": "run_…" }
```

`@JsonInclude(NON_NULL)` sorgt dafür, dass jeweils nur das gefüllte Feld
erscheint.

---

## 5. Entwurf B: `async: true | false`

### 5.1 Semantik

Einheitlich für alle Action-Varianten: **„auf Abschluss warten oder nicht".**

| Action | `async: false` | `async: true` | Default |
|---|---|---|---|
| `script:` | heutiges Verhalten **+ Output** | **neu**: feuern und sofort zurück | `false` |
| `recipe:` | v1 nicht unterstützt | heutiges Verhalten | `true` |
| `workflow:` | v1 nicht unterstützt | heutiges Verhalten | `true` |

Die Defaults sind bewusst „was heute passiert": **kein bestehendes Event
ändert sein Verhalten.** Scripts geben lediglich zurück, was sie ohnehin
schon berechnen.

### 5.2 Warum die ungleiche Abdeckung hier in Ordnung ist

Anders als bei der verworfenen `llm:`-Variante (§3.1) ist die **Bedeutung**
des Schalters für alle drei dieselbe. Ungleich ist nur die *Abdeckung*, und
die folgt aus einer Eigenschaft der Actions selbst: ein Script ist begrenzt,
ein Spawn ist es nicht. Das ist eine wahre Aussage über die Actions, keine
Ausnahme im Konzept.

`async: false` auf `recipe:`/`workflow:` wird beim Config-Load **abgelehnt**
mit einer Meldung, die auf den Polling-Pfad verweist — nicht stillschweigend
ignoriert.

### 5.3 Was `async: true` für Scripts neu bringt

Heute blockiert ein Event, das ein fünf Minuten laufendes Import-Script
anstößt, den Aufrufer fünf Minuten. Es gibt keine Möglichkeit, „nur feuern"
zu sagen. Das ist eine echte Lücke, unabhängig vom Übersetzungs-Anlass.

Fehler eines `async: true`-Scripts gehen an niemanden zurück — landen aber im
bestehenden `UrsaEventLogService`, also auch hier kein neuer Begriff.

---

## 6. Timeout und 202-Degradierung

`async: false` braucht eine Obergrenze, und zwar eine, die **unter** der des
Aufrufers und unter der jedes dazwischenliegenden Proxys liegt.

Läuft sie ab, ist die richtige Antwort **nicht** ein Fehler:

```
HTTP 202  { "event": "…", "workflowRunId": "…" }
```

Die Verbindung gibt auf, die Arbeit nicht. Der Caller hat die ID und kann
pollen.

Das ist zugleich der Pfad, auf dem §3.2 später nachgezogen werden könnte:
Wenn Recipe/Workflow eines Tages auf Abschluss warten sollen, ändert sich die
Response-Form **nicht** — es füllt sich nur bei kurzen Läufen `output` statt
`workflowRunId`. Der Entwurf schließt die Tür also nicht zu.

Konfiguration: ein Feld am Event (`timeout: PT30S`) mit einem
Property-Default. Kein neues Cascade-Konzept.

---

## 7. Was sich ausdrücklich nicht ändert

| | |
|---|---|
| Scheduler, Ursahook | unberührt. Sie ignorieren `output` heute — richtig so, dort wartet niemand. Status quo, kein Sonderfall. |
| `TriggerAction` | bleibt sealed mit drei Varianten. |
| Auth, `params`, `payload`, `runAs` | unverändert. |
| `workflowRunId` | bleibt (Rename ist eigener Vorgang). |
| Payload → Pebble | keine neue Konvention: der Body liegt weiterhin unausgepackt unter `params.payload`, Templates greifen `{{ payload.… }}` ab. |

---

## 8. Bewusst nicht Teil dieser Änderung: Spend-Guard

Ein Event, dessen Script `vance.llm` aufruft, kostet pro Call Tokens. Die
Event-Config **deklariert das nicht** — das Script tut es, der Loader sieht
es nicht.

Das ist eine reale Eigenschaft, aber **keine, die diese Änderung
einführt**: Scheduler und Ursahooks können heute schon Scripts mit
`vance.llm` feuern. Den Output durchzureichen macht das weder besser noch
schlechter.

Wenn ein Guard gewünscht ist, gehört er in einen eigenen Vorgang und sollte
den bestehenden Begriff nutzen — `AgrajagChecker`
(`vance-brain/.../agrajag/AgrajagChecker.java:34`), der Cooldowns nach
Subject führt, wie Zarniwoop es mit `research:<instance>:<modality>` macht.
Ein Subject `event:<tenant>:<project>:<name>` fügt sich dort ein. **Kein
neuer `rateLimit:`-YAML-Schlüssel.**

Offen bleibt außerdem die Frage, ob ein `llm:`-nutzendes Event `auth:`
erzwingen sollte. Ebenfalls eigener Vorgang.

---

## 8a. `event_fire`: vom Prüfwerkzeug zum Funktionsaufruf

**Entschieden (2026-08-19): `event_fire` trägt den Output ebenfalls.** Das ist
kein zusätzliches Feld, sondern ein Kategorienwechsel — mit Folgen, die hier
festgehalten sind.

### 8a.1 Heute: ein Prüfwerkzeug

`UrsaEventFireTool` (`vance-brain/.../tools/ursaevent/UrsaEventFireTool.java`)
antwortet mit `correlationId`, `targetName`, `spawnedId`, `logPath` und dem
Hinweis „Read '<logPath>' via doc_read for the per-trigger log" (:104–110).
Die Spec beschreibt den Zweck als „Für End-to-End-Verifikation aus dem Chat"
(`events.md` §8b).

**Der Output ist heute auf keinem Weg erreichbar.** `UrsaEventLogService`
schreibt in das Log-Document nur `spawnedId` (:251, :269) — der Rat „lies das
Ergebnis über `logPath`" liefert den Auslöse-Vermerk, nicht den
Rückgabewert eines Scripts.

Das Durchreichen ist damit **eine neue Fähigkeit, keine Bequemlichkeit.**

### 8a.2 Was dadurch entsteht

Der Agent ruft eine konfigurierte Fähigkeit auf und bekommt ihr Ergebnis in
den Kontext. Damit ist eine Agenten-Fähigkeit definierbar als **Event-YAML +
Script + Recipe** — cascade-aufgelöst pro Projekt, Prompt als editierbares
Dokument, jeder Aufruf im Event-Log auditierbar.

Bisher heißt „dem Agenten eine Fähigkeit geben": ein Java-Server-Tool bauen
oder ein MCP-Pack anbinden. Das ist der eigentliche Ertrag dieser Änderung;
Übersetzung ist nur der erste Fall.

### 8a.3 Was sich ausdrücklich **nicht** ändert

| | |
|---|---|
| **Lane-Blockade** | Status quo. Script-Actions laufen bereits synchron (§2.5), `event_fire` blockiert den Agenten-Turn also heute schon für die Script-Dauer — es verwirft das Ergebnis nur. |
| **Rekursion** | Strukturell unmöglich: `VanceScriptApi` hat kein Event-Fire, und Recipe-Events sind async-only. Ein synchroner Zyklus kann nicht entstehen. |

### 8a.4 Die Berechtigungsfrage, die dadurch entsteht

Die Spec begründet, warum `event_fire` **ohne Bearer-Token-Check** feuert:
„weil die Engine durch die Tenant-/Project-Gate schon vertrauenswürdig ist"
(§8b). Diese Begründung wurde formuliert, als der Ertrag eine **ID** war.
Jetzt ist der Ertrag **Daten**.

Ein Event, das gerade deshalb `auth.tokenSetting:` trägt, weil sein Ergebnis
nur an Token-Inhaber gehen soll, wird damit für jeden Agenten im Projekt
lesbar.

Verschärfend kommt `runAs` hinzu: es wird honoriert, wenn das Quell-Dokument
`$meta.privileged` trägt (Ursa-Loader-Gate). Dieses Gate beantwortet
**„darf das als jemand anderes laufen?"** — es beantwortet **nicht**
**„darf der Aufrufer das Ergebnis sehen?"**. Mit Output fallen beide Fragen
zusammen, und nur die erste hat ein Gate.

**Entschieden (2026-08-19)** — siehe §8b (Auth-Pflicht) und §8c
(Output-Freigabe an Agenten). Die ursprünglich erwogene Option „Token-Bypass
bei Events mit `auth:` nicht mehr gewähren" ist mit §8b **gegenstandslos
geworden**: wenn jedes Event Auth trägt, träfe sie alle Events und würde
`event_fire` abschaffen.

### 8a.5 Zwei harte Anforderungen

**Kontext-Deckel.** Script-Rückgaben sind unbegrenzt; ohne Obergrenze landet
ein 200-KB-Blob im Agenten-Kontext. Kappen, und die Kürzung im Ergebnis
erkennbar machen (nicht still abschneiden). Vgl.
`planning/archive/model-context-inflation-lab.md`.

**Bedingte Antwortform.** Bei `async: true` gibt es keinen Output. Die
Tool-Description muss das aussprechen, sonst wartet das Modell auf ein Feld,
das nie kommt, und wiederholt den Aufruf.

### 8a.6 Folgeentscheidung: Output ins Log?

Wenn der Agent den Output bekommt, sollte das Log-Document ihn dann auch
tragen? Dafür spricht Auditierbarkeit (der Aufruf ist sonst nur halb
protokolliert), dagegen die Größe. Vorschlag: gekürzt aufnehmen, mit
demselben Deckel wie in §8a.5.

---

## 8b. Auth wird Pflicht (Default-Umkehr)

**Entschieden (2026-08-19): Ein Event ohne Auth muss dies ausdrücklich
erklären.** Heute gilt „ohne `auth:` ist der Event öffentlich"
(`events.md` §2) — der unsichere Fall ist der stille. Das dreht sich um.

### 8b.1 Form

Ein dritter, gleichrangiger Zweig im bestehenden `auth:`-Block, statt eines
neuen Schlüssels daneben:

```yaml
auth:
  public: true          # genau eines aus: tokenSetting | token | public
```

Das spiegelt die Disjunktionen, die es schon gibt — „genau eines aus
`recipe:`/`script:`/`workflow:`" und „niemals Setting + Literal
gleichzeitig".

Fehlt der `auth:`-Block ganz, wird **beim Config-Load abgelehnt**, nicht erst
beim Request. Ein 401 zur Laufzeit sähe wie ein Token-Problem aus; die
Ablehnung beim Laden nennt den Fehler dort, wo er gemacht wurde. Die Meldung
muss die Ein-Zeilen-Reparatur enthalten.

Öffentliche Events bleiben ausdrücklich legitim — IoT-Push, CI-Hooks von
Systemen ohne Header-Kontrolle, manueller `curl`-Trigger stehen so in der
Spec. `public: true` ist kein Makel, nur keine Unterlassung mehr.

### 8b.2 Sprengradius und Migration

Im Repo: **keiner.** Das einzige Event-Dokument in-tree
(`qa/kits/event-kit/documents/_vance/events/ping.yaml`) trägt bereits
`auth.token`. Gebundelte Events unter `vance-defaults` gibt es nicht.

Draußen: **Breaking Change.** Events werden lazy über die Cascade aufgelöst,
nicht beim Boot inventarisiert — ein bestehendes öffentliches Event fällt
also erst beim nächsten Trigger um, ohne Vorwarnung. Bei einem
Sicherheits-Default ist Fail-Closed richtig, aber es gehört als Breaking
Change in die Spec und in die Release-Notiz.

### 8b.3 Was es **nicht** löst

Die Auth-Pflicht schließt die Agenten-Lücke aus §8a.4 **nicht**:
`event_fire` umgeht den Token-Check per Definition. Sie verschiebt die
Grenze nur auf der externen Seite. Für den Agenten-Pfad gilt §8c.

---

## 8c. Output-Freigabe an Agenten

**Entschieden (2026-08-19): konfigurierbar, nicht pauschal unterdrückt.**

### 8c.1 Die Grenze liegt beim Aufrufer, nicht bei `runAs`

Der erste Entwurf wollte den Output unterdrücken, sobald `runAs` gesetzt ist.
Das zieht die Linie falsch: `runAs` wird nicht versehentlich gesetzt. Die
relevante Asymmetrie ist, **ob der Aufrufer sich ausgewiesen hat**.

| Pfad | Aufrufer autorisiert? | Output |
|---|---|---|
| Webhook (`UrsaEventService.trigger`, :96) | ja — Token, nach §8b immer | immer |
| `event_fire` (`triggerAdmin`, :325) | nein — Bypass ist der Zweck | konfigurierbar |

Diese Unterscheidung existiert im Code bereits als **zwei Methoden**. Die
Freigabe hängt sich an eine vorhandene Naht, ohne neue Verdrahtung.

### 8c.2 Schalter und Default

```yaml
runAs: ci-bot
outputToAgents: true      # Default: false wenn runAs gesetzt, sonst true
```

Der bedingte Default folgt der Privilegiengrenze statt einer Konvention:

- **ohne `runAs`** läuft das Script als Eigentümer des Events und liefert
  Daten, an die ein Agent im selben Projekt ohnehin käme — keine
  Grenzüberschreitung, Output frei;
- **mit `runAs`** gibt es eine Überschreitung, und der Agent hat sich nicht
  ausgewiesen — dann ein bewusstes Flag.

Verworfene Alternative: uniformer Default `true` mit Schalter für den
vorsichtigen Betreiber. Simpler, aber der stille Fall wäre wieder der
unsichere — jemand hängt `runAs` an ein bestehendes Event und ändert damit
unbemerkt, wer dessen Ergebnis sehen kann.

### 8c.3 Verhältnis zum bestehenden Gate

`runAs` wird nur honoriert, wenn das Quell-Dokument `$meta.privileged` trägt
(Ursa-Loader-Gate). Das gatet, **wer solche Dokumente schreiben darf** —
nicht, wer sie aufrufen darf. `outputToAgents` ist die zweite, fehlende
Hälfte und ersetzt das erste Gate nicht.

---

## 9. Umsetzungsschritte

1. `UrsaEventTriggerResult` um `output` erweitern; `UrsaEventService:310`
   reicht `result.output()` durch.
2. `EventTriggerResponse` um `output` erweitern; Controller (`:57`, `:71`)
   füllt es. Client-Build einmal laufen lassen (`@GenerateTypeScript`).
3. `async` ins Event-YAML-Schema + Parser, Default per Action-Variante
   (§5.1). Ablehnung von `async: false` auf `recipe:`/`workflow:` beim
   Config-Load.
4. `timeout` ins Schema, Property-Default, 202-Degradierung (§6).
5. Ausführungspfad für `async: true` bei Scripts (Executor + Log-Anbindung an
   `UrsaEventLogService`).
6. `auth.public: true` ins Schema als dritter Disjunktions-Zweig; fehlender
   `auth:`-Block wird beim Config-Load abgelehnt (§8b). Meldung muss die
   Reparatur nennen. `event_set` validiert mit demselben Loader, greift also
   automatisch.
7. `outputToAgents` ins Schema, bedingter Default (§8c.2); ausgewertet
   **nur** im `triggerAdmin`-Pfad (:325), nicht in `trigger` (:96).
8. `event_fire` um `output` erweitern (§8a) — inklusive Kontext-Deckel und
   angepasster Tool-Description (bedingte Antwortform bei `async: true`
   **und** bei `outputToAgents: false`). Der bisherige `note`-Text („lies
   das Log") wird für Script-Events irreführend und ist mitzuziehen.
9. Entscheiden, ob der Output (gekürzt) ins Event-Log-Document geht (§8a.6).

Reihenfolge-Hinweis: 6 ist ein Breaking Change und unabhängig vom Rest —
er kann vorgezogen und separat ausgeliefert werden, damit die
Sicherheits-Umkehr nicht in einem Feature-Release untergeht.

---

## 10. Testplan

| Fall | Erwartung |
|---|---|
| Script gibt String zurück, `async` unbeschrieben | 200, `output.value` == String |
| Script gibt Objekt zurück | 200, `output` == Objekt (Wrapper-Pattern greift) |
| Script gibt `undefined` zurück | 200, `output` == `{}` |
| Script gibt Function zurück | Fehler-Outcome, `non-serializable-return:` |
| Script wirft | bestehende `ScriptOutcomeMapper`-Fehlerabbildung, kein Output |
| `async: true` auf Script | 200 **ohne** `output`, Script läuft weiter, Ergebnis im Event-Log |
| `async: false` auf `recipe:` | Config-Load lehnt ab, Meldung nennt den Polling-Pfad |
| Recipe-Event unverändert | 200 mit `workflowRunId`, **kein** `output` |
| Script überschreitet `timeout` | 202 mit ID |
| Bestehende Event-Docs ohne `async` | Verhalten unverändert |
| `event_fire` auf Script-Event | Tool-Response trägt `output` |
| `event_fire` auf Recipe-Event | Tool-Response trägt `spawnedId`, **kein** `output` |
| `event_fire`, Script-Rückgabe über Deckel | gekürzt **und** als gekürzt erkennbar |
| Event-Doc ohne `auth:`-Block | Config-Load lehnt ab, Meldung nennt `auth.public: true` |
| Event-Doc mit `auth.public: true` | Webhook ohne Token → 200 |
| Event-Doc mit `auth.tokenSetting` **und** `public: true` | Config-Load lehnt ab (Disjunktion) |
| `runAs` gesetzt, `outputToAgents` unbeschrieben | `event_fire` **ohne** `output`; Webhook mit Token **mit** `output` |
| `runAs` gesetzt, `outputToAgents: true` | `event_fire` mit `output` |
| kein `runAs` | `event_fire` mit `output` |

Dazu ein E2E-Test in `qa/ai-test/` mit `@Tag("it")` (kein Modell-Call — das
Script gibt einen konstanten Wert zurück).

Dazu **`TranslateEventLlmTest`** (`@Tag("llm")`, Fixture
`qa/kits/translate-event-kit/`) — das Zielszenario ohne Stubs: HTTP-POST
von außen mit Bearer-Token → Event → Script → `vance.llm.call` →
`article-translate`-Recipe (`internal: true`) → Übersetzung zurück in
`output.value`. Zwei Richtungen (de und en), weil ein einzelner
Deutsch-Test auch bestünde, wenn `targetLang` das Template nie erreichte
und das Recipe fest auf Deutsch stünde. Der dritte Fall prüft, dass ein
falscher Token vor dem Modell-Aufruf abgewiesen wird — Auth-Fehler dürfen
nichts kosten.

---

## 11. Doku-Folgen

`specification/public/events.md` ist an vier Stellen zu korrigieren, weil sie
den heutigen Zustand als Designaussage formulieren:

| Stelle | heute | danach |
|---|---|---|
| Vorspann | „keine Wait-for-Completion-Variante" | gilt nur noch für Spawn-Actions |
| §1 Tabelle | „gibt die spawned-ID zurück […] oder `null` bei Script" | Script liefert `output` |
| §3 REST-Endpoint (Status-Tabelle) | „bei Script-Action `null`“ | `output`; 202 bei Timeout |
| §8 „Was Events nicht sind (v1)“ | „**Keine Output-Sammlung.**“ | gilt nur noch für Spawn-Actions |

Dazu das Event-YAML-Schema (§2) um `async`, `timeout`, `auth.public` und
`outputToAgents`, und ein Absatz, der die Modi und die v1-Abdeckung benennt.

Zwei weitere Stellen, die durch §8b/§8c inhaltlich falsch werden:

| Stelle | heute | danach |
|---|---|---|
| §2 Schema-Kommentar | „optional; ohne `auth:` ist der Event öffentlich" | `auth:` ist Pflicht, `public: true` ist die explizite Erklärung |
| §8b `event_fire`-Zeile | „ohne Bearer-Token-Check, weil die Engine … vertrauenswürdig ist" | Begründung gilt nur noch für den Auslöser, nicht für den Output — Verweis auf `outputToAgents` |

Die Auth-Umkehr ist ein **Breaking Change** und gehört zusätzlich in die
Release-Notiz, nicht nur in die Spec.

`specification/public/trigger-actions.md` bleibt unberührt — die Hierarchie
ändert sich nicht.

Nach Umsetzung: Eintrag in `CLAUDE.md` unter Referenz bei
`specification/public/events.md` ergänzen (synchroner Modus + `async`).

---

## 12. Anschluss

Erst mit dieser Änderung wird der Event-Pfad für vance-ode
brauchbar, und zwar für mehr als Übersetzung: **jede Single-Shot-Fähigkeit,
die ein Script berechnen kann, wird damit als reine Konfiguration von außen
erreichbar** — Klassifikation, Zusammenfassung, Titel-Generierung,
Intent-Erkennung. Das ist genau die Konsumenten-Liste aus
`specification/public/light-llm-service.md`, nur eben auch für Fremdsoftware.

Der Vorteil gegenüber dem MCP-Weg (`specification/public/mcp-server.md`):
kein Service-Account, keine JWT-Refresh-Kette im Fremdsystem, Auth pro
Fähigkeit statt pro Konto — und der Prompt bleibt ein editierbares Dokument.

---

## 13. Abweichungen bei der Umsetzung

### 13.1 Kein eigenes `timeout`, keine 202-Degradierung

§6 sah ein Event-Feld `timeout` plus einen 202-Ausgang vor, wenn die Wartezeit
abläuft. Bei der Umsetzung stellte sich heraus, dass beides **dead config**
gewesen wäre:

Der einzige synchrone Pfad ist die Script-Action, und die ist bereits durch
`script.timeoutSeconds` begrenzt — ein Feld, das seit jeher im Schema steht.
Spawns warten nie. Es gibt in v1 also keinen unbegrenzten Wartefall, den ein
zweiter Timeout hätte auffangen können, und einen 202-Ausgang, der nie
erreicht wird, hätte niemand je verifiziert.

Der Gedanke aus §6 bleibt gültig, sobald `async: false` auf Spawns
ausgeweitet würde — dann ist der 202-Ausgang der Weg, und die Response-Form
trägt ihn schon.

### 13.2 Zurückgehaltener Output darf auch nicht im Log stehen

Nicht im Entwurf, beim Verdrahten aufgefallen: §8a.6 wollte den Output
(gekürzt) ins Log-Document schreiben, §8c wollte ihn Agenten vorenthalten
können. Beides zusammen ist ein Widerspruch — das Log liegt im
Document-Layer des Projekts, sein Publikum ist **derselbe Agent**, der per
`doc_read` darauf zugreift. Hätten wir den Wert dort abgelegt, wäre
`outputToAgents: false` reine Dekoration gewesen.

Umgesetzt: `summariseOutput(output, visible)` schreibt bei fehlender
Sichtbarkeit den Marker `[withheld — outputToAgents: false]`. Damit bleibt
die Prüfspur ehrlich — man sieht, *dass* etwas produziert wurde — ohne den
Wert zu veröffentlichen. Die Regel gilt für **beide** Trigger-Pfade, auch
für den authentifizierten Webhook: dessen Aufrufer ist berechtigt, die Leser
des Log-Dokuments sind es nicht zwangsläufig.
