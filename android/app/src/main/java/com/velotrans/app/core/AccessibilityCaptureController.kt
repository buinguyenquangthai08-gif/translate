package com.velotrans.app.core

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Zero-cast instant snapshot controller powered by AccessibilityService.takeScreenshot() (Android 11+).
 *
 * - ZERO MediaProjection consent popup, ZERO status-bar recording icon, ZERO VirtualDisplay/ImageReader.
 * - Enforces a 1050 ms cooldown guard to cleanly honor Android's 1-second rate limit.
 * - Converts HardwareBuffer -> software ARGB_8888 Bitmap (optional crop + downscale to 1080/720px),
 *   strictly recycling hwBitmap and closing hwBuffer inside try/finally to prevent native leaks.
 */
class AccessibilityCaptureController(
    private val service: AccessibilityService
) {

    data class CapturedFrame(
        val bitmap: Bitmap,
        val offsetX: Float,
        val offsetY: Float,
        val scaleX: Float,
        val scaleY: Float
    )

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "velotrans-shot").apply { isDaemon = true }
    }

    @Volatile
    private var lastCaptureElapsedMs = 0L

    fun currentScreenSize(): Pair<Int, Int> {
        val wm = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        return bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
    }

    /**
     * Takes a silent snapshot of the default display.
     * Caller MUST call `frame.bitmap.recycle()` inside a `try/finally` block.
     *
     * @param setOverlaysVisible Invoked with `false` 45 ms before capture, then `true` right after.
     * @param maxWidth Optional max width (1080px normal / 720px ultra-fast). Null keeps crop resolution.
     * @param cropRect Optional screen-coordinate crop region.
     */
    suspend fun captureFrame(
        setOverlaysVisible: (Boolean) -> Unit,
        maxWidth: Int? = null,
        cropRect: Rect? = null
    ): CapturedFrame? {
        // Respect Android's 1-second takeScreenshot() rate limit cleanly.
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastCaptureElapsedMs
        if (lastCaptureElapsedMs > 0L && elapsed < COOLDOWN_MS) {
            delay(COOLDOWN_MS - elapsed)
        }

        // Hide floating bubble & active overlays briefly so they never obscure screen text.
        withContext(Dispatchers.Main.immediate) {
            setOverlaysVisible(false)
        }
        delay(HIDE_DELAY_MS)

        val result = try {
            takeScreenshotAwait()
        } finally {
            lastCaptureElapsedMs = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main.immediate) {
                setOverlaysVisible(true)
            }
        } ?: return null

        val hwBuffer = result.hardwareBuffer
        var hwBitmap: Bitmap? = null
        var swBitmap: Bitmap? = null
        var croppedBitmap: Bitmap? = null

        return withContext(Dispatchers.Default) {
            try {
                hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, result.colorSpace)
                val wrapped = hwBitmap ?: return@withContext null

                // Convert HARDWARE bitmap -> mutable/immutable software ARGB_8888 for ML Kit & pixel sampling.
                val soft = wrapped.copy(Bitmap.Config.ARGB_8888, false) ?: return@withContext null
                swBitmap = soft

                // Immediately free hardware wrapper once copied into software buffer.
                if (!wrapped.isRecycled) wrapped.recycle()
                hwBitmap = null

                val (screenW, screenH) = currentScreenSize()
                val scaleXFromScreen = soft.width.toFloat() / screenW.toFloat()
                val scaleYFromScreen = soft.height.toFloat() / screenH.toFloat()

                val targetRect = if (cropRect != null) {
                    Rect(
                        (cropRect.left * scaleXFromScreen).roundToInt().coerceIn(0, soft.width - 1),
                        (cropRect.top * scaleYFromScreen).roundToInt().coerceIn(0, soft.height - 1),
                        (cropRect.right * scaleXFromScreen).roundToInt().coerceIn(1, soft.width),
                        (cropRect.bottom * scaleYFromScreen).roundToInt().coerceIn(1, soft.height)
                    )
                } else {
                    Rect(0, 0, soft.width, soft.height)
                }

                if (targetRect.width() <= 2 || targetRect.height() <= 2) {
                    return@withContext null
                }

                val regionBmp = if (cropRect != null) {
                    Bitmap.createBitmap(
                        soft,
                        targetRect.left,
                        targetRect.top,
                        targetRect.width(),
                        targetRect.height()
                    ).also {
                        croppedBitmap = it
                        if (!soft.isRecycled) soft.recycle()
                        swBitmap = null
                    }
                } else {
                    soft.also {
                        croppedBitmap = it
                        swBitmap = null
                    }
                }

                val shouldScale = maxWidth != null && maxWidth > 0 && regionBmp.width > maxWidth
                val finalBmp = if (shouldScale) {
                    val targetW = maxWidth!!
                    val targetH = (regionBmp.height * (targetW.toFloat() / regionBmp.width.toFloat()))
                        .roundToInt()
                        .coerceAtLeast(1)
                    Bitmap.createScaledBitmap(regionBmp, targetW, targetH, true).also { scaled ->
                        if (scaled !== regionBmp && !regionBmp.isRecycled) {
                            regionBmp.recycle()
                            croppedBitmap = null
                        }
                    }
                } else {
                    croppedBitmap = null
                    regionBmp
                }

                val outScaleX = (cropRect?.width()?.toFloat() ?: screenW.toFloat()) /
                    finalBmp.width.toFloat()
                val outScaleY = (cropRect?.height()?.toFloat() ?: screenH.toFloat()) /
                    finalBmp.height.toFloat()

                CapturedFrame(
                    bitmap = finalBmp,
                    offsetX = cropRect?.left?.toFloat() ?: 0f,
                    offsetY = cropRect?.top?.toFloat() ?: 0f,
                    scaleX = outScaleX,
                    scaleY = outScaleY
                )
            } catch (_: Exception) {
                croppedBitmap?.let { if (!it.isRecycled) it.recycle() }
                swBitmap?.let { if (!it.isRecycled) it.recycle() }
                null
            } finally {
                hwBitmap?.let { if (!it.isRecycled) it.recycle() }
                try {
                    hwBuffer.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private suspend fun takeScreenshotAwait(): AccessibilityService.ScreenshotResult? =
        suspendCancellableCoroutine { cont ->
            try {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    executor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            if (cont.isActive) {
                                cont.resume(screenshot)
                            } else {
                                try {
                                    screenshot.hardwareBuffer.close()
                                } catch (_: Exception) {
                                }
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) {
                                cont.resume(null)
                            }
                        }
                    }
                )
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }

    fun release() {
        executor.shutdownNow()
    }

    companion object {
        private const val COOLDOWN_MS = 1_050L
        private const val HIDE_DELAY_MS = 45L
    }
}
