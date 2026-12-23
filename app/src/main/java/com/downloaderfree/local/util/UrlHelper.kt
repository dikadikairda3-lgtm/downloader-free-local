package com.downloaderfree.local.util

import com.downloaderfree.local.data.Platform
import java.net.URI

object UrlHelper {
    private val URL_REGEX = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

    fun extractAllUrls(rawText: String): List<String> {
        return URL_REGEX.findAll(rawText)
            .map { it.value.trimEnd('.', ',', ';', ')', ']') }
            .distinct()
            .toList()
    }

    fun detectPlatform(url: String): Platform? {
        val host = runCatching { URI(url).host?.lowercase() }.getOrNull() ?: return null
        return when {
            host == "instagram.com" || host.endsWith(".instagram.com") ||
                host == "instagr.am" || host.endsWith(".instagr.am") -> Platform.INSTAGRAM

            host == "facebook.com" || host.endsWith(".facebook.com") ||
                host == "fb.watch" || host.endsWith(".fb.watch") ||
                host == "fb.com" || host.endsWith(".fb.com") -> Platform.FACEBOOK

            host == "tiktok.com" || host.endsWith(".tiktok.com") -> Platform.TIKTOK

            else -> null
        }
    }

    fun parseSupportedUrls(rawText: String): Pair<List<Pair<String, Platform>>, List<String>> {
        val valid = mutableListOf<Pair<String, Platform>>()
        val unsupported = mutableListOf<String>()
        extractAllUrls(rawText).forEach { url ->
            val platform = detectPlatform(url)
            if (platform != null) {
                valid.add(url to platform)
            } else {
                unsupported.add(url)
            }
        }
        return valid to unsupported
    }

    fun isRetryableError(message: String): Boolean {
        val m = message.lowercase()
        // Error autentikasi/link mati tidak perlu di-retry
        val fatalHints = listOf(
            "login required", "cookies", "private", "not found", "http error 404",
            "unsupported url", "unavailable", "removed", "deleted", "no video formats",
            "there is no video"
        )
        if (fatalHints.any { m.contains(it) }) return false

        val transientHints = listOf(
            "timed out", "timeout", "connection reset", "temporary", "temporarily",
            "http error 429", "http error 500", "http error 502", "http error 503",
            "http error 504", "network", "unreachable", "eof", "broken pipe",
            "read timed out", "ssl", "try again"
        )
        return transientHints.any { m.contains(it) }
    }

    fun isLikelyPhotoOnlyError(message: String): Boolean {
        val m = message.lowercase()
        return m.contains("no video formats") ||
            m.contains("there is no video") ||
            m.contains("no video in this post") ||
            m.contains("empty media response")
    }

    fun formatFriendlyError(raw: String, platform: Platform): String {
        val m = raw.lowercase()
        return when {
            m.contains("login") || m.contains("cookies") || m.contains("sign in") ||
                m.contains("rate-limit reached") ->
                "${platform.displayName} meminta login/cookies atau kena batas akses. Tempel cookies Netscape di Pengaturan."

            m.contains("private") ->
                "Postingan ${platform.displayName} bersifat privat."

            m.contains("http error 429") ->
                "Terlalu banyak permintaan (429). Tunggu sebentar lalu coba lagi."

            m.contains("http error 404") || m.contains("removed") || m.contains("unavailable") ->
                "Media tidak tersedia atau sudah dihapus."

            m.contains("no video formats") || m.contains("there is no video") ->
                "Postingan berupa foto/carousel yang belum bisa diambil tanpa cookies valid."

            else -> raw.lineSequence().lastOrNull { it.isNotBlank() }?.take(220)
                ?: "Gagal mengunduh media."
        }
    }
}
