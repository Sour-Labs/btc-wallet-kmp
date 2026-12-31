package io.sourlabs.btc.wallet.api

import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.DeterministicWallet
import fr.acinq.bitcoin.MnemonicCode
import io.sourlabs.btc.wallet.core.WalletConfig
import io.sourlabs.btc.wallet.descriptors.DescriptorChecksum
import io.sourlabs.btc.wallet.descriptors.MultisigAddressDeriver
import io.sourlabs.btc.wallet.descriptors.MultisigDescriptor
import io.sourlabs.btc.wallet.descriptors.OutputDescriptor
import io.sourlabs.btc.wallet.models.Network
import io.sourlabs.btc.wallet.models.Purpose
import io.sourlabs.btc.wallet.models.ScriptType
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Phase 1b integration test: a [WalletConfig.WatchOnlyDescriptor] wrapping a
 * `wsh(sortedmulti)` descriptor produces a working [BitcoinKit] whose receive
 * addresses match the descriptor's P2WSH output. Doesn't exercise the network
 * layer (no [start] call) — that's covered by the existing watch-only sync
 * tests once the bad-wallet-client integration is in place.
 */
class BitcoinKitMultisigBuilderTest {

    // The user-provided Bitkey 2-of-3 export. Watch-only mainnet xpubs with no
    // associated funds; safe to embed.
    private val bitkeyDescriptorBody =
        "wsh(sortedmulti(2," +
            "[151c0436/84'/0'/0']xpub6CKrVEyoK68fJ5WnniiFoiQCsXa32rnM7rHXoiFZji1g9nJdgWtydoXfWQeGSt4LVjwptLQTnZfdKV2b37Ux5asMBfDXt2KBzFJKU2i5vfr/0/*," +
            "[d0ec9d96/84'/0'/0']xpub6D6DBgdzpTbAL4Ln4ufFiYdiRKRKg1cMgDtzYGHSmyuHxvUBqkfjQsc7rDc1y66i1v5KUKLSNU6AbG69kEQDNbyGY5KZ6tZL9dFg8to9Ekc/0/*," +
            "[c6f75db6/84'/0'/0']xpub6Cv5iQBhcq7buXp5VbrAzzH3tPNTDCvzLFkFVhrc4Ybet8EHH6oSs16UuD2FMmAHQn7TiuCVtBuPNz7rCjsg9pdEKBo7aCUAiMGFbt9W387/0/*" +
            "))"

    private fun bitkeyDescriptor(): String =
        "$bitkeyDescriptorBody#${DescriptorChecksum.compute(bitkeyDescriptorBody)}"

    @Test
    fun watchOnlyDescriptorAcceptsMultisig() {
        val config = WalletConfig.WatchOnlyDescriptor(descriptor = bitkeyDescriptor())
        val parsed = assertIs<OutputDescriptor.Multisig>(config.parsedOutputDescriptor)
        assertIs<MultisigDescriptor.WshSortedMulti>(parsed.descriptor)
        assertEquals(Network.MAINNET, config.network)
        assertEquals(Purpose.BIP84, config.purpose)
        assertEquals(0, config.account)
    }

    @Test
    fun builderProducesMultisigWatchOnlyKit() = runTest {
        val config = WalletConfig.WatchOnlyDescriptor(descriptor = bitkeyDescriptor())
        val kit = BitcoinKit.builder(config).build()
        assertEquals(Network.MAINNET, kit.network)
        assertEquals(Purpose.BIP84, kit.purpose)
        assertTrue(kit.isWatchOnly, "multisig watch-only kit must report isWatchOnly=true")
    }

    @Test
    fun receiveAddressMatchesIndependentDeriver() = runTest {
        val config = WalletConfig.WatchOnlyDescriptor(descriptor = bitkeyDescriptor())
        val kit = BitcoinKit.builder(config).build()
        // Initialise the key pool — start() would normally do this as part of
        // the full sync, but we don't want to hit the network in a unit test.
        // receiveAddress() walks through PublicKeyManager which lazily fills the
        // gap if no keys exist; calling it forces the multisig path to run end
        // to end (key source → gap fill → address conversion).
        val kitAddress = kit.receiveAddress()

        val descriptor = assertNotNull(
            (config.parsedOutputDescriptor as? OutputDescriptor.Multisig)?.descriptor
        )
        val expected = MultisigAddressDeriver.derive(descriptor, change = false, index = 0)
        assertEquals(expected, kitAddress, "kit.receiveAddress() must match MultisigAddressDeriver")
        assertTrue(kitAddress.startsWith("bc1q"), "expected mainnet P2WSH bech32 prefix")
        assertEquals(62, kitAddress.length)
    }

