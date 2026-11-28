# Skill-Aktivierungs-Level, Agent-Advertising und Benjy-Stage-Skills

> Grundlagen: Design entschieden 2026-09-16 (Session „skills erweitern, z.B. Benjy-Engine"); Review am Code 2026-10-12 eingearbeitet, alle offenen Punkte entschieden — u.a. bewusster Breaking Change beim Default, `pinned` gestrichen, Stage-Skills im Benjy-Recipe.
> **Status:** Design entschieden; **Server-Umsetzung der Phasen A–E gebaut (2026-10-16, `./wb build` grün)** — Spawner-Fix, Mode-Datenmodell mit Agent-Gate + Trigger-Filter, Advertising in Ford/Frankie/Arthur/Eddie, LightLlm-Skill-Funnel, Benjy-Stage-Skills + Hub-Vererbung, Migration (`design-blueprint`, Manuals). **Noch offen:** Spec-Pflege (skills.md §2/§4/§5/§6, light-llm-service.md, benjy-engine.md §4) und der `@Tag("llm")`-E2E-Test (Arthur aktiviert eine `agent`-Skill ohne `how_do_i`) — eigene Folgerunde.
> **v2 entschieden und umgesetzt 2026-10-13 (§7):** Das Recipe sagt, welche Skills bei ihm *relevant* sind (Selektor `relevantSkills`, ersetzt `advertisedSkills`); die Skill sagt, auf welcher Stufe sie dann erscheint. Neue unterste Stufe `hidden` (`hidden` → `manual` → `trigger` → `agent`), `agent` schaltet Wort-Trigger ab. Wo §1–§6 etwas anderes sagen, gilt §7.
> **Nachtrag 2026-10-12 (§3.9):** Agent-Gate entfernt (Modus = Angebot, kein Recht), aktive Skills fallen aus „Available skills“ statt markiert zu werden, Recipe-`advertisedSkills` mit `@label`-Selektion. Wo §3.1–§3.3 und §4 etwas anderes sagen, gilt §3.9.
>
> **§3.5-Oberflächen gebaut (2026-10-16, Folgerunde):** REST `POST /brain/{tenant}/skills/{name}/activation` (`SkillModeController`, `SkillActivationService.setMode` — Merge-Write ins Override-Doc, F1-Enforcement am Document-Source, unbekannte Skill-Name = 400), foot `/skill mode <name> <mode> [scope]` (reserviertes Subcommand-Wort neben `list`/`clear`), Web-UI `/skill mode`-Parsing in `skillCommand.ts` (REST via `brainFetch`, beide Composer-Hosts mit projectId) **plus** Mode-Dropdown im Skill-Panel-Detail-Modal (schreibt den USER-Tier-Override). Neues DTO-Set `SkillModeRequest/Response/Scope` (@GenerateTypeScript, Barrel hand-ergänzt).
> **Betrifft (geplant):** `vance-brain/.../skill/` (Advertising, Mode-Auflösung), `vance-brain/.../ai/light/` (Skill-Komposition in LightLlm), `vance-brain/.../benjy/` (Stage-Funnel, Spawner-Fix), `vance-brain/.../magrathea/` (Spawner-Fix `AgentTaskExecutor`), `vance-api` (DTOs, Mode-Request), Web-UI Skill-Panel, foot `/skill`, `vance-addon-brain-designer` (Migration `design-blueprint` + Manual).
> **Spec-Ziele bei Umsetzung:** `specification/public/skills.md` (Mode + Advertising + Override-Doc), `specification/public/light-llm-service.md` (Skill-Komposition), `specification/public/benjy-engine.md` (Stage-Anbindung).
> **Vorgänger:** `planning/archive/skill-spawn-target.md` (`run:`-Achse), `planning/archive/skill-arguments-and-shot-prompt.md` (`lifecycle`/`arguments`), `planning/archive/benjy-engine.md` (Stage-Modell).

---

## 0. Auslöser

Zwei Beobachtungen aus einer Session:

1. **„Wie wird diese Skill aktiviert?" kann niemand auf einen Blick beantworten.** Die Antwort ist heute über das Schema verstreut: `triggers:` vorhanden/leer, `enabled:`, Recipe-Whitelists, prozessbezogener Aktiv-Zustand — und für den Agenten existiert überhaupt kein Push-Kanal. Der Agent erfährt Skills nur, wenn er *von sich aus* `how_do_i` ruft (`skill_activate` hat eine statische Tool-Beschreibung: „Use how_do_i to discover what exists"). Die Spec verspricht für `description` zwar „(c) Arthur in der Skill-Auswahl-Beschreibung gegeben" — **nie eingelöst**: keine Engine listet verfügbare Skills im Turn-Kontext.
2. **Benjy hat keinen Skill-Funnel, obwohl Benjy ein Multi-LLM-System ist.** Der Wunsch: Skills sollen je nach LLM-Schritt (interpret / route / evaluate / reflect / doing) unterschiedlich nutzen können — z.B. eine Review-Methodik in der Evaluate-Stage, eine Domain-Checkliste im Doer.

Beides läuft auf dieselbe strukturelle Erweiterung hinaus: **eine Markierung pro Skill, die sagt, an welche Aktivierungs-Oberfläche sie angeboten wird** — im Chat-Turn als Advertising-Karte, in einer Benjy-Stage als Kompositions-Kandidat.

---

## 1. Ist-Stand (Recherche, verifiziert am Code)

### 1.1 Wie Skills heute wirken

