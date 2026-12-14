import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { delimiter, dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import {
  compare,
  isJukeboxPath,
  isRatchetInput,
  jscpdMetrics,
  jukeboxSources,
  lintBaselines,
  lintBaselineCount,
  suppressionMetrics,
} from "./lib.mjs";

const BASE = { clones: 10, lines: 20, flag: 0, version: "1.2.3" };
const CASES = [
  ["a number above the baseline", { clones: 11 }, ["clones"], []],
  ["a number equal to the baseline", { clones: 10 }, [], []],
  ["a number below the baseline", { clones: 9 }, [], ["clones"]],
  ["zero against zero", { flag: 0 }, [], []],
  ["zero where the baseline has no entry", { added: 0 }, [], []],
  ["a number above a missing baseline entry", { added: 1 }, ["added"], []],
  ["a changed text value", { version: "1.2.4" }, ["version"], []],
  ["an unchanged text value", { version: "1.2.3" }, [], []],
  ["every offending key at once", { clones: 11, added: 2 }, ["clones", "added"], []],
  ["one key up and another down", { clones: 11, lines: 19 }, ["clones"], ["lines"]],
];

for (const [label, current, worse, better] of CASES) {
  test(`compare treats ${label}`, () => {
    const result = compare(current, BASE);
    assert.deepEqual(result.worse.map((entry) => entry.key), worse);
    assert.deepEqual(result.better, better);
  });
}

test("compare names the baseline and the current value of each offending key", () => {
  assert.deepEqual(compare({ clones: 11, version: "9" }, BASE).worse, [
    { key: "clones", baseline: 10, current: 11 },
    { key: "version", baseline: "1.2.3", current: "9" },
  ]);
});

test("jscpdMetrics flattens the totals next to the options that produced them", () => {
  assert.deepEqual(
    jscpdMetrics({ clones: 448, duplicatedLines: 4914, duplicatedTokens: 33304 }, "5.4.3"),
    {
      "jscpd.version": "5.4.3",
      "jscpd.minLines": 5,
      "jscpd.minTokens": 40,
      "jscpd.clones": 448,
      "jscpd.duplicatedLines": 4914,
      "jscpd.duplicatedTokens": 33304,
    },
  );
});

const JAVA = [
  "public class A {",
  "    @SuppressLint(\"SetJavaScriptEnabled\")",
  "    @SuppressWarnings(\"unchecked\")",
  "    void a() {}",
  "    @java.lang.SuppressWarnings(\"deprecation\")",
  "    void b() {}",
  "    // @SuppressWarnings(\"unchecked\") left here as a note",
  "    String note = \"uses @SuppressLint nowhere\"; /* @SuppressLint(\"x\") */",
  "}",
  "",
].join("\n");

const XML = [
  "<!-- <TextView tools:ignore=\"Z\" /> -->",
  "<LinearLayout tools:ignore=\"Foo,Bar\">",
  "    <TextView tools:ignore = \"Baz\" />",
  "</LinearLayout>",
  "",
].join("\n");

test("suppressionMetrics counts each lint-disable kind in Java/Kotlin and XML sources only", () => {
  assert.deepEqual(
    suppressionMetrics([
      { path: "common/src/stjukebox/java/net/tfour/jukebox/A.java", content: JAVA },
      { path: "smarttubetv/src/stjukebox/res/layout/a.xml", content: XML },
      {
        path: "scripts/ratchet/lib.mjs",
        content: 'const t = "tools:ignore = 1"; console.log("@SuppressLint @SuppressWarnings");\n',
      },
    ]),
    {
      "suppressions.SuppressLint": 1,
      "suppressions.SuppressWarnings": 2,
      "suppressions.tools:ignore": 2,
    },
  );
});

test("suppressionMetrics reports every kind as zero when nothing is suppressed", () => {
  assert.deepEqual(
    suppressionMetrics([
      { path: "common/src/stjukebox/java/net/tfour/jukebox/A.java", content: "class Plain {}\n" },
      { path: "common/src/stjukebox/java/net/tfour/jukebox/B.java", content: "@SuppressWarningsX(\"a\")\n" },
      { path: "common/src/stjukebox/res/layout/b.xml", content: "<TextView />\n" },
    ]),
    {
      "suppressions.SuppressLint": 0,
      "suppressions.SuppressWarnings": 0,
      "suppressions.tools:ignore": 0,
    },
  );
});

const ISSUE = (file, id) =>
  `    <issue id="${id}" severity="Warning" message="m">\n        <location file="${file}"/>\n    </issue>\n`;
const UPSTREAM_PACKAGE = "$MODULE_DIR$/src/main/java/com/liskovsoft/smartyoutubetv2/common";

test("lintBaselineCount counts only the issues located in Jukebox sources", () => {
  const xml =
    "<issues format=\"6\">\n" +
    ISSUE("$MODULE_DIR$/src/stjukebox/AndroidManifest.xml", "LockedOrientationActivity") +
    ISSUE("$MODULE_DIR$/src/main/res/values/strings.xml", "UnusedResources") +
    ISSUE("../common/src/stjukebox/res/values/strings.xml", "UnusedResources") +
    ISSUE(`${UPSTREAM_PACKAGE}/app/models/data/Video.java`, "OldTargetApi") +
    "</issues>\n";
  assert.equal(lintBaselineCount([xml]), 2);
  assert.equal(lintBaselineCount([]), 0);
});

test("the Jukebox package, the stjukebox source set and the Jukebox scripts are in scope", () => {
  for (const inScope of [
    "common/src/stjukebox/java/net/tfour/jukebox/JukeboxApp.java",
    "common/src/stjukebox/AndroidManifest.xml",
    "smarttubetv/src/stjukebox/res/layout/activity_join.xml",
    "common/src/testStjukebox/java/net/tfour/jukebox/room/JukeboxRoomTest.java",
    "scripts/merge-gate/lib.mjs",
    "scripts/upstream-merge.sh",
    ".github/scripts/emulator-smoke.sh",
    "gradle/pitest-jukebox.gradle",
    ".githooks/pre-push",
  ]) {
    assert.equal(isJukeboxPath(inScope), true, inScope);
  }
});

test("upstream SmartTube trees are out of scope, even when the file is Jukebox-named", () => {
  for (const outOfScope of [
    "exoplayer-amzn-2.10.6/library/core/src/main/java/com/google/android/exoplayer2/ExoPlayer.java",
    "exoplayer-amzn-2.10.6/demos/main/scripts/build.sh",
    "leanback-1.0.0/src/main/java/androidx/leanback/widget/GridLayoutManager.java",
    "common/src/main/java/com/liskovsoft/smartyoutubetv2/common/app/models/data/Video.java",
    "common/src/main/java/com/liskovsoft/smartyoutubetv2/common/misc/JukeboxControlDispatcher.java",
    "common/src/testStjukebox/java/com/liskovsoft/smartyoutubetv2/common/utils/JukeboxLaunchTest.java",
    "smarttubetv/src/main/java/com/liskovsoft/smartyoutubetv2/tv/ui/main/MainActivity.java",
    "build.gradle",
    "common/build.gradle",
    "gradle/wrapper/gradle-wrapper.properties",
    "README.md",
    "docs/RATCHET.md",
    ".github/merge-gate.config.json",
    ".github/workflows/merge-gate.yml",
    ".metrics/ratchet.json",
  ]) {
    assert.equal(isJukeboxPath(outOfScope), false, outOfScope);
  }
});

test("jukeboxSources keeps only measurable source files, sorted", () => {
  assert.deepEqual(
    jukeboxSources([
      "scripts/merge-gate/lib.mjs",
      "common/src/stjukebox/res/mipmap-nodpi/ic_launcher.png",
      "common/src/stjukebox/java/net/tfour/jukebox/JukeboxApp.java",
      "common/src/main/java/com/liskovsoft/smartyoutubetv2/common/misc/JukeboxMode.java",
      "common/src/stjukebox/res/values/strings.xml",
      "gradle/pitest-jukebox.gradle",
      "docs/JUKEBOX-MODE.md",
    ]),
    [
      "common/src/stjukebox/java/net/tfour/jukebox/JukeboxApp.java",
      "common/src/stjukebox/res/values/strings.xml",
      "gradle/pitest-jukebox.gradle",
      "scripts/merge-gate/lib.mjs",
    ],
  );
});

test("lintBaselines finds every tracked Android lint baseline XML", () => {
  assert.deepEqual(
    lintBaselines([
      "common/build.gradle",
      "common/lint-baseline.xml",
      "smarttubetv/lint-baseline-stable.xml",
      "common/src/stjukebox/res/layout/a.xml",
      "common/src/main/res/values/ids.xml",
    ]).sort(),
    ["common/lint-baseline.xml", "smarttubetv/lint-baseline-stable.xml"],
  );
});

test("isRatchetInput covers Jukebox sources and lint baselines wherever they live", () => {
  assert.equal(isRatchetInput("common/src/stjukebox/java/net/tfour/jukebox/A.java"), true);
  assert.equal(isRatchetInput("common/lint-baseline.xml"), true);
  assert.equal(isRatchetInput("common/src/stjukebox/res/mipmap-nodpi/ic_launcher.png"), false);
  assert.equal(isRatchetInput("common/src/main/java/com/liskovsoft/smartyoutubetv2/common/App.java"), false);
  assert.equal(isRatchetInput(".metrics/ratchet.json"), false);
});

const SCRIPT = fileURLToPath(new URL("./ratchet.mjs", import.meta.url));
const BASELINE = ".metrics/ratchet.json";
const SRC = "common/src/stjukebox/java/net/tfour/jukebox/A.java";
const LAYOUT = "smarttubetv/src/stjukebox/res/layout/a.xml";
const LINT = "common/lint-baseline.xml";
const B_JAVA = "common/src/stjukebox/java/net/tfour/jukebox/B.java";
const B_XML = "common/src/stjukebox/res/values/b.xml";
const EXOPLAYER = "exoplayer-amzn-2.10.6/library/core/src/main/java/com/google/android/exoplayer2";
const UPSTREAM = `${EXOPLAYER}/ExoPlayer.java`;
const JUKEBOX_LOCATION = "$MODULE_DIR$/src/stjukebox/java/net/tfour/jukebox/A.java";
const UPSTREAM_LOCATION = "$MODULE_DIR$/src/main/res/values/strings.xml";
const TOTAL = { clones: 3, duplicatedLines: 30, duplicatedTokens: 200 };
const BASELINE_METRICS = {
  "jscpd.version": "5.4.3",
  "jscpd.minLines": 5,
  "jscpd.minTokens": 40,
  "jscpd.clones": 3,
  "jscpd.duplicatedLines": 30,
  "jscpd.duplicatedTokens": 200,
  "suppressions.SuppressLint": 1,
  "suppressions.SuppressWarnings": 2,
  "suppressions.tools:ignore": 1,
  "suppressions.lintBaseline": 1,
};

const posixOnly = { skip: process.platform === "win32" && "the jscpd stand-in needs a shebang" };
const SHIM = [
  "#!/usr/bin/env node",
  "const fs = require(\"node:fs\");",
  "const args = process.argv.slice(2);",
  "if (args.includes(\"--version\")) {",
  "  console.log(\"jscpd \" + process.env.FAKE_JSCPD_VERSION);",
  "} else {",
  "  fs.writeFileSync(process.env.FAKE_JSCPD_ARGS, JSON.stringify(args));",
  "  const out = args[args.indexOf(\"--output\") + 1];",
  "  fs.mkdirSync(out, { recursive: true });",
  "  fs.writeFileSync(out + \"/jscpd-report.json\", fs.readFileSync(process.env.FAKE_JSCPD_REPORT));",
  "}",
  "",
].join("\n");

const write = (root, files) => {
  for (const [path, content] of Object.entries(files)) {
    mkdirSync(dirname(join(root, path)), { recursive: true });
    writeFileSync(join(root, path), content);
  }
};

const GIT_ENV = {
  GIT_CONFIG_GLOBAL: "/dev/null",
  GIT_CONFIG_NOSYSTEM: "1",
  GIT_AUTHOR_NAME: "ratchet-test",
  GIT_AUTHOR_EMAIL: "ratchet-test@example.invalid",
  GIT_COMMITTER_NAME: "ratchet-test",
  GIT_COMMITTER_EMAIL: "ratchet-test@example.invalid",
};

const git = (cwd, ...args) => {
  const result = spawnSync("git", args, { cwd, encoding: "utf8", env: { ...process.env, ...GIT_ENV } });
  assert.equal(result.status, 0, result.stderr);
  return result.stdout;
};

const commit = (repo, message = "init") => {
  git(repo, "add", "-A");
  git(repo, "commit", "-qm", message);
};

function setup(t, change = {}) {
  const scn = {
    files: {
      [SRC]: JAVA,
      [LAYOUT]: "<LinearLayout tools:ignore=\"Foo\">\n</LinearLayout>\n",
      [LINT]: `<issues format="6">\n${ISSUE(JUKEBOX_LOCATION, "X")}${ISSUE(UPSTREAM_LOCATION, "Y")}</issues>\n`,
      [UPSTREAM]: "@SuppressLint(\"u\")\n@SuppressWarnings(\"u\")\nclass ExoPlayer {}\n",
    },
    add: {},
    drop: [],
    total: TOTAL,
    version: "5.4.3",
    baseline: BASELINE_METRICS,
    ...change,
  };
  const dir = mkdtempSync(join(tmpdir(), "ratchet-test-"));
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  write(dir, {
    "bin/jscpd": SHIM,
    "report.json": JSON.stringify({ statistics: { total: scn.total } }),
  });
  chmodSync(join(dir, "bin/jscpd"), 0o755);
  const repo = join(dir, "repo");
  mkdirSync(repo);
  git(repo, "init", "-q");
  const files = { ...scn.files, ...scn.add };
  if (scn.baseline) files[BASELINE] = JSON.stringify(scn.baseline, null, 2) + "\n";
  for (const path of scn.drop) delete files[path];
  write(repo, files);
  commit(repo);
  return {
    dir,
    repo,
    env: {
      ...process.env,
      ...GIT_ENV,
      PATH: `${join(dir, "bin")}${delimiter}${process.env.PATH}`,
      FAKE_JSCPD_VERSION: scn.version,
      FAKE_JSCPD_REPORT: join(dir, "report.json"),
      FAKE_JSCPD_ARGS: join(dir, "args.json"),
    },
  };
}

const ratchet = (repo, env, ...args) =>
  spawnSync(process.execPath, [SCRIPT, ...args], { cwd: repo, encoding: "utf8", env });

test("check passes when every number equals the baseline", posixOnly, (t) => {
  const { repo, env } = setup(t);
  const result = ratchet(repo, env, "check");
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /ratchet: PASS/);
});

