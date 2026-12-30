package io.sourlabs.btc.wallet.sync

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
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
import io.sourlabs.btc.wallet.models.BalanceInfo
import io.sourlabs.btc.wallet.models.SyncMode
import io.sourlabs.btc.wallet.models.SyncState
import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.WalletEvent
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** After a chain reorg, the next poll must correct the history and the coins of the wallet. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncManagerReorgTest {

    /** A payment of [value] sats to the wallet's first address, in the block at [height] or in the mempool. */
    private data class Payment(val txid: String, val value: Long, val height: Int?)

    private val config = WalletConfig.FromMnemonic(List(11) { "abandon" } + "about", gapLimit = 2)
    private val converter = AddressConverter(config.network)
    private val storage = InMemoryWalletStorage()
    private val events = mutableListOf<WalletEvent>()
    private val requests = mutableListOf<String>()
    private lateinit var address: String

    // The chain of the explorer. A block's hash is its height and the branch that it is on.
    private var tipHeight = 100
    private var forkHeight = Int.MAX_VALUE
    private var payments = listOf<Payment>()
    private var txRequestsFail = false

    private fun blockHash(height: Int) = if (height >= forkHeight) "new$height" else "old$height"

    private fun Payment.status() =
        if (height == null) """{"confirmed":false}"""
        else """{"confirmed":true,"block_height":$height,"block_hash":"${blockHash(height)}","block_time":${height * 10}}"""

    private fun Payment.json(): String {
        val script = converter.addressToScriptPubKey(address)!!
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        return """{"txid":"$txid","version":2,"locktime":0,"vin":[],"vout":[{"scriptpubkey":"$script",""" +
            """"scriptpubkey_address":"$address","value":$value}],"size":1,"weight":1,"fee":1,"status":${status()}}"""
    }

    private fun answer(path: String): String? {
        val (confirmed, mempool) = payments.partition { it.height != null }
        val chain = confirmed.sortedByDescending { it.height }
        fun stats(n: Int) = """{"funded_txo_count":$n,"funded_txo_sum":0,"spent_txo_count":0,""" +
            """"spent_txo_sum":0,"tx_count":$n}"""
        return when {
            path == "/blocks/tip/height" -> "$tipHeight"
            path == "/blocks/tip/hash" -> blockHash(tipHeight)
            path.startsWith("/block-height/") -> blockHash(path.substringAfterLast('/').toInt())
            path == "/blocks" -> (tipHeight downTo tipHeight - 9).joinToString(",", "[", "]") {
                """{"id":"${blockHash(it)}","height":$it,"version":1,"timestamp":1,"tx_count":1,"size":1,""" +
                    """"weight":1,"merkle_root":"m","mediantime":1,"nonce":1,"bits":1}"""
            }
            path.startsWith("/tx/") -> payments.find { it.txid == path.substringAfterLast('/') }?.json()
            path == "/address/$address/txs/chain" -> chain.joinToString(",", "[", "]") { it.json() }
            path == "/address/$address/txs/mempool" -> mempool.joinToString(",", "[", "]") { it.json() }
            path == "/address/$address/utxo" -> payments.joinToString(",", "[", "]") {
                """{"txid":"${it.txid}","vout":0,"status":${it.status()},"value":${it.value}}"""
            }
            path == "/address/$address" ->
                """{"address":"$address","chain_stats":${stats(chain.size)},"mempool_stats":${stats(mempool.size)}}"""
            else -> """{"address":"a","chain_stats":${stats(0)},"mempool_stats":${stats(0)}}"""
        }
    }

    private fun explorerClient() = HttpClient(
        MockEngine { request ->
            val path = request.url.encodedPath
            if (path == POLL_PATH) {
                pollReached.send(Unit)
                pollRelease.receive()
            }
            requests += path
            val refused = txRequestsFail && path.startsWith("/tx/")
            val body = if (refused) null else answer(path)
            val status = when {
                refused -> HttpStatusCode.TooManyRequests
                body == null -> HttpStatusCode.NotFound
                else -> HttpStatusCode.OK
            }
            respond(body ?: "error", status, headersOf(HttpHeaders.ContentType, "application/json"))
        }
    ) {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        expectSuccess = true
    }

    /** Sync [initial] in full at height 100, and go on polling. */
    private suspend fun TestScope.startSynced(vararg initial: Payment) {
        payments = initial.toList()
        val keys = PublicKeyManager(
            HdWalletKeySource(HDWalletManager.fromConfig(config)), storage.publicKeyStorage, config.gapLimit
        )
        keys.initialize()
        address = converter.toAddress(keys.externalKeyAt(0))
        val manager = SyncManager(
            keys, converter, storage.transactionStorage, storage.unspentOutputStorage, storage.blockInfoStorage,
            listOf(SyncConfig.CustomApi("https://explorer.test")),
            newHttpClient = ::explorerClient,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events.collect { events += it } }
        manager.start(backgroundScope, SyncMode.Continuous)
        assertIs<SyncState.Synced>(manager.syncState.first { it is SyncState.Synced || it is SyncState.Error })
        pollReached.receive()
        requests.clear()
        events.clear()
    }

    // Each poll waits at its first request, so that a test can check what the one before did.
    private val pollReached = Channel<Unit>(Channel.UNLIMITED)
    private val pollRelease = Channel<Unit>(Channel.UNLIMITED)

    /** Let exactly one poll run. The start of the next one shows that it ended. */
    private suspend fun onePoll() {
        pollRelease.send(Unit)
        pollReached.receive()
    }

    private suspend fun stored(txid: String) = storage.transactionStorage.getTransaction(txid)!!

    private fun lastBalance(): BalanceInfo = events.filterIsInstance<WalletEvent.BalanceUpdated>().last().balance

    @Test
    fun aSameHeightReorgRevertsATransactionThatIsBackInTheMempool() = runTest {
        startSynced(Payment(A, 1_000, 90), Payment(B, 500, 100))
        assertEquals(TransactionStatus.CONFIRMED, stored(B).status)

        forkHeight = 100
        payments = listOf(Payment(A, 1_000, 90), Payment(B, 500, null))
        onePoll()

        assertEquals(TransactionStatus.RELAYED, stored(B).status)
        assertNull(stored(B).blockHeight)
        assertNull(stored(B).timestamp)
        assertEquals(TransactionStatus.CONFIRMED, stored(A).status)
        assertEquals(BalanceInfo(spendable = 1_000, unconfirmed = 500, locked = 0), lastBalance())
        assertEquals("new100", storage.blockInfoStorage.getLastBlockInfo()?.hash)
        assertEquals(
            listOf(WalletEvent.TransactionStatusChanged(B, TransactionStatus.CONFIRMED, TransactionStatus.RELAYED)),
            events.filterIsInstance<WalletEvent.TransactionStatusChanged>(),
        )

        // The new chain takes it after all.
        tipHeight = 101
        payments = listOf(Payment(A, 1_000, 90), Payment(B, 500, 101))
        onePoll()
        assertEquals(101, stored(B).blockHeight)
        assertEquals(BalanceInfo(spendable = 1_500, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun aTransactionThatTheNewChainDroppedIsRevertedAndItsCoinIsGone() = runTest {
        startSynced(Payment(A, 1_000, 90), Payment(B, 500, 100))

        forkHeight = 100
        payments = listOf(Payment(A, 1_000, 90))
        onePoll()

        assertEquals(TransactionStatus.RELAYED, stored(B).status)
        assertNull(stored(B).blockHeight)
        assertEquals(BalanceInfo(spendable = 1_000, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun aReorgThatArrivesWithAHigherTipCorrectsTheHeights() = runTest {
        startSynced(Payment(A, 1_000, 99))

        // The same transaction in a later block: the counts of the address do not change.
        forkHeight = 99
        tipHeight = 101
        payments = listOf(Payment(A, 1_000, 101))
        onePoll()

        assertEquals(101, stored(A).blockHeight)
        assertEquals(1_010, stored(A).timestamp)
        assertEquals(TransactionStatus.CONFIRMED, stored(A).status)
        assertEquals(101, storage.unspentOutputStorage.getAllUtxos().single().blockHeight)
        assertTrue(events.none { it is WalletEvent.TransactionStatusChanged }, "it stayed confirmed")
    }

    @Test
    fun aReorgFoundManyBlocksLaterIsHandledToo() = runTest {
        startSynced(Payment(A, 1_000, 100))

        // The stored tip is no longer in the ten blocks of GET /blocks.
        forkHeight = 100
        tipHeight = 150
        payments = listOf(Payment(A, 1_000, 120))
        onePoll()

        assertEquals(120, stored(A).blockHeight)
        assertEquals(120, storage.unspentOutputStorage.getAllUtxos().single().blockHeight)
    }

    @Test
    fun anotherTransactionInPlaceOfTheOrphanedOneIsFound() = runTest {
        startSynced(Payment(A, 1_000, 99), Payment(B, 500, 100))

        // C sits below B, the newest transaction that the last sync read, and the count is still 2.
        forkHeight = 99
        payments = listOf(Payment(C, 70, 99), Payment(B, 500, 100))
        onePoll()

        assertEquals(TransactionStatus.RELAYED, stored(A).status)
        assertEquals(99, stored(C).blockHeight)
        assertEquals(BalanceInfo(spendable = 570, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun aTransactionBelowTheCheckedBlocksIsRevertedWhenItsAddressShowsIt() = runTest {
        startSynced(Payment(A, 1_000, 80))

        forkHeight = 80
        payments = listOf(Payment(A, 1_000, null))
        onePoll()

        assertTrue(requests.none { it.startsWith("/tx/") })
        assertEquals(TransactionStatus.RELAYED, stored(A).status)
        assertNull(stored(A).blockHeight)
        assertEquals(BalanceInfo(spendable = 0, unconfirmed = 1_000, locked = 0), lastBalance())
    }

    @Test
    fun aFailureWhileTheReorgIsHandledIsRepairedByTheNextPoll() = runTest {
        startSynced(Payment(A, 1_000, 100))

        forkHeight = 100
        payments = listOf(Payment(A, 1_000, null))
        txRequestsFail = true
        onePoll()
        assertEquals("old100", storage.blockInfoStorage.getLastBlockInfo()?.hash, "the reorg stays detectable")

        txRequestsFail = false
        onePoll()
        assertEquals(TransactionStatus.RELAYED, stored(A).status)
        assertEquals(BalanceInfo(spendable = 0, unconfirmed = 1_000, locked = 0), lastBalance())
    }

    @Test
    fun aPollWithoutAReorgReadsNoMoreThanBefore() = runTest {
        startSynced(Payment(A, 1_000, 100))

        onePoll()
        assertEquals(listOf("/blocks/tip/hash"), requests)

        // An explorer server that lags behind the stored tip is not a reorg.
        requests.clear()
        tipHeight = 99
        onePoll()
        assertFalse("/blocks" in requests)
        assertEquals("old100", storage.blockInfoStorage.getLastBlockInfo()?.hash)

        // A new block on the same chain reads the counts of the addresses only.
        requests.clear()
        tipHeight = 101
        onePoll()
        assertTrue("/blocks" in requests)
        assertTrue(requests.none { it.startsWith("/tx/") || it.endsWith("/utxo") || it.contains("/txs/") })
        assertEquals("old101", storage.blockInfoStorage.getLastBlockInfo()?.hash)
    }

    private companion object {
        const val POLL_PATH = "/blocks/tip/hash"
        val A = "a".repeat(64)
        val B = "b".repeat(64)
        val C = "c".repeat(64)
    }
}
