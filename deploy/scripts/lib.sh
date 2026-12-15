# DEPLOY-01: shared helpers for the deploy scripts (sourced, not run).
umask 077   # dumps, logs and downloads are readable by this user only
ENV_FILES="--env-file deploy.env --env-file backend.env --env-file frontend.env"

log() { mkdir -p -m 700 "${BACKUP_DIR:-backups}"; printf '%s %s\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "$*" | tee -a "${BACKUP_DIR:-backups}/backup.log" >&2 || true; }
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
  case "$BACKUP_DIR" in /*) ;; *) BACKUP_DIR="$(pwd)/$BACKUP_DIR";; esac
  BACKUP_FOLDER=$(env_get deploy.env BACKUP_FOLDER app-backups)
  BACKUP_REMOTE_NAME=backup
  KEEP_LOCAL_DAYS=$(env_get deploy.env KEEP_LOCAL_DAYS 7)
  KEEP_REMOTE_DAYS=$(env_get deploy.env KEEP_REMOTE_DAYS 30)
  [ -n "$DB_NAME" ] && [ -n "$DB_USER" ] || { echo "DB_NAME and DB_USER must be set in deploy/backend.env" >&2; exit 1; }
  STACK_NAME=$(stack_name); KEEP_RELEASES=$(keep_releases)
}

# STACK_NAME names images, containers, the backup timer and the sudoers file: lower-case letters, digits, - and _ only.
stack_name() {
  s=$(env_get deploy.env STACK_NAME app)
  printf '%s' "$s" | grep -Eqx '[a-z0-9_-]+' || { echo "STACK_NAME in deploy.env must be [a-z0-9_-]+ (got '$s')" >&2; exit 1; }
  printf '%s' "$s"
}
# A whole number between 1 and max: setting name, value, max
int_setting() {
  printf '%s' "$2" | grep -Eqx '[1-9][0-9]{0,5}' && [ "$2" -le "$3" ] \
    || { echo "$1 in deploy.env must be a whole number from 1 to $3 (got '$2')" >&2; exit 1; }
  printf '%s' "$2"
}
# Health check of a new version: HEALTH_TRIES x HEALTH_INTERVAL seconds at most (bounded: a deploy holds the lock)
health_tries() { int_setting HEALTH_TRIES "${HEALTH_TRIES:-$(env_get deploy.env HEALTH_TRIES 60)}" 120; }
health_interval() { int_setting HEALTH_INTERVAL "${HEALTH_INTERVAL:-$(env_get deploy.env HEALTH_INTERVAL 5)}" 60; }
# How many releases (images) per app to keep: an integer >= 1 (0 would prune the running image's history).
keep_releases() {
  k=$(env_get deploy.env KEEP_RELEASES 3)
  printf '%s' "$k" | grep -Eqx '[1-9][0-9]*' || { echo "KEEP_RELEASES in deploy.env must be a whole number >= 1 (got '$k')" >&2; exit 1; }
  printf '%s' "$k"
}

# CICD-01: the image each app runs is <stack>-<app>:<tag>; the tag is the commit recorded in .state/<app> by deploy.sh
# ("latest", built from the checkout, until the first deploy). Values already in the environment win (deploy.sh sets
# them to build or start a given commit).
live_tag() { t=$(sed -n 1p ".state/$1" 2>/dev/null || true); printf '%s' "${t:-latest}"; }

compose() {
  BACKEND_TAG=${BACKEND_TAG:-$(live_tag backend)} FRONTEND_TAG=${FRONTEND_TAG:-$(live_tag frontend)} \
    docker compose $ENV_FILES -f docker-compose.yml "$@"
}

# rclone in a container: its config (Google Drive token + the encrypted "backup" remote) lives in deploy/rclone/,
# the local backup folder is mounted at /data.
rclone() {
  mkdir -p -m 700 "$BACKUP_DIR"
  docker run --rm -i --user "$(id -u):$(id -g)" \
    -v "$(pwd)/rclone:/config/rclone" -v "$BACKUP_DIR:/data" \
    rclone/rclone:latest "$@"
}

# One backup or restore at a time (the nightly timer and a manual run must not overlap).
lock() {
  exec 9>"$BACKUP_DIR/.lock"
  flock -w "${LOCK_WAIT:-0}" 9 || die "another backup or restore is running"
}
