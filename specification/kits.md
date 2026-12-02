# Vancetope — Project Kits

> Ein **Kit** ist ein Bündel aus Skills, Recipes, Documents, Settings und Server-Tools, das aus einem Git-Repo in ein Projekt importiert wird. Kits sind die saubere Antwort auf „mein Kollege hat einen guten Setup, gib mir den" und auf wiederverwendbare Setups wie `kernel-security`, `python-data-science`, `c-development`. Kit-Inhalte landen über die jeweiligen Services in der Vancetope-Persistenz — nicht im Filesystem des Projekts. Der Kit-Quellbaum ist nur Transport-Format.
>
> **Mehrere Kits pro Projekt.** Ein Projekt spezialisiert man, indem man Kits *installiert* — `security`, dazu `c-development`, dazu die Dokumentvorlagen eines Kollegen. Jedes installierte Kit bleibt ein verwaltetes Ding und kann einzeln aktualisiert werden. Davon getrennt ist die Frage, ob ein Projekt selbst die **Quelle** eines Kits ist: das ist die Rolle des Kit-Entwicklers, ausdrücklich zu wählen und Voraussetzung für `export`.
>
> **Persistenz:** Kit-Inhalte werden bei `install`/`apply` in Mongo geschrieben (Documents über `DocumentService`, Settings über `SettingService`). Server-Tool-Configs sind ebenfalls Documents (`server-tools/<name>.yaml`) — siehe [server-tools.md](server-tools.md). Was zu welchem Kit gehört, steht unter `_vance/kits/` — selbst Documents (§4).
>
> Siehe auch: [recipes](recipes.md) | [skills](skills.md) | [settings-system](settings-system.md) | [server-tools](server-tools.md) | identity-credentials | project-kits-catalog
>
> Implementierungs-Track (Entscheidungen und verworfene Alternativen): `planning/kit-installed-multi.md`.

---

## 1. Begriffe

| Begriff | Was es ist |
|---|---|
| **Kit-Repo** | Git-Repo (oder Sub-Pfad in einem Mono-Repo) mit Kit-Quellen. Hat eine `kit.yaml`. |
| **Kit-Descriptor** | `kit.yaml` im Kit-Repo — Name, Beschreibung, `inherits`, optionale Metadaten. |
| **Installiertes Kit** | Ein über `install` eingespieltes Kit. Beliebig viele pro Projekt. Hinterlässt einen **Install-Record** — damit ist bekannt, was zu ihm gehört, und `update`/`uninstall` sind möglich. |
| **Install-Record** | `_vance/kits/installed/<id>.yaml`. Maschinengeneriert, bei jedem Update vollständig neu geschrieben. Enthält Herkunft, den authored `kit.yaml`-Descriptor und alle Artefakte mit Hash und beitragendem Layer (§4.1). |
| **Kit-Config** | `_vance/kits/config/<id>.yaml`. Optional und **handgeschrieben**: Update-Policy und Reihenfolge. Der Server liest sie, schreibt sie nie (§4.2). |
| **Kit-Identität** | `(url, path)` der Quelle — nicht der Name. Dasselbe `(url, path)` erneut zu installieren *ist* ein Update; zwei Kits gleichen Namens aus verschiedenen Quellen koexistieren; ein Kit, das sich umbenennt, bleibt dasselbe Kit. |
| **Kit-Quelle / Authoring-Manifest** | `_vance/kits/manifest.yaml`. Sagt: *dieses Projekt ist das Kit* und kann exportiert werden. Höchstens eins pro Projekt, nur auf ausdrückliche Wahl (§4.3). |
| **Apply** | Einmaliger Splat eines Kits ins Projekt, ohne jede Verwaltung. Files verlieren danach ihre Kit-Identität und sind „User-Files". Kein Update, kein Export, keine Policy. |

**Engine ↔ Recipe ↔ Kit**: Engines sind Code (Java), Recipes sind Konfigurationen (YAML-Documents), Kits sind **Bundles** aus Recipes + Skills + Settings + Tools + freien Documents. Ein Kit liefert keine neuen Engines — nur Konfigurationsmaterial für die existierenden.

---

## 2. Was steckt in einem Kit?

Zwei Top-Level-Verzeichnisse, **eine Datei pro Entity**. Das ist die Grundlage für sauberes Inherit/Override (siehe §5): Ein Kind-Kit, das `documents/recipes/analyze.yaml` enthält, überschreibt das gleichnamige Recipe seines Eltern-Kits — atomar, ohne Mergen von YAML-Bäumen.

| Verzeichnis | Inhalt | Persistiert über |
|---|---|---|
| `documents/` | **Alle Documents** — der relative Pfad unter `documents/` ist 1:1 der Document-Pfad im Projekt. Der Pfad bestimmt den Typ: `skills/<name>/SKILL.md` ist ein Skill (siehe [skills.md](skills.md)), `recipes/<name>.yaml` ist ein Recipe (siehe [recipes.md](recipes.md)), `server-tools/<name>.yaml` ist eine Server-Tool-Config (siehe [server-tools.md](server-tools.md)), alles andere ist ein freies Document. Ein Skill darf seinen ganzen Ordner mitbringen (Hilfs-Files, Beispiele). | `DocumentService` mit Path = relativer Pfad unter `documents/` |
| `settings/<key>.yaml` | Eine Datei pro Setting. Inhalt: `{ type: STRING\|INT\|...\|PASSWORD, value: ..., description?: ..., encoding?: vault\|plain }`. Dateiname ohne `.yaml` ist der Setting-Key. `encoding` gilt nur für die verschlüsselten Typen und entscheidet, ob `value` ein Vault-Blob oder das Credential selbst ist — §8.1. | `SettingService.set(...)` mit `referenceType="project"` |

**Wichtig:** Der KitService unterscheidet nicht zwischen Skills, Recipes, Server-Tools und freien Documents. Alles unter `documents/` ist gleichberechtigt — die Bedeutung ergibt sich aus dem Pfad und wird von den jeweiligen Konsumenten (Recipe-Loader, Skill-Resolver, ServerToolLoader, Document-Browser) interpretiert. Das ist die einzige Convention, die der Kit-Layer kennt. Frühere Versionen kannten einen separaten `tools/<name>.tool.yaml`-Pfad — der ist entfallen, Tool-Configs reisen jetzt als normale Documents.

**Was in v1 nicht geht:** ThinkProcess-Templates, Knowledge-Graph-Inhalte, vorbefüllte Inboxen. Wenn das später kommt: jeweils eigenes Sub-Verzeichnis, gleiches file-per-entity-Schema.

---

## 3. Kit-Repo-Struktur

```
my-kit/                           ← Repo-Root (oder Sub-Pfad innerhalb eines Mono-Repos)
  kit.yaml                        ← Descriptor (siehe §3.1)
  documents/
    onboarding.md
    architecture/overview.md
    skills/
      cve-analysis/
        SKILL.md
        examples.md
      kernel-navigation/SKILL.md
    recipes/
      analyze.yaml
      deep-think.yaml
    server-tools/
      grep-codebase.yaml
  settings/
    ai.alias.default.fast.yaml
    ai.alias.default.analyze.yaml
    tracing.llm.yaml
```

### 3.1 `kit.yaml`

```yaml
name: kernel-security
description: Linux Kernel Vulnerability Research
version: 1.2.0                    # optional, semver string, für Audit-Logs
artifact: false                   # default. true ⇒ Tuning-Bundle, darf nicht im Manifest landen.
installable: true                 # default. false ⇒ nur als `inherits:` referenzierbar, kein Direkt-Import.
sealed: false                     # default. true ⇒ darf nicht von anderen Kits geerbt werden.
policy:                           # optional. Update-Empfehlung des Autors, siehe §4.2.
  default: keep
  rules:
    - setting: "ai.alias.*"
      action: ignore
inherits:
  - url: https://github.com/mhus/kits.git
    path: c-development           # optional, Sub-Pfad im Repo. Default: Repo-Root.
    branch: main                  # default: main
    commit: 4f3a2b1                # optional, pinnt SHA. Wenn gesetzt, gewinnt über branch.
  - url: file:///abs/path/to/local-kit   # Folder-URL für Tests
    branch: main
```

**Pflichtfelder:** `name`, `description`. Alles andere optional. `inherits` ist eine geordnete Liste — siehe §5.

**`policy`** ist ein *Vorschlag*, keine Vorgabe: „meine `ai.alias.*` sind Beispiele, überschreib die nie". Er wird nie ins Projekt materialisiert, sondern gilt nur, solange der installierende User keine eigene Config geschrieben hat (§4.2). Damit darf ein Kit seine Empfehlung in einer späteren Version verbessern, ohne je eine Entscheidung des Users zu überschreiben. Gleiche Grammatik wie die User-Config — eine Policy-Syntax, egal ob man Kits baut oder installiert.

**`name`** identifiziert den Kit logisch und wird ins Manifest geschrieben. **`version`** ist nur Metadatum für Logs/UI; die echte Identität beim Update kommt aus `(url, path, commit-sha)`.

### 3.2 Sichtbarkeits-/Sicherheits-Flags

Drei optionale Boolean-Felder, die der Kit-Autor in `kit.yaml` setzt, um Fehlbedienung beim Import zu verhindern. Die Defaults entsprechen einem „normalen, vollständigen, installier- und vererbbaren Kit".

| Feld | Default | Bedeutung |
|---|---|---|
| `artifact` | `false` | `true` = der Kit ist ein **Tuning-Bundle**, kein vollständiges Setup (z.B. nur Extra-Tools, lokale Settings). Es darf nicht die **Quelle** eines Projekts werden, denn `export` würde auf einer unvollständigen Basis arbeiten. **Validation:** ein Authoring-Manifest wird abgelehnt (auch nachträglich per Promote). Installieren und updaten ist erlaubt — ein Tuning-Bundle mitzuführen ist nützlich und war früher nur deshalb verboten, weil Record und Manifest dieselbe Datei waren. |
| `installable` | `true` | `false` = der Kit darf nur als `inherits:` einer anderen `kit.yaml` verwendet werden, **kein direkter Import** (auch kein `apply`). Use-Case: abstrakte Basis-Kits wie `base-arthur-prompts`, die immer mit konkreter Konfiguration kombiniert werden. |
| `sealed` | `false` | `true` = der Kit darf **nicht von anderen Kits geerbt werden**. Use-Case: Customer-spezifische Endprodukt-Konfigurationen, die keine Wiederverwendung als Basis erlauben sollen. Direkter Import bleibt erlaubt. |

