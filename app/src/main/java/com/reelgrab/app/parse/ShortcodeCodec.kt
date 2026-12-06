package com.reelgrab.app.parse

import java.math.BigInteger

/**
 * Converts between Instagram base64url shortcodes and numeric media PKs,
 * matching yt-dlp's InstagramBaseIE (`_pk_to_id` / `_id_to_pk`).
 */
object ShortcodeCodec {
    private const val ENCODING_CHARS =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val BASE = BigInteger.valueOf(64L)

    fun shortcodeToMediaId(shortcode: String): String {
        // Private posts append a 28-character access key suffix after the base shortcode
        val core = if (shortcode.length > 28) {
            shortcode.substring(0, shortcode.length - 28)
        } else {
            shortcode
        }
        var acc = BigInteger.ZERO
        for (ch in core) {
            val digit = ENCODING_CHARS.indexOf(ch)
            require(digit >= 0) { "Invalid shortcode character: '$ch'" }
            acc = acc.multiply(BASE).add(BigInteger.valueOf(digit.toLong()))
        }
        return acc.toString()
    }

    fun mediaIdToShortcode(mediaId: String): String {
        val clean = mediaId.substringBefore('_')
        var value = BigInteger(clean)
        if (value == BigInteger.ZERO) return ENCODING_CHARS[0].toString()
        val sb = StringBuilder()
        while (value > BigInteger.ZERO) {
            val (quotient, remainder) = value.divideAndRemainder(BASE)
            sb.append(ENCODING_CHARS[remainder.toInt()])
            value = quotient
        }
        return sb.reverse().toString()
    }
}
