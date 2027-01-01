package com.deeplivecam.android.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.util.Log
import com.deeplivecam.android.utils.BitmapUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * On-device face overlay using ML Kit landmarks, geometric alignment and
 * feathered compositing. This is landmark-guided image warping, not a neural
 * identity-transfer model.
 */
class FaceSwapProcessor private constructor(private val context: Context) {

    private val faceDetector = FaceDetector.getInstance(context)
    private var sourceFaceBitmap: Bitmap? = null
    private var sourceLandmarks: Map<String, PointF>? = null
    private var sourceFaceBounds: Rect? = null
    private var sourceMouthBitmap: Bitmap? = null

    suspend fun setSourceFace(bitmap: Bitmap) {
        sourceFaceBitmap?.takeIf { !it.isRecycled }?.recycle()
        val scaled = BitmapUtils.scaleBitmap(bitmap, 512, 512)
        sourceFaceBitmap = scaled

        val detected = faceDetector.detectFaces(scaled).firstOrNull()
        sourceLandmarks = detected?.landmarks
        sourceFaceBounds = detected?.boundingBox
        sourceMouthBitmap?.takeIf { !it.isRecycled }?.recycle()
        sourceMouthBitmap = detected?.let { createMouthPatch(scaled, it.mouthContour) }
        if (detected == null) {
            Log.w(TAG, "No face detected in source image; using centered overlay fallback")
        } else {
            Log.d(TAG, "Source face cached with ${sourceLandmarks?.size ?: 0} landmarks")
        }
    }

    suspend fun processFaceSwap(
        targetFrame: Bitmap,
        onDiagnostic: (String) -> Unit = {}
    ): Bitmap = withContext(Dispatchers.Default) {
        val sourceFace = sourceFaceBitmap ?: run {
            onDiagnostic("No source photo loaded")
            return@withContext targetFrame
        }
        if (sourceFace.isRecycled) {
            onDiagnostic("Source photo is no longer available")
            return@withContext targetFrame
        }

        onDiagnostic("Camera frame received · Detecting target face…")
        val faces = faceDetector.detectFaces(targetFrame)
        if (faces.isEmpty()) {
            onDiagnostic("0 target faces detected · Face detector returned no results")
            return@withContext targetFrame
        }
        onDiagnostic("${faces.size} target face(s) detected · Running overlay processor…")

        val result = targetFrame.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(result)
        for (face in faces) {
            try {
                swapOneFace(canvas, sourceFace, face, targetFrame)
            } catch (e: Exception) {
                Log.e(TAG, "Error swapping face", e)
            }
        }
        onDiagnostic("Swap processor ran · ${faces.size} face(s) processed")
        result
    }

