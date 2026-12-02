# Addon System

> How a third party extends the brain with their own engines and tools: a Maven module as an ordinary dependency with
> Spring auto-configuration. There is no loading at runtime, no bundle format and no web extensions.

## 1. What an addon is

A Maven module that is included in the distribution at build time and contributes beans, recipes, manuals or prompt fragments.
The reference is `vancepire-addon-nutrimat`. Addons apply to the whole server.

The asymmetry is hard: an addon imports `vancepire-api`, `-toolpack`, `-shared` and `-brain` (scope `provided`),
the core never references addons.

## 2. Creating one

1. A Maven module with the dependencies named.
2. An `@AutoConfiguration` class that scans its own package, registered in
   `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
3. Contribute beans: `ThinkEngine`, `Tool`, `KindHandler`, …
4. For an engine at least one recipe under `src/main/resources/vance-defaults/_vance/recipes/`.
5. Enter the dependency in `server/vancepire-distribution/pom.xml` and rebuild.

Intended as extension points are `ThinkEngine`, `Tool`, recipes, guards and the runner protocol. For everything else
there is no compatibility promise.

## 3. `VanceAddon`

`de.mhus.vance.shared.addon.VanceAddon` is an optional marker. A bean of it appears in Insights with `id()`,
`displayName()` and `status()` (free text, `null` = nothing to report). This helps when comparing
experiment runs.

## 4. Manuals and cascade resources

An addon ships manuals, recipes, setting forms and skills in its own module:

```
<addon>/src/main/resources/vance-defaults/_vance/<topic>/<file>
```

`DocumentService.lookupCascade()` finds them on the classpath without further registration; listings go over all JARs
(`classpath*:`). For the same path the order on the classpath decides, so never keep the same resource in the brain
and in the addon.

## 5. Document kinds in the brain (`KindHandler`)

So that the central `doc_write(kind=…, path=…, content=…)` tool and the
`KindResolver` recognize an addon-specific kind as known, the addon exports
a Spring bean
of type `KindHandler`:

```java
// <addon>/server/src/main/java/.../FooKindHandler.java
package de.mhus.vance.addon.brain.foo;

import de.mhus.vance.shared.document.kind.KindHandler;
import org.springframework.stereotype.Service;

