# Vancetope — Voice Mode

> A dynamic per-turn toggle that signals to engines (Arthur, Eddie, later foot with TTS): *"The user hears this answer and/or speaks the next input."* Output becomes shorter, long/structured parts are packaged into markdown constructs that the existing `MarkdownToSpeech` stripper skips. Input is interpreted tolerantly for STT artifacts. The toggle is a single boolean — the UI may have several switches, the brain gets **one** signal.
>
> See also: [inline-and-embedded-content §10.3](inline-and-embedded-content.md) (MarkdownToSpeech rules) · [recipes §5](recipes.md) (Pebble render) · [web-ui](web-ui.md) · mobile-ui · [arthur-engine](arthur-engine.md) · [eddie-engine](eddie-engine.md)

---

## 1. Purpose

Voice mode is a **dynamic per-turn property** — no persistent session state. The user can switch in the middle of the conversation; the next turn sees the new flag.

What changes behaviorally when `voiceMode=true`:

- **Output shorter & more concise** — 1–3 sentences of prose per answer.
- **Output form used for speak/show separation** — the LLM packages material that should be **visible** but **not read aloud** in triple-backtick fences or pipe tables. `MarkdownToSpeech` reduces these to *"(code block with N lines)"* or *"(table with X rows, Y columns)"*. The user hears only the prose + this short hint, but sees the full block on the screen.
- **Input tolerance** — the engine interprets STT output generously (homophones, typos, truncated words). On real ambiguity → `ASK_USER`.
- **Long-reply routing** — substantial worker outputs are not read aloud, but announced as a pointer; the actual material lands in the inbox/document.

What does **not** change: action schema, tool inventory, engine lifecycle, recipe selection. Voice mode is purely an output style variation.

---

## 2. Signal architecture

**Single boolean.** On the brain side there is only one variable `voiceMode: true|false`. The UI side can show several switches (speaker / talk mode / microphone) — these are combined client-side into a boolean before the WS frame goes to the brain. **Talk mode** is a purely client-side super-mode with its own mechanics (hands-free dictation + voice commands) — see §13.

**Mapping web UI → voiceMode:**

| Speaker (TTS) | Talk mode (hands-free) | Microphone (STT) | `voiceMode` |
|---|---|---|---|
| off | off | * | **false** |
| on | * | * | **true** |
| * | on | * | **true** |
| off | off | on | **false** *(STT alone does not toggle voice; see §6)* |

Rationale: solo STT (the user dictates, reads the answer visually) does not necessarily benefit from voice mode — they do not want a shortened answer, but get it as text anyway. We follow the speaker / talk mode signal.

**Mobile UI:** equivalent logic — as soon as TTS is active or a voice-first mode (push-to-talk / headphones) is explicitly active → `voiceMode=true`.

---

## 3. Transport

Per **WS chat input frame** the client carries the flag along:

```jsonc
{
  "type": "USER_CHAT_INPUT",
  "text": "show me pictures of lisbon",
  "voiceMode": true            // ← new, optional, default false
}
```

`ChatInputService` writes the flag onto the `PendingMessage` (which already exists per inbox item) — **not** onto the ThinkProcess. Rationale: mutating process state would be burdened with side effects (all future turns would inherit the mode), per message is atomic and reversible.

The **WS frame DTO** is extended minimally — a boolean field, `@Nullable`, default `false` for backward compatibility. Old clients send nothing → the engine sees `voiceMode=false`.

---

## 4. Per-turn transmission (Pebble render)

`PromptContextBuilder` gets a new setter:

```java
public PromptContextBuilder voiceMode(boolean voiceMode) {
    map.put("voiceMode", voiceMode);
    return this;
}
```

Per turn the engine (Arthur / Eddie) calls the builder and passes the flag through from the current drain batch — see §6 for the multi-message rule.

The Pebble render (`SystemPrompts.compose(...)`) is **re-executed on every LLM call** (see `thinkengine/SystemPrompts.java` JavaDoc and `prompt/PromptContextBuilder.java:77`). That means: a mid-conversation toggle takes effect in the very next turn, no restart.

