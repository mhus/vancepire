# Addon-System

> Wie ein Dritter den Brain um eigene Engines und Tools erweitert: ein Maven-Modul als normale Abhängigkeit mit
> Spring-AutoConfiguration. Es gibt kein Laden zur Laufzeit, kein Bundle-Format und keine Web-Erweiterungen.

## 1. Was ein Addon ist

Ein Maven-Modul, das beim Bauen in die Distribution aufgenommen wird und Beans, Recipes, Manuals oder Prompt-Fragmente
beisteuert. Referenz ist `vancepire-addon-nutrimat`. Addons gelten für den ganzen Server.

Die Asymmetrie ist hart: Ein Addon importiert `vancepire-api`, `-toolpack`, `-shared` und `-brain` (Scope `provided`),
der Kern referenziert Addons nie.

## 2. Anlegen

1. Maven-Modul mit den genannten Abhängigkeiten.
2. Eine `@AutoConfiguration`-Klasse, die das eigene Paket scannt, eingetragen in
   `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
3. Beans beisteuern: `ThinkEngine`, `Tool`, `KindHandler`, …
4. Für eine Engine mindestens ein Recipe unter `src/main/resources/vance-defaults/_vance/recipes/`.
5. Abhängigkeit in `server/vancepire-distribution/pom.xml` eintragen und neu bauen.

Als Erweiterungspunkte gedacht sind `ThinkEngine`, `Tool`, Recipes, Guards und das Runner-Protokoll. Für alles andere
gibt es keine Kompatibilitätszusage.

## 3. `VanceAddon`

`de.mhus.vance.shared.addon.VanceAddon` ist ein optionaler Marker. Eine Bean davon erscheint in Insights mit `id()`,
`displayName()` und `status()` (freier Text, `null` = nichts zu melden). Das hilft beim Vergleich von
Experiment-Läufen.

## 4. Manuals und Cascade-Ressourcen

Ein Addon liefert Manuals, Recipes, Setting-Forms und Skills im eigenen Modul mit:

```
<addon>/src/main/resources/vance-defaults/_vance/<topic>/<file>
```

`DocumentService.lookupCascade()` findet sie im Classpath ohne weitere Registrierung; Listings gehen über alle JARs
(`classpath*:`). Bei gleichem Pfad entscheidet die Reihenfolge im Classpath, deshalb nie dieselbe Ressource im Brain
und im Addon führen.

## 5. Document-Kinds im Brain (`KindHandler`)

Damit der zentrale `doc_write(kind=…, path=…, content=…)`-Tool und der
`KindResolver` einen Addon-eigenen Kind als bekannt erkennen, exportiert
das Addon eine Spring-Bean
vom Typ `KindHandler`:

```java
// <addon>/server/src/main/java/.../FooKindHandler.java
package de.mhus.vance.addon.brain.foo;

import de.mhus.vance.shared.document.kind.KindHandler;
import org.springframework.stereotype.Service;

