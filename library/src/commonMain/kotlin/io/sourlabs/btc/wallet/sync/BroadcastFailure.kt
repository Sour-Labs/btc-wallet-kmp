package io.sourlabs.btc.wallet.sync

import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.RedirectResponseException
import io.ktor.http.HttpStatusCode
import io.ktor.util.network.UnresolvedAddressException

/** A broadcast with no explorer client to send it through: nothing left the device. */
internal class NoExplorerClientException : Exception("API not initialized")

// Rejections by Bitcoin Core which say that the network has the transaction already.
private val ALREADY_BROADCAST = listOf(
    "txn-already-in-mempool",
    "txn-already-known",
    "txn-same-nonwitness-data-in-mempool",
    "already in block chain",
    "already in utxo set",
)

// The answer of the explorer's node, as explorers pass it on: `RPC error: {"code":-26,...}`
// or `RPC error -26: ...`. An error of the explorer itself, such as its own timeout to the
// node, has no negative number there.
private val NODE_REJECTION = Regex("""RPC error:?\s*(\{\s*"code"\s*:\s*)?-\d+""")

/** Whether this failure of a broadcast says that the network has the transaction already. */
internal fun Throwable.saysAlreadyBroadcast(): Boolean =
    this is ClientRequestException && ALREADY_BROADCAST.any { it in message }

/** Whether this failure of a broadcast says that a coin it spends is gone: the stored coins are out of date. */
internal fun Throwable.saysInputsSpent(): Boolean =
    this is ClientRequestException && "missingorspent" in message

/**
 * Whether this failure of [SyncManager.broadcastTransaction] is proof that the network did
 * not take the transaction:
 * - it never left the device: there was no client, or no connection to the explorer
 * - the explorer did not handle the request: a redirect, a 401 or a 403
 * - the explorer's node rejected it
 *
 * Any other failure can come after the explorer passed the transaction on: a timeout, a
 * dropped connection, a 5xx, and also a 4xx without the node's answer.
 */
internal fun Throwable.provesNotBroadcast(): Boolean = when (this) {
    is NoExplorerClientException, is RedirectResponseException -> true
    is ClientRequestException ->
        response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden ||
            (NODE_REJECTION.containsMatchIn(message) && !saysAlreadyBroadcast())
    else -> isConnectFailure()
}

/**
 * Whether no connection was made at all. The HTTP client may post again by itself after a
 * dropped connection. When that second try can't connect, its error carries the first one
 * as suppressed, and the first may have arrived.
 */
private fun Throwable.isConnectFailure(): Boolean =
    (this is ConnectTimeoutException || this is UnresolvedAddressException || isPlatformConnectFailure()) &&
        generateSequence(this) { it.cause }.all { e -> e.suppressedExceptions.all { it.isConnectFailure() } }

/** Whether this is the platform's own error for an offline device, an unknown host or a refused connection. */
internal expect fun Throwable.isPlatformConnectFailure(): Boolean
