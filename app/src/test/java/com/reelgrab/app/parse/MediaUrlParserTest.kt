package com.reelgrab.app.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaUrlParserTest {

    private data class CanonicalCase(
        val name: String,
        val input: String,
        val expectedPlatform: MediaPlatform,
        val expectedId: String,
        val expectedCanonicalUrl: String,
        val expectedPreferGif: Boolean = false,
    )

    private data class ShareCase(
        val name: String,
        val input: String,
        val expectedPlatform: MediaPlatform,
        val expectedShareUrl: String,
    )

    private data class InvalidCase(
        val name: String,
        val input: String?,
        val expectedReason: InvalidUrlReason,
    )

    @Test
    fun `canonical multi-platform url table-driven suite`() {
        val cases = listOf(
            // Instagram
            CanonicalCase(
                "instagram standard reel",
                "https://www.instagram.com/reel/Chunk8-jurw/",
                MediaPlatform.INSTAGRAM,
                "Chunk8-jurw",
                "https://www.instagram.com/reel/Chunk8-jurw/",
            ),
            CanonicalCase(
                "instagram username reel with prose and tracking",
                "Check this out https://www.instagram.com/aksscameraroll/reel/Dgk9J9eT2LH/?igsh=xyz!",
                MediaPlatform.INSTAGRAM,
                "Dgk9J9eT2LH",
                "https://www.instagram.com/reel/Dgk9J9eT2LH/",
            ),
            CanonicalCase(
                "instagram reels plural",
                "https://www.instagram.com/reels/Cop84x6u7CP/",
                MediaPlatform.INSTAGRAM,
                "Cop84x6u7CP",
                "https://www.instagram.com/reel/Cop84x6u7CP/",
            ),
            CanonicalCase(
                "instagram p post",
                "https://instagr.am/p/aye83DjauH/?utm_source=ig",
                MediaPlatform.INSTAGRAM,
                "aye83DjauH",
                "https://www.instagram.com/reel/aye83DjauH/",
            ),
            CanonicalCase(
                "instagram l.instagram redirector decoded",
                "https://l.instagram.com/?u=https%3A%2F%2Fwww.instagram.com%2Freel%2FWrapped99%2F%3Figsh%3Dxyz",
                MediaPlatform.INSTAGRAM,
                "Wrapped99",
                "https://www.instagram.com/reel/Wrapped99/",
            ),
            CanonicalCase(
                "instagram google amp wrapper",
                "https://www.google.com/amp/s/www.instagram.com/reel/AmpReel77/?igsh=xyz",
                MediaPlatform.INSTAGRAM,
                "AmpReel77",
                "https://www.instagram.com/reel/AmpReel77/",
            ),
            CanonicalCase(
                "instagram private long shortcode",
                "https://www.instagram.com/p/Chunk8-jurw_ABCDEFGHIJKLMNOPQRSTUVWXYZ12/",
                MediaPlatform.INSTAGRAM,
                "Chunk8-jurw_ABCDEFGHIJKLMNOPQRSTUVWXYZ12",
                "https://www.instagram.com/reel/Chunk8-jurw_ABCDEFGHIJKLMNOPQRSTUVWXYZ12/",
            ),
            CanonicalCase(
                "multiple urls picks first supported media url",
                "My blog https://example.com/post and reel https://m.instagram.com/tv/BkfuX9UB-eK/",
                MediaPlatform.INSTAGRAM,
                "BkfuX9UB-eK",
                "https://www.instagram.com/reel/BkfuX9UB-eK/",
            ),

            // Twitter / X
            CanonicalCase(
                "x status link with tracking",
                "https://x.com/NASA/status/623160978427936768?s=20&t=abc123",
                MediaPlatform.TWITTER,
                "623160978427936768",
                "https://x.com/i/status/623160978427936768",
            ),
            CanonicalCase(
                "twitter mobile status with /video/1 suffix",
                "Watch https://mobile.twitter.com/SpaceX/status/1840123456789012345/video/1!",
                MediaPlatform.TWITTER,
                "1840123456789012345",
                "https://x.com/i/status/1840123456789012345",
            ),
            CanonicalCase(
                "x /i/status link",
                "https://x.com/i/status/1840123456789012345",
                MediaPlatform.TWITTER,
                "1840123456789012345",
                "https://x.com/i/status/1840123456789012345",
            ),
            CanonicalCase(
                "fxtwitter / vxtwitter wrapper normalized",
                "https://vxtwitter.com/user1/status/1840123456789012345",
                MediaPlatform.TWITTER,
                "1840123456789012345",
                "https://x.com/i/status/1840123456789012345",
            ),
            CanonicalCase(
                "direct video.twimg.com tweet_video marked as gif",
                "https://video.twimg.com/tweet_video/Gabc123XYZ.mp4",
                MediaPlatform.TWITTER,
                "Gabc123XYZ",
                "https://video.twimg.com/tweet_video/Gabc123XYZ.mp4",
                expectedPreferGif = true,
            ),

            // YouTube
            CanonicalCase(
                "youtube standard watch url",
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ&feature=share&si=xyz",
                MediaPlatform.YOUTUBE,
                "dQw4w9WgXcQ",
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            ),
            CanonicalCase(
                "youtu.be short share url with timestamp",
                "Look at this https://youtu.be/M7lc1UVf-VE?t=42&si=abc",
                MediaPlatform.YOUTUBE,
                "M7lc1UVf-VE",
                "https://www.youtube.com/watch?v=M7lc1UVf-VE",
            ),
            CanonicalCase(
                "youtube shorts url",
                "https://youtube.com/shorts/jNQXAC9IVRw?si=123",
                MediaPlatform.YOUTUBE,
                "jNQXAC9IVRw",
                "https://www.youtube.com/watch?v=jNQXAC9IVRw",
            ),
            CanonicalCase(
                "mobile youtube live url",
                "https://m.youtube.com/live/jNQXAC9IVRw?si=999",
                MediaPlatform.YOUTUBE,
                "jNQXAC9IVRw",
                "https://www.youtube.com/watch?v=jNQXAC9IVRw",
            ),
            CanonicalCase(
                "youtube attribution link unwrapped",
                "https://www.youtube.com/attribution_link?u=%2Fwatch%3Fv%3DdQw4w9WgXcQ%26feature%3Dshare",
                MediaPlatform.YOUTUBE,
                "dQw4w9WgXcQ",
                "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            ),

            // Reddit
            CanonicalCase(
                "reddit post comments url",
                "https://www.reddit.com/r/videos/comments/6rrwyj/that_small_heart_attack/",
                MediaPlatform.REDDIT,
                "6rrwyj",
                "https://www.reddit.com/comments/6rrwyj/",
            ),
            CanonicalCase(
                "old reddit post url",
                "https://old.reddit.com/r/aww/comments/90bu6w/heat_index/?utm_source=share",
                MediaPlatform.REDDIT,
                "90bu6w",
                "https://www.reddit.com/comments/90bu6w/",
            ),
            CanonicalCase(
                "redd.it short link",
                "https://redd.it/124pp33",
                MediaPlatform.REDDIT,
                "124pp33",
                "https://www.reddit.com/comments/124pp33/",
            ),
            CanonicalCase(
                "v.redd.it direct video",
                "https://v.redd.it/zv89llsvexdz",
                MediaPlatform.REDDIT,
                "zv89llsvexdz",
                "https://v.redd.it/zv89llsvexdz",
            ),

            // GIFs
            CanonicalCase(
                "i.redd.it gif",
                "https://i.redd.it/abcdef123456.gif",
                MediaPlatform.GIF,
                "abcdef123456",
                "https://i.redd.it/abcdef123456.gif",
                expectedPreferGif = true,
            ),
            CanonicalCase(
                "direct generic gif url",
                "https://cdn.example.org/assets/funny-cat.gif?v=2",
                MediaPlatform.GIF,
                "funny-cat",
                "https://cdn.example.org/assets/funny-cat.gif?v=2",
                expectedPreferGif = true,
            ),
            CanonicalCase(
                "giphy page url",
                "https://giphy.com/gifs/cat-dancing-3o7aCTPPm4OHfRLSH6",
                MediaPlatform.GIF,
                "3o7aCTPPm4OHfRLSH6",
                "https://giphy.com/gifs/cat-dancing-3o7aCTPPm4OHfRLSH6",
                expectedPreferGif = true,
            ),
            CanonicalCase(
                "media.giphy.com direct gif",
                "https://media.giphy.com/media/3o7aCTPPm4OHfRLSH6/giphy.gif",
                MediaPlatform.GIF,
                "3o7aCTPPm4OHfRLSH6",
                "https://media.giphy.com/media/3o7aCTPPm4OHfRLSH6/giphy.gif",
                expectedPreferGif = true,
            ),
            CanonicalCase(
                "tenor view page url",
                "https://tenor.com/view/cat-vibing-cat-dancing-gif-18653159",
                MediaPlatform.GIF,
                "18653159",
                "https://tenor.com/view/cat-vibing-cat-dancing-gif-18653159",
                expectedPreferGif = true,
            ),
            CanonicalCase(
                "imgur gifv url",
                "https://i.imgur.com/XyZ9876.gifv",
                MediaPlatform.GIF,
                "XyZ9876",
                "https://i.imgur.com/XyZ9876.gifv",
                expectedPreferGif = true,
            ),
        )

        for (case in cases) {
            val result = MediaUrlParser.parse(case.input)
            assertTrue("${case.name}: expected Canonical, got $result", result is ParseResult.Canonical)
            val canonical = result as ParseResult.Canonical
            assertEquals("${case.name}: platform", case.expectedPlatform, canonical.platform)
            assertEquals("${case.name}: id", case.expectedId, canonical.mediaId)
            assertEquals("${case.name}: canonicalUrl", case.expectedCanonicalUrl, canonical.canonicalUrl)
            assertEquals("${case.name}: preferGif", case.expectedPreferGif, canonical.preferGif)
        }
    }

    @Test
    fun `share redirect link table-driven suite`() {
        val cases = listOf(
            ShareCase(
                "instagram share r link",
                "https://www.instagram.com/share/r/ShortR99/",
                MediaPlatform.INSTAGRAM,
                "https://www.instagram.com/share/r/ShortR99/",
            ),
            ShareCase(
                "twitter t.co link",
                "https://t.co/BJYgOjSeGA",
                MediaPlatform.TWITTER,
                "https://t.co/BJYgOjSeGA",
            ),
            ShareCase(
                "reddit mobile /r/sub/s/code share link",
                "https://www.reddit.com/r/unexpected/s/AbCdEf1234",
                MediaPlatform.REDDIT,
                "https://www.reddit.com/r/unexpected/s/AbCdEf1234",
            ),
            ShareCase(
                "giphy gph.is short link",
                "https://gph.is/2abcXYZ",
                MediaPlatform.GIF,
                "https://gph.is/2abcXYZ",
            ),
        )

        for (case in cases) {
            val result = MediaUrlParser.parse(case.input)
            assertTrue("${case.name}: expected ShareLink, got $result", result is ParseResult.ShareLink)
            val share = result as ParseResult.ShareLink
            assertEquals("${case.name}: platform", case.expectedPlatform, share.platform)
            assertEquals("${case.name}: url", case.expectedShareUrl, share.shareUrl)
        }
    }

    @Test
    fun `invalid url table-driven suite`() {
        val cases = listOf(
            InvalidCase("null input", null, InvalidUrlReason.EMPTY_INPUT),
            InvalidCase("blank input", "  \n ", InvalidUrlReason.EMPTY_INPUT),
            InvalidCase("no url", "hello world", InvalidUrlReason.NO_URL_FOUND),
            InvalidCase("unsupported host", "https://example.com/video/123", InvalidUrlReason.UNSUPPORTED_HOST),
            InvalidCase("instagram audio url rejected", "https://www.instagram.com/reels/audio/123456/", InvalidUrlReason.UNSUPPORTED_PATH),
            InvalidCase("twitter profile without status", "https://x.com/NASA", InvalidUrlReason.UNSUPPORTED_PATH),
            InvalidCase("youtube homepage", "https://www.youtube.com/", InvalidUrlReason.UNSUPPORTED_PATH),
            InvalidCase("reddit static image rejected", "https://i.redd.it/photo123.jpg", InvalidUrlReason.UNSUPPORTED_PATH),
            InvalidCase("invalid youtube id", "https://www.youtube.com/watch?v=short", InvalidUrlReason.INVALID_MEDIA_ID),
        )

        for (case in cases) {
            val result = MediaUrlParser.parse(case.input)
            assertTrue("${case.name}: expected Invalid, got $result", result is ParseResult.Invalid)
            assertEquals("${case.name}: reason", case.expectedReason, (result as ParseResult.Invalid).reason)
        }
    }

    @Test
    fun `login next wrapper only unwrapped when explicitly allowed`() {
        val loginWrapped = "https://www.instagram.com/accounts/login/?next=%2Freel%2FShareTarget1%2F"
        assertTrue(MediaUrlParser.parse(loginWrapped, allowLoginNextUnwrap = false) is ParseResult.Invalid)
        val unwrapped = MediaUrlParser.parse(loginWrapped, allowLoginNextUnwrap = true)
        assertTrue(unwrapped is ParseResult.Canonical)
        assertEquals("ShareTarget1", (unwrapped as ParseResult.Canonical).mediaId)
    }
}
