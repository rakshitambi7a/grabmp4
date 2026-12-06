package com.reelgrab.app.resolve

import com.reelgrab.app.resolve.model.MediaProduct
import com.reelgrab.app.resolve.model.RestMediaInfoResponse
import com.reelgrab.app.resolve.model.XdtShortcodeMedia
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * Shared HTML & embedded JSON parser used by EmbedPageExtractor and WebMetadataExtractor
 * to recover media candidates without brittle single-path assumptions.
 */
internal object JsonBlobExtractor {
    private val DATA_SJS_REGEX = Regex(
        """<script\b[^>]*\bdata-sjs[^>]*>\s*(\{.*?\})\s*</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val APP_JSON_REGEX = Regex(
        """<script\b[^>]*\btype=["']application/json["'][^>]*>\s*(\{.*?\})\s*</script>""",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val ADDITIONAL_DATA_REGEX = Regex(
        """window\.__additionalDataLoaded\s*\([^,]+,\s*(\{.+?\})\s*\)\s*;""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val VIDEO_URL_REGEX = Regex(
        """"video_url"\s*:\s*"(https?:\\?/\\?/[^"]+)"""",
    )
    private val OG_VIDEO_REGEX = Regex(
        """<meta\b[^>]*(?:property|name)=["']og:video(?::secure_url)?["'][^>]*content=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val OG_VIDEO_REVERSE_REGEX = Regex(
        """<meta\b[^>]*content=["']([^"']+)["'][^>]*(?:property|name)=["']og:video(?::secure_url)?["']""",
        RegexOption.IGNORE_CASE,
    )
    private val OG_WIDTH_REGEX = Regex(
        """<meta\b[^>]*(?:property|name)=["'](?:og:)?video:width["'][^>]*content=["'](\d+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val OG_HEIGHT_REGEX = Regex(
        """<meta\b[^>]*(?:property|name)=["'](?:og:)?video:height["'][^>]*content=["'](\d+)["']""",
        RegexOption.IGNORE_CASE,
    )

    fun extractCandidatesFromHtml(
        html: String,
        json: Json,
        sourceLabel: String,
        headers: Map<String, String>,
    ): MediaCandidates? {
        // 1. Structured <script data-sjs>, <script type="application/json">, and __additionalDataLoaded
        val scriptBlobs = sequence {
            DATA_SJS_REGEX.findAll(html).forEach { yield(it.groupValues[1]) }
            APP_JSON_REGEX.findAll(html).forEach { yield(it.groupValues[1]) }
            ADDITIONAL_DATA_REGEX.findAll(html).forEach { yield(it.groupValues[1]) }
        }

        for (blob in scriptBlobs) {
            val root = runCatching { json.parseToJsonElement(blob) }.getOrNull() ?: continue
            val fromTree = findCandidatesInJsonTree(root, json, sourceLabel, headers)
            if (fromTree != null && hasUsableMedia(fromTree)) {
                return fromTree
            }
        }

        // 2. Fallback: raw video_url JSON field or og:video meta tag
        val fallbackProgressive = mutableListOf<ProgressiveCandidate>()

        for (match in VIDEO_URL_REGEX.findAll(html)) {
            val decoded = unescapeJsonString(match.groupValues[1], json)
            if (decoded != null && decoded.startsWith("http")) {
                fallbackProgressive += ProgressiveCandidate(url = decoded)
            }
        }

        val ogWidth = OG_WIDTH_REGEX.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val ogHeight = OG_HEIGHT_REGEX.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

        for (regex in listOf(OG_VIDEO_REGEX, OG_VIDEO_REVERSE_REGEX)) {
            for (match in regex.findAll(html)) {
                val decoded = decodeHtmlEntities(match.groupValues[1])
                if (decoded.startsWith("http")) {
                    fallbackProgressive += ProgressiveCandidate(
                        url = decoded,
                        width = ogWidth,
                        height = ogHeight,
                    )
                }
            }
        }

        if (fallbackProgressive.isNotEmpty()) {
            return MediaCandidates(
                progressive = fallbackProgressive.distinctBy { it.url },
                sourceLabel = sourceLabel,
                headers = headers,
            )
        }

        return null
    }

    internal fun findCandidatesInJsonTree(
        element: JsonElement,
        json: Json,
        sourceLabel: String,
        headers: Map<String, String>,
    ): MediaCandidates? {
        when (element) {
            is JsonObject -> {
                element["if_not_gated_logged_out"]?.let { node ->
                    if (node is JsonObject) {
                        val product = runCatching { json.decodeFromJsonElement<MediaProduct>(node) }.getOrNull()
                        val candidates = product?.let { MediaSelector.fromMediaProduct(it, sourceLabel, headers) }
                        if (candidates != null && hasUsableMedia(candidates)) return candidates
                    }
                }

                for (key in listOf("xdt_shortcode_media", "shortcode_media")) {
                    val node = element[key]
                    if (node is JsonObject) {
                        val xdt = runCatching { json.decodeFromJsonElement<XdtShortcodeMedia>(node) }.getOrNull()
                        val candidates = xdt?.let { MediaSelector.fromXdtShortcodeMedia(it, sourceLabel, headers) }
                        if (candidates != null && hasUsableMedia(candidates)) return candidates
                    }
                }

                element["xdt_api__v1__media__shortcode__web_info"]?.let { node ->
                    if (node is JsonObject) {
                        val info = runCatching { json.decodeFromJsonElement<RestMediaInfoResponse>(node) }.getOrNull()
                        val item = info?.items?.firstOrNull()
                        val candidates = item?.let { MediaSelector.fromMediaProduct(it, sourceLabel, headers) }
                        if (candidates != null && hasUsableMedia(candidates)) return candidates
                    }
                }

                if ("video_versions" in element || "video_dash_manifest" in element || "video_url" in element) {
                    val asProduct = runCatching { json.decodeFromJsonElement<MediaProduct>(element) }.getOrNull()
                    val fromProduct = asProduct?.let { MediaSelector.fromMediaProduct(it, sourceLabel, headers) }
                    if (fromProduct != null && hasUsableMedia(fromProduct)) return fromProduct

                    val asXdt = runCatching { json.decodeFromJsonElement<XdtShortcodeMedia>(element) }.getOrNull()
                    val fromXdt = asXdt?.let { MediaSelector.fromXdtShortcodeMedia(it, sourceLabel, headers) }
                    if (fromXdt != null && hasUsableMedia(fromXdt)) return fromXdt
                }

                for ((_, value) in element) {
                    val nested = findCandidatesInJsonTree(value, json, sourceLabel, headers)
                    if (nested != null && hasUsableMedia(nested)) return nested
                }
            }

            is JsonArray -> {
                for (item in element) {
                    val nested = findCandidatesInJsonTree(item, json, sourceLabel, headers)
                    if (nested != null && hasUsableMedia(nested)) return nested
                }
            }

            else -> Unit
        }
        return null
    }

    private fun hasUsableMedia(candidates: MediaCandidates): Boolean {
        return candidates.progressive.isNotEmpty() || !candidates.dashManifestXml.isNullOrBlank()
    }

    private fun unescapeJsonString(rawInner: String, json: Json): String? {
        return runCatching { json.decodeFromString<String>("\"$rawInner\"") }.getOrNull()
            ?: rawInner.replace("\\/", "/").replace("\\u0026", "&")
    }

    private fun decodeHtmlEntities(value: String): String {
        return value
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#x27;", "'")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
    }
}
