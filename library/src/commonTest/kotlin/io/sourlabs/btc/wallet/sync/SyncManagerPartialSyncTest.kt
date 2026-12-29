package io.sourlabs.btc.wallet.sync

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.sourlabs.btc.wallet.core.SyncConfig
import io.sourlabs.btc.wallet.core.WalletConfig
import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.keys.HDWalletManager
import io.sourlabs.btc.wallet.keys.HdWalletKeySource
import io.sourlabs.btc.wallet.keys.PublicKeyManager
import io.sourlabs.btc.wallet.models.SyncMode
import io.sourlabs.btc.wallet.models.SyncState
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A full sync that could not read some addresses must not end in a clean [SyncState.Synced]. */
class SyncManagerPartialSyncTest {

    private val config = WalletConfig.FromMnemonic(
        mnemonic = List(11) { "abandon" } + "about",
        gapLimit = 2,
    )

    // What the explorer does. A 429 is not retried per request, so it fails the address at once.
    private var failingAddress: String? = null
    private var tipFails = false
    private var height = 100

    private fun explorerClient() = HttpClient(
        MockEngine { request ->
            val path = request.url.encodedPath
            val body = when {
                request.url.host == "down.test" -> null
                path == "/blocks/tip/height" -> if (tipFails) null else "$height"
                path == "/blocks" ->
                    """[{"id":"b$height","height":$height,"version":1,"timestamp":1,"tx_count":1,"size":1,""" +
                        """"weight":1,"merkle_root":"m","mediantime":1,"nonce":1,"bits":1,"difficulty":1}]"""
                path == "/address/$failingAddress" -> null
                else -> {
                    val stats = """{"funded_txo_count":0,"funded_txo_sum":0,"spent_txo_count":0,""" +
                        """"spent_txo_sum":0,"tx_count":0}"""
                    """{"address":"${path.substringAfterLast('/')}","chain_stats":$stats,"mempool_stats":$stats}"""
                }
            }
            respond(
                body ?: "Too Many Requests",
                if (body == null) HttpStatusCode.TooManyRequests else HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
    ) {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        expectSuccess = true
    }

    /** A manager for a wallet of 4 addresses, the first of which the explorer refuses. */
    private suspend fun manager(vararg hosts: String = arrayOf("up.test")): SyncManager {
        val storage = InMemoryWalletStorage()
        val converter = AddressConverter(config.network)
        val keys = PublicKeyManager(
            HdWalletKeySource(HDWalletManager.fromConfig(config)), storage.publicKeyStorage, config.gapLimit
        )
        keys.initialize()
        failingAddress = converter.toAddress(keys.getExternalPublicKeys().first())
        return SyncManager(
            keys, converter, storage.transactionStorage, storage.unspentOutputStorage, storage.blockInfoStorage,
            hosts.map { SyncConfig.CustomApi("https://$it") },
            newHttpClient = ::explorerClient,
        )
    }

    private suspend fun SyncManager.awaitSynced() =
        assertIs<SyncState.Synced>(syncState.first { it is SyncState.Synced || it is SyncState.Error })

    @Test
    fun aFailedAddressIsCountedInAWarning() = runTest {
        val manager = manager()
        manager.start(backgroundScope, SyncMode.OneShot)

        val synced = manager.awaitSynced()
        val warning = synced.warnings.single()
        assertEquals(1, warning.failedAddresses)
        assertEquals("1 of 4 addresses failed to sync", warning.message)
        assertEquals("CustomApi", warning.configName)
        assertIs<ClientRequestException>(warning.cause)
        assertFalse(synced.usedFallback, "no fallback took over")
    }

    @Test
    fun aFallbackThatMissesAnAddressKeepsBothWarnings() = runTest {
        val manager = manager("down.test", "up.test")
        manager.start(backgroundScope, SyncMode.OneShot)

        val synced = manager.awaitSynced()
        assertEquals(listOf(0, 1), synced.warnings.map { it.failedAddresses })
        assertTrue(synced.usedFallback)
    }

    @Test
    fun theWarningStaysUntilAFullSyncReadsEveryAddress() = runTest {
        val manager = manager()
        manager.start(backgroundScope, SyncMode.Continuous)
        assertEquals(1, manager.awaitSynced().warnings.single().failedAddresses)

        // Two failed polls surface an error. The poll that recovers does not read the address.
        tipFails = true
        manager.syncState.first { it is SyncState.Error }
        tipFails = false
        val recovered = manager.syncState.first { it is SyncState.Synced } as SyncState.Synced
        assertEquals(1, recovered.warnings.single().failedAddresses)

        // A new block runs a full sync, which now reads all of them.
        failingAddress = null
        height++
        manager.syncState.first { it is SyncState.Synced && it.warnings.isEmpty() }
        manager.stop()
    }
}
