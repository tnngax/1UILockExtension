package com.example.hook

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import de.robv.android.xposed.XposedBridge
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Provides a pre-blurred, downsampled lockscreen wallpaper snapshot for frosted-glass backdrops.
 *
 * Prefers live, accurately cropped/dark-mode-filtered snapshots captured from SystemUI's
 * verified KeyguardImageWallpaper cache via [SystemUiBlurHooks], and falls back to standard
 * Android WallpaperManager (FLAG_LOCK -> FLAG_SYSTEM -> static drawable) when unavailable.
 *
 * Blurring the full-screen snapshot once on a background thread avoids edge-clamp artifacts on
 * small widgets/shortcuts, eliminates per-frame blur cost, works on both hardware and software
 * canvases, and enables pixel-aligned RenderEffect glyph masking for the lockscreen clock.
 */
internal class WallpaperBlurProvider {

    data class WallpaperSnapshot(
        val bitmap: Bitmap,
        val displayWidth: Int,
        val displayHeight: Int,
        val fromKeyguardWallpaper: Boolean = false,
        val isPreBlurred: Boolean = false,
    )

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LockBlur-Wallpaper").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()

    @Volatile
    private var cached: WallpaperSnapshot? = null

    @Volatile
    private var onSnapshotReadyListener: (() -> Unit)? = null

    @Volatile
    private var generation: Long = 0L

    @Volatile
    private var inFlightGeneration: Long = -1L

    @Volatile
    private var loggedFailure: Boolean = false

    fun setOnSnapshotReadyListener(listener: (() -> Unit)?) {
        onSnapshotReadyListener = listener
    }

    fun getCached(displayWidth: Int, displayHeight: Int): WallpaperSnapshot? {
        val current = synchronized(stateLock) { cached } ?: return null
        if (current.bitmap.isRecycled) return null
        if (current.displayWidth == displayWidth && current.displayHeight == displayHeight) {
            return current
        }
        if (current.fromKeyguardWallpaper && displayWidth > 0 && displayHeight > 0 &&
            current.displayWidth > 0 && current.displayHeight > 0
        ) {
            val sameOrientation =
                (current.displayWidth > current.displayHeight) == (displayWidth > displayHeight)
            if (sameOrientation) {
                return current
            }
        }
        return null
    }

    fun updateLiveSnapshot(snapshot: WallpaperSnapshot) {
        val targetGen = synchronized(stateLock) {
            generation += 1L
            cached = snapshot
            inFlightGeneration = -1L
            loggedFailure = false
            generation
        }
        if (snapshot.isPreBlurred) return

        executor.execute {
            val blurred = runCatching { createBlurredBitmap(snapshot.bitmap) }.getOrNull()
                ?: return@execute
            val readySnapshot = snapshot.copy(bitmap = blurred, isPreBlurred = true)
            val published = synchronized(stateLock) {
                if (generation == targetGen) {
                    cached = readySnapshot
                    true
                } else {
                    false
                }
            }
            if (published) {
                mainHandler.post { onSnapshotReadyListener?.invoke() }
            }
        }
    }

    fun clearLiveSnapshot(): Boolean {
        return synchronized(stateLock) {
            if (cached?.fromKeyguardWallpaper == true) {
                cached = null
                generation += 1L
                true
            } else {
                false
            }
        }
    }

    fun invalidate() {
        synchronized(stateLock) {
            generation += 1L
            cached = null
            inFlightGeneration = -1L
            loggedFailure = false
        }
    }

