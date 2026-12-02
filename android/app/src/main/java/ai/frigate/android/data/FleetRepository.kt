package ai.frigate.android.data

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import ai.frigate.android.widget.LatestAlertWidget
import ai.frigate.nvr.AlertRule
import ai.frigate.nvr.CameraDraft
import ai.frigate.nvr.CameraPlan
import ai.frigate.nvr.CustomerSite
import ai.frigate.nvr.DailyRecap
import ai.frigate.nvr.EscalationStep
import ai.frigate.nvr.FleetSnapshot
import ai.frigate.nvr.FrigateNode
import ai.frigate.nvr.ManagedCamera
import ai.frigate.nvr.MirrorStatus
import ai.frigate.nvr.NodeRuntime
import ai.frigate.nvr.Ownership
import ai.frigate.nvr.RecapBuilder
import ai.frigate.nvr.Severity
import ai.frigate.nvr.StoredEvent
import ai.frigate.nvr.ZonePolygon
import ai.frigate.nvr.buildCameraPlan
import ai.frigate.nvr.decodeFleet
import ai.frigate.nvr.encodeFleet
import ai.frigate.nvr.groupEvents
import ai.frigate.nvr.ingestEvents
import ai.frigate.nvr.nodeOnline
import ai.frigate.nvr.overnightWindow
import ai.frigate.nvr.parseFrigateStats
import ai.frigate.nvr.parseMirrorStatus
import ai.frigate.nvr.parseReviews
import ai.frigate.nvr.presetAfterHours
import ai.frigate.nvr.presetStaffQuiet
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

class FleetRepository(private val context: Context) {
    private val file = File(context.filesDir, "fleet.json")
    private val http = OkHttpClient.Builder()
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    private val lock = Any()
    private val zone: ZoneId = ZoneId.systemDefault()

    fun load(): FleetSnapshot = synchronized(lock) {
        if (!file.exists()) {
            val seeded = demoFleet()
            file.writeText(encodeFleet(seeded))
            return seeded
        }
        return try {
            decodeFleet(file.readText())
        } catch (_: Exception) {
            demoFleet()
        }
    }

    fun save(snapshot: FleetSnapshot) = synchronized(lock) {
        file.writeText(encodeFleet(snapshot))
        refreshWidget(snapshot)
    }

    fun update(block: (FleetSnapshot) -> FleetSnapshot): FleetSnapshot = synchronized(lock) {
        val next = block(load())
        file.writeText(encodeFleet(next))
        refreshWidget(next)
        next
    }

    fun poll(current: FleetSnapshot): FleetSnapshot {
        var events = current.events
        val runtimes = current.runtimes.toMutableList()
        val nodes = current.nodes.map { node ->
            if (node.demo) return@map node
            val runtime = fetchNode(node, current)
            val index = runtimes.indexOfFirst { it.nodeId == node.id }
            if (index >= 0) runtimes[index] = runtime else runtimes.add(runtime)
            if (runtime.online) {
                val reviews = try {
                    parseReviews(get("http://${node.host}:${node.httpPort}/api/review?limit=30", node.token), node.id, node.siteId)
                } catch (_: Exception) {
                    emptyList()
                }
                events = ingestEvents(events, reviews, current.rules, current.zones, zone, current.knownSubjects)
            }
            node.copy(online = runtime.online, lastSeenEpochMs = runtime.lastSeenMs ?: node.lastSeenEpochMs)
        }
        val alerts = groupEvents(events).map { grouped ->
            val previous = current.alerts.find { it.id == grouped.id }
            grouped.copy(acknowledged = previous?.acknowledged == true)
        }
        val next = current.copy(nodes = nodes, events = events.takeLast(500), alerts = alerts, runtimes = runtimes)
        save(next)
        return next
    }

    fun buildRecap(nowMs: Long = System.currentTimeMillis()): FleetSnapshot {
        return update { current ->
            val window = overnightWindow(nowMs, zone)
            val recap = RecapBuilder().build(current.events, window.fromMs, window.toMs, createdMs = nowMs)
            val without = current.recaps.filterNot { it.id == recap.id }
            current.copy(recaps = (without + recap).takeLast(14))
        }
    }