@Service
public class FooKindHandler implements KindHandler {
    @Override public String getName() { return "foo"; }
}
```

Spring's `@ComponentScan(basePackageClasses=<AddonConfig>.class)`
picks den Bean auf. Die zentrale `KindRegistry` (im `vance-shared`-
Modul, `@Service`) sammelt alle `KindHandler`-Beans via Constructor-
Injection beim Boot ein und exposed `Set<String> names()` (immutable).

Der `KindResolver` konsultiert `KindRegistry`:

- **exact match** (case-insensitive) — direkter Treffer
- **substring match** — z.B. „foo-event" → `foo` (toleranter Fallback)
- **unresolvable on create** → `"text"` als ultimativer Fallback (silent;
  steht **nicht** im Manual, damit das LLM `kind` als Pflicht-Param behandelt)
- **unresolvable on update** → bestehender `kind` bleibt

Damit ist das LLM-`doc_write(kind="foo", …)` robust gegen Tippfehler
oder unbekannte Kind-Werte, ohne dass das Addon dafür Tool-Glue
schreiben muss. `KindHandler` ist damit mehr als ein Namensträger — es ist der **Service pro
Kind**. `getName()` ist die Registrierung; `validate()` ist die erste
Capability (weitere wie Codec-Normalisierung oder Migration können als
Default-Methoden folgen, ohne den Vertrag zu brechen).

#### Validierung via `validate()`

Ein Kind opted-in in die semantische Prüfung, indem sein Handler `validate`
überschreibt (Default: leere Liste = „strukturell valide, keine Checks"):

```java
@Override
public List<Finding> validate(String content, KindValidationContext ctx) {
    // Parse-Fehler als Finding melden statt werfen; semantische Checks ergänzen.
    // ctx trägt tenantId/projectId/docPath/mimeType + DocRefs (Referenz-Checks).
    return findings; // Finding(Level ERROR|WARNING, location, code, message)
}
```

Drei Muster, je nach Aufwand:

1. **Name-only** — Handler ohne `validate` (Lambda-Bean in `BuiltInKindHandlers`
   oder ein `@Service` nur mit `getName()`). Keine Prüfung; `kind_validate`
   meldet „ok". Für codec-lose, freiform Kinds (`text`, `schema`, `compose`, …).
2. **Parse-validate** — `CodecKindHandler` mit den `parse`+`supports`-Method-
   Referenzen des Codecs (registriert in `CodecKindHandlers`). Fährt den Codec
   und meldet strukturelle Malformung als `<kind>-parse`-ERROR. Der billige
   Baseline für jeden codec-basierten Kind (`sheet`, `chart`, `graph`, …).
3. **Semantisch** — ein dedizierter `@Service`-Handler, der `validate`
   überschreibt und domänenspezifisch prüft (Referenz-Existenz via
   `ctx.docs()`, Pflichtfelder, Kreuzverweise). Delegiert idealerweise an einen
   vorhandenen Validator statt ihn zu duplizieren. Referenzen:
   `RecordsKindHandler` (records-Schema)., `CanvasKindHandler` (Graph → delegiert
   an `CanvasValidationService`), `WorkPageKindHandler` (→ workbook-Block-Validator).

#### Kinds für Vance-eigene Konfigurationsdokumente — Präfix `vance-`

Nicht jeder Kind beschreibt Nutzer-Inhalt. Vance' eigene Konfiguration liegt
ebenfalls im Document-Layer (Workflows, Recipes, Scheduler, Events, Server-Tools,
Guards, Wizards, Setting-Forms) und ist typisierbar wie jedes andere Dokument.
Solche Kinds tragen das Präfix **`vance-`**: `vance-workflow` (erster Vertreter,
siehe [workflows](workflows.md) §2.5), dazu `vance-scheduler` ([scheduler](scheduler.md) §2a); künftig `vance-recipe`, …

Zwei Regeln, die diese Familie von Content-Kinds unterscheidet:

- **Kind ≠ Ort.** Ein Konfigurationsdokument wird erst dadurch *aktiv*, dass es
  am Cascade-Pfad seines Loaders liegt (`_vance/workflows/<name>.yaml` etc.).
  Der Kind sagt nur, *was* das Dokument ist — Entwürfe und Kopien außerhalb des
  aktiven Pfads tragen denselben Kind und werden gleich validiert. Der Handler
  darf den Pfad deshalb **nicht** zum Validierungskriterium machen.
- **Handler unconditional, auch wenn der Loader es nicht ist.** Subsystem-Loader
  hängen oft an einem Feature-Flag (`MagratheaWorkflowLoader` an
  `vance.services.magrathea`). Der `KindHandler` darf diese Bedingung nicht
  erben, sonst verschwindet ein Kind je nach Konfiguration aus der Registry.
  Praktisch heißt das: die Validierung ruft den **statischen** Parse-Pfad des
  Loaders (`MagratheaWorkflowLoader.parseYaml`), nicht den Bean. Der Handler lebt
  im Package seines Subsystems (`shared/magrathea/WorkflowKindHandler`), nicht bei
  den Document-Kinds — die Domäne, die das Format besitzt, besitzt auch dessen Prüfung.

**Achtung `KindResolver`:** der Fuzzy-Fallback matcht nur *Request enthält
registrierten Namen*. Ein LLM, das `kind: "workflow"` statt `"vance-workflow"`
schreibt, trifft nichts und landet still auf `text`. Präfix-Kinds gehören
deshalb nicht in Tool-Beschreibungen, aus denen ein Modell den Namen raten
soll — sie werden von den Authoring-Pfaden (Slartibartfast, Templates) gesetzt.

**Konsumenten:** der zentrale `KindValidationService` (`vance-shared`) ruft
`handler.validate` und aggregiert zu `{ ok, errors, warnings, findings[] }`;
darauf sitzen (a) das LLM-Tool **`kind_validate`** (expliziter Agenten-Self-Check,
prüft `content` *oder* einen gespeicherten `path`), (b) die REST-Route
`GET /brain/{tenant}/documents/validate`, und (c) der **automatische
Write-Path-Check** in den Body-Write-Tools.

**Auto-Validierung beim Doc-Write:** die kanonischen Body-Write-Tools
(`doc_write`, `doc_append`, `doc_edit`, `doc_replace_lines`) rufen
nach jedem Schreiben `KindValidationService.validateContent` über den frisch
geschriebenen Body (gegen den gestempelten `kind` des Dokuments, Fallback
Header-Inferenz) und hängen das Ergebnis-Envelope unter dem Schlüssel
`validation` an ihre Tool-Rückgabe — **nur wenn es actionable Findings gibt**.
So bekommt der Agent strukturelle Fehler (kaputtes YAML-Frontmatter, dangling
Canvas-Edges, records-Schema-Verletzung) im selben Turn als direktes Feedback
zurück, statt dass ein defektes Dokument still persistiert; ein separater
`kind_validate`-Aufruf nach dem Write entfällt. Zentraler Einbaupunkt:
`KindToolSupport.writeBody` / `KindToolSupport.validateWritten` (`vance-brain`).
Der Check ist **strikt advisory** — er blockiert den Write nie (der Body ist
bereits geflusht), und ein sauberer Body oder ein Kind ohne Validator liefert
gar kein `validation`-Feld (kein Rauschen auf Plain-Text-Writes). Das
`kind-unknown`-WARNING wird im Write-Feedback unterdrückt (fehlendes Addon ist
kein Agenten-Fehler), bleibt aber im expliziten `kind_validate`-Tool sichtbar.

**Unbekannter Kind = WARNING, nie ERROR:** ist für einen gesetzten `kind` kein
Handler registriert (Addon nicht installiert / neuer Kind), liefert
`kind_validate` ein einzelnes `kind-unknown`-WARNING (`ok` bleibt `true`) — neue
Kinds und fehlende Addons werden nie als Fehler gewertet. Der Registrierungs-
vertrag (`getName()`) bleibt davon unberührt.

Vollständiges Design + Phasenplan: [`planning/archive/kind-handler.md`](../../planning/archive/kind-handler.md).

## 6. Prompt-Fragmente pro Engine

Ein Addon kann **Trigger-Anweisungen** in einen Engine-System-Prompt
injizieren — z.B. *"wenn User `Wetter` sagt → `weather_lookup`"*. Das
ergänzt das `manual_read`-Pattern für Inhalte, die **immer** im Prompt
stehen müssen (Tool-Trigger, Hard-Rules), nicht nur on-demand. Manuals
bleiben die Quelle für Schema-Details und tiefere Anleitungen.

Konvention — ein Markdown-Snippet pro Engine pro Addon:

```
<addon>/src/main/resources/vance-defaults/_vance/prompts/<engine>/<addon-id>.md
```

Beispiel: `vancepire-addon-weather/.../prompts/arthur/weather.md`
ergänzt den Arthur-Prompt; `prompts/eddie/weather.md` würde Eddie
ergänzen, wenn das Addon es liefert.

`AddonPromptFragmentRegistry` (in `vance-brain`) scannt beim Boot
`classpath*:vance-defaults/_vance/prompts/*/*.md` über alle JARs,
validiert jedes Fragment per Pebble-Compile (fail-fast), cached pro
Engine alphabetisch sortiert. Anders als Manuals laufen Fragmente
**nicht** über die Document-Cascade — sie sind reine Classpath-Resources
und ändern sich nicht zur Runtime.

Fragmente sind Pebble-Templates und sehen denselben Render-Kontext wie
der Engine-Default-Prompt (`tier`, `provider`, `mode`, `profile`,
`recipe`, `engine`, `lang`, `params`, `voiceMode`).

Vollständige Konvention (Fragment vs. Manual, Platzierungsregel,
Auto-Append) in [prompts-and-manuals §7a](prompts-and-manuals.md#7a-addon-fragmente--pebble-snippets-pro-engine).

## Lizenz

Vancepire steht unter AGPL-3.0-only. Ein Addon läuft im selben Prozess und nutzt dessen Klassen.
