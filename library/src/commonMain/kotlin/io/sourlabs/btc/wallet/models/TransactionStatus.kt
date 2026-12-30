package io.sourlabs.btc.wallet.models

/**
 * Status of a wallet transaction.
 */
enum class TransactionStatus {
    /**
     * Transaction created here, and not yet seen on the network by a sync.
     */
    PENDING,

    /**
     * Transaction is known to the network but not in a block.
     */
    RELAYED,

    /**
     * Transaction is included in a block.
     */
    CONFIRMED,

    /**
     * Transaction broadcast failed.
     */
    FAILED,

    /**
     * Transaction was invalidated (double-spent or rejected).
     */
    INVALID
}
