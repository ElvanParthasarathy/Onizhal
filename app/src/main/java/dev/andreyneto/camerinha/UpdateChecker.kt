package dev.andreyneto.camerinha

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String = "",
    val sha256: String = "",
    val notes: String = "",
)

/**
 * Dual-channel update checker modeled after Udukkai's AppUpdate.kt:
 * - Play Store flavor / Play installer (`com.android.vending`): never hits GitHub or downloads APKs.
 * - Direct (GitHub) flavor: checks GitHub Releases API (or custom HTTPS update JSON URL) with
 *   24h check throttle and 1h retry on error.
 */
object UpdateChecker {
    private const val PREFS = "onizhal_update"
    private const val KEY_NEXT_CHECK = "next_check"
    private const val KEY_LATEST_JSON = "latest_json"
    private const val CHECK_EVERY_MS = 24 * 60 * 60 * 1000L
    private const val RETRY_AFTER_MS = 60 * 60 * 1000L

    fun isPlayStoreChannel(context: Context): Boolean {
        if (BuildConfig.IS_PLAY_STORE_BUILD) return true
        return runCatching {
            val installer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getInstallerPackageName(context.packageName)
            }
            installer == "com.android.vending"
        }.getOrDefault(false)
    }

    fun sourceLabel(context: Context): String =
        if (isPlayStoreChannel(context)) "Google Play"
        else if (BuildConfig.UPDATE_REPO.isNotBlank()) "GitHub Releases"
        else "Direct APK"

    fun endpointUrl(): String = when {
        BuildConfig.UPDATE_URL.startsWith("https://") -> BuildConfig.UPDATE_URL
        BuildConfig.UPDATE_REPO.isNotBlank() ->
            "https://api.github.com/repos/${BuildConfig.UPDATE_REPO.trim('/')}/releases/latest"
        else -> ""
    }

    fun check(context: Context, force: Boolean = true): UpdateInfo {
        check(!isPlayStoreChannel(context)) { "Managed by Google Play" }
        val url = endpointUrl()
        check(url.startsWith("https://")) { "Update source URL is not configured" }

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!force && System.currentTimeMillis() < prefs.getLong(KEY_NEXT_CHECK, 0L)) {
            prefs.getString(KEY_LATEST_JSON, null)?.let { cached ->
                return parseJson(cached)
            }
        }

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5_000
            readTimeout = 7_000
            setRequestProperty("Accept", "application/vnd.github+json, application/json")
            setRequestProperty("User-Agent", "Onizhal/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                prefs.edit().putLong(KEY_NEXT_CHECK, System.currentTimeMillis() + RETRY_AFTER_MS).apply()
                error("HTTP $code")
            }
            val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val info = parseJson(body)
            prefs.edit()
                .putLong(KEY_NEXT_CHECK, System.currentTimeMillis() + CHECK_EVERY_MS)
                .putString(KEY_LATEST_JSON, body)
                .apply()
            return info
        } catch (e: Exception) {
            prefs.edit().putLong(KEY_NEXT_CHECK, System.currentTimeMillis() + RETRY_AFTER_MS).apply()
            throw e
        } finally {
            conn.disconnect()
        }
    }

    fun isNewer(remoteVersion: String, localVersion: String = BuildConfig.VERSION_NAME): Boolean {
        val r = remoteVersion.trim().removePrefix("v").split('.').map { it.toIntOrNull() ?: 0 }
        val l = localVersion.trim().removePrefix("v").split('.').map { it.toIntOrNull() ?: 0 }
        val max = maxOf(r.size, l.size)
        for (i in 0 until max) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }

    private fun parseJson(body: String): UpdateInfo {
        val json = JSONObject(body)
        // Custom manifest format
        if (json.has("versionName")) {
            return UpdateInfo(
                versionCode = json.optInt("versionCode", 0),
                versionName = json.getString("versionName"),
                apkUrl = json.optString("apkUrl"),
                sha256 = json.optString("sha256"),
                notes = json.optString("notes"),
            )
        }
        // GitHub Releases API format
        val tag = json.optString("tag_name").removePrefix("v")
        val notes = json.optString("body")
        var apkUrl = ""
        val assets: JSONArray? = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = asset.optString("browser_download_url")
                    break
                }
            }
        }
        return UpdateInfo(versionCode = 0, versionName = tag, apkUrl = apkUrl, notes = notes)
    }
}
