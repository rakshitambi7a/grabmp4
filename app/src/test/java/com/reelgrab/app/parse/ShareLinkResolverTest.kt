package com.reelgrab.app.parse

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ShareLinkResolverTest {
    private lateinit var server: MockWebServer
    private lateinit var resolver: ShareLinkResolver

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        resolver = ShareLinkResolver(OkHttpClient())
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun `follows HEAD redirect to canonical reel url without downloading body`() = runBlocking {
        server.enqueue(
            MockResponse.Builder()
                .code(302)
                .addHeader("Location", "https://www.instagram.com/reel/ResolvedCode1/?igsh=xyz")
                .build()
        )

        val result = resolver.resolve(server.url("/share/r/ABC123").toString())
        assertTrue(result is ParseResult.Canonical)
        val canonical = result as ParseResult.Canonical
        assertEquals(MediaPlatform.INSTAGRAM, canonical.platform)
        assertEquals("ResolvedCode1", canonical.mediaId)

        assertEquals("HEAD", server.takeRequest().method)
    }

    @Test
    fun `falls back to minimal GET when HEAD returns 405 and resolves reddit share link`() = runBlocking {
        server.enqueue(MockResponse.Builder().code(405).build())
        server.enqueue(
            MockResponse.Builder()
                .code(302)
                .addHeader("Location", "https://www.reddit.com/r/videos/comments/6rrwyj/sample/?share_id=xyz")
                .build()
        )

        val result = resolver.resolve(server.url("/r/videos/s/AbCd123").toString())
        assertTrue(result is ParseResult.Canonical)
        val canonical = result as ParseResult.Canonical
        assertEquals(MediaPlatform.REDDIT, canonical.platform)
        assertEquals("6rrwyj", canonical.mediaId)

        assertEquals("HEAD", server.takeRequest().method)
        assertEquals("GET", server.takeRequest().method)
    }
}
