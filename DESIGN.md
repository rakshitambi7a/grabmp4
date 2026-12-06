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
`ReelResolver` runs extractors sequentially with per-extractor timeouts (`15s` default) and short-circuits immediately if the device is offline (`UnknownHostException` / `ConnectException`):
1. **`GraphQlReelExtractor`**: Fast structured API path modeled on `yt-dlp` (`_id_to_pk` base64url decoding, `lsd` token from `__eqmc`, `csrftoken` from `get_ruling_for_content`, Polaris GraphQL `xig_polaris_media`, plus legacy `xdt_shortcode_media` fallback and authenticated `/api/v1/media/{id}/info/` when `cookies.txt` has a `sessionid`).
2. **`EmbedPageExtractor`**: `/reel/{shortcode}/embed/captioned/` HTML parser (`__additionalDataLoaded`, `data-sjs`, `video_url`) when GraphQL is throttled.
3. **`WebMetadataExtractor`**: Full desktop webpage `RelayPrefetchedStreamCache` (`data-sjs`) and `og:video` fallback.

`MediaSelector` ranks candidates by pixel area (`width * height`), then bitrate, preferring original progressive MP4 whenever its resolution matches or exceeds DASH, and upgrading to parallel DASH video+audio + lossless `MediaExtractor`/`MediaMuxer` stream copy whenever DASH offers strictly higher resolution (or progressive lacks audio).

## 4. Chunking & Storage Strategy
- **Parallel HTTP Range Downloads:** `ChunkDownloader` probes `Content-Length` and `Accept-Ranges` via `HEAD` (falling back to `GET Range: bytes=0-0`). For payloads `>= 512 KB` supporting byte ranges, it splits into 4, 6, or 8 chunks (`< 8 MB`, `8–24 MB`, `> 24 MB`) written concurrently via `FileChannel.write(ByteBuffer, position)` with per-chunk offset resume and retries. Servers without byte-range support fall back seamlessly to a verified single stream.
- **Scoped Storage:** Files are staged in `cacheDir/jobs/<jobId>` and streamed into `MediaStore.Downloads` with `IS_PENDING = 1` -> `0`, guaranteeing zero storage permissions and atomic cleanup on error or cancellation.
