package ai.frigate.nvr

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class BrandTemplate(
    val brand: CameraBrand,
    val label: String,
    val mainTemplate: String,
    val subTemplate: String,
)

/**
 * The same main-stream templates as Frigate's camera wizard
 * (`web/src/types/cameraWizard.ts`). Substream templates are the matching
 * low-res path for each brand, used when the customer camera has one.
 */
val BRAND_TEMPLATES: List<BrandTemplate> = listOf(
    BrandTemplate(
        CameraBrand.DAHUA,
        "Dahua / Amcrest / EmpireTech",
        "rtsp://{username}:{password}@{host}:554/cam/realmonitor?channel=1&subtype=0",
        "rtsp://{username}:{password}@{host}:554/cam/realmonitor?channel=1&subtype=1",
    ),
    BrandTemplate(
        CameraBrand.HIKVISION,
        "Hikvision / Uniview / Annke",
        "rtsp://{username}:{password}@{host}:554/Streaming/Channels/101",
        "rtsp://{username}:{password}@{host}:554/Streaming/Channels/102",
    ),
    BrandTemplate(
        CameraBrand.UBIQUITI,
        "Ubiquiti",
        "rtsp://{username}:{password}@{host}:554/live/ch0",
        "rtsp://{username}:{password}@{host}:554/live/ch1",
    ),
    BrandTemplate(
        CameraBrand.REOLINK,
        "Reolink",
        "dynamic",
        "dynamic",
    ),
    BrandTemplate(
        CameraBrand.AXIS,
        "Axis",
        "rtsp://{username}:{password}@{host}:554/axis-media/media.amp",
        "rtsp://{username}:{password}@{host}:554/axis-media/media.amp?resolution=640x360",
    ),
    BrandTemplate(
        CameraBrand.TPLINK,
        "TP-Link",
        "rtsp://{username}:{password}@{host}:554/stream1",
        "rtsp://{username}:{password}@{host}:554/stream2",
    ),
    BrandTemplate(
        CameraBrand.FOSCAM,
        "Foscam",
        "rtsp://{username}:{password}@{host}:88/videoMain",
        "rtsp://{username}:{password}@{host}:88/videoSub",
    ),
    BrandTemplate(
        CameraBrand.OTHER,
        "Other",
        "",
        "",
    ),
)

fun brandLabel(brand: CameraBrand): String = BRAND_TEMPLATES.first { it.brand == brand }.label

fun inferBrand(url: String): CameraBrand? {
    val lower = url.lowercase(Locale.US)
    return when {
        lower.contains("app=bcs") || lower.contains("/preview_") -> CameraBrand.REOLINK
        lower.contains("/cam/realmonitor") -> CameraBrand.DAHUA
        lower.contains("/streaming/channels/") -> CameraBrand.HIKVISION
        else -> null
    }
}

private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

fun fillTemplate(template: String, draft: CameraDraft): String {
    return template
        .replace("{username}", enc(draft.username))
        .replace("{password}", enc(draft.password))
        .replace("{host}", draft.host.trim())
}

fun reolinkMain(draft: CameraDraft): String {
    val user = enc(draft.username)
    val pass = enc(draft.password)
    val host = draft.host.trim()
    return if (draft.reolinkProtocol == ReolinkProtocol.RTSP) {
        "rtsp://$user:$pass@$host:554/Preview_01_main"
    } else {
        "http://$host/flv?port=1935&app=bcs&stream=channel0_main.bcs&user=$user&password=$pass"
    }
}

fun reolinkSub(draft: CameraDraft): String {
    val user = enc(draft.username)
    val pass = enc(draft.password)
    val host = draft.host.trim()
    return if (draft.reolinkProtocol == ReolinkProtocol.RTSP) {
        "rtsp://$user:$pass@$host:554/Preview_01_sub"
    } else {
        "http://$host/flv?port=1935&app=bcs&stream=channel0_ext.bcs&user=$user&password=$pass"
    }
}

