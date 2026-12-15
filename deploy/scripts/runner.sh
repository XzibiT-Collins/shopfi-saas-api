#!/bin/sh
# CICD-01: a GitHub Actions runner on this server that runs the deploy jobs (one runner, and one user, per repo).
#   scripts/runner.sh install <owner/repo> <registration token>     (make runner-install REPO=... TOKEN=...)
#   scripts/runner.sh remove  <owner/repo> <removal token>          (make runner-remove REPO=... TOKEN=...)
#   scripts/runner.sh status                                        (make runner-status)
# Run as the deploy user (the one that owns this folder and is in the docker group); it asks for sudo.
#
# Least privilege (see README, CI/CD):
#  - each repo's runner runs as its own system user (ghrunner-<repo>-<hash>), NOT in the docker group, and must not be
#    able to read either checkout (install refuses otherwise);
#  - the runner's files are unpacked by root into a root-only staging folder, made read-only for everyone else, and
#    only then moved into place; the runner user can then create files in the top folder (config writes .runner,
#    .credentials*, .env, .path there) and write _work and _diag, but cannot change or replace anything root or
#    systemd runs. Root runs nothing from the runner folder except the dependency installer, in the staging folder;
#  - root never copies a file the runner user controls: the registration kept across a reinstall is read AS the
#    runner user;
#  - the runner never updates itself (--disableupdate): upgrade by changing the pinned version below and re-running
#    install, which reinstalls the files and keeps the registration;
#  - its only extra right is one sudoers rule: run deploy/scripts/ci-deploy.sh as the deploy user, which deploys only
#    the newest commit of the production branch, in the deploy user's own systemd instance (outside the runner's
#    service, so a runner restart cannot cut a deploy);
#  - install and remove wait for a running deploy (the deploy lock) before they stop or restart a runner.
set -eu
cd "$(dirname "$0")/.."
. ./scripts/lib.sh

# Pinned runner release, checked against its published SHA-256 before anything is unpacked.
# To upgrade: gh api repos/actions/runner/releases/latest, update the version and both digests, re-run install.
RUNNER_VERSION=2.339.0
RUNNER_SHA256_X64=f0838d46be1acab720e7d01fdb60ff7b3b5b6c763c3de9d045aadfcbbb4a1599
RUNNER_SHA256_ARM64=e129f0ffb318df105d5bfe077981e1e064fda500be5e9f115574f490d0e21429

LABEL=prod-deploy
BASE=/opt/actions-runner
UNIT_DIR=/etc/systemd/system
SUDOERS_DIR=/etc/sudoers.d
WRAPPER=/usr/local/bin/prod-deploy
STACK=$(stack_name)
DEPLOY_USER=$(id -un)
ENTRY="$(pwd)/scripts/ci-deploy.sh"

tmpfiles=""; rootdirs=""
cleanup() {
  for f in $tmpfiles; do rm -f "$f"; done
  for d in $rootdirs; do sudo rm -rf "$d"; done
}
trap cleanup EXIT
newtmp() { t=$(mktemp); tmpfiles="$tmpfiles $t"; printf '%s' "$t"; }

names() { # owner/repo -> dir, user, unit, sudoers file, marker
  printf '%s' "$1" | grep -Eqx '[A-Za-z0-9-]+/[A-Za-z0-9_.-]+' || die "runner: REPO must look like owner/name"
  owner=${1%%/*}; name=${1#*/}
  # GitHub owner names have no "_", so owner__name cannot collide
  key=$(printf '%s__%s' "$owner" "$name" | tr 'A-Z' 'a-z')   # GitHub names are case-insensitive
  hash=$(printf '%s' "$1" | tr 'A-Z' 'a-z' | sha256sum | cut -c1-6)
  slug=$(printf '%s' "$name" | tr 'A-Z' 'a-z' | tr -c 'a-z0-9-' '-' | cut -c1-12 | sed 's/-*$//')
  ruser="ghrunner-${slug:-repo}-$hash"
  [ "${#ruser}" -le 32 ] || die "runner: user name $ruser is too long"
  printf '%s' "$ruser" | grep -Eqx '[a-z][a-z0-9-]*' || die "runner: bad user name $ruser"
  dir="$BASE/$key"
  unit="actions.runner.$key.service"
  sudoers="$SUDOERS_DIR/$STACK-deploy-${slug:-repo}-$hash"
  marker="$BASE/.$key.installed"
}

