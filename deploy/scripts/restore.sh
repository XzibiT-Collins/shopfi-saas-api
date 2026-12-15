#!/bin/sh
# DEPLOY-01: restore the database from a dump. usage: scripts/restore.sh <file in the backup folder | Drive file name>
# The current database is dumped first (safety copy), the API is stopped, the database is recreated from the dump,
# then the API starts again.
set -eu
cd "$(dirname "$0")/.."
. ./scripts/lib.sh
load_env
mkdir -p -m 700 "$BACKUP_DIR"
# no deploy or rollback while the database is replaced (CICD-01)
exec 8>"$BACKUP_DIR/.deploy.lock"
flock -w "${LOCK_WAIT:-0}" 8 || die "restore: a deploy or rollback is running; try again when it has finished"
lock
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

safety=""
dbs=$(compose exec -T postgres psql -U "$DB_USER" -d postgres -Atqc "select datname from pg_database") \
  || die "restore: cannot reach the database server; nothing was changed"
if printf '%s\n' "$dbs" | grep -qx "$DB_NAME"; then
  safety="$BACKUP_DIR/${DB_NAME}-before-restore-$(date -u +%Y%m%dT%H%M%SZ).dump"
  log "restore: safety copy of the current database -> $safety"
  compose exec -T postgres pg_dump -Fc -U "$DB_USER" -d "$DB_NAME" > "$safety" || { rm -f "$safety"; die "restore: could not take the safety copy; nothing was changed"; }
else
  log "restore: database $DB_NAME does not exist (an earlier restore failed?): restoring without a safety copy"
fi
trap 'rc=$?; [ $rc -eq 0 ] || log "ERROR: restore FAILED (exit $rc). The API and web may be stopped and the database incomplete. ${safety:+Go back with: make restore FILE=$(basename "$safety"). }Then make up."' EXIT

log "restore: stopping the API and frontend"
compose stop frontend backend
compose exec -T postgres dropdb -U "$DB_USER" --if-exists --force "$DB_NAME"
compose exec -T postgres createdb -U "$DB_USER" "$DB_NAME"
log "restore: loading $name"
compose exec -T postgres pg_restore -U "$DB_USER" -d "$DB_NAME" --no-owner --exit-on-error < "$BACKUP_DIR/$name"
# cached entitlements, sessions and codes belong to the old data
compose exec -T redis sh -c 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli FLUSHALL' > /dev/null
compose start backend frontend
log "restore: done from $name${safety:+ (previous database kept in $safety)}"