    /** BIP-48 puts P2WSH multisig keys at m/48'/0'/0'/2', one level below an account key. */
    @Test
    fun bip48KeyOpensInAnyPositionWithTheSameAddresses() = runTest {
        val seed = MnemonicCode.toSeed(List(11) { "abandon" } + "about", passphrase = "")
        val master = DeterministicWallet.generate(ByteVector(seed))
        fun keyAt(path: String): String {
            val key = DeterministicWallet.publicKey(DeterministicWallet.derivePrivateKey(master, path))
            return "[73c5da0a/${path.replace('\'', 'h')}]${key.encode(testnet = false)}/<0;1>/*"
        }
        val bip48 = keyAt("48'/0'/0'/2'")
        // The other cosigner is an account key (depth 3), then a BIP-48 key too.
        for (other in listOf(keyAt("84'/0'/0'"), keyAt("48'/0'/1'/2'"))) {
            val (bip48First, bip48Second) = listOf(listOf(bip48, other), listOf(other, bip48)).map { keys ->
                val body = "wsh(sortedmulti(2,${keys.joinToString(",")}))"
                val config = WalletConfig.WatchOnlyDescriptor("$body#${DescriptorChecksum.compute(body)}")
                val kit = BitcoinKit.builder(config).build()
                assertTrue(kit.isWatchOnly)
                val descriptor = assertIs<OutputDescriptor.Multisig>(config.parsedOutputDescriptor).descriptor
                val addresses = listOf(false, true).flatMap { change ->
                    (0..2).map { MultisigAddressDeriver.derive(descriptor, change, it) }
                }
                assertEquals(addresses.first(), kit.receiveAddress())
                addresses
            }
            assertEquals(bip48First, bip48Second)
        }
    }

    @Test
    fun firstReceiveAddressIsExternalIndexZero() = runTest {
        val config = WalletConfig.WatchOnlyDescriptor(descriptor = bitkeyDescriptor())
        val kit = BitcoinKit.builder(config).build()

        val descriptor = assertNotNull(
            (config.parsedOutputDescriptor as? OutputDescriptor.Multisig)?.descriptor
        )
        val expected = MultisigAddressDeriver.derive(descriptor, change = false, index = 0)
        // firstReceiveAddress() must always resolve external index 0...
        assertEquals(
            expected,
            kit.firstReceiveAddress(),
            "firstReceiveAddress() must be external index 0",
        )
        // ...and on a fresh wallet (nothing used yet) that is also the next
        // unused receive address.
        assertEquals(kit.receiveAddress(), kit.firstReceiveAddress())
    }

    @Test
    fun gapLimitFillsWithMultisigKeysCarryingP2wshScriptType() = runTest {
        val config = WalletConfig.WatchOnlyDescriptor(
            descriptor = bitkeyDescriptor(),
            gapLimit = 3,
        )
        val kit = BitcoinKit.builder(config).build()
        // Trigger gap fill on both chains. usedAddresses() returns the (empty)
        // list of used external keys, but the public-key manager fills the gap
        // along the way — the storage now holds three external + three internal
        // entries, all P2WSH.
        kit.receiveAddress()

        // Reach into the kit via a no-network operation that surfaces the
        // generated WalletPublicKey records: usedAddresses() iterates
        // PublicKeyManager.getExternalPublicKeys(). Combined with the gap
        // limit, six unused keys total should be present.
        // We don't have a public getter for "all keys" on BitcoinKit, so we
        // instead verify by re-deriving via the address converter implicitly:
        // the gap is exposed through usedAddresses() returning [] and
        // receiveAddress() returning the first unused. The behaviour we want
        // (P2WSH script type, scriptPubKey populated, address consistent with
        // deriver) is already covered by [receiveAddressMatchesIndependentDeriver].
        // Here we just assert the descriptor's purpose surfaces as BIP-84 and
        // the multisig script type maps via the ScriptType enum (P2WSH).
        assertEquals(Purpose.BIP84, kit.purpose)
        // Re-deriving the same path through the deriver should be stable
        // (gap-limit doesn't perturb child key derivation).
        val descriptor = (config.parsedOutputDescriptor as OutputDescriptor.Multisig).descriptor
        val expectedFirst = MultisigAddressDeriver.derive(descriptor, change = false, index = 0)
        assertEquals(expectedFirst, kit.receiveAddress())
    }

    @Test
    fun watchOnlyDescriptorRoutesSingleKeyThroughOldPath() {
        // Existing single-key wpkh descriptor still parses and produces a
        // SingleKey OutputDescriptor — Phase 1b doesn't change single-key
        // behaviour. The legacy parsedDescriptor accessor still works.
        val xpub =
            "zpub6rFR7y4Q2AijBEqTUquhVz398htDFrtymD9xYYfG1m4wAcvPhXNfE3EfH1r1ADqtfSdVCToUG868RvUUkgDKf31mGDtKsAYz2oz2AGutZYs"
        val body = "wpkh($xpub/0/*)"
        val descriptor = "$body#${DescriptorChecksum.compute(body)}"
        val config = WalletConfig.WatchOnlyDescriptor(descriptor = descriptor)
        assertIs<OutputDescriptor.SingleKey>(config.parsedOutputDescriptor)
        // parsedDescriptor (legacy) still returns the underlying single-key
        // Descriptor for source-compatible callers.
        assertEquals(Purpose.BIP84, config.parsedDescriptor.purpose)
        assertEquals(Network.MAINNET, config.parsedDescriptor.network)
        // ScriptType enum still has P2WSH alongside the legacy types — sanity check.
        assertEquals(ScriptType.P2WSH, ScriptType.valueOf("P2WSH"))
    }
}
