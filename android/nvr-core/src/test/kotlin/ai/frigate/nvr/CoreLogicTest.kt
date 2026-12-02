package ai.frigate.nvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime

class CoreLogicTest {
    private val utc = ZoneOffset.UTC

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        return ZonedDateTime.of(year, month, day, hour, minute, 0, 0, utc).toInstant().toEpochMilli()
    }

    @Test
    fun frameDiffFindsAChangedBlockAndIgnoresIdenticalFrames() {
        val width = 32
        val height = 32
        val base = ByteArray(width * height) { 20 }
        val detector = FrameDiffMotionDetector(minFraction = 0.01f, cellSize = 8)
        val still = detector.detect(base, base.copyOf(), width, height)
        assertFalse(still.motion)
        val moved = base.copyOf()
        for (y in 8 until 24) {
            for (x in 8 until 24) moved[y * width + x] = 120
        }
        val result = detector.detect(base, moved, width, height)
        assertTrue(result.motion)
        assertTrue(result.boxes.isNotEmpty())
        assertTrue(result.changedFraction > 0.1f)
    }

    @Test
    fun pipelineSurvivesDetectorAndStorageFailures() {
        val width = 16
        val height = 16
        val base = ByteArray(width * height) { 0 }
        val moved = base.copyOf().also { it[0] = 80; it[1] = 80; it[16] = 80; it[17] = 80 }
        val frame = VideoFrame(width, height, moved, timestampMs = 5)
        val offline = MotionThenDetectPipeline(
            FrameDiffMotionDetector(minFraction = 0.001f, cellSize = 8, cellActivation = 0.01f),
            RejectingDetector(),
        )
        val failed = offline.onFrame(base, frame)
        assertFalse(failed.detectorHealthy)
        assertTrue(failed.motion?.motion == true)
        assertTrue(failed.note.contains("detector"))

        val storing = MotionThenDetectPipeline(
            FrameDiffMotionDetector(minFraction = 0.001f, cellSize = 8, cellActivation = 0.01f),
            HeuristicObjectDetector(),
        )
        val stored = storing.onFrame(base, frame) { _, _ -> throw IllegalStateException("disk gone") }
        assertFalse(stored.storageHealthy)
        assertTrue(stored.detectorHealthy)
    }

    @Test
    fun hotspotSuppressesRepeatMotionWithoutAnObject() {
        val filter = HotspotSuppressor(hitsRequired = 3, windowMs = 10_000)
        assertFalse(filter.observe("tree", 0, confirmedObject = false))
        assertFalse(filter.observe("tree", 1000, confirmedObject = false))
        assertTrue(filter.observe("tree", 2000, confirmedObject = false))
        assertFalse(filter.observe("tree", 3000, confirmedObject = true))
    }

    @Test
    fun zonesLineCrossingAndLoiter() {
        val door = ZonePolygon(
            "z1", "back door", "yard", points = listOf(
                NormPoint(0f, 0f), NormPoint(0.5f, 0f), NormPoint(0.5f, 0.5f), NormPoint(0f, 0.5f),
            ),
        )
        assertTrue(pointInPolygon(0.25f, 0.25f, door.points))
        assertFalse(pointInPolygon(0.8f, 0.8f, door.points))
        val box = NormRect(0.1f, 0.1f, 0.3f, 0.4f)
        assertTrue(zoneContainsBottomCenter(door, box))

        val wire = Tripwire("w", "door line", "yard", x1 = 0f, y1 = 0.5f, x2 = 1f, y2 = 0.5f)
        val totals = countCrossings(
            wire,
            listOf(
                TrackSample("a", 0, 0.5f, 0.2f),
                TrackSample("a", 1000, 0.5f, 0.8f),
            ),
        )
        assertEquals(1, totals.entered)
        assertEquals(0, totals.exited)

        val inside = (0..4).map { TrackSample("p", it * 60_000L, 0.2f, 0.2f) }
        assertTrue(loitered(inside, door, seconds = 180))
        assertFalse(loitered(inside.take(2), door, seconds = 180))
    }

    @Test
    fun plainEnglishScheduleSeverityAndGrouping() {
        val whenMs = at(2026, 12, 1, 23, 42)
        assertEquals("person at back door at 11:42 PM", plainEnglish("person", "back_door", whenMs, utc))

        val night = IncomingEvent("1", "n1", "s1", "yard", "person", zones = listOf("back_door"), atMs = whenMs, score = 0.9f)
        val rules = listOf(presetAfterHours(), presetStaffQuiet(), presetWeekends())
        val nightDecision = decide(night, rules, emptyList(), utc)
        assertTrue(nightDecision.allow)
        assertEquals(Severity.URGENT, nightDecision.severity)

        val mondayMorning = IncomingEvent("2", "n1", "s1", "yard", "person", atMs = at(2026, 12, 7, 10, 0), score = 0.9f)
        val quiet = decide(mondayMorning, rules, emptyList(), utc)
        assertFalse(quiet.allow)
        assertTrue(quiet.reason.contains("Quiet"))

        val saturdayNoon = IncomingEvent("3", "n1", "s1", "yard", "person", atMs = at(2026, 12, 5, 12, 0), score = 0.8f)
        val weekend = decide(saturdayNoon, listOf(presetWeekends()), emptyList(), utc)
        assertTrue(weekend.allow)
        assertEquals(Severity.NOTICE, weekend.severity)

        val dockOnly = AlertRule("dock", "Dock", RuleEffect.ALLOW, zoneNames = listOf("loading_dock"), labels = listOf("person"))
        val wrongZone = decide(night.copy(zones = listOf("yard")), listOf(dockOnly), emptyList(), utc)
        assertFalse(wrongZone.allow)
        val rightZone = decide(night.copy(zones = listOf("loading_dock")), listOf(dockOnly), emptyList(), utc)
        assertTrue(rightZone.allow)

        val known = decide(night, rules, emptyList(), utc, knownSubjects = listOf("person"))
        assertFalse(known.allow)

        val stored = (0 until 3).map { i ->
            toStoredEvent(night.copy(id = "e$i", atMs = whenMs + i * 30_000), nightDecision, utc)
        } + toStoredEvent(
            night.copy(id = "car", label = "car", atMs = whenMs + 10_000),
            RuleDecision(true, "ok", Severity.INFO),
            utc,
        )
        val groups = groupEvents(stored)
        val person = groups.first { it.label == "person" }
        assertEquals(3, person.count)
        assertEquals("person at back door at 11:42 PM", person.summary)
        assertEquals(1, groups.first { it.label == "car" }.count)
    }

    @Test
    fun escalationFiresUntilAcked() {
        val alert = GroupedAlert(
            "a", "n", "s", "yard", "person", "back door", Severity.URGENT,
            "person at back door at 11:42 PM", 1, 0, 0,
        )
        val steps = listOf(EscalationStep("owner", 0), EscalationStep("manager", 300))
        assertEquals(1, dueEscalations(alert, steps, 10_000).size)
        assertEquals(2, dueEscalations(alert, steps, 400_000).size)
        assertTrue(dueEscalations(alert.copy(acknowledged = true), steps, 400_000).isEmpty())
    }

    @Test
    fun recapBuilderSummarizesOvernight() {
        val from = at(2026, 12, 1, 20, 0)
        val to = at(2026, 12, 2, 8, 0)
        val events = listOf(
            stored("p1", "person", Severity.URGENT, from + 3_600_000, "person at back door at 9:00 PM"),
            stored("p2", "person", Severity.NOTICE, from + 7_200_000, "person at gate at 10:00 PM"),
            stored("c1", "car", Severity.INFO, from + 8_000_000, "car at drive at 10:13 PM"),
            stored("skip", "person", Severity.URGENT, to + 3_600_000, "later"),
        )
        val recap = RecapBuilder().build(events, from, to)
        assertEquals(2, recap.countsByLabel["person"])
        assertEquals(1, recap.countsByLabel["car"])
        assertEquals(1, recap.urgentCount)
        assertTrue(recap.headline.startsWith("Overnight:"))
        assertTrue(recap.highlights.any { it.eventId == "p1" })
        assertTrue(recap.highlights.none { it.eventId == "skip" })

        val quiet = RecapBuilder().build(emptyList(), from, to)
        assertTrue(quiet.headline.contains("quiet"))

        val window = overnightWindow(at(2026, 12, 2, 10, 0), utc)
        assertEquals(from, window.fromMs)
        assertEquals(to, window.toMs)
    }

    @Test
    fun dualWriteRetentionForecastAndEvidence() {
        val primary = MemoryBlobStore("local")
        val secondary = MemoryBlobStore("nas", "webdav")
        val report = DualRecorder(primary, secondary).write("clip.bin", byteArrayOf(1, 2, 3))
        assertTrue(report.keptLocally)
        assertTrue(report.mirrored)
        assertEquals(1, primary.objects.size)

        secondary.failNext = "nas offline"
        val degraded = DualRecorder(primary, secondary).write("clip2.bin", byteArrayOf(4))
        assertTrue(degraded.keptLocally)
        assertFalse(degraded.mirrored)
        assertEquals("nas offline", degraded.secondary?.error)
        assertEquals(RecordingHealth.DEGRADED, siteRecordingHealth(listOf(MirrorStatus(true), MirrorStatus(false))))
        assertEquals(RecordingHealth.UNKNOWN, siteRecordingHealth(listOf(null, null)))

        val rules = listOf(RetentionRule("person", 30), RetentionRule("car", 7), RetentionRule(null, 1))
        val now = 40L * 24 * 3600 * 1000
        val segments = listOf(
            FootageSegment("old-car", "car", Severity.INFO, 100, 0),
            FootageSegment("fresh-person", "person", Severity.URGENT, 500, now - 3_600_000, important = true),
            FootageSegment("bulk", "motion", Severity.INFO, 800, now - 3_600_000),
        )
        val doomed = selectForDeletion(segments, now, maxBytes = 500, rules = rules)
        assertTrue(doomed.any { it.id == "old-car" })
        assertTrue(doomed.any { it.id == "bulk" })
        assertFalse(doomed.any { it.id == "fresh-person" })
        assertTrue(daysOfStorageRemaining(10_000, 2_000) > 4)
        assertEquals(1, selectForArchive(segments, now, hotDays = 1).size)
        val manifest = evidenceManifest("yard", 10, byteArrayOf(1, 2, 3))
        assertEquals(64, manifest.sha256.length)
        assertEquals(3, manifest.bytes)
    }

    @Test
    fun s3SignatureIsStable() {
        val signed = signS3Put(
            bucket = "clips",
            region = "us-east-1",
            objectKey = "yard/clip.bin",
            payload = "hello".toByteArray(),
            accessKey = "AKIAEXAMPLE",
            secretKey = "secret",
            amzDate = "20261202T030000Z",
            dateStamp = "20261202",
        )
        assertTrue(signed.canonicalRequest.startsWith("PUT\n/yard/clip.bin\n"))
        assertTrue(signed.authorization.contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date"))
        assertEquals(64, signed.signature.length)
        val again = signS3Put(
            "clips", "us-east-1", "yard/clip.bin", "hello".toByteArray(),
            "AKIAEXAMPLE", "secret", "20261202T030000Z", "20261202",
        )
        assertEquals(signed.signature, again.signature)
    }

    @Test
    fun parsesFrigateStatsReviewsAndEvents() {
        val stats = parseFrigateStats(
            """
            {"cameras":{"yard":{"camera_fps":5.0,"connection_quality":"excellent"},"dock":{"camera_fps":0.0,"connection_quality":"unusable"}},
             "detectors":{"hailo":{"pid":42,"inference_speed":8.2}},
             "service":{"version":"0.16.0","storage":{"/media/frigate/recordings":{"total":1000,"used":400,"free":600},"/dev/shm":{"total":64}}}}
            """.trimIndent(),
        )
        assertEquals("0.16.0", stats.version)
        assertEquals(listOf("dock"), stats.offlineCameras)
        assertTrue(stats.detectorOk)
        assertEquals(600.0, stats.storageFreeMb!!, 0.01)

        val reviews = parseReviews(
            """
            [{"id":"abc","camera":"yard","start_time":"2026-12-01T23:42:00Z","severity":"alert","thumb_path":"/clips/a.jpg",
              "data":{"objects":["person"],"sub_labels":[],"zones":["back_door"],"score":0.91}}]
            """.trimIndent(),
            nodeId = "pi-1",
            siteId = "oak",
        )
        assertEquals(1, reviews.size)
        assertEquals("person", reviews[0].label)
        assertEquals(listOf("back_door"), reviews[0].zones)
        assertEquals(Instant.parse("2026-12-01T23:42:00Z").toEpochMilli(), reviews[0].atMs)

        val event = parseFrigateEventPayload(
            """{"type":"new","after":{"id":"e1","camera":"yard","label":"car","start_time":1700000000.0,"current_zones":["drive"],"top_score":0.5,"box":[0.1,0.2,0.4,0.6]}}""",
            "pi-1", "oak",
        )
        assertNotNull(event)
        assertEquals("car", event!!.label)
        assertEquals(0.4f, event.box!!.right)

        val ws = parseWsEnvelope("""{"topic":"reviews","payload":{"id":"abc"}}""")
        assertEquals("reviews", ws?.first)
        assertTrue(ws?.second?.contains("abc") == true)
    }

    @Test
    fun liveUrlsPreferTheSubstreamAndRtsp() {
        val node = FrigateNode(id = "pi", siteId = "oak", name = "Yard Pi", host = "192.168.1.40", cameraName = "yard")
        val live = liveEndpoints(node, "yard", lowBandwidth = true)
        assertEquals("rtsp://192.168.1.40:8554/yard_sub", live.rtsp)
        assertTrue(live.mseWebSocket.contains("/live/mse/api/ws?src=yard_sub"))
        assertTrue(live.webrtcWebSocket.contains("/live/webrtc/api/ws?src=yard_sub"))
        assertEquals(TransportSupport.PLAYABLE, transportSupport("rtsp"))
        assertEquals(TransportSupport.SCAFFOLDED, transportSupport("webrtc"))
        assertTrue(webrtcSignal("webrtc/offer", "sdp").contains("webrtc/offer"))
    }

    @Test
    fun brandTemplatesMatchFrigateWizardAndPlanSubstreams() {
        val dahua = CameraDraft("yard", Ownership.CUSTOMER, CameraBrand.DAHUA, "10.0.0.8", "admin", "secret")
        assertEquals(
            "rtsp://admin:secret@10.0.0.8:554/cam/realmonitor?channel=1&subtype=0",
            candidateUrls(dahua).first(),
        )
        assertTrue(candidateUrls(dahua)[1].contains("subtype=1"))
        val hik = CameraDraft("door", Ownership.INSTALLED, CameraBrand.HIKVISION, "10.0.0.9", "admin", "p@ss")
        assertTrue(candidateUrls(hik).first().contains("admin:p%40ss@10.0.0.9"))
        assertTrue(candidateUrls(hik)[1].contains("/102"))
        val reolink = CameraDraft(
            "gate", Ownership.CUSTOMER, CameraBrand.REOLINK, "10.0.0.10", "admin", "pw",
            reolinkProtocol = ReolinkProtocol.HTTP_FLV,
        )
        assertTrue(candidateUrls(reolink).first().contains("channel0_main.bcs"))
        assertTrue(candidateUrls(reolink)[1].contains("channel0_ext.bcs"))
        assertEquals(CameraBrand.DAHUA, inferBrand("rtsp://x/cam/realmonitor?channel=1&subtype=0"))

        val main = StreamProbe("rtsp://main", true, "h264", "aac", 2560, 1440, 15.0)
        val sub = StreamProbe("rtsp://sub", true, "hevc", "aac", 640, 360, 5.0)
        val plan = buildCameraPlan(dahua, main, sub)
        assertEquals(DetectPath.SUBSTREAM, plan.detectPath)
        assertEquals(640, plan.detectWidth)
        assertEquals(360, plan.detectHeight)
        assertEquals(5, plan.detectFps)
        assertEquals("preset-rpi-64-h265", plan.hwaccelArgs)
        assertTrue(plan.frigateYaml.contains("roles:\n            - detect"))
        assertTrue(plan.frigateYaml.contains("preset-rpi-64-h265"))
        assertTrue(plan.gotchas.any { it.code == "fps-on-camera" })
        assertEquals(Compatibility.WARN, plan.compatibility)
        assertEquals(Ownership.CUSTOMER, plan.ownership)
        assertTrue(redactUrl(plan.mainUrl).contains(":***@"))
    }

    @Test
    fun missingSubstreamFallsBackAndFlagsCpuOrHevc() {
        val draft = CameraDraft("lot", Ownership.INSTALLED, CameraBrand.OTHER, "10.0.0.5", customMainUrl = "rtsp://10.0.0.5/main")
        val h264 = buildCameraPlan(draft, StreamProbe("rtsp://10.0.0.5/main", true, "h264", "pcmu", 1920, 1080, 20.0), null)
        assertEquals(DetectPath.TRANSCODE, h264.detectPath)
        assertTrue(h264.gotchas.any { it.code == "transcode-cpu" })
        assertTrue(h264.gotchas.any { it.code == "audio-not-aac" })
        assertNull(h264.hwaccelArgs)

        val hevcDraft = draft.copy(customMainUrl = "rtsp://10.0.0.5/hevc")
        val hevc = buildCameraPlan(
            hevcDraft,
            StreamProbe("rtsp://10.0.0.5/hevc", true, "hevc", "aac", 1920, 1080, 15.0),
            StreamProbe("rtsp://10.0.0.5/missing", false, error = "404"),
        )
        assertEquals(DetectPath.MAIN_DOWNSCALED, hevc.detectPath)
        assertEquals("preset-rpi-64-h265", hevc.hwaccelArgs)
        assertTrue(hevc.gotchas.any { it.code == "hevc-live" })
        assertTrue(hevc.frigateYaml.contains("${hevc.cameraName}_live"))

        val mismatched = buildCameraPlan(
            CameraDraft("wide", Ownership.CUSTOMER, CameraBrand.AXIS, "10.0.0.7", "root", "pw"),
            StreamProbe("m", true, "h264", "aac", 1920, 1080, 5.0),
            StreamProbe("s", true, "h264", null, 640, 480, 5.0),
        )
        assertTrue(mismatched.gotchas.any { it.code == "aspect-mismatch" })

        val wifi = buildCameraPlan(
            CameraDraft("wifi", Ownership.CUSTOMER, CameraBrand.TPLINK, "10.0.0.3", "admin", "pw", link = LinkType.WIFI),
            null,
            null,
        )
        assertTrue(wifi.gotchas.any { it.code == "wifi" })
        assertEquals(DetectPath.SUBSTREAM, wifi.detectPath)

        val blocked = buildCameraPlan(
            CameraDraft("bad", Ownership.CUSTOMER, CameraBrand.FOSCAM, "10.0.0.4", "admin", "pw"),
            StreamProbe("rtsp://bad", false, error = "timeout"),
            null,
        )
        assertEquals(Compatibility.BLOCKED, blocked.compatibility)
    }

    @Test
    fun onboardingGateSearchAndAsk() {
        val draft = CameraDraft("yard", Ownership.CUSTOMER, CameraBrand.DAHUA, "", siteId = "", nodeId = "")
        assertNotNull(onboardingBlocker(OnboardingStep.SITE_AND_NODE, draft, false))
        val ready = draft.copy(siteId = "oak", nodeId = "pi", host = "10.0.0.8")
        assertNull(onboardingBlocker(OnboardingStep.CREDENTIALS, ready, false))
        assertNotNull(onboardingBlocker(OnboardingStep.PROBE, ready, false))
        assertNull(onboardingBlocker(OnboardingStep.PROBE, ready, true))

        val events = listOf(
            stored("1", "person", Severity.NOTICE, 1_000, "person at back door at 11:42 PM"),
            stored("2", "package", Severity.INFO, 2_000, "package at front door at 4:10 PM"),
        )
        assertEquals(0, searchEvents(events, "red truck").size)
        assertEquals(1, searchEvents(events, "package front").size)
        assertTrue(askAboutEvents("when was the last package delivered?", events, 10_000).contains("package"))
        assertTrue(askAboutEvents("how many people came through today?", events, 10_000).contains("people"))
    }

    @Test
    fun healthFlagsAndFileMirror() {
        val flags = cameraHealthFlags(lastFrameMs = 0, nowMs = 30_000, fps = 0.0, expectedFps = 5.0, freeFraction = 0.05, changedFraction = 0.95f)
        assertTrue(flags.any { it.code == "offline" })
        assertTrue(flags.any { it.code == "storage-low" })
        assertTrue(flags.any { it.code == "tamper" })
        val dir = kotlin.io.path.createTempDirectory("mirror").toFile()
        val store = FileBlobStore("sd", dir)
        val put = store.put("a.bin", byteArrayOf(9, 9))
        assertTrue(put.ok)
        assertTrue(store.health().ok)
    }

    private fun stored(id: String, label: String, severity: Severity, at: Long, summary: String) = StoredEvent(
        id = id,
        nodeId = "n",
        siteId = "s",
        camera = "yard",
        label = label,
        place = "back door",
        score = 0.9f,
        severity = severity,
        atMs = at,
        summary = summary,
        allowed = true,
    )
}
