package com.reelgrab.app.resolve

import com.reelgrab.app.resolve.model.MediaProduct
import com.reelgrab.app.resolve.model.XdtShortcodeMedia

data class ProgressiveCandidate(
    val url: String,
    val width: Int = 0,
    val height: Int = 0,
    val bitrateBps: Long = 0L,
    val hasAudio: Boolean = true,
) {
    val pixels: Long get() = width.toLong() * height.toLong()
}

data class MediaCandidates(
    val progressive: List<ProgressiveCandidate> = emptyList(),
    val dashManifestXml: String? = null,
    val sourceLabel: String = "",
    val headers: Map<String, String> = emptyMap(),
)

sealed interface ResolvedMedia {
    val source: String
    val headers: Map<String, String>
    val width: Int
    val height: Int
    val modeLabel: String

    data class Progressive(
        val url: String,
        override val width: Int,
        override val height: Int,
        val bitrateBps: Long,
        override val source: String,
        override val headers: Map<String, String>,
    ) : ResolvedMedia {
        override val modeLabel: String get() = "progressive"
    }

    data class DashMux(
        val videoUrl: String,
        val audioUrl: String,
        override val width: Int,
        override val height: Int,
        val videoBitrateBps: Long,
        val audioBitrateBps: Long,
        override val source: String,
        override val headers: Map<String, String>,
        val fallbackProgressive: Progressive? = null,
    ) : ResolvedMedia {
        override val modeLabel: String get() = "dash"
    }
}

/**
 * Selects the highest-quality video (preferring original progressive MP4 when it matches
 * or beats DASH resolution, and falling back to DASH video+audio muxing when DASH is higher
 * resolution or progressive is unavailable/silent).
 */
object MediaSelector {

    fun fromMediaProduct(
        product: MediaProduct,
        sourceLabel: String,
        headers: Map<String, String>,
    ): MediaCandidates? {
        val target = selectProductItem(product) ?: return null
        val hasAudio = target.hasAudio ?: true
        val progressive = buildList {
            for (v in target.videoVersions) {
                val u = v.url?.takeIf { it.startsWith("http") } ?: continue
                add(
                    ProgressiveCandidate(
                        url = u,
                        width = v.width ?: 0,
                        height = v.height ?: 0,
                        bitrateBps = v.bandwidth ?: 0L,
                        hasAudio = hasAudio,
                    )
                )
            }
            val direct = target.videoUrl?.takeIf { it.startsWith("http") }
            if (direct != null) {
                add(
                    ProgressiveCandidate(
                        url = direct,
                        width = target.originalWidth ?: 0,
                        height = target.originalHeight ?: 0,
                        hasAudio = hasAudio,
                    )
                )
            }
        }
        return MediaCandidates(
            progressive = progressive,
            dashManifestXml = target.videoDashManifest,
            sourceLabel = sourceLabel,
            headers = headers,
        )
    }

    fun fromXdtShortcodeMedia(
        media: XdtShortcodeMedia,
        sourceLabel: String,
        headers: Map<String, String>,
    ): MediaCandidates? {
        val target = selectXdtItem(media) ?: return null
        val hasAudio = target.hasAudio ?: true
        val progressive = buildList {
            for (v in target.videoVersions) {
                val u = v.url?.takeIf { it.startsWith("http") } ?: continue
                add(
                    ProgressiveCandidate(
                        url = u,
                        width = v.width ?: 0,
                        height = v.height ?: 0,
                        bitrateBps = v.bandwidth ?: 0L,
                        hasAudio = hasAudio,
                    )
                )
            }
            val direct = target.videoUrl?.takeIf { it.startsWith("http") }
            if (direct != null) {
                add(
                    ProgressiveCandidate(
                        url = direct,
                        width = target.dimensions?.width ?: 0,
                        height = target.dimensions?.height ?: 0,
                        hasAudio = hasAudio,
                    )
                )
            }
        }
        return MediaCandidates(
            progressive = progressive,
            dashManifestXml = target.dashInfo?.videoDashManifest,
            sourceLabel = sourceLabel,
            headers = headers,
        )
    }

    fun selectBest(candidates: MediaCandidates): ResolvedMedia? {
        val uniqueProgressive = candidates.progressive
            .filter { it.url.startsWith("http") }
            .distinctBy { it.url }

        val bestProg = uniqueProgressive.maxWithOrNull(
            compareBy<ProgressiveCandidate>(
                { it.hasAudio },
                { it.pixels },
                { maxOf(it.width, it.height) },
                { it.bitrateBps },
            )
        )

        val dash = candidates.dashManifestXml
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { DashManifestParser.parse(it) }.getOrNull() }

