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

## When a video won't load

YouTube changes often, and yt-dlp keeps up with it. The app checks for a new yt-dlp once a day; the **yt-dlp** button
(top right) updates immediately, switches to nightly builds, and edits which YouTube clients yt-dlp imitates.

v0.1 only uses streams that contain both video and audio. YouTube is phasing those out: the 360p MP4 (format 18) is going
away, leaving mainly HLS streams for videos that allow embedding. The TV's idle page shows whether its browser reports HLS
support.

## How it works

| Part | What it does |
| --- | --- |
| `core/` | Plain Kotlin/JVM: HTTP server, stream proxy, playback state, yt-dlp output parser, and the TV page (`src/main/resources/web`) |
| `app/` | Android UI, foreground service, and the yt-dlp runner ([youtubedl-android](https://github.com/yausername/youtubedl-android)) |

- **The phone relays the video.** Stream URLs are tied to the phone's address and need modern TLS, which old TVs lack.
  The relay resumes broken connections and renews expired URLs.
- **The phone holds the desired state** (which video, playing or paused, last seek). The TV page posts its status every
  second and gets that state back, so it recovers by itself from reloads and lost messages. Browsers with server-sent
  events get changes instantly; the rest within a second.
- **The TV page is ECMAScript 3 and CSS 2.1**, with newer APIs used only when present.

The page has no password: anyone on your network can open it and control playback.

## Develop

```sh
./gradlew -p core test                                  # no Android SDK needed
./gradlew -p core devServer -Pmedia=http://host/a.mp4 --console=plain -q   # TV page without a phone; type "load 0"
./gradlew :app:assembleRelease                          # needs the Android SDK
```

CI also installs the APK on an emulator, updates yt-dlp there and plays a clip through the relay. Pushing a `v*` tag
publishes a GitHub release. `app/sideload.keystore` is a throwaway key kept in the repository so that builds install over
each other; don't use it for store releases.
