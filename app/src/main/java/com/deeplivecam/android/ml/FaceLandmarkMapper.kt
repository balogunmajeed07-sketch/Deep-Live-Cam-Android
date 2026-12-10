package com.deeplivecam.android.ml

import android.graphics.PointF
import android.graphics.RectF
import android.util.Log
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Maps source-face landmarks to target-face landmarks using a similarity
 * transform. All points must use the same coordinate spaces as their bitmaps.
 */
object FaceLandmarkMapper {

    private const val TAG = "FaceLandmarkMapper"
    private const val MIN_EYE_DISTANCE = 1f
    private const val MIN_SCALE = 0.25f
    private const val MAX_SCALE = 4f
    private const val NOSE_CORRECTION = 0.20f
    private const val MOUTH_PADDING = 0.10f

    /**
     * Aligns the eye line (scale, rotation and translation). When both nose
     * landmarks exist, a small residual correction improves lower-face fit
     * without allowing a noisy nose point to destabilize eye alignment.
     */
    fun calculateTransform(
        sourceLandmarks: Map<String, PointF>,
        targetLandmarks: Map<String, PointF>
    ): FaceTransform? {
        val sourceLeftEye = sourceLandmarks["left_eye"] ?: return null
        val sourceRightEye = sourceLandmarks["right_eye"] ?: return null
        val targetLeftEye = targetLandmarks["left_eye"] ?: return null
        val targetRightEye = targetLandmarks["right_eye"] ?: return null

        val sourceEyeDistance = distance(sourceLeftEye, sourceRightEye)
        val targetEyeDistance = distance(targetLeftEye, targetRightEye)
        if (!sourceEyeDistance.isFinite() || !targetEyeDistance.isFinite() ||
            sourceEyeDistance < MIN_EYE_DISTANCE || targetEyeDistance < MIN_EYE_DISTANCE
        ) {
            Log.w(TAG, "Cannot align face: invalid eye distance")
            return null
        }

        val scale = (targetEyeDistance / sourceEyeDistance).coerceIn(MIN_SCALE, MAX_SCALE)
        val rotation = normalizeAngle(
            angle(targetLeftEye, targetRightEye) -
                angle(sourceLeftEye, sourceRightEye)
        )

        val sourceCenter = midpoint(sourceLeftEye, sourceRightEye)
        val targetCenter = midpoint(targetLeftEye, targetRightEye)
        val c = cos(rotation)
        val s = sin(rotation)

        var translateX = targetCenter.x - scale * (c * sourceCenter.x - s * sourceCenter.y)
        var translateY = targetCenter.y - scale * (s * sourceCenter.x + c * sourceCenter.y)

        val sourceNose = sourceLandmarks["nose"]
        val targetNose = targetLandmarks["nose"]
        if (sourceNose != null && targetNose != null) {
            val predictedX = scale * (c * sourceNose.x - s * sourceNose.y) + translateX
            val predictedY = scale * (s * sourceNose.x + c * sourceNose.y) + translateY
            translateX += (targetNose.x - predictedX) * NOSE_CORRECTION
            translateY += (targetNose.y - predictedY) * NOSE_CORRECTION
        }

        if (!translateX.isFinite() || !translateY.isFinite()) return null
        return FaceTransform(scale, rotation, translateX, translateY)
    }

    /**
     * Returns a padded mouth rectangle clipped to the face bounds. If mouth
     * landmarks are missing, uses a conservative lower-face fallback.
     */
    fun getMouthRegion(landmarks: Map<String, PointF>, boundingBox: RectF): RectF? {
        if (boundingBox.isEmpty) return null

        val mouthLeft = landmarks["mouth_left"]
        val mouthRight = landmarks["mouth_right"]
        val mouthBottom = landmarks["mouth_bottom"]
        val padding = boundingBox.width() * MOUTH_PADDING

        val left: Float
        val top: Float
        val right: Float
        val bottom: Float

        if (mouthLeft != null && mouthRight != null) {
            left = min(mouthLeft.x, mouthRight.x) - padding
            right = max(mouthLeft.x, mouthRight.x) + padding
            top = min(mouthLeft.y, mouthRight.y) - padding
            val lowerMouthY = mouthBottom?.y ?: max(mouthLeft.y, mouthRight.y)
            bottom = max(lowerMouthY + padding, top + 1f)
        } else {
            left = boundingBox.left + boundingBox.width() * 0.25f
            right = boundingBox.right - boundingBox.width() * 0.25f
            top = boundingBox.top + boundingBox.height() * 0.60f
            bottom = boundingBox.bottom - boundingBox.height() * 0.08f
        }

        val clippedLeft = left.coerceIn(boundingBox.left, boundingBox.right)
        val clippedTop = top.coerceIn(boundingBox.top, boundingBox.bottom)
        val clippedRight = right.coerceIn(boundingBox.left, boundingBox.right)
        val clippedBottom = bottom.coerceIn(boundingBox.top, boundingBox.bottom)
        if (clippedRight <= clippedLeft || clippedBottom <= clippedTop) return null

        return RectF(clippedLeft, clippedTop, clippedRight, clippedBottom)
    }

    private fun midpoint(a: PointF, b: PointF) =
        PointF((a.x + b.x) / 2f, (a.y + b.y) / 2f)

    private fun distance(a: PointF, b: PointF): Float =
        hypot(b.x - a.x, b.y - a.y)

    private fun angle(a: PointF, b: PointF): Float =
        atan2(b.y - a.y, b.x - a.x)

    private fun normalizeAngle(value: Float): Float {
        var result = value
        val pi = Math.PI.toFloat()
        val twoPi = (2.0 * Math.PI).toFloat()
        while (result > pi) result -= twoPi
        while (result < -pi) result += twoPi
        return result
    }

    data class FaceTransform(
        val scale: Float,
        val rotation: Float,
        val translateX: Float,
        val translateY: Float
    ) {
        override fun toString(): String =
            "FaceTransform(scale=%.3f, rotation=%.2f°, tx=%.1f, ty=%.1f)".format(
                scale, Math.toDegrees(rotation.toDouble()), translateX, translateY
            )
    }
}
