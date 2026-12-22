package com.boldreminders.bold_reminders

import kotlin.math.abs

/**
 * The scheduling rules, with no Android calls so they can be unit tested on a
 * plain JVM (see android/app/src/test). CalendarSync reads the calendar and
 * feeds this; AlarmScheduler performs the resulting changes.
 *
 * Ids: a start alarm uses its start minute (positive); a wrap-up alarm uses the
 * negative of its own minute, so the two never clash and the same bookkeeping
 * sets ("already rang", "already seen") work for both.
 */
object AlarmPlanner {
    const val LATE_LIMIT_MS = 5 * 60 * 1000L
    const val WRAP_BEFORE_MS = 5 * 60 * 1000L
    private const val MINUTE_MS = 60_000L

    data class Inst(
        val begin: Long, val end: Long, val title: String, val calName: String, val key: String
    ) {
        /** Events on a "Deep work" calendar get a wrap-up alarm before they end. */
        val isDeepWork: Boolean get() = calName.lowercase().contains("deep work")
    }

    data class Plan(
        /** Alarms that should exist now, by id. */
        val wanted: Map<Int, PendingAlarm>,
        /** Ids first seen this run (to remember so a skip is logged once). */
        val seen: Set<Int>,
        /** Log lines for events that arrived too late to ring. */
        val skippedLogs: List<String>,
    )

    fun startId(begin: Long): Int = (begin / MINUTE_MS).toInt()
    fun wrapId(end: Long): Int = -(((end - WRAP_BEFORE_MS) / MINUTE_MS).toInt())

    fun plan(
        instances: List<Inst>,
        now: Long,
        fired: Set<Int>,
        seenBefore: Set<Int>,
        timeText: (Long) -> String = { it.toString() },
    ): Plan {
        val wanted = mutableMapOf<Int, PendingAlarm>()
        val seen = mutableSetOf<Int>()
        val logs = mutableListOf<String>()

        // On time: ring then. A little late: ring now, once. Too late: skip, log once.
        fun consider(id: Int, at: Long, title: String, detail: String, kind: String, endAt: Long, what: String) {
            if (id in fired) return
            when {
                at >= now -> wanted[id] = PendingAlarm(id, title, at, detail, kind, endAt)
                at >= now - LATE_LIMIT_MS ->
                    wanted[id] = PendingAlarm(id, title, now + 3_000L, detail, kind, endAt)
                id !in seenBefore && id !in seen -> {
                    seen.add(id)
                    val late = (now - at) / MINUTE_MS
                    logs.add("Not rung, arrived $late min late: $what$title (${timeText(at)})")
                }
            }
        }

        // One start alarm per start minute, duplicates (same event on two calendars) merged.
        instances.distinctBy { it.key }.groupBy { startId(it.begin) }.forEach { (id, items) ->
            consider(
                id, items.first().begin,
                items.map { it.title }.distinct().joinToString(" + "),
                items.map { it.calName }.distinct().joinToString(", "),
                AlarmStore.KIND_EVENT, 0L, ""
            )
        }

        // One wrap-up alarm per minute, Deep work events only, and none for
        // events too short to have a "5 minutes before the end".
        instances
            .filter { it.isDeepWork && it.end - WRAP_BEFORE_MS > it.begin }
            .distinctBy { it.key }
            .groupBy { wrapId(it.end) }
            .forEach { (id, items) ->
                val endAt = items.minOf { it.end }
                consider(
                    id, endAt - WRAP_BEFORE_MS,
                    items.map { it.title }.distinct().joinToString(" + "),
                    items.map { it.calName }.distinct().joinToString(", "),
                    AlarmStore.KIND_WRAP, endAt, "wrap-up: "
                )
            }

        seen.addAll(wanted.keys)
        return Plan(wanted, seen, logs)
    }

    data class Diff(val cancel: List<PendingAlarm>, val schedule: List<PendingAlarm>)

    /** What to cancel and what to (re)schedule so [current] becomes [wanted]. */
    fun diff(current: Map<Int, PendingAlarm>, wanted: Map<Int, PendingAlarm>): Diff {
        val cancel = current.filterKeys { it !in wanted }.values.toList()
        val schedule = wanted.values.filter { a ->
            val e = current[a.id]
            // Same minute, same titles -> leave it. (A late "ring now" alarm keeps its first time.)
            e == null || e.title != a.title || e.detail != a.detail || e.kind != a.kind || e.endAt != a.endAt
        }
        return Diff(cancel, schedule)
    }

    data class Restore(val reschedule: List<PendingAlarm>, val missed: List<PendingAlarm>)

    /** After a reboot / update / clock change: what to re-register and what was missed. */
    fun restore(pending: List<PendingAlarm>, now: Long): Restore =
        Restore(pending.filter { it.at > now }, pending.filter { it.at <= now })

    /** Keep only bookkeeping ids newer than [oldestMinute]; wrap ids are negative minutes. */
    fun prune(ids: Set<Int>, oldestMinute: Int, keep: (Int) -> Boolean = { false }): Set<Int> =
        ids.filter { abs(it) >= oldestMinute || keep(it) }.toSet()
}
