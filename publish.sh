#!/bin/bash
# Hands a build to the releases repository, over a deploy key that can only reach that one: pushes it as the branch
# incoming/<tag>; the workflow there checks it again and publishes it as a beta. Usage: publish.sh <tag> <title> <notes.md> <file...>
# After a test on a watch, publish.sh --release <tag> asks that workflow to make the beta the latest version.
set -euo pipefail
[ -n "${RELEASES_KEY:-}" ] || { echo "RELEASES_KEY is missing"; exit 1; }
T="$(mktemp -d)"; trap 'rm -rf "$T"' EXIT
(umask 077; printf '%s\n' "$RELEASES_KEY" > "$T/key")
curl -sSf https://api.github.com/meta | python3 -c 'import json,sys; [print("github.com", k) for k in json.load(sys.stdin)["ssh_keys"]]' > "$T/hosts"
export GIT_SSH_COMMAND="ssh -i $T/key -o IdentitiesOnly=yes -o UserKnownHostsFile=$T/hosts"
repo="git@github.com:${RELEASES_REPO:-TheCez/rock-releases}.git"
git clone -q --depth 1 "$repo" "$T/r"
if [ "$1" = --release ]; then git -C "$T/r" push -qf origin "HEAD:refs/heads/release/$2"; echo "ASKED to release $2"; exit; fi
tag=$1 title=$2 notes=$3; shift 3
mkdir "$T/r/incoming"; cp "$@" "$T/r/incoming/"; cp "$notes" "$T/r/incoming/notes.md"
TAG="$tag" TITLE="$title" python3 -c 'import json,os; json.dump({"tag":os.environ["TAG"],"title":os.environ["TITLE"]}, open("'"$T"'/r/incoming/release.json","w"))'
cd "$T/r"; git checkout -qb "incoming/$tag"; git add -A
git -c user.name="Rock builds" -c user.email=rock-builds@users.noreply.github.com commit -qm "$title"
git push -qf origin "incoming/$tag"; echo "SENT $tag to ${RELEASES_REPO:-TheCez/rock-releases}"
