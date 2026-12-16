#!/usr/bin/env bash
# Writes the next version into the sources and builds the signed release APK.
# Usage: prepare_release.sh <version>   (for example 1.1.0 or 1.1.0-dev.1)
set -euo pipefail

version="$1"
IFS=. read -r major minor patch <<< "${version%%-*}"

if (( minor > 99 || patch > 99 )); then
  echo "Minor and patch must be below 100 to fit versionCode: $version" >&2
  exit 1
fi
if [[ -z "${KEYSTORE_FILE:-}" ]]; then
  echo "KEYSTORE_FILE is not set; refusing to release an unsigned APK." >&2
  exit 1
fi

# Same scheme as before: 1.0.5 -> 10005. A prerelease shares the code of its final version.
code=$(( major * 10000 + minor * 100 + patch ))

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
