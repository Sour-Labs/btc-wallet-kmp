package io.sourlabs.btc.wallet.api

import co.touchlab.kermit.Logger
import io.sourlabs.btc.wallet.core.SyncConfig
import io.sourlabs.btc.wallet.core.WalletConfig
import io.sourlabs.btc.wallet.descriptors.OutputDescriptor
import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.keys.HDWalletManager
import io.sourlabs.btc.wallet.keys.HdWalletKeySource
import io.sourlabs.btc.wallet.keys.MultisigKeySource
import io.sourlabs.btc.wallet.keys.PublicKeyManager
import io.sourlabs.btc.wallet.keys.SeedManager.toSeed
import io.sourlabs.btc.wallet.keys.WalletKeySource
import io.sourlabs.btc.wallet.models.*
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import io.sourlabs.btc.wallet.storage.WalletStorage
import io.sourlabs.btc.wallet.sync.FeeEstimates
import io.sourlabs.btc.wallet.sync.BlockchainExplorerApi
import io.sourlabs.btc.wallet.sync.MultiPurposeScanner
import io.sourlabs.btc.wallet.sync.SyncManager
import io.sourlabs.btc.wallet.sync.WalletScanResult
import io.sourlabs.btc.wallet.transactions.CreatedTransaction
import io.sourlabs.btc.wallet.transactions.PsbtCreator
import io.sourlabs.btc.wallet.transactions.PsbtDraft
import io.sourlabs.btc.wallet.transactions.PsbtFinalizer
import io.sourlabs.btc.wallet.transactions.SendInfo
import io.sourlabs.btc.wallet.transactions.SignedTransaction
import io.sourlabs.btc.wallet.transactions.TransactionCreator
import io.sourlabs.btc.wallet.utxo.SelectionStrategy
import io.sourlabs.btc.wallet.utxo.UnspentOutputProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val log = Logger.withTag("BitcoinKit")

/**
 * Main facade for the Bitcoin wallet library.
 * Provides a high-level API for wallet management.
 */
