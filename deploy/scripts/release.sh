# CICD-01: helpers for deploy.sh and rollback.sh (sourced after lib.sh, from the deploy/ folder).
#
# Every deployed version of an app is a Docker image tagged with its commit: <STACK_NAME>-backend:<sha>.
# .state/<app> lists the deployed commits, newest first; the first line is the one running. `make up`, `make restart`
# and the containers' own restarts after a reboot all use that image, so nothing is rebuilt to go back.

release_init() { # app
  app=$1
  case "$app" in
    backend) svc=backend; repo=..; TAGVAR=BACKEND_TAG; DIRVAR=BACKEND_DIR ;;
    frontend) svc=frontend; repo=$(env_get deploy.env FRONTEND_DIR ../../frontend); TAGVAR=FRONTEND_TAG; DIRVAR=FRONTEND_DIR ;;
    *) die "unknown app '$app' (backend or frontend)" ;;
  esac
  img="$STACK_NAME-$svc"
  BRANCH=$(env_get deploy.env DEPLOY_BRANCH production)
  printf '%s' "$BRANCH" | grep -Eqx '[A-Za-z0-9._/-]+' || die "DEPLOY_BRANCH in deploy.env is not a branch name"
  KEEP=$KEEP_RELEASES
  mkdir -p -m 700 .state
}

has_image() { docker image inspect "$img:$1" > /dev/null 2>&1; }

# Start the app from an image that already exists (never builds), leaving every other service alone.
start_tag() { # tag
  ( export "$TAGVAR=$1"; compose up -d --no-deps --no-build --force-recreate "$svc" )
}

healthy() {
  if [ "$svc" = backend ]; then url="http://127.0.0.1:$(env_get deploy.env API_PORT 8080)/actuator/health"
  else url="http://127.0.0.1:$(env_get deploy.env WEB_PORT 3000)/healthz"; fi
  i=0
  tries=${HEALTH_TRIES:-$(env_get deploy.env HEALTH_TRIES 60)}; every=${HEALTH_INTERVAL:-$(env_get deploy.env HEALTH_INTERVAL 5)}
  while [ "$i" -lt "$tries" ]; do
    if curl -fs -o /dev/null "$url"; then return 0; fi
    i=$((i + 1)); sleep "$every"
  done
  return 1
}

# Write the release history: the given tag first, then the old list without it.
record() { # tag
  { printf '%s\n' "$1"; grep -vx "$1" ".state/$app" 2>/dev/null || true; } > ".state/$app.new"
  mv ".state/$app.new" ".state/$app"
}

# Remove commit-tagged images that are not among the newest $KEEP releases (the running one is always first).
prune_images() {
  keep=$(head -n "$KEEP" ".state/$app" 2>/dev/null || true)
  docker image ls "$img" --format '{{.Tag}}' 2>/dev/null | grep -Ex '[0-9a-f]{40}' | while read -r t; do
    printf '%s\n' "$keep" | grep -qx "$t" && continue
    docker image rm "$img:$t" > /dev/null 2>&1 && log "release: removed old image $img:$t" || true
  done
}

# Keep the server's checkout on the running commit, so the deploy kit files (Makefile, scripts) stay current.
# Runs last: deploy.sh is wrapped in a function, so the shell has already read all of it.
follow_checkout() { # sha
  git -C "$repo" checkout -q --detach "$1" 2>/dev/null \
    || log "WARNING: release: could not move $repo to $1 (local changes?); the app itself is deployed"
}
