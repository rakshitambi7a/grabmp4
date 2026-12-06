package com.reelgrab.app.resolve

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CookieStoreTest {

    @Test
    fun `parses Netscape cookies txt and filters expired entries`() {
        val now = 2_000_000_000L
        val content = """
            # Netscape HTTP Cookie File
            .instagram.com	TRUE	/	TRUE	2100000000	sessionid	active_session_123
            #HttpOnly_.instagram.com	TRUE	/	TRUE	2100000000	csrftoken	csrf_abc
            .instagram.com	TRUE	/	TRUE	1500000000	expired_cookie	old_val
        """.trimIndent()

        val parsed = CookieStore.parseCookieContent(content, nowSec = now)
        assertEquals(2, parsed.size)
        assertEquals("active_session_123", parsed.first { it.name == "sessionid" }.value)
        assertEquals("csrf_abc", parsed.first { it.name == "csrftoken" }.value)
    }

    @Test
    fun `parses raw Cookie header format and supports session invalidation`() {
        val tmpFile = java.io.File.createTempFile("cookies", ".txt").apply {
            writeText("Cookie: sessionid=raw_sess; ds_user_id=999; csrftoken=raw_csrf")
            deleteOnExit()
        }

        val store = CookieStore(cookieFile = tmpFile)
        assertTrue(store.hasSessionId())
        assertEquals("raw_sess", store.getCookieValue("sessionid"))
        assertEquals("raw_csrf", store.getCookieValue("csrftoken"))

        store.invalidateSession()
        assertFalse(store.hasSessionId())
        assertEquals("raw_csrf", store.getCookieValue("csrftoken"))
    }
}