const INCREASES = [
  [
    "more jscpd clones",
    { total: { ...TOTAL, clones: 4 } },
    "jscpd.clones: baseline 3, now 4",
  ],
  [
    "more duplicated lines",
    { total: { ...TOTAL, duplicatedLines: 31 } },
    "jscpd.duplicatedLines: baseline 30, now 31",
  ],
  [
    "more duplicated tokens",
    { total: { ...TOTAL, duplicatedTokens: 201 } },
    "jscpd.duplicatedTokens: baseline 200, now 201",
  ],
  [
    "a new @SuppressLint",
    { add: { [B_JAVA]: "@SuppressLint(\"u\")\nclass B {}\n" } },
    "suppressions.SuppressLint: baseline 1, now 2",
  ],
  [
    "a new @SuppressWarnings",
    { add: { [B_JAVA]: "@SuppressWarnings(\"u\")\nclass B {}\n" } },
    "suppressions.SuppressWarnings: baseline 2, now 3",
  ],
  [
    "a new tools:ignore",
    { add: { [B_XML]: "<resources tools:ignore=\"X\" />\n" } },
    "suppressions.tools:ignore: baseline 1, now 2",
  ],
  [
    "a new lint baseline entry",
    { add: { [LINT]: `<issues>${ISSUE(JUKEBOX_LOCATION, "X")}${ISSUE(JUKEBOX_LOCATION, "Z")}</issues>\n` } },
    "suppressions.lintBaseline: baseline 1, now 2",
  ],
  [
    "a loosened jscpd threshold",
    { baseline: { ...BASELINE_METRICS, "jscpd.minLines": 3 } },
    "jscpd.minLines: baseline 3, now 5",
  ],
  ["another jscpd version", { version: "5.5.0" }, "jscpd.version: baseline 5.4.3, now 5.5.0"],
];

