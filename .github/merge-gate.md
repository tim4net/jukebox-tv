# Merge gate

Tim's new PR flow (2026-11-20): a routine PR merges once CI is green, the
changed-line revert/mutation check passes, and there's a screenshot or live
check. Bob signs off only on risky changes. This gate automates the first
two checks for jukebox-tv.

## The two jobs

**1. Risky paths** (`.github/workflows/merge-gate.yml`, engine
`scripts/merge-gate/risky-paths.mjs`, globs in
`.github/merge-gate.config.json`).

Runs on every PR. When the PR touches payments, auth/2FA, secrets, CI
publish/release, migrations/schema or core architecture files (Bob's exact
globs — do not widen or narrow them without Bob), the job adds the
`needs-bob` label and posts one comment listing the files. It never fails
the gate — it routes the PR to Bob. A test-only change on a risky path
still flags. The engine is vendored from tim4net/partyq (same file, same
contract).

**2. PIT mutation check** (`.github/workflows/merge-gate-mutate.yml`,
engine `gradle/pitest-jukebox.gradle` + `scripts/merge-gate/pitest-targets.mjs`
+ `scripts/merge-gate/pitest-check.mjs`).

PIT 1.15.0 on the classes the PR changes under `net.tfour.jukebox` only
(upstream SmartTube packages are never mutated), run against the
stjukebox unit-test source sets (`:common:testStjukeboxDebugUnitTest`,
`:smarttubetv:testStjukeboxDebugUnitTest`). Threshold: no surviving mutant
on a changed line; if line-level data is unavailable, mutation score
>= 80% on the changed classes with every survivor listed. Survivors on
unchanged lines are listed but do not fail the gate.

