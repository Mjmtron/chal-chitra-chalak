# चलचित्र चालक (OmniPlayer) — Phase 3

A from-scratch Android video/audio player: Media3 ExoPlayer under the hood, YouTube-style gesture
controls, Picture-in-Picture, and now direct YouTube downloading.

## Opening the project
1. Android Studio → **Open** → select the project folder (not a specific file).
2. Let it sync Gradle (it will offer to generate the Gradle wrapper — accept that; the wrapper
   jar isn't included in this handoff since it's a binary file).
3. Run on a device/emulator with API 24+. PiP requires a real device or emulator running API 26+.
4. The YouTube download feature needs network access, obviously — no extra setup beyond the
   Gradle sync (it pulls NewPipeExtractor from JitPack, see `settings.gradle.kts`).

## What's implemented

**Playback** — Media3 ExoPlayer, covers MP4/MKV/WebM/MP3/AAC/FLAC/OGG/WAV/AMR and most other
common formats out of the box. Opens via Share/Open-with from other apps, or from the local
video grid on the home screen.

**Gestures** (`PlayerGestureController.kt`): double-tap seek ±10s, long-press 2x speed, vertical
swipe for brightness/volume, horizontal swipe to scrub, pinch to zoom (1x–3x). Single tap toggles
controls.

**Top bar**: subtitle/audio track pickers, Next (playlist-aware), aspect-ratio cycle
(Fit/Crop/Stretch), manual rotate toggle (device auto-rotate also works normally).

**Picture-in-Picture**
- Triggered automatically when Home is pressed mid-playback.
- 3 action buttons: **Audio-only** (stops rendering video, keeps audio playing — toggles back to
  a video icon to switch back), **Play/Pause**, **Next**.
- No dedicated Exit button — closing the PiP window is the system's own swipe-to-dismiss
  behavior, and the "settings"/"expand" controls in the window's corner are drawn by Android
  itself, not this app.
- Actions rebuild live so icons never go stale (e.g. play↔pause, audio-only↔video).

**YouTube download** (`com.mike.omniplayer.download` package)
- FAB on the home screen → paste a YouTube link → fetches every available stream via
  NewPipeExtractor (same library NewPipe itself uses) → picker dialog listing **all quality/format
  options**: progressive (video+audio combined, usually up to 720p), video-only DASH streams
  (needed for 1080p+, silent), and audio-only.
- Downloads land in the public **Downloads** folder via Android's `DownloadManager`, which also
  gives you a native progress notification, background/retry handling, and needs no runtime
  permission at all on Android 10+ (only pre-10 devices need the legacy write permission, which is
  requested automatically).
- Ported from the reference implementation you provided (`YouTubeExtractor.kt`,
  `NewPipeDownloader.kt`) — same approach, repackaged under `com.mike.omniplayer.download`, minus
  the Instagram/multi-platform routing since only YouTube was asked for here.
- **Worth knowing**: this reaches YouTube's video streams directly rather than through its
  official API, which sits outside YouTube's Terms of Service — the same territory NewPipe and
  yt-dlp operate in. Same caveat as your original code's comments: YouTube changes its defenses
  periodically, so if extraction ever fails or only returns low resolutions, check for a newer
  NewPipeExtractor release at https://github.com/TeamNewPipe/NewPipeExtractor/releases (the
  version pinned in `build.gradle.kts`, v0.26.0, will go stale over time like any dependency).

## Not yet built
- "Browse other videos while this one keeps playing full-screen" (the i-button ask) — needs a
  floating/bottom-sheet browse UI layered over the still-playing `PlayerView`.
- Resume-position memory per file.
- External subtitle file loading (`.srt`/`.vtt`) — currently only reads tracks already embedded
  in the file.
- True "plays absolutely anything" coverage via a self-built FFmpeg extension (Google doesn't
  publish this one to Maven Central — see comment in `build.gradle.kts`).
- Download picker doesn't show file size (NewPipeExtractor doesn't hand back a reliable size for
  DASH streams up front) or thumbnail preview — easy to add if you want it.

## Suggested next step
Build and run, test the YouTube download against a few different videos (a normal upload, a Short,
something with 1080p+ available) to see how the quality list looks in practice, and try PiP with
the new Audio-only button. Tell me what feels off before we tackle browse-while-playing.
