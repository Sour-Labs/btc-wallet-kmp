package io.sourlabs.btc.wallet.sync

import co.touchlab.kermit.Logger
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.Transaction
import io.ktor.client.HttpClient
import io.ktor.client.plugins.ClientRequestException
import io.ktor.http.HttpStatusCode
import io.sourlabs.btc.wallet.api.TransactionRemovalException
import io.sourlabs.btc.wallet.core.SyncConfig
import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.keys.PublicKeyManager
import io.sourlabs.btc.wallet.keys.UNREAD_TX_COUNT
import io.sourlabs.btc.wallet.models.*
import io.sourlabs.btc.wallet.models.confirmations
import io.sourlabs.btc.wallet.storage.BlockInfoStorage
import io.sourlabs.btc.wallet.storage.TransactionStorage
import io.sourlabs.btc.wallet.storage.UnspentOutputStorage
import io.sourlabs.btc.wallet.storage.invalidate
import io.sourlabs.btc.wallet.storage.invalidateConflicts
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.time.Clock

// Esplora returns up to 25 confirmed txs per /address/{addr}/txs/chain page.
private const val CHAIN_TXS_PAGE_SIZE = 25
// Hard cap on pagination loops, protecting against pathological cases (e.g. a
// stored cursor whose tx was orphaned by a deep reorg). 200 pages = 5,000 txs.
private const val MAX_CHAIN_PAGES = 200
// Hard cap on the passes of one address scan over newly derived keys, protecting
// against an explorer that reports every address as used. Keys left over are
// scanned by the next poll or full sync.
internal const val MAX_GAP_PASSES = 50
// How many blocks up to the stored tip a reorg is taken to have replaced. Only the hash of
// the stored tip is known, so the real fork point is not. Deeper reorgs are not fully repaired.
private const val REORG_DEPTH = 10
// The hash of the stored tip after a sync with an explorer whose chain ended below it. That
// can be another chain, so the next sync can't trust what is stored near the tip. It is in
// storage, so it also holds after a restart.
private const val NOT_COMPARED = ""

// Consecutive failed incremental polls tolerated before the poll loop surfaces
// SyncState.Error. At the default 30s polling interval this lets a healthy
// wallet ride out a single transient connectivity blip (one slow or dropped
// request, a brief Wi-Fi/cellular handoff) while still showing its last-synced
// state, instead of flashing a connection error and recovering 30s later. Once
// a second consecutive poll fails the error surfaces. The initial full sync is
// unaffected: it still reports failure immediately after all fallback configs
// are exhausted.
private const val INCREMENTAL_FAILURE_TOLERANCE = 2

// How long removePendingTransaction() asks the explorer, with all retries. Sends wait for it.
internal const val REMOVAL_TIMEOUT_MS = 15_000L

private val log = Logger.withTag("SyncManager")

/**
 * Manages wallet synchronization with the blockchain.
 */