---

## 5. Prompt convention

In the engine default prompt (arthur-prompt.md, eddie-prompt.md) at the **end** (see §7 on caching) a Pebble if block:

```pebble
{% if voiceMode %}
## Voice mode active

The user speaks and/or listens. Output is read aloud via TTS
(markdown is stripped client-side).

**Output form:**

- **Short.** 1–3 sentences of prose = what is spoken.
- **Long/structured content in triple-backtick fences or
  pipe tables.** These are skipped by the TTS — the user
  sees them on the screen, hears only a hint such as
  "(code block with 12 lines)".
- **Short bullet lists (≤3 items) are ok** — they are spoken as
  "First, second, third". Longer → fence.
- **Inline code** (single backticks) is spoken — good for
  short technical terms, bad for paths/URLs.

**Example** — the user asks about sights in Lisbon:

  In Lisbon, Alfama, Belém and riding tram 28 are especially
  worthwhile. The whole list here:

  ```
  - Alfama: old town, fado bars
  - Belém: Jerónimos Monastery, pastéis
  - Castelo de São Jorge: castle + view
  - Tram 28: route through the old town
  - Praça do Comércio: harbor square
  - LX Factory: galleries
  ```

  Tell me if you want more on any of them.

**STT input tolerance:** user input can have typos, homophones,
truncated words (e.g. "lease bone" → "Lisbon").
Interpret generously; on real ambiguity `ASK_USER`.

**Routing for substantial outputs:** do not read worker answers
out in full. {% if engine == "eddie" %}Use `RELAY_INBOX` —
a short hub sentence + pointer.{% else %}Save via
`doc_write(kind="text", …)` and give only a pointer sentence in `ANSWER`
("I have put the full plan in your inbox.").
{% endif %}
{% endif %}
```

Engine-specific:

- **Eddie** has `RELAY_INBOX` — speak + save is a native action type. The voice block tells the model: prefer it for worker outputs.
- **Arthur** has no inbox counterpart today. Fallback: `doc_write(kind="text", …)` + pointer `ANSWER`. In v2 Arthur could get an analogous routing; for v1 the pattern suffices.

---

## 6. Multi-message drain & edge cases

`drainPending()` folds several pending messages into **one** turn. If messages with different `voiceMode` values come in (e.g. the user switches between two messages):

**Rule — the last message wins.** Rationale: the UI shows a current toggle state; what the user had active last is their current expectation. An `OR` strategy would also be defensible, but leads to voice output although the user has meanwhile switched to text.

**Off → on / on → off mid-conversation:** the next turn sees the new flag. No delay, no restart, no state reset.

**Empty / missing toggle (old clients):** `voiceMode=false`. The Pebble if block renders nothing. Behavior identical to pre-voice mode.

**STT-only (microphone active, speaker off):** `voiceMode=false` per UI mapping. The engine does not notice that the input was originally STT — but that is OK, because the user consumes the answer visually and wants no shortening. (If it later turns out that STT tolerance is also needed in solo STT, a separate `sttTolerance` toggle will be added — not v1.)

---

## 7. Anthropic prompt caching

The voice block is **variable** — it has two incarnations (on / off). That breaks the cache if it stands in the middle of the prompt.

Solution: **voice block at the end of the system prompt**, directly before the action schema. The `CacheBoundary.SYSTEM_AND_TOOLS` (default in `prompt-caching.md`) ends the cached prefix before the variable part — the stable prefix (identity + tools + hot-path hooks) stays identical between voice-on/off turns and keeps being cached; only the last little piece varies.

In practice: the voice block is one of the **last** sections in the respective `*-prompt.md`. If the `CacheBoundary` is `SYSTEM_AND_TOOLS` today, the block is included outside the cache anyway. Recipe authors who want to pin their cache more aggressively (`CacheBoundary.MESSAGE`) have to deliberately place the voice block behind the marker.

