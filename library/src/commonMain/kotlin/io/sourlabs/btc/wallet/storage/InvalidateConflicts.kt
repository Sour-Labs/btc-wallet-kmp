package io.sourlabs.btc.wallet.storage

import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.UnspentOutput

/**
 * Mark as [TransactionStatus.INVALID] each pending transaction, other than [knownTxIds], that
 * spends one of [spentCoins]: the network has the transactions [knownTxIds], which spend them.
 *
 * A pending transaction reserves its coins across full syncs. Without this, the leftover entry
 * of a send that never arrived would still do so after a later transaction spent them, and
 * they would not come back if the network then dropped that one.
 * @return the ids of the transactions that it marked
 */
internal suspend fun TransactionStorage.invalidateConflicts(
    knownTxIds: Set<String>,
    spentCoins: Set<String>
): List<String> =
    getTransactionsByStatus(TransactionStatus.PENDING)
        .filter { tx ->
            tx.txId !in knownTxIds && tx.transaction.txIn.any { UnspentOutput.idOf(it.outPoint) in spentCoins }
        }
        .map { it.txId }
        .onEach { updateStatus(it, TransactionStatus.INVALID) }
