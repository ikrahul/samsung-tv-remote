#!/usr/bin/env bash
# Publishes a new version: every installed app then finds it and updates itself.
#
#   1. Describe the changes in CHANGELOG.md under "## 2.4.0" and commit your work.
#   2. ./release.sh 2.4.0
#
# Checks, builds and signs here (the signing key never leaves this computer), then tags, pushes and uploads. Needs `gh`.
set -euo pipefail
cd "$(dirname "$0")"
V="${1:?which version? e.g. ./release.sh 2.4.0}"
stop() { echo "STOP: $*"; exit 1; }

[[ "$V" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || stop "a version looks like 2.4.0"
[ -z "$(git status --porcelain)" ] || stop "commit your changes first"
[ "$(git branch --show-current)" = main ] || stop "release from the main branch"
git rev-parse "v$V" >/dev/null 2>&1 && stop "v$V already exists"
[ -f android/signing/tvremote.keystore ] || stop "android/signing is missing: installed apps only accept updates signed with that key"
NOTES="$(awk -v v="## $V" '$0==v{on=1;next} /^## /{on=0} on' CHANGELOG.md)"
[ -n "${NOTES//[[:space:]]/}" ] || stop "CHANGELOG.md has no '## $V' section"

. android/version.properties
if [ "$V" != "$VERSION_NAME" ]; then
    [ "$(printf '%s\n%s\n' "$VERSION_NAME" "$V" | sort -V | tail -1)" = "$V" ] || stop "$V is older than $VERSION_NAME"
    printf 'VERSION_NAME=%s\nVERSION_CODE=%s\n' "$V" "$((VERSION_CODE + 1))" > android/version.properties
fi

echo "--- tests";  ./tests/run.sh quick > /tmp/tvremote-tests.log 2>&1 || { git checkout -q android/version.properties; stop "tests failed, see /tmp/tvremote-tests.log"; }
echo "--- build";  ./android/build.sh
APK="android/build/TVRemote-$V.apk"
echo "--- privacy"; python3 tools/check_private.py "$APK" || { git checkout -q android/version.properties; stop "private data found"; }

git diff --quiet || git commit -qam "Release $V"
git tag "v$V"
git push -q origin main "v$V"
gh release create "v$V" "$APK" --title "TV Remote $V" --notes "$NOTES" --verify-tag
