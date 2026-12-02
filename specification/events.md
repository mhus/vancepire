# Vancetope — Events

> Ein **Event** ist ein extern auslösbarer, REST-erreichbarer Trigger, der einen Workflow-Run startet. Events liegen als YAML-Dokumente unter `_vance/events/<name>.yaml` im Document-Layer, werden über die übliche Cascade aufgelöst (`Projekt → _tenant`) und sind über einen JWT-freien Endpoint adressierbar: `GET|POST /brain/{tenant}/event/{project}/{event}`.
>
> Events sind der dritte Trigger-Pfad neben **Scheduler** (zeitbasiert) und **Ursahooks** (in-prozessual). Sie sind der Brückenkopf für die Außenwelt — Webhooks, IoT-Push, CI-Hooks, manuelle `curl`-Trigger.
>
> Authentifizierung ist **Pflicht** und läuft über einen YAML-konfigurierten Bearer-Token; der Token kann inline stehen oder als Setting-Referenz über die Setting-Cascade aufgelöst werden, damit Secrets nicht in Dokumenten landen, die Operatoren editieren. Ein bewusst offener Event erklärt das mit `auth.public: true` — der unsichere Fall ist der ausgesprochene, nicht der stille.
>
> Ein Event antwortet je nach Action-Variante verschieden — und zwar so, wie die Variante es kann. Ein **Script** läuft zu Ende und liefert seinen Rückgabewert unter `output` zurück; ein **Recipe-** oder **Workflow-Spawn** ist offen und meldet nur, dass er gestartet ist (`workflowRunId`). `async: true` schaltet ein Script auf Feuern-und-Zurück, `async: false` ist für Spawns nicht zulässig: auf einen lane-serialisierten Think-Process zu warten ist unbegrenzt und kann auf Nutzereingabe blockieren — das wäre weder Ergebnis noch Fehler. Kein Polling-Token, kein Rate-Limiting. *Anmerkung:* der Response-Feldname ist aus historischen Gründen `workflowRunId`, trägt aber Workflow-Run-ID und Process-ID — ein Rename ist Backlog.
>
> Siehe auch: [workflows](workflows.md) | [scheduler](scheduler.md) | [ursahooks](ursahooks.md) | [settings-system](settings-system.md) | [recipes](recipes.md)

---

## 1. Begriffe

| Begriff | Was es ist |
|---|---|
| **Event-Doc** | YAML-Document unter `_vance/events/<name>.yaml` im Projekt oder im `_tenant`-Tenant-Scope. Dateiname (ohne `.yaml`) ist der Event-Name. |
| **Event-Trigger** | Ein einzelner REST-Call gegen `/brain/{tenant}/event/{project}/{event}`. Wenn alle Checks passen, dispatched er die im Event-Doc deklarierte `TriggerAction` (Recipe/Script/Workflow) durch den `ActionExecutorRegistry` und gibt zurück, was die Variante liefern kann: die spawned-ID bei Recipe/Workflow, den Rückgabewert unter `output` bei einem synchronen Script. |
| **Bearer-Token** | Optionaler shared Secret, in der Event-YAML konfiguriert (inline oder per Setting-Referenz). Wird im `Authorization: Bearer <token>`-Header erwartet. |
| **Payload** | JSON-Body eines POST-Calls. Wird unter `params.payload` an den gespawnten Workflow durchgereicht — kein Auspacken, kein Schema-Matching. |
| **runAs** | Identität, unter der der gespawnte Workflow-Run läuft. Fällt auf den `createdBy` des Event-Docs zurück, wenn die YAML nichts setzt. |

**Event ↔ Scheduler ↔ Ursahook:** Drei Trigger-Pfade in Vancetope. Scheduler triggert per Zeit, Ursahook per Vancetope-internes Lifecycle-Event, Event per externem HTTP-Call. Alle drei feuern dieselbe `TriggerAction`-Hierarchie (Recipe / Script / Workflow — siehe [trigger-actions](trigger-actions.md)) durch denselben `ActionExecutorRegistry`. Keiner trägt eigene Spawn-Logik — alle reichen Parameter weiter.

---

## 2. Event-YAML-Schema

```yaml
# _vance/events/github-pr.yaml

description: "GitHub-PR-Webhook → pr-review-Workflow"

# Action-Variante: genau eines aus recipe: / script: / workflow:
workflow: pr-review                # Workflow-Name (Cascade: Projekt → _tenant)

enabled: true                      # default true; false → 404 (Existenz nicht geleakt)

methods: [POST]                    # erlaubte HTTP-Methoden, default: GET + POST. Nur GET und POST sind v1 erlaubt
auth:                              # PFLICHT — genau eines der drei
  tokenSetting: events.github.token  # Setting-Cascade-Schlüssel — oder:
  # token: hunter2                 # ...inline-Literal (testfreundlich) — oder:
  # public: true                   # ...ausdrücklich offen (IoT-Push, CI-Hook ohne Header-Kontrolle)

params:                            # statische Params, in den Action-Run gemergt; POST-Body landet zusätzlich unter params.payload
  source: "github"

runAs: ci-bot                      # optional; default: createdBy des Event-Docs
async: false                       # nur für script:; default script=false, spawn=true
outputToAgents: true               # default: false wenn runAs gesetzt, sonst true — siehe §8b
tags: [ci, github]
from: github/push                  # optional, nur Information: aus welchem Katalog-Trigger der Event gemacht wurde (§2a)
```

### 2a. Event aus einem Katalog-Trigger

