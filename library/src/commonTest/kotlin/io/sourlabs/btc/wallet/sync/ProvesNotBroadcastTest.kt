package io.sourlabs.btc.wallet.sync

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.http.HttpStatusCode
import io.ktor.util.network.UnresolvedAddressException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProvesNotBroadcastTest {

    private suspend fun broadcastFailure(status: Int, body: String): Exception {
        val engine = MockEngine { respond(body, HttpStatusCode.fromValue(status)) }
        val api = BlockchainExplorerApi("https://explorer.test/api", HttpClient(engine) { expectSuccess = true })
        return assertFailsWith<Exception> { api.broadcastTransaction("00") }
    }

    @Test
    fun aRefusalProvesIt() = runTest {
        val refusals = listOf(
            400 to """sendrawtransaction RPC error: {"code":-26,"message":"min relay fee not met"}""",
            400 to """sendrawtransaction RPC error: { "code": -25, "message": "bad-txns-inputs-missingorspent" }""",
            400 to "sendrawtransaction RPC error -26: txn-mempool-conflict",
            307 to "moved",
            308 to "moved",
            401 to "unauthorized",
            403 to "forbidden",
            404 to "not found",
            405 to "method not allowed",
            429 to "too many requests",
        )
        for ((status, body) in refusals) {
            assertTrue(broadcastFailure(status, body).provesNotBroadcast(), "$status $body")
        }
        assertTrue(NoExplorerClientException().provesNotBroadcast())
    }

    @Test
    fun anUnclearOutcomeDoesNot() = runTest {
        for (status in listOf(301, 302, 303, 400, 408, 500, 502, 503, 504)) {
            assertFalse(broadcastFailure(status, "error").provesNotBroadcast(), "$status")
        }
        // The explorer's own timeout to its node, which may have the transaction by then.
        val nodeTimeout = """sendrawtransaction RPC error: {"code":"ECONNABORTED","message":"timeout of 60000ms exceeded"}"""
        assertFalse(broadcastFailure(400, nodeTimeout).provesNotBroadcast())
        assertFalse(Exception("connection reset").provesNotBroadcast())
    }

    @Test
    fun aFailureToConnectProvesItUnlessAnEarlierTryGotThrough() = runTest {
        assertTrue(ConnectTimeoutException("connect timed out").provesNotBroadcast())
        assertTrue(UnresolvedAddressException().provesNotBroadcast())

        // The HTTP client lost the connection after the request, and could not connect again.
        val secondTry = ConnectTimeoutException("connect timed out")
        secondTry.addSuppressed(Exception("unexpected end of stream"))
        assertFalse(secondTry.provesNotBroadcast())
    }

    @Test
    fun aTransactionThatTheNetworkHasDoesNot() = runTest {
        val known = listOf(
            "txn-already-in-mempool",
            "txn-already-known",
            "txn-same-nonwitness-data-in-mempool",
            "Transaction already in block chain",
            "Transaction outputs already in utxo set",
        )
        for (reason in known) {
            val failure = broadcastFailure(400, """sendrawtransaction RPC error: {"code":-27,"message":"$reason"}""")
            assertFalse(failure.provesNotBroadcast(), reason)
            assertTrue(failure.saysAlreadyBroadcast(), reason)
        }
    }
}
