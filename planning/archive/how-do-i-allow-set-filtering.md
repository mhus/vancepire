# Discovery-Filter nach Engine-Allow-Set (`how_do_i`)

> Status: **PRODUKTIV 2026-06-20.** Implementiert in
> `CatalogFilter` + erweitertem `SourceCatalogBuilder` +
> 5-arg-Variante von `DiscoveryService.discover(...)`. `HowDoITool`
> liest `ContextToolsApi.allowed()` aus dem ToolBus und reicht es
> durch. Manuals tragen optional ein `requires-tools`-Header-Feld
> (siehe `specification/public/prompts-and-manuals.md` §3). Tests:
> `CatalogFilterTest` + bestehende `HowDoIToolTest` /
> `DiscoveryServiceTest`. Dieses Dokument bleibt als Design-Notiz.
>
> Auslöser: Live-Session 2026-06-20
> mit Frankie+coding. `how_do_i` schlug `research_investigate` vor
> (Score 0.8, valider Hit) — aber das Tool war nicht in Frankies
> Engine-Allow-Set. Der LLM rief es trotzdem auf, bekam einen
> `Tool 'research_investigate' is not available to this engine`-
> Fehler und antwortete dem User mit "das geht nicht". Schlechte
> UX und das eigentliche Problem ("ich brauche Recherche") wurde
> verschleiert.
>
> Workaround heute: das jeweilige Recipe nimmt die Tools via
> `allowedToolsAdd` mit auf (so wie wir's für `coding.yaml` mit
> `research_*` / `web_*` gemacht haben). Aber das löst nur das
> Symptom — der Discovery-Service kennt das Allow-Set nicht und
> schlägt weiter Tools / Manuals vor, die der Engine im aktuellen
> Recipe nicht zur Verfügung stehen.

## 1. Zwei Filter-Achsen

### 1.1 Tool-Suggestions

`how_do_i` returnt `alternatives` mit `type: "tool"` plus
`name: "research_investigate"`. Der LLM darf erwarten, dass ein
vorgeschlagenes Tool **aufrufbar** ist — sonst ist die Suggestion
Schrott.

**Fix:** `DiscoveryService` filtert vor LLM-Call oder nach
LLM-Antwort alle `type: tool`-Entries raus, deren Name nicht in
`ContextToolsApi.allowed()` (Primary ∪ Deferred) ist.

Performance-fragerichtig: kann der Catalog pro Engine cached
werden oder muss man nachträglich filtern?
- Heute: `SourceCatalogBuilder.build(tenantId, projectId)` —
  cache key ist `(tenant, project)`. Kein Engine-Bezug.
- Engine-Cache wäre `(tenant, project, engineAllowSetHash)` —
  N× mehr Cache-Buckets. Vermutlich vertretbar (~10 Engines max),
  aber komplexer.
- **Pragmatisch**: Catalog bleibt engine-agnostic im Cache, der
  DiscoveryService **post-filtert** das LLM-Output gegen das
  aktuelle Allow-Set. Pro Call ein billiger Set-Contains.

### 1.2 Manual-Suggestions

`how_do_i` returnt auch `type: "manual"` Suggestions. Ein Manual
das den Umgang mit Tools beschreibt, die der aktuelle Worker
nicht hat, ist genauso schädlich — der LLM lädt das Manual, liest
"call X", versucht X zu callen, scheitert.

**Vorschlag:** Manual-Header (kein YAML, einfacher Key-Value-Block
zwischen `---`-Linien, siehe `specification/public/prompts-and-manuals.md`
§3) um optionales Feld erweitern:

```markdown
---
audience: eddie
triggers: keyword1, kw2
summary: Wie du Sache Z machst.
requires-tools: research_investigate, web_fetch
---
```

Semantik: wenn **eines** der gelisteten Tools im aktuellen Engine-
Allow-Set fehlt → Manual wird aus den `how_do_i`-Suggestions
gefiltert und auch nicht in den Catalog für den Discovery-LLM-Call
gemerget.

Feld optional — fehlend = keine Bedingung (= "passt für alle").
Komma-separierte Liste.

## 2. Datenfluss