Schedule (Bob's spec, hard): the `mutate` label — **never on every
push**, and never attached to `build-apks.yml`. Add the `mutate` label
to a PR to run the check there; manual dispatch runs the same check over
the classes changed in the last 24h on this branch, reusing PIT's
incremental history (cached between runs). Nightly is **not** wired:
scheduled workflows only fire from the default branch (`master`) and
this gate targets `jukebox-p0-tv`, so a cron in this workflow would be
a no-op. A real nightly needs a thin dispatcher on `master` that checks
out `jukebox-p0-tv` — a separate, master-targeting PR, not this one.

## Why PIT via the command line, not the Gradle plugin

The official plugin doesn't support Android modules and its Android fork
would force-upgrade this repo's AGP 7.4.2 to 8.5.1+ — out of scope for a
gate slice. So `gradle/pitest-jukebox.gradle` runs the same PIT engine
(org.pitest 1.15.0) through its command-line entry point; see the header
there. If the plugin situation changes, swap the task for the plugin; the
workflows, targets script and checker stay the same. Bob signs off on
this call (the gate touches CI publish).

## Local use

Install the pre-push hook once per clone (Bob's spec §b):

```
scripts/merge-gate/install-hooks.sh
```

Every push then runs the mutation check on the Jukebox classes it changes
(diffed against the merge-base with `origin/jukebox-p0-tv`). Skip it for
a docs-only push with `SKIP_MUTATION=1 git push` — CI on the `mutate`
label still runs the real check. The hook fails closed when it cannot
find the merge-base (fresh clone that hasn't fetched the base): fetch it
or use the `SKIP_MUTATION=1` escape hatch.

In an offline sandbox, pass extra Gradle arguments (e.g. a local-repo
init script) with `MERGE_GATE_GRADLE_ARGS`:

```
MERGE_GATE_GRADLE_ARGS="-I /path/to/local-repo.init.gradle --offline" git push
```

The hook checks `HEAD`, so it first reads the push lines git passes on
its stdin (`<local ref> <local sha> <remote ref> <remote sha>`). A push
that carries any other commit (`git push origin other-branch` while a
different branch is checked out) or that starts from a dirty working tree
is refused: check out the commit you are pushing, commit or stash, then
push again. A push that only deletes refs has nothing to check, and a
push line the hook cannot read is refused too. `SKIP_MUTATION=1` skips
this guard as well: the hook exits before it reads stdin.

Run the pieces by hand:

```
# What would PIT target for this branch?
BASE_SHA=$(git merge-base HEAD origin/jukebox-p0-tv) node scripts/merge-gate/pitest-targets.mjs
# Run PIT for one module (lists come from pitest-targets.json):
./gradlew --no-daemon :common:pitestMutate \
  -PpitestTargetClasses=net.tfour.jukebox.room.JukeboxProtocol \
  -PpitestTargetTests=net.tfour.jukebox.room.JukeboxProtocolTest
# Enforce the threshold:
node scripts/merge-gate/pitest-check.mjs --targets pitest-targets.json
# Risky-path check for this branch:
BASE_SHA=$(git merge-base HEAD origin/jukebox-p0-tv) node scripts/merge-gate/risky-paths.mjs
# Risky-path unit tests:
node --test scripts/merge-gate/test-risky-paths.mjs
# Pre-push hook tests (the stdin guard, in scratch repos):
node --test scripts/merge-gate/test-pre-push.mjs
```

## Version-code check (jukebox-tv#64)

`scripts/check-version-code.sh` is the cheapest check of the gate: POSIX
sh, git + grep only, no Gradle, about 60 ms.

**Rule.** A branch that changes app code must carry a
`JUKEBOX_VERSION_CODE` (in `gradle.properties` — the single source; both
`versionCode` spots in `smarttubetv/build.gradle` and `JukeboxFlavorTest`
read it) that is **greater** than the one on the current tip of the base
branch. Equal or lower fails with exit 1 and names the fix:

```
versionCode 2506 is not above jukebox-p0-tv's 2507. Rebase and set JUKEBOX_VERSION_CODE=2508 in gradle.properties.
```

How it decides:

- **Base ref**: the argument, then the `BASE_REF` variable, default
  `origin/jukebox-p0-tv`. The number is read at the base branch's **tip**,
  not at the merge base, so it is compared against what is about to be
  merged on top of.
- **App code** is defined once, in the script (`NOT_APP_CODE`):
  everything is app code except `docs/`, `images/`, `scripts/`,
  `.github/`, `.githooks/`, `.reuse/`, `fastlane/`, markdown and licence
  files, the root `.gitignore`, `.gitmodules` and `crowdin.yml`, and the
  `src/test*` / `src/androidTest*` source sets. A path the list has never
  seen counts as app code. The changed-file list is the branch's own
  commits since the merge base (so a docs-only PR that is behind the base
  still passes), with rename detection off (so a source file moved into
  `docs/` still counts).
- **Exit 0**: the number is greater; or no app code changed; or the base tip
  has no `JUKEBOX_VERSION_CODE` in `gradle.properties` (predates the single
  source); or both `HEAD` and the merge base with the base branch lack
  `JUKEBOX_VERSION_CODE` (a branch forked before the single source, or a
  branch that targets a branch without it such as `master` — the weekly
  upstream-merge push goes through this hook too and must not be told to
  rebase onto `jukebox-p0-tv`).
- **Exit 1**: the number is not above the base tip; `JUKEBOX_VERSION_CODE`
  was deleted on `HEAD` after being present at the merge base; the line on
  either side is non-canonical (leading whitespace, spaces around `=`, or
  `:` / space separators), is not a positive plain integer (`>= 1`), or is
  defined more than once; or the base ref cannot be resolved (fetch it, or
  pass one).
- **Exit 1** as well when the branch and the base share no history (no
  merge base, so nothing to diff against): the message says to pass the
  base the branch actually targets. **Exit 2** (usage) for more than one
  argument.

A `jukebox-p0-tv` PR that predates the single source is still caught: as
soon as it merges or rebases onto the base it carries the base's number
and fails with the message above — and in CI the merge commit does that
for it (see below).

Run it by hand and run its tests (real temporary git repos under the
git-ignored `tmp/`):

```
scripts/check-version-code.sh
scripts/check-version-code.sh origin/some-other-branch
node --test scripts/merge-gate/test-check-version-code.mjs
```

The pre-push hook runs it **before** it looks at `SKIP_MUTATION`, so
skipping the mutation check never skips this one.

**In CI — not wired yet.** No workflow calls the script today; this PR
adds no workflow and no `push` trigger. The cheap per-PR `risky-paths` job
above (or a sibling job in the same file) can call it with one step. The
job already checks out with `fetch-depth: 0`, which brings every branch as
`origin/<name>`, and it already runs on `opened`, `synchronize` and
`reopened`:

```yaml
      - name: Version-code check
        env:
          BASE_REF: origin/${{ github.event.pull_request.base.ref }}
        run: sh scripts/check-version-code.sh
```

Pass the base *branch name*, as above, not `base.sha`: the script compares
against the branch tip and prints the branch name in its message. On a
`pull_request` checkout `HEAD` is the PR merge commit, which works as is
(merge base = base tip, so the diff is the PR's own change). If the base
ref is missing the step fails closed with `cannot resolve base ref`.

**Known gap: two open PRs that claim the same number.** A PR gets a
`synchronize` event only when its own branch is pushed to, never when the
base branch moves under it. If two open PRs both carry 2508 and one of
them merges, the other one's last run is still green until its next push;
the local hook only sees pushes too. Closing that needs **"Require
branches to be up to date before merging"** on the `jukebox-p0-tv`
protection rule: the *Update branch* button then produces a `synchronize`
event, the check re-runs against the new base tip and fails with the
message above. Switching that setting on is the repo owner's call; this
PR does not change branch protection.

## Proof

- Demo PRs (linked in the gate PR): one passing case (a covered change —
  PIT green) and one deliberately failing case (an uncovered change —
  surviving mutant on a changed line). Both carry the `mutate` label and
  target this branch (not `jukebox-p0-tv`), so the gate runs on them
  without landing anything; they are closed unmerged.
- The gate PR itself demonstrates the risky-paths job: it touches
  `.github/workflows/**`, `smarttubetv/build.gradle` and
  `common/build.gradle`, so it gets `needs-bob` + a comment.

## Known gaps

- PIT + Robolectric: every stjukebox test runs under Robolectric, and PIT
  executes those tests in its own minion JVMs. The task forwards the
  unit-test task's system properties and classpath; if a class's tests
  cannot run under PIT at all, the checker lists the class as uncovered
  and fails the gate rather than silently passing it.
- Fork PRs can't write labels/comments with the default token, so the
  risky-paths job's label step is best-effort there.
- The ratchet issues (jscpd, CRAP, lint disables — jukebox-tv#48) are
  separate and out of scope here.
