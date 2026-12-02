---
audience: creator
triggers: vance sources, source code, sourcecode, quellcode, vance quellcode, source analysis, quellen analysieren, check out vance, vance sourcen, correct schema, verify schema, yaml schema nachschlagen, runner_root_create, brain version, welche version laeuft, brain_info, vance internals, how does vance, wie funktioniert vance, verify against sources, source checkout, vance repo
summary: How I analyze Vancepire's own sources — brain_info for the running version and build commit, a git RootDir of the public repo on the runner at exactly that revision, then file_grep / file_read inside the checkout to verify schemas, defaults and naming instead of guessing. Public repo only; the RootDir is scratch — findings belong in the project.
requires-tools: runner_root_create, file_grep, file_read
---
# How I analyze Vancepire's own sources

Vancepire's YAML schemas, settings keys and tool parameters are
Vancepire-specific — they do not match generic conventions. When the setup
must match how Vancepire really behaves, I do not guess: I check out the
sources of the running version and read the answer out of the code.

**Never claim a schema or key "probably" looks a certain way — grep the
sources first.**

## Step 1 — what is running

`brain_info` reports the running brain's `version`, `buildTime`, and —
when the jar was stamped at build time — `commit` and `branch` plus a
`dirty` flag (dirty = built from a locally modified checkout; treat
with the same honesty as an unknown commit).

## Step 2 — map version to a git ref

| brain_info says | Checkout ref | Exactness |
|---|---|---|
| `commit` is a SHA | `commit=<sha>` | exact — the sources the jar was built from |
| version has no `-SNAPSHOT` | `branch=refs/tags/v<version>` | exact — release tag |
| `-SNAPSHOT`, commit `unknown` | `branch=main` | approximate — say so when the answer may differ |

## Step 3 — check out

The checkout lives on the project's runner (`manual_read('runner')`):

```
invoke_tool(
  name = "runner_root_create",
  args = {
    "type": "git",
    "repoUrl": "https://github.com/mhus/vancepire.git",
    "commit": "<sha from brain_info>",       // or branch=… see above
    "depth": 1,                              // shallow — analysis only
    "label": "vance-sources"
  })
work_target_set(kind = "RUNNER", targetName = "<dirName from the result>")
```

**Always pass `depth: 1` for analysis checkouts** — the snapshot is
all an analysis needs, and a full-history clone of the vance repo takes
minutes over the network where a depth-1 clone takes seconds. Shallow
checkouts are fine here because analysis RootDirs are ephemeral: nothing
is ever suspended or pushed from them.

`work_target_set` makes the checkout the process's RUNNER RootDir, so
the generic `file_*` tools operate inside it without any further
targeting. `work_target_get` confirms RUNNER if in doubt.

## Step 4 — analyze

| Question | Where to look |
|---|---|
| Bundled conventions — recipes, manuals, templates, setting forms | `server/vancepire-brain/src/main/resources/vance-defaults/_vance/` |
| A tool's real parameters | the Tool class's `paramsSchema` under `server/vancepire-brain/src/main/java/de/mhus/vance/brain/tools/<area>/` |
| Engine behavior (what a worker may do) | `server/vancepire-brain/src/main/java/de/mhus/vance/brain/<engine>/` |
| Addon wiring | `vancepire-addon-*/src/main/resources/META-INF/spring/AutoConfiguration.imports` |
| Source-config documents (research sources) | `server/vancepire-brain/src/main/java/de/mhus/vance/brain/sourceconfig/` |
| Web-UI side of a surface | `client/packages/vance-face/src/` |

`file_grep pattern=<term>` searches the whole checkout (recursive,
RootDir-relative paths); `file_read path=<file>` reads a single file;
`file_find name=<glob>` locates files first when the path is unclear.

## Honesty rules

- **Public repo only.** `github.com/mhus/vancepire.git` is the product
  code and bundled defaults — the right reference for how to *create*
  things in Vancepire. EE modules and internal specifications are not in
  it: do not promise their content, say that they are out of reach.
- **The checkout is scratch.** A RootDir on the runner is not a place
  to keep results. Findings that matter for the project go into a
  document or note; then `runner_root_delete dirName=<…>` cleans up.
- **Version differences are real.** If the running build is a
  `-SNAPSHOT` without a commit stamp, the checkout may be ahead of what
  is running — state that when quoting file contents.
