#!/bin/sh
# BRAND-01: fails when a retired product name appears anywhere in the repository: in any tracked file's content
# (case-insensitive, also as part of a longer word) or in a tracked file's path.
# usage: scripts/check-no-brand.sh <name> [<name> ...]      exit 0 = clean, 1 = found, 2 = usage / not a git checkout
#
# Exclusions (the only ones, all documented here):
#   - lock files (*.lock, package-lock.json, pnpm-lock.yaml, npm-shrinkwrap.json, bun.lockb): generated, not ours;
#   - Flyway migrations that were ALREADY APPLIED when the names were retired (master <= V65, tenant <= V51). Editing an
#     applied migration changes its checksum and Flyway then refuses to start, so their old comments stay as they are.
#     Every newer migration (master V66+, tenant V52+) IS checked.
set -u
[ $# -ge 1 ] || { echo "usage: $0 <name> [<name> ...]" >&2; exit 2; }
root=$(git -C "$(dirname "$0")" rev-parse --show-toplevel 2>/dev/null) || { echo "not a git checkout" >&2; exit 2; }
cd "$root" || exit 2

MASTER_APPLIED=65
TENANT_APPLIED=51
MIGRATIONS=src/main/resources/db/migrations

# One pathspec per excluded file (newline separated; paths contain no spaces or newlines).
excludes=$(git ls-files -- "$MIGRATIONS/master" "$MIGRATIONS/tenant" | awk -v m="$MASTER_APPLIED" -v t="$TENANT_APPLIED" '
  { n = $0; sub(/.*\/V/, "", n); sub(/__.*/, "", n)
    if (n !~ /^[0-9]+$/) next
    if ((index($0, "/master/") && n + 0 <= m) || (index($0, "/tenant/") && n + 0 <= t)) print ":(exclude)" $0 }')
lockspecs=':(exclude,glob)**/*.lock
:(exclude,glob)**/package-lock.json
:(exclude,glob)**/pnpm-lock.yaml
:(exclude,glob)**/npm-shrinkwrap.json
:(exclude,glob)**/bun.lockb'

status=0
for name in "$@"; do
  [ -n "$name" ] || { echo "empty name" >&2; exit 2; }
  # content (-I: binary files have no text to show)
  hits=$(printf '%s\n%s\n' "$lockspecs" "$excludes" | tr '\n' '\0' | xargs -0 git grep -n -I -i -F -e "$name" -- .)
  # paths
  paths=$(git ls-files | grep -i -F -e "$name")
  if [ -n "$hits$paths" ]; then
    status=1
    echo "FOUND '$name':"
    [ -n "$hits" ] && printf '%s\n' "$hits" | cut -c1-200
    [ -n "$paths" ] && printf '%s\n' "$paths" | sed 's/^/path: /'
  else
    echo "OK: '$name' not found in $(git ls-files | wc -l | tr -d ' ') tracked files (excluded: lock files, $(printf '%s\n' "$excludes" | grep -c .) applied migrations)"
  fi
done
exit $status
