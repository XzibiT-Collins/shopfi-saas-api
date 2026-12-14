#!/bin/sh
# CICD-01: a GitHub Actions runner on this server that runs the deploy jobs (one runner per repo).
#   scripts/runner.sh install <owner/repo> <registration token>     (make runner-install REPO=... TOKEN=...)
#   scripts/runner.sh remove  <owner/repo> <removal token>          (make runner-remove REPO=... TOKEN=...)
#   scripts/runner.sh status                                        (make runner-status)
# Run as the deploy user (the one that owns this folder and is in the docker group); it asks for sudo.
#
# Least privilege: the runner runs as its own system user (RUNNER_USER, default ghrunner) that is NOT in the docker
# group and cannot read deploy/*.env. Its only extra right is one sudoers rule: run deploy/scripts/ci-deploy.sh as the
# deploy user. ci-deploy.sh accepts only "<app> <commit>", and deploy.sh only deploys commits on the production branch.
set -eu
cd "$(dirname "$0")/.."
. ./scripts/lib.sh

# Pinned runner release, checked against its published SHA-256 before anything is unpacked.
# To upgrade: gh api repos/actions/runner/releases/latest, then update the version and both digests here.
RUNNER_VERSION=2.339.0
RUNNER_SHA256_X64=f0838d46be1acab720e7d01fdb60ff7b3b5b6c763c3de9d045aadfcbbb4a1599
RUNNER_SHA256_ARM64=e129f0ffb318df105d5bfe077981e1e064fda500be5e9f115574f490d0e21429

RUNNER_USER=${RUNNER_USER:-ghrunner}
LABEL=${RUNNER_LABEL:-prod-deploy}
BASE=/opt/actions-runner
WRAPPER=/usr/local/bin/prod-deploy
STACK=$(env_get deploy.env STACK_NAME app)
SUDOERS=/etc/sudoers.d/$STACK-deploy
DEPLOY_USER=$(id -un)
ENTRY="$(pwd)/scripts/ci-deploy.sh"

check_repo() {
  printf '%s' "$1" | grep -Eqx '[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+' || die "runner: REPO must look like owner/name"
  [ -n "${2:-}" ] || die "runner: TOKEN is required (GitHub: repo Settings > Actions > Runners > New self-hosted runner)"
  dir="$BASE/$(printf '%s' "$1" | tr '/' '-')"
}

install_runner() {
  check_repo "$@"; repo=$1; token=$2
  [ "$DEPLOY_USER" != root ] || die "runner: run this as the deploy user, not root"
  id -nG | tr ' ' '\n' | grep -qx docker || die "runner: $DEPLOY_USER must be in the docker group (it runs the deploys)"
  case "$ENTRY" in *[!A-Za-z0-9_./-]*) die "runner: the path $ENTRY has characters sudoers cannot take; move the checkout" ;; esac
  case "$(uname -m)" in
    x86_64) arch=x64; sum=$RUNNER_SHA256_X64 ;;
    aarch64|arm64) arch=arm64; sum=$RUNNER_SHA256_ARM64 ;;
    *) die "runner: unsupported CPU $(uname -m)" ;;
  esac

  if ! id "$RUNNER_USER" > /dev/null 2>&1; then
    sudo useradd --system --create-home --home-dir "/var/lib/$RUNNER_USER" --shell /usr/sbin/nologin "$RUNNER_USER"
  fi
  if id -nG "$RUNNER_USER" | tr ' ' '\n' | grep -qx docker; then
    die "runner: $RUNNER_USER is in the docker group (that is root on this server); remove it: sudo gpasswd -d $RUNNER_USER docker"
  fi

  if sudo test -f "$dir/.runner"; then
    echo "runner for $repo is already configured in $dir (make runner-remove first to re-register)"
  else
    tgz=$(mktemp)
    trap 'rm -f "$tgz"' EXIT
    curl -fsSL -o "$tgz" "https://github.com/actions/runner/releases/download/v$RUNNER_VERSION/actions-runner-linux-$arch-$RUNNER_VERSION.tar.gz"
    echo "$sum  $tgz" | sha256sum -c --quiet - || die "runner: download does not match the pinned SHA-256; not installed"
    sudo install -d -o "$RUNNER_USER" -g "$RUNNER_USER" -m 750 "$BASE" "$dir"
    sudo tar -xzf "$tgz" -C "$dir"
    sudo chown -R "$RUNNER_USER:$RUNNER_USER" "$dir"
    sudo "$dir/bin/installdependencies.sh" > /dev/null
    sudo -u "$RUNNER_USER" sh -c 'cd "$1" && ./config.sh --unattended --replace --url "https://github.com/$2" --token "$3" --name "$4" --labels "$5" --work _work' \
      _ "$dir" "$repo" "$token" "$(hostname -s)-$(printf '%s' "$repo" | cut -d/ -f2)" "$LABEL"
    (cd "$dir" && sudo ./svc.sh install "$RUNNER_USER" && sudo ./svc.sh start)
  fi

  # the one command the runner may run, as the deploy user
  tmp=$(mktemp)
  printf '# CICD-01: the CI runner may run the deploy entrypoint as %s, nothing else.\n%s ALL=(%s) NOPASSWD: %s\n' \
    "$DEPLOY_USER" "$RUNNER_USER" "$DEPLOY_USER" "$ENTRY" > "$tmp"
  sudo visudo -cqf "$tmp" || { rm -f "$tmp"; die "runner: generated sudoers rule is invalid; nothing installed"; }
  sudo install -o root -g root -m 440 "$tmp" "$SUDOERS"; rm -f "$tmp"
  printf '#!/bin/sh\n# CICD-01: deploy entrypoint for the CI runner (see %s)\nexec sudo -n -u %s %s "$@"\n' "$SUDOERS" "$DEPLOY_USER" "$ENTRY" > "$tgz.w"
  sudo install -o root -g root -m 755 "$tgz.w" "$WRAPPER"; rm -f "$tgz.w"
  echo "runner for $repo is running as $RUNNER_USER with label '$LABEL'; it may only run: $WRAPPER <app> <commit>"
}

remove_runner() {
  check_repo "$@"; repo=$1; token=$2
  sudo test -d "$dir" || die "runner: no runner for $repo in $dir"
  (cd "$dir" && { sudo ./svc.sh stop || true; sudo ./svc.sh uninstall || true; })
  sudo -u "$RUNNER_USER" sh -c 'cd "$1" && ./config.sh remove --token "$2"' _ "$dir" "$token" \
    || echo "could not unregister on GitHub (token expired?); remove it under Settings > Actions > Runners"
  sudo rm -rf "$dir"
  if [ -z "$(sudo find "$BASE" -mindepth 1 -maxdepth 1 -type d 2>/dev/null)" ]; then
    sudo rm -f "$SUDOERS" "$WRAPPER"
    echo "last runner removed: deploy rule and $WRAPPER removed too"
  fi
}

status() {
  systemctl list-units 'actions.runner.*' --all --no-pager || true
  [ -f "$SUDOERS" ] && echo "deploy rule: $SUDOERS" || echo "deploy rule: not installed"
  for a in backend frontend; do echo "$a running: $(live_tag "$a")"; done
}

case "${1:-}" in
  install) shift; install_runner "$@" ;;
  remove) shift; remove_runner "$@" ;;
  status) status ;;
  *) echo "usage: $0 install|remove <owner/repo> <token> | status" >&2; exit 2 ;;
esac
