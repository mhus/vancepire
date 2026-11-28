# Model-Picker — Modell und Reasoning-Level im Chat wählen

> Planungsdokument (2026-10-17). Konzept, Entscheidungen, Phasen.
>
> **Stand 2026-10-17: umgesetzt.** Spec:
> [`llm-resource-management.md`](../../specification/public/llm-resource-management.md)
> „Model-Picker" und [`engine-commands.md`](../../specification/public/engine-commands.md)
> §9 — sie sind die Wahrheit, wo dieser Plan abweicht. Abweichungen beim
> Umsetzen:
> - **Allowlist ohne User-Ebene:** `chat.allowed-models` wird über Projekt →
>   `_tenant` gelesen (ohne Think-Process-Layer), damit niemand die eigene
>   Schranke weitet.
> - **Endpoint** heißt `GET /brain/{tenant}/projects/{project}/chat-models`
>   und liefert nur die Liste; Zustand (`current`/`recipeModel`/Level) kommt
>   als `ChatModelStateDto` im `value` von `//model get`, nicht im Listen-DTO.
> - **`//model` und `//thinking` laufen ohne Lane** (`runsOnLane=false`),
>   sonst blockiert der Picker, solange ein Turn läuft. Sicher, weil nur ein
>   atomares Einzelfeld-Update geschrieben wird.
> - **Web:** kein Text-Chip, sondern ein Icon-Button (`ai`) mit Tooltip
>   „Model: … · reasoning: …" — Werkzeugleisten sind laut Corporate Design
>   Icon-Buttons; aktiv markiert, solange ein Override gesetzt ist.
> - **foot:** Tab-Completion für `/model` nur `get`/`clear`, keine dynamische
>   Modell-Liste im Completer.
> - Key-lose Instanzen (Ollama, LM Studio) gelten nur mit ausdrücklicher
>   `ai.provider.<instance>.baseUrl` als konfiguriert.
>
> Anknüpfung:
> [`engine-commands.md`](../../specification/public/engine-commands.md) §9
> (`//llm`, `//thinking`, Overlay `engineParamOverrides`),
> [`llm-resource-management.md`](../../specification/public/llm-resource-management.md)
> (Model-Alias-Resolution, §3a Model-Catalog),
> [`wowbagger-engine.md`](../../specification/public/wowbagger-engine.md) /
> [`trillian-engine.md`](../../specification/public/trillian-engine.md)
> (bestehende `*.allowed-models`-Settings).

## 1. Ziel

Der User wählt im laufenden Chat **welches Modell** antwortet und **wie viel
es nachdenkt** — in der Web-UI über einen Dialog an der Prompt-Eingabe, im
foot über Slash-Commands mit und ohne grafische Auswahl. Welche Modelle zur
Wahl stehen, bestimmt der Server; Betreiber schränken die Auswahl per
Cascade-Setting ein.

Heute geht das Reasoning-Level schon (`//thinking <level>`), das Modell
nicht: `//llm` schließt `model` bewusst aus, weil Runtime-Model-Switching
Alias-Auflösung und Capability-Gating braucht. Dieser Plan schließt die
Lücke.

## 2. Bestand

- **Overlay:** `//llm` und `//thinking` schreiben in
  `ThinkProcessDocument.engineParamOverrides`.
  `EngineChatFactory.effectiveParams(process)` legt den Overlay vor die
  Recipe-`engineParams` (Override > Recipe > Option-Default), pro Turn frisch
  gelesen — kein Respawn.
- **Modell-Lesepfad:** `ChatBehaviorBuilder.readModelSpec(process)` →
  `AiModelResolver.parseModelSpec(process.getEngineParams())` — liest **am
  Overlay vorbei**. Ebenso `readFallbackAliases` (`params.fallbackModels`).
  Weitere Leser von `params.model`: `AiModelCurrentTool`,
  `ToolBudgetService`.
- **Allowlist-Matcher:** `ModelAllowlist.approved(resolvedModel, csv)` —
  `*`-Wildcards, case-insensitiv, matcht `instance:model` und den nackten
  Modellnamen. Leer = nichts erlaubt; Trillian setzt vorher `*` als Default
  ein (relaxte Policy), Wowbagger nicht (fail-closed).
