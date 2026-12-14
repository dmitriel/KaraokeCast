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
- **Mics & speakers, any number at once** (Sing → *Mics & speakers*): tick every mic and speaker you
  want to use, including phone mic, wired headset, USB mics/interfaces, **Bluetooth speakers and
  headphones**, **Bluetooth headset mics**, HDMI and line out. Each mic has its own level and balance.
  For each speaker you choose whether it plays the mic, the music or both, and set its own level and a
  music delay to line it up with the others. Devices that connect or disconnect are picked up
  automatically, and every device shows a live status.
- **Voice-delay test** (Mics & speakers → *Measure voice delay*): choose a mic and a speaker. The app
  plays 6 short chirps and finds them in the mic recording, then shows the real mic → speaker delay in
  ms with a verdict. It runs exactly the live mixer's audio path, so the number is what a singer hears.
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

- **Two TV sound modes** (Mix card → *TV sound*, while casting):
  - *Phone mixes* (default): the TV gets a video-only stream, so it is silent. The phone mixes the song
    and the voice, with full control over levels, balance and speakers.
  - *TV plays the song*: the Chromecast gets the video **with** sound and plays the song itself. The phone
    is a straight mic amplifier (gain, EQ, echo) to its speakers. The music level slider sets the TV
    volume. Streamed songs use YouTube's combined stream, often 360p only. Downloaded songs are joined
    on the phone into one MP4 (no re-encoding) at full quality, the first time they're cast this way.
- **Voice EQ**: an 80 Hz low cut, plus bass (150 Hz shelf), presence (2.5 kHz) and air (8 kHz shelf),
  ±12 dB each. It runs in the native mixer, in both modes.
- The **TV is the master clock**. Several times a second the app compares the Chromecast position
  with the local audio and re-aligns the audio if it drifts more than ~180 ms. Use the *TV sync*
  slider to fine-tune lip sync, because the TV's own picture processing adds delay.
- The **voice path is native C++ on [Oboe](https://github.com/google/oboe)** (AAudio, MMAP exclusive
  "fast path" where the phone allows it). Everything happens in one real-time callback of the main
  speaker: read every mic (stale mic audio is dropped), mix, and write every speaker. No extra threads
  or queues. Streams open at the main speaker's native rate, so USB devices don't get resampled when
  they don't need it. Oboe's latency tuner keeps each speaker's buffer at the minimum and only grows
  it after a glitch. Each speaker's status shows its path, buffer and glitch count. On a wired or USB-C
  adapter the voice delay is typically 10–25 ms, depending on the phone.
- **Performance settings.** While the mic is live the app keeps the screen on and asks Android for
  sustained CPU performance plus an audio CPU boost (ADPF hint). A foreground service holds a CPU wake
  lock and a low-latency Wi-Fi lock for the Cast stream. The first time the mic starts, the app asks to
  be exempt from battery optimization, so Android doesn't throttle it with the screen off. The same
  option is in *Mics & speakers*.
- **Several outputs at once.** The live voice mix goes to every chosen speaker from the same callback.
  Speakers on a different clock (e.g. Bluetooth) can glitch now and then as the clocks drift. Each
  extra output that plays music gets its own audio player. That player stays within ~20 ms of the main
  clock (the TV, or the phone's video player) by nudging its playback speed, or by seeking when it's far off.
- **Several mics at once.** All mics are read inside the same callback. Whether a phone can record from two mics at the same time depends on its hardware. USB mics plus the
  phone's own mic usually work. When Android won't open a mic alongside the others, its status line says so.
- **Bluetooth mics** only work in the headset's "call mode" (SCO / LE Audio). While one is in use, that
  headset plays low-quality mono audio, and the app warns about this.
- **Bluetooth adds 150–300 ms** to the voice. The app detects this and warns you. For a party, plug
  the phone into a speaker or into the TV/soundbar's aux input with a cable, or use a USB-C audio adapter.
- Without a Chromecast, everything plays on the phone (video on screen, same mixer).

## Build
Requirements: JDK 17+ and the Android SDK (platform 35, build-tools 35.0.0, NDK 27.2.12479018, CMake 3.22.1).
```bash
./gradlew assembleDebug
```
The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. The native mixer core also has host
tests that need no device:
```bash
g++ -std=c++17 -O2 -Iapp/src/main/cpp app/src/main/cpp/tests/core_test.cpp -o core_test && ./core_test
```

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
| `player/Karaoke.kt` | engine: queue, local/Cast modes, TV↔phone sync, music on several speakers |
| `audio/LatencyTest.kt` | chirp-based mic → speaker delay measurement (unit-tested detector) |
| `cpp/Engine.cpp` | Oboe streams: full-duplex callback, latency tuning, device status, JNI |
| `cpp/MixerCore.h` | real-time mix: per-mic level/balance, echo, master gain/balance, meters, latency-test mode |
| `audio/NativeAudio.kt` | JNI bridge to the engine |
| `download/TvMux.kt` | joins a download's video + audio into one MP4 for "TV plays the song" mode |
| `audio/LiveMixer.kt` | picks devices for the engine, Bluetooth mic links, settings and status for the UI |
| `ui/Performance.kt` | keep-screen-on, sustained performance, battery-optimization exemption |
| `audio/AudioDevices.kt` | live list of mics/speakers (USB, wired, Bluetooth, HDMI…) |
| `audio/BluetoothCallAudio.kt` | turns on a Bluetooth headset's mic link (SCO / LE Audio) |
| `data/Routing.kt` | which devices are on and their per-device settings |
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