    /**
     * Uses eye/nose landmarks to map the source face into target coordinates.
     * The transformed source crop is composited through a soft elliptical mask.
     * If either face lacks usable eye landmarks, a bounding-box fallback remains.
     */
    private fun swapOneFace(
        canvas: Canvas,
        sourceFace: Bitmap,
        target: DetectedFace,
        targetFrame: Bitmap
    ) {
        val box = target.boundingBox
        val pad = 0.12f
        val left = (box.left - box.width() * pad).coerceAtLeast(0f)
        val top = (box.top - box.height() * pad).coerceAtLeast(0f)
        val right = (box.right + box.width() * pad).coerceAtMost(targetFrame.width.toFloat())
        val bottom = (box.bottom + box.height() * pad).coerceAtMost(targetFrame.height.toFloat())
        val width = (right - left).toInt().coerceAtLeast(1)
        val height = (bottom - top).toInt().coerceAtLeast(1)

        val sourcePoints = sourceLandmarks
        val sourceBounds = sourceFaceBounds
        val transform = if (sourcePoints != null && sourceBounds != null) {
            FaceLandmarkMapper.calculateTransform(sourcePoints, target.landmarks)
        } else null

        if (transform == null || sourceBounds == null) {
            drawBoundingBoxFallback(canvas, sourceFace, targetFrame, left, top, width, height)
            return
        }

        // Crop around the detected source face so unrelated photo background
        // does not get included in the target-face overlay.
        val cropPadX = (sourceBounds.width() * 0.18f).toInt()
        val cropPadY = (sourceBounds.height() * 0.22f).toInt()
        val cropLeft = (sourceBounds.left - cropPadX).coerceIn(0, sourceFace.width - 1)
        val cropTop = (sourceBounds.top - cropPadY).coerceIn(0, sourceFace.height - 1)
        val cropRight = (sourceBounds.right + cropPadX).coerceIn(cropLeft + 1, sourceFace.width)
        val cropBottom = (sourceBounds.bottom + cropPadY).coerceIn(cropTop + 1, sourceFace.height)
        val cropView = Bitmap.createBitmap(
            sourceFace, cropLeft, cropTop,
            cropRight - cropLeft, cropBottom - cropTop
        )
        // Keep the cached source bitmap alive even when the crop spans the
        // entire image and Android can return the original bitmap instance.
        val crop = cropView.copy(Bitmap.Config.ARGB_8888, true)
        if (cropView !== sourceFace) cropView.recycle()

        val corrected = colourCorrect(crop, targetFrame, left.toInt(), top.toInt(), width, height)
        if (corrected !== crop) crop.recycle()

        val overlay = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val overlayCanvas = Canvas(overlay)

        val angleCos = kotlin.math.cos(transform.rotation)
        val angleSin = kotlin.math.sin(transform.rotation)
        val a = transform.scale * angleCos
        val b = transform.scale * angleSin
        // Matrix maps crop-local coordinates into the target overlay bitmap.
        val tx = transform.translateX + a * cropLeft - b * cropTop - left
        val ty = transform.translateY + b * cropLeft + a * cropTop - top
        val matrix = Matrix().apply {
            setValues(floatArrayOf(a, -b, tx, b, a, ty, 0f, 0f, 1f))
        }

        overlayCanvas.drawBitmap(
            corrected, matrix,
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        )

        val mask = createFeatheredMask(width, height)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        overlayCanvas.drawBitmap(mask, 0f, 0f, maskPaint)
        canvas.drawBitmap(
            overlay, left, top,
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        )

        // Apply the live mouth contour AFTER the face overlay; otherwise the
        // source-face bitmap covers the animated mouth patch completely.
        drawDynamicMouth(canvas, target)

        corrected.recycle()
        mask.recycle()
        overlay.recycle()
    }

    private fun createMouthPatch(bitmap: Bitmap, points: List<PointF>): Bitmap? {
        if (points.size < 4) return null
        val left = points.minOf { it.x }
        val top = points.minOf { it.y }
        val right = points.maxOf { it.x }
        val bottom = points.maxOf { it.y }
        val padX = (right - left).coerceAtLeast(1f) * 0.35f
        val padY = (bottom - top).coerceAtLeast(1f) * 0.8f
        val x1 = (left - padX).toInt().coerceIn(0, bitmap.width - 1)
        val y1 = (top - padY).toInt().coerceIn(0, bitmap.height - 1)
        val x2 = (right + padX).toInt().coerceIn(x1 + 1, bitmap.width)
        val y2 = (bottom + padY).toInt().coerceIn(y1 + 1, bitmap.height)
        return Bitmap.createBitmap(bitmap, x1, y1, x2 - x1, y2 - y1)
            .copy(Bitmap.Config.ARGB_8888, true)
    }

    private fun drawDynamicMouth(canvas: Canvas, target: DetectedFace) {
        val sourceMouth = sourceMouthBitmap ?: return
        if (sourceMouth.isRecycled || target.mouthContour.size < 4) return
        val left = target.mouthContour.minOf { it.x }
        val top = target.mouthContour.minOf { it.y }
        val right = target.mouthContour.maxOf { it.x }
        val bottom = target.mouthContour.maxOf { it.y }
        val width = right - left
        val height = bottom - top
        if (width < 4f || height < 2f) return

        val padX = width * 0.30f
        val padY = maxOf(height * 0.65f, width * 0.06f)
        val dst = RectF(left - padX, top - padY, right + padX, bottom + padY)
        val patch = Bitmap.createScaledBitmap(
            sourceMouth, dst.width().toInt().coerceAtLeast(1),
            dst.height().toInt().coerceAtLeast(1), true
        )
        val mask = createFeatheredMask(patch.width, patch.height)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        Canvas(patch).drawBitmap(mask, 0f, 0f, maskPaint)
        canvas.drawBitmap(
            patch, null, dst,
            Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { alpha = 235 }
        )
        patch.recycle()
        mask.recycle()
    }

