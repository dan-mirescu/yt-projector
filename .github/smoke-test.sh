#!/usr/bin/env bash
# Drives the installed app on an emulator. The part that must pass uses a plain MP4, because YouTube often
# refuses data-centre addresses; the YouTube part only reports what happened.
set -uo pipefail
CLIP="https://raw.githubusercontent.com/mdn/learning-area/main/html/multimedia-and-embedding/video-and-audio-content/rabbit320.mp4"
YOUTUBE="https://www.youtube.com/watch?v=dQw4w9WgXcQ"
mkdir -p smoke

shot() { adb exec-out screencap -p > "smoke/$1.png"; }
# Prints nothing while a progress bar is moving: uiautomator waits for the screen to be still.
ui() { adb shell 'rm -f /sdcard/ui.xml; timeout 15 uiautomator dump /sdcard/ui.xml >/dev/null 2>&1; cat /sdcard/ui.xml 2>/dev/null'; }
wait_for() { # text, seconds
  local end=$((SECONDS + $2))
  while [ $SECONDS -lt $end ]; do ui | grep -q "$1" && return 0; sleep 1; done
  echo "Timed out waiting for: $1"; return 1
}
tap() { # text
  local b; b=$(ui | grep -oE "text=\"$1\"[^>]*bounds=\"\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]\"" | head -1 | grep -oE '\[[0-9,]+\]\[[0-9,]+\]' | tr -c '0-9\n' ' ')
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

share "$CLIP"
# "Quality" may still be below the fold, so scroll while waiting.
end=$((SECONDS + 180))
until ui | grep -q "Play on TV"; do
  [ $SECONDS -lt $end ] || { echo "Video never loaded"; finish 1; }
  adb shell input swipe 540 1200 540 800 200
done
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
  sync() { curl -sSf -X POST -d "client=smoke&hls=1" http://127.0.0.1:8080/api/sync; }
  # Merging picture and sound takes a moment; until then the TV gets an empty url.
  begin=$SECONDS; URL=""
  while [ -z "$URL" ] && [ $((SECONDS - begin)) -lt 60 ]; do
    sleep 1; STATE=$(sync)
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
