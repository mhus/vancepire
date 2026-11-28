# Vancetope — Voice Mode

> Dynamischer Per-Turn-Toggle, der Engines (Arthur, Eddie, später Foot-with-TTS) signalisiert: *"User hört diese Antwort und/oder spricht den nächsten Input."* Output wird kürzer, lange/strukturierte Teile werden in Markdown-Konstrukte verpackt, die der bestehende `MarkdownToSpeech`-Stripper überspringt. Input wird tolerant für STT-Artefakte interpretiert. Toggle ist ein einziges Boolean — UI darf mehrere Schalter haben, der Brain bekommt **ein** Signal.
>
> Siehe auch: [inline-and-embedded-content §10.3](inline-and-embedded-content.md) (MarkdownToSpeech-Regeln) · [recipes §5](recipes.md) (Pebble-Render) · [web-ui](web-ui.md) · mobile-ui · [arthur-engine](arthur-engine.md) · [eddie-engine](eddie-engine.md)

---

## 1. Zweck

Voice-Mode ist eine **dynamische Per-Turn-Eigenschaft** — kein persistenter Session-State. Der User kann mitten in der Konversation umschalten; der nächste Turn sieht das neue Flag.

Was sich verhaltensmäßig ändert wenn `voiceMode=true`:

- **Output kürzer & prägnanter** — 1–3 Sätze Prosa pro Antwort.
- **Output-Form genutzt für Speak/Show-Trennung** — der LLM verpackt Material, das **sichtbar** aber **nicht vorgelesen** werden soll, in triple-backtick fences oder Pipe-Tabellen. `MarkdownToSpeech` reduziert diese zu *"(Code-Block mit N Zeilen)"* bzw. *"(Tabelle mit X Zeilen, Y Spalten)"*. Der User hört nur die Prosa + diesen kurzen Hinweis, sieht aber den vollen Block am Bildschirm.
- **Input-Tolerance** — der Engine interpretiert STT-Output großzügig (Homophone, Tippfehler, abgeschnittene Wörter). Bei echter Ambiguität → `ASK_USER`.
- **Long-Reply-Routing** — substanzielle Worker-Outputs werden nicht vorgelesen, sondern als Pointer angekündigt; das eigentliche Material landet in Inbox/Document.

Was sich **nicht** ändert: Action-Schema, Tool-Inventory, Engine-Lifecycle, Recipe-Auswahl. Voice-Mode ist eine reine Output-Stil-Variation.

---

## 2. Signal-Architektur

**Single Boolean.** Brain-seitig gibt es nur eine Variable `voiceMode: true|false`. UI-Seite kann mehrere Schalter zeigen (Lautsprecher / Talk-Mode / Mikrofon) — die werden client-seitig zu einem boolean kombiniert, bevor der WS-Frame an das Brain geht. Der **Talk-Mode** ist dabei ein rein client-seitiger Über-Modus mit eigener Mechanik (Freihand-Diktat + Sprachbefehle) — siehe §13.

**Mapping Web-UI → voiceMode:**

| Speaker (TTS) | Talk-Mode (Hands-Free) | Mikrofon (STT) | `voiceMode` |
|---|---|---|---|
| off | off | * | **false** |
| on | * | * | **true** |
| * | on | * | **true** |
| off | off | on | **false** *(STT allein toggelt nicht voice; siehe §6)* |

Begründung: solo-STT (User diktiert, liest die Antwort visuell) profitiert nicht zwingend vom Voice-Mode — er will keine gekürzte Antwort, sondern bekommt sie ohnehin als Text. Wir folgen dem Lautsprecher / Talk-Mode-Signal.

**Mobile-UI:** äquivalente Logik — sobald TTS aktiv ist oder ein Voice-First-Mode (Push-to-Talk / Headphones) explizit aktiv ist → `voiceMode=true`.

---

## 3. Transport

Pro **WS-Chat-Input-Frame** trägt der Client das Flag mit:

```jsonc
{
  "type": "USER_CHAT_INPUT",
  "text": "zeig mir bilder von lissabon",
  "voiceMode": true            // ← neu, optional, default false
}
```

