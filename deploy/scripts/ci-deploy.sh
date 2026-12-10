#!/bin/sh
# CICD-01: the ONLY thing the CI deploy key may run (forced command in ~/.ssh/authorized_keys, see README).
# It accepts exactly "backend <sha>" or "frontend <sha>" and hands it to deploy.sh; anything else is refused.
set -eu
cmd=${SSH_ORIGINAL_COMMAND:-}
# whole-string check: one line, exactly "<app> <40 hex>" (grep alone would accept a second line)
if [ "$(printf '%s' "$cmd" | wc -l)" -ne 0 ] || ! printf '%s' "$cmd" | grep -Eqx '(backend|frontend) [0-9a-f]{40}'; then
  echo "refused: expected '<backend|frontend> <commit sha>'" >&2
  exit 2
fi
app=${cmd%% *}
sha=${cmd#* }
# A dropped SSH connection (cancelled CI run, job timeout, network) must not kill a deploy half-way. Ignoring HUP/PIPE is
# not enough: docker is a Go program and dies on a broken stdout anyway. So deploy.sh writes only into tee, which keeps
# running (-p) and keeps logging to the file when the connection is gone; the exit code comes back through a file.
trap '' HUP PIPE
dir=$(cd "$(dirname "$0")/.." && pwd)
logdir=$(grep -E '^BACKUP_DIR=' "$dir/deploy.env" 2>/dev/null | tail -1 | cut -d= -f2-)
logdir=${logdir:-$dir/backups}
case "$logdir" in /*) ;; *) logdir="$dir/$logdir";; esac
mkdir -p -m 700 "$logdir"
rcfile=$(mktemp)
{ "$dir/scripts/deploy.sh" "$app" "$sha"; echo $? > "$rcfile"; } 2>&1 | tee -p -a "$logdir/deploy-output.log"
rc=$(cat "$rcfile" 2>/dev/null || echo 1); rm -f "$rcfile"
exit "${rc:-1}"