        val bestDashVideo = dash?.videoTracks
            ?.filter { it.url.startsWith("http") && isMp4MuxableVideoCodec(it.codecs, it.mimeType) }
            ?.maxWithOrNull(
                compareBy<DashTrack>(
                    { it.codecs.isNotBlank() },
                    { it.pixels },
                    { maxOf(it.width, it.height) },
                    { it.bandwidth },
                )
            )

        val bestDashAudio = dash?.audioTracks
            ?.filter { it.url.startsWith("http") && isMp4MuxableAudioCodec(it.codecs, it.mimeType) }
            ?.maxWithOrNull(
                compareBy<DashTrack>(
                    { it.codecs.isNotBlank() },
                    { it.bandwidth },
                )
            )

        val progressiveModel = bestProg?.let {
            ResolvedMedia.Progressive(
                url = it.url,
                width = it.width,
                height = it.height,
                bitrateBps = it.bitrateBps,
                source = candidates.sourceLabel,
                headers = candidates.headers,
            )
        }

        if (bestProg == null) {
            if (bestDashVideo != null && bestDashAudio != null) {
                return ResolvedMedia.DashMux(
                    videoUrl = bestDashVideo.url,
                    audioUrl = bestDashAudio.url,
                    width = bestDashVideo.width,
                    height = bestDashVideo.height,
                    videoBitrateBps = bestDashVideo.bandwidth,
                    audioBitrateBps = bestDashAudio.bandwidth,
                    source = candidates.sourceLabel,
                    headers = candidates.headers,
                )
            }
            if (bestDashVideo != null) {
                // Silent reel without audio track
                return ResolvedMedia.Progressive(
                    url = bestDashVideo.url,
                    width = bestDashVideo.width,
                    height = bestDashVideo.height,
                    bitrateBps = bestDashVideo.bandwidth,
                    source = candidates.sourceLabel,
                    headers = candidates.headers,
                )
            }
            return null
        }

        if (bestDashVideo != null && bestDashAudio != null) {
            val dashBeatsProgressiveResolution = bestDashVideo.pixels > bestProg.pixels
            val progSilentWhileDashHasAudio = !bestProg.hasAudio
            val progMissingDimensions = bestProg.pixels == 0L && bestDashVideo.pixels > 0L

            if (dashBeatsProgressiveResolution || progSilentWhileDashHasAudio || progMissingDimensions) {
                return ResolvedMedia.DashMux(
                    videoUrl = bestDashVideo.url,
                    audioUrl = bestDashAudio.url,
                    width = bestDashVideo.width,
                    height = bestDashVideo.height,
                    videoBitrateBps = bestDashVideo.bandwidth,
                    audioBitrateBps = bestDashAudio.bandwidth,
                    source = candidates.sourceLabel,
                    headers = candidates.headers,
                    fallbackProgressive = progressiveModel,
                )
            }
        }

        // Prefer original progressive MP4 when it matches or beats DASH resolution
        return progressiveModel
    }

    private fun selectProductItem(product: MediaProduct): MediaProduct? {
        if (product.videoVersions.isNotEmpty() || !product.videoDashManifest.isNullOrBlank() || !product.videoUrl.isNullOrBlank()) {
            return product
        }
        return product.carouselMedia.firstOrNull {
            it.videoVersions.isNotEmpty() || !it.videoDashManifest.isNullOrBlank() || !it.videoUrl.isNullOrBlank()
        }
    }

    private fun selectXdtItem(media: XdtShortcodeMedia): XdtShortcodeMedia? {
        if (!media.videoUrl.isNullOrBlank() || media.videoVersions.isNotEmpty() || !media.dashInfo?.videoDashManifest.isNullOrBlank()) {
            return media
        }
        return media.sidecar?.edges?.mapNotNull { it.node }?.firstOrNull {
            !it.videoUrl.isNullOrBlank() || it.videoVersions.isNotEmpty() || !it.dashInfo?.videoDashManifest.isNullOrBlank()
        }
    }

    private fun isMp4MuxableVideoCodec(codecs: String, mimeType: String): Boolean {
        val c = codecs.trim().lowercase()
        if (c.isEmpty()) return mimeType.contains("mp4")
        if (c.startsWith("vp0") || c.startsWith("vp8") || c.startsWith("vp9") || c.startsWith("av01") || c.startsWith("av1")) {
            return false
        }
        return c.startsWith("avc") || c.startsWith("hev") || c.startsWith("hvc") || c.startsWith("mp4v")
    }

    private fun isMp4MuxableAudioCodec(codecs: String, mimeType: String): Boolean {
        val c = codecs.trim().lowercase()
        if (c.isEmpty()) return mimeType.contains("mp4")
        return c.startsWith("mp4a")
    }
}
