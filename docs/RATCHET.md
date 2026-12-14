# Quality ratchet

A ratchet fails only when a change makes things worse. Every number in
`.metrics/ratchet.json` may go down or stay where it is, never up. The check is
`scripts/ratchet/ratchet.mjs`; it runs in the pre-push hook and by hand
(jukebox-tv#48).

Two of the three ratchets from #48 are here: **jscpd clones** and **lint
suppressions**. The third, **CRAP >= 10**, is not yet — see the last section.

## What is measured

| Baseline key | Meaning | Rule |
| --- | --- | --- |
| `jscpd.clones`, `jscpd.duplicatedLines`, `jscpd.duplicatedTokens` | jscpd 5.4.3 with `--min-lines 5 --min-tokens 40` over the in-scope files | may not go up |
| `suppressions.SuppressLint`, `suppressions.SuppressWarnings` | the annotations in Java/Kotlin sources (comments and string literals are ignored) | may not go up |
| `suppressions.tools:ignore` | the attribute in XML resources and manifests | may not go up |
| `suppressions.lintBaseline` | `<issue>` entries of any tracked `lint-baseline*.xml` whose `<location file="...">` points into Jukebox sources | may not go up |
| `jscpd.version`, `jscpd.minLines`, `jscpd.minTokens` | the tool and options the numbers were produced with | must match the script |

A different jscpd version can count differently, so the version is part of the
baseline: the check fails with `jscpd.version: baseline 5.4.3, now ...` until
the baseline's version is installed or the baseline is regenerated on purpose.

## Scope

Only git-tracked files, and only Jukebox ones. One rule decides, `isJukeboxPath`
in `scripts/ratchet/lib.mjs`:

- any path under `net/tfour/jukebox/` — every source set, the tests included;
- any path under a `stjukebox/` directory — the flavor's own source set
  (`src/stjukebox/`), resources and manifest included;
- the Jukebox scripts: `scripts/`, `.github/scripts/`, `.githooks/` and
  `gradle/pitest-jukebox.gradle`.

Only `.java`, `.kt`, `.xml`, `.gradle`, `.sh`, `.mjs` and `.js` files are read.
Everything else is never measured: exoplayer, leanback and the other upstream
trees, `src/main`, docs and workflows. A `testStjukebox` file counts through
its package only, so a Jukebox test of an upstream class (upstream package) is
out of scope.

The in-scope files are handed to jscpd one by one; jscpd never walks the
repository on its own.

## Commands

```
node scripts/ratchet/ratchet.mjs check        # compare with .metrics/ratchet.json
node scripts/ratchet/ratchet.mjs regenerate   # rewrite .metrics/ratchet.json from the tracked files
node --test scripts/ratchet/test-ratchet.mjs  # the ratchet's own tests
```

`check` exits `0` when nothing is above the baseline, `1` when a number went
up (each offending key is listed with its baseline and current value) and `2`
when it cannot measure: no baseline, jscpd missing, or uncommitted changes in
a file it reads (commit or stash them first — it measures what you push).

Needs node, git and jscpd 5.4.3 on `PATH`:

```
npm i -g jscpd@5.4.3
```

## Pre-push hook

`.githooks/pre-push` runs the check first, before the `SKIP_MUTATION`
short-circuit: that flag only skips the mutation check, the ratchet is cheap
(well under a second) and has no CI job. As for any hook, `git push --no-verify`
skips all of it.

## Lowering the baseline

When a change brings a number down, `check` says so and names the key. Run
`regenerate` and commit `.metrics/ratchet.json` in the same change. When a
number is below the baseline and nothing is above, the check passes either
way; the lowered baseline keeps the gain.

`regenerate` prints `raised <key>: <old> -> <new>` for every number it would
move up. Such a baseline is only legitimate together with the change that
caused it and should be visible in review.

## Not ratcheted yet: CRAP >= 10

#48 also asks for a CRAP ratchet: no function with CRAP >= 10 that was not
already over 10. CRAP needs per-method coverage (JaCoCo on the stjukebox unit
tests) plus cyclomatic complexity; complexity alone is not enough.

It is not part of this change. The Gradle run that produces the JaCoCo report
(`./gradlew --offline :common:testStjukeboxDebugUnitTest
:smarttubetv:testStjukeboxDebugUnitTest`) could not be configured in the
environment where this ratchet was written — it stops in `settings.gradle`
with `Could not read script '.../SharedModules/core_settings.gradle' as it
does not exist` (submodules not checked out, no dependency cache) — so no
real coverage could be produced and no CRAP numbers are committed. Nothing
here fakes them: there is no `crap.*` key in the baseline and no CRAP check.

To add it later, on a machine where those two test tasks run:

1. Attach JaCoCo to `testStjukeboxDebugUnitTest` in `common` and `smarttubetv`
   and keep the XML report.
2. Compute CRAP per method: `CC^2 * (1 - coverage)^3 + CC`.
3. Add the over-10 methods to the baseline as a list, with the #48 rule: the
   list may not grow and no method may cross 10.
