# Agent Document — `agent.md` pro Projekt

> Ein Markdown-Dokument im **Projekt-Root**, das jedem Think-Process dieses
> Projekts beim Prompt-Aufbau mitgegeben wird: die stehenden Anweisungen für
> alle Agenten, die hier arbeiten — Konventionen, Vokabular, Hausregeln.
> Kein Tool-Aufruf, kein Hook, keine Registrierung: die Datei existiert, also
> steht sie im System-Prompt.
>
> Status: v1 produktiv. Implementierung in
> `vance-brain/.../memory/MemoryContextLoader.java` als eine Schicht des
> Memory-Blocks.
>
> Siehe auch [`prompts-and-manuals.md`](prompts-and-manuals.md) (Prompt-Disziplin,
> Manuals als On-Demand-Gegenstück), [`settings-system.md`](settings-system.md)
> (`memory.*`-Settings) und [`memory-compaction.md`](memory-compaction.md)
> (der Block, in dem es transportiert wird).

## 1. Zweck und Abgrenzung

`agent.md` beantwortet **eine** Frage: *was muss jeder Agent in diesem Projekt
wissen, bevor er das erste Wort liest?* Das Analogon ist die `CLAUDE.md` im
Repo-Root — Projektwissen, das nicht erarbeitet, sondern vorausgesetzt wird.

Vier Kanäle grenzen daran an und sind bewusst getrennt:

| Kanal | Frage | Ladezeitpunkt |
|---|---|---|
| **`agent.md`** | Wie wird in diesem Projekt gearbeitet? | immer, ungefragt |
| **Manual / Skill** | Wie geht *diese eine* Fähigkeit? | on-demand (`manual_read`) |
| **`memory.*`-Settings** | Tenant-/Projekt-Politik als Key-Value | immer, kaskadierend |
| **Persona / Facts** | Wer ist dieser Mensch, was hat er gesagt? | immer, aber aus `_user_<login>` |

Die Trennung ist eine Kostenfrage: `agent.md` wird bezahlt, ohne dass jemand
danach gefragt hat. Alles, was in der Mehrheit der Prozesse irrelevant ist,
gehört in ein Manual — dieselbe Faustregel wie für Engine-Prompts
(`prompts-and-manuals.md` §2).

## 2. Ort und Kaskade

Pfad: **`agent.md` im Projekt-Root**, Default-Konstante
`MemoryContextLoader.DEFAULT_AGENT_DOC_PATH`.

Aufgelöst über `DocumentService.lookupCascade` — **erstes-Treffer-gewinnt, kein
Merge**:

1. `agent.md` im Projekt
2. `agent.md` im `_vance`-Projekt des Tenants
3. Classpath-Default (aktuell **keiner** gebundelt — die Stufe existiert, ist
   aber leer)

Ein Projekt, das eine eigene `agent.md` schreibt, **ersetzt** damit die
tenant-weite. Das ist die Absicht: der Projekt-Autor soll nicht gegen eine
unsichtbare zweite Quelle anschreiben müssen. Wer tenant-weite Regeln braucht,
die ein Projekt nicht abschalten kann, nimmt `memory.*`-Settings — die
kaskadieren additiv.

**Warum nicht `_vance/agent.md`:** `_vance/` ist Reserved-Prefix
([`permission-system.md`](permission-system.md) R4) und verlangt zum Schreiben
ADMIN. Genau der WRITER, der die Konventionen seines Projekts pflegt, könnte die
Datei dann nicht mehr anfassen. Sie ist Nutzerinhalt, kein Konfigurations-Artefakt
— und liegt deshalb sichtbar im Root, wo sie auch im Dokumentenbaum und in
Suchen auftaucht.

## 3. Wer es liest

Jeder Think-Process, dessen Engine den Memory-Block zusammensetzt: **Arthur**,
**Eddie**, **Ford**, **Frankie**, **Trillian** (Control + User-Loop). Das
schließt **Worker** ein, und das ist beabsichtigt — der Worker ist der, der
schreibt; ein Coding-Worker ohne die Projektkonventionen ist genau der Fall, für
den man die Datei anlegt. Ein einzelner Worker-Typ, der sie nicht braucht,
schaltet sie in seinem Recipe ab (§5), statt dass der Code eine Klassengrenze
zieht.

**Nicht** gelesen wird sie von [`LightLlmService`](light-llm-service.md)-Calls
(Discovery, Follow-up, Titel-Generierung, Klassifikation). Das ist strukturell
und braucht keinen Filter: diese Calls haben keinen Think-Process und rufen den
Loader nie.

