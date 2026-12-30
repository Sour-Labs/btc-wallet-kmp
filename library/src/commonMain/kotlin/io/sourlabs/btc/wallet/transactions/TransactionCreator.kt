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
import io.sourlabs.btc.wallet.models.ScriptType
import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.TransactionType
import io.sourlabs.btc.wallet.models.UnspentOutput
import io.sourlabs.btc.wallet.models.WalletPublicKey
import io.sourlabs.btc.wallet.models.WalletTransaction
import io.sourlabs.btc.wallet.storage.TransactionStorage
import io.sourlabs.btc.wallet.storage.UnspentOutputStorage
import io.sourlabs.btc.wallet.sync.provesNotBroadcast
import io.sourlabs.btc.wallet.utxo.SelectionResult
import io.sourlabs.btc.wallet.utxo.SelectionStrategy
import io.sourlabs.btc.wallet.utxo.UnspentOutputProvider
import io.sourlabs.btc.wallet.utxo.UnspentOutputSelector
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

private val log = Logger.withTag("TransactionCreator")

// Stored as a key's lastSyncedMempoolTxCount to make the next full sync read the coins
// of its address again. No real count equals it.
private const val REREAD_TX_COUNT = -1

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
class TransactionCreator(
    private val hdWalletManager: HDWalletManager,
    private val publicKeyManager: PublicKeyManager,
    private val utxoProvider: UnspentOutputProvider,
    private val addressConverter: AddressConverter,
    private val transactionStorage: TransactionStorage,
    private val unspentOutputStorage: UnspentOutputStorage,
) {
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

    /**
     * Record a spend a `create*` path just signed; see [recordSpend].
     */
    private suspend fun recordOutgoingTransaction(unsignedTx: UnsignedTransaction, signedTx: Transaction) =
        recordSpend(unsignedTx.utxos, unsignedTx.publicKeys, unsignedTx.changeKey, unsignedTx.fee, signedTx)

    /**
     * Record a transaction signed outside the wallet once it is broadcast,
     * with the UTXOs, keys and change key its draft was built from.
     */
    internal suspend fun recordExternallySigned(signed: SignedTransaction) {
        // Recorded after the broadcast, so a poll may already have recorded it
        // from the mempool, or even confirmed: that record stands.
        if (transactionStorage.exists(signed.txId)) return
        val draft = signed.draft
        recordSpend(draft.spentUtxos, draft.inputKeys, draft.changeKey, signed.fee, signed.transaction)
    }

    /**
     * Reserve the spent UTXOs locally, mark input/change keys as used, and persist a
     * `PENDING` [WalletTransaction] so the wallet immediately reflects the transaction.
     * Called from each `create*` path after a successful sign, and from [send] after
     * the broadcast, so a subsequent `create*` call in the same process doesn't
     * re-select the same UTXOs or reuse the same change address.
     *
     * [changeKey] must be the exact key the builder allocated for this tx's change
     * output (null for a sweep or a no-change build). Don't re-derive it from the
     * unused-key pool here: marking input keys used between build time and now
     * could shift "lowest unused internal key" away from the one the builder picked,
     * and the cost of getting that wrong is silently marking the wrong key used.
     *
     * If the transaction never reaches the network, the next full sync reconciles by
     * re-adding the unspent outputs, and the `PENDING` entry stays dangling until
     * explicitly cleared. The explorer's counts for the input addresses are then the
     * same as before, so the sync would skip them: [REREAD_TX_COUNT] prevents that.
     * The dangling entry is the documented trade-off for keeping `createTransaction()`
     * side-effecting; see PR-02 of the OSS readiness audit for the rationale.
     */
    private suspend fun recordSpend(
        utxos: List<UnspentOutput>,
        inputKeys: List<WalletPublicKey>,
        changeKey: WalletPublicKey?,
        fee: Long,
        signedTx: Transaction,
    ) {
        for (key in inputKeys.distinctBy { it.path }) {
            publicKeyManager.markAsUsed(key.path)
        }
        changeKey?.let { publicKeyManager.markAsUsed(it.path) }
        unspentOutputStorage.deleteUtxos(utxos.map { it.id })
        for (path in inputKeys.map { it.path }.distinct()) {
            try {
                val key = publicKeyManager.findByPath(path) ?: continue
                publicKeyManager.recordSyncState(
                    path, key.lastSyncedChainTxCount, REREAD_TX_COUNT, key.lastSyncedChainTipTxid
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A custom storage may refuse a negative count. The spend must still be recorded.
                log.w(e) { "Could not mark $path to be read again" }
            }
        }

        val inputAmount = utxos.sumOf { it.value }
        // Sum every output paying to one of our scriptPubKeys, not just the change
        // output: covers the self-send / consolidation case where the destination
        // address is also one of ours. Without this, a self-send's persisted
        // `amount` is `-(destination + fee)` instead of the correct `-fee`, and
        // the sync's "skip if txid exists" path in TransactionProcessor never
        // gets a chance to fix it.
        val walletScripts: List<ByteArray> = publicKeyManager.getAllPublicKeys()
            .map { addressConverter.createScriptPubKey(it) }
        val outputAmount = signedTx.txOut.sumOf { out ->
            val outScript = out.publicKeyScript.toByteArray()
            if (walletScripts.any { it.contentEquals(outScript) }) out.amount.toLong() else 0L
        }
        val netAmount = outputAmount - inputAmount

        transactionStorage.saveTransaction(
            WalletTransaction(
                txId = signedTx.txid.toString(),
                transaction = signedTx,
                blockHeight = null,
                timestamp = null,
                status = TransactionStatus.PENDING,
                type = TransactionType.OUTGOING,
                amount = netAmount,
                fee = fee,
            )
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

    /**
     * Create, sign and [broadcast] a transaction, and record the spend unless the
     * failure proves that the network did not take it. When that is not clear, the
     * spend is recorded, so that its coins are not spent again.
     */
    internal suspend fun send(
        toAddress: String,
        amount: Long,
        feeRate: Long,
        strategy: SelectionStrategy,
        rbfEnabled: Boolean,
        subtractFeeFromAmount: Boolean,
        broadcast: suspend (rawTxHex: String) -> Result<String>
    ): Result<String> {
        val (unsignedTx, created) = sign(toAddress, amount, feeRate, strategy, rbfEnabled, subtractFeeFromAmount)
        val result = broadcast(ByteVector(created.rawTx).toHex())
        if (result.exceptionOrNull()?.provesNotBroadcast() == true) return result

        // The network may have it now: a failed or cancelled record must not hide the
        // outcome of the broadcast from the caller.
        withContext(NonCancellable) {
            try {
                // A poll may already have recorded it from the mempool: that record stands.
                if (!transactionStorage.exists(created.txId)) {
                    recordOutgoingTransaction(unsignedTx, created.transaction)
                }
            } catch (e: Exception) {
                log.e(e) { "Could not record ${created.txId} after its broadcast" }
            }
        }
        return result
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
            subtractFeeFromAmount = subtractFeeFromAmount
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
            subtractFeeFromAmount = subtractFeeFromAmount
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
        val unsignedTx = builder.buildSweep(utxos, toAddress, feeRate, inputKeys, rbfEnabled)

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
            subtractFeeFromAmount = subtractFeeFromAmount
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
