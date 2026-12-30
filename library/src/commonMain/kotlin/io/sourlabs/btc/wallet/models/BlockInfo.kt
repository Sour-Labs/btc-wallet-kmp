package io.sourlabs.btc.wallet.models

/**
 * Information about a block in the blockchain.
 */
data class BlockInfo(
    /**
     * Block height.
     */
    val height: Int,

    /**
     * Block hash in hex. In the stored tip, it is empty after a sync with an explorer whose
     * chain ended below it: the next sync at that height then checks the recent transactions.
     */
    val hash: String,

    /**
     * Block timestamp in seconds since epoch.
     */
    val timestamp: Long
)
