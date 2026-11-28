# Vogon — Phase-History + Result-Spec

> Drei zusammenhängende Vogon-Erweiterungen, alle aus der Diskussion
> nach dem REPLY-Channel-Refactor (siehe
> `planning/archive/process-engine-reply-channel.md`). Vogon wurde dort bewusst
> bei der Engine-Migration übersprungen, weil die strukturelle
> Voraussetzung — ein expliziter „Ergebnis"-Begriff — fehlt.

Status: **Draft, kein Code**. Konsens noch offen für Punkt 2.

---

## 1. Phase-Ergebnisse in Vogon's eigene Chat-History persistieren

**Heute:** Vogon ruft `chatLog.append` nirgendwo. `process_history_text(name='vogon-X')`
liefert ein leeres Ergebnis. Die per-Phase-Outputs leben nur in
`state.phaseArtifacts` (Mongo-Subdokument, nur über Engine-API lesbar).
Konsequenz: forensische Sicht auf einen Vogon-Lauf ist nur via Mongo-Dump
zugänglich; der „Engine-Inhalt" ist im Chat-Layer unsichtbar.

**Soll:** Pro abgeschlossener Worker-Phase einen ASSISTANT-Eintrag in
Vogon's eigene Chat-History anhängen, mit:

```
**[Phase {phaseName} — {DONE | FAILED | SKIPPED}]**

{Worker's letzte ASSISTANT-Message — `phaseArtifacts[phaseName].result`}
```

Vorbild ist Hactar's `persistTerminalOutcomeToChatHistory` — Best-Effort,
Fehler werden geloggt und geschluckt. Auch Checkpoint-Antworten,
Scorer-Outputs und Decider-Outputs werden so persistiert (eine Zeile pro
Event).

**Beitrag:**

- `process_history_text` funktioniert auf Vogon-Prozessen.
- `enrichWithLastReply` im Listener-DONE-Pfad bekommt einen sinnvollen
  Body (heute trifft es die letzte non-blank ASSISTANT-Message, was bei
  Vogon meistens nichts ist).
- Debug-Sicht: Vogon-Läufe sind im Web-UI-Chat sichtbar als
  ASSISTANT-Folge der Phasen.

**Aufwand:** ~30 Zeilen Code in `VogonEngine.advanceOnePhase` + Tests.
Keine Spec-Diskussion nötig.

---

## 2. Strategy-YAML: expliziter `result:`-Block

> **Spec-Stand:** Spezifiziert in `specification/public/vogon-engine.md` §3.2
> (Stand 2026-06-18). Dieser Plan-Doc-Abschnitt bleibt als
> Implementierungs-Hinweis bestehen; verbindlich ist die Spec.

**Heute:** Was „das Ergebnis eines Vogon-Laufs" ist, ergibt sich implizit
aus dem `summarizeForParent`-Code — der baut eine Markdown-Concatenation
aller Phasen-Outputs zusammen, optional mit Failure-Block. Strategy-Autoren
haben keinen Hebel, um zu deklarieren:

- *was* das semantische Ergebnis ist (welches Phasen-Output zählt, oder
  eine berechnete Synthese davon)
- *wie* es dem Parent präsentiert wird (Roh-Text? Pfad-Verweis? Status-Flag?)

Workflows mit klarem „Ende-Status" (z.B. „Report erstellt unter X", „Plan
genehmigt mit Branch Y", „Entscheidung: Option B") können das heute nur
über Side-Effects in postActions ausdrücken — der Parent sieht den
Side-Effect aber nicht strukturiert.

**Soll:** Strategy-YAML bekommt einen optionalen `result:`-Block:

