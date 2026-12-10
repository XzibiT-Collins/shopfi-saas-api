# DEPLOY-01: shared helpers for the deploy scripts (sourced, not run).
ENV_FILES="--env-file deploy.env --env-file backend.env --env-file frontend.env"

log() { mkdir -p "${BACKUP_DIR:-backups}"; printf '%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" | tee -a "${BACKUP_DIR:-backups}/backup.log" >&2; }
die() { log "ERROR: $*"; exit 1; }

# Values the scripts need, read from the env files without executing them.
env_get() { # file key [default]
  v=$(grep -E "^$2=" "$1" 2>/dev/null | tail -1 | cut -d= -f2- | sed -e 's/^"//' -e 's/"$//' -e "s/^'//" -e "s/'$//")
  printf '%s' "${v:-${3:-}}"
}

load_env() {
  for f in deploy.env backend.env frontend.env; do [ -f "$f" ] || { echo "missing deploy/$f: run make init" >&2; exit 1; }; done
  DB_NAME=$(env_get backend.env DB_NAME); DB_USER=$(env_get backend.env DB_USER)
  BACKUP_DIR=$(env_get deploy.env BACKUP_DIR "$(pwd)/backups")
  BACKUP_FOLDER=$(env_get deploy.env BACKUP_FOLDER app-backups)
  BACKUP_REMOTE_NAME=backup
  KEEP_LOCAL_DAYS=$(env_get deploy.env KEEP_LOCAL_DAYS 7)
  KEEP_REMOTE_DAYS=$(env_get deploy.env KEEP_REMOTE_DAYS 30)
  [ -n "$DB_NAME" ] && [ -n "$DB_USER" ] || { echo "DB_NAME and DB_USER must be set in deploy/backend.env" >&2; exit 1; }
}

compose() { docker compose $ENV_FILES -f docker-compose.yml "$@"; }

# rclone in a container: its config (Google Drive token + the encrypted "backup" remote) lives in deploy/rclone/,
# the local backup folder is mounted at /data.
rclone() {
  docker run --rm -i --user "$(id -u):$(id -g)" \
    -v "$(pwd)/rclone:/config/rclone" -v "$BACKUP_DIR:/data" \
    rclone/rclone:latest "$@"
}
