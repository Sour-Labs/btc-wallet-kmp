package io.sourlabs.btc.wallet.core

import io.sourlabs.btc.wallet.descriptors.DescriptorChecksum
import io.sourlabs.btc.wallet.models.Network
import io.sourlabs.btc.wallet.models.Purpose
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WalletConfigTest {

    private val testMnemonic = listOf(
        "abandon", "abandon", "abandon", "abandon", "abandon", "abandon",
        "abandon", "abandon", "abandon", "abandon", "abandon", "about"
    )

    @Test
    fun fromMnemonicRequiresPositiveGapLimit() {
        assertFailsWith<IllegalArgumentException> {
            WalletConfig.FromMnemonic(mnemonic = testMnemonic, gapLimit = 0)
        }
    }

    @Test
    fun fromSeedRequiresPositiveGapLimit() {
        assertFailsWith<IllegalArgumentException> {
            WalletConfig.FromSeed(seed = ByteArray(16), gapLimit = 0)
        }
    }

    @Test
    fun fromExtendedPrivateKeyRequiresPositiveGapLimit() {
        assertFailsWith<IllegalArgumentException> {
            WalletConfig.FromExtendedPrivateKey(accountExtendedPrivateKey = "xprv", gapLimit = 0)
        }
    }

    @Test
    fun watchOnlyRequiresPositiveGapLimit() {
        assertFailsWith<IllegalArgumentException> {
            WalletConfig.WatchOnly(extendedPublicKey = "xpub", gapLimit = 0)
        }
    }

    // Each expected string is exact, so it also proves that no secret is in it. The
    // shared fields differ from their defaults, so the values must be the config's own.

    private val sharedFields =
        "purpose=${Purpose.BIP86}, network=${Network.TESTNET}, account=3, gapLimit=7, confirmationsThreshold=2"

    private fun mnemonicConfig(passphrase: String) = WalletConfig.FromMnemonic(
        mnemonic = testMnemonic,
        passphrase = passphrase,
        purpose = Purpose.BIP86,
        network = Network.TESTNET,
        account = 3,
        gapLimit = 7,
        confirmationsThreshold = 2,
    )

    @Test
    fun fromMnemonicToStringHidesMnemonicAndPassphrase() {
        assertEquals(
            "FromMnemonic(mnemonic=***, passphrase=***, $sharedFields)",
            mnemonicConfig(passphrase = "hunter2").toString()
        )
    }

    @Test
    fun fromMnemonicToStringDoesNotTellWhetherAPassphraseIsSet() {
        assertEquals(
            mnemonicConfig(passphrase = "hunter2").toString(),
            mnemonicConfig(passphrase = "").toString()
        )
    }

    @Test
    fun fromSeedToStringHidesSeed() {
        val config = WalletConfig.FromSeed(
            seed = ByteArray(16) { 0x5A },
            purpose = Purpose.BIP86,
            network = Network.TESTNET,
            account = 3,
            gapLimit = 7,
            confirmationsThreshold = 2,
        )

        assertEquals("FromSeed(seed=***, $sharedFields)", config.toString())
    }

    @Test
    fun fromExtendedPrivateKeyToStringHidesKey() {
        val config = WalletConfig.FromExtendedPrivateKey(
            accountExtendedPrivateKey = "xprv9zSecret",
            purpose = Purpose.BIP86,
            network = Network.TESTNET,
            account = 3,
            gapLimit = 7,
            confirmationsThreshold = 2,
        )

        assertEquals("FromExtendedPrivateKey(accountExtendedPrivateKey=***, $sharedFields)", config.toString())
    }

    @Test
    fun watchOnlyToStringHidesKey() {
        // The constructor accepts any string, so a user can paste a private key here.
        val config = WalletConfig.WatchOnly(
            extendedPublicKey = "xprv9zSecret",
            purpose = Purpose.BIP86,
            network = Network.TESTNET,
            account = 3,
            gapLimit = 7,
            confirmationsThreshold = 2,
        )

        assertEquals("WatchOnly(extendedPublicKey=***, $sharedFields)", config.toString())
    }

    @Test
    fun watchOnlyDescriptorToStringHidesDescriptor() {
        val tpub =
            "tpubDC8msFGeGuwnKG9Upg7DM2b4DaRqg3CUZa5g8v2SRQ6K4NSkxUgd7HsL2XVWbVm39yBA4LAxysQAm397zwQSQoQgewGiYZqrA9DsP4zbQ1M"
        val body = "tr([d34db33f/86'/1'/3']$tpub/0/*)"
        val config = WalletConfig.WatchOnlyDescriptor(
            descriptor = "$body#${DescriptorChecksum.compute(body)}",
            gapLimit = 7,
            confirmationsThreshold = 2,
        )

        assertEquals("WatchOnlyDescriptor(descriptor=***, $sharedFields)", config.toString())
    }
}
