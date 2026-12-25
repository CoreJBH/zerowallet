package com.corejbh.zerowallet.core

/** What made the wallet consider an automatic save. */
internal enum class AutoBackupTrigger {
    /** A channel opened, closed or became ready: the store moved. */
    CHANNEL_CHANGED,

    /** The app left the screen: the last moment this session can write one. */
    BACKGROUND,

    /** The user opened the wallet with the device lock, and a change is still unsaved. */
    UNLOCKED
}

/** Why an automatic save did not run. */
internal enum class AutoBackupSkip {
    NONE,
    DISABLED,
    NO_FOLDER,
    NO_CHANNELS,
    TOO_SOON,
    DAILY_LIMIT
}

internal data class AutoBackupDecision(val run: Boolean, val skip: AutoBackupSkip) {
    companion object {
        val RUN = AutoBackupDecision(true, AutoBackupSkip.NONE)
        fun skip(reason: AutoBackupSkip) = AutoBackupDecision(false, reason)
    }
}

/**
 * When this wallet is allowed to write an automatic channel backup.
 *
 * The wallet has no background service and is not getting one: an automatic save happens
 * while the app is open - shortly after a channel moved, at the moment the app leaves the
 * screen, or when the wallet is unlocked with a change still unsaved. All go through the same three limits, so a busy channel cannot turn
 * into a write every minute:
 *
 * - an interval the user picks (15 minutes, an hour or a day);
 * - at most [MAX_PER_DAY] saves in one day;
 * - nothing at all without a folder, a channel, or the switch on.
 *
 * Pure, so every one of those rules is tested rather than trusted to a screen.
 */
internal object AutoBackupPolicy {

    /**
     * How long a save waits after the store changed, so a burst of changes is one file.
     *
     * It has to be well inside the 60 seconds the Keystore answers for after the user
     * authenticated. Opening or closing a channel is such an authentication, so a save that
     * follows it soon can read the phrase; at 60 seconds it always arrived just too late.
     */
    const val DEBOUNCE_SECONDS = 20L

    /** Saves allowed in one day, whatever the interval is set to. */
    const val MAX_PER_DAY = 3

    /** The intervals the settings card offers, in minutes. */
    val INTERVALS_MINUTES = listOf(15, 60, 1440)

    /** What an interval that is not one of the offered values becomes. */
    const val DEFAULT_INTERVAL_MINUTES = 60

    /** An interval the card can render, whatever was stored. */
    fun normalizeInterval(minutes: Int): Int =
        minutes.takeIf { it in INTERVALS_MINUTES } ?: DEFAULT_INTERVAL_MINUTES

    /** The label on the interval control. */
    fun intervalLabel(minutes: Int): String = when (normalizeInterval(minutes)) {
        15 -> "15 min"
        1440 -> "1 day"
        else -> "1 hour"
    }

    /** The day a moment belongs to, counted in whole days since the epoch. */
    fun dayIndex(epochSecs: Long): Long = Math.floorDiv(epochSecs, 86_400L)

    /**
     * Whether an automatic save may run now.
     *
     * @param runsToday saves already written on [todayIndex]'s day.
     * @param todayIndex the day [nowEpochSecs] falls on; a save recorded on another day does
     *   not count against today's limit.
     */
    fun decide(
        trigger: AutoBackupTrigger,
        nowEpochSecs: Long,
        lastRunEpochSecs: Long?,
        runsToday: Int,
        todayIndex: Long,
        intervalMinutes: Int,
        enabled: Boolean,
        folderReady: Boolean,
        channelsPresent: Boolean
    ): AutoBackupDecision {
        if (!enabled) return AutoBackupDecision.skip(AutoBackupSkip.DISABLED)
        if (!folderReady) return AutoBackupDecision.skip(AutoBackupSkip.NO_FOLDER)
        if (!channelsPresent) return AutoBackupDecision.skip(AutoBackupSkip.NO_CHANNELS)
        if (runsToday >= MAX_PER_DAY) return AutoBackupDecision.skip(AutoBackupSkip.DAILY_LIMIT)
        val intervalSeconds = normalizeInterval(intervalMinutes) * 60L
        if (lastRunEpochSecs != null && nowEpochSecs - lastRunEpochSecs < intervalSeconds) {
            // A clock that was set backwards makes "an interval has passed" arithmetic
            // meaningless, so a future timestamp does not hold the save back for days.
            if (lastRunEpochSecs <= nowEpochSecs) return AutoBackupDecision.skip(AutoBackupSkip.TOO_SOON)
        }
        return AutoBackupDecision.RUN
    }

    /** How many saves count against today, from a stored day index and count. */
    fun runsOnDay(storedDay: Long, storedCount: Int, todayIndex: Long): Int =
        if (storedDay == todayIndex) storedCount.coerceAtLeast(0) else 0
}
