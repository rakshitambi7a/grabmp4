# How ReelGrab Works Technically

ReelGrab is a headless, zero-UI Android share-target and link-handler utility packaged into a compact R8-minified APK (~757 KB) with manual DI and zero startup `ContentProvider`s.

---

## 1. End-to-End Execution Pipeline

```text
Android Share Sheet / Browser Link (ACTION_SEND | ACTION_VIEW)
  └─> ShareReceiverActivity (Theme.NoDisplay, no layout)
        │  extracts URL/text + timestamps monotonic cold start
        │  calls startForegroundService() + finish() immediately
        ▼
      DownloadService (foregroundServiceType="dataSync", Semaphore(2))
        │  lazily initializes AppContainer on Dispatchers.IO
        ▼
      DownloadJobRunner.execute()
        ├── 1. Parse/Redirect   : MediaUrlParser -> ShareLinkResolver (HEAD / Range: bytes=0-0)
        ├── 2. Deduplicate      : DownloadHistoryStore (SharedPreferences + MediaStore check)
        ├── 3. Resolve Media    : MediaResolver -> platform extractors -> MediaSelector
        ├── 4. Acquire & Convert:
        │     ├── Progressive   -> ChunkDownloader -> raw .mp4 or .gif
        │     ├── DashMux       -> parallel ChunkDownloader (video+audio) -> MediaMuxerHelper
        │     └── Mp4ToGif      -> ChunkDownloader -> GifTranscoder -> AnimatedGifEncoder (.gif)
        └── 5. Publish & Notify : MediaStoreSaver (IS_PENDING 1->0) -> DownloadNotifier
```

---

## 2. Cold-Start Optimization & Lifecycle

