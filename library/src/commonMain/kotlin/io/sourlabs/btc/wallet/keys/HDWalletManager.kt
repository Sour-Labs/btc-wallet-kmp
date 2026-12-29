package io.sourlabs.btc.wallet.keys

import fr.acinq.bitcoin.ByteVector
import fr.acinq.bitcoin.DeterministicWallet
import fr.acinq.bitcoin.DeterministicWallet.ExtendedPrivateKey
import fr.acinq.bitcoin.DeterministicWallet.ExtendedPublicKey
import fr.acinq.bitcoin.PublicKey
import io.sourlabs.btc.wallet.api.WalletInitializationException
import io.sourlabs.btc.wallet.core.WalletConfig
import io.sourlabs.btc.wallet.descriptors.Descriptor
import io.sourlabs.btc.wallet.descriptors.MultisigDescriptor
import io.sourlabs.btc.wallet.descriptors.OutputDescriptor
import io.sourlabs.btc.wallet.keys.SeedManager.toSeed
import io.sourlabs.btc.wallet.models.Network
import io.sourlabs.btc.wallet.models.Purpose

// BIP-32 depth at which the account key sits in a BIP-44/49/84/86 wallet:
//   m / purpose' / coin' / account'
// (master is depth 0, purpose is 1, coin is 2, account is 3).
private const val ACCOUNT_KEY_DEPTH = 3

/**
 * Manages HD wallet key derivation using BIP32/BIP44/BIP49/BIP84/BIP86.
 *
 * Internally holds the account-level extended keys at `m/purpose'/coin'/account'`
 * — never the master key. Mnemonic/seed factory methods derive the account key
 * from the master once at construction; xprv/xpub factories expect the input to
 * already be at account depth (BIP-32 depth 3) and reject anything else with
 * [WalletInitializationException] so callers can't silently fall through into
 * deriving the wrong key.
 */
