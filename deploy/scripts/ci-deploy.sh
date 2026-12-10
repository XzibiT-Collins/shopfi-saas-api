#!/bin/sh
# CICD-01: the ONLY thing the CI deploy key may run (forced command in ~/.ssh/authorized_keys, see README).
# It accepts exactly "backend <sha>" or "frontend <sha>" and hands it to deploy.sh; anything else is refused.
set -eu
cmd=${SSH_ORIGINAL_COMMAND:-}
if ! printf '%s' "$cmd" | grep -Eq '^(backend|frontend) [0-9a-f]{40}$'; then
  echo "refused: expected '<backend|frontend> <commit sha>'" >&2
  exit 2
fi
app=${cmd%% *}
sha=${cmd#* }
# a dropped SSH connection (cancelled CI run, network) must not kill a deploy half-way
trap '' HUP PIPE
exec "$(dirname "$0")/deploy.sh" "$app" "$sha"
