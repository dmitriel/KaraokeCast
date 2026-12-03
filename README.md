# KaraokeCast

Android app: play a YouTube video or playlist **on your TV through Chromecast, without ads**, and sing
along. Your **microphone is amplified and mixed with the song's audio** on the phone.

## Features
- **Find**: search YouTube, paste a link, or share a video/playlist from the YouTube app to KaraokeCast.
  If a link is a video inside a playlist, the app asks whether you want the video or the whole playlist.
- **Ad-free playback**: the app reads the raw media streams with
  [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor), so no YouTube player runs and no ads play.
- **Chromecast**: the TV shows the video using Google's Default Media Receiver. The video comes from
  a small HTTP server built into the app. The TV's sound is muted.
- **Mixer** (Sing tab), with large sliders, −/+ step buttons, and tap-the-value-to-reset:
  - Mic on/off, **mic volume** −20…+30 dB, **mic balance** L↔R, echo, a level meter with a "too loud" warning
  - **Music volume** −30…+12 dB, **music balance** L↔R
  - **TV sync** (only while casting): moves the phone's music up to ±1.5 s against the TV picture
  - A soft limiter, so boosting never clips harshly
- **Pre-download** single videos, whole playlists or the queue. The app first checks the size of
  every item. Small downloads start right away. A **warning dialog** appears when the total is over your
  limit (Library → Settings, 100 MB…5 GB, default 500 MB), and the download is blocked when it won't fit
  on the phone. In that dialog you can switch to a lower quality and see the new size.
  Downloads resume after errors or expired links and keep running in the background.
- Downloaded songs play offline, both on the phone and on the Chromecast.
- Queue with reorder and remove, playlist "Play all", and auto-advance.

## How the audio works (and why)
Cast buffers several seconds of media, so a live voice sent through Cast would come out of the TV
seconds late, which makes karaoke impossible. The app splits the work instead:

```
 YouTube ──► phone ──(video-only MP4 over Wi-Fi)──► Chromecast/TV  (picture, muted)
               │
               ├─ song audio ─► ExoPlayer ─► gain+balance ─┐
               │                                           ├─► phone audio output ─► speaker / TV aux in
               └─ microphone ─► gain ─► echo ─► balance ───┘   (Android's mixer, low-latency path)
```

- The **TV is the master clock**. Several times a second the app compares the Chromecast position
  with the local audio and re-aligns the audio if it drifts more than ~180 ms. Use the *TV sync*
  slider to fine-tune lip sync, because the TV's own picture processing adds delay.
- The mic path is `AudioRecord(VOICE_PERFORMANCE)` → DSP → a low-latency `AudioTrack`. On wired or USB
  output the voice delay is a few tens of milliseconds.
- **Bluetooth adds 150–300 ms** to the voice. The app detects this and warns you. For a party, plug
  the phone into a speaker or into the TV/soundbar's aux input with a cable, or use a USB-C audio adapter.
- Without a Chromecast, everything plays on the phone (video on screen, same mixer).

## Build
Requirements: JDK 17+ and the Android SDK (platform 35, build-tools 35.0.0).
```bash
./gradlew assembleDebug
```
The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

**Prebuilt APKs:** every push to `main` is built by GitHub Actions. Download the APK from the run's
*Artifacts* section on the Actions tab. Pushing a tag like `v1.0` also publishes a GitHub Release with
the APK attached. Install it with `adb install` or by
copying it to the phone. minSdk is 26 (Android 8). The phone and the Chromecast must be on the same Wi-Fi.
The phone can also run a hotspot that the Chromecast joins.

## Code map
| Path | What |
|---|---|
| `yt/YouTubeRepo.kt` | search, playlists, stream picking (H.264 MP4 ≤ chosen height + original-language audio) |
| `yt/Http.kt` | chunked range fetching of googlevideo streams (avoids throttling) |
| `server/MediaServer.kt` | in-app HTTP server with Range support; serves files or proxies YouTube to the TV |
| `player/Karaoke.kt` | engine: queue, local/Cast modes, TV↔phone sync |
| `audio/MicMonitor.kt` | real-time mic amplifier, echo, balance, level meter, output-route detection |
| `audio/GainBalanceAudioProcessor.kt` | music gain/balance inside ExoPlayer |
| `download/Downloads.kt` | size estimation, download queue, resume, library on disk |
| `ui/*` | Compose UI: Sing (player + mixer), Find, Queue, Library (+ settings) |

## Caveats
- Downloading YouTube videos or playing them without ads is against YouTube's Terms of Service.
  Use the app for personal use, and only with content you have the right to use.
- YouTube changes often. When extraction breaks, update `NewPipeExtractor` in `app/build.gradle.kts`.
- NewPipeExtractor is licensed under GPL-3.0, so a distributed build of this app must be GPL-3.0 too.

## License
KaraokeCast is free software: you can redistribute it and/or modify it under the terms of the
GNU General Public License as published by the Free Software Foundation, either version 3 of the
License, or (at your option) any later version. See [LICENSE](LICENSE).
