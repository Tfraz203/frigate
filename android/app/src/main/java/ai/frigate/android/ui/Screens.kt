package ai.frigate.android.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import ai.frigate.android.live.RtspPreview
import ai.frigate.android.monitor.MonitorService
import ai.frigate.android.phone.PhoneCameraPane
import ai.frigate.nvr.CameraBrand
import ai.frigate.nvr.Compatibility
import ai.frigate.nvr.CustomerSite
import ai.frigate.nvr.LinkType
import ai.frigate.nvr.NodeRuntime
import ai.frigate.nvr.OnboardingStep
import ai.frigate.nvr.Ownership
import ai.frigate.nvr.RecordingHealth
import ai.frigate.nvr.ReolinkProtocol
import ai.frigate.nvr.brandLabel
import ai.frigate.nvr.liveEndpoints
import ai.frigate.nvr.ownershipLabel
import ai.frigate.nvr.searchEvents
import ai.frigate.nvr.siteRecordingHealth
import java.text.DateFormat
import java.util.Date

@Composable
fun SitesScreen(model: FleetViewModel, onOpen: (String) -> Unit, onAdd: () -> Unit) {
    var siteName by remember { mutableStateOf("") }
    var customer by remember { mutableStateOf("") }
    Page {
        Text("Customer sites", style = MaterialTheme.typography.headlineSmall)
        Text("Each site is a customer. Each node is one CM5 + Hailo-8L running Frigate for one camera.")
        if (model.banner.isNotBlank()) Text(model.banner, color = MaterialTheme.colorScheme.primary)
        model.fleet.sites.forEach { site ->
            SiteCard(site, model) { onOpen(site.id) }
        }
        OutlinedTextField(siteName, { siteName = it }, label = { Text("New site") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(customer, { customer = it }, label = { Text("Customer") }, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { model.addSite(siteName, customer); siteName = ""; customer = "" }) { Text("Add site") }
            Button(onClick = onAdd) { Text("Add CM5") }
            Button(onClick = { model.refresh() }) { Text(if (model.busy) "Polling" else "Refresh") }
        }
    }
}

@Composable
private fun SiteCard(site: CustomerSite, model: FleetViewModel, onOpen: () -> Unit) {
    val nodes = model.fleet.nodes.filter { it.siteId == site.id }
    val runtimes = nodes.map { node -> model.fleet.runtimes.find { it.nodeId == node.id } }
    val online = nodes.count { node ->
        val runtime = runtimes.find { it?.nodeId == node.id }
        runtime?.online == true || node.online
    }
    val recording = siteRecordingHealth(runtimes.map { it?.mirror })
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column(Modifier.padding(12.dp)) {
            Text(site.name, style = MaterialTheme.typography.titleMedium)
            Text(site.customerName + if (site.demo) " · sample" else "")
            Text("$online / ${nodes.size} Pis online · second copy $recording")
        }
    }
}

@Composable
fun SiteDetailScreen(model: FleetViewModel, siteId: String) {
    val site = model.fleet.sites.find { it.id == siteId }
    val nodes = model.fleet.nodes.filter { it.siteId == siteId }
    val cameras = model.fleet.cameras.filter { it.siteId == siteId }
    Page {
        Text(site?.name ?: "Site", style = MaterialTheme.typography.headlineSmall)
        Text("Second-location recording ${siteRecordingHealth(nodes.map { node -> model.fleet.runtimes.find { it.nodeId == node.id }?.mirror })}")
        nodes.forEach { node ->
            val runtime = model.fleet.runtimes.find { it.nodeId == node.id }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(node.name + if (node.online || runtime?.online == true) " · online" else " · offline")
                    Text("${node.host}:${node.httpPort}  camera ${node.cameraName}")
                    Text(runtimeLine(runtime))
                    if (!node.demo) {
                        Button(onClick = { model.removeNode(node.id) }) { Text("Remove") }
                    }
                }
            }
        }
        Text("Cameras", style = MaterialTheme.typography.titleMedium)
        if (cameras.isEmpty()) Text("No cameras saved for this site yet.")
        cameras.forEach { camera ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("${camera.name} · ${ownershipLabel(camera.ownership)}")
                    Text("${brandLabel(camera.brand)} · ${camera.compatibility} · detect ${camera.detectPath}")
                    if (camera.warnings.isNotEmpty()) Text(camera.warnings.first())
                }
            }
        }
    }
}

