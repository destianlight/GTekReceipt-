package com.gtek.gtekreceipt

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class QrFound(
    val text: String,
    /** Where the QR is in the full image (may be null for some ZXing results). */
    val box: Rect?,
    val method: String,
)

data class QrSearch(val found: QrFound?, val attempts: List<String>, val errors: List<Throwable>)

/**
 * Looks for a QR code the way a person would: the whole image first, then the bottom half
 * (where the NFC-e QR usually is), then overlapping tiles, each enlarged when small.
 * ML Kit is tried first; ZXing is a second opinion when ML Kit sees nothing.
 */
object QrFinder {
    private val scanner by lazy {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        )
    }

    private data class Region(val name: String, val rect: Rect)

    suspend fun find(image: Bitmap): QrSearch = withContext(Dispatchers.Default) {
        val attempts = mutableListOf<String>()
        val errors = mutableListOf<Throwable>()
        val w = image.width
        val h = image.height

        val regions = buildList {
            add(Region("whole image", Rect(0, 0, w, h)))
            add(Region("bottom half", Rect(0, h / 2, w, h)))
            add(Region("top half", Rect(0, 0, w, h / 2)))
            // 3×3 overlapping tiles, each half the width and height.
            for (row in 0..2) for (col in 0..2) {
                val x = col * w / 4
                val y = row * h / 4
                add(Region("tile r${row + 1}c${col + 1}", Rect(x, y, minOf(w, x + w / 2), minOf(h, y + h / 2))))
            }
        }

        // 1) ML Kit
        for (region in regions) {
            val started = System.currentTimeMillis()
            val (crop, scale) = cropAndEnlarge(image, region.rect)
            try {
                val codes = mlkit(crop)
                val ms = System.currentTimeMillis() - started
                val code = codes.firstOrNull { !it.rawValue.isNullOrEmpty() }
                attempts += "ML Kit · ${region.name} (${crop.width}×${crop.height}) → ${codes.size} code(s) · $ms ms"
                if (code != null) {
                    val box = code.boundingBox?.let { mapBack(it, region.rect, scale) }
                    return@withContext QrSearch(QrFound(code.rawValue!!, box, "ML Kit, ${region.name}"), attempts, errors)
                }
            } catch (t: Throwable) {
                errors += t
                attempts += "ML Kit · ${region.name} → ERROR ${t.javaClass.simpleName}: ${t.message}"
            } finally {
                if (crop !== image) crop.recycle()
            }
        }

        // 2) ZXing on the whole image and the bottom half
        for (region in regions.take(2)) {
            val started = System.currentTimeMillis()
            val (crop, scale) = cropAndEnlarge(image, region.rect, maxSide = 2000)
            try {
                val result = zxing(crop)
                val ms = System.currentTimeMillis() - started
                attempts += "ZXing · ${region.name} (${crop.width}×${crop.height}) → ${if (result != null) "found" else "nothing"} · $ms ms"
                if (result != null) {
                    val pts = result.resultPoints?.filterNotNull().orEmpty()
                    val box = if (pts.size >= 3) {
                        val r = Rect(
                            pts.minOf { it.x }.toInt(), pts.minOf { it.y }.toInt(),
                            pts.maxOf { it.x }.toInt(), pts.maxOf { it.y }.toInt(),
                        )
                        // Finder-pattern centres sit inside the code: widen a little.
                        val pad = (maxOf(r.width(), r.height()) * 0.15f).toInt()
                        r.inset(-pad, -pad)
                        mapBack(r, region.rect, scale)
                    } else null
                    return@withContext QrSearch(QrFound(result.text, box, "ZXing, ${region.name}"), attempts, errors)
                }
            } catch (t: Throwable) {
                errors += t
                attempts += "ZXing · ${region.name} → ERROR ${t.javaClass.simpleName}: ${t.message}"
            } finally {
                if (crop !== image) crop.recycle()
            }
        }

        QrSearch(null, attempts, errors)
    }

    /** Crops [rect] and scales it so the long side is between ~1200 px and [maxSide]. Returns the crop and the scale used. */
    private fun cropAndEnlarge(src: Bitmap, rect: Rect, maxSide: Int = 3000): Pair<Bitmap, Float> {
        val full = rect.left == 0 && rect.top == 0 && rect.width() == src.width && rect.height() == src.height
        var crop = if (full) src else Bitmap.createBitmap(src, rect.left, rect.top, rect.width(), rect.height())
        val long = maxOf(crop.width, crop.height)
        val scale = when {
            long < 1200 -> 1200f / long
            long > maxSide -> maxSide.toFloat() / long
            else -> 1f
        }
        if (scale != 1f) {
            val scaled = Bitmap.createScaledBitmap(
                crop, (crop.width * scale).toInt().coerceAtLeast(1), (crop.height * scale).toInt().coerceAtLeast(1), true
            )
            if (crop !== src) crop.recycle()
            crop = scaled
        }
        return crop to scale
    }

    private fun mapBack(box: Rect, region: Rect, scale: Float) = Rect(
        region.left + (box.left / scale).toInt(),
        region.top + (box.top / scale).toInt(),
        region.left + (box.right / scale).toInt(),
        region.top + (box.bottom / scale).toInt(),
    )

    private suspend fun mlkit(bmp: Bitmap): List<Barcode> = suspendCancellableCoroutine { cont ->
        scanner.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { cont.resume(it) }
            .addOnFailureListener { cont.resumeWithException(it) }
    }

    private fun zxing(bmp: Bitmap): com.google.zxing.Result? {
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        val source = RGBLuminanceSource(w, h, pixels)
        val reader = MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.TRY_HARDER to true,
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                )
            )
        }
        for (s in listOf(source, source.invert())) {
            for (binarizer in listOf(HybridBinarizer(s), GlobalHistogramBinarizer(s))) {
                try {
                    return reader.decodeWithState(BinaryBitmap(binarizer))
                } catch (_: ReaderException) {
                    // try the next combination
                } finally {
                    reader.reset()
                }
            }
        }
        return null
    }
}