    fun loadAsync(
        context: Context,
        displayWidth: Int,
        displayHeight: Int,
        onComplete: (WallpaperSnapshot?) -> Unit,
    ) {
        if (displayWidth <= 0 || displayHeight <= 0) {
            onComplete(null)
            return
        }
        val existing = getCached(displayWidth, displayHeight)
        if (existing != null) {
            onComplete(existing)
            return
        }

        val currentGen = synchronized(stateLock) {
            val gen = generation
            if (inFlightGeneration == gen) return
            inFlightGeneration = gen
            gen
        }

        val appContext = context.applicationContext ?: context
        executor.execute {
            val rawBitmap = decodeDownsampledWallpaper(appContext, displayWidth, displayHeight)
            val snapshot = if (rawBitmap != null) {
                val blurred = runCatching { createBlurredBitmap(rawBitmap) }.getOrNull()
                if (blurred != null) {
                    if (blurred !== rawBitmap) rawBitmap.recycle()
                    WallpaperSnapshot(
                        bitmap = blurred,
                        displayWidth = displayWidth,
                        displayHeight = displayHeight,
                        fromKeyguardWallpaper = false,
                        isPreBlurred = true,
                    )
                } else {
                    WallpaperSnapshot(
                        bitmap = rawBitmap,
                        displayWidth = displayWidth,
                        displayHeight = displayHeight,
                        fromKeyguardWallpaper = false,
                        isPreBlurred = false,
                    )
                }
            } else {
                null
            }
            val shouldPublish = synchronized(stateLock) {
                if (generation == currentGen) {
                    cached = snapshot
                    inFlightGeneration = -1L
                    true
                } else {
                    false
                }
            }
            if (shouldPublish) {
                mainHandler.post {
                    onComplete(snapshot)
                    if (snapshot != null) {
                        onSnapshotReadyListener?.invoke()
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun decodeDownsampledWallpaper(
        context: Context,
        displayWidth: Int,
        displayHeight: Int,
    ): Bitmap? {
        val targetW = max(180, displayWidth / DOWNSAMPLE_DIVISOR)
        val targetH = max(180, displayHeight / DOWNSAMPLE_DIVISOR)
        val manager = runCatching { WallpaperManager.getInstance(context) }.getOrNull()
            ?: return null

        val flagsToTry = intArrayOf(WallpaperManager.FLAG_LOCK, WallpaperManager.FLAG_SYSTEM)
        for (flag in flagsToTry) {
            val decoded = try {
                decodeFlag(manager, flag, targetW, targetH)
            } catch (t: Throwable) {
                if (!loggedFailure) {
                    loggedFailure = true
                    XposedBridge.log("$LOG_TAG: WallpaperManager flag=$flag unavailable: ${t.javaClass.simpleName}: ${t.message}")
                }
                null
            }
            if (decoded != null) return decoded
        }

        return decodeStaticDrawableFallback(manager, targetW, targetH)
    }

    @SuppressLint("MissingPermission")
    private fun decodeStaticDrawableFallback(
        manager: WallpaperManager,
        targetW: Int,
        targetH: Int,
    ): Bitmap? {
        return runCatching {
            if (manager.wallpaperInfo != null) return null
            val drawable = manager.peekDrawable() ?: manager.drawable ?: return null
            val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            canvas.drawColor(Color.BLACK)
            val prevBounds = Rect(drawable.bounds)
            val iw = drawable.intrinsicWidth
            val ih = drawable.intrinsicHeight
            if (iw > 0 && ih > 0) {
                val cropMatrix = android.graphics.Matrix()
                if (BackdropGeometry.computeCenterCropMatrix(iw, ih, targetW, targetH, 0f, 0f, cropMatrix)) {
                    canvas.save()
                    canvas.concat(cropMatrix)
                    drawable.setBounds(0, 0, iw, ih)
                    drawable.draw(canvas)
                    canvas.restore()
                } else {
                    drawable.setBounds(0, 0, targetW, targetH)
                    drawable.draw(canvas)
                }
            } else {
                drawable.setBounds(0, 0, targetW, targetH)
                drawable.draw(canvas)
            }
            drawable.bounds = prevBounds
            out
        }.getOrNull()
    }

    @SuppressLint("MissingPermission")
    private fun decodeFlag(
        manager: WallpaperManager,
        flag: Int,
        reqWidth: Int,
        reqHeight: Int,
    ): Bitmap? {
        val pfd = manager.getWallpaperFile(flag) ?: return null
        return pfd.use { descriptor ->
            val fd = descriptor.fileDescriptor
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFileDescriptor(fd, null, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val sampleSize = calculateInSampleSize(
                bounds.outWidth,
                bounds.outHeight,
                reqWidth,
                reqHeight,
            )
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            runCatching { Os.lseek(fd, 0L, OsConstants.SEEK_SET) }
            BitmapFactory.decodeFileDescriptor(fd, null, decodeOpts)
        }
    }

    private fun calculateInSampleSize(
        width: Int,
        height: Int,
        reqWidth: Int,
        reqHeight: Int,
    ): Int {
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while (
                halfHeight / inSampleSize >= reqHeight &&
                halfWidth / inSampleSize >= reqWidth
            ) {
                inSampleSize *= 2
            }
        }
        return max(1, min(inSampleSize, 16))
    }

    private fun createBlurredBitmap(source: Bitmap): Bitmap? {
        if (source.isRecycled) return null
        val srcW = source.width
        val srcH = source.height
        if (srcW < 2 || srcH < 2) return null

        val maxDim = max(srcW, srcH)
        val scale = if (maxDim > MAX_BLUR_DIM) MAX_BLUR_DIM.toFloat() / maxDim.toFloat() else 1f
        val w = max(2, (srcW * scale).roundToInt())
        val h = max(2, (srcH * scale).roundToInt())

        val readableSource = if (source.config == Bitmap.Config.HARDWARE) {
            try {
                source.copy(Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                null
            } ?: return null
        } else {
            source
        }

        val work = try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            if (readableSource !== source) readableSource.recycle()
            return null
        }

        try {
            val canvas = Canvas(work)
            canvas.drawColor(Color.BLACK)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                val cm = ColorMatrix().apply { setSaturation(VIBRANCY_SATURATION) }
                colorFilter = ColorMatrixColorFilter(cm)
            }
            if (readableSource.isRecycled) {
                work.recycle()
                return null
            }
            val srcRect = Rect(0, 0, srcW, srcH)
            val dstRect = Rect(0, 0, w, h)
            canvas.drawBitmap(readableSource, srcRect, dstRect, paint)
            if (readableSource !== source) {
                readableSource.recycle()
            }

            val radius = (min(w, h) * BLUR_RADIUS_RATIO).roundToInt()
                .coerceIn(MIN_BLUR_RADIUS_PX, MAX_BLUR_RADIUS_PX)
            val count = w * h
            val bufA = IntArray(count)
            val bufB = IntArray(count)
            work.getPixels(bufA, 0, w, 0, 0, w, h)
            repeat(BLUR_PASSES) {
                boxBlurHorizontal(bufA, bufB, w, h, radius)
                boxBlurVertical(bufB, bufA, w, h, radius)
            }
            work.setPixels(bufA, 0, w, 0, 0, w, h)
            return work
        } catch (t: Throwable) {
            work.recycle()
            throw t
        }
    }

    private fun boxBlurHorizontal(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = r * 2 + 1
        val half = div ushr 1
        val lastX = w - 1
        for (y in 0 until h) {
            val row = y * w
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (i in -r..r) {
                val cx = i.coerceIn(0, lastX)
                val px = src[row + cx]
                sumR += (px ushr 16) and 0xFF
                sumG += (px ushr 8) and 0xFF
                sumB += px and 0xFF
            }
            for (x in 0 until w) {
                dst[row + x] = (0xFF shl 24) or
                    (((sumR + half) / div) shl 16) or
                    (((sumG + half) / div) shl 8) or
                    ((sumB + half) / div)
                val outX = (x - r).coerceIn(0, lastX)
                val inX = (x + r + 1).coerceIn(0, lastX)
                val pOut = src[row + outX]
                val pIn = src[row + inX]
                sumR += ((pIn ushr 16) and 0xFF) - ((pOut ushr 16) and 0xFF)
                sumG += ((pIn ushr 8) and 0xFF) - ((pOut ushr 8) and 0xFF)
                sumB += (pIn and 0xFF) - (pOut and 0xFF)
            }
        }
    }

    private fun boxBlurVertical(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int) {
        val div = r * 2 + 1
        val half = div ushr 1
        val lastY = h - 1
        for (x in 0 until w) {
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (i in -r..r) {
                val cy = i.coerceIn(0, lastY)
                val px = src[cy * w + x]
                sumR += (px ushr 16) and 0xFF
                sumG += (px ushr 8) and 0xFF
                sumB += px and 0xFF
            }
            for (y in 0 until h) {
                dst[y * w + x] = (0xFF shl 24) or
                    (((sumR + half) / div) shl 16) or
                    (((sumG + half) / div) shl 8) or
                    ((sumB + half) / div)
                val outY = (y - r).coerceIn(0, lastY)
                val inY = (y + r + 1).coerceIn(0, lastY)
                val pOut = src[outY * w + x]
                val pIn = src[inY * w + x]
                sumR += ((pIn ushr 16) and 0xFF) - ((pOut ushr 16) and 0xFF)
                sumG += ((pIn ushr 8) and 0xFF) - ((pOut ushr 8) and 0xFF)
                sumB += (pIn and 0xFF) - (pOut and 0xFF)
            }
        }
    }

    companion object {
        private const val LOG_TAG = "LockBlur"
        private const val DOWNSAMPLE_DIVISOR = 2
        private const val MAX_BLUR_DIM = 480
        private const val BLUR_PASSES = 3
        private const val BLUR_RADIUS_RATIO = 0.055f
        private const val MIN_BLUR_RADIUS_PX = 7
        private const val MAX_BLUR_RADIUS_PX = 24
        private const val VIBRANCY_SATURATION = 1.25f
    }
}
