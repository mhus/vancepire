# Vancetope — Document References

> Ein **Document Reference** adressiert ein Dokument aus einem anderen Dokument heraus — in einem Recipe, Skill, Guard, Embed, Link. Es gibt **eine** Grammatik dafür, deterministisch (kein LLM) aufgelöst durch einen zentralen `DocumentRefResolver`. Auf einer Weboberfläche steht dieselbe Grammatik als **URI** mit Schema `vance:`; in Config/YAML als **nackter Pfad** ohne Schema. Der Pfad-Teil ist identisch.
>
> Siehe auch: [script-document-api](script-document-api.md) (`vance.documents.*`) | [shooty](shooty.md) (erster Konsument) | doc-kind-workpage / app-binder (`vance:`-Embeds) | inter-links (`?entry=`)

---

## 1. Grammatik — RFC-3986-Referenzauflösung

Eine Referenz ist eine **URI-Referenz** und wird gegen die **Base** `vance://<currentProject>/<referrerDir>/` aufgelöst — nach RFC 3986, mit **einer** ausgesprochenen Abweichung: das Schema `vance:` ist optional und macht die Referenz *nicht* absolut (siehe unten).

| Form | Bedeutung |
|---|---|
| `path` | **relativ** — gegen das Verzeichnis des *verweisenden* Dokuments („neben dem Skill"). |
| `/path` | **absolut** im *aktuellen* Projekt (ab dessen Wurzel). |
| `//projectId/path` | derselbe Pfad in einem **anderen** Projekt (Authority = Projekt-`name`, eindeutig). |
| `vance:path` · `vance:/path` · `vance://projectId/path` | dieselbe Sache mit Schema. |

`project == projectId` ist der **Projekt-Name** (nicht die Mongo-`id`) — konsistent zur Entity-Konvention, wo `*Id`-Felder den `name` referenzieren. Die URI-Authority *ist* der Projektname.

**Das Schema ist ein Marker, kein Modus.** `vance:` sagt „das ist eine unserer Referenzen" und sonst nichts; **was dahinter steht, entscheidet** — `vance:foo` ist relativ, genau wie `foo`, `vance:/foo` absolut, `vance://p/foo` fremdes Projekt. Damit gibt es drei Formen, nicht sechs, und die Regel lässt sich in einem Satz sagen: **Slashes entscheiden, Schema nicht.**

Das weicht bewusst von RFC 3986 ab, wo ein Schema die Referenz absolut macht. Der Grund ist, dass eine Referenz hier immer aus einem Dokument heraus geschrieben wird und „die Datei daneben" der häufigste Fall ist; ein Autor, der `vance:` davorschreibt, um die Referenz *auszuzeichnen*, würde sonst still ihr Ziel verschieben. Wer die RFC-Lesart will, schreibt `vance:/foo` — das ist ein Zeichen mehr und sichtbar.

### 1.1 Bekannte Query-Parameter

Die Query ist **nicht** Teil der Adressierung — sie verändert nie, *welches* Dokument gemeint ist. Sie
sagt dem Konsumenten, was er damit tun soll, und wird deshalb unverändert auf `DocumentRef.query`
durchgereicht. Ein Konsument, der einen Parameter nicht kennt, ignoriert ihn.

| Parameter | Leser | Bedeutung |
|---|---|---|
| `kind` | Embed-/Kind-Renderer | Render-Hinweis, wenn der Kind des Ziels nicht reicht oder nicht gesetzt ist |
| `entry` | die adressierte **Application** | ein Ort *in* der App — siehe inter-links |
| `mode`, `caption` | Markdown-Embeds | Darstellung (`preview`/`reference`), Bildunterschrift |

`entry` ist der einzige Parameter, dessen Wert **niemand außer dem Ziel** interpretiert: er ist ein
opaker, app-eigener Handle. Er muss beim Erzeugen prozent-kodiert werden — Fremdtext mit `&` oder `=`
zerlegt sonst die Query — und er wird beim Auflösen weder validiert noch aufgelöst; ob er noch etwas
bedeutet, entscheidet die App beim Öffnen.

---

## 2. Auflösung

Der `DocumentRefResolver` (`vance-shared`, `@Service`, **pure** — kein I/O, kein Dokument-Store):

```
resolve(ref, DocumentRefContext{currentProjectId, referrerDir}) → DocumentRef{projectId, path, query}
```

1. `#fragment` wird verworfen, `?query` abgetrennt und auf `DocumentRef.query` zurückgegeben (siehe §1.1 — Konsumenten, die es brauchen, parsen es nicht neu).
2. Optionales `vance:`-Schema wird **nur abgeschnitten** — kein Slash ergänzt, keine Sonderbehandlung; ab hier ist eine Referenz mit Schema von einer ohne nicht mehr unterscheidbar.
3. `//authority/path` → anderes Projekt; `/path` → aktuelles Projekt ab Root; `path` → relativ zu `referrerDir`.
4. **Kanonisierung:** `.`/`..` kollabiert, leere und doppelte Separatoren entfernt; ein `..` **über die Projekt-Wurzel hinaus** ist ein `DocumentRefException` (kein stiller Escape).

`DocumentRefContext.root(project)` für Config, die vom Root aus adressiert; `DocumentRefContext.fromReferrerDocument(project, referrerDocPath)` setzt `referrerDir` auf den Elternordner des verweisenden Dokuments (so wird `guard.js` neben `_vance/skills/x/skill.yaml` zu `_vance/skills/x/guard.js`).

### 2.1 Dieselbe Auflösung im Browser

Ein `vance:`-Link in einem gerenderten Dokument wird **clientseitig** aufgelöst — der Server sieht ihn nie. `parseVanceUri` (`vance-face`) ist der Zwilling des Resolvers: dieselben drei Formen, dieselbe Kanonisierung, derselbe Abbruch beim Ausbruch über die Projekt-Wurzel.

Was ihm fehlt, ist der Referrer: der Renderer bekommt eine Zeichenkette Markdown und weiß nicht, aus welchem Dokument sie stammt. Diese Angabe kommt deshalb **vom Host** über `provide`/`inject` (`DOCUMENT_REFERRER_KEY`, `provideDocumentReferrer(pathRef)`) und ist bewusst **pro Dokument** deklariert, nicht pro Seite:

| Provider | deklariert |
|---|---|
| Cortex-Tab (`DocumentTabShell`) | das Dokument des Tabs |
| `EmbeddedKindBox` | das **eingebettete** Dokument — Referenzen darin liegen neben *ihm*, nicht neben dem Wirt |
| niemand (Chat, Inbox, Suchtreffer) | leer = Projekt-Wurzel |

Der letzte Fall ist die **richtige** Antwort und kein Notnagel: ein Chat-Text gehört zu keinem Dokument, es gibt also nichts, wozu er relativ sein könnte. Genau deshalb ist es `provide` und keine Property — der innerste Provider gewinnt auf jeder Verschachtelungstiefe, und eine Property müsste durch jede Zwischenkomponente gereicht werden.

**Grenze:** nur der *Pfad* reist, nicht das Projekt. Eine relative Referenz **innerhalb** eines aus einem fremden Projekt eingebetteten Dokuments landet weiterhin im aktuellen Projekt.

---

## 3. Enforcement bleibt am Call-Site

Der Resolver berechnet **nur** das Ziel `(projectId, path)` — eine cross-project-Referenz impliziert **keinen** Zugriff. Der Aufrufer lädt das Dokument über seinen normalen Pfad und wendet die übliche Permission-Prüfung auf das aufgelöste Projekt an (READ, analog [`foreign_*`](foreign-document-access.md)). Trennung wie im [Permission-System](permission-system.md): Resolver = reine Berechnung, Enforcement = separat. Wo ein Konsument operator-getrauten Input hat (Recipe-/Runtime-Guard-Config), kann er auf die Prüfung verzichten — das ist eine Call-Site-Entscheidung, keine Resolver-Eigenschaft.

---

## 4. Konsumenten

Der Resolver ist als **`@Service`** (`resolve`) **und** als pure **statische** Methode (`resolveRef`) nutzbar — statische Call-Sites, die keinen Bean halten können, teilen dieselbe Logik.

**Konsumenten (v1):**
- [Shooty-Guard](shooty.md)-Skript-Loader — Guard-Skript-Refs project-relativ vom Root, damit `/absolut` und `//anderes-projekt/…` funktionieren (injizierter Bean).
- `ScriptDocumentApi` (`vance.documents.read/write/exists/delete/meta`) — Einzeldokument-Zugriff über `resolveRef` (relativ zu `documentBasePath`), **mit same-project-Clamp**: eine cross-project-Referenz wird abgelehnt (Sandbox-Invariante), `..` wird kanonisiert (Härtung).

**Bewusst KEINE Ziele** (kein authored ref bzw. andere Semantik — Forcen würde Verhalten ändern oder Hacks brauchen):
- **`ScriptDocumentApi.list(prefix)`** — der Prefix ist ein `startsWith`-Match, bei dem der **Trailing-Slash bedeutungstragend** ist (`notes/` ≠ `notes`). Kanonisierung würde ihn strippen → bleibt literal.
- **`BinderResolver.stripToPath`** — ein **projekt-agnostischer, same-project, URL-dekodierender** Pfad-Reducer (static, breit genutzt). Verwirft die Authority bewusst und prozent-dekodiert (`vance:`-URIs sind encodiert). Eine echte Migration bräuchte einen Platzhalter-Projekt-Kontext + würde `//`-Refs anders behandeln — kein sauberer Gewinn. Cross-project-Binder-Einträge wären ein **Feature**, kein Refactor.
- **Fixe-Pfad `lookupCascade`-Loader** (Recipe/Skill/Manual/…) — laden **feste interne Pfade** (`_vance/recipes/<name>.yaml`), keine authored Refs; nichts aufzulösen.

---

## 5. Anker (Ist-Code)

- `vance-shared/.../document/DocumentRefResolver.java` (+ `DocumentRef`, `DocumentRefContext`, `DocumentRefException`).
- Erster Konsument: `vance-brain/.../guard/CompletionGuardService.java` (`loadScript`).