for (const [label, change, line] of INCREASES) {
  test(`check fails on ${label}`, posixOnly, (t) => {
    const { repo, env } = setup(t, change);
    const result = ratchet(repo, env, "check");
    assert.equal(result.status, 1, result.stderr);
    assert.ok(result.stderr.includes(`${line}\n`), result.stderr);
  });
}

test("check passes a lower number and says the baseline may come down", posixOnly, (t) => {
  const { repo, env } = setup(t, { drop: [LAYOUT] });
  const result = ratchet(repo, env, "check");
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /suppressions\.tools:ignore[^\n]*regenerate/);
});

test("check hands jscpd only the Jukebox sources and the fixed options", posixOnly, (t) => {
  const { repo, env, dir } = setup(t);
  assert.equal(ratchet(repo, env, "check").status, 0);
  const args = JSON.parse(readFileSync(join(dir, "args.json"), "utf8"));
  args[args.indexOf("--output") + 1] = "<tmp>";
  assert.deepEqual(args, [
    SRC,
    LAYOUT,
    "--min-lines",
    "5",
    "--min-tokens",
    "40",
    "--reporters",
    "json",
    "--output",
    "<tmp>",
    "--silent",
    "--no-gitignore",
  ]);
});

test("check refuses to measure uncommitted changes to what it reads", posixOnly, (t) => {
  const { repo, env } = setup(t);
  write(repo, { [SRC]: `${JAVA}// more\n` });
  const result = ratchet(repo, env, "check");
  assert.equal(result.status, 2, result.stderr);
  assert.match(result.stderr, new RegExp(`uncommitted[\\s\\S]*${SRC.replace(/[./]/g, "\\$&")}`));
});

