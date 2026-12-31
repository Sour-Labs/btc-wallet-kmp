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
import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.TransactionType
import io.sourlabs.btc.wallet.models.WalletEvent
import io.sourlabs.btc.wallet.models.WalletPublicKey
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import io.sourlabs.btc.wallet.storage.TransactionStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** One full sync must scan the keys that it derives when it extends the gap. */
class SyncManagerGapConvergenceTest {

    private val storage = InMemoryWalletStorage()

    // How often the sync derived the script of a wallet key.
    private var scriptsDerived = 0
    private val converter = object : AddressConverter(WalletConfig.FromMnemonic(MNEMONIC).network) {
        override fun createScriptPubKey(walletPublicKey: WalletPublicKey): ByteArray {
            scriptsDerived++
            return super.createScriptPubKey(walletPublicKey)
        }
    }

    // How often the explorer was asked about each address.
    private val probes = mutableMapOf<String, Int>()

    // How the sync of restore() ended.
    private lateinit var synced: SyncState.Synced

    // The manager of the last restore(), and the storage that it gets.
    private lateinit var manager: SyncManager
    private var transactionStorage = storage.transactionStorage

    // What the explorer answers, and the paths that it was asked for.
    private var tipHeight = 100
    private var hasPrevouts = true
    private val requests = mutableListOf<String>()
    private var pollingIntervalMs = Long.MAX_VALUE

    private fun keyManager(gapLimit: Int) = PublicKeyManager(
        HdWalletKeySource(HDWalletManager.fromConfig(WalletConfig.FromMnemonic(MNEMONIC))),
        storage.publicKeyStorage,
        gapLimit,
    )

