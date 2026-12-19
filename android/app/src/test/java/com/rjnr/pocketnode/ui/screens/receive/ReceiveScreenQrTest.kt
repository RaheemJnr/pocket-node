package com.rjnr.pocketnode.ui.screens.receive

import android.app.Application
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.test.core.app.ApplicationProvider
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.ui.screens.home.HomeUiState
import com.rjnr.pocketnode.ui.screens.home.HomeViewModel
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.roundToInt

/**
 * Machine pin (D-M4-3) at the screen: renders the real [ReceiveScreen], draws its window and
 * decodes the pixels of the QR. Whatever the screen hands the encoder, this reads it back, so a
 * screen that encoded the address plus an amount (or a locale-formatted anything) fails here
 * even though [receiveQrPayload] alone would still pass.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, qualifiers = "es-rES-w411dp-h900dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReceiveScreenQrTest {
    private val compose = createAndroidComposeRule<ReceiveQrHostActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val context = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(context.packageManager)
                .addActivityIfNotPresent(ComponentName(context, ReceiveQrHostActivity::class.java))
        }
    }).around(compose)

    private val testnetAddress = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqjmpk4"

    @Test
    fun `the QR the screen draws decodes to exactly the address`() {
        val viewModel = mockk<HomeViewModel>(relaxed = true)
        every { viewModel.uiState } returns MutableStateFlow(
            HomeUiState(address = testnetAddress, currentNetwork = NetworkType.TESTNET),
        )
        compose.setContent { ReceiveScreen(onNavigateBack = {}, viewModel = viewModel) }
        // The screen runs in Spanish, so the description is read from the same resources.
        val qrDescription = compose.activity.getString(R.string.receive_qr_cd)

        // The matrix is drawn off the main thread; wait for the image to replace the spinner.
        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithContentDescription(qrDescription).fetchSemanticsNodes().isNotEmpty()
        }
        val bounds = compose.onNodeWithContentDescription(qrDescription).fetchSemanticsNode().boundsInWindow
        // Draw the real window (captureToImage cannot force a redraw under Robolectric) and cut
        // out the QR node.
        val root = compose.activity.window.decorView
        val window = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(window))
        val bitmap = Bitmap.createBitmap(
            window,
            bounds.left.roundToInt(),
            bounds.top.roundToInt(),
            bounds.width.roundToInt(),
            bounds.height.roundToInt(),
        )
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val decoded = QRCodeReader().decode(
            BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))),
            mapOf(DecodeHintType.TRY_HARDER to true),
        ).text

        assertEquals(testnetAddress, decoded)
    }
}

/** A plain Compose host with the app's real string resources and no Hilt application. */
class ReceiveQrHostActivity : ComponentActivity()
