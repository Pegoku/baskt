package nl.baskt.ui.search

import android.graphics.RectF
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Paint
import android.os.SystemClock
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.core.view.doOnLayout
import androidx.camera.core.UseCaseGroup
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import java.util.concurrent.Executors
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class CaptureFeedback(val image: ImageBitmap?, val bounds: RectF)

/** A confirmed scan: the [gtin] products are looked up by, and the code as read ([raw], a [Barcode] FORMAT_ or [FORMAT_GS1_DATABAR]). */
data class ScannedCode(val gtin: String, val raw: String, val format: Int)

/** One code seen in a frame, from ML Kit or ZXing, with its box in the upright image. */
private class FrameCode(val format: Int, val raw: String, val box: RectF)

@androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
@Composable
internal fun ScannerCamera(paused: Boolean, cameraFraction: Float, onScan: (ScannedCode) -> Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE } }
    val currentScan by rememberUpdatedState(onScan)
    val currentCameraFraction by rememberUpdatedState(cameraFraction)
    var camera by remember { mutableStateOf<Camera?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var torch by remember { mutableStateOf(false) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var retry by remember { mutableIntStateOf(0) }
    val gate = remember { BarcodeConfirmation() }
    var capture by remember { mutableStateOf<CaptureFeedback?>(null) }
    val frameProgress = remember { Animatable(0f) }
    val freezeOpacity = remember { Animatable(1f) }
    // The frame moves with the theme's spatial motion and the frozen picture fades with its effects motion.
    val frameSpec = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val fadeSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val colors = MaterialTheme.colorScheme
    val frameShape = MaterialTheme.shapes.medium
    LaunchedEffect(capture, paused, retry) {
        if (paused) { capture = null; return@LaunchedEffect }
        if (capture == null) return@LaunchedEffect
        frameProgress.snapTo(0f)
        freezeOpacity.snapTo(1f)
        // Lock onto the label, briefly hold confirmation, then blend back into live scanning.
        frameProgress.animateTo(1f, frameSpec)
        delay(120)
        coroutineScope {
            launch { freezeOpacity.animateTo(0f, fadeSpec) }
            launch { frameProgress.animateTo(0f, frameSpec) }
        }
        capture = null
    }
    DisposableEffect(lifecycle, paused, retry) {
        var disposed = false
        val executor = Executors.newSingleThreadExecutor()
        val scanner = BarcodeScanning.getClient(BarcodeScannerOptions.Builder().setBarcodeFormats(
            Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E,
            Barcode.FORMAT_CODE_128, Barcode.FORMAT_DATA_MATRIX, Barcode.FORMAT_QR_CODE,
        ).build())
        val dataBar = DataBarReader()
        val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
        // Full HD: a DataBar on a meat label packs its bars tight enough that 720p loses them.
        val analysis = ImageAnalysis.Builder().setResolutionSelector(ResolutionSelector.Builder()
            .setResolutionStrategy(ResolutionStrategy(android.util.Size(1920, 1080), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()).setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        var provider: ProcessCameraProvider? = null
        error = null
        if (!paused) {
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                previewView.doOnLayout {
                    if (!disposed) try {
                        provider = future.get()
                        analysis.setAnalyzer(executor) { proxy ->
                            val media = proxy.image
                            if (media == null) { proxy.close(); return@setAnalyzer }
                            val bufferToSensor = Matrix()
                            val hasSensorTransform = proxy.imageInfo.sensorToBufferTransformMatrix.invert(bufferToSensor)
                            val rotation = proxy.imageInfo.rotationDegrees
                            // ML Kit cannot read GS1 DataBar at all, so zxing-cpp looks at the same frame first.
                            val dataBarRead = runCatching { dataBar.read(proxy) }.getOrNull()
                            scanner.process(InputImage.fromMediaImage(media, rotation))
                                .addOnSuccessListener { mlCodes ->
                                    val codes = mlCodes.mapNotNull { code ->
                                        val raw = code.rawValue ?: return@mapNotNull null
                                        FrameCode(code.format, raw, RectF(code.boundingBox ?: return@mapNotNull null))
                                    } + listOfNotNull(dataBarRead?.let { read ->
                                        val xs = read.points.filterIndexed { i, _ -> i % 2 == 0 }
                                        val ys = read.points.filterIndexed { i, _ -> i % 2 == 1 }
                                        FrameCode(FORMAT_GS1_DATABAR, read.raw, RectF(xs.min(), ys.min(), xs.max(), ys.max()))
                                    })
                                    if (!disposed && error == null && capture == null) {
                                        val sensorToView = previewView.sensorToViewTransform
                                        val bufferToView = if (hasSensorTransform && sensorToView != null) Matrix().apply {
                                            setConcat(sensorToView, bufferToSensor)
                                        } else null
                                        fun previewBounds(code: FrameCode): RectF? {
                                            val box = code.box
                                            val matrix = bufferToView ?: return null
                                            val points = floatArrayOf(box.left, box.top, box.right, box.bottom)
                                            for (i in points.indices step 2) {
                                                val (x, y) = barcodePointInBuffer(points[i], points[i + 1], proxy.width, proxy.height, rotation)
                                                points[i] = x
                                                points[i + 1] = y
                                            }
                                            val bufferBounds = RectF(minOf(points[0], points[2]), minOf(points[1], points[3]), maxOf(points[0], points[2]), maxOf(points[1], points[3]))
                                            matrix.mapRect(bufferBounds)
                                            return bufferBounds
                                        }
                                        // Accept labels up to 65% of the guide's height above and below it.
                                        // Use the exposed camera area, so labels hidden by the panel of scans never scan.
                                        val visibleHeight = previewView.height * currentCameraFraction
                                        val target = RectF(previewView.width * .1f, visibleHeight * (.35f - .3f * .65f), previewView.width * .9f, visibleHeight * (.65f + .3f * .65f))
                                        val inside = codes.mapNotNull { code ->
                                            previewBounds(code)?.takeIf { target.contains(it) }?.let { code to it }
                                        }
                                        // Ambiguous frames (two products in the target) must never choose arbitrarily.
                                        val seen = inside.singleOrNull()?.first
                                        val code = seen?.let { retailCode(it.format, it.raw) }
                                        gate.observe(code, SystemClock.elapsedRealtime())?.let { confirmed ->
                                            if (seen != null && currentScan(ScannedCode(confirmed, seen.raw, seen.format))) {
                                                val bounds = RectF(inside.single().second)
                                                // Freeze the exact analyzed buffer with the same transform as its bounds.
                                                val snapshot = Bitmap.createBitmap(previewView.width, previewView.height, Bitmap.Config.ARGB_8888)
                                                val buffer = proxy.toBitmap()
                                                android.graphics.Canvas(snapshot).drawBitmap(buffer, bufferToView!!, Paint(Paint.FILTER_BITMAP_FLAG))
                                                buffer.recycle()
                                                val padding = 12 * context.resources.displayMetrics.density
                                                bounds.inset(-padding, -padding)
                                                val normalized = RectF(
                                                    (bounds.left / previewView.width).coerceIn(0f, 1f),
                                                    (bounds.top / previewView.height).coerceIn(0f, 1f),
                                                    (bounds.right / previewView.width).coerceIn(0f, 1f),
                                                    (bounds.bottom / previewView.height).coerceIn(0f, 1f),
                                                )
                                                capture = CaptureFeedback(snapshot.asImageBitmap(), normalized)
                                            }
                                        }
                                    }
                                }
                                .addOnFailureListener { if (!disposed) error = "Barcode scanning stopped" }
                                .addOnCompleteListener { proxy.close() }
                        }
                        val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(analysis)
                        previewView.viewPort?.let { group.setViewPort(it) }
                        camera = provider!!.bindToLifecycle(lifecycle, CameraSelector.DEFAULT_BACK_CAMERA, group.build())
                        camera?.cameraControl?.enableTorch(torch)
                        camera?.cameraControl?.setZoomRatio(zoom)
                    } catch (_: Exception) { error = "Camera couldn’t start" }
                }
            }, ContextCompat.getMainExecutor(context))
        }
        onDispose {
            disposed = true
            camera = null
            analysis.clearAnalyzer()
            provider?.unbind(preview, analysis)
            scanner.close()
            executor.shutdown()
        }
    }
    Box(Modifier.fillMaxSize().clipToBounds()) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        Canvas(Modifier.fillMaxSize().pointerInput(camera, capture) {
            detectTapGestures { point ->
                if (capture == null) camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(
                    previewView.meteringPointFactory.createPoint(point.x, point.y),
                ).build())
            }
        }) {
            val feedback = capture
            feedback?.image?.let {
                drawImage(it, dstSize = IntSize(size.width.toInt(), size.height.toInt()), alpha = freezeOpacity.value)
            }
            val progress = if (feedback == null) 0f else frameProgress.value
            val bounds = feedback?.bounds
            fun interpolate(start: Float, end: Float?) = start + ((end ?: start) - start) * progress
            val left = size.width * interpolate(.1f, bounds?.left)
            val top = size.height * interpolate(.35f * cameraFraction, bounds?.top)
            val right = size.width * interpolate(.9f, bounds?.right)
            val bottom = size.height * interpolate(.65f * cameraFraction, bounds?.bottom)
            val width = right - left
            val height = bottom - top
            val radius = CornerRadius(frameShape.topStart.toPx(Size(width, height), this))
            // One continuous mask avoids seams between separate dimming rectangles and
            // covers the corners outside the rounded target during the capture animation.
            val mask = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(Offset.Zero, size))
                addRoundRect(RoundRect(Rect(left, top, right, bottom), radius))
            }
            drawPath(mask, colors.scrim.copy(alpha = .55f))
            drawRoundRect(colors.onSurface, Offset(left, top), Size(width, height), cornerRadius = radius, style = Stroke(2.dp.toPx()))
        }
        // Dims the camera while it is not reading, see-through so the picture behind stays recognisable.
        if (paused || error != null) Surface(color = colors.surfaceContainer.copy(alpha = .9f), modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().fillMaxHeight(cameraFraction).wrapContentSize()) {
                val failure = error
                if (failure != null) nl.baskt.ui.common.EmptyState(title = failure, action = { FilledTonalButton(onClick = { retry++ }) { Text("Try again") } })
                else Text("Paused", style = MaterialTheme.typography.titleMedium)
            }
        }
        Box(Modifier.fillMaxWidth().fillMaxHeight(cameraFraction)) {
            // Light and zoom are switches: the checked look says they are on, the label never changes.
            if (!paused && error == null) Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 64.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (camera?.cameraInfo?.hasFlashUnit() == true) FilledTonalIconToggleButton(checked = torch, enabled = capture == null, onCheckedChange = {
                    torch = it; camera?.cameraControl?.enableTorch(it)
                }) { Icon(Icons.Default.FlashlightOn, contentDescription = "Light") }
                val maxZoom = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f
                if (maxZoom >= 2f) FilledTonalIconToggleButton(checked = zoom == 2f, enabled = capture == null, onCheckedChange = {
                    zoom = if (it) 2f else 1f
                    camera?.cameraControl?.setZoomRatio(zoom)
                }, modifier = Modifier.semantics { contentDescription = "2× zoom" }) { Text("2×", style = MaterialTheme.typography.labelLarge) }
            }
        }
    }
}