Der Service-Katalog (`_vance/service-catalog/<name>.yaml`, `workflows.md` §3.3) beschreibt unter `triggers:` Vorlagen für Events
(`mode: webhook`) und Scheduler (`mode: poll`). `POST /brain/{tenant}/project/{project}/workflow-triggers` mit
`{service, trigger, workflow, name?, inputs?}` (Project WRITE; `inputs` = was der Trigger abfragt, `workflows.md` §3.2a) macht aus einer Webhook-Vorlage ein **gewöhnliches** `_vance/events/<name>.yaml`:
die Vorlage (`event:`, z. B. Signatur und Idempotenz-Header) plus `workflow:` und `from: <service>/<trigger>`. Ohne `auth` in der
Vorlage bekommt der Event `tokenSetting: events.<name>.token`. Der Event wird vom Loader wie jeder andere validiert; ein bestehender
Name wird nicht überschrieben (409). Die Antwort nennt den Pfad der URL und die Einstellung, unter der das Geheimnis hinterlegt
werden muss. **Anmeldung beim Anbieter.** Hat der Trigger `subscribe:`, ruft der Server das Tool auf, **bevor** das Dokument geschrieben wird: mit der
öffentlichen URL (`vance.web.public-base-url`, fehlt sie → 409) und einem **eigenen Geheimnis** pro Event (32 Zufallsbytes, hex), das als
PASSWORD-Einstellung `events.<name>.secret` im Projekt liegt — die Vorlage zeigt dann dorthin, nicht auf einen geteilten Schlüssel. Die ID der
Registrierung (`idFrom`) steht im Event unter `subscription:`. Scheitert die Anmeldung, entsteht kein Event; scheitert danach das Schreiben,
wird die Registrierung zurückgenommen (`unsubscribe`), sonst riefe der Anbieter weiter. Die Antwort trägt dann `subscribed: true` und kein
`secretSetting` — es gibt nichts von Hand einzutragen.

**Löschen:** `DELETE …/workflow-triggers/{event}` meldet zuerst beim Anbieter ab (`unsubscribe` mit `${subscription}`), dann wird das
Dokument gelöscht. Lässt sich die Registrierung nicht entfernen, bleibt der Event stehen (502); `?force=true` löscht trotzdem. **Wer das
Dokument direkt löscht, lässt die Registrierung beim Anbieter zurück** — der Editor muss diesen Weg gehen.

**Poll-Trigger** (`mode: poll`) machen keinen Event, sondern einen Workflow mit Schleife und einen Scheduler (`workflows.md` §3.2a „Polling“); die Antwort trägt
`mode: poll`, den Pfad des Schedulers und den Namen des Workflows (`workflow`). `workflow:` in der Anfrage ist dafür optional — nennt sie einen
vorhandenen Workflow, ruft der neue ihn je Eintrag auf. Löschen über denselben `DELETE` entfernt Scheduler und Zustand; der Workflow bleibt.

**`from:` steuert nichts zur Laufzeit** — der Editor kann damit anzeigen, dass die Vorlage sich geändert hat.

**Pflichtfeld (Action-Variante):** Genau eines aus `recipe:`, `script:`, `workflow:` — Disjunktion analog Scheduler. Recipe-Variante spawnt einen ThinkProcess (mit `initialMessage?`-Feld); Script-Variante führt ein JS-Document/Workspace-Script im `TRIGGER_SCOPED`-Sandbox aus; Workflow-Variante startet einen Magrathea-Workflow-Run. Schema-Details: [trigger-actions §3](trigger-actions.md).

Alles andere hat sinnvolle Defaults (`enabled: true`, `methods: [GET, POST]`, keine Auth, keine Params).

**Mutually exclusive:** `auth.token:` und `auth.tokenSetting:` dürfen nicht beide gesetzt sein.

**Methoden-Whitelist:** Nur `GET` und `POST` v1. `PUT`/`DELETE` werden im Loader abgelehnt — sie haben semantisch keine Rolle in einem one-shot Trigger.

---

### 2b. Schlichter Webhook per REST

Ein Event ohne Katalog, das einen Workflow startet, legt die Web-UI (Workflow-Editor, [workflows](workflows.md) §13.1) über die Admin-REST an:

- `POST /brain/{tenant}/project/{project}/events` mit `{ workflow, name?, description? }` (Project **ADMIN**, wie das Schreiben eines Schedulers — das Event läuft unter seinem Autor). Der Server schreibt ein gewöhnliches `_vance/events/<name>.yaml` (`workflow:`, `methods: [POST]`, `auth.tokenSetting: events.<name>.token`), erzeugt einen Bearer-Token (32 Zufallsbytes, hex) und legt ihn als **`PASSWORD`-Setting** `events.<name>.token` im Projekt ab. Die Antwort (`201`) trägt `urlPath`, `tokenSetting` und den **Token im Klartext — nur dieses eine Mal**; das Dokument nennt nur den Setting-Schlüssel, nie den Wert. Fehler: `400` (kein Workflow, ungültiger Name — Kleinbuchstaben, Ziffern, `-`, `_`, `.`, höchstens 64 Zeichen), `409` (Event existiert). Schlägt das Schreiben des Dokuments fehl, wird der Token wieder entfernt.
- `DELETE /brain/{tenant}/project/{project}/events/{name}` (Project ADMIN) löscht ein Event des Projekts und das Token-Setting, **sofern** es `events.<name>.token` heißt (ein von mehreren Events geteilter Schlüssel bleibt). Ein Event, das beim Dienst angemeldet ist (`subscription:`), wird mit `409` abgelehnt — es geht über `DELETE …/workflow-triggers/{event}` (§2a), damit der Dienst abgemeldet wird.

Nicht angeboten wird ein offenes Event (`auth.public`) oder eine Signatur: das ist Handarbeit im YAML.

## 3. REST-Endpoint

```
GET  /brain/{tenant}/event/{project}/{event}                      → 200 EventTriggerResponse
POST /brain/{tenant}/event/{project}/{event}                      → 200 EventTriggerResponse
       Headers (optional): Authorization: Bearer <token>
       Body (POST, optional): application/json oder application/x-www-form-urlencoded
```

### 3.1 Routing: der Trigger geht dahin, wo das Projekt ist

Ein Event spawnt Arbeit auf der Lane des Projekts, muss also dort laufen, wo das Projekt gehalten wird. Ablauf auf dem Pod, der den HTTP-Call annimmt:

1. Event auflösen, `enabled` prüfen, Methode prüfen, **Bearer-Token prüfen**.
2. `ProjectLocator.locate(autoStart=true)` — **blockierend**, bis das Projekt oben ist (Workspace übernommen oder leer angelegt, Engines gestartet, Status `RUNNING`).
3. Hält ein anderer Pod die Lease, geht der Trigger dorthin (`UrsaEventForwarder`).

