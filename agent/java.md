# Regeln — Java-Konventionen (alle Module)

> Gilt für **jeden** Java-Code im Baum: `vancepire-api`, `vancepire-shared`,
> `vancepire-brain`, `vancepire-foot`, `vancepire-toolpack`, alle Addons.
> Server-Architektur (Services, Datenhoheit, Mongo) steht in
> `agent/brain.md`.
>
> Geteilte Regeldatei: von `CLAUDE.md` und `AGENT.md` referenziert.

## Null-Safety mit JSpecify

Wir verwenden [JSpecify](https://jspecify.dev/) für explizite Null-Sicherheit. Die Annotationen sind in allen Modulen (`vancepire-api`, `vancepire-shared`, `vancepire-brain`, `vancepire-foot`) verfügbar — JSpecify ist im Parent-POM unter `<dependencies>` definiert und wird automatisch vererbt.

### Konvention: NullMarked per Default

Jedes Package bekommt ein `package-info.java` mit `@NullMarked`:

```java
@org.jspecify.annotations.NullMarked
package de.mhus.vance.api.think;
```

Damit sind **alle** Referenztypen in diesem Package **non-null by default**. Felder, Parameter, Rückgabewerte und Typargumente müssen explizit `@Nullable` markiert werden, wenn sie `null` sein dürfen.

### Verwendung

```java
import org.jspecify.annotations.Nullable;

public class ThinkProcessService {

    // Parameter non-null (Default), Rückgabe kann null sein
    public @Nullable ThinkProcessDto findByName(String name) { ... }

    // Optional-freundlich für Collections: non-null Liste, non-null Elemente (Default)
    public List<ThinkProcessDto> listAll() { ... }

    // Explizit nullable Feld
    private @Nullable Instant lastSeen;
}
```

### Regeln

- **Neues Package anlegen → immer `package-info.java` mit `@NullMarked`.** Kein Code ohne Null-Marking.
- **Keine `@Nonnull`-Annotations:** Die Non-Null-Voraussetzung ist durch `@NullMarked` gesetzt. Nur `@Nullable` wird explizit annotiert.
- **Keine `javax.annotation.*` oder `org.checkerframework.*`:** Ausschließlich `org.jspecify.annotations.*` — ein System, keine Mischformen.
- **Lombok-Kompatibilität:** Lomboks `@NonNull` (für Konstruktor-/Setter-Validierung mit NPE-Throw) ist **etwas anderes** als JSpecify-Annotations. Lomboks `@NonNull` darf genutzt werden, wenn Runtime-Validation gewünscht ist; JSpecify bleibt für statische Analyse.
- **DTOs in `vancepire-api`:** Felder die in JSON fehlen können (`nullable`, `optional`) sind `@Nullable`. Pflichtfelder (validiert via `@NotNull`) bleiben unmarkiert (non-null).
- **IDE / Build-Tool:** IntelliJ erkennt JSpecify ab 2023.2 nativ. Für CI-Checks später optional ErrorProne oder NullAway einbinden.

### Was das KEINE Pflicht macht

Wir erzwingen JSpecify nicht über einen Compiler-Plugin, der den Build bricht. Die Annotationen dienen primär als (a) Dokumentation, (b) IDE-Warnings, (c) Kontrakt für generierten TypeScript-Code später (TS-Generator kann `@Nullable` → `| null` übersetzen). Ein Verstoß führt zu einer IDE-Warnung, nicht zu einem Build-Fail.

### Property-Namen: kebab-case, ausnahmslos

Jeder Property-Name, der **im Java-Code geschrieben** steht, ist kleingeschrieben mit Bindestrichen — in `${…}`-Platzhaltern (`@Value`, `@Scheduled`) und in `@ConditionalOnProperty(name = …)`.

**Das ist Korrektheit, nicht Stil.** Ein Platzhalter wird von `Environment.resolvePlaceholders` aufgelöst, **nicht** vom Binder. Boots Relaxed-Lookup geht durch `ConfigurationPropertyName.of`, und ein Name mit Großbuchstaben ist dort kein gültiger Property-Name — die relaxed Quelle lehnt ab, und die Auflösung fällt auf literales Matching zurück. Gemessen:

| Geschriebener Name | camelCase-YAML | kebab-YAML | `VANCE_X_FOOBAR` | `VANCE_X_FOO_BAR` |
|---|---|---|---|---|
| `${vance.x.fooBar}` | ✓ | ✗ | ✓ | **✗** |
| `${vance.x.foo-bar}` | ✓ | ✓ | ✓ | ✓ |

Die kebab-Form ist damit eine echte **Obermenge** — es gibt keinen Fall, in dem camelCase mehr sieht. Der Fehler, den das verhindert, ist der stille: eine gesetzte Property ohne Fehler und ohne Wirkung. Er hat einen Debugging-Lauf gekostet (`planning/project-placement-labels.md` §4f/§4g) und in einem Fall ein Feature unabschaltbar gemacht (`@ConditionalOnProperty` mit `matchIfMissing = true`).

- **Gebundene `@ConfigurationProperties`-Felder sind nicht betroffen** — dort gilt Relaxed Binding, und die Env-Auflösung läuft am **Feldnamen** entlang, nicht am YAML-Key. Nur der *geschriebene* Name ist der Anfragename, und den gibt es nur bei Platzhaltern und Conditionals.
- **YAML-Werte bleiben unangetastet.** Ein `foo: ${VANCE_SOMETHING:default}` ist eine explizite Env-Bindung; die Schreibweise dort ist Vertrag mit dem Deployment (k8s-ConfigMaps, `mhus-infrastructure`), kein Stilthema.
- **Durchgesetzt** von `ConfigPlaceholderNamingTest` (`vancepire-shared`), der die Quelldateien **aller** Module liest — ein Classpath-Scan sieht die Addons nicht.

## Source-Formatierung (Spotless)

Java-Formatierung läuft über **Spotless** — bewusst *nicht* zusätzlich
Checkstyle: ein Formatter, der selbst schreibt (`apply`), statt ein Linter,
 der nur meldet. Semantische Regeln (Property-Namen, Null-Marking) bleiben
dort, wo sie heute sind: als benannte Source-Tests.

- **Formatter:** `palantir-java-format` — 4-Space-Indent, 120 Spalten,
  lambda-freundlich. Javadoc wird **nicht** reflowed (`formatJavadoc` off):
  handumbrochene Kommentarprosa bleibt wie geschrieben.
- **Zusätzlich:** alphabetische Import-Ordnung (`importOrder`) und
  `removeUnusedImports` (javadoc-bewusst: Imports, die nur in `{@link}`
  referenziert sind, bleiben stehen).
- **Erzwungen** in der `validate`-Phase: der Build failt auf
  unformatierte Dateien. Formatieren: `mvn spotless:apply`.
- **Ratchet:** geprüft werden nur Dateien, die seit `origin/main` geändert
  wurden.

### Fix und volle Prüfung

```bash
# Fix (nur seit origin/main geänderte Dateien — der Normalfall).
# mvn install macht das vorab automatisch; das Goal hier ist für Direk-mvn
# und Einzelfälle ohne wb:
mvn com.diffplug.spotless:spotless-maven-plugin:apply -pl <modul>

# Volle Prüfung / bewusster Reformat-Durchlauf über den ganzen Baum:
mvn com.diffplug.spotless:spotless-maven-plugin:check -Dspotless.ratchetFrom=NONE
mvn com.diffplug.spotless:spotless-maven-plugin:apply -Dspotless.ratchetFrom=NONE
```

Direkt-Goals brauchen den vollständigen Koordinaten-Präfix (der Prefix
`spotless` ist ohne Plugin-Group-Eintrag in `settings.xml` nicht auflösbar);
reiner Check geht auch als Lifecycle-Form: `mvn validate`.

### Konfigurationsorte

Zwei POMs tragen dieselbe Konfiguration: `pom.xml` (Reactor, `qa/` erbt) und `plugins/pom.xml` (eigener
Aggregator ohne Parent). Ein Formatter-Upgrade bumpt beide.

IDE-Integration (IntelliJ/Eclipse-Plugin `palantir-java-format`) ist optional;
verbindlich ist der Build, nicht die IDE.

## Statische Analyse (PMD)

PMD ergänzt Spotless um **Bug-Muster** (nicht Stil): undichte Ressourcen,
`catch (Throwable)`, `System.exit` im Server, equals ohne hashCode, Operationen
auf Immutables deren Ergebnis verworfen wird, verloren gegangene Cause-Chains,
verschlucktes Passwort-Material in Crypto-Code, toter Code. Gemessen über den
Baum am 2026-09-08: 7092 Fundstellen (Runde 1) + 3885 (Runde 2), davon ~98 %
Stil-/Perf-Rauschen — beide Messungen: planning/source-quality-spotless-pmd.md.

### Regelauswahl

Die Kuratierung steht in `pmd-ruleset.xml` am Reactor-Root
(``): fünf
Kategorien — `bestpractices`, `errorprone`, `multithreading`, `performance`,
`security` — **minus** je eine dokumentierte Ausschlussliste; jeder `<exclude>`
trägt die gemessene Zahl, die ihn motiviert hat. Ausschluss aufheben heißt:
erst aufräumen, dann streichen. Checkstyle-artige Regeln (Naming, Design,
Documentation) sind bewusst gar nicht erst dabei.

### Baseline statt Ratchet

PMD kennt keinen Ratchet; das Äquivalent ist `pmd-baseline.properties`
(neben der Ruleset-Datei): `fully.qualified.Class=Rule1,Rule2` — bekannte
Alt-Funde, vom `pmd:check` toleriert. Konsequenzen:

- **Neue Verletzung → Build-Fail** an der `validate`-Phase (wie Spotless).
- Granularität ist (Klasse, Regel): **alle** Verstösse einer Regel in einer
  baselineten Klasse sind ausgenommen — eine *zweite* CloseResource in einer
  bereits baselineten Klasse fällt nicht auf. Bekannt, akzeptiert.
- Die Baseline **schrumpft bewusst**: Wer Alt-Funde fixt, löscht die Zeile(n)
  im selben Commit. Regeneriert wird sie nie — das wäre ein Rückschritt.

### Betrieb

- `pmd:check` ist an **`process-classes`** gebunden (nach `compile`, vor den
  Tests) — jedes `mvn install` und der CI-Build laufen damit. Bewusst
  **nicht** `validate` wie bei Spotless: PMDs Typauflösung braucht
  `target/classes`; ohne sie (vor compile, also im clean Build) fällt es auf
  Namens-Heuristiken zurück und meldet False Positives, die zwischen clean-
  und Inkremental-Build unterschiedlich sind (gemessen: ein Record namens
  `Connection` wurde ohne Typauflösung als Ressource gezählt). 
  `-Dpmd.skip=true` umgeht im Einzelfall.
- **qa/ überspringt PMD komplett** (`pmd.skip` in `qa/pom.xml`): dort liegen
  nur Test-Sources und Sandbox-Module.
- Report im Zweifel: `mvn pmd:pmd` schreibt `target/pmd.xml` pro Modul
  (Achtung: direktes `pmd:pmd` ohne vorheriges `compile` analysiert ohne
  Typauflösung — Ergebnisse können vom Lifecycle-Lauf abweichen).
- PMD-Version: im Parent-POM auf **7.19.0** gepinnt (Überschreibung der
  Plugin-Defaults im `maven-pmd-plugin`-Block). Grund: javac 25 emittiert bei
  annotierten Record-Konstruktor-Parametern (`Supplier<@Nullable String>`)
  fehlerhafte `FIELD`-Typ-Annotationen (JDK-8372382) — PMD 7.17 crashte darauf
  im Signatur-Parser und übersprang die betroffenen Klassen still; ab 7.19.0
  wird das toleriert. Nicht ignorierbar: die Crash-Meldungen waren `ERROR`
  trotz grünem Build und die Klassen wurden nicht analysiert.
  Mit 7.19 mitgebracht und behandelt: `AvoidCatchingGenericException` zog von
  `design.xml` (nie referenziert) nach `errorprone.xml` um und flagged nun auch
  `catch (RuntimeException)` — im Ruleset ausgeschlossen mit Messzahl und
  Re-Adoption-Pfad; nested Klassen melden jetzt `Outer.Inner`, wodurch 21
  Baseline-Keys auf die neue Form migriert wurden; 8 echte neue Funde
  (ungenutzte Pattern-Bindings, Enum-`equals`) sind im Code gefixt.

## Caching — zwei Bausteine, kein General-Purpose-Setting-Cache

Hot-Path-Lookups, die einmal pro LLM-Call-Versuch (oder enger) laufen, brauchen
einen RAM-Cache vor der Mongo-Cascade. In `de.mhus.vance.shared.cache` liegen
zwei schmale Bausteine für genau diesen Fall — wer einen dritten Kill-Switch
einbaut (Rate-Limit, Provider-Block, …), greift zu **einem** von beiden, nicht
zu einer eigenen Cache-Variante.

| Baustein | Verhalten | Wann |
|---|---|---|
| `TtlTenantCache<K, V>` | `getOrLoad(key)` + TTL, Overflow-Clear bei `MAX_ENTRIES=10_000`. Erster-Load-Fehler wirft; der Aufrufer entscheidet (Fallback, kein Cache). | Wert ändert sich selten genug, dass eine Minute Stale-Read akzeptabel ist, oder häufig genug, dass der zweite Read den ersten einsammelt. **Beispiele:** `RetentionSettingCache` (1 min), `LlmBudgetService.cache` (30 s). |
| `CronTenantCache<K, V>` | Wall-Clock-Cron-Tick + Idle-Eviction + sofortiger `reload(key)` am Schreibpfad + Ticket-Race-Schutz (siehe Javadoc). Tick-Fehler behält den letzten Stand. | Zustand, der über Pods synchron laufen muss und bei dem eine Minute Latenz zwischen Pods explizit in Kauf genommen wird. **Beispiel:** `LlmPowerSwitch`. |

### Wann kein Baustein

Wenn eine Minute Stale-Read **nicht** akzeptabel ist (Credentials,
Feature-Flags, Permission-Bits): direkt `SettingService` lesen. Ein
General-Purpose-Cache vor `SettingService` würde Invalidation-Exactness
erfordern und ist bewusst nicht da — `RetentionSettingCache` deckt mit
seinem 1-min-TTL den einen Pfad, in dem Stale-Read harmlos ist, und das
auch nur, weil Retention **immer erst auf einen frischen Write wirkt**
und die Minute Drift nur frisch geschriebene Rows betrifft.

### Regeln

- **Loader werfen lassen.** `TtlTenantCache.get(key, loader)` propagiert;
  der Aufrufer entscheidet. `CronTenantCache.getOrLoad(key)` wirft beim
  ersten Load (Fehler → kein Cache, nächster Call versucht erneut) und
  schluckt beim Tick (letzter Stand bleibt).
- **`peek` ist read-only.** Aktualisiert `lastAsked` nicht. Wer den
  Cache-Eviction verhindern will, nutzt `getOrLoad` — `peek` ist für die
  Admin-View, die den Stand abfragt ohne etwas zu konsumieren.
- **Schlüssel baut der Aufrufer.** Mit eigenem Separator, der nicht in
  den Werten vorkommen kann (typisch `'\0'`, weil er in Tenant-IDs,
  Project-IDs, Setting-Keys und `LocalDate`-Strings nicht auftaucht).
  Kollisionen sind ein Caller-Bug.
- **Overflow statt LRU.** Bei `MAX_ENTRIES` wird die ganze Map geleert,
  nicht ein Eintrag evicted. Einträge sind günstig wieder aufzubauen,
  eine echte LRU-Policy wäre mehr Maschinerie als das Problem wert.
- **Eigener Scheduler für Cron-Caches.** `ThreadPoolTaskScheduler` mit
  Pool-Size 1, daemon-Thread, Cron in UTC — nicht auf dem geteilten
  Spring-Scheduler, wo ein belegter Nachbar-Job den Tick über die
  Sekunden-00-Grenze drücken könnte, auf die sich die Admin-View
  verlässt (siehe `LlmPowerSwitch.verifyAt`).
- **Kein Cache-Aside.** Beide Bausteine cachen den Wert des Loaders, nicht
  das Resultat einer teuren Berechnung. Wer erst laden, dann prüfen, dann
  verwerfen will, gehört nicht hierhin.

### Was bewusst NICHT in den Bausteinen lebt

- **Invalidierung über Prozesse hinweg.** Eine Minute Latenz ist akzeptabel; ein
  exakter Schreibpfad-Broadcast wäre Over-Engineering für Werte, die
  niemand sekundengenau beobachten muss.
- **Batch-Load.** `closedDays` in `LlmBudgetService` bleibt als explizite
  `Map<String, Entry>` mit `nanoTime`-Expiry, weil das Schreiben mehrere
  Ranges in **eine** Mongo-Aggregation bündelt (`costTotals(ranges)`).
  `TtlTenantCache.get(key, loader)` würde das in N Queries auseinanderreißen.
  Wer ähnliche Batching-Anforderungen hat, baut den Cache lokal — die
  `MAX_ENTRIES`/`nanoTime`-Konvention ist übernommen, damit sich beide
  Caches bei einer hypothetischen Scope-Flut gleich verhalten.
- **Lokal-Spec-Hooks.** Wer „nur eine" Sonderlocke braucht (z.B.
  erstes-Lesen-soll-anderen-Key-schreiben), baut sie im Aufrufer, nicht
  im Baustein. Eine Hook-Schnittstelle an einem Cache-Primitive wird
  schnell zum General-Purpose-Setting-Cache, der gerade nicht das Ziel ist.
