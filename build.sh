#!/bin/bash
# Tests and builds the app. Usage: build.sh [update.zip to check with the app's own code]
set -euo pipefail
cd "$(dirname "$0")"; export JAVA_HOME="$PWD/.tools/jdk" GRADLE_USER_HOME="$PWD/.tools/gradle-home" PATH="$PWD/.tools/jdk/bin:$PATH"
./gradlew -q :app:testDebugUnitTest :app:assembleRelease ${1:+-Pupdate="$(realpath "$1")"}
mkdir -p dist; cp app/build/outputs/apk/release/app-release.apk dist/RockUpdater.apk
.tools/sdk/build-tools/36.0.0/apksigner verify --min-sdk-version 31 dist/RockUpdater.apk && ls -l dist/RockUpdater.apk
