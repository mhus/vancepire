# Quellen-Konfiguration als Dokumente (Zarniwoop, Centauri, Jaglan)

Status: **gebaut und lokal verifiziert** (2026-08-23) — Baustand und die zwei Funde aus dem
Live-Lauf in §12. Betrifft die drei Subsysteme, die fremde
Quellen anbinden: Zarniwoop (Suche),
Centauri (Feeds),
Jaglan (Mounts). Ihre Instanz-Konfiguration wandert
von Settings (`research.endpoint.<id>.*`, `centauri.endpoint.<id>.*`, `jaglan.mount.<name>.*`) in
**je ein Dokument pro Instanz**.

**Keine Migration.** Außer meinem Dev-System und der Test-Server nutzt das niemand; beide werden von Hand
umgestellt. Der Settings-Pfad wird ersatzlos entfernt, nicht überbrückt — kein Fallback, keine
Doppellesung, keine Deprecation-Phase. Das ist der Grund, warum dieser Umbau jetzt billig ist und
in sechs Monaten nicht mehr.

## 1. Warum überhaupt

Vier Gründe, in der Reihenfolge ihres Gewichts.

**Der Setting-Key trägt die Identität, und das bricht jede Oberfläche.** Die Form-Engine rendert
den *Wert* als Template, der *Key* ist literal — für `centauri.endpoint.<frei-gewählt>.protocol`
lässt sich also kein Formular bauen. Das ist keine Vermutung, das steht wörtlich im Baum:

- `feeds-mastodon.yaml`: „Three fixed slots rather than a repeating group, and that is a limitation
  of the form engine rather than a preference: the endpoint id is part of the setting KEY."
- `research.yaml`: acht fest verdrahtete Instanz-Ids, jede mit einem `computed:`-Block, der das
  `protocol`-Setting nachträgt.
- Jaglan: gar keine Form, aus demselben Grund (steht so in der Spec).

Mit Datei-pro-Instanz verschwindet das Problem, weil der **Dokumentname** die Identität trägt.
Anlegen läuft über die Document Templates, die es
seit v1 gibt.

**Struktur — und Platz für das, was heute nicht hineinpasst.** `FeedSourceFactory:177` sammelt
alles, was kein bekanntes Suffix ist, in eine flache `Map<String,String>` und reicht sie als
`extras` durch. Ein Setting ist ein String; eine Liste oder eine Map muss man hineinlügen, ein
Kommentar hat gar keinen Ort. YAML kann beides.

Das ist nicht nur bequemer, es verschiebt die Grenze des Erfassbaren. Was heute nicht
konfigurierbar ist, weil ein flacher Key-Namensraum dafür der falsche Träger wäre, wird in einer
Datei zur normalen Zeile:

