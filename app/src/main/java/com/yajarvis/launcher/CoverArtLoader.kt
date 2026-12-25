package com.yajarvis.launcher

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.webkit.CookieManager
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

object CoverArtLoader {
    private const val CONNECT_TIMEOUT_MS = 4000
    private const val READ_TIMEOUT_MS = 5000
    private const val MAX_REDIRECTS = 5
    private const val MAX_BYTES = 5 * 1024 * 1024

    /**
     * Normalizes cover art values from YaJarvis core and plugins:
     * preserves inline data:image/... URIs, expands Yandex %% placeholders, // URLs,
     * and scheme-less avatars.* hosts, and resolves root-relative paths against baseUrl.
     */
    internal fun normalizeArtUrl(raw: String, baseUrl: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("data:image/", ignoreCase = true)) {
            return trimmed
        }
        val expanded = if (trimmed.contains("%%")) trimmed.replace("%%", "400x400") else trimmed
        return when {
            expanded.startsWith("//") -> "https:$expanded"
            expanded.startsWith("avatars.", ignoreCase = true) -> "https://$expanded"
            expanded.startsWith("http://", ignoreCase = true) ||
                expanded.startsWith("https://", ignoreCase = true) -> expanded
            expanded.startsWith("/") -> "${baseUrl.trimEnd('/')}$expanded"
            else -> ""
        }
    }

    internal fun isPlaceholderDimensions(width: Int, height: Int): Boolean =
        width <= 120 && height <= 120

    internal fun decodeDataImageBytes(dataUri: String): ByteArray? {
        if (!dataUri.startsWith("data:image/", ignoreCase = true)) return null
        val idx = dataUri.indexOf(";base64,", ignoreCase = true)
        if (idx < 0) return null
        val b64 = dataUri.substring(idx + ";base64,".length).trim()
        if (b64.isEmpty()) return null
        return runCatching {
            val bytes = Base64.getMimeDecoder().decode(b64)
            bytes.takeIf { it.isNotEmpty() && it.size <= MAX_BYTES }
        }.getOrNull()
    }

    fun loadBitmap(
        artUrl: String,
        speakerBaseUrl: String,
        maxSizePx: Int = 512,
        cornerRadiusPx: Float = 0f,
        fallbackArtUrl: String = "",
        leftCornersOnly: Boolean = false,
    ): Bitmap? {
        val canFallback = fallbackArtUrl.isNotBlank() && fallbackArtUrl != artUrl
        var chosenBytes: ByteArray? = null

        if (artUrl.isNotBlank()) {
            val primaryBytes = loadSingleBytes(artUrl, speakerBaseUrl)
            if (primaryBytes != null) {
                val bounds = readBounds(primaryBytes)
                if (bounds != null && (!canFallback || !isPlaceholderDimensions(bounds.first, bounds.second))) {
                    chosenBytes = primaryBytes
                }
            }
        }
        if (chosenBytes == null && canFallback) {
            chosenBytes = loadSingleBytes(fallbackArtUrl, speakerBaseUrl)
        }
        return chosenBytes?.let {
            decodeAndTransform(it, maxSizePx.coerceAtLeast(64), cornerRadiusPx, leftCornersOnly)
        }
    }

    /**
     * Extracts a darkened, saturation-weighted dominant color from cover art
     * so widget text and white controls remain legible.
     */
    fun panelColorFrom(bitmap: Bitmap): Int {
        val fallback = 0xFF1A1A21.toInt()
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return fallback
        return runCatching {
            val size = 16
            val scaled = Bitmap.createScaledBitmap(bitmap, size, size, true)
            val pixels = IntArray(size * size)
            scaled.getPixels(pixels, 0, size, 0, 0, size, size)
            if (scaled !== bitmap) scaled.recycle()

            val hsv = FloatArray(3)
            var sumR = 0f
            var sumG = 0f
            var sumB = 0f
            var sumW = 0f
            for (p in pixels) {
                if (Color.alpha(p) < 128) continue
                Color.colorToHSV(p, hsv)
                val w = hsv[1] + 0.05f
                sumR += Color.red(p) * w
                sumG += Color.green(p) * w
                sumB += Color.blue(p) * w
                sumW += w
            }
            if (sumW <= 0f) return@runCatching fallback
            val avgR = (sumR / sumW).toInt().coerceIn(0, 255)
            val avgG = (sumG / sumW).toInt().coerceIn(0, 255)
            val avgB = (sumB / sumW).toInt().coerceIn(0, 255)
            Color.RGBToHSV(avgR, avgG, avgB, hsv)
            hsv[1] = if (hsv[1] < 0.08f) hsv[1] else hsv[1].coerceIn(0.30f, 0.85f)
            hsv[2] = hsv[2].coerceIn(0.22f, 0.45f)
            Color.HSVToColor(0xFF, hsv)
        }.getOrDefault(fallback)
    }

    private fun loadSingleBytes(url: String, speakerBaseUrl: String): ByteArray? =
        if (url.startsWith("data:image/", ignoreCase = true)) {
            decodeDataImageBytes(url)
        } else {
            downloadBytes(url, speakerBaseUrl)
        }

    private fun readBounds(bytes: ByteArray): Pair<Int, Int>? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) bounds.outWidth to bounds.outHeight else null
    }.getOrNull()

    private fun downloadBytes(artUrl: String, speakerBaseUrl: String): ByteArray? {
        val baseHost = runCatching { URL(speakerBaseUrl).host }.getOrNull()
        var conn: HttpURLConnection? = null
        return try {
            var currentUrl = URL(artUrl)
            var redirects = 0
            while (true) {
                val protocol = currentUrl.protocol.lowercase()
                if (protocol != "https" && protocol != "http") return null
                conn?.disconnect()
                conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "YaJarvisHub")
                    if (baseHost != null && currentUrl.host.equals(baseHost, ignoreCase = true)) {
                        val cookie = runCatching { CookieManager.getInstance().getCookie(speakerBaseUrl) }.getOrNull()
                        if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                    }
                }
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location").orEmpty().trim()
                    if (location.isEmpty() || redirects >= MAX_REDIRECTS) return null
                    currentUrl = URL(currentUrl, location)
                    redirects++
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) return null
                break
            }
            val active = conn ?: return null
            if (active.contentLengthLong > MAX_BYTES) return null
            active.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > MAX_BYTES) return null
                    out.write(buf, 0, read)
                }
                out.toByteArray().takeIf { it.isNotEmpty() }
            }
        } catch (_: Throwable) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun decodeAndTransform(
        bytes: ByteArray,
        maxSizePx: Int,
        cornerRadiusPx: Float,
        leftCornersOnly: Boolean = false,
    ): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

            var sample = 1
            while (bounds.outWidth / sample > maxSizePx * 2 || bounds.outHeight / sample > maxSizePx * 2) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@runCatching null

            if (bmp.width > maxSizePx || bmp.height > maxSizePx) {
                val scale = maxSizePx.toFloat() / maxOf(bmp.width, bmp.height)
                val scaled = Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
                if (scaled !== bmp) bmp.recycle()
                bmp = scaled
            }

            if (cornerRadiusPx > 0f) {
                val side = minOf(bmp.width, bmp.height)
                val left = (bmp.width - side) / 2
                val top = (bmp.height - side) / 2
                val square = if (left != 0 || top != 0) {
                    Bitmap.createBitmap(bmp, left, top, side, side).also {
                        if (it !== bmp) bmp.recycle()
                    }
                } else {
                    bmp
                }
                val rounded = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(rounded)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                }
                val r = cornerRadiusPx.coerceAtMost(side / 2f)
                canvas.drawRoundRect(RectF(0f, 0f, side.toFloat(), side.toFloat()), r, r, paint)
                if (leftCornersOnly) {
                    canvas.drawRect(side / 2f, 0f, side.toFloat(), side.toFloat(), paint)
                }
                square.recycle()
                rounded
            } else {
                bmp
            }
        }.getOrNull()
    }
}
