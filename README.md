# YT Projector

Watch YouTube on an old Smart TV whose YouTube app no longer works. An Android phone finds the stream with
[yt-dlp](https://github.com/yt-dlp/yt-dlp) and serves a small web page on your home network; the TV only needs a
browser that can play HTML5 video.

## Use

1. Install the APK: on GitHub open **Actions → Build APK → latest run → Artifacts** (you must be signed in) and download
   `yt-projector-arm64-v8a.apk` (nearly every phone) or `yt-projector-universal.apk`. Android will ask you to allow
   installing from this source.
2. Start the app and open the address it shows (e.g. `http://192.168.1.20:8080`) in the TV's browser. Phone and TV must be
   on the same network; guest Wi-Fi often blocks devices from seeing each other.
3. Paste a YouTube link and press **Load**, or use **Share → YT Projector** in the YouTube app.
4. Choose a quality and press **Play on TV**. If the TV asks for it, press OK on its remote once.
5. Or press **Enqueue** to add the video to the playlist. In the **Playlist** tab, tap a video to play it, drag `=` to
   reorder, ✕ to remove. The next video starts by itself; ⏮ ⏭ in the player, or channel up/down on many TV remotes, skip.
   "Play on TV" doesn't change the playlist: it continues after that video. The playlist and the last loaded video are kept between app starts.

The button at the right of the player panel puts the TV's browser in full screen. Browsers only allow that during a key press
on the TV, so the TV may ask you to press OK once; after that it stays full screen from video to video.

## When a video won't load

YouTube changes often, and yt-dlp keeps up with it. The app checks for a new yt-dlp once a day; the **yt-dlp** button
(top right) updates immediately, switches to nightly builds, and edits which YouTube clients yt-dlp imitates.

YouTube offers most qualities only as separate picture and sound. The phone combines them (H.264 up to 1080p with AAC)
into an ordinary MP4 that the TV can play and seek; nothing is re-encoded. Preparing it takes a few seconds, longer for
videos of several hours. If the TV can't play the chosen quality, the app steps down to 720p and then to a ready-made
file. HLS streams are listed too when YouTube has them.

## How it works

| Part | What it does |
| --- | --- |
| `core/` | Plain Kotlin/JVM: HTTP server, stream proxy, playback state, yt-dlp output parser, and the TV page (`src/main/resources/web`) |
| `app/` | Android UI, foreground service, and the yt-dlp runner ([youtubedl-android](https://github.com/yausername/youtubedl-android)) |

- **The phone relays the video.** Stream URLs are tied to the phone's address and need modern TLS, which old TVs lack.
  The relay resumes broken connections and renews expired URLs.
- **Merging is a layout trick.** The phone reads the index of every fragment of both files, writes a classic MP4 header for
  them, and maps each byte range the TV requests to the right fragments (`MergedStream.kt`, `Mp4.kt`). No ffmpeg, no
  temporary files.
- **The phone holds the desired state** (which video, playing or paused, last seek). The TV page posts its status every
  second and gets that state back, so it recovers by itself from reloads and lost messages. Browsers with server-sent
  events get changes instantly; the rest within a second.
- **The TV page is ECMAScript 3 and CSS 2.1**, with newer APIs used only when present.

The page has no password: anyone on your network can open it and control playback.

## Develop

```sh
./gradlew -p core test                                  # no Android SDK needed
./gradlew -p core devServer -Pmedia=http://host/a.mp4 --console=plain -q   # TV page without a phone; type "load 0"
                                                        # use video_url+audio_url to test merging
./gradlew :app:assembleRelease                          # needs the Android SDK
```

CI also installs the APK on an emulator, updates yt-dlp there and plays a clip through the relay. Pushing a `v*` tag
publishes a GitHub release. `app/sideload.keystore` is a throwaway key kept in the repository so that builds install over
each other; don't use it for store releases.
