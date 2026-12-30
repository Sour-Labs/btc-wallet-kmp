package io.sourlabs.btc.wallet.transactions

import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.DeterministicWallet
import fr.acinq.bitcoin.OutPoint
import fr.acinq.bitcoin.PrivateKey
import fr.acinq.bitcoin.PublicKey
import fr.acinq.bitcoin.Satoshi
import fr.acinq.bitcoin.Script
import fr.acinq.bitcoin.ScriptWitness
import fr.acinq.bitcoin.SigHash
import fr.acinq.bitcoin.SigVersion
import fr.acinq.bitcoin.Transaction
import fr.acinq.bitcoin.TxId
import fr.acinq.bitcoin.TxIn
import fr.acinq.bitcoin.psbt.Input
import fr.acinq.bitcoin.psbt.Psbt
import io.sourlabs.btc.wallet.api.PsbtException
import io.sourlabs.btc.wallet.models.Purpose
import io.sourlabs.btc.wallet.models.TransactionStatus
import io.sourlabs.btc.wallet.models.TransactionType
import io.sourlabs.btc.wallet.sync.NoExplorerClientException
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [PsbtFinalizer] must turn every form a hardware wallet returns into the
 * transaction the wallet built, refuse anything else before a broadcast is
 * possible, and record a broadcast spend the way a signed send is recorded.
 */
class PsbtFinalizerTest {

    // Another BIP-173 test vector (P2WSH), for an attacker's output.
    private val attackerScript =
        ByteVector(Script.write(Script.pay2wsh(ByteVector32.fromValidHex("1863143c14c5166804bd19203356da136c985678cd4d27a1b8c6329604903262"))))

    /** A wallet funded by two parents, and an unsigned PSBT that spends both with change. */
    private suspend fun builtPsbt(purpose: Purpose = Purpose.BIP84): Pair<PsbtTestWallet, PsbtDraft> {
        val wallet = PsbtTestWallet.create(descriptorConfig(purpose))
        wallet.fund(wallet.externalKey(0) to 60_000)
        wallet.fund(wallet.externalKey(1) to 60_000)
        return wallet to wallet.creator.build(EXTERNAL_DESTINATION, amount = 100_000, feeRate = 2, subtractFeeFromAmount = false)
    }

    private fun Psbt.bytes(): ByteArray = Psbt.write(this).toByteArray()

    private fun Transaction.hex(): String = ByteVector(Transaction.write(this)).toHex()

    private fun signedRaw(draft: PsbtDraft): Transaction = decode(draft).signAll().finalizeAll().extract().right!!

    /** The key the draft names for input [index]. */
    private fun keyFor(draft: PsbtDraft, index: Int): PrivateKey =
        DeterministicWallet.derivePrivateKey(TEST_MASTER, decode(draft).inputs[index].derivationPaths.values.single().keyPath).privateKey

    /** [tx] with input [index] re-signed (P2WPKH) by [key] under [sighashType]. */
    private fun resigned(tx: Transaction, draft: PsbtDraft, index: Int, key: PrivateKey, sighashType: Int): Transaction {
        val publicKey = PublicKey(tx.txIn[index].witness.stack[1])
        val amount = decode(draft).inputs[index].witnessUtxo!!.amount
        val signature = Transaction.signInput(
            tx, index, Script.pay2pkh(publicKey), sighashType, amount, SigVersion.SIGVERSION_WITNESS_V0, key
        )
        return tx.copy(txIn = tx.txIn.mapIndexed { i, txIn ->
            if (i == index) txIn.copy(witness = ScriptWitness(listOf(ByteVector(signature), publicKey.value))) else txIn
        })
    }

    private fun Psbt.withTx(tx: Transaction): Psbt = copy(global = global.copy(tx = tx))

    /** Refused with [T]; nothing reaches the explorer. */
    private inline fun <reified T : PsbtException> PsbtTestWallet.assertRefused(draft: PsbtDraft, signed: ByteArray) {
        assertFailsWith<T> { finalizer.finalize(draft, signed) }
        assertTrue(broadcasts.isEmpty())
    }

