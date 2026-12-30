package io.sourlabs.btc.wallet.storage

import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.UnspentOutput
import io.sourlabs.btc.wallet.models.WalletTransaction

/**
 * Mark as [TransactionStatus.INVALID] each pending transaction, other than [knownTxIds], that
 * spends one of [spentCoins]: the network has the transactions [knownTxIds], which spend them.
 *
 * A pending transaction reserves its coins across full syncs. Without this, the leftover entry
 * of a send that never arrived would still do so after a later transaction spent them, and
 * they would not come back if the network then dropped that one.
 *
 * With [inBlock], the spends are in a block. A conflicting transaction that was only relayed
 * can't confirm any more then, so it is marked too.
 * @return the transactions that it marked, as they were before; see [invalidate]
 */
internal suspend fun TransactionStorage.invalidateConflicts(
    knownTxIds: Set<String>,
    spentCoins: Set<String>,
    inBlock: Boolean
): List<WalletTransaction> = invalidate(
    (if (inBlock) getUnconfirmedTransactions() else getTransactionsByStatus(TransactionStatus.PENDING))
        .filter { tx ->
            tx.txId !in knownTxIds && tx.transaction.txIn.any { UnspentOutput.idOf(it.outPoint) in spentCoins }
        }
)

/**
 * Mark [transactions] as [TransactionStatus.INVALID], and also each unconfirmed transaction
 * that spends an output of one of them, directly or not: it can't confirm without it.
 * @return the transactions that it marked, as they were before
 */
internal suspend fun TransactionStorage.invalidate(transactions: List<WalletTransaction>): List<WalletTransaction> {
    if (transactions.isEmpty()) return emptyList()
    val unconfirmed = getUnconfirmedTransactions()
    val marked = mutableMapOf<String, WalletTransaction>()
    var next = transactions
    while (next.isNotEmpty()) {
        for (tx in next) {
            updateStatus(tx.txId, TransactionStatus.INVALID)
            marked[tx.txId] = tx
        }
        next = unconfirmed.filter { tx ->
            tx.txId !in marked && tx.transaction.txIn.any { it.outPoint.txid.value.toHex() in marked }
        }
    }
    return marked.values.toList()
}