private fun runtimeLine(runtime: NodeRuntime?): String {
    if (runtime == null) return "No health sample yet."
    val mirror = runtime.mirror
    val copy = when {
        mirror == null -> "second copy unknown (companion not reporting)"
        mirror.ok -> "second copy ok → ${mirror.target}"
        else -> "second copy degraded: ${mirror.lastError ?: "check the Pi"}"
    }
    val seen = runtime.lastSeenMs?.let { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it)) } ?: "never"
    return "last seen $seen · ${runtime.error.ifBlank { runtime.frigateVersion.ifBlank { "Frigate" } }} · $copy"
}

@Composable
fun AlertsScreen(model: FleetViewModel) {
    var query by remember { mutableStateOf("") }
    val alerts = model.fleet.alerts.sortedByDescending { it.endMs }
    Page {
        Text("Alerts", style = MaterialTheme.typography.headlineSmall)
        Text("One notification per visit. Schedule and zone rules decide what is allowed through.")
        alerts.forEach { alert ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(alert.summary, style = MaterialTheme.typography.titleMedium)
                    Text("${alert.severity} · ${alert.count} event(s) · ${alert.camera}")
                    alert.snapshotPath?.let { Text("Snapshot $it") }
                    if (!alert.acknowledged) Button(onClick = { model.ack(alert.id) }) { Text("Dismiss") }
                }
            }
        }
        if (alerts.isEmpty()) Text("No grouped alerts yet.")
        OutlinedTextField(query, { query = it }, label = { Text("Search saved events") }, modifier = Modifier.fillMaxWidth())
        searchEvents(model.fleet.events, query).takeLast(8).forEach { Text(it.summary) }
    }
}

@Composable
fun LiveScreen(model: FleetViewModel, onPhone: () -> Unit) {
    val nodes = model.fleet.nodes
    var index by remember { mutableIntStateOf(0) }
    val node = nodes.getOrNull(index.coerceIn(0, (nodes.size - 1).coerceAtLeast(0)))
    Page {
        Text("Live", style = MaterialTheme.typography.headlineSmall)
        Text("Low-bandwidth uses the go2rtc substream. RTSP is what this phone plays. MSE and WebRTC URLs are built and left unwired.")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(model.fleet.lowBandwidth, onClick = { model.setLowBandwidth(!model.fleet.lowBandwidth) }, label = { Text("Substream") })
            Button(onClick = onPhone) { Text("This phone") }
        }
        if (node == null) {
            Text("Add a CM5 first.")
        } else {
            Text(node.name)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (nodes.isNotEmpty()) index = (index + nodes.size - 1) % nodes.size }) { Text("Prev") }
                Button(onClick = { if (nodes.isNotEmpty()) index = (index + 1) % nodes.size }) { Text("Next") }
            }
            val live = liveEndpoints(node, node.cameraName, model.fleet.lowBandwidth)
            Text(live.note)
            Text(live.rtsp)
            if (!node.demo) {
                RtspPreview(live.rtsp, Modifier.fillMaxWidth().height(220.dp))
            } else {
                Text("Sample node. Live playback starts when the host is a real Pi.")
            }
            Text("MSE ${live.mseWebSocket}")
            Text("WebRTC ${live.webrtcWebSocket}")
        }
    }
}

@Composable
fun RecapScreen(model: FleetViewModel) {
    Page {
        Text("Overnight recap", style = MaterialTheme.typography.headlineSmall)
        Text("WorkManager also builds this once a day. The button builds the last finished 8pm–8am window now.")
        Button(onClick = { model.buildRecap() }) { Text("Build recap") }
        model.fleet.recaps.asReversed().forEach { recap ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(recap.headline, style = MaterialTheme.typography.titleMedium)
                    recap.highlights.forEach { highlight ->
                        Text(highlight.summary)
                        highlight.snapshotPath?.let { Text(it) }
                    }
                }
            }
        }
    }
}

