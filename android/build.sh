#!/usr/bin/env bash
# Builds the app without Gradle: javac -> D8 -> aapt2 -> zipalign -> apksigner. Takes a few seconds.
#
#   ./build.sh                          a clean build, as published
#   ./build.sh --with-tv config.json    for yourself: with your TV's address and pairing key built in. Never publish that one.
#
# Needs a JDK (11+) and the Android SDK (ANDROID_HOME) with platform 35 and any recent build-tools. Without a full SDK, name the
# pieces in android/tools.env (not in git): ANDROID_JAR=, D8=, AAPT2=, ZIPALIGN=, APKSIGNER=.
set -euo pipefail
cd "$(dirname "$0")"

TV=""
if [ "${1:-}" = --with-tv ]; then TV="$(realpath "${2:?which config.json?}")"; fi

[ -f tools.env ] && . ./tools.env
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -n "$SDK" ]; then BT="$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)/"; else BT=""; fi
ANDROID_JAR="${ANDROID_JAR:-$SDK/platforms/android-35/android.jar}"
D8="${D8:-${BT}d8}" AAPT2="${AAPT2:-${BT}aapt2}" ZIPALIGN="${ZIPALIGN:-${BT}zipalign}" APKSIGNER="${APKSIGNER:-${BT}apksigner}"
[ -f "$ANDROID_JAR" ] || { echo "Android platform 35 not found. Set ANDROID_HOME (see the top of this file)."; exit 1; }
. ./version.properties

OUT=build
APK="$OUT/TVRemote-$VERSION_NAME.apk"
rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/assets"

echo "[1/6] page"
cp -r ../ui/. "$OUT/assets/"
rm -f "$OUT/assets/icons/README.md"
if [ -n "$TV" ]; then
    python3 - "$TV" "$OUT/assets/tv_defaults.json" <<'PY'
import json, sys
c = json.load(open(sys.argv[1]))
json.dump({k: c[k] for k in ("ip", "udn", "mac", "name", "token") if c.get(k)}, open(sys.argv[2], "w"))
PY
    APK="$OUT/TVRemote-$VERSION_NAME-private.apk"
    echo "      with YOUR TV's address and key: for your own phone only"
fi

echo "[2/6] javac"
javac --release 11 -encoding UTF-8 -Xlint:-options -nowarn -cp "$ANDROID_JAR" -d "$OUT/classes" $(find src -name '*.java') 2>&1 | grep -v '^Note:' || true

echo "[3/6] D8"
$D8 --release --min-api 30 --lib "$ANDROID_JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

echo "[4/6] resources"
$AAPT2 compile --dir res -o "$OUT/res.zip"
$AAPT2 link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml -A "$OUT/assets" "$OUT/res.zip" \
    --min-sdk-version 30 --target-sdk-version 35 --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" --auto-add-overlay
python3 - "$OUT" <<'PY'
import glob, os, sys, zipfile
with zipfile.ZipFile(sys.argv[1] + "/unsigned.apk", "a", zipfile.ZIP_DEFLATED) as z:
    for f in sorted(glob.glob(sys.argv[1] + "/dex/classes*.dex")):
        z.write(f, os.path.basename(f))
PY

echo "[5/6] align"
$ZIPALIGN -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[6/6] sign"
# Android only installs an update that is signed with the same key as the app it replaces. Keep the signing folder safe and private.
KEYSTORE="${KEYSTORE:-signing/tvremote.keystore}" PASSFILE="${PASSFILE:-signing/keystore.pass}"
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    python3 -c 'import secrets; print(secrets.token_urlsafe(18))' > "$PASSFILE"
    keytool -genkeypair -keystore "$KEYSTORE" -alias tvremote -keyalg RSA -keysize 2048 -validity 10000 \
        -storepass "$(cat "$PASSFILE")" -keypass "$(cat "$PASSFILE")" -dname "CN=TV Remote" >/dev/null 2>&1
    chmod 600 "$KEYSTORE" "$PASSFILE"
    echo "      made a new signing key. Back up android/signing: without it you can't ship updates."
fi
$APKSIGNER sign --ks "$KEYSTORE" --ks-key-alias tvremote --ks-pass "file:$PASSFILE" --out "$APK" "$OUT/aligned.apk"
$APKSIGNER verify --min-sdk-version 30 "$APK"
rm -f "$APK.idsig"
echo "$(realpath "$APK")  $(du -k "$APK" | cut -f1) KB"
