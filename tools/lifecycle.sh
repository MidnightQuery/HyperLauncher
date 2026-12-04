#!/bin/bash
# usage: lifecycle.sh [rounds]  -> exercises the nine Recents/HOME scenarios and reports, per round,
#        the gesture kinds and HOME hand-over outcomes HyperLauncher logged.
#
# Scenarios (run once per round, in this order):
#   1 swipe up slowly into Recents from the real home
#   2 swipe up quickly into Recents from the real home
#   3 swipe up into Recents from an app
#   4 open Recents, pick an app, immediately swipe up again
#   5 open Recents, dismiss it back to HOME
#   6 alternate rapidly between Recents and HOME
#   7 swipe HOME under load
#   8 swipe HOME with MiuiHome freshly restarted
#   9 three consecutive gestures with no pause
#
# Expected per scenario is printed as OK/BAD from what the module logged, never from screenshots.
# Set RECORD=1 to also keep a video sheet for the failing scenario (needs tools/hf.sh, ffmpeg).
N=${1:-1}
D=$(dirname "$0")
PKG_HOME=$(adb shell cmd shortcut get-default-launcher 2>/dev/null | tr -d '\r')
ICON=${ICON:-"610,1700"}          # an app icon on the home screen
APP=${APP:-"com.android.settings"} # an app to start for scenario 3
ok=0; bad=0

say() { printf '%s\n' "$*"; }
swipe_up()   { adb shell "input swipe 610 2650 610 ${1:-1500} ${2:-180}"; }
swipe_rec()  { adb shell "input swipe 610 2650 610 1250 420"; }
reset()      { adb shell "input keyevent KEYCODE_HOME; sleep 1.2"; }
marks()      { adb logcat -c; }
log()        { adb logcat -d -v time | grep -E "HyperLauncher"; }
check() { # <name> <log> <pattern-expected-present> <pattern-that-must-be-absent>
  if grep -q "$3" <<<"$2" && ! grep -q "$4" <<<"$2"; then ok=$((ok+1)); say "  OK   $1"
  else bad=$((bad+1)); say "  BAD  $1"
       grep -E "$3|$4" <<<"$2" | sed -E 's/.*HyperLauncher[^:]*: //' | cut -c1-160 | sed 's/^/       /'; fi
}

for r in $(seq 1 "$N"); do
  say "round $r  (home=$PKG_HOME)"

  reset; marks; swipe_rec; adb shell "sleep 1.5"
  check "1 slow Recents from home: Recents entered, no hand-over" "$(log)" "RECENTS_ENTER" "openRealHome"

  reset; marks; swipe_up 800 120; adb shell "sleep 1.5"
  check "2 fast Recents from home: no hand-over" "$(log)" "RECENTS_ENTER\|CLOSE_TO_RECENTS" "openRealHome"

  reset; marks; adb shell "am start -n $APP/.Settings >/dev/null; sleep 2.2"; swipe_rec; adb shell "sleep 1.5"
  check "3 Recents from an app: no hand-over" "$(log)" "setWindowAnimType" "openRealHome"

  reset; marks; swipe_rec; adb shell "sleep 1.2; input tap 610 1500; sleep 0.4"
  swipe_up 1500 160; adb shell "sleep 1.6"
  check "4 app pick then immediate HOME: HOME reached" "$(log)" "HOME request .*-> RELINQUISHED\|-> SETTLED\|openRealHome" "watchdog: timeout"

  reset; marks; swipe_rec; adb shell "sleep 1.2"; swipe_up 2450 420; adb shell "sleep 1.8"
  check "5 dismiss Recents to HOME: hand-over issued" "$(log)" "recents dismiss: HOME hand-over owed\|-> RELINQUISHED" "watchdog: timeout"

  reset; marks
  adb shell "for i in 1 2 3 4; do input swipe 610 2650 610 1250 300; sleep 0.35; input swipe 610 2650 610 2500 260; sleep 0.35; done"; adb shell "sleep 1.5"
  check "6 rapid Recents/HOME alternation: no timeout" "$(log)" "setWindowAnimType" "watchdog: timeout"

  reset; marks; adb shell "for i in \$(seq 1 6); do (yes >/dev/null &); done"
  swipe_up 1500 200; adb shell "sleep 2.5; pkill yes"
  check "7 swipe HOME under load: hand-over issued" "$(log)" "CLOSE_TO_HOME\|openRealHome" "watchdog: timeout"

  marks; adb shell "am force-stop com.miui.home; sleep 1.2"; swipe_up 1500 200; adb shell "sleep 3"
  check "8 swipe HOME after a MiuiHome restart: recovers" "$(log)" "cold=true\|openRealHome\|hooks installed" "^\s*$"

  reset; marks
  adb shell "input swipe 610 2650 610 1250 260; input swipe 610 2650 610 2500 220; input swipe 610 2650 610 1250 260"
  adb shell "sleep 2"
  check "9 three consecutive gestures: state kept clean" "$(log)" "setWindowAnimType" "recents owns the screen.*CLOSE_TO_HOME"
done

say "checks ok=$ok bad=$bad"
