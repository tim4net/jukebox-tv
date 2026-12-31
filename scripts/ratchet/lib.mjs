export const SOURCE_EXTENSIONS = [".java", ".kt", ".xml", ".gradle", ".sh", ".mjs", ".js"];

const JUKEBOX_DIRS = ["/net/tfour/jukebox/", "/stjukebox/"];
const JUKEBOX_SCRIPTS = ["scripts", ".github/scripts", ".githooks", "gradle/pitest-jukebox.gradle"];

const hasSourceExtension = (path) => SOURCE_EXTENSIONS.some((ext) => path.endsWith(ext));
const isLintBaseline = (path) => /(^|\/)lint-baseline[^/]*\.xml$/.test(path);

export function isJukeboxPath(path) {
  const normalized = path.replace(/\\/g, "/");
  const inJukeboxDir = JUKEBOX_DIRS.some((dir) => `/${normalized}`.includes(dir));
  const isJukeboxScript = JUKEBOX_SCRIPTS.some((root) => normalized === root || normalized.startsWith(`${root}/`));
  return inJukeboxDir || isJukeboxScript;
}

export function jukeboxSources(tracked) {
  return tracked.filter((path) => isJukeboxPath(path) && hasSourceExtension(path)).sort();
}

export function lintBaselines(tracked) {
  return tracked.filter(isLintBaseline).sort();
}

export function isRatchetInput(path) {
  return isLintBaseline(path) || (isJukeboxPath(path) && hasSourceExtension(path));
}

const JAVA_NOISE = /"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|\/\/[^\n]*|\/\*[\s\S]*?\*\//g;
const XML_NOISE = /<!--[\s\S]*?-->/g;
const annotation = (name) => new RegExp(`@(?:[\\w$.]+\\.)?${name}\\b`, "g");
const SUPPRESSIONS = [
  ["SuppressLint", [".java", ".kt"], JAVA_NOISE, annotation("SuppressLint")],
  ["SuppressWarnings", [".java", ".kt"], JAVA_NOISE, annotation("SuppressWarnings")],
  ["tools:ignore", [".xml"], XML_NOISE, /\btools:ignore\s*=/g],
];

export function suppressionMetrics(files) {
  const metrics = {};
  for (const [name, extensions, noise, pattern] of SUPPRESSIONS) {
    const count = (file) => (file.content.replace(noise, "").match(pattern) || []).length;
    metrics[`suppressions.${name}`] = files
      .filter((file) => extensions.some((ext) => file.path.endsWith(ext)))
      .reduce((total, file) => total + count(file), 0);
  }
  return metrics;
}

const ISSUE = /<issue\b[\s\S]*?<\/issue>/g;
const LOCATION = /<location\b[^>]*\bfile="([^"]*)"/g;

export function lintBaselineCount(xmls) {
  const inJukeboxSource = (issue) =>
    [...issue.matchAll(LOCATION)].some((match) => isJukeboxPath(match[1]));
  return xmls.reduce(
    (total, xml) => total + (xml.match(ISSUE) || []).filter(inJukeboxSource).length,
    0,
  );
}

export const JSCPD_OPTIONS = { minLines: 5, minTokens: 40 };

export function jscpdMetrics(total, version) {
  return {
    "jscpd.version": version,
    "jscpd.minLines": JSCPD_OPTIONS.minLines,
    "jscpd.minTokens": JSCPD_OPTIONS.minTokens,
    "jscpd.clones": total.clones,
    "jscpd.duplicatedLines": total.duplicatedLines,
    "jscpd.duplicatedTokens": total.duplicatedTokens,
  };
}

export function compare(current, baseline) {
  const worse = [];
  const better = [];
  for (const [key, now] of Object.entries(current)) {
    const was = baseline[key];
    if (typeof now !== "number" ? now !== was : now > (was ?? 0)) {
      worse.push({ key, baseline: was, current: now });
    } else if (now < (was ?? 0)) {
      better.push(key);
    }
  }
  return { worse, better };
}
