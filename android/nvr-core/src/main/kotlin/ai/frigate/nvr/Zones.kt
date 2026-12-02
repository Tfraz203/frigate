package ai.frigate.nvr

enum class CrossDirection { IN, OUT }

data class TrackSample(
    val objectId: String,
    val atMs: Long,
    val x: Float,
    val y: Float,
)

fun pointInPolygon(x: Float, y: Float, points: List<NormPoint>): Boolean {
    if (points.size < 3) return false
    var inside = false
    var j = points.lastIndex
    for (i in points.indices) {
        val pi = points[i]
        val pj = points[j]
        val intersect = ((pi.y > y) != (pj.y > y)) &&
            (x < (pj.x - pi.x) * (y - pi.y) / ((pj.y - pi.y).takeIf { it != 0f } ?: 1e-6f) + pi.x)
        if (intersect) inside = !inside
        j = i
    }
    return inside
}

fun zoneContainsBottomCenter(zone: ZonePolygon, box: NormRect): Boolean {
    return pointInPolygon(box.bottomCenterX, box.bottomCenterY, zone.points)
}

fun zonesForBox(zones: List<ZonePolygon>, camera: String, box: NormRect?): List<String> {
    if (box == null) return emptyList()
    return zones.filter { it.camera == camera && zoneContainsBottomCenter(it, box) }.map { it.name }
}

fun friendlyPlace(raw: String): String = raw.replace('_', ' ').trim().ifEmpty { "camera" }

private fun side(wire: Tripwire, x: Float, y: Float): Float {
    return (wire.x2 - wire.x1) * (y - wire.y1) - (wire.y2 - wire.y1) * (x - wire.x1)
}

private fun segmentsIntersect(
    ax: Float, ay: Float, bx: Float, by: Float,
    cx: Float, cy: Float, dx: Float, dy: Float,
): Boolean {
    fun cross(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float): Float {
        return (x2 - x1) * (y3 - y1) - (y2 - y1) * (x3 - x1)
    }
    val d1 = cross(cx, cy, dx, dy, ax, ay)
    val d2 = cross(cx, cy, dx, dy, bx, by)
    val d3 = cross(ax, ay, bx, by, cx, cy)
    val d4 = cross(ax, ay, bx, by, dx, dy)
    return d1 * d2 < 0f && d3 * d4 < 0f
}

fun crossing(wire: Tripwire, x0: Float, y0: Float, x1: Float, y1: Float): CrossDirection? {
    if (!segmentsIntersect(wire.x1, wire.y1, wire.x2, wire.y2, x0, y0, x1, y1)) return null
    val s0 = side(wire, x0, y0)
    val s1 = side(wire, x1, y1)
    return when {
        s0 < 0f && s1 > 0f -> CrossDirection.IN
        s0 > 0f && s1 < 0f -> CrossDirection.OUT
        else -> null
    }
}

data class CrossingTotals(val entered: Int, val exited: Int)

fun countCrossings(wire: Tripwire, samples: List<TrackSample>): CrossingTotals {
    var entered = 0
    var exited = 0
    val grouped = samples.groupBy { it.objectId }
    for (track in grouped.values) {
        val ordered = track.sortedBy { it.atMs }
        for (i in 1 until ordered.size) {
            val a = ordered[i - 1]
            val b = ordered[i]
            when (crossing(wire, a.x, a.y, b.x, b.y)) {
                CrossDirection.IN -> entered++
                CrossDirection.OUT -> exited++
                null -> Unit
            }
        }
    }
    return CrossingTotals(entered, exited)
}

/** True when the track stays inside [zone] for at least [seconds]. */
fun loitered(samples: List<TrackSample>, zone: ZonePolygon, seconds: Long): Boolean {
    if (seconds <= 0 || zone.points.size < 3) return false
    val ordered = samples.sortedBy { it.atMs }
    var runStart: Long? = null
    for (sample in ordered) {
        val inside = pointInPolygon(sample.x, sample.y, zone.points)
        if (inside) {
            val start = runStart ?: sample.atMs
            runStart = start
            if (sample.atMs - start >= seconds * 1000) return true
        } else {
            runStart = null
        }
    }
    return false
}

fun maskExcludes(masks: List<ZonePolygon>, camera: String, box: NormRect): Boolean {
    return masks.any { it.camera == camera && it.name.startsWith("mask:") && zoneContainsBottomCenter(it, box) }
}
