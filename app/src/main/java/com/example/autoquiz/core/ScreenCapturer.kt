package com.example.autoquiz.core

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread

class ScreenCapturer {
    private val lock = Any()
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null

    private var capturing = false
    private var capturedBitmap: Bitmap? = null

    @Volatile
    var isActive: Boolean = false
        private set

    fun start(
        projection: MediaProjection,
        width: Int,
        height: Int,
        dpi: Int,
        onStopped: () -> Unit = {}
    ) {
        release()
        val thread = HandlerThread("ScreenCaptureThread").apply { start() }
        val handler = Handler(thread.looper)

        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                release()
                onStopped()
            }
        }, handler)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            val shouldConvert = synchronized(lock) { capturing }
            if (!shouldConvert) {
                image.close()
                return@setOnImageAvailableListener
            }
            val bmp = try {
                val imgW = image.width
                val imgH = image.height
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                if (pixelStride <= 0 || imgW <= 0 || imgH <= 0) {
                    null
                } else {
                    val rowPadding = rowStride - pixelStride * imgW
                    val rawBitmap = Bitmap.createBitmap(
                        imgW + rowPadding / pixelStride,
                        imgH,
                        Bitmap.Config.ARGB_8888
                    )
                    rawBitmap.copyPixelsFromBuffer(buffer)
                    val cleanBitmap = Bitmap.createBitmap(rawBitmap, 0, 0, imgW, imgH)
                    if (cleanBitmap != rawBitmap) rawBitmap.recycle()
                    cleanBitmap
                }
            } catch (_: Throwable) {
                null
            } finally {
                image.close()
            }

            if (bmp != null) {
                synchronized(lock) {
                    if (capturing) {
                        capturedBitmap?.recycle()
                        capturedBitmap = bmp
                    } else {
                        bmp.recycle()
                    }
                }
            }
        }, handler)

        val display = projection.createVirtualDisplay(
            "AutoQuizDisplay",
            width,
            height,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        synchronized(lock) {
            mediaProjection = projection
            handlerThread = thread
            imageReader = reader
            virtualDisplay = display
            isActive = true
        }
    }

    fun beginCaptureWindow() {
        synchronized(lock) {
            capturedBitmap?.recycle()
            capturedBitmap = null
            capturing = true
        }
    }

    fun endCaptureWindow(): Bitmap? {
        synchronized(lock) {
            capturing = false
            val bmp = capturedBitmap
            capturedBitmap = null
            return bmp
        }
    }

    fun release() {
        val displayToRelease: VirtualDisplay?
        val readerToClose: ImageReader?
        val projToStop: MediaProjection?
        val threadToQuit: HandlerThread?

        synchronized(lock) {
            isActive = false
            capturing = false
            capturedBitmap?.recycle()
            capturedBitmap = null

            displayToRelease = virtualDisplay
            virtualDisplay = null
            readerToClose = imageReader
            imageReader = null
            projToStop = mediaProjection
            mediaProjection = null
            threadToQuit = handlerThread
            handlerThread = null
        }

        runCatching { displayToRelease?.release() }
        runCatching { readerToClose?.setOnImageAvailableListener(null, null) }
        runCatching { readerToClose?.close() }
        runCatching { projToStop?.stop() }
        runCatching { threadToQuit?.quitSafely() }
    }
}
