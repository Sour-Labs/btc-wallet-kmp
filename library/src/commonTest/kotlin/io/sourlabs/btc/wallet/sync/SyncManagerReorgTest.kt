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
import io.sourlabs.btc.wallet.models.UnspentOutput
import io.sourlabs.btc.wallet.models.WalletEvent
import io.sourlabs.btc.wallet.models.WalletPublicKey
import io.sourlabs.btc.wallet.models.WalletTransaction
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import io.sourlabs.btc.wallet.storage.PublicKeyStorage
import io.sourlabs.btc.wallet.storage.TransactionStorage
import io.sourlabs.btc.wallet.storage.UnspentOutputStorage
import io.sourlabs.btc.wallet.storage.WalletStorage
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
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** After a chain reorg, the next poll must correct the history and the coins of the wallet. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncManagerReorgTest {

    /**
     * A payment of [value] sats to the address [to], or else to the wallet's first address, in
     * the block at [height] or in the mempool. It spends the coin [spends], if set.
     */
    private data class Payment(
        val txid: String, val value: Long, val height: Int?, val spends: String? = null, val to: String? = null
    )

    /**
     * A storage in which the call that [breaksNext] names fails, as on a locked database, once
     * the sync state of an address with transactions was stored.
     */
    private class BreakableStorage(
        private val inner: WalletStorage = InMemoryWalletStorage(),
    ) : WalletStorage by inner {
        var breaksNext: String? = null
        var broken: String? = null

        private fun use(call: String) = check(call != broken) { "database is locked" }

        override val publicKeyStorage = object : PublicKeyStorage by inner.publicKeyStorage {
            override suspend fun updateSyncState(
                path: String, chainTxCount: Int, mempoolTxCount: Int, chainTipTxid: String?
            ) {
                inner.publicKeyStorage.updateSyncState(path, chainTxCount, mempoolTxCount, chainTipTxid)
                if (chainTxCount > 0 && breaksNext != null) broken = breaksNext
            }

            override suspend fun getAllKeys(): List<WalletPublicKey> {
                use("getAllKeys")
                return inner.publicKeyStorage.getAllKeys()
            }
        }
        override val transactionStorage = object : TransactionStorage by inner.transactionStorage {
            override suspend fun getTransactionsByStatus(status: TransactionStatus): List<WalletTransaction> {
                use("getTransactionsByStatus $status")
                return inner.transactionStorage.getTransactionsByStatus(status)
            }
        }
        override val unspentOutputStorage = object : UnspentOutputStorage by inner.unspentOutputStorage {
            override suspend fun getAllUtxos(): List<UnspentOutput> {
                use("getAllUtxos")
                return inner.unspentOutputStorage.getAllUtxos()
            }
        }
    }

    private val config = WalletConfig.FromMnemonic(List(11) { "abandon" } + "about", gapLimit = 2)
    private val converter = AddressConverter(config.network)
    private val storage = BreakableStorage()
    private val events = mutableListOf<WalletEvent>()
    private val requests = mutableListOf<String>()
    private lateinit var keys: PublicKeyManager
    private lateinit var address: String
    private lateinit var manager: SyncManager

    // The chain of the explorer. A block's hash is its height and the branch that it is on.
    private var tipHeight = 100
    private var forkHeight = Int.MAX_VALUE
    private var payments = listOf<Payment>()

    // Listed in the mempool of the address, also when they are in a block.
    private var staleMempool = listOf<Payment>()

    // The paths that the explorer refuses with 429.
    private var isRefused: (path: String) -> Boolean = { false }

    // The paths that a server answers which is still on the old chain, with the payments there.
    private var isOldServer: (path: String) -> Boolean = { false }
    private var oldServer = listOf<Payment>()

    private fun answerOfOldServer(path: String): String? {
        val current = forkHeight to payments
        forkHeight = Int.MAX_VALUE
        payments = oldServer
        return answer(path).also {
            forkHeight = current.first
            payments = current.second
        }
    }

    private fun blockHash(height: Int) = if (height >= forkHeight) "new$height" else "old$height"

    private fun Payment.status() =
        if (height == null) """{"confirmed":false}"""
        else """{"confirmed":true,"block_height":$height,"block_hash":"${blockHash(height)}","block_time":${height * 10}}"""

    private fun Payment.json(): String {
        val receiver = to ?: address
        val script = converter.addressToScriptPubKey(receiver)!!
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        val vin = spends?.let { """{"txid":"$it","vout":0}""" }.orEmpty()
        return """{"txid":"$txid","version":2,"locktime":0,"vin":[$vin],"vout":[{"scriptpubkey":"$script",""" +
            """"scriptpubkey_address":"$receiver","value":$value}],"size":1,"weight":1,"fee":1,"status":${status()}}"""
    }

    private fun answer(path: String): String? {
        val asked = path.removePrefix("/address/").substringBefore('/')
        val received = payments.filter { (it.to ?: address) == asked }
        val (confirmed, unconfirmed) = received.partition { it.height != null }
        val mempool = unconfirmed + staleMempool.filter { (it.to ?: address) == asked }
        val chain = confirmed.sortedByDescending { it.height }
        fun page(from: Int) = chain.drop(from).take(25).joinToString(",", "[", "]") { it.json() }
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
            path == "/address/$asked/txs/chain" -> page(from = 0)
            path.startsWith("/address/$asked/txs/chain/") ->
                page(from = chain.indexOfFirst { it.txid == path.substringAfterLast('/') } + 1)
            path == "/address/$asked/txs/mempool" -> mempool.joinToString(",", "[", "]") { it.json() }
            path == "/address/$asked/utxo" -> received.joinToString(",", "[", "]") {
                """{"txid":"${it.txid}","vout":0,"status":${it.status()},"value":${it.value}}"""
            }
            path == "/address/$asked" ->
                """{"address":"$asked","chain_stats":${stats(chain.size)},"mempool_stats":${stats(mempool.size)}}"""
            else -> null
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
            val refused = isRefused(path)
            val body = when {
                refused -> null
                isOldServer(path) -> answerOfOldServer(path)
                else -> answer(path)
            }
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
        startManager()
    }

    /** Sync in full with a new manager on the same storage, as after the app was closed. */
    private suspend fun TestScope.restart() {
        manager.stop()
        startManager()
    }

    private suspend fun TestScope.startManager() {
        keys = PublicKeyManager(
            HdWalletKeySource(HDWalletManager.fromConfig(config)), storage.publicKeyStorage, config.gapLimit
        )
        keys.initialize()
        address = converter.toAddress(keys.externalKeyAt(0))
        manager = SyncManager(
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

    /** Let the waiting poll end, which holds the lock of the sync, and then refresh. */
    private suspend fun refresh() {
        pollRelease.send(Unit)
        manager.refresh()
        assertIs<SyncState.Synced>(manager.syncState.value)
        pollReached.receive()
    }

    private suspend fun stored(txid: String) = storage.transactionStorage.getTransaction(txid)!!

    private fun lastBalance(): BalanceInfo = events.filterIsInstance<WalletEvent.BalanceUpdated>().last().balance

    private fun syncWarning(): String =
        assertIs<SyncState.Synced>(manager.syncState.value).warnings.single().message

    /** The status changes since the last call, as "old → new" for each transaction. */
    private fun statusChanges(): List<Pair<String, String>> {
        val changes = events.filterIsInstance<WalletEvent.TransactionStatusChanged>()
        events.removeAll(changes)
        return changes.map { it.txId to "${it.oldStatus} → ${it.newStatus}" }
    }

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
        assertEquals(listOf(B to "CONFIRMED → RELAYED"), statusChanges())

        // The new chain takes it after all.
        tipHeight = 101
        payments = listOf(Payment(A, 1_000, 90), Payment(B, 500, 101))
        onePoll()
        assertEquals(101, stored(B).blockHeight)
        assertEquals(BalanceInfo(spendable = 1_500, unconfirmed = 0, locked = 0), lastBalance())
        assertEquals(listOf(B to "RELAYED → CONFIRMED"), statusChanges())
    }

    @Test
    fun aTransactionThatTheNewChainDroppedIsInvalidAndItsCoinIsGone() = runTest {
        startSynced(Payment(A, 1_000, 90), Payment(B, 500, 100))

        forkHeight = 100
        payments = listOf(Payment(A, 1_000, 90))
        onePoll()

        assertEquals(listOf(B to "CONFIRMED → INVALID"), statusChanges())
        assertEquals(TransactionStatus.INVALID, stored(B).status)
        assertNull(stored(B).blockHeight)
        assertEquals(BalanceInfo(spendable = 1_000, unconfirmed = 0, locked = 0), lastBalance())

        // It costs the next polls no request.
        requests.clear()
        onePoll()
        assertEquals(listOf("/blocks/tip/hash"), requests)

        // It is found again if a later block takes it after all.
        tipHeight = 101
        payments = listOf(Payment(A, 1_000, 90), Payment(B, 500, 101))
        onePoll()
        assertEquals(listOf(B to "INVALID → CONFIRMED"), statusChanges())
        assertEquals(101, stored(B).blockHeight)
    }

    @Test
    fun anOrphanedTransactionThatLeavesTheMempoolLaterBecomesInvalid() = runTest {
        startSynced(Payment(A, 1_000, 100))
        forkHeight = 100
        payments = listOf(Payment(A, 1_000, null))
        onePoll()
        assertEquals(listOf(A to "CONFIRMED → RELAYED"), statusChanges())

        payments = emptyList()
        onePoll()
        assertEquals(listOf(A to "RELAYED → INVALID"), statusChanges())
    }

    @Test
    fun aRelayedTransactionBecomesInvalidWhenABlockHasADoubleSpend() = runTest {
        startSynced(Payment(A, 1_000, null, spends = COIN))

        tipHeight = 101
        payments = listOf(Payment(B, 900, 101, spends = COIN))
        onePoll()

        assertEquals(listOf(A to "RELAYED → INVALID"), statusChanges())
        assertEquals(TransactionStatus.CONFIRMED, stored(B).status)
    }

    @Test
    fun aStaleMempoolListingDoesNotUndoAConfirmation() = runTest {
        startSynced(Payment(A, 1_000, null))

        tipHeight = 101
        payments = listOf(Payment(A, 1_000, 101))
        staleMempool = listOf(Payment(A, 1_000, null))
        onePoll()
        assertEquals(listOf(A to "RELAYED → CONFIRMED"), statusChanges())
        assertEquals(101, stored(A).blockHeight)

        // The same after a reorg, which can revert a transaction that is only in the mempool.
        forkHeight = 101
        onePoll()
        assertEquals("new101", storage.blockInfoStorage.getLastBlockInfo()?.hash)
        assertEquals(emptyList(), statusChanges())
        assertEquals(TransactionStatus.CONFIRMED, stored(A).status)
    }

    @Test
    fun aFullSyncWithAServerThatLagsBehindRevertsNothing() = runTest {
        startSynced(Payment(A, 1_000, 90), Payment(B, 500, 100))

        tipHeight = 99
        payments = listOf(Payment(A, 1_000, 90), Payment(B, 500, null))
        refresh()
        assertTrue(requests.none { it.startsWith("/tx/") })
        assertEquals(emptyList(), statusChanges())
        assertEquals(100, stored(B).blockHeight)

        // The server catches up.
        tipHeight = 100
        payments = listOf(Payment(A, 1_000, 90), Payment(B, 500, 100))
        onePoll()
        assertEquals(emptyList(), statusChanges())
        assertEquals("old100", storage.blockInfoStorage.getLastBlockInfo()?.hash)
        assertEquals(BalanceInfo(spendable = 1_500, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun aReorgIsStillFoundAfterASyncWithAServerThatLagsBehind() = runTest {
        startSynced(Payment(A, 1_000, 90), Payment(B, 500, 100), Payment(C, 70, 100))

        tipHeight = 99
        payments = listOf(Payment(A, 1_000, 90))
        refresh()
        assertEquals(emptyList(), statusChanges())

        tipHeight = 100
        forkHeight = 100
        payments = listOf(Payment(A, 1_000, 90), Payment(B, 500, null))
        onePoll()
        assertEquals(setOf(B to "CONFIRMED → RELAYED", C to "CONFIRMED → INVALID"), statusChanges().toSet())
        assertEquals(BalanceInfo(spendable = 1_000, unconfirmed = 500, locked = 0), lastBalance())
    }

    @Test
    fun aRefusedTransactionRequestDoesNotStopTheSync() = runTest {
        startSynced(Payment(A, 1_000, 99), Payment(B, 500, 100))

        forkHeight = 100
        payments = listOf(Payment(A, 1_000, 99))
        isRefused = { it.startsWith("/tx/") }
        onePoll()
        assertIs<SyncState.Synced>(manager.syncState.value)
        assertEquals(listOf("/tx/$B"), requests.filter { it.startsWith("/tx/") })
        assertEquals("new100", storage.blockInfoStorage.getLastBlockInfo()?.hash)
        assertEquals(listOf(B to "CONFIRMED → RELAYED"), statusChanges())

        // The next poll asks again.
        isRefused = { false }
        onePoll()
        assertEquals(listOf(B to "RELAYED → INVALID"), statusChanges())
    }

    @Test
    fun anExplorerWithoutBlockHashesByHeightStillSyncs() = runTest {
        startSynced(Payment(A, 1_000, 100))

        tipHeight = 150
        isRefused = { it.startsWith("/block-height/") }
        onePoll()
        assertIs<SyncState.Synced>(manager.syncState.value)
        assertEquals("old150", storage.blockInfoStorage.getLastBlockInfo()?.hash)
        assertEquals(emptyList(), statusChanges())
        assertEquals(100, stored(A).blockHeight)
    }

    @Test
    fun aCoinOfAnOrphanedTransactionIsNotSpendableWhenItsAddressCanNotBeRead() = runTest {
        startSynced(Payment(A, 1_000, 90), Payment(B, 500, 100))

        forkHeight = 100
        payments = listOf(Payment(A, 1_000, 90))
        isRefused = { it.startsWith("/address/$address") }
        onePoll()
        assertEquals(TransactionStatus.INVALID, stored(B).status)
        assertEquals(BalanceInfo(spendable = 1_000, unconfirmed = 0, locked = 0), lastBalance())
        assertEquals(listOf(90), storage.unspentOutputStorage.getAllUtxos().map { it.blockHeight })
    }

    @Test
    fun aLowerTipOfTheOtherChainDoesNotHideTheReorgAlsoAfterARestart() = runTest {
        startSynced(Payment(A, 1_000, 90), Payment(B, 500, 99))

        // The app starts with a server that is on the other chain, and one block behind.
        forkHeight = 99
        tipHeight = 99
        payments = listOf(Payment(A, 1_000, 90), Payment(B, 500, null))
        restart()
        assertEquals(100, storage.blockInfoStorage.getLastBlockInfo()?.height)
        restart()
        assertEquals(emptyList(), statusChanges())

        tipHeight = 100
        onePoll()
        assertEquals(listOf(B to "CONFIRMED → RELAYED"), statusChanges())
        assertEquals("new100", storage.blockInfoStorage.getLastBlockInfo()?.hash)
        assertEquals(BalanceInfo(spendable = 1_000, unconfirmed = 500, locked = 0), lastBalance())
    }

    @Test
    fun eachPollRemembersTheTipOfTheExplorerAlsoWhenItIsBelowTheStoredOne() = runTest {
        startSynced(Payment(A, 1_000, 90))
        assertEquals(100, manager.explorerTip?.height)

        tipHeight = 98
        onePoll()
        assertEquals(98, manager.explorerTip?.height)
        assertEquals(100, storage.blockInfoStorage.getLastBlockInfo()?.height)

        tipHeight = 100
        onePoll()
        assertEquals(100, manager.explorerTip?.height, "this poll read only the hash of the tip")

        tipHeight = 101
        onePoll()
        assertEquals(101, manager.explorerTip?.height)
    }

    @Test
    fun failedRequestsAloneUndoNoConfirmation() = runTest {
        startSynced(Payment(A, 1_000, 90), Payment(B, 500, 100))

        tipHeight = 150
        isRefused = { it.startsWith("/block-height/") || it.startsWith("/tx/") || it.startsWith("/address/$address") }
        onePoll()
        assertIs<SyncState.Synced>(manager.syncState.value)
        assertEquals(emptyList(), statusChanges())
        assertEquals(BalanceInfo(spendable = 1_500, unconfirmed = 0, locked = 0), lastBalance())
        assertEquals("old100", storage.blockInfoStorage.getLastBlockInfo()?.hash, "the next poll checks again")

        isRefused = { false }
        onePoll()
        assertEquals(emptyList(), statusChanges())
        assertEquals("old150", storage.blockInfoStorage.getLastBlockInfo()?.hash)
    }

    @Test
    fun aStaleMempoolListingDoesNotSaveADoubleSpentTransaction() = runTest {
        startSynced(Payment(A, 1_000, null, spends = COIN))

        tipHeight = 101
        payments = listOf(Payment(B, 900, 101, spends = COIN))
        staleMempool = listOf(Payment(A, 1_000, null, spends = COIN))
        onePoll()
        assertEquals(listOf(A to "RELAYED → INVALID"), statusChanges())

        // Nor does it bring A back when it is listed again.
        tipHeight = 102
        onePoll()
        assertEquals(emptyList(), statusChanges())
        assertEquals(TransactionStatus.INVALID, stored(A).status)
        assertEquals(BalanceInfo(spendable = 900, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun anAnswerFromTheOldChainSettlesNothing() = runTest {
        startSynced(Payment(A, 1_000, 90), Payment(B, 500, 100))

        oldServer = payments
        isOldServer = { it.startsWith("/address/$address") || it.startsWith("/tx/") }
        forkHeight = 100
        tipHeight = 101
        payments = listOf(Payment(A, 1_000, 90), Payment(B, 500, null))
        onePoll()
        assertEquals("old100", storage.blockInfoStorage.getLastBlockInfo()?.hash, "the reorg stays detectable")

        isOldServer = { false }
        onePoll()
        assertEquals(listOf(B to "CONFIRMED → RELAYED"), statusChanges())
        assertEquals("new101", storage.blockInfoStorage.getLastBlockInfo()?.hash)

        // Nor does it confirm B again in the block that was replaced.
        isOldServer = { it.startsWith("/tx/") }
        onePoll()
        assertEquals(emptyList(), statusChanges())
        assertEquals(TransactionStatus.RELAYED, stored(B).status)
    }

    @Test
    fun aTransactionThatSpendsADroppedOneBecomesInvalidToo() = runTest {
        startSynced(Payment(B, 500, 100), Payment(C, 400, null, spends = B))

        forkHeight = 100
        payments = emptyList()
        onePoll()
        assertEquals(listOf(B to "CONFIRMED → INVALID", C to "RELAYED → INVALID"), statusChanges())
        assertEquals(BalanceInfo(spendable = 0, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun anOrphanedTransactionThatIsDroppedAfterARestartBecomesInvalid() = runTest {
        startSynced(Payment(A, 1_000, 100))
        forkHeight = 100
        payments = listOf(Payment(A, 1_000, null))
        onePoll()
        assertEquals(listOf(A to "CONFIRMED → RELAYED"), statusChanges())

        restart()
        payments = emptyList()
        onePoll()
        assertEquals(listOf(A to "RELAYED → INVALID"), statusChanges())
        assertEquals(emptyList(), storage.unspentOutputStorage.getAllUtxos())
        assertEquals(BalanceInfo(spendable = 0, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun aMovedTransactionIsCorrectedWhenTheReadOfItsAddressFailsHalfway() = runTest {
        startSynced(Payment(B, 500, 99))

        forkHeight = 99
        tipHeight = 101
        payments = listOf(Payment(B, 500, 101))
        isRefused = { it.endsWith("/utxo") }
        onePoll()
        assertEquals(101, stored(B).blockHeight)
        assertEquals(101, storage.unspentOutputStorage.getAllUtxos().single().blockHeight)
    }

    @Test
    fun aPollThatConfirmsATransactionAgainAlsoCorrectsItsCoin() = runTest {
        startSynced(Payment(A, 1_000, 90), Payment(B, 500, 100))

        forkHeight = 100
        isRefused = { it.startsWith("/tx/") || it.startsWith("/address/$address") }
        onePoll()
        assertEquals(BalanceInfo(spendable = 1_000, unconfirmed = 500, locked = 0), lastBalance())

        isRefused = { false }
        onePoll()
        assertEquals(listOf(B to "CONFIRMED → RELAYED", B to "RELAYED → CONFIRMED"), statusChanges())
        assertEquals(BalanceInfo(spendable = 1_500, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun aPollReportsAnInvalidTransactionOnce() = runTest {
        startSynced(Payment(A, 1_000, null, spends = COIN))
        tipHeight = 101
        payments = listOf(Payment(B, 900, 101, spends = COIN))
        onePoll()
        // Block 101 is replaced, and both are in the mempool. A is stored before B.
        forkHeight = 101
        payments = listOf(Payment(A, 1_000, null, spends = COIN), Payment(B, 900, null, spends = COIN))
        onePoll()
        assertEquals(TransactionStatus.RELAYED, stored(A).status)
        assertEquals(TransactionStatus.RELAYED, stored(B).status)
        statusChanges()

        payments = listOf(Payment(A, 1_000, 101, spends = COIN))
        onePoll()
        assertEquals(listOf(A to "RELAYED → CONFIRMED", B to "RELAYED → INVALID"), statusChanges())
    }

    @Test
    fun afterAReorgOnlyTheRecentPartOfALongHistoryIsRead() = runTest {
        // 80 transactions, in the blocks 21 to 100.
        val history = (21..100).map { Payment(it.toString().padStart(64, '0'), 1, it) }
        startSynced(*history.toTypedArray())

        forkHeight = 100
        payments = history.dropLast(1) + Payment(B, 1, 100)
        onePoll()
        assertEquals(listOf("/address/$address/txs/chain"), requests.filter { "/txs/" in it })
        assertEquals(100, stored(B).blockHeight)
        assertEquals(TransactionStatus.INVALID, stored(history.last().txid).status)
        assertEquals(BalanceInfo(spendable = 80, unconfirmed = 0, locked = 0), lastBalance())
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

        assertEquals(TransactionStatus.INVALID, stored(A).status)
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
        assertEquals(listOf(A to "CONFIRMED → RELAYED"), statusChanges())
        assertNull(stored(A).blockHeight)
        assertEquals(BalanceInfo(spendable = 0, unconfirmed = 1_000, locked = 0), lastBalance())
    }

    @Test
    fun aFailureWhileTheReorgIsHandledIsRepairedByTheNextPoll() = runTest {
        startSynced(Payment(A, 1_000, 100))

        forkHeight = 100
        payments = listOf(Payment(A, 1_000, null))
        isRefused = { it.startsWith("/address/") }
        onePoll()
        assertEquals("old100", storage.blockInfoStorage.getLastBlockInfo()?.hash, "the reorg stays detectable")

        isRefused = { false }
        onePoll()
        assertEquals(TransactionStatus.RELAYED, stored(A).status)
        assertEquals(BalanceInfo(spendable = 0, unconfirmed = 1_000, locked = 0), lastBalance())
    }

    @Test
    fun aPollWithoutANewBlockFindsTheCoinsOfAnAddressThatFailed() = runTest {
        startSynced(Payment(A, 1_000, 90))

        tipHeight = 101
        payments = listOf(Payment(A, 1_000, 90), Payment(B, 500, 101))
        isRefused = { it.startsWith("/address/$address") }
        onePoll()
        assertEquals(1, assertIs<SyncState.Synced>(manager.syncState.value).failedAddresses)
        assertEquals("old101", storage.blockInfoStorage.getLastBlockInfo()?.hash)
        assertEquals(BalanceInfo(spendable = 1_000, unconfirmed = 0, locked = 0), lastBalance())

        // A server on another chain gives the blocks, so no address is read against them.
        isRefused = { false }
        forkHeight = 101
        isOldServer = { it == "/blocks/tip/hash" }
        requests.clear()
        onePoll()
        assertEquals(listOf("/blocks/tip/hash", "/blocks"), requests)
        assertEquals(1, assertIs<SyncState.Synced>(manager.syncState.value).failedAddresses)

        forkHeight = Int.MAX_VALUE
        isOldServer = { false }
        onePoll()
        assertEquals(0, assertIs<SyncState.Synced>(manager.syncState.value).failedAddresses)
        assertEquals(101, stored(B).blockHeight)
        assertEquals(BalanceInfo(spendable = 1_500, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun aPollReportsTheCoinsOfANewAddressWhenTheOneThatDerivedItFailsAgain() = runTest {
        startSynced()

        // The sync can't see that the first address is used, so it does not derive the third.
        tipHeight = 101
        payments = listOf(
            Payment(A, 1_000, 101),
            Payment(B, 500, 101, to = converter.toAddress(keys.externalKeyAt(2))),
        )
        isRefused = { it.startsWith("/address/$address") }
        onePoll()
        assertEquals("1 of 4 addresses failed to sync", syncWarning())

        // The poll can probe the first address, which derives the third, but not read its coins.
        isRefused = { it.startsWith("/address/$address/") }
        events.clear()
        onePoll()
        assertEquals(101, stored(B).blockHeight)
        assertEquals(BalanceInfo(spendable = 500, unconfirmed = 0, locked = 0), lastBalance())
        assertEquals("1 of 7 addresses failed to sync", syncWarning())

        // The next poll reads nothing new, so it reports nothing.
        events.clear()
        onePoll()
        assertEquals(emptyList(), events)

        isRefused = { false }
        onePoll()
        assertEquals(0, assertIs<SyncState.Synced>(manager.syncState.value).failedAddresses)
        assertEquals(BalanceInfo(spendable = 1_500, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun aPollThatReadsNoAddressStillReportsACoinThatItCorrects() = runTest {
        startSynced(Payment(A, 1_000, 90))
        val second = converter.toAddress(keys.externalKeyAt(1))
        tipHeight = 101
        isRefused = { it.startsWith("/address/$second") }
        onePoll()
        val partial = assertIs<SyncState.Synced>(manager.syncState.value)
        assertEquals(1, partial.failedAddresses)

        // As when a sync ended after it found the transaction invalid, but before it deleted the coin.
        storage.transactionStorage.updateStatus(A, TransactionStatus.INVALID)
        events.clear()
        onePoll()
        assertEquals(BalanceInfo(spendable = 0, unconfirmed = 0, locked = 0), lastBalance())
        assertEquals<SyncState>(partial, manager.syncState.value)
    }

    /** One poll reads the address that failed, but the storage call [broken] fails after that read. */
    private suspend fun TestScope.pollWhoseStorageFailsAfterTheRead(broken: String) {
        startSynced()
        tipHeight = 101
        payments = listOf(Payment(A, 1_000, 101))
        isRefused = { it.startsWith("/address/$address") }
        onePoll()
        assertEquals("1 of 4 addresses failed to sync", syncWarning())

        isRefused = { false }
        storage.breaksNext = broken
        events.clear()
        onePoll()
        assertEquals(broken, storage.broken)
        assertEquals(101, stored(A).blockHeight)
        assertTrue(events.none { it is WalletEvent.BalanceUpdated })

        // No address is left to read, so the next poll reports what this one read.
        storage.breaksNext = null
        storage.broken = null
        isRefused = { it.startsWith("/address/") }
        onePoll()
        assertEquals(0, assertIs<SyncState.Synced>(manager.syncState.value).failedAddresses)
        assertEquals(BalanceInfo(spendable = 1_000, unconfirmed = 0, locked = 0), lastBalance())

        // It is reported once.
        events.clear()
        onePoll()
        assertEquals(emptyList(), events)
    }

    @Test
    fun theNextPollReportsWhatAPollReadBeforeTheWarningsFailed() = runTest {
        pollWhoseStorageFailsAfterTheRead("getAllKeys")
    }

    @Test
    fun theNextPollReportsWhatAPollReadBeforeTheCorrectionFailed() = runTest {
        pollWhoseStorageFailsAfterTheRead("getTransactionsByStatus INVALID")
    }

    @Test
    fun theNextPollReportsWhatAPollReadBeforeTheBalanceFailed() = runTest {
        pollWhoseStorageFailsAfterTheRead("getAllUtxos")
    }

    @Test
    fun theNextPollReportsACoinThatWasCorrectedBeforeStorageFailed() = runTest {
        startSynced(Payment(A, 1_000, 90))
        val second = converter.toAddress(keys.externalKeyAt(1))
        tipHeight = 101
        isRefused = { it.startsWith("/address/$second") }
        onePoll()

        // The poll reads nothing and deletes the coin. Then the balance fails.
        storage.transactionStorage.updateStatus(A, TransactionStatus.INVALID)
        storage.breaksNext = "getAllUtxos"
        events.clear()
        onePoll()
        assertEquals("getAllUtxos", storage.broken)
        assertTrue(events.none { it is WalletEvent.BalanceUpdated })

        storage.breaksNext = null
        storage.broken = null
        assertEquals(emptyList(), storage.unspentOutputStorage.getAllUtxos())
        onePoll()
        assertEquals(BalanceInfo(spendable = 0, unconfirmed = 0, locked = 0), lastBalance())
    }

    @Test
    fun aPollThatOnlyDerivesAddressesUpdatesTheWarningAndNotTheSyncTime() = runTest {
        startSynced()
        tipHeight = 101
        payments = listOf(Payment(A, 1_000, 101))
        isRefused = { it.startsWith("/address/$address") }
        onePoll()
        val partial = assertIs<SyncState.Synced>(manager.syncState.value)
        assertEquals("1 of 4 addresses failed to sync", syncWarning())

        // Only the probe of the first address succeeds. It derives a third external address.
        isRefused = { it.startsWith("/address/") && it != "/address/$address" }
        events.clear()
        onePoll()
        val after = assertIs<SyncState.Synced>(manager.syncState.value)
        assertEquals("2 of 5 addresses failed to sync", syncWarning())
        assertEquals(partial.lastSyncTime, after.lastSyncTime)
        assertEquals(listOf<WalletEvent>(WalletEvent.SyncStateChanged(after)), events)

        events.clear()
        onePoll()
        assertEquals(emptyList(), events)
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
        assertEquals(listOf("/blocks/tip/hash", "/blocks"), requests)
        assertEquals("old100", storage.blockInfoStorage.getLastBlockInfo()?.hash)

        // A new block on the same chain reads the counts of the addresses only.
        requests.clear()
        tipHeight = 101
        onePoll()
        assertEquals(listOf("/blocks/tip/hash", "/blocks"), requests.filter { it.startsWith("/block") })
        assertTrue(requests.none { it.startsWith("/tx/") || it.endsWith("/utxo") || it.contains("/txs/") })
        assertEquals("old101", storage.blockInfoStorage.getLastBlockInfo()?.hash)
    }

    private companion object {
        const val POLL_PATH = "/blocks/tip/hash"
        val A = "a".repeat(64)
        val B = "b".repeat(64)
        val C = "c".repeat(64)
        val COIN = "d".repeat(64)
    }
}
