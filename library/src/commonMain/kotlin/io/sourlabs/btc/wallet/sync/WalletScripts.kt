package io.sourlabs.btc.wallet.sync

import fr.acinq.bitcoin.ByteVector
import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.keys.PublicKeyManager

/**
 * The scriptPubKeys of the wallet's keys. Each one is derived once, also when many
 * [TransactionProcessor]s share this: for BIP-86, one derivation is a taproot key tweak.
 *
 * Not safe for concurrent use.
 */
internal class WalletScripts(
    private val publicKeyManager: PublicKeyManager,
    private val addressConverter: AddressConverter
) {
    private val scriptByPath = mutableMapOf<String, ByteVector>()

    /** The script of each key that the wallet has now. Reads the keys again on each call. */
    suspend fun load(): Set<ByteVector> = publicKeyManager.getAllPublicKeys().mapTo(mutableSetOf()) { key ->
        scriptByPath.getOrPut(key.path) { ByteVector(addressConverter.createScriptPubKey(key)) }
    }
}
