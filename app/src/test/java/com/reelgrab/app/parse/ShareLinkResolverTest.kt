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
        assertEquals("ResolvedCode1", canonical.shortcode)
        assertEquals("https://www.instagram.com/reel/ResolvedCode1/", canonical.canonicalUrl)

        val recorded = server.takeRequest()
        assertEquals("HEAD", recorded.method)
    }

    @Test
    fun `falls back to minimal GET when HEAD returns 405 and resolves login next redirect`() = runBlocking {
        server.enqueue(MockResponse.Builder().code(405).build())
        server.enqueue(
            MockResponse.Builder()
                .code(302)
                .addHeader(
                    "Location",
                    "https://www.instagram.com/accounts/login/?next=https%3A%2F%2Fwww.instagram.com%2Freel%2FViaGetFallback%2F",
                )
                .build()
        )

        val result = resolver.resolve(server.url("/share/reel/Fallback1").toString())
        assertTrue(result is ParseResult.Canonical)
        assertEquals("ViaGetFallback", (result as ParseResult.Canonical).shortcode)

        assertEquals("HEAD", server.takeRequest().method)
        assertEquals("GET", server.takeRequest().method)
    }
}