class BitcoinKit private constructor(
    private val hdWalletManager: HDWalletManager,
    private val publicKeyManager: PublicKeyManager,
    private val addressConverter: AddressConverter,
    private val utxoProvider: UnspentOutputProvider,
    private val transactionCreator: TransactionCreator,
    private val psbtCreator: PsbtCreator,
    private val psbtFinalizer: PsbtFinalizer,
    private val syncManager: SyncManager,
    private val storage: WalletStorage,
    private val scope: CoroutineScope
) {
    /**
     * The network this wallet is configured for.
     */
    val network: Network = hdWalletManager.network

    /**
     * The BIP purpose (address type) this wallet uses.
     */
    val purpose: Purpose = hdWalletManager.purpose

    /**
     * Whether this is a watch-only wallet (no signing capability).
     */
    val isWatchOnly: Boolean = hdWalletManager.isWatchOnly

    /**
     * Current synchronization state.
     */
    val syncState: StateFlow<SyncState> = syncManager.syncState

    /**
     * Wallet events stream.
     */
    val events: SharedFlow<WalletEvent> = syncManager.events

    // Held from the selection of coins until the spend is recorded. In send() and
    // broadcastSigned() that spans the broadcast, so a call in parallel can't take the same
    // coins or change address. Also held by broadcastTransaction() and by a removal, so that a
    // transaction is not removed while it is on its way to the explorer.
    private val spendMutex = Mutex()

    // Lifecycle

    /**
     * Start the wallet (initialize keys and begin syncing).
     *
     * Suspends until the first sync attempt has finished — `syncState` is
     * either [SyncState.Synced] or [SyncState.Error] by the time `start()`
     * returns. This lets callers immediately use [getBalance], [transactions],
     * or [receiveAddress] without manually observing the sync state flow.
     *
     * For [SyncMode.OneShot] / [SyncMode.Continuous] the await covers the
     * full initial scan (and any fallback attempts) before yielding. For
     * [SyncMode.IncrementalOnly] the kit flips to Synced immediately, so
     * `start()` returns almost instantly.
     *
     * See [SyncMode] for per-mode behavior and preconditions. Defaults to
     * [SyncMode.Continuous] (full sync then polling) for source compatibility
     * with earlier versions.
     */
    suspend fun start(mode: SyncMode = SyncMode.Continuous) {
        log.i { "start(mode=$mode, network=$network, purpose=$purpose, watchOnly=$isWatchOnly)" }
        publicKeyManager.initialize()
        syncManager.start(scope, mode)
        // Wait for the launched sync coroutine to reach a terminal state.
        // syncState starts at NotSynced and transitions through Syncing to
        // Synced or Error; we wait for the first terminal emission.
        syncState.first { it is SyncState.Synced || it is SyncState.Error }
    }

    /**
     * Stop the wallet (stop syncing), and end each [refresh] that runs or waits.
     * Suspends until they have actually exited.
     */
    suspend fun stop() {
        log.i { "stop()" }
        syncManager.stop()
    }

    /**
     * Trigger a manual refresh/sync, after any sync that is running. It needs a
     * running [SyncMode.Continuous] or [SyncMode.IncrementalOnly] sync: without one it
     * ends in [SyncState.Error]. To sync again after [SyncMode.OneShot], call [stop]
     * and then [start].
     */
    suspend fun refresh() {
        log.i { "refresh()" }
        syncManager.refresh()
    }

    // Addresses

    /**
     * Get a fresh receive address.
     */
    suspend fun receiveAddress(): String {
        val key = publicKeyManager.getReceivePublicKey()
        return addressConverter.toAddress(key)
    }

    /**
     * Get the wallet's first receive address (external index 0).
     *
     * Unlike [receiveAddress], this is a stable identifier: it always returns
     * the address at receive index 0 and never advances as addresses are used.
     */
    suspend fun firstReceiveAddress(): String {
        val key = publicKeyManager.externalKeyAt(0)
        return addressConverter.toAddress(key)
    }

    /**
     * Get all used receive addresses.
     */
    suspend fun usedAddresses(): List<String> {
        return publicKeyManager.getExternalPublicKeys()
            .filter { it.isUsed }
            .map { addressConverter.toAddress(it) }
    }

    /**
     * Validate if an address is valid for this network.
     */
    fun validateAddress(address: String): Boolean {
        return addressConverter.isValidAddress(address)
    }

    /**
     * Parse an address and get its information.
     */
    fun parseAddress(address: String): AddressConverter.AddressInfo? {
        return addressConverter.parseAddress(address)
    }

    // Balance

    /**
     * Get the current balance.
     */
    suspend fun getBalance(): BalanceInfo {
        return utxoProvider.getBalance()
    }

    /**
     * Get the maximum spendable amount after fees.
     */
    suspend fun maximumSpendableValue(feeRate: Long): Long {
        return utxoProvider.getMaximumSpendable(feeRate)
    }

    // Transactions

    /**
     * Get wallet transactions.
     * @param type optional filter by transaction type
     * @param limit maximum number of transactions to return
     */
    suspend fun transactions(
        type: TransactionType? = null,
        limit: Int? = null
    ): List<WalletTransaction> {
        return storage.transactionStorage.getTransactions(type, limit)
    }

    /**
     * Get a specific transaction by ID.
     */
    suspend fun getTransaction(txId: String): WalletTransaction? {
        return storage.transactionStorage.getTransaction(txId)
    }

    /**
     * Remove the pending transaction [txId] from [transactions], after a [send] or
     * [broadcastSigned] that never arrived, or a [createTransaction] that was never broadcast.
     * The next full sync, such as a [refresh], brings its coins back if the explorer still
     * lists them. The call itself does not change the balance. A change address that only this
     * transaction used can be used again.
     *
     * A coin that another pending transaction spends too stays reserved until that one is also
     * removed. Two can share a coin when the first is a [send] that never arrived: a full sync
     * freed its coin, and the second one took it.
     *
     * **Warn the user before you offer this.** It does not cancel the payment: anyone who has
     * the signed transaction can still broadcast it, until another transaction spends one of
     * its inputs. That the explorer does not know it is no proof that it never arrives, least of
     * all shortly after a broadcast. If it does arrive, a later sync adds it again, and a new
     * payment from other coins has then paid twice.
     *
     * Asks the explorer first, for at most 15 seconds, so it needs a running sync, as
     * [broadcastTransaction] does. Waits for a [send], [broadcastSigned] or
     * [broadcastTransaction] that is running, and they wait for this call. When the storage
     * fails to mark the coins for the next full sync, its exception is thrown and the
     * transaction stays.
     *
     * @throws TransactionRemovalException.NotPending if the wallet does not have the
     *   transaction, or has it with a status other than [TransactionStatus.PENDING]. So one that
     *   became [TransactionStatus.INVALID], which reserves no coins, stays until [clearData].
     * @throws TransactionRemovalException.KnownToExplorer if the explorer knows the transaction
     * @throws TransactionRemovalException.ExplorerUnavailable if the explorer could not be asked,
     *   or if its chain does not have the last synced block, so that its answer proves nothing
     */
    suspend fun removePendingTransaction(txId: String) {
        log.i { "removePendingTransaction($txId)" }
        spendMutex.withLock { syncManager.removePendingTransaction(txId) }
    }

    // Sending

    /**
     * Get information about a potential send without creating the transaction.
     * Pass the same [subtractFeeFromAmount] you'd pass to [createTransaction] /
     * [send] so the reported amounts match what would actually be built.
     */
    suspend fun sendInfo(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        strategy: SelectionStrategy = SelectionStrategy.AUTOMATIC,
        subtractFeeFromAmount: Boolean = false
    ): SendInfo? {
        return transactionCreator.getSendInfo(toAddress, amount, feeRate, strategy, subtractFeeFromAmount)
    }

    /**
     * Create and sign a transaction, to broadcast with [broadcastTransaction].
     *
     * Unlike [send], this records the spend at once, before any broadcast: the coins
     * it spends leave the balance, its keys are marked used, and it shows as pending in
     * [transactions]. [broadcastTransaction] does not change that record, even when
     * the explorer rejects the transaction. The coins stay reserved for it, also
     * across full syncs. If it never reaches the network, the pending entry stays until
     * [removePendingTransaction] removes it, and the next full sync then brings them back.
     *
     * Waits for a [send], [broadcastSigned], [broadcastTransaction] or
     * [removePendingTransaction] that is running.
     * @return the created transaction (not yet broadcast)
     */
    suspend fun createTransaction(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        strategy: SelectionStrategy = SelectionStrategy.AUTOMATIC,
        rbfEnabled: Boolean = true,
        subtractFeeFromAmount: Boolean = false
    ): CreatedTransaction = spendMutex.withLock {
        transactionCreator.create(
            toAddress = toAddress,
            amount = amount,
            feeRate = feeRate,
            strategy = strategy,
            rbfEnabled = rbfEnabled,
            subtractFeeFromAmount = subtractFeeFromAmount
        )
    }

    /**
     * Build an unsigned PSBT (BIP-174, version 0) for the hardware wallet that
     * holds this watch-only wallet's keys. Coins are selected as in
     * [createTransaction], with RBF enabled.
     *
     * Changes no wallet state: no UTXO is reserved and no key is marked used,
     * because the PSBT may never come back signed.
     *
     * Segwit v0 and legacy inputs carry their parent transactions, read from
     * local storage when a sync saved them. A missing one is fetched through
     * the running sync's explorer, as [broadcastTransaction] is sent, so that
     * fetch fails on a kit that is not running.
     *
     * @throws PsbtException.MissingKeyOrigin if the wallet wasn't built from a
     *   descriptor with a `[fingerprint/path]` key origin
     * @throws PsbtException.KeyOriginMismatch if that origin doesn't describe
     *   the descriptor's account key
     * @throws PsbtException.MultisigNotSupported for a multisig wallet
     * @throws PsbtException.ParentTransactionUnavailable if a parent transaction
     *   could not be fetched
     * @throws PsbtException.ParentTransactionMismatch if a parent transaction
     *   contradicts the wallet's records; a [refresh] can repair a stale UTXO
     * @throws io.sourlabs.btc.wallet.transactions.InsufficientFundsException if
     *   the spendable balance can't cover the amount and fee
     */
    suspend fun buildPsbt(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        subtractFeeFromAmount: Boolean = false
    ): PsbtDraft {
        return psbtCreator.build(
            toAddress = toAddress,
            amount = amount,
            feeRate = feeRate,
            subtractFeeFromAmount = subtractFeeFromAmount
        )
    }

    /**
     * Check what the hardware wallet returned against the [draft] from
     * [buildPsbt], and turn it into the final transaction. [signed] is a PSBT
     * (finalized or not) or a raw signed transaction.
     *
     * Refuses anything that isn't exactly the transaction in [draft]: other
     * inputs, outputs, version or lock time, a missing or invalid signature,
     * or a signature over less than the whole transaction. Amounts, scripts
     * and keys come from [draft], never from [signed].
     *
     * @param signed the signer's result as bytes, binary or text (a BBQr payload or a file)
     * @throws PsbtException.OtherWallet if [draft] was built by a kit for another wallet
     * @throws PsbtException.UnrecognizedSignedData if [signed] is neither a PSBT nor a transaction
     * @throws PsbtException.SignedTransactionMismatch if it isn't the transaction that was built
     * @throws PsbtException.SignatureInvalid if a signature is missing, invalid or not SIGHASH_ALL
     */
    fun finalizeSigned(draft: PsbtDraft, signed: ByteArray): SignedTransaction {
        return psbtFinalizer.finalize(draft, signed)
    }

    /**
     * [finalizeSigned] for text: a PSBT in base64 or hex, or a raw transaction in hex.
     */
    fun finalizeSigned(draft: PsbtDraft, signed: String): SignedTransaction {
        return psbtFinalizer.finalize(draft, signed)
    }

    /**
     * Broadcast a transaction from [finalizeSigned], and record the spend as [send]
     * does, with the same outcomes after a failure. Like [broadcastTransaction], it
     * needs a running sync. Waits for the same calls as [createTransaction].
     *
     * @return the transaction ID if successful
     * @throws PsbtException.OtherWallet if [signed] was finalized by a kit for another wallet
     */
    suspend fun broadcastSigned(signed: SignedTransaction): Result<String> = spendMutex.withLock {
        psbtFinalizer.broadcast(signed)
    }

    /**
     * Create, sign, and broadcast a transaction. Like [broadcastTransaction], it needs
     * a running sync. Waits for the same calls as [createTransaction].
     *
     * The spend is recorded: spent UTXOs removed, a pending entry in [transactions] and,
     * after the broadcast, keys marked used. What a failure leaves depends on its cause:
     * - The network did not take the transaction: the explorer's node rejected it, the
     *   explorer did not handle the request (a 307, 308, 401, 403, 404, 405 or 429, or no
     *   access token), the device could not connect, or no sync is running. The wallet's
     *   state is as it was, and a retry can use the same coins. If the rejection says
     *   `missingorspent`, the stored coins are out of date: call [refresh] before the retry.
     * - The outcome is not clear: a timeout, a dropped connection, a 5xx, another 3xx or 4xx,
     *   or a cancellation during the broadcast. The payment may go through, so the pending
     *   entry stays and the coins are [BalanceInfo.locked]. Check [transactions] before a
     *   retry, which would pay again from other coins. If the transaction never arrived, the
     *   next full sync frees its coins. The pending entry stays until
     *   [removePendingTransaction], or becomes [TransactionStatus.INVALID] once the network has
     *   a later transaction with those coins.
     *
     * @return the transaction ID if successful, also when the explorer answers that the
     *   network has this transaction already
     */
    suspend fun send(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        strategy: SelectionStrategy = SelectionStrategy.AUTOMATIC,
        rbfEnabled: Boolean = true,
        subtractFeeFromAmount: Boolean = false
    ): Result<String> {
        log.i {
            "send(amount=$amount sat, feeRate=$feeRate sat/vB, strategy=$strategy, " +
                "rbf=$rbfEnabled, subtractFee=$subtractFeeFromAmount)"
        }
        return spendMutex.withLock {
            transactionCreator.send(
                toAddress = toAddress,
                amount = amount,
                feeRate = feeRate,
                strategy = strategy,
                rbfEnabled = rbfEnabled,
                subtractFeeFromAmount = subtractFeeFromAmount,
                submit = syncManager::broadcastTransaction
            )
        }
    }

    /**
     * Broadcast a raw transaction. Changes no wallet state, whatever the outcome.
     * Waits for the same calls as [createTransaction].
     */
    suspend fun broadcastTransaction(rawTxHex: String): Result<String> = spendMutex.withLock {
        syncManager.broadcastTransaction(rawTxHex)
    }

    /**
     * Create a sweep transaction (send all funds). Records the spend at once, as
     * [createTransaction] does.
     */
    suspend fun createSweepTransaction(
        toAddress: String,
        feeRate: Long,
        rbfEnabled: Boolean = true
    ): CreatedTransaction = spendMutex.withLock {
        transactionCreator.createSweep(toAddress, feeRate, rbfEnabled)
    }

    // UTXOs

    /**
     * Get all unspent outputs.
     */
    suspend fun getUnspentOutputs(): List<UnspentOutput> {
        return utxoProvider.getAllUtxos()
    }

    /**
     * Get spendable unspent outputs.
     */
    suspend fun getSpendableOutputs(): List<UnspentOutput> {
        return utxoProvider.getSpendableUtxos()
    }

    // Fee Estimation

    /**
     * Get recommended fee rates.
     */
    suspend fun getRecommendedFees(): FeeEstimates? {
        return syncManager.getRecommendedFees()
    }

    // Block Info

    /**
     * Get current block height.
     */
    suspend fun getCurrentBlockHeight(): Int? {
        return syncManager.getCurrentBlockHeight()
    }

    /**
     * Get last synced block info.
     */
    suspend fun getLastBlockInfo(): BlockInfo? {
        return storage.blockInfoStorage.getLastBlockInfo()
    }

    // Cleanup

    /**
     * Clear all wallet data.
     */
    suspend fun clearData() {
        log.i { "clearData()" }
        stop()
        // A send that is still running records its spend: wait, so that is cleared too.
        spendMutex.withLock { storage.clearAll() }
    }

    /**
     * Builder for creating BitcoinKit instances.
     */
    class Builder(private val walletConfig: WalletConfig) {
        // Null until either the caller sets one via syncConfig(...) or build()
        // falls back to the default. Deferred so that REGTEST callers — for
        // whom there is no public default endpoint — can supply their own
        // SyncConfig.CustomApi(...) before build() is invoked, instead of the
        // Builder constructor throwing eagerly.
        private var syncConfig: SyncConfig? = null
        private var fallbackSyncConfigs: MutableList<SyncConfig> = mutableListOf()
        private var storage: WalletStorage = InMemoryWalletStorage()
        private var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /**
         * Set the primary sync configuration.
         */
        fun syncConfig(config: SyncConfig): Builder {
            this.syncConfig = config
            return this
        }

        /**
         * Add a fallback sync configuration. If the primary (or earlier fallbacks)
         * fail, these will be tried in the order they were added.
         */
        fun addFallbackSyncConfig(config: SyncConfig): Builder {
            this.fallbackSyncConfigs.add(config)
            return this
        }

        /**
         * Set custom storage implementation.
         */
        fun storage(storage: WalletStorage): Builder {
            this.storage = storage
            return this
        }

        /**
         * Set custom coroutine scope.
         */
        fun scope(scope: CoroutineScope): Builder {
            this.scope = scope
            return this
        }

        private fun buildKeySource(
            config: WalletConfig,
            hdWalletManager: HDWalletManager,
        ): WalletKeySource = when (config) {
            is WalletConfig.WatchOnlyDescriptor -> when (val parsed = config.parsedOutputDescriptor) {
                is OutputDescriptor.SingleKey -> HdWalletKeySource(hdWalletManager)
                is OutputDescriptor.Multisig -> MultisigKeySource(parsed.descriptor)
            }
            // Single-key non-descriptor configs (mnemonic / seed / xprv / xpub)
            // all use the standard HD derivation strategy.
            is WalletConfig.FromMnemonic,
            is WalletConfig.FromSeed,
            is WalletConfig.FromExtendedPrivateKey,
            is WalletConfig.WatchOnly -> HdWalletKeySource(hdWalletManager)
        }

        /**
         * Build the BitcoinKit instance.
         */
        fun build(): BitcoinKit {
            val hdWalletManager = HDWalletManager.fromConfig(walletConfig)
            val keySource: WalletKeySource = buildKeySource(walletConfig, hdWalletManager)
            val addressConverter = AddressConverter(walletConfig.network)
            val publicKeyManager = PublicKeyManager(
                keySource = keySource,
                storage = storage.publicKeyStorage,
                gapLimit = walletConfig.gapLimit
            )
            val utxoProvider = UnspentOutputProvider(
                storage = storage.unspentOutputStorage,
                blockInfoStorage = storage.blockInfoStorage,
                confirmationsThreshold = walletConfig.confirmationsThreshold
            )
            val primarySyncConfig = syncConfig ?: SyncConfig.defaultForNetwork(walletConfig.network)
            val allSyncConfigs = listOf(primarySyncConfig) + fallbackSyncConfigs
            val syncManager = SyncManager(
                publicKeyManager = publicKeyManager,
                addressConverter = addressConverter,
                transactionStorage = storage.transactionStorage,
                utxoStorage = storage.unspentOutputStorage,
                blockInfoStorage = storage.blockInfoStorage,
                syncConfigs = allSyncConfigs
            )
            val transactionCreator = TransactionCreator(
                hdWalletManager = hdWalletManager,
                publicKeyManager = publicKeyManager,
                utxoProvider = utxoProvider,
                addressConverter = addressConverter,
                transactionStorage = storage.transactionStorage,
                unspentOutputStorage = storage.unspentOutputStorage,
                explorerTip = { syncManager.explorerTip },
            )
            val psbtCreator = PsbtCreator(
                walletConfig = walletConfig,
                transactionCreator = transactionCreator,
                transactionStorage = storage.transactionStorage,
                fetchRawTransaction = syncManager::getRawTransaction
            )
            val psbtFinalizer = PsbtFinalizer(
                walletConfig = walletConfig,
                transactionCreator = transactionCreator,
                broadcastRawTransaction = syncManager::broadcastTransaction
            )

            return BitcoinKit(
                hdWalletManager = hdWalletManager,
                publicKeyManager = publicKeyManager,
                addressConverter = addressConverter,
                utxoProvider = utxoProvider,
                transactionCreator = transactionCreator,
                psbtCreator = psbtCreator,
                psbtFinalizer = psbtFinalizer,
                syncManager = syncManager,
                storage = storage,
                scope = scope
            )
        }
    }

    companion object {
        /**
         * Create a builder for BitcoinKit.
         */
        fun builder(config: WalletConfig): Builder = Builder(config)

        /**
         * Scan for existing wallet activity across all address types. Useful
         * during wallet restoration to discover funds.
         *
         * Accepts any [SyncConfig] — defaults to the public Blockstream endpoint
         * for the given network when [syncConfig] is null. Pass a
         * [SyncConfig.MempoolSpace], [SyncConfig.CustomApi], or an authenticated
         * Blockstream Enterprise config when those suit better.
         *
         * @throws IllegalArgumentException if [mnemonic] is not a valid English BIP-39
         * mnemonic (unknown word, wrong word count or bad checksum). Nothing is scanned.
         * @throws ScanException if an address still can't be read after several attempts.
         */
        suspend fun scanWallet(
            mnemonic: List<String>,
            passphrase: String = "",
            network: Network = Network.MAINNET,
            syncConfig: SyncConfig? = null,
        ): WalletScanResult {
            log.i { "scanWallet(network=$network) started" }
            val seed = mnemonic.toSeed(passphrase)
            val effectiveSyncConfig = syncConfig ?: SyncConfig.defaultForNetwork(network)
            val api = when (effectiveSyncConfig) {
                is SyncConfig.BlockStream -> BlockchainExplorerApi(effectiveSyncConfig)
                is SyncConfig.MempoolSpace -> BlockchainExplorerApi(effectiveSyncConfig.baseUrl)
                is SyncConfig.CustomApi -> BlockchainExplorerApi(effectiveSyncConfig.baseUrl)
            }

            return try {
                val scanner = MultiPurposeScanner(seed, network, api)
                val result = scanner.scanAll()
                log.i {
                    "scanWallet completed: totalBalance=${result.totalBalance} sat, " +
                        "activePurposes=${result.activePurposes}, recommended=${result.recommendedPurpose}"
                }
                result
            } finally {
                api.close()
            }
        }
    }
}
