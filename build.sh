#!/bin/bash
# Tests and builds the app. Usage: build.sh [update.zip to check with the app's own code]
# Java 17 and the Android SDK come from .tools if that exists, else from JAVA_HOME and ANDROID_HOME.
set -euo pipefail
cd "$(dirname "$0")"
if [ -d .tools ]; then export JAVA_HOME="$PWD/.tools/jdk" GRADLE_USER_HOME="$PWD/.tools/gradle-home" ANDROID_HOME="$PWD/.tools/sdk" PATH="$PWD/.tools/jdk/bin:$PATH"; fi
./gradlew -q --console=plain :app:testDebugUnitTest :app:assembleRelease ${1:+-Pupdate="$(realpath "$1")"}
mkdir -p dist; cp app/build/outputs/apk/release/app-release.apk dist/RockUpdater.apk
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --min-sdk-version 31 --print-certs dist/RockUpdater.apk | grep 'SHA-256' && ls -l dist/RockUpdater.apk
