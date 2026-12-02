package ai.frigate.nvr

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

data class TimeWindow(val fromMs: Long, val toMs: Long)

/** Last completed overnight window: 20:00 to 08:00 in [zone]. */
fun overnightWindow(nowMs: Long, zone: ZoneId): TimeWindow {
    val now = Instant.ofEpochMilli(nowMs).atZone(zone)
    val today8 = now.toLocalDate().atTime(8, 0).atZone(zone)
    val end = if (now.isBefore(today8)) today8.minusDays(1) else today8
    val start = end.toLocalDate().minusDays(1).atTime(20, 0).atZone(zone)
    // When now is after 08:00, the window that just ended is yesterday 20:00 -> today 08:00.
    // When now is before 08:00, that window is still open, so report the previous one:
    // day-before 20:00 -> yesterday 08:00. The branch above already steps end back a day.
    return TimeWindow(start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli())
}

fun recapWindowContaining(at: ZonedDateTime): TimeWindow {
    val hour = at.hour
    val endDate = if (hour < 8) at.toLocalDate() else at.toLocalDate().plusDays(1)
    // An event at 23:00 belongs to the window that ends the next day at 08:00.
    // An event at 02:00 belongs to the window that ends today at 08:00.
    val end = endDate.atTime(8, 0).atZone(at.zone)
    val start = end.minusHours(12)
    return TimeWindow(start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli())
}

class RecapBuilder {
    fun build(
        events: List<StoredEvent>,
        fromMs: Long,
        toMs: Long,
        maxHighlights: Int = 6,
        id: String = "recap-$fromMs",
        createdMs: Long = toMs,
    ): DailyRecap {
        val windowed = events.filter { it.allowed && it.atMs in fromMs until toMs }.sortedBy { it.atMs }
        val counts = windowed.groupingBy { it.label }.eachCount()
        val urgent = windowed.count { it.severity == Severity.URGENT }
        val highlights = windowed
            .sortedWith(compareByDescending<StoredEvent> { it.severity.ordinal }.thenByDescending { it.atMs })
            .distinctBy { it.label to it.place }
            .take(maxHighlights)
            .map {
                RecapHighlight(it.id, it.summary, it.snapshotPath, it.atMs, it.severity)
            }
        val headline = buildHeadline(counts, urgent)
        return DailyRecap(
            id = id,
            fromMs = fromMs,
            toMs = toMs,
            headline = headline,
            countsByLabel = counts,
            highlights = highlights,
            urgentCount = urgent,
            createdMs = createdMs,
        )
    }

    private fun buildHeadline(counts: Map<String, Int>, urgent: Int): String {
        if (counts.isEmpty()) return "Overnight was quiet. No allowed events."
        val parts = counts.entries.sortedByDescending { it.value }.joinToString(", ") { (label, n) ->
            val noun = if (n == 1) label else "${label}s"
            "$n $noun"
        }
        val urgentText = if (urgent == 0) "Nothing was marked urgent." else "$urgent urgent."
        return "Overnight: $parts. $urgentText"
    }
}