# The folder holding each checkout and a file it always has. Fails if a checkout is not where deploy.env says.
checkouts() {
  b=$(cd .. && pwd) || die "runner: API checkout not found"
  f=$(env_get deploy.env FRONTEND_DIR ../../frontend)
  w=$(cd "$f" 2> /dev/null && pwd) || die "runner: web checkout $f (FRONTEND_DIR) not found"
  case "$b$w" in *[[:space:]]*) die "runner: checkout paths must not contain spaces" ;; esac
  [ -f "$b/pom.xml" ] || die "runner: $b/pom.xml not found; is this the API checkout?"
  [ -f "$w/package.json" ] || die "runner: $w/package.json not found; is FRONTEND_DIR the web checkout?"
  printf '%s %s\n' "$b" pom.xml "$w" package.json
}

# Hold the deploy lock (waiting for a running deploy) before stopping or restarting a runner.
deploy_lock() {
  load_env
  mkdir -p -m 700 "$BACKUP_DIR"
  exec 8>"$BACKUP_DIR/.deploy.lock"
  log "runner: waiting for any running deploy to finish"
  flock -w 3600 8 || die "runner: a deploy has been running for an hour; try again later"
}

install_runner() {
  names "$1"; repo=$1; token=${2:-}
  [ -n "$token" ] || die "runner: TOKEN is required (GitHub: repo Settings > Actions > Runners > New self-hosted runner)"
  [ "$DEPLOY_USER" != root ] || die "runner: run this as the deploy user, not root"
  id -nG | tr ' ' '\n' | grep -qx docker || die "runner: $DEPLOY_USER must be in the docker group (it runs the deploys)"
  case "$ENTRY" in *[!A-Za-z0-9_./-]*) die "runner: the path $ENTRY has characters sudoers cannot take; move the checkout" ;; esac
  case "$(uname -m)" in
    x86_64) arch=x64; sum=$RUNNER_SHA256_X64 ;;
    aarch64|arm64) arch=arm64; sum=$RUNNER_SHA256_ARM64 ;;
    *) die "runner: unsupported CPU $(uname -m)" ;;
  esac
  co=$(checkouts)

  # 1. the repo's own user, never in the docker group, unable to read the checkouts (fails closed)
  if ! id "$ruser" > /dev/null 2>&1; then
    sudo useradd --system --user-group --create-home --home-dir "/var/lib/$ruser" --shell /usr/sbin/nologin "$ruser"
  fi
  if id -nG "$ruser" | tr ' ' '\n' | grep -qx docker; then
    die "runner: $ruser is in the docker group (that is root on this server); remove it: sudo gpasswd -d $ruser docker"
  fi
  set -- $co
  while [ "$#" -ge 2 ]; do
    if sudo -u "$ruser" test -r "$1" || sudo -u "$ruser" test -x "$1" || sudo -u "$ruser" test -r "$1/$2"; then
      die "runner: $ruser can read $1. The runner of one repo must not read the code or settings of either. Make the checkouts private to $DEPLOY_USER, e.g.: chmod 700 $(dirname "$1") (the folder holding both checkouts) or chmod -R o-rwx $1; then run this again"
    fi
    shift 2
  done

  # deploys run in the deploy user's own systemd instance (ci-deploy.sh), which must outlive logins
  sudo loginctl enable-linger "$DEPLOY_USER"

  # from here on: no deploy may be running while a runner is stopped, restarted or reinstalled
  deploy_lock
  changed=""

  # 2. runner files (fresh install, upgrade or repair of a half-finished one)
  if [ "$(sudo cat "$marker" 2> /dev/null || true)" != "$RUNNER_VERSION" ]; then
    changed=1
    tgz=$(newtmp)
    curl -fsSL -o "$tgz" "https://github.com/actions/runner/releases/download/v$RUNNER_VERSION/actions-runner-linux-$arch-$RUNNER_VERSION.tar.gz"
    echo "$sum  $tgz" | sha256sum -c --quiet - || die "runner: download does not match the pinned SHA-256; not installed"
    sudo install -d -o root -g root -m 755 "$BASE"
    sudo systemctl stop "$unit" 2> /dev/null || true
    # root-only staging folder: nobody else can put anything in it before root has finished with it
    stage=$(sudo mktemp -d "$BASE/.stage.XXXXXX"); rootdirs="$rootdirs $stage"
    sudo tar -xzf "$tgz" -C "$stage" --no-same-owner
    sudo find "$stage" -mindepth 1 ! -type l -exec chmod go-w {} +
    sudo "$stage/bin/installdependencies.sh" > /dev/null
    sudo install -d -o "$ruser" -g "$ruser" -m 750 "$stage/_work" "$stage/_diag"
    # keep an existing registration: read AS the runner user (a link it planted gives it nothing it could not read),
    # each file at most 64 KiB and within RUNNER_READ_TIMEOUT seconds (a FIFO or /dev/zero must not hang or fill
    # anything). All three or none: anything odd and the runner is registered again (the token is required anyway).
    if sudo test -d "$dir"; then
      kept=""; odd=""
      for f in .runner .credentials .credentials_rsaparams; do
        k=$(newtmp)
        if sudo -u "$ruser" timeout "${RUNNER_READ_TIMEOUT:-10}" head -c 65537 -- "$dir/$f" > "$k" 2> /dev/null; then
          if [ "$(wc -c < "$k")" -gt 65536 ]; then odd="$odd $f (larger than 64 KiB)"
          elif [ -s "$k" ]; then kept="$kept $f:$k"
          else odd="$odd $f (empty)"; fi
        else
          odd="$odd $f (unreadable or timed out)"
        fi
      done
      if [ -n "$odd" ]; then
        log "runner: the old registration is not usable:$odd; dropping it, the runner is registered again"
      else
        for e in $kept; do sudo install -o "$ruser" -g "$ruser" -m 600 "${e#*:}" "$stage/${e%%:*}"; done
      fi
    fi
    # swap in: the old folder (and anything the runner user created in it) goes away whole
    if sudo test -e "$dir"; then
      old=$(sudo mktemp -d "$BASE/.old.XXXXXX"); rootdirs="$rootdirs $old"
      sudo mv "$dir" "$old/"
    fi
    sudo mv "$stage" "$dir"
    sudo chgrp "$ruser" "$dir"
    sudo chmod 1770 "$dir"
    printf '%s\n' "$RUNNER_VERSION" | sudo tee "$marker" > /dev/null
  fi

  # 3. register (skipped when already registered)
  if sudo test -s "$dir/.runner" && ! sudo test -L "$dir/.runner"; then
    echo "runner for $repo is already registered (make runner-remove first to register it again)"
  else
    changed=1
    sudo -u "$ruser" sh -c 'cd "$1" && ./config.sh --unattended --replace --disableupdate --url "https://github.com/$2" --token "$3" --name "$4" --labels "$5" --work _work' \
      _ "$dir" "$repo" "$token" "$(hostname -s)-${slug:-repo}" "$LABEL"
  fi

  # 4. systemd unit, root-owned, written here (svc.sh is never used); restarted only when something changed
  u=$(newtmp)
  cat > "$u" <<EOT
