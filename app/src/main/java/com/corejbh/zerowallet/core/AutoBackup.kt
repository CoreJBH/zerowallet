package com.corejbh.zerowallet.core

import android.net.Uri
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a `Test backup` did, in the order it did it. */
class BackupTestReport(
    val fileName: String,
    val bytes: Long,
    /** SHA-256 the export computed while it wrote the file. */
    val expectedSha256: String,
    /** SHA-256 of the document read back from the folder, or null when it could not be read. */
    val readBackSha256: String?,
    val channels: Int,
    val manifestNetwork: String
) {
    /** The document in the folder is byte for byte the file the wallet wrote. */
    val hashMatches: Boolean get() = readBackSha256 != null && readBackSha256 == expectedSha256

    /** The read-back file was opened with the recovery phrase and held a channel backup. */
    val decrypted: Boolean get() = manifestNetwork.isNotBlank()
}

/**
 * Automatic channel backups, for as long as the app is open.
 *
 * There is no background service and this wallet is not getting one: the node lives as long
 * as the process does, nothing is posted in the notification bar, and nothing wakes the phone
 * up to write a file. So an automatic save happens at one of the moments this session can
 * offer - shortly after a channel moved, as the app leaves the screen, or when the wallet is
 * unlocked with a change still unsaved - and all go
 * through [AutoBackupPolicy]'s interval and daily limit.
 *
 * The file is the same `.zwbackup` a manual save writes (format 3, sealed with the recovery
 * phrase), written into the folder the user picked once with the system folder picker. The
 * newest [AutoBackupFolder.KEEP_FILES] files are kept and older ones deleted, so a folder
 * that receives a save every hour does not grow without end.
 *
 * The phrase is read through [WalletCore.seedIfAvailable]: a save the user did not start must
 * not raise the lock screen. When the Keystore's short window has closed, the save waits -
 * the card says so - and runs after the next time the user authenticates.
 */