- **Zero Startup Init (`AndroidManifest.xml`, `ReelGrabApp`, `AppContainer`):** No activity declares `CATEGORY_LAUNCHER`. OkHttp's bundled `androidx.startup.InitializationProvider` is removed via `tools:node="remove"`. `ReelGrabApp.onCreate()` only enables `StrictMode` in debug builds, leaving `AppContainer`, `OkHttpClient`, `Json`, and `MediaResolver` lazy-initialized (`LazyThreadSafetyMode.PUBLICATION`) on `Dispatchers.IO`.
- **Foreground Handoff (`ShareReceiverActivity` -> `DownloadService`):** `ShareReceiverActivity` (`Theme.NoDisplay`, `launchMode="singleTop"`, `excludeFromRecents="true"`, `noHistory="true"`, `taskAffinity=""`) calls `startForegroundService()` while still inside `onCreate()` (satisfying Android's foreground FGS-start exemption) and calls `finish()` in `finally`.
- **Concurrency & Timeouts (`DownloadService`):** `startForeground(..., FOREGROUND_SERVICE_TYPE_DATA_SYNC)` runs immediately in `onStartCommand`. Jobs run under a `SupervisorJob + Dispatchers.IO + CoroutineExceptionHandler` gated by `Semaphore(2)`. `DownloadService` overrides `onTimeout(startId, fgsType)` (Android 15+) to cancel active jobs, post a Retry notification, and call `stopSelf()`, stopping as soon as active jobs drain.

---

## 3. URL Sanitisation & Short-Link Resolution

- **`MediaUrlParser` (pure Kotlin):** Extracts the first supported URL from shared text, unwraps up to 4 nested wrapper layers (`l.instagram.com/?u=`, Google `/url?`, AMP cache URLs, and login `next=` redirects), strips tracking parameters (`igsh`, `igshid`, `si`, `utm_*`, etc.), and classifies into `Canonical`, `ShareLink`, or `Invalid` across Instagram, Twitter/X (`x.com`, `twitter.com`, `fxtwitter`/`vxtwitter`/`fixupx`, `t.co`), YouTube (`watch`, `youtu.be`, `shorts`, `live`, `embed`), Reddit (`comments`, `old.reddit.com`, `redd.it`, `/r/*/s/*`, `v.redd.it`, `i.redd.it`), and GIF hosts (`giphy.com`, `gph.is`, `tenor.com`, `imgur.com/*.gif`/`*.gifv`, direct `.gif`).
- **`ShareLinkResolver`:** Follows up to 6 HTTP hops using a non-redirecting `OkHttpClient` copy (`HEAD`, falling back to `GET Range: bytes=0-0` on HTTP `400/403/405/501`) without downloading HTML bodies.

---

## 4. Extractor Chain, Quality Selection & Cookies

`MediaResolver` matches registered `MediaExtractor`s by `MediaPlatform`, executes them sequentially with a `15 s` timeout per extractor (`ExtractorConfig.extractorTimeoutMs`), supports 1-hop `ExtractResult.Redirect` (used when a Reddit post links externally to YouTube, X, or a GIF host), and short-circuits immediately on `UnknownHostException` / `ConnectException`:

| Platform | Extractor Chain (Fallback Order) | Primary Strategy |
| :--- | :--- | :--- |
| **Instagram** | `GraphQlReelExtractor` -> `EmbedPageExtractor` -> `WebMetadataExtractor` | Authenticated `/api/v1/media/{id}/info/` if `sessionid` cookie present; otherwise anonymous `lsd`/`csrftoken` + Polaris/Legacy GraphQL (`doc_id`), embed JSON, or desktop webpage `data-sjs` / `og:video` |
| **Twitter / X** | `TwitterSyndicationExtractor` -> `TwitterGraphQlExtractor` -> `TwitterFallbackApiExtractor` | Public `cdn.syndication.twimg.com` tokened query; guest-token (or `auth_token`/`ct0` cookie) `TweetResultByRestId` GraphQL; `api.fxtwitter.com` fallback. Tweets of type `animated_gif` (or `/tweet_video/*.mp4`) yield `Mp4ToGif` |
| **YouTube** | `YouTubeInnerTubeExtractor` | Queries `/youtubei/v1/player` sequentially with `IOS_PRODUCER` (unencrypted H.264 + `mp4a` adaptive streams up to 1080p) and `ANDROID` (progressive `itag 18` MP4 fallback) |
| **Reddit** | `RedditJsonExtractor` -> `RedditHtmlExtractor` | Direct `v.redd.it/DASHPlaylist.mpd`, `/comments/{id}/.json` (+ `old.reddit.com`), crossposts, short `is_gif <= 15s` -> `Mp4ToGif`, native `.gif` assets, or `<shreddit-player>` HTML (`HTTP 403` / reCAPTCHA surfaces cleanly as rate-limit) |
| **GIFs** | `GifExtractor` | Direct `.gif`, Giphy CDN `HEAD` / scrape, Imgur `.gif` / `.mp4` (`Mp4ToGif`), and Tenor HTML `og:image` / `media.tenor.com` scrape |

- **Optional Sessions (`CookieStore`):** Reads optional Netscape `cookies.txt` or raw `Cookie:` headers from `<filesDir>/cookies.txt` (lazily reloaded by file `mtime`) for private or age-gated Instagram/X content.
- **Stream Selection (`MediaSelector`):** Immediately picks native `.gif` assets when available; otherwise filters DASH tracks strictly to MP4-muxable video (`avc`, `hev`, `hvc`, `mp4v` — rejecting VP8/VP9/AV1) + AAC (`mp4a`), compares candidates by audio presence -> pixel area -> max dimension -> bitrate, and preserves a `fallbackProgressive` stream if `DashMux` fails.

---

## 5. Download Engine, Lossless Muxing & GIF Transcoding

- **Parallel Range Downloader (`ChunkDownloader`):** Probes remote size and `Accept-Ranges: bytes` via `HEAD` (or `GET Range: bytes=0-0` fallback). Payloads `>= 512 KB` supporting byte ranges split into 4 (`< 8 MB`), 6 (`8-24 MB`), or 8 (`>= 24 MB`) concurrent ranges written via positional `FileChannel.write(ByteBuffer, position)` with per-chunk exponential backoff retries, intra-job `.chunks` resume mask, and final byte-length verification. Non-range responses fall back cleanly to a verified single stream.
- **Lossless DASH Merge (`MediaMuxerHelper`):** Copies compressed video and audio frames straight from `MediaExtractor` into `MediaMuxer` (`MUXER_OUTPUT_MPEG_4`, `1 MB` direct buffer, preserving `KEY_ROTATION`) with zero re-encoding.
- **MP4-to-GIF Pipeline (`GifTranscoder`, `Mp4ParserFallback`, `AnimatedGifEncoder`):**
  1. Scales longest edge to `<= 480 px` at `12 fps` (capped at `15 s` / `180` frames).
  2. Decodes frames using a 4-stage cascade:
     1. In-process `MediaExtractor` + `MediaCodec` (`COLOR_FormatYUV420Flexible`, trying platform default then software `c2.android.*` decoder).
     2. `Mp4ParserFallback.patchCttsFlagsIfNeeded` (clears non-zero `FullBox.flags` on malformed `ctts` boxes emitted by Twitter's `Twitter-vork` muxer) + `MediaExtractor`/`MediaCodec`.
     3. Pure-Kotlin `Mp4ParserFallback.extractAvcTrack` (parses `tkhd`/`mdhd`/`avcC`/`stts`/`ctts`/`stsc`/`stsz`/`stco` directly to Annex-B NALs and feeds `MediaCodec` directly, bypassing `MPEG4Extractor`).
     4. `MediaMetadataRetriever` via `FileDescriptor`.
  3. `AnimatedGifEncoder` converts frames directly to ARGB (`yuvToArgb`), runs per-frame 15-bit RGB555 Median Cut quantization into a 256-entry Local Color Table, compresses with LSB-first LZW (auto-emitting `clearCode` at 4096 entries), and emits GIF89a with `NETSCAPE2.0` infinite looping. If decoding fails, `DownloadJobRunner` falls back to saving the downloaded MP4.

---

## 6. Scoped Storage, Deduplication & Notifications

- **Atomic MediaStore Writes (`MediaStoreSaver` & `FilenameResolver`):** Checks `StatFs` headroom (`sizeBytes + 1 MB`), resolves collisions (`{prefix}_{id}.{ext}` -> `_{n}` with prefixes `reel`, `x`, `yt`, `reddit`, `gif`), inserts into `MediaStore.Downloads` under `Environment.DIRECTORY_DOWNLOADS` with `IS_PENDING = 1` and MIME `video/mp4` or `image/gif`, streams the staged temp file, and flips `IS_PENDING = 0` (deleting partial entries on failure/cancellation). Zero storage permissions are declared.
- **Deduplication (`DownloadHistoryStore`):** Records completed downloads by `(MediaPlatform, mediaId, MediaOutputFormat)` in `SharedPreferences` and validates that the URI still exists in `MediaStore` (auto-pruning entries if the user deleted the file).
- **Notifications (`DownloadNotifier`):** Single channel (`reel_downloads`); throttles progress updates in `DownloadJobRunner` (`PROGRESS_THROTTLE_MS = 350L`) to avoid Android notification rate-limit shedding; attaches Cancel (`DownloadService.createCancelIntent`), tap-to-open (`ACTION_VIEW` with matching MIME), and `PendingIntent.getForegroundService()` Retry / Re-download actions. All `notify()` calls degrade safely if `POST_NOTIFICATIONS` is denied.
