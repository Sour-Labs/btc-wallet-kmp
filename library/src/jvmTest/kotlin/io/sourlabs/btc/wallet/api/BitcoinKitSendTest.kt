package io.sourlabs.btc.wallet.api

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Transaction
import io.sourlabs.btc.wallet.core.SyncConfig
import io.sourlabs.btc.wallet.core.WalletConfig
import io.sourlabs.btc.wallet.models.BlockInfo
import io.sourlabs.btc.wallet.models.Network
import io.sourlabs.btc.wallet.models.Purpose
import io.sourlabs.btc.wallet.models.SyncMode
import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.UnspentOutput
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @Volatile
    private var fundedAddress: String? = null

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
                path == "/blocks/tip/height" -> exchange.answer(200, "110")
                path == "/blocks" -> exchange.answer(
                    200,
                    """[{"id":"tip","height":110,"version":1,"timestamp":0,"tx_count":1,"size":1,"weight":1,""" +
                        """"merkle_root":"m","mediantime":0,"nonce":0,"bits":0}]"""
                )
                path.endsWith("/utxo") -> exchange.answer(
                    200,
                    """[{"txid":"$fundingTxId","vout":0,"value":100000,"status":{"confirmed":true,"block_height":100}}]"""
                )
                path.endsWith("/txs/chain") -> exchange.answer(200, "[]")
                path.startsWith("/address/") -> {
                    val address = path.removePrefix("/address/")
                    val count = if (address == fundedAddress) 1 else 0
                    val none = """{"funded_txo_count":0,"funded_txo_sum":0,"spent_txo_count":0,"spent_txo_sum":0,"tx_count":0}"""
                    val chain = none.replace("\"tx_count\":0", "\"tx_count\":$count")
                    exchange.answer(200, """{"address":"$address","chain_stats":$chain,"mempool_stats":$none}""")
                }
                else -> exchange.answer(404, "not found")
            }
        }
        start()
    }

    private val storage = InMemoryWalletStorage()
    private val kit = BitcoinKit.builder(
        WalletConfig.FromMnemonic(
            mnemonic = List(11) { "abandon" } + "about",
            purpose = Purpose.BIP84,
            network = Network.MAINNET,
        )
    )
        .syncConfig(SyncConfig.CustomApi("http://127.0.0.1:${server.address.port}", pollingIntervalMs = 3_600_000))
        .storage(storage)
        .build()

    @AfterTest
    fun tearDown() {
        runBlocking { kit.stop() }
        server.stop(0)
        executor.shutdownNow()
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
        storage.blockInfoStorage.saveBlockInfo(BlockInfo(height = 110, hash = "tip", timestamp = 0))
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
        assertEquals(emptyList(), kit.getUnspentOutputs().map { it.id }, "spent coins are removed")
        assertEquals(TransactionStatus.PENDING, assertNotNull(kit.getTransaction(tx.txid.toString())).status)
        assertEquals(1, storage.publicKeyStorage.getKeys(isExternal = false).count { it.isUsed }, "change key used")
    }

    @Test
    fun anAcceptedSendIsRecorded() = test {
        startWith(coins = 1)

        val txId = send().getOrThrow()

        assertEquals(posted.single().txid.toString(), txId)
        assertRecorded(posted.single())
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
        rejectWith(400, "min relay fee not met")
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
    fun aRejectionBecauseTheNetworkHasItAlreadyKeepsTheRecord() = test {
        startWith(coins = 1)
        rejectWith(400, """sendrawtransaction RPC error: {"code":-27,"message":"Transaction already in block chain"}""")

        assertTrue(send().isFailure)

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

    @Test
    fun aFullSyncBringsBackTheCoinsOfASendThatNeverArrived() = test {
        fundedAddress = kit.firstReceiveAddress()
        kit.start()
        assertEquals(100_000, kit.getBalance().spendable)
        rejectWith(504, "gateway timeout")
        assertTrue(send().isFailure)
        assertEquals(0, kit.getBalance().spendable)

        // The explorer never saw the transaction, so its counts for the address are the same.
        kit.refresh()

        assertEquals(100_000, kit.getBalance().spendable)
    }
}