    @Test
    fun unfinalizedSignedPsbtFinalizesForEveryScriptType() = runTest {
        for (purpose in Purpose.entries) {
            val (wallet, draft) = builtPsbt(purpose)
            val unsigned = decode(draft)

            val signed = wallet.finalizer.finalize(draft, unsigned.signAll().bytes())

            // finalize() has run the consensus script checks on every input.
            assertEquals(unsigned.global.tx.txOut, signed.transaction.txOut, "$purpose")
            assertEquals(draft.fee, signed.fee, "$purpose")
        }
    }

    @Test
    fun draftsWithChangeInBothPositionsFinalize() = runTest {
        val positions = List(50) {
            val (wallet, draft) = builtPsbt()
            val unsigned = decode(draft)
            // The derivation is how the signer tells change apart from the payment.
            val change = unsigned.outputs.indexOfFirst { it.derivationPaths.isNotEmpty() }
            val changeScript = wallet.converter.createScriptPubKey(wallet.firstChangeKey())
            assertTrue(unsigned.global.tx.txOut[change].publicKeyScript.contentEquals(changeScript))
            assertEquals(Satoshi(100_000), unsigned.global.tx.txOut[1 - change].amount)
            assertEquals(100_000, draft.amount)

            val signed = wallet.finalizer.finalize(draft, unsigned.signAll().bytes())

            assertEquals(unsigned.global.tx.txOut, signed.transaction.txOut)
            assertEquals(110, signed.transaction.lockTime, "the tip height")
            change
        }

        assertEquals(setOf(0, 1), positions.toSet())
    }

    @Test
    fun transactionWithAnotherLockTimeIsRefused() = runTest {
        val (wallet, draft) = builtPsbt()

        val e = assertFailsWith<PsbtException.SignedTransactionMismatch> {
            wallet.finalizer.finalize(draft, Transaction.write(signedRaw(draft).copy(lockTime = 0)))
        }

        assertEquals(PsbtException.SignedTransactionMismatch.Part.LOCK_TIME, e.part)
    }

    @Test
    fun finalizedPsbtAndRawTransactionGiveTheSameTransactionForEveryScriptType() = runTest {
        for (purpose in Purpose.entries) {
            val (wallet, draft) = builtPsbt(purpose)
            val finalized = decode(draft).signAll().finalizeAll()
            val raw = finalized.extract().right!!
            val base64 = Base64.encode(finalized.bytes())

            val results = listOf(
                wallet.finalizer.finalize(draft, finalized.bytes()),
                wallet.finalizer.finalize(draft, base64),
                wallet.finalizer.finalize(draft, base64.encodeToByteArray()),
                wallet.finalizer.finalize(draft, base64.trimEnd('=').replace('+', '-').replace('/', '_')),
                wallet.finalizer.finalize(draft, ByteVector(finalized.bytes()).toHex()),
                wallet.finalizer.finalize(draft, Transaction.write(raw)),
                wallet.finalizer.finalize(draft, "  ${raw.hex()}\n"),
                wallet.finalizer.finalize(draft, "${raw.hex()}\n".encodeToByteArray()),
                // Pasted text can carry no-break spaces and line separators.
                wallet.finalizer.finalize(draft, "\u00A0${raw.hex()}\u2028"),
                wallet.finalizer.finalize(draft, "\u00A0${raw.hex()}\u2028".encodeToByteArray()),
            )

            results.forEach { assertEquals(raw, it.transaction, "$purpose") }
        }
    }

    @Test
    fun draftStillFinalizesAfterItsCoinsLeftStorage() = runTest {
        val (wallet, draft) = builtPsbt()
        val signed = decode(draft).signAll().bytes()
        // A sync saw the broadcast in the mempool and removed the spent UTXOs.
        wallet.storage.unspentOutputStorage.clear()

        assertEquals(draft.fee, wallet.finalizer.finalize(draft, signed).fee)
    }

