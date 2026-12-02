package ai.frigate.nvr

import kotlinx.serialization.Serializable

@Serializable
enum class Severity { INFO, NOTICE, URGENT }

@Serializable
enum class Weekday { MON, TUE, WED, THU, FRI, SAT, SUN }

@Serializable
enum class RuleEffect { ALLOW, SUPPRESS }

@Serializable
enum class Ownership { CUSTOMER, INSTALLED }

@Serializable
enum class CameraBrand {
    DAHUA,
    HIKVISION,
    UBIQUITI,
    REOLINK,
    AXIS,
    TPLINK,
    FOSCAM,
    OTHER,
}

@Serializable
enum class ReolinkProtocol { HTTP_FLV, RTSP, UNKNOWN }

@Serializable
enum class LinkType { WIRED, WIFI }

@Serializable
enum class DetectPath { SUBSTREAM, MAIN_DOWNSCALED, TRANSCODE }

@Serializable
enum class Compatibility { GOOD, WARN, BLOCKED }

@Serializable
enum class GotchaSeverity { INFO, WARNING, ERROR }

@Serializable
enum class RecordingHealth { OK, DEGRADED, UNKNOWN }

@Serializable
data class NormPoint(val x: Float, val y: Float)

@Serializable
data class NormRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val bottomCenterX: Float get() = (left + right) / 2f
    val bottomCenterY: Float get() = bottom
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val area: Float get() = width * height
}

@Serializable
data class ZonePolygon(
    val id: String,
    val name: String,
    val camera: String,
    val nodeId: String = "",
    val points: List<NormPoint> = emptyList(),
)

@Serializable
data class Tripwire(
    val id: String,
    val name: String,
    val camera: String,
    val nodeId: String = "",
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
)

@Serializable
data class ScheduleWindow(
    val days: List<Weekday>,
    val startMinute: Int,
    val endMinute: Int,
)

@Serializable
data class AlertRule(
    val id: String,
    val name: String,
    val effect: RuleEffect,
    val window: ScheduleWindow? = null,
    val zoneNames: List<String> = emptyList(),
    val labels: List<String> = emptyList(),
    val minScore: Float = 0f,
    val severityOverride: Severity? = null,
)

@Serializable
data class CustomerSite(
    val id: String,
    val name: String,
    val customerName: String,
    val demo: Boolean = false,
)

@Serializable
data class FrigateNode(
    val id: String,
    val siteId: String,
    val name: String,
    val host: String,
    val httpPort: Int = 5000,
    val rtspPort: Int = 8554,
    val companionPort: Int = 8787,
    val mqttHost: String = "",
    val mqttPort: Int = 1883,
    val mqttPrefix: String = "frigate",
    val token: String = "",
    val cameraName: String = "",
    val lastSeenEpochMs: Long? = null,
    val online: Boolean = false,
    val demo: Boolean = false,
)

@Serializable
data class IncomingEvent(
    val id: String,
    val nodeId: String,
    val siteId: String = "",
    val camera: String,
    val label: String,
    val subLabel: String? = null,
    val score: Float = 0f,
    val zones: List<String> = emptyList(),
    val box: NormRect? = null,
    val atMs: Long,
    val snapshotPath: String? = null,
)

@Serializable
data class StoredEvent(
    val id: String,
    val nodeId: String,
    val siteId: String,
    val camera: String,
    val label: String,
    val place: String,
    val score: Float,
    val zones: List<String> = emptyList(),
    val severity: Severity,
    val atMs: Long,
    val summary: String,
    val snapshotPath: String? = null,
    val allowed: Boolean = true,
    val suppressReason: String = "",
)

@Serializable
data class GroupedAlert(
    val id: String,
    val nodeId: String,
    val siteId: String,
    val camera: String,
    val label: String,
    val place: String,
    val severity: Severity,
    val summary: String,
    val count: Int,
    val startMs: Long,
    val endMs: Long,
    val snapshotPath: String? = null,
    val eventIds: List<String> = emptyList(),
    val acknowledged: Boolean = false,
)

@Serializable
data class EscalationStep(
    val contact: String,
    val afterSeconds: Long,
)

@Serializable
data class MirrorStatus(
    val ok: Boolean,
    val target: String = "",
    val pending: Int = 0,
    val lastError: String? = null,
    val lastSuccessMs: Long? = null,
    val copiedFiles: Int = 0,
)