`ChatInputService` schreibt das Flag auf die `PendingMessage` (existiert bereits pro Inbox-Item) — **nicht** auf den ThinkProcess. Begründung: Process-State zu mutieren wäre Nebenwirkungs-belastet (alle künftigen Turns würden den Mode erben), Per-Message ist atomar und reversibel.

**WS-Frame-DTO** wird minimal erweitert — boolean field, `@Nullable`, default `false` für Abwärtskompatibilität. Alte Clients senden nichts → Engine sieht `voiceMode=false`.

---

## 4. Per-Turn-Übertragung (Pebble-Render)

`PromptContextBuilder` bekommt einen neuen Setter:

```java
public PromptContextBuilder voiceMode(boolean voiceMode) {
    map.put("voiceMode", voiceMode);
    return this;
}
```

Pro Turn ruft der Engine (Arthur / Eddie) den Builder und reicht das Flag aus dem aktuellen Drain-Batch durch — siehe §6 zur Multi-Message-Regel.

Der Pebble-Render (`SystemPrompts.compose(...)`) wird **bei jedem LLM-Call neu ausgeführt** (siehe `thinkengine/SystemPrompts.java` JavaDoc und `prompt/PromptContextBuilder.java:77`). Heißt: Mid-Conversation-Toggle wirkt im allernächsten Turn, kein Restart.

---

## 5. Prompt-Konvention

Im engine-default Prompt (arthur-prompt.md, eddie-prompt.md) am **Ende** (siehe §7 zum Caching) ein Pebble-If-Block:

```pebble
{% if voiceMode %}
## Voice-Modus aktiv

Der User spricht und/oder hört. Output wird per TTS vorgelesen
(Markdown wird client-seitig gestrippt).

**Output-Form:**

- **Kurz.** 1–3 Sätze Prosa = das, was gesprochen wird.
- **Lange/strukturierte Inhalte in triple-backtick fences oder
  Pipe-Tabellen.** Die werden vom TTS übersprungen — der User
  sieht sie am Bildschirm, hört nur einen Hinweis wie
  "(Code-Block mit 12 Zeilen)".
- **Kurze Bullet-Listen (≤3 Items) ok** — werden als
  "Erstens, Zweitens, Drittens" gesprochen. Längere → Fence.
- **Inline-Code** (single backticks) wird gesprochen — gut für
  kurze technische Begriffe, schlecht für Pfade/URLs.

**Beispiel** — User fragt nach Lissabon-Sehenswürdigkeiten:

  In Lissabon lohnen sich vor allem Alfama, Belém und das
  Tramfahren mit der 28. Die ganze Liste hier:

  ```
  - Alfama: Altstadt, Fado-Bars
  - Belém: Mosteiro dos Jerónimos, Pastéis
  - Castelo de São Jorge: Burg + Aussicht
  - Tram 28: Strecke durch die Altstadt
  - Praça do Comércio: Hafenplatz
  - LX Factory: Galerien
  ```

  Sag, wenn du zu einem mehr willst.

**STT-Input-Tolerance:** User-Input kann Tippfehler, Homophone,
abgeschnittene Wörter haben (z.B. "Lisa bonn" → "Lissabon").
Großzügig interpretieren; bei echter Ambiguität `ASK_USER`.

**Routing für substanzielle Outputs:** Worker-Antworten nicht
voll vorlesen. {% if engine == "eddie" %}Nutze `RELAY_INBOX` —
kurzer Hub-Satz + Pointer.{% else %}Speichere via
`doc_write(kind="text", …)` und gib in `ANSWER` nur einen Pointer-Satz
("Den vollen Plan habe ich dir in der Inbox abgelegt.").
{% endif %}
{% endif %}
```

Engine-spezifisch:

- **Eddie** hat `RELAY_INBOX` — speak + save ist ein nativer Action-Type. Voice-Block sagt dem Modell: bevorzuge das für Worker-Outputs.
- **Arthur** hat heute kein Inbox-Pendant. Fallback: `doc_write(kind="text", …)` + Pointer-`ANSWER`. In v2 könnte Arthur ein analoges Routing bekommen; für v1 reicht das Pattern.

---

## 6. Multi-Message-Drain & Edge-Cases

`drainPending()` faltet mehrere Pending-Messages in **einen** Turn. Wenn Messages mit verschiedenen `voiceMode`-Werten reinkommen (z.B. User schaltet zwischen zwei Messages um):

