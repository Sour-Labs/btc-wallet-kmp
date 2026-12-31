package io.sourlabs.btc.wallet.sync

import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.OutPoint
import fr.acinq.bitcoin.Satoshi
import fr.acinq.bitcoin.ScriptWitness
import fr.acinq.bitcoin.Transaction
import fr.acinq.bitcoin.TxId
import fr.acinq.bitcoin.TxIn
import fr.acinq.bitcoin.TxOut
import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.keys.PublicKeyManager
import io.sourlabs.btc.wallet.models.*
import io.sourlabs.btc.wallet.storage.TransactionStorage
import io.sourlabs.btc.wallet.storage.UnspentOutputStorage
import io.sourlabs.btc.wallet.storage.invalidateConflicts

/**
 * Processes transactions and UTXOs from the API and updates storage.
 */
class TransactionProcessor internal constructor(
    private val walletScripts: WalletScripts,
    private val transactionStorage: TransactionStorage,
    private val utxoStorage: UnspentOutputStorage,
    private val addressConverter: AddressConverter,
    // A transaction confirmed above this height stays confirmed when the explorer lists it as
    // unconfirmed: the server that answered can lag behind.
    private val revertUpToHeight: Int,
    // The transactions that are stored as confirmed, but whose block can be gone.
    private val unsettledTxIds: Set<String>,
    // Called after each change of a stored transaction's status.
    private val onStatusChanged: suspend (txId: String, old: TransactionStatus, new: TransactionStatus) -> Unit,
    // Called with a stored transaction whose type or amount differs by the keys known now, and
    // with what it would be, or null when the explorer's answer can't tell. Those keys can also
    // be fewer than when it was stored, so the caller decides whether to correct it. Without
    // this callback, nothing is compared.
    private val onImpactChanged: (suspend (old: WalletTransaction, new: WalletTransaction?) -> Unit)?
) {
    constructor(
        publicKeyManager: PublicKeyManager,
        transactionStorage: TransactionStorage,
        utxoStorage: UnspentOutputStorage,
        addressConverter: AddressConverter
    ) : this(
        WalletScripts(publicKeyManager, addressConverter), transactionStorage, utxoStorage, addressConverter,
        revertUpToHeight = Int.MAX_VALUE, unsettledTxIds = emptySet(), onStatusChanged = { _, _, _ -> },
        onImpactChanged = null
    )

    /**
     * Process transactions for an address and update storage. A pending transaction that
     * conflicts with one of them becomes [TransactionStatus.INVALID], and so does a relayed
     * one that conflicts with a confirmed one, even if the mempool still lists it: that answer
     * can lag behind. A stored transaction keeps its type, amount and fee: only the full sync of
     * [SyncManager] corrects them, because it can tell whether the wallet knows all of its keys.
     * @return list of new transactions
     */
    suspend fun processTransactions(
        address: String,
        transactions: List<ApiTransaction>,
        currentBlockHeight: Int
    ): List<WalletTransaction> {
        val processedTxs = mutableListOf<WalletTransaction>()
        val inBlockTxIds = transactions.filter { it.status.confirmed }.map { it.txid }.toSet()

        for (apiTx in transactions) {
            if (!apiTx.status.confirmed && isDoubleSpent(apiTx, unsettledTxIds - inBlockTxIds)) continue
            val walletTx = processTransaction(apiTx, currentBlockHeight)
            if (walletTx != null) {
                transactionStorage.saveTransaction(walletTx)
                processedTxs.add(walletTx)
            }
        }
        val allTxIds = transactions.map { it.txid }.toSet()
        for ((inBlock, txs) in transactions.groupBy { it.status.confirmed }) {
            val knownTxIds = if (inBlock) inBlockTxIds else allTxIds
            val spentCoins = txs.flatMap { it.spentCoins() }.toSet()
            for (tx in transactionStorage.invalidateConflicts(knownTxIds, spentCoins, inBlock)) {
                onStatusChanged(tx.txId, tx.status, TransactionStatus.INVALID)
            }
        }

        return processedTxs
    }

    /** Compare the stored amounts of [transactions] with the keys known now, and change nothing else. */
    internal suspend fun checkAmounts(transactions: List<ApiTransaction>) {
        val report = onImpactChanged ?: return
        for (apiTx in transactions) {
            transactionStorage.getTransaction(apiTx.txid)?.let { reportChangedImpact(apiTx, it, report) }
        }
    }

    /**
     * Whether a stored confirmed transaction, other than [unsettled], spends a coin of the
     * unconfirmed [apiTx]. Looked up only for a transaction that is new or invalid: a pending
     * or relayed one becomes invalid when the confirmed one is stored.
     */
    private suspend fun isDoubleSpent(apiTx: ApiTransaction, unsettled: Set<String>): Boolean {
        val status = transactionStorage.getTransaction(apiTx.txid)?.status
        if (status != null && status != TransactionStatus.INVALID) return false
        val coins = apiTx.spentCoins()
        return transactionStorage.getTransactionsByStatus(TransactionStatus.CONFIRMED).any { tx ->
            tx.txId !in unsettled && tx.transaction.txIn.any { UnspentOutput.idOf(it.outPoint) in coins }
        }
    }

    /** The ids of the coins that this transaction spends. */
    private fun ApiTransaction.spentCoins(): Set<String> =
        vin.map { UnspentOutput.idOf(buildOutPoint(it.txid, it.vout)) }.toSet()

    /**
     * Process UTXOs for an address and update storage.
     *
     * A listed coin that is not stored stays out while a [TransactionStatus.PENDING] transaction
     * of the wallet spends it: the explorer does not know that spend yet. Once the explorer shows
     * the transaction, it is no longer pending, and the explorer's list counts. A listed coin
     * that is stored but locked, as after a send whose outcome is not clear, is freed.
     * @return list of new UTXOs
     */
    suspend fun processUtxos(
        address: String,
        utxos: List<ApiUtxo>,
        publicKeyPath: String,
        scriptType: ScriptType,
    ): List<UnspentOutput> {
        val processedUtxos = mutableListOf<UnspentOutput>()

        // Get current UTXOs for this address to detect spent ones
        val existingUtxos = utxoStorage.getUtxosForKey(publicKeyPath)
        val newUtxoIds = utxos.map { "${it.txid}:${it.vout}" }.toSet()
        val notStored = newUtxoIds - existingUtxos.map { it.id }.toSet()
        val reserved = if (notStored.isEmpty()) emptySet() else notStored intersect pendingSpends()

        // Remove spent UTXOs
        for (existing in existingUtxos) {
            if (existing.id !in newUtxoIds) {
                utxoStorage.deleteUtxo(existing.id)
            }
        }

        // Add/update UTXOs. Confirmation counts aren't stored — they're computed
        // on read from the current chain tip via UnspentOutput.confirmations().
        for (apiUtxo in utxos) {
            if ("${apiUtxo.txid}:${apiUtxo.vout}" in reserved) continue
            val scriptPubKey = addressConverter.addressToScriptPubKey(address)
                ?: continue

            val utxo = UnspentOutput(
                transactionHash = ByteVector32.fromValidHex(apiUtxo.txid),
                outputIndex = apiUtxo.vout,
                value = apiUtxo.value,
                scriptPubKey = scriptPubKey,
                scriptType = scriptType,
                publicKeyPath = publicKeyPath,
                blockHeight = apiUtxo.status.blockHeight,
                isSpendable = true
            )

            utxoStorage.saveUtxo(utxo)
            processedUtxos.add(utxo)
        }

        return processedUtxos
    }

    /** The ids of the coins that the wallet's pending transactions spend. */
    private suspend fun pendingSpends(): Set<String> =
        transactionStorage.getTransactionsByStatus(TransactionStatus.PENDING)
            .flatMap { it.transaction.txIn }
            .map { UnspentOutput.idOf(it.outPoint) }
            .toSet()

    /**
     * Process a single transaction and determine wallet impact.
     */
    private suspend fun processTransaction(
        apiTx: ApiTransaction,
        currentBlockHeight: Int
    ): WalletTransaction? {
        // Check if we already have this transaction
        val existing = transactionStorage.getTransaction(apiTx.txid)
        if (existing != null) {
            // Update confirmation status if needed. After a reorg, a confirmed transaction
            // can be in another block, or in none.
            val moved = apiTx.status.blockHeight != null && apiTx.status.blockHeight != existing.blockHeight
            if (apiTx.status.confirmed && (!existing.isConfirmed || moved)) {
                transactionStorage.updateConfirmation(
                    apiTx.txid,
                    apiTx.status.blockHeight ?: 0,
                    apiTx.status.blockTime ?: 0
                )
                if (existing.status != TransactionStatus.CONFIRMED) {
                    onStatusChanged(apiTx.txid, existing.status, TransactionStatus.CONFIRMED)
                }
            } else if (existing.status == TransactionStatus.CONFIRMED) {
                if (!apiTx.status.confirmed && (existing.blockHeight ?: 0) <= revertUpToHeight) {
                    transactionStorage.revertConfirmation(apiTx.txid)
                    onStatusChanged(apiTx.txid, existing.status, TransactionStatus.RELAYED)
                }
            } else if (existing.status == TransactionStatus.PENDING || existing.status == TransactionStatus.INVALID) {
                transactionStorage.updateStatus(apiTx.txid, TransactionStatus.RELAYED)
                onStatusChanged(apiTx.txid, existing.status, TransactionStatus.RELAYED)
            }
            if (onImpactChanged != null) reportChangedImpact(apiTx, existing, onImpactChanged)
            return null // Already processed
        }

        val impact = walletImpact(apiTx) ?: return null

        val status = if (apiTx.status.confirmed) {
            TransactionStatus.CONFIRMED
        } else {
            TransactionStatus.RELAYED
        }

        val transaction = buildTransaction(apiTx)

        return WalletTransaction(
            txId = apiTx.txid,
            transaction = transaction,
            blockHeight = apiTx.status.blockHeight,
            timestamp = apiTx.status.blockTime,
            status = status,
            type = impact.type,
            amount = impact.amount,
            fee = impact.fee
        )
    }

    /**
     * Call [report] if [apiTx], stored as [existing], has another type or amount by the keys
     * known now, or if that can't be told.
     */
    private suspend fun reportChangedImpact(
        apiTx: ApiTransaction,
        existing: WalletTransaction,
        report: suspend (old: WalletTransaction, new: WalletTransaction?) -> Unit
    ) {
        // An input of ours can be missing from the impact then, also when the amounts are equal.
        if (!apiTx.hasAllPrevouts) return report(existing, null)
        val impact = walletImpact(apiTx) ?: return
        if (impact.type != existing.type || impact.amount != existing.amount) {
            report(existing, existing.copy(type = impact.type, amount = impact.amount, fee = impact.fee))
        }
    }

    /** What a transaction means for the wallet, by the keys that it knows now. */
    private class WalletImpact(val type: TransactionType, val amount: Long, val fee: Long?)

    /** The impact of [apiTx], or null when none of its inputs and outputs is ours. */
    private suspend fun walletImpact(apiTx: ApiTransaction): WalletImpact? {
        // Calculate net amount for the wallet
        var inputAmount = 0L
        var outputAmount = 0L
        var isOurs = false

        // Check inputs (money leaving)
        for (vin in apiTx.vin) {
            val prevout = vin.prevout ?: continue
            val prevAddress = prevout.scriptPubKeyAddress ?: continue

            // Check if this input is from our wallet
            val addressInfo = addressConverter.parseAddress(prevAddress)
            if (addressInfo != null) {
                if (isOwnScript(addressInfo.scriptPubKey)) {
                    inputAmount += prevout.value
                    isOurs = true
                }
            }
        }

        // Check outputs (money arriving)
        for (vout in apiTx.vout) {
            val address = vout.scriptPubKeyAddress ?: continue

            val addressInfo = addressConverter.parseAddress(address)
            if (addressInfo != null) {
                if (isOwnScript(addressInfo.scriptPubKey)) {
                    outputAmount += vout.value
                    isOurs = true
                }
            }
        }

        if (!isOurs) return null

        // Determine transaction type and amount
        val netAmount = outputAmount - inputAmount
        val type = when {
            inputAmount == 0L -> TransactionType.INCOMING
            outputAmount == 0L || netAmount < 0 -> TransactionType.OUTGOING
            else -> TransactionType.SELF
        }

        return WalletImpact(type, netAmount, fee = if (type != TransactionType.INCOMING) apiTx.fee else null)
    }

    private fun buildTransaction(apiTx: ApiTransaction): Transaction {
        val inputs = apiTx.vin.map { buildInput(it) }
        val outputs = apiTx.vout.map { buildOutput(it) }
        return Transaction(
            version = apiTx.version.toLong(),
            txIn = inputs,
            txOut = outputs,
            lockTime = apiTx.locktime
        )
    }

    private fun buildInput(vin: ApiVin): TxIn {
        val outPoint = buildOutPoint(vin.txid, vin.vout)
        val scriptSig = ByteVector(hexToByteArray(vin.scriptSig))
        val witness = ScriptWitness(
            vin.witness.orEmpty().map { ByteVector(hexToByteArray(it)) }
        )

        return TxIn(
            outPoint = outPoint,
            signatureScript = scriptSig,
            sequence = vin.sequence,
            witness = witness
        )
    }

    private fun buildOutput(vout: ApiVout): TxOut {
        val scriptPubKey = ByteVector(hexToByteArray(vout.scriptPubKey))
        return TxOut(Satoshi(vout.value), scriptPubKey)
    }

    private fun buildOutPoint(txIdHex: String?, vout: Int?): OutPoint {
        val txId = if (txIdHex != null && vout != null) {
            TxId(runCatching { ByteVector32.fromValidHex(txIdHex) }.getOrElse { ZERO_HASH })
        } else {
            TxId(ZERO_HASH)
        }
        val index = vout?.toLong() ?: COINBASE_OUTPOINT_INDEX
        return OutPoint(txId, index)
    }

    private fun hexToByteArray(hex: String): ByteArray {
        val cleanHex = hex.trim().removePrefix("0x")
        if (cleanHex.isEmpty()) return ByteArray(0)

        val evenHex = if (cleanHex.length % 2 == 0) cleanHex else "0$cleanHex"
        val result = ByteArray(evenHex.length / 2)
        var i = 0
        while (i < evenHex.length) {
            val high = evenHex[i].digitToIntOrNull(16) ?: 0
            val low = evenHex[i + 1].digitToIntOrNull(16) ?: 0
            result[i / 2] = ((high shl 4) or low).toByte()
            i += 2
        }
        return result
    }

    private companion object {
        private const val COINBASE_OUTPOINT_INDEX = 0xFFFFFFFFL
        private val ZERO_HASH = ByteVector32.fromValidHex(
            "0000000000000000000000000000000000000000000000000000000000000000"
        )
    }

    /**
     * The scripts of the wallet's keys, from [walletScripts]. Read the first time a
     * lookup is needed in this processor. Each [TransactionProcessor] handles one
     * address, so the set stays fresh for the lifetime of one [processTransactions]
     * call: for the next address, a new processor is built and re-reads the key set.
     *
     * The whole script must match, not only a pubkey hash in it: the wallet scans
     * one script type, so a coin sent to the same key under another type has left it.
     */
    private var ownScripts: Set<ByteVector>? = null

    private suspend fun isOwnScript(scriptPubKey: ByteArray): Boolean {
        val scripts = ownScripts ?: walletScripts.load().also { ownScripts = it }
        return ByteVector(scriptPubKey) in scripts
    }
}

/** Whether the explorer gave the coin behind each input. */
internal val ApiTransaction.hasAllPrevouts: Boolean
    get() = vin.all { it.isCoinbase || it.prevout != null }