**Konsistenz-Check beim Parse:** `installable: false` zusammen mit `sealed: true` macht den Kit unverwendbar (weder direkt noch via Inherit). Der YAML-Parser lehnt diese Kombination mit `KitException` ab.

**Was die Flags NICHT tun:** Sie steuern nichts am exportierten Stand — beim Export wird das Top-Layer-`kit.yaml` aus dem Origin-Repo regeneriert, die Flags reisen also über das Repo, nicht über das Projekt. Im Install-Record stehen sie als Teil des mitgeführten `descriptor:`-Blocks, dort aber als Dokumentation dessen, was das Kit deklariert hat.

---

## 4. Was im Projekt landet

Drei Dateien unter `_vance/kits/`, mit drei verschiedenen Schreibern — das ist die tragende Unterscheidung des ganzen Subsystems:

```
_vance/kits/installed/<id>.yaml   ← maschinengeneriert, der Server schreibt
_vance/kits/config/<id>.yaml      ← optional, nur der User (bzw. die UI) schreibt
_vance/kits/manifest.yaml         ← Authoring/Export, nur auf ausdrückliche Wahl
```

Alle drei sind normale Documents — keine Mongo-Sondertabellen. Das macht sie migrationssicher und über die Document-Editoren einsehbar. **Kits dürfen unter `_vance/kits/` nichts mitbringen:** ein Kit, das dort schriebe, könnte seinen eigenen Record fälschen, einem konkurrierenden Kit `ignore` verpassen oder Ownership umschreiben. Der Installer lehnt solche Pfade mit einem Fehler ab.

### 4.1 Install-Record

`<id>` ist `<name-slug>-<hash6(url+path)>`. Der Hash ist der Grund, warum die Identität stimmt: der Name ist ein Anzeigetext, den ein Autor frei wählt, also können zwei Anbieter beide ein Kit `security` ausliefern. Die vollständige Herkunft steht im Record, der Hash ist damit nachprüfbar.

Der Name im Dateinamen ist **nur Lesbarkeit**. Gesucht wird ein Record über `(url, path)`, nicht über die abgeleitete Id — sonst würde ein Kit, das sich in einer neuen Version umbenennt, beim Update in einen zweiten Record abzweigen: der Prune fände nichts zu vergleichen, und jede bereits installierte Datei sähe unter `keep` wie eine fremde aus. Die Id, die der erste Install vergeben hat, bleibt deshalb bestehen; ein Umbenennen ändert das Label, nie die Identität.

Eine **andere Quelle ist folgerichtig ein anderes Kit**, kein Umzug: ein Kit auf ein neues Repo umzuziehen heißt deinstallieren und neu installieren.

```yaml
# _vance/kits/installed/kernel-security-a4f32b.yaml
id: kernel-security-a4f32b
kit:
  name: kernel-security
  description: Linux Kernel Vulnerability Research
  version: 1.2.0
origin:
  url: https://github.com/mhus/vance-kits.git
  path: kernel-security
  branch: main
  commit: a4f32b1                  # der installierte Stand
  installedAt: 2026-08-17T10:00:00Z
  installedBy: jane@example.com
descriptor:                        # die authored kit.yaml, geparst
  artifact: false
  installable: true
  sealed: false
  inherits:
    - url: https://github.com/mhus/vance-kits.git
      path: c-development
      branch: main
artefacts:
  documents:
    - path: skills/cve-analysis/SKILL.md
      hash: sha256:1f0c…
      layer: kernel-security       # Top-Layer oder Name des Inherit-Layers
    - path: skills/code-review/SKILL.md
      hash: sha256:8ba2…
      layer: c-development
  settings:
    - key: ai.alias.default.analyze
      hash: sha256:44de…
      layer: kernel-security
hasEncryptedSecrets: false
```

**`layer` statt getrennter Abschnitte.** Jedes Artefakt trägt den Layer, dessen Version nach last-writer-wins gewonnen hat. Export filtert damit auf `layer == kit.name`, Prune kennt die Herkunft jedes Eintrags — eine Struktur statt zweier paralleler Listen.

**`hash`** beantwortet genau eine Frage: *hat der User das seit dem Install angefasst?* Kein Sicherheitszweck — ein Kit, das den Record fälschen könnte, könnte die Hashes mitfälschen; deshalb ist der Pfad gesperrt und nicht der Hash gehärtet. Bei verschlüsselten Settings ist er `null`: deren Ciphertext wird bei jedem Schreiben neu randomisiert, ein Vergleich verglich Rauschen.

**`descriptor`** ist keine Erweiterung, sondern eine Zusammenfassung — er ersetzt die früher einzeln herauskopierten `inherits`/`resolvedInherits` und macht den Record ohne Netzzugriff selbsterklärend.

**Invariante:** innerhalb eines Records steht jedes Artefakt genau einmal. **Über Records hinweg darf es sich wiederholen** — zwei Kits dürfen dieselbe Datei mitbringen; welche gilt, entscheidet die Layer-Reihenfolge (§4.2).

### 4.2 Kit-Config: Update-Policy und Reihenfolge

Optional und handgeschrieben. Fehlt sie — der Normalfall —, gilt `keep` ohne Ausnahmen.

```yaml
# _vance/kits/config/kernel-security-a4f32b.yaml
sortIndex: 20                      # optional; höher gewinnt bei Kollisionen
overwriteSecrets: false            # optional; Default nein — siehe 4.2a
policy:                            # Kurzform `policy: keep` erlaubt
  default: keep
  rules:
    - document: "recipes/*.yaml"
      action: overwrite
    - setting: "ai.alias.*"
      action: ignore
```

**Warum eine eigene Datei?** Wegen der Schreib-Hoheit. Der Record wird bei jedem Update vollständig neu geschrieben, diese Datei wird von Hand editiert. In einer Datei würde jedes Kit-Update ein Dokument überschreiben, das der User anfasst — also genau das Problem, das die Policy lösen soll, eine Ebene höher.

**Die vier Aktionen:**

| Aktion | Bedeutung | greift |
|---|---|---|
| `keep` **(Default)** | aktualisiert, **solange der User das Artefakt nicht geändert hat** | nur bei lokaler Änderung |
| `overwrite` | das Kit gewinnt immer | immer |
| `ignore` | nie schreiben, auch wenn unverändert — eingefroren | immer |
| `merge` | 3-way gegen den zuletzt installierten Stand | nur bei lokaler Änderung |

`keep` und `ignore` fühlen sich ähnlich an, sind aber verschieden: `keep` hält das Kit lebendig und schützt nur die eigenen Edits, `ignore` friert ein. „Alles überschreiben außer XYZ" ist `default: overwrite` plus eine `ignore`-Zeile.

**Regel-Auswertung:** ein Rule-Key pro Namensraum (`document:` oder `setting:`, genau einer je Regel), **last match wins** wie bei `.gitignore`. Bei Dokumentpfaden stoppt `*` am `/` und `**` überschreitet es; bei Setting-Keys matcht `*` alles, Punkte eingeschlossen — sonst würde `ai.alias.*` nicht auf `ai.alias.default.fast` passen, was niemand meint, der die Zeile schreibt. Einen `tool:`-Key gibt es nicht: Server-Tools sind Documents und werden als `document: "server-tools/*.yaml"` adressiert.

**Kaskade:** User-Config → Vorschlag aus der `kit.yaml` (§3.1) → `keep`. Ganz-oder-gar-nicht, kein Regel-Merge: wer eine Policy schreibt, hat über dieses Kit nachgedacht, und ein stilles Vermengen ergäbe Verhalten, das keiner von beiden aufgeschrieben hat.

**Reihenfolge:** ohne `sortIndex` gilt `origin.installedAt` — zuletzt installiert gewinnt bei Kollisionen. Wer umsortieren will, legt eine Config an.

**Drift ist unkritisch.** Config ohne Kit wird ignoriert, aber **nicht gelöscht** (der User hat sie geschrieben; sie wird wieder wirksam, wenn das Kit erneut installiert wird). Kit ohne Config ist der Normalfall.

#### 4.2a `overwriteSecrets` — darf ein Update ein Credential ersetzen?

Default **nein**. Ein Credential, das im Projekt liegt, wird einmal gesetzt und danach nicht mehr angefasst.

**Warum das nicht `overwrite` in der Policy ist.** Die Policy entscheidet über Hash-Vergleiche, und ein verschlüsselter Wert hat keinen Hash — sie kann „der Betreiber hat rotiert" nicht von „seit dem Install unverändert" unterscheiden. `overwrite` wäre dort also geraten, und das falsche Raten setzt einen funktionierenden Key zurück: ein Ausfall, kein Update. Dazu kommt, dass ODE-Quellen für **Dokumente** ohnehin auf `overwrite` defaulten (§12) — Credentials in dasselbe Wort zu falten hieße, dass jedes ODE-Kit bei jedem Update jedes Credential zurücksetzt.

**Wofür es dann da ist.** Die Gegenrichtung: ein Host, der **seinen eigenen** Key rotiert, hat sonst keinen Weg, den neuen zu den Projekten zu bringen, die ihn lesen. Die Revision zieht an, das Kit aktualisiert — und das Projekt behält einen Key, der nichts mehr aufschließt.

**Es öffnet nur ein Tor.** Mit `true` gelten die `policy`-Regeln weiter und können ausschließlich **einschränken**: eine Regel, die den Key trifft und `keep` oder `ignore` sagt, friert genau dieses eine Credential wieder ein. Mit `false` (oder ohne die Zeile) kann **keine** Regel ein Credential ersetzen — eine `overwrite`-Regel, die für einen benachbarten Setting-Key geschrieben wurde, darf ein Secret nicht aus Versehen erwischen.