    @Test
    fun draftOrSignedTransactionFromAnotherWalletIsRefused() = runTest {
        val (wallet, draft) = builtPsbt(Purpose.BIP84)
        val (otherWallet, _) = builtPsbt(Purpose.BIP86)
        val signedBytes = decode(draft).signAll().bytes()
        val signed = wallet.finalizer.finalize(draft, signedBytes)

        assertFailsWith<PsbtException.OtherWallet> { otherWallet.finalizer.finalize(draft, signedBytes) }
        assertFailsWith<PsbtException.OtherWallet> { otherWallet.finalizer.broadcast(signed) }
        assertTrue(otherWallet.broadcasts.isEmpty())
    }

    @Test
    fun signerCannotChangeTheAmountsThatAreChecked() = runTest {
        val (wallet, draft) = builtPsbt()
        val signed = decode(draft).signAll()
        // The signer's copy claims input 0 is worth 1 BTC more. It drops the parent
        // transaction too, as some signers do: ACINQ won't even read a PSBT whose
        // amount contradicts the parent it carries.
        val inflated = signed.copy(inputs = signed.inputs.mapIndexed { i, input ->
            if (i == 0 && input is Input.WitnessInput.PartiallySignedWitnessInput) {
                input.copy(txOut = input.txOut.copy(amount = input.txOut.amount + Satoshi(100_000_000)), nonWitnessUtxo = null)
            } else {
                input
            }
        })

        assertEquals(draft.fee, wallet.finalizer.finalize(draft, inflated.bytes()).fee)
    }

    @Test
    fun broadcastSendsTheTransactionAndRecordsTheSpend() = runTest {
        val (wallet, draft) = builtPsbt()
        val signed = wallet.finalizer.finalize(draft, decode(draft).signAll().bytes())

        val result = wallet.finalizer.broadcast(signed)

        assertEquals(signed.txId, result.getOrThrow())
        assertEquals(listOf(signed.transaction.hex()), wallet.broadcasts)
        assertTrue(wallet.storage.unspentOutputStorage.getAllUtxos().isEmpty(), "spent UTXOs removed")
        val recorded = wallet.storage.transactionStorage.getTransaction(signed.txId)!!
        assertEquals(TransactionStatus.PENDING, recorded.status)
        assertEquals(TransactionType.OUTGOING, recorded.type)
        assertEquals(signed.fee, recorded.fee)
        assertEquals(-(100_000 + signed.fee), recorded.amount)
        for (key in listOf(wallet.externalKey(0), wallet.externalKey(1), wallet.firstChangeKey())) {
            assertTrue(wallet.publicKeyManager.findByPath(key.path)!!.isUsed, "${key.path} used")
        }
    }

    @Test
    fun broadcastKeepsTheRecordOfAPollThatSawItFirst() = runTest {
        val (wallet, draft) = builtPsbt()
        val signed = wallet.finalizer.finalize(draft, decode(draft).signAll().bytes())
        // A poll found it in the mempool between the broadcast and the record.
        val polled = incoming(signed.transaction).copy(
            type = TransactionType.OUTGOING,
            status = TransactionStatus.PENDING,
            blockHeight = null,
            amount = -(100_000 + signed.fee),
        )
        wallet.storage.transactionStorage.saveTransaction(polled)

        wallet.finalizer.broadcast(signed).getOrThrow()

        assertEquals(polled, wallet.storage.transactionStorage.getTransaction(signed.txId))
    }

    @Test
    fun recordFailureAfterBroadcastStillReportsTheBroadcast() = runTest {
        val (wallet, draft) = builtPsbt()
        val signed = wallet.finalizer.finalize(draft, decode(draft).signAll().bytes())
        wallet.onBroadcast = { wallet.recordFailure = IllegalStateException("disk full") }

        assertEquals(signed.txId, wallet.finalizer.broadcast(signed).getOrThrow())
        assertEquals(1, wallet.broadcasts.size)
    }

