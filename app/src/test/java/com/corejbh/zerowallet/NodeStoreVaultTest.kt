package com.corejbh.zerowallet

import com.corejbh.zerowallet.core.NodeStoreVault
import com.corejbh.zerowallet.core.StoreCipherFactory
import com.corejbh.zerowallet.core.StoreOpenResult
import com.corejbh.zerowallet.core.StoreSealResult
import com.corejbh.zerowallet.core.StoreArchive
import java.io.File
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The at-rest store container, exercised without Android: the same code that runs on the
 * phone, with a plain AES key standing in for the Keystore's.
 *
 * Every ordering the phone can be killed in is checked here, because the point of the
 * container is that none of them costs the store: a seal that died half way, an open that
 * died before the container was deleted, a container that was tampered with.
 */
class NodeStoreVaultTest {

    private lateinit var root: File

    private class TestCipherFactory : StoreCipherFactory {
        private val key = SecretKeySpec(ByteArray(32) { 7 }, "AES")

        override fun create(decrypt: Boolean, iv: ByteArray?): Cipher {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            if (decrypt) {
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, requireNotNull(iv)))
            } else {
                cipher.init(Cipher.ENCRYPT_MODE, key)
            }
            return cipher
        }
    }

    private fun vault() = NodeStoreVault(root, TestCipherFactory())

    @Before
    fun setUp() {
        root = Files.createTempDirectory("zwvault").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun store(files: Map<String, String>): File {
        val dir = File(root, "mainnet")
        dir.mkdirs()
        files.forEach { (path, text) -> File(dir, path).apply { parentFile?.mkdirs() }.writeText(text) }
        return dir
    }

    @Test
    fun `seal replaces the plaintext store with one container and open puts it back`() {
        val dir = store(
            mapOf(
                "channel_manager" to "manager-state",
                "monitors/0001" to "monitor-state",
                "keys_seed" to "seed-material"
            )
        )
        val vault = vault()

        assertEquals(StoreSealResult.Sealed, vault.seal("mainnet"))
        assertFalse("the plaintext directory is gone", dir.exists())
        assertTrue(vault.isSealed("mainnet"))

        assertEquals(StoreOpenResult.Opened, vault.open("mainnet"))
        assertTrue(dir.isDirectory)
        assertEquals("manager-state", File(dir, "channel_manager").readText())
        assertEquals("monitor-state", File(dir, "monitors/0001").readText())
        assertEquals("seed-material", File(dir, "keys_seed").readText())
        assertFalse("the container is consumed by the open", vault.isSealed("mainnet"))
    }

    @Test
    fun `the container holds no plaintext of the store`() {
        store(mapOf("channel_manager" to "VERY-SECRET-CHANNEL-STATE"))
        val vault = vault()
        vault.seal("mainnet")

        val bytes = vault.sealedFile("mainnet").readBytes()
        val text = String(bytes, Charsets.ISO_8859_1)
        assertFalse(text.contains("VERY-SECRET-CHANNEL-STATE"))
        assertFalse(text.contains("channel_manager"))
    }

    @Test
    fun `a container and a plaintext remnant together resolve to the container`() {
        val dir = store(mapOf("channel_manager" to "old-state"))
        val vault = vault()
        assertEquals(StoreSealResult.Sealed, vault.seal("mainnet"))

        // The process died while deleting the plaintext: the container is complete and the
        // directory is a partial copy of it.
        dir.mkdirs()
        File(dir, "channel_manager").writeText("half-written")

        assertEquals(StoreOpenResult.Opened, vault.open("mainnet"))
        assertEquals("old-state", File(dir, "channel_manager").readText())
    }

    @Test
    fun `a tampered container opens nothing and deletes nothing`() {
        val dir = store(mapOf("channel_manager" to "state"))
        val vault = vault()
        vault.seal("mainnet")
        val container = vault.sealedFile("mainnet")
        val bytes = container.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        container.writeBytes(bytes)

        val result = vault.open("mainnet")
        assertTrue(result is StoreOpenResult.Failed)
        assertTrue("the container is kept for another try", container.isFile)
        assertFalse("no half-opened store is left behind", dir.exists())
    }

    @Test
    fun `a truncated container opens nothing`() {
        store(mapOf("channel_manager" to "state"))
        val vault = vault()
        vault.seal("mainnet")
        val container = vault.sealedFile("mainnet")
        container.writeBytes(container.readBytes().copyOf(10))

        assertTrue(vault.open("mainnet") is StoreOpenResult.Failed)
        assertTrue(container.isFile)
    }

    @Test
    fun `a staging directory left by an interrupted open is cleared`() {
        store(mapOf("channel_manager" to "state"))
        val vault = vault()
        vault.seal("mainnet")
        val staging = File(root, "mainnet.unseal")
        staging.mkdirs()
        File(staging, "junk").writeText("junk")

        assertEquals(StoreOpenResult.Opened, vault.open("mainnet"))
        assertFalse(staging.exists())
        assertTrue(File(root, "mainnet/channel_manager").isFile)
    }

    @Test
    fun `a failed seal leaves the plaintext store where it was`() {
        val dir = store(mapOf("channel_manager" to "state"))
        val failing = NodeStoreVault(root, StoreCipherFactory { _, _ -> error("no key") })

        val result = failing.seal("mainnet")
        assertTrue(result is StoreSealResult.Failed)
        assertTrue(dir.isDirectory)
        assertEquals("state", File(dir, "channel_manager").readText())
        assertFalse(failing.isSealed("mainnet"))
    }

    @Test
    fun `sealing an empty or absent store does nothing`() {
        val vault = vault()
        assertEquals(StoreSealResult.NothingToSeal, vault.seal("mainnet"))
        File(root, "mainnet").mkdirs()
        assertEquals(StoreSealResult.NothingToSeal, vault.seal("mainnet"))
    }

    @Test
    fun `open with no container reports the store as already plain`() {
        assertEquals(StoreOpenResult.AlreadyPlain, vault().open("signet"))
    }

    @Test
    fun `discarding a container forgets it`() {
        store(mapOf("channel_manager" to "state"))
        val vault = vault()
        vault.seal("mainnet")
        vault.discardSealed("mainnet")
        assertFalse(vault.isSealed("mainnet"))
    }

    @Test
    fun `sealAll seals every chain that has a store`() {
        store(mapOf("channel_manager" to "state"))
        val signet = File(root, "signet").apply { mkdirs() }
        File(signet, "channel_manager").writeText("signet-state")
        val vault = vault()
        assertTrue(vault.sealAll().isEmpty())
        assertTrue(vault.isSealed("mainnet"))
        assertTrue(vault.isSealed("signet"))
    }

    @Test
    fun `a store file past 64 MiB seals and opens again`() {
        // ldk-node keeps channels and the gossip graph in one SQLite file. The reader used to
        // stop at 64 MiB per file while the writer did not, so this store sealed, lost its
        // plaintext and never opened.
        val dir = store(mapOf("channel_manager" to "state"))
        val size = 65L * 1024L * 1024L
        val database = File(dir, "ldk_node_data.sqlite")
        java.io.RandomAccessFile(database, "rw").use {
            it.setLength(size)
            it.seek(size - 4)
            it.write(byteArrayOf(1, 2, 3, 4))
        }
        val vault = vault()
        assertEquals(StoreSealResult.Sealed, vault.seal("mainnet"))
        assertEquals(StoreOpenResult.Opened, vault.open("mainnet"))
        assertEquals(size, database.length())
        java.io.RandomAccessFile(database, "r").use {
            it.seek(size - 4)
            assertEquals(1, it.read())
        }
    }

    @Test
    fun `a store the reader would refuse is never packed`() {
        val dir = store(mapOf("a" to "x".repeat(600), "b" to "y".repeat(600)))
        fun packs(limit: Long): Boolean = runCatching {
            StoreArchive.pack(dir, java.io.ByteArrayOutputStream(), limit)
        }.isSuccess
        fun unpacks(limit: Long): Boolean {
            val archive = java.io.ByteArrayOutputStream().also { StoreArchive.pack(dir, it) }
            val target = Files.createTempDirectory("zwunpack").toFile()
            return try {
                runCatching { StoreArchive.unpack(archive.toByteArray().inputStream(), target, limit) }.isSuccess
            } finally {
                target.deleteRecursively()
            }
        }
        for (limit in listOf(599L, 600L, 1_199L, 1_200L, 5_000L)) {
            assertEquals("at $limit bytes", packs(limit), unpacks(limit))
        }
        assertTrue(packs(1_200L))
        assertFalse(packs(1_199L))
    }

    @Test
    fun `sealing again over a half-deleted remnant keeps the complete container`() {
        // A stop on another chain seals every chain it finds. The process died while deleting
        // this one's plaintext, so what is left of it must not replace the container.
        val dir = store(mapOf("channel_manager" to "real-state"))
        val vault = vault()
        assertEquals(StoreSealResult.Sealed, vault.seal("mainnet"))
        dir.mkdirs()
        File(dir, "channel_manager").writeBytes(ByteArray(10))

        assertTrue(vault.sealAll().isEmpty())
        assertFalse("the remnant is gone", dir.exists())
        assertEquals(StoreOpenResult.Opened, vault.open("mainnet"))
        assertEquals("real-state", File(dir, "channel_manager").readText())
    }

    @Test
    fun `an open that cannot remove the container does not hand over a store that would be undone`() {
        store(mapOf("channel_manager" to "state"))
        val vault = NodeStoreVault(root, TestCipherFactory(), remove = { false })
        assertEquals(StoreSealResult.Sealed, vault.seal("mainnet"))

        val result = vault.open("mainnet")
        assertTrue(result is StoreOpenResult.Failed)
        assertTrue("the container still holds the store", vault.isSealed("mainnet"))
        assertFalse("no live copy the next open would throw away", File(root, "mainnet").exists())
        assertEquals(StoreOpenResult.Opened, vault().open("mainnet"))
    }

    @Test
    fun `archive paths cannot escape the target`() {
        var refused = false
        try {
            StoreArchive.safePath("../outside")
        } catch (expected: Exception) {
            refused = true
        }
        assertTrue(refused)
        assertEquals("a/b", StoreArchive.safePath("/a//./b"))
        assertNotNull(StoreArchive.safePath("channel_manager"))
    }
}
