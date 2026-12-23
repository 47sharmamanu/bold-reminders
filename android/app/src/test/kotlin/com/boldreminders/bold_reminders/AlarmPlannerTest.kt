package com.boldreminders.bold_reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmPlannerTest {
    private val min = 60_000L
    private val t0 = 29_000_000L * min // a round minute
    private fun at(m: Int) = t0 + m * min

    private val deepCal = 1L
    private val meetCal = 2L

    private fun deep(title: String, from: Int, to: Int, key: String = title) =
        AlarmPlanner.Inst(at(from), at(to), title, "Deep work", "$key|${at(from)}", deepCal)

    private fun meeting(title: String, from: Int, to: Int) =
        AlarmPlanner.Inst(at(from), at(to), title, "Meetings", "$title|${at(from)}", meetCal)

    // Default setup: both calendars ring at start; only Deep work gets a 5 minute wrap-up.
    private fun plan(
        items: List<AlarmPlanner.Inst>, now: Int = 0,
        fired: Set<Int> = emptySet(), seen: Set<Int> = emptySet(),
        startCals: Set<Long> = setOf(deepCal, meetCal),
        wrap: Map<Long, Int> = mapOf(deepCal to 5),
    ) = AlarmPlanner.plan(items, at(now), fired, seen, startCals, wrap) { it.toString() }

    private fun wraps(p: AlarmPlanner.Plan) = p.wanted.values.filter { it.kind == AlarmStore.KIND_WRAP }
    private fun starts(p: AlarmPlanner.Plan) = p.wanted.values.filter { it.kind == AlarmStore.KIND_EVENT }

    @Test fun wrapRingsFiveMinutesBeforeEnd() {
        val p = plan(listOf(deep("Focus", 10, 60)))
        val w = wraps(p).single()
        assertEquals(at(55), w.at)
        assertEquals(at(60), w.endAt)
        assertEquals("Focus", w.title)
        assertEquals(1, starts(p).size) // its start alarm is unchanged
        assertEquals(at(10), starts(p).single().at)
    }

    @Test fun wrapIdIsNegativeAndNeverClashesWithStartId() {
        val p = plan(listOf(deep("Focus", 10, 60)))
        assertTrue(wraps(p).single().id < 0)
        assertTrue(starts(p).single().id > 0)
        // a start alarm in the very minute the wrap-up rings has a different id
        val p2 = plan(listOf(deep("A", 10, 60), meeting("B", 55, 90)))
        assertEquals(2, p2.wanted.keys.filter { it == AlarmPlanner.wrapId(at(60)) || it == AlarmPlanner.startId(at(55)) }.size)
    }

    @Test fun onlyDeepWorkCalendarsGetAWrapUp() {
        val p = plan(listOf(meeting("Standup", 10, 60)))
        assertTrue(wraps(p).isEmpty())
        assertEquals(1, starts(p).size)
    }

    @Test fun anyCalendarCanBeSwitchedOnForWrapUp() {
        val p = plan(listOf(meeting("Standup", 10, 60)), wrap = mapOf(meetCal to 5))
        assertEquals(at(55), wraps(p).single().at)
    }

    @Test fun calendarSwitchedOffGetsNoWrapUp() {
        val p = plan(listOf(deep("Focus", 10, 60)), wrap = mapOf(deepCal to 0))
        assertTrue(wraps(p).isEmpty())
        assertEquals(1, starts(p).size)
    }

    @Test fun minutesBeforeEndIsPerCalendar() {
        val p = plan(
            listOf(deep("Focus", 10, 100), meeting("Review", 10, 100)),
            wrap = mapOf(deepCal to 10, meetCal to 15),
        )
        assertEquals(setOf(at(90), at(85)), wraps(p).map { it.at }.toSet())
        assertEquals(setOf(at(100)), wraps(p).map { it.endAt }.toSet())
    }

    @Test fun wrapUpWorksOnACalendarThatDoesNotRingAtStart() {
        val p = plan(
            listOf(deep("Focus", 10, 60)),
            startCals = emptySet(), wrap = mapOf(deepCal to 5),
        )
        assertTrue(starts(p).isEmpty())
        assertEquals(at(55), wraps(p).single().at)
    }

    @Test fun startAlarmsNeedTheCalendarToBeChosen() {
        val p = plan(listOf(meeting("Call", 10, 60)), startCals = setOf(deepCal), wrap = emptyMap())
        assertTrue(p.wanted.isEmpty())
    }

    @Test fun eventShorterThanTheChosenMinutesGetsNoWrapUp() {
        assertTrue(wraps(plan(listOf(deep("Short", 10, 25)), wrap = mapOf(deepCal to 15))).isEmpty())
        assertEquals(1, wraps(plan(listOf(deep("Ok", 10, 26)), wrap = mapOf(deepCal to 15))).size)
    }

    @Test fun changingTheMinutesMovesTheAlarm() {
        val before = plan(listOf(deep("Focus", 10, 60)), wrap = mapOf(deepCal to 5))
        val after = plan(listOf(deep("Focus", 10, 60)), wrap = mapOf(deepCal to 10))
        val diff = AlarmPlanner.diff(before.wanted, after.wanted)
        assertEquals(listOf(at(55)), diff.cancel.map { it.at })
        assertEquals(listOf(at(50)), diff.schedule.map { it.at })
    }

    @Test fun switchingTheCalendarOffRemovesItsPendingWrapUp() {
        val before = plan(listOf(deep("Focus", 10, 60)))
        val after = plan(listOf(deep("Focus", 10, 60)), wrap = mapOf(deepCal to 0))
        val diff = AlarmPlanner.diff(before.wanted, after.wanted)
        assertEquals(listOf(AlarmStore.KIND_WRAP), diff.cancel.map { it.kind })
        assertTrue(diff.schedule.isEmpty())
    }

    @Test fun eventsOfFiveMinutesOrLessGetNoWrapUp() {
        assertTrue(wraps(plan(listOf(deep("Tiny", 10, 15)))).isEmpty())
        assertTrue(wraps(plan(listOf(deep("Shorter", 10, 13)))).isEmpty())
        assertTrue(wraps(plan(listOf(deep("Zero", 10, 10)))).isEmpty())
    }

    @Test fun sixMinuteEventRingsOneMinuteAfterStart() {
        val p = plan(listOf(deep("Short", 10, 16)))
        assertEquals(at(11), wraps(p).single().at)
    }

    @Test fun backToBackDeepWorkBlocksEachGetTheirOwnWrapUp() {
        val p = plan(listOf(deep("A", 10, 60), deep("B", 60, 120)))
        val ws = wraps(p).sortedBy { it.at }
        assertEquals(listOf(at(55), at(115)), ws.map { it.at })
        assertEquals(2, starts(p).size) // 10:10 and 11:00 start alarms
    }

    @Test fun wrapUpStillRingsWhenAMeetingStartsAtTheEnd() {
        val p = plan(listOf(deep("Focus", 10, 60), meeting("Call", 60, 90)))
        assertEquals(at(55), wraps(p).single().at)
        assertEquals(setOf(at(10), at(60)), starts(p).map { it.at }.toSet())
    }

    @Test fun wrapUpAndStartInTheSameMinuteAreTwoAlarms() {
        val p = plan(listOf(deep("Focus", 10, 60), meeting("Call", 55, 90)))
        val w = wraps(p).single()
        val s = starts(p).single { it.at == at(55) }
        assertEquals(at(55), w.at)
        assertTrue(w.id != s.id)
    }

    @Test fun twoDeepWorkEventsEndingTogetherShareOneWrapUp() {
        val p = plan(listOf(deep("A", 10, 60), deep("B", 20, 60)))
        val w = wraps(p).single()
        assertEquals("A + B", w.title)
    }

    @Test fun sameEventOnTwoCalendarsRingsOnce() {
        val a = AlarmPlanner.Inst(at(10), at(60), "Focus", "Deep work", "uid1|${at(10)}", deepCal)
        val b = AlarmPlanner.Inst(at(10), at(60), "Focus", "Meetings", "uid1|${at(10)}", meetCal)
        val p = plan(listOf(a, b))
        assertEquals(1, wraps(p).size)
        assertEquals(1, starts(p).size)
    }

    @Test fun alreadyRungWrapUpIsNotScheduledAgain() {
        val id = AlarmPlanner.wrapId(at(60))
        val p = plan(listOf(deep("Focus", 10, 60)), now = 20, fired = setOf(id))
        assertTrue(wraps(p).isEmpty())
    }

    @Test fun wrapUpAlreadyPassedWhileEventStillRunning() {
        // 3 minutes late: rings now (a few seconds from now), once
        val late = plan(listOf(deep("Focus", 10, 60)), now = 58)
        assertEquals(at(58) + 3_000L, wraps(late).single().at)
        // 5 minutes late is still inside the limit
        assertEquals(1, wraps(plan(listOf(deep("Focus", 10, 60)), now = 60)).size)
        // after the event ended, nothing
        val over = plan(listOf(deep("Focus", 10, 60)), now = 61)
        assertTrue(wraps(over).isEmpty())
    }

    @Test fun veryLateWrapUpIsSkippedAndLoggedOnce() {
        val inst = listOf(deep("Focus", 10, 120)) // wrap at 115; now = 122 -> 7 min late
        val first = plan(inst, now = 122)
        assertTrue(wraps(first).isEmpty())
        assertEquals(1, first.skippedLogs.count { it.contains("wrap-up") })
        val again = plan(inst, now = 123, seen = first.seen)
        assertTrue(again.skippedLogs.none { it.contains("wrap-up") })
    }

    @Test fun movedEventCancelsOldWrapUpAndSchedulesTheNewOne() {
        val before = plan(listOf(deep("Focus", 10, 60)))
        val after = plan(listOf(deep("Focus", 10, 90)))
        val diff = AlarmPlanner.diff(before.wanted, after.wanted)
        assertEquals(listOf(at(55)), diff.cancel.filter { it.kind == AlarmStore.KIND_WRAP }.map { it.at })
        assertEquals(listOf(at(85)), diff.schedule.filter { it.kind == AlarmStore.KIND_WRAP }.map { it.at })
    }

    @Test fun cancelledOrDeletedEventRemovesBothAlarms() {
        val before = plan(listOf(deep("Focus", 10, 60)))
        val diff = AlarmPlanner.diff(before.wanted, plan(emptyList()).wanted)
        assertEquals(2, diff.cancel.size)
        assertTrue(diff.schedule.isEmpty())
    }

    @Test fun unchangedEventCausesNoChanges() {
        val p = plan(listOf(deep("Focus", 10, 60)))
        val diff = AlarmPlanner.diff(p.wanted, plan(listOf(deep("Focus", 10, 60))).wanted)
        assertTrue(diff.cancel.isEmpty())
        assertTrue(diff.schedule.isEmpty())
    }

    @Test fun renamedEventReschedulesWithNewTitle() {
        val before = plan(listOf(deep("Focus", 10, 60, key = "e1")))
        val after = plan(listOf(deep("Writing", 10, 60, key = "e1")))
        val diff = AlarmPlanner.diff(before.wanted, after.wanted)
        assertEquals(setOf("Writing"), diff.schedule.map { it.title }.toSet())
        assertEquals(2, diff.schedule.size)
        assertTrue(diff.cancel.isEmpty())
    }

    @Test fun lateRingNowAlarmKeepsItsFirstTime() {
        val existing = mapOf(
            AlarmPlanner.wrapId(at(60)) to
                PendingAlarm(AlarmPlanner.wrapId(at(60)), "Focus", at(58) + 3_000L, "Deep work", AlarmStore.KIND_WRAP, at(60))
        )
        val next = plan(listOf(deep("Focus", 10, 60)), now = 59).wanted.filterKeys { it < 0 }
        assertTrue(AlarmPlanner.diff(existing, next).schedule.isEmpty())
    }

    // ---- reboot / restore ----

    @Test fun rebootReRegistersFutureAlarmsAndFlagsPastOnesAsMissed() {
        val p = plan(listOf(deep("Focus", 10, 60)))
        val r = AlarmPlanner.restore(p.wanted.values.toList(), at(30))
        assertEquals(listOf(AlarmStore.KIND_WRAP), r.reschedule.map { it.kind })
        assertEquals(1, r.reschedule.size)
        assertEquals(listOf(AlarmStore.KIND_EVENT), r.missed.map { it.kind })
    }

    @Test fun restoredWrapUpKeepsItsKindAndEndTime() {
        val w = wraps(plan(listOf(deep("Focus", 10, 60)))).single()
        val r = AlarmPlanner.restore(listOf(w), at(0)).reschedule.single()
        assertEquals(AlarmStore.KIND_WRAP, r.kind)
        assertEquals(at(60), r.endAt)
    }

    // ---- bookkeeping ----

    @Test fun pruneKeepsRecentNegativeIdsAndDropsOldOnes() {
        val oldest = 1000
        val ids = setOf(-5000, -10, 5000, 10, 1)
        assertEquals(setOf(-5000, 5000, 1), AlarmPlanner.prune(ids, oldest) { it == 1 })
    }
}
