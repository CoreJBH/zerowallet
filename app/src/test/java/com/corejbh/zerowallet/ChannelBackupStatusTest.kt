package com.corejbh.zerowallet

import com.corejbh.zerowallet.core.ChannelBackupBadge
import com.corejbh.zerowallet.core.ChannelBackupStatus
import com.corejbh.zerowallet.core.ChannelRow
import com.corejbh.zerowallet.core.WalletState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The six badges and the one line under them, decided from the wallet's own numbers. */
class ChannelBackupStatusTest {

    private val now = 1_800_000_000L
    private val day = 86_400L

    private fun channel(index: Int) = ChannelRow(
        userChannelId = "user-$index",
        channelId = "channel-$index",
        peer = "peer-$index",
        capacitySats = 100_000,
        localSats = 50_000,
        remoteSats = 50_000,
        state = "Ready",
        ready = true,
        usable = true,
        outbound = true,
        shortChannelId = null
    )

    private fun state(
        channels: Int = 0,
        savedAt: Long? = null,
        savedChannels: Int = 0,
        sha256: String? = null,
        failed: Boolean = false,
        legacy: Boolean = false
    ) = WalletState(
        channels = List(channels) { channel(it) },
        lastChannelBackupEpochSecs = savedAt,
        lastChannelBackupChannels = savedChannels,
        lastChannelBackupSha256 = sha256,
        lastBackupFailed = failed,
        restoredLegacyFormat = legacy
    )

    @Test
    fun `a wallet with no channels has nothing to back up`() {
        val status = ChannelBackupStatus.of(state(), now)
        assertEquals(ChannelBackupBadge.NO_CHANNELS_YET, status.badge)
        assertNull(ChannelBackupStatus.homeLine(state(), now))
    }

    @Test
    fun `channels and no backup is the one that costs a force close`() {
        val status = ChannelBackupStatus.of(state(channels = 1), now)
        assertEquals(ChannelBackupBadge.NO_CHANNEL_BACKUP, status.badge)
        assertEquals("No backup has been saved from this phone", status.detail)
        assertEquals("No channel backup yet", ChannelBackupStatus.homeLine(state(channels = 1), now))
    }

    @Test
    fun `a backup from today with the same channels is backed up`() {
        val status = ChannelBackupStatus.of(
            state(channels = 2, savedAt = now - 3_600L, savedChannels = 2),
            now
        )
        assertEquals(ChannelBackupBadge.BACKED_UP, status.badge)
        assertTrue(status.detail.contains("2 channels"))
        assertNull("a wallet in order says nothing on the home screen", ChannelBackupStatus.homeLine(state(channels = 2, savedAt = now - 3_600L, savedChannels = 2), now))
    }

    @Test
    fun `a channel opened since the file is due`() {
        val status = ChannelBackupStatus.of(
            state(channels = 4, savedAt = now - 3_600L, savedChannels = 3),
            now
        )
        assertEquals(ChannelBackupBadge.BACKUP_DUE, status.badge)
        assertEquals(1, status.openedSince)
        assertTrue(status.detail.contains("1 opened since"))
        assertEquals("Channels changed since the last backup", ChannelBackupStatus.homeLine(state(channels = 4, savedAt = now - 3_600L, savedChannels = 3), now))
    }

    @Test
    fun `a channel closed since the file is due and says so`() {
        val status = ChannelBackupStatus.of(
            state(channels = 1, savedAt = now - 3_600L, savedChannels = 3),
            now
        )
        assertEquals(ChannelBackupBadge.BACKUP_DUE, status.badge)
        assertEquals(0, status.openedSince)
        assertTrue(status.detail.contains("2 closed since"))
    }

    @Test
    fun `a file a day old is due and the home line counts the days`() {
        val savedAt = now - 8 * day
        val status = ChannelBackupStatus.of(state(channels = 1, savedAt = savedAt, savedChannels = 1), now)
        assertEquals(ChannelBackupBadge.BACKUP_DUE, status.badge)
        assertEquals(8L, status.ageSeconds / day)
        assertEquals("Channel backup is 8 days old", ChannelBackupStatus.homeLine(state(channels = 1, savedAt = savedAt, savedChannels = 1), now))
    }

    @Test
    fun `one day old reads as a day, not as one days`() {
        val savedAt = now - 2 * day
        assertEquals(
            "Channel backup is 2 days old",
            ChannelBackupStatus.homeLine(state(channels = 1, savedAt = savedAt, savedChannels = 1), now)
        )
        val justOverOneDay = now - day - 60
        assertEquals(
            "Channel backup is a day old",
            ChannelBackupStatus.homeLine(state(channels = 1, savedAt = justOverOneDay, savedChannels = 1), now)
        )
    }

    @Test
    fun `a failed save outranks everything else`() {
        val status = ChannelBackupStatus.of(
            state(channels = 3, savedAt = now - day * 9, savedChannels = 3, failed = true),
            now
        )
        assertEquals(ChannelBackupBadge.LAST_BACKUP_FAILED, status.badge)
        assertEquals("Channel backup failed", ChannelBackupStatus.homeLine(state(channels = 3, savedAt = now - day * 9, savedChannels = 3, failed = true), now))
    }

    @Test
    fun `a store restored from an older format keeps asking for a fresh file`() {
        val status = ChannelBackupStatus.of(
            state(channels = 2, savedAt = now - 600L, savedChannels = 2, legacy = true),
            now
        )
        assertEquals(ChannelBackupBadge.RESTORED_FROM_OLD_FORMAT, status.badge)
        assertEquals(
            "Channel backup came from an older format",
            ChannelBackupStatus.homeLine(state(channels = 2, savedAt = now - 600L, savedChannels = 2, legacy = true), now)
        )
    }

    @Test
    fun `the hash is shortened, and a missing or odd one is not made up`() {
        assertEquals(
            "9f2c4a1b…7e3d",
            ChannelBackupStatus.shortHash("9f2c4a1b00000000000000000000000000000000000000000000000000007e3d")
        )
        assertNull(ChannelBackupStatus.shortHash(null))
        assertNull(ChannelBackupStatus.shortHash(""))
        assertNull(ChannelBackupStatus.shortHash("not-a-hash"))
    }
}
