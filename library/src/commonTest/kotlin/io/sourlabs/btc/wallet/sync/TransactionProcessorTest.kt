package io.sourlabs.btc.wallet.sync

import fr.acinq.bitcoin.PublicKey
import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.keys.HDWalletManager
import io.sourlabs.btc.wallet.keys.HdWalletKeySource
import io.sourlabs.btc.wallet.keys.PublicKeyManager
import io.sourlabs.btc.wallet.models.Network
import io.sourlabs.btc.wallet.models.Purpose
import io.sourlabs.btc.wallet.models.ScriptType
import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.TransactionType
import io.sourlabs.btc.wallet.models.WalletTransaction
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Anchors PR-04 (audit finding H2). After splitting [ScriptType.P2SH] from
 * [ScriptType.P2SH_P2WPKH], parseAddress reports a generic [ScriptType.P2SH]
 * for any `3...` address — but a BIP-49 wallet's own keys are still tagged
 * [ScriptType.P2SH_P2WPKH]. The matching path in TransactionProcessor must
 * recognize the wallet's own outputs even though the script types don't
 * literally match.
 */
class TransactionProcessorTest {

    private val testMnemonic = listOf(
        "abandon", "abandon", "abandon", "abandon", "abandon", "abandon",
        "abandon", "abandon", "abandon", "abandon", "abandon", "about"
    )

    private fun ByteArray.toHex(): String = joinToString("") {
        val v = it.toInt() and 0xFF
        val hex = v.toString(16)
        if (hex.length == 1) "0$hex" else hex
    }

    @Test
    fun bip49WalletRecognizesIncomingTxToOwnNestedSegwitAddress() = runTest {
        val hd = HDWalletManager.fromMnemonic(testMnemonic, "", Purpose.BIP49, Network.MAINNET)
        val converter = AddressConverter(Network.MAINNET)
        val storage = InMemoryWalletStorage()
        val pkm = PublicKeyManager(HdWalletKeySource(hd), storage.publicKeyStorage, gapLimit = 5)
        pkm.initialize()

        val externalKey0 = pkm.getExternalPublicKeys().sortedBy { it.index }.first()
        val ownAddress = converter.toP2SHP2WPKHAddress(externalKey0.publicKey)
        val ownScriptPubKey = converter.createScriptPubKey(externalKey0.publicKey, ScriptType.P2SH_P2WPKH)

        // Synthetic incoming tx: someone sends us 100_000 sats to our own `3...` address.
        // The vin's prevout is from a foreign address (not ours).
        val incomingTx = ApiTransaction(
            txid = "1".repeat(64),
            version = 2,
            locktime = 0,
            vin = listOf(
                ApiVin(
                    txid = "0".repeat(64),
                    vout = 0,
                    prevout = ApiVout(
                        scriptPubKey = "00",
                        scriptPubKeyAddress = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2",
                        value = 200_000,
                    ),
                )
            ),
            vout = listOf(
                ApiVout(
                    scriptPubKey = ownScriptPubKey.toHex(),
                    scriptPubKeyAddress = ownAddress,
                    value = 100_000,
                )
            ),
            size = 200,
            weight = 800,
            fee = 1_000,
            status = ApiTxStatus(confirmed = true, blockHeight = 100, blockTime = 12_345L),
        )

        val processor = TransactionProcessor(
            publicKeyManager = pkm,
            transactionStorage = storage.transactionStorage,
            utxoStorage = storage.unspentOutputStorage,
            addressConverter = converter,
        )

        val processed = processor.processTransactions(
            address = ownAddress,
            transactions = listOf(incomingTx),
            currentBlockHeight = 100,
        )

        assertEquals(1, processed.size, "wallet must recognize the incoming tx as ours")
        val tx = processed[0]
        assertEquals(TransactionType.INCOMING, tx.type)
        assertEquals(100_000L, tx.amount)
        assertEquals(TransactionStatus.CONFIRMED, tx.status)
    }

    /** A BIP-44 wallet that sends its coin of 1,000,000 sats to the bc1q address of the same key. */
    private inner class SameKeyPayment {
        val storage = InMemoryWalletStorage()
        private val converter = AddressConverter(Network.MAINNET)
        private val keys = PublicKeyManager(
            HdWalletKeySource(HDWalletManager.fromMnemonic(testMnemonic, "", Purpose.BIP44, Network.MAINNET)),
            storage.publicKeyStorage,
            gapLimit = 5,
        )

        suspend fun process(withPrevout: Boolean, status: ApiTxStatus): List<WalletTransaction> {
            keys.initialize()
            val key = keys.externalKeyAt(0).publicKey
            val address = converter.toP2PKHAddress(key)
            val prevout = ApiVout("00", scriptPubKeyAddress = address, value = 1_000_000)
            val tx = ApiTransaction(
                txid = "2".repeat(64),
                version = 2,
                locktime = 0,
                vin = listOf(ApiVin("0".repeat(64), vout = 0, prevout = if (withPrevout) prevout else null)),
                vout = listOf(ApiVout("00", scriptPubKeyAddress = converter.toP2WPKHAddress(key), value = 999_000)),
                size = 200,
                weight = 800,
                fee = 1_000,
                status = status,
            )
            return TransactionProcessor(keys, storage.transactionStorage, storage.unspentOutputStorage, converter)
                .processTransactions(address, listOf(tx), currentBlockHeight = 100)
        }
    }

