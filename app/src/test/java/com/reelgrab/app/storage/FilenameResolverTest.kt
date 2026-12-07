package com.reelgrab.app.storage

import com.reelgrab.app.parse.MediaOutputFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilenameResolverTest {

    @Test
    fun `generates reel_shortcode mp4 for instagram when no collisions exist`() {
        val name = FilenameResolver.resolveUniqueFilename(
            prefix = "reel",
            mediaId = "Chunk8-jurw",
            outputFormat = MediaOutputFormat.MP4,
            existingNames = emptySet(),
        )
        assertEquals("reel_Chunk8-jurw.mp4", name)
    }

    @Test
    fun `generates platform-prefixed mp4 and gif filenames`() {
        assertEquals(
            "yt_dQw4w9WgXcQ.mp4",
            FilenameResolver.baseFilename("yt", "dQw4w9WgXcQ", MediaOutputFormat.MP4),
        )
        assertEquals(
            "x_1899999999999999999.gif",
            FilenameResolver.baseFilename("x", "1899999999999999999", MediaOutputFormat.GIF),
        )
        assertEquals(
            "reddit_abc123.mp4",
            FilenameResolver.baseFilename("reddit", "abc123", MediaOutputFormat.MP4),
        )
        assertEquals(
            "gif_3o7aCTPPm4OHfRLSH6.gif",
            FilenameResolver.baseFilename("gif", "3o7aCTPPm4OHfRLSH6", MediaOutputFormat.GIF),
        )
    }

    @Test
    fun `appends incremental numeric suffix on collision preserving extension`() {
        val existing = setOf(
            "gif_ABC123.gif",
            "gif_ABC123_1.gif",
            "gif_ABC123_2.gif",
        )
        assertEquals(
            "gif_ABC123_3.gif",
            FilenameResolver.resolveUniqueFilename("gif", "ABC123", MediaOutputFormat.GIF, existing),
        )
    }

    @Test
    fun `sanitizes unsafe characters in mediaId`() {
        assertEquals(
            "reel_bad_code_1.mp4",
            FilenameResolver.baseFilename("reel", "bad/code:1", MediaOutputFormat.MP4),
        )
    }

    @Test
    fun `matches exact and numbered filenames without false positives`() {
        assertTrue(FilenameResolver.matchesMediaFilename("reel_ABC.mp4", "reel", "ABC", MediaOutputFormat.MP4))
        assertTrue(FilenameResolver.matchesMediaFilename("reel_ABC_1.mp4", "reel", "ABC", MediaOutputFormat.MP4))
        assertTrue(FilenameResolver.matchesMediaFilename("x_ABC_12.gif", "x", "ABC", MediaOutputFormat.GIF))
        assertFalse(FilenameResolver.matchesMediaFilename("x_ABC.mp4", "x", "ABC", MediaOutputFormat.GIF))
        assertFalse(FilenameResolver.matchesMediaFilename("reel_ABCDEF.mp4", "reel", "ABC", MediaOutputFormat.MP4))
        assertFalse(FilenameResolver.matchesMediaFilename("reel_ABC_copy.mp4", "reel", "ABC", MediaOutputFormat.MP4))
    }
}
