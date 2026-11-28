# `{{ lang }}` für Recipe-Pebble-Templates verdrahten

> Ziel: die `lang`-Variable im Render-Kontext für Recipe-Prompt-Templates
> mit dem aufgelösten `chat.language` (oder optional `content.language`)
> aus dem `LanguageResolver` befüllen, damit Recipe-Autoren in ihren
> Pebble-Templates `{% if lang == "de" %}…{% endif %}` schreiben können.
>
> Status: **noch nicht umgesetzt.** Slart-Phases + Zaphod-Synthesizer
> bekommen die Language-Settings inzwischen über einen `## Languages`-
> Block am System-Prompt (siehe `de.mhus.vance.brain.context.LanguageContextResolver`),
> aber das Pebble-Slot `{{ lang }}` in Recipe-Templates bleibt leer.

## Aktueller Stand

- `PromptContextBuilder.lang(@Nullable String lang)` existiert
  (`vance-brain/src/main/java/de/mhus/vance/brain/prompt/PromptContextBuilder.java:141`)
  und legt einen `"lang"`-Key in die Pebble-Render-Map, **wenn der
  Aufrufer die Methode benutzt**.
- **Niemand ruft `.lang(...)` auf.** `grep -rn "\.lang(" vance-brain/src/main`
  liefert keinen einzigen Treffer in Production-Code (Stand 2026-05-24).
- Konsequenz: `{{ lang }}` in einem Recipe-`promptPrefix` rendert zu
  leerem String; `{% if lang == "de" %}` ist immer false.

## Was zu tun ist

### 1. `chat.language` zentral in den PromptContext einspielen

Es gibt eine Handvoll Stellen, an denen `PromptContextBuilder.forProcess(...)`
gebaut wird. Statt jede einzelne anzufassen, die `forProcess`-Factory
selbst um den Language-Lookup erweitern.

**Datei:** `vance-brain/src/main/java/de/mhus/vance/brain/prompt/PromptContextBuilder.java`

```java
public static PromptContextBuilder forProcess(
        ThinkProcessDocument process,
        @Nullable LanguageContextResolver languageContextResolver) {
    PromptContextBuilder b = new PromptContextBuilder()
            .tenantId(process.getTenantId())
            .projectId(process.getProjectId())
            // … wie bisher
            ;
    if (languageContextResolver != null) {
        @Nullable String lang = languageContextResolver.resolveChatLanguage(process);
        if (lang != null) b.lang(lang);
    }
    return b;
}
```

Voraussetzung: `LanguageContextResolver.resolveChatLanguage(ThinkProcessDocument)`
neu hinzufügen (nur das `chat.language` via Session→userId-Cascade, ohne
Fallback auf `DEFAULT_LANGUAGE` — leer bleibt leer, sonst hätte jedes
Recipe-Template plötzlich `lang == "en"` aktiv).

**Alternative ohne Signaturänderung an `forProcess`:** Builder bleibt
wie er ist, aber jeder Aufrufer wird einzeln verdrahtet. Heute sind das:
`ArthurEngine`, `EddieEngine`, `Ford`, `JeltzEngine`, `ZaphodEngine`,
`RecipeResolver`, `SkillPromptComposer` — etwa 7 Stellen. Überschaubar,
aber jede Stelle braucht den Helper als DI-Feld.

### 2. `lang` zusätzlich für `content.language`?

Pebble braucht nur einen Bezeichner pro Wert. Es lohnt sich, zwei
Variablen zu trennen:

- `{{ chatLang }}` — `chat.language`, für „antworte in dieser Sprache"
- `{{ contentLang }}` — `content.language`, für „schreibe das Dokument in
  dieser Sprache"

`{{ lang }}` als Alias auf `chatLang` für Rückwärts-Kompatibilität (wenn
es jemals Recipes mit `{{ lang }}` gegeben hätte — Stand heute: keine).

Im `PromptContextBuilder` heißt das:

```java
public PromptContextBuilder chatLanguage(@Nullable String lang) {
    if (lang != null && !lang.isBlank()) {
        map.put("chatLang", lang);
        map.put("lang", lang); // alias
    }
    return this;
}
public PromptContextBuilder contentLanguage(@Nullable String lang) {
    if (lang != null && !lang.isBlank()) map.put("contentLang", lang);
    return this;
}
```

### 3. Dokumentation

- `specification/public/recipes.md` §5 (Pebble-Templating): Variable `lang` /
  `chatLang` / `contentLang` in der Liste der Render-Variablen erwähnen.
- `planning/archive/prompt-template-migration.md` §1 listet `lang` schon als
  Soll-Variable — der Eintrag stimmt dann erstmals.

## Warum nicht jetzt

- Aktuell hat **kein einziges Production-Recipe** ein `{{ lang }}` im
  Template. Wenn jemand das braucht, kommt es mit dem konkreten Recipe-
  Bedarf zusammen (z.B. ein Recipe, das deutsche User mit deutschen
  Beispielen + englische User mit englischen Beispielen versorgen will).
- Die Slart-/Zaphod-Wiring via `## Languages`-Block deckt den
  Hauptbedarf ab — der LLM bekommt die Sprache instruktiv mitgeteilt,
  auch ohne Pebble-Variable.
- Eingestiegen wird, wenn das erste Recipe mit Tier-/Sprach-
  Verzweigung auftaucht. Dann zusammen mit dem ersten konkreten
  Anwendungsfall.

## Testskizze (für später)

- Unit-Test in `PromptContextBuilderTest` (oder neu): `forProcess(...)`
  liefert eine Map mit `"chatLang"`/`"lang"` gefüllt, wenn der
  Helper-Mock einen Wert zurückgibt; leere Keys, wenn nicht.
- Integrationstest in `RecipeLoaderTest` (optional): ein Recipe mit
  `{% if chatLang == "de" %}Antwort auf deutsch{% endif %}` rendert
  beim Laden korrekt aus.
