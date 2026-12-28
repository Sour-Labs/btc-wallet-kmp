package io.sourlabs.btc.wallet.core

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

    // Each expected string is exact, so it also proves that no secret is in it.

    @Test
    fun fromMnemonicToStringHidesMnemonicAndPassphrase() {
        val config = WalletConfig.FromMnemonic(mnemonic = testMnemonic, passphrase = "hunter2")

        assertEquals(
            "FromMnemonic(mnemonic=***, passphrase=***, purpose=${config.purpose}, " +
                "network=${config.network}, account=0, gapLimit=20, confirmationsThreshold=1)",
            config.toString()
        )
    }

    @Test
    fun fromSeedToStringHidesSeed() {
        val config = WalletConfig.FromSeed(seed = ByteArray(16) { 0x5A })

        assertEquals(
            "FromSeed(seed=***, purpose=${config.purpose}, " +
                "network=${config.network}, account=0, gapLimit=20, confirmationsThreshold=1)",
            config.toString()
        )
    }

    @Test
    fun fromExtendedPrivateKeyToStringHidesKey() {
        val config = WalletConfig.FromExtendedPrivateKey(accountExtendedPrivateKey = "xprv9zSecret")

        assertEquals(
            "FromExtendedPrivateKey(accountExtendedPrivateKey=***, purpose=${config.purpose}, " +
                "network=${config.network}, account=0, gapLimit=20, confirmationsThreshold=1)",
            config.toString()
        )
    }
}