- **Katalog:** `ModelCatalog.listAll(tenantId, projectId)` liefert
  `ModelInfo` inkl. `capabilities` (darunter Thinking), `size`, Titel.
  REST gibt es nur als Admin (`/brain/{tenant}/admin/ai-models`: refresh,
  discover).
- **Command-Transport:** Web — `ChatComposer` fängt `//…` ab und emittiert
  `engine-command`; foot — `ChatInputService` erkennt `//`. Ergebnisse
  kommen als ephemere Zeile zurück.

## 3. Entscheidungen

1. **Setting `chat.allowed-models`** (kebab-case, gleiches Muster wie
   `wowbagger.allowed-models` / `trillian.allowed-models`). Komma-Liste von
   Mustern über `ModelAllowlist`. **Leer/ungesetzt = `*`** (relaxte Policy
   wie Trillian). Gelesen über die normale Settings-Cascade im Scope des
   Prozesses (Projekt → Tenant). Das Präfix ist die **Provider-Instanz**,
   nicht der Hersteller: `openai:*` trifft keine Instanz `cortecs:`.
2. **Die Allowlist beschränkt die User-Wahl, nicht die Recipes.** Ein Recipe,
   das ein nicht gelistetes Modell vorgibt, läuft weiter; nur der Override
   über den Picker/`//model` wird geprüft.
3. **Neues Engine-Command `//model`** — Alias für den Overlay-Key `model`,
   analog `//thinking`:
   - `//model <spec>` — setzt den Override. `<spec>` ist ein konkretes
     `instance:model` oder ein Alias; geprüft wird das **aufgelöste** Modell
     gegen `chat.allowed-models` und gegen den Katalog (muss ein Chat-Modell
     mit konfiguriertem Key sein). Ablehnung → `EngineCommandResult.error`
     mit Grund.
   - `//model get` (oder leer) — effektives Modell (aufgelöst) + Quelle
     (`runtime override` / `recipe default`) + effektives Thinking-Level.
   - `//model clear` — Override verwerfen.
   - **Serverseitige Prüfung im Handler ist Pflicht.** Der Filter am
     Listen-Endpoint ist Komfort, nicht Durchsetzung.
4. **Modell-Lesepfad über den Overlay:** `readModelSpec` liest aus
   `EngineChatFactory.effectiveParams(process)`. Damit wirken Override und
   alle bestehenden Leser (`AiModelCurrentTool`, `ToolBudgetService`)
   konsistent. `//llm` bleibt ohne `model` — der Weg dorthin ist
   ausschließlich `//model` mit Validierung.
5. **Override verwirft die Recipe-Fallbacks.** Ist `model` im Overlay
   gesetzt, liefert `readFallbackAliases` eine leere Liste. Wer explizit ein
   Modell wählt, will keinen stillen Wechsel auf ein anderes; Fehler sollen
   sichtbar werden.
6. **Reichweite: nur der Prozess.** Der Override gilt für den Haupt-Chat des
   Prozesses, an den das Command geht. Gespawnte Worker behalten ihr
   Recipe-Modell; Sub-Caller mit eigenem Spec (`EngineChatFactory`
   mit explizitem `modelSpec`, Judges/Validatoren mit `lockSampling`) und
   `LightLlmService` sind unberührt. **Neue Sessions bleiben wie bisher** —
   der Picker passt nur die laufende Session an, es gibt keine gemerkte
   Vorgabe pro User. Der Override lebt im Prozess-Dokument und endet mit ihm.
   Bewusst kein Durchreichen an Worker — Begründung in §8.
7. **Thinking-Level bleibt `//thinking`.** Der Picker schickt beide Commands.
   Hat das gewählte Modell keine Thinking-Capability, ist das Level im
   Dialog deaktiviert und es geht **kein** `//thinking` raus — das Level
   bleibt stehen, damit ein späterer Wechsel zurück es nicht verloren hat;
   das stille Downgrade auf `off` im Provider bleibt das Sicherheitsnetz.
   Wird das Level auf das Recipe-Level (`recipeThinking`) zurückgestellt,
   geht `//thinking clear` statt eines festen Werts raus.

