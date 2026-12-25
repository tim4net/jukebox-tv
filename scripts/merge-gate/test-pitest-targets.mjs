import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";

const TARGETS = new URL("./pitest-targets.mjs", import.meta.url).pathname;
const CLASS = "net.tfour.jukebox.room.Greeter";
const MAIN = "common/src/stjukebox/java/net/tfour/jukebox/room";
const TESTS = "common/src/testStjukebox/java";
const GREETER = `${MAIN}/Greeter.java`;

const BASE_SOURCES = {
  [GREETER]: ["package net.tfour.jukebox.room;", "", "class Greeter {", "}"],
  [`${TESTS}/net/tfour/jukebox/room/GreeterTest.java`]: [
    "package net.tfour.jukebox.room;",
    "class GreeterTest {",
    "}",
  ],
  [`${TESTS}/net/tfour/jukebox/room/GreeterStallTest.java`]: [
    "package net.tfour.jukebox.room;",
    "class GreeterStallTest {",
    "  Greeter wired;",
    "}",
  ],
  [`${TESTS}/net/tfour/jukebox/room/GreeterLabellerTest.java`]: [
    "package net.tfour.jukebox.room;",
    "class GreeterLabellerTest {",
    "  GreeterLabeller labeller;",
    "}",
  ],
  [`${TESTS}/net/tfour/jukebox/other/GreeterElsewhereTest.java`]: [
    "package net.tfour.jukebox.other;",
    "class GreeterElsewhereTest {",
    "  Class<?> greeter = net.tfour.jukebox.room.Greeter.class;",
    "}",
  ],
  [`${TESTS}/net/tfour/jukebox/roomx/GreeterPrefixTest.java`]: [
    "package net.tfour.jukebox.roomx;",
    "class GreeterPrefixTest {",
    "  Class<?> greeter = net.tfour.jukebox.room.Greeter.class;",
    "}",
  ],
  [`${TESTS}/net/tfour/jukebox/other/GreeterImporterTest.java`]: [
    "package net.tfour.jukebox.other;",
    "import net.tfour.jukebox.room.Greeter;",
    "class GreeterImporterTest {",
    "}",
  ],
};

function writeSources(root, sources) {
  for (const [rel, lines] of Object.entries(sources)) {
    const path = join(root, rel);
    mkdirSync(dirname(path), { recursive: true });
    writeFileSync(path, `${lines.join("\n")}\n`);
  }
}

function repoWhereGreeterChanged() {
  const root = mkdtempSync(join(tmpdir(), "pitest-targets-"));
  writeSources(root, BASE_SOURCES);
  const git = (...args) => {
    const r = spawnSync("git", args, { cwd: root, encoding: "utf8" });
    assert.equal(r.status, 0, r.stderr);
    return r.stdout.trim();
  };
  const commit = (message) =>
    git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-q", "-m", message);
  git("init", "-q");
  git("add", ".");
  commit("base");
  const base = git("rev-parse", "HEAD");
  writeSources(root, {
    [GREETER]: ["package net.tfour.jukebox.room;", "", "class Greeter {", "  int stalled;", "}"],
  });
  git("add", ".");
  commit("greeter stalls");
  return { root, base };
}

function commonTargets(root, base) {
  const out = join(root, "targets.json");
  const r = spawnSync(process.execPath, [TARGETS], {
    cwd: root,
    encoding: "utf8",
    env: { ...process.env, BASE_SHA: base, OUT: out },
  });
  assert.equal(r.status, 0, r.stderr);
  return JSON.parse(readFileSync(out, "utf8")).modules.common;
}

function withGreeterChanged(check) {
  const { root, base } = repoWhereGreeterChanged();
  try {
    return check(commonTargets(root, base));
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

test("a same-package test that names the changed class is one of its covering tests", () => {
  withGreeterChanged((common) => {
    assert.deepEqual(common.targetClasses, [CLASS]);
    assert.ok(
      common.targetTests.includes("net.tfour.jukebox.room.GreeterStallTest"),
      common.targetTests.join(", "),
    );
  });
});

test("the same-basename test and an importing test of another package stay covering tests", () => {
  withGreeterChanged((common) => {
    assert.ok(common.targetTests.includes("net.tfour.jukebox.room.GreeterTest"));
    assert.ok(common.targetTests.includes("net.tfour.jukebox.other.GreeterImporterTest"));
  });
});

test("naming the class from another package, from one that only shares its prefix, or under a longer name is not enough", () => {
  withGreeterChanged((common) => {
    assert.ok(!common.targetTests.includes("net.tfour.jukebox.other.GreeterElsewhereTest"));
    assert.ok(!common.targetTests.includes("net.tfour.jukebox.roomx.GreeterPrefixTest"));
    assert.ok(!common.targetTests.includes("net.tfour.jukebox.room.GreeterLabellerTest"));
    assert.deepEqual(common.targetTests, [
      "net.tfour.jukebox.other.GreeterImporterTest",
      "net.tfour.jukebox.room.GreeterStallTest",
      "net.tfour.jukebox.room.GreeterTest",
    ]);
  });
});

test("the covering-test rule leaves the changed lines alone", () => {
  withGreeterChanged((common) => {
    assert.deepEqual(common.changedLines, { [CLASS]: [[4, 1]] });
  });
});