```yaml
overwriteSecrets: true             # Host-rotierte Keys nachziehen
policy:
  rules:
    - setting: "kit.token.*"       # ... außer diesem, den habe ich selbst gesetzt
      action: ignore
```

**Kein Kit kann darum bitten.** Anders als `policy` hat das Flag **kein** Gegenstück in der `kit.yaml`. Ein Kit, das erklärt, es dürfe Credentials überschreiben, würde sich die Erlaubnis selbst erteilen.

**Ein unveränderter Wert wird nicht neu geschrieben.** Sonst schriebe jede Provisioning-Runde denselben Wert erneut und das Audit-Log füllte sich mit „Credential geändert" für eines, das sich nicht geändert hat. Geprüft wird als Prädikat (`SettingService.encryptedSecretEquals`) bzw. innerhalb von `encryptFromImport` — der Installer bekommt den Klartext nie in die Hand. „Kann ich nicht feststellen" zählt als „ungleich": das kostet einen überflüssigen Schreibvorgang statt einer verschluckten Rotation.

**Was das Flag nicht ist:** kein Weg, ein Credential zu *löschen*, und für `apply` (untracked, ohne Config-Dokument) wirkungslos.

### 4.3 Authoring-Manifest — „dieses Projekt *ist* das Kit"

Eine völlig andere Frage als „welche Kits sind hier installiert":

| | Install-Record | Authoring-Manifest |
|---|---|---|
| Datei | `_vance/kits/installed/<id>.yaml` | `_vance/kits/manifest.yaml` |
| Anzahl | beliebig viele | **genau eins** oder keins |
| entsteht | bei **jedem** Install, automatisch | **nur** auf ausdrückliche Wahl |
| Zielgruppe | jeder User | Kit-Entwickler |

Inhaltlich ist es die frühere `kit-manifest.yaml`: Top-Layer-Artefakte, `inherits` und `inheritArtefacts` — das, was `export` zurückschreibt. Es entsteht auf **drei** Wegen:

1. `writeManifest` beim Install (REST/UI-Parameter, bewusst **nicht** auf dem `kit_install`-Tool),
2. **nachträglich per Promote** aus einem vorhandenen Record — der wichtigere Weg, denn zum Install-Zeitpunkt weiß niemand, dass er das Kit später anpassen wird. Weil der Record Herkunft, Descriptor und Layer-Ownership ohnehin trägt, kostet Promote weder Re-Clone noch Neuinstallation,
3. **From Scratch** per `kit_source_create` (Creator-Tool): für ein Kit, das nirgends installiert war — der Autor schreibt den Kit-Inhalt als normale Projektdokumente und Settings und deklariert dann per Namensliste, was zum Kit gehört. Jedes gelistete Artefakt muss existieren (sonst exportierte der Writer es stillschweigend weg), das `hasEncryptedSecrets`-Flag berechnet der Server aus den echten Setting-Typen, und Descriptor + Manifest werden zusammen geschrieben. Der `origin_url` ist Pflicht — ein Manifest ohne Origin parst nicht.

Einmal gesetzt, wird das Manifest bei **jedem** Update dieses Kits mitgeschrieben. Quelle-Sein ist ein Zustand, kein einmaliger Akt — sonst bliebe es auf dem Stand stehen, bei dem der Haken gesetzt wurde, und der nächste Export schöbe einen veralteten Baum ins Repo.

Der Kit beim Project-Create wird **nicht** manifest-managed angelegt: „ich lege ein Projekt an und spezialisiere es auf `security`" erzeugt einen Record und sonst nichts.

---

## 5. Inherit-Resolution

Inherits werden in Reihenfolge aufgelöst, **last-layer-wins** auf Datei-Ebene (relativer Pfad innerhalb des Kit-Trees).

```
Effective-Kit := merge(inherits[0], inherits[1], …, inherits[n-1], top-layer)
                                                                    ↑ gewinnt bei Konflikt
```

**Algorithmus (KitResolver):**

1. Top-Layer klonen (in `tmp/<uuid-top>/`).
2. Jedes Element aus `kit.yaml#inherits` rekursiv resolven (DFS, eigener Tmp-Dir pro Kit).
3. Cycle-Detection über `(url, path)` als Visited-Set. Zyklus → fail-fast mit Pfad.
4. Build-Tree initialisieren in `tmp/<uuid-build>/`. Layer in Reihenfolge `inherits[0] … top-layer` rüberkopieren — die Datei der jeweils späteren Layer überschreibt die frühere.
5. Build-Tree ist die Eingabe für die Service-Persistenz (§6).

**Was nicht passiert:**

- **Kein Settings-Mergen.** Wenn ein Eltern-Kit `tracing.llm.yaml` definiert und das Kind ebenfalls, gewinnt das Kind komplett. Der `value` wird nicht gemerged, weil das die file-per-entity-Regel zerstören würde.
- **Kein Recipe-Mergen.** Gleicher Grund. Wenn ein Kind ein Recipe nur leicht abändern will, kopiert es die ganze Datei.
- **Keine Versions-Resolver.** Wenn zwei Inherit-Pfade dasselbe transitive Inherit-Kit unterschiedlich pinnen, gewinnt das **erste**, das im DFS gesehen wird. Konflikte werden geloggt; v1 hat keinen SAT-Solver.

---

## 6. Operationen

### 6.1 Install / Update

**Install** bringt ein Kit neu ins Projekt, **Update** rollt ein installiertes auf den Stand seiner Quelle. Beides läuft durch denselben Code-Pfad; das Ziel ist der Record mit der Id aus `(url, path)`.

Dasselbe `(url, path)` zweimal zu *installieren* wird abgelehnt mit dem Hinweis auf `update` — der User, der „install" sagt, erwartet keinen stillen Re-Write. Ein Update ohne explizite Quelle nimmt Url, Pfad und Branch aus dem Record, **nicht** den gepinnten Commit: der hält fest, was installiert *ist*, nicht was installiert werden soll.

**Pipeline:**

1. Quell-Repo klonen (oder Folder einlesen) → `tmp/<uuid-src>/`.
2. Inherits resolven → Build-Tree `tmp/<uuid-build>/` (§5). Jeder geladene Inherit-Layer wird auf `sealed: true` geprüft — eine Kette über ein versiegeltes Kit ist ein Fehler.
3. **Resolved-Layer validieren:** `installable: false` → Fehler. `artifact: true` zusammen mit einem angeforderten Authoring-Manifest → Fehler (§3.2).
4. Policy auflösen (§4.2) und pro Artefakt entscheiden:

   | Situation | `keep` | `overwrite` | `ignore` | `merge` |
   |---|---|---|---|---|
   | existiert nicht | schreiben | schreiben | überspringen | schreiben |
   | existiert, Hash == Record | schreiben | schreiben | überspringen | schreiben |
   | existiert, identisch mit dem, was das Kit schreiben will | schreiben | schreiben | überspringen | schreiben |
   | existiert, gehört nachweislich einem **anderen** installierten Kit | schreiben | schreiben | überspringen | schreiben |
   | existiert, vom User geändert | überspringen | schreiben | überspringen | 3-way |

   Zeile drei verhindert, dass ein Artefakt unbeanspruchbar wird: fällt es aus dem Record (Update ohne Prune, Uninstall ohne Prune) und liefert das Kit es später wieder byte-identisch, gibt es nichts zu schützen. Zeile vier trennt „der User hat editiert" von „ein Geschwister-Kit hat geschrieben" — ohne sie fröre die Datei des jeweils anderen Kits für immer ein.
5. Persistieren über die Services. Settings vom Typ `PASSWORD` werden vorher mit dem Vault-Passwort entschlüsselt (§8) — außer bei `encoding: plain`, wo das Credential direkt ankommt und nur mit dem Server-Key verschlüsselt wird (§8.1).
6. **Prune** für Artefakte, die im alten Record standen und in der neuen Version fehlen: Default ist **nicht-destruktiv** (sie fallen nur aus dem Record). Mit `--prune` werden sie gelöscht — **außer** wenn ein anderer installierter Record sie ebenfalls listet; sonst risse ein Update ein Kit auf, das der User nie angefasst hat.
7. Record schreiben. Existiert ein Authoring-Manifest für genau dieses Kit, wird es mitgeschrieben (§4.3).

**Merge im Detail.** Die gemeinsame Basis ist der Stand, den das Kit zuletzt installiert hat — rekonstruiert aus dem gepinnten `origin.commit`, und zwar **lazy**: das kostet einen zweiten Clone plus Inherit-Resolution und passiert nur, wenn wirklich ein Artefakt unter `merge` steht *und* lokal geändert ist. Drei Eigenschaften:

- Ist die Basis nicht rekonstruierbar (Ordnerquelle ohne Commit, weggeräumter Commit, Remote nicht erreichbar), fällt `merge` auf `keep` zurück und sagt es im Ergebnis. Geraten wird nicht.
- Ein **Konflikt überschreibt nie**: die markierte Fassung landet als `<pfad>.kit-merge` daneben, das Original bleibt. Diese Datei gehört keinem Kit, wird also nie gepruned — Aufräumen ist Sache des Users, ihre Existenz die Erinnerung.
- Auf **Settings** verhält sich `merge` wie `keep`. Einen Setting-Wert zeilenweise zu mergen wäre Theater.

Nach einem Merge steht im Record der Hash des **gemergten** Textes, nicht der Kit-Version — sonst läse das nächste Update den Merge als frische User-Änderung.

**Atomarität:** der Build-Tree liegt im Tmp-Dir, Mongo-Operationen laufen pro Service. Die Operation gilt als erfolgreich, sobald der Record geschrieben ist; ein Crash davor führt beim nächsten Lauf zu demselben Diff. Idempotent.

### 6.2 Uninstall

Entfernt den Record. Ohne `--prune` bleiben die Artefakte — der User hat womöglich darauf aufgebaut. Mit `--prune` gehen sie mit, außer denen, die ein anderes installiertes Kit ebenfalls besitzt.

Die **Kit-Config bleibt liegen**. Sie ist User-Input; sie beim Uninstall wegzuräumen wäre dieselbe Sorte Datenzerstörung, die wir sonst vermeiden — und sie wird wieder wirksam, wenn dasselbe Kit erneut installiert wird.