fun candidateUrls(draft: CameraDraft, onvifUris: List<String> = emptyList()): List<String> {
    val built = mutableListOf<String>()
    if (draft.customMainUrl.isNotBlank()) built.add(draft.customMainUrl.trim())
    if (draft.customSubUrl.isNotBlank()) built.add(draft.customSubUrl.trim())
    when (draft.brand) {
        CameraBrand.REOLINK -> {
            built.add(reolinkMain(draft))
            built.add(reolinkSub(draft))
        }
        CameraBrand.OTHER -> Unit
        else -> {
            val template = BRAND_TEMPLATES.first { it.brand == draft.brand }
            if (template.mainTemplate.isNotBlank()) built.add(fillTemplate(template.mainTemplate, draft))
            if (template.subTemplate.isNotBlank()) built.add(fillTemplate(template.subTemplate, draft))
        }
    }
    return (onvifUris.map { it.trim() } + built).filter { it.isNotBlank() }.distinct()
}

fun redactUrl(url: String): String {
    return url
        .replace(Regex("://([^:/@]+):([^@]+)@"), "://$1:***@")
        .replace(Regex("([?&]password=)[^&]*", RegexOption.IGNORE_CASE), "$1***")
}

private fun isHevc(codec: String?): Boolean {
    val c = codec?.lowercase(Locale.US) ?: return false
    return c == "hevc" || c == "h265"
}

private fun isH264(codec: String?): Boolean {
    val c = codec?.lowercase(Locale.US) ?: return false
    return c == "h264" || c == "avc"
}

fun scaledDetectSize(width: Int, height: Int, longSide: Int = 640): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 640 to 360
    val scale = longSide.toDouble() / max(width, height).toDouble()
    var w = (width * scale).toInt().coerceAtLeast(2)
    var h = (height * scale).toInt().coerceAtLeast(2)
    if (w % 2 != 0) w -= 1
    if (h % 2 != 0) h -= 1
    return w to h
}

private fun looksLikeSubstream(probe: StreamProbe, main: StreamProbe?): Boolean {
    if (!probe.success || probe.width <= 0 || probe.height <= 0) return false
    val maxDim = max(probe.width, probe.height)
    val minDim = min(probe.width, probe.height)
    if (maxDim > 1280 || minDim < 240) return false
    if (main != null && main.success && main.width > 0 && probe.width * probe.height >= main.width * main.height) {
        return false
    }
    return true
}

private fun yamlQuote(value: String): String {
    val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
    return "\"$escaped\""
}

