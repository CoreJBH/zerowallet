package com.corejbh.zerowallet.core

import java.io.File
import java.io.InputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream

/** A cipher for the at-rest node store container. */
internal fun interface StoreCipherFactory {
    /**
     * A cipher ready to seal ([decrypt] false) or open ([decrypt] true) the store container.
     *
     * On encrypt the key generates the nonce itself and [iv] is ignored; on decrypt [iv] is
     * the nonce the container's header carries and is never null.
     */
    fun create(decrypt: Boolean, iv: ByteArray?): Cipher
}

/** What sealing a store produced. */
internal sealed class StoreSealResult {
    /** The store is a sealed file and the plaintext is gone. */
    object Sealed : StoreSealResult()

    /** There was no plaintext store to seal. */
    object NothingToSeal : StoreSealResult()

    /** The store is still on disk in the clear; [detail] says why it could not be sealed. */
    data class Failed(val detail: String) : StoreSealResult()
}

/** What opening a sealed store produced. */
internal sealed class StoreOpenResult {
    /** The store was opened and is on disk in the chain's directory. */
    object Opened : StoreOpenResult()

    /** No sealed store was waiting; the directory holds whatever it held. */
    object AlreadyPlain : StoreOpenResult()

    /** The store could not be opened; nothing was deleted. */
    data class Failed(val detail: String) : StoreOpenResult()
}

/**
 * The LDK node store at rest.
 *
 * The node reads and writes its storage directory as plain files while it runs, so the only
 * moment the store can be sealed is while the node is stopped: on every stop the directory
 * is packed and sealed under a key that lives in the Android Keystore and never leaves it,
 * and the plaintext files are overwritten and deleted. On the next start the container is
 * opened back into the chain's directory before ldk-node is handed the path.
 *
 * The key is deliberately not bound to the device lock. This app starts its node without
 * asking anything - opening a wallet whose phrase is bound to the lock asks for the lock, but
 * the channel store cannot: it is what the node needs on a plain resume, and a prompt per
 * start is not something a wallet in a pocket can do. So the seal protects the store against
 * a copy of this app's files (an adb pull of an unrooted phone, a cloud backup that picked the
 * directory up, a forensic image handed to a tool), not against code running inside the app's
 * own uid on a rooted phone - that code can ask the Keystore the same question the app does.
 * Settings says exactly this.
 *
 * **Crash safety.** A seal is ordered so that a process that dies anywhere leaves either the
 * whole plaintext store or the whole sealed one: the container is written to a temporary file
 * and only renamed over the chain's container once it is complete, and the plaintext is
 * deleted only after that rename. An open is the same in reverse: the archive is unpacked into
 * a staging directory, the staging directory is renamed into place, and only then is the
 * container deleted. When both are present - a seal that died while deleting files, or an
 * open that died before deleting the container - the container wins, because it is the copy
 * that was complete when it was written, and the plaintext is only ever a remnant of it. That
 * holds for a seal as well as an open, and it holds because an open that cannot delete its
 * container fails instead of leaving the two side by side with a node writing to one of them.
 *
 * Nothing here touches Android except through [cipherFor], so every one of those orderings is
 * covered by plain JVM tests.
 */
