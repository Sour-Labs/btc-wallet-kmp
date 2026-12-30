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
     * Transaction can't confirm as things stand: the network has another one that spends the
     * same coins, or a chain reorg removed its block and the explorer no longer knows it, or
     * it spends an output of a transaction that is invalid. Its own outputs are not in the balance.
     * It becomes [RELAYED] or [CONFIRMED] if a full sync finds it on the network after all.
     */
    INVALID
}