class SyncManager internal constructor(
    private val publicKeyManager: PublicKeyManager,
    private val addressConverter: AddressConverter,
    private val transactionStorage: TransactionStorage,
    private val utxoStorage: UnspentOutputStorage,
    private val blockInfoStorage: BlockInfoStorage,
    private val syncConfigs: List<SyncConfig>,
    // For tests. Null makes BlockchainExplorerApi build its own client. A factory,
    // because each explorer closes its client.
    private val newHttpClient: () -> HttpClient?
) {
    constructor(
        publicKeyManager: PublicKeyManager,
        addressConverter: AddressConverter,
        transactionStorage: TransactionStorage,
        utxoStorage: UnspentOutputStorage,
        blockInfoStorage: BlockInfoStorage,
        syncConfigs: List<SyncConfig>
    ) : this(
        publicKeyManager, addressConverter, transactionStorage, utxoStorage, blockInfoStorage, syncConfigs,
        newHttpClient = { null }
    )

    init {
        require(syncConfigs.isNotEmpty()) { "At least one SyncConfig must be provided" }
    }

    private val _syncState = MutableStateFlow<SyncState>(SyncState.NotSynced)
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    // DROP_OLDEST so a slow or absent event collector can't suspend the sync loop
    // indefinitely. Consumers that need the current state should observe syncState
    // (a StateFlow with always-available current value) or call getBalance()
    // directly rather than rely on event replay.
    private val _events = MutableSharedFlow<WalletEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<WalletEvent> = _events.asSharedFlow()

    private var syncJob: Job? = null
    private var api: BlockchainExplorerApi? = null
    private var activeSyncConfig: SyncConfig = syncConfigs.first()

    /**
     * The newest block that the active explorer last reported, or null before it did. It can
     * be below the stored tip, which stays when an explorer is behind it.
     */
    @Volatile
    internal var explorerTip: BlockInfo? = null
        private set

    // Consecutive incremental-poll failures, used to debounce transient blips so
    // a single dropped poll doesn't surface as SyncState.Error. See
    // INCREMENTAL_FAILURE_TOLERANCE. Reset to 0 on any clean poll and on start().
    private var consecutiveIncrementalFailures = 0

    // The configs that failed before activeSyncConfig took over. Every Synced
    // carries them for as long as that fallback is in use.
    private var fallbackWarnings: List<SyncState.Warning> = emptyList()

    // The error of each address that the last full sync of this run, and the polls since,
    // could not read, by path. Storage marks the same ones, unless a custom
    // PublicKeyStorage lost it.
    private var addressErrors: Map<String, Exception> = emptyMap()

    // True when the unread addresses changed, or storage failed while restoreState() counted
    // them, and no Synced shows it yet. The next clean poll counts them again.
    private var warningsOutdated = false

    // True from before a sync changes the stored coins until BalanceUpdated reports them. So
    // when storage fails in between, the next clean poll still reports them.
    private var balanceOutdated = false

    // The transactions whose status or block changed since the last correctCoins().
    private val changedTxIds = mutableSetOf<String>()

    // Shared by all address reads. Used only under syncMutex.
    private val walletScripts = WalletScripts(publicKeyManager, addressConverter)

    // For removePendingTransaction(), which does not hold syncMutex.
    private val removalScripts = WalletScripts(publicKeyManager, addressConverter)

    /** What the last read of an address left open: the [txIds] whose stored amount it could not check. */
    private class OpenAmounts(val chainTxCount: Int, val chainTipTxid: String?, val txIds: Set<String>)

    // By key path. Storage says that these addresses have no recorded history, so that a sync
    // after a restart reads it all again. Until then, only the open transactions are needed.
    private val openAmounts = mutableMapOf<String, OpenAmounts>()

    // Held by the start sync with all its fallbacks, by each poll and by each refresh(),
    // for all that they do to the state and the client. So none of them sees or changes
    // the half-done work of another.
    private val syncMutex = Mutex()

    // Parent of the running and waiting refresh() calls, so that stop() can end them.
    private val refreshes = SupervisorJob()

    private val baseUrl: String
        get() = when (val config = activeSyncConfig) {
            is SyncConfig.MempoolSpace -> config.baseUrl
            is SyncConfig.BlockStream -> config.baseUrl
            is SyncConfig.CustomApi -> config.baseUrl
        }

    private fun buildApi(): BlockchainExplorerApi = when (val config = activeSyncConfig) {
        is SyncConfig.BlockStream -> BlockchainExplorerApi(config, newHttpClient())
        else -> BlockchainExplorerApi(baseUrl, newHttpClient())
    }

    private val pollingInterval: Long
        get() = when (val config = activeSyncConfig) {
            is SyncConfig.MempoolSpace -> config.pollingIntervalMs
            is SyncConfig.BlockStream -> config.pollingIntervalMs
            is SyncConfig.CustomApi -> config.pollingIntervalMs
        }

    /**
     * Start synchronization.
     *
     * The [mode] controls whether a full sync runs, whether polling runs, or both.
     * See [SyncMode] for per-mode semantics and preconditions.
     *
     * For modes that include a full sync, tries each configured [SyncConfig] in
     * order until one succeeds. If all fail, reports the last error.
     */
    suspend fun start(scope: CoroutineScope, mode: SyncMode = SyncMode.Continuous) {
        if (syncJob?.isActive == true) {
            log.d { "start(mode=$mode): already active, skipping" }
            return
        }
        log.i { "start(mode=$mode)" }

        // Reset to NotSynced before launching so any stale terminal value from a
        // previous run (stop() doesn't clear _syncState) doesn't make
        // BitcoinKit.start()'s `syncState.first { Synced || Error }` await return
        // immediately on a restart, before the new sync has had a chance to run.
        _syncState.value = SyncState.NotSynced
        consecutiveIncrementalFailures = 0
        addressErrors = emptyMap()
        // Storage can have been cleared since the last run.
        openAmounts.clear()
        explorerTip = null

        syncJob = scope.launch {
            try {
                when (mode) {
                    SyncMode.OneShot, SyncMode.Continuous -> {
                        val succeeded = syncMutex.withLock {
                            val lastError = tryStartWithFallbacks()
                            if (lastError != null) {
                                log.e(lastError) { "Sync failed across all configured sync configs" }
                                _syncState.value = SyncState.Error(lastError.message ?: "Sync failed", lastError)
                                _events.emit(WalletEvent.SyncStateChanged(_syncState.value))
                                _events.emit(WalletEvent.WalletError(lastError.message ?: "Sync failed", lastError))
                            }
                            if (mode == SyncMode.OneShot) {
                                // No polling follows, so release the HTTP client eagerly instead of
                                // holding it open until the caller remembers to call stop().
                                log.d { "OneShot complete, releasing HTTP client" }
                                api?.close()
                                api = null
                            }
                            lastError == null
                        }
                        if (mode == SyncMode.OneShot || !succeeded) return@launch
                        log.i { "Entering poll loop (intervalMs=$pollingInterval)" }
                        pollLoop()
                    }
                    SyncMode.IncrementalOnly -> {
                        // Caller's contract: local storage is already fresh. Bind the API
                        // against the current activeSyncConfig (which may be a fallback
                        // established by a previous Continuous/OneShot sync) without doing
                        // a full scan, mark the kit Synced immediately, then start polling.
                        log.i { "IncrementalOnly: skipping full sync, marking Synced and polling" }
                        syncMutex.withLock {
                            api?.close()
                            api = buildApi()
                            try {
                                setSynced()
                            } catch (e: Exception) {
                                currentCoroutineContext().ensureActive()
                                // Storage failed. Say so, but poll: a clean poll sets Synced.
                                log.w(e) { "IncrementalOnly: could not read storage, polling anyway" }
                                _syncState.value = SyncState.Error(e.message ?: "Sync failed", e)
                                _events.emit(WalletEvent.SyncStateChanged(_syncState.value))
                            }
                        }

                        pollLoop()
                    }
                }
            } catch (e: CancellationException) {
                // stop() cancels this job via cancelAndJoin. Without flipping syncState
                // to a terminal value, BitcoinKit.start()'s `syncState.first { Synced ||
                // Error }` from a different coroutine would hang forever. StateFlow
                // updates are synchronous so they still run mid-cancellation; rethrow
                // to keep the structured-concurrency contract.
                _syncState.value = SyncState.Error("Sync cancelled", e)
                throw e
            } catch (e: Throwable) {
                // Unexpected non-CE error — for example, buildApi() throwing in the
                // IncrementalOnly path before _syncState gets set to Synced, or an
                // IllegalStateException out of the API construction. Without this
                // catch, awaiters of `first { Synced || Error }` would also hang.
                // Swallow rather than rethrow: the caller observes Error via
                // syncState and decides what to do; rethrowing would surface in the
                // wallet's scope's uncaught-exception handler instead.
                log.e(e) { "Unexpected error in sync coroutine" }
                _syncState.value = SyncState.Error(e.message ?: "Unexpected sync failure", e)
            } finally {
                // Defense in depth: even if some future code path slips past both
                // catches without writing a terminal state, force one here. No-op if
                // the state is already Synced or Error.
                val current = _syncState.value
                if (current !is SyncState.Synced && current !is SyncState.Error) {
                    _syncState.value = SyncState.Error("Sync exited without a terminal state", null)
                }
            }
        }
    }

    private suspend fun CoroutineScope.pollLoop() {
        while (isActive) {
            delay(pollingInterval)
            syncMutex.withLock { performIncrementalSync() }
        }
    }

    /**
     * Try each sync config in order. Returns null on success, or the last exception on total failure.
     */
    private suspend fun tryStartWithFallbacks(): Exception? {
        var lastError: Exception? = null
        val warnings = mutableListOf<SyncState.Warning>()

        for ((index, config) in syncConfigs.withIndex()) {
            val configName = config::class.simpleName ?: "Unknown"
            log.i { "Trying sync config ${index + 1}/${syncConfigs.size}: $configName" }
            activeSyncConfig = config
            explorerTip = null
            fallbackWarnings = warnings.toList()
            api?.close()
            api = buildApi()

            try {
                performFullSync()
                log.i { "Sync succeeded with $configName" }
                return null // success
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                val hasMoreFallbacks = index < syncConfigs.size - 1
                warnings.add(
                    SyncState.Warning(
                        configName = configName,
                        message = e.message ?: "Sync failed",
                        cause = e
                    )
                )
                if (hasMoreFallbacks) {
                    log.w(e) { "Sync failed with $configName, trying fallback" }
                    _events.emit(
                        WalletEvent.WalletError(
                            "Sync failed with $configName: ${e.message}, trying fallback...",
                            e
                        )
                    )
                } else {
                    log.w(e) { "Sync failed with $configName (no more fallbacks)" }
                }
            }
        }

        return lastError
    }

    /**
     * Stop synchronization, and end each [refresh] that runs or waits. Suspends
     * until the sync coroutine and those calls have actually exited, so callers
     * that immediately follow `stop()` with state mutations (e.g. `clearData()`
     * wiping storage) don't race against an in-flight sync write.
     */
    suspend fun stop() {
        log.i { "stop()" }
        syncJob?.cancelAndJoin()
        syncJob = null
        api?.close()
        api = null
        refreshes.cancelChildren()
        refreshes.children.forEach { it.join() }
    }

    /**
     * Trigger a manual refresh, after any sync that is running. Like
     * [getRawTransaction], it needs a running sync: without one it ends in
     * [SyncState.Error]. To sync again after a [SyncMode.OneShot] sync, call [stop]
     * and then [start]. When the sync ends or [stop] is called while this waits, it
     * returns and leaves the state as it is.
     */
    suspend fun refresh() {
        log.i { "refresh() — forcing full sync" }
        val hadSync = api != null || syncJob?.isActive == true
        val work = CoroutineScope(currentCoroutineContext() + refreshes).launch {
            syncMutex.withLock {
                if (api == null && hadSync) {
                    log.i { "refresh(): the sync ended before it could start, skipping" }
                } else {
                    refreshLocked()
                }
            }
        }
        try {
            work.join()
        } catch (e: CancellationException) {
            // The caller was cancelled. Its Job is not the parent of the work.
            withContext(NonCancellable) { work.cancelAndJoin() }
            throw e
        }
    }

    private suspend fun refreshLocked() {
        val stateBefore = _syncState.value
        try {
            performFullSync()
        } catch (e: CancellationException) {
            withContext(NonCancellable) { restoreState(stateBefore) }
            throw e
        } catch (e: Exception) {
            log.e(e) { "refresh() failed" }
            _syncState.value = SyncState.Error(e.message ?: "Sync failed", e)
            _events.emit(WalletEvent.SyncStateChanged(_syncState.value))
        }
    }

    /**
     * Get recommended fee rates.
     */
    suspend fun getRecommendedFees(): FeeEstimates? {
        return try {
            val fees = api?.getRecommendedFees()
            log.d { "getRecommendedFees: $fees" }
            fees
        } catch (e: Exception) {
            log.w(e) { "getRecommendedFees failed" }
            null
        }
    }

    /**
     * Broadcast a transaction.
     * @return transaction ID if successful
     */
    suspend fun broadcastTransaction(rawTxHex: String): Result<String> {
        return try {
            val currentApi = api
            if (currentApi == null) {
                log.w { "broadcastTransaction: API not initialized" }
                return Result.failure(NoExplorerClientException())
            }
            log.i { "Broadcasting transaction (${rawTxHex.length / 2} bytes)" }
            val txId = currentApi.broadcastTransaction(rawTxHex)
            log.i { "Broadcast succeeded: txId=$txId" }
            Result.success(txId)
        } catch (e: Exception) {
            log.e(e) { "Broadcast failed" }
            Result.failure(e)
        }
    }

    /**
     * Fetch a transaction's raw hex from the active explorer. Like
     * [broadcastTransaction], it needs a running sync: before [start], after a
     * [SyncMode.OneShot] sync and after [stop] there is no client.
     * @throws IllegalStateException when there is no client
     */
    suspend fun getRawTransaction(txId: String): String {
        val currentApi = api
            ?: throw IllegalStateException("No explorer client: the kit is not running a Continuous or IncrementalOnly sync")
        return currentApi.getRawTransaction(txId)
    }

    /** See [io.sourlabs.btc.wallet.api.BitcoinKit.removePendingTransaction], which runs one at a time. */
    internal suspend fun removePendingTransaction(txId: String) {
        val tx = requirePending(txId).transaction
        val currentApi = api ?: throw TransactionRemovalException.ExplorerUnavailable(txId, NoExplorerClientException())
        val isKnown = try {
            withTimeout(REMOVAL_TIMEOUT_MS) { isKnown(currentApi, txId) }
        } catch (e: Exception) {
            // The timeout looks like a cancellation of this call. So can stop(), which closes the client.
            currentCoroutineContext().ensureActive()
            throw TransactionRemovalException.ExplorerUnavailable(txId, e)
        }
        if (isKnown) throw TransactionRemovalException.KnownToExplorer(txId)

        val keyByScript = removalScripts.load()
        val inputPaths = inputPaths(tx, keyByScript)
        publicKeyManager.withCoinsLock {
            // A sync can have found the transaction since.
            requirePending(txId)
            val changePaths = ownChangePaths(txId, tx, keyByScript)
            currentCoroutineContext().ensureActive()
            // Once the entry is gone, no later call can free its change address.
            withContext(NonCancellable) {
                publicKeyManager.markToReread(inputPaths)
                transactionStorage.deleteTransaction(txId)
                changePaths.forEach { publicKeyManager.markAsUnused(it) }
            }
        }
        log.i { "Removed pending txId=$txId, which the explorer does not know" }
    }

    /** Whether the explorer knows the transaction [txId]. Throws when it can't tell. */
    private suspend fun isKnown(currentApi: BlockchainExplorerApi, txId: String): Boolean = try {
        currentApi.getTransaction(txId)
        true
    } catch (e: Exception) {
        if (!e.isNotFound()) throw e
        // With a wrong base URL, a server answers 404 to everything. One that lags behind, or is on
        // another chain, can lack a transaction that is in a block. So its chain must have the
        // stored tip. After a reorg, the next sync stores the new one.
        val storedTip = blockInfoStorage.getLastBlockInfo()
        val blocks = currentApi.getBlocks()
        check(blocks.isNotEmpty()) { "The explorer returned no blocks" }
        check(storedTip == null || blocks.first().height >= storedTip.height) {
            "The explorer is at height ${blocks.first().height}, behind the stored tip ${storedTip?.height}"
        }
        check(compareStoredTip(currentApi, storedTip, blocks) == StoredTip.KEPT) {
            "The explorer's chain is not known to have the stored tip ${storedTip?.height}"
        }
        false
    }

    /**
     * The key paths of the coins that [tx] spends. A deleted coin no longer tells its path, but
     * the stored transaction that it comes from does. If one path stays unknown, those of all keys.
     */
    private suspend fun inputPaths(
        tx: Transaction,
        keyByScript: Map<ByteVector, WalletPublicKey>
    ): List<String> = tx.txIn.map { input ->
        val coin = input.outPoint
        utxoStorage.getUtxo(UnspentOutput.idOf(coin))?.publicKeyPath
            ?: transactionStorage.getTransaction(coin.txid.toString())
                ?.transaction?.txOut?.getOrNull(coin.index.toInt())
                ?.let { keyByScript[it.publicKeyScript]?.path }
            ?: return keyByScript.values.map { it.path }
    }

    /**
     * The paths of the change keys that can be unused again without [tx], stored as [txId]. The
     * caller holds the lock of [PublicKeyManager.withCoinsLock].
     */
    private suspend fun ownChangePaths(
        txId: String,
        tx: Transaction,
        keyByScript: Map<ByteVector, WalletPublicKey>
    ): List<String> {
        val scripts = tx.txOut.map { it.publicKeyScript }.filter { script ->
            val key = keyByScript[script]
            key != null && !key.isExternal && publicKeyManager.canMarkAsUnused(key.path)
        }
        // Most often there is at most one. Without any, do not read the whole history.
        if (scripts.isEmpty()) return emptyList()
        val others = transactionStorage.getTransactions().filter { it.txId != txId }
        return scripts
            .filter { script -> others.none { other -> other.transaction.txOut.any { it.publicKeyScript == script } } }
            .map { keyByScript.getValue(it).path }
    }

    private suspend fun requirePending(txId: String): WalletTransaction {
        val tx = transactionStorage.getTransaction(txId)
        if (tx?.status != TransactionStatus.PENDING) throw TransactionRemovalException.NotPending(txId, tx?.status)
        return tx
    }

    /**
     * Get current block height.
     */
    suspend fun getCurrentBlockHeight(): Int? {
        blockInfoStorage.getLastBlockInfo()?.height?.let {
            log.d { "getCurrentBlockHeight: cached=$it" }
            return it
        }
        return try {
            val height = api?.getBlockHeight()
            log.d { "getCurrentBlockHeight: fetched=$height" }
            height
        } catch (e: Exception) {
            log.w(e) { "getCurrentBlockHeight failed" }
            null
        }
    }

    /** Run one full sync, from [knownBlocks] if the caller has just read them. The caller holds [syncMutex]. */
    private suspend fun performFullSync(knownBlocks: List<ApiBlock>? = null) {
        val currentApi = api ?: throw IllegalStateException("API not initialized")

        val startMs = Clock.System.now().toEpochMilliseconds()
        log.i { "Full sync: starting" }
        _syncState.value = SyncState.Syncing(0.0, "Starting sync...")
        _events.emit(WalletEvent.SyncStateChanged(_syncState.value))

        // Fetch tip metadata in a single call. /blocks returns the 10 most recent
        // blocks with full info: the first is the tip, the others help to detect a reorg.
        val blocks = knownBlocks ?: currentApi.getBlocks()
        val tip = blocks.firstOrNull()
            ?: error("Esplora /blocks returned an empty response; backend may be misconfigured")
        log.i { "Full sync: chain tip height=${tip.height} hash=${tip.id}" }
        val blockInfo = tip.toBlockInfo()
        explorerTip = blockInfo

        var newKeys = (publicKeyManager.getExternalPublicKeys() + publicKeyManager.getInternalPublicKeys())
            .map { withOpenCursor(it) }

        // At a new tip, no address is read yet. Say so in storage before the tip is
        // saved, so that a sync that is cancelled or killed halfway still shows. The
        // sync compares with the counts in newKeys, so the delta fetch still works.
        val storedTip = blockInfoStorage.getLastBlockInfo()
        val check = ChainCheck(
            storedTip, compareStoredTip(currentApi, storedTip, blocks), blocks,
            // Without a new tip there are no suspects, so the history is not read.
            if (storedTip == null || storedTip.hash == tip.id) emptyList()
            else transactionStorage.getTransactionsByStatus(TransactionStatus.CONFIRMED)
        )
        val isKept = check.storedTip == StoredTip.KEPT
        if (storedTip?.hash != tip.id) {
            newKeys = newKeys.map { key ->
                // The delta fetch ends at the newest transaction of the last sync. If that one
                // can have moved, unknown transactions can now be below it, so forget it.
                val forgetTxs = key.lastSyncedChainTipTxid in check.suspectTxIds
                publicKeyManager.markUnread(key.path, forgetTxs)
                if (forgetTxs) openAmounts[key.path]?.let {
                    openAmounts[key.path] = OpenAmounts(it.chainTxCount, chainTipTxid = null, it.txIds)
                }
                // After a reorg, the counts can be the same while the transactions are not.
                if (!isKept || forgetTxs) key.copy(lastSyncedChainTxCount = UNREAD_TX_COUNT) else key
            }
        }
        // Saved before the loops: confirmations need it for the UTXOs that the sync stores.
        // With suspects, it is saved after their check instead: if this sync ends before that,
        // the next one finds the same reorg and repeats the work. A lower tip is not saved: the
        // blocks above it can be replaced, and the next sync must still check them.
        val saveTipLast = !isKept || check.suspects.isNotEmpty()
        if (storedTip != null && tip.height < storedTip.height) {
            log.i { "Full sync: the explorer is behind the stored tip (height=${storedTip.height}), keeping it" }
            blockInfoStorage.saveBlockInfo(storedTip.copy(hash = NOT_COMPARED))
        } else if (!saveTipLast) {
            saveTip(blockInfo)
        }

        val seenPaths = mutableSetOf<String>()
        val errors = scanAddresses(currentApi, newKeys, check, seenPaths) { progress, description ->
            _syncState.value = SyncState.Syncing(progress, description)
        }
        addressErrors = errors

        // Nothing was read, so this config failed: let the caller try a fallback or
        // report the error.
        if (errors.isNotEmpty() && errors.size == seenPaths.size) {
            val first = errors.values.first()
            throw IllegalStateException("All ${seenPaths.size} addresses failed to sync: ${first.message}", first)
        }

        val settled = checkSuspects(currentApi, check)
        correctCoins()
        if (saveTipLast && settled) saveTip(blockInfo)

        val synced = setSynced()
        synced.warnings.lastOrNull { it.failedAddresses > 0 }?.let {
            _events.emit(WalletEvent.WalletError(it.message, it.cause))
        }

        // Emit balance update
        val balance = emitBalance()
        log.i {
            "Full sync: completed in ${synced.lastSyncTime - startMs}ms " +
                "(errors=${errors.size}, balance=${balance.spendable} spendable / ${balance.unconfirmed} unconfirmed sat)"
        }
    }

    /**
     * Read the addresses that are not read at the stored tip [lastBlock] again, without a
     * full sync. The poll that calls this has seen no new block; [knownBlocks] are the
     * explorer's blocks if it read them. The state does not go to Syncing, and addresses that
     * fail again only keep their warning, so that a poll does not disturb a wallet that works.
     * The caller reports the balance and the warnings that this leaves outdated.
     */
    private suspend fun retryUnreadAddresses(
        currentApi: BlockchainExplorerApi,
        lastBlock: BlockInfo,
        knownBlocks: List<ApiBlock>?
    ) {
        val keys = publicKeyManager.getAllPublicKeys()
        val unread = keys.filter { isUnread(it) }
        if (unread.isEmpty()) return

        val blocks = knownBlocks ?: try {
            currentApi.getBlocks()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(e) { "Incremental sync: no blocks, so ${unread.size} unread addresses wait for the next poll" }
            return
        }
        // The answer can come from another server. What is read must belong to the stored tip.
        if (blocks.firstOrNull()?.id != lastBlock.hash) return

        log.i { "Incremental sync: reading ${unread.size} unread addresses again" }
        val unreadPaths = unread.map { it.path }.toSet()
        // The full sync that saved this tip has settled what a reorg changed, so no suspects.
        val check = ChainCheck(lastBlock, StoredTip.KEPT, blocks, confirmed = emptyList())
        val seenPaths = keys.mapNotNullTo(mutableSetOf()) { key -> key.path.takeUnless { it in unreadPaths } }
        val errors = scanAddresses(
            currentApi,
            // Also when a custom storage lost the mark, equal counts must not skip the read.
            unread.map { withOpenCursor(it).copy(lastSyncedChainTxCount = UNREAD_TX_COUNT) },
            check,
            seenPaths
        )
        addressErrors = errors
        // Set before storage is used again: if it fails, the next clean poll shows the change.
        // An address that fails after its probe can still have derived new ones.
        if (errors.keys != unreadPaths || seenPaths.size != keys.size) warningsOutdated = true
        correctCoins()
        val scanned = unread.size + seenPaths.size - keys.size
        // When nothing was read, the sync time stays, and the poll only updates the warnings.
        if (errors.size < scanned) setSynced()
    }

    /**
     * Read the addresses of [keys], and of the keys that this derives.
     * @param seenPaths the paths that are not new keys. The paths that this scans are added.
     * @return the error of each address that could not be read, by path
     */
    private suspend fun scanAddresses(
        currentApi: BlockchainExplorerApi,
        keys: List<WalletPublicKey>,
        check: ChainCheck,
        seenPaths: MutableSet<String>,
        onProgress: (progress: Double, description: String) -> Unit = { _, _ -> }
    ): Map<String, Exception> {
        // Probe each address first. A used address extends the gap, which derives new
        // keys, so repeat with only the new keys until a pass derives none. The
        // transactions are read after that, when the wallet knows all of its keys:
        // the amount of a transaction is computed from the keys known then. A key that a
        // failed probe hides corrects it in a later scan, which reads the new address.
        var newKeys = keys
        val probed = mutableListOf<Pair<WalletPublicKey, AddressResponse>>()
        val errors = mutableMapOf<String, Exception>()
        // The keys not known to be used whose probe failed.
        val unknownKeys = mutableListOf<WalletPublicKey>()
        var passes = 0
        while (newKeys.isNotEmpty()) {
            if (passes == MAX_GAP_PASSES) {
                log.w { "Address scan: stopped after $passes passes; ${newKeys.size} new addresses wait for the next poll" }
                break
            }
            passes++
            val probedBefore = seenPaths.size
            newKeys.mapTo(seenPaths) { it.path }

            val totalAddresses = seenPaths.size
            log.i {
                val external = newKeys.count { it.isExternal }
                "Address scan: pass $passes, probing ${newKeys.size} addresses " +
                    "($external external + ${newKeys.size - external} internal)"
            }

            for ((i, key) in newKeys.withIndex()) {
                val address = addressConverter.toAddress(key)
                val done = probedBefore + i

                // Probing is the first half of the progress.
                onProgress(done / (2.0 * totalAddresses), "Checking address ${done + 1}/$totalAddresses")

                try {
                    val addressInfo = currentApi.getAddress(address)
                    if (addressInfo.chainStats.txCount + addressInfo.mempoolStats.txCount > 0) {
                        // Also when this copy of the key is used: a removal can have undone that.
                        publicKeyManager.withCoinsLock { publicKeyManager.recordHistory(key.path) }
                    }
                    probed += key to addressInfo
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errors[key.path] = e
                    if (!key.isUsed) unknownKeys += key
                    log.w(e) { "Address probe failed for $address (${key.path}); continuing" }
                    markUnread(key)
                }
            }

            newKeys = (publicKeyManager.getExternalPublicKeys() + publicKeyManager.getInternalPublicKeys())
                .filter { it.path !in seenPaths }
            // Derived just now, so not read at any tip. This also counts the keys that the
            // pass limit leaves over.
            newKeys.forEach { markUnread(it) }
        }

        // After the pass limit, newKeys holds the keys that were not probed. An explorer that is
        // behind the stored tip can report a used address as unused.
        val knowsAllKeys = newKeys.isEmpty() && !check.isBehind && !canHideKeys(unknownKeys)

        for ((i, entry) in probed.withIndex()) {
            val (key, addressInfo) = entry
            val address = addressConverter.toAddress(key)

            onProgress(0.5 + i / (2.0 * probed.size), "Syncing address ${i + 1}/${probed.size}")

            try {
                syncAddress(currentApi, key, address, addressInfo, check, knowsAllKeys)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors[key.path] = e
                log.w(e) { "Address sync failed for $address (${key.path}); continuing" }
                markUnread(key)
            }
        }
        return errors
    }

    /**
     * Whether one of [unknownKeys], whose probe failed, can have keys behind it that are not
     * derived. One below the last used key of its chain has none: the gap counts from that key.
     */
    private suspend fun canHideKeys(unknownKeys: List<WalletPublicKey>): Boolean {
        if (unknownKeys.isEmpty()) return false
        val unknownPaths = unknownKeys.map { it.path }.toSet()
        val used = publicKeyManager.getAllPublicKeys().filter { it.isUsed && it.path !in unknownPaths }
        return unknownKeys.any { key -> used.none { it.isExternal == key.isExternal && it.index > key.index } }
    }

    /** What a full sync knows about the block of the stored tip. */
    private enum class StoredTip {
        /** The explorer's chain has it, or ends below it. Also when there is no stored tip. */
        KEPT,

        /** The explorer's chain has another block at its height: a reorg. */
        REPLACED,

        /** The explorer can't tell, or the last sync could not compare it. */
        UNKNOWN
    }

    /**
     * What one full sync must know about the blocks that a reorg can have replaced. [blocks]
     * are the newest ones of the explorer's chain. [confirmed] are the transactions that the
     * wallet stored as confirmed before this sync.
     */
    private class ChainCheck(
        private val stored: BlockInfo?,
        val storedTip: StoredTip,
        private val blocks: List<ApiBlock>,
        confirmed: List<WalletTransaction>
    ) {
        val tipHeight = blocks.first().height

        /** Whether the explorer's chain ends below the stored tip. */
        val isBehind = stored != null && tipHeight < stored.height

        /** The highest block that is taken to be the same in the old and the new chain. */
        val safeHeight = minOf(stored?.height ?: tipHeight, tipHeight) - REORG_DEPTH

        /** The transactions of [confirmed] above [safeHeight]. */
        val recentTxIds: Set<String>

        /**
         * The transactions of [confirmed] whose block can be gone. When the stored tip was kept,
         * those are the ones above it: the hash of their block was never compared. One above the
         * explorer's tip waits for a later sync, because this explorer can't know its block.
         */
        val suspects: List<WalletTransaction>
        val suspectTxIds: Set<String>

        /** The transactions that this sync read in a block of the explorer's chain, and stored. */
        val storedInBlock = mutableSetOf<String>()

        init {
            val recent = confirmed.filter { (it.blockHeight ?: 0) > safeHeight }
            val comparedHeight = if (storedTip == StoredTip.KEPT) stored?.height ?: tipHeight else safeHeight
            recentTxIds = recent.map { it.txId }.toSet()
            suspects = recent.filter { (it.blockHeight ?: 0) in comparedHeight + 1..tipHeight }
            suspectTxIds = suspects.map { it.txId }.toSet()
        }

        /** Whether [status] names a block that is known not to be in the explorer's chain. */
        fun isOtherChain(status: ApiTxStatus): Boolean {
            val hash = status.blockHash ?: return false
            if (storedTip == StoredTip.REPLACED && hash == stored?.hash) return true
            return blocks.any { it.height == status.blockHeight && it.id != hash }
        }
    }

    /**
     * Whether the chain of the explorer, whose newest blocks are [blocks], still has [stored].
     * A chain that ends below it is no sign of a reorg: one server of the explorer can lag
     * behind another.
     */
    private suspend fun compareStoredTip(
        currentApi: BlockchainExplorerApi,
        stored: BlockInfo?,
        blocks: List<ApiBlock>
    ): StoredTip {
        if (stored == null || blocks.first().height < stored.height) return StoredTip.KEPT
        if (stored.hash == NOT_COMPARED) return StoredTip.UNKNOWN
        val hash = blocks.firstOrNull { it.height == stored.height }?.id ?: try {
            currentApi.getBlockHash(stored.height)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(e) { "No block hash for height ${stored.height}, so the stored tip can't be compared" }
            return StoredTip.UNKNOWN
        }
        if (hash == stored.hash) return StoredTip.KEPT
        log.i { "Chain reorg: the block at height ${stored.height} is no longer ${stored.hash}" }
        return StoredTip.REPLACED
    }

    /**
     * Settle what the address reads of this sync left open: ask for each suspect of [check]
     * that is still stored as confirmed, and that no address read stored in a block.
     * @return false if one stays open. The stored tip must stay then, so that the next sync
     * finds the same suspects.
     */
    private suspend fun checkSuspects(currentApi: BlockchainExplorerApi, check: ChainCheck): Boolean {
        var settled = true
        for (tx in check.suspects) {
            if (tx.txId in check.storedInBlock) continue
            if (transactionStorage.getTransaction(tx.txId)?.status != TransactionStatus.CONFIRMED) continue
            val found = try {
                currentApi.getTransaction(tx.txId).status
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.w(e) { "Full sync: could not get txId=${tx.txId}" }
                if (e.isNotFound()) {
                    transactionStorage.revertConfirmation(tx.txId)
                    onInvalidated(transactionStorage.invalidate(listOf(tx)))
                    continue
                }
                null
            }
            val height = found?.blockHeight
            when {
                // This server is still on the old chain.
                found != null && check.isOtherChain(found) -> settled = false

                found?.confirmed == true && height != null -> {
                    transactionStorage.updateConfirmation(tx.txId, height, found.blockTime ?: 0)
                    changedTxIds += tx.txId
                    invalidateConflicts(tx, inBlock = true)
                }

                // A failed request is no sign of a reorg.
                found == null && check.storedTip != StoredTip.REPLACED -> settled = false

                // After a reorg, it can't count as confirmed without an answer. As RELAYED,
                // each poll asks again.
                else -> {
                    transactionStorage.revertConfirmation(tx.txId)
                    onStatusChanged(tx.txId, tx.status, TransactionStatus.RELAYED)
                }
            }
        }
        return settled
    }

    /**
     * Make the stored coins follow the transactions that changed, also where the read of an
     * address failed: a coin gets the height of its transaction, and those of an invalid one
     * are deleted. The next full sync reads the coins of their addresses again.
     */
    private suspend fun correctCoins() {
        val invalid = transactionStorage.getTransactionsByStatus(TransactionStatus.INVALID).map { it.txId }.toSet()
        val heights = (changedTxIds - invalid).mapNotNull { transactionStorage.getTransaction(it) }
            .associate { it.txId to it.blockHeight }
        fun UnspentOutput.isWrong(): Boolean {
            val txId = transactionHash.toHex()
            return txId in invalid || (txId in heights && heights[txId] != blockHeight)
        }

        val wrong = if (invalid.isEmpty() && heights.isEmpty()) emptyList()
        else utxoStorage.getAllUtxos().filter { it.isWrong() }
        if (wrong.isNotEmpty()) {
            balanceOutdated = true
            val keys = wrong.mapNotNull { publicKeyManager.findByPath(it.publicKeyPath) }
            publicKeyManager.changeCoins(keys, reread = true) {
                // Read again: a spend can have changed them since.
                for (coin in wrong.mapNotNull { utxoStorage.getUtxo(it.id) }) {
                    val txId = coin.transactionHash.toHex()
                    if (txId in invalid) utxoStorage.deleteUtxo(coin.id)
                    else utxoStorage.saveUtxo(coin.copy(blockHeight = heights[txId]))
                }
            }
        }
        changedTxIds.clear()
    }

    private fun Exception.isNotFound() =
        this is ClientRequestException && response.status == HttpStatusCode.NotFound

    /** Emit a changed status, and remember to correct the coins of the transaction. */
    private suspend fun onStatusChanged(txId: String, old: TransactionStatus, new: TransactionStatus) {
        log.i { "Status of txId=$txId: $old → $new" }
        changedTxIds += txId
        _events.emit(WalletEvent.TransactionStatusChanged(txId, old, new))
    }

    /** Store the type, amount and fee of [new] for the stored transaction [old], and report it. */
    private suspend fun correctTransaction(old: WalletTransaction, new: WalletTransaction) {
        // Read again: its status can have changed too.
        val row = transactionStorage.getTransaction(new.txId) ?: return
        // No later sync reports a corrected row, so stop() must not come between the two.
        withContext(NonCancellable) {
            transactionStorage.updateImpact(new.txId, new.type, new.amount, new.fee)
            _events.emit(
                WalletEvent.TransactionCorrected(row.copy(type = new.type, amount = new.amount, fee = new.fee))
            )
        }
        log.i { "Corrected txId=${new.txId}: ${old.type} ${old.amount} sat → ${new.type} ${new.amount} sat" }
    }

    /** [key] with the real count and cursor of its last read, if that left amounts open. */
    private fun withOpenCursor(key: WalletPublicKey): WalletPublicKey {
        val open = openAmounts[key.path] ?: return key
        // Another count than the 0 of recordRead() asks for a new read, so keep it.
        val count = if (key.lastSyncedChainTxCount == 0) open.chainTxCount else key.lastSyncedChainTxCount
        return key.copy(lastSyncedChainTxCount = count, lastSyncedChainTipTxid = open.chainTipTxid)
    }

    /** Record a read of the address of [path] that left the amounts of [openTxIds] unchecked. */
    private suspend fun recordRead(
        path: String,
        chainTxCount: Int,
        mempoolTxCount: Int,
        chainTipTxid: String?,
        openTxIds: Set<String>
    ) {
        if (openTxIds.isEmpty()) {
            publicKeyManager.recordSyncState(path, chainTxCount, mempoolTxCount, chainTipTxid)
            openAmounts.remove(path)
        } else {
            log.i { "The amounts of ${openTxIds.size} transactions of $path wait for a later sync" }
            publicKeyManager.recordSyncState(path, chainTxCount = 0, mempoolTxCount, chainTipTxid = null)
            openAmounts[path] = OpenAmounts(chainTxCount, chainTipTxid, openTxIds)
        }
    }

    /**
     * Get the transactions [txIds], up to the first that the explorer does not give with all its
     * prevouts. So an explorer that never does costs one request per address in each sync.
     */
    private suspend fun getCompleteTransactions(
        currentApi: BlockchainExplorerApi,
        txIds: Collection<String>
    ): List<ApiTransaction> {
        val complete = mutableListOf<ApiTransaction>()
        for (txId in txIds) {
            val tx = try {
                currentApi.getTransaction(txId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.w(e) { "Could not get txId=$txId to check its amount" }
                break
            }
            if (!tx.hasAllPrevouts) break
            complete += tx
        }
        return complete
    }

    /** Report the transactions that became invalid, given as they were [before]. */
    private suspend fun onInvalidated(before: List<WalletTransaction>) =
        before.forEach { onStatusChanged(it.txId, it.status, TransactionStatus.INVALID) }

    /**
     * Mark the stored transactions that conflict with [tx], which the network has.
     * @return those that it marked
     */
    private suspend fun invalidateConflicts(tx: WalletTransaction, inBlock: Boolean): List<WalletTransaction> {
        val spentCoins = tx.transaction.txIn.map { UnspentOutput.idOf(it.outPoint) }.toSet()
        return transactionStorage.invalidateConflicts(setOf(tx.txId), spentCoins, inBlock).also { onInvalidated(it) }
    }

    private fun ApiBlock.toBlockInfo() = BlockInfo(height = height, hash = id, timestamp = timestamp)

    private suspend fun saveTip(tip: BlockInfo) {
        blockInfoStorage.saveBlockInfo(tip)
        _events.emit(WalletEvent.NewBlock(tip.height, tip.hash, tip.timestamp))
    }

    /** Record that the address of [key] is not read at the stored tip. */
    private suspend fun markUnread(key: WalletPublicKey) = publicKeyManager.markUnread(key.path)

    /** Whether the address of the stored [key] is not read at the stored tip. */
    private fun isUnread(key: WalletPublicKey) =
        key.lastSyncedChainTxCount == UNREAD_TX_COUNT || key.path in addressErrors

    /** Set and emit [SyncState.Synced], and return it. */
    private suspend fun setSynced(): SyncState.Synced {
        val synced = SyncState.Synced(Clock.System.now().toEpochMilliseconds(), currentWarnings())
        warningsOutdated = false
        _syncState.value = synced
        _events.emit(WalletEvent.SyncStateChanged(synced))
        return synced
    }

    /**
     * Go back from Syncing to [stateBefore], after a full sync that was cancelled or
     * whose failure is tolerated. The warnings are new: that sync may have saved a
     * new tip and missed addresses. When storage cannot give them now, the old ones
     * stay until the next poll: a failure here must not end the poll loop.
     */
    private suspend fun restoreState(stateBefore: SyncState) {
        if (_syncState.value !is SyncState.Syncing) return
        val restored = if (stateBefore is SyncState.Synced) {
            try {
                stateBefore.copy(warnings = currentWarnings())
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                log.w(e) { "Could not read the sync warnings; keeping the old ones until the next poll" }
                warningsOutdated = true
                stateBefore
            }
        } else {
            stateBefore
        }
        _syncState.value = restored
        _events.emit(WalletEvent.SyncStateChanged(restored))
    }

    /**
     * The fallback warnings, and one about the addresses whose stored data is
     * incomplete, if any. That count comes from storage too, so it also holds for a
     * start in IncrementalOnly, which does not read the addresses.
     */
    private suspend fun currentWarnings(): List<SyncState.Warning> {
        val keys = publicKeyManager.getAllPublicKeys()
        val neverSynced = blockInfoStorage.getLastBlockInfo() == null
        val unread = if (neverSynced) {
            keys.size
        } else {
            keys.count { isUnread(it) }
        }
        if (unread == 0) return fallbackWarnings
        return fallbackWarnings + SyncState.Warning(
            configName = activeSyncConfig::class.simpleName ?: "Unknown",
            message = if (neverSynced) {
                "No full sync has run yet: $unread addresses not read"
            } else {
                "$unread of ${keys.size} addresses failed to sync"
            },
            cause = addressErrors.values.firstOrNull(),
            failedAddresses = unread
        )
    }

    /**
     * Sync a single address using the delta-fetch algorithm:
     *
     * 1. Take the current chain & mempool tx counts from [addressInfo], which
     *    [performFullSync] read with /address/{addr} (1 call).
     * 2. If neither count changed since last sync, skip remaining work — the
     *    fast path costs only the probe.
     * 3. Otherwise: paginate /txs/chain to fetch only the new confirmed txs
     *    (terminating on the stored cursor), refetch /txs/mempool when nonzero
     *    (handles RBF and mempool→chain promotion), and refetch /utxo so
     *    [TransactionProcessor.processUtxos] can prune any orphaned outputs.
     *
     * On a fresh wallet [WalletPublicKey.lastSyncedChainTipTxid] is null and
     * the pagination naturally walks the full history; on the steady state of
     * an unchanged address the cost is exactly 1 call.
     *
     * When the wallet spends from the address during the read, what was read may be
     * from before the spend. It is then dropped, and the address is read again.
     *
     * A stored transaction whose amount differs by the keys known now is corrected only if this
     * sync [knowsAllKeys] and the answer has all prevouts. Otherwise the stored amount can be the
     * right one, so it stays open: a later sync that knows all keys asks for that transaction. A
     * poll reads only unread addresses, so for the others that is the next such full sync. A
     * restart forgets which ones are open, so storage has the address as never read until then.
     */
    private suspend fun syncAddress(
        currentApi: BlockchainExplorerApi,
        key: WalletPublicKey,
        address: String,
        addressInfo: AddressResponse,
        check: ChainCheck,
        knowsAllKeys: Boolean
    ) {
        var current = addressInfo
        while (!readAndStoreAddress(currentApi, key, address, current, check, knowsAllKeys)) {
            log.d { "syncAddress $address: the wallet spent from it during the read, reading it again" }
            current = currentApi.getAddress(address)
        }
    }

    /** One try of [syncAddress]. False when a spend overtook it: then nothing is stored. */
    private suspend fun readAndStoreAddress(
        currentApi: BlockchainExplorerApi,
        key: WalletPublicKey,
        address: String,
        addressInfo: AddressResponse,
        check: ChainCheck,
        knowsAllKeys: Boolean
    ): Boolean {
        val spends = publicKeyManager.spendCount(key.path)
        val curChain = addressInfo.chainStats.txCount
        val curMempool = addressInfo.mempoolStats.txCount
        val prevChain = key.lastSyncedChainTxCount
        // From storage: since the sync read its keys, a spend can have marked this one to be read again.
        val prevMempool = (publicKeyManager.findByPath(key.path) ?: key).lastSyncedMempoolTxCount
        val prevTip = key.lastSyncedChainTipTxid

        val chainChanged = curChain != prevChain
        val mempoolChanged = curMempool != prevMempool
        // Fast path: skip the rest only when (1) counts match the last sync,
        // (2) mempool is empty — otherwise we must refetch /txs/mempool to
        // catch RBF replacements that swap one txid for another at the same
        // count, and (3) we don't have stale local UTXOs to prune. A used key
        // with no recorded cursor (prevTip == null) may carry UTXOs from a
        // Phase 1 sync or a prior reorg-to-zero; check storage directly so
        // the condition self-clears once reconciliation has run.
        val hasStaleUtxos = key.isUsed && prevTip == null &&
            utxoStorage.getUtxosForKey(key.path).isNotEmpty()
        val prevOpen = openAmounts[key.path]?.txIds.orEmpty()
        val canCheckOpen = knowsAllKeys && prevOpen.isNotEmpty()
        if (!chainChanged && !mempoolChanged && curMempool == 0 && !hasStaleUtxos && !canCheckOpen) {
            log.d { "syncAddress $address: unchanged (chain=$curChain, mempool=$curMempool), fast path" }
            // Storage can hold UNREAD_TX_COUNT for this key since the sync started.
            return publicKeyManager.storeUnlessSpent(key.path, spends) {
                balanceOutdated = true
                recordRead(key.path, curChain, curMempool, prevTip, prevOpen)
            }
        }
        log.d {
            "syncAddress $address: chainChanged=$chainChanged (${prevChain}→${curChain}), " +
                "mempoolChanged=$mempoolChanged (${prevMempool}→${curMempool}), hasStaleUtxos=$hasStaleUtxos"
        }

        val undecided = mutableSetOf<String>()
        val processor = TransactionProcessor(
            walletScripts,
            transactionStorage,
            utxoStorage,
            addressConverter,
            revertUpToHeight = if (check.storedTip == StoredTip.REPLACED) check.tipHeight else check.safeHeight,
            unsettledTxIds = check.suspectTxIds - check.storedInBlock,
            onStatusChanged = ::onStatusChanged,
            onImpactChanged = { old, new ->
                if (new != null && knowsAllKeys) correctTransaction(old, new) else undecided += old.txId
            }
        )

        // A cursor that can have moved marks no end. But all that is in the blocks up to
        // safeHeight was read before a cursor above them was stored, so end there.
        val cursorMoved = prevTip in check.suspectTxIds
        val endHeight = if (prevTip in check.recentTxIds) check.safeHeight else -1

        val newConfirmed = mutableListOf<ApiTransaction>()
        val listedInBlock = mutableSetOf<String>()
        var newTip = prevTip.takeUnless { cursorMoved }
        if (chainChanged) {
            if (curChain == 0) {
                // No on-chain history. Clear the cursor so a future re-activation
                // doesn't try to paginate against an orphaned txid.
                newTip = null
            } else {
                var cursor: String? = null
                var pages = 0
                pageLoop@ while (true) {
                    val page = currentApi.getAddressChainTxs(address, cursor)
                    if (pages == 0 && page.isNotEmpty()) {
                        newTip = page.first().txid
                    }
                    for (tx in page) {
                        requireSameChain(check, tx.status)
                        if (tx.status.confirmed) listedInBlock += tx.txid
                        if (tx.txid == prevTip && !cursorMoved) break@pageLoop
                        if ((tx.status.blockHeight ?: Int.MAX_VALUE) <= endHeight) break@pageLoop
                        newConfirmed += tx
                    }
                    if (page.size < CHAIN_TXS_PAGE_SIZE) break@pageLoop
                    pages++
                    if (pages >= MAX_CHAIN_PAGES) break@pageLoop
                    cursor = page.last().txid
                }
            }
        }

        // Mempool: always refetch when nonzero. Bounded at 50 in one call and
        // the only reliable way to detect RBF (replacement txid differs but
        // count may be unchanged) and "tx confirmed without net change".
        // The answer can lag behind the one that listed a transaction in a block, which counts.
        val mempoolTxs = if (curMempool > 0) {
            currentApi.getAddressMempoolTxs(address)
                .filter { it.txid !in listedInBlock && it.txid !in check.storedInBlock }
        } else {
            emptyList()
        }

        // UTXOs change whenever any tx involving the address moves, so refetch
        // whenever a count changed. For zero-activity addresses we know /utxo
        // returns []; skip the network call and let processUtxos prune locally.
        val utxos = if (curChain + curMempool > 0) {
            currentApi.getAddressUtxos(address).onEach { requireSameChain(check, it.status) }
        } else {
            emptyList()
        }

        val allNewTxs = newConfirmed + mempoolTxs
        val notListed = prevOpen - allNewTxs.map { it.txid }.toSet()
        val asked = if (knowsAllKeys) getCompleteTransactions(currentApi, notListed) else emptyList()

        return publicKeyManager.storeUnlessSpent(key.path, spends) {
            balanceOutdated = true
            processor.processUtxos(address, utxos, key.path, key.scriptType)

            if (allNewTxs.isNotEmpty()) {
                log.d {
                    "syncAddress $address: processing ${allNewTxs.size} txs " +
                        "(${newConfirmed.size} confirmed + ${mempoolTxs.size} mempool)"
                }
                val processedTxs = processor.processTransactions(address, allNewTxs, check.tipHeight)
                for (tx in processedTxs) {
                    if (tx.type == TransactionType.INCOMING) {
                        log.i { "Incoming tx: txId=${tx.txId} amount=${tx.amount} sat at $address" }
                        _events.emit(WalletEvent.TransactionReceived(tx))
                    }
                }
            }

            processor.checkAmounts(asked)

            // One in the mempool needs no record: it is listed again until it is in a block, and
            // then as a new one. The one that the explorer did not give goes last, so that it
            // does not keep the others waiting.
            val notChecked = (notListed - asked.map { it.txid }.toSet()).toList()
            val open = notChecked.drop(1) + notChecked.take(1) + newConfirmed.map { it.txid }.filter { it in undecided }
            recordRead(key.path, curChain, curMempool, newTip, open.toSet())
            newConfirmed.filter { it.status.confirmed }.mapTo(check.storedInBlock) { it.txid }
        }
    }

    /**
     * Fail the read of an address when a server on another chain than the blocks of this sync
     * answered. Stored, that answer would hide what a reorg changed.
     */
    private fun requireSameChain(check: ChainCheck, status: ApiTxStatus) {
        if (check.isOtherChain(status)) {
            throw IllegalStateException(
                "The explorer answered with block ${status.blockHash}, which is not in its chain"
            )
        }
    }

    /** Run one poll. The caller holds [syncMutex]. */
    private suspend fun performIncrementalSync() {
        val currentApi = api ?: return
        val stateBeforePoll = _syncState.value

        try {
            // Check for a new tip. The hash also changes when a reorg replaces the tip with a
            // block at the same height. A lower height is no reason to sync: one server of
            // the explorer can lag behind another. The full sync gets the blocks that were
            // checked here, because another request can reach another server.
            val lastBlock = blockInfoStorage.getLastBlockInfo()
            val blocks = if (lastBlock == null || currentApi.getTipHash() != lastBlock.hash) {
                currentApi.getBlocks()
            } else {
                null
            }
            explorerTip = if (blocks == null) lastBlock else blocks.firstOrNull()?.toBlockInfo()
            // An empty list goes to the full sync too, which reports it.
            val tipChanged = blocks != null && blocks.firstOrNull().let { tip ->
                tip == null || lastBlock == null || (tip.id != lastBlock.hash && tip.height >= lastBlock.height)
            }

            if (tipChanged) {
                log.i { "Incremental sync: new chain tip (stored height=${lastBlock?.height}), running full sync" }
                performFullSync(blocks)
            } else {
                log.d { "Incremental sync: no new blocks (height=${lastBlock?.height}), checking unconfirmed txs" }
                checkUnconfirmedTransactions()
                if (lastBlock != null) retryUnreadAddresses(currentApi, lastBlock, blocks)
                // Left over when storage failed in an earlier correctCoins().
                if (changedTxIds.isNotEmpty()) correctCoins()

                // Restore synced state if we recovered from a transient error
                val state = _syncState.value
                if (state is SyncState.Error) {
                    log.i { "Incremental sync: recovered from prior error, state → Synced" }
                    setSynced()
                } else if (warningsOutdated && state is SyncState.Synced) {
                    val updated = state.copy(warnings = currentWarnings())
                    warningsOutdated = false
                    _syncState.value = updated
                    _events.emit(WalletEvent.SyncStateChanged(updated))
                }
                if (balanceOutdated) emitBalance()
            }
            // Clean poll — clear any transient-failure streak so the next blip
            // starts counting from zero.
            consecutiveIncrementalFailures = 0
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            consecutiveIncrementalFailures++
            if (consecutiveIncrementalFailures >= INCREMENTAL_FAILURE_TOLERANCE) {
                log.w(e) {
                    "Incremental sync failed $consecutiveIncrementalFailures times " +
                        "(tolerance $INCREMENTAL_FAILURE_TOLERANCE); surfacing error"
                }
                _syncState.value = SyncState.Error(e.message ?: "Sync failed", e)
                _events.emit(WalletEvent.SyncStateChanged(_syncState.value))
                _events.emit(WalletEvent.WalletError(e.message ?: "Sync failed", e))
            } else {
                // Tolerate isolated poll failures so a healthy wallet doesn't
                // flicker to an error state between successful polls. A new-block
                // full sync that failed has left the state at Syncing, so go back
                // to the last good state. The next poll either recovers (resetting
                // the streak) or pushes us past the tolerance threshold.
                restoreState(stateBeforePoll)
                log.w(e) {
                    "Incremental sync failed $consecutiveIncrementalFailures time(s) " +
                        "(tolerance $INCREMENTAL_FAILURE_TOLERANCE); tolerating, keeping last state"
                }
            }
        }
    }

    private suspend fun checkUnconfirmedTransactions() {
        val unconfirmed = transactionStorage.getUnconfirmedTransactions()
        if (unconfirmed.isEmpty()) return
        log.d { "Checking ${unconfirmed.size} unconfirmed tx(s) for confirmation" }

        val currentApi = api ?: return
        val invalidated = mutableSetOf<String>()
        for (tx in unconfirmed) {
            if (tx.txId in invalidated) continue
            try {
                val apiTx = currentApi.getTransaction(tx.txId)
                if (tx.lostBlock && isInLostBlock(currentApi, apiTx.status)) continue

                if (apiTx.status.confirmed && apiTx.status.blockHeight != null) {
                    log.i { "Tx confirmed: txId=${tx.txId} at height=${apiTx.status.blockHeight}" }
                    storeSeen(tx) {
                        transactionStorage.updateConfirmation(
                            tx.txId,
                            apiTx.status.blockHeight,
                            apiTx.status.blockTime ?: 0
                        )
                    }
                    changedTxIds += tx.txId

                    _events.emit(
                        WalletEvent.TransactionStatusChanged(
                            tx.txId,
                            tx.status,
                            TransactionStatus.CONFIRMED
                        )
                    )
                } else if (tx.status == TransactionStatus.PENDING) {
                    // The explorer knows it, so from now on its list of coins counts.
                    storeSeen(tx) { transactionStorage.updateStatus(tx.txId, TransactionStatus.RELAYED) }
                    _events.emit(
                        WalletEvent.TransactionStatusChanged(tx.txId, tx.status, TransactionStatus.RELAYED)
                    )
                }

                invalidateConflicts(tx, apiTx.status.confirmed).mapTo(invalidated) { it.txId }
            } catch (e: Exception) {
                // For one that never had a block, a 404 can also mean that it is still new to
                // the server that answers.
                if (e.isNotFound() && tx.status == TransactionStatus.RELAYED && tx.lostBlock) {
                    val marked = transactionStorage.invalidate(listOf(tx))
                    onInvalidated(marked)
                    marked.mapTo(invalidated) { it.txId }
                    continue
                }
                log.w(e) { "Failed to check status for txId=${tx.txId}; continuing" }
            }
        }
        correctCoins()
    }

    /**
     * [update] the stored [tx], which the explorer knows, under the lock of
     * [removePendingTransaction]. If that removed it while the explorer answered, it comes back:
     * the network has it after all. Its change address is then used again.
     */
    private suspend fun storeSeen(tx: WalletTransaction, update: suspend () -> Unit) =
        publicKeyManager.withCoinsLock {
            if (transactionStorage.getTransaction(tx.txId) == null) {
                val keyByScript = walletScripts.load()
                // First, so that a failure in between never leaves the entry with a free address.
                tx.transaction.txOut.mapNotNull { keyByScript[it.publicKeyScript] }
                    .forEach { publicKeyManager.recordHistory(it.path) }
                transactionStorage.saveTransaction(tx)
            }
            update()
        }

    /**
     * Whether [status], of a transaction that lost its block, can still name that block: a
     * server that lags behind can answer so. Also true when the explorer can't tell. The next
     * full sync confirms the transaction then.
     */
    private suspend fun isInLostBlock(currentApi: BlockchainExplorerApi, status: ApiTxStatus): Boolean {
        val height = status.blockHeight ?: return false
        val hash = status.blockHash ?: return false
        return try {
            currentApi.getBlockHash(height) != hash
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(e) { "No block hash for height $height" }
            true
        }
    }

    /** Emit [WalletEvent.BalanceUpdated] with the stored balance, and return it. */
    private suspend fun emitBalance(): BalanceInfo {
        val balance = calculateBalance()
        balanceOutdated = false
        _events.emit(WalletEvent.BalanceUpdated(balance))
        return balance
    }

    private suspend fun calculateBalance(): BalanceInfo {
        val utxos = utxoStorage.getAllUtxos()
        val tip = blockInfoStorage.getLastBlockInfo()?.height

        var spendable = 0L
        var unconfirmed = 0L
        var locked = 0L

        for (utxo in utxos) {
            when {
                !utxo.isSpendable -> locked += utxo.value
                utxo.confirmations(tip) < 1 -> unconfirmed += utxo.value
                else -> spendable += utxo.value
            }
        }

        return BalanceInfo(spendable, unconfirmed, locked)
    }
}