Wo das hingehört:

| Schritt | Heute | Mit Filter |
|---|---|---|
| `SourceCatalogBuilder.build(tenant, project)` | sammelt alle Manuals + Tools | unverändert (engine-agnostic, gecacht) |
| `DiscoveryService` baut Catalog für den `how_do_i`-LLM-Call | reicht den vollen Catalog rein | filtert Catalog gegen `ContextToolsApi.allowed()` und Manual-`requires-tools` **vor** dem LLM-Call |
| LLM-Output (`alternatives`) | unverändert | optional zusätzliches Sanity-Check post-filter (Defence in Depth) |

Pre-Filter ist sauberer: LLM sieht nur was es wirklich aufrufen
darf, kann nicht halluzinieren.

## 3. Manual-Header — Spec-Status

`specification/public/prompts-and-manuals.md` §3 erlaubt schon einen
optionalen Manual-Header (`audience`, `triggers`, `summary`)
zwischen `---`-Fences. **Wichtig:** das ist **kein YAML** —
sondern ein eigenes einfaches Key-Value-Format (eine Zeile pro
Feld, keine Listen, kein Nesting). Kein YAML-Parser nötig, keine
Quoting-Regeln.

CLAUDE.md hatte das fälschlich als Anti-Pattern markiert
("YAML-Frontmatter") — wurde 2026-06-20 korrigiert.

Neues Feld dokumentieren:
```markdown
requires-tools: tool1, tool2     # optional, comma-separated
```

Manuals ohne das Feld bleiben sichtbar (= "passt überall").
Bestehende Manuals brauchen kein Refit; das Feld kommt ad-hoc
beim nächsten Edit dazu wenn relevant.

## 4. Code-Touchpoints

| Datei / Pfad | Aktion |
|---|---|
| `SourceCatalogBuilder.appendManuals` | Manual-Header parsen (sollte schon existieren für `triggers`/`summary`), `requires-tools` extrahieren, an die `CatalogSnapshot` weiterreichen (Manual-Metadata-Map) |
| `DiscoveryService.invoke` | Vor LLM-Call: Catalog gegen `ContextToolsApi.allowed()` filtern — Tools entfernen, Manuals deren `requires-tools` nicht voll erfüllt sind entfernen |
| `specification/public/prompts-and-manuals.md` §3 | Neues Header-Feld dokumentiert (erledigt 2026-06-20) |
| `CLAUDE.md` | Anti-Pattern-Listen-Eintrag korrigiert (Manual-Header ist erlaubt, nicht verboten) (erledigt 2026-06-20) |
| Tests: `DiscoveryServiceTest` (sollte existieren) oder neuer Allow-Set-Filter-Test | Mock-Allow-Set + Mock-Catalog → Filter-Verhalten |

## 5. Aufwand

| Stück | Aufwand |
|---|---|
| Frontmatter-Parsing erweitern | ½ Tag (falls schon vorhanden für `triggers`) |
| DiscoveryService Pre-Filter | 1 Tag (Set-Contains-Filter + sauberer Catalog-Rewrite) |
| Tests | 1 Tag |
| Spec/Doku updates | ½ Tag |
| **Summe** | **2-3 Tage** |

## 6. Out of Scope

- **Engine-Cache pro Allow-Set** — Pre-Filter post-build reicht;
  Optimierung wenn Discovery-Latenz zum Problem wird
- **Manual-Filter nach `audience: <engine>`** — existiert schon
  laut Spec; wenn nicht implementiert, separates Item
- **Recipe-spezifisches `requires-tools` im Manual** — z.B. "nur
  wenn `recipe: coding` aktiv ist". Engine-Allow-Set deckt 95 %
  ab (Recipe-Tools sind eh in der Allow-Set); zusätzliche
  Recipe-Bedingung ist YAGNI

## 7. Bezug

- `specification/public/how-do-i.md` — DiscoveryService-Architektur
- `specification/public/prompts-and-manuals.md` §3 — Manual-Frontmatter
- `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/discovery/`
- Live-Session-Log 2026-06-20 (Frankie + coding mit
  `research_investigate`-Suggestion)
