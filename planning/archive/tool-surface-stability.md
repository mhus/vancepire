# Plan — Tool-Surface-Stabilität über Turns (OpenAI-Präfix-Cache)

> **Status:** offen / nicht begonnen. Hervorgegangen aus der Prompt-Cache-
> Analyse vom **2026-09-17** (Session `sess_72e645f6fdeb499694fbc5c1ac0fa694`,
> Arthur auf `deepseek-v4-pro` über Cortecs). Ergänzt
> `readme/tool-surface-budget.md` und `specification/public/server-tools.md`
> §14 — das Budget funktioniert wie designt, aber die **Turn-zu-Turn-
> Stabilität** der Fläche ist nirgends garantiert, und genau die braucht der
> implizite Präfix-Cache des OpenAI-Wire.

## Motivation

Der OpenAI-Wire (DeepSeek, alle OpenAI-kompatiblen Gateways, coding-proxy)
cacht **implizit**: Blockweise über den Token-Strom **ab Position 0** —
Tool-Definitionen zuerst, dann Messages. Weicht der Anfang ab, ist der ganze
Cache weg, egal wie identisch der Rest ist. Live gegen Cortecs gemessen
(2026-09-17):

| Test | `cached_tokens` |
|---|---|
| Identischer 2176-Token-Prompt, sofort wiederholt | 2048 (von 2176) |
| Identischer Prompt nach 6 Minuten (TTL) | 2048 — TTL kein Faktor |
| Gleicher Inhalt, erste ~14 Tokens abweichend | **0** |
| ~30k-Token-Tool-Block + 14.7k Messages, wiederholt | 33.280 (Volltreffer) |
| Streaming statt Non-Streaming | unverändert Hit |

Vances bestehende Cache-Optimierung (STATIC/DYNAMIC-System-Blöcke,
`cache_control`-Marker, zweigeteilter Discovery-Block) schützt die
**Messages** — und die stehen: die erste System-Message des Arthur-Turns
war über alle Turns **byte-identisch** (115.808 Zeichen, per Trace-Diff
verifiziert). Aber der Token-Strom beginnt mit dem **`tools`-Array**, und
das ist pro Turn volatil. Ergebnis: **null Cache-Hits trotz identischer
Prompts** — bei 40k+ Input-Tokens pro Turn der größte verpasste Sparhebel
im System.

## Befunde (Session 2026-09-17, alle belegt)

Arthur-Turns, Messages über alle Turns nahezu identisch (~42k Tokens),
`prompt_tokens` aber:

| Turn (UTC) | prompt_tokens | Tool-Anteil (Differenz) | cacheRead gebucht |
|---|---|---|---|
| 12:31:16 | 75.441 | ≈ 33,5k | 0 |
| 12:32:42 | 47.257 | ≈ **5,6k** | 0 |
| 12:42:26 | 76.925 | ≈ 35k | 0 |

Drei Ursachen, alle im Code nachgewiesen:

### B1 — Budget-Demotion pro `tools()`-Aufruf, mit mutierenden Inputs

`DefaultThinkEngineContext.tools()` klassifiziert **bei jedem Action-Loop-
Iterieren** neu (`ContextToolsApi.classify` → `ToolTriage`). Log-Beleg
(14:42:20, Instanz PID 10997):

```
Tool-surface budget: 176 → 127 schemas (maxTools=128 reserved=1)
demoted 49 tool(s) in families [workpage, video, tree, sheet, scheduler,
records, pdf, list, kanban, journal, issue, image, hook, gtd, graph,
finance, event, data, slack_rest]
```

In diesem Projekt ist das der **Dauerzustand** (176 > 127 Cap). *Welche*
Familien demotet werden, entscheidet das Ranking innerhalb der Tier — und
die Demand-Zähler (`tool_usage_stats`) mutieren **nach jedem Call**. Die
Dokumentation schützt Sortierung (alphabetisch) und Discovery-Block
(zweigeteilt) — aber **Mitgliedschafts-Änderungen busten den Array-Präfix
trotzdem**: `slack_rest` raus statt `gmail_rest` ⇒ jede alphabetische
Position dahinter verschiebt sich ⇒ Cache komplett weg. Der Entwurf dachte
an den Anthropic-Marker, nicht an den OpenAI-Array-Präfix.

### B2 — Pack-Tools werden pro `tools()`-Aufruf neu materialisiert

