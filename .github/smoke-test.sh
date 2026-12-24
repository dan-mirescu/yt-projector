#!/usr/bin/env bash
# Drives the installed app on an emulator. The part that must pass uses a plain MP4, because YouTube often
# refuses data-centre addresses; the YouTube part only reports what happened.
set -uo pipefail
CLIP2="https://raw.githubusercontent.com/mdn/learning-area/main/javascript/apis/video-audio/finished/video/sintel-short.mp4"
CLIP="https://raw.githubusercontent.com/mdn/learning-area/main/html/multimedia-and-embedding/video-and-audio-content/rabbit320.mp4"
YOUTUBE="https://www.youtube.com/watch?v=dQw4w9WgXcQ"
mkdir -p smoke
echo "Runner resolves api.github.com to: $(getent ahostsv4 api.github.com | awk '{print $1}' | sort -u | tr "\n" " ")"

shot() { adb exec-out screencap -p > "smoke/$1.png"; }
# Prints nothing while a progress bar is moving: uiautomator waits for the screen to be still.
ui() { adb shell 'rm -f /sdcard/ui.xml; timeout 15 uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml 2>/dev/null'; }
wait_for() { # text, seconds
  local end=$((SECONDS + $2))
  while [ $SECONDS -lt $end ]; do ui | grep -q "$1" && return 0; sleep 1; done
  echo "Timed out waiting for: $1"; return 1
}
tap() { # text or description, as a regular expression
  local b; b=$(ui | grep -oE "(text|content-desc)=\"$1\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" | head -1 | grep -oE '\[[0-9,]+\]\[[0-9,]+\]' | tr -c '0-9\n' ' ')
  [ -n "$b" ] || { echo "Can't find: $1"; return 1; }
  set -- $b; adb shell input tap $((($1 + $3) / 2)) $((($2 + $4) / 2))
}
share() { adb shell am start -n app.ytprojector/.MainActivity -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "'$1'"; }
texts() { ui | grep -oE 'text="[^"]+"' | cut -c1-300; }
finish() { shot final; [ "$1" = 0 ] || { echo "On screen:"; texts; }; adb logcat -d > smoke/logcat.txt; grep -E "AndroidRuntime|YtDlp" smoke/logcat.txt | tail -40; exit "$1"; }

adb install -g yt-projector-x86_64.apk || exit 1
adb shell am start -W -n app.ytprojector/.MainActivity
adb forward tcp:8080 tcp:8080
sleep 5; shot start
curl -sSf --retry 10 --retry-delay 2 --retry-all-errors http://127.0.0.1:8080/ | grep -q "YT Projector" || { echo "No TV page"; finish 1; }

