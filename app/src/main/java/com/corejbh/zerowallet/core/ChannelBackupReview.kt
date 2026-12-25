package com.corejbh.zerowallet.core

/**
 * What an opened channel backup says about itself, and whether it should be allowed to
 * replace the channel data on this phone.
 *
 * The node store is a snapshot, not a Static Channel Backup: see [ChannelBackup] and the
 * README for why. A snapshot restored late is the dangerous case. Every payment revokes the
 * channel state before it, and this node cannot tell that the state in the file has been
 * revoked. Two things can follow:
 *
 * - The peer proves this side is behind before anything is broadcast. rust-lightning 0.2 then
 *   refuses to go on by panicking (`ChannelContext::channel_reestablish`, "We have fallen
 *   behind"), and ldk-node's Android library is built with `panic = "abort"`: the app closes,
 *   and closes again at each start that reaches that peer. The coins are only released when
 *   the *peer* closes the channel.
 * - The old state is broadcast - a force close from this phone while the peer is offline is
 *   enough. That is a revoked commitment, and Lightning's penalty gives the peer the *whole*
 *   channel balance. How old the state is does not matter: one payment is enough.
 *
 * So one payment after the backup is the line, not a number of days, and the age is only a
 * hint. It is never described as a channel that merely closes with its funds coming back.
 *
 * So the decision is not left to a single "Restore?" tap. This class decides it from the
 * manifest: a backup of another chain or of another wallet is refused outright, and the age
 * is turned into a sentence the user has to see before the button is enabled.
 *
 * Pure, so every rule is unit-tested rather than argued about in the sheet.
 */
data class BackupReview(
    val manifest: BackupManifest,
    /** Whole days between the backup and now, floored at zero. */
    val ageDays: Long,
    /** True when the backup names this wallet's node; null when this phone has no node id yet. */
    val sameNode: Boolean?,
    /** Why this backup must not be restored here. Empty when it may be. */
    val problems: List<String>,
    /** What the user has to be told even when it may be restored. */
    val warnings: List<String>
) {
    /** A restore can only be offered when nothing blocks it. */
    val canRestore: Boolean get() = problems.isEmpty()

    /** A backup that is not from today is worth a second look before it replaces live data. */
    val isStale: Boolean get() = ageDays >= 1
}

object ChannelBackupReview {

    /** Days after which a snapshot is called out as old in the restore confirmation. */
    const val STALE_AFTER_DAYS = 1L

    /**
     * Reads [manifest] against this phone's wallet.
     *
     * @param networkId the chain the wallet is on now.
     * @param nodeId this wallet's node id, or blank when the node has not run here yet.
     * @param nowEpochSecs the current time, so the age is testable.
     * @param formatVersion the file's own format ([ChannelBackup.formatOf]), or null when the
     *   caller did not read it; an older one is called out with what to do about it.
     * @param channelsOnPhone how many channels this phone's own store holds now. Its state is
     *   newer than any file, so replacing it is called out first.
     */
    fun review(
        manifest: BackupManifest,
        networkId: String,
        nodeId: String,
        nowEpochSecs: Long,
        formatVersion: Int? = null,
        channelsOnPhone: Int = 0
    ): BackupReview {
        val problems = ArrayList<String>()
        val warnings = ArrayList<String>()

        if (!manifest.network.equals(networkId, ignoreCase = true)) {
            problems += "This backup was saved on ${manifest.network}, and this wallet is on " +
                "$networkId. Switch to ${manifest.network} in Settings first."
        }

        val backupNode = manifest.nodeId.trim()
        val thisNode = nodeId.trim()
        val sameNode = if (backupNode.isEmpty() || thisNode.isEmpty()) {
            null
        } else {
            backupNode.equals(thisNode, ignoreCase = true)
        }
        if (sameNode == false) {
            problems += "This backup belongs to a different wallet (node id " +
                "${Fmt.shortId(backupNode)}). Its channels are not this wallet's, so restoring " +
                "it would not bring them back."
        }

        if (channelsOnPhone > 0) {
            val channels = if (channelsOnPhone == 1) "1 open channel" else "$channelsOnPhone open channels"
            warnings += "This phone already holds $channels. Its data is newer than any backup " +
                "file. Restoring replaces it with an older state and can cost the whole balance " +
                "of those channels. Do this only if the data on this phone is damaged."
        }

        val ageDays = if (manifest.createdAtEpochSecs <= 0L) {
            0L
        } else {
            ((nowEpochSecs - manifest.createdAtEpochSecs) / 86_400L).coerceAtLeast(0L)
        }

        if (manifest.createdAtEpochSecs <= 0L) {
            warnings += "This file does not say when it was made, so it cannot be checked " +
                "against your channels' latest state."
        } else if (ageDays >= STALE_AFTER_DAYS) {
            warnings += "This backup is $ageDays ${if (ageDays == 1L) "day" else "days"} old. " +
                "If even one payment moved through a channel since then, this file holds a state " +
                "that was cancelled. Using it can cost the whole balance of that channel."
        }

        val olderFormat = formatVersion?.takeIf { it < ChannelBackup.FORMAT_VERSION }
        if (olderFormat != null) {
            warnings += "This backup was written in an older format (v$olderFormat), so the key " +
                "that opens it comes from a weaker derivation than this wallet uses now. It " +
                "restores the same way, but save a new channel backup right after the restore " +
                "so the file you keep is the current format."
        }

        if (manifest.channelCount <= 0) {
            warnings += "This backup holds no open channels. Restoring it replaces the channel " +
                "data with an empty set."
        }

        warnings += "Do not force-close from this phone after a restore. If the app keeps closing, " +
            "the other side has a newer state: ask that peer to close the channel. Your part " +
            "should then come back on-chain."

        warnings += "A channel snapshot is not a Static Channel Backup. ldk-node 0.7.0 keeps " +
            "the full channel state on this phone and offers no SCB export, so a restore is the " +
            "whole store or nothing: the node cannot rebuild one channel's latest state from " +
            "the network."

        return BackupReview(
            manifest = manifest,
            ageDays = ageDays,
            sameNode = sameNode,
            problems = problems,
            warnings = warnings
        )
    }

    /** One line for the Settings screen: when the last backup from this phone was saved. */
    fun ageLabel(savedAtEpochSecs: Long?, nowEpochSecs: Long): String? {
        if (savedAtEpochSecs == null || savedAtEpochSecs <= 0L) return null
        val days = ((nowEpochSecs - savedAtEpochSecs) / 86_400L).coerceAtLeast(0L)
        return when {
            days == 0L -> "today"
            days == 1L -> "yesterday"
            else -> "$days days ago"
        }
    }
}
