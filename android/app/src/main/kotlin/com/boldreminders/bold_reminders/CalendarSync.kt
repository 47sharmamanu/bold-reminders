package com.boldreminders.bold_reminders

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import kotlin.math.abs

/**
 * Reads the calendars already synced to the phone (Android Calendar Provider)
 * and keeps one alarm per start minute for the next 48 hours.
 *
 * Rules:
 *  - only the calendars picked in Settings (default: names containing
 *    "meeting" or "deep work")
 *  - skip all-day, cancelled and declined events
 *  - same event on two calendars -> one alarm (merged on its iCal UID)
 *  - events at the same minute -> one alarm listing all of them
 *  - moved event -> old alarm cancelled, new one created
 *  - event first seen more than 5 minutes after its start -> skipped and logged
 *  - an alarm that already rang is never rescheduled
 *  - Deep work wrap-up: events on a calendar named "Deep work…" also get a second
 *    alarm [WRAP_BEFORE_MS] before they end, even when another event follows right
 *    after. Its id is the negative of its minute, so it never clashes with a
 *    start alarm, and the fired / seen bookkeeping works the same way.
 */
object CalendarSync {
    const val TEST_ALARM_ID = 1
    const val TEST_WRAP_ID = 2
    fun isTest(id: Int) = id == TEST_ALARM_ID || id == TEST_WRAP_ID
    private const val WINDOW_MS = 48 * 60 * 60 * 1000L
    private const val LATE_LIMIT_MS = 5 * 60 * 1000L
    const val WRAP_BEFORE_MS = 5 * 60 * 1000L
    private const val LOOKBACK_MS = 60 * 60 * 1000L
    private const val KEEP_IDS_MS = 3 * 24 * 60 * 60 * 1000L

    private const val KEY_SELECTED = "selected_calendars"
    private const val KEY_CHOSEN = "calendars_chosen"
    const val KEY_FIRED = "fired_ids"
    private const val KEY_SEEN = "seen_ids"
    private const val KEY_LAST_SYNC = "last_sync_at"
    private const val KEY_LAST_ERROR = "last_sync_error"

    // Calendar Provider column names (string values of the CalendarContract constants)
    private const val C_ID = "_id"
    private const val C_NAME = "calendar_displayName"
    private const val C_ACCOUNT = "account_name"
    private const val C_COLOR = "calendar_color"
    private const val I_EVENT_ID = "event_id"
    private const val I_BEGIN = "begin"
    private const val I_END = "end"
    private const val I_TITLE = "title"
    private const val I_CAL_ID = "calendar_id"
    private const val I_ALL_DAY = "allDay"
    private const val I_STATUS = "eventStatus"
    private const val I_SELF_STATUS = "selfAttendeeStatus"
    private const val I_UID = "uid2445"
    private const val STATUS_CANCELED = 2
    private const val ATTENDEE_DECLINED = 2

    data class Cal(val id: Long, val name: String, val account: String, val color: Int)

    data class Summary(val upcoming: Int, val added: Int, val cancelled: Int, val skipped: Int, val error: String?)

