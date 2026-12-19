# VidGrab: save videos on Android

A small Android app (Android 7.0+) that downloads videos from vidara.so, DoodStream, TikTok, Instagram, Facebook, X (Twitter), Threads, Reddit, Pornhub and other sites
that play plain MP4 or HLS video in the browser.

## Install
1. Download the newest `VidGrab-<version>.apk` (from a GitHub Actions run of this repo) onto your phone.
2. Open it. Android asks you to allow installing from this source, so allow it.

## Use
- **From another app:** in TikTok, Instagram, X, Reddit or your browser, tap **Share** on a post and pick **VidGrab**.
  A panel opens over the app you're in. It plays the page while it looks for the video, then shows the post's
  cover, title and caption with the qualities on offer. Tap **Save video** (or pick **Sound only**) and the panel
  closes. The download carries on in the notification.
- **From VidGrab:** paste a link in the box at the top and tap **Find**. The same panel opens.
- **Browse:** tap **Browse** for a normal browser inside VidGrab, with ads blocked. When a page plays a video,
  a **Save** bar appears at the bottom and opens the same panel. On feeds (TikTok, Reels) it saves the video on screen.
  Typing words instead of a link in the box at the top searches for them (DuckDuckGo).
- If nothing is found after a few seconds, tap play on the page in the panel (close any ad first).
  Sites that need you to log in: tap **Open full page to log in**.
- VidGrab opens on your saved videos: thumbnails with their length, newest first. A red line fills under a video
  while it downloads. Tap a video to play it, or the **⋮** button to share it, read or copy its caption, delete it,
  or try a failed download again.
- Everything is saved to **Download/VidGrab** (videos, sound files, captions and subtitles). Videos also show up in your gallery.
- **Settings** has the default quality, Wi-Fi only, captions, subtitles, file names, and **Show debug info** for
  reporting a site that doesn't work (no cookies or passwords in it).

## What's in 4.4.1
- **Download speed**: the download notification and the library tile now show how fast the video is coming in,
  e.g. "36.1 MB (part 9/16) · 56% · 2.4 MB/s". It's measured over the last few seconds, so it follows the
  connection as it speeds up or slows down, and starts over when the sound file begins.

## What's in 4.4
- **Select several videos in the library**: long-press a video, or tap **Select** beside "Clear list", then tap
  more videos to add them. The bar at the bottom deletes them from your phone, removes them from the list (the files
  stay in Download/VidGrab), shares them together, or marks them watched or not watched (under ⋮). **Select all**
  picks every finished, failed and paused item; downloads still running keep their own Pause and Cancel. Back or
  **Done** ends the selection.

## What's in 4.3.1
- **Video length on the Save panel**: each quality now shows the video's length beside its size, e.g. "~1.2 GB ·
  24:31". Sound only shows the length too. The length comes from the stream's playlist (HLS), its manifest (DASH) or
  the file's header (plain MP4). When a source doesn't say, only the size is shown. "All found" lists it as well.

## What's in 4.3
- **Downloads play in other players**: videos that played in VidGrab but stalled in Google Photos, Google's video
  player and Telegram (they showed the length but never started) are now saved in a standard MP4. VidGrab's player
  uses Android's built-in engine, which forgave how Android's own muxer wrote these files; most other players use
  Media3, which didn't. Downloads are now written with Media3's MP4 writer instead, with the video's index at the
  start of the file so it can start playing straight away. Nothing is re-encoded: same frames, same sound, same
  quality. This covers HLS (TS and fMP4), separate video and sound streams, and sound-only saves.
- **Fix for other players**: for videos saved before 4.3, hold the video in the library > Fix for other players. It
  rebuilds the file the same way and replaces the old one. Its watched mark and subtitles stay.

## What's in 4.2.2
- **Check file reads the video's index**: for videos other players open (they show the length) but won't start,
  Check file now lists per track the keyframes, the picture reordering table, edit lists, where each track's data
  sits in the file, and the first picture frames with their times. That's enough to tell why a player is stuck.

## What's in 4.2.1
- **Check file**: hold a saved video in the library > Check file. It shows what the phone's media library lists for
  the file (type, size, whether it's still marked as being written, whether it's in the video library that
  galleries and players read), whether the file's contents are whole, and what Android's own media reader finds
  inside. It also goes into Debug info. For videos that play in VidGrab but not in other players.