- Turn-Wirkung über `SkillTurnSupport` (`vance-brain/.../skill/`; `TrillianWorkerEngine` nutzt `SkillPromptComposer` direkt): Prompt-Sektion („## Active Skills", eigene System-Message für Prompt-Cache-Stabilität), Tool-Union (nur additiv), Komposition über `SkillPromptComposer`.
- Skill-fähige Engines: **Ford, Frankie, Arthur, Eddie** (+ Nutrimat). Benjy **nicht** — `vance-brain/.../benjy/` referenziert keine Skill-Klasse: kein `SkillTurnSupport`, kein `SkillTriggerMatcher`.
- Aktivierungspfade: Auto-Trigger (`SkillTriggerMatcher`, matcht **nur User-Text**), `/skill` (User), `skill_activate`/`skill_fire`/`skill_clear` (Agent), Recipe-`defaultActiveSkills`/`allowedSkills`.
- `tags:` sind laut Spec **Discovery-Hints**, `category:` „reine Anzeige-Metadaten — Aktivierungs-, Trigger- und Tool-Logik lesen das Feld nie". Einziger Präzedenzfall für Tag-Konsum: `DesignerSkillService` filtert Tag `design` — bewusst nur ein **Listing-Filter**, kein Verhalten.
- Agent-Discovery: Pull-only über `how_do_i` → `DiscoveryService` → gecachter Quell-Katalog (`SourceCatalogBuilder`, Karten mit Name/Title/Description/Trigger-Keywords, Skills passieren den `CatalogFilter` immer).

### 1.2 Benjys LLM-Schritte und ihr Prompt-Material heute

| Schritt | Mechanik | System-Prompt heute |
|---|---|---|
| Interpret / Route / Evaluate / Reflect | LightLm-Single-Shot, interne Recipes `benjy-interpret/-route/-evaluate/-reflect` (`internal: true`) | **nur** `promptPrefix` des Recipes (`LightLlmServiceImpl.renderSystemPrompt`) — keine Skills, keine Manuals, kein Tool-Loop |
| Doing (ein Item) | frischer Ford-Doer-Spawn (`benjy-do-coding` / `benjy-do-research`) via `BenjyWorkerSpawner` | Ford-Prompt + Recipe-Prefix + Skill-Sektion (Ford ist skill-fähig) |
| Check | mechanisch (`exec_run`), kein LLM | n/a |

### 1.3 Drei konkrete Lücken

1. **Benjy ist skill-blind.** Aktiviert jemand auf einem Benjy-Prozess einen Skill (`/skill` oder Recipe-Default), persistiert er in `process.activeSkills` — **kein Turn liest ihn je**. Auto-Trigger feuert nicht.
2. **Controller-Stufen haben keinen Skill-Funnel.** `LightLlmRequest` trägt `tenantId`/`projectId`, aber **kein `userId`** — die Skill-Cascade bräuchte das für die USER-Stufe (System-Spawns übergeben null; hier genauso).
3. **`BenjyWorkerSpawner` verwirft Recipe-Skill-Config (bug-artig).** Er ruft den *Mid*-`ThinkProcessService.create`-Overload — `applied.defaultActiveSkills()`/`applied.allowedSkills()` werden **nicht** durchgereicht (→ intern `null`). Zum Vergleich: `SpawnActionExecutor` (`process_spawn`) und `ZaphodEngine`/`SlartibartfastEngine` reichen beide durch. Wer heute in `benjy-do-coding` ein `defaultActiveSkills: [x]` schreibt, bekommt es nie zu sehen. **Dasselbe gilt für `AgentTaskExecutor`** (Magrathea `agent_task`, `brain/magrathea/`) — dieselbe Mid-Overload-Lücke. Beide Spawner verwerfen über den 14-Parameter-Overload außerdem `promptOverrideAppend`, `dataRelayCorrection` und `connectionProfile` (`SpawnActionExecutor` reicht alle durch) — der Fix stellt auf den vollen Overload um und nimmt diese Felder mit.

---

## 2. Kernidee in einem Satz

Jede Skill bekommt einen **Aktivierungs-Modus** (`manual` ⊂ `trigger` ⊂ `agent`), der deklariert, über welche Kanäle sie aktiviert bzw. dem Agenten angeboten wird; Benjys Controller-Stages bekommen Skills **bewusst per Recipe** (`features.<stage>.skills`), unabhängig vom Modus.

---

## 3. Mit dem User abgestimmte Entscheidungen


### 3.1 Zwei Achsen, kein Enum über Zustand (entschieden)

Die vier in der Diskussion entstandenen „Level" falten sich in **zwei Achsen** auf. Das ursprünglich vierte Level `pinned` („immer aktiv") ist gestrichen (§3.8): Es ist Aktiv-Zustand, der per Konfiguration erzwungen wird, also genau die Vermischung, die diese Trennung vermeiden soll.

**Achse A — Aktivierungs-Modus (Konfiguration, pro Skill + Scope), monoton geordnet `manual` ⊂ `trigger` ⊂ `agent`:**

| Modus | Bedeutung | User-Geste | Agent | Trigger |
|---|---|---|---|---|
| `manual` | nur bewusste Aktivierung durch den User | ja (`/skill`, Recipe-Default) | **nein** — kein Advertising, `skill_activate`/`skill_fire` verweigern mit klarem Fehler | aus |
| `trigger` | Wort-Aktivierung + bewusst | ja | `skill_activate` erlaubt, **kein** Advertising | **an** (`triggers:`-Block liefert die Muster) |
| `agent` | wird im Kontext beworben, LLM entscheidet | ja | ja — Advertising-Karte, `skill_activate` erlaubt | **an, falls `triggers:` vorhanden** — sonst aus |

