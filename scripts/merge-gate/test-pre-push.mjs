// Tests for the merge-gate pre-push hook's stdin guard (jukebox-tv#67): a
// push of anything but HEAD must not skip the mutation check.
// Run: node --test scripts/merge-gate/test-pre-push.mjs
//
// Each test builds a fresh scratch git repo (mkdtemp) with its own
// origin/jukebox-p0-tv ref and a committed copy of the merge-gate scripts
// the hook needs, then runs the REAL hook — this repo's .githooks/pre-push,
// resolved from import.meta.url — with cwd inside the scratch repo and the
// "<local ref> <local sha> <remote ref> <remote sha>" lines git would pass
// on stdin. No Gradle, no Android SDK, no shared state between tests.

import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import {
  copyFileSync,
  mkdirSync,
  mkdtempSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { delimiter, dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const MERGE_GATE = dirname(fileURLToPath(import.meta.url));
const HOOK = fileURLToPath(
  new URL("../../.githooks/pre-push", import.meta.url),
);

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
const HOOK_SCRIPTS = ["pitest-targets.mjs", "lib.mjs"];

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

/** The real hook, cwd inside the scratch repo, `input` on its stdin. */
function runHook(dir, input = "") {
  const r = spawnSync(HOOK, [], {
    cwd: dir,
    input,
    env: CHILD_ENV,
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

function commit(dir, files, message) {
  for (const [path, content] of Object.entries(files)) {
    mkdirSync(dirname(join(dir, path)), { recursive: true });
    writeFileSync(join(dir, path), content);
  }
  git(dir, "add", "-A");
  git(dir, "commit", "-q", "-m", message);
}

/**
 * Fresh scratch repo on a `base` branch holding BASE_FILES and the
 * merge-gate scripts the hook needs. With `withBase` (the default) that
 * commit is also published as origin/jukebox-p0-tv.
 */
function makeRepo(t, { withBase = true } = {}) {
  const parent = mkdtempSync(join(tmpdir(), "pre-push-test-"));
  t.after(() => rmSync(parent, { recursive: true, force: true }));
  const dir = join(parent, "repo");
  mkdirSync(dir);
  git(dir, "init", "-q");
  git(dir, "checkout", "-q", "-b", "base");
  commit(dir, BASE_FILES, "base");
  mkdirSync(join(dir, "scripts/merge-gate"), { recursive: true });
  for (const name of HOOK_SCRIPTS) {
    copyFileSync(join(MERGE_GATE, name), join(dir, "scripts/merge-gate", name));
  }
  git(dir, "add", "-A");
  git(dir, "commit", "-q", "-m", "merge-gate scripts the hook runs");
  if (withBase) {
    git(dir, "update-ref", "refs/remotes/origin/jukebox-p0-tv", "HEAD");
  }
  return dir;
}

/**
 * The usual shape of a push gone wrong: `main` is checked out and only
 * changes docs since the merge-base, so HEAD passes the check;
 * `bad-branch` (off main) adds a Jukebox class with no test, so it fails
 * the check on its own; `good-branch` (off main) only changes docs, so it
 * would pass on its own.
 */
function makeRepoWithBranches(t) {
  const dir = makeRepo(t);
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
    const onHead = runHook(dir, pushLine(head));
    assert.equal(onHead.status, 0, onHead.stderr);
    assert.match(onHead.stdout, NO_JUKEBOX_CHANGE);
    git(dir, "checkout", "-q", "bad-branch");
    const onBad = runHook(dir, pushLine(bad, "refs/heads/bad-branch"));
    assert.notEqual(onBad.status, 0);
    assert.match(onBad.stderr, /stub gradlew/);
    git(dir, "checkout", "-q", "main");

    // Pushing bad-branch from a clean `main` must not skip the check.
    const r = runHook(dir, pushLine(bad, "refs/heads/bad-branch"));
    assert.equal(r.status, 1, r.stderr);
    assert.match(r.stderr, CHECKOUT_FIRST);
    assert.doesNotMatch(r.stdout, NO_JUKEBOX_CHANGE);
  },
);

test(
  "a stdin line for another branch is refused even when that commit would pass",
  (t) => {
    const { dir, good } = makeRepoWithBranches(t);

    // Premise: checked out, good-branch passes the check.
    git(dir, "checkout", "-q", "good-branch");
    const onGood = runHook(dir, pushLine(good, "refs/heads/good-branch"));
    assert.equal(onGood.status, 0, onGood.stderr);
    git(dir, "checkout", "-q", "main");

    // Still refused from `main`: the hook only ever checks HEAD.
    const r = runHook(dir, pushLine(good, "refs/heads/good-branch"));
    assert.equal(r.status, 1, r.stderr);
    assert.match(r.stderr, CHECKOUT_FIRST);
  },
);

test(
  "a delete-only push line exits 0, even when HEAD would fail and the tree is dirty",
  (t) => {
    const dir = makeRepo(t, { withBase: false });
    const head = git(dir, "rev-parse", "HEAD");
    writeFileSync(join(dir, "README.md"), "edited, uncommitted\n");

    // Premise: without origin/jukebox-p0-tv this HEAD fails closed.
    const onHead = runHook(dir, pushLine(head));
    assert.equal(onHead.status, 1);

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

    const ok = runHook(dir, del + pushLine(head));
    assert.equal(ok.status, 0, ok.stderr);
    assert.match(ok.stdout, NO_JUKEBOX_CHANGE);

    const no = runHook(
      dir,
      pushLine(head) + del + pushLine(bad, "refs/heads/bad-branch"),
    );
    assert.equal(no.status, 1, no.stderr);
    assert.match(no.stderr, CHECKOUT_FIRST);
  },
);

test(
  "pushing HEAD, or an empty stdin, exits 0 on a clean no-Jukebox-change checkout",
  (t) => {
    const { dir, head } = makeRepoWithBranches(t);
    for (const input of [pushLine(head), ""]) {
      const r = runHook(dir, input);
      assert.equal(r.status, 0, r.stderr);
      assert.match(r.stdout, NO_JUKEBOX_CHANGE);
    }
  },
);

test(
  "a HEAD that fails the check still exits non-zero, with a stdin line or an empty stdin",
  (t) => {
    const dir = makeRepo(t, { withBase: false });
    const head = git(dir, "rev-parse", "HEAD");
    for (const input of [pushLine(head), ""]) {
      const r = runHook(dir, input);
      assert.equal(r.status, 1, r.stderr);
      assert.match(r.stderr, /no merge-base/);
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
    const r = runHook(dir, pushLine(head));
    assert.equal(r.status, 1, what);
    assert.match(r.stderr, CHECKOUT_FIRST);
  }
});

test(
  "on an unborn HEAD a pushed ref is refused without `git rev-parse` noise",
  (t) => {
    const { dir, bad } = makeRepoWithBranches(t);
    git(dir, "checkout", "-q", "--orphan", "unborn");
    // Premise: the branch `unborn` has no commit.
    assert.throws(() => git(dir, "rev-parse", "--verify", "unborn"));

    const r = runHook(dir, pushLine(bad, "refs/heads/bad-branch"));
    assert.equal(r.status, 1, r.stderr);
    assert.match(r.stderr, CHECKOUT_FIRST);
    assert.match(r.stderr, /unborn HEAD/);
    assert.doesNotMatch(r.stderr, /fatal:/);
  },
);

test("a last stdin line without a trailing newline is still checked", (t) => {
  const { dir, bad } = makeRepoWithBranches(t);
  const r = runHook(dir, pushLine(bad, "refs/heads/bad-branch").trimEnd());
  assert.equal(r.status, 1, r.stderr);
  assert.match(r.stderr, CHECKOUT_FIRST);
});

test("a stdin line whose commit cannot be resolved is refused", (t) => {
  const { dir } = makeRepoWithBranches(t);
  const r = runHook(dir, pushLine(UNRESOLVABLE_SHA));
  assert.equal(r.status, 1, r.stderr);
  assert.match(r.stderr, CHECKOUT_FIRST);
});

test(
  "a real `git push origin <other-branch>` is rejected by the installed hook",
  (t) => {
    const { dir, head } = makeRepoWithBranches(t);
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
