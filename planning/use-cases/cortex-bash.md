# Use-Case-Regie — Shell in einer Seite (bash)

> **Drehbuch für die Aufnahme.** Die **Anleitung an dich ist Deutsch**; der
> **`Website-Text` ist Englisch** (der kommt später 1:1 ins Howto, zwischen die
> Clips) und ist als solcher markiert. Am Ende baue ich deine Clips/Shots + den
> Website-Text zu einem englischen Howto zusammen (wie die Feature-Tours).
>
> Teil des Strangs showcase-use-cases.md. Erster von
> mehreren „Skript in der Seite"-Use-Cases (bash → python → js → r → tex → llm →
> mit Session → mit State).

## Ziel

Zeigen: **man kann eine Shell/bash direkt in einer Vance-Seite ausführen — kein
Terminal, kein Setup.** Klein und konkret; das Fundament für die restliche Familie.

## Wo

`orbit-app` → Workbook **„Playground"** → Seite **„Shell"**. Ist vorbereitet und
als Snapshot `uc-bash-setup` gesichert — wenn eine Szene misslingt, sag Bescheid,
ich restore den Snapshot und du nimmst neu auf. (From scratch geht auch: Workbook
anlegen → Seite anlegen.)

## Aufnahme-Setup

- Viewport ~1440 px, **Light-Theme** (wie die Feature-Tours), Browser-Chrome ok.
- **Nicht sprechen — nur zeigen.** Kurze, ruhige Clips; Maus nicht zappeln lassen.
- Kein offenes Cmd+F / keine Dev-Tools im Bild.
- Clips als `.mov` (ich enkodiere zu mp4), Standbilder als PNG. Dateinamen egal —
  leg sie auf den Desktop, ich ordne zu.

---

## Szene 1 — Den Block einfügen  ·  🎬 Clip (~4 s)

**Regie:** Seite „Shell" ist offen. Auf einer leeren Zeile **`/compose`** tippen,
im Menü **„Compose"** wählen. Der leere Compose-Block erscheint. Clip endet, sobald
der Block da ist.

**`Website-Text` (EN):** _A Vance page can **run things**, not just hold text.
Type `/compose` on an empty line and you get a runnable block._

---

## Szene 2 — Die Shell reinschreiben  ·  📷 Screenshot (oder ~3 s Clip beim Einfügen)

**Regie:** Folgendes in den Compose-Block einfügen. Danach ein sauberer Screenshot
vom befüllten Block (Run-Leiste ▶ sichtbar, noch **kein** Output).

**Snippet (zum Kopieren):**

```yaml
workspace:
  name: playground
  type: temp
tasks:
  - type: exec
    command: |
      echo "Hello from a Vance page — no terminal needed."
      echo "Today: $(date +%F)"
      echo "Counting:"; seq 1 5
      echo "saved a file" > note.txt
    outputs: [note.txt]
```

**`Website-Text` (EN):** _It's a tiny manifest: a scratch `workspace` and one
`exec` task — a plain shell command. Anything you'd type in a terminal goes here._

---

## Szene 3 — Ausführen  ·  🎬 Clip (~5–6 s)

**Regie:** **▶ Run** klicken. Warten, bis der Output-Bereich erscheint und gefüllt
ist. Der Clip muss den sichtbaren Output zeigen: die `echo`-Zeilen, das Datum,
`1`–`5`, und die Datei **`note.txt`** im Outputs-Bereich. Ruhig am Ende ~1 s stehen
lassen.

**`Website-Text` (EN):** _Hit **Run**. The command executes **server-side** in a
fresh workspace, and the output streams back into the page — the console lines and
any files it wrote (`note.txt`). Nothing ran in your browser._

---

## Szene 4 (optional) — Ändern & neu ausführen  ·  🎬 Clip (~5 s)

**Regie:** Eine Zeile ändern (z.B. `seq 1 5` → `seq 1 10`, oder eine `echo`-Zeile
ergänzen), erneut **▶ Run**. Zeigt: es ist editierbar und wiederholbar, direkt in
der Seite.

**`Website-Text` (EN):** _Change a line, run again. The block is live — edit and
re-run right where it sits._

---

## Schluss (kein Clip — nur Website-Text)

**`Website-Text` (EN, Abschluss):** _No terminal, no setup: a shell command lives
in the document, next to your notes. The same block runs **Python, JavaScript, R,
LaTeX or an LLM call** — and can carry **state** across runs or bind to a **session**.
That's the rest of this series._

---

## Assets-Checkliste (für die Montage)

- [ ] `clip` Szene 1 — Block einfügen
- [ ] `shot` Szene 2 — befüllter Block (vor Run)
- [ ] `clip` Szene 3 — Run + Output (Pflicht-Shot)
- [ ] `clip` Szene 4 — ändern & neu ausführen (optional)

Wenn die Assets da sind: ich enkodiere die Clips (mp4, 1600 px, stumm, Poster),
schreibe `repos/vance-docs/howtos/uc-shell.md` (Prosa = die `Website-Text`e oben,
Clips/Shots dazwischen) und verlinke es unter „Use-case stories" im How-tos-Index.
