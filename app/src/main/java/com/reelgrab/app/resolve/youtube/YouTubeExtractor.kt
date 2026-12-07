package com.reelgrab.app.resolve.youtube

import com.reelgrab.app.parse.MediaPlatform
import com.reelgrab.app.resolve.DashTrack
import com.reelgrab.app.resolve.ExtractRequest
import com.reelgrab.app.resolve.ExtractResult
import com.reelgrab.app.resolve.ExtractorConfig
import com.reelgrab.app.resolve.HttpStatusException
import com.reelgrab.app.resolve.MediaCandidates
import com.reelgrab.app.resolve.MediaExtractor
import com.reelgrab.app.resolve.MediaSelector
import com.reelgrab.app.resolve.ProgressiveCandidate
import com.reelgrab.app.resolve.ResolveFailure
import com.reelgrab.app.resolve.fetchTextWithRetry
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.ConnectException
import java.net.UnknownHostException

/**
 * YouTube video & Shorts extractor using YouTube's InnerTube `/youtubei/v1/player` API.
 * Queries IOS_PRODUCER (returns direct unencrypted H.264/mp4a streams up to 1080p)
 * with fallback to ANDROID (pre-merged progressive MP4 fallback).
 */
class YouTubeInnerTubeExtractor(
    private val client: OkHttpClient,
    private val json: Json,
    private val config: ExtractorConfig = ExtractorConfig(),
) : MediaExtractor {
    override val name: String = "YouTubeInnerTube"
    override val supportedPlatforms: Set<MediaPlatform> = setOf(MediaPlatform.YOUTUBE)

    @Serializable
    private data class PlayerResponse(
        val playabilityStatus: PlayabilityStatus? = null,
        val streamingData: StreamingData? = null,
    )

    @Serializable
    private data class PlayabilityStatus(
        val status: String? = null,
        val reason: String? = null,
    )

    @Serializable
    private data class StreamingData(
        val formats: List<YtFormat> = emptyList(),
        val adaptiveFormats: List<YtFormat> = emptyList(),
    )

    @Serializable
    private data class YtFormat(
        val itag: Int? = null,
        val url: String? = null,
        val mimeType: String? = null,
        val bitrate: Long? = null,
        val width: Int? = null,
        val height: Int? = null,
        val audioQuality: String? = null,
    )

    private data class ClientProfile(
        val label: String,
        val clientName: String,
        val clientVersion: String,
        val deviceMake: String,
        val deviceModel: String,
        val osName: String,
        val osVersion: String,
        val androidSdkVersion: Int? = null,
        val userAgent: String,
    )

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        val videoId = request.mediaId
        val playerUrl = "${config.youtubeBaseUrl}/youtubei/v1/player?prettyPrint=false"
        var lastFailure: ResolveFailure = ResolveFailure.ExtractorError("YouTube returned no playable streams.")

        for (profile in PROFILES) {
            val payload = buildPayload(profile, videoId)
            val req = Request.Builder()
                .url(playerUrl)
                .post(payload.toRequestBody("application/json".toMediaType()))
                .header("User-Agent", profile.userAgent)
                .header("Content-Type", "application/json")
                .header("Origin", config.youtubeBaseUrl)
                .build()

            val resp = try {
                client.fetchTextWithRetry(req, maxRetries = 1, baseDelayMs = config.baseRetryDelayMs)
            } catch (_: UnknownHostException) {
                return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
            } catch (_: ConnectException) {
                return ExtractResult.Failure(ResolveFailure.NetworkOffline("No internet connection."), name)
            } catch (e: HttpStatusException) {
                lastFailure = if (e.code == 429) {
                    ResolveFailure.RateLimited("YouTube rate limit reached (HTTP 429).")
                } else {
                    ResolveFailure.ExtractorError("YouTube ${profile.label} HTTP ${e.code}.")
                }
                continue
            } catch (e: Exception) {
                lastFailure = ResolveFailure.ExtractorError("YouTube ${profile.label} failed: ${e.message}")
                continue
            }

            if (resp.code !in 200..299) {
                lastFailure = ResolveFailure.ExtractorError("YouTube ${profile.label} HTTP ${resp.code}.")
                continue
            }

            val parsed = runCatching { json.decodeFromString<PlayerResponse>(resp.body) }.getOrNull()
                ?: continue

            val status = parsed.playabilityStatus?.status.orEmpty()
            if (status != "OK") {
                val reason = parsed.playabilityStatus?.reason.orEmpty()
                lastFailure = when (status) {
                    "LOGIN_REQUIRED" -> ResolveFailure.DeletedOrPrivate(
                        reason.ifBlank { "YouTube requires sign-in for this video." }
                    )
                    "UNPLAYABLE", "ERROR" -> ResolveFailure.DeletedOrPrivate(
                        reason.ifBlank { "YouTube video is unavailable or deleted." }
                    )
                    else -> ResolveFailure.ExtractorError("YouTube status $status: $reason")
                }
                continue
            }

            val sd = parsed.streamingData ?: continue
            val candidates = toMediaCandidates(sd, profile)
            val selected = MediaSelector.selectBest(candidates)
            if (selected != null) {
                return ExtractResult.Success(selected)
            }
        }

        return ExtractResult.Failure(lastFailure, name)
    }

    private fun toMediaCandidates(sd: StreamingData, profile: ClientProfile): MediaCandidates {
        val headers = mapOf("User-Agent" to profile.userAgent)

        val progressive = sd.formats.mapNotNull { f ->
            val u = f.url?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val mime = f.mimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (!mime.contains("mp4")) return@mapNotNull null
            ProgressiveCandidate(
                url = u,
                width = f.width ?: 0,
                height = f.height ?: 0,
                bitrateBps = f.bitrate ?: 0L,
                hasAudio = true,
            )
        }

        val dashVideos = mutableListOf<DashTrack>()
        val dashAudios = mutableListOf<DashTrack>()

        for (f in sd.adaptiveFormats) {
            val u = f.url?.takeIf { it.startsWith("http") } ?: continue
            val rawMime = f.mimeType.orEmpty()
            val baseMime = rawMime.substringBefore(';').trim().lowercase()
            val codecs = CODECS_REGEX.find(rawMime)?.groupValues?.getOrNull(1)?.lowercase().orEmpty()

            if (baseMime.startsWith("video/")) {
                dashVideos += DashTrack(
                    url = u,
                    isVideo = true,
                    width = f.width ?: 0,
                    height = f.height ?: 0,
                    bandwidth = f.bitrate ?: 0L,
                    mimeType = baseMime,
                    codecs = codecs,
                )
            } else if (baseMime.startsWith("audio/")) {
                dashAudios += DashTrack(
                    url = u,
                    isVideo = false,
                    width = 0,
                    height = 0,
                    bandwidth = f.bitrate ?: 0L,
                    mimeType = baseMime,
                    codecs = codecs,
                )
            }
        }

        return MediaCandidates(
            progressive = progressive,
            dashVideoTracks = dashVideos,
            dashAudioTracks = dashAudios,
            sourceLabel = "$name(${profile.label})",
            headers = headers,
        )
    }

    private fun buildPayload(profile: ClientProfile, videoId: String): String {
        val sdkLine = profile.androidSdkVersion?.let { ""","androidSdkVersion":$it""" }.orEmpty()
        return """{"context":{"client":{"clientName":"${profile.clientName}","clientVersion":"${profile.clientVersion}","deviceMake":"${profile.deviceMake}","deviceModel":"${profile.deviceModel}","osName":"${profile.osName}","osVersion":"${profile.osVersion}","hl":"en"$sdkLine}},"videoId":"$videoId","contentCheckOk":true,"racyOk":true}"""
    }

    companion object {
        private val CODECS_REGEX = Regex("""codecs="([^"]+)"""")

        private val PROFILES = listOf(
            ClientProfile(
                label = "iOSProducer",
                clientName = "IOS_PRODUCER",
                clientVersion = "0.147.945",
                deviceMake = "Apple",
                deviceModel = "iPhone16,2",
                osName = "iPhone",
                osVersion = "18.3.2.22D82",
                userAgent = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            ),
            ClientProfile(
                label = "Android",
                clientName = "ANDROID",
                clientVersion = "21.26.364",
                deviceMake = "Google",
                deviceModel = "Pixel 7",
                osName = "Android",
                osVersion = "11",
                androidSdkVersion = 30,
                userAgent = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
            ),
        )
    }
}