**Die Reihenfolge ist Teil der Zusicherung:** ein unbekannter Event-Name oder ein falsches Token darf **kein** Projekt hochfahren — sonst wird der Endpunkt zum Weg, fremde Cluster arbeiten zu lassen.

**Cold Start ist Absicht.** Ein Event-Trigger ist reaktiv und deshalb **kein** Grund, ein Projekt dauerhaft auf einem Pod zu halten (siehe cluster-project-management.md §2.1). Der erste Trigger nach einem Neustart zahlt den Start, jeder weitere findet das Projekt oben. Die Alternative wäre, jedes Projekt mit einem Webhook ganzjährig an einen Pod zu binden.

**Genau ein Hop**, erzwungen über den Header `X-Vance-Event-Forwarded` — sonst könnte eine Lease, die mitten im Flug den Besitzer wechselt, die Anfrage zwischen zwei Pods pendeln lassen.

**Der Marker allein beweist nichts, und deshalb genügt er nicht.** Diese Route ist JWT-frei und läuft nie durch den `InternalAccessFilter`, das Internal-Token wird auf `/brain/**` also nirgends geprüft — ein beliebiger Aufrufer könnte den Header setzen und damit die Owner-Auflösung überspringen, also Arbeit auf eine Lane legen, die auf diesem Pod gar nicht existiert. Der Hop muss sich deshalb mit dem Shared Secret ausweisen (`X-Vance-Internal-Token`, constant-time via `MessageDigest.isEqual` in `UrsaEventForwarder.isTrustedHop`).

Ein **unbewiesener** Marker wird **ignoriert und geloggt (WARN)**, nicht abgelehnt: der Request läuft dann über die normale Owner-Auflösung weiter. Diese Abstufung ist sicher — ein Pod, der selbst Besitzer ist, findet sich und arbeitet lokal —, während ein 4xx eine echte Weiterleitung an einem falsch gesetzten Secret scheitern ließe. Weitergeleitet wird an den **öffentlichen** Endpunkt mit dem Original-Token: der Zielpod authentifiziert selbst, statt dem Hop zu vertrauen, und ein `401` vom Besitzer bleibt ein `401`. Antwortet der Besitzer nicht, ist das ein `502` — lokal weiterzulaufen würde die Arbeit auf die falsche Lane legen. Scheitert dagegen schon das *Platzieren*, läuft der Trigger lokal weiter (fail-open), so wie vor der Einführung des Routings.

**Nicht geroutet** werden `triggerAdmin` und das `event_fire`-Tool: die laufen aus einem Prozess-Kontext, der ohnehin schon im Projekt sitzt.

Antwortform:

```json
{
  "event": "github-pr",
  "workflowName": "pr-review",
  "workflowRunId": "a3f9c1d2"
}
```

### Fehler-Codes

| Status | Bedeutung |
|---|---|
| `200` | Action dispatched. Bei Workflow-Action `workflowRunId` im Body; bei Recipe-Action die Process-ID unter demselben Feld (historischer Name); bei synchroner Script-Action der Rückgabewert unter `output` (Skalar/Array unter `output.value`, Objekt als es selbst — dieselbe Konvention wie im Workflow-Layer). Bei `async: true` weder das eine noch das andere. |
| `401` | Event verlangt Bearer-Auth, kein/falscher Token mitgeschickt. |
| `404` | Event existiert nicht, ist `enabled: false`, liegt über der Anzahl-Quota des Mandanten (§5.3a-bis), oder ist falsche Methode (siehe unten). |
| `405` | Event existiert, akzeptiert aber die HTTP-Methode nicht. |
| `415` | POST-Body ist weder `application/json` noch `application/x-www-form-urlencoded`. |
| `400` | POST-Body ist nicht parsbares JSON. |
| `429` | Zu viele asynchrone Script-Events laufen bereits (§3.2). |
| `502` | Workflow-Spawn ist fehlgeschlagen (z.B. Workflow-YAML fehlt, Required-Param leer). |
| `503` | Magrathea ist deaktiviert (`vance.services.magrathea=false`), oder `auth.tokenSetting:` referenziert ein leeres Setting (Misconfig). |

**Existenz-Leakage:** Disabled Events liefern explizit `404`, nicht `403` — damit ein Angreifer aus dem Response-Code nicht ableiten kann, dass der Event-Name existiert. Bearer-Mismatch liefert `401`, weil das den Caller auf die Existenz hinweist; das ist akzeptabel, weil Bearer-Auth ohnehin opt-in ist.

### 3.2 Obergrenze für asynchrone Script-Events (`429`)

`vance.events.async.max-concurrent` (Default **32**, `0` = aus) begrenzt, wie viele `async: true`-Script-Events gleichzeitig laufen dürfen. Ist keine Slot frei, antwortet der Endpunkt **429** und der Aufruf wird nicht angenommen.

Der Grund ist die Kombination aus drei Eigenschaften dieser Route: kein JWT, kein Rate-Limit, und bei `async: true` eine sofortige Antwort. Solange das Skript noch auf dem Request-Thread lief, war der Servlet-Pool eine implizite Decke; das sofortige Antworten hat sie entfernt. `timeoutSeconds` begrenzt, wie *lange* ein Lauf dauert, nie **wie viele** es sind — ein `auth.public: true`-Skript-Event mit `async: true` ließe einen Aufrufer sonst so schnell Arbeit starten, wie er Verbindungen öffnen kann.

**Abgelehnt statt eingereiht:** wer „gerade nicht" hört, kann es erneut versuchen; wer still in eine Warteschlange gelegt wird, kann einen angenommenen Lauf nicht von einem verworfenen unterscheiden.

**Ein gedrosselter Trigger schreibt *kein* Log-Document.** Ein Dokument pro Ablehnung machte die Bremse zum Verstärker — dieselbe Überlegung wie bei `404` (§8a). Sichtbar ist die Drosselung über die Metrik (`vance.ursaevents.triggers`, `outcome=throttled`) und eine WARN-Zeile.

`0` ist die dokumentierte Notausfahrt für ein Deployment, das seinen eigenen Limiter davorstellt; der Boot loggt dann eine WARN-Zeile, damit die Entscheidung im Log steht.

