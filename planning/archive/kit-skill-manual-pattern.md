# Kit-Pattern: Kurze Skills + Manuals on Demand

> Entwurf für ein Kit-Bauprinzip, das das Push-Modell der Skill-Aktivierung
> mit dem Pull-Modell der Manuals kombiniert — orientiert an Claude Code
> (Skill-Listing + Body-on-Invoke), aber bewusst Engine-driven für die
> Aktivierung. Aufbauend auf `specification/public/kits.md`, `specification/public/skills.md`,
> `repos/vance/server/vance-brain/.../skill/SkillPromptComposer.java` und
> dem bestehenden `manual_read` / `manual_list`-Tool-Paar.

## Ziel

Skills sollen **kurz** im System-Prompt landen (≤ ~30 Zeilen) und das
Detailwissen per `manual_read` on demand nachladen. Damit:

- Trigger-Aktivierung kostet nur Token-Bruchteile statt 200-Zeilen-Bodies.
- Mehrere Skills können gleichzeitig aktiv sein, ohne den Kontext zu
  sprengen.
- Manuals sind versioniert wie Skills (eigene Files unter `documents/`)
  und greifen in der Document-Cascade — Inherit, last-layer-wins,
  ohne neuen Persistenzpfad.
- Das tote `ON_DEMAND`-Feld auf `ResolvedSkill.ReferenceDoc` wird
  endlich produktiv — als Hint, nicht als Inline.

Das Pattern ist konsistent mit dem Engine-Push-Skill-Modell:
**Engine entscheidet, dass ein Skill aktiv ist; das Modell entscheidet,
welche Manual-Tiefe es zieht.**

## Status quo

Was bereits steht und nicht angefasst werden muss:

- `SkillLoader` mit Cascade USER → PROJECT → VANCE → RESOURCE
  (`vance-brain/.../skill/SkillLoader.java`).
- `SkillTriggerMatcher` mit Pattern/Keywords + One-Shot-Aktivierung
  (`SkillTriggerMatcher.java`).
- `SkillPromptComposer` baut den `## Active Skills`-Block ans System-Prompt
  (`SkillPromptComposer.java`).
- `manual_read` / `manual_list` walken `recipe.params.manualPaths`
  durch dieselbe Document-Cascade
  (`vance-brain/.../tools/manual/ManualReadTool.java`).
- KitService persistiert `documents/<pfad>` 1:1 in die Cascade
  (`specification/public/kits.md` §2). Skill-Folder, Manual-Files und Recipes
  liegen alle unter `documents/`.
- `process.allowedSkillsOverride` als Recipe-Whitelist und
  `ResolvedSkill.tools` für Tool-Whitelist-Beitrag — beides aktiv.

Was heute fehlt für das Pattern:

1. **`ON_DEMAND`-ReferenceDocs** sind im Composer als no-op markiert
   (`SkillPromptComposer.java:50`).
2. **Skill-eigene `manualPaths`** gibt es nicht — `manualPaths` kommt
   ausschließlich aus dem Recipe. Ein selbst-tragender Skill mit
   eigenen Manuals braucht heute Recipe-Edit.
3. **Convention für kurze Skill-Bodies** ist nicht etabliert; der
   einzige Beispiel-Skill `decision-frame` hat ~40 Zeilen Body inline.

## Big Picture

```
User-Input ──► SkillTriggerMatcher ──► SkillPromptComposer
                  (Java-Regex/             │
                   Keywords matchen)        ▼
                                    ┌──────────────────────────────┐
                                    │  System Prompt (engine + recipe + skills)
                                    │                              │
                                    │  ## Active Skills            │
                                    │  --- Skill: cve-analysis --- │
                                    │  description: …              │
                                    │  promptExtension: ~30 Zeilen │
                                    │  On-demand manuals:          │
                                    │   - cve/triage-workflow      │
                                    │   - cve/ioctl-survey         │
                                    └──────────┬───────────────────┘
                                               ▼
                                       LLM-Turn (Ford / Arthur)
                                               │
                                  Modell ruft  │ manual_read('cve/triage-workflow')
                                               ▼
                                    ┌─────────────────────────┐
                                    │  ManualReadTool         │
                                    │  walks effective        │
                                    │  manualPaths (recipe    │
                                    │  + skill) durch         │
                                    │  Document-Cascade       │
                                    └─────────────────────────┘
```