## 4. Form im Prompt

Der Inhalt reist im **Memory-Block**, einer *dynamischen* System-Message — also
hinter dem Prompt-Cache-Marker, damit ein Edit an `agent.md` nicht den
gecachten Engine-Prefix invalidiert. Überschrift je nach Kaskadenstufe:

```
## Agent Notes (agent.md)                       ← Projekt
## Agent Notes (from _vance: agent.md)          ← Tenant
## Agent Notes (system default: agent.md)       ← Classpath
```

**Dedup über den Read-State:** der volle Body geht **einmal pro Prozess** raus;
ab dem nächsten Turn mit unverändertem Content-Hash steht dort nur noch ein
Stub-Satz („Agent notes unchanged from an earlier turn …"), weil der Text schon
in der History dieses Prozesses liegt. Kosten sind damit pro Prozess, nicht pro
Turn. Ein Edit ändert den Hash und re-injiziert den vollen Text.

Ein vorhandenes, aber leeres Dokument rendert nur die Überschrift — sichtbar
absichtlich leer statt lautlos abwesend.

## 5. Abschalten und Umlenken pro Recipe

Recipe-Param `agentDocument` (Konstante `AGENT_DOC_PARAM`), unter `params:`:

| Wert | Wirkung |
|---|---|
| *nicht gesetzt* | **Default: an**, Pfad `agent.md` |
| `""` (oder `null`) | aus — dieser Recipe-Typ bekommt kein Agent-Dokument |
| `"notes/team.md"` | anderer Pfad, gleiche Kaskade |

Beispiel: Alle Trillian-Recipes setzen `agentDocument: _vance/trillian/agent.md`.
Ihre Gesprächsköpfe sind WRITER auf dem Hub; im Hub-Root könnte eine fremde
Gegenstelle über einen Kopf die stehenden Anweisungen von Loop und Workern
umschreiben — unter `_vance/` verhindert das R4 ([trillian-engine](trillian-engine.md) §6f).

## 6. Client-seitige Variante

Ein CLI-Client kann zusätzlich eine **lokale** Datei aus seinem
Arbeitsverzeichnis hochladen — `VANCETOPE.md` → `AGENT.md` → `CLAUDE.md`,
überschreibbar per `--agent-file`. Sie landet als eigener Block
`## Agent Notes (from client: <datei>)` mit demselben Dedup-Verhalten und ist
**opt-in pro Profil** über den Param `useClientAgentDoc` (gesetzt in den
`foot:`-Profilen der Recipes).

Die beiden sind bewusst getrennte Blöcke: das Projekt-`agent.md` beschreibt das
**Projekt**, die Client-Datei die **Maschine**, auf der der Mensch gerade sitzt.
Vom Brain aus ist letztere nicht schreibbar.

## 7. Was hineingehört — und was nicht

**Hinein:** Konventionen (Benennung, Ordner-Layout, Report-Format), Vokabular
(was ein interner Begriff *hier* bedeutet), harte Regeln („`export/` geht an
Kunden — dort keine Entwürfe"), Zielgruppe und Ton der Ergebnisse.

**Nicht hinein:**

- **Secrets.** Der Body geht ans Modell. Referenz statt Wert —
  [`vault-access.md`](vault-access.md).
- **Einmalige Fakten** („Deadline ist jetzt Freitag") — das ist Memory, kein
  Dokument, für das jeder Prozess zahlt.
- **How-to-Wissen** zu einer Fähigkeit — das ist ein Manual oder ein Skill.
- **Länge.** Ziel: ein Bildschirm. Eine Seite, die niemand im Kopf behält,
  überfliegt auch das Modell.

## 8. Bewusst nicht

- **Kein Merge über die Kaskade.** Zwei zusammengefügte Anweisungssätze
  widersprechen sich irgendwann, und niemand sieht, wo die zweite Hälfte
  herkommt.
- **Kein eigenes Tool.** `agent.md` ist ein gewöhnliches Dokument; `doc_read` /
  `doc_write` / `doc_edit` reichen. Ein `agent_doc_set` wäre ein zweiter
  Schreibpfad an Lock, Versionierung und Writer-Identity vorbei.
- **Kein Reload.** Die Wirkung setzt beim nächsten Turn ein, weil der Loader bei
  jedem Prompt-Aufbau nachschaut.
