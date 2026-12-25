package com.corejbh.zerowallet.core

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** A node store that could not be packed or unpacked. */
internal class StoreArchiveException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The zip an at-rest node store is packed into before it is sealed.
 *
 * A store is a handful of files a few hundred kilobytes to a few megabytes in total, and it
 * has to survive a phone that loses power mid-copy. Reading it is bounded the same way the
 * channel backup's reader is: an entry count and a total, both counted from
 * the bytes that actually arrive rather than from the sizes an archive claims, so a crafted
 * or damaged file cannot expand into the phone's storage.
 *
 * Paths are made relative and checked, so nothing can be written outside the directory the
 * caller made for it, and the destination is compared canonically so a symlink inside the
 * archive's target cannot lead out of it either.
 *
 * Nothing here touches Android, so a seal and an open are covered by plain JVM tests.
 */
internal object StoreArchive {

    /** Largest number of files this reader will put back. */
    const val MAX_ENTRIES = 4096

    /** Largest total this archive will hold (256 MiB), counted while packing and while unpacking. */
    const val MAX_TOTAL_BYTES = 256L * 1024L * 1024L

    /*
     * There is no smaller limit for a single file, on purpose.
     *
     * ldk-node keeps the channels, the on-chain wallet and the network's gossip graph in one
     * SQLite file, so one file *is* the store and it grows with the network. A smaller limit
     * on the reader alone made a store that could be sealed - and its plaintext deleted - but
     * never opened again. [pack] and [unpack] share these numbers so that cannot come back.
     */

    private const val PIECE = 64 * 1024

    /** True for the names a store leaves lying about: locks, half-written files, dot files. */
    private fun excludedName(name: String): Boolean =
        name.endsWith(".lock") || name.endsWith(".tmp") || name.startsWith(".")

    /**
     * Writes every file under [directory] into [out] as a zip, one at a time.
     *
     * [out] is finished but not closed: on a seal it is a cipher stream whose tag is written
     * by its owner, and closing it here would end the encryption before the tag could be.
     *
     * Nothing is packed that [unpack] would refuse: a store over the limits throws here, while
     * its plaintext is still the copy on disk.
     *
     * @param maxTotalBytes the limit, a parameter so a test does not have to write 256 MiB.
     * @return how many files went in.
     */
    fun pack(directory: File, out: OutputStream, maxTotalBytes: Long = MAX_TOTAL_BYTES): Int {
        if (!directory.isDirectory) throw StoreArchiveException("There is no node store to seal")
        val root = directory.canonicalFile
        val files = root.walkTopDown()
            .filter { file ->
                file.isFile && !excludedName(file.name) &&
                    file.canonicalPath.startsWith(root.path + File.separator)
            }
            .map { it to it.relativeTo(root).invariantSeparatorsPath }
            .sortedBy { (_, path) -> path }
            .toList()
        if (files.isEmpty()) throw StoreArchiveException("The node store is empty")
        if (files.size > MAX_ENTRIES) throw StoreArchiveException("The node store holds too many files")
        val zip = ZipOutputStream(out)
        var total = 0L
        val buffer = ByteArray(PIECE)
        for ((file, path) in files) {
            zip.putNextEntry(ZipEntry(safePath(path)))
            try {
                file.inputStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > maxTotalBytes) {
                            throw StoreArchiveException("The node store is larger than this wallet seals")
                        }
                        zip.write(buffer, 0, read)
                    }
                }
            } finally {
                buffer.fill(0)
            }
            zip.closeEntry()
        }
        zip.finish()
        zip.flush()
        return files.size
    }

    /**
     * Writes the zip read from [input] into [target], one entry at a time.
     *
     * [input] is not closed: the caller still has to read the rest of it (the end of the
     * cipher stream, where the authentication tag is checked).
     *
     * Every file is flushed to the disk before this returns, because the caller's next step is
     * deleting the only other copy.
     *
     * @return how many files were written.
     */
    fun unpack(input: InputStream, target: File, maxTotalBytes: Long = MAX_TOTAL_BYTES): Int {
        val root = target.canonicalFile.apply { mkdirs() }
        val zip = ZipInputStream(input)
        var entries = 0
        var total = 0L
        try {
            var entry: ZipEntry? = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    entries++
                    if (entries > MAX_ENTRIES) {
                        throw StoreArchiveException("This store holds too many files to open")
                    }
                    val destination = File(root, safePath(entry.name))
                    if (!destination.canonicalPath.startsWith(root.path + File.separator)) {
                        throw StoreArchiveException("A file in this store would land outside it")
                    }
                    destination.parentFile?.mkdirs()
                    val buffer = ByteArray(PIECE)
                    try {
                        FileOutputStream(destination).use { out ->
                            while (true) {
                                val read = zip.read(buffer)
                                if (read < 0) break
                                total += read
                                if (total > maxTotalBytes) {
                                    throw StoreArchiveException("This store unpacks to more than this wallet reads")
                                }
                                out.write(buffer, 0, read)
                            }
                            out.flush()
                            out.fd.sync()
                        }
                    } finally {
                        buffer.fill(0)
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        } catch (a: StoreArchiveException) {
            throw a
        } catch (t: Throwable) {
            throw StoreArchiveException("This store is damaged", t)
        }
        if (entries == 0) throw StoreArchiveException("This store carries no files")
        return entries
    }

    /** Reads [input] to its end so the cipher sees the last piece and checks its tag. */
    fun drain(input: InputStream) {
        val buffer = ByteArray(PIECE)
        try {
            while (input.read(buffer) >= 0) Unit
        } finally {
            buffer.fill(0)
        }
    }

    /** A relative path with no absolute root, no `..` segment and no empty name. */
    fun safePath(path: String): String {
        val cleaned = path.replace('\\', '/').trimStart('/')
        val parts = cleaned.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) throw StoreArchiveException("An empty path in this store")
        if (parts.any { it == ".." }) throw StoreArchiveException("A path in this store escapes it")
        return parts.joinToString("/")
    }
}
