package ai.frigate.nvr

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant

val fleetJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = true
}

fun encodeFleet(snapshot: FleetSnapshot): String = fleetJson.encodeToString(snapshot)

fun decodeFleet(text: String): FleetSnapshot = fleetJson.decodeFromString(FleetSnapshot.serializer(), text)

fun nodeOnline(lastSeenMs: Long?, nowMs: Long, timeoutMs: Long = 20_000): Boolean {
    return lastSeenMs != null && nowMs - lastSeenMs <= timeoutMs
}

data class ParsedStats(
    val version: String,
    val cameras: Map<String, Double>,
    val offlineCameras: List<String>,
    val detectorOk: Boolean,
    val detectorNote: String,
    val storageFreeMb: Double?,
    val storageTotalMb: Double?,
)

fun parseFrigateStats(body: String): ParsedStats {
    val root = fleetJson.parseToJsonElement(body).jsonObject
    val camerasObj = root["cameras"] as? JsonObject
    val fps = linkedMapOf<String, Double>()
    val offline = mutableListOf<String>()
    camerasObj?.forEach { (name, value) ->
        val obj = value as? JsonObject ?: return@forEach
        val cameraFps = obj.double("camera_fps") ?: 0.0
        fps[name] = cameraFps
        val quality = obj.string("connection_quality")
        if (cameraFps < 0.1 || quality == "unusable") offline.add(name)
    }
    val detectors = root["detectors"] as? JsonObject
    val detectorOk = when {
        detectors == null -> true
        detectors.isEmpty() -> false
        else -> detectors.values.any { (it as? JsonObject)?.get("pid") != null }
    }
    val detectorNote = if (detectorOk) "" else "no detector process reported"
    val service = root["service"] as? JsonObject
    val version = service?.string("version") ?: ""
    var free: Double? = null
    var total: Double? = null
    val storage = service?.get("storage") as? JsonObject
    storage?.forEach { (path, value) ->
        if (path == "/dev/shm") return@forEach
        val obj = value as? JsonObject ?: return@forEach
        val pathFree = obj.double("free")
        val pathTotal = obj.double("total")
        if (pathFree != null && (free == null || path.contains("record"))) {
            free = pathFree
            total = pathTotal
        }
    }
    return ParsedStats(version, fps, offline, detectorOk, detectorNote, free, total)
}

fun parseReviews(body: String, nodeId: String, siteId: String): List<IncomingEvent> {
    val root = fleetJson.parseToJsonElement(body)
    val array = root as? JsonArray ?: return emptyList()
    return array.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val id = obj.string("id") ?: return@mapNotNull null
        val camera = obj.string("camera") ?: "camera"
        val at = parseTimeMs(obj["start_time"]) ?: return@mapNotNull null
        val data = parseDataObject(obj["data"])
        val objects = data?.stringList("objects").orEmpty()
        val sub = data?.stringList("sub_labels")?.firstOrNull()
        val zones = data?.stringList("zones").orEmpty()
        val label = sub ?: objects.firstOrNull() ?: "motion"
        val score = data?.double("score")?.toFloat() ?: data?.double("top_score")?.toFloat() ?: 0f
        IncomingEvent(
            id = "$nodeId:$id",
            nodeId = nodeId,
            siteId = siteId,
            camera = camera,
            label = label,
            subLabel = sub,
            score = score,
            zones = zones,
            atMs = at,
            snapshotPath = obj.string("thumb_path"),
        )
    }
}

fun parseFrigateEventPayload(body: String, nodeId: String, siteId: String): IncomingEvent? {
    val root = fleetJson.parseToJsonElement(body).jsonObject
    val after = (root["after"] as? JsonObject) ?: root
    val id = after.string("id") ?: return null
    val camera = after.string("camera") ?: return null
    val label = after.string("label") ?: "motion"
    val at = parseTimeMs(after["start_time"]) ?: parseTimeMs(after["frame_time"]) ?: return null
    val zones = after.stringList("current_zones")
    val score = after.double("top_score")?.toFloat() ?: 0f
    val box = parseBox(after["box"])
    val sub = after.string("sub_label")
    return IncomingEvent(
        id = "$nodeId:$id",
        nodeId = nodeId,
        siteId = siteId,
        camera = camera,
        label = label,
        subLabel = sub,
        score = score,
        zones = zones,
        box = box,
        atMs = at,
    )
}

fun parseWsEnvelope(body: String): Pair<String, String>? {
    val root = try {
        fleetJson.parseToJsonElement(body).jsonObject
    } catch (_: Exception) {
        return null
    }
    val topic = root.string("topic") ?: return null
    val payload = root["payload"] ?: return topic to ""
    val text = if (payload is JsonPrimitive && payload.isString) payload.content else payload.toString()
    return topic to text
}

