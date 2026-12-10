#!/bin/sh
# CICD-01: deploy one app at an exact commit of main, with automatic rollback.
# usage: scripts/deploy.sh backend|frontend <40-char commit sha>      (CI calls it through ci-deploy.sh; `make deploy` too)
#  1. the commit must be on origin/main (nothing else can be deployed);
#  2. backend: back up the database first;
#  3. check out the commit, rebuild and restart only that service;
#  4. wait until it is healthy; if it is not, go back to the previous commit, rebuild, and exit non-zero.
set -eu
cd "$(dirname "$0")/.."
. ./scripts/lib.sh
load_env
app=${1:-}; sha=${2:-}
case "$app" in
  backend) repo=..; svc=backend ;;
  frontend) repo=$(env_get deploy.env FRONTEND_DIR ../../frontend); svc=frontend ;;
  *) die "deploy: unknown app '$app' (backend or frontend)" ;;
esac
[ "$(printf '%s' "$sha" | wc -l)" -eq 0 ] && printf '%s' "$sha" | grep -Eqx '[0-9a-f]{40}' || die "deploy: '$sha' is not a full commit id"

mkdir -p -m 700 "$BACKUP_DIR"
exec 8>"$BACKUP_DIR/.deploy.lock"
flock -w 1800 8 || die "deploy: another deploy is still running"

git -C "$repo" fetch -q origin main
git -C "$repo" merge-base --is-ancestor "$sha" origin/main || die "deploy: $sha is not on origin/main; refusing"
prev=$(git -C "$repo" rev-parse HEAD)

healthy() {
  if [ "$svc" = backend ]; then url="http://127.0.0.1:$(env_get deploy.env API_PORT 8080)/actuator/health"
  else url="http://127.0.0.1:$(env_get deploy.env WEB_PORT 3000)/healthz"; fi
  i=0
  while [ $i -lt 60 ]; do
    if curl -fs -o /dev/null "$url"; then return 0; fi
    i=$((i + 1)); sleep 5
  done
  return 1
}

if [ "$prev" = "$sha" ]; then
  # same commit again (a re-run): fine only if it is actually up; otherwise rebuild it in place
  if healthy; then log "deploy: $app already at $sha and healthy"; exit 0; fi
  log "deploy: $app is at $sha but not healthy; rebuilding it"
  if compose up -d --build --no-deps "$svc" && healthy; then log "deploy: $app $sha is live"; exit 0; fi
  die "deploy: $app $sha is still not healthy: check make logs S=$svc"
fi

if [ "$svc" = backend ]; then
  log "deploy: backing up the database before the new API starts"
  LOCK_WAIT=1800 ./scripts/backup.sh || die "deploy: backup failed; nothing deployed"
fi

log "deploy: $app $prev -> $sha"
git -C "$repo" checkout -q --detach "$sha"
if compose up -d --build --no-deps "$svc" && healthy; then
  log "deploy: $app $sha is live"
  exit 0
fi

log "ERROR: deploy: $app $sha is not healthy; rolling back to $prev"
compose logs --tail=80 "$svc" >&2 || true
git -C "$repo" checkout -q --detach "$prev"
if compose up -d --build --no-deps "$svc" && healthy; then
  log "deploy: rolled back; $app is live again at $prev"
else
  log "ERROR: deploy: rollback of $app to $prev is not healthy either: check make logs S=$svc now"
fi
exit 1
