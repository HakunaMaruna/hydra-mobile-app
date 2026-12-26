#!/bin/bash
# Helper: run adb commands on the emulator host, then pull named screenshots.
# usage: qa/emu.sh 'adb shell ...'            -> run raw adb command
#        qa/emu.sh shot NAME                  -> screenshot + ui dump into qa/shots
HOST=root@179.253.179.240
KEY=~/.ssh/hydra_emu
A=/opt/android-sdk/platform-tools/adb
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

case "$1" in
  shot)
    NAME="$2"
    ssh -i $KEY -o StrictHostKeyChecking=no $HOST "$A exec-out screencap -p > /tmp/$NAME.png; $A shell uiautomator dump /sdcard/$NAME.xml >/dev/null 2>&1; $A pull /sdcard/$NAME.xml /tmp/$NAME.xml >/dev/null 2>&1"
    scp -q -i $KEY $HOST:/tmp/$NAME.png "$ROOT/qa/shots/$NAME.png"
    scp -q -i $KEY $HOST:/tmp/$NAME.xml "$ROOT/qa/shots/$NAME.xml"
    echo "shot $NAME"
    ;;
  tap)
    ssh -i $KEY -o StrictHostKeyChecking=no $HOST "$A shell input tap $2 $3"
    ;;
  text)
    ssh -i $KEY -o StrictHostKeyChecking=no $HOST "$A shell input text '$2'"
    ;;
  key)
    ssh -i $KEY -o StrictHostKeyChecking=no $HOST "$A shell input keyevent $2"
    ;;
  log)
    ssh -i $KEY -o StrictHostKeyChecking=no $HOST "$A logcat -d $2" | tail -n "${3:-200}"
    ;;
  logc)
    ssh -i $KEY -o StrictHostKeyChecking=no $HOST "$A logcat -c"
    ;;
  raw)
    shift
    ssh -i $KEY -o StrictHostKeyChecking=no $HOST "$A $*"
    ;;
  *)
    ssh -i $KEY -o StrictHostKeyChecking=no $HOST "$A shell $*"
    ;;
esac
