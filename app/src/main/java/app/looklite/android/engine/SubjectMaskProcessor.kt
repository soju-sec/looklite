package app.looklite.android.engine

import android.graphics.Bitmap
import android.graphics.Color
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Generates a soft-feathered grayscale subject mask on-device using ML Kit Selfie Segmentation.
 * Returns null if no subject is detected or segmentation fails so the shader can fall back
 * to a radial center mask.
 */
object SubjectMaskProcessor {

    private const val MAX_MASK_EDGE = 512

    private val segmenter by lazy {
        val options = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .enableRawSizeMask()
            .build()
        Segmentation.getClient(options)
    }

    suspend fun generateSubjectMask(source: Bitmap): Bitmap? = withContext(Dispatchers.Default) {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return@withContext null

        val scale = min(1f, MAX_MASK_EDGE.toFloat() / max(source.width, source.height).toFloat())
        val targetW = max(1, (source.width * scale).roundToInt())
        val targetH = max(1, (source.height * scale).roundToInt())

        val scaledBitmap = if (scale < 0.999f) {
            Bitmap.createScaledBitmap(source, targetW, targetH, true)
        } else {
            source
        }

        try {
            val inputImage = InputImage.fromBitmap(scaledBitmap, 0)
            val maskResult = suspendCancellableCoroutine<SegmentationMask?> { cont ->
                segmenter.process(inputImage)
                    .addOnSuccessListener { mask ->
                        if (cont.isActive) cont.resume(mask)
                    }
                    .addOnFailureListener {
                        if (cont.isActive) cont.resume(null)
                    }
            } ?: return@withContext null

            val maskW = maskResult.width
            val maskH = maskResult.height
            if (maskW <= 0 || maskH <= 0) return@withContext null

            val buffer = maskResult.buffer
            buffer.rewind()

            val total = maskW * maskH
            val raw = FloatArray(total)
            var maxConf = 0f
            for (i in 0 until total) {
                val conf = buffer.float.coerceIn(0f, 1f)
                raw[i] = conf
                if (conf > maxConf) maxConf = conf
            }

            // If no subject is detected, let shader use radial fallback
            if (maxConf < 0.15f) return@withContext null

            // Fast 2-pass separable box blur (radius = 3) for smooth halo-free edges
            val feathered = boxBlurSeparable(raw, maskW, maskH, radius = 3)
            val pixels = IntArray(total)
            for (i in 0 until total) {
                val v = (feathered[i].coerceIn(0f, 1f) * 255f).roundToInt()
                pixels[i] = Color.argb(255, v, v, v)
            }

            Bitmap.createBitmap(pixels, maskW, maskH, Bitmap.Config.ARGB_8888)
        } catch (_: Throwable) {
            null
        } finally {
            if (scaledBitmap !== source && !scaledBitmap.isRecycled) {
                scaledBitmap.recycle()
            }
        }
    }

    private fun boxBlurSeparable(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val temp = FloatArray(w * h)
        val dst = FloatArray(w * h)

        // Horizontal pass
        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                var sum = 0f
                var count = 0
                val xStart = max(0, x - radius)
                val xEnd = min(w - 1, x + radius)
                for (kx in xStart..xEnd) {
                    sum += src[rowOffset + kx]
                    count++
                }
                temp[rowOffset + x] = sum / count
            }
        }

        // Vertical pass
        for (y in 0 until h) {
            val yStart = max(0, y - radius)
            val yEnd = min(h - 1, y + radius)
            for (x in 0 until w) {
                var sum = 0f
                var count = 0
                for (ky in yStart..yEnd) {
                    sum += temp[ky * w + x]
                    count++
                }
                dst[y * w + x] = sum / count
            }
        }

        return dst
    }
}