### Authentication-Bypass im `BrainAccessFilter`

Der Event-Endpoint ist die einzige `/brain/...`-Route außerhalb des JWT-Mints, die ohne JWT erreicht werden darf. Der Bypass ist im `BrainAccessFilter` durch das Regex `^/brain/[^/]+/event/[^/]+/[^/]+/?$` eng begrenzt; alle anderen `/brain/{tenant}/event/...`-Pfade laufen weiter durch die normale JWT-Prüfung. Die eigentliche Auth-Logik liegt im `UrsaEventService` und entscheidet pro Event, ob ein Bearer-Token erwartet wird.

---

## 4. Payload-Handling

Wenn ein POST einen JSON-Body trägt, wird der **als Ganzes** unter dem Schlüssel `payload` in die Workflow-Params gemergt:

```yaml
# Event-Doc:
params:
  source: "github"
```

```json
// POST-Body:
{ "pr_url": "https://github.com/x/y/pull/42", "branch": "main" }
```

Resultiert in dem `start()`-Call:

```java
workflowService.start(tenantId, projectId, "pr-review",
    Map.of(
      "source", "github",
      "payload", Map.of("pr_url", "...", "branch", "main")
    ),
    runAs);
```

Der Workflow zieht sich seine erwarteten Felder aus `params.payload.<key>` heraus. Diese Form ist bewusst gewählt:

1. Kein Auspack-Schema, kein Mapping in der Event-YAML — Events bleiben dünn.
2. Statische `params:` aus der YAML kollidieren nicht mit dem Caller-Payload, weil Letzterer unter eigenem Schlüssel sitzt.
3. Workflows können den `payload`-Block als opaken Blob behandeln (z.B. an einen `agent_task` weiterreichen) oder gezielt Felder herausziehen.

GET-Calls haben keinen Body — `params.payload` fehlt dann; statische Params kommen trotzdem an.

---

## 5. Auth-Modus

### 5.1 Inline-Literal

```yaml
auth:
  token: hunter2
```

Testfreundlich, aber Klartext in der YAML — nur für Dev/Demos. Wenn das Event-Doc per Kit verteilt oder exportiert wird, wandert der Token mit.

### 5.2 Setting-Cascade

```yaml
auth:
  tokenSetting: events.github.token
```

Der `UrsaEventService` resolvt den Token über die Setting-Cascade (Projekt-Setting > `_tenant`-Setting > leer): zuerst als **Passwort-Setting** entschlüsselt (`getDecryptedPasswordCascade`), dann als Klartext (`getStringValueCascade`) — dieselbe Reihenfolge wie beim Signatur-Secret (§5.3a). Ein als `PASSWORD` gespeicherter Token ist damit brauchbar; der Server legt ihn so an (§2b). Wenn das Setting fehlt oder leer ist, antwortet der Endpoint mit `503` (Misconfig). Empfohlen für produktive Events: das Setting im Setting-Editor pflegen, die Event-YAML enthält nur den Referenz-Key.

### 5.3 Constant-time-Vergleich

Der Token-Vergleich nutzt `MessageDigest.isEqual(...)` — keine String-Comparison via `.equals()`. Damit ist die Antwort-Latenz nicht vom Token-Präfix abhängig (keine Timing-Side-Channel auf den Token-Inhalt).

### 5.3a Provider-Signatur (`auth.signature`)

Anbieter wie GitHub oder Stripe schicken kein Bearer-Token, sondern signieren den Body. Das ist die **vierte** Art der
Authentifizierung (neben `token`, `tokenSetting`, `public: true`; genau eine, sonst Ladefehler):

```yaml
auth:
  signature:
    header: X-Hub-Signature-256            # Pflicht — der Header mit der Signatur
    secretSetting: webhook.github.secret   # Pflicht — Setting-Key des gemeinsamen Geheimnisses (Cascade Projekt → _tenant)
    prefix: "sha256="                      # optional — Text vor der Signatur im Header-Wert
    encoding: hex                          # hex (Default) | base64
    timestampHeader: X-Webhook-Timestamp   # optional — Replay-Schutz, siehe unten
    toleranceSeconds: 300                  # Default 300
    signedText: "{timestamp}.{body}"       # optional — worüber der HMAC läuft, siehe unten
```

- Geprüft wird **HMAC-SHA256 über die empfangenen Body-Bytes** (nicht über den geparsten und neu geschriebenen JSON),
  im konstanten Zeitvergleich. Das Geheimnis wird als Passwort-Setting gelesen, ersatzweise als normales.
- **Was signiert wird (`signedText`):** eine Vorlage mit zwei Platzhaltern, `{body}` (die empfangenen Bytes) und `{timestamp}` (der Wert des
  `timestampHeader`). Ohne Angabe gilt `{body}` (GitHub), mit `timestampHeader` `{timestamp}.{body}` (Stripe). Slack signiert
  `v0:{timestamp}:{body}` und schickt `v0=<hex>` in `X-Slack-Signature` — das ist keine Sonderbehandlung, sondern diese Vorlage:
  ```yaml
  auth:
    signature:
      header: X-Slack-Signature
      secretSetting: webhook.slack.secret
      prefix: "v0="
      timestampHeader: X-Slack-Request-Timestamp
      signedText: "v0:{timestamp}:{body}"
  ```
  `{body}` ist Pflicht, `{timestamp}` braucht den `timestampHeader`, jedes andere `{…}` ist ein Ladefehler. Der Body geht als **Bytes** hinein,
  nie über einen String — auch ein Body ohne gültiges UTF-8 wird geprüft; der Zeitstempel so, wie der Anbieter ihn schrieb.
- **Replay-Schutz:** mit `timestampHeader` wird ein Request abgelehnt, dessen Zeitstempel weiter als `toleranceSeconds` von jetzt entfernt liegt —
  ein abgefangener Request lässt sich nicht später erneut senden. Ohne `timestampHeader` ist ein Replay nicht verhindert (so signieren viele Anbieter;
  dafür gibt es `idempotencyHeader`, §5.3c).
