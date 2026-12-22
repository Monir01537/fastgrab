#!/usr/bin/env bash
# Puts the newest yt-dlp into the app, so a fresh install works without an update first.
set -euo pipefail
cd "$(dirname "$0")/.."
tag=$(gh api repos/yt-dlp/yt-dlp/releases/latest --jq .tag_name)
folder=$(mktemp -d)
gh release download "$tag" -R yt-dlp/yt-dlp -D "$folder" -p yt-dlp -p SHA2-256SUMS
(cd "$folder" && grep -E ' yt-dlp$' SHA2-256SUMS | sha256sum -c -)
mkdir -p app/src/main/res/raw
cp "$folder/yt-dlp" app/src/main/res/raw/ytdlp
echo "YTDLP_VERSION=$tag" | tee -a "${GITHUB_ENV:-/dev/null}"
