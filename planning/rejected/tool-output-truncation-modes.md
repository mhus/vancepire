# Tool-Output-Truncation: Head/Tail-Modes + Line-Budget

> Status: **Draft 2026-06-20.** Backlog. Eigenständige Verbesserung an
> `ToolResultStorage` — kein Rewrite, additive Erweiterung. **Engine-
> Health-Thema, engine-agnostisch.** Profitiert alle Engines (Arthur,
> Eddie, Ford, Marvin, …) gleichermaßen.
>
> Drei konkrete Lücken bei `ToolResultStorage`: keine head-vs-tail-
> Unterscheidung, reines Byte-Budget statt Line-Budget, keine bounded
> Streaming-Accumulation. Die ersten beiden sind ein-Sprint-Wins, das
> dritte braucht eine separate Diskussion.

## Stand heute

`ToolResultStorage` (`vance-brain/src/main/java/de/mhus/vance/brain/tools/ToolResultStorage.java`)
löst das Grundproblem schon:

- Threshold-basierte Persistierung: `vance.tool.outputTruncation.threshold` (Default 32 KB)
- Stub-Map mit `_truncated`, `_originalSize`, `_resultId`, `_preview`, `_message`
- LLM lädt Vollinhalt via `tool_result_read(id=...)` (siehe `ToolResultReadTool`)
- Session-scoped Storage unter `~/.vance/<tenant>/<session>/tool-results/<uuid>.txt`
- Pfad-Sanitisation + Cross-Session-Read-Schutz

Das deckt ~80 % des Use-Cases. Was fehlt sind drei konkrete Verbesserungen:

## Lücke 1 — Preview ist immer Head, auch wenn Tail informativer wäre

Heute: `serialized.substring(0, min(len, PREVIEW_BYTES))` — die ersten 2 KB.

Sinnvoll wäre eine Tool-spezifische Unterscheidung:

| Modus | Verwendung | Begründung |
|---|---|---|
| `head` | `read`, `find`, `grep`, `ls`, `document_read`, `manual_read` | Wichtige Info am Anfang |
| `tail` | `shell_run`, `script_run`, `python_run`, `client_exec_*` | Fehler & Exit-Status am **Ende** |
| (kontextabhängig) | `web_fetch`, REST-Calls | je nach Tool |

**Symptom:** Ein 5-MB-Bash-Log mit Compile-Error in der letzten Zeile
landet als Preview = ersten 2 KB = harmlose Startup-Logs. Das LLM sieht
keinen Fehler, ruft `tool_result_read` → Token-Verbrennung für den
ganzen Tail-Path nur um an die Error-Zeile zu kommen.

### Vorschlag

`ToolResultPayload.truncateIfLarge` bekommt einen `TruncationMode`-Parameter:

```java
public enum TruncationMode {
    HEAD,     // first N bytes
    TAIL,     // last N bytes
    HEAD_TAIL // first N/2 + sentinel + last N/2 — for "I don't know"
}
```

Default bleibt `HEAD` (Backwards-compat). Der Aufrufer entscheidet pro
Tool-Call. Wo wird entschieden? Im `Tool.execute()` — das Tool weiß am
besten, ob sein Output Head- oder Tail-orientiert ist. Konkret:
`Tool`-Interface bekommt ein Default-Method:

```java
default TruncationMode truncationMode() { return TruncationMode.HEAD; }
```

Bash-artige Tools überschreiben auf `TAIL`. `ToolExecutor` propagiert
das in den `ToolInvocationContext` oder direkt in den
`ToolResultStorage.truncateIfLarge`-Call.

Im Stub kommt ein `_previewMode: "head" | "tail" | "head_tail"`-Feld
dazu, damit das LLM weiß was es sieht.

## Lücke 2 — Reines Byte-Budget, kein Line-Budget

Heute: `PREVIEW_BYTES = 2 * 1024`. Schneidet mitten in Zeile/Wort/
JSON-Token. Das LLM bekommt:

```
... ERROR processing /home/user/long-path-with-very-l
```

Sinnvoller wäre Line-orientierte Truncation: max N Zeilen ODER M KB,
schneidet immer an Zeilenende. Bei langer einzelner Zeile (>maxLineBytes):
ersetzt durch `[line truncated, X chars omitted]`.

### Vorschlag

Truncation-Logik wird Line-aware:

```java
public record TruncationBudget(int maxBytes, int maxLines, int maxLineBytes) {
    public static final TruncationBudget DEFAULT_PREVIEW =
            new TruncationBudget(2 * 1024, 50, 500);
}
```

Algorithm (Head-Mode):
1. Iteriere Zeile für Zeile bis `maxLines` oder `maxBytes` erreicht
2. Pro Zeile: kürze mit `[truncated]`-Marker wenn `> maxLineBytes`
3. Schneide am Ende immer an Zeilenende

Tail-Mode: reverse von hinten.