`enabled: false` bleibt als **harter Kill-Switch** (das „Level 0") davon unberührt.

**Achse B — Aktiv-Zustand (existiert bereits):** `ActiveSkillRef` auf dem Prozess, Badge im Panel, `fromRecipe`, sticky/oneShot. **Nicht** in die Mode-Aufzählung mischen — „ist aktiv" ist Zustand, nicht Konfiguration. Der Trigger-Matcher überspringt aktive Skills weiterhin; Advertising listet sie markiert (§3.2).

**Warum Modi und kein Kombinationsfeld — und warum `agent` die Trigger behält:** Trigger (deterministisch, billig) und Advertising (deckt Fuzzy-Fälle ab) schließen sich funktional nicht aus. Statt einer Kombination, die niemand versteht, ist die Ordnung monoton: jede Stufe kann alles, was die vorige kann, plus eine Oberfläche mehr. Damit lassen sich die gebündelten Skills (`code-review`, `decision-frame`, beide mit `triggers:`) bewerben, ohne ihre Trigger zu verlieren, und UI/Befehl behalten **drei diskrete Werte**.

### 3.2 Advertising — Karte statt Pull (entschieden)

Skills mit Modus `agent` schieben **Name + Title + Description** (je eine Karte, **kein Body**) in den Turn-Kontext, damit das LLM gezielt `skill_activate` rufen kann.

- **Wohin:** eigene System-Prompt-Sektion „## Available skills", nach dem Vorbild der Active-Skills-Sektion (`ArthurEngine.buildPromptMessages`, eigene System-Message), **direkt hinter** der Active-Skills-Sektion. Stabile Sortierung (Name), damit gleiche Skill-Mengen byte-identisch rendern.
- **Cache-Realismus:** Eine eigene Message schützt nur den Prefix *davor* — liegt die Sektion vor der Chat-History, kostet jede Änderung trotzdem den History-Cache. Deshalb steht sie neben der Active-Sektion (beide ändern sich gemeinsam, ein Cache-Bruch statt zwei), und aktive Skills werden **nicht herausgefiltert, sondern markiert** (`(active)`), damit eine Aktivierung die Advertising-Sektion nicht zusätzlich umwirft.
- **Wohin nicht:** dynamische Tool-Beschreibung von `skill_activate`. Tool-Beschreibungen sind statische Bean-Methoden, und die sichtbare Menge hängt am Scope (Cascade + Whitelist) — falscher Ort. Der statische Beschreibungstext von `skill_activate`/`skill_fire` wird minimal angepasst: „Skills you may activate are listed under 'Available skills' in your context; how_do_i finds the rest." Keine Namen ins Schema.
- **Gates** (alle mit Präzedenz im Trigger-Pfad): `enabled` + Cascade-Dedup wie `listAvailable`, Filter durch `allowedSkillsOverride` (sonst wäre Advertising eine Umgehung des Recipe-Locks).
- **Format:** `description` ist ohnehin als „eine Zeile" spez'd — die Karte existiert als Datenstruktur schon (`ResolvedSkill`).
- **Kosten:** heute 2 gebündelte Skills (`code-review`, `decision-frame`) + `design-blueprint` aus dem Designer-Addon; der Modus schneidet Tenant-/Project-/User-Skills auf die beworbenen herunter. Trotzdem ein Cap (`maxAdvertisedSkills`): bei Überschreitung werden die ersten N nach Namens-Sortierung gezeigt, die Sektion endet mit „+M more — use how_do_i", plus Log-Zeile. Nie still abschneiden.
- **Wertvollster Fall:** Skills **ohne** `triggers:` (wie `design-blueprint`). Der Auto-Trigger ignoriert sie, der User kennt sie, der Agent nicht. Advertising schließt genau diese Lücke — die Skill muss dafür explizit `activation: agent` tragen, weil der Ableitungs-Default für trigger-lose Skills `manual` ist (§3.4).
- **Nur Engines mit Tool-Loop.** Single-Shot-Flächen (LightLlm, Nutrimat-Judge u.ä.) bekommen in v1 kein Advertising — dort kann das LLM `skill_activate` nicht rufen. Die Kompositions-Variante (§3.6) gilt nur für Benjy-Stages; weitere Single-Shot-Flächen erst bei konkretem Bedarf.

### 3.3 `manual` schließt den Agenten aus (entschieden)

Heute kann der Agent jede enablede (whitelist-gescheite) Skill aktivieren; ein User, der das nicht will, hat keine Handhabe. `manual` = „nur ich als User entscheide das": kein Advertising, `skill_activate` → ehrliche Fehlermeldung („not agent-activatable, mode is manual"). `skill_fire` folgt derselben Grenze.

**Abgrenzung zu `activatedBy` (skills.md §15):** Dieser offene Punkt betrifft `skill_clear` — der Agent räumt user-aktivierte Skills ab. `manual` regelt nur das *Aktivieren* und löst §15 **nicht**. Der Punkt bleibt in der Spec offen und ist nicht Teil dieses Plans.

### 3.4 Markierung als Feld, Speicherort Frontmatter + Override-Config-Doc (entschieden)

