package com.corejbh.zerowallet.core

import com.corejbh.zerowallet.BuildConfig
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A save that needs the recovery phrase, on a phone whose Keystore will not open it without
 * the user. Nothing was written: the caller can wait for the next authentication instead of
 * reporting a backup that failed.
 */
internal class BackupSeedLocked :
    IllegalStateException("The recovery phrase has to be unlocked before this save can run")

/** The five things a restore does, in the order the progress list shows them. */
enum class RestoreStep {
    /** The file was opened with this phone's recovery phrase. */
    OPENED,

    /** The manifest inside it was read. */
    READ,

    /** It was checked against this wallet's chain and node. */
    CHECKED,

    /** The node store on the phone was replaced, with the old one kept aside. */
    REPLACED,

    /** The node was started from the restored store. */
    STARTED
}

/**
 * The backup layer: the encrypted channel backup, out and back in.
 *
 * Two rules shape it. The node is stopped while its store is read, because a running node
 * keeps rewriting channel state and a half-written monitor is worse than no backup; and the
 * store never sits in memory. The export writes the zip straight from the node directory to
 * a private file, seals that file into another, and the plaintext copy is overwritten and
 * deleted before this layer returns. A restore decrypts into a staging file, reads the
 * manifest from it, and only then unpacks it into a directory it swaps in.
 *
 * The file that leaves the phone is sealed with the wallet's own phrase (format 3,
 * PBKDF2-HMAC-SHA256 with a per-file salt), so Google Drive or any other destination holds
 * something that is random bytes without the twelve words.
 */