---

## 8. Engines in scope

| Engine | v1 | v2 |
|---|---|---|
| **Arthur** | ✓ Pebble block, `doc_write(kind="text", …)` fallback for long outputs | optional: add an analogous `RELAY_INBOX` |
| **Eddie** | ✓ Pebble block, uses the native `RELAY_INBOX` | — |
| **Foot (TTS client)** | — | TTS listens in the client, the ChatInputService reads the WS flag like web |
| **Workers (Ford, Vogon, Marvin, …)** | no | Workers answer to Arthur/Eddie, not directly to the user — no voice need |

---

## 9. Action schema implications

No new action types. Voice mode changes **how** existing actions are phrased, not **which** are available. Concretely:

- **Eddie**: `RELAY_INBOX` already exists → voice mode promotes its use.
- **Arthur**: `doc_write(kind="text", …)` + pointer `ANSWER` is the v1 workaround; no schema patch needed.
- **`ANSWER` message form**: deliberately designed shorter/more structured by the LLM — no engine code intervention.

A later `ANSWER_VOICE` with separate `speakText`/`displayText` fields is conceivable, but **only** if the markdown convention is not enough. v1 says: enough.

---

## 10. Phased rollout

| Phase | Result | Effort |
|---|---|---|
| **V1.1** | WS frame DTO + `ChatInputService` + `PendingMessage` extended by the `voiceMode` boolean | small |
| **V1.2** | `PromptContextBuilder.voiceMode()` + drain logic (last wins) in Arthur and Eddie | small |
| **V1.3** | Build the Pebble voice block into `arthur-prompt.md` + `eddie-prompt.md` (at the end, behind a potential cache marker) | small |
| **V1.4** | Web UI: speaker + talk mode switches map to `voiceMode` in the WS frame; microphone toggle left out | small |
| **V1.5** | Live test: a Lisbon-like question in voice mode, output short + code block for the list | manual |
| **V2** | possibly mobile voice analogously, possibly `ANSWER_VOICE` with an explicit speak/show split, possibly a solo STT tolerance toggle | open |

---

## 11. Failure modes

| Situation | Behavior |
|---|---|
| Old client without the `voiceMode` field | `voiceMode=false` — the voice block does not render, same behavior as pre-V1 |
| LLM ignores the voice block (answer too long) | Cosmetic, no error. `MarkdownToSpeech` strips the markdown formatting anyway; long prose is simply read aloud — user feedback steers prompt sharpening |
| LLM puts something important in a fence block (TTS skips) | The user hears nothing substantial. The voice block example shows the right pattern (prose + visible attachments); correction via prompt iteration |
| Mid-conversation toggle not delivered (WS connection hiccup) | The next frame carries the current flag → synchronous within 1 turn at the latest |
| `voiceMode=true` but the `ANSWER` reply is very long | Accepted. Only a note: `MarkdownToSpeech` will prepare the markdown for TTS anyway. There are no hard length caps in v1 |

---

## 12. Open questions (for v2)

- **Voice profile** — should the user persist voice style preferences (e.g. *"very terse"*, *"explanatory"*)? Today: only on/off.
- **Inline code in voice output** — single-backtick code is removed as markup by the stripper, the text is spoken. Unpleasant for long paths / URLs; the prompt convention already advises fences.
- **Per-engine voice strictness** — some engines (e.g. Marvin as a deep-think worker) should possibly **ignore** voice mode, because their answers go to Arthur, not directly to the user. v1 ignores that — workers render no voice block.
- **STT tolerance without TTS out** — if it turns out that solo STT (dictation without reading aloud) also needs tolerance: a separate `sttTolerance` toggle. Not today.

---

## 13. Talk mode (client, web UI)

Talk mode is the hands-free mode of the chat editor (📞 button in `ChatComposer.vue`): the user speaks continuously, without keyboard or mouse. It is **purely client-side** — the brain sees of it only the combined `voiceMode` flag (§2). No backend call, no LLM in the command recognition.

