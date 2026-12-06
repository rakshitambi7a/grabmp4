package com.reelgrab.app.resolve

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Optional cookie loader + in-memory CookieJar for Instagram requests.
 * Supports Netscape `cookies.txt` or a raw `Cookie:` header string placed at `<filesDir>/cookies.txt`.
 * Default mode is anonymous (no persistent cookies required).
 */
class CookieStore(
    private val cookieFile: File? = null,
    private val nowSecondsProvider: () -> Long = { System.currentTimeMillis() / 1000L },
) : CookieJar {
    private val jar = ConcurrentHashMap<String, MutableList<Cookie>>()

    @Volatile
    private var loadedMtime: Long = -1L

    @Volatile
    private var sessionInvalidated: Boolean = false

    fun hasSessionId(): Boolean {
        ensureLoaded()
        return !sessionInvalidated && getCookieValue("sessionid") != null
    }

    fun getCookieValue(name: String): String? {
        ensureLoaded()
        val nowSec = nowSecondsProvider()
        for (list in jar.values) {
            synchronized(list) {
                val match = list.firstOrNull {
                    it.name.equals(name, ignoreCase = true) && it.expiresAt / 1000L > nowSec
                }
                if (match != null) return match.value
            }
        }
        return null
    }

    fun invalidateSession() {
        sessionInvalidated = true
        for (list in jar.values) {
            synchronized(list) {
                list.removeAll { it.name.equals("sessionid", ignoreCase = true) }
            }
        }
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        ensureLoaded()
        for (cookie in cookies) {
            upsertCookie(cookie.domain.lowercase(), cookie)
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        ensureLoaded()
        val nowMs = nowSecondsProvider() * 1000L
        val host = url.host.lowercase()
        val matching = mutableListOf<Cookie>()
        for ((domain, list) in jar) {
            if (host == domain || host.endsWith(".$domain")) {
                synchronized(list) {
                    list.removeAll { it.expiresAt <= nowMs }
                    for (cookie in list) {
                        if (cookie.matches(url)) {
                            matching += cookie
                        }
                    }
                }
            }
        }
        return matching
    }

    private fun ensureLoaded() {
        val file = cookieFile ?: return
        if (!file.exists() || !file.isFile) return
        val mtime = file.lastModified()
        if (mtime == loadedMtime) return

        synchronized(this) {
            if (mtime == loadedMtime) return
            val content = runCatching { file.readText() }.getOrNull().orEmpty()
            val parsed = parseCookieContent(content, nowSecondsProvider())
            for (cookie in parsed) {
                upsertCookie(cookie.domain.lowercase(), cookie)
            }
            sessionInvalidated = false
            loadedMtime = mtime
        }
    }

    private fun upsertCookie(domainKey: String, cookie: Cookie) {
        val list = jar.getOrPut(domainKey) { mutableListOf() }
        synchronized(list) {
            list.removeAll { it.name == cookie.name && it.path == cookie.path }
            if (cookie.value.isNotEmpty()) {
                list.add(cookie)
            }
        }
    }

    companion object {
        fun parseCookieContent(content: String, nowSec: Long = System.currentTimeMillis() / 1000L): List<Cookie> {
            val trimmed = content.trim()
            if (trimmed.isEmpty()) return emptyList()

            val cookies = mutableListOf<Cookie>()
            val lines = trimmed.lines()

            // Detect raw header line (`sessionid=abc; csrftoken=xyz`) if no Netscape tab lines exist
            val hasTabLines = lines.any { !it.startsWith("#") && it.contains('\t') }
            if (!hasTabLines) {
                val rawHeader = trimmed.removePrefix("Cookie:").removePrefix("cookie:").trim()
                for (pair in rawHeader.split(';')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    val name = pair.substring(0, eq).trim()
                    val value = pair.substring(eq + 1).trim()
                    if (name.isEmpty() || value.isEmpty()) continue
                    cookies += Cookie.Builder()
                        .domain("instagram.com")
                        .path("/")
                        .name(name)
                        .value(value)
                        .expiresAt((nowSec + 86_400L * 30L) * 1000L)
                        .secure()
                        .build()
                }
                return cookies
            }

            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty() || (line.startsWith("#") && !line.startsWith("#HttpOnly_"))) continue
                val clean = line.removePrefix("#HttpOnly_")
                val parts = clean.split('\t')
                if (parts.size < 7) continue

                val domain = parts[0].trim().trimStart('.').lowercase()
                val path = parts[2].trim().ifEmpty { "/" }
                val secure = parts[3].trim().equals("TRUE", ignoreCase = true)
                val expiresSec = parts[4].trim().toLongOrNull() ?: 0L
                val name = parts[5].trim()
                val value = parts[6].trim()

                if (domain.isEmpty() || name.isEmpty()) continue
                if (expiresSec in 1 until nowSec) continue

                val effectiveExpiresMs = if (expiresSec <= 0L) {
                    (nowSec + 86_400L * 30L) * 1000L
                } else {
                    expiresSec * 1000L
                }

                val builder = Cookie.Builder()
                    .domain(domain)
                    .path(path)
                    .name(name)
                    .value(value)
                    .expiresAt(effectiveExpiresMs)
                if (secure) builder.secure()
                cookies += builder.build()
            }
            return cookies
        }
    }
}
