package io.sourlabs.btc.wallet.sync

import fr.acinq.bitcoin.Transaction
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.sourlabs.btc.wallet.api.TransactionRemovalException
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
import io.sourlabs.btc.wallet.models.WalletTransaction
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The time limit of a removal. `BitcoinKitSendTest` covers the rest, through the real HTTP client. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncManagerRemovalTest {

    @Test
    fun aRemovalGivesUpWhenTheExplorerDoesNotAnswer() = runTest {
        val config = WalletConfig.FromMnemonic(mnemonic = List(11) { "abandon" } + "about", gapLimit = 2)
        val storage = InMemoryWalletStorage()
        val keys = PublicKeyManager(
            HdWalletKeySource(HDWalletManager.fromConfig(config)), storage.publicKeyStorage, config.gapLimit
        )
        keys.initialize()
        val manager = SyncManager(
            keys, AddressConverter(config.network),
            storage.transactionStorage, storage.unspentOutputStorage, storage.blockInfoStorage,
            listOf(SyncConfig.CustomApi("https://explorer.test", pollingIntervalMs = 3_600_000)),
            newHttpClient = { HttpClient(MockEngine { awaitCancellation() }) },
        )
        val txId = "a".repeat(64)
        storage.transactionStorage.saveTransaction(
            WalletTransaction(
                txId, Transaction(version = 2, txIn = emptyList(), txOut = emptyList(), lockTime = 0),
                blockHeight = null, timestamp = null,
                status = TransactionStatus.PENDING, type = TransactionType.OUTGOING, amount = -1_000
            )
        )
        manager.start(backgroundScope, SyncMode.IncrementalOnly)
        manager.syncState.first { it is SyncState.Synced }
        val before = currentTime

        assertFailsWith<TransactionRemovalException.ExplorerUnavailable> { manager.removePendingTransaction(txId) }

        assertEquals(REMOVAL_TIMEOUT_MS, currentTime - before)
        assertEquals(TransactionStatus.PENDING, storage.transactionStorage.getTransaction(txId)?.status)
        manager.stop()
    }
}