    private fun drawBoundingBoxFallback(
        canvas: Canvas,
        sourceFace: Bitmap,
        targetFrame: Bitmap,
        left: Float,
        top: Float,
        width: Int,
        height: Int
    ) {
        val scaled = Bitmap.createScaledBitmap(sourceFace, width, height, true)
        val corrected = colourCorrect(scaled, targetFrame, left.toInt(), top.toInt(), width, height)
        if (corrected !== scaled) scaled.recycle()

        val mask = createFeatheredMask(width, height)
        val masked = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val maskCanvas = Canvas(masked)
        maskCanvas.drawBitmap(corrected, 0f, 0f, null)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        maskCanvas.drawBitmap(mask, 0f, 0f, maskPaint)
        canvas.drawBitmap(masked, left, top, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))

        corrected.recycle()
        mask.recycle()
        masked.recycle()
    }

    /** Radial-gradient alpha mask with a broad, soft transition at the edge. */
    private fun createFeatheredMask(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val cx = width / 2f
        val cy = height / 2f
        val radiusX = width / 2f
        val radiusY = height / 2f
        val radius = maxOf(radiusX, radiusY)

        val gradient = RadialGradient(
            cx, cy, radius,
            intArrayOf(Color.WHITE, Color.WHITE, Color.TRANSPARENT),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = gradient }
        canvas.save()
        canvas.scale(1f, radiusY / radiusX, cx, cy)
        canvas.drawCircle(cx, cy, radiusX, paint)
        canvas.restore()
        return bitmap
    }

    /** Match average RGB while preserving each source pixel's alpha. */
    private fun colourCorrect(
        source: Bitmap,
        target: Bitmap,
        x: Int,
        y: Int,
        width: Int,
        height: Int
    ): Bitmap {
        val sourceMean = meanColour(source, 0, 0, source.width, source.height)
        val targetMean = meanColour(target, x, y, width, height)
        val redShift = targetMean[0] - sourceMean[0]
        val greenShift = targetMean[1] - sourceMean[1]
        val blueShift = targetMean[2] - sourceMean[2]

        if (kotlin.math.abs(redShift) < 5f &&
            kotlin.math.abs(greenShift) < 5f &&
            kotlin.math.abs(blueShift) < 5f
        ) return source

        val output = source.copy(Bitmap.Config.ARGB_8888, true)
        val pixels = IntArray(output.width * output.height)
        output.getPixels(pixels, 0, output.width, 0, 0, output.width, output.height)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            val alpha = (pixel ushr 24) and 0xFF
            val red = (((pixel shr 16) and 0xFF) + redShift).toInt().coerceIn(0, 255)
            val green = (((pixel shr 8) and 0xFF) + greenShift).toInt().coerceIn(0, 255)
            val blue = ((pixel and 0xFF) + blueShift).toInt().coerceIn(0, 255)
            pixels[i] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
        }
        output.setPixels(pixels, 0, output.width, 0, 0, output.width, output.height)
        return output
    }

    private fun meanColour(bitmap: Bitmap, x: Int, y: Int, width: Int, height: Int): FloatArray {
        val startX = x.coerceIn(0, bitmap.width - 1)
        val startY = y.coerceIn(0, bitmap.height - 1)
        val sampleWidth = width.coerceAtMost(bitmap.width - startX)
        val sampleHeight = height.coerceAtMost(bitmap.height - startY)
        if (sampleWidth <= 0 || sampleHeight <= 0) return floatArrayOf(128f, 128f, 128f)

        val pixels = IntArray(sampleWidth * sampleHeight)
        bitmap.getPixels(pixels, 0, sampleWidth, startX, startY, sampleWidth, sampleHeight)
        var red = 0L
        var green = 0L
        var blue = 0L
        for (pixel in pixels) {
            red += (pixel shr 16) and 0xFF
            green += (pixel shr 8) and 0xFF
            blue += pixel and 0xFF
        }
        val count = pixels.size.toFloat()
        return floatArrayOf(red / count, green / count, blue / count)
    }

    fun hasSourceFace(): Boolean = sourceFaceBitmap?.isRecycled == false

    fun clearSourceFace() {
        sourceFaceBitmap?.takeIf { !it.isRecycled }?.recycle()
        sourceFaceBitmap = null
        sourceLandmarks = null
        sourceFaceBounds = null
        sourceMouthBitmap?.takeIf { !it.isRecycled }?.recycle()
        sourceMouthBitmap = null
    }

    fun release() {
        clearSourceFace()
        faceDetector.close()
    }

    companion object {
        private const val TAG = "FaceSwapProcessor"

        @Volatile
        private var instance: FaceSwapProcessor? = null

        fun getInstance(context: Context): FaceSwapProcessor {
            return instance ?: synchronized(this) {
                instance ?: FaceSwapProcessor(context.applicationContext).also { instance = it }
            }
        }
    }
}
