package io.sourlabs.btc.wallet.keys

import co.touchlab.kermit.Logger
import io.sourlabs.btc.wallet.models.UnspentOutput
import io.sourlabs.btc.wallet.models.WalletPublicKey
import io.sourlabs.btc.wallet.storage.PublicKeyStorage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException

private val log = Logger.withTag("PublicKeyManager")

// Stored as a key's lastSyncedChainTxCount while its address is not read at the stored
// tip. No real count equals it, so the next full sync always reads that address in full.
internal const val UNREAD_TX_COUNT = -1

// Stored as a key's lastSyncedMempoolTxCount to make the next full sync read the coins of
// its address again, even if its counts did not change. No real count equals it.
private const val REREAD_TX_COUNT = -1

/**
 * Manages the pool of public keys for the wallet with gap limit support.
 * Ensures there are always [gapLimit] unused keys after the last used one in
 * both external (receive) and internal (change) chains.
 *
 * The actual derivation strategy — single-key BIP-44/49/84/86 or multisig
 * `wsh(sortedmulti)` — is injected via [keySource]. The gap-limit scanner here
 * doesn't care which one is active: it just asks the source for the next key
 * and stores whatever [WalletPublicKey] comes back.
 */
class PublicKeyManager(
    private val keySource: WalletKeySource,
    private val storage: PublicKeyStorage,
    private val gapLimit: Int = 20
) {
    init {
        require(gapLimit > 0) { "Gap limit must be positive" }
    }

    /**
     * Initialize the key pool, filling to gap limit if needed.
     */
    suspend fun initialize() {
        fillGap(isExternal = true)
        fillGap(isExternal = false)
    }

    /**
     * Get a fresh receive (external) address key.
     * Returns the first unused key, or generates new keys if needed.
     */
    suspend fun getReceivePublicKey(): WalletPublicKey {
        return getNextUnusedKey(isExternal = true)
    }

    /**
     * Get a fresh change (internal) address key.
     * Returns the first unused key, or generates new keys if needed.
     */
    suspend fun getChangePublicKey(): WalletPublicKey {
        return getNextUnusedKey(isExternal = false)
    }

    /**
     * Get all public keys (both external and internal).
     */
    suspend fun getAllPublicKeys(): List<WalletPublicKey> {
        return storage.getAllKeys()
    }

    /**
     * Get all external (receive) public keys.
     */
    suspend fun getExternalPublicKeys(): List<WalletPublicKey> {
        return storage.getKeys(isExternal = true)
    }

    /**
     * Get the external (receive) key at a specific [index], regardless of used
     * state. Returns the stored key when the pool already contains it, otherwise
     * derives it directly without persisting. Used to surface a stable address
     * such as the first receive address, which must not advance as addresses
     * are used.
     */
    suspend fun externalKeyAt(index: Int): WalletPublicKey =
        storage.getKeys(isExternal = true).firstOrNull { it.index == index }
            ?: deriveKey(isExternal = true, index = index)

    /**
     * Get all internal (change) public keys.
     */
    suspend fun getInternalPublicKeys(): List<WalletPublicKey> {
        return storage.getKeys(isExternal = false)
    }

    /**
     * Find a public key by its hash160.
     */
    suspend fun findByPublicKeyHash(hash: ByteArray): WalletPublicKey? {
        return storage.findByPublicKeyHash(hash)
    }

    /**
     * Find a public key by its derivation path.
     */
    suspend fun findByPath(path: String): WalletPublicKey? {
        return storage.findByPath(path)
    }

    /**
     * The keys that control [utxos], in the same order.
     * @throws IllegalStateException if a UTXO's key isn't stored
     */
    internal suspend fun keysFor(utxos: List<UnspentOutput>): List<WalletPublicKey> = utxos.map { utxo ->
        storage.findByPath(utxo.publicKeyPath)
            ?: throw IllegalStateException("Public key not found for UTXO: ${utxo.id}")
    }

    /**
     * Mark a key as used and ensure gap limit is maintained.
     */
    suspend fun markAsUsed(path: String) {
        val key = storage.findByPath(path) ?: return
        if (!key.isUsed) {
            storage.markAsUsed(path)
            fillGap(isExternal = key.isExternal)
        }
    }

    /**
     * Persist the per-address sync state used by the delta-fetch algorithm.
     */
    suspend fun recordSyncState(
        path: String,
        chainTxCount: Int,
        mempoolTxCount: Int,
        chainTipTxid: String?
    ) {
        storage.updateSyncState(path, chainTxCount, mempoolTxCount, chainTipTxid)
    }

    // Held while the coins and the sync state of a key change together, so that a sync and
    // a spend can't overwrite each other's half.
    private val coinsMutex = Mutex()

    // How often a spend changed the coins of a path, since this object was created.
    private val spendCounts = mutableMapOf<String, Int>()

    /** Grows each time that a spend changes the coins of [path]; see [storeUnlessSpent]. */
    internal suspend fun spendCount(path: String): Int = coinsMutex.withLock { spendCounts[path] ?: 0 }

    /**
     * [store] what a sync read about the address of [path], unless a spend changed its coins
     * since the sync got [spendCount]: the read can then be from before the spend.
     * @return whether it was stored
     */
    internal suspend fun storeUnlessSpent(path: String, spendCount: Int, store: suspend () -> Unit): Boolean =
        coinsMutex.withLock {
            val unchanged = (spendCounts[path] ?: 0) == spendCount
            if (unchanged) store()
            unchanged
        }

    /**
     * Run [block] under the lock that a sync holds while it stores what it read about an
     * address. The functions that need this lock say so. It is not reentrant.
     */
    internal suspend fun <T> withCoinsLock(block: suspend () -> T): T = coinsMutex.withLock { block() }

    /**
     * [change] the stored coins of [keys], for a spend or a correction. With [reread], the next
     * full sync reads those coins again even if the explorer reports no new activity, which frees
     * the locked coins of a transaction that never arrived. Only that read removes the mark.
     */
    internal suspend fun changeCoins(keys: List<WalletPublicKey>, reread: Boolean, change: suspend () -> Unit) =
        withCoinsLock {
            noteChange(keys.map { it.path }) { path -> if (reread) updateCounts(path, counts = ::toReread) }
            change()
        }

    /**
     * Mark the coins of [paths] as [changeCoins] does with a reread, but throw when the storage
     * can't store a mark. The caller holds the lock of [withCoinsLock], also for its change.
     */
    internal suspend fun markToReread(paths: Collection<String>) =
        noteChange(paths) { path -> storeCounts(path, counts = ::toReread) }

    /** Count a change of the coins of each of [paths], and [mark] it. The caller holds [coinsMutex]. */
    private suspend fun noteChange(paths: Collection<String>, mark: suspend (path: String) -> Unit) {
        for (path in paths.distinct()) {
            spendCounts[path] = (spendCounts[path] ?: 0) + 1
            mark(path)
        }
    }

    private fun toReread(stored: WalletPublicKey) = stored.lastSyncedChainTxCount to REREAD_TX_COUNT

    // The paths whose address the explorer reported with history, since this object was created.
    // Storage gets the counts only once the address is read, which is later or can fail.
    private val pathsWithHistory = mutableSetOf<String>()

    /**
     * Mark the key of [path] as used, because the explorer knows a transaction of its address.
     * From then on, [canMarkAsUnused] refuses it. The caller holds the lock of [withCoinsLock].
     */
    internal suspend fun recordHistory(path: String) {
        pathsWithHistory += path
        // Reads the key again: a removal can have marked it unused since the caller read it.
        markAsUsed(path)
    }

    /**
     * Whether [markAsUsed] can be undone for the key of [path]: not when its address has
     * history, or was not read at the stored tip. The caller holds the lock of [withCoinsLock].
     */
    internal suspend fun canMarkAsUnused(path: String): Boolean {
        val key = storage.findByPath(path) ?: return false
        // The mempool count can be the mark of markToReread(), which says nothing about history.
        return key.isUsed && path !in pathsWithHistory &&
            key.lastSyncedChainTxCount == 0 && key.lastSyncedMempoolTxCount <= 0
    }

    /**
     * Undo [markAsUsed] for the key of [path], whose only transaction was removed, so that it
     * does not widen the gap of unused keys. A failure is only logged. The caller checked
     * [canMarkAsUnused] under the same lock.
     */
    internal suspend fun markAsUnused(path: String) {
        try {
            storage.markAsUnused(path)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(e) { "Could not mark $path as unused" }
        }
    }

    /**
     * Record that the address of [path] is not read at the stored tip. With [forgetTxs], the
     * next sync reads its whole history, not only what is newer than the last sync.
     */
    internal suspend fun markUnread(path: String, forgetTxs: Boolean = false) = coinsMutex.withLock {
        updateCounts(path, forgetTxs) { UNREAD_TX_COUNT to it.lastSyncedMempoolTxCount }
    }

    /** Store new chain and mempool counts for [path]. The caller holds [coinsMutex]. */
    private suspend fun storeCounts(
        path: String,
        forgetTxs: Boolean = false,
        counts: (stored: WalletPublicKey) -> Pair<Int, Int>
    ) {
        val stored = storage.findByPath(path) ?: return
        val (chain, mempool) = counts(stored)
        storage.updateSyncState(path, chain, mempool, stored.lastSyncedChainTipTxid.takeUnless { forgetTxs })
    }

    /** [storeCounts], but a failure is only logged. */
    private suspend fun updateCounts(
        path: String,
        forgetTxs: Boolean = false,
        counts: (stored: WalletPublicKey) -> Pair<Int, Int>
    ) {
        try {
            storeCounts(path, forgetTxs, counts)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A custom storage may refuse a negative count. That must stop neither a sync,
            // which counts its failures itself, nor the record of a spend.
            log.w(e) { "Could not mark $path for the next full sync" }
        }
    }

    /**
     * Get the count of unused keys in a chain.
     */
    suspend fun unusedKeyCount(isExternal: Boolean): Int {
        return storage.getUnusedKeys(isExternal).size
    }

    /**
     * Derive keys up to a specific index (used for wallet restoration).
     * @param maxIndex the maximum index to derive to (inclusive)
     */
    suspend fun deriveKeysUpTo(maxIndex: Int, isExternal: Boolean) {
        val existingKeys = storage.getKeys(isExternal)
        val currentMaxIndex = existingKeys.maxOfOrNull { it.index } ?: -1

        for (index in (currentMaxIndex + 1)..maxIndex) {
            val key = deriveKey(isExternal, index)
            storage.saveKey(key)
        }
    }

    private suspend fun getNextUnusedKey(isExternal: Boolean): WalletPublicKey {
        val unusedKeys = storage.getUnusedKeys(isExternal)
        if (unusedKeys.isNotEmpty()) {
            return unusedKeys.minByOrNull { it.index }!!
        }

        // No unused keys, derive a new one
        fillGap(isExternal)
        return storage.getUnusedKeys(isExternal).minByOrNull { it.index }!!
    }

    private suspend fun fillGap(isExternal: Boolean) {
        // BIP-44 counts the gap from the last used key. Unused keys before it don't
        // count: with them, a used address inside the gap limit could stay unknown.
        val existingKeys = storage.getKeys(isExternal)
        val lastIndex = existingKeys.maxOfOrNull { it.index } ?: -1
        val lastUsedIndex = existingKeys.filter { it.isUsed }.maxOfOrNull { it.index } ?: -1

        for (index in (lastIndex + 1)..(lastUsedIndex + gapLimit)) {
            storage.saveKey(deriveKey(isExternal, index))
        }
    }

    private fun deriveKey(isExternal: Boolean, index: Int): WalletPublicKey =
        keySource.deriveKey(isExternal, index)
}