- **Formular-Bodys** (`application/x-www-form-urlencoded`, z. B. Slack-Slash-Befehle und Interaktionen, Twilio) werden zu einer Map dekodiert
  und liegen unter `params.payload`; ein wiederholter Name wird zur Liste. Die Signatur wird über die Rohbytes geprüft (`signedText`), die
  Dekodierung ändert daran nichts. Die Quittung binnen drei Sekunden gibt `reply:` (§5.3e).
- Fehlt das Geheimnis im Setting, antwortet der Event `503` (falsch konfiguriert) — **nie** offen. Jede Ablehnung antwortet `401`
  ohne Grund; der Grund (`signature does not match`, `timestamp is more than … s from now`, …) steht im Trigger-Log.
- Eine weitergeleitete Zwischenstation (§3.1) prüft die Signatur nicht erneut: der Pod, der den Request erhielt, hat sie gegen die
  Original-Bytes geprüft, und der Hop beweist sich über das interne Token.

### 5.3a-bis Anzahl aktiver Events (`ursa.quota.event.maxActive`)

Wie viele Events ein Projekt gleichzeitig aktiv haben darf, begrenzt der Mandant über `ursa.quota.event.maxActive` im `_tenant` (Setting-Form `ursa-quota`; leer oder `0` = unbegrenzt). Das Rate-Limit (§5.3b) begrenzt, wie oft **ein** Event feuert; die Anzahl begrenzt, wie viele es gibt — zusammen die Maximallast.

Ein Event über der Grenze behält `enabled: true`, antwortet aber wie ein abgeschaltetes mit `404` (Outcome `over_quota`): die ältesten bleiben aktiv, das Dokument wird nie verändert. Vom Mandanten geerbte Events zählen nicht. Einzelheiten: [trigger-actions §10](trigger-actions.md).

### 5.3b Rate-Limit

Der Event-Endpoint hat kein JWT; ohne Grenze bestimmt der Anrufer, wie schnell Runs entstehen. Jeder Event hat deshalb einen
**Token-Bucket**: bis zu `perMinute` Aufrufe auf einmal, danach füllt er sich mit dieser Rate. Eingestellt wird er je Event
(`rateLimit: { perMinute: 60 }`) oder für alle ohne eigene Angabe über `vance.events.rate-limit-per-minute` (Default `120`);
`0` schaltet ihn aus. Ein Aufruf darüber bekommt `429` mit `Retry-After`; er erzeugt **kein** Trigger-Log-Dokument (sonst wäre die
Abwehr ein Verstärker). Gezählt wird **nach** der Authentifizierung und unter dem normalisierten Event-Namen (Groß-/Kleinschreibung der URL ändert den Bucket nicht):
so kann Fremdverkehr das Budget der echten Zustellungen nicht aufbrauchen. Abgelehnte Aufrufe (falsches Token, falsche Signatur) ziehen aus
einem **eigenen** Bucket gleicher Größe; ist der leer, antworten sie `429` statt `401` und erzeugen kein Trigger-Log-Dokument.
**Zwei Stellen, ein exaktes Limit.** Gezählt wird auf dem Pod, der die Anfrage annimmt — das schützt diesen Pod und spart die
Weiterleitung (§3.1) —, und **noch einmal auf dem Besitzer-Pod** des Projekts, an den die Anfrage weitergegeben wird. Ein Projekt hat
genau einen Besitzer, also ist das Limit dort **exakt pro Event**, gleich über wie viele Pods die Anfragen hereinkamen; ohne Redis oder
sonstige Infrastruktur. Ein `429` des Besitzers geht mit **seinem** `Retry-After` zum Aufrufer durch. Pro Pod bleibt es nur dort, wo es
keinen Besitzer gibt: ein Event, das per URL an das heimatlose `_tenant`-Projekt geht (oder ein Event, dessen Projekt nicht platziert werden
konnte), läuft auf dem annehmenden Pod, und dort zählt dessen Bucket. Eine Grenze, die auch dort podübergreifend halten muss, gehört ins Gateway.

**Abgewiesen wird sofort, nichts wird gehalten.** Ein Aufruf über der Grenze wird nicht verzögert oder eingereiht: er bekommt
`429 Too Many Requests` mit `Retry-After` (Sekunden, RFC 6585 / RFC 9110) und die Verbindung ist frei. Dasselbe gilt für eine
Lieferung, die gerade läuft (`409`), und für eine zu große Anfrage (`413`). Die Buckets selbst bleiben klein: ein Bucket, der fünf
Minuten nicht benutzt wurde, ist ohnehin wieder voll und wird vergessen, und die Zahl ist nach oben begrenzt.

### 5.3e Feste Antwort (`reply:`)

Ein Anbieter erwartet manchmal eine bestimmte Quittung, nicht die Standardantwort (`{event, workflowName, workflowRunId}`):
Slack will für einen Slash-Command binnen drei Sekunden eine 200 mit Text oder JSON. `reply:` ersetzt die Antwort, **die Action
startet unverändert**.

```yaml
reply:
  status: 200            # 200 bis 299, Default 200
  contentType: text/plain  # Default: application/json für Map/Liste, sonst text/plain
  body: "Working on it"   # Text, oder Map/Liste (als JSON); ohne body: leere Antwort
```

Nur für Recipe- und Workflow-Events; ein Script antwortet mit seinem eigenen `output` (der Loader lehnt `reply:` dort ab). Der Status
ist auf 2xx beschränkt, denn eine Fehlerantwort fordert den Anbieter auf, die Lieferung zu wiederholen. Die Antwort wird auf dem
annehmenden Pod gebildet (statische Konfiguration, die jeder Pod sieht), auch bei weitergeleiteten und bei wiederholten Lieferungen.
Sie ist fest: ein Ergebnis des Workflows kann nicht eingesetzt werden (dafür bräuchte es einen Antwort-Schritt, siehe
`planning/integrations-catalog-trigger.md` §5).

### 5.3d Größe der Anfrage

Was ein Aufrufer sendet, wird nur bis `vance.events.max-body-bytes` gelesen (Default 1 MiB). Eine **angegebene** Länge darüber wird mit
`413` beantwortet, **ohne** ein Byte zu lesen; ein Body, der länger ist als angegeben (oder gar keine Länge nennt), wird an der Grenze
abgebrochen. Ohne das bestimmt ein anonymer Aufrufer, wie viel Speicher ein Request belegt. `0` hebt die Grenze auf.

