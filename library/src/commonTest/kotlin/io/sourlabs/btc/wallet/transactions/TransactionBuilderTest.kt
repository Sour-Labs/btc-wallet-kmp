package io.sourlabs.btc.wallet.transactions

import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.ByteVector32
import fr.acinq.bitcoin.Crypto
import fr.acinq.bitcoin.Satoshi
import fr.acinq.bitcoin.TxOut
import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.keys.HDWalletManager
import io.sourlabs.btc.wallet.models.Network
import io.sourlabs.btc.wallet.models.Purpose
import io.sourlabs.btc.wallet.models.ScriptType
import io.sourlabs.btc.wallet.models.UnspentOutput
import io.sourlabs.btc.wallet.models.WalletPublicKey
import io.sourlabs.btc.wallet.utxo.SelectionResult
import kotlin.test.Test
import kotlin.test.assertEquals

class TransactionBuilderTest {
    private val testMnemonic = listOf(
        "abandon", "abandon", "abandon", "abandon", "abandon", "abandon",
        "abandon", "abandon", "abandon", "abandon", "abandon", "about"
    )
    private val wallet = HDWalletManager.fromMnemonic(testMnemonic, "", Purpose.BIP84, Network.MAINNET)
    private val builder = TransactionBuilder(AddressConverter(Network.MAINNET))

    private fun createWalletPublicKey(isExternal: Boolean, index: Int): WalletPublicKey {
        val publicKey = wallet.derivePublicKey(isExternal, index)
        val path = wallet.getDerivationPath(isExternal, index)
        val hash = Crypto.hash160(publicKey.value)
        return WalletPublicKey(
            path = path,
            purpose = wallet.purpose,
            account = wallet.account,
            isExternal = isExternal,
            index = index,
            publicKey = publicKey,
            publicKeyHash = hash,
            isUsed = false
        )
    }

    private fun createUtxo(value: Long): UnspentOutput {
        return UnspentOutput(
            transactionHash = ByteVector32.Zeroes,
            outputIndex = 0,
            value = value,
            scriptPubKey = ByteArray(22),
            scriptType = ScriptType.P2WPKH,
            publicKeyPath = wallet.getDerivationPath(true, 0),
            blockHeight = 100,
            isSpendable = true
        )
    }

    /**
     * The builder emits SelectionResult.sendAmount verbatim — for subtract-fee
     * sends the selector already computed the post-subtraction amount, and
     * re-deriving it in the builder is what double-counted the fee (crypto
     * review F2).
     */
    @Test
    fun testSubtractFeeUsesSelectionAmountsVerbatim() {
        val utxo = createUtxo(110_000)
        // Subtract-fee selection for target 100_000: sendAmount is already
        // target − fee, change is totalInput − target.
        val selection = SelectionResult(
            selectedUtxos = listOf(utxo),
            totalInput = 110_000,
            sendAmount = 98_000,
            fee = 2_000,
            change = 10_000
        )

        val inputKey = createWalletPublicKey(true, 0)
        val changeKey = createWalletPublicKey(false, 0)
        val params = TransactionParams(
            toAddress = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
            amount = 100_000,
            feeRate = 1,
            subtractFeeFromAmount = true
        )

        val unsignedTx = builder.build(selection, params, changeKey, listOf(inputKey))
        val outputs = unsignedTx.transaction.txOut

        assertEquals(2, outputs.size)
        val changeIndex = unsignedTx.changeOutputIndex!!
        assertEquals(Satoshi(98_000), outputs[1 - changeIndex].amount)
        assertEquals(Satoshi(10_000), outputs[changeIndex].amount)
        assertEquals(2_000, unsignedTx.fee)
    }

    /** The memo stays last, and the change index follows the change output (crypto review F11). */
    @Test
    fun changeTakesBothPositionsAndItsIndexFollows() {
        val converter = AddressConverter(Network.MAINNET)
        val destination = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
        val destinationScript = ByteVector(converter.addressToScriptPubKey(destination)!!)
        val changeKey = createWalletPublicKey(false, 0)
        val changeScript = ByteVector(converter.createScriptPubKey(changeKey))
        val selection = SelectionResult(
            selectedUtxos = listOf(createUtxo(110_000)),
            totalInput = 110_000,
            sendAmount = 98_000,
            fee = 2_000,
            change = 10_000
        )
        val params = TransactionParams(destination, amount = 98_000, feeRate = 1, memo = byteArrayOf(1, 2, 3))

        val positions = List(200) {
            val unsignedTx = builder.build(selection, params, changeKey, listOf(createWalletPublicKey(true, 0)))
            val outputs = unsignedTx.transaction.txOut
            val changeIndex = unsignedTx.changeOutputIndex!!
            assertEquals(3, outputs.size)
            assertEquals(TxOut(Satoshi(10_000), changeScript), outputs[changeIndex])
            assertEquals(TxOut(Satoshi(98_000), destinationScript), outputs[1 - changeIndex])
            assertEquals(Satoshi(0), outputs[2].amount)
            changeIndex
        }

        assertEquals(setOf(0, 1), positions.toSet())
    }

    /**
     * No-change subtract-fee selection: the fee already absorbed the sub-dust
     * residual, so the destination must get sendAmount as-is. The pre-fix
     * builder would have paid the residual-inflated fee out of the destination
     * a second time (amount − fee = 98_290 instead of 98_590).
     */
    @Test
    fun testSubtractFeeNoChangeDoesNotDoubleCountFee() {
        val utxo = createUtxo(100_000)
        val selection = SelectionResult(
            selectedUtxos = listOf(utxo),
            totalInput = 100_000,
            sendAmount = 98_590,
            fee = 1_410, // feeWithoutChange + 300 sub-dust residual
            change = 0
        )

        val inputKey = createWalletPublicKey(true, 0)
        val params = TransactionParams(
            toAddress = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4",
            amount = 99_700,
            feeRate = 10,
            subtractFeeFromAmount = true
        )

        val unsignedTx = builder.build(selection, params, changeKey = null, listOf(inputKey))
        val outputs = unsignedTx.transaction.txOut

        assertEquals(1, outputs.size)
        assertEquals(Satoshi(98_590), outputs[0].amount)
        assertEquals(1_410, unsignedTx.fee)
        // Invariant: destination + fee == totalInput (no change output).
        assertEquals(selection.totalInput, outputs[0].amount.toLong() + unsignedTx.fee)
    }
}
