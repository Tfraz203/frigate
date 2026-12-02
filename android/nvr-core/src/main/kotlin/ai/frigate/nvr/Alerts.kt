package ai.frigate.nvr

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val TIME_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.US)

fun weekdayOf(day: java.time.DayOfWeek): Weekday = when (day) {
    java.time.DayOfWeek.MONDAY -> Weekday.MON
    java.time.DayOfWeek.TUESDAY -> Weekday.TUE
    java.time.DayOfWeek.WEDNESDAY -> Weekday.WED
    java.time.DayOfWeek.THURSDAY -> Weekday.THU
    java.time.DayOfWeek.FRIDAY -> Weekday.FRI
    java.time.DayOfWeek.SATURDAY -> Weekday.SAT
    java.time.DayOfWeek.SUNDAY -> Weekday.SUN
}

fun ScheduleWindow.contains(at: ZonedDateTime): Boolean {
    if (weekdayOf(at.dayOfWeek) !in days) return false
    val minute = at.hour * 60 + at.minute
    if (startMinute == endMinute) return true
    return if (endMinute > startMinute) {
        minute in startMinute until endMinute
    } else {
        minute >= startMinute || minute < endMinute
    }
}

fun plainEnglish(label: String, place: String, atMs: Long, zone: ZoneId): String {
    val time = TIME_FORMAT.format(Instant.ofEpochMilli(atMs).atZone(zone))
    return "${label.lowercase(Locale.US)} at ${friendlyPlace(place)} at $time"
}

private val PERSON_LABELS = setOf("person")
private val VEHICLE_LABELS = setOf("car", "vehicle", "truck", "bus", "motorcycle", "bicycle")

fun defaultSeverity(label: String, at: ZonedDateTime, restrictedZone: Boolean): Severity {
    val minute = at.hour * 60 + at.minute
    val night = minute >= 18 * 60 || minute < 7 * 60
    val key = label.lowercase(Locale.US)
    return when {
        key in PERSON_LABELS && (night || restrictedZone) -> Severity.URGENT
        key in PERSON_LABELS -> Severity.NOTICE
        key in VEHICLE_LABELS && night -> Severity.NOTICE
        else -> Severity.INFO
    }
}

data class RuleDecision(
    val allow: Boolean,
    val reason: String,
    val severity: Severity,
)

fun matchingZoneNames(event: IncomingEvent, zones: List<ZonePolygon>): List<String> {
    val named = event.zones.map { friendlyPlace(it) }
    val fromBox = zonesForBox(zones, event.camera, event.box).map { friendlyPlace(it) }
    return (named + fromBox).distinct()
}

fun decide(
    event: IncomingEvent,
    rules: List<AlertRule>,
    zones: List<ZonePolygon>,
    zoneId: ZoneId,
    knownSubjects: List<String> = emptyList(),
): RuleDecision {
    val at = Instant.ofEpochMilli(event.atMs).atZone(zoneId)
    val placeNames = matchingZoneNames(event, zones)
    val restricted = placeNames.isNotEmpty()
    val severity = defaultSeverity(event.label, at, restricted)
    val known = knownSubjects.map { it.lowercase(Locale.US) }
    val label = event.label.lowercase(Locale.US)
    val sub = event.subLabel?.lowercase(Locale.US)
    if (label in known || (sub != null && sub in known)) {
        return RuleDecision(false, "known subject", Severity.INFO)
    }
    if (event.score > 0f && rules.any { it.minScore > event.score && ruleCouldMatch(it, event, placeNames) }) {
        // minScore is enforced per matching rule below
    }
    val suppress = rules.filter { it.effect == RuleEffect.SUPPRESS && ruleMatches(it, event, placeNames, at) }
    if (suppress.isNotEmpty()) {
        return RuleDecision(false, "suppressed by ${suppress.first().name}", Severity.INFO)
    }
    val allows = rules.filter { it.effect == RuleEffect.ALLOW }
    if (allows.isNotEmpty()) {
        val hit = allows.filter { ruleMatches(it, event, placeNames, at) }
        if (hit.isEmpty()) {
            return RuleDecision(false, "outside schedule or zone", severity)
        }
        val override = hit.firstNotNullOfOrNull { it.severityOverride }
        return RuleDecision(true, hit.first().name, override ?: severity)
    }
    return RuleDecision(true, "no rules configured", severity)
}