class HDWalletManager private constructor(
    private val accountPrivateKey: ExtendedPrivateKey?,
    private val accountPublicKey: ExtendedPublicKey,
    val purpose: Purpose,
    val network: Network,
    val account: Int
) {
    /**
     * Whether this is a watch-only wallet (no private key available).
     */
    val isWatchOnly: Boolean
        get() = accountPrivateKey == null

    /**
     * The account-level extended public key.
     */
    val accountXpub: ExtendedPublicKey
        get() = accountPublicKey

    /**
     * Derive a public key at the given chain and index.
     * @param isExternal true for external (receive) chain, false for internal (change) chain
     */
    fun derivePublicKey(isExternal: Boolean, index: Int): PublicKey {
        val chain = if (isExternal) 0L else 1L
        val chainKey = DeterministicWallet.derivePublicKey(accountPublicKey, chain)
        val derivedKey = DeterministicWallet.derivePublicKey(chainKey, index.toLong())
        return derivedKey.publicKey
    }

    /**
     * Derive a private key at the given chain and index.
     *
     * Uses the cached account-level extended private key, so each call costs
     * exactly two derivations (chain + index) — not the five (purpose, coin,
     * account, chain, index) the master-keyed version did.
     *
     * @throws IllegalStateException if this is a watch-only wallet
     */
    fun derivePrivateKey(isExternal: Boolean, index: Int): ExtendedPrivateKey {
        val accountKey = accountPrivateKey
            ?: throw IllegalStateException("Cannot derive private key from watch-only wallet")
        val chainKey = DeterministicWallet.derivePrivateKey(accountKey, if (isExternal) 0L else 1L)
        return DeterministicWallet.derivePrivateKey(chainKey, index.toLong())
    }

    /**
     * Get the full derivation path for a key.
     */
    fun getDerivationPath(isExternal: Boolean, index: Int): String {
        val chain = if (isExternal) 0 else 1
        return "m/${purpose.value}'/${network.coinType}'/$account'/$chain/$index"
    }

    companion object {
        /**
         * Create an HDWalletManager from wallet configuration.
         */
        fun fromConfig(config: WalletConfig): HDWalletManager {
            return when (config) {
                is WalletConfig.FromMnemonic -> fromMnemonic(
                    mnemonic = config.mnemonic,
                    passphrase = config.passphrase,
                    purpose = config.purpose,
                    network = config.network,
                    account = config.account
                )
                is WalletConfig.FromSeed -> fromSeed(
                    seed = config.seed,
                    purpose = config.purpose,
                    network = config.network,
                    account = config.account
                )
                is WalletConfig.FromExtendedPrivateKey -> fromExtendedPrivateKey(
                    accountExtendedPrivateKey = config.accountExtendedPrivateKey,
                    purpose = config.purpose,
                    network = config.network,
                    account = config.account
                )
                is WalletConfig.WatchOnly -> fromExtendedPublicKey(
                    extendedPublicKey = config.extendedPublicKey,
                    purpose = config.purpose,
                    network = config.network,
                    account = config.account
                )
                is WalletConfig.WatchOnlyDescriptor -> fromOutputDescriptor(config.parsedOutputDescriptor)
            }
        }

        /**
         * Create from BIP39 mnemonic.
         */
        fun fromMnemonic(
            mnemonic: List<String>,
            passphrase: String = "",
            purpose: Purpose = Purpose.BIP84,
            network: Network = Network.MAINNET,
            account: Int = 0
        ): HDWalletManager {
            val seed = mnemonic.toSeed(passphrase)
            return fromSeed(seed, purpose, network, account)
        }

        /**
         * Create from raw seed bytes. Derives the account key from the master once;
         * subsequent private-key derivations work from the cached account key.
         *
         * **Security note on seed lifetime:** the caller's [seed] array is *not*
         * zeroed by this method. Kotlin Multiplatform doesn't expose a reliable
         * cross-platform primitive for locked / zeroed memory, and the derived
         * key material persists on the JVM heap (or Kotlin/Native heap) for as
         * long as this manager lives. If the seed is sensitive — i.e., not
         * already material the OS keystore holds — callers should clear their
         * own copies after construction (`seed.fill(0)`) and prefer
         * [fromMnemonic] / [fromExtendedPrivateKey] when the upstream source
         * already owns the bytes.
         */
        fun fromSeed(
            seed: ByteArray,
            purpose: Purpose = Purpose.BIP84,
            network: Network = Network.MAINNET,
            account: Int = 0
        ): HDWalletManager {
            val masterKey = DeterministicWallet.generate(ByteVector(seed))
            val accountKey = deriveAccountKey(masterKey, purpose, network, account)
            return HDWalletManager(
                accountPrivateKey = accountKey,
                accountPublicKey = DeterministicWallet.publicKey(accountKey),
                purpose = purpose,
                network = network,
                account = account
            )
        }

        /**
         * Create from an *account-level* extended private key (BIP-32 depth 3, e.g.
         * a key exported at `m/84'/0'/0'`). The input is not derived further — it
         * is the account key.
         *
         * If you have a master xprv (depth 0), derive the account key first:
         * ```
         * val seed = mnemonic.toSeed()
         * val master = DeterministicWallet.generate(seed)
         * val accountXprv = DeterministicWallet.derivePrivateKey(master,
         *     "m/${'$'}{purpose.value}'/${'$'}{network.coinType}'/${'$'}{account}'").encode(testnet)
         * ```
         *
         * @throws WalletInitializationException if the input is not a valid extended
         *   private key, if the key is not at account depth, or if its version prefix
         *   contradicts [network] or [purpose] (e.g. a `tprv` with [Network.MAINNET],
         *   or a `zprv` with [Purpose.BIP44]). `xprv` and `tprv` are valid for every
         *   purpose.
         */
        fun fromExtendedPrivateKey(
            accountExtendedPrivateKey: String,
            purpose: Purpose = Purpose.BIP84,
            network: Network = Network.MAINNET,
            account: Int = 0
        ): HDWalletManager {
            val version = ExtendedKeyVersion.ofPrivateKey(accountExtendedPrivateKey)
                ?: throw unsupportedPrefix("private", ExtendedKeyVersion.privatePrefixes)
            requireMatchingNetwork(version, accountExtendedPrivateKey, network)
            requireMatchingPurpose(version, accountExtendedPrivateKey, purpose)
            val accountKey = decodeKey("private") {
                ExtendedPrivateKey.decode(accountExtendedPrivateKey).second
            }
            requireAccountDepth(accountKey.depth, isPrivate = true, purpose, network, account)
            return HDWalletManager(
                accountPrivateKey = accountKey,
                accountPublicKey = DeterministicWallet.publicKey(accountKey),
                purpose = purpose,
                network = network,
                account = account
            )
        }

        /**
         * Create a watch-only wallet from an account-level extended public key
         * (BIP-32 depth 3). This matches the typical hardware wallet export
         * (xpub at `m/purpose'/coin'/account'`).
         *
         * @throws WalletInitializationException if the input is not a valid extended
         *   public key, if the key is not at account depth, or if its version prefix
         *   contradicts [network] or [purpose] (e.g. a `tpub` with [Network.MAINNET],
         *   or a `zpub` with [Purpose.BIP44]). `xpub` and `tpub` are valid for every
         *   purpose.
         */
        fun fromExtendedPublicKey(
            extendedPublicKey: String,
            purpose: Purpose = Purpose.BIP84,
            network: Network = Network.MAINNET,
            account: Int = 0
        ): HDWalletManager {
            val version = requirePublicKeyFor(network, extendedPublicKey)
            requireMatchingPurpose(version, extendedPublicKey, purpose)
            return watchOnly(extendedPublicKey, purpose, network, account)
        }

        /** Doesn't compare the prefix with [purpose]: a descriptor's key need not match it. */
        private fun watchOnly(
            extendedPublicKey: String,
            purpose: Purpose,
            network: Network,
            account: Int,
        ): HDWalletManager {
            val publicKey = decodePublicKeyFor(network, extendedPublicKey)
            requireAccountDepth(publicKey.depth, isPrivate = false, purpose, network, account)
            return HDWalletManager(
                accountPrivateKey = null,
                accountPublicKey = publicKey,
                purpose = purpose,
                network = network,
                account = account
            )
        }

        /**
         * Create a watch-only wallet from a parsed BIP-380 output descriptor.
         * The descriptor's wrapper picks the BIP purpose, the embedded extended
         * key picks the network, and the key origin (if present) picks the
         * account index. The wrapper decides the purpose even when the key has a
         * SLIP-132 prefix of another one, so the prefix is not checked against it.
         *
         * @throws WalletInitializationException if the key is not a valid extended
         *   public key at account depth, or if its version prefix contradicts the
         *   descriptor's network (possible only for a [Descriptor] built by hand).
         */
        fun fromDescriptor(descriptor: Descriptor): HDWalletManager =
            watchOnly(
                extendedPublicKey = descriptor.extendedPublicKey,
                purpose = descriptor.purpose,
                network = descriptor.network,
                account = descriptor.account,
            )

        /**
         * Convenience: parse a descriptor string and build the corresponding
         * watch-only wallet manager. Throws [io.sourlabs.btc.wallet.api.DescriptorException]
         * if the descriptor is invalid or unsupported.
         */
        fun fromDescriptor(descriptor: String): HDWalletManager =
            fromDescriptor(Descriptor.parse(descriptor))

        /**
         * Create a watch-only wallet from an [OutputDescriptor] — accepts both
         * single-key and multisig flavours.
         *
         * For multisig the manager is constructed from the first cosigner's
         * xpub. The single per-cosigner xpub doesn't match the actual on-chain
         * script — multisig addresses derive from N cosigners combined — so
         * any code path that tries to use this manager's [derivePublicKey] for
         * address derivation would produce wrong results. That's intentional
         * and safe: in the multisig watch-only flow address derivation goes
         * through [MultisigKeySource] (which the builder wires into
         * [PublicKeyManager]) and bypasses this manager entirely. The manager
         * exists only so [BitcoinKit] can expose [network] / [purpose] /
         * [isWatchOnly] without a deeper refactor; signing paths short-circuit
         * on [isWatchOnly] before touching it.
         *
         * @throws WalletInitializationException as [fromDescriptor] does. For multisig,
         *   every cosigner's key must be valid and fit the descriptor's network, but
         *   only the first one must be at account depth.
         */
        fun fromOutputDescriptor(descriptor: OutputDescriptor): HDWalletManager =
            when (descriptor) {
                is OutputDescriptor.SingleKey -> fromDescriptor(descriptor.descriptor)
                is OutputDescriptor.Multisig -> fromMultisigPlaceholder(descriptor.descriptor)
            }

        private fun fromMultisigPlaceholder(descriptor: MultisigDescriptor): HDWalletManager {
            val cosigners = descriptor.keys.map { it.extendedPublicKey }
            // Addresses derive from every cosigner, so a bad one must fail here and not in
            // the first sync. Its depth is free: the descriptor's path starts at the key.
            cosigners.drop(1).forEach { decodePublicKeyFor(descriptor.network, it) }
            return watchOnly(
                extendedPublicKey = cosigners.first(),
                purpose = descriptor.purpose,
                network = descriptor.network,
                account = descriptor.account,
            )
        }

        private fun deriveAccountKey(
            master: ExtendedPrivateKey,
            purpose: Purpose,
            network: Network,
            account: Int,
        ): ExtendedPrivateKey {
            val purposeKey = DeterministicWallet.derivePrivateKey(
                master, DeterministicWallet.hardened(purpose.value.toLong())
            )
            val coinKey = DeterministicWallet.derivePrivateKey(
                purposeKey, DeterministicWallet.hardened(network.coinType.toLong())
            )
            return DeterministicWallet.derivePrivateKey(
                coinKey, DeterministicWallet.hardened(account.toLong())
            )
        }

        /** The key's version, once its prefix is known to be public and to fit [network]. */
        private fun requirePublicKeyFor(network: Network, extendedPublicKey: String): ExtendedKeyVersion {
            val version = ExtendedKeyVersion.ofPublicKey(extendedPublicKey)
                ?: throw unsupportedPrefix("public", ExtendedKeyVersion.publicPrefixes)
            requireMatchingNetwork(version, extendedPublicKey, network)
            return version
        }

        private fun decodePublicKeyFor(network: Network, extendedPublicKey: String): ExtendedPublicKey {
            requirePublicKeyFor(network, extendedPublicKey)
            return decodeKey("public") { ExtendedPublicKey.decode(extendedPublicKey).second }
        }

        // The message doesn't quote the input: it can be a secret pasted by mistake.
        private fun unsupportedPrefix(kind: String, supported: String) =
            WalletInitializationException("Expected an extended $kind key that starts with $supported.")

        /**
         * Run [decode], and report a key that it refuses as ours. The original exception
         * is not the cause: bitcoin-kmp quotes the whole key in its message, and a private
         * key with one wrong character must not reach a log.
         */
        private inline fun <T> decodeKey(kind: String, decode: () -> T): T =
            try {
                decode()
            } catch (_: Exception) {
                throw WalletInitializationException(
                    "The extended $kind key is not valid: it has a wrong character, length or checksum."
                )
            }

        private fun requireMatchingNetwork(version: ExtendedKeyVersion, key: String, network: Network) {
            if (version.isMainnet != (network == Network.MAINNET)) {
                val keyNetwork = if (version.isMainnet) "mainnet" else "test network"
                throw WalletInitializationException(
                    "The extended key has the $keyNetwork prefix '${key.take(4)}', " +
                        "but the wallet's network is $network."
                )
            }
        }

        private fun requireMatchingPurpose(version: ExtendedKeyVersion, key: String, purpose: Purpose) {
            if (version.purpose != null && version.purpose != purpose) {
                throw WalletInitializationException(
                    "The extended key has the ${version.purpose} prefix '${key.take(4)}', " +
                        "but the wallet's purpose is $purpose."
                )
            }
        }

        private fun requireAccountDepth(
            actualDepth: Int,
            isPrivate: Boolean,
            purpose: Purpose,
            network: Network,
            account: Int,
        ) {
            if (actualDepth != ACCOUNT_KEY_DEPTH) {
                val keyKind = if (isPrivate) "extended private key" else "extended public key"
                throw WalletInitializationException(
                    "Expected an account-level $keyKind (BIP-32 depth $ACCOUNT_KEY_DEPTH, " +
                        "e.g. m/${purpose.value}'/${network.coinType}'/$account'). " +
                        "Got depth $actualDepth. Derive the account key from the master before passing it in."
                )
            }
        }
    }
}
