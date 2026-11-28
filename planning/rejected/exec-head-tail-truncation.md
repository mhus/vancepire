# Exec Tool Output: HEAD_TAIL-Truncation

> Status: **Draft 2026-06-25.** Kleiner, fokussierter Fix in
> `ExecJobRenderer`. Kein neues Interface, kein Eingriff in
> `ToolResultStorage`. Eine Datei + ein Test.

## Problem

`work_exec_run` / `client_exec_run` rendern `stdout`/`stderr` über
`ExecJobRenderer` mit HEAD-only Truncation (Cap default 8.000 chars,
`ExecProperties#inlineOutputCharCap`). Bei Shell-Output sitzt die
relevante Info — Exit-Status, Stack-Trace, Compile-Fehler — am **Ende**.
HEAD-Cut zeigt dem LLM nur harmlose Startup-/Setup-Zeilen; der eigentliche
Fehler bleibt unsichtbar, bis das LLM mit `tail -N <stdoutPath>` nachzieht.

Zweiter Roundtrip kostet Tokens und Latency für eine Info, die wir
billig im ersten Render mitliefern könnten.

## Lösung — HEAD_TAIL split

`ExecJobRenderer#truncate` schneidet ab `inlineCap` Länge in zwei
Fenster:

- **Head:** erste `headBudget` chars — Startup-Zeilen, oft sind das die
  ersten Log-Lines die Setup-Status zeigen.
- **Tail:** letzte `tailBudget` chars — wo die Fehler stehen.
- **Sentinel** dazwischen: `\n…[truncated, N chars omitted]\n`.

Default-Split: **20 % Head / 80 % Tail.** Shell-Tools sind in der
Praxis tail-heavy. Bei `inlineCap=8000` heißt das ~1.6 K Head + ~6.4 K
Tail + Sentinel. Wenn die Gesamtlänge ≤ `inlineCap` bleibt: kein
Split, kein Sentinel — Output wie heute.

Implementierungs-Skizze in `ExecJobRenderer`:

```java
private static String truncate(String s, int max) {
    if (s == null) return "";
    if (s.length() <= max) return s;
    int headBudget = max / 5;            // 20 %
    int tailBudget = max - headBudget;   // 80 % minus Sentinel-Länge
    int omitted = s.length() - headBudget - tailBudget;
    return s.substring(0, headBudget)
            + "\n…[truncated, " + omitted + " chars omitted]\n"
            + s.substring(s.length() - tailBudget);
}
```

Schnittpunkt liegt an Byte-Offsets, nicht an Zeilengrenzen — gut genug.
`stdoutPath`/`stderrPath` zeigt weiter auf die volle Datei; das LLM
kann jederzeit `sed -n 'A,Bp'` für präzises Paging nutzen.

## Was sich NICHT ändert

- Kein neues `TruncationMode`-Enum, kein `Tool.truncationMode()`-Method
  auf dem `Tool`-Interface. Genau ein Tool braucht TAIL — kein Grund
  für ein Cross-Cutting-Refactor.
- `ToolResultStorage` bleibt unangetastet. Exec liegt mit 8 K
  Inline-Cap unterhalb des 32-K-Storage-Thresholds, der Outer-Net-Pfad
  wird durch Exec ohnehin nicht getriggert.
- `WebFetchTool` (HEAD korrekt — Titel, Intro) und `ImapClient`
  (HEAD korrekt — Subject, Body-Start) bleiben wie sie sind.
- `hint`-Text bleibt — Anweisung an LLM für Paging via
  `stdoutPath`/`stderrPath` bleibt richtig.

## Code-Touchpoint

| Datei | Änderung |
|---|---|
| `vance-brain/src/main/java/de/mhus/vance/brain/tools/exec/ExecJobRenderer.java` | `truncate(...)` von HEAD auf HEAD_TAIL-Split |

Ein Datei-Diff, ~10 Zeilen. Kein API-Break. Kein Migration-Notizzettel.

## Tests

In `vance-brain/src/test/.../tools/exec/ExecJobRendererTest.java`:

- `truncate_shortOutput_returnedUnchanged` — Input ≤ Cap unverändert.
- `truncate_longOutput_keepsHeadAndTail` — Head-Prefix + Tail-Suffix
  beide enthalten, Sentinel dazwischen, Gesamtlänge ≤ Cap + Sentinel.
- `truncate_longOutput_omittedCountMatches` — Sentinel-Count =
  `total - head - tail`.
- `truncate_nullOrEmpty_returnsEmpty` — Robustness wie heute.
- `render_truncatedFlag_setWhenAnyStreamOverCap` — `truncated=true`
  + `hint` weiter gesetzt.

Keine Spring-Context-Tests, kein Mongo, kein Integrationstest — pure
Logik in einem `final class` mit privater Methode via Render-Path.

## Offene Mini-Frage

**Split-Ratio konfigurierbar?** YAGNI. 20/80 ist die Default-Heuristik
für Shell-Output. Wenn jemand das tunen will, ist es ein 2-Zeilen-Patch
in `ExecProperties`. Bis dahin: hardcoded Konstante in
`ExecJobRenderer`.

## Bezug

- `vance-brain/src/main/java/de/mhus/vance/brain/tools/exec/ExecJobRenderer.java`
- `vance-brain/src/main/java/de/mhus/vance/brain/tools/exec/ExecProperties.java` (Cap-Default 8.000)
- `planning/rejected/tool-output-truncation-modes.md` (verworfener Vorgänger-Plan,
  inkl. Interface-Refactor und Line-Budget — beides nicht nötig)
