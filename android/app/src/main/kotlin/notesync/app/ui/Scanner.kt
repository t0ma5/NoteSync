// Reads a QR code with the camera, inside the app and without Google Play services
package notesync.app.ui

import android.util.Size
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.util.concurrent.Executors
import notesync.app.R

private val Hints = mapOf(DecodeHintType.TRY_HARDER to true)

// brightness: one byte for each pixel, in rows of `stride` bytes. Null when there is no complete code in it.
fun readQrCode(brightness: ByteArray, stride: Int, width: Int, height: Int): String? = try {
    val picture = PlanarYUVLuminanceSource(brightness, stride, height, 0, 0, width, height, false)
    QRCodeReader().decode(BinaryBitmap(HybridBinarizer(picture)), Hints).text
} catch (_: ReaderException) {
    null
}

private fun ImageProxy.readQrCode(): String? {
    val plane = planes[0]
    val brightness = ByteArray(plane.buffer.remaining()).also(plane.buffer::get)
    return readQrCode(brightness, plane.rowStride, width, height)
}

// Needs the permission for the camera. onCode is called once.
@Composable
fun ScanBox(onClose: () -> Unit, onCode: (String) -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val found by rememberUpdatedState(onCode)
    val camera = remember {
        LifecycleCameraController(context).apply {
            setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            // Enough for a long code that doesn't fill the picture
            imageAnalysisResolutionSelector = ResolutionSelector.Builder()
                .setResolutionStrategy(ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build()
            imageAnalysisBackpressureStrategy = ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
        }
    }
    DisposableEffect(owner) {
        val worker = Executors.newSingleThreadExecutor()
        var isDone = false
        camera.setImageAnalysisAnalyzer(worker) { image ->
            val code = image.use { it.readQrCode() }
            if (code != null) {
                ContextCompat.getMainExecutor(context).execute {
                    if (!isDone) {
                        isDone = true
                        found(code)
                    }
                }
            }
        }
        camera.bindToLifecycle(owner)
        onDispose {
            isDone = true
            camera.clearImageAnalysisAnalyzer()
            camera.unbind()
            worker.shutdown()
        }
    }
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).safeDrawingPadding()) {
            Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
                AndroidView(
                    { PreviewView(it).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE; controller = camera } },
                    Modifier.fillMaxSize(),
                    onRelease = { it.controller = null },
                )
            }
            Row(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                Caps(stringResource(R.string.scan_text), Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                LineButton(stringResource(R.string.cancel), onClose)
            }
        }
    }
}