test("check refuses without a baseline", posixOnly, (t) => {
  const { repo, env } = setup(t, { baseline: null });
  const result = ratchet(repo, env, "check");
  assert.equal(result.status, 2, result.stderr);
  assert.match(result.stderr, /regenerate/);
});

test("check fails closed when jscpd is not installed", posixOnly, (t) => {
  const { repo, env, dir } = setup(t);
  const bin = join(dir, "git-only");
  const git = spawnSync("sh", ["-c", "command -v git"], { encoding: "utf8" }).stdout.trim();
  mkdirSync(bin);
  symlinkSync(git, join(bin, "git"));
  const result = ratchet(repo, { ...env, PATH: bin }, "check");
  assert.equal(result.status, 2, result.stderr);
  assert.match(result.stderr, /jscpd[^\n]*not found/);
});

test("an unknown command prints the usage and exits 2", posixOnly, (t) => {
  const { repo, env } = setup(t);
  const result = ratchet(repo, env, "lower");
  assert.equal(result.status, 2);
  assert.match(result.stderr, /usage: node scripts\/ratchet\/ratchet\.mjs <check\|regenerate>/);
});

test("regenerate writes the baseline that check then accepts", posixOnly, (t) => {
  const { repo, env } = setup(t, { baseline: null });
  const first = ratchet(repo, env, "regenerate");
  assert.equal(first.status, 0, first.stderr);
  assert.doesNotMatch(first.stdout, /raised/);
  assert.equal(readFileSync(join(repo, BASELINE), "utf8"), JSON.stringify(BASELINE_METRICS, null, 2) + "\n");
  commit(repo, "baseline");
  const result = ratchet(repo, env, "check");
  assert.equal(result.status, 0, result.stderr);
});