    @Test
    fun aPaymentToTheSameKeyUnderAnotherScriptTypeIsSpent() = runTest {
        val stored = SameKeyPayment().process(withPrevout = true, ApiTxStatus(confirmed = false)).single()

        assertEquals(TransactionType.OUTGOING, stored.type)
        assertEquals(-1_000_000L, stored.amount, "the wallet never scans the bc1q address")
    }

    @Test
    fun aStoredTransactionKeepsItsAmountAndGetsItsConfirmation() = runTest {
        for (status in listOf(TransactionStatus.PENDING, TransactionStatus.RELAYED)) {
            val wallet = SameKeyPayment()
            val row = wallet.process(withPrevout = true, ApiTxStatus(confirmed = false)).single().copy(status = status)
            wallet.storage.transactionStorage.saveTransaction(row)

            // This response has no prevout, so the input does not look like ours.
            val confirmed = ApiTxStatus(confirmed = true, blockHeight = 100, blockTime = 5)
            assertEquals(emptyList(), wallet.process(withPrevout = false, confirmed), "it is not a new transaction")

            assertEquals(
                row.copy(status = TransactionStatus.CONFIRMED, blockHeight = 100, timestamp = 5),
                wallet.storage.transactionStorage.getTransaction(row.txId),
            )
        }
    }

    /** A BIP-84 wallet with one stored transaction, which the explorer lists again. */
    private inner class StoredTransaction {
        val storage = InMemoryWalletStorage()
        private val converter = AddressConverter(Network.MAINNET)
        private val keys = PublicKeyManager(
            HdWalletKeySource(HDWalletManager.fromMnemonic(testMnemonic, "", Purpose.BIP84, Network.MAINNET)),
            storage.publicKeyStorage,
            gapLimit = 5,
        )

        /** What the processor reported, as old to new, or to null when it can't tell. */
        val changes = mutableListOf<Pair<WalletTransaction, WalletTransaction?>>()

        /** Read a transaction that spends [own] and [foreign] sats, and pays [change] sats to the wallet. */
        suspend fun process(own: Long, foreign: Long, change: Long, withPrevouts: Boolean = true) {
            keys.initialize()
            val ownAddress = converter.toAddress(keys.externalKeyAt(0))
            fun input(address: String, value: Long, vout: Int): ApiVin {
                val prevout = ApiVout("00", scriptPubKeyAddress = address, value = value)
                return ApiVin("0".repeat(64), vout, prevout = if (withPrevouts) prevout else null)
            }
            val tx = ApiTransaction(
                txid = "3".repeat(64),
                version = 2,
                locktime = 0,
                vin = listOf(input(ownAddress, own, vout = 0), input(FOREIGN, foreign, vout = 1)),
                vout = listOf(
                    ApiVout("00", scriptPubKeyAddress = converter.toAddress(keys.externalKeyAt(1)), value = change),
                    ApiVout("00", scriptPubKeyAddress = FOREIGN, value = own + foreign - change - 1_000),
                ),
                size = 200,
                weight = 800,
                fee = 1_000,
                status = ApiTxStatus(confirmed = true, blockHeight = 100, blockTime = 5),
            )
            TransactionProcessor(
                WalletScripts(keys, converter), storage.transactionStorage, storage.unspentOutputStorage, converter,
                revertUpToHeight = Int.MAX_VALUE, unsettledTxIds = emptySet(), onStatusChanged = { _, _, _ -> },
                onImpactChanged = { old, new -> changes += old to new },
            ).processTransactions(ownAddress, listOf(tx), currentBlockHeight = 100)
        }

        suspend fun stored() = storage.transactionStorage.getTransaction("3".repeat(64))!!
    }

    @Test
    fun aStoredSendWithChangeIsReportedAsUndecidedWithoutItsPrevouts() = runTest {
        val wallet = StoredTransaction()
        wallet.process(own = 1_000_000, foreign = 10_000, change = 400_000)
        assertEquals(TransactionType.OUTGOING, wallet.stored().type)

        // Only the change looks like ours now, as if 400,000 sats had come in.
        wallet.process(own = 1_000_000, foreign = 10_000, change = 400_000, withPrevouts = false)

        assertEquals(wallet.stored() to null, wallet.changes.single())
    }

