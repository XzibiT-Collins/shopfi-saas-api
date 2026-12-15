#!/bin/sh
# CICD-01: the ONLY command the CI runner may run. The runner's user has no Docker access; one sudoers rule (written by
# make runner-install) lets it run this file, and nothing else, as the deploy user:
#     /usr/local/bin/prod-deploy backend|frontend <commit sha>   ->   sudo -u <deploy user> <this file> <app> <sha>
# It accepts exactly an app name and a full commit id and hands them to deploy.sh with DEPLOY_REQUIRE_TIP=1: only the
# newest commit of the production branch is deployed (a stale re-run or an older release is refused). So whatever a
# workflow runs on the runner, it can at most redeploy what production already points at.
set -eu
if [ "$#" -ne 2 ]; then echo "refused: expected <backend|frontend> <commit sha>" >&2; exit 2; fi
case "$1" in backend|frontend) ;; *) echo "refused: unknown app" >&2; exit 2 ;; esac
case "$2" in *[!0-9a-f]*|'') echo "refused: not a commit id" >&2; exit 2 ;; esac
[ "${#2}" -eq 40 ] || { echo "refused: not a full commit id" >&2; exit 2; }
app=$1; sha=$2

# sudo already resets the environment; set the rest from the deploy user's account, not from the caller
PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
HOME=$(getent passwd "$(id -un)" | cut -d: -f6)
export PATH HOME
umask 077
dir=$(cd "$(dirname "$0")/.." && pwd)
. "$dir/scripts/lib.sh"
logdir=$(cd "$dir" && env_get deploy.env BACKUP_DIR "$dir/backups")
case "$logdir" in /*) ;; *) logdir="$dir/$logdir";; esac
mkdir -p -m 700 "$logdir/deploys"
out="$logdir/deploys/$(date -u +%Y%m%dT%H%M%SZ)-$app-$(printf '%.12s' "$sha").log"
: > "$out"

# The deploy runs in the deploy user's own systemd instance (systemd-run --user; make runner-install enables
# lingering so it always exists), outside the runner's service: neither a cancelled CI job nor a stop or restart of the
# runner can cut it half-way. This process only streams its log. Without a user instance it falls back to its own
# session (setsid): that survives a cancelled job, but not a runner stop.
# The deploy gets exactly this environment (env -i), nothing from the caller or the user manager (BACKEND_TAG,
# FRONTEND_TAG, HEALTH_*, DOCKER_HOST, GIT_* there must not change what is deployed or where).
run='DEPLOY_REQUIRE_TIP=1 "$0" "$1" "$2" >> "$3" 2>&1; echo $? > "$3.rc"'
unset DBUS_SESSION_BUS_ADDRESS
XDG_RUNTIME_DIR="/run/user/$(id -u)"; export XDG_RUNTIME_DIR
dunit="deploy-$app-$(printf '%.12s' "$sha")-$(date -u +%s)-$$"
if [ -S "$XDG_RUNTIME_DIR/systemd/private" ] && systemd-run --user --quiet --collect --unit="$dunit" \
     /usr/bin/env -i "PATH=$PATH" "HOME=$HOME" LANG=C.UTF-8 /bin/sh -c "$run" "$dir/scripts/deploy.sh" "$app" "$sha" "$out" 2> /dev/null; then
  alive() { systemctl --user is-active --quiet "$dunit"; }
else
  echo "WARNING: no systemd user instance for $(id -un) (make runner-install enables it): a runner restart would stop this deploy" >> "$out"
  setsid -w /usr/bin/env -i "PATH=$PATH" "HOME=$HOME" LANG=C.UTF-8 /bin/sh -c "$run" "$dir/scripts/deploy.sh" "$app" "$sha" "$out" < /dev/null > /dev/null 2>&1 &
  dpid=$!
  alive() { kill -0 "$dpid" 2> /dev/null; }
fi
# the log streamer ends with this script, however it ends (--pid), and is stopped when the deploy has finished
tail -n +1 -f --pid="$$" "$out" &
tpid=$!
trap 'kill "$tpid" 2> /dev/null || true' EXIT
trap 'exit 1' HUP INT TERM
# (sleep in the background + wait: a TERM/INT/HUP is handled at once, not after the sleep)
while [ ! -s "$out.rc" ] && alive; do sleep 2 & wait $! || true; done
sleep 1   # let the streamer print the last lines
kill "$tpid" 2> /dev/null || true
wait "$tpid" 2> /dev/null || true
rc=$(cat "$out.rc" 2> /dev/null || echo 1)
rm -f "$out.rc"
# keep the newest 100 deploy logs
ls -1t "$logdir/deploys" | tail -n +101 | while read -r f; do rm -f "$logdir/deploys/$f"; done
exit "${rc:-1}"