internal class AutoBackup(
    private val core: WalletCore,
    private val backup: BackupLayer,
    private val folder: AutoBackupFolder
) {

    private val mutex = Mutex()
    private var debounce: Job? = null

    /** Publishes the saved settings into the state the settings card reads. */
    fun sync() {
        val prefs = core.prefs
        core.update {
            it.copy(
                autoBackupEnabled = prefs.autoBackupEnabled,
                autoBackupFolderLabel = prefs.autoBackupFolderLabel,
                autoBackupMinIntervalMinutes = prefs.autoBackupMinIntervalMinutes,
                lastAutoBackupEpochSecs = prefs.lastAutoBackupEpochSecs,
                lastChannelBackupSha256 = prefs.lastChannelBackupSha256,
                lastChannelBackupBytes = prefs.lastChannelBackupBytes,
                lastBackupFailed = prefs.lastBackupFailed,
                lastBackupError = prefs.lastBackupError,
                restoredLegacyFormat = prefs.restoredLegacyFormat
            )
        }
    }

    fun setEnabled(enabled: Boolean) {
        core.prefs.autoBackupEnabled = enabled
        core.update { it.copy(autoBackupEnabled = enabled, autoBackupWaitingForUnlock = false) }
        if (enabled) {
            core.say(
                if (core.prefs.autoBackupFolderUri == null) {
                    "Choose a folder for automatic backups."
                } else {
                    "Automatic channel backups are on while the wallet is open."
                }
            )
        }
    }

    fun setIntervalMinutes(minutes: Int) {
        val interval = AutoBackupPolicy.normalizeInterval(minutes)
        core.prefs.autoBackupMinIntervalMinutes = interval
        core.update { it.copy(autoBackupMinIntervalMinutes = interval) }
    }

    /** Remembers the folder the user picked, and forgets the one it replaces. */
    fun setFolder(uri: Uri, label: String) {
        core.prefs.autoBackupFolderUri = uri.toString()
        core.prefs.autoBackupFolderLabel = label
        core.update { it.copy(autoBackupFolderLabel = label) }
    }

    fun clearFolder() {
        core.prefs.autoBackupFolderUri = null
        core.prefs.autoBackupFolderLabel = null
        core.update { it.copy(autoBackupFolderLabel = null) }
    }

    /** A channel opened, closed or became ready: one save shortly from now, if allowed. */
    fun onChannelsChanged() {
        if (!core.prefs.autoBackupEnabled) return
        core.prefs.autoBackupPending = true
        debounce?.cancel()
        debounce = core.scope.launch {
            delay(AutoBackupPolicy.DEBOUNCE_SECONDS * 1_000L)
            runIfAllowed(AutoBackupTrigger.CHANNEL_CHANGED)
        }
    }

    /**
     * The app left the screen. This session's last chance at a save runs now, within the same
     * limits: a wallet that saved a minute ago does not save again on the way out.
     */
    fun onBackground() {
        debounce?.cancel()
        debounce = null
        if (!core.prefs.autoBackupEnabled) return
        core.scope.launch { runIfAllowed(AutoBackupTrigger.BACKGROUND) }
    }

    /**
     * The device lock has just opened the phrase. A change no automatic save holds yet - most
     * often because the save found the phrase locked - is written now, within the same limits.
     */
    fun onUnlocked() {
        if (!core.prefs.autoBackupEnabled || !core.prefs.autoBackupPending) return
        core.scope.launch { runIfAllowed(AutoBackupTrigger.UNLOCKED) }
    }

    /** The decision for a trigger right now, for the tests and for the card's wording. */
    fun decision(trigger: AutoBackupTrigger, nowEpochSecs: Long): AutoBackupDecision =
        AutoBackupPolicy.decide(
            trigger = trigger,
            nowEpochSecs = nowEpochSecs,
            lastRunEpochSecs = core.prefs.lastAutoBackupEpochSecs,
            runsToday = AutoBackupPolicy.runsOnDay(
                core.prefs.autoBackupRunsDay,
                core.prefs.autoBackupRunsCount,
                AutoBackupPolicy.dayIndex(nowEpochSecs)
            ),
            todayIndex = AutoBackupPolicy.dayIndex(nowEpochSecs),
            intervalMinutes = core.prefs.autoBackupMinIntervalMinutes,
            enabled = core.prefs.autoBackupEnabled,
            folderReady = core.prefs.autoBackupFolderUri != null,
            channelsPresent = hasChannels()
        )

    private fun hasChannels(): Boolean {
        val network = core.prefs.network
        return core.snapshot.channels.isNotEmpty() || core.prefs.lastKnownChannelCount(network) > 0
    }

    private suspend fun runIfAllowed(trigger: AutoBackupTrigger) {
        if (decision(trigger, System.currentTimeMillis() / 1_000L).run) save()
    }

    /** Writes one automatic backup, inside the daily limit and one at a time. */
    private suspend fun save() = mutex.withLock {
        val tree = core.prefs.autoBackupFolderUri?.let { Uri.parse(it) } ?: return@withLock
        val nowMillis = System.currentTimeMillis()
        val export = backup.exportChannelBackup(allowInteraction = false).getOrElse { failure ->
            if (failure is BackupSeedLocked) {
                // Not a failure of the backup: the phrase needs the user first. [onUnlocked]
                // runs it after the next unlock, in this session or a later one.
                core.prefs.autoBackupPending = true
                core.update { it.copy(autoBackupWaitingForUnlock = true) }
            } else {
                recordFailure(failure.message ?: "The automatic backup could not be prepared")
            }
            return@withLock
        }
        val fileName = folder.autoFileName(core.prefs.network.id, nowMillis)
        val document = folder.write(tree, fileName, export.file)
        BackupLayer.wipeAndDelete(export.file)
        if (document == null) {
            recordFailure("The automatic backup could not be written to the chosen folder")
            return@withLock
        }
        backup.recordSaved(export)
        core.prefs.autoBackupPending = false
        folder.rotate(tree)
        val completedAt = System.currentTimeMillis() / 1_000L
        core.prefs.recordAutoBackupRun(completedAt)
        core.update {
            it.copy(
                lastAutoBackupEpochSecs = completedAt,
                autoBackupWaitingForUnlock = false,
                lastBackupFailed = false,
                lastBackupError = null
            )
        }
    }

    private fun recordFailure(message: String) {
        core.prefs.recordBackupFailure(message)
        core.update { it.copy(lastBackupFailed = true, lastBackupError = message) }
    }

    /**
     * `Test backup`: writes a real file into the folder, reads that same document back,
     * compares its SHA-256 with the one the export computed, and opens it with the recovery
     * phrase.
     *
     * This is the only way to know before the phone is lost that the file which exists in the
     * folder is a backup that opens - a write the provider accepted and a file that can be
     * read back are not the same thing.
     */
    suspend fun test(): Result<BackupTestReport> = mutex.withLock {
        runCatching {
            val tree = core.prefs.autoBackupFolderUri?.let { Uri.parse(it) }
                ?: throw IllegalStateException("Choose a folder for channel backups first")
            val export = backup.exportChannelBackup(allowInteraction = true).getOrThrow()
            try {
                val fileName = folder.testFileName(core.prefs.network.id, System.currentTimeMillis())
                val document = folder.write(tree, fileName, export.file)
                    ?: throw IllegalStateException("The folder refused the file. Pick it again.")
                val documentId = DocumentsIds.of(document)
                val readBack = documentId?.let { folder.sha256(tree, it) }
                val scratch = File(core.appContext.cacheDir, "test-readback.zwbackup")
                val copied = readBack != null && folder.readInto(tree, documentId, scratch)
                val review = if (copied) {
                    try {
                        backup.inspectChannelBackup(scratch).getOrThrow()
                    } finally {
                        BackupLayer.wipeAndDelete(scratch)
                    }
                } else {
                    throw IllegalStateException("The file could not be read back from the folder")
                }
                val report = BackupTestReport(
                    fileName = fileName,
                    bytes = export.sizeBytes,
                    expectedSha256 = export.sha256,
                    readBackSha256 = readBack,
                    channels = review.manifest.channelCount,
                    manifestNetwork = review.manifest.network
                )
                if (!report.hashMatches) {
                    throw IllegalStateException(
                        "The file in the folder does not match the one the wallet wrote."
                    )
                }
                backup.recordSaved(export)
                folder.rotate(tree)
                core.say("Test backup passed: the file in the folder opens with your recovery phrase.")
                report
            } finally {
                BackupLayer.wipeAndDelete(export.file)
            }
        }
    }

    /** Reads a document uri's document id, or null when it is not one this app can address. */
    private object DocumentsIds {
        fun of(uri: Uri): String? = runCatching {
            android.provider.DocumentsContract.getDocumentId(uri)
        }.getOrNull()
    }
}
