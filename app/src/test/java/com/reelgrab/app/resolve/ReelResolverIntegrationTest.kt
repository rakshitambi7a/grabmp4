package com.reelgrab.app.resolve

import com.reelgrab.app.parse.MediaPlatform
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

class ReelResolverIntegrationTest {
    private lateinit var server: MockWebServer
    private lateinit var json: Json
    private lateinit var cookieStore: CookieStore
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
        cookieStore = CookieStore()
        client = OkHttpClient.Builder().cookieJar(cookieStore).build()
        config = ExtractorConfig(
            baseUrl = server.url("").toString().trimEnd('/'),
            baseRetryDelayMs = 10L,
        )
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `GraphQl extractor parses Polaris xig_polaris_media fixture with lsd and csrf`() = runBlocking {
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body("""<html><script id="__eqmc">{"l":"LSD_TOKEN_123"}</script></html>""")
                .build()
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Set-Cookie", "csrftoken=CSRF_XYZ; Path=/")
                .body("""{"status":"ok"}""")
                .build()
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(
                    """
                    {
                      "data": {
                        "xig_polaris_media": {
                          "if_not_gated_logged_out": {
                            "pk": "482584233761418119",
                            "code": "aye83DjauH",
                            "has_audio": true,
                            "video_versions": [
                              {"type": 102, "width": 720, "height": 1280, "url": "https://cdn.example.com/720.mp4"},
                              {"type": 101, "width": 1080, "height": 1920, "url": "https://cdn.example.com/1080.mp4"}
                            ],
                            "unexpected_future_field": {"nested": [1, 2, 3]}
                          }
                        }
                      }
                    }
                    """.trimIndent()
                )
                .build()
        )

        val extractor = GraphQlReelExtractor(client, json, cookieStore, config)
        val result = extractor.extract(
            ExtractRequest(MediaPlatform.INSTAGRAM, "aye83DjauH", "https://www.instagram.com/reel/aye83DjauH/")
        )

        assertTrue(result is ExtractResult.Success)
        val media = (result as ExtractResult.Success).media as ResolvedMedia.Progressive
        assertEquals("https://cdn.example.com/1080.mp4", media.url)
        assertEquals(1080, media.width)

        server.takeRequest()
        server.takeRequest()
        val gqlReq = server.takeRequest()
        assertEquals("POST", gqlReq.method)
        assertEquals("CSRF_XYZ", gqlReq.headers["X-CSRFToken"])
        assertEquals("LSD_TOKEN_123", gqlReq.headers["X-FB-LSD"])
    }

    @Test
    fun `Resolver falls back to Embed page when GraphQL fails and handles 429 retry`() = runBlocking {
        repeat(4) {
            server.enqueue(MockResponse.Builder().code(500).body("err").build())
        }
        server.enqueue(MockResponse.Builder().code(429).addHeader("Retry-After", "0").body("slow down").build())
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(
                    """
                    <html><body>
                    <script>
                    window.__additionalDataLoaded('extra', {"shortcode_media":{"is_video":true,"dimensions":{"width":1080,"height":1920},"video_url":"https://cdn.example.com/embed_best.mp4"}});
                    </script>
                    </body></html>
                    """.trimIndent()
                )
                .build()
        )

        val resolver = MediaResolver(
            listOf(
                GraphQlReelExtractor(client, json, cookieStore, config.copy(maxRetries = 0)),
                EmbedPageExtractor(client, json, config),
                WebMetadataExtractor(client, json, config),
            )
        )

        val outcome = resolver.resolve(
            ExtractRequest(MediaPlatform.INSTAGRAM, "Chunk8-jurw", "https://www.instagram.com/reel/Chunk8-jurw/")
        )
        assertTrue(outcome is MediaResolveOutcome.Success)
        val success = outcome as MediaResolveOutcome.Success
        assertEquals("Embed", success.extractorUsed)
        assertEquals("https://cdn.example.com/embed_best.mp4", (success.media as ResolvedMedia.Progressive).url)
    }

    @Test
    fun `WebMetadata extractor parses RelayPrefetchedStreamCache data-sjs and og-video fallback`() = runBlocking {
        val relayHtml = """
            <html>
            <script type="application/json" data-sjs>
            {"require":[["ScheduledServerJS","handle",null,[{"__bbox":{"require":[["RelayPrefetchedStreamCache","next",[],{"__bbox":{"result":{"data":{"xig_polaris_media":{"if_not_gated_logged_out":{"video_versions":[{"width":1080,"height":1920,"url":"https://cdn.example.com/sjs_1080.mp4"}]}}}}}}]]}}]]]}
            </script>
            </html>
        """.trimIndent()

        server.enqueue(MockResponse.Builder().code(200).body(relayHtml).build())

        val webExtractor = WebMetadataExtractor(client, json, config)
        val result = webExtractor.extract(
            ExtractRequest(MediaPlatform.INSTAGRAM, "Chunk8-jurw", "https://www.instagram.com/reel/Chunk8-jurw/")
        )
        assertTrue(result is ExtractResult.Success)
        assertEquals(
            "https://cdn.example.com/sjs_1080.mp4",
            ((result as ExtractResult.Success).media as ResolvedMedia.Progressive).url,
        )

        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .body(
                    """
                    <html><head>
                    <meta property="og:video:secure_url" content="https://cdn.example.com/og.mp4?a=1&amp;b=2" />
                    <meta property="og:video:width" content="1080" />
                    <meta property="og:video:height" content="1920" />
                    </head></html>
                    """.trimIndent()
                )
                .build()
        )
        val ogResult = webExtractor.extract(
            ExtractRequest(MediaPlatform.INSTAGRAM, "OgCode123", "https://www.instagram.com/reel/OgCode123/")
        )
        assertTrue(ogResult is ExtractResult.Success)
        val ogProg = (ogResult as ExtractResult.Success).media as ResolvedMedia.Progressive
        assertEquals("https://cdn.example.com/og.mp4?a=1&b=2", ogProg.url)
        assertEquals(1080, ogProg.width)
        assertEquals(1920, ogProg.height)
    }
}
