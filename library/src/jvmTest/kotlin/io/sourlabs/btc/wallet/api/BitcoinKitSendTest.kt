package io.sourlabs.btc.wallet.api

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.OutPoint
import fr.acinq.bitcoin.Satoshi
import fr.acinq.bitcoin.Transaction
import fr.acinq.bitcoin.TxId
import fr.acinq.bitcoin.TxIn
import fr.acinq.bitcoin.TxOut
import fr.acinq.bitcoin.psbt.Psbt
import io.sourlabs.btc.wallet.core.SyncConfig
import io.sourlabs.btc.wallet.core.WalletConfig
import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.models.BlockInfo
import io.sourlabs.btc.wallet.models.Network
import io.sourlabs.btc.wallet.models.Purpose
import io.sourlabs.btc.wallet.models.SyncMode
import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.TransactionType
import io.sourlabs.btc.wallet.models.UnspentOutput
import io.sourlabs.btc.wallet.models.WalletEvent
import io.sourlabs.btc.wallet.models.WalletTransaction
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import io.sourlabs.btc.wallet.storage.PublicKeyStorage
import io.sourlabs.btc.wallet.storage.TransactionStorage
import io.sourlabs.btc.wallet.storage.UnspentOutputStorage
import io.sourlabs.btc.wallet.storage.WalletStorage
import io.sourlabs.btc.wallet.transactions.PsbtTestWallet
import io.sourlabs.btc.wallet.transactions.decode
import io.sourlabs.btc.wallet.transactions.descriptorConfig
import io.sourlabs.btc.wallet.transactions.signAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

private const val DESTINATION = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"

/** Drives [BitcoinKit.send] against a local explorer, through the real HTTP client. */
class BitcoinKitSendTest {

    /** Transactions the explorer received, in order. */
    private val posted = CopyOnWriteArrayList<Transaction>()

    /** How the explorer answers `POST /tx`. */
    @Volatile
    private var onBroadcast: (HttpExchange, Transaction) -> Unit = { exchange, tx ->
        exchange.answer(200, tx.txid.toString())
    }

    private val fundingTxId = 1.toString(16).padStart(64, '0')

    /** The address with a coin on the explorer, and what the explorer reports about it. */
    @Volatile
    private var fundedAddress: String? = null
    @Volatile
    private var chainTxCount = 1
    @Volatile
    private var coinIsListed = true

    /** The height of the explorer's newest block. */
    @Volatile
    private var tipHeight = 110

    /** How many coins of 100,000 sats that address has. */
    @Volatile
    private var coinCount = 1

    /** The unconfirmed transactions of the address with a coin, as the explorer lists them. */
    @Volatile
    private var mempoolTxIds: List<String> = emptyList()

    /** An address that the unconfirmed transactions pay to as well, if a test sets it. */
    @Volatile
    private var changeAddress: String? = null

    /** The transactions whose inputs the explorer can tell. It lists others with no inputs. */
    private val explorerTxs = CopyOnWriteArrayList<Transaction>()

    /** How the explorer's login answers a request for an access token. */
    @Volatile
    private var onToken: (HttpExchange) -> Unit = {}

    /** How the explorer answers `/tx/{txid}` for a transaction that it does not list. */
    @Volatile
    private var onUnknownTx: (HttpExchange) -> Unit = { it.answer(404, "Transaction not found") }

    /** Makes the explorer answer 404 to `/blocks`. */
    @Volatile
    private var blocksFail = false

    /** Runs before the explorer answers `/address/{address}`. */
    @Volatile
    private var onAddress: () -> Unit = {}

    /** Runs after the explorer read the coins of an address, before it answers with them. */
    @Volatile
    private var onUtxosRead: () -> Unit = {}

    /** Runs when the wallet reads its coins to select from. */
    @Volatile
    private var onSelect: () -> Unit = {}

