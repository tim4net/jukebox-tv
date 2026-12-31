#!/usr/bin/env node
import { spawnSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import {
  JSCPD_OPTIONS,
  compare,
  isRatchetInput,
  jscpdMetrics,
  jukeboxSources,
  lintBaselineCount,
  lintBaselines,
  suppressionMetrics,
} from "./lib.mjs";

const BASELINE = ".metrics/ratchet.json";
const REGENERATE = "node scripts/ratchet/ratchet.mjs regenerate";
const USAGE = "usage: node scripts/ratchet/ratchet.mjs <check|regenerate>";

function abort(message) {
  throw new Error(message);
}

function run(command, args, cwd) {
  const result = spawnSync(command, args, { cwd, encoding: "utf8" });
  if (result.error) abort(`${command} not found on PATH — install it (see docs/RATCHET.md)`);
  if (result.status !== 0) {
    abort(`${command} ${args[0]} exited ${result.status}: ${result.stderr.trim()}`);
  }
  return result.stdout;
}

function jscpd(root, sources) {
  const version = run("jscpd", ["--version"], root).trim().split(/\s+/).pop();
  const zero = { clones: 0, duplicatedLines: 0, duplicatedTokens: 0 };
  if (sources.length === 0) return jscpdMetrics(zero, version);
  const dir = mkdtempSync(join(tmpdir(), "ratchet-"));
  try {
    run(
      "jscpd",
      [
        ...sources,
        "--min-lines",
        String(JSCPD_OPTIONS.minLines),
        "--min-tokens",
        String(JSCPD_OPTIONS.minTokens),
        "--reporters",
        "json",
        "--output",
        dir,
        "--silent",
        "--no-gitignore",
      ],
      root,
    );
    const report = JSON.parse(readFileSync(join(dir, "jscpd-report.json"), "utf8"));
    return jscpdMetrics(report.statistics.total, version);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

function measure(root, tracked) {
  const read = (path) => readFileSync(join(root, path), "utf8");
  const sources = jukeboxSources(tracked).map((path) => ({ path, content: read(path) }));
  return {
    ...jscpd(root, sources.map((file) => file.path)),
    ...suppressionMetrics(sources),
    "suppressions.lintBaseline": lintBaselineCount(lintBaselines(tracked).map(read)),
  };
}

function uncommittedInputs(root) {
  const args = ["status", "--porcelain", "-z", "--untracked-files=all", "--no-renames"];
  return run("git", args, root)
    .split("\0")
    .filter(Boolean)
    .map((record) => record.slice(3))
    .filter((path) => path === BASELINE || isRatchetInput(path));
}

function readBaseline(root, fallback) {
  const path = join(root, BASELINE);
  if (!existsSync(path)) {
    if (fallback) return fallback;
    abort(`no baseline at ${BASELINE} — run: ${REGENERATE}`);
  }
  return JSON.parse(readFileSync(path, "utf8"));
}

function check(root, tracked) {
  const dirty = uncommittedInputs(root);
  if (dirty.length > 0) {
    const files = dirty.join("\n    ");
    abort(`uncommitted changes in files the ratchet reads — commit or stash them first:\n    ${files}`);
  }
  const { worse, better } = compare(measure(root, tracked), readBaseline(root));
  if (worse.length > 0) {
    console.error(
      `ratchet: FAIL — ${worse.length} value(s) worse than ${BASELINE} (numbers only go down, text must match):`,
    );
    for (const { key, baseline, current } of worse) {
      console.error(`    ${key}: baseline ${baseline}, now ${current}`);
    }
    process.exitCode = 1;
    return;
  }
  console.log(`ratchet: PASS — nothing above ${BASELINE}`);
  if (better.length > 0) {
    console.log(`ratchet: below the baseline (${better.join(", ")}) — bring it down with: ${REGENERATE}`);
  }
}

function regenerate(root, tracked) {
  const path = join(root, BASELINE);
  const current = measure(root, tracked);
  const previous = readBaseline(root, {});
  mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, JSON.stringify(current, null, 2) + "\n");
  const raised = compare(current, previous).worse.filter((entry) => entry.key in previous);
  for (const { key, baseline, current: now } of raised) {
    console.log(`ratchet: raised ${key}: ${baseline} -> ${now} — keep it only with the change that caused it`);
  }
  console.log(`ratchet: baseline written to ${BASELINE}`);
}

function main() {
  const [command] = process.argv.slice(2);
  if (command !== "check" && command !== "regenerate") abort(USAGE);
  const root = run("git", ["rev-parse", "--show-toplevel"], process.cwd()).trim();
  const tracked = run("git", ["ls-files", "-z"], root).split("\0").filter(Boolean);
  if (command === "check") check(root, tracked);
  else regenerate(root, tracked);
}

try {
  main();
} catch (error) {
  console.error(`ratchet: ${error.message}`);
  process.exitCode = 2;
}