    @Test
    fun aWrongTypeIsReportedAlsoWhenTheAmountIsRight() = runTest {
        val wallet = StoredTransaction()
        wallet.process(own = 950_000, foreign = 100_000, change = 1_000_000)
        val right = wallet.stored()
        assertEquals(TransactionType.SELF, right.type)
        assertEquals(50_000L, right.amount)

        // As stored while neither the key of the input nor one of an equal output was known.
        val wrong = right.copy(type = TransactionType.INCOMING, fee = null)
        wallet.storage.transactionStorage.saveTransaction(wrong)
        wallet.process(own = 950_000, foreign = 100_000, change = 1_000_000)

        assertEquals(wrong to right, wallet.changes.single())
    }

    @Test
    fun theProcessorAloneDoesNotCorrectAStoredAmount() = runTest {
        val wallet = SameKeyPayment()
        val status = ApiTxStatus(confirmed = false)
        val row = wallet.process(withPrevout = true, status).single().copy(amount = -101_000)
        wallet.storage.transactionStorage.saveTransaction(row)

        wallet.process(withPrevout = true, status)

        val stored = wallet.storage.transactionStorage.getTransaction(row.txId)
        assertEquals(row, stored, "it can't tell whether the wallet knew more keys when it was stored")
    }

    private companion object {
        const val FOREIGN = "1BvBMSEYstWetqTFn5Au4m4GFg7xJaNVN2"
    }

    /**
     * Counts createScriptPubKey invocations so we can assert the processor
     * built its key index once instead of recomputing the scriptPubKey for
     * every key on every lookup.
     */
    private class CountingAddressConverter(network: Network) : AddressConverter(network) {
        var createScriptPubKeyCalls = 0
            private set

        override fun createScriptPubKey(publicKey: PublicKey, scriptType: ScriptType): ByteArray {
            createScriptPubKeyCalls++
            return super.createScriptPubKey(publicKey, scriptType)
        }
    }

    /**
     * Anchors PR-10 (audit finding H9). The lookup of a vout once called
     * createScriptPubKey for every wallet key, making the per-tx cost
     * O(keys × vouts). Now [WalletScripts] derives the script of each key once,
     * and the processor looks each vout up in that set.
     *
     * With 20 keys and 8 vouts hitting the script-pubkey path, the old code would
     * call createScriptPubKey at least 20 × 8 = 160 times. The new code calls it
     * exactly 20 times (once per key during the one-shot index build), and
     * critically NOT proportional to the vout count.
     */
    @Test
    fun theProcessorDoesNotDeriveTheScriptsAgainForEachVout() = runTest {
        val hd = HDWalletManager.fromMnemonic(testMnemonic, "", Purpose.BIP49, Network.MAINNET)
        val converter = CountingAddressConverter(Network.MAINNET)
        val storage = InMemoryWalletStorage()
        val pkm = PublicKeyManager(HdWalletKeySource(hd), storage.publicKeyStorage, gapLimit = 20)
        pkm.initialize()  // fills 20 external + 20 internal keys

        val totalKeys = pkm.getAllPublicKeys().size
        assertEquals(40, totalKeys, "fixture should derive 40 keys (20 external + 20 internal)")

        // Reset the counter — initialize() may have invoked createScriptPubKey
        // for internal wallet bookkeeping (it doesn't today, but we want a clean
        // baseline against the index-build phase regardless).
        val baseline = converter.createScriptPubKeyCalls

        val processor = TransactionProcessor(
            publicKeyManager = pkm,
            transactionStorage = storage.transactionStorage,
            utxoStorage = storage.unspentOutputStorage,
            addressConverter = converter,
        )

        // 8 fake txs each with a P2SH vout that doesn't match any of our keys.
        // Each vout is a lookup in the scriptPubKey index.
        val unknownP2shScript = "a91400112233445566778899aabbccddeeff0011223387"  // OP_HASH160 <20> OP_EQUAL
        val txs = (0 until 8).map { i ->
            ApiTransaction(
                txid = i.toString().repeat(64).take(64),
                version = 2, locktime = 0,
                vin = emptyList(),
                vout = listOf(
                    ApiVout(
                        scriptPubKey = unknownP2shScript,
                        scriptPubKeyAddress = "3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy",
                        value = 100,
                    )
                ),
                size = 100, weight = 400, fee = 100,
                status = ApiTxStatus(confirmed = true, blockHeight = 1, blockTime = 0),
            )
        }

        processor.processTransactions(
            address = "3J98t1WpEZ73CNmQviecrnyiWrnqRhWNLy",
            transactions = txs,
            currentBlockHeight = 1,
        )

        val callsDuringProcessing = converter.createScriptPubKeyCalls - baseline
        // The index build is exactly one createScriptPubKey call per wallet key.
        // Anything proportional to the vout count would indicate the old per-vout
        // rescan slipped back in.
        assertEquals(
            totalKeys,
            callsDuringProcessing,
            "scriptPubKey index should be built once per processor (one call per key); " +
                "got $callsDuringProcessing calls for $totalKeys keys and ${txs.size} vouts",
        )
        // Belt-and-suspenders: explicitly check we're not scaling with vouts.
        assertTrue(
            callsDuringProcessing < totalKeys * 2,
            "calls scaled with vouts — PR-10 index rebuild regression",
        )
    }
}
