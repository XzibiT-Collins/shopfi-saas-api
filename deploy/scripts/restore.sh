#!/bin/sh
# DEPLOY-01: restore the database from a dump. usage: scripts/restore.sh <file in the backup folder | Drive file name>
# The current database is dumped first (safety copy), the API is stopped, the database is recreated from the dump,
# then the API starts again.
set -eu
cd "$(dirname "$0")/.."
. ./scripts/lib.sh
load_env
name=${1:?usage: make restore FILE=<name>.dump}
name=$(basename "$name")
mkdir -p "$BACKUP_DIR"
if [ ! -f "$BACKUP_DIR/$name" ]; then
  [ -f rclone/rclone.conf ] || die "restore: $name is not in $BACKUP_DIR and Google Drive is not set up"
  log "restore: downloading $name from Google Drive"
  rclone copy "${BACKUP_REMOTE_NAME}:$name" /data/
fi
[ -s "$BACKUP_DIR/$name" ] || die "restore: $BACKUP_DIR/$name not found"
compose exec -T postgres pg_restore --list < "$BACKUP_DIR/$name" > /dev/null || die "restore: $name is not a valid dump"

safety="$BACKUP_DIR/${DB_NAME}-before-restore-$(date -u +%Y%m%dT%H%M%SZ).dump"
log "restore: safety copy of the current database -> $safety"
compose exec -T postgres pg_dump -Fc -U "$DB_USER" -d "$DB_NAME" > "$safety"
chmod 600 "$safety"
trap '[ $? -eq 0 ] || log "restore: FAILED. The API and web are stopped and the database may be incomplete: run make restore FILE=$(basename "$safety") to go back, or make up after fixing the cause"' EXIT

log "restore: stopping the API and frontend"
compose stop frontend backend
compose exec -T postgres dropdb -U "$DB_USER" --if-exists --force "$DB_NAME"
compose exec -T postgres createdb -U "$DB_USER" "$DB_NAME"
log "restore: loading $name"
compose exec -T postgres pg_restore -U "$DB_USER" -d "$DB_NAME" --no-owner --exit-on-error < "$BACKUP_DIR/$name"
compose start backend frontend
log "restore: done from $name (previous database kept in $safety)"
