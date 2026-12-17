#!/usr/bin/env bash
# PostToolUse: after an edit to a source file, run the fast unit tests of the module it is in.
# Kotlin under src/main or src/test: that module's JVM unit tests, only where an Android SDK is present.
# Go under network/gonet/go: go test. Docs, build files and androidTest (emulator) are skipped.
f=$(python3 -c 'import json,sys; print(json.load(sys.stdin).get("tool_input",{}).get("file_path",""))' 2>/dev/null)
root="${CLAUDE_PROJECT_DIR:-$(pwd)}"
case "$f" in
  */src/androidTest/*|*/build-logic/*) exit 0 ;;
  */src/main/*.kt|*/src/test/*.kt) ;;
  */network/gonet/go/*.go)
    cd "$root/network/gonet/go" || exit 0
    if ! out=$(go test ./... 2>&1); then echo "$out" | tail -40 >&2; exit 2; fi
    exit 0 ;;
  *) exit 0 ;;
esac
cd "$root" || exit 0
dir=${f%/src/*}
rel=${dir#"$root"/}
[ "$rel" != "$dir" ] && [ -f "$dir/build.gradle.kts" ] || exit 0
module=":${rel//\//:}"
# Gradle cannot configure this build without an Android SDK, even for pure Kotlin modules:
# only the Builds environment has one; elsewhere the tests run in CI.
[ -n "$ANDROID_HOME" ] && [ -d "$ANDROID_HOME" ] || grep -qs '^sdk.dir=' local.properties || exit 0
if grep -q "pocketpilot.android" "$dir/build.gradle.kts"; then
  task="$module:testDebugUnitTest"
else
  task="$module:test"
fi
if ! out=$(./gradlew "$task" -q --console=plain 2>&1); then
  echo "$out" | tail -40 >&2
  exit 2   # exit 2 shows the failure to Claude
fi