### 5.3c Idempotenz (`idempotencyHeader`)

Anbieter wiederholen eine Lieferung bei Timeout oder Nicht-2xx. Nennt der Event den Header mit der Lieferungs-ID
(`idempotencyHeader: X-GitHub-Delivery`), wird eine bereits beantwortete Lieferung **mit der ersten Antwort** beantwortet statt
einen zweiten Run zu starten; eine, die gerade noch läuft, bekommt `409`. Scheiterte der erste Versuch, wird die ID vergessen,
und die Wiederholung ist ein frischer Versuch. **Auf dem annehmenden und auf dem Besitzer-Pod, nur so lange gemerkt** (`vance.events.idempotency-ttl`, Default zehn
Minuten). Der annehmende Pod reicht die Lieferungs-ID im internen Header `X-Vance-Event-Delivery` weiter (die Header des Anbieters reisen
nicht mit; der interne wird nur auf einem vertrauten Hop gelesen), und der Besitzer — der eine Pod, auf dem das Projekt läuft — erkennt
die Wiederholung auch dann, wenn sie über einen anderen Annahme-Pod hereinkam; seine Antwort geht zurück, und der erste Pod merkt sie sich. Das
deckt die übliche Wiederholung Sekunden später, verspricht aber kein Exactly-once: eine Wiederholung nach Ablauf der Zeit oder nach einem Neustart
des Besitzers läuft erneut.

**Der Speicher kann nicht volllaufen, auch nicht durch immer neue IDs.** Der Cache hat drei Grenzen, keine davon bestimmt ein Aufrufer:
die Lebensdauer, höchstens 10 000 Einträge und **weiche Referenzen** (unter Speicherdruck darf die JVM Einträge vorher verwerfen). Eine
Flut neuer IDs kann alte verdrängen — eine alte Lieferung, die dann noch einmal kommt, läuft erneut —, aber sie füllt den Heap nicht. Die
ID selbst ist auf 256 Zeichen begrenzt (länger → `400`), sonst wäre sie Speicher, den der Aufrufer uns halten lässt. Eine ID wird erst
**nach** der Authentifizierung (Bearer, Signatur oder bewusst offener Event) und dem Rate-Limit vermerkt, ein Unberechtigter kann also keine anlegen.

### 5.4 Kein Auth-Block = öffentlich

Events ohne `auth:` sind ohne Token erreichbar. Das ist legitim für triviale Health-Pings oder rein interne Endpoints — der Operator entscheidet bewusst.

---

## 6. Cascade-Auflösung

Identisch zu Scheduler und Ursahooks: ein Event-Doc kann pro Projekt überschrieben werden, sonst wird die Tenant-Default-Version aus `_vance/events/<name>.yaml` verwendet. Der Resource-Layer (Classpath unter `vance-defaults/`) ist für Events **nicht** unterstützt — Event-Configs tragen tenant-/projekt-spezifische Secrets, ein Classpath-Layer wäre ein Security-Footgun.

```
GET  /brain/acme/event/p1/github-pr
  UrsaEventLoader.load("acme", "p1", "github-pr")
    1. _vance/events/github-pr.yaml im Projekt p1 ?
    2. _vance/events/github-pr.yaml im _tenant-Projekt von acme ?
    3. sonst → Optional.empty() → 404
```

---

## 7. Verhältnis zu Workflows

Ein Event spawnt einen Workflow-Run — nicht eine ThinkSession und nicht direkt ein Recipe. Damit:

- Audit-Trail liegt im Workflow-Journal (`magrathea_journal`), nicht in einem separaten Event-Log.
- Bounds, Tools, allowedTools, Cancel — alles aus der Workflow-Spec.
- One-Shot vs. Long-Running entscheidet der Workflow, nicht der Event. Ein einzelner Event-Call kann einen 7-Tage-Workflow starten — die HTTP-Antwort sagt nur "der Run wurde angemeldet", nicht "der Run ist fertig".

Wenn ein Caller "sync-Workflow" braucht (sofort eine Antwort), gehört das in den Workflow selbst (Terminal-Task mit Result-Mapping in ein anderes System), nicht in den Event. Events bleiben fire-and-forget.

---

## 8. Was Events nicht sind (v1)

- **Kein Rate-Limit, kein Throttling.** Wer den Token kennt, kann eskalieren. Operator-Verantwortung — und für Webhook-Quellen typischerweise OK, weil das auslösende System selbst Frequenz kontrolliert.
- **Keine Signatur-Validierung à la GitHub-`X-Hub-Signature-256`.** Bearer-Token reicht v1. Für Provider-spezifische Signaturen ist ein dedizierter Webhook-Receiver der bessere Ort als der generische Event-Endpoint.
- **Keine Replay-Protection.** Tokens sind statisch, kein Nonce-Tracking.
- **Keine Output-Sammlung für Spawns.** Bei Recipe- und Workflow-Actions bekommt der Caller die spawned-ID (Workflow-Run-ID / Process-ID) und muss selbst pollen, wenn er das Ergebnis braucht — für Workflows über `GET /brain/{tenant}/project/{project}/workflows/runs/{runId}`, für Processes über `GET .../processes/{id}`. Synchrone Script-Actions sind davon ausgenommen: sie liefern ihren Rückgabewert direkt unter `output`.
- **Keine Async/SSE-Variante.** Connection schließt nach `200`.
- **Kein STARTED/COMPLETED-Lifecycle-Log wie beim Scheduler.** Events sind sync — Auth + Spawn-Submission in Millisekunden. Was sich an Sync-Outcome ergibt (success / unauthorized / disabled / spawn_failed / …) wird pro Trigger als Markdown-Document unter `_vance/logs/events/<name>/…` materialisiert (siehe §8a); die *Lauf*-Telemetrie (Workflow-Journal, Process-Lifecycle) bleibt im jeweils zuständigen Subsystem.

Wenn einer dieser Punkte aufkommt: stoppen, Spec erweitern, dann implementieren. Nicht ad-hoc nachziehen.

---

## 8a. Trigger-Log Documents

