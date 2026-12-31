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
import io.sourlabs.btc.wallet.models.WalletEvent
import io.sourlabs.btc.wallet.models.WalletPublicKey
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import io.sourlabs.btc.wallet.storage.PublicKeyStorage
import io.sourlabs.btc.wallet.storage.WalletStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A full sync that could not read some addresses must not end in a clean [SyncState.Synced]. */
class SyncManagerPartialSyncTest {

    private val config = WalletConfig.FromMnemonic(
        mnemonic = List(11) { "abandon" } + "about",
        gapLimit = 2,
    )

    // What the explorer does. A 429 is not retried per request, so it fails the address at once.
    private var failingAddress: String? = null
    private var allAddressesFail = false
    private var tipFails = false
    private var blocksFail = false
    private var height = 100

    // Runs before each answer, so a test can hold a request back.
    private var onRequest: suspend (path: String) -> Unit = {}

    private fun explorerClient() = HttpClient(
        MockEngine { request ->
            val path = request.url.encodedPath
            onRequest(path)
            val body = when {
                request.url.host == "down.test" -> null
                request.url.host == "no-addresses.test" && path.startsWith("/address/") -> null
                allAddressesFail && path.startsWith("/address/") -> null
                path == "/blocks/tip/hash" -> if (tipFails) null else "b$height"
                path == "/blocks/tip/height" -> "$height"
                path.startsWith("/block-height/") -> "b${path.substringAfterLast('/')}"
                path == "/blocks" -> if (blocksFail) null else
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
    private suspend fun manager(
        vararg hosts: String = arrayOf("up.test"),
        storage: WalletStorage = InMemoryWalletStorage(),
    ): SyncManager {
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

    /** Holds the [n]th address request from now on, until [release] completes. */
    private inner class HeldAddress(n: Int) {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var fullSyncs = 0
        private var addresses = 0

        init {
            onRequest = { path ->
                if (path == "/blocks") fullSyncs++
                if (path.startsWith("/address/") && ++addresses == n) {
                    reached.complete(Unit)
                    release.await()
                }
            }
        }
    }

    /**
     * Holds each poll from now on at its first request, so that a test can check the
     * state between two polls. A collector of the state can miss one that lasts shortly.
     */
    private inner class HeldPolls {
        private val reached = Channel<Unit>(Channel.UNLIMITED)
        private val release = Channel<Unit>(Channel.UNLIMITED)
        private var holding = false

        /** The paths that the polls asked for, without the one that is held. */
        val requests = mutableListOf<String>()

        init {
            onRequest = { path ->
                if (path == "/blocks/tip/hash") {
                    reached.send(Unit)
                    release.receive()
                }
                requests += path
            }
        }

        /** Runs one poll. The start of the next one shows that it ended. */
        suspend fun runOne() {
            if (!holding) reached.receive()
            holding = true
            release.send(Unit)
            reached.receive()
        }
    }

    /** A persistent storage whose key reads fail for a while, as on a locked database. */
    private class BreakableStorage(
        private val inner: WalletStorage = InMemoryWalletStorage(),
    ) : WalletStorage by inner {
        var broken = false

        override val publicKeyStorage = object : PublicKeyStorage by inner.publicKeyStorage {
            override suspend fun getAllKeys(): List<WalletPublicKey> {
                check(!broken) { "database is locked" }
                return inner.publicKeyStorage.getAllKeys()
            }

            override suspend fun getKeys(isExternal: Boolean): List<WalletPublicKey> {
                check(!broken) { "database is locked" }
                return inner.publicKeyStorage.getKeys(isExternal)
            }
        }
    }

    /** A storage that cannot hold the -1 of an unread address. */
    private class StorageWithoutUnreadMark(
        private val throws: Boolean,
        private val inner: WalletStorage = InMemoryWalletStorage(),
    ) : WalletStorage by inner {
        override val publicKeyStorage = object : PublicKeyStorage by inner.publicKeyStorage {
            override suspend fun updateSyncState(
                path: String, chainTxCount: Int, mempoolTxCount: Int, chainTipTxid: String?
            ) {
                check(!throws || chainTxCount >= 0) { "CHECK constraint failed" }
                inner.publicKeyStorage.updateSyncState(path, maxOf(0, chainTxCount), mempoolTxCount, chainTipTxid)
            }
        }
    }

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
    fun theWarningStaysUntilEveryAddressIsRead() = runTest {
        val manager = manager()
        manager.start(backgroundScope, SyncMode.Continuous)
        assertEquals(1, manager.awaitSynced().warnings.single().failedAddresses)

        // Two failed polls surface an error. The poll that recovers can't read the address either.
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

    @Test
    fun theNextPollReadsAFailedAddressAgainWithoutANewBlock() = runTest {
        // Also on a storage that loses the mark of the address.
        for (storage in listOf(InMemoryWalletStorage(), StorageWithoutUnreadMark(throws = false))) {
            val manager = manager(storage = storage)
            val missed = failingAddress
            val states = mutableListOf<SyncState>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                manager.events.filterIsInstance<WalletEvent.SyncStateChanged>().collect { states += it.state }
            }
            manager.start(backgroundScope, SyncMode.Continuous)
            val partial = manager.awaitSynced()
            assertEquals(1, partial.failedAddresses)
            val polls = HeldPolls()

            // It fails again: the warning stays, and polls that go on failing are no error.
            repeat(3) { polls.runOne() }
            assertEquals<SyncState>(partial, manager.syncState.value)
            assertEquals(3, polls.requests.count { it == "/address/$missed" })

            // The same when the explorer refuses the blocks.
            blocksFail = true
            repeat(3) { polls.runOne() }
            assertEquals<SyncState>(partial, manager.syncState.value)
            blocksFail = false

            failingAddress = null
            polls.requests.clear()
            states.clear()
            polls.runOne()
            assertEquals(0, assertIs<SyncState.Synced>(manager.syncState.value).failedAddresses)
            assertEquals(listOf("/address/$missed"), polls.requests.filter { it.startsWith("/address/") })
            assertTrue(states.none { it is SyncState.Syncing }, "$states")

            // Nothing is left to read.
            polls.requests.clear()
            polls.runOne()
            assertEquals(listOf("/blocks/tip/hash"), polls.requests)
            manager.stop()
            onRequest = {}
        }
    }

    @Test
    fun aRestartInIncrementalOnlyKeepsTheWarning() = runTest {
        val storage = InMemoryWalletStorage()
        val first = manager(storage = storage)
        first.start(backgroundScope, SyncMode.OneShot)
        assertEquals(1, first.awaitSynced().failedAddresses)

        // A new manager on the same storage, as after a process restart.
        val second = manager(storage = storage)
        second.start(backgroundScope, SyncMode.IncrementalOnly)
        assertEquals(1, second.awaitSynced().warnings.single().failedAddresses)
        second.stop()

        // Without the data, the count is no longer about that one address: nothing is synced.
        storage.clearAll()
        val third = manager(storage = storage)
        third.start(backgroundScope, SyncMode.IncrementalOnly)
        val neverSynced = third.awaitSynced().warnings.single()
        assertEquals(4, neverSynced.failedAddresses)
        assertEquals("No full sync has run yet: 4 addresses not read", neverSynced.message)
        third.stop()
    }

    @Test
    fun aCancelledFirstSyncIsNotReportedAsComplete() = runTest {
        val storage = InMemoryWalletStorage()
        val manager = manager(storage = storage)
        failingAddress = null
        val third = HeldAddress(3)
        manager.start(backgroundScope, SyncMode.Continuous)
        third.reached.await()
        // The coins that the sync has stored so far need the tip for their confirmations.
        assertEquals(100, storage.blockInfoStorage.getLastBlockInfo()?.height)
        manager.stop()
        onRequest = {}

        manager.start(backgroundScope, SyncMode.IncrementalOnly)
        assertEquals(4, manager.awaitSynced().failedAddresses, "it stores nothing until all are probed")
        height++
        manager.syncState.first { it is SyncState.Synced && it.failedAddresses == 0 }
        manager.stop()
    }

    @Test
    fun aPollAfterARefreshThatReadNothingKeepsTheWarning() = runTest {
        val manager = manager()
        failingAddress = null
        manager.start(backgroundScope, SyncMode.Continuous)
        assertEquals(0, manager.awaitSynced().failedAddresses)

        allAddressesFail = true
        manager.refresh()
        // The poll that recovers can't read them either.
        val recovered = manager.syncState.first { it is SyncState.Synced } as SyncState.Synced
        assertEquals(4, recovered.failedAddresses)
        manager.stop()
    }

    @Test
    fun aStorageThatLosesTheUnreadMarkStillGivesTheWarning() = runTest {
        for (throws in listOf(false, true)) {
            val manager = manager(storage = StorageWithoutUnreadMark(throws))
            manager.start(backgroundScope, SyncMode.Continuous)
            assertEquals(1, manager.awaitSynced().failedAddresses, "throws=$throws")

            tipFails = true
            manager.syncState.first { it is SyncState.Error }
            tipFails = false
            val recovered = manager.syncState.first { it is SyncState.Synced } as SyncState.Synced
            assertEquals(1, recovered.failedAddresses, "after a poll, throws=$throws")
            manager.stop()
        }
    }

    @Test
    fun aNewBlockSyncWhoseFailureIsToleratedGoesBackToSynced() = runTest {
        val manager = manager()
        failingAddress = null
        manager.start(backgroundScope, SyncMode.Continuous)
        val before = manager.awaitSynced()
        val polls = HeldPolls()

        // The explorer refuses the block, so nothing changed: the same state is back.
        blocksFail = true
        height++
        polls.runOne()
        assertEquals<SyncState>(before, manager.syncState.value)
        // The second failure in a row shows.
        polls.runOne()
        assertIs<SyncState.Error>(manager.syncState.value)
        blocksFail = false
        polls.runOne()

        // It refuses each address of a new block: the old sync time, but not a clean state.
        val beforeAddresses = assertIs<SyncState.Synced>(manager.syncState.value)
        allAddressesFail = true
        height++
        polls.runOne()
        val after = assertIs<SyncState.Synced>(manager.syncState.value)
        assertEquals(beforeAddresses.lastSyncTime, after.lastSyncTime)
        assertEquals(4, after.failedAddresses)
        manager.stop()
    }

    @Test
    fun aStorageFailureInAToleratedPollDoesNotEndThePolling() = runTest {
        val storage = BreakableStorage()
        val manager = manager(storage = storage)
        failingAddress = null
        manager.start(backgroundScope, SyncMode.Continuous)
        val before = manager.awaitSynced()
        val polls = HeldPolls()

        storage.broken = true
        height++
        polls.runOne()
        assertEquals<SyncState>(before, manager.syncState.value)

        storage.broken = false
        polls.runOne()
        assertIs<SyncState.Synced>(manager.syncState.value)
        assertEquals(101, storage.blockInfoStorage.getLastBlockInfo()?.height)
        manager.stop()
    }

    @Test
    fun aRefreshCancelledDuringAStorageFailureGetsItsWarningAtTheNextPoll() = runTest {
        val storage = BreakableStorage()
        val manager = manager(storage = storage)
        failingAddress = null
        manager.start(backgroundScope, SyncMode.Continuous)
        val before = manager.awaitSynced()

        val third = HeldAddress(3)
        height++
        val refresh = launch { manager.refresh() }
        third.reached.await()
        storage.broken = true
        refresh.cancelAndJoin()
        assertEquals<SyncState>(before, manager.syncState.value)

        // The next poll can read no address, but it can count the unread ones again.
        storage.broken = false
        allAddressesFail = true
        val polls = HeldPolls()
        polls.runOne()
        val after = assertIs<SyncState.Synced>(manager.syncState.value)
        assertEquals(before.lastSyncTime, after.lastSyncTime)
        assertEquals(4, after.failedAddresses)
        manager.stop()
    }

    @Test
    fun anIncrementalOnlyStartRecoversFromAStorageFailure() = runTest {
        val storage = BreakableStorage()
        val manager = manager(storage = storage)
        failingAddress = null
        manager.start(backgroundScope, SyncMode.OneShot)
        manager.awaitSynced()
        manager.stop()

        val polls = HeldPolls()
        storage.broken = true
        manager.start(backgroundScope, SyncMode.IncrementalOnly)
        manager.syncState.first { it is SyncState.Error }
        storage.broken = false
        polls.runOne()
        assertEquals(0, assertIs<SyncState.Synced>(manager.syncState.value).failedAddresses)
        manager.stop()
    }

    @Test
    fun aCancelledRefreshGoesBackToSynced() = runTest {
        val manager = manager()
        failingAddress = null
        manager.start(backgroundScope, SyncMode.Continuous)
        val before = manager.awaitSynced()

        suspend fun cancelRefreshAtThirdAddress() {
            val third = HeldAddress(3)
            val refresh = launch { manager.refresh() }
            third.reached.await()
            assertIs<SyncState.Syncing>(manager.syncState.value)
            // A poll that waits for the refresh can run at once, and must not read what is left.
            allAddressesFail = true
            refresh.cancelAndJoin()
        }
        cancelRefreshAtThirdAddress()
        assertEquals<SyncState>(before, manager.syncState.value)
        manager.stop()

        // At a new block, no address counts as read until all are probed.
        onRequest = {}
        allAddressesFail = false
        manager.start(backgroundScope, SyncMode.Continuous)
        manager.awaitSynced()
        height++
        cancelRefreshAtThirdAddress()
        assertEquals(4, assertIs<SyncState.Synced>(manager.syncState.value).failedAddresses)
        manager.stop()
    }

    @Test
    fun aRefreshThatWaitsForAOneShotSyncKeepsItsResult() = runTest {
        val manager = manager()
        failingAddress = null
        val first = HeldAddress(1)
        manager.start(backgroundScope, SyncMode.OneShot)
        first.reached.await()
        val refresh = launch(start = CoroutineStart.UNDISPATCHED) { manager.refresh() }
        first.release.complete(Unit)
        refresh.join()

        assertIs<SyncState.Synced>(manager.syncState.value)
        assertEquals(1, first.fullSyncs)
    }

    @Test
    fun stopEndsTheRefreshesThatRunOrWait() = runTest {
        val manager = manager()
        failingAddress = null
        manager.start(backgroundScope, SyncMode.Continuous)
        manager.awaitSynced()

        val first = HeldAddress(1)
        val running = launch { manager.refresh() }
        first.reached.await()
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { manager.refresh() }
        manager.stop()
        val stopped = manager.syncState.value
        assertFalse(stopped is SyncState.Syncing, "$stopped")

        running.join()
        waiting.join()
        assertEquals(1, first.fullSyncs)
        assertEquals(stopped, manager.syncState.value)
    }

    @Test
    fun aRefreshDoesNotRunBetweenAConfigAndItsFallback() = runTest {
        val manager = manager("no-addresses.test", "up.test")
        failingAddress = null
        val states = mutableListOf<SyncState>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            manager.events.filterIsInstance<WalletEvent.SyncStateChanged>().collect { states += it.state }
        }
        val first = HeldAddress(1)
        manager.start(backgroundScope, SyncMode.Continuous)
        first.reached.await()
        val refresh = launch(start = CoroutineStart.UNDISPATCHED) { manager.refresh() }
        // Real time, in which a refresh that does not wait would fail on the first config.
        withContext(Dispatchers.Default) { delay(200) }
        first.release.complete(Unit)
        refresh.join()

        assertTrue(manager.awaitSynced().usedFallback)
        assertEquals(3, first.fullSyncs)
        assertTrue(states.none { it is SyncState.Error }, "$states")
        manager.stop()
    }

    @Test
    fun aConfigThatFailsOnEveryAddressFallsBack() = runTest {
        val manager = manager("no-addresses.test", "up.test")
        failingAddress = null
        manager.start(backgroundScope, SyncMode.OneShot)

        val synced = manager.awaitSynced()
        assertTrue(synced.usedFallback)
        assertEquals(0, synced.failedAddresses)
    }

    @Test
    fun aSyncThatFailsOnEveryAddressIsAnError() = runTest {
        val manager = manager("no-addresses.test")
        manager.start(backgroundScope, SyncMode.OneShot)

        val error = assertIs<SyncState.Error>(
            manager.syncState.first { it is SyncState.Synced || it is SyncState.Error }
        )
        assertTrue(error.message.startsWith("All 4 addresses failed to sync"), error.message)
    }

    @Test
    fun theFallbackWarningStaysWhileTheFallbackIsInUse() = runTest {
        val manager = manager("down.test", "up.test")
        failingAddress = null
        manager.start(backgroundScope, SyncMode.Continuous)
        assertTrue(manager.awaitSynced().usedFallback)

        manager.refresh()
        assertTrue(manager.awaitSynced().usedFallback, "after a refresh")

        tipFails = true
        manager.syncState.first { it is SyncState.Error }
        tipFails = false
        val recovered = manager.syncState.first { it is SyncState.Synced } as SyncState.Synced
        assertTrue(recovered.usedFallback, "after a poll that recovers")
        manager.stop()
    }

    @Test
    fun aToleratedPollFailureKeepsTheWarningOfARefresh() = runTest {
        val manager = manager()
        val missed = failingAddress
        failingAddress = null
        val firstPoll = CompletableDeferred<Unit>()
        val failFirstPoll = CompletableDeferred<Unit>()
        val secondPoll = CompletableDeferred<Unit>()
        var polls = 0
        onRequest = { path ->
            if (path == "/blocks/tip/hash") {
                if (++polls == 1) {
                    firstPoll.complete(Unit)
                    failFirstPoll.await()
                } else {
                    secondPoll.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        tipFails = true
        manager.start(backgroundScope, SyncMode.Continuous)
        assertEquals(0, manager.awaitSynced().failedAddresses)

        firstPoll.await()
        failingAddress = missed
        val refresh = launch(start = CoroutineStart.UNDISPATCHED) { manager.refresh() }
        failFirstPoll.complete(Unit)
        refresh.join()
        secondPoll.await()
        assertEquals(1, assertIs<SyncState.Synced>(manager.syncState.value).failedAddresses)
        manager.stop()
    }

    @Test
    fun aRefreshWaitsForTheFullSyncOfAPoll() = runTest {
        val manager = manager()
        failingAddress = null
        manager.start(backgroundScope, SyncMode.Continuous)
        manager.awaitSynced()

        val pollSyncing = CompletableDeferred<Unit>()
        val refreshSyncing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var fullSyncs = 0
        onRequest = { path ->
            if (path == "/blocks" && ++fullSyncs == 2) refreshSyncing.complete(Unit)
            if (path.startsWith("/address/") && pollSyncing.complete(Unit)) release.await()
        }
        height++
        pollSyncing.await()
        val refresh = launch { manager.refresh() }
        // Real time: the engine answers on its own dispatcher, which virtual time skips.
        val overlap = withContext(Dispatchers.Default) { withTimeoutOrNull(500) { refreshSyncing.await() } }
        assertNull(overlap, "the refresh must not start its own sync yet")

        release.complete(Unit)
        refresh.join()
        assertEquals(2, fullSyncs)
        manager.stop()
    }

    @Test
    fun aPollDoesNotRepeatTheSyncOfTheRefreshThatItWaitedFor() = runTest {
        val manager = manager()
        failingAddress = null
        manager.start(backgroundScope, SyncMode.Continuous)
        manager.awaitSynced()

        val first = HeldAddress(1)
        height++
        val refresh = launch { manager.refresh() }
        first.reached.await()
        delay(60_000) // Polls come due while the refresh runs.
        first.release.complete(Unit)
        refresh.join()
        delay(300_000)
        assertEquals(1, first.fullSyncs)
        manager.stop()
    }

    @Test
    fun aPartialSyncEmitsAWalletError() = runTest {
        val manager = manager()
        val error = async(start = CoroutineStart.UNDISPATCHED) {
            manager.events.filterIsInstance<WalletEvent.WalletError>().first()
        }
        manager.start(backgroundScope, SyncMode.OneShot)

        assertEquals("1 of 4 addresses failed to sync", error.await().message)
        assertIs<ClientRequestException>(error.await().cause)
    }
}
