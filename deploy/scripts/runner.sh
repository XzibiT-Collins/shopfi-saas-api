#!/bin/sh
# CICD-01: a GitHub Actions runner on this server that runs the deploy jobs (one runner, and one user, per repo).
#   scripts/runner.sh install <owner/repo> <registration token>     (make runner-install REPO=... TOKEN=...)
#   scripts/runner.sh remove  <owner/repo> <removal token>          (make runner-remove REPO=... TOKEN=...)
#   scripts/runner.sh status                                        (make runner-status)
# Run as the deploy user (the one that owns this folder and is in the docker group); it asks for sudo.
#
# Least privilege (see README, CI/CD):
#  - each repo's runner runs as its own system user, ghrunner-<repo>, NOT in the docker group, and must not be able to
#    read either checkout or deploy/*.env (install refuses otherwise);
#  - the runner's files are root-owned: its user can create files in the runner folder (config writes .runner,
#    .credentials*, .env, .path there) and write _work and _diag, but cannot change or replace any file root or systemd
#    runs. Root never runs anything from the runner folder except the unpacked, root-owned dependency installer;
#  - the runner never updates itself (--disableupdate): upgrade by changing the pinned version below and re-running
#    install, which reinstalls the files and keeps the registration;
#  - its only extra right is one sudoers rule: run deploy/scripts/ci-deploy.sh as the deploy user, which deploys only
#    the newest commit of the production branch.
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

tmpfiles=""; keepdir=""
cleanup() { for f in $tmpfiles; do rm -f "$f"; done; [ -z "$keepdir" ] || sudo rm -rf "$keepdir"; }
trap cleanup EXIT
newtmp() { t=$(mktemp); tmpfiles="$tmpfiles $t"; printf '%s' "$t"; }

names() { # owner/repo -> dir, user, unit, sudoers file, marker
  printf '%s' "$1" | grep -Eqx '[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+' || die "runner: REPO must look like owner/name"
  key=$(printf '%s' "$1" | tr '/' '-')
  slug=$(printf '%s' "${1#*/}" | tr 'A-Z' 'a-z' | tr -c 'a-z0-9-' '-' | cut -c1-22)
  ruser="ghrunner-$slug"
  dir="$BASE/$key"
  unit="actions.runner.$key.service"
  sudoers="$SUDOERS_DIR/$STACK-deploy-$slug"
  marker="$BASE/.$key.installed"
}

