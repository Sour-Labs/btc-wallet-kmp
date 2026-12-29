package io.sourlabs.btc.wallet.keys

import io.sourlabs.btc.wallet.models.Purpose

/**
 * What the first letter of an extended key (`xpub`, `zprv`, ...) says about the key.
 * [purpose] is null for the BIP-32 letters `x` and `t`, which wallets export for
 * every purpose; only the SLIP-132 letters name one.
 *
 * This is the only list of the supported prefixes: bare keys, descriptor keys and
 * the error messages of both read it. The SLIP-132 multisig prefixes (`Ypub`, `Zpub`,
 * ...) are not in it.
 */
internal enum class ExtendedKeyVersion(
    private val letter: Char,
    val isMainnet: Boolean,
    val purpose: Purpose?,
) {
    X('x', isMainnet = true, purpose = null),
    Y('y', isMainnet = true, purpose = Purpose.BIP49),
    Z('z', isMainnet = true, purpose = Purpose.BIP84),
    T('t', isMainnet = false, purpose = null),
    U('u', isMainnet = false, purpose = Purpose.BIP49),
    V('v', isMainnet = false, purpose = Purpose.BIP84);

    companion object {
        /** The supported public prefixes, for an error message: `xpub/ypub/...`. */
        val publicPrefixes: String get() = prefixes("pub")

        /** The supported private prefixes, for an error message: `xprv/yprv/...`. */
        val privatePrefixes: String get() = prefixes("prv")

        /** The version of an extended public key, or null if [key] doesn't start like one. */
        fun ofPublicKey(key: String): ExtendedKeyVersion? = of(key, "pub")

        /** The version of an extended private key, or null if [key] doesn't start like one. */
        fun ofPrivateKey(key: String): ExtendedKeyVersion? = of(key, "prv")

        private fun prefixes(kind: String): String = entries.joinToString("/") { it.letter + kind }

        private fun of(key: String, kind: String): ExtendedKeyVersion? =
            entries.find { key.startsWith(it.letter + kind) }
    }
}
