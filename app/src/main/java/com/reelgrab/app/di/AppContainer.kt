package com.reelgrab.app.di

import android.content.Context
import com.reelgrab.app.download.ChunkDownloader
import com.reelgrab.app.download.DownloadJobRunner
import com.reelgrab.app.notify.DownloadNotifier
import com.reelgrab.app.parse.ShareLinkResolver
import com.reelgrab.app.resolve.CookieStore
import com.reelgrab.app.resolve.EmbedPageExtractor
import com.reelgrab.app.resolve.ExtractorConfig
import com.reelgrab.app.resolve.GraphQlReelExtractor
import com.reelgrab.app.resolve.MediaResolver
import com.reelgrab.app.resolve.WebMetadataExtractor
import com.reelgrab.app.resolve.gif.GifExtractor
import com.reelgrab.app.resolve.reddit.RedditHtmlExtractor
import com.reelgrab.app.resolve.reddit.RedditJsonExtractor
import com.reelgrab.app.resolve.twitter.TwitterFallbackApiExtractor
import com.reelgrab.app.resolve.twitter.TwitterGraphQlExtractor
import com.reelgrab.app.resolve.twitter.TwitterSyndicationExtractor
import com.reelgrab.app.resolve.youtube.YouTubeInnerTubeExtractor
import com.reelgrab.app.storage.DownloadHistoryStore
import com.reelgrab.app.storage.MediaStoreSaver
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.OkHttp
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Manual dependency container. All heavy objects (OkHttpClient, Json, extractors, stores)
 * are initialized lazily off the cold-start UI path.
 */
class AppContainer(val appContext: Context) {

    val extractorConfig: ExtractorConfig by lazy(LazyThreadSafetyMode.PUBLICATION) {
        ExtractorConfig()
    }

    val json: Json by lazy(LazyThreadSafetyMode.PUBLICATION) {
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }
    }

    val cookieStore: CookieStore by lazy(LazyThreadSafetyMode.PUBLICATION) {
        CookieStore(cookieFile = File(appContext.filesDir, "cookies.txt"))
    }

    val okHttpClient: OkHttpClient by lazy(LazyThreadSafetyMode.PUBLICATION) {
        OkHttp.initialize(appContext)
        OkHttpClient.Builder()
            .cookieJar(cookieStore)
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    val shareLinkResolver: ShareLinkResolver by lazy(LazyThreadSafetyMode.PUBLICATION) {
        ShareLinkResolver(okHttpClient)
    }

    val mediaResolver: MediaResolver by lazy(LazyThreadSafetyMode.PUBLICATION) {
        MediaResolver(
            extractors = listOf(
                GraphQlReelExtractor(okHttpClient, json, cookieStore, extractorConfig),
                EmbedPageExtractor(okHttpClient, json, extractorConfig),
                WebMetadataExtractor(okHttpClient, json, extractorConfig),
                TwitterSyndicationExtractor(okHttpClient, json, extractorConfig),
                TwitterGraphQlExtractor(okHttpClient, json, cookieStore, extractorConfig),
                TwitterFallbackApiExtractor(okHttpClient, json, extractorConfig),
                YouTubeInnerTubeExtractor(okHttpClient, json, extractorConfig),
                RedditJsonExtractor(okHttpClient, json, extractorConfig),
                RedditHtmlExtractor(okHttpClient, json, extractorConfig),
                GifExtractor(okHttpClient, extractorConfig),
            ),
            extractorTimeoutMs = extractorConfig.extractorTimeoutMs,
        )
    }

    val chunkDownloader: ChunkDownloader by lazy(LazyThreadSafetyMode.PUBLICATION) {
        ChunkDownloader(okHttpClient)
    }

    val mediaStoreSaver: MediaStoreSaver by lazy(LazyThreadSafetyMode.PUBLICATION) {
        MediaStoreSaver(appContext)
    }

    val historyStore: DownloadHistoryStore by lazy(LazyThreadSafetyMode.PUBLICATION) {
        DownloadHistoryStore(appContext, mediaStoreSaver)
    }

    val notifier: DownloadNotifier by lazy(LazyThreadSafetyMode.PUBLICATION) {
        DownloadNotifier(appContext)
    }

    fun createJobRunner(): DownloadJobRunner = DownloadJobRunner(this, notifier)
}
