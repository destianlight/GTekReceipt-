package com.gtek.gtekreceipt

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.IOException

data class LoadedImage(
    val bitmap: Bitmap,
    val originalWidth: Int,
    val originalHeight: Int,
    val mimeType: String?,
    val sampleSize: Int,
    val rotation: Int,
) {
    fun describe() =
        "${originalWidth}×${originalHeight} ${mimeType ?: "unknown type"}" +
            (if (sampleSize > 1) ", decoded at 1/$sampleSize = ${bitmap.width}×${bitmap.height}" else "") +
            (if (rotation != 0) ", rotated $rotation°" else "")
}

object Images {
    /** Decodes the picked image, at most [maxSide] px on the long side, upright. */
    fun load(cr: ContentResolver, uri: Uri, maxSide: Int = 3000): LoadedImage {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        (cr.openInputStream(uri) ?: throw IOException("Android could not open the picked file ($uri)."))
            .use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IOException("This file is not an image Android can decode (type: ${bounds.outMimeType ?: cr.getType(uri) ?: "unknown"}).")
        }

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = (cr.openInputStream(uri) ?: throw IOException("Android could not reopen the picked file."))
            .use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IOException("The image could not be decoded (it may be damaged).")

        val rotation = try {
            cr.openInputStream(uri)?.use { ExifInterface(it).rotationDegrees } ?: 0
        } catch (_: Exception) {
            0
        }
        val upright = if (rotation != 0) {
            val m = Matrix().apply { postRotate(rotation.toFloat()) }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
        } else decoded

        return LoadedImage(upright, bounds.outWidth, bounds.outHeight, bounds.outMimeType ?: cr.getType(uri), sample, rotation)
    }
}