JSON-Output (kein Newline) fällt zurück auf reines Byte-Budget — das
ist OK, weil JSON-Tools ihren Output ohnehin selten >32 KB pushen.

Der `PREVIEW_BYTES`-Konstanten-Slot wird zu `PREVIEW_BUDGET` (Record-Instanz).

## Lücke 3 — Keine bounded Accumulation während laufender Execution

Idee eines `OutputAccumulator`: ein Streaming-Tool akkumuliert die
ersten N KB im RAM, danach geht alles in eine Temp-Datei. Am Ende:
Snapshot nimmt Head/Tail aus dem Buffer + ggf. aus der Datei.
**Keine OOM-Gefahr** auch bei mehreren GB Output.

Vance heute: Tools sammeln den kompletten Output im JVM-Heap, persistieren
erst am Schluss via `ToolResultStorage.truncateIfLarge`. Wenn ein
Shell-Tool 2 GB `cat /dev/urandom | base64`-Output produziert, ist
Heap weg, bevor je geschrieben wurde.

### Status

Das ist **kein** trivialer Fix — es betrifft die Tool-Implementierung,
nicht nur das Storage-Modul. Außerdem gibt es heute kein langes
Streaming-Tool im Brain (Bash läuft remote über `executePythonScript`,
JS in Hactar). Im aktuellen Tool-Inventar ist das noch nicht akut.

**Empfehlung:** Als separate Planning-Item aufnehmen wenn der erste
Long-Running-Streaming-Tool im Brain landet (z.B. `tail_log` oder
Live-Build-Output). Bis dahin: nicht bauen.

## Code-Touchpoints für Lücke 1 + 2

| Datei | Änderung |
|---|---|
| `ToolResultStorage.java` | `TruncationMode`-Enum, `TruncationBudget`-Record, Line-aware Truncation in `truncateIfLarge` |
| `ToolResultPayload.java` | optional `mode`-Feld (für Diagnostik) |
| `Tool.java` (Interface, `vance-toolpack`) | `default TruncationMode truncationMode() { return HEAD; }` |
| `DefaultThinkEngineContext.java` | Mode aus `Tool.truncationMode()` ziehen, an Storage durchreichen |
| Bash-/Shell-artige Tools | `truncationMode() = TAIL` überschreiben |
| `tool_result_read`-Tool | unverändert |

## Konfiguration

Neue Settings (alle mit Defaults, kein Tenant-Override v1):

```
vance.tool.outputTruncation.previewBytes=2048       # existing, renamed semantic
vance.tool.outputTruncation.previewLines=50         # NEW
vance.tool.outputTruncation.previewLineBytes=500    # NEW
```

`threshold` bleibt wie es ist (32 KB) — das ist eine andere Achse
(ab wann persistieren, nicht wie viel davon zeigen).

## Tests

In `vance-brain/src/test`:

- `ToolResultStorageTest`: Head- und Tail-Mode jeweils mit Multi-Line-Input,
  einer-langen-Zeile, JSON-ohne-Newline, leerem Result
- Line-Budget-Edge-Cases: genau `maxLines` Zeilen, eine Zeile = `maxBytes`,
  Mix
- Backwards-Compat: alter `head`-Only-Aufruf weiter funktioniert ohne Mode-Param

## Offene Fragen

1. **Soll der `_preview`-String einen `[…N bytes truncated]`-Marker am
   Schnittpunkt enthalten?** Hilft dem LLM zu verstehen, dass es nur
   ein Fenster sieht. Aufwand: minimal.
2. **`HEAD_TAIL`-Mode (Anfang + Ende, mit Lücke in der Mitte)** — wäre
   nur sinnvoll wenn man nicht weiß ob Head oder Tail relevant ist.
   Wahrscheinlich YAGNI.
3. **Wer entscheidet bei externen Tools (MCP, Robot-Protocol) den Mode?**
   Vorschlag: Default HEAD, optional über Tool-Manifest setzbar.
4. **Soll das Preview tail-anchored auch im JSON-Stub erscheinen?**
   Heute heißt das Feld `_preview` und ist immer Head. Bei Tail-Mode:
   neuer Key `_previewTail` oder weiter `_preview` mit Mode-Feld?
   Vorschlag: `_preview` bleibt, `_previewMode` daneben.

## Out of Scope

- Streaming/Bounded-Accumulation (Lücke 3) — eigenes Planning-Item
- Multi-Pod-Storage (S3 / shared volume) — siehe
  `planning/archive/brain-context-assembler.md` §7
- Tenant-/Project-Overrides für Truncation-Budgets — bisher kein Use-Case
- UI für Preview-vs-Vollanzeige in der Web-UI — Anzeige-Logik ist
  Frontend-Sache

## Bezug

- `vance-brain/src/main/java/de/mhus/vance/brain/tools/ToolResultStorage.java` (heutiger Stand)
- `planning/archive/brain-context-assembler.md` §7 (existierende Storage-Roadmap)