@Service
public class FooKindHandler implements KindHandler {
    @Override public String getName() { return "foo"; }
}
```

Spring's `@ComponentScan(basePackageClasses=<AddonConfig>.class)`
picks up the bean. The central `KindRegistry` (in the `vance-shared`
module, `@Service`) collects all `KindHandler` beans via constructor
injection at boot and exposes `Set<String> names()` (immutable).

The `KindResolver` consults the `KindRegistry`:

- **exact match** (case-insensitive) — direct hit
- **substring match** — e.g. "foo-event" → `foo` (tolerant fallback)
- **unresolvable on create** → `"text"` as the ultimate fallback (silent;
  is **not** in the manual, so that the LLM treats `kind` as a mandatory param)
- **unresolvable on update** → the existing `kind` stays

This makes the LLM `doc_write(kind="foo", …)` robust against typos
or unknown kind values, without the addon having to write tool glue for it.
`KindHandler` is thus more than a name carrier — it is the **service per
kind**. `getName()` is the registration; `validate()` is the first
capability (others such as codec normalization or migration can follow as
default methods without breaking the contract).

#### Validation via `validate()`

A kind opts in to semantic checking by having its handler override `validate`
(default: empty list = "structurally valid, no checks"):

```java
@Override
public List<Finding> validate(String content, KindValidationContext ctx) {
    // Report parse errors as a finding instead of throwing; add semantic checks.
    // ctx carries tenantId/projectId/docPath/mimeType + DocRefs (reference checks).
    return findings; // Finding(Level ERROR|WARNING, location, code, message)
}
```

Three patterns, depending on effort:

1. **Name-only** — handler without `validate` (lambda bean in `BuiltInKindHandlers`
   or an `@Service` with only `getName()`). No check; `kind_validate`
   reports "ok". For codec-less, free-form kinds (`text`, `schema`, `compose`, …).
2. **Parse-validate** — `CodecKindHandler` with the `parse`+`supports` method
   references of the codec (registered in `CodecKindHandlers`). Runs the codec
   and reports structural malformation as a `<kind>-parse` ERROR. The cheap
   baseline for every codec-based kind (`sheet`, `chart`, `graph`, …).
3. **Semantic** — a dedicated `@Service` handler that overrides
   `validate` and checks domain-specifically (reference existence via
   `ctx.docs()`, mandatory fields, cross-references). Ideally delegates to an
   existing validator instead of duplicating it. References:
   `RecordsKindHandler` (records schema), `CanvasKindHandler` (graph → delegates
   to `CanvasValidationService`), `WorkPageKindHandler` (→ workbook block validator).

#### Kinds for Vance's own configuration documents — prefix `vance-`

Not every kind describes user content. Vance's own configuration also lives
in the document layer (workflows, recipes, scheduler, events, server tools,
guards, wizards, setting forms) and is typeable like any other document.
Such kinds carry the prefix **`vance-`**: `vance-workflow` (first representative,
see [workflows](workflows.md) §2.5), plus `vance-scheduler` ([scheduler](scheduler.md) §2a); in future `vance-recipe`, …

Two rules that distinguish this family from content kinds:

- **Kind ≠ location.** A configuration document becomes *active* only by
  lying at the cascade path of its loader (`_vance/workflows/<name>.yaml` etc.).
  The kind only says *what* the document is — drafts and copies outside the
  active path carry the same kind and are validated the same way. The handler
  therefore must **not** make the path a validation criterion.
- **Handler unconditional, even if the loader is not.** Subsystem loaders
  often hang on a feature flag (`MagratheaWorkflowLoader` on
  `vance.services.magrathea`). The `KindHandler` must not inherit this condition,
  otherwise a kind disappears from the registry depending on configuration.
  In practice this means: the validation calls the loader's **static**
  parse path (`MagratheaWorkflowLoader.parseYaml`), not the bean. The handler lives
  in the package of its subsystem (`shared/magrathea/WorkflowKindHandler`), not with
  the document kinds — the domain that owns the format also owns its checking.

**Caution `KindResolver`:** the fuzzy fallback only matches *request contains
registered name*. An LLM that writes `kind: "workflow"` instead of `"vance-workflow"`
hits nothing and silently lands on `text`. Prefix kinds therefore do not belong
in tool descriptions from which a model is supposed to guess the name —
they are set by the authoring paths (Slartibartfast, templates).

**Consumers:** the central `KindValidationService` (`vance-shared`) calls
`handler.validate` and aggregates to `{ ok, errors, warnings, findings[] }`;
on top of it sit (a) the LLM tool **`kind_validate`** (explicit agent self-check,
checks `content` *or* a stored `path`), (b) the REST route
`GET /brain/{tenant}/documents/validate`, and (c) the **automatic
write-path check** in the body-write tools.

**Auto-validation on doc write:** the canonical body-write tools
(`doc_write`, `doc_append`, `doc_edit`, `doc_replace_lines`) call
`KindValidationService.validateContent` after every write over the freshly
written body (against the stamped `kind` of the document, fallback
header inference) and attach the result envelope under the key
`validation` to their tool return — **only if there are actionable findings**.
This way the agent gets structural errors (broken YAML front matter, dangling
canvas edges, records schema violation) back in the same turn as direct feedback,
instead of a defective document being persisted silently; a separate
`kind_validate` call after the write is unnecessary. Central integration point:
`KindToolSupport.writeBody` / `KindToolSupport.validateWritten` (`vance-brain`).
The check is **strictly advisory** — it never blocks the write (the body is
already flushed), and a clean body or a kind without a validator delivers
no `validation` field at all (no noise on plain-text writes). The
`kind-unknown` WARNING is suppressed in the write feedback (a missing addon is
no agent error), but stays visible in the explicit `kind_validate` tool.

**Unknown kind = WARNING, never ERROR:** if no handler is registered for a set `kind` (addon not installed / new kind), `kind_validate` delivers a single `kind-unknown` WARNING (`ok` stays `true`) — new
kinds and missing addons are never counted as errors. The registration
contract (`getName()`) remains unaffected.

Full design + phase plan: [`planning/archive/kind-handler.md`](../planning/archive/kind-handler.md).

## 6. Prompt fragments per engine

An addon can inject **trigger instructions** into an engine system prompt
— e.g. *"if the user says `weather` → `weather_lookup`"*. This
complements the `manual_read` pattern for content that must **always** be in
the prompt (tool triggers, hard rules), not only on demand. Manuals
remain the source for schema details and deeper guidance.

Convention — one markdown snippet per engine per addon:

```
<addon>/src/main/resources/vance-defaults/_vance/prompts/<engine>/<addon-id>.md
```

Example: `vancepire-addon-weather/.../prompts/arthur/weather.md`
extends the Arthur prompt; `prompts/eddie/weather.md` would extend Eddie
if the addon supplies it.

`AddonPromptFragmentRegistry` (in `vance-brain`) scans
`classpath*:vance-defaults/_vance/prompts/*/*.md` over all JARs at boot,
validates each fragment via Pebble compile (fail-fast), caches per
engine sorted alphabetically. Unlike manuals, fragments do
**not** go through the document cascade — they are pure classpath resources
and do not change at runtime.

Fragments are Pebble templates and see the same render context as
the engine default prompt (`tier`, `provider`, `mode`, `profile`,
`recipe`, `engine`, `lang`, `params`, `voiceMode`).

Full convention (fragment vs. manual, placement rule,
auto-append) in [prompts-and-manuals §7a](prompts-and-manuals.md#7a-addon-fragmente--pebble-snippets-pro-engine).

## License

Vancepire is licensed under AGPL-3.0-only. An addon runs in the same process and uses its classes.
