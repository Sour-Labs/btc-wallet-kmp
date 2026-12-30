package io.sourlabs.btc.wallet.transactions

import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Transaction
import io.sourlabs.btc.wallet.api.InvalidAddressException
import io.sourlabs.btc.wallet.api.InvalidAmountException
import io.sourlabs.btc.wallet.api.SigningException
import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.keys.HDWalletManager
import io.sourlabs.btc.wallet.keys.HdWalletKeySource
import io.sourlabs.btc.wallet.keys.PublicKeyManager
import io.sourlabs.btc.wallet.models.BlockInfo
import io.sourlabs.btc.wallet.models.Network
import io.sourlabs.btc.wallet.models.Purpose
import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.TransactionType
import io.sourlabs.btc.wallet.models.UnspentOutput
import io.sourlabs.btc.wallet.models.WalletPublicKey
import io.sourlabs.btc.wallet.storage.InMemoryWalletStorage
import io.sourlabs.btc.wallet.utxo.UnspentOutputProvider
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

/**
 * Covers PR-02 (audit finding C2): after create*() succeeds, the wallet must reflect the
 * spend locally — input/change keys marked used, spent UTXOs removed, PENDING tx saved —
 * so the next create*() in the same process doesn't reuse the same change address or
 * double-spend the same UTXOs.
 */
class TransactionCreatorTest {

    private val testMnemonic = listOf(
        "abandon", "abandon", "abandon", "abandon", "abandon", "abandon",
        "abandon", "abandon", "abandon", "abandon", "abandon", "about"
    )

    // A well-known external (non-wallet) destination from the BIP-173 test vectors.
    private val externalDestination = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"

    private suspend fun newFixture(explorerTip: BlockInfo? = null): Fixture {
        val hd = HDWalletManager.fromMnemonic(testMnemonic, "", Purpose.BIP84, Network.MAINNET)
        val converter = AddressConverter(Network.MAINNET)
        val storage = InMemoryWalletStorage()
        // Test UTXOs are stamped with blockHeight = 100; seeding the tip at 110
        // gives them 11 confirmations — well above the threshold so they're
        // selectable. PR-09 changed confirmations to be derived from the tip
        // rather than stored on each UTXO, so this seeding step replaces the
        // old "confirmations = 6" field on test fixtures.
        storage.blockInfoStorage.saveBlockInfo(BlockInfo(height = 110, hash = "h", timestamp = Clock.System.now().epochSeconds))
        val pkm = PublicKeyManager(HdWalletKeySource(hd), storage.publicKeyStorage, gapLimit = 20)
        val provider = UnspentOutputProvider(
            storage = storage.unspentOutputStorage,
            blockInfoStorage = storage.blockInfoStorage,
            confirmationsThreshold = 1,
        )
        val creator = TransactionCreator(
            hdWalletManager = hd,
            publicKeyManager = pkm,
            utxoProvider = provider,
            addressConverter = converter,
            transactionStorage = storage.transactionStorage,
            unspentOutputStorage = storage.unspentOutputStorage,
            explorerTip = { explorerTip },
        )
        return Fixture(hd, converter, storage, pkm, creator)
    }

    private data class Fixture(
        val hd: HDWalletManager,
        val converter: AddressConverter,
        val storage: InMemoryWalletStorage,
        val publicKeyManager: PublicKeyManager,
        val creator: TransactionCreator,
    )

    private fun utxoBoundTo(
        key: WalletPublicKey,
        converter: AddressConverter,
        txidHexSeed: Int,
        value: Long,
    ): UnspentOutput {
        val txidHex = txidHexSeed.toString(16).padStart(64, '0')
        return UnspentOutput(
            transactionHash = ByteVector32.fromValidHex(txidHex),
            outputIndex = 0,
            value = value,
            scriptPubKey = converter.createScriptPubKey(key.publicKey, key.scriptType),
            scriptType = key.scriptType,
            publicKeyPath = key.path,
            blockHeight = 100,
            isSpendable = true,
        )
    }

    @Test
    fun createMarksInputAndChangeKeysUsedAndRemovesSpentUtxos() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        val seedUtxo = utxoBoundTo(externalKeys[0], f.converter, txidHexSeed = 1, value = 100_000)
        f.storage.unspentOutputStorage.saveUtxo(seedUtxo)

