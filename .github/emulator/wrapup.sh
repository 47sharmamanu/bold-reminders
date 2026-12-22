#!/usr/bin/env bash
# Runs on a booted emulator: installs the APK, starts the wrap-up alarm (and an
# event alarm), and saves screenshots + logs into $2.
APK="$1"; OUT="$2"; PKG=com.boldreminders.bold_reminders
mkdir -p "$OUT"
set +e
adb root; sleep 3
adb wait-for-device
adb install -r "$APK" || { echo "install failed"; exit 1; }
adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS
adb shell pm grant $PKG android.permission.READ_CALENDAR
adb shell cmd appops set $PKG USE_FULL_SCREEN_INTENT allow
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard
adb logcat -c

NOW=$(( $(date +%s) * 1000 ))
END=$(( NOW + 5*60*1000 ))

# 1. Wrap-up alarm on its own
# adb shell re-splits words, so the whole remote command goes in one string.
adb shell "am start-foreground-service -n $PKG/.AlarmService -a com.boldreminders.action.START --es alarm_title 'Deep work: Megabyte' --el alarm_at $NOW --es alarm_kind wrap --el alarm_end $END"
sleep 4
adb shell am start -n $PKG/.AlarmActivity
sleep 3
adb exec-out screencap -p > "$OUT/1-wrapup-alone.png"
adb shell dumpsys activity services $PKG | grep -i "AlarmService" > "$OUT/service-state.txt"

# 2. An event alarm joins while the wrap-up is ringing
adb shell "am start-foreground-service -n $PKG/.AlarmService -a com.boldreminders.action.START --es alarm_title 'Client call' --el alarm_at $NOW --es alarm_kind event"
sleep 3
adb exec-out screencap -p > "$OUT/2-wrapup-plus-event.png"

# 3. Dismiss: ringing must stop
adb shell am start-foreground-service -n $PKG/.AlarmService -a com.boldreminders.action.DISMISS
sleep 3
adb shell dumpsys activity services $PKG | grep -ci "AlarmService" > "$OUT/service-after-dismiss.txt"
adb exec-out screencap -p > "$OUT/3-after-dismiss.png"

# 4. A plain event alarm, for comparison
adb shell "am start-foreground-service -n $PKG/.AlarmService -a com.boldreminders.action.START --es alarm_title 'Client call' --el alarm_at $NOW --es alarm_kind event"
sleep 4
adb shell am start -n $PKG/.AlarmActivity
sleep 3
adb exec-out screencap -p > "$OUT/4-event-alarm.png"
adb shell am start-foreground-service -n $PKG/.AlarmService -a com.boldreminders.action.DISMISS
sleep 2

adb logcat -d -s AndroidRuntime:E ActivityManager:W > "$OUT/logcat.txt"
ls -la "$OUT"
exit 0