test("regenerate names the numbers it raised above the previous baseline", posixOnly, (t) => {
  const { repo, env } = setup(t, { total: { ...TOTAL, clones: 9 } });
  const result = ratchet(repo, env, "regenerate");
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /raised jscpd\.clones: 3 -> 9/);
  commit(repo, "raised baseline");
  assert.equal(ratchet(repo, env, "check").status, 0);
});

const HOOK = fileURLToPath(new URL("../../.githooks/pre-push", import.meta.url));
const LIB = fileURLToPath(new URL("./lib.mjs", import.meta.url));
const MERGE_GATE = fileURLToPath(new URL("../merge-gate/", import.meta.url));
const REAL_FILES = {
  ".githooks/pre-push": HOOK,
  "scripts/ratchet/ratchet.mjs": SCRIPT,
  "scripts/ratchet/lib.mjs": LIB,
  "scripts/merge-gate/pitest-targets.mjs": join(MERGE_GATE, "pitest-targets.mjs"),
  "scripts/merge-gate/lib.mjs": join(MERGE_GATE, "lib.mjs"),
};

function hookRepo(t) {
  const { dir, repo, env } = setup(t);
  const origin = join(dir, "origin.git");
  git(dir, "init", "-q", "--bare", origin);
  const realFiles = Object.entries(REAL_FILES).map(([path, real]) => [path, readFileSync(real, "utf8")]);
  write(repo, Object.fromEntries(realFiles));
  chmodSync(join(repo, ".githooks/pre-push"), 0o755);
  commit(repo, "hook");
  git(repo, "config", "core.hooksPath", ".githooks");
  git(repo, "remote", "add", "origin", origin);
  git(repo, "-c", "core.hooksPath=/dev/null", "push", "-q", "origin", "HEAD:refs/heads/jukebox-p0-tv");
  return { repo, env, origin };
}