# CICD-01: GitHub Actions runner for $repo (written by deploy/scripts/runner.sh)
[Unit]
Description=GitHub Actions runner for $repo
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$ruser
Group=$ruser
WorkingDirectory=$dir
ExecStart=$dir/bin/runsvc.sh
KillMode=control-group
KillSignal=SIGTERM
TimeoutStopSec=5min
Restart=always
RestartSec=10

[Install]
WantedBy=multi-user.target
EOT
  if ! sudo cmp -s "$u" "$UNIT_DIR/$unit"; then
    changed=1
    sudo install -o root -g root -m 644 "$u" "$UNIT_DIR/$unit"
    sudo systemctl daemon-reload
  fi
  sudo systemctl enable "$unit"
  if [ -n "$changed" ]; then sudo systemctl restart "$unit"; else sudo systemctl start "$unit"; fi

  # 5. the one command this runner may run, as the deploy user, and the wrapper the workflows call
  s=$(newtmp)
  printf '# CICD-01: the runner of %s may run the deploy entrypoint as %s, nothing else.\n%s ALL=(%s) NOPASSWD: %s\n' \
    "$repo" "$DEPLOY_USER" "$ruser" "$DEPLOY_USER" "$ENTRY" > "$s"
  sudo visudo -cqf "$s" > /dev/null || die "runner: generated sudoers rule is invalid; nothing installed"
  sudo install -o root -g root -m 440 "$s" "$sudoers"
  w=$(newtmp)
  printf '#!/bin/sh\n# CICD-01: deploy entrypoint for the CI runners (see %s/%s-deploy-*)\nexec sudo -n -u %s %s "$@"\n' \
    "$SUDOERS_DIR" "$STACK" "$DEPLOY_USER" "$ENTRY" > "$w"
  sudo install -o root -g root -m 755 "$w" "$WRAPPER"
  echo "runner for $repo runs as $ruser with label '$LABEL'${changed:+ (restarted)}; the only command it may run: $WRAPPER <app> <commit>"
}