**Regel — letzte Message gewinnt.** Begründung: die UI zeigt einen aktuellen Toggle-Zustand; was der User zuletzt aktiv hatte, ist seine momentane Erwartung. `OR`-Strategie wäre auch verteidigbar, aber führt zu Voice-Output, obwohl der User in der Zwischenzeit auf Text umgeschaltet hat.

**Off → On / On → Off mid-conversation:** der nächste Turn sieht das neue Flag. Keine Verzögerung, kein Restart, kein State-Reset.

**Leerer / fehlender Toggle (alte Clients):** `voiceMode=false`. Der Pebble-If-Block rendert nichts. Verhalten identisch zu Pre-Voice-Mode.

**STT-only (Mikrofon aktiv, Lautsprecher aus):** `voiceMode=false` per UI-Mapping. Der Engine merkt nicht, dass der Input ursprünglich STT war — aber das ist OK, weil der User die Antwort visuell konsumiert und keine Kürzung will. (Wenn sich später herausstellt, dass STT-Tolerance auch in Solo-STT gebraucht wird, wird ein separater `sttTolerance`-Toggle nachgezogen — nicht v1.)

---

## 7. Anthropic-Prompt-Caching

Der Voice-Block ist **variabel** — er hat zwei Inkarnationen (an / aus). Das bricht den Cache, wenn er mitten im Prompt steht.

Lösung: **Voice-Block ans Ende des System-Prompts**, direkt vor dem Action-Schema. Der `CacheBoundary.SYSTEM_AND_TOOLS` (Default in `prompt-caching.md`) endet den gecachten Präfix vor dem variablen Teil — der stabile Prefix (Identität + Tools + Hot-Path-Hooks) bleibt zwischen Voice-on/off-Turns identisch und cached weiter; nur das letzte Stückchen variiert.

In der Praxis: Voice-Block ist eine der **letzten** Sektionen im jeweiligen `*-prompt.md`. Wenn die `CacheBoundary` heute `SYSTEM_AND_TOOLS` ist, wird der Block ohnehin außerhalb des Caches eingebunden. Recipe-Autoren, die ihren Cache aggressiver pinnen wollen (`CacheBoundary.MESSAGE`), müssen den Voice-Block bewusst hinter den Marker stellen.

---

## 8. Engines im Scope

| Engine | v1 | v2 |
|---|---|---|
| **Arthur** | ✓ Pebble-Block, `doc_write(kind="text", …)`-Fallback für Long-Outputs | optional: analog `RELAY_INBOX` nachziehen |
| **Eddie** | ✓ Pebble-Block, nutzt natives `RELAY_INBOX` | — |
| **Foot (TTS-Client)** | — | TTS hört im Client, der ChatInputService liest das WS-Flag wie Web |
| **Worker (Ford, Vogon, Marvin, …)** | nein | Worker antworten an Arthur/Eddie, nicht direkt an den User — kein Voice-Bedarf |

---

## 9. Action-Schema-Implikationen

Keine neuen Action-Types. Voice-Mode ändert **wie** Existenz-Actions formuliert werden, nicht **welche** verfügbar sind. Konkret:

- **Eddie**: `RELAY_INBOX` existiert bereits → Voice-Mode promotet dessen Nutzung.
- **Arthur**: `doc_write(kind="text", …)` + Pointer-`ANSWER` ist das v1-Workaround; kein Schema-Patch nötig.
- **`ANSWER`-message-Form**: vom LLM bewusst kürzer/strukturierter gestaltet — kein Engine-Code-Eingriff.

Späteres `ANSWER_VOICE` mit separaten `speakText`/`displayText`-Feldern ist denkbar, aber **erst** wenn die Markdown-Konvention nicht reicht. v1 sagt: reicht.

---

## 10. Phased Rollout

