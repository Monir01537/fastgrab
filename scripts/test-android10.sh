#!/usr/bin/env bash
# Runs inside the Android 10 emulator job. See .github/workflows/build.yml
set -euo pipefail

adb shell getprop ro.build.version.release

echo "== Engine and queue tests =="
if ! ./gradlew connectedDebugAndroidTest --stacktrace; then
  adb logcat -d -t 3000 | grep -E "FastGrab|AndroidRuntime|youtubedl|TestRunner|aria2" || true
  exit 1
fi

echo "== The real, optimized APK =="
adb uninstall app.fastgrab >/dev/null 2>&1 || true
adb install apk/FastGrab-x86_64.apk
adb shell pm grant app.fastgrab android.permission.WRITE_EXTERNAL_STORAGE
adb logcat -c
adb shell am start -W -n app.fastgrab/.MainActivity
for _ in $(seq 1 60); do
  if adb logcat -d -s FastGrab:I | grep -q "engines ready"; then
    if adb logcat -d | grep -q "FATAL EXCEPTION"; then break; fi
    adb shell pidof app.fastgrab
    mkdir -p screenshots
    adb exec-out screencap -p > screenshots/android10.png
    adb logcat -d -s FastGrab:I
    echo "The optimized APK works on Android 10."
    exit 0
  fi
  sleep 2
done
echo "The optimized APK did not start correctly."
adb logcat -d -t 2000 | grep -E "FastGrab|AndroidRuntime|FATAL" || true
exit 1
