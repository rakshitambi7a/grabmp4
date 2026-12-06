package com.reelgrab.app.resolve

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

data class DashTrack(
    val url: String,
    val isVideo: Boolean,
    val width: Int,
    val height: Int,
    val bandwidth: Long,
    val mimeType: String,
    val codecs: String,
) {
    val pixels: Long get() = width.toLong() * height.toLong()
}

data class DashManifest(
    val videoTracks: List<DashTrack>,
    val audioTracks: List<DashTrack>,
)

/**
 * Parses MPEG-DASH MPD XML strings (`video_dash_manifest`) using standard DOM XML
 * (available identically on JVM unit tests and Android API 31+).
 */
object DashManifestParser {
    fun parse(mpdXml: String): DashManifest {
        if (mpdXml.isBlank()) return DashManifest(emptyList(), emptyList())

        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            try {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (_: Exception) {
                // Ignore if XML parser implementation does not support optional feature flags
            }
        }

        val document = factory.newDocumentBuilder().parse(InputSource(StringReader(mpdXml.trim())))
        val adaptationSets = document.getElementsByTagName("AdaptationSet")

        val videos = mutableListOf<DashTrack>()
        val audios = mutableListOf<DashTrack>()

        for (i in 0 until adaptationSets.length) {
            val adaptation = adaptationSets.item(i) as? Element ?: continue
            val setMime = adaptation.getAttribute("mimeType")
            val setCodecs = adaptation.getAttribute("codecs")
            val setContentType = adaptation.getAttribute("contentType")

            val reps = adaptation.getElementsByTagName("Representation")
            for (j in 0 until reps.length) {
                val rep = reps.item(j) as? Element ?: continue
                val baseUrl = firstChildText(rep, "BaseURL")?.trim()
                if (baseUrl.isNullOrBlank()) continue

                val mime = rep.getAttribute("mimeType").ifBlank { setMime }.lowercase()
                val codecs = rep.getAttribute("codecs").ifBlank { setCodecs }.lowercase()
                val bandwidth = rep.getAttribute("bandwidth").toLongOrNull() ?: 0L
                val width = rep.getAttribute("width").toIntOrNull()
                    ?: adaptation.getAttribute("width").toIntOrNull() ?: 0
                val height = rep.getAttribute("height").toIntOrNull()
                    ?: adaptation.getAttribute("height").toIntOrNull() ?: 0

                val isAudio = mime.startsWith("audio/") ||
                    setContentType.equals("audio", ignoreCase = true) ||
                    codecs.startsWith("mp4a") ||
                    codecs.startsWith("opus")
                val isVideo = !isAudio && (
                    mime.startsWith("video/") ||
                        setContentType.equals("video", ignoreCase = true) ||
                        width > 0 ||
                        height > 0
                    )

                if (!isVideo && !isAudio) continue

                val track = DashTrack(
                    url = baseUrl,
                    isVideo = isVideo,
                    width = width,
                    height = height,
                    bandwidth = bandwidth,
                    mimeType = mime,
                    codecs = codecs,
                )
                if (isVideo) videos += track else audios += track
            }
        }

        return DashManifest(videoTracks = videos, audioTracks = audios)
    }

    private fun firstChildText(parent: Element, tagName: String): String? {
        val nodes = parent.getElementsByTagName(tagName)
        if (nodes.length == 0) return null
        return nodes.item(0)?.textContent
    }
}