### 13.1 Two-stage pipeline

Talk mode does **not** rely on STT silence detection as a sentence-end signal — that is unreliable (the user takes a thinking pause in the middle of a sentence). Instead:

- **Stage 1 — capture (block mode):** the composer runs in multiline; every final STT phrase is merely **appended** to the buffer. Nothing is sent automatically on a speech pause. The user sees the growing prompt and commits explicitly.
- **Stage 2 — analyze:** every phrase is checked against a **status-gated command table**. A hit executes the action; the command text is stripped from the dictated content (tail match, so that the command is also recognized at the end of a sentence: *"…that was the plan, computer send"*).

A later **direct mode** (silence-based auto-send) is conceivable as a second mode — v1 is deliberately block-only.

### 13.2 Status model

| Status | Behavior |
|---|---|
| `OFF` | Talk mode off. The microphone button dictates (if active) without command interpretation. |
| `ACTIVE` | Collects speech; honors `send` / `clear` / `pause` / `end`. |
| `PAUSED` | The mic keeps running, but dictation is **discarded** and the assistant stays silent; honors only `resume` / `clear` / `end`. For side conversations in the room or thinking. |

### 13.3 Voice commands

A command is `<trigger name> <word>`, e.g. **"Computer send"**. The default trigger is **"Computer"** (speech recognition transcribes this reliably, unlike engine names such as "Arthur") plus "Vancetope".

| Action | Default words | allowed in |
|---|---|---|
| `send` | senden, abschicken, send | ACTIVE |
| `clear` | korrektur, verwerfen, correction, clear | ACTIVE, PAUSED |
| `pause` | pause, stopp, stop | ACTIVE |
| `resume` | weiter, fortsetzen, resume, continue | PAUSED |
| `end` | ende, beenden, end | everywhere |

DE and EN synonyms are both in the default, because the STT language follows the chat language.

### 13.4 Configuration

The command config is a profile-persistent web UI setting `webui.speech.talkCommands` (JSON, cookie-backed like the other `webui.speech.*` prefs). The default is bundled; an override merges per field (synonym lists replace the default list completely). It is edited in **Profile → Speech & audio → Talk mode voice commands** (trigger names, "name required", words per action). Malformed JSON falls back fail-safe to the default, so that a broken setting never disables talk mode.

The `requireTriggerName` default is **true**: a bare spoken "send" flows in as text, only "Computer send" commits — protection against false triggers.

### 13.5 Further rules

- **Idle timeout:** 120 s without mic input *and* without assistant output → talk mode hard off.
- **Manually tapping 🎤/🔊** while talk mode is active → hard off (the user takes control).
- **Persistence:** tab-scoped `sessionStorage`; survives a session switch (composer remount), not a tab restart.
- **voiceMode coupling:** talk mode on (ACTIVE or PAUSED) ⇒ `voiceMode=true` (§2).
- **Implementation:** status/orchestration in `ChatComposer.vue`; the pure matching logic (`matchTalkCommand`/`stripCommandTail`/`normalizeForMatch`) lies side-effect-free in `chat/talkCommands.ts` with unit tests.

---

## Status

The spec is in draft as of 2026-05-26. Design decisions:

- **Single boolean** `voiceMode` — the UI may show several switches, the brain sees one.
- **Speaker + talk mode trigger**, microphone solo does not.
- **Per WS frame**, not session/process state.
- **The last message wins** on multi-drain.
- **Pebble block at the end** of the prompt because of the Anthropic cache.
- **No new action type** in v1 — Eddie uses `RELAY_INBOX`, Arthur uses the `doc_write(kind="text", …)` fallback.
- **Workers** (Ford/Vogon/Marvin/…) ignore the flag in v1.
- **Talk mode (§13)** is client-side, block mode (no silence auto-send), deterministic voice commands `<name> <word>` with the default trigger "Computer"; direct mode is v2.