    fun postWebhook(url: String, body: String) {
        if (url.isBlank()) return
        val request = Request.Builder()
            .url(url)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).execute().close()
    }

    fun proposeToCompanion(node: FrigateNode, plan: CameraPlan): String {
        val payload = buildString {
            append("{\"yaml\":")
            append(org.json.JSONObject.quote(plan.frigateYaml))
            append(",\"config_data\":")
            append(plan.configDataJson.ifBlank { "{}" })
            append("}")
        }
        val url = "http://${node.host}:${node.companionPort}/api/cameras/proposals"
        val request = Request.Builder()
            .url(url)
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("Companion HTTP ${response.code}: $text")
            return text
        }
    }

    fun probeOnNode(node: FrigateNode, draft: CameraDraft): Pair<ai.frigate.nvr.StreamProbe?, ai.frigate.nvr.StreamProbe?> {
        val urls = ai.frigate.nvr.candidateUrls(draft)
        val mainUrl = urls.getOrNull(0).orEmpty()
        val subUrl = urls.getOrNull(1).orEmpty()
        return probeUrl(node, mainUrl) to probeUrl(node, subUrl)
    }

    private fun probeUrl(node: FrigateNode, url: String): ai.frigate.nvr.StreamProbe? {
        if (url.isBlank()) return null
        return try {
            val payload = org.json.JSONObject().put("url", url).toString()
            val request = Request.Builder()
                .url("http://${node.host}:${node.companionPort}/api/ffprobe")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    return ai.frigate.nvr.StreamProbe(url, false, error = "HTTP ${response.code}")
                }
                parseProbe(url, text)
            }
        } catch (err: Exception) {
            ai.frigate.nvr.StreamProbe(url, false, error = err.message ?: "probe failed")
        }
    }

    private fun fetchNode(node: FrigateNode, current: FleetSnapshot): NodeRuntime {
        val now = System.currentTimeMillis()
        return try {
            val stats = parseFrigateStats(get("http://${node.host}:${node.httpPort}/api/stats", node.token))
            val mirror = try {
                parseMirrorStatus(get("http://${node.host}:${node.companionPort}/api/mirror/status", ""))
            } catch (_: Exception) {
                null
            }
            NodeRuntime(
                nodeId = node.id,
                online = true,
                lastSeenMs = now,
                frigateVersion = stats.version,
                cameraFps = stats.cameras,
                offlineCameras = stats.offlineCameras,
                detectorOk = stats.detectorOk,
                detectorNote = stats.detectorNote,
                storageFreeMb = stats.storageFreeMb,
                storageTotalMb = stats.storageTotalMb,
                mirror = mirror,
            )
        } catch (err: Exception) {
            val previous = current.runtimes.find { it.nodeId == node.id }
            NodeRuntime(
                nodeId = node.id,
                online = nodeOnline(node.lastSeenEpochMs, now),
                lastSeenMs = node.lastSeenEpochMs,
                error = err.message ?: "unreachable",
                mirror = previous?.mirror,
                frigateVersion = previous?.frigateVersion.orEmpty(),
            )
        }
    }

    private fun get(url: String, token: String): String {
        val builder = Request.Builder().url(url)
        if (token.isNotBlank()) builder.header("Authorization", "Bearer $token")
        http.newCall(builder.build()).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) error("HTTP ${response.code} for $url")
            return text
        }
    }

    private fun refreshWidget(snapshot: FleetSnapshot) {
        val text = snapshot.alerts.lastOrNull { !it.acknowledged }?.summary ?: "No alerts yet"
        LatestAlertWidget.saveText(context, text)
        val manager = AppWidgetManager.getInstance(context)
        val ids = manager.getAppWidgetIds(ComponentName(context, LatestAlertWidget::class.java))
        if (ids.isNotEmpty()) {
            val views = android.widget.RemoteViews(context.packageName, ai.frigate.android.R.layout.widget_latest)
            views.setTextViewText(ai.frigate.android.R.id.widget_text, text)
            manager.updateAppWidget(ids, views)
        }
    }
}

private fun parseProbe(url: String, body: String): ai.frigate.nvr.StreamProbe {
    val json = org.json.JSONObject(body)
    val success = json.optBoolean("success")
    return ai.frigate.nvr.StreamProbe(
        url = url,
        success = success,
        videoCodec = json.optString("video_codec").ifBlank { null },
        audioCodec = json.optString("audio_codec").ifBlank { null },
        width = json.optInt("width"),
        height = json.optInt("height"),
        fps = if (json.has("fps") && !json.isNull("fps")) json.optDouble("fps") else null,
        error = json.optString("error").ifBlank { null },
    )
}