load() { # link, title
  share "$1"; sleep 2
  local end=$((SECONDS + 180)) screen
  # The buttons may still be below the fold, so scroll while waiting.
  until screen=$(ui); grep -q "Play on TV" <<<"$screen" && grep -q "text=\"$2\"" <<<"$screen"; do
    [ $SECONDS -lt $end ] || { echo "Video never loaded: $2"; finish 1; }
    adb shell input swipe 540 1200 540 800 200
  done
}
sync() { curl -sSf -X POST -d "client=smoke&hls=1&$1" http://127.0.0.1:8080/api/sync; }
playing() { sync "" | python3 -c 'import json,sys; m=json.load(sys.stdin)["media"]; print(m["title"] if m else "-")'; }
expect() { # description, expected, command...
  local what=$1 want=$2 got end=$((SECONDS + 60)); shift 2
  while got=$("$@"); [ "$got" != "$want" ]; do
    [ $SECONDS -lt $end ] || { echo "FAILED $what: expected '$want', got '$got'"; finish 1; }; sleep 1
  done
  echo "ok: $what"
}
order() { ui | grep -oE 'text="(rabbit320|sintel-short)"' | cut -d'"' -f2 | head -2 | tr '\n' ' '; }

listed() { ui | grep -o "Remove from playlist" | head -1; }

load "$CLIP" rabbit320
shot loaded; texts
tap "yt-dlp"; sleep 2; shot ytdlp
ui | grep -oE 'Installed version: [^"]*|Updated to [^"]*|Update failed[^"]*|yt-dlp is up to date'
ui | grep -q "Update failed" && finish 1
tap "Done"; sleep 1
tap "Play on TV" || finish 1
sleep 2; shot playing

STATE=$(curl -sSf -X POST -d "client=smoke&hls=1" http://127.0.0.1:8080/api/sync); echo "$STATE"
URL=$(echo "$STATE" | python3 -c 'import json,sys; print(json.load(sys.stdin)["media"]["url"])') || finish 1
curl -sSf -o smoke/relayed.mp4 "http://127.0.0.1:8080$URL"
curl -sSfL -o direct.mp4 "$CLIP"
cmp smoke/relayed.mp4 direct.mp4 || { echo "Relayed video differs"; finish 1; }
[ "$(curl -s -o /dev/null -w '%{http_code}' -r 100-199 "http://127.0.0.1:8080$URL")" = 206 ] || { echo "Ranges broken"; finish 1; }
echo "Relayed video is identical ($(stat -c %s direct.mp4) bytes)"

# Playlist
tap "Enqueue" || finish 1
load "$CLIP2" sintel-short
tap "Enqueue"; sleep 1; shot enqueued
tap 'Playlist \(2\)' || finish 1
sleep 5 # let the "Added" message go
shot playlist
expect "both videos are listed" "rabbit320 sintel-short " order
HANDLE=$(ui | grep -oE 'content-desc="Remove from playlist"[^>]*bounds="[^"]*"' | grep -oE '\[[0-9,]+\]\[[0-9,]+\]' | tr -c '0-9\n' ' ' | awk '{print $3 + 60, int(($2 + $4) / 2)}')
read -r X1 Y1 X2 Y2 <<<"$(echo $HANDLE)"
echo "Dragging from $X2,$Y2 to $X1,$Y1"; adb shell input draganddrop "$X2" "$Y2" "$X1" "$((Y1 - 40))" 1500
expect "dragging reorders" "sintel-short rabbit320 " order
tap "sintel-short"
expect "tapping plays" "sintel-short" playing
tap "Next in playlist"
expect "next" "rabbit320" playing
tap "Previous in playlist"
expect "previous" "sintel-short" playing
MEDIA=$(sync "" | python3 -c 'import json,sys; s=json.load(sys.stdin); print("media=%d&seek=%d" % (s["media"]["id"], s["seekSeq"]))')
sync "$MEDIA&pos=52&dur=52&ended=1" >/dev/null
expect "moves on when a video ends" "rabbit320" playing
shot playlistplaying
lookups() { adb logcat -d -s YtDlp | grep -c "Looking up a video"; }
restart_and_play() { # description, expected number of yt-dlp runs
  adb shell am force-stop app.ytprojector; sleep 1
  local before; before=$(lookups)
  adb shell am start -W -n app.ytprojector/.MainActivity >/dev/null; sleep 4
  local screen; screen=$(ui)
  grep -q 'text="sintel-short"' <<<"$screen" || { echo "FAILED: last video not restored"; finish 1; }
  grep -q "text=\"$CLIP2\"" <<<"$screen" || { echo "FAILED: last link not restored"; finish 1; }
  shot restored
  grep -q "Play on TV" <<<"$screen" || adb shell input swipe 540 1200 540 800 200
  tap "Play on TV" || finish 1
  expect "$1" "sintel-short" playing
  local runs=$(($(lookups) - before))
  [ "$runs" = "$2" ] || { echo "FAILED $1: yt-dlp ran $runs times instead of $2"; finish 1; }
}
restart_and_play "restored video plays with its saved links" 0
adb shell settings put global auto_time 0
adb shell su 0 date "@$(($(adb shell date +%s | tr -d '\r') + 4 * 3600))"
restart_and_play "after 4 hours, new links are looked up" 1
tap "Stop"
tap 'Playlist \(2\)' || { echo "FAILED: playlist not kept"; finish 1; }
expect "order survives a restart" "sintel-short rabbit320 " order
tap "Clear all"; sleep 1
tap "Undo" || finish 1
expect "undo clearing" "sintel-short rabbit320 " order
tap "Remove from playlist"
expect "remove" "rabbit320 " order
curl -sSf --retry 10 --retry-delay 1 --retry-all-errors -o /dev/null http://127.0.0.1:8080/
tap "Play"
expect "play resumes the playlist" "rabbit320" playing
tap "Clear all"
expect "clear all" "" listed
expect "clearing keeps the video playing" "rabbit320" playing

wanted() { sync "fs=$1" | python3 -c 'import json,sys; print(json.load(sys.stdin)["fullscreen"])'; }
expect "TV offers full screen" "False" wanted off
sleep 1; tap "Full screen on the TV"
expect "phone asks for full screen" "True" wanted wait
sleep 1; ui | grep -q "Press OK on the TV remote for full screen" || { echo "FAILED: no hint on the phone"; finish 1; }
tap "Leave full screen on the TV"
expect "phone leaves full screen" "False" wanted on

# Informational only, see above.
share "$YOUTUBE"; sleep 5
end=$((SECONDS + 150))
while [ $SECONDS -lt $end ]; do
  screen=$(ui); [ -n "$screen" ] && ! grep -q "Reading video information" <<<"$screen" && break; sleep 1
done
shot youtube
echo "YouTube result:"; texts
for _ in 1 2 3; do ui | grep -q "Play on TV" && break; adb shell input swipe 540 1200 540 800 200; done
if tap "Play on TV"; then
  # Merging picture and sound takes a moment; until then the TV gets an empty url.
  begin=$SECONDS; URL=""
  while [ -z "$URL" ] && [ $((SECONDS - begin)) -lt 60 ]; do
    sleep 1; STATE=$(sync "")
    URL=$(python3 -c 'import json,sys; print((json.load(sys.stdin)["media"] or {}).get("url",""))' <<<"$STATE")
  done
  echo "Ready after $((SECONDS - begin))s: $STATE"
  shot youtubeplaying
  if [[ "$URL" == *.m3u8 ]]; then
    curl -sS "http://127.0.0.1:8080$URL" | head -12
  else
    curl -sS -m 120 -o part -w 'Media: HTTP %{http_code}, %{size_download} bytes in %{time_total}s\n' "http://127.0.0.1:8080$URL"
    curl -sS -r 20000000-20000999 -o /dev/null -w 'Seek: HTTP %{http_code}, %{size_download} bytes in %{time_total}s\n' "http://127.0.0.1:8080$URL"
    ffprobe -v error -show_entries stream=codec_name,profile,level,width,height,start_time,duration,nb_frames -of compact part
    ffmpeg -v error -i part -f null - && echo "Decoded without errors"
  fi
fi
finish 0
