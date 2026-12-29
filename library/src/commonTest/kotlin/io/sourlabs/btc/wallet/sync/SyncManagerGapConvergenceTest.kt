package io.sourlabs.btc.wallet.sync

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** One full sync must scan the keys that it derives when it extends the gap. */
class SyncManagerGapConvergenceTest {

    private val storage = InMemoryWalletStorage()
    private val converter = AddressConverter(WalletConfig.FromMnemonic(MNEMONIC).network)

    // How often the explorer was asked about each address.
    private val probes = mutableMapOf<String, Int>()

    private fun keyManager(gapLimit: Int) = PublicKeyManager(
        HdWalletKeySource(HDWalletManager.fromConfig(WalletConfig.FromMnemonic(MNEMONIC))),
        storage.publicKeyStorage,
        gapLimit,
    )

    /** An explorer on which each address that [isUsed] accepts holds one confirmed coin of [COIN] sats. */
    private fun explorerClient(isUsed: (address: String) -> Boolean) = HttpClient(
        MockEngine { request ->
            val path = request.url.encodedPath
            val address = path.removePrefix("/address/").substringBefore('/')
            val used = isUsed(address)
            // Any unique 32-byte hex string serves as a txid.
            val txid = address.encodeToByteArray().joinToString("") { it.toString(16) }.takeLast(64)
            val status = """{"confirmed":true,"block_height":90,"block_hash":"b","block_time":1}"""
            val body = when {
                path == "/blocks" ->
                    """[{"id":"b100","height":100,"version":1,"timestamp":1,"tx_count":1,"size":1,""" +
                        """"weight":1,"merkle_root":"m","mediantime":1,"nonce":1,"bits":1,"difficulty":1}]"""
                path.endsWith("/utxo") -> """[{"txid":"$txid","vout":0,"status":$status,"value":$COIN}]"""
                path.contains("/txs/chain") -> {
                    val script = converter.addressToScriptPubKey(address)!!
                        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
                    """[{"txid":"$txid","version":2,"locktime":0,"vin":[],"vout":[{"scriptpubkey":"$script",""" +
                        """"scriptpubkey_address":"$address","value":$COIN}],"size":1,"weight":1,"fee":1,""" +
                        """"status":$status}]"""
                }
                else -> {
                    probes[address] = (probes[address] ?: 0) + 1
                    val count = if (used) 1 else 0
                    fun stats(n: Int) = """{"funded_txo_count":$n,"funded_txo_sum":${n * COIN},""" +
                        """"spent_txo_count":0,"spent_txo_sum":0,"tx_count":$n}"""
                    """{"address":"$address","chain_stats":${stats(count)},"mempool_stats":${stats(0)}}"""
                }
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
    ) {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        expectSuccess = true
    }

    /** Restore a wallet and run exactly one full sync. */
    private suspend fun TestScope.restore(gapLimit: Int, isUsed: (address: String) -> Boolean): PublicKeyManager {
        val keys = keyManager(gapLimit)
        keys.initialize()
        val manager = SyncManager(
            keys, converter, storage.transactionStorage, storage.unspentOutputStorage, storage.blockInfoStorage,
            listOf(SyncConfig.CustomApi("https://explorer.test")),
            newHttpClient = { explorerClient(isUsed) },
        )
        manager.start(backgroundScope, SyncMode.OneShot)
        assertIs<SyncState.Synced>(manager.syncState.first { it is SyncState.Synced || it is SyncState.Error })
        return keys
    }

    private fun addresses(isExternal: Boolean, indices: Iterable<Int>): Set<String> {
        val wallet = HDWalletManager.fromConfig(WalletConfig.FromMnemonic(MNEMONIC))
        val source = HdWalletKeySource(wallet)
        return indices.map { converter.toAddress(source.deriveKey(isExternal, it)) }.toSet()
    }

    @Test
    fun oneFullSyncFindsConsecutiveAddressesPastTheFirstWindow() = runTest {
        // 50 used addresses in a row need three windows of 20 on the external chain.
        val used = addresses(isExternal = true, 0 until 50) + addresses(isExternal = false, 0 until 25)
        val keys = restore(gapLimit = 20) { it in used }

        assertEquals(75 * COIN, storage.unspentOutputStorage.getAllUtxos().sumOf { it.value })
        assertEquals(50, keys.getReceivePublicKey().index, "the receive address was never used on chain")
        assertEquals(25, keys.getChangePublicKey().index)
        assertEquals(setOf(1), probes.values.toSet(), "a later pass reads only the new addresses")
    }

    @Test
    fun oneFullSyncFindsAddressesBehindGapsShorterThanTheLimit() = runTest {
        // Each gap is at most 19 unused addresses, so BIP-44 discovery reaches every one.
        val external = listOf(3, 19, 25, 45)
        val internal = listOf(19, 39)
        val used = addresses(isExternal = true, external) + addresses(isExternal = false, internal)
        val keys = restore(gapLimit = 20) { it in used }

        assertEquals(external, keys.getExternalPublicKeys().filter { it.isUsed }.map { it.index }.sorted())
        assertEquals(internal, keys.getInternalPublicKeys().filter { it.isUsed }.map { it.index }.sorted())
        assertEquals(6 * COIN, storage.unspentOutputStorage.getAllUtxos().sumOf { it.value })
        assertEquals(65, keys.getExternalPublicKeys().maxOf { it.index }, "20 unused keys follow the last used one")
    }

    @Test
    fun anExplorerThatReportsEveryAddressAsUsedDoesNotKeepTheSyncRunning() = runTest {
        restore(gapLimit = 1) { true }

        // One new key per chain in each pass, up to the pass limit.
        assertEquals(2 * MAX_GAP_PASSES, probes.size)
    }

    private companion object {
        const val COIN = 1_000L
        val MNEMONIC = List(11) { "abandon" } + "about"
    }
}