remove_runner() {
  names "$1"; repo=$1; token=${2:-}
  [ -n "$token" ] || die "runner: TOKEN is required (repo Settings > Actions > Runners > the runner > Remove)"
  deploy_lock
  sudo systemctl disable --now "$unit" 2> /dev/null || true
  sudo rm -f "$UNIT_DIR/$unit"
  sudo systemctl daemon-reload
  if sudo test -s "$dir/.runner"; then
    sudo -u "$ruser" sh -c 'cd "$1" && ./config.sh remove --token "$2"' _ "$dir" "$token" \
      || echo "could not unregister on GitHub (token expired?); remove it under Settings > Actions > Runners"
  fi
  sudo rm -rf "$dir" "$marker" "$sudoers"
  if id "$ruser" > /dev/null 2>&1; then sudo userdel -r "$ruser" 2> /dev/null || sudo userdel "$ruser" || true; fi
  if [ -z "$(sudo find "$SUDOERS_DIR" -maxdepth 1 -name "$STACK-deploy-*" 2> /dev/null)" ]; then
    sudo rm -f "$WRAPPER"
    echo "last runner removed: $WRAPPER removed too"
  fi
}

status() {
  systemctl list-units 'actions.runner.*' --all --no-pager || true
  found=""
  for f in $(sudo find "$SUDOERS_DIR" -maxdepth 1 -name "$STACK-deploy-*" 2> /dev/null); do
    sudo test -f "$f" && { echo "deploy rule: $f"; found=1; }
  done
  [ -n "$found" ] || echo "deploy rule: none installed"
  sudo test -f "$WRAPPER" && echo "wrapper: $WRAPPER" || echo "wrapper: not installed"
  for a in backend frontend; do echo "$a running: $(live_tag "$a")"; done
}

case "${1:-}" in
  install) shift; [ "$#" -ge 1 ] || die "usage: $0 install <owner/repo> <token>"; install_runner "$@" ;;
  remove) shift; [ "$#" -ge 1 ] || die "usage: $0 remove <owner/repo> <token>"; remove_runner "$@" ;;
  status) status ;;
  *) echo "usage: $0 install|remove <owner/repo> <token> | status" >&2; exit 2 ;;
esac
