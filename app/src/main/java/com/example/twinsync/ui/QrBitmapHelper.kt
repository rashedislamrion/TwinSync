package com.example.twinsync.ui

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * Lazy ZXing wrapper loaded only when QR display or QR scan is opened.
 */
object QrBitmapHelper {
    private val encodeHints = mapOf(
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to 1
    )

    private val decodeHints = mapOf(
        DecodeHintType.TRY_HARDER to java.lang.Boolean.TRUE,
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)
    )

    fun encodeQrBitmap(content: String, sizePx: Int): Bitmap {
        val writer = QRCodeWriter()
        val matrix = writer.encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, encodeHints)
        val w = matrix.width
        val h = matrix.height
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                pixels[rowOff + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    fun decodeFromBitmap(bitmap: Bitmap, reader: QRCodeReader = QRCodeReader()): String? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return decodeSource(RGBLuminanceSource(w, h, pixels), reader)
    }

    fun decodeFromYPlane(
        yPlane: ByteArray,
        width: Int,
        height: Int,
        reader: QRCodeReader = QRCodeReader()
    ): String? {
        if (width <= 0 || height <= 0 || yPlane.size < width * height) return null
        val source = PlanarYUVLuminanceSource(yPlane, width, height, 0, 0, width, height, false)
        return decodeSource(source, reader)
    }

    private fun decodeSource(source: LuminanceSource, reader: QRCodeReader): String? {
        return try {
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            reader.decode(bitmap, decodeHints).text
        } catch (_: Exception) {
            null
        } finally {
            reader.reset()
        }
    }
}