private fun demoFleet(): FleetSnapshot {
    val at = Instant.parse("2026-12-01T23:42:00Z").toEpochMilli()
    val oak = CustomerSite("oak", "Oak Street Storage", "Oak Street LLC", demo = true)
    val harbor = CustomerSite("harbor", "Harbor Lot", "Harbor Lot Inc", demo = true)
    val yard = FrigateNode(
        id = "pi-oak-yard",
        siteId = oak.id,
        name = "Yard CM5",
        host = "192.0.2.10",
        cameraName = "yard",
        demo = true,
    )
    val gate = FrigateNode(
        id = "pi-harbor-gate",
        siteId = harbor.id,
        name = "Gate CM5",
        host = "192.0.2.20",
        cameraName = "gate",
        demo = true,
    )
    val event = StoredEvent(
        id = "demo-person",
        nodeId = yard.id,
        siteId = oak.id,
        camera = "yard",
        label = "person",
        place = "back door",
        score = 0.92f,
        zones = listOf("back_door"),
        severity = Severity.URGENT,
        atMs = at,
        summary = "person at back door at 11:42 PM",
        snapshotPath = "/media/frigate/clips/demo.jpg",
    )
    return FleetSnapshot(
        sites = listOf(oak, harbor),
        nodes = listOf(yard, gate),
        rules = listOf(presetAfterHours(), presetStaffQuiet()),
        events = listOf(event),
        alerts = groupEvents(listOf(event)),
        cameras = listOf(
            ManagedCamera(
                id = "cam-yard",
                siteId = oak.id,
                nodeId = yard.id,
                name = "yard",
                ownership = Ownership.CUSTOMER,
                brand = ai.frigate.nvr.CameraBrand.DAHUA,
                compatibility = ai.frigate.nvr.Compatibility.WARN,
                detectPath = ai.frigate.nvr.DetectPath.SUBSTREAM,
                warnings = listOf("Wi-Fi camera. Prefer PoE.", "Confirm the substream is really 640x360."),
                mainUrlRedacted = "rtsp://admin:***@192.0.2.30:554/cam/realmonitor?channel=1&subtype=0",
                detectUrlRedacted = "rtsp://admin:***@192.0.2.30:554/cam/realmonitor?channel=1&subtype=1",
                liveStream = "yard_sub",
            ),
            ManagedCamera(
                id = "cam-gate",
                siteId = harbor.id,
                nodeId = gate.id,
                name = "gate",
                ownership = Ownership.INSTALLED,
                brand = ai.frigate.nvr.CameraBrand.HIKVISION,
                compatibility = ai.frigate.nvr.Compatibility.GOOD,
                detectPath = ai.frigate.nvr.DetectPath.SUBSTREAM,
                liveStream = "gate_sub",
            ),
        ),
        runtimes = listOf(
            NodeRuntime("pi-oak-yard", online = false, error = "Demo node. Replace the host with the CM5.", mirror = MirrorStatus(ok = false, target = "/mnt/nas/oak", lastError = "not checked")),
            NodeRuntime("pi-harbor-gate", online = false, error = "Demo node.", mirror = null),
        ),
        escalation = listOf(EscalationStep("owner", 60), EscalationStep("manager", 300)),
        zones = listOf(
            ZonePolygon(
                "back-door",
                "back door",
                "yard",
                yard.id,
                listOf(
                    ai.frigate.nvr.NormPoint(0.05f, 0.2f),
                    ai.frigate.nvr.NormPoint(0.45f, 0.2f),
                    ai.frigate.nvr.NormPoint(0.45f, 0.95f),
                    ai.frigate.nvr.NormPoint(0.05f, 0.95f),
                ),
            ),
        ),
    )
}

fun cameraFromPlan(draft: CameraDraft, plan: CameraPlan): ManagedCamera {
    return ManagedCamera(
        id = "${draft.nodeId}-${plan.cameraName}",
        siteId = draft.siteId,
        nodeId = draft.nodeId,
        name = plan.cameraName,
        ownership = plan.ownership,
        brand = plan.brand,
        compatibility = plan.compatibility,
        detectPath = plan.detectPath,
        warnings = plan.gotchas.map { it.message },
        mainUrlRedacted = ai.frigate.nvr.redactUrl(plan.mainUrl),
        detectUrlRedacted = ai.frigate.nvr.redactUrl(plan.detectUrl),
        liveStream = plan.liveStream,
        proposalYaml = plan.frigateYaml,
    )
}

fun newRuleId(): String = "rule-${System.currentTimeMillis()}"

fun blankSite(): CustomerSite = CustomerSite("site-${System.currentTimeMillis()}", "", "")

fun blankNode(siteId: String): FrigateNode = FrigateNode(
    id = "node-${System.currentTimeMillis()}",
    siteId = siteId,
    name = "",
    host = "",
)
