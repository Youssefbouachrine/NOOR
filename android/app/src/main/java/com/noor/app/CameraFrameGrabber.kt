package com.noor.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Grabs a single JPEG frame from a WiFi camera over HTTP.
 *
 * Supports both:
 * - Direct JPEG snapshot URLs (e.g. `http://192.168.4.1/capture`, `/shot.jpg`)
 * - MJPEG streams (e.g. `http://192.168.1.50:8080/video`, `/stream`) by
 *   reading until the first complete JPEG (`FF D8 ... FF D9`) and closing.
 */
object CameraFrameGrabber {

    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 4_000
    private const val MAX_FRAME_BYTES = 2 * 1024 * 1024 // 2 MB safety cap

    sealed class Result {
        data class Ok(val jpegBytes: ByteArray) : Result()
        data class Error(val message: String) : Result()
    }

    fun grabFrame(cameraUrl: String): Result {
        val trimmed = cameraUrl.trim()
        if (trimmed.isEmpty()) {
            return Result.Error("Camera URL is empty")
        }

        var conn: HttpURLConnection? = null
        return try {
            val url = URL(trimmed)
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("Connection", "close")
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                return Result.Error("Camera HTTP $code")
            }

            val contentType = conn.contentType.orEmpty().lowercase()
            conn.inputStream.use { stream ->
                val jpeg = if (contentType.contains("multipart/x-mixed-replace")) {
                    readFirstJpegFromMjpeg(stream)
                } else {
                    readAllOrFirstJpeg(stream)
                }

                if (jpeg != null && jpeg.size >= 4) {
                    Result.Ok(downscaleJpeg(jpeg, maxSide = 384))
                } else {
                    Result.Error("No valid JPEG frame received")
                }
            }
        } catch (e: Exception) {
            Result.Error(e.message ?: "Camera connection failed")
        } finally {
            conn?.disconnect()
        }
    }

    private fun readAllOrFirstJpeg(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        var prevByte = -1

        while (total < MAX_FRAME_BYTES) {
            val read = input.read(buf)
            if (read <= 0) break
            out.write(buf, 0, read)
            total += read

            // If a stream forgot the multipart header, still stop at JPEG EOI (FF D9).
            for (i in 0 until read) {
                val cur = buf[i].toInt() and 0xFF
                if (prevByte == 0xFF && cur == 0xD9 && total > 100) {
                    return extractJpeg(out.toByteArray()) ?: out.toByteArray()
                }
                prevByte = cur
            }
        }
        val bytes = out.toByteArray()
        return extractJpeg(bytes)
    }

    private fun readFirstJpegFromMjpeg(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var started = false
        var prev = -1

        while (out.size() < MAX_FRAME_BYTES) {
            val b = input.read()
            if (b == -1) break

            if (!started) {
                if (prev == 0xFF && b == 0xD8) {
                    started = true
                    out.write(0xFF)
                    out.write(0xD8)
                }
            } else {
                out.write(b)
                if (prev == 0xFF && b == 0xD9) {
                    return out.toByteArray()
                }
            }
            prev = b
        }
        return null
    }

    private fun extractJpeg(bytes: ByteArray): ByteArray? {
        var start = -1
        for (i in 0 until bytes.size - 1) {
            if ((bytes[i].toInt() and 0xFF) == 0xFF && (bytes[i + 1].toInt() and 0xFF) == 0xD8) {
                start = i
                break
            }
        }
        if (start < 0) return null

        for (i in start + 2 until bytes.size - 1) {
            if ((bytes[i].toInt() and 0xFF) == 0xFF && (bytes[i + 1].toInt() and 0xFF) == 0xD9) {
                return bytes.copyOfRange(start, i + 2)
            }
        }
        return null
    }

    /**
     * Downscale large camera photos (e.g. 1080p/4K) to <= 512 px on the longest
     * side so SmolVLM-500M doesn't spend tens of seconds encoding extra tiles.
     */
    private fun downscaleJpeg(jpeg: ByteArray, maxSide: Int): ByteArray {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        val w = opts.outWidth
        val h = opts.outHeight
        if (w <= 0 || h <= 0 || (w <= maxSide && h <= maxSide)) {
            return jpeg
        }

        var sample = 1
        while ((w / sample) > maxSide * 2 || (h / sample) > maxSide * 2) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, decodeOpts) ?: return jpeg

        val scale = maxSide.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
        val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
        val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }

        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
        scaled.recycle()
        return out.toByteArray()
    }
}
