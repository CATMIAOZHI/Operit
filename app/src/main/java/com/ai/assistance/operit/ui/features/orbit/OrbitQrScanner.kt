package com.ai.assistance.operit.ui.features.orbit

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.ai.assistance.operit.R
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Scans a QR code with the camera, full screen. Asks for the camera first; the first code read
 * goes to [onResult] and the scanner closes. Frames are read on the phone and never kept.
 */
@Composable
internal fun OrbitQrScanner(onResult: (String) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var allowed by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val denied = stringResource(R.string.orbit_qr_camera_denied)
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        allowed = ok
        if (!ok) {
            Toast.makeText(context, denied, Toast.LENGTH_LONG).show()
            onDismiss()
        }
    }
    LaunchedEffect(Unit) { if (!allowed) ask.launch(Manifest.permission.CAMERA) }
    if (!allowed) return
    val latestResult by rememberUpdatedState(onResult)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            val lifecycleOwner = LocalLifecycleOwner.current
            val previewView = remember { PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
            AndroidView({ previewView }, Modifier.fillMaxSize())
            DisposableEffect(lifecycleOwner) {
                val executor = Executors.newSingleThreadExecutor()
                val found = AtomicBoolean(false)
                // Off once the scanner closes: a frame still being read then delivers nothing.
                val active = AtomicBoolean(true)
                val main = Handler(Looper.getMainLooper())
                val reader = MultiFormatReader().apply {
                    setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                        DecodeHintType.TRY_HARDER to true))
                }
                val future = ProcessCameraProvider.getInstance(context)
                var provider: ProcessCameraProvider? = null
                var useCases: Array<androidx.camera.core.UseCase> = emptyArray()
                var analysisCase: ImageAnalysis? = null
                future.addListener({
                    if (!active.get()) return@addListener
                    val cameras = runCatching { future.get() }.getOrNull() ?: run {
                        Toast.makeText(context, context.getString(R.string.orbit_qr_camera_failed), Toast.LENGTH_SHORT).show()
                        onDismiss()
                        return@addListener
                    }
                    provider = cameras
                    val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                    analysis.setAnalyzer(executor) { image ->
                        try {
                            if (found.get() || !active.get()) return@setAnalyzer
                            val plane = image.planes[0]
                            val buffer = plane.buffer
                            val data = ByteArray(buffer.remaining()).also { buffer.get(it) }
                            val stride = plane.rowStride
                            // Only the brightness plane is needed; it is enough for a QR code at any angle.
                            val rows = minOf(image.height, data.size / stride.coerceAtLeast(1))
                            if (rows <= 0 || image.width > stride) return@setAnalyzer
                            // Only the middle of the picture, about where the frame on screen is, so a code
                            // elsewhere in view is not taken by mistake.
                            val side = (minOf(image.width, rows) * 0.7f).toInt().coerceAtLeast(1)
                            val left = (image.width - side) / 2
                            val top = (rows - side) / 2
                            val source = PlanarYUVLuminanceSource(data, stride, rows, left, top, side, side, false)
                            val text = runCatching { reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text }.getOrNull()
                            if (text != null && active.get() && found.compareAndSet(false, true)) {
                                main.post { if (active.get()) latestResult(text) }
                            }
                        } finally {
                            reader.reset()
                            image.close()
                        }
                    }
                    analysisCase = analysis
                    useCases = arrayOf(preview, analysis)
                    runCatching {
                        cameras.unbindAll()
                        cameras.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, *useCases)
                    }.onFailure {
                        Toast.makeText(context, context.getString(R.string.orbit_qr_camera_failed), Toast.LENGTH_SHORT).show()
                        onDismiss()
                    }
                }, ContextCompat.getMainExecutor(context))
                onDispose {
                    active.set(false)
                    analysisCase?.clearAnalyzer()
                    provider?.unbind(*useCases)
                    executor.shutdown()
                }
            }
            // The frame to aim at, and how to leave.
            Box(Modifier.align(Alignment.Center).size(240.dp)
                .border(3.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(24.dp)))
            Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 32.dp, start = 24.dp, end = 24.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50)).padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(stringResource(R.string.orbit_qr_aim), color = Color.White, textAlign = TextAlign.Center)
            }
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 32.dp)
                .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(50))) {
                Text(stringResource(R.string.cancel), color = Color.White)
            }
        }
    }
}