Der Listing-Block ("On-demand manuals: …") ist das Pendant zu Claudes
`Base directory: <dir>`-Hinweis: er sagt dem Modell, **was** es laden
*kann*, ohne den Inhalt schon zu zahlen.

## Brain-Erweiterungen

Beide klein, beide isoliert. Sie stehen nicht im kritischen Pfad —
ein Kit ohne sie funktioniert auch, nur ist die Recipe-Konfiguration
dann redundanter und der Listing-Hint fehlt.

### 1. Skill-eigene `manualPaths`

**Spec.** Frontmatter-Erweiterung in `SKILL.md`:

```yaml
---
name: cve-analysis
manualPaths:
  - manuals/cve         # relativ zum Document-Root
  - manuals/kernel
---
```

**Datenstruktur.**

```java
// vance-brain/.../skill/ResolvedSkill.java
public record ResolvedSkill(
    …,
    List<String> manualPaths,        // NEW
    …) { … }
```

**Loader.** `SkillLoader` liest `manualPaths` aus dem Frontmatter
(falls absent: leere Liste). Validierung: keine `..`, keine absoluten
Pfade — gleiche Sanitisation wie in `ManualReadTool` schon implementiert.

**Composer.** Neue Methode neben `mergedTools()`:

```java
public List<String> mergedManualPaths(List<ResolvedSkill> skills) {
    // dedup-erhaltend, recipe-Pfade kommen vom Caller separat dazu
}
```

**Caller-Site.** In `Ford.runTurn` (`Ford.java:295-299`) und
`ArthurEngine.runTurn` werden Skill-Manual-Pfade an die effective
`params.manualPaths` für diesen Turn appended, **vor** dem Tool-Invoke.
Konkret: der `ToolInvocationContext` muss diese Pfade tragen
(heute liest `ManualReadTool.invoke` direkt aus dem Recipe — das muss
auf eine Per-Turn-Quelle gehen, oder der Context gewinnt).

**Failure-Modes.**
- Leerer Pfad / ungültige Sanitisation → Skill failed validation,
  Trigger-Aktivierung loggt warn und überspringt diesen Skill (nicht
  der ganze Turn).
- Pfad zeigt auf Document, das nicht existiert → harmloser no-op,
  `manual_list` zeigt nichts, `manual_read` failed mit klarer Message
  (heutiges Verhalten unverändert).

### 2. `ON_DEMAND`-Refs als Manual-Hint im System-Prompt

**Spec.** ON_DEMAND-Refs werden vom Composer **nicht inlined**, aber
als Listing-Block im Skill-Prompt aufgeführt:

```
--- Skill: cve-analysis ---
You are in CVE-analysis mode. …

On-demand references — load via `manual_read`:
- cve/triage-workflow   — full 6-step triage
- cve/ioctl-survey      — call-site identification
- cve/decision-frame    — fix-vs-accept framing
```

**Spec der ReferenceDoc.** Das `title`-Feld enthält den **Manual-Namen**
(also den Pfad, den `manual_read` versteht), nicht eine freie
Display-Bezeichnung. Optional ein `summary:`-Feld in der Frontmatter
für die Kurzbeschreibung rechts vom Bindestrich:

```yaml
referenceDocs:
  - file: manuals/cve/triage-workflow.md
    title: cve/triage-workflow
    loadMode: ON_DEMAND
    summary: full 6-step triage
```

**Composer-Änderung.** `SkillPromptComposer.compose()` (heute Zeilen
46-51):

```java
List<ReferenceDoc> inline = new ArrayList<>();
List<ReferenceDoc> onDemand = new ArrayList<>();
for (var doc : skill.referenceDocs()) {
    (doc.loadMode() == INLINE ? inline : onDemand).add(doc);
}
// inline → wie heute
// onDemand → Listing-Block "On-demand references — load via `manual_read`:"
```

**Was `loadContent` für ON_DEMAND-Refs ist.** Heute lädt der Loader auch
ON_DEMAND-Inhalte komplett (`SkillLoader.parseReferenceDoc`). Das
können wir lazy machen: für ON_DEMAND nur Title + Summary parsen, den
Body erst beim `manual_read` über die Document-Cascade ziehen. Spart
Boot-Memory bei großen Manual-Sammlungen.

