package io.sourlabs.btc.wallet.storage

import io.sourlabs.btc.wallet.models.WalletPublicKey

/**
 * Storage interface for public keys.
 */
interface PublicKeyStorage {
    /**
     * Save a public key to storage.
     */
    suspend fun saveKey(key: WalletPublicKey)

    /**
     * Save multiple public keys to storage.
     */
    suspend fun saveKeys(keys: List<WalletPublicKey>)

    /**
     * Get all stored public keys.
     */
    suspend fun getAllKeys(): List<WalletPublicKey>

    /**
     * Get public keys by chain type.
     * @param isExternal true for external (receive) chain, false for internal (change) chain
     */
    suspend fun getKeys(isExternal: Boolean): List<WalletPublicKey>

    /**
     * Get unused public keys by chain type.
     */
    suspend fun getUnusedKeys(isExternal: Boolean): List<WalletPublicKey>

    /**
     * Find a key by its derivation path.
     */
    suspend fun findByPath(path: String): WalletPublicKey?

    /**
     * Find a key by its public key hash (hash160).
     */
    suspend fun findByPublicKeyHash(hash: ByteArray): WalletPublicKey?

    /**
     * Mark a key as used.
     */
    suspend fun markAsUsed(path: String)

    /**
     * Mark a key as unused again, and leave its other values as they are. The wallet calls it
     * for the change address of a pending transaction that was removed.
     */
    suspend fun markAsUnused(path: String)

    /**
     * Persist the per-address sync state used by the delta-fetch algorithm.
     * @param chainTxCount confirmed tx count, or -1 while a full sync has not read
     * the address. Store it as it is: a restart needs it to report the gap. It is 0, with a
     * null [chainTipTxid], also for an address with history while the sync could not check
     * the amount of one of its stored transactions. So 0 does not mean that it is unused.
     * @param mempoolTxCount mempool tx count, or -1 when the next full sync must read the
     * coins of the address again. Store it as it is: without it, the coins of a send that
     * never reached the network stay out of the balance.
     * @param chainTipTxid newest confirmed txid seen for this address; null
     * means no recorded chain history (cold start, post-eviction, no activity, or an amount
     * that is still to be checked, see [chainTxCount]).
     */
    suspend fun updateSyncState(
        path: String,
        chainTxCount: Int,
        mempoolTxCount: Int,
        chainTipTxid: String?
    )

    /**
     * Delete all stored keys.
     */
    suspend fun clear()
}
