# ReelGrab

Headless, zero-UI personal Android share-target and link-handler app that receives Instagram Reel/Post URLs, resolves the highest-quality stream (progressive MP4 or lossless DASH video+audio mux), and downloads directly into the public `Download/` folder via `MediaStore`.

## Key Features
- **Zero launcher icon / zero visible UI**: does not appear in the app drawer (`Theme.NoDisplay`, `excludeFromRecents`, no `LAUNCHER` category).
- **Fast cold start**: no `ContentProvider` auto-initializers (AndroidX Startup disabled), lazy off-main `AppContainer` & `OkHttpClient` initialization, immediate `startForegroundService()` handoff.
- **URL sanitisation (`parse/ReelUrlParser`)**: strips tracking query parameters (`igsh`, `igshid`, `utm_*`, `img_index`), unwraps `l.instagram.com/?u=...` and Google AMP links, handles username-prefixed paths, and follows `/share/...` redirects without downloading bodies.
- **Pluggable extractor chain (`resolve/ReelResolver`)**:
  1. `GraphQlReelExtractor` (logged-in `/api/v1/media/{id}/info/` if cookies present, else anonymous Polaris GraphQL + legacy GraphQL fallback)
  2. `EmbedPageExtractor` (`/reel/{shortcode}/embed/captioned/`)
  3. `WebMetadataExtractor` (desktop webpage `data-sjs` Relay cache + `og:video`)
- **Fast downloads (`download/ChunkDownloader`)**: 4–8 parallel HTTP Range chunks written via positional `FileChannel`, per-chunk retries, intra-job resume, `Content-Length` verification, deduplication, and `Semaphore(2)` concurrency cap.
- **Lossless DASH muxing (`download/MediaMuxerHelper`)**: uses Android's built-in `MediaExtractor` + `MediaMuxer` (stream copy, no re-encoding, zero extra dependencies).

---

## Project Layout
```
app/src/main/java/com/reelgrab/app/
├── ReelGrabApp.kt                 # StrictMode (debug) + lazy AppContainer
├── di/AppContainer.kt             # Manual DI container
├── entry/ShareReceiverActivity.kt # Invisible ACTION_SEND / ACTION_VIEW trampoline
├── parse/                         # Pure Kotlin URL sanitizer, ShortcodeCodec, ShareLinkResolver
├── resolve/                       # ExtractorConfig, CookieStore, GraphQL/Embed/Web extractors, MediaSelector
├── download/                      # ChunkDownloader, MediaMuxerHelper, DownloadJobRunner, DownloadService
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
- **SDK version**: controlled by a single constant `androidSdk` in [gradle/libs.versions.toml](file:///Users/demo/Downloads/ReelGrab/gradle/libs.versions.toml) (used for both `compileSdk` and `targetSdk`), with `androidMinSdk = "31"`.
- **Signing**: `scripts/ensure-keystore.sh` creates `keystore/reelgrab-release.jks` and `keystore.properties` (git-ignored) on first build. Override defaults with `REELGRAB_STORE_PASSWORD`, `REELGRAB_KEY_ALIAS`, `REELGRAB_KEY_PASSWORD`.

---

## Permissions & Notifications (Android 13+)

No storage permissions are requested or required (`MediaStore.Downloads` with `IS_PENDING` handles scoped writes cleanly).

Because the app has no visible UI to show a runtime permission dialog, grant notification permission once via `adb`:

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

Instagram periodically rotates GraphQL persisted query IDs (`doc_id`), client header constants, or JSON field wrappers. All volatile constants live in one file:

- [ExtractorConfig.kt](file:///Users/demo/Downloads/ReelGrab/app/src/main/java/com/reelgrab/app/resolve/ExtractorConfig.kt)

1. **Check `yt-dlp`'s Instagram extractor** (`yt_dlp/extractor/instagram.py`) or inspect a reel request in Chrome DevTools Network tab (`api/graphql`).
2. Update `polarisDocId`, `polarisFriendlyName`, `legacyDocId`, `webAppId` (`X-IG-App-ID`), `asbdId` (`X-ASBD-ID`), or `desktopUserAgent` in `ExtractorConfig.kt`.
3. If Instagram wraps the media payload under a new JSON key in `data` or `<script data-sjs>`, add the field to [InstagramModels.kt](file:///Users/demo/Downloads/ReelGrab/app/src/main/java/com/reelgrab/app/resolve/model/InstagramModels.kt) and [JsonBlobExtractor.kt](file:///Users/demo/Downloads/ReelGrab/app/src/main/java/com/reelgrab/app/resolve/JsonBlobExtractor.kt) (all models use `ignoreUnknownKeys = true`).
4. Verify against saved fixtures with `make test`.

---

## Smoke Testing via `adb`

```bash
# Share-sheet intent (ACTION_SEND)
adb shell am start -a android.intent.action.SEND -t text/plain \
  --es android.intent.extra.TEXT "Check this https://www.instagram.com/reel/Chunk8-jurw/?igsh=abc" \
  com.reelgrab.app/.entry.ShareReceiverActivity

# Link handler intent (ACTION_VIEW)
adb shell am start -a android.intent.action.VIEW \
  -d "https://www.instagram.com/reel/Chunk8-jurw/" \
  com.reelgrab.app/.entry.ShareReceiverActivity

# Check Download/ output
adb shell ls -la /sdcard/Download/
```
