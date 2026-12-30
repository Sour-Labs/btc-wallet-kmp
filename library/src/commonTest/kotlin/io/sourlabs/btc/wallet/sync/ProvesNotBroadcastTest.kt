package io.sourlabs.btc.wallet.sync

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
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
            400 to "min relay fee not met",
            400 to "txn-mempool-conflict",
            400 to "bad-txns-inputs-missingorspent",
            401 to "unauthorized",
            429 to "too many requests",
        )
        for ((status, body) in refusals) {
            assertTrue(broadcastFailure(status, body).provesNotBroadcast(), "$status $body")
        }
        assertTrue(NoExplorerClientException().provesNotBroadcast())
    }

    @Test
    fun anUnclearOutcomeDoesNot() = runTest {
        for (status in listOf(408, 500, 502, 503, 504)) {
            assertFalse(broadcastFailure(status, "error").provesNotBroadcast(), "$status")
        }
        assertFalse(Exception("connection reset").provesNotBroadcast())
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
        assertEquals(emptyList(), known.filter { broadcastFailure(400, it).provesNotBroadcast() })
    }
}