| Phase | Ergebnis | Aufwand |
|---|---|---|
| **V1.1** | WS-Frame-DTO + `ChatInputService` + `PendingMessage` erweitert um `voiceMode`-boolean | klein |
| **V1.2** | `PromptContextBuilder.voiceMode()` + Drain-Logik (letzte gewinnt) in Arthur und Eddie | klein |
| **V1.3** | Pebble-Voice-Block in `arthur-prompt.md` + `eddie-prompt.md` einbauen (am Ende, hinter potentiellem Cache-Marker) | klein |
| **V1.4** | Web-UI: Speaker- + Talk-Mode-Schalter mappen zu `voiceMode` im WS-Frame; Mikrofon-Toggle ausgespart | klein |
| **V1.5** | Live-Test: Lisbon-artige Frage im Voice-Modus, Output kurz + Code-Block für Liste | manuell |
| **V2** | ggf. Mobile-Voice analog, ggf. `ANSWER_VOICE` mit explizitem Speak/Show-Split, ggf. STT-Tolerance-Solo-Toggle | offen |

---

## 11. Failure-Modes

| Situation | Verhalten |
|---|---|
| Alter Client ohne `voiceMode`-Field | `voiceMode=false` — Voice-Block rendert nicht, gleiches Verhalten wie pre-V1 |
| LLM ignoriert Voice-Block (zu lange Antwort) | Cosmetisch, kein Fehler. `MarkdownToSpeech` stripped die Markdown-Formatierung trotzdem; lange Prosa wird halt vorgelesen — User-Feedback steuert Prompt-Schärfung |
| LLM packt Wichtiges in einen Fence-Block (TTS überspringt) | User hört nichts Substanzielles. Voice-Block-Beispiel zeigt das richtige Pattern (Prosa + sichtbare Anhänge); Korrektur über Prompt-Iteration |
| Mid-Conversation-Toggle nicht zugestellt (WS-Verbindungs-Hickser) | Nächster Frame trägt das aktuelle Flag → in spätestens 1 Turn synchron |
| `voiceMode=true` aber `ANSWER`-Reply ist sehr lang | Akzeptiert. Nur Hinweis: `MarkdownToSpeech` wird das Markdown trotzdem für TTS aufbereiten. Längen-Hard-Caps gibt es in v1 nicht |

---

## 12. Open Questions (für v2)

- **Voice-Profile** — soll der User Voice-Stil-Präferenzen persistieren (z.B. *"sehr knapp"*, *"erklärend"*)? Heute: nur on/off.
- **Inline-Code in Voice-Output** — single-backtick-Code wird vom Stripper als Markup entfernt, der Text gesprochen. Bei langen Pfaden / URLs unangenehm; Prompt-Konvention rät schon zu Fences.
- **Per-Engine Voice-Schärfe** — manche Engines (z.B. Marvin als Deep-Think-Worker) sollten Voice-Mode möglicherweise **ignorieren**, weil ihre Antworten an Arthur gehen, nicht direkt zum User. v1 ignoriert das — Worker rendern keinen Voice-Block.
- **STT-Tolerance ohne TTS-Out** — falls sich herausstellt, dass solo-STT (Diktat ohne Vorlesen) auch Tolerance braucht: separater `sttTolerance`-Toggle. Heute nicht.

---

## 13. Talk-Mode (Client, Web-UI)

Talk-Mode ist der Freihand-Modus des Chat-Editors (📞-Button in `ChatComposer.vue`): der User spricht durchgehend, ohne Tastatur oder Maus. Er ist **rein client-seitig** — das Brain sieht davon nur das kombinierte `voiceMode`-Flag (§2). Kein Backend-Call, kein LLM in der Command-Erkennung.

### 13.1 Zwei-Stufen-Pipeline

Talk-Mode verlässt sich **nicht** auf die STT-Silence-Detection als Satz-Ende-Signal — das ist unzuverlässig (der User macht mitten im Satz eine Denkpause). Stattdessen:

