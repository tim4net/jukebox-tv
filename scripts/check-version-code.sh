#!/bin/sh
set -eu

PROPERTY_FILE=gradle.properties
PROPERTY_KEY=JUKEBOX_VERSION_CODE
DEFAULT_BASE=origin/jukebox-p0-tv

NOT_APP_CODE='^(\.github|\.githooks|\.reuse|docs|fastlane|images|scripts)/'
NOT_APP_CODE="$NOT_APP_CODE"'|(^|/)[^/]*\.(md|MD)$'
NOT_APP_CODE="$NOT_APP_CODE"'|^(\.gitignore|\.gitmodules|crowdin\.yml|LICENSE[^/]*)$'
NOT_APP_CODE="$NOT_APP_CODE"'|(^|/)src/(test|androidTest)[^/]*/'

fail() {
  printf '%s\n' "$1" >&2
  exit 1
}

key_line() {
  git show "$1:$PROPERTY_FILE" 2>/dev/null \
    | grep -E "^[[:space:]]*$PROPERTY_KEY([[:space:]]*[=:]|[[:space:]]|$)" || true
}

plain_integer() {
  case "$1" in
    '' | *[!0-9]* | 0[0-9]*) return 1 ;;
  esac
  return 0
}

if [ $# -gt 1 ]; then
  printf 'usage: scripts/check-version-code.sh [base-ref]\n' >&2
  printf '  base-ref  tip of the branch this branch must outrun: argument, then the BASE_REF variable, default %s\n' "$DEFAULT_BASE" >&2
  exit 2
fi

BASE_REF="${1:-${BASE_REF:-$DEFAULT_BASE}}"
cd "$(git rev-parse --show-toplevel)"

BASE_NAME="${BASE_REF#refs/remotes/origin/}"
BASE_NAME="${BASE_NAME#refs/heads/}"
BASE_NAME="${BASE_NAME#origin/}"

BASE_TIP="$(git rev-parse --verify --quiet "$BASE_REF^{commit}")" \
  || fail "cannot resolve base ref '$BASE_REF' — fetch it (git fetch origin $BASE_NAME) or pass another one: scripts/check-version-code.sh <base-ref>"
MERGE_BASE="$(git merge-base "$BASE_TIP" HEAD)" \
  || fail "no merge base between HEAD and $BASE_NAME — not comparable. A branch meant for another base: scripts/check-version-code.sh <base-ref>."

if [ -z "$(git diff --no-renames --name-only "$MERGE_BASE" HEAD | grep -Ev "$NOT_APP_CODE" || true)" ]; then
  printf 'no app code changed since the merge base with %s — versionCode not checked.\n' "$BASE_NAME"
  exit 0
fi

BASE_LINE="$(key_line "$BASE_TIP")"
if [ -z "$BASE_LINE" ]; then
  printf '%s has no %s in %s (it predates the single source) — versionCode not checked.\n' "$BASE_NAME" "$PROPERTY_KEY" "$PROPERTY_FILE"
  exit 0
fi
BASE_CODE="${BASE_LINE#"$PROPERTY_KEY="}"
plain_integer "$BASE_CODE" \
  || fail "$PROPERTY_KEY on $BASE_NAME is not a plain integer: '$BASE_LINE' (expected $PROPERTY_KEY=<integer> once in $PROPERTY_FILE)."

HEAD_LINE="$(key_line HEAD)"
if [ -z "$HEAD_LINE" ]; then
  if [ -n "$(key_line "$MERGE_BASE")" ]; then
    fail "$PROPERTY_KEY is missing from $PROPERTY_FILE on HEAD (it was present at the merge base with $BASE_NAME). Restore $PROPERTY_KEY=$((BASE_CODE + 1)) in $PROPERTY_FILE."
  fi
  printf 'HEAD has no %s in %s (it predates the single source, or it targets a branch without it) — versionCode not checked.\n' "$PROPERTY_KEY" "$PROPERTY_FILE"
  exit 0
fi
HEAD_CODE="${HEAD_LINE#"$PROPERTY_KEY="}"
plain_integer "$HEAD_CODE" \
  || fail "$PROPERTY_KEY on HEAD is not a plain integer: '$HEAD_LINE' (expected $PROPERTY_KEY=<integer> once in $PROPERTY_FILE)."

if [ "$HEAD_CODE" -gt "$BASE_CODE" ]; then
  printf "versionCode %s is above %s's %s.\n" "$HEAD_CODE" "$BASE_NAME" "$BASE_CODE"
  exit 0
fi
fail "versionCode $HEAD_CODE is not above $BASE_NAME's $BASE_CODE. Rebase and set $PROPERTY_KEY=$((BASE_CODE + 1)) in $PROPERTY_FILE."