| Bisher nicht ausdrückbar | Als Datei |
|---|---|
| Anzeigename einer Quelle — heute *ist* die Id der Name | `title:` / `description:`, plus `sortIndex:` für die Reihenfolge in App und Insights |
| Warum diese Quelle da ist, wer sie eingerichtet hat | YAML-Kommentar, direkt neben dem Wert |
| Erlaubte Selektoren einer `FREEFORM`-Quelle (Mastodon: welche Hashtags/Timelines) | `selectors:` als Liste |
| Per-Instanz-Grenzen: Tageslimit, Seitengröße, Cooldown-Verhalten, Timeout | eigene Felder statt sechs Suffix-Keys |
| Per-Mount include/exclude-Globs, Mime-Overrides, Größenlimit | verschachtelte Blöcke |
| Modalitäts-/Domain-Einschränkung einer Suchquelle („die nur für ACADEMIC") | `modalities: [ACADEMIC]` |

Daraus folgt eine Regel für die Zukunft, und sie ist der eigentliche Ertrag: **ein neuer
Per-Instanz-Knopf kommt in die Datei, nie in einen neuen Setting-Key.** Der Namensraum
`<subsystem>.endpoint.<id>.<feld>` hört damit auf zu wachsen. Welche der obigen Felder wirklich
kommen, entscheidet jeweils das Subsystem, wenn es sie braucht — dieser Umbau baut den Träger,
nicht die Fracht (§10).

**Hrafnagud löst sich von selbst.** `KitPolicy.defaultsFor(ODE)` sagt: Dokumente `OVERWRITE`,
Settings `KEEP`. Der Kommentar in `KitPolicyTest.java:282` hält fest, dass der erste Live-Lauf
`centauri.endpoint.<id>.baseUrl` genau deshalb übersprungen hat — „A setting is what somebody
configured for their installation." Ein per `{{ accessUrl }}` gepatchter Wert *will* aber bei jeder
Revision neu landen. Als Dokument tut er das, ohne dass an der Policy gedreht werden muss. Das ist
der Todo-Punkt „umstellen provisionierung in hrafnagud" — er wird nicht umgebaut, er entfällt.

**Diagnose.** Ein Dokument hat Kind, Versionierung, WebDAV, `kind_validate`, und
`LookupResult.source()` sagt der Insights-Ansicht, aus welchem Layer eine Quelle kommt. Ein
Setting hat einen Typ und sonst nichts.

## 2. Performance

Die Frage, die den Ausschlag gab: kostet das Laden aus Dokumenten ernsthaft mehr als aus Settings?
Antwort: **nein, unterm Strich weniger** — mit einer Bedingung (§2.3).

### 2.1 Was Settings heute kosten

Pro Cache-Miss macht `findByPrefixCascade` zwei Mongo-Queries, und zwar
`findByTenantIdAndReferenceTypeAndReferenceId` — also **alle** Settings-Rows von `_tenant` und vom
Projekt. Der Prefix-Filter läuft in Java (`SettingService.java:558`). Kein Index-Nutzen aus dem
Prefix, die Antwortgröße wächst mit der Gesamtzahl der Settings im Scope.

Teurer ist, was **gar nicht** gecacht wird und pro Abruf erneut anfällt:

| Aufruf | Stelle | Queries |
|---|---|---|
| `resolveCredential` → `getDecryptedPasswordCascade` | `FeedSourceFactory:222` | bis 2 |
| `enabled` im Gate | `CentauriGateService:55`, `ZarniwoopGateService:122` | bis 2 |
| `sendActor` | `FeedActorResolver:125` | bis 2 |

Das sind **4–6 Point-Queries pro Feed-Seite bzw. pro Suche**, nicht alle fünf Minuten. Sie fallen
weg, sobald die Instanz-Config ein geladenes Objekt ist — `enabled` und `sendActor` liest das Gate
dann aus dem Cache, und die Credential-Auflösung wird zum String-Op, wenn in der Datei ein
`{noop}`-Literal steht (§5).

### 2.2 Was Dokumente kosten

`listByPrefixCascade` ruft pro Layer `findByTenantIdAndProjectIdAndStatus`
(`DocumentService.java:2092`) — heute also **alle aktiven Doc-Zeilen des Projekts**, dann
`readAsString` nur für die Treffer. Ein Storage-Read ist eine Query gegen `storage_data`
(eigene chunked Collection, kein GridFS); ein 20-Zeilen-YAML ist ein Chunk. SnakeYAML-Parse ist
Rauschen. Dazu einmal `applyResourceLayer`, ein `classpath*:`-Scan.

Also pro Miss: 2 Layer-Queries + n Storage-Reads + 1 Classpath-Scan, bei n = Zahl der Quellen
(realistisch 2–10).

### 2.3 Die Bedingung: Prefix-Query nachrüsten

Der Volltisch-Scan pro Layer ist ein behebbares Versehen. Der Index

```
tenant_project_path_idx  { tenantId: 1, projectId: 1, path: 1 }   (unique)
```

**existiert** (`DocumentDocument.java:38`). Im `DocumentRepository` fehlt nur die Methode:

```java
List<DocumentDocument> findByTenantIdAndProjectIdAndStatusAndPathStartingWith(
        String tenantId, String projectId, DocumentStatus status, String pathPrefix);
```

Spring Data übersetzt `StartingWith` in ein `^`-verankertes Regex, das Mongo als Index-Range-Scan
fährt. Danach liefert `applyProjectLayer` ~5 Zeilen statt aller. Das gehört in diese Etappe, weil
sonst der Doc-Weg teurer aussieht als er ist — und es beschleunigt die **zwölf** bestehenden Loader
mit, die heute denselben Scan zahlen (server-tools, scheduler, hooks, events, recipes, templates,
wizards, setting-forms, magrathea-workflows, oauth-provider, manual-list, discovery-catalog).

### 2.4 Bilanz

| | Settings heute | Dokumente danach |
|---|---|---|
| Cache-Miss | 2 Queries, alle Rows des Scopes | 2 Index-Range-Queries + n kleine Storage-Reads |
| Pro Abruf (hot path) | 4–6 Point-Queries | 0 |
| Invalidierung | nur TTL (5 min) pro Pod | TTL **plus** Event (§6) |

Der Cache-Miss wird geringfügig teurer (n zusätzliche Roundtrips alle paar Minuten), der Hot Path
deutlich billiger. Kein ernsthafter Nachteil, und der einzige Ort, an dem man es überhaupt messen
könnte, ist der Miss.

## 3. Was Datei wird und was Setting bleibt

Die Trennlinie ist scharf und lautet: **eine Instanz ist eine Datei, ein Schalter des Subsystems
ist ein Setting.**

| Bleibt Setting | Warum |
|---|---|
| `research.default.<modality>` / `research.fallback.<modality>` | Routing über Instanzen hinweg, Key ist ein Enum-Wert → formularfähig, keine freie Identität |
| `centauri.factory.cache.ttlMinutes`, `research.factory.cache.ttlMinutes`, `research.quota.cache.ttlMinutes`, `research.log.retentionDays` | Subsystem-Knöpfe, eine Instanz gibt es davon nicht |
| `centauri.endpoint.<id>.actorSalt` | **server-generiert** (`FeedActorResolver:188`), siehe unten |
| `vault.*`, `ai.provider.*` | unberührt |

**Der actorSalt bleibt, und zwar zwingend.** Er wird beim ersten Gebrauch serverseitig erzeugt und
als PASSWORD nach `_tenant` zurückgeschrieben. In einer handgeschriebenen Operator-Datei wäre das
dreifach falsch: ein Server, der die Datei des Operators umschreibt; ein Kit-Hash, der bei jedem
Update driftet; und ein `documents.changed`, das den Cache invalidiert, den gerade jemand aufgebaut
hat. Der Key wandert lediglich mit dem Instanznamen mit (`centauri.actorSalt.<id>` statt
`centauri.endpoint.<id>.actorSalt`, damit der alte Prefix vollständig verschwindet).

Alles andere — `protocol`, `baseUrl`, `apiKey`, `enabled`, `sendActor`, `feedPath`,
`capsTtlSeconds`, `contactEmail`, `rootDir`, `writable` und die freien `extras` — wird Datei.

## 4. Pfade, Format, Cascade

**Pfade beschreibend, unter `_vance/config/`.**

```
_vance/config/research/<name>.yaml    Zarniwoop-Endpunkt
_vance/config/feeds/<name>.yaml       Centauri-Endpunkt
_vance/config/mounts/<name>.yaml      Jaglan-Mount
```

Beschreibend statt Codename ist die Konvention (Akteure bekommen HHGTTG-Namen, Bestände nicht —
Ursa liegt in `_vance/scheduler/`, nicht in `_vance/ursa/`). Die `config/`-Ebene war die offene
Frage; sie kommt, und der Ausschlag gibt nicht die Ordnung, sondern eine Kollision:

**`feeds` ist bereits vergeben.** `app: feeds` ist die Lese-Oberfläche, die ein Nutzer irgendwo im
Projekt anlegt; ihr `_app.yaml` hält die Feeds mit ihren Strömen und Filtern. Was hier
konfiguriert wird, ist die **Quelle**, aus der so ein Feed liest — im Centauri-Vokabular sind
Quelle, Feed und Strom drei verschiedene Dinge. Ein flaches `_vance/feeds/` hätte davon zwei gleich
benannt. `_vance/config/feeds/` löst das, weil `config/` die Aussage trägt: *Konfiguration eines
Subsystems*, nicht Inhalt, den jemand liest.

Zwei Argumente stützen es, nachdem die Kollision entschieden hat:

- `_vance/config/` gibt es schon und bedeutet genau das — `project-kits.yaml` (Katalog für den
  Project-Create-Dialog) und `kit-sources.yaml` (woher Kits kommen dürfen). Beides Operator-Sachen,
  beides nichts, womit ein Agent im Alltag arbeitet. Neu ist nur, dass jetzt Unterordner
  dazukommen: bisher lag dort eine Datei pro Subsystem, jetzt ein Ordner pro Subsystem mit einer
  Datei pro Instanz.
- Der Ordner ist bereits Kit-bewachtes Gebiet (`KitRecordStore.KIT_CONFIG_PREFIX =
  "_vance/config/kit-"`). Der Guard für `_vance/config/mounts/**` aus §7 setzt sich direkt daneben,
  statt eine dritte Familie im Baum aufzumachen.

Preis, ausgesprochen: die zwölf bestehenden Loader liegen flach unter `_vance/`. Diese drei nicht,
und das ist eine Inkonsistenz. Sie ist die kleinere — die flachen Ordner sind überwiegend Dinge,
mit denen die Engines arbeiten (`recipes`, `manuals`, `prompts`, `templates`, `wizards`, `guards`),
diese drei sieht nur der Betreiber.

`<name>` ist die Instanz-Id. Grammatik wird beim Laden geprüft (bei Jaglan ist der Name Identität:
Pfadsegment *und* Bestandteil der deterministischen Doc-Id — Umbenennen war schon vorher nicht
unterstützt).

```yaml
# _vance/config/feeds/hrafnagud.yaml
protocol: ode
baseUrl: https://hrafnagud.example
apiKey: "{{secret:vault:hrafnagud}}"
enabled: true
sendActor: true
feedPath: /ode/feed
```

**Existenz der Datei ist die Aktivierung.** Eine Quelle gibt es, weil jemand die Datei angelegt hat
— nicht, weil ein `enabled`-Flag irgendwo auf `true` steht. `enabled: false` bleibt trotzdem und
behält seine heutige Bedeutung: konfiguriert, aber vorerst aus (die Insights-Ansicht zeigt sie
weiter an). Das ist der Unterschied zwischen „nicht da" und „abgeschaltet", und beide braucht man.

**Kein gebündelter Classpath-Layer für Instanzen.** Verlockend wäre, die acht bekannten
Research-Quellen (wikipedia, openalex, arxiv, pubmed, openlib, hn-algolia, …) als
`vance-defaults/_vance/config/research/*.yaml` mitzuliefern — dann wären sie aber in **jedem** Projekt an,
was heute nicht so ist. Stattdessen: pro bekannter Quelle ein
**Document Template** — die zwei Dateien, die es
seit v1 gibt, Definition mit Formularfeldern plus Pebble-Body:

```yaml
# _vance/templates/research-arxiv.yaml
title: { de: "Suchquelle: arXiv", en: "Search source: arXiv" }
tags: [research, source]
name:   { mode: free, default: "arxiv" }
folder: "_vance/config/research"        # neu, siehe Etappe 0.3
fields:
  - name: contactEmail
    type: string
    help: { de: "arXiv bittet um eine Kontaktadresse im User-Agent", … }
```
```yaml
# _vance/templates/research-arxiv.tmpl.yaml
protocol: arxiv
baseUrl: https://export.arxiv.org/api
enabled: true
contactEmail: {{ contactEmail }}
```

Der Betreiber wählt im „Neues Dokument"-Dialog den Vorlage-Tab, filtert auf `source`, füllt ein
Feld aus — fertig ist `_vance/config/research/arxiv.yaml`. Dasselbe Ergebnis wie der heutige
Formular-Klick, nur muss die Instanz-Id dafür nicht im Code stehen. Und die Information, die heute
als `defaultValue` und `help:` in der Setting-Form liegt (dass arXiv unter
`export.arxiv.org/api` erreichbar ist, dass OpenAlex um eine Kontaktadresse bittet), bekommt einen
Ort, an dem sie beim Anlegen sichtbar ist statt in einem Formular, das acht Instanzen hart
verdrahtet.

Der Unterschied zum gebündelten Layer ist genau der: eine Vorlage liegt herum, bis jemand sie
anfasst; eine gebündelte Config-Datei *ist* eine aktive Quelle.

**Cascade** ist die des `DocumentService`: Projekt → `_tenant` → Classpath, innerster gewinnt, und
zwar **ganzheitlich pro Pfad** (kein Feld-Merge). Das deckt sich mit dem, was die Settings heute
tun, und mit allen anderen Loadern. Ein Projekt, das eine `_tenant`-Quelle umkonfigurieren will,
legt `_vance/config/feeds/<gleicher-name>.yaml` an und schreibt die Datei vollständig; abschalten geht mit
einer Zwei-Zeilen-Datei (`protocol: …` + `enabled: false`).

> Nicht verwechseln mit der Jaglan-Eigenheit, die in `JaglanSettings` dokumentiert ist: die
> **Konfiguration** cascadet (`_tenant`-Mount gilt in allen Projekten), die **`_ext`-Dokumente**
> cascaden nicht. Daran ändert sich nichts — die Config-Dokumente liegen unter `_vance/config/mounts/`,
> nicht unter `_ext/`.

## 5. Secrets: `{noop}` als allgemeine Notation

**Was in der Datei steht, entscheidet der Einsteller.** Ein Klartext-Passwort ist eine legitime
Wahl, kein Fehler, den das System verhindert. Was das System liefert, ist eine Notation, in der die
Wahl **sichtbar** ist:

```yaml
apiKey: "{{secret:vault:hrafnagud}}"   # Referenz — Wert lebt im Secret-Kanal
apiKey: "{noop}sk-abc123"              # Literal, ausdrücklich als solches erklärt
```

Die Konsequenz eines Literals wird hier einmal genannt und dann nicht mehr diskutiert: es liegt im
Klartext in `storage_data`, ist per `doc_read` für jeden mit Projekt-READ lesbar, erscheint in
WebDAV und in einem Kit-Export. Wer `{noop}` schreibt, hat das entschieden.

### 5.1 `{noop}` ist eine Regel für die ganze Notation, nicht für diese drei Subsysteme

Überall, wo heute `{{secret:…}}` akzeptiert wird, wird auch `{noop}` akzeptiert. Die
Schreibweise ist die von Spring Securitys `DelegatingPasswordEncoder` und dürfte deshalb keinen
überraschen.

Umsetzung: eine statische Hilfe im Interface (`vance-toolpack`, reines Java) und eine Zeile in
jeder Implementierung.

```java
public interface SecretResolver {
    /** Prefix that marks the rest of the value as a verbatim literal. */
    String LITERAL_PREFIX = "{noop}";

    static boolean isLiteral(@Nullable String input) { … }
    static String literalValue(String input) { … }   // strips the prefix
}
```

Zwei Implementierungen ziehen nach, jeweils als erste Zeile vor jeder Substitution:
`SettingsSecretResolver` (brain) und `EnvSecretResolver` (foot).

Ein dritter Ort braucht eine eigene Zeile, und zwar aus einem Grund, der leicht zu übersehen ist:
`ComposeSecretResolver` ist **keine** Implementierung, sondern ein Aufrufer — er nimmt eine *bare*
Referenz aus der `secrets:`-Map (`vault:jira-token`) und wickelt sie vor dem Delegieren in
`{{secret:…}}` ein. Ein `{noop}foo` würde dort zu `{{secret:{noop}foo}}` und damit zu Unsinn. Also:
Literal-Prüfung **vor** dem Einwickeln, dann direkt injizieren.

Zwei Feinheiten:

- **Funktional nötig ist `{noop}` nur für Werte, die selbst `{{` enthalten** — ein schlichtes
  `sk-abc123` geht heute schon unverändert durch. Es ist also primär eine *Erklärung*, und genau
  deshalb ist es wertvoll: „Klartext, mit Absicht" ist beim Lesen einer Config-Datei die
  Information, die fehlt. Verpflichtend wird es nicht; wer den Präfix weglässt, bekommt dasselbe
  Ergebnis.
- Ein Literal, das wirklich mit `{noop}` beginnen soll, schreibt `{noop}{noop}…`. Mehr Auflösung
  braucht das nicht.
- Namenskollision beim Aufräumen mitnehmen: die Konstante `SecretResolver.NOOP` (der leere
  Resolver) und das Präfix `{noop}` (Literal-Marker) bedeuten Gegenteiliges. Die Konstante heißt
  künftig `PASSTHROUGH`.

### 5.2 Auflösepunkt

Wie heute: **nicht** die ganze Datei wird durch den Resolver geschickt, sondern das
Credential-Feld, und zwar **pro Aufruf** über einen Supplier — damit ein rotierter Vault-Wert ohne
Cache-Evict greift. Der Weg bleibt `resolveForConnector` (eine Quelle ist ein Konnektor, kein
dynamisches Element, darf also PASSWORD und Vault lesen), und `SecretReferenceKeyPolicy` gilt
unverändert: `ai.provider.*` und `vault.*` bleiben als Referenzziel gesperrt.

## 6. Cache und Invalidierung — mit der Einschränkung, die wirklich gilt

Aufbau je Subsystem wie gehabt: Caffeine, Key `(tenantId, projectId)`, TTL 5 min,
`removalListener` → `dispose()`, Evict bei `ProjectEnginesStopRequested`, expliziter `evict` hinter
`?refresh=true`. Daran ändert sich nichts.

Dazu kommt ein Listener auf `RoutedDocumentChangedEvent` mit Pfad-Prefix-Filter, nach dem Muster
`ServerToolDocumentListener`. **Aber er ist ein Beschleuniger, keine Zusicherung:**

| Schreibort | Reichweite |
|---|---|
| `_tenant`-Projekt | Broadcast an alle lebenden Pods (`DocumentChangeRouter.broadcast`) |
| normales Projekt | nur der schreibende Pod **und** der Lease-Halter (Home-Pod) |
| `_user_*`-Projekt | nur der schreibende Pod |

Ein dritter Pod, der für dasselbe Projekt lazy einen Scope aufgebaut hat — was passieren kann, der
Router-Kommentar hält genau das fest —, hört nichts und behält bis zu fünf Minuten eine alte
Config. **Der TTL bleibt deshalb die tragende Invalidierung**, das Event verkürzt sie im
Normalfall. Für diese drei Subsysteme ist der Normalfall zudem der gute: sie werden fast immer im
`_tenant` konfiguriert (die heutigen Formulare stehen alle auf `defaultScope: tenant`), und das ist
genau der Broadcast-Fall.

Der `?refresh=true`-Knopf bleibt aus demselben Grund erhalten, aus dem er eingeführt wurde: ein
TTL ist von einer Fehlkonfiguration nicht unterscheidbar.

## 7. Wer diese Konfiguration schreibt

Vier Wege legen heute Quellen an, und alle vier schreiben Settings. Drei davon müssen mit, einer
bleibt unberührt.

### 7.1 Kits und Ode/Hrafnagud — und die Deny-Liste, die mitwandern muss

**Die Ode-Seite wird einfacher.** Ein Kit legt Dokumente unter `documents/` ab
(`KitInstaller.DOCUMENTS_DIR`), gerendert mit `{{ accessUrl }}` & Co. Hrafnagud liefert also:

```
documents/_vance/config/feeds/hrafnagud.yaml
documents/_vance/config/research/hrafnagud.yaml
```

mit `baseUrl: {{ accessUrl }}`. Default-Policy für ODE-Quellen ist bei Dokumenten `OVERWRITE` —
die dynamische URL landet bei jeder Revision, ohne Sonderregel.

**Und genau deshalb braucht es einen Guard.** Heute verbietet `ShippedDenyKeysTest` einem Kit,
`jaglan.mount.*` zu schreiben, mit der Begründung „point a document namespace at the pod's file
system". Als Dokument fiele derselbe Inhalt ausgerechnet in die OVERWRITE-Klasse, geliefert von
einem Host, den niemand beaufsichtigt. Also:

- `_vance/config/mounts/**` kommt in `KitRecordStore.isReservedPath` (dort, wo schon `_vance/kits/**` und
  `_vance/config/kit-*` stehen). Ein Kit, das es versucht, bricht mit benannter Meldung ab — laut,
  nicht still geklammert, wie beim `$meta.privileged`-Guard nebenan.
- `_vance/config/feeds/**` und `_vance/config/research/**` bleiben **erlaubt**: eine Suchquelle oder ein Feed ist
  genau das, was ein Kit mitbringen soll. Ein Mount ist etwas anderes — er zeigt auf das
  Dateisystem des Pods.
- Die Setting-Deny-Einträge `jaglan.mount.*` in `agentWriteDenyKeys` / kit-Deny fallen weg, weil es
  die Keys nicht mehr gibt. Schreibseitig greift für Agenten stattdessen die Reserved-Prefix-Regel
  (`_vance/**` → ADMIN). **Leseseitig greift sie nicht** — das ist der Grund, warum ein Literal in
  der Datei eine Entscheidung des Einstellers ist und keine Voreinstellung sein darf.

### 7.2 anus-Setup-Wizard

`SetupWizard.writeResearchSettings` schreibt heute den kompletten Research-Block als Settings:
sechs Endpunkte à drei bis vier Keys plus die Routing-Defaults. Der Wizard schreibt künftig
**Dokumente** für die Endpunkte und behält die Settings **nur** für das Routing
(`research.default.web`, `research.fallback.academic`, …) — das ist genau die Trennlinie aus §3,
und der Wizard ist der Ort, an dem sie sich am deutlichsten zeigt.

`DocumentService` ist im anus-Kontext verfügbar (`scanBasePackages` umfasst
`de.mhus.vance.shared`), nur injiziert hat der Wizard es bisher nicht.

Eine Kopplung fällt dabei weg, und das ist eine Verbesserung, kein Nebeneffekt: heute hängt der
ganze Block am Serper-Key („Keyless providers come along for the ride"), also bekommt eine
Installation ohne Serper-Konto **keine einzige** Suchquelle — auch nicht Wikipedia, arXiv oder
OpenLibrary, die keine brauchen. Als Dateien werden die keylosen Quellen unbedingt geschrieben und
Serper nur, wenn ein Key kam.

### 7.3 `init-settings.yaml`

Der Bootstrap-Loader liest eine Datei mit `tenant → key → {type, value}` und schreibt Settings ins
`_tenant`-Projekt. Für Quellen-Konfiguration ist dieser Kanal danach **nicht mehr zuständig** — er
bleibt, was er ist: das Mittel, LLM-Provider und API-Keys nach einem DB-Wipe zurückzubekommen.
Wer eine Quelle vorkonfiguriert haben will, nimmt ein Kit oder den Wizard.

Ausdrücklich **kein** Ziel: einen zweiten Kanal in `InitSettingsLoader` einbauen, der Dokumente
schreibt. Eine Bootstrap-Datei, die Settings *und* Dokumente kann, ist ein halbes Kit.

Die vorhandenen `init-settings*.yaml` unter `confidential/` enthalten **kein**
`research.endpoint.*` — sie tragen `web.serper.apiKey`, und das ist ein anderer Schlüssel (§7.4).

### 7.4 `BootstrapBrainService` — und der Serper-Sonderfall

Kurze Antwort auf die Frage: **`BootstrapBrainService` schreibt heute gar keine Quellen-Settings.**
Es seedet Dokumente (Agrajag-Fehlermuster, Mock-OAuth-Provider, Demo-Inhalte) nach dem Muster
„wenn nicht vorhanden, anlegen" — für diesen Umbau ist dort nichts zu tun. Ein frischer Mandant
bekommt weiterhin keine Suchquelle, bis jemand eine anlegt; das ist konsistent mit „Datei da =
Quelle da" und mit dem Verzicht auf gebündelte Instanz-Defaults (§4).

Der Serper-Schlüssel, der einen aber verwirren kann, sind **zwei verschiedene Dinge:**

| Key | Wer liest ihn | Danach |
|---|---|---|
| `web.serper.apiKey` | die eigenständigen Tools `web_search` / `image_search` / `video_search` | **bleibt Setting** — fixer Key, eine Instanz, formularfähig; hat mit Zarniwoop nichts zu tun |
| `research.endpoint.serper-main.apiKey` | `SerperInstance` als Zarniwoop-Quelle | wird `_vance/config/research/serper-main.yaml`, Feld `apiKey` |

Dazwischen sitzt eine Altlast, die bei der Gelegenheit **gelöscht** wird:
`SerperInstance.LEGACY_API_KEY_SETTING` fällt auf `web.serper.apiKey` zurück, wenn das
Instanz-Credential leer ist, samt Deprecation-WARN und dem Kommentar „Migrate … before the next
release removes the legacy path". Diese Umstellung *ist* der Schnitt — der Fallback und die
`legacyFallbackLogged`-Latch gehen mit raus. Wer beides nutzt, trägt den Key künftig zweimal ein,
einmal pro Verbraucher; das ist ehrlicher als eine stille Querverbindung zwischen einem Tool und
einem Suchprovider.

## 8. Umsetzung

Vier Etappen, jede für sich baubar und committbar. Reihenfolge ist bindend: 0 vor 1, sonst misst man
den falschen Ausgangszustand.

**Etappe 0 — Vorarbeiten (jede für sich nützlich, auch ohne den Rest).**
1. `DocumentRepository.findByTenantIdAndProjectIdAndStatusAndPathStartingWith` + Nutzung in
   `DocumentService.applyProjectLayer`. Kein Verhaltensunterschied, nur der Index. Test: derselbe
   Output wie vorher bei gemischten Pfaden, inkl. der Ein-Ebenen-Regel.
2. `{noop}` in `SecretResolver` + den zwei Implementierungen + `ComposeSecretResolver`,
   `NOOP` → `PASSTHROUGH`. Eigener Commit, betrifft den ganzen Baum.
3. Optionales `folder:` in der Template-Definition. Heute nimmt `TemplateService` den Zielordner
   vom Aufrufer (`joinPath(folder, filename)`) — eine Quellen-Vorlage könnte also nur greifen, wenn
   der Betreiber vorher in `_vance/config/research/` navigiert. Das Feld pinnt den Ordner, wenn die
   Vorlage einen kennt, und ändert für die drei bestehenden Vorlagen nichts (kein `folder:` =
   Verhalten wie bisher). Ohne diesen Punkt bleibt der Vorlage-Weg eine Stolperkante.

**Etappe 1 — Centauri** (der Referenzfall, weil er alle Eigenheiten hat: Credential, `enabled`,
`sendActor`, actorSalt, `extras`, Gate).
- `FeedConfig`-Record + `FeedConfigLoader` (`vance-brain/centauri/`, Muster `ServerToolLoader`).
- `FeedSourceFactory.build` nimmt `List<FeedConfig>` statt `Map<String,String>`;
  `groupByEndpointId` und `isCommonField` entfallen.
- `CentauriGateService` und `FeedActorResolver` lesen `enabled`/`sendActor` aus der Config statt
  aus Settings; actorSalt bleibt Setting unter neuem Key.
- `FeedConfigDocumentListener` auf `_vance/config/feeds/`.
- `CentauriSettings` schrumpft auf die Subsystem-Knöpfe + actorSalt + Cooldown-Subject.
- Setting-Forms `feeds.yaml` und `feeds-mastodon.yaml` **löschen**, dafür Templates:
  `_vance/templates/feed-ode.yaml`, `feed-mastodon.yaml`, `feed-wikipedia.yaml`, `feed-usgs.yaml`.

**Etappe 2 — Zarniwoop.** Identisch, plus:
- `research.default.*`/`research.fallback.*` bleiben Settings; die `research.yaml`-Form schrumpft
  auf genau diese Routing-Felder (die kann sie, der Key ist fix).
- `SerperInstance.LEGACY_API_KEY_SETTING` + Latch **löschen** (§7.4).
- Acht Templates für die bekannten Quellen.

**Etappe 3 — Jaglan.** Identisch, plus der `isReservedPath`-Guard aus §7.1 und die
`ShippedDenyKeysTest`-Anpassung. Hier gibt es keine Form zu löschen, es gab nie eine — das ist der
Fall, der den Umbau am deutlichsten rechtfertigt.

**Etappe 4 — Schreibende Seiten.**
- `SetupWizard.writeResearchSettings` → Dokumente für die Endpunkte, Settings nur fürs Routing;
  keylose Quellen von der Serper-Key-Abfrage entkoppeln (§7.2). `DocumentService` injizieren.
- Ode/Hrafnagud: Kit-Inhalt auf `documents/_vance/config/{feeds,research}/hrafnagud.yaml`
  umstellen.
- Dev-System und der Test-Server von Hand nachziehen (Settings löschen, Dateien anlegen).

## 9. Tests

- Loader: Parse, fehlendes `protocol` → Skip mit WARN, unbekanntes Protokoll → Skip, kaputtes YAML
  → Skip statt Bootstrap-Kippen. Ein defekter Eintrag darf die anderen nicht mitnehmen — die Regel
  gilt unverändert, nur die Fehlerquelle ist jetzt ein Parser statt eines fehlenden Keys.
- Cascade: Projekt schlägt `_tenant`, ganzheitlich (kein Feld-Merge — explizit testen, weil die
  Setting-Welt per-Key gemergt hat und die Erwartung übertragen wird).
- Credential: `{noop}` literal, `{{secret:…}}` aufgelöst, unaufgelöst → leer + WARN,
  `ai.provider.*` als Referenzziel → abgelehnt.
- Guard: Kit mit `_vance/config/mounts/x.yaml` → `KitException`; Kit mit `_vance/config/feeds/x.yaml` → geht
  durch.
- Die bestehenden `*FactoryTest`-Klassen behalten ihre Fälle, die Fixtures werden von
  `Map.of("centauri.endpoint.…", …)` auf YAML-Strings umgeschrieben.
- Ein IT in `qa/ai-test/` ist **nicht** vorgesehen; die Lane wird nur auf Ansage erweitert.

## 10. Was nicht dazugehört

- **Feld-Merge über Cascade-Layer.** `ModelCatalog` macht das (deep, per Feld), und es ist dort
  richtig, weil ein Modell-Eintrag aus mehreren Herkünften zusammenwächst. Eine Quelle hat eine
  Herkunft. Ganzheitlicher Ersatz, wie bei den zwölf anderen Loadern.
- **Ein Formular pro Quelle.** Das braucht eine Form-Engine, die Formulare *für Dokumente* rendert
  — dieselbe offene Baustelle wie der fehlende `AppValidator` pro `app:`-Wert. Bis dahin:
  Vorlage + YAML-Editor im Cortex.
- **Kind + Validator** für die drei Dokumenttypen. Naheliegend und billig nachrüstbar
  (`kind: feed-source` etc. mit echtem `validate`), aber nicht Voraussetzung — der Loader lehnt
  Unsinn ohnehin ab. Als Folge-Etappe vormerken, nicht mit hineinziehen.
- **Cluster-weite Sofort-Invalidierung.** Siehe §6: das Event-System reicht nicht dorthin, und
  daran wird für diesen Umbau nichts geändert.
- **Migration.** Bewusst nicht. Zwei Systeme, beide von Hand.

## 11. Entschieden (2026-08-23)

Keine offenen Punkte mehr.

- **Ordner-Namen** `_vance/config/{research,feeds,mounts}/` — Begründung in §4 (die Kollision mit
  `app: feeds` gibt den Ausschlag, nicht die Ordnung).
- **`sendActor` und `actorSalt` bleiben getrennt.** Ein leeres Salt als „kein Pseudonym senden" zu
  lesen wäre zwei Fragen in einem Feld: „soll ein Pseudonym mitgehen" und „mit welchem Salt". Die
  zweite hat außerdem einen anderen Schreiber (der Server) als die erste (der Betreiber).
- **Templates gebündelt**, in den Resources des Moduls, das das Protokoll mitbringt:
  Mastodon-Vorlage in `vance-addon-brain-mastodon`, ode/usgs/wikipedia im Centauri-Addon,
  Research-Vorlagen bei Zarniwoop. Eine Vorlage ohne ihr Protokoll ist nutzlos, also gehört sie in
  dasselbe Artefakt. Der Gegenvorschlag (Auslieferung über das `vance-kits`-Repo) hätte die
  Vorlagen von dem Modul getrennt, dessen Fähigkeiten sie beschreiben.


## 12. Baustand (2026-08-23)

Gebaut wie geplant, mit zwei Abweichungen, die erst im Lauf sichtbar wurden.

**Gemeinsamer Loader statt drei Kopien.** Die drei Subsysteme beschreiben dieselbe Sache — eine
benannte Instanz eines Protokolls mit Base-URL, optionalem Credential und An/Aus —, also gibt es
einen `SourceConfig`-Record und einen `SourceConfigLoader` (`de.mhus.vance.brain.sourceconfig`).
Die Factories implementieren `SourceConfigCache` (`configPathPrefix`/`evict`/`evictTenant`), und
**ein** `SourceConfigDocumentListener` sammelt sie per `List<SourceConfigCache>` ein — eine vierte
Quellenart braucht keine Zeile am Listener.

**Abweichung 1: `{noop}` gehört ins Interface, nicht in die Implementierungen.** Der erste Schnitt
prüfte das Literal in `SettingsSecretResolver` und `EnvSecretResolver`. Ein Test gegen
`SecretResolver.PASSTHROUGH` fiel prompt durch — der Fallback-Resolver, den `McpConnection`,
`RestHttpInvoker` und `McpHttpTransport` einsetzen, wenn keiner injiziert ist, hätte das Präfix in
einen `Authorization`-Header durchgereicht. Jetzt implementiert eine Implementierung nur noch
`substitute`/`substituteForConnector`; das Literal fängt die Default-Methode `resolve` ab, und
vergessen kann es niemand mehr.

**Abweichung 2: der Kit-Guard ist enger als geplant.** Geplant war „`_vance/config/mounts/**` ist
für Kits gesperrt". Beim Bauen fiel auf, dass das den legitimen Fall mit erschlägt: das
Hrafnagud-Archiv liefert seinen eigenen Mount als `protocol: ode` — ein Konnektor wie ein
Feed-Source, der kein Dateisystem berührt —, und `vance.jaglan.local.allowed-roots` ist per Default
leer und schaltet `local` ohnehin ab. Gesperrt ist deshalb genau **`protocol: local` in einem
Kit-Mount** (`KitInstaller.requireNotLocalMount`, unparsebares Mount-Dokument ebenfalls abgelehnt).
Die zwei Guards beantworten verschiedene Fragen: die Property sagt, welche Bäume überhaupt
gemountet werden dürfen, der Guard sagt, wer das entscheiden darf.

### Der Fund aus dem Live-Lauf: die Kaskade cachet nicht mit

Ein `_tenant`-Dokument gehört zu dem, was **jedes** Projekt des Mandanten zusammenbaut — der Cache
ist aber pro Projekt gekeyt. Der Listener warf zuerst nur den `_tenant`-Eintrag weg, und eine
tenant-weit abgeschaltete Quelle blieb genau in den Projekten fünf Minuten lang live, die sie
benutzten. Behoben durch `evictTenant(tenantId)` auf allen drei Factories; der Listener wählt
danach, in welchem Projekt das Dokument liegt.

Der Fehler war am Schreibtisch nicht zu sehen — im Test steht `_tenant` in `given(...)`, und die
Kaskade selbst ist Sache des `DocumentService`.

### Was lokal verifiziert ist

Brain gegen eine Wegwerf-DB, echte Quellen als Dokumente über REST angelegt:

| | |
|---|---|
| Boot | grün, keine Wiring-Brüche |
| Zarniwoop | Quellen aus Dokumenten, inkl. `ode` gegen ein laufendes Hrafnagud (`availability=READY`, Capabilities gelesen) |
| Centauri | `feed_sources` liefert usgs/wikipedia/ode aus Dokumenten |
| Jaglan | `_ext/lib` erscheint im Ordnerbaum, ode-Mount instanziiert |
| `enabled: false` | Quelle bleibt **gelistet**, `availability=DISABLED` — wie gewollt |
| `{noop}`-Literal | Serper geht auf READY und dann in COOLDOWN mit HTTP 403 — womit bewiesen ist, dass der Schlüssel auf der Leitung ankam |
| kaputtes YAML | übersprungen mit benannter WARN-Zeile, die anderen Quellen stehen |
| Event-Invalidierung | Änderung in `_tenant` wirkt sofort in einem *anderen* Projekt, ohne Refresh |

Nicht verifiziert: eine echte Suche durch die ode-Quelle — der `SsrfGuard` lehnt `localhost` ab
(„Refusing to fetch a non-public address"), was mit dieser Umstellung nichts zu tun hat.

### Lokale Datenbank

Migriert (13 Dokumente, 34 Settings entfernt). Zwei PASSWORD-Settings sind **geblieben** und nur
aus dem toten Namensraum umbenannt: `centauri.actorSalt.hrafnagud` (server-generiert) und
`research.serper-main.apiKey`, auf das das Serper-Dokument jetzt per `{{secret:…}}` zeigt. der Test-Server
macht der Betreiber selbst.