    fun hasPermission(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    // ---------- calendars ----------

    fun calendars(ctx: Context): List<Cal> {
        if (!hasPermission(ctx)) return emptyList()
        val out = mutableListOf<Cal>()
        ctx.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(C_ID, C_NAME, C_ACCOUNT, C_COLOR),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                out.add(
                    Cal(
                        c.getLong(0),
                        c.getString(1) ?: "(no name)",
                        c.getString(2) ?: "",
                        if (c.isNull(3)) 0 else c.getInt(3),
                    )
                )
            }
        }
        return out.sortedWith(compareBy({ it.account.lowercase() }, { it.name.lowercase() }))
    }

    fun selectedIds(ctx: Context): Set<Long> {
        val p = AlarmStore.prefs(ctx)
        if (p.getBoolean(KEY_CHOSEN, false)) {
            return (p.getStringSet(KEY_SELECTED, emptySet()) ?: emptySet())
                .mapNotNull { it.toLongOrNull() }.toSet()
        }
        // Default until the user picks: the work calendars.
        return calendars(ctx).filter {
            val n = it.name.lowercase()
            n.contains("meeting") || n.contains("deep work")
        }.map { it.id }.toSet()
    }

    fun setSelected(ctx: Context, ids: Set<Long>) {
        AlarmStore.prefs(ctx).edit()
            .putBoolean(KEY_CHOSEN, true)
            .putStringSet(KEY_SELECTED, ids.map { it.toString() }.toSet())
            .apply()
    }

    fun lastSyncAt(ctx: Context): Long = AlarmStore.prefs(ctx).getLong(KEY_LAST_SYNC, 0L)
    fun lastError(ctx: Context): String? = AlarmStore.prefs(ctx).getString(KEY_LAST_ERROR, null)

    // ---------- sync ----------

    private data class Inst(
        val begin: Long, val end: Long, val title: String, val calName: String, val key: String
    ) {
        /** Events on a "Deep work" calendar get a wrap-up alarm before they end. */
        val isDeepWork: Boolean get() = calName.lowercase().contains("deep work")
    }

    @Synchronized
    fun sync(ctx: Context, trigger: String): Summary {
        val now = System.currentTimeMillis()
        val p = AlarmStore.prefs(ctx)

        if (!hasPermission(ctx)) {
            val msg = "Calendar access not allowed"
            if (lastError(ctx) != msg) AlarmStore.log(ctx, "error", "Sync stopped: $msg")
            p.edit().putString(KEY_LAST_ERROR, msg).apply()
            return Summary(0, 0, 0, 0, msg)
        }

        val calIds = selectedIds(ctx)
        val calNames = calendars(ctx).associate { it.id to it.name }
        val instances = if (calIds.isEmpty()) emptyList() else readInstances(ctx, now - LOOKBACK_MS, now + WINDOW_MS, calIds, calNames)

        val fired = AlarmStore.idSet(ctx, KEY_FIRED)
        val seen = AlarmStore.idSet(ctx, KEY_SEEN)

        // One alarm per start minute, duplicates merged.
        val groups = instances
            .distinctBy { it.key }
            .groupBy { (it.begin / 60_000L).toInt() }

        val wanted = mutableMapOf<Int, PendingAlarm>()
        var skipped = 0

        // Decides whether an alarm due at [at] is wanted: on time, a little late
        // (rings now, once), or too late (skipped and logged once).
        fun consider(id: Int, at: Long, title: String, detail: String, kind: String, endAt: Long, what: String) {
            if (id in fired) return
            when {
                at >= now -> wanted[id] = PendingAlarm(id, title, at, detail, kind, endAt)
                at >= now - LATE_LIMIT_MS -> {
                    // Arrived a little late: ring now (once).
                    wanted[id] = PendingAlarm(id, title, now + 3_000L, detail, kind, endAt)
                }
                id !in seen -> {
                    skipped++
                    seen.add(id)
                    val late = (now - at) / 60_000L
                    AlarmStore.log(ctx, "skipped", "Not rung, arrived $late min late: $what$title (${AlarmStore.timeText(at)})")
                }
            }
        }

        for ((id, items) in groups) {
            val begin = items.first().begin
            val title = items.map { it.title }.distinct().joinToString(" + ")
            val detail = items.map { it.calName }.distinct().joinToString(", ")
            consider(id, begin, title, detail, AlarmStore.KIND_EVENT, 0L, "")
        }

        // Wrap-up alarms: one per minute, Deep work events only, never for
        // events too short to have a "5 minutes before the end".
        val wrapGroups = instances
            .filter { it.isDeepWork && it.end - WRAP_BEFORE_MS > it.begin }
            .distinctBy { it.key }
            .groupBy { -(((it.end - WRAP_BEFORE_MS) / 60_000L).toInt()) }
        for ((id, items) in wrapGroups) {
            val endAt = items.minOf { it.end }
            val wrapAt = endAt - WRAP_BEFORE_MS
            val title = items.map { it.title }.distinct().joinToString(" + ")
            val detail = items.map { it.calName }.distinct().joinToString(", ")
            consider(id, wrapAt, title, detail, AlarmStore.KIND_WRAP, endAt, "wrap-up: ")
        }

        // Diff against what is scheduled (the test alarm is left alone).
        val current = AlarmStore.pending(ctx).filter { !isTest(it.id) }.associateBy { it.id }
        var cancelled = 0
        for ((id, a) in current) {
            if (id !in wanted) {
                AlarmScheduler.cancel(ctx, id)
                cancelled++
                if (a.at > now) AlarmStore.log(ctx, "sync", "Alarm removed: ${a.title} (${AlarmStore.timeText(a.at)})")
            }
        }
        var added = 0
        for ((id, a) in wanted) {
            val existing = current[id]
            // Same minute, same titles -> leave it. (A late "ring now" alarm keeps its first time.)
            if (existing == null || existing.title != a.title || existing.detail != a.detail ||
                existing.kind != a.kind || existing.endAt != a.endAt
            ) {
                if (AlarmScheduler.schedule(ctx, id, a.title, a.at, a.detail, a.kind, a.endAt) && existing == null) added++
            }
            seen.add(id)
        }

        // Prune old bookkeeping.
        val oldest = ((now - KEEP_IDS_MS) / 60_000L).toInt()
        // Wrap-up ids are negative minutes, so compare their absolute value.
        AlarmStore.saveIdSet(ctx, KEY_SEEN, seen.filter { abs(it) >= oldest }.toSet())
        AlarmStore.saveIdSet(ctx, KEY_FIRED, fired.filter { abs(it) >= oldest || isTest(it) }.toSet())

        p.edit().putLong(KEY_LAST_SYNC, now).remove(KEY_LAST_ERROR).apply()

        if (added > 0 || cancelled > 0 || trigger == "manual" || trigger == "restart" || trigger == "first run") {
            AlarmStore.log(
                ctx, "sync",
                "Sync ($trigger): ${wanted.size} upcoming, $added added, $cancelled removed"
            )
        }
        return Summary(wanted.size, added, cancelled, skipped, null)
    }

    private fun readInstances(
        ctx: Context, from: Long, to: Long, calIds: Set<Long>, calNames: Map<Long, String>
    ): List<Inst> {
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, from)
            ContentUris.appendId(it, to)
        }.build()
        val selection = "$I_CAL_ID IN (${calIds.joinToString(",")})"
        val out = mutableListOf<Inst>()
        ctx.contentResolver.query(
            uri,
            arrayOf(I_EVENT_ID, I_BEGIN, I_TITLE, I_CAL_ID, I_ALL_DAY, I_STATUS, I_SELF_STATUS, I_UID, I_END),
            selection, null, "$I_BEGIN ASC"
        )?.use { c ->
            while (c.moveToNext()) {
                val allDay = !c.isNull(4) && c.getInt(4) != 0
                val status = if (c.isNull(5)) -1 else c.getInt(5)
                val self = if (c.isNull(6)) -1 else c.getInt(6)
                if (allDay || status == STATUS_CANCELED || self == ATTENDEE_DECLINED) continue
                val begin = c.getLong(1)
                val end = if (c.isNull(8)) begin else c.getLong(8)
                val title = c.getString(2)?.takeIf { it.isNotBlank() } ?: "(no title)"
                val calName = calNames[c.getLong(3)] ?: ""
                val uid = c.getString(7)
                val key = if (!uid.isNullOrBlank()) "$uid|$begin" else "$title|$begin"
                out.add(Inst(begin, end, title, calName, key))
            }
        }
        return out
    }
}