- **Stage 1 — Capture (Block-Modus):** Der Composer läuft in Multiline; jede finale STT-Phrase wird nur an den Buffer **angehängt**. Nichts wird bei einer Sprechpause automatisch gesendet. Der User sieht den wachsenden Prompt und committet explizit.
- **Stage 2 — Analyze:** Jede Phrase wird gegen eine **status-gegatete Command-Tabelle** geprüft. Ein Treffer führt die Aktion aus; der Command-Text wird aus dem diktierten Inhalt gestrippt (Tail-Match, damit der Befehl auch am Satzende erkannt wird: *„…das war der Plan, Computer senden"*).

Ein späterer **Direct-Modus** (Silence-basierter Auto-Send) ist als zweiter Modus denkbar — v1 ist bewusst Block-only.

### 13.2 Status-Modell

| Status | Verhalten |
|---|---|
| `OFF` | Talk-Mode aus. Mikrofon-Button diktiert (falls aktiv) ohne Command-Interpretation. |
| `ACTIVE` | Sammelt Sprache; honoriert `send` / `clear` / `pause` / `end`. |
| `PAUSED` | Mikro läuft weiter, aber Diktat wird **verworfen** und der Assistent bleibt stumm; honoriert nur `resume` / `clear` / `end`. Für Zwischengespräche im Raum oder Nachdenken. |

### 13.3 Sprachbefehle

Ein Befehl ist `<Auslöse-Name> <Wort>`, z.B. **„Computer senden"**. Default-Auslöser ist **„Computer"** (die Spracherkennung transkribiert das zuverlässig, im Gegensatz zu Engine-Namen wie „Arthur") plus „Vancetope".

| Aktion | Default-Wörter | erlaubt in |
|---|---|---|
| `send` | senden, abschicken, send | ACTIVE |
| `clear` | korrektur, verwerfen, correction, clear | ACTIVE, PAUSED |
| `pause` | pause, stopp, stop | ACTIVE |
| `resume` | weiter, fortsetzen, resume, continue | PAUSED |
| `end` | ende, beenden, end | überall |

DE- und EN-Synonyme sind beide im Default, weil die STT-Sprache der Chat-Sprache folgt.

### 13.4 Konfiguration

Die Command-Config ist eine profil-persistente Web-UI-Setting `webui.speech.talkCommands` (JSON, Cookie-backed wie die übrigen `webui.speech.*`-Prefs). Der Default ist gebündelt; ein Override merged pro Feld (Synonym-Listen ersetzen die Default-Liste ganz). Editiert wird das im **Profil → Sprache & Audio → Talk-Modus Sprachbefehle** (Auslöse-Namen, „Name erforderlich", Wörter pro Aktion). Malformed JSON fällt fail-safe auf den Default zurück, sodass eine kaputte Setting den Talk-Mode nie deaktiviert.

Der `requireTriggerName`-Default ist **true**: ein nackt gesprochenes „senden" fließt als Text ein, nur „Computer senden" committet — Schutz gegen Fehlauslöser.

### 13.5 Weitere Regeln

- **Idle-Timeout:** 120s ohne Mikro-Input *und* ohne Assistant-Output → Talk-Mode hart aus.
- **Manuelles 🎤/🔊-Antippen** bei aktivem Talk-Mode → hart aus (User nimmt Kontrolle).
- **Persistenz:** tab-scoped `sessionStorage`; überlebt einen Session-Wechsel (Composer-Remount), nicht den Tab-Neustart.
- **voiceMode-Kopplung:** Talk-Mode an (ACTIVE oder PAUSED) ⇒ `voiceMode=true` (§2).
- **Implementierung:** Status/Orchestrierung in `ChatComposer.vue`; die reine Matching-Logik (`matchTalkCommand`/`stripCommandTail`/`normalizeForMatch`) liegt seiteneffektfrei in `chat/talkCommands.ts` mit Unit-Tests.

---

## Status

Spec ist Stand 2026-05-26 in Draft. Designentscheidungen:

- **Single Boolean** `voiceMode` — UI darf mehrere Schalter zeigen, Brain sieht einen.
- **Speaker + Talk-Mode triggern**, Mikrofon-Solo nicht.
- **Per-WS-Frame**, nicht Session-/Process-State.
- **Letzte Message gewinnt** bei Multi-Drain.
- **Pebble-Block am Ende** des Prompts wegen Anthropic-Cache.
- **Kein neuer Action-Type** in v1 — Eddie nutzt `RELAY_INBOX`, Arthur nutzt `doc_write(kind="text", …)`-Fallback.
- **Worker** (Ford/Vogon/Marvin/…) ignorieren das Flag in v1.
- **Talk-Mode (§13)** ist client-seitig, Block-Modus (kein Silence-Auto-Send), deterministische Sprachbefehle `<Name> <Wort>` mit Default-Auslöser „Computer"; Direct-Modus ist v2.
