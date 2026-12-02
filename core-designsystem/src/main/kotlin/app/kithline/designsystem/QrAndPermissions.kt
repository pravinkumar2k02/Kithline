package app.kithline.designsystem

import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

private fun qrBitmap(text: String): Bitmap {
    val matrix = QRCodeWriter().encode(
        text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 2, EncodeHintType.CHARACTER_SET to "ISO-8859-1"),
    )
    val pixels = IntArray(matrix.width * matrix.height) { i ->
        if (matrix[i % matrix.width, i / matrix.width]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

/** Always dark on light, whatever the theme, so that cameras can read it. */
@Composable
fun QrImage(text: String, modifier: Modifier = Modifier) {
    val image = remember(text) { qrBitmap(text).asImageBitmap() }
    Image(
        image,
        contentDescription = stringResource(R.string.ds_qr_code),
        filterQuality = FilterQuality.None,
        modifier = modifier.widthIn(max = 280.dp).aspectRatio(1f).background(Color.White).padding(8.dp),
    )
}

/** Returns a function that opens the camera scanner; the camera permission is requested by it. */
@Composable
fun rememberQrScanner(onResult: (String) -> Unit): () -> Unit {
    val current by rememberUpdatedState(onResult)
    val prompt = stringResource(R.string.ds_scan_prompt)
    val launcher = rememberLauncherForActivityResult(ScanContract()) { result -> result.contents?.let { current(it) } }
    return {
        launcher.launch(
            ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt(prompt).setBeepEnabled(false)
                .setOrientationLocked(false),
        )
    }
}

/**
 * Returns a function that runs an action once the permissions are granted, asking only at that
 * moment. [onDenied] is where the screen explains why the permission was needed.
 */
@Composable
fun rememberPermissionGate(onDenied: () -> Unit): (permissions: List<String>, action: () -> Unit) -> Unit {
    val context = LocalContext.current
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var required by rememberSaveable { mutableStateOf(listOf<String>()) }
    val denied by rememberUpdatedState(onDenied)
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        // Optional permissions (such as Bluetooth) may be refused; the listed ones may not.
        val granted = required.all { results[it] == true || ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
        val action = pending
        pending = null
        if (granted) action?.invoke() else denied()
    }
    return { permissions, action ->
        val missing = permissions.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            action()
        } else {
            required = permissions
            pending = action
            launcher.launch(missing.toTypedArray())
        }
    }
}