internal class BackupLayer(
    private val core: WalletCore,
    private val runtime: NodeRuntime
) {

    /**
     * Packs this device's node store into an encrypted `.zwbackup` ready for the share sheet
     * or the file picker.
     *
     * The node is stopped only while its files are copied, and is started again before this
     * returns, so the picker does not leave the wallet offline. The sealed file's SHA-256 is
     * computed as it is written, so the wallet can later say which file it made and a test
     * save has something to compare the document it reads back against.
     *
     * Nothing is recorded as backed up here: the sealed file is still in this app's cache, and
     * a cancelled picker deletes it. Whoever puts it somewhere the user keeps it calls
     * [recordSaved].
     *
     * @param allowInteraction when false, the phrase is only read if the Keystore answers
     *   without asking the user - an automatic save runs while the wallet is open and must
     *   not raise a lock screen over work the user did not start.
     */
    suspend fun exportChannelBackup(allowInteraction: Boolean = true): Result<ChannelBackupExport> =
        withContext(Dispatchers.IO) {
        runCatching {
            core.nodeMutex.withLock {
                val mnemonic = (if (allowInteraction) core.seedOrNull() else core.seedIfAvailable())
                    ?: if (allowInteraction) {
                        throw IllegalStateException("This device has no recovery phrase to seal a backup with")
                    } else {
                        throw BackupSeedLocked()
                    }
                val network = core.prefs.network
                val wasRunning = core.node != null
                // Read before the node is stopped: the manifest has to name the wallet and its
                // channels even when this session never had the node up.
                val (manifestNodeId, manifestChannels) = backupIdentity(network)
                val exportDir = File(core.appContext.cacheDir, BACKUP_DIR).apply { mkdirs() }
                // Anything an earlier export or share left behind goes first: the cache holds
                // one sealed copy of this wallet's channel data at a time, and it belongs to
                // the file about to be written.
                exportDir.listFiles()?.forEach { runCatching { it.delete() } }
                core.update { it.copy(busy = "Packing channel backup") }
                var plain: File? = null
                try {
                    // The store is read, not left alone: sealing it here would delete the
                    // plaintext this export is about to pack.
                    runtime.stopNodeLocked(keepState = true, seal = false)
                    // A wallet whose node was stopped when the backup was asked for has its
                    // store in the sealed container, so it is opened back into the chain's
                    // directory before anything reads it. It is sealed again below when no
                    // node is started.
                    when (val opened = core.storeVault.open(network.id)) {
                        is StoreOpenResult.Failed -> throw IllegalStateException(
                            "The node store on this phone could not be opened: ${opened.detail}"
                        )
                        else -> Unit
                    }
                    val dir = core.networkDir(network)
                    val manifest = BackupManifest(
                        network = network.id,
                        createdAtEpochSecs = System.currentTimeMillis() / 1000L,
                        nodeId = manifestNodeId,
                        channelCount = manifestChannels,
                        appVersion = BuildConfig.VERSION_NAME,
                        wordCount = Bip39.wordCount(mnemonic)
                    )
                    plain = File.createTempFile("zwbackup-", ".zip", core.appContext.cacheDir)
                    val archiveFile = plain!!
                    val fileCount = archiveFile.outputStream().use { out ->
                        ChannelBackup.writeArchive(manifest, dir, out)
                    }
                    val sealed = File(
                        exportDir,
                        ChannelBackup.suggestedFileName(network.id, manifest.createdAtEpochSecs)
                    )
                    val digest = MessageDigest.getInstance("SHA-256")
                    archiveFile.inputStream().use { input ->
                        sealed.outputStream().use { fileOut ->
                            val digestOut = DigestOutputStream(fileOut, digest)
                            ChannelBackup.encryptStream(mnemonic, input, digestOut)
                            digestOut.flush()
                        }
                    }
                    val sha256 = hex(digest.digest())
                    ChannelBackupExport(
                        file = sealed,
                        fileName = sealed.name,
                        manifest = manifest,
                        fileCount = fileCount,
                        sizeBytes = sealed.length(),
                        sha256 = sha256
                    )
                } finally {
                    // The archive is the node's plaintext store on disk: overwrite it before
                    // it goes, so a later read of a freed block finds nothing.
                    plain?.let { wipeAndDelete(it) }
                    core.update { it.copy(busy = null) }
                    if (wasRunning) runtime.startNodeLocked(mnemonic) else core.storeVault.sealAll()
                }
            }
        }
    }

    /**
     * Remembers [export] as the wallet's newest backup, once it exists outside this app.
     *
     * This is what the card's `BACKED UP` badge, its age and its hash are read from: a file
     * that was prepared and then cancelled, or handed to a share sheet that cannot say what
     * became of it, is not a backup.
     */
    fun recordSaved(export: ChannelBackupExport) {
        core.prefs.recordChannelBackup(
            export.manifest.createdAtEpochSecs,
            export.manifest.channelCount,
            export.sha256,
            export.sizeBytes
        )
        core.update {
            it.copy(
                lastChannelBackupEpochSecs = export.manifest.createdAtEpochSecs,
                lastChannelBackupChannels = export.manifest.channelCount,
                lastChannelBackupSha256 = export.sha256,
                lastChannelBackupBytes = export.sizeBytes,
                lastBackupFailed = false,
                lastBackupError = null,
                restoredLegacyFormat = false
            )
        }
    }

    /**
     * Opens a backup file far enough to say what is in it, without replacing anything.
     *
     * The restore confirmation needs this before the user commits: the date the file was
     * made, the wallet it belongs to, and whether restoring it here is allowed at all. The
     * file is decrypted to a scratch copy (the tag is only checked at the end, so a wrong
     * phrase must fail here and not on the first read of an entry), the manifest is read from
     * that copy, and the copy is wiped.
     */
    suspend fun inspectChannelBackup(file: File): Result<BackupReview> = withContext(Dispatchers.IO) {
        runCatching {
            val mnemonic = core.seedOrNull()
                ?: throw IllegalStateException("Open the wallet first, then open the backup")
            val archive = decryptToScratch(mnemonic, file)
            try {
                val manifest = archive.inputStream().use { ChannelBackup.readManifest(it) }
                ChannelBackupReview.review(
                    manifest = manifest,
                    networkId = core.prefs.network.id,
                    // The live id, or the one this device last ran with: a backup opened while
                    // the node is stopped still has a wallet to be compared against.
                    nodeId = core.snapshot.nodeId.ifBlank { core.prefs.lastNodeId(core.prefs.network) },
                    nowEpochSecs = System.currentTimeMillis() / 1000L,
                    formatVersion = file.inputStream().use { ChannelBackup.formatOf(it) },
                    channelsOnPhone = channelsOnPhone()
                )
            } finally {
                wipeAndDelete(archive)
            }
        }
    }

    /**
     * Replaces this device's node store with the one inside [file].
     *
     * The file is opened with the recovery phrase already on this device, so a backup made
     * from a different phrase fails here before anything is touched. The old store is moved
     * aside rather than deleted.
     *
     * Restoring the data and starting a node on it are two steps, and only the first decides
     * whether the old store comes back. A backup that could not be read, or could not be
     * written in place, is rolled back before anything is committed. Once the restored data
     * is in place it stays: a start that failed because the Esplora endpoint timed out, the
     * phone is offline or the Lightning port is taken says nothing about the backup, and
     * throwing a good restore away for it used to leave the user with neither the backup nor
     * the store it replaced. The node is simply started again when the network is back.
     *
     * The answer distinguishes those two: [ChannelRestoreOutcome.chainSourceFailure] is set
     * when the data is in place and only the start did not work yet, which the sheet shows as
     * a partial success rather than as a failed restore.
     */
    suspend fun importChannelBackup(
        file: File,
        onStep: ((RestoreStep) -> Unit)? = null
    ): Result<ChannelRestoreOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            core.nodeMutex.withLock {
                val mnemonic = core.seedOrNull()
                    ?: throw IllegalStateException("Restore your recovery phrase first, then import the backup")
                core.update { it.copy(busy = "Opening channel backup") }
                val archive = decryptToScratch(mnemonic, file)
                try {
                    onStep?.invoke(RestoreStep.OPENED)
                    val manifest = archive.inputStream().use { ChannelBackup.readManifest(it) }
                    onStep?.invoke(RestoreStep.READ)
                    val network = ChainNetwork.fromId(manifest.network)
                    val formatVersion = file.inputStream().use { ChannelBackup.formatOf(it) }
                    // Decided here as well as on the screen: a backup of another chain or of
                    // another wallet is refused even if the sheet that opened it was wrong,
                    // and the sheet's own warning is what the user actually reads.
                    val review = ChannelBackupReview.review(
                        manifest = manifest,
                        networkId = core.prefs.network.id,
                        nodeId = core.snapshot.nodeId.ifBlank { core.prefs.lastNodeId(core.prefs.network) },
                        nowEpochSecs = System.currentTimeMillis() / 1000L,
                        formatVersion = formatVersion,
                        channelsOnPhone = channelsOnPhone()
                    )
                    if (!review.canRestore) throw IllegalStateException(review.problems.first())
                    onStep?.invoke(RestoreStep.CHECKED)

                    // Kept in the clear for the swap below: if the node refuses the store
                    // the backup carries, this directory is what is put back.
                    runtime.stopNodeLocked(keepState = false, seal = false)
                    val dir = core.networkDir(network)
                    val stamp = System.currentTimeMillis()
                    // The chain is in the name, so a start on any chain can tell which store
                    // the folders belong to (see [NodeDirs]).
                    val incoming = File(core.ldkRoot(), NodeDirs.incoming(network.id, stamp)).apply { mkdirs() }
                    val previous = File(core.ldkRoot(), NodeDirs.previous(network.id, stamp))
                    try {
                        archive.inputStream().use { input -> ChannelBackup.extractTo(input, incoming) }
                        if (dir.exists() && !dir.renameTo(previous)) {
                            throw IllegalStateException("The current node data could not be moved aside")
                        }
                        if (!incoming.renameTo(dir)) {
                            throw IllegalStateException("The backup could not be put in place")
                        }
                    } catch (t: Throwable) {
                        // Nothing was committed: the backup itself could not be written over
                        // the store that was here, so put that store back. A sealed copy left
                        // from the stop is dropped as well - the plaintext that is here now is
                        // the store, and leaving the container would make the next start
                        // prefer the state it holds over the one just put back.
                        incoming.deleteRecursively()
                        if (!dir.exists() && previous.exists()) {
                            previous.renameTo(dir)
                            core.storeVault.discardSealed(network.id)
                        }
                        throw t
                    }
                    // The restored store is the wallet's store now: the container written when
                    // the node stopped belongs to the store this replaced.
                    core.storeVault.discardSealed(network.id)
                    onStep?.invoke(RestoreStep.REPLACED)

                    // From here the restored data is the wallet's store. Only a failure that
                    // points at that data itself puts the previous store back.
                    val startFailure = runtime.startNodeLocked(mnemonic)
                    if (startFailure != null) {
                        if (EsploraFallback.isChainSourceFailure(startFailure)) {
                            previous.deleteRecursively()
                            // The data is in place and the node can start later; the sheet
                            // says exactly that instead of reporting a restore that failed.
                            recordRestoredBackup(manifest, file, formatVersion)
                            return@withLock ChannelRestoreOutcome(manifest, startFailure)
                        }
                        // The node refused the store the backup carried: keep the one that was
                        // here rather than leaving a wallet that cannot open its own data.
                        runtime.stopNodeLocked(keepState = false)
                        dir.deleteRecursively()
                        if (previous.exists()) previous.renameTo(dir)
                        core.storeVault.discardSealed(network.id)
                        runtime.startNodeLocked(mnemonic)
                        throw IllegalStateException(
                            "The node could not start from this backup. The data that was on this phone was kept."
                        )
                    }
                    previous.deleteRecursively()
                    onStep?.invoke(RestoreStep.STARTED)
                    recordRestoredBackup(manifest, file, formatVersion)
                    core.say("Channel backup restored")
                    ChannelRestoreOutcome(manifest)
                } finally {
                    wipeAndDelete(archive)
                    core.update { it.copy(busy = null) }
                }
            }
        }
    }

    /**
     * Remembers a restore as the wallet's newest backup.
     *
     * The store now holds the state the file carried, so the age the card shows is the
     * backup's, not the moment it was restored. A file written in an older format is marked:
     * its key came from a cheaper derivation, and the card keeps asking for a fresh file
     * until one is saved.
     */
    private fun recordRestoredBackup(manifest: BackupManifest, file: File, formatVersion: Int?) {
        val sha256 = runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
                buffer.fill(0)
            }
            hex(digest.digest())
        }.getOrNull()
        core.prefs.recordChannelBackup(
            manifest.createdAtEpochSecs,
            manifest.channelCount,
            sha256,
            runCatching { file.length() }.getOrDefault(0L)
        )
        val legacy = formatVersion != null && formatVersion < ChannelBackup.FORMAT_VERSION
        core.prefs.restoredLegacyFormat = legacy
        core.update {
            it.copy(
                lastChannelBackupEpochSecs = manifest.createdAtEpochSecs,
                lastChannelBackupChannels = manifest.channelCount,
                lastChannelBackupSha256 = sha256,
                lastChannelBackupBytes = runCatching { file.length() }.getOrDefault(0L),
                lastBackupFailed = false,
                lastBackupError = null,
                restoredLegacyFormat = legacy
            )
        }
    }

    /** Channels this phone's own store holds: the live count, or the last one a node reported. */
    private fun channelsOnPhone(): Int =
        maxOf(core.snapshot.channels.size, core.prefs.lastKnownChannelCount(core.prefs.network))

    /**
     * The wallet identity a channel backup manifest should carry.
     *
     * A backup can be exported while the node is stopped - the store is on disk and is still
     * the thing worth saving - and the live state then has no node id at all. The last identity
     * this device recorded stands in for it, so the file names the wallet it came from instead
     * of leaving the one field that stops it being restored elsewhere empty.
     */
    private fun backupIdentity(network: ChainNetwork): Pair<String, Int> {
        val live = core.snapshot
        return if (live.nodeId.isNotBlank()) {
            live.nodeId to live.channels.size
        } else {
            core.prefs.lastNodeId(network) to core.prefs.lastKnownChannelCount(network)
        }
    }

    /** Decrypts [sealedFile] into a scratch zip under the app's cache, streaming all the way. */
    private fun decryptToScratch(mnemonic: String, sealedFile: File): File {
        val scratch = File.createTempFile("zwrestore-", ".zip", core.appContext.cacheDir)
        try {
            sealedFile.inputStream().use { input ->
                scratch.outputStream().use { out ->
                    ChannelBackup.decryptStream(mnemonic, input, out)
                }
            }
            return scratch
        } catch (t: Throwable) {
            wipeAndDelete(scratch)
            throw t
        }
    }

    companion object {
        /** Where sealed exports wait for the share sheet or the file picker. */
        const val BACKUP_DIR = "backups"

        /** A byte array as lowercase hex, for a hash the card shows. */
        fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
            bytes.forEach { append(String.format(Locale.US, "%02x", it.toInt() and 0xFF)) }
        }

        /**
         * Overwrites [file] with zeros and deletes it.
         *
         * Best effort, and said so: flash storage may keep a copy in a block the filesystem
         * does not write again, so this is not a guarantee - it just means the next reader of
         * that space does not find a node store lying in a temporary file. The data that
         * matters is sealed with the phrase; this is the plaintext between the two.
         */
        fun wipeAndDelete(file: File) {
            runCatching {
                if (file.isFile) {
                    val length = file.length()
                    file.outputStream().use { out ->
                        val zeros = ByteArray(64 * 1024)
                        var written = 0L
                        while (written < length) {
                            val piece = minOf(zeros.size.toLong(), length - written).toInt()
                            out.write(zeros, 0, piece)
                            written += piece
                        }
                        out.flush()
                    }
                }
            }
            runCatching { file.deleteRecursively() }
        }
    }
}
