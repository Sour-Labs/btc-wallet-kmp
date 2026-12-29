package io.sourlabs.btc.wallet.core

import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.DeterministicWallet
import fr.acinq.bitcoin.MnemonicCode
import io.sourlabs.btc.wallet.api.BitcoinKit
import io.sourlabs.btc.wallet.api.DescriptorException
import io.sourlabs.btc.wallet.api.WalletException
import io.sourlabs.btc.wallet.api.WalletInitializationException
import io.sourlabs.btc.wallet.descriptors.DescriptorChecksum
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Anchors PR-11 (audit finding M5): a malformed descriptor must surface
 * the parse failure from a clearly construction-related code path (the
 * `init {}` block) rather than from a data-class property initializer
 * that's harder to read in a stack trace.
 *
 * The behavior is observable as "the exception type is what the contract
 * documents" — DescriptorException for an unparseable descriptor — but the
 * point of this test is to lock that exception type in place so a future
 * refactor doesn't re-introduce the property-initializer style.
 */
class WatchOnlyDescriptorTest {

    @Test
    fun missingChecksumThrowsDescriptorException() {
        // No `#xxxxxxxx` checksum — DescriptorException.InvalidChecksum.
        assertFailsWith<DescriptorException> {
            WalletConfig.WatchOnlyDescriptor(descriptor = "wpkh(xpub6...)")
        }
    }

    @Test
    fun completelyMalformedThrowsDescriptorException() {
        assertFailsWith<DescriptorException> {
            WalletConfig.WatchOnlyDescriptor(descriptor = "this-is-not-a-descriptor")
        }
    }

    @Test
    fun gapLimitValidationStillRunsForValidDescriptor() {
        // require(gapLimit > 0) is also in init{}; verify the order doesn't
        // break it (the data class shouldn't silently accept gapLimit=0 just
        // because the parse step was deferred).
        val validDescriptor = buildValidWpkhDescriptor()
        assertFailsWith<IllegalArgumentException> {
            WalletConfig.WatchOnlyDescriptor(
                descriptor = validDescriptor,
                gapLimit = 0,
            )
        }
    }

    @Test
    fun masterKeyDescriptorFailsOnlyWhenTheWalletIsBuilt() {
        // The README tells import screens where each exception comes from. The key is the
        // master public key of BIP-32 test vector 1.
        val masterXpub = "xpub661MyMwAqRbcFtXgS5sYJABqqG9YLmC4Q1Rdap9gSE8NqtwybGhePY2gZ29ESFjqJoCu1Rupje8YtGqsefD265TMg7usUDFdp6W1EGMcet8"
        val body = "wpkh($masterXpub/<0;1>/*)"
        val config = WalletConfig.WatchOnlyDescriptor("$body#${DescriptorChecksum.compute(body)}")

        val ex = assertFailsWith<WalletInitializationException> { BitcoinKit.builder(config).build() }

        assertTrue(ex.message!!.contains("Got depth 0"), "was ${ex.message}")
    }

    /** The README names this limit. When the library opens such a wallet, correct the README too. */
    @Test
    fun bip48MultisigDescriptorFailsOnlyWhenTheWalletIsBuilt() {
        val seed = MnemonicCode.toSeed(List(11) { "abandon" } + "about", passphrase = "")
        val master = DeterministicWallet.generate(ByteVector(seed))
        val keys = listOf("48'/0'/0'/2'", "48'/0'/1'/2'").map { path ->
            val key = DeterministicWallet.publicKey(DeterministicWallet.derivePrivateKey(master, path))
            "[73c5da0a/${path.replace('\'', 'h')}]${key.encode(testnet = false)}/<0;1>/*"
        }
        val body = "wsh(sortedmulti(2,${keys.joinToString(",")}))"
        val config = WalletConfig.WatchOnlyDescriptor("$body#${DescriptorChecksum.compute(body)}")

        val ex = assertFailsWith<WalletException> { BitcoinKit.builder(config).build() }

        assertTrue(ex is WalletInitializationException, "was $ex")
        assertTrue(ex.message!!.contains("Got depth 4"), "was ${ex.message}")
    }

    private fun buildValidWpkhDescriptor(): String {
        // Account-level zpub from the BIP-84 canonical test vector wallet.
        val zpub = "zpub6rFR7y4Q2AijBEqTUquhVz398htDFrtymD9xYYfG1m4wAcvPhXNfE3EfH1r1ADqtfSdVCToUG868RvUUkgDKf31mGDtKsAYz2oz2AGutZYs"
        val body = "wpkh($zpub/0/*)"
        val checksum = DescriptorChecksum.compute(body)
        return "$body#$checksum"
    }
}