## 4. Server

### 4.1 DTOs (`vance-api`, `@GenerateTypeScript`)

- `ChatModelDto` — `spec` (`instance:model`), `providerInstance`,
  `modelName`, `title`, `size` (`SMALL|LARGE`), `thinking` (boolean),
  `thinkingLevels` (Liste der sinnvollen Levels; ohne Thinking leer),
  `contextWindow`, `pricing` (nullable: `currency`, `inputPerMTok`,
  `outputPerMTok` aus `ModelInfo.Pricing`; fehlt bei Modellen ohne
  Preisangabe im Katalog).
- `ChatModelListDto` — `models: List<ChatModelDto>`, `recipeDefault`
  (aufgelöster Spec des Recipe-Defaults, falls ein `processId` mitkam),
  `current` (effektiver Spec), `currentThinking` (effektives Level).

### 4.2 REST `GET /brain/{tenant}/chat-models`

Query: `projectId` (Pflicht), `processId` (optional, für
`recipeDefault`/`current`/`currentThinking`).

- Permission: `READ` auf das Projekt (wie Chat-Zugriff).
- Quelle: `ModelCatalog.listAll(tenant, project)` → nur Chat-Modelle →
  nur Instanzen mit auflösbarem Key → Filter `chat.allowed-models`.
- Sortierung: Provider-Instanz, dann Titel.
- Liegt in einem eigenen Service (`ChatModelService` in `vance-brain/ai`),
  den Controller **und** `ModelCommandHandler` nutzen — eine Stelle für
  „ist dieses Modell für diesen Prozess wählbar".

### 4.3 `ModelCommandHandler`

`vance-brain/.../command/ModelCommandHandler`, Verb `model`, Aufbau wie
`ThinkingCommandHandler`. Set → `ChatModelService.validate(process, spec)` →
`thinkProcessService.setEngineParamOverride(id, "model", resolvedSpec)`.
Gespeichert wird der **aufgelöste** Spec, damit eine spätere Alias-Änderung
den gewählten Wert nicht still verschiebt.

### 4.4 Lesepfad

- `ChatBehaviorBuilder.readModelSpec` → `effectiveParams`.
- `ChatBehaviorBuilder.readFallbackAliases` → leer, wenn Overlay `model`
  trägt.
- `AiModelCurrentTool`, `ToolBudgetService` auf denselben Pfad prüfen
  (sie gehen über `readModelSpec`/`parseModelSpec`).

### 4.5 Tests

- `ModelCommandHandlerTest` — set/get/clear, Ablehnung außerhalb der
  Allowlist, Ablehnung unbekanntes Modell, Alias wird aufgelöst gespeichert.
- `ChatModelServiceTest` — Default `*`, Instanz-Muster, Key fehlt → nicht
  gelistet.
- `ChatBehaviorBuilderTest` — Override schlägt Recipe-`model`, Override
  leert Fallbacks, ohne Override unverändert.

## 5. Web-UI (`vance-face`)

- **Chip in der Prompt-Eingabe** (`ChatComposer`): zeigt das aktuelle
  Modell (kurz) und das Level, z. B. `sonnet-4-5 · medium`. Klick öffnet den
  Dialog. Werte aus `ChatModelListDto.current`/`currentThinking`; nach
  jedem `//model`/`//thinking` neu laden.
- **Dialog `ModelPickerDialog`:**
  - oben Filter-Input (matcht Titel, Spec, Instanz),
  - Liste: erster Eintrag „Recipe-Default (<aufgelöst>)" → bedeutet `clear`;
    darunter die Modelle, gruppiert nach Provider-Instanz, Marker für
    Thinking-fähig, Preis rechtsbündig als `in / out` pro 1M Tokens mit
    Währung (`—` ohne Preisangabe),
  - unten Reasoning-Level (`off/minimal/low/medium/high`), deaktiviert bei
    Modellen ohne Thinking,
  - „Übernehmen" sendet `//model <spec>|clear` und bei Änderung
    `//thinking <level>` über den bestehenden `engine-command`-Pfad.