checkouts() { # the two checkouts and a file each one always has
  printf '%s\n' "$(cd .. && pwd)/pom.xml"
  f=$(env_get deploy.env FRONTEND_DIR ../../frontend)
  printf '%s\n' "$(cd "$f" 2> /dev/null && pwd || echo "$f")/package.json"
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

  # 1. the repo's own user, never in the docker group, unable to read the checkouts
  if ! id "$ruser" > /dev/null 2>&1; then
    sudo useradd --system --user-group --create-home --home-dir "/var/lib/$ruser" --shell /usr/sbin/nologin "$ruser"
  fi
  if id -nG "$ruser" | tr ' ' '\n' | grep -qx docker; then
    die "runner: $ruser is in the docker group (that is root on this server); remove it: sudo gpasswd -d $ruser docker"
  fi
  for f in $(checkouts); do
    if sudo -u "$ruser" test -r "$f"; then
      die "runner: $ruser can read $f. The runner of one repo must not read the code or settings of the other. Make the checkouts private to $DEPLOY_USER, e.g.: chmod 700 $(dirname "$(dirname "$f")") (the folder holding both checkouts) or chmod -R o-rwx on each checkout; then run this again"
    fi
  done

  # 2. runner files: unpacked by root into a fresh root-owned folder (also repairs a half-finished install or upgrades)
  if [ "$(sudo cat "$marker" 2> /dev/null || true)" != "$RUNNER_VERSION" ]; then
    tgz=$(newtmp)
    curl -fsSL -o "$tgz" "https://github.com/actions/runner/releases/download/v$RUNNER_VERSION/actions-runner-linux-$arch-$RUNNER_VERSION.tar.gz"
    echo "$sum  $tgz" | sha256sum -c --quiet - || die "runner: download does not match the pinned SHA-256; not installed"
    sudo install -d -o root -g root -m 755 "$BASE"
    keepdir=$(sudo mktemp -d)        # root-only (700): holds the runner's credentials during a reinstall
    if sudo test -s "$dir/.runner" && ! sudo test -L "$dir/.runner"; then
      # upgrade/repair of a registered runner: keep its registration (regular files only, never links)
      for f in .runner .credentials .credentials_rsaparams; do
        if sudo test -f "$dir/$f" && ! sudo test -L "$dir/$f"; then sudo cp "$dir/$f" "$keepdir/$f"; fi
      done
    fi
    sudo systemctl stop "$unit" 2> /dev/null || true
    sudo rm -rf "$dir" "$marker"       # rm never follows links
    sudo install -d -o root -g "$ruser" -m 1770 "$dir"
    sudo tar -xzf "$tgz" -C "$dir" --no-same-owner      # root-owned, modes as published
    # nothing unpacked may be writable by anyone but root (find does not follow links)
    sudo find "$dir" -mindepth 1 ! -type l -exec chmod go-w {} +
    sudo "$dir/bin/installdependencies.sh" > /dev/null
    sudo install -d -o "$ruser" -g "$ruser" -m 750 "$dir/_work" "$dir/_diag"
    for f in .runner .credentials .credentials_rsaparams; do
      if sudo test -f "$keepdir/$f"; then sudo install -o "$ruser" -g "$ruser" -m 600 "$keepdir/$f" "$dir/$f"; fi
    done
    printf '%s\n' "$RUNNER_VERSION" | sudo tee "$marker" > /dev/null
  fi

  # 3. register (skipped when already registered)
  if sudo test -s "$dir/.runner" && ! sudo test -L "$dir/.runner"; then
    echo "runner for $repo is already registered (make runner-remove first to register it again)"
  else
    sudo -u "$ruser" sh -c 'cd "$1" && ./config.sh --unattended --replace --disableupdate --url "https://github.com/$2" --token "$3" --name "$4" --labels "$5" --work _work' \
      _ "$dir" "$repo" "$token" "$(hostname -s)-$slug" "$LABEL"
  fi

  # 4. systemd unit, root-owned, written here (svc.sh is never used)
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
  sudo install -o root -g root -m 644 "$u" "$UNIT_DIR/$unit"
  sudo systemctl daemon-reload
  sudo systemctl enable "$unit"
  sudo systemctl restart "$unit"

  # 5. the one command this runner may run, as the deploy user, and the wrapper the workflows call
  s=$(newtmp)
  printf '# CICD-01: the runner of %s may run the deploy entrypoint as %s, nothing else.\n%s ALL=(%s) NOPASSWD: %s\n' \
    "$repo" "$DEPLOY_USER" "$ruser" "$DEPLOY_USER" "$ENTRY" > "$s"
  sudo visudo -cqf "$s" || die "runner: generated sudoers rule is invalid; nothing installed"
  sudo install -o root -g root -m 440 "$s" "$sudoers"
  w=$(newtmp)
  printf '#!/bin/sh\n# CICD-01: deploy entrypoint for the CI runners (see %s/%s-deploy-*)\nexec sudo -n -u %s %s "$@"\n' \
    "$SUDOERS_DIR" "$STACK" "$DEPLOY_USER" "$ENTRY" > "$w"
  sudo install -o root -g root -m 755 "$w" "$WRAPPER"
  echo "runner for $repo runs as $ruser with label '$LABEL'; the only command it may run: $WRAPPER <app> <commit>"
}

remove_runner() {
  names "$1"; repo=$1; token=${2:-}
  [ -n "$token" ] || die "runner: TOKEN is required (repo Settings > Actions > Runners > the runner > Remove)"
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
