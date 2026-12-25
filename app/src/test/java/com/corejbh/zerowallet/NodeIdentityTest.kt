package com.corejbh.zerowallet

import com.corejbh.zerowallet.core.NodeIdentity
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The node id computed from a phrase has to be the one ldk-node reports, or a restore would
 * take the wallet's own channels for somebody else's.
 *
 * Expected values: rust-lightning 0.2, `KeysManager::new(seed, ..).get_node_id(Recipient::Node)`
 * with `seed` the private key of the BIP-32 master of the BIP-39 seed - the call ldk-node
 * 0.7.0 makes in `builder.rs`. They were printed by that library, not by this code.
 */
class NodeIdentityTest {

    @Test
    fun `the id matches the one rust-lightning derives`() {
        val vectors = mapOf(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about" to
                "027cf7c81dc777e46572ff964f17650a0f6f783319fcc140fb9a69425e2fbdc93c",
            "legal winner thank year wave sausage worth useful legal winner thank yellow" to
                "0311234b076cb64b62a80d2b6d15ad9a51a659fa4283be9e811a5eecebdd8bd7bd",
            "zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong" to
                "03e68abf539b01c2500fbecfa7412108905e76fa5f7d34e8696071fa3ceaceb836"
        )
        vectors.forEach { (phrase, id) -> assertEquals(id, NodeIdentity.nodeIdOf(phrase)) }
    }

    @Test
    fun `spacing and capitals do not make another wallet`() {
        assertEquals(
            NodeIdentity.nodeIdOf("zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo zoo wrong"),
            NodeIdentity.nodeIdOf("  Zoo zoo zoo ZOO zoo zoo\nzoo zoo zoo zoo zoo   wrong ")
        )
    }
}
