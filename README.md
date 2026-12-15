# ReelGrab

Headless, zero-UI personal Android share-target and link-handler app that receives Instagram, Twitter/X, YouTube, Reddit, and GIF URLs (Giphy, Tenor, Imgur `.gif`/`.gifv`, direct `.gif`), resolves the highest-quality stream or native GIF asset, and downloads directly into the public `Download/` folder via `MediaStore`.

## Key Features
- **Zero launcher icon / zero visible UI**: does not appear in the app drawer (`Theme.NoDisplay`, `excludeFromRecents`, no `LAUNCHER` category).
- **Fast cold start**: no `ContentProvider` auto-initializers (AndroidX Startup disabled), lazy off-main `AppContainer` & `OkHttpClient` initialization, immediate `startForegroundService()` handoff.
- **URL sanitisation (`parse/MediaUrlParser`)**: normalizes Instagram, Twitter/X (`twitter.com`/`x.com`, `t.co`, `fxtwitter`/`vxtwitter`), YouTube (`watch`, `youtu.be`, `shorts`, `live`), Reddit (`comments`, `redd.it`, `/r/*/s/*`, `v.redd.it`, `i.redd.it`), and GIF links (`giphy.com`, `gph.is`, `tenor.com`, `imgur.com/*.gifv`, direct `.gif`); strips tracking query parameters (`igsh`, `igshid`, `si`, `utm_*`, etc.), unwraps Google AMP / redirect wrappers, and resolves short share redirects without downloading bodies.
- **Pluggable multi-platform extractor chain (`resolve/MediaResolver`)**:
  - **Instagram**: `GraphQlReelExtractor`, `EmbedPageExtractor`, `WebMetadataExtractor`
  - **Twitter / X**: `TwitterSyndicationExtractor`, `TwitterGraphQlExtractor` (guest token + optional `auth_token`/`ct0` cookies), `TwitterFallbackApiExtractor` (`api.fxtwitter.com`)
  - **YouTube**: `YouTubeInnerTubeExtractor` (`IOS_PRODUCER` highest-res AVC + `mp4a` DASH mux, `ANDROID` progressive fallback)
  - **Reddit**: `RedditJsonExtractor` (`v.redd.it` DASH + MP4 fallback, `.json` posts, crossposts, external target redirect, native GIFs), `RedditHtmlExtractor` (`<shreddit-player>`)
  - **GIFs**: `GifExtractor` (direct `.gif`, Giphy CDN, Tenor scrape, Imgur `.gif`/`.mp4`) + pure-Kotlin `AnimatedGifEncoder` & `GifTranscoder` (converts silent MP4 loops like Twitter `animated_gif` and short Reddit `is_gif` clips to true `.gif` saved as `image/gif`)
- **Fast downloads (`download/ChunkDownloader`)**: 4–8 parallel HTTP Range chunks written via positional `FileChannel`, per-chunk retries, intra-job resume, `Content-Length` verification, deduplication, and `Semaphore(2)` concurrency cap.
- **Lossless DASH muxing (`download/MediaMuxerHelper`)**: uses Android's built-in `MediaExtractor` + `MediaMuxer` (stream copy, no re-encoding, zero extra dependencies).

---

## Project Layout
```
app/src/main/java/com/reelgrab/app/
├── ReelGrabApp.kt                 # StrictMode (debug) + lazy AppContainer
├── di/AppContainer.kt             # Manual DI container
├── entry/ShareReceiverActivity.kt # Invisible ACTION_SEND / ACTION_VIEW trampoline
├── parse/                         # MediaPlatform, MediaUrlParser, ShortcodeCodec, ShareLinkResolver
├── resolve/                       # ExtractorConfig, CookieStore, MediaSelector, IG/X/YT/Reddit/GIF extractors
├── download/                      # ChunkDownloader, MediaMuxerHelper, AnimatedGifEncoder, GifTranscoder, JobRunner, Service
├── storage/                       # MediaStoreSaver, FilenameResolver, DownloadHistoryStore
├── notify/                        # DownloadNotifier (single channel, tap-to-open, Retry/Re-download)
└── util/ReelLog.kt                # Structured stage-timing logger (tag: ReelGrab)
```

---

## Build, Test, Install, Logs

Prerequisites: JDK 17/21 and Android SDK command-line tools (`ANDROID_HOME` configured or `local.properties`).

```bash
# Run unit tests (JVM, pure Kotlin + MockWebServer)
make test          # or ./scripts/test.sh

# Generate local release keystore (if missing) and build R8-minified signed release APK
make build         # or ./scripts/build.sh

# Install signed release APK via adb and grant POST_NOTIFICATIONS
make install       # or ./scripts/install.sh

# Tail structured stage timings and errors
make logs          # or ./scripts/logs.sh

# Check release APK size
make apk-size
```

