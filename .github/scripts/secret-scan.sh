#!/usr/bin/env bash
# Scans all Git history, staged changes, and working files for secrets with gitleaks.
# Ignored files (such as .env) are not scanned: they can't be committed by accident.
set -euo pipefail

# Official image, pinned by version and digest.
IMAGE="ghcr.io/gitleaks/gitleaks:v8.30.1@sha256:c00b6bd0aeb3071cbcb79009cb16a60dd9e0a7c60e2be9ab65d25e6bc8abbb7f"

die() {
  echo "secret scan: $*" >&2
  exit 1
}

repo=$(git rev-parse --show-toplevel) || die "not inside a Git repository"
cd "$repo"
# In a linked worktree, .git is a file that points here, outside the worktree.
git_dir=$(git rev-parse --path-format=absolute --git-common-dir)
[ "$(git rev-parse --is-shallow-repository)" = false ] ||
  die "shallow clone, so history is incomplete; run 'git fetch --unshallow'"
docker info >/dev/null 2>&1 || die "Docker is not running"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# Mounted at their host paths so that a worktree's .git pointer still resolves.
# safe.directory: the files belong to the host user, not the container's.
gitleaks() {
  docker run --rm --network none \
    -v "$repo:$repo:ro" -v "$git_dir:$git_dir:ro" -v "$work:$work:ro" \
    -e GIT_CONFIG_COUNT=1 -e GIT_CONFIG_KEY_0=safe.directory -e 'GIT_CONFIG_VALUE_0=*' \
    -w "$repo" "$IMAGE" "$@" --redact --no-banner --no-color
}

status=0

echo "== Git history"
log=$(gitleaks git . 2>&1) || status=1
printf '%s\n' "$log"
# gitleaks can exit 0 after Git itself failed, so require proof that commits were read.
grep -Eq '(^|[^0-9])[1-9][0-9]* commits scanned' <<<"$log" ||
  die "no commits were scanned"

echo "== Staged changes"
gitleaks git --staged . || status=1

echo "== Working files (tracked and untracked, not ignored)"
# Copy them out first: a plain directory scan would also read ignored files.
count=0
while IFS= read -r -d '' file; do
  [ -f "$file" ] || continue # deleted but still in the index
  mkdir -p "$work/$(dirname "$file")"
  cp "$file" "$work/$file"
  count=$((count + 1))
done < <(git ls-files -z --cached --others --exclude-standard)
[ "$count" -gt 0 ] || die "no working files were found"
echo "$count files"
gitleaks dir "$work" || status=1

[ "$status" -eq 0 ] || die "FAILED, see the findings above"
echo "secret scan: clean"