```yaml
strategy: write-research-report
phases:
  - name: research
    type: worker
    recipe: web-research
    prompt: "..."
  - name: draft
    type: worker
    ...
postActions:
  - writeDocument:
      path: "reports/{{params.topic}}.md"
      content: "${phases.draft.result}"

result:
  # Strukturierte Felder — landen in ProcessEvent.payload bzw. Reply.payload.
  fields:
    documentPath:   "${postActions[0].path}"
    wordCount:      "${phases.draft.result | wordcount}"
    sources:        "${phases.research.scorerOutput.urls}"

  # User-facing Text — wird REPLY/RELAY-Body.
  text: |
    Ich habe den Report zu **${params.topic}** unter
    `${result.documentPath}` erstellt. Er enthält
    ${result.wordCount} Wörter und stützt sich auf
    ${result.sources | length} Quellen.
```

Templating-Syntax: gleich Pebble-Familie wie heute schon im
Prompt-Templating (`{{ var }}`, `${...}`, Filter-Pipe). Bewertet werden
die `fields` zuerst (top-down), dann `text` mit Zugriff auf
`${result.fieldName}`. Fehler in der Auswertung → fallback auf
`summarizeForParent`-Default + Warn-Log.

**Spec-Punkte zu klären:**

- Wie wird `fields` validiert? Schema-Annotation in der Strategy?
- Was passiert wenn `result` fehlt? → Heutiges `summarizeForParent`-Verhalten
  bleibt Default.
- Können Phase-Outputs in `result.fields` referenziert werden, die noch
  nicht ausgeführt wurden? → Lazy-Evaluation am DONE-Übergang, nicht bei
  Strategy-Load.
- Was passiert bei FAILED? → `result.onFailure:` separater Block?
  Oder reicht ein Pebble-Conditional?

Diese Fragen sind nicht trivial — eigener Spec-Refresh in
`specification/public/vogon-engine.md` nötig.

**Aufwand:** Konzept-Diskussion + Spec-Update (~1 Tag), Implementierung
~2-3 Tage (Pebble-Renderer-Integration, Schema-Validation, Tests).

---

## 3. Vogon emit REPLY mit dem Result-Body

Sobald (2) steht, ist (3) trivial:

```java
// In VogonEngine.runTurn, im DONE-Übergang:
if (state.getStatus() == ZaphodStatus.DONE) {
    String resultText = state.evaluateResultText();           // aus result.text
    Map<String,Object> resultFields = state.evaluateResultFields(); // aus result.fields
    if (resultText == null || resultText.isBlank()) {
        // Fallback: heutiges summarizeForParent-Verhalten
        ParentReport report = summarizeForParent(process, ProcessEventType.DONE);
        resultText = report.humanSummary();
        resultFields = report.payload();
    }
    ctx.emitReply(resultText, null, resultFields);
    thinkProcessService.closeProcess(process.getId(), CloseReason.DONE);
}
```

Plus `replyEmitted`-Flag auf `StrategyState` für Re-Entrance-Idempotenz
(wie bei Slart/Hactar/Zaphod).

**Aufwand:** ~30 Zeilen + `StrategyState.replyEmitted` Feld.

---

## Reihenfolge

1. (1) jetzt — klein, sofort machbar, kein Spec-Konflikt
2. (2) wenn wir wirklich strukturierte Workflow-Outputs brauchen
3. (3) folgt nach (2)

Wenn (2) lange offen bleibt: (1) trägt den Nutzen für sich alleine
(Vogon wird debugbar), (3) entfällt — DONE-Listener-Pfad reicht.

---

## Querverweise

- `planning/archive/process-engine-reply-channel.md` — § "Was NICHT in diesem
  Refactor" listet Vogon-REPLY als bewusst übersprungen.
- `specification/public/vogon-engine.md` — wäre der Ort wo `result:`-Block
  spezifiziert werden müsste.
- `repos/vance/server/vance-api/src/main/java/de/mhus/vance/api/vogon/StrategyState.java`
  — die State-Klasse, bekommt `replyEmitted` für (3) sobald gemacht.
- `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/vogon/VogonEngine.java`
  — `advanceOnePhase` ist die Stelle für (1), `runTurn`-DONE-Branch für (3).