**Routing.** `manual_read('cve/triage-workflow')` muss den Pfad finden.
Mechanik wie heute — der Manual-Pfad ist der Pfad zum Document, **mit**
Skill-`manualPaths` aus Erweiterung 1 als zusätzliche Suchpfade.
Konvention: `referenceDocs[].title` ist exakt das Argument, das dann
auch in `manual_read` reingeht.

### Minimaler Pfad ohne Brain-Code-Change

Beide Erweiterungen sind nice-to-have. Falls man **erst** einen Kit
testen will:

- **Statt Skill-`manualPaths`**: Recipe setzt `params.manualPaths`
  einmal auf `[manuals]`, alle Kit-Skills legen ihre Manuals unter
  `documents/manuals/<skillname>/...` ab. Die Cascade tut den Rest.
- **Statt ON_DEMAND-Hint im Composer**: der Skill-Body listet die
  Manuals selbst — exakt das Pattern aus dem Beispiel unten. Dann
  bleibt das `referenceDocs:`-Feld unbenutzt, kein Composer-Patch
  nötig.

Erst wenn das Pattern produktiv ist und der Kit-Style sich stabilisiert,
lohnt der Composer-Patch — er macht das `referenceDocs:`-Feld zum
strukturierten Single-Source-of-Truth für die Listing.

## Kit-Layout-Konvention

Empfohlene Struktur für einen "Claude-style"-Kit:

```
my-kit/
  kit.yaml
  documents/
    skills/
      <skill-name>/
        SKILL.md                       ← kurz, ≤ ~30 Zeilen Body
        # optional: weitere Files für INLINE-Refs (Pflicht-Schemata)
    manuals/
      <skill-name>/
        <topic>.md                     ← detailliert, beliebig lang
        <other-topic>.md
      shared/                          ← skill-übergreifende Manuals
        decision-frame.md
        output-conventions.md
    recipes/
      <name>.yaml                      ← params.manualPaths: [manuals]
                                       ← tools include manual_list, manual_read
  settings/
    ai.alias.default.<purpose>.yaml
```

**Konventionen für SKILL.md** (Convention, nicht enforcement):

- `description:` ≤ 200 chars, action-oriented ("Use when …").
- `promptExtension:` (== Markdown-Body) **≤ ~30 Zeilen**. Was länger
  wird, gehört in ein Manual.
