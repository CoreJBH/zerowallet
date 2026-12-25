package com.corejbh.zerowallet

import com.corejbh.zerowallet.core.NodeStoreVault
import com.corejbh.zerowallet.core.RestoreStores
import com.corejbh.zerowallet.core.RestoredStore
import com.corejbh.zerowallet.core.StoreCipherFactory
import com.corejbh.zerowallet.core.StoreOpenResult
import java.io.File
import java.nio.file.Files
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Restoring a phrase never costs a channel store, whichever wallet it belongs to. */
class RestoreStoresTest {

    private lateinit var root: File
    private val alice = "02" + "aa".repeat(32)
    private val bob = "03" + "bb".repeat(32)
    private val key = SecretKeySpec(ByteArray(32) { 9 }, "AES")

    private fun vault(working: Boolean = true) = NodeStoreVault(root, StoreCipherFactory { decrypt, iv ->
        check(working) { "no key" }
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (decrypt) init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, requireNotNull(iv)))
            else init(Cipher.ENCRYPT_MODE, key)
        }
    })

    @Before
    fun setUp() {
        root = Files.createTempDirectory("zwrestore").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun write(folder: String, text: String) {
        File(root, folder).mkdirs()
        File(root, "$folder/ldk_node_data.sqlite").writeText(text)
    }

    /** What the node would find on its next start, or null for an empty wallet. */
    private fun nextStart(vault: NodeStoreVault = vault()): String? {
        assertFalse(vault.open("mainnet") is StoreOpenResult.Failed)
        return File(root, "mainnet/ldk_node_data.sqlite").takeIf { it.isFile }?.readText()
    }

    @Test
    fun `the same phrase keeps the live store`() {
        write("mainnet", "alice")
        assertEquals(RestoredStore.KEPT, RestoreStores(vault()).settle("mainnet", alice, alice, 1L))
        assertEquals("alice", nextStart())
    }

    @Test
    fun `the same phrase keeps the sealed store`() {
        write("mainnet", "alice")
        vault().seal("mainnet")
        assertEquals(RestoredStore.KEPT, RestoreStores(vault()).settle("mainnet", alice.uppercase(), alice, 1L))
        assertEquals("alice", nextStart())
    }

    @Test
    fun `another phrase starts empty and its own phrase brings the store back`() {
        write("mainnet", "alice")
        val stores = RestoreStores(vault())
        assertEquals(RestoredStore.SET_ASIDE, stores.settle("mainnet", alice, bob, 1L))
        assertEquals(null, nextStart())

        // Bob's node ran for a while; then Alice's phrase is typed again.
        write("mainnet", "bob")
        assertEquals(RestoredStore.PUT_BACK, stores.settle("mainnet", bob, alice, 2L))
        assertEquals("alice", nextStart())
        assertEquals(RestoredStore.PUT_BACK, stores.settle("mainnet", alice, bob, 3L))
        assertEquals("bob", nextStart())
    }

    @Test
    fun `a store set aside is sealed`() {
        write("mainnet", "alice-channels")
        RestoreStores(vault()).settle("mainnet", alice, bob, 1L)
        val left = root.walkTopDown().filter { it.isFile }.toList()
        assertEquals(1, left.size)
        assertFalse(String(left.single().readBytes(), Charsets.ISO_8859_1).contains("alice-channels"))
    }

    @Test
    fun `a store that cannot be sealed is still set aside and still comes back`() {
        write("mainnet", "alice")
        val stores = RestoreStores(vault(working = false))
        assertEquals(RestoredStore.SET_ASIDE, stores.settle("mainnet", alice, bob, 1L))
        assertFalse(File(root, "mainnet").exists())
        assertEquals(RestoredStore.PUT_BACK, stores.settle("mainnet", "", alice, 2L))
        assertEquals("alice", nextStart())
    }

    @Test
    fun `a store nobody recorded an owner for is set aside and not deleted`() {
        write("mainnet", "whose")
        assertEquals(RestoredStore.SET_ASIDE, RestoreStores(vault()).settle("mainnet", "", alice, 1L))
        assertEquals(null, nextStart())
        assertTrue(root.walkTopDown().any { it.isFile && it.name.startsWith("kept-mainnet-unknown-") })
    }

    @Test
    fun `a store an interrupted import displaced is not opened by the next wallet`() {
        // The process died between the import's two renames: the store is only in previous-*.
        write("previous-mainnet-100", "older")
        write("previous-mainnet-200", "alice")
        val stores = RestoreStores(vault())
        assertEquals(RestoredStore.SET_ASIDE, stores.settle("mainnet", alice, bob, 1L))
        assertTrue(root.list().orEmpty().none { it.startsWith("previous-") })
        assertEquals(RestoredStore.PUT_BACK, stores.settle("mainnet", "", alice, 2L))
        assertEquals("alice", nextStart())
    }

    @Test
    fun `the same phrase keeps a store an interrupted import displaced`() {
        write("previous-mainnet-200", "alice")
        assertEquals(RestoredStore.KEPT, RestoreStores(vault()).settle("mainnet", alice, alice, 1L))
        assertTrue(File(root, "previous-mainnet-200/ldk_node_data.sqlite").isFile)
    }

    @Test
    fun `one chain's store is never put back on another`() {
        write("signet", "alice")
        val stores = RestoreStores(vault())
        stores.settle("signet", alice, bob, 1L)
        assertEquals(RestoredStore.NONE, stores.settle("mainnet", "", alice, 2L))
        assertEquals(RestoredStore.PUT_BACK, stores.settle("signet", "", alice, 2L))
    }

    @Test
    fun `the newest store set aside is the one that comes back`() {
        write("mainnet", "first")
        val vault = vault()
        assertTrue(vault.setAside("mainnet", alice, 9L))
        write("mainnet", "second")
        assertTrue(vault.setAside("mainnet", alice, 10L))
        assertTrue(vault.putBack("mainnet", alice))
        assertEquals("second", nextStart())
    }
}
