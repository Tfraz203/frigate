package ai.frigate.android.phone

import android.annotation.SuppressLint
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import ai.frigate.android.detect.TfliteObjectDetector
import ai.frigate.nvr.FrameDiffMotionDetector
import ai.frigate.nvr.HeuristicObjectDetector
import ai.frigate.nvr.MotionThenDetectPipeline
import ai.frigate.nvr.VideoFrame
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.min

@SuppressLint("UnsafeOptInUsageError")
@Composable
fun PhoneCameraPane(onMotion: (Float, String) -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(lifecycleOwner) {
        val future = ProcessCameraProvider.getInstance(context)
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val listener = Runnable {
            val provider = try {
                future.get()
            } catch (_: Exception) {
                onMotion(0f, "camera provider failed")
                return@Runnable
            }
            val preview = Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider }
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            val model = File(context.filesDir, "detector.tflite")
            val tflite = TfliteObjectDetector(model, listOf("person", "car"))
            val pipeline = MotionThenDetectPipeline(
                FrameDiffMotionDetector(),
                if (tflite.loaded) tflite else HeuristicObjectDetector(),
            )
            var previous: ByteArray? = null
            analysis.setAnalyzer(executor) { image ->
                try {
                    val gray = yPlane(image)
                    val frame = VideoFrame(image.width, image.height, gray, timestampMs = image.imageInfo.timestamp)
                    val result = pipeline.onFrame(previous, frame)
                    previous = gray
                    val label = result.detections.firstOrNull()?.label
                    val note = label ?: result.note.ifBlank { if (tflite.loaded) "tflite idle" else "heuristic" }
                    val fraction = result.motion?.changedFraction ?: 0f
                    mainExecutor.execute { onMotion(fraction, note) }
                } finally {
                    image.close()
                }
            }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (err: Exception) {
                onMotion(0f, err.message ?: "camera bind failed")
            }
        }
        future.addListener(listener, ContextCompat.getMainExecutor(context))
        onDispose {
            if (future.isDone) {
                try {
                    future.get().unbindAll()
                } catch (_: Exception) {
                    // already gone
                }
            }
            executor.shutdown()
        }
    }
    AndroidView(
        factory = { previewView },
        modifier = Modifier.fillMaxWidth().height(240.dp),
    )
}

private fun yPlane(image: ImageProxy): ByteArray {
    val plane = image.planes[0]
    val buffer = plane.buffer
    val width = image.width
    val height = image.height
    val rowStride = plane.rowStride
    val out = ByteArray(width * height)
    buffer.rewind()
    if (rowStride == width) {
        val len = min(buffer.remaining(), out.size)
        buffer.get(out, 0, len)
        return out
    }
    val row = ByteArray(rowStride)
    var offset = 0
    for (y in 0 until height) {
        val len = min(rowStride, buffer.remaining())
        buffer.get(row, 0, len)
        System.arraycopy(row, 0, out, offset, min(width, len))
        offset += width
    }
    return out
}