- Body-Struktur empfohlen:
  1. Was ist der Modus / das Ziel.
  2. **On-demand references**: Liste der Manual-Pfade mit 1-Zeilen-Begründung.
  3. **Default-Protokoll** ohne Manual-Load — die zwei, drei Schritte,
     die immer gelten.
  4. **Wann Manual ziehen**: pro Manual ein Triggersatz ("wenn der
     User nach …, lies …").
- INLINE-Refs nur für *Pflicht-Material* (Output-Schema, Hard-Constraints)
  — alles andere ON_DEMAND oder Manual-Pfad.

**Konventionen für Manuals**:

- Klassifikation per Verzeichnis: `manuals/<skill>/...` (skill-eigen)
  vs. `manuals/shared/...` (skill-übergreifend).
- Pfad ist der `manual_read`-Argument: `manual_read('cve/triage-workflow')`
  → liest `manuals/cve/triage-workflow.md` durch die Cascade.
- Manuals dürfen sich gegenseitig referenzieren — der Skill-Body
  listet nur den Einstiegspunkt, das Modell folgt Verweisen über
  weitere `manual_read`-Calls.

**Konventionen für Recipes im Kit**:

- `params.manualPaths` setzen (Default: `[manuals]`).
- `tools:` muss `manual_list` und `manual_read` enthalten — sonst
  bleibt der ganze Pull-Pfad tot.
- Skills, die das Recipe per Default aktivieren will, in
  `params.allowedSkillsOverride` auflisten (Whitelist) — verhindert,
  dass User-Skills versehentlich getriggert werden.

## Beispiel-Kit: `vance-claude-style`

Als ersten Kit, um das Pattern zu validieren. Layout:

```
vance-claude-style/
  kit.yaml
  documents/
    skills/
      decision-frame/   SKILL.md     # bestehender Skill, gekürzt
      cve-analysis/     SKILL.md
      code-review/      SKILL.md
      recipe-author/    SKILL.md
    manuals/
      decision/
        full-protocol.md
        criteria-catalogue.md
      cve/
        triage-workflow.md
        ioctl-survey.md
        kallsyms-cheatsheet.md
      review/
        checklist.md
        common-smells.md
        security-categories.md
      recipe/
        engine-cheatsheet.md
        validator-catalogue.md
        params-reference.md
      shared/
        output-conventions.md
        when-to-stop.md
    recipes/
      analyze.yaml          # Ford + manuals + alle Skills aktiv
      review.yaml           # Ford + nur review-Skill + review-Manuals
  settings/
    # bewusst leer in v1 — Settings sind Provider-spezifisch
```

**`recipes/analyze.yaml` (Skizze):**

```yaml
name: analyze
engine: ford
description: General-purpose analysis with claude-style skill set
params:
  manualPaths: [manuals]
  modelSize: AUTO
tools:
  - manual_list
  - manual_read
  - doc_read
  - web_fetch
  # plus die üblichen
```

**`skills/cve-analysis/SKILL.md` (gekürzt, voller Body ≤ 30 Zeilen):**

```markdown
---
name: cve-analysis
title: CVE Analysis
description: Use when investigating a CVE, vulnerability report or security finding
triggers:
  - type: KEYWORDS
    keywords: [cve, vulnerability, exploit, sicherheitslücke]
manualPaths:
  - manuals/cve
  - manuals/shared
referenceDocs:
  - file: manuals/cve/triage-workflow.md
    title: cve/triage-workflow
    loadMode: ON_DEMAND
    summary: full 6-step CVE triage
  - file: manuals/cve/ioctl-survey.md
    title: cve/ioctl-survey
    loadMode: ON_DEMAND
    summary: kernel call-site identification
tools: [manual_list, manual_read]
---

You are in CVE-analysis mode. Goal: turn a vague vulnerability claim
into a triaged, reproducible finding.

## Default protocol

1. Pin the affected commit / version range.
2. Identify the bug class (UAF, OOB, race, type confusion, …).
3. Decide if you can answer from default knowledge — if not, load a
   manual *before* speculating.

## When to load which manual

- Triage workflow needed → `cve/triage-workflow`.
- Identifying ioctl/syscall call-sites → `cve/ioctl-survey`.
- Symbol resolution / kernel debugging refs → `cve/kallsyms-cheatsheet`.
- Framing fix-vs-accept tradeoff → `shared/decision-frame`.

Don't enumerate manuals to the user. Read silently, answer with the
finding.
```

## Migration / Reihenfolge

User hat die ursprüngliche Reihenfolge (Kit zuerst, Patches später)
umgedreht — Patches zuerst, damit das Kit auf dem echten Pattern
testet, nicht auf einer Krücke.

1. ✅ **Erweiterung 1: Skill-eigene `manualPaths`** —
   `ResolvedSkill.manualPaths` als Frontmatter-Feld; `SkillLoader`
   parst inkl. Sanitisation; `ManualPaths.readFor` mergt
   Recipe-Pfade + aktive Skill-Pfade (Recipe-First, Order-preserving
   Dedup); `ManualReadTool` + `ManualListTool` Constructor um
   `SkillResolver` + `SessionService` erweitert. **Keine Änderung
   an `ToolInvocationContext` nötig** — Skill-Auflösung sitzt im
   Util, nicht im Tool. 2 neue Tests in `ManualReadToolTest`.
2. ✅ **Erweiterung 2: ON_DEMAND-Refs als Listing** —
   `ResolvedSkill.ReferenceDoc` um `summary` erweitert;
   `SkillPromptComposer.compose()` splittet INLINE/ON_DEMAND;
   ON_DEMAND erscheint als „On-demand references — load via
   `manual_read`:" mit Title + optionalem Summary. Kein Body im
   System-Prompt. Neuer `SkillPromptComposerTest` (5 Tests).
3. ✅ **Doku** — `specification/public/skills.md` §2 + Help-File
   `skill-field-docs.md` aktualisiert (`manualPaths`-Eintrag,
   `summary`-Eintrag, ON_DEMAND-Bedeutung neu beschrieben).
4. ✅ **Beispiel-Kit `basic`** unter `repos/vance-kits/kits/basic/`
   — Name vom User: nicht „vance-claude-style", weil wir lernen
   statt kopieren. 4 Skills (`decision-frame`, `stuck`,
   `rubber-duck`, `review-output`), 12 Manuals, ein gemeinsames
   `manuals/shared/when-to-stop.md`. Alle Skills nutzen das
   Pattern: Body ≤ ~70 Zeilen, `manualPaths` zeigt auf Skill-
   eigenen Manual-Folder, Body listet Manuals als Klartext-
   Speisekarte (nicht über `referenceDocs` — das ON_DEMAND-Listing-
   Feature ist verfügbar, dieses Kit nutzt es bewusst nicht).
5. ⏳ **Convention-Doc-Ergänzung** in `specification/public/skills.md` —
   Skill-Body-Pattern als „empfohlen für neue Skills" festschreiben,
   Verweis auf `basic` als Reference-Kit. Nicht enforcement, nur
   Konvention.
6. ⏳ **Kit-Install produktiv testen.** `kit_install` mit
   `file:///…/repos/vance-kits/kits/basic` in ein Test-Projekt;
   in Arthur-Chat ein Trigger-Wort senden („sollte ich…?",
   „stuck", „explain to you", „review"); im Trace prüfen, dass
   Skill aktiviert wurde, `manualPaths` additive sind, und das
   Modell `manual_read` ruft.

Reihenfolge ist non-blocking: jeder Schritt produktiv ohne den nächsten.

## Was NICHT

- **Kein automatisches `manual_list` pre-turn.** Das wäre der
  Claude-Listing-Modus auf Manuals — kostet bei jedem Turn. Stattdessen
  listet der Skill-Body explizit. Wenn das User-Feedback ergibt
  "Modell findet Manuals nicht": gezielt den Skill-Body verbessern,
  nicht das Listing aufbohren.
- **Keine Skill-Auto-Discovery durch das Modell.** Skills bleiben
  Engine-driven (Trigger). Nur Manuals sind modell-driven (Pull).
  Das ist die saubere Trennung — vermeidet, dass das Modell raten muss,
  was es kann.
- **Kein Manual-Caching pro Turn.** `manual_read` ist bisher
  Cascade-Lookup auf Mongo + Classpath. Wenn das je hot-path wird,
  Cache-Layer im `ManualReadTool` einbauen, nicht hier.
- **Keine neue Persistenz.** Manuals sind Documents, fertig. Kein
  Manual-Service, kein Manual-Document-Subtype.
- **Keine UI-Skill-Authoring-Tools jetzt.** Skills + Manuals werden
  via Document-Editor angelegt; ein dedizierter Skill-Editor kommt
  später, wenn das Pattern sich stabilisiert.

## Offene Punkte — was als nächstes anzufassen ist

Damit ein zukünftiger Wiedereinstieg orientiert ist. Geordnet nach
„was bringt am meisten je Zeitaufwand".

### Sofort testbar (keine Code-Änderung)

1. **`basic`-Kit produktiv installieren.** `kit_install` mit
   `file:///path/to/vance-kits/kits/basic`
   in ein Test-Projekt (z.B. `_tenant` oder ein eigenes
   `kit-test-project`). Erwartung: 4 Skills landen unter
   `<project>/skills/<name>/SKILL.md`, 12 Manuals unter
   `<project>/manuals/...`. Manifest unter `_vance/kit-manifest.yaml`.
2. **Trigger-Walk in Arthur.** Pro Skill ein typisches User-Prompt
   senden (Beispiele):
   - decision-frame: „Sollte ich Postgres oder MySQL nehmen?"
   - stuck: „Ich komme nicht weiter mit dem Refactor."
   - rubber-duck: „Lass mich dir mal erklären wie unser Auth-Flow
     funktioniert."
   - review-output: „Schau mal über diese Funktion drüber."

   Pro Walk im Trace prüfen: (a) Skill aktiviert (`activeSkills` auf
   Process), (b) `manualPaths` enthält Skill-Pfade additive, (c)
   das Modell ruft `manual_list` oder `manual_read`, (d) gezogenes
   Manual ist sinnvoll.

### Wenn das Pattern bestätigt

3. **Convention-Doc-Update** `specification/public/skills.md`. Eigener
   Unterabschnitt unter §2 oder §9 zum Body-Stil:
   - Body ≤ ~70 Zeilen Empfehlung.
   - Manuals als Klartext-Speisekarte oder via `loadMode: ON_DEMAND`.
   - Cross-Linking zwischen Manuals erlaubt (siehe `basic`).
   - Output-Line-Konvention pro Manual als verbindliche Empfehlung.
   - Verweis auf `repos/vance-kits/kits/basic` als Reference-Kit.

4. **Lazy ON_DEMAND-Body-Loading.** Heute lädt `SkillLoader.parse­ReferenceDocs`
   den Body **auch für ON_DEMAND** — Verschwendung, denn der Body
   landet nie im Prompt. Bei Skills mit großen Manuals merkbar.
   Lazy-Variante: für ON_DEMAND nur `title` + optional `summary`
   parsen, `content` leer lassen; das Modell zieht via
   `manual_read` über die Document-Cascade. Nicht-zwingend,
   konsequent, ~20 Zeilen im Loader.

### Spätere Kits

5. ✅ **`code-development`-Kit** unter
   `repos/vance-kits/kits/code-development/`, `inherits: basic`.
   Fünf Skills (`code-review`, `debug`, `refactor`, `test-craft`,
   `commit-craft`), 15 Manuals (3 pro Skill), bewusst sprach­
   unabhängig formuliert. Erstes echtes Beispiel für Inherit-
   Mechanik produktiv. Ungetestet bis Kit-Install-Walk (Punkt 1
   oben mit beiden Kits durchziehen).
6. ✅ **`security`-Kit** unter
   `repos/vance-kits/kits/security/`, `inherits:
   code-development`. Vier Skills (`security-review`,
   `threat-modeling`, `secrets-handling`, `incident-response`),
   12 Manuals (3 pro Skill). Erstes 2-Layer-Inherit-Beispiel
   (security → code-development → basic). Defensiv-fokussiert,
   keine offensive Tooling. Ungetestet bis Kit-Install-Walk
   (Punkt 1 oben mit allen drei Kits durchziehen).
7. ✅ **`vance-author`-Kit** unter
   `repos/vance-kits/kits/vance-author/`, `inherits: basic`.
   Zwei Meta-Skills (`recipe-author`, `skill-author`),
   6 Manuals (3 pro Skill). Self-applying: der `skill-author`-
   Skill dokumentiert das Format, das er selbst nutzt. Greift
   auf Brain-Spec zurück (`specification/public/recipes.md`,
   `specification/public/skills.md`, `vance-defaults`) — Manuals
   müssen bei Brain-Changes mit-updaten.
8. ✅ **`writing`-Kit** unter
   `repos/vance-kits/kits/writing/`, `inherits: basic`.
   Erstes Nicht-Software-Domain-Kit. Vier Skills entlang
   der Schreibphasen: `drafting` → `structural-edit` →
   `copy-edit` → `tone-and-voice`. 12 Manuals. Sprachfrei,
   genre-agnostisch (Essay / Report / Marketing / Mail /
   Buchkapitel). Bestätigt: Pattern funktioniert auch
   außerhalb Software-Entwicklung.
9. ✅ **`research`-Kit** unter
   `repos/vance-kits/kits/research/`, `inherits: basic`.
   Vier Skills (`source-evaluation`, `synthesis`,
   `note-taking`, `claim-verification`), 12 Manuals.
   Bewusste Synergie zum writing-Kit: Recherche →
   Synthese → Schreiben. Manuals breit / länger als
   woanders (250-345 Zeilen) — Recherche-Themen tragen
   Tiefe.
10. ✅ **`communication`-Kit** unter
    `repos/vance-kits/kits/communication/`, `inherits:
    basic`. Vier Skills (`difficult-conversation`,
    `feedback-giving`, `feedback-receiving`,
    `written-comms`), 12 Manuals. Vance ist Think-Tool —
    diese Skills helfen vor und nach Gesprächen, ersetzen
    keine Therapie. Synergie zu writing-Kit:
    `written-comms` ergänzt `tone-and-voice` um die
    zwischenmenschliche Schicht.
11. ✅ **`learning`-Kit** unter
    `repos/vance-kits/kits/learning/`, `inherits: basic`.
    Vier Skills (`feynman-method`, `active-recall`,
    `spaced-repetition-design`, `reading-strategies`), 12
    Manuals. Synergie zu rubber-duck (basic): Erklären-
    Technik ist der Kern beider. Synergie zu research
    (note-taking): überlappende Lern-Werkzeuge aus
    parallelen Sichten.
12. ✅ **`finance-thinking`-Kit** unter
    `repos/vance-kits/kits/finance-thinking/`,
    `inherits: basic`. Vier Skills (`budget-design`,
    `financial-decision`, `debt-and-credit`,
    `investment-thinking`), 12 Manuals. Strikte
    "no-financial-advice"-Hard-Rules; alle Skill-Bodies
    + Manuals direkten Vance-User für substantielle
    Entscheidungen zu fee-only-fiduciary-advisor / tax
    professional. Krisensignale (debt überwältigend,
    payday-loan-zyklus) werden zu non-profit credit
    counselling redirected.
13. ✅ **`legal-thinking`-Kit** unter
    `repos/vance-kits/kits/legal-thinking/`, `inherits:
    basic`. Vier Skills (`contract-reading`,
    `tos-and-policy-parsing`, `dispute-framing`,
    `legal-question-routing`), 12 Manuals. Strikte
    "no-legal-advice"-Hard-Rules; aktive Verfahren /
    Strafrecht / familien-Litigation triggern sofortige
    "stop, attorney now"-Direktive. Free / low-cost
    legal help (legal aid, public defender, bar
    referral) wird genannt — Kostenargument soll keine
    Barriere sein.
14. **Weitere Nicht-Software-Kits** (offen): `wellbeing`
    (mit no-medical-advice-Disclaimers); Spezial-Domains
    (`creative-writing`, `leadership`, `negotiation`).
15. **Weitere Software-Domain-Kits** (offen):
    `cve-analysis`, `data-investigation`. Sprach-
    Spezifika weiter aufgeschoben.

### Optional / nice-to-have

7. **Skill-Body-Lint im KitService.** Beim `kit_install`/`update`
   eine Warning (kein Fail) loggen, wenn ein Skill einen
   `promptExtension` > 100 Zeilen hat. Fünf Zeilen Code im
   `KitInstaller`. Hilft Kit-Authoren, das Pattern einzuhalten,
   ohne es zu erzwingen.
8. **`manual_list`-Verbesserung**: heute zeigt das Tool Files aus
   allen Pfaden gemerged mit „first-wins-per-stem". Beim
   `basic`-Kit kollidiert das mit Arthur's `manuals/`-Default
   (alle decision-Manuals tauchen einmal als `decision/full-protocol`
   und einmal als `full-protocol` auf). Cleaner: pro Folder
   gruppieren, im Output nach Folder kategorisieren. Klein, aber
   spürbar in der UX.
9. **Cross-Skill-Manual-Refs.** Mehrere Skills könnten dieselben
   Manuals nutzen (z.B. `when-to-stop` gibt's bereits in
   `manuals/shared`). Heute funktioniert das, weil beide Skills
   `manuals/shared` in `manualPaths` listen. Falls das später
   ausarten sollte: ein dediziertes „shared-manual"-Konzept im
   Skill-Schema. Aktuell nicht nötig.

### Was wir absichtlich NICHT mehr brauchen

(zur Klarstellung — die folgenden Punkte aus dem ursprünglichen
„Voraussetzungen"-Block sind erledigt oder verworfen)

- ~~`ToolInvocationContext` um Per-Turn-`manualPaths` erweitern~~ —
  obsolet. Skill-Auflösung sitzt jetzt in `ManualPaths`, der Tool-
  Context bleibt unangefasst.
- ~~Sanitisation der Skill-`manualPaths`~~ — erledigt im
  `SkillLoader.parseManualPaths` (kein `..`, kein leading `/`,
  Backslash-Normalisierung). Tests decken das implizit ab.

## Tagline

Das Pattern macht das Skill-System zu dem, was Claude in der Architektur
ist — "kuratierte Speisekarte + on-demand Tiefe" — bleibt aber
konsistent mit Vance' Engine-Schichtung: **Skills sind Engine-getriggert
(Push), Manuals sind Modell-getriggert (Pull).** Die Brücke zwischen
beiden ist der Skill-Body, der die Manuals als Speisekarte enthält.
Kits transportieren beides als ein Bündel — file-per-entity,
last-layer-wins, ohne neue Persistenzregeln.
