---
triggers: audio, speech, voice, text to speech, TTS, speak, vorlesen, Sprache erzeugen, Audiodatei, transcribe, transcription, speech to text, STT, transkribieren, Diktat, Untertitel, music, Musik, compose, komponieren, song, sound bed, jingle, audio_speak, audio_transcribe, audio_music, audio_voices, analyze, describe audio, beschreiben, wie ist das Stueck, audio_analyze, Hotblack
summary: How to produce speech, transcribe recordings, compose music, and have audio described/analyzed with the audio_* tool family — tool contracts, languages, voices, costs, anti-patterns.
---
# Audio — Hotblack

The `audio_*` family produces, consumes and **describes** audio
documents: speech (TTS), transcripts (STT), music / sound beds, and
audio analysis. Generated
files land in the document store like any other document — link them
with Markdown (`[listen](path)`), they are playable in the UI.

## The tools

| Tool | What it does | Typical latency |
|---|---|---|
| `audio_speak` | text → speech document (mp3/wav) | 2–10 s |
| `audio_transcribe` | audio document → transcript text | ~real-time factor |
| `audio_analyze` | audio document + question → description (genre, instruments, mood) | 2–15 s |
| `audio_music` | prompt → music / sound clip | 30 s – a few min |
| `audio_voices` | list the voices a TTS model offers | instant |

These tools **generate** or **consume** audio through providers. They are
all **synchronous**: one call, one blocking wait, one document.
Do NOT loop to "improve" a result — every call costs money. For bulk
voice-over, spawn one child per item (Marvin plan).

## Editing audio

Cutting, mixing, joining and converting existing audio documents is a
separate manual, `audio-editing` — read it when `manual_list` shows it; a
server without it has no audio editing.

## Working with audio the user provides

- The user **drops an audio file into the chat** (or names one in the
  project): the attachment hint carries the document id, pass it as
  `documentId`. Two consumers: `audio_transcribe` for the spoken words,
  `audio_analyze` for what the audio IS (see below).
- **Long recordings:** tell the user cost and latency before you
  start (see Costs below). For hour-long material ask first whether
  they want the full transcript or a summary (transcribe, then
  summarize).
- The transcript is text: pass `path` to persist it as a document
  when it is long or should stay around; return it inline when the
  user just asked "what did they say".
- Generated audio is a document like any other — link it in your
  reply (`[listen](path)`), don't describe it at length.

## Analyzing audio

`audio_analyze` sends the clip to an audio-understanding model and
returns a free-text answer to your `prompt` — in the conversation
language by default. Transcribe vs. analyze is the core distinction:

- **"What did they say?"** → `audio_transcribe`.
- **"What kind of music is this? Which instruments? What mood?
  Does it fit as a calm intro bed?"** → `audio_analyze`.

The model **describes, it does not transcribe** — a song's analysis
contains no lyrics. Use it to:

- describe music the user dropped ("wie ist das Stück?"),
- check your own `audio_music` output ("is this really calm piano?"),
- judge recordings ("is this a good take, any background noise?").

Costs scale with clip duration (fractions of a cent per minute for the
bundled models). Analysis answers a question — loop to "look again" is
wasted money; ask precisely instead.

## Language

- `audio_speak` speaks the **conversation language** by default — pass
  `language` only when the text differs from the chat language.
- `audio_transcribe` **auto-detects** — pass `language` to pin it
  (helps with short or noisy recordings).
- `audio_analyze` answers in the **conversation language** — the
  analysis is user-facing text; pass `language` only to override.
- `audio_music` takes `language` for the lyrics; pass
  `language: "none"` for instrumental.

## Voices

Call `audio_voices` first when the user cares about the voice ("a
female German voice", "sounds like a newsreader"). It returns ids +
locales; pass the id as `voice` to `audio_speak`. Omit `voice` for the
model default. Persistent per-user voice presets are not a thing yet —
set `ai.hotblack.default-voice` in the Hotblack settings form instead.

## Costs (approximate)

- Speech: priced per character (fractions of a cent per sentence).
- Transcription: priced per second/minute of audio — a one-hour
  recording is real money; ask before transcribing very long files.
- Analysis: priced per second of input audio, but cheap (well below a
  cent per minute for the bundled models); still worth telling the user
  before analyzing hour-long material.
- Music: priced **per clip** (~$0.04 and up) — the most expensive tool
  here. Generate once. If the user wants variations, say what each
  regeneration costs.

The tool result reports `costUsd` when the vendor reports a price.

## Error handling

The tools return `{error, message, retryable}` — never a stack trace.

- `quota_exceeded` — daily/monthly limit; tell the user, don't retry.
- `content_policy` — the provider refused the prompt (music, analysis);
  rephrase, do not retry verbatim.
- `unsupported_language` / `invalid_choice` — model/voice mismatch;
  check `audio_voices` or pick another alias.
- `timeout` — retryable once; long recordings need patience.

## Anti-patterns

- Reading long documents aloud instead of linking them.
- Generating music to illustrate a point a sentence would make.
- Calling `audio_speak` per paragraph of a long text — one call per
  document, the strip handles the markdown.
- Using `audio_transcribe` to answer "what kind of music is this?" —
  a transcript of a song contains no genre, no instruments, no mood;
  that is `audio_analyze`.