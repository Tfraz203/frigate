package ai.frigate.nvr

data class MotionBox(val rect: NormRect, val changedFraction: Float)

data class MotionResult(
    val motion: Boolean,
    val changedFraction: Float,
    val boxes: List<MotionBox>,
    val activeCells: Int,
)

/**
 * Downsampled frame differencing. A cell is active when enough of its pixels
 * change by more than [pixelThreshold]. Active cells are merged into boxes.
 * This is the same motion-then-detect gate Frigate uses: the detector is only
 * asked to look where something moved.
 */
class FrameDiffMotionDetector(
    val pixelThreshold: Int = 25,
    val minFraction: Float = 0.015f,
    val cellSize: Int = 16,
    val cellActivation: Float = 0.25f,
) {
    fun detect(previous: ByteArray, current: ByteArray, width: Int, height: Int): MotionResult {
        require(width > 0 && height > 0) { "frame size must be positive" }
        require(previous.size == width * height && current.size == width * height) {
            "gray frame must be width*height bytes"
        }
        val cols = (width + cellSize - 1) / cellSize
        val rows = (height + cellSize - 1) / cellSize
        val changed = IntArray(cols * rows)
        val totals = IntArray(cols * rows)
        var changedPixels = 0
        for (y in 0 until height) {
            val row = y * width
            val cy = y / cellSize
            for (x in 0 until width) {
                val delta = Math.abs((current[row + x].toInt() and 0xff) - (previous[row + x].toInt() and 0xff))
                val cell = cy * cols + (x / cellSize)
                totals[cell]++
                if (delta > pixelThreshold) {
                    changedPixels++
                    changed[cell]++
                }
            }
        }
        val active = BooleanArray(cols * rows)
        var activeCount = 0
        for (i in active.indices) {
            if (totals[i] == 0) continue
            if (changed[i].toFloat() / totals[i] >= cellActivation) {
                active[i] = true
                activeCount++
            }
        }
        val fraction = changedPixels.toFloat() / (width * height)
        val boxes = mergeCells(active, cols, rows, width, height)
        return MotionResult(
            motion = fraction >= minFraction && boxes.isNotEmpty(),
            changedFraction = fraction,
            boxes = boxes,
            activeCells = activeCount,
        )
    }

    private fun mergeCells(
        active: BooleanArray,
        cols: Int,
        rows: Int,
        width: Int,
        height: Int,
    ): List<MotionBox> {
        val seen = BooleanArray(active.size)
        val boxes = mutableListOf<MotionBox>()
        val queue = ArrayDeque<Int>()
        for (start in active.indices) {
            if (!active[start] || seen[start]) continue
            queue.clear()
            queue.add(start)
            seen[start] = true
            var minC = cols
            var minR = rows
            var maxC = 0
            var maxR = 0
            var count = 0
            while (queue.isNotEmpty()) {
                val idx = queue.removeFirst()
                val c = idx % cols
                val r = idx / cols
                count++
                if (c < minC) minC = c
                if (r < minR) minR = r
                if (c > maxC) maxC = c
                if (r > maxR) maxR = r
                for (n in intArrayOf(idx - 1, idx + 1, idx - cols, idx + cols)) {
                    if (n < 0 || n >= active.size || seen[n] || !active[n]) continue
                    val nc = n % cols
                    val nr = n / cols
                    if (kotlin.math.abs(nc - c) + kotlin.math.abs(nr - r) != 1) continue
                    seen[n] = true
                    queue.add(n)
                }
            }
            val left = (minC * cellSize).toFloat() / width
            val top = (minR * cellSize).toFloat() / height
            val right = ((maxC + 1) * cellSize).coerceAtMost(width).toFloat() / width
            val bottom = ((maxR + 1) * cellSize).coerceAtMost(height).toFloat() / height
            val rect = NormRect(left, top, right, bottom)
            boxes.add(MotionBox(rect, count.toFloat() / (cols * rows)))
        }
        return boxes
    }
}

data class VideoFrame(
    val width: Int,
    val height: Int,
    val gray: ByteArray,
    val rgb: ByteArray? = null,
    val cameraId: String = "",
    val timestampMs: Long = 0,
)

