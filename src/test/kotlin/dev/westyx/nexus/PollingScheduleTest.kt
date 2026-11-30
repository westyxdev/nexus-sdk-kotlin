package dev.westyx.nexus

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PollingScheduleTest {

    @Test
    fun `resolvePollingSchedule returns the default schedule when null`() {
        val schedule = resolvePollingSchedule(null)
        assertEquals(5, schedule.size)
        assertEquals(5 * 60_000L, schedule[0])
        assertEquals(10 * 60_000L, schedule[1])
        assertEquals(20 * 60_000L, schedule[2])
        assertEquals(40 * 60_000L, schedule[3])
        assertEquals(60 * 60_000L, schedule[4])
    }

    @Test
    fun `resolvePollingSchedule returns the default schedule when empty`() {
        val schedule = resolvePollingSchedule(intArrayOf())
        assertEquals(5, schedule.size)
        assertEquals(5 * 60_000L, schedule[0])
    }

    @Test
    fun `resolvePollingSchedule converts minutes to milliseconds`() {
        val schedule = resolvePollingSchedule(intArrayOf(1, 2, 10))
        assertEquals(3, schedule.size)
        assertEquals(60_000L, schedule[0])
        assertEquals(2 * 60_000L, schedule[1])
        assertEquals(10 * 60_000L, schedule[2])
    }

    @Test
    fun `resolvePollingSchedule rejects a value below one minute and names the index`() {
        // Clamping a 0 to one minute would produce a reconnect rate nobody asked
        // for, days later, with nothing pointing at the cause.
        val ex = assertFailsWith<NexusConfigException> { resolvePollingSchedule(intArrayOf(5, 0, 10)) }
        assertTrue(ex.message!!.contains("index 1"), ex.message!!)
        assertTrue(ex.message!!.contains("sseReconnectCooldown"), ex.message!!)

        val negative = assertFailsWith<NexusConfigException> { resolvePollingSchedule(intArrayOf(-5)) }
        assertTrue(negative.message!!.contains("index 0"), negative.message!!)
    }

    @Test
    fun `resolvePollingSchedule handles a single element as a fixed schedule`() {
        val schedule = resolvePollingSchedule(intArrayOf(15))
        assertEquals(1, schedule.size)
        assertEquals(15 * 60_000L, schedule[0])
    }

    @Test
    fun `pollingScheduleAt advances through the schedule and stays at the last value`() {
        val schedule = longArrayOf(5 * 60_000L, 10 * 60_000L, 20 * 60_000L)
        assertEquals(5 * 60_000L, pollingScheduleAt(schedule, 0))
        assertEquals(10 * 60_000L, pollingScheduleAt(schedule, 1))
        assertEquals(20 * 60_000L, pollingScheduleAt(schedule, 2))
        assertEquals(20 * 60_000L, pollingScheduleAt(schedule, 3))
        assertEquals(20 * 60_000L, pollingScheduleAt(schedule, 100))
    }

    @Test
    fun `pollingScheduleAt with a single element always returns that element`() {
        val schedule = longArrayOf(30 * 60_000L)
        assertEquals(30 * 60_000L, pollingScheduleAt(schedule, 0))
        assertEquals(30 * 60_000L, pollingScheduleAt(schedule, 99))
    }
}
