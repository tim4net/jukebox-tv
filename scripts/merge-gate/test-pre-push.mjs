// Tests for the merge-gate pre-push hook's stdin guard (jukebox-tv#67): a
// push of anything but HEAD must not skip the mutation check.
// Run: node --test scripts/merge-gate/test-pre-push.mjs
//
// Each test builds a fresh scratch git repo (mkdtemp) with its own
// origin/jukebox-p0-tv ref and a committed copy of what the hook reads from
// the repo it runs in (HOOK_INPUTS), then runs the REAL hook — this repo's
// .githooks/pre-push, resolved from import.meta.url — with cwd inside the
// scratch repo and the "<local ref> <local sha> <remote ref> <remote sha>"
// lines git would pass on stdin. No Gradle, no Android SDK, no shared state
// between tests.

import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { delimiter, dirname, extname, join } from "node:path";
import { fileURLToPath } from "node:url";

const REPO = fileURLToPath(new URL("../../", import.meta.url));
const HOOK = join(REPO, ".githooks", "pre-push");

const ZERO_SHA = "0".repeat(40);
const UNRESOLVABLE_SHA = "1234567890123456789012345678901234567890";
const NO_JUKEBOX_CHANGE = /no Jukebox classes changed/;
const CHECKOUT_FIRST = /check out the commit you are pushing/i;

// Base commit of every scratch repo. ./gradlew is a stand-in: a hook run
// that reaches the mutation check fails there, loudly, without Gradle.
const BASE_FILES = {
  "README.md": "scratch repo\n",
  "gradlew": '#!/bin/sh\necho "stub gradlew: mutation check failed" >&2\nexit 1\n',
};
const UNCOVERED_CLASS = {
  "common/src/stjukebox/java/net/tfour/jukebox/Uncovered.java":
    "package net.tfour.jukebox;\n\npublic class Uncovered {\n}\n",
};

// git and the hook run without the caller's GIT_* variables, SKIP_MUTATION
// or global/system git config, so the result does not depend on the
// environment the tests are started from.
const CHILD_ENV = (() => {
  const env = {};
  for (const [k, v] of Object.entries(process.env)) {
    if (!k.startsWith("GIT_") && k !== "SKIP_MUTATION") env[k] = v;
  }
  env.PATH = [dirname(process.execPath), env.PATH]
    .filter(Boolean)
    .join(delimiter);
  return Object.assign(env, {
    GIT_CONFIG_GLOBAL: "/dev/null",
    GIT_CONFIG_NOSYSTEM: "1",
    GIT_AUTHOR_NAME: "hook test",
    GIT_AUTHOR_EMAIL: "hook@test.invalid",
    GIT_COMMITTER_NAME: "hook test",
    GIT_COMMITTER_EMAIL: "hook@test.invalid",
  });
})();

function git(cwd, ...args) {
  const r = spawnSync("git", args, { cwd, env: CHILD_ENV, encoding: "utf8" });
  if (r.status !== 0) {
    throw new Error(`git ${args.join(" ")} failed (${r.status}):\n${r.stderr}`);
  }
  return r.stdout.trim();
}

// What the hook reads from the repo it runs in, besides git: the tracked
// `scripts/` tree — the mutation check's own scripts, and whatever the hook
// runs before the stdin guard — and the ratchet baseline, where there is
// one. Taken from the repo that owns the hook, so a scratch repo carries
// what the hook of the moment needs.
const HOOK_INPUTS = git(REPO, "ls-files", "--", "scripts", ".metrics")
  .split("\n")
  .filter(Boolean);

// An exit-0 stand-in for a script, by extension.
const STAND_IN = { ".sh": "#!/bin/sh\nexit 0\n", ".mjs": "process.exit(0);\n" };

/**
 * The real hook, cwd inside the scratch repo, `input` on its stdin and
 * `env` added to the child's environment.
 */
function runHook(dir, input = "", env = {}) {
  const r = spawnSync(HOOK, [], {
    cwd: dir,
    input,
    env: { ...CHILD_ENV, ...env },
    encoding: "utf8",
  });
  return { status: r.status, stdout: r.stdout, stderr: r.stderr };
}

/** One stdin line as git writes it for a ref created on the remote. */
function pushLine(sha, ref = "refs/heads/main") {
  return `${ref} ${sha} ${ref} ${ZERO_SHA}\n`;
}

/** One stdin line for a ref deleted on the remote (all-zero local sha). */
function deleteLine(localSha = ZERO_SHA) {
  return `refs/heads/gone ${localSha} refs/heads/gone ${UNRESOLVABLE_SHA}\n`;
}

/** The hook accepts `input`: exit 0, nothing to mutate. */
function assertNothingToMutate(dir, input) {
  const r = runHook(dir, input);
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, NO_JUKEBOX_CHANGE);
  return r;
}