### 6.3 Reapply

Wendet alle installierten Kits an ihrem jeweils **gepinnten** Stand in Layer-Reihenfolge neu an. Repariert den Zustand auf Platte, nachdem die Reihenfolge geändert wurde; installiert nichts Neueres — dafür ist Update da. Die gewöhnliche Policy gilt weiter, lokale Änderungen bleiben also geschützt.

### 6.4 Apply

Der einmalige Splat ohne jede Verwaltung: kein Record, kein Update-Pfad, kein Export.

**Ohne Policy** — und das ist kein Versehen: ohne Record gibt es keine Hashes, gegen die „hat der User das angefasst" entscheidbar wäre, und ein Splat, der wegen einer unsichtbaren Policy die Hälfte überspringt, wäre schlicht kaputt. Es gilt weiterhin der `KIT`-Lock (siehe [document-lock](document-lock.md)) und `--keep-passwords`.

### 6.5 Migration von Alt-Projekten

Projekte, die vor dieser Umstellung eingerichtet wurden, tragen noch `_vance/kit-manifest.yaml`. Ein ausdrücklich aufzurufender Schritt (`kit_migrate_legacy` bzw. `POST …/migrate-legacy`) macht daraus einen Install-Record und löscht die Altdatei. Bewusst explizit statt automatisch beim Lesen: eine stille Konvertierung mitten in einer unbeteiligten Operation ist hinterher nicht mehr nachvollziehbar.

Die Hashes bildet die Migration aus dem **aktuellen** Projektinhalt. Das Alt-Manifest führt keine, und `null` würde jedes Artefakt als „vielleicht dem User gehörend" markieren und das Kit unter `keep` einfrieren — dass diese Artefakte dem Kit gehören, behauptet das Manifest ja selbst. Das Authoring-Manifest wird nur auf Wunsch mit übernommen: unter dem alten Modell schrieb *jeder* getrackte Install eines, seine Existenz sagt also nichts darüber aus, ob hier jemand das Kit pflegt.

Per `apply` eingespielte Kits sind nicht migrierbar — sie haben per Design nie eine Spur hinterlassen.

### 6.6 Export

Publiziert den Top-Layer der **Kit-Quelle** (§4.3) zurück ins Origin-Repo. Ohne Authoring-Manifest gibt es nichts zu exportieren; der Fehler verweist auf die drei Entstehungswege (Promote / From-Scratch-Create / `writeManifest`). Vor dem Push steht dem Creator mit `kit_source_validate` ein Pre-Flight-Check zur Verfügung (Manifest parst, Artefakte existieren, Secrets-Flag ehrlich, Descriptor konsistent) — Fehler dort sind Sätze, kein Stacktrace, und werden vor dem Export behoben, nicht bei ihm entdeckt.

**Pipeline:**

1. Lokal `tmp/<uuid-out>/` als leeres Git-Repo initialisieren (oder Origin-Repo+Branch frisch klonen).
2. Alle im Manifest gelisteten Artefakte aus dem aktuellen Projektzustand auslesen und file-per-entity in den Tmp-Tree schreiben.
3. **PASSWORD-Settings**: Plaintext mit dem Server-Key entschlüsseln, sofort mit dem User-Vault-Passwort re-verschlüsseln, als `value: <vault-ciphertext>` ablegen. Die `kit.yaml` bekommt dann `hasEncryptedSecrets: true`.
4. `kit.yaml` schreiben — `inherits:` durchgereicht.
5. Commit mit Auto-Message, Push wenn Origin gesetzt.

**Wichtig:** Export schließt **nur** Top-Layer-Artefakte ein. Inherits werden über `kit.yaml#inherits` referenziert, nicht inline kopiert — das ist der ganze Sinn von file-per-entity + last-layer-wins.

---

## 7. Tech-Stack & Pipeline-Details