- **Open in another app** and **Share** hand other apps the file's address in the phone's video library
  (content://media/.../video/media/...) instead of its Downloads address, which some players don't accept. So does
  tapping the "Saved" notification.

## What's in 4.2
- **Previews on later pages, take 5**: Debug info showed the expired preview addresses on /video pages run out on
  different days for different videos on the same page, and that a plain WebView identity got the same. That
  points at addresses the site saved on the phone the first time you scrolled past each video. VidGrab keeps
  sites' data so you stay logged in, so it kept those too. Now, when a fresh load still has expired addresses,
  VidGrab clears what that one site stored (local storage, databases, offline copies; cookies stay, so you stay
  logged in) and loads the page again. Debug info first counts how many saved entries held video addresses.
  Menu > Clear cached pages does the same for the open site.
- The browser-identity test from 4.0.1 is gone: it was tried and made no difference.
- **Debug info fits in a message**: the log now comes first, and the list of files found on the page is summed up
  ("82 more: 360p, picture only") instead of listing every hover preview. A long page no longer pushes the log out.
- **Thumbnails aren't videos**: pictures an image server cuts from a video (Pornhub's .../original_1.mp4/plain/rs:fit:...)
  are no longer listed as video files.

## What's in 4.1
- **An ad blocker that blocks ads**: the old one knew about 60 ad servers. It now uses EasyList and EasyList Adult
  (the lists ad blockers like uBlock Origin use): about 50,000 ad servers, ad addresses on normal sites (such as
  Pornhub's own /_xa/ads), and rules that hide each site's ad boxes. On sites that send ads over a live connection
  (Pornhub, YouPorn, RedTube, Tube8), the page's WebSockets are switched off. Video servers are never blocked,
  and a site's own pages never are. Debug info lists, per page, how many requests were blocked and how many
  hiding rules applied. The lists are rebuilt with `python3 tools/adlists.py`.

## What's in 4.0.1
- **Every quality on Pornhub**: the site gives each quality its own playlist and its player loads only one, so
  the Save panel offered a single quality (often 1080p). VidGrab now reads the qualities the page lists and puts
  them all on one row, each with its size.
- **Previews on later pages, take 4**: other WebView-based downloader apps get fresh preview addresses where
  VidGrab got expired ones. VidGrab tells sites it is Chrome; those apps say they are a plain Android WebView.
  When a site still sends expired addresses after a fresh load, VidGrab now loads the page once more with the
  plain WebView identity. If that works, it keeps using that identity on that site; if not, it goes back to the
  usual one and Debug info says the identity wasn't the cause. Each Browse page line in Debug info names the
  identity used.

## What's in 4.0
- **Picks up where you stopped**: videos a minute or longer reopen at the spot you left them, with a
  "Start over" button for a few seconds. A video counts as watched once you reach 90% (or the last 10 seconds).
  Library tiles say "Watched" or how much is left, and the red line under each one shows how far you got.
  Hold a saved video for Mark as watched / not watched.
- **Player gestures**: double-tap the left or right side to skip back or ahead 10 seconds (tap again to add
  more), double-tap the middle to pause. Swipe up or down on the left edge for brightness, on the right edge for
  volume. Next and previous now swipe from the middle of the screen only.
- **Faster downloads**: files of 8 MB or more are fetched over 4 connections at once when the server allows it,
  and fall back to one connection when it doesn't.
- **Queue controls**: hold a download to Pause it, or move a waiting one up or down the queue. Paused file
  downloads keep what they already fetched and continue from there when you tap them. Streams (HLS, DASH)
  start again from the beginning when resumed.
- **Find in page**: browser menu > Find in page, with a match count and previous/next. Back or Done closes it.
- **Save image**: hold any picture in the browser to save it to Download/VidGrab, or copy its address.

## What's in 3.10.3
- **No pointless reloads**: once a site is seen sending expired video addresses even on a fresh load (Pornhub's
  page 2 onward does this: its own servers hand out an old copy), VidGrab stops reloading that site's pages
  for it until the app is closed or you use Clear cached pages.

## What's in 3.10.2
- **Previews on later pages, take 3**: Debug info showed that page 2 and later handed out preview addresses that
  had expired hours or days earlier, so the video server refused them (HTTP 472), while the home page's were
  fresh. When a Browse video is refused and its address has expired, VidGrab now clears WebView's saved copies
  of pages and loads the page again, once. If the fresh page still has expired addresses, Debug info says the
  site sent them.
- **Clear cached pages** in the browser menu does the same by hand. Logins, history and bookmarks are kept.

## What's in 3.10.1
- **Better video checks in Debug info**: a failing video's check now says whether the address's token has
  expired by the phone's clock and, if the address names one, the first half of the internet address it is
  tied to (never the token itself). The first videos that do play on each page are logged the same way, so a
  page whose previews work can be compared with one whose previews are refused.

## What's in 3.10
- **Download sizes**: every quality button in the share panel shows how big the download is, and so does the
  Save button ("Save 1080p video · 148 MB"). Plain files show the size the server reports. For streams the
  size is worked out from the stream's bit rate and length, so it is marked "~" (about). A size that can't be
  known, such as a live stream or sound cut from a stream, isn't shown, rather than guessed. Photo posts show
  the total of all photos, and "All files found" lists each file's size.
- **Video checks in Debug info**: when a video on a Browse page fails, VidGrab asks the server for that file's
  first byte the same way the page did (through Private DNS when it's on) and logs the answer, such as
  "HTTP 206, video/mp4" or "HTTP 403". Private DNS also logs sites it couldn't connect to. This tells apart a
  server refusing the file from WebView failing to play it.

## What's in 3.9.2
- **Player fixed**: the player crashed as soon as it opened (since 3.7). It now opens, and a new automated
  test opens every screen on each build so a crash like this can't ship again.
- **Crash reports**: if VidGrab ever closes unexpectedly, the next time you open it you can **Save to Downloads**
  (a .txt in Download/VidGrab) or **Share** the report. It's also in Settings > Crash reports. The report has the
  error and VidGrab's recent log (page addresses without their query part, no logins or passwords); nothing is
  sent unless you send it.

## What's in 3.9.1
- **Previews on later pages**: Android's WebView keeps only a limited number of video players alive for the whole
  app, and thumbnail pages can create one per hover preview. Browse now frees a page's players when you leave it,
  and frees players a page removes, so previews and videos keep working page after page.
- **Debug info** now records Browse's video errors and the pages opened (addresses without their query part), so a
  site that still won't play can be diagnosed: Settings > Debug info > Copy.

## What's in 3.9
- **Hover previews in Browse**: pages can now start their own videos, as in Chrome. Before, Android's WebView
  blocked a page's videos until you had tapped that page, so thumbnail previews stopped working on new pages.
- **Lighter video finder**: on long thumbnail pages it reports each video once and reads the whole page less
  often, so scrolling stays smooth.
- **Organize bookmarks**: in **⋮ > Bookmarks**, hold a bookmark to **Move up**, **Move down**, **Move to top**,
  **Put in folder** (pick one or make a new one), rename or remove it. Folders are listed A to Z after the
  bookmarks that aren't in one; hold a folder's name to rename it or remove it (its bookmarks stay).
- **VidGrab home** button (the house, left of the address bar, also in ⋮) goes straight back to your saved
  videos from any page. Your open tabs are kept for next time.

## What's in 3.8
- **Subtitles in the player**: subtitles VidGrab saved with a video turn on by themselves (in your phone's language
  when there is one). Tap **CC** to switch tracks, turn them off, **Load subtitle file** (any .srt or .vtt on your
  phone), or **Adjust timing** in half-second steps when they run early or late. VidGrab remembers your choice per video.
- **Convert**: saved videos' ⋮ menu and the player have **Convert**. Pick MP4 (plays everywhere), Smaller (H.265,
  shown only when your phone can make it) or Sound only; a smaller size (1080p, 720p, 480p; never larger than the
  original); and keep or mute the sound. The new file goes next to the original in Download/VidGrab and shows in your
  list with its progress. It runs in the background, and the player offers **Convert to MP4** when a file won't play.
- **App icon shortcuts**: long-press the VidGrab icon for **Paste link**, **Browse** and **Play latest**.
- **Page bookmarks**: tap **☆** in Browse's address bar to bookmark the page (it turns red); tap again to remove it,
  hold it to rename. **⋮ > Bookmarks** (or **All bookmarks** on the start page) lists them all, with search;
  hold one to rename it, ✕ removes it.

## What's in 3.7
- **Copied links**: copy a post's link in any app, open VidGrab, and a card offers to save it (Settings > Offer copied links).
- **Photo posts**: TikTok photo posts, Instagram and Threads carousels, X and Reddit picture posts offer
  **N photos**. Each picture is saved to Download/VidGrab, numbered in post order. On Instagram VidGrab steps
  through the carousel itself, since later pictures only load when you swipe to them.
- **Player**: tap a saved video to watch it in VidGrab, with its caption underneath, Share and Copy caption.
  Swipe up for the next video, down for the previous one. **Open in app** hands it to your usual player.
- **Bookmarks** (⋮ > Add bookmark) on Browse's start page, and **Desktop site** per tab.
- **Address bar at the bottom** for one-handed use (Settings > Browse).
- **Updates**: VidGrab checks GitHub Releases twice a day and offers new versions (also Settings > Check for updates).
  Android asks once to let VidGrab install updates. Each push to main publishes a release.

## What's in 3.6
- **Copy caption** button in the share panel copies the whole caption. Tap the caption to read all of it.
  Saved videos' ⋮ menu also has **Copy caption**.
- TikTok captions are read in full from the page's data, not the shortened text on screen, and the
  page's "See more" / "more" buttons no longer end up in captions.

## What's in 3.5
- Browse's address bar has a reload button (it stops loading while a page loads) and shows load progress in
  numbers next to the red line, from the moment you open an address.
- A page that can't be reached says why, with **Try again**, instead of staying blank.
- Site logins are written to storage right after each page loads, so you stay signed in even if Android closes the app.

## What's in 3.4
- **Tabs** in Browse: the box with a number next to the address opens your tabs. Long-press a link for
  **Open in new tab** or **Copy link**. Tabs stay open between visits.
- **History**: the ⋮ menu's **History** lists pages you opened in Browse by day, with search and per-page removal.
  The start page shows your last few pages. History stays on your phone.
- **Private DNS** (Settings, or Browse's ⋮ menu): Browse and the share panel look up sites over encrypted DNS
  (DNS-over-HTTPS) with Cloudflare, Google, Quad9, AdGuard or your own address, instead of your network's DNS.
  HTTPS pages stay encrypted end to end; downloads still use the phone's normal DNS. Needs an up-to-date Android System WebView.
- New look: the newest video is shown large, titles sit on the video frame, bolder headings, and a red record
  light marks VidGrab and anything you can save.

## What's in 3.2
- **Pornhub**: its regional domains and video servers count as one site, titles drop "- Pornhub.com",
  and its site description isn't saved as a caption. The site may ask you to confirm your age, or be blocked
  where you live: use **Open full page to log in** to answer its age prompt. Only save videos you have the right to keep.

## What's in 3.1
- **Browse**: a built-in browser with ad blocking and a Save bar that appears when a page plays a video.

## What's in 3.0
- **Ad blocking** in the player (on by default, in Settings): ads, pop-unders and trackers from known ad networks never load.
- Share-first design: the panel above replaces the old screen with its player and list of found files.
  Every file the page used is still listed under **All files found on this page**.
- Saved videos as a thumbnail grid. Finished videos use a frame from the file; downloads in progress use the post's cover image.

### Quality
- The panel shows one button per quality the stream or post offers (1080p, 720p, ...), plus **Sound only**.
  Your Settings choice decides which one starts selected.
- The app saves what the site offers; it can't make a video better than the source.

### DoodStream
- DoodStream jumps between mirror domains (dood.to, d000d.com, ds2play.com, ...). Those hops are allowed,
  while script and tap redirects (ads) are still blocked.
- Its video links have no file extension; the app catches them when the player starts loading the video.
  Close the ads and tap play in the player (use **Open full page to log in** if the player is small).

### TikTok, Instagram, Facebook, X, Threads and Reddit
- Short links (`vm.tiktok.com`, `instagr.am`, `fb.watch`, `facebook.com/share/v/...`, `t.co`) work, as do
  `twitter.com` and `x.com`, `threads.net` and `threads.com`.
- Reddit: `reddit.com` (www/old/new), `redd.it` and `/s/` share links work. Reddit offers each video as an HLS
  stream, a DASH stream and loose per-quality files; VidGrab keeps one stream entry with sound merged in.
- X streams list each quality separately; VidGrab shows one entry ("Stream · up to 1080p") and lets you pick.
- If the site asks you to log in, tap **Open full page to log in** and log in there. The app remembers it.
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