/** The hook refuses `input`: exit 1, with the advice to check out first. */
function assertRefusedNotHead(dir, input, what = "") {
  const r = runHook(dir, input);
  const shown = [what, r.stderr].filter(Boolean).join("\n");
  assert.equal(r.status, 1, shown);
  assert.match(r.stderr, CHECKOUT_FIRST, shown);
  return r;
}

/**
 * A bare `origin` for the scratch repo, with this repo's hooks installed:
 * `push(refspec)` is then a real `git push`, stdin lines and all.
 */
function bareOrigin(dir) {
  const origin = join(dir, "..", "origin.git");
  git(dir, "init", "-q", "--bare", origin);
  git(dir, "remote", "add", "origin", origin);
  git(dir, "config", "core.hooksPath", dirname(HOOK));
  const push = (refspec) =>
    spawnSync("git", ["push", "origin", refspec], {
      cwd: dir,
      env: CHILD_ENV,
      encoding: "utf8",
    });
  return { origin, push };
}

function commit(dir, files, message) {
  for (const [path, content] of Object.entries(files)) {
    mkdirSync(dirname(join(dir, path)), { recursive: true });
    writeFileSync(join(dir, path), content);
  }
  git(dir, "add", "-A");
  git(dir, "commit", "-q", "-m", message);
}

/**
 * Fresh scratch repo on a `base` branch holding BASE_FILES and HOOK_INPUTS,
 * committed; that commit is also published as origin/jukebox-p0-tv. With
 * `standInScripts` every script of HOOK_INPUTS is an exit-0 stand-in.
 */
function makeRepo(t, { standInScripts = false } = {}) {
  const parent = mkdtempSync(join(tmpdir(), "pre-push-test-"));
  t.after(() => rmSync(parent, { recursive: true, force: true }));
  const dir = join(parent, "repo");
  mkdirSync(dir);
  git(dir, "init", "-q");
  git(dir, "checkout", "-q", "-b", "base");
  commit(dir, BASE_FILES, "base");
  const inputs = {};
  for (const path of HOOK_INPUTS) {
    inputs[path] =
      (standInScripts && STAND_IN[extname(path)]) ||
      readFileSync(join(REPO, path), "utf8");
  }
  commit(dir, inputs, "what the hook reads from this repo");
  git(dir, "update-ref", "refs/remotes/origin/jukebox-p0-tv", "HEAD");
  return dir;
}

/**
 * The usual shape of a push gone wrong: `main` is checked out and only
 * changes docs since the merge-base, so HEAD passes the check;
 * `bad-branch` (off main) adds a Jukebox class with no test, so it fails
 * the check on its own; `good-branch` (off main) only changes docs, so it
 * would pass on its own.
 */
function makeRepoWithBranches(t, options) {
  const dir = makeRepo(t, options);
  git(dir, "checkout", "-q", "-b", "main");
  commit(dir, { "README.md": "scratch repo\n\ndocs change on main\n" }, "docs");
  const head = git(dir, "rev-parse", "HEAD");
  git(dir, "checkout", "-q", "-b", "bad-branch", "main");
  commit(dir, UNCOVERED_CLASS, "jukebox: uncovered class");
  const bad = git(dir, "rev-parse", "HEAD");
  git(dir, "checkout", "-q", "-b", "good-branch", "main");
  commit(dir, { "docs/NOTES.md": "notes\n" }, "docs: notes");
  git(dir, "checkout", "-q", "main");
  return { dir, head, bad, good: git(dir, "rev-parse", "good-branch") };
}

test(
  "a stdin line for another branch is refused although HEAD passes the check",
  (t) => {
    const { dir, head, bad } = makeRepoWithBranches(t);

    // Premises: HEAD passes; checked out, bad-branch fails the check (the
    // hook gets as far as ./gradlew, where the stand-in fails it).
    assertNothingToMutate(dir, pushLine(head));
    git(dir, "checkout", "-q", "bad-branch");
    const onBad = runHook(dir, pushLine(bad, "refs/heads/bad-branch"));
    assert.notEqual(onBad.status, 0);
    assert.match(onBad.stderr, /stub gradlew/);
    git(dir, "checkout", "-q", "main");

    // Pushing bad-branch from a clean `main` must not skip the check.
    const r = assertRefusedNotHead(dir, pushLine(bad, "refs/heads/bad-branch"));
    assert.doesNotMatch(r.stdout, NO_JUKEBOX_CHANGE);
  },
);

test(
  "a stdin line for another branch is refused even when that commit would pass",
  (t) => {
    const { dir, good } = makeRepoWithBranches(t);

    // Premise: checked out, good-branch passes the check.
    git(dir, "checkout", "-q", "good-branch");
    assertNothingToMutate(dir, pushLine(good, "refs/heads/good-branch"));
    git(dir, "checkout", "-q", "main");

    // Still refused from `main`: the hook only ever checks HEAD.
    assertRefusedNotHead(dir, pushLine(good, "refs/heads/good-branch"));
  },
);