| Komponente | Technologie |
|---|---|
| Git-Operationen | [JGit](https://www.eclipse.org/jgit/) (`org.eclipse.jgit:org.eclipse.jgit`) |
| Tmp-Verzeichnisse | `<workspace>/tmp/kits/<uuid>/` — automatischer Cleanup nach erfolgreichem Import/Export, bei Crash bleibt der Dir liegen (für Forensik) |
| YAML-Parsing | SnakeYAML / Jackson (wie auch sonst im Projekt) |
| Drei-Wege-Merge | JGit `MergeAlgorithm` / `MergeFormatter` — dieselbe Bibliothek, die ohnehin die Git-Schicht stellt, also keine zusätzliche Dependency |
| Modul | `vance-brain/.../kit/KitService.java` (orchestriert), `KitRepoLoader` (JGit), `KitResolver` (Inherits), `KitInstaller` (Persistenz + Policy), `KitRecordStore` (Records, Config, Manifest), `KitPolicy`/`KitGlob`/`KitHash` (Entscheidung), `KitBaseTree`/`KitMerge` (3-way), `KitLegacyMigrator`, `KitExporter` (Push) |
| Tool-Exposition | `kit_install`, `kit_update`, `kit_uninstall`, `kit_apply`, `kit_export`, `kit_status`, `kit_migrate_legacy` als Server-Tools. `kit_update` ohne Argument aktualisiert **alle** installierten Kits. Die **Authoring-Tools** `kit_promote`, `kit_source_create` (From-Scratch-Manifest, §4.3 Weg 3) und `kit_source_validate` (Pre-Flight-Check: Manifest parst, Artefakte existieren, Secrets-Flag ehrlich, Descriptor konsistent) sind **Creator-exklusiv** (Recipe `creator`, Label `kit-authoring`): kein anderes Recipe führt sie, und die Default-Chats (arthur/discuss/eddie) exkludieren die Familie über ihre `_destructive_excludes`. Das Manual `_vance/creator/manuals/kit-authoring.md` liegt bewusst im Creator-Manual-Pfad — kein anderer Agent sieht es |
| REST | `/brain/{tenant}/admin/kits/{projectId}/…` — `status` (Liste), `manifest`, `install`, `update`, `update/{kitId}`, `update-all`, `reapply-all`, `uninstall/{kitId}`, `promote/{kitId}`, `config/{kitId}` (GET/PUT), `migrate-legacy`, `apply`, `export` |
| Web-UI | Kit-Section in `settings.html` (Tab „Projekt“), Kit-Zeile in `/documents` (siehe §10) |

**Tmp-Workspace:** Liegt unterhalb des Brain-Workspace (z.B. `~/.vancetope/tmp/kits/`), nicht im Projekt selbst. Pro Operation eigene UUID, Lifecycle-managed über `Path.toFile().deleteOnExit()` als Fallback + expliziten Cleanup im Finally.

**JGit-Auth:** Token-basiert via `UsernamePasswordCredentialsProvider("x-access-token", token)` für GitHub/GitLab. SSH-Keys werden v1 nicht unterstützt — Token sind portabler und reichen für 99 % der Fälle. Folder-URLs (`file://...` oder absoluter Pfad) gehen ohne Auth direkt durch JGit.

---

## 8. Settings-Crypto: Vault-Passwort als Transport-Schlüssel

PASSWORD-Settings sind im Server mit `AesEncryptionService` (siehe `vance-shared/.../crypto/AesEncryptionService.java`) verschlüsselt. Beim Export müssen wir sie **neu** mit dem User-supplied Vault-Passwort verschlüsseln, damit das resultierende Repo portabel ist und nicht den Server-Schlüssel exfiltriert. Beim Import umgekehrt.

**Erforderliche Erweiterung im SettingService** (gehört in [settings-system.md](settings-system.md), wird hier referenziert):

- `decryptForExport(tenantId, ref, key, vaultPw) → vaultCiphertext` — Plaintext via Server-Key holen, mit Vault-PW verschlüsseln, vault-ciphertext zurückgeben. Nie Plaintext rausreichen.
- `encryptFromImport(tenantId, ref, key, vaultPw, vaultCiphertext)` — Vault-Ciphertext mit Vault-PW entschlüsseln, mit Server-Key re-verschlüsseln, persistieren.

**Vault-PW-Erkennung:** `kit.yaml` setzt `hasEncryptedSecrets: true`, wenn das Kit (oder eines seiner Inherits) PASSWORD-Settings **mit `encoding: vault`** enthält. Der Importer prompted dann nach dem Vault-PW. Die Frage ist „braucht der Install ein Vault-Passwort", nicht „liefert das Kit ein Credential" — ein Kit, dessen verschlüsselte Settings alle als `plain` ankommen (§8.1), braucht keins, und nach einem zu fragen, das nie benutzt wird, kann nicht falsch beantwortet werden. Ohne PW → Skip aller PASSWORD-Settings + Warning. Falsches PW → Decryption-Fail pro Setting → Skip + Warning, kein Abbruch.

**Inherits & Vault:** Pro Inherit-Layer kann ein eigenes Vault-PW notwendig sein (anderes Repo, andere Authoren). v1: ein **einziges** Vault-PW pro Operation, das auf alle Layer probiert wird. Falsche PW pro Layer = Settings überspringen, weiter machen. Wenn das in der Praxis stört, kommt v2 mit einem PW-Map.

### 8.1 `encoding:` — wogegen das Vault-Passwort eigentlich schützt

Das Vault-Passwort schützt ein Credential **at rest in einem Store, aus dem der Leser holt**: ein Git-Repo, das jeder klonen kann, der es erreicht; ein Library-Archiv, das eine Datei auf einem Server ist. Genau deshalb wird es out of band geteilt — dem Store selbst kann man das Geheimnis nicht anvertrauen.

Eine **ODE-Quelle** hat keinen solchen Store. Das Bundle wird pro Anfrage gebaut und an einen vom Host authentifizierten Aufrufer über TLS ausgeliefert. Es gibt keine Kopie, die ein Vault-Passwort schützen könnte, und keinen Kanal, über den man eins vereinbaren würde — ein ODE-Host provisioniert ein Projekt gerade deshalb, damit niemand etwas eintippen muss. Das ist dasselbe Argument, das für Signaturen bei `KitSourceType.ODE` schon festgehalten ist: Token und TLS sagen, was der Zusatzmechanismus gesagt hätte.

`settings/<key>.yaml` trägt darum ein Feld `encoding:`:

| Wert | `value:` enthält | Erlaubt von |
|------|------------------|-------------|
| `vault` (Default, weglassbar) | `AesEncryptionService.encryptWith(plaintext, vaultPassword)`-Blob | jeder Quelle |
| `plain` | das Credential selbst; der Install verschlüsselt es beim Ankommen mit dem Server-Key | **nur** `ODE` |

**Die Beschränkung auf ODE ist die vollständige Sicherheitsaussage** — es hält sonst nichts. Sie wird als Gate durchgesetzt (`KitPlaintextSecretGate`), **pro Layer** und **hart**: ein ODE-Top-Layer sagt nichts über ein Basis-Kit aus einem Git-Repo dahinter, und ein übersprungenes Credential ist unsichtbar (der Install meldet Erfolg, das Setting fehlt einfach, und das erste Symptom ist Tage später ein undurchsichtiger 401). Ein `plain` aus einer Nicht-ODE-Quelle bricht den Install und nennt die Datei.

Zwei Regeln am Feld selbst, beide Ablehnungen statt Kulanz: ein unbekanntes Wort ist ein Tippfehler in einem sicherheitsrelevanten Feld (`plian` als `vault` zu lesen erzeugt einen Entschlüsselungsfehler weit weg von der Ursache), und `encoding:` auf einem nicht-verschlüsselten Typ heißt, dass der Autor etwas über die Datei geglaubt hat, was nicht stimmt — vermutlich, dass sie verschlüsselt wäre.

Was das **nicht** ändert: ein geliefertes Credential wird gesetzt, wenn das Projekt keins hat, und danach nie wieder angefasst (§8, `keep`). Ein rotierter Key bleibt rotiert.

**Der nächste Wert, benannt damit er als Ergänzung ankommt und nicht als Redesign:** `sealed` — der Host verschlüsselt gegen den Public Key des Lesers (hybrid: ephemerer AES-Key, damit gewrappt). Was das über `plain` hinaus kauft, ist real, aber schmal: das Bundle wird beim Install in ein Temp-Verzeichnis entpackt, ein TLS-terminierender Proxy vor dem Leser sieht den Body, und ein Debug-Dump eines Bundles trüge das Credential. `sealed` schließt alle drei. Es schließt **keinen** aktiven Man-in-the-Middle, solange der Public Key in der Build-Anfrage mitreist — wer die Anfrage lesen kann, tauscht den Key, entschlüsselt, verschlüsselt neu und reicht weiter, und es hält wieder nur TLS. Das ist derselbe Fehler wie ein Vault-Passwort neben seinem Blob, und deshalb gehört der Key in die Registrierung, die das Host-Token ausgibt, nicht in den Aufruf. Additiv per Konstruktion: ein unbekanntes `encoding` wird bereits beim Parsen abgelehnt, das Gate bekommt einen Fall dazu, und kein heute geschriebenes Kit ändert seine Bedeutung.

---

## 9. Auth & Quell-URLs

**Unterstützte URL-Formen:**

- `https://github.com/org/repo.git` — Standard-HTTPS, Token via Form.
- `https://gitlab.intern.example/group/repo.git` — dito.
- `file:///absolute/path` oder `/absolute/path` — lokaler Folder, kein Klon, JGit liest direkt.

**Was nicht geht:** SSH (`git@github.com:...`) v1, weil das System-Keys voraussetzt; geht später über User-Settings, die einen Pfad zum Privkey halten.

**Token-Storage:** Tokens sind ein PASSWORD-Setting auf User-Ebene (`_user_<id>`-Project) mit Key `kit.token.<host>`. Beim Web-Form wird der Wert beim ersten Eintragen verschlüsselt gespeichert und bei Folge-Operationen vorausgefüllt — wie bei jedem anderen Provider-Key.

---

## 10. Web-UI

Kits leben an zwei Stellen: verwaltet werden sie in der Settings-Page, im Alltag angefasst in `/documents`.

### 10.1 `settings.html` — die Kit-Section am Projekt (Tab „Projekt“)

Listet die installierten Kits in Layer-Reihenfolge, je mit Name, Version, Herkunft und Artefaktzahlen. Pro Kit vier Aktionen:

| Aktion | |
|---|---|
| **Aktualisieren** | öffnet den Import-Dialog mit vorbelegter Quelle — Token und Vault-Passwort können pro Kit verschieden sein |
| **Regeln…** | Policy-Editor: Default-Aktion, Reihenfolge (`sortIndex`), Ausnahme-Liste mit Namensraum, Muster und Aktion |
| **Weiterentwickeln** | Promote (§4.3). Nur sichtbar, solange das Projekt nicht schon Quelle eines anderen Kits ist und das Kit kein `artifact` ist |
| **Deinstallieren** | zwei getrennte Rückfragen: erst „Eintrag entfernen?", dann separat „auch die Dateien löschen?" mit Abbrechen als sicherer Antwort |

Dazu **Alle aktualisieren** (ab zwei Kits) und **Installieren…**.

**Formular-Felder beim Install/Update:**

| Feld | Typ | Bemerkung |
|---|---|---|
| Repo-URL | `text` | Pflicht bei Install. Akzeptiert HTTPS, `file://`, absolute Pfade. |
| Pfad im Repo | `text` | Optional. Default: Repo-Root. |
| Branch | `text` | Default: `main`. |
| Commit-SHA | `text` | Optional, pinnt den Stand. |
| Token | `password` | Optional, für private Repos. |
| Vault-Passwort | `password` | Pflicht, wenn das Kit `hasEncryptedSecrets: true` deklariert. |
| Als installiertes Kit verwalten | `checkbox` | Default **an** = Install/Update mit Record. Aus = `apply`. |
| Dieses Projekt ist die Kit-Quelle | `checkbox` | Default **aus**. An = Authoring-Manifest (§4.3) — für Kit-Entwickler. |
| Cleanup-Modus | `checkbox` | `--prune` — nur beim Update. |
| Passwords schützen | `checkbox` | `--keep-passwords` — nur bei `apply`. |

**Export** hat ein eigenes Formular (Ziel-URL/Branch, Token, Vault-Passwort, Commit-Message) und erscheint nur, wenn das Projekt Kit-Quelle ist.

### 10.2 `/documents` — Kit-Zeile am Projekt-Root

Am Root des Projekts eine Zeile „N Kits installiert" mit den Namen und einem Button **Kits aktualisieren**; danach lädt die Dokumentliste neu, weil Kits Dokumente schreiben. Bewusst **kein** „Update verfügbar"-Badge — das hieße, beim Laden jedes Kit-Remote anzufragen.

Die Zeile verschwindet stillschweigend, wenn die Kit-Endpunkte nicht zugänglich sind: sie verlangen Projekt-`ADMIN`, und für einen Leser, der nur Dokumente ansieht, sind Kits kein Thema.

**Beide Oberflächen sind in jedem Projekt verfügbar** — auch im `_tenant`- und `_user_<id>`-Projekt. Letzteres ist sogar nützlich: ein User-Kit kann persönliche Skills + Settings über mehrere Vancetope-Installationen synchronisieren.

---

## 11. Was Kits NICHT machen

- **Kein Auto-Update.** Es gibt kein „pull on every login". `update` läuft nur, wenn jemand es auslöst.
- **Kein Versions-Resolver / SAT.** Inherit-Konflikte (gleiches transitives Inherit, unterschiedliche Branches) werden geloggt, nicht aufgelöst — first-seen gewinnt.
- **Kein partieller Import.** Entweder das ganze Kit (inkl. Inherits) oder gar nicht. Wer nur Skills will, baut ein Kit mit nur Skills.
- **Kein Diff-Viewer im Web.** Update zeigt eine Ergebnisliste, was sich geändert hat. Side-by-side-Diff ist Editor-Arbeit.
- **Kein Rematerialisieren beim Prune.** Löscht ein Kit ein Artefakt, das ein tieferliegendes Kit ebenfalls besitzt, bleibt es stehen — mit dem Inhalt des löschenden Kits, nicht dem des Besitzers. `reapply` (§6.3) stellt das her.
- **Kein Trust-Modell für fremde Kits.** Ein Kit bringt Recipes, Server-Tool-Configs und Settings mit, also ausführbare Oberfläche. Signatur und Herkunftsprüfung sind vorbereitet (Record-Identität, gesperrtes `_vance/kits/**`), aber nicht gebaut — siehe §12.
- **Kein partielles Inherit-Pruning.** `--prune` arbeitet auf der Vereinigung aller Layer eines Kits; einzelne Inherit-Layer abzukoppeln und ihre Files zu behalten geht nicht. Wer einen Inherit loswerden will, entfernt ihn aus `kit.yaml` und macht `update --prune`.

---

## 12. Woher Kits kommen dürfen

`_vance/config/kit-sources.yaml` im `_tenant`-Projekt sagt, welche Quellen erlaubt sind und unter welchen Regeln. Optional und rein **additiv**: fehlt die Datei, verhält sich alles wie zuvor.

```yaml
sources:
  - id: vancetope-library
    type: library                    # git | folder | library | ode
    url: https://library.vancetope.com
    signature: required              # off | warn | required
    publicKeys:                      # optional; fehlt = eingebaute Library-Keys (§12.1)
      vancetope-library-2026: |      # keyId → PEM
        -----BEGIN PUBLIC KEY-----
        …
  - id: house-kits
    type: git
    url: https://git.intern.example/kits.git
    signature: off
```

**Zuordnung über den längsten URL-Präfix.** Ein Host lässt sich damit locker und ein einzelnes Repo darauf streng konfigurieren. Die Kit-Referenz bleibt ein `(url, path)`-Paar — eine Source hinzuzufügen ändert nie die Identität eines installierten Kits.

Eine URL, die keine Source beansprucht, bekommt trotzdem eine: geraten aus ihrer Form (git oder folder), ohne Signaturpflicht. Unbekannte URLs abzulehnen hieße, dass ein Tenant erst jedes Repo eines Kollegen einträgt, bevor er daraus installieren kann — und jede bestehende Installation bräche in dem Moment, in dem die Datei auftaucht.

> **YAML-Falle:** `signature: off` ist in YAML 1.1 ein *Boolean* und kommt als `false` an. Der Parser fängt das ab. `on`/`true` wird dagegen abgelehnt statt geraten — „an" sagt nicht, ob geprüft oder verlangt wird.

### 12.1 Signatur

Ein Kit bringt ausführbare Oberfläche mit — Server-Tool-Configs, Recipes, Settings. Die Signatur beantwortet, ob es wirklich von der angegebenen Quelle kommt und unterwegs nichts hinzugefügt wurde. **Vancetope verifiziert nur, es signiert nie:** signieren braucht den privaten Schlüssel und den Auslieferungskontext, beides gehört an das andere Ende.

Detached als `kit.sig.yaml` neben `kit.yaml`:

```yaml
algorithm: Ed25519
keyId: vancetope-library-2026
treeHash: sha256:…
signedAt: 2026-08-17T10:00:00Z
signature: base64…
```

**Eine gekaufte Datei heißt `<kitId>.kit`** (Medientyp
`application/vnd.vancetope.kit+zip`). Darin steckt ein ganz gewöhnliches
ZIP — zum Hineinsehen genügt Umbenennen. Die eigene Endung sagt, *was* die
Datei ist, und warnt still vor dem naheliegenden Fehler: Auspacken, etwas
ändern und neu zippen ergibt ein Kit, dessen Signatur nicht mehr hält, denn
signiert wird die personalisierte Auslieferung.

**Der Tree-Hash** ist bewusst kein Archiv-Hash: Packreihenfolge, Zeitstempel, Rechte und Kompression unterscheiden sich zwischen der Maschine, die signiert, und der, die prüft — jede davon bräche eine Signatur, ohne dass etwas falsch wäre.

```
treeHash = sha256( je Datei, nach Pfad sortiert: "<pfad>\0sha256(inhalt)\n" )
```

Verzeichnisse werden nicht gehasht (Git bewahrt leere ohnehin nicht), und `kit.sig.yaml` ist ausgenommen — eine Signatur kann nicht Teil dessen sein, was sie signiert.

**Ein Schlüsselbund pro Quelle, ausgewählt über die `keyId`.** `publicKeys` bildet die `keyId` aus `kit.sig.yaml` auf den öffentlichen Schlüssel ab. Geprüft wird **nur** gegen den Schlüssel, den das Kit nennt — nicht reihum gegen alle. Sonst würde ein ausgemusterter Schlüssel unter jeder beliebigen `keyId` weiter verifizieren, und ausmustern ginge nur durch Löschen. Drei Fehlschläge sind deshalb verschieden und werden verschieden gemeldet: kein Schlüssel konfiguriert (`NO_KEY`), Schlüssel konfiguriert, aber nicht dieser (`UNKNOWN_KEY` — nennt die verlangte und die bekannten Ids), Schlüssel passt nicht (`INVALID`). Die Einzelform `publicKey:` (ohne Id) wird mit Hinweis auf `publicKeys` abgelehnt, nicht als Bund mit einem Eintrag gelesen: ohne Id gibt es keine treue Übersetzung, nur eine Vermutung.

**Der Bund wird beim Lesen der Datei geprüft, nicht erst beim Verifizieren.** Jeder Eintrag muss sich als PEM-kodierter Ed25519-Schlüssel lesen lassen, sonst gilt die ganze `kit-sources.yaml` als fehlerhaft (und damit verweigert, §12.3). Erst beim Verifizieren bemerkt, sähe ein kaputter Schlüssel aus wie eine ungültige Signatur — und schickte den Operator zum Kit statt zur Datei. Ebenso abgelehnt: zwei Ids, die nach dem Trimmen gleich sind, und doppelte YAML-Schlüssel überhaupt — in dieser einen Datei liest der Parser strikt, statt den späteren Eintrag den früheren still ersetzen zu lassen. Welcher Schlüssel gilt, soll nicht an der Zeilenreihenfolge hängen.

**Die Library signiert, nicht der Vendor.** Die Signatur sagt „diese Kopie kommt von dieser Library, unverändert, lizenziert auf dieses Konto" — die Lizenzfelder schreibt die Auslieferung beim Download, nicht der Vendor. Ein Schlüssel pro Vendor trennte auch nichts: alle lägen im selben Auslieferungsprozess. Und ein Brain vertraut einer *Quelle*; mit Vendor-Schlüsseln wüsste es nicht, welchen es erwarten soll.

**Die Schlüssel der Default-Library sind eingebaut** (`KitLibraryKeys` im Brain), nicht von der Library abgerufen: ein über HTTPS verteilter Schlüssel bewiese nur die Kontrolle über die Domain, und wer die hätte, verteilte seinen eigenen Schlüssel gleich mit seinen eigenen Kits. Ein Eintrag für `library.vancetope.com` in `kit-sources.yaml`, der **keine** `publicKeys` mitbringt (etwa um Titel oder Politik zu ändern), behält die eingebauten; einer **mit** `publicKeys` ersetzt sie. Andere Quellen erben die eingebauten Schlüssel nie.

**Schlüsselwechsel.** Die Auslieferung signiert bei jedem Download neu (personalisiert), es gibt keinen Bestand neu zu signieren; installierte Kits sind nicht betroffen, weil die Signatur nur beim Laden aus der Quelle (Install/Update) geprüft und das Ergebnis am Install-Record festgehalten wird. Betroffen sind nur Brains, die den neuen Schlüssel noch nicht kennen. Daraus zwei Wege:

- **Geplant:** Ein Release bringt den aktuellen **und** den nächsten öffentlichen Schlüssel mit. Erst wenn es verbreitet ist, signiert die Auslieferung mit dem neuen (Umstellen der aktiven `keyId`, kit-store §10); ein späteres Release entfernt den alten. Wer nicht mehrere Releases überspringt, merkt nichts.
- **Kompromittiert:** Warten auf ein Release ist zu langsam. Die Auslieferung stellt sofort um, und ein Tenant setzt `publicKeys` für die Library in seiner `kit-sources.yaml` auf den neuen Schlüssel — das ersetzt den eingebauten Bund und damit den kompromittierten. Diese Lücke für Tenants, die nicht nachziehen, ist bewusst in Kauf genommen: die Alternative (Schlüssel von der Library abrufen) machte die Signatur zur Aussage über TLS.

**Grenzen des Notwegs** — bekannt und bewusst nicht durch weitere Mechanik geschlossen:

- **a) Der Tenant-Bund ersetzt den eingebauten auf Dauer.** Er gilt, solange der Eintrag in `kit-sources.yaml` steht — auch noch, wenn ein späteres Release längst den neuen Schlüssel mitbringt. Neue eingebaute Schlüssel sieht dieser Tenant damit nicht mehr; die *nächste* geplante Rotation schlägt bei ihm als `UNKNOWN_KEY` fehl. Nach dem Notfall gehört der `publicKeys`-Eintrag deshalb wieder entfernt, sobald ein Release mit dem neuen Schlüssel läuft (ein Eintrag, der nur Titel oder Politik ändert, darf bleiben).
- **b) Misstrauen geht nur mit Ersatz.** Es gibt keine Form „eingebauten Schlüssel X nicht mehr vertrauen" ohne gleichzeitig einen anderen zu nennen: fehlende `publicKeys` heißen „die eingebauten", ein leerer Bund wird abgelehnt (§12.1 oben). Ist der Nachfolger noch nicht veröffentlicht, lässt sich der kompromittierte Schlüssel per Konfiguration nicht allein zurückziehen — bis dahin bleibt nur, aus der Library nichts zu installieren oder zu aktualisieren.
- **c) Kein installationsweiter Override.** `kit-sources.yaml` ist eine Tenant-Datei im `_tenant`-Projekt; eine Brain-Property, die den Bund für alle Tenants einer Installation ersetzt, gibt es nicht. Ein Betreiber mit mehreren Tenants trägt den neuen Schlüssel in jedem einzelnen ein — oder rollt ein Release mit geändertem `KitLibraryKeys` aus.