fun buildCameraPlan(draft: CameraDraft, mainProbe: StreamProbe?, subProbe: StreamProbe?): CameraPlan {
    val mainUrl = when {
        draft.customMainUrl.isNotBlank() -> draft.customMainUrl.trim()
        draft.brand == CameraBrand.REOLINK -> reolinkMain(draft)
        draft.brand == CameraBrand.OTHER -> ""
        else -> fillTemplate(BRAND_TEMPLATES.first { it.brand == draft.brand }.mainTemplate, draft)
    }
    val subUrl = when {
        draft.customSubUrl.isNotBlank() -> draft.customSubUrl.trim()
        draft.brand == CameraBrand.REOLINK -> reolinkSub(draft)
        draft.brand == CameraBrand.OTHER -> ""
        else -> fillTemplate(BRAND_TEMPLATES.first { it.brand == draft.brand }.subTemplate, draft)
    }
    val gotchas = mutableListOf<Gotcha>()
    if (draft.link == LinkType.WIFI) {
        gotchas.add(
            Gotcha(
                "wifi",
                GotchaSeverity.WARNING,
                "This camera is on Wi-Fi. Use wired PoE if you can. Wi-Fi cameras drop frames and stall the Hailo pipeline.",
            ),
        )
    }
    if (draft.brand == CameraBrand.REOLINK && draft.reolinkProtocol != ReolinkProtocol.RTSP) {
        gotchas.add(
            Gotcha(
                "reolink-http-flv",
                GotchaSeverity.WARNING,
                "Many Reolink models misbehave on RTSP. Prefer the HTTP-FLV URL and let ffmpeg read it (preset-http-reolink).",
            ),
        )
    }
    if (draft.brand == CameraBrand.REOLINK && draft.reolinkProtocol == ReolinkProtocol.RTSP) {
        gotchas.add(
            Gotcha(
                "reolink-rtsp",
                GotchaSeverity.WARNING,
                "Reolink RTSP is a fallback for higher resolutions. Turn on HTTP in the camera firmware if the stream stalls.",
            ),
        )
    }
    if (draft.brand == CameraBrand.DAHUA || draft.brand == CameraBrand.HIKVISION || draft.separateOnvifAccount) {
        gotchas.add(
            Gotcha(
                "onvif-account",
                GotchaSeverity.INFO,
                "Dahua and Hikvision often need a separate ONVIF user with digest auth. The RTSP password is not always the ONVIF password.",
            ),
        )
    }
    val mainOk = mainProbe?.success == true && (mainProbe.videoCodec != null || mainProbe.width > 0)
    val subOk = subProbe != null && looksLikeSubstream(subProbe, mainProbe)
    val unprobed = mainProbe == null && subProbe == null
    if (mainProbe != null && !mainProbe.success) {
        gotchas.add(Gotcha("probe-failed", GotchaSeverity.ERROR, mainProbe.error ?: "The main stream did not open."))
    }
    if (subProbe != null && !subOk) {
        gotchas.add(
            Gotcha(
                "no-substream",
                GotchaSeverity.WARNING,
                "No usable low-res substream (about 640x360 at 5 fps). Older cameras often do not have one.",
            ),
        )
    }
    val detectPath: DetectPath
    val detectUrl: String
    val detectCodec: String
    var detectWidth: Int
    var detectHeight: Int
    val mainCodec = mainProbe?.videoCodec
    if (subOk && subProbe != null) {
        detectPath = DetectPath.SUBSTREAM
        detectUrl = subProbe.url.ifBlank { subUrl }
        detectCodec = subProbe.videoCodec ?: "unknown"
        detectWidth = subProbe.width
        detectHeight = subProbe.height
        if (max(detectWidth, detectHeight) < 640) {
            gotchas.add(
                Gotcha(
                    "substream-soft",
                    GotchaSeverity.WARNING,
                    "The substream is under 640px on the long side. Detection still runs, but small objects will be harder to see.",
                ),
            )
        }
    } else if (unprobed && subUrl.isNotBlank()) {
        detectPath = DetectPath.SUBSTREAM
        detectUrl = subUrl
        detectCodec = "unknown"
        detectWidth = 640
        detectHeight = 360
        gotchas.add(
            Gotcha(
                "probe-skipped",
                GotchaSeverity.INFO,
                "Substream URL is filled in from the brand template, but the Pi has not probed it yet.",
            ),
        )
    } else if (isHevc(mainCodec)) {
        detectPath = DetectPath.MAIN_DOWNSCALED
        detectUrl = mainUrl
        detectCodec = mainCodec ?: "hevc"
        val scaled = scaledDetectSize(mainProbe?.width ?: 0, mainProbe?.height ?: 0)
        detectWidth = scaled.first
        detectHeight = scaled.second
        gotchas.add(
            Gotcha(
                "main-downscale",
                GotchaSeverity.WARNING,
                "Detect will use the full H.265 stream and scale it to ${detectWidth}x$detectHeight at 5 fps. " +
                    "CM5 can hardware-decode H.265 (hevc_v4l2m2m on the stateless decoder, commonly /dev/video19). " +
                    "Set 5 fps on the camera. Decoding a high-res stream still costs memory.",
            ),
        )
    } else {
        detectPath = DetectPath.TRANSCODE
        detectUrl = mainUrl
        detectCodec = "h264"
        val scaled = scaledDetectSize(mainProbe?.width ?: 0, mainProbe?.height ?: 0)
        detectWidth = scaled.first
        detectHeight = scaled.second
        gotchas.add(
            Gotcha(
                "transcode-cpu",
                GotchaSeverity.WARNING,
                "No substream, and the main stream is not H.265. go2rtc will transcode a ${detectWidth}x$detectHeight " +
                    "detect stream. The Pi 5 / CM5 does not hardware-decode H.264, so this spends CPU. " +
                    "Turn on a camera substream, or an H.265 stream, if the camera allows it.",
            ),
        )
    }
    if ((mainProbe?.fps ?: 0.0) > 10 || (subProbe?.fps ?: 0.0) > 10) {
        gotchas.add(
            Gotcha(
                "fps-on-camera",
                GotchaSeverity.WARNING,
                "The camera is sending more than 10 fps. Set 5 fps on the camera for the detect stream. " +
                    "Dropping frames inside Frigate does not stop the camera from producing them.",
            ),
        )
    }
    if (mainProbe != null && subProbe != null && mainProbe.width > 0 && subProbe.width > 0 && mainProbe.height > 0 && subProbe.height > 0) {
        val a = mainProbe.width.toDouble() / mainProbe.height
        val b = subProbe.width.toDouble() / subProbe.height
        if (abs(a - b) > 0.08) {
            gotchas.add(
                Gotcha(
                    "aspect-mismatch",
                    GotchaSeverity.WARNING,
                    "Main stream is ${mainProbe.width}x${mainProbe.height} and the substream is ${subProbe.width}x${subProbe.height}. " +
                        "Zones drawn on one will not line up with the other.",
                ),
            )
        }
    }
    val audio = mainProbe?.audioCodec?.lowercase(Locale.US)
    if (mainProbe?.success == true && audio == null) {
        gotchas.add(Gotcha("no-audio", GotchaSeverity.INFO, "No audio track on the main stream. Recording will be silent."))
    } else if (audio != null && audio != "aac") {
        gotchas.add(
            Gotcha(
                "audio-not-aac",
                GotchaSeverity.WARNING,
                "Record audio is $audio, not AAC. Frigate recordings and the browser player want AAC. Transcode audio to AAC in go2rtc.",
            ),
        )
    }
    val recordCodec = when {
        isH264(mainCodec) -> "h264"
        isHevc(mainCodec) -> "hevc"
        mainCodec != null -> mainCodec.lowercase(Locale.US)
        else -> "unknown"
    }
    if (isHevc(mainCodec)) {
        gotchas.add(
            Gotcha(
                "hevc-live",
                GotchaSeverity.WARNING,
                "The main stream is H.265. That is what we want for the CM5 detect decoder, but browsers often cannot play H.265. " +
                    "Keep an H.264 + AAC stream for recording and for live view on the phone and in the Frigate UI.",
            ),
        )
    } else if (isH264(mainCodec) || recordCodec == "unknown") {
        gotchas.add(
            Gotcha(
                "prefer-hevc-detect",
                GotchaSeverity.INFO,
                "Prefer H.265 for the detect stream when the camera can do it: the CM5 hardware decoder only does H.265 " +
                    "(hwaccel drm, commonly /dev/video19, preset-rpi-64-h265). Keep H.264 + AAC for record and live.",
            ),
        )
    }
    val hwaccel = if (isHevc(detectCodec) || (detectPath == DetectPath.MAIN_DOWNSCALED && isHevc(mainCodec))) {
        "preset-rpi-64-h265"
    } else {
        null
    }
    if (hwaccel == null && detectPath != DetectPath.TRANSCODE && isH264(detectCodec)) {
        gotchas.add(
            Gotcha(
                "h264-cpu",
                GotchaSeverity.WARNING,
                "Detect is H.264, so the CM5 decodes it on CPU. H.265 is the only hardware decode path on this board.",
            ),
        )
    }
    val name = draft.cameraName.ifBlank { "camera" }.replace(Regex("[^A-Za-z0-9_]"), "_")
    val liveStream = when {
        isH264(mainCodec) && detectPath == DetectPath.SUBSTREAM -> name
        detectPath == DetectPath.TRANSCODE -> "${name}_detect"
        subOk && !isHevc(subProbe?.videoCodec) -> "${name}_sub"
        isH264(mainCodec) -> name
        else -> "${name}_live"
    }
    val yaml = renderYaml(
        name = name,
        mainUrl = mainUrl,
        subUrl = if (detectPath == DetectPath.SUBSTREAM) (subProbe?.url?.ifBlank { subUrl } ?: subUrl) else "",
        detectPath = detectPath,
        detectWidth = detectWidth,
        detectHeight = detectHeight,
        hwaccel = hwaccel,
        recordIsHttp = mainUrl.startsWith("http"),
        addH264Live = isHevc(mainCodec),
    )
    val subForPlan = if (detectPath == DetectPath.SUBSTREAM) (subProbe?.url?.ifBlank { subUrl } ?: subUrl) else ""
    val configJson = renderConfigJson(name, mainUrl, subForPlan, detectPath, detectWidth, detectHeight, hwaccel, mainUrl.startsWith("http"))
    val blocking = mainUrl.isBlank() || gotchas.any { it.severity == GotchaSeverity.ERROR } ||
        (mainProbe != null && !mainOk && draft.brand != CameraBrand.OTHER)
    val compatibility = when {
        mainUrl.isBlank() -> Compatibility.BLOCKED
        blocking -> Compatibility.BLOCKED
        gotchas.any { it.severity == GotchaSeverity.WARNING } -> Compatibility.WARN
        else -> Compatibility.GOOD
    }
    if (mainUrl.isBlank()) {
        gotchas.add(Gotcha("missing-url", GotchaSeverity.ERROR, "Paste an RTSP URL or pick a brand template. There is nothing to open yet."))
    }
    return CameraPlan(
        cameraName = name,
        ownership = draft.ownership,
        brand = draft.brand,
        mainUrl = mainUrl,
        detectUrl = if (detectPath == DetectPath.SUBSTREAM) (subProbe?.url?.ifBlank { subUrl } ?: subUrl) else mainUrl,
        detectPath = detectPath,
        detectWidth = detectWidth,
        detectHeight = detectHeight,
        detectFps = 5,
        liveStream = liveStream,
        recordCodec = recordCodec,
        detectCodec = detectCodec,
        hwaccelArgs = hwaccel,
        compatibility = compatibility,
        gotchas = gotchas,
        frigateYaml = yaml,
        configDataJson = configJson,
    )
}