const push = (repo, env, files, committed = true) => {
  write(repo, files);
  if (committed) commit(repo, "change");
  return spawnSync("git", ["push", "-q", "origin", "HEAD:refs/heads/feature"], { cwd: repo, encoding: "utf8", env });
};

test("pre-push lets the push through when nothing went up and carries on to the mutation stage", posixOnly, (t) => {
  const { repo, env } = hookRepo(t);
  const files = { [LAYOUT]: "<LinearLayout>\n</LinearLayout>\n", "README.md": "docs\n" };
  const result = push(repo, env, files);
  const output = result.stdout + result.stderr;
  assert.equal(result.status, 0, output);
  assert.match(output, /ratchet: PASS/);
  assert.match(output, /nothing to mutate/);
});

test("pre-push blocks the push when a number goes up", posixOnly, (t) => {
  const { repo, env, origin } = hookRepo(t);
  const result = push(repo, env, { [B_XML]: "<resources tools:ignore=\"X\" />\n" });
  const output = result.stdout + result.stderr;
  assert.notEqual(result.status, 0, output);
  assert.match(output, /ratchet: FAIL[\s\S]*suppressions\.tools:ignore: baseline 1, now 2/);
  assert.notEqual(spawnSync("git", ["rev-parse", "-q", "--verify", "refs/heads/feature"], { cwd: origin }).status, 0);
});

test("pre-push blocks the push when the ratchet cannot measure what is pushed", posixOnly, (t) => {
  const { repo, env } = hookRepo(t);
  const result = push(repo, env, { [B_XML]: "<resources />\n" }, false);
  const output = result.stdout + result.stderr;
  assert.notEqual(result.status, 0, output);
  assert.match(output, /uncommitted changes/);
});

const jscpdInstalled = spawnSync("jscpd", ["--version"], { encoding: "utf8" }).status === 0;
const needsJscpd = { skip: !jscpdInstalled && "jscpd is not on PATH" };
const BLOCK = [
  "    int total(int[] values, int offset) {",
  "        int total = 0;",
  "        for (int i = offset; i < values.length; i++) {",
  "            total += values[i] * 2 + 1;",
  "        }",
  '        System.out.println("total is " + total);',
  "        return total;",
  "    }",
  "",
].join("\n");
const javaClass = (name) => `class ${name} {\n${BLOCK}}\n`;
const UPSTREAM_CLONE = `${EXOPLAYER}/C.java`;

test("the real jscpd sees only Jukebox sources and a new clone fails the check", needsJscpd, (t) => {
  const { repo, env } = setup(t, {
    baseline: null,
    files: { [SRC]: javaClass("A"), [UPSTREAM_CLONE]: javaClass("C") },
  });
  const real = { ...env, PATH: process.env.PATH };
  assert.equal(ratchet(repo, real, "regenerate").status, 0);
  commit(repo, "baseline");
  write(repo, { [B_JAVA]: javaClass("B") });
  commit(repo, "clone");
  const failed = ratchet(repo, real, "check");
  assert.equal(failed.status, 1, failed.stderr);
  assert.match(failed.stderr, /jscpd\.clones: baseline 0, now 1/);
  assert.equal(ratchet(repo, real, "regenerate").status, 0);
  commit(repo, "re-baselined");
  const passed = ratchet(repo, real, "check");
  assert.equal(passed.status, 0, passed.stderr);
});
