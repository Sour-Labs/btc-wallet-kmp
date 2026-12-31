package io.sourlabs.btc.wallet.models

/**
 * Events emitted by the wallet.
 */
sealed class WalletEvent {
    /**
     * Sync state changed.
     */
    data class SyncStateChanged(val state: SyncState) : WalletEvent()

    /**
     * Balance was updated.
     */
    data class BalanceUpdated(val balance: BalanceInfo) : WalletEvent()

    /**
     * New transaction received.
     */
    data class TransactionReceived(val transaction: WalletTransaction) : WalletEvent()

    /**
     * Transaction status changed.
     */
    data class TransactionStatusChanged(
        val txId: String,
        val oldStatus: TransactionStatus,
        val newStatus: TransactionStatus
    ) : WalletEvent()

    /**
     * The type, amount and fee of a stored transaction were corrected, because a sync found a
     * key of it that was not known before. [transaction] is the corrected one. It replaces what
     * an earlier [TransactionReceived] said about the same transaction.
     *
     * It is emitted once, and a slow collector can miss it, as any event: one sync can correct
     * more transactions than the stream buffers. An app that keeps its own copy of the amounts
     * must read the wallet's transactions again each time that the state becomes
     * [SyncState.Synced].
     */
    data class TransactionCorrected(val transaction: WalletTransaction) : WalletEvent()

    /**
     * Transaction was sent successfully.
     */
    data class TransactionSent(val transaction: WalletTransaction) : WalletEvent()

    /**
     * New block was detected.
     */
    data class NewBlock(
        val height: Int,
        val hash: String,
        val timestamp: Long
    ) : WalletEvent()

    /**
     * An error occurred.
     */
    data class WalletError(
        val message: String,
        val cause: Throwable? = null
    ) : WalletEvent()
}