### Configuration
- **SDK version**: controlled by a single constant `androidSdk` in [gradle/libs.versions.toml](gradle/libs.versions.toml) (used for both `compileSdk` and `targetSdk`), with `androidMinSdk = "31"`.
- **Signing**: `scripts/ensure-keystore.sh` creates `keystore/reelgrab-release.jks` and `keystore.properties` (git-ignored) on first build. Override defaults with `REELGRAB_STORE_PASSWORD`, `REELGRAB_KEY_ALIAS`, `REELGRAB_KEY_PASSWORD`.

---

## Permissions & Notifications (Android 13+)

No storage permissions are requested or required (`MediaStore.Downloads` with `IS_PENDING` handles scoped writes cleanly).

Because the app has no visible UI to show a runtime permission dialog, enable notifications in **Android Settings -> Apps -> ReelGrab -> Notifications**, or grant the permission once via `adb`:

```bash
adb shell pm grant com.reelgrab.app android.permission.POST_NOTIFICATIONS
```

*(Downloads and saving to `Download/` still complete normally even if `POST_NOTIFICATIONS` is denied.)*

---

## Optional Cookie Setup (Private / Age-Gated Reels)

By default, ReelGrab operates anonymously. To enable downloading reels that require login:

1. Export Instagram cookies in Netscape `cookies.txt` format (or create a file containing a single `Cookie: sessionid=...; csrftoken=...; ds_user_id=...` header line).
2. Push to the app's private `files/` directory:
   - On a rooted / `adb root` device or emulator:
     ```bash
     adb push cookies.txt /data/data/com.reelgrab.app/files/cookies.txt
     ```
   - Or using the debug build (`com.reelgrab.app.debug`) via `run-as`:
     ```bash
     adb shell run-as com.reelgrab.app.debug sh -c 'cat > files/cookies.txt' < cookies.txt
     ```

If the session expires or redirects to login, ReelGrab automatically clears the in-memory `sessionid` and falls back to anonymous extractors.

---

## How to Fix a Broken Extractor

Platforms periodically rotate persisted query IDs (`doc_id`), InnerTube client versions, or JSON field wrappers. All volatile constants live in one file:

- [ExtractorConfig.kt](app/src/main/java/com/reelgrab/app/resolve/ExtractorConfig.kt)

1. Check `yt-dlp`'s corresponding extractor or inspect network requests in DevTools.
2. Update constants in `ExtractorConfig.kt` (`polarisDocId`, `twitterTweetByRestIdEndpoint`, client versions, user agents, etc.).
3. Add tolerant optional fields in the platform extractor / DTO models (all JSON models use `ignoreUnknownKeys = true`).
4. Verify against saved fixtures with `make test`.

---

## Output Filenames & Formats

- Instagram Reels/Posts: `reel_{shortcode}.mp4` (`video/mp4`)
- Twitter / X: `x_{tweetId}.mp4` (`video/mp4`) or `x_{tweetId}.gif` (`image/gif` for `animated_gif`)
- YouTube / Shorts: `yt_{videoId}.mp4` (`video/mp4`)
- Reddit: `reddit_{postId}.mp4` (`video/mp4`) or `reddit_{postId}.gif` (`image/gif`)
- Direct GIF / Giphy / Tenor / Imgur: `gif_{id}.gif` (`image/gif`)

## Smoke Testing via `adb`

```bash
# Instagram share-sheet intent (ACTION_SEND)
adb shell am start -a android.intent.action.SEND -t text/plain \
  --es android.intent.extra.TEXT "Check this https://www.instagram.com/reel/Dgk9J9eT2LH/?igsh=abc" \
  com.reelgrab.app/.entry.ShareReceiverActivity

# YouTube link handler intent (ACTION_VIEW)
adb shell am start -a android.intent.action.VIEW \
  -d "https://youtu.be/dQw4w9WgXcQ" \
  com.reelgrab.app/.entry.ShareReceiverActivity

# Twitter/X animated GIF or video
adb shell am start -a android.intent.action.SEND -t text/plain \
  --es android.intent.extra.TEXT "https://x.com/NASA/status/623160978427936768" \
  com.reelgrab.app/.entry.ShareReceiverActivity

# Direct / Giphy GIF (.gif output)
adb shell am start -a android.intent.action.SEND -t text/plain \
  --es android.intent.extra.TEXT "https://giphy.com/gifs/cat-3o7aCTPPm4OHfRLSH6" \
  com.reelgrab.app/.entry.ShareReceiverActivity

# Check Download/ output
adb shell ls -la /sdcard/Download/
```

---

## License

Licensed under the [GNU General Public License v3.0 or later](LICENSE) (`GPL-3.0-or-later`).
