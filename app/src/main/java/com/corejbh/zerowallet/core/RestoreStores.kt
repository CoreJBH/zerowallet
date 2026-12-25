package com.corejbh.zerowallet.core

/** What restoring a phrase did with the channel data already on this phone. */
internal enum class RestoredStore {
    /** The store belongs to the restored wallet and stays where it is. */
    KEPT,

    /** A store this phone had set aside for the restored wallet is back in place. */
    PUT_BACK,

    /** The store belongs to another wallet; it was set aside, sealed, and not deleted. */
    SET_ASIDE,

    /** There was no store on this chain. */
    NONE,

    /** Another wallet's store could not be moved; nothing was changed. */
    FAILED
}

/** What [WalletLayer.restoreWallet] answers: whether this wallet's channels are on the phone. */
data class WalletRestored(val channelDataOnPhone: Boolean)

/**
 * Decides what happens to each chain's node store when a recovery phrase is restored.
 *
 * Open channels are not in the phrase. They are in the store, and losing it can lose the
 * balance of every channel. The app itself sends a user here with a store on the phone: when
 * the screen lock is removed the sealed phrase cannot be opened any more, and the only way
 * forward it offers is typing the words again. So a restore never deletes a store:
 *
 * - the restored wallet's own store is kept, and the node starts on it;
 * - another wallet's store is set aside under that wallet's node id, because a node must never
 *   read a store written for different keys;
 * - a store set aside earlier for the wallet now being restored is put back - which is how a
 *   phrase typed by mistake, or a look at a second wallet, is undone.
 *
 * Wiping the wallet still deletes everything, including what was set aside.
 */
internal class RestoreStores(private val vault: NodeStoreVault) {

    /**
     * Settles [networkId]'s store for the wallet whose node id is [restoredNodeId].
     *
     * @param recordedNodeId the id the node on this store last reported, or blank when none
     *   was recorded. A store nobody can name is set aside rather than trusted: the id is
     *   recorded on the first refresh after a start, before a channel can be opened.
     */
    fun settle(
        networkId: String,
        recordedNodeId: String,
        restoredNodeId: String,
        stamp: Long
    ): RestoredStore {
        val present = vault.hasStore(networkId)
        if (present && recordedNodeId.equals(restoredNodeId, ignoreCase = true)) return RestoredStore.KEPT
        if (present && !vault.setAside(networkId, recordedNodeId.ifBlank { UNKNOWN_OWNER }, stamp)) {
            return RestoredStore.FAILED
        }
        return when {
            vault.putBack(networkId, restoredNodeId) -> RestoredStore.PUT_BACK
            present -> RestoredStore.SET_ASIDE
            else -> RestoredStore.NONE
        }
    }

    companion object {
        const val UNKNOWN_OWNER = "unknown"
    }
}
