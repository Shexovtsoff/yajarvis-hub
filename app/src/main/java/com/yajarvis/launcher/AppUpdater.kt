package com.yajarvis.launcher

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class AppReleaseInfo(
    val tagName: String,
    val version: String,
    val title: String,
    val notes: String,
    val apkUrl: String,
    val apkName: String,
    val apkSizeBytes: Long,
    val htmlUrl: String,
)

sealed class AppUpdateCheckResult {
    data class Available(val release: AppReleaseInfo) : AppUpdateCheckResult()
    data object UpToDate : AppUpdateCheckResult()
    data object Error : AppUpdateCheckResult()
}

object AppUpdater {
    const val LATEST_RELEASE_URL = "https://api.github.com/repos/Shexovtsoff/yajarvis-hub/releases/latest"
    private const val CHECK_TIMEOUT_MS = 5000
    private const val DOWNLOAD_CONNECT_TIMEOUT_MS = 10000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 30000
    private const val MAX_REDIRECTS = 5
    private const val PROGRESS_INTERVAL_MS = 100L
    private const val BUFFER_SIZE = 8192

    fun currentAppVersion(context: Context): String {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.versionName?.trim().takeIf { !it.isNullOrEmpty() }
        }.getOrNull() ?: BuildConfig.VERSION_NAME
    }

    fun checkForUpdate(currentVersion: String): AppUpdateCheckResult {
        return runCatching {
            val conn = (URL(LATEST_RELEASE_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = CHECK_TIMEOUT_MS
                readTimeout = CHECK_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "YaJarvisHub/$currentVersion")
            }
            val code = conn.responseCode
            if (code == 404) {
                conn.disconnect()
                return AppUpdateCheckResult.UpToDate
            }
            if (code != 200) {
                conn.disconnect()
                return AppUpdateCheckResult.Error
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val release = parseLatestReleaseJson(body) ?: return AppUpdateCheckResult.UpToDate
            if (SpeakerApi.isNewerVersion(release.version, currentVersion)) {
                AppUpdateCheckResult.Available(release)
            } else {
                AppUpdateCheckResult.UpToDate
            }
        }.getOrDefault(AppUpdateCheckResult.Error)
    }

    internal fun parseLatestReleaseJson(raw: String): AppReleaseInfo? = runCatching {
        val obj = JSONObject(raw)
        if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) {
            return@runCatching null
        }
        val tagName = obj.optString("tag_name", "").trim()
        val version = tagName.removePrefix("v").removePrefix("V").trim()
        if (version.isEmpty()) return@runCatching null

        val assets = obj.optJSONArray("assets") ?: return@runCatching null
        var apkAsset: JSONObject? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "").trim()
            val url = asset.optString("browser_download_url", "").trim()
            if (name.lowercase().endsWith(".apk") && url.isNotEmpty()) {
                apkAsset = asset
                break
            }
        }
        val chosen = apkAsset ?: return@runCatching null
        AppReleaseInfo(
            tagName = tagName,
            version = version,
            title = obj.optString("name", "").trim().ifBlank { "YaJarvis Hub $tagName" },
            notes = obj.optString("body", "").trim(),
            apkUrl = chosen.optString("browser_download_url", "").trim(),
            apkName = chosen.optString("name", "").trim(),
            apkSizeBytes = chosen.optLong("size", 0L).coerceAtLeast(0L),
            htmlUrl = obj.optString("html_url", "").trim().ifBlank {
                "https://github.com/Shexovtsoff/yajarvis-hub/releases/tag/$tagName"
            },
        )
    }.getOrNull()

    fun downloadApk(
        context: Context,
        release: AppReleaseInfo,
        userAgentVersion: String,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
        isCancelled: () -> Boolean,
    ): File {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        updatesDir.listFiles()?.forEach { file ->
            if (file.isFile && (file.name.endsWith(".apk") || file.name.endsWith(".part"))) {
                file.delete()
            }
        }
        val safeName = sanitizeApkFileName(release.apkName.ifBlank { "yajarvis-hub-${release.version}.apk" })
        val partFile = File(updatesDir, "$safeName.part")
        val finalFile = File(updatesDir, safeName)

        var conn: HttpURLConnection? = null
        try {
            var currentUrl = URL(release.apkUrl)
            var redirects = 0
            while (true) {
                if (isCancelled()) throw CancellationException("Download cancelled")
                val protocol = currentUrl.protocol.lowercase()
                if (protocol != "https" && protocol != "http") {
                    throw IllegalStateException("Unsupported redirect protocol: $protocol")
                }
                conn?.disconnect()
                conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = DOWNLOAD_CONNECT_TIMEOUT_MS
                    readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "YaJarvisHub/$userAgentVersion")
                }
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location").orEmpty().trim()
                    if (location.isEmpty() || redirects >= MAX_REDIRECTS) {
                        throw IllegalStateException("Invalid redirect while downloading APK")
                    }
                    currentUrl = URL(currentUrl, location)
                    redirects++
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("HTTP $code while downloading APK")
                }
                break
            }

            val activeConn = conn ?: throw IllegalStateException("No HTTP connection")
            val contentLength = activeConn.contentLengthLong
            val totalBytes = if (contentLength > 0L) contentLength else release.apkSizeBytes
            var downloaded = 0L
            var lastNotifyMs = 0L
            val buf = ByteArray(BUFFER_SIZE)

            activeConn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        if (isCancelled()) throw CancellationException("Download cancelled")
                        val read = input.read(buf)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buf, 0, read)
                        downloaded += read
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastNotifyMs >= PROGRESS_INTERVAL_MS) {
                            lastNotifyMs = now
                            onProgress(downloaded, totalBytes)
                        }
                    }
                    output.flush()
                }
            }
            if (isCancelled()) throw CancellationException("Download cancelled")
            if (downloaded <= 0L) {
                throw IllegalStateException("Downloaded APK is empty")
            }
            if (contentLength > 0L && downloaded != contentLength) {
                throw IllegalStateException("Incomplete download: $downloaded / $contentLength")
            }
            onProgress(downloaded, totalBytes)
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            return finalFile
        } catch (e: Throwable) {
            partFile.delete()
            throw e
        } finally {
            conn?.disconnect()
        }
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun sanitizeApkFileName(raw: String): String {
        val cleaned = raw.replace(Regex("""[^a-zA-Z0-9._-]"""), "_").trim('_', '.')
        val base = cleaned.ifBlank { "yajarvis-hub-update.apk" }
        return if (base.lowercase().endsWith(".apk")) base else "$base.apk"
    }
}
