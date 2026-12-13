#!/bin/sh
# Local PhoneHW tool repositories only. Keep the original commit IDs used by release records.
set -eu
test -d .git && test ! -L .git || exit 0
git rev-parse --verify --quiet 'HEAD~10' >/dev/null || exit 0
branch=$(git symbolic-ref -q HEAD) || exit 0
refs=$(git for-each-ref --format='%(refname)')
remotes=$(git remote)
merges=$(git rev-list --merges -n 1 HEAD)
if [ "$refs" != "$branch" ] || [ -n "$remotes$merges" ] || [ -d .git/worktrees ] ||
   [ -f .git/objects/info/alternates ] || [ -d .git/rebase-merge ] || [ -d .git/rebase-apply ]; then
    echo 'Skipping history limit: expected a standalone linear tool repository' >&2
    exit 0
fi
# Move the shallow boundary atomically, without touching the index or working files.
boundary=$(git rev-parse --verify 'HEAD~9')
(set -C; printf '%s\n' "$boundary" >.git/shallow.lock) || exit 1
trap 'rm -f .git/shallow.lock' EXIT
mv .git/shallow.lock .git/shallow
trap - EXIT
git reflog expire --expire=never --expire-unreachable=now --all
# Allow concurrent Git writers a grace period for unreferenced objects.
git gc --quiet --prune=1.hour.ago
