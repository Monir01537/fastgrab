#!/usr/bin/env bash
# Runs inside the Android 10 emulator job. See .github/workflows/build.yml
set -uo pipefail

adb shell getprop ro.build.version.release

# The emulator does not always apply its memory setting and then gives apps 16 MB. Use what a small real phone has.
adb root && adb wait-for-device
adb shell setprop dalvik.vm.heapgrowthlimit 192m
adb shell setprop dalvik.vm.heapsize 512m
adb shell stop
adb shell setprop sys.boot_completed 0
adb shell start
for _ in $(seq 1 90); do
  [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = 1 ] && break
  sleep 2
done
sleep 10
adb shell input keyevent 82
echo "Memory for each app: $(adb shell getprop dalvik.vm.heapgrowthlimit)"
adb logcat -G 8M
# Skip Android's one-time tip about full screen apps. It covers the player.
adb shell settings put secure immersive_mode_confirmations confirmed

show_pictures() {
  # Small copies of the screens go into the log, so they can be checked from anywhere.
  rm -rf screenshots && mkdir -p screenshots
  adb pull /sdcard/Pictures/shots screenshots >/dev/null 2>&1 || true
  find screenshots -name '*.jpg' | sort | while read -r file; do
    echo "PICTURE-START $(basename "$file")"
    base64 -w 2000 "$file"
    echo "PICTURE-END"
  done
}

echo "== Engine, sheet and player tests =="
./gradlew connectedDebugAndroidTest --stacktrace
result=$?
echo "== Measurements =="
adb logcat -d -v time -s LIVE:I | cut -c1-400
echo "== App log =="
adb logcat -d -v time | grep -E "FastGrab" | grep -vE "^\S+ \S+ W/FastGrab\(.*(at |\.\.\. )" | cut -c1-300 | tail -80
show_pictures
if [ $result -ne 0 ]; then
  adb logcat -d -t 4000 | grep -E "AndroidRuntime|TestRunner" | cut -c1-300 | tail -120
  exit 1
fi

echo "== The real, optimized APK =="
adb uninstall app.fastgrab >/dev/null 2>&1 || true
adb install apk/FastGrab-x86_64.apk || exit 1
adb shell pm grant app.fastgrab android.permission.WRITE_EXTERNAL_STORAGE
adb logcat -c
adb shell am start -W -n app.fastgrab/.MainActivity
sleep 20
# Share a link the way other apps do, and let the bundled yt-dlp answer.
adb shell am start -W -a android.intent.action.SEND -t text/plain -n app.fastgrab/.AddActivity \
  --es android.intent.extra.TEXT "https://archive.org/details/BigBuckBunny_124"
sleep 25
# These are read by the quick reader, without yt-dlp. When a site is slow yt-dlp may win, so try a few.
for song in flickermood city-ports journeyman; do
  adb shell am start -W -a android.intent.action.SEND -t text/plain -n app.fastgrab/.AddActivity \
    --es android.intent.extra.TEXT "https://soundcloud.com/forss/$song"
  sleep 12
  adb logcat -d | grep -q "lookup: quick reader answered" && break
done
adb logcat -d | grep -E "FastGrab|AndroidRuntime" | cut -c1-300 | tail -40
if ! adb logcat -d | grep -q "lookup: quick reader answered"; then
  echo "The optimized APK did not get an answer from the quick reader."
  exit 1
fi
if adb logcat -d | grep -q "FATAL EXCEPTION" || ! adb logcat -d | grep -q "engines ready"; then
  echo "The optimized APK did not work correctly."
  exit 1
fi
if ! adb logcat -d | grep -q "lookup: yt-dlp answered"; then
  echo "The optimized APK did not finish a lookup."
  exit 1
fi
echo "The optimized APK works on Android 10."
