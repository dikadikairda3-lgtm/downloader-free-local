package com.downloaderfree.local.data

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import java.io.File
import java.net.URI

object AppPrefs {
    private const val PREF_NAME = "downloader_free_local_prefs"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_YTDLP_VERSION = "ytdlp_version"
    private const val COOKIES_FILE_NAME = "cookies.txt"

    const val THEME_SYSTEM = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    const val THEME_DARK = AppCompatDelegate.MODE_NIGHT_YES
    const val THEME_LIGHT = AppCompatDelegate.MODE_NIGHT_NO

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getThemeMode(context: Context): Int =
        prefs(context).getInt(KEY_THEME_MODE, THEME_SYSTEM)

    fun setThemeMode(context: Context, mode: Int) {
        prefs(context).edit().putInt(KEY_THEME_MODE, mode).apply()
        AppCompatDelegate.setDefaultNightMode(mode)
    }

    fun applyTheme(context: Context) {
        AppCompatDelegate.setDefaultNightMode(getThemeMode(context))
    }

    fun getLastYtDlpVersion(context: Context): String =
        prefs(context).getString(KEY_YTDLP_VERSION, "").orEmpty()

    fun setLastYtDlpVersion(context: Context, version: String) {
        prefs(context).edit().putString(KEY_YTDLP_VERSION, version).apply()
    }

    fun getCookiesFile(context: Context): File =
        File(context.filesDir, COOKIES_FILE_NAME)

    fun hasCookies(context: Context): Boolean {
        val f = getCookiesFile(context)
        return f.exists() && f.length() > 0L && countCookieRows(f.readText()) > 0
    }

    fun getSavedCookieCount(context: Context): Int {
        val f = getCookiesFile(context)
        return if (f.exists()) countCookieRows(f.readText()) else 0
    }

    fun countCookieRows(raw: String): Int {
        var count = 0
        raw.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val isHttpOnly = trimmed.startsWith("#HttpOnly_")
            if (trimmed.startsWith("#") && !isHttpOnly) return@forEach
            if (trimmed.split('\t').size >= 7) {
                count++
            }
        }
        return count
    }

    fun saveNetscapeCookies(context: Context, raw: String): Result<Int> {
        val normalized = raw.replace("\r\n", "\n").replace("\r", "\n").trim()
        if (normalized.isEmpty()) {
            return Result.failure(IllegalArgumentException("Isi cookies kosong."))
        }
        val validRows = countCookieRows(normalized)
        if (validRows == 0) {
            return Result.failure(
                IllegalArgumentException(
                    "Format cookies tidak valid. Pastikan memakai format Netscape (kolom dipisah TAB)."
                )
            )
        }
        val header = if (normalized.startsWith("# Netscape HTTP Cookie File")) {
            normalized
        } else {
            "# Netscape HTTP Cookie File\n$normalized"
        }
        getCookiesFile(context).writeText(header + "\n")
        return Result.success(validRows)
    }

    fun clearCookies(context: Context) {
        val f = getCookiesFile(context)
        if (f.exists()) f.delete()
    }

    fun buildCookieHeaderForUrl(file: File, targetUrl: String): String? {
        if (!file.exists()) return null
        val host = runCatching { URI(targetUrl).host?.lowercase() }.getOrNull() ?: return null
        val pairs = mutableListOf<String>()
        file.readLines().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            val clean = if (line.startsWith("#HttpOnly_")) {
                line.removePrefix("#HttpOnly_")
            } else if (line.startsWith("#")) {
                return@forEach
            } else {
                line
            }
            val parts = clean.split('\t')
            if (parts.size < 7) return@forEach
            val domain = parts[0].trim().lowercase().removePrefix(".")
            if (domain.isNotEmpty() && (host == domain || host.endsWith(".$domain"))) {
                val name = parts[5].trim()
                val value = parts[6].trim()
                if (name.isNotEmpty()) {
                    pairs.add("$name=$value")
                }
            }
        }
        return if (pairs.isNotEmpty()) pairs.joinToString("; ") else null
    }
}
