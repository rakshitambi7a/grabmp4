package com.reelgrab.app.resolve.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class VideoVersion(
    val url: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val type: Int? = null,
    val id: String? = null,
    val bandwidth: Long? = null,
)

@Serializable
data class Dimensions(
    val width: Int? = null,
    val height: Int? = null,
)

@Serializable
data class DashInfo(
    @SerialName("video_dash_manifest")
    val videoDashManifest: String? = null,
    @SerialName("is_dash_eligible")
    val isDashEligible: Boolean? = null,
)

@Serializable
data class MediaProduct(
    val pk: JsonElement? = null,
    val code: String? = null,
    @SerialName("media_type")
    val mediaType: Int? = null,
    @SerialName("video_versions")
    val videoVersions: List<VideoVersion> = emptyList(),
    @SerialName("video_dash_manifest")
    val videoDashManifest: String? = null,
    @SerialName("video_url")
    val videoUrl: String? = null,
    @SerialName("has_audio")
    val hasAudio: Boolean? = null,
    @SerialName("original_width")
    val originalWidth: Int? = null,
    @SerialName("original_height")
    val originalHeight: Int? = null,
    @SerialName("carousel_media")
    val carouselMedia: List<MediaProduct> = emptyList(),
    @SerialName("video_duration")
    val videoDuration: Double? = null,
)

@Serializable
data class XdtShortcodeMedia(
    val shortcode: String? = null,
    @SerialName("is_video")
    val isVideo: Boolean? = null,
    @SerialName("video_url")
    val videoUrl: String? = null,
    @SerialName("video_versions")
    val videoVersions: List<VideoVersion> = emptyList(),
    @SerialName("dash_info")
    val dashInfo: DashInfo? = null,
    val dimensions: Dimensions? = null,
    @SerialName("has_audio")
    val hasAudio: Boolean? = null,
    @SerialName("edge_sidecar_to_children")
    val sidecar: SidecarEdges? = null,
)

@Serializable
data class SidecarEdges(
    val edges: List<SidecarEdge> = emptyList(),
)

@Serializable
data class SidecarEdge(
    val node: XdtShortcodeMedia? = null,
)

@Serializable
data class PolarisMediaWrapper(
    @SerialName("if_not_gated_logged_out")
    val ifNotGatedLoggedOut: MediaProduct? = null,
)

@Serializable
data class PolarisGraphQlData(
    @SerialName("xig_polaris_media")
    val xigPolarisMedia: PolarisMediaWrapper? = null,
    @SerialName("xdt_shortcode_media")
    val xdtShortcodeMedia: XdtShortcodeMedia? = null,
    @SerialName("shortcode_media")
    val shortcodeMedia: XdtShortcodeMedia? = null,
    @SerialName("xdt_api__v1__media__shortcode__web_info")
    val webInfo: RestMediaInfoResponse? = null,
)

@Serializable
data class GraphQlEnvelope(
    val data: PolarisGraphQlData? = null,
    val status: String? = null,
)

@Serializable
data class RestMediaInfoResponse(
    val items: List<MediaProduct> = emptyList(),
    val status: String? = null,
)

@Serializable
data class RulingResponse(
    val status: String? = null,
    val title: String? = null,
    val description: String? = null,
)
