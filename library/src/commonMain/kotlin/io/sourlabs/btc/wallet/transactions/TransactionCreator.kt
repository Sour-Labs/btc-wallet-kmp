package io.sourlabs.btc.wallet.transactions

import co.touchlab.kermit.Logger
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ScriptFlags
import fr.acinq.bitcoin.Transaction
import io.sourlabs.btc.wallet.api.InvalidAddressException
import io.sourlabs.btc.wallet.api.InvalidAmountException
import io.sourlabs.btc.wallet.api.SigningException
import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.keys.HDWalletManager
import io.sourlabs.btc.wallet.keys.PublicKeyManager
import io.sourlabs.btc.wallet.models.BlockInfo
import io.sourlabs.btc.wallet.models.ScriptType
import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.TransactionType
import io.sourlabs.btc.wallet.models.UnspentOutput
import io.sourlabs.btc.wallet.models.WalletPublicKey
import io.sourlabs.btc.wallet.models.WalletTransaction
import io.sourlabs.btc.wallet.storage.TransactionStorage
import io.sourlabs.btc.wallet.storage.UnspentOutputStorage
import io.sourlabs.btc.wallet.storage.invalidateConflicts
import io.sourlabs.btc.wallet.sync.provesNotBroadcast
import io.sourlabs.btc.wallet.sync.saysAlreadyBroadcast
import io.sourlabs.btc.wallet.utxo.SelectionResult
import io.sourlabs.btc.wallet.utxo.SelectionStrategy
import io.sourlabs.btc.wallet.utxo.UnspentOutputProvider
import io.sourlabs.btc.wallet.utxo.UnspentOutputSelector
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

private val log = Logger.withTag("TransactionCreator")

// A tip older than this gives no lock time, as in Bitcoin Core.
private val MAX_TIP_AGE = 8.hours

/**
 * Information about a transaction to be created.
 */
data class SendInfo(
    /**
     * Amount the destination will receive. For subtract-fee sends this is the
     * post-subtraction amount (requested amount − fee).
     */
    val amount: Long,

    /**
     * Fee amount.
     */
    val fee: Long,

    /**
     * Change amount (if any).
     */
    val change: Long,

    /**
     * Number of inputs.
     */
    val inputCount: Int,

    /**
     * Total input value.
     */
    val totalInput: Long,

    /**
     * Whether there will be a change output.
     */
    val hasChange: Boolean
)

/**
 * Result of creating and signing a transaction.
 */
data class CreatedTransaction(
    /**
     * The signed transaction.
     */
    val transaction: Transaction,

    /**
     * Transaction ID (hash).
     */
    val txId: String,

    /**
     * Raw transaction bytes.
     */
    val rawTx: ByteArray,

    /**
     * Fee paid.
     */
    val fee: Long,

    /**
     * Virtual size in vBytes.
     */
    val vSize: Int
) {
    /**
     * Effective fee rate in sat/vB.
     */
    val feeRate: Double
        get() = fee.toDouble() / vSize

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as CreatedTransaction

        if (transaction != other.transaction) return false
        if (txId != other.txId) return false
        if (!rawTx.contentEquals(other.rawTx)) return false
        if (fee != other.fee) return false
        if (vSize != other.vSize) return false

        return true
    }

    override fun hashCode(): Int {
        var result = transaction.hashCode()
        result = 31 * result + txId.hashCode()
        result = 31 * result + rawTx.contentHashCode()
        result = 31 * result + fee.hashCode()
        result = 31 * result + vSize
        return result
    }
}

/**
 * Orchestrates transaction creation: UTXO selection, building, and signing.
 */
