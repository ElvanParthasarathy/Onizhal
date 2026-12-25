package dev.andreyneto.camerinha

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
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

    /**
     * Downloads the release APK into cache/updates/update.apk (following GitHub redirects)
     * and launches Android's package installer via FileProvider.
     * Returns false if the user needs to enable "Install unknown apps" first.
     */
    fun downloadAndInstall(context: Context, apkUrl: String, onProgress: (Int) -> Unit): Boolean {
        check(!isPlayStoreChannel(context)) { "Managed by Google Play" }
        check(apkUrl.startsWith("https://")) { "No APK download URL found" }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !context.packageManager.canRequestPackageInstalls()
        ) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return false
        }

        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "update.apk")
        val tmp = File(dir, "update.apk.part")

        var currentUrl = apkUrl
        var conn: HttpURLConnection? = null
        try {
            for (hop in 0 until 6) {
                conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 8_000
                    readTimeout = 20_000
                    setRequestProperty("User-Agent", "Onizhal/${BuildConfig.VERSION_NAME}")
                }
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location")
                    conn.disconnect()
                    check(!loc.isNullOrBlank()) { "Redirect without location" }
                    currentUrl = loc
                    continue
                }
                if (code !in 200..299) error("HTTP $code")
                break
            }
            val active = conn ?: error("Connection failed")
            val total = active.contentLengthLong
            var readTotal = 0L
            var lastPct = -1
            active.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(16_384)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        readTotal += n
                        if (total > 0) {
                            val pct = ((readTotal * 100L) / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            if (target.exists()) target.delete()
            check(tmp.renameTo(target)) { "Could not save APK" }

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
            val install = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(install)
            return true
        } finally {
            conn?.disconnect()
        }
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
