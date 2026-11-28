# School-Essay End-to-End Test (manuell)

> Replay-Anleitung für den manuellen End-to-End-Lauf, mit dem wir die
> writing-Pipeline (Eddie → Arthur → Slartibartfast → Vogon → persist
> phases) gegen das `school-essay`-Kit testen. **Kein automatisierter
> JUnit-Test** — bewusst manuell, weil ein Vollrun ~25-30 Min und einige
> Gemini-Calls kostet. Für CI-taugliche Smoke-Tests siehe stattdessen
> `qa/ai-test/`.

## Was getestet wird

Der Lauf exerziert in einem Rutsch:

1. **Eddie** verstand die Aufgabe als „neues Projekt + Kit installieren
   + Worker delegieren" — dafür `project_create`, `kit_install` über
   den `school-essay`-Eintrag aus dem Tenant-Kit-Katalog (siehe
   `readme/project-kits-catalog.md`).
2. **Arthur** im neuen Projekt erkennt die Schreib-Aufgabe und
   delegiert an **Slartibartfast** mit Recipe `writing`.
3. **Slart** durchläuft FRAMING → GATHERING (27 manuals aus
   bundled + school-essay-Kit) → CLASSIFYING per-manual (~25
   Gemini-Calls) → DECOMPOSING → PROPOSING → VALIDATING → PERSISTING →
   EXECUTING.
4. **PathCriteriaLifter** hebt die OUTPUT.md-Pfade
   (`essay/research-question.md`, `essay/sources.md`,
   `essay/outline.md`, `essay/argument-map.md`,
   `essay/final-essay.md`) als acceptance-criteria.
5. **ValidatingPhase.RULE_PATH_OUTPUTS_PERSISTED** prüft, dass das
   generierte Vogon-Recipe für jeden lifted Path eine
   `doc_write_text`-Phase emittiert (oder `doc_create_text` — beides
   akzeptiert).
6. **Vogon** führt die Strategie aus: pro Pfad eine Content-Phase plus
   eine Persist-Phase, die `doc_write_text` mit STRICT-2-call-Budget
   aufruft.
7. **Slart.summarizeForParent** liefert Arthur beim DONE eine
   Markdown-Summary mit Recipe-Pfad + Output-Pfaden, statt nur
   „status=done". Ohne diese Summary halluziniert Arthur „der Worker
   hat nichts geliefert" und Eddie zeigt dem User ein irreführendes
   ASK_USER.