- Tastatur: Fokus im Filter, Pfeile in der Liste, Enter übernimmt.
- Texte nur in `en.ts`. Styling nach Corporate Design (Lucide-Icon,
  Gruppen + Haarlinien).

## 6. foot

- `/model <spec>` — schickt `//model <spec>`; ohne Argument `//model get`.
- `/models [filter]` — Textliste aus `GET …/chat-models`, Filter
  clientseitig; markiert das aktuelle Modell, Spalte Preis `in / out` pro
  1M Tokens.
- `/ui-models` — Lanterna-Auswahl wie die anderen `Ui*Command`s: Liste mit
  Filterzeile und Preis-Spalte, darunter Level-Auswahl, Enter übernimmt (sendet
  `//model` + `//thinking`). Braucht eine gebundene Session, gleiche
  Fehlermeldung wie `/ui-documents`.
- Tab-Completion für `/model` über die gecachte Liste (`SlashCompleter`).

## 7. Phasen

1. **Server:** `chat.allowed-models`, `ChatModelService`, DTOs,
   `GET /chat-models`, `ModelCommandHandler`, Lesepfad über den Overlay,
   Unit-Tests. `./wb build` grün.
2. **Web-UI:** Chip + `ModelPickerDialog`.
3. **foot:** `/model`, `/models`, `/ui-models`.
4. **Spec:** `engine-commands.md` §9 um `//model` ergänzen (Satz „kein
   `model`" in `//llm` anpassen: Weg ist `//model`),
   `llm-resource-management.md` um `chat.allowed-models` und die
   Override-Regeln (Fallbacks verworfen, nur Prozess), `../../readme` nach der
   Umsetzung.

## 8. Vererbung — zwei Fälle, zwei Mechanismen

Warum wechselt jemand das Modell?

- **Fall A — Fähigkeit:** „XY kann Japanisch besser". Das betrifft den
  Gesprächspartner, nicht die Worker. Ein Coding-Worker, dessen Recipe
  bewusst ein kleines, billiges Modell nimmt, soll das behalten. Durchreichen
  wäre hier falsch und potenziell teuer.
- **Fall B — Ausfall:** „XY ist gerade kaputt". Das betrifft **jeden**, der
  XY benutzt — auch Worker, deren Recipe XY vorgibt, unabhängig davon, welches
  Modell der Chat-Prozess hat.

Durchreichen des Overrides löst B nur zufällig: Es hilft nur, wenn der Worker
zufällig dasselbe Modell wie der Parent hatte, und zerstört dabei A (der Worker
verliert sein Recipe-Modell auch dann, wenn es gar nicht kaputt ist). B ist
keine Frage „welches Modell nimmt *dieser* Prozess", sondern „**statt XY
nimm ZZ**" — eine Ersetzung, kein Override.

**Entscheidung:** `//model` vererbt nicht (Fall A, dieser Plan). Fall B
bekommt später einen eigenen Mechanismus:

- **Session-Ersetzung** `//model replace <kaputt> <ersatz>` /
  `//model replace clear`: eine Ersetzungstabelle an der Session (über
  `SessionService`), angewandt in `AiModelResolver` **nach** der Auflösung
  für alle Prozesse der Session, inkl. gespawnter Worker. Trifft nur, wer
  wirklich XY nutzt; alle anderen behalten ihr Modell. Der Ersatz läuft durch
  dieselbe Allowlist-Prüfung.
- **Betreiber-Ebene** für echte Ausfälle über Sessions hinweg: Disable im
  Katalog — die Spec (`llm-resource-management.md`, Cascade-Abschnitt) sieht
  Disable-Logik bereits in derselben Resolver-Methode vor.
- Ergänzend bleibt `params.fallbackModels` als Runtime-Kette für Recipes, die
  Ausfälle selbst abfangen sollen.

## 9. Offen / bewusst später

- Session-Ersetzung für Fall B (§8) als eigene Phase.
