package dev.local.ghostterm.link

import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BarcodeFormat
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.Decoder
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import dev.local.ghostterm.ui.link.invitationScanOptions
import org.junit.Assert.assertEquals
import org.junit.Test

class InvitationScanTest {
    private fun cameraDecoder(): Decoder {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        lateinit var decoder: Decoder
        instrumentation.runOnMainSync {
            val view = DecoratedBarcodeView(context)
            view.initializeFromIntent(invitationScanOptions().createScanIntent(context))
            decoder = view.barcodeView.decoderFactory.createDecoder(emptyMap<com.google.zxing.DecodeHintType, Any>())
        }
        return decoder
    }

    @Test fun readsInvitationsOnBothTerminalThemes() {
        val payload = "ghost1." + "Abcd_123-".repeat(50) + "." + "x".repeat(43)
        val size = 640
        val qr = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)
        val decoder = cameraDecoder()
        for (inverted in listOf(false, true)) {
            val pixels = ByteArray(size * size) {
                if (qr[it % size, it / size] xor inverted) 22 else 232.toByte()
            }
            val frame = PlanarYUVLuminanceSource(pixels, size, size, 0, 0, size, size, false)
            val result = decoder.decode(frame) ?: decoder.decode(frame)
            assertEquals("Inverted = $inverted", payload, result?.text)
        }
    }
}