@Composable
fun CamerasScreen(model: FleetViewModel, onWizard: () -> Unit, onRules: () -> Unit, onSettings: () -> Unit) {
    Page {
        Text("Cameras", style = MaterialTheme.typography.headlineSmall)
        Text("Existing means the customer already owned it. New means we installed it.")
        Button(onClick = onWizard) { Text("Connect a camera") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onRules) { Text("Rules") }
            Button(onClick = onSettings) { Text("Settings") }
        }
        model.fleet.cameras.forEach { camera ->
            val site = model.fleet.sites.find { it.id == camera.siteId }?.name ?: camera.siteId
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("${camera.name} · $site")
                    Text("${ownershipLabel(camera.ownership)} · ${camera.compatibility}")
                    Text(camera.mainUrlRedacted)
                }
            }
        }
    }
}

@Composable
fun RulesScreen(model: FleetViewModel) {
    Page {
        Text("Schedule and zones", style = MaterialTheme.typography.headlineSmall)
        model.fleet.rules.forEach { rule ->
            Text("${rule.name}: ${model.ruleSummary(rule)}")
        }
        Button(onClick = { model.addWeekendRule() }) { Text("Add weekend rule") }
        OutlinedTextField(model.zoneName, { model.renameZone(it) }, label = { Text("Zone name") }, modifier = Modifier.fillMaxWidth())
        Text("Tap the pad to draw a zone. Coordinates are 0–1, same as Frigate, and the bottom-center of a box is what counts.")
        Box(
            Modifier
                .fillMaxWidth()
                .height(200.dp)
                .background(Color(0xFF1E2740))
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        model.tapZone(offset.x / size.width, offset.y / size.height)
                    }
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val path = Path()
                model.zonePoints.forEachIndexed { index, point ->
                    val x = point.x * size.width
                    val y = point.y * size.height
                    if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    drawCircle(Color(0xFF6EA8FE), 8f, Offset(x, y))
                }
                if (model.zonePoints.size >= 2) drawPath(path, Color(0xFF4CD39B))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { model.addZone(model.fleet.nodes.firstOrNull()?.cameraName ?: "yard", model.fleet.nodes.firstOrNull()?.id.orEmpty()) }) {
                Text("Save zone")
            }
            Button(onClick = { model.clearZonePoints() }) { Text("Clear") }
        }
        model.fleet.zones.forEach { zone -> Text("${zone.name} on ${zone.camera} (${zone.points.size} points)") }
    }
}