private fun renderYaml(
    name: String,
    mainUrl: String,
    subUrl: String,
    detectPath: DetectPath,
    detectWidth: Int,
    detectHeight: Int,
    hwaccel: String?,
    recordIsHttp: Boolean,
    addH264Live: Boolean,
): String {
    val mainSource = if (recordIsHttp) "ffmpeg:${mainUrl}#video=h264#audio=aac" else mainUrl
    val streams = StringBuilder()
    streams.append("go2rtc:\n  streams:\n    $name:\n      - ${yamlQuote(mainSource)}\n")
    if (subUrl.isNotBlank()) {
        val subSource = if (subUrl.startsWith("http")) "ffmpeg:${subUrl}#video=h264" else subUrl
        streams.append("    ${name}_sub:\n      - ${yamlQuote(subSource)}\n")
    }
    if (detectPath == DetectPath.TRANSCODE) {
        streams.append(
            "    ${name}_detect:\n      - ${yamlQuote("ffmpeg:${mainUrl}#video=h264#width=$detectWidth#height=$detectHeight#audio=aac")}\n",
        )
    }
    if (addH264Live) {
        streams.append("    ${name}_live:\n      - ${yamlQuote("ffmpeg:${mainUrl}#video=h264#audio=aac")}\n")
    }
    val recordInput = "rtsp://127.0.0.1:8554/$name"
    val detectInput = when (detectPath) {
        DetectPath.SUBSTREAM -> "rtsp://127.0.0.1:8554/${name}_sub"
        DetectPath.TRANSCODE -> "rtsp://127.0.0.1:8554/${name}_detect"
        DetectPath.MAIN_DOWNSCALED -> "rtsp://127.0.0.1:8554/$name"
    }
    val recordArgs = if (recordIsHttp) "preset-http-reolink" else "preset-rtsp-generic"
    val hw = if (hwaccel != null) "\n          hwaccel_args: $hwaccel" else ""
    return buildString {
        append(streams)
        append("cameras:\n  $name:\n    enabled: true\n    ffmpeg:\n      inputs:\n")
        append("        - path: ${yamlQuote(recordInput)}\n          roles:\n            - record\n          input_args: $recordArgs\n")
        append("        - path: ${yamlQuote(detectInput)}\n          roles:\n            - detect\n          input_args: preset-rtsp-generic$hw\n")
        append("    detect:\n      width: $detectWidth\n      height: $detectHeight\n      fps: 5\n")
    }
}

private fun renderConfigJson(
    name: String,
    mainUrl: String,
    subUrl: String,
    detectPath: DetectPath,
    detectWidth: Int,
    detectHeight: Int,
    hwaccel: String?,
    recordIsHttp: Boolean,
): String {
    val mainSource = if (recordIsHttp) "ffmpeg:$mainUrl#video=h264#audio=aac" else mainUrl
    val detectInput = when (detectPath) {
        DetectPath.SUBSTREAM -> "rtsp://127.0.0.1:8554/${name}_sub"
        DetectPath.TRANSCODE -> "rtsp://127.0.0.1:8554/${name}_detect"
        DetectPath.MAIN_DOWNSCALED -> "rtsp://127.0.0.1:8554/$name"
    }
    val payload = buildJsonObject {
        putJsonObject("go2rtc") {
            putJsonObject("streams") {
                putJsonArray(name) { add(kotlinx.serialization.json.JsonPrimitive(mainSource)) }
                if (subUrl.isNotBlank()) {
                    putJsonArray("${name}_sub") { add(kotlinx.serialization.json.JsonPrimitive(subUrl)) }
                }
            }
        }
        putJsonObject("cameras") {
            putJsonObject(name) {
                put("enabled", true)
                putJsonObject("ffmpeg") {
                    putJsonArray("inputs") {
                        add(buildJsonObject {
                            put("path", "rtsp://127.0.0.1:8554/$name")
                            putJsonArray("roles") { add(kotlinx.serialization.json.JsonPrimitive("record")) }
                        })
                        add(buildJsonObject {
                            put("path", detectInput)
                            putJsonArray("roles") { add(kotlinx.serialization.json.JsonPrimitive("detect")) }
                            if (hwaccel != null) put("hwaccel_args", hwaccel)
                        })
                    }
                }
                putJsonObject("detect") {
                    put("width", detectWidth)
                    put("height", detectHeight)
                    put("fps", 5)
                }
            }
        }
    }
    return payload.toString()
}

enum class OnboardingStep {
    SITE_AND_NODE,
    OWNERSHIP,
    LINK,
    BRAND,
    CREDENTIALS,
    PROBE,
    DETECT_PATH,
    CODECS,
    GOTCHAS,
    SAVE,
}

fun onboardingSteps(): List<OnboardingStep> = OnboardingStep.entries

fun onboardingBlocker(step: OnboardingStep, draft: CameraDraft, hasProbeAttempt: Boolean): String? {
    return when (step) {
        OnboardingStep.SITE_AND_NODE -> if (draft.nodeId.isBlank() || draft.siteId.isBlank()) "Pick the site and the CM5 this camera will use." else null
        OnboardingStep.OWNERSHIP -> null
        OnboardingStep.LINK -> null
        OnboardingStep.BRAND -> null
        OnboardingStep.CREDENTIALS -> when {
            draft.brand == CameraBrand.OTHER && draft.customMainUrl.isBlank() -> "Paste the camera's RTSP URL."
            draft.brand != CameraBrand.OTHER && draft.host.isBlank() -> "Enter the camera IP or hostname."
            else -> null
        }
        OnboardingStep.PROBE -> if (!hasProbeAttempt && draft.brand != CameraBrand.OTHER) {
            "Run the probe on the Pi, or skip it if the camera is not reachable yet."
        } else null
        else -> null
    }
}

fun ownershipLabel(ownership: Ownership): String = when (ownership) {
    Ownership.CUSTOMER -> "Existing (customer-owned)"
    Ownership.INSTALLED -> "New (installed by us)"
}