        val tx = f.creator.create(externalDestination, amount = 30_000, feeRate = 1)

        // The selected UTXO is gone from local storage.
        val remaining = f.storage.unspentOutputStorage.getAllUtxos()
        assertEquals(0, remaining.size, "spent UTXO should be deleted")

        // The input key is marked used.
        val refreshedInputKey = f.publicKeyManager.findByPath(externalKeys[0].path)!!
        assertTrue(refreshedInputKey.isUsed, "input key should be marked used")

        // Exactly one internal key is now used (the change key picked by the builder).
        val usedChangeKeys = f.publicKeyManager.getInternalPublicKeys().filter { it.isUsed }
        assertEquals(1, usedChangeKeys.size, "exactly one change key should be marked used")

        // A PENDING tx with the right txId, negative net amount, and known fee is saved.
        val saved = f.storage.transactionStorage.getTransaction(tx.txId)!!
        assertEquals(TransactionStatus.PENDING, saved.status)
        assertEquals(TransactionType.OUTGOING, saved.type)
        assertEquals(tx.fee, saved.fee)
        assertTrue(saved.amount < 0, "outgoing tx amount should be negative")
    }

    @Test
    fun secondCreateUsesDifferentChangeKeyAndDifferentUtxos() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }

        // Two separately-keyed UTXOs of 100k each. After a 30k spend, exactly one
        // should be consumed; the second create() must pick the other.
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, 100_000))
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[1], f.converter, 2, 100_000))

        val tx1 = f.creator.create(externalDestination, amount = 30_000, feeRate = 1)
        val internalKeysAfterFirst = f.publicKeyManager.getInternalPublicKeys()
            .filter { it.isUsed }
            .map { it.path }
        val utxosAfterFirst = f.storage.unspentOutputStorage.getAllUtxos().map { it.id }

        val tx2 = f.creator.create(externalDestination, amount = 30_000, feeRate = 1)
        val internalKeysAfterSecond = f.publicKeyManager.getInternalPublicKeys()
            .filter { it.isUsed }
            .map { it.path }
        val utxosAfterSecond = f.storage.unspentOutputStorage.getAllUtxos().map { it.id }

        // Different change keys.
        assertEquals(1, internalKeysAfterFirst.size)
        assertEquals(2, internalKeysAfterSecond.size, "second send should mark a new change key used")
        assertNotEquals(internalKeysAfterFirst.first(), internalKeysAfterSecond.last())

        // Different UTXOs consumed.
        assertEquals(1, utxosAfterFirst.size, "one UTXO remaining after first send")
        assertEquals(0, utxosAfterSecond.size, "all UTXOs consumed after second send")

        // tx1 and tx2 are distinct.
        assertNotEquals(tx1.txId, tx2.txId)

        // Two PENDING entries in history.
        val pending = f.storage.transactionStorage.getTransactions()
            .filter { it.status == TransactionStatus.PENDING }
            .map { it.txId }
        assertEquals(2, pending.size)
        assertContains(pending, tx1.txId)
        assertContains(pending, tx2.txId)
    }

    @Test
    fun selfSendAmountIsNegativeFeeOnly() = runTest {
        // Self-send (destination is one of our own addresses, e.g. consolidation):
        // the wallet's net change is just -fee — the destination amount comes back
        // to us. Anchors against the bug where outputAmount only counted the change
        // output and ignored wallet-owned destination outputs.
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }

        // Destination = our own external key #0.
        val ownDestinationAddress = f.converter.toP2WPKHAddress(externalKeys[0].publicKey)
        // Fund: 100k on external key #1.
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[1], f.converter, 1, 100_000))

        val tx = f.creator.create(ownDestinationAddress, amount = 30_000, feeRate = 1)
        val saved = f.storage.transactionStorage.getTransaction(tx.txId)!!

        assertEquals(
            -tx.fee, saved.amount,
            "self-send amount should be -fee only (destination returns to wallet)"
        )
    }

    // ─── PR-08 regression anchors: up-front transaction validation ───

    @Test
    fun createRejectsInvalidAddressWithInvalidAddressException() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val ex = assertFailsWith<InvalidAddressException> {
            f.creator.create("not-a-bitcoin-address", amount = 30_000, feeRate = 1)
        }
        assertEquals("not-a-bitcoin-address", ex.address)
    }

    @Test
    fun createRejectsZeroAmountWithInvalidAmountException() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        assertFailsWith<InvalidAmountException> {
            f.creator.create(externalDestination, amount = 0, feeRate = 1)
        }
    }

    @Test
    fun createRejectsNegativeAmountWithInvalidAmountException() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        assertFailsWith<InvalidAmountException> {
            f.creator.create(externalDestination, amount = -100, feeRate = 1)
        }
    }

    @Test
    fun createRejectsSubDustAmount() = runTest {
        // P2WPKH dust threshold is 3 × 68 = 204 sats. 100 sats would be network-rejected.
        val f = newFixture()
        f.publicKeyManager.initialize()
        val ex = assertFailsWith<InvalidAmountException> {
            f.creator.create(externalDestination, amount = 100, feeRate = 1)
        }
        assertTrue(ex.message!!.contains("dust"), "error should mention dust: was ${ex.message}")
    }

    @Test
    fun createRejectsZeroFeeRate() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        assertFailsWith<InvalidAmountException> {
            f.creator.create(externalDestination, amount = 30_000, feeRate = 0)
        }
    }

    // ─── Subtract-fee accounting (crypto review F2/F3) ───

    /**
     * F2 reproduction: a subtract-fee send whose selection lands in the
     * no-change branch must not pay the fee twice. The reported fee and the
     * actual on-chain fee (inputs − outputs) have to be the same number.
     */
    @Test
    fun subtractFeeReportedFeeMatchesOnChainFee() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, 100_000))

        val tx = f.creator.create(
            toAddress = externalDestination,
            amount = 98_500,
            feeRate = 10,
            subtractFeeFromAmount = true,
        )

        val outputTotal = tx.transaction.txOut.sumOf { it.amount.toLong() }
        val onChainFee = 100_000 - outputTotal
        assertEquals(tx.fee, onChainFee, "reported fee must equal the on-chain fee (inputs − outputs)")
        assertEquals(100_000, outputTotal + tx.fee, "destination + change + fee must equal total input")
    }

    /**
     * F2, no-change branch: when the subtract-fee residual is sub-dust the fee
     * absorbs it — but only once. Destination gets totalInput − fee.
     */
    @Test
    fun subtractFeeNoChangePaysReportedFeeOnly() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, 100_000))

        // Residual (100_000 − 99_710 = 290) is below P2WPKH dust (294) → no change output.
        val tx = f.creator.create(
            toAddress = externalDestination,
            amount = 99_710,
            feeRate = 10,
            subtractFeeFromAmount = true,
        )

        assertEquals(1, tx.transaction.txOut.size, "sub-dust residual must not produce a change output")
        val destination = tx.transaction.txOut[0].amount.toLong()
        assertEquals(100_000 - tx.fee, destination, "destination must receive totalInput − fee")
    }

    /**
     * F3 reproduction: amount ≤ fee with subtractFeeFromAmount used to sign a
     * negative-value destination output and corrupt local state (UTXOs deleted,
     * PENDING tx persisted) before the guaranteed-to-fail broadcast. It must
     * throw InvalidAmountException before signing/recording instead.
     */
    @Test
    fun subtractFeeRejectsAmountBelowFeeAndLeavesStateUntouched() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, 100_000))

        assertFailsWith<InvalidAmountException> {
            f.creator.create(
                toAddress = externalDestination,
                amount = 600,
                feeRate = 500, // fee (~71k sats) dwarfs the amount
                subtractFeeFromAmount = true,
            )
        }

        // No state mutation: UTXO still spendable, no keys burned, no PENDING tx.
        assertEquals(1, f.storage.unspentOutputStorage.getAllUtxos().size, "UTXO must not be deleted")
        assertEquals(0, f.publicKeyManager.getExternalPublicKeys().count { it.isUsed })
        assertEquals(0, f.publicKeyManager.getInternalPublicKeys().count { it.isUsed })
        assertEquals(0, f.storage.transactionStorage.getTransactions().size, "no PENDING tx must be persisted")
    }

    /**
     * Change above the P2WPKH dust limit (294) but below the old fixed 546 is
     * kept: 600 sats from coins of 600 and 684 at 1 sat/vB pays 210, not 684.
     */
    @Test
    fun keepsChangeAboveP2wpkhDustLimit() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, 600))
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[1], f.converter, 2, 684))

        val tx = f.creator.create(externalDestination, amount = 600, feeRate = 1)

        assertEquals(210, tx.fee)
        assertEquals(listOf(474L, 600L), tx.transaction.txOut.map { it.amount.toLong() }.sorted())
    }

    /**
     * With subtractFeeFromAmount, a residual at or above the change dust limit
     * stays change even when the change output's fee leaves the destination
     * below dust. The send must fail, as in Bitcoin Core, rather than drop the
     * change to rescue the destination. With a 1,900-sat coin that would give
     * 400 sats to the miner (what the old fixed 546 limit did); with a
     * 100,000-sat coin, 98,500.
     */
    @Test
    fun subtractFeeRejectsSubDustDestinationInsteadOfDroppingChange() = runTest {
        for (coin in listOf(1_900L, 100_000L)) {
            val f = newFixture()
            f.publicKeyManager.initialize()
            val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
            f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, coin))

            // At 10 sat/vB the fee is 1,420 with change and 1,110 without: the destination
            // gets 1,500 − 1,420 = 80 (dust), or 390 if the change were dropped.
            val ex = assertFailsWith<InvalidAmountException>("coin $coin") {
                f.creator.create(
                    toAddress = externalDestination,
                    amount = 1_500,
                    feeRate = 10,
                    subtractFeeFromAmount = true,
                )
            }
            assertContains(ex.message!!, "would receive 80 sats")

            assertEquals(1, f.storage.unspentOutputStorage.getAllUtxos().size, "UTXO must not be deleted")
            assertEquals(0, f.publicKeyManager.getExternalPublicKeys().count { it.isUsed })
            assertEquals(0, f.publicKeyManager.getInternalPublicKeys().count { it.isUsed })
            assertEquals(0, f.storage.transactionStorage.getTransactions().size, "no PENDING tx must be persisted")
        }
    }

    /**
     * Sending the wallet's exact balance with subtractFeeFromAmount is the
     * canonical use of the flag. It used to fail with InsufficientFunds because
     * selection demanded totalInput ≥ amount + fee even in subtract-fee mode.
     */
    @Test
    fun subtractFeeAllowsSendingExactBalance() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, 100_000))

        val tx = f.creator.create(
            toAddress = externalDestination,
            amount = 100_000, // the full balance
            feeRate = 10,
            subtractFeeFromAmount = true,
        )

        assertEquals(1, tx.transaction.txOut.size, "exact-balance send has no change output")
        assertEquals(100_000 - tx.fee, tx.transaction.txOut[0].amount.toLong())
        assertEquals(0, f.storage.unspentOutputStorage.getAllUtxos().size, "balance fully spent")
    }

    /**
     * getSendInfo must quote the same numbers create() then produces — it used
     * to ignore subtract-fee entirely.
     */
    @Test
    fun getSendInfoMatchesCreateForSubtractFee() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, 100_000))

        // Quote first — create() consumes the UTXO.
        val info = f.creator.getSendInfo(
            toAddress = externalDestination,
            amount = 98_500,
            feeRate = 10,
            subtractFeeFromAmount = true,
        )!!
        val tx = f.creator.create(
            toAddress = externalDestination,
            amount = 98_500,
            feeRate = 10,
            subtractFeeFromAmount = true,
        )

        assertEquals(tx.fee, info.fee, "quoted fee must match the created transaction's fee")
        val destination = destinationIndex(f, tx)
        assertEquals(tx.transaction.txOut[destination].amount.toLong(), info.amount, "quoted amount must match the destination output")
        assertEquals(tx.transaction.txOut.size == 2, info.hasChange)
        if (info.hasChange) {
            assertEquals(tx.transaction.txOut[1 - destination].amount.toLong(), info.change, "quoted change must match the change output")
        }
    }

    /**
     * Regression pin: non-subtract-fee accounting is untouched — destination
     * gets exactly the requested amount and the fee rides on top.
     */
    @Test
    fun nonSubtractFeeAccountingUnchanged() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, 100_000))

        val tx = f.creator.create(externalDestination, amount = 30_000, feeRate = 1)

        assertEquals(30_000, tx.transaction.txOut[destinationIndex(f, tx)].amount.toLong(), "destination gets the exact requested amount")
        val outputTotal = tx.transaction.txOut.sumOf { it.amount.toLong() }
        assertEquals(tx.fee, 100_000 - outputTotal, "reported fee equals on-chain fee")
    }

    private fun destinationIndex(f: Fixture, tx: CreatedTransaction): Int {
        val script = f.converter.addressToScriptPubKey(externalDestination)!!
        return tx.transaction.txOut.indexOfFirst { it.publicKeyScript.contentEquals(script) }
    }

    // ─── Output order and lock time (crypto review F11) ───

    /** [create] checks the signatures with the script interpreter, so both orders are valid spends. */
    @Test
    fun createRecordsTheRightChangeInBothPositions() = runTest {
        val positions = List(50) {
            val f = newFixture()
            f.publicKeyManager.initialize()
            val key = f.publicKeyManager.getExternalPublicKeys().minBy { it.index }
            f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(key, f.converter, 1, 100_000))

            val tx = f.creator.create(externalDestination, amount = 30_000, feeRate = 1)

            val changeIndex = 1 - destinationIndex(f, tx)
            val changeKey = f.publicKeyManager.getInternalPublicKeys().single { it.isUsed }
            assertTrue(tx.transaction.txOut[changeIndex].publicKeyScript.contentEquals(f.converter.createScriptPubKey(changeKey)))
            assertEquals(-30_000 - tx.fee, f.storage.transactionStorage.getTransaction(tx.txId)!!.amount)
            changeIndex
        }

        assertEquals(setOf(0, 1), positions.toSet())
    }

    @Test
    fun everyTransactionIsLockedToTheTipHeight() = runTest {
        val builds = listOf<suspend (TransactionCreator, UnspentOutput, Boolean) -> Transaction>(
            { creator, _, rbf -> creator.create(externalDestination, 30_000, 1, rbfEnabled = rbf).transaction },
            { creator, utxo, rbf ->
                creator.createWithUtxos(externalDestination, 30_000, 1, listOf(utxo), rbfEnabled = rbf).transaction
            },
            { creator, _, rbf -> creator.createSweep(externalDestination, 1, rbfEnabled = rbf).transaction },
            { creator, _, rbf -> creator.buildUnsigned(externalDestination, 30_000, 1, rbfEnabled = rbf).transaction },
        )
        for (build in builds) {
            for (rbf in listOf(true, false)) {
                val f = newFixture()
                f.publicKeyManager.initialize()
                val key = f.publicKeyManager.getExternalPublicKeys().minBy { it.index }
                val utxo = utxoBoundTo(key, f.converter, 1, 100_000)
                f.storage.unspentOutputStorage.saveUtxo(utxo)

                val tx = build(f.creator, utxo, rbf)

                assertEquals(110, tx.lockTime)
                // The network ignores the lock time if every input has the final sequence.
                assertTrue(tx.txIn.all { it.sequence < 0xFFFFFFFFL })
            }
        }
    }

    @Test
    fun theLockTimeIsZeroWhenTheTipIsNotKnown() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        f.storage.blockInfoStorage.clear()
        val key = f.publicKeyManager.getExternalPublicKeys().minBy { it.index }
        val utxo = utxoBoundTo(key, f.converter, 1, 100_000)

        // The coin is given, because without a tip none counts as confirmed.
        val tx = f.creator.createWithUtxos(externalDestination, 30_000, 1, listOf(utxo))

        assertEquals(0, tx.transaction.lockTime)
    }

    private suspend fun lockTime(storedTip: BlockInfo, explorerTip: BlockInfo?): Long {
        val f = newFixture(explorerTip)
        f.publicKeyManager.initialize()
        f.storage.blockInfoStorage.saveBlockInfo(storedTip)
        val key = f.publicKeyManager.getExternalPublicKeys().minBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(key, f.converter, 1, 100_000))
        return f.creator.create(externalDestination, 30_000, 1).transaction.lockTime
    }

    private fun tip(height: Int, ageInHours: Int) =
        BlockInfo(height, hash = "h", timestamp = (Clock.System.now() - ageInHours.hours).epochSeconds)

    @Test
    fun theLockTimeIsTheLowerOfTheStoredTipAndTheTipOfTheExplorer() = runTest {
        assertEquals(108, lockTime(tip(110, ageInHours = 0), explorerTip = tip(108, ageInHours = 0)))
        assertEquals(110, lockTime(tip(110, ageInHours = 0), explorerTip = tip(112, ageInHours = 0)))
    }

    /** Bitcoin Core also takes 0 when its tip is more than 8 hours old. */
    @Test
    fun theLockTimeIsZeroWhenTheTipIsOld() = runTest {
        assertEquals(110, lockTime(tip(110, ageInHours = 7), explorerTip = null))
        assertEquals(0, lockTime(tip(110, ageInHours = 9), explorerTip = null))
        assertEquals(0, lockTime(tip(110, ageInHours = 0), explorerTip = tip(108, ageInHours = 9)))
    }

    // ─── Consensus-validity gate (crypto review F4) ───

    /**
     * A corrupt UTXO claiming [key]'s derivation path but carrying some other
     * key's scriptPubKey: the signer derives [key] and produces a witness that
     * can never satisfy the script — a consensus-invalid spend that must be
     * caught after signing and before any state is mutated.
     */
    private fun wrongScriptUtxo(
        key: WalletPublicKey,
        otherKey: WalletPublicKey,
        converter: AddressConverter,
    ): UnspentOutput = utxoBoundTo(key, converter, txidHexSeed = 1, value = 100_000).copy(
        scriptPubKey = converter.createScriptPubKey(otherKey.publicKey, otherKey.scriptType),
    )

    private suspend fun assertNoStateMutation(f: Fixture) {
        assertEquals(1, f.storage.unspentOutputStorage.getAllUtxos().size, "UTXO must not be deleted")
        assertEquals(0, f.publicKeyManager.getExternalPublicKeys().count { it.isUsed })
        assertEquals(0, f.publicKeyManager.getInternalPublicKeys().count { it.isUsed })
        assertEquals(0, f.storage.transactionStorage.getTransactions().size, "no PENDING tx must be persisted")
    }

    @Test
    fun createRejectsConsensusInvalidTxAndLeavesStateUntouched() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(wrongScriptUtxo(externalKeys[0], externalKeys[1], f.converter))

        assertFailsWith<SigningException> {
            f.creator.create(externalDestination, amount = 30_000, feeRate = 1)
        }
        assertNoStateMutation(f)
    }

    @Test
    fun createWithUtxosRejectsConsensusInvalidTxAndLeavesStateUntouched() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        val corrupt = wrongScriptUtxo(externalKeys[0], externalKeys[1], f.converter)
        f.storage.unspentOutputStorage.saveUtxo(corrupt)

        assertFailsWith<SigningException> {
            f.creator.createWithUtxos(externalDestination, amount = 30_000, feeRate = 1, utxos = listOf(corrupt))
        }
        assertNoStateMutation(f)
    }

    @Test
    fun createSweepRejectsConsensusInvalidTxAndLeavesStateUntouched() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(wrongScriptUtxo(externalKeys[0], externalKeys[1], f.converter))

        assertFailsWith<SigningException> {
            f.creator.createSweep(externalDestination, feeRate = 1)
        }
        assertNoStateMutation(f)
    }

    @Test
    fun createSweepRejectsZeroFeeRate() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, 100_000))
        assertFailsWith<InvalidAmountException> {
            f.creator.createSweep(externalDestination, feeRate = 0)
        }
    }

    @Test
    fun sweepRemovesAllSpendableUtxosAndPersistsPendingTx() = runTest {
        val f = newFixture()
        f.publicKeyManager.initialize()
        val externalKeys = f.publicKeyManager.getExternalPublicKeys().sortedBy { it.index }

        // Three small UTXOs across three keys.
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[0], f.converter, 1, 50_000))
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[1], f.converter, 2, 50_000))
        f.storage.unspentOutputStorage.saveUtxo(utxoBoundTo(externalKeys[2], f.converter, 3, 50_000))

        val tx = f.creator.createSweep(externalDestination, feeRate = 1)

        // Everything spent — sweep has no change.
        assertEquals(0, f.storage.unspentOutputStorage.getAllUtxos().size)
        // No internal key used (sweep has no change output).
        assertEquals(0, f.publicKeyManager.getInternalPublicKeys().count { it.isUsed })
        // All three external keys marked used.
        assertEquals(3, f.publicKeyManager.getExternalPublicKeys().count { it.isUsed })
        // PENDING tx persisted.
        val saved = f.storage.transactionStorage.getTransaction(tx.txId)!!
        assertEquals(TransactionStatus.PENDING, saved.status)
        assertEquals(TransactionType.OUTGOING, saved.type)
    }
}