@Composable
fun AddNodeScreen(model: FleetViewModel) {
    var siteId by remember { mutableStateOf(model.fleet.sites.firstOrNull { !it.demo }?.id ?: model.fleet.sites.firstOrNull()?.id.orEmpty()) }
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var camera by remember { mutableStateOf("") }
    Page {
        Text("Add a CM5", style = MaterialTheme.typography.headlineSmall)
        Text("Type the Pi's address, or pick one found by mDNS (_frigate-node._tcp).")
        model.fleet.sites.forEach { site ->
            FilterChip(siteId == site.id, onClick = { siteId = site.id }, label = { Text(site.name) })
        }
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(host, { host = it }, label = { Text("Host or IP") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(camera, { camera = it }, label = { Text("Camera name on that Frigate") }, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(token, { token = it }, label = { Text("Frigate token (optional)") }, modifier = Modifier.fillMaxWidth())
        DiscoveryList { found ->
            host = found.host
            if (name.isBlank()) name = found.name
        }
        Button(onClick = { model.addNode(siteId, name, host, 5000, 8554, 8787, token, camera) }) { Text("Save node") }
    }
}

@Composable
fun SettingsScreen(model: FleetViewModel) {
    val context = LocalContext.current
    var webhook by remember { mutableStateOf(model.fleet.webhookUrl) }
    var known by remember { mutableStateOf(model.fleet.knownSubjects.joinToString(", ")) }
    Page {
        Text("Settings", style = MaterialTheme.typography.headlineSmall)
        OutlinedTextField(webhook, { webhook = it }, label = { Text("Webhook URL") }, modifier = Modifier.fillMaxWidth())
        Button(onClick = { model.setWebhook(webhook) }) { Text("Save webhook") }
        Button(onClick = { model.sendTestWebhook() }) { Text("Send latest alert") }
        OutlinedTextField(known, { known = it }, label = { Text("Known people, comma separated") }, modifier = Modifier.fillMaxWidth())
        Button(onClick = { model.setKnown(known) }) { Text("Save names") }
        Text("Names on this list are not alerted. This is a suppress list, not face recognition.")
        Button(onClick = { MonitorService.start(context) }) { Text("Watch nodes in background") }
        Button(onClick = { MonitorService.stop(context) }) { Text("Stop watching") }
        Text(model.banner)
        Text("Recording to a second location runs on each Pi (android-server). This phone shows whether that copy is healthy.")
    }
}

@Composable
fun PhoneCameraScreen() {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    var motion by remember { mutableStateOf("Camera idle") }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    Page {
        Text("On-device camera", style = MaterialTheme.typography.headlineSmall)
        Text("Optional. The CM5 + Hailo does detection for installed cameras. This path is frame differencing on the phone, then the heuristic or TFLite hook.")
        if (!granted) {
            Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
        } else {
            PhoneCameraPane { fraction, note -> motion = "changed ${(fraction * 100).toInt()}% · $note" }
            Text(motion)
        }
    }
}

@Composable
fun WizardScreen(model: FleetViewModel) {
    val draft = model.draft
    Page {
        Text("Connect a camera", style = MaterialTheme.typography.headlineSmall)
        Text("Step ${model.step.name.lowercase().replace('_', ' ')}")
        when (model.step) {
            OnboardingStep.SITE_AND_NODE -> {
                Text("Which customer, and which CM5 will run Frigate for this camera?")
                model.fleet.sites.forEach { site ->
                    FilterChip(draft.siteId == site.id, onClick = { model.updateDraft(draft.copy(siteId = site.id)) }, label = { Text(site.name) })
                }
                model.fleet.nodes.filter { it.siteId == draft.siteId }.forEach { node ->
                    FilterChip(draft.nodeId == node.id, onClick = { model.updateDraft(draft.copy(nodeId = node.id, siteId = node.siteId)) }, label = { Text(node.name) })
                }
            }
            OnboardingStep.OWNERSHIP -> {
                FilterChip(draft.ownership == Ownership.CUSTOMER, onClick = { model.updateDraft(draft.copy(ownership = Ownership.CUSTOMER)) }, label = { Text("Existing camera") })
                FilterChip(draft.ownership == Ownership.INSTALLED, onClick = { model.updateDraft(draft.copy(ownership = Ownership.INSTALLED)) }, label = { Text("New, we installed it") })
            }
            OnboardingStep.LINK -> {
                Text("Wi-Fi cameras work, but PoE is what you want on a job site.")
                FilterChip(draft.link == LinkType.WIRED, onClick = { model.updateDraft(draft.copy(link = LinkType.WIRED)) }, label = { Text("Wired / PoE") })
                FilterChip(draft.link == LinkType.WIFI, onClick = { model.updateDraft(draft.copy(link = LinkType.WIFI)) }, label = { Text("Wi-Fi") })
            }
            OnboardingStep.BRAND -> {
                CameraBrand.entries.forEach { brand ->
                    FilterChip(draft.brand == brand, onClick = { model.updateDraft(draft.copy(brand = brand)) }, label = { Text(brandLabel(brand)) })
                }
            }
            OnboardingStep.CREDENTIALS -> {
                var host by remember { mutableStateOf(draft.host) }
                var user by remember { mutableStateOf(draft.username) }
                var pass by remember { mutableStateOf(draft.password) }
                var custom by remember { mutableStateOf(draft.customMainUrl) }
                OutlinedTextField(host, { host = it; model.updateDraft(draft.copy(host = it)) }, label = { Text("Camera IP") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(user, { user = it; model.updateDraft(draft.copy(username = it)) }, label = { Text("User") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(pass, { pass = it; model.updateDraft(draft.copy(password = it)) }, label = { Text("Password") }, modifier = Modifier.fillMaxWidth())
                if (draft.brand == CameraBrand.REOLINK) {
                    FilterChip(draft.reolinkProtocol != ReolinkProtocol.RTSP, onClick = { model.updateDraft(draft.copy(reolinkProtocol = ReolinkProtocol.HTTP_FLV)) }, label = { Text("HTTP-FLV") })
                    FilterChip(draft.reolinkProtocol == ReolinkProtocol.RTSP, onClick = { model.updateDraft(draft.copy(reolinkProtocol = ReolinkProtocol.RTSP)) }, label = { Text("RTSP fallback") })
                }
                if (draft.brand == CameraBrand.OTHER) {
                    OutlinedTextField(custom, { custom = it; model.updateDraft(draft.copy(customMainUrl = it)) }, label = { Text("RTSP URL") }, modifier = Modifier.fillMaxWidth())
                }
                Text("Dahua and Hikvision often need a separate ONVIF user. The probe uses that account if you set one on the Pi.")
            }
            OnboardingStep.PROBE -> {
                Text("The Pi runs ffprobe and, if you ask it, a short ONVIF probe. The phone does not open the camera itself.")
                Button(onClick = { model.runProbe() }) { Text("Probe from the CM5") }
                Button(onClick = { model.skipProbe() }) { Text("Skip for now") }
            }
            OnboardingStep.DETECT_PATH, OnboardingStep.CODECS, OnboardingStep.GOTCHAS, OnboardingStep.SAVE -> {
                val plan = model.plan
                if (plan == null) {
                    Text("Building a plan…")
                    Button(onClick = { model.skipProbe() }) { Text("Fill from template") }
                } else {
                    Text("${plan.cameraName}: ${plan.compatibility}")
                    Text("Detect ${plan.detectPath} ${plan.detectWidth}x${plan.detectHeight} @ ${plan.detectFps} fps via ${plan.detectCodec}")
                    Text("Record codec ${plan.recordCodec}. Live stream ${plan.liveStream}.")
                    Text(plan.hwaccelArgs?.let { "Hailo node hwaccel $it" } ?: "No HEVC hwaccel on the detect input.")
                    plan.gotchas.forEach { gotcha -> Text("${gotcha.severity}: ${gotcha.message}") }
                    if (model.step == OnboardingStep.SAVE) {
                        Button(onClick = { model.saveCamera(push = false) }) { Text("Save on this phone") }
                        Button(onClick = { model.saveCamera(push = true) }) { Text("Send proposal to the Pi") }
                    }
                }
            }
        }
        if (model.banner.isNotBlank()) Text(model.banner)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { model.backStep() }) { Text("Back") }
            if (model.step != OnboardingStep.SAVE) Button(onClick = { model.nextStep() }) { Text("Next") }
        }
    }
}

@Composable
private fun Page(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        content = { content() },
    )
}

@Composable
private fun DiscoveryList(onPick: (ai.frigate.android.discover.FoundNode) -> Unit) {
    val context = LocalContext.current
    var found by remember { mutableStateOf(listOf<ai.frigate.android.discover.FoundNode>()) }
    var note by remember { mutableStateOf("mDNS idle") }
    val discovery = remember { ai.frigate.android.discover.NsdNodeDiscovery(context) }
    Button(onClick = {
        note = "Looking for _frigate-node._tcp …"
        discovery.start { found = it }
    }) { Text("Scan the LAN") }
    Text(note)
    found.forEach { node ->
        Text("${node.name} · ${node.host}:${node.port}", modifier = Modifier.clickable { onPick(node) })
    }
}
