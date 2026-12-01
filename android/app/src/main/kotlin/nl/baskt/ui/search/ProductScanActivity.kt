package nl.baskt.ui.search

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import nl.baskt.ui.theme.BasktTheme

/**
 * One product code, full screen, on baskt's own camera (ML Kit plus ZXing for GS1 DataBar). It replaces Google's
 * code scanner for products, which cannot read the DataBar labels on meat weighed in the store.
 */
class ProductScanActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            ProductScanScreen(onClose = { finish() }) { scan ->
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_RAW, scan.raw).putExtra(EXTRA_FORMAT, scan.format))
                finish()
            }
        }
    }

    /** Opens the scanner; the result is the code as read and its format, or null when the shopper closed it. */
    object Contract : ActivityResultContract<Unit, Pair<String, Int>?>() {
        override fun createIntent(context: Context, input: Unit) = Intent(context, ProductScanActivity::class.java)
        override fun parseResult(resultCode: Int, intent: Intent?): Pair<String, Int>? {
            if (resultCode != Activity.RESULT_OK) return null
            val raw = intent?.getStringExtra(EXTRA_RAW) ?: return null
            return raw to intent.getIntExtra(EXTRA_FORMAT, 0)
        }
    }

    private companion object {
        const val EXTRA_RAW = "raw"
        const val EXTRA_FORMAT = "format"
    }
}

@Composable
private fun ProductScanScreen(onClose: () -> Unit, onScan: (ScannedCode) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    fun allowed() = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(allowed()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) permission.launch(Manifest.permission.CAMERA) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) granted = allowed() }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }
    // The camera is dark whatever the app's theme is, like the other scanners.
    BasktTheme(darkTheme = true) {
        Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize()) {
                if (granted) ScannerCamera(paused = false, cameraFraction = 1f) { scan ->
                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                    onScan(scan)
                    true
                } else Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Allow the camera to scan a barcode", style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center)
                    FilledTonalButton(onClick = { permission.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
                    TextButton(onClick = { context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:${context.packageName}"))) }) { Text("Open settings") }
                }
                Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.Default.Close, contentDescription = "Close scanner") }
                    Text("Scan code", style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}

/** Opens [ProductScanActivity] and hands back the code as read with its format; closing it does nothing. */
@Composable
fun rememberProductScanner(onCode: (raw: String, format: Int) -> Unit): () -> Unit {
    val latest by rememberUpdatedState(onCode)
    val launcher = rememberLauncherForActivityResult(ProductScanActivity.Contract) { result -> result?.let { (raw, format) -> latest(raw, format) } }
    return { launcher.launch(Unit) }
}