    private val executor = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = this@BitcoinKitSendTest.executor
        createContext("/") { exchange ->
            val path = exchange.requestURI.path
            when {
                exchange.requestMethod == "POST" && path == "/tx" -> {
                    val tx = Transaction.read(exchange.requestBody.readBytes().decodeToString())
                    posted += tx
                    onBroadcast(exchange, tx)
                }
                path == "/blocks/tip/hash" -> exchange.answer(200, "tip")
                path == "/blocks" && !blocksFail -> exchange.answer(
                    200,
                    """[{"id":"tip","height":$tipHeight,"version":1,"timestamp":${Clock.System.now().epochSeconds},""" +
                        """"tx_count":1,"size":1,"weight":1,"merkle_root":"m","mediantime":0,"nonce":0,"bits":0}]"""
                )
                path.endsWith("/utxo") -> {
                    val coins = if (coinIsListed) {
                        (0 until coinCount).joinToString(",", "[", "]") {
                            """{"txid":"$fundingTxId","vout":$it,"value":100000,"status":{"confirmed":true,"block_height":100}}"""
                        }
                    } else {
                        "[]"
                    }
                    onUtxosRead()
                    exchange.answer(200, coins)
                }
                path == "/token" -> onToken(exchange)
                path.endsWith("/txs/chain") -> exchange.answer(200, "[]")
                path.endsWith("/txs/mempool") ->
                    exchange.answer(200, mempoolTxIds.joinToString(",", "[", "]") { unconfirmed(it) })
                path.removePrefix("/tx/") in mempoolTxIds -> exchange.answer(200, unconfirmed(path.removePrefix("/tx/")))
                path.startsWith("/tx/") -> onUnknownTx(exchange)
                path.startsWith("/address/") -> {
                    onAddress()
                    val address = path.removePrefix("/address/")
                    val isFunded = address == fundedAddress
                    fun stats(count: Int) =
                        """{"funded_txo_count":0,"funded_txo_sum":0,"spent_txo_count":0,"spent_txo_sum":0,"tx_count":$count}"""
                    val chain = stats(if (isFunded) chainTxCount else 0)
                    val mempool = stats(if (isFunded || address == changeAddress) mempoolTxIds.size else 0)
                    exchange.answer(200, """{"address":"$address","chain_stats":$chain,"mempool_stats":$mempool}""")
                }
                else -> exchange.answer(404, "not found")
            }
        }
        start()
    }

    private val storage = object : WalletStorage {
        private val inner = InMemoryWalletStorage()
        override val publicKeyStorage = object : PublicKeyStorage by inner.publicKeyStorage {
            override suspend fun updateSyncState(
                path: String,
                chainTxCount: Int,
                mempoolTxCount: Int,
                chainTipTxid: String?
            ) {
                check(!markFails) { "database is locked" }
                inner.publicKeyStorage.updateSyncState(path, chainTxCount, mempoolTxCount, chainTipTxid)
            }

            override suspend fun markAsUnused(path: String) {
                // As a database driver does, which suspends.
                currentCoroutineContext().ensureActive()
                inner.publicKeyStorage.markAsUnused(path)
            }
        }
        override val transactionStorage = object : TransactionStorage by inner.transactionStorage {
            override suspend fun getTransactions(type: TransactionType?, limit: Int?, offset: Int): List<WalletTransaction> {
                historyReads++
                return inner.transactionStorage.getTransactions(type, limit, offset)
            }

            override suspend fun deleteTransaction(txId: String) {
                inner.transactionStorage.deleteTransaction(txId)
                onDeleted()
            }
        }
        override val blockInfoStorage = inner.blockInfoStorage
        override val unspentOutputStorage = object : UnspentOutputStorage by inner.unspentOutputStorage {
            override suspend fun getAllUtxos(): List<UnspentOutput> {
                onSelect()
                return inner.unspentOutputStorage.getAllUtxos()
            }

            override suspend fun updateSpendability(id: String, isSpendable: Boolean) {
                check(!isSpendable || !unlockFails) { "database is locked" }
                inner.unspentOutputStorage.updateSpendability(id, isSpendable)
            }
        }
    }

    /** How often the whole transaction history was read. */
    @Volatile
    private var historyReads = 0

    /** Runs after the storage deleted a transaction. */
    @Volatile
    private var onDeleted: () -> Unit = {}

    /** Makes the storage fail when a send unlocks its coins. */
    @Volatile
    private var unlockFails = false

    /** Makes the storage fail when the sync state of an address changes. */
    @Volatile
    private var markFails = false

    private val baseUrl = "http://127.0.0.1:${server.address.port}"
    private val syncConfig = SyncConfig.CustomApi(baseUrl, pollingIntervalMs = 3_600_000)
    private val kit = kit(syncConfig)

    private fun kit(syncConfig: SyncConfig) = BitcoinKit.builder(
        WalletConfig.FromMnemonic(
            mnemonic = List(11) { "abandon" } + "about",
            purpose = Purpose.BIP84,
            network = Network.MAINNET,
        )
    )
        .syncConfig(syncConfig)
        .storage(storage)
        .build()

    @AfterTest
    fun tearDown() {
        runBlocking { kit.stop() }
        server.stop(0)
        executor.shutdownNow()
    }

    private fun unconfirmed(txId: String): String {
        val inputs = explorerTxs.find { it.txid.toString() == txId }?.txIn.orEmpty()
            .joinToString(",", "[", "]") {
                """{"txid":"${it.outPoint.txid}","vout":${it.outPoint.index},""" +
                    """"prevout":{"scriptpubkey":"","scriptpubkey_address":"$fundedAddress","value":100000}}"""
            }
        return """{"txid":"$txId","version":2,"locktime":0,"vin":$inputs,"vout":[],"size":1,"weight":4,"fee":1,""" +
            """"status":{"confirmed":false}}"""
    }

    private fun HttpExchange.answer(status: Int, body: String) {
        val bytes = body.encodeToByteArray()
        responseHeaders.add("Content-Type", if (status == 200 && body.first() in "[{") "application/json" else "text/plain")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(60_000) { block() }
    }

    /** Start the kit with [coins] confirmed coins of 100,000 sats, on one address each. */
    private suspend fun startWith(coins: Int) {
        storage.blockInfoStorage.saveBlockInfo(BlockInfo(height = 110, hash = "tip", timestamp = Clock.System.now().epochSeconds))
        kit.start(SyncMode.IncrementalOnly)
        val keys = storage.publicKeyStorage.getKeys(isExternal = true).sortedBy { it.index }.take(coins)
        storage.unspentOutputStorage.saveUtxos(keys.mapIndexed { i, key ->
            UnspentOutput(
                transactionHash = ByteVector32.fromValidHex((i + 1).toString(16).padStart(64, '0')),
                outputIndex = 0,
                value = 100_000,
                scriptPubKey = byteArrayOf(0x00, 0x14) + key.publicKeyHash,
                scriptType = key.scriptType,
                publicKeyPath = key.path,
                blockHeight = 100,
            )
        })
    }

    private suspend fun send() = kit.send(DESTINATION, amount = 30_000, feeRate = 1)

    private fun rejectWith(status: Int, body: String) {
        onBroadcast = { exchange, _ -> exchange.answer(status, body) }
    }

    private suspend fun assertRecorded(tx: Transaction) {
        assertEquals(emptyList(), kit.getSpendableOutputs().map { it.id }, "spent coins are not spendable")
        assertEquals(TransactionStatus.PENDING, assertNotNull(kit.getTransaction(tx.txid.toString())).status)
        assertEquals(1, storage.publicKeyStorage.getKeys(isExternal = false).count { it.isUsed }, "change key used")
    }

    @Test
    fun anAcceptedSendIsRecorded() = test {
        startWith(coins = 1)

        val txId = send().getOrThrow()

        assertEquals(posted.single().txid.toString(), txId)
        assertRecorded(posted.single())
        assertEquals(emptyList(), kit.getUnspentOutputs())
        assertEquals(110, posted.single().lockTime, "the tip height")
    }

    /** The wallet synced to height 110 before, and the explorer's node is only at 108 now. */
    @Test
    fun anExplorerBehindTheStoredTipAcceptsASend() = test {
        storage.blockInfoStorage.saveBlockInfo(
            BlockInfo(height = 110, hash = "higher", timestamp = Clock.System.now().epochSeconds)
        )
        tipHeight = 108
        onBroadcast = { exchange, tx ->
            // The rule of a node: its next block must be above the lock time.
            if (tx.lockTime < tipHeight + 1) exchange.answer(200, tx.txid.toString())
            else exchange.answer(400, """sendrawtransaction RPC error: {"code":-26,"message":"non-final"}""")
        }
        startWithSyncedCoin()

        send().getOrThrow()

        assertEquals(108, posted.single().lockTime)
        assertEquals(110, kit.getLastBlockInfo()?.height, "the higher tip stays stored")
    }

    @Test
    fun aRejectedSendChangesNothing() = test {
        startWith(coins = 1)
        val coins = kit.getUnspentOutputs()
        val balance = kit.getBalance()
        rejectWith(400, """sendrawtransaction RPC error: {"code":-26,"message":"min relay fee not met"}""")

        assertTrue(send().isFailure)

        assertEquals(1, posted.size)
        assertEquals(coins, kit.getUnspentOutputs())
        assertEquals(balance, kit.getBalance())
        assertEquals(emptyList(), kit.transactions())
        assertEquals(emptyList(), storage.publicKeyStorage.getAllKeys().filter { it.isUsed })
    }

    @Test
    fun aRetryAfterARejectionSpendsTheSameCoins() = test {
        startWith(coins = 2)
        rejectWith(400, """sendrawtransaction RPC error: {"code":-26,"message":"min relay fee not met"}""")
        assertTrue(send().isFailure)

        send()

        val (first, retry) = posted.map { tx -> tx.txIn.map { it.outPoint } }
        assertEquals(first, retry)
    }

    @Test
    fun aSendOnAStoppedKitChangesNothing() = test {
        startWith(coins = 1)
        kit.stop()

        assertTrue(send().isFailure)

        assertEquals(1, kit.getUnspentOutputs().size)
        assertEquals(emptyList(), kit.transactions())
    }

    @Test
    fun aGatewayTimeoutKeepsTheRecord() = test {
        startWith(coins = 1)
        rejectWith(504, "gateway timeout")

        assertTrue(send().isFailure)

        assertRecorded(posted.single())
    }

    @Test
    fun aDroppedConnectionKeepsTheRecord() = test {
        startWith(coins = 1)
        onBroadcast = { exchange, _ -> exchange.close() }

        assertTrue(send().isFailure)

        // The HTTP client may post again by itself, but always the same transaction.
        assertRecorded(posted.distinct().single())
    }

    @Test
    fun aRejectionBecauseTheNetworkHasItAlreadyIsASuccess() = test {
        startWith(coins = 1)
        rejectWith(400, """sendrawtransaction RPC error: {"code":-27,"message":"Transaction already in block chain"}""")

        val txId = send().getOrThrow()

        assertEquals(posted.single().txid.toString(), txId)
        assertRecorded(posted.single())
    }

    @Test
    fun aSendCancelledDuringTheBroadcastKeepsTheRecord() = test {
        startWith(coins = 1)
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onBroadcast = { exchange, tx ->
            arrived.complete(Unit)
            release.await()
            exchange.answer(200, tx.txid.toString())
        }

        val sending = launch(Dispatchers.Default) { send() }
        arrived.await()
        sending.cancel()
        sending.join()
        release.countDown()

        assertRecorded(posted.single())
    }

    @Test
    fun aTransactionCreatedDuringABroadcastTakesOtherCoins() = test {
        startWith(coins = 2)
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onBroadcast = { exchange, tx ->
            arrived.complete(Unit)
            release.await()
            exchange.answer(200, tx.txid.toString())
        }

        val sending = async(Dispatchers.Default) { send() }
        arrived.await()
        val creating = async(Dispatchers.Default) { kit.createTransaction(DESTINATION, amount = 30_000, feeRate = 1) }
        // While the outcome is open, the coins are neither free nor spent.
        assertNull(withTimeoutOrNull(300) { creating.await() })
        release.countDown()
        sending.await().getOrThrow()

        val sent = posted.single()
        val created = creating.await().transaction
        assertTrue(sent.txIn.map { it.outPoint }.intersect(created.txIn.map { it.outPoint }.toSet()).isEmpty())
        val sharedScripts = sent.txOut.map { it.publicKeyScript }.intersect(created.txOut.map { it.publicKeyScript }.toSet())
        assertEquals(1, sharedScripts.size, "only the destination is shared, not the change address")
    }

    /** Start the kit with a full sync, which finds [coinCount] coins of 100,000 sats. */
    private suspend fun startWithSyncedCoin() {
        fundedAddress = kit.firstReceiveAddress()
        kit.start()
        assertEquals(100_000L * coinCount, kit.getBalance().spendable)
    }

    /** Make the next full sync read the coins of the funded address, as after one that was stopped halfway. */
    private suspend fun markUnread() {
        val path = storage.publicKeyStorage.getKeys(isExternal = true).single { it.index == 0 }.path
        storage.publicKeyStorage.updateSyncState(path, chainTxCount = -1, mempoolTxCount = 0, chainTipTxid = null)
    }

    private suspend fun sendAll() = kit.send(DESTINATION, amount = 100_000, feeRate = 10, subtractFeeFromAmount = true)

    @Test
    fun aFullSyncBringsBackTheCoinsOfASendThatNeverArrived() = test {
        startWithSyncedCoin()
        rejectWith(504, "gateway timeout")
        assertTrue(send().isFailure)
        assertEquals(0, kit.getBalance().spendable)

        // The explorer never saw the transaction, so its counts for the address are the same.
        kit.refresh()

        assertEquals(100_000, kit.getBalance().spendable)
    }

    @Test
    fun anAcceptedRetryOfTheSameTransactionRemovesTheCoinsAgain() = test {
        startWithSyncedCoin()
        rejectWith(504, "gateway timeout")
        assertTrue(sendAll().isFailure)
        kit.refresh()
        assertEquals(100_000, kit.getBalance().spendable)

        onBroadcast = { exchange, tx -> exchange.answer(200, tx.txid.toString()) }
        sendAll().getOrThrow()

        assertEquals(1, posted.distinctBy { it.txid }.size, "without change, the retry is the same transaction")
        assertEquals(emptyList(), kit.getUnspentOutputs())
    }

    @Test
    fun aFullSyncOnALaggingExplorerDoesNotBringBackSpentCoins() = test {
        startWithSyncedCoin()
        send().getOrThrow()

        kit.refresh()

        assertEquals(emptyList(), kit.getUnspentOutputs())
    }

    @Test
    fun aFullSyncKeepsTheCoinsOfACreatedTransactionReserved() = test {
        startWithSyncedCoin()
        kit.createTransaction(DESTINATION, amount = 30_000, feeRate = 1)

        kit.refresh()

        assertEquals(emptyList(), kit.getUnspentOutputs())

        markUnread()
        kit.refresh()

        assertEquals(emptyList(), kit.getUnspentOutputs(), "also when the sync reads the address again")
    }

    @Test
    fun aFullSyncFreesOnlyTheCoinsOfTheUnclearSendOnAnAddress() = test {
        coinCount = 2
        startWithSyncedCoin()
        rejectWith(504, "gateway timeout")
        assertTrue(send().isFailure)
        kit.createTransaction(DESTINATION, amount = 30_000, feeRate = 1)
        assertEquals(0, kit.getBalance().spendable)

        kit.refresh()

        val sent = posted.single().txIn.single().outPoint
        assertEquals(listOf("${sent.txid}:${sent.index}"), kit.getUnspentOutputs().map { it.id })
        assertEquals(100_000, kit.getBalance().spendable)
    }

    @Test
    fun coinsSpentDuringAFullSyncStaySpentIfTheExplorerStillListsThem() = test {
        startWithSyncedCoin()
        chainTxCount = 2 // New activity, so the sync reads the coins.
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onUtxosRead = {
            arrived.complete(Unit)
            release.await()
        }
        val syncing = async(Dispatchers.Default) { kit.refresh() }
        arrived.await()
        kit.createTransaction(DESTINATION, amount = 30_000, feeRate = 1)
        release.countDown()
        syncing.await()

        assertEquals(emptyList(), kit.getUnspentOutputs())
    }

    @Test
    fun aSpentCoinComesBackOnlyAfterTheExplorerKnewTheSpendAndDroppedIt() = test {
        startWithSyncedCoin()
        val txId = send().getOrThrow()

        // The address has another unconfirmed transaction, so each sync reads the coins.
        mempoolTxIds = listOf("f".repeat(64))
        kit.refresh()
        assertEquals(emptyList(), kit.getUnspentOutputs(), "the explorer lags behind")

        mempoolTxIds = listOf(txId)
        coinIsListed = false
        kit.refresh()
        assertEquals(emptyList(), kit.getUnspentOutputs())
        assertEquals(TransactionStatus.RELAYED, kit.getTransaction(txId)?.status)

        mempoolTxIds = emptyList()
        coinIsListed = true
        kit.refresh()
        assertEquals(100_000, kit.getBalance().spendable, "the network dropped the transaction")
    }

    /** Leave the pending entry of a send that never arrived, with its coin freed by a full sync. */
    private suspend fun leaveAPendingEntry(pay: suspend () -> Result<String> = { send() }): String {
        startWithSyncedCoin()
        rejectWith(504, "gateway timeout")
        assertTrue(pay().isFailure)
        kit.refresh()
        assertEquals(100_000, kit.getBalance().spendable)
        onBroadcast = { exchange, tx -> exchange.answer(200, tx.txid.toString()) }
        return posted.single().txid.toString()
    }

    /** Let the explorer know [tx], then drop it, with a full sync after each. */
    private suspend fun relayAndDrop(tx: Transaction) {
        explorerTxs += tx
        mempoolTxIds = listOf(tx.txid.toString())
        coinIsListed = false
        kit.refresh()
        assertEquals(TransactionStatus.RELAYED, kit.getTransaction(tx.txid.toString())?.status)
        assertEquals(emptyList(), kit.getUnspentOutputs())

        mempoolTxIds = emptyList()
        coinIsListed = true
        kit.refresh()
    }

    @Test
    fun theEntryOfASendThatNeverArrivedDoesNotHoldACoinThatALaterSendSpent() = test {
        val lost = leaveAPendingEntry()
        // Another amount, so that it is another transaction.
        val paid = kit.send(DESTINATION, amount = 40_000, feeRate = 1).getOrThrow()
        assertEquals(TransactionStatus.INVALID, kit.getTransaction(lost)?.status)

        kit.refresh()
        assertEquals(emptyList(), kit.getUnspentOutputs(), "the explorer lags behind")
        relayAndDrop(posted.single { it.txid.toString() == paid })

        assertEquals(100_000, kit.getBalance().spendable, "the network dropped the later send")
    }

    @Test
    fun aFullSyncInvalidatesTheEntryThatAKnownTransactionConflictsWith() = test {
        val lost = leaveAPendingEntry()
        val created = kit.createTransaction(DESTINATION, amount = 40_000, feeRate = 1).transaction
        assertEquals(TransactionStatus.PENDING, kit.getTransaction(lost)?.status, "nothing was broadcast yet")

        relayAndDrop(created)

        assertEquals(TransactionStatus.INVALID, kit.getTransaction(lost)?.status)
        assertEquals(100_000, kit.getBalance().spendable)
    }

    @Test
    fun aPollInvalidatesTheEntryThatAKnownTransactionConflictsWith() = test {
        val lost = leaveAPendingEntry()
        val created = kit.createTransaction(DESTINATION, amount = 40_000, feeRate = 1).transaction
        val polling = kit(SyncConfig.CustomApi(baseUrl, pollingIntervalMs = 50))
        val change = async(start = CoroutineStart.UNDISPATCHED) {
            polling.events.filterIsInstance<WalletEvent.TransactionStatusChanged>().first { it.txId == lost }
        }

        explorerTxs += created
        mempoolTxIds = listOf(created.txid.toString())
        polling.start(SyncMode.IncrementalOnly)

        assertEquals(
            WalletEvent.TransactionStatusChanged(lost, TransactionStatus.PENDING, TransactionStatus.INVALID),
            change.await()
        )
        polling.stop()
    }

    @Test
    fun anInvalidatedTransactionThatArrivesAfterAllIsRelayed() = test {
        val lost = leaveAPendingEntry()
        kit.send(DESTINATION, amount = 40_000, feeRate = 1).getOrThrow()

        relayAndDrop(posted.first { it.txid.toString() == lost })
    }

    @Test
    fun aRetryOfAnInvalidatedTransactionIsPendingUnlessItIsRejected() = test {
        // Without change, which has a random position, the retry is the same transaction.
        val lost = leaveAPendingEntry { sendAll() }
        val paid = kit.send(DESTINATION, amount = 40_000, feeRate = 1).getOrThrow()
        relayAndDrop(posted.single { it.txid.toString() == paid })

        rejectWith(400, """sendrawtransaction RPC error: {"code":-26,"message":"min relay fee not met"}""")
        assertTrue(sendAll().isFailure)
        assertEquals(lost, posted.last().txid.toString())
        assertEquals(TransactionStatus.INVALID, kit.getTransaction(lost)?.status)

        onBroadcast = { exchange, tx -> exchange.answer(200, tx.txid.toString()) }
        assertEquals(lost, sendAll().getOrThrow())
        assertEquals(TransactionStatus.PENDING, kit.getTransaction(lost)?.status)
        kit.refresh()
        assertEquals(emptyList(), kit.getUnspentOutputs(), "the explorer lags behind")
    }

    @Test
    fun aPollSeesThatTheExplorerKnowsAPendingTransaction() = test {
        startWith(coins = 1)
        val txId = send().getOrThrow()
        val polling = kit(SyncConfig.CustomApi(baseUrl, pollingIntervalMs = 50))
        val change = async(start = CoroutineStart.UNDISPATCHED) {
            polling.events.filterIsInstance<WalletEvent.TransactionStatusChanged>().first()
        }

        mempoolTxIds = listOf(txId)
        polling.start(SyncMode.IncrementalOnly)

        assertEquals(
            WalletEvent.TransactionStatusChanged(txId, TransactionStatus.PENDING, TransactionStatus.RELAYED),
            change.await()
        )
        assertEquals(TransactionStatus.RELAYED, kit.getTransaction(txId)?.status)
        polling.stop()
    }

    @Test
    fun anAcceptedRetryOfASignedTransactionKeepsTheCoinsSpent() = test {
        // Taproot, so that the PSBT needs no parent transaction from the explorer.
        val watchOnly = BitcoinKit.builder(descriptorConfig(Purpose.BIP86)).syncConfig(syncConfig).build()
        fundedAddress = watchOnly.firstReceiveAddress()
        watchOnly.start()
        val draft = watchOnly.buildPsbt(DESTINATION, amount = 30_000, feeRate = 1)
        val signed = watchOnly.finalizeSigned(draft, Psbt.write(decode(draft).signAll()).toByteArray())
        rejectWith(504, "gateway timeout")
        assertTrue(watchOnly.broadcastSigned(signed).isFailure)
        onBroadcast = { exchange, tx -> exchange.answer(200, tx.txid.toString()) }
        watchOnly.broadcastSigned(signed).getOrThrow()

        watchOnly.refresh()

        assertEquals(emptyList(), watchOnly.getUnspentOutputs())
        watchOnly.stop()
    }

    @Test
    fun aFullSyncFreesTheCoinsOfARejectedSendThatTheStorageDidNotUnlock() = test {
        startWithSyncedCoin()
        rejectWith(400, """sendrawtransaction RPC error: {"code":-26,"message":"min relay fee not met"}""")
        unlockFails = true

        assertTrue(send().isFailure)

        assertEquals(emptyList(), kit.transactions(), "the entry is removed all the same")
        assertEquals(0, kit.getBalance().spendable)
        kit.refresh()
        assertEquals(100_000, kit.getBalance().spendable)
    }

    @Test
    fun aSendChangesNothingWhenTheExplorersTokenCannotBeRenewed() = test {
        val auth = SyncConfig.BlockStream.Auth("id", "secret", tokenUrl = "$baseUrl/token")
        val withLogin = kit(SyncConfig.BlockStream(baseUrl, pollingIntervalMs = 3_600_000, auth = auth))
        startWith(coins = 1)
        withLogin.start(SyncMode.IncrementalOnly)
        var tokens = 0
        onToken = { exchange ->
            if (tokens++ == 0) exchange.answer(200, """{"access_token":"t"}""") else exchange.answer(503, "down")
        }
        rejectWith(401, "token expired")

        val result = withLogin.send(DESTINATION, amount = 30_000, feeRate = 1)
        withLogin.stop()

        assertTrue(result.isFailure)
        assertEquals(1, posted.size)
        assertEquals(2, tokens)
        assertEquals(1, kit.getSpendableOutputs().size)
        assertEquals(emptyList(), kit.transactions())
    }

    @Test
    fun aSendThatEndsDuringAFullSyncIsStillReconciled() = test {
        startWithSyncedCoin()
        rejectWith(504, "gateway timeout")
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onAddress = {
            arrived.complete(Unit)
            release.await()
        }
        val syncing = async(Dispatchers.Default) { kit.refresh() }
        arrived.await()
        assertTrue(send().isFailure)
        release.countDown()
        syncing.await()

        kit.refresh()

        assertEquals(100_000, kit.getBalance().spendable)
    }

    @Test
    fun coinsThatAFullSyncReadBeforeTheyWereSpentStaySpent() = test {
        startWithSyncedCoin()
        chainTxCount = 2 // New activity, so the sync reads the coins.
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onUtxosRead = {
            arrived.complete(Unit)
            release.await()
        }
        val syncing = async(Dispatchers.Default) { kit.refresh() }
        arrived.await()
        send().getOrThrow()
        coinIsListed = false
        release.countDown()
        syncing.await()

        assertEquals(emptyList(), kit.getUnspentOutputs())
    }

    /** Create a transaction from a synced coin, which stays reserved for it, and return its ID. */
    private suspend fun createFromSyncedCoin(): String {
        startWithSyncedCoin()
        return kit.createTransaction(DESTINATION, amount = 30_000, feeRate = 1).txId
    }

    @Test
    fun aRemovedTransactionThatWasNeverBroadcastGivesItsCoinsBack() = test {
        val txId = createFromSyncedCoin()
        // With a history cursor, the sync has no other reason to read the coins again.
        val path = storage.publicKeyStorage.getKeys(isExternal = true).single { it.index == 0 }.path
        storage.publicKeyStorage.updateSyncState(path, chainTxCount = 1, mempoolTxCount = 0, chainTipTxid = fundingTxId)
        kit.refresh()
        assertEquals(emptyList(), kit.getUnspentOutputs(), "reserved")

        kit.removePendingTransaction(txId)

        assertEquals(emptyList(), kit.transactions())
        kit.refresh()
        assertEquals(100_000, kit.getBalance().spendable)
        send().getOrThrow()
    }

    @Test
    fun aRemovedSendThatNeverArrivedGivesItsCoinsBack() = test {
        startWithSyncedCoin()
        rejectWith(504, "gateway timeout")
        assertTrue(send().isFailure)

        kit.removePendingTransaction(posted.single().txid.toString())

        assertEquals(emptyList(), kit.transactions())
        kit.refresh()
        assertEquals(100_000, kit.getBalance().spendable)
    }

    @Test
    fun aRemovalKeepsTheCoinOfAnotherPendingTransactionReserved() = test {
        coinCount = 2
        val removed = createFromSyncedCoin()
        val kept = kit.createTransaction(DESTINATION, amount = 30_000, feeRate = 1)

        kit.removePendingTransaction(removed)
        kit.refresh()

        assertEquals(listOf(kept.txId), kit.transactions().map { it.txId })
        val reserved = kept.transaction.txIn.single().outPoint
        assertEquals(1 - reserved.index.toInt(), kit.getUnspentOutputs().single().outputIndex)
    }

    @Test
    fun aTransactionThatTheExplorerKnowsIsNotRemoved() = test {
        val txId = createFromSyncedCoin()
        mempoolTxIds = listOf(txId)

        assertFailsWith<TransactionRemovalException.KnownToExplorer> { kit.removePendingTransaction(txId) }

        assertEquals(TransactionStatus.PENDING, kit.getTransaction(txId)?.status)
    }

    @Test
    fun aTransactionIsNotRemovedWhenTheExplorerCannotBeAsked() = test {
        val txId = createFromSyncedCoin()
        for (status in listOf(400, 429, 503)) {
            onUnknownTx = { it.answer(status, "no answer") }
            assertFailsWith<TransactionRemovalException.ExplorerUnavailable>("$status") {
                kit.removePendingTransaction(txId)
            }
        }
        kit.refresh()
        assertEquals(emptyList(), kit.getUnspentOutputs(), "still reserved")

        kit.stop()
        assertFailsWith<TransactionRemovalException.ExplorerUnavailable> { kit.removePendingTransaction(txId) }

        assertEquals(TransactionStatus.PENDING, kit.getTransaction(txId)?.status)
    }

    @Test
    fun onlyAPendingTransactionIsRemoved() = test {
        val txId = createFromSyncedCoin()
        storage.transactionStorage.updateConfirmation(txId, blockHeight = 105, timestamp = 1)

        // The explorer answers 404, but the wallet already saw the transaction in a block.
        val confirmed = assertFailsWith<TransactionRemovalException.NotPending> { kit.removePendingTransaction(txId) }
        val unknown = assertFailsWith<TransactionRemovalException.NotPending> {
            kit.removePendingTransaction("a".repeat(64))
        }

        assertEquals(TransactionStatus.CONFIRMED, confirmed.status)
        assertNull(unknown.status)
        assertEquals(TransactionStatus.CONFIRMED, kit.getTransaction(txId)?.status)
    }

    @Test
    fun aTransactionThatASyncFindsDuringTheRemovalIsNotRemoved() = test {
        val txId = createFromSyncedCoin()
        onUnknownTx = { exchange ->
            runBlocking { storage.transactionStorage.updateStatus(txId, TransactionStatus.RELAYED) }
            exchange.answer(404, "Transaction not found")
        }

        val refusal = assertFailsWith<TransactionRemovalException.NotPending> { kit.removePendingTransaction(txId) }

        assertEquals(TransactionStatus.RELAYED, refusal.status)
        assertEquals(TransactionStatus.RELAYED, kit.getTransaction(txId)?.status)
    }

    @Test
    fun aRemovalThatStopInterruptsIsRefused() = test {
        val txId = createFromSyncedCoin()
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onUnknownTx = { exchange ->
            arrived.complete(Unit)
            release.await()
            exchange.answer(503, "stopped")
        }

        val removing = async(Dispatchers.Default) { runCatching { kit.removePendingTransaction(txId) } }
        arrived.await()
        kit.stop()
        release.countDown()

        val refusal = removing.await().exceptionOrNull()
        assertTrue(refusal is TransactionRemovalException.ExplorerUnavailable, "$refusal")
        assertEquals(TransactionStatus.PENDING, kit.getTransaction(txId)?.status)
    }

    @Test
    fun aCoinThatTwoPendingTransactionsSpendComesBackAfterBothAreRemoved() = test {
        val lost = leaveAPendingEntry()
        val created = kit.createTransaction(DESTINATION, amount = 40_000, feeRate = 1).txId

        kit.removePendingTransaction(created)
        kit.refresh()
        assertEquals(emptyList(), kit.getUnspentOutputs(), "the other one still reserves it")

        kit.removePendingTransaction(lost)
        kit.refresh()
        assertEquals(100_000, kit.getBalance().spendable)
    }

    /** Remove the transaction that [broadcast] posts while its broadcast runs, and return how that ends. */
    private suspend fun CoroutineScope.removeDuring(broadcast: suspend () -> Result<String>): Throwable? {
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onBroadcast = { exchange, tx ->
            arrived.complete(Unit)
            release.await()
            mempoolTxIds = listOf(tx.txid.toString())
            exchange.answer(200, tx.txid.toString())
        }
        val sending = async(Dispatchers.Default) { broadcast() }
        arrived.await()
        val txId = posted.single().txid.toString()
        val removing = async(Dispatchers.Default) { runCatching { kit.removePendingTransaction(txId) } }
        assertNull(withTimeoutOrNull(300) { removing.await() }, "the removal waits")
        release.countDown()
        sending.await().getOrThrow()
        return removing.await().exceptionOrNull()
    }

    @Test
    fun aRemovalWaitsForASendThatIsRunning() = test {
        startWithSyncedCoin()

        val refusal = removeDuring { send() }

        assertTrue(refusal is TransactionRemovalException.KnownToExplorer, "$refusal")
        assertEquals(1, kit.transactions().size)
    }

    @Test
    fun aRemovalWaitsForABroadcastOfACreatedTransaction() = test {
        startWithSyncedCoin()
        val created = kit.createTransaction(DESTINATION, amount = 30_000, feeRate = 1)

        val refusal = removeDuring { kit.broadcastTransaction(ByteVector(created.rawTx).toHex()) }

        assertTrue(refusal is TransactionRemovalException.KnownToExplorer, "$refusal")
        assertEquals(1, kit.transactions().size)
    }

    @Test
    fun aTransactionThatAPollFindsDuringTheRemovalComesBack() = test {
        val txId = createFromSyncedCoin()
        val polling = kit(SyncConfig.CustomApi(baseUrl, pollingIntervalMs = 50))
        val pollAsked = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        // The server that answers the poll knows the transaction, and the next one does not.
        onUnknownTx = { exchange ->
            if (pollAsked.complete(Unit)) {
                release.await()
                exchange.answer(200, unconfirmed(txId))
            } else {
                exchange.answer(404, "Transaction not found")
            }
        }
        val change = async(start = CoroutineStart.UNDISPATCHED) {
            polling.events.filterIsInstance<WalletEvent.TransactionStatusChanged>().first()
        }
        polling.start(SyncMode.IncrementalOnly)
        pollAsked.await()

        polling.removePendingTransaction(txId)
        assertEquals(emptyList(), kit.transactions())
        assertEquals(emptyList(), usedChangeIndexes())
        release.countDown()

        change.await()
        assertEquals(TransactionStatus.RELAYED, kit.getTransaction(txId)?.status)
        assertEquals(listOf(0), usedChangeIndexes(), "the next send must not pay to its change address")
        polling.stop()
    }

    @Test
    fun aRemovalDoesNotFreeAChangeAddressThatARunningSyncSawInUse() = test {
        startWithSyncedCoin()
        rejectWith(504, "gateway timeout")
        assertTrue(send().isFailure)
        val txId = posted.single().txid.toString()
        val changeKey = storage.publicKeyStorage.getKeys(isExternal = false).single { it.isUsed }
        changeAddress = AddressConverter(Network.MAINNET).toAddress(changeKey)
        explorerTxs += posted.single()
        mempoolTxIds = listOf(txId)
        coinIsListed = false
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onUtxosRead = {
            arrived.complete(Unit)
            release.await()
        }
        // Holds the sync after its first look at each address, before it stores what it saw.
        val syncing = async(Dispatchers.Default) { kit.refresh() }
        arrived.await()

        // The server that answers the removal lags behind.
        mempoolTxIds = emptyList()
        kit.removePendingTransaction(txId)
        assertEquals(emptyList(), kit.transactions())
        assertEquals(listOf(0), usedChangeIndexes())

        mempoolTxIds = listOf(txId)
        release.countDown()
        syncing.await()
        assertEquals(TransactionStatus.RELAYED, kit.getTransaction(txId)?.status)
        assertEquals(listOf(0), usedChangeIndexes())
    }

    @Test
    fun a404FromAnExplorerWithoutTheStoredTipRemovesNothing() = test {
        val txId = createFromSyncedCoin()
        tipHeight = 100
        assertFailsWith<TransactionRemovalException.ExplorerUnavailable>("behind the stored tip") {
            kit.removePendingTransaction(txId)
        }

        tipHeight = 110
        storage.blockInfoStorage.saveBlockInfo(BlockInfo(height = 110, hash = "other", timestamp = 1))
        assertFailsWith<TransactionRemovalException.ExplorerUnavailable>("on another chain") {
            kit.removePendingTransaction(txId)
        }
        assertEquals(TransactionStatus.PENDING, kit.getTransaction(txId)?.status)

        kit.refresh()
        kit.removePendingTransaction(txId)
        assertEquals(emptyList(), kit.transactions(), "a sync stored the tip of this chain")
    }

    @Test
    fun aRemovalCancelledAfterItDeletedTheEntryStillFreesTheChangeAddress() = test {
        val txId = createFromSyncedCoin()
        assertEquals(listOf(0), usedChangeIndexes())
        val removing = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { kit.removePendingTransaction(txId) }
        onDeleted = { removing.cancel() }

        removing.join()

        assertTrue(removing.isCancelled)
        assertEquals(emptyList(), kit.transactions())
        assertEquals(emptyList(), usedChangeIndexes())
    }

    @Test
    fun aRemovalWithoutAChangeAddressToFreeDoesNotReadTheHistory() = test {
        startWithSyncedCoin()
        val created = kit.createTransaction(DESTINATION, amount = 100_000, feeRate = 10, subtractFeeFromAmount = true)
        historyReads = 0

        kit.removePendingTransaction(created.txId)

        assertEquals(0, historyReads)
        assertEquals(emptyList(), kit.transactions())
    }

    @Test
    fun aRemovedTransactionThatArrivesAfterAllIsAddedAgain() = test {
        startWithSyncedCoin()
        val created = kit.createTransaction(DESTINATION, amount = 30_000, feeRate = 1)
        kit.removePendingTransaction(created.txId)
        assertEquals(emptyList(), kit.transactions())

        explorerTxs += created.transaction
        mempoolTxIds = listOf(created.txId)
        coinIsListed = false
        kit.refresh()

        assertEquals(TransactionStatus.RELAYED, kit.getTransaction(created.txId)?.status)
        assertEquals(emptyList(), kit.getUnspentOutputs())
    }

    @Test
    fun a404FromAServerThatServesNoBlocksRemovesNothing() = test {
        val txId = createFromSyncedCoin()
        blocksFail = true

        assertFailsWith<TransactionRemovalException.ExplorerUnavailable> { kit.removePendingTransaction(txId) }

        assertEquals(TransactionStatus.PENDING, kit.getTransaction(txId)?.status)
    }

    @Test
    fun aRemovalThatCannotMarkTheCoinsRemovesNothing() = test {
        val txId = createFromSyncedCoin()
        markFails = true
        assertFailsWith<IllegalStateException> { kit.removePendingTransaction(txId) }
        assertEquals(TransactionStatus.PENDING, kit.getTransaction(txId)?.status)

        markFails = false
        kit.removePendingTransaction(txId)
        kit.refresh()
        assertEquals(100_000, kit.getBalance().spendable)
    }

    private suspend fun usedChangeIndexes() =
        storage.publicKeyStorage.getKeys(isExternal = false).filter { it.isUsed }.map { it.index }

    @Test
    fun removedTransactionsDoNotUseUpChangeAddresses() = test {
        startWithSyncedCoin()
        repeat(3) {
            val txId = kit.createTransaction(DESTINATION, amount = 30_000, feeRate = 1).txId
            assertEquals(listOf(0), usedChangeIndexes())
            kit.removePendingTransaction(txId)
            assertEquals(emptyList(), usedChangeIndexes())
            kit.refresh()
        }
    }

    @Test
    fun aChangeAddressWithHistoryStaysUsedAfterARemoval() = test {
        val txId = createFromSyncedCoin()
        val path = storage.publicKeyStorage.getKeys(isExternal = false).single { it.isUsed }.path
        storage.publicKeyStorage.updateSyncState(path, chainTxCount = 1, mempoolTxCount = 0, chainTipTxid = null)

        kit.removePendingTransaction(txId)

        assertEquals(listOf(0), usedChangeIndexes())
    }

    private suspend fun pathsToRead() =
        storage.publicKeyStorage.getAllKeys().filter { it.lastSyncedMempoolTxCount == -1 }.map { it.path }

    @Test
    fun aRemovalReadsOnlyTheAddressesOfItsCoinsAgain() = test {
        startWith(coins = 0)
        val key = storage.publicKeyStorage.getKeys(isExternal = true).single { it.index == 1 }
        val script = byteArrayOf(0x00, 0x14) + key.publicKeyHash
        // The coin is an output of a transaction that a sync stored.
        val parent = Transaction(
            version = 2,
            txIn = listOf(TxIn(OutPoint(TxId(ByteVector32.fromValidHex(fundingTxId)), 0), 0)),
            txOut = listOf(TxOut(Satoshi(100_000), ByteVector(script))),
            lockTime = 0
        )
        storage.transactionStorage.saveTransaction(
            WalletTransaction(
                parent.txid.toString(), parent, blockHeight = 100, timestamp = 1,
                status = TransactionStatus.CONFIRMED, type = TransactionType.INCOMING, amount = 100_000
            )
        )
        storage.unspentOutputStorage.saveUtxo(
            UnspentOutput(
                transactionHash = ByteVector32.fromValidHex(parent.txid.toString()),
                outputIndex = 0,
                value = 100_000,
                scriptPubKey = script,
                scriptType = key.scriptType,
                publicKeyPath = key.path,
                blockHeight = 100,
            )
        )
        val txId = kit.createTransaction(DESTINATION, amount = 30_000, feeRate = 1).txId

        kit.removePendingTransaction(txId)

        assertEquals(listOf(key.path), pathsToRead())
    }

    @Test
    fun aRefusedRemovalMarksNoAddress() = test {
        val txId = createFromSyncedCoin()
        onUnknownTx = { exchange ->
            runBlocking { storage.transactionStorage.updateStatus(txId, TransactionStatus.RELAYED) }
            exchange.answer(404, "Transaction not found")
        }

        assertFailsWith<TransactionRemovalException.NotPending> { kit.removePendingTransaction(txId) }

        assertEquals(emptyList(), pathsToRead())
    }

    @Test
    fun aSendWithoutAConnectionChangesNothing() = test {
        startWith(coins = 1)
        server.stop(0)

        assertTrue(send().isFailure)

        assertEquals(1, kit.getUnspentOutputs().size)
        assertEquals(emptyList(), kit.transactions())
    }

    @Test
    fun aRedirectedSendChangesNothing() = test {
        startWith(coins = 1)
        onBroadcast = { exchange, _ ->
            exchange.responseHeaders.add("Location", "https://127.0.0.1/tx")
            exchange.answer(308, "moved")
        }

        assertTrue(send().isFailure)

        assertEquals(1, kit.getUnspentOutputs().size)
        assertEquals(emptyList(), kit.transactions())
    }

    @Test
    fun aSendIsRecordedBeforeItIsBroadcast() = test {
        startWith(coins = 1)
        var recorded: TransactionStatus? = null
        var coins = -1
        onBroadcast = { exchange, tx ->
            runBlocking {
                recorded = kit.getTransaction(tx.txid.toString())?.status
                coins = kit.getSpendableOutputs().size
            }
            exchange.answer(200, tx.txid.toString())
        }

        send().getOrThrow()

        assertEquals(TransactionStatus.PENDING, recorded)
        assertEquals(0, coins)
    }

    @Test
    fun aSendCancelledBeforeTheBroadcastChangesNothing() = test {
        startWith(coins = 1)
        val sending = launch(Dispatchers.Default, start = CoroutineStart.LAZY) { send() }
        onSelect = { sending.cancel() }

        sending.join()

        assertTrue(sending.isCancelled)
        assertEquals(emptyList(), posted)
        assertEquals(1, storage.unspentOutputStorage.getAllUtxos().size)
        assertEquals(emptyList(), kit.transactions())
    }

    @Test
    fun aRejectionOfSpentCoinsMakesTheNextFullSyncReadThem() = test {
        startWithSyncedCoin()
        // With a history cursor, the sync has no other reason to read the coins again.
        val path = kit.getUnspentOutputs().single().publicKeyPath
        storage.publicKeyStorage.updateSyncState(path, chainTxCount = 1, mempoolTxCount = 0, chainTipTxid = fundingTxId)
        coinIsListed = false
        rejectWith(400, """sendrawtransaction RPC error: {"code":-25,"message":"bad-txns-inputs-missingorspent"}""")
        assertTrue(send().isFailure)

        kit.refresh()

        assertEquals(emptyList(), kit.getUnspentOutputs())
        assertEquals(emptyList(), kit.transactions())
    }

    @Test
    fun clearDataWaitsForABroadcastOfASignedTransaction() = test {
        val config = descriptorConfig(Purpose.BIP84)
        val wallet = PsbtTestWallet.create(config)
        wallet.fund(wallet.externalKey(0) to 100_000, stored = true)
        val watchOnly = BitcoinKit.builder(config).syncConfig(syncConfig).storage(wallet.storage).build()
        watchOnly.start(SyncMode.IncrementalOnly)
        val draft = watchOnly.buildPsbt(DESTINATION, amount = 30_000, feeRate = 1)
        val signed = watchOnly.finalizeSigned(draft, Psbt.write(decode(draft).signAll()).toByteArray())
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onBroadcast = { exchange, tx ->
            arrived.complete(Unit)
            release.await()
            exchange.answer(200, tx.txid.toString())
        }

        val sending = async(Dispatchers.Default) { watchOnly.broadcastSigned(signed) }
        arrived.await()
        val clearing = async(Dispatchers.Default) { watchOnly.clearData() }
        assertNull(withTimeoutOrNull(300) { clearing.await() })
        release.countDown()
        sending.await()
        clearing.await()

        assertEquals(emptyList(), watchOnly.transactions())
    }
}