**Signiert wird der Tree-Hash *plus* die Auslieferungsfelder** (`licensedTo`, `purchaseId`, `licenseExpiresAt`, §3.1). Nur den Baum zu signieren ließe `licensedTo` editierbar, ohne etwas zu brechen — die Tenant-Bindung wäre dann eine Empfehlung. Fehlende Felder gehen als leerer String ein, sonst wäre Löschen ein Weg, eine Signatur gültig zu halten.

### 12.2 Tenant-Bindung und Ablauf

Signatur beantwortet, ob ein Kit **echt** ist. Ob es **deins** ist, ist eine andere Frage — ein korrekt signiertes Kit, das auf einen anderen Mandanten lizenziert wurde, ist vollständig echt und vollständig nicht deins. Deshalb ein zweites Gate:

- `licensedTo` muss dem installierenden Mandanten entsprechen.
- `licenseExpiresAt` in der Vergangenheit verweigert **Install und Update**. Installiertes bleibt unangetastet — eine abgelaufene Lizenz hört auf, Neues zu berechtigen; Artefakte aus einem laufenden System zu entfernen ist ein anderer Vorgang, über den kein Datum in einem Metadatenfeld entscheidet. Die Fehlermeldung sagt das ausdrücklich.

**Beides greift nur bei geprüfter Signatur.** Unsigniert sind diese Felder Text, den jeder editieren kann; sie durchzusetzen hielte die Ehrlichen auf, niemanden sonst, und suggerierte eine Garantie, die es nicht gibt. Wo sie ohne Signatur auftauchen, werden sie protokolliert und ignoriert.

### 12.3 Durchsetzung

Geprüft wird **pro Layer**, nicht pro Installation: die Inherits eines Kits können aus ganz anderen Quellen kommen, und ein vertrauenswürdiger Top-Layer sagt nichts über ein Basis-Kit von woanders.