    @Test
    fun paymentToTheWalletsOwnChangeAddressKeepsTheRealChangeKey() = runTest {
        val wallet = PsbtTestWallet.create(descriptorConfig(Purpose.BIP84))
        wallet.fund(wallet.externalKey(0) to 100_000)
        // Change goes to internal key 1; the payment to internal key 0, which
        // comes first among the wallet's keys.
        val paidKey = wallet.firstChangeKey()
        wallet.publicKeyManager.markAsUsed(paidKey.path)
        val changeKey = wallet.publicKeyManager.getInternalPublicKeys().single { it.index == 1 }
        val draft = wallet.creator.build(wallet.converter.toAddress(paidKey), 30_000, 2, false)
        val signed = wallet.finalizer.finalize(draft, decode(draft).signAll().bytes())

        wallet.finalizer.broadcast(signed).getOrThrow()

        assertTrue(wallet.publicKeyManager.findByPath(changeKey.path)!!.isUsed, "real change key used")
    }

    @Test
    fun failedBroadcastRecordsNothing() = runTest {
        val (wallet, draft) = builtPsbt()
        val signed = wallet.finalizer.finalize(draft, decode(draft).signAll().bytes())
        wallet.broadcastFailure = NoExplorerClientException()

        assertTrue(wallet.finalizer.broadcast(signed).isFailure)

        assertEquals(2, wallet.storage.unspentOutputStorage.getAllUtxos().size)
        assertTrue(wallet.storage.transactionStorage.getTransactions().isEmpty())
        assertTrue(wallet.publicKeyManager.getInternalPublicKeys().none { it.isUsed })
    }

    @Test
    fun unclearBroadcastRecordsTheSpend() = runTest {
        val (wallet, draft) = builtPsbt()
        val signed = wallet.finalizer.finalize(draft, decode(draft).signAll().bytes())
        wallet.broadcastFailure = IllegalStateException("connection reset")

        assertTrue(wallet.finalizer.broadcast(signed).isFailure)

        assertTrue(wallet.storage.unspentOutputStorage.getAllUtxos().none { it.isSpendable })
        assertEquals(TransactionStatus.PENDING, wallet.storage.transactionStorage.getTransaction(signed.txId)?.status)
        assertTrue(wallet.publicKeyManager.findByPath(wallet.firstChangeKey().path)!!.isUsed)

        // A second try that is rejected does not remove what the first one left.
        wallet.broadcastFailure = NoExplorerClientException()
        assertTrue(wallet.finalizer.broadcast(signed).isFailure)
        assertTrue(wallet.storage.unspentOutputStorage.getAllUtxos().none { it.isSpendable })
        assertTrue(wallet.storage.transactionStorage.exists(signed.txId))
    }

    @Test
    fun failedBroadcastKeepsWhatChangedInTheCoinsSinceTheDraft() = runTest {
        val (wallet, draft) = builtPsbt()
        val signed = wallet.finalizer.finalize(draft, decode(draft).signAll().bytes())
        // While the user signed, a sync saw a new height for one coin and the app locked the other.
        val coins = wallet.storage.unspentOutputStorage
        val (synced, locked) = coins.getAllUtxos()
        coins.saveUtxo(synced.copy(blockHeight = 105))
        coins.updateSpendability(locked.id, isSpendable = false)
        val before = coins.getAllUtxos()
        wallet.broadcastFailure = NoExplorerClientException()

        assertTrue(wallet.finalizer.broadcast(signed).isFailure)

        assertEquals(before, coins.getAllUtxos())
    }

    @Test
    fun aSpendThatCannotBeRecordedIsNotBroadcast() = runTest {
        val (wallet, draft) = builtPsbt()
        val signed = wallet.finalizer.finalize(draft, decode(draft).signAll().bytes())
        wallet.recordFailure = IllegalStateException("disk full")

        assertEquals("disk full", wallet.finalizer.broadcast(signed).exceptionOrNull()?.message)

        assertTrue(wallet.broadcasts.isEmpty())
        assertEquals(2, wallet.storage.unspentOutputStorage.getAllUtxos().size)
    }

