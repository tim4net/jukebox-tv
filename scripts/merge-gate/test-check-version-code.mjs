import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import {
  copyFileSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmdirSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { dirname, join } from "node:path";
import { performance } from "node:perf_hooks";
import { fileURLToPath } from "node:url";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const SCRIPT = join(ROOT, "scripts", "check-version-code.sh");
const HOOK = join(ROOT, ".githooks", "pre-push");
const SCRATCH = join(ROOT, "tmp");
const BASE = "origin/jukebox-p0-tv";
const PROPS = "gradle.properties";
const KEY = "JUKEBOX_VERSION_CODE";
const APP_FILE = "smarttubetv/src/stjukebox/java/net/tfour/jukebox/Example.java";
const TEST_FILE = "common/src/testStjukebox/java/net/tfour/jukebox/ExampleTest.java";
const DOC_FILE = "docs/NOTES.md";
const APP_CHANGE = { [APP_FILE]: "class Example { int changed; }\n" };
const NEEDS_2508 = "Rebase and set JUKEBOX_VERSION_CODE=2508 in gradle.properties.\n";

process.on("exit", () => {
  try {
    rmdirSync(SCRATCH);
  } catch {}
});

function gitEnv() {
  return Object.fromEntries(
    Object.entries(process.env).filter(([name]) => !name.startsWith("GIT_")),
  );
}

function git(cwd, ...args) {
  const r = spawnSync("git", args, { cwd, encoding: "utf8", env: gitEnv() });
  assert.equal(r.status, 0, `git ${args.join(" ")} failed:\n${r.stderr}`);
  return r.stdout.trim();
}

function commit(dir, message, files) {
  for (const [path, content] of Object.entries(files)) {
    if (content === null) {
      rmSync(join(dir, path));
    } else {
      mkdirSync(dirname(join(dir, path)), { recursive: true });
      writeFileSync(join(dir, path), content);
    }
  }
  git(dir, "add", "-A");
  git(dir, "commit", "-q", "-m", message);
}

function repo(t, { forkCode = "2506", base = [], head = [] }) {
  mkdirSync(SCRATCH, { recursive: true });
  const dir = mkdtempSync(join(SCRATCH, "check-version-code-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  git(dir, "init", "-q");
  git(dir, "config", "user.name", "check-version-code test");
  git(dir, "config", "user.email", "check-version-code@example.invalid");
  git(dir, "config", "commit.gpgsign", "false");
  const props =
    forkCode === null ? "android.useAndroidX=true\n" : withCode(forkCode);
  commit(dir, "fork point", {
    [PROPS]: props,
    [APP_FILE]: "class Example {}\n",
    [TEST_FILE]: "class ExampleTest {}\n",
    [DOC_FILE]: "# Notes\n",
  });
  const forkSha = git(dir, "rev-parse", "HEAD");
  base.forEach((files, i) => commit(dir, `base ${i}`, files));
  git(dir, "update-ref", `refs/remotes/${BASE}`, "HEAD");
  git(dir, "reset", "-q", "--hard", forkSha);
  head.forEach((files, i) => commit(dir, `head ${i}`, files));
  return dir;
}

function run(dir, args = [], env = {}) {
  const r = spawnSync(SCRIPT, args, {
    cwd: dir,
    encoding: "utf8",
    env: { ...gitEnv(), ...env },
  });
  if (r.error) throw r.error;
  return { status: r.status, stdout: r.stdout, stderr: r.stderr };
}

function withCode(code) {
  return `${KEY}=${code}\n`;
}

function push(t, headCode) {
  const dir = repo(t, {
    forkCode: "2507",
    head: [{ [PROPS]: withCode(headCode), ...APP_CHANGE }],
  });
  mkdirSync(join(dir, "scripts"));
  copyFileSync(SCRIPT, join(dir, "scripts", "check-version-code.sh"));
  const r = spawnSync("sh", [HOOK], {
    cwd: dir,
    encoding: "utf8",
    env: { ...gitEnv(), SKIP_MUTATION: "1" },
    input: "",
  });
  if (r.error) throw r.error;
  return { status: r.status, stdout: r.stdout, stderr: r.stderr };
}

test("the pre-push hook refuses a push whose number is not above the base tip", (t) => {
  const r = push(t, "2506");
  assert.equal(r.status, 1);
  assert.equal(
    r.stderr,
    "versionCode 2506 is not above jukebox-p0-tv's 2507. " + NEEDS_2508,
  );
});

test("the pre-push hook runs the check before its SKIP_MUTATION exit", (t) => {
  const r = push(t, "2508");
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /versionCode 2508 is above jukebox-p0-tv's 2507\./);
  assert.match(r.stdout, /SKIP_MUTATION set/);
});

test("a PR below the base tip that changes app code fails and names the fix", (t) => {
  const dir = repo(t, {
    forkCode: "2507",
    head: [{ [PROPS]: withCode("2506"), ...APP_CHANGE }],
  });
  const r = run(dir);
  assert.equal(r.status, 1);
  assert.equal(
    r.stderr,
    "versionCode 2506 is not above jukebox-p0-tv's 2507. " + NEEDS_2508,
  );
});

test("a PR that keeps the base's number while changing app code fails", (t) => {
  const dir = repo(t, { forkCode: "2507", head: [APP_CHANGE] });
  const r = run(dir);
  assert.equal(r.status, 1);
  assert.equal(
    r.stderr,
    "versionCode 2507 is not above jukebox-p0-tv's 2507. " + NEEDS_2508,
  );
});

test("a PR with a number above the base tip passes", (t) => {
  const dir = repo(t, {
    forkCode: "2507",
    head: [{ [PROPS]: withCode("2508"), ...APP_CHANGE }],
  });
  const r = run(dir);
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /versionCode 2508 is above jukebox-p0-tv's 2507\./);
});

test("the number is compared with the base branch's tip, not the merge base", (t) => {
  const dir = repo(t, {
    forkCode: "2506",
    base: [{ [PROPS]: withCode("2507"), ...APP_CHANGE }],
    head: [{ [PROPS]: withCode("2507"), [APP_FILE]: "class Example { int pr; }\n" }],
  });
  const r = run(dir);
  assert.equal(r.status, 1);
  assert.equal(
    r.stderr,
    "versionCode 2507 is not above jukebox-p0-tv's 2507. " + NEEDS_2508,
  );
});

test("a docs-only PR that is behind the base tip passes without a bump", (t) => {
  const dir = repo(t, {
    forkCode: "2506",
    base: [{ [PROPS]: withCode("2507"), ...APP_CHANGE }],
    head: [{ [DOC_FILE]: "# Notes\n\nupdated\n" }],
  });
  const r = run(dir);
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /no app code changed/);
});

test("docs, tests, scripts and CI files are not app code", (t) => {
  const dir = repo(t, {
    forkCode: "2507",
    head: [
      {
        [DOC_FILE]: "# Notes\n\nmore\n",
        [TEST_FILE]: "class ExampleTest { int changed; }\n",
        "scripts/merge-gate/lib.mjs": "export {};\n",
        ".github/workflows/merge-gate.yml": "name: gate\n",
        ".githooks/pre-push": "#!/bin/sh\n",
        "fastlane/metadata/android/en-US/full_description.txt": "x\n",
        "images/logo.png": "png\n",
        "README.md": "# readme\n",
      },
    ],
  });
  const r = run(dir);
  assert.equal(r.status, 0, r.stderr);
});

test("a source file moved out of the app tree still counts as app code", (t) => {
  const dir = repo(t, {
    forkCode: "2507",
    head: [{ [APP_FILE]: null, "docs/Example.java.txt": "class Example {}\n" }],
  });
  assert.equal(run(dir).status, 1);
});

test("a branch forked before JUKEBOX_VERSION_CODE is not comparable and is let through", (t) => {
  const dir = repo(t, {
    forkCode: null,
    base: [{ [PROPS]: withCode("2507"), ...APP_CHANGE }],
    head: [APP_CHANGE],
  });
  const r = run(dir);
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /HEAD has no JUKEBOX_VERSION_CODE/);
});

test("deleting JUKEBOX_VERSION_CODE after the single source fails closed", (t) => {
  for (const props of ["android.useAndroidX=true\n", null]) {
    const r = run(
      repo(t, { forkCode: "2507", head: [{ [PROPS]: props, ...APP_CHANGE }] }),
    );
    assert.equal(r.status, 1, String(props));
    assert.equal(
      r.stderr,
      "JUKEBOX_VERSION_CODE is missing from gradle.properties on HEAD (it was present at the merge base with jukebox-p0-tv). Restore JUKEBOX_VERSION_CODE=2508 in gradle.properties.\n",
    );
  }
});

test("non-canonical JUKEBOX_VERSION_CODE lines fail closed on HEAD", (t) => {
  const variants = [
    `${KEY} = 2506\n`,
    `${KEY} =2508\n`,
    `${KEY}:2506\n`,
    `${KEY} : 2506\n`,
    `  ${KEY}=2506\n`,
    `  ${KEY}=2508\n`,
    `${KEY} 2506\n`,
    `${KEY}\n`,
  ];
  for (const props of variants) {
    const r = run(
      repo(t, { forkCode: "2507", head: [{ [PROPS]: props, ...APP_CHANGE }] }),
    );
    assert.equal(r.status, 1, JSON.stringify(props));
    assert.match(r.stderr, /on HEAD is not a plain integer/, JSON.stringify(props));
  }
});

test("non-canonical JUKEBOX_VERSION_CODE lines fail closed on the base tip", (t) => {
  for (const props of [`${KEY} = 2507\n`, `${KEY}:2507\n`, `  ${KEY}=2507\n`]) {
    const r = run(
      repo(t, {
        forkCode: "2506",
        base: [{ [PROPS]: props, ...APP_CHANGE }],
        head: [{ [PROPS]: withCode("2508"), ...APP_CHANGE }],
      }),
    );
    assert.equal(r.status, 1, JSON.stringify(props));
    assert.match(
      r.stderr,
      /on jukebox-p0-tv is not a plain integer/,
      JSON.stringify(props),
    );
  }
});

test("a stale PR that merges the base inherits its number and then fails", (t) => {
  const other = "common/src/stjukebox/java/net/tfour/jukebox/Other.java";
  const dir = repo(t, {
    forkCode: null,
    base: [{ [PROPS]: withCode("2507"), ...APP_CHANGE }],
    head: [{ [other]: "class Other {}\n" }],
  });
  assert.equal(run(dir).status, 0);
  git(dir, "merge", "-q", "--no-edit", BASE);
  const r = run(dir);
  assert.equal(r.status, 1);
  assert.equal(
    r.stderr,
    "versionCode 2507 is not above jukebox-p0-tv's 2507. " + NEEDS_2508,
  );
});

test("a base tip without JUKEBOX_VERSION_CODE has nothing to compare against", (t) => {
  const dir = repo(t, {
    forkCode: null,
    head: [{ [PROPS]: withCode("2507"), ...APP_CHANGE }],
  });
  const r = run(dir);
  assert.equal(r.status, 0, r.stderr);
  assert.match(r.stdout, /jukebox-p0-tv has no JUKEBOX_VERSION_CODE/);
});

test("the base ref comes from the argument, then $BASE_REF, then the default", (t) => {
  const dir = repo(t, {
    forkCode: "2507",
    head: [{ [PROPS]: withCode("2506"), ...APP_CHANGE }],
  });
  git(dir, "update-ref", "refs/remotes/origin/release", "HEAD~1");
  const fromArg = run(dir, ["origin/release"]);
  const fromEnv = run(dir, [], { BASE_REF: "origin/release" });
  const byDefault = run(dir);
  for (const r of [fromArg, fromEnv]) {
    assert.equal(r.status, 1);
    assert.equal(
      r.stderr,
      "versionCode 2506 is not above release's 2507. " + NEEDS_2508,
    );
  }
  assert.match(byDefault.stderr, /jukebox-p0-tv's 2507/);
});

test("an unknown base ref fails closed and says how to fetch it", (t) => {
  const dir = repo(t, { forkCode: "2507", head: [APP_CHANGE] });
  const r = run(dir, ["origin/nope"]);
  assert.equal(r.status, 1);
  assert.match(r.stderr, /cannot resolve base ref 'origin\/nope'/);
  assert.match(r.stderr, /git fetch origin nope/);
});

test("a base that shares no history with the branch is not comparable and fails closed", (t) => {
  const dir = repo(t, {
    forkCode: "2507",
    head: [{ [PROPS]: withCode("2508"), ...APP_CHANGE }],
  });
  const orphan = git(dir, "commit-tree", "-m", "orphan", "HEAD^{tree}");
  git(dir, "update-ref", "refs/remotes/origin/orphan", orphan);
  const r = run(dir, ["origin/orphan"]);
  assert.equal(r.status, 1);
  assert.equal(
    r.stderr,
    "no merge base between HEAD and orphan — not comparable. A branch meant for another base: scripts/check-version-code.sh <base-ref>.\n",
  );
});

test("more than one argument is a usage error", (t) => {
  const dir = repo(t, { forkCode: "2507" });
  const r = run(dir, ["origin/one", "origin/two"]);
  assert.equal(r.status, 2);
  assert.equal(
    r.stderr,
    "usage: scripts/check-version-code.sh [base-ref]\n  base-ref  tip of the branch this branch must outrun: argument, then the BASE_REF variable, default origin/jukebox-p0-tv\n",
  );
});

test("a JUKEBOX_VERSION_CODE that is not a plain integer fails closed", (t) => {
  const bad = [
    `${KEY}=\n`,
    `${KEY}=2507abc\n`,
    `${KEY}=0x9cb\n`,
    `${KEY}=02507\n`,
    `${KEY}=2507\n${KEY}=2508\n`,
  ];
  for (const props of bad) {
    const dir = repo(t, {
      forkCode: "2507",
      head: [{ [PROPS]: props, ...APP_CHANGE }],
    });
    const r = run(dir);
    assert.equal(r.status, 1, JSON.stringify(props));
    assert.match(r.stderr, /not a plain integer/);
  }
});

test("a base tip whose JUKEBOX_VERSION_CODE is not a plain integer fails closed", (t) => {
  const dir = repo(t, {
    forkCode: "2506",
    base: [{ [PROPS]: withCode("2508 # next"), ...APP_CHANGE }],
    head: [{ [PROPS]: withCode("2507"), ...APP_CHANGE }],
  });
  const r = run(dir);
  assert.equal(r.status, 1);
  assert.equal(
    r.stderr,
    "JUKEBOX_VERSION_CODE on jukebox-p0-tv is not a plain integer: 'JUKEBOX_VERSION_CODE=2508 # next' (expected JUKEBOX_VERSION_CODE=<integer> once in gradle.properties).\n",
  );
});

test("JUKEBOX_VERSION_CODE=0 fails closed on both HEAD and base tip", (t) => {
  const onHead = run(
    repo(t, { forkCode: "2507", head: [{ [PROPS]: withCode("0"), ...APP_CHANGE }] }),
  );
  assert.equal(onHead.status, 1);
  assert.match(onHead.stderr, /on HEAD is not a plain integer/);

  const onBase = run(
    repo(t, {
      forkCode: "0",
      head: [{ [PROPS]: withCode("1"), ...APP_CHANGE }],
    }),
  );
  assert.equal(onBase.status, 1);
  assert.match(onBase.stderr, /on jukebox-p0-tv is not a plain integer/);
});

test("build files, resources, manifests and submodule pointers are app code", (t) => {
  const files = [
    "smarttubetv/build.gradle",
    "common/build.gradle",
    "build.gradle",
    PROPS,
    "smarttubetv/src/stjukebox/AndroidManifest.xml",
    "common/src/stjukebox/res/values/x.xml",
    "smarttubetv/src/main/java/A.java",
    "exoplayer-amzn-2.10.6/library/core/src/main/java/A.java",
    "SharedModules",
  ];
  for (const file of files) {
    const content = file === PROPS ? withCode("2506") : "changed\n";
    const dir = repo(t, { forkCode: "2507", head: [{ [file]: content }] });
    const r = run(dir);
    assert.equal(r.status, 1, `${file} must count as app code`);
  }
});

test("the check needs only git and finishes well under 10 s", (t) => {
  const dir = repo(t, {
    forkCode: "2507",
    head: [{ [PROPS]: withCode("2506"), ...APP_CHANGE }],
  });
  const started = performance.now();
  const r = run(dir);
  const elapsed = performance.now() - started;
  assert.equal(r.status, 1);
  assert.ok(elapsed < 10_000, `the check took ${elapsed.toFixed(0)} ms`);
});

test("gradle.properties is the repo's only versionCode source", () => {
  const read = (path) => readFileSync(join(ROOT, path), "utf8");
  const props = read(PROPS);
  const build = read("smarttubetv/build.gradle");
  const flavorTest = read(
    "smarttubetv/src/testStjukebox/java/net/tfour/jukebox/JukeboxFlavorTest.java",
  );
  const [line, ...more] = props
    .split("\n")
    .filter((l) => l.startsWith(`${KEY}=`));
  assert.equal(more.length, 0, "JUKEBOX_VERSION_CODE must be defined once");
  assert.match(line, new RegExp(`^${KEY}=[1-9][0-9]*$`));
  const statements = build.match(/^\s*versionCode\s+\S+/gm) ?? [];
  assert.equal(statements.length, 2);
  for (const statement of statements) {
    assert.doesNotMatch(statement, /\d|"/, statement);
  }
  assert.match(build, new RegExp(`properties\\.${KEY}\\)`));
  assert.doesNotMatch(flavorTest, /assertEquals\(\s*\d+/);
  assert.match(flavorTest, /assertEquals\(BuildConfig\.VERSION_CODE,/);
});
