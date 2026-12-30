#!/bin/sh
# Fails when a bridge token value could be committed: the jukebox_bridge_token
# string resource must stay empty and no tracked file may carry a token-looking
# assignment. Prints locations only, never the matched text.
set -eu

NAME='jukebox_bridge_token'

# a string element named jukebox_bridge_token that has content
NON_EMPTY_RESOURCE="<string[^>]*name=[\"']${NAME}[\"'][^>]*>[[:space:]]*[^[:space:]<]"
# JUKEBOX_BRIDGE_TOKEN="..."  |  bridgeToken: '...'  |  "BRIDGE_TOKEN": "..."
QUOTED="[a-z0-9_]*bridge_?token[a-z0-9_]*[\"']?[[:space:]]*[:=][[:space:]]*[\"'][a-z0-9+/=_.~:-]{12,}[\"']"
# JUKEBOX_BRIDGE_TOKEN=... as in env files, .properties and plain YAML (inline KEY=... cmd too)
BARE="(^|[[:space:](&;])[a-z0-9_]*bridge_?token[[:space:]]*[:=][[:space:]]*[a-z0-9+/=_.~-]{12,}([[:space:]]|$|&)"

cd "$(git rev-parse --show-toplevel)"

status=0
scan() {
  hits=$(git grep -nIiE -e "$2" -- . | cut -d: -f1,2 || true)
  if [ -n "$hits" ]; then
    printf '%s\n' "$hits" | sed "s|^|  $1: |" >&2
    status=1
  fi
}

scan "non-empty $NAME string resource" "$NON_EMPTY_RESOURCE"
scan "quoted bridge token value" "$QUOTED"
scan "bare bridge token assignment" "$BARE"

if [ "$status" -ne 0 ]; then
  printf 'bridge token check FAILED: remove the values at the locations above.\n' >&2
  printf 'A token never belongs in git; release builds read it from JUKEBOX_BRIDGE_TOKEN.\n' >&2
  exit 1
fi
printf 'bridge token check passed: %s is empty and no tracked file carries a token value.\n' "$NAME"