    /**
     * An explorer that holds [txs], whose outputs are all spent, and on which each other
     * address that [isUsed] accepts holds one confirmed coin of [COIN] sats.
     */
    private fun explorerClient(txs: List<FakeTx>, isUsed: (address: String) -> Boolean) = HttpClient(
        MockEngine { request ->
            val path = request.url.encodedPath
            requests += path
            val address = path.removePrefix("/address/").substringBefore('/')
            val used = isUsed(address)
            // Any unique 32-byte hex string serves as a txid.
            val txid = address.encodeToByteArray().joinToString("") { it.toString(16) }.takeLast(64)
            val status = """{"confirmed":true,"block_height":90,"block_hash":"b","block_time":1}"""
            val history = txs.filter { tx -> (tx.inputs + tx.outputs).any { it.first == address } }
            val body = when {
                path.startsWith("/tx/") -> txs.single { it.txid == path.removePrefix("/tx/") }.json(status)
                history.isNotEmpty() && path.endsWith("/utxo") -> "[]"
                history.isNotEmpty() && path.contains("/txs/chain") ->
                    history.joinToString(",", "[", "]") { it.json(status) }
                path == "/blocks/tip/hash" -> "b$tipHeight"
                path == "/blocks" ->
                    """[{"id":"b$tipHeight","height":$tipHeight,"version":1,"timestamp":1,"tx_count":1,"size":1,""" +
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
                    val count = if (used) 1 else history.size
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

    /** A confirmed transaction between (address, sats) pairs. */
    private inner class FakeTx(
        val txid: String,
        val inputs: List<Pair<String, Long>>,
        val outputs: List<Pair<String, Long>>,
    ) {
        private fun output(entry: Pair<String, Long>): String {
            val script = converter.addressToScriptPubKey(entry.first)!!
                .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            return """{"scriptpubkey":"$script","scriptpubkey_address":"${entry.first}","value":${entry.second}}"""
        }

        fun json(status: String): String {
            val vin = inputs.joinToString(",") {
                """{"txid":"${"0".repeat(64)}","vout":0,"prevout":${if (hasPrevouts) output(it) else null}}"""
            }
            val vout = outputs.joinToString(",") { output(it) }
            val fee = inputs.sumOf { it.second } - outputs.sumOf { it.second }
            return """{"txid":"$txid","version":2,"locktime":0,"vin":[$vin],"vout":[$vout],""" +
                """"size":1,"weight":1,"fee":$fee,"status":$status}"""
        }
    }

    /**
     * Restore a wallet and run exactly one full sync. In [SyncMode.Continuous], a test can go on
     * with [refreshed]: the delay before the first poll never ends, unless it sets [pollingIntervalMs].
     */
    private suspend fun TestScope.restore(
        gapLimit: Int,
        txs: List<FakeTx> = emptyList(),
        events: MutableList<WalletEvent> = mutableListOf(),
        mode: SyncMode = SyncMode.OneShot,
        isUsed: (address: String) -> Boolean,
    ): PublicKeyManager {
        val keys = keyManager(gapLimit)
        keys.initialize()
        startManager(keys, txs, events, mode, backgroundScope, isUsed)
        synced = assertIs<SyncState.Synced>(
            manager.syncState.first { it is SyncState.Synced || it is SyncState.Error }
        )
        return keys
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun TestScope.startManager(
        keys: PublicKeyManager,
        txs: List<FakeTx>,
        events: MutableList<WalletEvent>,
        mode: SyncMode,
        syncScope: CoroutineScope,
        isUsed: (address: String) -> Boolean,
    ) {
        manager = SyncManager(
            keys, converter, transactionStorage, storage.unspentOutputStorage, storage.blockInfoStorage,
            listOf(SyncConfig.CustomApi("https://explorer.test", pollingIntervalMs = pollingIntervalMs)),
            newHttpClient = { explorerClient(txs, isUsed) },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events.collect { events += it } }
        manager.start(syncScope, mode)
    }

    /** Run one more full sync, and return the transaction reads that it did. */
    private suspend fun refreshed(): List<String> {
        requests.clear()
        manager.refresh()
        assertIs<SyncState.Synced>(manager.syncState.value)
        return requests.filter { it.startsWith("/tx/") || "/txs/" in it }
    }

    private fun addresses(isExternal: Boolean, indices: Iterable<Int>): Set<String> {
        val wallet = HDWalletManager.fromConfig(WalletConfig.FromMnemonic(MNEMONIC))
        val source = HdWalletKeySource(wallet)
        return indices.map { converter.toAddress(source.deriveKey(isExternal, it)) }.toSet()
    }

    // Change index 25 is derived only once index 19, inside the first window, is known to be used.
    private val receive = addresses(isExternal = true, listOf(0)).single()
    private val knownChange = addresses(isExternal = false, listOf(19)).single()
    private val lateChange = addresses(isExternal = false, listOf(25)).single()
    private val foreign = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2"
    private val payment = FakeTx(
        "a".repeat(64),
        inputs = listOf(receive to 1_000_000L),
        outputs = listOf(foreign to 100_000L, lateChange to 899_000L),
    )
    private val spendOfLateChange = FakeTx(
        "b".repeat(64),
        inputs = listOf(lateChange to 899_000L),
        outputs = listOf(foreign to 500_000L, receive to 398_000L),
    )
    private val lateChangeTxs = listOf(payment, spendOfLateChange)

    private suspend fun stored(tx: FakeTx) = storage.transactionStorage.getTransaction(tx.txid)!!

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
    fun aRestoreStoresAndReportsTheRightAmountsForKeysPastTheFirstWindow() = runTest {
        val events = mutableListOf<WalletEvent>()
        restore(gapLimit = 20, txs = lateChangeTxs, events = events) { it == knownChange }

        val storedPayment = storage.transactionStorage.getTransaction(payment.txid)!!
        assertEquals(TransactionType.OUTGOING, storedPayment.type)
        assertEquals(-101_000L, storedPayment.amount)

        val storedSpend = storage.transactionStorage.getTransaction(spendOfLateChange.txid)!!
        assertEquals(TransactionType.OUTGOING, storedSpend.type, "looks incoming until the key of its input is known")
        assertEquals(-501_000L, storedSpend.amount)
        assertEquals(1_000L, storedSpend.fee)

        val received = events.filterIsInstance<WalletEvent.TransactionReceived>().map { it.transaction.amount }
        assertEquals(listOf(COIN), received, "only the coin on the known change address is money received")
    }

    @Test
    fun aLaterSyncCorrectsTheAmountsOnceItDerivesTheMissingKey() = runTest {
        restore(gapLimit = 20, txs = lateChangeTxs) { if (it == knownChange) error("connection lost") else false }
        val paymentBefore = stored(payment)
        val spendBefore = stored(spendOfLateChange)
        assertEquals(-1_000_000L, paymentBefore.amount, "the change is not known to be ours yet")
        assertEquals(TransactionType.INCOMING, spendBefore.type, "the input is not known to be ours yet")

        val events = mutableListOf<WalletEvent>()
        restore(gapLimit = 20, txs = lateChangeTxs, events = events) { it == knownChange }

        assertEquals(paymentBefore.copy(amount = -101_000L), stored(payment))
        assertEquals(
            spendBefore.copy(type = TransactionType.OUTGOING, amount = -501_000L, fee = 1_000L),
            stored(spendOfLateChange),
        )
        val received = events.filterIsInstance<WalletEvent.TransactionReceived>().map { it.transaction.amount }
        assertEquals(listOf(COIN), received, "a corrected transaction is not received again")
        val corrected = events.filterIsInstance<WalletEvent.TransactionCorrected>().map { it.transaction }
        assertEquals(listOf(stored(payment), stored(spendOfLateChange)), corrected, "one event for each, with the new row")
    }

    @Test
    fun aSyncThatMissesKeysKeepsTheAmountsOfOneThatKnewThem() = runTest {
        restore(gapLimit = 20, txs = lateChangeTxs) { it == knownChange }
        val before = lateChangeTxs.map { stored(it) }
        assertEquals(listOf(-101_000L, -501_000L), before.map { it.amount })

        // A storage that keeps the transactions, but not the keys, after a restart.
        storage.publicKeyStorage.clear()
        val events = mutableListOf<WalletEvent>()
        restore(gapLimit = 20, txs = lateChangeTxs, events = events) {
            if (it == knownChange) error("connection lost") else false
        }

        assertEquals(before, lateChangeTxs.map { stored(it) }, "the change key is not known now, but it was")
        assertEquals(emptyList(), events.filterIsInstance<WalletEvent.TransactionCorrected>())
    }

    @Test
    fun aPollThatFindsTheMissingKeyCorrectsTheAmountsWithoutANewBlock() = runTest {
        pollingIntervalMs = 1_000
        var knownChangeFails = true
        val events = mutableListOf<WalletEvent>()
        restore(gapLimit = 20, txs = lateChangeTxs, events = events, mode = SyncMode.Continuous) {
            if (it == knownChange && knownChangeFails) error("connection lost") else it == knownChange
        }
        assertEquals(1, synced.failedAddresses)
        assertEquals(listOf(-1_000_000L, 398_000L), lateChangeTxs.map { stored(it).amount })

        knownChangeFails = false
        manager.syncState.first { it is SyncState.Synced && it.failedAddresses == 0 }
        manager.stop()

        assertEquals(listOf(-101_000L, -501_000L), lateChangeTxs.map { stored(it).amount })
        val corrected = events.filterIsInstance<WalletEvent.TransactionCorrected>().map { it.transaction }
        assertEquals(lateChangeTxs.map { stored(it) }, corrected)
        assertEquals(1, events.count { it is WalletEvent.NewBlock }, "no other full sync at a new block")
    }

    @Test
    fun aCorrectionWaitsForASyncThatFindsAllKeys() = runTest {
        restore(gapLimit = 20, txs = lateChangeTxs) { if (it == knownChange) error("connection lost") else false }

        // This one derives the missing key, but can't tell whether others are missing.
        val unused = addresses(isExternal = true, listOf(5)).single()
        restore(gapLimit = 20, txs = lateChangeTxs) { if (it == unused) error("connection lost") else it == knownChange }
        assertEquals(listOf(-1_000_000L, 398_000L), lateChangeTxs.map { stored(it).amount })

        restore(gapLimit = 20, txs = lateChangeTxs) { it == knownChange }
        assertEquals(listOf(-101_000L, -501_000L), lateChangeTxs.map { stored(it).amount })
    }

    @Test
    fun aFailedProbeThatCanHideNoKeyDoesNotStopACorrection() = runTest {
        restore(gapLimit = 20, txs = lateChangeTxs) { if (it == knownChange) error("connection lost") else false }

        // The gap counts from change index 19, so an unused one before it hides nothing. Nor does
        // the receive address, which is known to be used.
        val failing = addresses(isExternal = false, listOf(3)) + receive
        restore(gapLimit = 20, txs = lateChangeTxs) { if (it in failing) error("connection lost") else it == knownChange }

        assertEquals(2, synced.failedAddresses)
        assertEquals(listOf(-101_000L, -501_000L), lateChangeTxs.map { stored(it).amount })
    }

    @Test
    fun aSyncThatStopsAtThePassLimitCorrectsNothing() = runTest {
        val farChange = addresses(isExternal = false, listOf(60)).single()
        val farPayment = FakeTx(
            "c".repeat(64),
            inputs = listOf(receive to 1_000_000L),
            outputs = listOf(foreign to 100_000L, farChange to 899_000L),
        )
        val steps = addresses(isExternal = false, listOf(19, 39, 59))
        restore(gapLimit = 20, txs = listOf(farPayment)) { it in steps }
        assertEquals(-101_000L, stored(farPayment).amount)

        // One new key per chain in each pass, so the sync stops before change index 60.
        storage.publicKeyStorage.clear()
        restore(gapLimit = 1, txs = listOf(farPayment)) { true }
        assertEquals(-101_000L, stored(farPayment).amount)
    }

    @Test
    fun anExplorerBehindTheStoredTipCorrectsNothing() = runTest {
        restore(gapLimit = 20, txs = lateChangeTxs) { it == knownChange }
        storage.publicKeyStorage.clear()

        // It has not seen the block that used change index 19 yet, and no request fails.
        tipHeight = 99
        restore(gapLimit = 20, txs = lateChangeTxs) { false }
        assertEquals(0, synced.failedAddresses)
        assertEquals(listOf(-101_000L, -501_000L), lateChangeTxs.map { stored(it).amount })
    }

    @Test
    fun anAnswerWithoutPrevoutsLeavesTheAmountsOpen() = runTest {
        var knownChangeFails = true
        restore(gapLimit = 20, txs = lateChangeTxs, mode = SyncMode.Continuous) {
            if (it == knownChange && knownChangeFails) error("connection lost") else it == knownChange
        }

        // The keys are all known now. The spend looks as it is stored, but its input is ours.
        knownChangeFails = false
        hasPrevouts = false
        refreshed()
        assertEquals(listOf(-1_000_000L, 398_000L), lateChangeTxs.map { stored(it).amount })

        // Only the late change address read them since, and it asks for one of its two.
        assertEquals(listOf("/tx/${payment.txid}"), refreshed())
        // The other one goes first now.
        assertEquals(listOf("/tx/${spendOfLateChange.txid}"), refreshed())

        hasPrevouts = true
        refreshed()
        assertEquals(listOf(-101_000L, -501_000L), lateChangeTxs.map { stored(it).amount })
        assertEquals(emptyList(), refreshed(), "nothing is open any more")
    }

    @Test
    fun anOpenAmountDoesNotMakeEachSyncReadTheHistoryAgain() = runTest {
        val unused = addresses(isExternal = true, listOf(5)).single()
        var failing = knownChange
        restore(gapLimit = 20, txs = lateChangeTxs, mode = SyncMode.Continuous) {
            if (it == failing) error("connection lost") else it == knownChange
        }

        // The late change address is read, but the amounts can't be decided.
        failing = unused
        assertEquals(2, refreshed().size, "the known and the late change address")
        assertEquals(emptyList(), refreshed(), "it waits without a request")
        assertEquals(listOf(-1_000_000L, 398_000L), lateChangeTxs.map { stored(it).amount })

        failing = "none"
        assertEquals(lateChangeTxs.map { "/tx/${it.txid}" }, refreshed(), "only the open transactions")
        assertEquals(listOf(-101_000L, -501_000L), lateChangeTxs.map { stored(it).amount })
        assertEquals(emptyList(), refreshed())
    }

    @Test
    fun aCorrectionReportsTheStatusThatTheSameReadChanged() = runTest {
        restore(gapLimit = 20, txs = lateChangeTxs) { if (it == knownChange) error("connection lost") else false }
        storage.transactionStorage.revertConfirmation(payment.txid)

        val events = mutableListOf<WalletEvent>()
        restore(gapLimit = 20, txs = lateChangeTxs, events = events) { it == knownChange }

        val corrected = events.filterIsInstance<WalletEvent.TransactionCorrected>().map { it.transaction }
        assertEquals(stored(payment), corrected.first())
        assertEquals(TransactionStatus.CONFIRMED, corrected.first().status)
        assertEquals(90, corrected.first().blockHeight)
    }

    @Test
    fun aSyncThatIsCancelledDuringACorrectionStillReportsIt() = runTest {
        restore(gapLimit = 20, txs = lateChangeTxs) { if (it == knownChange) error("connection lost") else false }

        val syncScope = CoroutineScope(backgroundScope.coroutineContext + Job())
        transactionStorage = object : TransactionStorage by storage.transactionStorage {
            override suspend fun updateImpact(txId: String, type: TransactionType, amount: Long, fee: Long?) {
                storage.transactionStorage.updateImpact(txId, type, amount, fee)
                syncScope.cancel()
                // As a database that notices the cancellation after its commit.
                yield()
            }
        }
        val events = mutableListOf<WalletEvent>()
        val keys = keyManager(gapLimit = 20)
        startManager(keys, lateChangeTxs, events, SyncMode.OneShot, syncScope) { it == knownChange }
        manager.syncState.first { it is SyncState.Synced || it is SyncState.Error }

        assertEquals(-101_000L, stored(payment).amount)
        val corrected = events.filterIsInstance<WalletEvent.TransactionCorrected>().map { it.transaction }
        assertEquals(stored(payment), corrected.firstOrNull(), "no later sync would report it")
    }

    @Test
    fun aFullSyncDerivesTheScriptOfEachKeyOnce() = runTest {
        val used = addresses(isExternal = true, 0 until 10)
        val keys = restore(gapLimit = 20) { it in used }

        assertEquals(keys.getAllPublicKeys().size, scriptsDerived, "all address reads share the scripts")
    }

    @Test
    fun anExplorerThatReportsEveryAddressAsUsedDoesNotKeepTheSyncRunning() = runTest {
        restore(gapLimit = 1) { true }

        // One new key per chain in each pass, up to the pass limit.
        assertEquals(2 * MAX_GAP_PASSES, probes.size)
        assertEquals(2, synced.failedAddresses, "the last pass derived two keys that nothing read")
    }

    @Test
    fun aFailedProbeOfAKeyDerivedDuringTheSyncIsCounted() = runTest {
        val used = addresses(isExternal = true, listOf(1))
        val late = addresses(isExternal = true, listOf(3)).single()
        val keys = restore(gapLimit = 2) { if (it == late) error("connection lost") else it in used }

        // Two keys per chain at first, and two more after the used one.
        assertEquals("1 of 6 addresses failed to sync", synced.warnings.single().message)
        assertEquals(listOf(3), keys.getAllPublicKeys().filter { it.lastSyncedChainTxCount == -1 }.map { it.index })
        assertEquals(COIN, storage.unspentOutputStorage.getAllUtxos().sumOf { it.value })
    }

    private companion object {
        const val COIN = 1_000L
        val MNEMONIC = List(11) { "abandon" } + "about"
    }
}
