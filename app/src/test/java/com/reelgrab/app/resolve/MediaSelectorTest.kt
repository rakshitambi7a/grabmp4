package com.reelgrab.app.resolve

import com.reelgrab.app.resolve.model.MediaProduct
import com.reelgrab.app.resolve.model.VideoVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSelectorTest {

    private val sampleDashMpd = """
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" minBufferTime="PT1.500S" type="static">
          <Period>
            <AdaptationSet mimeType="video/mp4" contentType="video">
              <Representation id="v720" codecs="avc1.64001f" width="720" height="1280" bandwidth="1500000">
                <BaseURL>https://cdn.example.com/v720.mp4</BaseURL>
              </Representation>
              <Representation id="v1080_low" codecs="avc1.64002a" width="1080" height="1920" bandwidth="2400000">
                <BaseURL>https://cdn.example.com/v1080_low.mp4</BaseURL>
              </Representation>
              <Representation id="v1080_high" codecs="avc1.64002a" width="1080" height="1920" bandwidth="4200000">
                <BaseURL>https://cdn.example.com/v1080_high.mp4</BaseURL>
              </Representation>
            </AdaptationSet>
            <AdaptationSet mimeType="audio/mp4" contentType="audio">
              <Representation id="a64" codecs="mp4a.40.2" bandwidth="64000">
                <BaseURL>https://cdn.example.com/a64.mp4</BaseURL>
              </Representation>
              <Representation id="a128" codecs="mp4a.40.2" bandwidth="128000">
                <BaseURL>https://cdn.example.com/a128.mp4</BaseURL>
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    @Test
    fun `picks highest resolution and bitrate progressive when matching DASH resolution`() {
        val product = MediaProduct(
            videoVersions = listOf(
                VideoVersion(url = "https://cdn.example.com/prog_480.mp4", width = 480, height = 854, bandwidth = 800_000),
                VideoVersion(url = "https://cdn.example.com/prog_1080_low.mp4", width = 1080, height = 1920, bandwidth = 2_000_000),
                VideoVersion(url = "https://cdn.example.com/prog_1080_best.mp4", width = 1080, height = 1920, bandwidth = 3_800_000),
            ),
            videoDashManifest = sampleDashMpd,
            hasAudio = true,
        )

        val candidates = MediaSelector.fromMediaProduct(product, "GraphQL", emptyMap())!!
        val selected = MediaSelector.selectBest(candidates)

        assertTrue(selected is ResolvedMedia.Progressive)
        val prog = selected as ResolvedMedia.Progressive
        assertEquals("https://cdn.example.com/prog_1080_best.mp4", prog.url)
        assertEquals(1080, prog.width)
        assertEquals(1920, prog.height)
    }

    @Test
    fun `selects DASH mux when DASH has strictly higher resolution than progressive`() {
        val product = MediaProduct(
            videoVersions = listOf(
                VideoVersion(url = "https://cdn.example.com/prog_720.mp4", width = 720, height = 1280, bandwidth = 1_600_000),
            ),
            videoDashManifest = sampleDashMpd,
            hasAudio = true,
        )

        val candidates = MediaSelector.fromMediaProduct(product, "GraphQL", emptyMap())!!
        val selected = MediaSelector.selectBest(candidates)

        assertTrue(selected is ResolvedMedia.DashMux)
        val dash = selected as ResolvedMedia.DashMux
        assertEquals("https://cdn.example.com/v1080_high.mp4", dash.videoUrl)
        assertEquals("https://cdn.example.com/a128.mp4", dash.audioUrl)
        assertEquals(1080, dash.width)
        assertEquals(4_200_000L, dash.videoBitrateBps)
        assertEquals(128_000L, dash.audioBitrateBps)
    }

    @Test
    fun `selects DASH mux when progressive is marked silent`() {
        val product = MediaProduct(
            videoVersions = listOf(
                VideoVersion(url = "https://cdn.example.com/prog_silent.mp4", width = 1080, height = 1920),
            ),
            videoDashManifest = sampleDashMpd,
            hasAudio = false,
        )

        val candidates = MediaSelector.fromMediaProduct(product, "GraphQL", emptyMap())!!
        val selected = MediaSelector.selectBest(candidates)

        assertTrue(selected is ResolvedMedia.DashMux)
        val dash = selected as ResolvedMedia.DashMux
        assertEquals("https://cdn.example.com/v1080_high.mp4", dash.videoUrl)
        assertEquals("https://cdn.example.com/a128.mp4", dash.audioUrl)
    }

    @Test
    fun `unescapes xml entities in DASH BaseURL`() {
        val xmlWithEntities = """
            <MPD>
              <Period>
                <AdaptationSet mimeType="video/mp4">
                  <Representation width="1080" height="1920" bandwidth="3000000" codecs="avc1.64002a">
                    <BaseURL>https://cdn.example.com/video.mp4?a=1&amp;b=2</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val manifest = DashManifestParser.parse(xmlWithEntities)
        assertEquals(1, manifest.videoTracks.size)
        assertEquals("https://cdn.example.com/video.mp4?a=1&b=2", manifest.videoTracks.first().url)
    }

    @Test
    fun `skips VP9 DASH track in favor of MP4-muxable AVC or progressive fallback`() {
        val mpdWithVp9AndAvc = """
            <MPD>
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation width="1440" height="2560" bandwidth="5000000" codecs="vp09.00.41.08">
                    <BaseURL>https://cdn.example.com/v1440_vp9.mp4</BaseURL>
                  </Representation>
                  <Representation width="1080" height="1920" bandwidth="3000000" codecs="avc1.64002a">
                    <BaseURL>https://cdn.example.com/v1080_avc.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4">
                  <Representation bandwidth="64000" codecs="mp4a.40.5">
                    <BaseURL>https://cdn.example.com/a64.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val product = MediaProduct(
            videoVersions = listOf(VideoVersion(url = "https://cdn.example.com/prog.mp4", type = 101)),
            videoDashManifest = mpdWithVp9AndAvc,
            hasAudio = true,
        )
        val candidates = MediaSelector.fromMediaProduct(product, "WebMetadata", emptyMap())!!
        val selected = MediaSelector.selectBest(candidates)
        assertTrue(selected is ResolvedMedia.DashMux)
        val dash = selected as ResolvedMedia.DashMux
        assertEquals("https://cdn.example.com/v1080_avc.mp4", dash.videoUrl)
        assertEquals("https://cdn.example.com/prog.mp4", dash.fallbackProgressive?.url)

        // When ONLY VP9 DASH exists, fall back cleanly to progressive MP4 instead of failing MediaMuxer
        val vp9OnlyMpd = """
            <MPD>
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation width="1440" height="2560" bandwidth="5000000" codecs="vp09.00.41.08">
                    <BaseURL>https://cdn.example.com/v1440_vp9.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4">
                  <Representation bandwidth="64000" codecs="mp4a.40.5">
                    <BaseURL>https://cdn.example.com/a64.mp4</BaseURL>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val vp9OnlyProduct = MediaProduct(
            videoVersions = listOf(VideoVersion(url = "https://cdn.example.com/prog_fallback.mp4", type = 101)),
            videoDashManifest = vp9OnlyMpd,
            hasAudio = true,
        )
        val vp9Selected = MediaSelector.selectBest(
            MediaSelector.fromMediaProduct(vp9OnlyProduct, "WebMetadata", emptyMap())!!
        )
        assertTrue(vp9Selected is ResolvedMedia.Progressive)
        assertEquals("https://cdn.example.com/prog_fallback.mp4", (vp9Selected as ResolvedMedia.Progressive).url)
    }
}
