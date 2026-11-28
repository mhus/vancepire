# Tool-Surface-Audit — Bedienung & Auswertung

Werkzeuge, um **Design-Defekte der Agent-Tool-Oberfläche** zu finden: überlappende Bedeutung,
irreführende/mehrdeutige Descriptions, fehlende „use X not Y"-Abgrenzung, undokumentierte Parameter.
Es geht um Fehler in **Vance**, nicht um Modell-Qualität (das ist `qa/benchmark`). Konzept:
`planning/archive/tool-surface-audit.md`. Offene Folge-Aufgaben: `planning/archive/tool-surface-followups.md`.

## Die vier Bausteine

| Test | Lane | Zweck | Kosten |
|---|---|---|---|
| `ToolSurfaceLintITTest` | `it` (**Gate**) | objektive Lint-Regeln — bricht den Build | keine (kein LLM) |
| `ToolSurfaceDumpE2ETest` | `manual` | roher Dump der Oberfläche | keine |
| `ToolSurfaceAuditE2ETest` | `manual` | Report: Overlap-Ranking + Lint-Findings | keine |
| `ToolSurfaceCriticE2ETest` | `manual` | LLM-Kritiker über den Katalog | **LLM-Tokens** |

Quelle der Oberfläche: `ServerToolService.listAll(tenant, "_tenant")` — dieselbe, die MCP `tools/list`
liefert (Server-Tools; Kind-/Skill-/Client-Tools sind projekt-/session-scoped und hier noch nicht drin).

## Starten

```bash
# Harter Gate — läuft automatisch in der kostenlosen it-Lane:
scripts/qa.sh                          # (unter vielen anderen) ToolSurfaceLintITTest

# On-Demand-Läufe (@Tag("manual") — nur direkt per Namen):
scripts/qa.sh ToolSurfaceDumpE2ETest    # dump  -> target/tool-surface/tool-surface.{md,json}
scripts/qa.sh ToolSurfaceAuditE2ETest   # A/report -> target/tool-surface/tool-surface-audit.{md,json}
scripts/qa.sh ToolSurfaceCriticE2ETest  # B/LLM  -> target/tool-surface/tool-surface-critic.{md,json}
```

Ergebnisse landen unter `qa/ai-test/target/tool-surface/` (nicht versioniert, wird pro Lauf neu erzeugt).
`ToolSurfaceCriticE2ETest` **braucht LLM-Credentials** (`confidential/init-settings.yaml`) und wird beim
direkten Aufruf mit aktiven Creds gestartet; ohne Provider `skipped` (Assumption).

## Auswertung — was bedeutet was

### `ToolSurfaceLintITTest` (Gate, objektiv)
Prüft drei Regeln, die **immer** gelten müssen: (1) keine leere Description, (2) keine zwei Tools mit
byte-identischer Description, (3) jeder `required`-Param ist in `properties` deklariert.
- **Rot = echter Defekt.** Ein neues/geändertes Tool hat eine Regel verletzt → **Tool fixen, Gate nicht
  aufweichen.** Die Fehlermeldung nennt die Übeltäter.

### `ToolSurfaceAuditE2ETest` (A — deterministisch, Report)
- **`high-overlap-pair`** (lexikalischer Jaccard): **keine Bugs**, sondern „prüft die Abgrenzung dieser
  Paare". `same family` (z.B. `file_*` untereinander) ist meist harmlos (Familie teilt Vokabular);
  **cross-family** mit hohem Wert ist verdächtig.
- **`param-without-description`**: echte Qualitätslücke → Description ergänzen (siehe Follow-up Task 2).
- **`blank-description` / `duplicate-description` / `required-not-in-properties`**: das sind die
  Gate-Regeln; hier nur zur Übersicht (aktuell 0).

### `ToolSurfaceCriticE2ETest` (B — LLM-Kritiker, Report)
Das Modell liest den ganzen Katalog und nennt verdächtige Paare / irreführende Descriptions / fehlende
Disambiguatoren, jeweils mit Fix-Vorschlag.
- **Meinung, kein Urteil:** B hat **False Positives** und kann Details falsch zitieren → **jeden Befund
  gegen die echte Description verifizieren**, bevor man fixt.
- **Höchster Wert:** Paare, deren **beide** Tools `primary` sind (die trifft der Agent upfront), und
  Befunde, die A **unabhängig** bestätigt (zwei Methoden → hohe Konfidenz).

## Wichtige Einschränkungen
- **Nur `primary` Tools** werden dem Modell upfront gezeigt (aktuell 113/280); der Rest kommt erst über
  `find_tools`/`describe_tool`. A/B laufen bislang über **alle** Server-Tools — breiter als die Realität.
  Ein primary-only Re-Audit ist Follow-up Task 1.
- A ist deterministisch (rein lexikalisch, keine Embeddings in v1). B ist modellabhängig (deshalb
  `manual`, nicht in der Lane, und kostet Tokens).
- Kind-/Skill-/Client-(Foot-)Tools fehlen noch (dynamisch/scoped) — spätere Ausbaustufe.