private fun ruleCouldMatch(rule: AlertRule, event: IncomingEvent, placeNames: List<String>): Boolean {
    if (rule.labels.isNotEmpty() && event.label.lowercase(Locale.US) !in rule.labels.map { it.lowercase(Locale.US) }) {
        return false
    }
    if (rule.zoneNames.isNotEmpty() && rule.zoneNames.none { wanted ->
            placeNames.any { it.equals(friendlyPlace(wanted), ignoreCase = true) } ||
                event.zones.any { it.equals(wanted, ignoreCase = true) }
        }
    ) {
        return false
    }
    return true
}

private fun ruleMatches(
    rule: AlertRule,
    event: IncomingEvent,
    placeNames: List<String>,
    at: ZonedDateTime,
): Boolean {
    if (!ruleCouldMatch(rule, event, placeNames)) return false
    if (event.score > 0f && event.score < rule.minScore) return false
    if (rule.window != null && !rule.window.contains(at)) return false
    return true
}

fun toStoredEvent(
    event: IncomingEvent,
    decision: RuleDecision,
    zoneId: ZoneId,
): StoredEvent {
    val place = matchingZoneNames(event, emptyList()).firstOrNull()
        ?: event.zones.firstOrNull()?.let { friendlyPlace(it) }
        ?: event.camera
    val summary = plainEnglish(event.subLabel ?: event.label, place, event.atMs, zoneId)
    return StoredEvent(
        id = event.id,
        nodeId = event.nodeId,
        siteId = event.siteId,
        camera = event.camera,
        label = (event.subLabel ?: event.label).lowercase(Locale.US),
        place = friendlyPlace(place),
        score = event.score,
        zones = event.zones,
        severity = decision.severity,
        atMs = event.atMs,
        summary = summary,
        snapshotPath = event.snapshotPath,
        allowed = decision.allow,
        suppressReason = if (decision.allow) "" else decision.reason,
    )
}

fun ingestEvents(
    existing: List<StoredEvent>,
    incoming: List<IncomingEvent>,
    rules: List<AlertRule>,
    zones: List<ZonePolygon>,
    zoneId: ZoneId,
    knownSubjects: List<String>,
): List<StoredEvent> {
    val byId = existing.associateBy { it.id }.toMutableMap()
    for (event in incoming) {
        val placeNames = matchingZoneNames(event, zones)
        val decision = decide(event, rules, zones, zoneId, knownSubjects)
        val place = placeNames.firstOrNull() ?: event.zones.firstOrNull()?.let { friendlyPlace(it) } ?: event.camera
        val stored = toStoredEvent(event, decision, zoneId).copy(place = friendlyPlace(place))
        val summary = plainEnglish(event.subLabel ?: event.label, stored.place, event.atMs, zoneId)
        byId[event.id] = stored.copy(summary = summary)
    }
    return byId.values.sortedBy { it.atMs }
}

fun groupEvents(events: List<StoredEvent>, gapMs: Long = 120_000): List<GroupedAlert> {
    val groups = mutableListOf<MutableList<StoredEvent>>()
    for (event in events.filter { it.allowed }.sortedBy { it.atMs }) {
        val open = groups.lastOrNull { group ->
            val last = group.last()
            last.nodeId == event.nodeId &&
                last.camera == event.camera &&
                last.label == event.label &&
                last.place == event.place &&
                event.atMs - last.atMs <= gapMs
        }
        if (open != null) open.add(event) else groups.add(mutableListOf(event))
    }
    return groups.map { group ->
        val lead = group.maxBy { it.severity.ordinal }
        GroupedAlert(
            id = group.first().id,
            nodeId = lead.nodeId,
            siteId = lead.siteId,
            camera = lead.camera,
            label = lead.label,
            place = lead.place,
            severity = lead.severity,
            summary = lead.summary,
            count = group.size,
            startMs = group.first().atMs,
            endMs = group.last().atMs,
            snapshotPath = group.last().snapshotPath ?: lead.snapshotPath,
            eventIds = group.map { it.id },
        )
    }
}

