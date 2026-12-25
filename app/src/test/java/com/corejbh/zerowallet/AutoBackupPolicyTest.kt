package com.corejbh.zerowallet

import com.corejbh.zerowallet.core.AutoBackupPolicy
import com.corejbh.zerowallet.core.AutoBackupSkip
import com.corejbh.zerowallet.core.AutoBackupTrigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When an automatic save may run.
 *
 * The wallet has no background service, so an automatic save is only ever offered while the
 * app is open; these are the three limits that keep that from becoming a write per payment.
 */
class AutoBackupPolicyTest {

    private val now = 1_800_000_000L
    private val dayIndex = AutoBackupPolicy.dayIndex(now)

    private fun decide(
        trigger: AutoBackupTrigger = AutoBackupTrigger.CHANNEL_CHANGED,
        lastRun: Long? = null,
        runsToday: Int = 0,
        interval: Int = 60,
        enabled: Boolean = true,
        folder: Boolean = true,
        channels: Boolean = true
    ) = AutoBackupPolicy.decide(
        trigger = trigger,
        nowEpochSecs = now,
        lastRunEpochSecs = lastRun,
        runsToday = runsToday,
        todayIndex = dayIndex,
        intervalMinutes = interval,
        enabled = enabled,
        folderReady = folder,
        channelsPresent = channels
    )

    @Test
    fun `a wallet with nothing to save, no folder or the switch off does not save`() {
        assertEquals(AutoBackupSkip.DISABLED, decide(enabled = false).skip)
        assertEquals(AutoBackupSkip.NO_FOLDER, decide(folder = false).skip)
        assertEquals(AutoBackupSkip.NO_CHANNELS, decide(channels = false).skip)
        assertFalse(decide(enabled = false).run)
    }

    @Test
    fun `the first save of a session is allowed`() {
        assertTrue(decide().run)
    }

    @Test
    fun `a save inside the chosen interval does not happen again`() {
        val result = decide(lastRun = now - 59 * 60L, interval = 60)
        assertFalse(result.run)
        assertEquals(AutoBackupSkip.TOO_SOON, result.skip)
    }

    @Test
    fun `a save once the interval has passed is allowed`() {
        assertTrue(decide(lastRun = now - 60 * 60L, interval = 60).run)
    }

    @Test
    fun `the interval is the one the user chose`() {
        assertFalse(decide(lastRun = now - 14 * 60L, interval = 15).run)
        assertTrue(decide(lastRun = now - 15 * 60L, interval = 15).run)
        assertFalse(decide(lastRun = now - 23 * 3_600L, interval = 1440).run)
    }

    @Test
    fun `three saves a day is the ceiling`() {
        assertEquals(AutoBackupSkip.DAILY_LIMIT, decide(runsToday = 3, lastRun = now - dayInSeconds()).skip)
        assertTrue(decide(runsToday = 2, lastRun = now - dayInSeconds()).run)
    }

    @Test
    fun `a background save is held by the same limits`() {
        assertFalse(decide(trigger = AutoBackupTrigger.BACKGROUND, lastRun = now - 60L).run)
        assertTrue(decide(trigger = AutoBackupTrigger.BACKGROUND, lastRun = now - dayInSeconds()).run)
    }

    @Test
    fun `a clock set backwards does not block saves for days`() {
        assertTrue(decide(lastRun = now + 5 * dayInSeconds()).run)
    }

    @Test
    fun `the daily count belongs to a day`() {
        assertEquals(2, AutoBackupPolicy.runsOnDay(dayIndex, 2, dayIndex))
        assertEquals(0, AutoBackupPolicy.runsOnDay(dayIndex - 1, 3, dayIndex))
    }

    @Test
    fun `an interval that was never offered falls back to an hour`() {
        assertEquals(60, AutoBackupPolicy.normalizeInterval(7))
        assertEquals(15, AutoBackupPolicy.normalizeInterval(15))
        assertEquals(1440, AutoBackupPolicy.normalizeInterval(1440))
        assertEquals("15 min", AutoBackupPolicy.intervalLabel(15))
        assertEquals("1 hour", AutoBackupPolicy.intervalLabel(60))
        assertEquals("1 day", AutoBackupPolicy.intervalLabel(1440))
    }

    @Test
    fun `a save after a channel change still falls inside the authentication that caused it`() {
        // The Keystore answers for 60 seconds after the device lock; the channel's own event
        // takes a few of them to arrive.
        assertTrue(AutoBackupPolicy.DEBOUNCE_SECONDS <= 30L)
        assertEquals(3, AutoBackupPolicy.MAX_PER_DAY)
    }

    private fun dayInSeconds() = 86_400L
}