test(
  "a delete-only push line exits 0, even when HEAD would fail and the tree is dirty",
  (t) => {
    const { dir, bad } = makeRepoWithBranches(t);
    git(dir, "checkout", "-q", "bad-branch");

    // Premise: checked out and clean, this HEAD fails the mutation check (the
    // hook gets as far as ./gradlew, where the stand-in fails it).
    const onHead = runHook(dir, pushLine(bad, "refs/heads/bad-branch"));
    assert.equal(onHead.status, 1, onHead.stderr);
    assert.match(onHead.stderr, /stub gradlew/);

    // Dirt in a file nothing before the guard reads, so that the exit 0
    // below is the guard's and not an earlier step's.
    writeFileSync(join(dir, "README.md"), "edited, uncommitted\n");
    assertRefusedNotHead(dir, pushLine(bad, "refs/heads/bad-branch"));

    for (const zero of [ZERO_SHA, "0".repeat(64)]) {
      const r = runHook(dir, deleteLine(zero));
      assert.equal(r.status, 0, r.stderr);
      assert.match(r.stdout, /only deletes refs/);
    }
  },
);

test(
  "a delete line next to a pushed ref is skipped; the pushed ref is still checked",
  (t) => {
    const { dir, head, bad } = makeRepoWithBranches(t);
    const del = deleteLine();

    assertNothingToMutate(dir, del + pushLine(head));

    assertRefusedNotHead(
      dir,
      pushLine(head) + del + pushLine(bad, "refs/heads/bad-branch"),
    );
  },
);

test(
  "pushing HEAD, or an empty stdin, exits 0 on a clean no-Jukebox-change checkout",
  (t) => {
    const { dir, head } = makeRepoWithBranches(t);
    for (const input of [pushLine(head), ""]) {
      assertNothingToMutate(dir, input);
    }
  },
);

test(
  "a HEAD that fails the check still exits non-zero, with a stdin line or an empty stdin",
  (t) => {
    const { dir, bad } = makeRepoWithBranches(t);
    git(dir, "checkout", "-q", "bad-branch");
    for (const input of [pushLine(bad, "refs/heads/bad-branch"), ""]) {
      const r = runHook(dir, input);
      assert.equal(r.status, 1, r.stderr);
      // It is the mutation check that fails, not the stdin guard.
      assert.match(r.stderr, /stub gradlew/);
      assert.doesNotMatch(r.stderr, CHECKOUT_FIRST);
    }
  },
);

test("pushing HEAD with a dirty working tree is refused", (t) => {
  // Each case gets its own scratch repo, so the dirt of an earlier case
  // cannot stand in for the one under test (an edited README.md would
  // hide a hook that ignores untracked files).
  const dirt = [
    [
      "an edited file",
      (dir) => writeFileSync(join(dir, "README.md"), "edited\n"),
    ],
    [
      "an untracked file, and nothing else",
      (dir) => {
        writeFileSync(join(dir, "untracked.txt"), "x\n");
        // Premise: no tracked file is modified; the file is the only dirt.
        assert.equal(
          git(dir, "status", "--porcelain", "--untracked-files=no"),
          "",
        );
      },
    ],
    [
      "an untracked file that status.showUntrackedFiles=no hides from `git status`",
      (dir) => {
        git(dir, "config", "status.showUntrackedFiles", "no");
        writeFileSync(join(dir, "untracked.txt"), "x\n");
        // Premise: a plain `git status --porcelain` sees a clean tree here.
        assert.equal(git(dir, "status", "--porcelain"), "");
      },
    ],
  ];
  for (const [what, makeDirty] of dirt) {
    const { dir, head } = makeRepoWithBranches(t);
    makeDirty(dir);
    assertRefusedNotHead(dir, pushLine(head), what);
  }
});

test(
  "on an unborn HEAD a pushed ref is refused without `git rev-parse` noise",
  (t) => {
    // The steps the hook runs before the guard refuse an unborn HEAD first,
    // each in its own words (one finds no merge-base with HEAD, another the
    // files an orphan checkout leaves staged). Stand-ins for them make the
    // refusal below the stdin guard's, on every tree.
    const { dir, bad } = makeRepoWithBranches(t, { standInScripts: true });
    git(dir, "checkout", "-q", "--orphan", "unborn");
    // Premise: the branch `unborn` has no commit.
    assert.throws(() => git(dir, "rev-parse", "--verify", "unborn"));

    const r = assertRefusedNotHead(dir, pushLine(bad, "refs/heads/bad-branch"));
    assert.match(r.stderr, /unborn HEAD/);
    assert.doesNotMatch(r.stderr, /fatal:/);
  },
);