- **Feld, kein reservierter Tag.** `tags:` bleiben dokumentierte Non-Semantik („Discovery-Hints", aktiv so beschrieben in `CatalogFilter` und `SkillCategoriesService`). Verhalten, das still von einem Hint abhängt, wächst langsam. Die Markierung ist ein explizites Feld; die *Stage*-Selektion für Benjy lebt im Benjy-Recipe (§3.6), nicht am Skill.
- **Autor-Default im Frontmatter:** `activation: manual | trigger | agent`. **Ableitung bei fehlendem Feld:** `triggers:` vorhanden → `trigger`, sonst → `manual`.
- **Bewusster Breaking Change (entschieden 2026-10-12):** Heute darf der Agent jede enablede Skill per `skill_activate` aktivieren. Mit der Ableitung werden trigger-lose Skills `manual` und damit für den Agenten gesperrt. Das ist gewollt (keine stille Magie ohne Autor-Entscheidung) und braucht eine Migration im selben Schritt:
  - `design-blueprint` (Designer-Addon) bekommt `activation: agent` — `app-designer.md` §„Design skills" fordert den Agenten heute ausdrücklich zu `skill_activate` auf; Text auf das Advertising umstellen, Satz „without triggers, so it only runs when called explicitly" korrigieren.
  - `skill-authoring.md` (Manual) erklärt `activation:`, die Ordnung und den Default.
  - Betroffene Tests: `SkillActivateToolTest`, `SkillFireToolTest`, `SkillSteerProcessorFireTest` (nutzen `design-blueprint`/trigger-lose Fixtures), `BundledSkillResourceTest` im Designer-Addon.
  - Tenant-/Project-/User-Skills ohne `triggers:` verlieren den Agenten-Zugriff, bis jemand `activation: agent` setzt oder per Override-Doc umstellt — in den Release-Notes nennen.
- **Per-Scope-Override als Config-Doc:** `_vance/config/skill_activation.yaml` (Unterstrich wie die Präzedenz `_vance/config/skill_categories.yaml`) — Map `name → mode` in `_tenant`, Projekt und `_user_<login>`, angewandt *nach* der Skill-Auflösung. **Merge pro Eintrag** (entschieden 2026-10-12): pro Skill gewinnt der innerste Eintrag (user → project → tenant); ein Doc mit einer Zeile überstimmt nur diese eine Skill. Bewusst anders als Skill-Cascade und Kategorien-Doc (ganzes Dokument, erster Treffer) — diese Datei ist eine Liste unabhängiger Einzelentscheidungen.
- **Cache:** geparster Inhalt pro Tier-Dokument (`tenant`, `project`), Merge pro Aufruf im Speicher. Invalidierung über `RoutedDocumentChangedEvent` (`SkillActivationDocumentListener`), 60 s TTL als Netz für Pods, die der Router nicht benachrichtigt (specification/document-change-events.md).
- **Schreibpfad strikt:** ein kaputtes bestehendes Override-Doc wird nicht überschrieben (der Rewrite würde seine Einträge verwerfen); die Antwort nennt den *effektiven* Eintrag — überstimmt ein innerer Tier den geschriebenen, sagt sie das.
- **Warum kein SKILL.md-Edit im User-Layer:** die Cascade ist ganzes-Dokument, erstes-Treffer-gewinnt. Wer nur den Mode eines Project-Skills ändern will, müsste sonst die komplette SKILL.md in seinen User-Layer forken — und ab dann Updates der Original-Skill verpassen. Feld-Level-Overrides brauchen das separate Doc.
- **Beide Richtungen erlaubt:** Downgrade (weniger Magie) immer sicher; Upgrade (z.B. User wirbt eine Project-Skill dem Agenten an) ebenfalls — der User-Layer gewinnt, es ist sein Scope. Skills kommen ohnehin aus der vertrauten Cascade; Advertising ist keine Trust-Erhöhung („self-configuration, not access", wie es `SkillActivateTool` heute schon begründet).
- **Wirkung zur Laufzeit:** Ein Mode-Wechsel wirkt ab dem nächsten Turn (Compose-Zeit) auf Advertising, Agent-Gate und Trigger — auch in laufenden Prozessen. Bereits aktive Skills bleiben aktiv (Achse B wird durch einen Mode-Wechsel nicht angefasst).

### 3.5 UI und Commands (entschieden)

- **foot:** `/skill mode <name> manual|trigger|agent`; `/skill list` zeigt die Mode-Spalte.
- **Web-UI Skill-Panel:** Mode-Dropdown pro Skill im Detail-View; die bestehenden ▶/✕-Controls bleiben (die steuern Achse B). Mode-Badge zusätzlich zur Aktiv-Markierung.
- **WS/REST:** eigener `SkillModeRequest { skillName, mode, scope }`, **nicht** `SET_MODE` in `ProcessSkillRequest` — der Mode ist Scope-Konfiguration ohne Prozessbezug, `ProcessSkillRequest.processName` ist dort Pflicht. Der Handler schreibt das Override-Doc über den zuständigen Service. Scope = wo der Caller schreiben darf: User-Layer immer, Project/Tenant nur mit Schreibrecht — Document-ACL entscheidet, wie überall.
- **DTOs:** Mode auf `SkillSummaryDto` ergänzen (effektiver Wert + Quelle: Frontmatter/abgeleitet/Override-Scope); generierte TS-Typen laufen über `@GenerateTypeScript` mit.

### 3.6 Benjy: Stage-Skills im Benjy-Recipe + Spawner-Fix (entschieden)

Kein neues Stage-Binding-Feld am Skill (`stages:`-Frontmatter verworfen: koppelt Skill-Autoren an Engine-Interna, widerspricht der Orthogonalität). Die Auswahl liegt **im Benjy-Recipe pro Stage**, nicht in den geteilten internen Profilen:

1. **LightLlm bekommt einen Skill-Funnel:** `LightLlmRequest` erhält `userId` (nullable, System-Spawns übergeben null wie überall) und eine Liste `skills` (Namen). `LightLlmServiceImpl` löst sie über die Cascade auf und komponiert neben `promptPrefix` eine Skill-Sektion via `SkillPromptComposer`. Die internen Profile (`benjy-interpret` usw.) bleiben unverändert und skill-frei.
2. **`features.<stage>.skills: [...]` im Benjy-Recipe**, neben dem existierenden `features.<stage>.recipe` (`benjy.yaml`), validiert über `BenjyFeatureConfig`. Grund: die internen Profile werden von allen Varianten geteilt (`benjy`, `benjy-coding`, `benjy-research`, `benjy-batch` referenzieren alle `benjy-interpret` usw.) — eine Skill nur für die Evaluate-Stage von `benjy-coding` müsste sonst das interne Profil für den ganzen Scope überschreiben. Cascade/Project-Override des Benjy-Recipes gelten unverändert. Selektor: Skill-Namen (keine Tag-Selektoren, §3.4).
3. **Spawner-Lücke fixen:** `BenjyWorkerSpawner` und `AgentTaskExecutor` (Magrathea) auf den vollen `create`-Overload (§1.3.3). Danach kann `benjy-do-coding` selbst Skills per Recipe-Default mitgeben.
4. **Modell-View für die Stufen:** In Tool-Loop-Engines ist ein `agent`-Skill eine Advertising-Karte (→ `skill_activate`); in einer Benjy-Stage ist ein konfigurierter Skill ein **Kompositions-Kandidat** — Body + INLINE-Reference-Docs wandern in den LightLlm-System-Prompt, **nicht** als Karte, weil der Stage-Call keinen Tool-Loop hat. Der Aktivierungs-Modus spielt für Stage-Skills keine Rolle: die Auswahl ist eine bewusste Recipe-Entscheidung, wie `defaultActiveSkills`.
5. **Aktive Skills auf dem Benjy-Hub-Prozess** (§1.3.1): werden an jeden Doer-Spawn weitergereicht (zusätzlich zu den `defaultActiveSkills` des Doer-Recipes, gefiltert durch dessen `allowedSkills`), wirken aber **nicht** in den Controller-Stages. Begründung: Wer `/skill typescript-style` auf einem Benjy-Lauf setzt, meint die Arbeit, nicht das Routing; die Stages bleiben über §3.6.2 deterministisch konfiguriert. Ein durch die Doer-Whitelist verworfener Skill erzeugt eine sichtbare Meldung im Benjy-Journal, keinen stillen Drop. Geerbte Skills landen im Doer als normale Aktivierungen (`fromRecipe=false`, Args übernommen) — das Doer-Recipe hat sie nicht verlangt, ein `locked`-Recipe darf sie also nicht festnageln.

**Was von einem Skill in einer Stage überhaupt wirkt** (fail-fast am Load, nicht still):
- ✅ Body (promptExtension) + INLINE-Reference-Docs — via `SkillPromptComposer`
- ❌ `tools:` — kein Tool-Loop in LightLlm
- ❌ `manualPaths:` / `ON_DEMAND`-Docs — kein `manual_read`-Tool verfügbar
- ❌ `activate:`/`deactivate:`/`run:` — Control-Plane einer Lane, die es im Single-Shot nicht gibt

Deshalb gilt für `features.<stage>.skills` dieselbe Validierungsstrenge wie für `BenjyFeatureConfig` heute: ein Stage-Skill mit `ON_DEMAND`-Docs oder Tools-only-Wert ist ein Fehler mit klarer Meldung, kein stiller No-op. Geprüft wird **einmal beim Start** des Benjy-Prozesses gegen dessen Scope (`SingleShotSkillComposer`, dieselbe Prüfung, die LightLlm pro Call macht) — ein Fehler parkt den Lauf BLOCKED mit Diagnose, bevor der erste Controller-Call läuft. Stage-Skills außerhalb der `allowedSkills`-Whitelist werden beim Start einmal ins Journal geschrieben und danach pro Call gefiltert.

### 3.7 Whitelist und Kosten bleiben scharf (entschieden)

- Stage-Skills respektieren die `allowedSkills`-Whitelist des Benjy-Prozesses (`allowedSkillsOverride`) — sonst entstünde eine Umgehung des Recipe-Locks.
- Route läuft auf dem kleinsten Modell der Kette: Jeder Controller-Call zahlt die Body-Kosten konfigurierter Stage-Skills mit. Bounded-Bodies sind Authoring-Pflicht (Manual-Ergänzung), die Stage-Selektion bleibt bewusst klein.
- Sticky-vs-Single-Shot: Skills in LightLlm-Stufen haben kein „pro Turn"-Rendering wie bei Ford; Compose-Zeit ist der Call. `args`-Binding entfällt dort (kein Aktivierungspfad mit Argumenten).

### 3.8 `pinned` gestrichen (entschieden 2026-10-12)

„Immer aktiv" war als vierter Modus geplant und fällt aus v1:
- Es ist Aktiv-Zustand per Konfiguration — die Vermischung, die §3.1 vermeidet.
- Es überlappt mit `defaultActiveSkills`; mit „laufende Prozesse unangetastet" wäre es faktisch ein Spawn-Snapshot, also „`defaultActiveSkills` pro User".
- Es bräuchte eigene Regeln gegen `allowedSkills`/`locked=true` und Load-Fehler für `lifecycle: shot` und `run: target: spawn`.

Falls „immer aktiv" später gebraucht wird: als User-Default-Skills-Liste im Settings-/Config-Pfad, nicht als Mode.

### 3.9 Label-Selektion `@label` — Recipes wählen, was angeboten wird (entschieden 2026-10-12)

Recipes sollen Skill-Gruppen statt Namen wählen können — das Pendant zu Tool-Pool-Selektoren wie `client_*`. Ein Recipe-Autor kennt beim Schreiben nicht alle Skills; die Skill sagt mit einem Tag „ich kann zu `coding` beitragen“. **Das Label entscheidet nur, ob eine Skill in der Liste „Available skills“ im Kontext steht — nie, ob sie aktiv ist.** Aktiviert wird ausschließlich durch den User (`/skill`), das Modell (`skill_activate`), einen Trigger oder ein benanntes `defaultActiveSkills`.

Entscheidungen:
- Neues Recipe-Feld **`advertisedSkills`** (exakte Namen oder `@label`). `defaultActiveSkills` und Benjy-Stage-Skills nehmen **nur exakte Namen** — ein `@label` dort ist ein Parse-/Config-Fehler. Eine erste Umsetzung hatte Labels in `defaultActiveSkills` eingebaut (= automatische Aktivierung aller getaggten Skills, jeder `benjy-do-coding`-Doer lief dadurch im „code-review mode“); zurückgebaut.
- Auswertung **pro Turn** in `SkillTurnSupport.advertiseSection`: Recipe des Prozesses auflösen (wie der Tool-Filter pro Turn), Selektoren per `SkillLabelSelector.selects` gegen `listAvailable` matchen. Neu getaggte Skills erscheinen ohne Respawn; ein nicht auflösendes Recipe ergibt eine leere Auswahl (nie ein Turn-Fehler).
- Liste = Vereinigung aus `activation: agent` **und** Recipe-Auswahl. Gates: `enabled`, nicht aktiv, `allowedSkills`-Whitelist. **Aktive Skills fallen aus der Liste** (ersetzt die frühere `*(active)*`-Markierung aus §3.2).
- Format: `## Available skills — activate with the skill_activate tool`, darunter `- <name>: <description>` (Title, wenn die Description fehlt). Cap + „+M more — use how_do_i“ bleiben.
- **Kein Agent-Gate mehr:** der Modus regelt nur, *wo* eine Skill angeboten wird, nicht wer sie aktivieren darf. `skill_activate`/`skill_fire` aktivieren jede enabled Skill (auch `manual`, z.B. per `how_do_i` gefunden); `SkillNotAgentActivatableException` entfällt. Gesperrt sind nur `disabled` und Skills außerhalb von `allowedSkills`. Ersetzt die Gate-Entscheidung aus §3.1/§3.3.
- `allowedSkills` bleibt namens-basiert. Leere Gruppe ist kein Fehler. Der Parse prüft nur die Form („@" ohne Label).
- **Notations-Kollision mit Tool-Labels:** `@label` existiert für Tool-Selektoren (`allowedTools*`). Trennung ist **feldbasiert**; `RecipeLabelSelectorTest` (vance-brain-all1) sammelt nur Werte von `allowedTools*`-Keys.

Specs: skills.md §4e/§4g/§7/§7e, §2 (`tags`-Zeile), recipes.md (`advertisedSkills`, `defaultActiveSkills`), benjy-engine.md §4; Manual skill-authoring.md.

**Bundled Content:**
- `benjy-do-coding` setzt `advertisedSkills: ["@coding"]` — jeder Doer bekommt die Coding-Skills angeboten und aktiviert selbst, was zum Item passt.
- `code-review` taggt `[code, coding, review, quality]` — erscheint bei Coding-Doern in der Liste, ist aber nicht automatisch aktiv.

---

## 4. Offene Punkte

Keine — alle Fragen aus der Session und aus dem Review (2026-10-12) sind in §3 entschieden. Bewusst **außerhalb** dieses Plans bleiben:
- `activatedBy` für `skill_clear` (skills.md §15, siehe §3.3).
- Advertising/Komposition in weiteren Single-Shot-Flächen (§3.2) — erst bei konkretem Bedarf.

**Teststrategie:**
- Unit: Mode-Ableitung, Override-Cascade, Agent-Gate (`manual` verweigert `skill_activate` + `skill_fire`, auch bei passender Beschreibung), Advertising-Rendering (Sortierung, Markierung, Cap, Whitelist), Spawner-Args (Phase A), `BenjyFeatureConfig`-Validierung der Stage-Skills, Hub→Doer-Weitergabe.
- E2E (`qa/ai-test`, `@Tag("llm")`, nur auf Aufforderung): Arthur mit einer `agent`-Skill aktiviert sie ohne `how_do_i`; Akzeptanz = Skill nach dem Turn aktiv.

---

## 5. Phasen

| Phase | Inhalt | Abhängigkeiten |
|---|---|---|
| **A — Spawner-Fix** | `BenjyWorkerSpawner` + `AgentTaskExecutor` (Magrathea) auf den vollen `create`-Overload: `defaultActiveSkills`/`allowedSkills` plus `promptOverrideAppend`/`dataRelayCorrection`/`connectionProfile` | keine — klein, isoliert, sofort testen (Unit: Spawn-Args) |
| **B — Mode-Datenmodell** | Frontmatter `activation:` (drei Werte), Ableitungs-Default, `_vance/config/skill_activation.yaml` (Loader + Cascade + Merge), Mode auf `SkillSummaryDto`, `manual`-Agent-Ausschluss im `SkillSteerProcessor`-Funnel (`skill_activate` + `skill_fire`), Trigger-Matcher respektiert Mode, **Migration** (`design-blueprint` → `agent`, `app-designer.md`, `skill-authoring.md`, betroffene Tests — §3.4) | keine |
| **C — Advertising (Chat-Engines)** | `SkillTurnSupport`-Erweiterung „Available skills"-Sektion direkt hinter Active-Skills, Mode `agent`, Gates (enabled/Cascade/Whitelist), aktive markiert, Cap mit „+M more", Tool-Beschreibungstext, UI-Mode-Dropdown + `/skill mode` + `SkillModeRequest` (§3.5) | B |
| **D — LightLlm-Skill-Funnel** | `userId` + `skills` in `LightLlmRequest`, Cascade-Auflösung + `SkillPromptComposer`-Anbindung, fail-fast-Validierung (§3.6) | B |
| **E — Benjy-Stages** | `features.<stage>.skills` in `BenjyFeatureConfig` (gebündelte Recipes bleiben ohne Stage-Skills), Whitelist-Respekt, Hub-`activeSkills` → Doer-Spawn (§3.6.5) | A + D |
| **F — Ideen** | Stage-Schema `skills: [...]` (interpret benennt Skills für den Doer-Spawn), ON_DEMAND-Ersatz für Stufen (`skill_reference_doc`-ähnlich), Telemetrie (skills.md §15) | E |
| **v2 (G–K)** | Relevanz durch Recipe, Stufe durch Skill — siehe §7.6 | A–E |

Phase A ist bewusst zuerst: sie ist ein **Bug-Fix**, unabhängig vom gesamten Design — Recipe-Skill-Config, die im Recipe steht und beim Spawn still verworfen wird, ist in keinem Modell korrekt.

---

## 6. Verwandte Dokumente

- `specification/public/skills.md` — Skill-System (§2 Schema, §4 Aktivierungspfade, §5 Loading, §7 Recipes, §15 Offene Punkte — `activatedBy` bleibt dort offen)
- `specification/public/light-llm-service.md` — LightLlm-Vertrag (Skill-Komposition ist die erste Prompt-Erweiterung neben `promptPrefix`)
- `specification/public/benjy-engine.md` — Stage-Modell, Modell-Strategie (§8), LightLlm-Controller-Calls, `features`-Config
- `planning/archive/benjy-engine.md` — Plan/Historie der Engine (Stage-Recipes als Config-Einheit)
- `planning/archive/skill-spawn-target.md` — `run:`-Achse (Vorbild für „neue Achse ohne alte brechen")
- `specification/public/how-do-i.md` — Discovery (bleibt Pull-Ergänzung; Advertising ersetzt sie nicht, sondern macht sie für den häufigsten Fall überflüssig)
- `specification/public/server-tools.md` §14 — Tool-Surface-Budget (Advertising fügt kein Tool hinzu; `skill_activate` existiert schon)
- `vance-addon-brain-designer/.../manuals/app-designer.md` — Migrationsziel (Design-Skills via Advertising statt Manual-Aufforderung)

---

## 7. v2 — Relevanz durch das Recipe, Stufe durch die Skill (entschieden 2026-10-13)

### 7.1 Auslöser

Im Default-Arthur-Chat (Recipe `default`) stehen alle Coding-Skills im Skill-Panel — als `manuell` bzw. `Trigger`. Sie gehören dort nicht hin, und die Stufenleiter aus §3.1 kann das nicht ausdrücken:

- Es gibt viele Recipes und viele Skills. Der User soll sehen, was in *diesem* Kontext sinnvoll ist (Transparenz), und das System soll das Passende anbieten bzw. automatisch aktivieren können.
- Mit v1 hat man nur zwei schlechte Wege: Eine Skill global auf `agent` stellen (dann steht sie in **jedem** Kontext in „Available skills“, auch beim Default-Arthur), oder sie per `advertisedSkills` in einzelnen Recipes anbieten (dann stimmt das UI-Label „Nicht angeboten“ nicht mehr, und kein Recipe kann eine Skill *ausblenden*).
- Die Wort-Aktivierung neben der KI-Aktivierung ergibt keinen Sinn: Bei `agent` entscheidet das Modell, ob die Skill passt — ein Wort-Treffer würde diese Entscheidung vorwegnehmen.

### 7.2 Kernidee

Zwei Seiten, jede entscheidet nur, was sie weiß:

- **Das Recipe sagt: „Welche Skills ergeben bei mir Sinn?“** — ein Selektor über Labels und Namen (`relevantSkills`). Was es nicht auswählt, ist in diesem Kontext `hidden`.
- **Die Skill sagt: „Wenn ich bei dir Sinn ergebe, dann als `manual` / `trigger` / `agent`.“** — das bestehende Feld `activation:`, weiterhin per `_vance/config/skill_activation.yaml` (Tenant/Projekt/User) überstimmbar.

Das Recipe hebt also nie eine Stufe an; es filtert nur nach Relevanz. Dadurch wird `agent` ungefährlich: Die Coding-Skills tragen `activation: agent`, erscheinen bei `benjy-do-coding` in „Available skills“ und sind im Default-Arthur ausgeblendet.

Das gilt bis in die Worker-Recipes: Jedes Recipe, auf dem ein Prozess läuft (Arthur/Eddie-Chat, Ford-/Frankie-Worker, Benjy-Doer, Marvin-Worker), deklariert seine Relevanz selbst. Die Auswertung läuft pro Turn über das Recipe des Prozesses (wie §3.9) — es braucht keine Vererbung beim Spawn.

### 7.3 Die Stufenleiter

Eine Einstellung, vier Werte, aufsteigend:

| Stufe | Skill-Panel | Wort-Trigger | „Available skills“ (KI) | `/skill`, `skill_activate`, `how_do_i` |
|---|---|---|---|---|
| `hidden` — nicht sinnvoll | ausgeblendet; per Toggle „auch nicht relevante zeigen“ sichtbar | – | – | ja |
| `manual` | sichtbar | – | – | ja |
| `trigger` — Wort | sichtbar | **ja** | – | ja |
| `agent` — KI | sichtbar | **nein** (das Modell entscheidet) | **ja** | ja |

- `hidden` ist ein **semantischer** Zustand, keine Sperre: Wer eine ausgeblendete Skill bewusst aktiviert (`/skill`, Toggle + ▶, `skill_activate` nach `how_do_i`), bekommt sie. Gesperrt bleibt nur `enabled: false` (Kill-Switch) und die Recipe-Whitelist `allowedSkills` (harter Lock, unverändert, namens-basiert).
- `hidden` ist auch als Modus setzbar: im Frontmatter (z.B. experimentelle oder interne Skills) und als Override („für mich nie sinnvoll“).
- **`agent` schaltet die Trigger ab** (Abkehr von §3.1 „`agent` ⊃ `trigger`“). Ein `triggers:`-Block bleibt gültig, wirkt aber nur auf Stufe `trigger`.
- Die Stufe ist Konfiguration, nicht Zustand (Achse B aus §3.1 bleibt): Eine aktive Skill bleibt aktiv, auch wenn sie im aktuellen Kontext `hidden` ist — etwa per `defaultActiveSkills` oder weil der User sie bewusst eingeschaltet hat. Das Panel zeigt sie dann trotz `hidden` an (aktiv schlägt ausgeblendet).

### 7.4 Effektive Stufe

Pro Prozess und Skill:

1. **Modus** = Frontmatter `activation:` (Ableitung wie §3.4: `triggers:` → `trigger`, sonst `manual`), danach die Overrides aus `skill_activation.yaml` pro Eintrag (user → project → tenant, §3.4).
2. **Relevanz** = Recipe des Prozesses. Wählt dessen `relevantSkills` die Skill nicht aus → `hidden`.
3. **Effektive Stufe** = `hidden`, wenn (2) sie ausblendet oder der Modus selbst `hidden` ist; sonst der Modus.

Ohne Prozess (Skill-Verwaltung außerhalb eines Chats) gibt es keine Relevanz — angezeigt wird der Modus.

Eine Komponente berechnet das (`SkillLevelResolver` o.ä. im Paket `skill/`), und alle Konsumenten lesen dort: `SkillTriggerMatcher` (nur `trigger` matcht), `SkillTurnSupport.advertiseSection` (nur `agent`), das Skill-Panel-DTO (Stufe + Quelle). Damit verschwindet die Vereinigung „`agent` ∪ Recipe-Auswahl“ aus §3.9.

### 7.5 Recipe-Feld `relevantSkills`

Ersetzt `advertisedSkills` (seit 2026-10-12 nur in `benjy-do-coding` genutzt).

- Einträge: exakter Skill-Name oder `@label` (gegen `tags:` der Skill, wie `SkillLabelSelector` heute).
- **Feld fehlt → alles relevant.** Das ist das heutige Verhalten und abwärtskompatibel für die vielen Recipes, die keine Skills betreffen. Leere Liste `[]` → nichts relevant (alles `hidden`).
- `advertisedSkills` wird zum Load-Fehler mit Hinweis auf `relevantSkills` — kein stilles Ignorieren, keine Doppelpflege.
- `defaultActiveSkills` und Benjy-Stage-Skills bleiben exakte Namen und sind von der Relevanz unabhängig (bewusste Recipe-Entscheidungen, §3.6/§3.9).
- `RecipeDescribeTool` und `BundledRecipeStructureTest` ziehen das neue Feld mit.

### 7.6 Phasen v2 (umgesetzt 2026-10-13, alle Phasen G–K)

| Phase | Inhalt | Abhängigkeiten |
|---|---|---|
| **G — Stufen-Modell** | `SkillActivation.HIDDEN` (Wire `hidden`, Ordnung `hidden < manual < trigger < agent`), `agent` ohne Trigger im `SkillTriggerMatcher`, Override-Doc akzeptiert `hidden`, Javadoc/DTO | keine |
| **H — Relevanz** | Recipe-Feld `relevantSkills` (Parse, Validierung, `advertisedSkills` → Fehler), `SkillLevelResolver` (Modus + Relevanz → effektive Stufe + Quelle), Trigger-Matcher und `advertiseSection` lesen ihn | G |
| **I — UI** | Skill-Panel holt die Liste **prozessbezogen** (effektive Stufe + Quelle, z.B. „KI · Skill-Autor“, „ausgeblendet · Recipe“), Toggle „auch nicht relevante zeigen“ (per-Viewer-Präferenz), Dropdown mit vier Werten, i18n en/de; foot `/skill list` mit Stufen-Spalte, `/skill mode … hidden` | H |
| **J — Bundled Content** | Coding-Skills (`code-review`, `test-first`, `systematic-debugging`, `safe-refactoring`, `codebase-orientation`) → `activation: agent`; `commit-message` (Shot-Makro) bleibt `manual`; Label-Vokabular festlegen und gebündelte Skills taggen; `relevantSkills` für die Chat-Recipes (Arthur/Eddie) und die Worker-Recipes (`benjy-do-coding` → `["@coding"]`, `coding`, `benjy-do-research`, …) | H + Entscheidung §7.7 |
| **J′ — Design-Gruppe (2026-10-13)** | Coding-Recipes wählen zusätzlich `@design` — Designer-Designs sind Web-Dateien, die ein Coding-Worker baut. Bewusst **keine** App-getriebene Relevanz (die offene App macht ihre Skill-Gruppe nicht automatisch relevant); die Skill-Gruppe des Designers ist eine Recipe-Entscheidung. | J |
| **K — Doku + Tests** | skills.md (§2 Schema, §4g, §7, §7e), recipes.md, Manual `skill-authoring.md`, readme; Unit-Tests für Resolver/Matcher/Advertising/Loader; `SkillAdvertisingE2ETest` auf `relevantSkills` + `agent` umstellen und einen Fall „im Default-Recipe ausgeblendet, kein Trigger“ ergänzen | G–J |

### 7.7 Entscheidungen v2 (2026-10-13, mit dem User abgestimmt)

1. **Ausschluss im Selektor.** Ein Chat-Recipe wie Arthur `default` will „alles außer Coding“. Eine Positivliste würde neue, ungetaggte Tenant-Skills im Chat ausblenden — falsch. Vorschlag: Ausschluss-Einträge mit `!`-Präfix (`!@coding`, `!commit-message`); besteht die Liste nur aus Ausschlüssen, ist die Basis „alles“. **Entschieden:** `!`-Präfix in einem Feld (kein `irrelevantSkills`).
2. **Label-Vokabular.** Labels sind bisher freie Tags. Für die Relevanz braucht es ein kleines, dokumentiertes Set von Bereichs-Labels (z.B. `coding`, `design`, `decision`, `writing`, `research`) im Manual `skill-authoring.md`, sonst greifen die Selektoren der gebündelten Recipes ins Leere. **Entschieden.**
3. **`how_do_i` und `hidden`.** Vorschlag: `how_do_i` findet `hidden`-Skills weiterhin (bewusste Suche, analog zum Toggle in der UI), sortiert sie aber hinter relevante Treffer. **Entschieden.**
4. **Override-Reichweite.** Ein User-Override (`skill_activation.yaml`) ändert den Modus, nicht die Relevanz — ein User kann eine im Recipe ausgeblendete Skill also nicht dauerhaft einblenden, nur per Toggle sehen und aktivieren. Reicht das, oder braucht es einen Relevanz-Override pro User/Recipe? **Entschieden:** reicht für v2.

---

## 8. Lebensdauer `turn` — Skills als Anleitung für eine Aufgabe (entschieden und umgesetzt 2026-10-13)

### 8.1 Auslöser

Beispiel des Users: eine Report-Skill („kurz, ohne Formatierung, Abschnitte scope/purpose/details/summary, Ablage unter `documents/report/`“). Der User fragt irgendwann nach einem Report → im Turn wird die Skill aktiv, der Agent weiß, wie es geht → danach ist sie nicht mehr sinnvoll und soll nicht mehr im Kontext stehen.

Ist-Stand vorher:
- Wort-Trigger: schon einmalig (aktiv vor dem Turn, danach weg) — passte.
- `skill_activate` (Agent): Standard sticky, wirkt erst **ab dem nächsten Turn** (der System-Prompt wird einmal pro Turn gebaut) und bleibt dann für immer im Prompt.
- `skill_activate(once=true)`: **Bug** — mitten im Turn aktiviert, am Turn-Ende als einmalig entfernt, Text erreichte das Modell nie.

### 8.2 Entscheidungen

- **`lifecycle: turn`, Default.** Neben `sticky` (bleibt) und `shot` (Makro): aktiv für genau einen Turn, danach Auto-Clear. Die meisten Skills sind Anleitungen für eine Aufgabe; Dauer-Modi werden ausdrücklich deklariert (`lifecycle: sticky`). Bewusster Bruch: Skills ohne Angabe waren bisher sticky.
- **Agent-Aktivierung = progressive disclosure.** `skill_activate` gibt die gerenderte Anleitung (Body, INLINE-Reference-Docs, ON_DEMAND-Pointer) im Tool-Ergebnis zurück — wirkt sofort im laufenden Turn, steht einmal im Verlauf statt in jedem Prompt (wie Claude Code). Sticky-Skills werden zusätzlich gespeichert und stehen ab dem nächsten Turn im System-Prompt.
- **User-Weg:** `/skill <name>` aktiviert gemäß Lifecycle; `--sticky` hält eine `turn`-Skill, `--once` kürzt jede Skill; beides zugleich → `--once`. Das Panel-▶ schreibt nur in die Eingabe — ohne Text startet kein Turn (Ausnahme `action:`).
- **Recipe-`defaultActiveSkills` immer sticky** — das Recipe entscheidet die Dauer, nicht die Skill (kein Load-Fehler).
- **Spawn-Skills** registrieren sich im Child immer sticky.
- **Tools einer mitten im Turn aktivierten Skill:** Ford und Frankie bauen nach einem `skill_activate`-Aufruf die Tool-Liste neu (ab der nächsten Tool-Runde verfügbar). Arthur/Eddie/Nutrimat/Wowbagger erst ab dem nächsten Turn — bei einer `turn`-Skill dort also nicht; die Anleitung kommt trotzdem an.
- **Gebündelt:** Aufgaben-Skills ohne `lifecycle` (`code-review`, `test-first`, `systematic-debugging`, `safe-refactoring`, `codebase-orientation`, `decision-frame`, neu `report-writing`); `design-blueprint` ausdrücklich `sticky`; `commit-message` bleibt `shot`.

### 8.3 Umsetzung

`SkillLifecycle.TURN` + Loader-Default; `SkillSteerProcessor.activate(…, oneShot, sticky, …)` (Dauer aus Lifecycle, durch Flags verengt/erweitert); `ProcessSkillRequest.sticky`; `SkillActivateTool` (`sticky`-Param, `instructions` im Ergebnis, ehrliche Note); Tool-Refresh in Ford/Frankie; foot/Web `--sticky`, Panel-Badge „Für eine Aufgabe“; Spec skills.md §2/§2a/§4e/§6, Manual `skill-authoring.md`. Tests: `SkillSteerProcessorCommandTest` (Dauer-Matrix), `SkillLoaderActivationParseTest` (Default `turn`), `SkillActivateToolTest` (Anleitung im Ergebnis), foot/Web-Parser; E2E `SkillTurnLifecycleE2ETest` (User-Weg) und `SkillAdvertisingE2ETest` Schritt 3 (Agent-Weg: Anleitung wirkt im selben Turn, Skill danach weg).

---

## 9. Skills beim Delegieren mitgeben (entschieden und umgesetzt 2026-10-13)

**Auslöser:** Browser-Test der Report-Skill (§8): Arthur aktivierte `report-writing` nicht, sondern leitete aus der einzeiligen Listen-Beschreibung einen Auftrag ab und delegierte an einen `analyze`-Worker — Abschnitte ja, Format- und Ablage-Regeln nein.

**Entscheidungen:**
- `process_spawn` bekommt `skills: [namen]` (für alle Engines), Arthurs `DELEGATE` ein gleichnamiges Feld, das durchgereicht wird. Streng: ein ungültiger Name lässt den Spawn scheitern.
- Frontmatter `delegation: carry | stay`, Default `carry`: aktive Skills des Delegierenden gehen automatisch mit (nicht recipe-gebundene, nicht `stay`). Nachsichtig: vom Worker-Recipe nicht erlaubte werden übersprungen.
- Im Worker immer sticky, Route `IMPLICIT`, vor dem ersten Turn — zentral im `SpawnActionExecutor` (`TriggerAction.Recipe.skills` + Eltern-Prozess aus dem Trigger-Kontext).
- `decision-frame` → `delegation: stay`. Eddies `DELEGATE_PROJECT` bleibt außen vor (Projekt-Chat, kein Aufgaben-Worker).

**Tests:** `SpawnActionExecutorTest` (ausdrücklich vor Engine-Start, Fehlschlag schließt den Prozess, Carry/Stay/recipe-gebunden), `SkillLoaderActivationParseTest` (`delegation`); E2E `SkillDelegationE2ETest` (automatisch über `/skill` + DELEGATE; ausdrücklich über `DELEGATE.skills`). Spec skills.md §7f.

