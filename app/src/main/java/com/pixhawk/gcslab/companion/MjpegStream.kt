package com.pixhawk.gcslab.companion

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

sealed interface VideoFrame {
    data class Image(val bitmap: Bitmap, val fps: Float) : VideoFrame
    data class Error(val message: String) : VideoFrame
    data object Connecting : VideoFrame
}

/**
 * Minimal MJPEG (multipart/x-mixed-replace) reader. It scans for JPEG start/end markers instead
 * of trusting part headers, which also copes with servers that omit Content-Length.
 * Reconnects automatically while collected.
 */
object MjpegStream {
    fun frames(client: OkHttpClient, url: String): Flow<VideoFrame> = flow {
        val streamClient = client.newBuilder().readTimeout(8, TimeUnit.SECONDS).build()
        while (currentCoroutineContext().isActive) {
            emit(VideoFrame.Connecting)
            try {
                val req = Request.Builder().url(url).header("Cache-Control", "no-cache").build()
                streamClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val input = BufferedInputStream(resp.body!!.byteStream(), 64 * 1024)
                    var frames = 0
                    var windowStart = System.currentTimeMillis()
                    var fps = 0f
                    while (currentCoroutineContext().isActive) {
                        val jpeg = readJpeg(input) ?: break
                        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: continue
                        frames++
                        val now = System.currentTimeMillis()
                        if (now - windowStart >= 1000) {
                            fps = frames * 1000f / (now - windowStart); frames = 0; windowStart = now
                        }
                        emit(VideoFrame.Image(bmp, fps))
                    }
                }
            } catch (e: IOException) {
                emit(VideoFrame.Error(e.message ?: "Stream error"))
            } catch (e: IllegalArgumentException) {
                emit(VideoFrame.Error("Bad URL: $url"))
                return@flow
            }
            delay(2000)
        }
    }.flowOn(Dispatchers.IO)

    /** Returns the next complete JPEG (FFD8 … FFD9) from the stream, or null at end of stream. */
    private fun readJpeg(input: InputStream): ByteArray? {
        var prev = -1
        // seek SOI
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (prev == 0xFF && b == 0xD8) break
            prev = b
        }
        val out = ByteArrayOutputStream(64 * 1024)
        out.write(0xFF); out.write(0xD8)
        prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            if (prev == 0xFF && b == 0xD9) return out.toByteArray()
            prev = b
            if (out.size() > 8 * 1024 * 1024) return null // corrupted stream
        }
    }
}