| Ergebnis | `off` | `warn` | `required` |
|---|---|---|---|
| gültig | — | durch | durch |
| keine Signatur | durch | Log | **abgelehnt** |
| kein Schlüssel konfiguriert | durch | Log | **abgelehnt** |
| Schlüssel-Id unbekannt | durch | Log | **abgelehnt** |
| Inhalt weicht vom signierten ab | durch | Log | **abgelehnt** |
| Signatur ungültig | durch | Log | **abgelehnt** |

Die fünf Fehlerfälle werden unterschieden, weil sie verschiedene Ursachen und verschiedene Abhilfen haben — „Signaturprüfung fehlgeschlagen" ließe den Operator zwischen fünf Möglichkeiten raten.

**Eine fehlerhafte `kit-sources.yaml` sperrt, statt übergangen zu werden.** „Keine Quellen" wäre nicht die engste, sondern die weiteste Lesart: ohne Einträge beansprucht kein Präfix mehr die URL, sie wird als git geraten und bekommt `off` — ein Tippfehler in einer Zeile höbe `signature: required` für jede Quelle der Datei auf. Install und Update werden deshalb verweigert, bis die Datei repariert ist; die Fehlermeldung nennt die Datei und die Stelle. Dasselbe gilt für die Library-Übersicht: sie meldet den Fehler, statt eine leere Liste zu zeigen, die wie „keine Library konfiguriert" aussähe.

---

**Betreiber-Schalter.** `vancetope.ode.enabled=false` (`_tenant`, geschützter `vancetope.*`-Namensraum) schließt das Protokoll `ode` für Kit-Quellen: ein Kit von einer `KitSourceType.ODE`-Quelle wird in `KitSourceLoaders` mit benannter Fehlermeldung abgelehnt, bevor geladen wird. Das ist die Sperre für die Klartext-Secrets-Ausnahme (§8), denn `encoding: plain` ist nur ODE erlaubt. Offen ist der Default, nur `false` schließt; geprüft vor dem Instanz-Cache (TTL 15 s), ausgeblendet statt gelöscht.

## 12a. Provisionierung — die Quelle sagt, welche Kits hier liegen sollen

§12 beantwortet „woher **darf** ein Kit kommen". Das ist eine andere Frage als „welche Kits **soll** dieses Projekt haben", und die zweite hat ihre eigene Datei.

**Zwei Achsen, und nur eine ist offen.** Die Bezugsart (`KitSourceType`: `git`/`folder`/`library`/`ode`) ist ein geschlossenes Enum — „hol mir ein Verzeichnis voll Dateien" ist keine Frage, die sich vermehrt, und vier Kern-Stellen verzweigen darauf. Der **Provisionierungs-Mechanismus** dagegen ist eine offene Handler-Registry (`KitProvisioningHandler`, string-`id()`, aus jedem Modul beisteuerbar): woher eine Kit-Soll-Liste kommt, vermehrt sich — ein Anwendungs-Wirt, eine Liste in einem Git-Repo, ein Sweep über die Store-Entitlements eines Kontos.

Eingebaut ist ein Mechanismus: **`ode`**. Er fragt eine Fremdanwendung, welche Kits ein Projekt haben soll, und holt sie auf Abruf. Die Gegenseite ist das Modul `vance-ode-kit` (siehe dessen README); ein Wirt implementiert ein Interface und ist Kit-Quelle, ohne dass Vancetope ihn kennt.

### 12a.1 Die Erklärung im Projekt

```yaml
# _vance/kits/provisioning.yaml
provisioning:
  - type: ode                                    # Mechanismus-Id, nicht KitSourceType
    url: https://crm.intern.example
    token: "{{secret:project:kit.token.crm}}"
    authority: notify                            # notify | update | manage
    params:                                      # was man haben möchte
      lang: de
      modules: [crm, invoicing]
```

**Wird ohne Kaskade gelesen.** Jedes andere Kit-Dokument geht durch die Kette Projekt → `_tenant` → gebündelt; dieses nicht. Ein Eintrag im `_tenant` wäre in jedem Projekt des Mandanten sichtbar und würde damit **überall** installieren — das Gegenteil einer Projekt-Entscheidung.

**Der Token ist eine Referenz, kein Wert.** Ein Dokument liegt im Klartext in der Datenbank und wandert in Exporte. Aufgelöst wird über den Konnektor-Pfad, also ist ein `PASSWORD`-Ziel legitim (siehe [settings-system](settings-system.md)). `params` werden **nicht** aufgelöst: sie gehen an einen Dritten, und der Token ist das Feld, das für diesen Dritten gedacht ist.

**Ein kaputtes Dokument wird gemeldet, nicht ignoriert.** Auch eine unbekannte `authority` — ein Tippfehler in `manage` würde sonst das Gegenteil des Geschriebenen bedeuten, und der Schreiber erfährt es dadurch, dass nichts passiert.

### 12a.2 Drei Auslöser, drei verschiedene Gründe

| Auslöser | was er tut | warum |
|---|---|---|
| **Projekt-Start** | provisionieren | ein neues oder lange schlafendes Projekt hat seine Kits noch nicht |
| **Änderung an `provisioning.yaml`** | provisionieren | jemand hat eine Quelle eingetragen und erwartet, dass sie kommt |
| **alle 4 Stunden** | nur **prüfen** | der *Wirt* hat etwas veröffentlicht, während das Projekt offen lag |

Die Aufteilung ist nicht willkürlich: die ersten zwei reagieren auf eine Änderung **bei uns** und dürfen deshalb installieren; der dritte reagiert auf eine Änderung **beim Wirt** und darf es nur, wenn der Eintrag es erlaubt.

Der Tick läuft über die Projekte, die dieser Pod besitzt. Damit gilt „nur solange das Projekt läuft" und „genau einmal" als dieselbe Tatsache — ein Projekt gehört einem Pod. Intervall: `vance.kits.provisioning.check-interval` (Default 4h), abschaltbar über `check-enabled`. Ein Kit ist kein Feed.

### 12a.3 Wie viel Autorität der Wirt bekommt

| Stufe | der Wirt darf |
|---|---|
| `notify` (Default) | nichts unbeaufsichtigt — Abweichungen gehen als Inbox-Item raus |
| `update` | **installierte** Kits aktualisieren |
| `manage` | zusätzlich **neue** Kits hochziehen |

Abgestuft statt als Boolean, weil die zwei Vorgänge verschieden groß sind: „ein Kit hat eine neue Revision" ändert den *Inhalt* des Installierten, „dieses Projekt soll ab jetzt auch X haben" ändert die *Tool-Oberfläche* des Projekts. Ein Flag für beides hieße, das zweite zu erteilen, um das erste zu bekommen.

Je höher die Stufe, desto mehr ist der Wirt **Administrator dieses Projekts**. Bei einem Firmen-Wirt ist das der Zweck; deshalb steht es im Eintrag und nicht im Code, und deshalb ist `_vance/**` schreiben ADMIN.

**Deinstallieren ist in keiner Stufe.** Eine gelöschte Zeile entfernt nichts. Ein Soll-Zustand, der bei einer gelöschten Zeile Dokumente aus dem Projekt löscht, macht aus einem Tippfehler Datenverlust; `uninstall` ist ein Verb, das jemand mit Absicht tippt. Ehrlich benannt: Bootstrap-und-Nachziehen, kein Reconciler.

**Credentials über diesen Pfad.** Provisioning führt kein Vault-Passwort mit — es gibt niemanden, der eins eintippen könnte, und das ist der Punkt der Sache. Ein Kit kann hier also nur ein `PASSWORD`-Setting ausliefern, wenn es `encoding: plain` benutzt, und das dürfen nur ODE-Quellen (§8.1). Ein `encoding: vault` in diesem Pfad wird übersprungen.

**Jede Runde landet im [Megadodo-Feed](megadodo-system.md)** — siehe §12b. Eine ereignislose Runde schreibt **nichts**; der Tick läuft alle vier Stunden über jedes Projekt.

### 12a.4 Wie „hat sich was geändert" beantwortet wird

Der Wirt deklariert pro Kit eine **Revision** auf einem billigen, cachebaren Aufruf — deshalb kostet die regelmäßige Frage keinen Download. Beim Installieren wird sie zusammen mit den `params` zu einem `provisioningStamp` auf dem Install-Record gefaltet.

**Die Params müssen mit hinein.** Sie gehen an den Build, nicht an den cachebaren Aufruf — die Revision hat sie also nie gesehen. Ohne die Faltung wäre: `params:` ändern, Revision gleich, Prüfung sagt „nichts zu tun", die neuen Params greifen **nie**. Still.

Vier Fälle bleiben bewusst stumm, und jeder aus einem eigenen Grund:

- **Wirt unerreichbar** — keine Abweichung, sondern jemandes Ausfall.
- **Record ohne Stamp** — von Hand installiert oder vor dem Feld; sonst rauscht der erste Tick nach einem Upgrade.
- **Quelle ohne Revision** — nicht geprüft statt geraten; Raten hieße jeden Tick neu holen oder nie.
- **Ein offenes Inbox-Item zum selben Kit** — sechs unbeantwortete Meldungen am Tag sind ein Grund, die Funktion abzuschalten. Das offene Item ist zugleich das Gedächtnis, das eine „last seen"-Ablage erspart.

Empfänger der Meldung ist der **Autor** des `provisioning.yaml`. Wer eine Quelle einträgt, ist der, den ihre Abweichung angeht; alle Mandanten-Admins zu benachrichtigen würde eine Projekt-Konfiguration zu jedermanns Inbox machen.

### 12a.4a Der Policy-Default hängt an der Bezugsart

Schreibt niemand eine Policy — kein `_vance/kits/config/<id>.yaml`, kein `policy:` im `kit.yaml` —, dann entscheidet die Bezugsart, und für `ode` **unterschiedlich je Artefakt-Klasse**:

| Artefakt | Default für `ode` | warum |
|---|---|---|
| Dokumente | `overwrite` | Der Wirt setzt das Bündel zusammen; eine neue Revision *ist* die Aussage „das hat sich geändert". Bei `keep` würde die Änderung geholt und dann verworfen — der Mechanismus sähe funktionierend aus und täte still nichts |
| Settings | `keep` | Ein Setting ist ein *konfigurierter* Wert, und wer ihn gesetzt hat, hat meist recht über seine eigene Installation |

