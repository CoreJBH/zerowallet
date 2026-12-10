package com.corejbh.zerowallet.core

import java.util.Locale

/** The one word the settings card shows about the last channel backup. */
internal enum class ChannelBackupBadge {
    /** A backup is saved and nothing has changed since it. */
    BACKED_UP,

    /** A backup is saved, but channels moved or a day has passed since. */
    BACKUP_DUE,

    /** The wallet has channels and no backup has ever been saved from this phone. */
    NO_CHANNEL_BACKUP,

    /** The last attempt to save one did not finish. */
    LAST_BACKUP_FAILED,

    /** The store came back from a backup written in an older format; save a fresh one. */
    RESTORED_FROM_OLD_FORMAT,

    /** There is nothing to back up yet: the wallet has no channels. */
    NO_CHANNELS_YET;

    /** The label on the badge, in the wallet's one language. */
    val label: String
        get() = when (this) {
            BACKED_UP -> "BACKED UP"
            BACKUP_DUE -> "BACKUP DUE"
            NO_CHANNEL_BACKUP -> "NO CHANNEL BACKUP"
            LAST_BACKUP_FAILED -> "LAST BACKUP FAILED"
            RESTORED_FROM_OLD_FORMAT -> "RESTORED FROM OLD FORMAT"
            NO_CHANNELS_YET -> "NO CHANNELS YET"
        }
}

/**
 * What the settings card says about the channel backup, worked out from the wallet's state.
 *
 * The rules are here and not in the card so they can be tested: which of the six badges
 * applies, what the subtitle line reads, and whether a backup is due at all. The card only
 * draws this.
 *
 * The subtitle compares the channel count the file was saved with to the count the node
 * reports now. That difference is the honest measure of how much has moved since - the file
 * only knows the channel states it saw, and every payment after it makes the file older than
 * the channels.
 */
internal data class ChannelBackupStatus(
    val badge: ChannelBackupBadge,
    val savedAtEpochSecs: Long?,
    val lastChannels: Int,
    val currentChannels: Int,
    /** Channels the node has now that the saved file did not see. */
    val openedSince: Int,
    /** Whole seconds between the saved file and the moment the card was built. */
    val ageSeconds: Long,
    /** The first eight and last four hex digits of the saved file's SHA-256, when recorded. */
    val hashShort: String?,
    /** `Jul 9, 21:14 · 8 days ago · 3 channels · 1 opened since`, or what stands in for it. */
    val detail: String
) {
    val hasBackup: Boolean get() = savedAtEpochSecs != null

    /** True when the file is a day old or more, or channels moved since it was written. */
    val due: Boolean
        get() = hasBackup &&
            (openedSince > 0 || lastChannels != currentChannels || ageSeconds >= DUE_AFTER_SECONDS)

    companion object {

        /** How old a snapshot has to be before the card and the home strip call it out. */
        const val DUE_AFTER_SECONDS = 24L * 60L * 60L

        private const val HASH_HEAD = 8
        private const val HASH_TAIL = 4

        fun of(state: WalletState, nowEpochSecs: Long): ChannelBackupStatus {
            val savedAt = state.lastChannelBackupEpochSecs
            val lastChannels = state.lastChannelBackupChannels
            val current = state.channels.size
            val openedSince = (current - lastChannels).coerceAtLeast(0)
            val age = savedAt?.let { (nowEpochSecs - it).coerceAtLeast(0L) } ?: 0L
            val hashShort = shortHash(state.lastChannelBackupSha256)
            val detail = detailLine(savedAt, lastChannels, current, nowEpochSecs)
            val badge = when {
                state.lastBackupFailed -> ChannelBackupBadge.LAST_BACKUP_FAILED
                current == 0 && (savedAt == null || lastChannels == 0) -> ChannelBackupBadge.NO_CHANNELS_YET
                state.restoredLegacyFormat -> ChannelBackupBadge.RESTORED_FROM_OLD_FORMAT
                savedAt == null -> ChannelBackupBadge.NO_CHANNEL_BACKUP
                isDue(savedAt, lastChannels, current, nowEpochSecs) -> ChannelBackupBadge.BACKUP_DUE
                else -> ChannelBackupBadge.BACKED_UP
            }
            return ChannelBackupStatus(
                badge = badge,
                savedAtEpochSecs = savedAt,
                lastChannels = lastChannels,
                currentChannels = current,
                openedSince = openedSince,
                ageSeconds = age,
                hashShort = hashShort,
                detail = detail
            )
        }

        private fun isDue(savedAt: Long, lastChannels: Int, current: Int, nowEpochSecs: Long): Boolean =
            current != lastChannels || nowEpochSecs - savedAt >= DUE_AFTER_SECONDS

        private fun detailLine(
            savedAt: Long?,
            lastChannels: Int,
            current: Int,
            nowEpochSecs: Long
        ): String {
            if (savedAt == null) {
                return if (current == 0) {
                    "No channel backup saved from this phone yet"
                } else {
                    "No backup has been saved from this phone"
                }
            }
            val parts = ArrayList<String>(4)
            Fmt.dateTime(savedAt).takeIf { it.isNotBlank() }?.let { parts += it }
            ChannelBackupReview.ageLabel(savedAt, nowEpochSecs)?.let { parts += it }
            parts += if (lastChannels == 1) "1 channel" else "$lastChannels channels"
            val opened = (current - lastChannels).coerceAtLeast(0)
            if (opened > 0) parts += if (opened == 1) "1 opened since" else "$opened opened since"
            val closed = (lastChannels - current).coerceAtLeast(0)
            if (closed > 0) parts += if (closed == 1) "1 closed since" else "$closed closed since"
            return parts.joinToString(" · ")
        }

        /** `9f2c4a1b…7e3d`, or null when the file predates the wallet recording a hash. */
        fun shortHash(sha256: String?): String? {
            val clean = sha256?.trim()?.lowercase(Locale.US).orEmpty()
            if (clean.length < HASH_HEAD + HASH_TAIL + 1) return null
            if (!clean.all { it in "0123456789abcdef" }) return null
            return clean.take(HASH_HEAD) + "…" + clean.takeLast(HASH_TAIL)
        }

        /** The one line the home screen shows, or null when the home screen should stay quiet. */
        fun homeLine(state: WalletState, nowEpochSecs: Long): String? {
            if (state.channels.isEmpty() && state.lastChannelBackupChannels == 0) return null
            val status = of(state, nowEpochSecs)
            return when (status.badge) {
                ChannelBackupBadge.BACKED_UP -> null
                ChannelBackupBadge.NO_CHANNELS_YET -> null
                ChannelBackupBadge.LAST_BACKUP_FAILED -> "Channel backup failed"
                ChannelBackupBadge.NO_CHANNEL_BACKUP -> "No channel backup yet"
                ChannelBackupBadge.RESTORED_FROM_OLD_FORMAT -> "Channel backup came from an older format"
                ChannelBackupBadge.BACKUP_DUE -> when {
                    status.ageSeconds >= DUE_AFTER_SECONDS -> {
                        val days = status.ageSeconds / 86_400L
                        if (days <= 1L) "Channel backup is a day old" else "Channel backup is $days days old"
                    }
                    status.openedSince > 0 -> "Channels changed since the last backup"
                    else -> "Channel backup is due"
                }
            }
        }
    }
}