`ServerToolRegistry` cached nur die **Configs**; das Bauen der Tool-Objekte
läuft bei jedem Call durch die Factory (Kommentar in der Klasse: „every
call re-runs `factory.create(doc, ctx)`"). Beleg: **8.082 Factory-Logzeilen
in 35 Minuten** — inkl. OpenAPI-Spec-Fetch von `api.slack.com` und
MCP-Handshakes, pro Iteration. Das ist zugleich ein Performance-Problem
und die Quelle von B3.

### B3 — Fail-Open pro Pack ändert still die Turn-Oberfläche

`ServerToolRegistry.listAll`: „a broken pack (unreachable OpenAPI spec,
missing MCP binary) must NOT take down the whole project's tool list —
the engine's turn proceeds" — `skipping broken tool`, WARN, weiter.
Ein Netz-Hickser beim Spec-Fetch lässt die Pack-Tools **still aus der
Fläche fallen**. Das erklärt den 47k-Turn (12:32:42): Messages identisch,
~123 Pack-Tools weg, Array kollabiert auf ~20-50 Tools. Konsequenz:
Cache-Miss **und** das Modell sieht eine andere Oberfläche. Fail-Open ist
für die Turn-Robustheit richtig — aber es darf sich nicht auf die
**deklarierte Fläche** auswirken, nur auf die Aufrufbarkeit.

## Ziel (Soll-Semantik)

Die Tool-Fläche eines Think-Process ist **turn-stabil**:

1. Sie darf **wachsen**: Aktivierung bisher passiver Tools
   (`activatedDeferred`, Discovery) und Skill-Tools (`withAdditional`) —
   additiv.
2. Sie darf **schrumpfen, nur wenn der Cap neu anschlägt**: Wachstum
   drückt die Fläche über `maxTools` ⇒ **ein** Budget-Schnitt (mit
   sinnvollem Ranking), danach wieder eingefroren.
3. **Kein permanentes Umsortieren/Demoten** zwischen Turns. Demand-Ranking
   entscheidet nur über den jeweiligen *einen* Schnitt, nicht jeden Turn
   neu.


Mode-Wechsel (Plan-Mode: PLANNING → EXECUTING innerhalb eines Turns)
ändern die Fläche legitim — der Tool-Filter wird bewusst pro Mode neu
aufgelöst (siehe Klassen-Javadoc von `DefaultThinkEngineContext`). Mode
ist deshalb ein **expliziter Neu-Frier-Grund**, kein stiller Drift.

**Umsetzungs-Constraint (bei P2-Vorbereitung 2026-09-17 festgestellt):**
`DefaultThinkEngineContext` wird **per Turn** erzeugt — Freeze-State kann
nicht auf der Context-Instanz leben, sondern braucht einen process-keyed
Store (Service). Freeze-Fingerprint: `(processId, mode, boundProfile,
engineRoles, Budget-Limit, ObservedToolLimitRegistry.version, baseAllowed)`.
## Vorgehen (Phasen)

**P0 — Trace-Instrumentierung (Basis, ~1h).** Tool-Anzahl +
serialisierte Schema-Bytes pro Request in den LLM-Trace (`LlmTraceDto`,
Traces speichern heute nur Messages). Macht Drift sichtbar und die
Verifikation von P2 messbar. Verifikationsmetrik für alles Weitere:
`cacheReadTokens` im Usage-Ledger (seit 2026-09-17 auf dem OpenAI-Wire
gebucht, Commit `83aec30ce`) — der Präfix-Cache wird zur Kennzahl.

**P1 — Materialisierungs-Cache (~½ Tag).** `ResolvedTool`/`ServerToolRegistry`:
Factory-Ergebnis pro Config cachen; Invalidierung über den bestehenden
`invalidate()`-Pfad (Config-Change, `ServerToolDocumentListener`). Effekte:
B2 und B3 verschwinden — ein Pack-Fehler beim Aufruf trifft nur noch die
**Ausführung** (ToolException), nicht mehr die **deklarierte Fläche**;
die Netz-Fetches laufen nur noch bei Materialisierung/Invalidierung.

**P2 — Demand-Ranking pro Process einfrieren (implementiert 2026-09-17, Commits
`0661c65e7`+).** Implementiert ist der schlankere Weg: nicht die ganze
Classification einfrieren, sondern die **flüchtigen Ranking-Inputs des
Budgets**. `ToolBudgetService.forProcess()` pinnt den Demand-Snapshot
pro `(tenant, processId, role)` für die Lebensdauer des Processes
(`frozenDemand`, LRU-bounded) — damit re-rankt der Budget-Schnitt nicht
mehr pro Turn, und `classify` bleibt die eine Wahrheitsquelle für alle
Wachstumspfade (Aktivierung live via Recency, Re-Fit bei `withAdditional`,
Mode-Wechsel löst den Filter legitim neu auf). Live bleiben: Limit,
Aktivierungs-Recency, Filter. Gefroren: Demand.

**Verblieben (B4, noch offen):** `primaryAsLc4j()` suffixed Tool-
Beschreibungen mit Health-Status (`toolHealthService`) — ein Health-Flip
ändert die Schemas mid-process. B4 prüfen, ob Health-Suffixe demotiert
bzw. in den dynamischen Discovery-Block verschoben werden; dann ist der
Token-Strom vollständig turn-stabil.

**P3 — Doku syncen.** `specification/public/server-tools.md` §14
(Turn-Stabilität als Vertragskante ergänzen — Mitgliedschaft ist
pro Process konstant, Ranking nur im Schnitt-Moment),
`readme/tool-surface-budget.md`, `agent/subsystems.md`-Eintrag aktualisieren.

**P4 — Verifizieren.** Unit-Tests: Freeze-Semantik (gleicher Process,
mehrere `tools()`-Aufrufe ⇒ identische Classification; Aktivierung wächst
additiv; Cap-Überlauf beim Wachstum ⇒ genau ein Schnitt). Live: zwei
konsekutive Arthur-Turns auf DeepSeek müssen `cacheReadTokens > 0` buchen
und das `tools`-Array (P0) byte-identisch sein.

## Risiken / offene Fragen

- **Freeze-Staleness:** Ein mid-Process neu konfiguriertes Tool erscheint
  erst nach dem nächsten Freeze-Event. Trade-off bewusst: Config-Change-
  Events existieren und triggern Neu-Frierung — stiller Drift gibt es
  danach nicht mehr, nur explicit invalidation.
- **Verlorene Per-Turn-Adaptivität des Budgets:** Gewollt. Das Ranking
  verliert die Fähigkeit, sich jeden Turn neu zu sortieren — genau das
  ist der Bug. Innerhalb eines Schnitts bleibt das Ranking voll wirksam.
- **`ObservedToolLimitRegistry` lernt mid-Process neu:** Bump triggert
  Neu-Frierung (einmalig, dann stabil). Der Resilient-Layer schaltet die
  Chain weiterhin nicht bei Tool-Limit-Fehlern weiter (bestehendes Design).
- **Arbeitsteilung Freeze vs. Anthropic-Marker:** Das Freeze hilft beiden
  Wires; die STATIC/DYNAMIC-Blocklogik bleibt unverändert und wird durch
  P2 erst voll wirksam (Marker auf statischem Block hilft nichts, wenn
  das Array davor wandert).
- **Offen:** Freeze-Scope per Process oder per Session? Processes sind
  kurzlebig — ein Session-Scope amortisiert den Cache besser, verliert
  aber Rezept-/Mode-Wechsel-Schärfe. Empfehlung: per Process v1; Messen,
  ob Session-Ausbreitung den Aufwand lohnt.

## Abgrenzung

- **Nicht** Teil dieses Plans: die Cache-Aware-TokenUsage-Bridge für
  OpenAI/Gemini (fertig, Commit `83aec30ce`), die STATic/DYNAMIC-Block-
  Optimierung (funktioniert, siehe `planning/archive/prompt-caching.md` /
  `cache-layout-audit`-Archiv) und die **Flächengröße** selbst —
  176 Schemas ≈ 33k Tokens sind auch bei perfektem Cache ein Kostenfaktor;
  das Verkleinern der Arthurschen Primär-Fläche ist der ältere, offene
  Track `planning/archive/arthur-tool-manifest-slimming.md` und bleibt
  davon unberührt.
- **Keine** Änderung am Fail-Open-Prinzip selbst — nur daran, *was* es
  beeinträchtigen darf (Ausführung, nie die deklarierte Fläche).


## Follow-up aus derselben Analyse: Implicit-Cache-Erkennung

Die Cortecs-Pro-Route meldet `prompt_tokens` nur als uncached Tail und
keine `cached_tokens` — der Cache arbeitet dort (Replay-Belege: 78k → 226
berichtet), aber die Ersparnis bleibt unsichtbar. Vance-seitig nicht als
Messung behebbar; gelöst als generische, klar gekennzeichnete **Schätzung**:
`ImplicitCacheEstimator` (Lücke zwischen Request-Volumen und gemeldetem
Input, keine `CacheAwareTokenUsage`, 50%-Schwelle + 1000-Token-Floor) →
`implicitCacheReadTokens` durch den Ledger bis ins Usage-Tab, ohne
Kostenanteil. Spezifikation: `specification/public/prompt-caching.md` §7.3.
## Testing

- P0: Trace-Feld pro Request sichtbar (Tool-Count, Schema-Bytes).
- P2: Unit-Tests zur Freeze-Semantik (Identität über Turns, additives
  Wachstum, einmaliger Cap-Schnitt, Neu-Frierung auf Limit-Learn und
  Config-Event).
- P4 live: `cacheReadTokens > 0` auf konsekutiven Turns; byte-identisches
  `tools`-Array im Trace; Demotion-Log zeigt genau einen Schnitt pro
  Freeze-Zyklus.
