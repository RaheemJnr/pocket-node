package com.rjnr.pocketnode.ui.screens.receive

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/**
 * Machine pin (D-M4-3): the receive QR carries the bare address and nothing else, so no
 * locale-formatted amount can be scanned as another value. Decoded back from the real matrix
 * the screen draws, under a comma-decimal default locale.
 */
class ReceiveQrPayloadTest {

    private val testnetAddress = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqjmpk4"

    @Test
    fun `the payload is the bare address`() {
        assertEquals(testnetAddress, receiveQrPayload(testnetAddress))
    }

    @Test
    fun `the drawn QR decodes to exactly the address in any default locale`() {
        val saved = Locale.getDefault()
        try {
            for (tag in listOf("en-US", "es-ES", "ar-EG")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                val matrix = encodeReceiveQr(receiveQrPayload(testnetAddress))
                val pixels = IntArray(matrix.width * matrix.height) { i ->
                    if (matrix[i % matrix.width, i / matrix.width]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
                }
                val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(matrix.width, matrix.height, pixels)))
                assertEquals(tag, testnetAddress, QRCodeReader().decode(bitmap).text)
            }
        } finally {
            Locale.setDefault(saved)
        }
    }
}
