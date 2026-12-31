package io.sourlabs.btc.wallet.sync

import io.sourlabs.btc.wallet.keys.AddressConverter
import io.sourlabs.btc.wallet.keys.PublicKeyManager

/**
 * The scriptPubKeys of the wallet's keys, as hex. Each one is derived once, also when many
 * [TransactionProcessor]s share this: for BIP-86, one derivation is a taproot key tweak.
 *
 * Not safe for concurrent use.
 */
internal class WalletScripts(
    private val publicKeyManager: PublicKeyManager,
    private val addressConverter: AddressConverter
) {
    private val scriptByPath = mutableMapOf<String, String>()

    /** The script of each key that the wallet has now. Reads the keys again on each call. */
    suspend fun load(): Set<String> = publicKeyManager.getAllPublicKeys().mapTo(mutableSetOf()) { key ->
        scriptByPath.getOrPut(key.path) { addressConverter.createScriptPubKey(key).toHexKey() }
    }
}

internal fun ByteArray.toHexKey(): String = buildString(size * 2) {
    for (byte in this@toHexKey) {
        val v = byte.toInt() and 0xff
        if (v < 0x10) append('0')
        append(v.toString(16))
    }
}