class TransactionCreator internal constructor(
    private val hdWalletManager: HDWalletManager,
    private val publicKeyManager: PublicKeyManager,
    private val utxoProvider: UnspentOutputProvider,
    private val addressConverter: AddressConverter,
    private val transactionStorage: TransactionStorage,
    private val unspentOutputStorage: UnspentOutputStorage,
    // The last tip of the explorer that gets the broadcasts, or null when it is not known.
    private val explorerTip: () -> BlockInfo?,
) {
    constructor(
        hdWalletManager: HDWalletManager,
        publicKeyManager: PublicKeyManager,
        utxoProvider: UnspentOutputProvider,
        addressConverter: AddressConverter,
        transactionStorage: TransactionStorage,
        unspentOutputStorage: UnspentOutputStorage,
    ) : this(
        hdWalletManager, publicKeyManager, utxoProvider, addressConverter, transactionStorage, unspentOutputStorage,
        explorerTip = { null }
    )

    private val selector = UnspentOutputSelector(
        walletScriptType = ScriptType.fromPurpose(hdWalletManager.purpose),
    )
    private val builder = TransactionBuilder(addressConverter)

    /**
     * Parse a destination address and return its script type, throwing
     * [InvalidAddressException] if invalid. Combines the address-validation
     * step and the script-type lookup so the fee estimator can size the
     * destination output against its real type instead of assuming P2WPKH.
     */
    private fun parseDestinationScriptType(toAddress: String): ScriptType =
        addressConverter.parseAddress(toAddress)?.scriptType
            ?: throw InvalidAddressException(toAddress)

    /**
     * The lock time of a new transaction: the height of the last synced chain tip, so that
     * only a later block can include it. Bitcoin Core does this against fee sniping, so a
     * lock time of 0 would also help to identify the wallet.
     *
     * A node rejects a lock time above its own tip. So when the explorer is behind the stored
     * tip, its lower height counts. Without a recent tip it is 0, as in Bitcoin Core: an old
     * height would protect nothing, and would show when the wallet last synced.
     */
    private suspend fun tipLockTime(): Long {
        val storedTip = utxoProvider.currentTip() ?: return 0
        val tip = listOfNotNull(storedTip, explorerTip()).minBy { it.height }
        val age = Clock.System.now() - Instant.fromEpochSeconds(tip.timestamp)
        return if (age > MAX_TIP_AGE) 0 else tip.height.toLong()
    }

    /**
     * Up-front validation shared by [create], [createWithUtxos], and
     * [createSweep]: bail with [InvalidAmountException] before doing any UTXO
     * selection or signing work when the request is structurally impossible.
     *
     * @param destinationScriptType used to look up the per-script-type dust
     *   threshold via [FeeCalculator.dustThreshold]. P2PKH outputs are dust
     *   below ~444 sats; P2WPKH below ~204; etc. Sending a sub-dust amount
     *   without `subtractFeeFromAmount` produces a network-rejected tx.
     */
    private fun validateOutgoing(
        amount: Long,
        feeRate: Long,
        destinationScriptType: ScriptType,
        subtractFeeFromAmount: Boolean,
    ) {
        if (amount <= 0) {
            throw InvalidAmountException("Amount must be positive, got $amount sats")
        }
        if (feeRate < 1) {
            throw InvalidAmountException(
                "Fee rate must be at least 1 sat/vB (the standard minimum relay fee), got $feeRate"
            )
        }
        if (!subtractFeeFromAmount) {
            val dust = FeeCalculator.dustThreshold(destinationScriptType)
            if (amount < dust) {
                throw InvalidAmountException(
                    "Amount $amount sats is below the dust threshold ($dust sats) for a $destinationScriptType " +
                        "output — the network will reject this transaction. Send at least $dust sats, or set " +
                        "subtractFeeFromAmount = true to take the fee out of the destination amount."
                )
            }
        }
    }

    /**
     * With `subtractFeeFromAmount` the destination receives `amount − fee`, and
     * the fee isn't known until UTXO selection has run — so unlike the up-front
     * dust check in [validateOutgoing], this check has to happen *after*
     * selection. Throwing here, before signing and [recordOutgoingTransaction],
     * keeps a doomed transaction (negative or sub-dust destination) from
     * deleting UTXOs and persisting a PENDING entry that would corrupt local
     * state until the next full sync.
     */
    private fun validatePostSubtractionAmount(
        selection: SelectionResult,
        destinationScriptType: ScriptType,
        subtractFeeFromAmount: Boolean,
    ) {
        if (!subtractFeeFromAmount) return
        val dust = FeeCalculator.dustThreshold(destinationScriptType)
        if (selection.sendAmount < dust) {
            throw InvalidAmountException(
                "After subtracting the fee (${selection.fee} sats), the destination would receive " +
                    "${selection.sendAmount} sats, below the dust threshold ($dust sats) for a " +
                    "$destinationScriptType output. Increase the amount or lower the fee rate."
            )
        }
    }

    private fun validateSweep(feeRate: Long) {
        if (feeRate < 1) {
            throw InvalidAmountException(
                "Fee rate must be at least 1 sat/vB (the standard minimum relay fee), got $feeRate"
            )
        }
    }
    private val signer: TransactionSigner? = if (!hdWalletManager.isWatchOnly) {
        TransactionSigner(hdWalletManager)
    } else {
        null
    }

    /**
     * Verify that the signed transaction actually satisfies Bitcoin consensus
     * rules for the outputs it spends, using bitcoin-kmp's script interpreter.
     * Catches what no address- or amount-level check can: an invalid signature,
     * or a key/script mismatch between a UTXO's `scriptPubKey` and the key its
     * `publicKeyPath` points at (crypto review F4).
     *
     * Must run after signing and *before* [recordOutgoingTransaction]: a
     * transaction the network would reject must not delete UTXOs or persist a
     * PENDING entry — that would corrupt local state until the next full sync.
     */
    private fun verifyConsensusValidity(unsignedTx: UnsignedTransaction, signedTx: Transaction) {
        try {
            signedTx.verifySpends(unsignedTx.utxos)
        } catch (e: Exception) {
            throw SigningException("Produced transaction failed consensus validation", e)
        }
    }

    /** A signed transaction, with the UTXOs, keys and change key it was built from. */
    private class Spend(
        val utxos: List<UnspentOutput>,
        val inputKeys: List<WalletPublicKey>,
        val changeKey: WalletPublicKey?,
        val fee: Long,
        val transaction: Transaction,
    ) {
        val txId: String = transaction.txid.toString()
    }

    private fun UnsignedTransaction.spend(signedTx: Transaction) =
        Spend(utxos, publicKeys, changeKey, fee, signedTx)

    /**
     * Record a spend a `create*` path just signed; see [recordSpend]. The caller may
     * broadcast it much later, so a full sync must not bring its coins back before that.
     */
    private suspend fun recordOutgoingTransaction(unsignedTx: UnsignedTransaction, signedTx: Transaction) =
        recordSpend(unsignedTx.spend(signedTx), isUnclear = false)

    /**
     * Mark input/change keys as used and take the coins of the spend, so the wallet immediately
     * reflects the transaction. Called from each `create*` path after a successful sign,
     * and from [broadcast] once the network has the transaction or may have it, so a
     * subsequent `create*` call in the same process doesn't re-select the same UTXOs or
     * reuse the same change address.
     *
     * [Spend.changeKey] must be the exact key the builder allocated for this tx's change
     * output (null for a sweep or a no-change build). Don't re-derive it from the
     * unused-key pool here: marking input keys used between build time and now
     * could shift "lowest unused internal key" away from the one the builder picked,
     * and the cost of getting that wrong is silently marking the wrong key used.
     *
     * If the transaction never reaches the network, the `PENDING` entry stays dangling
     * until explicitly cleared, or turns `INVALID` once the network has a transaction that
     * conflicts with it. That is the documented trade-off for keeping
     * `createTransaction()` side-effecting; see PR-02 of the OSS readiness audit for the
     * rationale.
     *
     * The coins are deleted, or with [isUnclear] only locked. A full sync frees a locked coin
     * that the explorer still lists, but it does not bring back a deleted coin that a `PENDING`
     * entry spends; see [io.sourlabs.btc.wallet.sync.TransactionProcessor.processUtxos].
     */
    private suspend fun recordSpend(spend: Spend, isUnclear: Boolean) {
        for (key in spend.inputKeys.distinctBy { it.path }) {
            publicKeyManager.markAsUsed(key.path)
        }
        spend.changeKey?.let { publicKeyManager.markAsUsed(it.path) }
        if (isUnclear) {
            lockCoins(spend)
        } else {
            savePendingEntry(spend)
            publicKeyManager.changeCoins(spend.inputKeys, reread = false) {
                unspentOutputStorage.deleteUtxos(spend.utxos.map { it.id })
            }
        }
    }

    /** Persist a `PENDING` entry and lock the coins of [spend], until a full sync reads them again. */
    private suspend fun lockCoins(spend: Spend) {
        savePendingEntry(spend)
        publicKeyManager.changeCoins(spend.inputKeys, reread = true) {
            spend.utxos.forEach { unspentOutputStorage.updateSpendability(it.id, isSpendable = false) }
        }
    }

    /**
     * An entry that a poll or an earlier try stored for this transaction stands, but one that
     * a conflicting transaction made invalid is pending again.
     */
    private suspend fun savePendingEntry(spend: Spend) {
        when (transactionStorage.getTransaction(spend.txId)?.status) {
            null -> transactionStorage.saveTransaction(pendingTransaction(spend))
            TransactionStatus.INVALID -> transactionStorage.updateStatus(spend.txId, TransactionStatus.PENDING)
            else -> Unit
        }
    }

    private suspend fun pendingTransaction(spend: Spend): WalletTransaction {
        val inputAmount = spend.utxos.sumOf { it.value }
        // Sum every output paying to one of our scriptPubKeys, not just the change
        // output: covers the self-send / consolidation case where the destination
        // address is also one of ours. Without this, a self-send's persisted
        // `amount` is `-(destination + fee)` instead of the correct `-fee`, and
        // the sync's "skip if txid exists" path in TransactionProcessor never
        // gets a chance to fix it.
        val walletScripts: List<ByteArray> = publicKeyManager.getAllPublicKeys()
            .map { addressConverter.createScriptPubKey(it) }
        val outputAmount = spend.transaction.txOut.sumOf { out ->
            val outScript = out.publicKeyScript.toByteArray()
            if (walletScripts.any { it.contentEquals(outScript) }) out.amount.toLong() else 0L
        }

        return WalletTransaction(
            txId = spend.txId,
            transaction = spend.transaction,
            blockHeight = null,
            timestamp = null,
            status = TransactionStatus.PENDING,
            type = TransactionType.OUTGOING,
            amount = outputAmount - inputAmount,
            fee = spend.fee,
        )
    }

    /**
     * Get information about a potential send without creating the transaction.
     * Reports the same amounts [create] would produce for the same arguments:
     * [SendInfo.amount] is what the destination actually receives (post
     * fee-subtraction when [subtractFeeFromAmount] is set).
     */
    suspend fun getSendInfo(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        strategy: SelectionStrategy = SelectionStrategy.AUTOMATIC,
        subtractFeeFromAmount: Boolean = false
    ): SendInfo? {
        val destinationScriptType = parseDestinationScriptType(toAddress)
        validateOutgoing(amount, feeRate, destinationScriptType, subtractFeeFromAmount)
        val spendableUtxos = utxoProvider.getSpendableUtxos()
        val selection = selector.select(spendableUtxos, amount, feeRate, destinationScriptType, strategy, subtractFeeFromAmount)
            ?: return null
        validatePostSubtractionAmount(selection, destinationScriptType, subtractFeeFromAmount)

        return SendInfo(
            amount = selection.sendAmount,
            fee = selection.fee,
            change = selection.change,
            inputCount = selection.selectedUtxos.size,
            totalInput = selection.totalInput,
            hasChange = selection.hasChange
        )
    }

    /**
     * Create and sign a transaction, and record the spend; see [recordSpend].
     *
     * @param toAddress destination address
     * @param amount amount to send in satoshis
     * @param feeRate fee rate in sat/vB
     * @param strategy UTXO selection strategy
     * @param rbfEnabled whether to enable Replace-By-Fee
     * @param subtractFeeFromAmount whether to subtract fee from the send amount
     */
    suspend fun create(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        strategy: SelectionStrategy = SelectionStrategy.AUTOMATIC,
        rbfEnabled: Boolean = true,
        subtractFeeFromAmount: Boolean = false
    ): CreatedTransaction {
        val (unsignedTx, created) = sign(toAddress, amount, feeRate, strategy, rbfEnabled, subtractFeeFromAmount)

        // Reserve UTXOs, mark keys used, and persist PENDING tx so a subsequent
        // create*() call in the same process doesn't re-select the same UTXOs
        // or hand out the same change address.
        recordOutgoingTransaction(unsignedTx, created.transaction)
        return created
    }

    /** Create and sign a transaction, then [broadcast] it with [submit]. */
    internal suspend fun send(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        strategy: SelectionStrategy,
        rbfEnabled: Boolean,
        subtractFeeFromAmount: Boolean,
        submit: suspend (rawTxHex: String) -> Result<String>
    ): Result<String> {
        val (unsignedTx, created) = sign(toAddress, amount, feeRate, strategy, rbfEnabled, subtractFeeFromAmount)
        return broadcast(unsignedTx.spend(created.transaction), submit)
    }

    /** [broadcast] a transaction that was signed outside the wallet, with [submit]. */
    internal suspend fun broadcastSigned(
        signed: SignedTransaction,
        submit: suspend (rawTxHex: String) -> Result<String>
    ): Result<String> {
        val draft = signed.draft
        return broadcast(Spend(draft.spentUtxos, draft.inputKeys, draft.changeKey, signed.fee, signed.transaction), submit)
    }

    /**
     * Give the transaction of [spend] to the explorer with [submit], and record the spend
     * unless the failure proves that the network did not take it. When that is not clear, its
     * coins stay locked, so that they are not spent again.
     *
     * The coins are locked before, so that a process that dies during the broadcast leaves
     * them locked, with a pending entry. That is undone after a failure that proves it. The
     * keys are marked used only after the broadcast, because the storage has no way to undo it.
     */
    private suspend fun broadcast(spend: Spend, submit: suspend (rawTxHex: String) -> Result<String>): Result<String> {
        // Signing does not check for cancellation, and a cancelled HTTP call looks like a
        // broadcast whose outcome is not clear.
        currentCoroutineContext().ensureActive()
        // Undo only what this call changes: an earlier try can have left an entry.
        var undoEntry: suspend () -> Unit = {}
        var free = emptyList<String>()
        try {
            when (transactionStorage.getTransaction(spend.txId)?.status) {
                null -> undoEntry = { transactionStorage.deleteTransaction(spend.txId) }
                TransactionStatus.INVALID ->
                    undoEntry = { transactionStorage.updateStatus(spend.txId, TransactionStatus.INVALID) }
                else -> Unit
            }
            free = spend.utxos.map { it.id }.filter { unspentOutputStorage.getUtxo(it)?.isSpendable == true }
            withContext(NonCancellable) { lockCoins(spend) }
            currentCoroutineContext().ensureActive()
        } catch (e: Exception) {
            undoLock(spend, free, undoEntry)
            currentCoroutineContext().ensureActive()
            // Not sent: a payment that can't be recorded could be paid twice.
            return Result.failure(e)
        }

        val result = submit(ByteVector(Transaction.write(spend.transaction)).toHex())
        val failure = result.exceptionOrNull()
        if (failure?.provesNotBroadcast() == true) {
            undoLock(spend, free, undoEntry)
            return result
        }

        val isBroadcast = failure == null || failure.saysAlreadyBroadcast()
        // The network may have it now: a failed or cancelled record must not hide the
        // outcome of the broadcast from the caller.
        withContext(NonCancellable) {
            try {
                // If unclear, locks again: a sync can have freed the coins during the broadcast.
                recordSpend(spend, isUnclear = !isBroadcast)
                if (isBroadcast) {
                    val coins = spend.utxos.map { it.id }.toSet()
                    transactionStorage.invalidateConflicts(setOf(spend.txId), coins, inBlock = false)
                }
            } catch (e: Exception) {
                log.e(e) { "Could not record ${spend.txId} after its broadcast" }
            }
        }
        return if (failure != null && isBroadcast) Result.success(spend.txId) else result
    }

    /**
     * Undo [lockCoins] for the coins that were [free] before it, and its change to the
     * transaction's entry with [undoEntry]. The addresses stay marked for the next full sync:
     * it frees the coins if this fails, and removes those that the explorer no longer lists.
     */
    private suspend fun undoLock(spend: Spend, free: List<String>, undoEntry: suspend () -> Unit) =
        withContext(NonCancellable) {
            try {
                publicKeyManager.changeCoins(spend.inputKeys, reread = true) {
                    free.forEach { unspentOutputStorage.updateSpendability(it, isSpendable = true) }
                }
            } catch (e: Exception) {
                log.e(e) { "Could not unlock the coins of ${spend.txId}, which was not broadcast" }
            }
            try {
                undoEntry()
            } catch (e: Exception) {
                log.e(e) { "Could not undo the entry of ${spend.txId}, which was not broadcast" }
            }
        }

    /** Select coins, build and sign, without a change to the wallet's state. */
    private suspend fun sign(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        strategy: SelectionStrategy,
        rbfEnabled: Boolean,
        subtractFeeFromAmount: Boolean
    ): Pair<UnsignedTransaction, CreatedTransaction> {
        val destinationScriptType = parseDestinationScriptType(toAddress)
        validateOutgoing(amount, feeRate, destinationScriptType, subtractFeeFromAmount)

        require(signer != null) { "Cannot create signed transactions with a watch-only wallet" }

        // Get spendable UTXOs
        val spendableUtxos = utxoProvider.getSpendableUtxos()

        // Select UTXOs
        val selection = selector.select(spendableUtxos, amount, feeRate, destinationScriptType, strategy, subtractFeeFromAmount)
            ?: throw InsufficientFundsException("Insufficient funds to send $amount satoshis with fee rate $feeRate sat/vB")
        validatePostSubtractionAmount(selection, destinationScriptType, subtractFeeFromAmount)

        // Get public keys for inputs
        val inputKeys = publicKeyManager.keysFor(selection.selectedUtxos)

        // Get change key if needed
        val changeKey = if (selection.hasChange) {
            publicKeyManager.getChangePublicKey()
        } else {
            null
        }

        // Build transaction params
        val params = TransactionParams(
            toAddress = toAddress,
            amount = amount,
            feeRate = feeRate,
            rbfEnabled = rbfEnabled,
            subtractFeeFromAmount = subtractFeeFromAmount,
            lockTime = tipLockTime()
        )

        // Build unsigned transaction
        val unsignedTx = builder.build(selection, params, changeKey, inputKeys)

        // Sign transaction
        val signedTx = signer.sign(unsignedTx)

        verifyConsensusValidity(unsignedTx, signedTx)

        // Serialize
        val rawTx = Transaction.write(signedTx)

        return unsignedTx to CreatedTransaction(
            transaction = signedTx,
            txId = signedTx.txid.toString(),
            rawTx = rawTx,
            fee = unsignedTx.fee,
            vSize = (signedTx.weight() + 3) / 4
        )
    }

    /**
     * Create a transaction using manually selected UTXOs.
     */
    suspend fun createWithUtxos(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        utxos: List<UnspentOutput>,
        rbfEnabled: Boolean = true,
        subtractFeeFromAmount: Boolean = false
    ): CreatedTransaction {
        val destinationScriptType = parseDestinationScriptType(toAddress)
        validateOutgoing(amount, feeRate, destinationScriptType, subtractFeeFromAmount)

        require(signer != null) { "Cannot create signed transactions with a watch-only wallet" }

        // Select UTXOs (manual)
        val selection = selector.selectManual(utxos, amount, feeRate, destinationScriptType, subtractFeeFromAmount)
            ?: throw InsufficientFundsException("Selected UTXOs insufficient for amount $amount with fee rate $feeRate")
        validatePostSubtractionAmount(selection, destinationScriptType, subtractFeeFromAmount)

        // Get public keys for inputs
        val inputKeys = publicKeyManager.keysFor(utxos)

        // Get change key if needed
        val changeKey = if (selection.hasChange) {
            publicKeyManager.getChangePublicKey()
        } else {
            null
        }

        // Build transaction params
        val params = TransactionParams(
            toAddress = toAddress,
            amount = amount,
            feeRate = feeRate,
            rbfEnabled = rbfEnabled,
            subtractFeeFromAmount = subtractFeeFromAmount,
            lockTime = tipLockTime()
        )

        // Build unsigned transaction
        val unsignedTx = builder.build(selection, params, changeKey, inputKeys)

        // Sign transaction
        val signedTx = signer.sign(unsignedTx)

        verifyConsensusValidity(unsignedTx, signedTx)

        recordOutgoingTransaction(unsignedTx, signedTx)

        // Serialize
        val rawTx = Transaction.write(signedTx)

        return CreatedTransaction(
            transaction = signedTx,
            txId = signedTx.txid.toString(),
            rawTx = rawTx,
            fee = unsignedTx.fee,
            vSize = (signedTx.weight() + 3) / 4
        )
    }

    /**
     * Create a sweep transaction sending all funds to an address.
     */
    suspend fun createSweep(
        toAddress: String,
        feeRate: Long,
        rbfEnabled: Boolean = true
    ): CreatedTransaction {
        // Validate up front; buildSweep also parses but throwing here makes the
        // failure surface adjacent to the user-facing API.
        parseDestinationScriptType(toAddress)
        validateSweep(feeRate)

        require(signer != null) { "Cannot create signed transactions with a watch-only wallet" }

        // Get all spendable UTXOs
        val utxos = utxoProvider.getSpendableUtxos()
        if (utxos.isEmpty()) {
            throw InsufficientFundsException("No spendable UTXOs available")
        }

        // Get public keys for inputs
        val inputKeys = publicKeyManager.keysFor(utxos)

        // Build sweep transaction
        val unsignedTx = builder.buildSweep(utxos, toAddress, feeRate, inputKeys, rbfEnabled, tipLockTime())

        // Sign transaction
        val signedTx = signer.sign(unsignedTx)

        verifyConsensusValidity(unsignedTx, signedTx)

        recordOutgoingTransaction(unsignedTx, signedTx)

        // Serialize
        val rawTx = Transaction.write(signedTx)

        return CreatedTransaction(
            transaction = signedTx,
            txId = signedTx.txid.toString(),
            rawTx = rawTx,
            fee = unsignedTx.fee,
            vSize = (signedTx.weight() + 3) / 4
        )
    }

    /**
     * Build an unsigned transaction (for watch-only wallets or external signing).
     */
    suspend fun buildUnsigned(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        strategy: SelectionStrategy = SelectionStrategy.AUTOMATIC,
        rbfEnabled: Boolean = true,
        subtractFeeFromAmount: Boolean = false
    ): UnsignedTransaction {
        val destinationScriptType = parseDestinationScriptType(toAddress)
        validateOutgoing(amount, feeRate, destinationScriptType, subtractFeeFromAmount)

        // Get spendable UTXOs
        val spendableUtxos = utxoProvider.getSpendableUtxos()

        // Select UTXOs
        val selection = selector.select(spendableUtxos, amount, feeRate, destinationScriptType, strategy, subtractFeeFromAmount)
            ?: throw InsufficientFundsException("Insufficient funds")
        validatePostSubtractionAmount(selection, destinationScriptType, subtractFeeFromAmount)

        // Get public keys for inputs
        val inputKeys = publicKeyManager.keysFor(selection.selectedUtxos)

        // Get change key if needed
        val changeKey = if (selection.hasChange) {
            publicKeyManager.getChangePublicKey()
        } else {
            null
        }

        // Build transaction params
        val params = TransactionParams(
            toAddress = toAddress,
            amount = amount,
            feeRate = feeRate,
            rbfEnabled = rbfEnabled,
            subtractFeeFromAmount = subtractFeeFromAmount,
            lockTime = tipLockTime()
        )

        return builder.build(selection, params, changeKey, inputKeys)
    }
}

/**
 * Bitcoin's script check of [this] spending [utxos], with the standard script
 * flags: the one consensus check for transactions the wallet signs and for
 * those a hardware wallet signs.
 * @throws Exception from the script interpreter when an input doesn't verify
 */
internal fun Transaction.verifySpends(utxos: List<UnspentOutput>) =
    correctlySpends(utxos.associate { it.toOutPoint() to it.toTxOut() }, ScriptFlags.STANDARD_SCRIPT_VERIFY_FLAGS)

/**
 * Exception thrown when there are insufficient funds for a transaction.
 */
class InsufficientFundsException(message: String) : Exception(message)
