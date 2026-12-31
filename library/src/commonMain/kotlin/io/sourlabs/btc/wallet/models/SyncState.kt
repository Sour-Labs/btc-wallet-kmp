package io.sourlabs.btc.wallet.models

/**
 * Synchronization state of the wallet.
 */
sealed class SyncState {
    /**
     * Wallet has not started syncing.
     */
    data object NotSynced : SyncState()

    /**
     * Wallet is currently syncing.
     */
    data class Syncing(
        /**
         * Progress from 0.0 to 1.0.
         */
        val progress: Double,

        /**
         * Description of current sync activity.
         */
        val description: String? = null
    ) : SyncState()

    /**
     * The sync finished. When [failedAddresses] is above 0, the balance and the
     * history can miss what those addresses hold.
     */
    data class Synced(
        /**
         * Timestamp of the last sync that finished.
         */
        val lastSyncTime: Long,

        /**
         * Warnings about sync configurations that failed before a fallback succeeded,
         * and about addresses that could not be synced (see [Warning.failedAddresses]).
         * Empty when the primary config worked without issues.
         */
        val warnings: List<Warning> = emptyList()
    ) : SyncState() {
        /**
         * True if one or more sync configurations failed before a fallback succeeded.
         */
        val usedFallback: Boolean get() = warnings.any { it.failedAddresses == 0 }

        /**
         * How many addresses are not read, because they failed or because the full sync
         * was cancelled or has never run. While the wallet polls, each poll reads them
         * again until none is left. A full sync, such as a refresh, reads them too.
         */
        val failedAddresses: Int get() = warnings.sumOf { it.failedAddresses }
    }

    /**
     * A sync configuration that failed during fallback, or that finished a sync
     * without some of the addresses.
     */
    data class Warning(
        /**
         * Simple name of the SyncConfig that had the problem (e.g. "MempoolSpace", "BlockStream").
         */
        val configName: String,

        /**
         * Description of what went wrong.
         */
        val message: String,

        /**
         * The underlying exception if available.
         */
        val cause: Throwable? = null,

        /**
         * How many addresses the sync could not update. 0 when the whole
         * configuration failed and a fallback took over.
         */
        val failedAddresses: Int = 0
    )

    /**
     * Sync failed with an error.
     */
    data class Error(
        /**
         * Error message.
         */
        val message: String,

        /**
         * The underlying exception if available.
         */
        val cause: Throwable? = null
    ) : SyncState()
}