Der Unterschied beschreibt zwei Artefakt-*Klassen*: Dokumente sind von der Quelle zusammengestellter Inhalt, Settings sind vom Betreiber konfigurierte Werte.

**Eine geschriebene Policy gilt für beide Klassen.** Wer ein `default:` hinschreibt, hat über dieses Kit nachgedacht; die Aufteilung existiert nur für den Fall, dass es niemand getan hat. Credentials sind eine Stufe weiter geschützt (§12a.5) und werden auch unter `overwrite` nie ersetzt.

### 12a.5 Was ein provisioniertes Kit nicht darf

**Keine Provider-Config, keine Vault-Bindung.** `vance.kits.setting-deny-keys` (Default `ai.provider.*,vault.*`) hält ein Kit von den Settings fern, mit denen es den Modell-Verkehr oder die Secret-Auflösung des Projekts umbiegen könnte. Origin-unabhängig: die Provisionierung schreibt als `USER`, ein reiner Agenten-Filter wäre daran vorbeigelaufen. Der Knopf ist der des Operators — es gibt bewusst keine Erweiterung pro Eintrag, weil sie am Import-Request ein Bypass wäre.

**Keine Secrets überschreiben.** Ein ausgelieferter `PASSWORD`-Wert wird gesetzt, wenn keiner da ist, und danach nicht mehr angefasst — auch unter `overwrite`. Ein verschlüsselter Wert hat keinen vergleichbaren Hash, die Policy *kann* „unverändert" und „rotiert" also nicht unterscheiden, und ein Lauf, der einen rotierten Schlüssel zurücksetzt, ist ein Ausfall und kein Update.

**Nichts unter `_vance/kits/**`.** Damit kann kein Kit ein weiteres Kit provisionieren — der Selbstausbreitungspfad ist zu.

**Keinen Mount mit `protocol: local`.** Ein Mount-Dokument (`_vance/config/mounts/<name>.yaml`) darf ein Kit liefern — ein `ode`-Mount ist ein Konnektor wie eine Feed-Quelle, und ein Archiv, das seine eigenen Dateien serviert, ist der Fall, für den Provisionierung existiert. `local` ist etwas anderes: es zeigt auf das Dateisystem *dieses* Pods. `KitInstaller.requireNotLocalMount` lehnt es ab, und ein Mount-Dokument, das sich nicht als YAML-Mapping lesen lässt, ebenfalls — auf diesem Pfad muss „kann ich nicht erkennen" nein heißen. Dieser Guard entscheidet, wer das entscheiden darf.

**Keine Signatur.** Bei einem `ode`-Wirt sind Autor und Auslieferer dieselbe Maschine; eine Signatur bewiese nichts, was TLS und Token nicht schon sagen. `signature` steht für diesen Typ auf `off`, und das ist eine Entscheidung, keine Lücke. Der Vertrauensanker ist der handgeschriebene Eintrag in `kit-sources.yaml`.

### 12a.6 Was der Wirt erfährt

Instanz (`vance.instance.name`, ohne Default — nicht gesetzt heißt Feld weglassen), Mandant, Projekt-Name, die Id einer **vorherigen** Installation, die URL, unter der wir ihn erreicht haben, und die `params`. Also *Verortung* — genug, um das richtige Kit zu bauen und einen Fehlschlag im eigenen Log wiederzufinden.

**Keine Personen.** Keine `userId`, kein Anzeigename, kein „wer hat ausgelöst". Die Felderliste ist geschlossen; `params` steht daneben und ist offen, weil es *was* sagt und nicht *wer*.

Das Instanz-Label ist selbst-deklariert und **keine Autorisierungs-Grundlage** — der Wirt autorisiert über den Token.

Die accessUrl wird auf **unserer** Seite in die Kit-Dateien eingesetzt (der Wirt deklariert im `kit.yaml` unter `render:`, welche Dateien Platzhalter tragen). Würde der Wirt selbst einsetzen, könnte er mit einer anderen Adresse antworten als der benutzten.

---

## 12b. Was im Aktivitäts-Feed landet

Ein Kit ist das Einzige, was **Software** in ein Projekt installiert: Dokumente, Recipes, Tool-Definitionen, Credentials. Ob das passiert ist — und ob **alles** davon passiert ist — muss der Besitzer des Projekts nachschlagen können. Jede Operation schreibt darum eine Zeile in den [Megadodo-Feed](megadodo-system.md).

| Aktion | Ausgang | wann |
|---|---|---|
| `kit.lifecycle` | `success` | installiert, aktualisiert, angewendet |
| `kit.lifecycle` | `incomplete` (**WARN**) | geschrieben, aber etwas zurückgehalten — typisch ein nicht ausgeliefertes Credential (§8.1) |
| `kit.lifecycle` | `failure` (**ERROR**) | Resolve oder Schreiben geworfen |
| `kit.lifecycle` | `success` (**WARN**) | deinstalliert; die Zeile sagt, ob die Artefakte mitgingen |
| `kit.provisioning` | `failure` (**ERROR**) | Host nicht erreichbar oder `provisioning.yaml` unlesbar |

`traceId` ist **eine Operation** — die UI faltet Zeilen danach zu einem Eintrag, eine längerlebige Id würde die ganze Historie eines Kits zu einem einzigen zusammenklappen.

**Emittiert wird in `KitService`**, nicht am Aufrufer: so erzeugen Admin-REST, LLM-Tools, Project-Create und Provisioning dieselben Zeilen — und der eine Pfad, der unbeaufsichtigt läuft, ist nicht der eine, der schweigt. Das ist die Reparatur eines echten Fehlerbilds: das Ergebnis des Installs wurde im Provisioning-Pfad verworfen, wodurch ein unvollständiger Install von einem vollständigen nicht zu unterscheiden war. Das erste Symptom war Tage später ein 401 von dem, was das Kit konfiguriert hat, und die einzige Spur eine Log-Zeile auf dem Pod, der das Projekt gerade besaß.

Drei Abgrenzungen, alle absichtlich: was wegen eines **Document-Locks** übersprungen wurde, ist kein `incomplete` (das ist das Lock bei der Arbeit); **Argument-Fehler** wie „apply plus writeManifest" schreiben nichts (der Aufrufer sieht sie sofort); und `kit.provisioning` bleibt eine **eigene Aktion**, weil sie feuert, bevor ein Kit einen Namen hat.

---

## 13. Offene Punkte

**Kit-Library und Shop.** Der `library`-Source-Typ ist definiert und konfigurierbar, der Loader dafür existiert noch nicht — eine entsprechend konfigurierte Quelle meldet das beim Laden ausdrücklich. Auslieferung, Kauf und Fingerprinting: siehe `planning/kit-shop.md`.

**Kein Kopierschutz.** Kit-Inhalt ist Prompt-Text, der im Klartext ins Modell muss und als Document im Projekt liegt. Kopieren lässt sich nicht verhindern; die Signatur beantwortet Herkunft, nicht Weitergabe. Die Überlegungen dazu stehen in `planning/kit-shop.md` §2.

**Kit-Katalog.** Der tenant-weite Katalog vorkonfigurierter Kits (siehe project-kits-catalog) ist der natürliche Ort, an dem Einträge aus einer Remote-Quelle kämen.

---

## 14. Beispiel: kernel-security

```yaml
# kernel-security/kit.yaml
name: kernel-security
description: Linux Kernel Vulnerability Research
inherits:
  - url: https://github.com/mhus/kits.git
    path: c-development
  - url: https://github.com/mhus/kits.git
    path: security-base
```

```
kernel-security/
  kit.yaml
  documents/
    skills/cve-analysis/SKILL.md
    skills/custom-triage/SKILL.md
    references/kernel-api.md
    references/project-notes.md
    recipes/triage.yaml
  settings/
    ai.alias.default.analyze.yaml      # value: anthropic:claude-opus
```

Nach `install` in Projekt `kvuln`:

```yaml
# _vance/kits/installed/kernel-security-a4f32b.yaml
id: kernel-security-a4f32b
kit:
  name: kernel-security
  description: Linux Kernel Vulnerability Research
origin:
  url: https://github.com/mhus/kits.git
  path: kernel-security
  branch: main
  commit: a4f32b1
  installedAt: 2026-04-30T14:23:00Z
  installedBy: jane@example.com
descriptor:
  inherits:
    - url: https://github.com/mhus/kits.git
      path: c-development
    - url: https://github.com/mhus/kits.git
      path: security-base
artefacts:
  documents:
    - path: skills/cve-analysis/SKILL.md
      hash: sha256:1f0c…
      layer: kernel-security
    - path: recipes/triage.yaml
      hash: sha256:7c31…
      layer: kernel-security
    - path: skills/code-review/SKILL.md
      hash: sha256:8ba2…
      layer: c-development
    - path: skills/threat-modeling/SKILL.md
      hash: sha256:e550…
      layer: security-base
  settings:
    - key: ai.alias.default.analyze
      hash: sha256:44de…
      layer: kernel-security
    - key: format.tabwidth
      hash: sha256:9a17…
      layer: c-development
```

Ein zweites Kit daneben zu installieren ist der Normalfall — es bekommt seinen eigenen Record, und bei kollidierenden Pfaden gewinnt das später installierte (oder das mit höherem `sortIndex`).

Wenn `c-development` in einer späteren Version `skills/code-review/SKILL.md` entfernt: das nächste `update --prune` sieht den Pfad im alten Record mit `layer: c-development`, aber **nicht** mehr im neuen Build-Tree → die Datei wird gelöscht, sofern kein anderes installiertes Kit sie ebenfalls besitzt.

Wer dieses Kit hier weiterentwickeln will, macht das Projekt per **Promote** zur Kit-Quelle. Erst dann entsteht `_vance/kits/manifest.yaml`, und erst dann kann `export` den Top-Layer zurückschreiben — Inherit-Artefakte bleiben bei ihren Kits, referenziert über `kit.yaml#inherits`.
