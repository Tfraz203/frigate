package ai.frigate.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import ai.frigate.android.data.FleetRepository
import ai.frigate.android.data.blankNode
import ai.frigate.android.data.blankSite
import ai.frigate.android.data.cameraFromPlan
import ai.frigate.android.data.newRuleId
import ai.frigate.nvr.AlertRule
import ai.frigate.nvr.CameraBrand
import ai.frigate.nvr.CameraDraft
import ai.frigate.nvr.CameraPlan
import ai.frigate.nvr.CustomerSite
import ai.frigate.nvr.FleetSnapshot
import ai.frigate.nvr.FrigateNode
import ai.frigate.nvr.LinkType
import ai.frigate.nvr.NormPoint
import ai.frigate.nvr.OnboardingStep
import ai.frigate.nvr.Ownership
import ai.frigate.nvr.ReolinkProtocol
import ai.frigate.nvr.ZonePolygon
import ai.frigate.nvr.buildCameraPlan
import ai.frigate.nvr.onboardingBlocker
import ai.frigate.nvr.onboardingSteps
import ai.frigate.nvr.presetWeekends
import ai.frigate.nvr.webhookPayload
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class FleetViewModel(private val repo: FleetRepository) : ViewModel() {
    var fleet by mutableStateOf(repo.load())
        private set
    var banner by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var draft by mutableStateOf(emptyDraft(fleet))
        private set
    var step by mutableStateOf(OnboardingStep.SITE_AND_NODE)
        private set
    var plan by mutableStateOf<CameraPlan?>(null)
        private set
    var probed by mutableStateOf(false)
        private set
    var zonePoints by mutableStateOf(listOf<NormPoint>())
        private set
    var zoneName by mutableStateOf("back door")
        private set

    fun refresh() {
        viewModelScope.launch {
            busy = true
            val polled = withContext(Dispatchers.IO) { repo.poll(fleet) }
            fleet = polled
            busy = false
            banner = "Polled ${polled.nodes.count { !it.demo }} node(s)."
        }
    }

    fun addSite(name: String, customer: String) {
        if (name.isBlank()) return
        fleet = repo.update {
            it.copy(sites = it.sites + blankSite().copy(name = name, customerName = customer.ifBlank { name }, demo = false))
        }
    }

    fun addNode(siteId: String, name: String, host: String, httpPort: Int, rtspPort: Int, companionPort: Int, token: String, camera: String) {
        if (host.isBlank() || siteId.isBlank()) {
            banner = "A node needs a site and a host."
            return
        }
        val node = blankNode(siteId).copy(
            name = name.ifBlank { host },
            host = host.trim(),
            httpPort = httpPort,
            rtspPort = rtspPort,
            companionPort = companionPort,
            token = token,
            cameraName = camera.ifBlank { name.ifBlank { "camera" } },
            demo = false,
        )
        fleet = repo.update { it.copy(nodes = it.nodes + node) }
        banner = "Added ${node.name}. Pull to refresh once the Pi answers."
        refresh()
    }

    fun removeNode(id: String) {
        fleet = repo.update { it.copy(nodes = it.nodes.filterNot { node -> node.id == id }) }
    }

    fun ack(alertId: String) {
        fleet = repo.update { current ->
            current.copy(alerts = current.alerts.map { if (it.id == alertId) it.copy(acknowledged = true) else it })
        }
    }

    fun addWeekendRule() {
        fleet = repo.update { it.copy(rules = it.rules + presetWeekends(newRuleId())) }
    }

    fun addZone(camera: String, nodeId: String) {
        if (zonePoints.size < 3) {
            banner = "Tap at least 3 points on the zone pad."
            return
        }
        val zone = ZonePolygon(
            id = "zone-${System.currentTimeMillis()}",
            name = zoneName.ifBlank { "zone" },
            camera = camera.ifBlank { "camera" },
            nodeId = nodeId,
            points = zonePoints,
        )
        fleet = repo.update { it.copy(zones = it.zones + zone) }
        zonePoints = emptyList()
        banner = "Saved zone ${zone.name}."
    }

    fun tapZone(x: Float, y: Float) {
        zonePoints = zonePoints + NormPoint(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    }

    fun clearZonePoints() {
        zonePoints = emptyList()
    }

    fun renameZone(value: String) {
        zoneName = value
    }

    fun buildRecap() {
        viewModelScope.launch {
            fleet = withContext(Dispatchers.IO) { repo.buildRecap() }
            banner = fleet.recaps.lastOrNull()?.headline ?: "No recap."
        }
    }

    fun setLowBandwidth(enabled: Boolean) {
        fleet = repo.update { it.copy(lowBandwidth = enabled) }
    }

    fun setWebhook(url: String) {
        fleet = repo.update { it.copy(webhookUrl = url.trim()) }
    }

    fun setKnown(names: String) {
        val list = names.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        fleet = repo.update { it.copy(knownSubjects = list) }
    }

    fun sendTestWebhook() {
        val alert = fleet.alerts.lastOrNull() ?: return
        val url = fleet.webhookUrl
        if (url.isBlank()) {
            banner = "Set a webhook URL first."
            return
        }
        viewModelScope.launch {
            val body = Json.encodeToString(webhookPayload(alert))
            val result = withContext(Dispatchers.IO) {
                try {
                    repo.postWebhook(url, body)
                    "Webhook sent."
                } catch (err: Exception) {
                    err.message ?: "Webhook failed"
                }
            }
            banner = result
        }
    }

    fun startWizard() {
        draft = emptyDraft(fleet)
        step = OnboardingStep.SITE_AND_NODE
        plan = null
        probed = false
    }

    fun updateDraft(next: CameraDraft) {
        draft = next
        plan = null
    }

    fun nextStep() {
        val blocker = onboardingBlocker(step, draft, probed)
        if (blocker != null && step != OnboardingStep.PROBE) {
            banner = blocker
            return
        }
        if (step == OnboardingStep.PROBE && blocker != null) {
            banner = blocker
            return
        }
        val steps = onboardingSteps()
        val index = steps.indexOf(step)
        if (index < steps.lastIndex) {
            step = steps[index + 1]
            if (step == OnboardingStep.DETECT_PATH || step == OnboardingStep.CODECS || step == OnboardingStep.GOTCHAS || step == OnboardingStep.SAVE) {
                plan = buildCameraPlan(draft, null, null).let { existing ->
                    plan ?: existing
                }
            }
        }
    }

    fun backStep() {
        val steps = onboardingSteps()
        val index = steps.indexOf(step)
        if (index > 0) step = steps[index - 1]
    }

    fun runProbe() {
        val node = fleet.nodes.find { it.id == draft.nodeId }
        if (node == null || node.demo) {
            banner = "Pick a real CM5. The probe runs on the Pi, next to the camera."
            probed = true
            plan = buildCameraPlan(draft, null, null)
            return
        }
        viewModelScope.launch {
            busy = true
            val result = withContext(Dispatchers.IO) {
                try {
                    val (main, sub) = repo.probeOnNode(node, draft)
                    buildCameraPlan(draft, main, sub) to "Probed ${node.host}."
                } catch (err: Exception) {
                    buildCameraPlan(draft, null, null) to (err.message ?: "Probe failed")
                }
            }
            plan = result.first
            probed = true
            banner = result.second
            busy = false
        }
    }

    fun skipProbe() {
        probed = true
        plan = buildCameraPlan(draft, null, null)
        banner = "Probe skipped. URLs come from the brand template until the Pi can see the camera."
    }

    fun saveCamera(push: Boolean) {
        val ready = plan ?: buildCameraPlan(draft, null, null)
        fleet = repo.update { current ->
            val camera = cameraFromPlan(draft, ready)
            current.copy(cameras = current.cameras.filterNot { it.id == camera.id } + camera)
        }
        if (!push) {
            banner = "Saved ${ready.cameraName} on this phone."
            return
        }
        val node = fleet.nodes.find { it.id == draft.nodeId }
        if (node == null || node.demo) {
            banner = "Saved locally. Add a real CM5 before sending the config."
            return
        }
        viewModelScope.launch {
            banner = withContext(Dispatchers.IO) {
                try {
                    repo.proposeToCompanion(node, ready)
                    "Sent the camera proposal to ${node.host}."
                } catch (err: Exception) {
                    "Saved locally. Companion did not accept it: ${err.message}"
                }
            }
        }
    }

    fun ruleSummary(rule: AlertRule): String {
        val whenText = rule.window?.let { window ->
            val days = window.days.joinToString(",")
            "$days ${window.startMinute / 60}:${(window.startMinute % 60).toString().padStart(2, '0')}-" +
                "${window.endMinute / 60}:${(window.endMinute % 60).toString().padStart(2, '0')}"
        } ?: "any time"
        return "${rule.effect.name.lowercase()} · $whenText"
    }

    companion object {
        fun factory(repo: FleetRepository): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = FleetViewModel(repo) as T
        }
    }
}

private fun emptyDraft(fleet: FleetSnapshot): CameraDraft {
    val site = fleet.sites.firstOrNull { !it.demo } ?: fleet.sites.firstOrNull()
    val node = fleet.nodes.firstOrNull { it.siteId == site?.id && !it.demo }
    return CameraDraft(
        cameraName = "yard",
        ownership = Ownership.CUSTOMER,
        brand = CameraBrand.DAHUA,
        host = "",
        link = LinkType.WIRED,
        reolinkProtocol = ReolinkProtocol.HTTP_FLV,
        siteId = site?.id.orEmpty(),
        nodeId = node?.id.orEmpty(),
    )
}

fun FleetViewModel.sites(): List<CustomerSite> = fleet.sites
fun FleetViewModel.nodesFor(siteId: String): List<FrigateNode> = fleet.nodes.filter { it.siteId == siteId }