internal class NodeStoreVault(
    private val root: File,
    private val cipherFor: StoreCipherFactory,
    /** Removes an opened container; a parameter so a test can make the filesystem refuse. */
    private val remove: (File) -> Boolean = File::delete
) {

    /** The sealed container for [networkId]. */
    fun sealedFile(networkId: String): File = File(root, "$networkId$CONTAINER_SUFFIX")

    /** True when a sealed container is waiting for [networkId]. */
    fun isSealed(networkId: String): Boolean = sealedFile(networkId).isFile

    /** The chain's live store directory. */
    fun storeDir(networkId: String): File = File(root, networkId)

    /**
     * Seals [networkId]'s plaintext store and removes it, unless there is nothing to seal.
     *
     * The container is written through the cipher, so no plaintext archive is ever written to
     * disk on the way. A failure leaves the plaintext store exactly where it was.
     */
    fun seal(networkId: String): StoreSealResult {
        val live = storeDir(networkId)
        val container = sealedFile(networkId)
        if (!live.isDirectory) {
            clearLeftovers(networkId)
            return StoreSealResult.NothingToSeal
        }
        if (!live.walkTopDown().any { it.isFile }) {
            clearLeftovers(networkId)
            return StoreSealResult.NothingToSeal
        }
        if (container.isFile) {
            // [open] never leaves a live store beside its container, so a directory here is
            // what a seal that died while deleting had not got to yet - some of its files
            // already zeroed. Sealing it would replace the one complete copy with that.
            wipeTree(live)
            clearLeftovers(networkId)
            clearStaging(networkId)
            return StoreSealResult.Sealed
        }
        root.mkdirs()
        val temporary = File(root, "$networkId$CONTAINER_SUFFIX$TEMP_SUFFIX")
        temporary.delete()
        try {
            java.io.FileOutputStream(temporary).use { fileOut ->
                val cipher = cipherFor.create(decrypt = false, iv = null)
                val iv = cipher.iv ?: throw IllegalStateException("The store key made no nonce")
                val header = header(iv)
                cipher.updateAAD(header)
                fileOut.write(header)
                // The cipher stream writes the GCM tag when it closes, so it is closed first;
                // it must not close the file, which still has to be flushed to the disk and
                // synced before the seal counts as written.
                val sealed = CipherOutputStream(KeepsOpen(fileOut), cipher)
                try {
                    StoreArchive.pack(live, sealed)
                } finally {
                    sealed.close()
                }
                fileOut.flush()
                fileOut.fd.sync()
            }
        } catch (t: Throwable) {
            temporary.delete()
            return StoreSealResult.Failed(t.message ?: "The node store could not be sealed")
        }
        // The container is complete on disk. From here the plaintext is a copy that can go.
        if (!temporary.renameTo(container)) {
            temporary.delete()
            return StoreSealResult.Failed("The sealed node store could not be put in place")
        }
        syncDirectory(root)
        wipeTree(live)
        clearStaging(networkId)
        return StoreSealResult.Sealed
    }

    /**
     * Opens the sealed store for [networkId] into its chain directory, ready for the node.
     *
     * A container that will not open deletes nothing: the phone keeps the file to try again,
     * and the caller says so instead of the wallet starting as an empty node.
     */
    fun open(networkId: String): StoreOpenResult {
        val container = sealedFile(networkId)
        val staging = stagingDir(networkId)
        clearLeftovers(networkId)
        if (!container.isFile) {
            deleteTree(staging)
            return StoreOpenResult.AlreadyPlain
        }
        try {
            deleteTree(staging)
            staging.mkdirs()
            container.inputStream().use { input ->
                val header = readHeader(input)
                val cipher = cipherFor.create(decrypt = true, iv = header.iv)
                cipher.updateAAD(header.bytes)
                val plain = CipherInputStream(input, cipher)
                try {
                    StoreArchive.unpack(plain, staging)
                    // The zip ends at its central directory; the tag is checked when the
                    // cipher stream reaches the end of the container.
                    StoreArchive.drain(plain)
                } finally {
                    plain.close()
                }
            }
            staging.walkTopDown().filter { it.isDirectory }.forEach(::syncDirectory)
        } catch (t: Throwable) {
            deleteTree(staging)
            return StoreOpenResult.Failed(t.message ?: "The node store could not be opened")
        }
        val live = storeDir(networkId)
        // Whatever is left in the chain's directory is a remnant of the copy being replaced.
        deleteTree(live)
        if (!staging.renameTo(live)) {
            deleteTree(staging)
            return StoreOpenResult.Failed("The node store could not be put back in place")
        }
        // The files are synced; the names they were just given have to be on the disk too
        // before the container, the only other copy, goes.
        syncDirectory(root)
        if (!remove(container) && container.exists()) {
            // Left behind, it would win over the live store at the next open and take the
            // channels back to the state they had today. The store is still complete in it, so
            // the directory goes and the node does not start on a copy that would be undone.
            deleteTree(live)
            return StoreOpenResult.Failed("The sealed copy of the node store could not be removed")
        }
        return StoreOpenResult.Opened
    }

    /** Forgets the sealed copy for [networkId], e.g. after a restore replaced the store. */
    fun discardSealed(networkId: String) {
        sealedFile(networkId).delete()
        clearLeftovers(networkId)
    }

    /** Seals every chain's store that is on disk; the ones that are not are skipped. */
    fun sealAll(): List<String> = ChainNetwork.entries.mapNotNull { network ->
        when (seal(network.id)) {
            is StoreSealResult.Failed -> network.id
            else -> null
        }
    }

    /** Removes a container nothing can open, for a wipe that also drops the key. */
    fun deleteAllContainers() {
        ChainNetwork.entries.forEach { network ->
            sealedFile(network.id).delete()
            clearLeftovers(network.id)
            deleteTree(stagingDir(network.id))
        }
    }

    // ------------------------------------------------------ another wallet's store

    /** True when [networkId] holds a store: sealed, open, or displaced by an interrupted import. */
    fun hasStore(networkId: String): Boolean =
        isSealed(networkId) || holdsFiles(storeDir(networkId)) || displaced(networkId).isNotEmpty()

    /**
     * Moves [networkId]'s store out of the node's way without deleting it, under the node id
     * it belongs to, so [putBack] can find it if that wallet is restored here again.
     *
     * It is sealed first when it can be. A store that will not seal is moved as it is: another
     * wallet's channels in the clear, readable to this app only, are better than none.
     *
     * @return false when it could not be moved; the store is then where it was.
     */
    fun setAside(networkId: String, owner: String, stamp: Long): Boolean {
        val kept = "$KEPT_PREFIX-$networkId-${owner.lowercase()}-$stamp"
        val container = sealedFile(networkId)
        val live = storeDir(networkId)
        // Beside a complete container, the directory is only what an interrupted seal left.
        if (container.isFile) deleteTree(live) else if (holdsFiles(live)) seal(networkId)
        val older = displaced(networkId)
        val moved = when {
            container.isFile -> container.renameTo(File(root, kept + CONTAINER_SUFFIX))
            holdsFiles(live) -> live.renameTo(File(root, kept))
            // An import died between its two renames: its displaced folder is the store.
            older.isNotEmpty() -> older.last().renameTo(File(root, kept))
            else -> true
        }
        if (!moved) return false
        // What an earlier import displaced belongs to the same wallet. Left under its own name
        // the next start would take it for the new wallet's interrupted import and open it.
        return displaced(networkId).withIndex().all { (index, folder) ->
            folder.renameTo(File(root, "$kept$OLDER_MARK$index"))
        }
    }

    /**
     * Puts the newest store set aside for [owner] back as [networkId]'s store.
     *
     * Does nothing while the chain has a store of its own.
     */
    fun putBack(networkId: String, owner: String): Boolean {
        if (owner.isBlank() || hasStore(networkId)) return false
        val prefix = "$KEPT_PREFIX-$networkId-${owner.lowercase()}-"
        val kept = root.listFiles().orEmpty()
            .filter { it.name.startsWith(prefix) && !it.name.contains(OLDER_MARK) }
            .maxByOrNull { it.name.removePrefix(prefix).removeSuffix(CONTAINER_SUFFIX).toLongOrNull() ?: -1L }
            ?: return false
        if (kept.isFile) return kept.renameTo(sealedFile(networkId))
        deleteTree(storeDir(networkId))
        return kept.renameTo(storeDir(networkId))
    }

    /** Folders an import displaced and never cleaned up, oldest first. */
    private fun displaced(networkId: String): List<File> =
        root.listFiles().orEmpty()
            .filter { it.isDirectory && NodeDirs.isPrevious(it.name, networkId) }
            .sortedBy { it.name }

    private fun holdsFiles(directory: File): Boolean =
        directory.isDirectory && directory.walkTopDown().any { it.isFile }

    // ------------------------------------------------------------------ internals

    /**
     * Asks the filesystem to write [directory]'s own entries, so a rename survives a power cut.
     *
     * Best effort: Android allows it on app storage, and a platform that does not has nothing
     * else to offer.
     */
    private fun syncDirectory(directory: File) {
        runCatching {
            java.nio.channels.FileChannel.open(
                directory.toPath(),
                java.nio.file.StandardOpenOption.READ
            ).use { it.force(true) }
        }
    }

    private class Header(val bytes: ByteArray, val iv: ByteArray)

    private fun header(iv: ByteArray): ByteArray {
        val out = ByteArray(MAGIC.length + 2 + iv.size)
        MAGIC.forEachIndexed { index, char -> out[index] = char.code.toByte() }
        out[MAGIC.length] = VERSION.toByte()
        out[MAGIC.length + 1] = iv.size.toByte()
        iv.copyInto(out, MAGIC.length + 2)
        return out
    }

    private fun readHeader(input: InputStream): Header {
        val prefix = readExactly(input, MAGIC.length + 2)
        if (MAGIC.indices.any { prefix[it] != MAGIC[it].code.toByte() }) {
            throw StoreArchiveException("This is not a sealed node store")
        }
        val version = prefix[MAGIC.length].toInt() and 0xFF
        if (version != VERSION) {
            throw StoreArchiveException("This sealed node store uses format $version")
        }
        val ivSize = prefix[MAGIC.length + 1].toInt() and 0xFF
        if (ivSize <= 0 || ivSize > 32) throw StoreArchiveException("This sealed node store is damaged")
        val iv = readExactly(input, ivSize)
        return Header(header(iv), iv)
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var filled = 0
        while (filled < count) {
            val read = input.read(out, filled, count - filled)
            if (read < 0) throw StoreArchiveException("This sealed node store is truncated")
            filled += read
        }
        return out
    }

    /** A stream that flushes the file it wraps and leaves it open for its owner. */
    private class KeepsOpen(private val inner: java.io.OutputStream) : java.io.OutputStream() {
        override fun write(b: Int) = inner.write(b)
        override fun write(b: ByteArray, off: Int, len: Int) = inner.write(b, off, len)
        override fun flush() = inner.flush()
        override fun close() = inner.flush()
    }

    private fun stagingDir(networkId: String): File = File(root, "$networkId$STAGING_SUFFIX")

    private fun clearLeftovers(networkId: String) {
        File(root, "$networkId$CONTAINER_SUFFIX$TEMP_SUFFIX").delete()
    }

    private fun clearStaging(networkId: String) {
        deleteTree(stagingDir(networkId))
    }

    /**
     * Overwrites every file with zeros and deletes it.
     *
     * Best effort, and said so: flash may keep a copy in a block the filesystem does not
     * write again. It means the next reader of that space does not find a node store in a
     * file that was only unlinked.
     */
    private fun wipeTree(directory: File) {
        if (!directory.exists()) return
        directory.walkTopDown().filter { it.isFile }.forEach { file ->
            runCatching {
                val length = file.length()
                if (length > 0L) {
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
        }
        deleteTree(directory)
    }

    private fun deleteTree(file: File) {
        if (!file.exists()) return
        runCatching { file.deleteRecursively() }
    }

    companion object {
        /** Marks a container written by this build. */
        private const val MAGIC = "ZWNB"

        /** The container format this build writes. */
        const val VERSION = 1

        /** The suffix of a sealed store next to the chain's directory. */
        const val CONTAINER_SUFFIX = ".zwsealed"

        /** The suffix of a container that is still being written. */
        const val TEMP_SUFFIX = ".new"

        /** The suffix of the directory an open unpacks into before the swap. */
        const val STAGING_SUFFIX = ".unseal"

        /** The start of the name of a store set aside for the wallet it belongs to. */
        const val KEPT_PREFIX = "kept"

        /** Marks an older copy set aside along with a store; it is never put back by itself. */
        private const val OLDER_MARK = "-older-"
    }
}