Erfolgskriterium: alle 5 essay-Pfade im Mongo-Doc-Store des neuen
Projekts, **keine** `DocumentAlreadyExistsException`, **keine**
Recovery-Loops, und Arthurs Abschluss-Reply an Eddie enthält die
Output-Pfade (statt „ist abgeschlossen, leider wurde kein Text
erzeugt").

## Voraussetzung

- Brain läuft (`mvn spring-boot:run` in `vance-brain` oder IntelliJ
  Debug-Run). Log: `vance-brain.log` im Workbench-Root.
- Foot ist verbunden (User `wile.coyote@acme`) und hat das
  Debug-REST-API offen — siehe `readme/vance-cli-debug-rest.md`.
  Default-Port **8766** (foot), nicht 8765 (cli/vance-chat alt).
- Tenant `acme` hat einen `_vance/config/project-kits.yaml` mit
  `school-essay`-Eintrag. Wenn der Eintrag fehlt: `kit_install` failt.

## Test starten

```bash
curl -s -X POST 'http://127.0.0.1:8766/debug/input' \
  -H 'Content-Type: application/json' \
  -d '{"line":"Schreib mir bitte einen Schul-Aufsatz Klasse 9-10 zum Thema: <DEIN THEMA HIER>? Klassischer Pro/Contra-Aufsatz mit sechs Kapiteln (Einleitung, <kapitel-2>, Pro-..., Contra-..., ausgewogener Vergleich, Fazit). Recherchiere die Argumente per web_search. Wert lege ich auf: sachlichen, nüchternen Ton, ausgewogene Pro/Contra-Behandlung, Quellen-Belege in (vgl. ..., JJJJ)-Form im Fließtext. Leg das in einem eigenen Projekt an und nimm das Schul-Aufsatz-Kit."}'
```

**Wichtig — frisches Thema pro Lauf:** Eddie erzeugt den
Projektnamen aus dem Topic-Slug. Wenn der Topic mit einem früheren
Run kollidiert, hängt Eddie eine `-2`/`-3`/... an. Nicht weiter
schlimm, aber für die Logfilter unten gilt: dann muss der Projekt-Name
entsprechend angepasst werden.

Bewährte Topic-Varianten:
- „Künstliche Intelligenz in der Schule — Lernhilfe oder Betrugsmaschine?"
- „Sollten Schulnoten abgeschafft werden?"
- „Sollten Smartphones im Unterricht erlaubt sein?"
- „Sind Hausaufgaben in der heutigen Schule noch sinnvoll?"

## Monitoring

```bash
# Phase-Transitions
grep -E "INFO.*(Slartibart|Vogon|PathCriteria|CLASSIFYING produced|PERSISTING wrote|EXECUTION_VAL|strategy.*complete|spawned worker|worker DONE|DONE → leaf)" vance-brain.log | tail -30

# CLASSIFYING-Fortschritt (Slart's längste Phase, ~15-20 Min)
echo "CLASSIFYING: $(grep -cE 'You are the CLASSIFYING node' vance-brain.log)/27"

# essay/-Outputs (sollten am Ende 5 sein)
grep -E "Created document.*path='essay/" vance-brain.log \
  | sed -E "s/.*path='(essay\/[^']+)'.*size=([0-9]+).*/\1   size=\2/" \
  | sort -u

# Recovery-Loops / Errors (sollten leer sein)
grep -E "ToolException|DocumentAlreadyExists|recovery|FAILED|exhaust" vance-brain.log \
  | grep -vE "TRACE|<<<|>>>|^\s|description|^- \`" | tail -10
```

## Erwartete Milestones (mit typischen Zeiten)

| Zeit ab Send | Event |
|------|------|
| 0:00 | `project_create` + `kit_install` |
| 0:10 | Arthur-Turn → DELEGATE → Slart-Start |
| 0:20 | `GATHERING ingested 27 manual(s)` |
| 0:20 – 19:00 | CLASSIFYING: 27 sequentielle Gemini-Calls, ~30-60s pro Manual |
| 19:00 | `CLASSIFYING produced ~600-700 claims` |
| 19:00 | `PathCriteriaLifter: lifted 5 path-criteria` ✓ |
| 20:00 | `PERSISTING wrote recipe ... 8 iterations, 0 recoveries` ✓ |
| 20:00 | `Vogon.start strategy='<name>'` |
| 20:00 – 28:00 | 5 Content-Phasen + 5 Persist-Phasen, je ~1 Min |
| 28:00 | `Slartibartfast id='...' DONE — recipe at ...` |
| 28:30 | Arthur-Turn mit summarizeForParent-Summary |
| 29:00 | Eddie liefert finale Antwort an User (inkl. Pfade) |

## Erfolg vs. Failure

**Erfolg:**
- 5 Einträge unter `essay/...md` im Mongo des neuen Projekts.
- `PERSISTING wrote recipe ... 0 recoveries`.
- `Slartibartfast id='...' DONE` (kein FAILED/STOPPED).
- Eddie-Reply enthält die Pfade oder eine "Aufsatz fertig in
  essay/..."-Formulierung — **nicht** „leider wurde kein Text
  erzeugt".

**Bekannte Failure-Modes (vor den Fixes):**
- `DocumentAlreadyExistsException` in persist-final-essay-Phase →
  gefixt durch `doc_write_text` (upsert) in
  `kits/writing/.../recipes/writing.yaml`.
- ValidatingPhase rejected, Recovery-Loop → gefixt durch
  PathCriteriaLifter + `RULE_PATH_OUTPUTS_PERSISTED`.
- Arthur-Halluzination „worker hat nichts geliefert" post-DONE →
  gefixt durch `SlartibartfastEngine.summarizeForParent`-Override
  (Markdown-Summary + Output-Pfade aus `acceptanceCriteria`).
- Ford 8-tool-iteration cap exhausted in persist-Phase → gefixt
  durch STRICT-2-call-Budget-Pattern in `writing.yaml`-proposingHints.

## Den Run abbrechen

Falls der Run hängt oder du nicht 30 Min warten willst:

```bash
# alle laufenden Slart/Vogon/Ford für den User killen
curl -s -X POST 'http://127.0.0.1:8766/debug/input' \
  -H 'Content-Type: application/json' \
  -d '{"line":"kill alle laufenden Prozesse"}'

# oder Brain killen
pkill -f 'vance.brain.VanceBrainApplication'
```

`pendingMessages` der betroffenen Prozesse bleiben dann zurück; beim
Brain-Restart werden sie über den `EngineMessageReplayer` reactivated.
Wenn du das vermeiden willst, vor dem nächsten Run die Projekte per
Mongo droppen.

## Beobachtung im Frontend

Foot zeigt während des Runs:
- Eddie's „Ich kümmere mich um die Aufgabe…"-Stub.
- Process-Observe-Stream von Slart (Phase-Updates via Working-WS).
- Nach DONE: Eddie's Abschluss-Reply (gesprochen, falls TTS aktiv).

Die fertigen Essay-Dateien sind über Foot per `doc_list` /
`doc_read` im Projekt-Scope sichtbar — oder über die Web-UI
(`vance-face` → Documents-Editor) im neuen Projekt.
