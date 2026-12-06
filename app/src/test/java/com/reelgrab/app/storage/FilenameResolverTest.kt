package com.reelgrab.app.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FilenameResolverTest {

    @Test
    fun `generates reel_shortcode mp4 when no collisions exist`() {
        val name = FilenameResolver.resolveUniqueFilename(
            "Chunk8-jurw",
            emptySet(),
        )
        assertEquals("reel_Chunk8-jurw.mp4", name)
    }

    @Test
    fun `appends incremental numeric suffix on collision`() {
        val existing = setOf(
            "reel_ABC123.mp4",
            "reel_ABC123_1.mp4",
            "reel_ABC123_2.mp4",
        )
        assertEquals(
            "reel_ABC123_3.mp4",
            FilenameResolver.resolveUniqueFilename("ABC123", existing),
        )
    }

    @Test
    fun `sanitizes unsafe characters in shortcode`() {
        assertEquals("reel_bad_code_1.mp4", FilenameResolver.baseFilename("bad/code:1"))
    }

    @Test
    fun `matches exact and numbered filenames without false positives`() {
        assertTrue(FilenameResolver.matchesShortcodeFilename("reel_ABC.mp4", "ABC"))
        assertTrue(FilenameResolver.matchesShortcodeFilename("reel_ABC_1.mp4", "ABC"))
        assertTrue(FilenameResolver.matchesShortcodeFilename("reel_ABC_12.mp4", "ABC"))
        assertFalse(FilenameResolver.matchesShortcodeFilename("reel_ABCDEF.mp4", "ABC"))
        assertFalse(FilenameResolver.matchesShortcodeFilename("reel_ABC_copy.mp4", "ABC"))
    }
}
