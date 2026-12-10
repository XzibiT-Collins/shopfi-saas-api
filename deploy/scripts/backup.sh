#!/bin/sh
# DEPLOY-01: dump the database, keep it locally, upload it (encrypted) to Google Drive, prune old copies.
# Run by `make backup` (and by the systemd timer from `make install`). Exit code != 0 on any failure, so the
# timer's status (`make backup-status`) shows a failed night.
set -eu
cd "$(dirname "$0")/.."
. ./scripts/lib.sh

load_env
mkdir -p -m 700 "$BACKUP_DIR"
chmod 700 "$BACKUP_DIR"
lock
file=""
# any failure (set -e included) leaves an ERROR line in backup.log and no half-written dump
trap 'rc=$?; [ -n "$file" ] && rm -f "$file.part"; [ $rc -eq 0 ] || log "ERROR: backup failed (exit $rc)"' EXIT
stamp=$(date -u +%Y%m%dT%H%M%SZ)
file="$BACKUP_DIR/${DB_NAME}-${stamp}.dump"

log "backup: dumping database ${DB_NAME}"
# custom format: compressed, all schemas (master + every store's schema), restorable table by table
compose exec -T postgres pg_dump -Fc -U "$DB_USER" -d "$DB_NAME" > "$file.part"
[ -s "$file.part" ] || die "backup: the dump is empty"
compose exec -T postgres pg_restore --list < "$file.part" > /dev/null || die "backup: the dump does not read back"
mv "$file.part" "$file"
chmod 600 "$file"
log "backup: wrote $file ($(du -h "$file" | cut -f1))"

if [ -f rclone/rclone.conf ]; then
  log "backup: uploading to ${BACKUP_REMOTE_NAME}: (encrypted, Google Drive folder ${BACKUP_FOLDER})"
  rclone copy "/data/$(basename "$file")" "${BACKUP_REMOTE_NAME}:" --retries 5
  # straight delete, not the Drive trash (trashed files still count against the quota)
  rclone delete "${BACKUP_REMOTE_NAME}:" --min-age "${KEEP_REMOTE_DAYS}d" --drive-use-trash=false
  log "backup: uploaded; Drive copies older than ${KEEP_REMOTE_DAYS} days removed"
else
  log "backup: WARNING Google Drive is not set up (make gdrive-setup); the backup is local only"
fi

find "$BACKUP_DIR" -name "${DB_NAME}-*.dump" -type f -mtime "+${KEEP_LOCAL_DAYS}" -delete
log "backup: done (local copies older than ${KEEP_LOCAL_DAYS} days removed)"
