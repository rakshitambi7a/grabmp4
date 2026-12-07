package com.reelgrab.app.resolve

import com.reelgrab.app.parse.MediaPlatform
import com.reelgrab.app.parse.ShortcodeCodec
import com.reelgrab.app.resolve.model.GraphQlEnvelope
import com.reelgrab.app.resolve.model.RestMediaInfoResponse
import com.reelgrab.app.resolve.model.RulingResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException

/**
 * Primary extractor using Instagram's web API & Relay GraphQL endpoints
 * (modeled on yt-dlp's InstagramIE flow).
 */
class GraphQlReelExtractor(
    private val client: OkHttpClient,
    private val json: Json,
    private val cookieStore: CookieStore,
    private val config: ExtractorConfig = ExtractorConfig(),
) : MediaExtractor {
    override val name: String = "GraphQL"
    override val supportedPlatforms: Set<MediaPlatform> = setOf(MediaPlatform.INSTAGRAM)

    private val lsdMutex = Mutex()
    @Volatile
    private var cachedLsdToken: String? = null

    override suspend fun extract(request: ExtractRequest): ExtractResult {
        val shortcode = request.mediaId
        val canonicalUrl = request.canonicalUrl
        val mediaId = runCatching { ShortcodeCodec.shortcodeToMediaId(shortcode) }.getOrNull()
            ?: return ExtractResult.Failure(
                ResolveFailure.ExtractorError("Invalid shortcode format for GraphQL."),
                name,
            )

        val mediaHeaders = mapOf(
            "Referer" to "${config.baseUrl}/",
            "User-Agent" to config.desktopUserAgent,
        )

        // 1. Authenticated REST path when optional cookies.txt provides a sessionid
        if (cookieStore.hasSessionId()) {
            when (val authResult = tryAuthenticatedInfo(mediaId, mediaHeaders)) {
                is ExtractResult.Success,
                is ExtractResult.Redirect -> return authResult
                is ExtractResult.Failure -> {
                    if (authResult.failure is ResolveFailure.NetworkOffline) return authResult
                    // Expired cookies or auth hiccup fall through to anonymous GraphQL flow
                }
            }
        }

        // 2. Anonymous flow: obtain lsd + csrftoken via ruling endpoint
        val lsd = getOrFetchLsdToken()
        val ruling = checkRulingAndSetCsrf(mediaId)
        val rulingMessage = listOfNotNull(ruling?.title, ruling?.description)
            .filter { it.isNotBlank() }
            .joinToString(": ")

        val csrfToken = if (ruling?.status == "ok") cookieStore.getCookieValue("csrftoken") else null

        // 3. Primary Polaris GraphQL query
        val polarisCandidates = queryPolarisGraphQl(
            mediaId = mediaId,
            canonicalUrl = canonicalUrl,
            lsd = lsd,
            csrfToken = csrfToken,
            mediaHeaders = mediaHeaders,
        )
        if (polarisCandidates != null) {
            val selected = MediaSelector.selectBest(polarisCandidates)
            if (selected != null) return ExtractResult.Success(selected)
        }

        // 4. Legacy shortcode GraphQL fallback (/graphql/query)
        val legacyCandidates = queryLegacyGraphQl(
            shortcode = shortcode,
            canonicalUrl = canonicalUrl,
            lsd = lsd,
            csrfToken = csrfToken,
            mediaHeaders = mediaHeaders,
        )
        if (legacyCandidates != null) {
            val selected = MediaSelector.selectBest(legacyCandidates)
            if (selected != null) return ExtractResult.Success(selected)
        }

        if ("Restricted Video" in rulingMessage || shortcode.length > 28) {
            return ExtractResult.Failure(
                ResolveFailure.DeletedOrPrivate(
                    rulingMessage.ifBlank { "This reel is private or age-restricted." }
                ),
                name,
            )
        }
        if (rulingMessage.isNotBlank()) {
            return ExtractResult.Failure(ResolveFailure.DeletedOrPrivate(rulingMessage), name)
        }

        return ExtractResult.Failure(
            ResolveFailure.ExtractorError("GraphQL returned no playable media for $shortcode."),
            name,
        )
    }

    private suspend fun tryAuthenticatedInfo(
        mediaId: String,
        mediaHeaders: Map<String, String>,
    ): ExtractResult {
        val req = Request.Builder()
            .url(config.mediaInfoUrl(mediaId))
            .get()
            .applyBaseApiHeaders()
            .build()

        return try {
            val resp = client.fetchTextWithRetry(req, config.maxRetries, config.baseRetryDelayMs)
            if (resp.code == 401 || resp.code == 403 || isLoginRedirectUrl(resp.finalUrl)) {
                cookieStore.invalidateSession()
                return ExtractResult.Failure(
                    ResolveFailure.DeletedOrPrivate("Session cookie expired; falling back to anonymous."),
                    name,
                )
            }
            if (resp.code == 404) {
                return ExtractResult.Failure(
                    ResolveFailure.DeletedOrPrivate("Reel was deleted or does not exist."),
                    name,
                )
            }
            if (resp.code !in 200..299) {
                return ExtractResult.Failure(
                    ResolveFailure.ExtractorError("Authenticated info failed with HTTP ${resp.code}."),
                    name,
                )
            }

            val parsed = json.decodeFromString<RestMediaInfoResponse>(resp.body)
            val product = parsed.items.firstOrNull()
                ?: return ExtractResult.Failure(ResolveFailure.NoVideoFound("No media items in response."), name)
            val candidates = MediaSelector.fromMediaProduct(product, name, mediaHeaders)
                ?: return ExtractResult.Failure(ResolveFailure.NoVideoFound("Post has no video stream."), name)
            val selected = MediaSelector.selectBest(candidates)
                ?: return ExtractResult.Failure(ResolveFailure.NoVideoFound("No playable video format."), name)
            ExtractResult.Success(selected)
        } catch (e: Exception) {
            ExtractResult.Failure(classifyException(e), name)
        }
    }

    private suspend fun getOrFetchLsdToken(): String? {
        cachedLsdToken?.let { return it }
        return lsdMutex.withLock {
            cachedLsdToken?.let { return@withLock it }
            val req = Request.Builder()
                .url(config.homeUrl)
                .get()
                .header("User-Agent", config.desktopUserAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()

            val html = runCatching {
                client.fetchTextWithRetry(
                    req,
                    maxRetries = config.maxRetries.coerceAtMost(1),
                    baseDelayMs = config.baseRetryDelayMs,
                ).body
            }.getOrNull() ?: return@withLock null

            val token = parseLsdFromHtml(html)
            cachedLsdToken = token
            token
        }
    }

    private suspend fun checkRulingAndSetCsrf(mediaId: String): RulingResponse? {
        val req = Request.Builder()
            .url(config.rulingUrl(mediaId))
            .get()
            .applyBaseApiHeaders()
            .build()

        return runCatching {
            val resp = client.fetchTextWithRetry(
                req,
                maxRetries = config.maxRetries.coerceAtMost(1),
                baseDelayMs = config.baseRetryDelayMs,
            )
            if (resp.code in 200..299) {
                json.decodeFromString<RulingResponse>(resp.body)
            } else {
                null
            }
        }.getOrNull()
    }

    private suspend fun queryPolarisGraphQl(
        mediaId: String,
        canonicalUrl: String,
        lsd: String?,
        csrfToken: String?,
        mediaHeaders: Map<String, String>,
    ): MediaCandidates? {
        val form = FormBody.Builder()
            .apply {
                if (!lsd.isNullOrBlank()) add("lsd", lsd)
                add("fb_api_caller_class", "RelayModern")
                add("fb_api_req_friendly_name", config.polarisFriendlyName)
                add("server_timestamps", "true")
                add("variables", """{"media_id":"$mediaId"}""")
                add("doc_id", config.polarisDocId)
            }
            .build()

        val req = Request.Builder()
            .url(config.polarisGraphQlUrl)
            .post(form)
            .applyBaseApiHeaders()
            .header("X-FB-Friendly-Name", config.polarisFriendlyName)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Referer", canonicalUrl)
            .apply {
                if (!csrfToken.isNullOrBlank()) header("X-CSRFToken", csrfToken)
                if (!lsd.isNullOrBlank()) header("X-FB-LSD", lsd)
            }
            .build()

        val resp = runCatching {
            client.fetchTextWithRetry(req, config.maxRetries, config.baseRetryDelayMs)
        }.getOrElse { err ->
            if (err is HttpStatusException && (err.code == 403 || err.code == 400)) {
                cachedLsdToken = null
            }
            throwIfFatalNetwork(err)
            return null
        }

        if (resp.code !in 200..299) {
            if (resp.code == 403 || resp.code == 400) cachedLsdToken = null
            return null
        }

        val envelope = runCatching { json.decodeFromString<GraphQlEnvelope>(resp.body) }.getOrNull()
        val product = envelope?.data?.xigPolarisMedia?.ifNotGatedLoggedOut
        if (product != null) {
            return MediaSelector.fromMediaProduct(product, "$name(Polaris)", mediaHeaders)
        }
        return null
    }

    private suspend fun queryLegacyGraphQl(
        shortcode: String,
        canonicalUrl: String,
        lsd: String?,
        csrfToken: String?,
        mediaHeaders: Map<String, String>,
    ): MediaCandidates? {
        val form = FormBody.Builder()
            .apply {
                if (!lsd.isNullOrBlank()) add("lsd", lsd)
                add("variables", """{"shortcode":"$shortcode"}""")
                add("doc_id", config.legacyDocId)
            }
            .build()

        val req = Request.Builder()
            .url(config.legacyGraphQlUrl)
            .post(form)
            .applyBaseApiHeaders()
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Referer", canonicalUrl)
            .apply {
                if (!csrfToken.isNullOrBlank()) header("X-CSRFToken", csrfToken)
                if (!lsd.isNullOrBlank()) header("X-FB-LSD", lsd)
            }
            .build()

        val resp = runCatching {
            client.fetchTextWithRetry(req, config.maxRetries, config.baseRetryDelayMs)
        }.getOrElse { err ->
            throwIfFatalNetwork(err)
            return null
        }

        if (resp.code !in 200..299) return null
        val envelope = runCatching { json.decodeFromString<GraphQlEnvelope>(resp.body) }.getOrNull()
        val media = envelope?.data?.xdtShortcodeMedia ?: envelope?.data?.shortcodeMedia
        return media?.let { MediaSelector.fromXdtShortcodeMedia(it, "$name(Legacy)", mediaHeaders) }
    }

    private fun Request.Builder.applyBaseApiHeaders(): Request.Builder = apply {
        header("User-Agent", config.desktopUserAgent)
        header("X-IG-App-ID", config.webAppId)
        header("X-ASBD-ID", config.asbdId)
        header("X-IG-WWW-Claim", "0")
        header("Origin", config.baseUrl)
        header("Accept", "*/*")
    }

    private fun throwIfFatalNetwork(err: Throwable) {
        if (err is UnknownHostException || err is ConnectException) throw err
        if (err is HttpStatusException && err.code == 429) throw err
    }

    private fun classifyException(err: Throwable): ResolveFailure = when (err) {
        is UnknownHostException, is ConnectException ->
            ResolveFailure.NetworkOffline("No internet connection.")
        is HttpStatusException -> when (err.code) {
            429 -> ResolveFailure.RateLimited("Instagram rate limit reached (HTTP 429).")
            404 -> ResolveFailure.DeletedOrPrivate("Reel not found or deleted (HTTP 404).")
            else -> ResolveFailure.ExtractorError("HTTP ${err.code} from GraphQL.")
        }
        is IOException -> ResolveFailure.ExtractorError("Network error: ${err.message}")
        else -> ResolveFailure.ExtractorError("GraphQL failed: ${err.message}")
    }

    companion object {
        private val EQMC_LSD_REGEX = Regex(""""l"\s*:\s*"([^"]+)"""")
        private val ARRAY_LSD_REGEX = Regex("""\["LSD",\[\],\{"token":"([^"]+)"""")

        internal fun parseLsdFromHtml(html: String): String? {
            val eqmcIdx = html.indexOf("id=\"__eqmc\"")
            if (eqmcIdx >= 0) {
                val slice = html.substring(eqmcIdx, (eqmcIdx + 1024).coerceAtMost(html.length))
                EQMC_LSD_REGEX.find(slice)?.groupValues?.getOrNull(1)?.let { return it }
            }
            return ARRAY_LSD_REGEX.find(html)?.groupValues?.getOrNull(1)
        }
    }
}
