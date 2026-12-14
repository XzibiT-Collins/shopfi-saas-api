#!/bin/sh
# CICD-01: deploy one app at an exact commit of the production branch, from a commit-tagged image, with rollback.
# usage: scripts/deploy.sh backend|frontend <40-char commit sha>     (the CI runner calls it through ci-deploy.sh)
#  1. the commit must be on origin/<DEPLOY_BRANCH> (default production); nothing else can be deployed;
#  2. build the image <stack>-<app>:<sha> from a clean export of that commit (skipped if the image already exists).
#     A failed build changes nothing: the running app is not touched until there is an image to start;
#  3. backend: back up the database;
#  4. start the new image and wait until it is healthy. If it is not, start the previous image again (no rebuild)
#     and exit non-zero;
#  5. record the release, keep the newest KEEP_RELEASES images, move the server checkout to the commit.
# The whole script is one function: the shell reads it completely before running, so step 5 moving the checkout
# (which contains this file) cannot change it half-way.
main() {
  set -eu
  cd "$(dirname "$0")/.."
  . ./scripts/lib.sh
  . ./scripts/release.sh
  load_env
  release_init "${1:-}"
  sha=${2:-}
  case "$sha" in *[!0-9a-f]*|'') die "deploy: '$sha' is not a full commit id" ;; esac
  [ "${#sha}" -eq 40 ] || die "deploy: '$sha' is not a full commit id"

  mkdir -p -m 700 "$BACKUP_DIR"
  exec 8>"$BACKUP_DIR/.deploy.lock"
  flock -w 1800 8 || die "deploy: another deploy is still running"

  git -C "$repo" fetch -q origin "$BRANCH"
  git -C "$repo" merge-base --is-ancestor "$sha" "origin/$BRANCH" \
    || die "deploy: $sha is not on origin/$BRANCH; refusing"
  live=$(live_tag "$app")

  if [ "$live" = "$sha" ]; then
    # the same commit again (a re-run): fine if it is up, otherwise start its image again
    if healthy; then log "deploy: $app already at $sha and healthy"; return 0; fi
    log "deploy: $app is at $sha but not healthy; starting it again"
    if has_image "$sha" && start_tag "$sha" && healthy; then log "deploy: $app $sha is live"; return 0; fi
    die "deploy: $app $sha is still not healthy: check make logs S=$svc"
  fi

  if has_image "$sha"; then
    log "deploy: image $img:$sha already built; using it"
  else
    src=$(mktemp -d)
    trap 'rm -rf "$src"' EXIT
    log "deploy: building $img:$sha"
    git -C "$repo" archive --format=tar "$sha" | tar -x -C "$src"
    ( export "$TAGVAR=$sha" "$DIRVAR=$src"; compose build "$svc" ) \
      || die "deploy: build of $app $sha failed; nothing changed, $live is still running"
    rm -rf "$src"
  fi

  if [ "$svc" = backend ]; then
    log "deploy: backing up the database before the new API starts"
    LOCK_WAIT=1800 ./scripts/backup.sh || die "deploy: backup failed; nothing deployed"
  fi

  log "deploy: $app $live -> $sha"
  if start_tag "$sha" && healthy; then
    record "$sha"
    log "deploy: $app $sha is live"
    prune_images
    follow_checkout "$sha"
    return 0
  fi

  log "ERROR: deploy: $app $sha is not healthy; going back to $live"
  compose logs --tail=80 "$svc" >&2 || true
  if has_image "$live" && start_tag "$live" && healthy; then
    log "deploy: rolled back; $app is live again at $live"
  else
    log "ERROR: deploy: $app $live does not come up either: check make logs S=$svc now"
  fi
  return 1
}
main "$@"; exit $?
