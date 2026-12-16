# VidGrab: save videos on Android

A small Android app (Android 7.0+) that downloads videos from vidara.so, DoodStream, TikTok, Instagram, Facebook, X (Twitter), Threads, Reddit and other sites
that play plain MP4 or HLS video in the browser.

## Install
1. Download the newest `VidGrab-<version>.apk` from this folder onto your phone.
2. Open it. Android asks you to allow installing from this source, so allow it.

## What's in 2.0
- **Downloads screen**: every download with progress, plus Open, Share, Retry, Cancel and Delete. History is kept.
- **Settings**: default quality (ask / best / up to 720p / smallest), Wi-Fi only, subtitles, file naming.
- **♪ button**: save only the sound as an M4A file.
- **Faster, sturdier downloads**: 3 stream pieces at a time, automatic retries, and resume after a dropped connection.
- **DASH (`.mpd`) streams**, with quality choice. DRM-protected and live streams are refused.
- **Subtitles**: HLS/DASH WebVTT tracks are saved as `.srt` next to the video.
- **Captions**: the post text (TikTok, Instagram, Facebook…) is saved as a `.txt` next to the video; view or copy it under Downloads.
- **Debug info** button: copies a report (no cookies or tokens) to send when a site doesn't work.

## Use
- Copy a video link, open VidGrab and tap **Paste link**. You can also tap **Share → VidGrab** in your browser.
- The app opens the page in its built-in player and detects the video stream. If nothing shows up after a few
  seconds, tap ▶ in the player (close any ad first).
- Tap **Download**. For streams you can choose the quality. Progress shows in the notification, and you can leave the app.
- Everything is saved to **Download/VidGrab** (videos, sound files and subtitles). Videos also show up in your gallery.

### Quality
- Streams (HLS) with several qualities: a **Choose quality** list appears when you tap Download.
- MP4 files: each item is labelled with its resolution (e.g. "720p · video with sound") and the best is listed first.
- The app saves what the site offers; it can't make a video better than the source.

### DoodStream
- DoodStream jumps between mirror domains (dood.to, d000d.com, ds2play.com, ...). Those hops are allowed,
  while script and tap redirects (ads) are still blocked.
- Its video links have no file extension; the app catches them when the player starts loading the video.
  Close the ads and tap play in the player (use **Bigger player** if needed).

### TikTok, Instagram, Facebook, X, Threads and Reddit
- Short links (`vm.tiktok.com`, `instagr.am`, `fb.watch`, `facebook.com/share/v/...`, `t.co`) work, as do
  `twitter.com` and `x.com`, `threads.net` and `threads.com`.
- Reddit: `reddit.com` (www/old/new), `redd.it` and `/s/` share links work. Reddit offers each video as an HLS
  stream, a DASH stream and loose per-quality files; VidGrab keeps one stream entry with sound merged in.
- X streams list each quality separately; VidGrab shows one entry ("Stream · up to 1080p") and lets you pick.
- If the site asks you to log in, tap **Bigger player (for logging in)** and log in there. The app remembers it.
- Instagram and Facebook often keep picture and sound in separate files. VidGrab labels each item ("Video only",
  "Sound only", "Video with sound") and merges the sound into the video automatically. If it says no sound
  was found, let the video play with sound for a few seconds, then tap Download again.
- These sites change their websites often, so support is best-effort.
- Not supported: YouTube (its streams are protected and downloading is against its terms; the app tells you so),
  DRM services (Netflix etc.), DASH-only (`.mpd`) sites.

## How it works
- `MainActivity`: a WebView loads the link, blocks pop-ups and ad redirects, and records the media requests
  the player makes (`.m3u8` / `.mp4`), with the Referer, User-Agent and cookies the player used.
- `MediaUtil.kt`: recognises media URLs, removes byte-range pieces from URLs, matches sites, and reads which tracks an MP4 has.
- `Hls.kt`: an HLS playlist parser and downloader (master/media playlists, AES-128, byte ranges, fMP4, separate audio).
- `Remuxer.kt`: rewraps the stream into a normal MP4 with Android's MediaExtractor/MediaMuxer, without re-encoding.
- `Dash.kt`: DASH manifest parser (templates, timelines, segment lists) and downloader.
- `Subtitles.kt`: merges WebVTT pieces and converts them to SRT.
- `DownloadService`: a foreground service that downloads one video at a time and saves it via MediaStore.
- `DownloadStore`, `DownloadsActivity`, `SettingsActivity`, `Prefs`, `DebugLog`: history, screens, settings, debug report.

## Build
```
./gradlew testDebugUnitTest assembleRelease   # needs the Android SDK (platform 35)
```

### Signing (keep updates installable)
Android only installs an update if it is signed with the same key as the installed app.
- Locally: put the key in `signing/vidgrab-release.jks` and its passwords in `signing/keystore.properties`
  (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`). The `signing/` folder is git-ignored.
- On GitHub: the **VidGrab Android** workflow builds and tests on every push and uploads the APK (named `VidGrab-<version>`) as an artifact.
  It signs with the permanent key when these repository secrets are set: `VIDGRAB_KEYSTORE_B64` (the .jks file,
  base64), `VIDGRAB_KEYSTORE_PASSWORD`, `VIDGRAB_KEY_ALIAS`, `VIDGRAB_KEY_PASSWORD`.
- Without the key, builds fall back to a throwaway key and won't install over an existing VidGrab.

Only download videos you have the right to save, and respect the site's Terms of Service.
