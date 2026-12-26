#!/bin/sh
# Builds traccar-taxi:<tag> from this checkout and a pinned traccar-web commit.
#
#   deploy/build.sh              # tag like 20261226-1430-72315d3-fea7b13
#   deploy/build.sh v6.18.1-1    # your own tag
#   WEB_REF=feat/x deploy/build.sh test-x
#
# The traccar-web branch or tag in WEB_REF is turned into its current commit, so the
# image always says exactly which web code it holds (see /opt/traccar/build-info.txt).
set -eu

cd "$(dirname "$0")/.."

WEB_REPO=${WEB_REPO:-https://github.com/marouaneunix/traccar-web.git}
WEB_REF=${WEB_REF:-master}
DOCKERFILE=${DOCKERFILE:-deploy/Dockerfile}

WEB_COMMIT=$(git ls-remote "$WEB_REPO" "$WEB_REF" | head -n 1 | cut -f 1)
if [ -z "$WEB_COMMIT" ]; then
    # Not a branch or tag name, so treat it as a commit hash.
    WEB_COMMIT=$WEB_REF
fi

SERVER_COMMIT=$(git rev-parse HEAD)
if [ -n "$(git status --porcelain --untracked-files=no)" ]; then
    echo "Warning: this checkout has uncommitted changes; they will be in the image." >&2
    SERVER_COMMIT="$SERVER_COMMIT-dirty"
fi

SHORT_SERVER=$(echo "$SERVER_COMMIT" | cut -c 1-7)
SHORT_WEB=$(echo "$WEB_COMMIT" | cut -c 1-7)
TAG=${1:-$(date +%Y%m%d-%H%M)-$SHORT_SERVER-$SHORT_WEB}

docker build \
    -f "$DOCKERFILE" \
    --build-arg WEB_REPO="$WEB_REPO" \
    --build-arg WEB_REF="$WEB_COMMIT" \
    --build-arg SERVER_COMMIT="$SERVER_COMMIT" \
    ${EXTRA_BUILD_ARGS:-} \
    -t "traccar-taxi:$TAG" \
    .

echo
echo "Built traccar-taxi:$TAG"
echo "To run it, set TRACCAR_TAG=$TAG in .env and run: docker compose up -d"
