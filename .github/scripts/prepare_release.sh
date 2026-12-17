#!/usr/bin/env bash
# Writes the next version into the sources and builds the signed release APK.
# Usage: prepare_release.sh <version>   (for example 1.1.0 or 1.1.0-dev.1)
set -euo pipefail

version="$1"
if [[ -z "${KEYSTORE_FILE:-}" ]]; then
  echo "KEYSTORE_FILE is not set; refusing to release an unsigned APK." >&2
  exit 1
fi

# 10000 plus the number of commits, so it grows with every change whatever the version name is.
# A shallow clone would undercount and produce a code that devices reject as a downgrade.
if [[ "$(git rev-parse --is-shallow-repository)" != "false" ]]; then
  echo "Full git history is required to compute versionCode." >&2
  exit 1
fi
code=$(( 10000 + $(git rev-list --count HEAD) ))

# Kept as literals so tools such as F-Droid can read them from build.gradle.
sed -i -E \
  -e "s/^([[:space:]]*versionCode )[0-9]+/\1$code/" \
  -e "s/^([[:space:]]*versionName )'[^']*'/\1'$version'/" \
  app/build.gradle
sed -i -E "s|(<string name=\"about_version_value\"[^>]*>)[^<]*|\1$version|" \
  app/src/main/res/values/strings.xml

./gradlew :app:assembleRelease --no-daemon

out=app/build/outputs/apk/release
cp "$out/app-release.apk" "$out/OpenRecorder-$version.apk"
