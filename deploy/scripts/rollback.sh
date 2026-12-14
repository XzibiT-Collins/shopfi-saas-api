#!/bin/sh
# CICD-01: go back one release of an app, using the image already on the server (nothing is rebuilt).
# usage: scripts/rollback.sh backend|frontend          (make rollback APP=backend)
# The API keeps any database migration the newer version applied; restore a backup if the older one cannot use it.
main() {
  set -eu
  cd "$(dirname "$0")/.."
  . ./scripts/lib.sh
  . ./scripts/release.sh
  load_env
  release_init "${1:-}"
  mkdir -p -m 700 "$BACKUP_DIR"
  exec 8>"$BACKUP_DIR/.deploy.lock"
  flock -w 1800 8 || die "rollback: a deploy is still running"

  live=$(sed -n 1p ".state/$app" 2>/dev/null || true)
  prev=$(sed -n 2p ".state/$app" 2>/dev/null || true)
  [ -n "$prev" ] || die "rollback: no earlier release of $app recorded"
  has_image "$prev" || die "rollback: image $img:$prev is gone; deploy it again with make deploy APP=$app SHA=$prev"

  log "rollback: $app $live -> $prev"
  if start_tag "$prev" && healthy; then
    # drop the abandoned release from the history (its image goes with the next prune)
    sed 1d ".state/$app" > ".state/$app.new" && mv ".state/$app.new" ".state/$app"
    log "rollback: $app $prev is live"
    follow_checkout "$prev"
    return 0
  fi
  log "ERROR: rollback: $app $prev is not healthy; starting $live again"
  start_tag "$live" && healthy && log "rollback: $app is back at $live" \
    || log "ERROR: rollback: $app $live does not come up either: check make logs S=$svc now"
  return 1
}
main "$@"; exit $?