data class Detection(
    val label: String,
    val score: Float,
    val box: NormRect,
)

/**
 * Object-detection hook. A TFLite / MediaPipe model implements this on the
 * phone; the Hailo detector on each CM5 is the production detector and never
 * goes through this interface.
 */
interface ObjectDetector {
    val name: String
    fun detect(frame: VideoFrame, regions: List<NormRect>): List<Detection>
}

class HeuristicObjectDetector : ObjectDetector {
    override val name: String = "heuristic"

    override fun detect(frame: VideoFrame, regions: List<NormRect>): List<Detection> {
        return regions.mapNotNull { box ->
            val area = box.area
            if (area < 0.002f) return@mapNotNull null
            val label = when {
                box.height > box.width * 1.15f && area > 0.01f -> "person"
                box.width > box.height * 1.3f && box.bottom > 0.35f -> "car"
                area < 0.02f -> "animal"
                else -> "motion"
            }
            Detection(label, 0.4f, box)
        }
    }
}

class RejectingDetector(private val reason: String = "detector offline") : ObjectDetector {
    override val name: String = "offline"
    override fun detect(frame: VideoFrame, regions: List<NormRect>): List<Detection> {
        throw IllegalStateException(reason)
    }
}

data class PipelineFrameResult(
    val motion: MotionResult?,
    val detections: List<Detection>,
    val detectorHealthy: Boolean,
    val storageHealthy: Boolean,
    val note: String = "",
)

/**
 * Motion gate, then the detector, and a recording sink that is allowed to fail
 * without taking alerts down with it.
 */
class MotionThenDetectPipeline(
    val motion: FrameDiffMotionDetector = FrameDiffMotionDetector(),
    val detector: ObjectDetector = HeuristicObjectDetector(),
) {
    var detectorHealthy: Boolean = true
        private set
    var storageHealthy: Boolean = true
        private set

    fun onFrame(
        previous: ByteArray?,
        frame: VideoFrame,
        sink: ((String, ByteArray) -> Unit)? = null,
    ): PipelineFrameResult {
        if (previous == null) {
            return PipelineFrameResult(null, emptyList(), detectorHealthy, storageHealthy, "warming up")
        }
        val motionResult = try {
            motion.detect(previous, frame.gray, frame.width, frame.height)
        } catch (err: IllegalArgumentException) {
            return PipelineFrameResult(null, emptyList(), detectorHealthy, storageHealthy, err.message ?: "bad frame")
        }
        if (!motionResult.motion) {
            return PipelineFrameResult(motionResult, emptyList(), detectorHealthy, storageHealthy)
        }
        val detections = try {
            val found = detector.detect(frame, motionResult.boxes.map { it.rect })
            detectorHealthy = true
            found
        } catch (err: Exception) {
            detectorHealthy = false
            emptyList()
        }
        var storageNote = ""
        if (sink != null && detections.isNotEmpty()) {
            try {
                sink("motion-${frame.timestampMs}.bin", frame.gray)
                storageHealthy = true
            } catch (err: Exception) {
                storageHealthy = false
                storageNote = err.message ?: "storage failed"
            }
        }
        val note = when {
            !detectorHealthy && storageNote.isNotEmpty() -> "detector offline; $storageNote"
            !detectorHealthy -> "detector offline; motion still reported"
            storageNote.isNotEmpty() -> storageNote
            else -> ""
        }
        return PipelineFrameResult(motionResult, detections, detectorHealthy, storageHealthy, note)
    }
}

/**
 * Cells that keep firing with no confirmed object are treated as trees,
 * headlights, or a fan. [observe] returns true when the cell should be ignored.
 */
class HotspotSuppressor(
    val hitsRequired: Int = 5,
    val windowMs: Long = 60_000,
) {
    private val hits = mutableMapOf<String, ArrayDeque<Long>>()

    fun observe(cellKey: String, nowMs: Long, confirmedObject: Boolean): Boolean {
        if (confirmedObject) {
            hits.remove(cellKey)
            return false
        }
        val q = hits.getOrPut(cellKey) { ArrayDeque() }
        q.addLast(nowMs)
        while (q.isNotEmpty() && nowMs - q.first() > windowMs) q.removeFirst()
        return q.size >= hitsRequired
    }
}
