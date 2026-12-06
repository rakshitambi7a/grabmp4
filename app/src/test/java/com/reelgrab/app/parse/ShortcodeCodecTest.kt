package com.reelgrab.app.parse

import org.junit.Assert.assertEquals
import org.junit.Test

class ShortcodeCodecTest {

    @Test
    fun `converts known yt-dlp shortcode and media id round-trip`() {
        val shortcode = "aye83DjauH"
        val expectedMediaId = "482584233761418119"
        assertEquals(expectedMediaId, ShortcodeCodec.shortcodeToMediaId(shortcode))
        assertEquals(shortcode, ShortcodeCodec.mediaIdToShortcode(expectedMediaId))
    }

    @Test
    fun `strips 28-char access suffix for private shortcodes`() {
        val base = "aye83DjauH"
        val privateShortcode = base + "ABCDEFGHIJKLMNOPQRSTUVWXYZ12"
        assertEquals(38, privateShortcode.length)
        assertEquals("482584233761418119", ShortcodeCodec.shortcodeToMediaId(privateShortcode))
    }

    @Test
    fun `handles hyphen and underscore alphabet characters`() {
        val shortcode = "Chunk8-jurw"
        val mediaId = ShortcodeCodec.shortcodeToMediaId(shortcode)
        assertEquals(shortcode, ShortcodeCodec.mediaIdToShortcode(mediaId))
    }
}