test("a last stdin line without a trailing newline is still checked", (t) => {
  const { dir, bad } = makeRepoWithBranches(t);
  assertRefusedNotHead(dir, pushLine(bad, "refs/heads/bad-branch").trimEnd());
});

test("a stdin line whose commit cannot be resolved is refused", (t) => {
  const { dir } = makeRepoWithBranches(t);
  assertRefusedNotHead(dir, pushLine(UNRESOLVABLE_SHA));
});

test(
  "a stdin line whose local sha is a tree or a blob is refused without git noise",
  (t) => {
    const { dir } = makeRepoWithBranches(t);
    for (const object of ["HEAD^{tree}", "HEAD:README.md"]) {
      const r = assertRefusedNotHead(dir, pushLine(git(dir, "rev-parse", object)));
      assert.doesNotMatch(r.stderr, /error:|fatal:/);
    }
  },
);

test(
  "a malformed stdin line is refused instead of falling through to HEAD",
  (t) => {
    // HEAD passes the check here: a skipped line would let the push through.
    const { dir, head } = makeRepoWithBranches(t);
    const malformed = [
      ["no local sha", `refs/heads/main\n`],
      ["no remote side", `refs/heads/main ${head}\n`],
      [
        "a local sha that is not hex",
        `refs/heads/main ${"z".repeat(40)} refs/heads/main ${ZERO_SHA}\n`,
      ],
      [
        "a local sha that is not a full object name",
        `refs/heads/main ${head.slice(1)} refs/heads/main ${ZERO_SHA}\n`,
      ],
      ["a fifth field", `${pushLine(head).trimEnd()} extra\n`],
      ["one word, and no trailing newline", "garbage"],
    ];
    for (const [what, line] of malformed) {
      const r = runHook(dir, line);
      assert.equal(r.status, 1, what);
      assert.match(r.stderr, /cannot read the line git passed on stdin/, what);
      assert.doesNotMatch(r.stdout, NO_JUKEBOX_CHANGE, what);
    }
  },
);

test("blank lines are skipped and a CRLF line reads as a push line", (t) => {
  // Around a push line, or alone: HEAD is then checked, as with an empty stdin.
  const { dir, head } = makeRepoWithBranches(t);
  const headLine = pushLine(head).trimEnd();
  for (const input of [`\n \n${headLine}\n`, "\n\n", `${headLine}\r\n`]) {
    assertNothingToMutate(dir, input);
  }
});

test(
  "a real `git push origin <other-branch>` is rejected by the installed hook",
  (t) => {
    const { dir, head } = makeRepoWithBranches(t);
    const { origin, push } = bareOrigin(dir);

    const rejected = push("bad-branch");
    assert.equal(rejected.status, 1, rejected.stderr);
    assert.match(rejected.stdout + rejected.stderr, CHECKOUT_FIRST);

    // Control: pushing HEAD itself goes through, and it is the only ref
    // that reached the remote.
    const accepted = push("main");
    assert.equal(accepted.status, 0, accepted.stderr);
    assert.equal(git(origin, "rev-parse", "refs/heads/main"), head);
    assert.equal(
      git(origin, "for-each-ref", "--format=%(refname)", "refs/heads"),
      "refs/heads/main",
    );
  },
);

test(
  "a real push of an annotated tag is peeled: at HEAD it passes, at another commit it is refused",
  (t) => {
    // Git names the tag object on stdin, not the commit it points at.
    const { dir, bad } = makeRepoWithBranches(t);
    git(dir, "tag", "-a", "-m", "at main", "v-main", "main");
    git(dir, "tag", "-a", "-m", "at bad-branch", "v-bad", bad);
    const { origin, push } = bareOrigin(dir);

    const rejected = push("v-bad");
    assert.equal(rejected.status, 1, rejected.stderr);
    assert.match(rejected.stdout + rejected.stderr, CHECKOUT_FIRST);

    // Control: the tag at HEAD goes through, tag object and all.
    const accepted = push("v-main");
    assert.equal(accepted.status, 0, accepted.stderr);
    assert.equal(
      git(origin, "rev-parse", "refs/tags/v-main"),
      git(dir, "rev-parse", "v-main"),
    );
  },
);

test(
  "SKIP_MUTATION=1 with a stdin line for another branch exits 0 before the guard",
  (t) => {
    // Pinned as it is: the escape hatch exits before the hook reads stdin, so
    // it skips this guard too (said in .github/merge-gate.md).
    const { dir, bad } = makeRepoWithBranches(t);
    const r = runHook(dir, pushLine(bad, "refs/heads/bad-branch"), {
      SKIP_MUTATION: "1",
    });
    assert.equal(r.status, 0, r.stderr);
    assert.match(r.stdout, /SKIP_MUTATION set/);
    assert.doesNotMatch(r.stderr, CHECKOUT_FIRST);
  },
);
