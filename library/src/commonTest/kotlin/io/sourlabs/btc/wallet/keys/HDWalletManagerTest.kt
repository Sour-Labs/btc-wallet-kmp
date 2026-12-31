package io.sourlabs.btc.wallet.keys

import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.DeterministicWallet
import io.sourlabs.btc.wallet.api.WalletInitializationException
import io.sourlabs.btc.wallet.descriptors.Descriptor
import io.sourlabs.btc.wallet.descriptors.DescriptorChecksum
import io.sourlabs.btc.wallet.descriptors.MultisigDescriptor
import io.sourlabs.btc.wallet.descriptors.OutputDescriptor
import io.sourlabs.btc.wallet.keys.SeedManager.toSeed
import io.sourlabs.btc.wallet.models.Network
import io.sourlabs.btc.wallet.models.Purpose
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HDWalletManagerTest {

    // Standard BIP39 test mnemonic
    private val testMnemonic = listOf(
        "abandon", "abandon", "abandon", "abandon", "abandon", "abandon",
        "abandon", "abandon", "abandon", "abandon", "abandon", "about"
    )

    /** Build the account-level xprv at m/84'/0'/0' for the test mnemonic. */
    private fun accountXprvFor(purpose: Purpose, network: Network, account: Int = 0): String {
        val master = DeterministicWallet.generate(ByteVector(testMnemonic.toSeed()))
        val purposeKey = DeterministicWallet.derivePrivateKey(
            master, DeterministicWallet.hardened(purpose.value.toLong())
        )
        val coinKey = DeterministicWallet.derivePrivateKey(
            purposeKey, DeterministicWallet.hardened(network.coinType.toLong())
        )
        val accountKey = DeterministicWallet.derivePrivateKey(
            coinKey, DeterministicWallet.hardened(account.toLong())
        )
        return accountKey.encode(testnet = network != Network.MAINNET)
    }

    /** Encode the master xprv (depth 0) — used to anchor the rejection test. */
    private fun masterXprv(): String {
        val master = DeterministicWallet.generate(ByteVector(testMnemonic.toSeed()))
        return master.encode(testnet = false)
    }

    @Test
    fun testWalletCreationFromMnemonic() {
        val wallet = HDWalletManager.fromMnemonic(
            mnemonic = testMnemonic,
            purpose = Purpose.BIP84,
            network = Network.MAINNET
        )

        assertEquals(Purpose.BIP84, wallet.purpose)
        assertEquals(Network.MAINNET, wallet.network)
        assertEquals(0, wallet.account)
        assertTrue(!wallet.isWatchOnly)
    }

    @Test
    fun testKeyDerivation() {
        val wallet = HDWalletManager.fromMnemonic(
            mnemonic = testMnemonic,
            purpose = Purpose.BIP84,
            network = Network.MAINNET
        )

        // Derive first external key
        val pubKey0 = wallet.derivePublicKey(isExternal = true, index = 0)
        assertNotNull(pubKey0)
        assertEquals(33, pubKey0.value.size()) // Compressed public key

        // Derive second external key - should be different
        val pubKey1 = wallet.derivePublicKey(isExternal = true, index = 1)
        assertNotNull(pubKey1)
        assertTrue(pubKey0 != pubKey1)

        // Derive change key
        val changeKey = wallet.derivePublicKey(isExternal = false, index = 0)
        assertNotNull(changeKey)
        assertTrue(pubKey0 != changeKey)
    }

    @Test
    fun testDerivationPath() {
        val wallet = HDWalletManager.fromMnemonic(
            mnemonic = testMnemonic,
            purpose = Purpose.BIP84,
            network = Network.MAINNET
        )

        val path = wallet.getDerivationPath(isExternal = true, index = 5)
        assertEquals("m/84'/0'/0'/0/5", path)

        val changePath = wallet.getDerivationPath(isExternal = false, index = 3)
        assertEquals("m/84'/0'/0'/1/3", changePath)
    }

    @Test
    fun testDifferentPurposes() {
        val bip44Wallet = HDWalletManager.fromMnemonic(testMnemonic, purpose = Purpose.BIP44)
        val bip49Wallet = HDWalletManager.fromMnemonic(testMnemonic, purpose = Purpose.BIP49)
        val bip84Wallet = HDWalletManager.fromMnemonic(testMnemonic, purpose = Purpose.BIP84)
        val bip86Wallet = HDWalletManager.fromMnemonic(testMnemonic, purpose = Purpose.BIP86)

        // All should derive different keys for the same index
        val key44 = bip44Wallet.derivePublicKey(true, 0)
        val key49 = bip49Wallet.derivePublicKey(true, 0)
        val key84 = bip84Wallet.derivePublicKey(true, 0)
        val key86 = bip86Wallet.derivePublicKey(true, 0)

        assertTrue(key44 != key49)
        assertTrue(key49 != key84)
        assertTrue(key84 != key86)
    }

    @Test
    fun testTestnetCoinType() {
        val mainnetWallet = HDWalletManager.fromMnemonic(testMnemonic, network = Network.MAINNET)
        val testnetWallet = HDWalletManager.fromMnemonic(testMnemonic, network = Network.TESTNET)

        val mainnetPath = mainnetWallet.getDerivationPath(true, 0)
        val testnetPath = testnetWallet.getDerivationPath(true, 0)

        assertTrue(mainnetPath.contains("/0'/")) // coin type 0
        assertTrue(testnetPath.contains("/1'/")) // coin type 1
    }

    @Test
    fun fromExtendedPrivateKeyRejectsMasterDepth() {
        // Master xprvs are at BIP-32 depth 0. The library refuses them because
        // it can't tell whether the caller meant "use this as my account key
        // somehow" or "this is the master, please derive the account from it"
        // — the answers produce two different wallets, silently.
        val ex = assertFailsWith<WalletInitializationException> {
            HDWalletManager.fromExtendedPrivateKey(
                accountExtendedPrivateKey = masterXprv(),
                purpose = Purpose.BIP84,
                network = Network.MAINNET,
            )
        }
        assertTrue(
            ex.message!!.contains("depth 3"),
            "error should mention the expected depth: was ${ex.message}",
        )
        assertTrue(
            ex.message!!.contains("Got depth 0"),
            "error should name the actual depth: was ${ex.message}",
        )
    }

    @Test
    fun fromExtendedPrivateKeyAtAccountDepthMatchesFromMnemonic() {
        // The point of the account-level convention: if a caller exports the
        // account xprv from a hardware wallet and passes it here, the resulting
        // wallet must derive the same external/internal keys as the mnemonic-
        // backed wallet for the same seed.
        val accountXprv = accountXprvFor(Purpose.BIP84, Network.MAINNET)
        val fromXprv = HDWalletManager.fromExtendedPrivateKey(
            accountExtendedPrivateKey = accountXprv,
            purpose = Purpose.BIP84,
            network = Network.MAINNET,
        )
        val fromMnemonic = HDWalletManager.fromMnemonic(
            mnemonic = testMnemonic,
            purpose = Purpose.BIP84,
            network = Network.MAINNET,
        )
        for (i in 0..3) {
            assertEquals(
                fromMnemonic.derivePublicKey(true, i),
                fromXprv.derivePublicKey(true, i),
                "external key mismatch at index $i",
            )
            assertEquals(
                fromMnemonic.derivePrivateKey(true, i).privateKey,
                fromXprv.derivePrivateKey(true, i).privateKey,
                "external private key mismatch at index $i",
            )
        }
    }

    @Test
    fun testnet4DerivesSameKeysAsTestnet3() {
        // TESTNET4 shares BIP-44 coin type 1 with TESTNET (Testnet3), so HD
        // derivation paths are identical — only the underlying chain differs.
        // Anchors PR-12's TESTNET4 addition.
        val testnetWallet = HDWalletManager.fromMnemonic(
            testMnemonic, purpose = Purpose.BIP84, network = Network.TESTNET,
        )
        val testnet4Wallet = HDWalletManager.fromMnemonic(
            testMnemonic, purpose = Purpose.BIP84, network = Network.TESTNET4,
        )
        for (i in 0..3) {
            assertEquals(
                testnetWallet.derivePublicKey(true, i),
                testnet4Wallet.derivePublicKey(true, i),
                "TESTNET4 should derive identical external keys to TESTNET at index $i",
            )
            assertEquals(
                testnetWallet.derivePrivateKey(true, i).privateKey,
                testnet4Wallet.derivePrivateKey(true, i).privateKey,
                "TESTNET4 should derive identical external private keys to TESTNET at index $i",
            )
        }
    }

    @Test
    fun fromExtendedPublicKeyRejectsMasterDepth() {
        // Master xpubs are also depth 0; same rationale as the xprv case.
        val masterXpub = DeterministicWallet.publicKey(
            DeterministicWallet.generate(ByteVector(testMnemonic.toSeed()))
        ).encode(testnet = false)
        val ex = assertFailsWith<WalletInitializationException> {
            HDWalletManager.fromExtendedPublicKey(
                extendedPublicKey = masterXpub,
                purpose = Purpose.BIP84,
                network = Network.MAINNET,
            )
        }
        assertTrue(ex.message!!.contains("depth 3"))
    }

    /** An extended-key version: its private and public prefix, and what they stand for. */
    private class Version(
        val privateName: String,
        val privatePrefix: Int,
        val publicName: String,
        val publicPrefix: Int,
        val isMainnet: Boolean,
        val purposes: Set<Purpose>,
    )

    private val versions = listOf(
        Version(
            "xprv", DeterministicWallet.xprv, "xpub", DeterministicWallet.xpub,
            isMainnet = true, purposes = Purpose.entries.toSet(),
        ),
        Version(
            "yprv", DeterministicWallet.yprv, "ypub", DeterministicWallet.ypub,
            isMainnet = true, purposes = setOf(Purpose.BIP49),
        ),
        Version(
            "zprv", DeterministicWallet.zprv, "zpub", DeterministicWallet.zpub,
            isMainnet = true, purposes = setOf(Purpose.BIP84),
        ),
        Version(
            "tprv", DeterministicWallet.tprv, "tpub", DeterministicWallet.tpub,
            isMainnet = false, purposes = Purpose.entries.toSet(),
        ),
        Version(
            "uprv", DeterministicWallet.uprv, "upub", DeterministicWallet.upub,
            isMainnet = false, purposes = setOf(Purpose.BIP49),
        ),
        Version(
            "vprv", DeterministicWallet.vprv, "vpub", DeterministicWallet.vpub,
            isMainnet = false, purposes = setOf(Purpose.BIP84),
        ),
    )

    /**
     * Try every version with every network and purpose. [create] gets the key in the
     * given version, and must fail exactly when the version contradicts the arguments.
     */
    private fun checkVersions(
        nameOf: (Version) -> String,
        create: (Version, Purpose, Network) -> HDWalletManager,
    ) {
        for (version in versions) for (network in Network.entries) for (purpose in Purpose.entries) {
            val name = nameOf(version)
            val label = "$name with $network and $purpose"
            val networkMatches = version.isMainnet == (network == Network.MAINNET)
            if (networkMatches && purpose in version.purposes) {
                val wallet = create(version, purpose, network)
                assertEquals(network, wallet.network, label)
                assertEquals(purpose, wallet.purpose, label)
            } else {
                val ex = assertFailsWith<WalletInitializationException>(label) {
                    create(version, purpose, network)
                }
                val expected = if (networkMatches) purpose.name else network.name
                assertTrue(ex.message!!.contains("'$name'"), "$label: was ${ex.message}")
                assertTrue(ex.message!!.contains(" is $expected."), "$label: was ${ex.message}")
            }
        }
    }

    @Test
    fun fromExtendedPrivateKeyRejectsPrefixThatContradictsNetworkOrPurpose() {
        val key = DeterministicWallet.ExtendedPrivateKey
            .decode(accountXprvFor(Purpose.BIP84, Network.MAINNET)).second
        checkVersions({ it.privateName }) { version, purpose, network ->
            val encoded = key.encode(version.privatePrefix)
            assertTrue(encoded.startsWith(version.privateName), version.privateName)
            HDWalletManager.fromExtendedPrivateKey(encoded, purpose, network)
        }
    }

    @Test
    fun fromExtendedPublicKeyRejectsPrefixThatContradictsNetworkOrPurpose() {
        val key = HDWalletManager.fromMnemonic(testMnemonic).accountXpub
        checkVersions({ it.publicName }) { version, purpose, network ->
            val encoded = key.encode(version.publicPrefix)
            assertTrue(encoded.startsWith(version.publicName), version.publicName)
            HDWalletManager.fromExtendedPublicKey(encoded, purpose, network)
        }
    }

    /** The account keys that BIP-84 publishes for [testMnemonic], at m/84'/0'/0'. */
    @Test
    fun publishedBip84KeysOpenOnlyWithTheirNetworkAndPurpose() {
        val zprv = "zprvAdG4iTXWBoARxkkzNpNh8r6Qag3irQB8PzEMkAFeTRXxHpbF9z4QgEvBRmfvqWvGp42t42nvgGpNgYSJA9iefm1yYNZKEm7z6qUWCroSQnE"
        val zpub = "zpub6rFR7y4Q2AijBEqTUquhVz398htDFrtymD9xYYfG1m4wAcvPhXNfE3EfH1r1ADqtfSdVCToUG868RvUUkgDKf31mGDtKsAYz2oz2AGutZYs"
        val expected = HDWalletManager.fromMnemonic(testMnemonic).derivePublicKey(isExternal = true, index = 0)
        val fromZprv = HDWalletManager.fromExtendedPrivateKey(zprv)
        val fromZpub = HDWalletManager.fromExtendedPublicKey(zpub)
        assertEquals(expected, fromZprv.derivePublicKey(isExternal = true, index = 0))
        assertEquals(expected, fromZpub.derivePublicKey(isExternal = true, index = 0))
        for ((purpose, network) in listOf(
            Purpose.BIP44 to Network.MAINNET,
            Purpose.BIP84 to Network.TESTNET,
        )) {
            assertFailsWith<WalletInitializationException> {
                HDWalletManager.fromExtendedPrivateKey(zprv, purpose, network)
            }
            assertFailsWith<WalletInitializationException> {
                HDWalletManager.fromExtendedPublicKey(zpub, purpose, network)
            }
        }
    }

    @Test
    fun invalidExtendedKeysThrowWalletInitializationExceptionWithoutTheKey() {
        val prv = DeterministicWallet.ExtendedPrivateKey
            .decode(accountXprvFor(Purpose.BIP84, Network.MAINNET)).second
        val pub = DeterministicWallet.publicKey(prv)
        val xprv = prv.encode(testnet = false)
        val xpub = pub.encode(testnet = false)
        // SLIP-132 versions of the multisig exports (Ypub, Zpub, Yprv, Zprv).
        val multisigPub = listOf(0x0295b43f to "Ypub", 0x02aa7ed3 to "Zpub")
            .map { (prefix, name) -> pub.encode(prefix).also { assertTrue(it.startsWith(name), name) } }
        val multisigPrv = listOf(0x0295b005 to "Yprv", 0x02aa7a99 to "Zprv")
            .map { (prefix, name) -> prv.encode(prefix).also { assertTrue(it.startsWith(name), name) } }
        val words = testMnemonic.joinToString(" ")

        fun check(key: String, create: (String) -> HDWalletManager) {
            val ex = assertFailsWith<WalletInitializationException>("for '$key'") { create(key) }
            val messages = generateSequence<Throwable>(ex) { it.cause }.joinToString { it.message.orEmpty() }
            // Beyond the prefix, not even a part of the key may show.
            val leaked = key.drop(4).windowed(8).filter { it in messages }
            assertTrue(leaked.isEmpty(), "the messages hold a part of the key: $messages")
        }
        val badPub = listOf(xprv, "", "xpub", xpub.dropLast(1), xpub.dropLast(1) + "0", words)
        for (key in multisigPub + badPub) check(key) { HDWalletManager.fromExtendedPublicKey(it) }
        val badPrv = listOf(xpub, "", "xprv", xprv.dropLast(1), xprv.dropLast(1) + "0", words)
        for (key in multisigPrv + badPrv) check(key) { HDWalletManager.fromExtendedPrivateKey(it) }
    }

    /** The way back that the CHANGELOG gives for a saved wallet with a mismatched prefix. */
    @Test
    fun reencodedKeyOpensWalletWithMismatchedPrefix() {
        val zprv = DeterministicWallet.ExtendedPrivateKey
            .decode(accountXprvFor(Purpose.BIP84, Network.MAINNET)).second
            .encode(DeterministicWallet.zprv)
        val zpub = HDWalletManager.fromMnemonic(testMnemonic).accountXpub.encode(DeterministicWallet.zpub)
        val key = HDWalletManager.fromMnemonic(testMnemonic).derivePublicKey(isExternal = true, index = 0)
        for (network in Network.entries) {
            val testnet = network != Network.MAINNET
            val watchOnly = HDWalletManager.fromExtendedPublicKey(
                DeterministicWallet.ExtendedPublicKey.decode(zpub).second.encode(testnet), Purpose.BIP44, network
            )
            val spending = HDWalletManager.fromExtendedPrivateKey(
                DeterministicWallet.ExtendedPrivateKey.decode(zprv).second.encode(testnet), Purpose.BIP44, network
            )
            assertEquals(key, watchOnly.derivePublicKey(isExternal = true, index = 0))
            assertEquals(key, spending.derivePublicKey(isExternal = true, index = 0))
        }
    }

    @Test
    fun descriptorsRejectKeysOfAnotherNetwork() {
        val account = HDWalletManager.fromMnemonic(testMnemonic).accountXpub
        val xpub = account.encode(testnet = false)
        val tpub = account.encode(testnet = true)
        assertFailsWith<WalletInitializationException> {
            HDWalletManager.fromDescriptor(Descriptor.Wpkh(null, tpub, Network.MAINNET))
        }
        assertFailsWith<WalletInitializationException> {
            HDWalletManager.fromDescriptor(Descriptor.Pkh(null, xpub, Network.SIGNET))
        }
        assertEquals(
            Network.SIGNET,
            HDWalletManager.fromDescriptor(Descriptor.Wpkh(null, tpub, Network.SIGNET)).network,
        )
        // The second cosigner counts too, though the manager is built from the first.
        for (keys in listOf(listOf(tpub, xpub), listOf(xpub, tpub))) {
            assertFailsWith<WalletInitializationException> { multisigManager(keys, Network.MAINNET) }
        }
    }

    @Test
    fun multisigTakesPurposeFromDescriptorNotFromKeyPrefix() {
        val account = HDWalletManager.fromMnemonic(testMnemonic).accountXpub
        val ypub = account.encode(DeterministicWallet.ypub)
        val body = "wsh(sortedmulti(2,$ypub/0/*,$ypub/0/*))"
        val wallet = HDWalletManager.fromOutputDescriptor(
            OutputDescriptor.parse("$body#${DescriptorChecksum.compute(body)}")
        )
        assertEquals(Purpose.BIP84, wallet.purpose)
        assertEquals(Network.MAINNET, wallet.network)
        assertTrue(wallet.isWatchOnly)
    }

    /** For a descriptor built by hand: in a descriptor string, the parser refuses such a key. */
    @Test
    fun multisigRejectsAnyCosignerThatCannotBeDecoded() {
        val valid = HDWalletManager.fromMnemonic(testMnemonic).accountXpub.encode(testnet = false)
        val badChecksum = valid.dropLast(1) + if (valid.last() == '1') '2' else '1'
        for (keys in listOf(listOf(valid, badChecksum), listOf(badChecksum, valid))) {
            val ex = assertFailsWith<WalletInitializationException> { multisigManager(keys, Network.MAINNET) }
            assertTrue(ex.message!!.contains("Not a valid extended public key"), "was ${ex.message}")
        }
    }

    /** A cosigner from m/48'/0'/0'/2' (BIP-48) is one level deeper than an account key. */
    @Test
    fun multisigAcceptsCosignerAtAnotherDepthInAnyPosition() {
        val master = DeterministicWallet.generate(ByteVector(testMnemonic.toSeed()))
        val bip48 = DeterministicWallet.publicKey(DeterministicWallet.derivePrivateKey(master, "m/48'/0'/0'/2'"))
        assertEquals(4, bip48.depth)
        val account = HDWalletManager.fromMnemonic(testMnemonic).accountXpub
        for (keys in listOf(listOf(account, bip48), listOf(bip48, account))) {
            val wallet = multisigManager(keys.map { it.encode(testnet = false) }, Network.MAINNET)
            assertTrue(wallet.isWatchOnly)
        }
    }

    private fun multisigManager(keys: List<String>, network: Network): HDWalletManager =
        HDWalletManager.fromOutputDescriptor(
            OutputDescriptor.Multisig(
                MultisigDescriptor.WshSortedMulti(2, keys.map { MultisigDescriptor.Key(null, it) }, network)
            )
        )

    @Test
    fun fromDescriptorTakesPurposeFromWrapperNotFromKeyPrefix() {
        val zpub = HDWalletManager.fromMnemonic(testMnemonic).accountXpub
            .encode(DeterministicWallet.zpub)
        val body = "pkh($zpub/0/*)"
        val wallet = HDWalletManager.fromDescriptor("$body#${DescriptorChecksum.compute(body)}")
        assertEquals(Purpose.BIP44, wallet.purpose)
        assertEquals(Network.MAINNET, wallet.network)
    }

    @Test
    fun malformedExtendedKeyErrorsDoNotQuoteTheKey() {
        val xprv = accountXprvFor(Purpose.BIP84, Network.MAINNET)
        val mistyped = xprv.dropLast(1) + if (xprv.last() == 'a') 'b' else 'a'
        val malformed = listOf(mistyped, xprv.dropLast(1) + "0", xprv.take(20), "", testMnemonic.joinToString(" "))

        val errors = malformed.map { key ->
            assertFailsWith<Exception> { HDWalletManager.fromExtendedPrivateKey(key) }
        } + (malformed + xprv).map { key -> // A valid xprv is no public key.
            assertFailsWith<Exception> { HDWalletManager.fromExtendedPublicKey(key) }
        }

        // The stack trace also holds the messages of the causes.
        val traces = errors.map { it.stackTraceToString() }
        assertEquals(emptyList(), traces.filter { xprv.take(12) in it || "abandon" in it }.map { it.lines().first() })
        assertTrue(errors.all { it is WalletInitializationException }, "wrong type: $errors")
        // The last input is a valid key of the other kind, so the error must name that case.
        assertTrue("not a private key" in errors.last().message!!, errors.last().message)
    }

    @Test
    fun invalidMnemonicErrorsDoNotQuoteTheWords() {
        val badChecksum = List(12) { "abandon" }
        val badWord = testMnemonic.dropLast(1) + "secretword"
        val errors = listOf(badChecksum, badWord).map { words ->
            assertFailsWith<IllegalArgumentException> { HDWalletManager.fromMnemonic(words) }
        }
        val traces = errors.map { it.stackTraceToString() }
        assertEquals(emptyList(), traces.filter { "abandon" in it || "secretword" in it })
        assertTrue("word 12 " in errors.last().message!!, errors.last().message)
    }
}
