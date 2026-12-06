package com.reelgrab.app.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReelUrlParserTest {

    private data class CanonicalCase(
        val name: String,
        val input: String,
        val expectedShortcode: String,
        val expectedKind: MediaPathKind,
    )

    private data class ShareCase(
        val name: String,
        val input: String,
        val expectedShareUrl: String,
    )

    private data class InvalidCase(
        val name: String,
        val input: String?,
        val expectedReason: InvalidUrlReason,
    )

    @Test
    fun `canonical url table-driven test suite`() {
        val cases = listOf(
            CanonicalCase(
                "standard www reel with trailing slash",
                "https://www.instagram.com/reel/Chunk8-jurw/",
                "Chunk8-jurw",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "standard reel without trailing slash",
                "https://www.instagram.com/reel/Chunk8-jurw",
                "Chunk8-jurw",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "http scheme upgraded to https canonical",
                "http://instagram.com/reel/CDUMkliABpa/",
                "CDUMkliABpa",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "reels plural path",
                "https://www.instagram.com/reels/Cop84x6u7CP/",
                "Cop84x6u7CP",
                MediaPathKind.REELS,
            ),
            CanonicalCase(
                "post p path",
                "https://instagram.com/p/aye83DjauH/",
                "aye83DjauH",
                MediaPathKind.POST,
            ),
            CanonicalCase(
                "tv path",
                "https://www.instagram.com/tv/BkfuX9UB-eK/",
                "BkfuX9UB-eK",
                MediaPathKind.TV,
            ),
            CanonicalCase(
                "tracking params igsh igshid utm img_index stripped",
                "https://www.instagram.com/reel/ABC123xyz/?igsh=MW9x&igshid=MzRl&utm_source=ig_web_copy_link&utm_medium=share&img_index=1",
                "ABC123xyz",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "fragment stripped",
                "https://instagram.com/p/aye83DjauH/?foo=bar#abc",
                "aye83DjauH",
                MediaPathKind.POST,
            ),
            CanonicalCase(
                "mobile m.instagram.com host",
                "https://m.instagram.com/reel/Mob123_xy/",
                "Mob123_xy",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "instagr.am short host with post",
                "https://instagr.am/p/ShortHost1/",
                "ShortHost1",
                MediaPathKind.POST,
            ),
            CanonicalCase(
                "www.instagr.am host with reel",
                "https://www.instagr.am/reel/ShortHost2/?igshid=123",
                "ShortHost2",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "shared text with surrounding prose and trailing exclamation",
                "Check this out https://www.instagram.com/reel/ABC123/?igsh=xyz!",
                "ABC123",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "multiline caption with emojis and quotes",
                "Watch this cool clip \uD83D\uDD25\n\"https://www.instagram.com/reel/Multiline9/?utm_source=ig_web\"\n#reels #fun",
                "Multiline9",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "url wrapped in parentheses",
                "Saved link (https://instagram.com/reel/Paren123/) for later.",
                "Paren123",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "multiple urls picks instagram reel",
                "My blog https://example.com/post and reel https://www.instagram.com/reel/MultiUrl1/",
                "MultiUrl1",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "bare domain without scheme",
                "www.instagram.com/reel/BareHost1/?igsh=abc",
                "BareHost1",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "username-prefixed reel path",
                "https://www.instagram.com/marvelskies.fc/reel/CWqAgUZgCku/",
                "CWqAgUZgCku",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "username-prefixed reels plural path",
                "https://www.instagram.com/creator_1/reels/UserReels2/",
                "UserReels2",
                MediaPathKind.REELS,
            ),
            CanonicalCase(
                "username-prefixed post path",
                "https://www.instagram.com/nasa/p/UserPost3/?img_index=2",
                "UserPost3",
                MediaPathKind.POST,
            ),
            CanonicalCase(
                "username-prefixed tv path",
                "https://www.instagram.com/creator.name/tv/UserTv4/",
                "UserTv4",
                MediaPathKind.TV,
            ),
            CanonicalCase(
                "l.instagram.com redirector wrapper decoded",
                "https://l.instagram.com/?u=https%3A%2F%2Fwww.instagram.com%2Freel%2FWrapped99%2F%3Figsh%3Dxyz&e=AT123",
                "Wrapped99",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "google amp wrapper from chrome",
                "https://www.google.com/amp/s/www.instagram.com/reel/AmpReel77/?igsh=xyz",
                "AmpReel77",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "google url redirect wrapper",
                "https://www.google.com/url?q=https%3A%2F%2Fwww.instagram.com%2Freel%2FGoogleUrl8%2F%3Futm_source%3Dig&sa=D",
                "GoogleUrl8",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "instagram amp prefix path",
                "https://www.instagram.com/amp/reel/IgAmp55/",
                "IgAmp55",
                MediaPathKind.REEL,
            ),
            CanonicalCase(
                "embed path normalized to canonical reel",
                "https://www.instagram.com/p/Embed11/embed/captioned/",
                "Embed11",
                MediaPathKind.POST,
            ),
            CanonicalCase(
                "private long 39-char shortcode with hyphen and underscore",
                "https://www.instagram.com/p/Chunk8-jurw_ABCDEFGHIJKLMNOPQRSTUVWXYZ12/",
                "Chunk8-jurw_ABCDEFGHIJKLMNOPQRSTUVWXYZ12",
                MediaPathKind.POST,
            ),
        )

        for (case in cases) {
            val result = ReelUrlParser.parse(case.input)
            assertTrue("${case.name}: expected Canonical, got $result", result is ParseResult.Canonical)
            val canonical = result as ParseResult.Canonical
            assertEquals("${case.name}: shortcode mismatch", case.expectedShortcode, canonical.shortcode)
            assertEquals(
                "${case.name}: canonicalUrl mismatch",
                "https://www.instagram.com/reel/${case.expectedShortcode}/",
                canonical.canonicalUrl,
            )
            assertEquals("${case.name}: kind mismatch", case.expectedKind, canonical.sourceKind)
        }
    }

    @Test
    fun `share short link table-driven test suite`() {
        val cases = listOf(
            ShareCase(
                "share reel link",
                "https://www.instagram.com/share/reel/BA1234xyz/",
                "https://www.instagram.com/share/reel/BA1234xyz/",
            ),
            ShareCase(
                "share short r link",
                "https://instagram.com/share/r/ShortR99?igsh=abc",
                "https://www.instagram.com/share/r/ShortR99/",
            ),
            ShareCase(
                "share direct code link",
                "Look at this https://www.instagram.com/share/DirectSh1",
                "https://www.instagram.com/share/DirectSh1/",
            ),
            ShareCase(
                "share p link via mobile host",
                "https://m.instagram.com/share/p/PostSh88/?utm_source=share",
                "https://www.instagram.com/share/p/PostSh88/",
            ),
        )

        for (case in cases) {
            val result = ReelUrlParser.parse(case.input)
            assertTrue("${case.name}: expected ShareLink, got $result", result is ParseResult.ShareLink)
            assertEquals(case.expectedShareUrl, (result as ParseResult.ShareLink).shareUrl)
        }
    }

    @Test
    fun `invalid url table-driven test suite`() {
        val cases = listOf(
            InvalidCase("null input", null, InvalidUrlReason.EMPTY_INPUT),
            InvalidCase("blank input", "   \n\t ", InvalidUrlReason.EMPTY_INPUT),
            InvalidCase("plain text without url", "Just some random text", InvalidUrlReason.NO_URL_FOUND),
            InvalidCase("tiktok link rejected", "https://www.tiktok.com/@user/video/12345", InvalidUrlReason.NOT_INSTAGRAM_HOST),
            InvalidCase("youtube link rejected", "https://youtu.be/dQw4w9WgXcQ", InvalidUrlReason.NOT_INSTAGRAM_HOST),
            InvalidCase("lookalike host rejected", "https://instagram.com.evil.com/reel/ABC123/", InvalidUrlReason.NOT_INSTAGRAM_HOST),
            InvalidCase("l.instagram wrapping non-instagram rejected", "https://l.instagram.com/?u=https%3A%2F%2Fexample.com%2Freel%2FABC123", InvalidUrlReason.NOT_INSTAGRAM_HOST),
            InvalidCase("instagram homepage rejected", "https://www.instagram.com/", InvalidUrlReason.UNSUPPORTED_PATH),
            InvalidCase("instagram profile url rejected", "https://www.instagram.com/nasa/", InvalidUrlReason.UNSUPPORTED_PATH),
            InvalidCase("instagram audio url rejected", "https://www.instagram.com/reels/audio/1234567890/", InvalidUrlReason.UNSUPPORTED_PATH),
            InvalidCase("instagram stories url rejected", "https://www.instagram.com/stories/nasa/12345/", InvalidUrlReason.UNSUPPORTED_PATH),
            InvalidCase("instagram explore url rejected", "https://www.instagram.com/explore/tags/space/", InvalidUrlReason.UNSUPPORTED_PATH),
            InvalidCase("too short shortcode rejected", "https://www.instagram.com/reel/abc/", InvalidUrlReason.INVALID_SHORTCODE),
        )

        for (case in cases) {
            val result = ReelUrlParser.parse(case.input)
            assertTrue("${case.name}: expected Invalid, got $result", result is ParseResult.Invalid)
            assertEquals("${case.name}: reason mismatch", case.expectedReason, (result as ParseResult.Invalid).reason)
        }
    }

    @Test
    fun `login next wrapper only unwrapped when explicitly allowed`() {
        val loginWrapped = "https://www.instagram.com/accounts/login/?next=%2Freel%2FShareTarget1%2F"
        val blockedDirect = ReelUrlParser.parse(loginWrapped, allowLoginNextUnwrap = false)
        assertTrue(blockedDirect is ParseResult.Invalid)

        val unwrappedRedirect = ReelUrlParser.parse(loginWrapped, allowLoginNextUnwrap = true)
        assertTrue(unwrappedRedirect is ParseResult.Canonical)
        assertEquals("ShareTarget1", (unwrappedRedirect as ParseResult.Canonical).shortcode)
    }
}