fun parseMirrorStatus(body: String): MirrorStatus {
    val root = fleetJson.parseToJsonElement(body).jsonObject
    return MirrorStatus(
        ok = root.bool("ok") ?: false,
        target = root.string("target") ?: "",
        pending = root.double("pending")?.toInt() ?: 0,
        lastError = root.string("last_error"),
        lastSuccessMs = root.double("last_success_epoch_ms")?.toLong(),
        copiedFiles = root.double("copied_files")?.toInt() ?: 0,
    )
}

data class LiveEndpoints(
    val rtsp: String,
    val mseWebSocket: String,
    val webrtcWebSocket: String,
    val recommended: String,
    val note: String,
)

fun liveEndpoints(node: FrigateNode, stream: String, lowBandwidth: Boolean): LiveEndpoints {
    val name = stream.ifBlank { node.cameraName.ifBlank { node.name } }
    val liveName = if (lowBandwidth) "${name}_sub" else name
    val host = node.host
    val rtsp = "rtsp://$host:${node.rtspPort}/$liveName"
    val http = "http://$host:${node.httpPort}"
    val wsBase = http.replaceFirst("http", "ws")
    return LiveEndpoints(
        rtsp = rtsp,
        mseWebSocket = "$wsBase/live/mse/api/ws?src=$liveName",
        webrtcWebSocket = "$wsBase/live/webrtc/api/ws?src=$liveName",
        recommended = "rtsp",
        note = "Android plays the go2rtc RTSP restream (low-res substream when low-bandwidth is on). " +
            "go2rtc MSE is a custom fMP4 WebSocket, and WebRTC needs a peer connection this build does not open.",
    )
}

fun webrtcSignal(type: String, value: String): String {
    return fleetJson.encodeToString(mapOf("type" to type, "value" to value))
}

enum class TransportSupport { PLAYABLE, SCAFFOLDED }

fun transportSupport(name: String): TransportSupport {
    return if (name.equals("rtsp", ignoreCase = true)) TransportSupport.PLAYABLE else TransportSupport.SCAFFOLDED
}

data class HealthFlag(val code: String, val message: String)

fun cameraHealthFlags(
    lastFrameMs: Long?,
    nowMs: Long,
    fps: Double,
    expectedFps: Double,
    freeFraction: Double?,
    changedFraction: Float? = null,
): List<HealthFlag> {
    val flags = mutableListOf<HealthFlag>()
    if (lastFrameMs == null || nowMs - lastFrameMs > 15_000 || fps < 0.1) {
        flags.add(HealthFlag("offline", "Camera looks offline or is not delivering frames."))
    } else if (expectedFps > 0 && fps < expectedFps * 0.6) {
        flags.add(HealthFlag("frame-drop", "Frame rate is well below what the camera was set to."))
    }
    if (freeFraction != null && freeFraction < 0.1) {
        flags.add(HealthFlag("storage-low", "Storage is under 10% free."))
    }
    if (changedFraction != null && changedFraction > 0.9f) {
        flags.add(HealthFlag("tamper", "Almost the whole frame changed. The lens may be covered."))
    }
    return flags
}

fun mergeRuntime(existing: List<NodeRuntime>, update: NodeRuntime): List<NodeRuntime> {
    return existing.filterNot { it.nodeId == update.nodeId } + update
}

private fun JsonObject.string(key: String): String? {
    val value = this[key] as? JsonPrimitive ?: return null
    return value.contentOrNull
}

private fun JsonObject.double(key: String): Double? {
    val value = this[key] as? JsonPrimitive ?: return null
    return value.doubleOrNull
}

private fun JsonObject.bool(key: String): Boolean? {
    val value = this[key] as? JsonPrimitive ?: return null
    return value.booleanOrNull
}

private fun JsonObject.stringList(key: String): List<String> {
    val value = this[key] as? JsonArray ?: return emptyList()
    return value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
}

private fun parseDataObject(element: JsonElement?): JsonObject? {
    return when (element) {
        is JsonObject -> element
        is JsonPrimitive -> try {
            fleetJson.parseToJsonElement(element.content) as? JsonObject
        } catch (_: Exception) {
            null
        }
        else -> null
    }
}

private fun parseTimeMs(element: JsonElement?): Long? {
    val primitive = element as? JsonPrimitive ?: return null
    primitive.doubleOrNull?.let { value ->
        return if (value > 10_000_000_000.0) value.toLong() else (value * 1000.0).toLong()
    }
    val text = primitive.contentOrNull ?: return null
    return try {
        Instant.parse(text).toEpochMilli()
    } catch (_: Exception) {
        null
    }
}

private fun parseBox(element: JsonElement?): NormRect? {
    val array = element as? JsonArray ?: return null
    if (array.size < 4) return null
    val nums = array.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull?.toFloat() }
    if (nums.size < 4) return null
    if (nums.any { it > 1.5f }) return null
    return NormRect(nums[0], nums[1], nums[2], nums[3])
}