@Serializable
data class NodeRuntime(
    val nodeId: String,
    val online: Boolean = false,
    val lastSeenMs: Long? = null,
    val frigateVersion: String = "",
    val cameraFps: Map<String, Double> = emptyMap(),
    val offlineCameras: List<String> = emptyList(),
    val detectorOk: Boolean = true,
    val detectorNote: String = "",
    val storageFreeMb: Double? = null,
    val storageTotalMb: Double? = null,
    val mirror: MirrorStatus? = null,
    val error: String = "",
)

@Serializable
data class ManagedCamera(
    val id: String,
    val siteId: String,
    val nodeId: String,
    val name: String,
    val ownership: Ownership,
    val brand: CameraBrand,
    val compatibility: Compatibility,
    val detectPath: DetectPath,
    val warnings: List<String> = emptyList(),
    val mainUrlRedacted: String = "",
    val detectUrlRedacted: String = "",
    val liveStream: String = "",
    val proposalYaml: String = "",
    val mapX: Float? = null,
    val mapY: Float? = null,
    val fovDegrees: Float? = null,
)

@Serializable
data class RecapHighlight(
    val eventId: String,
    val summary: String,
    val snapshotPath: String? = null,
    val atMs: Long,
    val severity: Severity,
)

@Serializable
data class DailyRecap(
    val id: String,
    val fromMs: Long,
    val toMs: Long,
    val headline: String,
    val countsByLabel: Map<String, Int> = emptyMap(),
    val highlights: List<RecapHighlight> = emptyList(),
    val urgentCount: Int = 0,
    val createdMs: Long = 0,
)

@Serializable
data class RetentionRule(
    val label: String? = null,
    val days: Int,
)

@Serializable
data class AuditEntry(
    val atMs: Long,
    val actor: String,
    val action: String,
    val cameraId: String = "",
)

@Serializable
data class FleetSnapshot(
    val sites: List<CustomerSite> = emptyList(),
    val nodes: List<FrigateNode> = emptyList(),
    val rules: List<AlertRule> = emptyList(),
    val zones: List<ZonePolygon> = emptyList(),
    val tripwires: List<Tripwire> = emptyList(),
    val events: List<StoredEvent> = emptyList(),
    val alerts: List<GroupedAlert> = emptyList(),
    val cameras: List<ManagedCamera> = emptyList(),
    val recaps: List<DailyRecap> = emptyList(),
    val runtimes: List<NodeRuntime> = emptyList(),
    val audit: List<AuditEntry> = emptyList(),
    val knownSubjects: List<String> = emptyList(),
    val escalation: List<EscalationStep> = emptyList(),
    val retention: List<RetentionRule> = listOf(
        RetentionRule("person", 30),
        RetentionRule("car", 7),
        RetentionRule(null, 1),
    ),
    val webhookUrl: String = "",
    val lowBandwidth: Boolean = true,
    val lineInCounts: Map<String, Int> = emptyMap(),
    val lineOutCounts: Map<String, Int> = emptyMap(),
)

@Serializable
data class Gotcha(
    val code: String,
    val severity: GotchaSeverity,
    val message: String,
)

@Serializable
data class StreamProbe(
    val url: String,
    val success: Boolean,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Double? = null,
    val error: String? = null,
)

@Serializable
data class CameraDraft(
    val cameraName: String,
    val ownership: Ownership,
    val brand: CameraBrand,
    val host: String,
    val username: String = "",
    val password: String = "",
    val link: LinkType = LinkType.WIRED,
    val reolinkProtocol: ReolinkProtocol = ReolinkProtocol.UNKNOWN,
    val onvifPort: Int = 80,
    val separateOnvifAccount: Boolean = false,
    val customMainUrl: String = "",
    val customSubUrl: String = "",
    val siteId: String = "",
    val nodeId: String = "",
)

@Serializable
data class CameraPlan(
    val cameraName: String,
    val ownership: Ownership,
    val brand: CameraBrand,
    val mainUrl: String,
    val detectUrl: String,
    val detectPath: DetectPath,
    val detectWidth: Int,
    val detectHeight: Int,
    val detectFps: Int,
    val liveStream: String,
    val recordCodec: String,
    val detectCodec: String,
    val hwaccelArgs: String? = null,
    val compatibility: Compatibility,
    val gotchas: List<Gotcha> = emptyList(),
    val frigateYaml: String = "",
    val configDataJson: String = "",
)
