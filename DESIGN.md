# ReelGrab Design Note

## 1. Background Execution: Foreground `Service` (`dataSync`) vs WorkManager
ReelGrab uses a foreground `Service` (`foregroundServiceType="dataSync"`) started directly from `ShareReceiverActivity.onCreate()` before `finish()` rather than WorkManager.

**Rationale:**
- **Cold-start latency (< 150 ms target):** `WorkManager` requires `androidx.startup.InitializationProvider` (or custom init), Room/SQLite database open, and JobScheduler handoff, adding startup I/O and tens/hundreds of milliseconds before the first network packet leaves the device. Starting a foreground `Service` directly from the invisible entry activity triggers `onStartCommand()` immediately without touching SQLite.
- **APK size (< 2 MB target):** Avoiding `androidx.work:work-runtime-ktx`, Room, and Guava trims > 500 KB and removes ~15 transitive classes/ContentProviders.
- **Android 12–17 compliance:** Calling `startForegroundService()` while `ShareReceiverActivity` is in `onCreate()` (before `finish()`) executes inside the user-initiated foreground launch window, avoiding `ForegroundServiceStartNotAllowedException`. Notification "Retry" / "Re-download" buttons use `PendingIntent.getForegroundService()`, which also carries a system FGS-start exemption. `DownloadService` overrides `onTimeout(startId, fgsType)` (Android 15+) to cancel active coroutines, post a resumable Retry notification, and call `stopSelf(startId)` immediately.

## 2. Entry Activity Lifecycle & Launch Mode
`ShareReceiverActivity` extends `android.app.Activity` directly with `Theme.NoDisplay`, `excludeFromRecents="true"`, `noHistory="true"`, `taskAffinity=""`, and `launchMode="singleTop"`.

- **`singleTop` vs `singleTask`:** With `Theme.NoDisplay` and `finish()` called in `onCreate()`, `singleTask` with a separate `taskAffinity` can still cause a visible task-transition hiccup on newer Android releases when launched from Chrome or Instagram. `singleTop` delivers the intent immediately without spawning a persistent task, and `onNewIntent()` handles any back-to-back share arriving before `onDestroy()`.
- **No Startup `ContentProvider`s:** OkHttp 5's `okhttp-android` bundles `androidx.startup.InitializationProvider` + `PlatformInitializer`. We remove `InitializationProvider` in `AndroidManifest.xml` (`tools:node="remove"`) and invoke `OkHttp.initialize(appContext)` lazily inside `AppContainer.okHttpClient` on `Dispatchers.IO`, keeping `Application.onCreate()` free of I/O and reflection.

## 3. Extractor Chain & Quality Selection
`MediaResolver` routes each `ExtractRequest` by `MediaPlatform` across registered `MediaExtractor`s sequentially with per-extractor timeouts (`15s` default), supports 1-hop `ExtractResult.Redirect` (e.g., Reddit link posts pointing to X/YouTube/Giphy), and short-circuits immediately if the device is offline (`UnknownHostException` / `ConnectException`):
- **Instagram:** `GraphQlReelExtractor` (`_id_to_pk` base64url, `lsd` / `csrftoken`, Polaris GraphQL + legacy GraphQL fallback + optional `cookies.txt` REST endpoint) -> `EmbedPageExtractor` (`/reel/{shortcode}/embed/captioned/`) -> `WebMetadataExtractor`.
- **Twitter / X:** `TwitterSyndicationExtractor` (`cdn.syndication.twimg.com`) -> `TwitterGraphQlExtractor` (guest token or `auth_token`/`ct0` cookies) -> `TwitterFallbackApiExtractor` (`api.fxtwitter.com`). `animated_gif` tweets return `ResolvedMedia.Mp4ToGif`.
- **YouTube:** `YouTubeInnerTubeExtractor` (`IOS_PRODUCER` client for direct unencrypted 1080p/720p H.264 + `mp4a` DASH mux, plus `ANDROID` client `itag 18` progressive MP4 fallback).
- **Reddit:** `RedditJsonExtractor` (`v.redd.it` DASH, `/comments/{id}/.json` posts, crossposts, external redirects, `is_gif` short clips -> `Mp4ToGif`, native `i.redd.it` `.gif`) -> `RedditHtmlExtractor` (`<shreddit-player>`).
- **GIFs:** `GifExtractor` resolves direct `.gif` assets, Giphy CDN GIFs, Tenor GIFs, and Imgur `.gif`/`.gifv`.

`MediaSelector` returns native GIF assets directly when `outputFormat == GIF`; otherwise it ranks MP4-muxable candidates (H.264/HEVC + AAC; excluding VP8/VP9/AV1) by pixel area (`width * height`), then bitrate, preferring progressive MP4 unless DASH offers higher resolution (with progressive fallback if DASH fails).

For MP4-only animated GIFs (`ResolvedMedia.Mp4ToGif`), `GifTranscoder` extracts up to 15 s at 12 fps (`<= 480 px` longest side) via `MediaMetadataRetriever` and encodes loopable GIF89a (`NETSCAPE2.0`, per-frame RGB555 Median Cut 256-color palette, LSB-first LZW) via `AnimatedGifEncoder` with zero native library bloat.

## 4. Chunking & Storage Strategy
- **Parallel HTTP Range Downloads:** `ChunkDownloader` probes `Content-Length` and `Accept-Ranges` via `HEAD` (falling back to `GET Range: bytes=0-0`). For payloads `>= 512 KB` supporting byte ranges, it splits into 4, 6, or 8 chunks (`< 8 MB`, `8–24 MB`, `> 24 MB`) written concurrently via `FileChannel.write(ByteBuffer, position)` with per-chunk offset resume and retries. Servers without byte-range support fall back seamlessly to a verified single stream.
- **Scoped Storage:** Files are staged in `cacheDir/jobs/<jobId>` and streamed into `MediaStore.Downloads` with `IS_PENDING = 1` -> `0`, guaranteeing zero storage permissions and atomic cleanup on error or cancellation.
