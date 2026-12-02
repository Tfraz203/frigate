package ai.frigate.android.detect

import ai.frigate.nvr.Detection
import ai.frigate.nvr.NormRect
import ai.frigate.nvr.ObjectDetector
import ai.frigate.nvr.VideoFrame
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer

/**
 * Optional on-phone detector. Production detection stays on the Hailo-8L.
 * This understands a MobileNet-SSD style model (boxes, classes, scores, count)
 * and refuses anything else instead of inventing boxes.
 */
class TfliteObjectDetector(
    modelFile: File,
    private val labels: List<String>,
) : ObjectDetector {
    override val name: String = "tflite"
    private val interpreter: Interpreter?
    val loaded: Boolean
    val detail: String

    init {
        var opened: Interpreter? = null
        var message = "No detector.tflite in app storage."
        var ok = false
        if (modelFile.isFile) {
            try {
                opened = Interpreter(modelFile)
                message = describe(opened)
                ok = true
            } catch (err: Exception) {
                message = err.message ?: "model failed to load"
            }
        }
        interpreter = opened
        loaded = ok
        detail = message
    }

    override fun detect(frame: VideoFrame, regions: List<NormRect>): List<Detection> {
        val session = interpreter ?: throw IllegalStateException(detail)
        if (session.outputTensorCount < 4) {
            throw IllegalStateException("Expected SSD outputs (boxes, classes, scores, count). ${describe(session)}")
        }
        val count = 10
        val boxes = Array(1) { Array(count) { FloatArray(4) } }
        val classes = Array(1) { FloatArray(count) }
        val scores = Array(1) { FloatArray(count) }
        val num = FloatArray(1)
        val input = ByteBuffer.allocateDirect(frame.width * frame.height)
        frame.gray.forEach { input.put(it) }
        input.rewind()
        session.runForMultipleInputsOutputs(
            arrayOf(input),
            mapOf(0 to boxes, 1 to classes, 2 to scores, 3 to num),
        )
        val found = mutableListOf<Detection>()
        val limit = num[0].toInt().coerceIn(0, count)
        for (i in 0 until limit) {
            val score = scores[0][i]
            if (score < 0.4f) continue
            val classId = classes[0][i].toInt()
            val label = labels.getOrElse(classId) { "object" }
            val box = boxes[0][i]
            found.add(Detection(label, score, NormRect(box[1], box[0], box[3], box[2])))
        }
        return found
    }

    private fun describe(session: Interpreter): String {
        val input = session.getInputTensor(0).shape().contentToString()
        return "Loaded TFLite input $input, ${session.outputTensorCount} outputs. Hailo on the CM5 remains the real detector."
    }
}