fun dueEscalations(
    alert: GroupedAlert,
    steps: List<EscalationStep>,
    nowMs: Long,
): List<EscalationStep> {
    if (alert.acknowledged) return emptyList()
    val age = (nowMs - alert.endMs) / 1000
    return steps.filter { age >= it.afterSeconds }
}

fun presetAfterHours(id: String = "after-hours"): AlertRule = AlertRule(
    id = id,
    name = "After hours",
    effect = RuleEffect.ALLOW,
    window = ScheduleWindow(
        days = Weekday.entries,
        startMinute = 18 * 60,
        endMinute = 7 * 60,
    ),
    labels = listOf("person"),
)

fun presetWeekends(id: String = "weekends"): AlertRule = AlertRule(
    id = id,
    name = "Weekends",
    effect = RuleEffect.ALLOW,
    window = ScheduleWindow(
        days = listOf(Weekday.SAT, Weekday.SUN),
        startMinute = 0,
        endMinute = 24 * 60,
    ),
)

fun presetStaffQuiet(id: String = "staff-shift"): AlertRule = AlertRule(
    id = id,
    name = "Quiet during staff shift",
    effect = RuleEffect.SUPPRESS,
    window = ScheduleWindow(
        days = listOf(Weekday.MON, Weekday.TUE, Weekday.WED, Weekday.THU, Weekday.FRI),
        startMinute = 8 * 60,
        endMinute = 17 * 60,
    ),
)

fun validateRule(rule: AlertRule): List<String> {
    val errors = mutableListOf<String>()
    if (rule.name.isBlank()) errors.add("Rule needs a name")
    val window = rule.window
    if (window != null) {
        if (window.days.isEmpty()) errors.add("Pick at least one day")
        if (window.startMinute !in 0..1440 || window.endMinute !in 0..1440) {
            errors.add("Schedule minutes must be between 0 and 1440")
        }
    }
    return errors
}

fun validateZone(zone: ZonePolygon): List<String> {
    val errors = mutableListOf<String>()
    if (zone.name.isBlank()) errors.add("Zone needs a name")
    if (zone.points.size < 3) errors.add("A zone needs at least 3 points")
    return errors
}

data class WebhookPayload(
    val type: String,
    val summary: String,
    val severity: String,
    val camera: String,
    val siteId: String,
    val atMs: Long,
    val count: Int,
)

fun webhookPayload(alert: GroupedAlert): WebhookPayload = WebhookPayload(
    type = "frigate.alert",
    summary = alert.summary,
    severity = alert.severity.name.lowercase(Locale.US),
    camera = alert.camera,
    siteId = alert.siteId,
    atMs = alert.startMs,
    count = alert.count,
)

fun searchEvents(events: List<StoredEvent>, query: String): List<StoredEvent> {
    val terms = query.lowercase(Locale.US).split(Regex("\\s+")).filter { it.isNotBlank() && it !in STOP }
    if (terms.isEmpty()) return events
    return events.filter { event ->
        val hay = "${event.summary} ${event.label} ${event.place} ${event.camera}".lowercase(Locale.US)
        terms.all { hay.contains(it) }
    }
}

private val STOP = setOf("the", "a", "an", "at", "on", "in", "of", "yesterday", "afternoon", "morning")

fun askAboutEvents(question: String, events: List<StoredEvent>, nowMs: Long): String {
    val q = question.lowercase(Locale.US)
    val allowed = events.filter { it.allowed }
    val people = allowed.filter { it.label == "person" }
    if (q.contains("how many") && q.contains("people")) {
        val today = people.count { nowMs - it.atMs in 0..(24 * 3600 * 1000) }
        return "$today people in the last 24 hours."
    }
    if (q.contains("package") || q.contains("deliver")) {
        val hit = allowed.lastOrNull { it.label.contains("package") || it.summary.contains("package") || it.label == "delivery" }
        return if (hit == null) "No package delivery is in the saved events." else "Last package: ${hit.summary}"
    }
    if (q.contains("last") && q.contains("person")) {
        val hit = people.maxByOrNull { it.atMs }
        return if (hit == null) "No person events saved." else "Last person: ${hit.summary}"
    }
    val found = searchEvents(allowed, question)
    return if (found.isEmpty()) "Nothing in the saved events matches that." else found.takeLast(3).joinToString("; ") { it.summary }
}