    @Test
    fun psbtWithAnotherOutputIsRefused() = runTest {
        val (wallet, draft) = builtPsbt()
        val signed = decode(draft).signAll()
        val tx = signed.global.tx
        val redirected = tx.copy(txOut = tx.txOut.mapIndexed { i, out -> if (i == 0) out.copy(publicKeyScript = attackerScript) else out })
        val raised = tx.copy(txOut = tx.txOut.mapIndexed { i, out -> if (i == 0) out.copy(amount = out.amount + Satoshi(1_000)) else out })

        val e = assertFailsWith<PsbtException.SignedTransactionMismatch> {
            wallet.finalizer.finalize(draft, signed.withTx(redirected).bytes())
        }
        assertEquals(PsbtException.SignedTransactionMismatch.Part.OUTPUTS, e.part)
        wallet.assertRefused<PsbtException.SignedTransactionMismatch>(draft, signed.withTx(raised).bytes())
    }

    @Test
    fun rawTransactionWithOtherInputsOrFeeIsRefused() = runTest {
        val (wallet, draft) = builtPsbt()
        val raw = signedRaw(draft)
        val extraInput = TxIn(OutPoint(TxId(ByteVector32.fromValidHex("ff".repeat(32))), 0), 0xFFFFFFFDL)
        val change = raw.txOut.indexOfFirst { !it.publicKeyScript.contentEquals(wallet.converter.addressToScriptPubKey(EXTERNAL_DESTINATION)!!) }
        val tampered = listOf(
            raw.copy(txIn = raw.txIn + extraInput),
            raw.copy(txIn = raw.txIn.drop(1)),
            // Less change, so a higher fee.
            raw.copy(txOut = raw.txOut.mapIndexed { i, out -> if (i == change) out.copy(amount = out.amount - Satoshi(1_000)) else out }),
        )

        for (tx in tampered) {
            wallet.assertRefused<PsbtException.SignedTransactionMismatch>(draft, Transaction.write(tx))
        }
    }

    @Test
    fun missingSignatureIsRefused() = runTest {
        val (wallet, draft) = builtPsbt()

        wallet.assertRefused<PsbtException.SignatureInvalid>(draft, decode(draft).bytes())
    }

    @Test
    fun signatureFromAnotherKeyIsRefused() = runTest {
        val (wallet, draft) = builtPsbt()
        val otherKey = DeterministicWallet.derivePrivateKey(TEST_MASTER, "m/84'/0'/0'/0/7").privateKey

        val tampered = resigned(signedRaw(draft), draft, index = 0, key = otherKey, sighashType = SigHash.SIGHASH_ALL)

        wallet.assertRefused<PsbtException.SignatureInvalid>(draft, Transaction.write(tampered))
    }

    @Test
    fun signatureOverLessThanTheWholeTransactionIsRefusedForEveryScriptType() = runTest {
        // Valid signatures that leave the outputs, or the other inputs, open to change.
        val weakSighashes = listOf(SigHash.SIGHASH_NONE, SigHash.SIGHASH_ALL or SigHash.SIGHASH_ANYONECANPAY)
        for (purpose in Purpose.entries) {
            for (sighashType in weakSighashes) {
                val (wallet, draft) = builtPsbt(purpose)
                val weak = decode(draft).signAll(sighashType).finalizeAll()

                wallet.assertRefused<PsbtException.SignatureInvalid>(draft, weak.bytes())
                wallet.assertRefused<PsbtException.SignatureInvalid>(draft, Transaction.write(weak.extract().right!!))
            }
        }
    }

    @Test
    fun oneWeakSignatureAmongStrongOnesIsRefused() = runTest {
        for (index in 0..1) {
            val (wallet, draft) = builtPsbt()
            val weak = resigned(signedRaw(draft), draft, index, keyFor(draft, index), SigHash.SIGHASH_NONE)

            wallet.assertRefused<PsbtException.SignatureInvalid>(draft, Transaction.write(weak))
        }
    }

    @Test
    fun dataThatIsNeitherPsbtNorTransactionIsRefused() = runTest {
        val (wallet, draft) = builtPsbt()

        wallet.assertRefused<PsbtException.UnrecognizedSignedData>(draft, byteArrayOf(1, 2, 3))
        assertFailsWith<PsbtException.UnrecognizedSignedData> { wallet.finalizer.finalize(draft, "not signed data!") }
    }
}