Jeder Trigger — Webhook oder Admin-Test — hinterlässt ein **Markdown-Document pro Aufruf** unter

```
_vance/logs/events/<eventName>/<isoStamp>-<correlationId>.md
```

im firenden Projekt. Spiegel zu den [Scheduler-Log Documents](scheduler.md#9a-scheduler-log-documents) — das LLM findet beide über `document_list`/`document_read`, kein zusätzliches Tool nötig.

### Inhalt

YAML-Front-Matter + Markdown-Body mit fester Feldliste. Beispiel:

```markdown
---
kind: ursa-event-log
event: github-pr
correlationId: evt_550e8400-…
source: public        # public (webhook) | admin (UI test)
httpMethod: POST
runAs: user_alice
firedAt: 2026-06-09T08:15:00Z
durationMs: 42
outcome: success      # success | disabled | method_not_allowed | unauthorized
                      # | auth_misconfigured | magrathea_unavailable
                      # | spawn_failed | bad_payload | permission_denied
targetName: review-pr   # recipe / workflow / script:<path>
spawnedId: run_xyz
---

# Event 'github-pr' — evt_550e…

- **Fired:** 2026-06-09T08:15:00Z (public POST)
- **Outcome:** success (42 ms)
- **RunAs:** user_alice
- **Target:** review-pr
- **Spawned:** run_xyz
```

### Schreib-Pattern

Anders als beim Scheduler: **ein einzelnes** Document pro Trigger (kein `outcome: pending` mid-flight). Events sind sync — Resolve + Auth + Spawn-Submit dauern Millisekunden, der Outcome steht beim Return fest und wird einmalig per `UrsaEventLogService.record(...)` in einem `finally`-Block aus `UrsaEventService.trigger`/`triggerAdmin` geschrieben. Async-Telemetrie des gespawnten Workflow- oder Recipe-Laufs landet in dessen eigener Surface (Workflow-Journal bzw. Process-Lifecycle).

### Was wird NICHT geloggt

- **`not_found`-Trigger** (Event-Name existiert nicht): kein Document. Sonst könnte beliebiger Webhook-Spam mit `/brain/{tenant}/{project}/events/<random>` den Document-Layer zumüllen.
- **Payload-Body**: nur Größe (`payloadSizeBytes`, sobald sie an der Methode landet) und Content-Type. Bodies werden bewusst nicht persistiert — Webhook-Payloads enthalten häufig Secrets/PII; das Document ist ein Diagnosefeed, kein Forensik-Archiv.

### TTL

`DocumentDocument.expiresAt` mit MongoDB-TTL. Pro-Tenant/-Projekt-Override via Setting `events.log.retentionDays`, Resolution per Schreibvorgang (project → `_tenant` → `application.yml`-Default unter `vance.events.log.retention-days`, default **7**). Gleiche tri-state Mechanik wie beim Scheduler ([scheduler.md §9a](scheduler.md#9a-scheduler-log-documents)):

| Wert | Bedeutung |
|---|---|
| `> 0` | Retention in Tagen, geklemmt auf `<= 365`. |
| `0` | **Infinite** — Document wird geschrieben, `expiresAt` bleibt `null`, Mongo räumt nicht ab. |
| `< 0` | **Disabled** — kein Document-Write; Metriken zählen weiter. |

---

## 8b. Agent-Tools für Events

Fünf Tools im `events`-Toolset, spiegeln das `scheduler`-Set:

| Tool | Label | Wirkung |
|---|---|---|
| `event_list` | `read-only, events` | Alle Events im Projekt-Scope (project-local + cascade-resolved aus `_tenant`), nach Name sortiert. |
| `event_get(name)` | `read-only, events` | Vollständiges YAML + geshapte Metadata. Resolved über die `project → _tenant`-Cascade. |
| `event_set(name, yaml)` | `write, events` | Upsert: validiert YAML mit demselben Loader, den der Webhook-Trigger benutzt, legt das Document an oder ersetzt es (vorheriger Stand wird vom Document-Layer auto-archiviert). Cascade-Tenant-Einträge werden geshadowed, nicht modifiziert — der Write erzeugt einen project-lokalen Override. Antwort trägt `created: true|false`. **Kein** lockMode-Gate wie bei Scheduler — die `auth.tokenSetting:`-Cascade ist die eigentliche Schutzschicht, und Settings sind über dieses Tool nicht beschreibbar. |
| `event_delete(name)` | `write, events` | Hard-Delete der **project-lokalen** Kopie; ein Cascade-resolvierter Tenant-Eintrag gleichen Namens bleibt unangetastet (analog `scheduler_delete`). Antwort trägt `deleted: true|false`. |
| `event_fire(name, payload?)` | `admin, events` | Ruft den Event aus dem aktuellen Project-Scope auf — **ohne Bearer-Token-Check**, weil die Engine durch die Tenant-/Project-Gate schon vertrauenswürdig ist. Genau wie der UI-Test-Trigger geht der Pfad über `UrsaEventService.triggerAdmin`, das Log-Document trägt entsprechend `source: admin`. Bei einem synchronen Script kommt der Rückgabewert unter `output` zurück, sofern `outputToAgents` das erlaubt — damit ist ein Event für einen Agenten ein gewöhnlicher Funktionsaufruf und nicht nur ein Prüfwerkzeug. |

| Parameter | Pflicht | Beschreibung |
|---|---|---|
| `name` | ✓ | Event-Name (ohne `.yaml`-Suffix). |
| `payload` | – | Optionales JSON-Objekt; landet im Workflow/Recipe unter `params.payload`. |

**`event_fire` Response:** `correlationId`, `logPath` (auf das geschriebene Log-Document zeigend), `targetName` (Recipe/Workflow/`script:<path>`), `spawnedId` (process- bzw. workflowRunId) und — bei einem synchronen Script mit erlaubter Sichtbarkeit — `output`. Der Output ist auf 4000 Zeichen gedeckelt; wird gekürzt, trägt er `truncated: true` und `totalChars`, damit das Modell eine gekappte Antwort nicht für eine vollständige hält. Bei Misserfolg wirft das Tool eine `ToolException` mit dem Server-Reason (`not_found`, `disabled`, `magrathea_unavailable`, `spawn_failed`, …); das Log-Document wurde trotzdem geschrieben (Ausnahme `not_found` — Skip-Log wie in §8a).

Spiegelt damit `scheduler_fire` aus [scheduler.md §9](scheduler.md#9-agent-tools): der Agent kann auf eigene Faust einen Event auslösen, das Resultat sofort per `document_read(path = logPath)` einsehen und im Chat melden, ob die Konfiguration trägt.

**`outputToAgents` — wer das Ergebnis sehen darf.** `event_fire` überspringt den Bearer-Check; der Aufrufer hat sich also nicht ausgewiesen. Solange der Event unter seiner eigenen Identität läuft, ist das folgenlos — er liefert Daten, an die ein Agent im selben Projekt ohnehin käme. Sobald `runAs:` eine **fremde** Identität annimmt, ist es eine Grenzüberschreitung, und der Output wird per Default zurückgehalten; `outputToAgents: true` gibt ihn ausdrücklich frei.

**Dieselbe Regel gilt auf dem *unauthentifizierten* Webhook-Pfad** (`auth.public: true`, also `!requiresAuth`): auch dort trägt die HTTP-Antwort den Output nur, wenn `outputToAgents` ihn freigibt — sonst kommt `output: null` zurück. Das Kriterium ist beide Male dasselbe und es ist nicht der Kanal, sondern die fehlende Ausweisung: `auth.public: true` **plus** `runAs:` ist genau die `event_fire`-Konstellation auf der Webhook-Oberfläche. Den Output dem Agenten im Projekt vorzuenthalten und ihn gleichzeitig dem Rückgabewert eines privilegierten Skripts an einen **anonymen** Aufrufer mitzugeben, hätte die Kontrolle genau verkehrt herum.

Der **authentifizierte** Webhook ist davon unberührt und bekommt den Output immer — er hat sich ausgewiesen, und das ist der ganze Unterschied.

Zurückgehalten heißt auch **im Log-Document zurückgehalten** (`output: [withheld — outputToAgents: false]`): das Log liegt im Document-Layer des Projekts, sein Publikum ist also derselbe Agent. Stünde der Wert dort, wäre die Sperre reine Dekoration.

Das ältere Gate `$meta.privileged` beantwortet eine andere Frage — *wer solche Dokumente schreiben darf*, nicht *wer sie aufrufen darf*. `outputToAgents` ist die zweite Hälfte und ersetzt es nicht.

---

## 9. Module / Code

| Schicht | Klasse | Verantwortung |
|---|---|---|
| `vance-api/ursaevents` | `EventDto`, `EventTriggerResponse`, `EventSource` | Wire-Contract. `authConfigured`/`authType` für die UI ohne Secret-Leak. |
| `vance-shared/ursaevents` | `UrsaEventLoader`, `ResolvedUrsaEvent`, `UrsaEventParseException` | YAML-Parsing, Cascade-Lookup, Validierung. Keine Auth-Logik, kein HTTP. |
| `vance-brain/ursaeventtrigger` | `UrsaEventService`, `UrsaEventController`, `UrsaEventLogService` | REST-Endpoint, Bearer-Check, Workflow-Spawn-Delegation. `UrsaEventLogService` schreibt pro Trigger ein Markdown-Document unter `_vance/logs/events/…` (§8a). |
| `vance-brain/tools/ursaevent` | `UrsaEventListTool`/`GetTool`/`SetTool`/`DeleteTool` (`event_list`/`get`/`set`/`delete`), `UrsaEventFireTool` (`event_fire`) | Agent-Tools: CRUD-Set spiegelt scheduler/hook (Upsert via `event_set`, Cascade-resolved Read), plus `event_fire` für End-to-End-Verifikation. Mutationen schreiben/löschen die YAML-Dokumente unter `_vance/events/`; `event_fire` routet über `triggerAdmin` (kein Bearer), siehe §8b. |
| `vance-brain/access` | `BrainAccessFilter` (`EVENT_TRIGGER_PATH` bypass) | JWT-freier Pfad. |

Der `UrsaEventService` hat `ObjectProvider<MagratheaWorkflowService>` — wenn Magrathea feature-flagged abgeschaltet ist, liefert der Service `503` und das Spawning passiert nicht.

Package-Naming: `vance-brain/events/` ist seit langem für den S2C-Notification-Pipeline (WebSocket-Push) reserviert; die externen Trigger-Klassen liegen deshalb unter `vance-brain/ursaeventtrigger/`, um die beiden Subsysteme klar zu trennen.

---

## 10. Beispiel-Setup

### 10.1 GitHub-PR-Webhook

```yaml
# _vance/events/github-pr.yaml
description: "GitHub-PR-Hook → pr-review"
workflow: pr-review
methods: [POST]
auth:
  tokenSetting: events.github.token
runAs: ci-bot
```

```bash
# Setting im Projekt:
vance settings:set events.github.token=<your-token>

# GitHub-Repository → Settings → Webhooks → Add webhook:
URL:           https://brain.example.com/brain/acme/event/p1/github-pr
Content type:  application/json
Secret:        <your-token>          # GitHub schickt es im X-Hub-Signature-Header,
                                     # wir akzeptieren stattdessen den Authorization-Header —
                                     # GitHub-spezifische Signatur ist v1 nicht implementiert.
```

### 10.2 IoT-Sensor-Push

```yaml
# _vance/events/sensor-alert.yaml
description: "IoT-Sensor-Schwellwert überschritten"
workflow: sensor-triage
methods: [POST]
auth:
  tokenSetting: events.sensor.token
```

```bash
curl -X POST \
  -H "Authorization: Bearer $SENSOR_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"sensor": "kitchen-temp", "value": 47.3, "unit": "C"}' \
  https://brain.example.com/brain/acme/event/home/sensor-alert
```

Der `sensor-triage`-Workflow liest `params.payload.sensor`, `params.payload.value`, … und entscheidet.

### 10.3 Manueller Trigger

```bash
# Health-Ping, kein Auth:
curl https://brain.example.com/brain/acme/event/p1/healthcheck
```

```yaml
# _vance/events/healthcheck.yaml
description: "Lightweight Health-Workflow"
workflow: health-ping
```
