package io.sourlabs.btc.wallet.keys

import fr.acinq.bitcoin.DeterministicWallet.ExtendedPrivateKey
import fr.acinq.bitcoin.DeterministicWallet.ExtendedPublicKey
import io.sourlabs.btc.wallet.api.WalletInitializationException

/**
 * Decodes extended keys that come from the user.
 *
 * bitcoin-kmp quotes the whole input in its decode errors, and the input can be a pasted
 * secret. So this drops the original exception, also as a cause: a crash report prints
 * the causes too.
 */
internal object ExtendedKeyDecoder {

    fun publicKeyOrNull(key: String): ExtendedPublicKey? =
        try {
            ExtendedPublicKey.decode(key).second
        } catch (_: Exception) {
            null
        }

    /** @throws WalletInitializationException if [key] is not an extended public key. */
    fun publicKey(key: String): ExtendedPublicKey =
        publicKeyOrNull(key) ?: throw invalidPublicKey()

    /** @throws WalletInitializationException if [key] is not an extended private key. */
    fun privateKey(key: String): ExtendedPrivateKey =
        try {
            ExtendedPrivateKey.decode(key).second
        } catch (_: Exception) {
            throw invalidPrivateKey()
        }

    /** The error for a key that does not decode, or has no supported public prefix. */
    fun invalidPublicKey() = WalletInitializationException(
        "Not a valid extended public key (${ExtendedKeyVersion.publicPrefixes}); " +
            "check it for typos, and that it is not a private key"
    )

    /** The error for a key that does not decode, or has no supported private prefix. */
    fun invalidPrivateKey() = WalletInitializationException(
        "Not a valid extended private key (${ExtendedKeyVersion.privatePrefixes}); " +
            "check it for typos, and that it is not a public key"
    )
}
