package com.reelgrab.app.resolve

import com.reelgrab.app.parse.MediaOutputFormat
import com.reelgrab.app.parse.MediaPlatform
import com.reelgrab.app.resolve.gif.GifExtractor
import com.reelgrab.app.resolve.reddit.RedditJsonExtractor
import com.reelgrab.app.resolve.twitter.TwitterFallbackApiExtractor
import com.reelgrab.app.resolve.twitter.TwitterGraphQlExtractor
import com.reelgrab.app.resolve.twitter.TwitterSyndicationExtractor
import com.reelgrab.app.resolve.youtube.YouTubeInnerTubeExtractor
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class MultiPlatformExtractorsTest {
    private lateinit var server: MockWebServer
    private lateinit var json: Json
    private lateinit var client: OkHttpClient
    private lateinit var config: ExtractorConfig

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }
        client = OkHttpClient()
        val base = server.url("").toString().trimEnd('/')
        config = ExtractorConfig(
            baseUrl = base,
            twitterApiBaseUrl = base,
            twitterGraphQlBaseUrl = base,
            twitterSyndicationUrl = "$base/tweet-result",
            fxTwitterApiBaseUrl = base,
            youtubeBaseUrl = base,
            redditBaseUrl = base,
            oldRedditBaseUrl = base,
            vRedditBaseUrl = base,
            giphyMediaBaseUrl = "$base/media",
            tenorBaseUrl = base,
            imgurMediaBaseUrl = base,
            baseRetryDelayMs = 10L,
        )
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `TwitterSyndication selects highest bitrate MP4 and converts animated_gif to Mp4ToGif`() = runBlocking {
        val videoTweetJson = """
            {
              "__typename": "Tweet",
              "mediaDetails": [{
                "type": "video",
                "original_info": {"width": 1280, "height": 720},
                "video_info": {
                  "variants": [
                    {"content_type": "application/x-mpegURL", "url": "https://video.twimg.com/pl.m3u8"},
                    {"bitrate": 256000, "content_type": "video/mp4", "url": "https://video.twimg.com/ext_tw_video/1/pu/vid/480x270/low.mp4"},
                    {"bitrate": 2176000, "content_type": "video/mp4", "url": "https://video.twimg.com/ext_tw_video/1/pu/vid/1280x720/high.mp4"}
                  ]
                }
              }]
            }
        """.trimIndent()
        server.enqueue(MockResponse.Builder().code(200).body(videoTweetJson).build())

        val extractor = TwitterSyndicationExtractor(client, json, config)
        val res = extractor.extract(
            ExtractRequest(MediaPlatform.TWITTER, "623160978427936768", "https://x.com/i/status/623160978427936768")
        )
        assertTrue(res is ExtractResult.Success)
        val prog = (res as ExtractResult.Success).media as ResolvedMedia.Progressive
        assertEquals("https://video.twimg.com/ext_tw_video/1/pu/vid/1280x720/high.mp4", prog.url)
        assertEquals(MediaOutputFormat.MP4, prog.outputFormat)

        val gifTweetJson = """
            {
              "__typename": "Tweet",
              "mediaDetails": [{
                "type": "animated_gif",
                "original_info": {"width": 480, "height": 360},
                "video_info": {
                  "variants": [
                    {"bitrate": 0, "content_type": "video/mp4", "url": "https://video.twimg.com/tweet_video/Gif123.mp4"}
                  ]
                }
              }]
            }
        """.trimIndent()
        server.enqueue(MockResponse.Builder().code(200).body(gifTweetJson).build())

        val gifRes = extractor.extract(
            ExtractRequest(MediaPlatform.TWITTER, "999999999999999", "https://x.com/i/status/999999999999999")
        )
        assertTrue(gifRes is ExtractResult.Success)
        val gifMedia = (gifRes as ExtractResult.Success).media as ResolvedMedia.Mp4ToGif
        assertEquals("https://video.twimg.com/tweet_video/Gif123.mp4", gifMedia.videoUrl)
        assertEquals(MediaOutputFormat.GIF, gifMedia.outputFormat)
    }

    @Test
    fun `TwitterGraphQl and FxTwitter fallback extract media`() = runBlocking {
        // Syndication fails (1 request with maxRetries=0) -> GraphQL guest token + TweetResultByRestId succeeds
        server.enqueue(MockResponse.Builder().code(500).body("err").build())
        server.enqueue(MockResponse.Builder().code(200).body("""{"guest_token":"gt_123"}""").build())
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(
                    """
                    {
                      "data": {
                        "tweetResult": {
                          "result": {
                            "__typename": "Tweet",
                            "legacy": {
                              "extended_entities": {
                                "media": [{
                                  "type": "video",
                                  "video_info": {
                                    "variants": [
                                      {"bitrate": 832000, "content_type": "video/mp4", "url": "https://video.twimg.com/vid/720x1280/gql.mp4"}
                                    ]
                                  }
                                }]
                              }
                            }
                          }
                        }
                      }
                    }
                    """.trimIndent()
                )
                .build()
        )

        val resolver = MediaResolver(
            listOf(
                TwitterSyndicationExtractor(client, json, config.copy(maxRetries = 0)),
                TwitterGraphQlExtractor(client, json, CookieStore(), config.copy(maxRetries = 0)),
                TwitterFallbackApiExtractor(client, json, config.copy(maxRetries = 0)),
            )
        )

        val outcome = resolver.resolve(
            ExtractRequest(MediaPlatform.TWITTER, "1234567890", "https://x.com/i/status/1234567890")
        )
        assertTrue(outcome is MediaResolveOutcome.Success)
        assertEquals("TwitterGraphQL", (outcome as MediaResolveOutcome.Success).extractorUsed)
        assertEquals(
            "https://video.twimg.com/vid/720x1280/gql.mp4",
            (outcome.media as ResolvedMedia.Progressive).url,
        )

        // Also verify FxTwitter gif detection
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""{"code":200,"tweet":{"media":{"videos":[{"url":"https://video.twimg.com/tweet_video/FxGif.mp4","width":480,"height":270,"type":"gif"}]}}}""")
                .build()
        )
        val fxRes = TwitterFallbackApiExtractor(client, json, config).extract(
            ExtractRequest(MediaPlatform.TWITTER, "1234567890", "https://x.com/i/status/1234567890")
        )
        assertTrue(fxRes is ExtractResult.Success)
        assertTrue((fxRes as ExtractResult.Success).media is ResolvedMedia.Mp4ToGif)
    }

    @Test
    fun `YouTubeInnerTube picks 1080p AVC plus mp4a DashMux with progressive fallback`() = runBlocking {
        val playerJson = """
            {
              "playabilityStatus": {"status": "OK"},
              "streamingData": {
                "formats": [
                  {"itag": 18, "url": "https://rr1.googlevideo.com/prog360.mp4", "mimeType": "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"", "width": 640, "height": 360, "bitrate": 500000}
                ],
                "adaptiveFormats": [
                  {"itag": 137, "url": "https://rr1.googlevideo.com/v1080.mp4", "mimeType": "video/mp4; codecs=\"avc1.640028\"", "width": 1920, "height": 1080, "bitrate": 4000000},
                  {"itag": 248, "url": "https://rr1.googlevideo.com/v1080.webm", "mimeType": "video/webm; codecs=\"vp9\"", "width": 1920, "height": 1080, "bitrate": 3000000},
                  {"itag": 140, "url": "https://rr1.googlevideo.com/a128.m4a", "mimeType": "audio/mp4; codecs=\"mp4a.40.2\"", "bitrate": 128000}
                ]
              }
            }
        """.trimIndent()
        server.enqueue(MockResponse.Builder().code(200).body(playerJson).build())

        val yt = YouTubeInnerTubeExtractor(client, json, config)
        val res = yt.extract(
            ExtractRequest(MediaPlatform.YOUTUBE, "dQw4w9WgXcQ", "https://www.youtube.com/watch?v=dQw4w9WgXcQ")
        )
        assertTrue(res is ExtractResult.Success)
        val dash = (res as ExtractResult.Success).media as ResolvedMedia.DashMux
        assertEquals("https://rr1.googlevideo.com/v1080.mp4", dash.videoUrl)
        assertEquals("https://rr1.googlevideo.com/a128.m4a", dash.audioUrl)
        assertEquals("https://rr1.googlevideo.com/prog360.mp4", dash.fallbackProgressive?.url)
    }

    @Test
    fun `RedditJson resolves relative DASH BaseURL and native preview GIF variants`() = runBlocking {
        val baseUrl = server.url("").toString().trimEnd('/')
        val redditListingJson = """
            [{
              "data": {
                "children": [{
                  "data": {
                    "url": "$baseUrl/v/zv89llsvexdz",
                    "secure_media": {
                      "reddit_video": {
                        "fallback_url": "$baseUrl/v/zv89llsvexdz/DASH_720.mp4",
                        "dash_url": "$baseUrl/v/zv89llsvexdz/DASHPlaylist.mpd",
                        "width": 720,
                        "height": 1280,
                        "duration": 12,
                        "is_gif": false
                      }
                    }
                  }
                }]
              }
            }]
        """.trimIndent()
        val mpd = """
            <MPD>
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation width="720" height="1280" bandwidth="2400000" codecs="avc1.4d401f">
                    <BaseURL>DASH_720.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4">
                  <Representation bandwidth="128000" codecs="mp4a.40.2">
                    <BaseURL>DASH_AUDIO_128.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        server.enqueue(MockResponse.Builder().code(200).body(redditListingJson).build())
        server.enqueue(MockResponse.Builder().code(200).body(mpd).build())

        val reddit = RedditJsonExtractor(client, json, config)
        val res = reddit.extract(
            ExtractRequest(MediaPlatform.REDDIT, "6rrwyj", "https://www.reddit.com/comments/6rrwyj/")
        )
        assertTrue(res is ExtractResult.Success)
        val dash = (res as ExtractResult.Success).media as ResolvedMedia.DashMux
        assertEquals("$baseUrl/v/zv89llsvexdz/DASH_720.mp4", dash.videoUrl)
        assertEquals("$baseUrl/v/zv89llsvexdz/DASH_AUDIO_128.mp4", dash.audioUrl)

        // Native i.redd.it GIF post
        val gifPostJson = """
            [{
              "data": {
                "children": [{
                  "data": {
                    "url_overridden_by_dest": "https://i.redd.it/cool_loop.gif"
                  }
                }]
              }
            }]
        """.trimIndent()
        server.enqueue(MockResponse.Builder().code(200).body(gifPostJson).build())
        val gifRes = reddit.extract(
            ExtractRequest(MediaPlatform.REDDIT, "gif123", "https://www.reddit.com/comments/gif123/")
        )
        assertTrue(gifRes is ExtractResult.Success)
        val gifProg = (gifRes as ExtractResult.Success).media as ResolvedMedia.Progressive
        assertEquals("https://i.redd.it/cool_loop.gif", gifProg.url)
        assertEquals(MediaOutputFormat.GIF, gifProg.outputFormat)
    }

    @Test
    fun `GifExtractor resolves Giphy, Tenor, and Imgur gifv links`() = runBlocking {
        val gifExtractor = GifExtractor(client, config)

        // Giphy HEAD 200 -> direct giphy.gif
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "image/gif").build())
        val giphyRes = gifExtractor.extract(
            ExtractRequest(MediaPlatform.GIF, "3o7aCTPPm4OHfRLSH6", "https://giphy.com/gifs/cat-3o7aCTPPm4OHfRLSH6", preferGif = true)
        )
        assertTrue(giphyRes is ExtractResult.Success)
        val giphyProg = (giphyRes as ExtractResult.Success).media as ResolvedMedia.Progressive
        assertEquals(MediaOutputFormat.GIF, giphyProg.outputFormat)
        assertTrue(giphyProg.url.endsWith("/media/3o7aCTPPm4OHfRLSH6/giphy.gif"))

        // Tenor webpage scrape
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""<html><meta property="og:image" content="https://media1.tenor.com/m/abc123/cat.gif" /></html>""")
                .build()
        )
        val tenorRes = gifExtractor.extract(
            ExtractRequest(MediaPlatform.GIF, "18653159", "https://tenor.com/view/cat-gif-18653159", preferGif = true)
        )
        assertTrue(tenorRes is ExtractResult.Success)
        assertEquals(
            "https://media1.tenor.com/m/abc123/cat.gif",
            ((tenorRes as ExtractResult.Success).media as ResolvedMedia.Progressive).url,
        )

        // Imgur .gifv -> HEAD .gif 404 -> falls back to .mp4 Mp4ToGif
        server.enqueue(MockResponse.Builder().code(404).build())
        val imgurRes = gifExtractor.extract(
            ExtractRequest(MediaPlatform.GIF, "AbCdEf1", "https://i.imgur.com/AbCdEf1.gifv", preferGif = true)
        )
        assertTrue(imgurRes is ExtractResult.Success)
        val imgurGif = (imgurRes as ExtractResult.Success).media as ResolvedMedia.Mp4ToGif
        assertEquals(MediaOutputFormat.GIF, imgurGif.outputFormat)
        assertTrue(imgurGif.videoUrl.endsWith("/AbCdEf1.mp4"))
    }
}
